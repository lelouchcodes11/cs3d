package com.lagradost.desktop.testutil

/** Non-internal AppClassLoader helper used by [dalvik.system.SandboxProbe] to verify indirect host-package access is still blocked */
object IndirectProbeHelper {
    @Suppress("DEPRECATION")
    @JvmStatic
    fun loadClass(name: String): Class<*> {
        // Explicit checkPackageAccess ensures this test stays order-independent even if another test in the same JVM already loaded the class
        val dot = name.lastIndexOf('.')
        if (dot > 0) System.getSecurityManager()?.checkPackageAccess(name.substring(0, dot))
        return Class.forName(name)
    }
}
