package com.lagradost.desktop.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsProtocolsTest {
    private class FakeRegistryOps(initial: Map<Pair<String, String>, String> = emptyMap()) : WindowsProtocols.RegistryOps {
        val values = initial.toMutableMap()
        val createdKeys = mutableListOf<Pair<String, String>>()
        val writtenValues = mutableListOf<Triple<String, String, String>>()
        var readCount = 0

        override fun getStringValue(keyPath: String, valueName: String): String? {
            readCount++
            return values[keyPath to valueName]
        }

        override fun createKey(parentPath: String, keyName: String) {
            createdKeys += parentPath to keyName
        }

        override fun setStringValue(keyPath: String, valueName: String, value: String) {
            writtenValues += Triple(keyPath, valueName, value)
            values[keyPath to valueName] = value
        }
    }

    @Test
    fun skipsAllWritesWhenCommandAlreadyMatchesCurrentExecutable() {
        val exePath = "C:\\Program Files\\CloudStream\\CloudStream.exe"
        val commandKey = "Software\\Classes\\cloudstreamapp\\shell\\open\\command"
        val ops = FakeRegistryOps(mapOf((commandKey to "") to "\"$exePath\" \"%1\""))

        val wrote = WindowsProtocols.registerScheme("cloudstreamapp", exePath, ops)

        assertFalse(wrote, "Matching scheme must skip writes")
        assertEquals(1, ops.readCount, "Should perform exactly one read-before-write check")
        assertEquals(0, ops.createdKeys.size, "Must not create registry keys when already matching")
        assertEquals(0, ops.writtenValues.size, "Must not write registry values when already matching")
    }

    @Test
    fun writesAllFiveRegistryOperationsWhenMissingOrChanged() {
        val oldExe = "C:\\Old\\CloudStream.exe"
        val newExe = "C:\\New\\CloudStream.exe"
        val commandKey = "Software\\Classes\\cloudstreamrepo\\shell\\open\\command"
        val ops = FakeRegistryOps(mapOf((commandKey to "") to "\"$oldExe\" \"%1\""))

        val wrote = WindowsProtocols.registerScheme("cloudstreamrepo", newExe, ops)

        assertTrue(wrote, "Changed executable must update registry")
        assertEquals(2, ops.createdKeys.size, "Should create scheme key and shell\\open\\command key")
        assertEquals(3, ops.writtenValues.size, "Should set default description, URL Protocol, and command value")
        assertEquals("\"$newExe\" \"%1\"", ops.values[commandKey to ""])
        assertEquals(2, ops.readCount, "Should read before write and read back after write")
    }
}
