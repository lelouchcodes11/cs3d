package android.util

import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** As on Android, the caller serializes writes. Readers see the last committed file. */
open class AtomicFile(private val base: File) {
    private val pending = File(base.path + ".new")

    open fun getBaseFile(): File = base
    open fun getLastModifiedTime(): Long = base.lastModified()

    @Throws(IOException::class)
    open fun startWrite(): FileOutputStream {
        base.parentFile?.mkdirs()
        return FileOutputStream(pending)
    }

    open fun finishWrite(stream: FileOutputStream?) {
        if (stream == null) return
        try {
            stream.use { it.fd.sync() }
            try {
                Files.move(pending.toPath(), base.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(pending.toPath(), base.toPath(), REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            pending.delete()
            Log.e("AtomicFile", "Could not commit $base", e)
        }
    }

    open fun failWrite(stream: FileOutputStream?) {
        if (stream == null) return
        try {
            stream.close()
        } catch (e: IOException) {
            Log.w("AtomicFile", "Could not close $pending", e)
        } finally {
            pending.delete()
        }
    }

    @Throws(FileNotFoundException::class)
    open fun openRead(): FileInputStream = FileInputStream(base)

    @Throws(IOException::class)
    open fun readFully(): ByteArray = openRead().use { it.readBytes() }

    open fun delete() {
        pending.delete()
        base.delete()
    }

    override fun toString(): String = "AtomicFile[$base]"
}
