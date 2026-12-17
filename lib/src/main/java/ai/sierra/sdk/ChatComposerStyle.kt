// Copyright Sierra
@file:OptIn(SierraInternalApi::class)

package ai.sierra.sdk

import android.os.Parcelable
import androidx.annotation.ColorInt
import androidx.annotation.RestrictTo
import kotlinx.parcelize.Parcelize
import org.json.JSONObject

/**
 * Insets for one edge box of the message composer, in density-independent pixels. `start` and
 * `end` are logical, so one set of insets is correct in both layout directions.
 */
@Parcelize
data class ChatComposerInsets(
    /** Inset from the top edge. */
    val top: Int? = null,

    /** Inset from the leading edge (left in LTR, right in RTL). */
    val start: Int? = null,

    /** Inset from the bottom edge. */
    val bottom: Int? = null,

    /** Inset from the trailing edge (right in LTR, left in RTL). */
    val end: Int? = null,
) : Parcelable {
    internal fun toJSON(): Map<String, Any?> {
        val json = mutableMapOf<String, Any?>()
        top?.let { json["top"] = it }
        start?.let { json["start"] = it }
        bottom?.let { json["bottom"] = it }
        end?.let { json["end"] = it }
        return json
    }
}

/** A single outer shadow around the composer. Dimensions are in density-independent pixels and default to zero. */
@Parcelize
data class ChatComposerShadow(
    /** Shadow color, including opacity in its alpha channel. */
    @ColorInt val color: Int,
    /** Positive values move the shadow right, including in right-to-left layouts. */
    val offsetX: Int? = null,
    /** Positive values move the shadow down. */
    val offsetY: Int? = null,
    /** Negative values are clamped to zero by the renderer. */
    val blurRadius: Int? = null,
    /** Negative values shrink the shadow. */
    val spreadRadius: Int? = null,
) : Parcelable {
    internal fun toJSON(): Map<String, Any> = listOf(
        "color" to color.toHexColor(),
        "offsetX" to offsetX,
        "offsetY" to offsetY,
        "blurRadius" to blurRadius,
        "spreadRadius" to spreadRadius,
    ).mapNotNull { (key, value) -> value?.let { key to it } }.toMap()
}

/**
 * Layout overrides for the message composer (the text input and its action buttons).
 *
 * Every property is optional and overrides only its own default, so an omitted
 * `ChatComposerStyle` leaves the composer unchanged. Supplying `outerInsets` insets the composer
 * from the edges of the chat and moves the input background onto the composer itself, so the
 * inset gutter shows the chat background.
 *
 * Composer colors stay on [ChatStyleColors]: `inputBackground`, `inputBorder`,
 * `inputFocusBorder`, `inputText`, and `inputPlaceholder`.
 */
@Parcelize
data class ChatComposerStyle(
    /** Space between the edges of the chat and the composer. */
    val outerInsets: ChatComposerInsets? = null,

    /**
     * Space between the composer's edges and its content. Replaces the default padding around
     * the text input and its action buttons.
     */
    val contentInsets: ChatComposerInsets? = null,

    /** Minimum height of the composer. */
    val minimumHeight: Int? = null,

    /** Number of lines the text input grows to before it starts scrolling. */
    val maximumLines: Int? = null,

    /** Corner radius of the composer. */
    val cornerRadius: Int? = null,

    /** Width of the composer's border. Drawn in `ChatStyleColors.inputBorder`. */
    val borderWidth: Int? = null,

    /** Width and height of the send and upload buttons. */
    val actionButtonSize: Int? = null,

    /**
     * Width and height of the send and upload button glyphs. The rendered size is clamped to the
     * effective action button size. Does not resize SVGs that replace the complete send button.
     */
    val actionIconSize: Int? = null,

    /**
     * Show the upload/send separator. Defaults to true. When false, the default gap is 24
     * density-independent pixels. Use actionButtonSpacing to override the gap with or without it.
     */
    val showActionDivider: Boolean? = null,

    /** Outer shadow around the composer. Use outerInsets to leave room for it. */
    val shadow: ChatComposerShadow? = null,

    /**
     * Horizontal gap between the upload and send button edges, in density-independent pixels,
     * with the optional divider centered in the gap. Omit to keep default spacing.
     * Negative values clamp to zero.
     */
    val actionButtonSpacing: Int? = null,

    /**
     * Send button corner radius in density-independent pixels. Zero is valid. Omit to use
     * [actionButtonCornerRadius] or the default rounding. Full-button SVGs take precedence.
     */
    val sendButtonCornerRadius: Int? = null,

    /**
     * Show a disabled send-button background using inputText at 10% opacity and inputPlaceholder
     * for the glyph. Defaults to false. Full-button SVGs take precedence.
     */
    val showDisabledSendButtonBackground: Boolean? = null,

    /**
     * Corner radius of the upload and send buttons in density-independent pixels. Zero is valid.
     * [sendButtonCornerRadius] overrides this for send. Full-button send SVGs take precedence.
     */
    val actionButtonCornerRadius: Int? = null,
) : Parcelable {
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public fun toJSON(): Map<String, Any?> {
        // Match the web embed's ChatComposerStyle shape.
        val json = mutableMapOf<String, Any?>()
        outerInsets?.let { json["outerInsets"] = it.toJSON() }
        contentInsets?.let { json["contentInsets"] = it.toJSON() }
        minimumHeight?.let { json["minimumHeight"] = it }
        maximumLines?.let { json["maximumLines"] = it }
        cornerRadius?.let { json["cornerRadius"] = it }
        borderWidth?.let { json["borderWidth"] = it }
        actionButtonSize?.let { json["actionButtonSize"] = it }
        actionButtonCornerRadius?.takeIf { it >= 0 }?.let { json["actionButtonCornerRadius"] = it }
        actionIconSize?.let { json["actionIconSize"] = it }
        showActionDivider?.let { json["showActionDivider"] = it }
        shadow?.let { json["shadow"] = it.toJSON() }
        actionButtonSpacing?.let { json["actionButtonSpacing"] = it }
        sendButtonCornerRadius?.takeIf { it >= 0 }?.let { json["sendButtonCornerRadius"] = it }
        showDisabledSendButtonBackground?.let { json["showDisabledSendButtonBackground"] = it }
        return json
    }

    /**
     * The value of the `composerStyle` query parameter, or null when nothing is configured and
     * the parameter should be omitted so the embed keeps its defaults.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public fun toJSONString(): String? {
        val json = toJSON()
        if (json.isEmpty()) {
            return null
        }
        return JSONObject(json as Map<*, *>).toString()
    }
}
