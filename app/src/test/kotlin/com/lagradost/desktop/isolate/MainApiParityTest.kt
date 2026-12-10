package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.MainAPI
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.full.declaredMemberProperties
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Reflection-based contract parity test between [MainAPI] and [RemoteMainAPI].
 * Fails CI if a new open property or open/suspend method is added to [MainAPI] without either
 * overriding it in [RemoteMainAPI] or explicitly documenting why it is excluded.
 */
class MainApiParityTest {
    companion object {
        /**
         * Open properties on [MainAPI] intentionally not overridden as `override` declarations on [RemoteMainAPI].
         * Each entry must have a clear reason.
         */
        private val EXCLUDED_OPEN_PROPERTIES: Map<String, String> = mapOf(
            "name" to "Assigned in RemoteMainAPI.init from ProviderDescriptor and mutated by overrideWithNewData",
            "mainUrl" to "Assigned in RemoteMainAPI.init from ProviderDescriptor and mutated by overrideWithNewData",
            "lang" to "Assigned in RemoteMainAPI.init from ProviderDescriptor",
            "canBeOverridden" to "Assigned in RemoteMainAPI.init when cloned",
            "storedCredentials" to "Host-side override credential field populated by overrideWithNewData",
        )

        /** Open methods on [MainAPI] intentionally not overridden on [RemoteMainAPI]. Currently all open methods must be proxied. */
        private val EXCLUDED_OPEN_FUNCTIONS: Map<String, String> = emptyMap()

        private fun KFunction<*>.signature(): String {
            val params = parameters
                .filter { it.kind == KParameter.Kind.VALUE }
                .joinToString(",") { it.type.toString() }
            return "$name($params)"
        }

        internal fun findUnmappedMembers(
            proxyClass: KClass<out MainAPI>,
            excludedProperties: Set<String> = EXCLUDED_OPEN_PROPERTIES.keys,
            excludedFunctions: Set<String> = EXCLUDED_OPEN_FUNCTIONS.keys,
        ): List<String> {
            val overriddenProperties = proxyClass.declaredMemberProperties.map { it.name }.toSet()
            val overriddenFunctions = proxyClass.declaredMemberFunctions.map { it.signature() }.toSet()

            val missingProperties = MainAPI::class.declaredMemberProperties
                .filter { it.isOpen }
                .map { it.name }
                .filter { it !in overriddenProperties && it !in excludedProperties }
                .map { "property $it" }

            val missingFunctions = MainAPI::class.declaredMemberFunctions
                .filter { it.isOpen }
                .map { it.signature() }
                .filter { it !in overriddenFunctions && it !in excludedFunctions }
                .map { "function $it" }

            return (missingProperties + missingFunctions).sorted()
        }
    }

    @Test
    fun remoteMainApiCoversAllOpenPropertiesAndFunctionsOfMainApi() {
        val unmapped = findUnmappedMembers(RemoteMainAPI::class)
        assertTrue(
            unmapped.isEmpty(),
            "Unmapped MainAPI members missing from RemoteMainAPI (override them or add a documented exclusion): $unmapped",
        )
    }

    @Test
    fun exclusionListsHaveNoStaleEntries() {
        val openProperties = MainAPI::class.declaredMemberProperties.filter { it.isOpen }.map { it.name }.toSet()
        val openFunctions = MainAPI::class.declaredMemberFunctions.filter { it.isOpen }.map { it.signature() }.toSet()
        val overriddenProperties = RemoteMainAPI::class.declaredMemberProperties.map { it.name }.toSet()
        val overriddenFunctions = RemoteMainAPI::class.declaredMemberFunctions.map { it.signature() }.toSet()

        val staleProps = EXCLUDED_OPEN_PROPERTIES.keys.filter { it !in openProperties || it in overriddenProperties }
        val staleFuncs = EXCLUDED_OPEN_FUNCTIONS.keys.filter { it !in openFunctions || it in overriddenFunctions }

        assertTrue(staleProps.isEmpty(), "Stale property exclusions: $staleProps")
        assertTrue(staleFuncs.isEmpty(), "Stale function exclusions: $staleFuncs")
    }

    @Test
    fun parityCheckFailsWhenOpenMemberIsOmitted() {
        class IncompleteProxy : MainAPI()
        val unmapped = findUnmappedMembers(IncompleteProxy::class)
        assertTrue("property sequentialMainPage" in unmapped, "Expected sequentialMainPage to be detected: $unmapped")
        assertTrue("property loadLinksTimeoutMs" in unmapped, "Expected loadLinksTimeoutMs to be detected: $unmapped")
        assertTrue(unmapped.any { it.startsWith("function getLoadUrl(") }, "Expected getLoadUrl to be detected: $unmapped")
        assertTrue(unmapped.any { it.startsWith("function extractorVerifierJob(") }, "Expected extractorVerifierJob to be detected: $unmapped")
    }
}
