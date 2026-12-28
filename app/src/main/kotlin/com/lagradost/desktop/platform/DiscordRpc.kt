package com.lagradost.desktop.platform

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.ui.fluent.Appearance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.EventQueue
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

    internal const val DEFAULT_CLIENT_ID = "1587040108740218892"
    internal const val DEFAULT_ICON_URL = "https://cdn.discordapp.com/app-icons/1587040108740218892/f55f0015ecb3b218a19a4907dce9279c.png"

    private val jsonParser = Json { ignoreUnknownKeys = true }

    // Overrideable via -Dcloudstream.discord.clientId=... for custom Discord applications.
    internal val clientId: String
        get() = System.getProperty("cloudstream.discord.clientId")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_CLIENT_ID

    private val fallbackImageKey: String
        get() = if (clientId == DEFAULT_CLIENT_ID) DEFAULT_ICON_URL else "cloudstream"

    /** Live Discord IPC connection state observed by Settings UI. */
    sealed class Status {
        data object Disconnected : Status()
        data object Connecting : Status()
        data class Connected(val accountLabel: String?) : Status()
        data object NotRunning : Status()
        data class Failed(val reason: String) : Status()
    }

    var status: Status by mutableStateOf(Status.Disconnected)
        private set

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
    private var connectedAccount: String? = null
    private var lastSentKey: String? = null
    private var pendingJob: Job? = null
    private var lastPresence: Presence? = null
    private var nextConnectAttemptAt = 0L
    private var reconnectDelayMs = MIN_RECONNECT_MS

    private fun publishStatus(next: Status) {
        if (EventQueue.isDispatchThread()) {
            status = next
        } else {
            runCatching { EventQueue.invokeLater { status = next } }
                .onFailure { status = next }
        }
    }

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

    /** Extracts a human-readable Discord account label (e.g. `Lelouch (@lelouch_l1)`) from a `READY` dispatch frame. */
    internal fun parseReadyAccount(json: String): String? = runCatching {
        val root = jsonParser.parseToJsonElement(json).jsonObject
        val user = root["data"]?.jsonObject?.get("user")?.jsonObject ?: return null
        val username = user["username"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val globalName = user["global_name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        when {
            globalName != null && username != null && !globalName.equals(username, ignoreCase = true) -> "$globalName (@$username)"
            username != null -> "@$username"
            globalName != null -> globalName
            else -> null
        }
    }.getOrNull()

    /** Extracts a Discord IPC error reason from an `OP_CLOSE` payload or `"evt":"ERROR"` frame, or `null` if not an error. */
    internal fun parseErrorMessage(opcode: Int, json: String): String? = runCatching {
        val root: JsonObject = jsonParser.parseToJsonElement(json).jsonObject
        val evt = root["evt"]?.jsonPrimitive?.contentOrNull
        if (opcode != OP_CLOSE && !evt.equals("ERROR", ignoreCase = true)) return null
        val direct = root["message"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val nested = root["data"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        direct ?: nested ?: "Discord rejected request (op=$opcode)"
    }.getOrElse {
        if (opcode == OP_CLOSE) "Discord closed connection" else null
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
            sb.append("\"large_image\":").append(jsonString(safePoster ?: fallbackImageKey))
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
            if (key == lastSentKey && transport != null) return
            pendingJob?.cancel()
            pendingJob = scope.launch {
                if (!immediate) delay(600L)
                sendInternal(effective, hideTitle, key)
            }
        }
    }

    /** Connects in the background on startup or when opening Settings if the feature is enabled. */
    fun connectIfEnabled() {
        if (!Appearance.discordRpc) return
        synchronized(lock) {
            if (transport != null) return
        }
        scope.launch {
            ensureConnected(force = false)
        }
    }

    /** Forces an immediate reconnect attempt (used by the Reconnect button in Settings). */
    fun reconnect() {
        if (!Appearance.discordRpc) {
            disconnect()
            return
        }
        val snapshot = synchronized(lock) {
            pendingJob?.cancel()
            pendingJob = null
            lastSentKey = null
            nextConnectAttemptAt = 0L
            reconnectDelayMs = MIN_RECONNECT_MS
            lastPresence
        }
        scope.launch {
            closeTransport(updateStatus = false)
            val t = ensureConnected(force = true) ?: return@launch
            if (snapshot != null) {
                val hideTitle = Appearance.discordHideTitle
                val effective = if (shouldSuppress(snapshot)) null else snapshot
                val key = if (effective == null) "clear" else "$hideTitle|${effective.title}|${effective.episodeLabel}|${effective.playing}|${effective.live}|0"
                sendWithTransport(t, effective, hideTitle, key)
            }
        }
    }

    /** Called when settings (enable / hide title) change. */
    fun onSettingsChanged() {
        val enabled = Appearance.discordRpc
        val snapshot = synchronized(lock) { lastPresence }
        if (!enabled) {
            disconnect()
        } else {
            synchronized(lock) {
                lastSentKey = null
                nextConnectAttemptAt = 0L
                reconnectDelayMs = MIN_RECONNECT_MS
            }
            if (snapshot != null) {
                update(snapshot, immediate = true)
            } else {
                scope.launch { ensureConnected(force = true) }
            }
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
            connectedAccount = null
            nextConnectAttemptAt = 0L
            reconnectDelayMs = MIN_RECONNECT_MS
        }
        publishStatus(Status.Disconnected)
        scope.launch {
            val t = synchronized(lock) { transport.also { transport = null } } ?: return@launch
            runCatching { t.writeFrame(OP_CLOSE, "{}") }
            runCatching { t.close() }
        }
    }

    private fun sendInternal(presence: Presence?, hideTitle: Boolean, key: String) {
        val t = ensureConnected(force = false) ?: return
        sendWithTransport(t, presence, hideTitle, key)
    }

    private fun sendWithTransport(t: Transport, presence: Presence?, hideTitle: Boolean, key: String) {
        try {
            val payload = buildActivityJson(presence, hideTitle)
            t.writeFrame(OP_FRAME, payload)
            val reply = t.readFrame()
            if (reply == null) {
                Log.w(TAG, "Discord IPC closed unexpectedly after SET_ACTIVITY")
                closeTransport(updateStatus = true, failureReason = null)
                return
            }
            val err = parseErrorMessage(reply.first, reply.second)
            if (err != null) {
                Log.w(TAG, "Discord SET_ACTIVITY error: $err (${reply.second})")
                if (reply.first == OP_CLOSE) {
                    closeTransport(updateStatus = true, failureReason = err)
                } else {
                    publishStatus(Status.Failed(err))
                }
                return
            }
            synchronized(lock) { lastSentKey = key }
            val acct = synchronized(lock) { connectedAccount }
            publishStatus(Status.Connected(acct))
        } catch (e: Throwable) {
            Log.w(TAG, "Discord IPC write failed: ${e.message}")
            closeTransport(updateStatus = true, failureReason = null)
        }
    }

    private fun ensureConnected(force: Boolean): Transport? {
        synchronized(lock) {
            transport?.let { return it }
            val now = System.currentTimeMillis()
            if (!force && now < nextConnectAttemptAt) return null
        }
        publishStatus(Status.Connecting)
        val opened = openPlatformTransport()
        if (opened == null) {
            synchronized(lock) {
                nextConnectAttemptAt = System.currentTimeMillis() + reconnectDelayMs
                reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_MS)
            }
            publishStatus(Status.NotRunning)
            return null
        }
        return try {
            opened.writeFrame(OP_HANDSHAKE, "{\"v\":1,\"client_id\":${jsonString(clientId)}}")
            val reply = opened.readFrame()
            if (reply == null) {
                runCatching { opened.close() }
                Log.w(TAG, "Discord IPC closed during handshake")
                scheduleBackoff()
                publishStatus(Status.Failed("Discord closed handshake"))
                return null
            }
            val err = parseErrorMessage(reply.first, reply.second)
            if (err != null) {
                runCatching { opened.close() }
                Log.w(TAG, "Discord IPC handshake rejected: $err (${reply.second})")
                scheduleBackoff()
                publishStatus(Status.Failed(err))
                return null
            }
            val account = parseReadyAccount(reply.second)
            synchronized(lock) {
                transport = opened
                connectedAccount = account
                reconnectDelayMs = MIN_RECONNECT_MS
                nextConnectAttemptAt = 0L
            }
            publishStatus(Status.Connected(account))
            Log.i(TAG, "Connected to Discord Rich Presence IPC" + (account?.let { " ($it)" } ?: ""))
            opened
        } catch (e: Throwable) {
            runCatching { opened.close() }
            Log.w(TAG, "Discord IPC handshake failed: ${e.message}")
            scheduleBackoff()
            publishStatus(Status.Failed(e.message ?: "Connection failed"))
            null
        }
    }

    private fun scheduleBackoff() {
        synchronized(lock) {
            nextConnectAttemptAt = System.currentTimeMillis() + reconnectDelayMs
            reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_MS)
        }
    }

    private fun closeTransport(updateStatus: Boolean, failureReason: String? = null) {
        val old = synchronized(lock) {
            lastSentKey = null
            connectedAccount = null
            transport.also { transport = null }
        }
        runCatching { old?.close() }
        if (updateStatus) {
            publishStatus(
                when {
                    !Appearance.discordRpc -> Status.Disconnected
                    failureReason != null -> Status.Failed(failureReason)
                    else -> Status.NotRunning
                },
            )
        }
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
