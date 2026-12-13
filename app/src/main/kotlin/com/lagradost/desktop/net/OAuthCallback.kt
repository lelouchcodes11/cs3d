package com.lagradost.desktop.net

import android.util.Log
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.awt.EventQueue
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Where the browser comes back to after "Authorise" on AniList / MyAnimeList / Simkl: a page of the app itself on
 * `http://localhost:52526/<service>`. The old way, a `cloudstreamapp://` link that the browser hands to Windows and Windows to a second
 * copy of the app, depends on the browser asking, the registry entry, the second copy reaching the first and the window coming forward,
 * and for the user it simply looked like "nothing happens". Here the browser opens an ordinary address, the page reads the code or token
 * out of the address (AniList puts it after the `#`, which a server never sees, hence a little script) and posts it back to this server,
 * and the same login code as for the old link takes over. The `cloudstreamapp://` link keeps working for clients registered that way.
 */
object OAuthCallback {
    private const val TAG = "OAuthCallback"
    const val PORT = 52526
    private const val WINDOW_MS = 15 * 60_000L
    private const val NONCE_HEADER = "X-OAuth-Nonce"

    /** The redirect address to register for [identifier] ("anilistlogin", "mallogin", "simkl") */
    fun redirectUrl(identifier: String) = "http://localhost:$PORT/$identifier"

    private val secureRandom = SecureRandom()
    @Volatile internal var clock: () -> Long = System::currentTimeMillis
    @Volatile internal var windowMs: Long = WINDOW_MS
    @Volatile internal var postConsumeShutdownDelayMs: Long = 2_000L
    @Volatile private var servers: List<HttpServer> = emptyList()
    @Volatile private var armedUntil = 0L
    @Volatile private var activeNonce: String? = null
    @Volatile private var onLink: ((String) -> Unit)? = null
    private var generation = 0L
    private var expiryTask: ScheduledFuture<*>? = null
    private var shutdownTask: ScheduledFuture<*>? = null

    private val lifecycleScheduler: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "oauth-callback-lifecycle").apply { isDaemon = true }
        }
    }

    internal fun isListening(): Boolean = servers.isNotEmpty()

    private fun cancelLifecycleTasksLocked() {
        expiryTask?.cancel(false)
        expiryTask = null
        shutdownTask?.cancel(false)
        shutdownTask = null
    }

    private fun scheduleIdleShutdown(expectedGeneration: Long, delayMs: Long) {
        synchronized(this) {
            if (expectedGeneration != generation) return
            shutdownTask?.cancel(false)
            val safeDelay = delayMs.coerceAtLeast(0L)
            shutdownTask = lifecycleScheduler.schedule({
                stopIfIdle(expectedGeneration)
            }, safeDelay, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    private fun stopIfIdle(expectedGeneration: Long) {
        if (expectedGeneration != generation) return
        if (isArmedLocked()) return
        stop()
    }

    /** Stops the loopback HTTP servers and releases their sockets. */
    @Synchronized
    fun stop() {
        cancelLifecycleTasksLocked()
        val running = servers
        servers = emptyList()
        for (server in running) {
            runCatching { server.stop(0) }
        }
        if (running.isNotEmpty()) {
            Log.i(TAG, "stopped loopback listener on localhost:$PORT")
        }
    }

    private val executor by lazy {
        com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
            maxThreads = 4,
            name = "oauth-callback",
            queueCapacity = 64,
        )
    }

    /** Starts the loopback HTTP server if not already running */
    @Synchronized
    fun start(): Boolean {
        generation++
        cancelLifecycleTasksLocked()
        if (servers.isNotEmpty()) return true
        val started = ArrayList<HttpServer>()
        for (host in listOf("127.0.0.1", "::1")) {
            try {
                val server = HttpServer.create(InetSocketAddress(InetAddress.getByName(host), PORT), 0)
                server.createContext("/") { ex -> runCatching { handle(ex) }.onFailure { Log.w(TAG, "request failed: $it"); runCatching { ex.close() } } }
                server.executor = executor
                server.start()
                started += server
            } catch (t: Throwable) {
                // ::1 is not there on every machine; only a failure of both is a problem
                Log.i(TAG, "no listener on $host:$PORT: $t")
            }
        }
        servers = started
        if (started.isEmpty()) Log.w(TAG, "port $PORT is taken: the sign-in cannot come back to the app through the browser address") else Log.i(TAG, "listening on localhost:$PORT")
        return started.isNotEmpty()
    }

    /**
     * A sign-in is about to start: the callback page is accepted for the next 15 minutes and what it reports goes to [handler]
     * as a `cloudstreamapp://<service>/#...` style link. Returns false when the port could not be taken.
     */
    @Synchronized
    fun arm(handler: (String) -> Unit): Boolean {
        start()
        if (servers.isEmpty()) return false
        val currentGen = ++generation
        cancelLifecycleTasksLocked()
        onLink = handler
        val activeWindowMs = windowMs.coerceAtLeast(1L)
        armedUntil = clock() + activeWindowMs
        activeNonce = null
        expiryTask = lifecycleScheduler.schedule({
            onWindowExpired(currentGen)
        }, activeWindowMs, TimeUnit.MILLISECONDS)
        return true
    }

    @Synchronized
    private fun onWindowExpired(expectedGeneration: Long) {
        if (expectedGeneration != generation) return
        if (!isArmedLocked()) {
            stop()
            return
        }
        val remaining = armedUntil - clock()
        if (remaining <= 0L) {
            disarm()
            stop()
        } else {
            expiryTask = lifecycleScheduler.schedule({
                onWindowExpired(expectedGeneration)
            }, remaining, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    internal fun disarm() {
        generation++
        cancelLifecycleTasksLocked()
        armedUntil = 0L
        activeNonce = null
        onLink = null
    }

    private val allowedHosts = setOf(
        "localhost:$PORT",
        "127.0.0.1:$PORT",
        "[::1]:$PORT",
    )
    private val allowedOrigins = setOf(
        "http://localhost:$PORT",
        "http://127.0.0.1:$PORT",
        "http://[::1]:$PORT",
    )
    private val knownServices = setOf("anilistlogin", "mallogin", "simkl")

    internal fun isAllowedHost(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return false
        return hostHeader.trim().lowercase() in allowedHosts
    }

    internal fun isAllowedOrigin(originHeader: String?): Boolean {
        if (originHeader.isNullOrBlank()) return false
        val normalized = originHeader.trim().lowercase()
        if (normalized == "null") return false
        return normalized in allowedOrigins
    }

    @Synchronized
    private fun isArmedLocked(now: Long = clock()): Boolean {
        if (armedUntil == 0L || now > armedUntil) {
            armedUntil = 0L
            activeNonce = null
            onLink = null
            return false
        }
        return true
    }

    @Synchronized
    private fun issueNonceIfArmed(): String? {
        if (!isArmedLocked()) return null
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        activeNonce = nonce
        return nonce
    }

    private sealed class ConsumeResult {
        data object NotArmed : ConsumeResult()
        data object InvalidNonce : ConsumeResult()
        class Authorized(val handler: (String) -> Unit, val generation: Long) : ConsumeResult()
    }

    @Synchronized
    private fun consumeArmedHandler(providedNonce: String?): ConsumeResult {
        if (!isArmedLocked()) return ConsumeResult.NotArmed
        val expected = activeNonce
        if (expected.isNullOrBlank() || providedNonce.isNullOrBlank()) {
            return ConsumeResult.InvalidNonce
        }
        val expectedBytes = expected.toByteArray(Charsets.UTF_8)
        val providedBytes = providedNonce.toByteArray(Charsets.UTF_8)
        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            return ConsumeResult.InvalidNonce
        }
        val handler = onLink
        val currentGen = generation
        armedUntil = 0L
        activeNonce = null
        onLink = null
        return if (handler != null) ConsumeResult.Authorized(handler, currentGen) else ConsumeResult.NotArmed
    }

    private fun handle(ex: HttpExchange) {
        val host = ex.requestHeaders.getFirst("Host")
        // a page of another site (DNS rebinding) is not talking to us
        if (!isAllowedHost(host)) return reply(ex, 421, "text/plain", "wrong host")
        val path = ex.requestURI.path.trim('/')
        if (ex.requestMethod == "POST" && path == "_cb") {
            val origin = ex.requestHeaders.getFirst("Origin")
            if (!isAllowedOrigin(origin)) {
                return reply(ex, 403, "text/plain", "foreign origin")
            }
            val body = ex.requestBody.readNBytes(16_384).toString(Charsets.UTF_8)
            val (id, search, hash) = body.split("\n").let { Triple(it.getOrElse(0) { "" }.trim(), it.getOrElse(1) { "" }.trim(), it.getOrElse(2) { "" }.trim()) }
            if (id !in knownServices && !id.matches(Regex("[a-z]{3,20}"))) return reply(ex, 400, "text/plain", "bad service")

            val providedNonce = ex.requestHeaders.getFirst(NONCE_HEADER)?.trim()
            val authorized = when (val result = consumeArmedHandler(providedNonce)) {
                ConsumeResult.NotArmed -> return reply(ex, 409, "text/plain", "no sign-in is waiting")
                ConsumeResult.InvalidNonce -> return reply(ex, 403, "text/plain", "invalid nonce")
                is ConsumeResult.Authorized -> result
            }
            val handler = authorized.handler

            // the shape of the redirect url handled by handleAppIntentUrl:
            // keeps the loopback http address intact so token exchange redirect_uri matches
            val cleanSearch = if (search.isNotBlank() && !search.startsWith("?")) "?$search" else search
            val cleanHash = if (hash.isNotBlank() && !hash.startsWith("#")) "#$hash" else hash
            val link = when {
                cleanSearch.isNotBlank() && cleanHash.isNotBlank() ->
                    "http://localhost:$PORT/$id$cleanSearch&${cleanHash.removePrefix("#")}"
                cleanHash.isNotBlank() -> "http://localhost:$PORT/$id$cleanHash"
                else -> "http://localhost:$PORT/$id$cleanSearch"
            }
            EventQueue.invokeLater { handler.invoke(link) }
            reply(ex, 200, "text/plain", "ok")
            scheduleIdleShutdown(authorized.generation, postConsumeShutdownDelayMs)
            return
        }
        if (ex.requestMethod == "GET" && (path in knownServices || path.matches(Regex("[a-z]{3,20}")))) {
            val nonce = issueNonceIfArmed()
                ?: return reply(ex, 409, "text/html; charset=utf-8", NOT_ARMED_PAGE)
            return reply(ex, 200, "text/html; charset=utf-8", renderPage(nonce))
        }
        reply(ex, 404, "text/plain", "not found")
    }

    private fun reply(ex: HttpExchange, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", type)
        ex.responseHeaders.add("Cache-Control", "no-store")
        ex.responseHeaders.add("Referrer-Policy", "no-referrer")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private val NOT_ARMED_PAGE = """
        <!doctype html><html><head><meta charset="utf-8"><title>CloudStream</title><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#111114;color:#f2f2f4;font:16px Segoe UI,system-ui,sans-serif}
        main{max-width:420px;padding:32px;text-align:center}h1{font-size:22px;margin:0 0 8px}p{color:#a8a8b3;margin:0;line-height:1.5}</style></head>
        <body><main><h1 id="t">Sign-in issue</h1><p id="m">Start it again from CloudStream: Settings, Accounts &amp; security.</p></main></body></html>
    """.trimIndent()

    private fun renderPage(nonce: String): String = """
        <!doctype html><html><head><meta charset="utf-8"><title>CloudStream</title><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#111114;color:#f2f2f4;font:16px Segoe UI,system-ui,sans-serif}
        main{max-width:420px;padding:32px;text-align:center}h1{font-size:22px;margin:0 0 8px}p{color:#a8a8b3;margin:0;line-height:1.5}</style></head>
        <body><main><h1 id="t">Signing you in…</h1><p id="m">Sending the answer to CloudStream.</p></main>
        <script>
        (function () {
          var id = location.pathname.replace(/^\/+/, "").split("/")[0];
          function show(t, m) { document.getElementById("t").textContent = t; document.getElementById("m").textContent = m; }
          var bodyData = id + "\n" + location.search + "\n" + location.hash;
          var appLink = "cloudstreamapp://" + id + (location.hash ? "/" + location.hash : location.search);
          fetch("/_cb", { method: "POST", headers: { "Content-Type": "text/plain", "$NONCE_HEADER": "$nonce" }, body: bodyData })
            .then(function (r) {
              if (r.ok) {
                try { history.replaceState(null, "", "/" + id); } catch (e) {}
                show("You are signed in", "You can close this tab and return to CloudStream.");
              } else {
                show("Sign-in issue", "Start it again from CloudStream: Settings, Accounts & security.");
              }
            })
            .catch(function () {
              try {
                window.location.href = appLink;
                show("Redirecting to app…", "If CloudStream does not open, start the sign-in again from Settings.");
              } catch (e) {
                show("CloudStream did not answer", "Is CloudStream still open? Start the sign-in again from Settings, Accounts & security.");
              }
            });
        })();
        </script></body></html>
    """.trimIndent()
}
