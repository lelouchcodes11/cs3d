package com.lagradost.desktop.sandbox

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import java.awt.AWTPermission
import java.io.FilePermission
import java.lang.reflect.ReflectPermission
import java.net.NetPermission
import java.net.SocketPermission
import java.nio.file.LinkPermission
import java.security.SecurityPermission
import java.util.PropertyPermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SandboxRulesTest {
    private val data = "c:\\users\\me\\appdata\\roaming\\cloudstream"
    private val keep = "c:\\users\\me\\appdata\\local\\cloudstream-keep"
    private val roots = SandboxRules.Roots(
        read = listOf(data, "c:\\temp", "c:\\program files\\cloudstream", "c:\\windows"),
        write = listOf(data, "c:\\temp"),
        deny = listOf(
            "$data\\isolation",
            "$data\\shared_prefs\\com.lagradost.cloudstream3_preferences.xml",
            "$data\\shared_prefs\\rebuild_preference.xml",
            "c:\\temp\\cloudstream-update",
            "c:\\temp\\cloudstream-desktop",
            keep,
        ),
    )

    private fun what(p: java.security.Permission): String? = when (val v = SandboxRules.violation(p, roots)) {
        is SandboxRules.Verdict.Denied -> v.what
        is SandboxRules.Verdict.DeniedIfDirect -> v.what
        else -> null
    }
    private fun fine(p: java.security.Permission) = assertTrue(SandboxRules.violation(p, roots) === SandboxRules.Verdict.Fine, "should be allowed: $p")

    @Test
    fun runningAProgramIsRefusedWhereverItIs() {
        assertTrue(what(FilePermission("c:\\windows\\system32\\cmd.exe", "execute"))!!.startsWith("run the program"))
        assertTrue(what(FilePermission("<<ALL FILES>>", "execute"))!!.startsWith("run the program"))
        assertTrue(what(FilePermission("c:\\users\\me\\appdata\\roaming\\cloudstream\\evil.exe", "execute"))!!.startsWith("run the program"))
    }

    @Test
    fun theDataFolderTheTemporaryFolderAndTheAppCanBeRead() {
        fine(FilePermission("$data\\code_cache\\dex-jvm\\x.jar", "read"))
        fine(FilePermission("c:\\temp\\a.tmp", "read,write"))
        fine(FilePermission("C:\\Program Files\\CloudStream\\app\\app.jar", "read"))
        fine(FilePermission("C:\\Windows\\Fonts\\arial.ttf", "read"))
        // the case of the path does not matter on Windows, and neither do forward slashes or ..
        fine(FilePermission("C:/Users/Me/AppData/Roaming/CloudStream/files/../shared_prefs/a.xml", "read"))
    }

    @Test
    fun theUsersOwnFilesAreNotReadable() {
        assertEquals("read the file c:\\users\\me\\documents\\passwords.txt", what(FilePermission("c:\\users\\me\\documents\\passwords.txt", "read")))
        assertTrue(what(FilePermission("c:\\users\\me\\appdata\\local\\google\\chrome\\user data\\default\\login data", "read"))!!.startsWith("read the file "))
        assertTrue(what(FilePermission("<<ALL FILES>>", "read"))!!.startsWith("read the file "))
    }

    @Test
    fun filesAreChangedOnlyInTheDataFolderAndTheTemporaryFolder() {
        fine(FilePermission("$data\\files\\a.json", "write"))
        fine(FilePermission("$data\\files\\a.json", "delete"))
        assertTrue(what(FilePermission("c:\\users\\me\\appdata\\roaming\\microsoft\\windows\\start menu\\programs\\startup\\run.bat", "write"))!!.startsWith("change the file "))
        assertTrue(what(FilePermission("c:\\users\\me\\documents\\thesis.docx", "delete"))!!.startsWith("delete the file "))
        // a program folder is readable but not writable
        assertTrue(what(FilePermission("c:\\program files\\cloudstream\\app\\app.jar", "write"))!!.startsWith("change the file "))
        // a sibling folder whose name starts like the data folder is not the data folder
        assertTrue(what(FilePermission("$data-evil\\x", "write")) != null)
    }

    @Test
    fun endingTheAppAndTurningTheSandboxOffAreRefused() {
        assertEquals("end the app", what(RuntimePermission("exitVM.0")))
        assertEquals("turn the sandbox off", what(RuntimePermission("setSecurityManager")))
        assertEquals("load a native library", what(RuntimePermission("loadLibrary.evil")))
        assertEquals("control other programs", what(RuntimePermission("manageProcess")))
        assertEquals("use the internals of the system", what(RuntimePermission("accessClassInPackage.sun.misc")))
        assertEquals("use the internals of the system", what(RuntimePermission("accessClassInPackage.com.sun.jna.platform.win32")))
    }

    @Test
    fun whatAnExtensionNeedsIsNotOnTheList() {
        fine(RuntimePermission("getClassLoader"))
        fine(RuntimePermission("setContextClassLoader"))
        fine(RuntimePermission("modifyThread"))
        fine(RuntimePermission("shutdownHooks"))
        fine(RuntimePermission("getenv.PATH"))
        fine(RuntimePermission("accessClassInPackage.org.mozilla.javascript"))
        val resolver = PrivateNetworkGuard.testResolver
        try {
            PrivateNetworkGuard.testResolver = { host ->
                assertEquals("example.com", host)
                arrayOf(java.net.InetAddress.getByName("93.184.216.34"))
            }
            fine(SocketPermission("example.com:443", "connect,resolve"))
        } finally {
            PrivateNetworkGuard.testResolver = resolver
        }
        fine(SocketPermission("8.8.8.8:443", "connect,resolve"))
        fine(PropertyPermission("user.dir", "read"))
        fine(SecurityPermission("insertProvider.BC"))
        fine(NetPermission("getProxySelector"))
        fine(AWTPermission("showWindowWithoutWarningBanner"))
    }

    @Test
    fun reflectionIntoTheSystemAndLoadingCodeAreRefusedOnlyWhenTheExtensionDoesItItself() {
        val inside = SandboxRules.violation(RuntimePermission("accessDeclaredMembers"), roots)
        assertTrue(inside is SandboxRules.Verdict.DeniedIfDirect)
        assertTrue(SandboxRules.violation(RuntimePermission("createClassLoader"), roots) is SandboxRules.Verdict.DeniedIfDirect)
        assertTrue(SandboxRules.violation(RuntimePermission("loadLibrary.evil"), roots) is SandboxRules.Verdict.DeniedIfDirect)
        assertTrue(SandboxRules.violation(RuntimePermission("accessClassInPackage.sun.misc"), roots) is SandboxRules.Verdict.DeniedIfDirect)
        assertTrue(SandboxRules.violation(ReflectPermission("suppressAccessChecks"), roots) is SandboxRules.Verdict.DeniedIfDirect)
    }

    @Test
    fun writingSystemPropertiesIsRefusedWhileReadingIsAllowed() {
        assertTrue(SandboxRules.violation(PropertyPermission("cloudstream.isolation", "write"), roots) is SandboxRules.Verdict.Denied)
        assertTrue(SandboxRules.violation(PropertyPermission("cloudstream.sandbox", "write"), roots) is SandboxRules.Verdict.Denied)
        assertTrue(SandboxRules.violation(PropertyPermission("*", "read,write"), roots) is SandboxRules.Verdict.Denied)
        fine(PropertyPermission("cloudstream.isolation", "read"))
        fine(PropertyPermission("java.version", "read"))
    }

    @Test
    fun hostControlPackagesAreBlockedUnconditionally() {
        for (pkg in listOf(
            "com.lagradost.desktop.sandbox",
            "com.lagradost.desktop.isolate",
            "com.lagradost.desktop.isolate.sub",
            "com.lagradost.desktop.platform",
            "com.lagradost.desktop.update",
        )) {
            assertTrue(SandboxRules.isBlockedPackage(pkg), "$pkg should be blocked")
            assertTrue(SandboxRules.isHostPackage(pkg), "$pkg should be a host package")
            assertTrue(
                SandboxRules.violation(RuntimePermission("accessClassInPackage.$pkg"), roots) is SandboxRules.Verdict.Denied,
                "accessClassInPackage.$pkg must be unconditionally denied",
            )
        }
        assertFalse(SandboxRules.isHostPackage("sun.misc"))
        assertFalse(SandboxRules.isHostPackage("com.sun.jna"))
    }

    @Test
    fun sensitiveHostPathsAreExcludedFromReadAndWrite() {
        val sensitive = listOf(
            "$data\\ipc-52525.token",
            "$data\\devserver-8765.token",
            "$data\\shared_prefs\\com.lagradost.cloudstream3_preferences.xml",
            "$data\\shared_prefs\\rebuild_preference.xml",
            "$data\\shared_prefs_host",
            "$data\\shared_prefs_host\\com.lagradost.cloudstream3_preferences.xml",
            "$data\\shared_prefs_host\\rebuild_preference.xml",
            "$data\\shared_prefs_runtime",
            "$data\\shared_prefs_runtime\\com.lagradost.cloudstream3_preferences.lock",
            "$data\\shared_prefs_runtime\\rebuild_preference.xml.wal",
            "$data\\isolation\\worker.jar",
            "c:\\temp\\cloudstream-update\\cloudstream-update.cmd",
            "c:\\temp\\cloudstream-desktop",
            "c:\\temp\\cloudstream-desktop\\ocr-deadbeef.ps1",
            "$keep\\shared_prefs\\rebuild_preference.xml",
        )
        for (path in sensitive) {
            assertTrue(SandboxRules.violation(FilePermission(path, "read"), roots) is SandboxRules.Verdict.Denied, "read must be denied: $path")
            assertTrue(SandboxRules.violation(FilePermission(path, "write"), roots) is SandboxRules.Verdict.Denied, "write must be denied: $path")
            assertTrue(SandboxRules.violation(FilePermission(path, "delete"), roots) is SandboxRules.Verdict.Denied, "delete must be denied: $path")
        }
        // Merged public CA trust store: direct reads by extension code are blocked, indirect TLS library reads (Conscrypt/OkHttp) are allowed,
        // and writes/deletes are always unconditionally denied so extensions cannot tamper with trusted roots.
        for (path in listOf("$data\\cacerts-merged.p12", "$data\\cacerts-merged.next.p12", "$data\\cacerts-merged.p12.tmp")) {
            assertTrue(SandboxRules.violation(FilePermission(path, "read"), roots) is SandboxRules.Verdict.DeniedIfDirect, "read must be DeniedIfDirect: $path")
            assertTrue(SandboxRules.violation(FilePermission(path, "write"), roots) is SandboxRules.Verdict.Denied, "write must be denied: $path")
            assertTrue(SandboxRules.violation(FilePermission(path, "delete"), roots) is SandboxRules.Verdict.Denied, "delete must be denied: $path")
        }
        // cloudstream-desktop and shared_prefs_host must also be denied by name even when roots.deny is empty (NTFS case-insensitive)
        val noExplicitDeny = SandboxRules.Roots(read = listOf(data, "c:\\temp"), write = listOf(data, "c:\\temp"), deny = emptyList())
        for (path in listOf(
            "c:\\temp\\cloudstream-desktop",
            "C:/Temp/CloudStream-Desktop/ocr-1234.ps1",
            "$data\\shared_prefs_host",
            "C:/Users/Me/AppData/Roaming/CloudStream/SHARED_PREFS_HOST",
            "C:/Users/Me/AppData/Roaming/CloudStream/Shared_Prefs_Host/Rebuild_Preference.XML",
            "C:\\Users\\Me\\AppData\\Roaming\\CloudStream\\Shared_Prefs_Host\\Com.Lagradost.Cloudstream3_Preferences.xml",
        )) {
            assertTrue(SandboxRules.violation(FilePermission(path, "read"), noExplicitDeny) is SandboxRules.Verdict.Denied, "read must be denied: $path")
            assertTrue(SandboxRules.violation(FilePermission(path, "write"), noExplicitDeny) is SandboxRules.Verdict.Denied, "write must be denied: $path")
            assertTrue(SandboxRules.violation(FilePermission(path, "delete"), noExplicitDeny) is SandboxRules.Verdict.Denied, "delete must be denied: $path")
        }
        // normal extension cache and other prefs remain allowed
        fine(FilePermission("$data\\code_cache\\dex-jvm\\plugin.jar", "read"))
        fine(FilePermission("$data\\shared_prefs\\other_plugin.xml", "read,write"))
        fine(FilePermission("$data\\shared_prefs", "read"))
    }

    @Test
    fun loopbackLinkLocalAndPrivateSocketsAreRefused() {
        for (target in listOf(
            "127.0.0.1:52525",
            "localhost:52525",
            "[::1]:8080",
            "0.0.0.0:80",
            "10.0.0.5:443",
            "172.16.0.9:80",
            "192.168.1.1:80",
            "169.254.169.254:80",
            "100.64.0.1:80",
            "[fe80::1]:80",
            "[fd00::1]:80",
            "printer.local:9100",
        )) {
            assertTrue(
                SandboxRules.violation(SocketPermission(target, "connect,resolve"), roots) is SandboxRules.Verdict.Denied,
                "connect to $target must be denied",
            )
            assertTrue(
                SandboxRules.violation(SocketPermission(target, "accept,resolve"), roots) is SandboxRules.Verdict.Denied,
                "accept from $target must be denied",
            )
        }
        assertTrue(SandboxRules.violation(SocketPermission("localhost:8080", "listen"), roots) is SandboxRules.Verdict.Denied)
        // public internet hosts remain allowed
        fine(SocketPermission("93.184.216.34:443", "connect,resolve"))
        fine(SocketPermission("[2606:4700:4700::1111]:443", "connect,resolve"))
    }

    @Test
    fun spyingOnTheScreenTheKeyboardAndTheClipboardIsRefused() {
        assertEquals("take screenshots", what(AWTPermission("createRobot")))
        assertEquals("take screenshots", what(AWTPermission("readDisplayPixels")))
        assertEquals("watch the keyboard and the mouse", what(AWTPermission("listenToAllAWTEvents")))
        assertEquals("use the clipboard", what(AWTPermission("accessClipboard")))
    }

    @Test
    fun theNetworkSettingsOfTheWholeAppAndTheSecuritySettingsAreRefused() {
        assertEquals("change how the app uses the network", what(NetPermission("setProxySelector")))
        assertEquals("change how the app uses the network", what(NetPermission("setCookieHandler")))
        assertEquals("change the security settings", what(SecurityPermission("setPolicy")))
        assertEquals("change the security settings", what(SecurityPermission("setProperty.package.access")))
        assertEquals("create a link to a file", what(LinkPermission("symbolic")))
    }

    @Test
    fun blockedPackagesIncludeSubpackages() {
        assertTrue(SandboxRules.isBlockedPackage("sun.misc"))
        assertTrue(SandboxRules.isBlockedPackage("com.sun.jna"))
        assertTrue(SandboxRules.isBlockedPackage("com.sun.jna.platform.win32"))
        assertFalse(SandboxRules.isBlockedPackage("com.sun.jnabar"))
        assertFalse(SandboxRules.isBlockedPackage("okhttp3"))
        assertFalse(SandboxRules.isBlockedPackage("java.net"))
        assertFalse(SandboxRules.isBlockedPackage("jdk.internal.misc"))
    }

    @Test
    fun normalizeHandlesWildcardsAndOddInput() {
        assertEquals("c:\\temp", SandboxRules.normalize("C:\\Temp\\-"))
        assertEquals("c:\\temp\\a", SandboxRules.normalize("c:/temp/./b/../a"))
        assertNull(SandboxRules.normalize("<<ALL FILES>>"))
    }

    @Test
    fun onlyPassiveFilesCanBeOpenedForAnExtension() {
        assertTrue(SafeOpen.isPassive(java.io.File("c:\\x\\movie.MKV")))
        assertTrue(SafeOpen.isPassive(java.io.File("sub.srt")))
        assertFalse(SafeOpen.isPassive(java.io.File("setup.exe")))
        assertFalse(SafeOpen.isPassive(java.io.File("run.bat")))
        assertFalse(SafeOpen.isPassive(java.io.File("link.lnk")))
        assertFalse(SafeOpen.isPassive(java.io.File("script.ps1")))
        assertFalse(SafeOpen.isPassive(java.io.File("noextension")))
    }
}
