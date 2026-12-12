package com.lagradost.desktop.sandbox

import android.util.Log
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.runtime.AndroidRuntime
import dalvik.system.BaseDexClassLoader
import java.io.File
import java.security.AllPermission
import java.security.MessageDigest
import java.security.Permission
import java.security.PermissionCollection
import java.security.Policy
import java.security.ProtectionDomain
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Supplier

/**
 * The extension sandbox. Extensions are code that anybody can publish and that runs inside the app with the rights of the user. This stops that code
 * (and only that code) from doing the things malware does: running programs, reading the user's files, changing files outside the data folder, ending
 * the app or switching the sandbox off, loading native libraries, using the system's internals (see [SandboxRules] for the whole list).
 *
 * How: a Java SecurityManager that does one thing. A permission check on the deny-list is looked at with the call stack: if code of an extension (a class
 * of a [BaseDexClassLoader]) is on it, the action is refused with a SecurityException that the extension sees (and the user is told); anything else, the
 * app's own work included, passes at once. The app's code that does something on behalf of an extension on purpose (opening a link in the browser, copying
 * text) runs in [SandboxGate.run], which tells the sandbox that the thread is the app's for that moment.
 *
 * What it is not: a barrier against code written to defeat it, and not a virtual machine. It makes the usual attacks fail and shows what an extension
 * tried to do. Settings > General > Security switches it off (the extension then has the rights of the app again).
 *
 * `-Dcloudstream.sandbox=audit` only logs what would be refused (to find out what an extension needs), `=off` does not install it. The JVM has to be
 * started with `-Djava.security.manager=allow` (the launcher and the Gradle tasks do); without it the sandbox is [State.Unavailable].
 */
object PluginSandbox {
    private const val TAG = "PluginSandbox"
    private const val PREF_KEY = "desktop_extension_sandbox"

    enum class State { Off, Active, Audit, Unavailable }

    @Volatile
    var state = State.Off
        private set

    private var decided = false

    /** One thing an extension tried that is on the deny-list */
    class Event(
        val time: Long,
        val plugin: String,
        val what: String,
        val blocked: Boolean,
        val url: String? = null,
        val sha256: String? = null,
    )

    private val recent = ArrayDeque<Event>()
    private val told = ConcurrentHashMap.newKeySet<String>()
    private val blockedCount = java.util.concurrent.atomic.AtomicInteger()

    /** The latest things that were refused (or would have been, in audit mode), newest last */
    fun events(): List<Event> = synchronized(recent) { recent.toList() }

    // ---- trusted extensions: the sandbox leaves these alone (the user's choice, bound to URL or file SHA-256) ------------------------------------------

    /**
     * Identity of a user-trusted extension. Bound to [url] (for repository extensions) and/or file [sha256]
     * so another repository cannot spoof a trusted extension's [name].
     */
    data class TrustedExtension(
        val name: String,
        val url: String? = null,
        val sha256: String? = null,
    ) {
        val normalizedName: String get() = name.trim().lowercase()
        val normalizedUrl: String? get() = url?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        val normalizedSha256: String? get() = sha256?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()

        /** True when this trust record is bound to a repository URL or file SHA-256 (not a legacy name-only entry) */
        val hasStrongIdentity: Boolean
            get() = normalizedUrl != null || normalizedSha256 != null

        /** Stable serialized line stored in preferences */
        val id: String
            get() = buildString {
                append(normalizedName.replace("\n", "").replace("\r", ""))
                normalizedUrl?.let { append("|url=").append(it.replace("\n", "").replace("\r", "")) }
                normalizedSha256?.let { append("|sha256=").append(it.replace("\n", "").replace("\r", "")) }
            }

        fun matches(name: String, url: String?, sha256: String?): Boolean {
            if (normalizedName != name.trim().lowercase()) return false
            normalizedUrl?.let { expected ->
                val actual = url?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: return false
                if (expected != actual) return false
            }
            normalizedSha256?.let { expected ->
                val actual = sha256?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: return false
                if (expected != actual) return false
            }
            return true
        }

        companion object {
            fun parse(line: String): TrustedExtension? {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return null
                var rest = trimmed
                var sha: String? = null
                var url: String? = null
                val shaIdx = rest.indexOf("|sha256=")
                if (shaIdx >= 0) {
                    sha = rest.substring(shaIdx + "|sha256=".length).trim().takeIf { it.isNotEmpty() }
                    rest = rest.substring(0, shaIdx)
                }
                val urlIdx = rest.indexOf("|url=")
                if (urlIdx >= 0) {
                    url = rest.substring(urlIdx + "|url=".length).trim().takeIf { it.isNotEmpty() }
                    rest = rest.substring(0, urlIdx)
                }
                val name = rest.trim()
                if (name.isEmpty()) return null
                return TrustedExtension(name = name, url = url, sha256 = sha)
            }
        }
    }

    private const val TRUST_KEY = "desktop_extension_sandbox_trusted"
    private val trustLock = Any()
    private val trustedMap = ConcurrentHashMap<String, TrustedExtension>()
    @Volatile private var trustedLoaded = false

    private data class KnownPlugin(val name: String, val url: String?)
    private val knownPlugins = ConcurrentHashMap<String, KnownPlugin>()

    private fun pathKey(file: File): String {
        val resolved = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return if (DesktopPlatform.isWindows) resolved.lowercase(Locale.ROOT) else resolved
    }

    private fun ensureTrustedLoaded() {
        if (trustedLoaded) return
        synchronized(trustLock) {
            if (trustedLoaded || !AndroidRuntime.isInitialized) return
            if (loadTrusted()) trustedLoaded = true
        }
    }

    private fun loadTrusted(): Boolean = runCatching {
        SandboxGate.run(Supplier {
            PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
                .getString(TRUST_KEY, "")
                ?.split('\n')
                ?.mapNotNull { TrustedExtension.parse(it) }
                ?.forEach { trustedMap[it.id] = it }
        })
        true
    }.getOrDefault(false)

    /** Records the repository URL of a loaded plugin file so runtime sandbox checks can verify its identity without disk/pref lookups */
    fun registerPluginIdentity(filePath: String, internalName: String, url: String?) {
        knownPlugins[pathKey(File(filePath))] = KnownPlugin(internalName, url)
    }

    private fun sha256Of(file: File?): String? {
        if (file == null) return null
        return runCatching {
            SandboxGate.run(Supplier {
                if (!file.isFile) return@Supplier null
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            })
        }.getOrNull()
    }

    private fun isHttpUrl(url: String?): Boolean =
        url != null && (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))

    /** Builds an identity-bound trust record for [data]/[file] (returns null if neither an HTTP(S) URL nor a readable file hash is available) */
    fun identityFor(data: PluginData, file: File? = File(data.filePath)): TrustedExtension? {
        val url = data.url?.trim()?.takeIf { isHttpUrl(it) }
        if (url != null) return TrustedExtension(name = data.internalName, url = url)
        val sha = sha256Of(file) ?: return null
        return TrustedExtension(name = data.internalName, sha256 = sha)
    }

    /** All trusted extension records (sorted by name, then id) */
    fun trustedEntries(): List<TrustedExtension> {
        ensureTrustedLoaded()
        return trustedMap.values.sortedWith(compareBy<TrustedExtension> { it.normalizedName }.thenBy { it.id })
    }

    /** The extensions the user trusts, by name */
    fun trustedList(): List<String> = trustedEntries().map { it.normalizedName }.distinct()

    /** Checks legacy name-only trust (used by the Java sandbox when no file/URL identity is available) */
    fun isTrusted(name: String): Boolean {
        ensureTrustedLoaded()
        val key = name.trim().lowercase()
        return trustedMap.values.any { !it.hasStrongIdentity && it.normalizedName == key }
    }

    /**
     * Checks whether [data]/[file] is explicitly trusted by a strong identity (repository URL or file SHA-256).
     * Name-only entries do not satisfy this check, preventing another repository from spoofing a trusted extension's name.
     */
    fun isTrusted(data: PluginData, file: File? = File(data.filePath)): Boolean {
        ensureTrustedLoaded()
        val name = data.internalName.trim().lowercase()
        val candidates = trustedMap.values.filter { it.hasStrongIdentity && it.normalizedName == name }
        if (candidates.isEmpty()) return false
        val needsHash = candidates.any { it.normalizedSha256 != null }
        val sha = if (needsHash) sha256Of(file) else null
        return candidates.any { it.matches(data.internalName, data.url, sha) }
    }

    fun trust(entry: TrustedExtension) {
        ensureTrustedLoaded()
        trustedMap[entry.id] = entry
        saveTrusted()
    }

    fun trust(data: PluginData, file: File? = File(data.filePath)): TrustedExtension? {
        val entry = identityFor(data, file) ?: return null
        trust(entry)
        return entry
    }

    fun trust(name: String) {
        trust(TrustedExtension(name = name))
    }

    fun untrust(entry: TrustedExtension) {
        ensureTrustedLoaded()
        trustedMap.remove(entry.id)
        saveTrusted()
    }

    fun untrust(data: PluginData, file: File? = File(data.filePath)) {
        ensureTrustedLoaded()
        val name = data.internalName.trim().lowercase()
        val sha = sha256Of(file)
        val toRemove = trustedMap.values.filter { it.hasStrongIdentity && it.matches(name, data.url, sha) }.map { it.id }
        if (toRemove.isNotEmpty()) {
            toRemove.forEach { trustedMap.remove(it) }
            saveTrusted()
        }
    }

    fun untrust(name: String) {
        ensureTrustedLoaded()
        val key = name.trim().lowercase()
        val toRemove = trustedMap.values.filter { it.normalizedName == key }.map { it.id }
        if (toRemove.isNotEmpty()) {
            toRemove.forEach { trustedMap.remove(it) }
            saveTrusted()
        }
    }

    private fun saveTrusted() {
        runCatching {
            PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
                .edit()
                .putString(TRUST_KEY, trustedMap.keys.sorted().joinToString("\n"))
                .apply()
        }
    }

    fun summary(): String = when (state) {
        State.Off -> "off"
        State.Active -> "on, ${blockedCount.get()} actions refused in this run"
        State.Audit -> "audit only, ${blockedCount.get()} actions would have been refused"
        State.Unavailable -> "not available (the JVM was not started with -Djava.security.manager=allow)"
    }

    /** One line for Settings > General > Security (a fixed set of texts, so each can be translated) */
    fun statusLine(): String = when (state) {
        State.Off -> "The sandbox is off."
        State.Active -> "The sandbox is on."
        State.Audit -> "Audit only: nothing is blocked, what would be is listed."
        State.Unavailable -> "Not available: the app was not started with the option the sandbox needs."
    }

    /** The setting (Settings > General > Security); on unless the user turned it off */
    fun enabledSetting(): Boolean = runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).getBoolean(PREF_KEY, true) }.getOrDefault(true)

    /** Turns the sandbox on or off for this run and for the next ones */
    fun setEnabled(on: Boolean) {
        runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit().putBoolean(PREF_KEY, on).apply() }
        synchronized(this) {
            if (on) { decided = false; ensureInstalled() }
            else {
                decided = true
                if (installed != null) {
                    runCatching { System.setSecurityManager(null) }.onFailure { Log.w(TAG, "could not switch the sandbox off: ${it.message}") }
                    installed = null
                }
                state = State.Off
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------------------

    private var installed: Manager? = null

    /** Called before the first extension is loaded (PluginManager); a later call does nothing */
    fun ensureInstalled() {
        if (decided) return
        synchronized(this) {
            if (decided) return
            decided = true
            // the extension sandbox process is itself the sandbox (a Windows AppContainer): no Java security manager in it
            if (System.getProperty("cloudstream.worker") != null) { state = State.Off; return }
            val property = System.getProperty("cloudstream.sandbox")
            if (property == "off" || (property == null && !enabledSetting())) { state = State.Off; return }
            val audit = property == "audit"
            ensureTrustedLoaded()
            runCatching {
                // a permissive policy: nothing in the JDK that asks the AccessController directly is refused for the app's own code
                Policy.setPolicy(object : Policy() {
                    override fun getPermissions(codesource: java.security.CodeSource?): PermissionCollection = all()
                    override fun getPermissions(domain: ProtectionDomain?): PermissionCollection = all()
                    override fun implies(domain: ProtectionDomain?, permission: Permission?): Boolean = true
                    private fun all() = AllPermission().newPermissionCollection().also { it.add(AllPermission()) }
                })
                val roots = computeRoots()
                val manager = Manager(roots, audit)
                warm(manager, roots)
                System.setSecurityManager(manager)
                installed = manager
                state = if (audit) State.Audit else State.Active
                Log.i(TAG, "the extension sandbox is ${state.name.lowercase()}")
            }.onFailure {
                state = State.Unavailable
                Log.w(TAG, "the extension sandbox could not be installed: $it")
            }
        }
    }

    /**
     * Loads every class the checks use while no check is running. A class that is loaded for the first time inside a check asks the same SecurityManager
     * (checkPackageAccess) and would be refused for an extension on the stack: the classes of this package are on the refused list on purpose.
     */
    private fun warm(manager: Manager, roots: SandboxRules.Roots) {
        // Skia extracts and loads its native library the first time something draws or decodes a picture, which an extension can cause (a poster, a QR code)
        runCatching { org.jetbrains.skia.impl.Library.staticLoad() }
        SandboxGate.isTrusted()
        inspect()
        Event(0L, "", "", false)
        for (p in listOf<Permission>(
            java.io.FilePermission("warm", "read"), java.io.FilePermission("warm", "execute"), RuntimePermission("exitVM.0"), RuntimePermission("accessDeclaredMembers"),
            RuntimePermission("getClassLoader"), RuntimePermission("accessClassInPackage.com.lagradost.desktop.isolate"),
            java.awt.AWTPermission("createRobot"), java.net.NetPermission("setProxySelector"), java.security.SecurityPermission("setPolicy"),
            java.nio.file.LinkPermission("symbolic"), java.util.PropertyPermission("warm", "read"), java.util.PropertyPermission("warm", "write"),
            java.lang.reflect.ReflectPermission("suppressAccessChecks"),
            java.net.SocketPermission("127.0.0.1:80", "connect,resolve"), java.net.SocketPermission("8.8.8.8:443", "connect,resolve"),
        )) {
            SandboxRules.violation(p, roots)
            manager.checkPermission(p)
        }
        manager.checkPackageAccess("com.sun.jna")
        manager.checkPackageAccess("com.lagradost.desktop.isolate")
    }

    /** The folders extensions may read and write: the data folder and the temporary folder (excluding sensitive host paths); read only: the app, the Java runtime, Windows */
    private fun computeRoots(): SandboxRules.Roots {
        fun norm(f: String?) = f?.let { SandboxRules.normalize(it) }
        val dataDir = runCatching { AndroidRuntime.dataDir }.getOrNull()
        val data = norm(dataDir?.absolutePath)
        val tmpDir = System.getProperty("java.io.tmpdir")?.let { File(it) }
        val tmp = norm(tmpDir?.path)
        val write = listOfNotNull(data, tmp)
        val read = LinkedHashSet<String>(write)
        listOf(System.getProperty("java.home"), System.getProperty("user.dir"), System.getenv("SystemRoot"), System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"), System.getenv("ProgramData"))
            .forEach { norm(it)?.let(read::add) }
        // the app's own folder: where its jars are (the classpath entries' folders; a packaged app has them all in one)
        System.getProperty("java.class.path").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }.forEach { entry ->
            norm(File(entry).absoluteFile.parent)?.let(read::add)
        }
        System.getProperty("jpackage.app-path")?.let { norm(File(it).absoluteFile.parent)?.let(read::add) }
        // folders the app itself keeps files in and that code of the app writes while an extension is further down the stack: Skia's extracted library
        val shared = listOfNotNull(
            System.getProperty("user.home")?.let { File(it, ".skiko").path },
        ).mapNotNull(::norm)
        // sensitive host files/directories that extensions must never read or write (host code accesses them through SandboxGate.run)
        val deny = buildList {
            if (dataDir != null) {
                norm(File(dataDir, "isolation").path)?.let(::add)
                norm(File(dataDir, "backups").path)?.let(::add)
                norm(File(dataDir, com.lagradost.desktop.runtime.SharedPreferencesImpl.SIDECAR_DIR_NAME).path)?.let(::add)
                norm(File(dataDir, com.lagradost.desktop.runtime.SharedPreferencesImpl.HOST_PREFS_DIR_NAME).path)?.let(::add)
                val prefs = File(dataDir, "shared_prefs")
                for (name in listOf(
                    "com.lagradost.cloudstream3_preferences.xml",
                    "com.lagradost.cloudstream3_preferences.xml.tmp",
                    "com.lagradost.cloudstream3_preferences.xml.bak",
                    "com.lagradost.cloudstream3_preferences.xml.wal",
                    "com.lagradost.cloudstream3_preferences.lock",
                    "rebuild_preference.xml",
                    "rebuild_preference.xml.tmp",
                    "rebuild_preference.xml.bak",
                    "rebuild_preference.xml.wal",
                    "rebuild_preference.lock",
                )) norm(File(prefs, name).path)?.let(::add)
            }
            if (tmpDir != null) {
                norm(File(tmpDir, "cloudstream-update").path)?.let(::add)
                norm(File(tmpDir, "cloudstream-desktop").path)?.let(::add)
            }
            runCatching { com.lagradost.desktop.platform.DataKeep.folder?.path }.getOrNull()?.let(::norm)?.let(::add)
        }.distinct()
        return SandboxRules.Roots((read + shared).distinct(), (write + shared).distinct(), deny)
    }

    // ------------------------------------------------------------------------------------------------------------------------------------------------

    /** What the call stack says: the extension on it (null: none), whether the extension's own code made the call, and the immediate non-JDK caller class */
    internal class Inspection(val loader: BaseDexClassLoader?, val direct: Boolean, val caller: Class<*>? = null)

    private val walker: StackWalker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)

    /**
     * Only the thin JDK security/reflection/classloader/file-IO plumbing frames (plus the sandbox itself) are
     * transparent when checking whether an extension invoked a privileged operation directly.
     * Higher-level JDK subsystems (`sun.net.www.*`, `java.util.ServiceLoader`, `sun.util.locale.*`, `javax.net.ssl.*`,
     * `java.util.concurrent.atomic.*`, etc.) are NOT skipped, so their own internal reflection/init is not falsely
     * blamed on the extension as a direct call.
     */
    private fun isInternal(className: String): Boolean =
        className.startsWith("com.lagradost.desktop.sandbox.") ||
            className == "java.lang.SecurityManager" ||
            className == "java.security.AccessController" ||
            className == "java.lang.System" ||
            className == "java.lang.Runtime" ||
            className == "java.lang.Class" ||
            className.startsWith("java.lang.Class$") ||
            className == "java.lang.ClassLoader" ||
            className.startsWith("java.lang.ClassLoader$") ||
            className == "java.security.SecureClassLoader" ||
            className == "java.net.URLClassLoader" ||
            className.startsWith("java.net.URLClassLoader$") ||
            className.startsWith("java.lang.reflect.") ||
            className.startsWith("jdk.internal.reflect.") ||
            className.startsWith("java.lang.invoke.") ||
            className.startsWith("jdk.internal.loader.") ||
            className.startsWith("java.io.File") ||
            className == "java.io.RandomAccessFile" ||
            className.startsWith("java.nio.file.") ||
            className.startsWith("sun.nio.fs.") ||
            className.startsWith("java.lang.Process")

    /** Extra runtime frames hidden only when formatting stack summaries for logs ([whereAmI]). */
    private fun isLogNoise(className: String): Boolean =
        isInternal(className) ||
            className.startsWith("java.") ||
            className.startsWith("javax.") ||
            className.startsWith("jdk.") ||
            className.startsWith("sun.") ||
            className.startsWith("com.sun.") ||
            className.startsWith("kotlin.") ||
            className.startsWith("kotlinx.coroutines.")

    /**
     * JDK boot-classloader classes that must NEVER act as a trusted `AccessController.doPrivileged` boundary
     * (e.g., reflection/classloader/process/IO entry points that an extension invokes directly).
     */
    private fun isBlockedPrivilegedCaller(className: String): Boolean =
        className.startsWith("java.lang.Class") ||
            className.startsWith("java.lang.reflect.") ||
            className.startsWith("java.net.URLClassLoader") ||
            className.startsWith("java.io.File") ||
            className.startsWith("java.nio.file.") ||
            className.startsWith("java.lang.Process") ||
            className == "java.lang.Runtime" ||
            className.startsWith("java.net.Socket") ||
            className.startsWith("java.net.ServerSocket") ||
            className.startsWith("java.net.DatagramSocket")

    /**
     * Whether a permission check may honor a JDK boot-classloader (`classLoader == null`) `AccessController.doPrivileged`
     * boundary (e.g. `HttpURLConnection.<clinit>` calling `GetPropertyAction.privilegedGetProperties()`, `ServiceLoader`
     * loading `CLDRLocaleDataMetaInfo` for `SimpleDateFormat`/`Calendar`, or `AtomicIntegerFieldUpdater` in JDK/coroutines).
     * Never enabled for file, socket, process, exitVM, SecurityManager, or package-access checks.
     */
    private fun mayHonorJdkDoPrivileged(perm: Permission): Boolean = when (perm) {
        is java.util.PropertyPermission -> true
        is java.lang.reflect.ReflectPermission -> perm.name == "suppressAccessChecks"
        is RuntimePermission -> {
            val n = perm.name
            n == "accessDeclaredMembers" || n.startsWith("loadLibrary.")
        }
        else -> false
    }

    internal fun inspect(respectJdkDoPrivileged: Boolean = false): Inspection = walker.walk { frames ->
        var direct: Boolean? = null
        var caller: Class<*>? = null
        var found: BaseDexClassLoader? = null
        val it = frames.iterator()
        while (it.hasNext()) {
            val frame = it.next()
            val c = frame.declaringClass
            val loader = c.classLoader
            if (loader is BaseDexClassLoader) {
                if (direct == null) {
                    direct = true
                    caller = c
                }
                found = loader
                break
            }
            if (respectJdkDoPrivileged &&
                c.name == "java.security.AccessController" &&
                frame.methodName.startsWith("doPrivileged") &&
                it.hasNext()
            ) {
                val privCaller = it.next().declaringClass
                if (privCaller.classLoader == null && !isBlockedPrivilegedCaller(privCaller.name)) {
                    // Trusted JDK boot-library privileged block (no extension frame appeared inside it)
                    break
                }
                if (privCaller.classLoader is BaseDexClassLoader) {
                    if (direct == null) {
                        direct = true
                        caller = privCaller
                    }
                    found = privCaller.classLoader as BaseDexClassLoader
                    break
                }
                if (direct == null && !isInternal(privCaller.name)) {
                    direct = false
                    caller = privCaller
                }
                continue
            }
            if (direct == null && !isInternal(c.name)) {
                direct = false
                caller = c
            }
        }
        Inspection(found, direct == true, caller)
    }

    /** True when the immediate non-JDK caller is host code already inside [pkg] (e.g. a host class loading its own lambda before entering [SandboxGate]). */
    private fun isSameHostPackageCaller(seen: Inspection, pkg: String): Boolean {
        val c = seen.caller ?: return false
        if (c.classLoader is BaseDexClassLoader) return false
        val callerPkg = c.packageName
        return callerPkg == pkg || callerPkg.startsWith("$pkg.")
    }

    /** The name of the extension whose code is running (on this thread's stack), or null: for the app's own gates (a link that an extension opens) */
    fun extensionOnStack(): String? = if (state == State.Off || state == State.Unavailable) null else inspect().loader?.takeUnless(::isLoaderTrusted)?.let(::nameOf)

    private fun fileOf(loader: BaseDexClassLoader): File? =
        loader.dexPath?.substringBefore(File.pathSeparator)?.takeIf { it.isNotBlank() }?.let { File(it) }

    private fun isLoaderTrusted(loader: BaseDexClassLoader): Boolean {
        ensureTrustedLoaded()
        val file = fileOf(loader)
        val known = file?.let { knownPlugins[pathKey(it)] }
        val name = known?.name ?: nameOf(loader)
        if (file == null) return isTrusted(name)
        val candidates = trustedMap.values.filter { it.hasStrongIdentity && it.normalizedName == name.trim().lowercase(Locale.ROOT) }
        if (candidates.isEmpty()) return false
        val needsHash = candidates.any { it.normalizedSha256 != null }
        val sha = if (needsHash) sha256Of(file) else null
        return candidates.any { it.matches(name, known?.url, sha) }
    }

    /** "StreamPlay.798583540.cs3" is the extension StreamPlay */
    private fun nameOf(loader: BaseDexClassLoader): String =
        loader.dexPath?.let { File(it.substringBefore(File.pathSeparator)).nameWithoutExtension.replace(Regex("[.]-?[0-9]+$"), "") }?.takeIf { it.isNotBlank() } ?: "an extension"

    /** The first frames of the stack that are not the JDK's or the sandbox's: where an extension was when it was stopped (for the log) */
    private fun whereAmI(): String = runCatching {
        walker.walk { frames -> frames.filter { !isLogNoise(it.className) }.limit(4).map { it.className.substringAfterLast('.') + "." + it.methodName }.toList() }.joinToString(" < ")
    }.getOrDefault("")

    private fun record(plugin: String, what: String, blocked: Boolean, loader: BaseDexClassLoader? = null) {
        blockedCount.incrementAndGet()
        val now = System.currentTimeMillis()
        val file = loader?.let(::fileOf)
        val known = file?.let { knownPlugins[pathKey(it)] }
        val url = known?.url?.takeIf(::isHttpUrl)
        val sha = if (url == null) sha256Of(file) else null
        val duplicate = synchronized(recent) {
            val last = recent.lastOrNull { it.plugin == plugin && it.what == what }
            val dup = last != null && now - last.time < 5_000
            if (!dup) { recent.addLast(Event(now, plugin, what, blocked, url, sha)); while (recent.size > 100) recent.removeFirst() }
            dup
        }
        if (duplicate) return
        Log.w(TAG, "${if (blocked) "refused" else "would refuse"}: $plugin tried to $what  [${whereAmI()}]")
        if (blocked && told.add(plugin)) {
            runCatching { com.lagradost.desktop.ui.Toasts.show("$plugin was stopped from trying to $what. See Settings > Advanced > Network and security.", true) }
        }
    }

    /** Refuses an action of an extension from outside the permission checks: the app's gates (a link or a file that an extension asked to open) */
    fun refuse(plugin: String, what: String): Nothing {
        record(plugin, what, blocked = state == State.Active)
        throw SecurityException("CloudStream's extension sandbox refused: $plugin tried to $what")
    }

    private class Manager(private val roots: SandboxRules.Roots, private val audit: Boolean) : SecurityManager() {
        private val busy = ThreadLocal.withInitial { BooleanArray(1) }

        override fun checkPermission(perm: Permission) {
            // the check itself reads properties and paths, and those are checked again
            val flag = busy.get()
            if (flag[0]) return
            flag[0] = true
            try {
                // SocketPermission evaluation resolves DNS via PrivateNetworkGuard; check stack first so host sockets never pay OS DNS overhead
                val verdict: SandboxRules.Verdict
                val seen: Inspection
                val loader: BaseDexClassLoader
                if (perm is java.net.SocketPermission) {
                    if (SandboxGate.isTrusted()) return
                    seen = inspect()
                    loader = seen.loader ?: return
                    if (isLoaderTrusted(loader)) return
                    verdict = SandboxRules.violation(perm, roots)
                    if (verdict === SandboxRules.Verdict.Fine) return
                } else {
                    verdict = SandboxRules.violation(perm, roots)
                    if (verdict === SandboxRules.Verdict.Fine) return
                    if (SandboxGate.isTrusted()) return
                    seen = inspect(respectJdkDoPrivileged = mayHonorJdkDoPrivileged(perm))
                    loader = seen.loader ?: return
                    if (isLoaderTrusted(loader)) return
                }
                val what = when (verdict) {
                    is SandboxRules.Verdict.Denied -> verdict.what
                    is SandboxRules.Verdict.DeniedIfDirect -> if (seen.direct) verdict.what else return
                    else -> return
                }
                record(nameOf(loader), what, blocked = !audit, loader = loader)
                if (!audit) throw SecurityException("CloudStream's extension sandbox refused: ${nameOf(loader)} tried to $what")
            } finally {
                flag[0] = false
            }
        }

        override fun checkPermission(perm: Permission, context: Any?) = checkPermission(perm)

        /**
         * Loading a class of the system's internals or of JNA (the way to Windows' own functions) from an extension is refused. This runs for every class the app
         * loads, and loading one of OUR classes in here asks the same question again: the flag goes up before anything of ours is touched, and [warm] has
         * loaded the classes this needs before the manager is installed.
         */
        override fun checkPackageAccess(pkg: String) {
            val flag = busy.get()
            if (flag[0]) return
            flag[0] = true
            try {
                if (!SandboxRules.isBlockedPackage(pkg)) return
                if (SandboxGate.isTrusted()) return
                // host control packages are always refused when an extension is on the stack (unless host code already inside that package is loading its own lambda/inner class);
                // JNA/Unsafe are only refused for direct extension calls
                val seen = inspect()
                val loader = seen.loader ?: return
                if (isLoaderTrusted(loader)) return
                if (!seen.direct && (!SandboxRules.isHostPackage(pkg) || isSameHostPackageCaller(seen, pkg))) return
                record(nameOf(loader), "use the internals of the system ($pkg)", blocked = !audit, loader = loader)
                if (!audit) throw SecurityException("CloudStream's extension sandbox refused: ${nameOf(loader)} tried to use $pkg")
            } finally {
                flag[0] = false
            }
        }
    }
}
