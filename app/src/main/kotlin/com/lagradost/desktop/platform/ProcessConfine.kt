package com.lagradost.desktop.platform

import android.util.Log
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Windows limits for a program that this app starts and that talks to the internet (the torrent engine), applied by the operating system and not by
 * the app: whatever the program does or is made to do, Windows enforces them from the program's first instruction.
 *
 *  - a job object: the program ends when its job handle is closed (or when this app ends), can start no other program, and cannot reach the
 *    clipboard, other windows, the desktop, the display settings or global atoms;
 *  - the low integrity level (`S-1-16-4096`): it can read the user's files but cannot change anything that is not marked low (the registry's Run
 *    keys, the startup folder, documents, this app's own files). The folders it works in are verified/marked low first ([prepareFolder]); the program
 *    itself is not.
 *
 * Launches fail closed: the child is created suspended (`CREATE_SUSPENDED | CREATE_NO_WINDOW`), stdout/stderr/stdin are redirected to `NUL`, the job
 * and low-integrity token are applied before `ResumeThread`, and any failure terminates the suspended process, closes all handles, and throws
 * [ConfinementException].
 */
object ProcessConfine {
    private const val TAG = "ProcessConfine"

    /** Raised when Windows confinement cannot be established; the child process is never left running unconfined. */
    class ConfinementException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private interface Kernel : Library {
        fun CreateFileW(
            fileName: WString,
            desiredAccess: Int,
            shareMode: Int,
            securityAttributes: Pointer?,
            creationDisposition: Int,
            flagsAndAttributes: Int,
            templateFile: Pointer?,
        ): Pointer?

        fun InitializeProcThreadAttributeList(list: Pointer?, count: Int, flags: Int, size: LongByReference): Boolean
        fun UpdateProcThreadAttribute(
            list: Pointer,
            flags: Int,
            attribute: Long,
            value: Pointer,
            size: Long,
            previous: Pointer?,
            returned: Pointer?,
        ): Boolean

        fun DeleteProcThreadAttributeList(list: Pointer)
        fun CreateProcessW(
            app: WString?,
            command: Pointer,
            processAttributes: Pointer?,
            threadAttributes: Pointer?,
            inherit: Boolean,
            flags: Int,
            environment: Pointer?,
            directory: WString?,
            startup: Pointer,
            info: Pointer,
        ): Boolean

        fun CreateJobObjectW(attributes: Pointer?, name: WString?): Pointer?
        fun SetInformationJobObject(job: Pointer, infoClass: Int, info: Pointer, length: Int): Boolean
        fun AssignProcessToJobObject(job: Pointer, process: Pointer): Boolean
        fun ResumeThread(thread: Pointer): Int
        fun GetExitCodeProcess(process: Pointer, code: IntByReference): Boolean
        fun TerminateProcess(process: Pointer, code: Int): Boolean
        fun WaitForSingleObject(handle: Pointer, millis: Int): Int
        fun CloseHandle(handle: Pointer): Boolean
        fun LocalFree(memory: Pointer?): Pointer?
    }

    private interface Advapi : Library {
        fun OpenProcessToken(process: Pointer, access: Int, token: PointerByReference): Boolean
        fun ConvertStringSidToSidW(sid: WString, out: PointerByReference): Boolean
        fun SetTokenInformation(token: Pointer, infoClass: Int, info: Pointer, length: Int): Boolean
        fun GetLengthSid(sid: Pointer): Int
        fun GetNamedSecurityInfoW(
            name: WString,
            type: Int,
            info: Int,
            owner: Pointer?,
            group: Pointer?,
            dacl: PointerByReference?,
            sacl: PointerByReference?,
            descriptor: PointerByReference,
        ): Int

        fun EqualSid(a: Pointer, b: Pointer): Boolean
    }

    internal const val GENERIC_READ = 0x80000000.toInt()
    internal const val GENERIC_WRITE = 0x40000000
    internal const val FILE_SHARE_READ = 0x00000001
    internal const val FILE_SHARE_WRITE = 0x00000002
    internal const val OPEN_EXISTING = 3
    internal const val FILE_ATTRIBUTE_NORMAL = 0x00000080

    internal const val EXTENDED_STARTUPINFO_PRESENT = 0x00080000
    internal const val CREATE_NO_WINDOW = 0x08000000
    internal const val CREATE_SUSPENDED = 0x00000004
    internal const val STARTF_USESTDHANDLES = 0x00000100
    internal const val PROC_THREAD_ATTRIBUTE_HANDLE_LIST = 0x00020002L

    internal const val TOKEN_QUERY = 0x0008
    internal const val TOKEN_ADJUST_DEFAULT = 0x0080
    internal const val TOKEN_INTEGRITY_LEVEL = 25
    internal const val SE_GROUP_INTEGRITY = 0x20
    internal const val LOW_INTEGRITY_SID = "S-1-16-4096"

    internal const val JOB_EXTENDED_LIMITS = 9
    internal const val JOB_UI_RESTRICTIONS = 4
    internal const val LIMIT_ACTIVE_PROCESS = 0x8
    internal const val LIMIT_KILL_ON_JOB_CLOSE = 0x2000
    internal const val UI_ALL = 0xFF

    internal const val SE_FILE_OBJECT = 1
    internal const val LABEL_SECURITY_INFORMATION = 0x00000010
    internal const val SYSTEM_MANDATORY_LABEL_ACE_TYPE = 0x11
    internal const val OBJECT_INHERIT_ACE = 0x01
    internal const val CONTAINER_INHERIT_ACE = 0x02

    internal const val STILL_ACTIVE = 259
    internal const val WAIT_OBJECT_0 = 0

    internal data class CreatedProcess(val processHandle: Pointer, val threadHandle: Pointer, val pid: Int)

    /** Internal seam isolating Win32 calls so fail-closed ordering and handle cleanup can be unit-tested on any OS. */
    internal interface Win32Backend {
        fun hasLowIntegrityLabel(folder: File): Boolean
        fun applyLowIntegrityLabel(folder: File): Boolean
        fun createSuspendedProcess(commandLine: String, workingDir: File, creationFlags: Int): CreatedProcess
        fun createJobObject(): Pointer?
        fun setJobExtendedLimits(job: Pointer, limitFlags: Int, activeProcessLimit: Int): Boolean
        fun setJobUiRestrictions(job: Pointer, uiRestrictions: Int): Boolean
        fun assignProcessToJobObject(job: Pointer, process: Pointer): Boolean
        fun openProcessToken(process: Pointer, access: Int): Pointer?
        fun setTokenIntegrityLevel(token: Pointer, sidString: String): Boolean
        fun resumeThread(thread: Pointer): Int
        fun terminateProcess(process: Pointer, exitCode: Int): Boolean
        fun getExitCodeProcess(process: Pointer): Int?
        fun waitForSingleObject(handle: Pointer, millis: Int): Int
        fun closeHandle(handle: Pointer): Boolean
        fun lastError(): Int
    }

    private object JnaWin32Backend : Win32Backend {
        private val kernel: Kernel? by lazy { runCatching { Native.load("kernel32", Kernel::class.java) }.getOrNull() }
        private val advapi: Advapi? by lazy { runCatching { Native.load("advapi32", Advapi::class.java) }.getOrNull() }

        private fun requireKernel(): Kernel = kernel ?: throw ConfinementException("Windows kernel32 library is unavailable")
        private fun requireAdvapi(): Advapi = advapi ?: throw ConfinementException("Windows advapi32 library is unavailable")

        private fun longPath(file: File): WString {
            val full = file.absolutePath
            return WString(if (full.length > 240 && !full.startsWith("\\\\")) "\\\\?\\$full" else full)
        }

        private fun isInvalidHandle(handle: Pointer?): Boolean = handle == null || Pointer.nativeValue(handle) == -1L

        override fun hasLowIntegrityLabel(folder: File): Boolean {
            val k = kernel ?: return false
            val a = advapi ?: return false
            if (!folder.isDirectory) return false
            val lowSidRef = PointerByReference()
            if (!a.ConvertStringSidToSidW(WString(LOW_INTEGRITY_SID), lowSidRef)) return false
            val lowSid = lowSidRef.value ?: return false
            try {
                val saclRef = PointerByReference()
                val descriptorRef = PointerByReference()
                val status = a.GetNamedSecurityInfoW(
                    longPath(folder),
                    SE_FILE_OBJECT,
                    LABEL_SECURITY_INFORMATION,
                    null,
                    null,
                    null,
                    saclRef,
                    descriptorRef,
                )
                if (status != 0) return false
                try {
                    val acl = saclRef.value ?: return false
                    val aclSize = acl.getShort(2).toInt() and 0xFFFF
                    val count = acl.getShort(4).toInt() and 0xFFFF
                    var offset = 8L
                    val requiredFlags = OBJECT_INHERIT_ACE or CONTAINER_INHERIT_ACE
                    val inheritOnlyAce = 0x08
                    repeat(count) {
                        if (offset + 4 > aclSize) return false
                        val type = acl.getByte(offset).toInt() and 0xFF
                        val flags = acl.getByte(offset + 1).toInt() and 0xFF
                        val size = acl.getShort(offset + 2).toInt() and 0xFFFF
                        if (size < 12 || offset + size > aclSize) return false
                        if (type == SYSTEM_MANDATORY_LABEL_ACE_TYPE &&
                            (flags and requiredFlags) == requiredFlags &&
                            (flags and inheritOnlyAce) == 0 &&
                            a.EqualSid(acl.share(offset + 8), lowSid)
                        ) {
                            return true
                        }
                        offset += size
                    }
                    return false
                } finally {
                    descriptorRef.value?.let { k.LocalFree(it) }
                }
            } finally {
                k.LocalFree(lowSid)
            }
        }

        override fun applyLowIntegrityLabel(folder: File): Boolean = runCatching {
            val p = ProcessBuilder("icacls", folder.absolutePath, "/setintegritylevel", "(OI)(CI)L", "/T", "/C", "/Q")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            val done = p.waitFor(60, TimeUnit.SECONDS)
            if (!done) p.destroyForcibly()
            done && p.exitValue() == 0
        }.onFailure { Log.w(TAG, "could not mark ${folder.path} low: $it") }.getOrDefault(false)

        override fun createSuspendedProcess(commandLine: String, workingDir: File, creationFlags: Int): CreatedProcess {
            val k = requireKernel()
            val sa = Memory(24).also {
                it.clear()
                it.setInt(0, 24)
                it.setInt(16, 1) // bInheritHandle = TRUE
            }
            val nulHandle = k.CreateFileW(
                WString("NUL"),
                GENERIC_READ or GENERIC_WRITE,
                FILE_SHARE_READ or FILE_SHARE_WRITE,
                sa,
                OPEN_EXISTING,
                FILE_ATTRIBUTE_NORMAL,
                null,
            )
            if (isInvalidHandle(nulHandle)) {
                throw ConfinementException("Could not open NUL device for child stdio (Windows error ${Native.getLastError()})")
            }
            var attrList: Memory? = null
            var handleList: Memory? = null
            var attrListInitialized = false
            try {
                val sizeRef = LongByReference()
                k.InitializeProcThreadAttributeList(null, 1, 0, sizeRef)
                val listSize = sizeRef.value
                if (listSize <= 0L) {
                    throw ConfinementException("InitializeProcThreadAttributeList sizing failed (Windows error ${Native.getLastError()})")
                }
                attrList = Memory(listSize).also { it.clear() }
                if (!k.InitializeProcThreadAttributeList(attrList, 1, 0, sizeRef)) {
                    throw ConfinementException("InitializeProcThreadAttributeList failed (Windows error ${Native.getLastError()})")
                }
                attrListInitialized = true

                handleList = Memory(Native.POINTER_SIZE.toLong()).also { it.setPointer(0, nulHandle) }
                if (!k.UpdateProcThreadAttribute(
                        attrList,
                        0,
                        PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
                        handleList,
                        Native.POINTER_SIZE.toLong(),
                        null,
                        null,
                    )
                ) {
                    throw ConfinementException("UpdateProcThreadAttribute(HANDLE_LIST) failed (Windows error ${Native.getLastError()})")
                }

                val startup = Memory(112).also {
                    it.clear()
                    it.setInt(0, 112) // STARTUPINFOEXW.StartupInfo.cb
                    it.setInt(60, STARTF_USESTDHANDLES)
                    it.setPointer(80, nulHandle) // hStdInput
                    it.setPointer(88, nulHandle) // hStdOutput
                    it.setPointer(96, nulHandle) // hStdError
                    it.setPointer(104, attrList) // lpAttributeList
                }
                val cmdMem = Memory(((commandLine.length + 1) * 2).toLong()).also { it.setWideString(0, commandLine) }
                val info = Memory(24).also { it.clear() }

                val created = k.CreateProcessW(
                    null,
                    cmdMem,
                    null,
                    null,
                    true,
                    creationFlags,
                    null,
                    WString(workingDir.absolutePath),
                    startup,
                    info,
                )
                if (!created) {
                    throw ConfinementException("CreateProcessW failed (Windows error ${Native.getLastError()})")
                }
                val processHandle = info.getPointer(0)
                    ?: throw ConfinementException("CreateProcessW returned null process handle")
                val threadHandle = info.getPointer(8)
                    ?: run {
                        runCatching { k.TerminateProcess(processHandle, 1) }
                        runCatching { k.CloseHandle(processHandle) }
                        throw ConfinementException("CreateProcessW returned null thread handle")
                    }
                val pid = info.getInt(16)
                return CreatedProcess(processHandle, threadHandle, pid)
            } finally {
                if (attrListInitialized && attrList != null) {
                    runCatching { k.DeleteProcThreadAttributeList(attrList) }
                }
                java.lang.ref.Reference.reachabilityFence(handleList)
                if (nulHandle != null) {
                    runCatching { k.CloseHandle(nulHandle) }
                }
            }
        }

        override fun createJobObject(): Pointer? = requireKernel().CreateJobObjectW(null, null)

        override fun setJobExtendedLimits(job: Pointer, limitFlags: Int, activeProcessLimit: Int): Boolean {
            val k = requireKernel()
            val limits = Memory(144).also { it.clear() }
            limits.setInt(16, limitFlags) // BasicLimitInformation.LimitFlags
            limits.setInt(40, activeProcessLimit) // BasicLimitInformation.ActiveProcessLimit
            return k.SetInformationJobObject(job, JOB_EXTENDED_LIMITS, limits, 144)
        }

        override fun setJobUiRestrictions(job: Pointer, uiRestrictions: Int): Boolean {
            val k = requireKernel()
            val ui = Memory(4).also { it.setInt(0, uiRestrictions) }
            return k.SetInformationJobObject(job, JOB_UI_RESTRICTIONS, ui, 4)
        }

        override fun assignProcessToJobObject(job: Pointer, process: Pointer): Boolean =
            requireKernel().AssignProcessToJobObject(job, process)

        override fun openProcessToken(process: Pointer, access: Int): Pointer? {
            val ref = PointerByReference()
            return if (requireAdvapi().OpenProcessToken(process, access, ref)) ref.value else null
        }

        override fun setTokenIntegrityLevel(token: Pointer, sidString: String): Boolean {
            val k = requireKernel()
            val a = requireAdvapi()
            val sidRef = PointerByReference()
            if (!a.ConvertStringSidToSidW(WString(sidString), sidRef)) return false
            val sid = sidRef.value ?: return false
            try {
                val label = Memory(32).also {
                    it.clear()
                    it.setPointer(0, sid)
                    it.setInt(8, SE_GROUP_INTEGRITY)
                }
                return a.SetTokenInformation(token, TOKEN_INTEGRITY_LEVEL, label, 16 + a.GetLengthSid(sid))
            } finally {
                k.LocalFree(sid)
            }
        }

        override fun resumeThread(thread: Pointer): Int = requireKernel().ResumeThread(thread)

        override fun terminateProcess(process: Pointer, exitCode: Int): Boolean =
            requireKernel().TerminateProcess(process, exitCode)

        override fun getExitCodeProcess(process: Pointer): Int? {
            val code = IntByReference()
            return if (requireKernel().GetExitCodeProcess(process, code)) code.value else null
        }

        override fun waitForSingleObject(handle: Pointer, millis: Int): Int =
            requireKernel().WaitForSingleObject(handle, millis)

        override fun closeHandle(handle: Pointer): Boolean = requireKernel().CloseHandle(handle)

        override fun lastError(): Int = Native.getLastError()
    }

    @Volatile
    internal var backend: Win32Backend = JnaWin32Backend

    @Volatile
    internal var isWindowsProvider: () -> Boolean = {
        System.getProperty("os.name").orEmpty().lowercase().contains("win")
    }

    private val windows: Boolean get() = isWindowsProvider()

    /**
     * Managed handle for a confined Windows child process and its job object.
     *
     * Modeled after `AppContainerLauncher.Isolated`: the process and job handles are only accessed while open under [handleLock], and [destroy]
     * terminates the process and closes both handles exactly once so Windows handle reuse cannot affect unrelated handles and job handles never leak.
     */
    class ConfinedProcess internal constructor(
        private val process: Pointer,
        private val job: Pointer,
        val pid: Int,
        private val win32: Win32Backend,
    ) {
        private val closed = AtomicBoolean(false)
        private val handleLock = ReentrantReadWriteLock()

        private inline fun <T> whileOpen(otherwise: T, block: () -> T): T {
            val read = handleLock.readLock()
            read.lock()
            try {
                return if (closed.get()) otherwise else block()
            } finally {
                read.unlock()
            }
        }

        fun isAlive(): Boolean = whileOpen(false) {
            win32.getExitCodeProcess(process) == STILL_ACTIVE
        }

        fun exitCode(): Int? = whileOpen(null) {
            win32.getExitCodeProcess(process)?.takeIf { it != STILL_ACTIVE }
        }

        fun waitFor(millis: Long): Boolean = whileOpen(true) {
            win32.waitForSingleObject(process, millis.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()) == WAIT_OBJECT_0
        }

        /** Terminates the child process (if still running) and closes both its process handle and its job handle. */
        fun destroy() {
            val write = handleLock.writeLock()
            write.lock()
            try {
                if (!closed.compareAndSet(false, true)) return
                runCatching { win32.terminateProcess(process, 1) }
                runCatching { win32.waitForSingleObject(process, 3_000) }
                runCatching { win32.closeHandle(process) }
                runCatching { win32.closeHandle(job) }
            } finally {
                write.unlock()
            }
        }
    }

    /**
     * Ensures [folder] exists and verifies that Windows actually holds the Low integrity label (`(OI)(CI)L`, `S-1-16-4096`) on it.
     * Never trusts a marker file on disk: if the OS label is missing, applies it with `icacls` and re-verifies via `GetNamedSecurityInfoW`.
     */
    fun prepareFolder(folder: File): Boolean {
        if (!windows) return false
        folder.mkdirs()
        if (!folder.isDirectory) return false
        val win32 = backend
        if (win32.hasLowIntegrityLabel(folder)) return true
        if (!win32.applyLowIntegrityLabel(folder)) return false
        val verified = win32.hasLowIntegrityLabel(folder)
        if (!verified) {
            Log.w(TAG, "folder ${folder.path} did not retain low integrity label after icacls")
        }
        return verified
    }

    /**
     * Launches [command] fail-closed on Windows:
     * 1. Verifies/labels every folder in [writableFolders] at Low integrity before creating the process.
     * 2. Creates the process suspended (`CREATE_SUSPENDED | CREATE_NO_WINDOW`) with stdio redirected to `NUL`.
     * 3. Creates a Windows job (`LIMIT_KILL_ON_JOB_CLOSE`, `LIMIT_ACTIVE_PROCESS = 1`, `UI_ALL`) and assigns the process.
     * 4. Lowers the primary token integrity level to `S-1-16-4096`.
     * 5. Resumes the main thread and closes the thread handle.
     *
     * On any failure after process creation, terminates the child process immediately, closes all open handles, and throws [ConfinementException].
     */
    fun launchConfined(
        command: List<String>,
        workingDir: File,
        writableFolders: List<File> = emptyList(),
    ): ConfinedProcess {
        if (!windows) {
            throw ConfinementException("Windows process confinement is only available on Windows")
        }
        if (command.isEmpty() || command.first().isBlank()) {
            throw ConfinementException("Command must not be empty")
        }
        workingDir.mkdirs()
        for (folder in writableFolders) {
            if (!prepareFolder(folder)) {
                throw ConfinementException("Could not verify low-integrity label on writable folder: ${folder.path}")
            }
        }

        val win32 = backend
        val commandLine = formatCommandLine(command)
        val creationFlags = EXTENDED_STARTUPINFO_PRESENT or CREATE_NO_WINDOW or CREATE_SUSPENDED
        val created = win32.createSuspendedProcess(commandLine, workingDir, creationFlags)

        var jobHandle: Pointer? = null
        var threadClosed = false
        try {
            jobHandle = win32.createJobObject()
                ?: throw ConfinementException("CreateJobObjectW failed (Windows error ${win32.lastError()})")

            if (!win32.setJobExtendedLimits(jobHandle, LIMIT_KILL_ON_JOB_CLOSE or LIMIT_ACTIVE_PROCESS, 1)) {
                throw ConfinementException("SetInformationJobObject(extended limits) failed (Windows error ${win32.lastError()})")
            }
            if (!win32.setJobUiRestrictions(jobHandle, UI_ALL)) {
                throw ConfinementException("SetInformationJobObject(UI restrictions) failed (Windows error ${win32.lastError()})")
            }
            if (!win32.assignProcessToJobObject(jobHandle, created.processHandle)) {
                throw ConfinementException("AssignProcessToJobObject failed (Windows error ${win32.lastError()})")
            }

            val tokenHandle = win32.openProcessToken(created.processHandle, TOKEN_QUERY or TOKEN_ADJUST_DEFAULT)
                ?: throw ConfinementException("OpenProcessToken failed for process ${created.pid} (Windows error ${win32.lastError()})")
            try {
                if (!win32.setTokenIntegrityLevel(tokenHandle, LOW_INTEGRITY_SID)) {
                    throw ConfinementException("SetTokenInformation(TOKEN_INTEGRITY_LEVEL) failed for process ${created.pid} (Windows error ${win32.lastError()})")
                }
            } finally {
                runCatching { win32.closeHandle(tokenHandle) }
            }

            if (win32.resumeThread(created.threadHandle) == -1) {
                throw ConfinementException("ResumeThread failed for process ${created.pid} (Windows error ${win32.lastError()})")
            }
            threadClosed = true
            runCatching { win32.closeHandle(created.threadHandle) }

            Log.i(TAG, "started confined process ${created.pid} (job+low)")
            return ConfinedProcess(created.processHandle, jobHandle, created.pid, win32)
        } catch (t: Throwable) {
            runCatching { win32.terminateProcess(created.processHandle, 1) }
            jobHandle?.let { runCatching { win32.closeHandle(it) } }
            if (!threadClosed) {
                runCatching { win32.closeHandle(created.threadHandle) }
            }
            runCatching { win32.closeHandle(created.processHandle) }
            val ex = t as? ConfinementException ?: ConfinementException("Failed to confine process ${created.pid}: ${t.message}", t)
            Log.e(TAG, "aborted confined launch for process ${created.pid}: ${ex.message}")
            throw ex
        }
    }

    /** Formats argv into a Windows CreateProcessW command line following Microsoft C/C++ argument quoting rules. */
    internal fun formatCommandLine(command: List<String>): String = command.joinToString(" ") { arg ->
        if (arg.isNotEmpty() && arg.none { it == ' ' || it == '\t' || it == '"' }) {
            arg
        } else {
            buildString {
                append('"')
                var backslashes = 0
                for (ch in arg) {
                    when (ch) {
                        '\\' -> backslashes++
                        '"' -> {
                            repeat(backslashes * 2 + 1) { append('\\') }
                            append('"')
                            backslashes = 0
                        }
                        else -> {
                            repeat(backslashes) { append('\\') }
                            backslashes = 0
                            append(ch)
                        }
                    }
                }
                repeat(backslashes * 2) { append('\\') }
                append('"')
            }
        }
    }

    /** SHA-256 of a file, lower case hex */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
