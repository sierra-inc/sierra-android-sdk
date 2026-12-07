// Copyright Sierra

package ai.sierra.sdk

import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Robolectric has no WebView provider, so the chat view would fail closed and never load. Tests that
 * load the chat apply these to a single class, so the voice renderer keeps its default behavior.
 */
@Implements(WebViewFeature::class)
class ShadowChatWebViewFeature {
    companion object {
        @JvmStatic
        @Implementation
        fun isFeatureSupported(feature: String): Boolean = true
    }
}

@Implements(WebViewCompat::class)
class ShadowChatWebViewCompat {
    companion object {
        @JvmStatic
        @Implementation
        fun addWebMessageListener(
            webView: WebView,
            jsObjectName: String,
            allowedOriginRules: Set<String>,
            listener: WebViewCompat.WebMessageListener,
        ) {}

        @JvmStatic
        @Implementation
        fun removeWebMessageListener(webView: WebView, jsObjectName: String) {}

        @JvmStatic
        @Implementation
        fun addDocumentStartJavaScript(
            webView: WebView,
            script: String,
            allowedOriginRules: Set<String>,
        ): ScriptHandler = ScriptHandler {}
    }
}
