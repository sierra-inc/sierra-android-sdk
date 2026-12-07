// Copyright Sierra

package ai.sierra.sdk

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A child frame such as the MCP UI template must not read startup data or reach the host. The page
 * adds an opaque-origin sandboxed frame and a same-origin one, which matches the bridge's origin
 * rule. Each frame reports what it can see in its own window and then calls its own bridge object.
 * The main frame makes the same calls after both reports arrive. A same-origin child with scripts
 * can still reach `parent` directly, so it is as trusted as the page itself; this test does not
 * cover that, and the MCP UI template runs in an opaque origin.
 */
@RunWith(AndroidJUnit4::class)
class AgentChatViewChildFrameTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun childFramesCannotReadStartupDataOrCallTheHost() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))

        val hostCalls = CountDownLatch(2)
        val secretNames = mutableListOf<String>()
        var identityRefreshes = 0
        val listener = object : ConversationEventListener {
            override fun onSecretExpiry(
                secretName: String,
                replyHandler: (SecretExpiryResult) -> Unit,
            ) {
                secretNames.add(secretName)
                hostCalls.countDown()
            }

            override fun onUserIdentityTokenExpiry(replyHandler: (SecretExpiryResult) -> Unit) {
                identityRefreshes++
                hostCalls.countDown()
            }
        }
        val storage = ConversationStorage(PersistenceMode.MEMORY, "child-frame-test", null).apply {
            setItem("synthetic-stored-key", "synthetic-stored-value")
        }
        lateinit var chatView: AgentChatView
        instrumentation.runOnMainSync {
            chatView = AgentChatView(
                context = ApplicationProvider.getApplicationContext<Context>(),
                agentConfig = AgentConfig(token = "test-token"),
                options = AgentChatControllerOptions(
                    name = "Test Agent",
                    userIdentityToken = "synthetic-identity-token",
                    conversationOptions = ConversationOptions(
                        variables = mapOf("synthetic-variable" to "synthetic-variable-value"),
                        secrets = mapOf("synthetic-secret" to "synthetic-secret-value"),
                    ),
                ),
                conversationState = null,
                conversationID = null,
                listener = listener,
                storage = storage,
                fileChooserLauncher = null,
                onConversationEndedInternal = null,
                onDispose = null,
                viewId = R.id.sierra_agent_chat_view,
            )
            chatView.chatWebView().webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? = if (request.url.path == "/agent/test-token/mobile") {
                    WebResourceResponse("text/html", "utf-8", CHAT_PAGE.byteInputStream())
                } else {
                    null
                }
            }
            chatView.initialize()
        }

        try {
            assertTrue(hostCalls.await(30, TimeUnit.SECONDS))
            val page = evaluateInMainFrame(chatView, PAGE_STATE)
            instrumentation.runOnMainSync {
                assertEquals(listOf("main-secret"), secretNames)
                assertEquals(1, identityRefreshes)
                assertEquals("main-value", storage.getItem("main-key"))
                assertNull(storage.getItem("child-key"))
                assertEquals("synthetic-stored-value", storage.getItem("synthetic-stored-key"))
            }

            assertEquals("undefined", page.getString("androidSDK"))
            assertEquals(
                "synthetic-secret-value",
                page.getJSONObject("memory").getJSONObject("secrets").getString("synthetic-secret"),
            )
            assertEquals(
                "synthetic-stored-value",
                page.getJSONObject("storage").getString("synthetic-stored-key"),
            )
            assertTrue(page.getJSONObject("capabilities").getBoolean("chatMessageBridge"))
            val reports = page.getJSONArray("childReports")
            assertEquals(2, reports.length())
            for (i in 0 until reports.length()) {
                val report = reports.getJSONObject(i)
                for (name in CHILD_GLOBALS) {
                    assertEquals(name, "undefined", report.getString(name))
                }
            }
        } finally {
            instrumentation.runOnMainSync { chatView.dispose() }
        }
    }

    private fun evaluateInMainFrame(chatView: AgentChatView, script: String): JSONObject {
        val done = CountDownLatch(1)
        var result: String? = null
        instrumentation.runOnMainSync {
            chatView.chatWebView().evaluateJavascript(script) {
                result = it
                done.countDown()
            }
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        return JSONObject(JSONTokener(result).nextValue() as String)
    }

    private fun AgentChatView.chatWebView(): WebView =
        (0 until childCount).map(::getChildAt).filterIsInstance<WebView>().single()

    private companion object {
        val CHILD_GLOBALS = listOf(
            "androidSDK",
            "memory",
            "conversation",
            "storage",
            "capabilities",
        )

        const val PAGE_STATE = """JSON.stringify({
            androidSDK: typeof window.AndroidSDK,
            memory: window.__sierraInitialMemory,
            storage: window.__sierraSyncStorage,
            capabilities: window.__sierraMobileCapabilities,
            childReports: window.childReports,
        })"""

        const val CHAT_PAGE = """<!doctype html>
<html><body><script>
window.childReports = [];
function send(message) {
    window.SierraAndroidChat.postMessage(JSON.stringify(message));
}
function child() {
    var report = {
        androidSDK: typeof window.AndroidSDK,
        memory: typeof window.__sierraInitialMemory,
        conversation: typeof window.__sierraInitialConversation,
        storage: typeof window.__sierraSyncStorage,
        capabilities: typeof window.__sierraMobileCapabilities,
    };
    if (window.SierraAndroidChat) {
        var post = function (message) {
            window.SierraAndroidChat.postMessage(JSON.stringify(message));
        };
        post({ type: 'onSecretExpiry', secretName: 'child-secret', callbackId: 'child-1' });
        post({ type: 'onUserIdentityTokenExpiry', callbackId: 'child-2' });
        post({ type: 'storeValue', key: 'child-key', value: 'child-value' });
        post({ type: 'clearStorage' });
    }
    parent.postMessage(report, '*');
}
window.addEventListener('message', function (event) {
    window.childReports.push(event.data);
    if (window.childReports.length === 2) {
        send({ type: 'storeValue', key: 'main-key', value: 'main-value' });
        send({ type: 'onSecretExpiry', secretName: 'main-secret', callbackId: 'main-1' });
        send({ type: 'onUserIdentityTokenExpiry', callbackId: 'main-2' });
    }
});
['allow-scripts', 'allow-scripts allow-same-origin'].forEach(function (sandbox) {
    var frame = document.createElement('iframe');
    frame.setAttribute('sandbox', sandbox);
    frame.srcdoc = '<script>(' + child.toString() + ')()<\/script>';
    document.body.appendChild(frame);
});
</script></body></html>"""
    }
}
