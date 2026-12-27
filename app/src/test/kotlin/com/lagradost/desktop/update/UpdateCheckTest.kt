package com.lagradost.desktop.update

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Versions of release tags and the choice of the file that updates a copy of the app */
class UpdateCheckTest {
    private fun release(vararg names: String) = UpdateCheck.Release(
        tag = "v1.0.3", version = UpdateCheck.parseVersion("v1.0.3")!!, prerelease = false, notes = "", pageUrl = "https://example.org/r",
        assets = names.map { UpdateCheck.Asset(it, "https://example.org/$it", 10, null) },
    )

    @Test
    fun tagsAreOrderedByNumber() {
        val a = UpdateCheck.parseVersion("v1.0.9")!!
        val b = UpdateCheck.parseVersion("1.0.10")!!
        val c = UpdateCheck.parseVersion("v1.1")!!
        assertTrue(a < b)
        assertTrue(b < c)
        assertTrue(UpdateCheck.parseVersion("v1.0.3-beta.2")!!.preRelease)
        assertTrue(UpdateCheck.parseVersion("v1.0.3-beta.2")!! < UpdateCheck.parseVersion("v1.0.3")!!)
        assertNull(UpdateCheck.parseVersion("latest"))
    }

    @Test
    fun theFileFitsTheWayTheCopyWasInstalled() {
        val r = release("CloudStream-1.0.3-windows-x64.msi", "CloudStream-1.0.3-windows-x64-setup.exe", "CloudStream-1.0.3-windows-x64-portable.zip", "notes.txt")
        assertEquals("CloudStream-1.0.3-windows-x64-setup.exe", r.installerFor(UpdateCheck.InstallKind.Setup)?.name)
        assertEquals("CloudStream-1.0.3-windows-x64.msi", r.installerFor(UpdateCheck.InstallKind.Msi)?.name)
        assertEquals("CloudStream-1.0.3-windows-x64-portable.zip", r.installerFor(UpdateCheck.InstallKind.Portable)?.name)
        // a development run or an unknown copy is never given an installer
        assertNull(r.installerFor(UpdateCheck.InstallKind.Other))
    }

    @Test
    fun patchAssetPrefersExactDeltaThenUniversalPatch() {
        val r = UpdateCheck.Release(
            tag = "v1.5.1",
            version = UpdateCheck.parseVersion("v1.5.1")!!,
            prerelease = false,
            notes = "",
            pageUrl = "https://example.org/r",
            assets = listOf(
                UpdateCheck.Asset("CloudStream-1.5.1-windows-x64-setup.exe", "https://example.org/setup.exe", 200_000_000, null),
                UpdateCheck.Asset("CloudStream-1.5.1-windows-x64-patch.zip", "https://example.org/univ-patch.zip", 35_000_000, null),
                UpdateCheck.Asset("CloudStream-1.5.1-from-1.5.0-patch.zip", "https://example.org/delta.zip", 1_400_000, null),
            ),
        )
        assertEquals("CloudStream-1.5.1-from-1.5.0-patch.zip", r.patchFor("1.5.0")?.name)
        assertEquals("CloudStream-1.5.1-windows-x64-patch.zip", r.patchFor("1.4.0")?.name)
        assertEquals("512 KB", UpdateCheck.formatSize(512 * 1024L))
        assertEquals("1.4 MB", UpdateCheck.formatSize((1.4 * 1_048_576).toLong()))
        assertEquals("185 MB", UpdateCheck.formatSize(185L * 1_048_576L))
    }

    @Test
    fun aMissingFileIsNotReplacedByAnother() {
        // an MSI must not update a copy installed with the setup program (two installations), nor the other way round
        val onlyMsi = release("CloudStream-1.0.3-windows-x64.msi")
        assertNull(onlyMsi.installerFor(UpdateCheck.InstallKind.Setup))
        assertNull(onlyMsi.installerFor(UpdateCheck.InstallKind.Portable))
        assertNotNull(onlyMsi.installerFor(UpdateCheck.InstallKind.Msi))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun testClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Test
    fun downloadAssetResumesAfterMidStreamDropAndVerifiesSha256() = runBlocking {
        val payload = ByteArray(256 * 1024) { (it * 31 + 7).toByte() }
        val split = payload.size / 2
        val requests = AtomicInteger(0)
        val observedRanges = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/setup.exe") { ex ->
            val n = requests.incrementAndGet()
            val range = ex.requestHeaders.getFirst("Range")
            observedRanges.add(range)
            if (n == 1) {
                // Advertise full length, write only first half, then close abruptly to simulate mid-stream drop
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.write(payload, 0, split)
                ex.responseBody.flush()
                ex.close()
            } else {
                val offset = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                val rest = payload.copyOfRange(offset, payload.size)
                ex.responseHeaders.add("Content-Range", "bytes $offset-${payload.size - 1}/${payload.size}")
                ex.sendResponseHeaders(206, rest.size.toLong())
                ex.responseBody.use { it.write(rest) }
            }
        }
        server.start()
        val dir = Files.createTempDirectory("cs-update-resume").toFile()
        try {
            val url = "http://127.0.0.1:${server.address.port}/setup.exe"
            val asset = UpdateCheck.Asset("CloudStream-1.5.0-windows-x64-setup.exe", url, payload.size.toLong(), sha256Hex(payload))
            val out = UpdateCheck.downloadAsset(
                asset = asset,
                dir = dir,
                client = testClient(),
                requireChecksum = true,
                retryDelaysMs = listOf(10L, 10L),
            )
            assertTrue(out.isFile)
            assertContentEquals(payload, out.readBytes())
            assertFalse(File(dir, out.name + ".part").exists())
            assertEquals(2, requests.get())
            assertEquals(listOf(null, "bytes=$split-"), observedRanges)
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadAssetRestartsCleanlyOn416RangeNotSatisfiable() = runBlocking {
        val payload = ByteArray(64 * 1024) { (it xor 0x5A).toByte() }
        val requests = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/setup.exe") { ex ->
            val n = requests.incrementAndGet()
            if (n == 1 && ex.requestHeaders.getFirst("Range") != null) {
                ex.sendResponseHeaders(416, -1)
                ex.close()
            } else {
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        server.start()
        val dir = Files.createTempDirectory("cs-update-416").toFile()
        try {
            File(dir, "CloudStream-1.5.0-windows-x64-setup.exe.part").writeBytes(ByteArray(1024) { 1 })
            val url = "http://127.0.0.1:${server.address.port}/setup.exe"
            val asset = UpdateCheck.Asset("CloudStream-1.5.0-windows-x64-setup.exe", url, payload.size.toLong(), sha256Hex(payload))
            val out = UpdateCheck.downloadAsset(
                asset = asset,
                dir = dir,
                client = testClient(),
                requireChecksum = true,
                retryDelaysMs = listOf(10L),
            )
            assertContentEquals(payload, out.readBytes())
            assertEquals(2, requests.get())
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadAssetDeletesPartFileOnChecksumMismatch() = runBlocking {
        val payload = ByteArray(32 * 1024) { it.toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/setup.exe") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.start()
        val dir = Files.createTempDirectory("cs-update-badhash").toFile()
        try {
            val url = "http://127.0.0.1:${server.address.port}/setup.exe"
            val asset = UpdateCheck.Asset("CloudStream-1.5.0-windows-x64-setup.exe", url, payload.size.toLong(), "0".repeat(64))
            assertFailsWith<IllegalStateException> {
                UpdateCheck.downloadAsset(
                    asset = asset,
                    dir = dir,
                    client = testClient(),
                    requireChecksum = true,
                    retryDelaysMs = listOf(10L),
                )
            }
            assertFalse(File(dir, "CloudStream-1.5.0-windows-x64-setup.exe.part").exists())
            assertFalse(File(dir, "CloudStream-1.5.0-windows-x64-setup.exe").exists())
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun fetchReleasesJsonRetriesTransientServerError() = runBlocking {
        val attempts = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/releases") { ex ->
            if (attempts.incrementAndGet() == 1) {
                ex.sendResponseHeaders(502, -1)
                ex.close()
            } else {
                val body = "[]".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val (code, text) = UpdateCheck.fetchReleasesJson(
                url = "http://127.0.0.1:${server.address.port}/releases",
                client = testClient(),
                retryDelaysMs = listOf(10L),
            )
            assertEquals(200, code)
            assertEquals("[]", text)
            assertEquals(2, attempts.get())
        } finally {
            server.stop(0)
        }
    }

    private fun writeSyntheticInstall(root: File, appJarName: String, content: String) {
        File(root, "runtime/release").apply { parentFile.mkdirs(); writeText("MODULES=\"java.base\"") }
        File(root, "app/CloudStream.cfg").apply { parentFile.mkdirs(); writeText("app.classpath=\$APPDIR\\$appJarName\n") }
        val jar = File(root, "app/$appJarName")
        ZipOutputStream(jar.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("a.class"))
            zos.write(content.toByteArray())
            zos.closeEntry()
        }
    }

    @Test
    fun downloadWithPatchFallbackSwitchesToFullInstallerWhenPreflightFails() = runBlocking {
        val root = Files.createTempDirectory("cs-update-preflight-fallback").toFile()
        val baseDir = File(root, "base")
        val targetDir = File(root, "target")
        val mismatchedInstall = File(root, "installed")
        val patchZip = File(root, "CloudStream-1.5.1-from-1.5.0-patch.zip")
        writeSyntheticInstall(baseDir, "app-1.jar", "base-v1")
        writeSyntheticInstall(targetDir, "app-2.jar", "target-v2")
        writeSyntheticInstall(mismatchedInstall, "app-1.jar", "tampered-v1")
        PatchEngine.createDeltaPatch(baseDir, targetDir, patchZip, "1.5.0", "1.5.1")

        val patchBytes = patchZip.readBytes()
        val fullBytes = "full-installer-payload".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/patch.zip") { ex ->
            ex.sendResponseHeaders(200, patchBytes.size.toLong())
            ex.responseBody.use { it.write(patchBytes) }
        }
        server.createContext("/setup.exe") { ex ->
            ex.sendResponseHeaders(200, fullBytes.size.toLong())
            ex.responseBody.use { it.write(fullBytes) }
        }
        server.start()
        val dlDir = File(root, "dl")
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val patchAsset = UpdateCheck.Asset("CloudStream-1.5.1-from-1.5.0-patch.zip", "$baseUrl/patch.zip", patchBytes.size.toLong(), sha256Hex(patchBytes))
            val fullAsset = UpdateCheck.Asset("CloudStream-1.5.1-windows-x64-setup.exe", "$baseUrl/setup.exe", fullBytes.size.toLong(), sha256Hex(fullBytes))
            val rel = UpdateCheck.Release(
                tag = "v1.5.1",
                version = UpdateCheck.parseVersion("v1.5.1")!!,
                prerelease = false,
                notes = "",
                pageUrl = "https://example.org/r",
                assets = listOf(patchAsset, fullAsset),
            )
            val rejectedTags = mutableListOf<String>()
            val phases = mutableListOf<Boolean>()

            val prepared = UpdateCheck.downloadWithPatchFallback(
                release = rel,
                primaryAsset = patchAsset,
                primaryIsPatch = true,
                fallbackInstaller = fullAsset,
                installDir = mismatchedInstall,
                dir = dlDir,
                client = testClient(),
                requireChecksum = true,
                retryDelaysMs = listOf(10L),
                onPatchRejected = { tag, _ -> rejectedTags.add(tag) },
                onPhaseStart = { _, isPatch -> phases.add(isPatch) },
            )

            assertFalse(prepared.isPatch)
            assertContentEquals(fullBytes, prepared.file.readBytes())
            assertEquals(listOf("v1.5.1"), rejectedTags)
            assertEquals(listOf(true, false), phases)
            assertFalse(File(dlDir, patchAsset.name).exists(), "Incompatible patch zip should be deleted")
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun downloadWithPatchFallbackSwitchesToFullInstallerOn404OrChecksumMismatch() = runBlocking {
        val root = Files.createTempDirectory("cs-update-unusable-fallback").toFile()
        val fullBytes = "full-installer-ok".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/missing-patch.zip") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.createContext("/bad-patch.zip") { ex ->
            val bad = "corrupt-bytes".toByteArray()
            ex.sendResponseHeaders(200, bad.size.toLong())
            ex.responseBody.use { it.write(bad) }
        }
        server.createContext("/setup.exe") { ex ->
            ex.sendResponseHeaders(200, fullBytes.size.toLong())
            ex.responseBody.use { it.write(fullBytes) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val fullAsset = UpdateCheck.Asset("CloudStream-1.5.1-windows-x64-setup.exe", "$baseUrl/setup.exe", fullBytes.size.toLong(), sha256Hex(fullBytes))
            val rel = UpdateCheck.Release("v1.5.1", UpdateCheck.parseVersion("v1.5.1")!!, false, "", "https://example.org/r", listOf(fullAsset))

            // Case 1: 404 on patch asset
            val rejected1 = mutableListOf<String>()
            val res1 = UpdateCheck.downloadWithPatchFallback(
                release = rel,
                primaryAsset = UpdateCheck.Asset("CloudStream-1.5.1-from-1.5.0-patch.zip", "$baseUrl/missing-patch.zip", 100, "a".repeat(64)),
                primaryIsPatch = true,
                fallbackInstaller = fullAsset,
                installDir = root,
                dir = File(root, "dl1"),
                client = testClient(),
                requireChecksum = true,
                retryDelaysMs = listOf(10L),
                onPatchRejected = { tag, _ -> rejected1.add(tag) },
            )
            assertFalse(res1.isPatch)
            assertContentEquals(fullBytes, res1.file.readBytes())
            assertEquals(listOf("v1.5.1"), rejected1)

            // Case 2: checksum mismatch on patch asset
            val rejected2 = mutableListOf<String>()
            val res2 = UpdateCheck.downloadWithPatchFallback(
                release = rel,
                primaryAsset = UpdateCheck.Asset("CloudStream-1.5.1-from-1.5.0-patch.zip", "$baseUrl/bad-patch.zip", 13, "0".repeat(64)),
                primaryIsPatch = true,
                fallbackInstaller = fullAsset,
                installDir = root,
                dir = File(root, "dl2"),
                client = testClient(),
                requireChecksum = true,
                retryDelaysMs = listOf(10L),
                onPatchRejected = { tag, _ -> rejected2.add(tag) },
            )
            assertFalse(res2.isPatch)
            assertContentEquals(fullBytes, res2.file.readBytes())
            assertEquals(listOf("v1.5.1"), rejected2)
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun downloadWithPatchFallbackDoesNotFallBackOnTransient5xxNetworkError() = runBlocking {
        val root = Files.createTempDirectory("cs-update-transient-patch").toFile()
        val fullRequests = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/patch.zip") { ex ->
            ex.sendResponseHeaders(503, -1)
            ex.close()
        }
        server.createContext("/setup.exe") { ex ->
            fullRequests.incrementAndGet()
            ex.sendResponseHeaders(200, 2)
            ex.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val patchAsset = UpdateCheck.Asset("CloudStream-1.5.1-from-1.5.0-patch.zip", "$baseUrl/patch.zip", 100, "a".repeat(64))
            val fullAsset = UpdateCheck.Asset("CloudStream-1.5.1-windows-x64-setup.exe", "$baseUrl/setup.exe", 2, sha256Hex("ok".toByteArray()))
            val rel = UpdateCheck.Release("v1.5.1", UpdateCheck.parseVersion("v1.5.1")!!, false, "", "https://example.org/r", listOf(patchAsset, fullAsset))
            val rejected = mutableListOf<String>()

            assertFailsWith<IOException> {
                UpdateCheck.downloadWithPatchFallback(
                    release = rel,
                    primaryAsset = patchAsset,
                    primaryIsPatch = true,
                    fallbackInstaller = fullAsset,
                    installDir = root,
                    dir = File(root, "dl"),
                    client = testClient(),
                    requireChecksum = true,
                    retryDelaysMs = listOf(10L),
                    onPatchRejected = { tag, _ -> rejected.add(tag) },
                )
            }
            assertTrue(rejected.isEmpty(), "Transient 503 should not permanently reject patch")
            assertEquals(0, fullRequests.get(), "Transient 503 must not force full installer download")
        } finally {
            server.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun pendingPatchMarkerDetectsPostRestartFailureAndCleansCachedPatch() {
        val dir = Files.createTempDirectory("cs-update-pending-marker").toFile()
        try {
            val cachedPatch = File(dir, "CloudStream-1.5.1-from-1.5.0-patch.zip").apply { writeBytes("zip".toByteArray()) }
            val cachedPart = File(dir, "${cachedPatch.name}.part").apply { writeBytes("part".toByteArray()) }
            val marker = UpdateCheck.writePendingPatchMarker(dir, "v1.5.1", "1.5.0", cachedPatch.name)
            marker.appendText("exitCode=1\r\n")

            val failed = UpdateCheck.consumePendingPatchMarker(dir, runningVersion = "1.5.0")
            assertNotNull(failed)
            assertEquals("v1.5.1", failed.tag)
            assertFalse(failed.applied)
            assertEquals(1, failed.exitCode)
            assertFalse(marker.exists())
            assertFalse(cachedPatch.exists())
            assertFalse(cachedPart.exists())

            // When version advanced, marker reports applied = true
            val marker2 = UpdateCheck.writePendingPatchMarker(dir, "v1.5.1", "1.5.0", cachedPatch.name)
            val succeeded = UpdateCheck.consumePendingPatchMarker(dir, runningVersion = "1.5.1")
            assertNotNull(succeeded)
            assertTrue(succeeded.applied)
            assertFalse(marker2.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedPatchMarkerOnlyCleansPatchFilesInTheUpdateDirectory() {
        val root = Files.createTempDirectory("cs-update-cleanup").toFile()
        try {
            val dir = File(root, "updates").apply { mkdirs() }
            val outside = File(root, "other-patch.zip").apply { writeText("keep") }
            val log = File(dir, "update.log").apply { writeText("keep") }
            for (name in listOf("../other-patch.zip", "..\\other-patch.zip", "update.log")) {
                UpdateCheck.writePendingPatchMarker(dir, "v1.5.1", "1.5.0", name)
                UpdateCheck.consumePendingPatchMarker(dir, "1.5.0")
            }
            assertEquals("keep", outside.readText())
            assertEquals("keep", log.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun buildPatchCommandBlockEscapesPercentAndHandlesExitCodeCleanly() {
        val root = File("C:\\Users\\Test (100%)\\AppData\\Local\\Temp\\cs-update")
        val block = UpdateCheck.buildPatchCommandBlock(
            javaw = File(root, "runtime\\bin\\javaw.exe"),
            patcherDir = File(root, "patcher"),
            patchZip = File(root, "CloudStream-1.5.1-from-1.5.0-patch.zip"),
            targetDir = File(root, "install"),
            patchLog = File(root, "patch.log"),
            pendingMarker = File(root, "pending-patch.properties"),
        )
        assertTrue(block.contains("Test (100%%)"))
        assertTrue(block.contains("set \"CS_EXIT=%ERRORLEVEL%\""))
        assertTrue(block.contains("if \"%CS_EXIT%\"==\"0\" goto patch_ok"))
        assertTrue(block.contains("echo exitCode=%CS_EXIT%\r\n"))
        assertTrue(block.contains(":patch_ok"))
        assertFalse(block.contains(") else ("), "Avoid fragile cmd.exe parenthesized else blocks with user paths")
    }
}
