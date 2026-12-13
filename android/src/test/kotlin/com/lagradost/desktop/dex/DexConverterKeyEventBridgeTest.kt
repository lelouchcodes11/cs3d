package com.lagradost.desktop.dex

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import com.googlecode.d2j.DexConstants
import com.googlecode.d2j.Method
import com.googlecode.d2j.dex.writer.DexFileWriter
import com.googlecode.d2j.reader.Op
import com.lagradost.desktop.runtime.AndroidRuntime
import java.awt.Component
import java.awt.event.InputEvent
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DexConverterKeyEventBridgeTest {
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
        return KeyEvent(toCompose.invoke(null, awtEvent))
    }

    /**
     * Synthesizes a valid DEX defining `com.example.KeyEventProbe` whose methods mimic Android-compiled
     * Compose extension bytecode calling `KeyEvent.unbox-impl()Landroid/view/KeyEvent;` followed by
     * `KeyEvent_androidKt.getKey-ZmokQxo`, `getType-ZmokQxo`, and `isCtrlPressed-ZmokQxo`.
     */
    private fun buildKeyEventProbeDex(): ByteArray {
        val writer = DexFileWriter()
        val owner = "Lcom/example/KeyEventProbe;"
        val cv = writer.visit(DexConstants.ACC_PUBLIC, owner, "Ljava/lang/Object;", null)

        val unboxMethod = Method(
            "Landroidx/compose/ui/input/key/KeyEvent;",
            "unbox-impl",
            emptyArray(),
            "Landroid/view/KeyEvent;",
        )

        // public static long readKey(KeyEvent)
        cv.visitMethod(
            DexConstants.ACC_PUBLIC or DexConstants.ACC_STATIC,
            Method(owner, "readKey", arrayOf("Landroidx/compose/ui/input/key/KeyEvent;"), "J"),
        ).apply {
            visitCode().apply {
                visitRegister(3) // v0, v1 (wide return), v2 (param)
                visitMethodStmt(Op.INVOKE_VIRTUAL, intArrayOf(2), unboxMethod)
                visitStmt1R(Op.MOVE_RESULT_OBJECT, 0)
                visitMethodStmt(
                    Op.INVOKE_STATIC,
                    intArrayOf(0),
                    Method("Landroidx/compose/ui/input/key/KeyEvent_androidKt;", "getKey-ZmokQxo", arrayOf("Landroid/view/KeyEvent;"), "J"),
                )
                visitStmt1R(Op.MOVE_RESULT_WIDE, 0)
                visitStmt1R(Op.RETURN_WIDE, 0)
                visitEnd()
            }
            visitEnd()
        }

        // public static int readType(KeyEvent)
        cv.visitMethod(
            DexConstants.ACC_PUBLIC or DexConstants.ACC_STATIC,
            Method(owner, "readType", arrayOf("Landroidx/compose/ui/input/key/KeyEvent;"), "I"),
        ).apply {
            visitCode().apply {
                visitRegister(2) // v0 (local/return), v1 (param)
                visitMethodStmt(Op.INVOKE_VIRTUAL, intArrayOf(1), unboxMethod)
                visitStmt1R(Op.MOVE_RESULT_OBJECT, 0)
                visitMethodStmt(
                    Op.INVOKE_STATIC,
                    intArrayOf(0),
                    Method("Landroidx/compose/ui/input/key/KeyEvent_androidKt;", "getType-ZmokQxo", arrayOf("Landroid/view/KeyEvent;"), "I"),
                )
                visitStmt1R(Op.MOVE_RESULT, 0)
                visitStmt1R(Op.RETURN, 0)
                visitEnd()
            }
            visitEnd()
        }

        // public static boolean readCtrl(KeyEvent)
        cv.visitMethod(
            DexConstants.ACC_PUBLIC or DexConstants.ACC_STATIC,
            Method(owner, "readCtrl", arrayOf("Landroidx/compose/ui/input/key/KeyEvent;"), "Z"),
        ).apply {
            visitCode().apply {
                visitRegister(2) // v0 (local/return), v1 (param)
                visitMethodStmt(Op.INVOKE_VIRTUAL, intArrayOf(1), unboxMethod)
                visitStmt1R(Op.MOVE_RESULT_OBJECT, 0)
                visitMethodStmt(
                    Op.INVOKE_STATIC,
                    intArrayOf(0),
                    Method("Landroidx/compose/ui/input/key/KeyEvent_androidKt;", "isCtrlPressed-ZmokQxo", arrayOf("Landroid/view/KeyEvent;"), "Z"),
                )
                visitStmt1R(Op.MOVE_RESULT, 0)
                visitStmt1R(Op.RETURN, 0)
                visitEnd()
            }
            visitEnd()
        }

        cv.visitEnd()
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun versionIsBumpedTo8AndInvalidatesV7Cache() {
        assertTrue(DexConverter.VERSION >= 8, "Expected DexConverter.VERSION >= 8, got ${DexConverter.VERSION}")

        val tempDir = Files.createTempDirectory("dex-cache-v8-test").toFile()
        try {
            AndroidRuntime.init(tempDir)
            val dexBytes = buildKeyEventProbeDex()
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(dexBytes)
                .joinToString("") { "%02x".format(it) }

            val staleV7 = File(DexCache.cacheDir(), "$hash-v7.jar")
            staleV7.writeBytes(byteArrayOf(0x01, 0x02, 0x03))

            val resolved = DexCache.jarFor(dexBytes, "keyevent-probe.dex")
            assertTrue(
                resolved.name.contains("-v${DexConverter.VERSION}"),
                "Expected v${DexConverter.VERSION} cached jar, got ${resolved.name}",
            )
            assertTrue(resolved.isFile && resolved.length() > 0)
            assertFalse(resolved.absolutePath == staleV7.absolutePath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun convertsAndExecutesAndroidKeyEventBytecodeUnderJvmVerifier() {
        val dexBytes = buildKeyEventProbeDex()
        val outJar = Files.createTempFile("keyevent-probe-", ".jar").toFile()
        try {
            val result = DexConverter.convert(dexBytes, outJar)
            assertTrue(result.isClean(), "Conversion failed: errors=${result.errors}, failedMethods=${result.failedMethods}")
            assertEquals(1, result.classCount)

            URLClassLoader(arrayOf(outJar.toURI().toURL()), javaClass.classLoader).use { loader ->
                val probeClass = Class.forName("com.example.KeyEventProbe", true, loader)
                val readKey = probeClass.getMethod("readKey", KeyEvent::class.java)
                val readType = probeClass.getMethod("readType", KeyEvent::class.java)
                val readCtrl = probeClass.getMethod("readCtrl", KeyEvent::class.java)

                val enterDown = desktopKeyEvent(
                    id = java.awt.event.KeyEvent.KEY_PRESSED,
                    keyCode = java.awt.event.KeyEvent.VK_ENTER,
                    keyChar = '\n',
                )
                assertEquals(Key.Enter.keyCode, readKey.invoke(null, enterDown))
                assertEquals(2 /* KeyEventType.KeyDown */, readType.invoke(null, enterDown))
                assertEquals(false, readCtrl.invoke(null, enterDown))

                val downArrowCtrlUp = desktopKeyEvent(
                    id = java.awt.event.KeyEvent.KEY_RELEASED,
                    keyCode = java.awt.event.KeyEvent.VK_DOWN,
                    modifiers = InputEvent.CTRL_DOWN_MASK,
                )
                assertEquals(Key.DirectionDown.keyCode, readKey.invoke(null, downArrowCtrlUp))
                assertEquals(1 /* KeyEventType.KeyUp */, readType.invoke(null, downArrowCtrlUp))
                assertEquals(true, readCtrl.invoke(null, downArrowCtrlUp))
            }
        } finally {
            outJar.delete()
        }
    }
}
