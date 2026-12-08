// Copyright Sierra

package ai.sierra.sdk

import org.json.JSONObject

/**
 * Experimental: this API may change in future releases.
 *
 * Why [AgentChatController.sendUserMessage] could not send a message. [message] is a developer
 * description; the app should show its own user-visible text.
 */
@ExperimentalNativeComposerApi
class ChatSendException(
    val code: Code,
    override val message: String,
) : Exception(message) {
    /** The reason a message was not sent. [value] is the code on the chat bridge. */
    enum class Code(val value: String) {
        /**
         * The chat cannot accept a message yet or anymore: it is still loading, the conversation
         * has ended, no chat is shown (for example the conversation list replaced it), or the chat
         * page cannot be reached. Wait for
         * [ConversationEventListener.onCanSendMessageChange] to report true before you send again.
         */
        NOT_READY("notReady"),
        /**
         * The chat already holds one message to send after the current agent turn, or another send
         * is in progress. Retry after the turn ends.
         */
        BUSY("busy"),
        /**
         * The text or attachments were rejected, for example an empty message with no attachments
         * or text over the chat's character limit.
         */
        INVALID_MESSAGE("invalidMessage"),
        /** The agent does not accept image uploads. */
        IMAGES_UNAVAILABLE("imagesUnavailable"),
        /**
         * An image is not a readable image, or its type is not in
         * [ImageUploadPolicy.acceptedMIMETypes].
         */
        UNSUPPORTED_IMAGE_TYPE("unsupportedImageType"),
        /** The images together exceed [ImageUploadPolicy.maxTotalBytes]. */
        IMAGES_TOO_LARGE("imagesTooLarge"),
        /** The message has more images than the agent accepts in one message. */
        TOO_MANY_IMAGES("tooManyImages"),
        /** An image upload failed. The message was not sent. */
        UPLOAD_FAILED("uploadFailed"),
        /** The conversation changed while images were uploading. The message was not sent. */
        CONVERSATION_CHANGED("conversationChanged"),
        /**
         * The chat web content predates this SDK feature. Text and custom attachments still send;
         * images do not.
         */
        UNSUPPORTED_WEB_VERSION("unsupportedWebVersion"),
        /** The chat returned a failure this SDK version does not know. */
        UNKNOWN("unknown"),
    }

    internal companion object {
        const val UNSUPPORTED_WEB_VERSION_MESSAGE =
            "The chat web content does not support image uploads from the app."

        /**
         * Decodes the `SendResult` value that `sierraMobile.sendUserMessage` resolves with into the
         * failure it reports, or null on success. A null result comes from chat web content that
         * predates `SendResult`; it is success for a text or custom-attachment send and
         * [Code.UNSUPPORTED_WEB_VERSION] when [requiresResult] is set, because that web content
         * cannot have uploaded images.
         */
        fun fromSendResult(value: Any?, requiresResult: Boolean): ChatSendException? {
            if (value == null || value == JSONObject.NULL) {
                return if (requiresResult) {
                    ChatSendException(Code.UNSUPPORTED_WEB_VERSION, UNSUPPORTED_WEB_VERSION_MESSAGE)
                } else {
                    null
                }
            }
            val result = value as? JSONObject
            val ok = result?.opt("ok") as? Boolean
            if (result == null || ok == null) {
                return ChatSendException(Code.UNKNOWN, "The chat returned an unexpected send result.")
            }
            if (ok) {
                return null
            }
            val error = result.optJSONObject("error")
            val wireCode = error?.opt("code") as? String
            return ChatSendException(
                code = Code.entries.firstOrNull { it.value == wireCode } ?: Code.UNKNOWN,
                message = error?.opt("message") as? String ?: "The message could not be sent.",
            )
        }
    }
}
