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

import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.HttpOptions
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow

/**
 * A [Model] for OpenAI's Responses API (`POST /responses`) and compatible endpoints, such as Vertex
 * AI Model Garden models or a local server.
 *
 * Supports streaming, function calling (including image and file `FunctionResponse.parts`
 * attachments), structured output, image and file inputs, token usage, and server reasoning items.
 * Invalid message media or unnamed tools fail with [IllegalArgumentException], while unsupported
 * tool attachments, replayed thoughts, assistant media, non-function tools, `stopSequences`,
 * `seed`, penalties, and `thinkingConfig` levels or budgets are dropped.
 */
class Responses
internal constructor(private val client: ResponsesClient, override val name: String) : Model {

  /**
   * Creates a [Responses] model backed by an OpenAI-compatible Responses endpoint.
   *
   * @param name The model name, such as `gpt-5`, or `xai/grok-4.6` on Vertex AI.
   * @param apiKey The API key sent as a bearer token; blank counts as unset. Falls back to
   *   `OPENAI_API_KEY` only when [httpOptions] sets no base URL, so that key never goes to a base
   *   URL the caller sets.
   * @param httpOptions The base URL (`OPENAI_BASE_URL`, else OpenAI's, when unset), extra headers,
   *   and timeout, which bounds each unary attempt and the start of a stream. A stream also fails
   *   after 10 minutes without data, or the timeout if longer; a zero or infinite timeout disables
   *   both.
   * @throws IllegalArgumentException If no key is found and the base URL is unset or blank, or if
   *   [httpOptions] has a negative timeout or sets `apiVersion`.
   */
  @JvmOverloads
  constructor(
    name: String,
    apiKey: String? = null,
    httpOptions: HttpOptions? = null,
  ) : this(responsesApiKeyClient(apiKey, httpOptions), name)

  /**
   * Creates a [Responses] model that calls [apiKeyProvider] before each request for expiring bearer
   * credentials, such as a Google Cloud access token.
   *
   * @param name The model name, such as `gpt-5`, or `xai/grok-4.6` on Vertex AI.
   * @param httpOptions The base URL (`OPENAI_BASE_URL`, else OpenAI's, when unset), extra headers,
   *   and timeout, which bounds each unary attempt and the start of a stream. A stream also fails
   *   after 10 minutes without data, or the timeout if longer; a zero or infinite timeout disables
   *   both.
   * @param apiKeyProvider Returns the bearer token for each request attempt.
   * @throws IllegalArgumentException If [httpOptions] has a negative timeout or sets `apiVersion`.
   */
  @JvmOverloads
  constructor(
    name: String,
    httpOptions: HttpOptions? = null,
    apiKeyProvider: () -> String,
  ) : this(KtorResponsesClient({ bearerAuth(apiKeyProvider()) }, withEnvBaseUrl(httpOptions)), name)

  override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
    generate(request, stream).catch { error ->
      if (error is ResponsesApiException && error.statusCode == 429) {
        throw ResponsesApiException(
          "${rateLimitAdvice("Responses")}\n\n${error.message}",
          error,
          429,
        )
      }
      throw error
    }

  private fun generate(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
    val responsesRequest = request.toResponsesRequest(name)
    logger.debug { "Responses request: ${request.contents.size} contents, stream=$stream" }
    if (stream) {
      val state = ResponsesStreamState()
      client.createStream(responsesRequest).collect { event ->
        state.onEvent(event)?.let { emit(it) }
      }
      state.finish()?.let { emit(it) }
    } else {
      emit(client.create(responsesRequest).toLlmResponse())
    }
  }

  companion object {
    private val logger = LoggerFactory.getLogger(Responses::class)

    /**
     * Creates a [Responses] model that calls [headersProvider] before each request for custom
     * authentication headers.
     *
     * @param name The model name, such as `gpt-5`, or `xai/grok-4.6` on Vertex AI.
     * @param httpOptions The base URL (`OPENAI_BASE_URL`, else OpenAI's, when unset), headers that
     *   replace provided ones of the same name, and timeout, which bounds each unary attempt and
     *   the start of a stream. A stream also fails after 10 minutes without data, or the timeout if
     *   longer; a zero or infinite timeout disables both.
     * @param headersProvider Returns the headers to attach to each request attempt.
     * @throws IllegalArgumentException If [httpOptions] has a negative timeout or sets
     *   `apiVersion`.
     */
    @JvmStatic
    @JvmOverloads
    fun withHeadersProvider(
      name: String,
      httpOptions: HttpOptions? = null,
      headersProvider: () -> Map<String, String>,
    ): Responses =
      Responses(KtorResponsesClient(headersProvider, withEnvBaseUrl(httpOptions)), name)
  }
}

private fun responsesApiKeyClient(apiKey: String?, httpOptions: HttpOptions?): ResponsesClient {
  val key = apiKeyOrDefault(apiKey, httpOptions, caller = "Responses")
  return KtorResponsesClient({ bearerAuth(key) }, withEnvBaseUrl(httpOptions))
}

/**
 * Translates Responses API SSE events into partial [LlmResponse]s and builds the final non-partial
 * response from the first terminal `response` payload (or from accumulated events when it has no
 * output or none arrives).
 */
private class ResponsesStreamState {
  private var modelVersion: String? = null
  private var terminalResponse: ResponsesResponse? = null
  private val outputItems = linkedMapOf<String, StreamOutputItem>()

  fun onEvent(event: ResponsesStreamEvent): LlmResponse? {
    // First terminal response wins so a trailing event cannot overwrite an incomplete/failed turn.
    if (terminalResponse != null) return null
    if (event.type == "error" || (event.type.isNullOrEmpty() && event.error != null)) {
      val code =
        event.error?.type?.ifEmpty { null }
          ?: event.error?.code?.ifEmpty { null }
          ?: event.code?.ifEmpty { null }
          ?: "error"
      throw ResponsesApiException("Responses stream error: $code")
    }
    return when (event.type) {
      "response.created" -> {
        event.response?.model?.let { modelVersion = it }
        null
      }
      "response.output_text.delta" -> {
        val delta = event.delta?.takeIf { it.isNotEmpty() } ?: return null
        ensureItem(outputKey(event, "message"), "message").text.append(event.contentIndex, delta)
        partialPart(Part(text = delta))
      }
      "response.reasoning_summary_text.delta" -> {
        val delta = event.delta?.takeIf { it.isNotEmpty() } ?: return null
        ensureItem(outputKey(event, "reasoning"), "reasoning")
          .summary
          .append(event.summaryIndex, delta)
        partialPart(Part(text = delta, thought = true))
      }
      "response.reasoning_text.delta" -> {
        val delta = event.delta?.takeIf { it.isNotEmpty() } ?: return null
        ensureItem(outputKey(event, "reasoning"), "reasoning")
          .reasoning
          .append(event.contentIndex, delta)
        partialPart(Part(text = delta, thought = true))
      }
      "response.output_text.done" -> {
        val text = event.doneText() ?: return null
        ensureItem(outputKey(event, "message"), "message").text.set(event.contentIndex, text)
        null
      }
      "response.content_part.done" -> {
        val text = event.doneText() ?: return null
        when (event.part?.type) {
          "reasoning_text" ->
            ensureItem(outputKey(event, "reasoning"), "reasoning")
              .reasoning
              .set(event.contentIndex, text)
          null,
          "output_text" ->
            ensureItem(outputKey(event, "message"), "message").text.set(event.contentIndex, text)
        }
        null
      }
      "response.reasoning_summary_text.done",
      "response.reasoning_summary_part.done" -> {
        val text = event.doneText() ?: return null
        ensureItem(outputKey(event, "reasoning"), "reasoning").summary.set(event.summaryIndex, text)
        null
      }
      "response.reasoning_text.done" -> {
        val text = event.doneText() ?: return null
        ensureItem(outputKey(event, "reasoning"), "reasoning")
          .reasoning
          .set(event.contentIndex, text)
        null
      }
      "response.output_item.added" -> {
        val item = event.item ?: return null
        val entry = itemEntry(event, item)
        if (item.type == "function_call") entry.mergeFunctionCall(item)
        null
      }
      "response.function_call_arguments.delta" -> {
        val entry = callEntry(event)
        event.delta?.let { entry.arguments.append(it) }
        null
      }
      "response.function_call_arguments.done" -> {
        val entry = callEntry(event)
        event.arguments
          ?.takeIf { it.isNotEmpty() }
          ?.let {
            entry.arguments.clear()
            entry.arguments.append(it)
          }
        null
      }
      "response.output_item.done" -> {
        val item = event.item ?: return null
        val entry = itemEntry(event, item)
        entry.doneItem = item
        if (item.type != "function_call" || entry.emitted) return null
        entry.mergeFunctionCall(item)
        if (entry.malformedArguments || isIncompleteFunctionCall(item.status)) return null
        val resolvedId = entry.callId ?: FunctionCall.generateId()
        val part =
          functionCallPart(
            entry.name,
            entry.arguments.toString(),
            resolvedId,
            thoughtSignature = null,
          ) ?: return null
        entry.callId = resolvedId
        entry.emitted = true
        partialPart(part)
      }
      "response.completed",
      "response.incomplete",
      "response.failed" -> {
        val defaultStatus = event.type.removePrefix("response.")
        val response = event.response
        terminalResponse =
          if (response != null) {
            val status = resolveTerminalStatus(response.status, defaultStatus)
            response.copy(status = status, error = response.error ?: event.error)
          } else {
            ResponsesResponse(status = defaultStatus, error = event.error)
          }
        null
      }
      else -> null
    }
  }

  fun finish(): LlmResponse? {
    terminalResponse?.let { terminal ->
      return terminal.toLlmResponse(
        fallbackModel = modelVersion,
        fallbackCallId = { index ->
          (outputItems["i:$index"]
              ?: outputItems.entries
                .elementAtOrNull(index)
                ?.takeUnless { it.key.startsWith("i:") }
                ?.value)
            ?.callId
        },
        fallbackOutput = { assembleOutputItems(terminal.status) },
      )
    }
    val assembled = assembleOutputItems(responseStatus = "completed")
    if (assembled.parts.isEmpty() && !assembled.droppedMalformedCall) return null
    // Matches Python ADK: a stream ending without a terminal event finishes as completed.
    return ResponsesResponse(model = modelVersion, status = "completed")
      .toLlmResponse(fallbackOutput = { assembled })
  }

  private fun assembleOutputItems(responseStatus: String?): OutputParts {
    val parts = mutableListOf<Part>()
    var droppedMalformedCall = false
    val entries = outputItems.values.toList()
    for ((index, entry) in entries.withIndex()) {
      val done = entry.doneItem
      if (done != null) {
        val itemParts = done.messageOrReasoningParts()
        if (itemParts.isNotEmpty()) {
          parts += itemParts
          continue
        }
      }
      when (entry.type) {
        "message" -> entry.text.build().takeIf { it.isNotEmpty() }?.let { parts += Part(text = it) }
        "reasoning" -> {
          entry.summary
            .build()
            .takeIf { it.isNotEmpty() }
            ?.let { parts += Part(text = it, thought = true) }
          entry.reasoning
            .build()
            .takeIf { it.isNotEmpty() }
            ?.let { parts += Part(text = it, thought = true) }
        }
        "function_call" -> {
          val incompleteCall =
            isIncompleteFunctionCall(
              itemStatus = done?.status,
              responseStatus = responseStatus,
              isLastItem = index == entries.lastIndex,
            )
          val part =
            if (incompleteCall || entry.malformedArguments) {
              null
            } else {
              functionCallPart(
                entry.name,
                entry.arguments.toString(),
                entry.callId ?: FunctionCall.generateId(),
                thoughtSignature = null,
              )
            }
          if (part == null) droppedMalformedCall = true else parts += part
        }
      }
    }
    return OutputParts(parts, droppedMalformedCall)
  }

  private fun ResponsesStreamEvent.doneText(): String? =
    text?.ifEmpty { null } ?: part?.text?.ifEmpty { null }

  private fun resolveTerminalStatus(responseStatus: String?, defaultStatus: String): String {
    val allowed =
      when (defaultStatus) {
        "failed" -> setOf("failed", "cancelled")
        "incomplete" -> setOf("incomplete", "failed", "cancelled")
        else -> setOf("completed", "incomplete", "failed", "cancelled")
      }
    return responseStatus?.takeIf { it in allowed } ?: defaultStatus
  }

  private fun outputKey(event: ResponsesStreamEvent, fallback: String): String =
    event.outputIndex?.let { "i:$it" }
      ?: (event.itemId?.ifEmpty { null } ?: event.item?.id?.ifEmpty { null })?.let { "id:$it" }
      ?: "fb:$fallback"

  private fun itemEntry(event: ResponsesStreamEvent, item: ResponsesOutputItem): StreamOutputItem =
    ensureItem(
      outputKey(event, item.callId?.ifEmpty { null } ?: item.type?.ifEmpty { null } ?: "item"),
      item.type,
    )

  private fun callEntry(event: ResponsesStreamEvent): StreamOutputItem {
    val entry =
      ensureItem(
        outputKey(event, event.callId?.ifEmpty { null } ?: "function_call"),
        "function_call",
      )
    entry.updateCallIdentity(event.callId, event.name)
    return entry
  }

  private fun ensureItem(key: String, type: String?): StreamOutputItem {
    val normalizedType = type?.ifEmpty { null }
    val entry = outputItems.getOrPut(key) { StreamOutputItem(normalizedType) }
    if (entry.type == null) entry.type = normalizedType
    return entry
  }

  private fun partialPart(part: Part): LlmResponse =
    LlmResponse(
      content = Content(role = Role.MODEL, parts = listOf(part)),
      modelVersion = modelVersion,
      partial = true,
    )

  private class StreamOutputItem(var type: String?) {
    var doneItem: ResponsesOutputItem? = null
    var callId: String? = null
    var name: String? = null
    val arguments = StringBuilder()
    var malformedArguments = false
    var emitted = false
    val text = IndexedText()
    val summary = IndexedText()
    val reasoning = IndexedText()

    fun updateCallIdentity(newCallId: String?, newName: String?) {
      newCallId?.takeIf { it.isNotEmpty() }?.let { callId = it }
      newName?.takeIf { it.isNotEmpty() }?.let { name = it }
    }

    fun mergeFunctionCall(item: ResponsesOutputItem) {
      updateCallIdentity(
        item.callId?.ifEmpty { null } ?: item.id?.takeIf { callId == null },
        item.name,
      )
      if (item.hasMalformedArguments) {
        malformedArguments = true
      } else {
        item.argumentsText
          ?.takeIf { it.isNotEmpty() }
          ?.let {
            arguments.clear()
            arguments.append(it)
          }
      }
    }
  }

  private class IndexedText {
    private val unindexed = StringBuilder()
    private val indexed = sortedMapOf<Int, StringBuilder>()

    fun append(index: Int?, delta: String) {
      if (index == null) unindexed.append(delta)
      else indexed.getOrPut(index) { StringBuilder() }.append(delta)
    }

    fun set(index: Int?, value: String) {
      if (index == null) {
        unindexed.clear()
        unindexed.append(value)
        indexed.clear()
      } else {
        indexed[index] = StringBuilder(value)
      }
    }

    fun build(): String = buildString {
      append(unindexed)
      for (part in indexed.values) append(part)
    }
  }
}
