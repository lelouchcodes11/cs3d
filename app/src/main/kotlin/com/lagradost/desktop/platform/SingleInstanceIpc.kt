package com.lagradost.desktop.platform

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Single-instance local loopback socket IPC for CloudStream Desktop.
 * As per WP10.2:
 * - On startup, tries to connect to 127.0.0.1:<fixed port>.
 * - If a running instance answers, forwards command-line args / URLs and exits.
 * - Otherwise binds the port and listens for deep links / URLs from subsequent launches,
 *   delivering them to MainActivity.onNewIntent.
 */
object SingleInstanceIpc {
    private const val TAG = "SingleInstanceIpc"
    private const val DEFAULT_PORT = 52525
    private const val IPC_MAGIC = "CS_IPC_ARGS2"

    private val port: Int
        get() = System.getProperty("cloudstream.ipcport")?.toIntOrNull() ?: DEFAULT_PORT

    /**
     * The port only answers a sender that knows the secret of this run, kept in a file of the data folder (a program that cannot read the user's
     * data folder, such as another Windows user's or a sandboxed helper, gets "ERR" and nothing it sends is acted on).
     */
    private fun tokenFile(port: Int): java.io.File =
        java.io.File(System.getProperty("cloudstream.data")?.let { java.io.File(it) } ?: com.lagradost.desktop.runtime.AndroidRuntime.defaultDataDir(), "ipc-$port.token")

    private fun writeToken(port: Int, token: String) {
        runCatching { tokenFile(port).also { it.parentFile?.mkdirs() }.writeText(token) }.onFailure { Log.w(TAG, "could not write the IPC token: $it") }
    }

    private fun newToken(port: Int): String {
        val bytes = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        writeToken(port, token)
        return token
    }

    /** A line of at most [max] characters, or null (end of stream, or too long: the sender is not the app) */
    private fun readLineBounded(reader: BufferedReader, max: Int): String? {
        val sb = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == 10) return sb.toString().trimEnd(13.toChar())
            if (sb.length >= max) return null
            sb.append(c.toChar())
        }
    }

    private fun sameToken(a: String, b: String): Boolean =
        java.security.MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private val serverLock = Any()
    private val callbackLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int? = null

    @Volatile
    private var activeToken: String? = null

    private var argsCallback: ((List<String>) -> Unit)? = null
    private val pendingArgs = ArrayDeque<List<String>>()
    private var draining = false

    private enum class SendResult { Delivered, NotRunning, Retryable }

    /** True when this process currently holds a bound IPC server socket. */
    fun isBound(): Boolean = serverSocket?.let { !it.isClosed } == true

    /** Does anything answer on [port]? (a connection that sends nothing) */
    fun isRunning(port: Int = this.port): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 400); true }
    } catch (_: Throwable) {
        false
    }

    /**
     * Atomically binds a loopback [ServerSocket] on 127.0.0.1:[port].
     * Returns the bound [ServerSocket] on success, or null if the port is already occupied or binding fails.
     */
    internal fun tryBind(port: Int): ServerSocket? = try {
        ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
    } catch (t: Throwable) {
        Log.w(TAG, "Failed to bind IPC server on 127.0.0.1:$port: $t")
        null
    }

    private fun trySendOnce(args: Array<String>, targetPort: Int): SendResult {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), targetPort), 1000)
                socket.soTimeout = 3000
                val token = runCatching { tokenFile(targetPort).readText().trim() }.getOrDefault("")
                if (token.isEmpty()) return SendResult.Retryable
                val writer = PrintWriter(socket.getOutputStream(), true)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                writer.println("$IPC_MAGIC $token")
                for (arg in args) {
                    writer.println(arg)
                }
                writer.println() // empty line marks end of message

                val response = reader.readLine()
                if (response == "OK") SendResult.Delivered else SendResult.Retryable
            }
        } catch (_: java.net.ConnectException) {
            SendResult.NotRunning
        } catch (_: Throwable) {
            SendResult.Retryable
        }
    }

    /**
     * Tries to send arguments to an already-running primary instance.
     * Retries briefly when [targetPort] is bound during early startup while the token file initializes.
     * Returns true if successfully delivered, false if no running instance answered.
     */
    fun sendArgsToExistingInstance(
        args: Array<String>,
        targetPort: Int = this.port,
        maxAttempts: Int = 20,
        retryDelayMs: Long = 50,
    ): Boolean {
        val attempts = maxAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            when (trySendOnce(args, targetPort)) {
                SendResult.Delivered -> return true
                SendResult.NotRunning -> return false
                SendResult.Retryable -> {
                    if (attempt < attempts && retryDelayMs > 0) {
                        try {
                            Thread.sleep(retryDelayMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return false
                        }
                    }
                }
            }
        }
        return false
    }

    private fun enqueueArgs(args: List<String>): Boolean = synchronized(callbackLock) {
        pendingArgs.addLast(args)
        if (argsCallback == null || draining) {
            false
        } else {
            draining = true
            true
        }
    }

    private fun drainPending() {
        while (true) {
            val next: Pair<List<String>, (List<String>) -> Unit> = synchronized(callbackLock) {
                val cb = argsCallback
                if (cb == null || pendingArgs.isEmpty()) {
                    draining = false
                    return
                }
                pendingArgs.removeFirst() to cb
            }
            try {
                next.second(next.first)
            } catch (t: Throwable) {
                Log.w(TAG, "Error delivering IPC args: $t")
            }
        }
    }

    /**
     * Attaches the UI callback for incoming IPC arguments and drains any messages buffered
     * since [startServer] bound the socket, preserving arrival order.
     */
    fun setOnArgsReceived(onArgsReceived: (List<String>) -> Unit) {
        val shouldDrain = synchronized(callbackLock) {
            argsCallback = onArgsReceived
            if (pendingArgs.isEmpty() || draining) {
                false
            } else {
                draining = true
                true
            }
        }
        if (shouldDrain) drainPending()
    }

    /**
     * Recreates `ipc-<port>.token` with the active token if this process holds a bound IPC server
     * and the token file was removed (e.g., after [ResetApp.applyPending] wipes the data folder).
     */
    fun ensureTokenFile() {
        val (p, tok) = synchronized(serverLock) {
            val s = serverSocket
            if (s == null || s.isClosed) return
            val bp = boundPort ?: return
            val at = activeToken ?: return
            bp to at
        }
        if (!tokenFile(p).isFile) {
            writeToken(p, tok)
        }
    }

    /**
     * Atomically binds and starts the loopback IPC server daemon on 127.0.0.1:[port].
     * Writes `ipc-<port>.token` before accepting client requests.
     * If [onArgsReceived] is null, authenticated argument lists are buffered until [setOnArgsReceived] is called.
     * Returns true if the socket was bound and the server started, false on bind collision or failure.
     */
    fun startServer(port: Int = this.port, onArgsReceived: ((List<String>) -> Unit)? = null): Boolean {
        val (server, token) = synchronized(serverLock) {
            if (serverSocket?.let { !it.isClosed } == true) {
                Log.w(TAG, "IPC server is already bound on port $boundPort; refusing duplicate bind on port $port")
                return false
            }
            val bound = tryBind(port) ?: return false
            val tok = newToken(port)
            serverSocket = bound
            boundPort = port
            activeToken = tok
            bound to tok
        }

        if (onArgsReceived != null) {
            setOnArgsReceived(onArgsReceived)
        }

        thread(name = "cloudstream-ipc-server", isDaemon = true) {
            while (!server.isClosed) {
                try {
                    val client = server.accept()
                    thread(name = "cloudstream-ipc-client", isDaemon = true) {
                        try {
                            client.use { sock ->
                                sock.soTimeout = 5000
                                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                                val writer = PrintWriter(sock.getOutputStream(), true)

                                val magic = readLineBounded(reader, 128)
                                if (magic != null && sameToken(magic, "$IPC_MAGIC $token")) {
                                    val args = mutableListOf<String>()
                                    var line: String? = readLineBounded(reader, 8192)
                                    // a message is a handful of short lines: anything longer is not from the app
                                    while (line != null && line.isNotEmpty() && args.size < 64) {
                                        args.add(line)
                                        line = readLineBounded(reader, 8192)
                                    }
                                    // Enqueue before replying OK so sequential senders are guaranteed arrival order
                                    val shouldDrain = enqueueArgs(args)
                                    writer.println("OK")
                                    // also with no arguments: the app started again from its icon (one window only, or eleven open) exited
                                    // here and the running window was never brought up
                                    if (shouldDrain) drainPending()
                                } else {
                                    writer.println("ERR")
                                }
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "Error handling IPC client connection: $t")
                        }
                    }
                } catch (t: Throwable) {
                    if (!server.isClosed) {
                        Log.w(TAG, "IPC accept error: $t")
                    }
                }
            }
        }
        Log.i(TAG, "IPC server listening on 127.0.0.1:$port")
        return true
    }

    fun stopServer() {
        val toClose = synchronized(serverLock) {
            val s = serverSocket
            serverSocket = null
            boundPort = null
            activeToken = null
            s
        }
        try {
            toClose?.close()
        } catch (_: Throwable) {
        }
        synchronized(callbackLock) {
            argsCallback = null
            pendingArgs.clear()
            draining = false
        }
    }
}
