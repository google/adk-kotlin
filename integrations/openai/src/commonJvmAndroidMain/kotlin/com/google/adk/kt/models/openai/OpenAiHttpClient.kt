/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.adk.kt.models.openai

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.models.TrackingHeaders
import com.google.adk.kt.types.HttpOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import io.ktor.utils.io.readUTF8Line
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.TreeMap
import java.util.concurrent.Executors
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Dispatcher

private const val DEFAULT_BASE_URL = "https://api.openai.com/v1"

/** The terminal marker of an OpenAI-style SSE stream. */
private const val DONE_SENTINEL = "[DONE]"

/** Bounds a request that never gets a response, while leaving room for slow reasoning models. */
private val REQUEST_TIMEOUT = 10.minutes

/** Ends a stream that sends no data for this long, as the OpenAI Python SDK's read timeout does. */
private val STREAM_READ_TIMEOUT = 10.minutes

/** Retries after the first attempt, as in the OpenAI SDKs. */
private const val MAX_RETRIES = 2

/**
 * Lenient serializer for OpenAI wire formats: unknown fields are ignored so new server fields do
 * not break decoding, and null/default fields are omitted from request bodies.
 */
internal val openAiJson = Json {
  ignoreUnknownKeys = true
  // `encodeDefaults` is false by default; `explicitNulls = false` omits null properties too.
  explicitNulls = false
  isLenient = true
}

/** An error payload returned in an OpenAI response body or standalone SSE error event. */
@Serializable internal data class OpenAiError(val type: String? = null, val code: String? = null)

/** One client for every model, so they share its connection pool and threads, as ADK Java does. */
private val sharedHttpClient: HttpClient by lazy {
  HttpClient(OkHttp) {
    engine {
      config {
        // OkHttp's own dispatcher keeps the JVM alive for a minute and caps calls at 5 per host.
        dispatcher(
          Dispatcher(Executors.newCachedThreadPool(::daemonThread)).apply {
            maxRequests = Int.MAX_VALUE
            maxRequestsPerHost = Int.MAX_VALUE
          }
        )
        // OkHttp's 10-second socket timeouts would end long generations; `timeout` bounds calls.
        connectTimeout(java.time.Duration.ZERO)
        readTimeout(java.time.Duration.ZERO)
        writeTimeout(java.time.Duration.ZERO)
      }
    }
    install(HttpTimeout)
  }
}

/** Creates a named daemon thread for the shared OkHttp dispatcher; internal for testing. */
internal fun daemonThread(task: Runnable): Thread =
  Thread(task, "ADK OpenAI").apply { isDaemon = true }

/**
 * [apiKey], or `OPENAI_API_KEY` when [httpOptions] sets no base URL, so that key never goes to a
 * base URL the caller sets. Fails with no key unless a non-blank base URL is set, as the OpenAI
 * SDKs do for OpenAI's own endpoint; other servers, such as a local one, may need none.
 */
internal fun apiKeyOrDefault(
  apiKey: String?,
  httpOptions: HttpOptions?,
  caller: String,
  env: (String) -> String? = System::getenv,
): String? {
  val key =
    apiKey?.ifBlank { null }
      ?: env("OPENAI_API_KEY")?.ifBlank { null }?.takeIf { httpOptions?.baseUrl == null }
  require(key != null || !withEnvBaseUrl(httpOptions, env)?.baseUrl.isNullOrBlank()) {
    "$caller found no OpenAI API key: pass apiKey, or set OPENAI_API_KEY and no baseUrl."
  }
  return key
}

/**
 * [httpOptions] with the base URL from `OPENAI_BASE_URL` when it sets none, as the OpenAI SDKs do.
 */
internal fun withEnvBaseUrl(
  httpOptions: HttpOptions?,
  env: (String) -> String? = System::getenv,
): HttpOptions? {
  if (httpOptions?.baseUrl != null) return httpOptions
  val baseUrl = env("OPENAI_BASE_URL")?.ifBlank { null } ?: return httpOptions
  return (httpOptions ?: HttpOptions()).copy(baseUrl = baseUrl)
}

/** The bearer `Authorization` header for [key], or none without a key. */
internal fun bearerAuth(key: String?): Map<String, String> =
  key?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()

/** Mitigation advice prepended to HTTP 429 rate-limit exceptions. */
internal fun rateLimitAdvice(apiLabel: String): String =
  "You have exceeded the $apiLabel API rate limit. Reduce the request rate or " +
    "check your provider's quota."

/**
 * Shared Ktor/OkHttp JSON POST and SSE transport for OpenAI endpoints. Cancelling the caller closes
 * the HTTP exchange. [headersProvider] runs before each attempt so expiring tokens can refresh.
 */
internal class OpenAiHttpClient(
  path: String,
  private val apiLabel: String,
  private val headersProvider: () -> Map<String, String>,
  httpOptions: HttpOptions? = null,
  retryDelay: ((retry: Int, retryAfter: Duration?) -> Duration)? = null,
  streamReadTimeout: Duration? = null,
  sendTrackingHeaders: Boolean? = null,
  sendRuntimeTag: Boolean? = null,
  env: ((String) -> String?)? = null,
  private val newException: (message: String, statusCode: Int?) -> RuntimeException,
) {

  private val endpoint: String
  private val fixedHeaders = httpOptions?.headers.orEmpty()
  // Zero means no timeout, as in ADK Java, and so does infinite.
  private val timeout =
    (httpOptions?.timeout ?: REQUEST_TIMEOUT).takeIf { it.isPositive() && it.isFinite() }
  private val retryDelay = retryDelay ?: ::defaultRetryDelay
  private val streamReadTimeout = streamReadTimeout ?: STREAM_READ_TIMEOUT
  private val sendTrackingHeaders: Boolean
  private val sendRuntimeTag: Boolean
  private val env = env ?: System::getenv

  init {
    require(httpOptions?.apiVersion == null) {
      "$apiLabel does not use HttpOptions.apiVersion; put the version in baseUrl."
    }
    require(httpOptions?.timeout?.isNegative() != true) {
      "HttpOptions.timeout must not be negative."
    }
    val baseUrl = httpOptions?.baseUrl ?: DEFAULT_BASE_URL
    endpoint = "${baseUrl.trimEnd('/')}/${path.trimStart('/')}"
    this.sendTrackingHeaders = sendTrackingHeaders ?: sendsTrackingHeaders(baseUrl)
    this.sendRuntimeTag = sendRuntimeTag ?: sendsRuntimeTag(baseUrl)
  }

  /** Sends a JSON POST request with retries and returns the response body text. */
  suspend fun post(requestBody: String): String =
    withRetries(requestBody) { httpRequest ->
      // Bounds the whole attempt and closes it, so a retry does not leave it running.
      timeout?.let { limit ->
        // Ktor rejects zero, which a sub-millisecond timeout would round to.
        val millis = limit.inWholeMilliseconds.coerceAtLeast(1)
        httpRequest.timeout {
          requestTimeoutMillis = millis
          // Also bounds each read so a stalled body ends even if cancelling does not close it.
          socketTimeoutMillis = millis
        }
      }
      sharedHttpClient.prepareRequest(httpRequest).execute { response ->
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
          throw statusException(response.status.value, response.headers, text)
        }
        text
      }
    }

  /**
   * Sends a streaming JSON POST request and emits non-empty SSE `data:` payloads up to `[DONE]`;
   * retries stop once the first payload arrives.
   */
  fun postStream(requestBody: String): Flow<String> =
    flow {
        // Once an event has arrived, a retry would repeat output the caller has already seen.
        var started = false
        withRetries(requestBody, canRetry = { !started }) { httpRequest ->
          // Ends a stalled stream; never below `timeout`, since it also applies to the headers.
          timeout?.let { limit ->
            val readLimit = maxOf(limit, streamReadTimeout)
            httpRequest.timeout { socketTimeoutMillis = readLimit.inWholeMilliseconds }
          }
          serverSentData(httpRequest).collect {
            started = true
            emit(it)
          }
        }
      }
      .takeWhile { it != DONE_SENTINEL }

  /**
   * Decodes a response payload. A malformed one fails with only its [kind], since the decoder's own
   * message can embed the body, which must never surface in an error.
   */
  @Suppress("UnusedException") // Chaining the cause would leak the body.
  fun <T> decode(payload: String, kind: String, parse: (String) -> T): T =
    try {
      parse(payload)
    } catch (e: SerializationException) {
      throw newException("$apiLabel API error: malformed $kind", null)
    }

  /**
   * Runs [attempt] on [requestBody], built afresh each time, retrying a connection failure or a
   * retryable status as the OpenAI SDKs do, unless [canRetry] says the attempt has made progress.
   */
  private suspend fun <T> withRetries(
    requestBody: String,
    canRetry: () -> Boolean = { true },
    attempt: suspend (HttpRequestBuilder) -> T,
  ): T {
    var retries = 0
    while (true) {
      // Outside the try, so a failing headers provider is not taken for a connection failure.
      val httpRequest = buildRequest(requestBody)
      try {
        return attempt(httpRequest)
      } catch (e: StatusException) {
        if (!e.retryable || retries == MAX_RETRIES || !canRetry()) throw e.error
        delay(retryDelay(retries++, e.retryAfter))
      } catch (e: IOException) {
        if (retries == MAX_RETRIES || !canRetry()) throw e
        delay(retryDelay(retries++, null))
      }
    }
  }

  /**
   * Streams the `data:` payloads of a server-sent-events response. The headers timer covers only
   * the wait for the headers, since Ktor's request timeout would end a long stream.
   */
  private fun serverSentData(request: HttpRequestBuilder): Flow<String> = flow {
    // A local, so the timer coroutine does not capture `this`, which is not thread-safe.
    val url = endpoint
    coroutineScope {
      val headersTimer = timeout?.let {
        launch {
          delay(it)
          throw HttpRequestTimeoutException(url, it.inWholeMilliseconds)
        }
      }
      sharedHttpClient.prepareRequest(request).execute { response ->
        headersTimer?.cancel()
        if (!response.status.isSuccess()) {
          // The error body names the provider's error type.
          throw statusException(response.status.value, response.headers, response.bodyAsText())
        }
        val body = response.bodyAsChannel()
        while (true) {
          // Ends a line at CR, LF, or CRLF as SSE requires; deprecated in Ktor 3 for `readLine`.
          @Suppress("DEPRECATION") val line = body.readUTF8Line()?.trim() ?: break
          if (!line.startsWith("data:")) continue
          val payload = line.removePrefix("data:").trim()
          if (payload.isNotEmpty()) emit(payload)
        }
      }
    }
  }

  private fun statusException(status: Int, headers: Headers, body: String): StatusException {
    val message = "$apiLabel API error: HTTP $status" + errorType(body)?.let { " ($it)" }.orEmpty()
    return StatusException(status, headers, newException(message, status))
  }

  private suspend fun buildRequest(requestBody: String): HttpRequestBuilder {
    // The provider may block, for example to refresh a token.
    val provided = runInterruptible(Dispatchers.IO) { headersProvider() }
    return HttpRequestBuilder().apply {
      method = HttpMethod.Post
      url(endpoint)
      for ((name, value) in
        requestHeaders(
          provided,
          fixedHeaders,
          tracked = sendTrackingHeaders,
          env = env,
          includeRuntimeTag = sendRuntimeTag,
        )) {
        headers[name] = value
      }
      setBody(TextContent(requestBody, ContentType.Application.Json))
    }
  }
}

/**
 * Builds the headers for a single request. [fixed] headers replace [provided] headers
 * case-insensitively, and when [tracked] is true, ADK's tracking headers are merged in via
 * [TrackingHeaders.mergeInto], which reads the environment through [env] and adds the runtime
 * suffix only when [includeRuntimeTag] is true.
 */
@OptIn(FrameworkInternalApi::class)
internal fun requestHeaders(
  provided: Map<String, String>,
  fixed: Map<String, String>,
  tracked: Boolean,
  env: (String) -> String?,
  includeRuntimeTag: Boolean,
): Map<String, String> {
  val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
  headers.putAll(provided)
  headers.putAll(fixed)
  return if (tracked) TrackingHeaders.mergeInto(headers, env, includeRuntimeTag) else headers
}

/**
 * Returns whether requests to [url] carry usage-tracking headers. Only Google APIs, such as Vertex
 * AI, receive them, matching the Claude backend.
 */
internal fun sendsTrackingHeaders(url: String): Boolean =
  URI.create(url).host?.lowercase()?.endsWith(".googleapis.com") == true

/**
 * Returns whether the tracking tag of requests to [url] names the hosting runtime: only for an
 * https `*.googleapis.com` URL. A user info or backslash in the authority is rejected, because HTTP
 * clients disagree on which host such a URL names.
 */
internal fun sendsRuntimeTag(url: String): Boolean {
  val authority = RAW_HTTPS_AUTHORITY.find(url)?.groupValues?.get(1) ?: return false
  if ('@' in authority || '\\' in authority) return false
  return authority.substringBefore(':').lowercase().endsWith(".googleapis.com")
}

/** The authority of an https URL as written: up to the path, query, or fragment. */
private val RAW_HTTPS_AUTHORITY = Regex("^(?i)https://([^/?#]*)")

/**
 * A response with an error status, carrying the [error] to throw and what decides a retry; it never
 * leaves the client.
 */
private class StatusException(status: Int, headers: Headers, val error: RuntimeException) :
  Exception() {
  // As in the OpenAI SDKs, the server's `x-should-retry` hint wins over the status.
  val retryable =
    when (headers["x-should-retry"]) {
      "true" -> true
      "false" -> false
      else -> status == 408 || status == 409 || status == 429 || status >= 500
    }
  val retryAfter = retryAfter(headers)
}

/**
 * The provider's error type, code or status from an error body, never its message, which can hold
 * user content.
 */
private fun errorType(body: String): String? {
  val root = runCatching { openAiJson.parseToJsonElement(body) }.getOrNull()
  // Google APIs, such as Vertex AI, wrap the error in an array and name it by `status`.
  val wrapper = (root as? JsonArray)?.firstOrNull() ?: root
  val error = (wrapper as? JsonObject)?.get("error") as? JsonObject ?: return null
  return listOf("type", "code", "status").firstNotNullOfOrNull { key ->
    (error[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
  }
}

/**
 * The wait a server asks for in `retry-after-ms`, or in `retry-after` as seconds or an HTTP date.
 */
internal fun retryAfter(headers: Headers, now: Instant = Instant.now()): Duration? {
  headers["retry-after-ms"]?.toNumberOrNull()?.let {
    return it.milliseconds
  }
  val value = headers["retry-after"] ?: return null
  value.toNumberOrNull()?.let {
    return it.seconds
  }
  return runCatching {
      java.time.Duration.between(
          now,
          ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME),
        )
        .toKotlinDuration()
    }
    .getOrNull()
}

// `toDoubleOrNull` accepts "NaN", which no `Duration` can hold.
private fun String.toNumberOrNull(): Double? = toDoubleOrNull()?.takeUnless { it.isNaN() }

/**
 * The delay before retry [retry], counted from 0, as in the OpenAI SDKs: a server's [retryAfter] up
 * to a minute, else a jittered exponential backoff from half a second to eight seconds.
 */
internal fun defaultRetryDelay(retry: Int, retryAfter: Duration?): Duration {
  if (retryAfter != null && retryAfter.isPositive() && retryAfter <= 60.seconds) return retryAfter
  val backoff = (0.5.seconds * 2.0.pow(retry)).coerceAtMost(8.seconds)
  return backoff * (1 - 0.25 * Random.nextDouble())
}
