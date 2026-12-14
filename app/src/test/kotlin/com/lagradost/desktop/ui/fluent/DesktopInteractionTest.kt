package com.lagradost.desktop.ui.fluent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.TvType
import com.lagradost.desktop.i18n.Tr
import com.lagradost.desktop.ui.screens.player.GlassButton
import com.lagradost.desktop.ui.screens.search.SearchField
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopInteractionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun squareMovieArtFillsTheCardButLogosAndBannersStayWhole() {
        val portrait = 2f / 3f
        assertFalse(fitPoster(TvType.Movie, 1f, portrait))
        assertFalse(fitPoster(TvType.TvSeries, 1f, portrait))
        assertTrue(fitPoster(TvType.Live, 1f, portrait))
        assertTrue(fitPoster(null, 1f, portrait))
        assertTrue(fitPoster(TvType.Movie, 1.78f, portrait))
        assertFalse(fitPoster(TvType.Movie, portrait, portrait))
    }

    @Test
    fun narrowPosterKeepsLanguageAndQualityClearOfTheRating() {
        compose.setContent {
            FluentTheme {
                Box(Modifier.width(152.dp)) { PosterBadges("BluRay", "SUB · DUB", "★ 8.7") }
            }
        }
        val quality = compose.onNodeWithText("BluRay").getUnclippedBoundsInRoot()
        val audio = compose.onNodeWithText("SUB · DUB").getUnclippedBoundsInRoot()
        val rating = compose.onNodeWithText("★ 8.7").getUnclippedBoundsInRoot()
        assertTrue(quality.right < rating.left)
        assertTrue(audio.top > quality.bottom)
        assertTrue(audio.right < rating.left)
    }

    @Test
    fun clearingSearchReturnsFocusAndRemovesBothActions() {
        val focus = FocusRequester()
        var submitted = ""
        compose.setContent {
            FluentTheme {
                var query by remember { mutableStateOf("") }
                Box(Modifier.width(360.dp)) { SearchField(query, { query = it }, focus) { submitted = it } }
            }
        }
        val field = compose.onNode(hasSetTextAction())
        val submit = compose.onNodeWithText(Tr.t("Search"))
        val clear = compose.onNodeWithContentDescription(Tr.t("Clear"))
        submit.assertDoesNotExist()
        clear.assertDoesNotExist()
        field.performTextInput("old query")
        field.performKeyInput { pressKey(Key.Escape) }
        field.assertIsFocused()
        clear.assertDoesNotExist()
        assertEquals("", submitted)
        field.performTextInput("   ")
        submit.assertDoesNotExist()
        clear.performClick()
        field.assertIsFocused()
        field.performTextInput("Arcane")
        submit.performClick()
        assertEquals("Arcane", submitted)
        clear.performClick()
        field.assertIsFocused()
        clear.assertDoesNotExist()
        submit.assertDoesNotExist()
    }

    @Test
    fun controlsExposeSelectionAndButtonNames() {
        var clicks = 0
        compose.setContent {
            FluentTheme {
                var checked by remember { mutableStateOf(false) }
                Column {
                    ToggleSwitch(checked, { checked = it }, Modifier.testTag("toggle"))
                    CheckBox(checked, { checked = it }, Modifier.testTag("check"))
                    Chip("Movies", checked, {}, Modifier.testTag("chip"))
                    GlassButton("Full screen (F)", onClick = { clicks++ }) { Icon(Icons.Play) }
                }
            }
        }
        compose.onNodeWithTag("toggle").assertIsOff().performClick()
        compose.onNodeWithTag("chip").assertIsSelected()
        compose.onNodeWithTag("check").assertIsOn().performClick()
        compose.onNodeWithTag("toggle").assertIsOff()
        compose.onNodeWithContentDescription(Tr.t("Full screen (F)")).assertHasClickAction().performClick()
        assertEquals(1, clicks)
    }
}
