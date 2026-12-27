package com.lagradost.desktop.platform

import android.util.Log
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.ui.fluent.Appearance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.util.UUID

/**
 * Lightweight, zero-dependency Discord Rich Presence client speaking Discord's Local IPC v1 protocol
 * (`\\.\pipe\discord-ipc-0..9` on Windows, `$XDG_RUNTIME_DIR/discord-ipc-0..9` on Linux/macOS).
 *
 * All I/O runs on a single serialized IO dispatcher so it never touches the Compose/EDT thread.
 */
object DiscordRpc {
    private const val TAG = "DiscordRpc"
    private const val OP_HANDSHAKE = 0
    private const val OP_FRAME = 1
    private const val OP_CLOSE = 2
    private const val OP_PING = 3
    private const val OP_PONG = 4
    private const val ACTIVITY_TYPE_WATCHING = 3
    private const val MIN_RECONNECT_MS = 10_000L
    private const val MAX_RECONNECT_MS = 60_000L

    // Overrideable via -Dcloudstream.discord.clientId=... for custom Discord applications.
    private val clientId: String
        get() = System.getProperty("cloudstream.discord.clientId")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "1331654239691477104"

    /** Current playback snapshot reported by PlayerSession. */
    data class Presence(
        val title: String,
        val episodeLabel: String?,
        val playing: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        val live: Boolean,
        val posterUrl: String?,
        val isNsfw: Boolean,
    )

    internal interface Transport : Closeable {
        fun writeFrame(opcode: Int, json: String)
        fun readFrame(): Pair<Int, String>?
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val lock = Any()
    private var transport: Transport? = null
    private var lastSentKey: String? = null
    private var pendingJob: Job? = null
    private var lastPresence: Presence? = null
    private var nextConnectAttemptAt = 0L
    private var reconnectDelayMs = MIN_RECONNECT_MS

    /** Encodes a Discord IPC frame: 4-byte LE opcode + 4-byte LE payload length + UTF-8 JSON bytes. */
    internal fun encodeFrame(opcode: Int, json: String): ByteArray {
        val payload = json.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(opcode)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    /** Decodes a framed Discord IPC message from [bytes], returning `(opcode, json)` or `null` if truncated. */
    internal fun decodeFrame(bytes: ByteArray): Pair<Int, String>? {
        if (bytes.size < 8) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val op = buf.int
        val len = buf.int
        if (len < 0 || bytes.size < 8 + len) return null
        return op to String(bytes, 8, len, Charsets.UTF_8)
    }

    /** Builds the `SET_ACTIVITY` JSON payload for [presence], or clears the activity when [presence] is null / suppressed. */
    internal fun buildActivityJson(
        presence: Presence?,
        hideTitle: Boolean,
        pid: Long = ProcessHandle.current().pid(),
        nonce: String = UUID.randomUUID().toString(),
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val activity = if (presence == null || presence.isNsfw || presence.title.isBlank()) {
            "null"
        } else {
            val details = if (hideTitle) "Watching a video" else trimDiscordField(presence.title, 128)
            val stateText = when {
                hideTitle -> if (presence.playing) "Playing" else "Paused"
                !presence.playing -> buildString {
                    presence.episodeLabel?.takeIf { it.isNotBlank() }?.let { append(it).append(" · ") }
                    append("Paused")
                }
                presence.live -> buildString {
                    presence.episodeLabel?.takeIf { it.isNotBlank() }?.let { append(it).append(" · ") }
                    append("Live")
                }
                !presence.episodeLabel.isNullOrBlank() -> presence.episodeLabel
                else -> "Watching"
            }.let { trimDiscordField(it, 128) }

            val sb = StringBuilder()
            sb.append('{')
            sb.append("\"type\":").append(ACTIVITY_TYPE_WATCHING)
            sb.append(",\"details\":").append(jsonString(details))
            sb.append(",\"state\":").append(jsonString(stateText))
            if (presence.playing) {
                val startSec = ((nowMs - presence.positionMs.coerceAtLeast(0L)).coerceAtLeast(0L)) / 1000L
                sb.append(",\"timestamps\":{\"start\":").append(startSec)
                if (!presence.live && presence.durationMs > presence.positionMs && presence.durationMs > 0L) {
                    val endSec = (nowMs + (presence.durationMs - presence.positionMs)) / 1000L
                    sb.append(",\"end\":").append(endSec)
                }
                sb.append('}')
            }
            val safePoster = if (!hideTitle) sanitizeHttpsImage(presence.posterUrl) else null
            sb.append(",\"assets\":{")
            if (safePoster != null) {
                sb.append("\"large_image\":").append(jsonString(safePoster))
            } else {
                sb.append("\"large_image\":\"cloudstream\"")
            }
            sb.append(",\"large_text\":").append(jsonString(if (hideTitle) "CloudStream" else details))
            sb.append('}')
            sb.append('}')
            sb.toString()
        }
        return "{\"cmd\":\"SET_ACTIVITY\",\"args\":{\"pid\":$pid,\"activity\":$activity},\"nonce\":${jsonString(nonce)}}"
    }

    internal fun shouldSuppress(presence: Presence?): Boolean =
        presence == null || presence.isNsfw || presence.title.isBlank()

    private fun trimDiscordField(value: String, maxLen: Int): String {
        val clean = value.replace('\r', ' ').replace('\n', ' ').trim()
        val padded = if (clean.length < 2) clean.padEnd(2, ' ') else clean
        return if (padded.length <= maxLen) padded else padded.take(maxLen - 1) + "…"
    }

    private fun sanitizeHttpsImage(url: String?): String? {
        val trimmed = url?.trim() ?: return null
        if (trimmed.length > 256) return null
        return if (trimmed.startsWith("https://", ignoreCase = true)) trimmed else null
    }

    private fun jsonString(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** Reports current playback state; debounces position ticks and sends immediately on play/pause/title change. */
    fun update(presence: Presence, immediate: Boolean = false) {
        synchronized(lock) { lastPresence = presence }
        if (!Appearance.discordRpc) return
        val hideTitle = Appearance.discordHideTitle
        val effective = if (shouldSuppress(presence)) null else presence
        // Coarse key (5s bucket for timestamps) prevents spamming Discord IPC on normal ticks.
        val timeBucket = if (effective != null && effective.playing && !effective.live) {
            (System.currentTimeMillis() - effective.positionMs) / 5_000L
        } else 0L
        val key = if (effective == null) "clear" else "$hideTitle|${effective.title}|${effective.episodeLabel}|${effective.playing}|${effective.live}|$timeBucket"
        synchronized(lock) {
            if (key == lastSentKey) return
            pendingJob?.cancel()
            pendingJob = scope.launch {
                if (!immediate) delay(600L)
                sendInternal(effective, hideTitle, key)
            }
        }
    }

    /** Called when settings (enable / hide title) change. */
    fun onSettingsChanged() {
        val enabled = Appearance.discordRpc
        val snapshot = synchronized(lock) { lastPresence }
        if (!enabled) {
            disconnect()
        } else if (snapshot != null) {
            synchronized(lock) { lastSentKey = null }
            update(snapshot, immediate = true)
        }
    }

    /** Clears active Rich Presence when leaving the player. */
    fun clear() {
        synchronized(lock) {
            lastPresence = null
            pendingJob?.cancel()
            if (transport == null && lastSentKey == null) return
            lastSentKey = "clear"
            pendingJob = scope.launch {
                sendInternal(null, hideTitle = false, key = "clear")
            }
        }
    }

    /** Disconnects cleanly on app exit or when Discord RPC is turned off. */
    fun disconnect() {
        synchronized(lock) {
            pendingJob?.cancel()
            pendingJob = null
            lastSentKey = null
        }
        scope.launch {
            val t = synchronized(lock) { transport.also { transport = null } } ?: return@launch
            runCatching { t.writeFrame(OP_CLOSE, "{}") }
            runCatching { t.close() }
        }
    }

    private fun sendInternal(presence: Presence?, hideTitle: Boolean, key: String) {
        val t = ensureConnected() ?: return
        try {
            val payload = buildActivityJson(presence, hideTitle)
            t.writeFrame(OP_FRAME, payload)
            t.readFrame()
            synchronized(lock) { lastSentKey = key }
        } catch (e: Throwable) {
            Log.d(TAG, "Discord IPC write failed: ${e.message}")
            closeTransport()
        }
    }

    private fun ensureConnected(): Transport? {
        synchronized(lock) {
            transport?.let { return it }
            val now = System.currentTimeMillis()
            if (now < nextConnectAttemptAt) return null
        }
        val opened = openPlatformTransport()
        if (opened == null) {
            synchronized(lock) {
                nextConnectAttemptAt = System.currentTimeMillis() + reconnectDelayMs
                reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_MS)
            }
            return null
        }
        return try {
            opened.writeFrame(OP_HANDSHAKE, "{\"v\":1,\"client_id\":${jsonString(clientId)}}")
            val reply = opened.readFrame()
            if (reply == null || reply.first == OP_CLOSE) {
                runCatching { opened.close() }
                null
            } else {
                synchronized(lock) {
                    transport = opened
                    reconnectDelayMs = MIN_RECONNECT_MS
                    nextConnectAttemptAt = 0L
                }
                Log.i(TAG, "Connected to Discord Rich Presence IPC")
                opened
            }
        } catch (e: Throwable) {
            runCatching { opened.close() }
            synchronized(lock) {
                nextConnectAttemptAt = System.currentTimeMillis() + reconnectDelayMs
                reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_MS)
            }
            null
        }
    }

    private fun closeTransport() {
        val old = synchronized(lock) {
            lastSentKey = null
            transport.also { transport = null }
        }
        runCatching { old?.close() }
    }

    private fun openPlatformTransport(): Transport? {
        if (DesktopPlatform.isWindows) {
            for (i in 0..9) {
                val path = "\\\\.\\pipe\\discord-ipc-$i"
                try {
                    val raf = RandomAccessFile(path, "rw")
                    return WindowsPipeTransport(raf)
                } catch (_: Throwable) {
                    // pipe not present
                }
            }
            return null
        }
        val dirs = listOfNotNull(
            System.getenv("XDG_RUNTIME_DIR"),
            System.getenv("TMPDIR"),
            System.getenv("TMP"),
            System.getenv("TEMP"),
            "/tmp",
        ).distinct()
        for (dir in dirs) {
            for (i in 0..9) {
                val candidate = File(dir, "discord-ipc-$i")
                if (!candidate.exists()) continue
                try {
                    val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
                    ch.connect(UnixDomainSocketAddress.of(candidate.toPath()))
                    return UnixSocketTransport(ch)
                } catch (_: Throwable) {
                    // try next socket
                }
            }
        }
        return null
    }

    private class WindowsPipeTransport(private val raf: RandomAccessFile) : Transport {
        override fun writeFrame(opcode: Int, json: String) {
            raf.write(encodeFrame(opcode, json))
        }

        override fun readFrame(): Pair<Int, String>? {
            val header = ByteArray(8)
            raf.readFully(header)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val op = buf.int
            val len = buf.int
            if (len < 0 || len > 1_048_576) return null
            val body = ByteArray(len)
            if (len > 0) raf.readFully(body)
            if (op == OP_PING) {
                writeFrame(OP_PONG, String(body, Charsets.UTF_8))
                return readFrame()
            }
            return op to String(body, Charsets.UTF_8)
        }

        override fun close() {
            raf.close()
        }
    }

    private class UnixSocketTransport(private val ch: SocketChannel) : Transport {
        override fun writeFrame(opcode: Int, json: String) {
            val buf = ByteBuffer.wrap(encodeFrame(opcode, json))
            while (buf.hasRemaining()) ch.write(buf)
        }

        override fun readFrame(): Pair<Int, String>? {
            val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            while (header.hasRemaining()) if (ch.read(header) < 0) return null
            header.flip()
            val op = header.int
            val len = header.int
            if (len < 0 || len > 1_048_576) return null
            val body = ByteBuffer.allocate(len)
            while (body.hasRemaining()) if (ch.read(body) < 0) return null
            val text = String(body.array(), Charsets.UTF_8)
            if (op == OP_PING) {
                writeFrame(OP_PONG, text)
                return readFrame()
            }
            return op to text
        }

        override fun close() {
            ch.close()
        }
    }
}
