package com.lagradost.desktop.runtime.web.wv2

import com.lagradost.desktop.runtime.web.HeadlessBrowser
import com.lagradost.desktop.runtime.web.Wv2Headless
import com.sun.jna.Pointer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Wv2PendingFailureTest {
    private var prevPost: ((() -> Unit) -> Unit)? = null

    private class TestBrowser : Wv2Browser() {
        override fun setup(core: Pointer) {}

        fun setStateForTest(newState: State) {
            state = newState
        }
    }

    @BeforeTest
    fun setUp() {
        prevPost = WebView2Runtime.postForTest
        WebView2Runtime.postForTest = { it() }
    }

    @AfterTest
    fun tearDown() {
        WebView2Runtime.postForTest = prevPost
    }

    @Test
    fun failedDrainsPendingCallbacksWithReasonInsteadOfClearingSilently() {
        val browser = TestBrowser()
        try {
            browser.setStateForTest(Wv2Browser.State.CREATING)
            val errors = mutableListOf<String>()
            var ran = false
            browser.withCore(onFailed = { errors.add(it) }) { ran = true }
            browser.withCore(onFailed = { errors.add("second:$it") }) { ran = true }

            browser.failed("no WebView2 environment")

            assertFalse(ran, "Queued actions must not run when initialization fails")
            assertEquals(listOf("no WebView2 environment", "second:no WebView2 environment"), errors)
            assertEquals(Wv2Browser.State.NONE, browser.state)
        } finally {
            WebView2Runtime.unregister(browser)
            WebView2Runtime.release(browser)
        }
    }

    @Test
    fun dropAfterCrashAndCloseDrainPendingCallbacksAndRejectClosedWithCore() {
        val browser = TestBrowser()
        try {
            browser.setStateForTest(Wv2Browser.State.CREATING)
            val crashErrors = mutableListOf<String>()
            browser.withCore(onFailed = { crashErrors.add(it) }) {}
            browser.dropAfterCrash()
            assertEquals(listOf("WebView2 process crashed"), crashErrors)

            browser.setStateForTest(Wv2Browser.State.CREATING)
            val closeErrors = mutableListOf<String>()
            browser.withCore(onFailed = { closeErrors.add(it) }) {}
            browser.close()
            assertEquals(listOf("WebView2 page closed"), closeErrors)
            assertEquals(Wv2Browser.State.CLOSED, browser.state)

            val afterClosedErrors = mutableListOf<String>()
            browser.withCore(onFailed = { afterClosedErrors.add(it) }) {}
            assertEquals(listOf("WebView2 page closed"), afterClosedErrors)
        } finally {
            WebView2Runtime.unregister(browser)
            WebView2Runtime.release(browser)
        }
    }

    @Test
    fun wv2HeadlessEvaluatePropagatesFailureAndRecordsFailedReason() {
        val headless = Wv2Headless(
            userAgent = null,
            onRequest = { HeadlessBrowser.Decision.CONTINUE },
            onPageFinished = null,
        )
        try {
            // Put into CREATING without touching native Win32/WebView2 loader
            headless.attachPointersForTest(null, null, null, state = Wv2Browser.State.CREATING, acquireUser = false)
            var errorMessage: String? = null
            var resultValue: String? = null
            headless.evaluate(
                script = "1+1",
                callback = { resultValue = it },
                onError = { errorMessage = it },
            )

            headless.failed("WebView2 environment creation failed")

            assertEquals("WebView2 environment creation failed", errorMessage)
            assertEquals("WebView2 environment creation failed", headless.failedReason)
            assertTrue(resultValue == null, "Success callback must not fire when onError handles initialization failure")
        } finally {
            WebView2Runtime.unregister(headless)
            WebView2Runtime.release(headless)
        }
    }
}
