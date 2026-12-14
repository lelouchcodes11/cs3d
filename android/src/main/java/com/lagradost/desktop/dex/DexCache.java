package com.lagradost.desktop.dex;

import android.util.Log;

import com.lagradost.desktop.runtime.AndroidRuntime;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Converts dex containers to jars once and caches the result by content hash, so extensions load
 * quickly after the first run.
 */
public final class DexCache {
    private static final String TAG = "DexCache";
    private static final ConcurrentHashMap<String, Object> LOCKS = new ConcurrentHashMap<>();
    private static final java.util.regex.Pattern DEX_ENTRY = java.util.regex.Pattern.compile("classes\\d*\\.dex");
    /** Cap simultaneous CPU-heavy dex2jar conversions so cold runs never starve the UI thread. */
    private static final java.util.concurrent.Semaphore CONVERT_LIMIT = new java.util.concurrent.Semaphore(3);
    private static final Object STAT_INDEX_LOCK = new Object();
    private static volatile File statIndexDir;
    private static final ConcurrentHashMap<String, StatEntry> STAT_INDEX = new ConcurrentHashMap<>();
    private static final java.util.concurrent.ScheduledExecutorService STAT_WRITER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "dex-stat-index");
                t.setDaemon(true);
                return t;
            });
    private static java.util.concurrent.ScheduledFuture<?> pendingStatFlush;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(DexCache::flushStatIndexNow, "dex-stat-index-shutdown"));
    }

    private static final class StatEntry {
        final long length;
        final long lastModified;
        final int version;
        final boolean aggressive;
        final String jarName;

        StatEntry(long length, long lastModified, int version, boolean aggressive, String jarName) {
            this.length = length;
            this.lastModified = lastModified;
            this.version = version;
            this.aggressive = aggressive;
            this.jarName = jarName;
        }
    }

    private DexCache() {
    }

    public static File cacheDir() {
        File dir = new File(AndroidRuntime.INSTANCE.getDataDir(), "code_cache/dex-jvm");
        dir.mkdirs();
        return dir;
    }

    private static void ensureStatIndexLoaded(File dir) {
        if (dir.equals(statIndexDir)) return;
        synchronized (STAT_INDEX_LOCK) {
            if (dir.equals(statIndexDir)) return;
            STAT_INDEX.clear();
            File idx = new File(dir, "stat-index.tsv");
            if (idx.isFile()) {
                try (BufferedReader br = Files.newBufferedReader(idx.toPath(), StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        int t1 = line.indexOf('\t');
                        if (t1 <= 0) continue;
                        int t2 = line.indexOf('\t', t1 + 1);
                        int t3 = t2 > 0 ? line.indexOf('\t', t2 + 1) : -1;
                        int t4 = t3 > 0 ? line.indexOf('\t', t3 + 1) : -1;
                        int t5 = t4 > 0 ? line.indexOf('\t', t4 + 1) : -1;
                        if (t5 <= 0) continue;
                        try {
                            String path = line.substring(0, t1);
                            long len = Long.parseLong(line.substring(t1 + 1, t2));
                            long mtime = Long.parseLong(line.substring(t2 + 1, t3));
                            int ver = Integer.parseInt(line.substring(t3 + 1, t4));
                            boolean agg = "1".equals(line.substring(t4 + 1, t5));
                            String jarName = line.substring(t5 + 1);
                            if (!jarName.isEmpty() && !jarName.contains("/") && !jarName.contains("\\")) {
                                STAT_INDEX.put(path, new StatEntry(len, mtime, ver, agg, jarName));
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }
                } catch (IOException ignored) {
                }
            }
            statIndexDir = dir;
        }
    }

    private static void recordStatEntry(File dir, String pathKey, long len, long mtime, String jarName) {
        if (pathKey.indexOf('\t') >= 0 || pathKey.indexOf('\n') >= 0) return;
        StatEntry prev = STAT_INDEX.put(pathKey, new StatEntry(len, mtime, DexConverter.VERSION, DexConverter.FORCE_AGGRESSIVE, jarName));
        if (prev != null && prev.length == len && prev.lastModified == mtime
                && prev.version == DexConverter.VERSION && prev.aggressive == DexConverter.FORCE_AGGRESSIVE
                && prev.jarName.equals(jarName)) {
            return;
        }
        synchronized (STAT_INDEX_LOCK) {
            if (!dir.equals(statIndexDir)) return;
            if (pendingStatFlush != null) {
                pendingStatFlush.cancel(false);
            }
            pendingStatFlush = STAT_WRITER.schedule(DexCache::flushStatIndexNow, 500, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private static void flushStatIndexNow() {
        synchronized (STAT_INDEX_LOCK) {
            pendingStatFlush = null;
            File dir = statIndexDir;
            if (dir == null || STAT_INDEX.isEmpty()) return;
            File idx = new File(dir, "stat-index.tsv");
            File tmp = new File(dir, "stat-index.tsv.tmp");
            try (BufferedWriter bw = Files.newBufferedWriter(tmp.toPath(), StandardCharsets.UTF_8)) {
                for (Map.Entry<String, StatEntry> e : STAT_INDEX.entrySet()) {
                    StatEntry v = e.getValue();
                    bw.write(e.getKey());
                    bw.write('\t');
                    bw.write(Long.toString(v.length));
                    bw.write('\t');
                    bw.write(Long.toString(v.lastModified));
                    bw.write('\t');
                    bw.write(Integer.toString(v.version));
                    bw.write('\t');
                    bw.write(v.aggressive ? '1' : '0');
                    bw.write('\t');
                    bw.write(v.jarName);
                    bw.write('\n');
                }
            } catch (IOException ignored) {
                return;
            }
            try {
                Files.move(tmp.toPath(), idx.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                try {
                    Files.move(tmp.toPath(), idx.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                    tmp.delete();
                }
            }
        }
    }

    /** true if [file] is a zip that already contains JVM classes and no dex */
    static boolean isJvmJar(File file) {
        try (ZipFile zip = new ZipFile(file)) {
            boolean hasClass = false;
            for (java.util.Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                String name = e.nextElement().getName();
                if (DEX_ENTRY.matcher(name).matches()) return false;
                if (name.endsWith(".class")) hasClass = true;
            }
            return hasClass;
        } catch (IOException e) {
            return false;
        }
    }

    static boolean containsDex(File file) {
        if (file.getName().endsWith(".dex")) return true;
        try (ZipFile zip = new ZipFile(file)) {
            for (java.util.Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                if (DEX_ENTRY.matcher(e.nextElement().getName()).matches()) return true;
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    private static String toHex(byte[] digest) {
        char[] hex = new char[digest.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < digest.length; i++) {
            int b = digest[i] & 0xff;
            hex[i * 2] = digits[b >>> 4];
            hex[i * 2 + 1] = digits[b & 0x0f];
        }
        return new String(hex);
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return toHex(md.digest(data));
    }

    private static String sha256(File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = new FileInputStream(file)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return toHex(md.digest());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /**
     * @return a jar with JVM classes for the dex (or dex container) [file], converting it if needed.
     * Jars without dex are returned as is.
     */
    public static File jarFor(File file) throws IOException {
        File dir = cacheDir();
        ensureStatIndexLoaded(dir);
        long len = file.length();
        long mtime = file.lastModified();
        String pathKey;
        try {
            pathKey = file.getCanonicalPath();
        } catch (IOException ignored) {
            pathKey = file.getAbsolutePath();
        }
        StatEntry cached = STAT_INDEX.get(pathKey);
        if (cached != null
                && cached.length == len
                && cached.lastModified == mtime
                && cached.version == DexConverter.VERSION
                && cached.aggressive == DexConverter.FORCE_AGGRESSIVE) {
            File out = new File(dir, cached.jarName);
            if (out.isFile() && out.length() > 0) {
                return out;
            }
        }

        // Stream SHA-256 first so warm cache hits avoid loading the whole .cs3 into heap or scanning its ZIP
        String hash = sha256(file);
        String base = hash + "-v" + DexConverter.VERSION + (DexConverter.FORCE_AGGRESSIVE ? "-agg" : "");
        File converted = new File(dir, base + ".jar");
        if (converted.isFile() && converted.length() > 0) {
            recordStatEntry(dir, pathKey, len, mtime, converted.getName());
            return converted;
        }
        File jvmCopy = new File(dir, hash + ".jar");
        if (!file.getName().endsWith(".dex") && jvmCopy.isFile() && jvmCopy.length() == len) {
            recordStatEntry(dir, pathKey, len, mtime, jvmCopy.getName());
            return jvmCopy;
        }

        // Cold cache miss: read bytes once and scan ZIP entries in a single pass for both JVM-jar detection and resources.
        byte[] data = Files.readAllBytes(file.toPath());
        boolean isDexFile = file.getName().endsWith(".dex");
        java.util.Map<String, byte[]> resources = null;
        if (!isDexFile && data.length >= 4 && data[0] == 0x50 && data[1] == 0x4b) {
            boolean hasDex = false;
            boolean hasClass = false;
            java.util.Map<String, byte[]> collected = new java.util.LinkedHashMap<>();
            try (java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(data))) {
                ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    if (e.isDirectory()) continue;
                    String name = e.getName();
                    if (DEX_ENTRY.matcher(name).matches()) {
                        hasDex = true;
                        continue;
                    }
                    if (name.endsWith(".class")) hasClass = true;
                    collected.put(name, zin.readAllBytes());
                }
            } catch (IOException ex) {
                Log.w(TAG, "Could not scan container " + file.getName() + ": " + ex);
            }
            if (!hasDex && hasClass) {
                Object lock = LOCKS.computeIfAbsent(hash, k -> new Object());
                synchronized (lock) {
                    if (!jvmCopy.isFile() || jvmCopy.length() != len) {
                        File tmp = new File(jvmCopy.getPath() + ".tmp");
                        Files.write(tmp.toPath(), data);
                        Files.move(tmp.toPath(), jvmCopy.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                recordStatEntry(dir, pathKey, len, mtime, jvmCopy.getName());
                return jvmCopy;
            }
            resources = collected;
        }
        File out = jarForWithHash(data, file.getName(), hash, resources);
        recordStatEntry(dir, pathKey, len, mtime, out.getName());
        return out;
    }

    public static File jarFor(byte[] data, String displayName) throws IOException {
        String hash;
        try {
            hash = sha256(data);
        } catch (Exception e) {
            throw new IOException(e);
        }
        return jarForWithHash(data, displayName, hash, null);
    }

    private static File jarForWithHash(byte[] data, String displayName, String hash, java.util.Map<String, byte[]> preScannedResources) throws IOException {
        String base = hash + "-v" + DexConverter.VERSION + (DexConverter.FORCE_AGGRESSIVE ? "-agg" : "");
        File out = new File(cacheDir(), base + ".jar");
        Object lock = LOCKS.computeIfAbsent(hash, k -> new Object());
        synchronized (lock) {
            if (out.isFile() && out.length() > 0) return out;
            CONVERT_LIMIT.acquireUninterruptibly();
            DexConverter.Result result;
            long start;
            try {
                if (out.isFile() && out.length() > 0) return out;
                start = System.currentTimeMillis();
                java.util.Map<String, byte[]> res = preScannedResources != null ? preScannedResources : resourceEntries(data);
                result = DexConverter.convert(data, out, res);
            } finally {
                CONVERT_LIMIT.release();
            }
            Log.i(TAG, "Converted " + displayName + ": " + result.classCount + " classes in "
                    + (System.currentTimeMillis() - start) + " ms");
            for (String compacted : result.compactedMethods) {
                Log.i(TAG, displayName + ": compacted oversized method " + compacted);
            }
            for (String failed : result.failedMethods) {
                Log.e(TAG, displayName + ": could not translate " + failed);
            }
            for (String error : result.errors) {
                Log.e(TAG, displayName + ": " + error);
            }
            File report = new File(cacheDir(), base + ".log");
            if (!result.isClean() || !result.compactedMethods.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String f : result.compactedMethods) sb.append("COMPACTED ").append(f).append('\n');
                for (String f : result.failedMethods) sb.append("FAILED ").append(f).append('\n');
                for (String f : result.errors) sb.append("ERROR ").append(f).append('\n');
                Files.writeString(report.toPath(), sb.toString());
            }
            return out;
        }
    }

    /** All non dex entries of a zip container (resources visible through the class loader) */
    static java.util.Map<String, byte[]> resourceEntries(byte[] data) {
        java.util.Map<String, byte[]> out = new java.util.LinkedHashMap<>();
        if (data.length < 4 || data[0] != 0x50 || data[1] != 0x4b) return out; // not a zip
        try (java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(data))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory() || e.getName().matches("classes\\d*\\.dex")) continue;
                out.put(e.getName(), zin.readAllBytes());
            }
        } catch (IOException ex) {
            Log.w(TAG, "Could not read resources of container: " + ex);
        }
        return out;
    }

    /** Reads a zip entry fully, or returns null */
    static byte[] readEntry(File zip, String name) {
        try (ZipFile z = new ZipFile(zip)) {
            ZipEntry e = z.getEntry(name);
            if (e == null) return null;
            try (InputStream in = z.getInputStream(e)) {
                return in.readAllBytes();
            }
        } catch (IOException e) {
            return null;
        }
    }
}
