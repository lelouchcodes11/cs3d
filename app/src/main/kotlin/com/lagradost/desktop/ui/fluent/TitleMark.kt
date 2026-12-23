package com.lagradost.desktop.ui.fluent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import com.lagradost.desktop.ui.components.RemoteImage

/** Show the title immediately. Swap it for the logo only once the image is decoded (skipped when [preferText] is on). */
@Composable
fun TitleMark(
    logo: String?, headers: Map<String, String>?, title: String, logoHeight: Dp, logoMaxWidth: Dp,
    modifier: Modifier = Modifier, centered: Boolean = false, preferText: Boolean = Appearance.showRawTitles, text: @Composable () -> Unit,
) {
    if (preferText || logo == null) {
        Box(modifier, contentAlignment = if (centered) Alignment.Center else Alignment.CenterStart) { text() }
        return
    }
    var loaded by remember(logo, headers) { mutableStateOf(false) }
    Box(modifier, contentAlignment = if (centered) Alignment.Center else Alignment.CenterStart) {
        RemoteImage(
            logo, headers, title, Modifier.height(logoHeight).widthIn(max = logoMaxWidth), ContentScale.Fit,
            alignment = if (centered) Alignment.Center else Alignment.CenterStart, onSize = { _, _ -> loaded = true },
        )
        if (!loaded) text()
    }
}
