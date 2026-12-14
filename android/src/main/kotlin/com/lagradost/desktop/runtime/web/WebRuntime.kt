package com.lagradost.desktop.runtime.web

import com.lagradost.desktop.runtime.web.wv2.WebView2Runtime

/**
 * Shared runtime policy and resource budgets for embedded browser engines (WebView2 and JCEF)
 * and extension browser hosts. Supplied by the desktop app from Graphics + PerformanceMode state.
 */
data class BrowserRuntimePolicy(
    val gpuAllowed: Boolean = true,
    val lowEnd: Boolean = false,
) {
    /** Chromium / Edge `--renderer-process-limit` value */
    val rendererProcessLimit: Int get() = if (lowEnd) 2 else 4

    /** Maximum total open pages in RemoteBrowserHost */
    val maxRemotePages: Int get() = if (lowEnd) 4 else 12

    /** Maximum open pages per extension in RemoteBrowserHost */
    val maxRemotePagesPerExtension: Int get() = if (lowEnd) 2 else 6

    /** Idle timeout before a hidden page in RemoteBrowserHost is closed */
    val remotePageIdleMs: Long get() = if (lowEnd) 60_000L else 5 * 60_000L

    /** Interval between idle sweeps in RemoteBrowserHost */
    val remoteSweepIntervalMs: Long get() = if (lowEnd) 15_000L else 60_000L

    /** Idle timeout before a forgotten hidden WebView2 page is parked */
    val wv2ParkAfterMs: Long get() = if (lowEnd) 30_000L else 2 * 60_000L

    /** Idle timeout after the last WebView2 page closes before releasing the environment */
    val wv2IdleShutdownMs: Long get() = if (lowEnd) 15_000L else 30_000L

    /** Maximum concurrent headless browser solves in IsolatedHost */
    val headlessConcurrencyLimit: Int get() = if (lowEnd) 1 else 2

    /** Maximum concurrent JCEF WebView instances allowed through BrowserGate */
    val jcefBrowserGateLimit: Int get() = if (lowEnd) 2 else 5
}

/** Which browser engine WebViews use: Edge WebView2 (part of Windows 10/11), or bundled Chromium (JCEF) where it is missing */
object WebRuntime {
    val usesWebView2: Boolean get() = WebView2Runtime.isAvailable

    /** Supplied by the desktop app so browser engines and hosts share one GPU + low-end policy */
    @Volatile
    var policyProvider: () -> BrowserRuntimePolicy = { BrowserRuntimePolicy() }

    /** Current effective browser runtime policy */
    val policy: BrowserRuntimePolicy get() = runCatching { policyProvider() }.getOrDefault(BrowserRuntimePolicy())

    /** The user agent of the engine's own browser (what a Cloudflare clearance cookie made by it is bound to) */
    val defaultUserAgent: String get() = reportedUserAgent ?: if (usesWebView2) WebView2Runtime.userAgent else JcefRuntime.defaultUserAgent

    /** Set in the extension sandbox, which has no browser engine: the user agent of the app's browser, which an extension takes for its own requests (a Cloudflare clearance is bound to it) */
    @Volatile
    var reportedUserAgent: String? = null
}
