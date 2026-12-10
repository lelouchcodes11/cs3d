package com.lagradost.desktop.runtime.web

import org.cef.callback.CefCallback
import org.cef.handler.CefLoadHandler
import org.cef.network.FakeCefRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HeadlessBrowserSecurityTest {
    @Test
    fun jcefRejectsInvalidTlsCertificates() {
        val requestHandler = JcefHeadless.createRequestHandler(
            expectedBrowser = { null },
            pendingHeaders = ConcurrentHashMap(),
            onRequest = { HeadlessBrowser.Decision.CONTINUE },
        )
        val certContinued = AtomicBoolean(false)
        val certCancelled = AtomicBoolean(false)
        val certCallback = object : CefCallback {
            override fun Continue() {
                certContinued.set(true)
            }

            override fun cancel() {
                certCancelled.set(true)
            }
        }

        val certHandled = requestHandler.onCertificateError(
            null,
            CefLoadHandler.ErrorCode.ERR_CERT_AUTHORITY_INVALID,
            "https://untrusted.example.test/",
            certCallback,
        )

        assertFalse(certContinued.get(), "Invalid TLS certificate must never be continued")
        assertTrue(certCancelled.get(), "Invalid TLS certificate callback should be cancelled")
        assertFalse(certHandled, "onCertificateError should return false to reject the certificate")
    }

    @Test
    fun jcefFailsClosedWhenOnRequestThrows() {
        val requestHandler = JcefHeadless.createRequestHandler(
            expectedBrowser = { null },
            pendingHeaders = ConcurrentHashMap(),
            onRequest = { throw IllegalStateException("synthetic guard failure") },
        )
        val req = FakeCefRequest(url = "http://127.0.0.1/secret")

        val resourceHandler = requestHandler.getResourceRequestHandler(
            null, null, req, true, false, null, null,
        )
        assertNotNull(resourceHandler)

        val requestBlocked = resourceHandler.onBeforeResourceLoad(null, null, req)
        assertTrue(requestBlocked, "Throwing onRequest guard must fail closed and block the request")
    }

    @Test
    fun jcefPreservesAllowAndBlockDecisionsForNormalRequests() {
        val decisions = mapOf(
            "https://allowed.example.test/" to HeadlessBrowser.Decision.CONTINUE,
            "https://blocked.example.test/" to HeadlessBrowser.Decision.BLOCK,
        )
        val requestHandler = JcefHeadless.createRequestHandler(
            expectedBrowser = { null },
            pendingHeaders = ConcurrentHashMap(),
            onRequest = { r -> decisions.getValue(r.url) },
        )

        val allowedReq = FakeCefRequest(url = "https://allowed.example.test/")
        val allowedHandler = assertNotNull(
            requestHandler.getResourceRequestHandler(null, null, allowedReq, true, false, null, null),
        )
        assertFalse(allowedHandler.onBeforeResourceLoad(null, null, allowedReq))

        val blockedReq = FakeCefRequest(url = "https://blocked.example.test/")
        val blockedHandler = assertNotNull(
            requestHandler.getResourceRequestHandler(null, null, blockedReq, true, false, null, null),
        )
        assertTrue(blockedHandler.onBeforeResourceLoad(null, null, blockedReq))

        val blankReq = FakeCefRequest(url = "about:blank")
        val blankHandler = assertNotNull(
            requestHandler.getResourceRequestHandler(null, null, blankReq, true, false, null, null),
        )
        assertFalse(blankHandler.onBeforeResourceLoad(null, null, blankReq))
    }

    @Test
    fun wv2FailsClosedWhenOnRequestThrows() {
        val req = HeadlessBrowser.Request(
            url = "http://127.0.0.1/secret",
            method = "GET",
            headers = emptyMap(),
            isMainFrame = true,
            isNavigation = true,
            resourceType = "Document",
        )

        val decisionOnThrow = Wv2Headless.evaluateRequest(req) {
            throw RuntimeException("synthetic guard failure")
        }
        assertEquals(HeadlessBrowser.Decision.BLOCK, decisionOnThrow)

        val decisionAllow = Wv2Headless.evaluateRequest(req) { HeadlessBrowser.Decision.CONTINUE }
        assertEquals(HeadlessBrowser.Decision.CONTINUE, decisionAllow)

        val decisionBlock = Wv2Headless.evaluateRequest(req) { HeadlessBrowser.Decision.BLOCK }
        assertEquals(HeadlessBrowser.Decision.BLOCK, decisionBlock)
    }
}
