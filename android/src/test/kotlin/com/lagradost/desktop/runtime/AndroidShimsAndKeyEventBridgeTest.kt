package com.lagradost.desktop.runtime

import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.view.View
import android.webkit.WebView
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.`getKey-ZmokQxo`
import androidx.compose.ui.input.key.`getType-ZmokQxo`
import androidx.compose.ui.input.key.`getUtf16CodePoint-ZmokQxo`
import androidx.compose.ui.input.key.`isAltPressed-ZmokQxo`
import androidx.compose.ui.input.key.`isCtrlPressed-ZmokQxo`
import androidx.compose.ui.input.key.`isMetaPressed-ZmokQxo`
import androidx.compose.ui.input.key.`isShiftPressed-ZmokQxo`
import java.awt.Component
import java.awt.event.InputEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AndroidShimsAndKeyEventBridgeTest {
    private val awtSource = object : Component() {}

    private fun desktopKeyEvent(
        id: Int,
        keyCode: Int,
        keyChar: Char = java.awt.event.KeyEvent.CHAR_UNDEFINED,
        modifiers: Int = 0,
    ): KeyEvent {
        val awtEvent = java.awt.event.KeyEvent(awtSource, id, 0L, modifiers, keyCode, keyChar)
        val toCompose = Class.forName("androidx.compose.ui.input.key.KeyEvent_desktopKt")
            .getMethod("toComposeEvent", java.awt.event.KeyEvent::class.java)
        val native = toCompose.invoke(null, awtEvent)
        return KeyEvent(native)
    }

    @Test
    fun androidViewAndroidKtClassResolves() {
        val cls = Class.forName("androidx.compose.ui.viewinterop.AndroidView_androidKt")
        val methods = cls.methods.filter { it.name == "AndroidView" }
        assertTrue(methods.isNotEmpty(), "Expected AndroidView method on AndroidView_androidKt")
    }

    @Test
    fun androidImageBitmapConvertsToComposeAndBack() {
        val bmp = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        bmp.setPixel(1, 2, 0xFF112233.toInt())

        val imageBitmap = bmp.asImageBitmap()
        assertEquals(4, imageBitmap.width)
        assertEquals(3, imageBitmap.height)

        val roundTrip = imageBitmap.asAndroidBitmap()
        assertEquals(4, roundTrip.getWidth())
        assertEquals(3, roundTrip.getHeight())
        assertEquals(0xFF112233.toInt(), roundTrip.getPixel(1, 2))
    }

    @Test
    fun stateListAnimatorAndObjectAnimatorCovariantSetDuration() {
        val animator = ObjectAnimator.ofFloat(Any(), "alpha", 0f, 1f)
        val returned: ObjectAnimator = animator.setDuration(250L)
        assertSame(animator, returned)
        assertEquals(250L, animator.getDuration())

        val jvmMethod = ObjectAnimator::class.java.getMethod("setDuration", Long::class.javaPrimitiveType)
        assertEquals(ObjectAnimator::class.java, jvmMethod.returnType)

        val sla = StateListAnimator()
        sla.addState(intArrayOf(0x010100a7), animator)
        sla.jumpToCurrentState()
        val cloned = sla.clone()
        assertNotSame(sla, cloned)
    }

    @Test
    fun viewStateListAnimatorAndWindowVisibilityChanged() {
        val seenVisibilities = mutableListOf<Int>()
        val view = object : View(ContextImpl.create()) {
            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(visibility)
                seenVisibilities.add(visibility)
            }
        }

        assertNull(view.getStateListAnimator())
        val sla = StateListAnimator()
        view.setStateListAnimator(sla)
        assertSame(sla, view.getStateListAnimator())
        view.setStateListAnimator(null)
        assertNull(view.getStateListAnimator())

        view.dispatchAttachedToWindow()
        view.dispatchDetachedFromWindow()
        assertEquals(listOf(View.VISIBLE, View.GONE), seenVisibilities)
    }

    @Test
    fun webViewGetWebViewClassLoaderReturnsHostClassLoader() {
        val loader = WebView.getWebViewClassLoader()
        assertSame(WebView::class.java.classLoader, loader)
    }

    @Test
    fun mediaCodecInfoVideoCapabilities() {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val hevc = codecList.getCodecInfos().first { "video/hevc" in it.getSupportedTypes() }
        val videoCaps = hevc.getCapabilitiesForType("video/hevc").getVideoCapabilities()
        assertNotNull(videoCaps)
        assertTrue(videoCaps.isSizeSupported(1920, 1080))
        assertTrue(videoCaps.isSizeSupported(3840, 2160))
        assertFalse(videoCaps.isSizeSupported(0, 1080))
        assertFalse(videoCaps.isSizeSupported(1920, -1))
        assertTrue(videoCaps.areSizeAndRateSupported(1920, 1080, 60.0))

        val aac = codecList.getCodecInfos().first { "audio/mp4a-latm" in it.getSupportedTypes() }
        assertNull(aac.getCapabilitiesForType("audio/mp4a-latm").getVideoCapabilities())

        val direct = MediaCodecInfo.CodecCapabilities()
        assertNotNull(direct.getVideoCapabilities())
    }

    @Test
    fun audioManagerIsMusicActiveBackedByDesktopAudio() {
        val previous = DesktopAudio.isMusicActive
        try {
            val audioManager = AudioManager()
            DesktopAudio.isMusicActive = false
            assertFalse(audioManager.isMusicActive())
            DesktopAudio.isMusicActive = true
            assertTrue(audioManager.isMusicActive())
        } finally {
            DesktopAudio.isMusicActive = previous
        }
    }

    @Test
    fun composeKeyEventBridgeAndKeyEventAndroidKtDelegateToDesktop() {
        val enterDown = desktopKeyEvent(
            id = java.awt.event.KeyEvent.KEY_PRESSED,
            keyCode = java.awt.event.KeyEvent.VK_ENTER,
            keyChar = '\n',
        )
        val bridgedEnter = ComposeKeyEventBridge.unboxToAndroid(enterDown)
        assertEquals(Key.Enter.keyCode, `getKey-ZmokQxo`(bridgedEnter))
        assertEquals(2 /* KeyEventType.KeyDown */, `getType-ZmokQxo`(bridgedEnter))
        assertFalse(`isAltPressed-ZmokQxo`(bridgedEnter))
        assertFalse(`isCtrlPressed-ZmokQxo`(bridgedEnter))
        assertFalse(`isMetaPressed-ZmokQxo`(bridgedEnter))
        assertFalse(`isShiftPressed-ZmokQxo`(bridgedEnter))

        val arrowUpModified = desktopKeyEvent(
            id = java.awt.event.KeyEvent.KEY_RELEASED,
            keyCode = java.awt.event.KeyEvent.VK_DOWN,
            modifiers = InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK,
        )
        val bridgedArrow = ComposeKeyEventBridge.unboxToAndroid(arrowUpModified)
        assertEquals(Key.DirectionDown.keyCode, `getKey-ZmokQxo`(bridgedArrow))
        assertEquals(1 /* KeyEventType.KeyUp */, `getType-ZmokQxo`(bridgedArrow))
        assertTrue(`isCtrlPressed-ZmokQxo`(bridgedArrow))
        assertTrue(`isShiftPressed-ZmokQxo`(bridgedArrow))
        assertFalse(`isAltPressed-ZmokQxo`(bridgedArrow))
        assertFalse(`isMetaPressed-ZmokQxo`(bridgedArrow))

        val charA = desktopKeyEvent(
            id = java.awt.event.KeyEvent.KEY_PRESSED,
            keyCode = java.awt.event.KeyEvent.VK_A,
            keyChar = 'a',
            modifiers = InputEvent.ALT_DOWN_MASK,
        )
        val bridgedA = ComposeKeyEventBridge.unboxToAndroid(charA)
        assertEquals('a'.code, `getUtf16CodePoint-ZmokQxo`(bridgedA))
        assertTrue(`isAltPressed-ZmokQxo`(bridgedA))

        // Plain android.view.KeyEvent fallback (not bridged from Compose Desktop)
        val plain = android.view.KeyEvent(0L, 0L, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_A, 0, android.view.KeyEvent.META_CTRL_ON)
        assertEquals(2, `getType-ZmokQxo`(plain))
        assertTrue(`isCtrlPressed-ZmokQxo`(plain))
        assertFalse(`isShiftPressed-ZmokQxo`(plain))
        assertEquals('a'.code, `getUtf16CodePoint-ZmokQxo`(plain))
    }
}
