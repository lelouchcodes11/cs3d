package com.lagradost.cloudstream3.plugins

private val registrationSuppressedThreadLocal = ThreadLocal<Boolean>()

internal actual fun isRegistrationSuppressedForCurrentThread(): Boolean =
    registrationSuppressedThreadLocal.get() == true

internal actual fun setRegistrationSuppressedForCurrentThread(suppressed: Boolean) {
    if (suppressed) {
        registrationSuppressedThreadLocal.set(true)
    } else {
        registrationSuppressedThreadLocal.remove()
    }
}
