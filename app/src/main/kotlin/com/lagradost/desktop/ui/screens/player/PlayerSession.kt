package com.lagradost.desktop.ui.screens.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.isLiveStream
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.player.AudioTrack
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import com.lagradost.cloudstream3.ui.player.CSPlayerEvent
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.cloudstream3.ui.player.DisplayLink
import com.lagradost.cloudstream3.ui.player.DownloadEvent
import com.lagradost.cloudstream3.ui.player.EmbeddedSubtitlesFetchedEvent
import com.lagradost.cloudstream3.ui.player.EpisodeSeekEvent
import com.lagradost.cloudstream3.ui.player.ErrorEvent
import com.lagradost.cloudstream3.ui.player.NEXT_WATCH_EPISODE_PERCENTAGE
import com.lagradost.cloudstream3.ui.player.PRELOAD_NEXT_EPISODE_PERCENTAGE
import com.lagradost.cloudstream3.ui.player.PlayerEvent
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.PositionEvent
import com.lagradost.cloudstream3.ui.player.ResizedEvent
import com.lagradost.cloudstream3.ui.player.StatusEvent
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.desktop.player.SubtitleLoadEvent
import com.lagradost.desktop.player.SubtitleLoadState
import com.lagradost.cloudstream3.ui.player.SubtitlesUpdatedEvent
import com.lagradost.cloudstream3.ui.player.TimestampInvokedEvent
import com.lagradost.cloudstream3.ui.player.TimestampSkippedEvent
import com.lagradost.cloudstream3.ui.player.TracksChangedEvent
import com.lagradost.cloudstream3.ui.player.UPDATE_SYNC_PROGRESS_PERCENTAGE
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper.Companion.toSubtitleMimeType
import com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleEntity
import com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleSearch
import com.lagradost.cloudstream3.LoadResponse.Companion.getAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.getTMDbId
import com.lagradost.cloudstream3.ui.player.VideoEndedEvent
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper.getLinkPriority
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultFragment
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.getAutoSelectLanguageTagIETF
import com.lagradost.cloudstream3.utils.AppContextUtils.sortSubs
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.getViewPos
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.torrent.TorrentConsent
import com.lagradost.desktop.torrent.TorrentEngine
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ui.MpvSurfaceView
import com.lagradost.desktop.ui.Toasts
import com.lagradost.desktop.ui.fluent.Icons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

enum class Resize(val label: String, val keepAspect: Boolean, val panscan: Double) {
    Fit("Fit", true, 0.0),
    Fill("Stretch", false, 0.0),
    Zoom("Zoom to fill", true, 1.0),
    /** A film with its black bars in the picture itself (2.39:1 inside 16:9): the bars are cut off, so a wide screen is filled by the film */
    Crop("Crop black bars", true, 0.0),
}

/**
 * One playback page: loads the links of an episode through the engine's [PlayerGeneratorViewModel],
 * starts them in mpv in quality order, falls back to the next source on errors, saves the watch
 * position and moves between episodes. The native replacement of GeneratorPlayer's logic.
 */
class PlayerSession(
    private val vm: PlayerGeneratorViewModel,
    generator: VideoGenerator<*>,
    index: Int,
    private val sync: SyncViewModel,
    /** AniList / MAL / Simkl ids of the title (from its page): what the watched episode is reported to */
    syncData: Map<String, String>? = null,
    private val exit: () -> Unit,
) {
    private val ctx = DesktopBootstrap.activity
    private val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var governorTicks = 0

    val player = CS3IPlayer()
    val surface = MpvSurfaceView(ctx)

    /** Lowers the cost of the picture, step by step, on a PC that can not keep up */
    val governor = com.lagradost.desktop.player.PlaybackGovernor(
        surface,
        isPlaying = { status == CSPlayerLoading.IsPlaying && loadingText == null },
        onStep = { step ->
            showHud(Icons.Warning, if (step == 1) "This PC finds the video heavy: smooth motion off" else "This PC finds the video heavy: a lighter picture")
        },
        onStillSlow = {
            if (canOfferGpuPlayer()) {
                com.lagradost.desktop.ui.fluent.Overlays.show(
                    com.lagradost.desktop.ui.fluent.Overlays.Dialog(
                        title = "This video is heavy for this PC",
                        primary = "Use the GPU player", close = "Not now", width = androidx.compose.ui.unit.Dp(480f),
                        onPrimary = {
                            com.lagradost.desktop.ui.fluent.Appearance.nativePlayer = true
                            com.lagradost.desktop.ui.fluent.Appearance.save()
                            com.lagradost.desktop.ui.Toasts.show("The GPU player is on: open the video again to use it", false)
                        },
                    ) {
                        com.lagradost.desktop.ui.fluent.FText(
                            "The picture was made lighter and still does not keep up. The GPU player (Settings > Look > Native GPU player) lets the graphics card do the work and is much lighter on the processor. It takes effect from the next time a video is opened.",
                            color = com.lagradost.desktop.ui.fluent.Fluent.colors.textSecondary,
                        )
                    },
                )
            } else {
                val message = when {
                    com.lagradost.desktop.DesktopPlatform.isWindows && !com.lagradost.desktop.platform.Graphics.gpuVideoAllowed ->
                        "The picture was made lighter and still does not keep up. Safe graphics mode disables the GPU player for this run. Try choosing a lighter source (such as 720p or 1080p) or turning on Low-end PC mode in Settings > General > Performance."
                    com.lagradost.desktop.DesktopPlatform.isWindows && NativeVideo.broken ->
                        "The picture was made lighter and still does not keep up. The native GPU player failed for this run, so the standard player is being used. Try choosing a lighter source (such as 720p or 1080p) or turning on Low-end PC mode in Settings > General > Performance."
                    else ->
                        "The picture was made lighter and still does not keep up. Try choosing a lighter source (such as 720p or 1080p) or turning on Low-end PC mode in Settings > General > Performance."
                }
                com.lagradost.desktop.ui.fluent.Overlays.show(
                    com.lagradost.desktop.ui.fluent.Overlays.Dialog(
                        title = "This video is heavy for this PC",
                        close = "Close", width = androidx.compose.ui.unit.Dp(480f),
                    ) {
                        com.lagradost.desktop.ui.fluent.FText(
                            message,
                            color = com.lagradost.desktop.ui.fluent.Fluent.colors.textSecondary,
                        )
                    },
                )
            }
        },
        onUpscalerStep = { mode ->
            val shortLabel = mode.label.substringBefore(" (").substringBefore(", ")
            showHud(Icons.Warning, "GPU overloaded: upscaling lowered to $shortLabel")
        },
    )

    // ---- state read by the UI ----
    var status by mutableStateOf(CSPlayerLoading.IsBuffering); private set
    var positionMs by mutableStateOf(0L); private set
    var durationMs by mutableStateOf(0L); private set
    var bufferedMs by mutableStateOf(0L); private set
    var title by mutableStateOf(""); private set
    var episodeLabel by mutableStateOf<String?>(null); private set
    var sourceName by mutableStateOf<String?>(null); private set
    var resolution by mutableStateOf<String?>(null); private set
    /** False when mpv reports the current non-live source cannot seek (e.g. a server ignoring HTTP byte ranges) */
    var seekable by mutableStateOf(true); private set

    /** Shown over the video until playback starts; null once a source plays */
    var loadingText by mutableStateOf<String?>("Looking for sources…"); private set

    /** When the loading screen started to fade in (0: not shown): the copy in the main window and the one in the controls window fade in together */
    var loadingAppearAt = 0L

    /** When the source that is being started was asked for, so that the loading screen can say how long it has been waiting */
    var sourceStartedAt by mutableLongStateOf(0L); private set

    /** Where the source being started stands among the usable ones (-1 = none being started) */
    private var sourceIndex by mutableStateOf(-1)

    /** "Source 3 of 82" while a source is being started; the total is the live count, the same one as "82 sources found" next to it (it was frozen at
     *  the start: "Source 1 of 64" under "73 sources found") */
    val sourcePosition: String? get() = if (sourceIndex >= 0 && linksFound > 1) "Source ${sourceIndex + 1} of $linksFound" else null

    /** A source is being opened (as opposed to sources still being looked for): the loading screen offers to skip it */
    val startingSource: Boolean get() = playerActive && loadingText != null && !waitingForMore

    /** What the torrent engine is doing for a torrent source being started or playing (peers, speed, buffer); null for other sources */
    val torrent: com.lagradost.desktop.torrent.TorrentProgress? get() = if (playingTorrent) com.lagradost.desktop.torrent.TorrentEngine.progress ?: torrentStatus else null
    private var torrentStatus by mutableStateOf<com.lagradost.desktop.torrent.TorrentProgress?>(null)
    private var playingTorrent by mutableStateOf(false)
    /** A torrent is being opened (the engine starts, peers are found): the stall watch leaves it to the engine, which has time limits of its own */
    private var torrentBusy = false
    /** When the engine handed the torrent's stream to the player (0: none waiting for its first picture) */
    private var torrentHandedAt = 0L
    private var torrentJob: kotlinx.coroutines.Job? = null
    /** The address on this PC the engine made of the torrent that plays (what VLC is given) */
    private var resolvedTorrent: ExtractorLink? = null

    /** The source in use failed, there is no other one yet and more are still being collected: continues when one arrives */
    private var waitingForMore = false
    val waitingForMoreSources: Boolean get() = waitingForMore
    var linksFound by mutableStateOf(0); private set
    var canSkipLoading by mutableStateOf(false); private set

    /**
     * When the best source found so far starts by itself (System.currentTimeMillis, 0 = not planned, -1 = the user is choosing). The Android rule
     * waits for every extension unless a top-quality source turns up: with StreamPlay's dozens of sub-sources that was a minute and more on
     * "Looking for sources…" while 76 playable ones were already there, until "Play now" was pressed. The search goes on after the start.
     */
    var autoPlayAt by mutableStateOf(0L); private set

    private var autoPlayJob: Job? = null
    private var lastStartedInstance = -1

    /** The list of sources was opened: the user picks, nothing starts by itself */
    fun holdAutoPlay() {
        if (!playerActive) {
            autoPlayAt = -1L
            autoPlayJob?.cancel()
            autoPlayJob = null
        }
    }

    /** When the first playable source of this page came (0 = none yet) */
    private var firstUsableAt = 0L

    /**
     * The best source found so far is as good as waiting would make it: the source that played this title last time, or a direct 1080p (or
     * better) one that is not a huge file. Then the wait is [QUICK_AUTO_PLAY_MS], not [AUTO_PLAY_MS]: on CineStream a film started 6 s after its
     * first source every time (8-9 s after Play, 10-15 s to the picture) although a 1080p source was there within 3 s.
     */
    private fun bestIsGoodEnough(): Boolean {
        val top = firstUsableLink()?.link?.first ?: return false
        if (com.lagradost.desktop.net.LastSource.isPreferred(top)) return true
        if (TorrentEngine.isTorrent(top)) return false
        if (com.lagradost.desktop.ui.fluent.Appearance.smoothSources && com.lagradost.desktop.net.SourceWeight.heavy(top)) return false
        return top.quality in 1080..4320
    }

    private fun planAutoPlay() {
        if (autoPlayAt == -1L || playerActive || !canSkipLoading || failure != null) return
        val now = System.currentTimeMillis()
        if (firstUsableAt == 0L) firstUsableAt = now
        val at = firstUsableAt + if (bestIsGoodEnough()) QUICK_AUTO_PLAY_MS else AUTO_PLAY_MS
        // planned already, as soon or sooner
        if (autoPlayAt != 0L && autoPlayAt <= at) return
        autoPlayAt = at
        val instance = vm.state.instance
        autoPlayJob?.cancel()
        autoPlayJob = scope.launch {
            delay((at - System.currentTimeMillis()).coerceAtLeast(0L))
            if (!released && instance == vm.state.instance && autoPlayAt == at && !playerActive && canSkipLoading && failure == null) {
                skipLoading()
            }
        }
    }

    var failure by mutableStateOf<String?>(null); private set

    /** Sources are still being collected in the background (after "Play now", or while the first one plays) */
    var loadingMore by mutableStateOf(false); private set

    /** The first picture of this page has been played (the GPU player's window is shown from then on) */
    var picture by mutableStateOf(false); private set
    /** Bumped when the list of sources changed, so an open sources dialog shows new ones */
    var sourcesVersion by mutableStateOf(0); private set
    var activeStamp by mutableStateOf<VideoSkipStamp?>(null); private set

    var volume by mutableStateOf(prefs.getInt(VOLUME_KEY, 100)); private set
    // (-Dcloudstream.mute=true: test runs on the owner's PC start every video muted; the session applies its own mute state to the player, so it is set here)
    var muted by mutableStateOf(System.getProperty("cloudstream.mute") == "true"); private set
    var speed by mutableStateOf(1f); private set
    var resize by mutableStateOf(Resize.Fit); private set
    var subtitleDelayMs by mutableStateOf(0L); private set
    /** The sound later (+) or earlier (-) than the picture, for this video (player menu > Audio delay) */
    var audioDelayMs by mutableStateOf(0L); private set

    /** Short on-screen feedback for keyboard actions (volume, seek, speed ...), drawn like a macOS HUD */
    var hud by mutableStateOf<Hud?>(null); private set

    fun showHud(glyph: String, text: String, fraction: Float? = null) {
        hud = Hud(glyph, text, fraction)
    }

    fun clearHud(h: Hud) {
        if (hud === h) hud = null
    }

    /** What the subtitle loader is doing (fetching a file, done, gave up), shown as a small pill at the top of the picture; null = nothing to say */
    var subtitleStatus by mutableStateOf<SubtitleStatus?>(null); private set

    /** What the pill shows: the loader's own progress, else "looking" while sources (and the subtitles they bring) are still being collected and none shows yet */
    val subtitleIndicator: SubtitleStatus?
        get() {
            subtitleStatus?.let { return it }
            listsVersion // the list of subtitles changed: look again
            // not over the full-screen "Looking for sources…", which says the same
            if (lookingGaveUp || !loadingMore || loadingText != null || failure != null || subtitleChosenByUser || selectedSubtitle != null || preferredSubLang.isNullOrEmpty()) return null
            return lookingStatus
        }

    // one object, so that the pill's timer follows the identity of what it shows
    private val lookingStatus = SubtitleStatus(SubtitleLoadState.Loading, "Looking for subtitles…")

    /** The "looking" pill waited long enough for this video (a title that has no subtitles must not carry it for as long as the sources load) */
    private var lookingGaveUp by mutableStateOf(false)

    /** A short note in the same pill ("Subtitles auto-synced · Moved by -2.0 s", from the automatic subtitle timing) */
    fun showSubtitleNote(text: String) {
        subtitleStatus = SubtitleStatus(SubtitleLoadState.Loaded, text)
    }

    /** The pill is over: its time ran out, or what it said is done. "Looking" is not offered again for this video. */
    fun clearSubtitleStatus(status: SubtitleStatus) {
        if (status === lookingStatus) lookingGaveUp = true
        if (subtitleStatus === status) subtitleStatus = null
    }

    /** Bumped when subtitle lists or track lists changed, so menus recompose */
    var listsVersion by mutableStateOf(0); private set

    /** A text box of the player menu has the keyboard: the controls window takes it (else the keys are the player's shortcuts) */
    var typing by mutableStateOf(false)
    var episodeVersion by mutableStateOf(0); private set

    // ---- internal ----
    // observed (the Sources list marks it): a plain field left the list on the old source after another was picked
    private var selectedLink by mutableStateOf<VideoLink?>(null)
    private var selectedSubtitle: SubtitleData? = null
    /** The viewer chose a subtitle (or none) in this episode: the language based automatic choice must not take it back */
    private var subtitleChosenByUser = false
    /** Subtitles of this episode that could not be loaded: the automatic choice goes on with the next one */
    private val failedSubtitles = HashSet<String>()
    private var preferredSubLang: String? = getAutoSelectLanguageTagIETF()
    internal var playerActive = false
    private var isNextEpisode = false
    private var qualityProfile = 1
    private var maxEpisodeSet: Int? = null
    private var requestedStamps = false
    private var progressSavedAt = 0L
    internal var progressLastPosition = -1L
    internal var pendingProgress: (() -> Unit)? = null
    private var verifyJob: Job? = null
    // where the next source of this episode picks up: the saved position at first, then wherever the video was
    private var resumeMs = 0L
    private var released = false
    /** Still being built: set until the last line of the class has run (see the init block at its end) */
    private var constructing = true
    val isReleased: Boolean get() = released
    private var audioApplied = false
    private val removers = mutableListOf<() -> Unit>()

    private val currentMeta: Any? get() = vm.state.generatorState?.meta
    private val nextMeta: Any? get() = vm.state.generatorState?.nextMeta
    val hasNext: Boolean get() = vm.hasNextEpisode() == true
    val hasPrev: Boolean get() = vm.hasPrevEpisode() == true

    init {
        active = this
    }

    init {
        if (CS3IPlayer.preferredAudioTrackLanguage == null) CS3IPlayer.preferredAudioTrackLanguage = prefs.getString(AUDIO_LANG_KEY, null)
    }

    init {
        runCatching {
            val profiles = QualityDataHelper.getProfiles()
            qualityProfile = profiles.firstOrNull { it.types.contains(QualityDataHelper.QualityProfileType.WiFi) }?.id
                ?: profiles.firstOrNull()?.id ?: qualityProfile
        }
        player.setVideoSurface(surface)
        player.initCallbacks(::onEvent)
        player.onSeekableChanged = { ok -> if (!released) syncSeekable(ok) }
        updateTitle()
        applyVolume()
        vm.attachGenerator(generator, index)
        // like GeneratorPlayer: without the title's tracker ids nothing is ever reported to AniList / MAL / Simkl
        sync.addSyncs(syncData)
        sync.updateUserData()

        fun <T> LiveData<T>.watch(block: (T?) -> Unit) {
            // a value the page's model already holds (a session made again on the same page keeps the subtitles of the video before) arrives
            // during this registration, while the fields further down are not set yet ("subtitleChecks is null" broke the page): handled once built
            val observer = Observer<T> { v -> if (constructing) java.awt.EventQueue.invokeLater { if (!released) block(v) } else block(v) }
            observeForever(observer)
            removers += { removeObserver(observer) }
        }
        vm.currentStamps.watch { live ->
            if (live == null || live.instance != vm.state.instance) return@watch
            syncStampsToPlayer()
        }
        vm.currentSubtitles.watch { live ->
            if (live == null || live.instance != vm.state.instance) return@watch
            player.setActiveSubtitles(live.value)
            listsVersion++
            checkNewSubtitles()
            // downloaded subtitles can not be selected before the player loaded them
            if (live.value.lastOrNull()?.origin != SubtitleOrigin.DOWNLOADED_FILE) autoSelectSubtitles()
        }
        vm.loadingLinks.watch { live ->
            if (live == null || live.instance != vm.state.instance) return@watch
            when (val loading = live.value) {
                // nextEpisode() sets isNextEpisode right before loadLinksNext(), which posts Resource.Loading asynchronously: keep the flag for that load;
                // skip if playback already started for this exact instance (e.g., AUTO_SKIP_PRIORITY beat the posted Loading event)
                is Resource.Loading -> if (live.instance != lastStartedInstance) releaseForReload(clearNextEpisode = false)
                is Resource.Success -> {
                    if (waitingForMore) {
                        waitingForMore = false
                        val another = firstUsableLink()
                        if (another != null) loadLink(another.link, true, "Trying another source…") else noMoreSources()
                    } else startPlayer()
                }
                is Resource.Failure -> {
                    Toasts.show(loading.errorString, true)
                    if (waitingForMore) {
                        waitingForMore = false
                        firstUsableLink()?.let { loadLink(it.link, true, "Trying another source…") } ?: noMoreSources()
                    } else startPlayer()
                }
            }
        }
        vm.currentLinks.watch { live ->
            if (live == null || live.instance != vm.state.instance) return@watch
            // the source that played last for this title is the first choice (net/LastSource); clear on plain links so a previous title isn't overwritten
            com.lagradost.desktop.net.LastSource.titleKey = vm.state.generatorState?.response?.let { it.apiName + "|" + it.url }
            val usable = vm.state.sortLinks(qualityProfile).count { it.shouldUseLink }
            linksFound = usable
            sourcesVersion++
            canSkipLoading = usable > 0 && vm.generator?.canSkipLoading == true
            planAutoPlay()
            if (title.isBlank()) updateTitle()
            if (waitingForMore) firstUsableLink()?.let {
                waitingForMore = false
                loadLink(it.link, true, "Trying another source…")
            }
            if (!playerActive && autoPlayAt != -1L && failure == null && vm.state.links.any { link ->
                    getLinkPriority(qualityProfile, link.first) >=
                        QualityDataHelper.AUTO_SKIP_PRIORITY
                }
            ) startPlayer()
        }
        scope.launch {
            var lastGovernorAt = System.currentTimeMillis()
            while (true) {
                val more = playerActive && vm.isLoadingLinks
                if (more != loadingMore) loadingMore = more
                // waiting for a source that will never come: after "Play now" or auto-play the search ends without another update, and the screen said
                // "Looking for another one…" until the viewer left
                if (waitingForMore && !vm.isLoadingLinks) {
                    waitingForMore = false
                    val another = firstUsableLink()
                    if (another != null) loadLink(another.link, true, "Trying another source…") else noMoreSources()
                }
                val minimized = com.lagradost.desktop.DesktopLifecycle.windowMinimized
                if (playerActive) {
                    player.getPosition()?.let { if (it != positionMs) positionMs = it }
                    if (loadingText == null && positionMs > 0) resumeMs = positionMs
                    player.getDuration()?.let {
                        if (it > 0) {
                            val firstTime = durationMs <= 0L
                            if (it != durationMs) durationMs = it
                            // the subtitles were waiting for the film's length (a file that fits can only be told from one that does not now)
                            if (firstTime && !subtitleChosenByUser) afterSubtitleCheck()
                            if (firstTime && !live) probeChapters(it)
                        }
                    }
                    val buf = runCatching { (player.exoPlayer.bufferedPosition) }.getOrDefault(0L)
                    if (buf != bufferedMs) bufferedMs = buf
                    if (player.liveStream != live) {
                        live = player.liveStream
                        if (!live) { liveStartMs = 0L; liveEndMs = 0L; liveBehindMs = 0L; liveTicks = 0; barEdgeMs = 0L }
                    }
                    if (live) updateLive()
                    // every 5 s while visible: does this PC keep up with the picture (see PlaybackGovernor)
                    val nowMs = System.currentTimeMillis()
                    if (!minimized && nowMs - lastGovernorAt >= 5_000L) {
                        lastGovernorAt = nowMs
                        try {
                            governor.check()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                        }
                    }
                    val pos = positionMs
                    val stamp = allStamps().firstOrNull { pos >= it.timestamp.startMs && pos < it.timestamp.endMs }
                    if (stamp != activeStamp) activeStamp = stamp
                    if (status == CSPlayerLoading.IsPlaying && loadingText == null) publishDiscordPresence(immediate = false)
                }
                val hudShown = PlayerDev.controlsShown
                val nearEnd = durationMs > 0L && (durationMs - positionMs) in 1..30_000L
                val tickMs = when {
                    minimized -> 1_000L
                    hudShown || live || nearEnd || loadingText != null -> 250L
                    status == CSPlayerLoading.IsPaused -> 1_000L
                    else -> 500L
                }
                delay(tickMs)
            }
        }
        watchStalls()
        vm.loadLinks()
    }

    // ---- a source that stops delivering data: retry once, then move on (instead of buffering for ever)
    private var stallPosition = -1L
    private var stallBuffered = -1L
    private var stallSince = 0L
    private var stallRetries = 0
    /** Since when mpv has downloaded nothing while the video waits (0: data is coming in), see watchStalls */
    private var noDataSince = 0L
    // a source the viewer chose in the list gets longer to start: a huge file (a 48 GB MP4 reads its index for ~20 s) is still loading
    private var pickedByHand = false

    // ---- a jump that never lands: a server that takes the new range request and answers nothing leaves the picture loading until you jump again
    private var seekTarget = -1L
    private var seekAt = 0L
    private var seekKicks = 0

    private fun markSeek(target: Long) {
        seekTarget = target
        seekAt = System.currentTimeMillis()
        seekKicks = 0
    }

    /** Still loading 6 s (then 12 s) after a jump: the jump is asked for again, which is what jumping again by hand did */
    private fun kickStuckSeek(now: Long) {
        if (seekTarget < 0) return
        if (!playerActive || loadingText != null || failure != null || status != CSPlayerLoading.IsBuffering) {
            // it landed (playing, or paused by the viewer), or the source changed
            if (status == CSPlayerLoading.IsPlaying || status == CSPlayerLoading.IsPaused || !playerActive || loadingText != null) seekTarget = -1L
            return
        }
        if (seekKicks >= 2 || now - seekAt < 6_000L * (seekKicks + 1)) return
        seekKicks++
        android.util.Log.i("PlayerSession", "jump to $seekTarget ms still loading after ${now - seekAt} ms: asking again (#$seekKicks)")
        player.seekTo(seekTarget)
    }

    /**
     * A new open of a source gets the whole wait. The clock only restarted when the position or the buffer moved, so a source opened again 15 s into a
     * slow first try was given up 4.6 s later, just as its playlist had come in (seen in a real log: "no progress for 20007 ms" for a 4.6 s old open).
     */
    private fun restartStallClock() {
        stallSince = System.currentTimeMillis()
        stallPosition = -1L
        stallBuffered = -1L
    }

    private fun watchStalls() {
        scope.launch {
            while (true) {
                delay(2000)
                kickStuckSeek(System.currentTimeMillis())
                // a torrent trickles in: mpv's buffer keeps growing, so it never counts as stalled, yet no picture comes (a 1-peer swarm sat
                // on the loading screen for 3+ minutes). With another source to go to, 60 s after the hand-over is enough.
                if (torrentHandedAt > 0 && (!playingTorrent || loadingText == null)) torrentHandedAt = 0
                if (torrentHandedAt > 0 && playerActive && failure == null && !pickedByHand && System.currentTimeMillis() - torrentHandedAt > 60_000 && nextLink() != null) {
                    android.util.Log.i("PlayerSession", "torrent gave no picture 60 s after the hand-over: next source")
                    TorrentEngine.markFailed()
                    torrentHandedAt = 0
                    onStalled()
                    continue
                }
                val waiting =playerActive && failure == null && !waitingForMore && !torrentBusy && (startingSource || status == CSPlayerLoading.IsBuffering)
                val now = System.currentTimeMillis()
                // desktop: is anything coming in at all (mpv's download rate)? A dead connection gets its first reload after DEAD_LINK_MS instead of the
                // 14-45 s below, which are for servers that are slow but sending: one hung HLS connection held a film 20 s on a still screen, and the reload
                // played it 3.7 s later. Anything over 1 KB/s is a server still sending, and the limits below stay as they are.
                // read off the UI thread: the read waits for mpv's core, and this runs exactly when mpv may be stuck on a network read
                val speed = if (waiting && !playingTorrent) withContext(Dispatchers.IO) { player.getMpvPropertyString("cache-speed") }?.toDoubleOrNull() else null
                if (speed == null || speed > 1024.0) noDataSince = 0L else if (noDataSince == 0L) noDataSince = now
                // a torrent that is coming in is not stalled while it starts: the player first reads the end of the file (an mkv's index), which comes from
                // the peers at their pace, so neither position nor buffer moves (a 322-seeder release was left 14 s after the hand-over, just as it came in).
                // The 60 s rule above still ends a start that gives no picture
                val torrentFlowing = playingTorrent && startingSource && (TorrentEngine.progress?.speedBps ?: 0L) >= 32L * 1024
                if (!waiting || torrentFlowing || positionMs != stallPosition || bufferedMs != stallBuffered) {
                    stallPosition = positionMs
                    stallBuffered = bufferedMs
                    stallSince = now
                    continue
                }
                // the file opening is progress: a live channel that opened after 20.3 s was reloaded 12 ms later (liveStream was set by then, so it no longer
                // counted as "opening", and neither position nor buffer had moved yet)
                if (player.fileOpenedAt > stallSince) stallSince = player.fileOpenedAt
                // a source that has not shown a picture after 20 s is not worth waiting for (it used to be 35 s); one that stops half way gets 25 s
                // (with another source to go to, 14 s: VegaMovies lists several mirrors and a dead first one cost 20 s each time)
                // A live channel that the playlist server has read (it is live, and its manifest came) is still opening, one stream after the other: WILLOW lists 8 and
                // took 14 to 18 s on a network with a slow CDN, the 14 / 20 s limit reloaded it every time before it showed a picture, for ever.
                // (mpv's own state decides, not loadingText: it is already gone while the channel is still opening; once the file is open, liveStream is set and a stall is a stall)
                val openingLive = player.opensLive() && !player.liveStream
                val opened = player.fileOpenedAt
                if (stallRetries == 0 && !openingLive && opened > 0 && noDataSince != 0L && now - maxOf(noDataSince, opened, stallSince) > DEAD_LINK_MS) {
                    android.util.Log.i("PlayerSession", "nothing came in for ${now - maxOf(noDataSince, opened, stallSince)} ms (dead connection): reloading now")
                    stallSince = now
                    noDataSince = 0L
                    onStalled()
                    continue
                }
                val limit = if (openingLive) 45_000 else if (startingSource) (if (pickedByHand) 45_000 else if (nextLink() != null) 14_000 else 20_000) else 20_000
                if (now - stallSince > limit) {
                    android.util.Log.i("PlayerSession", "no progress for ${now - stallSince} ms (limit $limit ms, starting=$startingSource, opening live=$openingLive, byHand=$pickedByHand)")
                    stallSince = now
                    onStalled()
                }
            }
        }
    }

    private fun onStalled() {
        // a source that never opened (not one that stopped half way) fails the same way again: on to the next source at once
        val neverStarted = loadingText != null
        if (neverStarted && backToFallback("That source is not responding.")) return
        if (stallRetries == 0 && !(neverStarted && nextLink() != null)) {
            stallRetries++
            Toasts.show("The connection is slow, trying again…", false)
            restartStallClock()
            player.reloadPlayer(ctx)
        } else {
            if (reloadIfStale()) { stallRetries = 0; return }
            stallRetries = 0
            // a source that never showed a picture is marked as failed: the next one after the last was "the first one not failed yet", so a title whose
            // links all refuse this PC (AniVortex's vkuser.net links are bound to the extension's server address) went round them every 14 s for ever
            if (neverStarted) selectedLink?.let(::markLinkErrored)
            if (nextLink() != null) {
                Toasts.show("This source is not responding, trying the next one", false)
                nextMirror("That source is not responding. Trying the next one…")
            } else if (vm.isLoadingLinks) {
                waitForMoreSources("That source is not responding. Looking for another one…")
            } else {
                loadingText = null
                failure = if (neverStarted) "None of the sources could be played." else "The source stopped responding."
            }
        }
    }

    private fun markLinkErrored(link: VideoLink) {
        vm.modifyState { addError(link) }
        linksFound = vm.state.sortLinks(qualityProfile).count { it.shouldUseLink }
        sourcesVersion++
    }

    /** The best source that has not failed (a source that arrived later may rank above the one that did) */
    private fun firstUsableLink(): DisplayLink? =
        pickFirstUsableLink(vm.state.sortLinks(qualityProfile), vm.state.erroredLinks)

    /** The source in use failed and there is no other one yet: start one when it arrives. */
    private fun waitForMoreSources(text: String) {
        selectedLink?.let(::markLinkErrored)
        waitingForMore = true
        sourceIndex = -1
        loadingText = text
    }

    private fun noMoreSources() {
        vm.forceClearCache = true
        loadingText = null
        failure = "None of the sources could be played."
    }

    // ------------------------------------------------------------------ playback

    private fun getPos(): Long {
        val localGen = vm.generator as? com.lagradost.desktop.ui.DropOpen.LocalFileGenerator
        if (localGen != null) {
            return if (localGen.startFromBeginning) 0L else com.lagradost.desktop.platform.LocalVideos.getResumeMs(localGen.sourceFile)
        }
        // "Start from beginning" on the details page: this video starts at 0:00 once (its saved progress stays until it is played)
        if (StartOver.take(vm.state.generatorState?.id)) return 0L
        val durPos = getViewPos(vm.state.generatorState?.id) ?: return 0L
        if (durPos.duration == 0L) return 0L
        if (durPos.position * 100L / durPos.duration > 95L) return 0L
        return durPos.position
    }

    private fun startPlayer() {
        if (playerActive || released) return
        val first = firstUsableLink()?.link
        if (first == null) {
            noLinksFound()
            return
        }
        startEpisode(first, byHand = false)
    }

    private fun startEpisode(first: VideoLink, byHand: Boolean) {
        // used once: the flag stayed on after the first episode switch and every later video (a half-watched episode from the list, Reload) began at 0:00
        resumeMs = if (isNextEpisode) 0L else getPos()
        isNextEpisode = false
        positionMs = resumeMs
        loadLink(first, false, byHand = byHand)
        updateTitle()
    }

    private fun noLinksFound() {
        vm.forceClearCache = true
        failure = "No playable sources were found."
        loadingText = null
        Toasts.show("No links found", true)
    }

    /**
     * [reason] is what the loading screen says (a failed source: "trying the next one"); [resumeAt] carries on at that position instead
     * of where the playing video is (a stream that ended early is continued where it broke off).
     */
    // [byHand] is set before anything starts: a torrent job runs at once on this thread and read the flag while it was still false (a picked torrent got the short limits)
    private fun loadLink(link: VideoLink, sameEpisode: Boolean, reason: String? = null, resumeAt: Long? = null, byHand: Boolean = false) {
        stallRetries = 0
        stopThumbs()
        pickedByHand = byHand
        if (link != selectedLink) prematureRetries = 0
        // another source of the same episode carries on where the video was (not at 0:00)
        if (resumeAt != null) resumeMs = resumeAt
        else if (sameEpisode && playerActive && loadingText == null) player.getPosition()?.let { if (it > 0) resumeMs = it }
        playerActive = true
        lastStartedInstance = vm.state.instance
        autoPlayJob?.cancel()
        autoPlayJob = null
        waitingForMore = false
        selectedLink = link
        audioApplied = false
        repickSubtitleForSource()
        failure = null
        loadingText = reason ?: "Starting playback…"
        playingSince = 0L
        loadStartMs = resumeMs
        viewerMovedLive = false
        sourceStartedAt = System.currentTimeMillis()
        val usable = vm.state.sortLinks(qualityProfile).filter { it.shouldUseLink }
        val at = usable.indexOfFirst { it.link == link }
        sourceIndex = at
        linksFound = usable.size
        sourcesVersion++
        sourceName = link.first?.name ?: link.second?.name
        resolution = null
        seekable = true
        if (!sameEpisode) {
            requestedStamps = false
            activeStamp = null
        }
        updateTitle()
        verifyJob?.cancel()
        link.first?.let { l ->
            verifyJob = scope.launch(Dispatchers.IO) {
                runCatching {
                    if (l.extractorData != null) com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(l.source)?.extractorVerifierJob(l.extractorData)
                }
            }
        }
        // subtitles inside the video belong to the file they came from: mpv knows them by track number, and "track 3" of the next source is
        // another language, a signs-only track or nothing (wrong subtitles after a source switch). This file lists its own once it is open,
        // and a track chosen in the old file is replaced by the same language in the new one
        if (vm.state.subtitles.any { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO }) vm.modifyState { set(subtitles.filter { it.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO }) }
        // the subtitle files of the torrent played before go with it, before the list below is handed to the player: removed after it, the new
        // source was still opened with them (and with the one chosen, a file of another release, read from a torrent the engine had dropped)
        vm.state.subtitles.filter { TorrentEngine.isOwnAddress(it.url) }.takeIf { it.isNotEmpty() }?.let { gone -> vm.modifyState { set(subtitles - gone.toSet()) } }
        if (selectedSubtitle?.let { TorrentEngine.isOwnAddress(it.url) } == true) {
            selectedSubtitle = null
            subtitleChosenByUser = false
        }
        failedSubtitles.removeAll { it.toIntOrNull() != null }
        if (selectedSubtitle?.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) {
            selectedSubtitle = null
            subtitleChosenByUser = false
        }
        if (!sameEpisode) announcedSubtitle = null
        val subtitles = vm.state.subtitles
        val (url, uri) = link
        // remembered as the wanted subtitle, so that the player's progress reports (and a dead file's replacement) are about it
        val initialSubtitle = (if (sameEpisode) selectedSubtitle else null) ?: autoSubtitle(subtitles, settings = true, downloads = true)
        selectedSubtitle = initialSubtitle
        // a live channel starts at its live picture: a position carried over from the source that played before (or saved from an earlier visit) is on another clock
        // and, on a channel whose clock counts from its window, put a source switch at the oldest picture, minutes behind live
        val liveChannel = (currentMeta as? ResultEpisode)?.tvType?.isLiveStream() == true || live || player.liveStream
        val startAt = if (liveChannel) null else resumeMs.takeIf { it > 0L }
        // another source of a live channel does not carry on where the old one was: it starts a little behind the live picture (30 s, or the oldest picture when the channel keeps
        // less), so there is something in front of it; a recording carries on where it was
        player.liveStartBehindS = if (liveChannel && sameEpisode) LIVE_SWITCH_BEHIND_S else 0.0
        // a stream with several audio languages is given the one chosen before (see applyPreferredAudio); a channel keeps its own default
        player.hlsAudioLanguage = if (liveChannel) null else CS3IPlayer.preferredAudioTrackLanguage
        val begin: (ExtractorLink?) -> Unit = { toPlay ->
            restartStallClock()
            player.loadPlayer(
                ctx, sameEpisode, toPlay, uri,
                startPosition = startAt,
                subtitles = subtitles,
                subtitle = initialSubtitle,
                preview = true,
            )
            if (!sameEpisode) {
                chapterProbeJob?.cancel()
                chapters = emptyList()
                chapterStamps = emptyList()
                cachedChapterStarts = emptyList()
                cachedStampsRef = null
                if (abLoop.hasA) {
                    abLoop = abLoop.clear()
                    player.setAbLoop("no", "no")
                }
                player.addTimeStamps(emptyList())
                player.setSubtitleOffset(0)
                subtitleDelayMs = 0
                setAudioDelay(0)
            }
            applyVolume()
            applyResize()
            player.setPlaybackSpeed(speed)
        }
        torrentJob?.cancel()
        if (!TorrentEngine.isTorrent(url)) {
            torrentBusy = false
            playingTorrent = false
            torrentStatus = null
            TorrentEngine.release(this)
            begin(url)
            return
        }
        // a magnet / torrent source: the engine finds the peers and gives the player an address on this PC to play
        if (!TorrentEngine.ready) {
            // the questions are open: the stall watch waits for the answer
            torrentBusy = true
            TorrentConsent.request(
                onReady = { if (!released && selectedLink == link) loadLink(link, sameEpisode, reason, resumeAt = startAt, byHand = pickedByHand) },
                onDecline = {
                    torrentBusy = false
                    if (!released && selectedLink == link) {
                        val back = fallbackLink
                        if (back != null) {
                            // a source picked by hand: the video that was playing carries on
                            fallbackLink = null
                            selectedLink = back
                            sourcesVersion++
                            loadingText = null
                            Toasts.show("Torrent streaming is off", false)
                        } else {
                            loadingText = null
                            failure = "This source is a torrent. Turn on torrent streaming in Settings > Stremio & torrents to play it."
                        }
                    }
                },
            )
            return
        }
        torrentBusy = true
        playingTorrent = true
        torrentStatus = null
        // the file that was loading (the source before, which gave no picture) is stopped now: it kept reading its torrent while this one was opened,
        // which made the engine add that torrent again and took this one's speed, and its failure, when it came, was taken for this source's
        // ("unrecognized file format" skipped a 322-seeder release). A video that plays on while a picked source is tried is left playing
        if (fallbackLink == null) player.stopFile()
        torrentJob = scope.launch {
            try {
                // another source to go to (not when the viewer picked this one): a dead or far too slow torrent is left sooner
                val alternative = !pickedByHand && nextLink() != null
                val runtime = (currentMeta as? ResultEpisode)?.runTime?.takeIf { it > 0 }?.times(60)
                val opened = TorrentEngine.open(url!!, alternative, runtime, resumeMs = startAt, owner = this@PlayerSession, next = nextLink()?.link?.first) { p ->
                    torrentStatus = p
                    if (selectedLink == link && loadingText != null) loadingText = torrentLine(p)
                }
                torrentBusy = false
                torrentHandedAt = System.currentTimeMillis()
                val resolved = opened.link
                resolvedTorrent = resolved
                if (!released && selectedLink == link) {
                    // subtitle files that came in the torrent (a "Subs" folder, "Film.en.srt"): in the list like any other, made for this very release
                    if (opened.subtitles.isNotEmpty()) vm.addSubtitles(opened.subtitles.map { s ->
                        SubtitleData(s.name, "", s.url, SubtitleOrigin.URL, s.url.substringBefore('?').toSubtitleMimeType(), emptyMap(),
                            s.language?.let { com.lagradost.cloudstream3.utils.SubtitleHelper.fromLanguageToTagIETF(it) } ?: s.language)
                    }.toSet())
                    begin(resolved)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // not stopped here (this job still runs): the engine was taken over (another window opened a torrent, torrents were turned
                // off). The loading screen stayed up for good; it says so now, and no other source is started (it would take the engine back)
                if (isActive && !released && selectedLink == link) {
                    torrentBusy = false
                    loadingText = null
                    failure = "The torrent was stopped: another window started one, or torrent streaming was turned off."
                }
                throw e
            } catch (t: Throwable) {
                torrentBusy = false
                android.util.Log.w("PlayerSession", "torrent source failed: ${t.message}")
                if (!released && selectedLink == link) onPlayerError(t)
            }
        }
    }

    /** One line for the loading screen while a torrent is opened */
    private fun torrentLine(p: com.lagradost.desktop.torrent.TorrentProgress): String = p.phase + if (p.percent > 0 && p.phase.startsWith("Buffer")) " · ${p.percent} %" else ""

    internal fun releaseForReload(clearNextEpisode: Boolean = true) {
        otherSearchGen++
        otherSearch?.cancel()
        otherSearch = null
        otherProviders.clear()
        searchingOthers = false
        searchedOthers = false
        otherSearchDone = 0
        otherSearchTotal = 0
        pingGen++
        pingGroup?.cancel()
        pingGroup = null
        pingInFlightKeys.clear()
        activePingJobs = 0
        pingingSources = false
        sourcePings = emptyMap()
        autoPlayJob?.cancel()
        autoPlayJob = null
        stopThumbs()
        flushProgress()
        SubtitleSync.cancel()
        player.release()
        progressLastPosition = -1L
        pendingProgress = null
        durationMs = 0L
        positionMs = 0L
        bufferedMs = 0L
        // clear previous playback error and state so reloading sources or switching episodes shows the loading screen instead of the old failure
        failure = null
        status = CSPlayerLoading.IsBuffering
        picture = false
        sourceIndex = -1
        sourceName = null
        resolution = null
        activeStamp = null
        requestedStamps = false
        seekTarget = -1L
        live = false
        liveStartMs = 0L
        liveEndMs = 0L
        liveBehindMs = 0L
        liveTicks = 0
        barEdgeMs = 0L
        subtitlesFirstSeenAt = 0L
        selectedSubtitle = null
        subtitleChosenByUser = false
        failedSubtitles.clear()
        subtitleStatus = null
        lookingGaveUp = false
        announcedSubtitle = null
        // subtitle checks and timers of the episode left behind kept running, holding subtitleGate permits, keeping wantedUnchecked above 0,
        // and firing afterSubtitleCheck() into the new episode
        subtitleEpoch.incrementAndGet()
        subtitleCheckJob?.cancel()
        subtitleCheckJob = null
        choosingTimer?.cancel()
        choosingTimer = null
        durationTimer?.cancel()
        durationTimer = null
        wantedUnchecked.set(0)
        subtitleSeen.clear()
        subtitleChecks.clear()
        otherSubtitlesWanted = kotlinx.coroutines.CompletableDeferred()
        fallbackLink = null
        selectedLink = null
        playerActive = false
        loadingText = "Looking for sources…"
        linksFound = 0
        sourcesVersion++
        canSkipLoading = false
        autoPlayAt = 0L
        firstUsableAt = 0L
        // "from the start" is for the next episode only: when it found no links and another episode was picked (or the sources were reloaded), the
        // flag stayed and that episode lost its saved place
        if (clearNextEpisode) isNextEpisode = false
        // a torrent that was still opening for the episode left behind: its job went on, its peers and progress stayed on the new episode's
        // loading screen, and torrentBusy kept errors and stalls of the new sources unseen until a plain source was loaded. The engine itself
        // stays: the next episode of a season pack is fetched ahead in it
        torrentJob?.cancel()
        torrentJob = null
        torrentBusy = false
        playingTorrent = false
        torrentStatus = null
        torrentHandedAt = 0
        resolvedTorrent = null
        vm.modifyState { setError(emptyList()) }
    }

    private fun nextLink(): DisplayLink? =
        pickNextLink(vm.state.sortLinks(qualityProfile), vm.state.erroredLinks, selectedLink, fallbackLink)

    val hasNextMirror: Boolean get() = nextLink() != null

    fun nextMirror(reason: String? = null) {
        val next = nextLink()
        if (next == null) noLinksFound() else loadLink(next.link, true, reason)
    }

    /** "Try next source" on the loading screen: the one given up on counts as failed, or the list came round to it again after the last one */
    fun skipStartingSource() {
        selectedLink?.let(::markLinkErrored)
        nextMirror()
    }

    // a stream that ends long before its end: tried again where it broke off once, then the next source
    private var prematureRetries = 0
    // when the picture of the current source appeared and from where it was started
    private var playingSince = 0L
    private var loadStartMs = 0L

    /**
     * mpv says "end of file". That is only true near the end of a long video. A stream that the server (or a dropped connection) cut
     * off earlier, or one that ends within seconds after it started, used to leave the player paused on a frame without any sign.
     */
    private fun endedTooEarly(): Boolean {
        val duration = durationMs
        if ((currentMeta as? ResultEpisode)?.tvType?.isLiveStream() == true) return false
        // nothing played at all: the file opened and "ended" at 0 of 0 (an AVI from a torrent whose data had not come yet). A failure, not the end:
        // taken as the end, a series went on to the next episode
        // (from where this load started: a resumed episode's position is the resume point until the file reports one, so "under 1 s" missed
        // every episode with saved progress, and the series still went on to the next one)
        if (duration <= 0L && positionMs < loadStartMs + 1_000L) return true
        if (duration < 120_000L) return false
        val position = positionMs
        if (position < duration - 25_000L) return true
        val played = if (playingSince > 0) System.currentTimeMillis() - playingSince else 0L
        return played < 20_000L && loadStartMs < duration - 120_000L
    }

    private fun onPrematureEnd() {
        val link = selectedLink ?: return
        val duration = durationMs
        // where it broke off; a stream that "ended" right away carries on from where this load started
        val at = if (positionMs >= duration - 1_500L) loadStartMs else positionMs
        android.util.Log.w("NativePlayer", "ended too early at $positionMs of $duration, source ${link.first?.name?.lineSequence()?.firstOrNull()}")
        // A source that played cleanly for 2+ minutes after an earlier reconnect gets its recovery retry back.
        if (prematureRetries > 0 && playingSince > 0 && System.currentTimeMillis() - playingSince >= 120_000L) {
            prematureRetries = 0
        }
        if (prematureRetries == 0) {
            prematureRetries++
            Toasts.show("The connection was lost, reconnecting…", false)
            loadLink(link, true, "The connection was lost. Reconnecting…", resumeAt = at, byHand = pickedByHand)
            return
        }
        if (reloadIfStale()) return
        markLinkErrored(link)
        if (nextLink() != null) {
            Toasts.show("This source keeps stopping, trying the next one", false)
            nextMirror("That source keeps stopping. Trying the next one…")
        } else if (vm.isLoadingLinks) {
            waitForMoreSources("That source keeps stopping. Looking for another one…")
        } else {
            loadingText = null
            failure = "The video stopped before its end and no other source is left."
        }
    }

    private var staleReloadAt = 0L

    /**
     * The links of this episode were asked for 20+ minutes ago (a long pause): many sites sign their addresses for a limited time, and the other links of
     * that batch are just as old. The source that stopped was reloaded once, then each old link was tried in turn, and the end was "no other source is
     * left". Fresh links are asked for once instead (the position is kept: [reloadSources] saves it first).
     */
    private fun reloadIfStale(hasBackupMirror: Boolean = nextLink() != null || vm.isLoadingLinks): Boolean {
        val now = System.currentTimeMillis()
        val isLocal = vm.generator is com.lagradost.desktop.ui.DropOpen.LocalFileGenerator
        if (!com.lagradost.desktop.player.StreamRecovery.shouldReloadExpiredLinks(
                hasPicture = picture,
                released = released,
                playingTorrent = playingTorrent,
                isLocalFile = isLocal,
                linksRequestedAtMs = vm.linksRequestedAt,
                lastStaleReloadAtMs = staleReloadAt,
                nowMs = now,
                hasBackupMirror = hasBackupMirror,
            )
        ) return false
        staleReloadAt = now
        android.util.Log.i("PlayerSession", "the source stopped and its links are ${(now - vm.linksRequestedAt) / 60_000} min old: asking for fresh links")
        Toasts.show("The video link has expired, getting a fresh one…", false)
        reloadSources()
        return true
    }

    private fun onPlayerError(error: Throwable) {
        // a source picked by hand that fails goes back to the video that plays first: 20 min into a film, a failed pick reloaded every source
        // (the playing video stopped) because the old links counted as expired
        if (backToFallback("That source could not be played.")) return
        val live = (currentMeta as? ResultEpisode)?.tvType?.isLiveStream() == true
        val autoplay = runCatching { prefs.getBoolean(ctx.getString(R.string.autoplay_next_key), true) }.getOrDefault(true)
        if (com.lagradost.desktop.player.StreamRecovery.shouldAdvanceNearEndError(
                hasPicture = picture,
                isLive = live,
                autoplayNext = autoplay,
                hasNextEpisode = hasNext,
                positionMs = positionMs,
                durationMs = durationMs,
            )
        ) {
            android.util.Log.i("NativePlayer", "stream broke near episode end ($positionMs / $durationMs ms): advancing to next episode")
            flushProgress()
            nextEpisode()
            return
        }
        val hasBackup = nextLink() != null || vm.isLoadingLinks
        if (reloadIfStale(hasBackupMirror = hasBackup)) return
        selectedLink?.let(::markLinkErrored)
        android.util.Log.e("NativePlayer", "playerError ${selectedLink?.first?.name}: ${error.message}", error)
        val message = error.message ?: error.toString()
        if (nextLink() != null) {
            Toasts.show("Source failed, trying the next one.\n$message", false)
            nextMirror("That source did not work. Trying the next one…")
        } else if (vm.isLoadingLinks) {
            // more sources are still coming in: not an error yet
            waitForMoreSources("That source did not work. Looking for another one…")
        } else {
            vm.forceClearCache = true
            loadingText = null
            failure = "Playback failed: $message" + if (live) "\nLive events only have a stream while they are on; if this one has not started yet (or its link expired), try again closer to the start time." + com.lagradost.desktop.net.VpnHint.noteForLive() else ""
        }
    }

    // ------------------------------------------------------------------ events

    internal fun onEvent(event: PlayerEvent) {
        if (released || !playerActive) return
        when (event) {
            is StatusEvent -> {
                status = event.isPlaying
                if (event.isPlaying != CSPlayerLoading.IsPlaying) flushProgress()
                if (event.isPlaying == CSPlayerLoading.IsPlaying) {
                    picture = true
                    if (loadingText != null || playingSince == 0L) playingSince = System.currentTimeMillis()
                    com.lagradost.desktop.net.HostHealth.worked(selectedLink?.first)
                    syncSeekable(player.isSeekable)
                    // how long this kind of source took to its first picture (a start, not a resume after buffering)
                    if (loadingText != null) com.lagradost.desktop.net.HostHealth.started(selectedLink?.first, player.firstFrameMs)
                    val prevRemembered = com.lagradost.desktop.net.LastSource.remembered()
                    com.lagradost.desktop.net.LastSource.remember(selectedLink?.first)
                    if (com.lagradost.desktop.net.LastSource.remembered() != prevRemembered) sourcesVersion++
                    if (playingTorrent) TorrentEngine.markPlayed()
                    (currentMeta as? ResultEpisode)?.let { com.lagradost.desktop.stats.ResumeExtras.setSource(it.parentId, selectedLink?.first?.name?.lineSequence()?.firstOrNull()?.trim()) }
                    restoreSpeed()
                    loadingText = null
                    sourceIndex = -1
                    waitingForMore = false
                    fallbackLink = null
                    vm.forceClearCache = false
                    if (durationMs > 0L && chapters.isEmpty() && chapterStamps.isEmpty() && !live) probeChapters(durationMs)
                }
                publishDiscordPresence(immediate = true)
            }
            is PositionEvent -> positionChanged(event.toMs, event.durationMs)
            // while a torrent is being opened the player is not playing it: an error is the file before's
            is ErrorEvent -> if (torrentBusy) android.util.Log.i("PlayerSession", "an error of the file before, while a torrent opens: ${event.error.message}") else onPlayerError(event.error)
            is VideoEndedEvent -> {
                android.util.Log.i("PlayerSession", "video ended at $positionMs of $durationMs (started at $loadStartMs, loading text: ${loadingText ?: "none"})")
                // the end of a file that has been replaced already (a source that is just starting) is not news
                if (loadingText != null) return
                if (endedTooEarly()) {
                    onPrematureEnd()
                } else {
                    flushProgress()
                    if (prefs.getBoolean(ctx.getString(R.string.autoplay_next_key), true)) nextEpisode()
                }
            }
            is EpisodeSeekEvent -> if (event.offset < 0) prevEpisode() else nextEpisode()
            is ResizedEvent -> if (event.width > 0 && event.height > 0) resolution = "${event.width}×${event.height}"
            is TracksChangedEvent -> {
                listsVersion++
                applyPreferredAudio()
            }
            is EmbeddedSubtitlesFetchedEvent -> vm.addSubtitles(event.tracks.toSet())
            is SubtitlesUpdatedEvent -> listsVersion++
            is SubtitleLoadEvent -> onSubtitleLoad(event)
            is TimestampInvokedEvent -> activeStamp = event.timestamp
            is TimestampSkippedEvent -> activeStamp = null
            is DownloadEvent -> {}
            else -> {}
        }
    }

    /**
     * The player reports the position every 250 ms; every save is a disk write and a change that sync extensions (Ultima) upload.
     * The position is stored about every 5 s and at once after a jump; what is newer is stored by [flushProgress] when playback
     * stops, pauses or changes source.
     */
    private fun saveProgress(position: Long, duration: Long) {
        val localGen = vm.generator as? com.lagradost.desktop.ui.DropOpen.LocalFileGenerator
        if (localGen != null) {
            val file = localGen.sourceFile ?: return
            val saveLocal = { com.lagradost.desktop.platform.LocalVideos.saveProgress(file, position, duration) }
            val now = System.currentTimeMillis()
            val jumped = progressLastPosition >= 0 && kotlin.math.abs(position - progressLastPosition) > 2_000L
            progressLastPosition = position
            if (jumped || now - progressSavedAt >= 5_000L) {
                progressSavedAt = now
                pendingProgress = null
                saveLocal()
            } else {
                pendingProgress = saveLocal
            }
            return
        }
        // a trailer or a plain link has no title page to come back to: it does not go into History
        if (vm.generator is com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator && vm.state.generatorState?.id == null) return
        val id = vm.state.generatorState?.id
        val meta = currentMeta
        val next = nextMeta
        val save = { DataStoreHelper.setViewPosAndResume(id, position, duration, meta, next) }
        val now = System.currentTimeMillis()
        // consecutive ticks are 250 ms apart (a little more at a higher speed); a bigger step is a seek
        val jumped = progressLastPosition >= 0 && kotlin.math.abs(position - progressLastPosition) > 2_000L
        progressLastPosition = position
        if (jumped || now - progressSavedAt >= 5_000L) {
            progressSavedAt = now
            pendingProgress = null
            save()
        } else {
            pendingProgress = save
        }
    }

    // ------------------------------------------------------------------ previews of the seek bar

    /** The stills of the scenes (null while there are none: nothing is shown above the seek bar then) */
    var seekThumbs by mutableStateOf<com.lagradost.desktop.player.SeekThumbs?>(null); private set
    private var thumbsFor: String? = null

    private fun maybeStartThumbs(position: Long, duration: Long, meta: ResultEpisode?) {
        if (!shouldAllowSeekThumbsStart(
                seekPreviewsOn = com.lagradost.desktop.ui.fluent.Appearance.seekPreviewsOn,
                lowEndActive = com.lagradost.desktop.ui.fluent.Appearance.light,
                governorLevel = com.lagradost.desktop.player.PlaybackGovernor.level,
                released = released,
                graphicsRestricted = com.lagradost.desktop.platform.Graphics.policy.restricted,
            )
        ) return
        val source = player.thumbSource ?: return
        if (source.url == thumbsFor) return
        // wait until playback itself has run smoothly for 10 s and built a 20 s buffer ahead (on resume, position is already > 8 s
        // so checking position alone started a second concurrent mpv 0.2 s after the first frame and starved slow servers)
        if (playingSince == 0L || System.currentTimeMillis() - playingSince < 10_000L) return
        if (bufferedMs - position < 20_000L) return
        if (player.liveStream || !seekable || !player.isSeekable || com.lagradost.desktop.net.SourceSeekability.isNonSeekable(selectedLink?.first)) return
        if (duration < 90_000L || meta?.tvType?.isLiveStream() == true || source.url.startsWith("magnet:", true)) return
        thumbsFor = source.url
        seekThumbs?.close()
        seekThumbs = com.lagradost.desktop.player.SeekThumbs(
            source,
            duration,
            shouldPause = {
                com.lagradost.desktop.DesktopLifecycle.windowMinimized ||
                    shouldPauseSeekThumbs(
                        isPlaying = status == CSPlayerLoading.IsPlaying,
                        bufferHeadroomMs = bufferedMs - positionMs,
                        governorLevel = com.lagradost.desktop.player.PlaybackGovernor.level,
                    )
            },
        ).also { it.start() }
    }

    private fun stopThumbs() {
        seekThumbs?.close()
        seekThumbs = null
        thumbsFor = null
    }

    private fun flushProgress() {
        val save = pendingProgress
        pendingProgress = null
        progressSavedAt = System.currentTimeMillis()
        save?.invoke()
        com.lagradost.desktop.core.ioTask { com.lagradost.desktop.stats.WatchLog.flush() }
    }

    // ------------------------------------------------------------------ diary and tracker status

    private var logLastPos = -1L
    private var logKey: String? = null
    private var logResponseRef: com.lagradost.cloudstream3.LoadResponse? = null
    private var logEpisodeId = -1
    private var rewatchNoted = false
    private var statusStartedSent = false
    private var statusFinishedSent = false
    private var statusKey: String? = null
    private var logMetaCache: com.lagradost.desktop.stats.WatchLog.Meta? = null
    private var logMetaVersion = -1

    private fun logMeta(response: com.lagradost.cloudstream3.LoadResponse, key: String): com.lagradost.desktop.stats.WatchLog.Meta {
        val ver = listsVersion
        logMetaCache?.let { if (it.key == key && logMetaVersion == ver) return it }
        val sub = runCatching { currentSubtitle()?.languageCode }.getOrNull()?.takeIf { it.isNotBlank() }
        val audio = runCatching { currentAudio()?.language }.getOrNull()?.takeIf { it.isNotBlank() }
        logMetaCache?.let {
            if (it.key == key && it.subLang == sub && it.audioLang == audio) {
                logMetaVersion = ver
                return it
            }
        }
        val m = com.lagradost.desktop.stats.WatchLog.Meta(
            key, response.name, response.type.name, response.apiName, response.posterUrl,
            genres = response.tags.orEmpty().take(8),
            people = response.actors.orEmpty().mapNotNull { it.actor.name.takeIf { n -> n.isNotBlank() } }.take(4),
            subLang = sub, audioLang = audio,
        )
        logMetaCache = m
        logMetaVersion = ver
        return m
    }

    /** The diary of the Stats page: the content time that played since the last tick, and the end / rewatch of an episode */
    private fun logWatch(position: Long, duration: Long, meta: ResultEpisode?) {
        val response = vm.state.generatorState?.response ?: return
        if (response.type == TvType.NSFW) return
        val key = if (response === logResponseRef && logKey != null) logKey!! else response.apiName + "|" + response.url
        val episodeId = meta?.id ?: vm.state.generatorState?.id ?: 0
        if (key != logKey || episodeId != logEpisodeId) {
            if (key != statusKey) { statusKey = key; statusStartedSent = false }
            statusFinishedSent = false
            logKey = key; logResponseRef = response; logEpisodeId = episodeId; logLastPos = -1L; rewatchNoted = false
            val m = logMeta(response, key)
            com.lagradost.desktop.stats.WatchLog.started(m)
            // the stills Continue watching shows for this episode and for the one that follows it
            (currentMeta as? ResultEpisode)?.let { com.lagradost.desktop.stats.ResumeExtras.setThumb(it.id, it.poster) }
            (nextMeta as? ResultEpisode)?.let { com.lagradost.desktop.stats.ResumeExtras.setThumb(it.id, it.poster) }
            // the studios of the title (TMDB), looked up once
            if (com.lagradost.desktop.ui.fluent.Appearance.tmdbEnabled && !com.lagradost.desktop.stats.WatchLog.hasStudios(key)) {
                val isMovie = response.type.isMovieType()
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        com.lagradost.desktop.tmdb.Tmdb.info(response.name, response.year, isMovie, emptyList())?.let { info ->
                            com.lagradost.desktop.stats.WatchLog.setStudios(key, info.studios.map { it.second }, info.genres)
                        }
                    }
                }
            }
        }
        val delta = position - logLastPos
        if (logLastPos >= 0 && delta in 1..2500L) com.lagradost.desktop.stats.WatchLog.add(logMeta(response, key), delta)
        logLastPos = position
        rewatchNoted = com.lagradost.desktop.stats.WatchLog.progress(key, episodeId, position.toFloat() / duration, rewatchNoted)
    }

    /** The content time that really played of the current episode (ticks at playing speed; a seek is not playing) and where it began */
    private var playedEpisodeId = Int.MIN_VALUE
    private var playedMs = 0L
    private var playedLastPos = -1L
    private var playedFromPos = 0L

    private fun notePlayed(position: Long, episodeId: Int) {
        if (episodeId != playedEpisodeId) {
            playedEpisodeId = episodeId; playedMs = 0L; playedLastPos = -1L; playedFromPos = position
        }
        val delta = position - playedLastPos
        if (playedLastPos >= 0 && delta in 1..2500L) playedMs += delta
        playedLastPos = position
    }

    /**
     * Whether this episode was watched, before the trackers are told: they were told on the position alone, so a jump to 90 % to look at the
     * end, or a broken stream of 30 s that ran to its end, counted as watched (and could complete the show). Five minutes (or a quarter of a short
     * episode) must have played; a resume from 40 % or more needs a minute, the rest was watched before. A video far shorter than the episode's
     * runtime (under 45 %) is not the episode.
     */
    private fun watchedEnough(duration: Long, meta: ResultEpisode): Boolean {
        val runtimeMs = meta.runTime?.takeIf { it in 1..600 }?.let { it * 60_000L }
        if (runtimeMs != null && duration < runtimeMs * 45 / 100) return false
        if (playedMs >= minOf(5 * 60_000L, duration / 4)) return true
        return playedFromPos >= duration * 2 / 5 && playedMs >= 60_000L
    }

    /** The episode's place in its season on the page, and how many episodes that season has (SyncRetry.episodeFor) */
    private fun seasonPlace(meta: ResultEpisode): Pair<Int?, Int?> {
        if (meta.season == null) return null to null
        val inSeason = runCatching { vm.generator?.videos?.count { (it as? ResultEpisode)?.season == meta.season } }.getOrNull()?.takeIf { it > 0 }
        return meta.episode to inSeason
    }

    private fun positionChanged(position: Long, duration: Long) {
        val meta = currentMeta as? ResultEpisode
        if (meta?.tvType?.isLiveStream() == true || meta?.tvType == TvType.NSFW) return
        if (duration <= 0L) return
        meta?.let { notePlayed(position, it.id) }
        // the next episode of a season pack: its first parts are fetched ahead in the last three minutes
        if (playingTorrent && !torrentBusy && duration - position in 1..180_000) TorrentEngine.prefetchNextEpisode()
        if (!requestedStamps) {
            requestedStamps = true
            if (prefs.getBoolean(ctx.getString(R.string.enable_skip_op_from_database), true)) vm.loadStamps(duration)
        }
        val percentage = position * 100L / duration
        saveProgress(position, duration)
        logWatch(position, duration, meta)
        maybeStartThumbs(position, duration, meta)
        if (resize == Resize.Crop) applyCrop()
        // the tracker's list status: Watching when the title starts, Completed when its last episode is done
        val watched = meta != null && percentage >= UPDATE_SYNC_PROGRESS_PERCENTAGE && watchedEnough(duration, meta)
        val movie = meta?.tvType?.isMovieType() == true
        // counted over the page's episodes: only computed on the rare tick when a tracker is to be told (zero per-tick allocation)
        var cachedPlace: Pair<Int?, Int?>? = null
        fun place(): Pair<Int?, Int?> = cachedPlace ?: (meta?.let { seasonPlace(it) } ?: (null to null)).also { cachedPlace = it }
        val needsStatusSync = meta != null && ((!statusStartedSent && position > 20_000L) || (!statusFinishedSent && watched))
        if (needsStatusSync && prefs.getBoolean(ctx.getString(R.string.auto_status_sync_key), true)) {
            val everyTitle = prefs.getBoolean(ctx.getString(R.string.auto_status_sync_all_key), false)
            if (!statusStartedSent && position > 20_000L) {
                statusStartedSent = true
                sync.autoStarted(everyTitle, movie)
            }
            if (!statusFinishedSent && watched) {
                statusFinishedSent = true
                val p = place()
                sync.autoFinished(meta.totalEpisodeIndex ?: meta.episode, everyTitle, movie, p.first, p.second)
            }
        }
        // the number the tracker gets is the one remembered: remembering the episode of the season (12) and sending the count over all seasons
        // (13 for S2 E1) skipped every episode of season 2 up to E12 when the next-episode button went on from S1 E12
        val syncEpisode = meta?.let { it.totalEpisodeIndex ?: it.episode }
        if (meta != null && syncEpisode != null && watched && (maxEpisodeSet ?: -1) < syncEpisode) {
            if (prefs.getBoolean(ctx.getString(R.string.episode_sync_enabled_key), true)) {
                maxEpisodeSet = syncEpisode
                val p = place()
                sync.modifyMaxEpisode(syncEpisode, includeUnlisted = prefs.getBoolean(ctx.getString(R.string.auto_status_sync_key), true) && prefs.getBoolean(ctx.getString(R.string.auto_status_sync_all_key), false),
                    seasonEpisode = p.first, seasonLength = p.second)
            }
        }
        if (percentage >= PRELOAD_NEXT_EPISODE_PERCENTAGE) vm.preLoadNextLinks()
    }

    // ------------------------------------------------------------------ titles

    private fun updateTitle() {
        val meta = currentMeta
        var header: String? = null
        var sub: String? = null
        var episode: Int? = null
        var season: Int? = null
        var type: TvType? = null
        when (meta) {
            is ResultEpisode -> { header = meta.headerName; sub = meta.name; episode = meta.episode; season = meta.season; type = meta.tvType }
            is ExtractorUri -> { header = meta.headerName; sub = meta.name; episode = meta.episode; season = meta.season; type = meta.tvType }
        }
        title = header ?: vm.state.generatorState?.response?.name ?: ""
        episodeLabel = if (type.isEpisodeBased() && episode != null) {
            val ep = if (season == null) "Episode $episode" else "S$season · E$episode"
            if (sub.isNullOrBlank() || sub == header) ep else "$ep · $sub"
        } else sub?.takeIf { it.isNotBlank() && it != header }
        if (playerActive) publishDiscordPresence(immediate = true)
    }

    // ------------------------------------------------------------------ subtitles

    // ---- the look ahead at online subtitles: StreamPlay-like extensions list dozens per language, many dead or empty, the working ones far down
    private val subtitleChecks = java.util.concurrent.ConcurrentHashMap<String, com.lagradost.desktop.player.MpvPlayer.SubtitleCheck>()
    private val subtitleSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val subtitleGate = kotlinx.coroutines.sync.Semaphore(4)

    private fun dead(sub: SubtitleData): Boolean = sub.getId() in failedSubtitles || subtitleChecks[sub.getId()]?.usable == false

    /**
     * 0 the video's own, 1 looked at and its last line ends where a film's talk ends (80 to 106 % of the length: other frame rates stay inside),
     * 2 not looked at yet, 3 doubtful (50 to 80 %, 106 to 125 %: another cut), 4 dead, 5 ends far from the film (made for something else: another film,
     * a trailer; kept at the very end of the list, never chosen by itself)
     */
    private fun checkRank(sub: SubtitleData): Int {
        if (sub.origin != SubtitleOrigin.URL) return 0
        // a file that came in the torrent with the video is made for this very release (Sintel's English ends at 72 % of the film, before long credits)
        if (TorrentEngine.isOwnAddress(sub.url)) return if (subtitleChecks[sub.getId()]?.usable == false) 4 else 0
        val c = subtitleChecks[sub.getId()] ?: return 2
        if (!c.usable) return 4
        val d = durationMs
        if (d <= 0 || c.lastCueMs <= 0) return 1
        val r = c.lastCueMs.toDouble() / d
        return when { r in 0.80..1.06 -> 1; r in 0.50..1.25 -> 3; else -> 5 }
    }

    /**
     * What looking at each online file found, for the subtitle list (by [SubtitleData.getId]): whether it fits this video, seems made for another cut
     * or another video, or does not work. The owner tried "English 3", then "English 4" to find one that fit (2026-11-20): the list only said "Online".
     * Files that were not looked at yet have no note.
     */
    fun subtitleFitNotes(): Map<String, String> {
        val typical = typicalTiming()
        val out = HashMap<String, String>()
        for (sub in vm.state.subtitles.toList()) {
            if (sub.origin != SubtitleOrigin.URL) continue
            val note = when (checkRank(sub)) {
                1 -> if (typical != null && timingPenalty(sub, typical) >= 20.0) "Timing differs from the others" else "Fits this video"
                3 -> "Maybe another cut"
                4 -> "Does not load"
                5 -> "Made for another video"
                else -> null
            }
            if (note != null) out[sub.getId()] = note
        }
        return out
    }

    /** Of two files that both fit, the one whose end is nearest to where a film's talk usually ends (97 % of the length) */
    private fun endFit(sub: SubtitleData): Int {
        val c = subtitleChecks[sub.getId()] ?: return 0
        val d = durationMs
        if (d <= 0 || c.lastCueMs <= 0) return 0
        return 1000 - (kotlin.math.abs(c.lastCueMs.toDouble() / d - 0.97) * 1000).toInt()
    }

    private var subtitlesFirstSeenAt = 0L

    /** Online subtitles of the wanted language that are being looked at or wait for it: the automatic choice waits until this is 0 (or a time limit) */
    private val wantedUnchecked = java.util.concurrent.atomic.AtomicInteger(0)
    private var subtitleCheckJob: Job? = null
    private val subtitleEpoch = java.util.concurrent.atomic.AtomicInteger(0)
    private var choosingTimer: kotlinx.coroutines.Job? = null
    private var durationTimer: kotlinx.coroutines.Job? = null

    /** Looks at the online subtitles that arrived, a few at a time, those of the wanted language first; the list and the automatic choice use what is found */
    private var otherSubtitlesWanted = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** The Subtitles menu is open: the files of the other languages are looked at as well now (the working ones first in the list, the dead ones left out) */
    fun subtitleMenuOpened() {
        otherSubtitlesWanted.complete(Unit)
    }

    private fun checkNewSubtitles() {
        val lang = preferredSubLang?.takeIf { it.isNotEmpty() }
        val pending = vm.state.subtitles.toList().filter { it.origin == SubtitleOrigin.URL && !subtitleChecks.containsKey(it.getId()) }
            .sortedBy { if (lang != null && it.matchesLanguageCode(lang)) 0 else 1 }
        if (pending.isEmpty() || released) return
        if (subtitlesFirstSeenAt == 0L) subtitlesFirstSeenAt = System.currentTimeMillis()
        val job = subtitleCheckJob?.takeIf { it.isActive } ?: SupervisorJob(scope.coroutineContext[Job]).also { subtitleCheckJob = it }
        val epoch = subtitleEpoch.get()
        val otherWanted = otherSubtitlesWanted
        for (sub in pending) {
            val id = sub.getId()
            if (!subtitleSeen.add(id)) continue
            val wantedLanguage = lang != null && sub.matchesLanguageCode(lang)
            if (wantedLanguage) wantedUnchecked.incrementAndGet()
            scope.launch(job + Dispatchers.IO) {
                try {
                    // the files of other languages (hundreds from some extensions) only use the line when the wanted language is done
                    // and only once the viewer has opened the Subtitles menu: looking at all of them for every video was hundreds of downloads behind
                    // the playing video for a list nobody opened (owner's log: 429 files in two minutes, the sites answering "Too Many Requests")
                    if (!wantedLanguage) {
                        otherWanted.await()
                        while (wantedUnchecked.get() > 0 && isActive && !released) kotlinx.coroutines.delay(300)
                    }
                    if (!isActive || released) return@launch
                    subtitleGate.withPermit {
                        if (!isActive || released) return@withPermit
                        val check = runCatching { player.checkSubtitle(sub) }.getOrNull() ?: return@withPermit
                        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                            if (isActive && epoch == subtitleEpoch.get() && !released) {
                                subtitleChecks[id] = check
                                subtitleCheckDirty = true
                            }
                        }
                    }
                } finally {
                    // a cancelled check (episode changed or sources reloaded) must not push wantedUnchecked below 0 or call afterSubtitleCheck() into the new episode
                    if (isActive) {
                        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                            if (isActive && epoch == subtitleEpoch.get() && !released) {
                                val remaining = if (wantedLanguage) wantedUnchecked.updateAndGet { (it - 1).coerceAtLeast(0) } else wantedUnchecked.get()
                                scheduleSubtitleCheckFlush(epoch, immediate = remaining == 0)
                            }
                        }
                    }
                }
            }
        }
    }

    private var subtitleCheckDirty = false
    private var subtitleFlushJob: Job? = null

    /** Coalesces rapid subtitle check completions (~150 ms) to avoid O(N²) EDT re-scoring and UI recompositions. */
    private fun scheduleSubtitleCheckFlush(epoch: Int, immediate: Boolean) {
        if (immediate) {
            subtitleFlushJob?.cancel()
            subtitleFlushJob = null
            if (subtitleCheckDirty) {
                subtitleCheckDirty = false
                listsVersion++
            }
            afterSubtitleCheck()
            return
        }
        if (subtitleFlushJob?.isActive == true) return
        subtitleFlushJob = scope.launch(Dispatchers.Main.immediate) {
            kotlinx.coroutines.delay(150)
            subtitleFlushJob = null
            if (epoch == subtitleEpoch.get() && !released) {
                if (subtitleCheckDirty) {
                    subtitleCheckDirty = false
                    listsVersion++
                }
                afterSubtitleCheck()
            }
        }
    }

    private fun afterSubtitleCheck() {
        if (released || subtitleChosenByUser) return
        val sel = selectedSubtitle
        if (sel == null) {
            autoSelectSubtitles()
            // nothing chosen and nothing left to wait for: the "choosing" note goes
            val timeUp = subtitlesFirstSeenAt > 0 && System.currentTimeMillis() - subtitlesFirstSeenAt >= 15_000
            if (selectedSubtitle == null && (wantedUnchecked.get() == 0 || timeUp) && subtitleStatus?.text == CHOOSING_NOTE) subtitleStatus = null
        } else if (sel.origin == SubtitleOrigin.URL && wantedUnchecked.get() == 0) repickSubtitleForSource()
    }

    // ---- which of the files that fit: the one whose timing most of them share (an offset or another cut is the odd one out)

    private class Typical(val profile: DoubleArray, val first: Long, val last: Long)

    private fun median(values: List<Double>): Double = values.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }

    /** The timing the files of the wanted language agree on: the middle of their shapes, first and last cue; null when fewer than three files were looked at */
    private fun typicalTiming(): Typical? {
        val lang = preferredSubLang?.takeIf { it.isNotEmpty() } ?: return null
        val checks = vm.state.subtitles.toList().filter { it.origin == SubtitleOrigin.URL && it.matchesLanguageCode(lang) && checkRank(it) == 1 }
            .mapNotNull { subtitleChecks[it.getId()] }.filter { it.usable && it.profile.isNotEmpty() && it.firstCueMs >= 0 }
        if (checks.size < 3) return null
        val shapes = checks.map { c -> val total = c.profile.sum().toDouble().coerceAtLeast(1.0); DoubleArray(c.profile.size) { c.profile[it] / total } }
        val mid = DoubleArray(shapes[0].size) { i -> median(shapes.map { it[i] }) }
        return Typical(mid, median(checks.map { it.firstCueMs.toDouble() }).toLong(), median(checks.map { it.lastCueMs.toDouble() }).toLong())
    }

    /** How far a file's timing is from the typical one: 0 is the same; about 1 point per 2 s at the start, per 10 s at the end, 100 per whole-film difference of shape */
    private fun timingPenalty(sub: SubtitleData, typical: Typical?): Double {
        val c = subtitleChecks[sub.getId()] ?: return 0.0
        if (typical == null || !c.usable || c.profile.isEmpty() || c.firstCueMs < 0) return 0.0
        val total = c.profile.sum().toDouble().coerceAtLeast(1.0)
        var tv = 0.0
        for (i in c.profile.indices) tv += Math.abs(c.profile[i] / total - typical.profile[i])
        tv /= 2
        return tv * 100 + minOf(Math.abs(c.firstCueMs - typical.first), 60_000L) / 2000.0 + minOf(Math.abs(c.lastCueMs - typical.last), 300_000L) / 10_000.0
    }

    /** The score of an automatic choice: the source's own affinity counts ten per point, the odd timing takes points off */
    private fun autoScore(sub: SubtitleData, typical: Typical?): Double = sourceAffinity(sub) * 10.0 - timingPenalty(sub, typical)

    private fun autoSubtitle(subtitles: Set<SubtitleData>, settings: Boolean, downloads: Boolean): SubtitleData? {
        val lang = preferredSubLang?.takeIf { it.isNotBlank() } ?: return null
        val usable = sortSubs(subtitles).filter { !dead(it) }
        if (downloads) {
            usable.firstOrNull { it.origin == SubtitleOrigin.DOWNLOADED_FILE && it.matchesLanguageCode(lang) }?.let { return it }
        }
        if (!settings) return null
        // the video's own subtitles first: they are made for this very file, so always in time; online files are often for another
        // release (another cut or frame rate) and run early or late
        usable.firstOrNull { isFullEmbedded(it) && it.matchesLanguageCode(lang) }?.let { return it }
        val wanted = usable.filter { it.matchesLanguageCode(lang) }
        val online = wanted.filter { it.origin == SubtitleOrigin.URL }
        // online files: not one at random. Without the film's length (the subtitles arrive while the sources are still being collected) nothing
        // can be told about a file, so none is chosen before the video is open (30 s after it started at the latest)
        if (online.isNotEmpty() && durationMs <= 0L && !(playerActive && sourceStartedAt > 0 && System.currentTimeMillis() - sourceStartedAt > 30_000)) {
            if (subtitleStatus == null && playerActive) subtitleStatus = SubtitleStatus(SubtitleLoadState.Loading, CHOOSING_NOTE)
            if (playerActive && durationTimer?.isActive != true) durationTimer = scope.launch { kotlinx.coroutines.delay(31_000); afterSubtitleCheck() }
            return null
        }
        // The look ahead tells which fit the film and which timing most of them share; until the files of the
        // language are looked at (or 15 s are over; 8 s when three fit already) none is chosen
        if (online.isNotEmpty() && (wantedUnchecked.get() > 0 || online.any { checkRank(it) == 2 })) {
            if (subtitlesFirstSeenAt == 0L) subtitlesFirstSeenAt = System.currentTimeMillis()
            val waited = System.currentTimeMillis() - subtitlesFirstSeenAt
            val enough = waited >= 8_000 && online.count { checkRank(it) == 1 } >= 3
            if (waited < 15_000 && !enough) {
                if (subtitleStatus == null) subtitleStatus = SubtitleStatus(SubtitleLoadState.Loading, CHOOSING_NOTE)
                // the time limits are looked at even when no check finishes by then
                if (choosingTimer?.isActive != true) choosingTimer = scope.launch {
                    kotlinx.coroutines.delay(8_200)
                    afterSubtitleCheck()
                    kotlinx.coroutines.delay(7_000)
                    afterSubtitleCheck()
                }
                return null
            }
        }
        // a file that is dead, for another film or for another cut is not chosen while a file that fits exists
        val fitting = wanted.filter { checkRank(it) <= 2 }
        return bestForSource(fitting.ifEmpty { wanted.filter { checkRank(it) != 5 } })
    }

    /**
     * Of several subtitles of the language, the one that belongs to the playing source: StreamPlay-like extensions deliver hundreds from many
     * sites (OpenSubtitles, each host's own, each dubbed version's own) and the first by name was usually for another release (out of sync,
     * "random"). Same site as the video link (or its referer) first, then the same "(… Audio)" version tag as the source name, then list order.
     */
    private fun bestForSource(candidates: List<SubtitleData>): SubtitleData? {
        val typical = typicalTiming()
        return candidates.maxWithOrNull(compareBy<SubtitleData>({ autoScore(it, typical) }, { endFit(it) }))
    }

    private fun baseDomain(url: String?): String? = runCatching { java.net.URI(url!!.trim()).host?.lowercase()?.split('.')?.takeLast(2)?.joinToString(".") }.getOrNull()

    private val parenTagRegex = Regex("\\(([^)]+)\\)")

    private fun sourceAffinity(sub: SubtitleData): Int {
        val link = selectedLink?.first ?: return 0
        var score = 0
        val subDomain = baseDomain(sub.url)
        if (subDomain != null && (subDomain == baseDomain(link.url) || subDomain == baseDomain(link.referer))) score += 2
        val tags = parenTagRegex.findAll(sub.name).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
        if (tags.any { link.name.contains(it, ignoreCase = true) }) score += 1
        // made for the same release (group, BluRay / WEB / HDTV, the IMAX cut) as the file that plays: far more often in sync
        score += com.lagradost.desktop.player.SubtitleRelease.match(sub.name + " " + sub.nameSuffix, link.name + " " + link.url.substringBefore('?').substringAfterLast('/'))
        // machine translations ("... (translated from Aragonese)", Subtitle Cat) are the last resort
        if (sub.name.contains("translated", ignoreCase = true) || sub.nameSuffix.contains("translated", ignoreCase = true)) score -= 4
        // a file looked at and found good beats one that was not looked at, a dead one or one for another cut loses
        score += when (checkRank(sub)) { 1 -> 3; 2 -> 0; 3 -> -3; 4 -> -6; 5 -> -9; else -> 0 }
        return score
    }

    /** Another source plays: an automatic online subtitle is replaced by one that belongs to it (its own site or version), if there is one */
    private fun repickSubtitleForSource() {
        if (subtitleChosenByUser) return
        val sel = selectedSubtitle ?: return
        if (sel.origin != SubtitleOrigin.URL) return
        val lang = preferredSubLang?.takeIf { it.isNotEmpty() } ?: return
        val best = bestForSource(sortSubs(vm.state.subtitles).filter { !dead(it) && it.origin == SubtitleOrigin.URL && it.matchesLanguageCode(lang) }) ?: return
        // a change only for a clear gain (the dead one, or ten points: one step of the source's affinity), so that the choice does not wander as files arrive
        val typical = typicalTiming()
        if (best != sel && (dead(sel) || autoScore(best, typical) > autoScore(sel, typical) + 10.0)) {
            android.util.Log.i("PlayerSession", "subtitle for source ${sourceName}: ${best.name.trim()} instead of ${sel.name.trim()} (${autoScore(best, typical).toInt()} against ${autoScore(sel, typical).toInt()})")
            applySubtitle(best, false)
        }
    }

    /** A subtitle track of the playing file that is not a "forced" / signs-only track (those show a line now and then) */
    private fun isFullEmbedded(sub: SubtitleData): Boolean =
        sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && listOf("forced", "sign", "song").none { sub.nameSuffix.contains(it, true) || sub.originalName.contains(it, true) }

    /** The subtitle whose "loading / on" pill was shown: the same one coming back (more sources arriving, a reload) does not pop it up again */
    private var announcedSubtitle: String? = null

    private fun onSubtitleLoad(event: SubtitleLoadEvent) {
        val sub = event.subtitle
        android.util.Log.i("PlayerSession", "subtitle ${event.state}: ${sub.name.trim()}${if (sub != selectedSubtitle) " (not the wanted one any more)" else ""}")
        // a late report about a subtitle that is not the wanted one any more
        if (sub != selectedSubtitle) return
        val name = sub.name.trim().lineSequence().first().ifBlank { "Subtitle" }
        val again = sub.getId() == announcedSubtitle
        when (event.state) {
            SubtitleLoadState.Loading -> if (!again) subtitleStatus = SubtitleStatus(SubtitleLoadState.Loading, "Loading subtitles · $name")
            SubtitleLoadState.Loaded -> {
                if (!again) subtitleStatus = SubtitleStatus(SubtitleLoadState.Loaded, "Subtitles on · $name")
                else if (subtitleStatus?.state == SubtitleLoadState.Loading) subtitleStatus = null
                announcedSubtitle = sub.getId()
            }
            SubtitleLoadState.Failed -> {
                failedSubtitles += sub.getId()
                // an automatic choice that is dead is replaced by the next one of the language; what the viewer picked is left alone and reported
                val next = if (!subtitleChosenByUser && failedSubtitles.size <= MAX_SUBTITLE_TRIES) autoSubtitle(vm.state.subtitles, settings = true, downloads = true) else null
                if (next != null && next != sub) {
                    android.util.Log.i("PlayerSession", "subtitle ${sub.name.trim()} failed, trying ${next.name.trim()}")
                    subtitleStatus = SubtitleStatus(SubtitleLoadState.Loading, "Trying another subtitle…")
                    applySubtitle(next, false)
                } else subtitleStatus = SubtitleStatus(SubtitleLoadState.Failed, "Couldn't load subtitles · $name")
            }
        }
        listsVersion++
    }

    private fun applySubtitle(sub: SubtitleData?, userInitiated: Boolean): Boolean {
        val changed = sub != selectedSubtitle
        if (!userInitiated && sub != null && changed) android.util.Log.i("PlayerSession", "subtitle automatic: ${sub.name.trim()} ${sub.nameSuffix} [rank ${checkRank(sub)}, source ${sourceAffinity(sub)}]")
        if (changed) SubtitleSync.cancel()
        // A manual choice follows this session, leaving the Settings preference intact.
        if (userInitiated) preferredSubLang = sub?.getIETF_tag().orEmpty()
        selectedSubtitle = sub
        return player.setPreferredSubtitles(sub)
    }

    private fun autoSelectSubtitles() {
        if (subtitleChosenByUser) return
        runCatching {
            val lang = preferredSubLang?.takeIf { it.isNotBlank() } ?: return
            // the automatic pick stays while it loads or works: more subtitles arriving must not restart it; except that the video's own track of
            // the language, listed once the file is open, replaces an online file (it is always in time with the picture)
            selectedSubtitle?.let { sel ->
                val ok = !dead(sel) && sel.matchesLanguageCode(lang)
                val better = if (ok && sel.origin == SubtitleOrigin.URL) vm.state.subtitles.firstOrNull { isFullEmbedded(it) && !dead(it) && it.matchesLanguageCode(lang) } else null
                if (better != null) {
                    android.util.Log.i("PlayerSession", "subtitle: the video's own ${better.name.trim()} instead of ${sel.name.trim()}")
                    applySubtitle(better, false)
                    return
                }
                // the source's own subtitle can arrive after the source started playing
                if (ok) { repickSubtitleForSource(); return }
            }
            val current = player.getCurrentPreferredSubtitle()
            val pick = if (current != null && !dead(current) && current.matchesLanguageCode(lang)) current
            else autoSubtitle(vm.state.subtitles, settings = true, downloads = false)
            if (pick != null && applySubtitle(pick, false)) {
                player.saveData()
                restartStallClock()
                player.reloadPlayer(ctx)
                player.handleEvent(CSPlayerEvent.Play)
            }
        }
    }

    /** Dev: every online subtitle of the wanted language with what the look ahead found (for /subtable) */
    fun debugSubtitleTable(): String {
        val lang = preferredSubLang ?: "?"
        val typical = typicalTiming()
        val sb = StringBuilder("typical first=${typical?.first?.div(1000)}s last=${typical?.last?.div(1000)}s unchecked=${wantedUnchecked.get()}\nlang=$lang duration=${durationMs / 1000}s source=${sourceName} chosen=${selectedSubtitle?.name?.trim()} byUser=$subtitleChosenByUser\n")
        for (sub in vm.state.subtitles.toList().filter { it.origin == SubtitleOrigin.URL }) {
            val c = subtitleChecks[sub.getId()]
            val host = runCatching { java.net.URI(sub.url.trim()).host }.getOrNull()
            sb.append(if (sub == selectedSubtitle) "* " else "  ").append(sub.name.trim().padEnd(26)).append(' ').append((host ?: "?").take(28).padEnd(28))
                .append(" rank=").append(checkRank(sub)).append(" src=").append(sourceAffinity(sub))
            if (c != null) sb.append(" usable=").append(c.usable).append(" cues=").append(c.cues).append(" first=").append(c.firstCueMs / 1000).append("s last=").append(c.lastCueMs / 1000).append("s")
                .append(" penalty=").append(timingPenalty(sub, typical).toInt()).append(" score=").append(autoScore(sub, typical).toInt())
            sb.append('\n')
        }
        return sb.toString()
    }

    /** All subtitle choices, sorted by name */
    fun subtitles(): List<SubtitleData> = sortSubs(vm.state.subtitles).let { list ->
        // within a name the files that work come first, and of those the ones with the timing most files share (the sort by name keeps the order of the names)
        val typical = typicalTiming()
        list.sortedWith(compareBy<SubtitleData>({ it.originalName }, { checkRank(it) }, { (timingPenalty(it, typical) / 5).toInt() }, { it.nameSuffix }))
    }.distinctBy(::sameFileKey)

    /**
     * What makes two entries the same file. The exact address alone let the same file through twice when two extractors signed it differently or
     * wrapped it in a proxy: the address is compared without that (SubtitleAddress). A file that was fetched and measured is also the same as one of
     * the same language with the same cues (count, first and last time) from another host.
     */
    private fun sameFileKey(sub: SubtitleData): String {
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) return "embedded|" + sub.getId()
        val lang = sub.languageCode?.lowercase()?.substringBefore('-').orEmpty()
        subtitleChecks[sub.getId()]?.takeIf { it.usable && it.cues > 0 && it.firstCueMs >= 0 }?.let { return "cues|$lang|${it.cues}|${it.firstCueMs}|${it.lastCueMs}" }
        return "address|$lang|" + com.lagradost.desktop.player.SubtitleAddress.canonical(sub.url)
    }
    /** What mpv really shows (the list and the picture agree) */
    fun currentSubtitle(): SubtitleData? = player.getCurrentPreferredSubtitle()

    fun selectSubtitle(sub: SubtitleData?) {
        subtitleChosenByUser = true
        android.util.Log.i("PlayerSession", "subtitle chosen: ${sub?.let { "${it.originalName} ${it.nameSuffix} [${it.origin}]" } ?: "none"}")
        if (applySubtitle(sub, true)) {
            player.saveData()
            restartStallClock()
            player.reloadPlayer(ctx)
            player.handleEvent(CSPlayerEvent.Play)
        }
        listsVersion++
    }

    fun cycleSubtitle() {
        val list = subtitles()
        if (list.isEmpty()) return
        val current = currentSubtitle()
        val next = if (current == null) list.first() else list.getOrNull(list.indexOf(current) + 1)
        selectSubtitle(next)
        showHud(Icons.Subtitles, next?.name?.trim() ?: "Subtitles off")
    }

    // ------------------------------------------------------------------ several subtitles

    /** The subtitle shown beside the main one (second language), or null */
    fun secondarySubtitle(): SubtitleData? {
        listsVersion
        return player.secondarySubtitle
    }

    /** Whether the second subtitle keeps its own places and looks (signs & songs) or is plain text at the top */
    fun secondaryKeepsPlaces(): Boolean {
        listsVersion
        return player.secondaryKeepsPlaces()
    }

    fun setSecondaryInPlace(value: Boolean) {
        player.setSecondaryInPlace(value)
        listsVersion++
    }

    fun selectSecondarySubtitle(sub: SubtitleData?) {
        player.setSecondarySubtitle(sub)
        listsVersion++
        showHud(Icons.Subtitles, if (sub == null) "Second subtitle off" else "Second subtitle · " + sub.name.trim().lineSequence().first())
    }

    /**
     * Several search results at once: the first is downloaded and shown like a single pick, the second becomes the second subtitle (the two
     * languages at the same time) and any more are only added to the list of subtitles.
     */
    fun downloadOnlineSubtitles(entities: List<SubtitleEntity>) {
        if (entities.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            entities.forEachIndexed { i, e ->
                val added = fetchOnlineSubtitle(e) ?: return@forEachIndexed
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    when (i) {
                        0 -> addAndSelectSubtitles(*added.toTypedArray())
                        else -> {
                            subtitleChosenByUser = true
                            vm.addSubtitles(added.toSet())
                            player.setActiveSubtitles(vm.state.subtitles)
                            listsVersion++
                            if (i == 1) selectSecondarySubtitle(added.first())
                        }
                    }
                }
            }
        }
    }

    /** Downloads the files of a search result without choosing them (null when the provider gave nothing) */
    private suspend fun fetchOnlineSubtitle(entity: SubtitleEntity): List<SubtitleData>? {
        val provider = GeneratorPlayer.subsProviders.firstOrNull { it.idPrefix == entity.idPrefix } ?: return null
        val label = entity.name.trim().lineSequence().first().ifBlank { "Subtitle" }
        postSubtitleStatus(SubtitleLoadState.Loading, "Downloading subtitles · $label")
        return when (val r = Resource.fromResult(provider.resource(entity))) {
            is Resource.Success -> r.value.getSubtitles().map { res ->
                SubtitleData(res.name ?: entity.name, "", res.url, res.origin, res.url.toSubtitleMimeType(), entity.headers, entity.lang)
            }.takeIf { it.isNotEmpty() }
            else -> { postSubtitleStatus(SubtitleLoadState.Failed, "Couldn't download subtitles · $label"); null }
        }
    }

    /** Adds subtitle tracks, reloads the player at the same position and selects the first one */
    fun addAndSelectSubtitles(vararg subtitleData: SubtitleData) {
        if (subtitleData.isEmpty()) return
        val selected = subtitleData.first()
        subtitleChosenByUser = true
        vm.addSubtitles(subtitleData.toSet())
        // added to the running file and switched to, no reload
        player.setActiveSubtitles(vm.state.subtitles)
        applySubtitle(selected, false)
        listsVersion++
        showHud(Icons.Subtitles, selected.name.trim())
    }

    /** Native file dialog for a local .srt/.vtt/.ass file */
    fun pickSubtitleFile() {
        val dialog = java.awt.FileDialog(com.lagradost.desktop.ui.DesktopUiHost.window, "Choose a subtitle file", java.awt.FileDialog.LOAD)
        dialog.setFilenameFilter { _, n -> n.lowercase().let { it.endsWith(".srt") || it.endsWith(".vtt") || it.endsWith(".ass") || it.endsWith(".ssa") || it.endsWith(".sub") || it.endsWith(".ttml") } }
        dialog.isVisible = true
        val file = dialog.file?.let { java.io.File(dialog.directory, it) } ?: return
        addSubtitleFile(file)
    }

    /** Adds a local subtitle file to the playing video and selects it */
    fun addSubtitleFile(file: java.io.File) {
        addAndSelectSubtitles(SubtitleData(file.name, "", file.toURI().toString(), SubtitleOrigin.DOWNLOADED_FILE, file.name.toSubtitleMimeType(), emptyMap(), null))
    }

    /** Title and ids the online subtitle search starts from */
    fun subtitleSearchOf(query: String, lang: String?): SubtitleSearch {
        val response = vm.state.generatorState?.response
        val meta = currentMeta as? ResultEpisode
        return SubtitleSearch(
            query = query,
            imdbId = response?.getImdbId(), tmdbId = response?.getTMDbId()?.toIntOrNull(), malId = response?.getMalId()?.toIntOrNull(),
            aniListId = response?.getAniListId()?.toIntOrNull(),
            epNumber = meta?.takeIf { !it.tvType.isMovieType() }?.episode, seasonNumber = meta?.takeIf { !it.tvType.isMovieType() }?.season,
            lang = lang?.ifBlank { null }, year = vm.currentSubtitleYear.value,
        )
    }

    /**
     * Many extensions give no IMDb or TMDB id. SubSource searches by IMDb id only (0 results for every such title) and OpenSubtitles / SubDL fell
     * back to a loose name search; the title page's TMDB match (the same lookup as for skip times and the art) fills them in. Only for the
     * playing title: a search for another name keeps no ids.
     */
    private suspend fun fillIdsFromTmdb(search: SubtitleSearch, query: String) {
        if (search.imdbId != null && search.tmdbId != null) return
        val response = vm.state.generatorState?.response ?: return
        if (response.type.isLiveStream()) return
        val q = query.trim()
        if (!q.equals(defaultSubtitleQuery.trim(), true) && !q.equals(response.name.trim(), true)) return
        val hints = response.syncData.values + listOfNotNull(response.getTMDbId()?.let { "tmdb:$it" }, response.getImdbId())
        val info = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(6_000) { com.lagradost.desktop.tmdb.Tmdb.info(response.name, response.year, response.type.isMovieType(), hints) }
        }.getOrNull() ?: return
        // an anime that matched a live-action entry of the same name is not it
        val anime = response.type == TvType.Anime || response.type == TvType.OVA || response.type == TvType.AnimeMovie
        if (anime && info.genres.none { it.equals("Animation", true) }) return
        if (search.imdbId == null) search.imdbId = info.imdbId?.takeIf { it.startsWith("tt") }
        if (search.tmdbId == null && info.id > 0) search.tmdbId = info.id
        android.util.Log.i("PlayerSession", "subtitle search ids from TMDB: imdb=${search.imdbId} tmdb=${search.tmdbId}")
    }

    val defaultSubtitleQuery: String get() = (currentMeta as? ResultEpisode)?.headerName ?: title

    /** The title the video belongs to (its logo, story and artwork), for the pause screen; null for a plain link */
    val titleResponse: com.lagradost.cloudstream3.LoadResponse? get() = vm.state.generatorState?.response

    /** The story of the episode that plays, for the pause screen (null when the extension gave none) */
    val episodeDescription: String? get() = (currentMeta as? ResultEpisode)?.description?.trim()?.takeIf { it.isNotBlank() }

    /** A picture of the episode (or the title) for the loading screen */
    val episodePoster: String? get() = (currentMeta as? ResultEpisode)?.poster?.takeIf { it.isNotBlank() }

    /**
     * Searches every subtitle provider, results interleaved so each provider is represented. [onPartial] gets the list so far each time a provider
     * has answered, so a slow one (a timeout takes 15 s) does not keep the results of the others from showing.
     */
    suspend fun searchSubtitles(query: String, lang: String?, onPartial: ((List<SubtitleEntity>) -> Unit)? = null): List<SubtitleEntity> {
        val search = subtitleSearchOf(query, lang).also { fillIdsFromTmdb(it, query) }
        val providers = GeneratorPlayer.subsProviders.toList()
        val answers = java.util.concurrent.ConcurrentHashMap<String, List<SubtitleEntity>>()
        fun merged(): List<SubtitleEntity> {
            val lists = providers.map { answers[it.idPrefix] ?: emptyList() }
            val max = lists.maxOfOrNull { it.size } ?: return emptyList()
            val items = ArrayList<SubtitleEntity>()
            for (index in 0 until max) for (list in lists) list.getOrNull(index)?.let { items.add(it) }
            return items
        }
        // every provider is asked at the same time: a slow or dead one must not hold the others back
        kotlinx.coroutines.coroutineScope {
            providers.map { provider ->
                async(Dispatchers.IO) {
                    val found = when (val r = Resource.fromResult(provider.search(search))) {
                        is Resource.Success -> r.value.also { android.util.Log.i("PlayerSession", "subtitle search ${provider.idPrefix}: ${it.size} result(s)") }
                        is Resource.Failure -> { android.util.Log.w("PlayerSession", "subtitle search ${provider.idPrefix}: ${r.errorString}"); emptyList() }
                        else -> emptyList()
                    }
                    answers[provider.idPrefix] = found
                    if (found.isNotEmpty()) onPartial?.invoke(merged())
                }
            }.awaitAll()
        }
        return merged()
    }

    private suspend fun postSubtitleStatus(state: SubtitleLoadState, text: String) {
        val status = SubtitleStatus(state, text)
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) { subtitleStatus = status }
    }

    /**
     * Starts [applyOnlineSubtitle] on the session's own scope. The search dialog closes the moment a result is clicked and the scope of its
     * composition ends with it: a download started there was cancelled ("rememberCoroutineScope left the composition"), so no subtitle ever came.
     */
    fun downloadOnlineSubtitle(entity: SubtitleEntity) {
        scope.launch(Dispatchers.IO) { applyOnlineSubtitle(entity) }
    }

    /** Downloads one chosen search result and selects it; the pill says what is going on (the download of a result can take seconds) */
    suspend fun applyOnlineSubtitle(entity: SubtitleEntity): String {
        val label = entity.name.trim().lineSequence().first().ifBlank { "Subtitle" }
        val provider = GeneratorPlayer.subsProviders.firstOrNull { it.idPrefix == entity.idPrefix }
        if (provider == null) {
            android.util.Log.w("PlayerSession", "subtitle provider ${entity.idPrefix} is not available")
            postSubtitleStatus(SubtitleLoadState.Failed, "Couldn't load subtitles · ${entity.source.ifBlank { entity.idPrefix }} is not available")
            return "no provider ${entity.idPrefix}"
        }
        postSubtitleStatus(SubtitleLoadState.Loading, "Downloading subtitles · $label")
        return when (val r = Resource.fromResult(provider.resource(entity))) {
            is Resource.Success -> {
                // a zip (SubDL, SubSource) holds a season, other languages, an .nfo: the first file was selected, often another episode's or no subtitle
                val files = r.value.getSubtitles()
                val meta = currentMeta as? ResultEpisode
                val episode = entity.epNumber?.takeIf { it > 0 } ?: meta?.takeIf { !it.tvType.isMovieType() }?.episode
                val season = entity.seasonNumber?.takeIf { it > 0 } ?: meta?.takeIf { !it.tvType.isMovieType() }?.season
                val order = com.lagradost.desktop.player.SubtitleFiles.downloadOrder(files.map { it.name }, entity.lang, season, episode)
                val subs = order.map { files[it] }.map { res ->
                    SubtitleData(res.name ?: entity.name, "", res.url, res.origin, res.url.toSubtitleMimeType(), entity.headers, entity.lang)
                }
                android.util.Log.i("PlayerSession", "online subtitle ${entity.idPrefix} '${entity.name}': ${subs.size} file(s) ${subs.map { it.url.take(200) }}")
                if (subs.isEmpty()) {
                    android.util.Log.w("PlayerSession", "${provider.name} gave no subtitle file for ${entity.name}")
                    postSubtitleStatus(SubtitleLoadState.Failed, "Couldn't download subtitles · $label")
                    "no files"
                } else {
                    kotlinx.coroutines.withContext(Dispatchers.Main) { addAndSelectSubtitles(*subs.toTypedArray()) }
                    "ok ${subs.size}"
                }
            }
            is Resource.Failure -> {
                android.util.Log.w("PlayerSession", "online subtitle failed: ${r.errorString}")
                postSubtitleStatus(SubtitleLoadState.Failed, "Couldn't download subtitles · $label")
                "failed ${r.errorString}"
            }
            else -> "loading"
        }
    }

    private var subtitleStyleJob: kotlinx.coroutines.Job? = null

    private fun updateSubtitleStyle(transform: (com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle) -> com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle) {
        val style = transform(com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.subtitleStyleState.value)
        com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.subtitleStyleState.value = style
        subtitleStyleJob?.cancel()
        subtitleStyleJob = scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(100)
            with(com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion) {
                com.lagradost.desktop.runtime.AndroidRuntime.context.saveStyle(style)
                applyStyleEvent.invoke(style)
            }
        }
    }

    /**
     * The subtitle size is the saved style's (the same setting as Settings > Subtitles), so it stays for every video:
     * a size of only this video (mpv sub-scale) was lost when the next one opened. Saved and sent to mpv a moment
     * after the last change, a slider drag is many changes.
     */
    fun changeSubtitleSize(size: Float) {
        val clamped = Math.round(size).coerceIn(5, 60).toFloat()
        updateSubtitleStyle { it.copy(fixedTextSize = clamped) }
    }

    /**
     * Live SSA alignment (1..9, or null for Automatic) persisted through the saved subtitle style and applied to mpv
     * through the same 100 ms debounced pipeline as size.
     */
    fun changeSubtitleAlignment(alignment: Int?) {
        val normalized = alignment?.takeIf { it in 1..9 }
        updateSubtitleStyle { it.copy(alignment = normalized) }
    }

    /**
     * Live vertical margin / elevation (0..400) persisted through the saved subtitle style and applied to mpv
     * through the same 100 ms debounced pipeline as size.
     */
    fun changeSubtitleElevation(elevation: Int) {
        val clamped = elevation.coerceIn(0, 400)
        updateSubtitleStyle { it.copy(elevation = clamped) }
    }

    /** Toggles SDH/hearing-impaired bracket stripping (`sub-filter-sdh`) live on mpv and saves it. */
    fun setSubtitleRemoveCaptions(remove: Boolean) {
        updateSubtitleStyle { it.copy(removeCaptions = remove) }
    }

    /** Searches the subtitle providers for the title and loads the first result */
    fun addFirstOnlineSubtitle() {
        scope.launch(Dispatchers.IO) {
            postSubtitleStatus(SubtitleLoadState.Loading, "Searching subtitles online…")
            val first = searchSubtitles(defaultSubtitleQuery, getAutoSelectLanguageTagIETF()).firstOrNull()
            if (first == null) {
                android.util.Log.i("PlayerSession", "no online subtitles found")
                postSubtitleStatus(SubtitleLoadState.Failed, "No online subtitles found")
            } else applyOnlineSubtitle(first)
        }
    }

    /** The subtitle that shows now, put into another language ([to]: a Google Translate code) and shown in its place as a track of its own */
    fun translateSubtitle(to: String, toName: String) {
        val sub = currentSubtitle()
        scope.launch(Dispatchers.IO) {
            if (sub == null) { postSubtitleStatus(SubtitleLoadState.Failed, "Choose a subtitle first, then translate it"); return@launch }
            if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) { postSubtitleStatus(SubtitleLoadState.Failed, "Subtitles inside the video can't be translated. Choose an online one or a file"); return@launch }
            postSubtitleStatus(SubtitleLoadState.Loading, "Translating subtitles into $toName…")
            val url = sub.url.trim()
            val raw = runCatching {
                if (url.startsWith("file:")) java.io.File(java.net.URI(url)).readBytes()
                // a refused download (403, 404 page) is no subtitle: it was handed to the translator, which said "no lines that can be read"
                else com.lagradost.cloudstream3.app.get(url, headers = sub.headers, timeout = 20).okhttpResponse.use { r -> if (r.isSuccessful) r.body.bytes() else null }
            }.getOrNull()
            val result = if (raw == null) null else com.lagradost.desktop.player.SubtitleTranslate.translate(raw, url, to, sub.languageCode?.takeIf { it.isNotBlank() } ?: sub.originalName)
            val file = result?.file
            if (file == null) {
                postSubtitleStatus(SubtitleLoadState.Failed, result?.error ?: "Couldn't download this subtitle to translate it")
                return@launch
            }
            val name = sub.originalName.trim().lineSequence().first().ifBlank { "Subtitles" } + " → " + toName
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                addAndSelectSubtitles(SubtitleData(name, "", file.toURI().toString(), SubtitleOrigin.DOWNLOADED_FILE, file.name.toSubtitleMimeType(), emptyMap(), to))
            }
        }
    }

    fun setAudioDelay(ms: Long) {
        audioDelayMs = ms
        // queued, not waited for: synchronous property writes block the UI thread while mpv is busy opening or buffering
        player.setMpvPropertyAsync("audio-delay", "%.3f".format(java.util.Locale.ROOT, ms / 1000.0))
    }

    fun setSubtitleDelay(ms: Long) {
        subtitleDelayMs = ms
        player.setSubtitleOffset(ms)
    }

    // ------------------------------------------------------------------ tracks

    fun audioTracks(): List<AudioTrack> = runCatching { player.getVideoTracks().allAudioTracks }.getOrDefault(emptyList())
    fun currentAudio(): AudioTrack? = runCatching { player.getVideoTracks().currentAudioTrack }.getOrNull()

    fun selectAudio(track: AudioTrack) {
        CS3IPlayer.preferredAudioTrackLanguage = track.language
        prefs.edit().putString(AUDIO_LANG_KEY, track.language).apply()
        player.setPreferredAudioTrack(track.language, track.id, track.formatIndex)
        listsVersion++
    }

    private fun langKey(code: String?): String? {
        val c = code?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return com.lagradost.cloudstream3.utils.SubtitleHelper.fromCodeToLangTagIETF(c)?.substringBefore('-')?.lowercase() ?: c.substringBefore('-').lowercase()
    }

    /** Once per file: the audio language chosen before (any video) is selected when this file has it */
    private fun applyPreferredAudio() {
        if (audioApplied) return
        // a channel keeps its own default audio ("Pogo Hindi" must not start in the Telugu of the last film)
        if ((currentMeta as? ResultEpisode)?.tvType?.isLiveStream() == true) return
        val tracks = runCatching { player.getVideoTracks() }.getOrNull() ?: return
        if (tracks.allAudioTracks.isEmpty()) return
        audioApplied = true
        val wanted = langKey(CS3IPlayer.preferredAudioTrackLanguage) ?: return
        val match = tracks.allAudioTracks.firstOrNull { langKey(it.language) == wanted } ?: return
        if (match.id != tracks.currentAudioTrack?.id) player.setPreferredAudioTrack(match.language, match.id, match.formatIndex)
    }

    fun cycleAudio() {
        val list = audioTracks()
        if (list.size < 2) return
        val next = list[(list.indexOfFirst { it.id == currentAudio()?.id } + 1) % list.size]
        selectAudio(next)
        Toasts.show(next.label ?: next.language ?: "Audio track", false)
    }

    fun videoTracks() = runCatching { player.getVideoTracks().allVideoTracks }.getOrDefault(emptyList())
    fun currentVideo() = runCatching { player.getVideoTracks().currentVideoTrack }.getOrNull()

    fun selectVideo(track: com.lagradost.cloudstream3.ui.player.VideoTrack?) {
        if (track == null) player.setMaxVideoSize() else player.setMaxVideoSize(track.width ?: Int.MAX_VALUE, track.height ?: Int.MAX_VALUE, track.id)
        listsVersion++
    }

    // ------------------------------------------------------------------ sources

    private var otherSearch: Job? = null
    private var otherSearchGen = 0L
    private val otherProviders = java.util.concurrent.ConcurrentHashMap<String, String>()
    var searchingOthers by mutableStateOf(false)
        private set
    var searchedOthers by mutableStateOf(false)
        private set
    var otherSearchDone by mutableStateOf(0)
        private set
    var otherSearchTotal by mutableStateOf(0)
        private set

    private var pingGen = 0L
    private var pingGroup: Job? = null
    private val pingInFlightKeys = HashSet<String>()
    private var activePingJobs = 0
    var sourcePings by mutableStateOf<Map<String, com.lagradost.desktop.net.StreamPing.Result>>(emptyMap())
        private set
    var pingingSources by mutableStateOf(false)
        private set

    fun cancelOtherSources() {
        otherSearchGen++
        otherSearch?.cancel()
        otherSearch = null
        searchingOthers = false
    }

    fun searchOtherSources(query: String) {
        val page = titleResponse ?: return
        val episode = currentMeta as? ResultEpisode ?: return
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        val gen = ++otherSearchGen
        otherSearch?.cancel()
        val instance = vm.state.instance
        searchingOthers = true
        searchedOthers = false
        otherSearchDone = 0
        otherSearchTotal = 0
        otherSearch = scope.launch {
            val seenUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply {
                vm.state.links.forEach { it.first?.url?.let(::add) }
            }
            val pending = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, ExtractorLink>>()
            var flushJob: Job? = null

            fun flushBatch() {
                if (released || instance != vm.state.instance || gen != otherSearchGen) return
                val batch = ArrayList<Pair<String, ExtractorLink>>()
                while (true) {
                    val item = pending.poll() ?: break
                    batch.add(item)
                }
                if (batch.isEmpty()) return
                for ((provider, link) in batch) {
                    otherProviders[link.url] = provider
                }
                vm.modifyState {
                    if (this.instance != instance) {
                        this
                    } else {
                        var state = this
                        for ((_, link) in batch) {
                            state = state.add(link to null)
                        }
                        state
                    }
                }
            }

            try {
                OtherSources.find(
                    query = trimmed,
                    current = page,
                    episode = episode,
                    onProgress = { done, total ->
                        launch(Dispatchers.Main.immediate) {
                            if (!released && instance == vm.state.instance && gen == otherSearchGen) {
                                otherSearchDone = maxOf(otherSearchDone, done)
                                otherSearchTotal = total
                            }
                        }
                    },
                ) { provider, link ->
                    if (!seenUrls.add(link.url)) return@find
                    pending.add(provider to link)
                    if (pending.size >= 8) {
                        launch(Dispatchers.Main.immediate) { flushBatch() }
                    } else {
                        launch(Dispatchers.Main.immediate) {
                            if (flushJob?.isActive != true) {
                                flushJob = launch {
                                    delay(150L)
                                    flushBatch()
                                }
                            }
                        }
                    }
                }
                flushJob?.cancel()
                flushBatch()
                if (!released && instance == vm.state.instance && gen == otherSearchGen) {
                    searchedOthers = true
                }
            } finally {
                flushJob?.cancel()
                if (!released && instance == vm.state.instance && gen == otherSearchGen) {
                    searchingOthers = false
                }
            }
        }
    }

    fun refreshSourcePings(forceRefresh: Boolean = false) {
        if (released) return
        val links = vm.state.links
        val urlByHost = LinkedHashMap<String, String>()
        for (pair in links) {
            val url = pair.first?.url?.takeIf(String::isNotBlank) ?: continue
            val key = com.lagradost.desktop.net.StreamPing.hostKey(url) ?: continue
            urlByHost.putIfAbsent(key, url)
        }
        if (urlByHost.isEmpty()) return

        val toProbe: Map<String, String>
        if (forceRefresh) {
            pingGen++
            pingGroup?.cancel()
            pingGroup = SupervisorJob(scope.coroutineContext[Job])
            pingInFlightKeys.clear()
            activePingJobs = 0
            toProbe = urlByHost
        } else {
            val cached = com.lagradost.desktop.net.StreamPing.snapshot(urlByHost.values)
            if (cached.isNotEmpty()) {
                val merged = sourcePings + cached
                if (merged != sourcePings) sourcePings = merged
            }
            toProbe = urlByHost.filterKeys { it !in cached && it !in pingInFlightKeys }
            if (toProbe.isEmpty()) return
            if (pingGroup?.isActive != true) {
                pingGroup = SupervisorJob(scope.coroutineContext[Job])
            }
        }

        val instance = vm.state.instance
        val gen = pingGen
        val group = pingGroup ?: return
        val batchKeys = toProbe.keys
        val batchUrls = toProbe.values.toList()
        pingInFlightKeys.addAll(batchKeys)
        activePingJobs++
        pingingSources = true
        val pingScope = CoroutineScope(scope.coroutineContext + group)
        pingScope.launch {
            try {
                val finalResults = com.lagradost.desktop.net.StreamPing.probeAll(
                    urls = batchUrls,
                    forceRefresh = forceRefresh,
                ) { updated ->
                    launch(Dispatchers.Main.immediate) {
                        if (!released && instance == vm.state.instance && gen == pingGen) {
                            val merged = sourcePings + updated
                            if (merged != sourcePings) sourcePings = merged
                        }
                    }
                }
                if (!released && instance == vm.state.instance && gen == pingGen && finalResults.isNotEmpty()) {
                    val merged = sourcePings + finalResults
                    if (merged != sourcePings) sourcePings = merged
                }
            } finally {
                if (!released && instance == vm.state.instance && gen == pingGen) {
                    pingInFlightKeys.removeAll(batchKeys)
                    activePingJobs = (activePingJobs - 1).coerceAtLeast(0)
                    pingingSources = activePingJobs > 0
                }
            }
        }
    }

    internal fun preferredStreamLanguage(): String? =
        CS3IPlayer.preferredAudioTrackLanguage ?: prefs.getString(AUDIO_LANG_KEY, null)

    internal fun effectiveDurationMs(): Long =
        durationMs.takeIf { it > 0L } ?: (titleResponse?.duration?.takeIf { it > 0 }?.toLong()?.times(60_000L) ?: 0L)

    internal fun switchToBestQuality(tier: ResolutionTier): Boolean {
        val defaultExt = titleResponse?.apiName
        val dur = effectiveDurationMs()
        val parsed = sources().map { SourceMetadata.parse(it, defaultExt, dur) }
        val words = com.lagradost.desktop.net.LastSource.preferredWords
            .split(',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val pick = SourceSelector.pickBestForQuality(
            tier = tier,
            sources = parsed,
            pings = sourcePings,
            preferredLang = preferredStreamLanguage(),
            preferredWords = words,
            preferSmooth = com.lagradost.desktop.ui.fluent.Appearance.smoothSources,
        ) ?: return false
        val pingMs = (pick.hostKey?.let(sourcePings::get) as? com.lagradost.desktop.net.StreamPing.Result.Ok)?.ms
        if (pick.item.link == selectedLink && failure == null) {
            showHud(Icons.Video, "Already on best ${tier.label} source")
            return true
        }
        selectSource(pick.item.link)
        val suffix = pingMs?.let { " · $it ms" }.orEmpty()
        showHud(Icons.Video, "Switching to ${tier.label}$suffix")
        return true
    }

    @androidx.compose.runtime.Immutable
    class SourceItem(
        val link: VideoLink, val name: String, val quality: String, val usable: Boolean, val current: Boolean,
        val sizeGb: Double? = null, val seeders: Int? = null, val qualityValue: Int = 0, val lastUsed: Boolean = false,
        val nonSeekable: Boolean = false, val otherProvider: String? = null, val errored: Boolean = false,
    )

    private fun syncSeekable(ok: Boolean) {
        val currentLink = selectedLink?.first
        val effective = ok || player.liveStream
        seekable = effective
        if (!player.liveStream && currentLink != null) {
            val wasNonSeekable = com.lagradost.desktop.net.SourceSeekability.isNonSeekable(currentLink)
            com.lagradost.desktop.net.SourceSeekability.record(currentLink, ok)
            if (wasNonSeekable != !ok) sourcesVersion++
        }
    }

    /** Reads [sourcesVersion], so a composable that lists sources updates when more arrive */
    private fun sortedLinksNow(): List<DisplayLink> {
        sourcesVersion
        return vm.state.sortLinks(qualityProfile)
    }

    fun sources(): List<SourceItem> {
        val errored = vm.state.erroredLinks
        return sortedLinksNow().map {
            val l = it.link
            val q0 = l.first?.quality?.let { q -> Qualities.getStringByInt(q) }.orEmpty()
            val q = if (TorrentEngine.isTorrent(l.first)) (if (q0.isEmpty()) "Torrent" else "$q0 · Torrent") else q0
            val isCurrent = l == selectedLink
            val isNonSeekable = com.lagradost.desktop.net.SourceSeekability.isNonSeekable(l.first) || (isCurrent && !live && !seekable)
            SourceItem(
                l, l.first?.name ?: l.second?.name ?: "Source", q, it.shouldUseLink, isCurrent,
                sizeGb = com.lagradost.desktop.net.SourceWeight.sizeGb(l.first), seeders = TorrentEngine.seeders(l.first),
                qualityValue = l.first?.quality ?: 0, lastUsed = com.lagradost.desktop.net.LastSource.isPreferred(l.first),
                nonSeekable = isNonSeekable, otherProvider = l.first?.url?.let(otherProviders::get),
                errored = l in errored,
            )
        }
    }

    // the source that was playing before the user picked another one: when the new one does not work, the sources after it are tried
    // first and only when none of those plays does it go back to this one
    private var fallbackLink: VideoLink? = null

    fun selectSource(link: VideoLink) {
        if (link == selectedLink && failure == null) return
        if (!playerActive) return startEpisode(link, byHand = true)
        // a pick made while an earlier pick is still being tried keeps the source that really played
        if (loadingText == null && failure == null) fallbackLink = selectedLink
        loadLink(link, true, byHand = true)
    }

    /** A source that was picked failed: true when it was handled (the next source after it, else the one that was playing) */
    private fun backToFallback(why: String): Boolean {
        val back = fallbackLink ?: return false
        selectedLink?.let(::markLinkErrored)
        val next = nextLink()
        if (next != null) {
            android.util.Log.i("PlayerSession", "$why trying the next source after it")
            loadLink(next.link, true, "$why Trying the next one…")
            return true
        }
        fallbackLink = null
        Toasts.show("$why No other source worked, going back to the one that was playing.", false)
        loadLink(back, true)
        return true
    }

    fun skipLoading() {
        vm.modifyState { copy(loading = Resource.Success(Unit)) }
    }

    /** The same sources again with a fresh player core (the engine of the player changed under a playing video) */
    fun restartPlayback() {
        releaseForReload()
        vm.loadLinks()
    }

    fun reloadSources() {
        vm.forceClearCache = true
        releaseForReload()
        vm.loadLinks()
    }

    // ------------------------------------------------------------------ episodes

    class EpisodeItem(val episode: ResultEpisode, val index: Int, val current: Boolean, val fraction: Float)

    fun episodes(): List<EpisodeItem> {
        episodeVersion
        val all = vm.state.generatorState?.allMeta?.filterIsInstance<ResultEpisode>().orEmpty()
        val currentId = vm.state.generatorState?.id
        return all.mapIndexed { i, ep ->
            val pos = getViewPos(ep.id)
            val frac = if (pos != null && pos.duration > 0) (pos.position.toFloat() / pos.duration).coerceIn(0f, 1f) else 0f
            EpisodeItem(ep, i, ep.id == currentId, frac)
        }
    }

    fun playEpisode(item: EpisodeItem) {
        if (item.current) return
        // an episode picked from the list carries on where it was left (its bar in the list shows that)
        releaseForReload()
        vm.loadThisEpisode(item.index)
        episodeVersion++
    }

    fun nextEpisode() {
        if (!hasNext) return
        releaseForReload()
        isNextEpisode = true
        vm.loadLinksNext()
        episodeVersion++
    }

    fun prevEpisode() {
        if (!hasPrev) return
        releaseForReload()
        vm.loadLinksPrev()
        episodeVersion++
    }

    // ------------------------------------------------------------------ transport

    /** Hands the playing link to VLC, mpv, Energy Media Player or the browser; the picture here stops (the other player starts where it was) */
    @Volatile private var torrentHandedOut = false

    fun openExternal(target: com.lagradost.desktop.player.ExternalPlayers.Target, source: SourceItem? = null) {
        val link = if (source != null && !source.current) source.link.first
            else (if (playingTorrent) resolvedTorrent else null) ?: selectedLink?.first
        if (link == null) { Toasts.show("This source can not be handed to another player", false); return }
        val name = listOfNotNull(title, episodeLabel).joinToString(" - ")
        val at = positionMs / 1000.0
        val subs = vm.state.subtitles.toList()
        pause()
        scope.launch(Dispatchers.IO) {
            val players = com.lagradost.desktop.player.ExternalPlayers
            val outcome = when (target) {
                com.lagradost.desktop.player.ExternalPlayers.Target.Vlc -> players.openInVlc(link, name, subs, at)
                com.lagradost.desktop.player.ExternalPlayers.Target.Mpv -> {
                    val epId = vm.state.generatorState?.id
                    val meta = currentMeta
                    val next = nextMeta
                    val progressCallback: ((Long, Long) -> Unit)? = if (epId != null) {
                        { posMs, durMs -> DataStoreHelper.setViewPosAndResume(epId, posMs, durMs, meta, next) }
                    } else null
                    players.openInMpv(link, name, subs, at, onProgress = progressCallback)
                }
                com.lagradost.desktop.player.ExternalPlayers.Target.Energy -> players.openInEnergy(link, name)
                com.lagradost.desktop.player.ExternalPlayers.Target.Browser -> players.openInBrowser(link)
                com.lagradost.desktop.player.ExternalPlayers.Target.PotPlayer -> players.openInPotPlayer(link)
            }
            // the other player reads the torrent from the engine: closing this page must not drop it
            if (outcome.ok && link === resolvedTorrent) torrentHandedOut = true
            if (!outcome.ok) {
                if (target == com.lagradost.desktop.player.ExternalPlayers.Target.Vlc && players.vlcPath() == null) com.lagradost.desktop.ui.ExternalPlayerHints.vlcMissing()
                else if (target == com.lagradost.desktop.player.ExternalPlayers.Target.Mpv && players.mpvPath() == null) com.lagradost.desktop.ui.ExternalPlayerHints.mpvMissing()
                else if (target == com.lagradost.desktop.player.ExternalPlayers.Target.Energy && !players.energyInstalled()) com.lagradost.desktop.ui.ExternalPlayerHints.energyMissing()
                else if (target == com.lagradost.desktop.player.ExternalPlayers.Target.Energy && outcome.message == players.ENERGY_LOOPBACK) com.lagradost.desktop.ui.ExternalPlayerHints.energyNeedsLoopback { openExternal(target) }
                else Toasts.show(outcome.message ?: "Could not open the other player", true)
            }
        }
    }

    /** Launches [source] in the built-in player or in the chosen external player. */
    internal fun launchSource(source: SourceItem, target: SourceLaunchTarget) {
        when (target) {
            SourceLaunchTarget.BuiltIn -> selectSource(source.link)
            SourceLaunchTarget.Mpv -> openExternal(com.lagradost.desktop.player.ExternalPlayers.Target.Mpv, source)
            SourceLaunchTarget.Vlc -> openExternal(com.lagradost.desktop.player.ExternalPlayers.Target.Vlc, source)
            SourceLaunchTarget.PotPlayer -> openExternal(com.lagradost.desktop.player.ExternalPlayers.Target.PotPlayer, source)
        }
    }

    fun canDownloadSource(source: SourceItem): Boolean {
        val link = source.link.first ?: return false
        if (live || TorrentEngine.isTorrent(link)) return false
        return titleResponse != null && currentMeta is ResultEpisode
    }

    fun downloadSource(source: SourceItem) {
        val link = source.link.first ?: return
        val response = titleResponse ?: return
        val episode = currentMeta as? ResultEpisode ?: return
        if (live || TorrentEngine.isTorrent(link)) return
        val subs = vm.state.subtitles.toList()
        com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager.addToQueue(
            com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadQueueItem(
                episode = episode,
                isMovie = response.type.isMovieType(),
                resultName = response.name,
                resultType = response.type,
                resultPoster = response.posterUrl,
                apiName = response.apiName,
                resultId = episode.parentId,
                resultUrl = response.url,
                links = listOf(link),
                subs = subs,
            ).toWrapper(),
        )
        Toasts.show("Download started. The progress is under Downloads.", false)
    }

    /** Reads live video/audio technical info off the UI thread (called only while the Sources panel is open). */
    internal suspend fun readLiveMediaStats(): LiveMediaStats? {
        if (!playerActive || loadingText != null || failure != null || released) return null
        val currentUrl = selectedLink?.first?.url
        val currentSourceName = sourceName?.lineSequence()?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }
        val currentResolution = resolution
        return withContext(Dispatchers.IO) {
            if (released) return@withContext null
            val w = player.getMpvPropertyString("width")?.toIntOrNull()
            val h = player.getMpvPropertyString("height")?.toIntOrNull()
            val vCodec = SourceMetadata.formatCodec(
                player.getMpvPropertyString("video-codec") ?: player.getMpvPropertyString("video-format"),
            )
            val fps = SourceMetadata.formatFps(
                player.getMpvPropertyString("estimated-vf-fps")?.toDoubleOrNull()
                    ?: player.getMpvPropertyString("container-fps")?.toDoubleOrNull(),
            )
            val vBitrate = player.getMpvPropertyString("video-bitrate")?.toDoubleOrNull()
            val aBitrate = player.getMpvPropertyString("audio-bitrate")?.toDoubleOrNull()
            val bitrate = SourceMetadata.formatBitrate(
                when {
                    vBitrate != null && vBitrate > 0 -> vBitrate + (aBitrate?.takeIf { it > 0 } ?: 0.0)
                    aBitrate != null && aBitrate > 0 -> aBitrate
                    else -> null
                },
            )
            val aCodec = SourceMetadata.formatCodec(
                player.getMpvPropertyString("audio-codec-name") ?: player.getMpvPropertyString("audio-codec"),
            )
            val channels = SourceMetadata.formatChannels(
                player.getMpvPropertyString("audio-params/channel-count")?.toIntOrNull(),
            )
            val sampleRate = SourceMetadata.formatSampleRate(
                player.getMpvPropertyString("audio-params/samplerate")?.toIntOrNull(),
            )
            val hwdec = player.getMpvPropertyString("hwdec-current")
                ?.trim()?.takeIf { it.isNotBlank() && !it.equals("no", ignoreCase = true) }
            val pingMs = (currentUrl?.let { com.lagradost.desktop.net.StreamPing.cached(it) } as? com.lagradost.desktop.net.StreamPing.Result.Ok)?.ms
            LiveMediaStats(
                source = currentSourceName,
                pingMs = pingMs,
                videoCodec = vCodec,
                resolution = if (w != null && h != null && w > 0 && h > 0) "${w}×${h}" else currentResolution,
                fps = fps,
                bitrate = bitrate,
                audioCodec = aCodec,
                channels = channels,
                sampleRate = sampleRate,
                hwdec = hwdec,
            ).takeIf { it.hasAny }
        }
    }

    /**
     * Source priority with the sources of this video (Android's player menu does the same): which sources and qualities come first.
     * The profile picked there is used for this video, and the source list is sorted again when the dialog closes.
     */
    fun openSourcePriority() {
        val activity = com.lagradost.cloudstream3.CommonActivity.activity ?: return
        val sources = vm.state.links.mapNotNull { it.first?.let { l -> com.lagradost.cloudstream3.ui.player.source_priority.LinkSource(l) } }.distinct()
        val dialog = com.lagradost.cloudstream3.ui.player.source_priority.QualityProfileDialog(
            activity, com.lagradost.cloudstream3.R.style.DialogFullscreenPlayer, sources, qualityProfile,
        ) { profile -> qualityProfile = profile.id }
        dialog.setOnDismissListener {
            vm.state.clearSortedLinksCache()
            linksFound = vm.state.sortLinks(qualityProfile).count { it.shouldUseLink }
            sourcesVersion++
        }
        dialog.show()
    }

    /** @return true when the video plays now, false when it was paused by this call */
    fun togglePlay(): Boolean {
        // while a source starts (or the page shows a failure) there is nothing to pause: Space or the media key paused mpv before it played,
        // the loading screen waits for "playing" to go, and the stall watcher took the paused start for a dead source and went through them all
        if (loadingText != null || failure != null) return true
        viewerMovedLive = true
        return player.togglePause()
    }

    /** What the main button shows: a pause button while the video plays or is only waiting for data (buffering, seeking), a play button when it is paused */
    /** T: the writing on the picture (game windows, signs, letters) is read and shown translated over it; a second press puts it away */
    fun toggleScreenText() {
        if (com.lagradost.desktop.player.ScreenText.state !is com.lagradost.desktop.player.ScreenText.State.Idle) { com.lagradost.desktop.player.ScreenText.clear(); return }
        if (showsPause) { togglePlay(); showHud(Icons.Pause, "Paused to read the picture") }
        com.lagradost.desktop.player.ScreenText.start(positionMs)
    }

    val showsPause: Boolean get() = status == CSPlayerLoading.IsPlaying || (status == CSPlayerLoading.IsBuffering && loadingText == null && !player.pausedByUser)
    fun play() = player.handleEvent(CSPlayerEvent.Play)
    fun pause() {
        viewerMovedLive = true
        flushProgress()
        player.handleEvent(CSPlayerEvent.Pause)
    }

    /** A file whose server ignores byte ranges (HubCloud "10Gbps" links answer every request with the whole file): mpv can not jump in it */
    private fun refuseSeek(): Boolean {
        if (player.liveStream || player.isSeekable) return false
        Toasts.show("This source can't skip: its server only sends the video from the start. Pick another mirror of it (Pixeldrain, FSL, Instant) to skip.", false)
        return true
    }

    fun seekBy(ms: Long) {
        viewerMovedLive = true
        if (refuseSeek()) return
        val d = durationMs
        // a live channel moves inside its window; the player keeps the target inside what it can reach
        val lo = if (liveWindowKnown) liveStartMs else 0L
        val hi = if (liveWindowKnown) liveEdgeMs else if (d > 0) d else Long.MAX_VALUE
        val target = (positionMs + ms).coerceIn(lo, maxOf(lo, hi))
        if (liveWindowKnown) holdBehind((liveEdgeMs - target).coerceAtLeast(0L))
        player.seekTo(target)
        markSeek(target)
        positionMs = target
        publishDiscordPresence(immediate = true)
        // jumps in a row (presses, or a key held down) add up in the bubble: +10 s, +20 s, +30 s ...; the other direction or a pause starts again
        val now = System.currentTimeMillis()
        seekBubbleMs = if (now - seekBubbleAt < SEEK_BUBBLE_MS && (seekBubbleMs > 0) == (ms > 0)) seekBubbleMs + ms else ms
        seekBubbleAt = now
        val secs = kotlin.math.abs(seekBubbleMs) / 1000
        val amount = if (secs >= 60) "${secs / 60} min" + (if (secs % 60 != 0L) " ${secs % 60} s" else "") else "$secs s"
        showHud(if (ms < 0) Icons.Rewind else Icons.FastForward, (if (ms < 0) "−" else "+") + amount)
    }

    private var seekBubbleMs = 0L
    private var seekBubbleAt = 0L

    fun seekTo(ms: Long) {
        viewerMovedLive = true
        if (refuseSeek()) return
        player.seekTo(ms)
        markSeek(ms)
        positionMs = ms
        publishDiscordPresence(immediate = true)
    }

    /** Embedded MKV/MP4 chapters reported by mpv for the current video (empty if none or < 2 chapters). */
    var chapters by mutableStateOf<List<com.lagradost.desktop.player.ChapterSkip.RawChapter>>(emptyList()); private set
    /** Active A–B repeat loop points (cleared automatically on episode switch or session close). */
    var abLoop by mutableStateOf(com.lagradost.desktop.player.AbLoopState()); private set
    private var chapterStamps: List<VideoSkipStamp> = emptyList()
    private var chapterProbeJob: kotlinx.coroutines.Job? = null
    private var cachedStampsRef: Any? = null
    private var cachedChapterRef: Any? = null
    private var cachedMergedStamps: List<VideoSkipStamp> = emptyList()
    private var cachedStampRanges: List<Pair<Long, Long>> = emptyList()
    private var cachedChapterStarts: List<Long> = emptyList()

    private fun allStamps(): List<VideoSkipStamp> {
        val primary = vm.state.stamps
        val chStamps = chapterStamps
        if (primary === cachedStampsRef && chStamps === cachedChapterRef) return cachedMergedStamps
        val merged = com.lagradost.desktop.player.ChapterSkip.mergeStamps(primary, chStamps)
        cachedStampsRef = primary
        cachedChapterRef = chStamps
        cachedMergedStamps = merged
        cachedStampRanges = if (merged.isEmpty()) emptyList() else merged.map { it.timestamp.startMs to it.timestamp.endMs }
        return merged
    }

    private fun syncStampsToPlayer() {
        cachedStampsRef = null
        player.addTimeStamps(allStamps())
    }

    private fun probeChapters(durMs: Long) {
        if (released || durMs <= 0L || live) return
        chapterProbeJob?.cancel()
        chapterProbeJob = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val raw = runCatching { player.getMpvPropertyString("chapter-list") }.getOrNull()
            val parsedChapters = com.lagradost.desktop.player.ChapterSkip.parseChapterList(raw)
            val parsedStamps = com.lagradost.desktop.player.ChapterSkip.toSkipStamps(parsedChapters, durMs)
            if ((parsedChapters.size >= 2 || parsedStamps.isNotEmpty()) && !released) {
                val starts = if (parsedChapters.size >= 2) parsedChapters.drop(1).map { it.startMs }.filter { it > 0L } else emptyList()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    if (!released) {
                        if (parsedChapters.size >= 2) {
                            chapters = parsedChapters
                            cachedChapterStarts = starts
                        }
                        if (parsedStamps.isNotEmpty()) {
                            chapterStamps = parsedStamps
                            syncStampsToPlayer()
                        }
                    }
                }
            }
        }
    }

    /** Start timestamps (ms) of chapter boundaries after the first chapter, cached for draw-phase ticks. */
    fun chapterStarts(): List<Long> = cachedChapterStarts

    /** Jumps directly to chapter [index] and displays a brief chapter HUD. */
    fun jumpToChapter(index: Int): Boolean {
        val ch = chapters.getOrNull(index) ?: return false
        seekTo(ch.startMs)
        showHud(Icons.List, com.lagradost.desktop.player.ChapterSkip.displayTitle(index, ch))
        return true
    }

    /** Jumps to the next embedded chapter, returning false when none exists. */
    fun nextChapter(): Boolean {
        val next = com.lagradost.desktop.player.ChapterSkip.nextChapter(chapters, positionMs) ?: return false
        return jumpToChapter(next.first)
    }

    /** Restarts the current chapter (> 3 s in) or jumps to the previous embedded chapter. */
    fun prevChapter(): Boolean {
        val prev = com.lagradost.desktop.player.ChapterSkip.prevChapter(chapters, positionMs) ?: return false
        return jumpToChapter(prev.first)
    }

    /** Cycles A–B repeat loop: 1st press sets Point A, 2nd press sets Point B & loops, 3rd press clears. */
    fun cycleAbLoop() {
        if (released || !playerActive || live) return
        val next = abLoop.cycle(positionMs)
        abLoop = next
        val (a, b) = next.mpvValues()
        player.setAbLoop(a, b)
        when {
            next.active -> showHud(Icons.Refresh, "Loop ${fmt(next.aMs!!)} – ${fmt(next.bMs!!)}")
            next.hasA -> showHud(Icons.Refresh, "Loop A · ${fmt(next.aMs!!)}")
            else -> showHud(Icons.Refresh, "Loop off")
        }
    }

    /** Steps playback forward or backward by a single video frame (mpv pauses automatically). */
    fun stepFrame(forward: Boolean) {
        if (released || !playerActive || live) return
        player.stepFrame(forward)
        showHud(if (forward) Icons.FastForward else Icons.Rewind, if (forward) "Frame +1" else "Frame −1")
    }

    /** Captures a lossless PNG frame of the current video to `<Pictures>/CloudStream/` off the UI thread. */
    fun saveScreenshot() {
        if (released || !playerActive) return
        val currentTitle = title
        val currentEp = episodeLabel
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val savedFile = runCatching {
                val dir = java.io.File(com.lagradost.desktop.DesktopPlatform.picturesDir(), "CloudStream")
                dir.mkdirs()
                val stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                val out = java.io.File(dir, screenshotFileName(currentTitle, currentEp, stamp))
                if (player.captureFrame(out)) out else null
            }.getOrNull()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                if (released) return@withContext
                if (savedFile != null) {
                    showHud(Icons.Camera, "Screenshot saved")
                    Toasts.show("Screenshot saved: ${savedFile.name}", false)
                } else {
                    Toasts.show("Could not capture screenshot", true)
                }
            }
        }
    }

    private fun publishDiscordPresence(immediate: Boolean = false) {
        if (released || !playerActive || title.isBlank()) return
        if (!com.lagradost.desktop.ui.fluent.Appearance.discordRpc) return
        val ep = currentMeta as? ResultEpisode
        val resp = vm.state.generatorState?.response
        val isNsfw = ep?.tvType == com.lagradost.cloudstream3.TvType.NSFW || resp?.type == com.lagradost.cloudstream3.TvType.NSFW
        val poster = ep?.poster ?: resp?.posterUrl
        com.lagradost.desktop.platform.DiscordRpc.update(
            com.lagradost.desktop.platform.DiscordRpc.Presence(
                title = title,
                episodeLabel = episodeLabel,
                playing = status == CSPlayerLoading.IsPlaying && loadingText == null,
                positionMs = positionMs,
                durationMs = durationMs,
                live = live,
                posterUrl = poster,
                isNsfw = isNsfw,
            ),
            immediate = immediate,
        )
    }

    fun stampRanges(): List<Pair<Long, Long>> {
        allStamps()
        return cachedStampRanges
    }

    /** The name of the skip stamp (intro, recap, credits ...) or embedded chapter at [ms], for the seek bar bubble */
    fun stampLabelAt(ms: Long): String? = allStamps().firstOrNull { ms >= it.timestamp.startMs && ms < it.timestamp.endMs }
        ?.let { it.timestamp.label ?: it.timestamp.type.name.replace(CAMEL_CASE_SPLIT, " ") }
        ?: com.lagradost.desktop.player.ChapterSkip.chapterTitleAt(chapters, ms)

    /**
     * A live channel. The model is the phone player's (ExoPlayer): a live channel keeps a window of the past, whatever length the channel keeps (20 s,
     * 2 minutes, 10 minutes ...); new pictures are added at its end and old ones dropped at its start. The seek bar is that window, the time beside it
     * says how far into it playback is and how long it is, and "live" is playback at its end. [liveBehindMs] says how far playback is from the end.
     */
    var live by mutableStateOf(false); private set

    /** The window as last read (mpv ms): the oldest picture that can be reached to the newest. It slides on as the channel goes on. */
    var liveStartMs by mutableLongStateOf(0L); private set
    var liveEndMs by mutableLongStateOf(0L); private set
    private var liveReportedAt = 0L
    private var liveTicks = 0
    private var liveGoneTicks = 0
    /** The viewer paused or moved on this channel: only then does falling out of its window get a word (after a stall or a slow start it was news to nobody) */
    private var viewerMovedLive = false

    /** The window slides (a playlist, a manifest) or is what the player holds (its start stays): see MpvPlayer.liveWindowSliding */
    var liveSliding by mutableStateOf(false); private set

    // a seek that is on its way: the time behind the edge it will have is shown at once and held until the player's position has come there (the position is the old
    // one until the picture at the new place arrives, and a channel that is opened again at that place takes a few seconds)
    private var livePendingBehind = 0L
    private var livePendingAt = 0L
    private var livePendingLanded = 0

    private fun holdBehind(behindMs: Long) {
        liveBehindMs = behindMs
        livePendingBehind = behindMs
        livePendingAt = System.nanoTime()
        livePendingLanded = player.liveLanded
    }

    /** Playback within this of the live edge is "live": three of the channel's segments (where its player starts) and a little more, at least LIVE_EDGE_MS */
    var liveSlackMs by mutableLongStateOf(LIVE_EDGE_MS); private set

    /** How far playback is from the live edge, ms (made every quarter of a second, the position and the edge taken together) */
    var liveBehindMs by mutableLongStateOf(0L); private set

    /** The window is known and shown as the seek bar (it is not for the first second, for a stream that does not say, and when the setting is off) */
    val liveWindowKnown: Boolean get() = live && com.lagradost.desktop.ui.fluent.Appearance.liveWindow && liveEndMs - liveReserveMs() > liveStartMs

    /** Nothing is seeked to within this of the window's end (a reserve for pictures that come late, see MpvPlayer.liveTarget) */
    private fun liveReserveMs(): Long = (com.lagradost.desktop.player.MpvPlayer.LIVE_MARGIN_S * 1000).toLong()

    /** The newest picture that playback can be moved to, now (mpv ms): the window's end as last read plus the time since (the end moves a segment at a time, the channel all the time) */
    val liveEdgeMs: Long get() {
        if (liveEndMs <= 0L) return 0L
        val since = ((System.nanoTime() - liveReportedAt) / 1_000_000L).coerceAtLeast(0L)
        // a channel that stops delivering does not run away; a paused one is as far behind as the time it was paused
        val cap = if (showsPause) LIVE_EXTRAPOLATE_MS else (liveEndMs - liveStartMs).coerceAtLeast(LIVE_EXTRAPOLATE_MS)
        return liveEndMs - liveReserveMs() + since.coerceAtMost(cap)
    }

    /** How long the window is that can be moved in, ms: 10:00 on a channel that keeps ten minutes, 0:20 on one that keeps twenty seconds */
    val liveLengthMs: Long get() = (liveEndMs - liveReserveMs() - liveStartMs).coerceAtLeast(0L)

    /**
     * The end of the bar of a sliding window (mpv ms): the live edge as it was at the last step. The phone's bar is a window whose ends move a segment at a time (when the
     * playlist is read again) while playback moves all the time, so the knob runs on to the right and drops back at every step; a bar whose end moved smoothly with the
     * clock made the knob stand still. 0: not a sliding window (or not known yet).
     */
    private var barEdgeMs by mutableLongStateOf(0L)
    private var barLanded = 0

    /** How far the window moves at a step: one of the channel's segments, kept to a quarter of the window so that a short window does not jump about */
    private var liveStepMs = LIVE_STEP_MS

    /** The start of the bar of a sliding window (mpv ms) */
    private val liveBarStartMs: Long get() = barEdgeMs - liveLengthMs

    private val barStepped: Boolean get() = liveSliding && barEdgeMs > 0L

    /** How far into its window playback is, ms: its whole length at the end of the bar, less the time before it */
    val liveElapsedMs: Long get() =
        // a seek is on its way (the position is the old one until the picture at the new place has come): the place it will have, held
        if (liveSliding && livePendingAt != 0L) (liveLengthMs - liveBehindMs).coerceIn(0L, liveLengthMs)
        // a sliding window (a playlist, a manifest): the position from the start of the stepped bar
        else if (barStepped) (positionMs - liveBarStartMs).coerceIn(0L, liveLengthMs)
        else if (liveSliding) (liveLengthMs - liveBehindMs).coerceIn(0L, liveLengthMs)
        // the player's own memory (its start stays, its end steps a segment at a time): the position from its start, which moves smoothly
        else (positionMs - liveStartMs).coerceIn(0L, liveLengthMs)

    /** Playback is at the live edge: the knob sits at the end of the bar and the pill says LIVE */
    val liveAtEdge: Boolean get() = liveBehindMs < liveSlackMs

    /** Where the knob sits on the seek bar, 0 to 1: the position in the video, or for a live channel the position in its window */
    val barFraction: Float get() =
        if (liveWindowKnown) (liveElapsedMs.toFloat() / liveLengthMs.coerceAtLeast(1)).coerceIn(0f, 1f)
        // a video whose length is not known yet: an empty bar (the position over a length of 1 ms filled it as if it had been played to the end)
        else if (!live && durationMs <= 0L) 0f
        else (positionMs.toFloat() / durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)

    /** How much of the bar is buffered, 0 to 1 */
    val barBuffered: Float get() =
        if (liveWindowKnown) ((bufferedMs - (if (barStepped) liveBarStartMs else liveStartMs)).toFloat() / liveLengthMs.coerceAtLeast(1)).coerceIn(0f, 1f)
        else (bufferedMs.toFloat() / durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)

    /** How far behind the live edge the place [f] (0 to 1) of the live bar is, ms */
    private fun behindAt(f: Float): Long {
        val fraction = f.coerceIn(0f, 1f)
        return if (barStepped) (liveEdgeMs - (liveBarStartMs + (fraction * liveLengthMs).toLong())).coerceAtLeast(0L)
        else ((1f - fraction) * liveLengthMs).toLong()
    }

    /** The time that belongs to a place on the bar: a position in the video, or for a live window how far behind the live edge it is ("-3:20", "LIVE" at the end) */
    fun barLabelAt(f: Float): String =
        if (liveWindowKnown) {
            val behind = behindAt(f)
            if (behind < liveSlackMs) "LIVE" else "-" + fmt(behind)
        } else fmt((f.coerceIn(0f, 1f) * durationMs).toLong())

    /** How far behind the live edge, short: "50 s", "3:20", "1:02:10" */
    fun behindText(ms: Long): String = if (ms < 60_000L) "${ms / 1000} s" else fmt(ms).removePrefix("0")

    /** Seeks to a place on the bar (0 to 1) */
    fun seekToFraction(f: Float) {
        viewerMovedLive = true
        val fraction = f.coerceIn(0f, 1f)
        if (liveWindowKnown) {
            val behind = behindAt(fraction)
            seekTo(liveEdgeMs - behind)
            holdBehind(behind)
        } else if (durationMs > 0L) seekTo((fraction * durationMs).toLong())
        // no length known yet (a stream that has not said it, a live channel before its window is read): a click on the bar went to 0, the start
    }

    /** Back to the newest picture of a live channel */
    fun goLive() {
        android.util.Log.i("PlayerSession", "go live (behind ${liveBehindMs / 1000} s, window ${liveStartMs / 1000}..${liveEndMs / 1000}, position ${positionMs / 1000})")
        player.goLive()
        holdBehind(0L)
        showHud(Icons.Play, "Live")
    }

    /** Moves the end of the bar on by whole steps as the live edge runs on; starts again where the edge is when the channel was opened again or its clock restarted */
    private fun stepBar() {
        if (!liveSliding || liveEndMs <= 0L) { barEdgeMs = 0L; return }
        val edge = liveEdgeMs
        val landed = player.liveLanded
        val d = edge - barEdgeMs
        if (barEdgeMs <= 0L || landed != barLanded || d < 0L) { barEdgeMs = edge; barLanded = landed; return }
        if (d >= liveStepMs) barEdgeMs += d / liveStepMs * liveStepMs
    }

    /** Reads the live window and works out how far behind the edge playback is; called every quarter of a second from the session's loop */
    private suspend fun updateLive() {
        // the channel was opened again at the place that was asked for: its window is read now and the move is over
        val landed = livePendingAt != 0L && player.liveLanded != livePendingLanded
        if (landed || ++liveTicks % 4 == 1) {
            val w = withContext(Dispatchers.IO) { player.liveWindow() }
            if (w != null) {
                liveStartMs = (w.first * 1000).toLong()
                liveEndMs = (w.second * 1000).toLong()
                liveReportedAt = System.nanoTime()
                liveSliding = player.liveWindowSliding
                liveSlackMs = maxOf(LIVE_EDGE_MS, ((player.liveSegmentSeconds() ?: 0.0) * 3000 + 2000).toLong())
                liveStepMs = ((player.liveSegmentSeconds() ?: (LIVE_STEP_MS / 1000.0)) * 1000).toLong().coerceIn(1000L, maxOf(1000L, liveLengthMs / 4))
            }
        }
        stepBar()
        if (landed) livePendingAt = 0L
        if (liveEndMs <= 0L) return
        // the picture playback is at has dropped out of the window (a long pause, a long stall): back to the live picture, as the phone's player does
        // (ExoPlayer's BEHIND_LIVE_WINDOW). Some seconds past the start for two seconds, so a seek to the oldest picture, which the window then overtakes, is left alone.
        if (livePendingAt == 0L && liveWindowKnown && showsPause && positionMs < liveStartMs - LIVE_GONE_MS) {
            if (++liveGoneTicks >= 8) {
                liveGoneTicks = 0
                if (viewerMovedLive) Toasts.show("That part of the channel is no longer kept. Back to live.", false)
                goLive()
                return
            }
        } else liveGoneTicks = 0
        val behind = (liveEdgeMs - positionMs).coerceAtLeast(0L)
        if (livePendingAt != 0L) {
            val age = (System.nanoTime() - livePendingAt) / 1_000_000L
            if (age < LIVE_PENDING_MS && kotlin.math.abs(behind - livePendingBehind) > LIVE_LANDED_MS) return
            livePendingAt = 0L
        }
        // the position moves smoothly and the edge in steps: a difference of under a second is noise, not a move
        if (kotlin.math.abs(behind - liveBehindMs) >= LIVE_DEAD_BAND_MS || behind == 0L) liveBehindMs = behind
    }


    fun skipStamp() {
        val stamp = activeStamp ?: return
        if (stamp.skipToNextEpisode) nextEpisode() else {
            // A small margin past the end so the last frames of the skipped section are not shown
            val rawTarget = stamp.timestamp.endMs + 500L
            val target = if (durationMs > 0L) minOf(rawTarget, durationMs) else rawTarget
            player.seekTo(target)
            markSeek(target)
            activeStamp = null
        }
    }

    fun changeSpeed(value: Float) {
        speed = value
        player.setPlaybackSpeed(value)
        showHud(Icons.Speed, if (value == 1f) "Normal speed" else "$value×")
        // kept for this title: a series watched at 1.5× started at 1× again every time it was opened
        speedKey()?.let { k -> prefs.edit().apply { if (value == 1f) remove(k) else putFloat(k, value) }.apply() }
    }

    /** The speed of this title is put back once, when its first picture comes (not for live channels) */
    private var speedRestored = false

    private fun speedKey(): String? {
        val ep = currentMeta as? ResultEpisode ?: return null
        if (ep.tvType.isLiveStream()) return null
        return SPEED_KEY_PREFIX + ep.parentId
    }

    private fun restoreSpeed() {
        if (speedRestored) return
        speedRestored = true
        val k = speedKey() ?: return
        val saved = prefs.getFloat(k, 1f)
        if (saved != 1f && speed == 1f && saved in 0.25f..4f) {
            speed = saved
            player.setPlaybackSpeed(saved)
            showHud(Icons.Speed, "$saved× (as last time)")
        }
    }

    /** True while a long press (finger, left mouse button) or Space held down plays the picture faster; letting go puts the speed back */
    var boosting by mutableStateOf(false); private set

    /** The speed of a hold: 2×, or the speed the viewer chose when that is faster already */
    val boostSpeed: Float get() = if (speed >= 2f) speed else 2f

    /** The speed of the menu stays as it is: the hold only changes the player's speed for as long as it lasts. Not for a live channel (it would drain its buffer). */
    fun beginBoost() {
        if (boosting || live || released) return
        boosting = true
        player.setPlaybackSpeed(boostSpeed)
    }

    fun endBoost() {
        if (!boosting) return
        boosting = false
        player.setPlaybackSpeed(speed)
    }

    fun changeVolume(percent: Int) {
        volume = percent.coerceIn(0, 200)
        if (volume > 0) muted = false
        applyVolume()
        // A drag or wheel spin sends dozens of levels: write the file (and wake the sync plugin) once it settles.
        volumeSaveJob?.cancel()
        volumeSaveJob = scope.launch { delay(800); saveVolume() }
    }

    private var volumeSaveJob: Job? = null

    private fun saveVolume() {
        volumeSaveJob = null
        if (prefs.getInt(VOLUME_KEY, 100) != volume) prefs.edit().putInt(VOLUME_KEY, volume).apply()
    }

    /** Up/down to the next multiple of 5 (up to 200 %), with the on-screen level */
    fun stepVolume(direction: Int) {
        val next = if (direction > 0) (volume / 5 + 1) * 5 else ((volume + 4) / 5 - 1) * 5
        changeVolume(next)
        showHud(if (volume == 0) Icons.Mute else Icons.Volume, "$volume%", volume / 200f)
    }

    fun toggleMute() {
        muted = !muted
        applyVolume()
        showHud(if (muted || volume == 0) Icons.Mute else Icons.Volume, if (muted) "Muted" else "$volume%", volume / 200f)
    }

    private fun applyVolume() {
        // queued to mpv, not waited for: a wheel step while mpv was busy opening a file froze the window for 1.4 s (jank.txt, 2026-10-31)
        player.setMpvPropertyAsync("volume", volume.toString())
        player.setMpvPropertyAsync("mute", if (muted) "yes" else "no")
    }

    fun changeResize(value: Resize) {
        resize = value
        applyResize()
    }

    fun cycleResize() = changeResize(Resize.entries[(resize.ordinal + 1) % Resize.entries.size])

    private fun applyResize() {
        player.setMpvPropertyAsync("keepaspect", if (resize.keepAspect) "yes" else "no")
        player.setMpvPropertyAsync("panscan", resize.panscan.toString())
        applyCrop()
    }

    /** The video-crop mpv has now ("" = none) */
    private var cropSet = ""
    /** The video's own size, read once per preview set (the source): it was read from mpv on the UI thread at every tick */
    private var cropVideo: Pair<Int, Int>? = null
    private var cropVideoFor: Any? = null
    private var cropReading = false

    /**
     * Crop black bars: the picture area the seek previews found (SeekThumbs.content, merged over every preview, so a dark scene does not count as a bar)
     * scaled to the video's own size and given to mpv's video-crop (the decoder keeps working on the whole frame, hardware decoding included).
     * Called again on every tick while the mode is on: the area only grows as more previews come in, and is set when it changed.
     */
    private fun applyCrop() {
        val thumbs = seekThumbs
        val box = thumbs?.content()
        val frame = thumbs?.frameSize()
        // clear any previous crop if thumbnails belong to an earlier source (different resolution, or a torrent with no thumbnails)
        if (resize != Resize.Crop || box == null || frame == null || thumbsFor != player.thumbSource?.url) return setCrop("")
        val video = cropVideo?.takeIf { cropVideoFor === thumbs }
        if (video != null) return setCrop(cropRect(box, frame, video) ?: "")
        // the video's size waits for mpv's core: read on a background thread, once
        if (cropReading) return
        cropReading = true
        scope.launch {
            val size = withContext(Dispatchers.IO) {
                val w = player.getMpvPropertyString("video-params/w")?.toIntOrNull()?.takeIf { it > 0 }
                val h = player.getMpvPropertyString("video-params/h")?.toIntOrNull()?.takeIf { it > 0 }
                if (w != null && h != null) w to h else null
            }
            cropReading = false
            if (size != null && seekThumbs === thumbs) { cropVideo = size; cropVideoFor = thumbs; applyCrop() }
        }
    }

    private fun setCrop(want: String) {
        if (want == cropSet) return
        cropSet = want
        // an empty value is mpv's default: no crop (checked with the bundled libmpv 0.41); queued, not waited for
        player.setMpvPropertyAsync("video-crop", want)
    }

    private fun cropRect(box: IntArray, frame: Pair<Int, Int>, video: Pair<Int, Int>): String? {
        val (fw, fh) = frame
        val (vw, vh) = video
        // outwards, to even pixels: a thin dark line left over is better than a cut into the picture
        fun even(v: Int) = v - (v and 1)
        val left = even(box[0] * vw / fw)
        val top = even(box[1] * vh / fh)
        val right = minOf(vw, even((box[2] * vw + fw - 1) / fw + 1))
        val bottom = minOf(vh, even((box[3] * vh + fh - 1) / fh + 1))
        val w = right - left
        val h = bottom - top
        if (w < vw / 3 || h < vh / 3) return null
        return "${w}x${h}+$left+$top"
    }

    // ------------------------------------------------------------------ lifecycle

    fun release() {
        stopThumbs()
        if (released) return
        released = true
        if (volumeSaveJob != null) saveVolume()
        if (active === this) {
            SubtitleSync.cancel()
            active = null
        }
        flushProgress()
        removers.forEach { it() }
        removers.clear()
        verifyJob?.cancel()
        torrentJob?.cancel()
        chapterProbeJob?.cancel()
        com.lagradost.desktop.platform.DiscordRpc.clear()
        if (!torrentHandedOut) TorrentEngine.release(this)
        scope.cancel()
        runCatching { player.onSeekableChanged = null }
        runCatching { player.release() }
        runCatching { player.releaseCallbacks() }
        runCatching { player.setVideoSurface(null) }
        runCatching { surface.dispose() }
        // the title page shows the new watch position
        runCatching { ResultFragment.updateUI() }
    }

    /** The page is being left and waits for the video core to go (see [closeThen]) */
    var closing by mutableStateOf(false); private set

    /**
     * Leaving a native video page: the video window is a child of the page's window and belongs to another thread, so the page must not be
     * destroyed while the core still lives (destroying a parent waits for the child's thread: when the core is stuck on a network read the
     * whole app froze for seconds). The core is let go first, without anyone waiting for it, and [done] runs when it is gone (never later than
     * 20 s). Returns false when this is not a native page, there is nothing to wait for.
     */
    fun closeThen(done: () -> Unit): Boolean {
        if ((!player.native && !player.isInitializing) || released) return false
        if (closing) return true
        closing = true
        val fired = java.util.concurrent.atomic.AtomicBoolean(false)
        val go = { if (fired.compareAndSet(false, true)) java.awt.EventQueue.invokeLater(done) }
        Thread({ runCatching { Thread.sleep(20_000) }; go() }, "player-close-timeout").apply { isDaemon = true; start() }
        runCatching { release() }.onFailure { android.util.Log.w("PlayerSession", "release failed: $it") }
        player.destroyed.thenRun { go() }
        return true
    }

    fun exitFullscreen() {
        val host = AndroidRuntime.host
        if (host.isFullscreen()) host.setFullscreen(false)
    }

    // ---- picture in picture: the window becomes a small one above all others
    val pip: Boolean get() = com.lagradost.desktop.platform.WinChrome.pip

    fun togglePip() = setPip(!pip)

    fun setPip(on: Boolean) {
        val window = com.lagradost.desktop.ui.DesktopUiHost.window ?: return
        val size = resolution?.split('×')?.mapNotNull { it.trim().toFloatOrNull() }
        val aspect = if (size != null && size.size == 2 && size[1] > 0f) size[0] / size[1] else 16f / 9f
        java.awt.EventQueue.invokeLater { com.lagradost.desktop.platform.WinChrome.setPip(window, on, aspect) }
    }

    /** Dev server: behave as if the player reported an error for the current source */
    /** Dev: puts a skip segment on the video to look at the skip button: /player?stamp=Recap&from=2000&to=60000 */
    fun debugStamp(type: com.lagradost.cloudstream3.utils.videoskip.SkipType, startMs: Long, endMs: Long) {
        vm.modifyState { add(VideoSkipStamp(com.lagradost.cloudstream3.utils.videoskip.SkipStamp(type, startMs, endMs), false, "dev")) }
    }

    fun debugFail() = onPlayerError(RuntimeException("simulated source error"))

    /** Dev server: behave as if mpv reported the end of the file now */
    fun debugEnd() = onEvent(VideoEndedEvent())

    /** One line for the dev server: what the page and the player think right now */
    /** dev: subtitles that an extension delivers while the video plays (the same path as [vm.currentSubtitles]); the automatic choice decides */
    fun debugDeliverSubtitles(vararg subs: SubtitleData) {
        vm.addSubtitles(subs.toSet())
    }

    fun debugLine(): String = "loading=${loadingText} status=$status boosting=$boosting failure=${failure?.take(60)} source=${sourceName?.lineSequence()?.firstOrNull()} links=$linksFound more=$loadingMore pos=$positionMs dur=$durationMs volume=$volume mpv[${player.debugState()}] live=$live window=${liveWindowKnown}[${liveStartMs}..${liveEndMs}] length=${liveLengthMs} behind=${liveBehindMs} elapsed=${liveElapsedMs} atEdge=$liveAtEdge pending=${livePendingAt != 0L} sliding=$liveSliding bar=${"%.3f".format(barFraction)}"

    // the last of the class to run: every field above is set now
    init {
        constructing = false
    }

    companion object {
        @Volatile
        var active: PlayerSession? = null

        /** Whether the Windows-only native GPU player dialog may be offered (matches [NativeVideo.available] platform & policy gates). */
        internal fun canOfferGpuPlayer(
            isWindows: Boolean = com.lagradost.desktop.DesktopPlatform.isWindows,
            gpuVideoAllowed: Boolean = com.lagradost.desktop.platform.Graphics.gpuVideoAllowed,
            nativeBroken: Boolean = NativeVideo.broken,
        ): Boolean = isWindows && gpuVideoAllowed && !nativeBroken
        const val VOLUME_KEY = "desktop_player_volume"
        const val AUDIO_LANG_KEY = "desktop_player_audio_lang"
        const val SPEED_KEY_PREFIX = "desktop_player_speed:"

        /** How long after the first playable source the best one found starts by itself (see [autoPlayAt]) */
        const val AUTO_PLAY_MS = 6_000L

        /** The same when the best source found is already as good as waiting would make it (see bestIsGoodEnough) */
        const val QUICK_AUTO_PLAY_MS = 2_000L

        /** A video that waits with nothing coming in at all is reloaded after this long (once; see watchStalls) */
        const val DEAD_LINK_MS = 8_000L

        /** Jumps that come within this time of each other are one run in the seek bubble (it also stays up that long) */
        const val SEEK_BUBBLE_MS = 1_000L

        /** A live channel's edge is taken to run on for at most this long after its window was last read (a channel that stops delivering does not run away) */
        const val LIVE_EXTRAPOLATE_MS = 15_000L

        /** A live channel opened again (another source) starts this far behind the live picture, s */
        const val LIVE_SWITCH_BEHIND_S = 30.0

        /** Playback within this of the live edge is "live" (the phone's player says 11 s) */
        const val LIVE_EDGE_MS = 12_000L

        /** The time behind the edge changes on screen only for a move of at least this much: the window's end steps by a segment, the position runs smoothly */
        const val LIVE_DEAD_BAND_MS = 900L

        /** The live bar's window moves on by this much at a time when the channel does not say how long its segments are */
        const val LIVE_STEP_MS = 4_000L

        /** Playback this far before the start of the window is out of it */
        const val LIVE_GONE_MS = 8_000L

        /** A seek that has not shown in the position after this long is given up (a channel that is opened again at the new place takes a few seconds) */
        const val LIVE_PENDING_MS = 15_000L

        /** The position has come to a seek's place when the time behind the edge is within this of what it was to be */
        const val LIVE_LANDED_MS = 5_000L

        internal fun pickFirstUsableLink(
            links: List<DisplayLink>,
            errored: Set<VideoLink>,
        ): DisplayLink? = links.firstOrNull { it.shouldUseLink && it.link !in errored }

        internal fun pickNextLink(
            links: List<DisplayLink>,
            errored: Set<VideoLink>,
            selectedLink: VideoLink?,
            fallbackLink: VideoLink?,
        ): DisplayLink? {
            val current = links.indexOfFirst { it.link == selectedLink }
            return links.withIndex().firstOrNull {
                it.index > current && it.value.shouldUseLink && it.value.link != fallbackLink && it.value.link !in errored
            }?.value ?: links.firstOrNull {
                it.shouldUseLink && it.link != fallbackLink && it.link != selectedLink && it.link !in errored
            }
        }

        internal fun shouldAllowSeekThumbsStart(
            seekPreviewsOn: Boolean,
            lowEndActive: Boolean,
            governorLevel: Int,
            released: Boolean,
            graphicsRestricted: Boolean = com.lagradost.desktop.platform.Graphics.policy.restricted,
        ): Boolean = seekPreviewsOn && !lowEndActive && !graphicsRestricted && governorLevel <= 0 && !released

        private val CAMEL_CASE_SPLIT = Regex("(?<=[a-z])(?=[A-Z])")
        private val UNSAFE_FILE_CHARS = Regex("[^A-Za-z0-9._\\- ]+")
        private val MULTI_SPACES = Regex("\\s+")

        internal fun screenshotFileName(title: String, episodeLabel: String?, timestamp: String): String {
            val raw = buildString {
                append(title.ifBlank { "Video" })
                episodeLabel?.takeIf { it.isNotBlank() }?.let { append(" - ").append(it) }
            }
            val clean = UNSAFE_FILE_CHARS.replace(raw, " ").replace(MULTI_SPACES, " ").trim().trim('.').take(64).ifBlank { "Video" }
            return "CloudStream-$clean-$timestamp.png"
        }

        internal fun shouldPauseSeekThumbs(
            isPlaying: Boolean,
            bufferHeadroomMs: Long,
            governorLevel: Int,
        ): Boolean = !isPlaying || bufferHeadroomMs < 15_000L || governorLevel > 0
    }
}

/** The subtitle pill: [state] picks the glyph, [text] says which subtitle */
class SubtitleStatus(val state: SubtitleLoadState, val text: String)

/** How many dead subtitles in a row the automatic choice tries before it stops */
private const val MAX_SUBTITLE_TRIES = 8

/** The note shown while the online subtitles are looked at before one is chosen */
private const val CHOOSING_NOTE = "Choosing the best subtitles…"

/** One on-screen feedback bubble */
class Hud(val glyph: String, val text: String, val fraction: Float? = null)
