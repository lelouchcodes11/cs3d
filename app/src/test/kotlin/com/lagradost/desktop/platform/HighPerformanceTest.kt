package com.lagradost.desktop.platform

import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.screens.settings.setPerformanceMode
import java.lang.management.ManagementFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HighPerformanceTest {
    private lateinit var previousPerformance: PerformanceMode

    @BeforeTest
    fun setUp() {
        previousPerformance = Appearance.performance
    }

    @AfterTest
    fun tearDown() {
        Appearance.performance = previousPerformance
        HighPerformance.applyMode(Appearance.light, Appearance.highPerformance)
    }

    @Test
    fun applyModeSelectsExpectedHeapTargetAndWindowsPriorityForAllCombinations() {
        data class Case(
            val light: Boolean,
            val highPerformance: Boolean,
            val expectedTarget: Long,
            val expectedPriority: Int,
            val expectedPrefix: String,
            val expectedPriorityNote: String,
        )

        val cases = listOf(
            Case(false, false, HighPerformance.NORMAL_SOFT_MAX, HighPerformance.NORMAL_PRIORITY_CLASS, "off: ", "priority normal"),
            Case(false, true, HighPerformance.SMOOTH_SOFT_MAX, HighPerformance.ABOVE_NORMAL_PRIORITY_CLASS, "on: ", "priority above normal"),
            Case(true, false, HighPerformance.LIGHT_SOFT_MAX, HighPerformance.NORMAL_PRIORITY_CLASS, "light: ", "priority normal"),
            // light takes precedence over highPerformance
            Case(true, true, HighPerformance.LIGHT_SOFT_MAX, HighPerformance.NORMAL_PRIORITY_CLASS, "light: ", "priority normal"),
        )

        for (c in cases) {
            var appliedHeap: Long? = null
            var appliedPriority: Int? = null
            HighPerformance.applyMode(
                light = c.light,
                highPerformance = c.highPerformance,
                isWindows = true,
                setSoftMaxHeapSize = { appliedHeap = it },
                setPriorityClass = { appliedPriority = it; true },
            )
            assertEquals(HighPerformance.softMax(c.expectedTarget), appliedHeap, "wrong SoftMaxHeapSize for $c")
            assertEquals(c.expectedPriority, appliedPriority, "wrong priority class for $c")
            assertTrue(HighPerformance.note.startsWith(c.expectedPrefix), "note=${HighPerformance.note}")
            assertTrue(HighPerformance.note.contains("${c.expectedTarget / (1024 * 1024)} MB"), "note=${HighPerformance.note}")
            assertTrue(HighPerformance.note.contains(c.expectedPriorityNote), "note=${HighPerformance.note}")
        }
    }

    @Test
    fun applyModeSkipsWindowsPriorityOnNonWindows() {
        var priorityCalled = false
        var appliedHeap: Long? = null
        HighPerformance.applyMode(
            light = false,
            highPerformance = true,
            isWindows = false,
            setSoftMaxHeapSize = { appliedHeap = it },
            setPriorityClass = { priorityCalled = true; true },
        )
        assertEquals(HighPerformance.softMax(HighPerformance.SMOOTH_SOFT_MAX), appliedHeap)
        assertEquals(false, priorityCalled)
        assertTrue(HighPerformance.note.startsWith("on: "), "note=${HighPerformance.note}")
    }

    @Test
    fun performanceSettingsTransitionsAndAppearanceResetSyncHighPerformanceImmediately() {
        val bean = ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean::class.java)

        fun assertMatchesCurrentAppearance(context: String) {
            val expectedPrefix = when {
                Appearance.light -> "light: "
                Appearance.highPerformance -> "on: "
                else -> "off: "
            }
            val expectedTarget = when {
                Appearance.light -> HighPerformance.LIGHT_SOFT_MAX
                Appearance.highPerformance -> HighPerformance.SMOOTH_SOFT_MAX
                else -> HighPerformance.NORMAL_SOFT_MAX
            }
            assertTrue(
                HighPerformance.note.startsWith(expectedPrefix),
                "$context: expected note starting with '$expectedPrefix', got '${HighPerformance.note}'",
            )
            assertTrue(
                HighPerformance.note.contains("${expectedTarget / (1024 * 1024)} MB"),
                "$context: expected target MB in note '${HighPerformance.note}'",
            )
            val actualSoftMax = bean.getVMOption("SoftMaxHeapSize").value.toLong()
            assertEquals(
                HighPerformance.softMax(expectedTarget),
                actualSoftMax,
                "$context: SoftMaxHeapSize VM option mismatch",
            )
        }

        // Initialize baseline note & VM option to match current mode
        HighPerformance.applyMode(Appearance.light, Appearance.highPerformance)

        // Test every ordered pair of PerformanceMode transitions
        for (from in PerformanceMode.entries) {
            setPerformanceMode(from)
            assertMatchesCurrentAppearance("baseline=$from")
            for (to in PerformanceMode.entries) {
                setPerformanceMode(to)
                assertMatchesCurrentAppearance("$from -> $to")
            }
        }

        // Verify Appearance.reset() from Smooth updates HighPerformance immediately
        setPerformanceMode(PerformanceMode.Smooth)
        assertMatchesCurrentAppearance("before reset from Smooth")
        Appearance.reset()
        assertEquals(PerformanceMode.Auto, Appearance.performance)
        assertMatchesCurrentAppearance("after reset from Smooth")

        // Verify Appearance.reset() from Light updates HighPerformance immediately
        setPerformanceMode(PerformanceMode.Light)
        assertMatchesCurrentAppearance("before reset from Light")
        Appearance.reset()
        assertEquals(PerformanceMode.Auto, Appearance.performance)
        assertMatchesCurrentAppearance("after reset from Light")
    }
}
