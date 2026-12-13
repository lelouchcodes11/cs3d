package com.lagradost.desktop.runtime.web

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JcefGpuPolicyTest {

    @AfterTest
    fun tearDown() {
        JcefRuntime.clearActivePagesForTest()
    }

    private fun healthyEnv(
        osName: String = "Linux",
        gpuProperty: String? = null,
        gpuVideoAllowed: Boolean = true,
        skikoRenderApi: String? = "OPENGL",
        awtHeadless: Boolean = false,
        display: String? = ":0",
        waylandDisplay: String? = null,
        hasReadableDriRenderNode: Boolean = true,
        priorCrashMarkerPresent: Boolean = false,
    ) = JcefRuntime.GpuEnvironment(
        osName = osName,
        gpuProperty = gpuProperty,
        gpuVideoAllowed = gpuVideoAllowed,
        skikoRenderApi = skikoRenderApi,
        awtHeadless = awtHeadless,
        display = display,
        waylandDisplay = waylandDisplay,
        hasReadableDriRenderNode = hasReadableDriRenderNode,
        priorCrashMarkerPresent = priorCrashMarkerPresent,
    )

    @Test
    fun driCapableLinuxDesktopKeepsHardwareGpuEnabledInAutoMode() {
        val decision = JcefRuntime.evaluateGpuPolicy(healthyEnv())
        assertFalse(decision.disableGpu)
        assertEquals(emptyList(), JcefRuntime.gpuArgs(decision))
    }

    @Test
    fun waylandOnlyLinuxDesktopWithDri3KeepsHardwareGpuEnabled() {
        val decision = JcefRuntime.evaluateGpuPolicy(
            healthyEnv(display = null, waylandDisplay = "wayland-0"),
        )
        assertFalse(decision.disableGpu)
        assertEquals(emptyList(), JcefRuntime.gpuArgs(decision))
    }

    @Test
    fun windowsAndMacOsKeepHardwareGpuWhenHealthyIgnoringLinuxOnlySignals() {
        for (os in listOf("Windows 11", "Mac OS X")) {
            val decision = JcefRuntime.evaluateGpuPolicy(
                healthyEnv(
                    osName = os,
                    gpuProperty = null,
                    gpuVideoAllowed = true,
                    skikoRenderApi = if (os.startsWith("Win")) "DIRECT3D" else "METAL",
                    awtHeadless = true,
                    display = null,
                    waylandDisplay = null,
                    hasReadableDriRenderNode = false,
                    priorCrashMarkerPresent = true,
                ),
            )
            assertFalse(decision.disableGpu, "$os should keep hardware GPU enabled when healthy")
            assertEquals(emptyList(), JcefRuntime.gpuArgs(decision))
        }
    }

    @Test
    fun windowsAndMacOsHonorSafeGraphicsSoftwareSkikoAndExplicitOff() {
        for (os in listOf("Windows 11", "Mac OS X")) {
            val fromGpuVideoBlocked = JcefRuntime.evaluateGpuPolicy(
                healthyEnv(osName = os, gpuVideoAllowed = false),
            )
            assertTrue(fromGpuVideoBlocked.disableGpu, "$os must disable GPU when gpuVideoAllowed=false")
            assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(fromGpuVideoBlocked))

            val fromSoftwareSkiko = JcefRuntime.evaluateGpuPolicy(
                healthyEnv(osName = os, gpuVideoAllowed = true, skikoRenderApi = "SOFTWARE_FAST"),
            )
            assertTrue(fromSoftwareSkiko.disableGpu, "$os must disable GPU when skikoRenderApi=SOFTWARE_FAST")
            assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(fromSoftwareSkiko))

            val fromExplicitOff = JcefRuntime.evaluateGpuPolicy(
                healthyEnv(osName = os, gpuProperty = "off", gpuVideoAllowed = true, skikoRenderApi = "DIRECT3D"),
            )
            assertTrue(fromExplicitOff.disableGpu, "$os must disable GPU when -Dcloudstream.jcef.gpu=off")
            assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(fromExplicitOff))

            val fromExplicitOn = JcefRuntime.evaluateGpuPolicy(
                healthyEnv(osName = os, gpuProperty = "on", gpuVideoAllowed = false, skikoRenderApi = "SOFTWARE_FAST"),
            )
            assertFalse(fromExplicitOn.disableGpu, "$os must honor -Dcloudstream.jcef.gpu=on override")
            assertEquals(emptyList(), JcefRuntime.gpuArgs(fromExplicitOn))
        }
    }

    @Test
    fun explicitOffPropertyForcesSoftwareRenderingOnCapableLinuxHost() {
        val decision = JcefRuntime.evaluateGpuPolicy(healthyEnv(gpuProperty = "off"))
        assertTrue(decision.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(decision))
    }

    @Test
    fun explicitOnPropertyForcesHardwareGpuEvenOnHeadlessOrNonDriHost() {
        val decision = JcefRuntime.evaluateGpuPolicy(
            healthyEnv(
                gpuProperty = "on",
                gpuVideoAllowed = false,
                skikoRenderApi = "SOFTWARE_FAST",
                awtHeadless = true,
                display = null,
                waylandDisplay = null,
                hasReadableDriRenderNode = false,
                priorCrashMarkerPresent = true,
            ),
        )
        assertFalse(decision.disableGpu)
        assertEquals(emptyList(), JcefRuntime.gpuArgs(decision))
    }

    @Test
    fun headlessAwtForcesSoftwareRenderingInAutoMode() {
        val decision = JcefRuntime.evaluateGpuPolicy(healthyEnv(awtHeadless = true))
        assertTrue(decision.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(decision))
    }

    @Test
    fun missingDisplayAndWaylandDisplayForcesSoftwareRenderingInAutoMode() {
        val decision = JcefRuntime.evaluateGpuPolicy(
            healthyEnv(display = "", waylandDisplay = "   "),
        )
        assertTrue(decision.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(decision))
    }

    @Test
    fun missingDriRenderNodeForcesSoftwareRenderingInAutoMode() {
        val decision = JcefRuntime.evaluateGpuPolicy(
            healthyEnv(hasReadableDriRenderNode = false),
        )
        assertTrue(decision.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(decision))
    }

    @Test
    fun safeGraphicsAndSoftwareSkikoApiForceSoftwareRenderingInAutoMode() {
        val fromGraphicsPolicy = JcefRuntime.evaluateGpuPolicy(
            healthyEnv(gpuVideoAllowed = false),
        )
        assertTrue(fromGraphicsPolicy.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(fromGraphicsPolicy))

        val fromSkikoProperty = JcefRuntime.evaluateGpuPolicy(
            healthyEnv(gpuVideoAllowed = true, skikoRenderApi = "SOFTWARE_FAST"),
        )
        assertTrue(fromSkikoProperty.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(fromSkikoProperty))
    }

    @Test
    fun priorCrashMarkerForcesSoftwareRenderingInAutoModeAndLifecycleRecordsAndClearsMarker() {
        val tempDir = Files.createTempDirectory("jcef-gpu-marker-test").toFile()
        try {
            val marker = JcefRuntime.startupMarkerFile(tempDir)
            assertFalse(marker.exists())

            JcefRuntime.recordStartupMarker(marker)
            assertTrue(marker.isFile, "Startup marker must be written before builder.build()")

            val recoveryDecision = JcefRuntime.evaluateGpuPolicy(
                healthyEnv(priorCrashMarkerPresent = marker.isFile),
            )
            assertTrue(recoveryDecision.disableGpu)
            assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.gpuArgs(recoveryDecision))

            JcefRuntime.clearStartupMarker(marker)
            assertFalse(marker.exists(), "Startup marker must be cleared after clean initialization")

            val normalDecision = JcefRuntime.evaluateGpuPolicy(
                healthyEnv(priorCrashMarkerPresent = marker.isFile),
            )
            assertFalse(normalDecision.disableGpu)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun hasReadableDriRenderNodeDetectsRenderDNodesOnly() {
        val tempDir = Files.createTempDirectory("dri-probe-test").toFile()
        try {
            assertFalse(JcefRuntime.hasReadableDriRenderNode(File(tempDir, "missing")))
            assertFalse(JcefRuntime.hasReadableDriRenderNode(tempDir))

            // card0 alone is not a DRI3 render node
            File(tempDir, "card0").writeText("")
            assertFalse(JcefRuntime.hasReadableDriRenderNode(tempDir))

            // Directory named renderD128 must not count
            File(tempDir, "renderD128").mkdir()
            assertFalse(JcefRuntime.hasReadableDriRenderNode(tempDir))
            File(tempDir, "renderD128").delete()

            // Readable renderD128 node succeeds
            val node = File(tempDir, "renderD128").apply { writeText("") }
            assertTrue(JcefRuntime.hasReadableDriRenderNode(tempDir))

            node.delete()
            assertFalse(JcefRuntime.hasReadableDriRenderNode(tempDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun buildJcefArgsScalesRendererLimitAndKeepsCloudflareFlags() {
        val normalArgs = JcefRuntime.buildJcefArgs(
            policy = BrowserRuntimePolicy(gpuAllowed = true, lowEnd = false),
            gpuDecision = JcefRuntime.GpuDecision(disableGpu = false, reason = "ok"),
        )
        assertTrue("--renderer-process-limit=4" in normalArgs)
        assertFalse("--disable-gpu" in normalArgs)
        assertTrue("--disable-background-timer-throttling" in normalArgs)
        assertTrue("--disable-renderer-backgrounding" in normalArgs)
        assertTrue("--disable-backgrounding-occluded-windows" in normalArgs)

        val lowEndSafeArgs = JcefRuntime.buildJcefArgs(
            policy = BrowserRuntimePolicy(gpuAllowed = false, lowEnd = true),
            gpuDecision = JcefRuntime.GpuDecision(disableGpu = true, reason = "safe graphics"),
        )
        assertTrue("--renderer-process-limit=2" in lowEndSafeArgs)
        assertTrue("--disable-gpu" in lowEndSafeArgs)
        assertTrue("--disable-gpu-compositing" in lowEndSafeArgs)
        assertTrue("--disable-background-timer-throttling" in lowEndSafeArgs)
        assertTrue("--disable-renderer-backgrounding" in lowEndSafeArgs)
        assertTrue("--disable-backgrounding-occluded-windows" in lowEndSafeArgs)
    }

    @Test
    fun periodicCookiePullSkipsWhenNoActiveJcefPagesAndResumesWhenRegistered() {
        val polls = AtomicInteger(0)
        val refresh: (() -> Unit) -> Unit = { then ->
            polls.incrementAndGet()
            then()
        }

        assertEquals(0, JcefRuntime.activePageCount)
        assertFalse(JcefRuntime.runPeriodicCookiePull(refresh))
        assertEquals(0, polls.get())

        val page = Any()
        JcefRuntime.registerActivePage(page)
        assertEquals(1, JcefRuntime.activePageCount)
        assertTrue(JcefRuntime.runPeriodicCookiePull(refresh))
        assertEquals(1, polls.get())

        JcefRuntime.unregisterActivePage(page)
        assertEquals(0, JcefRuntime.activePageCount)
        assertFalse(JcefRuntime.runPeriodicCookiePull(refresh))
        assertEquals(1, polls.get())
    }
}
