package com.lagradost.desktop.platform

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Reset app": what the next start deletes for each scope, and the guards against deleting a folder that is not the app's data folder */
class ResetAppTest {
    private lateinit var root: File
    private lateinit var data: File
    private lateinit var keep: File
    private var previousKeep: String? = null
    private var previousData: String? = null
    private var previousIpcPort: String? = null

    @BeforeTest
    fun setUp() {
        previousKeep = System.getProperty("cloudstream.keep")
        previousData = System.getProperty("cloudstream.data")
        previousIpcPort = System.getProperty("cloudstream.ipcport")
        root = File.createTempFile("resetapp", "").also { it.delete(); it.mkdirs() }
        data = File(root, "data").also { it.mkdirs() }
        keep = File(root, "keep").also { it.mkdirs() }
        System.setProperty("cloudstream.keep", keep.absolutePath)
        System.setProperty("cloudstream.data", data.absolutePath)
        MultiInstance.resetForTest()
        fill()
    }

    @AfterTest
    fun tearDown() {
        SingleInstanceIpc.stopServer()
        MultiInstance.resetForTest()
        if (previousKeep != null) System.setProperty("cloudstream.keep", previousKeep) else System.clearProperty("cloudstream.keep")
        if (previousData != null) System.setProperty("cloudstream.data", previousData) else System.clearProperty("cloudstream.data")
        if (previousIpcPort != null) System.setProperty("cloudstream.ipcport", previousIpcPort) else System.clearProperty("cloudstream.ipcport")
        root.deleteRecursively()
    }

    private fun fill() {
        File(data, "shared_prefs").mkdirs()
        File(data, "shared_prefs_host").mkdirs()
        File(data, "shared_prefs_runtime").mkdirs()
        File(data, "shared_prefs_host/com.lagradost.cloudstream3_preferences.xml").writeText("<map/>")
        File(data, "shared_prefs_host/rebuild_preference.xml").writeText("<map><string name=\"PLUGINS_KEY\">x</string></map>")
        File(data, "shared_prefs/com.lagradost.cloudstream3_preferences.xml").writeText("<map/>")
        File(data, "shared_prefs/com.lagradost.cloudstream3_preferences.xml.wal").writeBytes(byteArrayOf(1, 2, 3))
        File(data, "shared_prefs/com.lagradost.cloudstream3_preferences.lock").writeText("")
        File(data, "shared_prefs_runtime/com.lagradost.cloudstream3_preferences.xml.wal").writeBytes(byteArrayOf(1, 2, 3))
        File(data, "shared_prefs_runtime/com.lagradost.cloudstream3_preferences.lock").writeText("")
        File(data, "shared_prefs/rebuild_preference.xml").writeText("<map><string name=\"PLUGINS_KEY\">x</string></map>")
        File(data, "shared_prefs/rebuild_preference.xml.wal").writeBytes(byteArrayOf(4, 5, 6))
        File(data, "shared_prefs/rebuild_preference.lock").writeText("")
        File(data, "shared_prefs_runtime/rebuild_preference.xml.wal").writeBytes(byteArrayOf(4, 5, 6))
        File(data, "shared_prefs_runtime/rebuild_preference.lock").writeText("")
        File(data, "files").mkdirs()
        File(data, "files/graphics.txt").writeText("opengl")
        File(data, "window.properties").writeText("x=1")
        File(data, "logs").mkdirs()
        File(data, "logs/app.log").writeText("log")
        File(data, "web/profile").mkdirs()
        File(data, "web/profile/cookies").writeText("c")
        File(keep, "shared_prefs").mkdirs()
        File(keep, "shared_prefs/rebuild_preference.xml").writeText("<map/>")
    }

    private fun mark(scope: ResetApp.Scope) = File(data, "reset.pending").writeText(scope.name)

    @Test
    fun settingsResetKeepsTheUsersData() {
        mark(ResetApp.Scope.Settings)
        ResetApp.applyPending()
        assertFalse(File(data, "shared_prefs_host/com.lagradost.cloudstream3_preferences.xml").exists(), "the host settings file goes")
        assertFalse(File(data, "shared_prefs/com.lagradost.cloudstream3_preferences.xml").exists(), "the legacy settings file goes")
        assertFalse(File(data, "shared_prefs/com.lagradost.cloudstream3_preferences.xml.wal").exists(), "the legacy settings WAL goes")
        assertFalse(File(data, "shared_prefs/com.lagradost.cloudstream3_preferences.lock").exists(), "the legacy settings lock goes")
        assertFalse(File(data, "shared_prefs_runtime/com.lagradost.cloudstream3_preferences.xml.wal").exists(), "the runtime settings WAL goes")
        assertFalse(File(data, "shared_prefs_runtime/com.lagradost.cloudstream3_preferences.lock").exists(), "the runtime settings lock goes")
        assertFalse(File(data, "window.properties").exists())
        assertFalse(File(data, "files/graphics.txt").exists())
        assertTrue(File(data, "shared_prefs_host/rebuild_preference.xml").isFile, "host profiles, library, history and extensions stay")
        assertTrue(File(data, "shared_prefs/rebuild_preference.xml").isFile, "profiles, library, history and extensions stay")
        assertTrue(File(data, "shared_prefs/rebuild_preference.xml.wal").isFile, "rebuild_preference WAL stays")
        assertTrue(File(data, "shared_prefs/rebuild_preference.lock").isFile, "rebuild_preference lock stays")
        assertTrue(File(data, "shared_prefs_runtime/rebuild_preference.xml.wal").isFile, "runtime rebuild_preference WAL stays")
        assertTrue(File(data, "shared_prefs_runtime/rebuild_preference.lock").isFile, "runtime rebuild_preference lock stays")
        assertTrue(File(data, "web/profile/cookies").isFile)
        assertFalse(File(data, "reset.pending").exists(), "one attempt only")
    }

    @Test
    fun eraseEverythingStartsLikeAFirstInstall() {
        mark(ResetApp.Scope.Everything)
        ResetApp.applyPending()
        assertEquals(emptyList(), data.listFiles().orEmpty().toList(), "the data folder is empty")
        // the second copy that survives updates would bring the old settings back
        assertFalse(File(keep, "shared_prefs").exists())
    }

    @Test
    fun noMarkerMeansNothingIsDeleted() {
        ResetApp.applyPending()
        assertTrue(File(data, "shared_prefs/rebuild_preference.xml").isFile)
        assertTrue(File(keep, "shared_prefs/rebuild_preference.xml").isFile)
    }

    @Test
    fun anUnknownScopeIsIgnoredAndTheMarkerRemoved() {
        File(data, "reset.pending").writeText("Everything-and-more")
        ResetApp.applyPending()
        assertTrue(File(data, "shared_prefs/rebuild_preference.xml").isFile)
        assertFalse(File(data, "reset.pending").exists())
    }

    @Test
    fun onlyADataFolderIsWiped() {
        assertTrue(ResetApp.isSafeToWipe(data))
        val hostOnly = File(root, "host-only").also { File(it, "shared_prefs_host").mkdirs() }
        assertTrue(ResetApp.isSafeToWipe(hostOnly), "a data folder with shared_prefs_host/ is recognized")
        // the user's home, a drive root and a folder that is not an app data folder (no shared_prefs, shared_prefs_host, or files)
        assertFalse(ResetApp.isSafeToWipe(File(System.getProperty("user.home"))))
        assertFalse(ResetApp.isSafeToWipe(File(System.getProperty("user.home")).parentFile))
        assertFalse(ResetApp.isSafeToWipe(File("C:\\")))
        assertFalse(ResetApp.isSafeToWipe(root))
        assertFalse(ResetApp.isSafeToWipe(File(root, "missing")))
    }

    @Test
    fun aMarkerInAFolderThatIsNotADataFolderDeletesNothing() {
        val other = File(root, "documents").also { it.mkdirs() }
        File(other, "thesis.docx").writeText("precious")
        System.setProperty("cloudstream.data", other.absolutePath)
        File(other, "reset.pending").writeText(ResetApp.Scope.Everything.name)
        ResetApp.applyPending()
        assertTrue(File(other, "thesis.docx").isFile)
    }

    @Test
    fun resetAbortsWhenAnotherWindowHoldsABoundSlot() {
        ServerSocket(MultiInstance.portOf(2), 50, InetAddress.getByName("127.0.0.1")).use {
            assertFalse(ResetApp.canRequest(), "canRequest must fail while another window slot is bound")

            mark(ResetApp.Scope.Everything)
            ResetApp.applyPending()
            assertTrue(File(data, "shared_prefs/com.lagradost.cloudstream3_preferences.xml").isFile, "settings must stay intact")
            assertTrue(File(data, "shared_prefs/rebuild_preference.xml").isFile, "user data must stay intact")
            assertTrue(File(data, "files/graphics.txt").isFile)
            assertTrue(File(keep, "shared_prefs/rebuild_preference.xml").isFile, "keep backup must stay intact")
            assertFalse(File(data, "reset.pending").exists(), "pending marker is consumed")

            mark(ResetApp.Scope.Settings)
            ResetApp.applyPending()
            assertTrue(File(data, "shared_prefs/com.lagradost.cloudstream3_preferences.xml").isFile, "settings reset must also abort")
            assertTrue(File(data, "window.properties").isFile)
        }
    }

    @Test
    fun eraseEverythingRecreatesIpcTokenFileWhenServerIsBound() {
        val ipcPort = ServerSocket(0).use { it.localPort }
        System.setProperty("cloudstream.ipcport", ipcPort.toString())
        assertTrue(SingleInstanceIpc.startServer(ipcPort))
        val tokenFile = File(data, "ipc-$ipcPort.token")
        assertTrue(tokenFile.isFile, "token file must exist before reset")

        mark(ResetApp.Scope.Everything)
        ResetApp.applyPending()

        assertFalse(File(data, "shared_prefs").exists(), "user data must be wiped")
        assertFalse(File(keep, "shared_prefs").exists(), "keep backup must be wiped")
        assertTrue(tokenFile.isFile, "IPC token file must be recreated after wipe")
        assertEquals(listOf(tokenFile), data.listFiles().orEmpty().toList(), "only recreated IPC token file should exist")

        val got = CountDownLatch(1)
        var received: List<String> = emptyList()
        SingleInstanceIpc.setOnArgsReceived { received = it; got.countDown() }
        assertTrue(SingleInstanceIpc.sendArgsToExistingInstance(arrayOf("cloudstreamapp://after-reset"), targetPort = ipcPort))
        assertTrue(got.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("cloudstreamapp://after-reset"), received)
    }
}
