package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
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
}
