package com.lagradost.desktop.tools

import com.lagradost.cloudstream3.mapper
import java.io.File
import java.time.Instant

data class HarnessRuntimeSnapshot(
    val os: String,
    val isWindows: Boolean,
    val pluginSandboxState: String,
    val isolationEnabled: Boolean,
    val fallbackAllowed: Boolean,
    val appContainerAvailable: Boolean,
    val awtHeadless: Boolean,
    val mpvAvailable: Boolean,
)

data class PluginCheckResult(
    val key: String,
    val status: String,
    val detail: String,
    val where: String,
    val durationMs: Long,
)

data class SettingsCheckResult(
    val name: String,
    val status: String, // OK, SKIPPED, FAILED
    val hasOpenSettings: Boolean,
    val where: String,
    val reason: String? = null,
    val sandboxEvents: List<String> = emptyList(),
)

data class ProviderCheckResult(
    val name: String,
    val mainPage: String,
    val search: String,
    val load: String,
    val links: String,
    val play: String,
    val mpv: String = "-",
)

data class InvariantViolation(
    val code: String,
    val message: String,
)

data class HarnessSummary(
    val pluginsTotal: Int,
    val pluginsLoaded: Int,
    val pluginsFailed: Int,
    val settingsTotal: Int,
    val settingsOk: Int,
    val settingsWithPage: Int,
    val settingsSkipped: Int,
    val settingsFailed: Int,
    val providersTotal: Int,
    val providersWithLinks: Int,
    val providersPlayable: Int,
    val invariantFailures: Int,
)

data class HarnessReport(
    val timestamp: String,
    val repoKeys: List<String>,
    val mode: String,
    val filters: List<String>,
    val durationMs: Long,
    val timedOut: Boolean,
    val runtime: HarnessRuntimeSnapshot,
    val summary: HarnessSummary,
    val plugins: List<PluginCheckResult>,
    val settings: List<SettingsCheckResult>,
    val providers: List<ProviderCheckResult>,
    val invariants: List<InvariantViolation>,
)

object HarnessInvariants {
    private val URL_REGEX = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

    private val FATAL_SIGNATURES: List<Pair<String, String>> = listOf(
        "HEADLESS_EXCEPTION" to "HeadlessException",
        "NO_SUCH_METHOD_ERROR" to "NoSuchMethodError",
        "NO_CLASS_DEF_FOUND_ERROR" to "NoClassDefFoundError",
        "ABSTRACT_METHOD_ERROR" to "AbstractMethodError",
        "INCOMPATIBLE_CLASS_CHANGE_ERROR" to "IncompatibleClassChangeError",
        "UNSATISFIED_LINK_ERROR" to "UnsatisfiedLinkError",
    )

    fun sanitize(text: String, maxLen: Int = 200): String {
        val cleaned = URL_REGEX.replace(text, "<redacted-url>")
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
        return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen) + "..."
    }

    fun evaluate(
        runtime: HarnessRuntimeSnapshot,
        plugins: List<PluginCheckResult>,
        settings: List<SettingsCheckResult>,
        providers: List<ProviderCheckResult>,
        logLines: List<String>,
    ): List<InvariantViolation> {
        val violations = mutableListOf<InvariantViolation>()
        val seen = HashSet<String>()

        fun add(code: String, message: String) {
            val clean = sanitize(message)
            if (seen.add("$code|$clean")) {
                violations += InvariantViolation(code, clean)
            }
        }

        if (runtime.isWindows) {
            if (!runtime.isolationEnabled) {
                add("ISOLATION_DISABLED", "Windows extension isolation must remain enabled")
            }
            if (runtime.fallbackAllowed) {
                add("SANDBOX_FALLBACK_ENABLED", "Windows AppContainer in-app fallback must remain disabled")
            }
            if (!runtime.appContainerAvailable) {
                add("APPCONTAINER_UNAVAILABLE", "Windows AppContainer launcher is unavailable on this runner")
            }
            for (p in plugins) {
                if (p.status == "OK" && !p.where.equals("Sandbox", ignoreCase = true)) {
                    add("SANDBOX_FALLBACK", "Plugin ${p.key} ran outside AppContainer sandbox (where=${p.where})")
                }
            }
        }

        val candidates = ArrayList<Pair<String, String>>()
        for (p in plugins) {
            if (p.status != "OK") candidates += "plugin:${p.key}" to p.detail
        }
        for (s in settings) {
            if (s.status == "FAILED" && !s.reason.isNullOrBlank()) {
                candidates += "settings:${s.name}" to s.reason
            }
        }
        for (pr in providers) {
            for ((stage, value) in listOf(
                "mainPage" to pr.mainPage,
                "search" to pr.search,
                "load" to pr.load,
                "links" to pr.links,
                "play" to pr.play,
                "mpv" to pr.mpv,
            )) {
                if (value.contains("ERR", ignoreCase = true) || value.contains("EXC", ignoreCase = true)) {
                    candidates += "provider:${pr.name}.$stage" to value
                }
            }
        }
        for (line in logLines) {
            if (FATAL_SIGNATURES.any { (_, token) -> line.contains(token) }) {
                candidates += "log" to line
            }
        }

        for ((source, text) in candidates) {
            for ((code, token) in FATAL_SIGNATURES) {
                if (text.contains(token)) {
                    add(code, "$source: $text")
                }
            }
        }

        return violations
    }

    fun buildReport(
        repoKeys: List<String>,
        mode: String,
        filters: List<String>,
        durationMs: Long,
        timedOut: Boolean,
        runtime: HarnessRuntimeSnapshot,
        plugins: List<PluginCheckResult>,
        settings: List<SettingsCheckResult>,
        providers: List<ProviderCheckResult>,
        logLines: List<String>,
        timestamp: String = Instant.now().toString(),
    ): HarnessReport {
        val invariants = evaluate(runtime, plugins, settings, providers, logLines)
        val pluginsLoaded = plugins.count { it.status == "OK" }
        val settingsOk = settings.count { it.status == "OK" }
        val settingsWithPage = settings.count { it.status == "OK" && it.hasOpenSettings }
        val settingsSkipped = settings.count { it.status == "SKIPPED" }
        val settingsFailed = settings.count { it.status == "FAILED" }
        val providersWithLinks = providers.count { it.links.startsWith("OK") }
        val providersPlayable = providers.count { it.mpv.startsWith("PLAY") || it.play.contains("OK") || it.play.contains("m3u8 ok") }

        return HarnessReport(
            timestamp = timestamp,
            repoKeys = repoKeys,
            mode = mode,
            filters = filters,
            durationMs = durationMs,
            timedOut = timedOut,
            runtime = runtime,
            summary = HarnessSummary(
                pluginsTotal = plugins.size,
                pluginsLoaded = pluginsLoaded,
                pluginsFailed = plugins.size - pluginsLoaded,
                settingsTotal = settings.size,
                settingsOk = settingsOk,
                settingsWithPage = settingsWithPage,
                settingsSkipped = settingsSkipped,
                settingsFailed = settingsFailed,
                providersTotal = providers.size,
                providersWithLinks = providersWithLinks,
                providersPlayable = providersPlayable,
                invariantFailures = invariants.size,
            ),
            plugins = plugins.map { it.copy(detail = sanitize(it.detail)) },
            settings = settings.map { it.copy(reason = it.reason?.let { r -> sanitize(r) }) },
            providers = providers.map {
                it.copy(
                    mainPage = sanitize(it.mainPage),
                    search = sanitize(it.search),
                    load = sanitize(it.load),
                    links = sanitize(it.links),
                    play = sanitize(it.play),
                    mpv = sanitize(it.mpv),
                )
            },
            invariants = invariants,
        )
    }
}

object HarnessReportWriter {
    fun writeJson(report: HarnessReport, file: File) {
        file.parentFile?.mkdirs()
        val json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(report)
        file.writeText(json)
    }

    fun writeJunitXml(report: HarnessReport, file: File) {
        file.parentFile?.mkdirs()
        file.writeText(renderJunitXml(report))
    }

    fun renderJunitXml(report: HarnessReport): String {
        val cases = mutableListOf<String>()
        var failures = 0
        var skipped = 0

        if (report.invariants.isEmpty()) {
            cases += """  <testcase classname="ExtensionHarness.Invariants" name="desktopInvariants"/>"""
        } else {
            for ((idx, inv) in report.invariants.withIndex()) {
                failures++
                cases += """  <testcase classname="ExtensionHarness.Invariants" name="${esc("${inv.code}_$idx")}">""" +
                    """<failure message="${esc(inv.code)}">${esc(inv.message)}</failure></testcase>"""
            }
        }

        for (p in report.plugins) {
            val timeSec = "%.3f".format(java.util.Locale.US, p.durationMs / 1000.0)
            if (p.status == "OK") {
                cases += """  <testcase classname="ExtensionHarness.Plugins" name="${esc(p.key)}" time="$timeSec"/>"""
            } else {
                failures++
                cases += """  <testcase classname="ExtensionHarness.Plugins" name="${esc(p.key)}" time="$timeSec">""" +
                    """<failure message="${esc(p.status)}">${esc(p.detail)}</failure></testcase>"""
            }
        }

        for (s in report.settings) {
            when (s.status) {
                "OK" -> cases += """  <testcase classname="ExtensionHarness.Settings" name="${esc(s.name)}"/>"""
                "SKIPPED" -> {
                    skipped++
                    cases += """  <testcase classname="ExtensionHarness.Settings" name="${esc(s.name)}">""" +
                        """<skipped message="${esc(s.reason ?: "Skipped")}"/></testcase>"""
                }
                else -> {
                    failures++
                    cases += """  <testcase classname="ExtensionHarness.Settings" name="${esc(s.name)}">""" +
                        """<failure message="Settings check failed">${esc(s.reason ?: "Unknown error")}</failure></testcase>"""
                }
            }
        }

        for (pr in report.providers) {
            cases += """  <testcase classname="ExtensionHarness.Providers" name="${esc(pr.name)}"/>"""
        }

        val totalSec = "%.3f".format(java.util.Locale.US, report.durationMs / 1000.0)
        val suiteName = "ExtensionHarness.${report.repoKeys.joinToString("_")}.${report.mode}"
        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine(
                """<testsuite name="${esc(suiteName)}" tests="${cases.size}" failures="$failures" errors="0" skipped="$skipped" time="$totalSec">"""
            )
            for (c in cases) appendLine(c)
            appendLine("</testsuite>")
        }
    }

    private fun esc(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> if (ch.code >= 0x20 || ch == '\t' || ch == '\n' || ch == '\r') append(ch)
            }
        }
    }
}
