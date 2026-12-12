package com.lagradost.desktop.ui.screens.extensions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.settings.extensions.ExtensionsViewModel
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.LocalNavEntry
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.rememberEntryState
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonBase
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.PillButton
import com.lagradost.desktop.ui.fluent.ProgressRing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.skia.EncodedImageFormat
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExtensionsActionUiTest {
    @get:Rule
    val compose = createComposeRule()

    @After
    fun tearDown() {
        Overlays.dialogs.clear()
    }

    @Test
    fun pillButtonIgnoresClicksWhenDisabledOrBusy() {
        val clicks = AtomicInteger(0)
        var enabled by mutableStateOf(true)
        var busy by mutableStateOf(false)

        compose.setContent {
            FluentTheme {
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PillButton(
                        text = if (busy) "Updating…" else "Update all",
                        glyph = Icons.Refresh,
                        primary = false,
                        onImage = false,
                        enabled = enabled,
                        busy = busy,
                        onClick = { clicks.incrementAndGet() },
                        height = 42.dp,
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Update all").assertIsDisplayed().performClick()
        assertEquals(1, clicks.get())

        enabled = false
        compose.waitForIdle()
        compose.onNodeWithText("Update all").performClick()
        assertEquals(1, clicks.get(), "Disabled PillButton must ignore clicks")

        enabled = true
        busy = true
        compose.waitForIdle()
        compose.onNodeWithText("Updating…").assertIsDisplayed().performClick()
        assertEquals(1, clicks.get(), "Busy PillButton must ignore clicks")
    }

    @Test
    fun addRepositoryDialogStaysOpenWithErrorAndDismissesOnlyOnSuccess() {
        val ext = ExtensionsViewModel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var attempts = 0
        var shouldSucceed = false
        val gate = CompletableDeferred<Unit>()
        val toasts = mutableListOf<Pair<String, Boolean>>()
        val submittedInputs = mutableListOf<Pair<String, String>>()

        try {
            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.padding(16.dp)) {}
                        DialogLayer()
                    }
                }
            }
            compose.waitForIdle()

            addRepositoryDialog(
                ext = ext,
                initialClip = "My Repo : https://invalid.example/repo.json",
                submitRepo = { input, customName ->
                    attempts++
                    submittedInputs.add(input to customName)
                    if (!shouldSucceed) {
                        AddRepositoryResult(false, error = "No repository was found at that address")
                    } else {
                        gate.await()
                        AddRepositoryResult(true, toastMessage = "Added “$customName” with 3 extensions")
                    }
                },
                onToast = { msg, err -> toasts.add(msg to err) },
                launchWork = { block -> scope.launch { block() } },
            )
            compose.waitForIdle()

            assertEquals(1, Overlays.dialogs.size)
            compose.onNodeWithText("Add repository").assertIsDisplayed()
            compose.onNodeWithText("Add").assertIsDisplayed().performClick()
            compose.waitUntil(timeoutMillis = 2_000) { attempts == 1 }
            compose.waitForIdle()

            // Dialog must stay open with inline error and typed values intact
            assertEquals(1, Overlays.dialogs.size)
            compose.onNodeWithText("No repository was found at that address").assertIsDisplayed()
            compose.onNodeWithText("https://invalid.example/repo.json").assertIsDisplayed()
            compose.onNodeWithText("My Repo").assertIsDisplayed()

            // Retry with success: shows Adding… while in flight, then dismisses on completion
            shouldSucceed = true
            compose.onNodeWithText("Add").performClick()
            compose.waitUntil(timeoutMillis = 2_000) { attempts == 2 }
            compose.waitForIdle()
            compose.onNodeWithText("Adding…").assertIsDisplayed()
            assertEquals(1, Overlays.dialogs.size)

            gate.complete(Unit)
            compose.waitUntil(timeoutMillis = 2_000) { Overlays.dialogs.isEmpty() }
            compose.waitForIdle()

            assertTrue(Overlays.dialogs.isEmpty())
            assertEquals(1, toasts.size)
            assertEquals("Added “My Repo” with 3 extensions", toasts[0].first)
            assertFalse(toasts[0].second)
            assertEquals("https://invalid.example/repo.json" to "My Repo", submittedInputs.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun entryStatePersistsSelectedTabQueryAndListStatesAcrossNavigation() {
        val extensionsEntry = Entry(Route.Extensions)
        val homeEntry = Entry(Route.Home)
        var activeEntry by mutableStateOf(extensionsEntry)

        var observedSelected: String? = null
        var observedQuery = ""
        var observedListStates: MutableMap<String, LazyListState>? = null
        var selectTabFn: ((String) -> Unit)? = null
        var setQueryFn: ((String) -> Unit)? = null

        compose.setContent {
            CompositionLocalProvider(LocalNavEntry provides activeEntry) {
                if (activeEntry == extensionsEntry) {
                    var selected by rememberEntryState("extensions:selected") { mutableStateOf<String?>("__installed__") }
                    var query by rememberEntryState("extensions:query") { mutableStateOf("") }
                    val listStates = rememberEntryState("extensions:listStates") { mutableMapOf<String, LazyListState>() }

                    observedSelected = selected
                    observedQuery = query
                    observedListStates = listStates
                    selectTabFn = { next ->
                        if (selected != next) {
                            selected = next
                            query = ""
                        }
                    }
                    setQueryFn = { query = it }
                }
            }
        }
        compose.waitForIdle()
        assertEquals("__installed__", observedSelected)
        assertEquals("", observedQuery)

        selectTabFn!!.invoke("https://repo-a.example/repo.json")
        setQueryFn!!.invoke("anime")
        val repoState = observedListStates!!.getOrPut("https://repo-a.example/repo.json") { LazyListState(firstVisibleItemIndex = 4) }
        compose.waitForIdle()
        assertEquals("https://repo-a.example/repo.json", observedSelected)
        assertEquals("anime", observedQuery)

        // Navigate away to Home and return to Extensions
        activeEntry = homeEntry
        compose.waitForIdle()
        activeEntry = extensionsEntry
        compose.waitForIdle()

        assertEquals("https://repo-a.example/repo.json", observedSelected)
        assertEquals("anime", observedQuery)
        assertEquals(repoState, observedListStates["https://repo-a.example/repo.json"])

        // Selecting the same tab keeps the query; selecting a different tab clears it
        selectTabFn.invoke("https://repo-a.example/repo.json")
        compose.waitForIdle()
        assertEquals("anime", observedQuery)

        selectTabFn.invoke("https://repo-b.example/repo.json")
        compose.waitForIdle()
        assertEquals("https://repo-b.example/repo.json", observedSelected)
        assertEquals("", observedQuery)
    }

    @Test
    fun renderExtensionsActionControlsPreviewWhenRequested() {
        val outPath = System.getenv("EXTENSIONS_SCREENSHOT_OUT") ?: return
        val ext = ExtensionsViewModel()
        addRepositoryDialog(
            ext = ext,
            initialClip = "Phisher Repo : https://invalid.example/repo.json",
            submitRepo = { _, _ -> AddRepositoryResult(false, error = "No repository was found at that address") },
            launchWork = { block -> kotlinx.coroutines.runBlocking { block() } },
        )
        val scene = ImageComposeScene(width = 960, height = 560, density = Density(1f)) {
            FluentTheme {
                val c = Fluent.colors
                Box(Modifier.fillMaxSize().background(c.bg)) {
                    Column(
                        Modifier.fillMaxWidth().padding(28.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        FText("Extensions Action Controls", style = Fluent.type.subtitle)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            PillButton("Updating…", Icons.Refresh, primary = false, onImage = false, enabled = false, busy = true, onClick = {}, height = 42.dp)
                            PillButton("Add repository", Icons.Add, primary = true, onClick = {}, height = 42.dp)
                            ButtonBase(onClick = {}, kind = ButtonKind.Standard, enabled = false, height = 34.dp) { color ->
                                ProgressRing(size = 14.dp, strokeWidth = 2.dp, color = c.accent)
                                Box(Modifier.width(8.dp))
                                FText("Installing…", style = Fluent.type.body, color = color, maxLines = 1, softWrap = false)
                            }
                            ButtonBase(onClick = {}, modifier = Modifier.width(34.dp), kind = ButtonKind.Standard, enabled = false, height = 34.dp, contentPadding = PaddingValues(0.dp)) {
                                ProgressRing(size = 16.dp, strokeWidth = 2.dp, color = c.accent)
                            }
                            PillButton("Installing…", Icons.Download, primary = true, enabled = false, busy = true, onClick = {}, height = 34.dp)
                            PillButton("Install", Icons.Download, primary = true, onClick = {}, height = 34.dp)
                        }
                    }
                    DialogLayer()
                }
            }
        }
        try {
            scene.render(0L)
            val image = scene.render(250_000_000L)
            val bytes = image.encodeToData(EncodedImageFormat.PNG)?.bytes ?: error("Failed to encode PNG")
            File(outPath).writeBytes(bytes)
        } finally {
            scene.close()
            Overlays.dialogs.clear()
        }
    }
}
