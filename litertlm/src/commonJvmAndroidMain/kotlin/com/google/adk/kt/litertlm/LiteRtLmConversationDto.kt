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

package com.google.adk.kt.litertlm

import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.types.Content as AdkContent
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part as AdkPart
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type as AdkSchemaType
import com.google.ai.edge.litertlm.Content as LiteRtLmContent
import com.google.ai.edge.litertlm.Contents as LiteRtLmContents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Message as LiteRtLmMessage
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.Role as LiteRtLmRole
import com.google.ai.edge.litertlm.ToolCall as LiteRtLmToolCall
import com.google.ai.edge.litertlm.tool
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private val logger = LoggerFactory.getLogger(LiteRtLmModel::class)

// History is converted again on every request, so dropped tool media is reported once per process.
private val warnedToolResponseMedia = AtomicBoolean()

/**
 * Value-typed representation of the inputs a LiteRT-LM conversation is created from: it both keys
 * the conversation cache and maps on to the native [ConversationConfig] ([toConversationConfig]),
 * so a conversation is reused only when system instruction, history, and tools all match. Values
 * that lack structural equality -- byte payloads, and any non-scalar nested in a tool call's
 * arguments or a tool response -- compare by identity, which can only cause a safe cache miss,
 * never a wrong reuse.
 */
internal data class LiteRtLmConversationDto(
  val systemInstruction: List<LiteRtLmContent>?,
  val initialMessages: List<LiteRtLmMessageDto>,
  val toolDescriptions: List<String>,
)

/** Value-typed form of a LiteRT-LM [LiteRtLmMessage]: its role, mapped contents, and tool calls. */
internal data class LiteRtLmMessageDto(
  val role: LiteRtLmRole,
  val contents: List<LiteRtLmContent>,
  val toolCalls: List<LiteRtLmToolCall>,
)

/**
 * The media kinds an engine takes. Media a tool attached that the engine can't take is dropped,
 * since it stays in the history and would fail every later turn.
 */
internal data class MediaSupport(val images: Boolean = true, val audio: Boolean = true) {
  fun accepts(content: LiteRtLmContent): Boolean =
    when (content) {
      is LiteRtLmContent.ImageBytes -> images
      is LiteRtLmContent.AudioBytes -> audio
      else -> false
    }
}

/** Translates this request's [history] and config into the cache-keyable DTO. */
internal fun LlmRequest.toConversationDto(
  history: List<AdkContent>,
  media: MediaSupport,
): LiteRtLmConversationDto =
  LiteRtLmConversationDto(
    systemInstruction = config.systemInstruction?.parts?.mapNotNull { mapPartToContent(it) },
    initialMessages = history.flatMap { it.toLiteRtLmMessageDtos(media) },
    toolDescriptions =
      config.tools
        ?.flatMap { it.functionDeclarations.orEmpty() }
        ?.map { ManualOpenApiTool(it).getToolDescriptionJsonString() }
        .orEmpty(),
  )

/** Builds the native [ConversationConfig] this DTO describes. */
internal fun LiteRtLmConversationDto.toConversationConfig(): ConversationConfig =
  // A call that omits defaulted parameters fails to link on newer LiteRT-LM releases.
  ConversationConfig(
    systemInstruction = systemInstruction?.let { LiteRtLmContents.of(it) },
    initialMessages = initialMessages.map { it.toLiteRtLmMessage() },
    tools = toolDescriptions.map { tool(JsonOpenApiTool(it)) },
    samplerConfig = null,
    automaticToolCalling = false,
    channels = null,
    extraContext = emptyMap(),
    loraConfig = null,
    prefillPrefaceOnInit = false,
    maxOutputToken = null,
    thinkingConfig = null,
    enableResponseFormat = false,
  )

/**
 * Splits this request into the key of the conversation to send its last turn on and the message to
 * send. LiteRT-LM replies to every message it is sent, so when that turn maps to a tool message and
 * then a user message, the tool message joins the history instead and a new conversation is built.
 */
internal fun LlmRequest.toConversationTurn(
  media: MediaSupport
): Pair<LiteRtLmConversationDto, LiteRtLmMessage> {
  val lastTurn = requireNotNull(contents.lastOrNull()) { "Empty request contents" }
  val messages = lastTurn.toLiteRtLmMessageDtos(media)
  val history = toConversationDto(contents.dropLast(1), media)
  return Pair(
    history.copy(initialMessages = history.initialMessages + messages.dropLast(1)),
    messages.last().toLiteRtLmMessage(),
  )
}

/**
 * Maps an ADK content to LiteRT-LM messages. Function responses become a tool message, which model
 * templates render as tool responses only, so the turn's other parts and the media its tools
 * attached follow in a user message.
 */
private fun AdkContent.toLiteRtLmMessageDtos(media: MediaSupport): List<LiteRtLmMessageDto> {
  val toolResponses = parts.mapNotNull { part ->
    part.functionResponse?.let { LiteRtLmContent.ToolResponse(it.name, it.response) }
  }
  if (toolResponses.isEmpty()) return listOf(toLiteRtLmMessageDto())
  val toolMessage = LiteRtLmMessageDto(LiteRtLmRole.TOOL, toolResponses, emptyList())
  val followUp = parts.flatMap { part ->
    part.functionResponse?.mediaContents(media) ?: listOfNotNull(mapPartToContent(part))
  }
  return if (followUp.isEmpty()) {
    listOf(toolMessage)
  } else {
    listOf(toolMessage, LiteRtLmMessageDto(LiteRtLmRole.USER, followUp, emptyList()))
  }
}

private fun AdkContent.toLiteRtLmMessageDto(): LiteRtLmMessageDto {
  val role =
    when (role) {
      "user" -> LiteRtLmRole.USER
      "model" -> LiteRtLmRole.MODEL
      "system" -> LiteRtLmRole.SYSTEM
      "tool" -> LiteRtLmRole.TOOL
      else -> LiteRtLmRole.USER
    }
  val contents = parts.mapNotNull { mapPartToContent(it) }
  // Only a model message carries tool calls; the runtime ignores them on other roles.
  val toolCalls =
    if (role == LiteRtLmRole.MODEL) {
      parts.mapNotNull { part ->
        part.functionCall?.let { fc -> LiteRtLmToolCall(fc.name, fc.args) }
      }
    } else {
      emptyList()
    }
  return LiteRtLmMessageDto(role, contents, toolCalls)
}

private fun LiteRtLmMessageDto.toLiteRtLmMessage(): LiteRtLmMessage {
  val contents = LiteRtLmContents.of(contents)
  return when (role) {
    LiteRtLmRole.USER -> LiteRtLmMessage.user(contents)
    LiteRtLmRole.SYSTEM -> LiteRtLmMessage.system(contents)
    LiteRtLmRole.TOOL -> LiteRtLmMessage.tool(contents)
    LiteRtLmRole.MODEL -> LiteRtLmMessage.model(contents, toolCalls)
  }
}

private fun mapPartToContent(part: AdkPart): LiteRtLmContent? {
  // Use local variables to enable smart casts on properties from other module
  val text = part.text
  val inlineData = part.inlineData
  val fileData = part.fileData

  return when {
    text != null -> LiteRtLmContent.Text(text)
    inlineData != null -> mapInlineDataToContent(inlineData.mimeType, inlineData.data)
    fileData != null -> {
      val mimeType = fileData.mimeType.orEmpty().lowercase()
      val path = fileData.fileUri.orEmpty()
      when {
        mimeType.startsWith("image/") -> LiteRtLmContent.ImageFile(path)
        mimeType.startsWith("audio/") -> LiteRtLmContent.AudioFile(path)
        else -> null
      }
    }
    else -> null // functionCall and functionResponse are handled separately
  }
}

private fun mapInlineDataToContent(mimeType: String?, data: ByteArray?): LiteRtLmContent? {
  val normalizedMimeType = mimeType.orEmpty().lowercase(Locale.ROOT)
  val bytes = data ?: byteArrayOf()
  return when {
    normalizedMimeType.startsWith("image/") -> LiteRtLmContent.ImageBytes(bytes)
    normalizedMimeType.startsWith("audio/") -> LiteRtLmContent.AudioBytes(bytes)
    else -> null
  }
}

/**
 * The inline images and audio a tool attached to this response that the engine takes. Files and
 * other media are dropped with a one-time warning, since a file URI need not be a path it can read.
 */
private fun FunctionResponse.mediaContents(media: MediaSupport): List<LiteRtLmContent> =
  parts.orEmpty().mapNotNull { attached ->
    val blob = attached.inlineData?.takeIf { it.data != null }
    // An attachment without data has nothing to send.
    if (blob == null && attached.fileData == null) return@mapNotNull null
    val content = blob?.let { mapInlineDataToContent(it.mimeType, it.data) }?.takeIf(media::accepts)
    if (
      (content == null || attached.fileData != null) &&
        warnedToolResponseMedia.compareAndSet(false, true)
    ) {
      logger.warn {
        "LiteRT-LM drops function-response files and media the engine cannot take; it sends" +
          " inline images and audio only."
      }
    }
    content
  }

// --- Tool adapters ---

// The conversation is built with automaticToolCalling = false, so LiteRT-LM returns tool calls to
// ADK rather than executing them; these adapters describe tools but are never executed here.
private fun toolsDispatchedByAdk(): Nothing =
  throw UnsupportedOperationException("LiteRT-LM tools are dispatched by ADK, not executed here")

/** [OpenApiTool] that serializes an ADK [FunctionDeclaration] to the tool description JSON. */
internal class ManualOpenApiTool(private val declaration: FunctionDeclaration) : OpenApiTool {
  override fun execute(paramsJsonString: String): String = toolsDispatchedByAdk()

  override fun getToolDescriptionJsonString(): String {
    val tool = mutableMapOf<String, Any>()
    tool["name"] = declaration.name
    tool["description"] = declaration.description
    declaration.parameters?.let { params -> tool["parameters"] = params.toMap() }
    // Describing what the tool returns helps the model decide whether to call it at all, and this
    // description is plain JSON, so there is nothing stopping it carrying the response schema.
    declaration.response?.let { response -> tool["response"] = response.toMap() }
    return Json.toJsonString(tool)
  }
}

/**
 * [OpenApiTool] carrying a precomputed tool description JSON, for rebuilding tools from the DTO.
 */
private class JsonOpenApiTool(private val descriptionJson: String) : OpenApiTool {
  override fun execute(paramsJsonString: String): String = toolsDispatchedByAdk()

  override fun getToolDescriptionJsonString(): String = descriptionJson
}

internal fun Schema.toMap(): Map<String, Any> {
  val map = mutableMapOf<String, Any>()

  type?.let { t ->
    val typeName =
      when (t) {
        AdkSchemaType.OBJECT -> "object"
        AdkSchemaType.STRING -> "string"
        AdkSchemaType.INTEGER -> "integer"
        AdkSchemaType.NUMBER -> "number"
        AdkSchemaType.BOOLEAN -> "boolean"
        AdkSchemaType.ARRAY -> "array"
        AdkSchemaType.NULL -> "null"
        // A schema carrying only `anyOf` has no type of its own; naming one here would sit next
        // to the alternatives and contradict them.
        else -> if (anyOf != null) null else "string"
      }
    typeName?.let { map["type"] = it }
  }

  description?.let { map["description"] = it }
  properties?.let { props -> map["properties"] = props.mapValues { (_, schema) -> schema.toMap() } }
  items?.let { map["items"] = it.toMap() }
  required?.let { map["required"] = it }
  enum?.let { map["enum"] = it }
  // The tool description is plain JSON rather than a typed backend schema, so every constraint a
  // caller can express is emitted verbatim under its JSON Schema name.
  format?.let { map["format"] = it }
  nullable?.let { map["nullable"] = it }
  default?.let { map["default"] = it }
  anyOf?.let { schemas -> map["anyOf"] = schemas.map { it.toMap() } }
  title?.let { map["title"] = it }
  pattern?.let { map["pattern"] = it }
  minimum?.let { map["minimum"] = it }
  maximum?.let { map["maximum"] = it }
  minLength?.let { map["minLength"] = it }
  maxLength?.let { map["maxLength"] = it }
  minItems?.let { map["minItems"] = it }
  maxItems?.let { map["maxItems"] = it }
  minProperties?.let { map["minProperties"] = it }
  maxProperties?.let { map["maxProperties"] = it }

  return map
}
