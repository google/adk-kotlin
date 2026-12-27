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

package com.google.adk.firebase.models

import com.google.adk.firebase.utils.Conversions
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.models.LlmCapabilities
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.models.StreamingResponseAggregator
import com.google.adk.kt.types.Content as AdkContent
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.GoogleMaps
import com.google.adk.kt.types.GoogleSearch
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Retrieval
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.ToolConfig
import com.google.firebase.ai.FirebaseAI
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.GenerateContentResponse
import com.google.firebase.ai.type.PromptBlockedException
import com.google.firebase.ai.type.ResponseStoppedException
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Implementation of [Model] using Firebase AI ([FirebaseAI]).
 *
 * Reuses [GenerativeModel] instances (and their underlying HTTP client/dispatcher) across requests
 * in a bounded per-instance LRU cache keyed by an owned, deeply immutable snapshot of the
 * [GenerateContentConfig] fields consumed by Firebase AI.
 *
 * Because `firebase-ai` binds `systemInstruction` at [GenerativeModel] construction time and
 * provides no `close()` method, agents with per-turn dynamic instructions should place invariant
 * prompt text in `LlmAgent.staticInstruction` so `systemInstruction` stays stable across turns
 * and hits the cache.
 *
 * Note on concurrency: `firebase-ai` initializes each [GenerativeModel] with OkHttp's default
 * `Dispatcher` (`maxRequestsPerHost = 5`). Sharing a cached model means concurrent requests with
 * the same effective configuration share those 5 per-host slots and additional calls queue until
 * earlier response headers arrive.
 *
 * Configs that cannot be safely snapshotted (cyclic graphs, non-JSON-native `Any?` values or
 * non-finite floating-point numbers in `systemInstruction` function call/response payloads, or
 * graphs exceeding the snapshot depth/node budget) bypass the cache and construct a one-off
 * [GenerativeModel]. Callers must not concurrently mutate unsynchronized collections or byte arrays
 * inside `request.config` while a request is being prepared.
 */
class Firebase
private constructor(
  override val name: String,
  val firebaseAI: FirebaseAI,
  private val maxCachedModels: Int,
) : Model {

  init {
    require(maxCachedModels > 0) { "maxCachedModels must be positive, got $maxCachedModels" }
  }

  private val conversions = Conversions()
  private val modelCacheLock = Any()
  private val modelCache =
    object :
      LinkedHashMap<ModelConfigKey, GenerativeModel>(
        initialMapCapacity(maxCachedModels),
        0.75f,
        true,
      ) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<ModelConfigKey, GenerativeModel>
      ): Boolean = size > maxCachedModels
    }

  /**
   * Derives the capabilities from [name] and always reports
   * [LlmCapabilities.deferredFunctionResponses], because Firebase AI serves Gemini models.
   */
  override val capabilities: LlmCapabilities
    get() = super.capabilities.copy(deferredFunctionResponses = true)

  companion object {
    private const val DEFAULT_MAX_CACHED_MODELS = 8
    private const val MAX_PREALLOCATED_ENTRIES = 64
    private const val MAX_KEY_DEPTH = 64
    private const val MAX_KEY_NODES = 4_096

    // Sentinels preserve branch selection in Conversions.toFirebaseTool while ignoring nested
    // fields that Firebase AI drops.
    private val EMPTY_GOOGLE_SEARCH = GoogleSearch()
    private val EMPTY_GOOGLE_MAPS = GoogleMaps()
    private val EMPTY_RETRIEVAL = Retrieval()

    private fun initialMapCapacity(maxEntries: Int): Int =
      (maxEntries.coerceAtMost(MAX_PREALLOCATED_ENTRIES) + 1) * 4 / 3 + 1

    /**
     * Creates a new Firebase model.
     *
     * Note the session persistence limitation with thinking models documented on [Firebase].
     */
    fun create(
      /** The name of the underlying model, e.g. "gemini-3.1-flash-lite" */
      name: String,
      /** The FirebaseAI instance */
      firebaseAI: FirebaseAI,
    ): Firebase = Firebase(name, firebaseAI, DEFAULT_MAX_CACHED_MODELS)

    @JvmSynthetic
    internal fun createForTest(
      name: String,
      firebaseAI: FirebaseAI,
      maxCachedModels: Int,
    ): Firebase = Firebase(name, firebaseAI, maxCachedModels)

    @JvmSynthetic
    internal fun cacheKeyForTest(config: GenerateContentConfig): Any? =
      ModelConfigKey.fromOrNull(config)

    // TODO: Log redacted requests and responses at trace level, as `GenaiPrompt` does.
    private fun trace(response: GenerateContentResponse) {}

    private fun trace(request: List<Content>) {}

    private fun trace(request: LlmRequest) {}

    private fun trace(response: LlmResponse) {}
  }

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
    if (stream) {
      return generateContentStreaming(request)
    } else {
      return flow { emit(generateContentNonStreaming(request)) }
    }
  }

  private suspend fun generateContentNonStreaming(request: LlmRequest): LlmResponse {
    trace(request)
    val model = getOrCreateModel(request.config)
    val requestConverter = conversions.forRequest(request)

    val response =
      model.generateContent(requestConverter.contents().also { trace(it) }).also { trace(it) }
    return conversions.convertResponse(response).also { trace(it) }
  }

  /**
   * Emits every chunk as a partial [LlmResponse], then the aggregated final one.
   *
   * If the model finishes abnormally (a non-`STOP` finish or a prompt block) the Firebase SDK
   * throws mid-stream instead of emitting; [streamToLlmResponses] catches that and still emits a
   * terminal error response, so partials already delivered are not lost.
   */
  private fun generateContentStreaming(request: LlmRequest): Flow<LlmResponse> = flow {
    trace(request)
    val model = getOrCreateModel(request.config)
    val requestConverter = conversions.forRequest(request)
    val chunks =
      model.generateContentStream(requestConverter.contents().also { trace(it) }).onEach {
        trace(it)
      }
    emitAll(streamToLlmResponses(chunks).onEach { trace(it) })
  }

  private fun getOrCreateModel(config: GenerateContentConfig): GenerativeModel {
    // Build and hash the owned snapshot strictly outside modelCacheLock so caller-owned
    // collections (including synchronized wrappers) are never touched under the cache monitor.
    val key = ModelConfigKey.fromOrNull(config) ?: return buildModel(config)
    synchronized(modelCacheLock) { modelCache[key]?.let { return it } }

    val built = buildModel(key.config)
    return synchronized(modelCacheLock) { modelCache.getOrPut(key) { built } }
  }

  private fun buildModel(config: GenerateContentConfig): GenerativeModel =
    conversions.forRequest(LlmRequest(config = config)).convert {
      firebaseAI.generativeModel(
        name,
        generationConfig(),
        safetySettings(),
        tools(),
        toolConfig(),
        systemInstruction(),
        requestOptions(),
      )
    }

  /**
   * Owned, deeply immutable cache key wrapping the subset of [GenerateContentConfig] consumed by
   * [Conversions.RequestConverter], with its hash code precomputed at construction time outside
   * `modelCacheLock`.
   *
   * Fields ignored by Firebase AI (such as `Schema.default`, `Schema.additionalProperties`,
   * `FunctionDeclaration.response`, `Retrieval` payloads, `GoogleSearch.excludeDomains`,
   * `GoogleMaps.enableWidget`, and unconsumed `Part` fields) are stripped or replaced with constant
   * sentinels so they cannot bust the cache, trigger cycles, or smuggle mutable `Any?` leaves into
   * the map. Consumed `Any?` maps (`FunctionCall.args`, `FunctionResponse.response` inside
   * `systemInstruction`) are canonicalized to immutable [JsonElement] trees.
   */
  private class ModelConfigKey private constructor(val config: GenerateContentConfig) {
    private val cachedHashCode: Int = config.hashCode()

    override fun hashCode(): Int = cachedHashCode

    override fun equals(other: Any?): Boolean =
      this === other ||
        (other is ModelConfigKey &&
          cachedHashCode == other.cachedHashCode &&
          config == other.config)

    companion object {
      private object UncacheableConfig : RuntimeException(null, null, false, false)

      private fun uncacheable(): Nothing = throw UncacheableConfig

      fun fromOrNull(config: GenerateContentConfig): ModelConfigKey? =
        try {
          ModelConfigKey(SnapshotBuilder().snapshotConfig(config))
        } catch (_: UncacheableConfig) {
          null
        }
    }

    private class SnapshotBuilder {
      private var remainingNodes = MAX_KEY_NODES
      private var depth = 0
      private var visiting: MutableSet<Any>? = null

      fun snapshotConfig(config: GenerateContentConfig): GenerateContentConfig =
        GenerateContentConfig(
          temperature = config.temperature,
          maxOutputTokens = config.maxOutputTokens,
          topP = config.topP,
          topK = config.topK,
          presencePenalty = config.presencePenalty,
          frequencyPenalty = config.frequencyPenalty,
          stopSequences = config.stopSequences?.let(::copyList),
          candidateCount = config.candidateCount,
          responseMimeType = config.responseMimeType,
          responseSchema = config.responseSchema?.let(::snapshotSchema),
          responseModalities = config.responseModalities?.let(::copyList),
          thinkingConfig = config.thinkingConfig,
          safetySettings = config.safetySettings?.let(::copyList),
          tools = config.tools?.let { copyMapped(it, ::snapshotTool) },
          toolConfig = config.toolConfig?.let(::snapshotToolConfig),
          systemInstruction = config.systemInstruction?.let(::snapshotContent),
        )

      private fun snapshotToolConfig(toolConfig: ToolConfig): ToolConfig =
        toolConfig.copy(
          functionCallingConfig =
            toolConfig.functionCallingConfig?.let {
              it.copy(allowedFunctionNames = it.allowedFunctionNames?.let(::copyList))
            }
        )

      private fun snapshotTool(tool: Tool): Tool =
        tool.copy(
          functionDeclarations =
            tool.functionDeclarations?.let { copyMapped(it, ::snapshotFunctionDeclaration) },
          googleSearch = tool.googleSearch?.let { EMPTY_GOOGLE_SEARCH },
          googleMaps = tool.googleMaps?.let { EMPTY_GOOGLE_MAPS },
          retrieval = tool.retrieval?.let { EMPTY_RETRIEVAL },
        )

      private fun snapshotFunctionDeclaration(
        declaration: FunctionDeclaration
      ): FunctionDeclaration =
        declaration.copy(
          parameters = declaration.parameters?.let(::snapshotSchema),
          response = null,
        )

      private fun snapshotSchema(schema: Schema): Schema =
        visit(schema) {
          schema.copy(
            properties =
              schema.properties?.let { props ->
                visit(props) {
                  val result = LinkedHashMap<String, Schema>(initialMapCapacity(props.size))
                  for ((k, v) in props) {
                    consumeNodes(1)
                    result[k] = snapshotSchema(v)
                  }
                  result
                }
              },
            items = schema.items?.let(::snapshotSchema),
            required = schema.required?.let(::copyList),
            enum = schema.enum?.let(::copyList),
            default = null,
            anyOf = schema.anyOf?.let { copyMapped(it, ::snapshotSchema) },
            additionalProperties = null,
          )
        }

      private fun snapshotContent(content: AdkContent): AdkContent =
        content.copy(parts = copyMapped(content.parts, ::snapshotPart))

      private fun snapshotPart(part: Part): Part {
        consumeNodes(1)
        return part.copy(
          inlineData = part.inlineData?.let { it.copy(data = it.data?.copyOf()) },
          functionCall =
            part.functionCall?.let { fc ->
              fc.copy(args = snapshotJsonMap(fc.args), partialArgs = null)
            },
          functionResponse =
            part.functionResponse?.let { fr ->
              fr.copy(
                response = snapshotJsonMap(fr.response),
                parts = copyMapped(fr.parts, ::snapshotFunctionResponsePart),
              )
            },
          thoughtSignature = part.thoughtSignature?.copyOf(),
          videoMetadata = null,
          toolCall = null,
          toolResponse = null,
          partMetadata = null,
          executableCode = null,
          codeExecutionResult = null,
          mediaResolution = null,
        )
      }

      private fun snapshotFunctionResponsePart(part: FunctionResponsePart): FunctionResponsePart =
        part.copy(inlineData = part.inlineData?.let { it.copy(data = it.data?.copyOf()) })

      private fun snapshotJsonMap(map: Map<String, Any?>): Map<String, JsonElement> {
        if (map.isEmpty()) return emptyMap()
        return visit(map) {
          val result = LinkedHashMap<String, JsonElement>(initialMapCapacity(map.size))
          for ((k, v) in map) {
            consumeNodes(1)
            result[k] = snapshotJsonValue(v)
          }
          result
        }
      }

      private fun snapshotJsonValue(value: Any?): JsonElement =
        when (value) {
          null -> JsonNull
          is String -> JsonPrimitive(value)
          is Boolean -> JsonPrimitive(value)
          is Byte -> JsonPrimitive(value)
          is Short -> JsonPrimitive(value)
          is Int -> JsonPrimitive(value)
          is Long -> JsonPrimitive(value)
          is Float -> if (value.isFinite()) JsonPrimitive(value) else uncacheable()
          is Double -> if (value.isFinite()) JsonPrimitive(value) else uncacheable()
          is Char -> JsonPrimitive(value.toString())
          is JsonNull -> JsonNull
          is JsonPrimitive -> value
          is JsonArray -> visit(value) { JsonArray(copyMapped(value, ::snapshotJsonValue)) }
          is JsonObject ->
            visit(value) {
              val result = LinkedHashMap<String, JsonElement>(initialMapCapacity(value.size))
              for ((k, v) in value) {
                consumeNodes(1)
                result[k] = snapshotJsonValue(v)
              }
              JsonObject(result)
            }
          is List<*> -> visit(value) { JsonArray(copyMapped(value, ::snapshotJsonValue)) }
          is Map<*, *> ->
            visit(value) {
              val result = LinkedHashMap<String, JsonElement>(initialMapCapacity(value.size))
              for ((k, v) in value) {
                consumeNodes(1)
                val key = k as? String ?: uncacheable()
                result[key] = snapshotJsonValue(v)
              }
              JsonObject(result)
            }
          else -> uncacheable()
        }

      private fun <T> copyList(list: List<T>): List<T> {
        consumeNodes(1)
        if (list.isEmpty()) return emptyList()
        if (list.size > remainingNodes) uncacheable()
        val copy = list.toList()
        consumeNodes(copy.size)
        return copy
      }

      private inline fun <T, R> copyMapped(list: List<T>, transform: (T) -> R): List<R> {
        consumeNodes(1)
        if (list.isEmpty()) return emptyList()
        val result = ArrayList<R>(list.size.coerceAtMost(MAX_PREALLOCATED_ENTRIES))
        for (item in list) {
          consumeNodes(1)
          result.add(transform(item))
        }
        return result
      }

      private fun consumeNodes(count: Int) {
        if (count < 0 || remainingNodes < count) uncacheable()
        remainingNodes -= count
      }

      private inline fun <R> visit(node: Any, block: () -> R): R {
        consumeNodes(1)
        if (depth >= MAX_KEY_DEPTH) uncacheable()
        val seen =
          visiting
            ?: Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()).also { visiting = it }
        if (!seen.add(node)) uncacheable()
        depth++
        return try {
          block()
        } finally {
          depth--
          seen.remove(node)
        }
      }
    }
  }
}

/**
 * Converts a raw Firebase chunk stream into ADK [LlmResponse]s: each chunk as a partial, then one
 * aggregated terminal response. On an abnormal finish the SDK throws mid-stream; that is recovered
 * into a terminal error response so partials already delivered aren't lost.
 */
@OptIn(FrameworkInternalApi::class)
internal fun streamToLlmResponses(chunks: Flow<GenerateContentResponse>): Flow<LlmResponse> = flow {
  val conversions = Conversions()
  val aggregator = StreamingResponseAggregator()
  try {
    chunks.collect { chunk -> emit(aggregator.processResponse(conversions.convertResponse(chunk))) }
  } catch (e: ResponseStoppedException) {
    // Feed the terminating chunk into the aggregator for its finish reason / error; the returned
    // partial is intentionally discarded so only the aggregated terminal response is emitted.
    val unused = aggregator.processResponse(conversions.convertResponse(e.response))
  } catch (e: PromptBlockedException) {
    val response = e.response
    if (response == null) {
      emit(LlmResponse(errorMessage = e.message ?: "Unknown error."))
      return@flow
    }
    val unused = aggregator.processResponse(conversions.convertResponse(response))
  }
  aggregator.aggregate()?.let { emit(it) }
}
