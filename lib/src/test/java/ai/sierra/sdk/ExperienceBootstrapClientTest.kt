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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ExperienceBootstrapClientTest {
    private val config = AgentConfig(token = "agent-token", target = "staging-target")
    // Runs fetches and callbacks inline, so a background refresh finishes before fetch returns.
    private val client = ExperienceBootstrapClient(executor = { it.run() }, callbackExecutor = { it.run() })
    private val requests = mutableListOf<JSONObject>()

    @Test
    fun cachesTheResponseAndRefreshesItInTheBackground() {
        val transport = stubTransport { """{"status":"ready","experience":{},"session":{"id":"session"}}""" }

        val first = fetch(transport)
        assertEquals(ExperienceBootstrapResult.Source.NETWORK, first.source)
        assertFalse(first.response!!.has("session"))

        val request = requests.single()
        assertEquals("agent-token", request.getString("agentToken"))
        assertEquals("staging-target", request.getString("release"))
        assertTrue(request.getJSONObject("context").getBoolean("isNativeMobile"))
        assertEquals("user-identity-token", request.getJSONObject("context").getString("userIdentityToken"))
        assertFalse(request.has("requestedCapabilities"))

        // A cache hit answers at once and refreshes the response in the background.
        val second = fetch(transport)
        assertEquals(ExperienceBootstrapResult.Source.CACHE, second.source)
        assertEquals(2, requests.size)
    }

    @Test
    fun fallsBackToTheCachedResponseWhenBootstrapFails() {
        var fail = false
        val transport = stubTransport {
            if (fail) throw IOException("offline")
            """{"status":"ready","experience":{"agent":{"token":"agent-token"}}}"""
        }
        fetch(transport)
        fail = true

        val fallback = fetch(transport)
        assertEquals(ExperienceBootstrapResult.Source.CACHE, fallback.source)
        assertEquals("agent-token", fallback.response!!.getJSONObject("experience").getJSONObject("agent").getString("token"))

        val uncached = fetch(transport, AgentConfig(token = "other-agent"))
        assertEquals(ExperienceBootstrapResult.Source.NO_RESPONSE, uncached.source)
        assertNull(uncached.response)
    }

    private fun fetch(
        transport: ExperienceBootstrapTransport,
        agentConfig: AgentConfig = config,
    ): ExperienceBootstrapResult {
        var result: ExperienceBootstrapResult? = null
        client.fetch(agentConfig, "user-identity-token", "test-agent", transport) { result = it }
        return result!!
    }

    private fun stubTransport(body: () -> String) = ExperienceBootstrapTransport { _, requestBody, _ ->
        requests.add(JSONObject(requestBody))
        ExperienceBootstrapHttpResponse(200, body())
    }
}
