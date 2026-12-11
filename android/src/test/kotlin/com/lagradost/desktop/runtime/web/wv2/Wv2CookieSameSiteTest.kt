package com.lagradost.desktop.runtime.web.wv2

import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.WebCookie
import com.lagradost.desktop.runtime.web.WebCookies
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wv2CookieSameSiteTest {
    private interface RefFn : Callback {
        fun invoke(self: Pointer?): Int
    }

    private interface QueryFn : Callback {
        fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int
    }

    private interface GetPtrFn : Callback {
        fun invoke(self: Pointer?, out: Pointer?): Int
    }

    private interface GetPtrAtIndexFn : Callback {
        fun invoke(self: Pointer?, index: Int, out: Pointer?): Int
    }

    private interface CreateCookieFn : Callback {
        fun invoke(self: Pointer?, name: Pointer?, value: Pointer?, domain: Pointer?, path: Pointer?, out: Pointer?): Int
    }

    private interface GetCookiesFn : Callback {
        fun invoke(self: Pointer?, uri: Pointer?, handler: Pointer?): Int
    }

    private interface AddOrUpdateCookieFn : Callback {
        fun invoke(self: Pointer?, cookie: Pointer?): Int
    }

    private interface PutDoubleFn : Callback {
        fun invoke(self: Pointer?, value: Double): Int
    }

    private interface PutIntFn : Callback {
        fun invoke(self: Pointer?, value: Int): Int
    }

    private interface GetIntFn : Callback {
        fun invoke(self: Pointer?, out: Pointer?): Int
    }

    private interface GetDoubleFn : Callback {
        fun invoke(self: Pointer?, out: Pointer?): Int
    }

    private class FakeCom(slotCount: Int) {
        private val keepAlive = mutableListOf<Any>()
        private val vtable = Memory(slotCount.toLong() * Native.POINTER_SIZE)
        private val obj = Memory(Native.POINTER_SIZE.toLong())
        val pointer: Pointer get() = obj

        init {
            vtable.clear()
            setSlot(0, object : QueryFn {
                override fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int = Com.E_NOINTERFACE
            })
            setSlot(1, object : RefFn {
                override fun invoke(self: Pointer?): Int = 1
            })
            setSlot(2, object : RefFn {
                override fun invoke(self: Pointer?): Int = 1
            })
            obj.setPointer(0, vtable)
        }

        fun setSlot(index: Int, callback: Callback) {
            keepAlive.add(callback)
            vtable.setPointer(index.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(callback))
        }

        fun pin(mem: Memory): Pointer {
            keepAlive.add(mem)
            return mem
        }
    }

    private data class RecordedCookie(
        val name: String,
        val value: String,
        val domain: String,
        val path: String,
        var expires: Double? = null,
        var httpOnly: Boolean = false,
        var secure: Boolean = false,
        var sameSiteWritten: Int? = null,
    )

    private var prevPost: ((() -> Unit) -> Unit)? = null
    private var prevFree: ((Pointer) -> Unit)? = null
    private var prevBackend: WebCookies.BrowserBackend? = null

    @BeforeTest
    fun setUp() {
        AndroidRuntime.init(Files.createTempDirectory("wv2-cookie-samesite-test").toFile())
        prevPost = WebView2Runtime.postForTest
        prevFree = Com.freeCoTaskMemForTest
        prevBackend = WebCookies.backend
        WebCookies.backend = null
        WebCookies.removeAll()
        WebView2Runtime.setCookieStateForTest(null, given = false, installBackend = false)
        WebView2Runtime.postForTest = { it() }
        Com.freeCoTaskMemForTest = {}
    }

    @AfterTest
    fun tearDown() {
        WebView2Runtime.setCookieStateForTest(null, given = false, installBackend = false)
        WebView2Runtime.postForTest = prevPost
        Com.freeCoTaskMemForTest = prevFree
        WebCookies.backend = prevBackend
        WebCookies.removeAll()
    }

    private fun wideMemory(s: String): Memory {
        val ws = WString(s)
        val charSize = Native.WCHAR_SIZE
        val mem = Memory(((s.length + 1) * charSize).toLong())
        mem.setWideString(0, s)
        return mem
    }

    private fun fakeCookieForRead(
        name: String,
        value: String,
        domain: String,
        path: String,
        expiresSec: Double?,
        secure: Boolean,
        httpOnly: Boolean,
        sameSiteKind: Int,
    ): FakeCom = FakeCom(17).apply {
        val namePtr = pin(wideMemory(name))
        val valPtr = pin(wideMemory(value))
        val domPtr = pin(wideMemory(domain))
        val pathPtr = pin(wideMemory(path))
        setSlot(3, object : GetPtrFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setPointer(0, namePtr); return Com.S_OK } })
        setSlot(4, object : GetPtrFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setPointer(0, valPtr); return Com.S_OK } })
        setSlot(6, object : GetPtrFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setPointer(0, domPtr); return Com.S_OK } })
        setSlot(7, object : GetPtrFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setPointer(0, pathPtr); return Com.S_OK } })
        setSlot(8, object : GetDoubleFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setDouble(0, expiresSec ?: 0.0); return Com.S_OK } })
        setSlot(10, object : GetIntFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setInt(0, if (httpOnly) 1 else 0); return Com.S_OK } })
        setSlot(12, object : GetIntFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setInt(0, sameSiteKind); return Com.S_OK } })
        setSlot(14, object : GetIntFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setInt(0, if (secure) 1 else 0); return Com.S_OK } })
        setSlot(16, object : GetIntFn { override fun invoke(self: Pointer?, out: Pointer?): Int { out?.setInt(0, if (expiresSec == null) 1 else 0); return Com.S_OK } })
    }

    @Test
    fun onCoreCreatedWritesSameSiteViaSlot13AndPullCookiesReadsSameSiteViaSlot12() {
        val future = System.currentTimeMillis() + 3_600_000L
        WebCookies.put(WebCookie("c_none", "v1", ".embed.example.invalid", "/", future, secure = true, httpOnly = true, sameSite = "NONE"))
        WebCookies.put(WebCookie("c_lax", "v2", "embed.example.invalid", "/", future, secure = false, httpOnly = false, sameSite = "LAX"))
        WebCookies.put(WebCookie("c_strict", "v3", "embed.example.invalid", "/", null, secure = true, httpOnly = false, sameSite = "STRICT"))
        WebCookies.put(WebCookie("c_unset", "v4", "embed.example.invalid", "/", future, secure = false, httpOnly = false, sameSite = null))

        val createdCookies = CopyOnWriteArrayList<RecordedCookie>()
        val createdComObjects = CopyOnWriteArrayList<FakeCom>()
        val addedPointers = CopyOnWriteArrayList<Pointer>()
        var deleteAllCalls = 0

        // Prepare cookies that GetCookies (slot 5) will return via ICoreWebView2CookieList
        val browserCookies = listOf(
            fakeCookieForRead("b_none", "bn", ".embed.example.invalid", "/", (future / 1000L).toDouble(), secure = true, httpOnly = true, sameSiteKind = 0),
            fakeCookieForRead("b_lax", "bl", "embed.example.invalid", "/", (future / 1000L).toDouble(), secure = false, httpOnly = false, sameSiteKind = 1),
            fakeCookieForRead("b_strict", "bs", "embed.example.invalid", "/", null, secure = true, httpOnly = false, sameSiteKind = 2),
        )
        val cookieList = FakeCom(5).apply {
            setSlot(3, object : GetIntFn {
                override fun invoke(self: Pointer?, out: Pointer?): Int {
                    out?.setInt(0, browserCookies.size)
                    return Com.S_OK
                }
            })
            setSlot(4, object : GetPtrAtIndexFn {
                override fun invoke(self: Pointer?, index: Int, out: Pointer?): Int {
                    out?.setPointer(0, browserCookies[index].pointer)
                    return Com.S_OK
                }
            })
        }

        val cm = FakeCom(11).apply {
            // slot 3: CreateCookie(name, value, domain, path, &cookie)
            setSlot(3, object : CreateCookieFn {
                override fun invoke(self: Pointer?, name: Pointer?, value: Pointer?, domain: Pointer?, path: Pointer?, out: Pointer?): Int {
                    val rec = RecordedCookie(
                        name = name?.getWideString(0).orEmpty(),
                        value = value?.getWideString(0).orEmpty(),
                        domain = domain?.getWideString(0).orEmpty(),
                        path = path?.getWideString(0).orEmpty(),
                    )
                    createdCookies.add(rec)
                    val fakeCookie = FakeCom(17).apply {
                        setSlot(9, object : PutDoubleFn {
                            override fun invoke(self: Pointer?, v: Double): Int { rec.expires = v; return Com.S_OK }
                        })
                        setSlot(11, object : PutIntFn {
                            override fun invoke(self: Pointer?, v: Int): Int { rec.httpOnly = v != 0; return Com.S_OK }
                        })
                        setSlot(13, object : PutIntFn {
                            override fun invoke(self: Pointer?, v: Int): Int { rec.sameSiteWritten = v; return Com.S_OK }
                        })
                        setSlot(15, object : PutIntFn {
                            override fun invoke(self: Pointer?, v: Int): Int { rec.secure = v != 0; return Com.S_OK }
                        })
                    }
                    createdComObjects.add(fakeCookie)
                    out?.setPointer(0, fakeCookie.pointer)
                    return Com.S_OK
                }
            })
            // slot 5: GetCookies(uri, handler)
            setSlot(5, object : GetCookiesFn {
                override fun invoke(self: Pointer?, uri: Pointer?, handler: Pointer?): Int {
                    if (handler != null) Com.call(handler, 3, Com.S_OK, cookieList.pointer)
                    return Com.S_OK
                }
            })
            // slot 6: AddOrUpdateCookie(cookie)
            setSlot(6, object : AddOrUpdateCookieFn {
                override fun invoke(self: Pointer?, cookie: Pointer?): Int {
                    if (cookie != null) addedPointers.add(cookie)
                    return Com.S_OK
                }
            })
            // slot 10: DeleteAllCookies()
            setSlot(10, object : RefFn {
                override fun invoke(self: Pointer?): Int {
                    deleteAllCalls++
                    return Com.S_OK
                }
            })
        }

        // ICoreWebView2_2 slot 66: get_CookieManager(&cm)
        val core2 = FakeCom(67).apply {
            setSlot(66, object : GetPtrFn {
                override fun invoke(self: Pointer?, out: Pointer?): Int {
                    out?.setPointer(0, cm.pointer)
                    return Com.S_OK
                }
            })
        }

        // 1. Verify onCoreCreated re-seeds cookies and writes put_SameSite via vtable slot 13
        WebView2Runtime.onCoreCreated(core2.pointer)

        assertEquals(1, deleteAllCalls)
        assertEquals(4, addedPointers.size)
        val byName = createdCookies.associateBy { it.name }
        assertEquals(0, byName["c_none"]?.sameSiteWritten, "SameSite=NONE must write 0 to slot 13")
        assertEquals(1, byName["c_lax"]?.sameSiteWritten, "SameSite=LAX must write 1 to slot 13")
        assertEquals(2, byName["c_strict"]?.sameSiteWritten, "SameSite=STRICT must write 2 to slot 13")
        assertNull(byName["c_unset"]?.sameSiteWritten, "Unspecified sameSite must not call put_SameSite (slot 13)")

        // 2. Verify pullCookies reads get_SameSite via vtable slot 12
        var pulled = false
        WebView2Runtime.pullCookies { pulled = true }
        assertTrue(pulled)

        val readBack = WebCookies.all().associateBy { it.name }
        assertEquals("NONE", readBack["b_none"]?.sameSite)
        assertEquals("LAX", readBack["b_lax"]?.sameSite)
        assertEquals("STRICT", readBack["b_strict"]?.sameSite)
        assertTrue(readBack["b_none"]?.secure == true)
        assertTrue(readBack["b_none"]?.httpOnly == true)
    }
}
