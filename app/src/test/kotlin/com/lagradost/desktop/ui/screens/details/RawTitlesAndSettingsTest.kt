package com.lagradost.desktop.ui.screens.details

import android.app.Application
import com.lagradost.desktop.i18n.Tr
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class RawTitlesAndSettingsTest {
    private var savedDataDir: File? = null
    private var tempDataDir: File? = null
    private val savedShowRaw = Appearance.showRawTitles
    private val savedAutoPlay = Appearance.autoPlayTrailers

    @BeforeTest
    fun setUp() {
        savedDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("raw-titles-test").toFile().also {
            AndroidRuntime.init(it)
            AndroidRuntime.startApplication(Application())
        }
    }

    @AfterTest
    fun tearDown() {
        Appearance.showRawTitles = savedShowRaw
        Appearance.autoPlayTrailers = savedAutoPlay
        savedDataDir?.let { AndroidRuntime.init(it) }
        tempDataDir?.deleteRecursively()
        tempDataDir = null
    }

    @Test
    fun rawSiteTitleSubtitleAvoidsDuplicateWhenShowRawTitlesIsEnabled() {
        // Default mode (logo shown): shows pageTitle under logo
        assertEquals(
            "Dune: Part Two",
            rawSiteTitleSubtitle("Dune: Part Two", "Dune: Part Two", "https://img/logo.png", showRawTitles = false),
        )
        // Raw titles mode (text heading already shows pageTitle): no duplicate subtitle
        assertNull(
            rawSiteTitleSubtitle("Dune: Part Two", "Dune: Part Two", "https://img/logo.png", showRawTitles = true),
        )
        // Distinct card title from extension is still preserved as subtitle in both modes
        assertEquals(
            "Dune Part Two (2024) Hindi Dubbed 1080p",
            rawSiteTitleSubtitle("Dune Part Two (2024) Hindi Dubbed 1080p", "Dune: Part Two", "https://img/logo.png", showRawTitles = true),
        )
        assertEquals(
            "Dune Part Two (2024) Hindi Dubbed 1080p",
            rawSiteTitleSubtitle("Dune Part Two (2024) Hindi Dubbed 1080p", "Dune: Part Two", null, showRawTitles = false),
        )
    }

    @Test
    fun showRawTitlesAndAutoPlayTrailersPersistAndReset() {
        Appearance.showRawTitles = true
        Appearance.autoPlayTrailers = false
        Appearance.save()

        Appearance.showRawTitles = false
        Appearance.autoPlayTrailers = true
        Appearance.load()

        assertTrue(Appearance.showRawTitles)
        assertFalse(Appearance.autoPlayTrailers)

        Appearance.reset()
        assertFalse(Appearance.showRawTitles)
        assertTrue(Appearance.autoPlayTrailers)
    }

    @Test
    fun newStringsHaveTranslationsInAllTenLanguages() {
        val stream = Tr::class.java.classLoader.getResourceAsStream("i18n/strings.tsv")
        assertNotNull(stream, "strings.tsv resource missing")
        val text = stream.use { it.readBytes().toString(Charsets.UTF_8) }
        val languages = listOf("ar", "tr", "es", "hi", "fr", "de", "pt", "ru", "id")
        val keys = listOf(
            "Show raw extension titles",
            "Keep the full extension title text visible on banners, cards and title pages instead of replacing it with a logo.",
            "Header trailer preview",
            "Play a muted trailer preview behind the title page header. Paused in Low-end PC mode or when animations are reduced.",
            "Unmute trailer",
            "Mute trailer",
            "Watch trailer fullscreen",
            "Dubbed",
            "Original",
        )
        for (lang in languages) {
            val catalog = Tr.parseCatalog(lang, text)
            for (k in keys) {
                val translated = catalog.exact[k]
                assertNotNull(translated, "Missing '$k' translation for '$lang'")
                assertTrue(translated.isNotBlank(), "Blank '$k' translation for '$lang'")
            }
        }
    }
}
