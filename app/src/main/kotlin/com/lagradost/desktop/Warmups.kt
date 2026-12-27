package com.lagradost.desktop

import android.util.Log
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.RESULT_FAVORITES_STATE_DATA
import com.lagradost.cloudstream3.utils.RESULT_RESUME_WATCHING
import com.lagradost.cloudstream3.utils.RESULT_SUBSCRIBED_STATE_DATA
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE_DATA
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import com.lagradost.desktop.runtime.web.JcefRuntime
import kotlinx.coroutines.delay

/**
 * Work that the window's own thread used to do the first time a page needed it, done at the start on a thread of its own instead (measured in a
 * start-up of the packaged app with a real set of extensions: freezes of 0.6 s (resource files), 0.5-2.7 s (Jackson's first use) and 2-5 s
 * (Chromium starting) with the window on screen).
 */
object Warmups {
    private const val TAG = "Warmups"
    private const val KEY_JCEF_USED = "jcef_used_last_run"
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Called once the application object exists */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        JcefRuntime.onStarted = ::noteJcefUsed
        // Chromium (WebView) starts when an extension first needs a page or cookie (a site behind Cloudflare, for example), and the window pays for it
        // (its message pump runs on the window's thread). Starting it before the window shows when the last run needed it was tried: measured worse
        // than the lazy start (frames over 50 ms: 66 against 32 in the first 25 s), so it is off; -Dcloudstream.jcefearly=true brings it back.
        runCatching {
            val prefs = PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
            val usedLastRun = prefs.getBoolean(KEY_JCEF_USED, false)
            // JcefRuntime sets it again when it starts in this run
            if (usedLastRun) prefs.edit().putBoolean(KEY_JCEF_USED, false).apply()
            if (usedLastRun && System.getProperty("cloudstream.jcefearly") == "true" && !com.lagradost.desktop.runtime.web.WebRuntime.usesWebView2) {
                Log.i(TAG, "Chromium was needed in the last run: starting it now")
                JcefRuntime.startAsync()
            }
        }
        ioSafe {
            com.lagradost.cloudstream3.plugins.PluginLoadGate.awaitFirstFrame()
            work()
        }
    }

    /** Only the window registers Coil's factory. A get() during initApplication can win that race. */
    internal fun startWindow(light: Boolean) {
        ioSafe {
            runCatching { coil3.SingletonImageLoader.get(coil3.PlatformContext.INSTANCE) }
            runCatching {
                val acc = DataStoreHelper.getCurrentAccount()
                val defaultIcon = com.lagradost.desktop.ui.shell.ProfileIconCatalog.defaultFor(acc?.keyIndex ?: 0).id
                com.lagradost.desktop.ui.shell.ProfileIconLoader.loadAsync(defaultIcon)
            }
            if (light) return@ioSafe
            // Wait until the initial window reveal finishes so class loading never competes with startup frames.
            com.lagradost.desktop.ui.Startup.awaitRevealed()
            if (com.lagradost.desktop.ui.fluent.Appearance.light || com.lagradost.desktop.ui.fluent.Appearance.limitPreloading) return@ioSafe
            preloadUiClasses()
        }
    }

    /**
     * Loads bytecode for heavy screen, settings, and Fluent helper classes off the UI thread (`initialize = false`,
     * so no static initializers run off-EDT). Eliminates 200-600 ms disk + `ClassLoader.defineClass` hitches
     * when opening Settings, Search, Library, Schedule, Downloads, Extensions, or Details for the first time.
     */
    private suspend fun preloadUiClasses() {
        val cl = Warmups::class.java.classLoader
        val batches = listOf(
            // Settings & preferences (heaviest first-visit stall)
            listOf(
                "com.lagradost.desktop.ui.screens.settings.SettingsScreenKt",
                "com.lagradost.desktop.ui.screens.settings.ComposableSingletons\$SettingsScreenKt",
                "com.lagradost.desktop.ui.screens.settings.SettingsPagesKt",
                "com.lagradost.desktop.ui.screens.settings.SettingsModelKt",
                "com.lagradost.desktop.ui.screens.settings.FluentPreferencesKt",
                "com.lagradost.desktop.ui.screens.settings.LookSettingsKt",
                "com.lagradost.desktop.ui.screens.settings.PerformanceSettingsKt",
                "com.lagradost.desktop.ui.screens.settings.SecuritySettingsKt",
                "com.lagradost.desktop.ui.screens.settings.AboutHeroKt",
                "com.lagradost.desktop.ui.screens.settings.UpdateCardsKt",
                "com.lagradost.desktop.ui.screens.settings.SkinPreviewKt",
                "com.lagradost.desktop.ui.screens.settings.SubtitleSettingsKt",
                "com.lagradost.desktop.ui.screens.settings.StremioSettingsKt",
                "com.lagradost.desktop.ui.screens.settings.IptvSettingsKt",
                "com.lagradost.desktop.ui.screens.settings.ResetDialogsKt",
                "com.lagradost.cloudstream3.ui.settings.SettingsGeneralScreen",
                "com.lagradost.cloudstream3.ui.settings.SettingsPlayerScreen",
                "com.lagradost.cloudstream3.ui.settings.SettingsUIScreen",
                "com.lagradost.cloudstream3.ui.settings.SettingsUpdatesScreen",
                "com.lagradost.cloudstream3.ui.settings.SettingsAccountScreen",
                "com.lagradost.cloudstream3.ui.subtitles.SubtitlesScreen",
                "androidx.compose.ui.graphics.vector.VectorPainterKt",
                "androidx.compose.ui.graphics.vector.VectorPainter",
                "androidx.compose.ui.graphics.vector.VectorComponent",
                "androidx.compose.ui.graphics.vector.GroupComponent",
                "androidx.compose.ui.graphics.vector.PathComponent",
                "androidx.compose.ui.graphics.SkiaBackedPath_skikoKt",
            ),
            // Main navigation destinations
            listOf(
                "com.lagradost.desktop.ui.screens.home.HomeScreenKt",
                "com.lagradost.desktop.ui.screens.search.SearchScreenKt",
                "com.lagradost.desktop.ui.screens.search.ComposableSingletons\$SearchScreenKt",
                "com.lagradost.desktop.ui.screens.explore.ExploreScreenKt",
                "com.lagradost.desktop.ui.screens.explore.CompactExploreKt",
                "com.lagradost.desktop.ui.screens.explore.ExploreClient",
                "com.lagradost.desktop.ui.screens.library.LibraryScreenKt",
                "com.lagradost.desktop.ui.screens.schedule.ScheduleScreenKt",
                "com.lagradost.desktop.ui.screens.schedule.TimetableTabKt",
                "com.lagradost.desktop.ui.screens.schedule.ComingSoonTabKt",
                "com.lagradost.desktop.ui.screens.schedule.NoticesTabKt",
                "com.lagradost.desktop.ui.screens.downloads.DownloadsScreenKt",
                "com.lagradost.desktop.ui.screens.extensions.ExtensionsScreenKt",
                "com.lagradost.desktop.ui.screens.extensions.ExtensionsSnapshotKt",
                "com.lagradost.desktop.ui.screens.history.HistoryScreenKt",
                "com.lagradost.desktop.ui.screens.stats.StatsScreenKt",
            ),
            // Details, player, and shared Fluent components
            listOf(
                "com.lagradost.desktop.ui.screens.details.DetailsScreenKt",
                "com.lagradost.desktop.ui.screens.player.PlayerScreenKt",
                "com.lagradost.desktop.ui.fluent.MediaKt",
                "com.lagradost.desktop.ui.fluent.SkinCardsKt",
                "com.lagradost.desktop.ui.fluent.RichKt",
                "com.lagradost.desktop.ui.fluent.ScrollbarsKt",
                "com.lagradost.desktop.ui.shell.FloatingBarKt",
                "com.lagradost.desktop.ui.shell.ProviderSelectorKt",
            ),
        )
        for (batch in batches) {
            if (com.lagradost.desktop.ui.fluent.Appearance.light) return
            for (name in batch) {
                runCatching { Class.forName(name, false, cl) }
            }
            delay(40)
        }
        // Pre-warm pure data caches used by Settings subpages so first visit never blocks EDT.
        runCatching { com.lagradost.desktop.player.SubtitleEncoding.entries() }
        runCatching { com.lagradost.cloudstream3.actions.VideoClickActionHolder.getPlayers() }
        runCatching { com.lagradost.cloudstream3.ui.subtitles.SubtitlesScreen.sortedLanguages }
        // Pre-parse Settings vector drawables off-EDT so painterResource() hits AndroidResourceImages cache
        // synchronously instead of triggering 3-6 cascading produceState recompositions per Settings page.
        val density = androidx.compose.ui.unit.Density(1f)
        val settingsDrawables = intArrayOf(
            com.lagradost.cloudstream3.R.drawable.language_korean_latin_24px,
            com.lagradost.cloudstream3.R.drawable.plugin_lang,
            com.lagradost.cloudstream3.R.drawable.movie_edit_24px,
            com.lagradost.cloudstream3.R.drawable.netflix_download,
            com.lagradost.cloudstream3.R.drawable.arrow_or_edge_24px,
            com.lagradost.cloudstream3.R.drawable.arrow_and_edge_24px,
            com.lagradost.cloudstream3.R.drawable.battery_alert_24px,
            com.lagradost.cloudstream3.R.drawable.dns_24px,
            com.lagradost.cloudstream3.R.drawable.copy_all_24px,
            com.lagradost.cloudstream3.R.drawable.wifi_proxy_24px,
            com.lagradost.cloudstream3.R.drawable.ic_github_logo,
            com.lagradost.cloudstream3.R.drawable.quick_novel_icon,
            com.lagradost.cloudstream3.R.drawable.ic_baseline_discord_24,
            com.lagradost.cloudstream3.R.drawable.description_24px,
            com.lagradost.cloudstream3.R.drawable.benene,
            com.lagradost.cloudstream3.R.drawable.baseline_network_ping_24,
            com.lagradost.cloudstream3.R.drawable.play_arrow_24px,
            com.lagradost.cloudstream3.R.drawable.ic_baseline_people_24,
            com.lagradost.cloudstream3.R.drawable.pip_24px,
            com.lagradost.cloudstream3.R.drawable.aspect_ratio_24px,
            com.lagradost.cloudstream3.R.drawable.ic_baseline_speed_24,
            com.lagradost.cloudstream3.R.drawable.speedup,
            com.lagradost.cloudstream3.R.drawable.skip_next_24px,
            com.lagradost.cloudstream3.R.drawable.pause_24px,
            com.lagradost.cloudstream3.R.drawable.keyboard_double_arrow_right_24px,
            com.lagradost.cloudstream3.R.drawable.subtitles_gear_24px,
            com.lagradost.cloudstream3.R.drawable.cast,
            com.lagradost.cloudstream3.R.drawable.extension_24px,
            com.lagradost.cloudstream3.R.drawable.ic_baseline_tv_24,
            com.lagradost.cloudstream3.R.drawable.ic_baseline_filter_list_24,
            com.lagradost.cloudstream3.R.drawable.outline_18_up_rating_24,
            com.lagradost.cloudstream3.R.drawable.extention_renew2,
            com.lagradost.cloudstream3.R.drawable.extention_download,
            com.lagradost.cloudstream3.R.drawable.article_24px,
            com.lagradost.cloudstream3.R.drawable.save_as_24px,
            com.lagradost.cloudstream3.R.drawable.save_clock_24px,
            com.lagradost.cloudstream3.R.drawable.folder_24px,
            com.lagradost.cloudstream3.R.drawable.restore_page_24px,
            com.lagradost.cloudstream3.R.drawable.construction_24px,
            com.lagradost.cloudstream3.R.drawable.mobile_arrow_down_24px,
            com.lagradost.cloudstream3.R.drawable.baseline_theaters_24,
            com.lagradost.cloudstream3.R.drawable.audio_capture_24px,
            com.lagradost.cloudstream3.R.drawable.autorenew_24px,
            com.lagradost.cloudstream3.R.drawable.baseline_sync_24,
            com.lagradost.cloudstream3.R.drawable.ic_outline_account_circle_24,
        )
        for (id in settingsDrawables) {
            if (com.lagradost.desktop.ui.fluent.Appearance.light) return
            com.lagradost.desktop.ui.AndroidResourceImages.load(id, density, quiet = true)
        }
    }

    /** Remembers that Chromium was needed in this run (called by JcefRuntime when it starts) */
    fun noteJcefUsed() {
        runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit().putBoolean(KEY_JCEF_USED, true).apply() }
    }

    private inline fun timed(what: String, block: () -> Unit) {
        val t = System.currentTimeMillis()
        runCatching { block() }.onFailure { Log.w(TAG, "$what: ${it.message}") }
        Log.i(TAG, "$what warmed in ${System.currentTimeMillis() - t} ms")
    }

    // One record initializes the decoder for the whole type. The actual screens
    // read fresh data, so decoding an entire library here only creates garbage.
    private inline fun <reified T : Any> warmRecord(account: String, folder: String) {
        val context = AndroidRuntime.context
        val prefs = context.getSharedPrefs() as? SharedPreferencesImpl ?: return
        val key = prefs.firstKeyStartingWith("$account/$folder/") ?: return
        context.getKey<T>(key)
    }

    private fun warmResources() {
        // the compiled non-style value chunks of the app's strings (skipped in low-end PC mode; styles load lazily on demand)
        if (!com.lagradost.desktop.ui.fluent.Appearance.light) {
            timed("resources") { DesktopBootstrap.resourceIndex().warm(AndroidRuntime.context.resources.configuration) }
        }
    }

    private fun warmSavedData() {
        timed("saved data") {
            val account = DataStoreHelper.currentAccount
            runCatching { com.lagradost.cloudstream4.warmAppSettings() }
            runCatching { DesktopPlatform.downloadsDir() }
            runCatching { DataStoreHelper.searchPreferenceTags }
            runCatching { warmRecord<DownloadObjects.ResumeWatching>(account, RESULT_RESUME_WATCHING) }
            runCatching { warmRecord<DataStoreHelper.BookmarkedData>(account, RESULT_WATCH_STATE_DATA) }
            runCatching { warmRecord<DataStoreHelper.SubscribedData>(account, RESULT_SUBSCRIBED_STATE_DATA) }
            runCatching { warmRecord<DataStoreHelper.FavoritesData>(account, RESULT_FAVORITES_STATE_DATA) }
            runCatching { DataStoreHelper.getCurrentAccount() }
        }
    }

    private fun work() {
        val policy = com.lagradost.desktop.platform.StartupPolicy.current()
        // the bundled Chromium of older versions left about 560 MB in the data folder (its files and its profile); with WebView2 they are unused
        if (com.lagradost.desktop.runtime.web.WebRuntime.usesWebView2) ioSafe {
            delay(20_000)
            for (name in listOf("jcef", "webview")) {
                val dir = java.io.File(AndroidRuntime.dataDir, name)
                if (dir.isDirectory) {
                    val ok = dir.deleteRecursively()
                    Log.i(TAG, "old Chromium folder $name removed: $ok")
                }
            }
        }
        // the GPU player's video window class gets its black background before the first video (else that opens with a white flash)
        if (policy.warmNativeVideo) ioSafe {
            delay(2_500)
            com.lagradost.desktop.ui.screens.player.NativeVideo.warmUp()
        }
        // the subtitle fonts (copied out and their family names read from the files): the first video did this on the UI thread, ~30 % of its stall
        if (policy.prepareSubtitleFonts) {
            timed("subtitle fonts") { com.lagradost.desktop.player.SubtitleStyler.prepareFonts() }
        }
        // the configured upscaler's GLSL shaders (unpacked to disk ahead of the first video)
        if (policy.warmUpscalingShaders) {
            timed("upscaling shaders") {
                com.lagradost.desktop.player.Upscaling.shaders(policy.effectiveUpscaler)
            }
        }
        if (policy.deferResourceAndDataStoreWarmup) {
            ioSafe {
                com.lagradost.desktop.ui.Startup.awaitRevealed()
                delay(policy.deferredWarmupDelayMs)
                warmResources()
                delay(1_500)
                warmSavedData()
            }
        } else {
            warmResources()
            warmSavedData()
        }
        // extension files that the list of installed extensions lost (see PluginManager.adoptDownloadedPlugins) come back a little after the start
        ioSafe {
            delay(25_000)
            val n = com.lagradost.cloudstream3.plugins.PluginManager.adoptUnlistedPlugins(DesktopBootstrap.activity)
            if (n > 0) Log.i(TAG, "$n extensions taken back into the list of installed ones")
        }
        // new episodes of the titles with the bell on (looked for after startup reveal, then every few hours)
        if (com.lagradost.desktop.platform.MultiInstance.number == 1) {
            ioSafe {
                com.lagradost.desktop.ui.Startup.awaitRevealed()
                val aniListDelay = if (policy.deferAniListRefresh) policy.deferredAniListRefreshDelayMs else 0L
                runCatching { com.lagradost.desktop.notify.UpdateNotices.start(aniListDelayMs = aniListDelay) }
            }
        }
    }
}
