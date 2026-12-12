package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExtensionWorkerBootstrapTest {
    private var prevTable: com.lagradost.desktop.runtime.res.ResourceTable? = null
    private var prevAppliedDns: Int = -1
    private var prevPluginContext: android.content.Context? = null
    private var prevDnsKey: String? = null
    private var prevHadDnsKey: Boolean = false
    private var prevDnsValue: Int = 0

    @AfterTest
    fun tearDown() {
        prevDnsKey?.let { key ->
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
            prefs.edit().apply {
                if (prevHadDnsKey) putInt(key, prevDnsValue) else remove(key)
            }.apply()
        }
        ExtensionWorker.appliedDns = prevAppliedDns
        ExtensionWorker.pluginContext = prevPluginContext
        prevTable?.let {
            ContextImpl.appResourceTable = it
            ContextImpl.invalidateResources()
        }
    }

    @Test
    fun workerBootstrapDefersResourceTableAndClientInitUntilSettingsRpc() = runBlocking {
        prevTable = ContextImpl.appResourceTable
        prevAppliedDns = ExtensionWorker.appliedDns
        prevPluginContext = ExtensionWorker.pluginContext
        val dataDir = if (AndroidRuntime.isInitialized) {
            AndroidRuntime.dataDir
        } else {
            File.createTempFile("worker-boot", "").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
        }

        val activity = DesktopBootstrap.initWorker(dataDir)
        ExtensionWorker.pluginContext = activity
        DesktopBootstrap.onCreateWorker(activity)
        ExtensionWorker.appliedDns = -1

        assertTrue(
            ContextImpl.appResourceTable is com.lagradost.desktop.runtime.res.LazyResourceTable,
            "initWorker must install LazyResourceTable instead of blocking synchronously on IndexedResourceTable",
        )
        assertEquals(-1, ExtensionWorker.appliedDns, "HTTP clients must not be initialized before initial settings RPC")

        // Start RpcPeer before warmup and verify ping is answered immediately
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        val workerPeer = RpcPeer("worker-boot-test", hostToWorkerIn, workerToHostOut) { ExtensionWorker.handle(it) }
        val hostPeer = RpcPeer("host-boot-test", workerToHostIn, hostToWorkerOut) { null }
        workerPeer.start()
        hostPeer.start()

        try {
            val clientBeforePing = app.baseClient
            val pong = hostPeer.call("ping", null, 5_000)
            assertTrue(pong.get("pid").asLong() > 0L, "ping must succeed immediately before settings/warmup")
            assertEquals(-1, ExtensionWorker.appliedDns, "ping must not trigger HTTP client initialization")
            assertSame(clientBeforePing, app.baseClient, "ping must not rebuild HTTP clients")

            // Initial settings RPC initializes HTTP clients once
            val ctx = AndroidRuntime.context
            val dnsKey = ctx.getString(R.string.dns_key)
            val defaultPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            prevDnsKey = dnsKey
            prevHadDnsKey = defaultPrefs.contains(dnsKey)
            prevDnsValue = defaultPrefs.getInt(dnsKey, 0)

            val settingsPayload = mapper.createObjectNode().apply {
                val def = mapper.createObjectNode()
                def.set<com.fasterxml.jackson.databind.JsonNode>(
                    dnsKey,
                    mapper.createObjectNode().put("t", "i").put("v", 2),
                )
                set<com.fasterxml.jackson.databind.JsonNode>("default", def)
            }
            hostPeer.call("settings", settingsPayload, 10_000)
            val clientAfterInitialSettings = app.baseClient
            assertEquals(2, ExtensionWorker.appliedDns, "initial settings RPC must apply DNS setting")
            assertNotSame(clientBeforePing, clientAfterInitialSettings, "initial settings RPC must initialize HTTP client")

            // Repeating the same settings RPC must not rebuild HTTP clients again
            hostPeer.call("settings", settingsPayload, 10_000)
            assertSame(clientAfterInitialSettings, app.baseClient, "identical settings RPC must not re-initialize HTTP client")
        } finally {
            hostPeer.close("test done")
            workerPeer.close("test done")
        }
    }
}
