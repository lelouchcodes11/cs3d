package com.lagradost.desktop.platform

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscordRpcTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun encodeAndDecodeFrameRoundTripsUtf8Payload() {
        val payload = """{"cmd":"SET_ACTIVITY","details":"進撃の巨人"}"""
        val bytes = DiscordRpc.encodeFrame(1, payload)
        val decoded = DiscordRpc.decodeFrame(bytes)
        assertNotNull(decoded)
        assertEquals(1, decoded.first)
        assertEquals(payload, decoded.second)
    }

    @Test
    fun decodeFrameRejectsTruncatedHeaderOrBody() {
        assertNull(DiscordRpc.decodeFrame(ByteArray(4)))
        val valid = DiscordRpc.encodeFrame(1, """{"ok":true}""")
        assertNull(DiscordRpc.decodeFrame(valid.copyOf(valid.size - 1)))
    }

    @Test
    fun buildActivityJsonIncludesWatchingTypeAndTimestampsWhenPlaying() {
        val now = 1_700_000_000_000L
        val raw = DiscordRpc.buildActivityJson(
            presence = DiscordRpc.Presence(
                title = "Dune: Part Two",
                episodeLabel = "S1 · E3 · Arrival",
                playing = true,
                positionMs = 120_000L,
                durationMs = 3_600_000L,
                live = false,
                posterUrl = "https://image.tmdb.org/t/p/w500/poster.jpg",
                isNsfw = false,
            ),
            hideTitle = false,
            pid = 4242L,
            nonce = "n-1",
            nowMs = now,
        )
        val root = json.parseToJsonElement(raw).jsonObject
        assertEquals("SET_ACTIVITY", root["cmd"]!!.jsonPrimitive.content)
        val args = root["args"]!!.jsonObject
        assertEquals(4242, args["pid"]!!.jsonPrimitive.int)
        val activity = args["activity"]!!.jsonObject
        assertEquals(3, activity["type"]!!.jsonPrimitive.int)
        assertEquals("Dune: Part Two", activity["details"]!!.jsonPrimitive.content)
        assertEquals("S1 · E3 · Arrival", activity["state"]!!.jsonPrimitive.content)
        val timestamps = activity["timestamps"]!!.jsonObject
        assertEquals((now - 120_000L) / 1000L, timestamps["start"]!!.jsonPrimitive.content.toLong())
        assertEquals((now + 3_480_000L) / 1000L, timestamps["end"]!!.jsonPrimitive.content.toLong())
        val assets = activity["assets"]!!.jsonObject
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", assets["large_image"]!!.jsonPrimitive.content)
    }

    @Test
    fun buildActivityJsonRespectsHideTitlePrivacyMode() {
        val raw = DiscordRpc.buildActivityJson(
            presence = DiscordRpc.Presence(
                title = "Secret Show",
                episodeLabel = "S2 · E5",
                playing = true,
                positionMs = 10_000L,
                durationMs = 600_000L,
                live = false,
                posterUrl = "https://example.com/secret.jpg",
                isNsfw = false,
            ),
            hideTitle = true,
            pid = 100L,
            nonce = "n-2",
            nowMs = 1_700_000_000_000L,
        )
        val activity = json.parseToJsonElement(raw).jsonObject["args"]!!.jsonObject["activity"]!!.jsonObject
        assertEquals("Watching a video", activity["details"]!!.jsonPrimitive.content)
        assertEquals("Playing", activity["state"]!!.jsonPrimitive.content)
        assertEquals(DiscordRpc.DEFAULT_ICON_URL, activity["assets"]!!.jsonObject["large_image"]!!.jsonPrimitive.content)
        assertEquals("CloudStream", activity["assets"]!!.jsonObject["large_text"]!!.jsonPrimitive.content)
    }

    @Test
    fun buildActivityJsonClearsForNsfwAndPausedOmitsTimestamps() {
        val nsfwPresence = DiscordRpc.Presence(
            title = "Adult Title",
            episodeLabel = null,
            playing = true,
            positionMs = 0L,
            durationMs = 100_000L,
            live = false,
            posterUrl = "https://example.com/a.jpg",
            isNsfw = true,
        )
        assertTrue(DiscordRpc.shouldSuppress(nsfwPresence))
        val nsfwRaw = DiscordRpc.buildActivityJson(nsfwPresence, hideTitle = false, pid = 1L, nonce = "n-3")
        assertTrue(nsfwRaw.contains("\"activity\":null"))

        val pausedPresence = DiscordRpc.Presence(
            title = "Movie \"Quotes\" \\ Test",
            episodeLabel = null,
            playing = false,
            positionMs = 60_000L,
            durationMs = 3_600_000L,
            live = false,
            posterUrl = "http://insecure.example/poster.jpg",
            isNsfw = false,
        )
        assertFalse(DiscordRpc.shouldSuppress(pausedPresence))
        val pausedRaw = DiscordRpc.buildActivityJson(pausedPresence, hideTitle = false, pid = 1L, nonce = "n-4")
        val activity = json.parseToJsonElement(pausedRaw).jsonObject["args"]!!.jsonObject["activity"]!!.jsonObject
        assertEquals("Movie \"Quotes\" \\ Test", activity["details"]!!.jsonPrimitive.content)
        assertEquals("Paused", activity["state"]!!.jsonPrimitive.content)
        assertNull(activity["timestamps"])
        // Non-HTTPS poster URL is rejected and falls back to the built-in app icon URL.
        assertEquals(DiscordRpc.DEFAULT_ICON_URL, activity["assets"]!!.jsonObject["large_image"]!!.jsonPrimitive.content)
    }

    @Test
    fun parseReadyAccountAndErrorResponses() {
        val ready = """{"cmd":"DISPATCH","evt":"READY","data":{"user":{"username":"lelouch_l1","global_name":"Lelouch"}}}"""
        assertEquals("Lelouch (@lelouch_l1)", DiscordRpc.parseReadyAccount(ready))

        val readySameName = """{"cmd":"DISPATCH","evt":"READY","data":{"user":{"username":"tester","global_name":"Tester"}}}"""
        assertEquals("@tester", DiscordRpc.parseReadyAccount(readySameName))

        val closeErr = """{"code":4000,"message":"Invalid Client ID"}"""
        assertEquals("Invalid Client ID", DiscordRpc.parseErrorMessage(2, closeErr))

        val frameErr = """{"cmd":"SET_ACTIVITY","evt":"ERROR","data":{"code":4000,"message":"Bad activity"}}"""
        assertEquals("Bad activity", DiscordRpc.parseErrorMessage(1, frameErr))

        assertNull(DiscordRpc.parseErrorMessage(1, ready))
    }
}
