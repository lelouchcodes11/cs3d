package com.lagradost.desktop.fixtures.nosettings

import android.content.Context
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.plugins.Plugin

/** Synthetic extension extending Plugin without declaring an openSettings handler. */
class SyntheticNoSettingsPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(SyntheticNoSettingsProvider())
    }
}

class SyntheticNoSettingsProvider : MainAPI() {
    override var mainUrl = "http://127.0.0.1"
    override var name = "SyntheticNoSettingsProvider"
    override val supportedTypes = setOf(TvType.Movie)
}
