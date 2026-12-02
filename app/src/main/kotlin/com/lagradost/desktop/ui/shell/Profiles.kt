package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.hairBorder
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.selectedEdge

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

    /** What is saved for the profile; a profile with no choice yet gets a cool show icon by default */
    fun get(account: DataStoreHelper.Account): ProfileLook {
        version
        val raw = runCatching { prefs().getString(key(account.keyIndex), null) }.getOrNull()
        if (raw != null && raw != LEGACY_DEFAULT) {
            val p = raw.split('|')
            val style = AvatarStyle.entries.firstOrNull { it.name == p.getOrNull(0) }
            val charId = p.getOrNull(2).orEmpty()
            if (style == AvatarStyle.Picture) {
                return ProfileLook(style, p.getOrNull(1)?.toIntOrNull() ?: 0, charId)
            }
            if (style == AvatarStyle.Icon || ProfileIconCatalog.find(charId) != null) {
                val icon = ProfileIconCatalog.find(charId) ?: ProfileIconCatalog.defaultFor(account.keyIndex)
                return ProfileLook(AvatarStyle.Icon, 0, icon.id)
            }
            val av = animatedAvatar(charId)
            if (av != null) {
                return ProfileLook(AvatarStyle.Animated, p.getOrNull(1)?.toIntOrNull() ?: av.bg, av.id)
            }
            val cool = ProfileIconCatalog.defaultFor(account.keyIndex)
            return ProfileLook(AvatarStyle.Icon, 0, cool.id)
        }
        // no choice yet: a picture of its own stays; otherwise the profile gets one of The Classics by default (Scarlet Chilleez for keyIndex 0)
        if (account.customImage == null) {
            val cool = ProfileIconCatalog.defaultFor(account.keyIndex)
            return ProfileLook(AvatarStyle.Icon, 0, cool.id)
        }
        return ProfileLook(AvatarStyle.Picture, 0, "")
    }

    fun set(keyIndex: Int, look: ProfileLook) {
        val raw = "${look.style.name}|${look.palette}|${look.character}"
        runCatching { prefs().edit().putString(key(keyIndex), if (raw == LEGACY_DEFAULT) "$raw|chosen" else raw).apply() }
        version++
    }

    /** Forgets the look of a deleted profile (a new profile that gets the same number must not inherit it) */
    fun remove(keyIndex: Int) {
        runCatching { prefs().edit().remove(key(keyIndex)).apply() }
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

private fun deleteProfile(account: DataStoreHelper.Account, onDeleted: () -> Unit) {
    val ctx = DesktopBootstrap.activity
    com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.account.AccountViewModel>().handleAccountDelete(account, ctx)
    ProfileLooks.remove(account.keyIndex)
    if (StartProfile.get() == account.keyIndex) StartProfile.set(null)
    // the picture copied into the data folder for this profile only
    runCatching {
        java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "files")
            .listFiles { f -> f.name.startsWith("profile-${account.keyIndex}-") }?.forEach { it.delete() }
    }
    onDeleted()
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
                val bmp = ProfileIconLoader.load(iconId)
                if (bmp != null) {
                    androidx.compose.foundation.Image(
                        bitmap = bmp,
                        contentDescription = account?.name ?: iconId,
                        modifier = Modifier.size(size),
                        contentScale = ContentScale.Crop,
                    )
                } else {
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
private class ProfileDraft(val account: DataStoreHelper.Account) {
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

/** A picture chosen in the Windows file dialog, copied into the data folder for this profile; null when cancelled */
private fun pickProfilePicture(keyIndex: Int, keep: String?): String? {
    val dialog = java.awt.FileDialog(com.lagradost.desktop.ui.DesktopUiHost.window, "Choose a picture", java.awt.FileDialog.LOAD)
    dialog.setFilenameFilter { _, n -> n.lowercase().substringAfterLast('.') in setOf("png", "jpg", "jpeg", "webp", "bmp", "gif") }
    dialog.isVisible = true
    val file = dialog.file?.let { java.io.File(dialog.directory, it) }?.takeIf { it.isFile } ?: return null
    return copyProfilePicture(keyIndex, file, keep)
}

private val PICTURE_TYPES = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif")

/** The folder for the viewer's own pictures */
private fun picturesFolder(): java.io.File = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "avatars").also { it.mkdirs() }

private fun myPictures(): List<java.io.File> =
    picturesFolder().listFiles { f -> f.isFile && f.extension.lowercase() in PICTURE_TYPES }?.sortedBy { it.name.lowercase() }.orEmpty()

/** Pictures chosen in the Windows file dialog copied into [picturesFolder] */
private fun addMyPictures(): Int {
    val dialog = java.awt.FileDialog(com.lagradost.desktop.ui.DesktopUiHost.window, "Choose pictures", java.awt.FileDialog.LOAD)
    dialog.isMultipleMode = true
    dialog.setFilenameFilter { _, n -> n.lowercase().substringAfterLast('.') in PICTURE_TYPES }
    dialog.isVisible = true
    var added = 0
    for (file in dialog.files.orEmpty()) {
        if (!file.isFile || file.extension.lowercase() !in PICTURE_TYPES) continue
        val target = java.io.File(picturesFolder(), file.name)
        if (target.exists()) continue
        runCatching { file.copyTo(target); added++ }
    }
    return added
}

/** [file] copied into the data folder as the picture of this profile */
// [keep] = the picture the saved profile still uses: removing it before Save would leave a cancelled edit with no picture
private fun copyProfilePicture(keyIndex: Int, file: java.io.File, keep: String?): String {
    return runCatching {
        val dir = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "files").also { it.mkdirs() }
        val copy = java.io.File(dir, "profile-$keyIndex-${System.currentTimeMillis()}." + file.extension.lowercase().ifBlank { "png" })
        file.copyTo(copy, overwrite = true)
        dir.listFiles { f -> f.name.startsWith("profile-$keyIndex-") && f != copy && f.absolutePath != keep }?.forEach { it.delete() }
        copy.absolutePath
    }.getOrElse { file.absolutePath }
}

/** After Save: the copies of pictures this profile no longer uses */
private fun removeOldProfilePictures(keyIndex: Int, inUse: String?) {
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
                removeOldProfilePictures(account.keyIndex, updated.customImage)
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
            val c = Fluent.colors
            var searchQuery by remember { mutableStateOf("") }
            var selectedCategory by remember { mutableStateOf("🔥 Popular") }

            val categories = remember {
                listOf("🔥 Popular", "All Shows (${ProfileIconCatalog.all.size})") +
                    ProfileIconCatalog.categories +
                    listOf("🎬 Animated Clips", "🖼️ Stock Pictures", "📁 My Pictures")
            }

            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                // Top Header Card with Preview Avatar & Name
                Row(
                    Modifier.fillMaxWidth().background(c.card, RoundedCornerShape(FluentShapes.card))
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
                                Button("Upload…", { pickProfilePicture(account.keyIndex, account.customImage)?.let { draft.custom = it; draft.style = AvatarStyle.Picture } }, kind = ButtonKind.Subtle, icon = Icons.Folder, height = 28.dp)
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

                // which profile the app opens with
                Row(
                    Modifier.fillMaxWidth().background(c.card, RoundedCornerShape(FluentShapes.card)).hairBorder(c.stroke, RoundedCornerShape(FluentShapes.card)).padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        FText("Open the app with this profile")
                        FText("Skips the profile picker at start",style = Fluent.type.caption, color = c.textSecondary)
                    }
                    com.lagradost.desktop.ui.fluent.ToggleSwitch(draft.startHere, { draft.startHere = it })
                }

                // the PIN lock: any profile, the only one too (a forgotten PIN: the lock screen's Profiles button adds a new profile)
                val lockable = draft.pin != null || remember { PinLock.canLock(account) }
                Row(
                    Modifier.fillMaxWidth().background(c.card, RoundedCornerShape(FluentShapes.card)).hairBorder(c.stroke, RoundedCornerShape(FluentShapes.card)).padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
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

                KidsCard(draft)

                // Search Bar
                TextBox(
                    searchQuery,
                    { searchQuery = it },
                    Modifier.fillMaxWidth(),
                    placeholder = "Search icons or characters (e.g. Luffy, Jinx, Eleven)...",
                    leadingIcon = Icons.Search,
                )

                // Category Chips Row (hidden when searching)
                if (searchQuery.isBlank()) {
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

                // Content Section based on Search Query or Selected Category
                if (searchQuery.isNotBlank()) {
                    val q = searchQuery.trim().lowercase()
                    val matchingIcons = ProfileIconCatalog.all.filter { it.name.lowercase().contains(q) || it.category.lowercase().contains(q) }
                    val matchingAnimated = animatedAvatars.filter { it.label.lowercase().contains(q) || it.group.lowercase().contains(q) }

                    FText("Found ${matchingIcons.size + matchingAnimated.size} results for \"$searchQuery\"", style = Fluent.type.bodyStrong, color = c.textSecondary)

                    if (matchingIcons.isNotEmpty()) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            for (icon in matchingIcons) {
                                val on = draft.style == AvatarStyle.Icon && draft.custom == null && draft.character == icon.id
                                Tooltip("${icon.name} (${icon.category})") {
                                    Box(
                                        Modifier.size(58.dp).clip(CircleShape)
                                            .border(if (on) 3.dp else Dp.Hairline, if (on) c.selectedEdge else c.stroke, CircleShape)
                                            .fluentClickable(rememberInteraction(), true, CircleShape, Role.RadioButton) {
                                                draft.style = AvatarStyle.Icon
                                                draft.character = icon.id
                                                draft.custom = null
                                            },
                                    ) {
                                        ProfileAvatar(null, 58.dp, look = ProfileLook(AvatarStyle.Icon, 0, icon.id))
                                    }
                                }
                            }
                        }
                    }

                    if (matchingAnimated.isNotEmpty()) {
                        FText("Animated Matches", style = Fluent.type.bodyStrong, color = c.textSecondary)
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            for (av in matchingAnimated) {
                                val on = draft.style == AvatarStyle.Animated && draft.custom == null && draft.character == av.id
                                val source = rememberInteraction()
                                val hovered by source.collectIsHoveredAsState()
                                Tooltip("${av.label} (${av.group})") {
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
                                        ProfileAvatar(null, 58.dp, look = ProfileLook(AvatarStyle.Animated, if (on) draft.palette else av.bg, av.id), animated = false, playing = hovered)
                                    }
                                }
                            }
                        }
                    }

                    if (matchingIcons.isEmpty() && matchingAnimated.isEmpty()) {
                        FText("No icons match your search.", style = Fluent.type.body, color = c.textSecondary)
                    }
                } else {
                    when (selectedCategory) {
                        "🔥 Popular" -> {
                            FText("Handpicked Cool & Popular Characters", style = Fluent.type.bodyStrong, color = c.textSecondary)
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                for (icon in ProfileIconCatalog.coolDefaults) {
                                    val on = draft.style == AvatarStyle.Icon && draft.custom == null && draft.character == icon.id
                                    Tooltip("${icon.name} (${icon.category})") {
                                        Box(
                                            Modifier.size(62.dp).clip(CircleShape)
                                                .border(if (on) 3.dp else Dp.Hairline, if (on) c.selectedEdge else c.stroke, CircleShape)
                                                .fluentClickable(rememberInteraction(), true, CircleShape, Role.RadioButton) {
                                                    draft.style = AvatarStyle.Icon
                                                    draft.character = icon.id
                                                    draft.custom = null
                                                },
                                        ) {
                                            ProfileAvatar(null, 62.dp, look = ProfileLook(AvatarStyle.Icon, 0, icon.id))
                                        }
                                    }
                                }
                            }
                        }

                        "🎬 Animated Clips" -> {
                            for (group in animatedAvatarGroups) {
                                FText(group, style = Fluent.type.bodyStrong, color = c.textSecondary)
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    for (av in animatedAvatars.filter { it.group == group }) {
                                        val on = draft.style == AvatarStyle.Animated && draft.custom == null && draft.character == av.id
                                        val source = rememberInteraction()
                                        val hovered by source.collectIsHoveredAsState()
                                        Tooltip(av.label) {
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
                                                ProfileAvatar(null, 58.dp, look = ProfileLook(AvatarStyle.Animated, if (on) draft.palette else av.bg, av.id), animated = false, playing = hovered)
                                            }
                                        }
                                    }
                                }
                            }
                            if (draft.style == AvatarStyle.Animated) {
                                FText("Character Background Color", style = Fluent.type.bodyStrong, color = c.textSecondary)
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

                        "🖼️ Stock Pictures" -> {
                            FText("CloudStream Classic Avatars", style = Fluent.type.bodyStrong, color = c.textSecondary)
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

                        "📁 My Pictures" -> {
                            var picturesVersion by remember { mutableIntStateOf(0) }
                            val mine = remember(picturesVersion) { myPictures() }
                            var pickedMine by remember { mutableStateOf<String?>(null) }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                FText("Custom Images Folder", style = Fluent.type.bodyStrong, color = c.textSecondary)
                                Button("Add pictures…", { if (addMyPictures() > 0) picturesVersion++ }, kind = ButtonKind.Subtle, icon = Icons.Add, height = 28.dp)
                                Button("Open folder", { com.lagradost.desktop.DesktopPlatform.openFile(picturesFolder()) }, kind = ButtonKind.Subtle, icon = Icons.Folder, height = 28.dp)
                            }
                            if (mine.isEmpty()) {
                                FText("Add pictures (PNG, JPG, WebP, GIF), or put them in the avatars folder: they will appear here.", style = Fluent.type.caption, color = c.textSecondary)
                            } else {
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    for (f in mine) {
                                        val on = draft.style == AvatarStyle.Picture && draft.custom != null && pickedMine == f.name
                                        Tooltip(f.nameWithoutExtension) {
                                            Box(
                                                Modifier.size(58.dp).clip(CircleShape).border(if (on) 3.dp else Dp.Hairline, if (on) c.selectedEdge else c.stroke, CircleShape)
                                                    .fluentClickable(rememberInteraction(), true, CircleShape, Role.RadioButton) {
                                                        draft.custom = copyProfilePicture(account.keyIndex, f, account.customImage)
                                                        draft.style = AvatarStyle.Picture
                                                        pickedMine = f.name
                                                    },
                                            ) { UiImageView(com.lagradost.cloudstream3.utils.UiImage.Image(f.absolutePath), f.nameWithoutExtension, Modifier.size(58.dp)) }
                                        }
                                    }
                                }
                            }
                        }

                        else -> {
                            // Specific Category or All Shows
                            val list = if (selectedCategory.startsWith("All Shows")) ProfileIconCatalog.all
                            else ProfileIconCatalog.all.filter { it.category == selectedCategory }

                            FText("${selectedCategory.replace(Regex(""" \(\d+\)"""), "")} (${list.size} icons)", style = Fluent.type.bodyStrong, color = c.textSecondary)
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                for (icon in list) {
                                    val on = draft.style == AvatarStyle.Icon && draft.custom == null && draft.character == icon.id
                                    Tooltip("${icon.name} (${icon.category})") {
                                        Box(
                                            Modifier.size(58.dp).clip(CircleShape)
                                                .border(if (on) 3.dp else Dp.Hairline, if (on) c.selectedEdge else c.stroke, CircleShape)
                                                .fluentClickable(rememberInteraction(), true, CircleShape, Role.RadioButton) {
                                                    draft.style = AvatarStyle.Icon
                                                    draft.character = icon.id
                                                    draft.custom = null
                                                },
                                        ) {
                                            ProfileAvatar(null, 58.dp, look = ProfileLook(AvatarStyle.Icon, 0, icon.id))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}
