package com.lagradost.desktop.ui

import android.app.AlertDialog
import android.app.Dialog
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import com.lagradost.desktop.ui.fluent.tabletVerticalScroll as verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.lagradost.desktop.runtime.ui.AndroidViewHost
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.runtime.ui.drawAndroidDrawable

/**
 * An Android dialog window (AlertDialog, custom Dialog, BottomSheetDialog, DialogFragment) inside
 * the main window: dim behind, placement by the window gravity, width/height from the window
 * layout, cancel on outside click and back/escape like on Android.
 */
@Composable
fun AndroidDialogHost(dialog: Dialog) {
    val window = dialog.getWindow()
    val decor = window.getDecorView()
    val isSheet = dialog is BottomSheetDialog
    val isAlert = dialog is AlertDialog || dialog is androidx.appcompat.app.AlertDialog
    val gravity = window.gravityState.let { if (it == 0) (if (isSheet) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER) else it }
    val layoutWidth = window.layoutWidthState
    val layoutHeight = window.layoutHeightState
    val dimBehind = (window.flagsState and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0
    val dim = if (dimBehind) window.dimAmountState.coerceIn(0f, 1f) else 0f
    val background = window.backgroundDrawableState

    // Back / Escape go to the dialog first (Dialog.onBackPressed cancels a cancelable dialog)
    DisposableEffect(dialog) {
        val handler = BackHandlers.Handler({ dialog.isShowing() }) { dialog.onBackPressed() }
        BackHandlers.add(handler)
        onDispose { BackHandlers.remove(handler) }
    }

    var shown by remember(dialog) { mutableStateOf(false) }
    LaunchedEffect(dialog) { shown = true }
    val appearState = animateFloatAsState(if (shown) 1f else 0f)
    if (dialog is com.lagradost.desktop.isolate.CheckDialog) { CheckFrame(dialog, appearState); return }

    // Decor size follows the window layout (MATCH_PARENT fills the available width)
    val fillWidth = layoutWidth == ViewGroup.LayoutParams.MATCH_PARENT || isSheet || isAlert
    val wantW = if (fillWidth) ViewGroup.LayoutParams.MATCH_PARENT else layoutWidth
    val wantH = if (layoutHeight == ViewGroup.LayoutParams.MATCH_PARENT) ViewGroup.LayoutParams.MATCH_PARENT else layoutHeight
    val current = decor.getLayoutParams()
    if (current == null || current.width != wantW || current.height != wantH) {
        SideEffect { decor.setLayoutParams(ViewGroup.LayoutParams(wantW, wantH)) }
    }

    BoxWithConstraints(
        Modifier.fillMaxSize()
            .drawBehind {
                val a = dim * appearState.value
                if (a > 0f) drawRect(Color.Black.copy(alpha = a))
            }
            .pointerInput(dialog) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Main)
                        when (e.type) {
                            androidx.compose.ui.input.pointer.PointerEventType.Scroll -> e.changes.forEach { it.consume() }
                            androidx.compose.ui.input.pointer.PointerEventType.Press -> if (e.changes.any { !it.isConsumed }) {
                                e.changes.forEach { it.consume() }
                                dialog.onTouchOutside()
                            }
                        }
                    }
                }
            },
    ) {
        val alignment = alignmentFor(gravity)
        val maxW = maxWidth
        val width = when {
            isSheet -> min(maxW, 640.dp)
            isAlert -> (maxW * 0.45f).coerceIn(min(maxW - 32.dp, 320.dp), min(maxW - 32.dp, 560.dp))
            layoutWidth == ViewGroup.LayoutParams.MATCH_PARENT -> maxW - 32.dp
            else -> null
        }
        val shape = when {
            isSheet -> RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            else -> RoundedCornerShape(12.dp)
        }
        val defaultBackground = MaterialTheme.colorScheme.surfaceVariant
        // a window that is the whole screen (an extension's popup that draws its own shade and its own rounded card inside it, such as the donation popup of
        // CNCVerse) is the whole app window: shrunk into a clipped, padded box its shade showed as a black rectangle around the card
        val fullScreen = layoutWidth == ViewGroup.LayoutParams.MATCH_PARENT && layoutHeight == ViewGroup.LayoutParams.MATCH_PARENT && !isSheet && !isAlert
        var box: Modifier = Modifier.align(alignment)
        if (fullScreen) box = box.fillMaxSize().graphicsLayer { alpha = appearState.value }
        else {
        if (!isSheet) box = box.padding(16.dp)
        box = if (width != null) box.width(width) else box.widthIn(min = min(maxW - 32.dp, 280.dp), max = min(maxW - 32.dp, 640.dp))
        box = box.heightIn(max = if (layoutHeight == ViewGroup.LayoutParams.MATCH_PARENT) maxHeight else maxHeight - (if (isSheet) 48.dp else 32.dp))
            .graphicsLayer { alpha = appearState.value }
            .clip(shape)
        }
        box = box
            .drawBehind {
                if (background == null) { if (!fullScreen) drawRect(defaultBackground) }
                else drawAndroidDrawable(background, size.width.toInt(), size.height.toInt())
            }
            // clicks and wheel scrolls inside the dialog must not reach the dim area or player behind it
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Main)
                        if (e.type == androidx.compose.ui.input.pointer.PointerEventType.Press ||
                            e.type == androidx.compose.ui.input.pointer.PointerEventType.Release ||
                            e.type == androidx.compose.ui.input.pointer.PointerEventType.Scroll
                        ) {
                            e.changes.forEach { it.consume() }
                        }
                    }
                }
            }
        // a fixed width window (bottom sheet, alert, MATCH_PARENT) measures its decor EXACTLY like Android
        // a dialog laid out for a phone screen (no scrolling view of its own, such as the donation dialogs of the Phisher and CNCVerse
        // extensions) can be taller than the window: it scrolls inside it, so its lower buttons stay reachable
        // (bottom sheets too: StreamHubOne's "Scraping & Video" sheet is a phone-tall column, its lower half was cut off by the window)
        val scrolls = remember(dialog, wantH) { wantH != ViewGroup.LayoutParams.MATCH_PARENT && !hasScrollingView(decor) }
        // a page in a dialog (an extension's Cloudflare check) that has no Cancel of its own gets a row with one under it: the user can always close
        // it while it works (not on top of the page: the web view is a layer of its own that Compose cannot draw over)
        val needsCancel = remember(dialog) { CloudflareGate.hasWebView(decor) && CloudflareGate.findCancel(decor) == null }
        val content: @Composable () -> Unit = {
            if (scrolls) {
                Box(Modifier.verticalScroll(rememberScrollState()), propagateMinConstraints = width != null) { AndroidViewHost(decor) }
            } else {
                AndroidViewHost(decor)
            }
        }
        Box(box, propagateMinConstraints = width != null) {
            if (needsCancel) androidx.compose.foundation.layout.Column {
                Box(Modifier.weight(1f, fill = false)) { content() }
                androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End) {
                    com.lagradost.desktop.ui.fluent.Button("Cancel", { CloudflareGate.cancelBrowserDialog(decor) { dialog.cancel() } })
                }
            } else content()
        }
    }
}

private fun alignmentFor(gravity: Int): Alignment {
    val h = when (gravity and 0x07) {
        Gravity.LEFT -> -1f
        Gravity.RIGHT -> 1f
        else -> 0f
    }
    val v = when (gravity and Gravity.VERTICAL_GRAVITY_MASK) {
        Gravity.TOP -> -1f
        Gravity.BOTTOM -> 1f
        else -> 0f
    }
    return androidx.compose.ui.BiasAlignment(h, v)
}

/** Whether [view] has a view that scrolls by itself (lists, scroll views, web pages): such a dialog keeps the window's height limit */
private fun hasScrollingView(view: android.view.View): Boolean {
    if (view is android.widget.ScrollView || view is android.widget.AbsListView || view is android.webkit.WebView) return true
    val name = view.javaClass.name
    if (name.endsWith("NestedScrollView") || name.endsWith("RecyclerView") || name.endsWith("ViewPager2")) return true
    if (view is ViewGroup) for (i in 0 until view.getChildCount()) if (view.getChildAt(i)?.let(::hasScrollingView) == true) return true
    return false
}

/**
 * The check window of an extension in the sandbox (a Cloudflare page that wants a person): a card with what is going on and what to do, the page itself,
 * and under it the site with a working ring and Cancel. Escape and a click on Cancel end it (the extension is told it was cancelled).
 */
@Composable
private fun CheckFrame(dialog: com.lagradost.desktop.isolate.CheckDialog, appearState: androidx.compose.runtime.State<Float>) {
    val c = com.lagradost.desktop.ui.fluent.Fluent.colors
    val type = com.lagradost.desktop.ui.fluent.Fluent.type
    val decor = dialog.getWindow().getDecorView()
    val lp = decor.getLayoutParams()
    if (lp == null || lp.width != ViewGroup.LayoutParams.MATCH_PARENT || lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
        SideEffect { decor.setLayoutParams(ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
    }
    // the site of the page, read again now and then (the check moves from the challenge address to the site)
    var site by remember(dialog) { mutableStateOf("") }
    LaunchedEffect(dialog) {
        while (!dialog.passed) {
            site = runCatching { java.net.URI(dialog.url() ?: "").host?.removePrefix("www.") }.getOrNull().orEmpty()
            kotlinx.coroutines.delay(1000)
        }
    }
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .drawBehind {
                val a = 0.6f * appearState.value
                if (a > 0f) drawRect(Color.Black.copy(alpha = a))
            }
            .pointerInput(dialog) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) {
        val cardW = min(maxWidth - 48.dp, 760.dp)
        val pageH = min(maxHeight - 190.dp, 640.dp).coerceAtLeast(220.dp)
        val shape = RoundedCornerShape(com.lagradost.desktop.ui.fluent.FluentShapes.overlay)
        androidx.compose.foundation.layout.Column(
            Modifier.width(cardW).graphicsLayer { alpha = appearState.value }.clip(shape).background(c.flyout, shape).padding(20.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp),
        ) {
            androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(44.dp).background(c.control, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    androidx.compose.animation.Crossfade(dialog.passed, label = "check-icon") { through ->
                        com.lagradost.desktop.ui.fluent.Icon(if (through) com.lagradost.desktop.ui.fluent.Icons.Accept else com.lagradost.desktop.ui.fluent.Icons.Lock, size = 20.dp, tint = c.text)
                    }
                }
                com.lagradost.desktop.ui.fluent.FText(
                    dialog.extension?.let { com.lagradost.desktop.i18n.Tr.f("{0} needs you to pass a check", it) } ?: "An extension needs you to pass a check",
                    style = type.subtitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), maxLines = 2, modifier = Modifier.weight(1f),
                )
            }
            // the page (a window of its own under the app's drawing: nothing is drawn over it)
            // under it the page's own colour (WebView.setBackgroundColor in net/CheckWindow) and a ring: a page that is (re)loading is never a white box
            Box(Modifier.fillMaxWidth().height(pageH).clip(RoundedCornerShape(10.dp)).background(Color(com.lagradost.desktop.net.CheckWindow.pageColor())), contentAlignment = Alignment.Center) {
                com.lagradost.desktop.ui.fluent.ProgressRing(size = 28.dp, strokeWidth = 3.dp)
                Box(Modifier.matchParentSize(), propagateMinConstraints = true) { AndroidViewHost(decor) }
            }
            androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (dialog.passed) com.lagradost.desktop.ui.fluent.Icon(com.lagradost.desktop.ui.fluent.Icons.Accept, size = 14.dp, tint = c.text)
                else com.lagradost.desktop.ui.fluent.ProgressRing(size = 14.dp, strokeWidth = 2.dp)
                Box(Modifier.width(10.dp))
                val status = when {
                    dialog.passed -> com.lagradost.desktop.i18n.Tr.t("Done")
                    site.isNotBlank() -> com.lagradost.desktop.i18n.Tr.f("Waiting for {0}", site)
                    else -> com.lagradost.desktop.i18n.Tr.t("Waiting for the check")
                } + if (dialog.more > 0 && !dialog.passed) "  ·  +${dialog.more}" else ""
                com.lagradost.desktop.ui.fluent.FText(status, style = type.caption, color = if (dialog.passed) c.text else c.textTertiary, maxLines = 1, modifier = Modifier.weight(1f))
                // a page that sits on a blank or endless "Just a moment..." (seen on the owner's PC): loaded again on a click
                com.lagradost.desktop.ui.fluent.Button("Reload page", { dialog.reload() }, icon = com.lagradost.desktop.ui.fluent.Icons.Refresh)
                // more checks wait behind this one (a search in all extensions): all of them can go at once
                if (dialog.more > 0) {
                    Box(Modifier.width(8.dp))
                    com.lagradost.desktop.ui.fluent.Button("Skip all", { com.lagradost.desktop.net.CheckWindow.skipAll() })
                }
                Box(Modifier.width(8.dp))
                com.lagradost.desktop.ui.fluent.Button("Cancel", { dialog.cancel() })
            }
        }
    }
}
