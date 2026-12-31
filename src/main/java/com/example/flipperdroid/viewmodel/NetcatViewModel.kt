package com.example.flipperdroid.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * « Netcat » : client/serveur TCP, envoi UDP, et un petit serveur HTTP de fichiers
 * (livraison de payload / listeners en pentest LAN). Sans root.
 */
class NetcatViewModel(app: Application) : AndroidViewModel(app) {

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val _httpInfo = MutableStateFlow("")
    val httpInfo: StateFlow<String> = _httpInfo

    /** Connexion ou écoute en cours (même sans client) : permet de l'arrêter. */
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active

    // socket, serverSocket, out et session sont protégés par lock.
    private val lock = Any()
    private var socket: Socket? = null
    private var serverSocket: ServerSocket? = null
    @Volatile private var out: OutputStream? = null
    private var session = 0
    private var connJob: Job? = null

    @Volatile private var httpServer: ServerSocket? = null

    private fun appendLog(line: String) { _log.update { (it + line).takeLast(300) } }

    fun clearLog() { _log.value = emptyList() }

    // --- TCP client ---
    fun tcpConnect(host: String, port: Int) {
        if (_active.value) { appendLog("[already connected or connecting]"); return }
        val s = Socket()
        // Enregistré avant connect() : disconnect() peut ainsi l'interrompre.
        val id = synchronized(lock) { socket = s; _active.value = true; ++session }
        connJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                s.connect(InetSocketAddress(host.trim(), port), 5000)
                if (!attach(id, s)) return@launch
                appendLog("[connected to $host:$port]")
                readLoop(s)
            } catch (e: Exception) {
                if (isCurrent(id)) appendLog("[connect error: ${e.message}]")
            } finally {
                try { s.close() } catch (_: Exception) {}
                endSession(id)
            }
        }
    }

    // --- TCP listener ---
    fun tcpListen(port: Int) {
        if (_active.value) { appendLog("[busy]"); return }
        val id = synchronized(lock) { _active.value = true; ++session }
        connJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val srv = ServerSocket(port)
                val registered = synchronized(lock) {
                    if (id == session) { serverSocket = srv; true } else false
                }
                if (!registered) { srv.close(); return@launch }
                appendLog("[listening on 0.0.0.0:$port]")
                val c = srv.accept()
                if (!attach(id, c)) return@launch
                appendLog("[client ${c.inetAddress?.hostAddress} connected]")
                readLoop(c)
            } catch (e: Exception) {
                if (isCurrent(id)) appendLog("[listen error: ${e.message}]")
            } finally {
                endSession(id)
            }
        }
    }

    private fun isCurrent(id: Int) = synchronized(lock) { id == session }

    /** Associe le socket à la session ; le ferme si elle a été abandonnée entre-temps. */
    private fun attach(id: Int, s: Socket): Boolean = synchronized(lock) {
        if (id != session) {
            try { s.close() } catch (_: Exception) {}
            false
        } else {
            socket = s; out = s.getOutputStream(); _connected.value = true
            true
        }
    }

    private fun readLoop(s: Socket) {
        try {
            val input = s.getInputStream()
            val buf = ByteArray(2048)
            // disconnect() ferme le socket -> input.read lève une exception -> on sort.
            while (!s.isClosed) {
                val n = input.read(buf)
                if (n < 0) break
                appendLog("< " + String(buf, 0, n, Charsets.UTF_8).trimEnd('\n', '\r'))
            }
        } catch (_: Exception) {
        } finally {
            appendLog("[disconnected]")
        }
    }

    /** Ferme la session [id] si elle est toujours la session courante. */
    private fun endSession(id: Int) = synchronized(lock) {
        if (id == session) closeConn()
    }

    fun send(text: String) {
        val o = out ?: run { appendLog("[not connected]"); return }
        viewModelScope.launch(Dispatchers.IO) {
            try { o.write((text + "\n").toByteArray(Charsets.UTF_8)); o.flush(); appendLog("> $text") }
            catch (e: Exception) { appendLog("[send error: ${e.message}]") }
        }
    }

    fun disconnect() {
        if (!_active.value) return
        synchronized(lock) { session++; closeConn() }
        connJob?.cancel(); connJob = null
        appendLog("[closed]")
    }

    /** À appeler avec [lock] tenu. */
    private fun closeConn() {
        try { out?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        out = null; socket = null; serverSocket = null
        _connected.value = false
        _active.value = false
    }

    // --- UDP ---
    fun udpSend(host: String, port: Int, text: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                DatagramSocket().use { ds ->
                    val data = text.toByteArray(Charsets.UTF_8)
                    ds.send(DatagramPacket(data, data.size, InetAddress.getByName(host.trim()), port))
                }
                appendLog("[udp -> $host:$port] $text")
            } catch (e: Exception) { appendLog("[udp error: ${e.message}]") }
        }
    }

    // --- HTTP file server (serves the app's external files dir) ---
    fun startHttp(port: Int) {
        if (httpServer != null) { appendLog("[http already running]"); return }
        // Seul un sous-dossier dédié est servi : la racine contenait les dumps NFC (clés),
        // les journaux et le wardriving (GPS), exposés sans authentification sur le LAN.
        val root = getApplication<Application>().getExternalFilesDir(null)
            ?: getApplication<Application>().filesDir
        val base = File(root, "served").apply { mkdirs() }
        // Créé non lié : stopHttp() peut le fermer à tout moment, même avant bind().
        val srv = try { ServerSocket() } catch (e: Exception) { _httpInfo.value = "HTTP error: ${e.message}"; return }
        httpServer = srv
        Thread {
            try {
                srv.reuseAddress = true
                srv.bind(InetSocketAddress(port))
                _httpInfo.value = "http://${localIp()}:$port  (serving ${base.absolutePath} — readable by anyone on this network)"
                appendLog("[http server on :$port, serving only ${base.name}/]")
                while (!srv.isClosed) {
                    val client = try { srv.accept() } catch (e: Exception) { break }
                    // Un client muet ne doit pas bloquer le serveur indéfiniment.
                    try { client.soTimeout = 5000; serveHttp(client, base) }
                    catch (_: Throwable) {}
                    finally { try { client.close() } catch (_: Exception) {} }
                }
            } catch (e: Exception) {
                // Fermé par stopHttp() : ce n'est pas une erreur.
                if (httpServer === srv) _httpInfo.value = "HTTP error: ${e.message}"
            } finally {
                try { srv.close() } catch (_: Exception) {}
                if (httpServer === srv) httpServer = null
            }
        }.start()
    }

    fun stopHttp() {
        val srv = httpServer ?: run { _httpInfo.value = ""; return }
        httpServer = null
        try { srv.close() } catch (_: Exception) {}
        _httpInfo.value = ""
        appendLog("[http stopped]")
    }

    private fun serveHttp(client: Socket, base: File) {
        val reader = client.getInputStream().bufferedReader()
        val requestLine = reader.readLine() ?: return
        val path = requestLine.split(" ").getOrNull(1)?.substringBefore('?') ?: "/"
        val decoded = java.net.URLDecoder.decode(path, "UTF-8").removePrefix("/")
        val target = File(base, decoded)
        val out = client.getOutputStream()
        // Empêche la traversée de répertoire hors de base (y compris un dossier frère
        // dont le nom commence pareil, ex. "served2").
        val basePath = base.canonicalPath
        val targetPath = target.canonicalPath
        if (targetPath != basePath && !targetPath.startsWith(basePath + File.separator)) {
            out.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray()); return
        }
        if (target.isDirectory || decoded.isEmpty()) {
            val dir = if (decoded.isEmpty()) base else target
            val items = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
            val html = StringBuilder("<html><body><h3>${dir.name.ifEmpty { "/" }}</h3><ul>")
            items.forEach {
                val rel = it.relativeTo(base).path.split(File.separatorChar)
                    .joinToString("/") { seg -> java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20") }
                val href = "/" + rel + (if (it.isDirectory) "/" else "")
                html.append("<li><a href=\"$href\">${escapeHtml(it.name)}${if (it.isDirectory) "/" else " (${it.length()} B)"}</a></li>")
            }
            html.append("</ul></body></html>")
            val bytes = html.toString().toByteArray()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(bytes)
        } else if (target.isFile) {
            // Flux continu : readBytes() d'un gros fichier provoquait un OutOfMemoryError.
            val size = target.length()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: $size\r\nConnection: close\r\n\r\n").toByteArray())
            target.inputStream().use { it.copyTo(out) }
            appendLog("[http] served ${target.name} ($size B) to ${client.inetAddress?.hostAddress}")
        } else {
            out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
        }
        out.flush()
    }

    private fun escapeHtml(v: String) = v.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    private fun localIp(): String {
        try {
            // Wi-Fi d'abord : l'adresse mobile n'est pas joignable depuis le LAN.
            NetworkInterface.getNetworkInterfaces().toList()
                .sortedByDescending { it.name.startsWith("wlan") }
                .forEach { nif ->
                nif.inetAddresses.toList().forEach { addr ->
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) return addr.hostAddress ?: "?"
                }
            }
        } catch (_: Exception) {}
        return "?"
    }

    override fun onCleared() {
        super.onCleared()
        disconnect()
        stopHttp()
    }
}
