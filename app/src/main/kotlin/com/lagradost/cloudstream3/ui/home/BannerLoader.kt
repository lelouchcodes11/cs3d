package com.lagradost.cloudstream3.ui.home

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/**
 * Reveal the first working title immediately. Append the rest in a single update,
 * keeping the first slide pinned so late replies cannot change what Play opens.
 */
internal suspend fun <T : Any> collectBanner(
    count: Int,
    softMs: Long = 5_000,
    hardMs: Long = 15_000,
    alreadyShown: T? = null,
    load: suspend (Int) -> T?,
    publish: (List<T>, complete: Boolean) -> Unit,
) = coroutineScope {
    val start = TimeSource.Monotonic.markNow()
    val replies = Channel<Pair<Int, T?>>(count)
    // The first row may have already supplied a playable title. Keep its slot
    // without loading it again or publishing another single-title update.
    val offset = if (alreadyShown == null) 0 else 1
    val jobs = (offset until count).map { i ->
        launch(Dispatchers.IO) {
            val result = try {
                load(i)
            } catch (e: CancellationException) {
                ensureActive()
                null
            } catch (_: Exception) {
                null
            }
            replies.trySend(i to result)
        }
    }
    val loaded = mutableMapOf<Int, T>()
    if (alreadyShown != null) loaded[0] = alreadyShown
    var first: Int? = if (alreadyShown == null) null else 0
    try {
        for (received in offset until count) {
            val deadline = if (loaded.size >= 3) minOf(softMs, hardMs) else hardMs
            val remaining = deadline - start.elapsedNow().inWholeMilliseconds
            val (index, title) = withTimeoutOrNull(remaining) { replies.receive() } ?: break
            if (title == null) continue
            loaded[index] = title
            if (first == null) {
                first = index
                if (received + 1 < count) publish(listOf(title), false)
            }
        }
        ensureActive()
        val ordered = buildList {
            first?.let { add(loaded.getValue(it)) }
            for (i in 0 until count) if (i != first) loaded[i]?.let { add(it) }
        }
        publish(ordered, true)
    } finally {
        jobs.forEach { it.cancel() }
        replies.cancel()
    }
}
