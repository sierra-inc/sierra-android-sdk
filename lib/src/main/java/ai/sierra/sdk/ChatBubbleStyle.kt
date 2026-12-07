// Copyright Sierra

package ai.sierra.sdk

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** Bubble geometry overrides. Omitted fields preserve existing appearance. Ignored with hosted chat CSS. */
@Parcelize
data class ChatBubbleStyle(
    /** Nonnegative radius in density-independent pixels; zero is valid. Does not hide tails. */
    val cornerRadius: Double? = null,
    /** Nonnegative sender-side bottom radius in density-independent pixels, mirrored in RTL.
     * Overrides cornerRadius and hides tails, including at zero. */
    val tailCornerRadius: Double? = null,
    /** Positive finite absolute maximum in density-independent pixels, with no default cap.
     * Short bubbles remain content-sized. */
    val maxWidth: Double? = null,
    /** Positive percentage of transcript content width, capped at 100. The smaller width limit applies;
     * available space for avatars and controls may further constrain width. */
    val maxWidthPercent: Double? = null,
) : Parcelable {
    internal fun toJSON(): Map<String, Double> {
        val json = mutableMapOf<String, Double>()
        cornerRadius?.takeIf { it.isFinite() && it >= 0 }?.let { json["cornerRadius"] = it }
        tailCornerRadius?.takeIf { it.isFinite() && it >= 0 }?.let { json["tailCornerRadius"] = it }
        maxWidth?.takeIf { it.isFinite() && it > 0 }?.let { json["maxWidth"] = it }
        maxWidthPercent?.takeIf { it.isFinite() && it > 0 }?.let { json["maxWidthPercent"] = minOf(it, 100.0) }
        return json
    }
}
