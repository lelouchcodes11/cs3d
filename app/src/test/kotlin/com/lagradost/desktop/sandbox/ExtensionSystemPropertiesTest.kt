package com.lagradost.desktop.sandbox

import com.lagradost.desktop.runtime.ExtensionSystemProperties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class ExtensionSystemPropertiesTest {
    @Test
    fun isolatesExtensionWritesFromRealSystemProperties() {
        val props = ExtensionSystemProperties.getProperties()
        val key = "cloudstream.test.isolated.prop"
        val prevReal = System.getProperty(key)
        try {
            assertNull(prevReal)
            props.setProperty(key, "extension-value")
            assertEquals("extension-value", props.getProperty(key))
            assertEquals("extension-value", props[key])
            // Real JVM System properties must remain completely untouched
            assertNull(System.getProperty(key))
        } finally {
            props.remove(key)
        }
    }

    @Test
    fun supportsObjectScratchpadValuesLikeStreamPlayMutex() {
        val props = ExtensionSystemProperties.getProperties()
        val lockKey = "phisher98.domains.lock.test"
        val versionKey = "phisher98.domains.version.test"
        try {
            val sentinel = Any()
            val stored = props.computeIfAbsent(lockKey) { sentinel }
            assertSame(sentinel, stored)
            assertSame(sentinel, props[lockKey])
            props[versionKey] = 42L
            assertEquals(42L, props[versionKey])
            assertNull(System.getProperty(lockKey))
            assertNull(System.getProperty(versionKey))
        } finally {
            props.remove(lockKey)
            props.remove(versionKey)
        }
    }

    @Test
    fun fallsBackToReadOnlySystemPropertiesWhenNotOverridden() {
        val props = ExtensionSystemProperties.getProperties()
        val realJavaVersion = System.getProperty("java.version")
        assertNotNull(realJavaVersion)
        assertEquals(realJavaVersion, props.getProperty("java.version"))
        assertEquals(realJavaVersion, props["java.version"])

        // Overriding in extension store must not mutate real System property
        try {
            props.setProperty("cloudstream.sandbox", "off")
            assertEquals("off", props.getProperty("cloudstream.sandbox"))
            assertNotEquals("off", System.getProperty("cloudstream.sandbox"))
        } finally {
            props.remove("cloudstream.sandbox")
        }
    }
}
