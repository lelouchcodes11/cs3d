package com.lagradost.desktop.ui

import android.util.Log
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.loadXmlImageVector
import androidx.compose.ui.unit.Density
import com.lagradost.cloudstream3.R
import com.lagradost.desktop.runtime.AndroidRuntime
import org.jetbrains.skia.Image
import org.xml.sax.InputSource
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads app drawables (res/drawable*, res/mipmap*) for compose: vector XML through the compose
 * Android-vector parser, bitmaps through Skia. Theme attributes (?attr/...) in vectors are resolved
 * to the current theme colors first.
 */
object AndroidResourceImages {
    private const val TAG = "AndroidResourceImages"
    private val cache = ConcurrentHashMap<Int, Any>()
    private val MISSING = Any()

    /** Non-blocking cache lookup: returns the cached [ImageVector] or Skia [Image], or null on a cache miss or missing entry. */
    fun getCached(id: Int): Any? = cache[id]?.takeIf { it !== MISSING }

    /** True when [id] has already been resolved (either loaded or confirmed missing). */
    fun isCached(id: Int): Boolean = cache.containsKey(id)

    /** @return an [ImageVector], a Skia [Image] or null */
    fun load(id: Int, density: Density, quiet: Boolean = false): Any? {
        val cached = cache[id]
        if (cached != null) return cached.takeIf { it !== MISSING }
        val result = try {
            loadUncached(id, density)
        } catch (t: Throwable) {
            // the preload tries every drawable of the app, also the library's that no page of this app shows: those are not worth a line in the log
            if (!quiet) Log.w(TAG, "Could not load drawable ${AndroidRuntime.context.resources.getResourceName(id)}: $t")
            null
        }
        cache[id] = result ?: MISSING
        return result
    }

    /**
     * Loads every vector drawable of the app into the cache, on a thread of its own (about 370 files, a second of one core): the first time a page asks
     * for its icons (Settings has some hundred of them, and the search composes all of them at the first key) they are there, instead of being parsed one
     * by one inside the frame (the first key typed into the settings search froze the window for half a second).
     */
    fun preloadVectors(density: Density) {
        Thread {
            val started = System.currentTimeMillis()
            var loaded = 0
            runCatching {
                for (field in R.drawable::class.java.fields) {
                    val id = runCatching { field.getInt(null) }.getOrNull() ?: continue
                    if (cache.containsKey(id)) continue
                    load(id, density, quiet = true)
                    loaded++
                }
            }
            Log.i(TAG, "$loaded drawables loaded in the background in ${System.currentTimeMillis() - started} ms")
        }.apply { isDaemon = true; name = "drawable-preload"; priority = Thread.MIN_PRIORITY }.start()
    }

    private fun loadUncached(id: Int, density: Density): Any? {
        val res = AndroidRuntime.context.resources
        val tv = android.util.TypedValue()
        res.getValue(id, tv, true)
        val path = tv.string?.toString() ?: return null
        val stream = res.assets.let { _ -> AndroidResourceImages::class.java.classLoader.getResourceAsStream("android-res/$path") }
            ?: return null
        return stream.use { input ->
            if (path.endsWith(".xml")) {
                val text = resolveAttributes(input.readBytes().decodeToString())
                if (!text.contains("<vector")) return null
                loadXmlImageVector(InputSource(text.reader()), density)
            } else {
                Image.makeFromEncoded(input.readBytes())
            }
        }
    }

    /** Replace ?attr/x and @color/x references that the compose parser can not resolve */
    private fun resolveAttributes(xml: String): String {
        val res = AndroidRuntime.context.resources
        val theme = AndroidRuntime.context.theme
        return Regex("\"(\\?(android:)?(?:attr/)?([A-Za-z0-9_]+)|@color/([A-Za-z0-9_]+)|@android:color/([A-Za-z0-9_]+))\"").replace(xml) { m ->
            val color: Int? = try {
                when {
                    m.groupValues[3].isNotEmpty() -> {
                        // ?android:attr/x is the platform's attribute; ?attr/x the app's (or the platform's when the app has none of that name)
                        val name = m.groupValues[3]
                        val attr = if (m.groupValues[2].isNotEmpty()) res.getIdentifier(name, "attr", "android")
                        else res.getIdentifier(name, "attr", AndroidRuntime.PACKAGE_NAME).takeIf { it != 0 }
                            ?: res.getIdentifier(name, "attr", "android")
                        if (attr == 0) null else {
                            val a = theme.obtainStyledAttributes(intArrayOf(attr))
                            try {
                                if (a.hasValue(0)) a.getColor(0, 0) else null
                            } finally {
                                a.recycle()
                            }
                        }
                    }

                    m.groupValues[4].isNotEmpty() -> res.getColor(
                        res.getIdentifier(m.groupValues[4], "color", AndroidRuntime.PACKAGE_NAME), theme
                    )

                    else -> when (m.groupValues[5]) {
                        "white" -> 0xFFFFFFFF.toInt()
                        "black" -> 0xFF000000.toInt()
                        "transparent" -> 0
                        else -> null
                    }
                }
            } catch (_: Throwable) {
                null
            }
            if (color == null) "\"#FFFFFFFF\"" else "\"#%08X\"".format(color)
        }
    }

    @Suppress("unused")
    private val unusedR = R::class.java
}
