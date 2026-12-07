// Copyright Sierra
@file:OptIn(SierraInternalApi::class)

package ai.sierra.sdk

import android.content.Context
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal const val VOICE_TAG = "AgentVoiceController"

internal object AppContextHolder {
    lateinit var applicationContext: Context
}

internal fun jsonObjectToMap(obj: JSONObject): Map<String, Any?> {
    val map = mutableMapOf<String, Any?>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val value = obj.opt(key)
        map[key] = when (value) {
            is JSONObject -> jsonObjectToMap(value)
            is JSONArray -> jsonArrayToList(value)
            JSONObject.NULL -> null
            else -> value
        }
    }
    return map
}

internal fun jsonArrayToList(arr: JSONArray): List<Any?> {
    val out = mutableListOf<Any?>()
    for (i in 0 until arr.length()) {
        val value = arr.opt(i)
        out.add(
            when (value) {
                is JSONObject -> jsonObjectToMap(value)
                is JSONArray -> jsonArrayToList(value)
                JSONObject.NULL -> null
                else -> value
            }
        )
    }
    return out
}

internal fun buildVoiceOkHttpClient(
    customize: ((OkHttpClient.Builder) -> Unit)? = null,
): OkHttpClient {
    // A missed pong fails the socket, which triggers the session's reconnect. Set before
    // [customize] so the host can override it.
    val builder = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
    customize?.invoke(builder)
    return builder.build()
}

/** Sends bootstrap through voice's OkHttp client, capped at the bootstrap deadline. */
internal class OkHttpBootstrapTransport(client: OkHttpClient) : ExperienceBootstrapTransport {
    private val client = client.newBuilder()
        .callTimeout(ExperienceBootstrapClient.REQUEST_DEADLINE_MILLIS, TimeUnit.MILLISECONDS)
        .build()

    override fun post(url: String, body: String, userAgent: String): ExperienceBootstrapHttpResponse {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return client.newCall(request).execute().use { response ->
            ExperienceBootstrapHttpResponse(response.code, if (response.isSuccessful) response.body?.string() else null)
        }
    }
}

internal fun generateVoiceUserAgent(context: Context, isWebView: Boolean = false): String {
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    val appVersion = packageInfo.versionName ?: "0"
    val appName = context.packageName
    val androidVersion = Build.VERSION.RELEASE
    val model = Build.MODEL
    val suffix = if (isWebView) " WebView" else ""
    return "Sierra-Android-SDK ($appName/$appVersion $model/$androidVersion)$suffix"
}

internal val AgentConfig.conversationRendererURL: String
    get() = "${apiHost.embedBaseURL}/agent/${token}/mobile-renderer"

internal val AgentAPIHost.voiceBaseURL: String
    get() = when (this) {
        AgentAPIHost.LOCAL -> "https://sierra.codes:8084"
        else -> apiBaseURL
    }
