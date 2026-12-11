package com.lagradost.desktop.tools

import com.lagradost.cloudstream3.mapper
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExtensionHarnessReportingTest {
    private fun baseRuntime(
        isWindows: Boolean = false,
        isolationEnabled: Boolean = true,
        fallbackAllowed: Boolean = false,
        appContainerAvailable: Boolean = !isWindows,
    ) = HarnessRuntimeSnapshot(
        os = if (isWindows) "Windows 11" else "Linux",
        isWindows = isWindows,
        pluginSandboxState = "ENFORCING",
        isolationEnabled = isolationEnabled,
        fallbackAllowed = fallbackAllowed,
        appContainerAvailable = appContainerAvailable,
        awtHeadless = false,
        mpvAvailable = true,
    )

    @Test
    fun basePluginSettingsSkipProducesZeroFailuresAndValidReports() {
        val report = HarnessInvariants.buildReport(
            repoKeys = listOf("official"),
            mode = "audit",
            filters = emptyList(),
            durationMs = 12_345L,
            timedOut = false,
            runtime = baseRuntime(isWindows = false),
            plugins = listOf(
                PluginCheckResult("official/TestPlugin", "OK", "120 ms, where=InApp", "InApp", 120L),
            ),
            settings = listOf(
                SettingsCheckResult("TestPlugin", "OK", true, "InApp"),
                SettingsCheckResult("BaseOnlyExt", "SKIPPED", false, "InApp", "BasePlugin does not support settings pages"),
            ),
            providers = listOf(
                ProviderCheckResult("TestProvider", "OK(10)", "OK(5)", "OK(MovieLoadResponse)", "OK(2 links, 0 subs)", "HLS: m3u8 ok", "PLAY h264 t=1.2"),
            ),
            logLines = listOf("INFO loaded cleanly"),
        )

        assertTrue(report.invariants.isEmpty(), "Clean run should have zero invariant violations")
        assertEquals(1, report.summary.settingsOk)
        assertEquals(1, report.summary.settingsSkipped)
        assertEquals(0, report.summary.settingsFailed)

        val tmpDir = File.createTempFile("harness-report-", "").apply { delete(); mkdirs() }
        try {
            val jsonFile = File(tmpDir, "report.json")
            val xmlFile = File(tmpDir, "junit.xml")
            HarnessReportWriter.writeJson(report, jsonFile)
            HarnessReportWriter.writeJunitXml(report, xmlFile)

            val parsedJson = mapper.readTree(jsonFile)
            assertEquals(1, parsedJson.get("summary").get("settingsSkipped").asInt())
            assertEquals(0, parsedJson.get("summary").get("settingsFailed").asInt())
            assertEquals(0, parsedJson.get("summary").get("invariantFailures").asInt())

            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
            val suite = doc.documentElement
            assertEquals("testsuite", suite.tagName)
            assertEquals("0", suite.getAttribute("failures"))
            assertEquals("1", suite.getAttribute("skipped"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun detectsWindowsAppContainerAndFatalDesktopInvariantsAndSanitizesUrls() {
        val violations = HarnessInvariants.evaluate(
            runtime = baseRuntime(isWindows = true, appContainerAvailable = false),
            plugins = listOf(
                PluginCheckResult("phisher/ExtA", "OK", "100 ms", "InApp", 100L),
            ),
            settings = listOf(
                SettingsCheckResult("ExtB", "FAILED", false, "Sandbox", "java.awt.HeadlessException at https://secret.example/video.m3u8?token=abc"),
            ),
            providers = listOf(
                ProviderCheckResult("ProvC", "ERR(NoSuchMethodError: foo)", "-", "-", "-", "-", "-"),
            ),
            logLines = listOf("ERROR UnsatisfiedLinkError: libmpv missing"),
        )

        val codes = violations.map { it.code }.toSet()
        assertTrue("APPCONTAINER_UNAVAILABLE" in codes, "Expected APPCONTAINER_UNAVAILABLE in $codes")
        assertTrue("SANDBOX_FALLBACK" in codes, "Expected SANDBOX_FALLBACK in $codes")
        assertTrue("HEADLESS_EXCEPTION" in codes, "Expected HEADLESS_EXCEPTION in $codes")
        assertTrue("NO_SUCH_METHOD_ERROR" in codes, "Expected NO_SUCH_METHOD_ERROR in $codes")
        assertTrue("UNSATISFIED_LINK_ERROR" in codes, "Expected UNSATISFIED_LINK_ERROR in $codes")
        assertFalse(
            violations.any { it.message.contains("secret.example") || it.message.contains("token=abc") },
            "Sanitized invariant messages must redact stream URLs: $violations",
        )
    }
}
