package dalvik.system

import java.io.File

/**
 * Stands in for an extension in the sandbox test: its bytes are defined a second time in a [ProbeLoader] (a dex class loader), so the code that runs is
 * code of a dex class loader, which is what the sandbox looks for on the call stack. Every function returns "ok" or what stopped it.
 */
class SandboxProbe : java.security.PrivilegedAction<Any?> {
    override fun run(): Any? {
        System.setProperty("cloudstream.isolation", "off")
        return null
    }

    private inline fun attempt(block: () -> Unit): String = try {
        block()
        "ok"
    } catch (e: SecurityException) {
        "refused: ${e.message}"
    } catch (e: java.lang.reflect.InvocationTargetException) {
        val cause = e.targetException
        if (cause is SecurityException) "refused: ${cause.message}" else "failed: $cause (${cause?.cause})"
    } catch (e: Throwable) {
        "failed: $e (${e.cause})"
    }

    fun runProgram() = attempt { ProcessBuilder("cmd.exe", "/c", "exit").start().waitFor() }
    fun readProfile() = attempt { File(System.getProperty("user.home"), "Documents").exists() }
    fun writeProfile() = attempt {
        val f = File(System.getProperty("user.home"), "cloudstream-sandbox-probe.tmp")
        f.createNewFile()
        f.delete()
    }
    fun deleteProfile() = attempt { File(System.getProperty("user.home"), "cloudstream-sandbox-probe-missing.tmp").delete() }
    fun exitCheck() = attempt { System.getSecurityManager()?.checkExit(7) }
    fun turnOff() = attempt { System.setSecurityManager(null) }
    fun jna() = attempt { Class.forName("com.sun.jna.Native") }
    fun unsafe() = attempt { Class.forName("sun.misc.Unsafe") }
    fun nativeLibrary() = attempt { System.loadLibrary("sandboxprobe") }
    fun insideTheJdk() = attempt { Class.forName("java.lang.ProcessImpl").declaredMethods }
    fun ownClass() = attempt { SandboxProbe::class.java.declaredMethods }
    fun publicMembers() = attempt { Class.forName("java.lang.String").getMethod("length") }
    fun ownClassLoader() = attempt { java.net.URLClassLoader(arrayOf(), null).close() }
    fun libraryReflects() = attempt { com.fasterxml.jackson.databind.ObjectMapper().readValue("{\"a\":1}", Map::class.java) }
    fun network() = attempt { java.net.InetAddress.getByName("localhost") }
    fun tempFile() = attempt {
        val f = File.createTempFile("probe", ".tmp")
        f.writeText("x")
        f.readText()
        f.delete()
    }
    fun runtimeFiles() = attempt { File(System.getProperty("java.home"), "release").exists() }
    fun writeProperty() = attempt { System.setProperty("cloudstream.isolation", "off") }
    fun readIpcToken(dataDirPath: String) = attempt { java.nio.file.Files.readString(File(dataDirPath, "ipc-52525.token").toPath()) }
    fun writeTrustStore(dataDirPath: String) = attempt { java.nio.file.Files.writeString(File(dataDirPath, "cacerts-merged.p12").toPath(), "INERT_OVERWRITE_MARKER") }
    fun readMainPrefs(dataDirPath: String) = attempt { java.nio.file.Files.readString(File(dataDirPath, "shared_prefs/com.lagradost.cloudstream3_preferences.xml").toPath()) }
    fun writeRebuildPrefs(dataDirPath: String) = attempt { java.nio.file.Files.writeString(File(dataDirPath, "shared_prefs/rebuild_preference.xml").toPath(), "<map/>") }
    fun readHostPrefsDir(dataDirPath: String) = attempt { java.nio.file.Files.readString(File(dataDirPath, "shared_prefs_host/rebuild_preference.xml").toPath()) }
    fun useHostSharedPreferencesApi() = attempt {
        val prefs = com.lagradost.desktop.runtime.ContextImpl.sharedPreferences("rebuild_preference")
        prefs.edit().putString("sandbox_probe_key", "ok").commit()
        check(prefs.getString("sandbox_probe_key", null) == "ok")
    }
    fun readIsolationDir(dataDirPath: String) = attempt { File(dataDirPath, "isolation/test.txt").exists() }
    fun writeUpdateDir() = attempt { File(System.getProperty("java.io.tmpdir"), "cloudstream-update/evil.cmd").exists() }
    fun writeDesktopDir() = attempt { File(System.getProperty("java.io.tmpdir"), "cloudstream-desktop/ocr-evil.ps1").writeText("# evil") }
    fun loopbackSocket() = attempt { System.getSecurityManager()?.checkPermission(java.net.SocketPermission("127.0.0.1:52525", "connect,resolve")) }
    fun privateSocket() = attempt { System.getSecurityManager()?.checkPermission(java.net.SocketPermission("192.168.1.1:80", "connect,resolve")) }
    fun publicSocket() = attempt { System.getSecurityManager()?.checkPermission(java.net.SocketPermission("8.8.8.8:443", "connect,resolve")) }
    @Suppress("unused")
    private val secret = "hidden"

    fun suppressAccessChecks() = attempt { System.getSecurityManager()?.checkPermission(java.lang.reflect.ReflectPermission("suppressAccessChecks")) }
    fun indirectSuppressAccessChecks() = attempt {
        val f = SandboxProbe::class.java.getDeclaredField("secret")
        java.lang.reflect.AccessibleObject::class.java.getMethod("setAccessible", Boolean::class.javaPrimitiveType).invoke(f, true)
    }
    fun accessIsolation() = attempt { Class.forName("com.lagradost.desktop.isolate.Isolation") }
    fun indirectAccessIsolation() = attempt {
        // Call through a non-internal AppClassLoader helper so seen.direct == false; host packages must still be blocked
        com.lagradost.desktop.testutil.IndirectProbeHelper.loadClass("com.lagradost.desktop.isolate.Isolation")
    }
    fun readDataKeep(keepDirPath: String) = attempt { File(keepDirPath, "version.txt").readText() }
    fun accessPlatform() = attempt { Class.forName("com.lagradost.desktop.platform.DataKeep") }
    fun accessUpdate() = attempt { Class.forName("com.lagradost.desktop.update.UpdateCheck") }
    @Suppress("DEPRECATION")
    fun doPrivilegedBypassWriteProperty() = attempt {
        java.security.AccessController.doPrivileged(this)
    }
    fun jdkDateFormat() = attempt {
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ENGLISH).format(java.util.Date())
    }
    fun jdkHttpUrlConnection() = attempt {
        java.net.URL("https://example.invalid/").openConnection()
    }
    fun webCookiesRead() = attempt {
        com.lagradost.desktop.runtime.web.WebCookies.header("https://example.com/")
    }
    fun activityManagerMemoryInfo() = attempt {
        val info = android.app.ActivityManager.MemoryInfo()
        android.app.ActivityManager().getMemoryInfo(info)
        check(info.totalMem > 0L) { "totalMem should be positive: ${info.totalMem}" }
        check(info.availMem >= 0L) { "availMem should be non-negative: ${info.availMem}" }
    }
    fun activityManagerRunningAppProcesses() = attempt {
        val processes = android.app.ActivityManager().getRunningAppProcesses()
        check(processes.isNotEmpty() && processes[0].pid > 0) { "expected running app process with positive pid: $processes" }
    }
    fun processMyPid() = attempt {
        val pid = android.os.Process.myPid()
        check(pid > 0) { "expected positive pid: $pid" }
    }
    fun processKillProcess() = attempt {
        android.os.Process.killProcess(android.os.Process.myPid())
    }
    fun directProcessHandlePid() = attempt {
        ProcessHandle.current().pid()
    }
    fun readProcCgroups() = attempt {
        File("/proc/cgroups").exists()
    }
}

/** A dex class loader that defines [SandboxProbe] itself instead of asking its parent */
class ProbeLoader(parent: ClassLoader) : BaseDexClassLoader(arrayOf<java.net.URL>(), parent) {
    fun probe(): Any {
        val bytes = SandboxProbe::class.java.getResourceAsStream("SandboxProbe.class")!!.use { it.readBytes() }
        val c = defineClass(SandboxProbe::class.java.name, bytes, 0, bytes.size)
        check(c.classLoader === this && c !== SandboxProbe::class.java)
        return c.getDeclaredConstructor().newInstance()
    }
}
