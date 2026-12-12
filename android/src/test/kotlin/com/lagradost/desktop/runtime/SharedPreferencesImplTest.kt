package com.lagradost.desktop.runtime

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Two windows of the app on one data folder: neither wipes what the other saved */
class SharedPreferencesImplTest {
    private fun folder(): File = java.nio.file.Files.createTempDirectory("prefs-test").toFile().also { it.deleteOnExit() }

    @Test
    fun folderKeysAreDetachedAndRespectAccountAndFolderBoundaries() {
        val prefs = SharedPreferencesImpl(File(folder(), "library.xml"))
        prefs.edit().putInt("0/watch/1", 1).putInt("0/watch/2", 2)
            .putInt("0/watch_later/3", 3).putInt("1/watch/4", 4).commit()
        val before = prefs.keysStartingWith("0/watch/")
        prefs.edit().remove("0/watch/1").putInt("0/watch/5", 5).commit()
        assertEquals(setOf("0/watch/1", "0/watch/2"), before.toSet())
        assertEquals(setOf("0/watch/2", "0/watch/5"), prefs.keysStartingWith("0/watch/").toSet())
        assertTrue(prefs.keysStartingWith("missing/").isEmpty())
        assertTrue(prefs.firstKeyStartingWith("0/watch/") in setOf("0/watch/2", "0/watch/5"))
        assertEquals("1/watch/4", prefs.firstKeyStartingWith("1/watch/"))
        assertNull(prefs.firstKeyStartingWith("missing/"))
    }

    @Test
    fun twoProcessesKeepEachOthersKeys() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "store.xml")
        val first = SharedPreferencesImpl(file)
        val second = SharedPreferencesImpl(file)
        // both have the (empty) file in memory, then each saves its own key
        first.edit().putString("a", "1").commit()
        second.edit().putString("b", "2").commit()
        // a third reader (a start of the app) sees both
        val reader = SharedPreferencesImpl(file)
        assertEquals("1", reader.getString("a", null))
        assertEquals("2", reader.getString("b", null))
    }

    @Test
    fun aRemovalDoesNotBringBackOrWipeOtherKeys() {
        val file = File(File(folder(), "shared_prefs"), "store.xml")
        val first = SharedPreferencesImpl(file)
        first.edit().putString("keep", "k").putString("gone", "g").commit()
        val second = SharedPreferencesImpl(file)
        assertEquals("g", second.getString("gone", null))
        second.edit().remove("gone").commit()
        first.edit().putString("later", "l").commit()
        val reader = SharedPreferencesImpl(file)
        assertEquals("k", reader.getString("keep", null))
        assertEquals("l", reader.getString("later", null))
        assertNull(reader.getString("gone", null))
        assertFalse(reader.contains("gone"))
    }

    @Test
    fun aChangeOfAnotherProcessIsTakenOver() {
        val file = File(File(folder(), "shared_prefs"), "store.xml")
        val first = SharedPreferencesImpl(file)
        first.edit().putInt("n", 1).commit()
        val second = SharedPreferencesImpl(file)
        second.edit().putInt("n", 2).commit()
        // the timer looks once a second
        var seen = first.getInt("n", 0)
        var tries = 0
        while (seen != 2 && tries++ < 40) {
            Thread.sleep(100)
            seen = first.getInt("n", 0)
        }
        assertEquals(2, seen)
    }

    @Test
    fun crashTruncatedWalTailIsIgnoredAndSubsequentAppendsRecover() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "store.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val writer = SharedPreferencesImpl(file)
        writer.edit().putString("base", "v0").commit()
        writer.edit().putString("k1", "v1").commit()
        writer.edit().putInt("k2", 42).commit()
        assertTrue(wal.isFile && wal.length() > 0L, "WAL should hold appended deltas")

        // Simulate abrupt crash leaving a truncated/corrupted tail record (partial header + garbage bytes)
        wal.appendBytes(byteArrayOf(0x57, 0x41, 0x4C, 0x31, 0x00, 0x00, 0x01, 0x00, 0x12, 0x34))

        val recovered = SharedPreferencesImpl(file)
        assertEquals("v0", recovered.getString("base", null))
        assertEquals("v1", recovered.getString("k1", null))
        assertEquals(42, recovered.getInt("k2", 0))

        // Appending after recovery must truncate the corrupt tail and remain readable by future instances
        recovered.edit().putString("k3", "after-crash").commit()
        val after = SharedPreferencesImpl(file)
        assertEquals("v1", after.getString("k1", null))
        assertEquals(42, after.getInt("k2", 0))
        assertEquals("after-crash", after.getString("k3", null))
    }

    @Test
    fun corruptedCrcTailIsIgnored() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "store.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val writer = SharedPreferencesImpl(file)
        writer.edit().putString("base", "ok").commit()
        writer.edit().putString("good", "yes").commit()
        val goodLen = wal.length().toInt()
        writer.edit().putString("bad", "corrupt").commit()

        // Flip a byte inside the second WAL record payload so its CRC32 fails
        val bytes = wal.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xFF).toByte()
        wal.writeBytes(bytes)

        val reader = SharedPreferencesImpl(file)
        assertEquals("ok", reader.getString("base", null))
        assertEquals("yes", reader.getString("good", null))
        assertNull(reader.getString("bad", null))
        assertTrue(goodLen > 0)
    }

    @Test
    fun concurrentMultiInstanceWalAppendsDoNotLoseKeys() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "concurrent.xml")
        val seed = SharedPreferencesImpl(file)
        seed.edit().putString("seed", "1").commit()

        val workers = 4
        val perWorker = 25
        val threads = (0 until workers).map { w ->
            Thread {
                val prefs = SharedPreferencesImpl(file)
                for (i in 0 until perWorker) {
                    prefs.edit().putInt("w${w}_k$i", i).commit()
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        val reader = SharedPreferencesImpl(file)
        assertEquals("1", reader.getString("seed", null))
        for (w in 0 until workers) {
            for (i in 0 until perWorker) {
                assertEquals(i, reader.getInt("w${w}_k$i", -1), "Missing key w${w}_k$i")
            }
        }
    }

    @Test
    fun automaticCompactionTriggersAtSizeThreshold() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "compact_size.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val prefs = SharedPreferencesImpl(file)
        prefs.edit().putString("init", "0").commit()

        val bigVal = "x".repeat(4096)
        var compacted = false
        for (i in 0 until 25) {
            prefs.edit().putString("k$i", bigVal).commit()
            if (wal.length() == 0L && i > 0) {
                compacted = true
                break
            }
        }
        assertTrue(compacted, "WAL should automatically compact once it exceeds COMPACT_MAX_BYTES")
        assertTrue(file.readText().contains("k0"), "Compacted XML must contain committed keys")
    }

    @Test
    fun automaticCompactionTriggersAtRecordThreshold() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "compact_records.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val prefs = SharedPreferencesImpl(file)
        prefs.edit().putInt("init", 0).commit()

        for (i in 1 until SharedPreferencesImpl.COMPACT_MAX_RECORDS) {
            prefs.edit().putInt("r", i).commit()
        }
        assertTrue(wal.length() > 0L, "WAL should still be non-empty just before record threshold")

        // The COMPACT_MAX_RECORDS-th WAL record should trigger compaction
        prefs.edit().putInt("r", SharedPreferencesImpl.COMPACT_MAX_RECORDS).commit()
        assertEquals(0L, wal.length(), "WAL should be truncated to 0 after record-threshold compaction")
        assertTrue(file.readText().contains("value=\"${SharedPreferencesImpl.COMPACT_MAX_RECORDS}\""))
    }

    @Test
    fun flushAllMaterializesWalIntoXmlAndTruncatesWal() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "flush_test.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val prefs = SharedPreferencesImpl(file)
        prefs.edit().putString("initial", "a").commit()
        prefs.edit().putString("latest", "from-wal").putLong("pos", 123456L).commit()
        assertTrue(wal.length() > 0L, "Delta should be in WAL before flushAll")
        assertFalse(file.readText().contains("from-wal"), "Base XML should not yet be rewritten")

        SharedPreferencesImpl.flushAll()

        assertEquals(0L, wal.length(), "WAL should be truncated after flushAll")
        val xml = file.readText()
        assertTrue(xml.contains("from-wal"), "Base XML must contain flushed WAL keys")
        assertTrue(xml.contains("123456"), "Base XML must contain flushed long value")
    }

    @Test
    fun tenSingleKeyCommitsOnTwoThousandKeyStoreWriteUnder16KbAndDoNotRewriteXml() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "rebuild_preference.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val prefs = SharedPreferencesImpl(file)

        // Seed a 2,000-key store (~348 KB XML)
        val payload = "v".repeat(120)
        val editor = prefs.edit()
        for (i in 0 until 2000) {
            editor.putString("0/bookmark/item_$i", "{\"id\":$i,\"data\":\"$payload\"}")
        }
        editor.commit()
        SharedPreferencesImpl.flushAll()
        assertTrue(file.length() > 250_000L, "Seeded XML should be large (${file.length()} bytes)")

        val xmlMtimeBefore = file.lastModified()
        val xmlLenBefore = file.length()
        val xmlBytesBefore = file.readBytes()

        for (i in 0 until 10) {
            prefs.edit().putLong("0/VIDEO_POS_DUR/12345", (i + 1) * 5000L).commit()
        }

        val walBytesWritten = wal.length()
        assertTrue(walBytesWritten > 0L, "Commits should be recorded in the WAL")
        assertTrue(walBytesWritten < 16 * 1024L, "10 single-key commits wrote $walBytesWritten bytes, expected < 16384")
        assertEquals(xmlMtimeBefore, file.lastModified(), "Base XML mtime should not change before compaction")
        assertEquals(xmlLenBefore, file.length(), "Base XML length should not change before compaction")
        assertTrue(xmlBytesBefore.contentEquals(file.readBytes()), "Base XML content should not be rewritten before compaction")

        val reader = SharedPreferencesImpl(file)
        assertEquals(50_000L, reader.getLong("0/VIDEO_POS_DUR/12345", -1L))
        assertEquals(2001, reader.all.size)
    }

    @Test
    fun allValueTypesIncludingLargeStringsRoundTripThroughWal() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "types.xml")
        val prefs = SharedPreferencesImpl(file)
        prefs.edit().putString("seed", "1").commit()

        val largeString = "L".repeat(80_000) // > 64 KB UTF-8 (exceeds DataOutputStream.writeUTF limit)
        prefs.edit()
            .putString("str", "hello\nworld & <xml>")
            .putBoolean("bool", true)
            .putInt("int", -99)
            .putLong("long", 9_876_543_210L)
            .putFloat("float", 3.5f)
            .putStringSet("set", setOf("a", "b", "c"))
            .commit()

        val reader = SharedPreferencesImpl(file)
        assertEquals("hello\nworld & <xml>", reader.getString("str", null))
        assertEquals(true, reader.getBoolean("bool", false))
        assertEquals(-99, reader.getInt("int", 0))
        assertEquals(9_876_543_210L, reader.getLong("long", 0L))
        assertEquals(3.5f, reader.getFloat("float", 0f))
        assertEquals(setOf("a", "b", "c"), reader.getStringSet("set", null))

        // Large string (> 64 KB) triggers compaction and round-trips cleanly
        prefs.edit().putString("big", largeString).commit()
        assertEquals(largeString, SharedPreferencesImpl(file).getString("big", null))
    }

    @Test
    fun manualExternalXmlEditWithUtf8BomIsDetected() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "manual.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val prefs = SharedPreferencesImpl(file)
        prefs.edit().putString("k", "from-app").commit()
        prefs.edit().putString("k", "from-wal").commit()
        assertTrue(wal.length() > 0L)

        // Simulate user manually editing the XML file with a UTF-8 BOM after the WAL write
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val xml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <string name=\"k\">edited-by-user</string>\n</map>\n"
        file.writeBytes(bom + xml.toByteArray(Charsets.UTF_8))
        file.setLastModified(wal.lastModified() + 5000L)

        val reader = SharedPreferencesImpl(file)
        assertEquals("edited-by-user", reader.getString("k", null))
    }

    @Test
    fun perFileLockIsUsedAndDeleteSharedPreferencesCleansCompanionFiles() {
        val prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        val root = folder()
        try {
            AndroidRuntime.init(root)
            val ctx = ContextImpl.create()
            val p1 = ctx.getSharedPreferences("alpha", 0)
            val p2 = ctx.getSharedPreferences("beta", 0)
            p1.edit().putString("a", "1").commit()
            p1.edit().putString("a", "2").commit()
            p2.edit().putString("b", "1").commit()

            val prefsDir = AndroidRuntime.sharedPrefsDir()
            val runtimeDir = AndroidRuntime.sharedPrefsRuntimeDir()
            assertTrue(File(runtimeDir, "alpha.lock").exists(), "Per-file lock should exist in shared_prefs_runtime for alpha")
            assertTrue(File(runtimeDir, "beta.lock").exists(), "Per-file lock should exist in shared_prefs_runtime for beta")
            assertFalse(File(prefsDir, "alpha.lock").exists(), "No .lock sidecar may be created inside shared_prefs/")
            assertFalse(File(prefsDir, "beta.lock").exists(), "No .lock sidecar may be created inside shared_prefs/")
            assertFalse(File(prefsDir, "alpha.xml.wal").exists(), "No .wal sidecar may be created inside shared_prefs/")
            assertFalse(File(root, ".prefs.lock").exists(), "Legacy global .prefs.lock must not be created")
            assertTrue(File(runtimeDir, "alpha.xml.wal").exists(), "WAL should exist in shared_prefs_runtime for alpha")

            assertTrue(ctx.deleteSharedPreferences("alpha"))
            assertFalse(File(prefsDir, "alpha.xml").exists())
            assertFalse(File(runtimeDir, "alpha.xml.wal").exists())
            assertFalse(File(runtimeDir, "alpha.lock").exists())
            // beta must remain untouched
            assertTrue(File(prefsDir, "beta.xml").exists())
        } finally {
            prevDataDir?.let { AndroidRuntime.init(it) }
        }
    }

    @Test
    fun legacySidecarsInSharedPrefsAreMigratedAndCleanedOnStartup() {
        val prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        val root = folder()
        try {
            val prefsDir = File(root, "shared_prefs").also { it.mkdirs() }
            val xmlFile = File(prefsDir, "legacy.xml")
            val writer = SharedPreferencesImpl(xmlFile)
            writer.edit().putString("base", "v0").commit()
            writer.edit().putString("from_wal", "migrated").commit()
            writer.closeAndUnregister()

            // Move WAL and lock back into legacy shared_prefs/ location to simulate pre-upgrade state
            val newWal = SharedPreferencesImpl.walFileFor(xmlFile)
            val newLock = SharedPreferencesImpl.lockFileFor(xmlFile)
            val legacyWal = File(prefsDir, "legacy.xml.wal")
            val legacyLock = File(prefsDir, "legacy.lock")
            assertTrue(newWal.isFile && newWal.length() > 0L)
            newWal.copyTo(legacyWal, overwrite = true)
            assertTrue(newWal.delete())
            if (newLock.exists()) newLock.delete()
            legacyLock.writeText("")

            AndroidRuntime.init(root)

            assertFalse(legacyWal.exists(), "Legacy .wal in shared_prefs/ must be migrated away on startup")
            assertFalse(legacyLock.exists(), "Legacy .lock in shared_prefs/ must be cleaned up on startup")
            assertTrue(newWal.isFile && newWal.length() > 0L, "Migrated WAL must exist in shared_prefs_runtime/")

            val reader = SharedPreferencesImpl(xmlFile)
            try {
                assertEquals("v0", reader.getString("base", null))
                assertEquals("migrated", reader.getString("from_wal", null))
            } finally {
                reader.closeAndUnregister()
            }
        } finally {
            prevDataDir?.let { AndroidRuntime.init(it) }
        }
    }

    private fun updateWalBaseHeader(wal: File, xml: File) {
        val bytes = wal.readBytes()
        val buf = java.nio.ByteBuffer.wrap(bytes)
        assertEquals(0x57414C42, buf.int, "Expected WALB base header")
        buf.putLong(xml.lastModified())
        buf.putLong(xml.length())
        wal.writeBytes(bytes)
    }

    @Test
    fun corruptBaseXmlDuringFullReloadWithNonEmptyWalAbortsWithoutWipingAndRecovers() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "corrupt_reload.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val prefs = SharedPreferencesImpl(file)
        try {
            prefs.edit()
                .putString("base_1", "v1")
                .putString("base_2", "v2")
                .commit()
            prefs.edit().putString("wal_1", "from-wal").commit()
            assertTrue(wal.isFile && wal.length() > 0L)

            val originalXml = file.readBytes()
            val corruptXml = "<map><string name=\"broken\">unterminated".toByteArray(Charsets.UTF_8)
            file.writeBytes(corruptXml)
            file.setLastModified(file.lastModified() + 2000L)
            updateWalBaseHeader(wal, file)
            val walBytesBefore = wal.readBytes()

            // refreshFromDisk() must catch IOException, keep in-memory state intact, and not throw
            prefs.refreshFromDisk()
            assertEquals("v1", prefs.getString("base_1", null))
            assertEquals("v2", prefs.getString("base_2", null))
            assertEquals("from-wal", prefs.getString("wal_1", null))

            // commit() must not wipe in-memory keys or overwrite disk; edit remains queued
            prefs.edit().putString("queued", "pending-val").commit()
            assertEquals("v1", prefs.getString("base_1", null))
            assertEquals("v2", prefs.getString("base_2", null))
            assertEquals("from-wal", prefs.getString("wal_1", null))
            assertEquals("pending-val", prefs.getString("queued", null))
            assertTrue(corruptXml.contentEquals(file.readBytes()), "Corrupt XML must not be overwritten with a wiped map on commit")
            assertTrue(walBytesBefore.contentEquals(wal.readBytes()), "WAL must not be truncated on aborted commit")

            // flushAndCompact() must also abort without overwriting XML or truncating WAL
            prefs.flushAndCompact()
            assertEquals("v1", prefs.getString("base_1", null))
            assertEquals("v2", prefs.getString("base_2", null))
            assertEquals("from-wal", prefs.getString("wal_1", null))
            assertEquals("pending-val", prefs.getString("queued", null))
            assertTrue(corruptXml.contentEquals(file.readBytes()), "Corrupt XML must not be overwritten on aborted flushAndCompact")
            assertTrue(wal.length() > 0L, "WAL must not be truncated on aborted flushAndCompact")

            // Once XML is readable again, flushAndCompact() recovers and persists base + WAL + queued edit
            file.writeBytes(originalXml)
            file.setLastModified(file.lastModified() + 4000L)
            updateWalBaseHeader(wal, file)

            prefs.flushAndCompact()
            assertEquals(0L, wal.length(), "WAL should be truncated after recovery compaction")

            val recovered = SharedPreferencesImpl(file)
            try {
                assertEquals("v1", recovered.getString("base_1", null))
                assertEquals("v2", recovered.getString("base_2", null))
                assertEquals("from-wal", recovered.getString("wal_1", null))
                assertEquals("pending-val", recovered.getString("queued", null))
            } finally {
                recovered.closeAndUnregister()
            }
        } finally {
            prefs.closeAndUnregister()
        }
    }

    @Test
    fun missingBaseXmlWithNonEmptyWalAbortsFullReloadWithoutWiping() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "missing_reload.xml")
        val wal = SharedPreferencesImpl.walFileFor(file)
        val prefs = SharedPreferencesImpl(file)
        try {
            prefs.edit()
                .putString("base_1", "v1")
                .putString("base_2", "v2")
                .commit()
            prefs.edit().putString("wal_1", "from-wal").commit()
            assertTrue(wal.isFile && wal.length() > 20L)

            val originalXml = file.readBytes()
            // Convert WAL to legacy format (no WALB header) so readWalFrom(0L) returns deltas while XML is missing
            val walWithoutBaseHeader = wal.readBytes().copyOfRange(20, wal.length().toInt())
            wal.writeBytes(walWithoutBaseHeader)
            assertTrue(file.delete())

            prefs.refreshFromDisk()
            assertEquals("v1", prefs.getString("base_1", null))
            assertEquals("v2", prefs.getString("base_2", null))
            assertEquals("from-wal", prefs.getString("wal_1", null))

            prefs.edit().putString("queued", "after-missing").commit()
            assertFalse(file.exists(), "Aborted commit must not write a wiped XML")
            assertTrue(wal.length() > 0L, "Aborted commit must not truncate WAL")

            prefs.flushAndCompact()
            assertFalse(file.exists(), "Aborted flushAndCompact must not write a wiped XML")
            assertTrue(wal.length() > 0L, "Aborted flushAndCompact must not truncate WAL")

            // Restore base XML and verify full recovery including queued edit
            file.writeBytes(originalXml)
            wal.setLastModified(file.lastModified() + 5000L)
            prefs.flushAndCompact()
            assertEquals(0L, wal.length(), "WAL should be truncated after recovery")

            val recovered = SharedPreferencesImpl(file)
            try {
                assertEquals("v1", recovered.getString("base_1", null))
                assertEquals("v2", recovered.getString("base_2", null))
                assertEquals("from-wal", recovered.getString("wal_1", null))
                assertEquals("after-missing", recovered.getString("queued", null))
            } finally {
                recovered.closeAndUnregister()
            }
        } finally {
            prefs.closeAndUnregister()
        }
    }

    @Test
    fun withFileLockSerializesConcurrentAccess() {
        val dir = File(folder(), "shared_prefs")
        val file = File(dir, "locked.xml")
        val enteredFirst = java.util.concurrent.CountDownLatch(1)
        val releaseFirst = java.util.concurrent.CountDownLatch(1)
        val secondEnteredWhileFirstHeld = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstHolding = java.util.concurrent.atomic.AtomicBoolean(false)
        val secondDone = java.util.concurrent.CountDownLatch(1)

        val t1 = Thread {
            SharedPreferencesImpl.withFileLock(file) {
                firstHolding.set(true)
                enteredFirst.countDown()
                releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS)
                firstHolding.set(false)
            }
        }
        val t2 = Thread {
            enteredFirst.await(5, java.util.concurrent.TimeUnit.SECONDS)
            SharedPreferencesImpl.withFileLock(file) {
                if (firstHolding.get()) secondEnteredWhileFirstHeld.set(true)
            }
            secondDone.countDown()
        }
        t1.start()
        t2.start()
        assertTrue(enteredFirst.await(5, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(100)
        assertFalse(secondDone.count == 0L, "Second thread must block while first holds withFileLock")
        releaseFirst.countDown()
        t1.join(5000)
        t2.join(5000)
        assertTrue(secondDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(secondEnteredWhileFirstHeld.get(), "withFileLock must provide mutual exclusion")
    }

    @Test
    fun hostPreferencesRouteToHostDirAndKeepSidecarsInRuntimeDir() {
        assertTrue(SharedPreferencesImpl.isHostPreferenceName("com.lagradost.cloudstream3_preferences"))
        assertTrue(SharedPreferencesImpl.isHostPreferenceName("COM.LAGRADOST.CLOUDSTREAM3_PREFERENCES.XML"))
        assertTrue(SharedPreferencesImpl.isHostPreferenceName("rebuild_preference"))
        assertTrue(SharedPreferencesImpl.isHostPreferenceName("Rebuild_Preference.xml"))
        assertFalse(SharedPreferencesImpl.isHostPreferenceName("ultima_prefs"))
        assertFalse(SharedPreferencesImpl.isHostPreferenceName("ultima_prefs.xml"))

        val prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        val root = folder()
        val ctx = ContextImpl.create()
        try {
            AndroidRuntime.init(root)
            val mainPrefs = ctx.getSharedPreferences("com.lagradost.cloudstream3_preferences", 0)
            val rebuildPrefs = ctx.getSharedPreferences("Rebuild_Preference", 0)
            val extPrefs = ctx.getSharedPreferences("ultima_prefs", 0)
            assertTrue(rebuildPrefs === ctx.getSharedPreferences("REBUILD_PREFERENCE.xml", 0))
            assertTrue(extPrefs === ctx.getSharedPreferences("ultima_prefs", 0))

            mainPrefs.edit().putString("theme", "dark").commit()
            mainPrefs.edit().putString("theme", "amoled").commit()
            rebuildPrefs.edit().putString("PLUGINS_KEY", "[]").commit()
            rebuildPrefs.edit().putString("REPOSITORIES_KEY", "[]").commit()
            extPrefs.edit().putString("sync_key", "abc").commit()

            val prefsDir = AndroidRuntime.sharedPrefsDir()
            val hostDir = AndroidRuntime.hostSharedPrefsDir()
            val runtimeDir = AndroidRuntime.sharedPrefsRuntimeDir()

            assertTrue(File(hostDir, "com.lagradost.cloudstream3_preferences.xml").isFile)
            assertTrue(File(hostDir, "rebuild_preference.xml").isFile)
            assertFalse(File(prefsDir, "com.lagradost.cloudstream3_preferences.xml").exists())
            assertFalse(File(prefsDir, "rebuild_preference.xml").exists())
            assertTrue(File(prefsDir, "ultima_prefs.xml").isFile)

            // Sidecars for both host and extension stores must live in shared_prefs_runtime/
            assertTrue(File(runtimeDir, "com.lagradost.cloudstream3_preferences.xml.wal").isFile)
            assertTrue(File(runtimeDir, "com.lagradost.cloudstream3_preferences.lock").isFile)
            assertTrue(File(runtimeDir, "rebuild_preference.xml.wal").isFile)
            assertTrue(File(runtimeDir, "rebuild_preference.lock").isFile)
            assertFalse(File(hostDir, "rebuild_preference.xml.wal").exists())
            assertFalse(File(hostDir, "rebuild_preference.lock").exists())

            // Scanning shared_prefs/ must only enumerate extension XML files
            assertEquals(listOf("ultima_prefs.xml"), prefsDir.list()?.sorted())

            // deleteSharedPreferences cleans up host XML, runtime sidecars, and any legacy copy
            File(prefsDir, "rebuild_preference.xml").writeText("<map/>")
            assertTrue(ctx.deleteSharedPreferences("rebuild_preference"))
            assertFalse(File(hostDir, "rebuild_preference.xml").exists())
            assertFalse(File(prefsDir, "rebuild_preference.xml").exists())
            assertFalse(File(runtimeDir, "rebuild_preference.xml.wal").exists())
            assertFalse(File(runtimeDir, "rebuild_preference.lock").exists())
        } finally {
            ctx.deleteSharedPreferences("com.lagradost.cloudstream3_preferences")
            ctx.deleteSharedPreferences("rebuild_preference")
            ctx.deleteSharedPreferences("ultima_prefs")
            prevDataDir?.let { AndroidRuntime.init(it) }
        }
    }

    @Test
    fun legacyHostPrefsAreMigratedOnStartupAndExistingHostCopyWins() {
        val prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        val root = folder()
        try {
            val prefsDir = File(root, "shared_prefs").also { it.mkdirs() }
            val legacyMain = File(prefsDir, "com.lagradost.cloudstream3_preferences.xml")
            val mainWriter = SharedPreferencesImpl(legacyMain)
            mainWriter.edit().putString("base", "v1").commit()
            mainWriter.edit().putString("wal_key", "from-legacy-wal").commit()
            mainWriter.closeAndUnregister()
            // Move WAL back to legacy shared_prefs/ to simulate pre-upgrade state
            val mainNewWal = SharedPreferencesImpl.walFileFor(legacyMain)
            val mainLegacyWal = File(prefsDir, "com.lagradost.cloudstream3_preferences.xml.wal")
            mainNewWal.copyTo(mainLegacyWal, overwrite = true)
            assertTrue(mainNewWal.delete())

            // Simulate both legacy and already-migrated copies of rebuild_preference.xml existing
            val hostDir = File(root, SharedPreferencesImpl.HOST_PREFS_DIR_NAME).also { it.mkdirs() }
            val existingHostRebuild = File(hostDir, "rebuild_preference.xml")
            val hostWriter = SharedPreferencesImpl(existingHostRebuild)
            hostWriter.edit().putString("source", "migrated-host").commit()
            hostWriter.closeAndUnregister()

            val legacyRebuild = File(prefsDir, "rebuild_preference.xml")
            legacyRebuild.writeText("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <string name=\"source\">stale-legacy</string>\n</map>\n")

            // Extension preference file must remain in shared_prefs/
            val extXml = File(prefsDir, "extension_only.xml")
            extXml.writeText("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <string name=\"k\">v</string>\n</map>\n")

            AndroidRuntime.init(root)

            assertFalse(legacyMain.exists(), "Legacy main prefs XML must be moved out of shared_prefs/")
            assertFalse(mainLegacyWal.exists(), "Legacy main prefs WAL must be moved out of shared_prefs/")
            assertFalse(legacyRebuild.exists(), "Duplicate legacy rebuild_preference.xml must be removed from shared_prefs/")
            assertEquals(listOf("extension_only.xml"), prefsDir.list()?.sorted())

            val migratedMain = SharedPreferencesImpl(File(hostDir, "com.lagradost.cloudstream3_preferences.xml"))
            val keptRebuild = SharedPreferencesImpl(existingHostRebuild)
            try {
                assertEquals("v1", migratedMain.getString("base", null))
                assertEquals("from-legacy-wal", migratedMain.getString("wal_key", null))
                assertEquals("migrated-host", keptRebuild.getString("source", null))
            } finally {
                migratedMain.closeAndUnregister()
                keptRebuild.closeAndUnregister()
            }
        } finally {
            prevDataDir?.let { AndroidRuntime.init(it) }
        }
    }
}

/** A sync extension that lists the folder while the app saves must never find the profile missing */
class SharedPreferencesNeverMissingTest {
    @Test
    fun theFileIsThereWhileItIsReplaced() {
        val dir = java.nio.file.Files.createTempDirectory("prefs-test2").toFile().also { it.deleteOnExit() }
        val file = File(File(dir, "shared_prefs"), "store.xml")
        val prefs = SharedPreferencesImpl(file)
        prefs.edit().putString("first", "x").commit()
        assertTrue(file.exists())
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val missing = java.util.concurrent.atomic.AtomicInteger(0)
        val watcher = Thread {
            while (running.get()) { if (!file.exists()) missing.incrementAndGet() }
        }.also { it.start() }
        for (i in 0 until 400) prefs.edit().putInt("n", i).putString("pad", "p".repeat(2000)).commit()
        running.set(false)
        watcher.join()
        assertEquals(0, missing.get(), "the preferences file was missing ${missing.get()} times while it was written")
    }
}
