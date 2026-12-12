package com.lagradost.desktop.sandbox

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import java.awt.AWTPermission
import java.io.File
import java.io.FilePermission
import java.lang.reflect.ReflectPermission
import java.net.NetPermission
import java.net.SocketPermission
import java.nio.file.LinkPermission
import java.nio.file.Paths
import java.security.Permission
import java.security.SecurityPermission
import java.util.PropertyPermission

/**
 * What the extension sandbox stops an extension from doing. Pure rules, no state: [violation] says in words what a permission check is, or null when
 * it is fine for an extension (reading its own files, the network, reflection on its own classes, threads ... everything not listed here).
 *
 * The rules are a deny-list on purpose. Extensions are Android code and use the whole JDK, a long list of permissions that would have to be granted
 * one by one breaks them; what is listed is what an extension has no business doing and what malware does:
 *
 *  - run a program (also through the shell's "open" of a file),
 *  - read files outside the app's own folders (the profile: documents, browser data, keys) and change or delete files outside the data folder and
 *    the temporary folder (a startup entry, a document), or touch sensitive host files (IPC tokens, trust store, main preferences, isolation/update dirs),
 *  - end the app or turn the sandbox off, load native libraries, create a class loader of its own, use the JDK's, JNA's, or host control internals,
 *  - write system properties, suppress reflection access checks directly, or connect to loopback/private/link-local network addresses,
 *  - take screenshots, watch the keyboard or read the clipboard, change the proxy, cookie or certificate handling of the whole app, make links.
 */
internal object SandboxRules {
    /** Folders as [normalize] writes them: lower case, backslashes, no trailing separator */
    class Roots(val read: List<String>, val write: List<String>, val deny: List<String> = emptyList())

    /** Host control packages that extensions may never access, directly or indirectly */
    val hostPackages = listOf(
        "com.lagradost.desktop.sandbox",
        "com.lagradost.desktop.isolate",
        "com.lagradost.desktop.platform",
        "com.lagradost.desktop.update",
    )

    /** Packages an extension may not load a class from (its own code is loaded by its own loader; these are the JDK's and the app's way to the system) */
    val blockedPackages = listOf("sun.misc", "com.sun.jna") + hostPackages

    fun isHostPackage(pkg: String): Boolean = hostPackages.any { pkg == it || pkg.startsWith("$it.") }

    fun isBlockedPackage(pkg: String): Boolean = blockedPackages.any { pkg == it || pkg.startsWith("$it.") }

    /** The words for a permission an extension may not have, or null; [directCaller] tells (lazily) whether the extension's own code made the call */
    sealed interface Verdict {
        object Fine : Verdict
        class Denied(val what: String) : Verdict

        /** Denied when the extension's own code made the call (reflection on the JDK's classes), fine when a library did it for the extension's data */
        class DeniedIfDirect(val what: String) : Verdict
    }

    fun violation(p: Permission, paths: Roots): Verdict {
        return when (p) {
            is FilePermission -> file(p, paths)
            is RuntimePermission -> runtime(p)
            is PropertyPermission -> if ("write" in p.actions) Verdict.Denied("change the system property ${p.name}") else Verdict.Fine
            is SocketPermission -> socket(p)
            is ReflectPermission -> if (p.name == "suppressAccessChecks") Verdict.DeniedIfDirect("bypass access checks") else Verdict.Fine
            is AWTPermission -> when (p.name) {
                "createRobot", "readDisplayPixels" -> Verdict.Denied("take screenshots")
                "watchMousePointer", "listenToAllAWTEvents", "accessEventQueue" -> Verdict.Denied("watch the keyboard and the mouse")
                "accessClipboard" -> Verdict.Denied("use the clipboard")
                else -> Verdict.Fine
            }
            is NetPermission -> when (p.name) {
                "setDefaultAuthenticator", "setProxySelector", "setCookieHandler", "setResponseCache", "specifyStreamHandler" -> Verdict.Denied("change how the app uses the network")
                else -> Verdict.Fine
            }
            is SecurityPermission -> {
                val n = p.name
                if (n.startsWith("setPolicy") || n.startsWith("createPolicy") || n.startsWith("getPolicy") || n.startsWith("setProperty") ||
                    n == "createAccessControlContext" || n == "getDomainCombiner" || n.startsWith("removeProvider") || n.startsWith("clearProviderProperties")
                ) Verdict.Denied("change the security settings") else Verdict.Fine
            }
            is LinkPermission -> Verdict.Denied("create a link to a file")
            else -> Verdict.Fine
        }
    }

    private fun runtime(p: RuntimePermission): Verdict {
        val n = p.name
        return when {
            n.startsWith("exitVM") -> Verdict.Denied("end the app")
            n == "setSecurityManager" || n == "createSecurityManager" -> Verdict.Denied("turn the sandbox off")
            // the next ones are refused when the extension's own code asks: the app's libraries do these things (Skia loads its library the first time it draws,
            // Rhino makes a class loader for the script it compiles, Jackson looks inside the extension's classes) with an extension further down the stack
            n.startsWith("loadLibrary") -> Verdict.DeniedIfDirect("load a native library")
            n == "manageProcess" -> Verdict.Denied("control other programs")
            n == "createClassLoader" -> Verdict.DeniedIfDirect("load code of its own")
            n == "accessDeclaredMembers" -> Verdict.DeniedIfDirect("look inside the classes of the system")
            n.startsWith("accessClassInPackage.") -> {
                val pkg = n.removePrefix("accessClassInPackage.")
                when {
                    isHostPackage(pkg) -> Verdict.Denied("use the internals of the system")
                    isBlockedPackage(pkg) -> Verdict.DeniedIfDirect("use the internals of the system")
                    else -> Verdict.Fine
                }
            }
            else -> Verdict.Fine
        }
    }

    private fun socket(p: SocketPermission): Verdict {
        val actions = p.actions
        val listen = "listen" in actions
        val connect = "connect" in actions
        val accept = "accept" in actions
        if (!listen && !connect && !accept) return Verdict.Fine
        if (listen) return Verdict.Denied("listen on a local port (${short(p.name)})")
        val rawHost = socketHost(p.name)
        val host = if (rawHost.startsWith("*.")) rawHost.removePrefix("*.") else rawHost
        if (host.isEmpty() || host == "*" || !PrivateNetworkGuard.hostAllowed(host)) {
            return Verdict.Denied("connect to the local network (${short(p.name)})")
        }
        return Verdict.Fine
    }

    private fun socketHost(name: String): String {
        val s = name.trim()
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            return if (end > 1) s.substring(1, end).lowercase() else s.lowercase()
        }
        val firstColon = s.indexOf(':')
        val lastColon = s.lastIndexOf(':')
        if (firstColon != lastColon) return s.lowercase()
        return (if (firstColon >= 0) s.substring(0, firstColon) else s).lowercase()
    }

    private fun file(p: FilePermission, paths: Roots): Verdict {
        val actions = p.actions
        val name = p.name
        if ("execute" in actions) return Verdict.Denied("run the program ${short(name)}")
        val write = "write" in actions || "delete" in actions
        val read = "read" in actions
        if (!write && !read) return Verdict.Fine
        val path = normalize(name)
        if (write) {
            if (path == null || !within(path, paths.write) || isDeniedPath(path, paths.deny) || isMergedTrustStore(path)) {
                return Verdict.Denied((if ("write" !in actions) "delete the file " else "change the file ") + short(name))
            }
        } else if (path == null || !within(path, paths.read) || isDeniedPath(path, paths.deny)) {
            return Verdict.Denied("read the file ${short(name)}")
        } else if (isMergedTrustStore(path)) {
            // Public CA root bundle (javax.net.ssl.trustStore): allow indirect reads by Conscrypt/TrustManagerFactory/OkHttpClient
            // while still blocking direct file reads by extension code and unconditionally blocking writes/deletes above.
            return Verdict.DeniedIfDirect("read the file ${short(name)}")
        }
        return Verdict.Fine
    }

    internal fun isMergedTrustStore(path: String): Boolean {
        val lastSep = path.lastIndexOf('\\')
        val fileName = if (lastSep >= 0) path.substring(lastSep + 1) else path
        return fileName.startsWith("cacerts-merged") && (fileName.endsWith(".p12") || fileName.endsWith(".p12.tmp"))
    }

    internal fun isDeniedPath(path: String, deny: List<String>): Boolean {
        if (deny.isNotEmpty() && within(path, deny)) return true
        val lastSep = path.lastIndexOf('\\')
        val fileName = if (lastSep >= 0) path.substring(lastSep + 1) else path
        if ((fileName.startsWith("ipc-") || fileName.startsWith("devserver-")) && fileName.endsWith(".token")) return true
        if (path.endsWith("\\backups") || path.contains("\\backups\\")) return true
        val sidecarDir = "\\${com.lagradost.desktop.runtime.SharedPreferencesImpl.SIDECAR_DIR_NAME}"
        if (path.endsWith(sidecarDir) || path.contains("$sidecarDir\\")) return true
        val hostPrefsDir = "\\${com.lagradost.desktop.runtime.SharedPreferencesImpl.HOST_PREFS_DIR_NAME}"
        if (path.endsWith(hostPrefsDir) || path.contains("$hostPrefsDir\\")) return true
        val prefIdx = path.lastIndexOf("\\shared_prefs\\")
        if (prefIdx >= 0) {
            val prefName = path.substring(prefIdx + "\\shared_prefs\\".length)
            if (prefName.startsWith("com.lagradost.cloudstream3_preferences.") ||
                prefName.startsWith("rebuild_preference.")
            ) return true
        }
        if (path.endsWith("\\cloudstream-update") || path.contains("\\cloudstream-update\\")) return true
        if (path.endsWith("\\cloudstream-desktop") || path.contains("\\cloudstream-desktop\\")) return true
        return false
    }

    /** A path as the rules compare it: absolute, lower case, backslashes, no wildcard tail; null for "all files" and for a path that is not one */
    fun normalize(name: String): String? {
        if (name == "<<ALL FILES>>") return null
        var n = name
        if (n.endsWith("\\-") || n.endsWith("/-") || n.endsWith("\\*") || n.endsWith("/*")) n = n.dropLast(2)
        if (File.separatorChar != '\\' && n.length >= 3 && n[0].isLetter() && n[1] == ':' && (n[2] == '\\' || n[2] == '/')) {
            val parts = n.substring(3).replace('/', '\\').split('\\')
            val stack = ArrayList<String>(parts.size)
            for (part in parts) {
                when {
                    part.isEmpty() || part == "." -> {}
                    part == ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    else -> stack.add(part)
                }
            }
            val drive = n.substring(0, 2).lowercase()
            return if (stack.isEmpty()) drive else "$drive\\${stack.joinToString("\\").lowercase()}"
        }
        return runCatching { Paths.get(n).toAbsolutePath().normalize().toString() }.getOrNull()?.lowercase()?.replace('/', '\\')?.trimEnd('\\')?.takeIf { it.isNotEmpty() }
    }

    fun within(path: String, roots: List<String>): Boolean = roots.any { path == it || path.startsWith("$it\\") }

    private fun short(name: String): String = if (name.length <= 70) name else "…" + name.takeLast(68)
}
