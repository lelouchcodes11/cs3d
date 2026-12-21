package android.util

import kotlin.io.path.createTempDirectory
import kotlin.test.*

class AtomicFileTest {
    @Test fun readersOnlySeeFinishedWrites() {
        val dir = createTempDirectory("atomicfile").toFile()
        try {
            val base = dir.resolve("nested/cache")
            val file = AtomicFile(base)
            assertEquals(base, file.getBaseFile())
            file.finishWrite(file.startWrite().apply { write(1) })
            val next = file.startWrite().apply { write(2) }
            assertContentEquals(byteArrayOf(1), file.readFully())
            file.failWrite(next)
            assertContentEquals(byteArrayOf(1), file.readFully())
            file.finishWrite(file.startWrite().apply { write(3) })
            assertContentEquals(byteArrayOf(3), file.readFully())
            assertEquals(base.lastModified(), file.getLastModifiedTime())
            file.delete()
            assertFalse(base.exists())
            assertTrue(base.parentFile.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
