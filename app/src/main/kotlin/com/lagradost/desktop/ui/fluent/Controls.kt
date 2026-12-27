@file:OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)

package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import com.lagradost.cloudstream4.theme.LocalSharedInfiniteTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** True after the last input was the keyboard: focus rings are only drawn then */
object InputMode {
    var keyboard by mutableStateOf(false)

    /** The last press was a finger (a real touch event, or a mouse event Windows made from one) */
    var touchscreen by mutableStateOf(false)

    /** The touch layout: the title bar of a maximised window stays (there is no pointer to bring it back) */
    val touchUi: Boolean get() = Appearance.touchSwipes == TouchSwipes.On || (Appearance.touchSwipes == TouchSwipes.Auto && touchscreen)

    /** When the user last pressed, turned the wheel or typed (work nobody asked for waits until they stop) */
    @Volatile
    var lastInputAt = 0L

    private val focusedTextBoxes = java.util.Collections.synchronizedSet(mutableSetOf<Any>())

    /** True while a TextBox holds keyboard focus (arrow keys move the caret rather than switching to keyboard-focus navigation). */
    val textInputFocused: Boolean get() = focusedTextBoxes.isNotEmpty()

    internal fun setTextInputFocused(token: Any, focused: Boolean) {
        if (focused) focusedTextBoxes.add(token) else focusedTextBoxes.remove(token)
    }
}

@Composable
fun FText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = Fluent.type.body,
    color: Color = Fluent.colors.text,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    textAlign: TextAlign? = null,
    softWrap: Boolean = true,
    minLines: Int = 1,
    /** Set false for dynamic untranslated data (movie titles, synopses, actor names) so non-English locales skip Tr.t() LRU/regex lookup while keeping RTL alignment. */
    translate: Boolean = true,
) {
    // a line follows the direction of its own first letter (an English title inside an Arabic page keeps its "!" at its end); in a right-to-left
    // page a line without an alignment of its own is flush right, so English and Arabic lines stand on the same edge
    val rtlPage = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    // the screens are written in English; this is the one place where their words become the language of the app
    val shown = if (translate) com.lagradost.desktop.i18n.Tr.t(text) else text
    val resolvedStyle = remember(style, color, textAlign, rtlPage) {
        style.copy(
            color = color,
            textAlign = textAlign ?: if (rtlPage && style.textAlign == TextAlign.Unspecified) TextAlign.Right else TextAlign.Unspecified,
            textDirection = if (style.textDirection == androidx.compose.ui.text.style.TextDirection.Unspecified) androidx.compose.ui.text.style.TextDirection.Content else style.textDirection,
        )
    }
    BasicText(
        shown,
        modifier,
        style = resolvedStyle,
        // A non-null callback forces the annotated layout path even for a plain label.
        onTextLayout = TextAudit.watcher(shown, maxLines),
        maxLines = maxLines,
        minLines = minLines,
        overflow = overflow,
        softWrap = softWrap,
    )
}

/** Draw-phase animated text color variant: avoids recomposition on every frame of hover/selection color fades. */
@Composable
fun FText(
    text: String,
    colorProvider: () -> Color,
    modifier: Modifier = Modifier,
    style: TextStyle = Fluent.type.body,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    textAlign: TextAlign? = null,
    softWrap: Boolean = true,
    minLines: Int = 1,
    translate: Boolean = true,
) {
    val rtlPage = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val shown = if (translate) com.lagradost.desktop.i18n.Tr.t(text) else text
    val resolvedStyle = remember(style, textAlign, rtlPage) {
        style.copy(
            textAlign = textAlign ?: if (rtlPage && style.textAlign == TextAlign.Unspecified) TextAlign.Right else TextAlign.Unspecified,
            textDirection = if (style.textDirection == androidx.compose.ui.text.style.TextDirection.Unspecified) androidx.compose.ui.text.style.TextDirection.Content else style.textDirection,
        )
    }
    BasicText(
        shown,
        modifier,
        style = resolvedStyle,
        color = colorProvider,
        onTextLayout = TextAudit.watcher(shown, maxLines),
        maxLines = maxLines,
        minLines = minLines,
        overflow = overflow,
        softWrap = softWrap,
    )
}

@Composable
fun FText(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    style: TextStyle = Fluent.type.body,
    color: Color = Fluent.colors.text,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    val resolvedStyle = remember(style, color) { style.copy(color = color) }
    BasicText(text, modifier, style = resolvedStyle, maxLines = maxLines, overflow = overflow)
}

// ---------------------------------------------------------------------------------------------
// Interaction helpers
// ---------------------------------------------------------------------------------------------

/** Hover/press/focus of one control, plus the keyboard focus ring */
@Composable
fun rememberInteraction(): MutableInteractionSource = remember { MutableInteractionSource() }

/** The Fluent focus visual: a 2 dp ring that is only drawn when the keyboard moved the focus (read in draw phase to avoid app-wide recomposition on mouse/keyboard switch). */
@Composable
fun Modifier.focusRing(source: MutableInteractionSource, shape: Shape = RoundedCornerShape(FluentShapes.control)): Modifier {
    val focusedState = if (source is PosterInteractions) source.focused else source.collectIsFocusedAsState()
    val ringColor = Fluent.colors.text
    val inner = Fluent.colors.bg
    return this.drawWithContent {
        drawContent()
        if (focusedState.value && InputMode.keyboard) {
            // Keep both edges inside the clip, including on round buttons over bright video.
            val margin = 2.dp.toPx().coerceAtMost(size.minDimension / 4f)
            inset(margin) {
                val outline = shape.createOutline(size, layoutDirection, this)
                drawOutline(outline, inner, style = Stroke(margin * 2f))
                drawOutline(outline, ringColor, style = Stroke(margin))
            }
        }
    }
}

/** A click that also reports hover/press, with the keyboard focus ring */
@Composable
fun Modifier.fluentClickable(
    source: MutableInteractionSource,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(FluentShapes.control),
    role: Role? = Role.Button,
    onClick: () -> Unit,
): Modifier = this
    .focusRing(source, shape)
    .hoverable(source, enabled)
    .clickable(source, null, enabled, role = role, onClick = onClick)

/** Right-click handler (reports the pointer position inside the element) */
@Composable
fun Modifier.onSecondaryClick(onClick: (Offset) -> Unit): Modifier {
    val current by rememberUpdatedState(onClick)
    return this.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                    val change = event.changes.first()
                    change.consume()
                    current(change.position)
                }
            }
        }
    }
}

/** Double click handler that does not consume the first press (the single click still fires) */
@Composable
fun Modifier.onDoubleClick(onDoubleClick: () -> Unit): Modifier {
    val current by rememberUpdatedState(onDoubleClick)
    return this.pointerInput(Unit) {
        awaitPointerEventScope {
            var last = 0L
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Release && event.button == PointerButton.Primary) {
                    val now = System.currentTimeMillis()
                    if (now - last < 350) {
                        last = 0
                        current()
                    } else last = now
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Buttons
// ---------------------------------------------------------------------------------------------

enum class ButtonKind { Standard, Accent, Subtle }

/** Solid fill brush for accent buttons, following [FluentColors.button] (no gradients) */
fun FluentColors.accentBrush(hovered: Boolean = false, pressed: Boolean = false): Brush {
    val tuned = when {
        pressed -> androidx.compose.ui.graphics.lerp(button, Color.Black, 0.16f)
        hovered -> androidx.compose.ui.graphics.lerp(button, Color.White, 0.12f)
        else -> button
    }
    return SolidColor(tuned)
}

private fun useDefaultWhitePrimary(): Boolean =
    FluentSettings.buttonColorOverride == null && Appearance.buttonStyle == ButtonStyle.White

/**
 * The default primary button is the text colour (white on the dark page, near black on the light one). Over a picture (a billboard, a hero) the picture
 * is dark in both modes, so there it stays white; any other button style keeps its own colours.
 */
fun FluentColors.whiteOverArt(): Boolean = !dark && useDefaultWhitePrimary()

/** Primary fill brush for main action buttons (Watch now, Play), selected chips and active pills */
fun FluentColors.primaryFill(hovered: Boolean = false, pressed: Boolean = false): Brush = when {
    useDefaultWhitePrimary() -> SolidColor(text.copy(alpha = if (pressed) 0.82f else if (hovered) 0.92f else 1f))
    Appearance.buttonStyle == ButtonStyle.Glass -> SolidColor(button.copy(alpha = if (pressed) 0.22f else if (hovered) 0.36f else 0.26f))
    else -> accentBrush(hovered, pressed)
}

fun FluentColors.primaryContent(): Color = when {
    useDefaultWhitePrimary() -> if (dark) Color(0xFF0B0B0F) else Color.White
    Appearance.buttonStyle == ButtonStyle.Glass -> if (dark) Color.White else accentText
    else -> onButton
}

fun FluentColors.primaryBorder(hovered: Boolean = false): Color = when {
    useDefaultWhitePrimary() -> Color.Transparent
    Appearance.buttonStyle == ButtonStyle.Glass -> button.copy(alpha = if (hovered) 0.85f else 0.65f)
    else -> Color.Transparent
}

@Composable
fun Button(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.Standard,
    icon: String? = null,
    enabled: Boolean = true,
    height: Dp = 32.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp),
) {
    ButtonBase(onClick, modifier, kind, enabled, height, contentPadding) { color ->
        if (icon != null) {
            Icon(icon, size = 16.dp, tint = color)
            if (text.isNotEmpty()) Box(Modifier.width(8.dp))
        }
        if (text.isNotEmpty()) FText(text, style = Fluent.type.body, color = color, maxLines = 1, softWrap = false)
    }
}

@Composable
fun ButtonBase(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.Standard,
    enabled: Boolean = true,
    height: Dp = 32.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp),
    content: @Composable RowScope.(Color) -> Unit,
) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val shape = FluentShapes.pill
    // the flat fills glide between rest, hover and press instead of switching; a press gives way a little (a spring, so it comes back with a touch of overshoot)
    val flat: Color? = when (kind) {
        ButtonKind.Standard -> when {
            !enabled -> c.controlDisabled
            pressed -> c.controlPressed
            hovered -> c.controlHover
            else -> c.control
        }
        ButtonKind.Accent -> null
        ButtonKind.Subtle -> when {
            !enabled -> Color.Transparent
            pressed -> c.subtlePressed
            hovered -> c.subtleHover
            else -> Color.Transparent
        }
    }
    val animate = Appearance.motion != Motion.Off
    var everHovered by remember { mutableStateOf(false) }
    var everPressed by remember { mutableStateOf(false) }
    if ((hovered || pressed) && !everHovered) everHovered = true
    if (pressed && !everPressed) everPressed = true
    val flatNowState = if (animate && flat != null && everHovered) animateColorAsState(flat, FluentMotion.tweenStd(110), label = "buttonFill") else null
    // the main action is the same flat white pill as Play and Watch now everywhere (primaryFill follows the Settings > Look > Play button choice)
    val accentFill: Brush? = if (flat != null) null else if (!enabled) SolidColor(c.controlDisabled) else c.primaryFill(hovered, pressed)
    val giveState = if (animate && everPressed) androidx.compose.animation.core.animateFloatAsState(
        if (pressed && enabled) 0.965f else 1f,
        FluentMotion.springPress(), label = "buttonGive",
    ) else null
    val content0 = when {
        !enabled -> c.textDisabled
        kind == ButtonKind.Accent -> c.primaryContent()
        pressed -> c.textSecondary
        else -> c.text
    }
    val stroke = when (kind) {
        ButtonKind.Standard -> c.stroke
        ButtonKind.Accent -> c.primaryBorder(hovered)
        ButtonKind.Subtle -> Color.Transparent
    }
    Row(
        modifier
            .then(if (giveState == null) Modifier else Modifier.graphicsLayer { val s = giveState.value; scaleX = s; scaleY = s })
            .heightIn(min = height)
            .height(height)
            .clip(shape)
            .let { m -> when {
                accentFill != null -> m.background(accentFill)
                flatNowState != null -> m.drawBehind { drawRect(flatNowState.value) }
                flat != null && flat.alpha > 0f -> m.background(flat)
                else -> m
            } }
            .then(if (stroke.alpha > 0f) Modifier.hairBorder(stroke, shape) else Modifier)
            .fluentClickable(source, enabled, shape, Role.Button, onClick)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) { content(content0) }
}

/**
 * Back looks the same everywhere: one arrow size, a [bar] button on the bars over the pages (the window's title bar, the top bar, the floating bar)
 * and a [player] round button in the player, the size of its other controls. They were 30, 32, 40 and 42 dp with 14 to 19 dp arrows.
 */
object BackMetrics {
    val bar = 32.dp
    val player = 40.dp
    val icon = 16.dp
}

/** Expose an icon's translated tooltip to keyboard and screen reader users. */
internal fun Modifier.iconLabel(label: String?): Modifier {
    if (label.isNullOrBlank()) return this
    val translated = com.lagradost.desktop.i18n.Tr.t(label)
    return semantics { contentDescription = translated }
}

/** Square icon-only button (subtle by default) */
@Composable
fun IconButton(
    glyph: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tooltip: String? = null,
    kind: ButtonKind = ButtonKind.Subtle,
    size: Dp = 32.dp,
    iconSize: Dp = 16.dp,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val btn = @Composable {
        ButtonBase(onClick, modifier.width(size).iconLabel(tooltip), kind, enabled, size, PaddingValues(0.dp)) { color ->
            Icon(glyph, size = iconSize, tint = tint ?: color)
        }
    }
    if (tooltip != null) Tooltip(tooltip) { btn() } else btn()
}

@Composable
fun Tooltip(text: String, side: Boolean = false, translate: Boolean = true, content: @Composable () -> Unit) {
    val c = Fluent.colors
    TooltipArea(
        tooltip = {
            Box(
                Modifier
                    .background(c.flyout, RoundedCornerShape(FluentShapes.control))
                    .hairBorder(c.strokeStrong.copy(alpha = 0.4f), RoundedCornerShape(FluentShapes.control))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) { FText(text, style = Fluent.type.caption, color = c.text, maxLines = 4, translate = translate) }
        },
        delayMillis = 500,
        // side: beside the control, centred on it (the dock's icons: the tip under the pointer covered the next icon)
        tooltipPlacement = if (side) TooltipPlacement.ComponentRect(anchor = Alignment.CenterEnd, alignment = Alignment.CenterEnd, offset = DpOffset(10.dp, 0.dp)) else CursorFlip,
        content = content,
    )
}

// ---------------------------------------------------------------------------------------------
// Toggle, check box
// ---------------------------------------------------------------------------------------------

private val ToggleSwitchShape = RoundedCornerShape(10.dp)

@Composable
fun ToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val initialChecked = remember { checked }
    var everAnimated by remember { mutableStateOf(false) }
    if ((hovered || pressed || checked != initialChecked) && !everAnimated) everAnimated = true
    val knobTarget = when {
        pressed -> 17.dp
        hovered -> 14.dp
        else -> 12.dp
    }
    val xTarget = if (checked) 40.dp - 4.dp - knobTarget else 4.dp
    val fillTarget = when {
        !enabled -> if (checked) c.controlDisabled else Color.Transparent
        checked -> if (pressed) c.accentPressed else if (hovered) c.accentHover else c.accent
        else -> if (hovered) c.controlHover else c.control
    }
    val knobState = if (everAnimated) animateDpAsState(knobTarget, FluentMotion.tweenStd(FluentMotion.FAST), label = "switchKnob") else null
    val xState = if (everAnimated) animateDpAsState(xTarget, FluentMotion.tweenStd(FluentMotion.BASE), label = "switchX") else null
    val fillState = if (everAnimated) animateColorAsState(fillTarget, FluentMotion.tweenStd(FluentMotion.FAST), label = "switchFill") else null
    val borderColor = if (checked) Color.Transparent else if (enabled) c.textSecondary else c.textDisabled
    val knobColor = if (checked) c.onAccent else if (enabled) c.textSecondary else c.textDisabled
    Box(
        modifier
            .size(40.dp, 20.dp)
            .drawBehind {
                val fill = fillState?.value ?: fillTarget
                val r = size.height / 2f
                if (fill.alpha > 0f) {
                    drawRoundRect(color = fill, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
                }
                if (borderColor.alpha > 0f) {
                    val sw = 1.dp.toPx()
                    drawRoundRect(
                        color = borderColor,
                        topLeft = androidx.compose.ui.geometry.Offset(sw / 2f, sw / 2f),
                        size = androidx.compose.ui.geometry.Size(size.width - sw, size.height - sw),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(sw),
                    )
                }
                val knobPx = (knobState?.value ?: knobTarget).toPx()
                val xPx = (xState?.value ?: xTarget).toPx()
                val radius = knobPx / 2f
                val cx = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) {
                    size.width - xPx - radius
                } else {
                    xPx + radius
                }
                drawCircle(
                    color = knobColor,
                    radius = radius,
                    center = androidx.compose.ui.geometry.Offset(cx, size.height / 2f),
                )
            }
            .semantics { toggleableState = ToggleableState(checked) }
            .fluentClickable(source, enabled, ToggleSwitchShape, Role.Switch) { onCheckedChange(!checked) },
    )
}

@Composable
fun CheckBox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(FluentShapes.check)
    Row(
        modifier.semantics { toggleableState = ToggleableState(checked) }.fluentClickable(source, enabled, shape, Role.Checkbox) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(20.dp)
                .background(if (checked) c.accent else if (hovered) c.controlHover else c.control, shape)
                .hairBorder(if (checked) Color.Transparent else c.textSecondary, shape),
            contentAlignment = Alignment.Center,
        ) { if (checked) Icon(Icons.Check, size = 12.dp, tint = c.onAccent) }
        if (label != null) {
            Box(Modifier.width(8.dp))
            FText(label, color = if (enabled) c.text else c.textDisabled)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Text box
// ---------------------------------------------------------------------------------------------

@Composable
fun TextBox(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    leadingIcon: String? = null,
    singleLine: Boolean = true,
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null,
    onSubmit: (() -> Unit)? = null,
    onKey: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean)? = null,
    onFocusChange: ((Boolean) -> Unit)? = null,
    height: Dp = 32.dp,
    clearable: Boolean = true,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
    /** rounded ends and an accent ring when focused (search boxes) */
    pill: Boolean = false,
) {
    val c = Fluent.colors
    var focused by remember { mutableStateOf(false) }
    val focusToken = remember { Any() }
    androidx.compose.runtime.DisposableEffect(focusToken) {
        onDispose { InputMode.setTextInputFocused(focusToken, false) }
    }
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    // every text box is a pill (a taller multi-line one a rounded rectangle) with a neutral ring when it has the focus: the same ring the keyboard focus uses
    val shape = if (singleLine || pill) FluentShapes.pill else RoundedCornerShape(FluentShapes.card)
    val fill = when {
        !enabled -> c.controlDisabled
        focused -> if (c.dark) c.flyout else Color.White
        hovered -> c.controlHover
        else -> c.control
    }
    val ring by androidx.compose.animation.animateColorAsState(if (focused) c.text.copy(alpha = 0.72f) else c.stroke, FluentMotion.tweenStd(FluentMotion.FAST), label = "textBoxRing")
    Box(
        modifier
            .heightIn(min = height)
            .background(fill, shape)
            .border(if (focused) 1.5.dp else androidx.compose.ui.unit.Dp.Hairline, ring, shape)
            .hoverable(source),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            if (leadingIcon != null) {
                Icon(leadingIcon, size = 15.dp, tint = if (focused) c.text else c.textSecondary)
                Box(Modifier.width(8.dp))
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    FText(placeholder, color = c.textTertiary, maxLines = 1)
                }
                // a box that opens with text in it (the search box when you come back to Home) has its caret after the text, as in any app: the plain String overload
                // starts every box with the caret before the first letter, so what you typed next went in front of the old text
                var edit by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(value, androidx.compose.ui.text.TextRange(value.length))) }
                val shown = if (edit.text == value) edit else androidx.compose.ui.text.input.TextFieldValue(value, androidx.compose.ui.text.TextRange(value.length))
                BasicTextField(
                    value = shown,
                    onValueChange = { next -> edit = next; if (next.text != value) onValueChange(next.text) },
                    enabled = enabled,
                    singleLine = singleLine,
                    textStyle = Fluent.type.body.copy(color = c.text),
                    cursorBrush = SolidColor(c.text),
                    visualTransformation = visualTransformation,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSubmit?.invoke() }, onDone = { onSubmit?.invoke() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
                        .onFocusChanged {
                            focused = it.isFocused
                            InputMode.setTextInputFocused(focusToken, it.isFocused)
                            onFocusChange?.invoke(it.isFocused)
                        }
                        .onPreviewKeyEvent { event ->
                            if (onKey != null && onKey(event)) return@onPreviewKeyEvent true
                            if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter) && onSubmit != null) {
                                onSubmit(); true
                            } else false
                        },
                )
            }
            if (clearable && value.isNotEmpty() && enabled) {
                IconButton(Icons.Close, { onValueChange("") }, tooltip = "Clear", size = 24.dp, iconSize = 10.dp, tint = if (focused || hovered) c.textSecondary else c.textTertiary)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Progress
// ---------------------------------------------------------------------------------------------

/** Sample changing progress during drawing so ticks require no measurement or composition. */
@Composable
internal fun ProgressBar(progress: () -> Float, modifier: Modifier = Modifier, height: Dp = 3.dp, color: Color = Fluent.colors.accent) {
    val track = Fluent.colors.strokeStrong.copy(alpha = 0.25f)
    Box(modifier.fillMaxWidth().height(height).drawBehind {
        val radius = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
        drawRoundRect(track, cornerRadius = radius)
        val width = size.width * progress().coerceIn(0f, 1f)
        val x = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) size.width - width else 0f
        if (width > 0f) drawRoundRect(color, Offset(x, 0f), Size(width, size.height), radius)
    })
}

@Composable
fun ProgressBar(progress: Float?, modifier: Modifier = Modifier, height: Dp = 3.dp, color: Color = Fluent.colors.accent) {
    if (progress != null) {
        ProgressBar({ progress }, modifier, height, color)
    } else {
        val c = Fluent.colors
        val shape = RoundedCornerShape(height)
        val tState = rememberPolicyInfiniteFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart),
            staticValue = 0.4f,
            label = "ProgressBarIndeterminate",
        )
        Box(
            modifier.fillMaxWidth().height(height).clip(shape).background(c.strokeStrong.copy(alpha = 0.25f)).drawWithContent {
                val t = tState.value
                val w = size.width
                val start = (t * 1.6f - 0.3f) * w
                drawRoundRect(
                    color, Offset(start.coerceAtLeast(0f), 0f),
                    Size((minOf(start + w * 0.3f, w) - start.coerceAtLeast(0f)).coerceAtLeast(0f), size.height),
                    androidx.compose.ui.geometry.CornerRadius(size.height / 2),
                )
            },
        )
    }
}

@Composable
fun ProgressRing(modifier: Modifier = Modifier, size: Dp = 32.dp, strokeWidth: Dp = 3.dp, color: Color = Fluent.colors.accent) {
    val rotationState = rememberPolicyInfiniteFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
        staticValue = -90f,
        label = "ProgressRingRotation",
    )
    val sweepState = rememberPolicyInfiniteFloat(
        initialValue = 20f,
        targetValue = 250f,
        animationSpec = infiniteRepeatable(tween(1100, easing = androidx.compose.animation.core.FastOutSlowInEasing), RepeatMode.Reverse),
        staticValue = 180f,
        label = "ProgressRingSweep",
    )
    Box(
        modifier.size(size).drawWithContent {
            val sw = strokeWidth.toPx()
            drawArc(
                color, rotationState.value, sweepState.value, false,
                topLeft = Offset(sw / 2, sw / 2), size = Size(this.size.width - sw, this.size.height - sw),
                style = Stroke(sw, cap = StrokeCap.Round),
            )
        },
    )
}

// ---------------------------------------------------------------------------------------------
// Slider
// ---------------------------------------------------------------------------------------------

@Composable
fun Slider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Float? = null,
    onValueChangeFinished: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val span = valueRange.endInclusive - valueRange.start
    val adjustable = enabled && span > 0f
    var dragging by remember(adjustable, valueRange) { mutableStateOf(false) }
    val fraction = if (span > 0f) ((value - valueRange.start) / span).coerceIn(0f, 1f) else 0f
    // a white knob that grows a little under the pointer: the same as the player's seek bar (one look for every bar)
    val thumb by animateDpAsState(if (dragging || hovered) 16.dp else 14.dp, FluentMotion.tweenStd(FluentMotion.FAST))
    // in a right-to-left language the bar fills from the right: the pointer's x is counted from there
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    // the pointer handlers live as long as the range: they read the newest callbacks (a slider reused for another setting in a list wrote to the old one)
    val onChange by androidx.compose.runtime.rememberUpdatedState(onValueChange)
    val onFinish by androidx.compose.runtime.rememberUpdatedState(onValueChangeFinished)
    val stepNow by androidx.compose.runtime.rememberUpdatedState(steps)
    val rtlNow by androidx.compose.runtime.rememberUpdatedState(rtl)
    val valueNow by androidx.compose.runtime.rememberUpdatedState(value)
    fun stepSize(): Float {
        val st = stepNow
        return if (st != null && st > 0f) st else (span / 20f).coerceAtLeast(0f)
    }
    fun pageStepSize(): Float {
        val st = stepNow
        return if (st != null && st > 0f) {
            maxOf(st, ((span / 10f) / st).roundToInt().coerceAtLeast(1) * st)
        } else {
            (span / 10f).coerceAtLeast(0f)
        }
    }
    fun setValue(target: Float) {
        var next = target.coerceIn(valueRange.start, valueRange.endInclusive)
        val st = stepNow
        if (st != null && st > 0f && next != valueRange.start && next != valueRange.endInclusive) {
            next = (valueRange.start + ((next - valueRange.start) / st).roundToInt() * st)
                .coerceIn(valueRange.start, valueRange.endInclusive)
        }
        onChange(next)
    }
    Box(
        modifier
            .height(32.dp)
            .hoverable(source)
            .focusRing(source)
            .onKeyEvent { event ->
                if (!enabled || event.type != KeyEventType.KeyDown || span <= 0f) return@onKeyEvent false
                if (event.isAltPressed || event.isCtrlPressed || event.isMetaPressed) return@onKeyEvent false
                val target = when (event.key) {
                    Key.DirectionLeft -> valueNow + (if (rtlNow) stepSize() else -stepSize())
                    Key.DirectionRight -> valueNow + (if (rtlNow) -stepSize() else stepSize())
                    Key.DirectionUp -> valueNow + stepSize()
                    Key.DirectionDown -> valueNow - stepSize()
                    Key.PageUp -> valueNow + pageStepSize()
                    Key.PageDown -> valueNow - pageStepSize()
                    Key.MoveHome -> valueRange.start
                    Key.MoveEnd -> valueRange.endInclusive
                    else -> return@onKeyEvent false
                }
                setValue(target)
                onFinish?.invoke()
                true
            }
            .focusable(adjustable, interactionSource = source)
            .pointerInput(adjustable, valueRange) {
                if (!adjustable) return@pointerInput
                // One gesture owns the whole edit, including taps. Only its release commits it.
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent()
                        if (e.type == PointerEventType.Press && e.primaryContactPressed) dragging = true
                        if (!dragging) continue
                        if (!e.primaryContactPressed) {
                            dragging = false
                            onFinish?.invoke()
                        } else if (e.type == PointerEventType.Press || e.type == PointerEventType.Move) {
                            val change = e.changes.firstOrNull { it.pressed } ?: continue
                            val half = 8.dp.toPx()
                            val travel = (size.width - 2f * half).coerceAtLeast(1f)
                            val x = if (rtlNow) size.width - change.position.x else change.position.x
                            val f = ((x - half) / travel).coerceIn(0f, 1f)
                            setValue(valueRange.start + f * span)
                            change.consume()
                        }
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val trackInactive = c.strokeStrong.copy(alpha = 0.4f)
        val trackActive = if (enabled) c.accent else c.textDisabled
        val thumbColor = if (enabled) Color.White else c.textDisabled
        val outline = if (c.dark) Color(0x33000000) else c.strokeStrong
        Box(Modifier.fillMaxWidth().height(16.dp).drawBehind {
            // Track and knob share one centre, even on the first frame after a resize.
            val half = minOf(8.dp.toPx(), size.width / 2f)
            val travel = size.width - 2f * half
            val x = half + (if (rtl) 1f - fraction else fraction) * travel
            val start = if (rtl) size.width - half else half
            val center = Offset(x, size.height / 2f)
            val stroke = 4.dp.toPx()
            drawLine(trackInactive, Offset(half, center.y), Offset(size.width - half, center.y), stroke, StrokeCap.Round)
            if (fraction > 0f) drawLine(trackActive, Offset(start, center.y), center, stroke, StrokeCap.Round)
            val radius = thumb.toPx() / 2f
            val edge = 1.dp.toPx().coerceAtLeast(1f)
            drawCircle(thumbColor, radius, center)
            drawCircle(outline, radius - edge / 2f, center, style = Stroke(edge))
        })
    }
}

// ---------------------------------------------------------------------------------------------
// Small things
// ---------------------------------------------------------------------------------------------

@Composable
fun Divider(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(Fluent.colors.divider))
}

/** Small pill label (genre, quality, type) */
@Composable
fun Badge(text: String, modifier: Modifier = Modifier, accent: Boolean = false) {
    val c = Fluent.colors
    val shape = FluentShapes.pill
    Box(
        modifier
            .background(if (accent) c.button else c.control, shape)
            .hairBorder(if (accent) Color.Transparent else c.stroke, shape)
            .padding(horizontal = 8.dp, vertical = 1.dp),
    ) { FText(text, style = Fluent.type.caption, color = if (accent) c.onButton else c.textSecondary, maxLines = 1) }
}

private val StremioLogoGradient = Brush.linearGradient(listOf(Color(0xFFA055F5), Color(0xFF6B26A6)))

/** Stremio logo icon: purple rounded disc with white forward-pointing play triangle */
@Composable
fun StremioLogo(size: Dp = 14.dp, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(size)
            .background(StremioLogoGradient)
            .drawWithCache {
                val inset = this.size.width * 0.225f
                val w = this.size.width - inset * 2f
                val h = this.size.height - inset * 2f
                val path = Path().apply {
                    moveTo(inset + w * 0.2f, inset + h * 0.1f)
                    lineTo(inset + w * 0.9f, inset + h * 0.5f)
                    lineTo(inset + w * 0.2f, inset + h * 0.9f)
                    close()
                }
                onDrawBehind {
                    drawPath(path, color = Color.White)
                }
            },
    )
}

/** Purple Stremio badge with logo for Stremio add-on providers */
@Composable
fun StremioBadge(modifier: Modifier = Modifier, showText: Boolean = true) {
    val shape = FluentShapes.pill
    Row(
        modifier
            .background(Color(0xFF8E4EC6).copy(alpha = 0.22f), shape)
            .hairBorder(Color(0xFF8E4EC6).copy(alpha = 0.55f), shape)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        StremioLogo(size = 12.dp)
        if (showText) {
            FText("Stremio", style = Fluent.type.caption.copy(fontSize = 11.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = Color(0xFFD2A8FF), maxLines = 1)
        }
    }
}

/** Filter chip / segmented toggle button */
@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, icon: String? = null) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val shape = FluentShapes.pill
    Row(
        modifier
            .height(32.dp)
            // a grey pill with nothing round it; the chosen one is the white one
            .background(if (selected) c.primaryFill(hovered, pressed) else SolidColor(if (hovered) c.controlHover else c.control), shape)
            .hairBorder(if (selected) c.primaryBorder(hovered) else Color.Transparent, shape)
            .semantics { this.selected = selected }
            .fluentClickable(source, true, shape, Role.Tab, onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fg = if (selected) c.primaryContent() else c.textSecondary.let { if (hovered) c.text else it }
        if (icon != null) {
            Icon(icon, size = 14.dp, tint = fg)
            Box(Modifier.width(6.dp))
        }
        FText(text, style = if (selected) Fluent.type.bodyStrong else Fluent.type.body, color = fg, maxLines = 1, softWrap = false)
    }
}

@Composable
fun BoxScope.Fill(color: Color) {
    Box(Modifier.matchParentSize().background(color))
}

/**
 * Under the pointer (as Compose places it: 24 dp below, to the right), or above it when there is no room below. Compose only pushed a tip that
 * did not fit back inside the window: at the player's bottom bar it then lay over the buttons beside the one pointed at.
 */
private object CursorFlip : TooltipPlacement {
    @Composable
    override fun positionProvider(cursorPosition: Offset): androidx.compose.ui.window.PopupPositionProvider {
        val density = androidx.compose.ui.platform.LocalDensity.current
        val below = with(density) { 24.dp.roundToPx() }
        val above = with(density) { 10.dp.roundToPx() }
        return remember(cursorPosition, below, above) {
            object : androidx.compose.ui.window.PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: androidx.compose.ui.unit.IntRect, windowSize: androidx.compose.ui.unit.IntSize,
                    layoutDirection: androidx.compose.ui.unit.LayoutDirection, popupContentSize: androidx.compose.ui.unit.IntSize,
                ): androidx.compose.ui.unit.IntOffset {
                    val cx = anchorBounds.left + cursorPosition.x.roundToInt()
                    val cy = anchorBounds.top + cursorPosition.y.roundToInt()
                    val y = if (cy + below + popupContentSize.height <= windowSize.height) cy + below else cy - above - popupContentSize.height
                    val x = cx.coerceAtMost(windowSize.width - popupContentSize.width).coerceAtLeast(0)
                    return androidx.compose.ui.unit.IntOffset(x, y.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)))
                }
            }
        }
    }
}
