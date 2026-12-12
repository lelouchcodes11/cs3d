package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkerInterceptorsTest {
    @AfterTest
    fun tearDown() {
        WorkerInterceptors.clearAll()
        WorkerInterceptors.maxCacheEntries = WorkerInterceptors.DEFAULT_MAX_CACHE_ENTRIES
    }

    private fun testLink(url: String): ExtractorLink = runBlocking {
        newExtractorLink("Src", "1080p", url, ExtractorLinkType.M3U8)
    }

    private fun dummyResponse(body: Source, contentLength: Long, closedFlag: AtomicBoolean? = null): Response {
        val req = Request.Builder().url("https://example.test/stream").build()
        val trackedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = body.read(sink, byteCount)
            override fun timeout(): Timeout = body.timeout()
            override fun close() {
                closedFlag?.set(true)
                body.close()
            }
        }
        return Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(trackedSource.buffer().asResponseBody("application/octet-stream".toMediaType(), contentLength))
            .build()
    }

    @Test
    fun cacheKeysByPluginNameAndUrlEvictsLruAndClearsOnPluginUnload() {
        WorkerInterceptors.maxCacheEntries = 3

        val callsA = AtomicInteger(0)
        val apiA = object : MainAPI() {
            override var name = "SameName"
            override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
                callsA.incrementAndGet()
                return Interceptor { it.proceed(it.request()) }
            }
        }.apply { sourcePlugin = "/plugins/a.cs3" }

        val callsB = AtomicInteger(0)
        val apiB = object : MainAPI() {
            override var name = "SameName"
            override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
                callsB.incrementAndGet()
                return Interceptor { it.proceed(it.request()) }
            }
        }.apply { sourcePlugin = "/plugins/b.cs3" }

        val link1 = testLink("https://example.test/1.m3u8")
        val link2 = testLink("https://example.test/2.m3u8")
        val link3 = testLink("https://example.test/3.m3u8")

        val iA1 = WorkerInterceptors.interceptorOf(apiA, link1)
        val iB1 = WorkerInterceptors.interceptorOf(apiB, link1)
        assertNotSame(iA1, iB1, "Different plugins with the same provider name and URL must not share cache entries")
        assertSame(iA1, WorkerInterceptors.interceptorOf(apiA, link1), "Repeated lookup hits cache")
        assertEquals(1, callsA.get())
        assertEquals(1, callsB.get())

        // Fill past maxCacheEntries=3 to verify LRU eviction
        WorkerInterceptors.interceptorOf(apiA, link2)
        WorkerInterceptors.interceptorOf(apiA, link3) // evicts (apiB, link1) since (apiA, link1) was accessed more recently
        assertEquals(3, WorkerInterceptors.cacheSize())

        // Register open responses for both plugins and verify clearForPlugin evicts & closes only plugin A
        val closedA = AtomicBoolean(false)
        val closedB = AtomicBoolean(false)
        val idA = WorkerInterceptors.registerOpenForTest("/plugins/a.cs3", dummyResponse(Buffer().writeUtf8("aaa"), 3, closedA))
        val idB = WorkerInterceptors.registerOpenForTest("/plugins/b.cs3", dummyResponse(Buffer().writeUtf8("bbb"), 3, closedB))

        WorkerInterceptors.clearForPlugin("/plugins/a.cs3")
        assertTrue(closedA.get(), "Open response for unloaded plugin A must be closed")
        assertFalse(closedB.get(), "Open response for plugin B must stay open")
        assertEquals(0, WorkerInterceptors.cacheSize(), "Plugin A cache entries must be evicted")
        assertEquals(1, WorkerInterceptors.openCount())
        assertFailsWith<IllegalStateException> {
            WorkerInterceptors.read(mapper.createObjectNode().put("id", idA).put("max", 64))
        }

        // Plugin B response is still readable
        val readB = WorkerInterceptors.read(mapper.createObjectNode().put("id", idB).put("max", 64))
        assertEquals("bbb", String(Base64.getDecoder().decode(readB.get("data").asText())))
    }

    @Test
    fun remoteInterceptorAndWorkerInterceptorsPreserveRepeatedHeadersAndContentType() {
        val original = Request.Builder()
            .url("https://example.test/api")
            .addHeader("X-Multi", "first")
            .addHeader("X-Multi", "second")
            .addHeader("Cookie", "a=1")
            .addHeader("Cookie", "b=2")
            .post("{\"hello\":\"world\"}".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val serialized = RemoteInterceptor.serializeRequest(original)
        val rebuilt = WorkerInterceptors.buildRequest(serialized)

        assertEquals("POST", rebuilt.method)
        assertEquals("https://example.test/api", rebuilt.url.toString())
        assertEquals(listOf("first", "second"), rebuilt.headers.values("X-Multi"))
        assertEquals(listOf("a=1", "b=2"), rebuilt.headers.values("Cookie"))
        assertEquals("application/json; charset=utf-8", rebuilt.body?.contentType()?.toString())

        val bodyBuf = Buffer()
        rebuilt.body!!.writeTo(bodyBuf)
        assertEquals("{\"hello\":\"world\"}", bodyBuf.readUtf8())
    }

    @Test
    fun unknownLengthLiveStreamReturnsAfterFirstReadWithoutStallingForOneMib() {
        val secondReadBlocked = CountDownLatch(1)
        val releaseSecondRead = CountDownLatch(1)
        val readCalls = AtomicInteger(0)

        val liveSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                return when (readCalls.incrementAndGet()) {
                    1 -> {
                        sink.writeUtf8("live-chunk-1")
                        "live-chunk-1".length.toLong()
                    }
                    else -> {
                        secondReadBlocked.countDown()
                        releaseSecondRead.await(5, TimeUnit.SECONDS)
                        -1L
                    }
                }
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {
                releaseSecondRead.countDown()
            }
        }

        val id = WorkerInterceptors.registerOpenForTest("/plugins/live.cs3", dummyResponse(liveSource, contentLength = -1L))
        val reply = WorkerInterceptors.read(mapper.createObjectNode().put("id", id).put("max", 1_048_576))

        assertEquals(1, readCalls.get(), "Unknown-length read must not issue a second blocking read to fill 1 MiB")
        assertEquals("live-chunk-1", String(Base64.getDecoder().decode(reply.get("data").asText())))
        assertFalse(reply.get("last").asBoolean())
        releaseSecondRead.countDown()
    }

    @Test
    fun fixedLengthVodResponseCoalescesMultipleSmallReads() {
        val chunks = ArrayDeque(listOf("part1-", "part2-", "part3"))
        val totalLen = chunks.sumOf { it.length }.toLong()
        val vodSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val next = chunks.removeFirstOrNull() ?: return -1L
                sink.writeUtf8(next)
                return next.length.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {}
        }

        val id = WorkerInterceptors.registerOpenForTest("/plugins/vod.cs3", dummyResponse(vodSource, contentLength = totalLen))
        val reply = WorkerInterceptors.read(mapper.createObjectNode().put("id", id).put("max", 1_048_576))

        assertEquals("part1-part2-part3", String(Base64.getDecoder().decode(reply.get("data").asText())))
        assertTrue(reply.get("last").asBoolean())
    }

    private fun testMeta(name: String = "TestApi"): RemoteMainAPI.Meta = RemoteMainAPI.Meta(
        path = "/plugins/test.cs3",
        name = name,
        mainUrl = "https://example.com",
        lang = "en",
        types = setOf(TvType.Movie),
        hasMainPage = false,
        hasQuickSearch = false,
        usesWebView = false,
        instantLinkLoading = false,
        chromecast = false,
        download = false,
        vpn = VPNStatus.None,
        providerType = ProviderType.DirectProvider,
        syncNames = emptySet(),
        mainPage = emptyList(),
        hasInterceptor = true,
    )

    @Test
    fun interceptorOfSeparatesCacheEntriesByHeadersRefererExtractorDataAndType() {
        val calls = AtomicInteger(0)
        val api = object : MainAPI() {
            override var name = "MultiLinkApi"
            override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
                calls.incrementAndGet()
                return object : Interceptor {
                    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request())
                }
            }
        }.apply { sourcePlugin = "/plugins/multi.cs3" }

        val url = "https://cdn.example.com/shared/stream.m3u8"
        val base = runBlocking {
            newExtractorLink("Src", "1080p", url, ExtractorLinkType.M3U8) {
                referer = "https://ref-a.example.com/"
                headers = linkedMapOf("Authorization" to "Bearer A", "X-Tag" to "1")
                extractorData = "tok-a"
            }
        }
        val sameHeadersReordered = runBlocking {
            newExtractorLink("Src", "1080p", url, ExtractorLinkType.M3U8) {
                referer = "https://ref-a.example.com/"
                headers = linkedMapOf("X-Tag" to "1", "Authorization" to "Bearer A")
                extractorData = "tok-a"
            }
        }
        val diffHeaders = runBlocking {
            newExtractorLink("Src", "1080p", url, ExtractorLinkType.M3U8) {
                referer = "https://ref-a.example.com/"
                headers = linkedMapOf("Authorization" to "Bearer B", "X-Tag" to "1")
                extractorData = "tok-a"
            }
        }
        val diffReferer = runBlocking {
            newExtractorLink("Src", "1080p", url, ExtractorLinkType.M3U8) {
                referer = "https://ref-b.example.com/"
                headers = linkedMapOf("Authorization" to "Bearer A", "X-Tag" to "1")
                extractorData = "tok-a"
            }
        }
        val diffExtractorData = runBlocking {
            newExtractorLink("Src", "1080p", url, ExtractorLinkType.M3U8) {
                referer = "https://ref-a.example.com/"
                headers = linkedMapOf("Authorization" to "Bearer A", "X-Tag" to "1")
                extractorData = "tok-b"
            }
        }
        val diffType = runBlocking {
            newExtractorLink("Src", "1080p", url, ExtractorLinkType.DASH) {
                referer = "https://ref-a.example.com/"
                headers = linkedMapOf("Authorization" to "Bearer A", "X-Tag" to "1")
                extractorData = "tok-a"
            }
        }

        val iBase = WorkerInterceptors.interceptorOf(api, base)
        assertSame(iBase, WorkerInterceptors.interceptorOf(api, sameHeadersReordered), "Canonicalized headers in different order must hit cache")
        val iDiffHeaders = WorkerInterceptors.interceptorOf(api, diffHeaders)
        val iDiffReferer = WorkerInterceptors.interceptorOf(api, diffReferer)
        val iDiffExtractorData = WorkerInterceptors.interceptorOf(api, diffExtractorData)
        val iDiffType = WorkerInterceptors.interceptorOf(api, diffType)

        assertNotSame(iBase, iDiffHeaders)
        assertNotSame(iBase, iDiffReferer)
        assertNotSame(iBase, iDiffExtractorData)
        assertNotSame(iBase, iDiffType)
        assertEquals(5, calls.get())
        assertEquals(5, WorkerInterceptors.cacheSize())
    }

    @Test
    fun openReturnsFinalUrlAndOrderedPriorResponsesAndRemoteInterceptorReconstructsChain() {
        val link = testLink("https://origin.example.com/start.m3u8")
        val api = object : MainAPI() {
            override var name = "RedirectApi"
            override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor {
                val hop1 = Response.Builder()
                    .request(Request.Builder().url("https://origin.example.com/start.m3u8").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .addHeader("Set-Cookie", "hop1=alpha; Path=/")
                    .addHeader("Location", "https://mid.example.com/step")
                    .build()
                val hop2 = Response.Builder()
                    .request(Request.Builder().url("https://mid.example.com/step").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(307)
                    .message("Temporary Redirect")
                    .addHeader("Set-Cookie", "hop2=beta; Path=/media")
                    .addHeader("Set-Cookie", "hop2b=gamma; Path=/media")
                    .addHeader("Location", "https://cdn.example.com/media/master.m3u8")
                    .priorResponse(hop1)
                    .build()
                Response.Builder()
                    .request(Request.Builder().url("https://cdn.example.com/media/master.m3u8").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .addHeader("Set-Cookie", "final=delta; Path=/media")
                    .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .priorResponse(hop2)
                    .body("#EXTM3U\nseg0.ts\n".toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                    .build()
            }
        }.apply { sourcePlugin = "/plugins/redirect.cs3" }

        val openReq = mapper.createObjectNode().also { n ->
            n.set<com.fasterxml.jackson.databind.JsonNode>("link", IsolationSerde.write(link, ExtractorLink::class.java))
            n.set<com.fasterxml.jackson.databind.JsonNode>(
                "request",
                RemoteInterceptor.serializeRequest(Request.Builder().url(link.url).build()),
            )
        }
        val openReply = WorkerInterceptors.open(api, openReq)
        try {
            assertEquals("https://cdn.example.com/media/master.m3u8", openReply.get("finalUrl").asText())
            val priors = openReply.get("priorResponses")
            assertNotNull(priors)
            assertEquals(2, priors.size())
            assertEquals("https://origin.example.com/start.m3u8", priors.get(0).get("url").asText())
            assertEquals(302, priors.get(0).get("code").asInt())
            assertEquals("Found", priors.get(0).get("message").asText())
            assertEquals(listOf("hop1=alpha; Path=/"), priors.get(0).get("setCookies").map { it.asText() })
            assertEquals("https://mid.example.com/step", priors.get(1).get("url").asText())
            assertEquals(307, priors.get(1).get("code").asInt())
            assertEquals("Temporary Redirect", priors.get(1).get("message").asText())
            assertEquals(
                listOf("hop2=beta; Path=/media", "hop2b=gamma; Path=/media"),
                priors.get(1).get("setCookies").map { it.asText() },
            )
        } finally {
            WorkerInterceptors.close(openReply.get("id").asLong())
        }

        // Now exercise RemoteInterceptor.intercept end-to-end against WorkerInterceptors
        val remoteApi = RemoteMainAPI(
            testMeta("RedirectApi"),
            rpcCall = { op, body, _, _ ->
                val node = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(body)
                when (op) {
                    "interceptOpen" -> WorkerInterceptors.open(api, node)
                    "interceptRead" -> WorkerInterceptors.read(node)
                    "interceptClose" -> {
                        WorkerInterceptors.close(node.get("id").asLong())
                        mapper.nullNode()
                    }
                    else -> error("unexpected op $op")
                }
            },
        )
        val client = OkHttpClient.Builder().addInterceptor(RemoteInterceptor(remoteApi, link)).build()
        client.newCall(Request.Builder().url(link.url).build()).execute().use { resp ->
            assertEquals("https://cdn.example.com/media/master.m3u8", resp.request.url.toString())
            assertEquals(listOf("final=delta; Path=/media"), resp.headers("Set-Cookie"))
            assertEquals("#EXTM3U\nseg0.ts\n", resp.body.string())

            val p1 = assertNotNull(resp.priorResponse, "Immediate priorResponse must be reconstructed")
            assertEquals("https://mid.example.com/step", p1.request.url.toString())
            assertEquals(307, p1.code)
            assertEquals("Temporary Redirect", p1.message)
            assertEquals(listOf("hop2=beta; Path=/media", "hop2b=gamma; Path=/media"), p1.headers("Set-Cookie"))

            val p0 = assertNotNull(p1.priorResponse, "Oldest priorResponse must be reconstructed")
            assertEquals("https://origin.example.com/start.m3u8", p0.request.url.toString())
            assertEquals(302, p0.code)
            assertEquals("Found", p0.message)
            assertEquals(listOf("hop1=alpha; Path=/"), p0.headers("Set-Cookie"))
            assertNull(p0.priorResponse)
        }
        assertEquals(0, WorkerInterceptors.openCount(), "Closing RemoteInterceptor response must close worker handle")
    }

    @Test
    fun openCapsPriorResponsesAtTwentyHops() {
        val link = testLink("https://origin.example.com/hop0")
        val api = object : MainAPI() {
            override var name = "DeepRedirectApi"
            override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor {
                var prior: Response? = null
                for (i in 0 until 25) {
                    prior = Response.Builder()
                        .request(Request.Builder().url("https://origin.example.com/hop$i").build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .addHeader("Set-Cookie", "h$i=1; Path=/")
                        .priorResponse(prior)
                        .build()
                }
                Response.Builder()
                    .request(Request.Builder().url("https://cdn.example.com/final").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .priorResponse(prior)
                    .body("ok".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
        }.apply { sourcePlugin = "/plugins/deep.cs3" }

        val openReq = mapper.createObjectNode().also { n ->
            n.set<com.fasterxml.jackson.databind.JsonNode>("link", IsolationSerde.write(link, ExtractorLink::class.java))
            n.set<com.fasterxml.jackson.databind.JsonNode>(
                "request",
                RemoteInterceptor.serializeRequest(Request.Builder().url(link.url).build()),
            )
        }
        val reply = WorkerInterceptors.open(api, openReq)
        try {
            val priors = reply.get("priorResponses")
            assertEquals(WorkerInterceptors.MAX_PRIOR_RESPONSES, priors.size())
            assertEquals("https://origin.example.com/hop5", priors.get(0).get("url").asText())
            assertEquals("https://origin.example.com/hop24", priors.get(19).get("url").asText())
        } finally {
            WorkerInterceptors.close(reply.get("id").asLong())
        }
    }

    @Test
    fun remoteInterceptorRejectsPrivateOrLoopbackTargetsForPublicLinkAndAllowsSameLoopbackOrigin() {
        val closedIds = CopyOnWriteArrayList<Long>()
        fun makeRemoteApi(replyFactory: () -> com.fasterxml.jackson.databind.JsonNode): RemoteMainAPI =
            RemoteMainAPI(
                testMeta("SecurityApi"),
                rpcCall = { op, body, _, _ ->
                    when (op) {
                        "interceptOpen" -> replyFactory()
                        "interceptRead" -> mapper.createObjectNode().put("eof", true)
                        "interceptClose" -> {
                            closedIds.add(mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(body).get("id").asLong())
                            mapper.nullNode()
                        }
                        else -> error("unexpected op $op")
                    }
                },
            )

        fun fakeReply(id: Long, finalUrl: String, hopUrls: List<String> = emptyList()): com.fasterxml.jackson.databind.JsonNode =
            mapper.createObjectNode()
                .put("id", id)
                .put("code", 200)
                .put("message", "OK")
                .put("contentLength", 0L)
                .put("finalUrl", finalUrl)
                .also { n ->
                    n.set<com.fasterxml.jackson.databind.JsonNode>("headers", mapper.createArrayNode())
                    n.set<com.fasterxml.jackson.databind.JsonNode>(
                        "priorResponses",
                        mapper.createArrayNode().also { arr ->
                            for (u in hopUrls) {
                                arr.add(
                                    mapper.createObjectNode()
                                        .put("url", u)
                                        .put("code", 302)
                                        .put("message", "Found")
                                        .set("setCookies", mapper.createArrayNode()),
                                )
                            }
                        },
                    )
                }

        val publicLink = testLink("https://public.example.com/stream.m3u8")

        // 1. Public link -> worker claims finalUrl on 127.0.0.1
        val loopbackFinalClient = OkHttpClient.Builder()
            .addInterceptor(RemoteInterceptor(makeRemoteApi { fakeReply(101L, "http://127.0.0.1:8080/secret") }, publicLink))
            .build()
        assertFailsWith<PrivateNetworkBlockedException> {
            loopbackFinalClient.newCall(Request.Builder().url(publicLink.url).build()).execute()
        }
        assertTrue(101L in closedIds, "Blocked response handle must be closed on worker")

        // 2. Public link -> worker claims finalUrl on private RFC1918 IP
        val privateFinalClient = OkHttpClient.Builder()
            .addInterceptor(RemoteInterceptor(makeRemoteApi { fakeReply(102L, "http://192.168.1.50/internal") }, publicLink))
            .build()
        assertFailsWith<PrivateNetworkBlockedException> {
            privateFinalClient.newCall(Request.Builder().url(publicLink.url).build()).execute()
        }
        assertTrue(102L in closedIds)

        // 3. Public link -> valid finalUrl, but priorResponse hop targets 127.0.0.1 / 10.0.0.5
        val privateHopClient = OkHttpClient.Builder()
            .addInterceptor(
                RemoteInterceptor(
                    makeRemoteApi { fakeReply(103L, "https://cdn.example.com/ok.m3u8", listOf("http://127.0.0.1/hop")) },
                    publicLink,
                ),
            )
            .build()
        assertFailsWith<PrivateNetworkBlockedException> {
            privateHopClient.newCall(Request.Builder().url(publicLink.url).build()).execute()
        }
        assertTrue(103L in closedIds)

        val rfc1918HopClient = OkHttpClient.Builder()
            .addInterceptor(
                RemoteInterceptor(
                    makeRemoteApi { fakeReply(104L, "https://cdn.example.com/ok.m3u8", listOf("http://10.0.0.5/hop")) },
                    publicLink,
                ),
            )
            .build()
        assertFailsWith<PrivateNetworkBlockedException> {
            rfc1918HopClient.newCall(Request.Builder().url(publicLink.url).build()).execute()
        }
        assertTrue(104L in closedIds)

        // 4. Sandbox loopback link -> same loopback origin allowed, different port or private IP rejected
        val loopbackLink = testLink("http://127.0.0.1:45678/start.m3u8")
        val sameOriginClient = OkHttpClient.Builder()
            .addInterceptor(
                RemoteInterceptor(
                    makeRemoteApi {
                        fakeReply(
                            201L,
                            "http://127.0.0.1:45678/final/playlist.m3u8",
                            listOf("http://127.0.0.1:45678/hop"),
                        )
                    },
                    loopbackLink,
                ),
            )
            .build()
        sameOriginClient.newCall(Request.Builder().url(loopbackLink.url).build()).execute().use { resp ->
            assertEquals("http://127.0.0.1:45678/final/playlist.m3u8", resp.request.url.toString())
            assertEquals("http://127.0.0.1:45678/hop", resp.priorResponse?.request?.url?.toString())
        }

        val diffPortClient = OkHttpClient.Builder()
            .addInterceptor(RemoteInterceptor(makeRemoteApi { fakeReply(202L, "http://127.0.0.1:9999/other") }, loopbackLink))
            .build()
        assertFailsWith<PrivateNetworkBlockedException> {
            diffPortClient.newCall(Request.Builder().url(loopbackLink.url).build()).execute()
        }
        assertTrue(202L in closedIds)

        val loopbackToPrivateClient = OkHttpClient.Builder()
            .addInterceptor(RemoteInterceptor(makeRemoteApi { fakeReply(203L, "http://10.0.0.1/secret") }, loopbackLink))
            .build()
        assertFailsWith<PrivateNetworkBlockedException> {
            loopbackToPrivateClient.newCall(Request.Builder().url(loopbackLink.url).build()).execute()
        }
        assertTrue(203L in closedIds)
    }
}
