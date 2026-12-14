package com.lagradost.desktop.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.size.Scale
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.desktop.tmdb.Tmdb
import com.lagradost.desktop.tmdb.TmdbInfo
import com.lagradost.desktop.ui.components.rememberImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class HeroArtState(
    private val entries: Map<String, TmdbInfo?>,
    private val tmdbEnabled: Boolean,
) {
    operator fun get(url: String): TmdbInfo? = entries[url]
    fun isPending(url: String): Boolean = tmdbEnabled && !entries.containsKey(url)
}

/** Keep the first slide's artwork when the remaining titles are appended.
 * Fetch optional metadata independently so it cannot delay the provider's images.
 */
@Composable
internal fun rememberHeroArt(
    items: List<LoadResponse>, index: Int, width: Dp, height: Dp, active: Boolean,
): HeroArtState {
    val current = items[index.coerceIn(items.indices)]
    val next = if (active) items.getOrNull((index + 1) % items.size)?.takeIf { it.url != current.url } else null
    val enabled = Tmdb.enabled
    val art = remember(items.first().apiName, items.first().url, enabled) { mutableStateMapOf<String, TmdbInfo?>() }
    if (enabled) {
        for (item in listOfNotNull(current, next)) {
            androidx.compose.runtime.key(item.url) {
                LaunchedEffect(item.url) {
                    if (art.containsKey(item.url)) return@LaunchedEffect
                    val found = try {
                        Tmdb.info(item.name, item.year, item.type.isMovieType(), item.syncData.values)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) { null }
                    ensureActive()
                    art[item.url] = found?.takeIf { Tmdb.sameTitle(item.name, it.title) }
                }
            }
        }
    }
    if (next != null) {
        val own = next.backgroundPosterUrl
        val url = own ?: art[next.url]?.backdrop
        val request = rememberImageRequest(url, next.posterHeaders.takeIf { own != null }, inexact = own != null)
        val density = LocalDensity.current
        val context = LocalPlatformContext.current
        if (request != null) LaunchedEffect(request, width, height, density) {
            // Give the visible image and the first shelf priority. Only warm one
            // actual display-sized backdrop, and cancel it when Home goes away.
            delay(900)
            val sized = with(density) {
                request.newBuilder().size(width.roundToPx().coerceAtLeast(1), height.roundToPx().coerceAtLeast(1))
                    .scale(Scale.FILL).build()
            }
            SingletonImageLoader.get(context).execute(sized)
        }
    }
    return HeroArtState(art, enabled)
}
