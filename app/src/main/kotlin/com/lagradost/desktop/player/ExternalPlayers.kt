package com.lagradost.desktop.player

import android.util.Log
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.DesktopPlatform
import java.io.File

/**
 * Hands a link over to another program: VLC (found through its install registry entry, Program Files or PATH), mpv (the one chosen in Settings > Player,
 * or found in its usual places) or the default browser. Used by the episode menu and the default player setting ([com.lagradost.desktop.player.DesktopVlcAction]) and by the
 * player's "Open in" menu.
 */
object ExternalPlayers {
    private const val TAG = "ExternalPlayers"

    const val VLC_PAGE = "https://www.videolan.org/vlc/"
    const val MPV_PAGE = "https://mpv.io/installation/"

    /** Where an external player can be handed a link: the player menu's "Open in" rows */
    enum class Target { Vlc, Mpv, Energy, Browser, PotPlayer }

    /** Changes when the mpv chosen in Settings > Player does (the row that shows it reads this) */
    val mpvVersion = androidx.compose.runtime.mutableIntStateOf(0)

    private const val MPV_PATH_KEY = "external_mpv_path_key"

    private fun prefs() = com.lagradost.desktop.runtime.AndroidRuntime.applicationContext?.let { androidx.preference.PreferenceManager.getDefaultSharedPreferences(it) }

    /** The mpv.exe the user chose, or empty */
    fun chosenMpv(): String = runCatching { prefs()?.getString(MPV_PATH_KEY, "") }.getOrNull().orEmpty()

    fun setMpvPath(path: String?) {
        prefs()?.edit()?.putString(MPV_PATH_KEY, path.orEmpty())?.apply()
        mpvVersion.intValue++
    }

    /** The mpv to use: the one chosen in Settings (while it exists), else the first one found where mpv is usually installed; null when there is none */
    fun mpvPath(): File? = chosenMpv().takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile && (DesktopPlatform.isWindows || it.canExecute()) } ?: findMpv()

    private val UNIX_MPV_DIRS = listOf(
        "/usr/bin",
        "/usr/local/bin",
        "/opt/homebrew/bin",
        "/snap/bin",
        "/var/lib/flatpak/exports/bin",
    )

    /** On Windows: mpv.exe in the registry's App Paths, on PATH, and standard install folders; on Unix: executable mpv on PATH or standard binary directories */
    fun findMpv(): File? {
        if (!DesktopPlatform.isWindows) return findUnixMpv()
        val names = listOf("mpv.exe", "mpvnet.exe")
        val candidates = ArrayList<File>()
        runCatching {
            for (hive in listOf(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, com.sun.jna.platform.win32.WinReg.HKEY_LOCAL_MACHINE)) for (exe in names) {
                val key = "SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\$exe"
                if (!com.sun.jna.platform.win32.Advapi32Util.registryKeyExists(hive, key)) continue
                runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(hive, key, "") }.getOrNull()?.trim('"')?.takeIf { it.isNotBlank() }?.let { candidates += File(it) }
            }
        }
        System.getenv("PATH")?.split(File.pathSeparator)?.forEach { dir -> if (dir.isNotBlank()) names.forEach { candidates += File(dir.trim('"'), it) } }
        val home = System.getProperty("user.home")
        val local = System.getenv("LOCALAPPDATA")
        val roots = listOfNotNull(
            local?.let { "$it\\Microsoft\\WinGet\\Links" }, local?.let { "$it\\Programs\\mpv" }, local?.let { "$it\\Programs\\mpv.net" },
            home?.let { "$it\\scoop\\shims" }, home?.let { "$it\\scoop\\apps\\mpv\\current" }, home?.let { "$it\\mpv" },
            (System.getenv("ChocolateyInstall") ?: "C:\\ProgramData\\chocolatey") + "\\bin",
            System.getenv("ProgramFiles")?.let { "$it\\mpv" }, System.getenv("ProgramFiles")?.let { "$it\\mpv.net" }, System.getenv("ProgramFiles(x86)")?.let { "$it\\mpv" },
            "C:\\mpv",
        )
        for (root in roots) names.forEach { candidates += File(root, it) }
        return candidates.firstOrNull { it.isFile }
    }

    /** Searches [pathEnv], ~/.local/bin, and [standardDirs] for an executable `mpv` binary on non-Windows hosts */
    internal fun findUnixMpv(
        pathEnv: String? = System.getenv("PATH"),
        home: String? = System.getProperty("user.home"),
        standardDirs: List<String> = UNIX_MPV_DIRS,
    ): File? {
        val candidates = ArrayList<File>()
        pathEnv?.split(File.pathSeparator)?.forEach { raw ->
            val dir = raw.trim().trim('"')
            if (dir.isNotBlank()) candidates += File(dir, "mpv")
        }
        home?.takeIf { it.isNotBlank() }?.let { candidates += File(File(it, ".local/bin"), "mpv") }
        for (dir in standardDirs) {
            if (dir.isNotBlank()) candidates += File(dir, "mpv")
        }
        return candidates.firstOrNull { it.isFile && it.canExecute() }
    }

    private const val HEADER_NAME_SYMBOLS = "!#\$%&'*+-.^_`|~"

    /** Validates an HTTP header field name against RFC 7230 token characters (rejects CR, LF, NUL, colons, whitespace, and delimiters) */
    private fun isValidHeaderName(name: String): Boolean =
        name.isNotEmpty() && name.all { c ->
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in HEADER_NAME_SYMBOLS
        }

    /** Strips CR, LF, and NUL control characters from HTTP header values passed to external player CLI flags */
    private fun sanitizeHeaderValue(value: String): String =
        buildString(value.length) {
            for (c in value) {
                if (c != '\r' && c != '\n' && c != '\u0000') append(c)
            }
        }

    private fun resolveUserAgent(headers: Map<String, String>): String =
        headers.entries.firstOrNull { it.key.equals("User-Agent", true) }
            ?.value
            ?.let(::sanitizeHeaderValue)
            ?.takeIf { it.isNotBlank() }
            ?: sanitizeHeaderValue(com.lagradost.cloudstream3.USER_AGENT)

    private fun resolveReferer(headers: Map<String, String>, linkReferer: String): String? =
        headers.entries.firstOrNull { it.key.equals("Referer", true) }
            ?.value
            ?.let(::sanitizeHeaderValue)
            ?.takeIf { it.isNotBlank() }
            ?: sanitizeHeaderValue(linkReferer).takeIf { it.isNotBlank() }

    /** Only allowed http:// and https:// URLs without leading '-', NUL, or newlines may be handed to external players */
    internal fun isAllowedPlaybackUrl(url: String): Boolean =
        com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedPlaybackUrl(url, allowOwnTorrent = true)

    /** Validates regular links and [com.lagradost.cloudstream3.utils.ExtractorLinkPlayList] items for external players. */
    internal fun isAllowedPlaybackLink(link: ExtractorLink): Boolean =
        VideoProxyRouter.isAllowedLink(link, allowOwnTorrent = true)

    /** What mpv can play: plain files, HLS and DASH (no protected streams) */
    fun mpvCanPlay(link: ExtractorLink): Boolean =
        (link.type == ExtractorLinkType.VIDEO || link.type == ExtractorLinkType.M3U8 || link.type == ExtractorLinkType.DASH) &&
            link !is com.lagradost.cloudstream3.utils.DrmExtractorLink &&
            isAllowedPlaybackLink(link)

    /**
     * The command line that starts mpv on [link]: for unintercepted links the headers go to mpv itself (it sends them with every request, segments included),
     * while intercepted links are routed through the matching local loopback proxy via [VideoProxyRouter]; every subtitle file is loaded, the title is shown,
     * and it starts at [startSeconds].
     */
    @JvmOverloads
    fun mpvCommand(
        exe: File,
        link: ExtractorLink,
        title: String?,
        subtitleFiles: List<File> = emptyList(),
        startSeconds: Double? = null,
        extraArgs: List<String> = emptyList(),
        interceptor: okhttp3.Interceptor? = VideoProxyRouter.resolveInterceptor(link),
    ): List<String> {
        require(isAllowedPlaybackLink(link)) { "Unsupported external player URL" }
        val ua = resolveUserAgent(link.headers)
        val referer = resolveReferer(link.headers, link.referer)
        val encoded = com.lagradost.desktop.net.UrlFix.encode(link.url)
        val isPlaylist = link is com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
        val allowHttpProxy = com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(encoded)
        val probedType = if (!isPlaylist && allowHttpProxy) {
            VideoProxyRouter.probeManifestType(link, VideoProxyRouter.normalizeHeaders(link), interceptor)
        } else null
        val proxied = isPlaylist || ((interceptor != null || probedType != null) && allowHttpProxy)
        val address = if (proxied) {
            VideoProxyRouter.wrap(
                link,
                interceptor = interceptor,
                forcedType = probedType,
                proxyMedia = needsHeaders(link),
            )
        } else {
            encoded
        }
        val command = ArrayList<String>()
        command += exe.absolutePath
        command += "--no-terminal"
        // the link is the video: mpv's own hook must not hand it to yt-dlp first (a slow detour that can pick another stream)
        command += "--ytdl=no"
        if (!proxied) {
            if (ua.isNotBlank()) command += "--user-agent=$ua"
            if (referer != null) command += "--referrer=$referer"
            for ((name, value) in link.headers) {
                if (name.equals("User-Agent", true) || name.equals("Referer", true)) continue
                if (!isValidHeaderName(name)) continue
                val cleanValue = sanitizeHeaderValue(value)
                if (cleanValue.isBlank()) continue
                command += "--http-header-fields-append=$name: $cleanValue"
            }
        }
        title?.replace("\"", "'")?.takeIf { it.isNotBlank() }?.let { command += "--force-media-title=$it" }
        for (track in link.audioTracks) {
            if (!isAllowedPlaybackUrl(track.url)) continue
            val audioAddress = VideoProxyRouter.wrapAudioTrack(link, track, interceptor = interceptor)
            command += "--audio-file=$audioAddress"
        }
        for (file in subtitleFiles) command += "--sub-file=${file.absolutePath}"
        if (startSeconds != null && startSeconds > 5) command += "--start=${startSeconds.toInt()}"
        command += extraArgs
        command += "--"
        command += address
        return command
    }

    /** Starts mpv with [link] (see [mpvCommand]); when [onProgress] is provided, attaches an IPC pipe to sync playback progress back. */
    fun openInMpv(
        link: ExtractorLink,
        title: String?,
        subtitles: List<SubtitleData> = emptyList(),
        startSeconds: Double? = null,
        exe: File? = mpvPath(),
        extraArgs: List<String> = emptyList(),
        onProgress: ((positionMs: Long, durationMs: Long) -> Unit)? = null,
    ): Outcome {
        if (!isAllowedPlaybackLink(link)) return Outcome(false, "mpv can only open http and https links")
        val mpv = exe ?: return Outcome(false, "mpv is not installed")
        if (!mpvCanPlay(link)) return Outcome(false, "mpv can not play this kind of link (protected streams). Use the in-app player.")
        val ipcPath = if (onProgress != null && extraArgs.none { it.startsWith("--input-ipc-server=") }) {
            ExternalMpvSync.newIpcPath()
        } else {
            null
        }
        val effectiveArgs = if (ipcPath != null) extraArgs + "--input-ipc-server=$ipcPath" else extraArgs
        val command = mpvCommand(mpv, link, title, subtitleFiles(subtitles, 4), startSeconds, effectiveArgs)
        return try {
            Log.i(TAG, "mpv: ${command.drop(1).joinToString(" ").take(400)}")
            val proc = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if (ipcPath != null && onProgress != null) {
                ExternalMpvSync.trackProcess(proc, ipcPath, onProgress = onProgress)
            }
            Outcome(true)
        } catch (t: Throwable) {
            Log.w(TAG, "mpv did not start: $t")
            Outcome(false, "mpv did not start: ${t.message}")
        }
    }


    /** The full path of vlc (vlc.exe on Windows, executable vlc on Unix), or null when VLC is not installed */
    fun vlcPath(): File? {
        if (!DesktopPlatform.isWindows) return findUnixVlc()
        val candidates = ArrayList<File>()
        runCatching {
            val hives = listOf(com.sun.jna.platform.win32.WinReg.HKEY_LOCAL_MACHINE, com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER)
            for (hive in hives) for (key in listOf("SOFTWARE\\VideoLAN\\VLC", "SOFTWARE\\WOW6432Node\\VideoLAN\\VLC")) {
                if (!com.sun.jna.platform.win32.Advapi32Util.registryKeyExists(hive, key)) continue
                val dir = runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(hive, key, "InstallDir") }.getOrNull()
                if (!dir.isNullOrBlank()) candidates += File(dir, "vlc.exe")
                val exe = runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(hive, key, "") }.getOrNull()
                if (!exe.isNullOrBlank()) candidates += File(exe)
            }
        }
        for (env in listOf("ProgramFiles", "ProgramFiles(x86)", "ProgramW6432", "LOCALAPPDATA")) {
            System.getenv(env)?.let { candidates += File(it, "VideoLAN\\VLC\\vlc.exe"); candidates += File(it, "Programs\\VideoLAN\\VLC\\vlc.exe") }
        }
        System.getenv("PATH")?.split(File.pathSeparator)?.forEach { candidates += File(it, "vlc.exe") }
        return candidates.firstOrNull { it.isFile }
    }

    /** Searches [pathEnv], ~/.local/bin, and [standardDirs] for an executable `vlc` binary on non-Windows hosts */
    internal fun findUnixVlc(
        pathEnv: String? = System.getenv("PATH"),
        home: String? = System.getProperty("user.home"),
        standardDirs: List<String> = UNIX_MPV_DIRS,
    ): File? {
        val candidates = ArrayList<File>()
        pathEnv?.split(File.pathSeparator)?.forEach { raw ->
            val dir = raw.trim().trim('"')
            if (dir.isNotBlank()) candidates += File(dir, "vlc")
        }
        home?.takeIf { it.isNotBlank() }?.let { candidates += File(File(it, ".local/bin"), "vlc") }
        for (dir in standardDirs) {
            if (dir.isNotBlank()) candidates += File(dir, "vlc")
        }
        return candidates.firstOrNull { it.isFile && it.canExecute() }
    }

    /** What VLC can play: plain files and HLS (no DASH, no DRM) */
    fun vlcCanPlay(link: ExtractorLink): Boolean =
        (link.type == ExtractorLinkType.VIDEO || link.type == ExtractorLinkType.M3U8) &&
            link !is com.lagradost.cloudstream3.utils.DrmExtractorLink &&
            isAllowedPlaybackLink(link)

    class Outcome(val ok: Boolean, val message: String? = null)

    internal fun vlcCommand(
        exe: File,
        address: String,
        ua: String,
        referer: String?,
        title: String?,
        subtitleFile: File?,
        startSeconds: Double?,
        extraArgs: List<String> = emptyList(),
    ): List<String> {
        val cleanUa = sanitizeHeaderValue(ua).takeIf { it.isNotBlank() }
            ?: sanitizeHeaderValue(com.lagradost.cloudstream3.USER_AGENT)
        val cleanReferer = referer?.let(::sanitizeHeaderValue)?.takeIf { it.isNotBlank() }
        val command = ArrayList<String>()
        command += exe.absolutePath
        if (cleanUa.isNotBlank()) command += "--http-user-agent=$cleanUa"
        if (cleanReferer != null) command += "--http-referrer=$cleanReferer"
        title?.replace("\"", "'")?.takeIf { it.isNotBlank() }?.let { command += "--meta-title=$it" }
        subtitleFile?.let { command += "--sub-file=${it.absolutePath}" }
        if (startSeconds != null && startSeconds > 5) command += "--start-time=${startSeconds.toInt()}"
        command += extraArgs
        command += "--"
        command += address
        return command
    }

    internal fun vlcCommand(
        vlc: File,
        link: ExtractorLink,
        title: String?,
        subtitleFile: File? = null,
        startSeconds: Double? = null,
        extraArgs: List<String> = emptyList(),
        interceptor: okhttp3.Interceptor? = VideoProxyRouter.resolveInterceptor(link),
    ): List<String> {
        require(isAllowedPlaybackLink(link)) { "Unsupported external player URL" }
        val ua = resolveUserAgent(link.headers)
        val referer = resolveReferer(link.headers, link.referer)
        val others = link.headers.filterKeys { !it.equals("User-Agent", true) && !it.equals("Referer", true) }
        val encoded = com.lagradost.desktop.net.UrlFix.encode(link.url)
        val isPlaylist = link is com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
        val allowHttpProxy = com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(encoded)
        val probedType = if (!isPlaylist && allowHttpProxy) {
            VideoProxyRouter.probeManifestType(link, VideoProxyRouter.normalizeHeaders(link), interceptor)
        } else null
        val address = if (isPlaylist || ((others.isNotEmpty() || interceptor != null || probedType != null) && allowHttpProxy)) {
            VideoProxyRouter.wrap(
                link,
                interceptor = interceptor,
                forcedType = probedType,
                proxyMedia = others.isNotEmpty(),
            )
        } else {
            encoded
        }
        return vlcCommand(vlc, address, ua, referer, title, subtitleFile, startSeconds, extraArgs)
    }

    /**
     * Starts VLC with [link] (its referer and user agent as VLC options; other headers or video interceptors through the app's own
     * loopback proxies) and, when given, the first of [subtitles] that downloads.
     */
    @JvmOverloads
    fun openInVlc(
        link: ExtractorLink,
        title: String?,
        subtitles: List<SubtitleData> = emptyList(),
        startSeconds: Double? = null,
        extraArgs: List<String> = emptyList(),
        exe: File? = vlcPath(),
    ): Outcome {
        if (!isAllowedPlaybackLink(link)) return Outcome(false, "VLC can only open http and https links")
        val vlc = exe ?: return Outcome(false, "VLC is not installed")
        if (!vlcCanPlay(link)) return Outcome(false, "VLC can not play this kind of link (DASH or protected streams). Use the in-app player.")
        val command = vlcCommand(vlc, link, title, subtitleFile(subtitles), startSeconds, extraArgs)
        return try {
            Log.i(TAG, "VLC: ${command.drop(1).joinToString(" ").take(300)}")
            ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            Outcome(true)
        } catch (t: Throwable) {
            Log.w(TAG, "VLC did not start: $t")
            Outcome(false, "VLC did not start: ${t.message}")
        }
    }

    fun openInPotPlayer(link: ExtractorLink): Outcome {
        if (!vlcCanPlay(link)) return Outcome(false, "PotPlayer needs a video or HLS link")
        val exe = listOfNotNull(System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"))
            .flatMap { root -> listOf("PotPlayerMini64.exe", "PotPlayerMini.exe").map { File(root, "DAUM/PotPlayer/$it") } }
            .firstOrNull { it.isFile } ?: return Outcome(false, "PotPlayer is not installed")
        return try {
            val address = VideoProxyRouter.wrap(link, proxyMedia = true)
            ProcessBuilder(exe.absolutePath, address).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            Outcome(true)
        } catch (e: Exception) {
            Outcome(false, "Could not start PotPlayer")
        }
    }

    // ------------------------------------------------------------------ Energy Media Player (Microsoft Store)

    /** The Store page of Energy Media Player (DimitrovDev) */
    const val ENERGY_STORE = "https://apps.microsoft.com/detail/9P9ZH5FL1BFK"
    /** The free Energy Media Player (Store 9P9ZH5FL1BFK) */
    const val ENERGY_FAMILY = "6615IvanDimitrov89.EnergyPlayer_1gdjqnh0agk8c"
    /** The paid "Energy Media Player for Windows" (Store 9PB80MGK67RF, same developer and permissions): a package of its own */
    const val ENERGY_PAID_FAMILY = "6615IvanDimitrov89.5586876157212_1gdjqnh0agk8c"
    /** The paid one first: someone who bought it and kept the free one means the one they paid for */
    private val ENERGY_FAMILIES = listOf(ENERGY_PAID_FAMILY, ENERGY_FAMILY)

    /**
     * The installed Energy as its package family, or null. A Store app has no exe to find; its folder under Packages is there for the person who installed
     * it, and the free one also puts its command alias in WindowsApps. (The alias is not used to open videos: Energy ignores a link given on its
     * command line and reopens the last thing it played.)
     */
    fun energyFamily(): String? {
        if (!DesktopPlatform.isWindows) return null
        val local = System.getenv("LOCALAPPDATA") ?: return null
        ENERGY_FAMILIES.firstOrNull { File(File(local, "Packages"), it).isDirectory }?.let { return it }
        // the alias is a special link Java does not see as a file (exists() is false): it is looked for in the folder listing
        return if (File(File(local, "Microsoft"), "WindowsApps").list()?.any { it.equals("EnergyPlayer.exe", true) } == true) ENERGY_FAMILY else null
    }

    fun energyInstalled(): Boolean = energyFamily() != null

    /**
     * What Windows starts for [family]: "family!appId", the app id read from the installed package's entry in the registry (each app of a package is a
     * key under it; the free player's is "App"). "App" when it can not be read.
     */
    internal fun energyAumid(family: String): String {
        val id = energyAppId(family)
        if (id == null) Log.i(TAG, "Energy: app id of $family not found in the registry, trying App")
        return "$family!${id ?: "App"}"
    }

    /** The app id of [family] as the registry lists it for the installed package, or null */
    internal fun energyAppId(family: String): String? {
        val base = "Software\\Classes\\Local Settings\\Software\\Microsoft\\Windows\\CurrentVersion\\AppModel\\Repository\\Packages"
        return runCatching {
            val hkcu = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
            val full = com.sun.jna.platform.win32.Advapi32Util.registryGetKeys(hkcu, base)
                .firstOrNull { it.startsWith(family.substringBefore('_') + "_") && it.endsWith("_" + family.substringAfterLast('_')) } ?: return@runCatching null
            com.sun.jna.platform.win32.Advapi32Util.registryGetKeys(hkcu, "$base\\$full").let { apps -> apps.firstOrNull { it == "App" } ?: apps.firstOrNull() }
        }.getOrNull()
    }

    /** What Energy can play: plain files and HLS (no DASH, no protected streams) */
    fun energyCanPlay(link: ExtractorLink): Boolean =
        (link.type == ExtractorLinkType.VIDEO || link.type == ExtractorLinkType.M3U8) &&
            link !is com.lagradost.cloudstream3.utils.DrmExtractorLink &&
            isAllowedPlaybackLink(link)

    /** Whether the link needs headers sent with it (anything but the default user agent): Energy can not send any, so the app's proxy must */
    fun needsHeaders(link: ExtractorLink): Boolean =
        link.referer.isNotBlank() || link.headers.any { (k, v) -> v.isNotBlank() && !(k.equals("User-Agent", true) && v == com.lagradost.cloudstream3.USER_AGENT) }

    /**
     * Whether Windows lets Energy reach this PC's own addresses (127.0.0.1, where the app's header-adding servers listen). Store apps are kept off
     * them unless exempted ("CheckNetIsolation LoopbackExempt"); reading the list needs no admin.
     */
    fun energyLoopbackAllowed(): Boolean = runCatching {
        val p = ProcessBuilder("CheckNetIsolation.exe", "LoopbackExempt", "-s").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        out.contains(energyFamily() ?: ENERGY_FAMILY, ignoreCase = true)
    }.getOrDefault(false)

    /** Asks Windows (an admin prompt the person answers) to let Energy reach the app's servers on this PC; true when the prompt was shown */
    fun allowEnergyLoopback(): Boolean = runCatching {
        val r = com.sun.jna.platform.win32.Shell32.INSTANCE.ShellExecute(null, "runas", "CheckNetIsolation.exe", "LoopbackExempt -a -n=${energyFamily() ?: ENERGY_FAMILY}", null, 0)
        r.toLong() > 32
    }.getOrDefault(false)

    /** [Outcome.message] when the link needs headers or a video interceptor and Windows keeps Energy off the app's servers ([com.lagradost.desktop.ui.ExternalPlayerHints.energyNeedsLoopback]) */
    const val ENERGY_LOOPBACK = "energy-loopback"

    internal var energyInstalledCheck: () -> Boolean = ::energyInstalled
    internal var energyLoopbackCheck: () -> Boolean = ::energyLoopbackAllowed
    internal var energyActivator: (String, String) -> Unit = { aumid, path -> WinActivation.activateForFile(aumid, path) }

    /**
     * Opens [link] in Energy Media Player. Energy takes no link on its command line, but it plays the entries of a playlist file it is opened with,
     * so the link goes into a one-line .m3u that Windows hands to Energy (IApplicationActivationManager.ActivateForFile with Energy's app id).
     * Links that need headers or a video interceptor go through the app's HLS or range server, which Energy can reach only once it is exempted from loopback isolation.
     */
    fun openInEnergy(link: ExtractorLink, title: String?): Outcome {
        if (!isAllowedPlaybackLink(link)) return Outcome(false, "Energy can only open public http and https links")
        if (!energyInstalledCheck()) return Outcome(false, "Energy Media Player is not installed")
        if (!energyCanPlay(link)) return Outcome(false, "Energy can not play this kind of link (DASH or protected streams). Use the in-app player.")
        val interceptor = VideoProxyRouter.resolveInterceptor(link)
        val encoded = com.lagradost.desktop.net.UrlFix.encode(link.url)
        val isPlaylist = link is com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
        val allowHttpProxy = com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(encoded)
        val probedType = if (!isPlaylist && allowHttpProxy) {
            VideoProxyRouter.probeManifestType(link, VideoProxyRouter.normalizeHeaders(link), interceptor)
        } else null
        val address = if (isPlaylist || ((needsHeaders(link) || interceptor != null || probedType != null) && allowHttpProxy)) {
            if (!energyLoopbackCheck()) return Outcome(false, ENERGY_LOOPBACK)
            VideoProxyRouter.wrap(
                link,
                interceptor = interceptor,
                forcedType = probedType,
                proxyMedia = needsHeaders(link),
            )
        } else {
            encoded
        }
        return try {
            val name = title?.replace('\n', ' ')?.replace('\r', ' ')?.takeIf { it.isNotBlank() } ?: "CloudStream"
            val playlist = File.createTempFile("energy-", ".m3u").apply { deleteOnExit(); writeText("#EXTM3U\r\n#EXTINF:-1,$name\r\n$address\r\n", Charsets.UTF_8) }
            Log.i(TAG, "Energy: ${address.take(300)}")
            energyActivator(energyAumid(energyFamily() ?: ENERGY_FAMILY), playlist.absolutePath)
            Outcome(true)
        } catch (t: Throwable) {
            Log.w(TAG, "Energy did not start: $t")
            Outcome(false, "Energy did not start: ${t.message}")
        }
    }

    /** Opens a file with a given Store app (by its app id), as "Open with" does: Store apps are started through COM, not as a process */
    private object WinActivation {
        private val CLSID_AAM = com.sun.jna.platform.win32.Guid.CLSID("{45BA127D-10A8-46EA-8AB7-56EA9078943C}")
        private val IID_AAM = com.sun.jna.platform.win32.Guid.IID("{2e941141-7f97-4756-ba1d-9decde894a3d}")
        private val IID_SHELLITEM = com.sun.jna.platform.win32.Guid.IID("{43826d1e-e718-42ee-bc55-a1e261c37bfe}")
        private val IID_SHELLITEMARRAY = com.sun.jna.platform.win32.Guid.IID("{b63ea76d-1f85-456f-a19c-48159efa858b}")

        @Suppress("FunctionName")
        private interface Shell : com.sun.jna.win32.StdCallLibrary {
            fun SHCreateItemFromParsingName(path: com.sun.jna.WString, bc: com.sun.jna.Pointer?, riid: com.sun.jna.platform.win32.Guid.REFIID, out: com.sun.jna.ptr.PointerByReference): com.sun.jna.platform.win32.WinNT.HRESULT
            fun SHCreateShellItemArrayFromShellItem(item: com.sun.jna.Pointer, riid: com.sun.jna.platform.win32.Guid.REFIID, out: com.sun.jna.ptr.PointerByReference): com.sun.jna.platform.win32.WinNT.HRESULT
        }

        private val shell by lazy { com.sun.jna.Native.load("shell32", Shell::class.java) }

        /** IApplicationActivationManager: after IUnknown's three, slot 3 is ActivateApplication and slot 4 ActivateForFile */
        private class Manager(p: com.sun.jna.Pointer) : com.sun.jna.platform.win32.COM.Unknown(p) {
            fun activateForFile(aumid: String, items: com.sun.jna.Pointer): Int =
                _invokeNativeInt(4, arrayOf(pointer, com.sun.jna.WString(aumid), items, com.sun.jna.WString("open"), com.sun.jna.ptr.IntByReference()))
        }

        private fun check(hr: Int, what: String) { if (hr < 0) throw IllegalStateException("$what failed (0x${Integer.toHexString(hr)})") }

        /** On a thread of its own, so the COM apartment belongs to this call alone */
        fun activateForFile(aumid: String, path: String) {
            var error: Throwable? = null
            val t = Thread {
                val ole = com.sun.jna.platform.win32.Ole32.INSTANCE
                ole.CoInitializeEx(null, com.sun.jna.platform.win32.Ole32.COINIT_MULTITHREADED)
                try {
                    val item = com.sun.jna.ptr.PointerByReference()
                    check(shell.SHCreateItemFromParsingName(com.sun.jna.WString(path), null, com.sun.jna.platform.win32.Guid.REFIID(IID_SHELLITEM), item).toInt(), "Reading the playlist file")
                    val items = com.sun.jna.ptr.PointerByReference()
                    try {
                        check(shell.SHCreateShellItemArrayFromShellItem(item.value, com.sun.jna.platform.win32.Guid.REFIID(IID_SHELLITEMARRAY), items).toInt(), "Listing the playlist file")
                    } finally { com.sun.jna.platform.win32.COM.Unknown(item.value).Release() }
                    try {
                        val manager = com.sun.jna.ptr.PointerByReference()
                        check(ole.CoCreateInstance(CLSID_AAM, null, com.sun.jna.platform.win32.WTypes.CLSCTX_LOCAL_SERVER, IID_AAM, manager).toInt(), "Windows app activation")
                        val m = Manager(manager.value)
                        try { check(m.activateForFile(aumid, items.value), "Starting the app") } finally { m.Release() }
                    } finally { com.sun.jna.platform.win32.COM.Unknown(items.value).Release() }
                } catch (e: Throwable) { error = e } finally { ole.CoUninitialize() }
            }
            t.isDaemon = true
            t.start()
            t.join(20_000)
            error?.let { throw it }
        }
    }

    fun openInBrowser(link: ExtractorLink): Outcome =
        if (DesktopPlatform.openExternalBrowser(link.url)) Outcome(true) else Outcome(false, "The browser could not be opened")

    /** A subtitle VLC can load (it takes local files): the first one that downloads, preferring English */
    private fun subtitleFile(subtitles: List<SubtitleData>): File? = subtitleFiles(subtitles, 1).firstOrNull()

    /** Up to [max] subtitle files that download (local files, English first): what the other player is given with the video */
    internal fun subtitleFiles(subtitles: List<SubtitleData>, max: Int): List<File> {
        val ordered = subtitles.filter { it.origin != com.lagradost.cloudstream3.ui.player.SubtitleOrigin.EMBEDDED_IN_VIDEO }
            .sortedByDescending { (it.languageCode ?: "").startsWith("en", true) || it.originalName.contains("english", true) }
        val found = ArrayList<File>()
        for (sub in ordered.take(max + 4)) {
            if (found.size >= max) break
            val file = runCatching {
                val rawUrl = com.lagradost.desktop.net.UrlFix.encode(sub.getFixedUrl().trim())
                if (rawUrl.isBlank()) return@runCatching null
                val isHttp = rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true)
                if (!isHttp) {
                    if (sub.origin != com.lagradost.cloudstream3.ui.player.SubtitleOrigin.DOWNLOADED_FILE) {
                        Log.w(TAG, "subtitle ${sub.name}: blocked non-HTTP subtitle for origin ${sub.origin}")
                        return@runCatching null
                    }
                    return@runCatching if (rawUrl.startsWith("file:", ignoreCase = true)) {
                        File(java.net.URI(rawUrl))
                    } else {
                        File(rawUrl)
                    }
                }
                val httpUrl = com.lagradost.desktop.net.PrivateNetworkHttp.requireAllowedHttpUrl(rawUrl)
                val client = MpvPlayer.subtitleHttpClient(timeoutSeconds = 12)
                val request = MpvPlayer.buildSubtitleRequest(httpUrl, sub.headers)
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@runCatching null
                    val bytes = response.body.byteStream().use { it.readNBytes(MpvPlayer.SUBTITLE_DOWNLOAD_LIMIT + 1) }
                    if (bytes.isEmpty() || bytes.size > MpvPlayer.SUBTITLE_DOWNLOAD_LIMIT) return@runCatching null
                    val clean = SubtitleFiles.normalize(bytes, sub.languageCode?.takeIf { it.isNotBlank() } ?: sub.originalName)
                        ?: return@runCatching null
                    File.createTempFile("subtitle-", clean.extension).apply { deleteOnExit(); writeBytes(clean.bytes) }
                }
            }.onFailure { err ->
                if (err is com.lagradost.desktop.net.PrivateNetworkBlockedException) {
                    Log.w(TAG, "subtitle download blocked: ${err.message}")
                }
            }.getOrNull()
            if (file != null && file !in found) found += file
        }
        return found
    }
}

/** The "VLC" entry of the player lists (episode menu, default player setting) */
class DesktopVlcAction : com.lagradost.cloudstream3.actions.VideoClickAction() {
    override val name = com.lagradost.cloudstream3.utils.txt(com.lagradost.cloudstream3.R.string.episode_action_play_in_format, "VLC")

    /** one link at a time: the app asks which source */
    override val oneSource = true

    override val isPlayer = true

    override val sourceTypes: Set<ExtractorLinkType> = setOf(ExtractorLinkType.VIDEO, ExtractorLinkType.M3U8)

    override fun shouldShow(context: android.content.Context?, video: com.lagradost.cloudstream3.ui.result.ResultEpisode?) = true

    override suspend fun runAction(
        context: android.content.Context?,
        video: com.lagradost.cloudstream3.ui.result.ResultEpisode,
        result: com.lagradost.cloudstream3.ui.result.LinkLoadingResult,
        index: Int?,
    ) {
        val link = result.links.getOrNull(index ?: 0) ?: return
        val outcome = ExternalPlayers.openInVlc(link, video.name ?: video.headerName, result.subs)
        if (!outcome.ok) {
            if (ExternalPlayers.vlcPath() == null) com.lagradost.desktop.ui.ExternalPlayerHints.vlcMissing()
            else throw com.lagradost.cloudstream3.ErrorLoadingException(outcome.message ?: "VLC did not start")
        }
    }
}

/** The "mpv" entry of the player lists (episode menu, default player setting): the video goes to mpv.exe, which plays it in a window of its own */
class DesktopMpvAction : com.lagradost.cloudstream3.actions.VideoClickAction() {
    override val name = com.lagradost.cloudstream3.utils.txt(com.lagradost.cloudstream3.R.string.episode_action_play_in_format, "mpv")

    /** one link at a time: the app asks which source */
    override val oneSource = true

    override val isPlayer = true

    override val sourceTypes: Set<ExtractorLinkType> = setOf(ExtractorLinkType.VIDEO, ExtractorLinkType.M3U8, ExtractorLinkType.DASH)

    override fun shouldShow(context: android.content.Context?, video: com.lagradost.cloudstream3.ui.result.ResultEpisode?) = true

    override suspend fun runAction(
        context: android.content.Context?,
        video: com.lagradost.cloudstream3.ui.result.ResultEpisode,
        result: com.lagradost.cloudstream3.ui.result.LinkLoadingResult,
        index: Int?,
    ) {
        val link = result.links.getOrNull(index ?: 0) ?: return
        val saved = com.lagradost.cloudstream3.utils.DataStoreHelper.getViewPos(video.id)
        val startSec = saved?.takeIf { it.duration > 0L && it.position * 100L / it.duration <= 95L }?.position?.div(1000.0)
        val outcome = ExternalPlayers.openInMpv(
            link = link,
            title = video.name ?: video.headerName,
            subtitles = result.subs,
            startSeconds = startSec,
            onProgress = { posMs, durMs ->
                com.lagradost.cloudstream3.utils.DataStoreHelper.setViewPosAndResume(video.id, posMs, durMs, video, null)
            },
        )
        if (!outcome.ok) {
            if (ExternalPlayers.mpvPath() == null) com.lagradost.desktop.ui.ExternalPlayerHints.mpvMissing()
            else throw com.lagradost.cloudstream3.ErrorLoadingException(outcome.message ?: "mpv did not start")
        }
    }
}

/** The "Energy Media Player" entry of the player lists (episode menu, default player setting): the Microsoft Store player, handed a one-line playlist */
class DesktopEnergyAction : com.lagradost.cloudstream3.actions.VideoClickAction() {
    override val name = com.lagradost.cloudstream3.utils.txt(com.lagradost.cloudstream3.R.string.episode_action_play_in_format, "Energy Media Player")

    /** one link at a time: the app asks which source */
    override val oneSource = true

    override val isPlayer = true

    override val sourceTypes: Set<ExtractorLinkType> = setOf(ExtractorLinkType.VIDEO, ExtractorLinkType.M3U8)

    /** only once it is installed (it is a Store app few people have; VLC and mpv are always listed because they are common) */
    override fun shouldShow(context: android.content.Context?, video: com.lagradost.cloudstream3.ui.result.ResultEpisode?) = ExternalPlayers.energyInstalled()

    override suspend fun runAction(
        context: android.content.Context?,
        video: com.lagradost.cloudstream3.ui.result.ResultEpisode,
        result: com.lagradost.cloudstream3.ui.result.LinkLoadingResult,
        index: Int?,
    ) {
        val link = result.links.getOrNull(index ?: 0) ?: return
        val outcome = ExternalPlayers.openInEnergy(link, video.name ?: video.headerName)
        if (!outcome.ok) when {
            !ExternalPlayers.energyInstalled() -> com.lagradost.desktop.ui.ExternalPlayerHints.energyMissing()
            outcome.message == ExternalPlayers.ENERGY_LOOPBACK -> com.lagradost.desktop.ui.ExternalPlayerHints.energyNeedsLoopback()
            else -> throw com.lagradost.cloudstream3.ErrorLoadingException(outcome.message ?: "Energy did not start")
        }
    }
}
