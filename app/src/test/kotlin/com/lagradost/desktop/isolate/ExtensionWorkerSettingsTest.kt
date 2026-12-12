package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExtensionWorkerSettingsTest {
    private fun payload(dns: Int, adult: Boolean) = mapper.createObjectNode().apply {
        val def = mapper.createObjectNode()
        val ctx = AndroidRuntime.context
        def.set<com.fasterxml.jackson.databind.JsonNode>(
            ctx.getString(R.string.dns_key),
            mapper.createObjectNode().put("t", "i").put("v", dns),
        )
        def.set<com.fasterxml.jackson.databind.JsonNode>(
            ctx.getString(R.string.enable_nsfw_on_providers_key),
            mapper.createObjectNode().put("t", "b").put("v", adult),
        )
        set<com.fasterxml.jackson.databind.JsonNode>("default", def)
    }

    @Test
    fun dnsAndAdultSettingsTakeEffectInWorkerImmediately() {
        val freshDir = if (AndroidRuntime.isInitialized) null else File.createTempFile("worker-settings", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
        if (!AndroidRuntime.isInitialized || com.lagradost.desktop.runtime.ContextImpl.appResourceTable == null) {
            DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
        }
        // First apply: sets DNS = 2 (Cloudflare) and enableAdult = true -> rebuilds HTTP client
        val before = app.baseClient
        ExtensionWorker.applySettings(payload(dns = 2, adult = true))
        val afterDns2 = app.baseClient
        assertNotSame(before, afterDns2, "changing DNS must rebuild app.baseClient in the sandbox worker")
        assertTrue(MainAPI.settingsForProvider.enableAdult, "enableAdult must update immediately")

        // Same DNS again: must not needlessly rebuild OkHttpClient
        ExtensionWorker.applySettings(payload(dns = 2, adult = true))
        assertSame(afterDns2, app.baseClient, "unchanged DNS must keep the existing client")

        // Switching DNS back to 0 and adult off: rebuilds HTTP client and disables adult
        ExtensionWorker.applySettings(payload(dns = 0, adult = false))
        assertNotSame(afterDns2, app.baseClient, "switching DNS back must rebuild app.baseClient")
        assertFalse(MainAPI.settingsForProvider.enableAdult, "disabling adult must apply immediately")
    }

    @Test
    fun trailerSettingUpdatesLoadResponseIsTrailersEnabledOnInitialSyncAndToggle() {
        val freshDir = if (AndroidRuntime.isInitialized) null else File.createTempFile("worker-trailers", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
        if (!AndroidRuntime.isInitialized || com.lagradost.desktop.runtime.ContextImpl.appResourceTable == null) {
            DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
        }
        val ctx = AndroidRuntime.context
        val trailersKey = ctx.getString(R.string.show_trailers_key)
        val prevTrailers = com.lagradost.cloudstream3.LoadResponse.isTrailersEnabled
        fun trailerPayload(enabled: Boolean) = mapper.createObjectNode().apply {
            val def = mapper.createObjectNode()
            def.set<com.fasterxml.jackson.databind.JsonNode>(
                trailersKey,
                mapper.createObjectNode().put("t", "b").put("v", enabled),
            )
            set<com.fasterxml.jackson.databind.JsonNode>("default", def)
        }
        try {
            com.lagradost.cloudstream3.LoadResponse.isTrailersEnabled = true
            ExtensionWorker.applySettings(trailerPayload(false))
            assertFalse(com.lagradost.cloudstream3.LoadResponse.isTrailersEnabled, "initial sync with show_trailers_key=false must disable trailers")

            ExtensionWorker.applySettings(trailerPayload(true))
            assertTrue(com.lagradost.cloudstream3.LoadResponse.isTrailersEnabled, "toggling show_trailers_key=true must re-enable trailers")
        } finally {
            ExtensionWorker.applySettings(trailerPayload(prevTrailers))
            com.lagradost.cloudstream3.LoadResponse.isTrailersEnabled = prevTrailers
        }
    }
}
