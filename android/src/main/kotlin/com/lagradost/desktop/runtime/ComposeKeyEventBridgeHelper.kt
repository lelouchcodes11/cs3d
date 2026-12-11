package com.lagradost.desktop.runtime

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

internal object ComposeKeyEventBridgeHelper {
    @JvmStatic
    fun toBridgedAndroidKeyEvent(desktopNative: Any): android.view.KeyEvent {
        val event = KeyEvent(desktopNative)
        val action = when (event.type) {
            KeyEventType.KeyDown -> android.view.KeyEvent.ACTION_DOWN
            KeyEventType.KeyUp -> android.view.KeyEvent.ACTION_UP
            else -> android.view.KeyEvent.ACTION_DOWN
        }
        var metaState = 0
        if (event.isAltPressed) metaState = metaState or android.view.KeyEvent.META_ALT_ON
        if (event.isCtrlPressed) metaState = metaState or android.view.KeyEvent.META_CTRL_ON
        if (event.isMetaPressed) metaState = metaState or android.view.KeyEvent.META_META_ON
        if (event.isShiftPressed) metaState = metaState or android.view.KeyEvent.META_SHIFT_ON
        val keyCode = (event.key.keyCode ushr 32).toInt()
        return ComposeKeyEventBridge.createBridged(desktopNative, action, keyCode, metaState)
    }
}
