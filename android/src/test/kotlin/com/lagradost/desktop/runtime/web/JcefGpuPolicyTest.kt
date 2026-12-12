package com.lagradost.desktop.runtime.web

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JcefGpuPolicyTest {

    private fun healthyLinuxEnv(
        gpuProperty: String? = null,
        gpuVideoAllowed: Boolean = true,
        skikoRenderApi: String? = "OPENGL",
        awtHeadless: Boolean = false,
        display: String? = ":0",
        waylandDisplay: String? = null,
        hasReadableDriRenderNode: Boolean = true,
        priorCrashMarkerPresent: Boolean = false,
    ) = JcefRuntime.LinuxGpuEnvironment(
        osName = "Linux",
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
        val decision = JcefRuntime.evaluateLinuxGpuPolicy(healthyLinuxEnv())
        assertFalse(decision.disableGpu)
        assertEquals(emptyList(), JcefRuntime.linuxGpuArgs(decision))
    }

    @Test
    fun waylandOnlyLinuxDesktopWithDri3KeepsHardwareGpuEnabled() {
        val decision = JcefRuntime.evaluateLinuxGpuPolicy(
            healthyLinuxEnv(display = null, waylandDisplay = "wayland-0"),
        )
        assertFalse(decision.disableGpu)
        assertEquals(emptyList(), JcefRuntime.linuxGpuArgs(decision))
    }

    @Test
    fun nonLinuxHostNeverAddsLinuxGpuDisableFlags() {
        val decision = JcefRuntime.evaluateLinuxGpuPolicy(
            JcefRuntime.LinuxGpuEnvironment(
                osName = "Windows 11",
                gpuProperty = "off",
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
        assertEquals(emptyList(), JcefRuntime.linuxGpuArgs(decision))
    }

    @Test
    fun explicitOffPropertyForcesSoftwareRenderingOnCapableLinuxHost() {
        val decision = JcefRuntime.evaluateLinuxGpuPolicy(healthyLinuxEnv(gpuProperty = "off"))
        assertTrue(decision.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.linuxGpuArgs(decision))
    }

    @Test
    fun explicitOnPropertyForcesHardwareGpuEvenOnHeadlessOrNonDriHost() {
        val decision = JcefRuntime.evaluateLinuxGpuPolicy(
            healthyLinuxEnv(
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
        assertEquals(emptyList(), JcefRuntime.linuxGpuArgs(decision))
    }

    @Test
    fun headlessAwtForcesSoftwareRenderingInAutoMode() {
        val decision = JcefRuntime.evaluateLinuxGpuPolicy(healthyLinuxEnv(awtHeadless = true))
        assertTrue(decision.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.linuxGpuArgs(decision))
    }

    @Test
    fun missingDisplayAndWaylandDisplayForcesSoftwareRenderingInAutoMode() {
        val decision = JcefRuntime.evaluateLinuxGpuPolicy(
            healthyLinuxEnv(display = "", waylandDisplay = "   "),
        )
        assertTrue(decision.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.linuxGpuArgs(decision))
    }

    @Test
    fun missingDriRenderNodeForcesSoftwareRenderingInAutoMode() {
        val decision = JcefRuntime.evaluateLinuxGpuPolicy(
            healthyLinuxEnv(hasReadableDriRenderNode = false),
        )
        assertTrue(decision.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.linuxGpuArgs(decision))
    }

    @Test
    fun safeGraphicsAndSoftwareSkikoApiForceSoftwareRenderingInAutoMode() {
        val fromGraphicsPolicy = JcefRuntime.evaluateLinuxGpuPolicy(
            healthyLinuxEnv(gpuVideoAllowed = false),
        )
        assertTrue(fromGraphicsPolicy.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.linuxGpuArgs(fromGraphicsPolicy))

        val fromSkikoProperty = JcefRuntime.evaluateLinuxGpuPolicy(
            healthyLinuxEnv(gpuVideoAllowed = true, skikoRenderApi = "SOFTWARE_FAST"),
        )
        assertTrue(fromSkikoProperty.disableGpu)
        assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.linuxGpuArgs(fromSkikoProperty))
    }

    @Test
    fun priorCrashMarkerForcesSoftwareRenderingInAutoModeAndLifecycleRecordsAndClearsMarker() {
        val tempDir = Files.createTempDirectory("jcef-gpu-marker-test").toFile()
        try {
            val marker = JcefRuntime.startupMarkerFile(tempDir)
            assertFalse(marker.exists())

            JcefRuntime.recordStartupMarker(marker)
            assertTrue(marker.isFile, "Startup marker must be written before builder.build()")

            val recoveryDecision = JcefRuntime.evaluateLinuxGpuPolicy(
                healthyLinuxEnv(priorCrashMarkerPresent = marker.isFile),
            )
            assertTrue(recoveryDecision.disableGpu)
            assertEquals(listOf("--disable-gpu", "--disable-gpu-compositing"), JcefRuntime.linuxGpuArgs(recoveryDecision))

            JcefRuntime.clearStartupMarker(marker)
            assertFalse(marker.exists(), "Startup marker must be cleared after clean initialization")

            val normalDecision = JcefRuntime.evaluateLinuxGpuPolicy(
                healthyLinuxEnv(priorCrashMarkerPresent = marker.isFile),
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
}
