package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.components.SoftImage

/** Big page title with an optional line under it and controls at the right: a large bold title with tight tracking and a grey line under it, no tile (the Apple TV way) */
@Composable
fun PageHeader(title: String, modifier: Modifier = Modifier, subtitle: String? = null, icon: String? = null, tint: Color = Color.Unspecified, trailing: @Composable () -> Unit = {}) {
    val c = Fluent.colors
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            FText(Skins.pageTitle(title), style = Fluent.type.title.copy(fontSize = 36.sp, lineHeight = 44.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp), maxLines = 2)
            // two lines before it is cut: a page with tiles beside its title (Extensions) had its sentence end in dots
            if (subtitle != null) FText(subtitle, color = c.textSecondary, maxLines = 2, modifier = Modifier.padding(top = 2.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { trailing() }
    }
}

/** Shelf title: bold, plain, and "See all" that slides its arrow on hover */
@Composable
fun RichSectionHeader(title: String, modifier: Modifier = Modifier, subtitle: String? = null, onSeeAll: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    val c = Fluent.colors
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (onSeeAll != null) {
                // the title and its arrow are one control: the arrow slides a little under the pointer
                val source = rememberInteraction()
                val hovered by source.collectIsHoveredAsState()
                var everHovered by remember { androidx.compose.runtime.mutableStateOf(false) }
                if (hovered && !everHovered) everHovered = true
                val shiftState = if (everHovered) animateDpAsState(if (hovered) 3.dp else 0.dp, FluentMotion.tweenIn(160)) else null
                val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
                // Give the keyboard outline space on both sides without shifting the title off the shelf gutter.
                Row(
                    Modifier.offset(x = (-6).dp)
                        .fluentClickable(source, true, FluentShapes.rowShape, Role.Button, onSeeAll)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FText(title, Modifier.weight(1f, fill = false), style = Fluent.type.subtitle.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp), maxLines = 1)
                    Box(Modifier.width(7.dp))
                    Icon(
                        Icons.ChevronRight,
                        size = 14.dp,
                        tint = if (hovered) c.text else c.textTertiary,
                        modifier = if (shiftState == null) Modifier else Modifier.graphicsLayer {
                            val px = shiftState.value.toPx()
                            translationX = if (rtl) -px else px
                        },
                    )
                }
            } else {
                FText(title, Modifier.padding(vertical = 4.dp), style = Fluent.type.subtitle.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp), maxLines = 1)
            }
            if (subtitle != null) FText(subtitle, style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
        }
        trailing()
    }
}

/** Text tabs for pages over artwork: the shown one is white and one thin line glides (spring) from the tab you leave to the one you open */
@Composable
fun UnderlineTabs(tabs: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, counts: List<Int?>? = null) {
    val c = Fluent.colors
    // Store measured tab bounds in plain arrays and push updates via StateFlow so initial placement
    // and layout shifts never trigger redundant UnderlineTabs recompositions.
    val spotX = remember(tabs.size) { FloatArray(tabs.size) }
    val spotW = remember(tabs.size) { FloatArray(tabs.size) }
    val spotReady = remember(tabs.size) { BooleanArray(tabs.size) }
    val targetFlow = remember(tabs.size) { MutableStateFlow<Pair<Float, Float>?>(null) }
    val spec = FluentMotion.springSoft<Float>()
    // the line is put under the first tab at its full width when the strip appears (it grew out of a dot at the left edge); it glides only between tabs
    val lineXAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    val lineWAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(selected, tabs.size) {
        if (selected in tabs.indices && spotReady[selected]) {
            targetFlow.value = spotX[selected] to spotW[selected]
        }
    }
    androidx.compose.runtime.LaunchedEffect(tabs.size) {
        var snapped = false
        targetFlow.collectLatest { pair ->
            val (tx, tw) = pair ?: return@collectLatest
            if (!snapped) {
                snapped = true
                lineXAnim.snapTo(tx)
                lineWAnim.snapTo(tw)
            } else {
                coroutineScope {
                    launch { lineXAnim.animateTo(tx, spec) }
                    launch { lineWAnim.animateTo(tw, spec) }
                }
            }
        }
    }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val customBtn = FluentSettings.buttonColorOverride != null || Appearance.buttonStyle != ButtonStyle.White
    val lineColor = if (customBtn) c.button else c.text
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val base = Fluent.type.subtitle.copy(fontWeight = FontWeight.SemiBold)
    LeftToRight { rtl ->
    BoxWithConstraints(modifier) {
        // the roomiest size at which every tab is in view: a window that is not maximised has no room for eight tabs at the full size (the last
        // ones were cut off and could not be reached with a mouse); only below the smallest size does the strip scroll
        val room = with(density) { maxWidth.toPx() }
        val (size, gap) = remember(tabs, counts, room, base, density.density) {
            TabSizes.firstOrNull { (fontSize, gap) ->
                val style = base.copy(fontSize = fontSize)
                val labels = tabs.indices.sumOf { i ->
                    val count = counts?.getOrNull(i)?.takeIf { it > 0 }?.let { with(density) { (6 + 8 * it.toString().length + 4).dp.toPx() } } ?: 0f
                    (measurer.measure(tabs[i], style, maxLines = 1, softWrap = false).size.width + count).toDouble()
                }
                labels + with(density) { gap.toPx() } * (tabs.size - 1) <= room
            } ?: TabSizes.last()
        }
        val scroll = rememberScrollState()
        // below the smallest size the strip scrolls: the tab that is chosen is brought into view
        androidx.compose.runtime.LaunchedEffect(selected, scroll.maxValue, room) {
            targetFlow.collectLatest { spot ->
                if (spot != null && scroll.maxValue > 0) {
                    scroll.animateScrollTo((spot.first + spot.second / 2f - room / 2f).toInt().coerceIn(0, scroll.maxValue))
                }
            }
        }
    Box(Modifier.horizontalScroll(scroll)) {
        val labelStyle = remember(base, size) { base.copy(fontSize = size) }
        Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.Bottom) {
            visual(tabs.size, rtl).forEach { i ->
                val text = tabs[i]
                val source = rememberInteraction()
                val hovered by source.collectIsHoveredAsState()
                val on = i == selected
                var everActive by remember { androidx.compose.runtime.mutableStateOf(on) }
                if ((hovered || on) && !everActive) everActive = true
                val tintTarget = if (on) c.text else if (hovered) c.textSecondary else c.textTertiary
                val tintState = if (everActive) animateColorAsState(tintTarget, FluentMotion.tweenStd(160), label = "tabTint") else null
                val tintProvider = remember(tintState, tintTarget) { { tintState?.value ?: tintTarget } }
                Column(
                    Modifier
                        .onPlacedAt { x, w ->
                            if (!spotReady[i] || spotX[i] != x || spotW[i] != w) {
                                spotX[i] = x
                                spotW[i] = w
                                spotReady[i] = true
                                if (i == selected) targetFlow.value = x to w
                            }
                        }
                        .semantics { this.selected = on }
                        .fluentClickable(source, true, FluentShapes.pill, Role.Tab) { onSelect(i) },
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        FText(text, colorProvider = tintProvider, style = labelStyle, maxLines = 1, softWrap = false)
                        counts?.getOrNull(i)?.takeIf { it > 0 }?.let { n ->
                            FText(n.toString(), style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), color = c.textTertiary, maxLines = 1, softWrap = false, translate = false, modifier = Modifier.padding(start = 6.dp, bottom = 3.dp))
                        }
                    }
                    Box(Modifier.padding(top = 7.dp).height(2.dp))
                }
            }
        }
        // one tab is a heading: a line under it points at nothing.
        // Read animated X/W in drawBehind so tab-switch spring frames never recompose UnderlineTabs.
        if (tabs.size > 1) {
            Box(
                Modifier
                    .matchParentSize()
                    .drawBehind {
                        val w = lineWAnim.value
                        if (w > 0f) {
                            val h = 2.dp.toPx()
                            val r = 1.dp.toPx()
                            drawRoundRect(
                                color = lineColor,
                                topLeft = Offset(lineXAnim.value, this.size.height - h),
                                size = Size(w, h),
                                cornerRadius = CornerRadius(r, r),
                            )
                        }
                    },
            )
        }
    }
    }
    }
}

/** Font size and space between the tabs of [UnderlineTabs], from the roomiest to the tightest */
private val TabSizes = listOf(17.sp to 28.dp, 16.sp to 22.dp, 14.sp to 16.dp)

private fun Modifier.onPlacedAt(onPlace: (Float, Float) -> Unit): Modifier =
    this.then(Modifier.onGloballyPositioned { onPlace(it.positionInParent().x, it.size.width.toFloat()) })

/**
 * Pill tabs: the selected one sits on a filled pill. Counts (optional) show as small badges.
 */
@Composable
fun PillTabs(tabs: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, counts: List<Int?>? = null) {
    val c = Fluent.colors
    val shape = FluentShapes.pill
    val glide = Appearance.motion != Motion.Off
    // Store measured tab bounds in plain arrays and push updates via StateFlow so initial placement
    // never triggers redundant PillTabs recompositions.
    val spotX = remember(tabs.size) { FloatArray(tabs.size) }
    val spotW = remember(tabs.size) { FloatArray(tabs.size) }
    val spotReady = remember(tabs.size) { BooleanArray(tabs.size) }
    val targetFlow = remember(tabs.size) { MutableStateFlow<Pair<Float, Float>?>(null) }
    val glideX = remember { androidx.compose.animation.core.Animatable(0f) }
    val glideW = remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(selected, glide, tabs.size) {
        if (glide && selected in tabs.indices && spotReady[selected]) {
            targetFlow.value = spotX[selected] to spotW[selected]
        }
    }
    androidx.compose.runtime.LaunchedEffect(glide, tabs.size) {
        if (!glide) return@LaunchedEffect
        var snapped = false
        targetFlow.collectLatest { pair ->
            val (tx, tw) = pair ?: return@collectLatest
            if (!snapped) {
                snapped = true
                glideX.snapTo(tx)
                glideW.snapTo(tw)
            } else {
                val spec = FluentMotion.tweenStd<Float>(FluentMotion.BASE)
                coroutineScope {
                    launch { glideX.animateTo(tx, spec) }
                    launch { glideW.animateTo(tw, spec) }
                }
            }
        }
    }
    val pillFill = c.primaryFill(false, false)
    val pillBorder = c.primaryBorder(false)
    LeftToRight { rtl ->
    Box(modifier.cardSurface(shape).padding(4.dp)) {
        if (glide) {
            // Read animated X/W in drawBehind so pill glide frames never recompose PillTabs.
            Box(
                Modifier
                    .matchParentSize()
                    .drawBehind {
                        val w = glideW.value
                        if (w > 0f) {
                            val h = 34.dp.toPx().coerceAtMost(size.height)
                            val y = (size.height - h) / 2f
                            val r = h / 2f
                            drawRoundRect(
                                brush = pillFill,
                                topLeft = Offset(glideX.value, y),
                                size = Size(w, h),
                                cornerRadius = CornerRadius(r, r),
                            )
                            val strokeW = 1.dp.toPx()
                            drawRoundRect(
                                color = pillBorder,
                                topLeft = Offset(glideX.value + strokeW / 2f, y + strokeW / 2f),
                                size = Size((w - strokeW).coerceAtLeast(0f), (h - strokeW).coerceAtLeast(0f)),
                                cornerRadius = CornerRadius(r, r),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(strokeW),
                            )
                        }
                    },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            visual(tabs.size, rtl).forEach { i ->
                val text = tabs[i]
                val source = rememberInteraction()
                val hovered by source.collectIsHoveredAsState()
                val on = i == selected
                val everActiveState = remember { androidx.compose.runtime.mutableStateOf(on) }
                if ((hovered || on) && !everActiveState.value) everActiveState.value = true
                val everActive = glide && everActiveState.value
                val bgTarget = if (hovered && !on) c.subtleHover else Color.Transparent
                val fgTarget = if (on) c.primaryContent() else if (hovered) c.text else c.textSecondary
                val bgState = if (everActive) animateColorAsState(bgTarget, FluentMotion.tweenStd(180), label = "pillBg") else null
                val fgState = if (everActive) animateColorAsState(fgTarget, FluentMotion.tweenStd(200), label = "pillText") else null
                val fgProvider = remember(fgState, fgTarget) { { fgState?.value ?: fgTarget } }
                Row(
                    Modifier.height(34.dp)
                        .then(if (!glide) Modifier else Modifier.onPlacedAt { x, w ->
                            if (!spotReady[i] || spotX[i] != x || spotW[i] != w) {
                                spotX[i] = x
                                spotW[i] = w
                                spotReady[i] = true
                                if (i == selected) targetFlow.value = x to w
                            }
                        })
                        .clip(shape)
                        .then(if (!glide && on) Modifier.background(pillFill).hairBorder(pillBorder, shape) else Modifier)
                        .drawBehind {
                            val col = bgState?.value ?: bgTarget
                            if (col.alpha > 0f) drawRect(col)
                        }
                        .semantics { this.selected = on }
                        .fluentClickable(source, true, shape, Role.Tab) { onSelect(i) }.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FText(text, colorProvider = fgProvider, style = Fluent.type.bodyStrong, maxLines = 1, softWrap = false)
                    counts?.getOrNull(i)?.let { n ->
                        Box(Modifier.width(8.dp))
                        val pillBadgeBg = remember(on, c.control, fgState, fgTarget) {
                            { if (on) (fgState?.value ?: fgTarget).copy(alpha = 0.16f) else c.control }
                        }
                        Box(Modifier.clip(FluentShapes.pill).drawBehind { drawRect(pillBadgeBg()) }.padding(horizontal = 7.dp, vertical = 1.dp)) {
                            FText(n.toString(), colorProvider = fgProvider, style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, softWrap = false, translate = false)
                        }
                    }
                }
            }
        }
    }
    }
}

/**
 * The surface of a card: one solid fill and no outline, a grey panel on the black page (the way Apple TV draws a grouped list). [hovered]: the lighter grey of the
 * pointer being over it.
 */
@Composable
fun Modifier.cardSurface(shape: androidx.compose.ui.graphics.Shape, hovered: Boolean = false): Modifier {
    val c = Fluent.colors
    return this.background(if (hovered) c.cardHover else c.card, shape)
}

/** Whether drop shadows are allowed under the active graphics capability policy and Low-end PC mode */
fun fluentShadowsAllowed(): Boolean =
    com.lagradost.desktop.platform.Graphics.policy.shadowsAllowed && !Appearance.light

/**
 * Drop shadow gated by [fluentShadowsAllowed]. Returns [this] unchanged when shadows are disabled
 * (safe graphics, automatic fallback, or Low-end PC mode) or when [elevation] is non-positive.
 */
@Composable
fun Modifier.fluentShadow(
    elevation: Dp,
    shape: androidx.compose.ui.graphics.Shape = androidx.compose.ui.graphics.RectangleShape,
    clip: Boolean = elevation > 0.dp,
    ambientColor: Color = androidx.compose.ui.graphics.DefaultShadowColor,
    spotColor: Color = androidx.compose.ui.graphics.DefaultShadowColor,
): Modifier =
    if (elevation > 0.dp && fluentShadowsAllowed()) {
        this.shadow(elevation, shape, clip = clip, ambientColor = ambientColor, spotColor = spotColor)
    } else {
        this
    }

/** A raised glass surface: translucent layer, hairline edge, soft shadow */
@Composable
fun Modifier.glass(radius: Dp = FluentShapes.card, elevation: Dp = 0.dp, strong: Boolean = false): Modifier {
    val c = Fluent.colors
    val shape = RoundedCornerShape(radius)
    val raised = strong || elevation > 0.dp
    return this
        .fluentShadow(elevation, shape, clip = false)
        .clip(shape)
        .then(if (raised) Modifier.background(c.flyout, shape).hairBorder(c.stroke, shape) else Modifier.cardSurface(shape))
}

/** Icon, title, text and an optional action: for empty lists and failures */
@Composable
fun EmptyState(glyph: String, title: String, text: String? = null, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) {
    val c = Fluent.colors
    Column(modifier.reveal("empty/" + title, 40, rise = 16.dp).fillMaxWidth().padding(vertical = 56.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // a large quiet icon in grey, nothing around it
        Icon(glyph, size = 48.dp, tint = c.textTertiary)
        Box(Modifier.height(20.dp))
        FText(title, style = Fluent.type.subtitle.copy(fontWeight = FontWeight.Bold, fontSize = 22.sp), maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (text != null) FText(text, color = c.textSecondary, maxLines = 4, modifier = Modifier.padding(top = 8.dp).widthIn(max = 480.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Box(Modifier.height(22.dp))
        action()
    }
}

/** A big outlined rank number behind the left edge of a poster (top lists) */
@Composable
fun RankedPoster(rank: Int, width: Dp, content: @Composable () -> Unit) {
    val c = Fluent.colors
    val numberWidth = width * 0.62f
    Box(Modifier.width(numberWidth + width * 0.78f)) {
        FText(
            rank.toString(),
            Modifier.align(Alignment.BottomStart).offset(y = 18.dp),
            style = TextStyle(
                fontFamily = Fluent.type.title.fontFamily, fontWeight = FontWeight.Black, fontSize = (width.value * 0.95f).sp,
                lineHeight = (width.value * 0.95f).sp,
                drawStyle = Stroke(width = 3f),
            ),
            color = c.textSecondary,
            maxLines = 1, softWrap = false,
        )
        Box(Modifier.align(Alignment.TopEnd).width(width * 0.78f)) { content() }
    }
}

private val FeaturedStripShape = RoundedCornerShape(14.dp)
private val FeaturedStripScrim = Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color(0xCC000000))

/**
 * The active slide expands to show its title and progress. Hover brightens a preview
 * without moving any of the other click targets under the pointer.
 */
@Composable
fun FeaturedStrip(count: Int, selected: Int, progress: () -> Float, image: (Int) -> Pair<String?, Map<String, String>?>, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, label: (Int) -> String = { "" }, maxWidth: Dp = Dp.Infinity) {
    val spec = FluentMotion.tweenStd<Dp>(220)
    // the shape of each picture, once it has loaded (kept for the run: going back to Home does not make the slices jump)
    val ratios = remember { mutableStateMapOf<String, Float>() }
    val gap = 8.dp
    // a landscape picture is a wide slice, a portrait one a narrow slice; when the lot would be wider than the room the hero has, the closed ones narrow down
    fun base(i: Int): Dp = if ((image(i).first?.let { ratios[it] } ?: 0f) > 1.15f) 100.dp else 54.dp
    val others = (0 until count).filter { it != selected }.sumOf { base(it).value.toDouble() }.toFloat()
    val room = (maxWidth - 168.dp - gap * (count - 1)).coerceAtLeast(0.dp)
    val squeeze = if (others <= 0f || maxWidth == Dp.Infinity) 1f else (room.value / others).coerceIn(0.5f, 1f)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until count) {
            val on = i == selected
            val source = rememberInteraction()
            val hovered by source.collectIsHoveredAsState()
            val closed = base(i) * squeeze
            val width = animateDpAsState(if (on) 168.dp else closed, spec, label = "stripW")
            val dimState = animateFloatAsState(if (on) 0f else if (hovered) 0.2f else 0.45f, FluentMotion.tweenIn(140), label = "stripDim")
            val shape = FeaturedStripShape
            val (url, headers) = image(i)
            val title = label(i)
            val onSize = remember(url) { { w: Int, h: Int -> if (url != null && h > 0) ratios[url] = w.toFloat() / h } }
            Box(
                Modifier.height(64.dp)
                    // Read the animated width in layout so a slide change doesn't recompose every image each frame.
                    .layout { measurable, constraints ->
                        val px = constraints.constrainWidth(width.value.roundToPx())
                        val child = measurable.measure(constraints.copy(minWidth = px, maxWidth = px))
                        layout(px, child.height) { child.place(0, 0) }
                    }
                    .semantics {
                        if (title.isNotBlank()) contentDescription = title
                        this.selected = on
                    }
                    .clip(shape).background(Color(0xFF15161A))
                    .hairBorder(if (on) Color(0x80FFFFFF) else Color(0x24FFFFFF), shape)
                    .fluentClickable(source, true, shape, Role.Button) { onSelect(i) },
            ) {
                RemoteImage(url, headers, null, Modifier.fillMaxSize(), ContentScale.Crop, onSize = onSize)
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = dimState.value }.background(Color.Black))
                if (on) {
                    Box(Modifier.fillMaxSize().background(FeaturedStripScrim))
                    title.takeIf { it.isNotBlank() }?.let { name ->
                        FText(name, style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), color = Color.White, maxLines = 1, modifier = Modifier.align(Alignment.BottomStart).padding(start = 12.dp, end = 12.dp, bottom = 15.dp))
                    }
                    // the line floats inside the slice: on the bottom row it ran into the 1 px edge and its ends into the rounded corners
                    Box(Modifier.align(Alignment.BottomStart).padding(start = 12.dp, end = 12.dp, bottom = 8.dp).fillMaxWidth().height(2.dp).drawBehind {
                        drawRoundRect(Color(0x40FFFFFF), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2))
                        drawRoundRect(Color.White, size = androidx.compose.ui.geometry.Size(size.width * progress().coerceIn(0f, 1f), size.height), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2))
                    })
                }
            }
        }
    }
}

/** Circle icon button on artwork (favourite, trailer, more) */
@Composable
fun GlassCircleButton(glyph: String, tooltip: String, onClick: () -> Unit, modifier: Modifier = Modifier, active: Boolean = false, size: Dp = 44.dp, edge: Boolean = true) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    var everHovered by remember { androidx.compose.runtime.mutableStateOf(false) }
    if (hovered && !everHovered) everHovered = true
    // translucent grey with nothing round it (the Apple TV second button)
    val glassTarget = if (hovered) Color(0x99505058) else Color(0x80505058)
    val glassState = if (everHovered && !active) animateColorAsState(glassTarget, FluentMotion.tweenStd(140), label = "glassCircle") else null
    val activeFill = if (active) c.primaryFill(hovered, pressed) else null
    Tooltip(tooltip) {
        Box(
            modifier.size(size).iconLabel(tooltip)
                .clip(CircleShape)
                .let { m ->
                    if (activeFill != null) m.background(activeFill, CircleShape)
                    else m.drawBehind { drawCircle(glassState?.value ?: glassTarget) }
                }
                .let { if (edge && active) it.hairBorder(c.primaryBorder(hovered), CircleShape) else it }
                .fluentClickable(source, true, CircleShape, Role.Button, onClick),
            contentAlignment = Alignment.Center,
        ) {
            // a glyph that changes (bookmark -> bookmarked, bell -> ringing) pops in on a spring instead of switching
            androidx.compose.animation.AnimatedContent(
                glyph,
                transitionSpec = {
                    (androidx.compose.animation.scaleIn(androidx.compose.animation.core.spring(0.45f, 600f), initialScale = 0.3f) + androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(120))) togetherWith
                        androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(80))
                },
                label = "glassGlyph",
            ) { g -> Icon(g, size = 16.dp, tint = if (active) c.primaryContent() else Color.White) }
        }
    }
}

/**
 * The colour of a scrim over artwork that carries white text: the page colour in a dark theme (the picture melts into the page), black in Light mode
 * (a scrim of the light page colour left the white genres and story of the banners unreadable)
 */
val FluentColors.artScrim: Color get() = if (dark) bg else Color.Black

/**
 * A soft shadow under a card in Light mode: white on pale grey needs one to read as raised (a premium light interface is made of layers, not of lines).
 * Nothing in a dark theme, where a shadow is invisible, and nothing in the light look of a weak PC.
 */
@Composable
fun Modifier.lightShadow(shape: androidx.compose.ui.graphics.Shape, elevation: Dp = 2.dp): Modifier =
    if (Fluent.colors.dark || !fluentShadowsAllowed()) this
    else this.shadow(elevation, shape, clip = false, ambientColor = Color(0x12000000), spotColor = Color(0x26000000))

/**
 * Pill button for artwork: primary (uses button style & colour) or frosted glass. [onImage] false: the secondary one is a plain control of the theme
 * (the frosted one is white text on a see-through black: unreadable on the light page of Light mode)
 */
@Composable
fun PillButton(
    text: String,
    glyph: String?,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 44.dp,
    onImage: Boolean = true,
    onArt: Boolean = false,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    val c = Fluent.colors
    val active = enabled && !busy
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    var everPressed by remember { androidx.compose.runtime.mutableStateOf(false) }
    if (pressed && !everPressed) everPressed = true
    val scaleState = if (everPressed) animateFloatAsState(if (pressed && active) 0.97f else 1f, FluentMotion.tweenIn(120), label = "pillScale") else null
    val shape = FluentShapes.pill
    val plain = !primary && !onImage
    // a primary button over a billboard or hero picture: white with dark text in the light theme too (it was a dark pill on the dark picture)
    val white = primary && onArt && c.whiteOverArt()
    val fg = when {
        !active -> if (white || (!primary && onImage)) Color.White.copy(alpha = 0.45f) else c.textDisabled
        white -> Color(0xFF0B0B0F)
        primary -> c.primaryContent()
        plain -> c.text
        else -> Color.White
    }
    val fill: androidx.compose.ui.graphics.Brush = when {
        !active -> if (white || (!primary && onImage)) SolidColor(Color(0x55505058)) else SolidColor(c.controlDisabled)
        white -> SolidColor(Color.White.copy(alpha = if (pressed) 0.82f else if (hovered) 0.92f else 1f))
        primary -> c.primaryFill(hovered, pressed)
        plain -> SolidColor(if (hovered) c.controlHover else c.control)
        else -> {
            // over artwork: translucent grey, as Apple TV draws its second buttons, with nothing round it
            SolidColor(if (hovered) Color(0x99505058) else Color(0x80505058))
        }
    }
    val stroke = when {
        !active -> if (plain || primary) c.stroke else Color.Transparent
        primary -> c.primaryBorder(hovered)
        else -> Color.Transparent
    }
    Row(
        modifier.height(height)
            .then(if (scaleState == null) Modifier else Modifier.graphicsLayer { val s = scaleState.value; scaleX = s; scaleY = s })
            .background(fill, shape)
            .hairBorder(stroke, shape)
            .fluentClickable(source, active, shape, Role.Button, onClick)
            .padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            ProgressRing(size = 15.dp, strokeWidth = 2.dp, color = c.accent)
            Box(Modifier.width(10.dp))
        } else if (glyph != null) {
            Icon(glyph, size = 16.dp, tint = fg)
            Box(Modifier.width(10.dp))
        }
        FText(text, style = Fluent.type.bodyStrong, color = fg, maxLines = 1, softWrap = false)
    }
}

/** Small pill label on artwork */
@Composable
fun ArtChip(text: String, accent: Boolean = false) {
    Box(
        // a thin outlined tag (an age rating, a type): no fill, no accent
        Modifier.hairBorder(Color.White.copy(alpha = if (accent) 0.7f else 0.45f), FluentShapes.pill)
            .padding(horizontal = 9.dp, vertical = 2.dp),
    ) { FText(text, style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), color = Color.White.copy(alpha = if (accent) 1f else 0.85f), maxLines = 1, softWrap = false) }
}

/**
 * A line of news that belongs to the page (a service that is down, a list shown from the last time it loaded), not a toast that goes: a warning
 * mark, the words, and an optional button on the right.
 */
@Composable
fun NoticeBar(message: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    val c = Fluent.colors
    val shape = FluentShapes.cardShape
    Row(
        modifier.fillMaxWidth().cardSurface(shape).padding(start = 16.dp, end = if (action != null) 8.dp else 16.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Warning, size = 16.dp, tint = c.caution)
        FText(message, Modifier.weight(1f), style = Fluent.type.body, color = c.textSecondary, maxLines = 3)
        if (action != null) Button(action, onAction, height = 32.dp)
    }
}
