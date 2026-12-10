package com.lagradost.desktop.runtime

import java.util.Properties

/**
 * Isolated [Properties] store returned to extension bytecode when it calls [System.getProperties].
 *
 * Extensions such as StreamPlay use `System.getProperties()` as a process-wide scratchpad (e.g. caching a
 * coroutine `Mutex` or domain version key across classloader reloads). Giving extensions the real JVM
 * [System.getProperties] violates `PluginSandbox` (`PropertyPermission("*", "read,write")`) because it would
 * allow mutating host/security properties (`cloudstream.*`, `javax.net.ssl.trustStore`, proxy settings).
 *
 * This store keeps all extension writes strictly isolated from the real JVM system properties while falling
 * back to read-only [System.getProperty] lookups for keys not written here.
 */
object ExtensionSystemProperties {
    private val store: Properties = IsolatedProperties()

    @JvmStatic
    fun getProperties(): Properties = store

    private class IsolatedProperties : Properties() {
        override fun get(key: Any?): Any? {
            val own = super.get(key)
            if (own != null || key !is String) return own
            return runCatching { System.getProperty(key) }.getOrNull()
        }

        override fun getProperty(key: String?): String? {
            if (key == null) return null
            val own = super.get(key)
            if (own is String) return own
            return runCatching { System.getProperty(key) }.getOrNull()
        }

        override fun getProperty(key: String?, defaultValue: String?): String? =
            getProperty(key) ?: defaultValue

        override fun containsKey(key: Any?): Boolean {
            if (super.containsKey(key)) return true
            if (key !is String) return false
            return runCatching { System.getProperty(key) != null }.getOrDefault(false)
        }
    }
}
