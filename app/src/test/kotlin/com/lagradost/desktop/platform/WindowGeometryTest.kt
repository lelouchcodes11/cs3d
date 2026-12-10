package com.lagradost.desktop.platform

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowGeometryTest {
    private lateinit var tempDir: File
    private var prevDataDir: File? = null

    @BeforeTest
    fun setUp() {
        prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDir = File.createTempFile("wingeom", "").also { it.delete(); it.mkdirs() }
        AndroidRuntime.init(tempDir)
        WindowGeometry.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        WindowGeometry.resetForTest()
        prevDataDir?.let { AndroidRuntime.init(it) }
        tempDir.deleteRecursively()
    }

    @Test
    fun preloadCachesWindowPropertiesForCurrentDataDir() {
        val propsFile = File(tempDir, "window.properties")
        propsFile.writeText("x=120\ny=80\nwidth=1100\nheight=720\nmaximized=false\n")

        assertFalse(WindowGeometry.hasPreloadedForCurrentFile())
        WindowGeometry.preload()
        assertTrue(WindowGeometry.hasPreloadedForCurrentFile())
    }

    @Test
    fun persistWritesFloatingAndMaximizedAndSkipsWhenFullscreenOrPip() {
        val propsFile = File(tempDir, "window.properties")

        // Skip flag (fullscreen or PiP) should not write anything
        WindowGeometry.persist(
            WindowGeometry.Snapshot(
                placement = WindowPlacement.Floating,
                position = WindowPosition(100.dp, 200.dp),
                size = DpSize(900.dp, 600.dp),
                skip = true,
            ),
        )
        assertFalse(propsFile.exists(), "Skipped snapshot must not write window.properties")

        // Normal floating snapshot persists bounds
        WindowGeometry.persist(
            WindowGeometry.Snapshot(
                placement = WindowPlacement.Floating,
                position = WindowPosition(140.dp, 90.dp),
                size = DpSize(1024.dp, 640.dp),
                skip = false,
            ),
        )
        assertTrue(propsFile.isFile)
        val p1 = Properties().apply { propsFile.inputStream().use { load(it) } }
        assertEquals("140", p1.getProperty("x"))
        assertEquals("90", p1.getProperty("y"))
        assertEquals("1024", p1.getProperty("width"))
        assertEquals("640", p1.getProperty("height"))
        assertEquals("false", p1.getProperty("maximized"))

        // Maximized keeps last floating bounds and flips maximized=true
        WindowGeometry.persist(
            WindowGeometry.Snapshot(
                placement = WindowPlacement.Maximized,
                position = WindowPosition(0.dp, 0.dp),
                size = DpSize(1920.dp, 1080.dp),
                skip = false,
            ),
        )
        val p2 = Properties().apply { propsFile.inputStream().use { load(it) } }
        assertEquals("140", p2.getProperty("x"))
        assertEquals("true", p2.getProperty("maximized"))
    }

    @Test
    fun collectLatestCoalescesRapidBoundsUpdatesIntoSingleIoWrite() = runBlocking {
        val updates = MutableSharedFlow<WindowGeometry.Snapshot>(extraBufferCapacity = 32)
        val writes = AtomicInteger(0)

        val collector = launch {
            updates.collectLatest { snapshot ->
                delay(120)
                withContext(Dispatchers.IO) {
                    WindowGeometry.persist(snapshot)
                    writes.incrementAndGet()
                }
            }
        }

        // Simulate rapid dragging emitting 10 bounds updates within ~100ms
        for (i in 1..10) {
            updates.emit(
                WindowGeometry.Snapshot(
                    placement = WindowPlacement.Floating,
                    position = WindowPosition((100 + i * 10).dp, (50 + i * 5).dp),
                    size = DpSize((800 + i * 20).dp, (600 + i * 10).dp),
                    skip = false,
                ),
            )
            delay(10)
        }

        // Wait past the settle window
        delay(250)
        collector.cancel()

        assertEquals(1, writes.get(), "Rapid drag updates should coalesce into a single disk write")
        val props = Properties().apply { File(tempDir, "window.properties").inputStream().use { load(it) } }
        assertEquals("200", props.getProperty("x"))
        assertEquals("100", props.getProperty("y"))
        assertEquals("1000", props.getProperty("width"))
        assertEquals("700", props.getProperty("height"))
    }
}
