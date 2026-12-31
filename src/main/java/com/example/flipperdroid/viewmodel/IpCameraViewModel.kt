package com.example.flipperdroid.viewmodel

import android.app.Application
import android.content.Context
import android.net.wifi.WifiManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.flipperdroid.camera.CameraCredential
import com.example.flipperdroid.camera.DEFAULT_CAMERA_CREDENTIALS
import com.example.flipperdroid.camera.IpCamera
import com.example.flipperdroid.camera.OnvifTools
import com.example.flipperdroid.util.AppLog
import com.example.flipperdroid.util.ShellArgs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Découverte / reconnaissance / audit / pilotage PTZ de caméras IP (ONVIF + RTSP).
 *
 * - Découverte : WS-Discovery (multicast) + scan de ports « caméra » sur un /24.
 * - Reconnaissance : heuristique par ports, sonde RTSP, GetDeviceInformation.
 * - Audit : dictionnaire d'identifiants par défaut testé via WS-UsernameToken,
 *   sur le même principe que le dictionnaire de clés Mifare.
 * - PTZ : ContinuousMove / Stop ONVIF.
 *
 * Principe du projet : honnêteté sur la capacité. Chaque étape rapporte
 * clairement l'échec (timeout, 401, SOAP Fault) au lieu de faire semblant.
 * Réservé aux tests autorisés sur du matériel dont on a la permission.
 */
class IpCameraViewModel(app: Application) : AndroidViewModel(app) {

    private val _cameras = MutableStateFlow<List<IpCamera>>(emptyList())
    val cameras: StateFlow<List<IpCamera>> = _cameras

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status

    /** Chemin du service ONVIF (réutilisé pour device/media/ptz sur les caméras
     * qui routent tout via un seul endpoint ; sinon l'échec est rapporté). */
    val onvifPath = MutableStateFlow("/onvif/device_service")

    private val rng = SecureRandom()

    // ------------------------------------------------------------------
    // Découverte
    // ------------------------------------------------------------------

    /** WS-Discovery : émet un Probe multicast et collecte les caméras ONVIF. */
    fun discover() {
        if (!_isBusy.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            _status.value = "WS-Discovery (ONVIF)…"
            var lock: WifiManager.MulticastLock? = null
            try {
                // Verrou multicast : sans lui certains téléphones filtrent les
                // réponses WS-Discovery. Best-effort — jamais bloquant.
                val wifi = getApplication<Application>()
                    .applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                lock = wifi?.createMulticastLock("flipperdroid-onvif")?.apply {
                    setReferenceCounted(true); acquire()
                }
                var found = 0
                DatagramSocket().use { socket ->
                    socket.soTimeout = 4000
                    socket.broadcast = true
                    val probe = OnvifTools.wsDiscoveryProbe("uuid:" + UUID.randomUUID()).toByteArray()
                    val group = InetAddress.getByName(OnvifTools.WS_DISCOVERY_ADDR)
                    socket.send(DatagramPacket(probe, probe.size, group, OnvifTools.WS_DISCOVERY_PORT))
                    val buf = ByteArray(8192)
                    while (true) {
                        val packet = DatagramPacket(buf, buf.size)
                        try { socket.receive(packet) } catch (e: Exception) { break }
                        val xml = String(packet.data, 0, packet.length)
                        val host = packet.address?.hostAddress ?: continue
                        val xaddrs = OnvifTools.parseXAddrs(xml)
                        // Plusieurs XAddrs possibles (link-local, autre réseau) : préférer celle de l'émetteur.
                        val xaddr = xaddrs.firstOrNull { it.contains("//$host:") || it.contains("//$host/") }
                            ?: xaddrs.firstOrNull()
                        upsert(host) { it.copy(xaddr = xaddr ?: it.xaddr,
                            vendorHint = if (it.vendorHint.isEmpty()) "ONVIF" else it.vendorHint) }
                        found++
                    }
                }
                _status.value = "WS-Discovery done. ${_cameras.value.size} host(s)."
                AppLog.log("IpCamera", "WS-Discovery: $found reply/replies")
            } catch (e: Exception) {
                _status.value = "Discovery error: ${e.message}"
            } finally {
                try { lock?.release() } catch (_: Exception) {}
                _isBusy.value = false
            }
        }
    }

    /** Ajout manuel d'une cible (IP ou hôte) saisie par l'utilisateur. */
    fun addManual(host: String) {
        val h = host.trim()
        if (h.isEmpty()) return
        upsert(h) { it }
        _status.value = "Added $h"
    }

    /**
     * Scan des ports « caméra » (OnvifTools.CAMERA_PORTS) sur tous les hôtes d'un
     * /24 dérivé de baseIp, puis classification heuristique. Sans root.
     */
    fun scanSubnet(baseIp: String) {
        val base = baseIp.trim()
        if (!ShellArgs.isValidIpv4(base)) { _status.value = "Invalid IP"; return }
        if (!_isBusy.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            val prefix = base.substringBeforeLast('.')
            _status.value = "Scanning $prefix.0/24 for camera ports…"
            val hits = java.util.Collections.synchronizedList(mutableListOf<Pair<String, List<Int>>>())
            val threads = (1..254).map { n ->
                Thread {
                    val ip = "$prefix.$n"
                    val open = OnvifTools.CAMERA_PORTS.filter { port -> isOpen(ip, port, 250) }
                    if (open.isNotEmpty()) hits.add(ip to open)
                }.apply { start() }
            }
            threads.forEach { it.join(6000) }
            hits.sortedBy { it.first.substringAfterLast('.').toIntOrNull() ?: 0 }.forEach { (ip, ports) ->
                val guess = OnvifTools.classifyCameraPorts(ports)
                if (guess.isLikelyCamera) {
                    upsert(ip) { it.copy(openPorts = ports, vendorHint =
                        if (it.vendorHint.isEmpty() || it.vendorHint == "ONVIF") guess.vendorHint else it.vendorHint,
                        confidence = maxOf(it.confidence, guess.confidence)) }
                }
            }
            _status.value = "Subnet scan done. ${_cameras.value.size} likely camera(s)."
            _isBusy.value = false
        }
    }

    /** Rescanne les ports d'un hôte déjà listé et met à jour l'heuristique. */
    fun scanHost(host: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _status.value = "Scanning ports on $host…"
            val open = OnvifTools.CAMERA_PORTS.filter { isOpen(host, it, 500) }
            val guess = OnvifTools.classifyCameraPorts(open)
            upsert(host) { it.copy(openPorts = open, confidence = maxOf(it.confidence, guess.confidence),
                vendorHint = if (it.vendorHint.isEmpty() || it.vendorHint == "ONVIF") guess.vendorHint else it.vendorHint) }
            _status.value = "$host: ports ${open.joinToString(",")} (${guess.vendorHint})"
        }
    }

    // ------------------------------------------------------------------
    // Reconnaissance : sonde RTSP
    // ------------------------------------------------------------------

    /** Sonde RTSP OPTIONS sur le port fourni : reporte si le flux exige une auth. */
    fun probeRtsp(host: String, port: Int = 554) {
        viewModelScope.launch(Dispatchers.IO) {
            _status.value = "RTSP probe $host:$port…"
            val result = try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 3000)
                    s.soTimeout = 3000
                    val req = OnvifTools.rtspOptions("rtsp://$host:$port/", 1)
                    s.getOutputStream().apply { write(req.toByteArray()); flush() }
                    val buf = ByteArray(1024)
                    val n = s.getInputStream().read(buf)
                    if (n <= 0) "no response" else {
                        val auth = OnvifTools.parseRtspAuth(String(buf, 0, n))
                        when {
                            // OPTIONS est souvent servi sans auth même si DESCRIBE l'exige.
                            auth.status in 200..299 -> "OPTIONS answered without auth (status ${auth.status}); the stream may still require it"
                            auth.needsAuth -> "Auth required (${auth.scheme}${if (auth.realm.isNotEmpty()) ", realm=\"${auth.realm}\"" else ""})"
                            else -> "status ${auth.status}"
                        }
                    }
                }
            } catch (e: Exception) { "error: ${e.message}" }
            upsert(host) { it.copy(rtsp = result) }
            _status.value = "RTSP $host:$port → $result"
        }
    }

    // ------------------------------------------------------------------
    // GetDeviceInformation (reconnaissance / vérification d'identifiants)
    // ------------------------------------------------------------------

    /** Interroge GetDeviceInformation (avec ou sans identifiants) et affiche le modèle. */
    fun fetchDeviceInfo(host: String, port: Int, user: String, pass: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _status.value = "GetDeviceInformation $host…"
            val url = serviceUrl(host, port)
            val resp = onvifPost(url, OnvifTools.ACTION_DEVICE_INFO,
                OnvifTools.getDeviceInformationBody(), user, pass)
            val text = describeDeviceInfo(resp)
            upsert(host) { it.copy(deviceInfo = text) }
            _status.value = "$host → $text"
        }
    }

    private fun describeDeviceInfo(resp: OnvifResponse): String {
        if (resp.body == null) return "unreachable (${resp.error ?: "no response"})"
        if (resp.httpCode == 401) return "401 Unauthorized"
        OnvifTools.soapFaultReason(resp.body)?.let { return "Fault: $it" }
        val d = OnvifTools.parseDeviceInformation(resp.body)
        return if (d.manufacturer.isEmpty() && d.model.isEmpty()) "HTTP ${resp.httpCode} (no device info)"
        else "${d.manufacturer} ${d.model} · fw ${d.firmware}".trim()
    }

    // ------------------------------------------------------------------
    // Audit : dictionnaire d'identifiants par défaut
    // ------------------------------------------------------------------

    /**
     * Teste le dictionnaire d'identifiants par défaut via ONVIF GetDeviceInformation.
     * S'arrête au premier couple valide. Même principe que l'attaque par
     * dictionnaire du module NFC — pour vérifier une config faible, pas plus.
     */
    fun auditDefaultCredentials(host: String, port: Int) {
        if (!_isBusy.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            val url = serviceUrl(host, port)
            var hit: CameraCredential? = null
            var faults = 0
            upsert(host) { it.copy(foundCredentials = "") }
            // Témoin sans identifiants : si la caméra répond déjà, tout couple « marcherait ».
            _status.value = "Audit $host: checking anonymous access…"
            val anon = onvifPost(url, OnvifTools.ACTION_DEVICE_INFO,
                OnvifTools.getDeviceInformationBody(), "", "")
            val abort = when {
                anon.body == null && anon.error != null -> "Audit $host: unreachable (${anon.error})."
                anon.body != null && isDeviceInfoSuccess(anon) ->
                    "$host answers GetDeviceInformation WITHOUT authentication; default passwords cannot be verified this way."
                anon.httpCode != 401 && anon.body?.contains("Envelope") != true ->
                    "Audit $host: no ONVIF service at $url (HTTP ${anon.httpCode}); nothing tested."
                else -> null
            }
            if (abort != null) {
                _status.value = abort
                AppLog.log("IpCamera", "Credential audit $host → not performed")
                _isBusy.value = false
                return@launch
            }
            for ((i, cred) in DEFAULT_CAMERA_CREDENTIALS.withIndex()) {
                ensureActive()
                _status.value = "Audit $host (${i + 1}/${DEFAULT_CAMERA_CREDENTIALS.size}): ${cred.username}:${cred.password.ifEmpty { "<empty>" }}"
                val resp = onvifPost(url, OnvifTools.ACTION_DEVICE_INFO,
                    OnvifTools.getDeviceInformationBody(), cred.username, cred.password)
                if (resp.body == null) {
                    if (resp.error != null) { faults++; if (faults >= 3) break } // hôte injoignable
                    continue
                }
                if (isDeviceInfoSuccess(resp)) {
                    val d = OnvifTools.parseDeviceInformation(resp.body)
                    hit = cred
                    upsert(host) { it.copy(
                        foundCredentials = "${cred.username}:${cred.password.ifEmpty { "<empty>" }} (${cred.vendor})",
                        deviceInfo = "${d.manufacturer} ${d.model} · fw ${d.firmware}".trim()) }
                    break
                }
            }
            _status.value = when {
                hit != null -> "WEAK: $host accepts default ${hit.username}:${hit.password.ifEmpty { "<empty>" }}"
                faults >= 3 -> "Audit $host aborted: host stopped answering; result inconclusive."
                else -> "No default credentials worked on $host (good, or non-ONVIF/hardened)."
            }
            AppLog.log("IpCamera", "Credential audit $host → ${if (hit != null) "weak default found" else "none"}")
            _isBusy.value = false
        }
    }

    private fun isDeviceInfoSuccess(resp: OnvifResponse): Boolean {
        val body = resp.body ?: return false
        if (resp.httpCode !in 200..299 || OnvifTools.soapFaultReason(body) != null) return false
        val d = OnvifTools.parseDeviceInformation(body)
        return d.manufacturer.isNotEmpty() || d.model.isNotEmpty()
    }

    // ------------------------------------------------------------------
    // Profils média (nécessaires au PTZ)
    // ------------------------------------------------------------------

    /** Récupère les tokens de profils média : indispensables pour piloter le PTZ. */
    fun fetchProfiles(host: String, port: Int, user: String, pass: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _status.value = "GetProfiles $host…"
            val resp = onvifPost(serviceUrl(host, port), OnvifTools.ACTION_GET_PROFILES,
                OnvifTools.getProfilesBody(), user, pass)
            if (resp.body == null) { _status.value = "GetProfiles: unreachable"; return@launch }
            val fault = OnvifTools.soapFaultReason(resp.body)
            val tokens = OnvifTools.parseProfileTokens(resp.body)
            upsert(host) { it.copy(profileTokens = tokens) }
            _status.value = when {
                fault != null -> "GetProfiles fault: $fault"
                tokens.isEmpty() -> "No profiles (HTTP ${resp.httpCode})"
                else -> "Profiles: ${tokens.joinToString(", ")}"
            }
        }
    }

    // ------------------------------------------------------------------
    // PTZ
    // ------------------------------------------------------------------

    /** ONVIF ContinuousMove : bouge en continu jusqu'à ptzStop(). */
    fun ptzMove(host: String, port: Int, user: String, pass: String, token: String,
                pan: Float, tilt: Float, zoom: Float) {
        viewModelScope.launch(Dispatchers.IO) {
            val profile = token.ifBlank { firstProfile(host) }
            if (profile.isBlank()) { _status.value = "PTZ: no profile token (run GetProfiles first)"; return@launch }
            val resp = onvifPost(serviceUrl(host, port), OnvifTools.ACTION_CONTINUOUS_MOVE,
                OnvifTools.continuousMoveBody(profile, pan, tilt, zoom), user, pass)
            _status.value = ptzResult(host, "move(p=$pan,t=$tilt,z=$zoom)", resp)
        }
    }

    /** ONVIF Stop : arrête pan/tilt et zoom. */
    fun ptzStop(host: String, port: Int, user: String, pass: String, token: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val profile = token.ifBlank { firstProfile(host) }
            if (profile.isBlank()) { _status.value = "PTZ: no profile token"; return@launch }
            val resp = onvifPost(serviceUrl(host, port), OnvifTools.ACTION_STOP,
                OnvifTools.stopBody(profile), user, pass)
            _status.value = ptzResult(host, "stop", resp)
        }
    }

    private fun ptzResult(host: String, what: String, resp: OnvifResponse): String {
        if (resp.body == null) return "PTZ $what: unreachable (${resp.error ?: "no response"})"
        OnvifTools.soapFaultReason(resp.body)?.let { return "PTZ $what fault: $it" }
        return if (resp.httpCode in 200..299) "PTZ $what OK ($host)" else "PTZ $what: HTTP ${resp.httpCode}"
    }

    private fun firstProfile(host: String): String =
        _cameras.value.firstOrNull { it.host == host }?.profileTokens?.firstOrNull() ?: ""

    // ------------------------------------------------------------------
    // Transport ONVIF (HTTP POST SOAP + WS-UsernameToken)
    // ------------------------------------------------------------------

    private data class OnvifResponse(val httpCode: Int, val body: String?, val error: String? = null)

    /** POST SOAP vers un endpoint ONVIF ; ajoute le jeton WS-Security si user non vide. */
    private fun onvifPost(url: String, action: String, body: String, user: String, pass: String): OnvifResponse {
        val header = if (user.isNotEmpty()) {
            val nonce = ByteArray(16).also { rng.nextBytes(it) }
            OnvifTools.securityHeader(user, pass, nonce, isoUtcNow())
        } else ""
        val envelope = OnvifTools.soapEnvelope(body, header)
        var connection: HttpURLConnection? = null
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connection = this
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 4000
                doOutput = true
                setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8; action=\"$action\"")
                setRequestProperty("SOAPAction", "\"$action\"")
            }
            conn.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }
            OnvifResponse(code, text)
        } catch (e: Exception) {
            OnvifResponse(0, null, e.message ?: e.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }

    private fun serviceUrl(host: String, port: Int): String {
        val existing = _cameras.value.firstOrNull { it.host == host }?.xaddr
        // XAddr de WS-Discovery si présent (endpoint exact) ; sinon on le construit.
        if (!existing.isNullOrBlank()) return existing
        val path = onvifPath.value.let { if (it.startsWith("/")) it else "/$it" }
        // Une IPv6 littérale doit être entre crochets dans une URL.
        val authority = if (host.count { it == ':' } > 1 && !host.startsWith("[")) "[$host]" else host
        return "http://$authority:$port$path"
    }

    fun clear() { _cameras.value = emptyList(); _status.value = "" }

    // ------------------------------------------------------------------
    // Utilitaires
    // ------------------------------------------------------------------

    private fun isOpen(host: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs); true }
    } catch (e: Exception) { false }

    private fun isoUtcNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(java.util.Date())

    /** Insère/mies à jour une caméra par hôte, en conservant l'ordre d'apparition. */
    private fun upsert(host: String, transform: (IpCamera) -> IpCamera) {
        // update() : plusieurs coroutines IO écrivent en parallèle.
        _cameras.update { current ->
            val list = current.toMutableList()
            val idx = list.indexOfFirst { it.host == host }
            if (idx >= 0) list[idx] = transform(list[idx])
            else list.add(transform(IpCamera(host)))
            list
        }
    }
}
