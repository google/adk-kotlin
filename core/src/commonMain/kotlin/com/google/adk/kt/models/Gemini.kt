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
package com.google.adk.kt.models

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.platform.getEnv
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.GenerateContentResponse
import com.google.adk.kt.types.LiveConnectConfig
import com.google.adk.kt.types.LlmConstants
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SpeechConfig
import com.google.adk.kt.types.fromGenaiSdk
import com.google.adk.kt.types.toGenaiSdk
import com.google.genai.kotlin.Client
import com.google.genai.kotlin.ClientException
import com.google.genai.kotlin.GenAiApiException
import com.google.genai.kotlin.types.GenerateContentConfig as GenAiGenerateContentConfig
import com.google.genai.kotlin.types.GenerateContentResponse as GenAiGenerateContentResponse
import com.google.genai.kotlin.types.GetModelConfig
import com.google.genai.kotlin.types.HttpOptions
import com.google.genai.kotlin.types.HttpRetryOptions
import com.google.genai.kotlin.types.LiveConnectConfig as GenAiLiveConnectConfig
import com.google.genai.kotlin.types.Modality as GenAiModality
import kotlin.coroutines.CoroutineContext
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Implementation of [Model] that interacts with Google Gemini models using the GenAI SDK.
 *
 * This class provides functionality to generate content from Gemini models, supporting both unary
 * and streaming responses. It can be configured to use either a Google AI API key or Vertex AI
 * credentials for authentication.
 *
 * On the JVM, instances created through ADK's `apiKey` or `vertexCredentials` constructors share
 * isolated daemon OkHttp thread pools and a connection pool, so creating multiple [Gemini]
 * instances allocates no extra threads and daemon threads do not delay JVM exit. HTTP request
 * dispatch queues beyond 256 concurrent calls across ADK-constructed clients, and Live WebSocket
 * admission fails fast with an `IOException` beyond 256 concurrent upgrades and open sessions (with
 * a 10-second TCP connect timeout and 60-second handshake call timeout; established sessions keep
 * infinite read/write timeouts and no ping interval, so silently dropped half-open TCP connections
 * without FIN/RST can hold a permit in the shared 256-session pool until the peer resets or the OS
 * TCP retransmit timeout fires; adding a finite write timeout and ping interval after verifying
 * Live backend `PING` support is deferred to a follow-up). Callers that need custom pooling, higher
 * concurrency, or explicit transport teardown can pass their own [Client].
 *
 * GenAI SDK based [Gemini] currently prevents usage of `API_KEY` and `GoogleCredentials` on
 * Android. Use Firebase AI instead.
 */
class Gemini
internal constructor(
  internal val client: Client,
  override val name: String,
  /**
   * The speech config for live sessions opened by this model. When set, it replaces the request's
   * own speech config at connect, as in ADK Python.
   */
  val speechConfig: SpeechConfig? = null,
  /**
   * Request options with ADK's tracking tag, set only when the caller built [client]. ADK's own
   * constructors pass `null` by name to select this constructor over the public three-parameter
   * one.
   */
  private val requestHttpOptions: HttpOptions? = null,
  private val models: GeminiModels =
    RealGeminiModels(client.models, requestHttpOptions.withApiVersion(requestApiVersionFor(client))),
) : Model {

  /** API version requested on each call, or `null` to leave [client]'s version unchanged. */
  private val requestApiVersion: String? = requestApiVersionFor(client)

  /**
   * Reports [LlmCapabilities.outputSchemaAndTools] on Vertex AI for every model except `gemini-2.*`
   * and the Gemini models seen to skip tool calls when a request also sets a response schema, such
   * as `gemini-3.8-flash`. On the Gemini API it never does, as in Python ADK.
   *
   * Its live capabilities follow from [name], and it always reports
   * [LlmCapabilities.deferredFunctionResponses].
   */
  override val capabilities: LlmCapabilities =
    capabilitiesForName(
        name,
        outputSchemaAndTools =
          client.enterprise && !needsSetModelResponseOnVertexAi(name.substringAfterLast('/')),
      )
      .copy(deferredFunctionResponses = true)

  /**
   * How live sessions are opened. A settable property, not a constructor parameter, because tests
   * construct [Gemini] through its public constructors and swap this afterward.
   */
  internal var live: GeminiLive = RealGeminiLive(client.live)

  /**
   * Wrapper around the GenAI SDK's live client, serving the same purpose as [GeminiModels]: the
   * SDK's `LiveSession` is final and only obtainable by opening a real websocket, so a test that
   * wants to see what a connect was configured with needs a seam here.
   */
  internal interface GeminiLive {
    suspend fun connect(model: String, config: GenAiLiveConnectConfig): LiveSessionHandle
  }

  /** The real [GeminiLive], opening an actual session. */
  private class RealGeminiLive(private val delegate: com.google.genai.kotlin.Live) : GeminiLive {
    override suspend fun connect(model: String, config: GenAiLiveConnectConfig): LiveSessionHandle =
      SdkLiveSessionHandle(delegate.connect(model, config))
  }

  /**
   * Opens a live session on this model with a [config] the caller built, such as [GeminiStt]'s
   * transcription-only one. Unlike [connect], it returns once the setup is sent, without waiting
   * for the server to confirm it.
   */
  internal suspend fun openLiveSession(config: GenAiLiveConnectConfig): LiveSessionHandle =
    openHandle(
      name,
      config.copy(httpOptions = requestHttpOptions.withApiVersion(requestApiVersion)),
      currentCoroutineContext().minusKey(Job),
      // A transport cancellation is a drop, which GeminiStt opens again like any other.
      openCancelled = ::SessionClosedException,
    )

  /** How [GeminiTts] synthesizes speech; settable for the same reason as [live]. */
  internal var speech: GeminiSpeech =
    RealGeminiSpeech(
      client.models,
      requestHttpOptions?.withApiVersion(requestApiVersion)
        // ADK built this client with retries on; make one attempt like Python's default client.
        ?: HttpOptions(
          apiVersion = requestApiVersion,
          retryOptions = HttpRetryOptions(attempts = 1),
        ),
    )

  /**
   * Speech synthesis over the GenAI SDK's generate calls, in ADK types. A separate seam from
   * [GeminiModels] because ADK's [GenerateContentConfig] has no speech config.
   */
  internal interface GeminiSpeech {
    /** Streams audio of [model] speaking [text], with [speechConfig] or a server-chosen voice. */
    fun synthesize(model: String, text: String, speechConfig: SpeechConfig?): Flow<Blob>

    /** Fetches [model]'s metadata, which opens the client's connection and fetches credentials. */
    suspend fun warmUp(model: String)
  }

  private class RealGeminiSpeech(
    private val delegate: com.google.genai.kotlin.Models,
    private val requestHttpOptions: HttpOptions,
  ) : GeminiSpeech {
    override fun synthesize(model: String, text: String, speechConfig: SpeechConfig?): Flow<Blob> =
      delegate
        .generateContentStream(
          model,
          text,
          GenAiGenerateContentConfig(
            responseModalities = listOf(GenAiModality.AUDIO.value),
            speechConfig = speechConfig?.toGenaiSdk(),
            httpOptions = requestHttpOptions,
          ),
        )
        // A failure travels as a value, so the audio the buffer already took is delivered first.
        .map { Result.success(it) }
        .catch { emit(Result.failure(it)) }
        // Keeps collector exceptions out of the SDK's resume-after-error catch, which would resend.
        .buffer(Channel.RENDEZVOUS)
        .transform { result -> result.getOrThrow().inlineAudio().forEach { emit(it) } }

    override suspend fun warmUp(model: String) {
      val unused = delegate.get(model, GetModelConfig(httpOptions = requestHttpOptions))
    }
  }

  /**
   * Creates a [Gemini] instance from a preconfigured GenAI SDK [Client] for callers that need a
   * custom transport or auth. Each generate request and live connection appends ADK's tracking tag
   * to the client's `user-agent` and `x-goog-api-client` headers, naming the detected hosting
   * runtime as in `google-adk/1.0.0+cloud_run` even when the client's base URL, which ADK cannot
   * read, is not a Google API; a client header spelled `User-Agent` replaces the merged value. On
   * the Gemini API, requests also specify `v1beta` unless the client sets an API version.
   *
   * @param client The [Client] instance from the GenAI SDK used for making API calls.
   * @param name The name of the specific Gemini model to use (e.g.,
   *   "gemini-3.1-flash-lite-preview").
   * @param speechConfig The speech config for live sessions; see [Gemini.speechConfig].
   */
  @JvmOverloads
  constructor(
    client: Client,
    name: String,
    speechConfig: SpeechConfig? = null,
  ) : this(client, name, speechConfig, callerClientHttpOptions())

  /**
   * Wrapper around the GenAI SDK's generate calls, expressed in ADK types, to allow mocking in
   * tests. Implementations translate to and from the SDK, keeping the SDK off this interface.
   */
  internal interface GeminiModels {
    fun generateContentStream(
      model: String,
      contents: List<Content>,
      config: GenerateContentConfig,
    ): Flow<GenerateContentResponse>

    suspend fun generateContent(
      model: String,
      contents: List<Content>,
      config: GenerateContentConfig,
    ): GenerateContentResponse

    /** These models with [tag] added to the tracking headers of every request they send. */
    fun withClientTag(tag: String): GeminiModels = this
  }

  internal class RealGeminiModels(
    private val delegate: com.google.genai.kotlin.Models,
    private val requestHttpOptions: HttpOptions?,
  ) : GeminiModels {
    override fun generateContentStream(
      model: String,
      contents: List<Content>,
      config: GenerateContentConfig,
    ): Flow<GenerateContentResponse> =
      delegate
        .generateContentStream(model, contents.map { it.toGenaiSdk() }, config.toSdkRequest())
        // A failure travels as an item behind the chunks before it, so none of them is dropped.
        .map { Result.success(it) }
        .catch { emit(Result.failure(it)) }
        // Keeps collector exceptions out of the SDK's resume-after-error catch, which would resend.
        .buffer(Channel.RENDEZVOUS)
        .map { it.getOrThrow().fromGenaiSdk() }

    override suspend fun generateContent(
      model: String,
      contents: List<Content>,
      config: GenerateContentConfig,
    ): GenerateContentResponse =
      delegate
        .generateContent(model, contents.map { it.toGenaiSdk() }, config.toSdkRequest())
        .fromGenaiSdk()

    @OptIn(FrameworkInternalApi::class)
    override fun withClientTag(tag: String): GeminiModels {
      // ADK's tag is in these options for a caller's client, else in the client's own headers.
      val options = requestHttpOptions ?: HttpOptions()
      return RealGeminiModels(
        delegate,
        options.copy(headers = TrackingHeaders.mergeInto(options.headers.orEmpty(), tag)),
      )
    }

    private fun GenerateContentConfig.toSdkRequest() =
      toGenaiSdk().copy(httpOptions = requestHttpOptions)
  }

  /**
   * Creates a [Gemini] instance using a Google AI API key for authentication. Its client retries
   * transient failures with the GenAI SDK's default retry options; pass your own [Client] for other
   * retry settings. Gemini API requests from this instance use `v1beta` unless
   * `GOOGLE_GENAI_API_VERSION` sets a version.
   *
   * @param name The name of the specific Gemini model to use (e.g.,
   *   "gemini-3.1-flash-lite-preview").
   * @param apiKey The Google AI API key. If not provided, falls back to GOOGLE_API_KEY or
   *   GEMINI_API_KEY environment variables on GenAI SDK level.
   * @param speechConfig The speech config for live sessions; see [Gemini.speechConfig].
   */
  @JvmOverloads
  constructor(
    name: String,
    apiKey: String? = null,
    speechConfig: SpeechConfig? = null,
  ) : this(createAdkClient(apiKey = apiKey), name, speechConfig, requestHttpOptions = null)

  /**
   * Creates a [Gemini] instance using Vertex AI credentials for authentication. Its client retries
   * transient failures with the GenAI SDK's default retry options; pass your own [Client] for other
   * retry settings.
   *
   * @param name The name of the specific Gemini model to use (e.g.,
   *   "gemini-3.1-flash-lite-preview").
   * @param vertexCredentials The Vertex AI credentials to use.
   * @param speechConfig The speech config for live sessions; see [Gemini.speechConfig].
   */
  @JvmOverloads
  constructor(
    name: String,
    vertexCredentials: VertexCredentials,
    speechConfig: SpeechConfig? = null,
  ) : this(
    createAdkClient(vertexCredentials = vertexCredentials),
    name,
    speechConfig,
    requestHttpOptions = null,
  )

  /**
   * Opens a live session configured by [LlmRequest.liveConnectConfig] (using `request.model` when
   * set), returning once the server confirms setup and throwing if the server refuses it. If the
   * caller is cancelled while the session opens, the session is closed in the background.
   * Reconnection is not handled here.
   */
  override suspend fun connect(request: LlmRequest): LiveConnection {
    val modelName = request.model?.name ?: name
    logger.debug { "Opening live connection to $modelName." }
    val agentConfig =
      if (client.enterprise) request.config.sanitizeForVertexAi() else request.config
    val config =
      request.liveConnectConfig
        .let { live -> speechConfig?.let { live.copy(speechConfig = it) } ?: live }
        .carryingAgentConfig(agentConfig)
        .toGenaiSdk()
        .copy(httpOptions = requestHttpOptions.withApiVersion(requestApiVersion))
    val callerContext = currentCoroutineContext().minusKey(Job)
    val handle = openHandle(modelName, config, callerContext)
    val connection =
      GeminiLiveConnection(
        handle,
        modelVersion = modelName,
        pumpContext = callerContext,
        vertexAi = client.enterprise,
        // The session connects to the request's model, so its capabilities decide the connection.
        capabilities = request.model?.resolvedCapabilities ?: capabilities,
        reportsConsumedIndex = request.liveConnectConfig.sessionResumption?.transparent == true,
      )
    // Return only once the server confirms setup; a refused setup throws and closes the socket.
    connection.awaitSetup()
    return connection
  }

  /**
   * Opens the live session off the caller's cancellation, so a cancelled open closes the socket the
   * SDK would otherwise orphan instead of leaking it. If the open itself is cancelled while the
   * caller is active, [openCancelled] builds the exception to throw.
   */
  private suspend fun openHandle(
    modelName: String,
    config: GenAiLiveConnectConfig,
    callerContext: CoroutineContext,
    openCancelled: (CancellationException) -> Exception = {
      IllegalStateException("The live session failed to open.", it)
    },
  ): LiveSessionHandle {
    val opener = live
    @Suppress("UnsafeCoroutineCrossing") // Only locals the caller hands over cross the scope.
    val opening = CoroutineScope(callerContext).async { opener.connect(modelName, config) }
    return try {
      // A completed await() skips the cancel check, so check here and let the closer run.
      opening.await().also { currentCoroutineContext().ensureActive() }
    } catch (e: CancellationException) {
      // The open's own cancellation must not cancel an active caller; wrap it as the pump does.
      if (currentCoroutineContext().isActive) throw openCancelled(e)
      // Closed once it opens; cancelling the open instead is what loses the socket.
      @Suppress("UnsafeCoroutineCrossing") // Same reason as above.
      val unusedCloser =
        CoroutineScope(callerContext).launch {
          runCatching { GeminiLiveConnection.closeOrDrop(opening.await()) }
        }
      throw e
    }
  }

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
    generate(request, stream, models)

  /**
   * As [generateContent], with [clientTag] added to the `x-goog-api-client` and `user-agent`
   * headers of this call's requests alone.
   */
  internal fun generateContent(
    request: LlmRequest,
    stream: Boolean,
    clientTag: String,
  ): Flow<LlmResponse> = generate(request, stream, models.withClientTag(clientTag))

  @OptIn(FrameworkInternalApi::class)
  private fun generate(
    request: LlmRequest,
    stream: Boolean,
    sdkModels: GeminiModels,
  ): Flow<LlmResponse> = flow {
    val preparedRequest = request.prepareGenerateContentRequest(vertexAi = client.enterprise)

    // The manager may rewrite the request to use a cache and returns metadata for the responses.
    val cacheManager =
      preparedRequest.cacheConfig?.let {
        GeminiContextCacheManager(
          name,
          GenaiCacheClient(client.caches, requestApiVersion),
          cacheScopeOf(client),
        )
      }
    val cacheResult = cacheManager?.handleContextCaching(preparedRequest)
    val finalRequest = cacheResult?.request ?: preparedRequest
    val cacheMetadata = cacheResult?.cacheMetadata

    logger.debug { "LLM Request:\n${Json.toJsonString(buildLoggingRequestMap(finalRequest))}" }

    try {
      if (stream) {
        val aggregator = StreamingResponseAggregator()

        sdkModels.generateContentStream(name, finalRequest.contents, finalRequest.config).collect {
          response ->
          logger.debug {
            "LLM Streaming Response chunk: ${response.candidates.size} candidates, " +
              "finishReason=${response.candidates.firstOrNull()?.finishReason}"
          }
          emit(aggregator.processResponse(LlmResponse.from(response)))
        }

        // After stream loop ends, emit final aggregated response with any cache metadata attached
        aggregator.aggregate()?.let { emit(it.copy(cacheMetadata = cacheMetadata)) }
      } else {
        val response = sdkModels.generateContent(name, finalRequest.contents, finalRequest.config)
        logger.debug {
          "LLM Response: ${response.candidates.size} candidates, " +
            "finishReason=${response.candidates.firstOrNull()?.finishReason}"
        }
        val llmResponse = LlmResponse.from(response)
        emit(llmResponse.copy(cacheMetadata = cacheMetadata))
      }
    } catch (e: ClientException) {
      // Enhance a quota error with a pointer to the mitigation guidance, matching Python ADK.
      if (e.code == 429) throw ResourceExhaustedException(e) else throw e
    }
  }

  private fun buildLoggingRequestMap(request: LlmRequest): Map<String, Any?> = buildMap {
    put(LlmConstants.KEY_MODEL, name)
    put(
      LlmConstants.KEY_CONTENTS,
      request.contents.map { content ->
        mapOf(
          "role" to content.role,
          "parts" to
            content.parts.map { part ->
              buildMap {
                part.text?.let { put("text", "${it.length} chars") }
                part.inlineData?.let {
                  put("inline_data", "${it.data?.size} bytes, mime_type=${it.mimeType}")
                }
                part.fileData?.let {
                  // The file URI can carry sensitive identifiers, so only the MIME type is logged.
                  put("file_data", "mime_type=${it.mimeType}")
                }
                part.functionCall?.let { put("function_call", it.name) }
                part.functionResponse?.let { put("function_response", it.name) }
              }
            },
        )
      },
    )
    put(LlmConstants.KEY_CONFIG, buildLoggingConfigMap(request.config))
  }

  /**
   * Builds a redacted view of the request config for logging. The system instruction can carry
   * sensitive data (e.g. injected session state), so only its presence is logged, never its
   * content.
   */
  private fun buildLoggingConfigMap(config: GenerateContentConfig): Map<String, Any?> = buildMap {
    put("has_system_instruction", config.systemInstruction != null)
    config.temperature?.let { put("temperature", it) }
    config.topP?.let { put("top_p", it) }
    config.topK?.let { put("top_k", it) }
    config.maxOutputTokens?.let { put("max_output_tokens", it) }
    config.responseMimeType?.let { put("response_mime_type", it) }
    config.tools?.let { tools ->
      put("tools", tools.flatMap { it.functionDeclarations ?: emptyList() }.map { it.name })
    }
  }

  /**
   * Fluent builder for [Gemini], provided primarily for Java callers. Any property left unset falls
   * back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var name: String? = null
    private var client: Client? = null
    private var apiKey: String? = null
    private var vertexCredentials: VertexCredentials? = null
    private var speechConfig: SpeechConfig? = null

    fun name(name: String): Builder = apply { this.name = name }

    /** Sets the SDK client; set at most one of this, [apiKey], and [vertexCredentials]. */
    fun client(client: Client?): Builder = apply { this.client = client }

    /** Sets the Google AI API key; set at most one of this, [client], and [vertexCredentials]. */
    fun apiKey(apiKey: String?): Builder = apply { this.apiKey = apiKey }

    /** Sets the Vertex AI credentials; set at most one of this, [client], and [apiKey]. */
    fun vertexCredentials(vertexCredentials: VertexCredentials?): Builder = apply {
      this.vertexCredentials = vertexCredentials
    }

    fun speechConfig(speechConfig: SpeechConfig?): Builder = apply {
      this.speechConfig = speechConfig
    }

    /**
     * Builds the [Gemini] model, using a Google AI API key unless a client or Vertex AI credentials
     * are set.
     */
    fun build(): Gemini {
      val name = checkNotNull(name) { "Gemini.Builder requires name to be set." }
      val client = client
      val apiKey = apiKey
      val vertexCredentials = vertexCredentials
      check(listOfNotNull(client, apiKey, vertexCredentials).size <= 1) {
        "Gemini.Builder accepts at most one of client, apiKey or vertexCredentials."
      }
      return when {
        client != null -> Gemini(client, name, speechConfig)
        vertexCredentials != null -> Gemini(name, vertexCredentials, speechConfig)
        else -> Gemini(name, apiKey, speechConfig)
      }
    }
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()

    /**
     * Test-only factory that targets [baseUrl] (for example a local server) with the same HTTP
     * options as the public `apiKey` constructor. It is a function rather than an internal
     * constructor because Java sees internal constructors, and a third `String` parameter would
     * make `new Gemini("m", "k", null)` ambiguous. Tests replace the environment through [env].
     */
    internal fun withBaseUrl(
      name: String,
      apiKey: String?,
      baseUrl: String,
      env: (String) -> String? = ::getEnv,
    ): Gemini =
      Gemini(
        createAdkClient(apiKey = apiKey, baseUrl = baseUrl, env = env),
        name,
        speechConfig = null,
        requestHttpOptions = null,
      )

    /**
     * Test-only factory that targets [baseUrl] with [vertexCredentials] through the same
     * [createAdkClient] funnel as the public `vertexCredentials` constructor.
     */
    internal fun withVertexBaseUrl(
      name: String,
      vertexCredentials: VertexCredentials,
      baseUrl: String,
      env: (String) -> String? = ::getEnv,
    ): Gemini =
      Gemini(
        createAdkClient(vertexCredentials = vertexCredentials, baseUrl = baseUrl, env = env),
        name,
        speechConfig = null,
        requestHttpOptions = null,
      )

    /**
     * Single construction funnel for ADK-owned GenAI SDK [Client]s so all public constructors and
     * test factories share identical [defaultGenAiClientOptions] and retry/tracking options.
     */
    private fun createAdkClient(
      apiKey: String? = null,
      vertexCredentials: VertexCredentials? = null,
      baseUrl: String? = null,
      env: (String) -> String? = ::getEnv,
    ): Client =
      if (vertexCredentials != null) {
        Client(
          project = vertexCredentials.project,
          location = vertexCredentials.location,
          credentials = vertexCredentials.credentials?.toGenaiSdk(),
          enterprise = true,
          httpOptions = adkHttpOptions(baseUrl, env),
          clientOptions = defaultGenAiClientOptions(),
        )
      } else {
        Client(
          apiKey = apiKey,
          httpOptions = adkHttpOptions(baseUrl, env),
          clientOptions = defaultGenAiClientOptions(),
        )
      }

    /**
     * Test-only factory for a caller-built [client] with the same request options as the public
     * `client` constructor, reading the environment through [env].
     */
    internal fun withCallerClient(client: Client, name: String, env: (String) -> String?): Gemini =
      Gemini(client, name, speechConfig = null, callerClientHttpOptions(env))

    @OptIn(FrameworkInternalApi::class)
    private fun callerClientHttpOptions(env: (String) -> String? = ::getEnv) =
      HttpOptions(headers = TrackingHeaders.genAiSdkHeaders(env))

    // The SDK makes one attempt unless retryOptions is set; HttpRetryOptions() uses its defaults.
    @OptIn(FrameworkInternalApi::class)
    private fun adkHttpOptions(baseUrl: String? = null, env: (String) -> String? = ::getEnv) =
      HttpOptions(
        baseUrl = baseUrl,
        headers = TrackingHeaders.genAiSdkHeaders(env),
        retryOptions = HttpRetryOptions(),
      )

    private val logger = LoggerFactory.getLogger(Gemini::class)
  }
}

/**
 * Gemini models seen to skip tool calls on Vertex AI when a request also sets a response schema.
 */
private val MODELS_REQUIRING_SCHEMA_SET_MODEL_RESPONSE_TOOL_FALLBACK =
  setOf(
    "gemini-3-flash-preview",
    "gemini-3.1-flash-lite",
    "gemini-3.1-pro-preview",
    "gemini-3.5-flash",
    "gemini-3.5-flash-lite",
    "gemini-3.6-flash",
    "gemini-3.7-flash",
    "gemini-3.8-flash",
    "gemini-4-hydrogen",
  )

/** The pinned version at the end of a model id, as in `gemini-3.8-flash-001`. */
private val PINNED_VERSION_PATTERN = Regex("-\\d+$")

/** Whether [modelId] is a `gemini-2.*` model or a listed one, exactly or with a pinned version. */
private fun needsSetModelResponseOnVertexAi(modelId: String): Boolean =
  GEMINI_2_PATTERN.matches(modelId) ||
    modelId.replace(PINNED_VERSION_PATTERN, "") in
      MODELS_REQUIRING_SCHEMA_SET_MODEL_RESPONSE_TOOL_FALLBACK

private val RESOURCE_EXHAUSTED_FIX =
  """
  On how to mitigate this issue, please refer to:

  https://google.github.io/adk-docs/agents/models/google-gemini/#error-code-429-resource_exhausted
  """
    .trimIndent()

/**
 * A quota (429) error from the backend, enhanced with a pointer to the mitigation guidance. Keeps
 * the original error's code so callers that key off it still work, and chains it as the cause.
 */
private class ResourceExhaustedException(source: ClientException) :
  GenAiApiException(source.code, source.status, "") {
  override val message: String = "$RESOURCE_EXHAUSTED_FIX\n\n${source.message}"
  override val cause: Throwable = source
}

/**
 * The backend namespace that owns explicit cache resources, folded into the cache fingerprint so a
 * cache is never reused across backends or projects. Includes the backend type and, for the
 * enterprise backend, the project and location. The server base URL is not included because the SDK
 * [Client] does not expose it.
 */
internal fun cacheScopeOf(client: Client): Map<String, String> = buildMap {
  this["backend"] = if (client.enterprise) "vertex" else "gemini"
  if (client.enterprise) {
    client.project?.let { this["project"] = it }
    client.location?.let { this["location"] = it }
  }
}

/**
 * The Gemini API version ADK requests when a client has none configured. The SDK's default, `v1`,
 * supports neither Live nor context caching.
 */
private const val GEMINI_API_VERSION = "v1beta"

/**
 * Returns the API version ADK sends on each request through [client]. This is [GEMINI_API_VERSION]
 * for a Gemini API client when neither `HttpOptions.apiVersion` nor `GOOGLE_GENAI_API_VERSION` sets
 * a version, or `null` to keep the client's own version.
 */
private fun requestApiVersionFor(client: Client): String? =
  if (!client.enterprise && client.isDefaultApiVersion) GEMINI_API_VERSION else null

/** These options with [apiVersion] set, unless [apiVersion] is `null` or they already set one. */
internal fun HttpOptions?.withApiVersion(apiVersion: String?): HttpOptions? =
  if (apiVersion == null || this?.apiVersion != null) this
  else (this ?: HttpOptions()).copy(apiVersion = apiVersion)

/**
 * Prepares an [LlmRequest] for the GenerateContent API.
 *
 * This method sanitizes the request for its backend and ensures that the last content part is from
 * the user to prompt a model response.
 *
 * @param vertexAi Whether the request goes to the Vertex AI backend rather than the Gemini API.
 * @return The prepared [LlmRequest].
 */
internal fun LlmRequest.prepareGenerateContentRequest(vertexAi: Boolean): LlmRequest {
  val req = if (vertexAi) sanitizeForVertexAi() else sanitizeForGeminiApi()
  return req.copy(contents = req.contents.ensureModelResponse().toMutableList())
}

/** Sanitizes the request for the Vertex AI backend; see [withoutPartMetadata]. */
internal fun LlmRequest.sanitizeForVertexAi(): LlmRequest =
  copy(
    contents = contents.map { it.withoutPartMetadata() }.toMutableList(),
    config = config.sanitizeForVertexAi(),
  )

/** Sanitizes the system instruction for the Vertex AI backend; see [withoutPartMetadata]. */
private fun GenerateContentConfig.sanitizeForVertexAi(): GenerateContentConfig {
  val instruction = systemInstruction?.withoutPartMetadata()
  return if (instruction === systemInstruction) this else copy(systemInstruction = instruction)
}

/**
 * Returns this content without part metadata. The GenAI SDK rejects it for Vertex AI before
 * sending, failing the whole call; parts converted from A2A, for example, can carry it.
 */
internal fun Content.withoutPartMetadata(): Content =
  if (parts.none { it.partMetadata != null }) this
  else copy(parts = parts.map { it.copy(partMetadata = null) })

/**
 * Sanitizes the request to ensure it is compatible with the Gemini API backend. Required as there
 * are some parameters that if included in the request will raise a runtime error if sent to the
 * wrong backend (e.g. image names only work on Vertex AI).
 *
 * @return The sanitized request.
 */
internal fun LlmRequest.sanitizeForGeminiApi(): LlmRequest {
  // Using API key from Google AI Studio to call model doesn't support labels.
  if (contents.isEmpty()) return copy(config = config.copy(labels = null))

  return copy(
    config = config.copy(labels = null),
    contents = contents.map { it.sanitizeForGeminiApi() }.toMutableList(),
  )
}

private fun Content.sanitizeForGeminiApi(): Content =
  copy(parts = parts.map { it.sanitizeForGeminiApi() })

private fun Part.sanitizeForGeminiApi(): Part {
  // The display_name parameter for file uploads is not supported by the Gemini API,
  // so it must be removed to prevent request failures.
  val sanitizedInline = inlineData?.takeIf { it.displayName != null }?.copy(displayName = null)
  val sanitizedFile = fileData?.takeIf { it.displayName != null }?.copy(displayName = null)

  return if (sanitizedInline == null && sanitizedFile == null) {
    this
  } else {
    copy(inlineData = sanitizedInline ?: inlineData, fileData = sanitizedFile ?: fileData)
  }
}

/**
 * Ensures that the content is conducive to prompting a model response by ensuring the last content
 * part is from the user.
 */
internal fun List<Content>.ensureModelResponse(): List<Content> {
  if (isEmpty()) {
    return listOf(
      Content(
        role = Role.USER,
        parts = listOf(Part(text = "Handle the requests as specified in the System Instruction.")),
      )
    )
  }
  return if (last().hasUserRole()) {
    this
  } else {
    this +
      Content(
        role = Role.USER,
        parts =
          listOf(
            Part(
              text =
                "Continue processing previous requests as instructed. Exit or provide a summary if no more outputs are needed."
            )
          ),
      )
  }
}

/**
 * Returns this live config with the agent's own configuration folded in.
 *
 * The two halves of a request are assembled in different places: `LlmRequest.liveConnectConfig`
 * carries what the run config chose, while the agent's instruction and tools live on
 * `LlmRequest.config`; without this fold a live agent has no persona and the model is never told
 * the tools exist.
 */
internal fun LiveConnectConfig.carryingAgentConfig(
  config: GenerateContentConfig
): LiveConnectConfig =
  copy(
    // Instruction/tools replace the live config's; absent one omitted, not sent empty (1007).
    systemInstruction = config.systemInstruction?.copy(role = Role.SYSTEM),
    tools = config.tools,
    // The agent's thinking wins; the live config's own safety wins over the agent's.
    thinkingConfig = config.thinkingConfig ?: thinkingConfig,
    safetySettings = safetySettings ?: config.safetySettings,
  )

/** The audio in this TTS response's first candidate; responses without any yield none. */
internal fun GenAiGenerateContentResponse.inlineAudio(): List<Blob> =
  candidates?.firstOrNull()?.content?.parts.orEmpty().mapNotNull { it.inlineData?.fromGenaiSdk() }
