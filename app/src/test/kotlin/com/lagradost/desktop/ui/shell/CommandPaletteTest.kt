package com.lagradost.desktop.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandPaletteTest {

    @Test
    fun filterCommandsRanksPrefixBeforeSubstringAndSupportsMultiWordQueries() {
        val commands = listOf(
            CommandPalette.CommandEntry("a", "Clear video & image cache", "Actions", "", "storage disk") {},
            CommandPalette.CommandEntry("b", "Advanced player & cache", "Settings", "", "upscaling anime4k") {},
            CommandPalette.CommandEntry("c", "Check for updates", "Actions", "", "version patch") {},
            CommandPalette.CommandEntry("d", "Downloads & Local videos", "Navigate", "", "offline pc") {},
        )

        val emptyQuery = CommandPalette.filterCommands(commands, "   ") { it }
        assertEquals(4, emptyQuery.size)

        val checkMatches = CommandPalette.filterCommands(commands, "check") { it }
        assertEquals(listOf("c"), checkMatches.map { it.id })

        val cacheMatches = CommandPalette.filterCommands(commands, "cache") { it }
        assertEquals(setOf("a", "b"), cacheMatches.map { it.id }.toSet())

        val multiWord = CommandPalette.filterCommands(commands, "clear disk") { it }
        assertEquals(listOf("a"), multiWord.map { it.id })

        val translated = CommandPalette.filterCommands(commands, "تحديثات") { raw ->
            if (raw == "Check for updates") "التحقق من التحديثات" else raw
        }
        assertEquals(listOf("c"), translated.map { it.id })

        val noMatch = CommandPalette.filterCommands(commands, "zzzznotfound") { it }
        assertTrue(noMatch.isEmpty())
    }

    @Test
    fun defaultCommandsHaveUniqueIdsAndNonBlankTitles() {
        val defaults = CommandPalette.defaultCommands()
        assertTrue(defaults.size >= 15)
        assertEquals(defaults.size, defaults.map { it.id }.distinct().size)
        assertTrue(defaults.all { it.title.isNotBlank() && it.category.isNotBlank() })
    }
}
