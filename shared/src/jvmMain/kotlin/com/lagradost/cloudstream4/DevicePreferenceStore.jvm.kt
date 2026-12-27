package com.lagradost.cloudstream4

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.lagradost.desktop.runtime.AndroidRuntime
import com.mihon.common.preference.AndroidPreferenceStore

/**
 * Same as the Android actual: settings live in the default SharedPreferences
 * ("<package>_preferences.xml"), shared with the rest of the app and with extensions.
 */
private val settingsLock = Any()
private var cachedContext: Context? = null
private var cachedSettings: AppSettings? = null

private fun getOrCreateAppSettings(context: Context): AppSettings {
    synchronized(settingsLock) {
        val existing = cachedSettings
        return if (existing != null && cachedContext === context) existing
        else AppSettings(context).also {
            cachedContext = context
            cachedSettings = it
        }
    }
}

/** Pre-initializes [AppSettings] off the UI thread so the first Settings visit pays zero setup cost. */
fun warmAppSettings() {
    getOrCreateAppSettings(AndroidRuntime.context)
}

@Composable
actual fun rememberAppSettings(): AppSettings {
    val context = AndroidRuntime.context
    return remember(context) { getOrCreateAppSettings(context) }
}

fun AppSettings(context: Context): AppSettings {
    return AppSettings(preferences = AndroidPreferenceStore(context))
}
