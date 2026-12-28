package com.lagradost.desktop.ui.screens.extensions

import com.lagradost.cloudstream3.plugins.PluginData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionsDuplicateAndSdhTest {

    @Test
    fun duplicateInstalledCountsFlagsSameExtensionAcrossMultipleFiles() {
        val installed = listOf(
            PluginData("SuperStream.cs3", "https://repoA/super.cs3", true, "/plugins/repoA/SuperStream.cs3", 10),
            PluginData("SuperStream.-12345.cs3", "https://repoB/super.cs3", true, "/plugins/repoB/SuperStream.-12345.cs3", 12),
            PluginData("UniqueProvider.cs3", "https://repoA/uniq.cs3", true, "/plugins/repoA/UniqueProvider.cs3", 3),
            // Duplicate record pointing at the exact same file path should not count as a duplicate install
            PluginData("UniqueProvider.cs3", "https://repoA/uniq.cs3", true, "/plugins/repoA/UniqueProvider.cs3", 3),
        )
        val counts = duplicateInstalledCounts(installed)
        assertEquals(mapOf("superstream" to 2), counts)
        assertTrue(duplicateInstalledCounts(emptyList()).isEmpty())
    }
}
