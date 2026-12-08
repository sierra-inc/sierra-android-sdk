// Copyright Sierra
@file:OptIn(ExperimentalNativeComposerApi::class)

package ai.sierra.sdk

import org.json.JSONObject
import java.util.Locale

internal data class ComposerState(
    val canSendMessage: Boolean,
    val imageUpload: ImageUploadPolicy?,
) {
    companion object {
        fun fromBridgeMessage(message: JSONObject): ComposerState? {
            val state = message.optJSONObject("state") ?: return null
            val imageUpload = state.optJSONObject("imageUpload")?.let { policy ->
                val types = policy.optJSONArray("acceptedMIMETypes") ?: return@let null
                val maxTotalBytes = policy.opt("maxTotalBytes") as? Number ?: return@let null
                ImageUploadPolicy(
                    acceptedMIMETypes = (0 until types.length()).mapNotNull { types.opt(it) as? String },
                    maxTotalBytes = maxTotalBytes.toInt(),
                )
            }
            return ComposerState(
                canSendMessage = state.opt("canSendMessage") as? Boolean ?: false,
                imageUpload = imageUpload,
            )
        }
    }
}

/**
 * Experimental: this API may change in future releases.
 *
 * The image uploads a chat accepts with a single message.
 */
@ExperimentalNativeComposerApi
data class ImageUploadPolicy(
    /** Accepted MIME types or patterns such as `image/jpeg` and `image/` followed by `*`. */
    val acceptedMIMETypes: List<String>,
    /** The maximum total size, in bytes, of all image files sent with one message. */
    val maxTotalBytes: Int,
) {
    /** Whether [mimeType] matches one of [acceptedMIMETypes]. */
    fun accepts(mimeType: String): Boolean {
        val candidate = mimeType.lowercase(Locale.ROOT)
        return acceptedMIMETypes.any { rawPattern ->
            val pattern = rawPattern.lowercase(Locale.ROOT)
            if (pattern.endsWith("/*")) {
                candidate.startsWith(pattern.dropLast(1))
            } else {
                candidate == pattern
            }
        }
    }
}
