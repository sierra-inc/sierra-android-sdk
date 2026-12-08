// Copyright Sierra
@file:OptIn(SierraInternalApi::class, ExperimentalNativeComposerApi::class)

package ai.sierra.sdk

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorInt
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread

internal fun createFileChooserIntent(
    context: Context,
    acceptTypes: Array<String>?,
    allowMultiple: Boolean,
): Intent {
    val acceptedMimeTypes = acceptTypes
        .orEmpty()
        .flatMap { it.split(',') }
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && !it.startsWith('.') }

    if (acceptedMimeTypes.isEmpty()) {
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
        }
    }

    val isImageType = { type: String -> type.startsWith("image/") && type.length > "image/".length }
    val photoPickerIntent = ActivityResultContracts.PickVisualMedia().createIntent(
        context,
        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
    )
    if (acceptedMimeTypes.all(isImageType)) {
        return photoPickerIntent
    }

    val getContentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, acceptedMimeTypes.toTypedArray())
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
    }
    if (acceptedMimeTypes.none { isImageType(it) || it == "*/*" }) {
        return getContentIntent
    }
    return Intent.createChooser(getContentIntent, null).apply {
        putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(photoPickerIntent))
    }
}

/**
 * The native loading color. With Agent Studio styling, the web embed paints the background, as it
 * does for translucent backgrounds.
 */
@ColorInt
private fun nativeBackgroundColor(
    @ColorInt background: Int?,
    useConfiguredStyle: Boolean,
): Int? = if (useConfiguredStyle) {
    Color.TRANSPARENT
} else {
    background?.let { if (Color.alpha(it) == 255) it else Color.TRANSPARENT }
}

/** A plain Android View that hosts Sierra agent chat. */
@SuppressLint("ViewConstructor")
class AgentChatView internal constructor(
    context: Context,
    private val agentConfig: AgentConfig,
    private val options: AgentChatControllerOptions,
    private val conversationState: String?,
    private val conversationID: String?,
    private val listener: ConversationEventListener?,
    private val storage: ConversationStorage?,
    private val fileChooserLauncher: ((Intent) -> Unit)?,
    private val onConversationEndedInternal: (() -> Unit)?,
    private val onDispose: ((AgentChatView) -> Unit)?,
    viewId: Int,
    private val reconnectVoice: ReconnectVoiceAction? = null,
) : FrameLayout(context) {
    private val webView: WebView
    private val chatOrigin =
        Uri.parse(agentConfig.url).let { "${it.scheme}://${it.encodedAuthority}" }
    // Without both features the SDK cannot keep startup data and bridge calls out of child frames,
    // so the chat does not load at all.
    private val chatBridgeSupported =
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    private val bootstrapScripts = mutableListOf<ScriptHandler>()
    private val reconnectVoiceEnabled = reconnectVoice != null && chatBridgeSupported
    private val loadingSpinner: ProgressBar
    private val visibleWindowFrame = Rect()
    private val windowLocation = IntArray(2)
    private val topInsetTypes =
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
    private var hostTopPadding = paddingTop
    private var hostBottomPadding = paddingBottom
    private var appliedTopInsetPadding = 0
    private var appliedImeBottomPadding = 0
    private val insetLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        val topInset = ViewCompat.getRootWindowInsets(this)
            ?.getInsets(topInsetTypes)
            ?.top
            ?: 0
        applyTopInsetPadding(currentTopInsetOverlap(topInset))
        applyImeBottomPadding(currentImeOverlap())
    }
    /** Handler/runnable for the fallback reveal of a resumed conversation. */
    private val revealHandler = Handler(Looper.getMainLooper())
    private var revealFallbackRunnable: Runnable? = null
    /**
     * Whether the web content has been revealed (spinner hidden, web view faded in). The reveal
     * runs only once per load so repeated readiness signals don't re-trigger the animation.
     */
    private var didRevealContent = false
    /**
     * Flag used to keep track that of whether the web view successfully loaded or not. We only
     * restore state (and avoid reloading the URL) if the last load was successful.
     * */
    private var pageLoaded = false
    private var initialized = false
    private var hostResumed = false
    private var embedOpened = false
    private var reportedAppStatus: AppStatus? = null
    private var currentUserIdentityToken = options.userIdentityToken?.takeIf { it.isNotEmpty() }
    // What a recreated view resumes. Replaced as a whole, so a save never observes a half-applied
    // transition. The embed does not report the list it shows on load, so that starts here.
    private var resumeState = ResumeState(
        conversationListShown = options.enableConversationList &&
            options.showConversationListByDefault &&
            currentUserIdentityToken != null &&
            conversationState.isNullOrEmpty() &&
            conversationID.isNullOrEmpty(),
    )
    private var disposed = false
    private var initializeOnAttach = false
    private var initializationPosted = false
    private var pendingRestoreState: Bundle? = null
    private var observedLifecycleOwner: LifecycleOwner? = null
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> onHostResume()
            Lifecycle.Event.ON_PAUSE -> onHostPause()
            Lifecycle.Event.ON_DESTROY -> dispose()
            else -> Unit
        }
    }
    /**
     * Callback for file chooser results from the WebView.
     * Used to pass selected file URIs back to the WebView's file input element.
     */
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var printWebView: WebView? = null
    // Tracks in-flight addAgentTags requests by callback ID, with a monotonic counter for IDs.
    // Both are confined to the main thread (addAgentTags marshals onto it before touching them).
    private val pendingAddAgentTagsCallbacks = mutableMapOf<String, PendingAddAgentTags>()
    private var nextAddAgentTagsCallbackID = 0

    private class PendingAddAgentTags(
        val callback: (Boolean) -> Unit,
        val timeout: Runnable,
    )

    // The chat's composer state from `onComposerStateChange`, or null until the loaded chat or the
    // new conversation reports it. Chat web content that predates `onComposerStateChange` never
    // sets it. composerStateConversationEnded is set when the conversation shown ends and cleared
    // when a new composer state is awaited, so a waiting first send fails at once. Main thread only.
    private var composerState: ComposerState? = null
    private var composerStateConversationEnded = false

    // Native-composer send state, confined to the main thread. sendReadyObserved is set once the
    // chat first reports canSendMessage, or proves to be legacy content that never reports it.
    // Sends wait for the chat only until then; later sends go straight to the chat, which answers
    // notReady itself.
    private var sendReadyObserved = false
    private val sendReadyWaiters = mutableListOf<PendingSendReady>()
    // Bumped on every send-state change so a bridge probe in flight during a change re-checks.
    private var sendStateVersion = 0
    private var bridgeProbeInFlight = false
    private val pendingSendResults = mutableMapOf<String, PendingSendResult>()
    private var nextSendCallbackID = 0

    private class PendingSendReady(
        val onReady: (ChatSendException?) -> Unit,
        val timeout: Runnable,
    )

    private class PendingSendResult(
        val requiresResult: Boolean,
        val onResult: (ChatSendException?) -> Unit,
    )

    init {
        id = viewId
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        // An opaque app background fills the top inset area, which the WebView does not cover.
        setBackgroundColor(
            options.chatStyle.colors.background?.takeIf { Color.alpha(it) == 255 }
                ?: Color.TRANSPARENT,
        )
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, windowInsets ->
            val systemBarsType = WindowInsetsCompat.Type.systemBars()
            val displayCutoutType = WindowInsetsCompat.Type.displayCutout()
            val systemBars = windowInsets.getInsets(systemBarsType)
            val displayCutout = windowInsets.getInsets(displayCutoutType)
            val topInset = windowInsets.getInsets(topInsetTypes).top
            applyTopInsetPadding(currentTopInsetOverlap(topInset))
            applyImeBottomPadding(currentImeOverlap())

            // The container accounts for these overlaps, so do not let WebView apply them again.
            val remainingInsets = WindowInsetsCompat.Builder(windowInsets)
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
                .setVisible(WindowInsetsCompat.Type.ime(), false)
            if (!options.hideTitleBar) {
                remainingInsets.setInsets(
                    systemBarsType,
                    Insets.of(systemBars.left, 0, systemBars.right, systemBars.bottom),
                )
                remainingInsets.setInsets(
                    displayCutoutType,
                    Insets.of(displayCutout.left, 0, displayCutout.right, displayCutout.bottom),
                )
            }
            remainingInsets.build()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            WebView.startSafeBrowsing(context) {}
        }
        webView = createWebView()
        if (chatBridgeSupported) {
            addChatMessageListener()
        }
        loadingSpinner = ProgressBar(context).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
            visibility = View.VISIBLE
        }
        addView(webView)
        addView(loadingSpinner)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val chatWebViewClient = ChatWebViewClient(this, agentConfig, listener)
        return WebView(context).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // Keep the web content hidden until the embed reports it is ready,
            // preventing transient web loading states from flashing onscreen.
            alpha = 0f
            // Set background color to match chat style to avoid white flash while loading
            @Suppress("DEPRECATION")
            val useConfiguredStyle = options.useConfiguredStyle
            nativeBackgroundColor(options.chatStyle.colors.background, useConfiguredStyle)
                ?.let { setBackgroundColor(it) }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = generateUserAgent(context)
            // Sierra WebView hardening (CWE-693). Inlined adjacent to the WebView construction so
            // SAST tools recognize the defenses; do not factor into a helper.
            settings.allowFileAccess = false
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            webViewClient = chatWebViewClient
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?,
                ): Boolean {
                    // Cancel any pending callback
                    this@AgentChatView.filePathCallback?.onReceiveValue(null)
                    this@AgentChatView.filePathCallback = filePathCallback

                    val launcher = fileChooserLauncher
                    if (launcher == null) {
                        this@AgentChatView.filePathCallback?.onReceiveValue(null)
                        this@AgentChatView.filePathCallback = null
                        return false
                    }
                    val intent = createFileChooserIntent(
                        context = context,
                        acceptTypes = fileChooserParams?.acceptTypes,
                        allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE,
                    )
                    return try {
                        launcher(intent)
                        true
                    } catch (e: Exception) {
                        Log.e(TAG, "Cannot launch file chooser", e)
                        this@AgentChatView.filePathCallback?.onReceiveValue(null)
                        this@AgentChatView.filePathCallback = null
                        false
                    }
                }
            }
        }
    }

    /**
     * Receives every web-to-native call. Unlike a JavaScript interface, WebView injects
     * `SierraAndroidChat` only into frames on the chat origin, and this drops anything that is not
     * from the main frame, so a child frame such as an MCP UI template cannot reach the host.
     * WebView calls the listener on the main thread.
     */
    private fun addChatMessageListener() {
        WebViewCompat.addWebMessageListener(
            webView,
            CHAT_MESSAGE_BRIDGE_NAME,
            setOf(chatOrigin),
        ) { _, message, _, isMainFrame, _ ->
            if (!isMainFrame || disposed || message.type != WebMessageCompat.TYPE_STRING) {
                return@addWebMessageListener
            }
            try {
                handleChatMessage(JSONObject(message.data ?: return@addWebMessageListener))
            } catch (e: JSONException) {
                Log.w(TAG, "Ignoring malformed chat message", e)
            }
        }
    }

    private fun handleChatMessage(message: JSONObject) {
        when (message.optString("type")) {
            "onOpen" -> {
                onEmbedOpened()
                val isNewConversation = message.optBoolean("isNewConversation", true)
                if (isNewConversation) {
                    // New conversation: the greeting is already rendered, so reveal now.
                    showWebContent()
                } else {
                    // Resuming an existing conversation: keep the spinner up until the transcript
                    // has rendered (onConversationReady) so we don't flash an empty greeting state.
                    // A fallback guards against older embeds that never send onConversationReady.
                    scheduleRevealFallback()
                }
                listener?.onOpen(isNewConversation)
            }
            "onConversationReady" -> showWebContent()
            "onConversationIDAvailable" -> {
                val conversationID = message.getString("unprefixedConversationID")
                setActiveConversationID(conversationID)
                listener?.onConversationStart(conversationID)
            }
            "onTransfer" -> {
                val data = JSONObject(message.getString("dataJSONStr"))
                val dataMap = mutableMapOf<String, String>()
                data.optJSONArray("data")?.let { dataArray ->
                    for (i in 0 until dataArray.length()) {
                        val item = dataArray.getJSONObject(i)
                        dataMap[item.getString("key")] = item.getString("value")
                    }
                }
                listener?.onConversationTransfer(
                    ConversationTransfer(
                        data.optBoolean("isSynchronous"),
                        data.optBoolean("isContactCenter"),
                        dataMap,
                    ),
                )
            }
            "onUserMessage" -> listener?.onUserMessage()
            "onAgentMessageEnd" -> listener?.onAgentMessageEnd()
            "onExternalAgentJoin" -> listener?.onExternalAgentJoin(
                message.optStringOrNull("externalConversationID"),
                message.optStringOrNull("externalAgentID"),
            )
            "onEndChat" -> {
                listener?.onConversationEnded()
                onConversationEndedInternal?.invoke()
                composerStateConversationEnded = true
                notifySendStateChanged()
            }
            "onShowConversationList" -> {
                markConversationListShown()
                updateSendReadyWaiters()
                listener?.onShowConversationList()
            }
            "onHideConversationList" -> {
                markConversationListHidden()
                // The page reports this before the chat it opens posts its composer state.
                awaitNewComposerState()
                listener?.onHideConversationList()
            }
            "onPrint" -> printURL(message.getString("url"), message.getString("data"))
            "storeValue" -> {
                val key = message.getString("key")
                val value = message.getString("value")
                onEmbedStoredValue(key, value)
                storage?.setItem(key, value)
            }
            "clearStorage" -> {
                onEmbedClearedStorage()
                storage?.clear()
            }
            "onSecretExpiry" -> {
                val callbackId = message.getString("callbackId")
                listener?.onSecretExpiry(message.getString("secretName")) { result ->
                    resolveCallback(callbackId, result)
                }
            }
            "onUserIdentityTokenExpiry" -> {
                val callbackId = message.getString("callbackId")
                listener?.onUserIdentityTokenExpiry { result ->
                    resolveCallback(callbackId, result, ::setCurrentUserIdentityToken)
                }
            }
            "onAddAgentTagsResult" -> onAddAgentTagsResult(
                message.getString("callbackId"),
                message.getBoolean("added"),
            )
            "onNewConversation" -> {
                awaitNewComposerState()
                listener?.onNewConversation()
            }
            "onComposerStateChange" -> {
                val state = ComposerState.fromBridgeMessage(message)
                if (state != null) {
                    onComposerStateChange(state)
                } else {
                    Log.w(TAG, "Ignoring onComposerStateChange without a state")
                }
            }
            SEND_RESULT_MESSAGE_TYPE -> onSendUserMessageResult(message)
            // Check against the conversation the embed last reported, not page state: a
            // recreated page or a new chat can still show an older control.
            "onReconnectVoice" -> if (
                reconnectVoiceEnabled &&
                reconnectVoice != null &&
                resumeState.activeConversationID == withoutTypePrefix(reconnectVoice.conversationID)
            ) {
                reconnectVoice.onReconnect()
            }
        }
    }

    /** Replies to a web callback. Host callbacks can complete on any thread. */
    private fun resolveCallback(
        callbackId: String,
        result: SecretExpiryResult,
        onSuccess: ((String?) -> Unit)? = null,
    ) {
        val jsCode = when (result) {
            is SecretExpiryResult.Success -> {
                val valueJSON = result.value?.let { JSONObject.quote(it) } ?: "null"
                "window.__sierraAndroidResolveCallback(${JSONObject.quote(callbackId)}, $valueJSON);"
            }
            is SecretExpiryResult.Error -> {
                "window.__sierraAndroidResolveCallback(${JSONObject.quote(callbackId)}, null, ${JSONObject.quote(result.message)});"
            }
        }.escapeJsLineSeparators()
        revealHandler.post {
            if (result is SecretExpiryResult.Success) {
                onSuccess?.invoke(result.value)
            }
            webView.evaluateJavascript(jsCode, null)
        }
    }

    /** Prints the transcript the embed asks for. Loads only an https URL on the chat origin. */
    private fun printURL(url: String, data: String) {
        val uri = Uri.parse(url)
        if (uri.scheme != "https" || "${uri.scheme}://${uri.encodedAuthority}" != chatOrigin) {
            Log.w(TAG, "Rejected onPrint with an invalid or off-origin URL")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            WebView.startSafeBrowsing(context) {}
        }
        // A WebView only for printing, held until its PrintDocumentAdapter is passed to the
        // PrintManager.
        val printWebView = WebView(context)
        this.printWebView = printWebView
        // Sierra WebView hardening (CWE-693). Inlined adjacent to the WebView construction so
        // SAST tools recognize the defenses; do not factor into a helper.
        printWebView.settings.allowFileAccess = false
        @Suppress("DEPRECATION")
        printWebView.settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        printWebView.settings.allowUniversalAccessFromFileURLs = false
        printWebView.settings.allowContentAccess = false
        printWebView.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        printWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ) = false

            override fun onPageFinished(view: WebView, url: String) {
                val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager
                printManager?.let {
                    val jobName = "Chat Transcript"
                    it.print(
                        jobName,
                        view.createPrintDocumentAdapter(jobName),
                        PrintAttributes.Builder().build(),
                    )
                }
                if (this@AgentChatView.printWebView === view) {
                    this@AgentChatView.printWebView = null
                }
            }
        }
        printWebView.postUrl(url, data.toByteArray())
    }

    /** Loads the chat, restoring [savedInstanceState] when it contains compatible WebView state. */
    internal fun initialize(savedInstanceState: Bundle? = null) {
        if (initialized || disposed) {
            return
        }
        initialized = true
        initializeOnAttach = false

        val stateToRestore = savedInstanceState ?: pendingRestoreState
        pendingRestoreState = null

        if (!chatBridgeSupported) {
            Log.e(TAG, "WebView does not support the secure chat bridge")
            stopLoadingIndicator()
            listener?.onConversationInitializationError()
            return
        }

        // Chat does not apply the response yet, and it asks for no access token: only voice needs one,
        // and every mint counts against the server's rate limits.
        ExperienceBootstrapClient.shared.fetch(
            agentConfig,
            currentUserIdentityToken,
            emptySet(),
            generateUserAgent(context, isWebView = false),
        ) {}

        if (stateToRestore != null && restoreCompatibleState(stateToRestore)) {
            return
        }

        val headers = currentUserIdentityToken?.let {
            mapOf("X-Sierra-User-Identity-Token" to it)
        } ?: emptyMap()
        refreshBootstrapScripts()
        webView.loadUrl(buildChatUrl(), headers)
    }

    /**
     * Replaces the document-start globals with ones built from current state, so every load sees
     * the same identity, storage, and resume target as its request. Reloads that the page starts
     * itself keep the last snapshot.
     */
    private fun refreshBootstrapScripts() {
        bootstrapScripts.forEach { it.remove() }
        bootstrapScripts.clear()
        val globals = listOf(
            "__sierraMobileCapabilities" to JSONObject()
                .put("onUserIdentityTokenExpiry", true)
                .put("chatMessageBridge", true)
                // This SDK receives onComposerStateChange. Keep in sync with MobileCapabilities in
                // web/sites/embed/pages/agent/{token}/mobile.tsx.
                .put("composerState", true),
            "__sierraSyncStorage" to JSONObject(storage?.getAll().orEmpty()),
            "__sierraInitialMemory" to buildInitialMemory(),
            "__sierraInitialConversation" to buildInitialConversation(),
        )
        globals.mapTo(bootstrapScripts) { (name, value) ->
            val json = value.toString().escapeJsLineSeparators()
            // Unlike iOS user scripts, these have no main-frame-only option, and a same-origin
            // child frame matches the origin rule.
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                "if (window === window.top) { window.$name = $json; }",
                setOf(chatOrigin),
            )
        }
    }

    private fun buildInitialMemory(): JSONObject {
        val variables = options.conversationOptions?.variables.orEmpty()
        val secrets = options.conversationOptions?.secrets.orEmpty()
        return JSONObject().apply {
            if (variables.isNotEmpty()) put("variables", JSONObject(variables))
            if (secrets.isNotEmpty()) put("secrets", JSONObject(secrets))
        }
    }

    /** Initializes after hierarchy state restoration has a chance to run. */
    internal fun initializeWhenAttached() {
        if (initialized || disposed) {
            return
        }
        initializeOnAttach = true
        if (isAttachedToWindow) {
            postInitialization()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnGlobalLayoutListener(insetLayoutListener)
        ViewCompat.requestApplyInsets(this)
        observeHostLifecycle()
        if (initializeOnAttach) {
            postInitialization()
        }
    }

    override fun onDetachedFromWindow() {
        if (viewTreeObserver.isAlive) {
            viewTreeObserver.removeOnGlobalLayoutListener(insetLayoutListener)
        }
        super.onDetachedFromWindow()
    }

    override fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
        hostTopPadding = updatedHostPadding(top, paddingTop, hostTopPadding)
        hostBottomPadding = updatedHostPadding(bottom, paddingBottom, hostBottomPadding)
        super.setPadding(
            left,
            hostTopPadding + appliedTopInsetPadding,
            right,
            hostBottomPadding + appliedImeBottomPadding,
        )
    }

    override fun setPaddingRelative(start: Int, top: Int, end: Int, bottom: Int) {
        hostTopPadding = updatedHostPadding(top, paddingTop, hostTopPadding)
        hostBottomPadding = updatedHostPadding(bottom, paddingBottom, hostBottomPadding)
        super.setPaddingRelative(
            start,
            hostTopPadding + appliedTopInsetPadding,
            end,
            hostBottomPadding + appliedImeBottomPadding,
        )
    }

    private fun updatedHostPadding(requested: Int, current: Int, host: Int): Int =
        if (requested == current) host else requested

    private fun currentTopInsetOverlap(topInset: Int): Int {
        if (options.hideTitleBar || !isAttachedToWindow) {
            return 0
        }
        getLocationInWindow(windowLocation)
        return calculateTopInsetOverlap(
            viewTop = windowLocation[1],
            hostTopPadding = hostTopPadding,
            topInset = topInset,
        )
    }

    private fun currentImeOverlap(): Int {
        if (!isAttachedToWindow || height == 0) {
            return 0
        }
        getWindowVisibleDisplayFrame(visibleWindowFrame)
        getLocationOnScreen(windowLocation)
        val viewBottom = windowLocation[1] + height
        val imeVisible = ViewCompat.getRootWindowInsets(this)
            ?.isVisible(WindowInsetsCompat.Type.ime())
            ?: false
        return calculateImeOverlap(
            viewBottom = viewBottom,
            visibleWindowBottom = visibleWindowFrame.bottom,
            imeVisible = imeVisible,
        )
    }

    internal fun applyImeBottomPadding(imeBottom: Int) {
        if (imeBottom == appliedImeBottomPadding) {
            return
        }
        appliedImeBottomPadding = imeBottom
        super.setPadding(paddingLeft, paddingTop, paddingRight, hostBottomPadding + imeBottom)
    }

    internal fun applyTopInsetPadding(topInset: Int) {
        if (topInset == appliedTopInsetPadding) {
            return
        }
        appliedTopInsetPadding = topInset
        super.setPadding(paddingLeft, hostTopPadding + topInset, paddingRight, paddingBottom)
    }

    private fun observeHostLifecycle() {
        val owner = findViewTreeLifecycleOwner() ?: return
        if (owner === observedLifecycleOwner) {
            return
        }
        stopObservingHostLifecycle()
        observedLifecycleOwner = owner
        owner.lifecycle.addObserver(lifecycleObserver)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            onHostResume()
        } else {
            onHostPause()
        }
    }

    private fun stopObservingHostLifecycle() {
        observedLifecycleOwner?.lifecycle?.removeObserver(lifecycleObserver)
        observedLifecycleOwner = null
    }

    private fun postInitialization() {
        if (initialized || disposed || initializationPosted) {
            return
        }
        initializationPosted = true
        post {
            initializationPosted = false
            if (isAttachedToWindow && initializeOnAttach) {
                initialize()
            }
        }
    }

    private fun buildInitialConversation(): JSONObject {
        val target = JSONObject().put("kind", "none")
        val identity = currentUserIdentityToken
        val resume = resumeState
        val resumeConversationID = resume.activeConversationID
        if (identity != null && !resumeConversationID.isNullOrEmpty()) {
            target.put("kind", "conversationID").put("conversationID", resumeConversationID)
        } else if (!resume.initialConversationConsumed) {
            if (!conversationState.isNullOrEmpty()) {
                target.put("kind", "state").put("state", conversationState)
            } else if (identity != null && !conversationID.isNullOrEmpty()) {
                target.put("kind", "conversationID").put("conversationID", conversationID)
            }
        }
        return JSONObject().put("target", target).apply {
            identity?.let { put("userIdentityToken", it) }
            if (reconnectVoiceEnabled && reconnectVoice != null) {
                put("reconnectVoiceConversationID", withoutTypePrefix(reconnectVoice.conversationID))
            }
        }
    }

    private fun buildChatUrl(): String {
        // Turn config and options into query parameters that the Android web embed expects.
        val urlBuilder = Uri.parse(agentConfig.url).buildUpon()
        if (!agentConfig.target.isNullOrEmpty()) {
            urlBuilder.appendQueryParameter("target", agentConfig.target)
        }

        // Should match the web embed's Brand shape. With explicitBrand=true, the web embed treats
        // every value here as set by the app, so it beats Agent Studio. Send only values the app
        // changed from their defaults.
        val brandMap = mutableMapOf<String, Any>(
            "greetingMessage" to options.greetingMessage,
            "errorMessage" to options.errorMessage,
            "agentTransferWaitingMessage" to options.agentTransferWaitingMessage,
            "agentTransferQueueSizeMessage" to options.agentTransferQueueSizeMessage,
            "agentTransferQueueNextMessage" to options.agentTransferQueueNextMessage,
            "agentJoinedMessage" to options.agentJoinedMessage,
            "agentLeftMessage" to options.agentLeftMessage,
        )
        if (options.name.isNotEmpty()) {
            brandMap["botName"] = options.name
        }
        options.inactivityMessage?.let { brandMap["inactivityMessage"] = it }
        if (options.messageLabelPlacement != MessageLabelPlacement.DEFAULT) {
            brandMap["messageLabelPlacement"] = options.messageLabelPlacement.value
        }
        val appStyle = options.chatStyle.toJSON()
        if (appStyle.containsKey("type") || (appStyle["colors"] as Map<*, *>).isNotEmpty()) {
            brandMap["chatStyle"] = JSONObject(appStyle).toString()
        }
        options.showTimestamps?.let { brandMap["showTimestamps"] = it }
        options.showSpeakerLabels?.let { brandMap["showBotName"] = it }
        options.showAvatars?.let { brandMap["showAvatars"] = it }
        options.hideBubbleTails?.let { brandMap["hideBubbleTails"] = it }
        options.transcriptInset?.takeIf { it.isFinite() && it >= 0 }?.let { brandMap["transcriptInset"] = it }
        options.bubbleStyle?.toJSON()?.takeIf { it.isNotEmpty() }?.let { brandMap["bubbleStyle"] = it }
        options.agentAvatarURL?.let { brandMap["agentAvatarURL"] = it }
        options.sendButtonSVG?.let { brandMap["sendButtonSVG"] = it }
        options.sendButtonDisabledSVG?.let { brandMap["sendButtonDisabledSVG"] = it }
        options.uploadButtonIconSVG?.let { brandMap["uploadButtonIconSVG"] = it }
        options.liveAgentIconSVG?.let { brandMap["liveAgentIconSVG"] = it }
        // Remove messages set to their default value so Agent Studio values or locale defaults can win.
        if (options.shouldOmitDefaultChatStrings()) {
            if (!options.hasCustomGreetingMessage()) {
                brandMap.remove("greetingMessage")
            }
            if (options.errorMessage == AgentChatControllerOptions.DEFAULTS.errorMessage) {
                brandMap.remove("errorMessage")
            }
            if (options.agentTransferWaitingMessage == AgentChatControllerOptions.DEFAULTS.agentTransferWaitingMessage) {
                brandMap.remove("agentTransferWaitingMessage")
            }
            if (options.agentTransferQueueSizeMessage == AgentChatControllerOptions.DEFAULTS.agentTransferQueueSizeMessage) {
                brandMap.remove("agentTransferQueueSizeMessage")
            }
            if (options.agentTransferQueueNextMessage == AgentChatControllerOptions.DEFAULTS.agentTransferQueueNextMessage) {
                brandMap.remove("agentTransferQueueNextMessage")
            }
            if (options.agentJoinedMessage == AgentChatControllerOptions.DEFAULTS.agentJoinedMessage) {
                brandMap.remove("agentJoinedMessage")
            }
            if (options.agentLeftMessage == AgentChatControllerOptions.DEFAULTS.agentLeftMessage) {
                brandMap.remove("agentLeftMessage")
            }
        }
        urlBuilder.appendQueryParameter("brand", JSONObject(brandMap as Map<*, *>).toString())

        // Subset of the web embed's chat UI strings.
        val chatInterfaceStringsMap = mutableMapOf(
            "newChatButtonLabel" to options.newChatButtonLabel,
            "printTranscriptMenuLabel" to options.saveTranscriptLabel,
            "endConversationMenuLabel" to options.endConversationLabel,
        )
        options.inputPlaceholder.takeIf { it.isNotEmpty() }?.let {
            chatInterfaceStringsMap["inputPlaceholder"] = it
        }
        options.disclosure?.let { chatInterfaceStringsMap["disclosure"] = it }
        options.conversationEndedMessage.takeIf { it.isNotEmpty() }?.let {
            chatInterfaceStringsMap["conversationEndedMessage"] = it
        }
        options.confirmEndConversationDialogConfirmButtonLabel?.takeIf { it.isNotEmpty() }?.let {
            chatInterfaceStringsMap["confirmEndConversationDialogConfirmButtonLabel"] = it
        }
        val reconnectVoiceLabel = reconnectVoice?.label
        if (reconnectVoiceEnabled && reconnectVoiceLabel != null) {
            chatInterfaceStringsMap["reconnectVoiceButtonLabel"] = reconnectVoiceLabel
        }
        if (options.shouldOmitDefaultChatStrings()) {
            if (options.newChatButtonLabel == AgentChatControllerOptions.DEFAULTS.newChatButtonLabel) {
                chatInterfaceStringsMap.remove("newChatButtonLabel")
            }
            if (options.saveTranscriptLabel == AgentChatControllerOptions.DEFAULTS.saveTranscriptLabel) {
                chatInterfaceStringsMap.remove("printTranscriptMenuLabel")
            }
            if (options.endConversationLabel == AgentChatControllerOptions.DEFAULTS.endConversationLabel) {
                chatInterfaceStringsMap.remove("endConversationMenuLabel")
            }
        }
        urlBuilder.appendQueryParameter(
            "chatInterfaceStrings",
            JSONObject(chatInterfaceStringsMap as Map<*, *>).toString(),
        )

        if (options.hideTitleBar) {
            urlBuilder.appendQueryParameter("hideTitleBar", "true")
        }
        if (reconnectVoiceEnabled) {
            urlBuilder.appendQueryParameter("canReconnectToVoice", "true")
        }
        urlBuilder.appendQueryParameter("persistenceMode", "custom")
        val conversationOptions = options.conversationOptions ?: ConversationOptions()
        // The custom greeting was initially a UI-only concept and thus specified via AgentChatControllerOptions,
        // but it now also affects the API, so it's in ConversationOptions. Read it from both places
        // so that old clients don't need to change anything.
        var customGreeting = conversationOptions.customGreeting
        if (customGreeting == null && options.shouldUseGreetingMessageAsCustomGreeting()) {
            customGreeting = options.greetingMessage
        }

        val locale = conversationOptions.locale ?: resources.configuration.locales[0]
        urlBuilder.appendQueryParameter("locale", locale.toLanguageTag())
        // Variables and secrets are intentionally not added to the URL. They are delivered to the
        // web embed as a document-start global (see refreshBootstrapScripts) so they cannot leak
        // into device, proxy, or analytics logs.
        if (customGreeting != null) {
            urlBuilder.appendQueryParameter("greeting", customGreeting)
        }
        urlBuilder.appendQueryParameter(
            "enableContactCenter",
            conversationOptions.enableContactCenter.toString(),
        )
        if (options.canPrintTranscript) {
            urlBuilder.appendQueryParameter("canPrintTranscript", "true")
        }
        if (options.canEndConversation) {
            urlBuilder.appendQueryParameter("canEndConversation", "true")
        }
        if (options.confirmEndConversation) {
            urlBuilder.appendQueryParameter("confirmEndConversation", "true")
        }
        if (options.confirmEndConversationMode == EndConversationConfirmationMode.LIVE_CHAT) {
            urlBuilder.appendQueryParameter(
                "confirmEndConversationMode",
                options.confirmEndConversationMode.value,
            )
        }
        if (options.footerEndConversationButton) {
            urlBuilder.appendQueryParameter("footerEndConversationButton", "true")
        }
        options.footerEndConversationButtonStyle?.toJSONString()?.let {
            urlBuilder.appendQueryParameter("footerEndConversationButtonStyle", it)
        }
        options.messageInputPresetAction?.toJSONString()?.let {
            urlBuilder.appendQueryParameter("messageInputPresetAction", it)
        }
        if (options.canStartNewChat) {
            urlBuilder.appendQueryParameter("canStartNewChat", "true")
        }
        if (!options.initialUserMessage.isNullOrEmpty()) {
            urlBuilder.appendQueryParameter("initialUserMessage", options.initialUserMessage)
        }
        if (
            options.initialUserMessageFrequency ==
            InitialUserMessageFrequency.ONCE_PER_CHAT_INSTANCE
        ) {
            urlBuilder.appendQueryParameter(
                "initialUserMessageFrequency",
                options.initialUserMessageFrequency.value,
            )
        }
        if (options.dismissKeyboardOnSend) {
            urlBuilder.appendQueryParameter("dismissKeyboardOnSend", "true")
        }
        if (options.startAtTop) {
            urlBuilder.appendQueryParameter("startAtTop", "true")
        }
        if (options.showScrollToBottom) {
            urlBuilder.appendQueryParameter("showScrollToBottom", "true")
        }
        if (options.pinDisclosure) {
            urlBuilder.appendQueryParameter("pinDisclosure", "true")
        }
        options.disclosurePosition?.let {
            urlBuilder.appendQueryParameter("disclosurePosition", it.value)
        }
        if (options.hideDisclosureDuringLiveChat) {
            urlBuilder.appendQueryParameter("hideDisclosureDuringLiveChat", "true")
        }
        if (options.disclosurePlacement != DisclosurePlacement.CONVERSATION) {
            urlBuilder.appendQueryParameter(
                "disclosurePlacement",
                options.disclosurePlacement.value,
            )
        }
        if (options.disableAutoFocus) {
            urlBuilder.appendQueryParameter("disableAutoFocus", "true")
        }
        if (options.showTitleBarDivider) {
            urlBuilder.appendQueryParameter("showTitleBarDivider", "true")
        }
        if (options.removeInputDivider) {
            urlBuilder.appendQueryParameter("removeInputDivider", "true")
        }
        options.sendButtonIcon?.let { urlBuilder.appendQueryParameter("sendButtonIcon", it.value) }
        if (options.hideComposer) {
            urlBuilder.appendQueryParameter("hideComposer", "true")
        }
        options.composerStyle?.toJSONString()?.let {
            urlBuilder.appendQueryParameter("composerStyle", it)
        }
        options.endConversationConfirmationStyle?.toJSONString()?.let {
            urlBuilder.appendQueryParameter("endConversationConfirmationStyle", it)
        }
        options.conversationEndedStyle?.toJSONString()?.let {
            urlBuilder.appendQueryParameter("conversationEndedStyle", it)
        }
        // Embed pages treat a missing param as off, which older SDKs rely on.
        @Suppress("DEPRECATION")
        if (options.useConfiguredChatStrings) {
            urlBuilder.appendQueryParameter("useConfiguredChatStrings", "true")
        }
        @Suppress("DEPRECATION")
        if (options.useConfiguredStyle) {
            urlBuilder.appendQueryParameter("useConfiguredStyle", "true")
        }
        // brand and chatInterfaceStrings hold only values the app set (see their construction).
        urlBuilder.appendQueryParameter("explicitBrand", "true")
        if (options.autoDetectChatStrings != null) {
            urlBuilder.appendQueryParameter(
                "autoDetectChatStrings",
                options.autoDetectChatStrings.toString(),
            )
        }
        if (options.autoUpdateChatStrings != null) {
            urlBuilder.appendQueryParameter(
                "autoUpdateChatStrings",
                options.autoUpdateChatStrings.toString(),
            )
        }
        options.textDirection?.let {
            urlBuilder.appendQueryParameter("textDirection", it.value)
        }
        if (options.enableConversationList) {
            urlBuilder.appendQueryParameter("enableConversationList", "true")
        }
        // A recreated view reopens the conversation list when the user was looking at it: the embed
        // only initializes the list from this flag, and the bridge target is "none" by then.
        if (options.showConversationListByDefault || resumeState.conversationListShown) {
            urlBuilder.appendQueryParameter("showConversationListByDefault", "true")
        }
        if (options.updateVariablesAndSecretsOnSessionResume) {
            urlBuilder.appendQueryParameter("updateVariablesAndSecretsOnSessionResume", "true")
        }

        return urlBuilder.build().toString()
    }

    /** Delivers the result produced by the host's file chooser launcher. */
    fun onFileChooserResult(uris: Array<Uri>?) {
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    /** Saves WebView and conversation storage state into [outState]. */
    internal fun saveState(outState: Bundle) {
        webView.saveState(outState)
        outState.putBoolean(STATE_PAGE_LOADED, pageLoaded)
        outState.putBoolean(STATE_BRIDGE_BOOTSTRAP, true)
        outState.putParcelable(
            STATE_ARGS,
            AgentChatFragmentArgs(agentConfig, options, conversationState),
        )
        outState.putString(STATE_CONVERSATION_ID, conversationID)
        outState.putString(STATE_USER_IDENTITY_TOKEN, currentUserIdentityToken)
        val resume = resumeState
        outState.putString(STATE_ACTIVE_CONVERSATION_ID, resume.activeConversationID)
        outState.putBoolean(STATE_INITIAL_CONVERSATION_CONSUMED, resume.initialConversationConsumed)
        outState.putBoolean(STATE_CONVERSATION_LIST_SHOWN, resume.conversationListShown)
        storage?.getAll()?.let { outState.putSerializable(STATE_STORAGE, HashMap(it)) }
    }

    override fun onSaveInstanceState(): Parcelable {
        return SavedState(super.onSaveInstanceState(), Bundle().also(::saveState))
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state !is SavedState) {
            super.onRestoreInstanceState(state)
            return
        }
        super.onRestoreInstanceState(state.superState)
        if (disposed) {
            return
        }
        if (initialized) {
            restoreCompatibleState(state.chatState)
        } else {
            pendingRestoreState = state.chatState
            initializeWhenAttached()
        }
    }

    private fun restoreCompatibleState(savedInstanceState: Bundle): Boolean {
        val args = AgentChatFragmentArgs(agentConfig, options, conversationState)
        val savedArgs = savedInstanceState.getParcelable<AgentChatFragmentArgs>(STATE_ARGS)
        val sameConversationInputs =
            savedInstanceState.getString(STATE_CONVERSATION_ID) == conversationID &&
                savedArgs?.conversationState == conversationState
        val sameIdentity = savedArgs?.options?.userIdentityToken == options.userIdentityToken
        // A token refreshed through the bridge, and where the user got to with it, outlive the
        // document they were issued in, as long as the host did not hand this view a different
        // identity, agent, or conversation than it saved. A different identity starts over, so
        // its own conversationState / conversationID is honored again.
        if (sameIdentity && savedInstanceState.containsKey(STATE_USER_IDENTITY_TOKEN)) {
            currentUserIdentityToken = savedInstanceState.getString(STATE_USER_IDENTITY_TOKEN)
                ?.takeIf { it.isNotEmpty() }
        }
        if (sameIdentity && sameConversationInputs && savedArgs?.agentConfig == agentConfig) {
            resumeState = ResumeState(
                activeConversationID = savedInstanceState.getString(STATE_ACTIVE_CONVERSATION_ID)
                    ?.takeIf { it.isNotEmpty() },
                initialConversationConsumed =
                    savedInstanceState.getBoolean(STATE_INITIAL_CONVERSATION_CONSUMED),
                conversationListShown =
                    savedInstanceState.getBoolean(STATE_CONVERSATION_LIST_SHOWN),
            )
        }
        // Preserve the WebView document across configuration changes when the SDK inputs are
        // unchanged. Hosts that rebuild options with new adaptive colors still fall through to
        // loadUrl below because the saved args no longer match the current args.
        if (!savedInstanceState.getBoolean(STATE_PAGE_LOADED) ||
            savedArgs != args ||
            !sameConversationInputs
        ) {
            return false
        }
        restoreStorage(savedInstanceState)
        // Old history can contain credentials in its URL. Identified navigations must also
        // reattach the SSR identity header instead of relying on WebView's saved request state, so
        // they reload through loadUrl and resume activeConversationID through the bridge.
        if (!savedInstanceState.getBoolean(STATE_BRIDGE_BOOTSTRAP) || currentUserIdentityToken != null) {
            return false
        }
        pageLoaded = true
        showWebContent()
        refreshBootstrapScripts()
        webView.restoreState(savedInstanceState)
        return true
    }

    private fun restoreStorage(savedInstanceState: Bundle) {
        @Suppress("DEPRECATION")
        val savedStorage = savedInstanceState.getSerializable(STATE_STORAGE)
            as? HashMap<String, String>
        savedStorage?.forEach { (key, value) -> storage?.setItem(key, value) }
    }

    internal fun showWebContent() {
        if (disposed) {
            return
        }
        revealFallbackRunnable?.let { revealHandler.removeCallbacks(it) }
        revealFallbackRunnable = null
        if (didRevealContent) {
            return
        }
        didRevealContent = true
        loadingSpinner.visibility = View.GONE
        webView.animate().alpha(1f).setDuration(300).start()
    }

    /**
     * Keeps the spinner up for a resumed conversation until [showWebContent] is triggered by the
     * embed's onConversationReady signal. The scheduled fallback guards against older embeds that
     * never send that signal, so the spinner is not left up indefinitely.
     */
    private fun scheduleRevealFallback() {
        if (disposed || didRevealContent || revealFallbackRunnable != null) {
            return
        }
        val runnable = Runnable { showWebContent() }
        revealFallbackRunnable = runnable
        revealHandler.postDelayed(runnable, REVEAL_FALLBACK_MS)
    }

    internal fun stopLoadingIndicator() {
        loadingSpinner.visibility = View.GONE
    }

    internal fun setPageLoaded(loaded: Boolean) {
        pageLoaded = loaded
    }

    private fun setCurrentUserIdentityToken(token: String?) {
        currentUserIdentityToken = token?.takeIf { it.isNotEmpty() }
    }

    private fun setActiveConversationID(id: String?) {
        resumeState = resumeState.copy(
            activeConversationID = id?.takeIf { it.isNotEmpty() },
            conversationListShown = false,
        )
    }

    /**
     * Drops the conversation the view was created to resume. The conversation list stays as it is:
     * the embed persists a record without a conversation ID while resetting for a new chat, and
     * that write can land after the list callbacks.
     */
    private fun leaveInitialConversation() {
        resumeState = resumeState.copy(activeConversationID = null, initialConversationConsumed = true)
    }

    /**
     * The embed clears its store when it leaves a conversation: before it reports the list opening
     * (which sets the flag again right after) and when a new chat starts from the list (before the
     * list reports hiding). Dropping the list flag here keeps a save in that second window from
     * recreating onto the list.
     */
    private fun onEmbedClearedStorage() {
        resumeState = ResumeState(initialConversationConsumed = true)
    }

    /** Opening the list also leaves the initial conversation; both land in one snapshot. */
    private fun markConversationListShown() {
        resumeState = ResumeState(
            activeConversationID = null,
            initialConversationConsumed = true,
            conversationListShown = true,
        )
    }

    private fun markConversationListHidden() {
        resumeState = resumeState.copy(conversationListShown = false)
    }

    /**
     * Mirrors the embed's persisted conversation record. Starting a new chat resets the embed's
     * state and persists a record without a conversation ID before the new conversation reports
     * one, so the native mirror must drop the old ID at the same time or a recreation in that
     * window would resume the abandoned conversation.
     */
    private fun onEmbedStoredValue(key: String, value: String) {
        if (key != persistedConversationKey(agentConfig.token)) {
            return
        }
        val persistedConversationID = try {
            JSONObject(value).optString(PERSISTED_CONVERSATION_ID_FIELD)
        } catch (e: JSONException) {
            ""
        }
        if (persistedConversationID.isEmpty()) {
            leaveInitialConversation()
        }
    }

    internal fun onHostResume() {
        hostResumed = true
        dispatchAppStatusChange(AppStatus.FOREGROUNDED)
    }

    internal fun onHostPause() {
        hostResumed = false
        dispatchAppStatusChange(AppStatus.BACKGROUNDED)
    }

    private fun onEmbedOpened() {
        embedOpened = true
        dispatchAppStatusChange(
            if (hostResumed) AppStatus.FOREGROUNDED else AppStatus.BACKGROUNDED,
        )
        notifySendStateChanged()
    }

    private fun dispatchAppStatusChange(status: AppStatus) {
        if (disposed || !embedOpened || reportedAppStatus == status) {
            return
        }
        reportedAppStatus = status
        val localTimestampMs = System.currentTimeMillis()
        webView.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('appstatuschange', " +
                "{ detail: { status: '${status.value}', localTimestampMs: $localTimestampMs } }))",
            null,
        )
    }

    /** Releases callbacks owned by this view. The host should call this when discarding the view. */
    fun dispose() {
        if (disposed) {
            return
        }
        disposed = true
        initializeOnAttach = false
        pendingRestoreState = null
        stopObservingHostLifecycle()
        revealFallbackRunnable?.let { revealHandler.removeCallbacks(it) }
        revealFallbackRunnable = null
        pendingAddAgentTagsCallbacks.values.forEach {
            revealHandler.removeCallbacks(it.timeout)
            it.callback(false)
        }
        pendingAddAgentTagsCallbacks.clear()
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        val disposedError = ChatSendException(
            ChatSendException.Code.NOT_READY,
            "The chat view was disposed before the message was sent.",
        )
        finishSendReadyWaiters(disposedError)
        val pendingSends = pendingSendResults.values.toList()
        pendingSendResults.clear()
        pendingSends.forEach { it.onResult(disposedError) }
        if (chatBridgeSupported) {
            WebViewCompat.removeWebMessageListener(webView, CHAT_MESSAGE_BRIDGE_NAME)
            bootstrapScripts.forEach { it.remove() }
            bootstrapScripts.clear()
        }
        onDispose?.invoke(this)
    }

    fun printTranscript() {
        webView.evaluateJavascript("sierraAndroid.printTranscript()", null)
    }

    fun endConversation() {
        webView.evaluateJavascript("sierraAndroid.endConversation()", null)
    }

    fun sendUserAttachment(attachments: List<UserAttachment>) {
        val payload = serializedAttachments(attachments)
        webView.evaluateJavascript(
            "sierraAndroid.sendUserAttachment(JSON.parse($payload))",
            null,
        )
    }

    fun sendUserMessage(message: String, attachments: List<UserAttachment>) {
        val payload = serializedAttachments(attachments)
        val messageJSON = JSONObject.quote(message).escapeJsLineSeparators()
        webView.evaluateJavascript(
            "sierraAndroid.sendUserMessage($messageJSON, JSON.parse($payload))",
            null,
        )
    }

    /**
     * Experimental: this API may change in future releases.
     *
     * Sends a message once the chat can accept it and reports the result on the main thread. See
     * [AgentChatController.sendUserMessage].
     */
    @ExperimentalNativeComposerApi
    fun sendUserMessage(
        message: String,
        attachments: List<UserAttachment>,
        images: List<UserImage>,
        onResult: (ChatSendException?) -> Unit,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            revealHandler.post { sendUserMessage(message, attachments, images, onResult) }
            return
        }
        whenReadyToSend { error ->
            if (error != null) {
                onResult(error)
                return@whenReadyToSend
            }
            if (images.isEmpty()) {
                deliverUserMessage(message, attachments, null, onResult)
                return@whenReadyToSend
            }
            val state = composerState
            if (state == null) {
                onResult(
                    ChatSendException(
                        ChatSendException.Code.UNSUPPORTED_WEB_VERSION,
                        ChatSendException.UNSUPPORTED_WEB_VERSION_MESSAGE,
                    ),
                )
                return@whenReadyToSend
            }
            val maxTotalBytes = state.imageUpload?.maxTotalBytes
            thread(name = "SierraChatImageEncoder") {
                // An uncaught error on this thread would crash the host app and skip onResult.
                val imagesJSON = try {
                    UserImage.encodeForBridge(images, maxTotalBytes)
                } catch (e: OutOfMemoryError) {
                    val sendError = ChatSendException(
                        ChatSendException.Code.IMAGES_TOO_LARGE,
                        "The images are too large to encode.",
                    )
                    revealHandler.post { onResult(sendError) }
                    return@thread
                } catch (e: Exception) {
                    val sendError = e as? ChatSendException ?: ChatSendException(
                        ChatSendException.Code.UNSUPPORTED_IMAGE_TYPE,
                        "The images could not be encoded: ${e.message}",
                    )
                    revealHandler.post { onResult(sendError) }
                    return@thread
                }
                revealHandler.post { deliverUserMessage(message, attachments, imagesJSON, onResult) }
            }
        }
    }

    /**
     * Calls `sierraAndroid.sendUserMessage` and reports the `SendResult` it resolves with through
     * the chat message listener. [imagesJSON] is the encoded image array, or null for none.
     */
    private fun deliverUserMessage(
        message: String,
        attachments: List<UserAttachment>,
        imagesJSON: String?,
        onResult: (ChatSendException?) -> Unit,
    ) {
        if (disposed) {
            onResult(
                ChatSendException(
                    ChatSendException.Code.NOT_READY,
                    "The chat view was disposed before the message was sent.",
                ),
            )
            return
        }
        val messageJSON = JSONObject.quote(message).escapeJsLineSeparators()
        val attachmentsJSON = serializedAttachments(attachments)
        val callbackID = "sendUserMessage_${nextSendCallbackID++}"
        pendingSendResults[callbackID] = PendingSendResult(
            requiresResult = imagesJSON != null,
            onResult = onResult,
        )
        val unsupportedMessage =
            JSONObject.quote(ChatSendException.UNSUPPORTED_WEB_VERSION_MESSAGE)
        webView.evaluateJavascript(
            """
            (function() {
                const post = function(reply) {
                    reply.type = '$SEND_RESULT_MESSAGE_TYPE';
                    reply.callbackID = ${JSONObject.quote(callbackID)};
                    window.$CHAT_MESSAGE_BRIDGE_NAME.postMessage(JSON.stringify(reply));
                };
                try {
                    const api = window.sierraAndroid;
                    const fn = api && api.sendUserMessage;
                    if (typeof fn !== 'function') {
                        post({ error: 'sendUserMessage is not available' });
                        return;
                    }
                    const images = ${imagesJSON?.escapeJsLineSeparators() ?: "[]"};
                    if (images.length > 0 && !(api.capabilities && api.capabilities.images)) {
                        post({ result: { ok: false, error: {
                            code: 'unsupportedWebVersion', message: $unsupportedMessage } } });
                        return;
                    }
                    Promise.resolve(fn.call(api, $messageJSON, JSON.parse($attachmentsJSON),
                        images.length > 0 ? images : undefined))
                        .then(function(result) {
                            post({ result: result === undefined ? null : result });
                        }, function(error) {
                            post({ error: String(error) });
                        });
                } catch (error) {
                    post({ error: String(error) });
                }
            })();
            """,
            null,
        )
    }

    private fun onSendUserMessageResult(body: JSONObject) {
        val pending = pendingSendResults.remove(body.optString("callbackID")) ?: return
        val error = if (body.has("error")) {
            ChatSendException(
                ChatSendException.Code.NOT_READY,
                "Failed to send user message: ${body.optString("error")}",
            )
        } else {
            ChatSendException.fromSendResult(body.opt("result"), pending.requiresResult)
        }
        pending.onResult(error)
    }

    private fun onComposerStateChange(state: ComposerState) {
        val previous = composerState
        composerState = state
        if (state.canSendMessage) {
            sendReadyObserved = true
        }
        if (previous?.canSendMessage != state.canSendMessage) {
            listener?.onCanSendMessageChange(state.canSendMessage)
        }
        if (previous == null || previous.imageUpload != state.imageUpload) {
            listener?.onImageUploadChange(state.imageUpload)
        }
        notifySendStateChanged()
    }

    /**
     * Calls [onReady] with null once the loaded chat can accept a message, or at once after it
     * first could. Fails with notReady when the conversation ends first, the conversation list
     * shows, or the chat does not become ready within [SEND_READY_TIMEOUT_MS]. Legacy web content,
     * which never reports its state, is ready as soon as its bridge exists.
     */
    private fun whenReadyToSend(onReady: (ChatSendException?) -> Unit) {
        if (disposed) {
            onReady(
                ChatSendException(
                    ChatSendException.Code.NOT_READY,
                    "The chat view was disposed before the message was sent.",
                ),
            )
            return
        }
        if (sendReadyObserved) {
            onReady(null)
            return
        }
        lateinit var waiter: PendingSendReady
        val timeout = Runnable {
            if (sendReadyWaiters.remove(waiter)) {
                waiter.onReady(
                    ChatSendException(
                        ChatSendException.Code.NOT_READY,
                        "The chat did not become ready to send in time.",
                    ),
                )
            }
        }
        waiter = PendingSendReady(onReady, timeout)
        sendReadyWaiters += waiter
        revealHandler.postDelayed(timeout, SEND_READY_TIMEOUT_MS)
        updateSendReadyWaiters()
    }

    /**
     * A new conversation, or the chat opened from the conversation list, reports its own composer
     * state once it is bound, and the first send waits for it.
     */
    private fun awaitNewComposerState() {
        composerState = null
        composerStateConversationEnded = false
        sendReadyObserved = false
        notifySendStateChanged()
    }

    private fun notifySendStateChanged() {
        sendStateVersion++
        updateSendReadyWaiters()
    }

    private fun updateSendReadyWaiters() {
        if (disposed || sendReadyWaiters.isEmpty()) {
            return
        }
        if (sendReadyObserved) {
            finishSendReadyWaiters(null)
            return
        }
        // Only a page that reports its composer state counts as ended here: older pages post
        // `onEndChat` but not `onNewConversation`, so the flag would never clear for them.
        if (composerStateConversationEnded && composerState != null) {
            finishSendReadyWaiters(
                ChatSendException(ChatSendException.Code.NOT_READY, "The conversation has ended."),
            )
            return
        }
        if (composerState != null) {
            failSendReadyWaitersIfListShown()
            return
        }
        if (!bridgeProbeInFlight) {
            probeBridgeGeneration()
        }
    }

    /**
     * No chat is open while the list shows, so a waiting send must not go to the chat the user
     * opens next. Legacy content keeps its behavior: the page answers the send itself.
     */
    private fun failSendReadyWaitersIfListShown() {
        if (resumeState.conversationListShown) {
            finishSendReadyWaiters(
                ChatSendException(
                    ChatSendException.Code.NOT_READY,
                    "The conversation list is showing.",
                ),
            )
        }
    }

    /**
     * Asks the page which bridge it has: `legacy` web content has `sendUserMessage` but never
     * reports `onComposerStateChange`; `composerState` content reports it once the chat is bound.
     */
    private fun probeBridgeGeneration() {
        bridgeProbeInFlight = true
        val probedVersion = sendStateVersion
        webView.evaluateJavascript(BRIDGE_GENERATION_PROBE) { value ->
            bridgeProbeInFlight = false
            if (disposed) {
                return@evaluateJavascript
            }
            if (value == "\"legacy\"") {
                // Legacy content never reports readiness, so later sends skip the probe too.
                sendReadyObserved = true
                updateSendReadyWaiters()
            } else if (sendStateVersion != probedVersion) {
                // A state change arrived during the probe; check it now.
                updateSendReadyWaiters()
            } else {
                failSendReadyWaitersIfListShown()
            }
        }
    }

    private fun finishSendReadyWaiters(error: ChatSendException?) {
        val waiters = sendReadyWaiters.toList()
        sendReadyWaiters.clear()
        waiters.forEach {
            revealHandler.removeCallbacks(it.timeout)
            it.onReady(error)
        }
    }

    private fun serializedAttachments(attachments: List<UserAttachment>): String =
        JSONObject.quote(
            JSONArray().apply {
                attachments.forEach { attachment -> put(attachment.toJSONObject()) }
            }.toString(),
        ).escapeJsLineSeparators()

    fun addAgentTags(
        tags: List<String>,
        options: AddAgentTagsOptions,
        callback: (Boolean) -> Unit,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            revealHandler.post { addAgentTags(tags, options, callback) }
            return
        }
        if (!initialized) {
            callback(false)
            return
        }

        val callbackId = "addAgentTags_${System.currentTimeMillis()}_${nextAddAgentTagsCallbackID++}"
        val timeout = Runnable {
            pendingAddAgentTagsCallbacks.remove(callbackId)?.callback?.invoke(false)
        }
        pendingAddAgentTagsCallbacks[callbackId] = PendingAddAgentTags(callback, timeout)

        // Escape U+2028/U+2029 so tag values cannot break the injected JavaScript source.
        val tagsJSON = JSONObject.quote(JSONArray(tags).toString()).escapeJsLineSeparators()
        val optionsJSON = options.toJSONObject().toString().escapeJsLineSeparators()
        webView.evaluateJavascript(
            """
            (function() {
                const finish = function(added) {
                    window.$CHAT_MESSAGE_BRIDGE_NAME.postMessage(JSON.stringify({
                        type: 'onAddAgentTagsResult',
                        callbackId: ${JSONObject.quote(callbackId)},
                        added: Boolean(added),
                    }));
                };
                const fail = function() { finish(false); };
                const api = window.sierraAndroid;
                if (!api || typeof api.addAgentTags !== 'function') {
                    fail();
                    return;
                }
                Promise.resolve()
                    .then(function() {
                        return api.addAgentTags(JSON.parse($tagsJSON), $optionsJSON);
                    })
                    .then(finish)
                    .catch(fail);
            })();
            """.trimIndent(),
            null,
        )
        revealHandler.postDelayed(timeout, ADD_AGENT_TAGS_TIMEOUT_MS)
    }

    private fun onAddAgentTagsResult(callbackId: String, added: Boolean) {
        val pending = pendingAddAgentTagsCallbacks.remove(callbackId) ?: return
        revealHandler.removeCallbacks(pending.timeout)
        pending.callback(added)
    }

    fun showConversationList() {
        webView.evaluateJavascript("sierraAndroid.showConversationList()", null)
    }

    private class SavedState : BaseSavedState {
        val chatState: Bundle

        constructor(superState: Parcelable?, chatState: Bundle) : super(superState) {
            this.chatState = chatState
        }

        private constructor(parcel: Parcel) : super(parcel) {
            // chatState holds AgentChatFragmentArgs, so it must be unparcelled with a class loader
            // that can see SDK classes. Bundle's own loader is the boot loader, which cannot.
            chatState = parcel.readBundle(javaClass.classLoader) ?: Bundle()
        }

        override fun writeToParcel(out: Parcel, flags: Int) {
            super.writeToParcel(out, flags)
            out.writeBundle(chatState)
        }

        companion object CREATOR : Parcelable.Creator<SavedState> {
            override fun createFromParcel(parcel: Parcel) = SavedState(parcel)

            override fun newArray(size: Int): Array<SavedState?> = arrayOfNulls(size)
        }
    }

}

private fun generateUserAgent(context: Context, isWebView: Boolean = true): String {
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    val appVersion = packageInfo.versionName ?: "0"
    val appName = context.packageName
    val androidVersion = Build.VERSION.RELEASE
    val model = Build.MODEL
    val suffix = if (isWebView) " WebView" else ""
    return "Sierra-Android-SDK ($appName/$appVersion $model/$androidVersion)$suffix"
}

private class ChatWebViewClient(
    private val chatView: AgentChatView,
    private val agentConfig: AgentConfig,
    private val listener: ConversationEventListener?,
) : WebViewClient() {
    private var hadError = false

    private fun handleMainUrlLoadFailure(view: WebView?) {
        view?.loadUrl("about:blank")
        chatView.setPageLoaded(false)
        hadError = true
        chatView.stopLoadingIndicator()
        listener?.onConversationInitializationError()
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        if (url.toString().startsWith(agentConfig.url) && !hadError) {
            chatView.setPageLoaded(true)
        }
    }

    @SuppressLint("WebViewClientOnReceivedSslError")
    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
        if (listener != null) {
            Log.w(TAG, "Delegating SSL error handling to conversation listener")
            listener.onReceivedSslError(view, handler, error)
            return
        }
        handler?.cancel()
        if (error?.url?.startsWith(agentConfig.url) == true) {
            handleMainUrlLoadFailure(view)
        }
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError,
    ) {
        if (request.url.toString().startsWith(agentConfig.url)) {
            Log.e(TAG, "Received error trying to load the main URL")
            handleMainUrlLoadFailure(view)
        }
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val url = request?.url ?: return false
        val baseUri = Uri.parse(agentConfig.url)
        if (request.isForMainFrame && (url.host != baseUri.host || url.scheme != baseUri.scheme)) {
            if (listener?.onLinkClick(url) == true) {
                return true
            }
            val intent = Intent(Intent.ACTION_VIEW, url).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val context = view?.context ?: return false
            Handler(Looper.getMainLooper()).post { context.startActivity(intent) }
            return true
        }
        return false
    }
}

private fun JSONObject.optStringOrNull(name: String): String? = if (isNull(name)) null else optString(name)

/**
 * Matches the embed's `removeTypePrefix`, which it applies before reporting
 * `unprefixedConversationID`.
 */
private fun withoutTypePrefix(id: String): String = id.substringAfter('-')

private const val TAG = "AgentChatView"
// Keep in sync with AndroidWindow.SierraAndroidChat in web/sites/embed/pages/agent/{token}/mobile.tsx.
private const val CHAT_MESSAGE_BRIDGE_NAME = "SierraAndroidChat"
private const val SEND_RESULT_MESSAGE_TYPE = "onSendUserMessageResult"
private const val BRIDGE_GENERATION_PROBE = """
(function() {
    const api = window.sierraAndroid;
    if (!api || typeof api.sendUserMessage !== 'function') { return 'unavailable'; }
    return api.capabilities && api.capabilities.composerState ? 'composerState' : 'legacy';
})()
"""
/** How long a send waits for a loading chat before failing with notReady. */
private const val SEND_READY_TIMEOUT_MS = 15_000L
private const val STATE_PAGE_LOADED = "pageLoaded"
private const val STATE_BRIDGE_BOOTSTRAP = "bridgeBootstrap"
private const val STATE_ARGS = "args"
private const val STATE_CONVERSATION_ID = "conversationID"
private const val STATE_USER_IDENTITY_TOKEN = "userIdentityToken"
/**
 * What a recreated [AgentChatView] resumes.
 *
 * @param activeConversationID The conversation the embed reported through onConversationStart.
 *   Identified recreations resume it through the bridge.
 * @param initialConversationConsumed Set once the user leaves the conversation the view was created
 *   to resume (the conversation list, a new chat, or the embed clearing its store). After that a
 *   recreation must not replay the original conversationState / conversationID. Resolution alone
 *   does not consume it: the embed keeps resolved credentials in memory rather than in the native
 *   store, so for an anonymous state resume the state stays the only durable way back into the
 *   conversation.
 * @param conversationListShown Whether the embed is showing the conversation list. A recreation
 *   loads the list again instead of a new chat; selecting or starting a conversation clears it.
 */
private data class ResumeState(
    val activeConversationID: String? = null,
    val initialConversationConsumed: Boolean = false,
    val conversationListShown: Boolean = false,
)

private const val STATE_ACTIVE_CONVERSATION_ID = "activeConversationID"
private const val STATE_INITIAL_CONVERSATION_CONSUMED = "initialConversationConsumed"
private const val STATE_CONVERSATION_LIST_SHOWN = "conversationListShown"
private const val PERSISTED_CONVERSATION_ID_FIELD = "conversationID"

// The storage key under which the web embed persists its conversation record.
private fun persistedConversationKey(token: String): String = "embed-chat-$token"
private const val STATE_STORAGE = "storage"
/**
 * How long to keep the spinner up for a resumed conversation while waiting for
 * onConversationReady. Only reached when the embed does not send that signal (e.g. an older embed
 * build); the normal path reveals as soon as the transcript has rendered.
 */
private const val REVEAL_FALLBACK_MS = 10_000L
private const val ADD_AGENT_TAGS_TIMEOUT_MS = 30_000L

private enum class AppStatus(val value: String) {
    FOREGROUNDED("FOREGROUNDED"),
    BACKGROUNDED("BACKGROUNDED"),
}

/**
 * U+2028 and U+2029 are valid in JSON strings but line terminators in JavaScript source, so JSON
 * embedded in an evaluateJavascript payload must escape them to keep the script parseable.
 */
private fun String.escapeJsLineSeparators(): String =
    replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

internal fun calculateTopInsetOverlap(
    viewTop: Int,
    hostTopPadding: Int,
    topInset: Int,
): Int = (topInset - viewTop - hostTopPadding).coerceAtLeast(0)

internal fun calculateImeOverlap(
    viewBottom: Int,
    visibleWindowBottom: Int,
    imeVisible: Boolean,
): Int = if (imeVisible) (viewBottom - visibleWindowBottom).coerceAtLeast(0) else 0
