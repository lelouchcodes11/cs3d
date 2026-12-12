package com.lagradost.desktop.platform

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The copy of the settings outside the data folder: put back into a fresh data folder of another version, never over settings and never for the same version */
class DataKeepTest {
    private lateinit var root: File
    private lateinit var keep: File

    @BeforeTest
    fun setUp() {
        root = File.createTempFile("datakeep", "").also { it.delete(); it.mkdirs() }
        keep = File(root, "keep").also { it.mkdirs() }
        // the folder is read once per run: every test of this class uses the same place, emptied before each one
        System.setProperty("cloudstream.keep", keep.absolutePath)
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun keepSettings(version: String) {
        File(keep, "shared_prefs").mkdirs()
        File(keep, "shared_prefs/rebuild_preference.xml").writeText("<map><string name=\"REPOSITORIES_KEY\">[]</string></map>")
        File(keep, "shared_prefs/Other.xml").writeText("<map/>")
        File(keep, "version.txt").writeText(version)
    }

    @Test
    fun aFreshDataFolderOfAnotherVersionGetsTheSettingsBack() {
        keepSettings("0.0.1")
        val data = File(root, "data").also { it.mkdirs() }
        DataKeep.restoreIfFresh(data)
        assertTrue(File(data, "shared_prefs_host/rebuild_preference.xml").exists(), "legacy host prefs must restore into shared_prefs_host/")
        assertFalse(File(data, "shared_prefs/rebuild_preference.xml").exists(), "host prefs must not restore into shared_prefs/")
        assertTrue(File(data, "shared_prefs/Other.xml").exists())
    }

    @Test
    fun theSameVersionIsNotRestored() {
        keepSettings(com.lagradost.desktop.AppInfo.version)
        val data = File(root, "data").also { it.mkdirs() }
        DataKeep.restoreIfFresh(data)
        assertFalse(File(data, "shared_prefs_host/rebuild_preference.xml").exists())
        assertFalse(File(data, "shared_prefs/rebuild_preference.xml").exists())
    }

    @Test
    fun settingsThatAreThereAreNeverTouched() {
        keepSettings("0.0.1")
        val data = File(root, "data").also { it.mkdirs() }
        File(data, "shared_prefs").mkdirs()
        File(data, "shared_prefs/rebuild_preference.xml").writeText("mine")
        DataKeep.restoreIfFresh(data)
        assertEquals("mine", File(data, "shared_prefs/rebuild_preference.xml").readText())
        assertFalse(File(data, "shared_prefs/Other.xml").exists())
    }

    @Test
    fun existingHostPrefsInSharedPrefsHostAreNeverTouched() {
        keepSettings("0.0.1")
        val data = File(root, "data").also { it.mkdirs() }
        File(data, "shared_prefs_host").mkdirs()
        File(data, "shared_prefs_host/rebuild_preference.xml").writeText("mine-host")
        DataKeep.restoreIfFresh(data)
        assertEquals("mine-host", File(data, "shared_prefs_host/rebuild_preference.xml").readText())
        assertFalse(File(data, "shared_prefs/Other.xml").exists())
    }

    @Test
    fun nothingKeptMeansNothingRestored() {
        val data = File(root, "data").also { it.mkdirs() }
        DataKeep.restoreIfFresh(data)
        assertFalse(File(data, "shared_prefs").exists())
        assertFalse(File(data, "shared_prefs_host").exists())
    }

    @Test
    fun prefsBackupSnapshotAndDataKeepMirrorContainLatestWalCommittedKeys() {
        val prevDataProp = System.getProperty("cloudstream.data")
        val prevDataDir = if (com.lagradost.desktop.runtime.AndroidRuntime.isInitialized) com.lagradost.desktop.runtime.AndroidRuntime.dataDir else null
        System.clearProperty("cloudstream.data")
        try {
            val data = File(root, "data").also { it.mkdirs() }
            com.lagradost.desktop.runtime.AndroidRuntime.init(data)
            val prefsFile = File(data, "shared_prefs_host/rebuild_preference.xml")
            val prefs = com.lagradost.desktop.runtime.SharedPreferencesImpl(prefsFile)
            prefs.edit()
                .putString("PLUGINS_KEY", "[{\"name\":\"demo\"}]")
                .putString("REPOSITORIES_KEY", "[{\"url\":\"https://example.test\"}]")
                .commit()
            // Subsequent single-key commit lands in rebuild_preference.xml.wal (in shared_prefs_runtime/) only
            prefs.edit().putLong("0/VIDEO_POS_DUR/42", 98765L).commit()
            val wal = com.lagradost.desktop.runtime.SharedPreferencesImpl.walFileFor(prefsFile)
            assertFalse(File(data, "shared_prefs/rebuild_preference.xml.wal").exists(), "WAL must not live in shared_prefs/")
            assertFalse(File(data, "shared_prefs_host/rebuild_preference.xml.wal").exists(), "WAL must not live in shared_prefs_host/")
            assertTrue(wal.isFile && wal.length() > 0L, "Expected latest commit to be in WAL before backup")

            // Also create an extension preference file in shared_prefs/
            val extFile = File(data, "shared_prefs/ext_plugin.xml")
            val extPrefs = com.lagradost.desktop.runtime.SharedPreferencesImpl(extFile)
            extPrefs.edit().putString("token", "ext-val").commit()

            PrefsBackup.snapshotNow("wal-backup-test")

            assertEquals(0L, wal.length(), "flushAll during snapshotNow should compact and truncate WAL")
            val backupDir = File(data, "backups").listFiles { f -> f.isDirectory && f.name.startsWith("prefs-") }?.singleOrNull()
            assertTrue(backupDir != null, "Expected PrefsBackup snapshot folder")
            val snapXml = File(backupDir, "rebuild_preference.xml")
            assertTrue(snapXml.isFile, "Expected rebuild_preference.xml in PrefsBackup snapshot")
            assertEquals(98765L, com.lagradost.desktop.runtime.SharedPreferencesImpl(snapXml).getLong("0/VIDEO_POS_DUR/42", -1L))
            val snapExtXml = File(backupDir, "ext_plugin.xml")
            assertTrue(snapExtXml.isFile, "Expected ext_plugin.xml in PrefsBackup snapshot")
            assertEquals("ext-val", com.lagradost.desktop.runtime.SharedPreferencesImpl(snapExtXml).getString("token", null))

            val mirrorXml = File(keep, "shared_prefs_host/rebuild_preference.xml")
            assertTrue(mirrorXml.isFile, "Expected rebuild_preference.xml in DataKeep shared_prefs_host mirror")
            assertEquals(98765L, com.lagradost.desktop.runtime.SharedPreferencesImpl(mirrorXml).getLong("0/VIDEO_POS_DUR/42", -1L))
            val mirrorExtXml = File(keep, "shared_prefs/ext_plugin.xml")
            assertTrue(mirrorExtXml.isFile, "Expected ext_plugin.xml in DataKeep shared_prefs mirror")
            assertEquals("ext-val", com.lagradost.desktop.runtime.SharedPreferencesImpl(mirrorExtXml).getString("token", null))
        } finally {
            if (prevDataProp != null) System.setProperty("cloudstream.data", prevDataProp)
            prevDataDir?.let { com.lagradost.desktop.runtime.AndroidRuntime.init(it) }
        }
    }
}
