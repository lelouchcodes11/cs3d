package com.lagradost.cloudstream3.plugins

internal expect fun isRegistrationSuppressedForCurrentThread(): Boolean
internal expect fun setRegistrationSuppressedForCurrentThread(suppressed: Boolean)
