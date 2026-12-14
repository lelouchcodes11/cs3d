package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.core.InfiniteRepeatableSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream4.theme.LocalSharedInfiniteTransition
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.platform.AccentPalette
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.WinTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** Design tokens of the app: pure black pages with solid grey grouped surfaces and translucent grey controls (the Apple TV look); see docs/PLAN.md section 2. */
@Immutable
data class FluentColors(
    val dark: Boolean,
    val accent: Color,
    val accentHover: Color,
    val accentPressed: Color,
    val onAccent: Color,
    /** accent used for text, links and selection marks on normal surfaces */
    val accentText: Color,
    /** window backdrop */
    val bg: Color,
    /** navigation pane / secondary backdrop */
    val bgPane: Color,
    /** page layer drawn over the backdrop */
    val layer: Color,
    /** card on a layer */
    val card: Color,
    val cardHover: Color,
    val cardPressed: Color,
    /** standard button */
    val control: Color,
    val controlHover: Color,
    val controlPressed: Color,
    val controlDisabled: Color,
    /** transparent button (nav items, icon buttons) */
    val subtleHover: Color,
    val subtlePressed: Color,
    val flyout: Color,
    val stroke: Color,
    val strokeStrong: Color,
    val divider: Color,
    val text: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val textDisabled: Color,
    val success: Color,
    val caution: Color,
    val critical: Color,
    val scrim: Color,
    /** the second colour of the accent (kept equal to accent: no gradients) */
    val accent2: Color = accent,
    /** primary button, chip, and pill colour (follows [accent] unless overridden in Settings) */
    val button: Color = accent,
    /** secondary stop (kept equal to button: flat solid fill) */
    val button2: Color = button,
    /** foreground text/icon colour on top of [button] */
    val onButton: Color = onAccent,
)

/**
 * The edge of a surface the pointer is over, and of a selected one. Neutral on purpose: the accent colour is for state (progress, switches,
 * sliders, counts), while hover and selection are drawn the way the top bar and the tabs draw them, in white.
 */
val FluentColors.hoverEdge: Color get() = text.copy(alpha = 0.32f)
val FluentColors.selectedEdge: Color get() = text.copy(alpha = 0.7f)

/** Picks crisp dark or white text depending on the perceived luminance of [bg] */
fun contrastText(bg: Color): Color {
    val lum = 0.2126f * bg.red + 0.7152f * bg.green + 0.0722f * bg.blue
    return if (lum > 0.56f) Color(0xFF090A0F) else Color.White
}

internal fun fluentColors(dark: Boolean, a: AccentPalette, btnOverride: Color? = null): FluentColors {
    val primary = if (dark) a.base else a.dark1
    val btn = btnOverride ?: primary
    val onAcc = if (dark) contrastText(primary) else Color.White
    val onBtn = contrastText(btn)
    return if (dark) FluentColors(
        dark = true,
        accent = a.base, accentHover = a.base.copy(alpha = 0.9f), accentPressed = a.base.copy(alpha = 0.8f),
        accent2 = a.base,
        onAccent = onAcc, accentText = a.light2,
        button = btn, button2 = btn, onButton = onBtn,
        bg = Color(0xFF0E0F13), bgPane = Color(0xFF0E0F13), layer = Color(0xFF15161B),
        card = Color(0xFF1C1C1E), cardHover = Color(0xFF2C2C2E), cardPressed = Color(0xFF242426),
        control = Color(0x5C787880), controlHover = Color(0x70787880), controlPressed = Color(0x48787880), controlDisabled = Color(0x24787880),
        subtleHover = Color(0x12FFFFFF), subtlePressed = Color(0x0BFFFFFF),
        flyout = Color(0xFF2C2C2E), stroke = Color(0x14FFFFFF), strokeStrong = Color(0x33FFFFFF), divider = Color(0x29545458),
        text = Color(0xFFFFFFFF), textSecondary = Color(0x99EBEBF5), textTertiary = Color(0x80EBEBF5), textDisabled = Color(0x4DEBEBF5),
        success = Color(0xFF6CCB5F), caution = Color(0xFFFCE100), critical = Color(0xFFFF99A4), scrim = Color(0x99000000),
    ) else FluentColors(
        dark = false,
        accent = a.dark1, accentHover = a.dark1.copy(alpha = 0.9f), accentPressed = a.dark1.copy(alpha = 0.8f),
        accent2 = a.dark1,
        onAccent = Color.White, accentText = a.dark2,
        button = btn, button2 = btn, onButton = onBtn,
        bg = Color(0xFFF2F2F7), bgPane = Color(0xFFEDEDF2), layer = Color(0xFFF7F7FA),
        card = Color(0xFFFFFFFF), cardHover = Color(0xFFF2F2F7), cardPressed = Color(0xFFE9E9EE),
        control = Color(0x1F787880), controlHover = Color(0x2E787880), controlPressed = Color(0x14787880), controlDisabled = Color(0x0F787880),
        subtleHover = Color(0x09000000), subtlePressed = Color(0x06000000),
        flyout = Color(0xFFFFFFFF), stroke = Color(0x0F000000), strokeStrong = Color(0x55000000), divider = Color(0x1F3C3C43),
        text = Color(0xFF000000), textSecondary = Color(0x993C3C43), textTertiary = Color(0x803C3C43), textDisabled = Color(0x4D3C3C43),
        success = Color(0xFF0F7B0F), caution = Color(0xFF9D5D00), critical = Color(0xFFC42B1C), scrim = Color(0x4D000000),
    )
}

@Immutable
class FluentType(
    val caption: TextStyle,
    val body: TextStyle,
    val bodyStrong: TextStyle,
    val bodyLarge: TextStyle,
    val subtitle: TextStyle,
    val title: TextStyle,
    val titleLarge: TextStyle,
    val display: TextStyle,
)

private fun style(size: TextUnit, line: TextUnit, weight: FontWeight, family: FontFamily): TextStyle =
    TextStyle(fontFamily = family, fontSize = size, lineHeight = line, fontWeight = weight)

// headings (page titles, row titles, tabs, the hero) are set in Manrope, a geometric sans bundled with the app; the text stays Segoe UI
private fun fluentType(family: FontFamily, heading: FontFamily = FluentFonts.heading) = FluentType(
    caption = style(12.sp, 16.sp, FontWeight.Normal, family),
    body = style(14.sp, 20.sp, FontWeight.Normal, family),
    bodyStrong = style(14.sp, 20.sp, FontWeight.SemiBold, family),
    bodyLarge = style(18.sp, 24.sp, FontWeight.Normal, family),
    subtitle = style(20.sp, 28.sp, FontWeight.SemiBold, heading),
    title = style(28.sp, 36.sp, FontWeight.Bold, heading),
    titleLarge = style(40.sp, 52.sp, FontWeight.Bold, heading),
    display = style(68.sp, 92.sp, FontWeight.Bold, heading),
)

/** Segoe UI (text) and Segoe Fluent Icons (glyphs) from the Windows font folder */
object FluentFonts {
    private val dir = File(System.getenv("WINDIR") ?: "C:\\Windows", "Fonts")
    private fun file(name: String): File? = File(dir, name).takeIf { it.isFile }

    val text: FontFamily by lazy {
        val fonts = listOfNotNull(
            file("segoeuil.ttf")?.let { Font(it, FontWeight.Light) },
            file("segoeuisl.ttf")?.let { Font(it, FontWeight(350)) },
            file("segoeui.ttf")?.let { Font(it, FontWeight.Normal) },
            file("seguisb.ttf")?.let { Font(it, FontWeight.SemiBold) },
            file("segoeuib.ttf")?.let { Font(it, FontWeight.Bold) },
            file("segoeuii.ttf")?.let { Font(it, FontWeight.Normal, FontStyle.Italic) },
        )
        if (fonts.isNotEmpty()) FontFamily(fonts) else selawik() ?: FontFamily.Default
    }

    /** One of the app's own font files (resources/fonts) */
    private fun bundled(name: String, weight: FontWeight) = androidx.compose.ui.text.platform.Font(
        identity = name, weight = weight,
        data = FluentFonts::class.java.classLoader.getResourceAsStream("fonts/$name")!!.use { it.readBytes() },
    )

    /**
     * Without Windows' Segoe UI (Linux): Selawik, Microsoft's open font made to stand in for Segoe UI (SIL Open Font License, fonts/Selawik-OFL.txt).
     * It has Latin letters; other scripts come from the system's fonts as before.
     */
    private fun selawik(): FontFamily? = runCatching {
        FontFamily(
            bundled("selawkl.ttf", FontWeight.Light), bundled("selawksl.ttf", FontWeight(350)), bundled("selawk.ttf", FontWeight.Normal),
            bundled("selawksb.ttf", FontWeight.SemiBold), bundled("selawkb.ttf", FontWeight.Bold),
        )
    }.getOrNull()

    /** Manrope SemiBold and Bold from the app's resources (SIL Open Font License, fonts/Manrope-OFL.txt); the Segoe UI family when they are not found */
    val heading: FontFamily by lazy {
        runCatching {
            fun font(name: String, weight: FontWeight) = androidx.compose.ui.text.platform.Font(
                identity = name, weight = weight,
                data = FluentFonts::class.java.classLoader.getResourceAsStream("fonts/$name.ttf")!!.use { it.readBytes() },
            )
            FontFamily(font("Manrope-SemiBold", FontWeight.SemiBold), font("Manrope-Bold", FontWeight.Bold), font("Manrope-Bold", FontWeight.ExtraBold), font("Manrope-Bold", FontWeight.Black))
        }.getOrDefault(text)
    }

    private val segoeIconsFile: File? by lazy { file("SegoeIcons.ttf") ?: file("segmdl2.ttf") }

    /** The icons are Segoe's (Windows). Elsewhere (Linux) they come from Material Icons in the app's resources, see [Icons.portable] */
    val segoeIcons: Boolean get() = segoeIconsFile != null

    val icons: FontFamily by lazy {
        segoeIconsFile?.let { return@lazy FontFamily(Font(it)) }
        // Material Icons Outlined (Apache License 2.0, fonts/MaterialIcons-LICENSE.txt), thin outlines like Fluent's: Segoe Fluent Icons may not be
        // shipped with the app
        runCatching { FontFamily(bundled("MaterialIconsOutlined-Regular.otf", FontWeight.Normal)) }.getOrDefault(FontFamily.Default)
    }

    /** Preloads text, heading, and icon font families off the UI thread during startup warmup. */
    fun warmup() {
        text
        heading
        icons
    }
}

/**
 * Corner radii, from the user's corner radius ([Appearance.cornerRadius]): read in composition, so a change redraws.
 *
 * One shape language: everything you press or type into (buttons, drop-downs, text boxes, chips, tags, tabs) is a [pill];
 * everything that holds content (cards, rows, menus, dialogs, posters) is a rounded rectangle from the radii below.
 */
object FluentShapes {
    /** the corner radius in use: the user's, or the one of the interface of a special theme (Skins) */
    private val radius: Float get() = Skins.spec?.cardRadius?.toFloat() ?: Appearance.cornerRadius.toFloat()
    val control: androidx.compose.ui.unit.Dp get() = (radius * 0.5f).dp
    val card: androidx.compose.ui.unit.Dp get() = radius.dp
    val overlay: androidx.compose.ui.unit.Dp get() = (radius * 1.2f).coerceAtMost(28f).dp
    val small: androidx.compose.ui.unit.Dp get() = (radius * 0.7f).dp

    /** a row inside a menu or list: the overlay radius less its 4 dp inset, so the curves are concentric */
    val row: androidx.compose.ui.unit.Dp get() = (overlay - 4.dp).coerceAtLeast(6.dp)

    private val shapeCache = java.util.concurrent.ConcurrentHashMap<Float, androidx.compose.foundation.shape.RoundedCornerShape>()

    /** Cached RoundedCornerShape for any radius, eliminating per-card allocations during scrolling. */
    fun rounded(dp: androidx.compose.ui.unit.Dp): androidx.compose.foundation.shape.RoundedCornerShape =
        shapeCache.computeIfAbsent(dp.value) { androidx.compose.foundation.shape.RoundedCornerShape(dp) }

    val cardShape: androidx.compose.foundation.shape.RoundedCornerShape get() = rounded(card)
    val controlShape: androidx.compose.foundation.shape.RoundedCornerShape get() = rounded(control)
    val overlayShape: androidx.compose.foundation.shape.RoundedCornerShape get() = rounded(overlay)
    val smallShape: androidx.compose.foundation.shape.RoundedCornerShape get() = rounded(small)
    val rowShape: androidx.compose.foundation.shape.RoundedCornerShape get() = rounded(row)

    /** buttons, drop-downs, text boxes, chips and tags */
    val pill: androidx.compose.ui.graphics.Shape get() = Skins.pill

    /** the box of a check box (a small square, not a pill) */
    val check: androidx.compose.ui.unit.Dp = 6.dp
}

val LocalFluentColors = compositionLocalOf<FluentColors> { error("FluentTheme missing") }

/** The dark set of the same theme and accent: for controls that lie on artwork (a see-through top bar over a banner) whatever the app mode is */
val LocalFluentDarkColors = compositionLocalOf<FluentColors?> { null }
val LocalFluentType = compositionLocalOf<FluentType> { error("FluentTheme missing") }

object Fluent {
    val colors: FluentColors @Composable @ReadOnlyComposable get() = LocalFluentColors.current
    val type: FluentType @Composable @ReadOnlyComposable get() = LocalFluentType.current
}

enum class ThemeMode { System, Light, Dark }

/** In-app theme choice (persisted by the settings page); dark until the user chooses another (Settings > Appearance > App theme) */
object FluentSettings {
    var themeMode by mutableStateOf(ThemeMode.Dark)

    /** null = theme default / Windows accent */
    var accentOverride by mutableStateOf<Color?>(null)

    /** null = match accent / theme button colour */
    var buttonColorOverride by mutableStateOf<Color?>(null)

    private const val MODE_KEY = "desktop_theme_mode"
    private const val ACCENT_KEY = "desktop_accent_color"
    private const val BUTTON_COLOR_KEY = "desktop_button_color"

    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)

    /** Reads the saved choice (call once the Android runtime exists) */
    fun load() {
        runCatching {
            val p = prefs()
            themeMode = ThemeMode.entries.getOrNull(p.getInt(MODE_KEY, ThemeMode.Dark.ordinal)) ?: ThemeMode.Dark
            accentOverride = if (p.contains(ACCENT_KEY)) Color(p.getInt(ACCENT_KEY, 0)) else null
            buttonColorOverride = if (p.contains(BUTTON_COLOR_KEY)) Color(p.getInt(BUTTON_COLOR_KEY, 0)) else null
        }
    }

    fun chooseMode(mode: ThemeMode) {
        themeMode = mode
        runCatching { prefs().edit().putInt(MODE_KEY, mode.ordinal).apply() }
    }

    fun chooseAccent(color: Color?) {
        accentOverride = color
        runCatching { prefs().edit().also { if (color == null) it.remove(ACCENT_KEY) else it.putInt(ACCENT_KEY, color.toArgb()) }.apply() }
    }

    fun chooseButtonColor(color: Color?) {
        buttonColorOverride = color
        runCatching { prefs().edit().also { if (color == null) it.remove(BUTTON_COLOR_KEY) else it.putInt(BUTTON_COLOR_KEY, color.toArgb()) }.apply() }
    }
}

@Composable
fun FluentTheme(content: @Composable () -> Unit) {
    val windowActive = DesktopLifecycle.windowActive
    val mode = FluentSettings.themeMode
    val accentOverrideSetting = FluentSettings.accentOverride
    // Follow Windows theme/accent: WinChrome hooks WM_SETTINGCHANGE / WM_DWMCOLORIZATIONCOLORCHANGED
    // for event-driven updates. Only refresh on focus regain (and 30 s fallback if WinChrome isn't hooked)
    // when the app actually follows Windows theme or accent.
    val needsSystemTheme = mode == ThemeMode.System || accentOverrideSetting == null
    if (DesktopPlatform.isWindows) {
        LaunchedEffect(windowActive, needsSystemTheme) {
            if (!windowActive || !needsSystemTheme) return@LaunchedEffect
            withContext(Dispatchers.IO) { WinTheme.refreshIfChanged() }
            while (!com.lagradost.desktop.platform.WinChrome.enabled) {
                delay(30_000)
                withContext(Dispatchers.IO) { WinTheme.refreshIfChanged() }
            }
        }
    }
    val revision = WinTheme.systemRevision
    // the interface of a special theme (Netflix, Prime Video, ...) is a dark one whatever the app mode is: its bars and banners are made for a dark page
    val systemDark = remember(revision) { WinTheme.cachedSystemIsDark }
    val dark = if (Skins.spec != null) true else when (mode) {
        ThemeMode.System -> systemDark
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    val system = remember(revision) { WinTheme.cachedSystemAccent }
    val preset = Skins.preset
    // the accent the user picked wins, then the theme's own, then the Windows one
    val override = FluentSettings.accentOverride ?: preset.accent
    val accent = remember(override, system) {
        if (override == null) system else AccentPalette(
            androidx.compose.ui.graphics.lerp(override, Color.White, 0.6f), androidx.compose.ui.graphics.lerp(override, Color.White, 0.35f),
            androidx.compose.ui.graphics.lerp(override, Color.White, 0.15f), override, androidx.compose.ui.graphics.lerp(override, Color.Black, 0.15f),
            androidx.compose.ui.graphics.lerp(override, Color.Black, 0.3f), androidx.compose.ui.graphics.lerp(override, Color.Black, 0.45f),
        )
    }
    // "Pure black" is a look of the Classic theme: a colour theme brings its own page colour (with pure black under it the theme was nothing
    // but a different accent, and Black is the default look)
    val black = Appearance.backdrop == Backdrop.Black && preset.id == "classic"
    val btnOverride = FluentSettings.buttonColorOverride
    val tintStrength = Appearance.surfaceTint
    val colors = remember(dark, accent, black, preset, btnOverride, tintStrength) {
        fluentColors(dark, accent, btnOverride).themed(preset, tintStrength).let { if (dark && black) it.oled() else it }
    }
    val darkColors = remember(dark, colors, accent, black, preset, btnOverride, tintStrength) { if (dark) colors else fluentColors(true, accent, btnOverride).themed(preset, tintStrength) }
    val type = remember { fluentType(FluentFonts.text) }
    val transition = rememberInfiniteTransition(label = "GlobalSharedTransition")
    val motion = Appearance.motion
    val light = Appearance.light
    val softwareRenderer = Graphics.isSoftwareRenderer
    val imageRenderPolicy = remember(motion, light, softwareRenderer) {
        ImageRenderPolicy(
            motion = motion,
            light = light,
            softwareRenderer = softwareRenderer,
        )
    }
    val motionPolicy = remember(windowActive, motion, light, softwareRenderer) {
        UiMotionPolicy(
            windowActive = windowActive,
            motion = motion,
            light = light,
            softwareRenderer = softwareRenderer,
        )
    }
    CompositionLocalProvider(
        LocalFluentColors provides colors,
        LocalFluentDarkColors provides darkColors,
        LocalFluentType provides type,
        LocalSharedInfiniteTransition provides transition,
        LocalHasSharedInfiniteTransition provides true,
        LocalImageRenderPolicy provides imageRenderPolicy,
        LocalUiMotionPolicy provides motionPolicy,
        content = content,
    )
}

/**
 * Window-focus-independent image/backdrop rendering policy so Alt-Tab focus changes do not
 * invalidate and recompose every mounted [com.lagradost.desktop.ui.components.RemoteImage] and
 * [com.lagradost.desktop.ui.components.SoftImage].
 */
@Immutable
data class ImageRenderPolicy(
    val motion: Motion,
    val light: Boolean,
    val softwareRenderer: Boolean = false,
) {
    val imageCrossfadeMs: Int
        get() = if (motion == Motion.Off || light || softwareRenderer) 0 else UiMotionPolicy.DEFAULT_IMAGE_CROSSFADE_MS

    val softImageFilterQuality: FilterQuality
        get() = if (light || softwareRenderer) FilterQuality.Low else FilterQuality.High

    companion object {
        val Default = ImageRenderPolicy(motion = Motion.Full, light = false, softwareRenderer = false)
    }
}

val LocalImageRenderPolicy = compositionLocalOf<ImageRenderPolicy?> { null }

/**
 * Centralized desktop motion, rendering, and window-lifecycle policy derived from [DesktopLifecycle],
 * [Appearance.motion], [Appearance.light], [Graphics.isSoftwareRenderer], and [InputMode.lastInputAt].
 */
@Immutable
data class UiMotionPolicy(
    val windowActive: Boolean,
    val motion: Motion,
    val light: Boolean,
    val softwareRenderer: Boolean = false,
    val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    val lastInputAtProvider: () -> Long = { InputMode.lastInputAt },
) {
    /** Whether continuous infinite animations (shimmer, indeterminate progress, live pulse) should run. */
    val continuousAnimationsActive: Boolean
        get() = windowActive && motion != Motion.Off && !light

    /** Whether periodic UI timers and background-driven UI progress updates should run. */
    val timersActive: Boolean
        get() = windowActive

    /** Whether decorative hero carousels should auto-rotate, tick their progress bar, and prefetch the next slide. */
    val heroAutoRotateActive: Boolean
        get() = windowActive && motion != Motion.Off && !light && !softwareRenderer

    /** Crossfade duration in milliseconds for loaded images (0 disables crossfade transitions). */
    val imageCrossfadeMs: Int
        get() = if (motion == Motion.Off || light || softwareRenderer) 0 else DEFAULT_IMAGE_CROSSFADE_MS

    /** Filter quality for stretched [com.lagradost.desktop.ui.components.SoftImage] layers. */
    val softImageFilterQuality: FilterQuality
        get() = if (light || softwareRenderer) FilterQuality.Low else FilterQuality.High

    /** Whether continuous-motion controls should render their static fallback instead of attaching infinite animations. */
    val staticFallback: Boolean
        get() = !continuousAnimationsActive

    /** Returns true when no user input has occurred within [idleTimeoutMs] since [sinceMs]. */
    fun isUserIdle(sinceMs: Long = 0L, nowMs: Long = System.currentTimeMillis()): Boolean {
        val lastActivity = maxOf(lastInputAtProvider(), sinceMs)
        return lastActivity > 0L && (nowMs - lastActivity) > idleTimeoutMs
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 60_000L
        const val DEFAULT_IMAGE_CROSSFADE_MS = 160

        val Default = UiMotionPolicy(
            windowActive = true,
            motion = Motion.Full,
            light = false,
            softwareRenderer = false,
        )
    }
}

val LocalUiMotionPolicy = compositionLocalOf { UiMotionPolicy.Default }

internal val LocalHasSharedInfiniteTransition = staticCompositionLocalOf { false }

/**
 * Attaches an infinite float animation to [LocalSharedInfiniteTransition] only while
 * [UiMotionPolicy.continuousAnimationsActive] is true. Otherwise detaches from the shared
 * transition and returns a static [State] holding [staticValue].
 *
 * Consumers should read [State.value] inside draw or graphicsLayer lambdas to preserve
 * zero-recomposition animation frames while active.
 */
@Composable
fun rememberPolicyInfiniteFloat(
    initialValue: Float,
    targetValue: Float,
    animationSpec: InfiniteRepeatableSpec<Float>,
    staticValue: Float = initialValue,
    label: String = "PolicyInfiniteFloat",
): State<Float> {
    val policy = LocalUiMotionPolicy.current
    return if (policy.continuousAnimationsActive) {
        LocalSharedInfiniteTransition.current.animateFloat(
            initialValue = initialValue,
            targetValue = targetValue,
            animationSpec = animationSpec,
            label = label,
        )
    } else {
        rememberUpdatedState(staticValue)
    }
}

/** Everything but the window's caption buttons (which the title bar hit test places at the Windows scale) follows the UI scale */
@Composable
fun ScaledContent(content: @Composable () -> Unit) {
    val base = androidx.compose.ui.platform.LocalDensity.current
    val scale = Appearance.uiScale
    val density = remember(base, scale) { if (scale == 1f) base else androidx.compose.ui.unit.Density(base.density * scale, base.fontScale) }
    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides density, content = content)
}

/** Pure black surfaces (OLED) with the same text, button and accent colours */
private fun FluentColors.oled() = FluentColors(
    dark = dark, accent = accent, accentHover = accentHover, accentPressed = accentPressed, onAccent = onAccent, accentText = accentText,
    bg = Color.Black, bgPane = Color.Black, layer = Color(0xFF0B0B0C), card = card, cardHover = cardHover, cardPressed = cardPressed,
    control = control, controlHover = controlHover, controlPressed = controlPressed, controlDisabled = controlDisabled,
    subtleHover = subtleHover, subtlePressed = subtlePressed, flyout = flyout, stroke = stroke, strokeStrong = strokeStrong, divider = divider,
    text = text, textSecondary = textSecondary, textTertiary = textTertiary, textDisabled = textDisabled,
    success = success, caution = caution, critical = critical, scrim = scrim,
    accent2 = accent2, button = button, button2 = button2, onButton = onButton,
)

