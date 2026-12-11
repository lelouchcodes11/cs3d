@file:JvmName("AndroidImageBitmap_androidKt")

package androidx.compose.ui.graphics

import android.graphics.Bitmap

/** Android Compose shim converting android.graphics.Bitmap to Compose ImageBitmap via its Skia backing. */
fun Bitmap.asImageBitmap(): ImageBitmap = skia.asComposeImageBitmap()

/** Android Compose shim converting Compose ImageBitmap to android.graphics.Bitmap via its Skia backing. */
fun ImageBitmap.asAndroidBitmap(): Bitmap = Bitmap.fromSkia(asSkiaBitmap())
