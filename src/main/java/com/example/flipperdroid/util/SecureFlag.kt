package com.example.flipperdroid.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/** Retrouve l'Activity hôte en déroulant les ContextWrapper (null si absente). */
private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Nombre d'écrans sensibles présents par fenêtre (accès depuis le thread principal). */
private val secureCounts = java.util.WeakHashMap<Window, Int>()

/**
 * Active FLAG_SECURE sur la fenêtre de l'Activity tant que ce composable est présent :
 * captures d'écran, enregistrement et aperçu des tâches récentes sont bloqués.
 * Le flag est retiré quand le dernier composable appelant quitte la composition
 * (pendant une transition de navigation, deux écrans coexistent).
 */
@Composable
fun SecureWindow() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val window = context.findActivity()?.window
        if (window != null) {
            secureCounts[window] = (secureCounts[window] ?: 0) + 1
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (window != null) {
                val left = (secureCounts[window] ?: 1) - 1
                if (left <= 0) {
                    secureCounts.remove(window)
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    secureCounts[window] = left
                }
            }
        }
    }
}
