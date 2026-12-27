package com.lagradost.desktop.net

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Whether this PC reaches the internet at all. With no connection every extension fails at once, and the pages said what they say when one
 * extension has nothing ("Nothing to show from X yet", "No results, check the spelling", "the site did not accept the connection"): the person
 * looked for the fault in the wrong place. Pages that show an empty or failed state ask [check] and say "No internet connection" instead.
 *
 * The check asks two well-known addresses with the app's own client (its DNS and proxy settings): offline only when neither answers at all. An
 * answer of any kind, an error page too, means the internet is there. While offline it looks again every few seconds, so the pages can carry on
 * by themselves when the connection is back ([offline] is a state: what reads it is redrawn).
 */
object Online {
    var offline by mutableStateOf(false)
        private set

    private const val FRESH_MS = 10_000L
    private val checkLock = Mutex()
    private data class Check(val base: OkHttpClient, val client: OkHttpClient, val at: Long, val reachable: Boolean)
    @Volatile private var lastCheck: Check? = null
    private val probes = listOf("https://www.gstatic.com/generate_204", "https://cloudflare.com/cdn-cgi/trace")

    private suspend fun probe(http: OkHttpClient, url: String): Boolean = suspendCancellableCoroutine { cont ->
        val call = http.newCall(Request.Builder().url(url).head().build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(false)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (cont.isActive) cont.resume(true)
                }
            }
        })
    }

    /** True when the internet answers (a recent answer is reused for a few seconds) */
    suspend fun check(force: Boolean = false): Boolean {
        val previous = lastCheck
        return checkLock.withLock {
            val base = com.lagradost.cloudstream3.app.baseClient
            val cached = lastCheck?.takeIf { it.base === base }
            // Empty sections can mount together. Share a completed check, including concurrent retries,
            // but never reuse a result across a change of DNS or proxy client.
            if (cached != null && (!force || cached !== previous) &&
                System.currentTimeMillis() - cached.at in 0L until FRESH_MS
            ) return@withLock cached.reachable
            val http = cached?.client ?: base.newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS)
                .cache(null).build()
            val reached = checkProbes(http)
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.Main) {
                if (base === com.lagradost.cloudstream3.app.baseClient) {
                    lastCheck = Check(base, http, System.currentTimeMillis(), reached)
                    offline = !reached
                }
            }
            if ((cached?.reachable ?: true) != reached) android.util.Log.i("Online", if (reached) "the internet answers again" else "no internet connection")
            reached
        }
    }

    private suspend fun checkProbes(http: OkHttpClient): Boolean =
        withContext(Dispatchers.IO) {
            val result = CompletableDeferred<Boolean>()
            val remaining = AtomicInteger(probes.size)
            val jobs = probes.map { url ->
                launch {
                    if (probe(http, url)) result.complete(true)
                    else if (remaining.decrementAndGet() == 0) result.complete(false)
                }
            }
            try {
                result.await()
            } finally {
                jobs.forEach { it.cancel() }
            }
        }

    internal fun resetForTest() {
        lastCheck = null
        offline = false
    }

    /**
     * For a page in an empty or failed state: checks now, and while there is no connection checks again every few seconds. [whenBack] runs once
     * when the connection returns (a page loads itself again).
     */
    @Composable
    fun Watch(whenBack: () -> Unit = {}) {
        val currentWhenBack by rememberUpdatedState(whenBack)
        LaunchedEffect(Unit) {
            if (check()) return@LaunchedEffect
            while (true) {
                delay(4_000)
                if (check(force = true)) { currentWhenBack(); return@LaunchedEffect }
            }
        }
    }

    const val TITLE = "No internet connection"
    const val TEXT = "This PC is not connected to the internet. Check the network; the page loads again by itself when the connection is back."
}
