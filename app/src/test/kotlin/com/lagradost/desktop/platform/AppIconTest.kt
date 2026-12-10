package com.lagradost.desktop.platform

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AppIconTest {
    @Test
    fun prepareAsyncPreDecodesLogoBitmap() {
        AppIcon.prepareAsync()
        val first = AppIcon.logoBitmap()
        assertNotNull(first, "Expected app-icon.png to decode into a Compose ImageBitmap")
        assertTrue(first.width > 0 && first.height > 0, "Expected positive bitmap dimensions")
        val second = AppIcon.logoBitmap()
        assertSame(first, second, "Subsequent logoBitmap() calls should return the cached bitmap")
    }
}
