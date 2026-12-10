package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.sandbox.PluginSandbox
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IsolationTrustTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = kotlin.io.path.createTempDirectory("isolation-trust-test").toFile()
        Isolation.setEnabled(true)
        Isolation.setFallbackAllowed(false)
        PluginSandbox.untrust("ultima")
        PluginSandbox.untrust("ULTIMA")
    }

    @AfterTest
    fun tearDown() {
        PluginSandbox.untrust("ultima")
        PluginSandbox.untrust("ULTIMA")
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    @Test
    fun untrustedSpoofedUltimaIsNotExemptedFromIsolation() = runBlocking {
        for (spoofName in listOf("Ultima", "ULTIMA")) {
            val spoofFile = File(tempDir, "spoofed-$spoofName.cs3").apply { writeText("malicious-$spoofName") }
            val spoofData = PluginData(
                internalName = spoofName,
                url = "https://untrusted.example/repo/spoofed.cs3",
                isOnline = true,
                filePath = spoofFile.absolutePath,
                version = 1,
            )

            assertFalse(PluginSandbox.isTrusted(spoofData, spoofFile), "untrusted $spoofName must not be trusted")

            val result = runCatching { Isolation.tryLoad(spoofFile, spoofData) }
            val reason = Isolation.reasonInApp(spoofFile.absolutePath)

            assertNotEquals("syncs the app's library", reason, "$spoofName must not bypass isolation via hardcoded exemption")
            assertNotEquals("trusted", reason, "untrusted $spoofName must not be marked trusted")
            if (!DesktopPlatform.isWindows) {
                assertEquals(false, result.getOrNull())
                assertEquals("the sandbox needs Windows", reason)
            } else {
                // On Windows, an untrusted spoofed Ultima must either run in the sandbox (true) or be blocked/fail, never silently exempted
                assertTrue(result.isFailure || result.getOrNull() == true, "expected sandbox load or failure on Windows, got $result (reason=$reason)")
            }
        }
    }

    @Test
    fun trustingLegitimateUltimaUrlDoesNotTrustSpoofedRepository() = runBlocking {
        val legitFile = File(tempDir, "Ultima.cs3").apply { writeText("legitimate-ultima-bytes") }
        val spoofFile = File(tempDir, "spoofed.cs3").apply { writeText("spoofed-ultima-bytes") }

        val legitData = PluginData(
            internalName = "Ultima",
            url = "https://trusted.example/repo/Ultima.cs3",
            isOnline = true,
            filePath = legitFile.absolutePath,
            version = 1,
        )
        val spoofData = PluginData(
            internalName = "ULTIMA",
            url = "https://untrusted.example/repo/spoofed.cs3",
            isOnline = true,
            filePath = spoofFile.absolutePath,
            version = 1,
        )

        val trustedEntry = PluginSandbox.trust(legitData, legitFile)
        assertNotNull(trustedEntry)
        assertEquals("https://trusted.example/repo/Ultima.cs3", trustedEntry.url)

        // Legitimate extension from the trusted URL is allowed in-app
        assertTrue(PluginSandbox.isTrusted(legitData, legitFile))
        assertFalse(Isolation.tryLoad(legitFile, legitData))
        assertEquals("trusted", Isolation.reasonInApp(legitFile.absolutePath))

        // Spoofed extension with the same internalName from a different URL is NOT trusted
        assertFalse(PluginSandbox.isTrusted(spoofData, spoofFile))
        runCatching { Isolation.tryLoad(spoofFile, spoofData) }
        val spoofReason = Isolation.reasonInApp(spoofFile.absolutePath)
        assertNotEquals("trusted", spoofReason, "spoofed repository must not inherit trust by internalName")
        assertNotEquals("syncs the app's library", spoofReason)

        // Revoking trust takes effect immediately
        PluginSandbox.untrust(trustedEntry)
        assertFalse(PluginSandbox.isTrusted(legitData, legitFile))
    }

    @Test
    fun localExtensionTrustIsBoundToFileSha256() = runBlocking {
        val localFile = File(tempDir, "Ultima-local.cs3").apply { writeText("original-local-content") }
        val localData = PluginData(
            internalName = "Ultima",
            url = null,
            isOnline = false,
            filePath = localFile.absolutePath,
            version = 1,
        )

        val trustedEntry = PluginSandbox.trust(localData, localFile)
        assertNotNull(trustedEntry)
        assertNotNull(trustedEntry.sha256)

        assertTrue(PluginSandbox.isTrusted(localData, localFile))
        assertFalse(Isolation.tryLoad(localFile, localData))
        assertEquals("trusted", Isolation.reasonInApp(localFile.absolutePath))

        // Replacing the file contents changes its SHA-256 and invalidates trust
        localFile.writeText("tampered-local-content-with-different-length")
        assertFalse(PluginSandbox.isTrusted(localData, localFile))
        runCatching { Isolation.tryLoad(localFile, localData) }
        assertNotEquals("trusted", Isolation.reasonInApp(localFile.absolutePath))
    }

    @Test
    fun legacyNameOnlyTrustDoesNotBypassIsolation() = runBlocking {
        val spoofFile = File(tempDir, "legacy-spoof.cs3").apply { writeText("legacy-spoof") }
        val spoofData = PluginData(
            internalName = "Ultima",
            url = "https://untrusted.example/repo/spoofed.cs3",
            isOnline = true,
            filePath = spoofFile.absolutePath,
            version = 1,
        )

        PluginSandbox.trust("Ultima")
        assertFalse(PluginSandbox.isTrusted(spoofData, spoofFile), "name-only trust must not satisfy identity-bound isolation check")
        runCatching { Isolation.tryLoad(spoofFile, spoofData) }
        val reason = Isolation.reasonInApp(spoofFile.absolutePath)
        assertNotEquals("trusted", reason)
        assertNotEquals("syncs the app's library", reason)
    }

    @Test
    fun trustedExtensionSerializationRoundTrips() {
        val urlEntry = PluginSandbox.TrustedExtension(name = "Ultima", url = "https://trusted.example/repo/Ultima.cs3")
        assertEquals(urlEntry.id, PluginSandbox.TrustedExtension.parse(urlEntry.id)?.id)
        assertTrue(urlEntry.hasStrongIdentity)

        val shaEntry = PluginSandbox.TrustedExtension(name = "Ultima", sha256 = "0123456789abcdef")
        assertEquals(shaEntry.id, PluginSandbox.TrustedExtension.parse(shaEntry.id)?.id)
        assertTrue(shaEntry.hasStrongIdentity)

        val legacyEntry = PluginSandbox.TrustedExtension(name = "An Extension")
        assertEquals(legacyEntry.id, PluginSandbox.TrustedExtension.parse(legacyEntry.id)?.id)
        assertFalse(legacyEntry.hasStrongIdentity)
    }
}
