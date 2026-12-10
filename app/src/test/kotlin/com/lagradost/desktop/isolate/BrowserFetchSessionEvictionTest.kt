package com.lagradost.desktop.isolate

import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserFetchSessionEvictionTest {
    private class FakePageHandle(
        @Volatile override var destroyed: Boolean = false,
        private val onEvaluate: (script: String, callback: ((String) -> Unit)?) -> Unit,
    ) : BrowserFetch.PageHandle {
        val destroyLatch = CountDownLatch(1)

        override fun evaluate(script: String, callback: ((String) -> Unit)?) {
            onEvaluate(script, callback)
        }

        override fun destroy() {
            destroyed = true
            destroyLatch.countDown()
        }
    }

    @Test
    fun evictsAndClosesSessionWithoutExtendingLastUsedWhenEvaluateReturnsNull() = runBlocking {
        val host = "evict-eval-null.example.test"
        val handle = FakePageHandle { _, callback ->
            // Returning JSON "null" causes evaluate() to return null
            callback?.invoke("null")
        }
        val session = BrowserFetch.Session("https://$host", handle)
        val initialLastUsed = 123_456L
        session.lastUsed = initialLastUsed
        BrowserFetch.sessions[host] = session
        try {
            val page = BrowserFetch.inOpenPage(
                session,
                host,
                "https://$host/api",
                evalTimeoutMs = 200,
                answerTimeoutMs = 400,
            )
            assertNull(page, "inOpenPage must return null when evaluate fails")
            assertEquals(initialLastUsed, session.lastUsed, "lastUsed must not be updated when evaluate returns null")
            assertNull(BrowserFetch.sessions[host], "Failed session must be evicted from sessions")
            assertTrue(handle.destroyLatch.await(2, TimeUnit.SECONDS), "Evicted session browser must be closed")
        } finally {
            BrowserFetch.sessions.remove(host, session)
        }
    }

    @Test
    fun evictsAndClosesSessionWithoutExtendingLastUsedWhenAnswerIsNull() = runBlocking {
        val host = "evict-answer-null.example.test"
        val handle = FakePageHandle { script, callback ->
            if (script.contains("window.__bf[i]=null")) {
                callback?.invoke("\"f1\"")
            } else {
                callback?.invoke("null")
            }
        }
        val session = BrowserFetch.Session("https://$host", handle)
        val initialLastUsed = 234_567L
        session.lastUsed = initialLastUsed
        BrowserFetch.sessions[host] = session
        try {
            val page = BrowserFetch.inOpenPage(
                session,
                host,
                "https://$host/api",
                evalTimeoutMs = 150,
                answerTimeoutMs = 300,
            )
            assertNull(page, "inOpenPage must return null when answer times out")
            assertEquals(initialLastUsed, session.lastUsed, "lastUsed must not be updated when answer is null")
            assertNull(BrowserFetch.sessions[host], "Timed-out session must be evicted from sessions")
            assertTrue(handle.destroyLatch.await(2, TimeUnit.SECONDS), "Timed-out session browser must be closed")
        } finally {
            BrowserFetch.sessions.remove(host, session)
        }
    }

    @Test
    fun evictsDestroyedSessionImmediatelyWithoutExtendingLastUsed() = runBlocking {
        val host = "evict-destroyed.example.test"
        val handle = FakePageHandle(destroyed = true) { _, _ ->
            error("evaluate must not be called on a destroyed browser")
        }
        val session = BrowserFetch.Session("https://$host", handle)
        val initialLastUsed = 345_678L
        session.lastUsed = initialLastUsed
        BrowserFetch.sessions[host] = session
        try {
            val page = BrowserFetch.inOpenPage(
                session,
                host,
                "https://$host/api",
                evalTimeoutMs = 200,
                answerTimeoutMs = 400,
            )
            assertNull(page)
            assertEquals(initialLastUsed, session.lastUsed, "lastUsed must not be updated for a destroyed session")
            assertNull(BrowserFetch.sessions[host], "Destroyed session must be evicted from sessions")
        } finally {
            BrowserFetch.sessions.remove(host, session)
        }
    }

    @Test
    fun updatesLastUsedAndKeepsSessionWhenEvaluateAndFetchSucceed() = runBlocking {
        val host = "keep-healthy.example.test"
        val handle = FakePageHandle { script, callback ->
            when {
                script.contains("window.__bf[i]=null") -> callback?.invoke("\"f42\"")
                script.contains("JSON.stringify(window.__bf['f42']||null)") ->
                    callback?.invoke("\"{\\\"s\\\":200,\\\"t\\\":\\\"application/json\\\",\\\"b\\\":\\\"{\\\\\\\"ok\\\\\\\":true}\\\"}\"")
                else -> callback?.invoke("null")
            }
        }
        val session = BrowserFetch.Session("https://$host", handle)
        val initialLastUsed = 1L
        session.lastUsed = initialLastUsed
        BrowserFetch.sessions[host] = session
        try {
            val page = BrowserFetch.inOpenPage(
                session,
                host,
                "https://$host/api",
                evalTimeoutMs = 500,
                answerTimeoutMs = 1_000,
            )
            assertNotNull(page)
            assertEquals(200, page.code)
            assertEquals("application/json", page.type)
            assertEquals("{\"ok\":true}", page.text)
            assertTrue(session.lastUsed > initialLastUsed, "lastUsed must be updated after evaluate succeeds")
            assertEquals(session, BrowserFetch.sessions[host], "Healthy session must remain cached")
        } finally {
            BrowserFetch.sessions.remove(host, session)
        }
    }
}
