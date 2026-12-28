package com.lagradost.desktop.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.settings.SettingsAccountScreen
import com.lagradost.cloudstream3.ui.settings.SettingsGeneralScreen
import com.lagradost.cloudstream3.ui.settings.SettingsPlayerScreen
import com.lagradost.cloudstream3.ui.settings.SettingsUIScreen
import com.lagradost.cloudstream3.ui.settings.SettingsUpdatesScreen
import com.lagradost.cloudstream4.rememberAppSettings
import com.lagradost.desktop.AppInfo
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.player.SubtitleEncoding
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.mihon.presentation.settings.Preference
import com.mihon.presentation.settings.collectAsState

// The pages of Settings: which rows each one has and how they are grouped. The rows come from the upstream preference lists (picked by what they keep)
// and from this app's own cards; what is not listed here (touch gestures, TV, APK installs, phone player layout) is not shown at all.

/** Shared upstream preference lists for a single composition pass (e.g. Settings search across all pages). */
internal class SettingsUpstreamBundle(
    val general: Upstream? = null,
    val player: Upstream? = null,
    val updates: Upstream? = null,
)

@Composable
internal fun generalGroups(bundle: SettingsUpstreamBundle? = null): List<SettingGroup> {
    val up = bundle?.general ?: Upstream(SettingsGeneralScreen.getPreferences())
    return listOf(
        group("Language") {
            pref(up.key("app_locale"), "locale translate interface")
        },
        group("Downloads") {
            pref(up.title(stringResource(R.string.download_path_pref)), "folder location save")
            downloadQualityItem()
            downloadSpeedItem()
            pref(up.key("download_parallel_key"), "simultaneous at once")
            pref(up.key("download_concurrent_key"), "threads speed")
        },
        group("Window") { windowItems() },
        group("Performance") { performanceItems() },
    )
}

/** Settings > Extensions and sources: everything that decides which sources are used, in what order, and how they are kept up to date */
@Composable
internal fun sourcesGroups(bundle: SettingsUpstreamBundle? = null): List<SettingGroup> {
    com.lagradost.desktop.net.ExtensionPriority.names // read: the row says what is on the list
    val general = bundle?.general ?: Upstream(SettingsGeneralScreen.getPreferences())
    val up = bundle?.updates ?: Upstream(SettingsUpdatesScreen.getPreferences())
    return listOf(
        group("Manage") {
            link("Extensions", "Repositories and installed extensions: add, remove, update and see where each one runs", "repository repositories plugins install add remove", icon = painterResource(R.drawable.extension_24px)) {
                com.lagradost.desktop.core.Navigator.goTab(com.lagradost.desktop.core.Tab.Extensions)
            }
            link("Stremio add-ons, TV playlists and torrents", "Add-ons and IPTV playlists as sources, their subtitles, and torrent streaming", "stremio torrserver torrent magnet addon iptv m3u xtream playlist live tv channels torrent buffer cache encrypted encryption peers engine downloaded parts", icon = painterResource(R.drawable.ic_baseline_tv_24)) { SettingsNav.page = "stremio" }
            // a copy of an extension under another address (a mirror of its site): it belongs with the extensions, not the network settings
            pref(general.title(stringResource(R.string.add_site_pref)), "domain mirror bypass blocked site clone copy")
        },
        group("Languages and order") {
            pref(general.key("provider_lang_key"), "extension languages providers")
            pref(general.key("prefer_media_type_key_2"), "movies series anime content types")
            pref(nsfwPreference(), "nsfw adult 18+ explicit providers")
            pref(extensionPriorityPreference(), "providers order sources first")
        },
        group("Extension updates") {
            pref(up.key("auto_update_plugins"), "plugins automatic")
            pref(up.key("auto_download_plugins_key2"), "plugins install new repositories")
            pref(up.title(stringResource(R.string.update_plugins)), "plugins now manually")
            pref(up.title("Extension update history"), "plugins log")
        },
    )
}

/** Settings > Network and security: how the app reaches sites, and what keeps extensions (programs of strangers) in check */
@Composable
internal fun securityGroups(bundle: SettingsUpstreamBundle? = null): List<SettingGroup> {
    val up = bundle?.general ?: Upstream(SettingsGeneralScreen.getPreferences())
    return listOf(
        group("Network") {
            pref(up.key("dns_key"), "doh resolver blocked")
            pref(publicDnsPreference(), "dns filter 1.1.1.2 unknown host blocked sink 0.0.0.0 anikoto megaplay movieblast")
            pref(up.key("jsdelivr_proxy_key"), "cdn github blocked")
            pref(cloudflarePreference(), "captcha bot challenge solver browser window flash popup turn off disable")
            val checks = com.lagradost.desktop.net.CheckWindow
            card("Show Cloudflare popups",
                if (checks.skippedForSession) "Skipped until restart. Turn on to show checks again."
                else "Allow verification windows outside the player. Hidden checks can still run when this is off.",
                "captcha challenge window skip all disable", glyph = com.lagradost.desktop.ui.fluent.Icons.Lock) {
                com.lagradost.desktop.ui.fluent.ToggleSwitch(checks.popupsEnabled, checks::setPopupsEnabled)
            }
        },
        group("Extension security") { securityItems() },
    )
}

@Composable
internal fun playerGroups(bundle: SettingsUpstreamBundle? = null): List<SettingGroup> {
    val up = bundle?.player ?: Upstream(SettingsPlayerScreen.getPreferences())
    return listOf(
        group("Playback") {
            pref(up.key("player_default_key"), "external vlc mpv open with")
            mpvItem()
            pref(up.key("autoplay_next_key"), "next episode continue")
            pref(up.key("enable_skip_op_from_database"), "skip intro opening ending credits aniskip chapter")
            card(
                "Discord Rich Presence",
                "Show what you are watching in your Discord status. Automatically paused for adult content.",
                "discord rpc rich presence status activity watching",
                glyph = com.lagradost.desktop.ui.fluent.Icons.Share,
            ) {
                com.lagradost.desktop.ui.fluent.ToggleSwitch(Appearance.discordRpc, {
                    Appearance.discordRpc = it
                    Appearance.save()
                    com.lagradost.desktop.platform.DiscordRpc.onSettingsChanged()
                })
            }
            if (Appearance.discordRpc) {
                items += SettingItem(
                    "Discord connection",
                    "Discord connection",
                    "Shows on your Discord profile while watching a video.",
                    "discord status account connected reconnect rpc",
                ) {
                    val rpcStatus = com.lagradost.desktop.platform.DiscordRpc.status
                    androidx.compose.runtime.LaunchedEffect(Unit) {
                        com.lagradost.desktop.platform.DiscordRpc.connectIfEnabled()
                    }
                    val (badgeLabel, badgeAccent, statusSummary) = when (rpcStatus) {
                        is com.lagradost.desktop.platform.DiscordRpc.Status.Connected -> {
                            val detail = rpcStatus.accountLabel?.let {
                                com.lagradost.desktop.i18n.Tr.f("Connected as {0}. Shows on your Discord profile while watching a video.", it)
                            } ?: com.lagradost.desktop.i18n.Tr.t("Shows on your Discord profile while watching a video.")
                            Triple("Connected", true, detail)
                        }
                        com.lagradost.desktop.platform.DiscordRpc.Status.Connecting,
                        com.lagradost.desktop.platform.DiscordRpc.Status.Disconnected,
                        -> Triple("Connecting…", false, "Connecting to Discord…")
                        com.lagradost.desktop.platform.DiscordRpc.Status.NotRunning ->
                            Triple("Not detected", false, "Open Discord on this PC, then click Reconnect.")
                        is com.lagradost.desktop.platform.DiscordRpc.Status.Failed ->
                            Triple("Error", false, rpcStatus.reason)
                    }
                    SettingsCard(
                        title = "Discord connection",
                        subtitle = statusSummary,
                        titleBadge = { com.lagradost.desktop.ui.fluent.Badge(badgeLabel, accent = badgeAccent) },
                    ) {
                        com.lagradost.desktop.ui.fluent.Button(
                            text = "Reconnect",
                            onClick = { com.lagradost.desktop.platform.DiscordRpc.reconnect() },
                        )
                    }
                }
                card(
                    "Hide title in Discord",
                    "Show \"Watching a video\" instead of the title name and poster.",
                    "discord privacy hide title rpc",
                ) {
                    com.lagradost.desktop.ui.fluent.ToggleSwitch(Appearance.discordHideTitle, {
                        Appearance.discordHideTitle = it
                        Appearance.save()
                        com.lagradost.desktop.platform.DiscordRpc.onSettingsChanged()
                    })
                }
            }
        },
        group("Sources") {
            pref(up.title(stringResource(R.string.source_priority)), "quality order profile")
            card("Preferred source keywords", "Separate preferences with commas. Sources matching more of them play first.", "quality server language audio") {
                val last = com.lagradost.desktop.net.LastSource
                val words = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(last.preferredWords) }
                com.lagradost.desktop.ui.fluent.TextBox(words.value, { words.value = it; last.preferredWords = it },
                    placeholder = "1080p, Hindi, Dual Audio", pill = true)
            }
            smoothSourcesItem()
        },
        group("Subtitles") {
            link(stringResource(R.string.player_subtitles_settings), stringResource(R.string.player_subtitles_settings_des), "captions font size colour outline shadow background", glyph = com.lagradost.desktop.ui.fluent.Icons.Subtitles) { SettingsNav.page = "subtitles" }
            pref(subtitleEncodingPreference(), "charset utf-8 language characters")
            // the same switch as "Sync every video" in the player's Subtitles menu
            card("Auto subtitle sync (experimental)", "Matches subtitle files to the voices in every video (not live streams)", "automatic subtitle sync timing delay offset match voices align", glyph = com.lagradost.desktop.ui.fluent.Icons.Sync) {
                com.lagradost.desktop.ui.fluent.ToggleSwitch(com.lagradost.desktop.ui.screens.player.SubtitleSync.automatic, { com.lagradost.desktop.ui.screens.player.SubtitleSync.automatic = it })
            }
        },
        // the technical rows: one step away (Nuvio-style), still found by the search
        group("More") {
            link("Advanced player settings", "Video decoding and upscaling, audio output and sound, the player controls and the cache", "advanced technical", glyph = com.lagradost.desktop.ui.fluent.Icons.Settings) { SettingsNav.page = "playeradvanced" }
        },
    )
}

/** Settings > Player > Advanced player settings: video, audio, controls and cache */
@Composable
internal fun playerAdvancedGroups(bundle: SettingsUpstreamBundle? = null): List<SettingGroup> {
    val up = bundle?.player ?: Upstream(SettingsPlayerScreen.getPreferences())
    return listOf(
        group("Video") { videoItems() },
        group("Audio") {
            pref(audioDecoderPreference(), "hardware software passthrough spdif sound")
            pref(stableVolumePreference(), "stable volume loudness normalize level equal music dialogue speech night")
            pref(dynamicRangePreference(), "compressor loudness night volume")
        },
        group("Controls") { controlItems() },
        group("Cache") {
            val lowEnd = Appearance.light
            card(
                "Video disk cache",
                if (lowEnd) {
                    "Paused in Low-end PC mode. Buffers streams on disk for instant rewinding and fewer stalls on slow servers."
                } else {
                    "Buffers active streams on disk for instant rewinding and smoother playback on slow servers. Cleaned automatically."
                },
                "video cache disk buffer readahead seek slow server stall storage",
                glyph = com.lagradost.desktop.ui.fluent.Icons.Speed,
            ) {
                com.lagradost.desktop.ui.fluent.ToggleSwitch(
                    Appearance.videoDiskCache && !lowEnd,
                    {
                        Appearance.videoDiskCache = it
                        Appearance.save()
                    },
                    enabled = !lowEnd,
                )
            }
            if (Appearance.videoDiskCache && !lowEnd) {
                card(
                    "Video cache limit",
                    "Maximum disk space kept per stream while playing.",
                    "video cache size limit disk gigabytes megabytes",
                    glyph = com.lagradost.desktop.ui.fluent.Icons.Folder,
                ) {
                    com.lagradost.desktop.ui.fluent.ComboBox(
                        com.lagradost.desktop.player.VideoDiskCache.ALLOWED_SIZES_MB,
                        Appearance.videoDiskCacheMb,
                        { com.lagradost.desktop.player.VideoDiskCache.formatSizeOption(it) },
                        {
                            Appearance.videoDiskCacheMb = it
                            Appearance.save()
                        },
                        minWidth = 140.dp,
                    )
                }
            }
            pref(up.title(stringResource(R.string.video_buffer_clear_settings)), "clear storage space delete temporary")
        },
    )
}

@Composable
internal fun appearanceGroups(): List<SettingGroup> {
    val settings = rememberAppSettings()
    val dubSubEntries = mapOf(
        com.lagradost.cloudstream3.DubStatus.None.name to stringResource(R.string.none),
        com.lagradost.cloudstream3.DubStatus.Dubbed.name to stringResource(R.string.app_dubbed_text),
        com.lagradost.cloudstream3.DubStatus.Subbed.name to stringResource(R.string.app_subbed_text),
    )
    return listOf(
        group("Theme") { themeItems() },
        group("Background") { backgroundItems() },
        group("Layout") { layoutItems() },
        group("Home") { homeItems() },
        group("Title pages") {
            titleInfoItems()
            spoilerItems()
            pref(
                Preference.PreferenceItem.SwitchPreference(
                    preference = settings.ui.trailersEnabled,
                    title = stringResource(R.string.show_trailers_settings),
                    icon = painterResource(R.drawable.baseline_theaters_24),
                ),
                "video preview",
            )
            card(
                "Header trailer preview",
                "Play a muted trailer preview behind the title page header. Paused in Low-end PC mode or when animations are reduced.",
                "trailer preview autoplay header video muted background dubbed",
            ) {
                com.lagradost.desktop.ui.fluent.ToggleSwitch(Appearance.autoPlayTrailers, { Appearance.autoPlayTrailers = it; Appearance.save() })
            }
            pref(
                Preference.PreferenceItem.SwitchPreference(
                    preference = settings.ui.fillersEnabled,
                    title = stringResource(R.string.show_fillers_settings),
                    icon = painterResource(R.drawable.skip_next_24px),
                ),
                "filler episodes anime",
            )
            pref(
                Preference.PreferenceItem.MultiSelectListPreference(
                    title = stringResource(R.string.display_subbed_dubbed_settings),
                    icon = painterResource(R.drawable.audio_capture_24px),
                    preference = settings.provider.displayDubSub,
                    entries = dubSubEntries,
                ),
                "dub sub language audio filter",
            )
        },
    )
}

/** Settings > Colors: the palettes (for the Default theme), the accent colour and the colour of buttons, chips and pills */
@Composable
internal fun colorGroups(): List<SettingGroup> = listOf(group("Palette, accent & buttons") { colorItems() })

@Composable
internal fun accountGroups(): List<SettingGroup> {
    val settings = rememberAppSettings()
    val auto by settings.player.autoStatusSync.collectAsState()
    val upstream = SettingsAccountScreen.getPreferences().filterIsInstance<Preference.PreferenceGroup>().filter { it.enabled }
    return buildList {
        // each row its own words: one shared list ("... opensubtitles") made every account (MAL, Kitsu, AniList, Simkl...) a result for "subtitle", and
        // every one of them for "mal"
        upstream.firstOrNull()?.let { accounts -> add(group("Accounts") { accounts.preferenceItems.forEach { pref(it, "sign in log in account " + accountWords(it.title)) } }) }
        add(
            group("Lists") {
                pref(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.episodeSync,
                        title = stringResource(R.string.episode_sync_settings),
                        subtitle = stringResource(R.string.episode_sync_settings_des),
                        icon = painterResource(R.drawable.autorenew_24px),
                    ),
                    "progress watched episode count tracker anilist mal",
                )
                pref(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.autoStatusSync,
                        title = stringResource(R.string.auto_status_sync_title),
                        subtitle = stringResource(R.string.auto_status_sync_des),
                        icon = painterResource(R.drawable.baseline_sync_24),
                    ),
                    "watching planning completed on hold dropped status tracker anilist mal add",
                )
                // only a choice while the list status follows playback at all
                if (auto) pref(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.autoStatusSyncAll,
                        title = stringResource(R.string.auto_status_sync_all_title),
                        subtitle = stringResource(R.string.auto_status_sync_all_des),
                        icon = painterResource(R.drawable.movie_edit_24px),
                    ),
                    "watching every all anime titles not on a list planning add automatically",
                )
            },
        )
        upstream.drop(1).forEach { g -> add(group(g.title) { g.preferenceItems.forEach { pref(it) } }) }
    }
}

/** Settings > Advanced: one place for the pages most people never need (Nuvio-style); their rows are found by the search as before */
@Composable
internal fun advancedGroups(): List<SettingGroup> = listOf(
    group("") {
        link("Network and security", "DNS and blocked sites, Cloudflare checks and the sandbox that keeps extensions in check", "advanced", glyph = com.lagradost.desktop.ui.fluent.Icons.Lock) { SettingsNav.page = "security" }
        link("Keyboard shortcuts", "Change the keys of the player, and see the keys of the whole app", "advanced", glyph = com.lagradost.desktop.ui.fluent.Icons.Help) { SettingsNav.page = "shortcuts" }
        link("Backup and reset", "Save and restore your data, set up again or start over", "advanced", glyph = com.lagradost.desktop.ui.fluent.Icons.Backup) { SettingsNav.page = "backup" }
    },
)

/** Settings > Updates: this version and the newest release (the cards are in UpdateCards) */
@Composable
internal fun updateGroups(): List<SettingGroup> = listOf(
    group("") {
        block("Check for updates", "This version, the newest release and automatic checks", "version release download install github automatic skip notes what's new") { UpdateCards() }
    },
)

/** Settings > Backup and reset */
@Composable
internal fun backupGroups(bundle: SettingsUpstreamBundle? = null): List<SettingGroup> {
    val up = bundle?.updates ?: Upstream(SettingsUpdatesScreen.getPreferences())
    return listOf(
        group("Backup") {
            pref(up.title(stringResource(R.string.backup_settings)), "save export file")
            pref(up.key("automatic_backup_key"), "schedule periodic")
            pref(up.title(stringResource(R.string.backup_path_title)), "folder location")
            pref(up.title(stringResource(R.string.restore_settings)), "import load file")
        },
        group("Set up again") {
            pref(up.title(stringResource(R.string.redo_setup_process)), "wizard first run language")
        },
        group("Reset") {
            link("Reset settings", "Puts the look, player, subtitle and performance settings back to their defaults. Your profiles, library, watch history, accounts and extensions stay.", "reset default restore factory appearance theme") { showResetSettings() }
            link("Erase all data and reset the app", "Deletes every profile, sign-in, library entry, watch position, extension and setting and starts the app like a first install. Downloaded videos are not deleted.", "reset factory erase wipe delete everything clean start over") { showEraseEverything() }
        },

    )
}

@Composable
internal fun aboutGroups(): List<SettingGroup> {
    val dir = AndroidRuntime.dataDir
    return listOf(
        group("") {
            // the name, the version and the places to go, as one card with buttons (the rows of Discord, support and the source code were four plain lines)
            block(AppInfo.productName, "Version ${AppInfo.version}", "version build github source code releases bug report license discord telegram news channel chat community support donate razorpay upi india buy me a coffee international") { AboutHero() }
            // the Updates page lives here now (it was a page of its own in the list)
            link("Updates", "Check for a new version, choose Stable or Beta, see what's new", "update upgrade new version release channel beta stable") { SettingsNav.page = "updates" }
            link("The CloudStream project", "This app is built on the engine of CloudStream, an open source (GPL-3.0) video app for Android.", "upstream credits") { DesktopPlatform.openExternalBrowser("https://github.com/recloudstream/cloudstream") }
            link("Animated profile pictures", "Drawn characters and creatures that blink and float, plus short scene clips.", "avatar character anime credits") { DesktopPlatform.openExternalBrowser(AppInfo.REPO_URL) }
            block("Legal notice", null, "disclaimer copyright") { PreferenceCard(Preference.PreferenceItem.InfoPreference(title = stringResource(R.string.legal_notice_text))) }
        },
        group("Help") {
            link("Keyboard shortcuts", "See and change the keys of the player, and the keys of the whole app; F1 in the player shows them too", "hotkeys keys customise change") { SettingsNav.page = "shortcuts" }
            link("Copy diagnostics", "Copies what a bug report needs. Passwords and tokens are left out.", "bug report support debug") {
                com.lagradost.desktop.Diagnostics.copyToClipboard { n -> com.lagradost.desktop.ui.Toasts.show("Diagnostics copied ($n lines): paste them into your message", false) }
            }
            link("Log file", "The last two runs of the app, for a bug report", "debug errors") {
                val f = java.io.File(dir, "logs/app.log")
                if (f.isFile) DesktopPlatform.openFile(f) else com.lagradost.desktop.ui.Toasts.show("No log file yet", false)
            }
            link("Crash log", "Opens the last crash report, if there is one", "debug errors") {
                val f = java.io.File(dir, "crash.log")
                if (f.isFile) DesktopPlatform.openFile(f) else com.lagradost.desktop.ui.Toasts.show("No crash log yet", false)
            }
            link("App data folder", dir.absolutePath, "files location portable") { DesktopPlatform.openFile(dir) }
        },
    )
}

@Volatile
private var cachedMpvLookup: Triple<Int, String, java.io.File?>? = null

/** Settings > Player > External mpv: the mpv.exe that "Play in mpv" (Preferred video player, episode menu) and "Open in mpv" (player menu) start */
@Composable
private fun GroupBuilder.mpvItem() {
    val version = com.lagradost.desktop.player.ExternalPlayers.mpvVersion.intValue // read: the row follows the choice
    val initial = cachedMpvLookup?.takeIf { it.first == version }?.let { it.second to it.third }
    // mpvPath() queries the Windows Registry and stats every PATH folder; cache per version and resolve off-EDT
    val lookup by androidx.compose.runtime.produceState(initial, version) {
        if (value != null) return@produceState
        val resolved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.lagradost.desktop.player.ExternalPlayers.chosenMpv() to com.lagradost.desktop.player.ExternalPlayers.mpvPath()
        }
        cachedMpvLookup = Triple(version, resolved.first, resolved.second)
        value = resolved
    }
    val chosen = lookup?.first.orEmpty()
    val found = lookup?.second
    val isWindows = DesktopPlatform.isWindows
    val about = when {
        lookup == null -> if (isWindows) "Looking for mpv.exe…" else "Looking for mpv…"
        found == null -> if (isWindows) {
            "mpv.exe was not found. Install it (mpv.io or winget install mpv) or choose it here."
        } else {
            "mpv was not found. Install it from your package manager (or mpv.io) or choose it here."
        }
        chosen.isBlank() -> "Found: ${found.absolutePath}. Pick mpv as the preferred video player, or use Open in mpv in the player's menu."
        else -> "Your choice: ${found.absolutePath}"
    }
    card("External mpv", about, "mpv mpv.exe mpvnet player open with play in", glyph = com.lagradost.desktop.ui.fluent.Icons.Video) {
        androidx.compose.foundation.layout.Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            if (chosen.isNotBlank()) com.lagradost.desktop.ui.fluent.Button("Find automatically", { com.lagradost.desktop.player.ExternalPlayers.setMpvPath(null) }, kind = com.lagradost.desktop.ui.fluent.ButtonKind.Subtle)
            com.lagradost.desktop.ui.fluent.Button(
                if (isWindows) "Choose mpv.exe…" else "Choose mpv…",
                { com.lagradost.desktop.ui.ExternalPlayerHints.chooseMpv() },
                icon = com.lagradost.desktop.ui.fluent.Icons.Folder,
            )
        }
    }
}

// ---- rows that are not upstream's -----------------------------------------------------------------------------------------------------------

/** The order of the extensions in search results and sources */
@Composable
private fun extensionPriorityPreference(): Preference.PreferenceItem.TextPreference {
    com.lagradost.desktop.net.ExtensionPriority.names // read: the row says what is on the list
    return Preference.PreferenceItem.TextPreference(
        title = "Extension priority",
        subtitle = com.lagradost.desktop.ui.extensionPrioritySummary(),
        onClick = { com.lagradost.desktop.ui.showExtensionPriorityDialog() },
        icon = painterResource(R.drawable.ic_baseline_filter_list_24),
    )
}

/**
 * Adult content of extensions: the app read this setting at start and in the extension sandbox, but no page offered it, so it could not be
 * turned on. Read at start: it applies after a restart.
 */
@Composable
private fun nsfwPreference(): Preference.PreferenceItem.SwitchPreference {
    val settings = rememberAppSettings()
    return Preference.PreferenceItem.SwitchPreference(
        preference = settings.provider.enableNsfwOnProviders,
        title = stringResource(R.string.enable_nsfw_on_providers),
        subtitle = stringResource(R.string.apply_on_restart),
        icon = painterResource(R.drawable.outline_18_up_rating_24),
    )
}

/** Cloudflare solvers: the pages the app opens to pass a Cloudflare check (see CloudflareGate) */
@Composable
private fun cloudflarePreference(): Preference.PreferenceItem.SwitchPreference {
    val settings = rememberAppSettings()
    return Preference.PreferenceItem.SwitchPreference(
        preference = settings.general.cloudflareSolvers,
        title = stringResource(R.string.cloudflare_solvers_title),
        subtitle = stringResource(R.string.cloudflare_solvers_des),
        icon = painterResource(R.drawable.baseline_network_ping_24),
    )
}

/** Settings > Network: ask public resolvers about names the system DNS refuses (see net/PublicDns) */
@Composable
private fun publicDnsPreference(): Preference.PreferenceItem.SwitchPreference {
    val settings = rememberAppSettings()
    return Preference.PreferenceItem.SwitchPreference(
        preference = settings.general.publicDnsFallback,
        title = stringResource(R.string.public_dns_fallback_title),
        subtitle = stringResource(R.string.public_dns_fallback_des),
        icon = painterResource(R.drawable.dns_24px),
    )
}

/** Subtitle encoding of Settings > Player: Automatic or the character set the subtitle files are read with (the phone's list, with Apply / Cancel) */
@Composable
private fun subtitleEncodingPreference(): Preference.PreferenceItem.TextPreference {
    SubtitleEncoding.version // read: the name changes when a set is applied
    return Preference.PreferenceItem.TextPreference(
        title = "Subtitle encoding",
        subtitle = SubtitleEncoding.label(),
        icon = painterResource(R.drawable.language_korean_latin_24px),
        onClick = { com.lagradost.desktop.ui.showSubtitleEncodingDialog() },
    )
}

/** Stable volume of Settings > Player: the same saved choice as the switch in the player's menu */
private fun stableVolumePreference(): Preference.PreferenceItem.SwitchPreference {
    val look = Appearance
    return Preference.PreferenceItem.SwitchPreference(
        preference = com.mihon.common.preference.StatePreferenceStore(look.stableVolumeState).field(get = { this }, set = { it }),
        title = "Stable volume",
        subtitle = "Keeps speech and effects at an even volume. Not with Hardware audio output.",
        onValueChanged = { v ->
            look.stableVolume = v
            look.save()
            com.lagradost.desktop.core.ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyDynamicRange() }
            true
        },
    )
}

/** The compressor of Settings > Player (upstream's "Dynamic Range Compressor"): the same saved choice as Dynamic range in the player's menu */
private fun dynamicRangePreference(): Preference.PreferenceItem.ListPreference<com.lagradost.desktop.ui.fluent.DynamicRange> {
    val look = Appearance
    return Preference.PreferenceItem.ListPreference(
        preference = com.mihon.common.preference.StatePreferenceStore(look.dynamicRangeState).field(get = { this }, set = { it }),
        entries = com.lagradost.desktop.ui.fluent.DynamicRange.entries.associateWith { it.label },
        title = "Dynamic range compressor",
        subtitleProvider = { v, e -> "${e[v]}: ${v.detail}" },
        onValueChanged = { v ->
            look.dynamicRange = v
            look.save()
            com.lagradost.desktop.core.ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyDynamicRange() }
            true
        },
    )
}

/** The audio decoder (SW / HW / HW+) of Settings > Player: the same saved choice as Audio output in the player's menu */
private fun audioDecoderPreference(): Preference.PreferenceItem.ListPreference<com.lagradost.desktop.ui.fluent.AudioDecoder> {
    val look = Appearance
    return Preference.PreferenceItem.ListPreference(
        preference = com.mihon.common.preference.StatePreferenceStore(look.audioDecoderState).field(get = { this }, set = { it }),
        entries = com.lagradost.desktop.ui.fluent.AudioDecoder.entries.associateWith { it.label },
        title = "Audio decoder",
        subtitleProvider = { v, e -> "${e[v]}: ${v.detail}" },
        onValueChanged = { v ->
            look.audioDecoder = v
            look.save()
            com.lagradost.desktop.core.ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyAudioDecoder() }
            true
        },
    )
}

/** More words a person may search for one account row (its own name is searched anyway) */
internal fun accountWords(title: String): String {
    val t = title.lowercase()
    return when {
        t == "mal" || "myanimelist" in t -> "myanimelist anime list tracker"
        "anilist" in t || "kitsu" in t || "simkl" in t -> "anime list tracker"
        "opensubtitles" in t || "subdl" in t -> "subtitles subtitle captions"
        "animeskip" in t -> "skip intro opening ending"
        else -> ""
    }
}

/**
 * Settings > Keyboard shortcuts: every shortcut of the player in its group, each with its keys to change (the same rows as the player's own
 * shortcuts window), then the keys that are always the same and the keys of the whole app.
 */
@Composable
internal fun shortcutGroups(): List<SettingGroup> {
    val keymap = com.lagradost.desktop.ui.screens.player.PlayerKeymap
    keymap.version.intValue
    val actions = com.lagradost.desktop.ui.screens.player.PlayerAction.entries
    val groups = com.lagradost.desktop.ui.screens.player.KeyGroup.entries.map { g ->
        group(g.title) {
            if (g.ordinal == 0) action {
                com.lagradost.desktop.ui.fluent.Button("Reset all", { com.lagradost.desktop.ui.screens.player.Shortcuts.stopRecording(); keymap.resetAll() }, icon = com.lagradost.desktop.ui.fluent.Icons.Refresh, height = 30.dp, enabled = !keymap.allDefault)
            }
            for (a in actions.filter { it.group == g }) {
                card(a.label, a.about, com.lagradost.desktop.ui.screens.player.Shortcuts.keywords(a)) { com.lagradost.desktop.ui.screens.player.KeyBindings(a) }
            }
        }
    }
    val fixed = group("Always the same in the player") {
        for ((keys, what) in com.lagradost.desktop.ui.screens.player.Shortcuts.fixed) card(what, keys, "shortcut key keyboard $keys")
    }
    val everywhere = group("Everywhere in the app") {
        for ((keys, what) in com.lagradost.desktop.ui.screens.player.Shortcuts.everywhere) card(what, keys, "shortcut key keyboard $keys")
    }
    return groups + fixed + everywhere
}
