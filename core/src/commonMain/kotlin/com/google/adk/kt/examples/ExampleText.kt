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

package com.google.adk.kt.examples

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.auth.encodeCredentialOrNull
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.genai.kotlin.types.ByteArrayAsBase64Serializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer

private const val EXAMPLES_INTRO =
  "<EXAMPLES>\nBegin few-shot\nThe following are examples of user queries and model responses " +
    "using the available tools.\n\n"
private const val EXAMPLES_END = "End few-shot\n<EXAMPLES>"
private const val EXAMPLE_END = "End example\n\n"
private const val USER_PREFIX = "[user]\n"
private const val MODEL_PREFIX = "[model]\n"
private const val FUNCTION_PREFIX = "```\n"
private const val FUNCTION_CALL_PREFIX = "```tool_code\n"
private const val FUNCTION_RESPONSE_PREFIX = "```tool_outputs\n"
private const val FUNCTION_SUFFIX = "\n```\n"

/**
 * Renders [examples] as the few-shot block for a system instruction, in the layout of ADK Python,
 * or as an empty string when there are none. Call arguments other than strings, and function
 * responses, are one-line JSON. Function calls and responses go in plain fences for Gemini models
 * and when [model] is null, and in `tool_code` and `tool_outputs` fences for other models.
 */
internal fun convertExamplesToText(examples: List<Example>, model: String?): String {
  // An empty block makes some models read the conversation that follows it as examples.
  if (examples.isEmpty()) return ""
  // A loose match, so vendor-hosted ids such as `google.gemini-2.5-flash` count as Gemini.
  val isGemini = model == null || "gemini-" in model
  val callPrefix = if (isGemini) FUNCTION_PREFIX else FUNCTION_CALL_PREFIX
  val responsePrefix = if (isGemini) FUNCTION_PREFIX else FUNCTION_RESPONSE_PREFIX
  return buildString {
    append(EXAMPLES_INTRO)
    for ((index, example) in examples.withIndex()) {
      append("EXAMPLE ${index + 1}:\nBegin example\n")
      append(USER_PREFIX)
      if (example.input.parts.isNotEmpty()) {
        example.input.parts.mapNotNull { it.text?.takeIf(String::isNotEmpty) }.joinTo(this, "\n")
        append('\n')
      }
      var previousRole: String? = null
      for (content in example.output) {
        val role = if (content.role == Role.MODEL) MODEL_PREFIX else USER_PREFIX
        if (role != previousRole) append(role)
        previousRole = role
        for (part in content.parts) appendPart(part, callPrefix, responsePrefix)
      }
      append(EXAMPLE_END)
    }
    append(EXAMPLES_END)
  }
}

/**
 * Appends the first kind [part] carries: a function call, a function response or non-empty text.
 */
private fun StringBuilder.appendPart(part: Part, callPrefix: String, responsePrefix: String) {
  when {
    part.functionCall != null ->
      append(callPrefix).append(part.functionCall.toCallText()).append(FUNCTION_SUFFIX)
    part.functionResponse != null ->
      append(responsePrefix).append(part.functionResponse.toJsonText()).append(FUNCTION_SUFFIX)
    !part.text.isNullOrEmpty() -> append(part.text).append('\n')
  }
}

/**
 * This call as `name(key=value)`, a string value quoted as Python's `repr()` writes it and any
 * other as one-line JSON.
 */
private fun FunctionCall.toCallText(): String {
  return args.entries.joinToString(", ", "$name(", ")") { (key, value) ->
    val text = if (value is String) value.toQuotedLiteral() else toExampleJson(value).toSpacedJson()
    "$key=$text"
  }
}

/**
 * This string quoted and escaped as Python's `repr()` writes it, so that a quote, backslash or line
 * break in it cannot end the value early. Characters outside ASCII are left as they are.
 */
private fun String.toQuotedLiteral(): String {
  val quote = if ('\'' in this && '"' !in this) '"' else '\''
  return buildString {
    append(quote)
    for (char in this@toQuotedLiteral) {
      when (char) {
        quote,
        '\\' -> append('\\').append(char)
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        in '\u0000'..'\u001f',
        '\u007f' -> append("\\x").append(char.code.toString(16).padStart(2, '0'))
        else -> append(char)
      }
    }
    append(quote)
  }
}

/**
 * This response's set fields as one line of JSON, spaced like Python's `json.dumps`. A nested value
 * with no JSON form is written as Kotlin prints it.
 */
@OptIn(FrameworkInternalApi::class)
private fun FunctionResponse.toJsonText(): String {
  val fields = buildMap {
    if (scheduling != null) put("scheduling", JsonPrimitive(scheduling.name))
    if (parts.isNotEmpty()) {
      put(
        "parts",
        adkJson.encodeToJsonElement(ListSerializer(FunctionResponsePart.serializer()), parts),
      )
    }
    if (id != null) put("id", JsonPrimitive(id))
    put("name", JsonPrimitive(name))
    put("response", toExampleJson(response))
  }
  return JsonObject(fields).toSpacedJson()
}

/**
 * [value] as JSON: JSON-native values and collections as they are, any other as [toJsonFallback].
 */
private fun toExampleJson(value: Any?): JsonElement {
  return when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Map<*, *> ->
      JsonObject(value.entries.associate { (k, v) -> k.toString() to toExampleJson(v) })
    is Iterable<*> -> JsonArray(value.map(::toExampleJson))
    is Array<*> -> JsonArray(value.map(::toExampleJson))
    else -> toJsonFallback(value)
  }
}

/**
 * [value] as [adkJson] writes it, with credentials redacted and bytes as base64. A value with no
 * JSON form, or whose serializer rejects a value nested in it, is written as Kotlin prints it.
 */
@OptIn(FrameworkInternalApi::class)
private fun toJsonFallback(value: Any): JsonElement {
  adkJson.encodeCredentialOrNull(value)?.let {
    return it
  }
  if (value is ByteArray) return adkJson.encodeToJsonElement(ByteArrayAsBase64Serializer, value)
  return try {
    val serializer =
      adkJson.serializersModule.serializer(value::class, emptyList(), isNullable = false)
    adkJson.encodeToJsonElement(serializer, value)
  } catch (e: Exception) {
    JsonPrimitive(value.toString())
  }
}

/**
 * This element with a space after each `,` and `:` between items, as Python's `json.dumps` writes.
 */
private fun JsonElement.toSpacedJson(): String {
  return when (this) {
    is JsonObject ->
      entries.joinToString(", ", "{", "}") { (key, value) ->
        "${JsonPrimitive(key)}: ${value.toSpacedJson()}"
      }
    is JsonArray -> joinToString(", ", "[", "]") { it.toSpacedJson() }
    is JsonPrimitive -> toString()
  }
}
