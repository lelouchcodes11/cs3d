package com.lagradost.desktop.update

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
}
