package com.lagradost.desktop.runtime;

import androidx.compose.ui.input.key.KeyEvent;

/**
 * Bridges Compose Desktop's inline {@link KeyEvent} (backed by {@code java.lang.Object} /
 * {@code InternalKeyEvent}) to Android's {@link android.view.KeyEvent} for Android-compiled
 * extensions whose bytecode calls {@code KeyEvent.unbox-impl()Landroid/view/KeyEvent;}.
 * <p>
 * Written in Java so the JVM method descriptor is guaranteed to be
 * {@code (Landroidx/compose/ui/input/key/KeyEvent;)Landroid/view/KeyEvent;} without Kotlin
 * inline value-class unboxing or name mangling.
 */
public final class ComposeKeyEventBridge {
    private ComposeKeyEventBridge() {
    }

    static final class BridgedKeyEvent extends android.view.KeyEvent {
        final Object desktopNativeKeyEvent;

        BridgedKeyEvent(Object desktopNativeKeyEvent, int action, int keyCode, int metaState) {
            super(0L, 0L, action, keyCode, 0, metaState);
            this.desktopNativeKeyEvent = desktopNativeKeyEvent;
        }
    }

    public static android.view.KeyEvent unboxToAndroid(KeyEvent keyEvent) {
        if (keyEvent == null) {
            throw new NullPointerException("KeyEvent is null");
        }
        Object nativeEvent = keyEvent.getNativeKeyEvent();
        if (nativeEvent instanceof android.view.KeyEvent) {
            return (android.view.KeyEvent) nativeEvent;
        }
        return ComposeKeyEventBridgeHelper.toBridgedAndroidKeyEvent(nativeEvent);
    }

    public static Object unwrapDesktopNative(android.view.KeyEvent keyEvent) {
        if (keyEvent instanceof BridgedKeyEvent) {
            return ((BridgedKeyEvent) keyEvent).desktopNativeKeyEvent;
        }
        return null;
    }

    static android.view.KeyEvent createBridged(Object desktopNative, int action, int keyCode, int metaState) {
        return new BridgedKeyEvent(desktopNative, action, keyCode, metaState);
    }
}
