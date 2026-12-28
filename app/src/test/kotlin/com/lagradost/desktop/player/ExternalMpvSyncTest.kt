package com.lagradost.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalMpvSyncTest {

    @Test
    fun newIpcPathGeneratesUniquePlatformPaths() {
        val winA = ExternalMpvSync.newIpcPath(isWindows = true)
        val winB = ExternalMpvSync.newIpcPath(isWindows = true)
        assertTrue(winA.startsWith("""\\.\pipe\cs3d-mpv-"""))
        assertNotEquals(winA, winB)

        val unix = ExternalMpvSync.newIpcPath(isWindows = false)
        assertTrue(unix.endsWith(".sock"))
        assertTrue(unix.contains("cs3d-mpv-"))
    }

    @Test
    fun buildAndParseJsonIpcReplies() {
        val cmd = ExternalMpvSync.buildGetPropertyCommand("time-pos", 7)
        assertEquals("{\"command\":[\"get_property\",\"time-pos\"],\"request_id\":7}\n", cmd)

        assertEquals(
            142.5,
            ExternalMpvSync.parseDoubleReply("""{"data":142.5,"request_id":7,"error":"success"}""", 7)!!,
            0.001,
        )
        assertEquals(
            3600.0,
            ExternalMpvSync.parseDoubleReply("""{"data":3600,"request_id":8,"error":"success"}""", 8)!!,
            0.001,
        )
        // Wrong request ID, error status, event line, or negative/NaN values are safely ignored
        assertNull(ExternalMpvSync.parseDoubleReply("""{"data":10.0,"request_id":9,"error":"success"}""", 7))
        assertNull(ExternalMpvSync.parseDoubleReply("""{"request_id":7,"error":"property unavailable"}""", 7))
        assertNull(ExternalMpvSync.parseDoubleReply("""{"event":"playback-restart"}""", 7))
        assertNull(ExternalMpvSync.parseDoubleReply("""{"data":-5.0,"request_id":7,"error":"success"}""", 7))
        assertNull(ExternalMpvSync.parseDoubleReply("not json", 7))
    }
}
