package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.lagradost.cloudstream3.ui.search.SearchViewModel
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.ui.fluent.BelowAnchor
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FlyoutSurface
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction

/** Whether the bar of the current look has a search box on the pages other than Home (the floating bar, the floating dock and the skins have none) */
fun barHasSearchBox(): Boolean =
    com.lagradost.desktop.ui.fluent.Skins.spec == null && com.lagradost.desktop.ui.fluent.Appearance.navPosition.let {
        it != com.lagradost.desktop.ui.fluent.NavPosition.Floating && it != com.lagradost.desktop.ui.fluent.NavPosition.Dock
    }

/** The search box of the title bar: type-ahead suggestions and recent searches in a flyout */
@Composable
fun GlobalSearchBox(modifier: Modifier = Modifier, only: String? = null, onBlur: () -> Unit = {}, onDone: () -> Unit = {}) {
    val vm = appVm<SearchViewModel>()
    var focused by remember { mutableStateOf(false) }
    val hadFocus = remember { booleanArrayOf(false) }
    val text = ShellState.searchText
    val warming = LocalWarmup.current
    val pageActive = LocalPageActive.current

    if (!warming && pageActive) {
        androidx.compose.runtime.DisposableEffect(Unit) {
            val unregister = ShellState.registerSearchFocusTarget()
            onDispose { unregister() }
        }
    }

    // Navigation also changes the title bar text. Only an active input observes
    // suggestions and recent searches, so unfocused search updates never recompose the TopBar.
    val rows: List<Pair<String, Boolean>> = if (focused && !warming && pageActive) {
        val suggestions by vm.searchSuggestions.observeAsState()
        val history by vm.currentHistory.observeAsState()
        LaunchedEffect(text) {
            vm.fetchSuggestions(text)
            if (text.isEmpty()) vm.updateHistory()
        }
        DisposableEffect(vm) { onDispose { vm.clearSuggestions() } }
        when {
            text.length >= 2 -> suggestions.orEmpty().take(8).map { it to false }
            text.isEmpty() -> history.orEmpty().take(6).map { it.searchText to true }
            else -> emptyList()
        }
    } else {
        emptyList()
    }

    fun submit(q: String) {
        val query = q.trim()
        if (query.isEmpty()) return
        ShellState.searchText = query
        vm.clearSuggestions()
        Navigator.search(query, only)
        onDone()
    }

    GlobalSearchField(
        text = text,
        onTextChange = { ShellState.searchText = it },
        rows = rows,
        placeholder = when {
            focused && only != null -> only
            only != null -> "Search in $only…   (Ctrl+K)"
            else -> "Search all extensions…   (Ctrl+K)"
        },
        focusRequester = ShellState.searchFocus,
        onSubmit = ::submit,
        onFocusChange = { focused = it; if (it) hadFocus[0] = true else if (hadFocus[0]) { hadFocus[0] = false; onBlur() } },
        modifier = modifier,
    )
}

@Composable
internal fun GlobalSearchField(
    text: String,
    onTextChange: (String) -> Unit,
    rows: List<Pair<String, Boolean>>,
    placeholder: String,
    focusRequester: FocusRequester,
    onSubmit: (String) -> Unit,
    onFocusChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    var activeIndex by remember { mutableStateOf(-1) }
    var popupDismissed by remember { mutableStateOf(false) }
    var anchorWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    LaunchedEffect(text, rows) {
        activeIndex = -1
        popupDismissed = false
    }
    val popupOpen = focused && !popupDismissed && rows.isNotEmpty()
    if (popupOpen) {
        DisposableEffect(Unit) {
            val unregister = ShellState.registerOpenSearchSuggestions()
            onDispose { unregister() }
        }
    }

    Box(modifier.onSizeChanged { anchorWidthPx = it.width }) {
        TextBox(
            value = text,
            onValueChange = onTextChange,
            placeholder = placeholder,
            leadingIcon = Icons.Search,
            focusRequester = focusRequester,
            onSubmit = { onSubmit(rows.getOrNull(activeIndex)?.first ?: text) },
            onKey = { e ->
                if (e.type != KeyEventType.KeyDown || !focused || rows.isEmpty()) false
                else when (e.key) {
                    Key.DirectionDown -> {
                        if (popupDismissed) {
                            popupDismissed = false
                            activeIndex = 0
                        } else {
                            activeIndex = (activeIndex + 1).coerceAtMost(rows.lastIndex)
                        }
                        true
                    }
                    Key.DirectionUp -> {
                        if (!popupOpen) false
                        else {
                            activeIndex = (activeIndex - 1).coerceAtLeast(-1)
                            true
                        }
                    }
                    Key.NumPadEnter -> {
                        onSubmit(rows.getOrNull(activeIndex)?.first ?: text)
                        true
                    }
                    Key.Escape -> {
                        if (popupOpen) {
                            activeIndex = -1
                            popupDismissed = true
                            true
                        } else false
                    }
                    else -> false
                }
            },
            // the first report of a box that was never focused is "not focused": that is not a loss of focus
            onFocusChange = {
                focused = it
                if (!it) {
                    activeIndex = -1
                    popupDismissed = false
                }
                onFocusChange(it)
            },
            modifier = Modifier.fillMaxWidth(),
            pill = true,
            height = 38.dp,
        )
        if (popupOpen) {
            val popupWidth = if (anchorWidthPx > 0) with(density) { anchorWidthPx.toDp() } else 480.dp
            Popup(popupPositionProvider = BelowAnchor(4), properties = PopupProperties(focusable = false)) {
                FlyoutSurface(Modifier.width(popupWidth)) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        rows.forEachIndexed { index, (s, isHistory) ->
                            SuggestionRow(s, isHistory, active = index == activeIndex) { onSubmit(s) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestionRow(text: String, history: Boolean, active: Boolean = false, onClick: () -> Unit) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(com.lagradost.desktop.ui.fluent.FluentShapes.row)
    Row(
        Modifier
            .padding(horizontal = 4.dp)
            .fillMaxWidth()
            .height(36.dp)
            .clip(shape)
            .background(if (hovered || active) c.subtleHover else Color.Transparent, shape)
            .fluentClickable(source, true, shape, Role.Button, onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (history) Icons.History else Icons.Search, size = 14.dp, tint = c.textSecondary)
        Box(Modifier.width(12.dp))
        FText(text, maxLines = 1)
    }
}
