package com.lagradost.desktop.update

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Predicate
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

    @Test
    fun runtimeFingerprintAllowsJpackageXmlVersionLengthAndSplashVariantUpdates() {
        val root = Files.createTempDirectory("cs-patch-jpackage-xml").toFile()
        try {
            val baseDir = File(root, "base")
            val targetDir = File(root, "target")
            val installCopy = File(root, "installed")
            val patchZip = File(root, "patch.zip")

            createSyntheticInstall(baseDir, "app-1.jar", mapOf("a.class" to "v1".toByteArray()), "cfg-1")
            File(baseDir, "app/.jpackage.xml").writeText("<jpackage-state><app-version>1.5.9</app-version></jpackage-state>")
            File(baseDir, "app/splash@150pct.png").writeBytes("splash-150-v1".toByteArray())
            File(baseDir, "app/splash@200pct.png").writeBytes("splash-200-v1".toByteArray())
            // Stale write-test probe must not poison runtimeFingerprint
            File(baseDir, "app/.patch-write-test-stale").writeText("")

            createSyntheticInstall(targetDir, "app-2.jar", mapOf("a.class" to "v2".toByteArray()), "cfg-2")
            File(targetDir, "app/.jpackage.xml").writeText("<jpackage-state><app-version>1.5.10</app-version></jpackage-state>")
            File(targetDir, "app/splash@150pct.png").writeBytes("splash-150-v2-longer".toByteArray())
            File(targetDir, "app/splash@200pct.png").writeBytes("splash-200-v1".toByteArray())

            baseDir.copyRecursively(installCopy, overwrite = true)

            val summary = PatchEngine.createDeltaPatch(baseDir, targetDir, patchZip, "1.5.9", "1.5.10")
            assertEquals(3, summary.replacedFiles)
            assertNull(PatchApplier.preflight(patchZip, installCopy))

            PatchApplier.applyPatch(patchZip, installCopy, File(root, "patch.log"))
            assertEquals(
                "<jpackage-state><app-version>1.5.10</app-version></jpackage-state>",
                File(installCopy, "app/.jpackage.xml").readText(),
            )
            assertEquals("splash-150-v2-longer", File(installCopy, "app/splash@150pct.png").readText())
            assertEquals("splash-200-v1", File(installCopy, "app/splash@200pct.png").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rollbackRestoresAllOriginalsAndRemovesNewFilesWhenCommitFailsMidway() {
        val root = Files.createTempDirectory("cs-patch-rollback").toFile()
        val prevRetries = PatchApplier.moveRetryCount
        val prevDelay = PatchApplier.moveRetryBaseDelayMs
        try {
            val baseDir = File(root, "base")
            val targetDir = File(root, "target")
            val installCopy = File(root, "installed")
            val patchZip = File(root, "patch.zip")

            createSyntheticInstall(baseDir, "app-1111.jar", mapOf("a.class" to "v1".toByteArray()), "cfg-original")
            createSyntheticInstall(targetDir, "app-2222.jar", mapOf("a.class" to "v2".toByteArray()), "cfg-updated")
            baseDir.copyRecursively(installCopy, overwrite = true)
            val originalJarHash = PatchApplier.jarTreeSha256(File(installCopy, "app/app-1111.jar"))

            PatchEngine.createDeltaPatch(baseDir, targetDir, patchZip, "1.5.0", "1.5.1")

            // Fail once during Step 2 when moving staged CloudStream.cfg (after app-2222.jar is already in place),
            // then allow rollback restore to succeed.
            val failedOnce = AtomicBoolean(false)
            PatchApplier.moveRetryCount = 1
            PatchApplier.moveRetryBaseDelayMs = 1L
            PatchApplier.testFailMoveTarget = Predicate { dst ->
                dst.name == "CloudStream.cfg" && failedOnce.compareAndSet(false, true)
            }

            assertFailsWith<IOException> {
                PatchApplier.applyPatch(patchZip, installCopy, File(root, "patch.log"))
            }

            assertTrue(failedOnce.get(), "Expected simulated commit failure to trigger")
            assertFalse(File(installCopy, "app/app-2222.jar").exists(), "Newly placed jar must be removed on rollback")
            assertTrue(File(installCopy, "app/app-1111.jar").isFile, "Original jar must be restored")
            assertEquals(originalJarHash, PatchApplier.jarTreeSha256(File(installCopy, "app/app-1111.jar")))
            assertEquals("cfg-original", File(installCopy, "app/CloudStream.cfg").readText())
            assertFalse(File(installCopy, "app/.patch-stage").exists())
            assertFalse(File(installCopy, "app/.patch-backup").exists())
        } finally {
            PatchApplier.testFailMoveTarget = null
            PatchApplier.moveRetryCount = prevRetries
            PatchApplier.moveRetryBaseDelayMs = prevDelay
            root.deleteRecursively()
        }
    }

    @Test
    fun rollbackPreservesBackupDirectoryWhenOriginalCannotBeRestored() {
        val root = Files.createTempDirectory("cs-patch-rollback-preserve").toFile()
        val prevRetries = PatchApplier.moveRetryCount
        val prevDelay = PatchApplier.moveRetryBaseDelayMs
        try {
            val baseDir = File(root, "base")
            val targetDir = File(root, "target")
            val installCopy = File(root, "installed")
            val patchZip = File(root, "patch.zip")
            val logFile = File(root, "patch.log")

            createSyntheticInstall(baseDir, "app-1111.jar", mapOf("a.class" to "v1".toByteArray()), "cfg-original")
            createSyntheticInstall(targetDir, "app-2222.jar", mapOf("a.class" to "v2".toByteArray()), "cfg-updated")
            baseDir.copyRecursively(installCopy, overwrite = true)

            PatchEngine.createDeltaPatch(baseDir, targetDir, patchZip, "1.5.0", "1.5.1")

            // Fail both Step 2 move AND rollback restore of CloudStream.cfg
            PatchApplier.moveRetryCount = 1
            PatchApplier.moveRetryBaseDelayMs = 1L
            PatchApplier.testFailMoveTarget = Predicate { dst -> dst.name == "CloudStream.cfg" }

            assertFailsWith<IOException> {
                PatchApplier.applyPatch(patchZip, installCopy, logFile)
            }

            assertFalse(File(installCopy, "app/app-2222.jar").exists())
            assertTrue(File(installCopy, "app/app-1111.jar").isFile)
            assertFalse(File(installCopy, "app/.patch-stage").exists())
            val backupDir = File(installCopy, "app/.patch-backup")
            assertTrue(backupDir.isDirectory, "Backup dir must be preserved when rollback restore fails")
            val backupCfg = backupDir.listFiles()?.firstOrNull { it.name.endsWith("_CloudStream.cfg") }
            assertNotNull(backupCfg)
            assertEquals("cfg-original", backupCfg.readText())
            assertTrue(logFile.readText().contains("Preserving backup directory"))
            PatchApplier.testFailMoveTarget = null
            assertFailsWith<IOException> { PatchApplier.applyPatch(patchZip, installCopy, logFile) }
            assertEquals("cfg-original", backupCfg.readText(), "A retry must retain the only recoverable copy")
        } finally {
            PatchApplier.testFailMoveTarget = null
            PatchApplier.moveRetryCount = prevRetries
            PatchApplier.moveRetryBaseDelayMs = prevDelay
            root.deleteRecursively()
        }
    }

    @Test
    fun handlesDuplicateZipEntriesInBaseAndTargetJars() {
        val root = Files.createTempDirectory("cs-patch-dup-entries").toFile()
        try {
            val baseDir = File(root, "base")
            val targetDir = File(root, "target")
            val installCopy = File(root, "installed")
            val patchZip = File(root, "patch.zip")

            fun writeJarWithDuplicate(file: File, entries: List<Pair<String, ByteArray>>) {
                val baos = ByteArrayOutputStream()
                val placeholder = "META-INF/NOTIC2"
                val realName = "META-INF/NOTICE"
                var seen = 0
                ZipOutputStream(baos).use { zos ->
                    for ((name, bytes) in entries) {
                        val writeName = if (name == realName && seen++ == 1) placeholder else name
                        zos.putNextEntry(ZipEntry(writeName))
                        zos.write(bytes)
                        zos.closeEntry()
                    }
                }
                val raw = baos.toByteArray()
                val from = placeholder.toByteArray(StandardCharsets.UTF_8)
                val to = realName.toByteArray(StandardCharsets.UTF_8)
                var i = 0
                while (i <= raw.size - from.size) {
                    var match = true
                    for (j in from.indices) {
                        if (raw[i + j] != from[j]) { match = false; break }
                    }
                    if (match) {
                        System.arraycopy(to, 0, raw, i, to.size)
                        i += from.size
                    } else {
                        i++
                    }
                }
                file.parentFile?.mkdirs()
                file.writeBytes(raw)
            }

            createSyntheticInstall(baseDir, "app-1.jar", mapOf("x.class" to "x".toByteArray()), "cfg1")
            writeJarWithDuplicate(
                File(baseDir, "app/app-1.jar"),
                listOf(
                    "META-INF/NOTICE" to "notice-old-first".toByteArray(),
                    "META-INF/NOTICE" to "notice-old-second".toByteArray(),
                    "com/lagradost/Main.class" to "v1".toByteArray(),
                ),
            )
            createSyntheticInstall(targetDir, "app-2.jar", mapOf("x.class" to "x".toByteArray()), "cfg2")
            writeJarWithDuplicate(
                File(targetDir, "app/app-2.jar"),
                listOf(
                    "META-INF/NOTICE" to "notice-new-first".toByteArray(),
                    "META-INF/NOTICE" to "notice-new-second".toByteArray(),
                    "com/lagradost/Main.class" to "v2".toByteArray(),
                ),
            )
            baseDir.copyRecursively(installCopy, overwrite = true)

            PatchEngine.createDeltaPatch(baseDir, targetDir, patchZip, "1.5.0", "1.5.1")
            PatchApplier.applyPatch(patchZip, installCopy, File(root, "patch.log"))

            val patched = File(installCopy, "app/app-2.jar")
            assertTrue(patched.isFile)
            assertEquals(
                PatchApplier.jarTreeSha256(File(targetDir, "app/app-2.jar")),
                PatchApplier.jarTreeSha256(patched),
            )
            ZipFile(patched).use { z ->
                assertEquals("notice-new-second", z.getInputStream(z.getEntry("META-INF/NOTICE")).readBytes().decodeToString())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun preflightRejectsUnsafePathsAndDuplicateTargets() {
        val root = Files.createTempDirectory("cs-patch-preflight-hardening").toFile()
        try {
            val installDir = File(root, "installed")
            createSyntheticInstall(installDir, "app-1.jar", mapOf("a.class" to "v1".toByteArray()), "cfg1")
            val fp = PatchApplier.runtimeFingerprint(installDir)

            fun buildMalformedPatch(name: String, propsMutator: (Properties) -> Unit, extraEntries: Map<String, ByteArray> = emptyMap()): File {
                val f = File(root, name)
                val p = Properties().apply {
                    setProperty("formatVersion", PatchApplier.FORMAT_VERSION.toString())
                    setProperty("runtimeFingerprint", fp)
                    setProperty("jar.count", "0")
                    propsMutator(this)
                }
                ZipOutputStream(FileOutputStream(f)).use { zos ->
                    for ((k, v) in extraEntries) {
                        zos.putNextEntry(ZipEntry(k))
                        zos.write(v)
                        zos.closeEntry()
                    }
                    zos.putNextEntry(ZipEntry(PatchApplier.MANIFEST_ENTRY))
                    p.store(zos, "test")
                    zos.closeEntry()
                }
                return f
            }

            // 1. Trailing slash in file.replace
            val trailingSlash = buildMalformedPatch(
                "trailing.zip",
                { it.setProperty("file.replace", "sub/") },
                mapOf("files/sub/" to ByteArray(0)),
            )
            assertNotNull(PatchApplier.preflight(trailingSlash, installDir))

            // 2. Path traversal in file.remove
            val traversal = buildMalformedPatch("traversal.zip", { it.setProperty("file.remove", "../evil.txt") })
            assertNotNull(PatchApplier.preflight(traversal, installDir))

            // 3. Non-.jar targetFile (could collide with stageDir/files)
            val badJarTarget = buildMalformedPatch(
                "nonjar.zip",
                {
                    it.setProperty("jar.count", "1")
                    it.setProperty("jar.0.prefix", "app")
                    it.setProperty("jar.0.mode", "replace")
                    it.setProperty("jar.0.targetFile", "files")
                    it.setProperty("jar.0.targetTreeSha256", "a".repeat(64))
                },
                mapOf("jars/files" to "x".toByteArray()),
            )
            assertNotNull(PatchApplier.preflight(badJarTarget, installDir))

            // 4. Duplicate jar prefix
            val dupPrefix = buildMalformedPatch(
                "dupprefix.zip",
                {
                    it.setProperty("jar.count", "2")
                    it.setProperty("jar.0.prefix", "app")
                    it.setProperty("jar.0.mode", "replace")
                    it.setProperty("jar.0.targetFile", "app-2.jar")
                    it.setProperty("jar.0.targetTreeSha256", "a".repeat(64))
                    it.setProperty("jar.1.prefix", "app")
                    it.setProperty("jar.1.mode", "replace")
                    it.setProperty("jar.1.targetFile", "app-3.jar")
                    it.setProperty("jar.1.targetTreeSha256", "b".repeat(64))
                },
                mapOf("jars/app-2.jar" to "x".toByteArray(), "jars/app-3.jar" to "y".toByteArray()),
            )
            assertTrue(PatchApplier.preflight(dupPrefix, installDir)?.contains("duplicate", ignoreCase = true) == true)

            // 5. Reserved .patch-backup path in file.remove
            val reserved = buildMalformedPatch("reserved.zip", { it.setProperty("file.remove", ".patch-backup/foo") })
            assertNotNull(PatchApplier.preflight(reserved, installDir))

            // 6. Target path is an existing directory
            File(installDir, "app/dir-blocker").mkdirs()
            val dirTarget = buildMalformedPatch(
                "dirtarget.zip",
                { it.setProperty("file.replace", "dir-blocker") },
                mapOf("files/dir-blocker" to "x".toByteArray()),
            )
            assertTrue(PatchApplier.preflight(dirTarget, installDir)?.contains("directory", ignoreCase = true) == true)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun extractStandaloneApplierWritesSingleSelfContainedClassFile() {
        val root = Files.createTempDirectory("cs-patch-standalone").toFile()
        try {
            PatchEngine.extractStandaloneApplier(root)
            val classFile = File(root, "com/lagradost/desktop/update/PatchApplier.class")
            assertTrue(classFile.isFile && classFile.length() > 1000)
        } finally {
            root.deleteRecursively()
        }
    }
}
