package com.lagradost.desktop.testutil

/** Non-internal AppClassLoader helper used by [dalvik.system.SandboxProbe] to verify indirect host-package access is still blocked */
object IndirectProbeHelper {
    @JvmStatic
    fun loadClass(name: String): Class<*> = Class.forName(name)
}
