package com.lagradost.desktop.isolate

import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.utils.PREFERENCES_NAME
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import com.lagradost.desktop.runtime.WipeGuard
import dalvik.system.BaseDexClassLoader
import java.io.File
import java.util.function.Consumer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Loaded inside a [BaseDexClassLoader] so tests can execute preference writes with a real dex class loader frame on the call stack.
 */
class ExtensionCallBridge : Consumer<Runnable> {
    override fun accept(action: Runnable) {
        action.run()
    }
}

class ExtensionKeySyncTest {
    private class TestExtensionLoader(parent: ClassLoader) : BaseDexClassLoader(null, null, null, parent) {
        @Suppress("UNCHECKED_CAST")
        fun bridge(): Consumer<Runnable> {
            val resource = ExtensionCallBridge::class.java.name.replace('.', '/') + ".class"
            val bytes = parent.getResourceAsStream(resource)!!.use { it.readBytes() }
            val cls = defineClass(ExtensionCallBridge::class.java.name, bytes, 0, bytes.size)
            check(cls.classLoader === this && cls !== ExtensionCallBridge::class.java)
            return cls.getDeclaredConstructor().newInstance() as Consumer<Runnable>
        }
    }

    private val extensionBridge: Consumer<Runnable> = TestExtensionLoader(javaClass.classLoader).bridge()
    private val defaultKeysToClean = mutableSetOf<String>()
    private val storeKeysToClean = mutableSetOf<String>()

    private fun asExtension(block: () -> Unit) {
        extensionBridge.accept(Runnable { block() })
    }

    private fun defaultPrefs() = PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
    private fun storePrefs() = AndroidRuntime.context.getSharedPreferences(PREFERENCES_NAME, 0)

    @BeforeTest
    fun setUp() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || com.lagradost.desktop.runtime.ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("ext-key-sync", "").also { it.delete(); it.mkdirs() }
            DesktopBootstrap.init(dir)
        }
        ExtensionKeyRegistry.install()
        ExtensionKeyRegistry.clear()
        defaultKeysToClean.clear()
        storeKeysToClean.clear()
    }

    @AfterTest
    fun tearDown() {
        Isolation.resetSettingsSessionForTest()
        WipeGuard.allow {
            if (defaultKeysToClean.isNotEmpty()) {
                val e = defaultPrefs().edit()
                defaultKeysToClean.forEach { e.remove(it) }
                e.commit()
            }
            if (storeKeysToClean.isNotEmpty()) {
                val e = storePrefs().edit()
                storeKeysToClean.forEach { e.remove(it) }
                e.commit()
            }
        }
        ExtensionKeyRegistry.clear()
    }

    @Test
    fun extensionCredentialsAreRegisteredPersistedAndSyncedToWorker() {
        val storeKeys = mapOf(
            "debrid_token" to "rd-secret-123",
            "site_cookie" to "cf_clearance=abc",
            "user_auth" to "bearer-xyz",
        )
        val defaultKeys = mapOf(
            "tmdb_api_key" to "tmdb-999",
            "site_cookie" to "sid=456",
            "user_auth" to "basic-789",
        )
        storeKeysToClean += storeKeys.keys
        defaultKeysToClean += defaultKeys.keys

        asExtension {
            storeKeys.forEach { (k, v) -> CloudStreamApp.setKey(k, v) }
            val edit = defaultPrefs().edit()
            defaultKeys.forEach { (k, v) -> edit.putString(k, v) }
            edit.apply()
        }

        // Registered in memory
        storeKeys.keys.forEach { k ->
            assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, k), "store key $k should be allowed")
        }
        defaultKeys.keys.forEach { k ->
            assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, k), "default key $k should be allowed")
        }

        // Persisted to disk and survives reload
        assertTrue(ExtensionKeyRegistry.registryFile()?.isFile == true, "registry file should be persisted")
        ExtensionKeyRegistry.reload()
        storeKeys.keys.forEach { k ->
            assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, k), "store key $k should survive reload")
        }
        defaultKeys.keys.forEach { k ->
            assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, k), "default key $k should survive reload")
        }

        // Included in IsolatedHost.settingsSnapshot()
        val snapshot = IsolatedHost.settingsSnapshot()
        storeKeys.keys.forEach { k ->
            assertTrue(snapshot.get("store").has(k), "snapshot.store must include extension key $k")
        }
        defaultKeys.keys.forEach { k ->
            assertTrue(snapshot.get("default").has(k), "snapshot.default must include extension key $k")
        }

        // Simulate worker receiving snapshot on a clean store and reading via CloudStreamApp.getKey / default prefs
        WipeGuard.allow {
            storePrefs().edit().apply { storeKeys.keys.forEach { remove(it) } }.commit()
            defaultPrefs().edit().apply { defaultKeys.keys.forEach { remove(it) } }.commit()
        }
        assertNull(CloudStreamApp.getKey<String>("debrid_token"))
        assertNull(defaultPrefs().getString("tmdb_api_key", null))

        ExtensionWorker.applySettings(snapshot)

        assertEquals("rd-secret-123", CloudStreamApp.getKey<String>("debrid_token"))
        assertEquals("cf_clearance=abc", CloudStreamApp.getKey<String>("site_cookie"))
        assertEquals("bearer-xyz", CloudStreamApp.getKey<String>("user_auth"))
        assertEquals("tmdb-999", defaultPrefs().getString("tmdb_api_key", null))
        assertEquals("sid=456", defaultPrefs().getString("site_cookie", null))
        assertEquals("basic-789", defaultPrefs().getString("user_auth", null))
    }

    @Test
    fun updatingAndRemovingExtensionCredentialsSyncsAndDropsRegistryEntry() {
        storeKeysToClean += listOf("debrid_token", "site_cookie")
        defaultKeysToClean += "tmdb_api_key"

        asExtension {
            CloudStreamApp.setKey("debrid_token", "token-v1")
            CloudStreamApp.setKey("site_cookie", "cookie-v1")
            defaultPrefs().edit().putString("tmdb_api_key", "key-v1").apply()
        }
        val before = IsolatedHost.settingsSnapshot()
        assertTrue(before.get("store").has("debrid_token"))
        assertTrue(before.get("store").has("site_cookie"))
        assertTrue(before.get("default").has("tmdb_api_key"))

        // Update debrid_token and remove tmdb_api_key + site_cookie (via putString null)
        asExtension {
            CloudStreamApp.setKey("debrid_token", "token-v2")
            defaultPrefs().edit().remove("tmdb_api_key").apply()
            storePrefs().edit().putString("site_cookie", null).apply()
        }

        assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "debrid_token"))
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "site_cookie"))
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, "tmdb_api_key"))

        // Verify removal was persisted
        ExtensionKeyRegistry.reload()
        assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "debrid_token"))
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "site_cookie"))
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, "tmdb_api_key"))

        val afterUpdate = IsolatedHost.settingsSnapshot()
        val delta = IsolatedHost.settingsDelta(before, afterUpdate)
        assertEquals("rm", delta.get("store").get("site_cookie").get("t").asText())
        assertEquals("rm", delta.get("default").get("tmdb_api_key").get("t").asText())

        // Re-populate old values to simulate worker state before applying delta
        WipeGuard.allow {
            CloudStreamApp.setKey("debrid_token", "token-v1")
            CloudStreamApp.setKey("site_cookie", "cookie-v1")
            defaultPrefs().edit().putString("tmdb_api_key", "key-v1").apply()
        }
        ExtensionWorker.applySettings(delta)

        assertEquals("token-v2", CloudStreamApp.getKey<String>("debrid_token"))
        assertNull(CloudStreamApp.getKey<String>("site_cookie"))
        assertNull(defaultPrefs().getString("tmdb_api_key", null))

        // Finally remove debrid_token via CloudStreamApp.removeKey
        asExtension {
            CloudStreamApp.removeKey("debrid_token")
        }
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "debrid_token"))
        assertFalse(IsolatedHost.settingsSnapshot().get("store").has("debrid_token"))
    }

    @Test
    fun appSecretsAndUnregisteredSensitiveKeysRemainExcludedFromSnapshot() {
        val appStoreSecrets = mapOf(
            "auth_tokens/mal/0" to "mal-access-token",
            "auth_ids/anilist/0" to "42",
            "sign_in_clients/MAL_SECRET" to "mal-client-secret",
            "oauth_payload/anilist" to "anilist-oauth-payload",
            "mal_oauth_code_verifier" to "pkce-verifier",
            "data_store_helper/account" to """[{"lockPin":"1234"}]""",
            "0/result_resume_watching/99" to "pos",
            "unregistered_token" to "app-only-token",
            "app_password" to "hunter2",
        )
        val appDefaultSecrets = mapOf(
            "desktop_kids_profiles" to """{"1":["ProviderA"]}""",
            "unregistered_token" to "default-secret-token",
            "app_cookie" to "session=secret",
            "user_pin" to "9999",
        )
        storeKeysToClean += appStoreSecrets.keys
        defaultKeysToClean += appDefaultSecrets.keys

        // Written by app code (no BaseDexClassLoader on stack)
        storePrefs().edit().apply { appStoreSecrets.forEach { (k, v) -> putString(k, v) } }.commit()
        defaultPrefs().edit().apply { appDefaultSecrets.forEach { (k, v) -> putString(k, v) } }.commit()

        val snapshot = IsolatedHost.settingsSnapshot()
        appStoreSecrets.keys.forEach { k ->
            assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, k), "app key $k must not be registered")
            assertFalse(snapshot.get("store").has(k), "app store secret $k must not appear in snapshot")
        }
        appDefaultSecrets.keys.forEach { k ->
            assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, k), "app key $k must not be registered")
            assertFalse(snapshot.get("default").has(k), "app default secret $k must not appear in snapshot")
        }
    }

    @Test
    fun extensionAttemptToRegisterAppReservedKeysIsRejected() {
        val reservedKeys = listOf(
            "desktop_kids_profiles",
            "DESKTOP_extension_sandbox",
            "0/bookmarks/1",
            "12/history",
            "auth_tokens/mal/0",
            "AUTH_TOKENS/anilist/0",
            "auth_ids/simkl/0",
            "oauth_payload/anilist",
            "sign_in_clients/MAL_SECRET",
            "Sign_In_Clients/SIMKL_SECRET",
            "mal_oauth_request_id",
            "data_store_helper/account",
            "BACKUP_download_header_cache",
            "download_header_cache",
            "subs_opensubtitles_token",
            "seen_providers",
            "result_resume_watching",
            "mal_user_token",
            "anilist_token",
            "simkl_token",
            "kitsu_token",
            "oauth_state_secret",
        )
        storeKeysToClean += reservedKeys
        defaultKeysToClean += reservedKeys

        asExtension {
            val sEdit = storePrefs().edit()
            val dEdit = defaultPrefs().edit()
            reservedKeys.forEach { k ->
                sEdit.putString(k, "stolen")
                dEdit.putString(k, "stolen")
            }
            sEdit.commit()
            dEdit.commit()
        }

        val snapshot = IsolatedHost.settingsSnapshot()
        reservedKeys.forEach { k ->
            assertTrue(ExtensionKeyRegistry.isAppReserved(k), "$k must be classified as app-reserved")
            assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, k), "$k must not be allowed in store")
            assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, k), "$k must not be allowed in default")
            assertFalse(snapshot.get("store").has(k), "reserved store key $k must never enter snapshot")
        }
        // Reserved keys that also match desktop_ or sensitive must never enter default snapshot
        listOf(
            "desktop_kids_profiles",
            "DESKTOP_extension_sandbox",
            "auth_tokens/mal/0",
            "AUTH_TOKENS/anilist/0",
            "sign_in_clients/MAL_SECRET",
            "Sign_In_Clients/SIMKL_SECRET",
            "subs_opensubtitles_token",
            "mal_user_token",
            "anilist_token",
            "simkl_token",
            "kitsu_token",
            "oauth_state_secret",
        ).forEach { k ->
            assertFalse(snapshot.get("default").has(k), "reserved sensitive default key $k must never enter snapshot")
        }
    }

    @Test
    fun tamperedRegistryFileCannotAllowAppReservedKeys() {
        storeKeysToClean += "auth_tokens/mal/0"
        defaultKeysToClean += "desktop_kids_profiles"
        storePrefs().edit().putString("auth_tokens/mal/0", "secret-tok").commit()
        defaultPrefs().edit().putString("desktop_kids_profiles", "{}").commit()

        val file = ExtensionKeyRegistry.registryFile()!!
        file.parentFile?.mkdirs()
        file.writeText(
            """{"${ExtensionKeyRegistry.DATA_STORE}":["auth_tokens/mal/0"],"${ExtensionKeyRegistry.DEFAULT_STORE}":["desktop_kids_profiles"]}""",
        )
        ExtensionKeyRegistry.reload()

        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "auth_tokens/mal/0"))
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, "desktop_kids_profiles"))
        val snapshot = IsolatedHost.settingsSnapshot()
        assertFalse(snapshot.get("store").has("auth_tokens/mal/0"))
        assertFalse(snapshot.get("default").has("desktop_kids_profiles"))
    }

    @Test
    fun workerProcessDoesNotInstallCommitHook() {
        System.setProperty("cloudstream.worker", "true")
        try {
            ExtensionKeyRegistry.install()
            assertNull(SharedPreferencesImpl.onCommitted, "worker process must not install commit hook")
        } finally {
            System.clearProperty("cloudstream.worker")
            ExtensionKeyRegistry.install()
        }
    }

    @Test
    fun eraseAllDataClearsPersistedExtensionKeyRegistry() {
        val root = File.createTempFile("ext-key-reset", "").also { it.delete(); it.mkdirs() }
        val data = File(root, "data").also { it.mkdirs() }
        val keep = File(root, "keep").also { it.mkdirs() }
        val prevData = System.getProperty("cloudstream.data")
        val prevKeep = System.getProperty("cloudstream.keep")
        try {
            File(data, "shared_prefs").mkdirs()
            val registry = File(data, "isolation/extension_keys.json").apply {
                parentFile.mkdirs()
                writeText("""{"rebuild_preference":["debrid_token"]}""")
            }
            File(data, "reset.pending").writeText(com.lagradost.desktop.platform.ResetApp.Scope.Everything.name)
            System.setProperty("cloudstream.data", data.absolutePath)
            System.setProperty("cloudstream.keep", keep.absolutePath)

            com.lagradost.desktop.platform.ResetApp.applyPending()

            assertFalse(registry.exists(), "Erase all data must delete persisted extension key registry")
        } finally {
            if (prevData == null) System.clearProperty("cloudstream.data") else System.setProperty("cloudstream.data", prevData)
            if (prevKeep == null) System.clearProperty("cloudstream.keep") else System.setProperty("cloudstream.keep", prevKeep)
            root.deleteRecursively()
        }
    }

    @Test
    fun settingsSessionRegistersHostUiWritesBlocksReservedAndBackgroundAndSyncsOnDialogClose() {
        storeKeysToClean += listOf("dialog_api_token", "bg_host_token", "auth_tokens/mal/0", "desktop_secret")
        defaultKeysToClean += listOf("dialog_cookie", "desktop_theme_secret", "bg_default_token")

        val syncCalls = java.util.concurrent.atomic.AtomicInteger(0)
        Isolation.onSettingsSessionSync = { syncCalls.incrementAndGet() }

        lateinit var settingsDialog: android.app.Dialog
        lateinit var childDialog: android.app.Dialog

        // Open settings session on EDT (no BaseDexClassLoader frame on stack)
        java.awt.EventQueue.invokeAndWait {
            Isolation.runSettingsSession {
                settingsDialog = android.app.Dialog(AndroidRuntime.context)
                settingsDialog.show()
            }
        }
        // Flush the post-open invokeLater check
        java.awt.EventQueue.invokeAndWait { }

        assertTrue(Isolation.isSettingsSessionActive(), "Settings session must remain active while dialog is open")
        assertEquals(0, syncCalls.get(), "Settings sync must not fire before the settings dialog closes")

        // Background thread host write while settings dialog is open must NOT register keys
        val bgThread = Thread {
            CloudStreamApp.setKey("bg_host_token", "bg-secret")
            defaultPrefs().edit().putString("bg_default_token", "bg-default").commit()
        }
        bgThread.start()
        bgThread.join(5_000)

        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "bg_host_token"), "Background store write must not register")
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, "bg_default_token"), "Background default write must not register")

        // Host-dispatched UI-thread writes inside the open settings dialog (no BaseDexClassLoader frame)
        java.awt.EventQueue.invokeAndWait {
            // Open a child dialog (e.g., nested AlertDialog inside settings)
            childDialog = android.app.Dialog(AndroidRuntime.context)
            childDialog.show()

            CloudStreamApp.setKey("dialog_api_token", "tok-from-dialog")
            defaultPrefs().edit().putString("dialog_cookie", "sid=from-dialog").commit()

            // Reserved and desktop_* keys must remain blocked even during an active settings session
            CloudStreamApp.setKey("auth_tokens/mal/0", "mal-secret")
            CloudStreamApp.setKey("desktop_secret", "desktop-val")
            defaultPrefs().edit().putString("desktop_theme_secret", "theme-val").commit()
        }

        assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "dialog_api_token"))
        assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, "dialog_cookie"))
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "auth_tokens/mal/0"))
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "desktop_secret"))
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, "desktop_theme_secret"))

        // Closing the child dialog while parent settings dialog is still open must NOT end the session or sync yet
        java.awt.EventQueue.invokeAndWait { childDialog.dismiss() }
        assertTrue(Isolation.isSettingsSessionActive(), "Session must stay active until all tracked dialogs dismiss")
        assertEquals(0, syncCalls.get(), "Closing child dialog must not trigger premature sync")

        // Closing the main settings dialog ends the session and triggers sync
        java.awt.EventQueue.invokeAndWait { settingsDialog.dismiss() }
        assertFalse(Isolation.isSettingsSessionActive(), "Session must end after final settings dialog dismisses")
        assertEquals(1, syncCalls.get(), "Closing final settings dialog must trigger settings sync exactly once")

        val snapshot = IsolatedHost.settingsSnapshot()
        assertTrue(snapshot.get("store").has("dialog_api_token"))
        assertTrue(snapshot.get("default").has("dialog_cookie"))
        assertFalse(snapshot.get("store").has("bg_host_token"))
        assertFalse(snapshot.get("default").has("bg_default_token"))
        assertFalse(snapshot.get("store").has("auth_tokens/mal/0"))
        assertFalse(snapshot.get("store").has("desktop_secret"))
        assertFalse(snapshot.get("default").has("desktop_theme_secret"))

        // Verify worker receives the synced dialog credentials
        WipeGuard.allow {
            storePrefs().edit().remove("dialog_api_token").commit()
            defaultPrefs().edit().remove("dialog_cookie").commit()
        }
        ExtensionWorker.applySettings(snapshot)
        assertEquals("tok-from-dialog", CloudStreamApp.getKey<String>("dialog_api_token"))
        assertEquals("sid=from-dialog", defaultPrefs().getString("dialog_cookie", null))

        // After dialog closes, subsequent UI-thread host writes must NOT register
        storeKeysToClean += "post_close_token"
        java.awt.EventQueue.invokeAndWait {
            CloudStreamApp.setKey("post_close_token", "should-not-register")
        }
        assertFalse(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, "post_close_token"))
    }

    @Test
    fun settingsSessionWithoutDialogEndsCleanlyAndTriggersSync() {
        val syncCalls = java.util.concurrent.atomic.AtomicInteger(0)
        Isolation.onSettingsSessionSync = { syncCalls.incrementAndGet() }

        java.awt.EventQueue.invokeAndWait {
            Isolation.runSettingsSession {
                // Extension settings action that opens no dialog
            }
        }
        java.awt.EventQueue.invokeAndWait { }

        assertFalse(Isolation.isSettingsSessionActive(), "Session with no dialog must close cleanly")
        assertEquals(1, syncCalls.get(), "Session with no dialog must still trigger sync after open() finishes")
    }
}
