package com.lagradost.desktop.update

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PatchEngineTest {
    private fun writeJar(file: File, entries: Map<String, ByteArray>) {
        file.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun createSyntheticInstall(
        root: File,
        appJarName: String,
        appEntries: Map<String, ByteArray>,
        cfgText: String,
        mpvBytes: ByteArray = "mpv-v1".toByteArray(),
    ) {
        File(root, "runtime/release").apply { parentFile.mkdirs(); writeText("MODULES=\"java.base\"") }
        File(root, "app/resources/mpv-2.dll").apply { parentFile.mkdirs(); writeBytes(mpvBytes) }
        File(root, "app/thirdparty-1.0.jar").writeBytes("thirdparty".toByteArray())
        File(root, "app/CloudStream.cfg").writeText(cfgText)
        File(root, "app/cloudstream.jsa").writeBytes("stale-cds".toByteArray())
        writeJar(File(root, "app/$appJarName"), appEntries)
    }

    @Test
    fun buildsTinyDeltaPatchAndAppliesAtomicallyWithVerification() {
        val root = Files.createTempDirectory("cs-patch-e2e").toFile()
        try {
            val baseDir = File(root, "base")
            val targetDir = File(root, "target")
            val installCopy = File(root, "installed")
            val patchZip = File(root, "CloudStream-1.5.1-from-1.5.0-patch.zip")

            // Large unchanged payload (~512 KB) + small changed/added/removed classes
            val unchangedPayload = ByteArray(512 * 1024) { ((it * 17 + 13) and 0xFF).toByte() }
            val baseEntries = linkedMapOf(
                "com/lagradost/desktop/BigUnchanged.bin" to unchangedPayload,
                "com/lagradost/desktop/Main.class" to "main-v1.5.0".toByteArray(),
                "com/lagradost/desktop/Obsolete.class" to "remove-me".toByteArray(),
            )
            val targetEntries = linkedMapOf(
                "com/lagradost/desktop/BigUnchanged.bin" to unchangedPayload,
                "com/lagradost/desktop/Main.class" to "main-v1.5.1-fixed".toByteArray(),
                "com/lagradost/desktop/NewFeature.class" to "brand-new".toByteArray(),
            )

            createSyntheticInstall(baseDir, "app-1111.jar", baseEntries, "app.classpath=\$APPDIR\\app-1111.jar\n")
            createSyntheticInstall(targetDir, "app-2222.jar", targetEntries, "app.classpath=\$APPDIR\\app-2222.jar\n")
            baseDir.copyRecursively(installCopy, overwrite = true)

            val summary = PatchEngine.createDeltaPatch(baseDir, targetDir, patchZip, "1.5.0", "1.5.1")
            assertEquals(2, summary.updatedEntries)
            assertEquals(1, summary.removedEntries)
            assertEquals(1, summary.replacedFiles)

            // Delta patch must be tiny compared to the 512 KB unchanged jar
            assertTrue(patchZip.length() < 16 * 1024, "Expected tiny delta patch, got ${patchZip.length()} bytes")
            assertNull(PatchApplier.preflight(patchZip, installCopy))

            // Apply patch end-to-end
            val logFile = File(root, "patch.log")
            PatchApplier.applyPatch(patchZip, installCopy, logFile)

            // Old jar removed, new jar placed with exact expected tree digest, config updated, stale CDS deleted
            assertFalse(File(installCopy, "app/app-1111.jar").exists())
            val patchedJar = File(installCopy, "app/app-2222.jar")
            assertTrue(patchedJar.isFile)
            assertEquals(
                PatchApplier.jarTreeSha256(File(targetDir, "app/app-2222.jar")),
                PatchApplier.jarTreeSha256(patchedJar),
            )
            assertEquals("app.classpath=\$APPDIR\\app-2222.jar\n", File(installCopy, "app/CloudStream.cfg").readText())
            assertFalse(File(installCopy, "app/cloudstream.jsa").exists())
            assertFalse(File(installCopy, "app/.patch-stage").exists())
            assertFalse(File(installCopy, "app/.patch-backup").exists())

            // Verify patched jar contents
            ZipFile(patchedJar).use { z ->
                assertNull(z.getEntry("com/lagradost/desktop/Obsolete.class"))
                assertEquals("main-v1.5.1-fixed", z.getInputStream(z.getEntry("com/lagradost/desktop/Main.class")).readBytes().decodeToString())
                assertEquals("brand-new", z.getInputStream(z.getEntry("com/lagradost/desktop/NewFeature.class")).readBytes().decodeToString())
                assertEquals(unchangedPayload.size, z.getInputStream(z.getEntry("com/lagradost/desktop/BigUnchanged.bin")).readBytes().size)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsDeltaPatchWhenNativeLibrariesChanged() {
        val root = Files.createTempDirectory("cs-patch-native-diff").toFile()
        try {
            val baseDir = File(root, "base")
            val targetDir = File(root, "target")
            val entries = mapOf("a.class" to "v1".toByteArray())
            createSyntheticInstall(baseDir, "app-1.jar", entries, "cfg", mpvBytes = "mpv-old".toByteArray())
            createSyntheticInstall(targetDir, "app-2.jar", entries, "cfg", mpvBytes = "mpv-new".toByteArray())

            assertFailsWith<IllegalStateException> {
                PatchEngine.createDeltaPatch(baseDir, targetDir, File(root, "out.zip"), "1.5.0", "1.6.0")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun preflightRejectsTamperedOrMismatchedBaseInstall() {
        val root = Files.createTempDirectory("cs-patch-mismatch").toFile()
        try {
            val baseDir = File(root, "base")
            val targetDir = File(root, "target")
            val tamperedDir = File(root, "tampered")
            val patchZip = File(root, "patch.zip")

            createSyntheticInstall(baseDir, "app-1.jar", mapOf("a.class" to "v1".toByteArray()), "cfg1")
            createSyntheticInstall(targetDir, "app-2.jar", mapOf("a.class" to "v2".toByteArray()), "cfg2")
            PatchEngine.createDeltaPatch(baseDir, targetDir, patchZip, "1.5.0", "1.5.1")

            createSyntheticInstall(tamperedDir, "app-1.jar", mapOf("a.class" to "tampered".toByteArray()), "cfg1")
            val err = PatchApplier.preflight(patchZip, tamperedDir)
            assertNotNull(err)
            assertTrue(err.contains("does not match", ignoreCase = true))
        } finally {
            root.deleteRecursively()
        }
    }
}
