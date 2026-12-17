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
@file:OptIn(ExperimentalGenAiApi::class)

package com.google.adk.kt.mlkit

import androidx.core.net.toUri
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall as AdkFunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.ThinkingLevel
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.Type
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.common.FunctionCall as MlKitFunctionCall
import com.google.mlkit.genai.prompt.Candidate
import com.google.mlkit.genai.prompt.Content as MlKitContent
import com.google.mlkit.genai.prompt.FunctionCallPart
import com.google.mlkit.genai.prompt.FunctionResponsePart
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerateContentResponse
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.schema.tools.FunctionDeclaration as MlKitFunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema as MlKitFunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import java.util.concurrent.atomic.AtomicBoolean

/** Separator between grouped text segments and system-instruction parts. */
internal const val instructionSeparator = "\n\n"

private fun String?.isImageMimeType(): Boolean = this?.startsWith("image/") == true

/** Converts an ADK [Part] to an ML Kit [ImagePart], or `null` if it is not an image. */
internal fun Part.toImagePartOrNull(): ImagePart? {
  val inlineData = inlineData
  val fileData = fileData
  return when {
    inlineData != null && inlineData.mimeType.isImageMimeType() ->
      inlineData.data?.let { ImagePart(it) }
    fileData != null && fileData.mimeType.isImageMimeType() ->
      fileData.fileUri?.let { ImagePart(it.toUri()) }
    else -> null
  }
}

/** Returns the request's own system instruction text, or `null` if none is set. */
internal fun LlmRequest.systemInstructionText(): String? =
  config.systemInstruction
    ?.parts
    ?.mapNotNull { it.text }
    ?.joinToString(instructionSeparator)
    ?.takeIf { it.isNotEmpty() }

/** Utility functions for converting between ADK and ML Kit request and response formats. */
internal object GenaiPromptConversions {
  private val logger = LoggerFactory.getLogger(GenaiPromptConversions::class)

  // History is converted again on every request, so dropped tool media is reported once.
  internal val warnedToolResponseMedia = AtomicBoolean()

  /**
   * Guidance prepended to the system instruction for multi-turn requests that carry role markers.
   */
  private val multiTurnSystemInstruction =
    "The conversation history below prefixes each turn with a role marker, \"[user]:\" or " +
      "\"[model]:\". The markers only label who spoke. Two rules about them are absolute:\n" +
      "1. Never write a marker yourself: your reply must not begin with \"[model]:\", and must " +
      "not contain \"[user]:\" or \"[model]:\" anywhere.\n" +
      "2. Write only your own reply: never continue the transcript with another turn, and never " +
      "reproduce an earlier turn unless the user asks you to quote or summarize it."

  /** Whether this request declares functions or carries function calls or responses. */
  private fun LlmRequest.usesFunctionCalling(): Boolean =
    config.tools.orEmpty().any { !it.functionDeclarations.isNullOrEmpty() } ||
      contents.any { content ->
        content.parts.any { it.functionCall != null || it.functionResponse != null }
      }

  /** Whether each turn keeps its native role instead of using a `[role]:` marker. */
  private fun LlmRequest.usesNativeRoles(): Boolean {
    return usesFunctionCalling()
  }

  /**
   * Converts an [LlmRequest] to a [GenerateContentRequest].
   *
   * When the request uses function calling, each turn keeps its native role, function declarations
   * become tools, and function calls and responses in history become native parts. AICore applies
   * per-turn roles only to these requests and to requests that use its session cache, so any other
   * multi-turn request prefixes each turn's text with a `[role]:` marker and prepends
   * [multiTurnSystemInstruction].
   */
  internal fun LlmRequest.toGenerateContentRequest(): GenerateContentRequest {
    val nativeRoles = usesNativeRoles()
    val roleMarkers = !nativeRoles && contents.size > 1
    val mlKitContents = contents.mapNotNull {
      it.toMlKitContent(nativeRole = nativeRoles, roleMarker = roleMarkers)
    }

    // ML Kit requires at least one content; fall back to an empty text prompt.
    val requestContents = mlKitContents.ifEmpty {
      listOf(MlKitContent.builder().addPart(TextPart("")).build())
    }

    // Multi-turn requests with role markers get the guidance that explains the markers.
    val systemText =
      listOfNotNull(multiTurnSystemInstruction.takeIf { roleMarkers }, systemInstructionText())
        .joinToString(instructionSeparator)
        .takeIf { it.isNotEmpty() }

    val tools = config.tools.orEmpty()
    tools.forEach { it.logUnsupportedToolKinds() }
    val declarations = tools.flatMap { it.functionDeclarations.orEmpty() }.map { it.toMlKit() }

    val builder = GenerateContentRequest.Builder(requestContents)

    builder.apply {
      config.temperature?.let { temperature = it }
      config.topK?.let { topK = it }
      config.candidateCount?.let { candidateCount = it }
      config.maxOutputTokens?.let { maxOutputTokens = it }
      systemText?.let { systemInstruction = SystemInstruction(it) }
      enableThinking = config.thinkingConfig.enablesThinking()
      if (declarations.isNotEmpty()) dynamicTools = declarations
    }

    if (config.toolConfig?.functionCallingConfig != null) {
      // Debug, not warn: a config-level fact that would otherwise be logged on every request.
      logger.debug {
        "Ignoring config.toolConfig.functionCallingConfig: the ML Kit Prompt API has no tool " +
          "configuration, so allowedFunctionNames and streamFunctionCallArguments have no effect."
      }
    }

    return builder.build()
  }

  /** Logs the built-in tools the on-device model cannot run. */
  private fun Tool.logUnsupportedToolKinds() {
    val unsupported = buildList {
      if (googleSearch != null) add("googleSearch")
      if (googleMaps != null) add("googleMaps")
      if (retrieval != null) add("retrieval")
      if (urlContext != null) add("urlContext")
      if (codeExecution != null) add("codeExecution")
    }
    if (unsupported.isNotEmpty()) {
      // Debug, not warn: a config-level fact that would otherwise be logged on every request.
      logger.debug {
        "Ignoring built-in tools $unsupported: the ML Kit Prompt API only accepts function " +
          "declarations."
      }
    }
  }

  /**
   * Maps an ADK [Content] turn to an ML Kit [MlKitContent], or returns `null` if nothing is left to
   * send.
   *
   * Parts preserve their order: consecutive text parts are joined with "\n\n", and image,
   * function-call, and function-response parts keep their position relative to the text. With
   * [nativeRole], the turn's role is set natively; with [roleMarker], the turn starts with a
   * `[role]:` marker instead.
   */
  private fun Content.toMlKitContent(nativeRole: Boolean, roleMarker: Boolean): MlKitContent? {
    val builder = MlKitContent.builder()
    if (nativeRole) builder.setRole(mlKitRole())

    val textGroup = StringBuilder()
    var addedPart = false
    // The `[role]:` marker to attach to the start of the turn; consumed once emitted.
    var pendingMarker = if (roleMarker) "[${role ?: Role.USER}]:" else null

    fun flushText() {
      if (textGroup.isEmpty()) return
      val marker = pendingMarker
      pendingMarker = null
      builder.addPart(TextPart(if (marker != null) "$marker $textGroup" else textGroup.toString()))
      textGroup.setLength(0)
      addedPart = true
    }

    for (part in parts) {
      val text = part.text
      val functionCall = part.functionCall
      val functionResponse = part.functionResponse

      // ML Kit Part has no thought flag: skip thoughts; keep calls/responses the model expects.
      val isThought = part.thought == true
      if (isThought && functionCall == null && functionResponse == null) continue

      if (!text.isNullOrEmpty() && !isThought) {
        if (textGroup.isNotEmpty()) textGroup.append(instructionSeparator)
        textGroup.append(text)
        continue
      }

      // Decoded only here, so a dropped thought image or a text part never builds a bitmap.
      val mlKitPart =
        part.toImagePartOrNull()
          ?: functionCall?.let { FunctionCallPart(it.toMlKit()) }
          ?: functionResponse?.let {
            warnIfDropsMedia(it)
            FunctionResponsePart(id = it.id, name = it.name, response = it.response)
          }
          ?: continue
      flushText()
      pendingMarker?.let {
        pendingMarker = null
        builder.addPart(TextPart(it))
      }
      builder.addPart(mlKitPart)
      addedPart = true
    }
    flushText()

    return if (addedPart) builder.build() else null
  }

  /** Warns once that the media a tool response carries is not sent. */
  private fun warnIfDropsMedia(response: FunctionResponse) {
    if (response.parts.none { it.inlineData != null || it.fileData != null }) return
    if (warnedToolResponseMedia.compareAndSet(false, true)) {
      logger.warn { "ML Kit drops media attached to function responses." }
    }
  }

  /** This turn's native ML Kit role; ML Kit has no system role for history, so it gets `user`. */
  private fun Content.mlKitRole(): Int =
    when (role) {
      Role.MODEL -> MlKitContent.Role.MODEL
      Role.SYSTEM -> {
        logger.warn {
          "ML Kit has no system role for conversation history, so a system turn is sent as a " +
            "user turn; use LlmRequest.config.systemInstruction instead."
        }
        MlKitContent.Role.USER
      }
      else -> MlKitContent.Role.USER
    }

  private fun FunctionDeclaration.toMlKit(): MlKitFunctionDeclaration {
    return MlKitFunctionDeclaration(
      name = name,
      description = description,
      parameters = parameters?.toMlKit(),
      responseSchema = response?.toMlKit(),
    )
  }

  /**
   * Converts an ADK [Schema] to an ML Kit [MlKitFunctionSchema], forwarding every field ML Kit
   * supports. [Schema.default] is appended to the description and [Schema.additionalProperties] is
   * dropped, as neither has an ML Kit counterpart.
   */
  private fun Schema.toMlKit(): MlKitFunctionSchema {
    return MlKitFunctionSchema(
      type = toMlKitType(),
      description = descriptionWithDefault(),
      properties = properties?.mapValues { (_, schema) -> schema.toMlKit() },
      required = required,
      enum = enum,
      format = format,
      nullable = nullable,
      items = items?.toMlKit(),
      minItems = minItems,
      maxItems = maxItems,
      minimum = minimum,
      maximum = maximum,
      minLength = minLength,
      maxLength = maxLength,
      pattern = pattern,
      anyOf = anyOf?.map { it.toMlKit() },
      title = title,
      minProperties = minProperties,
      maxProperties = maxProperties,
    )
  }

  /**
   * Returns [Schema.description] with a note for [Schema.default], which ML Kit's schema cannot
   * represent.
   */
  private fun Schema.descriptionWithDefault(): String? {
    val base = description?.takeIf { it.isNotEmpty() }
    val defaultNote = default?.let { "Default: $it." }
    return listOfNotNull(base, defaultNote).joinToString(" ").ifEmpty { null }
  }

  /** Maps this schema's ADK [Type] to the matching ML Kit [FunctionType] constant. */
  private fun Schema.toMlKitType(): Int =
    when (type) {
      Type.STRING -> FunctionType.STRING
      Type.NUMBER -> FunctionType.NUMBER
      Type.INTEGER -> FunctionType.INTEGER
      Type.BOOLEAN -> FunctionType.BOOLEAN
      Type.ARRAY -> FunctionType.ARRAY
      Type.OBJECT -> FunctionType.OBJECT
      Type.NULL -> FunctionType.NULL
      // ML Kit requires a type; with none, infer OBJECT from properties, else UNSPECIFIED.
      Type.TYPE_UNSPECIFIED,
      null -> if (properties != null) FunctionType.OBJECT else FunctionType.UNSPECIFIED
    }

  /**
   * Whether ML Kit's thinking mode should be enabled for this [ThinkingConfig].
   *
   * ML Kit offers a single on/off switch, so thinking is on whenever a config is present, except
   * for `thinkingBudget = 0`, which is the genai encoding of DISABLED. An explicit positive token
   * budget and [ThinkingLevel] have no ML Kit equivalent and are ignored with a debug log.
   */
  private fun ThinkingConfig?.enablesThinking(): Boolean {
    if (this == null) return false
    val budget = thinkingBudget
    if (budget == 0) return false

    val unsupported =
      listOfNotNull(
        budget?.takeIf { it > 0 }?.let { "thinkingBudget=$it" },
        thinkingLevel
          ?.takeIf { it != ThinkingLevel.THINKING_LEVEL_UNSPECIFIED }
          ?.let { "thinkingLevel=$it" },
      )
    if (unsupported.isNotEmpty()) {
      // Debug, not warn: this fires on every request of an agent whose config is shared with a
      // cloud model, and the ignored fields are a config-level fact rather than a per-call problem.
      logger.debug {
        "ML Kit supports thinking as on or off only; ignoring ${unsupported.joinToString()}."
      }
    }
    return true
  }

  /**
   * Whether the caller asked for the model's thoughts to be returned, mirroring genai's
   * [ThinkingConfig.includeThoughts].
   */
  internal fun LlmRequest.includeThoughts(): Boolean =
    config.thinkingConfig?.includeThoughts == true

  /**
   * Converts a [GenerateContentResponse] to an [LlmResponse], including any function calls.
   *
   * Only the first candidate and the first thought are used, and the two are not necessarily
   * related: ML Kit sorts and dedupes candidates by score but leaves thoughts in their original
   * order, so above `candidateCount = 1` their pairing is not guaranteed.
   *
   * The thought is surfaced only when [includeThoughts] is set, so a request behaves the way the
   * same [ThinkingConfig] would on a cloud model.
   */
  internal fun GenerateContentResponse.toLlmResponse(includeThoughts: Boolean): LlmResponse {
    if (candidates.size > 1) {
      logger.warn {
        "Multiple candidates present in GenerateContentResponse. Only the first one will be used in the LlmResponse."
      }
    }

    val candidate = candidates.firstOrNull()
    val response =
      buildLlmResponse(
        text = candidate?.text,
        mlKitFinishReason = candidate?.finishReason,
        hasThoughtProcess = thoughtProcess.isNotEmpty(),
        thoughtText =
          selectThoughtText(thoughtProcess.map { it.text }, candidates.size, includeThoughts),
        functionCalls = candidate?.functionCalls.orEmpty(),
      )
    return response
  }

  /**
   * The thought belonging to the candidate this response surfaces, or `null` when there is none,
   * the caller did not ask for one, or it cannot be told apart from another candidate's.
   *
   * AI Core emits one thought per candidate, but ML Kit sorts and dedupes the candidates by score
   * while leaving the thoughts in their original order, and exposes neither the score nor the
   * original index. So with more than one thought there is no way to tell which belongs to the
   * candidate we surface, and attaching the wrong reasoning to an answer is worse than attaching
   * none.
   *
   * Takes plain strings rather than a [GenerateContentResponse] so this gate stays unit-testable:
   * the published ML Kit artifact hides the factories that would build one, so a test running
   * against that artifact cannot fabricate a thought-bearing response.
   */
  internal fun selectThoughtText(
    thoughtTexts: List<String>,
    candidateCount: Int,
    includeThoughts: Boolean,
  ): String? {
    if (!includeThoughts) return null
    if (candidateCount > 1 || thoughtTexts.size > 1) {
      logger.warn {
        "Several candidates carry a thought; ML Kit does not say which belongs to the one surfaced, so no thought is returned."
      }
      return null
    }
    return thoughtTexts.firstOrNull()?.let(::withoutChannelHeader)?.takeIf { it.isNotEmpty() }
  }

  /**
   * Drops the `thought` line AI Core leaves at the top of its reasoning.
   *
   * Its control tokens wrap a channel as `<start>name\ncontent<end>`, and AI Core removes only the
   * tokens from streamed thoughts, leaving the `name` line in place. Streaming delivers the thought
   * in arbitrary pieces, so this only removes an exact prefix and never trims: a piece that splits
   * the header is left alone rather than mangled, and no space the aggregator needs is eaten.
   */
  private fun withoutChannelHeader(thought: String): String = thought.removePrefix("thought\n")

  /**
   * Builds an [LlmResponse] from an ML Kit candidate's fields, including any [functionCalls].
   *
   * A missing candidate (null [text] and no [functionCalls]) is treated as an error unless
   * [hasThoughtProcess] is true, because ML Kit streams thoughts as candidate-less chunks and an
   * error on those chunks would propagate into the aggregated final response.
   *
   * Takes plain values rather than a [GenerateContentResponse] so these rules remain unit-testable.
   */
  internal fun buildLlmResponse(
    text: String?,
    mlKitFinishReason: Int?,
    hasThoughtProcess: Boolean,
    thoughtText: String? = null,
    functionCalls: List<MlKitFunctionCall> = emptyList(),
  ): LlmResponse {
    val finishReason = mlKitFinishReason?.let {
      when (it) {
        Candidate.FinishReason.STOP -> FinishReason.STOP
        Candidate.FinishReason.MAX_TOKENS -> FinishReason.MAX_TOKENS
        else -> FinishReason.OTHER
      }
    }

    val parts = buildList {
      // Within one response the thought leads, so a reader meets the reasoning before its answer.
      if (thoughtText != null) add(Part(text = thoughtText, thought = true))
      // Candidate.text is "" (not null) for call-only responses, so omit empty text parts.
      if (!text.isNullOrEmpty()) add(Part(text = text))
      for (functionCall in functionCalls) {
        add(Part(functionCall = functionCall.toAdkFunctionCall()))
      }
    }

    val errorMessage =
      when {
        // Fail only on null text and no calls; empty text must report its finish reason.
        text == null && functionCalls.isEmpty() && !hasThoughtProcess -> "No candidates returned."
        finishReason != null && finishReason != FinishReason.STOP ->
          "Generation finished with reason: $finishReason"
        else -> null
      }

    return LlmResponse(
      content = parts.ifEmpty { null }?.let { Content(role = Role.MODEL, parts = it) },
      finishReason = finishReason,
      errorMessage = errorMessage,
    )
  }

  private fun MlKitFunctionCall.toAdkFunctionCall(): AdkFunctionCall {
    return AdkFunctionCall(
      name = name,
      args = arguments.mapValues { it.value.toAdkValue() },
      id = id,
    )
  }

  private fun FunctionArgValue.toAdkValue(): Any? {
    return when (this) {
      is FunctionArgValue.StringValue -> this.value
      is FunctionArgValue.BoolValue -> this.value
      is FunctionArgValue.IntValue -> this.value
      is FunctionArgValue.DoubleValue -> this.value
      is FunctionArgValue.LongValue -> this.value
      is FunctionArgValue.ListValue -> this.values.map { it.toAdkValue() }
      is FunctionArgValue.MapValue -> this.map.mapValues { it.value.toAdkValue() }
    }
  }

  private fun AdkFunctionCall.toMlKit(): MlKitFunctionCall {
    return MlKitFunctionCall(
      name = name,
      arguments = args.mapValues { it.value.toMlKitFunctionArgValue() },
      id = id,
    )
  }

  /** Maps one ADK function-call argument to its ML Kit [FunctionArgValue] equivalent. */
  private fun Any?.toMlKitFunctionArgValue(): FunctionArgValue {
    return when (this) {
      is String -> FunctionArgValue.StringValue(this)
      is Boolean -> FunctionArgValue.BoolValue(this)
      is Int -> FunctionArgValue.IntValue(this)
      is Double -> FunctionArgValue.DoubleValue(this)
      is Long -> FunctionArgValue.LongValue(this)
      is Float -> FunctionArgValue.DoubleValue(this.toDouble())
      is Short -> FunctionArgValue.IntValue(this.toInt())
      is Byte -> FunctionArgValue.IntValue(this.toInt())
      is List<*> -> FunctionArgValue.ListValue(this.map { it.toMlKitFunctionArgValue() })
      is Map<*, *> ->
        FunctionArgValue.MapValue(
          this.entries.associate { (k, v) -> k.toString() to v.toMlKitFunctionArgValue() }
        )
      null -> FunctionArgValue.StringValue("")
      else ->
        throw IllegalArgumentException(
          "Cannot map function argument of type ${this::class.simpleName} to the ML Kit Prompt " +
            "API: FunctionArgValue has no matching variant."
        )
    }
  }
}
