package com.lagradost.desktop.isolate

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.throwAbleToResource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A failure of an extension in the sandbox reaches the app as the same kind of failure, so the app words it as it words one of an extension in the app */
class RpcPeerTest {
    private val peers = mutableListOf<RpcPeer>()

    private class RecordingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        val frames = CopyOnWriteArrayList<String>()
        val writesAfterClose = AtomicInteger()
        private val closed = AtomicBoolean()
        private val lineBuffer = ByteArrayOutputStream()

        @Synchronized
        override fun write(b: Int) {
            if (closed.get()) writesAfterClose.incrementAndGet()
            if (b == '\n'.code) {
                frames += lineBuffer.toString(Charsets.UTF_8)
                lineBuffer.reset()
            } else {
                lineBuffer.write(b)
            }
            out.write(b)
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed.get()) writesAfterClose.incrementAndGet()
            for (i in off until off + len) {
                val byte = b[i]
                if (byte == '\n'.code.toByte()) {
                    frames += lineBuffer.toString(Charsets.UTF_8)
                    lineBuffer.reset()
                } else {
                    lineBuffer.write(byte.toInt())
                }
            }
            out.write(b, off, len)
        }

        override fun close() {
            closed.set(true)
            super.close()
        }
    }

    private data class PairPeers(
        val caller: RpcPeer,
        val server: RpcPeer,
        val serverOut: RecordingOutputStream,
    )

    private fun connectPair(serve: suspend (RpcPeer.Incoming) -> JsonNode?): PairPeers {
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, 1 shl 16)
        val toCaller = PipedOutputStream()
        val callerIn = PipedInputStream(toCaller, 1 shl 16)
        val recordedToCaller = RecordingOutputStream(toCaller)
        val caller = RpcPeer("caller", callerIn, toServer) { null }
        val server = RpcPeer("server", serverIn, recordedToCaller, serve = serve)
        peers += caller; peers += server
        caller.start(); server.start()
        return PairPeers(caller, server, recordedToCaller)
    }

    private fun connect(serve: suspend (RpcPeer.Incoming) -> JsonNode?): RpcPeer = connectPair(serve).caller

    @AfterTest
    fun tearDown() = peers.forEach { it.close("test over") }

    @Test
    fun splitUnicodeFramesRoundTripAndDoNotCorruptFollowingEvents() = runBlocking {
        val text = "東京🎬\n".repeat(60_000)
        val caller = connect { incoming ->
            incoming.emit("title", incoming.body)
            incoming.emit("next", "é")
            incoming.body
        }
        val events = mutableListOf<String>()
        val reply = caller.call("echo", text, 10_000) { _, body -> events += body.asText() }
        assertEquals(listOf(text, "é"), events)
        assertEquals(text, reply.asText())
        assertEquals("short", caller.call("echo", "short", 10_000).asText())
    }

    @Test
    fun rejectsOversizeLineEvenWhenNewlineIsInTheSameRead() = runBlocking {
        val closed = CompletableDeferred<String>()
        val payload = """{"k":"q","i":1,"o":"echo"}""" + "\n"
        val rpc = RpcPeer("limit", payload.byteInputStream(), ByteArrayOutputStream(), maxLine = 20) {
            error("Oversized request reached handler")
        }
        peers += rpc
        rpc.onClosed = { closed.complete(it) }
        rpc.start()
        assertTrue(withTimeout(5_000) { closed.await() }.contains("longer than 20"))
    }

    @Test
    fun aNotImplementedExtensionFailsAsOneInTheApp() = runBlocking {
        val caller = connect { throw NotImplementedError("An operation is not implemented.") }
        val failure = assertFailsWith<NotImplementedError> { caller.call("search", null, 10_000) }
        val resource = throwAbleToResource<Unit>(failure)
        assertTrue(resource is Resource.Failure)
        assertEquals("This operation is not implemented.", resource.errorString)
    }

    @Test
    fun anErrorTheExtensionNamesStaysARetryableOne() = runBlocking {
        val caller = connect { throw ErrorLoadingException("The site is down") }
        val failure = assertFailsWith<ErrorLoadingException> { caller.call("load", null, 10_000) }
        val resource = throwAbleToResource<Unit>(failure)
        assertTrue(resource is Resource.Failure)
        assertTrue(resource.isNetworkError, "the app offers to try again")
        assertEquals("The site is down", resource.errorString)
    }

    @Test
    fun aNullPointerNamesTheLineOfTheExtension() = runBlocking {
        val caller = connect {
            val npe = NullPointerException("x")
            npe.stackTrace = arrayOf(StackTraceElement("com.example.ExampleProvider", "search", "ExampleProvider.kt", 42))
            throw npe
        }
        val failure = assertFailsWith<NullPointerException> { caller.call("search", null, 10_000) }
        val resource = throwAbleToResource<Unit>(failure)
        assertTrue(resource is Resource.Failure)
        assertTrue(resource.errorString.contains("ExampleProvider.kt 42") || resource.errorString.contains("ExampleProvider.kt:42"), "the message names the line: ${resource.errorString}")
    }

    @Test
    fun anyOtherFailureStaysAPlainOne() = runBlocking {
        val caller = connect { throw IllegalArgumentException("bad input") }
        val failure = assertFailsWith<IllegalStateException> { caller.call("search", null, 10_000) }
        assertEquals("bad input", failure.message)
    }

    @Test
    fun localHandlerTimeoutFailsCallerImmediately() = runBlocking {
        val caller = connect {
            withTimeout(50) {
                delay(5_000)
                null
            }
        }
        val startNanos = System.nanoTime()
        val failure = assertFailsWith<IllegalStateException> { caller.call("op", null, 10_000) }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
        assertTrue(elapsedMs < 1_000, "expected fast failure on local timeout, took ${elapsedMs}ms")
        assertTrue(!failure.message.isNullOrBlank(), "expected non-blank failure message")
    }

    @Test
    fun localHandlerJobCancellationFailsCallerImmediately() = runBlocking {
        val caller = connect {
            currentCoroutineContext()[Job]?.cancel()
            awaitCancellation()
        }
        val startNanos = System.nanoTime()
        val failure = assertFailsWith<IllegalStateException> { caller.call("op", null, 10_000) }
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
        assertTrue(elapsedMs < 1_000, "expected fast failure on local job cancellation, took ${elapsedMs}ms")
        assertTrue(!failure.message.isNullOrBlank(), "expected non-blank failure message")
    }

    @Test
    fun remoteCallerCancellationCancelsHandlerWithoutReplyFrame() = runBlocking {
        val handlerStarted = CompletableDeferred<Unit>()
        val handlerCancelled = CompletableDeferred<Unit>()
        val pair = connectPair { incoming ->
            if (incoming.op == "ping") return@connectPair null
            handlerStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                handlerCancelled.complete(Unit)
            }
        }

        val callJob = launch { pair.caller.call("op", null, 10_000) }
        withTimeout(5_000) { handlerStarted.await() }
        callJob.cancelAndJoin()
        withTimeout(5_000) { handlerCancelled.await() }
        delay(50)
        // Round-trip a second request to confirm the peer remains healthy and no reply was sent for request 1.
        pair.caller.call("ping", null, 5_000)

        val replyForCancelledOp = pair.serverOut.frames
            .map { mapper.readTree(it) }
            .filter { it.get("k")?.asText() == "r" && it.get("i")?.asLong() == 1L }
        assertTrue(replyForCancelledOp.isEmpty(), "expected no reply frame for remotely cancelled request, got: $replyForCancelledOp")
    }

    @Test
    fun closingPeerDuringActiveHandlerDoesNotWriteReplyFrame() = runBlocking {
        val handlerStarted = CompletableDeferred<Unit>()
        val handlerCancelled = CompletableDeferred<Unit>()
        val pair = connectPair {
            handlerStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                handlerCancelled.complete(Unit)
            }
        }

        val callJob = launch {
            runCatching { pair.caller.call("op", null, 10_000) }
        }
        withTimeout(5_000) { handlerStarted.await() }
        pair.server.close("test shutdown")
        withTimeout(5_000) { handlerCancelled.await() }
        callJob.join()
        delay(50)

        val replyFrames = pair.serverOut.frames
            .map { mapper.readTree(it) }
            .filter { it.get("k")?.asText() == "r" }
        assertTrue(replyFrames.isEmpty(), "expected no reply frames on peer close, got: $replyFrames")
        assertEquals(0, pair.serverOut.writesAfterClose.get(), "expected no writes to closed output stream")
    }
}
