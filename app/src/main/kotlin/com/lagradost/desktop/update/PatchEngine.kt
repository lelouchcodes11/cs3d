package com.lagradost.desktop.update

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Builds and validates lightweight incremental code patches between two CloudStream desktop
 * app images. For minor releases (e.g. 1.5.0 -> 1.5.1) where native libraries and the bundled
 * JRE have not changed, only modified/added entries inside first-party jars (`app`, `android`,
 * `library-jvm`, `shared-jvm`) and `CloudStream.cfg` are packaged — typically 1–3 MB instead
 * of a full ~200 MB installer.
 */
object PatchEngine {
    data class BuildSummary(
        val patchFile: File,
        val fromVersion: String?,
        val toVersion: String,
        val updatedEntries: Int,
        val removedEntries: Int,
        val replacedFiles: Int,
    )

    fun preflight(patchZip: File, installDir: File): String? =
        PatchApplier.preflight(patchZip, installDir)

    fun isInstallDirPatchable(installDir: File?): Boolean {
        if (installDir == null || !installDir.isDirectory) return false
        val appDir = File(installDir, "app")
        val javaw = File(installDir, "runtime/bin/javaw.exe")
        if (!appDir.isDirectory || !javaw.isFile) return false
        return runCatching {
            val probe = File(appDir, ".patch-write-test-${System.nanoTime()}")
            if (probe.createNewFile()) {
                probe.delete()
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    /** Extracts PatchApplier.class into [dir] so the restart script runs without locking app.jar. */
    fun extractStandaloneApplier(dir: File): File {
        val pkgDir = File(dir, "com/lagradost/desktop/update").apply { mkdirs() }
        val classFile = File(pkgDir, "PatchApplier.class")
        classFile.writeBytes(PatchApplier.readOwnClassBytes())
        return dir
    }

    private val REPLACEABLE_APP_FILES = listOf(
        "CloudStream.cfg",
        ".jpackage.xml",
        "splash.png",
        "splash@150pct.png",
        "splash@200pct.png",
    )

    /**
     * Creates a delta patch from [baseInstallDir] to [targetInstallDir] written to [outPatchZip].
     * Throws [IllegalStateException] if runtime/native libraries or third-party dependencies differ
     * (meaning a full installer release is required instead of an incremental patch).
     */
    fun createDeltaPatch(
        baseInstallDir: File,
        targetInstallDir: File,
        outPatchZip: File,
        fromVersion: String,
        toVersion: String,
    ): BuildSummary {
        val baseAppDir = File(baseInstallDir, "app")
        val targetAppDir = File(targetInstallDir, "app")
        require(baseAppDir.isDirectory) { "Base app directory is missing: ${baseAppDir.absolutePath}" }
        require(targetAppDir.isDirectory) { "Target app directory is missing: ${targetAppDir.absolutePath}" }

        val baseFp = PatchApplier.runtimeFingerprint(baseInstallDir)
        val targetFp = PatchApplier.runtimeFingerprint(targetInstallDir)
        if (baseFp != targetFp) {
            error(
                "Runtime, native libraries, or third-party dependencies changed between $fromVersion and $toVersion " +
                    "(base=$baseFp, target=$targetFp). Publish a full release instead of an incremental patch.",
            )
        }

        val baseJars = indexFirstPartyJars(baseAppDir)
        val targetJars = indexFirstPartyJars(targetAppDir)

        val props = Properties()
        props.setProperty("formatVersion", PatchApplier.FORMAT_VERSION.toString())
        props.setProperty("fromVersion", fromVersion)
        props.setProperty("toVersion", toVersion)
        props.setProperty("runtimeFingerprint", targetFp)

        var totalUpdatedEntries = 0
        var totalRemovedEntries = 0
        val replacedFiles = mutableListOf<String>()
        val removedFiles = mutableListOf<String>()

        outPatchZip.parentFile?.mkdirs()
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outPatchZip), 64 * 1024)).use { zos ->
                zos.setLevel(Deflater.BEST_COMPRESSION)
                var jarIdx = 0

                for (prefix in PatchApplier.FIRST_PARTY_PREFIXES) {
                    val baseJar = baseJars[prefix]
                    val targetJar = targetJars[prefix]
                    if (targetJar == null) {
                        if (baseJar != null) removedFiles.add(baseJar.name)
                        continue
                    }
                    // Single-pass entry hashing for target (and base): yields both entry map and tree SHA-256
                    val targetHashes = PatchApplier.hashJarEntries(targetJar)
                    val targetTreeHash = PatchApplier.treeSha256Of(targetHashes)

                    if (baseJar != null) {
                        val baseHashes = PatchApplier.hashJarEntries(baseJar)
                        val baseTreeHash = PatchApplier.treeSha256Of(baseHashes)
                        if (baseTreeHash == targetTreeHash && baseJar.name == targetJar.name) {
                            continue // jar completely unchanged
                        }
                        val updated = targetHashes.entries
                            .filter { (name, hash) -> baseHashes[name] != hash }
                            .map { it.key }
                        val removed = baseHashes.keys.filter { it !in targetHashes }
                        props.setProperty("jar.$jarIdx.prefix", prefix)
                        props.setProperty("jar.$jarIdx.mode", "delta")
                        props.setProperty("jar.$jarIdx.baseFile", baseJar.name)
                        props.setProperty("jar.$jarIdx.targetFile", targetJar.name)
                        props.setProperty("jar.$jarIdx.baseTreeSha256", baseTreeHash)
                        props.setProperty("jar.$jarIdx.targetTreeSha256", targetTreeHash)
                        jarIdx++

                        if (removed.isNotEmpty()) {
                            totalRemovedEntries += removed.size
                            zos.putNextEntry(ZipEntry("delta/$prefix.removed.txt"))
                            zos.write(removed.joinToString("\n").toByteArray(StandardCharsets.UTF_8))
                            zos.closeEntry()
                        }
                        if (updated.isNotEmpty()) {
                            totalUpdatedEntries += updated.size
                            ZipFile(targetJar).use { tz ->
                                // Last-entry-wins index matching PatchApplier.hashJarEntries
                                val targetEntries = LinkedHashMap<String, ZipEntry>()
                                val en = tz.entries()
                                while (en.hasMoreElements()) {
                                    val e = en.nextElement()
                                    if (!e.isDirectory) {
                                        targetEntries[e.name.replace('\\', '/')] = e
                                    }
                                }
                                val buf = ByteArray(64 * 1024)
                                for (entryName in updated) {
                                    val srcEntry = targetEntries[entryName]
                                        ?: throw IOException("Missing expected entry '$entryName' in ${targetJar.name}")
                                    zos.putNextEntry(ZipEntry("delta/$prefix/$entryName"))
                                    tz.getInputStream(srcEntry).use { input ->
                                        while (true) {
                                            val n = input.read(buf)
                                            if (n < 0) break
                                            zos.write(buf, 0, n)
                                        }
                                    }
                                    zos.closeEntry()
                                }
                            }
                        }
                    } else {
                        props.setProperty("jar.$jarIdx.prefix", prefix)
                        props.setProperty("jar.$jarIdx.mode", "replace")
                        props.setProperty("jar.$jarIdx.targetFile", targetJar.name)
                        props.setProperty("jar.$jarIdx.targetTreeSha256", targetTreeHash)
                        jarIdx++
                        zos.putNextEntry(ZipEntry("jars/${targetJar.name}"))
                        targetJar.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
                props.setProperty("jar.count", jarIdx.toString())

                for (fileName in REPLACEABLE_APP_FILES) {
                    val baseFile = File(baseAppDir, fileName)
                    val targetFile = File(targetAppDir, fileName)
                    if (targetFile.isFile) {
                        if (!baseFile.isFile || sha256(baseFile) != sha256(targetFile)) {
                            replacedFiles.add(fileName)
                            zos.putNextEntry(ZipEntry("files/$fileName"))
                            targetFile.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                    } else if (baseFile.isFile) {
                        removedFiles.add(fileName)
                    }
                }
                if (replacedFiles.isNotEmpty()) {
                    props.setProperty("file.replace", replacedFiles.joinToString(","))
                }
                if (removedFiles.isNotEmpty()) {
                    props.setProperty("file.remove", removedFiles.joinToString(","))
                }

                val sw = StringWriter()
                props.store(sw, "CloudStream Desktop Incremental Patch")
                zos.putNextEntry(ZipEntry(PatchApplier.MANIFEST_ENTRY))
                zos.write(sw.toString().toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        } catch (t: Throwable) {
            outPatchZip.delete()
            throw t
        }

        // Self-verify the freshly generated patch against the base image
        val check = PatchApplier.preflight(outPatchZip, baseInstallDir)
        if (check != null) {
            outPatchZip.delete()
            throw IOException("Generated patch failed self-preflight: $check")
        }

        return BuildSummary(
            patchFile = outPatchZip,
            fromVersion = fromVersion,
            toVersion = toVersion,
            updatedEntries = totalUpdatedEntries,
            removedEntries = totalRemovedEntries,
            replacedFiles = replacedFiles.size,
        )
    }

    /**
     * CLI entry point invoked by `./gradlew :app:buildPatch`.
     * Args: `<baseDirOrPortableZip> <targetInstallDir> <outPatchZip> <fromVersion> <toVersion>`
     */
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 5) {
            System.err.println("Usage: PatchEngine <baseDirOrZip> <targetDir> <outPatchZip> <fromVersion> <toVersion>")
            kotlin.system.exitProcess(2)
        }
        val baseInput = File(args[0])
        val targetDir = File(args[1])
        val outPatch = File(args[2])
        val fromVersion = args[3].trimStart('v', 'V')
        val toVersion = args[4].trimStart('v', 'V')

        var tempExtract: File? = null
        val baseDir = if (baseInput.isFile && baseInput.name.endsWith(".zip", ignoreCase = true)) {
            val dir = File(System.getProperty("java.io.tmpdir"), "cs-patch-base-${System.nanoTime()}").apply { mkdirs() }
            tempExtract = dir
            unzipTo(baseInput, dir)
            findAppImageRoot(dir) ?: error("Could not find app/ folder inside ${baseInput.name}")
        } else {
            findAppImageRoot(baseInput) ?: error("Could not find app/ folder inside ${baseInput.absolutePath}")
        }

        try {
            val summary = createDeltaPatch(baseDir, targetDir, outPatch, fromVersion, toVersion)
            val kb = summary.patchFile.length() / 1024.0
            val sizeText = if (kb >= 1024.0) "%.2f MB".format(kb / 1024.0) else "%.0f KB".format(kb)
            println(
                "buildPatch: ${summary.patchFile.absolutePath} ($sizeText) — " +
                    "${summary.updatedEntries} updated entries, ${summary.removedEntries} removed, ${summary.replacedFiles} files replaced",
            )
        } finally {
            tempExtract?.deleteRecursively()
        }
    }

    private fun indexFirstPartyJars(appDir: File): Map<String, File> {
        val out = LinkedHashMap<String, File>()
        appDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.forEach { file ->
            val prefix = PatchApplier.firstPartyPrefixOf(file.name)
            if (prefix != null) {
                val prev = out.put(prefix, file)
                if (prev != null) {
                    error("Multiple first-party jars for prefix '$prefix' in ${appDir.absolutePath}: ${prev.name}, ${file.name}")
                }
            }
        }
        return out
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun unzipTo(zipFile: File, destDir: File) {
        val destCanonical = destDir.canonicalPath + File.separator
        ZipFile(zipFile).use { zip ->
            val en = zip.entries()
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                val out = File(destDir, e.name)
                if (!out.canonicalPath.startsWith(destCanonical)) continue
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    zip.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
                }
            }
        }
    }

    private fun findAppImageRoot(dir: File): File? {
        if (File(dir, "app").isDirectory) return dir
        return dir.listFiles()?.firstOrNull { it.isDirectory && File(it, "app").isDirectory }
    }
}
