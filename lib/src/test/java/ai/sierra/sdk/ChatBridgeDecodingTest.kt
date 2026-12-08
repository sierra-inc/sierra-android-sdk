// Copyright Sierra
@file:OptIn(ExperimentalNativeComposerApi::class)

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

/**
 * Decodes the payloads the chat web content sends over the mobile bridge. The fixtures match the
 * shapes `publishMobileComposerState` and `UNBOUND_COMPOSER_STATE` produce in
 * `web/sites/embed/lib/mobile-composer-state-bridge.ts`, and `SendResult` from `sierraMobile`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChatBridgeDecodingTest {
    /**
     * The posts the web bridge makes over one mobile session: the list shown (no chat bound), a new
     * Studio conversation (no upload policy until the first reply), and the reply with uploads on.
     * Unknown fields are ignored.
     */
    @Test
    fun decodesTheWebBridgePosts() {
        val images = ImageUploadPolicy(listOf("image/*"), 10_485_760)
        val posts = listOf(
            """{"type":"onComposerStateChange","state":{"canSendMessage":false,"imageUpload":null}}""" to
                ComposerState(canSendMessage = false, imageUpload = null),
            """{"type":"onComposerStateChange","state":{"canSendMessage":true,"imageUpload":null}}""" to
                ComposerState(canSendMessage = true, imageUpload = null),
            """{"type":"onComposerStateChange","state":{"canSendMessage":true,"imageUpload":{"acceptedMIMETypes":["image/*"],"maxTotalBytes":10485760},"futureField":1},"futureTopLevel":true}""" to
                ComposerState(canSendMessage = true, imageUpload = images),
        )
        for ((json, expected) in posts) {
            assertEquals(json, expected, ComposerState.fromBridgeMessage(JSONObject(json)))
        }
    }

    @Test
    fun messageWithoutViewIsIgnored() {
        assertNull(ComposerState.fromBridgeMessage(JSONObject("""{"type":"onComposerStateChange"}""")))
    }

    @Test
    fun imageUploadPolicyMatchesExactTypesAndWildcards() {
        val policy = ImageUploadPolicy(listOf("image/PNG", "image/heic", "video/*"), 1)

        assertTrue(policy.accepts("image/png"))
        assertTrue(policy.accepts("video/mp4"))
        assertFalse(policy.accepts("image/jpeg"))
        assertFalse(policy.accepts("videos/mp4"))
    }

    @Test
    fun okSendResultIsSuccess() {
        assertNull(ChatSendException.fromSendResult(JSONObject("""{"ok":true}"""), requiresResult = true))
    }

    /** Every `SendErrorCode` in `web/bots/host-message.ts` decodes to its own code, never UNKNOWN. */
    @Test
    fun everyWebSendErrorCodeDecodes() {
        val webCodes = listOf(
            "notReady", "busy", "invalidMessage", "imagesUnavailable", "unsupportedImageType",
            "imagesTooLarge", "tooManyImages", "uploadFailed", "conversationChanged",
        )
        for (code in webCodes) {
            val error = ChatSendException.fromSendResult(
                JSONObject("""{"ok":false,"error":{"code":"$code","message":"m"}}"""),
                requiresResult = true,
            )
            assertEquals(code, error?.code?.value)
        }
    }

    @Test
    fun unknownSendResultCodeIsUnknown() {
        val error = ChatSendException.fromSendResult(
            JSONObject("""{"ok":false,"error":{"code":"somethingNew","message":"New failure"}}"""),
            requiresResult = false,
        )!!

        assertEquals(ChatSendException.Code.UNKNOWN, error.code)
        assertEquals("New failure", error.message)
    }

    @Test
    fun malformedSendResultIsUnknown() {
        val error = ChatSendException.fromSendResult(JSONObject("""{"status":"sent"}"""), requiresResult = false)!!

        assertEquals(ChatSendException.Code.UNKNOWN, error.code)
    }

    /**
     * Web content from before `SendResult` resolves `sendUserMessage` with nothing. A text send
     * still went through, but that web content cannot have uploaded images.
     */
    @Test
    fun missingSendResultFailsOnlyImageSends() {
        assertNull(ChatSendException.fromSendResult(null, requiresResult = false))
        assertNull(ChatSendException.fromSendResult(JSONObject.NULL, requiresResult = false))

        val error = ChatSendException.fromSendResult(JSONObject.NULL, requiresResult = true)!!
        assertEquals(ChatSendException.Code.UNSUPPORTED_WEB_VERSION, error.code)
    }
}
