package com.lagradost.desktop.ui.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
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
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.hairBorder
import com.lagradost.desktop.ui.fluent.hoverEdge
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
            width = 560.dp,
            bodyMax = 640.dp,
            enterPresses = false,
            onPrimary = { activeDialog = null; DesktopPlatform.openExternalBrowser(AppInfo.REPO_URL) },
            onClose = { activeDialog = null },
        ) {
            val c = Fluent.colors
            val telegramColor = if (c.dark) Color(0xFF38B2EE) else Color(0xFF1A8EC9)
            val discordColor = if (c.dark) Color(0xFF7B85FA) else Color(0xFF5865F2)
            val heartColor = if (c.dark) Color(0xFFF26469) else Color(0xFFD9383E)
            val coffeeColor = if (c.dark) Color(0xFFFFB84D) else Color(0xFFC47A00)
            val telegramHandle = "@" + AppInfo.TELEGRAM_URL.substringAfterLast('/')

            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                // Header: product identity, version badge and short tagline
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    brandLogo?.let {
                        Image(it, AppInfo.productName, Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FText(AppInfo.productName, Modifier.weight(1f, fill = false), style = Fluent.type.subtitle.copy(fontWeight = FontWeight.Bold), maxLines = 1)
                            Badge("v${AppInfo.version}")
                        }
                        FText("Free, open-source, and ad-free.", style = Fluent.type.caption, color = c.textSecondary, maxLines = 2)
                    }
                }

                // Featured: CS3D Web (experimental)
                WebSpotlightCard { DesktopPlatform.openExternalBrowser(AppInfo.WEB_APP_URL) }

                // Community & updates: grouped Fluent card for Telegram and Discord
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Community & updates")
                    val groupShape = RoundedCornerShape(FluentShapes.card)
                    Column(
                        Modifier.fillMaxWidth().clip(groupShape).background(c.card).hairBorder(c.stroke, groupShape),
                    ) {
                        CommunityRow(
                            title = "Telegram new updates channel",
                            subtitle = Tr.f("New versions, news and fixes first · {0}", telegramHandle),
                            badgeColor = telegramColor,
                            pillText = "Join",
                            icon = { TelegramMark(17.dp, telegramColor) },
                            onClick = { DesktopPlatform.openExternalBrowser(AppInfo.TELEGRAM_URL) },
                        )
                        Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(1.dp).background(c.divider))
                        CommunityRow(
                            title = "Discord server",
                            subtitle = "Chat, help and ideas",
                            badgeColor = discordColor,
                            pillText = "Join",
                            icon = { DiscordMark(17.dp, discordColor, c.card) },
                            onClick = { DesktopPlatform.openExternalBrowser(AppInfo.DISCORD_URL) },
                        )
                    }
                }

                // Support the project: responsive side-by-side (stacks on narrow widths)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Support the project")
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val stacked = maxWidth < 400.dp
                        if (stacked) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                DonateCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    title = "Donate (India)",
                                    caption = "UPI and cards",
                                    tint = heartColor,
                                    icon = { Icon(Icons.FavoriteFilled, size = 16.dp, tint = heartColor) },
                                    onClick = { DesktopPlatform.openExternalBrowser(AppInfo.DONATE_URL) },
                                )
                                DonateCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    title = "Buy Me a Coffee",
                                    caption = "International",
                                    tint = coffeeColor,
                                    icon = { CoffeeMark(17.dp, coffeeColor) },
                                    onClick = { DesktopPlatform.openExternalBrowser(AppInfo.DONATE_INTL_URL) },
                                )
                            }
                        } else {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                DonateCard(
                                    modifier = Modifier.weight(1f),
                                    title = "Donate (India)",
                                    caption = "UPI and cards",
                                    tint = heartColor,
                                    icon = { Icon(Icons.FavoriteFilled, size = 16.dp, tint = heartColor) },
                                    onClick = { DesktopPlatform.openExternalBrowser(AppInfo.DONATE_URL) },
                                )
                                DonateCard(
                                    modifier = Modifier.weight(1f),
                                    title = "Buy Me a Coffee",
                                    caption = "International",
                                    tint = coffeeColor,
                                    icon = { CoffeeMark(17.dp, coffeeColor) },
                                    onClick = { DesktopPlatform.openExternalBrowser(AppInfo.DONATE_INTL_URL) },
                                )
                            }
                        }
                    }
                }
            }
        }
        activeDialog = d
        Overlays.show(d)
    }

    @Composable
    private fun SectionLabel(text: String) {
        FText(
            text = text,
            style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = Fluent.colors.textSecondary,
            maxLines = 1,
        )
    }

    @Composable
    private fun WebSpotlightCard(onClick: () -> Unit) {
        val c = Fluent.colors
        val source = remember { MutableInteractionSource() }
        val hovered by source.collectIsHoveredAsState()
        val shape = RoundedCornerShape(FluentShapes.card)
        val borderColor by animateColorAsState(
            if (hovered) c.hoverEdge else c.strokeStrong.copy(alpha = if (c.dark) 0.5f else 0.22f),
            FluentMotion.tweenStd(FluentMotion.FAST),
        )
        val bgColor by animateColorAsState(
            if (hovered) c.cardHover else c.card,
            FluentMotion.tweenStd(FluentMotion.FAST),
        )
        val wash = remember(c.accent, c.dark) {
            Brush.horizontalGradient(
                listOf(
                    c.accent.copy(alpha = if (c.dark) 0.16f else 0.09f),
                    c.accent.copy(alpha = if (c.dark) 0.04f else 0.02f),
                    Color.Transparent,
                ),
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(bgColor)
                .background(wash)
                .hairBorder(borderColor, shape)
                .hoverable(source)
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(source, indication = null, onClick = onClick)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(c.accent.copy(alpha = if (c.dark) 0.22f else 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Globe, size = 18.dp, tint = c.accentText)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    FText("CS3D Web (experimental)", style = Fluent.type.bodyStrong, maxLines = 1)
                    FText(AppInfo.WEB_APP_URL.removePrefix("https://"), style = Fluent.type.caption, color = c.accentText, maxLines = 1)
                }
                Row(
                    Modifier
                        .clip(FluentShapes.pill)
                        .background(if (hovered) c.controlHover else c.control)
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FText("Open", style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
                    Icon(Icons.OpenInNewWindow, size = 11.dp, tint = c.textSecondary)
                }
            }
            FText(
                "Your CloudStream extensions in the browser: browse and search every extension at once, and play right in the page. It runs through the CS3D engine on your computer.",
                style = Fluent.type.caption,
                color = c.textSecondary,
                maxLines = 3,
            )
        }
    }

    @Composable
    private fun CommunityRow(
        title: String,
        subtitle: String,
        badgeColor: Color,
        pillText: String,
        icon: @Composable () -> Unit,
        onClick: () -> Unit,
    ) {
        val c = Fluent.colors
        val source = remember { MutableInteractionSource() }
        val hovered by source.collectIsHoveredAsState()
        val fill by animateColorAsState(
            if (hovered) c.cardHover else Color.Transparent,
            FluentMotion.tweenStd(FluentMotion.FAST),
        )
        Row(
            Modifier
                .fillMaxWidth()
                .background(fill)
                .hoverable(source)
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(source, indication = null, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(badgeColor.copy(alpha = if (c.dark) 0.18f else 0.12f)),
                contentAlignment = Alignment.Center,
            ) { icon() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                FText(title, style = Fluent.type.bodyStrong, maxLines = 1)
                FText(subtitle, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
            }
            Row(
                Modifier
                    .clip(FluentShapes.pill)
                    .background(if (hovered) c.controlHover else c.control)
                    .padding(horizontal = 11.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FText(pillText, style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
                Icon(Icons.ChevronRightSmall, size = 10.dp, tint = c.textSecondary)
            }
        }
    }

    @Composable
    private fun DonateCard(
        modifier: Modifier,
        title: String,
        caption: String,
        tint: Color,
        icon: @Composable () -> Unit,
        onClick: () -> Unit,
    ) {
        val c = Fluent.colors
        val source = remember { MutableInteractionSource() }
        val hovered by source.collectIsHoveredAsState()
        val shape = RoundedCornerShape(FluentShapes.card)
        val fill by animateColorAsState(if (hovered) c.cardHover else c.card, FluentMotion.tweenStd(FluentMotion.FAST))
        val edge by animateColorAsState(if (hovered) c.hoverEdge else c.stroke, FluentMotion.tweenStd(FluentMotion.FAST))
        Row(
            modifier
                .clip(shape)
                .background(fill)
                .hairBorder(edge, shape)
                .hoverable(source)
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(source, indication = null, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.size(34.dp).clip(CircleShape).background(tint.copy(alpha = if (c.dark) 0.18f else 0.12f)),
                contentAlignment = Alignment.Center,
            ) { icon() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                FText(title, style = Fluent.type.bodyStrong, maxLines = 1)
                FText(caption, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
            }
            Icon(Icons.OpenInNewWindow, size = 12.dp, tint = c.textTertiary)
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
