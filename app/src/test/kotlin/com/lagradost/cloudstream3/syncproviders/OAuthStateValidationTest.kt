package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi
import com.lagradost.cloudstream3.syncproviders.providers.MALApi
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OAuthStateValidationTest {
    private fun jsonResponse(chain: Interceptor.Chain, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun aniListLoginRequestGeneratesRandomStateAndValidatesOnCallback() = runBlocking {
        val api = AniListApi()
        val page1 = api.loginRequest()
        val page2 = api.loginRequest()
        assertNotNull(page1)
        assertNotNull(page2)
        val state1 = page1.payload
        val state2 = page2.payload
        assertNotNull(state1)
        assertNotNull(state2)
        assertTrue(state1.isNotBlank())
        assertNotEquals(state1, state2, "Each loginRequest should generate a fresh random state")
        assertTrue(page1.url.contains("state=$state1"), "Authorize URL must include the generated state")

        // Valid state succeeds
        val validUrl = "http://localhost:52526/anilistlogin#access_token=tok123&token_type=Bearer&expires_in=3600&state=$state1"
        val token = api.login(validUrl, state1)
        assertNotNull(token)
        assertEquals("tok123", token.accessToken)

        // Missing state is rejected
        val missingStateUrl = "http://localhost:52526/anilistlogin#access_token=tok123&token_type=Bearer&expires_in=3600"
        assertNull(api.login(missingStateUrl, state1))

        // Mismatched state is rejected
        val wrongStateUrl = "http://localhost:52526/anilistlogin#access_token=tok123&token_type=Bearer&expires_in=3600&state=wrongstate"
        assertNull(api.login(wrongStateUrl, state1))

        // Missing payload is rejected
        assertNull(api.login(validUrl, null))
    }

    @Test
    fun malLoginRejectsMissingOrMismatchedState() = runBlocking {
        val api = MALApi()
        val payload = MALApi.Payload(
            requestId = 7,
            codeVerifier = "verifier-1234567890",
            redirectUri = "http://localhost:52526/mallogin",
        ).toJson()

        val wrongStateUrl = "http://localhost:52526/mallogin?code=authcode&state=RequestID999"
        assertNull(api.login(wrongStateUrl, payload), "Mismatched state must be rejected")

        val missingStateUrl = "http://localhost:52526/mallogin?code=authcode"
        assertNull(api.login(missingStateUrl, payload), "Missing state must be rejected")
    }

    @Test
    fun simklLoginRequiresNonBlankMatchingStateWithoutPostingToTokenEndpoint() = runBlocking {
        val savedApp = app
        val tokenPostRequests = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                if (url.endsWith("/oauth/token")) {
                    tokenPostRequests.add(url)
                    jsonResponse(
                        chain,
                        """{"access_token":"simkl_tok_123","token_type":"bearer","scope":"public"}""",
                    )
                } else {
                    jsonResponse(chain, "{}", code = 404)
                }
            })
            .build()
        app = Requests(baseClient = client, responseParser = savedApp.responseParser)
        try {
            val api = SimklApi()
            val page1 = api.loginRequest()
            val page2 = api.loginRequest()
            assertNotNull(page1)
            assertNotNull(page2)
            val state1 = page1.payload
            val state2 = page2.payload
            assertNotNull(state1)
            assertNotNull(state2)
            assertTrue(state1.isNotBlank())
            assertNotEquals(state1, state2, "Each Simkl loginRequest should generate a fresh random state")
            assertTrue(page1.url.contains("state=$state1"), "Simkl authorize URL must include the generated state")

            // Missing state with null payload must be rejected without calling /oauth/token
            assertNull(
                api.login("cloudstreamapp://simkl?code=INERT_MARKER", null),
                "Missing state with null payload must be rejected",
            )
            // Empty state with empty payload must be rejected
            assertNull(
                api.login("cloudstreamapp://simkl?code=INERT_MARKER&state=", ""),
                "Empty state with empty payload must be rejected",
            )
            // Blank state with blank payload must be rejected
            assertNull(
                api.login("cloudstreamapp://simkl?code=INERT_MARKER&state=%20%20", "  "),
                "Blank state with blank payload must be rejected",
            )
            // Missing state with valid payload must be rejected
            assertNull(
                api.login("http://localhost:52526/simkl?code=INERT_MARKER", state1),
                "Missing state with active payload must be rejected",
            )
            // Mismatched state must be rejected
            assertNull(
                api.login("http://localhost:52526/simkl?code=INERT_MARKER&state=wrongstate", state1),
                "Mismatched state must be rejected",
            )
            // Valid state with null payload must be rejected
            assertNull(
                api.login("http://localhost:52526/simkl?code=INERT_MARKER&state=$state1", null),
                "Callback with null payload must be rejected",
            )
            assertEquals(0, tokenPostRequests.size, "Rejected callbacks must never POST to /oauth/token")

            // Valid matching state generated by loginRequest() succeeds and exchanges the token
            val token = api.login("http://localhost:52526/simkl?code=VALID_CODE&state=$state1", state1)
            assertNotNull(token, "Valid matching state must succeed")
            assertEquals("simkl_tok_123", token.accessToken)
            assertEquals(1, tokenPostRequests.size, "Valid callback should POST once to /oauth/token")
        } finally {
            app = savedApp
        }
    }

    @Test
    fun syncRepoSimklLoginRejectsUnsolicitedCallbackAndConsumesPayloadOnSuccess() = runBlocking {
        val simkl = SimklApi()
        val repo = SyncRepo(simkl)
        val savedApp = app
        val savedPayload = AuthRepo.getOAuthPayload(simkl.idPrefix)
        val savedAccounts = synchronized(AccountManager.cachedAccounts) {
            AccountManager.cachedAccounts[simkl.idPrefix]
        }
        val savedAccountId = synchronized(AccountManager.cachedAccountIds) {
            AccountManager.cachedAccountIds[simkl.idPrefix]
        }

        val tokenPostRequests = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                when {
                    url.endsWith("/oauth/token") -> {
                        tokenPostRequests.add(url)
                        jsonResponse(
                            chain,
                            """{"access_token":"simkl_tok_456","token_type":"bearer","scope":"public"}""",
                        )
                    }
                    url.endsWith("/users/settings") -> {
                        jsonResponse(
                            chain,
                            """{"user":{"name":"TestUser","avatar":"https://example.invalid/a.png"},"account":{"id":42}}""",
                        )
                    }
                    else -> jsonResponse(chain, "{}", code = 404)
                }
            })
            .build()
        app = Requests(baseClient = client, responseParser = savedApp.responseParser)

        try {
            // Unsolicited deep link when no OAuth flow is active must fail without calling /oauth/token
            AuthRepo.setOAuthPayload(simkl.idPrefix, null)
            assertFalse(
                repo.login("cloudstreamapp://simkl?code=INERT_MARKER"),
                "Unsolicited deep link without state must return false",
            )
            assertEquals(0, tokenPostRequests.size, "Unsolicited deep link must never POST to /oauth/token")

            // Start a legitimate OAuth flow
            val page = simkl.loginRequest()
            assertNotNull(page)
            val state = assertNotNull(page.payload)
            AuthRepo.setOAuthPayload(simkl.idPrefix, state)

            // Bogus callback with mismatched state must fail without clearing the active payload
            assertFalse(
                repo.login("cloudstreamapp://simkl?code=BOGUS&state=wrong"),
                "Mismatched callback must return false",
            )
            assertEquals(0, tokenPostRequests.size, "Mismatched callback must never POST to /oauth/token")
            assertEquals(
                state,
                AuthRepo.getOAuthPayload(simkl.idPrefix),
                "Failed mismatched callback must not clear an in-progress OAuth payload",
            )

            // Legitimate callback succeeds and consumes the OAuth payload
            val validCallback = "http://localhost:52526/simkl?code=VALID_CODE&state=$state"
            assertTrue(repo.login(validCallback), "Valid callback must succeed")
            assertEquals(1, tokenPostRequests.size, "Valid callback should POST once to /oauth/token")
            assertNull(
                AuthRepo.getOAuthPayload(simkl.idPrefix),
                "OAuth payload must be cleared after successful token exchange",
            )

            // Replaying the same callback URL must now fail with zero additional /oauth/token POSTs
            assertFalse(repo.login(validCallback), "Replayed callback must be rejected after payload consumption")
            assertEquals(1, tokenPostRequests.size, "Replayed callback must never POST to /oauth/token again")
        } finally {
            app = savedApp
            AuthRepo.setOAuthPayload(simkl.idPrefix, savedPayload)
            synchronized(AccountManager.cachedAccounts) {
                if (savedAccounts != null) {
                    AccountManager.cachedAccounts[simkl.idPrefix] = savedAccounts
                } else {
                    AccountManager.cachedAccounts.remove(simkl.idPrefix)
                }
            }
            synchronized(AccountManager.cachedAccountIds) {
                if (savedAccountId != null) {
                    AccountManager.cachedAccountIds[simkl.idPrefix] = savedAccountId
                } else {
                    AccountManager.cachedAccountIds.remove(simkl.idPrefix)
                }
            }
        }
    }
}
