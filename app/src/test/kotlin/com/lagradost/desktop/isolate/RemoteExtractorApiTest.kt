package com.lagradost.desktop.isolate

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteExtractorApiTest {
    private val peers = mutableListOf<RpcPeer>()
    private val registered = mutableListOf<ExtractorApi>()

    @AfterTest
    fun tearDown() {
        peers.forEach { it.close("test over") }
        peers.clear()
        extractorApis.withLock {
            extractorApis.removeAll { it in registered || it is ExtensionWorker.HostExtractorApi }
        }
        registered.clear()
    }

    private fun connect(serve: suspend (RpcPeer.Incoming) -> JsonNode?): RpcPeer {
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, 1 shl 16)
        val toCaller = PipedOutputStream()
        val callerIn = PipedInputStream(toCaller, 1 shl 16)
        val caller = RpcPeer("caller", callerIn, toServer) { null }
        val server = RpcPeer("server", serverIn, toCaller, serve = serve)
        peers += caller
        peers += server
        caller.start()
        server.start()
        return caller
    }

    private fun register(path: String, api: ExtractorApi): ExtractorApi {
        api.sourcePlugin = path
        extractorApis.add(api)
        registered += api
        return api
    }

    @Test
    fun mirrorExtractorsSharingNameDispatchByMainUrlAndFallbackWhenAbsent() = runBlocking {
        val path = "/plugins/mirrors.cs3"
        val mirrorA = register(
            path,
            object : ExtractorApi() {
                override val name = "EarnVids"
                override val mainUrl = "https://smoothpre.com"
                override val requiresReferer = true
                override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
                    callback(newExtractorLink(name, "smooth", "$mainUrl/video.m3u8", ExtractorLinkType.M3U8))
                }
            },
        )
        val mirrorB = register(
            path,
            object : ExtractorApi() {
                override val name = "EarnVids"
                override val mainUrl = "https://dhtpre.com"
                override val requiresReferer = true
                override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
                    callback(newExtractorLink(name, "dht", "$mainUrl/video.m3u8", ExtractorLinkType.M3U8))
                }
            },
        )

        val rpc = connect(ExtensionWorker::handle)
        val rpcCall: RemoteCall = { op, body, timeoutMs, onEvent -> rpc.call(op, body, timeoutMs, onEvent) }

        val remoteA = RemoteExtractorApi(RemoteExtractorApi.Meta(mirrorA.name, mirrorA.mainUrl, mirrorA.requiresReferer), path, rpcCall)
        val remoteB = RemoteExtractorApi(RemoteExtractorApi.Meta(mirrorB.name, mirrorB.mainUrl, mirrorB.requiresReferer), path, rpcCall)

        val linksA = mutableListOf<ExtractorLink>()
        remoteA.getUrl("https://smoothpre.com/e/1", "https://ref.test", {}) { linksA += it }
        assertEquals(listOf("https://smoothpre.com/video.m3u8"), linksA.map { it.url })

        val linksB = mutableListOf<ExtractorLink>()
        remoteB.getUrl("https://dhtpre.com/e/2", "https://ref.test", {}) { linksB += it }
        assertEquals(listOf("https://dhtpre.com/video.m3u8"), linksB.map { it.url })

        // Fallback when mainUrl is absent matches by sourcePlugin + name
        val fallbackLinks = mutableListOf<ExtractorLink>()
        val noMainUrlBody = mapper.createObjectNode().put("path", path).put("name", "EarnVids").put("url", "https://smoothpre.com/e/3")
        rpc.call("extract", noMainUrlBody, 15_000) { op, node ->
            if (op == "link") IsolationSerde.read(node, ExtractorLink::class.java)?.let { fallbackLinks += it }
        }
        assertEquals(listOf("https://smoothpre.com/video.m3u8"), fallbackLinks.map { it.url })
    }

    @Test
    fun twoArgGetUrlAndGetExtractorUrlOverloadsWorkAndSkipRpcWhenNotOverridden() = runBlocking {
        val path = "/plugins/overloads.cs3"
        val custom = register(
            path,
            object : ExtractorApi() {
                override val name = "CustomExt"
                override val mainUrl = "https://custom.test"
                override val requiresReferer = false
                override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> =
                    listOf(newExtractorLink(name, "720p", "$url?ref=${referer.orEmpty()}", ExtractorLinkType.VIDEO))

                override fun getExtractorUrl(id: String): String = "$mainUrl/embed/$id"
            },
        )
        val plain = register(
            path,
            object : ExtractorApi() {
                override val name = "PlainExt"
                override val mainUrl = "https://plain.test"
                override val requiresReferer = false
            },
        )

        assertTrue(ExtensionWorker.overridesExtractorUrl(custom))
        assertFalse(ExtensionWorker.overridesExtractorUrl(plain))

        val rpc = connect(ExtensionWorker::handle)
        var rpcCalls = 0
        val countingCall: RemoteCall = { op, body, timeoutMs, onEvent ->
            rpcCalls++
            rpc.call(op, body, timeoutMs, onEvent)
        }

        val remoteCustom = RemoteExtractorApi(
            RemoteExtractorApi.Meta(custom.name, custom.mainUrl, custom.requiresReferer, hasCustomExtractorUrl = true),
            path,
            countingCall,
        )
        val links = remoteCustom.getUrl("https://custom.test/v/1", "https://site.test")
        assertEquals(1, links.size)
        assertEquals("https://custom.test/v/1?ref=https://site.test", links[0].url)
        assertEquals("https://custom.test/embed/abc123", remoteCustom.getExtractorUrl("abc123"))

        val callsBeforePlain = rpcCalls
        val remotePlain = RemoteExtractorApi(
            RemoteExtractorApi.Meta(plain.name, plain.mainUrl, plain.requiresReferer, hasCustomExtractorUrl = false),
            path,
            countingCall,
        )
        assertEquals("raw-id-42", remotePlain.getExtractorUrl("raw-id-42"))
        assertEquals(callsBeforePlain, rpcCalls, "Non-overriding extractor must skip RPC for getExtractorUrl")
    }

    @Test
    fun hostExtractValidatesHostRegistrationAndPrivateNetworkGuard() = runBlocking {
        val trustedPath = "/plugins/trusted.cs3"
        val sandboxPath = "/plugins/sandboxed.cs3"

        val trusted = register(
            trustedPath,
            object : ExtractorApi() {
                override val name = "TrustedHost"
                override val mainUrl = "https://trusted.example"
                override val requiresReferer = false
                override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
                    subtitleCallback(SubtitleFile("en", "https://8.8.8.8/sub.vtt"))
                    callback(newExtractorLink(name, "1080p", url, ExtractorLinkType.M3U8))
                }

                override fun getExtractorUrl(id: String): String = "$mainUrl/e/$id"
            },
        )
        // A RemoteExtractorApi in extractorApis must NOT be callable via hostExtract
        val remoteProxy = register(
            sandboxPath,
            RemoteExtractorApi(RemoteExtractorApi.Meta("Sandboxed", "https://sandbox.example", false), sandboxPath),
        )

        val hostRpc = connect { req ->
            when (req.op) {
                "hostExtract" -> IsolatedHost.serveHostExtract(req)
                "hostExtractorUrl" -> IsolatedHost.serveHostExtractorUrl(req.body)
                else -> error("unexpected ${req.op}")
            }
        }
        val hostCall: RemoteCall = { op, body, timeoutMs, onEvent -> hostRpc.call(op, body, timeoutMs, onEvent) }

        // Mirror host extractors into worker
        val snapshot = IsolatedHost.hostExtractorsSnapshot()
        ExtensionWorker.syncHostExtractors(snapshot, hostCall)
        val mirrored = extractorApis.filterIsInstance<ExtensionWorker.HostExtractorApi>()
        assertTrue(mirrored.any { it.name == trusted.name && it.mainUrl == trusted.mainUrl })
        assertFalse(mirrored.any { it.name == remoteProxy.name }, "RemoteExtractorApi must not be mirrored back as a host extractor")

        val hostMirror = mirrored.first { it.name == trusted.name }

        // Valid public IP URL succeeds
        val gotLinks = mutableListOf<ExtractorLink>()
        val gotSubs = mutableListOf<SubtitleFile>()
        hostMirror.getUrl("https://8.8.8.8/video.m3u8", null, { gotSubs += it }) { gotLinks += it }
        assertEquals(listOf("https://8.8.8.8/video.m3u8"), gotLinks.map { it.url })
        assertEquals(listOf("https://8.8.8.8/sub.vtt"), gotSubs.map { it.url })
        assertEquals("https://trusted.example/e/xyz", hostMirror.getExtractorUrl("xyz"))

        // Private network URL fails closed
        val privateErr = assertFailsWith<Exception> {
            hostMirror.getUrl("http://127.0.0.1/secret.m3u8", null, {}) {}
        }
        assertTrue(privateErr.message.orEmpty().contains("not allowed"))

        // Non-web scheme fails closed
        val fileErr = assertFailsWith<Exception> {
            hostMirror.getUrl("file:///etc/passwd", null, {}) {}
        }
        assertTrue(fileErr.message.orEmpty().contains("not a web address"))

        // Unregistered or RemoteExtractorApi target fails closed
        val unregisteredErr = assertFailsWith<Exception> {
            hostRpc.call(
                "hostExtract",
                mapper.createObjectNode()
                    .put("path", sandboxPath)
                    .put("name", "Sandboxed")
                    .put("mainUrl", "https://sandbox.example")
                    .put("url", "https://8.8.8.8/test.m3u8"),
                15_000,
            )
        }
        assertTrue(unregisteredErr.message.orEmpty().contains("not host-registered"))
    }
}
