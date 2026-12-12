package com.lagradost.desktop.ui.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.AppInfo
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.i18n.Tr
import com.lagradost.desktop.ui.fluent.Badge
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentMotion
import com.lagradost.desktop.ui.fluent.FluentScrollbar
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.hairBorder
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.tabletVerticalScroll
import kotlinx.coroutines.delay

/**
 * Once every two days, a few seconds after the app is up, a small window asks for a star on GitHub or a donation. Never on the very first day
 * and never over the player or the setup. There is no way to switch it off: it comes again two days later, whatever was clicked before.
 */
object SupportPrompt {
    private const val NEXT_KEY = "desktop_support_next_at"
    private const val FIRST_KEY = "desktop_first_run_at"
    private const val DAY = 24 * 3_600_000L
    private const val GAP = 2 * DAY

    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)

    /** The first start is only noted: the first window comes the next day */
    private fun due(): Boolean = runCatching {
        val p = prefs()
        val now = System.currentTimeMillis()
        val first = p.getLong(FIRST_KEY, 0L)
        if (first == 0L) { p.edit().putLong(FIRST_KEY, now).putLong(NEXT_KEY, now + DAY).apply(); return@runCatching false }
        now >= p.getLong(NEXT_KEY, 0L)
    }.getOrDefault(false)

    /** The next window is two days away, whatever the person does with this one */
    private fun postpone() { runCatching { prefs().edit().putLong(NEXT_KEY, System.currentTimeMillis() + GAP).apply() } }

    private var activeDialog: Overlays.Dialog? = null

    /** Dismiss the prompt if open (e.g. when opening the player) */
    fun dismiss() {
        val d = activeDialog ?: return
        activeDialog = null
        Overlays.dismiss(d)
    }

    /** Called from the shell: waits for a quiet moment and shows the window when it is due */
    @Composable
    fun Effect() {
        val route = Navigator.current.route
        LaunchedEffect(route) {
            if (route is Route.Player || route is Route.Setup) {
                dismiss()
            }
        }

        LaunchedEffect(Unit) {
            if (!due()) return@LaunchedEffect
            // the extensions load and the first page draws first; then wait for a page that is not the player
            delay(9_000)
            while (Navigator.current.route is Route.Player || Navigator.current.route is Route.Setup || Overlays.dialogs.isNotEmpty()) delay(5_000)
            show()
        }
    }

    fun show() {
        postpone()
        val d = Overlays.Dialog(
            title = null,
            primary = "★  Star on GitHub",
            close = "Later",
            width = 620.dp,
            bodyMax = 640.dp,
            enterPresses = false,
            onPrimary = { activeDialog = null; DesktopPlatform.openExternalBrowser(AppInfo.REPO_URL) },
            onClose = { activeDialog = null },
        ) { close ->
            NoticeBody { activeDialog = null; close() }
        }
        activeDialog = d
        Overlays.show(d)
    }

    @Composable
    internal fun NoticeBody(close: () -> Unit) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxHeight < 400.dp
            val wide = maxWidth >= 490.dp
            val scroll = rememberScrollState()
            Column(
                Modifier.fillMaxWidth().tabletVerticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 18.dp),
            ) {
                BrandHeader(compact, close)
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Community(Modifier.weight(1f))
                        Support(Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Community(Modifier.fillMaxWidth())
                        Support(Modifier.fillMaxWidth())
                    }
                }
                WebLink(wide)
            }
            if (scroll.canScrollForward || scroll.canScrollBackward) FluentScrollbar(scroll)
        }
    }

    @Composable
    private fun BrandHeader(compact: Boolean, close: () -> Unit) {
        val c = Fluent.colors
        val shape = RoundedCornerShape(FluentShapes.card)
        val label = Tr.t("Close")
        Box(Modifier.fillMaxWidth().clip(shape).hairBorder(c.stroke, shape)) {
            BrandWaves(Modifier.matchParentSize())
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp)
                    .padding(vertical = if (compact) 10.dp else 18.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                brandLogo?.let { Image(it, null, Modifier.size(48.dp).clip(CircleShape)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FText(AppInfo.productName, Modifier.weight(1f, fill = false), style = Fluent.type.subtitle)
                        Badge("v${AppInfo.version}")
                    }
                    FText("Free, open-source, and ad-free.", color = c.text.copy(alpha = 0.80f))
                }
                IconButton(
                    Icons.Close, close,
                    Modifier.background(if (c.dark) Color(0x55202B4D) else Color(0x66FFFFFF), CircleShape)
                        .semantics { contentDescription = label },
                    tooltip = label, tint = c.text,
                )
            }
        }
    }

    /** The header is drawn locally, with the quieter side behind the text in either direction. */
    @Composable
    private fun BrandWaves(modifier: Modifier) {
        val dark = Fluent.colors.dark
        val sky = remember(dark) {
            Brush.horizontalGradient(
                if (dark) listOf(Color(0xFF19263C), Color(0xFF223765), Color(0xFF3D4387))
                else listOf(Color(0xFFEDF6FF), Color(0xFFDDEAFF), Color(0xFFCFD1FF)),
            )
        }
        Canvas(modifier) {
            scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
                drawRect(sky)
                val w = size.width
                val h = size.height
                fun wave(top: Float, bend: Float, end: Float, tint: Color) {
                    val path = Path().apply {
                        moveTo(w * 0.44f, h)
                        cubicTo(w * 0.71f, h * top, w * 0.78f, h * bend, w, h * end)
                        lineTo(w, h)
                        close()
                    }
                    drawPath(path, tint.copy(alpha = if (dark) 0.32f else 0.18f))
                }
                wave(1.3f, 0.02f, 0.22f, Color(0xFF9790FF))
                wave(1.22f, 0.24f, 0.75f, Color(0xFF638BFF))
                wave(0.90f, 1.22f, 0.38f, Color(0xFF58D9FF))
            }
        }
    }

    @Composable
    private fun WebLink(wide: Boolean) {
        val c = Fluent.colors
        val source = rememberInteraction()
        val hovered by source.collectIsHoveredAsState()
        val color = if (hovered) c.accentText else secondaryText()
        val shape = RoundedCornerShape(FluentShapes.control)
        Tooltip(
            "Your CloudStream extensions in the browser: browse and search every extension at once, and play right in the page. It runs through the CS3D engine on your computer.",
        ) {
            Row(
                Modifier.fillMaxWidth().clip(shape).background(if (hovered) c.subtleHover else Color.Transparent)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .fluentClickable(source, shape = shape) { DesktopPlatform.openExternalBrowser(AppInfo.WEB_APP_URL) }
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Icon(Icons.Globe, size = 16.dp, tint = color)
                FText("CS3D Web (experimental)", Modifier.weight(1f), color = color)
                if (wide) FText(AppInfo.WEB_APP_URL.removePrefix("https://"), style = Fluent.type.caption, color = color)
                Icon(Icons.OpenInNewWindow, size = 13.dp, tint = color)
            }
        }
    }

    @Composable
    private fun Community(modifier: Modifier) {
        val c = Fluent.colors
        LinkGroup("Community & updates", modifier) {
            LinkRow("Telegram channel", "@" + AppInfo.TELEGRAM_URL.substringAfterLast('/'), AppInfo.TELEGRAM_URL,
                if (c.dark) Color(0xFF4EC4FF) else Color(0xFF087CB7)) { TelegramMark(22.dp, it) }
            LinkRow("Discord server", "Chat, help and ideas", AppInfo.DISCORD_URL,
                if (c.dark) Color(0xFF9DA3FF) else Color(0xFF525CE2)) { DiscordMark(21.dp, it, c.card) }
        }
    }

    @Composable
    private fun Support(modifier: Modifier) {
        val dark = Fluent.colors.dark
        LinkGroup("Support the project", modifier) {
            LinkRow("Donate (India)", "UPI and cards", AppInfo.DONATE_URL,
                if (dark) Color(0xFFFF808D) else Color(0xFFCD3049)) { Icon(Icons.FavoriteFilled, size = 17.dp, tint = it) }
            LinkRow("Buy Me a Coffee", "International", AppInfo.DONATE_INTL_URL,
                if (dark) Color(0xFFFFC46A) else Color(0xFFA96200)) { CoffeeMark(21.dp, it) }
        }
    }

    @Composable
    private fun secondaryText(): Color = Fluent.colors.run {
        if (dark) textSecondary else text.copy(alpha = 0.72f)
    }

    @Composable
    private fun LinkGroup(title: String, modifier: Modifier, content: @Composable () -> Unit) {
        val c = Fluent.colors
        val shape = RoundedCornerShape(FluentShapes.card)
        Column(modifier, verticalArrangement = Arrangement.spacedBy(9.dp)) {
            FText(title, style = Fluent.type.bodyStrong)
            Column(Modifier.fillMaxWidth().clip(shape).background(c.card).hairBorder(c.stroke, shape)) {
                content()
            }
        }
    }

    @Composable
    private fun LinkRow(title: String, caption: String, url: String, tint: Color, icon: @Composable (Color) -> Unit) {
        val c = Fluent.colors
        val source = rememberInteraction()
        val hovered by source.collectIsHoveredAsState()
        val fill by animateColorAsState(
            if (hovered) c.cardHover else Color.Transparent,
            FluentMotion.tweenStd(FluentMotion.FAST),
        )
        Row(
            Modifier.fillMaxWidth().background(fill).pointerHoverIcon(PointerIcon.Hand)
                .fluentClickable(source) { DesktopPlatform.openExternalBrowser(url) }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(tint.copy(alpha = if (c.dark) 0.15f else 0.11f)),
                contentAlignment = Alignment.Center,
            ) { icon(tint) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FText(title, style = Fluent.type.bodyStrong)
                FText(caption, style = Fluent.type.caption, color = secondaryText())
            }
            Icon(Icons.OpenInNewWindow, size = 14.dp, tint = if (hovered) c.accentText else c.textSecondary)
        }
    }

    /** Paper-plane glyph for Telegram */
    @Composable
    private fun TelegramMark(size: Dp, color: Color) {
        Canvas(Modifier.size(size)) {
            val w = this.size.width
            val h = this.size.height
            val plane = Path().apply {
                moveTo(w * 0.92f, h * 0.14f)
                lineTo(w * 0.08f, h * 0.47f)
                lineTo(w * 0.37f, h * 0.58f)
                lineTo(w * 0.78f, h * 0.30f)
                lineTo(w * 0.47f, h * 0.63f)
                lineTo(w * 0.77f, h * 0.86f)
                close()
            }
            drawPath(plane, color)
            val tail = Path().apply {
                moveTo(w * 0.39f, h * 0.62f)
                lineTo(w * 0.43f, h * 0.86f)
                lineTo(w * 0.55f, h * 0.72f)
                close()
            }
            drawPath(tail, color.copy(alpha = 0.75f))
        }
    }

    /** Crisp chat-mascot silhouette for Discord */
    @Composable
    private fun DiscordMark(size: Dp, color: Color, cutout: Color) {
        Canvas(Modifier.size(size)) {
            val w = this.size.width
            val h = this.size.height
            val body = Path().apply {
                moveTo(w * 0.25f, h * 0.20f)
                quadraticTo(w * 0.50f, h * 0.14f, w * 0.75f, h * 0.20f)
                quadraticTo(w * 0.90f, h * 0.36f, w * 0.92f, h * 0.66f)
                quadraticTo(w * 0.82f, h * 0.80f, w * 0.68f, h * 0.82f)
                lineTo(w * 0.62f, h * 0.72f)
                quadraticTo(w * 0.50f, h * 0.75f, w * 0.38f, h * 0.72f)
                lineTo(w * 0.32f, h * 0.82f)
                quadraticTo(w * 0.18f, h * 0.80f, w * 0.08f, h * 0.66f)
                quadraticTo(w * 0.10f, h * 0.36f, w * 0.25f, h * 0.20f)
                close()
            }
            drawPath(body, color)
            val eyeR = w * 0.085f
            drawCircle(cutout, radius = eyeR, center = Offset(w * 0.36f, h * 0.52f))
            drawCircle(cutout, radius = eyeR, center = Offset(w * 0.64f, h * 0.52f))
        }
    }

    /** Minimal coffee-cup glyph for Buy Me a Coffee */
    @Composable
    private fun CoffeeMark(size: Dp, color: Color) {
        Canvas(Modifier.size(size)) {
            val w = this.size.width
            val h = this.size.height
            val stroke = Stroke(width = w * 0.10f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            // cup body
            val cup = Path().apply {
                moveTo(w * 0.18f, h * 0.36f)
                lineTo(w * 0.72f, h * 0.36f)
                lineTo(w * 0.66f, h * 0.76f)
                quadraticTo(w * 0.64f, h * 0.84f, w * 0.54f, h * 0.84f)
                lineTo(w * 0.36f, h * 0.84f)
                quadraticTo(w * 0.26f, h * 0.84f, w * 0.24f, h * 0.76f)
                close()
            }
            drawPath(cup, color)
            // cup handle
            drawRoundRect(
                color = color,
                topLeft = Offset(w * 0.68f, h * 0.44f),
                size = Size(w * 0.20f, h * 0.24f),
                cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                style = stroke,
            )
            // subtle steam wisps
            drawLine(color, Offset(w * 0.36f, h * 0.24f), Offset(w * 0.36f, h * 0.14f), strokeWidth = w * 0.085f, cap = StrokeCap.Round)
            drawLine(color, Offset(w * 0.54f, h * 0.24f), Offset(w * 0.54f, h * 0.14f), strokeWidth = w * 0.085f, cap = StrokeCap.Round)
        }
    }
}
