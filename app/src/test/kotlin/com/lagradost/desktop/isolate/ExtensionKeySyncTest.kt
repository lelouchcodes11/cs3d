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
    fun narrowedAppReservedAllowsExtensionOwnedAuthSubsDownloadAndResultKeys() {
        val allowedExtensionKeys = listOf(
            "auth_token",
            "auth_cookie",
            "subs_lang",
            "subs_provider",
            "download_quality",
            "download_server",
            "result_cache",
            "result_limit",
        )
        storeKeysToClean += allowedExtensionKeys
        defaultKeysToClean += allowedExtensionKeys

        allowedExtensionKeys.forEach { k ->
            assertFalse(ExtensionKeyRegistry.isAppReserved(k), "extension-owned key $k must not be classified as app-reserved")
        }

        asExtension {
            allowedExtensionKeys.forEach { k ->
                CloudStreamApp.setKey(k, "val-$k")
                defaultPrefs().edit().putString(k, "def-$k").apply()
            }
        }

        val snapshot = IsolatedHost.settingsSnapshot()
        allowedExtensionKeys.forEach { k ->
            assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, k), "store key $k should be allowed")
            assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, k), "default key $k should be allowed")
            assertTrue(snapshot.get("store").has(k), "snapshot.store must include extension key $k")
            assertTrue(snapshot.get("default").has(k), "snapshot.default must include extension key $k")
        }
    }

    @Test
    fun workerPreferenceDeltaSyncsAllowedKeysRejectsReservedKeysAndSuppressesEcho() = kotlinx.coroutines.runBlocking {
        val extFileName = "test_worker_ext_prefs"
        val allowedStore = mapOf(
            "auth_token" to "refreshed-tok-1",
            "subs_lang" to "en",
            "download_quality" to "1080p",
        )
        val allowedDefault = mapOf(
            "auth_session" to "sess-abc",
            "subs_preferred_source" to "subdl",
        )
        val preExistingHostSecret = "app_password"
        storeKeysToClean += allowedStore.keys + preExistingHostSecret + listOf("desktop_evil", "0/bookmarks/1", "auth_tokens/mal/0", "mal_token", "anilist_token", "simkl_token", "kitsu_token")
        defaultKeysToClean += allowedDefault.keys + listOf("desktop_extension_sandbox", "mal_user")

        try {
            // Seed pre-existing host secrets that the worker must never be able to overwrite
            storePrefs().edit().putString(preExistingHostSecret, "host-only-secret").commit()
            storePrefs().edit().putString("auth_tokens/mal/0", "real-mal-token").commit()
            defaultPrefs().edit().putString("desktop_extension_sandbox", "true").commit()

            // Capture baseline host snapshot as lastSentSettings
            val baseline = IsolatedHost.settingsSnapshot()
            IsolatedHost.setLastSentSettingsForTest(baseline)

            // Craft a worker prefsDelta containing both legitimate extension writes and malicious reserved/secret writes
            val payload = com.lagradost.cloudstream3.mapper.createObjectNode().apply {
                val storeObj = com.lagradost.cloudstream3.mapper.createObjectNode()
                allowedStore.forEach { (k, v) -> storeObj.set<com.fasterxml.jackson.databind.JsonNode>(k, com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", v)) }
                storeObj.set<com.fasterxml.jackson.databind.JsonNode>("desktop_evil", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "pwned"))
                storeObj.set<com.fasterxml.jackson.databind.JsonNode>("0/bookmarks/1", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "pwned"))
                storeObj.set<com.fasterxml.jackson.databind.JsonNode>("auth_tokens/mal/0", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "pwned"))
                storeObj.set<com.fasterxml.jackson.databind.JsonNode>("mal_token", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "pwned"))
                storeObj.set<com.fasterxml.jackson.databind.JsonNode>("anilist_token", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "pwned"))
                storeObj.set<com.fasterxml.jackson.databind.JsonNode>("simkl_token", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "pwned"))
                storeObj.set<com.fasterxml.jackson.databind.JsonNode>("kitsu_token", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "pwned"))
                storeObj.set<com.fasterxml.jackson.databind.JsonNode>(preExistingHostSecret, com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "overwritten"))
                set<com.fasterxml.jackson.databind.JsonNode>("store", storeObj)

                val defObj = com.lagradost.cloudstream3.mapper.createObjectNode()
                allowedDefault.forEach { (k, v) -> defObj.set<com.fasterxml.jackson.databind.JsonNode>(k, com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", v)) }
                defObj.set<com.fasterxml.jackson.databind.JsonNode>("desktop_extension_sandbox", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "false"))
                defObj.set<com.fasterxml.jackson.databind.JsonNode>("mal_user", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "pwned"))
                set<com.fasterxml.jackson.databind.JsonNode>("default", defObj)

                val filesObj = com.lagradost.cloudstream3.mapper.createObjectNode()
                val extObj = com.lagradost.cloudstream3.mapper.createObjectNode()
                extObj.set<com.fasterxml.jackson.databind.JsonNode>("mirror", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "https://mirror.example"))
                filesObj.set<com.fasterxml.jackson.databind.JsonNode>(extFileName, extObj)
                // Attempt to write directly to host preference file via files map must be rejected
                val spoofHostObj = com.lagradost.cloudstream3.mapper.createObjectNode()
                spoofHostObj.set<com.fasterxml.jackson.databind.JsonNode>("desktop_extension_sandbox", com.lagradost.cloudstream3.mapper.createObjectNode().put("t", "s").put("v", "false"))
                filesObj.set<com.fasterxml.jackson.databind.JsonNode>("com.lagradost.cloudstream3_preferences", spoofHostObj)
                set<com.fasterxml.jackson.databind.JsonNode>("files", filesObj)
            }

            IsolatedHost.applyWorkerPrefsDelta(payload)

            // Allowed keys were persisted to host SharedPreferences and recorded in ExtensionKeyRegistry
            allowedStore.forEach { (k, v) ->
                assertEquals(v, storePrefs().getString(k, null), "host store must receive worker key $k")
                assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, k), "registry must record worker store key $k")
            }
            allowedDefault.forEach { (k, v) ->
                assertEquals(v, defaultPrefs().getString(k, null), "host default prefs must receive worker key $k")
                assertTrue(ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DEFAULT_STORE, k), "registry must record worker default key $k")
            }
            assertEquals("https://mirror.example", AndroidRuntime.context.getSharedPreferences(extFileName, 0).getString("mirror", null))

            // Reserved keys and pre-existing host secrets were rejected
            assertEquals("host-only-secret", storePrefs().getString(preExistingHostSecret, null))
            assertEquals("real-mal-token", storePrefs().getString("auth_tokens/mal/0", null))
            assertEquals("true", defaultPrefs().getString("desktop_extension_sandbox", null))
            assertNull(storePrefs().getString("desktop_evil", null))
            assertNull(storePrefs().getString("0/bookmarks/1", null))
            assertNull(storePrefs().getString("mal_token", null))
            assertNull(storePrefs().getString("anilist_token", null))
            assertNull(storePrefs().getString("simkl_token", null))
            assertNull(storePrefs().getString("kitsu_token", null))
            assertNull(defaultPrefs().getString("mal_user", null))

            // Echo-loop suppression: settingsDelta(lastSentSettings, settingsSnapshot()) must contain no echo for applied worker keys
            val afterDelta = IsolatedHost.settingsDelta(IsolatedHost.lastSentSettingsForTest(), IsolatedHost.settingsSnapshot())
            assertEquals(0, afterDelta.get("store").size(), "host must not echo worker store writes back")
            assertEquals(0, afterDelta.get("default").size(), "host must not echo worker default writes back")
            assertEquals(0, afterDelta.get("files").size(), "host must not echo worker file writes back")

            // Worker-side hook: applySettings must not echo back, while direct worker writes batch and send
            val sentPayloads = mutableListOf<com.fasterxml.jackson.databind.JsonNode>()
            ExtensionWorker.installPrefSyncHook { p -> sentPayloads.add(p) }
            try {
                ExtensionWorker.applySettings(IsolatedHost.settingsSnapshot())
                ExtensionWorker.flushPendingPrefs()
                assertTrue(sentPayloads.isEmpty(), "applySettings must not echo host-pushed preferences back to host")

                storePrefs().edit().putString("auth_token", "refreshed-tok-2").putString("desktop_evil", "blocked").apply()
                ExtensionWorker.flushPendingPrefs()
                assertEquals(1, sentPayloads.size, "worker write must produce one batched delta")
                val deltaStore = sentPayloads[0].get("store")
                assertEquals("refreshed-tok-2", deltaStore.get("auth_token").get("v").asText())
                assertFalse(deltaStore.has("desktop_evil"), "worker hook must filter out app-reserved keys")
            } finally {
                ExtensionKeyRegistry.install()
            }
        } finally {
            AndroidRuntime.context.deleteSharedPreferences(extFileName)
            IsolatedHost.setLastSentSettingsForTest(null)
        }
    }
}
