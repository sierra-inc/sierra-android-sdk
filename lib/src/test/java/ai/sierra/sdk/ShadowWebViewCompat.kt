// Copyright Sierra

package ai.sierra.sdk

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowWebView

/**
 * Robolectric's WebView has no WebView provider, so it supports no androidx.webkit features. This
 * reports every feature as supported unless a test lists it in [unsupported]. Robolectric does not
 * reset static state in these shadows, so a test that sets [unsupported] must restore it.
 */
@Implements(WebViewFeature::class)
class ShadowWebViewFeature {
    companion object {
        var unsupported = emptySet<String>()

        @JvmStatic
        @Implementation
        fun isFeatureSupported(feature: String): Boolean = feature !in unsupported
    }
}

/** Records the chat bridge listener and document-start scripts that [AgentChatView] registers. */
@Implements(WebViewCompat::class)
class ShadowWebViewCompat {
    private class Listener(val origin: String, val listener: WebViewCompat.WebMessageListener)

    companion object {
        private val listeners = mutableMapOf<WebView, Listener>()
        private val scripts = mutableMapOf<WebView, MutableList<String>>()

        @JvmStatic
        @Implementation
        fun addWebMessageListener(
            webView: WebView,
            jsObjectName: String,
            allowedOriginRules: Set<String>,
            listener: WebViewCompat.WebMessageListener,
        ) {
            check(jsObjectName == "SierraAndroidChat")
            listeners[webView] = Listener(allowedOriginRules.single(), listener)
        }

        @JvmStatic
        @Implementation
        fun removeWebMessageListener(webView: WebView, jsObjectName: String) {
            listeners.remove(webView)
        }

        @JvmStatic
        @Implementation
        fun addDocumentStartJavaScript(
            webView: WebView,
            script: String,
            allowedOriginRules: Set<String>,
        ): ScriptHandler {
            val registered = scripts.getOrPut(webView) { mutableListOf() }
            registered.add(script)
            return ScriptHandler { registered.remove(script) }
        }

        /** Sends a `SierraAndroidChat.postMessage` call from a frame on the chat origin. */
        fun postChatMessage(shadow: ShadowWebView, message: JSONObject, isMainFrame: Boolean) {
            val webView = listeners.keys.single { shadowOf(it) === shadow }
            val registered = listeners.getValue(webView)
            registered.listener.onPostMessage(
                webView,
                WebMessageCompat(message.toString()),
                Uri.parse(registered.origin),
                isMainFrame,
                object : JavaScriptReplyProxy() {
                    override fun postMessage(message: String) {}

                    override fun postMessage(arrayBuffer: ByteArray) {}
                },
            )
        }

        /** The value the current document-start scripts assign to `window.<name>`. */
        fun documentStartGlobal(shadow: ShadowWebView, name: String): JSONObject {
            val prefix = "if (window === window.top) { window.$name = "
            val webView = scripts.keys.single { shadowOf(it) === shadow }
            val script = scripts.getValue(webView).single { it.startsWith(prefix) }
            return JSONObject(script.removePrefix(prefix).removeSuffix("; }"))
        }    }
}
