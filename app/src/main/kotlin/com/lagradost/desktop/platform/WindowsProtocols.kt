package com.lagradost.desktop.platform

import android.util.Log
import com.lagradost.desktop.DesktopPlatform
import java.io.File

/**
 * Registers URL protocol associations on Windows in HKCU\Software\Classes
 * (cloudstreamapp://, cloudstreamrepo://, cloudstreamsearch://, csshare:) as specified in WP10.2 / WP11.
 */
object WindowsProtocols {
    private const val TAG = "WindowsProtocols"
    val SCHEMES = listOf("cloudstreamapp", "cloudstreamrepo", "cloudstreamsearch", "csshare")

    /**
     * Registers URL protocol schemes in HKCU\Software\Classes so clicking links in browsers
     * forwards to the application.
     */
    fun registerCurrentExecutable() {
        if (!DesktopPlatform.isWindows) return

        try {
            val exePath = getExecutablePath() ?: return
            Log.i(TAG, "Registering URL protocols for executable: $exePath")

            for (scheme in SCHEMES) {
                registerScheme(scheme, exePath)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register URL protocol schemes: $t")
        }
    }

    fun getExecutablePath(): String? {
        try {
            val processPath = ProcessHandle.current().info().command().orElse(null)
            if (processPath != null && processPath.endsWith(".exe", ignoreCase = true) && !processPath.contains("java", ignoreCase = true)) {
                return processPath
            }
        } catch (_: Throwable) {
        }

        val javaHome = System.getProperty("java.home")
        if (javaHome != null) {
            val appDir = File(javaHome).parentFile
            if (appDir != null) {
                val possibleExe = File(appDir, "CloudStream.exe")
                if (possibleExe.isFile) return possibleExe.absolutePath
            }
        }

        return null
    }

    internal interface RegistryOps {
        fun getStringValue(keyPath: String, valueName: String): String?
        fun createKey(parentPath: String, keyName: String)
        fun setStringValue(keyPath: String, valueName: String, value: String)
    }

    private object WinRegistryOps : RegistryOps {
        private val root = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER

        override fun getStringValue(keyPath: String, valueName: String): String? =
            runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(root, keyPath, valueName) }.getOrNull()

        override fun createKey(parentPath: String, keyName: String) {
            com.sun.jna.platform.win32.Advapi32Util.registryCreateKey(root, parentPath, keyName)
        }

        override fun setStringValue(keyPath: String, valueName: String, value: String) {
            com.sun.jna.platform.win32.Advapi32Util.registrySetStringValue(root, keyPath, valueName, value)
        }
    }

    /**
     * Writes the scheme with the registry API. (It used to run `reg add`: Java does not escape the quotes inside an argument on
     * Windows, so the command value `"<exe>" "%1"` was "Invalid syntax", only the empty scheme keys were written, and Windows had
     * no program to hand `cloudstreamapp://` links to: AniList / MAL / Simkl logins never came back to the app.)
     *
     * Reads the existing command value first and skips all five writes when the scheme already points to [exePath].
     */
    internal fun registerScheme(scheme: String, exePath: String, ops: RegistryOps = WinRegistryOps): Boolean {
        return try {
            val base = "Software\\Classes\\$scheme"
            val command = "$base\\shell\\open\\command"
            val value = "\"$exePath\" \"%1\""
            val existing = ops.getStringValue(command, "")
            if (existing == value) {
                return false
            }
            ops.createKey("Software\\Classes", scheme)
            ops.setStringValue(base, "", "URL:$scheme Protocol")
            ops.setStringValue(base, "URL Protocol", "")
            ops.createKey(base, "shell\\open\\command")
            ops.setStringValue(command, "", value)
            // read back: a failed write must show in the log
            val written = ops.getStringValue(command, "")
            if (written == value) Log.i(TAG, "Registered protocol: $scheme -> $value") else Log.w(TAG, "Protocol $scheme reads back as $written")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register scheme $scheme: $t")
            false
        }
    }
}
