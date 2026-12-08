// Copyright Sierra
@file:OptIn(ExperimentalNativeComposerApi::class)

package ai.sierra.sdk

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Experimental: this API may change in future releases.
 *
 * An image a host app sends with a message through [AgentChatController.sendUserMessage].
 *
 * The constructor only reads the image header, so it is cheap to call on the main thread. Images
 * cross to the chat as base64 strings, so the SDK sends photos at a chat size: an image whose
 * longest edge is over [MAX_PIXEL_SIZE] is decoded at that edge while the message is sent, off the
 * main thread, so a large photo never decodes at full resolution. JPEG, PNG, GIF, and WebP bytes
 * that fit are sent as they are. HEIC, HEIF, every other format the platform decoder can read, and
 * downscaled images other than PNG are sent as JPEG. A downscaled PNG stays PNG to keep its
 * transparency; a downscaled GIF keeps only its first frame. On Android 9 and later a decoded image
 * keeps the photo's orientation. [fileName] and [mimeType] describe the file as the agent receives
 * it.
 *
 * @param data The encoded image file, for example the bytes of a photo picker result.
 * @param fileName The name to send with the image. The extension is changed to `jpg` when the
 *   image is sent as JPEG.
 * @throws ChatSendException with code [ChatSendException.Code.UNSUPPORTED_IMAGE_TYPE] when [data]
 *   is not an image the platform decoder can read. Android 8.1 and earlier cannot read HEIC.
 */
@ExperimentalNativeComposerApi
class UserImage(data: ByteArray, fileName: String) {
    /** The file name the agent receives. Its extension is `jpg` when the image is sent as JPEG. */
    val fileName: String
    /** The MIME type the agent receives, such as `image/jpeg`. */
    val mimeType: String

    private enum class Encoding { UNCHANGED, JPEG, DOWNSCALED_JPEG, DOWNSCALED_PNG }

    private val data: ByteArray = data
    private val encoding: Encoding

    init {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val decodedType = bounds.outMimeType
        if (decodedType == null || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw ChatSendException(
                ChatSendException.Code.UNSUPPORTED_IMAGE_TYPE,
                "The data is not a readable image.",
            )
        }
        val oversized = maxOf(bounds.outWidth, bounds.outHeight) > MAX_PIXEL_SIZE
        val passthroughExtension = PASSTHROUGH_TYPES[decodedType]
        if (passthroughExtension != null && (!oversized || decodedType == PNG_MIME_TYPE)) {
            mimeType = decodedType
            this.fileName = fileName.ifEmpty { "image.$passthroughExtension" }
            encoding = if (oversized) Encoding.DOWNSCALED_PNG else Encoding.UNCHANGED
        } else {
            mimeType = JPEG_MIME_TYPE
            val baseName = fileName.substringBeforeLast('.').ifEmpty { "image" }
            this.fileName = "$baseName.jpg"
            encoding = if (oversized) Encoding.DOWNSCALED_JPEG else Encoding.JPEG
        }
    }

    /**
     * The bytes the agent receives, downscaling or converting when needed. Call off the main
     * thread.
     */
    internal fun encodedData(): ByteArray {
        if (encoding == Encoding.UNCHANGED) {
            return data
        }
        val bitmap = decodeBitmap() ?: throw ChatSendException(
            ChatSendException.Code.UNSUPPORTED_IMAGE_TYPE,
            "The image could not be decoded.",
        )
        val format = if (encoding == Encoding.DOWNSCALED_PNG) {
            Bitmap.CompressFormat.PNG
        } else {
            Bitmap.CompressFormat.JPEG
        }
        return try {
            ByteArrayOutputStream().use { output ->
                if (!bitmap.compress(format, JPEG_QUALITY, output)) {
                    throw ChatSendException(
                        ChatSendException.Code.UNSUPPORTED_IMAGE_TYPE,
                        "The image could not be encoded.",
                    )
                }
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Decodes with the longest edge at most [MAX_PIXEL_SIZE], or null when the data is unreadable. */
    private fun decodeBitmap(): Bitmap? {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // ImageDecoder applies the EXIF orientation, so a rotated HEIC photo stays upright.
                val source = ImageDecoder.createSource(ByteBuffer.wrap(data))
                return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val scale = MAX_PIXEL_SIZE.toFloat() / maxOf(info.size.width, info.size.height)
                    if (scale < 1f) {
                        decoder.setTargetSize(
                            maxOf(1, (info.size.width * scale).roundToInt()),
                            maxOf(1, (info.size.height * scale).roundToInt()),
                        )
                    }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            var sampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sampleSize * 2) >= MAX_PIXEL_SIZE) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val sampled = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: return null
            val scale = MAX_PIXEL_SIZE.toFloat() / maxOf(sampled.width, sampled.height)
            if (scale >= 1f) {
                return sampled
            }
            val scaled = Bitmap.createScaledBitmap(
                sampled,
                maxOf(1, (sampled.width * scale).roundToInt()),
                maxOf(1, (sampled.height * scale).roundToInt()),
                true,
            )
            if (scaled !== sampled) {
                sampled.recycle()
            }
            return scaled
        } catch (e: OutOfMemoryError) {
            throw ChatSendException(
                ChatSendException.Code.IMAGES_TOO_LARGE,
                "The image is too large to decode.",
            )
        } catch (e: Exception) {
            return null
        }
    }

    companion object {
        /** The longest edge, in pixels, of an image the agent receives. */
        const val MAX_PIXEL_SIZE = 2048

        private const val JPEG_MIME_TYPE = "image/jpeg"
        private const val PNG_MIME_TYPE = "image/png"
        private const val JPEG_QUALITY = 90

        /** Formats whose bytes are sent unchanged, with the extension used for an unnamed file. */
        private val PASSTHROUGH_TYPES = mapOf(
            JPEG_MIME_TYPE to "jpg",
            PNG_MIME_TYPE to "png",
            "image/gif" to "gif",
            "image/webp" to "webp",
        )

        /**
         * Encodes [images] as the JSON array `sierraMobile.sendUserMessage` takes, checking the
         * total size against [maxTotalBytes], when known, before base64. Stops converting as soon as
         * the running total passes the limit. Does file work, so call off the main thread.
         */
        internal fun encodeForBridge(images: List<UserImage>, maxTotalBytes: Int?): String {
            val files = mutableListOf<Pair<UserImage, ByteArray>>()
            var totalBytes = 0L
            for (image in images) {
                val bytes = image.encodedData()
                totalBytes += bytes.size
                if (maxTotalBytes != null && totalBytes > maxTotalBytes) {
                    throw ChatSendException(
                        ChatSendException.Code.IMAGES_TOO_LARGE,
                        "The images exceed the $maxTotalBytes bytes the chat accepts per message.",
                    )
                }
                files += image to bytes
            }
            return JSONArray().apply {
                files.forEach { (image, bytes) ->
                    put(
                        JSONObject()
                            .put("name", image.fileName)
                            .put("mimeType", image.mimeType)
                            .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)),
                    )
                }
            }.toString()
        }
    }
}
