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

    private val started = java.util.concurrent.atomic.AtomicBoolean()
    private val appIdFuture = java.util.concurrent.atomic.AtomicReference<CompletableFuture<Unit>?>(null)
    private val logo = CompletableFuture<ImageBitmap?>()
    private val icons = CompletableFuture<List<BufferedImage>?>()

    /** Own identity for the taskbar (not "java"), so the window shows its own icon and groups under it */
    fun setAppId() {
        runCatching { com.sun.jna.platform.win32.Shell32.INSTANCE.SetCurrentProcessExplicitAppUserModelID(com.sun.jna.WString("CloudStream.Desktop")) }
    }

    /** Runs [setAppId] off the main thread so JNA native load overlaps with runtime startup; join before creating the window. */
    fun setAppIdAsync(): CompletableFuture<Unit> {
        appIdFuture.get()?.let { return it }
        val future = CompletableFuture<Unit>()
        if (!appIdFuture.compareAndSet(null, future)) return appIdFuture.get() ?: future
        StartupScheduler.submit(StartupTaskExecutor.Priority.CRITICAL_LEAF, "app-icon-aumid") {
            try {
                setAppId()
            } finally {
                future.complete(Unit)
            }
        }
        return future
    }

    /**
     * Decodes the splash logo bitmap at high priority (needed by first composition in StartupReveal)
     * and defers the 9 bicubic-scaled AWT taskbar icons to NON_CRITICAL, reusing the same PNG bytes.
     */
    fun prepareAsync() {
        if (!started.compareAndSet(false, true)) return
        StartupScheduler.submit(StartupTaskExecutor.Priority.CRITICAL_LEAF, "app-icon-logo") {
            val bytes = runCatching { readIconBytes() }.getOrNull()
            logo.complete(bytes?.let { runCatching { decodeBitmap(it) }.getOrNull() })
            if (bytes == null) {
                icons.complete(null)
            } else {
                StartupScheduler.submit(StartupTaskExecutor.Priority.NON_CRITICAL, "app-icon-taskbar") {
                    icons.complete(runCatching { buildFromBytes(bytes) }.getOrNull())
                }
            }
        }
    }

    /** Splash, caption and navigation share a single decoded bitmap. */
    fun logoBitmap(): ImageBitmap? {
        prepareAsync()
        return runCatching { logo.get() }.getOrNull()
    }

    private fun readIconBytes(): ByteArray? =
        AppIcon::class.java.classLoader.getResourceAsStream("app-icon.png")?.use { it.readBytes() }

    private fun decodeBitmap(bytes: ByteArray): ImageBitmap =
        ByteArrayInputStream(bytes).use { loadImageBitmap(it) }

    private fun buildFromBytes(bytes: ByteArray): List<BufferedImage>? {
        val source = ByteArrayInputStream(bytes).use { ImageIO.read(it) } ?: return null
        // Each smaller size uses the same halving steps. Build those intermediate images only once.
        var current = source
        return SIZES.reversed().map { size ->
            while (current.width / 2 >= size) current = draw(current, current.width / 2)
            draw(current, size)
        }.asReversed()
    }

    private fun draw(source: BufferedImage, size: Int): BufferedImage = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB).also { out ->
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(source, 0, 0, size, size, null)
        g.dispose()
    }

    fun install(window: Window) {
        prepareAsync()
        icons.thenAccept { images ->
            if (images != null) java.awt.EventQueue.invokeLater {
                runCatching { window.iconImages = images }
            }
        }
    }
}
