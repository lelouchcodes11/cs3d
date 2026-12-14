package com.lagradost.desktop.ui.screens.settings

import com.lagradost.desktop.ui.fluent.hairBorder

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.ui.LegacyContent
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.CheckBox
import com.lagradost.desktop.ui.fluent.ComboBox
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.lightShadow
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.Slider
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.ToggleSwitch
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.mihon.presentation.settings.Preference
import com.mihon.presentation.settings.collectAsState
import kotlinx.coroutines.launch

/**
 * Renders the upstream preference definitions (the `Settings*Screen` objects) as Windows 11 settings
 * cards, so every setting keeps its keys, defaults and side effects.
 */
@Composable
fun FluentPreferenceList(items: List<Preference>, modifier: Modifier = Modifier) {
    Column(modifier) {
        items.forEachIndexed { i, pref ->
            when (pref) {
                is Preference.PreferenceGroup -> {
                    if (!pref.enabled) return@forEachIndexed
                    FText(pref.title, style = Fluent.type.bodyStrong, modifier = Modifier.padding(top = if (i == 0) 0.dp else 24.dp, bottom = 8.dp, start = 2.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        pref.preferenceItems.forEach { PreferenceCard(it) }
                    }
                }
                is Preference.PreferenceItem<*, *> -> {
                    Box(Modifier.padding(top = if (i == 0) 0.dp else 3.dp)) { PreferenceCard(pref) }
                }
            }
        }
    }
}

@Composable
fun SettingsCard(
    title: String,
    subtitle: String? = null,
    icon: androidx.compose.ui.graphics.painter.Painter? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    /** content under the text instead of beside it (a slider on a narrow window) */
    below: (@Composable () -> Unit)? = null,
    glyph: String? = null,
    titleBadge: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    val c = Fluent.colors
    val clickable = onClick != null && enabled
    val source = if (clickable) rememberInteraction() else null
    val hovered = if (source != null) source.collectIsHoveredAsState().value else false
    val grouped = LocalRowGroup.current
    val shape = if (grouped) RoundedCornerShape(0.dp) else RoundedCornerShape(FluentShapes.card)
    val lit = hovered && clickable
    // in a group the card is the group's (one rounded card, rows divided by a hairline); alone a row is a card of its own
    val base = if (grouped) Modifier.fillMaxWidth().heightIn(min = 60.dp).background(if (lit) c.subtleHover else Color.Transparent)
    else Modifier.fillMaxWidth().heightIn(min = 64.dp).lightShadow(shape).clip(shape).background(if (lit) c.cardHover else c.card, shape).hairBorder(c.stroke, shape)
    Row(
        (if (source != null && onClick != null) base.fluentClickable(source, true, shape, Role.Button, onClick) else base).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // the icon sits in a small tinted square in the colour of its page, like the page's entry in the list: the phone-style (Material) vectors
        // of the engine's rows and the Windows glyphs of the others then read as one set
        val hasBadge = icon != null || glyph != null
        if (hasBadge && !LocalQuickSettings.current) IconBadge(36.dp) { tint ->
            val color = if (enabled) tint else c.textDisabled
            if (icon != null) Image(icon, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(color))
            else if (glyph != null) Icon(glyph, size = 17.dp, tint = color)
        }
        else if (!hasBadge && !LocalQuickSettings.current && LocalReserveIcon.current) Box(Modifier.size(36.dp))
        // the control beside the text while the text keeps a readable width, under it (at the right) when not: in a half-screen window a 230 dp
        // drop-down left the description a column of one or two words per line ("Follow / Windows, or / always use / light or dark / surfaces")
        BesideOrUnder(Modifier.weight(1f), text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (titleBadge != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FText(title, color = if (enabled) c.text else c.textDisabled, maxLines = 3)
                        titleBadge()
                    }
                } else {
                    FText(title, color = if (enabled) c.text else c.textDisabled, maxLines = 3)
                }
                // a description is never cut
                // one sentence has no full stop (half the rows had one, half not): the same rule for all of them, after the translation (the table is keyed by the English text)
                if (!subtitle.isNullOrBlank()) {
                    val translated = com.lagradost.desktop.i18n.Tr.t(subtitle)
                    val caption = if (translated.endsWith(".") && translated.count { it == '.' } == 1) translated.dropLast(1) else translated
                    FText(caption, style = Fluent.type.caption, color = if (enabled) c.textSecondary else c.textDisabled, maxLines = 8, translate = false)
                }
                if (below != null) { Box(Modifier.height(8.dp)); below() }
            }
        }, control = trailing)
        if (onClick != null) Icon(Icons.ChevronRightSmall, size = 12.dp, tint = c.textSecondary)
    }
}

@Composable
@Suppress("UNCHECKED_CAST")
internal fun PreferenceCard(item: Preference.PreferenceItem<*, *>) {
    val scope = rememberCoroutineScope()
    val c = Fluent.colors
    if (!item.enabled && item !is Preference.PreferenceItem.CustomPreference) return
    when (item) {
        is Preference.PreferenceItem.SwitchPreference -> {
            val value by item.preference.collectAsState()
            SettingsCard(item.title, item.subtitle, item.icon, onClick = null) {
                ToggleSwitch(value, { new -> scope.launch { if (item.onValueChanged(new)) item.preference.set(new) } })
            }
        }
        is Preference.PreferenceItem.ListPreference<*> -> {
            val value by item.preference.collectAsState()
            val keys = item.entries.keys.toList()
            // the drop-down shows the choice: a summary that repeats it (alone, or as its first line: "Disable" over the description) leaves it out
            val chosen = item.entries[value]
            val summary = if (value in item.entries) item.internalSubtitleProvider(value, item.entries)?.let { s ->
                if (chosen == null) s else if (s == chosen) null else s.removePrefix("$chosen\n").takeIf { it.isNotBlank() }
            } else null
            SettingsCard(item.title, summary, item.icon) {
                // by position: a null key ("Normal", "Automatic") is a real choice, which a nullable "selected" could not tell from "nothing"
                ComboBox(
                    // an unset app language ("" or null, not one of the codes) is English: the box showed nothing
                    items = keys.indices.toList(), selected = keys.indexOf(value).takeIf { it >= 0 } ?: (if (value == null || value == "") keys.indexOf("en").takeIf { it >= 0 } else null),
                    label = { i -> keys.getOrNull(i).let { k -> item.entries[k] ?: k.toString() } },
                    onSelect = { i -> val new = keys[i]; scope.launch { if (item.internalOnValueChanged(new)) item.internalSet(new) } },
                    minWidth = 230.dp,
                )
            }
        }
        is Preference.PreferenceItem.MultiSelectListPreference<*> -> {
            val values by item.preference.collectAsState()
            // everything chosen: "All" (the kinds of title listed all fifteen of them in a line that ran over two rows)
            val all = item.entries.size > 3 && values.size >= item.entries.size && item.entries.keys.all { it in values }
            val missing = item.entries.filterKeys { it !in values }.values.toList()
            // nearly everything chosen: "All except X, Y" (a list of thirteen names said less)
            val summary = if (all) "All" else if (item.entries.size > 6 && missing.isNotEmpty() && missing.size <= 3) "All except " + missing.joinToString(", ") else item.internalSubtitleProvider(values, item.entries)
            SettingsCard(item.title, summary, item.icon, onClick = {
                val keys = item.entries.keys.toList()
                val working = mutableStateListOf<Any?>().apply { addAll(values) }
                Overlays.show(
                    Overlays.Dialog(
                        title = item.title, primary = "Apply", close = "Cancel", width = 460.dp,
                        onPrimary = { prefScope.launch { val set = working.toSet(); if (item.internalOnValueChanged(set)) item.internalSet(set) } },
                    ) {
                        Column {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button("Select all", { working.clear(); working.addAll(keys) }, kind = ButtonKind.Subtle)
                                Button("Select none", { working.clear() }, kind = ButtonKind.Subtle)
                            }
                            Box(Modifier.size(8.dp))
                            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                                items(keys, key = { k -> k?.let { "${it::class.java.name}:$it" } ?: "<null>" }) { k -> CheckBox(k in working, { on -> if (on) working.add(k) else working.remove(k) }, Modifier.fillMaxWidth().padding(vertical = 6.dp), label = item.entries[k] ?: k.toString()) }
                            }
                        }
                    },
                )
            }) { }
        }
        is Preference.PreferenceItem.TextPreference -> {
            SettingsCard(item.title, item.subtitle, item.icon, item.enabled, onClick = item.onClick) {
                item.widget?.let { w -> LegacyContent { w() } }
            }
        }
        is Preference.PreferenceItem.EditTextPreference -> {
            val value by item.preference.collectAsState()
            SettingsCard(item.title, item.subtitle?.let { runCatching { it.format(value) }.getOrDefault(it) }, null, onClick = {
                var text by mutableStateOf(value)
                var saved = false
                fun save() {
                    if (saved) return
                    saved = true
                    prefScope.launch { if (item.onValueChanged(text)) item.preference.set(text) }
                }
                Overlays.show(
                    Overlays.Dialog(
                        title = item.title, primary = "Save", close = "Cancel", width = 460.dp,
                        onPrimary = { save() },
                    ) { dismiss ->
                        val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                        androidx.compose.runtime.LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                        TextBox(
                            text,
                            { text = it },
                            Modifier.fillMaxWidth(),
                            singleLine = true,
                            focusRequester = focus,
                            onSubmit = { try { save() } finally { dismiss() } },
                        )
                    },
                )
            }) { }
        }
        is Preference.PreferenceItem.SliderPreference -> {
            val state by item.preference.collectAsState()
            // beside the text on a wide window, under it on a narrow one (the title was squeezed to a column of letters)
            androidx.compose.foundation.layout.BoxWithConstraints {
                val narrow = maxWidth < 600.dp
                val range = item.valueRange
                val controls = @Composable { sliderModifier: Modifier ->
                    Slider(
                        value = state.toFloat(), onValueChange = { v -> scope.launch { val n = v.toInt(); if (item.onValueChanged(n)) item.preference.set(n) } },
                        valueRange = range.first.toFloat()..range.last.toFloat(), steps = range.step.toFloat(), modifier = sliderModifier,
                    )
                    FText(item.valueString?.takeIf { it.isNotEmpty() } ?: state.toString(), Modifier.width(64.dp).padding(start = 8.dp), style = Fluent.type.caption, color = c.textSecondary)
                }
                SettingsCard(item.title, item.subtitle, item.icon, below = if (narrow) ({ Row(verticalAlignment = Alignment.CenterVertically) { controls(Modifier.weight(1f)) } }) else null) {
                    if (!narrow) controls(Modifier.width(220.dp))
                }
            }
        }
        is Preference.PreferenceItem.ColorPreference -> {
            val value by item.preference.collectAsState()
            SettingsCard(item.title, item.subtitle, item.icon, onClick = {
                var picked by mutableStateOf(value)
                var hex by mutableStateOf(colorHex(value))
                fun pick(argb: Int) { picked = argb; hex = colorHex(argb) }
                Overlays.show(
                    Overlays.Dialog(
                        title = item.title, primary = "Apply", close = "Cancel", width = 460.dp,
                        onPrimary = {
                            val chosen = picked
                            prefScope.launch { if (item.onValueChanged(chosen)) item.preference.set(chosen) }
                        },
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                ColorSwatch(picked, 44.dp)
                                FText(colorHex(picked), color = Fluent.colors.textSecondary)
                            }
                            // a few colours people use for subtitles, then none at all and two see-through blacks
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                colorPresets.chunked(6).forEach { row ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        row.forEach { (name, argb) ->
                                            com.lagradost.desktop.ui.fluent.Tooltip(name) {
                                                Box(Modifier.clip(CircleShape).fluentClickable(rememberInteraction(), true, CircleShape, Role.Button) { pick(argb) }) { ColorSwatch(argb, 32.dp, selected = picked == argb) }
                                            }
                                        }
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                FText("Opacity", Modifier.width(64.dp), color = Fluent.colors.textSecondary)
                                Slider(
                                    value = ((picked ushr 24) and 0xFF) * 100f / 255f, onValueChange = { pct -> pick((((pct * 255f / 100f).toInt().coerceIn(0, 255)) shl 24) or (picked and 0xFFFFFF)) },
                                    valueRange = 0f..100f, modifier = Modifier.weight(1f),
                                )
                                FText("${(((picked ushr 24) and 0xFF) * 100f / 255f).toInt()}%", Modifier.width(44.dp), color = Fluent.colors.textSecondary)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                FText("Hex colour (RRGGBB, or AARRGGBB with opacity)", color = Fluent.colors.textSecondary, style = Fluent.type.caption)
                                TextBox(hex, { text ->
                                    hex = text
                                    parseColorHex(text)?.let { picked = it }
                                }, Modifier.fillMaxWidth(), leadingIcon = Icons.Theme, singleLine = true)
                            }
                        }
                    },
                )
            }) { ColorSwatch(value, 28.dp) }
        }
        is Preference.PreferenceItem.InfoPreference -> {
            Row(Modifier.fillMaxWidth().background(c.card, RoundedCornerShape(FluentShapes.card)).padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Info, size = 16.dp, tint = c.accentText)
                FText(item.title, color = c.textSecondary, maxLines = 12)
            }
        }
        is Preference.PreferenceItem.CustomPreference -> {
            LegacyContent { item.content() }
        }
    }
}

private val colorPresets: List<Pair<String, Int>> = listOf(
    "White" to 0xFFFFFFFF.toInt(), "Yellow" to 0xFFFFEB3B.toInt(), "Cyan" to 0xFF00E5FF.toInt(),
    "Green" to 0xFF76FF03.toInt(), "Pink" to 0xFFFF4081.toInt(), "Red" to 0xFFFF5252.toInt(),
    "Blue" to 0xFF448AFF.toInt(), "Black" to 0xFF000000.toInt(), "Gray" to 0xFF9E9E9E.toInt(),
    "Transparent" to 0x00000000, "Black, half see-through" to 0x80000000.toInt(), "Black, mostly see-through" to 0x40000000,
)

/** #RRGGBB, or #AARRGGBB when the colour is not fully opaque */
private fun colorHex(argb: Int): String = if ((argb ushr 24) == 0xFF) "%06X".format(argb and 0xFFFFFF) else "%08X".format(argb)

private fun parseColorHex(text: String): Int? {
    val digits = text.trim().removePrefix("#")
    val value = digits.toLongOrNull(16) ?: return null
    return when (digits.length) {
        6 -> (0xFF000000 or value).toInt()
        8 -> value.toInt()
        else -> null
    }
}

/** A colour dot; a see-through colour is drawn over a light and a dark half so it can be told from "no colour" */
@Composable
private fun ColorSwatch(argb: Int, size: androidx.compose.ui.unit.Dp, selected: Boolean = false) {
    val c = Fluent.colors
    Box(Modifier.size(size).clip(CircleShape).border(if (selected) 2.dp else androidx.compose.ui.unit.Dp.Hairline, if (selected) c.text else c.strokeStrong, CircleShape)) {
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xFFBDBDBD)))
            Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xFF4A4A4A)))
        }
        Box(Modifier.fillMaxSize().background(Color(argb)))
    }
}

/**
 * For what a dialog does when it closes: the dialog layer shows the newest dialog only, so the card that opened it
 * (inside an older dialog, like the player's style dialog) is out of the composition and its own scope is cancelled.
 */
private val prefScope = kotlinx.coroutines.MainScope()

/** The colour of the Settings page being drawn (its rows' icon squares take it); unspecified = neutral */
internal val LocalSettingsTint = androidx.compose.runtime.compositionLocalOf { Color.Unspecified }

/** Overview rows omit mismatched icons and share one shortcut to Performance settings. */
internal val LocalQuickSettings = androidx.compose.runtime.compositionLocalOf { false }

/** True in a group where some rows have an icon: the others keep its place free, so the text of all of them lines up */
internal val LocalReserveIcon = androidx.compose.runtime.compositionLocalOf { false }

/** True inside a group card: the rows are plain and divided by hairlines, the group draws the card */
internal val LocalRowGroup = androidx.compose.runtime.compositionLocalOf { false }

/**
 * A small rounded square in the colour of the page behind an icon (a flat tint: no gradient, no glow). [content] gets the colour the icon should
 * have: the page colour, lightened on a dark theme so it stays readable.
 */
@Composable
internal fun IconBadge(size: androidx.compose.ui.unit.Dp = 36.dp, tint: Color = LocalSettingsTint.current, content: @Composable (Color) -> Unit) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(size * 0.3f)
    val neutral = tint == Color.Unspecified
    val iconColor = when {
        neutral -> c.text
        c.dark -> androidx.compose.ui.graphics.lerp(tint, Color.White, 0.4f)
        else -> androidx.compose.ui.graphics.lerp(tint, Color.Black, 0.2f)
    }
    Box(
        Modifier.size(size).background(if (neutral) c.control else tint.copy(alpha = if (c.dark) 0.18f else 0.14f), shape),
        contentAlignment = Alignment.Center,
    ) { content(iconColor) }
}

/**
 * [text] with [control] beside it at the right (vertically centred) while the text keeps at least [minText]; otherwise [control] goes under the
 * text, at the right. Only the width decides, so a switch (small) stays beside the text in any window and a wide drop-down moves under it in a narrow one.
 */
@Composable
private fun BesideOrUnder(modifier: Modifier, text: @Composable () -> Unit, control: @Composable () -> Unit, minText: androidx.compose.ui.unit.Dp = 220.dp) {
    androidx.compose.ui.layout.Layout(contents = listOf(text, control), modifier = modifier) { (textM, controlM), cs ->
        val gap = 16.dp.roundToPx()
        val loose = cs.copy(minWidth = 0, minHeight = 0)
        val controls = controlM.map { it.measure(loose) }
        // several controls stand side by side (they were placed on top of each other: a slider's value was drawn on its track)
        val between = 8.dp.roundToPx()
        val cw = if (controls.isEmpty()) 0 else controls.sumOf { it.width } + between * (controls.size - 1)
        val ch = controls.maxOfOrNull { it.height } ?: 0
        val full = if (cs.hasBoundedWidth) cs.maxWidth else Int.MAX_VALUE
        val beside = cw == 0 || !cs.hasBoundedWidth || full - cw - gap >= minText.roundToPx()
        if (beside) {
            val textW = if (cw == 0) full else (full - cw - gap).coerceAtLeast(0)
            val texts = textM.map { it.measure(loose.copy(maxWidth = textW)) }
            val th = texts.maxOfOrNull { it.height } ?: 0
            val w = if (cs.hasBoundedWidth) cs.maxWidth else (texts.maxOfOrNull { it.width } ?: 0) + (if (cw > 0) gap + cw else 0)
            val h = maxOf(th, ch).coerceAtLeast(cs.minHeight)
            layout(w, h) {
                texts.forEach { it.placeRelative(0, (h - it.height) / 2) }
                var x = w - cw
                controls.forEach { it.placeRelative(x, (h - it.height) / 2); x += it.width + between }
            }
        } else {
            val texts = textM.map { it.measure(loose.copy(maxWidth = full)) }
            val th = texts.maxOfOrNull { it.height } ?: 0
            val space = 10.dp.roundToPx()
            val h = (th + space + ch).coerceAtLeast(cs.minHeight)
            layout(full, h) {
                texts.forEach { it.placeRelative(0, 0) }
                var x = full - cw
                controls.forEach { it.placeRelative(x, th + space); x += it.width + between }
            }
        }
    }
}
