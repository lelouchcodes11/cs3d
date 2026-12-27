package com.lagradost.desktop.update

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import com.lagradost.desktop.ui.fluent.tabletVerticalScroll as verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.preference.PreferenceManager
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.desktop.AppInfo
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.DesktopUiHost
import com.lagradost.desktop.ui.Startup
import com.lagradost.desktop.ui.Toasts
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.ProgressBar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * The updater: looks for a newer version in the GitHub releases of this app's repository, downloads the installer that fits the way this copy
 * was installed, checks it (size and the SHA-256 GitHub states for the file), and, when the user says so, closes the app, runs the installer
 * and opens the app again. Nothing is installed without that click, and the data (settings, accounts, extensions, history) is outside the
 * program folder, so no installer touches it.
 *
 *  - installed with the setup program (`-setup.exe`, Inno Setup): that setup, run silently with its progress window;
 *  - installed from the MSI: that MSI, run with its progress window;
 *  - a portable folder (data next to the exe): the portable zip, unpacked over the folder with `data` left alone;
 *  - anything else (a development run, a release without the matching file): the release page.
 *
 * The check runs a few seconds after the app is on screen, then again every few hours while it stays open (never during a video), can be
 * turned off in Settings > About, and sends nothing but the request for the public list of releases. Pre-releases count while the
 * installed version is a pre-release itself (0.x).
 */
object UpdateCheck {
    private const val TAG = "UpdateCheck"

    private const val KEY_AUTO = "auto_update"
    private const val KEY_SKIPPED = "desktop_update_skipped"
    private const val KEY_CHANNEL = "desktop_update_channel"
    private const val KEY_CHECKED = "desktop_update_checked_at"
    private const val KEY_LAST_VERSION = "desktop_update_last_version"
    private const val KEY_PATCH_FAILED_TAG = "desktop_update_patch_failed_tag"
    private const val PENDING_PATCH_MARKER = "pending-patch.properties"
    private const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000
    private val CHECK_RETRY_DELAYS_MS = listOf(1_500L)
    private val DOWNLOAD_RETRY_DELAYS_MS = listOf(1_500L, 3_000L, 5_000L, 8_000L)

    /** GitHub Releases API client: bounded per-attempt timeouts with retry, inheriting app DNS/TLS/proxy */
    private fun apiClient(): OkHttpClient = app.baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /**
     * Installer download client: NO total callTimeout (NiceHttp's `timeout = 60` set OkHttp's callTimeout to 60s,
     * killing 200+ MB downloads on connections under ~35 Mbps). Only idle stalls with zero bytes for 30s time out.
     */
    private fun downloadClient(): OkHttpClient = app.baseClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): okhttp3.Response {
        val call = client.newCall(request)
        val handle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute()
        } catch (t: Throwable) {
            handle.dispose()
            throw t
        } finally {
            // Note: keep cancellation hooked only while executing connect/headers; body stream reads check ensureActive() and close response
            handle.dispose()
        }
    }

    internal suspend fun fetchReleasesJson(
        url: String = apiUrl,
        client: OkHttpClient = apiClient(),
        retryDelaysMs: List<Long> = CHECK_RETRY_DELAYS_MS,
    ): Pair<Int, String> {
        var lastError: Throwable? = null
        val maxAttempts = retryDelaysMs.size + 1
        for (attempt in 0 until maxAttempts) {
            currentCoroutineContext().ensureActive()
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
                executeCancellable(client, request).use { response ->
                    val code = response.code
                    val text = response.body.string()
                    // Retry transient 5xx responses once, never 4xx (rate limit / 404)
                    if (code in 500..599 && attempt < maxAttempts - 1) {
                        lastError = IOException("GitHub answered $code")
                    } else {
                        return code to text
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                if (attempt >= maxAttempts - 1) throw e
            }
            delay(retryDelaysMs[attempt])
        }
        throw lastError ?: IOException("no connection")
    }

    /** `-Dcloudstream.updateApi=` points a test build at another address (its downloads may then come from anywhere too) */
    private val apiOverride: String? = System.getProperty("cloudstream.updateApi")?.trim()?.takeIf { it.isNotEmpty() }
    private val apiUrl: String = apiOverride ?: "https://api.github.com/repos/${AppInfo.REPO}/releases?per_page=20"

    val currentVersion: String get() = AppInfo.version

    /** Which releases this copy is offered: Stable (releases not marked pre-release) or Beta (those too, and the pre-releases newer than them) */
    enum class Channel(val id: String, val label: String, val about: String) {
        Stable("stable", "Stable", "Tested releases only. Recommended."),
        Beta("beta", "Beta", "Pre-releases too: new things first, with rough edges.");

        companion object { fun of(id: String?): Channel? = entries.firstOrNull { it.id == id } }
    }

    /** A pre-release version (0.x, or one with a suffix such as -beta) follows the Beta channel unless the user chose otherwise */
    internal fun defaultChannel(version: String): Channel =
        parseVersion(version)?.let { if (it.preRelease || it.numbers.firstOrNull() == 0) Channel.Beta else Channel.Stable } ?: Channel.Stable

    /** Whether a release of this kind is offered on [channel] */
    internal fun channelAccepts(channel: Channel, prerelease: Boolean): Boolean = channel == Channel.Beta || !prerelease

    // ---------------------------------------------------------------------------------------------
    // How this copy was installed
    // ---------------------------------------------------------------------------------------------

    enum class InstallKind { Setup, Msi, Portable, Other }

    /** The folder of the launcher (`CloudStream.exe`), null when the app does not run from a packaged copy */
    private val launcherDir: File? by lazy {
        System.getProperty("jpackage.app-path")?.let { File(it).absoluteFile.takeIf { f -> f.isFile }?.parentFile }
    }

    val installKind: InstallKind by lazy {
        // a test build can pretend (-Dcloudstream.installkind=setup|msi|portable) to try the download and install steps
        System.getProperty("cloudstream.installkind")?.let { v -> InstallKind.entries.firstOrNull { it.name.equals(v, ignoreCase = true) }?.let { return@lazy it } }
        val dir = launcherDir ?: return@lazy InstallKind.Other
        when {
            // Inno Setup puts its uninstaller beside the program
            File(dir, "unins000.exe").isFile -> InstallKind.Setup
            File(dir, "portable.txt").exists() || File(dir, "data").isDirectory -> InstallKind.Portable
            // the MSI's place (the default folder, or the one the registry says): a copy of the program folder somewhere else is not an installation
            installedByMsi(dir) -> InstallKind.Msi
            else -> InstallKind.Other
        }
    }

    /** Whether [dir] is where the MSI put the program: its default folder, or the folder a registered CloudStream product points into */
    private fun installedByMsi(dir: File): Boolean {
        val here = runCatching { dir.canonicalFile }.getOrNull() ?: return false
        fun same(x: String?): Boolean {
            val text = x?.trim()?.trim('"')?.trimEnd('\\', '/') ?: return false
            return runCatching { File(text).canonicalFile == here }.getOrDefault(false)
        }
        val local = System.getenv("LOCALAPPDATA")
        if (local != null && same(local + "\\CloudStream")) return true
        return runCatching {
            val root = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
            val base = "Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall"
            com.sun.jna.platform.win32.Advapi32Util.registryGetKeys(root, base).any { key ->
                val path = base + "\\" + key
                val name = runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(root, path, "DisplayName") }.getOrNull()
                val windowsInstaller = runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetIntValue(root, path, "WindowsInstaller") }.getOrNull() == 1
                if (!windowsInstaller || name == null || !name.equals("CloudStream", ignoreCase = true)) {
                    false
                } else {
                    val location = runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(root, path, "InstallLocation") }.getOrNull()
                    val icon = runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(root, path, "DisplayIcon") }.getOrNull()
                        ?.substringBefore(',')?.trim()?.trim('"')
                    same(location) || same(icon?.let { File(it).parent })
                }
            }
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------------------------------------
    // Versions and releases
    // ---------------------------------------------------------------------------------------------

    class Version(val numbers: List<Int>, val preRelease: Boolean) : Comparable<Version> {
        override fun compareTo(other: Version): Int {
            for (i in 0 until 3) {
                val c = numbers.getOrElse(i) { 0 }.compareTo(other.numbers.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            // 0.2.0 is newer than 0.2.0-beta
            return other.preRelease.compareTo(preRelease)
        }
    }

    /** "v0.1", "0.2.0", "v1.0.3-beta.2" -> numbers and the pre-release mark of a suffix */
    fun parseVersion(text: String): Version? {
        val m = Regex("""(\d+)(?:\.(\d+))?(?:\.(\d+))?""").find(text) ?: return null
        val numbers = m.groupValues.drop(1).filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: return null }
        val rest = text.substring(m.range.last + 1)
        return Version(numbers, rest.startsWith("-") && rest.length > 1 && rest[1].isLetter())
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GhAsset(
        @JsonProperty("name") val name: String = "",
        @JsonProperty("size") val size: Long = 0,
        @JsonProperty("browser_download_url") val url: String = "",
        @JsonProperty("digest") val digest: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GhRelease(
        @JsonProperty("tag_name") val tag: String = "",
        @JsonProperty("body") val body: String? = null,
        @JsonProperty("html_url") val htmlUrl: String = "",
        @JsonProperty("draft") val draft: Boolean = false,
        @JsonProperty("prerelease") val prerelease: Boolean = false,
        @JsonProperty("assets") val assets: List<GhAsset> = emptyList(),
    )

    /** A file of a release: [sha256] is what GitHub states for it (null for a file uploaded before GitHub did) */
    class Asset(val name: String, val url: String, val size: Long, val sha256: String?)

    class Release(
        val tag: String,
        val version: Version,
        val prerelease: Boolean,
        val notes: String,
        val pageUrl: String,
        val assets: List<Asset>,
        /** The notes as the release page has them (markdown), for the notes window */
        val markdown: String = notes,
    ) {
        val label: String get() = tag.trimStart('v', 'V')

        /** The file that updates a copy installed in the given way, null when the release has none for it */
        fun installerFor(kind: InstallKind): Asset? = when (kind) {
            InstallKind.Setup -> assets.firstOrNull { it.name.endsWith("-setup.exe", ignoreCase = true) }
            InstallKind.Msi -> assets.firstOrNull { it.name.endsWith(".msi", ignoreCase = true) }
            InstallKind.Portable -> assets.firstOrNull { it.name.contains("portable", ignoreCase = true) && it.name.endsWith(".zip", ignoreCase = true) }
            InstallKind.Other -> null
        }

        /**
         * Lightweight incremental code patch for updating from [fromVersion] to this release without
         * re-downloading the bundled JRE or native libraries. Prefers an exact delta patch
         * (`CloudStream-<to>-from-<from>-patch.zip`), then a universal code patch (`*-windows-x64-patch.zip`).
         */
        fun patchFor(fromVersion: String): Asset? {
            val from = fromVersion.trimStart('v', 'V').trim()
            if (from.isEmpty()) return null
            val exactName = "CloudStream-$label-from-$from-patch.zip"
            assets.firstOrNull { it.name.equals(exactName, ignoreCase = true) }?.let { return it }
            return assets.firstOrNull {
                it.name.endsWith("-windows-x64-patch.zip", ignoreCase = true) ||
                    it.name.equals("CloudStream-$label-patch.zip", ignoreCase = true)
            }
        }
    }

    /** Markdown of the release notes as plain text for the dialog */
    private fun plainNotes(markdown: String?): String = (markdown ?: "")
        .replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "$1")
        .replace(Regex("""(?m)^#{1,6}\s*"""), "")
        .replace("**", "").replace("`", "")
        .replace(Regex("""\r?\n{3,}"""), "\n\n")
        .trim().take(1800)

    private fun toRelease(r: GhRelease): Release? {
        val version = parseVersion(r.tag) ?: return null
        val assets = r.assets.filter { it.url.isNotBlank() && it.name.isNotBlank() }.map {
            Asset(it.name, it.url, it.size, it.digest?.takeIf { d -> d.startsWith("sha256:", ignoreCase = true) }?.substringAfter(':')?.trim()?.lowercase())
        }
        return Release(r.tag, version, r.prerelease, plainNotes(r.body), r.htmlUrl.ifBlank { AppInfo.RELEASES_URL }, assets, (r.body ?: "").replace("\r\n", "\n").trim().take(8000))
    }

    /** The newest release this install should be offered, or null when there is none newer */
    private fun newestOffer(all: List<GhRelease>): Release? {
        val current = parseVersion(currentVersion) ?: return null
        return all.asSequence().filter { !it.draft && channelAccepts(channel, it.prerelease) }.mapNotNull { toRelease(it) }
            .maxByOrNull { it.version }?.takeIf { it.version > current }
    }

    // ---------------------------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------------------------

    sealed interface Status {
        object Idle : Status
        object Checking : Status
        class UpToDate(val at: Long) : Status
        class Available(val release: Release) : Status
        class Failed(val reason: String) : Status
        class Downloading(
            val release: Release,
            val done: Long,
            val total: Long,
            val isPatch: Boolean = false,
            val resumed: Boolean = false,
        ) : Status
        /** Downloaded and checked: the next step is the click that closes the app and installs it */
        class Ready(val release: Release, val file: File, val isPatch: Boolean = false) : Status
        object Installing : Status
    }

    var status: Status by mutableStateOf(Status.Idle)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null

    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)

    var autoCheckEnabled: Boolean by mutableStateOf(runCatching { prefs.getBoolean(KEY_AUTO, true) }.getOrDefault(true))
        private set

    fun setAutoCheck(value: Boolean) {
        autoCheckEnabled = value
        prefs.edit().putBoolean(KEY_AUTO, value).apply()
    }

    val lastChecked: Long get() = runCatching { prefs.getLong(KEY_CHECKED, 0L) }.getOrDefault(0L)

    // there is one release stream: the app follows the normal releases (a channel chosen in an older version is ignored; the choice is no longer shown)
    var channel: Channel by mutableStateOf(Channel.Stable)
        private set

    /** The version the user chose to ignore ("Skip this version"): no banner for it until a newer one appears or it is cleared */
    var skipped: String? by mutableStateOf(runCatching { prefs.getString(KEY_SKIPPED, "")?.takeIf { it.isNotBlank() } }.getOrNull())
        private set

    /** The version whose banner was closed in this run */
    var dismissedTag: String? by mutableStateOf(null)
        private set

    /** Why the last download failed (shown in the banner and on the page, with a retry) */
    var downloadError: String? by mutableStateOf(null)
        private set

    /** Release tag whose incremental patch failed preflight/download/apply, so full installer is used instead */
    var patchRejectedTag: String? by mutableStateOf(
        runCatching { prefs.getString(KEY_PATCH_FAILED_TAG, "")?.takeIf { it.isNotBlank() } }.getOrNull(),
    )
        private set

    internal fun rejectPatchFor(tag: String) {
        patchRejectedTag = tag
        runCatching { prefs.edit().putString(KEY_PATCH_FAILED_TAG, tag).apply() }
    }

    internal fun clearRejectedPatch() {
        patchRejectedTag = null
        runCatching { prefs.edit().remove(KEY_PATCH_FAILED_TAG).apply() }
    }

    fun skip(release: Release) {
        skipped = release.tag
        runCatching { prefs.edit().putString(KEY_SKIPPED, release.tag).apply() }
    }

    fun clearSkipped() {
        skipped = null
        runCatching { prefs.edit().remove(KEY_SKIPPED).apply() }
    }

    fun dismissBanner(release: Release) {
        dismissedTag = release.tag
    }

    /** Another channel: what was offered or downloaded before is forgotten and the new channel is asked at once */
    fun chooseChannel(value: Channel) {
        if (value == channel) return
        channel = value
        runCatching { prefs.edit().putString(KEY_CHANNEL, value.id).apply() }
        clearSkipped()
        dismissedTag = null
        downloadError = null
        val busy = status is Status.Downloading || status is Status.Installing
        if (!busy) { status = Status.Idle; checkNow(quiet = true) }
    }

    private val installDirPatchable: Boolean by lazy { PatchEngine.isInstallDirPatchable(launcherDir) }

    /** True when a lightweight incremental patch is published for this release and the current install directory is writable */
    fun canPatch(release: Release): Boolean =
        DesktopPlatform.isWindows &&
            installKind != InstallKind.Other &&
            installDirPatchable &&
            patchRejectedTag != release.tag &&
            release.patchFor(currentVersion)?.let { trusted(it.url) } == true

    /** The preferred downloadable asset for [release]: lightweight patch when available, otherwise the full installer */
    internal fun preferredAsset(release: Release): Pair<Asset, Boolean>? {
        if (canPatch(release)) {
            release.patchFor(currentVersion)?.takeIf { trusted(it.url) }?.let { return it to true }
        }
        return release.installerFor(installKind)?.let { it to false }
    }

    /** Formats a download byte count cleanly (KB for sub-MB patches, 1 decimal for 1-10 MB patches, whole MB above) */
    fun formatSize(bytes: Long): String {
        val mb = bytes / 1_048_576.0
        return when {
            bytes < 1_048_576L -> String.format(java.util.Locale.US, "%d KB", (bytes / 1024.0).toInt().coerceAtLeast(1))
            mb < 10.0 -> String.format(java.util.Locale.US, "%.1f MB", mb)
            else -> String.format(java.util.Locale.US, "%.0f MB", mb)
        }
    }

    /** The size of the file this copy would download for [release] (null when it has none) */
    fun sizeOf(release: Release): Long? = preferredAsset(release)?.first?.size?.takeIf { it > 0 }

    /** True when "Update now" can do the whole job for this copy of the app and this release */
    fun canInstall(release: Release): Boolean = preferredAsset(release) != null && DesktopPlatform.isWindows && installKind != InstallKind.Other

    // ---------------------------------------------------------------------------------------------
    // Checking
    // ---------------------------------------------------------------------------------------------

    /** Asks GitHub; the result is also the new [status] */
    suspend fun check(): Status {
        // a download or an update that is under way, or a finished one that waits for its click, is not replaced by a new answer
        val before = status
        if (before is Status.Downloading || before is Status.Ready || before is Status.Installing) return before
        status = Status.Checking
        val result: Status = withContext(Dispatchers.IO) {
            // Pre-warm install/write checks off the Main thread before UI reads canPatch/sizeOf
            if (DesktopPlatform.isWindows) {
                installKind
                installDirPatchable
            }
            runCatching {
                val (code, text) = fetchReleasesJson()
                when {
                    // no releases yet, or the repository is not public (yet)
                    code == 404 -> Status.UpToDate(System.currentTimeMillis())
                    code == 403 || code == 429 -> Status.Failed("GitHub is limiting requests from this network, try again later")
                    code !in 200..299 -> Status.Failed("GitHub answered $code")
                    else -> {
                        val offer = newestOffer(parseJson<Array<GhRelease>>(text).toList())
                        if (offer != null) Status.Available(offer) else Status.UpToDate(System.currentTimeMillis())
                    }
                }
            }.getOrElse { e ->
                Log.w(TAG, "update check failed: ${e.message}")
                val reason = when (e) {
                    is SocketTimeoutException, is InterruptedIOException -> "timed out reaching GitHub, try again"
                    else -> e.message?.takeIf { it.isNotBlank() }?.take(120) ?: "no connection"
                }
                Status.Failed(reason)
            }
        }
        if (result !is Status.Failed) runCatching { prefs.edit().putLong(KEY_CHECKED, System.currentTimeMillis()).apply() }
        // the answer is only the new state if nothing happened meanwhile: "Update" clicked during the check started a download, and the answer that
        // came after it replaced "Downloading" (its progress gone, and a second download could be started onto the same file)
        if (status !is Status.Checking) return result
        // a known update is not hidden by a check that failed (offline at the 6-hourly check)
        status = if (result is Status.Failed && before is Status.Available) before else result
        return result
    }

    /** The user asked ("Check now"): the banner and the Updates page show a new version; a short message says when there is none or it failed */
    fun checkNow(quiet: Boolean = false) {
        if (status is Status.Checking || status is Status.Downloading || status is Status.Installing) return
        scope.launch {
            dismissedTag = null
            downloadError = null
            when (val s = check()) {
                is Status.Available -> if (!quiet && skipped == s.release.tag) Toasts.show("Version ${s.release.label} is available (you skipped it: the Updates page can bring it back)", false)
                is Status.UpToDate -> if (!quiet) Toasts.show("CloudStream $currentVersion is the latest version", false)
                is Status.Failed -> if (!quiet) Toasts.show("Could not check for updates: ${s.reason}", true)
                else -> {}
            }
        }
    }

    /**
     * Once the app is on screen and calm: asks GitHub (at most every few hours); a new version that was not skipped shows as the banner at the bottom
     * of the window (never over a video); then again every half hour while the app stays open (the same limit applies).
     * Fails silently, a missing connection is not worth a message at start.
     */
    private var autoCheckJob: Job? = null

    fun startAutoCheck() {
        // started twice (a window that is made again), it would check twice as often and show the dialog twice
        if (autoCheckJob?.isActive == true) return
        autoCheckJob = scope.launch {
            Startup.revealed.await()
            announceUpdated()
            delay(4000)
            while (true) {
                if (autoCheckEnabled && System.currentTimeMillis() - lastChecked >= CHECK_EVERY_MS) {
                    check()
                }
                delay(30L * 60 * 1000)
            }
        }
    }

    /** The first start of a new version after an update: a short message, once; also detects failed post-restart patches */
    private fun announceUpdated() {
        runCatching {
            val outcome = consumePendingPatchMarker(updateDir(), currentVersion)
            if (outcome != null) {
                if (outcome.applied) {
                    clearRejectedPatch()
                } else {
                    rejectPatchFor(outcome.tag)
                    Log.w(TAG, "post-restart patch for ${outcome.tag} did not apply (exitCode=${outcome.exitCode}); falling back to full installer")
                    Toasts.show(
                        "Quick patch for ${outcome.tag.trimStart('v', 'V')} could not be applied — full installer will be used instead",
                        true,
                    )
                }
            }
            val before = prefs.getString(KEY_LAST_VERSION, "").orEmpty()
            if (before != currentVersion) {
                prefs.edit().putString(KEY_LAST_VERSION, currentVersion).apply()
                val was = parseVersion(before)
                val now = parseVersion(currentVersion)
                if (before.isNotBlank() && was != null && now != null && now > was) {
                    clearRejectedPatch()
                    Toasts.show("CloudStream was updated to $currentVersion", false)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Dialogs
    // ---------------------------------------------------------------------------------------------

    /** Opens the matching installer/portable asset URL directly in the user's browser, or the GitHub release page if no matching asset exists */
    fun downloadInBrowser(release: Release) {
        val asset = release.installerFor(installKind)?.takeIf { trusted(it.url) }
        DesktopPlatform.openExternalBrowser(asset?.url ?: release.pageUrl)
    }

    fun showReadyDialog(release: Release, file: File, isPatch: Boolean = false) {
        Overlays.show(
            Overlays.Dialog(
                title = "Update ready",
                primary = "Restart and update", onPrimary = { install(release, file, isPatch) },
                secondary = "Download in browser", onSecondary = { downloadInBrowser(release) },
                close = "Later", width = 480.dp,
            ) {
                FText(
                    if (isPatch)
                        "Quick patch for CloudStream ${release.label} is downloaded and checked. The app closes now, applies the patch in a second and opens again. Your settings, accounts and extensions stay."
                    else
                        "CloudStream ${release.label} is downloaded and checked. The app closes now, installs it and opens again in a moment. Your settings, accounts and extensions stay.",
                    color = Fluent.colors.textSecondary,
                )
            },
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Downloading
    // ---------------------------------------------------------------------------------------------

    private fun updateDir(): File = File(System.getProperty("java.io.tmpdir"), "cloudstream-update").also { it.mkdirs() }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }

    /** A file that is there already and is the one the release states (a download that was finished earlier) */
    private fun verified(file: File, asset: Asset): Boolean {
        if (!file.isFile || (asset.size > 0 && file.length() != asset.size)) return false
        val expected = asset.sha256 ?: return false
        return runCatching { sha256Hex(file) == expected }.getOrDefault(false)
    }

    /** Only the repository's own release files are downloaded (a test build with its own update address may use any) */
    private fun trusted(url: String): Boolean = apiOverride != null || trustedRepositoryDownload(url)

    /**
     * A release file of the repository on github.com, nothing else: https, the host exactly (not `github.com.evil.test`, no `user@` in front of it), no port, no
     * query or fragment, and no `..` that would climb out of the release folder to another repository's files. (A plain `startsWith` accepted the last two.)
     * Taken from the e-cloudstream fork.
     */
    internal fun trustedRepositoryDownload(url: String): Boolean = runCatching {
        val uri = java.net.URI(url)
        uri.scheme == "https" && uri.host == "github.com" && uri.port == -1 && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawPath.startsWith("/${AppInfo.REPO}/releases/download/") &&
            uri.path.split('/').none { it == "." || it == ".." }
    }.getOrDefault(false)

    fun cancelDownload() {
        downloadJob?.cancel()
    }

    /** Signals that a downloaded/remote asset itself is unusable (404/410, missing or mismatched checksum), enabling patch fallback. */
    internal class AssetUnusableException(message: String) : IllegalStateException(message)

    internal data class PreparedDownload(val file: File, val isPatch: Boolean)

    internal data class PendingPatchOutcome(
        val tag: String,
        val applied: Boolean,
        val exitCode: Int?,
    )

    internal fun writePendingPatchMarker(dir: File, tag: String, fromVersion: String, patchFileName: String): File {
        dir.mkdirs()
        val marker = File(dir, PENDING_PATCH_MARKER)
        val props = java.util.Properties()
        props.setProperty("tag", tag)
        props.setProperty("fromVersion", fromVersion)
        props.setProperty("patchFile", patchFileName)
        marker.outputStream().use { props.store(it, "Pending CloudStream incremental patch") }
        return marker
    }

    internal fun consumePendingPatchMarker(dir: File, runningVersion: String): PendingPatchOutcome? {
        val marker = File(dir, PENDING_PATCH_MARKER)
        if (!marker.isFile) return null
        val props = java.util.Properties()
        val loaded = runCatching { marker.inputStream().use { props.load(it) } }.isSuccess
        marker.delete()
        if (!loaded) return null
        val tag = props.getProperty("tag", "").trim()
        val fromVersion = props.getProperty("fromVersion", "").trim()
        val patchFileName = props.getProperty("patchFile", "").trim()
        val exitCode = props.getProperty("exitCode", "").trim().toIntOrNull()
        if (tag.isEmpty()) return null

        val was = parseVersion(fromVersion)
        val now = parseVersion(runningVersion)
        val applied = was != null && now != null && now > was
        if (!applied && patchFileName.endsWith("-patch.zip", ignoreCase = true) &&
            patchFileName.none { it == '/' || it == '\\' || it == ':' }) {
            File(dir, patchFileName).delete()
            File(dir, "$patchFileName.part").delete()
        }
        return PendingPatchOutcome(tag = tag, applied = applied, exitCode = exitCode)
    }

    /**
     * Downloads the preferred update asset and, if a patch is unusable (404/410, missing/bad checksum,
     * or failed preflight), rejects the patch for this release and falls back to [fallbackInstaller].
     * Transient network errors propagate so the user can resume the small patch without forcing a full download.
     */
    internal suspend fun downloadWithPatchFallback(
        release: Release,
        primaryAsset: Asset,
        primaryIsPatch: Boolean,
        fallbackInstaller: Asset?,
        installDir: File?,
        dir: File,
        client: OkHttpClient = downloadClient(),
        requireChecksum: Boolean = apiOverride == null,
        retryDelaysMs: List<Long> = DOWNLOAD_RETRY_DELAYS_MS,
        onPatchRejected: (tag: String, reason: String) -> Unit = { tag, _ -> rejectPatchFor(tag) },
        onPhaseStart: (asset: Asset, isPatch: Boolean) -> Unit = { _, _ -> },
        onProgress: (done: Long, total: Long, isPatch: Boolean) -> Unit = { _, _, _ -> },
    ): PreparedDownload {
        onPhaseStart(primaryAsset, primaryIsPatch)
        if (!primaryIsPatch) {
            val file = downloadAsset(
                asset = primaryAsset,
                dir = dir,
                client = client,
                requireChecksum = requireChecksum,
                retryDelaysMs = retryDelaysMs,
                onProgress = { done, total -> onProgress(done, total, false) },
            )
            return PreparedDownload(file, isPatch = false)
        }

        var downloadedPatch: File? = null
        val patchFailureReason = try {
            val file = downloadAsset(
                asset = primaryAsset,
                dir = dir,
                client = client,
                requireChecksum = requireChecksum,
                retryDelaysMs = retryDelaysMs,
                onProgress = { done, total -> onProgress(done, total, true) },
            )
            downloadedPatch = file
            if (installDir != null) PatchEngine.preflight(file, installDir) else "install folder unavailable"
        } catch (e: AssetUnusableException) {
            e.message ?: "patch asset is unavailable"
        }

        if (patchFailureReason == null && downloadedPatch != null) {
            return PreparedDownload(downloadedPatch, isPatch = true)
        }

        val reason = patchFailureReason ?: "patch preflight failed"
        Log.w(TAG, "patch unusable ($reason), falling back to full installer")
        downloadedPatch?.delete()
        onPatchRejected(release.tag, reason)
        val full = fallbackInstaller
            ?: error("Incremental patch is not compatible with this copy ($reason)")
        onPhaseStart(full, false)
        val fullFile = downloadAsset(
            asset = full,
            dir = dir,
            client = client,
            requireChecksum = requireChecksum,
            retryDelaysMs = retryDelaysMs,
            onProgress = { done, total -> onProgress(done, total, false) },
        )
        return PreparedDownload(fullFile, isPatch = false)
    }

    /** "Update now": downloads the lightweight patch (or full installer), checks it, then asks for the restart */
    fun startUpdate(release: Release) {
        val chosen = preferredAsset(release)
        if (chosen == null || !trusted(chosen.first.url)) {
            DesktopPlatform.openExternalBrowser(release.pageUrl)
            return
        }
        // (and not while a download runs whatever the status says: a second one wrote the same file)
        if (status is Status.Downloading || status is Status.Installing || downloadJob?.isActive == true) return
        downloadError = null
        dismissedTag = null
        downloadJob = scope.launch {
            try {
                val (asset, isPatch) = chosen
                var resumedFromPart = false
                val prepared = downloadWithPatchFallback(
                    release = release,
                    primaryAsset = asset,
                    primaryIsPatch = isPatch,
                    fallbackInstaller = release.installerFor(installKind)?.takeIf { trusted(it.url) },
                    installDir = launcherDir,
                    dir = updateDir(),
                    onPhaseStart = { nextAsset, nextIsPatch ->
                        resumedFromPart = false
                        status = Status.Downloading(release, 0, nextAsset.size, isPatch = nextIsPatch)
                    },
                    onProgress = { done, total, phaseIsPatch ->
                        if (!resumedFromPart && done > 0L && status.let { it is Status.Downloading && it.done == 0L } && done > 256 * 1024L) {
                            resumedFromPart = true
                        }
                        status = Status.Downloading(release, done, total, isPatch = phaseIsPatch, resumed = resumedFromPart)
                    },
                )
                status = Status.Ready(release, prepared.file, isPatch = prepared.isPatch)
            } catch (e: kotlinx.coroutines.CancellationException) {
                status = Status.Available(release)
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "update download failed: ${e.message}")
                downloadError = e.message?.takeIf { it.isNotBlank() }?.take(140) ?: "the download failed"
                status = Status.Available(release)
            }
        }
    }

    internal suspend fun downloadAsset(
        asset: Asset,
        dir: File,
        client: OkHttpClient = downloadClient(),
        requireChecksum: Boolean = true,
        retryDelaysMs: List<Long> = DOWNLOAD_RETRY_DELAYS_MS,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val file = File(dir, asset.name.replace(Regex("""[\\/:*?"<>|]"""), "_"))
        val part = File(dir, file.name + ".part")
        // keep only this release's finished file, in-progress .part, logs, and pending patch marker
        dir.listFiles()?.filter {
            it.isFile && it.name != file.name && it.name != part.name &&
                it.name != PENDING_PATCH_MARKER && !it.name.endsWith(".log", ignoreCase = true)
        }?.forEach { it.delete() }
        if (verified(file, asset)) {
            onProgress(file.length(), file.length())
            return@withContext file
        }
        // Discard an oversized stale .part file before starting
        if (part.isFile && asset.size > 0 && part.length() > asset.size) {
            part.delete()
        }

        val maxAttempts = retryDelaysMs.size + 1
        var attempt = 0
        var lastError: Throwable? = null
        while (attempt < maxAttempts) {
            ensureActive()
            val existing = if (part.isFile) part.length() else 0L
            if (asset.size > 0 && existing == asset.size) {
                onProgress(existing, asset.size)
                break
            }
            if (existing > 0) {
                onProgress(existing, asset.size.coerceAtLeast(existing))
            }
            val reqBuilder = Request.Builder()
                .url(asset.url)
                .header("Cache-Control", "no-cache")
                .get()
            if (existing > 0) {
                reqBuilder.header("Range", "bytes=$existing-")
            }
            val call = client.newCall(reqBuilder.build())
            val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            var shouldRetry = false
            try {
                call.execute().use { response ->
                    when {
                        response.code == 416 -> {
                            // Partial file no longer matches server range: reset and retry from 0
                            part.delete()
                            shouldRetry = attempt < maxAttempts - 1
                            if (!shouldRetry) error("the server answered 416")
                        }
                        response.code in 500..599 -> {
                            val err = IOException("the server answered ${response.code}")
                            lastError = err
                            shouldRetry = attempt < maxAttempts - 1
                            if (!shouldRetry) throw err
                        }
                        response.code == 404 || response.code == 410 -> {
                            throw AssetUnusableException("the server answered ${response.code}")
                        }
                        response.code !in 200..299 -> {
                            error("the server answered ${response.code}")
                        }
                        else -> {
                            val contentRange = response.header("Content-Range")
                            val appending = response.code == 206 && existing > 0 &&
                                (contentRange == null || contentRange.startsWith("bytes $existing-", ignoreCase = true))
                            if (!appending && existing > 0) {
                                // Server returned full 200 OK instead of 206 Partial Content: restart cleanly from byte 0
                                part.delete()
                            }
                            val body = response.body
                            val remaining = body.contentLength()
                            var done = if (appending) existing else 0L
                            val total = when {
                                asset.size > 0 -> asset.size
                                remaining > 0 -> done + remaining
                                else -> 0L
                            }
                            var lastReport = 0L
                            body.byteStream().use { input ->
                                FileOutputStream(part, appending).use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        ensureActive()
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        output.write(buffer, 0, n)
                                        done += n
                                        val now = System.currentTimeMillis()
                                        if (now - lastReport > 150) {
                                            lastReport = now
                                            onProgress(done, total)
                                        }
                                    }
                                    output.flush()
                                }
                            }
                            onProgress(done, total.coerceAtLeast(done))
                            if (asset.size > 0 && part.length() < asset.size) {
                                // Premature EOF before expected length: keep .part and resume on next attempt
                                lastError = IOException("connection closed early at ${part.length()} / ${asset.size} bytes")
                                shouldRetry = attempt < maxAttempts - 1
                            } else {
                                break
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: IOException) {
                lastError = e
                Log.w(TAG, "update download attempt ${attempt + 1}/$maxAttempts failed at ${part.length()} bytes: ${e.message}")
                shouldRetry = attempt < maxAttempts - 1
                if (!shouldRetry) {
                    val msg = when (e) {
                        is SocketTimeoutException, is InterruptedIOException ->
                            "Timed out downloading update — click Try again to resume"
                        else ->
                            "Connection dropped (${e.message?.take(80) ?: "network error"}) — click Try again to resume"
                    }
                    throw IOException(msg, e)
                }
            } finally {
                cancelHandle.dispose()
            }
            if (shouldRetry) {
                delay(retryDelaysMs[attempt])
            }
            attempt++
        }

        if (asset.size > 0 && part.length() != asset.size) {
            if (part.length() > asset.size) part.delete()
            val detail = lastError?.message?.takeIf { it.isNotBlank() }
            error(detail ?: "the download is incomplete — click Try again to resume")
        }
        // an installer is run with the user's rights: without a checksum from the release it is not installed (only a test build with its own update address may)
        if (asset.sha256 == null && requireChecksum) { part.delete(); throw AssetUnusableException("the release states no checksum for this file, so it was not installed") }
        if (asset.sha256 != null && sha256Hex(part) != asset.sha256) { part.delete(); throw AssetUnusableException("the download does not match the checksum of the release") }
        file.delete()
        if (!part.renameTo(file)) { part.copyTo(file, overwrite = true); part.delete() }
        file
    }

    // ---------------------------------------------------------------------------------------------
    // Installing
    // ---------------------------------------------------------------------------------------------

    internal fun buildPatchCommandBlock(
        javaw: File,
        patcherDir: File,
        patchZip: File,
        targetDir: File,
        patchLog: File,
        pendingMarker: File,
    ): String {
        fun cmdPath(f: String) = f.replace("%", "%%")
        return buildString {
            append("\"${cmdPath(javaw.absolutePath)}\" -cp \"${cmdPath(patcherDir.absolutePath)}\" com.lagradost.desktop.update.PatchApplier \"${cmdPath(patchZip.absolutePath)}\" \"${cmdPath(targetDir.absolutePath)}\" \"${cmdPath(patchLog.absolutePath)}\"\r\n")
            append("set \"CS_EXIT=%ERRORLEVEL%\"\r\n")
            append("echo %DATE% %TIME% patch finished, exit code %CS_EXIT% >> \"%CS_LOG%\"\r\n")
            append("if \"%CS_EXIT%\"==\"0\" goto patch_ok\r\n")
            append(">> \"${cmdPath(pendingMarker.absolutePath)}\" echo exitCode=%CS_EXIT%\r\n")
            append("goto restart\r\n")
            append(":patch_ok\r\n")
            append("del /f /q \"${cmdPath(pendingMarker.absolutePath)}\" 2>NUL\r\n")
            append("del /f /q \"${cmdPath(patchZip.absolutePath)}\" 2>NUL\r\n")
            append("goto restart\r\n")
        }
    }

    private fun fallbackFromPatchLaunch(release: Release, patchFile: File, kind: InstallKind) {
        rejectPatchFor(release.tag)
        patchFile.delete()
        status = Status.Available(release)
        val full = release.installerFor(kind)?.takeIf { trusted(it.url) }
        if (full != null) {
            startUpdate(release)
        } else {
            DesktopPlatform.openExternalBrowser(release.pageUrl)
        }
    }

    /**
     * The app has to be gone before the installer replaces its files, so a small script runs apart from it (no window): it waits for this
     * process to end, runs the installer, and starts the app again whatever the installer did. The app closes the normal way (its data is
     * written first); should it hang, it is ended after ten seconds.
     */
    fun install(release: Release, file: File, isPatch: Boolean = false) {
        val kind = installKind
        val launcher = launcherDir?.let { File(it, "CloudStream.exe") }
        val launcherPath = System.getProperty("jpackage.app-path")?.takeIf { File(it).isFile }
        if (kind == InstallKind.Other || launcherPath == null) {
            DesktopPlatform.openExternalBrowser(release.pageUrl)
            return
        }
        if (!file.isFile) {
            if (isPatch) {
                fallbackFromPatchLaunch(release, file, kind)
            } else {
                status = Status.Available(release)
                DesktopPlatform.openExternalBrowser(release.pageUrl)
            }
            return
        }
        // one more copy of the settings, history and extension list right before anything is replaced (and the one outside the data folder)
        runCatching { com.lagradost.desktop.platform.PrefsBackup.snapshotNow("before updating to ${release.label}") }
        val dir = updateDir()
        val log = File(dir, "update.log")
        fun cmdPath(f: String) = f.replace("%", "%%")
        val script = StringBuilder()
        script.append("@echo off\r\nsetlocal\r\n")
        script.append("set \"CS_LOG=${cmdPath(log.absolutePath)}\"\r\n")
        script.append("echo %DATE% %TIME% waiting for the app (pid ${ProcessHandle.current().pid()}) > \"%CS_LOG%\"\r\n")
        script.append("set /a CS_N=0\r\n:wait\r\n")
        script.append("tasklist /FI \"PID eq ${ProcessHandle.current().pid()}\" /NH /FO CSV 2>NUL | find \",\"\"${ProcessHandle.current().pid()}\"\",\" >NUL\r\n")
        script.append("if errorlevel 1 goto go\r\nset /a CS_N+=1\r\nif %CS_N% GEQ 60 goto go\r\nping -n 2 127.0.0.1 >NUL\r\ngoto wait\r\n:go\r\n")
        // a moment for the files of the old process to be released
        script.append("ping -n 2 127.0.0.1 >NUL\r\n")
        var pendingMarker: File? = null
        if (isPatch) {
            val target = launcher?.parentFile ?: run { fallbackFromPatchLaunch(release, file, kind); return }
            val javaw = File(target, "runtime/bin/javaw.exe")
            if (!javaw.isFile) { fallbackFromPatchLaunch(release, file, kind); return }
            val patcherDir = runCatching { PatchEngine.extractStandaloneApplier(File(dir, "patcher").apply { deleteRecursively(); mkdirs() }) }.getOrNull()
                ?: run { fallbackFromPatchLaunch(release, file, kind); return }
            val patchLog = File(dir, "patch.log").apply { delete() }
            pendingMarker = writePendingPatchMarker(dir, release.tag, currentVersion, file.name)
            script.append(buildPatchCommandBlock(javaw, patcherDir, file, target, patchLog, pendingMarker))
        } else when (kind) {
            InstallKind.Setup -> {
                script.append(
                    "start \"\" /wait \"${cmdPath(file.absolutePath)}\" /SILENT /SUPPRESSMSGBOXES /NORESTART /CLOSEAPPLICATIONS /NOCANCEL /LOG=\"${cmdPath(File(dir, "setup.log").absolutePath)}\"\r\n",
                )
                script.append("echo %DATE% %TIME% installer finished, exit code %ERRORLEVEL% >> \"%CS_LOG%\"\r\n")
            }
            InstallKind.Msi -> {
                script.append(
                    "start \"\" /wait msiexec /i \"${cmdPath(file.absolutePath)}\" /passive /norestart /l*v \"${cmdPath(File(dir, "msi.log").absolutePath)}\"\r\n",
                )
                script.append("echo %DATE% %TIME% installer finished, exit code %ERRORLEVEL% >> \"%CS_LOG%\"\r\n")
            }
            InstallKind.Portable -> {
                val target = launcher?.parentFile ?: run { DesktopPlatform.openExternalBrowser(release.pageUrl); return }
                // the program's own folders are replaced, nothing else; the data folder is never touched
                if (!File(target, "app").isDirectory || !File(target, "runtime").isDirectory) { DesktopPlatform.openExternalBrowser(release.pageUrl); return }
                val tar = File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32\\tar.exe")
                if (!tar.isFile) { DesktopPlatform.openExternalBrowser(release.pageUrl); return }
                val extract = File(dir, "extract")
                script.append("rmdir /s /q \"${cmdPath(extract.absolutePath)}\" 2>NUL\r\nmkdir \"${cmdPath(extract.absolutePath)}\"\r\n")
                script.append("\"${tar.absolutePath}\" -xf \"${cmdPath(file.absolutePath)}\" -C \"${cmdPath(extract.absolutePath)}\"\r\n")
                script.append("set \"CS_SRC=\"\r\n")
                script.append("if exist \"${cmdPath(extract.absolutePath)}\\CloudStream.exe\" set \"CS_SRC=${cmdPath(extract.absolutePath)}\"\r\n")
                script.append("if not defined CS_SRC for /d %%D in (\"${cmdPath(extract.absolutePath)}\\*\") do if exist \"%%D\\CloudStream.exe\" set \"CS_SRC=%%D\"\r\n")
                script.append("if not defined CS_SRC (echo no CloudStream.exe in the zip >> \"%CS_LOG%\" & goto restart)\r\n")
                script.append("rmdir /s /q \"${cmdPath(File(target, "app").absolutePath)}\"\r\nrmdir /s /q \"${cmdPath(File(target, "runtime").absolutePath)}\"\r\n")
                script.append("robocopy \"%CS_SRC%\" \"${cmdPath(target.absolutePath)}\" /E /XD data /R:3 /W:1 /NFL /NDL /NJH /NJS >> \"%CS_LOG%\"\r\n")
                script.append("rmdir /s /q \"${cmdPath(extract.absolutePath)}\" 2>NUL\r\n")
                script.append("echo %DATE% %TIME% installer finished, exit code %ERRORLEVEL% >> \"%CS_LOG%\"\r\n")
            }
            InstallKind.Other -> return
        }
        script.append(":restart\r\nstart \"\" \"${cmdPath(launcherPath)}\"\r\n")
        val scriptFile = File(dir, "cloudstream-update.cmd")
        scriptFile.writeText(script.toString())

        status = Status.Installing
        if (!startHidden(scriptFile, dir)) {
            pendingMarker?.delete()
            status = Status.Ready(release, file, isPatch = isPatch)
            Toasts.show("The update could not be started. Open the release page to install it by hand.", true)
            DesktopPlatform.openExternalBrowser(release.pageUrl)
            return
        }
        // the normal shutdown (settings are written), and the end of the process whatever it does: the installer waits for it
        java.awt.EventQueue.invokeLater {
            DesktopUiHost.window?.let { it.dispatchEvent(java.awt.event.WindowEvent(it, java.awt.event.WindowEvent.WINDOW_CLOSING)) }
        }
        Thread { Thread.sleep(10_000); Runtime.getRuntime().halt(0) }.apply { isDaemon = true }.start()
    }

    /** Starts `cmd /c script` with no console window, apart from this process (it goes on when the app ends) */
    private fun startHidden(script: File, workDir: File): Boolean {
        val command = "cmd.exe /d /c \"\"${script.absolutePath}\"\""
        val kernel = runCatching { com.sun.jna.platform.win32.Kernel32.INSTANCE }.getOrNull()
        if (kernel != null) {
            val CREATE_NO_WINDOW = 0x08000000L
            val CREATE_BREAKAWAY_FROM_JOB = 0x01000000L
            for (flags in listOf(CREATE_NO_WINDOW or CREATE_BREAKAWAY_FROM_JOB, CREATE_NO_WINDOW)) {
                val si = com.sun.jna.platform.win32.WinBase.STARTUPINFO()
                val pi = com.sun.jna.platform.win32.WinBase.PROCESS_INFORMATION()
                val ok = runCatching {
                    kernel.CreateProcess(null, command, null, null, false, com.sun.jna.platform.win32.WinDef.DWORD(flags), null, workDir.absolutePath, si, pi)
                }.getOrDefault(false)
                if (ok) {
                    runCatching { kernel.CloseHandle(pi.hProcess); kernel.CloseHandle(pi.hThread) }
                    return true
                }
            }
        }
        // no way to hide the window: it shows while the update runs
        return runCatching {
            ProcessBuilder("cmd.exe", "/d", "/c", script.absolutePath).directory(workDir)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            true
        }.getOrDefault(false)
    }
}
