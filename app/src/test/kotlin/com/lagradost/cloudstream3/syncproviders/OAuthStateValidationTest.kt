package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.syncproviders.providers.AniListApi
import com.lagradost.cloudstream3.syncproviders.providers.MALApi
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OAuthStateValidationTest {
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
}
