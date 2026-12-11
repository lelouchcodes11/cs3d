package com.lagradost.desktop.platform

import androidx.preference.PreferenceManager
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.torrent.TorrentEngine
import com.lagradost.desktop.torrent.TorrentException
import com.sun.jna.Pointer
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import torrServer.TorrServer
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies Windows process confinement both via deterministic fail-closed unit tests (all OSes) and
 * real Windows process integration tests (Windows hosts).
 */
class ProcessConfineTest {
    private lateinit var root: File
    private val originalBackend = ProcessConfine.backend
    private val originalIsWindows = ProcessConfine.isWindowsProvider
    private val originalTorrServerIsWindows = TorrServer.isWindowsProvider
    private val originalTorrServerBinary = TorrServer.binaryProvider

    @BeforeTest
    fun setUp() {
        root = File.createTempFile("confine", "").also { it.delete(); it.mkdirs() }
    }

    @AfterTest
    fun tearDown() {
        ProcessConfine.backend = originalBackend
        ProcessConfine.isWindowsProvider = originalIsWindows
        TorrServer.isWindowsProvider = originalTorrServerIsWindows
        TorrServer.binaryProvider = originalTorrServerBinary
        if (::root.isInitialized) root.deleteRecursively()
    }

    private class FakeWin32Backend : ProcessConfine.Win32Backend {
        val calls = ArrayList<String>()
        val openHandles = LinkedHashSet<Long>()
        val closedHandles = ArrayList<Long>()
        val labeledFolders = HashSet<String>()

        var failApplyLabel = false
        var failVerifyAfterApply = false
        var failCreateProcess = false
        var failCreateJob = false
        var failExtendedLimits = false
        var failUiRestrictions = false
        var failAssignJob = false
        var failOpenToken = false
        var failSetIntegrity = false
        var failResumeThread = false

        var lastCreationFlags = 0
        var lastExtendedLimitFlags = 0
        var lastActiveProcessLimit = 0
        var lastUiRestrictions = 0
        var lastIntegritySid: String? = null
        var terminatedProcesses = ArrayList<Long>()
        var processAlive = true

        private var nextHandle = 0x1000L
        private var nextPid = 4200

        private fun allocHandle(): Pointer {
            val id = nextHandle
            nextHandle += 4L
            openHandles += id
            return Pointer.createConstant(id)
        }

        override fun hasLowIntegrityLabel(folder: File): Boolean {
            calls += "hasLowIntegrityLabel:${folder.name}"
            return folder.canonicalPath in labeledFolders
        }

        override fun applyLowIntegrityLabel(folder: File): Boolean {
            calls += "applyLowIntegrityLabel:${folder.name}"
            if (failApplyLabel) return false
            if (!failVerifyAfterApply) {
                labeledFolders += folder.canonicalPath
            }
            return true
        }

        override fun createSuspendedProcess(commandLine: String, workingDir: File, creationFlags: Int): ProcessConfine.CreatedProcess {
            calls += "createSuspendedProcess"
            lastCreationFlags = creationFlags
            if (failCreateProcess) throw ProcessConfine.ConfinementException("simulated CreateProcessW failure")
            return ProcessConfine.CreatedProcess(allocHandle(), allocHandle(), nextPid++)
        }

        override fun createJobObject(): Pointer? {
            calls += "createJobObject"
            return if (failCreateJob) null else allocHandle()
        }

        override fun setJobExtendedLimits(job: Pointer, limitFlags: Int, activeProcessLimit: Int): Boolean {
            calls += "setJobExtendedLimits"
            lastExtendedLimitFlags = limitFlags
            lastActiveProcessLimit = activeProcessLimit
            return !failExtendedLimits
        }

        override fun setJobUiRestrictions(job: Pointer, uiRestrictions: Int): Boolean {
            calls += "setJobUiRestrictions"
            lastUiRestrictions = uiRestrictions
            return !failUiRestrictions
        }

        override fun assignProcessToJobObject(job: Pointer, process: Pointer): Boolean {
            calls += "assignProcessToJobObject"
            return !failAssignJob
        }

        override fun openProcessToken(process: Pointer, access: Int): Pointer? {
            calls += "openProcessToken"
            return if (failOpenToken) null else allocHandle()
        }

        override fun setTokenIntegrityLevel(token: Pointer, sidString: String): Boolean {
            calls += "setTokenIntegrityLevel:$sidString"
            lastIntegritySid = sidString
            return !failSetIntegrity
        }

        override fun resumeThread(thread: Pointer): Int {
            calls += "resumeThread"
            return if (failResumeThread) -1 else 1
        }

        override fun terminateProcess(process: Pointer, exitCode: Int): Boolean {
            calls += "terminateProcess"
            terminatedProcesses += Pointer.nativeValue(process)
            processAlive = false
            return true
        }

        override fun getExitCodeProcess(process: Pointer): Int? =
            if (processAlive) ProcessConfine.STILL_ACTIVE else 0

        override fun waitForSingleObject(handle: Pointer, millis: Int): Int =
            if (processAlive) 258 else ProcessConfine.WAIT_OBJECT_0

        override fun closeHandle(handle: Pointer): Boolean {
            val id = Pointer.nativeValue(handle)
            calls += "closeHandle:$id"
            assertTrue(openHandles.remove(id), "attempted to double-close or close unknown handle $id")
            closedHandles += id
            return true
        }

        override fun lastError(): Int = 5
    }

    private fun installFakeBackend(): FakeWin32Backend {
        val fake = FakeWin32Backend()
        ProcessConfine.isWindowsProvider = { true }
        ProcessConfine.backend = fake
        return fake
    }

    @Test
    fun sha256OfAFile() {
        val f = File(root, "a.txt").also { it.writeText("abc") }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", ProcessConfine.sha256(f))
    }

    @Test
    fun formatCommandLineQuotesSpacesQuotesAndTrailingBackslashes() {
        val formatted = ProcessConfine.formatCommandLine(
            listOf("C:\\Program Files\\TorrServer.exe", "-d", "C:\\My Data\\", "--arg", "a\"b", "")
        )
        assertEquals(
            "\"C:\\Program Files\\TorrServer.exe\" -d \"C:\\My Data\\\\\" --arg \"a\\\"b\" \"\"",
            formatted,
        )
    }

    @Test
    fun prepareFolderVerifiesOsLabelInsteadOfTrustingMarkerFile() {
        val fake = installFakeBackend()
        val folder = File(root, "data").also { it.mkdirs() }
        // Even if a stale .marked-low file exists on disk, prepareFolder must check the OS label
        File(folder, ".marked-low").writeText("stale marker")

        assertTrue(ProcessConfine.prepareFolder(folder))
        assertEquals(
            listOf("hasLowIntegrityLabel:data", "applyLowIntegrityLabel:data", "hasLowIntegrityLabel:data"),
            fake.calls,
        )

        // If icacls runs but OS verification still reports missing label, prepareFolder fails closed
        fake.calls.clear()
        fake.labeledFolders.clear()
        fake.failVerifyAfterApply = true
        assertFalse(ProcessConfine.prepareFolder(folder))
    }

    @Test
    fun launchConfinedAppliesJobAndLowIntegrityBeforeResumeAndClosesAllHandlesOnDestroy() {
        val fake = installFakeBackend()
        val dataDir = File(root, "data").also { it.mkdirs() }
        val cacheDir = File(root, "cache").also { it.mkdirs() }

        repeat(3) {
            fake.calls.clear()
            fake.processAlive = true
            val proc = ProcessConfine.launchConfined(
                command = listOf("C:\\TorrServer.exe", "-p", "8097"),
                workingDir = root,
                writableFolders = listOf(dataDir, cacheDir),
            )

            // Verify suspended + no-window + extended startup flags
            val expectedFlags = ProcessConfine.EXTENDED_STARTUPINFO_PRESENT or
                ProcessConfine.CREATE_NO_WINDOW or
                ProcessConfine.CREATE_SUSPENDED
            assertEquals(expectedFlags, fake.lastCreationFlags)

            // Verify job limits and integrity SID
            assertEquals(
                ProcessConfine.LIMIT_KILL_ON_JOB_CLOSE or ProcessConfine.LIMIT_ACTIVE_PROCESS,
                fake.lastExtendedLimitFlags,
            )
            assertEquals(1, fake.lastActiveProcessLimit)
            assertEquals(ProcessConfine.UI_ALL, fake.lastUiRestrictions)
            assertEquals(ProcessConfine.LOW_INTEGRITY_SID, fake.lastIntegritySid)

            // Verify strict ordering: folder checks -> create suspended -> job setup/assign -> token lower -> resume
            val createIdx = fake.calls.indexOf("createSuspendedProcess")
            val assignIdx = fake.calls.indexOf("assignProcessToJobObject")
            val lowerIdx = fake.calls.indexOf("setTokenIntegrityLevel:${ProcessConfine.LOW_INTEGRITY_SID}")
            val resumeIdx = fake.calls.indexOf("resumeThread")
            assertTrue(createIdx > 0, "writable folders must be verified before CreateProcessW")
            assertTrue(createIdx < assignIdx && assignIdx < lowerIdx && lowerIdx < resumeIdx, "order: ${fake.calls}")

            // Only process + job handles remain open while running (thread & token closed)
            assertEquals(2, fake.openHandles.size)
            assertTrue(proc.isAlive())
            assertNull(proc.exitCode())

            // destroy() closes process + job handles and is idempotent
            proc.destroy()
            proc.destroy()
            assertFalse(proc.isAlive())
            assertNull(proc.exitCode())
            assertTrue(fake.openHandles.isEmpty(), "expected zero leaked handles, remaining: ${fake.openHandles}")
        }
    }

    @Test
    fun launchConfinedFailsClosedOnFolderLabelingFailure() {
        val fake = installFakeBackend()
        fake.failApplyLabel = true
        val dataDir = File(root, "data").also { it.mkdirs() }

        assertFailsWith<ProcessConfine.ConfinementException> {
            ProcessConfine.launchConfined(listOf("TorrServer.exe"), root, listOf(dataDir))
        }
        assertFalse("createSuspendedProcess" in fake.calls)
        assertTrue(fake.openHandles.isEmpty())
    }

    @Test
    fun launchConfinedFailsClosedAndCleansUpHandlesOnEveryWin32FailureStep() {
        val scenarios = listOf(
            "createJobObject" to { f: FakeWin32Backend -> f.failCreateJob = true },
            "setJobExtendedLimits" to { f: FakeWin32Backend -> f.failExtendedLimits = true },
            "setJobUiRestrictions" to { f: FakeWin32Backend -> f.failUiRestrictions = true },
            "assignProcessToJobObject" to { f: FakeWin32Backend -> f.failAssignJob = true },
            "openProcessToken" to { f: FakeWin32Backend -> f.failOpenToken = true },
            "setTokenIntegrityLevel" to { f: FakeWin32Backend -> f.failSetIntegrity = true },
            "resumeThread" to { f: FakeWin32Backend -> f.failResumeThread = true },
        )

        val dataDir = File(root, "data").also { it.mkdirs() }
        for ((name, configure) in scenarios) {
            val fake = installFakeBackend()
            configure(fake)
            assertFailsWith<ProcessConfine.ConfinementException>("expected failure for $name") {
                ProcessConfine.launchConfined(listOf("TorrServer.exe"), root, listOf(dataDir))
            }
            assertEquals(1, fake.terminatedProcesses.size, "process must be terminated on $name failure")
            if (name != "resumeThread") {
                assertFalse("resumeThread" in fake.calls, "ResumeThread must not run on $name failure")
            }
            assertTrue(fake.openHandles.isEmpty(), "leaked handles on $name failure: ${fake.openHandles}")
        }
    }

    @Test
    fun torrentEngineEnsureRunningPropagatesTorrentExceptionWhenConfinementFails() {
        if (!AndroidRuntime.isInitialized) {
            AndroidRuntime.init(File(root, "runtime").also { it.mkdirs() })
        }
        if (runCatching { AndroidRuntime.context }.isFailure) {
            AndroidRuntime.startApplication(android.app.Application())
        }
        val binary = TorrentEngine.binary
        binary.parentFile.mkdirs()
        // Sparse 31 MB file so TorrentEngine.installed passes without writing 31 MB to disk
        RandomAccessFile(binary, "rw").use { it.setLength(31L * 1024 * 1024) }
        val sha = ProcessConfine.sha256(binary)
        PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit()
            .putBoolean("desktop_torrent_enabled", true)
            .putString("desktop_torrent_version", "MatriX.150")
            .putString("desktop_torrent_sha256", sha)
            .commit()
        TorrentEngine.reloadForTest()

        val fake = installFakeBackend()
        fake.failSetIntegrity = true

        try {
            val ex = assertFailsWith<TorrentException> {
                runBlocking { TorrentEngine.ensureRunning() }
            }
            assertTrue(ex.message.orEmpty().contains("sandbox", ignoreCase = true), "unexpected message: ${ex.message}")
            assertEquals(1, fake.terminatedProcesses.size)
            assertFalse("resumeThread" in fake.calls)
            assertTrue(fake.openHandles.isEmpty())
        } finally {
            binary.delete()
        }
    }

    @Test
    fun torrServerStartReturnsMinusOneWhenWindowsConfinementFails() {
        val fake = installFakeBackend()
        fake.failAssignJob = true
        val config = File(root, "torrserver-cfg").also { it.mkdirs() }
        val dummyExe = File(root, "TorrServer-windows-amd64.exe").also { it.writeText("MZ") }

        TorrServer.isWindowsProvider = { true }
        TorrServer.binaryProvider = { dummyExe }

        val port = TorrServer.startTorrentServer(config.absolutePath, 0)
        assertEquals(-1L, port)
        assertEquals(1, fake.terminatedProcesses.size)
        assertFalse("resumeThread" in fake.calls)
        assertTrue(fake.openHandles.isEmpty())
    }

    @Test
    fun aConfinedProcessCannotChangeFilesOutsideItsFolderOrStartPrograms() {
        assumeTrue("Windows only", System.getProperty("os.name").lowercase().contains("win"))
        val outside = File(root, "outside").also { it.mkdirs() }
        val inside = File(root, "inside").also { it.mkdirs() }

        val outFile = File(outside, "o.txt")
        val inFile = File(inside, "i.txt")
        val childFile = File(inside, "child.txt")
        val childBatch = File(root, "child.cmd").apply {
            writeText("@echo off\r\necho child> \"${childFile.absolutePath}\"\r\n")
        }
        val batch = File(root, "probe.cmd").apply {
            writeText(
                "@echo off\r\n" +
                    "echo outside> \"${outFile.absolutePath}\"\r\n" +
                    "echo inside> \"${inFile.absolutePath}\"\r\n" +
                    "cmd.exe /d /c call \"${childBatch.absolutePath}\"\r\n"
            )
        }

        val launched = ProcessConfine.launchConfined(
            command = listOf("cmd.exe", "/c", batch.absolutePath),
            workingDir = root,
            writableFolders = listOf(inside),
        )
        try {
            assertTrue(launched.waitFor(20_000), "confined cmd.exe should exit within timeout")
        } finally {
            launched.destroy()
        }

        assertFalse(outFile.exists(), "a low-integrity process must not write outside its labeled folder")
        assertTrue(inFile.exists(), "a low-integrity process must be able to write inside its labeled folder")
        assertFalse(childFile.exists(), "a job with ActiveProcessLimit=1 must block child process creation")
    }

    @Test
    fun destroyingConfinedProcessEndsItCleanlyAcrossRepeatedRestarts() {
        assumeTrue("Windows only", System.getProperty("os.name").lowercase().contains("win"))
        val inside = File(root, "inside").also { it.mkdirs() }

        repeat(3) {
            val launched = ProcessConfine.launchConfined(
                command = listOf("cmd.exe", "/c", "for /l %i in (1,0,2) do @rem"),
                workingDir = root,
                writableFolders = listOf(inside),
            )
            try {
                assertTrue(launched.isAlive(), "confined process should be alive after resume")
            } finally {
                launched.destroy()
            }
            assertFalse(launched.isAlive(), "confined process must be stopped after destroy()")
        }
    }
}
