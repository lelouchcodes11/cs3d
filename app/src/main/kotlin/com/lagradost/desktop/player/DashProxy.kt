package com.lagradost.desktop.player

import android.util.Log
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.io.StringReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Loopback server between the player and a DASH stream. It exists for live channels (JIO TV and other ClearKey DASH channels),
 * which looped the last two seconds after a while.
 *
 * Why they looped: ffmpeg's DASH demuxer works through the segment list of the manifest by position. At the live edge it asks for
 * the segment after the last listed one, which a CDN already has (the manifest is cached and runs one or two segments behind) and the
 * demuxer gets it. It then asks for the next position, which still maps to the end of the same stale list, so it fetches that segment
 * *again*, until the manifest has caught up (4 to 7 times in a row, every copy valid media). The player plays each copy, so the sound
 * repeats the same two seconds while the picture goes on, and the playback speed drops.
 *
 * A related fault: the demuxer works out the numbers of live segments from the clock and asks for the next one before the CDN
 * has published it. ffmpeg skips a segment that answers 404 and later comes back to ones it played already (sound jumps back two
 * seconds, the picture slows down to meet it: "out of sync, slow motion" after a seek or a while of playing). Such a request is held
 * here until the segment exists.
 *
 * The fix for the loop is to never answer the same live segment twice in a row. A repeat is answered `404` (after a short pause) and the demuxer
 * then does what it does for a segment that is not there yet: it reads the manifest again and tries the next position, until the
 * manifest has caught up and the real next segment is asked for.
 *
 * Everything else is passed through unchanged (headers of the link, Range requests, status codes), so on-demand manifests play like
 * before; the manifest and the segments (addressed relative to it) come from this server, fetched with the app's HTTP client.
 */
object DashProxy {
    private const val TAG = "DashProxy"
    private const val RETRIES = 3

    /** How long a request for a live segment that the CDN does not have yet is held (a segment is 2 to 6 s; the player times out after 15 s) */
    private const val PUBLISH_WAIT_MS = 6_000L

    /** A segment of a live stream is told by the long number (time or sequence number) before its extension; the init segment has none */
    private val TIMED = Regex("""\d{6,}(\.[A-Za-z0-9]+)$""")

    private fun dirOf(address: String) = address.substringBefore('?').substringBeforeLast('/') + "/"

    /** `$Number%08x$`: segment numbers written in hex, which ffmpeg's DASH demuxer cannot read (it only knows `%0Nd`) */
    private val HEX_NUMBER = Regex("""\${'$'}Number%0(\d+)([xX])\${'$'}""")

    /**
     * What the player gets as the manifest: hex segment numbers are told as decimal ones, and [Entry.hexWidth] remembers to turn the
     * numbers it asks for back into hex when the segment is fetched from the server.
     */
    private val PERIOD = Regex("""<(\w+:)?Period\b""")
    private val DYNAMIC_MPD = Regex("""<MPD\b[^>]*\btype\s*=\s*["']dynamic["']""")
    private val TEMPLATE_URL_ATTR = Regex("""(\b(?:initialization|media|sourceURL)\s*=\s*)(["'])([^"']+)\2""")

    private fun hasPeriod(manifest: ByteArray): Boolean = PERIOD.containsMatchIn(String(manifest, Charsets.ISO_8859_1))

    private fun registerBase(entry: Entry, address: String): Int {
        val existing = entry.bases.indexOf(address)
        if (existing >= 0) return existing
        synchronized(entry.bases) {
            val again = entry.bases.indexOf(address)
            if (again >= 0) return again
            entry.bases.add(address)
            return entry.bases.size - 1
        }
    }

    /** Splits an absolute `initialization` or `media` attribute into `(baseDir, relativeSuffix)` before any `$Template$` or `?query`. */
    private fun splitAbsoluteTemplateUrl(rawUrl: String, baseDir: String): Pair<String, String>? {
        val decoded = rawUrl.trim().replace("&amp;", "&")
        val resolved = when {
            decoded.startsWith("http://", ignoreCase = true) || decoded.startsWith("https://", ignoreCase = true) -> decoded
            decoded.startsWith("//") -> baseDir.toHttpUrlOrNull()?.resolve(decoded)?.toString() ?: return null
            else -> return null
        }
        val schemeEnd = resolved.indexOf("://").takeIf { it >= 0 }?.plus(3) ?: return null
        val queryStart = resolved.indexOf('?', schemeEnd).let { if (it < 0) resolved.length else it }
        val dollarStart = resolved.indexOf('$', schemeEnd).let { if (it < 0 || it > queryStart) queryStart else it }
        val lastSlash = resolved.lastIndexOf('/', dollarStart - 1)
        if (lastSlash < schemeEnd) return null
        return resolved.substring(0, lastSlash + 1) to resolved.substring(lastSlash + 1)
    }

    private val PERIOD_OPEN = Regex("<Period\\b")
    private val URL_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val SAFE_NAME_CHARS = Regex("[^A-Za-z0-9._-]")

    private fun normalize(entry: Entry, bytes: ByteArray): ByteArray {
        val raw = String(bytes, Charsets.UTF_8)
        // a live manifest split by ad markers into several Periods: ffmpeg reads only the first one (the same piece played again and again)
        val text = DashPeriods.merge(raw)
        if (text !== raw && !entry.periodsMerged) {
            entry.periodsMerged = true
            Log.i(TAG, "live manifest: ${PERIOD_OPEN.findAll(raw).count()} periods (ad markers) given to the player as one")
        }
        // Validate every <BaseURL> and absolute <SegmentTemplate> URL in the manifest before handing it to the player or routing through this proxy
        for (b in BASE_URL.findAll(text)) {
            val rawBase = b.groupValues[2].trim().replace("&amp;", "&")
            if (rawBase.isEmpty()) continue
            val resolved = if (rawBase.startsWith("//") || !URL_SCHEME.containsMatchIn(rawBase)) {
                entry.baseDir.toHttpUrlOrNull()?.resolve(rawBase)?.toString() ?: rawBase
            } else rawBase
            PrivateNetworkHttp.requireAllowedHttpUrl(resolved)
        }
        for (t in TEMPLATE_URL_ATTR.findAll(text)) {
            val rawAttr = t.groupValues[3].trim().replace("&amp;", "&")
            val split = splitAbsoluteTemplateUrl(rawAttr, entry.baseDir)
            if (split != null) {
                PrivateNetworkHttp.requireAllowedHttpUrl(split.first)
            } else if (rawAttr.startsWith("http://", ignoreCase = true) || rawAttr.startsWith("https://", ignoreCase = true) || rawAttr.startsWith("//")) {
                val resolved = if (rawAttr.startsWith("//")) entry.baseDir.toHttpUrlOrNull()?.resolve(rawAttr)?.toString() ?: rawAttr else rawAttr
                PrivateNetworkHttp.requireAllowedHttpUrl(resolved)
            }
        }
        val m = HEX_NUMBER.find(text)
        val transformed = if (m != null) {
            entry.hexWidth = m.groupValues[1].toInt()
            entry.hexUpper = m.groupValues[2] == "X"
            HEX_NUMBER.replace(text) { "\$Number%0${it.groupValues[1]}d\$" }
        } else {
            text
        }
        val isLive = entry.live || DYNAMIC_MPD.containsMatchIn(transformed.substring(0, minOf(transformed.length, 4096)))
        val hasAbsoluteBase = BASE_URL.findAll(transformed).any { b ->
            val rawAddress = b.groupValues[2].trim().replace("&amp;", "&")
            rawAddress.startsWith("http://", ignoreCase = true) || rawAddress.startsWith("https://", ignoreCase = true) || rawAddress.startsWith("//")
        }
        val hasAbsoluteTemplate = TEMPLATE_URL_ATTR.findAll(transformed).any { t ->
            splitAbsoluteTemplateUrl(t.groupValues[3], entry.baseDir) != null
        }
        if (m == null && entry.interceptor == null && !isLive && !hasAbsoluteBase && !hasAbsoluteTemplate && entry.clearKeys.isEmpty()) {
            return if (text === raw) bytes else text.toByteArray(Charsets.UTF_8)
        }
        // Route absolute <BaseURL> and absolute <SegmentTemplate initialization/media> URLs through this proxy so live manifests
        // (e.g. Jio TV+ CDNs with full https:// template URLs) get parallel readAhead, waitForListing, repeat-segment refusal, and
        // pooled OkHttp retries — and hex-numbered / intercepted manifests stay proxied.
        var hasBaseUrl = false
        val withBases = BASE_URL.replace(transformed) { b ->
            hasBaseUrl = true
            val rawAddress = b.groupValues[2].trim().replace("&amp;", "&")
            val address = when {
                rawAddress.startsWith("http://", ignoreCase = true) || rawAddress.startsWith("https://", ignoreCase = true) -> rawAddress
                rawAddress.startsWith("//") -> entry.baseDir.toHttpUrlOrNull()?.resolve(rawAddress)?.toString() ?: return@replace b.value
                else -> return@replace b.value
            }
            PrivateNetworkHttp.requireAllowedHttpUrl(address)
            val i = registerBase(entry, address)
            val suffix = if (address.endsWith("/") && '?' !in address) "/" else ""
            "${b.groupValues[1]}b$i$suffix</BaseURL>"
        }
        val withTemplates = TEMPLATE_URL_ATTR.replace(withBases) { t ->
            val (base, suffix) = splitAbsoluteTemplateUrl(t.groupValues[3], entry.baseDir) ?: return@replace t.value
            PrivateNetworkHttp.requireAllowedHttpUrl(base)
            val i = registerBase(entry, base)
            val prefix = if (hasBaseUrl) "/d/${entry.id}/b$i/" else "b$i/"
            val escapedSuffix = suffix.replace("&", "&amp;")
            "${t.groupValues[1]}${t.groupValues[2]}$prefix$escapedSuffix${t.groupValues[2]}"
        }
        if (entry.clearKeys.isNotEmpty()) {
            entry.trackPatterns = parseTrackPatterns(withTemplates)
        }
        return withTemplates.toByteArray(Charsets.UTF_8)
    }

    internal data class TrackPattern(val key: String, val initSuffix: String?, val mediaRegex: Regex?)

    private val PROXY_PATH_PREFIX = Regex("""^/?d/[^/]+/""")

    private fun stripProxyPrefix(path: String): String {
        val clean = path.trim().replace("&amp;", "&").substringBefore('?')
        return PROXY_PATH_PREFIX.replaceFirst(clean, "").trimStart('/')
    }

    private fun normalizeRelativePath(path: String): String {
        val parts = ArrayDeque<String>()
        val trailingSlash = path.endsWith("/")
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(segment)
            }
        }
        val joined = parts.joinToString("/")
        return if (trailingSlash && joined.isNotEmpty()) "$joined/" else joined
    }

    private fun combineDashPath(base: String?, child: String?): String? {
        val rawChild = child?.trim()?.replace("&amp;", "&")?.substringBefore('?')?.takeIf { it.isNotEmpty() }
        if (rawChild == null) return base?.let(::stripProxyPrefix)?.ifEmpty { null }
        if (rawChild.startsWith("/")) return normalizeRelativePath(stripProxyPrefix(rawChild)).ifEmpty { null }
        if (rawChild.startsWith("http://", ignoreCase = true) ||
            rawChild.startsWith("https://", ignoreCase = true) ||
            rawChild.startsWith("//")
        ) {
            return rawChild
        }
        if (ROUTED.matches(rawChild)) return normalizeRelativePath(rawChild).ifEmpty { null }
        val cleanBase = base?.let(::stripProxyPrefix)?.ifEmpty { null }
            ?: return normalizeRelativePath(rawChild).ifEmpty { null }
        val baseDir = if (cleanBase.endsWith("/")) cleanBase else cleanBase.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        return normalizeRelativePath(baseDir + rawChild).ifEmpty { null }
    }

    internal fun templateToRegex(template: String): Regex {
        val clean = stripProxyPrefix(template)
        val sb = StringBuilder()
        var i = 0
        while (i < clean.length) {
            if (clean[i] == '$') {
                val end = clean.indexOf('$', i + 1)
                if (end > i) {
                    val token = clean.substring(i + 1, end)
                    when {
                        token.isEmpty() -> sb.append("""\$""")
                        token.startsWith("Number") || token.startsWith("Time") -> sb.append("""[0-9a-fA-F]+""")
                        else -> sb.append("""[^/?]+""")
                    }
                    i = end + 1
                    continue
                }
            }
            sb.append(Regex.escape(clean[i].toString()))
            i++
        }
        return Regex("""(?:^|/)""" + sb.toString() + "$")
    }

    private fun Element.directChildren(localName: String): List<Element> {
        val out = ArrayList<Element>()
        var node = firstChild
        while (node != null) {
            if (node is Element) {
                val name = node.nodeName.substringAfter(':')
                if (name.equals(localName, ignoreCase = true)) out.add(node)
            }
            node = node.nextSibling
        }
        return out
    }

    private fun Element.firstBaseUrl(): String? =
        directChildren("BaseURL").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseSecureXml(xml: String): org.w3c.dom.Document? = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isXIncludeAware = false
            isExpandEntityReferences = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
            runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
        }
        factory.newDocumentBuilder().parse(org.xml.sax.InputSource(StringReader(xml)))
    }.getOrNull()

    internal fun parseTrackPatterns(xml: String): List<TrackPattern> {
        val doc = parseSecureXml(xml) ?: return emptyList()
        val mpd = doc.documentElement ?: return emptyList()
        val mpdBase = combineDashPath(null, mpd.firstBaseUrl())
        val out = ArrayList<TrackPattern>()
        val periods = mpd.directChildren("Period")
        for ((periodIndex, period) in periods.withIndex()) {
            val periodBase = combineDashPath(mpdBase, period.firstBaseUrl())
            val periodTpl = period.directChildren("SegmentTemplate").firstOrNull()
            val adaptationSets = period.directChildren("AdaptationSet")
            for ((setIndex, adaptationSet) in adaptationSets.withIndex()) {
                val setBase = combineDashPath(periodBase, adaptationSet.firstBaseUrl())
                val setTpl = adaptationSet.directChildren("SegmentTemplate").firstOrNull()
                val reps = adaptationSet.directChildren("Representation")

                fun addPattern(repId: String, bandwidth: String?, repBase: String?, repTpl: Element?) {
                    fun tplAttr(name: String): String? =
                        repTpl?.getAttribute(name)?.takeIf { it.isNotBlank() }
                            ?: setTpl?.getAttribute(name)?.takeIf { it.isNotBlank() }
                            ?: periodTpl?.getAttribute(name)?.takeIf { it.isNotBlank() }

                    fun substitute(raw: String): String {
                        var s = raw.replace("\$RepresentationID\$", repId)
                        if (!bandwidth.isNullOrBlank()) s = s.replace("\$Bandwidth\$", bandwidth)
                        return s
                    }

                    val initRaw = tplAttr("initialization")?.let(::substitute)
                    val mediaRaw = tplAttr("media")?.let(::substitute)
                    val resolvedInit = initRaw?.let { combineDashPath(repBase, it) }
                    val resolvedMedia = mediaRaw?.let { combineDashPath(repBase, it) }
                    val key = "p$periodIndex:as$setIndex:$repId"
                    if (resolvedInit != null || resolvedMedia != null) {
                        out.add(
                            TrackPattern(
                                key = key,
                                initSuffix = resolvedInit,
                                mediaRegex = resolvedMedia?.let(::templateToRegex),
                            ),
                        )
                    } else if (repBase != null) {
                        out.add(
                            TrackPattern(
                                key = key,
                                initSuffix = stripProxyPrefix(repBase),
                                mediaRegex = null,
                            ),
                        )
                    }
                }

                if (reps.isEmpty()) {
                    addPattern("set$setIndex", null, setBase, null)
                } else {
                    for ((repIndex, rep) in reps.withIndex()) {
                        val repId = rep.getAttribute("id").takeIf { it.isNotBlank() } ?: "rep$repIndex"
                        val bandwidth = rep.getAttribute("bandwidth").takeIf { it.isNotBlank() }
                        val repBase = combineDashPath(setBase, rep.firstBaseUrl())
                        val repTpl = rep.directChildren("SegmentTemplate").firstOrNull()
                        addPattern(repId, bandwidth, repBase, repTpl)
                    }
                }
            }
        }
        return out
    }

    internal fun streamKeyFor(patterns: List<TrackPattern>, askedPath: String): String? {
        val clean = stripProxyPrefix(askedPath)
        for (p in patterns) {
            val init = p.initSuffix
            if (init != null && (clean == init || clean.endsWith("/$init"))) return p.key
            if (p.mediaRegex != null && p.mediaRegex.containsMatchIn(clean)) return p.key
        }
        return null
    }

    private fun streamKeyFor(entry: Entry, askedPath: String): String? = streamKeyFor(entry.trackPatterns, askedPath)

    private fun decryptSegment(entry: Entry, askedPath: String, bytes: ByteArray): ByteArray {
        if (entry.clearKeys.isEmpty()) return bytes
        val streamKey = streamKeyFor(entry, askedPath)
        return runCatching {
            CencDecryptor.processSegment(
                data = bytes,
                keysByKid = entry.clearKeys,
                lookupTrack = { tid ->
                    streamKey?.let { entry.trackInfoByStream[it] }
                        ?: if (tid !in entry.ambiguousTrackIds) entry.trackInfoByTrackId[tid] else null
                },
                onTracksParsed = { tracks ->
                    synchronized(entry.trackInfoLock) {
                        for ((tid, info) in tracks) {
                            if (tid in entry.ambiguousTrackIds) continue
                            val prev = entry.trackInfoByTrackId[tid]
                            if (prev == null) {
                                entry.trackInfoByTrackId[tid] = info
                                if (streamKey != null) entry.trackIdOwner[tid] = streamKey
                            } else {
                                val prevOwner = entry.trackIdOwner[tid]
                                val differentStream = streamKey != null && prevOwner != null && prevOwner != streamKey
                                val differentInfo = prev.defaultKidHex != info.defaultKidHex ||
                                    prev.schemeType != info.schemeType ||
                                    prev.perSampleIvSize != info.perSampleIvSize
                                if (differentStream || differentInfo) {
                                    entry.ambiguousTrackIds.add(tid)
                                    entry.trackInfoByTrackId.remove(tid)
                                }
                            }
                        }
                        if (streamKey != null && tracks.size == 1) {
                            entry.trackInfoByStream[streamKey] = tracks.values.first()
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "CENC decrypt failed for ${askedPath.takeLast(60)}: ${it.message}")
        }.getOrDefault(bytes)
    }

    private val BASE_URL = Regex("""(<BaseURL[^>]*>)([^<]*)</BaseURL>""")

    /** "b3/video/00001.m4s" or "b3" is under the fourth absolute BaseURL (see [normalize]) */
    private val ROUTED = Regex("""^b(\d+)(?:/(.*))?$""")

    /** A segment fetched ahead of the player's request */
    private class Cached(val contentType: String?, val body: ByteArray)

    /**
     * ffmpeg's DASH reader asks for one segment at a time and waits for it, video and sound in turn: on a CDN that answers in a second (a far one, or a
     * network with a long way to it) each two-second segment costs a round trip of its own plus its download, two of them per two seconds of picture, so
     * the playback runs short of data and stops to fill its buffer again and again ("too much buffering"; the phone's player fetches the next segments of
     * the video and of the sound by itself, in parallel). While a live segment is being answered the next [AHEAD] ones of that stream are fetched here, at
     * the same time, and answered from memory when they are asked for.
     */
    private const val AHEAD = 3
    internal const val AHEAD_LIMIT = 10
    internal const val AHEAD_MAX_BYTES = 8L * 1024 * 1024
    internal const val AHEAD_BUDGET_BYTES = 48L * 1024 * 1024
    internal const val READ_CHUNK_SIZE = 64 * 1024

    @Volatile
    private var aheadCountOverride: Int? = null
    @Volatile
    private var aheadLimitOverride: Int? = null
    @Volatile
    private var aheadMaxBytesOverride: Long? = null
    @Volatile
    private var aheadBudgetBytesOverride: Long? = null

    internal var aheadCount: Int
        get() = aheadCountOverride ?: PlaybackResourceBudget.current().dash.aheadCount
        set(value) {
            aheadCountOverride = if (value == PlaybackResourceBudget.current().dash.aheadCount) null else value
        }

    internal var aheadLimit: Int
        get() = aheadLimitOverride ?: PlaybackResourceBudget.current().dash.aheadLimit
        set(value) {
            aheadLimitOverride = if (value == PlaybackResourceBudget.current().dash.aheadLimit) null else value
        }

    internal var aheadMaxBytes: Long
        get() = aheadMaxBytesOverride ?: PlaybackResourceBudget.current().dash.aheadMaxBytes
        set(value) {
            aheadMaxBytesOverride = if (value == PlaybackResourceBudget.current().dash.aheadMaxBytes) null else value
        }

    internal var aheadBudgetBytes: Long
        get() = aheadBudgetBytesOverride ?: PlaybackResourceBudget.current().dash.aheadBudgetBytes
        set(value) {
            aheadBudgetBytesOverride = if (value == PlaybackResourceBudget.current().dash.aheadBudgetBytes) null else value
        }

    internal const val MAX_DECRYPT_SEGMENT_BYTES = 64L * 1024 * 1024
    @Volatile
    internal var maxDecryptSegmentBytes: Long = MAX_DECRYPT_SEGMENT_BYTES
    private const val MANIFEST_BG_REFRESH_MS = 1_800L
    private const val MANIFEST_CACHE_MAX_AGE_MS = 10_000L
    @Volatile
    private var aheadPoolRef: java.util.concurrent.ThreadPoolExecutor? = null
    private val aheadPool by lazy {
        com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
            maxThreads = PlaybackResourceBudget.current().dash.aheadThreads,
            name = "DashAhead",
            keepAliveSeconds = 30L,
            queueCapacity = 64,
        ).also { aheadPoolRef = it }
    }

    private fun readBoundedBytes(body: okhttp3.ResponseBody, maxBytes: Long): ByteArray? =
        readBoundedBytes(body.byteStream(), body.contentLength(), maxBytes)

    /**
     * Reads up to [maxBytes] from [input], returning null if the response exceeds [maxBytes].
     * Known-length responses are read directly into a single exact-sized [ByteArray]; unknown-length
     * responses are accumulated in fixed 64 KiB chunks and assembled once without doubling copies.
     */
    internal fun readBoundedBytes(input: java.io.InputStream, declaredLength: Long, maxBytes: Long): ByteArray? {
        if (maxBytes < 0L || declaredLength > maxBytes) return null
        val limit = minOf(maxBytes, Int.MAX_VALUE.toLong()).toInt()
        if (limit == 0) {
            return if (input.read() >= 0) null else ByteArray(0)
        }
        if (declaredLength >= 0L) {
            val expected = declaredLength.toInt()
            if (expected == 0) {
                val extra = input.read()
                return if (extra >= 0) readChunkedFromFirstByte(input, null, extra, limit) else ByteArray(0)
            }
            val out = ByteArray(expected)
            var offset = 0
            while (offset < expected) {
                val n = input.read(out, offset, expected - offset)
                if (n < 0) break
                offset += n
            }
            if (offset < expected) {
                return out.copyOf(offset)
            }
            val extra = input.read()
            if (extra < 0) return out
            if (expected >= limit) return null
            return readChunkedFromFirstByte(input, out, extra, limit)
        }
        return readChunked(input, limit)
    }

    private fun readChunkedFromFirstByte(
        input: java.io.InputStream,
        prefix: ByteArray?,
        firstExtraByte: Int,
        limit: Int,
    ): ByteArray? {
        val chunks = ArrayList<ByteArray>()
        var total = 0
        if (prefix != null && prefix.isNotEmpty()) {
            chunks.add(prefix)
            total += prefix.size
        }
        val remainingAfterPrefix = limit - total
        if (remainingAfterPrefix <= 0) return null
        var current = ByteArray(minOf(READ_CHUNK_SIZE, remainingAfterPrefix))
        var currentLen = 0
        if (firstExtraByte >= 0) {
            current[0] = firstExtraByte.toByte()
            currentLen = 1
            total += 1
        }
        return finishChunkedRead(input, chunks, current, currentLen, total, limit)
    }

    private fun readChunked(input: java.io.InputStream, limit: Int): ByteArray? {
        val chunks = ArrayList<ByteArray>()
        val current = ByteArray(minOf(READ_CHUNK_SIZE, limit))
        return finishChunkedRead(input, chunks, current, 0, 0, limit)
    }

    private fun finishChunkedRead(
        input: java.io.InputStream,
        chunks: ArrayList<ByteArray>,
        initialCurrent: ByteArray,
        initialCurrentLen: Int,
        initialTotal: Int,
        limit: Int,
    ): ByteArray? {
        var current = initialCurrent
        var currentLen = initialCurrentLen
        var total = initialTotal
        while (true) {
            if (currentLen == current.size) {
                chunks.add(current)
                val remaining = limit - total
                if (remaining == 0) {
                    return if (input.read() >= 0) null else assembleChunks(chunks, null, 0, total)
                }
                current = ByteArray(minOf(READ_CHUNK_SIZE, remaining))
                currentLen = 0
            }
            val n = input.read(current, currentLen, current.size - currentLen)
            if (n < 0) break
            if (n > 0) {
                currentLen += n
                total += n
            }
        }
        if (chunks.isEmpty()) {
            return if (currentLen == current.size) current else current.copyOf(currentLen)
        }
        return assembleChunks(chunks, current, currentLen, total)
    }

    private fun assembleChunks(chunks: List<ByteArray>, tail: ByteArray?, tailLen: Int, total: Int): ByteArray {
        val out = ByteArray(total)
        var pos = 0
        for (chunk in chunks) {
            System.arraycopy(chunk, 0, out, pos, chunk.size)
            pos += chunk.size
        }
        if (tail != null && tailLen > 0) {
            System.arraycopy(tail, 0, out, pos, tailLen)
        }
        return out
    }

    private fun resolveSegmentUrl(entry: Entry, routedBase: String?, serverRest: String, rawQuery: String?): String {
        val targetBase = when {
            routedBase == null -> entry.baseDir + serverRest
            serverRest.isEmpty() -> routedBase
            else -> routedBase.toHttpUrlOrNull()?.resolve(serverRest)?.toString() ?: (routedBase + serverRest)
        }
        val extraQuery = rawQuery ?: if (routedBase == null) entry.tokenQuery else null
        return targetBase + (extraQuery?.let { if (targetBase.contains('?')) "&$it" else "?$it" } ?: "")
    }

    private fun aheadKey(track: DashTimeline.Track, url: String): String =
        if (track.queryInPattern) url else url.substringBefore('?')

    private fun readAhead(
        entry: Entry,
        m: Pair<DashTimeline.Track, Long>,
        rest: String,
        rawQuery: String?,
        routedBase: String?,
        routedPrefix: String? = null,
    ) {
        if (System.getProperty("cloudstream.noreadahead") != null) return
        val (track, value) = m
        val withQuery = rest + (rawQuery?.let { "?$it" } ?: "")
        for (v in track.following(value, aheadCount, entry.serverNow())) {
            val next = track.withValue(withQuery, v) ?: continue
            val nextRest = next.substringBefore('?')
            val nextQuery = if (next.contains('?')) next.substringAfter('?') else null
            val url = resolveSegmentUrl(entry, routedBase, entry.serverPath(nextRest), nextQuery)
            val cacheKey = aheadKey(track, url)
            if (entry.ahead.containsKey(cacheKey)) continue
            val nextAsked = when {
                routedPrefix == null -> nextRest
                nextRest.isEmpty() -> routedPrefix.removeSuffix("/")
                else -> routedPrefix + nextRest
            }
            if (System.getProperty("cloudstream.dashtrace") != null) Log.i(TAG, "TRACE ahead scheduled ${nextAsked.takeLast(30)}")
            val future = java.util.concurrent.CompletableFuture<Cached?>()
            entry.registerAhead(cacheKey, future)
            try {
                aheadPool.execute {
                    val result = runCatching { fetchWhole(entry, url, nextAsked) }
                        .onFailure { Log.w(TAG, "ahead failed: ${it.message}") }
                        .getOrNull()
                    if (result != null) {
                        entry.recordAheadBytes(cacheKey, future, result.body.size.toLong())
                    } else {
                        entry.removeAheadIfSame(cacheKey, future)
                    }
                    future.complete(result)
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                entry.removeAheadIfSame(cacheKey, future)
                future.complete(null)
            }
        }
    }

    /** The whole segment at [url] (no Range), or null when the CDN does not answer with it at once (then the player's own request takes the usual way) */
    private fun fetchWhole(entry: Entry, url: String, askedPath: String = ""): Cached? {
        if (entry.cancelled) return null
        val targetUrl = PrivateNetworkHttp.requireAllowedHttpUrl(url)
        val builder = Request.Builder().url(targetUrl)
        var userAgent = false
        for ((k, v) in entry.headers) {
            if (k.equals("Host", true) || k.equals("Content-Length", true) || k.equals("Connection", true) || k.equals("Accept-Encoding", true) || k.equals("Range", true) || k.equals("Cookie", true)) continue
            if (k.equals("User-Agent", true)) userAgent = true
            com.lagradost.desktop.net.RawHeaders.set(builder, k, v)
        }
        entry.cookies.cookieFor(targetUrl, entry.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value)?.let { com.lagradost.desktop.net.RawHeaders.set(builder, "Cookie", it) }
        if (!userAgent) builder.header("User-Agent", com.lagradost.cloudstream3.USER_AGENT)
        val call = entry.httpClient.newCall(builder.build())
        entry.activeCalls.add(call)
        try {
            call.execute().use { r ->
                if (r.code != 200 || entry.cancelled) { if (System.getProperty("cloudstream.dashtrace") != null) Log.i(TAG, "TRACE ahead answered ${r.code} ${url.takeLast(30)}"); return null }
                entry.cookies.rememberFromResponse(r)
                val raw = readBoundedBytes(r.body, aheadMaxBytes) ?: return null
                val body = if (entry.clearKeys.isNotEmpty()) decryptSegment(entry, askedPath, raw) else raw
                return Cached(r.header("Content-Type"), body)
            }
        } finally {
            entry.activeCalls.remove(call)
        }
    }

    private val CACHED_RANGE_REGEX = Regex("""^bytes=(\d+)-(\d*)$""")

    /** Answers from a segment fetched ahead (whole, or the part of it a Range request names); false when the request is not one this can answer */
    private fun serveCached(ex: HttpExchange, hit: Cached): Boolean {
        val body = hit.body
        val range = ex.requestHeaders.getFirst("Range")
        var start = 0L
        var end = body.size - 1L
        if (range != null) {
            val m = CACHED_RANGE_REGEX.find(range.trim()) ?: return false
            start = m.groupValues[1].toLong()
            end = m.groupValues[2].toLongOrNull()?.coerceAtMost(body.size - 1L) ?: (body.size - 1L)
            if (start > end) {
                ex.sendResponseHeaders(416, -1)
                return true
            }
        }
        hit.contentType?.let { ex.responseHeaders.add("Content-Type", it) }
        ex.responseHeaders.add("Accept-Ranges", "bytes")
        if (range != null) {
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${body.size}")
            ex.sendResponseHeaders(206, end - start + 1)
        } else {
            ex.sendResponseHeaders(200, body.size.toLong())
        }
        ex.responseBody.write(body, start.toInt(), (end - start + 1).toInt())
        return true
    }

    private class Entry(
        val id: String,
        val url: String,
        val headers: Map<String, String>,
        val name: String,
        val interceptor: okhttp3.Interceptor? = null,
        val clearKeys: Map<String, ByteArray> = emptyMap(),
    ) {
        val trackInfoLock = Any()
        val trackInfoByTrackId = ConcurrentHashMap<Int, CencDecryptor.TrackEncryptionInfo>()
        val trackIdOwner = ConcurrentHashMap<Int, String>()
        val ambiguousTrackIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val trackInfoByStream = ConcurrentHashMap<String, CencDecryptor.TrackEncryptionInfo>()
        @Volatile
        var trackPatterns: List<TrackPattern> = emptyList()
        val httpClient: okhttp3.OkHttpClient by lazy {
            interceptor?.let {
                PrivateNetworkHttp.guard(
                    client.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).addInterceptor(it),
                    client.dns,
                ).build()
            } ?: client
        }

        val freshHttpClient: okhttp3.OkHttpClient by lazy {
            interceptor?.let {
                PrivateNetworkHttp.guard(
                    freshClient.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).addInterceptor(it),
                    freshClient.dns,
                ).build()
            } ?: freshClient
        }
        /**
         * The address the relative segment addresses of the manifest are resolved against: where the manifest came from, after its
         * redirects (a channel address that sends the player on to a CDN with a token: the segments are on that CDN, not on the first host)
         */
        @Volatile
        var baseDir = dirOf(url)

        /** The query of the manifest's final address when the manifest was reached through a redirect: a CDN token the segments need as well */
        @Volatile
        var tokenQuery: String? = null

        /** The absolute BaseURLs of a hex-numbered manifest, in the order [normalize] met them */
        val bases = java.util.concurrent.CopyOnWriteArrayList<String>()

        /** More than 0 when the manifest numbers its segments in hex with this many digits (see [normalize]) */
        @Volatile
        var hexWidth = 0

        @Volatile
        var hexUpper = false

        @Volatile
        private var hexRegexWidth = 0
        @Volatile
        private var hexRegex: Regex? = null

        /** The address of a segment as the server knows it: the decimal number the player asks for becomes hex again */
        fun serverPath(rest: String): String {
            val hw = hexWidth
            if (hw == 0) return rest
            val rx = if (hexRegexWidth == hw) hexRegex else null
            val effective = rx ?: Regex("""^(.*/)?(\d{$hw})(\.[A-Za-z0-9]+)$""").also {
                hexRegexWidth = hw
                hexRegex = it
            }
            val m = effective.find(rest) ?: return rest
            val number = m.groupValues[2].toLongOrNull() ?: return rest
            val hex = java.lang.Long.toHexString(number).let { if (hexUpper) it.uppercase() else it }.padStart(hw, '0')
            return m.groupValues[1] + hex + m.groupValues[3]
        }

        /** Cookies the CDN handed out with the manifest or a segment, sent back with the next requests via [ProxyCookieStore] */
        val cookies = ProxyCookieStore()

        /** The last segment sent completely, by stream (its address without the number) */
        val last = ConcurrentHashMap<String, String>()

        /** How many different segments each stream has been sent: the first one may be asked twice (the player reads it to learn the stream, then opens
         *  it again to play; refusing that killed the start of some live channels, "Error when loading first fragment") */
        @Volatile var emptyListLogAt = 0L
        val sentCount = ConcurrentHashMap<String, Int>()
        /** Streams whose first segment was already sent a second time (once only: more would be the loop the refusal is for) */
        val firstRepeated: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile
        var live = false

        @Volatile
        var repeats = 0

        /** The longest stretch (s) the live manifest lists: what the channel keeps (JIO TV a minute or ten, FanCode an hour) */
        @Volatile
        var listedSeconds = 0.0

        /** How far behind the newest segment the player starts (s): 30 by default, further back for a seek past what the player keeps (see [wrap]) */
        @Volatile
        var startBehind = DashLiveStart.START_BEHIND_S

        /** The start (s on the manifest's clock) of the first segment the player is given: where its picture begins, fixed with the first manifest */
        @Volatile
        var firstKept = Double.NaN

        /** (the newest end the manifest listed at a read) minus (the time of that read), s, of the last dozen reads: the clock of the channel against this PC's */
        private val edgeOffsets = java.util.ArrayDeque<Double>()

        @Synchronized
        fun noteEdge(newest: Double) {
            edgeOffsets.addLast(newest - System.nanoTime() / 1e9)
            while (edgeOffsets.size > 12) edgeOffsets.removeFirst()
        }

        /** The newest picture of the channel now on the manifest's clock (s): the best offset of the last reads plus the time now, null before the first read */
        @Synchronized
        fun edgeNow(): Double? = edgeOffsets.maxOrNull()?.let { it + System.nanoTime() / 1e9 }

        /** Where the player starts in a live manifest (s on its own clock), decided with the first manifest, see [DashLiveStart] */
        @Volatile
        var startBound: Double? = null

        @Volatile
        var startDecided = false

        /** The highest video bandwidth the player is given (0: all), see [DashQuality] */
        @Volatile
        var maxBandwidth = 0L
        /** A live manifest is given to the player with one video quality (see [capQuality]): the one picked in the quality menu (0: the best for the screen) */
        @Volatile var exactBandwidth = 0L
        /** All the video qualities of the live manifest, and the one the player was given (0: all of them were given) */
        @Volatile var reps: List<DashQuality.Rep> = emptyList()
        @Volatile var given = 0L

        /** The video bandwidths the manifest lists, lowest first */
        @Volatile
        var ladder: List<Long> = emptyList()

        @Volatile
        var waits = 0

        /** The segments the newest manifest lists (live manifests with segment templates) */
        @Volatile
        var timeline: DashTimeline? = null

        /** per stream: the live segment refused as a repeat and how many times in a row (see the handler: the fourth ask is answered) */
        val refusedInARow = ConcurrentHashMap<String, Pair<String, Int>>()

        /** the manifest came in several Periods that were given to the player as one (logged once) */
        @Volatile
        var periodsMerged = false

        /** server clock minus this PC's clock (the manifest response's Date), for templates whose segments follow the clock */
        @Volatile
        var clockOffsetMs = 0L

        @Volatile
        var manifestAt = 0L
        @Volatile
        var cachedManifestBytes: ByteArray? = null
        @Volatile
        var cachedManifestType: String? = null
        @Volatile
        var cachedManifestSeq = 0L
        @Volatile
        var servedManifestSeq = 0L
        val manifestRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
        val manifestLock = Any()

        @Volatile
        var cancelled = false
        val activeCalls = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Call>()

        /** Segments fetched ahead of the player's request (whole bodies, by the address they come from), see [readAhead] */
        val aheadLock = Any()
        val ahead = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Cached?>>()
        val aheadOrder = java.util.ArrayDeque<String>()
        val aheadSizes = HashMap<String, Long>()
        @Volatile
        var aheadBytes = 0L

        fun registerAhead(key: String, future: java.util.concurrent.CompletableFuture<Cached?>) = synchronized(aheadLock) {
            if (cancelled) {
                future.complete(null)
                return@synchronized
            }
            ahead[key]?.let { prev ->
                prev.cancel(false)
                aheadSizes.remove(key)?.let { aheadBytes = (aheadBytes - it).coerceAtLeast(0L) }
                aheadOrder.remove(key)
            }
            ahead[key] = future
            aheadOrder.addLast(key)
            evictAheadLocked(keepKey = key)
        }

        fun recordAheadBytes(key: String, future: java.util.concurrent.CompletableFuture<Cached?>, size: Long) = synchronized(aheadLock) {
            if (cancelled || ahead[key] !== future) return@synchronized
            val prev = aheadSizes.put(key, size) ?: 0L
            aheadBytes = (aheadBytes - prev + size).coerceAtLeast(0L)
            evictAheadLocked(keepKey = key)
        }

        fun removeAheadIfSame(key: String, future: java.util.concurrent.CompletableFuture<Cached?>) = synchronized(aheadLock) {
            if (ahead.remove(key, future)) {
                aheadSizes.remove(key)?.let { aheadBytes = (aheadBytes - it).coerceAtLeast(0L) }
                aheadOrder.remove(key)
            }
        }

        fun takeAhead(key: String): java.util.concurrent.CompletableFuture<Cached?>? = synchronized(aheadLock) {
            val removed = ahead.remove(key)
            if (removed != null) {
                aheadSizes.remove(key)?.let { aheadBytes = (aheadBytes - it).coerceAtLeast(0L) }
                aheadOrder.remove(key)
            }
            removed
        }

        fun evictAhead() = synchronized(aheadLock) {
            evictAheadLocked(keepKey = null)
        }

        private fun evictAheadLocked(keepKey: String?) {
            val limit = aheadLimit.coerceAtLeast(1)
            val budget = aheadBudgetBytes.coerceAtLeast(0L)
            while (ahead.size > limit || (aheadBytes > budget && ahead.size > 1)) {
                val oldest = aheadOrder.pollFirst() ?: break
                if (oldest == keepKey) {
                    aheadOrder.addLast(oldest)
                    if (aheadOrder.size <= 1) break
                    continue
                }
                val removed = ahead.remove(oldest)
                aheadSizes.remove(oldest)?.let { aheadBytes = (aheadBytes - it).coerceAtLeast(0L) }
                removed?.cancel(false)
            }
        }

        fun cancel() {
            cancelled = true
            for (call in activeCalls) {
                runCatching { call.cancel() }
            }
            activeCalls.clear()
            synchronized(aheadLock) {
                for (f in ahead.values) {
                    runCatching { f.cancel(false) }
                }
                ahead.clear()
                aheadOrder.clear()
                aheadSizes.clear()
                aheadBytes = 0L
            }
        }

        fun serverNow() = System.currentTimeMillis() + clockOffsetMs
    }

    /** A live manifest was read (by the player or by [refreshManifest]): what it lists, and the server's clock */
    private fun learn(entry: Entry, bytes: ByteArray, date: String?) {
        entry.manifestAt = System.currentTimeMillis()
        date?.let { d -> runCatching { java.time.ZonedDateTime.parse(d, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull() }
            ?.let { entry.clockOffsetMs = it - System.currentTimeMillis() }
        DashLiveStart.measure(String(bytes, Charsets.UTF_8))?.let { (newest, listed) -> entry.listedSeconds = listed; entry.noteEdge(newest) }
        val parsed = DashTimeline.parse(String(bytes, Charsets.UTF_8))
        if (parsed != null) {
            if (entry.timeline == null) Log.i(TAG, "live timeline: ${parsed.tracks.size} streams, segments ${parsed.tracks.first().segmentMs} ms")
            entry.timeline = parsed
        }
    }

    /** The manifest without the video representations above the cap of this stream (see [DashQuality]); the ladder is read from the whole manifest */
    private fun capQuality(entry: Entry, bytes: ByteArray): ByteArray {
        val xml = String(bytes, Charsets.UTF_8)
        if (entry.ladder.isEmpty()) entry.ladder = DashQuality.videoBandwidths(xml)
        // LIVE: one video quality for the player. ffmpeg opens every representation and reads a fragment of each before it plays (WILLOW FHD, 6 video
        // qualities + audio: 8.5 s to the picture, ~6.8 s of it spent opening them one by one); the quality menu lists them all and opens the channel again
        // on the one picked. The automatic cap (a lower quality after buffering) still applies. -Dcloudstream.livetrim=off: all of them, as before.
        if (entry.live && System.getProperty("cloudstream.livetrim") != "off") {
            if (entry.reps.isEmpty()) entry.reps = DashQuality.videoReps(xml)
            if (entry.reps.size > 1) {
                val cap = SoftwarePlaybackPolicy.autoHeightCap()
                val pick = DashQuality.pick(entry.reps, cap, entry.maxBandwidth, entry.exactBandwidth)
                if (pick != null) {
                    if (entry.given != pick.bandwidth) Log.i(TAG, "live manifest: the player gets one quality, ${pick.height ?: "?"}p (${pick.bandwidth / 1000} kb/s, ${entry.reps.size} in the manifest)")
                    entry.given = pick.bandwidth
                    return DashQuality.only(xml, pick.bandwidth).toByteArray(Charsets.UTF_8)
                }
            }
        }
        if (entry.maxBandwidth <= 0L || entry.ladder.size < 2) return bytes
        return DashQuality.cap(xml, entry.maxBandwidth).toByteArray(Charsets.UTF_8)
    }

    /** The manifest for the player: a live one is cut at the front so playback starts [DashLiveStart.START_BEHIND_S] s inside the window, see [DashLiveStart] */
    private fun startInsideWindow(entry: Entry, bytes: ByteArray): ByteArray {
        if (System.getProperty("cloudstream.dashfullwindow") != null) return bytes
        val xml = String(bytes, Charsets.UTF_8)
        if (!entry.startDecided) {
            entry.startDecided = true
            entry.startBound = DashLiveStart.boundFor(xml, entry.startBehind)
            Log.i(TAG, "live start: ${entry.startBound?.let { "${entry.startBehind.toInt()} s behind the newest segment" } ?: "the whole listed window (too little listed to cut)"}")
            // where the picture will begin on the manifest's clock (a player that is asked to start further back is told how far behind it is from this)
            val first = entry.startBound?.let { b -> runCatching { DashLiveStart.firstStart(DashLiveStart.cut(xml, b)) }.getOrNull() } ?: DashLiveStart.firstStart(xml)
            if (first != null) entry.firstKept = first
        }
        val bound = entry.startBound ?: return bytes
        return runCatching { DashLiveStart.cut(xml, bound).toByteArray(Charsets.UTF_8) }.getOrDefault(bytes)
    }

    /** Where the manifest really came from (after redirects) is where its segments are, and its token and cookies go with them */
    private fun followManifest(entry: Entry, r: okhttp3.Response) {
        val finalUrl = PrivateNetworkHttp.requireAllowedHttpUrl(r.request.url)
        entry.cookies.rememberFromResponse(r)
        if (finalUrl.toString().substringBefore('?') != entry.url.substringBefore('?')) {
            val base = dirOf(finalUrl.toString())
            if (entry.baseDir != base) Log.i(TAG, "manifest redirected: segments come from ${base.take(100)}")
            entry.baseDir = base
            entry.tokenQuery = finalUrl.encodedQuery
        }
    }

    /** Reads the manifest again (at most once a second, shared by all waiting requests) */
    private fun refreshManifest(entry: Entry) {
        if (entry.cancelled) return
        synchronized(entry.manifestLock) {
            if (entry.cancelled) return
            if (System.currentTimeMillis() - entry.manifestAt < 1000) return
            runCatching {
                val targetUrl = PrivateNetworkHttp.requireAllowedHttpUrl(entry.url)
                val builder = Request.Builder().url(targetUrl)
                for ((k, v) in entry.headers) if (!k.equals("Host", true) && !k.equals("Range", true) && !k.equals("Accept-Encoding", true) && !k.equals("Content-Length", true) && !k.equals("Cookie", true)) com.lagradost.desktop.net.RawHeaders.set(builder, k, v)
                entry.cookies.cookieFor(targetUrl, entry.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value)?.let { com.lagradost.desktop.net.RawHeaders.set(builder, "Cookie", it) }
                if (entry.headers.keys.none { it.equals("User-Agent", true) }) builder.header("User-Agent", com.lagradost.cloudstream3.USER_AGENT)
                builder.cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
                val call = entry.httpClient.newCall(builder.build())
                entry.activeCalls.add(call)
                try {
                    if (entry.cancelled) {
                        call.cancel()
                        return
                    }
                    call.execute().use { r ->
                        if (r.isSuccessful) {
                            followManifest(entry, r)
                            val normalized = normalize(entry, r.body.bytes())
                            learn(entry, normalized, r.header("Date"))
                            entry.cachedManifestBytes = normalized
                            entry.cachedManifestType = r.header("Content-Type")
                            entry.cachedManifestSeq++
                        } else entry.manifestAt = System.currentTimeMillis()
                    }
                } finally {
                    entry.activeCalls.remove(call)
                }
            }.onFailure { entry.manifestAt = System.currentTimeMillis() }
        }
    }

    /** Proactively refreshes a live manifest in the background so ffmpeg's periodic MPD reloads answer from memory instead of blocking playback on slow origins. */
    private fun maybeRefreshManifestAsync(entry: Entry) {
        if (!entry.live || entry.cancelled) return
        if (System.currentTimeMillis() - entry.manifestAt < MANIFEST_BG_REFRESH_MS) return
        if (!entry.manifestRefreshInFlight.compareAndSet(false, true)) return
        try {
            aheadPool.execute {
                try {
                    refreshManifest(entry)
                } finally {
                    entry.manifestRefreshInFlight.set(false)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            entry.manifestRefreshInFlight.set(false)
        }
    }

    private fun sendManifest(ex: HttpExchange, entry: Entry, bytes: ByteArray, contentType: String?) {
        val trace = System.getProperty("cloudstream.dashtrace") != null
        var toPlayer = if (entry.live) startInsideWindow(entry, capQuality(entry, bytes)) else bytes
        // a live list without its content (owner's log: the player refused 40 of them in a minute, "missing Period node", while the
        // channel stood still): said once a minute with where the content was lost, and the list as the site sent it goes out
        // when it was the app's own trimming that lost it
        if (entry.live && !hasPeriod(toPlayer)) {
            val fromSite = hasPeriod(bytes)
            val now = System.currentTimeMillis()
            if (now - entry.emptyListLogAt > 60_000) {
                entry.emptyListLogAt = now
                Log.w(TAG, "live manifest without a Period (${bytes.size} bytes from the site, ${toPlayer.size} to the player): ${if (fromSite) "lost in the app's trimming, sent as the site gave it" else "the site sent it so"}")
            }
            if (fromSite) toPlayer = bytes
        }
        if (trace) Log.i(TAG, "TRACE manifest answered ${bytes.size} bytes, sent ${toPlayer.size}")
        ex.responseHeaders.add("Content-Type", contentType ?: "application/dash+xml")
        ex.sendResponseHeaders(200, toPlayer.size.toLong())
        if (!ex.requestMethod.equals("HEAD", true)) ex.responseBody.write(toPlayer)
    }

    /**
     * The player asks for live segments from its own idea of the clock, often before the CDN has them. Asking the CDN then is
     * worse than waiting: the 404 is cached at the edge for seconds and ffmpeg skips the segment, later jumping back to it. The
     * request is held until the manifest lists the segment (or the template's clock says it exists), up to a few segment lengths.
     */
    private fun waitForListing(entry: Entry, trackId: String, value: Long, address: String) {
        fun track() = entry.timeline?.tracks?.firstOrNull { it.id == trackId }
        val first = track() ?: return
        if (value <= first.newest(entry.serverNow())) return
        val started = System.currentTimeMillis()
        val deadline = started + (3 * first.segmentMs + 4000).coerceIn(6000, 12_000)
        while (!entry.cancelled && System.currentTimeMillis() < deadline) {
            refreshManifest(entry)
            val t = track() ?: return
            if (entry.cancelled || value <= t.newest(entry.serverNow())) break
            var slept = 0L
            while (!entry.cancelled && slept < 250) {
                Thread.sleep(50)
                slept += 50
            }
        }
        if (entry.waits++ % 50 == 0) Log.i(TAG, "live segment held until listed (${entry.waits}): ${System.currentTimeMillis() - started} ms for ${address.takeLast(60)}")
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    private val client by lazy {
        val base = com.lagradost.cloudstream3.app.baseClient
        PrivateNetworkHttp.guard(
            base.newBuilder().callTimeout(0, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS),
            base.dns,
        ).build()
    }
    private val freshClient by lazy {
        client.newBuilder().connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS)).protocols(listOf(okhttp3.Protocol.HTTP_1_1)).build()
    }

    @Volatile
    private var serverPool: java.util.concurrent.ThreadPoolExecutor? = null

    /** Applies [policy] thread-pool limits and evicts excess prefetched segments on active entries. */
    internal fun syncResourceBudget(policy: PlaybackResourceBudget.Policy = PlaybackResourceBudget.current()) {
        val dash = policy.dash
        serverPool?.let { com.lagradost.desktop.runtime.BoundedExecutors.resize(it, dash.serverThreads) }
        aheadPoolRef?.let { com.lagradost.desktop.runtime.BoundedExecutors.resize(it, dash.aheadThreads) }
        for ((_, entry) in entries) {
            entry.evictAhead()
        }
    }

    internal fun poolMaxSizes(): Map<String, Int> = buildMap {
        serverPool?.let { put("DashProxy", it.maximumPoolSize) }
        aheadPoolRef?.let { put("DashAhead", it.maximumPoolSize) }
    }

    /** Starts the local server ahead of the first video (the warm-up after the start): the first video started it on the UI thread */
    fun warmUp() {
        server
        aheadPool
        syncResourceBudget()
    }

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32).apply {
            val exec = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
                maxThreads = PlaybackResourceBudget.current().dash.serverThreads,
                name = "DashProxy",
                queueCapacity = 128,
            )
            serverPool = exec
            executor = exec
            createContext("/d") { ex -> runCatching { handle(ex) }.onFailure { Log.w(TAG, "request failed: ${it.message}") }; ex.close() }
            start()
            com.lagradost.desktop.net.NetProxy.allowLocalPort(address.port)
        }
    }

    private fun entryOf(address: String?): Entry? = address?.substringAfter("/d/", "")?.substringBefore("/")?.let { entries[it] }

    internal fun aheadCachedBytes(address: String?): Long = entryOf(address)?.let { synchronized(it.aheadLock) { it.aheadBytes } } ?: 0L

    internal fun aheadCachedCount(address: String?): Int = entryOf(address)?.let { synchronized(it.aheadLock) { it.ahead.size } } ?: 0

    /** The video bandwidths of the manifest of a [wrap] address, lowest first (empty before it was read) */
    fun ladder(address: String?): List<Long> = entryOf(address)?.ladder.orEmpty()

    /** The cap of a [wrap] address (0: none) */
    fun maxBandwidth(address: String?): Long = entryOf(address)?.maxBandwidth ?: 0L

    /** The video qualities of a live manifest that was given to the player with one of them, and the bandwidth of that one; null when it got them all */
    fun liveQualities(address: String?): Pair<List<DashQuality.Rep>, Long>? = entryOf(address)?.takeIf { it.given > 0L && it.reps.size > 1 }?.let { it.reps to it.given }

    /** Whether a [wrap] address plays a live (dynamic) manifest */
    fun isLive(address: String): Boolean = address.substringAfter("/d/", "").substringBefore("/").let { entries[it]?.live == true }

    /** The newest picture of the live channel behind a [wrap] address now, on the manifest's clock (s), null while unknown */
    fun edgeSeconds(address: String): Double? = entryOf(address)?.edgeNow()

    /** The start (s on the manifest's clock) of the first picture the player was given for a [wrap] address, null when the manifest could not be read that way */
    fun firstKeptSeconds(address: String): Double? = entryOf(address)?.firstKept?.takeIf { !it.isNaN() }

    /** How many seconds the live manifest behind a [wrap] address lists (what the channel keeps), 0 while unknown */
    fun windowSeconds(address: String): Double = address.substringAfter("/d/", "").substringBefore("/").let { entries[it]?.listedSeconds ?: 0.0 }

    /** Cancels any active upstream requests and waiting loops for [address] (a [wrap] address or URL) */
    fun cancel(address: String?) {
        if (address == null) return
        val id = address.substringAfter("/d/", "").substringBefore("/")
        entries.remove(id)?.cancel()
    }

    /** Cancels all active proxy entries */
    fun cancelAll() {
        for ((_, entry) in entries) {
            entry.cancel()
        }
        entries.clear()
    }

    /** Address to give the player instead of [url] (the manifest); segments are asked for next to it */
    fun wrap(
        url: String,
        headers: Map<String, String>,
        maxBandwidth: Long = 0L,
        startBehindSeconds: Double = 0.0,
        exactBandwidth: Long = 0L,
        interceptor: okhttp3.Interceptor? = null,
        clearKeys: Map<String, String> = emptyMap(),
    ): String {
        require(PrivateNetworkHttp.isAllowedHttpUrl(url)) { "Blocked private-network URL" }
        syncResourceBudget()
        if (entries.size > 50) entries.clear()
        val id = PrivateNetworkHttp.newSessionId()
        val name = url.substringBefore('?').substringAfterLast('/').replace(SAFE_NAME_CHARS, "_").takeLast(80).ifEmpty { "manifest.mpd" }
        val keyMap = buildMap<String, ByteArray> {
            for ((kid, keyHex) in clearKeys) {
                val keyBytes = CencDecryptor.hexToBytes(keyHex) ?: continue
                val normKid = if (kid.isBlank()) "" else kid.trim().replace("-", "").lowercase()
                put(normKid, keyBytes)
            }
        }
        entries[id] = Entry(id, url, headers, name, interceptor, keyMap).also {
            it.maxBandwidth = maxBandwidth
            it.exactBandwidth = exactBandwidth
            // a live channel opened at a given distance behind its live edge (the player's seek past its memory, or another source): 0 is the default, 30 s
            if (startBehindSeconds > 0.0) it.startBehind = startBehindSeconds
        }
        return "http://127.0.0.1:${server.address.port}/d/$id/$name"
    }

    private inline fun <T> upstream(entry: Entry, url: String, ex: HttpExchange, fresh: Boolean, forwardRange: Boolean = true, block: (okhttp3.Response) -> T): T {
        if (entry.cancelled) throw IOException("cancelled")
        val targetUrl = PrivateNetworkHttp.requireAllowedHttpUrl(url)
        val builder = Request.Builder().url(targetUrl)
        var userAgent = false
        for ((k, v) in entry.headers) {
            if (k.equals("Host", true) || k.equals("Content-Length", true) || k.equals("Connection", true) || k.equals("Accept-Encoding", true) || k.equals("Range", true) || k.equals("Cookie", true)) continue
            if (k.equals("User-Agent", true)) userAgent = true
            com.lagradost.desktop.net.RawHeaders.set(builder, k, v)
        }
        entry.cookies.cookieFor(targetUrl, entry.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value)?.let { com.lagradost.desktop.net.RawHeaders.set(builder, "Cookie", it) }
        if (!userAgent) builder.header("User-Agent", com.lagradost.cloudstream3.USER_AGENT)
        if (forwardRange) ex.requestHeaders.getFirst("Range")?.let { builder.header("Range", it) }
        if (fresh) builder.header("Connection", "close")
        if (ex.requestMethod.equals("HEAD", true)) builder.head()
        val call = (if (fresh) entry.freshHttpClient else entry.httpClient).newCall(builder.build())
        entry.activeCalls.add(call)
        try {
            if (entry.cancelled) {
                call.cancel()
                throw IOException("cancelled")
            }
            val response = call.execute()
            return response.use { r ->
                if (entry.cancelled) {
                    call.cancel()
                    throw IOException("cancelled")
                }
                block(r)
            }
        } finally {
            entry.activeCalls.remove(call)
        }
    }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.rawPath.removePrefix("/d/")
        val entry = entries[path.substringBefore('/')]
        if (!PrivateNetworkHttp.validateLoopbackRequest(ex, PrivateNetworkHttp.sessionOrigin(entry?.headers), PrivateNetworkHttp.sessionAllowsCrossSiteSecFetch(entry?.headers))) return
        if (entry == null) { ex.sendResponseHeaders(404, -1); return }
        if (entry.cancelled) {
            ex.sendResponseHeaders(503, -1)
            return
        }
        val asked = path.substringAfter('/', "")
        val isManifest = asked == entry.name
        // a segment under one of the absolute BaseURLs the manifest named ("b0/..." or "b0"), see normalize
        val routedMatch = if (isManifest) null else ROUTED.matchEntire(asked)
        val routed = routedMatch?.let { m ->
            entry.bases.getOrNull(m.groupValues[1].toInt())?.let { it to m.groupValues[2] }
        }
        val routedPrefix = if (routed != null) "b${routedMatch.groupValues[1]}/" else null
        val rest = routed?.second ?: asked
        // a manifest that was reached through a redirect with a token in its address: the segments get the token too (as a cookie it is sent by itself)
        val serverRest = entry.serverPath(rest)
        val url = if (isManifest) entry.url else resolveSegmentUrl(entry, routed?.first, serverRest, ex.requestURI.rawQuery)
        if (!PrivateNetworkHttp.isAllowedHttpUrl(url)) {
            ex.sendResponseHeaders(403, -1)
            return
        }
        // Serve an already background-refreshed live manifest immediately when it is newer than what the player last received
        if (isManifest && entry.live) {
            val cached = entry.cachedManifestBytes
            val seq = entry.cachedManifestSeq
            if (cached != null && seq > entry.servedManifestSeq && System.currentTimeMillis() - entry.manifestAt < MANIFEST_CACHE_MAX_AGE_MS) {
                entry.servedManifestSeq = seq
                sendManifest(ex, entry, cached, entry.cachedManifestType)
                return
            }
        }
        // the segment's place in the live manifest: which stream, which number (or time)
        val matched = if (!isManifest && entry.live) entry.timeline?.match(rest + (ex.requestURI.rawQuery?.let { "?$it" } ?: "")) else null
        val trace = System.getProperty("cloudstream.dashtrace") != null
        if (trace && isManifest) Log.i(TAG, "TRACE manifest requested")
        if (trace && !isManifest) Log.i(TAG, "TRACE req${rest.takeLast(48)} range=${ex.requestHeaders.getFirst("Range")} matched=${matched?.let { "${it.first.id}@${it.second} newest=${it.first.newest(entry.serverNow())}" }}")
        if (matched != null) waitForListing(entry, matched.first.id, matched.second, rest + (ex.requestURI.rawQuery?.let { "?$it" } ?: ""))
        if (entry.cancelled) {
            ex.sendResponseHeaders(503, -1)
            return
        }
        // a segment of a live stream that was sent just now is not sent again, see the notes above
        val key = if (matched != null) "track:" + matched.first.id else if (!isManifest && entry.live) rest.replace(TIMED, "$1").takeIf { it != rest } else null
        // The loop happens at the live edge only (the stale list ends there). A repeat of a segment with 3 or more listed after it is the player
        // reading it again on purpose (WILLOW, 30 s behind the edge: 26 refusals in 4 minutes, each one a piece of sound skipped): it is answered.
        val wellBehindEdge = matched != null && matched.first.following(matched.second, 3, entry.serverNow()).size >= 3
        if (key != null && !wellBehindEdge && entry.last[key] == rest && ((entry.sentCount[key] ?: 0) >= 2 || !entry.firstRepeated.add(key))) {
            // A player that asks for the same segment a fourth time in a row is stuck on it, not looping: WILLOW (2026-11-13) was refused ten times in
            // four seconds, then stood still for 40 s until the channel was opened again. It gets the segment then: at worst two seconds of sound once more.
            val inARow = entry.refusedInARow[key]?.takeIf { it.first == rest }?.second?.plus(1) ?: 1
            entry.refusedInARow[key] = rest to inARow
            if (inARow <= 3) {
                if (trace || entry.repeats++ % 25 == 0) Log.i(TAG, "live segment asked for again, refused (${entry.repeats}): ${rest.takeLast(60)}")
                Thread.sleep(250)
                ex.sendResponseHeaders(404, -1)
                return
            }
            entry.refusedInARow.remove(key)
            Log.i(TAG, "live segment asked for $inARow times in a row: answered (the player is stuck on it): ${rest.takeLast(60)}")
        } else if (key != null) {
            entry.refusedInARow.remove(key)
        }
        // the next segments of this stream are fetched while this one is answered; one that was fetched ahead is answered from memory
        // only for a stream the player has read from before: it opens the first segment of every quality (and of every language) and plays one of them,
        // and fetching ahead for the others would take the bandwidth the one that plays needs
        if (matched != null && key != null && entry.last[key] != null) {
            readAhead(entry, matched, rest, ex.requestURI.rawQuery, routed?.first, routedPrefix)
            maybeRefreshManifestAsync(entry)
        }
        if (matched != null && !ex.requestMethod.equals("HEAD", true)) {
            val pending = entry.takeAhead(aheadKey(matched.first, url))
            if (pending != null) {
                val hit = runCatching { pending.get(if (entry.interceptor != null) 60 else 15, TimeUnit.SECONDS) }.getOrNull()
                if (hit != null && !entry.cancelled && serveCached(ex, hit)) {
                    if (trace) Log.i(TAG, "TRACE from memory ${rest.takeLast(30)}")
                    if (key != null) { if (entry.last[key] != rest) entry.sentCount.merge(key, 1, Int::plus); entry.last[key] = rest }
                    return
                }
            }
        }
        var failure: IOException? = null
        var started = false
        // a live segment that is listed but not on this CDN edge yet is waited for (it usually is there within a moment)
        val waitUntil = System.currentTimeMillis() + PUBLISH_WAIT_MS
        var attempt = 0
        while (!entry.cancelled && attempt < RETRIES) {
            attempt++
            try {
                val needsDecrypt = !isManifest && entry.clearKeys.isNotEmpty() && !ex.requestMethod.equals("HEAD", true)
                upstream(entry, url, ex, fresh = attempt > 1, forwardRange = true) { r ->
                    if (entry.cancelled) return@upstream
                    if (r.code == 404 && key != null && System.currentTimeMillis() < waitUntil) {
                        // ffmpeg's answer to a 404 at the live edge is to skip to the next number and later come back to
                        // segments it has played already: the sound jumped back two seconds and the picture slowed down to
                        // meet it again. Holding the request until the segment exists keeps the demuxer in order.
                        attempt--
                        if (entry.waits++ % 50 == 0) Log.i(TAG, "live segment not published yet, waiting (${entry.waits}): ${rest.takeLast(60)}")
                        var slept = 0L
                        while (!entry.cancelled && slept < 400) {
                            Thread.sleep(50)
                            slept += 50
                        }
                        return@upstream
                    }
                    if (trace && !isManifest) Log.i(TAG, "TRACE ans ${r.code} ${rest.takeLast(30)} len=${r.body.contentLength()}")
                    if (r.code !in 200..299) {
                        ex.sendResponseHeaders(r.code, -1)
                        return
                    }
                    entry.cookies.rememberFromResponse(r)
                    val body = r.body
                    if (isManifest) {
                        followManifest(entry, r)
                        val bytes = normalize(entry, body.bytes())
                        if (!entry.live && DYNAMIC_MPD.containsMatchIn(String(bytes, 0, minOf(bytes.size, 4096), Charsets.UTF_8))) {
                            entry.live = true
                            Log.i(TAG, "live manifest: repeated segments are refused")
                        }
                        if (entry.live) {
                            learn(entry, bytes, r.header("Date"))
                            entry.cachedManifestBytes = bytes
                            entry.cachedManifestType = r.header("Content-Type")
                            val seq = ++entry.cachedManifestSeq
                            entry.servedManifestSeq = seq
                        }
                        sendManifest(ex, entry, bytes, r.header("Content-Type"))
                        return
                    }
                    val length = body.contentLength()
                    if (ex.requestMethod.equals("HEAD", true)) {
                        r.header("Content-Type")?.let { ex.responseHeaders.add("Content-Type", it) }
                        r.header("Content-Range")?.let { ex.responseHeaders.add("Content-Range", it) }
                        r.header("Accept-Ranges")?.let { ex.responseHeaders.add("Accept-Ranges", it) }
                        ex.responseHeaders.add("Content-Length", maxOf(length, 0).toString())
                        ex.sendResponseHeaders(r.code, -1)
                        return
                    }
                    if (needsDecrypt) {
                        val rawBytes = readBoundedBytes(body, maxDecryptSegmentBytes)
                        if (rawBytes == null) {
                            Log.w(TAG, "refusing to buffer oversized encrypted segment ($length bytes) for ${rest.takeLast(60)}")
                            ex.sendResponseHeaders(413, -1)
                            return
                        }
                        val decrypted = decryptSegment(entry, asked, rawBytes)
                        started = true
                        val clientRange = ex.requestHeaders.getFirst("Range")
                        if (clientRange != null && r.code == 200) {
                            if (!serveCached(ex, Cached(r.header("Content-Type"), decrypted))) {
                                r.header("Content-Type")?.let { ex.responseHeaders.add("Content-Type", it) }
                                r.header("Accept-Ranges")?.let { ex.responseHeaders.add("Accept-Ranges", it) }
                                ex.sendResponseHeaders(200, decrypted.size.toLong())
                                ex.responseBody.write(decrypted)
                            }
                        } else {
                            r.header("Content-Type")?.let { ex.responseHeaders.add("Content-Type", it) }
                            r.header("Content-Range")?.let { ex.responseHeaders.add("Content-Range", it) }
                            r.header("Accept-Ranges")?.let { ex.responseHeaders.add("Accept-Ranges", it) }
                            ex.sendResponseHeaders(r.code, decrypted.size.toLong())
                            ex.responseBody.write(decrypted)
                        }
                        if (key != null) { if (entry.last[key] != rest) entry.sentCount.merge(key, 1, Int::plus); entry.last[key] = rest }
                        return
                    }
                    r.header("Content-Type")?.let { ex.responseHeaders.add("Content-Type", it) }
                    r.header("Content-Range")?.let { ex.responseHeaders.add("Content-Range", it) }
                    r.header("Accept-Ranges")?.let { ex.responseHeaders.add("Accept-Ranges", it) }
                    started = true
                    ex.sendResponseHeaders(r.code, if (length >= 0) length else 0)
                    val input = body.byteStream()
                    val out = ex.responseBody
                    val buffer = ByteArray(64 * 1024)
                    var sent = 0L
                    while (!entry.cancelled) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        try { out.write(buffer, 0, n) } catch (e: IOException) { return } // the player went away
                        sent += n
                    }
                    if (key != null && (length < 0 || sent == length)) { if (entry.last[key] != rest) entry.sentCount.merge(key, 1, Int::plus); entry.last[key] = rest }
                    return
                }
            } catch (e: PrivateNetworkBlockedException) {
                Log.w(TAG, "blocked private-network target for ${rest.takeLast(60)}: ${e.message}")
                if (!started) runCatching { ex.sendResponseHeaders(403, -1) }
                return
            } catch (e: IOException) {
                failure = e
                Log.w(TAG, "attempt $attempt for ${rest.takeLast(60)}: ${e.javaClass.simpleName} ${e.message}")
                if (started || entry.cancelled) return // the body broke off in the middle or was cancelled
            }
        }
        if (entry.cancelled) return
        // the player sees a failed open, like for a server that is down
        runCatching { ex.sendResponseHeaders(502, -1) }
        Log.w(TAG, "giving up on ${rest.takeLast(60)}: ${failure?.message}")
    }
}
