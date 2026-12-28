package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.i18n.Tr
import com.lagradost.desktop.ui.fluent.FluentTheme
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

class SupportPromptTest {
    @get:Rule val compose = createComposeRule()

    private val links = listOf("Telegram channel", "Discord server", "Donate (India)", "Buy Me a Coffee")

    @Test fun wideNoticeShowsAllActionsAndCanBeClosedFromHeader() {
        var closed = 0
        compose.setContent {
            FluentTheme {
                Box(Modifier.size(572.dp, 450.dp)) { SupportPrompt.NoticeBody { closed++ } }
            }
        }
        for (link in links) compose.onNodeWithText(Tr.t(link)).assertHasClickAction().assertIsDisplayed()
        compose.onNodeWithText("CS3D Web", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription(Tr.t("Close")).performClick()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test fun narrowRtlNoticeCanScrollToEveryLink() {
        compose.setContent {
            FluentTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Box(Modifier.size(312.dp, 260.dp)) { SupportPrompt.NoticeBody {} }
                }
            }
        }
        for (link in links) {
            compose.onNodeWithText(Tr.t(link)).assertHasClickAction().performScrollTo().assertIsDisplayed()
        }
    }
}
