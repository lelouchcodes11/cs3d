package com.lagradost.cloudstream3.network

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ignoreAllSSLErrors
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.io.File
import java.security.Security

private class SharedHttpResources(
    val cache: Cache,
    val connectionPool: ConnectionPool,
    val dispatcher: Dispatcher,
    val baseTemplate: OkHttpClient,
)

private val sharedResourcesLock = Any()
private val sharedResourcesByDir = HashMap<String, SharedHttpResources>()

internal fun httpCacheDir(
    context: Context,
    instanceNumber: Int = com.lagradost.desktop.platform.MultiInstance.number,
): File {
    val name = if (instanceNumber > 1) "http_cache_w$instanceNumber" else "http_cache"
    return File(context.cacheDir, name)
}

private fun canonicalCacheDir(dir: File): File =
    runCatching { dir.canonicalFile }.getOrElse { dir.absoluteFile }

private fun getOrCreateSharedResources(
    cacheDir: File,
    settingsManager: SharedPreferences,
): SharedHttpResources {
    val canonicalDir = canonicalCacheDir(cacheDir)
    val key = canonicalDir.path
    synchronized(sharedResourcesLock) {
        sharedResourcesByDir[key]?.let { return it }
        // desktop: what earlier versions kept in the cache folder (web pages among it) is removed once, see net/NoPageCache.kt
        // Run before opening the shared Cache so purgeOldPages never deletes an open DiskLruCache.
        com.lagradost.desktop.net.NoPageCache.purgeOldPages(
            canonicalDir,
            done = { settingsManager.getBoolean("desktop_http_cache_pages_purged", false) },
            markDone = { settingsManager.edit().putBoolean("desktop_http_cache_pages_purged", true).apply() },
        )
        // Note that you need to add a ResponseInterceptor to make this 100% active.
        // The server response dictates if and when stuff should be cached.
        // desktop: a file system that does not fail a finished request when Windows refuses to replace a cache file in use (see CacheFileSystem)
        val cache = Cache(
            com.lagradost.desktop.net.CacheFileSystem(),
            okio.Path.Companion.run { canonicalDir.toOkioPath() },
            50L * 1024L * 1024L // 50 MiB
        )
        // desktop: keep warm TLS/HTTP2 connections across TMDB, AniList, and multiple extensions, and avoid 5-per-host queuing on parallel fetches
        val connectionPool = ConnectionPool(24, 5, java.util.concurrent.TimeUnit.MINUTES)
        val dispatcher = Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 16
        }
        val baseTemplate = OkHttpClient.Builder()
            .cache(cache)
            .connectionPool(connectionPool)
            .dispatcher(dispatcher)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        return SharedHttpResources(cache, connectionPool, dispatcher, baseTemplate).also {
            sharedResourcesByDir[key] = it
        }
    }
}

internal fun closeSharedResourcesForTest(cacheDir: File) {
    val key = canonicalCacheDir(cacheDir).path
    val removed = synchronized(sharedResourcesLock) { sharedResourcesByDir.remove(key) } ?: return
    runCatching { removed.connectionPool.evictAll() }
    runCatching { removed.dispatcher.executorService.shutdownNow() }
    runCatching { removed.cache.close() }
}

// Backwards compatible constructor, mark as deprecated later
fun Requests.initClient(context: Context) {
    initClient(context, false)
}

/** Only use ignoreSSL if you know what you are doing*/
fun Requests.initClient(context: Context, ignoreSSL: Boolean = false) {
    val previous = this.baseClient
    val next = buildDefaultClient(context, ignoreSSL)
    this.baseClient = next
    // Evict idle connections when replacing an existing client (e.g. DNS change) without closing
    // the shared Cache or shutting down the shared Dispatcher.
    if (previous !== next) {
        previous.connectionPool.evictAll()
    }
}


// Backwards compatible constructor, mark as deprecated later
fun buildDefaultClient(context: Context): OkHttpClient {
    return buildDefaultClient(context, false)
}

/** Only use ignoreSSL if you know what you are doing*/
fun buildDefaultClient(context: Context, ignoreSSL: Boolean = false): OkHttpClient {
    safe {
        // desktop: avoid allocating redundant Conscrypt providers when already installed
        if (Security.getProvider("Conscrypt") == null) Security.insertProviderAt(Conscrypt.newProvider(), 1)
    }

    val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
    val dns = settingsManager.getInt(context.getString(R.string.dns_key), 0)
    val shared = getOrCreateSharedResources(httpCacheDir(context), settingsManager)
    val baseClient = shared.baseTemplate.newBuilder()
        .apply {
            if (ignoreSSL) {
                ignoreAllSSLErrors()
            } else {
                // desktop: a site that leaves out the link up to a known root works in a browser (which fetches it), not in a JVM
                com.lagradost.desktop.net.AiaTrust.install(this)
            }
        }
        .apply {
            when (dns) {
                1 -> addGoogleDns()
                2 -> addCloudFlareDns()
//                3 -> addOpenDns()
                4 -> addAdGuardDns()
                // 5 was DNS.WATCH, which shut down: a choice of it saved earlier uses the system DNS (every lookup failed)
                6 -> addQuad9Dns()
                7 -> addDnsSbDns()
                8 -> addCanadianShieldDns()
            }
        }
        // desktop: web pages are not written to the disk cache (see net/NoPageCache.kt)
        .addNetworkInterceptor(com.lagradost.desktop.net.NoPageCache)
        // Needs to be build as otherwise the other builders will change this object
        .build()
        // desktop: no IPv6 on this network -> do not try IPv6 addresses first ("Network is unreachable" on every other request);
        // addresses of a host that reset connections are tried last and a quick failure of a GET is repeated (net/ConnectionResilience.kt)
        .let {
            it.newBuilder()
                .dns(com.lagradost.desktop.net.UsableAddresses.wrap(it.dns))
                // the extension sandbox (a Windows AppContainer) stops the whole process when one thread closes a socket that another is still connecting
                // (what the race between two addresses does to the slower one): there one address is tried after the other
                // and a Cloudflare check that refuses a request is passed to the app's browser (see isolate/BrowserFetch.kt)
                .apply { if (System.getProperty("cloudstream.worker") != null) { fastFallback(false); addInterceptor(com.lagradost.desktop.isolate.BrowserFetchInterceptor) } }
                // a Cloudflare pass goes with the User-Agent of the browser that earned it (see net/CloudflarePass.kt). In the sandbox, whose connection Cloudflare
                // refuses even then (measured), a refused request is made by the app instead (inside the browser fallback above, which is then not needed)
                .apply { if (System.getProperty("cloudstream.cfpass") != "off") addInterceptor(if (System.getProperty("cloudstream.worker") != null) com.lagradost.desktop.net.CloudflarePass.sandbox else com.lagradost.desktop.net.CloudflarePass.requests) }
                .eventListenerFactory(com.lagradost.desktop.net.Quarantine.listenerFactory)
                .addInterceptor(com.lagradost.desktop.net.RetryQuickFailures)
                // reads what AniList / MyAnimeList / Simkl / Kitsu answer (an outage, a refused sign-in) for the pages to say so; the answer itself is not changed
                .addInterceptor(com.lagradost.desktop.net.ServiceOutage)
                .build()
        }
    return baseClient
}

private val DEFAULT_HEADERS = mapOf("user-agent" to USER_AGENT)

/**
 * Set headers > Set cookies > Default headers > Default Cookies
 * TODO REMOVE AND REPLACE WITH NICEHTTP
 */
fun getHeaders(
    headers: Map<String, String>,
    cookie: Map<String, String>
): Headers {
    val cookieMap =
        if (cookie.isNotEmpty()) mapOf(
            "Cookie" to cookie.entries.joinToString(" ") {
                "${it.key}=${it.value};"
            }) else mapOf()
    val tempHeaders = (DEFAULT_HEADERS + headers + cookieMap)
    return tempHeaders.toHeaders()
}