package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Motion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.skottie.Animation
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/** The flat background colors behind a character */
val avatarBackgrounds = listOf(
    Color(0xFF3D8BFD), // blue
    Color(0xFFE5484D), // red
    Color(0xFFFFC53D), // yellow
    Color(0xFF30C48D), // green
    Color(0xFF8E5BF5), // purple
    Color(0xFFFF8A3D), // orange
    Color(0xFFFF5CA8), // pink
    Color(0xFF19B5C4), // teal
    Color(0xFF5B6478), // slate
    Color(0xFF1B1E2B), // midnight
)

/**
 * Animated profile pictures. The characters of [avatarArt] are drawn by code (`AvatarArt.kt`): sharp at every size, nothing to load, each with an idle
 * loop of its own (blinks, floats, twinkles). The "Scene clips" are short anime / series clips played with Skia's Codec from animated WebP resources in
 * `resources/avatars`.
 */
class AnimatedAvatar(val id: String, val label: String, val group: String, val bg: Int)

/** The groups of the picker, in order */
val animatedAvatarGroups = listOf("Heroes", "Creatures", "Spooky & Space", "Scene clips")

/** [bg] is an index of [avatarBackgrounds]: the disc the picture looks best on */
private val drawnAvatars = listOf(
    AnimatedAvatar("ninja", "Shadow Ninja", "Heroes", 5),
    AnimatedAvatar("samurai", "Ronin", "Heroes", 7),
    AnimatedAvatar("astronaut", "Astronaut", "Heroes", 9),
    AnimatedAvatar("wizard", "Wizard", "Heroes", 6),
    AnimatedAvatar("cyber", "Cyber Runner", "Heroes", 8),
    AnimatedAvatar("pirate", "Pirate", "Heroes", 0),
    AnimatedAvatar("knight", "Knight", "Heroes", 4),
    AnimatedAvatar("hacker", "Hacker", "Heroes", 9),
    AnimatedAvatar("dj", "DJ", "Heroes", 4),
    AnimatedAvatar("vampire", "Vampire", "Heroes", 1),
    AnimatedAvatar("cat", "Tabby Cat", "Creatures", 0),
    AnimatedAvatar("fox", "Fox", "Creatures", 8),
    AnimatedAvatar("panda", "Panda", "Creatures", 3),
    AnimatedAvatar("bunny", "Bunny", "Creatures", 6),
    AnimatedAvatar("penguin", "Penguin", "Creatures", 7),
    AnimatedAvatar("dragon", "Little Dragon", "Creatures", 5),
    AnimatedAvatar("owl", "Owl", "Creatures", 2),
    AnimatedAvatar("frog", "Frog", "Creatures", 4),
    AnimatedAvatar("ghost", "Ghost", "Spooky & Space", 9),
    AnimatedAvatar("alien", "Alien", "Spooky & Space", 4),
    AnimatedAvatar("robot", "Robot", "Spooky & Space", 0),
    AnimatedAvatar("skull", "Skull", "Spooky & Space", 8),
    AnimatedAvatar("oni", "Oni", "Spooky & Space", 9),
    AnimatedAvatar("monster", "Fuzzy Monster", "Spooky & Space", 7),
    AnimatedAvatar("invader", "Pixel Invader", "Spooky & Space", 9),
)

private val clipAvatars = listOf(
    // Anime Legends
    AnimatedAvatar("gojo", "Gojo Satoru", "Anime Legends", 0),
    AnimatedAvatar("sukuna", "Ryomen Sukuna", "Anime Legends", 1),
    AnimatedAvatar("luffy", "Monkey D. Luffy", "Anime Legends", 2),
    AnimatedAvatar("zoro", "Roronoa Zoro", "Anime Legends", 3),
    AnimatedAvatar("levi", "Levi Ackerman", "Anime Legends", 8),
    AnimatedAvatar("eren", "Eren Yeager", "Anime Legends", 1),
    AnimatedAvatar("itachi", "Itachi Uchiha", "Anime Legends", 1),
    AnimatedAvatar("kakashi", "Kakashi Hatake", "Anime Legends", 0),
    AnimatedAvatar("naruto", "Naruto Uzumaki", "Anime Legends", 5),
    AnimatedAvatar("goku", "Son Goku", "Anime Legends", 2),
    AnimatedAvatar("tanjiro", "Tanjiro Kamado", "Anime Legends", 3),
    AnimatedAvatar("nezuko", "Nezuko Kamado", "Anime Legends", 6),
    AnimatedAvatar("denji", "Chainsaw Man", "Anime Legends", 5),
    AnimatedAvatar("killua", "Killua Zoldyck", "Anime Legends", 0),

    // Netflix & Series
    AnimatedAvatar("jinx", "Jinx", "Netflix & Series", 4),
    AnimatedAvatar("vi", "Vi", "Netflix & Series", 6),
    AnimatedAvatar("eleven", "Eleven", "Netflix & Series", 1),
    AnimatedAvatar("steve", "Steve Harrington", "Netflix & Series", 0),
    AnimatedAvatar("david", "David Martinez", "Netflix & Series", 3),
    AnimatedAvatar("lucy", "Lucy", "Netflix & Series", 4),
    AnimatedAvatar("wednesday", "Wednesday Addams", "Netflix & Series", 9),
    AnimatedAvatar("squidguard", "Squid Game Guard", "Netflix & Series", 6),
    AnimatedAvatar("geralt", "Geralt of Rivia", "Netflix & Series", 8),
    AnimatedAvatar("walter", "Walter White", "Netflix & Series", 3),
    AnimatedAvatar("homelander", "Homelander", "Netflix & Series", 0),

    // Movies & Comics
    AnimatedAvatar("spiderman", "Spider-Man", "Movies & Comics", 0),
    AnimatedAvatar("batman", "Batman", "Movies & Comics", 9),
    AnimatedAvatar("joker", "The Joker", "Movies & Comics", 4),
    AnimatedAvatar("deadpool", "Deadpool", "Movies & Comics", 1),
    AnimatedAvatar("ironman", "Iron Man", "Movies & Comics", 5),
    AnimatedAvatar("vader", "Darth Vader", "Movies & Comics", 1),
)

val animatedAvatars: List<AnimatedAvatar> = drawnAvatars + clipAvatars.map { AnimatedAvatar(it.id, it.label, "Scene clips", it.bg) }

fun animatedAvatar(id: String): AnimatedAvatar? = animatedAvatars.firstOrNull { it.id == id }

/** A profile that has made no choice gets one of the drawn characters, by its number (the ninja for the first) */
fun defaultAnimatedAvatar(keyIndex: Int): AnimatedAvatar {
    val picks = listOf("ninja", "astronaut", "cat", "robot", "wizard", "ghost", "alien", "samurai")
    val id = picks[Math.floorMod(keyIndex, picks.size)]
    return animatedAvatar(id) ?: animatedAvatars.first()
}

/** One loaded animation clip */
internal sealed interface Clip {
    val seconds: Float
    val estimatedBytes: Long
    val firstFrameOnly: Boolean
    val isClosed: Boolean
    fun draw(canvas: org.jetbrains.skia.Canvas, size: Float, at: Float, zoom: Float)
    fun close()
}

internal class CodecClip(
    val frames: List<Image>,
    val durationsMs: List<Int>,
    override val seconds: Float,
    override val firstFrameOnly: Boolean = false,
) : Clip {
    override val estimatedBytes: Long = frames.sumOf { it.width.toLong() * it.height.toLong() * 4L }

    private val closeLock = Any()

    @Volatile
    private var closed: Boolean = false

    override val isClosed: Boolean
        get() = closed

    private val frameEnds = IntArray(frames.size).also { ends ->
        var elapsed = 0
        for (i in ends.indices) {
            elapsed += durationsMs.getOrElse(i) { 70 }
            ends[i] = elapsed
        }
    }

    private fun frameAt(at: Float): Image? {
        if (frames.isEmpty()) return null
        if (frames.size == 1) return frames[0]
        val totalMs = (seconds * 1000).toInt().coerceAtLeast(1)
        val currentMs = ((at * 1000).toLong() % totalMs).toInt()
        val end = frameEnds.binarySearch(currentMs + 1)
        val index = if (end >= 0) end else end.inv()
        return frames[index.coerceAtMost(frames.lastIndex)]
    }

    override fun draw(canvas: org.jetbrains.skia.Canvas, size: Float, at: Float, zoom: Float) {
        synchronized(closeLock) {
            if (closed) return
            val frame = frameAt(at) ?: return
            if (frame.isClosed) return
            val inset = size * (1f - zoom) / 2f
            val w = frame.width.toFloat()
            val h = frame.height.toFloat()
            canvas.drawImageRect(
                frame,
                Rect.makeWH(w, h),
                Rect.makeXYWH(inset, inset, size * zoom, size * zoom),
            )
        }
    }

    override fun close() {
        synchronized(closeLock) {
            if (closed) return
            closed = true
            for (frame in frames) {
                runCatching { frame.close() }
            }
        }
    }
}

private class SkottieClip(
    val animation: Animation,
    override val estimatedBytes: Long = DEFAULT_SKOTTIE_ESTIMATED_BYTES,
    override val firstFrameOnly: Boolean = false,
) : Clip {
    override val seconds: Float = animation.duration.coerceAtLeast(0.5f)

    private val closeLock = Any()

    @Volatile
    private var closed: Boolean = false

    override val isClosed: Boolean
        get() = closed

    override fun draw(canvas: org.jetbrains.skia.Canvas, size: Float, at: Float, zoom: Float) {
        synchronized(closeLock) {
            if (closed || animation.isClosed) return
            val inset = size * (1f - zoom) / 2f
            animation.seekFrameTime(at.coerceIn(0f, seconds))
            animation.render(canvas, Rect.makeXYWH(inset, inset, size * zoom, size * zoom))
        }
    }

    override fun close() {
        synchronized(closeLock) {
            if (closed) return
            closed = true
            runCatching { animation.close() }
        }
    }

    companion object {
        const val DEFAULT_SKOTTIE_ESTIMATED_BYTES = 16L * 1024L
    }
}

internal object Clips {
    private const val LOW_END_CACHE_MAX_BYTES = 4L * 1024L * 1024L
    private const val DEFAULT_CACHE_MAX_BYTES = 16L * 1024L * 1024L

    private data class DecodeKey(val id: String, val firstFrameOnly: Boolean)

    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, Clip>(32, 0.75f, true)
    private val missing = HashSet<String>()
    private var cachedBytes: Long = 0L
    private val pinCounts = IdentityHashMap<Clip, Int>()
    private val pendingClose = Collections.newSetFromMap(IdentityHashMap<Clip, Boolean>())
    private val inFlight = ConcurrentHashMap<DecodeKey, Deferred<Clip?>>()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val decodeDispatcher = Dispatchers.Default.limitedParallelism(2)
    private val loadScope = CoroutineScope(SupervisorJob() + decodeDispatcher)

    @Volatile
    internal var onDecodeForTest: ((String) -> Unit)? = null

    @Volatile
    internal var maxCacheBytesForTest: Long? = null

    internal fun maxCacheBytes(): Long =
        maxCacheBytesForTest ?: if (Appearance.light) LOW_END_CACHE_MAX_BYTES else DEFAULT_CACHE_MAX_BYTES

    internal fun cachedBytesForTest(): Long = synchronized(cacheLock) { cachedBytes }

    internal fun cachedCountForTest(): Int = synchronized(cacheLock) { cache.size }

    private fun Clip.satisfies(firstFrameOnly: Boolean): Boolean =
        firstFrameOnly || !this.firstFrameOnly

    fun cached(id: String, firstFrameOnly: Boolean = false): Clip? = synchronized(cacheLock) {
        val clip = cache[id] ?: return null
        if (!clip.satisfies(firstFrameOnly)) return null
        clip
    }

    internal fun isLoaded(id: String, firstFrameOnly: Boolean = false): Boolean = synchronized(cacheLock) {
        if (missing.contains(id)) return true
        val clip = cache[id] ?: return false
        clip.satisfies(firstFrameOnly)
    }

    /** The clip with this id, loaded the first time it is asked for */
    fun get(id: String, firstFrameOnly: Boolean = false): Clip? {
        synchronized(cacheLock) {
            if (missing.contains(id)) return null
            val existing = cache[id]
            if (existing != null && existing.satisfies(firstFrameOnly)) return existing
        }
        return decodeAndCache(id, firstFrameOnly)
    }

    suspend fun loadAsync(id: String, firstFrameOnly: Boolean = false): Clip? {
        synchronized(cacheLock) {
            if (missing.contains(id)) return null
            val existing = cache[id]
            if (existing != null && existing.satisfies(firstFrameOnly)) return existing
        }
        val key = DecodeKey(id, firstFrameOnly)
        val deferred = inFlight.computeIfAbsent(key) {
            loadScope.async(start = CoroutineStart.LAZY) {
                decodeAndCache(id, firstFrameOnly)
            }.also { d ->
                d.invokeOnCompletion { inFlight.remove(key, d) }
            }
        }
        deferred.start()
        return deferred.await()
    }

    internal fun pin(clip: Clip): Boolean = synchronized(cacheLock) {
        if (clip.isClosed) return false
        pinCounts[clip] = (pinCounts[clip] ?: 0) + 1
        true
    }

    internal fun unpin(clip: Clip) {
        val toClose = ArrayList<Clip>()
        synchronized(cacheLock) {
            val count = pinCounts[clip] ?: return
            if (count > 1) {
                pinCounts[clip] = count - 1
                return
            }
            pinCounts.remove(clip)
            if (pendingClose.remove(clip)) {
                toClose.add(clip)
            }
            evictIfNeededLocked(toClose, protectedClip = null)
        }
        for (c in toClose) {
            c.close()
        }
    }

    private fun evictIfNeededLocked(toClose: MutableList<Clip>, protectedClip: Clip?) {
        val limit = maxCacheBytes()
        if (cachedBytes <= limit) return
        val it = cache.entries.iterator()
        while (cachedBytes > limit && it.hasNext()) {
            val entry = it.next()
            val clip = entry.value
            if (clip === protectedClip) continue
            if ((pinCounts[clip] ?: 0) > 0) continue
            it.remove()
            cachedBytes = (cachedBytes - clip.estimatedBytes).coerceAtLeast(0L)
            pendingClose.remove(clip)
            toClose.add(clip)
        }
    }

    /** Releases all unpinned off-heap Skia avatar clips (called by DesktopMemoryTrim when minimized or entering playback). */
    fun trimUnpinned() {
        val toClose = ArrayList<Clip>()
        synchronized(cacheLock) {
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                val clip = it.next().value
                if ((pinCounts[clip] ?: 0) > 0) continue
                it.remove()
                cachedBytes = (cachedBytes - clip.estimatedBytes).coerceAtLeast(0L)
                pendingClose.remove(clip)
                toClose.add(clip)
            }
        }
        for (clip in toClose) runCatching { clip.close() }
    }

    private fun decodeAndCache(id: String, firstFrameOnly: Boolean = false): Clip? {
        synchronized(cacheLock) {
            if (missing.contains(id)) return null
            val existing = cache[id]
            if (existing != null && existing.satisfies(firstFrameOnly)) return existing
        }
        onDecodeForTest?.invoke(id)
        val decoded: Clip? = runCatching {
            val cl = Clips::class.java.classLoader
            val webpStream = cl.getResourceAsStream("avatars/$id.webp")
                ?: cl.getResourceAsStream("avatars/$id.gif")
            if (webpStream != null) {
                val bytes = webpStream.use { it.readBytes() }
                Data.makeFromBytes(bytes).use { data ->
                    Codec.makeFromData(data).use { codec ->
                        val totalFrames = codec.frameCount.coerceAtLeast(1)
                        val count = if (firstFrameOnly) 1 else totalFrames
                        val frames = ArrayList<Image>(count)
                        val durations = ArrayList<Int>(count)
                        var totalMs = 0
                        try {
                            for (i in 0 until count) {
                                val bmp = Bitmap()
                                try {
                                    bmp.allocPixels(codec.imageInfo)
                                    codec.readPixels(bmp, i)
                                    bmp.setImmutable()
                                    val img = Image.makeFromBitmap(bmp)
                                    frames.add(img)
                                } finally {
                                    bmp.close()
                                }
                                val dur = if (count > 1) codec.getFrameInfo(i).duration.coerceAtLeast(30) else 1000
                                durations.add(dur)
                                totalMs += dur
                            }
                        } catch (t: Throwable) {
                            for (frame in frames) {
                                runCatching { frame.close() }
                            }
                            throw t
                        }
                        CodecClip(
                            frames = frames,
                            durationsMs = durations,
                            seconds = (totalMs / 1000f).coerceAtLeast(0.5f),
                            firstFrameOnly = firstFrameOnly && totalFrames > 1,
                        )
                    }
                }
            } else {
                val jsonStream = cl.getResourceAsStream("avatars/$id.json")
                if (jsonStream != null) {
                    val raw = jsonStream.use { it.readBytes() }
                    val text = String(raw, Charsets.UTF_8)
                    val estimated = raw.size.toLong().coerceAtLeast(SkottieClip.DEFAULT_SKOTTIE_ESTIMATED_BYTES)
                    SkottieClip(Animation.makeFromString(text), estimatedBytes = estimated)
                } else {
                    null
                }
            }
        }.getOrNull()

        val toClose = ArrayList<Clip>()
        val result: Clip? = synchronized(cacheLock) {
            if (decoded == null) {
                if (!cache.containsKey(id)) {
                    missing.add(id)
                }
                cache[id]?.takeIf { it.satisfies(firstFrameOnly) }
            } else {
                val existing = cache[id]
                if (existing != null && existing.satisfies(firstFrameOnly)) {
                    toClose.add(decoded)
                    existing
                } else {
                    if (existing != null) {
                        cachedBytes = (cachedBytes - existing.estimatedBytes).coerceAtLeast(0L)
                        if ((pinCounts[existing] ?: 0) == 0) {
                            pendingClose.remove(existing)
                            toClose.add(existing)
                        } else {
                            pendingClose.add(existing)
                        }
                    }
                    missing.remove(id)
                    cache[id] = decoded
                    cachedBytes += decoded.estimatedBytes
                    evictIfNeededLocked(toClose, protectedClip = decoded)
                    decoded
                }
            }
        }
        for (c in toClose) {
            c.close()
        }
        return result
    }

    internal fun clearCacheForTest() {
        val toClose = ArrayList<Clip>()
        synchronized(cacheLock) {
            for (clip in cache.values) {
                if ((pinCounts[clip] ?: 0) == 0) {
                    pendingClose.remove(clip)
                    toClose.add(clip)
                } else {
                    pendingClose.add(clip)
                }
            }
            cache.clear()
            missing.clear()
            cachedBytes = 0L
        }
        inFlight.clear()
        for (c in toClose) {
            c.close()
        }
    }
}

/** One cycle for occasional animations, continuous playback for editor previews. */
internal suspend fun playAvatarFrames(
    seconds: Float,
    playing: Boolean,
    durations: List<Int>?,
    idle: () -> Boolean,
    pause: suspend (Long) -> Unit = { delay(it) },
    draw: (Float) -> Unit,
) {
    if (seconds <= 0f || (durations != null && durations.size < 2)) return
    if (durations != null) {
        do {
            var elapsed = 0
            for (duration in durations) {
                while (idle()) pause(2_000)
                draw(elapsed / 1000f)
                pause(duration.toLong().coerceAtLeast(33L))
                elapsed += duration
            }
        } while (playing)
    } else {
        var start = System.nanoTime()
        while (true) {
            if (idle()) {
                val pausedAt = System.nanoTime()
                do { pause(2_000) } while (idle())
                start += System.nanoTime() - pausedAt
            }
            val elapsed = (System.nanoTime() - start) / 1e9f
            if (!playing && elapsed >= seconds) return
            draw(elapsed % seconds)
            pause(33)
        }
    }
}

/**
 * Where an animated picture is in its animation, seconds (0 = at rest, the first frame). With [playing] it loops for as long as it is true.
 * Otherwise it plays smoothly every while, and only while the window has focus and motion is on:
 * 3 seconds every 8 to 15, at 30 frames a second.
 */
@Composable
private fun rememberClipTime(
    seconds: Float?,
    animated: Boolean,
    playing: Boolean,
    seed: Int,
    frameDurationsMs: List<Int>? = null,
): State<Float> {
    val time = remember { mutableFloatStateOf(0f) }
    val policy = com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current
    val active = if (playing) policy.timersActive else policy.continuousAnimationsActive
    val allowed = seconds != null && active && Appearance.motion != Motion.Off && Appearance.profilesMove && (animated || playing)
    LaunchedEffect(allowed, playing, seconds, frameDurationsMs, policy) {
        time.floatValue = 0f
        val len = seconds ?: return@LaunchedEffect
        if (!allowed || len <= 0f || (frameDurationsMs != null && frameDurationsMs.size < 2)) return@LaunchedEffect
        val rnd = java.util.Random(seed * 7919L + System.nanoTime())
        if (!playing) delay(1200L + rnd.nextInt(4000))
        val since = System.currentTimeMillis()
        val idle = { policy.isUserIdle(since) }
        do {
            playAvatarFrames(len, playing, frameDurationsMs, idle) { time.floatValue = it }
            if (!playing) {
                time.floatValue = 0f
                delay(8_000L + rnd.nextInt(8_000))
            }
        } while (!playing)
    }
    return time
}

/** The picture of [id] on its disc [background], filling its box; [size] is the box's side */
@Composable
fun AnimatedAvatarView(id: String, size: Dp, background: Color, modifier: Modifier = Modifier, animated: Boolean = true, playing: Boolean = false, seed: Int = id.hashCode()) {
    val art = remember(id) { avatarArt[id] }
    val firstFrameOnly = !(Appearance.profilesMove && Appearance.motion != Motion.Off && (animated || playing))
    var clip by remember(id, art) { mutableStateOf(if (art != null) null else Clips.cached(id, firstFrameOnly)) }
    LaunchedEffect(id, art, firstFrameOnly) {
        if (art != null) {
            clip = null
            return@LaunchedEffect
        }
        val current = clip
        val needsLoad = current == null || current.isClosed || (!firstFrameOnly && current.firstFrameOnly)
        if (needsLoad) {
            val cached = Clips.cached(id, firstFrameOnly)
            clip = cached ?: if (!Clips.isLoaded(id, firstFrameOnly)) Clips.loadAsync(id, firstFrameOnly) else null
        }
    }
    DisposableEffect(clip) {
        val pinned = clip
        if (pinned != null) {
            Clips.pin(pinned)
        }
        onDispose {
            if (pinned != null) {
                Clips.unpin(pinned)
            }
        }
    }
    val frameDurations = (clip as? CodecClip)?.durationsMs
    val time = rememberClipTime(if (art != null) ART_LOOP else clip?.seconds, animated, playing, seed, frameDurations)
    Canvas(modifier.size(size)) {
        drawRect(background)
        if (art != null) { drawAvatarArt(art, time.value); return@Canvas }
        val c = clip ?: return@Canvas
        drawIntoCanvas { canvas ->
            val px = this.size.minDimension
            c.draw(canvas.nativeCanvas, px, time.value, 1.0f)
        }
    }
}
