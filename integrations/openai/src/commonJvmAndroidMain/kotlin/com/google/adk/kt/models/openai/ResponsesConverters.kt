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
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.tools.toJsonSchema
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.UsageMetadata
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val responsesLogger = LoggerFactory.getLogger(Responses::class)

private val warnedResponsesSampling = AtomicBoolean()
/** One-shot warning flag for dropped non-function tools; internal for testing. */
internal val warnedResponsesTools = AtomicBoolean()
/** One-shot warning flag for ignored thinking settings; internal for testing. */
internal val warnedResponsesThinking = AtomicBoolean()
/** One-shot warning flag for dropped stop sequences; internal for testing. */
internal val warnedResponsesStop = AtomicBoolean()
/** One-shot warning flag for dropped assistant media; internal for testing. */
internal val warnedResponsesAssistantMedia = AtomicBoolean()
/** One-shot warning flag for dropped function-response media; internal for testing. */
internal val warnedResponsesToolMedia = AtomicBoolean()

private val VALID_CALL_ID = Regex("[a-zA-Z0-9_-]+")

private val SUPPORTED_TOOL_IMAGE_MIME_TYPES =
  setOf("image/jpeg", "image/png", "image/gif", "image/webp")

private val SUPPORTED_TOOL_FILE_MIME_TYPES = setOf("application/pdf")

private const val REFUSAL_PREFIX = "OpenAI refusal: "

/** Builds a Responses API request from an ADK [LlmRequest]. The client sets `stream`. */
internal fun LlmRequest.toResponsesRequest(modelName: String): ResponsesRequest {
  val toolCallIds = ResponsesCallIds(contents)
  val input = buildList {
    // Leading developer message stays prompt-cacheable, unlike top-level `instructions`.
    config.systemInstruction?.textContent()?.let { add(inputMessage("developer", it)) }
    for (content in contents) addAll(content.toResponsesInputItems(toolCallIds))
  }
  val tools =
    config.tools
      .orEmpty()
      .flatMap { it.functionDeclarations.orEmpty() }
      .map { it.toResponsesTool() }
      .ifEmpty { null }
  if (config.tools.orEmpty().any { it.copy(functionDeclarations = null) != Tool() }) {
    responsesLogger.warnOnce(warnedResponsesTools) {
      "Responses API sends only function tools; dropping the others."
    }
  }
  val thinking = config.thinkingConfig
  if (thinking?.thinkingLevel != null || thinking?.thinkingBudget != null) {
    responsesLogger.warnOnce(warnedResponsesThinking) {
      "Responses API does not send a thinking level or budget."
    }
  }
  if (!config.stopSequences.isNullOrEmpty()) {
    responsesLogger.warnOnce(warnedResponsesStop) {
      "Responses API does not support stop sequences; dropping them."
    }
  }
  val reasoning = REASONING_MODEL.containsMatchIn(modelName)
  fun Float?.dropIfRejected(): Float? =
    unlessRejected(reasoning, warned = warnedResponsesSampling, logger = responsesLogger)
  return ResponsesRequest(
    model = modelName,
    input = input,
    tools = tools,
    toolChoice = if (tools != null) config.toolConfig.toToolChoiceOrNull() else null,
    text = config.toResponsesTextConfig(),
    temperature = config.temperature.dropIfRejected(),
    topP = config.topP.dropIfRejected(),
    maxOutputTokens = config.maxOutputTokens,
  )
}

@OptIn(FrameworkInternalApi::class)
private fun GenerateContentConfig.toResponsesTextConfig(): ResponsesTextConfig? {
  val schema = responseSchema
  return when {
    schema != null ->
      ResponsesTextConfig(
        ResponsesTextFormat(
          type = "json_schema",
          name = schema.strictSchemaName(),
          schema = schema.toJsonSchema().toStrictSchema(),
          strict = true,
        )
      )
    responseMimeType == "application/json" ->
      ResponsesTextConfig(ResponsesTextFormat(type = "json_object"))
    else -> null
  }
}

private fun FunctionDeclaration.toResponsesTool(): ResponsesFunctionTool {
  require(name.isNotEmpty()) { "FunctionDeclaration must have a name." }
  return ResponsesFunctionTool(
    name = name,
    description = description,
    parameters = parametersJsonSchema(),
  )
}

private fun Content.toResponsesInputItems(toolCallIds: ResponsesCallIds): List<JsonObject> {
  val responsesRole =
    when {
      role.equals(Role.MODEL, ignoreCase = true) || role.equals("assistant", ignoreCase = true) ->
        "assistant"
      role.equals(Role.SYSTEM, ignoreCase = true) -> "system"
      role.equals("developer", ignoreCase = true) -> "developer"
      else -> "user"
    }
  val items = mutableListOf<JsonObject>()
  val messageParts = mutableListOf<JsonObject>()

  fun flushMessageParts() {
    if (messageParts.isNotEmpty()) {
      items += inputMessage(responsesRole, JsonArray(messageParts.toList()))
      messageParts.clear()
    }
  }

  for (part in parts) {
    val functionResponse = part.functionResponse
    val functionCall = part.functionCall
    val chatText = part.chatText()
    val inlineData = part.inlineData
    val fileData = part.fileData
    when {
      functionResponse != null -> {
        flushMessageParts()
        items +=
          JsonObject(
            mapOf(
              "type" to JsonPrimitive("function_call_output"),
              "call_id" to
                JsonPrimitive(toolCallIds.forResult(functionResponse.id, functionResponse.name)),
              "output" to functionResponse.toResponsesOutput(),
            )
          )
      }
      functionCall != null -> {
        flushMessageParts()
        items +=
          JsonObject(
            mapOf(
              "type" to JsonPrimitive("function_call"),
              "call_id" to JsonPrimitive(toolCallIds.forCall(functionCall.id, functionCall.name)),
              "name" to JsonPrimitive(functionCall.name),
              "arguments" to JsonPrimitive(Json.toJsonString(functionCall.args)),
            )
          )
      }
      // Responses rejects synthetic reasoning item ids, so replayed thoughts are omitted.
      part.thought == true -> flushMessageParts()
      chatText != null -> {
        if (responsesRole == "assistant") {
          flushMessageParts()
          items += inputMessage("assistant", JsonPrimitive(chatText))
        } else {
          messageParts += inputText(chatText)
        }
      }
      (inlineData != null || fileData != null) && responsesRole == "assistant" ->
        responsesLogger.warnOnce(warnedResponsesAssistantMedia) {
          "Responses API does not support media in assistant turns; dropping it."
        }
      inlineData != null -> messageParts += inlineData.toResponsesContentPart()
      fileData != null -> messageParts += fileData.toResponsesContentPart()
    }
  }
  flushMessageParts()
  return items
}

private fun inputMessage(role: String, content: JsonElement): JsonObject =
  JsonObject(
    mapOf("type" to JsonPrimitive("message"), "role" to JsonPrimitive(role), "content" to content)
  )

private fun inputText(text: String): JsonObject =
  JsonObject(mapOf("type" to JsonPrimitive("input_text"), "text" to JsonPrimitive(text)))

private fun FunctionResponse.toResponsesOutput(): JsonElement {
  val attachments = parts.mapNotNull { it.toResponsesAttachmentOrNull() }
  val text = response.toResponsesToolResultText()
  if (attachments.isEmpty()) return JsonPrimitive(text)
  return JsonArray(
    buildList {
      if (response.isNotEmpty() && text.isNotEmpty()) {
        add(inputText(text))
      }
      addAll(attachments)
    }
  )
}

/**
 * Renders a tool result map as Responses output text: flattens MCP `content` text lists when no
 * sibling keys (other than `isError = false`) are present, unwraps `{"content": "..."}` and
 * non-null `{"result": value}`, and JSON-encodes anything else.
 */
private fun Map<String, Any?>.toResponsesToolResultText(): String {
  val content = this["content"]
  val result = this["result"]
  return when {
    (keys - setOf("content", "isError")).isEmpty() &&
      this["isError"] != true &&
      content is List<*> &&
      content.isNotEmpty() ->
      content.joinToString("\n") { item ->
        if (item is Map<*, *> && item["type"] == "text" && item["text"] != null) {
          item["text"].toString()
        } else {
          item as? String ?: Json.toJsonString(item)
        }
      }
    keys == setOf("content") && content is String && content.isNotEmpty() -> content
    keys == setOf("result") && result != null -> result as? String ?: Json.toJsonString(result)
    else -> Json.toJsonString(this)
  }
}

private fun FunctionResponsePart.toResponsesAttachmentOrNull(): JsonObject? {
  val blob = inlineData
  val file = fileData
  val attachment =
    when {
      blob != null -> {
        val mime = blob.mimeType.normalizedMediaType()
        blob.data
          ?.takeIf { it.isNotEmpty() && mime.isSupportedToolInlineMime() }
          ?.let { inlineDataToResponsesContentPart(it, mime, blob.displayName) }
      }
      file != null ->
        file.fileUri
          ?.ifBlank { null }
          ?.takeIf { file.mimeType.normalizedMediaType().isSupportedToolFileMime() }
          ?.let { fileUriToResponsesContentPart(it, file.mimeType, allowGs = false) }
      else -> null
    }
  if (attachment == null) {
    responsesLogger.warnOnce(warnedResponsesToolMedia) {
      "Responses API drops unsupported or empty function-response attachments."
    }
  }
  return attachment
}

// Tool results stay in history, so only OpenAI-supported MIME types are forwarded inline.
private fun String?.isSupportedToolInlineMime(): Boolean =
  this in SUPPORTED_TOOL_IMAGE_MIME_TYPES || this in SUPPORTED_TOOL_FILE_MIME_TYPES

// Untyped file refs (e.g. OpenAI file IDs or URLs without a MIME type) pass through to the server.
private fun String?.isSupportedToolFileMime(): Boolean = this == null || isSupportedToolInlineMime()

private fun Blob.toResponsesContentPart(): JsonObject {
  val bytes = requireNotNull(data) { "Inline data part must contain bytes for Responses API." }
  return inlineDataToResponsesContentPart(bytes, mimeType, displayName)
}

private fun inlineDataToResponsesContentPart(
  bytes: ByteArray,
  mimeType: String?,
  displayName: String?,
): JsonObject {
  val encoded = Base64.getEncoder().encodeToString(bytes)
  val normalizedMime = mimeType.normalizedMediaType()
  if (normalizedMime?.startsWith("image/") == true) {
    return JsonObject(
      mapOf(
        "type" to JsonPrimitive("input_image"),
        "detail" to JsonPrimitive("auto"),
        "image_url" to JsonPrimitive("data:$normalizedMime;base64,$encoded"),
      )
    )
  }
  val mime = normalizedMime ?: "application/octet-stream"
  val filename =
    displayName?.ifBlank { null }
      ?: if (mime == "application/pdf") "inline_data.pdf" else "inline_data"
  return JsonObject(
    mapOf(
      "type" to JsonPrimitive("input_file"),
      "filename" to JsonPrimitive(filename),
      "file_data" to JsonPrimitive("data:$mime;base64,$encoded"),
    )
  )
}

private fun FileData.toResponsesContentPart(): JsonObject {
  val uri =
    requireNotNull(fileUri?.ifBlank { null }) {
      "File data part must have a non-blank fileUri for Responses API."
    }
  return fileUriToResponsesContentPart(uri, mimeType)
    ?: throw IllegalArgumentException("Unsupported fileUri scheme for Responses API.")
}

private fun fileUriToResponsesContentPart(
  uri: String,
  mimeType: String?,
  allowGs: Boolean = true,
): JsonObject? {
  val isImage = mimeType.normalizedMediaType()?.startsWith("image/") == true
  val isFileId = uri.startsWith("file-")
  val isUrl =
    uri.startsWith("https://", ignoreCase = true) ||
      uri.startsWith("http://", ignoreCase = true) ||
      (allowGs && uri.startsWith("gs://", ignoreCase = true))
  if (!isFileId && !isUrl) return null
  return if (isImage) {
    val key = if (isFileId) "file_id" else "image_url"
    JsonObject(
      mapOf(
        "type" to JsonPrimitive("input_image"),
        "detail" to JsonPrimitive("auto"),
        key to JsonPrimitive(uri),
      )
    )
  } else {
    val key = if (isFileId) "file_id" else "file_url"
    JsonObject(mapOf("type" to JsonPrimitive("input_file"), key to JsonPrimitive(uri)))
  }
}

/** Assembled parts from a response or stream, with whether any malformed tool call was dropped. */
internal data class OutputParts(val parts: List<Part>, val droppedMalformedCall: Boolean)

/** Converts a Responses API payload to an ADK [LlmResponse]. */
internal fun ResponsesResponse.toLlmResponse(
  fallbackModel: String? = null,
  fallbackCallId: (outputIndex: Int) -> String? = { null },
  fallbackOutput: (() -> OutputParts)? = null,
): LlmResponse {
  val responseOutput = output.orEmpty()
  val assembled =
    when {
      // Failed or cancelled turns drop output so callers never execute partial tool calls.
      status == "failed" || status == "cancelled" -> OutputParts(emptyList(), false)
      responseOutput.isEmpty() && fallbackOutput != null -> fallbackOutput()
      else -> {
        val parts = mutableListOf<Part>()
        var droppedMalformedCall = false
        for ((index, item) in responseOutput.withIndex()) {
          if (item.type == "function_call") {
            val incompleteCall =
              isIncompleteFunctionCall(
                itemStatus = item.status,
                responseStatus = status,
                isLastItem = index == responseOutput.lastIndex,
              )
            val resolvedId =
              item.callId?.ifEmpty { null } ?: fallbackCallId(index) ?: item.id?.ifEmpty { null }
            val part =
              if (incompleteCall || item.hasMalformedArguments) {
                null
              } else {
                functionCallPart(item.name, item.argumentsText, resolvedId, thoughtSignature = null)
              }
            if (part == null) droppedMalformedCall = true else parts += part
          } else {
            parts += item.messageOrReasoningParts()
          }
        }
        OutputParts(parts, droppedMalformedCall)
      }
    }
  val finishReason =
    status.toResponsesFinishReason(incompleteDetails, assembled.droppedMalformedCall)
  return LlmResponse(
    content =
      if (assembled.parts.isEmpty()) null else Content(role = Role.MODEL, parts = assembled.parts),
    usageMetadata = usage?.toUsageMetadata(),
    finishReason = finishReason,
    errorCode = finishReason?.takeIf { it != FinishReason.STOP }?.name,
    errorMessage = responsesErrorMessage(finishReason, status, error, incompleteDetails),
    modelVersion = model ?: fallbackModel,
  )
}

/** Returns true when a `function_call` item status indicates an incomplete or in-progress call. */
internal fun isIncompleteFunctionCall(itemStatus: String?): Boolean =
  itemStatus == "incomplete" || itemStatus == "in_progress"

/** Returns true when a `function_call` output item is still incomplete or truncated. */
internal fun isIncompleteFunctionCall(
  itemStatus: String?,
  responseStatus: String?,
  isLastItem: Boolean,
): Boolean =
  isIncompleteFunctionCall(itemStatus) ||
    (responseStatus == "incomplete" && isLastItem && itemStatus != "completed")

/** Converts a `message` or `reasoning` output item into ADK [Part]s. */
internal fun ResponsesOutputItem.messageOrReasoningParts(): List<Part> = buildList {
  when (type) {
    "message" -> {
      for (part in content) {
        when (part.type) {
          "output_text" -> part.text?.takeIf { it.isNotEmpty() }?.let { add(Part(text = it)) }
          "refusal" ->
            (part.refusal?.ifEmpty { null } ?: part.text?.ifEmpty { null })?.let {
              add(Part(text = REFUSAL_PREFIX + it))
            }
        }
      }
    }
    "reasoning" -> {
      val signature = encryptedContent?.ifEmpty { null }?.toByteArray(Charsets.UTF_8)
      val texts = (summary + content).mapNotNull { it.text?.takeIf { text -> text.isNotEmpty() } }
      if (texts.isNotEmpty()) {
        for (text in texts) add(Part(text = text, thought = true, thoughtSignature = signature))
      } else if (signature != null) {
        add(Part(thought = true, thoughtSignature = signature))
      }
    }
  }
}

private fun String?.toResponsesFinishReason(
  incompleteDetails: IncompleteDetails?,
  droppedMalformedCall: Boolean,
): FinishReason? {
  val reason =
    when (this) {
      "completed" -> FinishReason.STOP
      "incomplete" ->
        when (incompleteDetails?.reason) {
          "max_output_tokens",
          "max_tokens" -> FinishReason.MAX_TOKENS
          else -> FinishReason.OTHER
        }
      "failed",
      "cancelled" -> FinishReason.OTHER
      else -> null
    }
  val overridable = reason == null || reason == FinishReason.STOP
  return if (droppedMalformedCall && overridable) FinishReason.MALFORMED_FUNCTION_CALL else reason
}

private fun responsesErrorMessage(
  finishReason: FinishReason?,
  status: String?,
  error: OpenAiError?,
  incompleteDetails: IncompleteDetails?,
): String? =
  when (finishReason) {
    null,
    FinishReason.STOP -> null
    FinishReason.MALFORMED_FUNCTION_CALL -> "Responses API returned a malformed tool call"
    else -> {
      val detail =
        error?.type?.ifEmpty { null }
          ?: error?.code?.ifEmpty { null }
          ?: incompleteDetails?.reason?.ifEmpty { null }
      "Responses API status: ${status ?: finishReason}" + detail?.let { " ($it)" }.orEmpty()
    }
  }

private fun ResponsesUsage.toUsageMetadata(): UsageMetadata =
  UsageMetadata(
    promptTokenCount = inputTokens,
    candidatesTokenCount = outputTokens,
    totalTokenCount =
      totalTokens
        ?: if (inputTokens != null && outputTokens != null) inputTokens + outputTokens else null,
    thoughtsTokenCount = outputTokensDetails?.reasoningTokens,
    cachedContentTokenCount = inputTokensDetails?.cachedTokens,
  )

/** Pairs missing ids FIFO per name and remaps ids outside [VALID_CALL_ID] per request. */
private class ResponsesCallIds(contents: List<Content>) {
  private val remapped = mutableMapOf<String, String>()
  private val pendingByName = mutableMapOf<String, ArrayDeque<String>>()
  private val usedIds = mutableSetOf<String>()
  private var nextId = 0

  init {
    for (content in contents) {
      for (part in content.parts) {
        part.functionCall?.id?.takeIf { VALID_CALL_ID.matches(it) }?.let { usedIds += it }
        part.functionResponse?.id?.takeIf { VALID_CALL_ID.matches(it) }?.let { usedIds += it }
      }
    }
  }

  fun forCall(id: String?, name: String): String {
    if (!id.isNullOrEmpty()) return sanitizeExplicit(id)
    val assigned = nextUnusedId()
    pendingByName.getOrPut(name) { ArrayDeque() }.addLast(assigned)
    return assigned
  }

  fun forResult(id: String?, name: String): String {
    if (!id.isNullOrEmpty()) return sanitizeExplicit(id)
    return pendingByName[name]?.removeFirstOrNull() ?: nextUnusedId()
  }

  private fun sanitizeExplicit(id: String): String =
    if (VALID_CALL_ID.matches(id)) id else remapped.getOrPut(id) { nextUnusedId() }

  private fun nextUnusedId(): String {
    while (true) {
      val candidate = "call_sanitized_${nextId++}"
      if (usedIds.add(candidate)) return candidate
    }
  }
}
