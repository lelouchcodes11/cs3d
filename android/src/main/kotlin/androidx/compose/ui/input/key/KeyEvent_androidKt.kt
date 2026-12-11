@file:JvmName("KeyEvent_androidKt")
@file:Suppress("FunctionName", "unused")

package androidx.compose.ui.input.key

import com.lagradost.desktop.runtime.ComposeKeyEventBridge

/**
 * Android Compose keeps `KeyEvent` extension properties in `KeyEvent_androidKt` with an
 * `android.view.KeyEvent` parameter, whereas Compose Desktop puts them in `KeyEvent_desktopKt`
 * with a `java.lang.Object` parameter. Extensions rewritten by `DexConverter` unbox Desktop
 * `KeyEvent`s via [ComposeKeyEventBridge.unboxToAndroid] and pass the bridged `android.view.KeyEvent`
 * here; we unwrap the desktop `nativeKeyEvent` and delegate to Compose Desktop's `KeyEvent_desktopKt`.
 */
fun `getKey-ZmokQxo`(keyEvent: android.view.KeyEvent): Long {
    val desktopNative = ComposeKeyEventBridge.unwrapDesktopNative(keyEvent)
    if (desktopNative != null) {
        return KeyEvent(desktopNative).key.keyCode
    }
    return keyEvent.keyCode.toLong() shl 32
}

fun `getUtf16CodePoint-ZmokQxo`(keyEvent: android.view.KeyEvent): Int {
    val desktopNative = ComposeKeyEventBridge.unwrapDesktopNative(keyEvent)
    if (desktopNative != null) {
        return KeyEvent(desktopNative).utf16CodePoint
    }
    return keyEvent.unicodeChar
}

fun `getType-ZmokQxo`(keyEvent: android.view.KeyEvent): Int {
    val desktopNative = ComposeKeyEventBridge.unwrapDesktopNative(keyEvent)
    if (desktopNative != null) {
        return when (KeyEvent(desktopNative).type) {
            KeyEventType.KeyUp -> 1
            KeyEventType.KeyDown -> 2
            else -> 0
        }
    }
    return when (keyEvent.action) {
        android.view.KeyEvent.ACTION_UP -> 1
        android.view.KeyEvent.ACTION_DOWN -> 2
        else -> 0
    }
}

fun `isAltPressed-ZmokQxo`(keyEvent: android.view.KeyEvent): Boolean {
    val desktopNative = ComposeKeyEventBridge.unwrapDesktopNative(keyEvent)
    if (desktopNative != null) {
        return KeyEvent(desktopNative).isAltPressed
    }
    return keyEvent.isAltPressed
}

fun `isCtrlPressed-ZmokQxo`(keyEvent: android.view.KeyEvent): Boolean {
    val desktopNative = ComposeKeyEventBridge.unwrapDesktopNative(keyEvent)
    if (desktopNative != null) {
        return KeyEvent(desktopNative).isCtrlPressed
    }
    return keyEvent.isCtrlPressed
}

fun `isMetaPressed-ZmokQxo`(keyEvent: android.view.KeyEvent): Boolean {
    val desktopNative = ComposeKeyEventBridge.unwrapDesktopNative(keyEvent)
    if (desktopNative != null) {
        return KeyEvent(desktopNative).isMetaPressed
    }
    return keyEvent.isMetaPressed
}

fun `isShiftPressed-ZmokQxo`(keyEvent: android.view.KeyEvent): Boolean {
    val desktopNative = ComposeKeyEventBridge.unwrapDesktopNative(keyEvent)
    if (desktopNative != null) {
        return KeyEvent(desktopNative).isShiftPressed
    }
    return keyEvent.isShiftPressed
}
