// Copyright Sierra
@file:OptIn(SierraInternalApi::class)

package ai.sierra.sdk

import ai.sierra.sdk.voice.R
import ai.sierra.sdk.chatkit.voice.EndCallButtonLegacy
import ai.sierra.sdk.chatkit.voice.EndCallButtonPill
import ai.sierra.sdk.chatkit.voice.DEFAULT_VOICE_WAVEFORM_AGENT_COLOR
import ai.sierra.sdk.chatkit.voice.DEFAULT_VOICE_WAVEFORM_SCALE
import ai.sierra.sdk.chatkit.voice.DEFAULT_VOICE_WAVEFORM_USER_COLOR
import ai.sierra.sdk.chatkit.voice.MuteButtonLegacy
import ai.sierra.sdk.chatkit.voice.MuteButtonPill
import ai.sierra.sdk.chatkit.voice.UnmuteButtonLegacy
import ai.sierra.sdk.chatkit.voice.UnmuteButtonPill
import ai.sierra.sdk.chatkit.voice.VOICE_WAVEFORM_SCALE_MAX
import ai.sierra.sdk.chatkit.voice.VOICE_WAVEFORM_SCALE_MIN
import ai.sierra.sdk.chatkit.voice.VoiceControlButtonLayout
import ai.sierra.sdk.chatkit.voice.VoiceMuteLevelDisplaying
import ai.sierra.sdk.chatkit.voice.VoiceTextComposerView
import ai.sierra.sdk.chatkit.voice.VoiceWaveformView
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.FontRes
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

private val DEFAULT_MUTE_CONTROL_BACKGROUND_COLOR: Int = Color.parseColor("#E7E7E7")
private val DEFAULT_MUTE_CONTROL_ICON_COLOR: Int = Color.parseColor("#111111")
private val DEFAULT_END_CALL_CONTROL_BACKGROUND_COLOR: Int = Color.rgb(242, 75, 39)
private val DEFAULT_USER_BUBBLE_COLOR: Int = Color.rgb(52, 138, 210)
private const val USER_CONVERSATION_EVENT_ROLE = "user"
private const val BANNER_HEIGHT_DP = 40

public data class AgentAttachment(
    val type: String,
    val data: Map<String, Any?>
)

public interface VoiceCallbacks : AgentEventListener {
    /**
     * Called when the user explicitly ends the voice session (e.g., taps the End button).
     * Mutually exclusive with [onVoiceDismissed] -- only one fires per voice view lifetime.
     */
    public fun onVoiceEnded()

    /**
     * Called when the voice view is torn down without an explicit End tap or switch-to-chat,
     * e.g. the user navigates back. Mutually exclusive with [onVoiceEnded].
     */
    public fun onVoiceDismissed() {}

    public fun onVoiceError(error: Throwable)

    /**
     * Called on the main thread when the voice connection drops and the SDK starts reconnecting.
     * The SDK shows its own banner; use this only for custom UI.
     */
    public fun onVoiceReconnecting() {}

    /** Called on the main thread when a reconnect succeeds after [onVoiceReconnecting]. */
    public fun onVoiceReconnected() {}

    /**
     * Called when the agent sends attachments. With `enableTextInput` on, this includes
     * attachments on human agent messages.
     */
    public fun onAgentAttachments(attachments: List<AgentAttachment>) {}

    /**
     * Called when the user sends attachments. Fires only when `enableTextInput` is on, because
     * user attachments arrive on conversation events.
     */
    public fun onUserAttachments(attachments: List<AgentAttachment>) {}
    public fun onSessionInfoReceived(conversationID: String, encryptionKey: String?) {}
    public fun onResumeTokenReceived(token: String) {}

    /**
     * Called on the main thread once the voice session can accept
     * [AgentVoiceController.sendUserMessage].
     */
    public fun onMessageSendReady() {}
}

private fun Map<String, Any?>.toAgentAttachment(): AgentAttachment? {
    val type = this["type"] as? String ?: return null
    val data = (this["data"] as? Map<*, *>)?.toStringKeyedMap() ?: return null
    return AgentAttachment(type = type, data = data)
}

private fun List<Map<String, Any?>>.toAgentAttachments(): List<AgentAttachment> =
    mapNotNull { it.toAgentAttachment() }

private fun Map<*, *>.toStringKeyedMap(): Map<String, Any?>? {
    val map = mutableMapOf<String, Any?>()
    for ((key, value) in this) {
        val stringKey = key as? String ?: return null
        map[stringKey] = value
    }
    return map
}

@Parcelize
public data class AgentVoiceStyle(
    val backgroundColor: Int = Color.WHITE,
    val titleBarColor: Int = Color.WHITE,
    val titleBarTextColor: Int = Color.BLACK,
    /** Legacy control tint retained for compatibility with existing style initializers. */
    @Deprecated("No longer applied to default controls; pass colors to legacy or pill controls directly.")
    val controlsColor: Int = Color.parseColor("#12304C"),
    val rendererBackgroundColor: Int? = null,
    val muteButtonColor: Int? = null,
    val endConversationButtonColor: Int? = null,
    /**
     * Tint color applied to the mute button glyph and label. Defaults to a dark color for the
     * light default mute control.
     */
    val muteButtonIconColor: Int = DEFAULT_MUTE_CONTROL_ICON_COLOR,
    /**
     * Tint color applied to the end conversation button glyph and label.
     */
    val endConversationButtonIconColor: Int = Color.WHITE,
    val conversationDisclosureTextColor: Int = Color.GRAY,
    /** Optional font resource override for the disclosure shown below the controls. */
    @FontRes val conversationDisclosureFontResId: Int? = null,
    /** Font size for the disclosure shown below the controls, in sp. */
    val conversationDisclosureTextSizeSp: Float = 12f,
    /** Transcript bubble colors in the voice renderer. */
    val messageColors: ChatStyleColors = ChatStyleColors(),
    /** Transcript bubble typography in the voice renderer. */
    val messageTypography: ChatStyleTypography? = null,
    /** Tint color for the native text composer send button. Defaults to the user message color. */
    @ColorInt val textComposerSendButtonTintColor: Int? = null,
    /** Color of the voice waveform bars driven by the agent's speech. */
    @ColorInt val voiceWaveformAgentColor: Int = DEFAULT_VOICE_WAVEFORM_AGENT_COLOR,
    /** Color of the voice waveform bars driven by the end user's microphone. */
    @ColorInt val voiceWaveformUserColor: Int = DEFAULT_VOICE_WAVEFORM_USER_COLOR,
    /**
     * Scales the waveform shown during a voice call, as a multiplier of its default size: `1` (the
     * default) leaves it unchanged, `0.5` renders it at half size, and `2` at double size. Values
     * outside the range [VOICE_WAVEFORM_SCALE_MIN] to [VOICE_WAVEFORM_SCALE_MAX] are clamped.
     */
    val voiceWaveformSize: Float = DEFAULT_VOICE_WAVEFORM_SCALE,
    /** Optional font resource override for the placeholder shown below the voice waveform. */
    @FontRes val voicePlaceholderFontResId: Int? = null,
    /** Text size for the voice placeholder, in sp. Negative values are treated as zero. */
    val voicePlaceholderTextSizeSp: Float = 15f,
    /** Optional spacing override between the voice waveform and placeholder text, in dp. */
    val voicePlaceholderSpacingDp: Int? = null,
    /**
     * Color for Markdown links (`[label](https://...)`) in the disclosure. Links are underlined.
     * When null, links use the theme's link color.
     */
    @ColorInt val conversationDisclosureLinkColor: Int? = null
) : Parcelable {
    @IgnoredOnParcel
    @Suppress("DEPRECATION")
    internal val legacyControlsColor: Int = controlsColor

    internal fun messageStyleJSONString(): String {
        return JSONObject(ChatStyle(colors = messageColors, typography = messageTypography).toJSON()).toString()
    }
}

@Parcelize
public data class AgentVoiceControllerOptions(
    val name: String,
    var titleBarMessage: String? = null,
    /** Hide the SDK toolbar. The containing view is then responsible for any title/app bar UI. */
    var hideTitleBar: Boolean = false,
    var voiceStyle: AgentVoiceStyle = AgentVoiceStyle(),
    var voicePlaceholderText: String = "How can I help you today?",
    var locale: String = Locale.getDefault().toLanguageTag(),
    /**
     * An optional external conversation ID supplied by the host app for a new voice conversation.
     * Use a unique value of at most 256 UTF-8 bytes for each new conversation. Reusing an external
     * ID does not resume a prior voice session. Use [AgentVoiceChatCoordinator] and its
     * `prepareVoiceReconnect()` to continue an existing voice and chat conversation; it manages the
     * required resume state. When null, the SDK generates a conversation ID.
     */
    var voiceConversationID: String? = null,
    /**
     * Requests resume only when the SDK also supplies the server-issued resume token.
     * [AgentVoiceChatCoordinator] manages this state; setting this directly without the token does
     * not resume a prior voice session.
     */
    var resumeConversation: Boolean = false,
    var voiceAgentParameters: HashMap<String, String>? = null,
    var disableInterruptions: Boolean = false,
    /** Included in the SVP `open` submessage. Defaults to `true`. */
    var enableText: Boolean = true,
    /** Included in the SVP `open` submessage. Defaults to `true`. */
    var forwardAgentAttachments: Boolean = true,
    /** When true, adds a text input and conversation-event transcript to the native voice surface. */
    var enableTextInput: Boolean = false,
    /** When true with `enableTextInput`, streams live user transcription text in the renderer. */
    var enableLiveTranscription: Boolean = false,
    /** Placeholder shown in the native text composer. */
    var textComposerPlaceholder: String = "Type a reply",
    /** Optional disclosure text shown below the native mute/end controls. */
    var disclosureText: String? = null,
    /** Optional vector/SVG drawable resource override for the mute button. */
    @DrawableRes
    var muteIconResId: Int? = null,
    /** Optional vector/SVG drawable resource override for the muted state. */
    @DrawableRes
    var mutedIconResId: Int? = null,
    /** Optional vector/SVG drawable resource override for the end conversation button. */
    @DrawableRes
    var endConversationIconResId: Int? = null,
    /**
     * Optional vector/SVG drawable resource override for the central waveform. The drawable is
     * rendered as-provided (its own colors), with no tint applied. It replaces the live waveform
     * entirely and is shown statically, so `voiceStyle.voiceWaveformSize` and the waveform colors do
     * not apply.
     */
    @DrawableRes
    var voiceWaveformIconResId: Int? = null,
    /**
     * Optional spacing override for the native mute/end controls row, in dp. Set this when
     * providing custom controls that need spacing different from the SDK defaults.
     */
    var controlsSpacingDp: Int? = null,
    /**
     * Optional equal-width override for the native mute/end controls row. Set this when providing
     * custom controls that should not use the SDK's pill or legacy layout defaults.
     */
    var controlsUseEqualWidths: Boolean? = null,
    /** When true, uses compact mute and end-call controls, keeping them beside the text composer. */
    var useCompactControls: Boolean = false,
    /** A signed JWT that identifies the end user for this voice session. */
    var userIdentityToken: String? = null,
    /** Error banner text when the server rejects the voice connection's credentials (HTTP 401/403). */
    var voiceConnectionErrorMessage: String = "Voice connection failed: Please check your credentials or try again later",
    /** Error banner text for every other voice failure, such as a connection that could not be restored. */
    var voiceConnectionLostErrorMessage: String = "Voice connection lost. Please try again.",
    /** Banner text shown while the SDK reconnects after a dropped voice connection. */
    var voiceReconnectingMessage: String = "Reconnecting…",
    /** Error banner text when the device refuses audio as voice starts, for example during another call. */
    var voiceAudioUnavailableErrorMessage: String = "Voice audio isn't available right now.",
    /** Error banner text when another app takes the audio and ends the voice session. */
    var voiceAudioInterruptedErrorMessage: String = "Voice ended because another app is using audio.",
    /**
     * When true, keeps the loading indicator on screen from the start of the voice session until
     * the agent's first message renders, instead of switching to the waveform and
     * `voicePlaceholderText` when the greeting starts. The message renders when its first
     * attachment draws (a loading card counts; an "attachment unavailable" box doesn't) or asks to
     * go fullscreen. Greeting audio can play while it waits. The wait also ends on a renderer
     * error, a session error, the end of the call, 5 seconds after greeting audio starts, or 12
     * seconds after the voice session starts, whichever comes first. When the wait ends, the
     * screen shows what it would show with this option off. While waiting, the loading screen
     * uses `backgroundColor` if it is opaque, and the theme's `android:colorBackground` otherwise.
     * With `enableTextInput`, the transcript loads under the loading indicator and the text
     * composer is hidden until the wait ends; the mute and end-call controls stay usable. Text
     * bubbles alone do not end the wait. Defaults to `false`.
     */
    var holdLoadingUntilFirstMessageRenders: Boolean = false
) : Parcelable {
    @Deprecated("Use voiceAgentParameters instead.")
    @IgnoredOnParcel
    public var voiceAgentSecrets: HashMap<String, String>?
        get() = voiceAgentParameters
        set(value) {
            voiceAgentParameters = value
        }

    /** Optional factory for the native mute button component. Called for each voice fragment view. */
    @IgnoredOnParcel
    public var muteButtonProvider: ((Context) -> View)? = null

    /** Optional factory for the native unmute button component. Called for each voice fragment view. */
    @IgnoredOnParcel
    public var unmuteButtonProvider: ((Context) -> View)? = null

    /** Optional factory for the native end-call button component. Called for each voice fragment view. */
    @IgnoredOnParcel
    public var endCallButtonProvider: ((Context) -> View)? = null

    /** Optional factory for the compact mute button shown beside the text composer. */
    @IgnoredOnParcel
    public var compactMuteButtonProvider: ((Context) -> View)? = null

    /** Optional factory for the compact unmute button shown beside the text composer. */
    @IgnoredOnParcel
    public var compactUnmuteButtonProvider: ((Context) -> View)? = null

    /** Optional factory for the compact end-call button shown beside the text composer. */
    @IgnoredOnParcel
    public var compactEndCallButtonProvider: ((Context) -> View)? = null

    /** Optional factory for the native text composer component. */
    @IgnoredOnParcel
    public var textComposerViewProvider: ((Context) -> VoiceTextComposerView)? = null

    /**
     * Optional customizer applied to the OkHttpClient builder that backs the voice WebSocket
     * transport.
     *
     * The default behavior leaves OkHttp's secure transport defaults in place and should be
     * sufficient for all normal and production uses of the SDK.
     *
     * Overrides and any non-default behavior should be considered only in controlled testing
     * situations, such as local development against a server with a self-signed certificate.
     * Production applications should continue using the default behavior.
     */
    @IgnoredOnParcel
    @SierraInternalApi
    public var voiceOkHttpClientCustomizer: ((OkHttpClient.Builder) -> Unit)? = null

    // SDK-internal options
    //
    // These are configured by AgentVoiceChatCoordinator. To opt into unified voice/chat flows, use
    // the coordinator rather than setting these directly.
    @IgnoredOnParcel
    internal var resumeReason: AgentVoiceResumeReason? = null

    @IgnoredOnParcel
    internal var resumeToken: String? = null

    @IgnoredOnParcel
    internal var canSwitchToChat: Boolean = false

    @IgnoredOnParcel
    internal var switchToChatLabel: String = "Continue in chat"

    @IgnoredOnParcel
    internal var onSwitchToChat: ((agentInitiated: Boolean) -> Unit)? = null

    /**
     * When true, tapping End closes the SVP session with the `continue_in_chat` close reason and
     * invokes `onSwitchToChat` instead of `onVoiceEnded`.
     */
    @IgnoredOnParcel
    internal var autoShowChatOnEnd: Boolean = false

    /**
     * When true, tearing down the voice view (e.g. back navigation) while the session is still
     * active closes the SVP session with the `continue_in_chat` close reason instead of `normal`,
     * keeping the conversation resumable in chat. [VoiceCallbacks.onVoiceDismissed] still fires.
     */
    @IgnoredOnParcel
    internal var continueInChatOnDismiss: Boolean = false
}

public fun AgentVoiceControllerOptions.useLegacyVoiceControls(
    context: Context,
    backgroundColor: Int? = null,
    iconColor: Int? = null
) {
    val muteBackground = backgroundColor
        ?: voiceStyle.muteButtonColor
        ?: voiceControlsColorFallback(voiceStyle.legacyControlsColor)
    val endCallBackground = backgroundColor
        ?: voiceStyle.endConversationButtonColor
        ?: voiceControlsColorFallback(voiceStyle.legacyControlsColor)
    val muteIconColor = iconColor ?: Color.WHITE
    val endCallIconColor = iconColor ?: voiceStyle.endConversationButtonIconColor
    muteButtonProvider = { viewContext ->
        MuteButtonLegacy(
            context = viewContext,
            backgroundColor = muteBackground,
            iconColor = muteIconColor,
            muteIconResId = muteIconResId
        )
    }
    unmuteButtonProvider = { viewContext ->
        UnmuteButtonLegacy(
            context = viewContext,
            backgroundColor = muteBackground,
            iconColor = muteIconColor,
            unmuteIconResId = mutedIconResId
        )
    }
    endCallButtonProvider = { viewContext ->
        EndCallButtonLegacy(
            context = viewContext,
            backgroundColor = endCallBackground,
            iconColor = endCallIconColor,
            iconResId = endConversationIconResId
        )
    }
}

public class AgentVoiceController(
    internal val agent: Agent,
    internal val options: AgentVoiceControllerOptions = AgentVoiceControllerOptions(name = "Voice Agent")
) {
    private var connectedFragment: AgentVoiceFragment? = null
    public var conversationEventListener: ConversationEventListener? = null
    public var voiceCallbacks: VoiceCallbacks? = null
        set(value) {
            field = value
            connectedFragment?.voiceCallbacks = value
        }

    @Deprecated("Use AgentVoiceControllerOptions.disableInterruptions.")
    public var disableInterruptions: Boolean
        get() = options.disableInterruptions
        set(value) {
            options.disableInterruptions = value
            connectedFragment?.setDisableInterruptions(value)
        }

    @Suppress("DEPRECATION")
    public constructor(agent: Agent, options: AgentChatControllerOptions) : this(
        agent = agent,
        options = AgentVoiceControllerOptions(
            name = options.name,
            titleBarMessage = options.name,
            voiceStyle = AgentVoiceStyle(
                backgroundColor = options.chatStyle.colors.background ?: Color.WHITE,
                titleBarColor = options.chatStyle.colors.titleBar ?: Color.WHITE,
                titleBarTextColor = options.chatStyle.colors.titleBarText ?: Color.BLACK,
                controlsColor = options.chatStyle.colors.newChatButton
                    ?.takeIf { Color.alpha(it) != 0 }
                    ?: Color.parseColor("#12304C"),
                rendererBackgroundColor = options.chatStyle.colors.background,
                messageColors = options.chatStyle.colors,
                messageTypography = options.chatStyle.typography
            ),
            hideTitleBar = options.hideTitleBar,
            voicePlaceholderText = options.greetingMessage,
            voiceAgentParameters = options.conversationOptions?.secrets?.let { HashMap(it) },
            userIdentityToken = options.userIdentityToken,
        )
    )

    public fun createFragment(): Fragment {
        return AgentVoiceFragment().apply {
            arguments = Bundle().apply {
                putParcelable("args", AgentVoiceFragmentArgs(agentConfig = agent.config, options = options))
            }
            controller = this@AgentVoiceController
        }
    }

    internal fun connectToFragment(fragment: AgentVoiceFragment) {
        connectedFragment = fragment
        fragment.voiceCallbacks = voiceCallbacks
    }

    public fun interrupt() {
        connectedFragment?.interrupt()
    }

    public fun endConversation(closeReason: AgentVoiceCloseReason = AgentVoiceCloseReason.NORMAL) {
        connectedFragment?.endConversation(closeReason)
    }

    /**
     * Sends a message on behalf of the user, with optional attachments, into the voice
     * conversation. The agent treats the text as if the user had said it.
     *
     * Returns `false` without sending when the voice session cannot accept messages yet or has
     * ended. Wait for [VoiceCallbacks.onMessageSendReady] before sending. `true` means the message
     * was sent, not that the agent has processed it. Call from the main thread.
     */
    public fun sendUserMessage(message: String, attachments: List<UserAttachment> = emptyList()): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) { "sendUserMessage must be called on the main thread" }
        return connectedFragment?.sendUserMessage(message, attachments) == true
    }

    /**
     * Sends attachments on behalf of the user into the voice conversation. Returns `false` without
     * sending when the voice session cannot accept messages yet or has ended. Call from the main
     * thread.
     */
    public fun sendUserAttachment(attachments: List<UserAttachment>): Boolean {
        return sendUserMessage("", attachments)
    }
}

@Parcelize
private data class AgentVoiceFragmentArgs(
    val agentConfig: AgentConfig,
    val options: AgentVoiceControllerOptions
) : Parcelable

internal class AgentVoiceFragment : Fragment(), VoiceSessionDelegate, VoiceRendererDelegate {
    internal var controller: AgentVoiceController? = null
    public var voiceCallbacks: VoiceCallbacks? = null

    private lateinit var parceledArgs: AgentVoiceFragmentArgs
    private val agentConfig: AgentConfig
        get() = controller?.agent?.config ?: parceledArgs.agentConfig
    private val options: AgentVoiceControllerOptions
        get() = controller?.options ?: parceledArgs.options
    private lateinit var rootContainer: FrameLayout
    private lateinit var rootLayout: LinearLayout
    private lateinit var contentContainer: FrameLayout
    private lateinit var placeholderContainer: LinearLayout
    /**
     * The center visual shown above the placeholder label: the live waveform by default, or the
     * host's static `voiceWaveformIconResId` drawable when one is supplied. Exactly one exists per
     * screen.
     */
    private sealed interface PlaceholderCenterVisual {
        val view: View

        class Waveform(override val view: VoiceWaveformView) : PlaceholderCenterVisual
        class Icon(override val view: ImageView) : PlaceholderCenterVisual
    }

    private var placeholderCenterVisual: PlaceholderCenterVisual? = null
    private lateinit var placeholderLabel: TextView
    private lateinit var loadingIndicator: ProgressBar
    private lateinit var errorBanner: TextView
    private lateinit var reconnectingBanner: TextView
    private var toolbar: Toolbar? = null
    private var muteButton: View? = null
    private var unmuteButton: View? = null
    private var endButton: View? = null
    private var compactMuteButton: View? = null
    private var compactUnmuteButton: View? = null
    private var compactEndButton: View? = null
    private var normalButtonsContainer: LinearLayout? = null
    private var compactButtonsContainer: LinearLayout? = null
    private var textComposerView: VoiceTextComposerView? = null
    private var isTextComposerEditing = false
    private var textComposerKeyboardShowPending = false
    private var textComposerKeyboardShowRetryCount = 0
    private var textComposerKeyboardGeneration = 0
    private var textComposerKeyboardShowRunnable: Runnable? = null
    private var textComposerKeyboardGraceRunnable: Runnable? = null
    private var muteLevelDisplay: VoiceMuteLevelDisplaying? = null
    private var compactMuteLevelDisplay: VoiceMuteLevelDisplaying? = null
    private lateinit var disclosureLabel: TextView
    private var switchToChatMenuItem: MenuItem? = null
    private val controlButtonSpacingDp = 28
    private val customControlsSpacingDp = 8
    private val compactControlsSpacingDp = 4
    private val controlsHorizontalInsetDp = 16
    private val controlsTopPaddingDp = 16
    private val controlsBottomPaddingDp = 18
    private val controlsBottomPaddingWithDisclosureDp = 4
    private val controlsRowSpacingDp = 12
    private val textComposerKeyboardShowGraceMs = 300L
    private val textComposerKeyboardMaxShowRetries = 10
    private val placeholderWaveformBoxSizeDp = 80
    private val placeholderWaveformIconSizeDp = 40

    private var rendererView: VoiceRendererView? = null
    private var isRendererFullscreen = false
    private val rendererFullscreenBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            // Native owns the outer layout, so collapse it synchronously. The JS
            // request is best-effort and cannot trap the user if the renderer is
            // hung or destroyed.
            setRendererFullscreen(false)
            rendererView?.requestInlineDisplayMode {}
        }
    }
    private lateinit var viewModel: AgentVoiceViewModel
    internal var voiceSession: VoiceSessionManager? = null
    private var secretRefreshOrchestrator: SecretRefreshOrchestrator? = null
    private var hasShownFirstAttachment = false
    private var hasReceivedInitialGreeting = false
    private var hasReceivedInitialAudioMessage = false
    private var hasShutdownVoiceSession = false
    private enum class ControlState(val sessionEnabled: Boolean, val exitEnabled: Boolean) {
        ACTIVE(sessionEnabled = true, exitEnabled = true),
        ERROR_AWAITING_EXIT(sessionEnabled = false, exitEnabled = true),
        ENDED(sessionEnabled = false, exitEnabled = false)
    }

    private var controlState = ControlState.ACTIVE
    private var voiceExitState = VoiceExitState.NONE
    private var rendererFailed = false
    private var lastRenderableAttachmentsSignature: String? = null
    private val deliveredConversationAttachmentSignatures = mutableSetOf<String>()
    private var isMuted = false
    private var latestInputAudioLevel = 0f
    private var latestOutputAudioLevel = 0f
    private var isDisableInterruptions = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var initialGreetingFallbackRunnable: Runnable? = null
    private val initialGreetingFallbackDelayMs = 2_000L
    /**
     * Set while `holdLoadingUntilFirstMessageRenders` keeps the loading indicator over the renderer.
     * Retained across configuration changes so the hold neither restarts nor ends early.
     */
    private var firstMessageHoldDeadlineUptimeMs: Long? = null
    private val isHoldingLoadingForFirstMessage: Boolean
        get() = firstMessageHoldDeadlineUptimeMs != null
    /** An attachment arrived while the hold was on; the hold defers its reveal. */
    private var hasAttachmentAwaitingReveal = false
    private val firstMessageHoldTimeoutRunnable = Runnable { endFirstMessageHold() }
    @SuppressLint("ClickableViewAccessibility")
    private val consumeTouchListener = View.OnTouchListener { _, _ -> true }
    /**
     * Covers the start turn's lookups, a cold renderer load, and the first card render with
     * headroom, while still recovering from a missing card before the screen looks stuck.
     */
    private val firstMessageHoldTimeoutMs = 12_000L
    /**
     * How long the hold continues once greeting audio plays, so an agent that sends no opening
     * card doesn't leave the spinner up for most of its greeting.
     */
    private val firstMessageHoldGreetingGraceMs = 5_000L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        parceledArgs = arguments?.let {
            androidx.core.os.BundleCompat.getParcelable(it, "args", AgentVoiceFragmentArgs::class.java)
        } ?: throw IllegalStateException("AgentVoiceFragment args are required")
        isDisableInterruptions = options.disableInterruptions

        viewModel = ViewModelProvider(this)[AgentVoiceViewModel::class.java]
        if (controller != null) {
            viewModel.controller = controller
        } else {
            controller = viewModel.controller
        }
        controller?.connectToFragment(this)

        viewModel.retainedSession?.let { retained ->
            isMuted = retained.isMuted
            latestInputAudioLevel = retained.latestInputAudioLevel
            latestOutputAudioLevel = retained.latestOutputAudioLevel
            hasReceivedInitialGreeting = retained.hasReceivedInitialGreeting
            hasReceivedInitialAudioMessage = retained.hasReceivedInitialAudioMessage
            firstMessageHoldDeadlineUptimeMs = retained.firstMessageHoldDeadlineUptimeMs
        }
    }

    override fun onCreateView(
        inflater: android.view.LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        AppContextHolder.applicationContext = requireContext().applicationContext

        rootContainer = FrameLayout(requireContext()).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(options.voiceStyle.backgroundColor)
        }

        if (!shouldHideTitleBar()) {
            toolbar = createToolbar().also {
                // The title bar may not be measured yet when the renderer goes fullscreen.
                it.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateFullscreenRendererTopMargin() }
            }
            rootLayout.addView(toolbar)
        }
        rootLayout.addView(createErrorBanner())
        rootLayout.addView(createReconnectingBanner())
        rootLayout.addView(createContentContainer(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        rootLayout.addView(createBottomControls())
        rootContainer.addView(
            rootLayout,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        showLoadingState(true)
        return rootContainer
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            rendererFullscreenBackCallback
        )
        if (viewModel.hasEndedConversation) {
            voiceExitState = VoiceExitState.ENDED
            hasShutdownVoiceSession = true
            updateUIForState(VoiceSessionManager.State.ENDED)
            return
        }
        val retainedSession = viewModel.retainedSession
        if (
            ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            if (retainedSession != null) {
                viewModel.retainedSession = null
                retainedSession.discard()
            }
            onError(IllegalStateException("RECORD_AUDIO permission is required before starting voice"))
            return
        }
        if (retainedSession == null) {
            startVoiceSession()
        } else {
            viewModel.retainedSession = null
            resumeVoiceSession(retainedSession)
        }
    }

    override fun onResume() {
        super.onResume()
        if (isMuted) {
            voiceSession?.pauseListening()
        } else {
            voiceSession?.resumeListening()
        }
    }

    override fun onDestroyView() {
        cancelInitialGreetingFallback()
        mainHandler.removeCallbacks(firstMessageHoldTimeoutRunnable)
        cancelTextComposerKeyboardCallbacks()
        if (activity?.isChangingConfigurations == true && voiceSession != null && !hasShutdownVoiceSession) {
            // The session keeps this fragment as its delegate until the replacement claims it. Terminal
            // callbacks in that brief gap may be handled by the outgoing fragment. We accept this narrow
            // race instead of buffering every delegate callback during routine configuration changes.
            retainVoiceSessionForRecreation()
        } else {
            // Teardown without a prior End/switch exit is a dismissal (back navigation or host
            // removal). For coordinator-managed sessions, close with `continue_in_chat` so the
            // conversation stays resumable in chat.
            if (voiceExitState == VoiceExitState.NONE && options.continueInChatOnDismiss) {
                shutdownVoiceSessionIfNeeded(AgentVoiceCloseReason.CONTINUE_IN_CHAT)
            } else {
                shutdownVoiceSessionIfNeeded()
            }
            deliverVoiceDismissedIfNeeded()
        }
        setRendererFullscreen(false)
        rendererView?.destroy()
        rendererView = null
        super.onDestroyView()
    }

    internal fun setDisableInterruptions(disabled: Boolean) {
        isDisableInterruptions = disabled
    }

    internal fun interrupt() {
        voiceSession?.interrupt()
    }

    internal fun endConversation(closeReason: AgentVoiceCloseReason = AgentVoiceCloseReason.NORMAL) {
        endConversationForExit(closeReason)
    }

    internal fun sendUserMessage(message: String, attachments: List<UserAttachment>): Boolean {
        if (message.isEmpty() && attachments.isEmpty()) {
            return false
        }
        val session = voiceSession?.takeIf { it.isMessageSendReady } ?: return false
        if (message.isNotEmpty() && !session.sendTextClient(message)) {
            return false
        }
        if (attachments.isNotEmpty()) {
            return session.sendAttachmentsClient(
                attachments.map { mapOf("type" to it.type.value, "data" to it.data) }
            )
        }
        return true
    }

    private fun endConversationForExit(closeReason: AgentVoiceCloseReason = AgentVoiceCloseReason.NORMAL) {
        viewModel.hasEndedConversation = true
        val retainedSession = viewModel.retainedSession
        if (retainedSession == null) {
            shutdownVoiceSessionIfNeeded(closeReason)
        } else {
            viewModel.retainedSession = null
            retainedSession.discard(closeReason)
            hasShutdownVoiceSession = true
        }
        deliverVoiceEndedIfNeeded()
    }

    private fun startVoiceSession() {
        val agentParameters = options.voiceAgentParameters ?: hashMapOf()
        hasShutdownVoiceSession = false
        setControlState(ControlState.ACTIVE)
        voiceExitState = VoiceExitState.NONE
        isMuted = false
        latestInputAudioLevel = 0f
        latestOutputAudioLevel = 0f
        muteLevelDisplay?.resetLevels()
        updateMuteControl(isMuted = false)
        VoiceSessionService.start(requireContext())
        val session = VoiceSessionManager(
            config = agentConfig,
            conversationId = options.voiceConversationID,
            resumeConversation = options.resumeConversation,
            resumeReason = options.resumeReason,
            resumeToken = options.resumeToken,
            disableInterruptions = isDisableInterruptions,
            localeTag = options.locale,
            agentParameters = agentParameters,
            userIdentityToken = options.userIdentityToken,
            customizeOkHttpClient = options.voiceOkHttpClientCustomizer,
            enableText = options.enableText,
            forwardAgentAttachments = options.forwardAgentAttachments,
            enableConversationEvents = options.enableTextInput,
            delegate = this
        )
        voiceSession = session
        secretRefreshOrchestrator = SecretRefreshOrchestrator(session, voiceCallbacks)
        // The hold starts first so a text-input transcript is created under the loading cover.
        beginFirstMessageHoldIfNeeded()
        if (options.enableTextInput) {
            ensureRendererLoaded()
        }
        session.connect()
        updateUIForState(VoiceSessionManager.State.CONNECTING)
    }

    private fun retainVoiceSessionForRecreation() {
        val session = voiceSession ?: return
        viewModel.retainedSession = RetainedVoiceSession(
            session = session,
            secretRefreshOrchestrator = secretRefreshOrchestrator,
            isMuted = isMuted,
            latestInputAudioLevel = latestInputAudioLevel,
            latestOutputAudioLevel = latestOutputAudioLevel,
            hasReceivedInitialGreeting = hasReceivedInitialGreeting,
            hasReceivedInitialAudioMessage = hasReceivedInitialAudioMessage,
            firstMessageHoldDeadlineUptimeMs = firstMessageHoldDeadlineUptimeMs,
            discardCloseReason = if (options.continueInChatOnDismiss) {
                AgentVoiceCloseReason.CONTINUE_IN_CHAT
            } else {
                AgentVoiceCloseReason.NORMAL
            }
        )
        voiceSession = null
        secretRefreshOrchestrator = null
    }

    private fun resumeVoiceSession(retainedSession: RetainedVoiceSession) {
        val session = retainedSession.session
        voiceSession = session
        secretRefreshOrchestrator = retainedSession.secretRefreshOrchestrator
        secretRefreshOrchestrator?.setCallbacks(voiceCallbacks)
        session.delegate = this
        if (session.currentState == VoiceSessionManager.State.ENDED) {
            updateUIForState(VoiceSessionManager.State.ENDED)
            shutdownVoiceSessionIfNeeded()
            deliverVoiceEndedIfNeeded()
            return
        }
        resumeFirstMessageHoldIfNeeded()
        if (options.enableTextInput) {
            ensureRendererLoaded()
        }
        updateUIForState(session.currentState)
        // onStartReconnecting fired for the previous view, so restore its banner here.
        if (session.isReconnecting && controlState == ControlState.ACTIVE) {
            setReconnectingBannerVisible(true)
        }
    }

    private fun shutdownVoiceSessionIfNeeded(closeReason: AgentVoiceCloseReason = AgentVoiceCloseReason.NORMAL) {
        if (hasShutdownVoiceSession) {
            return
        }
        hasShutdownVoiceSession = true
        secretRefreshOrchestrator?.cancel()
        secretRefreshOrchestrator = null
        voiceSession?.disconnect(closeReason = closeReason)
        voiceSession = null
        if (isAdded) {
            VoiceSessionService.stop(requireContext())
        }
    }

    private fun deliverVoiceEndedIfNeeded() {
        if (voiceExitState != VoiceExitState.NONE) {
            return
        }
        voiceExitState = VoiceExitState.ENDED
        voiceCallbacks?.onVoiceEnded()
    }

    private fun deliverVoiceDismissedIfNeeded() {
        if (voiceExitState != VoiceExitState.NONE) {
            return
        }
        voiceExitState = VoiceExitState.DISMISSED
        voiceCallbacks?.onVoiceDismissed()
    }

    private fun deliverSwitchToChatIfNeeded(agentInitiated: Boolean) {
        if (voiceExitState != VoiceExitState.NONE) {
            return
        }
        voiceExitState = VoiceExitState.SWITCHED_TO_CHAT
        options.onSwitchToChat?.invoke(agentInitiated)
    }

    private fun handleEndTapped() {
        if (options.autoShowChatOnEnd) {
            switchToChatTapped()
        } else {
            endConversation()
        }
    }

    private fun createToolbar(): Toolbar {
        return Toolbar(requireContext()).apply {
            setBackgroundColor(options.voiceStyle.titleBarColor)
            setTitleTextColor(options.voiceStyle.titleBarTextColor)
            title = options.titleBarMessage?.takeIf { it.isNotBlank() } ?: options.name
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            navigationIcon?.setTint(options.voiceStyle.titleBarTextColor)
            setNavigationOnClickListener {
                if (options.continueInChatOnDismiss) {
                    // Coordinator-managed sessions treat the toolbar back arrow as back
                    // navigation: the host pops the voice view, and teardown closes the session
                    // with `continue_in_chat` so the conversation stays resumable in chat.
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                } else {
                    handleEndTapped()
                }
            }
            if (options.canSwitchToChat) {
                switchToChatMenuItem = menu.add(options.switchToChatLabel).apply {
                    setIcon(R.drawable.sierra_ic_chat_bubble_24)
                    icon?.setTint(options.voiceStyle.titleBarTextColor)
                    setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    setOnMenuItemClickListener {
                        switchToChatTapped()
                        true
                    }
                }
            }
        }
    }

    private fun shouldHideTitleBar(): Boolean = options.hideTitleBar && !options.canSwitchToChat

    private fun createErrorBanner(): TextView {
        errorBanner = TextView(requireContext()).apply {
            setBackgroundColor(Color.parseColor("#F24B27"))
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                BANNER_HEIGHT_DP.dp
            )
            setPadding(16.dp, 0, 16.dp, 0)
            visibility = View.GONE
        }
        return errorBanner
    }

    private fun createReconnectingBanner(): TextView {
        reconnectingBanner = TextView(requireContext()).apply {
            setBackgroundColor(DEFAULT_MUTE_CONTROL_BACKGROUND_COLOR)
            setTextColor(DEFAULT_MUTE_CONTROL_ICON_COLOR)
            textSize = 13f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                BANNER_HEIGHT_DP.dp
            )
            setPadding(16.dp, 0, 16.dp, 0)
            text = options.voiceReconnectingMessage
            visibility = View.GONE
        }
        return reconnectingBanner
    }

    private fun createContentContainer(): FrameLayout {
        contentContainer = FrameLayout(requireContext())
        placeholderContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        loadingIndicator = ProgressBar(requireContext()).apply {
            visibility = View.VISIBLE
        }
        placeholderContainer.addView(loadingIndicator)

        val waveformResId = options.voiceWaveformIconResId
        if (waveformResId != null) {
            val icon = ImageView(requireContext()).apply {
                setImageResource(waveformResId)
                // Scale custom art to fit so non-40dp assets are not clipped.
                scaleType = ImageView.ScaleType.FIT_CENTER
                val inset = ((placeholderWaveformBoxSizeDp - placeholderWaveformIconSizeDp) / 2).dp
                setPadding(inset, inset, inset, inset)
                visibility = View.GONE
            }
            placeholderCenterVisual = PlaceholderCenterVisual.Icon(icon)
            placeholderContainer.addView(
                icon,
                LinearLayout.LayoutParams(
                    placeholderWaveformBoxSizeDp.dp,
                    placeholderWaveformBoxSizeDp.dp
                )
            )
        } else {
            val waveform = VoiceWaveformView(requireContext()).apply {
                agentColor = options.voiceStyle.voiceWaveformAgentColor
                userColor = options.voiceStyle.voiceWaveformUserColor
                scale = options.voiceStyle.voiceWaveformSize
                visibility = View.GONE
            }
            placeholderCenterVisual = PlaceholderCenterVisual.Waveform(waveform)
            // The live waveform measures itself from `voiceWaveformSize`, so it wraps its content.
            placeholderContainer.addView(
                waveform,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        placeholderLabel = TextView(requireContext()).apply {
            text = options.voicePlaceholderText
            setTextColor(resolvePlaceholderTextColor())
            setTextSize(
                TypedValue.COMPLEX_UNIT_SP,
                options.voiceStyle.voicePlaceholderTextSizeSp.coerceAtLeast(0f)
            )
            options.voiceStyle.voicePlaceholderFontResId?.let { fontResId ->
                typeface = ResourcesCompat.getFont(context, fontResId)
            }
            gravity = Gravity.CENTER
            setPadding(32, 0, 32, 0)
            visibility = View.GONE
        }
        placeholderContainer.addView(
            placeholderLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = options.voiceStyle.voicePlaceholderSpacingDp
                    ?.coerceAtLeast(0)
                    ?.dp
                    ?: 16
            }
        )

        contentContainer.addView(
            placeholderContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        return contentContainer
    }

    private fun createBottomControls(): View {
        val hasDisclosure = !options.disclosureText.isNullOrBlank()
        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val bottomPaddingDp = if (hasDisclosure) controlsBottomPaddingWithDisclosureDp else controlsBottomPaddingDp
            setPadding(
                controlsHorizontalInsetDp.dp,
                controlsTopPaddingDp.dp,
                controlsHorizontalInsetDp.dp,
                bottomPaddingDp.dp
            )
            if (options.enableTextInput) {
                installKeyboardInsetsHandling(this, bottomPaddingDp.dp)
            }
        }
        val useOnlyNormalControlsWithTextInput = usesOnlyNormalControlsWithTextInput()
        val buttonsContainer = if (
            !options.enableTextInput ||
                !options.useCompactControls ||
                useOnlyNormalControlsWithTextInput
        ) {
            createNormalControlButtons().also { normalButtonsContainer = it }
        } else {
            null
        }

        val controlsContext = requireContext()
        if (options.enableTextInput) {
            val composer = options.textComposerViewProvider?.invoke(controlsContext)
                ?: VoiceTextComposerView(
                    controlsContext,
                    placeholder = options.textComposerPlaceholder,
                    sendButtonTintColor = defaultTextComposerSendButtonTintColor()
                )
            textComposerView = composer
            composer.onSend = { sendComposerText() }
            composer.editText.setOnFocusChangeListener { _, hasFocus ->
                composer.updateSendButtonVisibility()
                updateTextComposerEditingState(hasFocus)
            }

            val editingRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            editingRow.addView(
                composer,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (!useOnlyNormalControlsWithTextInput) {
                val compactControls = createCompactControlButtons()
                compactButtonsContainer = compactControls
                editingRow.addView(
                    compactControls,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            container.addView(
                editingRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = controlsRowSpacingDp.dp
                }
            )
        }

        disclosureLabel = TextView(requireContext()).apply {
            setDisclosureText(this)
            setTextColor(options.voiceStyle.conversationDisclosureTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, options.voiceStyle.conversationDisclosureTextSizeSp)
            options.voiceStyle.conversationDisclosureFontResId?.let { fontResId ->
                typeface = ResourcesCompat.getFont(requireContext(), fontResId)
            }
            gravity = Gravity.CENTER
            visibility = if (hasDisclosure) View.VISIBLE else View.GONE
            setPadding(24.dp, 18.dp, 24.dp, 0)
        }
        buttonsContainer?.let { container.addView(it) }
        container.addView(
            disclosureLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        updateTextComposerEditingState(isEditing = false)
        return container
    }

    private fun installKeyboardInsetsHandling(view: View, baseBottomPadding: Int) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { controlsView, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val systemBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val keyboardBottom = (imeBottom - systemBottom).coerceAtLeast(0)
            val isKeyboardVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (isKeyboardVisible && textComposerKeyboardShowPending) {
                textComposerKeyboardShowPending = false
                textComposerKeyboardShowRetryCount = 0
                textComposerKeyboardGraceRunnable?.let { mainHandler.removeCallbacks(it) }
                textComposerKeyboardGraceRunnable = null
            }
            controlsView.setPadding(
                controlsView.paddingLeft,
                controlsView.paddingTop,
                controlsView.paddingRight,
                baseBottomPadding + keyboardBottom
            )
            if (!isKeyboardVisible && isTextComposerEditing && !textComposerKeyboardShowPending) {
                textComposerView?.editText?.clearFocus()
                updateTextComposerEditingState(isEditing = false)
            }
            insets
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                ViewCompat.requestApplyInsets(v)
            }

            override fun onViewDetachedFromWindow(v: View) {}
        })
    }

    private fun createNormalControlButtons(): LinearLayout {
        val buttonsContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val controlsContext = requireContext()
        val usesDefaultCompactControls =
            options.useCompactControls &&
                options.muteButtonProvider == null &&
                options.unmuteButtonProvider == null &&
                options.endCallButtonProvider == null
        val mute = options.muteButtonProvider?.invoke(controlsContext)
            ?: defaultMuteButton(useCompactLayout = usesDefaultCompactControls)
        val unmute = options.unmuteButtonProvider?.invoke(controlsContext)
            ?: defaultUnmuteButton(useCompactLayout = usesDefaultCompactControls)
        val end = options.endCallButtonProvider?.invoke(controlsContext)
            ?: defaultEndCallButton(useCompactLayout = usesDefaultCompactControls)
        muteButton = mute
        unmuteButton = unmute
        endButton = end
        muteLevelDisplay = mute as? VoiceMuteLevelDisplaying
        configureButtonsContainer(
            buttonsContainer,
            mute,
            unmute,
            end,
            useOptionOverrides = true,
            usesDefaultCompactControls = usesDefaultCompactControls
        )
        return buttonsContainer
    }

    private fun usesOnlyNormalControlsWithTextInput(): Boolean {
        val hasCompactOverrides =
            options.compactMuteButtonProvider != null ||
                options.compactUnmuteButtonProvider != null ||
                options.compactEndCallButtonProvider != null
        val hasNormalOverrides =
            options.muteButtonProvider != null ||
                options.unmuteButtonProvider != null ||
                options.endCallButtonProvider != null
        return options.enableTextInput &&
            options.useCompactControls &&
            !hasCompactOverrides &&
            hasNormalOverrides
    }

    private fun createCompactControlButtons(): LinearLayout {
        val buttonsContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val controlsContext = requireContext()
        val mute = options.compactMuteButtonProvider?.invoke(controlsContext) ?: defaultCompactMuteButton()
        val unmute = options.compactUnmuteButtonProvider?.invoke(controlsContext) ?: defaultCompactUnmuteButton()
        val end = options.compactEndCallButtonProvider?.invoke(controlsContext) ?: defaultCompactEndCallButton()
        compactMuteButton = mute
        compactUnmuteButton = unmute
        compactEndButton = end
        compactMuteLevelDisplay = mute as? VoiceMuteLevelDisplaying
        configureButtonsContainer(
            buttonsContainer,
            mute,
            unmute,
            end,
            useOptionOverrides = false,
            usesDefaultCompactControls = true
        )
        return buttonsContainer
    }

    private fun configureButtonsContainer(
        buttonsContainer: LinearLayout,
        mute: View,
        unmute: View,
        end: View,
        useOptionOverrides: Boolean,
        usesDefaultCompactControls: Boolean
    ) {
        mute.setOnClickListener { muteTapped() }
        unmute.setOnClickListener { muteTapped() }
        end.setOnClickListener { handleEndTapped() }

        val usesLegacyControls = usesLegacyControls(mute, unmute, end)
        val usesPillControls =
            mute is MuteButtonPill && unmute is UnmuteButtonPill && end is EndCallButtonPill
        val useDefaultResizablePillLayout =
            useOptionOverrides &&
                !usesDefaultCompactControls &&
                usesPillControls &&
                options.controlsUseEqualWidths == null
        val useEqualWidths =
            if (useOptionOverrides) options.controlsUseEqualWidths ?: useDefaultResizablePillLayout else false
        val muteToggleContainer = createMuteToggleContainer(mute, unmute, fillAvailableWidth = useEqualWidths)
        if (useEqualWidths && usesPillControls) {
            for (button in listOf(mute, unmute, end)) {
                button.minimumWidth = 0
            }
        }
        if (useEqualWidths) {
            buttonsContainer.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val controlsSpacing = if (useOptionOverrides) {
            (options.controlsSpacingDp ?: when {
                usesLegacyControls -> controlButtonSpacingDp
                usesDefaultCompactControls -> compactControlsSpacingDp
                else -> customControlsSpacingDp
            }).dp
        } else {
            compactControlsSpacingDp.dp
        }
        buttonsContainer.addView(muteToggleContainer, controlLayoutParams(muteToggleContainer, useEqualWidths))
        (muteToggleContainer.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = controlsSpacing
        buttonsContainer.addView(
            end,
            controlLayoutParams(end, useEqualWidths)
        )
        updateMuteControl(isMuted = isMuted)
    }

    private fun defaultMuteButton(useCompactLayout: Boolean): View {
        if (useCompactLayout) {
            return defaultCompactMuteButton()
        }
        val backgroundColor = options.voiceStyle.muteButtonColor ?: DEFAULT_MUTE_CONTROL_BACKGROUND_COLOR
        return MuteButtonPill(
            context = requireContext(),
            backgroundColor = backgroundColor,
            iconColor = defaultMuteButtonIconColor(backgroundColor),
            muteIconResId = options.muteIconResId,
            waveformUserColor = options.voiceStyle.voiceWaveformUserColor,
            waveformAgentColor = options.voiceStyle.voiceWaveformAgentColor
        )
    }

    private fun defaultUnmuteButton(useCompactLayout: Boolean): View {
        if (useCompactLayout) {
            return defaultCompactUnmuteButton()
        }
        val backgroundColor = options.voiceStyle.muteButtonColor ?: DEFAULT_MUTE_CONTROL_BACKGROUND_COLOR
        return UnmuteButtonPill(
            context = requireContext(),
            backgroundColor = backgroundColor,
            unmuteIconResId = options.mutedIconResId
        )
    }

    private fun defaultCompactMuteButton(): View {
        val backgroundColor = options.voiceStyle.muteButtonColor ?: DEFAULT_MUTE_CONTROL_BACKGROUND_COLOR
        return MuteButtonPill(
            context = requireContext(),
            backgroundColor = backgroundColor,
            iconColor = defaultMuteButtonIconColor(backgroundColor),
            muteIconResId = options.muteIconResId,
            waveformUserColor = options.voiceStyle.voiceWaveformUserColor,
            waveformAgentColor = options.voiceStyle.voiceWaveformAgentColor,
            layout = VoiceControlButtonLayout.COMPACT
        )
    }

    private fun defaultCompactUnmuteButton(): View {
        val backgroundColor = options.voiceStyle.muteButtonColor ?: DEFAULT_MUTE_CONTROL_BACKGROUND_COLOR
        return UnmuteButtonPill(
            context = requireContext(),
            backgroundColor = backgroundColor,
            unmuteIconResId = options.mutedIconResId,
            layout = VoiceControlButtonLayout.COMPACT
        )
    }

    private fun defaultCompactEndCallButton(): View {
        return EndCallButtonPill(
            context = requireContext(),
            backgroundColor = options.voiceStyle.endConversationButtonColor ?: DEFAULT_END_CALL_CONTROL_BACKGROUND_COLOR,
            iconColor = options.voiceStyle.endConversationButtonIconColor,
            iconResId = options.endConversationIconResId,
            layout = VoiceControlButtonLayout.COMPACT
        )
    }

    private fun defaultEndCallButton(useCompactLayout: Boolean): View {
        if (useCompactLayout) {
            return defaultCompactEndCallButton()
        }
        return EndCallButtonPill(
            context = requireContext(),
            backgroundColor = options.voiceStyle.endConversationButtonColor ?: DEFAULT_END_CALL_CONTROL_BACKGROUND_COLOR,
            iconColor = options.voiceStyle.endConversationButtonIconColor,
            iconResId = options.endConversationIconResId
        )
    }

    private fun defaultTextComposerSendButtonTintColor(): Int =
        options.voiceStyle.textComposerSendButtonTintColor
            ?: options.voiceStyle.messageColors.userBubble
            ?: DEFAULT_USER_BUBBLE_COLOR

    private fun defaultMuteButtonIconColor(backgroundColor: Int): Int {
        val configuredIconColor = options.voiceStyle.muteButtonIconColor
        return if (
            options.voiceStyle.muteButtonColor != null &&
            configuredIconColor == DEFAULT_MUTE_CONTROL_ICON_COLOR
        ) {
            contrastingBlackOrWhite(backgroundColor)
        } else {
            configuredIconColor
        }
    }

    private fun usesLegacyControls(mute: View, unmute: View, end: View): Boolean =
        mute is MuteButtonLegacy || unmute is UnmuteButtonLegacy || end is EndCallButtonLegacy

    private fun createMuteToggleContainer(
        mute: View,
        unmute: View,
        fillAvailableWidth: Boolean
    ): FrameLayout {
        return FrameLayout(requireContext()).apply {
            val width = maxPositiveLayoutDimension(mute, unmute) { it.width }
            val height = maxPositiveLayoutDimension(mute, unmute) { it.height }
            val childWidth = if (fillAvailableWidth) {
                ViewGroup.LayoutParams.MATCH_PARENT
            } else {
                width ?: ViewGroup.LayoutParams.WRAP_CONTENT
            }
            if (height != null && (fillAvailableWidth || width != null)) {
                layoutParams = LinearLayout.LayoutParams(
                    childWidth,
                    height
                )
            }
            for (button in listOf(mute, unmute)) {
                addView(
                    button,
                    FrameLayout.LayoutParams(
                        childWidth,
                        height ?: ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
        }
    }

    private fun maxPositiveLayoutDimension(
        first: View,
        second: View,
        getDimension: (ViewGroup.LayoutParams) -> Int
    ): Int? {
        return listOfNotNull(first.layoutParams, second.layoutParams)
            .map(getDimension)
            .filter { it > 0 }
            .maxOrNull()
    }

    private fun controlLayoutParams(view: View, useEqualWidths: Boolean): LinearLayout.LayoutParams {
        if (useEqualWidths) {
            val height =
                view.layoutParams?.height?.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
            return LinearLayout.LayoutParams(0, height, 1f)
        }
        val width = view.layoutParams?.width?.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
        val height = view.layoutParams?.height?.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
        return LinearLayout.LayoutParams(width, height)
    }

    private fun updateMuteControl(isMuted: Boolean) {
        muteButton?.visibility = if (isMuted) View.GONE else View.VISIBLE
        unmuteButton?.visibility = if (isMuted) View.VISIBLE else View.GONE
        compactMuteButton?.visibility = if (isMuted) View.GONE else View.VISIBLE
        compactUnmuteButton?.visibility = if (isMuted) View.VISIBLE else View.GONE
        if (isMuted) {
            muteLevelDisplay?.resetLevels()
            compactMuteLevelDisplay?.resetLevels()
        } else {
            muteLevelDisplay?.setInputLevel(latestInputAudioLevel)
            muteLevelDisplay?.setOutputLevel(latestOutputAudioLevel)
            if (compactButtonsContainer?.visibility == View.VISIBLE) {
                compactMuteLevelDisplay?.setInputLevel(latestInputAudioLevel)
                compactMuteLevelDisplay?.setOutputLevel(latestOutputAudioLevel)
            }
        }
    }

    private fun updateTextComposerEditingState(isEditing: Boolean) {
        if (!options.enableTextInput) {
            return
        }
        isTextComposerEditing = isEditing
        setTextComposerKeyboardVisible(isVisible = isEditing)
        val useOnlyNormalControls = usesOnlyNormalControlsWithTextInput()
        val showNormalControls = useOnlyNormalControls || (!options.useCompactControls && !isEditing)
        val showCompactControls = !useOnlyNormalControls && (options.useCompactControls || isEditing)
        compactButtonsContainer?.visibility = if (showCompactControls) View.VISIBLE else View.GONE
        normalButtonsContainer?.visibility = if (showNormalControls) View.VISIBLE else View.GONE
        (textComposerView?.layoutParams as? LinearLayout.LayoutParams)?.let { layoutParams ->
            layoutParams.marginEnd = if (showCompactControls) 8.dp else 0
            textComposerView?.layoutParams = layoutParams
        }
        disclosureLabel.visibility =
            if (
                options.disclosureText.isNullOrBlank() ||
                    (!options.useCompactControls && isEditing)
            ) View.GONE else View.VISIBLE
        if (showCompactControls && !isMuted) {
            compactMuteLevelDisplay?.setInputLevel(latestInputAudioLevel)
            compactMuteLevelDisplay?.setOutputLevel(latestOutputAudioLevel)
        } else {
            compactMuteLevelDisplay?.resetLevels()
        }
    }

    private fun setTextComposerKeyboardVisible(isVisible: Boolean) {
        val editText = textComposerView?.editText ?: return
        val inputMethodManager =
            editText.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        cancelTextComposerKeyboardCallbacks()
        val generation = ++textComposerKeyboardGeneration
        if (isVisible) {
            if (!editText.hasFocus()) {
                editText.requestFocus()
            }
            textComposerKeyboardShowPending = true
            textComposerKeyboardShowRetryCount = 0
            val showRunnable = Runnable {
                if (generation != textComposerKeyboardGeneration) {
                    return@Runnable
                }
                textComposerKeyboardShowRunnable = null
                inputMethodManager?.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
                scheduleTextComposerKeyboardShowRetry(generation, editText, inputMethodManager)
            }
            textComposerKeyboardShowRunnable = showRunnable
            mainHandler.post(showRunnable)
        } else {
            if (editText.hasFocus()) {
                editText.clearFocus()
            }
            inputMethodManager?.hideSoftInputFromWindow(editText.windowToken, 0)
        }
    }

    private fun scheduleTextComposerKeyboardShowRetry(
        generation: Int,
        editText: EditText,
        inputMethodManager: InputMethodManager?
    ) {
        val graceRunnable = Runnable {
            if (generation != textComposerKeyboardGeneration) {
                return@Runnable
            }
            textComposerKeyboardGraceRunnable = null
            if (!isTextComposerEditing || !editText.hasFocus()) {
                textComposerKeyboardShowPending = false
                textComposerKeyboardShowRetryCount = 0
                return@Runnable
            }
            val isKeyboardVisible = ViewCompat.getRootWindowInsets(editText)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            if (isKeyboardVisible) {
                textComposerKeyboardShowPending = false
                textComposerKeyboardShowRetryCount = 0
                return@Runnable
            }
            if (textComposerKeyboardShowRetryCount >= textComposerKeyboardMaxShowRetries) {
                textComposerKeyboardShowPending = false
                textComposerKeyboardShowRetryCount = 0
                return@Runnable
            }
            textComposerKeyboardShowRetryCount += 1
            inputMethodManager?.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
            scheduleTextComposerKeyboardShowRetry(generation, editText, inputMethodManager)
        }
        textComposerKeyboardGraceRunnable = graceRunnable
        mainHandler.postDelayed(graceRunnable, textComposerKeyboardShowGraceMs)
    }

    private fun cancelTextComposerKeyboardCallbacks() {
        textComposerKeyboardShowRunnable?.let { mainHandler.removeCallbacks(it) }
        textComposerKeyboardShowRunnable = null
        textComposerKeyboardGraceRunnable?.let { mainHandler.removeCallbacks(it) }
        textComposerKeyboardGraceRunnable = null
        textComposerKeyboardShowPending = false
        textComposerKeyboardShowRetryCount = 0
    }

    private fun sendComposerText() {
        if (!options.enableTextInput) {
            return
        }
        val composer = textComposerView ?: return
        val text = composer.editText.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            return
        }
        if (voiceSession?.sendTextClient(text) != true) {
            Log.d(VOICE_TAG, "AgentVoiceController: text_client send skipped; voice session is not connected")
            return
        }
        composer.editText.text?.clear()
        composer.updateSendButtonVisibility(animated = false)
    }

    private fun ensureRendererLoaded() {
        if (rendererView != null) {
            return
        }
        val renderer = VoiceRendererView(
            context = requireContext(),
            agentConfig = agentConfig,
            options = options,
            conversationEventListener = controller?.conversationEventListener,
            delegate = this
        )
        rendererView = renderer
        // A held renderer stays laid out and drawing under the loading indicator; a hidden WebView
        // has no size and never reports its first card.
        renderer.visibility = if (isHoldingLoadingForFirstMessage) View.VISIBLE else View.GONE
        if (isHoldingLoadingForFirstMessage) {
            renderer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            renderer.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        contentContainer.addView(
            renderer,
            if (isHoldingLoadingForFirstMessage) 0 else -1,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    private fun setRendererFullscreen(fullscreen: Boolean) {
        if (fullscreen == isRendererFullscreen) {
            return
        }
        val renderer = rendererView ?: return
        val visibility = renderer.visibility
        (renderer.parent as? ViewGroup)?.removeView(renderer)
        if (fullscreen) {
            rootContainer.addView(
                renderer,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply { topMargin = fullscreenRendererTopMargin() }
            )
            renderer.bringToFront()
        } else {
            contentContainer.addView(
                renderer,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        renderer.visibility = visibility
        isRendererFullscreen = fullscreen
        rendererFullscreenBackCallback.isEnabled = fullscreen
    }

    private fun setReconnectingBannerVisible(visible: Boolean) {
        reconnectingBanner.visibility = if (visible) View.VISIBLE else View.GONE
        updateFullscreenRendererTopMargin()
    }

    private fun updateFullscreenRendererTopMargin() {
        if (!isRendererFullscreen) {
            return
        }
        val topMargin = fullscreenRendererTopMargin()
        val renderer = rendererView ?: return
        if ((renderer.layoutParams as? FrameLayout.LayoutParams)?.topMargin != topMargin) {
            renderer.updateLayoutParams<FrameLayout.LayoutParams> { this.topMargin = topMargin }
        }
    }

    /** Keeps a visible banner, and the title bar above it, uncovered by the fullscreen renderer. */
    private fun fullscreenRendererTopMargin(): Int {
        val isBannerVisible = reconnectingBanner.visibility == View.VISIBLE || errorBanner.visibility == View.VISIBLE
        return if (isBannerVisible) (toolbar?.height ?: 0) + BANNER_HEIGHT_DP.dp else 0
    }

    private fun showLoadingState(visible: Boolean) {
        val isLoadingVisible = visible || isHoldingLoadingForFirstMessage
        loadingIndicator.visibility = if (isLoadingVisible) View.VISIBLE else View.GONE
        placeholderCenterVisual?.view?.visibility = if (isLoadingVisible) View.GONE else View.VISIBLE
        placeholderLabel.visibility = if (isLoadingVisible) View.GONE else View.VISIBLE
        if (isLoadingVisible) {
            placeholderWaveform?.resetLevels()
        }
    }

    /**
     * The live waveform when it is the center visual, or null when the host's static
     * `voiceWaveformIconResId` drawable is shown instead (level updates are meaningless then).
     */
    private val placeholderWaveform: VoiceWaveformView?
        get() = (placeholderCenterVisual as? PlaceholderCenterVisual.Waveform)?.view

    // The waveform gates its own frame callback on its aggregated visibility, so it stops animating
    // on its own once the renderer takes over the center of the screen and resumes if it is shown
    // again; these only have to route levels to it.
    private fun setWaveformUserLevels(bands: FloatArray) {
        placeholderWaveform?.setUserLevels(bands)
    }

    private fun setWaveformAgentLevels(bands: FloatArray) {
        placeholderWaveform?.setAgentLevels(bands)
    }

    private fun markInitialGreetingReceivedIfNeeded() {
        if (hasReceivedInitialGreeting) {
            return
        }
        hasReceivedInitialGreeting = true
        cancelInitialGreetingFallback()
        showLoadingState(false)
    }

    private fun scheduleInitialGreetingFallbackIfNeeded() {
        if (
            hasReceivedInitialGreeting ||
            hasReceivedInitialAudioMessage ||
            initialGreetingFallbackRunnable != null
        ) {
            return
        }
        val runnable = Runnable { markInitialGreetingReceivedIfNeeded() }
        initialGreetingFallbackRunnable = runnable
        mainHandler.postDelayed(runnable, initialGreetingFallbackDelayMs)
    }

    private fun cancelInitialGreetingFallback() {
        initialGreetingFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        initialGreetingFallbackRunnable = null
    }

    private fun beginFirstMessageHoldIfNeeded() {
        if (!options.holdLoadingUntilFirstMessageRenders) {
            return
        }
        firstMessageHoldDeadlineUptimeMs = SystemClock.uptimeMillis() + firstMessageHoldTimeoutMs
        resumeFirstMessageHoldIfNeeded()
    }

    /** Covers the renderer and arms the timeout for a hold this view or a previous one started. */
    private fun resumeFirstMessageHoldIfNeeded() {
        if (!isHoldingLoadingForFirstMessage) {
            return
        }
        // The cover must be opaque to hide the renderer drawing underneath it.
        val background = options.voiceStyle.backgroundColor
        placeholderContainer.setBackgroundColor(
            if (Color.alpha(background) == 255) background else themeColorBackground()
        )
        // Keeps touches from reaching the covered WebView. A touch listener, unlike isClickable, does
        // not give TalkBack a click action that does nothing.
        placeholderContainer.setOnTouchListener(consumeTouchListener)
        // The composer stays out of the loading screen; invisible rather than gone so the end-call
        // control beside it keeps its place and stays usable.
        textComposerView?.let { composer ->
            updateTextComposerEditingState(isEditing = false)
            composer.visibility = View.INVISIBLE
        }
        ensureRendererLoaded()
        armFirstMessageHoldTimeout()
    }

    private fun armFirstMessageHoldTimeout() {
        val deadline = firstMessageHoldDeadlineUptimeMs ?: return
        mainHandler.removeCallbacks(firstMessageHoldTimeoutRunnable)
        mainHandler.postAtTime(firstMessageHoldTimeoutRunnable, deadline)
    }

    private fun themeColorBackground(): Int {
        val attributes = requireContext().obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground))
        return try {
            attributes.getColor(0, Color.WHITE)
        } finally {
            attributes.recycle()
        }
    }

    /**
     * Ends the hold and shows what the screen would show without it: renderer content if an
     * attachment arrived, otherwise the loading or waveform state the greeting flags imply.
     */
    private fun endFirstMessageHold() {
        if (!isHoldingLoadingForFirstMessage) {
            return
        }
        firstMessageHoldDeadlineUptimeMs = null
        mainHandler.removeCallbacks(firstMessageHoldTimeoutRunnable)
        placeholderContainer.background = null
        placeholderContainer.setOnTouchListener(null)
        textComposerView?.visibility = View.VISIBLE
        rendererView?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        rendererView?.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        if (hasAttachmentAwaitingReveal) {
            revealRendererContentIfNeeded()
        } else {
            rendererView?.visibility = View.GONE
        }
        showLoadingState(!hasReceivedInitialGreeting)
    }

    private fun updateUIForState(state: VoiceSessionManager.State) {
        when (state) {
            VoiceSessionManager.State.CONNECTING -> {
                refreshActiveControls()
                showLoadingState(!hasReceivedInitialGreeting)
                cancelInitialGreetingFallback()
            }
            VoiceSessionManager.State.LISTENING -> {
                showLoadingState(!hasReceivedInitialGreeting)
                scheduleInitialGreetingFallbackIfNeeded()
                refreshActiveControls()
            }
            VoiceSessionManager.State.SPEAKING -> {
                showLoadingState(!hasReceivedInitialGreeting)
                cancelInitialGreetingFallback()
                refreshActiveControls()
            }
            VoiceSessionManager.State.ENDED -> {
                endFirstMessageHold()
                setReconnectingBannerVisible(false)
                showLoadingState(false)
                cancelInitialGreetingFallback()
                latestInputAudioLevel = 0f
                latestOutputAudioLevel = 0f
                placeholderWaveform?.resetLevels()
                muteLevelDisplay?.resetLevels()
                compactMuteLevelDisplay?.resetLevels()
                if (controlState != ControlState.ERROR_AWAITING_EXIT) {
                    setControlState(ControlState.ENDED)
                }
            }
        }
    }

    private fun refreshActiveControls() {
        if (controlState == ControlState.ACTIVE) {
            setControlState(ControlState.ACTIVE)
        }
    }

    private fun setControlState(state: ControlState) {
        controlState = state
        val sessionEnabled = state.sessionEnabled
        val exitEnabled = state.exitEnabled
        val sessionAlpha = if (sessionEnabled) 1f else 0.5f
        for (button in listOfNotNull(muteButton, unmuteButton, compactMuteButton, compactUnmuteButton)) {
            button.isEnabled = sessionEnabled
            button.alpha = sessionAlpha
        }
        val exitAlpha = if (exitEnabled) 1f else 0.5f
        for (button in listOfNotNull(endButton, compactEndButton)) {
            button.isEnabled = exitEnabled
            button.alpha = exitAlpha
        }
        textComposerView?.let { composer ->
            val composerEnabled = sessionEnabled && options.enableTextInput
            composer.editText.isEnabled = composerEnabled
            composer.sendButton.isEnabled = composerEnabled
            composer.alpha = if (composerEnabled) 1f else 0.5f
            if (!composerEnabled) {
                updateTextComposerEditingState(isEditing = false)
            }
        }
        switchToChatMenuItem?.isEnabled = sessionEnabled
        switchToChatMenuItem?.icon?.alpha = if (sessionEnabled) 255 else 128
    }

    private fun showErrorState(message: String) {
        endFirstMessageHold()
        setControlState(ControlState.ERROR_AWAITING_EXIT)
        latestInputAudioLevel = 0f
        latestOutputAudioLevel = 0f
        placeholderWaveform?.resetLevels()
        muteLevelDisplay?.resetLevels()
        compactMuteLevelDisplay?.resetLevels()
        shutdownVoiceSessionIfNeeded()
        setReconnectingBannerVisible(false)
        errorBanner.text = message
        errorBanner.visibility = View.VISIBLE

        if (isRendererFullscreen) {
            setRendererFullscreen(false)
            rendererView?.requestInlineDisplayMode {}
        }

        if (hasShownFirstAttachment) {
            rendererView?.visibility = View.VISIBLE
            placeholderContainer.visibility = View.GONE
        } else {
            rendererView?.visibility = View.GONE
            placeholderContainer.visibility = View.GONE
        }

        loadingIndicator.visibility = View.GONE
    }

    private fun muteTapped() {
        isMuted = !isMuted
        if (isMuted) {
            voiceSession?.pauseListening()
            latestInputAudioLevel = 0f
            muteLevelDisplay?.setInputLevel(0f)
            compactMuteLevelDisplay?.setInputLevel(0f)
            setWaveformUserLevels(AudioSpectrumAnalyser.restingLevels())
        } else {
            voiceSession?.resumeListening()
        }
        updateMuteControl(isMuted)
    }

    private fun switchToChatTapped() {
        shutdownVoiceSessionIfNeeded(AgentVoiceCloseReason.CONTINUE_IN_CHAT)
        deliverSwitchToChatIfNeeded(agentInitiated = false)
    }

    private fun audioErrorMessage(error: Throwable): String? =
        when ((error as? VoiceAudioException)?.reason) {
            VoiceAudioException.Reason.UNAVAILABLE -> options.voiceAudioUnavailableErrorMessage
            VoiceAudioException.Reason.INTERRUPTED -> options.voiceAudioInterruptedErrorMessage
            null -> null
        }

    override fun onReceiveCredentials(conversationID: String, encryptionKey: String?) {
        voiceCallbacks?.onSessionInfoReceived(conversationID, encryptionKey)
    }

    override fun onReceiveResumeToken(token: String) {
        voiceCallbacks?.onResumeTokenReceived(token)
    }

    override fun onMessageSendReady() {
        voiceCallbacks?.onMessageSendReady()
    }

    override fun onReceiveInitialAudio() {
        hasReceivedInitialAudioMessage = true
        cancelInitialGreetingFallback()
    }

    override fun onStartInitialAudioPlayback() {
        firstMessageHoldDeadlineUptimeMs?.let { deadline ->
            firstMessageHoldDeadlineUptimeMs =
                minOf(deadline, SystemClock.uptimeMillis() + firstMessageHoldGreetingGraceMs)
            armFirstMessageHoldTimeout()
        }
        markInitialGreetingReceivedIfNeeded()
    }

    override fun onUpdateInputAudioLevel(level: Float) {
        if (isMuted) {
            return
        }
        latestInputAudioLevel = level
        muteLevelDisplay?.setInputLevel(level)
        if (compactButtonsContainer?.visibility == View.VISIBLE) {
            compactMuteLevelDisplay?.setInputLevel(level)
        }
    }

    override fun onUpdateOutputAudioLevel(level: Float) {
        latestOutputAudioLevel = level
        muteLevelDisplay?.setOutputLevel(level)
        if (compactButtonsContainer?.visibility == View.VISIBLE) {
            compactMuteLevelDisplay?.setOutputLevel(level)
        }
    }

    override fun onUpdateInputAudioBands(bands: FloatArray) {
        if (isMuted) {
            return
        }
        setWaveformUserLevels(bands)
    }

    override fun onUpdateOutputAudioBands(bands: FloatArray) {
        setWaveformAgentLevels(bands)
    }

    override fun onReceiveConversationEvent(event: AgentVoiceConversationEvent) {
        mainHandler.post {
            if (!options.enableTextInput) {
                return@post
            }
            deliverConversationEventAttachmentsIfNeeded(event)
            if (rendererFailed) {
                return@post
            }
            ensureRendererLoaded()
            revealRendererContentIfNeeded()
            markInitialGreetingReceivedIfNeeded()
            rendererView?.pushConversationEvent(event)
        }
    }

    override fun onReceiveAttachments(attachments: List<Map<String, Any?>>) {
        val (secretRefreshAttachments, renderableAttachments) = attachments.partition {
            SecretRefreshOrchestrator.isSecretRefreshAttachment(it)
        }
        if (secretRefreshAttachments.isNotEmpty()) {
            val orchestrator = secretRefreshOrchestrator
            if (orchestrator != null) {
                orchestrator.setCallbacks(voiceCallbacks)
                secretRefreshAttachments.forEach { orchestrator.handle(it) }
            } else {
                Log.w(VOICE_TAG, "Received secret_refresh attachment but no orchestrator is registered")
            }
        }

        if (renderableAttachments.isEmpty()) {
            return
        }

        if (options.enableTextInput) {
            Log.d(VOICE_TAG, "AgentVoiceController: skipping attachments_server render because enableTextInput uses conversation events")
            return
        }

        val signature = canonicalizeForSignature(renderableAttachments)
        if (signature == lastRenderableAttachmentsSignature) {
            return
        }
        lastRenderableAttachmentsSignature = signature

        val agentAttachments = renderableAttachments.toAgentAttachments()

        if (agentAttachments.isNotEmpty()) {
            voiceCallbacks?.onAgentAttachments(agentAttachments)
        }

        if (rendererFailed) {
            return
        }
        ensureRendererLoaded()
        if (rendererFailed) {
            return
        }
        revealRendererContentIfNeeded()
        rendererView?.pushAttachments(renderableAttachments)
    }

    private fun deliverConversationEventAttachmentsIfNeeded(event: AgentVoiceConversationEvent) {
        if (event.attachments.isEmpty()) {
            return
        }
        val signature = "${event.messageId}:${canonicalizeForSignature(event.attachments)}"
        if (!deliveredConversationAttachmentSignatures.add(signature)) {
            return
        }
        val (secretRefreshAttachments, renderableAttachments) = event.attachments.partition {
            SecretRefreshOrchestrator.isSecretRefreshAttachment(it)
        }
        if (secretRefreshAttachments.isNotEmpty()) {
            val orchestrator = secretRefreshOrchestrator
            if (orchestrator != null) {
                orchestrator.setCallbacks(voiceCallbacks)
                secretRefreshAttachments.forEach { orchestrator.handle(it) }
            } else {
                Log.w(VOICE_TAG, "Received secret_refresh attachment but no orchestrator is registered")
            }
        }
        val parsedAttachments = renderableAttachments.toAgentAttachments()
        if (parsedAttachments.isEmpty()) {
            return
        }
        if (event.role == USER_CONVERSATION_EVENT_ROLE) {
            voiceCallbacks?.onUserAttachments(parsedAttachments)
        } else {
            voiceCallbacks?.onAgentAttachments(parsedAttachments)
        }
    }

    private fun revealRendererContentIfNeeded() {
        if (hasShownFirstAttachment) {
            return
        }
        if (isHoldingLoadingForFirstMessage) {
            hasAttachmentAwaitingReveal = true
            return
        }
        hasShownFirstAttachment = true
        placeholderContainer.visibility = View.GONE
        placeholderWaveform?.resetLevels()
        rendererView?.visibility = View.VISIBLE
    }

    override fun onChangeState(state: VoiceSessionManager.State) {
        mainHandler.post {
            updateUIForState(state)
        }
    }

    override fun onError(error: Throwable) {
        Log.e(VOICE_TAG, "Voice session error", error)
        mainHandler.post {
            // Only a 401/403 handshake points at credentials. See onConnectionError.
            showErrorState(audioErrorMessage(error) ?: options.voiceConnectionLostErrorMessage)
            voiceCallbacks?.onVoiceError(error)
        }
    }

    override fun onStartReconnecting() {
        mainHandler.post {
            if (controlState == ControlState.ACTIVE) {
                setReconnectingBannerVisible(true)
            }
            voiceCallbacks?.onVoiceReconnecting()
        }
    }

    override fun onReconnect() {
        mainHandler.post {
            setReconnectingBannerVisible(false)
            voiceCallbacks?.onVoiceReconnected()
        }
    }

    override fun onConnectionError(error: Throwable, isAuthenticationFailure: Boolean) {
        Log.e(VOICE_TAG, "Voice connection error", error)
        mainHandler.post {
            showErrorState(
                if (isAuthenticationFailure) {
                    options.voiceConnectionErrorMessage
                } else {
                    options.voiceConnectionLostErrorMessage
                }
            )
            voiceCallbacks?.onVoiceError(error)
        }
    }

    override fun onEnd() {
        mainHandler.post {
            updateUIForState(VoiceSessionManager.State.ENDED)
            shutdownVoiceSessionIfNeeded()
            deliverVoiceEndedIfNeeded()
        }
    }

    override fun onContinueInChat() {
        mainHandler.post {
            updateUIForState(VoiceSessionManager.State.ENDED)
            // The server already closed the SVP session for the handoff; mark it shut down and
            // deliver the switch-to-chat exit so the coordinator presents chat. The exit-state
            // guard prevents double-firing if the user had also tapped the chat-bubble action.
            shutdownVoiceSessionIfNeeded()
            deliverSwitchToChatIfNeeded(agentInitiated = true)
        }
    }

    override fun onSVPClientEvent(text: String, attachments: List<Map<String, Any?>>) {
        if (text.isNotEmpty()) {
            voiceSession?.sendTextClient(text)
        }
        if (attachments.isNotEmpty()) {
            voiceSession?.sendAttachmentsClient(attachments)
        }
    }

    override fun onAttachmentRendered(cardRendered: Boolean?) {
        // null comes from renderers that predate `cardRendered`; their first report ends the hold.
        if (cardRendered == false || !isHoldingLoadingForFirstMessage) {
            return
        }
        endFirstMessageHoldOnRenderedContent()
    }

    private fun endFirstMessageHoldOnRenderedContent() {
        // Something drew, so end on it even if its attachment never passed through the reveal gate.
        hasAttachmentAwaitingReveal = true
        endFirstMessageHold()
        // The drawn card stands in for the greeting, so a recreated view does not show the loading
        // indicator again.
        markInitialGreetingReceivedIfNeeded()
    }

    override fun onVoiceRendererError(error: Throwable) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onVoiceRendererError(error) }
            return
        }
        Log.e(VOICE_TAG, "Renderer error", error)
        rendererFailed = true
        // A failed renderer has nothing to reveal.
        hasAttachmentAwaitingReveal = false
        endFirstMessageHold()
        setRendererFullscreen(false)
        rendererView?.visibility = View.GONE
        placeholderContainer.visibility = View.VISIBLE
    }

    private fun setDisclosureText(textView: TextView) {
        val disclosure = disclosureText(options.disclosureText.orEmpty(), ::onLinkClick)
        textView.text = disclosure
        if (disclosure.getSpans(0, disclosure.length, ClickableSpan::class.java).isEmpty()) return
        options.voiceStyle.conversationDisclosureLinkColor?.let { textView.setLinkTextColor(it) }
        textView.movementMethod = LinkMovementMethod.getInstance()
        ViewCompat.enableAccessibleClickableSpanSupport(textView)
    }

    override fun onLinkClick(url: Uri) {
        if (voiceCallbacks?.onLinkClick(url) == true) {
            return
        }
        // Prefer VoiceCallbacks now that it inherits AgentEventListener, but keep the
        // conversationEventListener fallback for older direct-voice integrations that handled
        // voice renderer links there. If both are different objects and the voice callback returns
        // false, both may observe the URL before the SDK falls back to Intent.ACTION_VIEW.
        val conversationEventListener = controller?.conversationEventListener
        if (conversationEventListener !== voiceCallbacks && conversationEventListener?.onLinkClick(url) == true) {
            return
        }

        val intent = Intent(Intent.ACTION_VIEW, url).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            requireContext().startActivity(intent)
        } catch (e: Throwable) {
            Log.w(VOICE_TAG, "Failed to start activity for external URL", e)
        }
    }

    override fun onDisplayModeChanged(displayMode: VoiceRendererDisplayMode) {
        val fullscreen = controlState == ControlState.ACTIVE && displayMode == VoiceRendererDisplayMode.FULLSCREEN
        // Only a mounted attachment asks for fullscreen, so the request ends the hold like a drawn
        // card does, and the renderer never goes fullscreen above the cover.
        if (fullscreen && isHoldingLoadingForFirstMessage) {
            endFirstMessageHoldOnRenderedContent()
        }
        setRendererFullscreen(fullscreen)
    }

    private fun canonicalizeForSignature(value: Any?): String {
        return when (value) {
            null -> "null"
            is String -> JSONObject.quote(value)
            is Number, is Boolean -> value.toString()
            is Map<*, *> -> {
                val entries = value.entries
                    .filter { it.key is String }
                    .sortedBy { it.key as String }
                    .joinToString(",") { entry ->
                        val key = entry.key as String
                        "${JSONObject.quote(key)}:${canonicalizeForSignature(entry.value)}"
                    }
                "{$entries}"
            }
            is Iterable<*> -> {
                val items = value.joinToString(",") { item -> canonicalizeForSignature(item) }
                "[$items]"
            }
            is Array<*> -> {
                val items = value.joinToString(",") { item -> canonicalizeForSignature(item) }
                "[$items]"
            }
            is JSONArray -> {
                val items = (0 until value.length()).joinToString(",") { index ->
                    canonicalizeForSignature(value.opt(index))
                }
                "[$items]"
            }
            is JSONObject -> {
                val keys = value.keys().asSequence().toList().sorted()
                val entries = keys.joinToString(",") { key ->
                    "${JSONObject.quote(key)}:${canonicalizeForSignature(value.opt(key))}"
                }
                "{$entries}"
            }
            else -> JSONObject.quote(value.toString())
        }
    }
}

private enum class VoiceExitState {
    NONE,
    ENDED,
    DISMISSED,
    SWITCHED_TO_CHAT,
}

internal class AgentVoiceViewModel : ViewModel() {
    internal var controller: AgentVoiceController? = null
    internal var retainedSession: RetainedVoiceSession? = null
    internal var hasEndedConversation = false

    override fun onCleared() {
        retainedSession?.discard()
        retainedSession = null
    }
}

internal data class RetainedVoiceSession(
    val session: VoiceSessionManager,
    val secretRefreshOrchestrator: SecretRefreshOrchestrator?,
    val isMuted: Boolean,
    val latestInputAudioLevel: Float,
    val latestOutputAudioLevel: Float,
    val hasReceivedInitialGreeting: Boolean,
    val hasReceivedInitialAudioMessage: Boolean,
    val firstMessageHoldDeadlineUptimeMs: Long?,
    private val discardCloseReason: AgentVoiceCloseReason
) {
    fun discard(closeReason: AgentVoiceCloseReason = this.discardCloseReason) {
        secretRefreshOrchestrator?.cancel()
        session.disconnect(closeReason = closeReason)
        VoiceSessionService.stop(AppContextHolder.applicationContext)
    }
}

private fun Fragment.resolvePlaceholderTextColor(): Int {
    val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    val alpha = 184
    return if (uiMode == Configuration.UI_MODE_NIGHT_YES) {
        Color.argb(alpha, 238, 238, 238)
    } else {
        Color.argb(alpha, 17, 17, 17)
    }
}

private fun voiceControlsColorFallback(color: Int): Int =
    color.takeIf { Color.alpha(it) != 0 } ?: Color.parseColor("#12304C")

private fun contrastingBlackOrWhite(color: Int): Int {
    val luminance = relativeLuminance(color)
    val whiteContrast = (1.0 + 0.05) / (luminance + 0.05)
    val blackContrast = (luminance + 0.05) / 0.05
    return if (whiteContrast > blackContrast) Color.WHITE else DEFAULT_MUTE_CONTROL_ICON_COLOR
}

private fun relativeLuminance(color: Int): Double {
    fun linearized(component: Int): Double {
        val value = component / 255.0
        return if (value <= 0.03928) {
            value / 12.92
        } else {
            Math.pow((value + 0.055) / 1.055, 2.4)
        }
    }
    return 0.2126 * linearized(Color.red(color)) +
        0.7152 * linearized(Color.green(color)) +
        0.0722 * linearized(Color.blue(color))
}

private val Int.dp: Int
    get() = (this * Resources.getSystem().displayMetrics.density).toInt()
