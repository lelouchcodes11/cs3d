package com.lagradost.desktop.runtime

import java.io.File
import java.io.PrintStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-memory ring buffer of log lines, the desktop equivalent of logcat.
 * Lines are formatted like `logcat -v threadtime` so the upstream logcat parser can read them.
 */
object LogBuffer {
    private const val MAX_LINES = 5000
    private val lines = ConcurrentLinkedDeque<String>()
    private val size = AtomicInteger(0)
    private val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val pid = ProcessHandle.current().pid()

    @Volatile
    var echo: PrintStream? = System.out

    @Volatile
    var logFile: File? = null

    fun priorityChar(priority: Int): Char = when (priority) {
        2 -> 'V'
        3 -> 'D'
        4 -> 'I'
        5 -> 'W'
        6 -> 'E'
        7 -> 'F'
        else -> 'I'
    }

    fun add(priority: Int, tag: String?, msg: String?) {
        val time = synchronized(format) { format.format(Date()) }
        val tid = Thread.currentThread().threadId()
        val prefix = "$time ${pid.toString().padStart(5)} ${tid.toString().padStart(5)} ${priorityChar(priority)} ${tag ?: "null"}: "
        // masked before it is kept anywhere: the buffer, app.log and the console all go into bug reports
        val text = LogMask.mask(msg ?: "null")
        for (part in text.split('\n')) {
            val line = prefix + part
            lines.addLast(line)
            if (size.incrementAndGet() > MAX_LINES) {
                lines.pollFirst()
                size.decrementAndGet()
            }
            echo?.println(line)
            if (fileWriter != null) fileQueue.offer(line)
        }
    }

    private val fileQueue = java.util.concurrent.LinkedBlockingQueue<String>(20_000)
    @Volatile private var fileWriter: Thread? = null

    /**
     * Also writes the lines to `app.log` in [dir] (a bug report needs what happened before the app was closed). Two files of at most 3 MB
     * (`app.log`, `app.log.1`), so it never grows; lines wait in a bounded queue and are written by one thread, a full queue drops lines.
     */
    @Synchronized
    fun startFile(dir: File, name: String = "app.log") {
        if (fileWriter != null) return
        runCatching { dir.mkdirs() }
        val file = File(dir, name)
        // what was logged before the file was opened (when main() began: the JVM's own start-up time) goes in first
        for (line in lines) fileQueue.offer(line)
        fileWriter = Thread({
            var out: java.io.Writer? = null
            var w: java.io.Writer
            try {
                if (file.exists() && file.length() > 0) runCatching { file.renameTo(File(dir, "$name.1").also { it.delete() }) }
                w = file.bufferedWriter(Charsets.UTF_8); out = w
                var written = 0L
                var lastFlush = System.currentTimeMillis()
                var dirty = false
                while (true) {
                    val line = if (dirty) {
                        fileQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } else {
                        // Zero idle wakeups when nothing is buffered for flush.
                        fileQueue.take()
                    }
                    if (line != null) {
                        w.write(line)
                        w.write("\n")
                        written += line.length + 1
                        dirty = true
                    }
                    val now = System.currentTimeMillis()
                    if (dirty && (line == null || now - lastFlush > 1000)) {
                        w.flush()
                        lastFlush = now
                        if (line == null) dirty = false
                    }
                    if (written > 3_000_000L) {
                        w.close()
                        File(dir, "$name.1").delete(); file.renameTo(File(dir, "$name.1"))
                        w = file.bufferedWriter(Charsets.UTF_8); out = w; written = 0; dirty = false
                    }
                }
            } catch (_: Throwable) {
                runCatching { out?.close() }
            }
        }, "LogFile").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    fun snapshot(): List<String> = lines.toList()

    fun clear() {
        lines.clear()
        size.set(0)
    }
}
