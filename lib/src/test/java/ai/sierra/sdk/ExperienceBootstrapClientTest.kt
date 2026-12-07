// Copyright Sierra
@file:OptIn(SierraInternalApi::class)

package ai.sierra.sdk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ExperienceBootstrapClientTest {
    private val config = AgentConfig(token = "agent-token", target = "staging-target")
    private val accessToken = setOf(ExperienceBootstrapCapability.ACCESS_TOKEN)
    private var nowMillis = 1_800_000_000_000L
    // Runs fetches and callbacks inline, so a background refresh finishes before fetch returns.
    private val client = ExperienceBootstrapClient(now = { nowMillis }, executor = { it.run() }, callbackExecutor = { it.run() })
    private val requests = mutableListOf<JSONObject>()

    @Test
    fun reusesTokenUntilItNearsExpiryThenFetchesAgain() {
        val transport = stubTransport { tokenResponse("token-${requests.size}", nowMillis + 10 * 60_000) }

        val first = fetch(accessToken, transport)
        assertEquals("token-1", first.accessToken)
        assertEquals(ExperienceBootstrapResult.Source.NETWORK, first.source)
        assertFalse(first.response!!.has("session"))

        val request = requests.single()
        assertEquals("agent-token", request.getString("agentToken"))
        assertEquals("staging-target", request.getString("release"))
        assertTrue(request.getJSONObject("context").getBoolean("isNativeMobile"))
        assertEquals("user-identity-token", request.getJSONObject("context").getString("userIdentityToken"))
        assertTrue(
            request.getJSONObject("requestedCapabilities").getJSONObject("accessToken").getBoolean("enabled"),
        )

        // A cache hit answers at once and refreshes the response in the background without minting a token.
        val second = fetch(accessToken, transport)
        assertEquals("token-1", second.accessToken)
        assertEquals(ExperienceBootstrapResult.Source.CACHE, second.source)
        assertEquals(2, requests.size)
        assertFalse(requests.last().has("requestedCapabilities"))
        assertEquals("token-1", fetch(accessToken, transport).accessToken)

        nowMillis += 10 * 60_000 - ExperienceBootstrapClient.ACCESS_TOKEN_REFRESH_MARGIN_MILLIS
        val third = fetch(accessToken, transport)
        assertEquals("token-4", third.accessToken)
        assertEquals(ExperienceBootstrapResult.Source.NETWORK, third.source)
    }

    @Test
    fun cachesTokenWhoseExpiryHasFractionalSeconds() {
        val transport = stubTransport {
            tokenResponse("token-${requests.size}", nowMillis + 10 * 60_000, fraction = ".123456789")
        }

        assertEquals("token-1", fetch(accessToken, transport).accessToken)
        assertEquals(ExperienceBootstrapResult.Source.CACHE, fetch(accessToken, transport).source)
    }

    @Test
    fun answersFromTheCacheWhenBootstrapGivesNoTokenAndKeepsAsking() {
        val transport = stubTransport { """{"status":"ready","experience":{},"session":{"id":"session"}}""" }

        assertNull(fetch(accessToken, transport).accessToken)

        // A bot that is not allowlisted gets no token, so later connections do not wait on bootstrap.
        val second = fetch(accessToken, transport)
        assertNull(second.accessToken)
        assertEquals(ExperienceBootstrapResult.Source.CACHE, second.source)
        assertEquals(2, requests.size)
        assertTrue(requests.last().has("requestedCapabilities"))
    }

    @Test
    fun requestWithoutAccessTokenOmitsItAndKeepsTheCachedToken() {
        val transport = stubTransport { tokenResponse("token-${requests.size}", nowMillis + 10 * 60_000) }
        assertEquals("token-1", fetch(accessToken, transport).accessToken)

        val withoutToken = fetch(emptySet(), transport)
        assertNull(withoutToken.accessToken)
        assertFalse(requests.last().has("requestedCapabilities"))

        assertEquals("token-1", fetch(accessToken, transport).accessToken)
    }

    @Test
    fun fallsBackToTheCachedResponseWhenBootstrapFails() {
        var fail = false
        val transport = stubTransport {
            if (fail) throw IOException("offline")
            """{"status":"ready","experience":{"agent":{"token":"agent-token"}}}"""
        }
        fetch(emptySet(), transport)
        fail = true

        // A token request misses the cache, so it waits for the network and falls back on failure.
        val fallback = fetch(accessToken, transport)
        assertEquals(ExperienceBootstrapResult.Source.CACHE, fallback.source)
        assertEquals("agent-token", fallback.response!!.getJSONObject("experience").getJSONObject("agent").getString("token"))
        assertNull(fallback.accessToken)

        val uncached = fetch(emptySet(), transport, AgentConfig(token = "other-agent"))
        assertEquals(ExperienceBootstrapResult.Source.NO_RESPONSE, uncached.source)
        assertNull(uncached.response)
    }

    private fun fetch(
        capabilities: Set<ExperienceBootstrapCapability>,
        transport: ExperienceBootstrapTransport,
        agentConfig: AgentConfig = config,
    ): ExperienceBootstrapResult {
        var result: ExperienceBootstrapResult? = null
        client.fetch(agentConfig, "user-identity-token", capabilities, "test-agent", transport) { result = it }
        return result!!
    }

    private fun stubTransport(body: () -> String) = ExperienceBootstrapTransport { _, requestBody, _ ->
        requests.add(JSONObject(requestBody))
        ExperienceBootstrapHttpResponse(200, body())
    }

    private fun tokenResponse(token: String, expiresAtMillis: Long, fraction: String = ""): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return JSONObject()
            .put("status", "ready")
            .put("experience", JSONObject())
            .put(
                "session",
                JSONObject().put("id", "session").put(
                    "accessToken",
                    JSONObject()
                        .put("token", token)
                        .put("expiresAt", "${format.format(Date(expiresAtMillis))}${fraction}Z")
                        .put("scope", "voice"),
                ),
            )
            .toString()
    }
}
