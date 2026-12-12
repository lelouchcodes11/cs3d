@file:JvmName("AndroidResourcesDesktopKt")

package androidx.compose.ui.res

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import com.lagradost.desktop.ui.AndroidResourceImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image

/*
 * Android compose resource functions (androidx.compose.ui.res) for the upstream compose screens,
 * backed by the app's Android resources (strings in every language, vector drawables, bitmaps).
 */

@Composable
@ReadOnlyComposable
fun stringResource(id: Int): String {
    return LocalContext.current.resources.getString(id)
}

@Composable
@ReadOnlyComposable
fun stringResource(id: Int, vararg formatArgs: Any): String {
    return LocalContext.current.resources.getString(id, *formatArgs)
}

@Composable
@ReadOnlyComposable
fun pluralStringResource(id: Int, count: Int): String {
    return LocalContext.current.resources.getQuantityString(id, count)
}

@Composable
@ReadOnlyComposable
fun pluralStringResource(id: Int, count: Int, vararg formatArgs: Any): String {
    return LocalContext.current.resources.getQuantityString(id, count, *formatArgs)
}

@Composable
@ReadOnlyComposable
fun stringArrayResource(id: Int): Array<String> {
    return LocalContext.current.resources.getStringArray(id)
}

@Composable
@ReadOnlyComposable
fun integerArrayResource(id: Int): IntArray {
    return LocalContext.current.resources.getIntArray(id)
}

@Composable
@ReadOnlyComposable
fun integerResource(id: Int): Int {
    return LocalContext.current.resources.getInteger(id)
}

@Composable
@ReadOnlyComposable
fun booleanResource(id: Int): Boolean {
    return LocalContext.current.resources.getBoolean(id)
}

@Composable
@ReadOnlyComposable
fun dimensionResource(id: Int): androidx.compose.ui.unit.Dp {
    val px = LocalContext.current.resources.getDimension(id)
    return androidx.compose.ui.unit.Dp(px / LocalContext.current.resources.displayMetrics.density)
}

@Composable
@ReadOnlyComposable
fun colorResource(id: Int): androidx.compose.ui.graphics.Color {
    return androidx.compose.ui.graphics.Color(LocalContext.current.resources.getColor(id, null))
}

private val EmptyImageBitmap by lazy { androidx.compose.ui.graphics.ImageBitmap(1, 1) }

private val EmptyImageVector by lazy {
    ImageVector.Builder(
        defaultWidth = androidx.compose.ui.unit.Dp(24f),
        defaultHeight = androidx.compose.ui.unit.Dp(24f),
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).build()
}

// A page can ask for hundreds of icons at once. Keep parsing off the UI thread and
// leave the rest of the IO pool available to extensions, downloads and playback.
private val drawableDispatcher = Dispatchers.IO.limitedParallelism(2)
private val drawableDensity = Density(1f)

@Composable
private fun drawableResource(id: Int): Any? {
    if (AndroidResourceImages.isCached(id)) return AndroidResourceImages.getCached(id)
    // Reset the placeholder too when a recycled row changes its icon.
    return key(id) {
        val image by produceState<Any?>(initialValue = null) {
            value = withContext(drawableDispatcher) { AndroidResourceImages.load(id, drawableDensity) }
        }
        image
    }
}

@Composable
fun painterResource(id: Int): Painter =
    when (val resolved = drawableResource(id)) {
        is ImageVector -> rememberVectorPainter(resolved)
        is Image -> remember(resolved) { BitmapPainter(resolved.toComposeImageBitmap()) }
        else -> remember { BitmapPainter(EmptyImageBitmap) }
    }

@Composable
fun vectorResource(id: Int): ImageVector = drawableResource(id) as? ImageVector ?: EmptyImageVector
