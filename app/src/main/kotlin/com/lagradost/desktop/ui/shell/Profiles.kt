package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.ui.components.UiImageView
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.TouchLazyColumn
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.hairBorder
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.selectedEdge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val profileIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal var onMyPicturesReadForTest: (() -> Unit)? = null

/** How a profile's picture is drawn: a stock or own picture, an animated character, or a show icon */
enum class AvatarStyle(val label: String) { Picture("Picture"), Character("Character"), Animated("Animated"), Icon("Icon") }

/** [palette] is an index of [avatarBackgrounds], [character] the id of an [AnimatedAvatar] or [ProfileIcon] */
class ProfileLook(val style: AvatarStyle, val palette: Int, val character: String)

/** The look of each profile: one small preference string per profile */
object ProfileLooks {
    private var version by mutableIntStateOf(0)
    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)
    private fun key(keyIndex: Int) = "desktop_profile_look/$keyIndex"
    private const val LEGACY_DEFAULT = "Character|0|smile"
    private val cache = java.util.concurrent.ConcurrentHashMap<Pair<Int, Boolean>, Pair<String?, ProfileLook>>()

    /** What is saved for the profile; a profile with no choice yet gets a cool show icon by default */
    fun get(account: DataStoreHelper.Account): ProfileLook {
        version
        val raw = runCatching { prefs().getString(key(account.keyIndex), null) }.getOrNull()
        val hasCustom = account.customImage != null
        val cacheKey = account.keyIndex to hasCustom
        cache[cacheKey]?.let { (cachedRaw, cachedLook) ->
            if (cachedRaw == raw) return cachedLook
        }
        val parsed = parse(account.keyIndex, hasCustom, raw)
        cache[cacheKey] = raw to parsed
        return parsed
    }

    private fun parse(keyIndex: Int, hasCustom: Boolean, raw: String?): ProfileLook {
        if (raw != null && raw != LEGACY_DEFAULT) {
            val p = raw.split('|')
            val style = AvatarStyle.entries.firstOrNull { it.name == p.getOrNull(0) }
            val charId = p.getOrNull(2).orEmpty()
            if (style == AvatarStyle.Picture) {
                return ProfileLook(style, p.getOrNull(1)?.toIntOrNull() ?: 0, charId)
            }
            if (style == AvatarStyle.Icon || ProfileIconCatalog.find(charId) != null) {
                val icon = ProfileIconCatalog.find(charId) ?: ProfileIconCatalog.defaultFor(keyIndex)
                return ProfileLook(AvatarStyle.Icon, 0, icon.id)
            }
            val av = animatedAvatar(charId)
            if (av != null) {
                return ProfileLook(AvatarStyle.Animated, p.getOrNull(1)?.toIntOrNull() ?: av.bg, av.id)
            }
            val cool = ProfileIconCatalog.defaultFor(keyIndex)
            return ProfileLook(AvatarStyle.Icon, 0, cool.id)
        }
        // no choice yet: a picture of its own stays; otherwise the profile gets one of The Classics by default (Scarlet Chilleez for keyIndex 0)
        if (!hasCustom) {
            val cool = ProfileIconCatalog.defaultFor(keyIndex)
            return ProfileLook(AvatarStyle.Icon, 0, cool.id)
        }
        return ProfileLook(AvatarStyle.Picture, 0, "")
    }

    fun set(keyIndex: Int, look: ProfileLook) {
        val raw = "${look.style.name}|${look.palette}|${look.character}"
        runCatching { prefs().edit().putString(key(keyIndex), if (raw == LEGACY_DEFAULT) "$raw|chosen" else raw).apply() }
        cache.keys.removeIf { it.first == keyIndex }
        version++
    }

    /** Forgets the look of a deleted profile (a new profile that gets the same number must not inherit it) */
    fun remove(keyIndex: Int) {
        runCatching { prefs().edit().remove(key(keyIndex)).apply() }
        cache.keys.removeIf { it.first == keyIndex }
        version++
    }
}

/**
 * The profile the app opens with, without asking "Who is watching?" (null: the picker is shown when there are several profiles, as before).
 * Any profile can be it, the default one too; it is chosen in the Edit profile window.
 */
object StartProfile {
    private const val KEY = "desktop_start_profile"
    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)

    fun get(): Int? = runCatching { prefs().getInt(KEY, -1) }.getOrDefault(-1).takeIf { it >= 0 }

    fun set(keyIndex: Int?) {
        runCatching { prefs().edit().apply { if (keyIndex == null) remove(KEY) else putInt(KEY, keyIndex) }.apply() }
        version++
    }

    private var version by mutableIntStateOf(0)

    /** Read in a composable: the tile of the profile says "Opens at start" and follows a change */
    fun isStart(keyIndex: Int): Boolean { version; return get() == keyIndex }
}

/**
 * Asks, then deletes [account] with everything kept for it: library, watch history, resume points, its sign-ins, its look and its own picture.
 * Any profile can be deleted, the built-in Default one too, as long as another profile is left to open. A profile with a PIN asks for the PIN first: a child must
 * not be able to remove an adult's profile.
 */
fun confirmDeleteProfile(account: DataStoreHelper.Account, onDeleted: () -> Unit = {}) {
    val ctx = DesktopBootstrap.activity
    if (!canDeleteProfiles()) return
    val ask = {
        Overlays.message(
            "Delete \"${account.name}\"?",
            "This removes the profile with its library, watch history, resume points, sign-ins and picture. It cannot be undone." +
                if (account.keyIndex == DataStoreHelper.selectedKeyIndex) "\n\nYou are using this profile now: the app switches to another profile." else "",
            primary = "Delete profile",
            onPrimary = { deleteProfile(account, onDeleted) },
            close = "Cancel",
        )
    }
    if (account.lockPin != null) {
        com.lagradost.cloudstream3.ui.account.AccountHelper.showPinInputDialog(ctx, account.lockPin, false) { pin -> if (pin != null) ask() }
    } else ask()
}

/** A profile can be deleted when there is another one to open (the last profile stays) */
fun canDeleteProfiles(): Boolean = runCatching { DataStoreHelper.getAccounts(DesktopBootstrap.activity).size }.getOrDefault(0) > 1

internal fun deleteProfilePictures(keyIndex: Int) {
    runCatching {
        java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "files")
            .listFiles { f -> f.name.startsWith("profile-$keyIndex-") }?.forEach { it.delete() }
    }
}

private fun deleteProfile(account: DataStoreHelper.Account, onDeleted: () -> Unit) {
    val ctx = DesktopBootstrap.activity
    com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.account.AccountViewModel>().handleAccountDelete(account, ctx)
    ProfileLooks.remove(account.keyIndex)
    if (StartProfile.get() == account.keyIndex) StartProfile.set(null)
    // the picture copied into the data folder for this profile only
    val keyIndex = account.keyIndex
    profileIoScope.launch { deleteProfilePictures(keyIndex) }
    onDeleted()
}

private sealed interface IconLoadState {
    data object Loading : IconLoadState
    data class Loaded(val bitmap: ImageBitmap) : IconLoadState
    data object Missing : IconLoadState
}

/** A profile's picture: its own or stock picture, an animated character, or a show icon */
@Composable
fun ProfileAvatar(
    account: DataStoreHelper.Account?,
    size: Dp,
    modifier: Modifier = Modifier,
    look: ProfileLook? = null,
    animated: Boolean = true,
    playing: Boolean = false,
    shape: androidx.compose.ui.graphics.Shape = CircleShape,
) {
    val c = Fluent.colors
    val l = look ?: account?.let { ProfileLooks.get(it) } ?: ProfileLook(AvatarStyle.Icon, 0, ProfileIconCatalog.defaultFor(0).id)
    Box(modifier.size(size).clip(shape), contentAlignment = Alignment.Center) {
        when {
            l.style == AvatarStyle.Picture && account != null -> {
                Box(Modifier.size(size).background(c.control)) { UiImageView(account.image, account.name, Modifier.size(size)) }
            }
            l.style == AvatarStyle.Icon || ProfileIconCatalog.find(l.character) != null -> {
                val iconId = l.character.ifBlank { ProfileIconCatalog.defaultFor(account?.keyIndex ?: 0).id }
                val initialIconState = ProfileIconLoader.cached(iconId)?.let { IconLoadState.Loaded(it) }
                    ?: if (ProfileIconLoader.isMissing(iconId)) IconLoadState.Missing else IconLoadState.Loading
                var iconState by remember(iconId) { mutableStateOf(initialIconState) }
                LaunchedEffect(iconId) {
                    if (iconState is IconLoadState.Loading) {
                        val bmp = ProfileIconLoader.loadAsync(iconId)
                        iconState = if (bmp != null) IconLoadState.Loaded(bmp) else IconLoadState.Missing
                    }
                }
                when (val state = iconState) {
                    is IconLoadState.Loaded -> {
                        androidx.compose.foundation.Image(
                            bitmap = state.bitmap,
                            contentDescription = account?.name ?: iconId,
                            modifier = Modifier.size(size),
                            contentScale = ContentScale.Crop,
                        )
                    }
                    is IconLoadState.Loading -> {
                        Box(Modifier.size(size).background(c.control))
                    }
                    is IconLoadState.Missing -> {
                        val av = animatedAvatar(iconId) ?: defaultAnimatedAvatar(account?.keyIndex ?: 0)
                        AnimatedAvatarView(
                            id = av.id,
                            size = size,
                            background = avatarBackgrounds[l.palette.coerceIn(0, avatarBackgrounds.lastIndex)],
                            animated = animated,
                            playing = playing,
                            seed = account?.keyIndex ?: av.id.hashCode(),
                        )
                    }
                }
            }
            else -> {
                val charId = l.character.ifBlank { defaultAnimatedAvatar(account?.keyIndex ?: 0).id }
                val av = animatedAvatar(charId) ?: defaultAnimatedAvatar(account?.keyIndex ?: 0)
                AnimatedAvatarView(
                    id = av.id,
                    size = size,
                    background = avatarBackgrounds[l.palette.coerceIn(0, avatarBackgrounds.lastIndex)],
                    animated = animated,
                    playing = playing,
                    seed = account?.keyIndex ?: av.id.hashCode(),
                )
            }
        }
    }
}

// ------------------------------------------------------------------------------------------ editing

/** The values being edited in the profile window */
internal class ProfileDraft(val account: DataStoreHelper.Account) {
    private val look = ProfileLooks.get(account)
    var name by mutableStateOf(account.name)
    var style by mutableStateOf(look.style)
    var palette by mutableIntStateOf(look.palette)
    var character by mutableStateOf(look.character.ifBlank { ProfileIconCatalog.defaultFor(account.keyIndex).id })
    var custom by mutableStateOf(account.customImage)
    var index by mutableIntStateOf(account.defaultImageIndex)
    var startHere by mutableStateOf(StartProfile.get() == account.keyIndex)
    var pin by mutableStateOf(account.lockPin)
    var kids by mutableStateOf(com.lagradost.desktop.core.Kids.isKids(account.keyIndex))
    val allowed = androidx.compose.runtime.mutableStateListOf<String>().also { it.addAll(com.lagradost.desktop.core.Kids.allowed(account.keyIndex)) }
    fun asLook() = ProfileLook(style, palette, character)
}

/** The kids switch of the profile window and, when on, the sources the profile may use; changing it on a kids profile needs a grown-up's PIN */
@Composable
private fun KidsCard(draft: ProfileDraft) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(FluentShapes.card)
    Column(Modifier.fillMaxWidth().background(c.card, shape).hairBorder(c.stroke, shape).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FText("Kids profile")
                FText("Only the sources you tick below, never adult ones. Settings and Extensions ask for a grown-up's PIN: lock your own profile with one.", style = Fluent.type.caption, color = c.textSecondary, maxLines = 3)
            }
            com.lagradost.desktop.ui.fluent.ToggleSwitch(draft.kids, { on -> com.lagradost.desktop.core.Kids.guard { draft.kids = on } })
        }
        if (draft.kids) {
            val sources = remember {
                com.lagradost.cloudstream3.APIHolder.apis.filter { com.lagradost.cloudstream3.TvType.NSFW !in it.supportedTypes }.map { it.name }.distinct().sortedBy { it.lowercase() }
            }
            if (sources.isEmpty()) FText("No sources yet: install extensions first.", style = Fluent.type.caption, color = c.textTertiary)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (name in sources) {
                    val on = name in draft.allowed
                    Button(name, { com.lagradost.desktop.core.Kids.guard { if (on) draft.allowed.remove(name) else draft.allowed.add(name) } },
                        kind = if (on) ButtonKind.Accent else ButtonKind.Standard, icon = if (on) Icons.Accept else null, height = 28.dp)
                }
            }
        }
    }
}

/** Saves a changed profile without switching to it */
fun updateProfile(updated: DataStoreHelper.Account) {
    val ctx = DesktopBootstrap.activity
    val list = runCatching { DataStoreHelper.getAccounts(ctx) }.getOrDefault(emptyList()).toMutableList()
    val i = list.indexOfFirst { it.keyIndex == updated.keyIndex }
    if (i >= 0) list[i] = updated else list.add(updated)
    DataStoreHelper.accounts = list.toTypedArray()
    if (updated.keyIndex == DataStoreHelper.selectedKeyIndex) {
        com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.home.HomeViewModel>().currentAccount.postValue(updated)
    }
}

/** Shows the OS file picker on the AWT EDT; returns the chosen file (without copying or touching disk) or null when cancelled */
private fun chooseProfilePictureFile(): java.io.File? {
    val dialog = java.awt.FileDialog(com.lagradost.desktop.ui.DesktopUiHost.window, "Choose a picture", java.awt.FileDialog.LOAD)
    dialog.setFilenameFilter { _, n -> n.lowercase().substringAfterLast('.') in PICTURE_TYPES }
    dialog.isVisible = true
    return dialog.file?.let { java.io.File(dialog.directory, it) }
}

private val PICTURE_TYPES = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif")

/** The folder for the viewer's own pictures */
private fun picturesFolder(): java.io.File = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "avatars").also { it.mkdirs() }

internal fun myPictures(): List<java.io.File> {
    onMyPicturesReadForTest?.invoke()
    return picturesFolder().listFiles { f -> f.isFile && f.extension.lowercase() in PICTURE_TYPES }?.sortedBy { it.name.lowercase() }.orEmpty()
}

/** Shows the multi-select OS file picker on the AWT EDT and returns the chosen files */
private fun chooseMyPictureFiles(): List<java.io.File> {
    val dialog = java.awt.FileDialog(com.lagradost.desktop.ui.DesktopUiHost.window, "Choose pictures", java.awt.FileDialog.LOAD)
    dialog.isMultipleMode = true
    dialog.setFilenameFilter { _, n -> n.lowercase().substringAfterLast('.') in PICTURE_TYPES }
    dialog.isVisible = true
    return dialog.files.orEmpty().toList()
}

/** Copies chosen pictures into [picturesFolder] (run on [Dispatchers.IO]) */
internal fun copyToMyPictures(files: List<java.io.File>): Int {
    var added = 0
    for (file in files) {
        if (!file.isFile || file.extension.lowercase() !in PICTURE_TYPES) continue
        val target = java.io.File(picturesFolder(), file.name)
        if (target.exists()) continue
        runCatching { file.copyTo(target); added++ }
    }
    return added
}

/** [file] copied into the data folder as the picture of this profile (run on [Dispatchers.IO]) */
// [keep] = the picture the saved profile still uses: removing it before Save would leave a cancelled edit with no picture
internal fun copyProfilePicture(keyIndex: Int, file: java.io.File, keep: String?): String {
    return runCatching {
        val dir = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "files").also { it.mkdirs() }
        val copy = java.io.File(dir, "profile-$keyIndex-${System.currentTimeMillis()}." + file.extension.lowercase().ifBlank { "png" })
        file.copyTo(copy, overwrite = true)
        dir.listFiles { f -> f.name.startsWith("profile-$keyIndex-") && f != copy && f.absolutePath != keep }?.forEach { it.delete() }
        copy.absolutePath
    }.getOrElse { file.absolutePath }
}

/** After Save: the copies of pictures this profile no longer uses (run on [Dispatchers.IO]) */
internal fun removeOldProfilePictures(keyIndex: Int, inUse: String?) {
    runCatching {
        val dir = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "files")
        dir.listFiles { f -> f.name.startsWith("profile-$keyIndex-") && f.absolutePath != inUse }?.forEach { it.delete() }
    }
}

/** The "Edit profile" window: name, show icon, animated character, or custom picture. */
fun showProfileEditor(account: DataStoreHelper.Account, onSaved: () -> Unit = {}) {
    // a locked profile that is not unlocked yet (still behind the lock cover, or not the open one) is only edited with its PIN
    val pin = account.lockPin
    if (pin != null && (PinLock.covered || account.keyIndex != DataStoreHelper.selectedKeyIndex)) {
        PinLock.ask("PIN for ${account.name}", pin) { if (it != null) openProfileEditor(account, onSaved) }
    } else openProfileEditor(account, onSaved)
}

private fun openProfileEditor(account: DataStoreHelper.Account, onSaved: () -> Unit) {
    val draft = ProfileDraft(account)
    Overlays.show(
        Overlays.Dialog(
            title = "Edit profile", primary = "Save", close = "Cancel", width = 740.dp,
            // the icon search in the body takes Enter: it saved and closed the whole editor before an icon could be picked
            enterPresses = false,
            // every profile can be deleted from here, after a confirmation, while another one is left
            secondary = if (canDeleteProfiles()) "Delete profile" else null,
            onSecondary = { confirmDeleteProfile(account, onSaved) },
            primaryEnabled = { draft.name.isNotBlank() },
            onPrimary = {
                val updated = account.copy(name = draft.name.trim(), customImage = draft.custom, defaultImageIndex = draft.index, lockPin = draft.pin)
                updateProfile(updated)
                if (updated.keyIndex == DataStoreHelper.selectedKeyIndex && updated.lockPin == null) PinLock.covered = false
                val cleanupKey = account.keyIndex
                val keepImage = updated.customImage
                profileIoScope.launch { removeOldProfilePictures(cleanupKey, keepImage) }
                ProfileLooks.set(account.keyIndex, draft.asLook())
                if (draft.startHere) StartProfile.set(account.keyIndex) else if (StartProfile.get() == account.keyIndex) StartProfile.set(null)
                val kidsBefore = com.lagradost.desktop.core.Kids.isKids(account.keyIndex) to com.lagradost.desktop.core.Kids.allowed(account.keyIndex)
                if (kidsBefore != (draft.kids to draft.allowed.toSet())) {
                    com.lagradost.desktop.core.Kids.set(account.keyIndex, draft.kids, draft.allowed.toSet())
                    // Home and search follow the new list at once
                    if (account.keyIndex == DataStoreHelper.selectedKeyIndex) com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.home.HomeViewModel>().loadAndCancel(DataStoreHelper.currentHomePage, true)
                }
                onSaved()
            },
        ) {
            ProfileEditorBody(account, draft)
        },
    )
}

internal fun avatarGridColumns(availableWidth: Dp, itemSize: Dp, spacing: Dp): Int {
    if (availableWidth <= itemSize) return 1
    return ((availableWidth + spacing) / (itemSize + spacing)).toInt().coerceAtLeast(1)
}

@Composable
private fun ProfileIconTile(icon: ProfileIcon, tileSize: Dp, draft: ProfileDraft) {
    val c = Fluent.colors
    val on by remember(icon.id, draft) {
        androidx.compose.runtime.derivedStateOf { draft.style == AvatarStyle.Icon && draft.custom == null && draft.character == icon.id }
    }
    val look = remember(icon.id) { ProfileLook(AvatarStyle.Icon, 0, icon.id) }
    Tooltip("${icon.name} (${icon.category})") {
        Box(
            Modifier.size(tileSize).clip(CircleShape)
                .border(if (on) 3.dp else Dp.Hairline, if (on) c.selectedEdge else c.stroke, CircleShape)
                .fluentClickable(rememberInteraction(), true, CircleShape, Role.RadioButton) {
                    draft.style = AvatarStyle.Icon
                    draft.character = icon.id
                    draft.custom = null
                },
        ) {
            ProfileAvatar(null, tileSize, look = look)
        }
    }
}

@Composable
private fun AnimatedAvatarTile(av: AnimatedAvatar, tooltip: String, draft: ProfileDraft) {
    val c = Fluent.colors
    val on by remember(av.id, draft) {
        androidx.compose.runtime.derivedStateOf { draft.style == AvatarStyle.Animated && draft.custom == null && draft.character == av.id }
    }
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val palette = if (on) draft.palette else av.bg
    val look = remember(av.id, palette) { ProfileLook(AvatarStyle.Animated, palette, av.id) }
    Tooltip(tooltip) {
        Box(
            Modifier.size(58.dp).clip(CircleShape)
                .border(if (on) 3.dp else Dp.Hairline, if (on) c.selectedEdge else c.stroke, CircleShape)
                .fluentClickable(source, true, CircleShape, Role.RadioButton) {
                    draft.style = AvatarStyle.Animated
                    draft.character = av.id
                    draft.palette = av.bg
                    draft.custom = null
                },
        ) {
            ProfileAvatar(null, 58.dp, look = look, animated = false, playing = hovered)
        }
    }
}

@Composable
internal fun ProfileEditorBody(
    account: DataStoreHelper.Account,
    draft: ProfileDraft,
    initialCategory: String = "🔥 Popular",
) {
    val c = Fluent.colors
    val scope = rememberCoroutineScope()
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember(initialCategory) { mutableStateOf(initialCategory) }
    var picturesVersion by remember { mutableIntStateOf(0) }
    var pickedMine by remember { mutableStateOf<String?>(null) }
    var activeCopyId by remember { mutableIntStateOf(0) }
    var mine by remember { mutableStateOf<List<java.io.File>>(emptyList()) }

    LaunchedEffect(picturesVersion, selectedCategory) {
        mine = if (selectedCategory == "📁 My Pictures") {
            withContext(Dispatchers.IO) { myPictures() }
        } else {
            emptyList()
        }
    }

    val categories = remember {
        listOf("🔥 Popular", "All Shows (${ProfileIconCatalog.all.size})") +
            ProfileIconCatalog.categories +
            listOf("🎬 Animated Clips", "🖼️ Stock Pictures", "📁 My Pictures")
    }
    val lockable = draft.pin != null || remember { PinLock.canLock(account) }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols58 = avatarGridColumns(maxWidth, 58.dp, 10.dp)
        val cols62 = avatarGridColumns(maxWidth, 62.dp, 12.dp)

        val q = searchQuery.trim().lowercase()
        val matchingIcons = remember(q) {
            if (q.isEmpty()) emptyList()
            else ProfileIconCatalog.all.filter { it.name.lowercase().contains(q) || it.category.lowercase().contains(q) }
        }
        val matchingAnimated = remember(q) {
            if (q.isEmpty()) emptyList()
            else animatedAvatars.filter { it.label.lowercase().contains(q) || it.group.lowercase().contains(q) }
        }
        val searchIconRows = remember(matchingIcons, cols58) { matchingIcons.chunked(cols58) }
        val searchAnimatedRows = remember(matchingAnimated, cols58) { matchingAnimated.chunked(cols58) }

        val popularRows = remember(cols62) { ProfileIconCatalog.coolDefaults.chunked(cols62) }
        val animatedGroupRows = remember(cols58) {
            animatedAvatarGroups.map { group -> group to animatedAvatars.filter { it.group == group }.chunked(cols58) }
        }
        val mineRows = remember(mine, cols58) { mine.chunked(cols58) }
        val categoryIcons = remember(selectedCategory) {
            when {
                selectedCategory.startsWith("All Shows") -> ProfileIconCatalog.all
                selectedCategory in ProfileIconCatalog.categories -> ProfileIconCatalog.all.filter { it.category == selectedCategory }
                else -> emptyList()
            }
        }
        val categoryRows = remember(categoryIcons, cols58) { categoryIcons.chunked(cols58) }

        TouchLazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Top Header Card with Preview Avatar & Name
            item(key = "header") {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 6.dp)
                        .background(c.card, RoundedCornerShape(FluentShapes.card))
                        .hairBorder(c.stroke, RoundedCornerShape(FluentShapes.card))
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(88.dp).clip(CircleShape).border(2.5.dp, c.selectedEdge, CircleShape)) {
                        ProfileAvatar(
                            account.copy(name = draft.name.ifBlank { account.name }, customImage = draft.custom, defaultImageIndex = draft.index),
                            88.dp,
                            look = draft.asLook(),
                            playing = true,
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextBox(draft.name, { draft.name = it.take(24) }, Modifier.fillMaxWidth(), placeholder = "Profile name", leadingIcon = Icons.Person)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            val selectedInfo = when {
                                draft.custom != null -> "Custom uploaded picture"
                                draft.style == AvatarStyle.Icon -> ProfileIconCatalog.find(draft.character)?.let { "${it.name} • ${it.category}" } ?: "Show Icon"
                                draft.style == AvatarStyle.Animated -> animatedAvatar(draft.character)?.let { "${it.label} • Animated" } ?: "Animated"
                                else -> "Stock Picture #${draft.index + 1}"
                            }
                            FText(selectedInfo, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button("Upload…", {
                                    val chosen = chooseProfilePictureFile() ?: return@Button
                                    val reqId = ++activeCopyId
                                    scope.launch {
                                        val copied = withContext(Dispatchers.IO) {
                                            if (chosen.isFile) copyProfilePicture(account.keyIndex, chosen, account.customImage) else null
                                        }
                                        if (copied != null && activeCopyId == reqId) {
                                            draft.custom = copied
                                            draft.style = AvatarStyle.Picture
                                        }
                                    }
                                }, kind = ButtonKind.Subtle, icon = Icons.Folder, height = 28.dp)
                                if (draft.custom != null || draft.style != AvatarStyle.Icon || draft.character != ProfileIconCatalog.defaultFor(account.keyIndex).id) {
                                    Button("Reset", {
                                        val def = ProfileIconCatalog.defaultFor(account.keyIndex)
                                        draft.style = AvatarStyle.Icon
                                        draft.character = def.id
                                        draft.custom = null
                                    }, kind = ButtonKind.Subtle, height = 28.dp)
                                }
                            }
                        }
                    }
                }
            }

            // which profile the app opens with
            item(key = "start-profile") {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 6.dp)
                        .background(c.card, RoundedCornerShape(FluentShapes.card))
                        .hairBorder(c.stroke, RoundedCornerShape(FluentShapes.card))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        FText("Open the app with this profile")
                        FText("Skips the profile picker at start", style = Fluent.type.caption, color = c.textSecondary)
                    }
                    com.lagradost.desktop.ui.fluent.ToggleSwitch(draft.startHere, { draft.startHere = it })
                }
            }

            // the PIN lock: any profile, the only one too (a forgotten PIN: the lock screen's Profiles button adds a new profile)
            item(key = "pin-lock") {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 6.dp)
                        .background(c.card, RoundedCornerShape(FluentShapes.card))
                        .hairBorder(c.stroke, RoundedCornerShape(FluentShapes.card))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        FText("Lock with a PIN")
                        FText(if (lockable) "Asks for a 4 digit PIN to open this profile" else "Keep one profile without a PIN", style = Fluent.type.caption, color = c.textSecondary)
                    }
                    com.lagradost.desktop.ui.fluent.ToggleSwitch(draft.pin != null, { on ->
                        val old = draft.pin
                        if (on) PinLock.ask("Set a PIN", null) { pin -> if (pin != null) draft.pin = pin }
                        else if (old != null) PinLock.ask("Enter the PIN", old) { pin -> if (pin != null) draft.pin = null }
                    }, enabled = lockable)
                }
            }

            item(key = "kids-card") {
                Box(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                    KidsCard(draft)
                }
            }

            // Search Bar
            item(key = "search-bar") {
                Box(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                    TextBox(
                        searchQuery,
                        { searchQuery = it },
                        Modifier.fillMaxWidth(),
                        placeholder = "Search icons or characters (e.g. Luffy, Jinx, Eleven)...",
                        leadingIcon = Icons.Search,
                    )
                }
            }

            // Category Chips Row (hidden when searching)
            if (searchQuery.isBlank()) {
                item(key = "category-chips") {
                    Box(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                        // a mouse cannot scroll a plain row sideways: buttons at both ends move it, and it can be held and dragged
                        com.lagradost.desktop.ui.fluent.ArrowScrollRow {
                            for (cat in categories) {
                                val active = selectedCategory == cat
                                val interaction = rememberInteraction()
                                Box(
                                    Modifier.clip(FluentShapes.pill)
                                        .background(if (active) c.controlHover else c.control, FluentShapes.pill)
                                        .hairBorder(if (active) c.selectedEdge else c.stroke, FluentShapes.pill)
                                        .fluentClickable(interaction, true, FluentShapes.pill, Role.Tab) { selectedCategory = cat }
                                        .padding(horizontal = 14.dp, vertical = 6.dp),
                                ) {
                                    FText(
                                        cat,
                                        style = Fluent.type.bodyStrong,
                                        color = if (active) c.text else c.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Content Section based on Search Query or Selected Category
            if (searchQuery.isNotBlank()) {
                item(key = "search-summary") {
                    FText("Found ${matchingIcons.size + matchingAnimated.size} results for \"$searchQuery\"", style = Fluent.type.bodyStrong, color = c.textSecondary, modifier = Modifier.padding(bottom = 6.dp))
                }

                if (searchIconRows.isNotEmpty()) {
                    items(searchIconRows, key = { row -> "search-icon-row-${row.first().id}" }) { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            for (icon in row) {
                                key(icon.id) { ProfileIconTile(icon, 58.dp, draft) }
                            }
                        }
                    }
                }

                if (searchAnimatedRows.isNotEmpty()) {
                    item(key = "search-animated-header") {
                        FText("Animated Matches", style = Fluent.type.bodyStrong, color = c.textSecondary, modifier = Modifier.padding(top = 6.dp, bottom = 6.dp))
                    }
                    items(searchAnimatedRows, key = { row -> "search-anim-row-${row.first().id}" }) { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            for (av in row) {
                                key(av.id) { AnimatedAvatarTile(av, "${av.label} (${av.group})", draft) }
                            }
                        }
                    }
                }

                if (matchingIcons.isEmpty() && matchingAnimated.isEmpty()) {
                    item(key = "search-empty") {
                        FText("No icons match your search.", style = Fluent.type.body, color = c.textSecondary)
                    }
                }
            } else {
                when (selectedCategory) {
                    "🔥 Popular" -> {
                        item(key = "popular-header") {
                            FText("Handpicked Cool & Popular Characters", style = Fluent.type.bodyStrong, color = c.textSecondary, modifier = Modifier.padding(bottom = 6.dp))
                        }
                        items(popularRows, key = { row -> "popular-row-${row.first().id}" }) { row ->
                            Row(Modifier.fillMaxWidth().padding(bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                for (icon in row) {
                                    key(icon.id) { ProfileIconTile(icon, 62.dp, draft) }
                                }
                            }
                        }
                    }

                    "🎬 Animated Clips" -> {
                        for ((groupIdx, pair) in animatedGroupRows.withIndex()) {
                            val (group, rows) = pair
                            item(key = "anim-group-$group") {
                                FText(
                                    group,
                                    style = Fluent.type.bodyStrong,
                                    color = c.textSecondary,
                                    modifier = Modifier.padding(top = if (groupIdx > 0) 6.dp else 0.dp, bottom = 6.dp),
                                )
                            }
                            items(rows, key = { row -> "anim-row-$group-${row.first().id}" }) { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    for (av in row) {
                                        key(av.id) { AnimatedAvatarTile(av, av.label, draft) }
                                    }
                                }
                            }
                        }
                        if (draft.style == AvatarStyle.Animated) {
                            item(key = "anim-bg-header") {
                                FText("Character Background Color", style = Fluent.type.bodyStrong, color = c.textSecondary, modifier = Modifier.padding(top = 6.dp, bottom = 6.dp))
                            }
                            item(key = "anim-bg-row") {
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    avatarBackgrounds.forEachIndexed { i, col ->
                                        val on = draft.palette == i
                                        Box(
                                            Modifier.size(32.dp).clip(CircleShape).background(col, CircleShape)
                                                .border(if (on) 2.5.dp else 0.dp, if (on) Color.White else Color.Transparent, CircleShape)
                                                .fluentClickable(rememberInteraction(), true, CircleShape, Role.RadioButton) { draft.palette = i },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    "🖼️ Stock Pictures" -> {
                        item(key = "stock-header") {
                            FText("CloudStream Classic Avatars", style = Fluent.type.bodyStrong, color = c.textSecondary, modifier = Modifier.padding(bottom = 6.dp))
                        }
                        item(key = "stock-row") {
                            com.lagradost.desktop.ui.fluent.ArrowScrollRow(spacing = 12.dp) {
                                DataStoreHelper.profileImages.forEachIndexed { i, res ->
                                    val on = draft.style == AvatarStyle.Picture && draft.custom == null && draft.index == i
                                    Box(
                                        Modifier.size(58.dp).clip(CircleShape).border(if (on) 3.dp else Dp.Hairline, if (on) c.selectedEdge else c.stroke, CircleShape)
                                            .fluentClickable(rememberInteraction(), true, CircleShape, Role.RadioButton) { draft.custom = null; draft.index = i; draft.style = AvatarStyle.Picture },
                                    ) { UiImageView(com.lagradost.cloudstream3.utils.UiImage.Drawable(res), "", Modifier.size(58.dp)) }
                                }
                            }
                        }
                    }

                    "📁 My Pictures" -> {
                        item(key = "my-pictures-header") {
                            Row(Modifier.padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                FText("Custom Images Folder", style = Fluent.type.bodyStrong, color = c.textSecondary)
                                Button("Add pictures…", {
                                    val chosen = chooseMyPictureFiles()
                                    if (chosen.isNotEmpty()) {
                                        scope.launch {
                                            val added = withContext(Dispatchers.IO) { copyToMyPictures(chosen) }
                                            if (added > 0) picturesVersion++
                                        }
                                    }
                                }, kind = ButtonKind.Subtle, icon = Icons.Add, height = 28.dp)
                                Button("Open folder", {
                                    scope.launch(Dispatchers.IO) { com.lagradost.desktop.DesktopPlatform.openFile(picturesFolder()) }
                                }, kind = ButtonKind.Subtle, icon = Icons.Folder, height = 28.dp)
                            }
                        }
                        if (mineRows.isEmpty()) {
                            item(key = "my-pictures-empty") {
                                FText("Add pictures (PNG, JPG, WebP, GIF), or put them in the avatars folder: they will appear here.", style = Fluent.type.caption, color = c.textSecondary)
                            }
                        } else {
                            items(mineRows, key = { row -> "my-pic-row-${row.first().name}" }) { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    for (f in row) {
                                        key(f.name) {
                                            val on = draft.style == AvatarStyle.Picture && draft.custom != null && pickedMine == f.name
                                            Tooltip(f.nameWithoutExtension) {
                                                Box(
                                                    Modifier.size(58.dp).clip(CircleShape).border(if (on) 3.dp else Dp.Hairline, if (on) c.selectedEdge else c.stroke, CircleShape)
                                                        .fluentClickable(rememberInteraction(), true, CircleShape, Role.RadioButton) {
                                                            val selectedFile = f
                                                            pickedMine = selectedFile.name
                                                            val reqId = ++activeCopyId
                                                            scope.launch {
                                                                val copied = withContext(Dispatchers.IO) {
                                                                    copyProfilePicture(account.keyIndex, selectedFile, account.customImage)
                                                                }
                                                                if (activeCopyId == reqId) {
                                                                    draft.custom = copied
                                                                    draft.style = AvatarStyle.Picture
                                                                }
                                                            }
                                                        },
                                                ) { UiImageView(com.lagradost.cloudstream3.utils.UiImage.Image(f.absolutePath), f.nameWithoutExtension, Modifier.size(58.dp)) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        // Specific Category or All Shows
                        item(key = "cat-header-$selectedCategory") {
                            FText("${selectedCategory.replace(Regex(""" \(\d+\)"""), "")} (${categoryIcons.size} icons)", style = Fluent.type.bodyStrong, color = c.textSecondary, modifier = Modifier.padding(bottom = 6.dp))
                        }
                        items(categoryRows, key = { row -> "cat-row-$selectedCategory-${row.first().id}" }) { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                for (icon in row) {
                                    key(icon.id) { ProfileIconTile(icon, 58.dp, draft) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
