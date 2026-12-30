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

package com.google.adk.kt.mlkit

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.PartMediaResolution
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.ToolType
import com.google.adk.kt.types.UsageMetadata
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.prompt.FunctionCallPart
import com.google.mlkit.genai.prompt.FunctionResponsePart as MlKitFunctionResponsePart
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerateContentResponse
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart

/**
 * Helpers that format ML Kit GenAI and ADK request/response objects for tracing.
 *
 * All formatters use an explicit allowlist and write directly into a single [StringBuilder] instead
 * of copying ADK objects and delegating to `toString()`. This is fail-closed for newly added fields
 * and avoids expanding raw [ByteArray] payloads (such as [Blob.data], [Part.thoughtSignature], and
 * [GenerateContentConfig.continuationToken]) or invoking `toString()` on arbitrary map values.
 */
internal object GenaiPromptTracing {

  private const val MAX_MAP_KEYS = 32
  private const val MAX_IDENTIFIER_LENGTH = 64
  private const val MAX_TOOL_NAMES = 64
  private const val REDACTED = "[REDACTED]"
  private const val REDACTED_KEY = "[REDACTED_KEY]"

  private val ALLOWED_ROLES = setOf(Role.USER, Role.MODEL, Role.SYSTEM, "function", "tool")

  private val KNOWN_TOOL_TYPES =
    setOf(
      ToolType.TOOL_TYPE_UNSPECIFIED.value,
      ToolType.GOOGLE_SEARCH_WEB.value,
      ToolType.GOOGLE_SEARCH_IMAGE.value,
      ToolType.URL_CONTEXT.value,
      ToolType.GOOGLE_MAPS.value,
      ToolType.FILE_SEARCH.value,
    )

  @OptIn(ExperimentalGenAiApi::class)
  internal fun format(generateContentRequest: GenerateContentRequest): String {
    var textLength = 0
    var imageCount = 0
    var functionCallCount = 0
    var functionResponseCount = 0
    for (content in generateContentRequest.contents) {
      for (part in content.parts) {
        when (part) {
          is TextPart -> textLength += part.textString.length
          is ImagePart -> imageCount++
          is FunctionCallPart -> functionCallCount++
          is MlKitFunctionResponsePart -> functionResponseCount++
          else -> Unit
        }
      }
    }
    val systemInstructionLength = generateContentRequest.systemInstruction?.textString?.length ?: 0
    return buildString(192) {
      append("generateContentRequest: text: ")
      appendRedactedText(textLength)
      append(", systemInstruction: ")
      appendRedactedText(systemInstructionLength)
      append(", images: ")
      append(imageCount)
      append(", functionCalls: ")
      append(functionCallCount)
      append(", functionResponses: ")
      append(functionResponseCount)
      append(", tools: ")
      // Tool names are developer-authored, not user content, but still sanitize and bound them.
      appendSafeIdentifierList(generateContentRequest.dynamicTools) { it.name }
      append(", enableThinking: ")
      append(generateContentRequest.enableThinking)
    }
  }

  internal fun format(generateContentResponse: GenerateContentResponse): String {
    val candidate = generateContentResponse.candidates.firstOrNull()
    val thoughtLength = generateContentResponse.thoughtProcess.firstOrNull()?.text?.length ?: 0
    val functionCalls = candidate?.functionCalls
    return buildString(128) {
      append("generateContentResponse text: ")
      appendRedactedText(candidate?.text?.length ?: 0)
      append(", thought: ")
      appendRedactedText(thoughtLength)
      append(", functionCalls: ")
      appendSafeIdentifierList(functionCalls) { it.name }
      append(", finishReason: ")
      append(candidate?.finishReason)
    }
  }

  internal fun format(llmResponse: LlmResponse): String = buildString(128) {
    append("LlmResponse(")
    var first = true
    fun sep() {
      if (first) first = false else append(", ")
    }
    llmResponse.content?.let {
      sep()
      append("content=")
      appendContent(it)
    }
    llmResponse.finishReason?.let {
      sep()
      append("finishReason=")
      append(it)
    }
    if (llmResponse.partial) {
      sep()
      append("partial=true")
    }
    if (llmResponse.interrupted) {
      sep()
      append("interrupted=true")
    }
    llmResponse.errorMessage?.let {
      sep()
      append("errorMessage=")
      appendRedactedText(it.length)
    }
    llmResponse.usageMetadata?.let {
      sep()
      append("usageMetadata=")
      appendUsageMetadata(it)
    }
    llmResponse.turnComplete?.let {
      sep()
      append("turnComplete=")
      append(it)
    }
    llmResponse.turnCompleteReason?.let {
      sep()
      append("turnCompleteReason=")
      append(it)
    }
    llmResponse.interactionStatus?.let {
      sep()
      append("interactionStatus=")
      append(it)
    }
    llmResponse.customMetadata?.let {
      val size = it.size
      if (size > 0) {
        sep()
        append("customMetadataCount=")
        append(size)
      }
    }
    append(')')
  }

  internal fun format(llmRequest: LlmRequest): String = buildString(256) {
    append("LlmRequest(model=")
    appendSafeIdentifier(llmRequest.model?.name)
    append(", contents=[")
    llmRequest.contents.forEachIndexed { index, content ->
      if (index > 0) append(", ")
      appendContent(content)
    }
    append("], config=")
    appendConfig(llmRequest.config)
    append(')')
  }

  private fun StringBuilder.appendConfig(config: GenerateContentConfig) {
    append("GenerateContentConfig(")
    var first = true
    fun sep() {
      if (first) first = false else append(", ")
    }
    config.systemInstruction?.let {
      sep()
      append("systemInstruction=")
      appendContent(it)
    }
    config.temperature?.let {
      sep()
      append("temperature=")
      append(it)
    }
    config.topP?.let {
      sep()
      append("topP=")
      append(it)
    }
    config.topK?.let {
      sep()
      append("topK=")
      append(it)
    }
    config.candidateCount?.let {
      sep()
      append("candidateCount=")
      append(it)
    }
    config.maxOutputTokens?.let {
      sep()
      append("maxOutputTokens=")
      append(it)
    }
    config.responseMimeType?.let {
      sep()
      append("responseMimeType=")
      appendSafeIdentifier(it)
    }
    config.seed?.let {
      sep()
      append("seed=")
      append(it)
    }
    config.mediaResolution?.let {
      sep()
      append("mediaResolution=")
      append(it)
    }
    config.thinkingConfig?.let {
      sep()
      append("thinkingConfig=")
      appendThinkingConfig(it)
    }
    config.tools?.let { tools ->
      sep()
      append("toolsCount=")
      append(tools.size)
      append(", functionDeclarations=[")
      var shown = 0
      var truncated = false
      for (tool in tools) {
        val declarations = tool.functionDeclarations ?: continue
        for (decl in declarations) {
          if (shown >= MAX_TOOL_NAMES) {
            truncated = true
            break
          }
          if (shown > 0) append(", ")
          appendSafeIdentifier(decl.name)
          shown++
        }
        if (truncated) break
      }
      if (truncated) append(", ... (truncated)")
      append(']')
    }
    config.stopSequences?.let {
      sep()
      append("stopSequencesCount=")
      append(it.size)
    }
    config.labels?.let {
      val size = it.size
      if (size > 0) {
        sep()
        append("labelsCount=")
        append(size)
      }
    }
    if (config.responseSchema != null) {
      sep()
      append("responseSchema=[present]")
    }
    config.cachedContent?.let {
      sep()
      append("cachedContent=")
      appendRedactedText(it.length)
    }
    config.continuationToken?.let {
      sep()
      append("continuationToken=")
      appendRedactedBytes(it.size)
    }
    append(')')
  }

  private fun StringBuilder.appendThinkingConfig(config: ThinkingConfig) {
    append("ThinkingConfig(")
    var first = true
    fun sep() {
      if (first) first = false else append(", ")
    }
    config.includeThoughts?.let {
      sep()
      append("includeThoughts=")
      append(it)
    }
    config.thinkingBudget?.let {
      sep()
      append("thinkingBudget=")
      append(it)
    }
    config.thinkingLevel?.let {
      sep()
      append("thinkingLevel=")
      append(it)
    }
    append(')')
  }

  private fun StringBuilder.appendPartMediaResolution(resolution: PartMediaResolution) {
    append("PartMediaResolution(")
    var first = true
    fun sep() {
      if (first) first = false else append(", ")
    }
    resolution.level?.let {
      sep()
      append("level=")
      append(it)
    }
    resolution.numTokens?.let {
      sep()
      append("numTokens=")
      append(it)
    }
    append(')')
  }

  private fun StringBuilder.appendUsageMetadata(usage: UsageMetadata) {
    append("UsageMetadata(")
    var first = true
    fun sep() {
      if (first) first = false else append(", ")
    }
    usage.promptTokenCount?.let {
      sep()
      append("promptTokenCount=")
      append(it)
    }
    usage.candidatesTokenCount?.let {
      sep()
      append("candidatesTokenCount=")
      append(it)
    }
    usage.totalTokenCount?.let {
      sep()
      append("totalTokenCount=")
      append(it)
    }
    usage.thoughtsTokenCount?.let {
      sep()
      append("thoughtsTokenCount=")
      append(it)
    }
    append(')')
  }

  private fun StringBuilder.appendContent(content: Content) {
    append("Content(role=")
    append(
      when (val role = content.role) {
        null -> "null"
        in ALLOWED_ROLES -> role
        else -> REDACTED
      }
    )
    append(", parts=[")
    content.parts.forEachIndexed { index, part ->
      if (index > 0) append(", ")
      appendPart(part)
    }
    append("])")
  }

  private fun StringBuilder.appendPart(part: Part) {
    append("Part(")
    var first = true
    fun sep() {
      if (first) first = false else append(", ")
    }
    part.text?.let {
      sep()
      append("text=")
      appendRedactedText(it.length)
    }
    part.inlineData?.let {
      sep()
      append("inlineData=Blob(mimeType=")
      appendSafeIdentifier(it.mimeType)
      append(", bytes=")
      append(it.data?.size)
      append(')')
    }
    part.fileData?.let {
      sep()
      append("fileData=FileData(mimeType=")
      appendSafeIdentifier(it.mimeType)
      append(", fileUri=")
      it.fileUri?.let { uri -> appendRedactedText(uri.length) } ?: append("null")
      append(')')
    }
    part.thought?.let {
      sep()
      append("thought=")
      append(it)
    }
    part.thoughtSignature?.let {
      sep()
      append("thoughtSignature=")
      appendRedactedBytes(it.size)
    }
    part.functionCall?.let {
      sep()
      append("functionCall=")
      appendFunctionCall(it)
    }
    part.functionResponse?.let {
      sep()
      append("functionResponse=")
      appendFunctionResponse(it)
    }
    part.toolCall?.let {
      sep()
      append("toolCall=ToolCall(toolType=")
      appendToolType(it.toolType)
      it.args?.let { args ->
        append(", argsCount=")
        append(args.size)
      }
      append(')')
    }
    part.toolResponse?.let {
      sep()
      append("toolResponse=ToolResponse(toolType=")
      appendToolType(it.toolType)
      it.response?.let { response ->
        append(", responseCount=")
        append(response.size)
      }
      append(')')
    }
    part.executableCode?.let {
      sep()
      append("executableCode=ExecutableCode(language=")
      append(it.language)
      append(", code=")
      it.code?.let { code -> appendRedactedText(code.length) } ?: append("null")
      append(')')
    }
    part.codeExecutionResult?.let {
      sep()
      append("codeExecutionResult=CodeExecutionResult(outcome=")
      append(it.outcome)
      append(", output=")
      it.output?.let { output -> appendRedactedText(output.length) } ?: append("null")
      append(')')
    }
    if (part.videoMetadata != null) {
      sep()
      append("videoMetadata=[present]")
    }
    part.mediaResolution?.let {
      sep()
      append("mediaResolution=")
      appendPartMediaResolution(it)
    }
    part.partMetadata?.let {
      val size = it.size
      if (size > 0) {
        sep()
        append("partMetadataCount=")
        append(size)
      }
    }
    append(')')
  }

  private fun StringBuilder.appendFunctionCall(call: FunctionCall) {
    append("FunctionCall(name=")
    appendSafeIdentifier(call.name)
    append(", args=")
    appendRedactedMap(call.args)
    call.partialArgs?.let {
      append(", partialArgsCount=")
      append(it.size)
    }
    call.willContinue?.let {
      append(", willContinue=")
      append(it)
    }
    append(')')
  }

  private fun StringBuilder.appendFunctionResponse(response: FunctionResponse) {
    append("FunctionResponse(name=")
    appendSafeIdentifier(response.name)
    append(", response=")
    appendRedactedMap(response.response)
    if (response.parts.isNotEmpty()) {
      append(", parts=[")
      response.parts.forEachIndexed { index, part ->
        if (index > 0) append(", ")
        appendFunctionResponsePart(part)
      }
      append(']')
    }
    append(')')
  }

  private fun StringBuilder.appendFunctionResponsePart(part: FunctionResponsePart) {
    append("FunctionResponsePart(")
    var first = true
    part.inlineData?.let {
      first = false
      append("inlineData=FunctionResponseBlob(mimeType=")
      appendSafeIdentifier(it.mimeType)
      append(", bytes=")
      append(it.data?.size)
      append(')')
    }
    part.fileData?.let {
      if (!first) append(", ")
      append("fileData=FunctionResponseFileData(mimeType=")
      appendSafeIdentifier(it.mimeType)
      append(", fileUri=")
      it.fileUri?.let { uri -> appendRedactedText(uri.length) } ?: append("null")
      append(')')
    }
    append(')')
  }

  private fun StringBuilder.appendToolType(toolType: ToolType?) {
    when {
      toolType == null -> append("null")
      toolType.value in KNOWN_TOOL_TYPES -> append(toolType.value)
      else -> append(REDACTED)
    }
  }

  private fun StringBuilder.appendRedactedMap(map: Map<*, *>) {
    append('{')
    var count = 0
    var truncated = false
    for ((key, value) in map) {
      if (count >= MAX_MAP_KEYS) {
        truncated = true
        break
      }
      if (count > 0) append(", ")
      appendSafeIdentifier(key, fallback = REDACTED_KEY)
      append('=')
      appendRedactedValue(value)
      count++
    }
    if (truncated) append(", ... (truncated)")
    append('}')
  }

  private fun StringBuilder.appendRedactedValue(value: Any?) {
    when (value) {
      null -> append("[REDACTED - null]")
      is String -> appendRedactedText(value.length)
      is Boolean -> append("[REDACTED - boolean]")
      is Char -> appendRedactedText(1)
      is Byte,
      is Short,
      is Int,
      is Long,
      is Float,
      is Double -> appendRedactedText(value.toString().length)
      is ByteArray -> appendRedactedBytes(value.size)
      is Blob -> appendRedactedBytes(value.data?.size)
      is FunctionResponseBlob -> appendRedactedBytes(value.data?.size)
      else -> append(REDACTED)
    }
  }

  private fun StringBuilder.appendSafeIdentifier(raw: Any?, fallback: String = REDACTED) {
    if (raw == null) {
      append("null")
      return
    }
    if (raw !is String || raw.isEmpty() || raw.length > MAX_IDENTIFIER_LENGTH || "://" in raw) {
      append(fallback)
      return
    }
    for (i in 0 until raw.length) {
      val c = raw[i]
      if (
        c !in '\u0021'..'\u007E' ||
          c == '{' ||
          c == '}' ||
          c == '[' ||
          c == ']' ||
          c == '=' ||
          c == ','
      ) {
        append(fallback)
        return
      }
    }
    append(raw)
  }

  private inline fun <T> StringBuilder.appendSafeIdentifierList(
    items: List<T>?,
    nameOf: (T) -> String?,
  ) {
    if (items.isNullOrEmpty()) {
      append("[]")
      return
    }
    append('[')
    var shown = 0
    var truncated = false
    for (item in items) {
      if (shown >= MAX_TOOL_NAMES) {
        truncated = true
        break
      }
      if (shown > 0) append(", ")
      appendSafeIdentifier(nameOf(item))
      shown++
    }
    if (truncated) append(", ... (truncated)")
    append(']')
  }

  private fun StringBuilder.appendRedactedText(length: Int) {
    append("[REDACTED - length ")
    append(length)
    append(" chars]")
  }

  private fun StringBuilder.appendRedactedBytes(size: Int?) {
    if (size == null) {
      append("[REDACTED - bytes=null]")
    } else {
      append("[REDACTED - ")
      append(size)
      append(" bytes]")
    }
  }
}
