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
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A capability a caller needs from Experience Bootstrap (`POST /-/api/bootstrap`). */
@SierraInternalApi
enum class ExperienceBootstrapCapability {
    /** A short-lived direct SVP access token, which the server mints only for allowlisted agents. */
    ACCESS_TOKEN,
    // `requestedCapabilities` and `context` are strict server schemas, so servers reject keys they
    // do not know. Add `nativeVoice`, `nativeChat`, and `context.platform` (CH-2461) only after the
    // server that accepts them is live in every region.
}

/** What one bootstrap fetch produced. */
@SierraInternalApi
class ExperienceBootstrapResult(
    /** The last `ready` response, without its per-request `session` object. Callers get their own copy. */
    val response: JSONObject?,
    /** Set only when the caller requested [ExperienceBootstrapCapability.ACCESS_TOKEN] and the token is not near expiry. */
    val accessToken: String?,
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
    private val now: () -> Long = System::currentTimeMillis,
    private val executor: Executor = backgroundExecutor,
    private val callbackExecutor: Executor = mainThreadExecutor,
) {
    private sealed interface AccessTokenState {
        /** Never requested, dropped after a rejection, or minted with an unreadable expiry. */
        object Unknown : AccessTokenState

        /** The last request for a token got a `ready` response without one, as for a bot that is not allowlisted. */
        object Unavailable : AccessTokenState

        class Available(val token: String, val expiresAtMillis: Long) : AccessTokenState
    }

    private class CacheEntry(val response: JSONObject, val accessToken: AccessTokenState)

    private val lock = Any()
    // Guarded by lock.
    private val cache = HashMap<String, CacheEntry>()
    // Guarded by lock. Cache keys with a background refresh in flight.
    private val refreshingKeys = HashSet<String>()

    /**
     * Calls [callback] on the main thread. [transport] lets a caller send through its own HTTP
     * client, such as voice's app-customized OkHttp client.
     */
    fun fetch(
        config: AgentConfig,
        userIdentityToken: String?,
        capabilities: Set<ExperienceBootstrapCapability>,
        userAgent: String,
        transport: ExperienceBootstrapTransport = HttpURLConnectionBootstrapTransport,
        callback: (ExperienceBootstrapResult) -> Unit,
    ) {
        val key = cacheKey(config)
        var startRefresh = false
        val cached = synchronized(lock) {
            cachedResult(key, capabilities, requireAccessToken = true)?.also {
                startRefresh = refreshingKeys.add(key)
            }
        }
        if (cached != null) {
            log("event=cache_hit capabilities=${describe(capabilities)}")
            callbackExecutor.execute { callback(cached) }
            if (startRefresh) {
                // A cached token is still good, so the refresh does not mint another: every mint
                // counts against the server's per-IP and per-bot limits. Without one, the refresh asks
                // again, so a bot added to the allowlist gets a token on a later connection.
                val refreshCapabilities = if (cached.accessToken == null) {
                    capabilities
                } else {
                    capabilities - ExperienceBootstrapCapability.ACCESS_TOKEN
                }
                executor.execute {
                    try {
                        send(config, userIdentityToken, refreshCapabilities, userAgent, transport, key)
                    } finally {
                        synchronized(lock) { refreshingKeys.remove(key) }
                    }
                }
            }
            return
        }
        executor.execute {
            val result = send(config, userIdentityToken, capabilities, userAgent, transport, key)
            callbackExecutor.execute { callback(result) }
        }
    }

    /**
     * Drops the cached access token, for example after the SVP handshake rejected it, so no later
     * fetch hands it out again. The cached response stays.
     */
    fun invalidateAccessToken(config: AgentConfig) {
        val key = cacheKey(config)
        synchronized(lock) {
            val entry = cache[key] ?: return
            cache[key] = CacheEntry(entry.response, AccessTokenState.Unknown)
        }
    }

    /** Runs on a background thread. */
    private fun send(
        config: AgentConfig,
        userIdentityToken: String?,
        capabilities: Set<ExperienceBootstrapCapability>,
        userAgent: String,
        transport: ExperienceBootstrapTransport,
        key: String,
    ): ExperienceBootstrapResult {
        log("event=request capabilities=${describe(capabilities)}")
        val httpResponse = try {
            transport.post(
                "${config.apiHost.embedBaseURL}/-/api/bootstrap",
                requestBody(config, userIdentityToken, capabilities).toString(),
                userAgent,
            )
        } catch (e: InterruptedIOException) {
            return fallback(key, capabilities, "deadline", e)
        } catch (e: IOException) {
            return fallback(key, capabilities, "network", e)
        } catch (e: RuntimeException) {
            // An app's OkHttp interceptor can throw anything. Uncaught, it would crash the app from
            // this background thread and leave the caller without a callback.
            return fallback(key, capabilities, "error", e)
        }
        if (httpResponse.statusCode != 200) {
            return fallback(key, capabilities, "status_${httpResponse.statusCode}")
        }
        val json = try {
            httpResponse.body?.let { JSONObject(it) }
        } catch (e: JSONException) {
            null
        }
        if (json == null || json.optString("status") != "ready") {
            return fallback(key, capabilities, "not_ready")
        }
        val accessTokenJSON = json.optJSONObject("session")?.optJSONObject("accessToken")
        val token = accessTokenJSON?.optString("token")?.takeIf { it.isNotEmpty() }
        val expiresAtMillis = accessTokenJSON?.optString("expiresAt")?.let(::parseRfc3339Millis)
        val receivedState = when {
            token == null -> AccessTokenState.Unavailable
            // A token with an unreadable expiry is still good for this session; it just isn't cached.
            expiresAtMillis == null -> AccessTokenState.Unknown
            else -> AccessTokenState.Available(token, expiresAtMillis)
        }
        if (token != null && expiresAtMillis == null) {
            log("event=uncached_token reason=unreadable_expiry")
        }
        // The session is per request, so it is never cached or shared.
        json.remove("session")
        val requestedAccessToken = ExperienceBootstrapCapability.ACCESS_TOKEN in capabilities
        synchronized(lock) {
            // A response to a request without `accessToken` says nothing about the token, so keep the
            // cached state. A response to a request with it replaces the state.
            val keptToken = if (requestedAccessToken) receivedState else cache[key]?.accessToken ?: AccessTokenState.Unknown
            cache[key] = CacheEntry(json, keptToken)
        }
        val accessToken = if (requestedAccessToken) token else null
        log("event=response hasAccessToken=${accessToken != null}")
        return ExperienceBootstrapResult(JSONObject(json.toString()), accessToken, ExperienceBootstrapResult.Source.NETWORK)
    }

    private fun fallback(
        key: String,
        capabilities: Set<ExperienceBootstrapCapability>,
        reason: String,
        error: Throwable? = null,
    ): ExperienceBootstrapResult {
        val cached = synchronized(lock) { cachedResult(key, capabilities, requireAccessToken = false) }
        log("event=failure reason=$reason fallback=${if (cached == null) "app" else "cache"}", error)
        return cached ?: ExperienceBootstrapResult(null, null, ExperienceBootstrapResult.Source.NO_RESPONSE)
    }

    /**
     * Caller holds [lock]. With [requireAccessToken], a caller that requested
     * [ExperienceBootstrapCapability.ACCESS_TOKEN] gets a result only when the cache holds a token
     * that is not near expiry, or knows that bootstrap gives none for this key.
     */
    private fun cachedResult(
        key: String,
        capabilities: Set<ExperienceBootstrapCapability>,
        requireAccessToken: Boolean,
    ): ExperienceBootstrapResult? {
        val entry = cache[key] ?: return null
        var token: String? = null
        if (ExperienceBootstrapCapability.ACCESS_TOKEN in capabilities) {
            val state = entry.accessToken
            if (state is AccessTokenState.Available && state.expiresAtMillis - now() > ACCESS_TOKEN_REFRESH_MARGIN_MILLIS) {
                token = state.token
            } else if (state !is AccessTokenState.Unavailable && requireAccessToken) {
                return null
            }
        }
        return ExperienceBootstrapResult(JSONObject(entry.response.toString()), token, ExperienceBootstrapResult.Source.CACHE)
    }

    companion object {
        /** A cached access token is handed out only while more than this much time remains. */
        const val ACCESS_TOKEN_REFRESH_MARGIN_MILLIS = 60_000L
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

        internal fun requestBody(
            config: AgentConfig,
            userIdentityToken: String?,
            capabilities: Set<ExperienceBootstrapCapability>,
        ): JSONObject {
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
            val requestedCapabilities = JSONObject()
            for (capability in capabilities) {
                when (capability) {
                    ExperienceBootstrapCapability.ACCESS_TOKEN ->
                        requestedCapabilities.put("accessToken", JSONObject().put("enabled", true))
                }
            }
            if (requestedCapabilities.length() > 0) {
                body.put("requestedCapabilities", requestedCapabilities)
            }
            return body
        }

        private fun cacheKey(config: AgentConfig): String =
            "${config.apiHost.name}|${config.token}|${config.target.orEmpty()}"

        private fun describe(capabilities: Set<ExperienceBootstrapCapability>): String =
            if (ExperienceBootstrapCapability.ACCESS_TOKEN in capabilities) "accessToken" else "none"

        private fun log(fields: String, error: Throwable? = null) {
            Log.d(TAG, "platform=android $fields", error)
        }

        // The schema allows fractional seconds. Strip them: SimpleDateFormat's S field misreads more than
        // three digits, and sub-second precision doesn't matter against the refresh margin.
        private fun parseRfc3339Millis(value: String): Long? = try {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
                .parse(value.replaceFirst(FRACTIONAL_SECONDS, ""))?.time
        } catch (e: ParseException) {
            null
        }

        private val FRACTIONAL_SECONDS = Regex("""\.\d+""")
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
