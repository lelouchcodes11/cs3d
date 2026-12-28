package com.lagradost.desktop.player

import android.util.Log
import com.lagradost.desktop.DesktopPlatform
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks playback progress from an externally launched `mpv` instance via `--input-ipc-server`
 * (Windows named pipe or Unix domain socket) so Resume Watching and Watch History stay in sync
 * without blocking or requiring extra dependencies.
 */
object ExternalMpvSync {
    private const val TAG = "ExternalMpvSync"
    private val seq = AtomicLong(0L)

    fun newIpcPath(isWindows: Boolean = DesktopPlatform.isWindows): String {
        val id = "${ProcessHandle.current().pid()}-${seq.incrementAndGet()}-${System.nanoTime() and 0xFFFF}"
        return if (isWindows) {
            """\\.\pipe\cs3d-mpv-$id"""
        } else {
            File(System.getProperty("java.io.tmpdir"), "cs3d-mpv-$id.sock").absolutePath
        }
    }

    internal fun buildGetPropertyCommand(property: String, requestId: Int): String =
        """{"command":["get_property","$property"],"request_id":$requestId}""" + "\n"

    internal fun parseDoubleReply(line: String, expectedRequestId: Int): Double? {
        if (line.isBlank() || !line.contains("\"request_id\"")) return null
        return runCatching {
            val obj = JSONObject(line)
            if (obj.optInt("request_id", -1) != expectedRequestId) return@runCatching null
            if (obj.optString("error", "") != "success") return@runCatching null
            val raw = obj.opt("data")
            when (raw) {
                is Number -> raw.toDouble().takeIf { it.isFinite() && it >= 0.0 }
                is String -> raw.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                else -> null
            }
        }.getOrNull()
    }

    /**
     * Spawns a lightweight daemon thread that polls `time-pos` and `duration` from [ipcPath]
     * while [process] is alive and reports updated millisecond positions to [onProgress].
     */
    fun trackProcess(
        process: Process,
        ipcPath: String,
        isWindows: Boolean = DesktopPlatform.isWindows,
        pollIntervalMs: Long = 5_000L,
        onProgress: (positionMs: Long, durationMs: Long) -> Unit,
    ) {
        val t = Thread({
            try {
                runLoop(process, ipcPath, isWindows, pollIntervalMs, onProgress)
            } catch (e: Throwable) {
                Log.d(TAG, "external mpv sync ended: ${e.message}")
            } finally {
                if (!isWindows) runCatching { File(ipcPath).delete() }
            }
        }, "cs3d-ext-mpv-sync")
        t.isDaemon = true
        t.start()
    }

    private fun runLoop(
        process: Process,
        ipcPath: String,
        isWindows: Boolean,
        pollIntervalMs: Long,
        onProgress: (positionMs: Long, durationMs: Long) -> Unit,
    ) {
        // Wait up to 15 s for external mpv to create its IPC pipe/socket
        val deadline = System.currentTimeMillis() + 15_000L
        var channel: IpcClient? = null
        while (process.isAlive && System.currentTimeMillis() < deadline) {
            channel = runCatching {
                if (isWindows) WindowsPipeClient(ipcPath) else UnixSocketClient(ipcPath)
            }.getOrNull()
            if (channel != null) break
            Thread.sleep(250L)
        }
        val ipc = channel ?: return

        var reqId = 1
        var lastPosMs = -1L
        var lastDurMs = -1L
        var lastSavedPosMs = -1L

        ipc.use { client ->
            while (process.isAlive) {
                val durSec = client.queryDouble("duration", reqId++)
                val posSec = client.queryDouble("time-pos", reqId++)
                if (durSec != null && durSec > 1.0) {
                    lastDurMs = (durSec * 1000.0).toLong()
                }
                if (posSec != null && posSec >= 0.0) {
                    lastPosMs = (posSec * 1000.0).toLong()
                }
                if (lastDurMs > 0L && lastPosMs >= 1_000L && kotlin.math.abs(lastPosMs - lastSavedPosMs) >= 1_500L) {
                    lastSavedPosMs = lastPosMs
                    runCatching { onProgress(lastPosMs.coerceAtMost(lastDurMs), lastDurMs) }
                }
                val sleepUntil = System.currentTimeMillis() + pollIntervalMs
                while (process.isAlive && System.currentTimeMillis() < sleepUntil) {
                    Thread.sleep(250L)
                }
            }
        }
        // Final flush on exit in case the last poll was within the debounce window
        if (lastDurMs > 0L && lastPosMs >= 1_000L && lastPosMs != lastSavedPosMs) {
            runCatching { onProgress(lastPosMs.coerceAtMost(lastDurMs), lastDurMs) }
        }
    }

    private interface IpcClient : AutoCloseable {
        fun queryDouble(property: String, requestId: Int): Double?
    }

    private class WindowsPipeClient(path: String) : IpcClient {
        private val raf = RandomAccessFile(path, "rw")

        override fun queryDouble(property: String, requestId: Int): Double? {
            return runCatching {
                raf.write(buildGetPropertyCommand(property, requestId).toByteArray(StandardCharsets.UTF_8))
                // Skip unsolicited event lines until we receive the matching request_id reply
                for (attempt in 0 until 24) {
                    val line = raf.readLine() ?: return@runCatching null
                    if (line.contains("\"request_id\":$requestId") || line.contains("\"request_id\": $requestId")) {
                        return@runCatching parseDoubleReply(line, requestId)
                    }
                }
                null
            }.getOrNull()
        }

        override fun close() {
            runCatching { raf.close() }
        }
    }

    private class UnixSocketClient(path: String) : IpcClient {
        private val ch = SocketChannel.open(StandardProtocolFamily.UNIX).apply {
            connect(UnixDomainSocketAddress.of(path))
        }
        private val reader = BufferedReader(InputStreamReader(java.nio.channels.Channels.newInputStream(ch), StandardCharsets.UTF_8))

        override fun queryDouble(property: String, requestId: Int): Double? {
            return runCatching {
                val bytes = buildGetPropertyCommand(property, requestId).toByteArray(StandardCharsets.UTF_8)
                ch.write(ByteBuffer.wrap(bytes))
                for (attempt in 0 until 24) {
                    val line = reader.readLine() ?: return@runCatching null
                    if (line.contains("\"request_id\":$requestId") || line.contains("\"request_id\": $requestId")) {
                        return@runCatching parseDoubleReply(line, requestId)
                    }
                }
                null
            }.getOrNull()
        }

        override fun close() {
            runCatching { ch.close() }
        }
    }
}
