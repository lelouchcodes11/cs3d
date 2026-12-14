package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Two programs that talk over a pair of pipes: one JSON message per line. A message is a request (`q`: an operation and a body that the other side
 * answers), a response (`r`, with the same number) or an event (`e`: something that belongs to a request that is still open, e.g. one link of
 * `loadLinks`). Requests go both ways: the app asks the sandbox to search, the sandbox asks the app to open a hidden browser.
 *
 * What comes from the sandbox is data of an untrusted program: lines are bounded, and every operation the app serves is checked by its handler.
 */
class RpcPeer(
    private val label: String,
    private val input: InputStream,
    private val output: OutputStream,
    private val maxLine: Int = 32 * 1024 * 1024,
    private val serve: suspend (Incoming) -> JsonNode?,
) {
    /** A request the other side made; [emit] sends an event that belongs to it */
    inner class Incoming(val id: Long, val op: String, val body: JsonNode) {
        fun emit(op: String, body: Any?) = send("e", id, op, body = body)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ids = AtomicLong()
    private val pending = ConcurrentHashMap<Long, Call>()
    private val running = ConcurrentHashMap<Long, kotlinx.coroutines.Job>()
    private val remoteCancelled: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val closed = AtomicBoolean()
    private val writeLock = Any()

    // the events of a call run in order on a thread of their own, and its answer after them: run on the pipe's reader, an event handler that asked the
    // other side something (extension code: a toast, another browser page) stopped all reading, its own answer included, until the time limit
    private class Call(val done: CompletableDeferred<JsonNode>, val onEvent: ((String, JsonNode) -> Unit)?) {
        val queue: SerialQueue? = if (onEvent != null) SerialQueue() else null
    }

    private class SerialQueue {
        private val tasks = java.util.ArrayDeque<Runnable>()
        private var running = false
        fun execute(task: Runnable) {
            synchronized(this) { tasks.add(task); if (running) return; running = true }
            eventPool.execute { drain() }
        }
        private fun drain() {
            while (true) {
                val next = synchronized(this) { tasks.poll() ?: run { running = false; null } } ?: return
                runCatching { next.run() }
            }
        }
    }

    companion object {
        private val eventPool = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
            maxThreads = 8,
            name = "rpc-events",
            queueCapacity = 256,
        )
    }

    val isClosed: Boolean get() = closed.get()

    internal fun activeCallCount(): Int = pending.size + running.size

    /** Told once when the pipe ends (the other program ended or sent something that is not a message) */
    @Volatile var onClosed: ((String) -> Unit)? = null

    fun start() {
        Thread({ readLoop() }, "rpc-$label").apply { isDaemon = true }.start()
    }

    /** Only split messages need storage beyond the pipe's read buffer. Parsing consumes the bytes synchronously. */
    private class PartialLine(initialSize: Int = 8192) : ByteArrayOutputStream(initialSize) {
        val bytes: ByteArray get() = buf
    }

    private fun readLoop() {
        var reason = "the other side closed the pipe"
        try {
            var partial = PartialLine()
            val chunk = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                var from = 0
                for (i in 0 until n) {
                    if (chunk[i] != '\n'.code.toByte()) continue
                    val length = i - from
                    require(length <= maxLine - partial.size()) { "a message is longer than $maxLine bytes" }
                    if (partial.size() == 0) {
                        handleLine(chunk, from, length)
                    } else {
                        partial.write(chunk, from, length)
                        handleLine(partial.bytes, 0, partial.size())
                        // Keep buffer up to 2 MB so 1 MB video chunks reuse it without 16x reallocation; shrink larger browser payloads.
                        if (partial.bytes.size > 2 * 1024 * 1024) partial = PartialLine() else partial.reset()
                    }
                    from = i + 1
                }
                require(n - from <= maxLine - partial.size()) { "a message is longer than $maxLine bytes" }
                if (from < n) partial.write(chunk, from, n - from)
            }
        } catch (t: Throwable) {
            reason = t.toString()
        }
        close(reason)
    }

    private fun handleLine(bytes: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        val node = runCatching { mapper.readTree(bytes, offset, length) }.getOrNull() as? ObjectNode ?: return
        val kind = node.get("k")?.asText() ?: return
        val id = node.get("i")?.asLong() ?: return
        when (kind) {
            "q" -> {
                val incoming = Incoming(id, node.get("o")?.asText() ?: "", node.get("b") ?: JsonNodeFactory.instance.nullNode())
                val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    try {
                        val result = serve(incoming)
                        send("r", id, null, ok = true, body = result)
                    } catch (t: kotlinx.coroutines.CancellationException) {
                        if (!closed.get() && id !in remoteCancelled) {
                            send("r", id, null, ok = false, error = (t.message ?: t.javaClass.simpleName).take(500), failure = t)
                        }
                        throw t
                    } catch (t: Throwable) {
                        send("r", id, null, ok = false, error = (t.message ?: t.javaClass.simpleName).take(500), failure = t)
                    }
                }
                running[id] = job
                job.invokeOnCompletion {
                    running.remove(id)
                    remoteCancelled.remove(id)
                }
                job.start()
            }
            // the other side no longer waits for this request (its caller was cancelled or ran out of time)
            "x" -> {
                running[id]?.let { job ->
                    remoteCancelled.add(id)
                    job.cancel()
                    if (job.isCompleted) remoteCancelled.remove(id)
                }
            }
            "r" -> pending.remove(id)?.let { call ->
                val finish = Runnable {
                    if (node.get("ok")?.asBoolean() == true) call.done.complete(node.get("b") ?: JsonNodeFactory.instance.nullNode())
                    else call.done.completeExceptionally(remoteFailure(node))
                }
                call.queue?.execute(finish) ?: finish.run()
            }
            "e" -> pending[id]?.let { call ->
                val handler = call.onEvent ?: return
                call.queue?.execute {
                    runCatching { handler(node.get("o")?.asText() ?: "", node.get("b") ?: JsonNodeFactory.instance.nullNode()) }
                        .onFailure { Log.w("RpcPeer", "$label: event handler failed: $it") }
                }
            }
        }
    }

    /**
     * What the app needs to treat a failure of an extension in the sandbox as it treats one in the app (the error of a search page: "This operation is not implemented",
     * "Error loading, try again later", the line of the extension that failed): the kind of failure and the lines of its stack that name a file, not the pipe's own frames
     */
    private fun describe(t: Throwable, generator: com.fasterxml.jackson.core.JsonGenerator) {
        val kind = when (t) {
            is NotImplementedError -> "nie"
            is com.lagradost.cloudstream3.ErrorLoadingException -> "ele"
            is NullPointerException -> "npe"
            else -> null
        }
        if (kind != null) generator.writeStringField("c", kind)
        val frames = t.stackTrace.asSequence()
            .filter { it.fileName != null && it.lineNumber > 0 && !it.className.startsWith("java.") && !it.className.startsWith("jdk.") && !it.className.startsWith("kotlin") }
            .take(12).map { it.fileName + ":" + it.lineNumber }.toList()
        if (frames.isNotEmpty()) {
            generator.writeArrayFieldStart("s")
            for (frame in frames) generator.writeString(frame)
            generator.writeEndArray()
        }
    }

    private fun remoteFailure(node: JsonNode): Throwable {
        val message = node.get("m")?.asText() ?: "failed"
        val failure: Throwable = when (node.get("c")?.asText()) {
            "nie" -> NotImplementedError(message)
            "ele" -> com.lagradost.cloudstream3.ErrorLoadingException(message)
            "npe" -> NullPointerException(message)
            else -> IllegalStateException(message)
        }
        val frames = node.get("s")?.takeIf { it.isArray }?.mapNotNull { f ->
            val text = f.asText()
            val at = text.lastIndexOf(':')
            val line = if (at > 0) text.substring(at + 1).toIntOrNull() else null
            if (line != null) StackTraceElement("sandbox", "frame", text.substring(0, at).take(120), line) else null
        }.orEmpty()
        // the frames of the extension, as they were in the sandbox, so the message names the same lines as it does in the app
        if (frames.isNotEmpty()) failure.stackTrace = frames.toTypedArray()
        return failure
    }

    private fun send(kind: String, id: Long, op: String?, ok: Boolean? = null, error: String? = null, body: Any? = null, failure: Throwable? = null) {
        if (closed.get()) return
        // Stream envelope directly via JsonGenerator (avoids per-message ObjectNode + valueToTree copies)
        // and size the buffer upfront when carrying binary video chunks so it does not resize 13x.
        val binaryLen = (body as? ObjectNode)?.get("data")?.takeIf { it.isBinary }?.binaryValue()?.size ?: 0
        val initialCap = if (binaryLen > 0) ((binaryLen * 4) / 3) + 128 else if (body != null) 1024 else 128
        val line = ByteArrayOutputStream(initialCap)
        mapper.factory.createGenerator(line).use { generator ->
            generator.writeStartObject()
            generator.writeStringField("k", kind)
            generator.writeNumberField("i", id)
            if (op != null) generator.writeStringField("o", op)
            if (ok != null) generator.writeBooleanField("ok", ok)
            if (error != null) generator.writeStringField("m", error)
            if (failure != null) describe(failure, generator)
            if (body != null) {
                generator.writeFieldName("b")
                mapper.writeValue(generator, body)
            }
            generator.writeEndObject()
            generator.writeRaw('\n')
        }
        try {
            synchronized(writeLock) { line.writeTo(output); output.flush() }
        } catch (t: Throwable) {
            close("write failed: $t")
        }
    }

    /** Asks the other side to do [op]; [onEvent] gets the events that belong to this request. Throws when it fails, ends or takes longer than [timeoutMs]. */
    suspend fun call(op: String, body: Any? = null, timeoutMs: Long = 60_000, onEvent: ((String, JsonNode) -> Unit)? = null): JsonNode {
        if (closed.get()) throw IllegalStateException("the sandbox is not running")
        val id = ids.incrementAndGet()
        val call = Call(CompletableDeferred(), onEvent)
        pending[id] = call
        // closed between the check above and now: nothing would ever answer, and the caller waited its whole time limit (up to 5 minutes of "loading")
        // with a time-out instead of the error that makes the host start the sandbox again
        if (closed.get()) { pending.remove(id); throw IllegalStateException("the sandbox is not running") }
        send("q", id, op, body = body)
        try {
            return withTimeout(timeoutMs) { call.done.await() }
        } catch (t: kotlinx.coroutines.CancellationException) {
            send("x", id, null)
            throw t
        } finally {
            pending.remove(id)
        }
    }

    fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        pending.values.forEach { it.done.completeExceptionally(IllegalStateException("the sandbox ended: $reason")) }
        pending.clear()
        runCatching { input.close() }
        runCatching { output.close() }
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        onClosed?.invoke(reason)
    }
}
