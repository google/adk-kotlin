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

@file:OptIn(ExperimentalClassifierApi::class)

package com.google.adk.kt.classifiers

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.platform.getEnv
import com.google.adk.kt.types.HttpOptions
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/**
 * [Classifier] backed by the Gemini Decisions API v2 over direct HTTPS requests.
 *
 * Supports both the Gemini Developer API (using an API key or environment configuration) and Vertex
 * AI (using [VertexCredentials] or Application Default Credentials).
 *
 * @property model The Gemini Decisions model identifier.
 * @property vertexCredentials Optional Vertex AI authentication and routing configuration.
 * @property httpOptions Optional HTTP endpoint, version, header, and timeout overrides.
 */
@ExperimentalClassifierApi
class GeminiDecisionsClassifier
private constructor(
  val model: String,
  private val vertexAi: Boolean?,
  private val explicitApiKey: String?,
  val vertexCredentials: VertexCredentials?,
  val httpOptions: HttpOptions?,
  private val transport: DecisionsTransport,
  private val authProvider: VertexAuthProvider,
  private val env: (String) -> String?,
) : Classifier {

  private val normalizedBaseUrl: String?

  init {
    require(model.isNotBlank()) { "GeminiDecisionsClassifier model must not be blank." }
    require(!(vertexAi == true && explicitApiKey != null)) {
      "Cannot specify an API key when Vertex AI mode is enabled."
    }
    require(!(vertexAi == false && vertexCredentials != null)) {
      "Cannot specify vertexCredentials when Vertex AI mode is disabled."
    }
    require(!(explicitApiKey != null && vertexCredentials != null)) {
      "Cannot specify both apiKey and vertexCredentials."
    }
    vertexCredentials?.project?.let(::validateProject)
    vertexCredentials?.location?.let(::validateLocation)
    httpOptions?.apiVersion?.let(::validateApiVersion)
    normalizedBaseUrl = httpOptions?.baseUrl?.let(::validateAndNormalizeBaseUrl)
    httpOptions?.headers?.let(::validateHeaders)
    httpOptions?.timeout?.let { require(!it.isNegative()) { "HTTP timeout must not be negative." } }
  }

  /**
   * Creates a classifier targeting the Gemini Developer API when [apiKey] is non-blank, or
   * auto-detecting the backend from environment variables when [apiKey] is `null` or blank.
   */
  @JvmOverloads
  constructor(
    model: String = DEFAULT_MODEL,
    apiKey: String? = null,
    httpOptions: HttpOptions? = null,
  ) : this(
    model = model,
    vertexAi = if (normalizeOptional(apiKey) != null) false else null,
    explicitApiKey = normalizeOptional(apiKey),
    vertexCredentials = null,
    httpOptions = httpOptions,
    transport = defaultDecisionsTransport(),
    authProvider = defaultVertexAuthProvider(),
    env = ::getEnv,
  )

  /** Creates a classifier targeting Vertex AI with [vertexCredentials]. */
  @JvmOverloads
  constructor(
    model: String = DEFAULT_MODEL,
    vertexCredentials: VertexCredentials,
    httpOptions: HttpOptions? = null,
  ) : this(
    model = model,
    vertexAi = true,
    explicitApiKey = null,
    vertexCredentials = vertexCredentials,
    httpOptions = httpOptions,
    transport = defaultDecisionsTransport(),
    authProvider = defaultVertexAuthProvider(),
    env = ::getEnv,
  )

  override val name: String
    get() = model

  override suspend fun classify(request: ClassifierRequest): ClassifierResponse {
    val requestBody = encodeDecisionsRequest(model, request)
    val useVertexAi = resolveUseVertexAi()
    val effectiveTimeout = resolveEffectiveTimeout()
    val response =
      if (effectiveTimeout != null) {
        try {
          withTimeout(effectiveTimeout) {
            executeRequest(useVertexAi, requestBody, effectiveTimeout)
          }
        } catch (e: TimeoutCancellationException) {
          currentCoroutineContext().ensureActive()
          throw GeminiDecisionsException(
            "Gemini Decisions API request timed out after $effectiveTimeout.",
            cause = e,
          )
        }
      } else {
        executeRequest(useVertexAi, requestBody, timeout = null)
      }
    return decodeDecisionsResponse(
      statusCode = response.statusCode,
      body = response.body,
      request = request,
      headers = response.headers,
    )
  }

  override fun toString(): String = "GeminiDecisionsClassifier(model='$model')"

  private suspend fun executeRequest(
    useVertexAi: Boolean,
    requestBody: String,
    timeout: Duration?,
  ): DecisionsHttpResponse {
    if (!useVertexAi) {
      val apiKey = resolveApiKey()
      require(!apiKey.isNullOrBlank()) {
        "Gemini Developer API requires an API key via apiKey, GOOGLE_API_KEY, or GEMINI_API_KEY."
      }
      require(isValidHeaderValue(apiKey)) { "API key contains illegal control characters." }
      val baseUrl = normalizedBaseUrl ?: GEMINI_DEFAULT_BASE_URL
      val apiVersion = httpOptions?.apiVersion ?: GEMINI_DEFAULT_API_VERSION
      val url = "$baseUrl/$apiVersion/decisions"
      val headers =
        buildDecisionsHeaders(
          callerHeaders = httpOptions?.headers,
          authHeaders = mapOf("x-goog-api-key" to apiKey),
          baseUrl = baseUrl,
          env = env,
        )
      return transport.post(url = url, headers = headers, body = requestBody, timeout = timeout)
    }

    val location =
      vertexCredentials?.location
        ?: envTrimmed("GOOGLE_CLOUD_LOCATION")?.let(::validateLocation)
        ?: VERTEX_DEFAULT_LOCATION
    val baseUrl = normalizedBaseUrl ?: defaultVertexBaseUrl(location)
    if (vertexCredentials?.credentials == null) {
      require(isGoogleApiBaseUrl(baseUrl)) {
        "Application Default Credentials require a Google API HTTPS endpoint (*.googleapis.com)."
      }
    }
    val explicitOrEnvProject =
      vertexCredentials?.project ?: envTrimmed("GOOGLE_CLOUD_PROJECT")?.let(::validateProject)
    val token = authProvider.acquireToken(vertexCredentials?.credentials)
    if (
      !isValidHeaderValue(token.accessToken) ||
        (token.quotaProjectId != null && !isValidHeaderValue(token.quotaProjectId))
    ) {
      throw GeminiDecisionsException("Vertex AI credentials produced invalid header characters.")
    }
    val project =
      explicitOrEnvProject
        ?: (token.projectId ?: token.quotaProjectId)?.let(::validateProject)
        ?: throw IllegalArgumentException(
          "Vertex AI requires a project ID via VertexCredentials, GOOGLE_CLOUD_PROJECT, or " +
            "credentials."
        )
    val apiVersion = httpOptions?.apiVersion ?: VERTEX_DEFAULT_API_VERSION
    val url = "$baseUrl/$apiVersion/projects/$project/locations/$location/decisions"
    val authHeaders = buildMap {
      put("Authorization", "Bearer ${token.accessToken}")
      token.quotaProjectId?.takeIf { it.isNotBlank() }?.let { put("x-goog-user-project", it) }
    }
    val headers =
      buildDecisionsHeaders(
        callerHeaders = httpOptions?.headers,
        authHeaders = authHeaders,
        baseUrl = baseUrl,
        env = env,
      )
    return transport.post(url = url, headers = headers, body = requestBody, timeout = timeout)
  }

  private fun resolveUseVertexAi(): Boolean {
    if (vertexAi != null) return vertexAi
    val apiKey = resolveApiKey()
    if (apiKey != null) return false
    val enterprise =
      envTrimmed("GOOGLE_GENAI_USE_ENTERPRISE") ?: envTrimmed("GOOGLE_GENAI_USE_VERTEXAI")
    return enterprise != null && (enterprise == "1" || enterprise.equals("true", ignoreCase = true))
  }

  private fun resolveApiKey(): String? =
    explicitApiKey ?: envTrimmed("GOOGLE_API_KEY") ?: envTrimmed("GEMINI_API_KEY")

  private fun resolveEffectiveTimeout(): Duration? {
    val configured = httpOptions?.timeout ?: return DEFAULT_TIMEOUT
    if (configured == Duration.ZERO || !configured.isFinite()) return null
    return configured
  }

  private fun envTrimmed(name: String): String? = normalizeOptional(env(name))

  /** Fluent builder for [GeminiDecisionsClassifier]. */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis")
  class Builder {
    private var model: String = DEFAULT_MODEL
    private var vertexAi: Boolean? = null
    private var apiKey: String? = null
    private var vertexCredentials: VertexCredentials? = null
    private var httpOptions: HttpOptions? = null

    fun model(model: String): Builder = apply { this.model = model }

    fun vertexAi(vertexAi: Boolean?): Builder = apply { this.vertexAi = vertexAi }

    fun apiKey(apiKey: String?): Builder = apply { this.apiKey = apiKey }

    fun vertexCredentials(vertexCredentials: VertexCredentials?): Builder = apply {
      this.vertexCredentials = vertexCredentials
    }

    fun httpOptions(httpOptions: HttpOptions?): Builder = apply { this.httpOptions = httpOptions }

    fun build(): GeminiDecisionsClassifier {
      val normalizedKey = normalizeOptional(apiKey)
      require(!(vertexAi == true && normalizedKey != null)) {
        "Cannot specify an API key when Vertex AI mode is enabled."
      }
      require(!(vertexAi == false && vertexCredentials != null)) {
        "Cannot specify vertexCredentials when Vertex AI mode is disabled."
      }
      require(!(normalizedKey != null && vertexCredentials != null)) {
        "Cannot specify both apiKey and vertexCredentials."
      }
      val resolvedVertexAi =
        vertexAi
          ?: when {
            vertexCredentials != null -> true
            normalizedKey != null -> false
            else -> null
          }
      return GeminiDecisionsClassifier(
        model = model,
        vertexAi = resolvedVertexAi,
        explicitApiKey = normalizedKey,
        vertexCredentials = vertexCredentials,
        httpOptions = httpOptions,
        transport = defaultDecisionsTransport(),
        authProvider = defaultVertexAuthProvider(),
        env = ::getEnv,
      )
    }
  }

  companion object {
    const val DEFAULT_MODEL: String = "gemini-decision-2"
    val DEFAULT_TIMEOUT: Duration = 30.seconds

    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()

    internal fun createForTesting(
      model: String = DEFAULT_MODEL,
      vertexAi: Boolean? = null,
      apiKey: String? = null,
      vertexCredentials: VertexCredentials? = null,
      httpOptions: HttpOptions? = null,
      transport: DecisionsTransport = defaultDecisionsTransport(),
      authProvider: VertexAuthProvider = defaultVertexAuthProvider(),
      env: (String) -> String? = ::getEnv,
    ): GeminiDecisionsClassifier {
      val normalizedKey = normalizeOptional(apiKey)
      val resolvedVertexAi =
        vertexAi
          ?: when {
            vertexCredentials != null -> true
            normalizedKey != null -> false
            else -> null
          }
      return GeminiDecisionsClassifier(
        model = model,
        vertexAi = resolvedVertexAi,
        explicitApiKey = normalizedKey,
        vertexCredentials = vertexCredentials,
        httpOptions = httpOptions,
        transport = transport,
        authProvider = authProvider,
        env = env,
      )
    }
  }
}

private fun normalizeOptional(value: String?): String? = value?.trim()?.ifEmpty { null }
