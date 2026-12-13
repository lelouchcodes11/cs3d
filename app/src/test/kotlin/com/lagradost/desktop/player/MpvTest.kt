package com.lagradost.desktop.player

import com.lagradost.desktop.DesktopPlatform
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertEquals

class MpvTest {
    private fun requireMpv(): Mpv {
        val reason = Mpv.unavailableReason
        if (reason != null && !DesktopPlatform.isWindows && System.getenv("CI") == null) {
            assumeTrue("libmpv not available locally on non-Windows host: $reason", false)
        }
        return Mpv.INSTANCE
    }

    @Test
    fun testMpvLifecycle() {
        val mpv = requireMpv()
        val handle = mpv.mpv_create()
        assertNotNull(handle, "mpv_create should return non-null handle")

        try {
            // Set vo=null for headless testing
            mpv.mpv_set_option_string(handle, "vo", "null")
            mpv.mpv_set_option_string(handle, "ao", "null")
            val initResult = mpv.mpv_initialize(handle)
            assertEquals(0, initResult, "mpv_initialize should return 0 (success)")

            val ptr = mpv.mpv_get_property_string(handle, "mpv-version")
            assertNotNull(ptr, "mpv-version property should be readable")
            val version = ptr.getString(0, "UTF-8")
            println("Loaded mpv version: $version")
            mpv.mpv_free(ptr)
        } finally {
            mpv.mpv_terminate_destroy(handle)
        }
    }

    @Test
    fun testMpvWakeupAndStop() {
        val mpv = requireMpv()
        val handle = mpv.mpv_create()
        assertNotNull(handle, "mpv_create should return non-null handle")

        try {
            mpv.mpv_set_option_string(handle, "vo", "null")
            mpv.mpv_set_option_string(handle, "ao", "null")
            val initResult = mpv.mpv_initialize(handle)
            assertEquals(0, initResult, "mpv_initialize should succeed")

            // Test setting wid property to 0 and waking up event loop
            mpv.mpv_set_property_string(handle, "wid", "0")
            mpv.mpv_wakeup(handle)

            // Test non-blocking async stop command
            val asyncStopResult = mpv.mpv_command_async(handle, 0L, arrayOf("stop", null))
            assertEquals(0, asyncStopResult, "mpv_command_async stop should return 0")
        } finally {
            mpv.mpv_terminate_destroy(handle)
        }
    }

    @Test
    fun testHttpReconnectOptionsAcceptedByLibmpv() {
        val mpv = requireMpv()
        val handle = mpv.mpv_create()
        assertNotNull(handle, "mpv_create should return non-null handle")

        try {
            mpv.mpv_set_option_string(handle, "vo", "null")
            mpv.mpv_set_option_string(handle, "ao", "null")
            assertEquals(0, mpv.mpv_initialize(handle), "mpv_initialize should succeed")

            assertEquals(0, mpv.mpv_set_property_string(handle, "stream-lavf-o", MpvPlayer.HTTP_RECONNECT_OPTS), "stream-lavf-o should accept HTTP_RECONNECT_OPTS")
            assertEquals(0, mpv.mpv_set_property_string(handle, "demuxer-lavf-o", MpvPlayer.HTTP_RECONNECT_OPTS), "demuxer-lavf-o should accept HTTP_RECONNECT_OPTS")

            val readBack = mpv.mpv_get_property_string(handle, "stream-lavf-o")
            assertNotNull(readBack)
            val value = readBack.getString(0, "UTF-8")
            mpv.mpv_free(readBack)
            kotlin.test.assertTrue(value.contains("reconnect_on_network_error=1"), "read-back: $value")
            kotlin.test.assertTrue(value.contains("reconnect_on_http_error="), "read-back: $value")
        } finally {
            mpv.mpv_terminate_destroy(handle)
        }
    }

    @Test
    fun testSoftwarePlaybackPolicyOptionsAcceptedBeforeMpvInitialize() {
        val mpv = requireMpv()
        val handle = mpv.mpv_create()
        assertNotNull(handle, "mpv_create should return non-null handle")

        try {
            mpv.mpv_set_option_string(handle, "vo", "null")
            mpv.mpv_set_option_string(handle, "ao", "null")
            val budget = SoftwarePlaybackPolicy.compute(
                light = true,
                graphicsPolicy = com.lagradost.desktop.platform.Graphics.CapabilityPolicy(
                    gpuVideoAllowed = false,
                    hwdecAllowed = false,
                ),
                governorLevel = 1,
                hwdec = "no",
                logicalCpus = 2,
                displayHeight = 1080,
            )
            for ((k, v) in MpvPlayer.resolveSoftwareVoOptions(budget)) {
                val res = mpv.mpv_set_option_string(handle, k, v)
                assertEquals(0, res, "libmpv should accept option $k=$v before mpv_initialize")
            }
            assertEquals(0, mpv.mpv_initialize(handle), "mpv_initialize should succeed with software policy options")
        } finally {
            mpv.mpv_terminate_destroy(handle)
        }
    }
}
