package com.lagradost.desktop.dex

import com.googlecode.d2j.DexConstants
import com.googlecode.d2j.Method
import com.googlecode.d2j.dex.writer.DexFileWriter
import com.googlecode.d2j.reader.Op
import com.lagradost.desktop.runtime.AndroidRuntime
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DexConverterOrgJsonBridgeTest {
    /**
     * Synthesizes a valid DEX defining `com.example.OrgJsonProbe` with static methods calling
     * `JSONObject.getString(String)` and `JSONArray.getString(int)` directly via `invoke-virtual`,
     * matching bytecode emitted by Android-compiled `.cs3` extensions.
     */
    private fun buildOrgJsonProbeDex(): ByteArray {
        val writer = DexFileWriter()
        val owner = "Lcom/example/OrgJsonProbe;"
        val cv = writer.visit(DexConstants.ACC_PUBLIC, owner, "Ljava/lang/Object;", null)

        val jsonObjectGetString = Method(
            "Lorg/json/JSONObject;",
            "getString",
            arrayOf("Ljava/lang/String;"),
            "Ljava/lang/String;",
        )
        val jsonArrayGetString = Method(
            "Lorg/json/JSONArray;",
            "getString",
            arrayOf("I"),
            "Ljava/lang/String;",
        )

        // public static String readObjectString(JSONObject, String)
        cv.visitMethod(
            DexConstants.ACC_PUBLIC or DexConstants.ACC_STATIC,
            Method(owner, "readObjectString", arrayOf("Lorg/json/JSONObject;", "Ljava/lang/String;"), "Ljava/lang/String;"),
        ).apply {
            visitCode().apply {
                visitRegister(3) // v0 (return), v1 (obj), v2 (key)
                visitMethodStmt(Op.INVOKE_VIRTUAL, intArrayOf(1, 2), jsonObjectGetString)
                visitStmt1R(Op.MOVE_RESULT_OBJECT, 0)
                visitStmt1R(Op.RETURN_OBJECT, 0)
                visitEnd()
            }
            visitEnd()
        }

        // public static String readArrayString(JSONArray, int)
        cv.visitMethod(
            DexConstants.ACC_PUBLIC or DexConstants.ACC_STATIC,
            Method(owner, "readArrayString", arrayOf("Lorg/json/JSONArray;", "I"), "Ljava/lang/String;"),
        ).apply {
            visitCode().apply {
                visitRegister(3) // v0 (return), v1 (arr), v2 (index)
                visitMethodStmt(Op.INVOKE_VIRTUAL, intArrayOf(1, 2), jsonArrayGetString)
                visitStmt1R(Op.MOVE_RESULT_OBJECT, 0)
                visitStmt1R(Op.RETURN_OBJECT, 0)
                visitEnd()
            }
            visitEnd()
        }

        cv.visitEnd()
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun versionIsBumpedTo9AndInvalidatesV8Cache() {
        assertEquals(9, DexConverter.VERSION)

        val tempDir = Files.createTempDirectory("dex-cache-v9-test").toFile()
        try {
            AndroidRuntime.init(tempDir)
            val dexBytes = buildOrgJsonProbeDex()
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(dexBytes)
                .joinToString("") { "%02x".format(it) }

            val staleV8 = File(DexCache.cacheDir(), "$hash-v8.jar")
            staleV8.writeBytes(byteArrayOf(0x01, 0x02, 0x03))

            val resolved = DexCache.jarFor(dexBytes, "orgjson-probe.dex")
            assertTrue(resolved.name.contains("-v9.jar"), "Expected v9 cached jar, got ${resolved.name}")
            assertTrue(resolved.isFile && resolved.length() > 0)
            assertFalse(resolved.absolutePath == staleV8.absolutePath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun convertsAndCoercesJsonObjectAndJsonArrayGetStringUnderJvmVerifier() {
        val dexBytes = buildOrgJsonProbeDex()
        val outJar = Files.createTempFile("orgjson-probe-", ".jar").toFile()
        try {
            val result = DexConverter.convert(dexBytes, outJar)
            assertTrue(result.isClean(), "Conversion failed: errors=${result.errors}, failedMethods=${result.failedMethods}")
            assertEquals(1, result.classCount)

            URLClassLoader(arrayOf(outJar.toURI().toURL()), javaClass.classLoader).use { loader ->
                val probeClass = Class.forName("com.example.OrgJsonProbe", true, loader)
                val readObjectString = probeClass.getMethod("readObjectString", JSONObject::class.java, String::class.java)
                val readArrayString = probeClass.getMethod("readArrayString", JSONArray::class.java, Int::class.javaPrimitiveType)

                val obj = JSONObject(
                    """{"str":"hello","int":123,"dbl":3.14,"bool":true,"nil":null,"nested":{"a":1}}""",
                )
                assertEquals("hello", readObjectString.invoke(null, obj, "str"))
                assertEquals("123", readObjectString.invoke(null, obj, "int"))
                assertEquals("3.14", readObjectString.invoke(null, obj, "dbl"))
                assertEquals("true", readObjectString.invoke(null, obj, "bool"))
                assertEquals("null", readObjectString.invoke(null, obj, "nil"))
                assertEquals("""{"a":1}""", readObjectString.invoke(null, obj, "nested"))

                val missingKeyEx = assertFailsWith<InvocationTargetException> {
                    readObjectString.invoke(null, obj, "missing")
                }
                assertIs<JSONException>(missingKeyEx.cause)

                val arr = JSONArray("""["hello",123,3.14,true,null,{"a":1}]""")
                assertEquals("hello", readArrayString.invoke(null, arr, 0))
                assertEquals("123", readArrayString.invoke(null, arr, 1))
                assertEquals("3.14", readArrayString.invoke(null, arr, 2))
                assertEquals("true", readArrayString.invoke(null, arr, 3))
                assertEquals("null", readArrayString.invoke(null, arr, 4))
                assertEquals("""{"a":1}""", readArrayString.invoke(null, arr, 5))

                val outOfBoundsEx = assertFailsWith<InvocationTargetException> {
                    readArrayString.invoke(null, arr, 99)
                }
                assertIs<JSONException>(outOfBoundsEx.cause)

                val negativeIndexEx = assertFailsWith<InvocationTargetException> {
                    readArrayString.invoke(null, arr, -1)
                }
                assertIs<JSONException>(negativeIndexEx.cause)

                // Direct host calls remain strict Maven org.json behavior
                assertFailsWith<JSONException> { obj.getString("int") }
                assertFailsWith<JSONException> { arr.getString(1) }
            }
        } finally {
            outJar.delete()
        }
    }
}
