package com.lagradost.desktop.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.loadImageBitmap
import java.awt.RenderingHints
import java.awt.Window
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO

/** The CloudStream logo for the taskbar, Alt+Tab and the window; the exe itself gets icon.ico from the packaging */
object AppIcon {
    private val SIZES = intArrayOf(16, 20, 24, 32, 40, 48, 64, 128, 256)

    @Volatile
    private var prepared: List<BufferedImage>? = null

    private val logoLock = Any()
    @Volatile
    private var logoFuture: CompletableFuture<ImageBitmap?>? = null

    /** Own identity for the taskbar (not "java"), so the window shows its own icon and groups under it */
    fun setAppId() {
        runCatching { com.sun.jna.platform.win32.Shell32.INSTANCE.SetCurrentProcessExplicitAppUserModelID(com.sun.jna.WString("CloudStream.Desktop")) }
    }

    /**
     * Decodes the splash logo bitmap and scales the window taskbar icons in the background at start;
     * getScaledInstance on the UI thread took 1.7 s while the window opened, and decoding the PNG
     * during first composition stalled StartupReveal.
     */
    fun prepareAsync() {
        val future = synchronized(logoLock) {
            logoFuture ?: CompletableFuture<ImageBitmap?>().also { logoFuture = it }
        }
        if (future.isDone) return
        Thread({
            val bytes = runCatching { readIconBytes() }.getOrNull()
            if (bytes == null) {
                future.complete(null)
                return@Thread
            }
            future.complete(runCatching { decodeBitmap(bytes) }.getOrNull())
            prepared = runCatching { buildFromBytes(bytes) }.getOrNull()
        }, "app-icon").apply { isDaemon = true }.start()
    }

    /** Returns the pre-decoded Compose logo bitmap, waiting on the in-flight async decode or decoding once on demand. */
    fun logoBitmap(): ImageBitmap? {
        val existing = logoFuture
        if (existing != null) return runCatching { existing.get() }.getOrNull()
        val decoded = runCatching {
            val bytes = readIconBytes() ?: return null
            decodeBitmap(bytes)
        }.getOrNull()
        val future = synchronized(logoLock) {
            logoFuture ?: CompletableFuture.completedFuture(decoded).also { logoFuture = it }
        }
        return runCatching { future.get() }.getOrNull()
    }

    private fun readIconBytes(): ByteArray? =
        AppIcon::class.java.classLoader.getResourceAsStream("app-icon.png")?.use { it.readBytes() }

    private fun decodeBitmap(bytes: ByteArray): ImageBitmap =
        ByteArrayInputStream(bytes).use { loadImageBitmap(it) }

    private fun build(): List<BufferedImage>? {
        val bytes = readIconBytes() ?: return null
        return buildFromBytes(bytes)
    }

    private fun buildFromBytes(bytes: ByteArray): List<BufferedImage>? {
        val source = ByteArrayInputStream(bytes).use { ImageIO.read(it) } ?: return null
        return SIZES.map { scale(source, it) }
    }

    /** Halving steps and a final bicubic one: no jagged edges at 16 px, and fast */
    private fun scale(source: BufferedImage, size: Int): BufferedImage {
        var current = source
        while (current.width / 2 >= size) current = draw(current, current.width / 2)
        return draw(current, size)
    }

    private fun draw(source: BufferedImage, size: Int): BufferedImage = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB).also { out ->
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(source, 0, 0, size, size, null)
        g.dispose()
    }

    fun install(window: Window) {
        runCatching {
            val images = prepared ?: build() ?: return
            window.iconImages = images
        }
    }
}
