// Copyright Sierra
@file:OptIn(SierraInternalApi::class)

package ai.sierra.sdk

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What one Experience Bootstrap (`POST /-/api/bootstrap`) fetch produced. */
@SierraInternalApi
class ExperienceBootstrapResult(
    /** The last `ready` response, without its per-request `session` object. Callers get their own copy. */
    val response: JSONObject?,
    val source: Source,
) {
    enum class Source {
        NETWORK,
        CACHE,
        /** Neither the network nor the cache had a response, so the caller uses its app values. */
        NO_RESPONSE,
    }
}

@SierraInternalApi
class ExperienceBootstrapHttpResponse(val statusCode: Int, val body: String?)

/**
 * Sends one bootstrap request. Runs on a background thread, must finish within
 * [ExperienceBootstrapClient.REQUEST_DEADLINE_MILLIS], and throws [InterruptedIOException] when it
 * does not.
 */
@SierraInternalApi
fun interface ExperienceBootstrapTransport {
    @Throws(IOException::class)
    fun post(url: String, body: String, userAgent: String): ExperienceBootstrapHttpResponse
}

/**
 * The one Experience Bootstrap client that voice and chat share. It caches the last `ready`
 * response per host, agent token, and release target. A fetch that the cache can satisfy completes
 * at once and refreshes the cache in the background. Otherwise it waits for the network, at most
 * [REQUEST_DEADLINE_MILLIS], and on failure falls back to the cache and then to nothing, so the
 * caller uses its app values.
 */
@SierraInternalApi
class ExperienceBootstrapClient internal constructor(
    private val executor: Executor = backgroundExecutor,
    private val callbackExecutor: Executor = mainThreadExecutor,
) {
    private val lock = Any()
    // Guarded by lock.
    private val cache = HashMap<String, JSONObject>()
    // Guarded by lock. Cache keys with a background refresh in flight.
    private val refreshingKeys = HashSet<String>()

    /**
     * Calls [callback] on the main thread. [transport] lets a caller send through its own HTTP
     * client, such as voice's app-customized OkHttp client.
     */
    fun fetch(
        config: AgentConfig,
        userIdentityToken: String?,
        userAgent: String,
        transport: ExperienceBootstrapTransport = HttpURLConnectionBootstrapTransport,
        callback: (ExperienceBootstrapResult) -> Unit,
    ) {
        val key = cacheKey(config)
        var startRefresh = false
        val cached = synchronized(lock) {
            cachedResult(key)?.also {
                startRefresh = refreshingKeys.add(key)
            }
        }
        if (cached != null) {
            log("event=cache_hit")
            callbackExecutor.execute { callback(cached) }
            if (startRefresh) {
                executor.execute {
                    try {
                        send(config, userIdentityToken, userAgent, transport, key)
                    } finally {
                        synchronized(lock) { refreshingKeys.remove(key) }
                    }
                }
            }
            return
        }
        executor.execute {
            val result = send(config, userIdentityToken, userAgent, transport, key)
            callbackExecutor.execute { callback(result) }
        }
    }

    /** Runs on a background thread. */
    private fun send(
        config: AgentConfig,
        userIdentityToken: String?,
        userAgent: String,
        transport: ExperienceBootstrapTransport,
        key: String,
    ): ExperienceBootstrapResult {
        log("event=request")
        val httpResponse = try {
            transport.post(
                "${config.apiHost.embedBaseURL}/-/api/bootstrap",
                requestBody(config, userIdentityToken).toString(),
                userAgent,
            )
        } catch (e: InterruptedIOException) {
            return fallback(key, "deadline", e)
        } catch (e: IOException) {
            return fallback(key, "network", e)
        } catch (e: RuntimeException) {
            // An app's OkHttp interceptor can throw anything. Uncaught, it would crash the app from
            // this background thread and leave the caller without a callback.
            return fallback(key, "error", e)
        }
        if (httpResponse.statusCode != 200) {
            return fallback(key, "status_${httpResponse.statusCode}")
        }
        val json = try {
            httpResponse.body?.let { JSONObject(it) }
        } catch (e: JSONException) {
            null
        }
        if (json == null || json.optString("status") != "ready") {
            return fallback(key, "not_ready")
        }
        // The session is per request, so it is never cached or shared.
        json.remove("session")
        synchronized(lock) { cache[key] = json }
        log("event=response")
        return ExperienceBootstrapResult(JSONObject(json.toString()), ExperienceBootstrapResult.Source.NETWORK)
    }

    private fun fallback(key: String, reason: String, error: Throwable? = null): ExperienceBootstrapResult {
        val cached = synchronized(lock) { cachedResult(key) }
        log("event=failure reason=$reason fallback=${if (cached == null) "app" else "cache"}", error)
        return cached ?: ExperienceBootstrapResult(null, ExperienceBootstrapResult.Source.NO_RESPONSE)
    }

    /** Caller holds [lock]. */
    private fun cachedResult(key: String): ExperienceBootstrapResult? {
        val response = cache[key] ?: return null
        return ExperienceBootstrapResult(JSONObject(response.toString()), ExperienceBootstrapResult.Source.CACHE)
    }

    companion object {
        const val REQUEST_DEADLINE_MILLIS = 3_000L
        private const val TAG = "ExperienceBootstrap"

        private val backgroundExecutor: Executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "SierraExperienceBootstrap").apply { isDaemon = true }
        }
        private val mainThreadExecutor: Executor = Handler(Looper.getMainLooper()).let { handler ->
            Executor { handler.post(it) }
        }

        // Declared after the executors, which companion initialization must set first.
        val shared = ExperienceBootstrapClient()

        // `requestedCapabilities` and `context` are strict server schemas, so servers reject keys they
        // do not know. Add `nativeVoice`, `nativeChat`, and `context.platform` (CH-2461) only after the
        // server that accepts them is live in every region.
        internal fun requestBody(config: AgentConfig, userIdentityToken: String?): JSONObject {
            val context = JSONObject()
                // The server requires a canonical lowercase UUID, which this is.
                .put("sessionId", UUID.randomUUID().toString())
                .put("isNativeMobile", true)
            if (!userIdentityToken.isNullOrEmpty()) {
                context.put("userIdentityToken", userIdentityToken)
            }
            val body = JSONObject()
                .put("agentToken", config.token)
                .put("context", context)
            if (!config.target.isNullOrEmpty()) {
                body.put("release", config.target)
            }
            return body
        }

        private fun cacheKey(config: AgentConfig): String =
            "${config.apiHost.name}|${config.token}|${config.target.orEmpty()}"

        private fun log(fields: String, error: Throwable? = null) {
            Log.d(TAG, "platform=android $fields", error)
        }
    }
}

/** The default transport, so chat-only apps need no HTTP library. */
private object HttpURLConnectionBootstrapTransport : ExperienceBootstrapTransport {
    private val deadlineScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "SierraExperienceBootstrapDeadline").apply { isDaemon = true }
    }

    override fun post(url: String, body: String, userAgent: String): ExperienceBootstrapHttpResponse {
        val connection = URL(url).openConnection() as HttpURLConnection
        // Connect and read timeouts reset as data arrives, so a scheduled disconnect enforces the total deadline.
        val deadline = deadlineScheduler.schedule(
            { connection.disconnect() },
            ExperienceBootstrapClient.REQUEST_DEADLINE_MILLIS,
            TimeUnit.MILLISECONDS,
        )
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = ExperienceBootstrapClient.REQUEST_DEADLINE_MILLIS.toInt()
            connection.readTimeout = ExperienceBootstrapClient.REQUEST_DEADLINE_MILLIS.toInt()
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("User-Agent", userAgent)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val responseBody = if (status == 200) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
            return ExperienceBootstrapHttpResponse(status, responseBody)
        } catch (e: IOException) {
            if (deadline.isDone && !deadline.isCancelled) {
                throw InterruptedIOException("Bootstrap did not finish within the deadline")
            }
            throw e
        } finally {
            deadline.cancel(false)
            connection.disconnect()
        }
    }
}
