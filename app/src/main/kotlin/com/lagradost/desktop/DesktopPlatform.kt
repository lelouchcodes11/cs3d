package com.lagradost.desktop

import android.util.Log
import java.awt.Desktop
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.Locale

/** Operating system integration used by the ported app code */
object DesktopPlatform {
    private const val TAG = "DesktopPlatform"

    private val osIsWindows = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")

    @Volatile
    internal var isWindowsOverrideForTest: Boolean? = null

    val isWindows: Boolean
        get() = isWindowsOverrideForTest ?: osIsWindows
    val isMac = System.getProperty("os.name").lowercase(Locale.ROOT).contains("mac")

    /** Validates and normalizes an http/https URI string, returning null if invalid. */
    internal fun parseHttpUri(url: String): URI? {
        if (url.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Throwable) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return try {
            URI(uri.toASCIIString())
        } catch (_: Throwable) {
            null
        }
    }

    /** Validates and normalizes a mailto URI string, returning null if invalid. */
    internal fun parseMailtoUri(url: String): URI? {
        if (url.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Throwable) {
            return null
        }
        if (!uri.scheme.equals("mailto", ignoreCase = true)) return null
        if (uri.schemeSpecificPart.isNullOrBlank()) return null
        return try {
            URI(uri.toASCIIString())
        } catch (_: Throwable) {
            null
        }
    }

    /** Opens an http/https URL with the default browser of the OS */
    fun openExternalBrowser(url: String): Boolean {
        val uri = parseHttpUri(url)
        if (uri == null) {
            Log.w(TAG, "Refused non-http(s) or malformed URL")
            return false
        }
        val normalized = uri.toASCIIString()
        return try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(uri)
                true
            } else {
                openWithShell(normalized)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Desktop.browse failed for $normalized: $t")
            openWithShell(normalized)
        }
    }

    /** Opens a validated mailto URI with the OS default mail client */
    internal fun openMailto(uri: URI): Boolean {
        if (!uri.scheme.equals("mailto", ignoreCase = true) || uri.schemeSpecificPart.isNullOrBlank()) return false
        return try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MAIL)) {
                Desktop.getDesktop().mail(uri)
                true
            } else {
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Desktop.mail failed for ${uri.toASCIIString()}: $t")
            false
        }
    }

    /** Opens a file or folder with its default application */
    fun openFile(file: File): Boolean {
        return try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(file)
                true
            } else openWithShell(file.absolutePath)
        } catch (t: Throwable) {
            Log.w(TAG, "Desktop.open failed for $file: $t")
            openWithShell(file.absolutePath)
        }
    }

    /** Reveals [file] highlighted in the OS file manager (Explorer / Finder), or opens its parent folder. */
    fun revealInFileManager(file: File): Boolean {
        if (file.isDirectory) return openFile(file)
        if (file.isFile) {
            return try {
                when {
                    isWindows -> {
                        ProcessBuilder("explorer.exe", "/select,${file.absolutePath}").start()
                        true
                    }
                    isMac -> {
                        ProcessBuilder("open", "-R", file.absolutePath).start()
                        true
                    }
                    else -> openFile(file.parentFile ?: file)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "revealInFileManager failed for $file: $t")
                file.parentFile?.takeIf { it.isDirectory }?.let(::openFile) ?: false
            }
        }
        return file.parentFile?.takeIf { it.isDirectory }?.let(::openFile) ?: false
    }

    /** Copies plain [text] to the system clipboard, returning false on headless or unavailable clipboards. */
    fun copyToClipboard(text: String): Boolean = runCatching {
        val clipboard = java.awt.Toolkit.getDefaultToolkit().systemClipboard
        clipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
        true
    }.getOrDefault(false)

    /** Resolves a `file://` URI or plain path string into a local [File], or null for non-file schemes. */
    internal fun resolveUriToFile(uriOrPath: String?): File? {
        val raw = uriOrPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (raw.startsWith("file:", ignoreCase = true)) {
            return runCatching { File(URI(raw)) }.getOrNull()
        }
        if (raw.contains("://")) return null
        return File(raw)
    }

    private fun openWithShell(target: String): Boolean {
        return try {
            val cmd = when {
                isWindows -> arrayOf("rundll32", "url.dll,FileProtocolHandler", target)
                isMac -> arrayOf("open", target)
                else -> arrayOf("xdg-open", target)
            }
            ProcessBuilder(*cmd).start()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Could not open $target: $t")
            false
        }
    }

    @Volatile
    private var lastNetworkCheck = 0L

    @Volatile
    private var lastNetworkResult = true

    /** Cheap connectivity probe, cached for a few seconds */
    fun isNetworkAvailable(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastNetworkCheck < 5_000) return lastNetworkResult
        lastNetworkCheck = now
        lastNetworkResult = try {
            Socket().use { it.connect(InetSocketAddress("1.1.1.1", 443), 1500) }
            true
        } catch (_: Throwable) {
            try {
                Socket().use { it.connect(InetSocketAddress("8.8.8.8", 53), 1500) }
                true
            } catch (_: Throwable) {
                false
            }
        }
        return lastNetworkResult
    }

    /** The user's Downloads folder (Windows known folder, XDG_DOWNLOAD_DIR, ~/Downloads) */
    // -Dcloudstream.downloads=<folder>: a test copy never writes into the real Downloads folder (tools/hidden-desktop sets it)
    fun downloadsDir(): File = System.getProperty("cloudstream.downloads")?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: userFolder("Downloads", "{374DE290-123F-4565-9164-39C4925E467B}", "XDG_DOWNLOAD_DIR")

    fun videosDir(): File = userFolder("Videos", "My Video", "XDG_VIDEOS_DIR", macName = "Movies")

    fun musicDir(): File = userFolder("Music", "My Music", "XDG_MUSIC_DIR")

    fun picturesDir(): File = userFolder("Pictures", "My Pictures", "XDG_PICTURES_DIR")

    private fun userFolder(name: String, windowsShellValue: String, xdg: String, macName: String = name): File {
        val home = File(System.getProperty("user.home"))
        if (isWindows) {
            readWindowsShellFolder(windowsShellValue)?.let { return it }
        } else if (!isMac) {
            readXdgUserDir(xdg, home)?.let { return it }
        }
        return File(home, if (isMac) macName else name)
    }

    /** The answers of [readWindowsShellFolderNow]: cached per key after first lookup */
    private val shellFolders = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<File>>()
    private val envVarRegex = Regex("%([^%]+)%")

    private fun readWindowsShellFolder(value: String): File? =
        shellFolders.computeIfAbsent(value) { java.util.Optional.ofNullable(readWindowsShellFolderNow(it)) }.orElse(null)

    private fun readWindowsShellFolderNow(value: String): File? {
        return try {
            val keyPath = "Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\User Shell Folders"
            val root = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
            val raw = if (com.sun.jna.platform.win32.Advapi32Util.registryValueExists(root, keyPath, value)) {
                com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(root, keyPath, value)
            } else {
                null
            } ?: return null
            var path = raw.trim()
            if (path.isBlank()) return null
            if ('%' in path) {
                path = envVarRegex.replace(path) { m -> System.getenv(m.groupValues[1]) ?: m.value }
            }
            File(path).takeIf { path.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readXdgUserDir(key: String, home: File): File? {
        val config = File(System.getenv("XDG_CONFIG_HOME") ?: File(home, ".config").path, "user-dirs.dirs")
        if (!config.isFile) return null
        val line = config.readLines().firstOrNull { it.startsWith("$key=") } ?: return null
        val value = line.substringAfter('=').trim().removeSurrounding("\"").replace("\$HOME", home.path)
        return File(value)
    }
}
