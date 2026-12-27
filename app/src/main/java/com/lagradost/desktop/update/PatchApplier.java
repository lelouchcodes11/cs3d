package com.lagradost.desktop.update;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Self-contained incremental patch verifier and applier using only java.base.
 *
 * Extracted into %TEMP%/cloudstream-update/patcher/ before restart so it runs under the
 * bundled runtime/bin/javaw.exe without locking any jar in installDir/app/.
 */
public final class PatchApplier {
    public static final int FORMAT_VERSION = 1;
    public static final String MANIFEST_ENTRY = "patch-manifest.properties";
    public static final List<String> FIRST_PARTY_PREFIXES = Collections.unmodifiableList(
        Arrays.asList("app", "android", "library-jvm", "shared-jvm")
    );

    private PatchApplier() {}

    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("Usage: PatchApplier <patchZip> <installDir> [logFile]");
            System.exit(2);
        }
        File patchZip = new File(args[0]);
        File installDir = new File(args[1]);
        File logFile = args.length >= 3 ? new File(args[2]) : null;
        try {
            applyPatch(patchZip, installDir, logFile);
            System.exit(0);
        } catch (Throwable t) {
            log(logFile, "PATCH FAILED: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            if (logFile != null) {
                try (PrintWriter pw = new PrintWriter(new FileWriter(logFile, true))) {
                    t.printStackTrace(pw);
                } catch (IOException ignored) {}
            }
            System.exit(1);
        }
    }

    public static boolean isFirstPartyJarName(String fileName) {
        if (fileName == null || !fileName.endsWith(".jar")) return false;
        for (String prefix : FIRST_PARTY_PREFIXES) {
            if (fileName.startsWith(prefix + "-")) return true;
        }
        return false;
    }

    public static String firstPartyPrefixOf(String fileName) {
        if (fileName == null || !fileName.endsWith(".jar")) return null;
        for (String prefix : FIRST_PARTY_PREFIXES) {
            if (fileName.startsWith(prefix + "-")) return prefix;
        }
        return null;
    }

    /**
     * Single-pass per-entry SHA-256 index for a jar, reusing one MessageDigest across all entries.
     */
    public static TreeMap<String, String> hashJarEntries(File jarFile) throws IOException {
        TreeMap<String, String> entries = new TreeMap<>();
        byte[] buf = new byte[64 * 1024];
        MessageDigest md = sha256();
        try (ZipFile zip = new ZipFile(jarFile)) {
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = normalizeZipPath(e.getName());
                md.reset();
                long len = 0;
                try (InputStream is = zip.getInputStream(e)) {
                    int n;
                    while ((n = is.read(buf)) >= 0) {
                        md.update(buf, 0, n);
                        len += n;
                    }
                }
                entries.put(name, len + ":" + toHex(md.digest()));
            }
        }
        return entries;
    }

    public static String treeSha256Of(TreeMap<String, String> entries) {
        MessageDigest tree = sha256();
        for (Map.Entry<String, String> kv : entries.entrySet()) {
            tree.update(kv.getKey().getBytes(StandardCharsets.UTF_8));
            tree.update((byte) 0);
            tree.update(kv.getValue().getBytes(StandardCharsets.UTF_8));
            tree.update((byte) '\n');
        }
        return toHex(tree.digest());
    }

    /**
     * Deterministic SHA-256 of a jar's logical contents (sorted entry names, lengths, and
     * uncompressed SHA-256 hashes), independent of ZIP timestamps or deflate compression level.
     */
    public static String jarTreeSha256(File jarFile) throws IOException {
        return treeSha256Of(hashJarEntries(jarFile));
    }

    /**
     * Fingerprint of runtime/release, native DLLs under app/resources/, and non-first-party files
     * directly inside app/ (excluding dynamically generated cloudstream.jsa, CloudStream.cfg, splash.png).
     */
    public static String runtimeFingerprint(File installDir) throws IOException {
        MessageDigest md = sha256();
        File runtimeRelease = new File(installDir, "runtime/release");
        if (runtimeRelease.isFile()) {
            md.update("runtime/release\0".getBytes(StandardCharsets.UTF_8));
            hashFileInto(runtimeRelease, md);
            md.update((byte) '\n');
        }

        File appDir = new File(installDir, "app");
        File resourcesDir = new File(appDir, "resources");
        if (resourcesDir.isDirectory()) {
            List<File> resFiles = new ArrayList<>();
            collectFiles(resourcesDir, resFiles);
            resFiles.sort((a, b) -> relativePath(resourcesDir, a).compareTo(relativePath(resourcesDir, b)));
            for (File f : resFiles) {
                String rel = relativePath(resourcesDir, f);
                md.update(("res:" + rel + "\0" + f.length() + "\0").getBytes(StandardCharsets.UTF_8));
                hashFileInto(f, md);
                md.update((byte) '\n');
            }
        }

        File[] top = appDir.listFiles();
        if (top != null) {
            Arrays.sort(top, (a, b) -> a.getName().compareTo(b.getName()));
            for (File f : top) {
                if (!f.isFile()) continue;
                String name = f.getName();
                if (name.equalsIgnoreCase("cloudstream.jsa")
                    || name.equalsIgnoreCase("CloudStream.cfg")
                    || name.equalsIgnoreCase("splash.png")
                    || isFirstPartyJarName(name)) {
                    continue;
                }
                md.update(("lib:" + name + "\0" + f.length() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        return toHex(md.digest());
    }

    /**
     * Validates that [patchZip] is well-formed and cleanly applicable to [installDir] without
     * modifying any files on disk. Returns null when valid, or an error description when invalid.
     */
    public static String preflight(File patchZip, File installDir) {
        if (patchZip == null || !patchZip.isFile()) return "patch file is missing";
        if (installDir == null || !installDir.isDirectory()) return "install directory is missing";
        File appDir = new File(installDir, "app");
        if (!appDir.isDirectory()) return "app directory is missing";

        try (ZipFile zip = new ZipFile(patchZip)) {
            Properties props = readManifest(zip);
            int fmt = Integer.parseInt(props.getProperty("formatVersion", "0").trim());
            if (fmt != FORMAT_VERSION) return "unsupported patch format version " + fmt;

            String expectedFp = props.getProperty("runtimeFingerprint", "").trim().toLowerCase(Locale.ROOT);
            if (expectedFp.isEmpty()) return "patch manifest missing runtimeFingerprint";
            String actualFp = runtimeFingerprint(installDir);
            if (!expectedFp.equals(actualFp)) {
                return "runtime or native libraries changed (full update required)";
            }

            int jarCount = Integer.parseInt(props.getProperty("jar.count", "0").trim());
            if (jarCount < 0 || jarCount > 64) return "invalid jar count " + jarCount;

            for (int i = 0; i < jarCount; i++) {
                String prefix = props.getProperty("jar." + i + ".prefix", "").trim();
                String mode = props.getProperty("jar." + i + ".mode", "").trim();
                String baseFile = props.getProperty("jar." + i + ".baseFile", "").trim();
                String targetFile = props.getProperty("jar." + i + ".targetFile", "").trim();
                String baseHash = props.getProperty("jar." + i + ".baseTreeSha256", "").trim().toLowerCase(Locale.ROOT);
                String targetHash = props.getProperty("jar." + i + ".targetTreeSha256", "").trim().toLowerCase(Locale.ROOT);

                if (prefix.isEmpty() || !isSafeFileName(targetFile) || targetHash.isEmpty()) {
                    return "invalid jar spec #" + i;
                }
                if ("delta".equals(mode)) {
                    if (baseHash.isEmpty()) return "delta jar #" + i + " missing baseTreeSha256";
                    File base = resolveBaseJar(appDir, prefix, baseFile);
                    if (base == null || !base.isFile()) {
                        return "base jar not found for " + prefix;
                    }
                    String actualTree = jarTreeSha256(base);
                    if (!baseHash.equals(actualTree)) {
                        return "installed " + prefix + " jar does not match patch base";
                    }
                } else if ("replace".equals(mode)) {
                    if (zip.getEntry("jars/" + targetFile) == null) {
                        return "missing replacement jar " + targetFile + " in patch";
                    }
                } else {
                    return "unsupported jar mode: " + mode;
                }
            }

            for (String rel : splitCsv(props.getProperty("file.replace", ""))) {
                if (!isSafeRelPath(rel)) return "unsafe replace path: " + rel;
                if (zip.getEntry("files/" + rel) == null) return "missing file entry: " + rel;
            }
            for (String rel : splitCsv(props.getProperty("file.remove", ""))) {
                if (!isSafeRelPath(rel)) return "unsafe remove path: " + rel;
            }
            return null;
        } catch (Throwable t) {
            return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
        }
    }

    /**
     * Applies [patchZip] to [installDir] with staging, full SHA-256 verification before commit,
     * and automatic rollback if any file move fails.
     */
    public static void applyPatch(File patchZip, File installDir, File logFile) throws IOException {
        log(logFile, "Preflight checking " + patchZip.getName() + " against " + installDir.getAbsolutePath());
        String err = preflight(patchZip, installDir);
        if (err != null) {
            throw new IOException("Preflight failed: " + err);
        }

        File appDir = new File(installDir, "app");
        File stageDir = new File(appDir, ".patch-stage");
        File backupDir = new File(appDir, ".patch-backup");
        deleteRecursive(stageDir);
        deleteRecursive(backupDir);
        if (!stageDir.mkdirs()) throw new IOException("Could not create staging dir " + stageDir);

        Map<File, File> stagedToTarget = new LinkedHashMap<>();
        List<File> oldFilesToRemove = new ArrayList<>();

        try (ZipFile zip = new ZipFile(patchZip)) {
            Properties props = readManifest(zip);
            int jarCount = Integer.parseInt(props.getProperty("jar.count", "0").trim());

            // Pre-index delta entries per jar prefix
            Map<String, List<ZipEntry>> deltaEntriesByPrefix = new HashMap<>();
            Enumeration<? extends ZipEntry> allEntries = zip.entries();
            while (allEntries.hasMoreElements()) {
                ZipEntry e = allEntries.nextElement();
                if (e.isDirectory()) continue;
                String name = normalizeZipPath(e.getName());
                if (name.startsWith("delta/")) {
                    String rest = name.substring("delta/".length());
                    int slash = rest.indexOf('/');
                    if (slash > 0) {
                        String prefix = rest.substring(0, slash);
                        deltaEntriesByPrefix.computeIfAbsent(prefix, k -> new ArrayList<>()).add(e);
                    }
                }
            }

            for (int i = 0; i < jarCount; i++) {
                String prefix = props.getProperty("jar." + i + ".prefix", "").trim();
                String mode = props.getProperty("jar." + i + ".mode", "").trim();
                String baseFileName = props.getProperty("jar." + i + ".baseFile", "").trim();
                String targetFileName = props.getProperty("jar." + i + ".targetFile", "").trim();
                String targetHash = props.getProperty("jar." + i + ".targetTreeSha256", "").trim().toLowerCase(Locale.ROOT);

                File stagedJar = new File(stageDir, targetFileName);
                File existingJar = resolveBaseJar(appDir, prefix, baseFileName);

                final String rebuiltHash;
                if ("delta".equals(mode)) {
                    if (existingJar == null || !existingJar.isFile()) {
                        throw new IOException("Missing base jar for " + prefix);
                    }
                    Set<String> removed = readRemovedList(zip, "delta/" + prefix + ".removed.txt");
                    List<ZipEntry> updates = deltaEntriesByPrefix.getOrDefault(prefix, Collections.emptyList());
                    log(logFile, "Rebuilding " + targetFileName + " from " + existingJar.getName()
                        + " (+" + updates.size() + " updated, -" + removed.size() + " removed)");
                    rebuiltHash = rebuildDeltaJar(existingJar, zip, prefix, updates, removed, stagedJar);
                } else {
                    ZipEntry jarEntry = zip.getEntry("jars/" + targetFileName);
                    if (jarEntry == null) throw new IOException("Missing replacement jar " + targetFileName);
                    log(logFile, "Extracting replacement jar " + targetFileName);
                    extractEntry(zip, jarEntry, stagedJar);
                    rebuiltHash = jarTreeSha256(stagedJar);
                }

                if (!targetHash.equals(rebuiltHash)) {
                    throw new IOException("Verification failed for " + targetFileName
                        + " (expected " + targetHash + ", got " + rebuiltHash + ")");
                }
                File targetJar = new File(appDir, targetFileName);
                stagedToTarget.put(stagedJar, targetJar);
                if (existingJar != null && !existingJar.getName().equals(targetFileName)) {
                    oldFilesToRemove.add(existingJar);
                }
            }

            File filesStage = new File(stageDir, "files");
            for (String rel : splitCsv(props.getProperty("file.replace", ""))) {
                ZipEntry entry = zip.getEntry("files/" + rel);
                if (entry == null) throw new IOException("Missing file entry " + rel);
                File staged = new File(filesStage, rel);
                extractEntry(zip, entry, staged);
                stagedToTarget.put(staged, new File(appDir, rel));
            }
            for (String rel : splitCsv(props.getProperty("file.remove", ""))) {
                File f = new File(appDir, rel);
                if (f.isFile()) oldFilesToRemove.add(f);
            }
        } catch (IOException e) {
            deleteRecursive(stageDir);
            throw e;
        }

        // Commit phase with backup + rollback
        if (!backupDir.mkdirs()) throw new IOException("Could not create backup dir " + backupDir);
        Map<File, File> backedUpOriginalToBackup = new LinkedHashMap<>();
        List<File> newlyPlaced = new ArrayList<>();
        try {
            // 1. Back up files that will be overwritten or removed
            Set<File> toBackup = new HashSet<>(oldFilesToRemove);
            for (File target : stagedToTarget.values()) {
                if (target.isFile()) toBackup.add(target);
            }
            int bIdx = 0;
            for (File orig : toBackup) {
                File bak = new File(backupDir, (bIdx++) + "_" + orig.getName());
                moveOrCopy(orig, bak);
                backedUpOriginalToBackup.put(orig, bak);
            }

            // 2. Move staged files into place
            for (Map.Entry<File, File> kv : stagedToTarget.entrySet()) {
                File staged = kv.getKey();
                File target = kv.getValue();
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory()) parent.mkdirs();
                moveOrCopy(staged, target);
                newlyPlaced.add(target);
            }

            // 3. Remove stale CDS archive so JVM regenerates it cleanly on next exit
            File jsa = new File(appDir, "cloudstream.jsa");
            if (jsa.isFile()) jsa.delete();

            log(logFile, "Patch applied successfully (" + stagedToTarget.size() + " files updated)");
        } catch (Throwable t) {
            log(logFile, "Commit failed, rolling back: " + t.getMessage());
            for (File placed : newlyPlaced) {
                placed.delete();
            }
            for (Map.Entry<File, File> kv : backedUpOriginalToBackup.entrySet()) {
                try {
                    File orig = kv.getKey();
                    File bak = kv.getValue();
                    if (bak.isFile()) moveOrCopy(bak, orig);
                } catch (IOException ignored) {}
            }
            deleteRecursive(stageDir);
            deleteRecursive(backupDir);
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException("Patch commit failed: " + t.getMessage(), t);
        }

        deleteRecursive(stageDir);
        deleteRecursive(backupDir);
    }

    private static String rebuildDeltaJar(
        File baseJar,
        ZipFile patchZip,
        String prefix,
        List<ZipEntry> updates,
        Set<String> removed,
        File outJar
    ) throws IOException {
        String entryPrefix = "delta/" + prefix + "/";
        Map<String, ZipEntry> updatedMap = new LinkedHashMap<>();
        for (ZipEntry u : updates) {
            String rel = normalizeZipPath(u.getName()).substring(entryPrefix.length());
            if (!rel.isEmpty() && isSafeRelPath(rel)) {
                updatedMap.put(rel, u);
            }
        }

        byte[] buf = new byte[64 * 1024];
        MessageDigest entryMd = sha256();
        TreeMap<String, String> rebuiltTree = new TreeMap<>();
        try (
            ZipFile base = new ZipFile(baseJar);
            ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outJar), 64 * 1024))
        ) {
            zos.setLevel(Deflater.DEFAULT_COMPRESSION);

            // Copy unchanged entries from base jar while hashing in a single pass
            Enumeration<? extends ZipEntry> en = base.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = normalizeZipPath(e.getName());
                if (removed.contains(name) || updatedMap.containsKey(name)) continue;
                ZipEntry outEntry = new ZipEntry(name);
                zos.putNextEntry(outEntry);
                entryMd.reset();
                long len;
                try (InputStream is = base.getInputStream(e)) {
                    len = copyAndHashStream(is, zos, entryMd, buf);
                }
                zos.closeEntry();
                rebuiltTree.put(name, len + ":" + toHex(entryMd.digest()));
            }

            // Write added and modified entries from patch zip while hashing in the same pass
            for (Map.Entry<String, ZipEntry> kv : updatedMap.entrySet()) {
                String name = kv.getKey();
                if (rebuiltTree.containsKey(name)) continue;
                ZipEntry outEntry = new ZipEntry(name);
                zos.putNextEntry(outEntry);
                entryMd.reset();
                long len;
                try (InputStream is = patchZip.getInputStream(kv.getValue())) {
                    len = copyAndHashStream(is, zos, entryMd, buf);
                }
                zos.closeEntry();
                rebuiltTree.put(name, len + ":" + toHex(entryMd.digest()));
            }
        }
        return treeSha256Of(rebuiltTree);
    }

    private static long copyAndHashStream(InputStream is, java.io.OutputStream os, MessageDigest md, byte[] buf) throws IOException {
        long total = 0;
        int n;
        while ((n = is.read(buf)) >= 0) {
            os.write(buf, 0, n);
            md.update(buf, 0, n);
            total += n;
        }
        return total;
    }

    private static File resolveBaseJar(File appDir, String prefix, String exactBaseFile) {
        if (exactBaseFile != null && !exactBaseFile.isEmpty() && isSafeFileName(exactBaseFile)) {
            File exact = new File(appDir, exactBaseFile);
            if (exact.isFile()) return exact;
        }
        File[] files = appDir.listFiles();
        if (files == null) return null;
        File found = null;
        for (File f : files) {
            if (f.isFile() && f.getName().startsWith(prefix + "-") && f.getName().endsWith(".jar")) {
                if (found != null) return null; // ambiguous
                found = f;
            }
        }
        return found;
    }

    private static Properties readManifest(ZipFile zip) throws IOException {
        ZipEntry entry = zip.getEntry(MANIFEST_ENTRY);
        if (entry == null) throw new IOException("Missing " + MANIFEST_ENTRY);
        Properties props = new Properties();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
            props.load(reader);
        }
        return props;
    }

    private static Set<String> readRemovedList(ZipFile zip, String entryName) throws IOException {
        ZipEntry entry = zip.getEntry(entryName);
        if (entry == null) return Collections.emptySet();
        Set<String> out = new HashSet<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = normalizeZipPath(line.trim());
                if (!trimmed.isEmpty()) out.add(trimmed);
            }
        }
        return out;
    }

    private static void extractEntry(ZipFile zip, ZipEntry entry, File dest) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        byte[] buf = new byte[64 * 1024];
        try (
            InputStream is = zip.getInputStream(entry);
            BufferedOutputStream os = new BufferedOutputStream(new FileOutputStream(dest), 64 * 1024)
        ) {
            copyStream(is, os, buf);
        }
    }

    private static void moveOrCopy(File src, File dst) throws IOException {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
            if (!src.delete()) {
                src.deleteOnExit();
            }
        }
    }

    private static void copyStream(InputStream is, java.io.OutputStream os, byte[] buf) throws IOException {
        int n;
        while ((n = is.read(buf)) >= 0) {
            os.write(buf, 0, n);
        }
    }

    private static void hashFileInto(File file, MessageDigest md) throws IOException {
        byte[] buf = new byte[64 * 1024];
        try (InputStream is = new BufferedInputStream(new FileInputStream(file), 64 * 1024)) {
            int n;
            while ((n = is.read(buf)) >= 0) {
                md.update(buf, 0, n);
            }
        }
    }

    private static void collectFiles(File dir, List<File> out) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) collectFiles(f, out);
            else if (f.isFile()) out.add(f);
        }
    }

    private static String relativePath(File base, File child) {
        return base.toPath().relativize(child.toPath()).toString().replace('\\', '/');
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        String[] parts = raw.split(",");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            String s = normalizeZipPath(p.trim());
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static String normalizeZipPath(String path) {
        return path.replace('\\', '/');
    }

    private static boolean isSafeFileName(String name) {
        return name != null && !name.isEmpty() && !name.contains("/") && !name.contains("\\")
            && !name.contains("..") && !name.contains(":");
    }

    private static boolean isSafeRelPath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") || path.startsWith("\\") || path.contains(":")) {
            return false;
        }
        for (String part : path.replace('\\', '/').split("/")) {
            if (part.equals("..") || part.equals(".")) return false;
        }
        return true;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        f.delete();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    private static void log(File logFile, String message) {
        if (logFile == null) return;
        try (PrintWriter pw = new PrintWriter(new FileWriter(logFile, true))) {
            pw.println(message);
        } catch (IOException ignored) {}
    }

    /** Utility used by UpdateCheck to extract PatchApplier.class into a temp dir so it never locks app.jar. */
    public static byte[] readOwnClassBytes() throws IOException {
        String resource = PatchApplier.class.getName().replace('.', '/') + ".class";
        try (InputStream is = PatchApplier.class.getClassLoader().getResourceAsStream(resource)) {
            if (is == null) throw new IOException("Could not load " + resource);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = is.read(buf)) >= 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}
