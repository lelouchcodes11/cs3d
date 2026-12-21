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
import java.io.IOException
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
            // Has to be the first interceptor, to see what the ones added after it throw, like an
            // extension's own. OkHttp passes an IOException on to the caller, but throws anything
            // else again on its own thread, where nothing can catch it and the app crashes.
            .addInterceptor { chain ->
                try {
                    chain.proceed(chain.request())
                } catch (e: IOException) {
                    throw e
                } catch (t: Throwable) {
                    throw IOException(t)
                }
            }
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

// desktop: cache DnsOverHttps resolvers per (dnsId, ignoreSSL) so app, insecureApp, and Coil build one OkHttpClient instead of 2-3 each.
private val cachedDohResolvers = java.util.concurrent.ConcurrentHashMap<Pair<Int, Boolean>, okhttp3.Dns>()

private fun resolveDesktopDns(dns: Int, ignoreSSL: Boolean, baseTemplate: OkHttpClient): okhttp3.Dns {
    if (dns !in intArrayOf(1, 2, 4, 6, 7, 8)) return okhttp3.Dns.SYSTEM
    return cachedDohResolvers.computeIfAbsent(dns to ignoreSSL) {
        val dohBase = baseTemplate.newBuilder().apply {
            if (ignoreSSL) ignoreAllSSLErrors() else com.lagradost.desktop.net.AiaTrust.install(this)
        }.build()
        when (dns) {
            1 -> createGenericDns(dohBase, "https://dns.google/dns-query", listOf("8.8.4.4", "8.8.8.8"))
            2 -> createGenericDns(dohBase, "https://cloudflare-dns.com/dns-query", listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001"))
            4 -> createGenericDns(dohBase, "https://dns.adguard.com/dns-query", listOf("94.140.14.140", "94.140.14.141"))
            6 -> createGenericDns(dohBase, "https://dns.quad9.net/dns-query", listOf("9.9.9.9", "149.112.112.112"))
            7 -> createGenericDns(dohBase, "https://doh.dns.sb/dns-query", listOf("185.222.222.222", "45.11.45.11", "2a09::", "2a11::"))
            8 -> createGenericDns(dohBase, "https://private.canadianshield.cira.ca/dns-query", listOf("149.112.121.10", "149.112.122.10", "2620:10A:80BB::10", "2620:10A:80BC::10"))
            else -> okhttp3.Dns.SYSTEM
        }
    }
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
    val resolvedDns = resolveDesktopDns(dns, ignoreSSL, shared.baseTemplate)
    return shared.baseTemplate.newBuilder()
        .apply {
            if (ignoreSSL) {
                ignoreAllSSLErrors()
            } else {
                // desktop: a site that leaves out the link up to a known root works in a browser (which fetches it), not in a JVM
                com.lagradost.desktop.net.AiaTrust.install(this)
            }
        }
        // desktop: web pages are not written to the disk cache (see net/NoPageCache.kt)
        .addNetworkInterceptor(com.lagradost.desktop.net.NoPageCache)
        // desktop: no IPv6 on this network -> do not try IPv6 addresses first ("Network is unreachable" on every other request);
        // addresses of a host that reset connections are tried last and a quick failure of a GET is repeated (net/ConnectionResilience.kt)
        .dns(com.lagradost.desktop.net.UsableAddresses.wrap(resolvedDns))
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