package com.lagradost.desktop.runtime.web

import android.util.Log
import com.lagradost.desktop.runtime.AndroidRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One cookie. [domain] starts with a dot for a domain cookie, is the bare host for a host-only one; [expires] in ms, null for a session cookie. */
data class WebCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String = "/",
    val expires: Long? = null,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
    val sameSite: String? = null,
) {
    val key: String get() = "$name\u0000${domain.lowercase()}\u0000$path"
    fun expired(now: Long = System.currentTimeMillis()) = expires != null && expires <= now
}

/**
 * The cookie jar behind android.webkit.CookieManager. It lives in the app (encrypted on disk with the Windows user's key), so reading a
 * cookie never starts a browser: extensions and the Cloudflare helpers ask for cookies on every request. A browser engine, while it
 * runs, is a mirror: [backend] receives every change made here, and the engine hands its whole jar back after page loads ([replaceAll]).
 * Live CookieManager reads request a bounded fresh snapshot; without a browser the persisted jar is used.
 */
object WebCookies {
    private const val TAG = "WebCookies"

    /** Normalizes a SameSite attribute to "NONE", "LAX", "STRICT", or null if unspecified/invalid. */
    fun normalizeSameSite(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "none" -> "NONE"
        "lax" -> "LAX"
        "strict" -> "STRICT"
        else -> null
    }

    /** The browser engine that mirrors the jar while it runs */
    interface BrowserBackend {
        fun push(cookie: WebCookie)
        fun delete(cookie: WebCookie)
        fun deleteAll()
        /** Null means unavailable/incomplete; an empty list means a successfully read empty jar. */
        fun readCookies(complete: (List<WebCookie>?) -> Unit)
        fun canWaitForCookies(): Boolean = true
    }

    @Volatile var backend: BrowserBackend? = null

    private const val MAX_TOMBSTONES = 256
    private const val MAX_CLEAR_HOSTS = 256

    private val lock = Any()
    private var cookies = LinkedHashMap<String, WebCookie>()
    // Snapshot of domains currently holding a non-expired cf_clearance cookie; lets CloudflarePass.pictures
    // skip locking, URI parsing, and checkNetwork() in O(1) on every image request when no clearance exists.
    @Volatile private var clearanceDomains: Set<String> = emptySet()

    private fun rebuildClearanceDomainsLocked() {
        var domains: HashSet<String>? = null
        val now = System.currentTimeMillis()
        for (c in cookies.values) {
            if (c.name == "cf_clearance" && !c.expired(now)) {
                if (domains == null) domains = HashSet(4)
                domains.add(c.domain)
            }
        }
        clearanceDomains = domains ?: emptySet()
    }

    /** Fast lock-free check whether the jar currently holds any `cf_clearance` cookie matching [host]. */
    fun hasClearanceForHost(host: String): Boolean {
        if (!loaded.get()) ensureLoaded()
        val domains = clearanceDomains
        if (domains.isEmpty()) return false
        return domains.any { domainMatches(host, it) }
    }
    private val tombstones = LinkedHashMap<String, WebCookie>()
    private var allClearGen = 0L
    private var sessionClearGen = 0L
    private val hostAllClearSent = LinkedHashMap<String, Long>()
    private val hostSessionClearSent = LinkedHashMap<String, Long>()
    private var revision = 0L
    private var nextRead = 0L
    private var acceptedRead = 0L
    private val refresh = BrowserCookieRefresh()

    internal data class ReadTicket(val revision: Long, val sequence: Long, val backend: BrowserBackend?)

    internal fun beginBrowserRead(): ReadTicket {
        ensureLoaded()
        return synchronized(lock) { ReadTicket(revision, ++nextRead, backend) }
    }

    /** No browser is started for cookie reads. A failed live read must not masquerade as fresh login cookies. */
    fun freshHeader(url: String): String? {
        if (!refreshFromBrowser()) {
            // on the browser's own thread nothing can wait for a live read (it always "failed"): an extension's request callback, which runs there and looks
            // for cf_clearance with getCookie, never saw the pass and its page ran to its time limit. The jar is copied from the browser every 1.5 s: it answers there.
            if (backend?.canWaitForCookies() == false) return header(url)
            return null
        }
        return header(url)
    }

    private fun refreshFromBrowser(): Boolean {
        val ticket = beginBrowserRead()
        val browser = ticket.backend ?: return true
        val ui = java.awt.EventQueue.isDispatchThread()
        return refresh.refresh(if (ui) 200 else 1500, browser.canWaitForCookies(), browser::readCookies, browser) {
            replaceAll(it, ticket)
        }
    }
    private val loaded = AtomicBoolean(false)
    @Volatile
    private var saverThread: Thread? = null
    private val saver = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "cookie-store").also { it.isDaemon = true; saverThread = it } }
    private val saveQueued = AtomicBoolean(false)

    private val file: File get() = File(AndroidRuntime.dataDir, "web/cookies.bin")
    private val keyFile: File get() = File(AndroidRuntime.dataDir, "web/cookies.key")

    private val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    internal interface CookieCipher {
        fun encrypt(plain: ByteArray): ByteArray
        fun decrypt(ciphertext: ByteArray): ByteArray
    }

    internal object WindowsDpapiCipher : CookieCipher {
        override fun encrypt(plain: ByteArray): ByteArray =
            com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(plain)

        override fun decrypt(ciphertext: ByteArray): ByteArray =
            com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(ciphertext)
    }

    internal class AesGcmCookieCipher(private val keyFileProvider: () -> File) : CookieCipher {
        private val random = java.security.SecureRandom()
        private val keyLock = Any()

        companion object {
            private val PREFIX = byteArrayOf('C'.code.toByte(), 'S'.code.toByte(), 'C'.code.toByte(), 'K'.code.toByte(), 1)
            private const val KEY_BYTES = 32
            private const val IV_BYTES = 12
            private const val TAG_BITS = 128
            private const val TRANSFORMATION = "AES/GCM/NoPadding"
        }

        private fun loadKey(createIfMissing: Boolean): javax.crypto.spec.SecretKeySpec = synchronized(keyLock) {
            val kf = keyFileProvider()
            if (kf.isFile) {
                val bytes = kf.readBytes()
                require(bytes.size == KEY_BYTES) { "Invalid cookie key length: ${bytes.size}" }
                applyOwnerOnlyPermissions(kf.toPath())
                return javax.crypto.spec.SecretKeySpec(bytes, "AES")
            }
            if (!createIfMissing) error("Cookie key file missing")
            val raw = ByteArray(KEY_BYTES).also { random.nextBytes(it) }
            kf.parentFile?.mkdirs()
            val tmp = File(kf.parentFile, kf.name + ".tmp")
            writeOwnerOnlyFile(tmp.toPath(), raw)
            moveReplacing(tmp.toPath(), kf.toPath())
            applyOwnerOnlyPermissions(kf.toPath())
            javax.crypto.spec.SecretKeySpec(raw, "AES")
        }

        override fun encrypt(plain: ByteArray): ByteArray {
            val key = loadKey(createIfMissing = true)
            val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
            val cipher = javax.crypto.Cipher.getInstance(TRANSFORMATION)
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
            val encrypted = cipher.doFinal(plain)
            val out = ByteArray(PREFIX.size + iv.size + encrypted.size)
            System.arraycopy(PREFIX, 0, out, 0, PREFIX.size)
            System.arraycopy(iv, 0, out, PREFIX.size, iv.size)
            System.arraycopy(encrypted, 0, out, PREFIX.size + iv.size, encrypted.size)
            return out
        }

        override fun decrypt(ciphertext: ByteArray): ByteArray {
            val minLen = PREFIX.size + IV_BYTES + (TAG_BITS / 8)
            require(ciphertext.size >= minLen) { "Cookie store truncated" }
            for (i in PREFIX.indices) {
                require(ciphertext[i] == PREFIX[i]) { "Unsupported cookie store header" }
            }
            val key = loadKey(createIfMissing = false)
            val iv = ciphertext.copyOfRange(PREFIX.size, PREFIX.size + IV_BYTES)
            val cipher = javax.crypto.Cipher.getInstance(TRANSFORMATION)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
            return cipher.doFinal(ciphertext, PREFIX.size + IV_BYTES, ciphertext.size - PREFIX.size - IV_BYTES)
        }
    }

    internal val cipher: CookieCipher = if (isWindows) WindowsDpapiCipher else AesGcmCookieCipher { keyFile }

    private val ownerOnlyPerms: Set<java.nio.file.attribute.PosixFilePermission> =
        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")

    private fun applyOwnerOnlyPermissions(path: java.nio.file.Path) {
        if (isWindows) return
        runCatching { java.nio.file.Files.setPosixFilePermissions(path, ownerOnlyPerms) }
    }

    private fun writeOwnerOnlyFile(path: java.nio.file.Path, bytes: ByteArray) {
        java.nio.file.Files.deleteIfExists(path)
        if (!isWindows) {
            val created = runCatching {
                java.nio.file.Files.createFile(path, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(ownerOnlyPerms))
                true
            }.getOrDefault(false)
            if (created) {
                java.nio.file.Files.write(path, bytes)
                applyOwnerOnlyPermissions(path)
                return
            }
        }
        java.nio.file.Files.write(path, bytes)
        applyOwnerOnlyPermissions(path)
    }

    private fun moveReplacing(src: java.nio.file.Path, dst: java.nio.file.Path) {
        try {
            java.nio.file.Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    internal fun resetLoadedForTest() {
        synchronized(lock) {
            cookies = LinkedHashMap()
            clearanceDomains = emptySet()
            loaded.set(false)
        }
    }

    private fun ensureLoaded() {
        synchronized(lock) {
            if (loaded.get()) return
            try {
                com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
                    runCatching {
                        val f = file
                        if (!f.isFile) return@runCatching
                        val json = String(cipher.decrypt(f.readBytes()), Charsets.UTF_8)
                        val array = JSONArray(json)
                        val map = LinkedHashMap<String, WebCookie>()
                        for (i in 0 until array.length()) {
                            val o = array.getJSONObject(i)
                            val sameSite = if (o.has("ss") && !o.isNull("ss")) normalizeSameSite(o.optString("ss")) else null
                            val c = WebCookie(
                                o.getString("n"), o.optString("v"), o.getString("d"), o.optString("p", "/"),
                                if (o.has("e")) o.getLong("e") else null, o.optBoolean("s"), o.optBoolean("h"),
                                sameSite,
                            )
                            if (!c.expired()) map[c.key] = c
                        }
                        cookies = map
                        rebuildClearanceDomainsLocked()
                    }.onFailure { Log.w(TAG, "cookie store not read") }
                })
            } finally {
                loaded.set(true)
            }
        }
    }

    private fun scheduleSave() {
        if (!saveQueued.compareAndSet(false, true)) return
        saver.schedule({
            saveQueued.set(false)
            saveNow()
        }, 1, TimeUnit.SECONDS)
    }

    private fun saveNow(): Boolean = com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
        runCatching {
            val array = JSONArray()
            for (c in all()) {
                val o = JSONObject().put("n", c.name).put("v", c.value).put("d", c.domain).put("p", c.path)
                if (c.expires != null) o.put("e", c.expires)
                if (c.secure) o.put("s", true)
                if (c.httpOnly) o.put("h", true)
                normalizeSameSite(c.sameSite)?.let { o.put("ss", it) }
                array.put(o)
            }
            val bytes = cipher.encrypt(array.toString().toByteArray(Charsets.UTF_8))
            val f = file
            f.parentFile.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            writeOwnerOnlyFile(tmp.toPath(), bytes)
            moveReplacing(tmp.toPath(), f.toPath())
            applyOwnerOnlyPermissions(f.toPath())
            true
        }.getOrElse { Log.w(TAG, "cookie store not saved"); false }
    })

    /** Persists on the same writer as delayed saves, so a delayed old write cannot undo a flush. */
    fun flush() {
        // on the UI thread nothing is waited for: an extension's Cloudflare sheet flushes on it while the browser is still busy with the check page,
        // and each flush froze the window for the whole 200 ms browser wait, for nothing (owner's log: three "browser=false" in 6 s). Reads do not
        // depend on a flush (getCookie refreshes from the browser itself), so the refresh and the write happen on the writer thread instead.
        if (java.awt.EventQueue.isDispatchThread()) {
            saver.execute { flushNow() }
            return
        }
        flushNow()
    }

    private fun flushNow() {
        val fresh = refreshFromBrowser()
        val saved = if (Thread.currentThread() === saverThread) saveNow() else try {
            saver.submit<Boolean> { saveNow() }.get(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
        if (!fresh || !saved) Log.w(TAG, "Cookie flush incomplete (browser=$fresh, disk=$saved)")
    }

    // Cloudflare ties a clearance cookie to the connection it was issued to (the address it came from). After the network changed (another Wi-Fi, a VPN or Cloudflare
    // WARP switched on or off) the stored one is refused, and an extension's solver that looks in the jar finds it at once, takes it for a solved check, retries and is
    // blocked again, for ever (AnimePahe: "Clearance cookie found" and 403 straight after, 2026-10-22). So the clearance cookies go when the network is not the one they
    // were issued on; the check is a local one (no request) and runs at most every 20 s.
    private val networkFile: File get() = File(AndroidRuntime.dataDir, "web/network.txt")
    private var network: String? = null
    private var networkCheckedAt = 0L

    /** The interface and subnet the default route uses (a UDP "connect" sends nothing), or null when there is none */
    private fun currentNetwork(): String? = com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
        runCatching {
            java.net.DatagramSocket().use { s ->
                s.connect(java.net.InetAddress.getByName("1.1.1.1"), 53)
                val local = s.localAddress
                val ni = java.net.NetworkInterface.getByInetAddress(local) ?: return@use null
                val prefix = ni.interfaceAddresses.firstOrNull { it.address == local }?.networkPrefixLength?.toInt() ?: return@use null
                val bytes = local.address
                val masked = bytes.indices.joinToString(".") { i -> ((bytes[i].toInt() and 0xFF) and (if (i * 8 + 8 <= prefix) 0xFF else if (i * 8 >= prefix) 0 else (0xFF shl (8 - (prefix - i * 8))) and 0xFF)).toString() }
                "${ni.displayName}|$masked/$prefix"
            }
        }.getOrNull()
    })

    private fun checkNetwork() {
        if (clearanceDomains.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (now - networkCheckedAt < 20_000) return
            networkCheckedAt = now
        }
        val current = currentNetwork() ?: return
        val before = network ?: runCatching { networkFile.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
        network = current
        if (before == current) return
        runCatching { networkFile.parentFile.mkdirs(); networkFile.writeText(current) }
        if (before == null) return // the first run: nothing to compare with
        val clearance = synchronized(lock) { cookies.values.filter { it.name == "cf_clearance" } }
        if (clearance.isEmpty()) return
        Log.i(TAG, "the network changed ($before -> $current): ${clearance.size} Cloudflare clearance cookie(s) dropped")
        for (c in clearance) put(c.copy(expires = 0L))
    }

    /** Every cookie that has not expired */
    fun all(): List<WebCookie> {
        ensureLoaded()
        checkNetwork()
        val now = System.currentTimeMillis()
        return synchronized(lock) { cookies.values.filter { !it.expired(now) } }
    }

    fun isEmpty(): Boolean = all().isEmpty()

    private fun domainMatches(host: String, domain: String): Boolean {
        val h = host.lowercase()
        if (!domain.startsWith(".")) return h == domain.lowercase()
        val d = domain.removePrefix(".").lowercase()
        return h == d || h.endsWith(".$d")
    }

    /**
     * [url] as an address cookies can be matched to. java.net.URI refuses spaces and "|" ("$mainUrl/search?q=one piece" got no cookies, a cookie set for it
     * was dropped) and gives no host for a name in another script: those are encoded first, the host turned into its ASCII form (as browsers do).
     */
    internal fun cookieUri(url: String): URI? {
        val s = url.trim().let { if (it.contains("://")) it else "https://$it" }
        runCatching { URI(s) }.getOrNull()?.takeIf { it.host != null }?.let { return it }
        val encoded = buildString {
            for (ch in s) {
                if (ch == ' ' || ch == '|' || ch == '"' || ch == '<' || ch == '>' || ch == '`' || ch == '{' || ch == '}' || ch == '^' || ch == '\\') {
                    append('%').append(String.format("%02X", ch.code))
                } else append(ch)
            }
        }
        val u = runCatching { URI(encoded) }.getOrNull() ?: return null
        if (u.host != null) return u
        val authority = u.rawAuthority ?: return null
        val hostPart = authority.substringAfter('@').substringBefore(':')
        val ascii = runCatching { java.net.IDN.toASCII(hostPart) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { URI(encoded.replaceFirst(hostPart, ascii)) }.getOrNull()?.takeIf { it.host != null }
    }

    /** Cookies that would be sent to [url], "name=value; name2=value2" (Android CookieManager.getCookie) */
    fun header(url: String): String? {
        val uri = cookieUri(url) ?: return null
        val host = uri.host ?: return null
        val path = (uri.rawPath ?: "/").ifEmpty { "/" }
        val secure = uri.scheme.equals("https", true) || uri.scheme.equals("wss", true)
        val matching = all().filter { c ->
            domainMatches(host, c.domain) && pathMatches(path, c.path) && (!c.secure || secure)
        }.sortedByDescending { it.path.length }
        if (matching.isEmpty()) return null
        return matching.joinToString("; ") { "${it.name}=${it.value}" }
    }

    private fun pathMatches(path: String, cookiePath: String): Boolean =
        path == cookiePath || (path.startsWith(cookiePath) && (cookiePath.endsWith('/') || path.getOrNull(cookiePath.length) == '/'))

    /** Parses a Set-Cookie style [value] for [url] and stores it (Android CookieManager.setCookie) */
    fun set(url: String, value: String): Boolean {
        val uri = cookieUri(url) ?: return false
        val host = uri.host ?: return false
        val parts = value.split(';').map { it.trim() }
        val nv = parts.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        val eq = nv.indexOf('=')
        val name = if (eq >= 0) nv.substring(0, eq).trim() else nv
        val v = if (eq >= 0) nv.substring(eq + 1).trim() else ""
        var domain = host
        var path = "/"
        var secure = false
        var httpOnly = false
        var sameSite: String? = null
        var expires: Long? = null
        var maxAge: Long? = null
        for (attr in parts.drop(1)) {
            val i = attr.indexOf('=')
            val k = (if (i >= 0) attr.substring(0, i) else attr).trim().lowercase()
            val av = if (i >= 0) attr.substring(i + 1).trim() else ""
            when (k) {
                "domain" -> if (av.isNotEmpty()) domain = "." + av.removePrefix(".")
                "path" -> path = av.ifEmpty { "/" }
                "secure" -> secure = true
                "httponly" -> httpOnly = true
                "samesite" -> sameSite = normalizeSameSite(av)
                "max-age" -> maxAge = av.toLongOrNull()
                "expires" -> expires = parseHttpDate(av)
            }
        }
        maxAge?.let { expires = System.currentTimeMillis() + it * 1000 }
        val cookie = WebCookie(name, v, domain, path, expires, secure, httpOnly, sameSite)
        if (cookie.expired() && domain == host) {
            // "name=; Max-Age=0" for a page's address, as extensions write it to wipe a cookie (Nepu's cf_clearance): it names no domain, but a site's clearance
            // cookie is a domain cookie (".host"), a different key. Every cookie of that name the page would be sent is deleted, from the engine's jar as well,
            // or the "wiped" clearance stays, the next check "passes" in a second on the old cookie and the request is blocked again.
            all().filter { it.name == name && domainMatches(host, it.domain) && path.startsWith(it.path) }.forEach { put(it.copy(expires = 0L)) }
        }
        put(cookie)
        return true
    }

    private fun cloudflareCookie(name: String): Boolean = name == "cf_clearance" || name == "__cf_bm" || name == "_cfuvid" || name == "__cflb" || name.startsWith("cf_chl")

    /** True when the jar holds a non-expired Cloudflare clearance cookie matching [host]. */
    fun hasClearance(host: String): Boolean =
        all().any { it.name == "cf_clearance" && domainMatches(host, it.domain) }

    /**
     * Drops stale Cloudflare cookies (`cf_clearance`, `__cf_bm`, `cf_chl*`, …) for [host] from both
     * the jar and the running browser so a fresh Cloudflare solve does not stall on an expired token.
     * When [onlyClearance] is true, only `cf_clearance` is removed so an in-progress browser challenge
     * does not lose its active `__cf_bm` / `cf_chl*` state.
     * With [onlyValue] only a cookie that still has that value goes: a request refused with the old pass is often answered just after the
     * browser earned a new one (AnimePahe: solve passed, a precursor check, then the refusal of a request sent before), and dropping by name
     * deleted the NEW pass, so the check ran again.
     */
    fun dropCloudflareCookies(host: String, onlyClearance: Boolean = false, onlyValue: String? = null): Int {
        val matching = all().filter {
            val matchName = if (onlyClearance) it.name == "cf_clearance" else cloudflareCookie(it.name)
            matchName && domainMatches(host, it.domain) && (onlyValue == null || it.value == onlyValue)
        }
        if (matching.isEmpty()) return 0
        for (c in matching) put(c.copy(expires = 0L))
        Log.i(TAG, "dropped ${matching.size} stale Cloudflare cookie(s) for $host")
        return matching.size
    }

    @Volatile private var keptCount = 0
    @Volatile private var lastKeptLog = 0L

    private fun noteKept(cookie: WebCookie) {
        keptCount++
        val now = System.currentTimeMillis()
        if (now - lastKeptLog > 10_000) { lastKeptLog = now; android.util.Log.i("WebCookies", "a Cloudflare cookie written by the app was not given to the browser (${cookie.name} of ${cookie.domain}, $keptCount so far)") }
    }

    /** Stores [cookie] (an expired one deletes) and gives it to the running engine */
    /** Remove a mirrored worker cookie only while its original value is still current. */
    fun removeIfUnchanged(cookie: WebCookie) {
        synchronized(lock) {
            if (cookies[cookie.key] == cookie) put(cookie.copy(expires = 0L))
        }
    }

    fun put(cookie: WebCookie) {
        ensureLoaded()
        synchronized(lock) {
            revision++
            if (cookie.expired()) {
                cookies.remove(cookie.key)
                tombstones.remove(cookie.key)
                tombstones[cookie.key] = cookie.copy(value = "", expires = 0L)
                while (tombstones.size > MAX_TOMBSTONES) {
                    val eldest = tombstones.keys.firstOrNull() ?: break
                    tombstones.remove(eldest)
                }
            } else {
                cookies[cookie.key] = cookie
                tombstones.remove(cookie.key)
            }
            if (cookie.name == "cf_clearance") rebuildClearanceDomainsLocked()
            // Enqueue the native write before a later reader can obtain its revision ticket.
            // Cloudflare's own cookies are the browser's: only the browser gets a real clearance, and the session cookie of a request the app made itself
            // (another client to Cloudflare) or a clearance an extension saved earlier and writes back overwrote the one the check page was using, so every
            // fresh pass was refused and the page reloaded on "Just a moment..." again and again (AnimePahe, 2026-11-09). Wiping one still reaches the browser.
            val keptFromBrowser = !cookie.expired() && cloudflareCookie(cookie.name)
            if (keptFromBrowser && backend != null) noteKept(cookie)
            backend?.let { b -> runCatching { if (cookie.expired()) b.delete(cookie) else if (!keptFromBrowser) b.push(cookie) } }
        }
        scheduleSave()
    }

    /**
     * Reconciles this jar against an authoritative host snapshot for [hosts]: inserts/updates all
     * non-expired cookies in [authoritative] and removes any previously cached cookies matching
     * [hosts] that are absent from [authoritative], without generating outbound worker tombstones.
     */
    fun reconcileHosts(hosts: Collection<String>, authoritative: List<WebCookie>) {
        ensureLoaded()
        val reconciledHosts = hosts.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet()
        val now = System.currentTimeMillis()
        val present = LinkedHashMap<String, WebCookie>()
        for (c in authoritative) {
            if (!c.expired(now)) {
                present[c.key] = c.copy(sameSite = normalizeSameSite(c.sameSite))
            }
        }
        val changed = synchronized(lock) {
            var modified = false
            if (reconciledHosts.isNotEmpty()) {
                val toRemove = cookies.values.filter { existing ->
                    existing.key !in present && reconciledHosts.any { h -> domainMatches(h, existing.domain) }
                }
                for (existing in toRemove) {
                    cookies.remove(existing.key)
                    backend?.let { b -> runCatching { b.delete(existing) } }
                    modified = true
                }
            }
            for ((k, c) in present) {
                val previous = cookies[k]
                val hadTombstone = tombstones.remove(k) != null
                if (previous != c || hadTombstone) {
                    cookies[k] = c
                    val keptFromBrowser = cloudflareCookie(c.name)
                    if (keptFromBrowser && backend != null) noteKept(c)
                    backend?.let { b -> runCatching { if (!keptFromBrowser) b.push(c) } }
                    modified = true
                }
            }
            if (modified) {
                revision++
                rebuildClearanceDomainsLocked()
            }
            modified
        }
        if (changed) scheduleSave()
    }

    /** The running engine's whole jar after a page load: it becomes this jar (the engine got this jar when it started) */
    internal fun replaceAll(fromBrowser: List<WebCookie>, ticket: ReadTicket): Boolean {
        ensureLoaded()
        val incoming = LinkedHashMap<String, WebCookie>()
        for (c in fromBrowser) if (!c.expired()) incoming[c.key] = c
        val changed = synchronized(lock) {
            if (ticket.backend !== backend || ticket.revision != revision || ticket.sequence < acceptedRead) return false
            acceptedRead = ticket.sequence
            val map = LinkedHashMap<String, WebCookie>(incoming.size)
            for ((k, c) in incoming) {
                val existing = cookies[k]
                val normalizedSameSite = normalizeSameSite(c.sameSite)
                val merged = if (normalizedSameSite == null && existing != null && existing.value == c.value && existing.sameSite != null) {
                    c.copy(sameSite = existing.sameSite)
                } else if (normalizedSameSite != c.sameSite) {
                    c.copy(sameSite = normalizedSameSite)
                } else {
                    c
                }
                map[k] = merged
            }
            val same = map.keys == cookies.keys && map.all { (k, c) -> cookies[k] == c }
            if (!same) {
                cookies = map
                rebuildClearanceDomainsLocked()
            }
            !same
        }
        if (changed) scheduleSave()
        return true
    }

    fun removeSessionCookies(): Boolean {
        ensureLoaded()
        val removed = synchronized(lock) {
            revision++
            sessionClearGen++
            val session = cookies.values.filter { it.expires == null }
            session.forEach { cookies.remove(it.key) }
            if (session.isNotEmpty()) rebuildClearanceDomainsLocked()
            backend?.let { b -> session.forEach { runCatching { b.delete(it) } } }
            session
        }
        if (removed.isNotEmpty()) scheduleSave()
        return removed.isNotEmpty()
    }

    fun removeAll(): Boolean {
        ensureLoaded()
        val had = synchronized(lock) {
            revision++
            allClearGen++
            tombstones.clear()
            val any = cookies.isNotEmpty()
            cookies = LinkedHashMap()
            clearanceDomains = emptySet()
            backend?.let { runCatching { it.deleteAll() } }
            any
        }
        scheduleSave()
        return had
    }

    /**
     * Returns pending bulk-clear mode ("all" or "session") for [host] if a worker bulk clear
     * occurred since the last sync for that host, and marks it consumed for [host].
     */
    internal fun takeBulkClearForHost(host: String): String? {
        val h = host.lowercase()
        return synchronized(lock) {
            val sentAll = hostAllClearSent[h] ?: 0L
            if (allClearGen > sentAll) {
                hostAllClearSent.remove(h)
                hostAllClearSent[h] = allClearGen
                while (hostAllClearSent.size > MAX_CLEAR_HOSTS) {
                    val eldest = hostAllClearSent.keys.firstOrNull() ?: break
                    hostAllClearSent.remove(eldest)
                }
                hostSessionClearSent.remove(h)
                hostSessionClearSent[h] = sessionClearGen
                while (hostSessionClearSent.size > MAX_CLEAR_HOSTS) {
                    val eldest = hostSessionClearSent.keys.firstOrNull() ?: break
                    hostSessionClearSent.remove(eldest)
                }
                return@synchronized "all"
            }
            val sentSession = hostSessionClearSent[h] ?: 0L
            if (sessionClearGen > sentSession) {
                hostSessionClearSent.remove(h)
                hostSessionClearSent[h] = sessionClearGen
                while (hostSessionClearSent.size > MAX_CLEAR_HOSTS) {
                    val eldest = hostSessionClearSent.keys.firstOrNull() ?: break
                    hostSessionClearSent.remove(eldest)
                }
                return@synchronized "session"
            }
            null
        }
    }

    /** Returns bounded expired-cookie tombstones matching [host]. */
    internal fun tombstonesForHost(host: String): List<WebCookie> {
        val h = host.lowercase()
        return synchronized(lock) {
            tombstones.values.filter { c ->
                val d = c.domain.trimStart('.').lowercase()
                h == d || h.endsWith(".$d")
            }
        }
    }

    internal fun resetTombstonesForTesting() {
        synchronized(lock) {
            tombstones.clear()
            allClearGen = 0L
            sessionClearGen = 0L
            hostAllClearSent.clear()
            hostSessionClearSent.clear()
        }
    }

    private fun parseHttpDate(s: String): Long? {
        val formats = arrayOf("EEE, dd MMM yyyy HH:mm:ss zzz", "EEE, dd-MMM-yyyy HH:mm:ss zzz", "EEE, dd-MMM-yy HH:mm:ss zzz", "EEE MMM d HH:mm:ss yyyy")
        for (f in formats) {
            try {
                return java.text.SimpleDateFormat(f, java.util.Locale.US).parse(s).time
            } catch (_: Exception) {
            }
        }
        return null
    }
}
