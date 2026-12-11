package com.lagradost.cloudstream3.network

import com.lagradost.desktop.runtime.web.HeadlessBrowser
import com.lagradost.desktop.runtime.web.WebRuntime
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WebViewResolverDesktopUserAgentTest {
    private var prevUserAgent: String? = null
    private var prevReportedUserAgent: String? = null
    private var prevRemote: WebViewResolver.Remote? = null
    private lateinit var prevFactory: (
        userAgent: String?,
        onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
        onPageFinished: (String) -> Unit,
    ) -> WebViewResolver.BrowserHandle

    @BeforeTest
    fun setUp() {
        prevUserAgent = WebViewResolver.webViewUserAgent
        prevReportedUserAgent = WebRuntime.reportedUserAgent
        prevRemote = WebViewResolver.remote
        prevFactory = WebViewResolver.browserFactory
        WebViewResolver.remote = null
    }

    @AfterTest
    fun tearDown() {
        WebViewResolver.webViewUserAgent = prevUserAgent
        WebRuntime.reportedUserAgent = prevReportedUserAgent
        WebViewResolver.remote = prevRemote
        WebViewResolver.browserFactory = prevFactory
    }

    @Test
    fun customUserAgentDoesNotMutateCompanionWebViewUserAgent() = runBlocking {
        val defaultUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) DesktopDefault/1.0"
        val customUa = "CustomExtensionAgent/9.9"
        WebRuntime.reportedUserAgent = defaultUa
        WebViewResolver.webViewUserAgent = null

        val capturedUserAgents = mutableListOf<String?>()
        WebViewResolver.browserFactory = { ua, onRequest, _ ->
            capturedUserAgents.add(ua)
            object : WebViewResolver.BrowserHandle {
                override fun load(url: String, headers: Map<String, String>) {
                    onRequest(
                        HeadlessBrowser.Request(
                            url = url,
                            method = "GET",
                            headers = headers,
                            isMainFrame = true,
                            isNavigation = true,
                            resourceType = "Document",
                        )
                    )
                }

                override fun evaluate(script: String, callback: ((String) -> Unit)?) {}
                override fun destroy() {}
            }
        }

        val customResolver = WebViewResolver(
            interceptUrl = Regex("match\\.example"),
            userAgent = customUa,
            timeout = 2_000L,
        )
        val (matched, _) = customResolver.resolveUsingWebView("https://match.example/stream")

        assertNotNull(matched)
        assertEquals(listOf<String?>(customUa), capturedUserAgents, "HeadlessBrowser must receive the custom userAgent")
        assertEquals(WebRuntime.defaultUserAgent, WebViewResolver.webViewUserAgent, "Companion webViewUserAgent must remain WebRuntime.defaultUserAgent")

        val defaultResolver = WebViewResolver(
            interceptUrl = Regex("match\\.example"),
            userAgent = null,
            timeout = 2_000L,
        )
        val (matchedDefault, _) = defaultResolver.resolveUsingWebView("https://match.example/cloudflare")

        assertNotNull(matchedDefault)
        assertEquals(2, capturedUserAgents.size)
        assertNull(capturedUserAgents[1], "Default resolver should pass null userAgent to HeadlessBrowser")
        assertEquals(WebRuntime.defaultUserAgent, WebViewResolver.webViewUserAgent)
    }
}
