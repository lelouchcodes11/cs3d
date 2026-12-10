package com.lagradost.cloudstream3.utils

import android.app.Application
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.desktop.isolate.Isolation
import com.lagradost.desktop.player.ExternalPlayers
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import com.lagradost.desktop.sandbox.PluginSandbox
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupUtilsTest {
    private val securityKeys = listOf(
        "desktop_extension_isolation",
        "desktop_sandbox_fallback_in_app",
        "desktop_isolation_in_app_v2",
        "desktop_extension_sandbox",
        "desktop_extension_sandbox_trusted",
        "external_mpv_path_key",
        "desktop_torrent_sha256",
    )

    private val futureSecurityKeys = listOf(
        "desktop_extension_isolation_mode",
        "desktop_sandbox_future_policy",
        "desktop_isolation_in_app_v3",
        "desktop_extension_sandbox_allowlist",
    )

    private val testTransferableKeys = listOf(
        "test_backup_transferable_bool",
        "test_backup_transferable_string",
        "desktop_torrent_port",
    )

    private fun defaultPrefs(): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)

    private fun clearTestPrefs() {
        val editor = defaultPrefs().edit()
        for (key in securityKeys + futureSecurityKeys + testTransferableKeys) {
            editor.remove(key)
        }
        editor.apply()
        SharedPreferencesImpl.flushAll()
    }

    @BeforeTest
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            AndroidRuntime.init(Files.createTempDirectory("backup-utils-test").toFile())
        }
        if (runCatching { AndroidRuntime.context }.isFailure) {
            AndroidRuntime.startApplication(Application())
        }
        clearTestPrefs()
    }

    @AfterTest
    fun tearDown() {
        clearTestPrefs()
    }

    @Test
    fun restoreIgnoresDesktopSecurityPreferencesFromUntrustedBackup() {
        val backupJson = """
            {
              "datastore": {
                "_Bool": null,
                "_Int": null,
                "_String": null,
                "_Float": null,
                "_Long": null,
                "_StringSet": null
              },
              "settings": {
                "_Bool": {
                  "desktop_extension_isolation": false,
                  "desktop_sandbox_fallback_in_app": true,
                  "desktop_extension_sandbox": false,
                  "test_backup_transferable_bool": true
                },
                "_Int": {
                  "desktop_torrent_port": 8099
                },
                "_String": {
                  "desktop_extension_sandbox_trusted": "inert-untrusted-ext",
                  "external_mpv_path_key": "/tmp/inert-mpv-marker",
                  "desktop_torrent_sha256": "0000000000000000000000000000000000000000000000000000000000000000",
                  "test_backup_transferable_string": "keep-me"
                },
                "_Float": null,
                "_Long": null,
                "_StringSet": {
                  "desktop_isolation_in_app_v2": ["inert-untrusted-ext"]
                }
              }
            }
        """.trimIndent()

        val backupFile = parseJson<BackupUtils.BackupFile>(backupJson)
        val ctx = AndroidRuntime.context
        BackupUtils.restore(ctx, backupFile, restoreSettings = true, restoreDataStore = false)
        SharedPreferencesImpl.flushAll()

        assertTrue(Isolation.enabledSetting(), "desktop_extension_isolation must not be disabled by backup restore")
        assertFalse(Isolation.fallbackAllowed(), "desktop_sandbox_fallback_in_app must not be enabled by backup restore")
        assertTrue(PluginSandbox.enabledSetting(), "desktop_extension_sandbox must not be disabled by backup restore")
        assertEquals("", ExternalPlayers.chosenMpv(), "external_mpv_path_key must not be overwritten by backup restore")

        val prefs = defaultPrefs()
        for (key in securityKeys) {
            assertFalse(prefs.contains(key), "Security preference $key must remain unset after restore")
        }
        assertNull(prefs.getString("desktop_extension_sandbox_trusted", null))
        assertNull(prefs.getString("external_mpv_path_key", null))
        assertNull(prefs.getString("desktop_torrent_sha256", null))
        assertNull(prefs.getStringSet("desktop_isolation_in_app_v2", null))

        // Non-security settings remain transferable
        assertTrue(prefs.getBoolean("test_backup_transferable_bool", false))
        assertEquals("keep-me", prefs.getString("test_backup_transferable_string", null))
        assertEquals(8099, prefs.getInt("desktop_torrent_port", 0))
    }

    @Test
    fun restoreBlocksFutureKeysUnderSecurityPrefixes() {
        val backupFile = BackupUtils.BackupFile(
            datastore = BackupUtils.BackupVars(null, null, null, null, null, null),
            settings = BackupUtils.BackupVars(
                bool = mapOf(
                    "desktop_extension_isolation_mode" to false,
                    "desktop_sandbox_future_policy" to true,
                ),
                int = null,
                string = mapOf(
                    "desktop_extension_sandbox_allowlist" to "untrusted-ext",
                ),
                float = null,
                long = null,
                stringSet = mapOf(
                    "desktop_isolation_in_app_v3" to setOf("untrusted-ext"),
                ),
            ),
        )

        val ctx = AndroidRuntime.context
        BackupUtils.restore(ctx, backupFile, restoreSettings = true, restoreDataStore = false)
        SharedPreferencesImpl.flushAll()

        val prefs = defaultPrefs()
        for (key in futureSecurityKeys) {
            assertFalse(prefs.contains(key), "Future security preference $key must not be restored")
        }
    }

    @Test
    fun exportExcludesDesktopSecurityPreferencesAndPrefixes() {
        defaultPrefs().edit()
            .putBoolean("desktop_extension_isolation", false)
            .putBoolean("desktop_sandbox_fallback_in_app", true)
            .putBoolean("desktop_extension_sandbox", false)
            .putString("desktop_extension_sandbox_trusted", "trusted-ext")
            .putString("external_mpv_path_key", "/custom/mpv")
            .putString("desktop_torrent_sha256", "deadbeef")
            .putStringSet("desktop_isolation_in_app_v2", setOf("moved-ext"))
            .putBoolean("desktop_sandbox_future_policy", true)
            .putBoolean("test_backup_transferable_bool", true)
            .putString("test_backup_transferable_string", "exported-value")
            .putInt("desktop_torrent_port", 8098)
            .apply()
        SharedPreferencesImpl.flushAll()

        val backup = BackupUtils.getBackup(AndroidRuntime.context)
        val exportedSettingsKeys = buildSet {
            backup.settings.bool?.keys?.let(::addAll)
            backup.settings.int?.keys?.let(::addAll)
            backup.settings.string?.keys?.let(::addAll)
            backup.settings.float?.keys?.let(::addAll)
            backup.settings.long?.keys?.let(::addAll)
            backup.settings.stringSet?.keys?.let(::addAll)
        }

        for (key in securityKeys + listOf("desktop_sandbox_future_policy")) {
            assertFalse(key in exportedSettingsKeys, "Security preference $key must not be exported in backup")
        }

        assertEquals(true, backup.settings.bool?.get("test_backup_transferable_bool"))
        assertEquals("exported-value", backup.settings.string?.get("test_backup_transferable_string"))
        assertEquals(8098, backup.settings.int?.get("desktop_torrent_port"))
    }
}
