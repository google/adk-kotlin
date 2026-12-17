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
import com.google.adk.kt.logging.Logger
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.tools.toJsonSchema
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionCallingConfigMode
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ToolConfig
import com.google.adk.kt.types.Type
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Matches OpenAI reasoning models: the o-series and gpt-5 or any later major version, unlike the
 * Python ADK, which lists only gpt-5 and gpt-6. It skips the `-chat` variants and Azure's `gpt-35`
 * names for GPT-3.5. These models accept only default sampling values.
 */
internal val REASONING_MODEL =
  Regex(
    "(?:^|/)(?:o\\d+|gpt-(?!35(?:-|$))(?:[5-9]|[1-9]\\d+)(?!.*-chat))(?:\\..*|-.*|$)",
    RegexOption.IGNORE_CASE,
  )

/** The name pattern OpenAI requires of a `json_schema` response format. */
private val SCHEMA_NAME = Regex("[a-zA-Z0-9_-]{1,64}")

/** The keys a tool's parameter schema always has, which a declared schema extends. */
private val EMPTY_OBJECT_SCHEMA =
  JsonObject(mapOf("type" to JsonPrimitive("object"), "properties" to JsonObject(emptyMap())))

/** Logs [message] at WARN at most once per [warned] flag. */
internal fun Logger.warnOnce(warned: AtomicBoolean, message: () -> String) {
  if (warned.compareAndSet(false, true)) warn { message() }
}

/** Drops a sampling value other than its [default], which a reasoning model rejects. */
internal fun Float?.unlessRejected(
  reasoning: Boolean,
  warned: AtomicBoolean,
  logger: Logger,
  default: Float = 1f,
): Float? {
  if (this == null || !reasoning || this == default) return this
  logger.warnOnce(warned) {
    "Reasoning models accept only default sampling values; dropping others."
  }
  return null
}

/**
 * Maps the function-calling mode as the Python ADK does; allowed function names are not applied.
 * Returns null when no mode, or an unspecified or validated mode, is set, so the caller picks the
 * default.
 */
internal fun ToolConfig?.toToolChoiceOrNull(): String? =
  when (this?.functionCallingConfig?.mode) {
    FunctionCallingConfigMode.ANY -> "required"
    FunctionCallingConfigMode.NONE -> "none"
    FunctionCallingConfigMode.AUTO -> "auto"
    else -> null
  }

/** Returns this schema's title if it matches OpenAI's schema name rules, else `"response"`. */
internal fun Schema.strictSchemaName(): String =
  title?.takeIf { SCHEMA_NAME.matches(it) } ?: "response"

/**
 * Adapts a JSON Schema for strict structured output as the Python ADK does: each object requires
 * all its properties and forbids others. OpenAPI `nullable` becomes a `null` type, the only way a
 * strict schema can leave a value out.
 */
internal fun JsonObject.toStrictSchema(): JsonObject {
  val schema = toMutableMap()
  (schema["properties"] as? JsonObject)?.let { properties ->
    schema["properties"] = JsonObject(properties.mapValues { it.value.toStrictSchema() })
    schema["required"] = JsonArray(properties.keys.map { JsonPrimitive(it) })
    schema["additionalProperties"] = JsonPrimitive(false)
  }
  schema["items"]?.let { schema["items"] = it.toStrictSchema() }
  (schema["anyOf"] as? JsonArray)?.let { members ->
    schema["anyOf"] = JsonArray(members.map { it.toStrictSchema() })
  }
  if ((schema.remove("nullable") as? JsonPrimitive)?.booleanOrNull == true) {
    val type = schema["type"]
    val anyOf = schema["anyOf"] as? JsonArray
    when {
      type != null -> schema["type"] = JsonArray(listOf(type, JsonPrimitive("null")))
      anyOf != null ->
        schema["anyOf"] = JsonArray(anyOf + JsonObject(mapOf("type" to JsonPrimitive("null"))))
    }
    (schema["enum"] as? JsonArray)?.let { schema["enum"] = JsonArray(it + JsonNull) }
  }
  return JsonObject(schema)
}

private fun JsonElement.toStrictSchema(): JsonElement =
  (this as? JsonObject)?.toStrictSchema() ?: this

/**
 * Renders a function declaration's parameters as an OpenAI object JSON Schema. Python always sends
 * tool parameters as an object; `toJsonSchema` keeps `properties` only for an object and types an
 * untyped schema as a string.
 */
@OptIn(FrameworkInternalApi::class)
internal fun FunctionDeclaration.parametersJsonSchema(): JsonObject =
  JsonObject(EMPTY_OBJECT_SCHEMA + parameters?.copy(type = Type.OBJECT)?.toJsonSchema().orEmpty())

/** A part's text, or code execution from another model as text, as the Claude backend sends it. */
internal fun Part.chatText(): String? =
  text?.ifEmpty { null }
    ?: executableCode?.let { "Code:```python\n${it.code.orEmpty()}\n```" }
    ?: codeExecutionResult?.let { "Execution Result:```code_output\n${it.output.orEmpty()}\n```" }

/** The non-thought parts' text, code execution included, joined by newlines, or null if none. */
internal fun Content.textContent(): JsonPrimitive? =
  parts
    .filter { it.thought != true }
    .mapNotNull { it.chatText() }
    .ifEmpty { null }
    ?.let { JsonPrimitive(it.joinToString("\n")) }

/** The MIME type without parameters, in lower case. */
internal fun String?.normalizedMediaType(): String? =
  this?.substringBefore(';')?.trim()?.lowercase()?.ifEmpty { null }

/**
 * Pairs tool calls with their results when history ids are missing, such as a call made by another
 * model, so each tool result still names its call. One instance covers one request's history.
 */
internal class ToolCallIds {
  private val pendingByName = mutableMapOf<String, ArrayDeque<String>>()
  private var nextFallback = 0

  fun forCall(id: String?, name: String): String {
    if (!id.isNullOrEmpty()) return id
    val fallback = "call_fallback_${nextFallback++}"
    pendingByName.getOrPut(name) { ArrayDeque() }.addLast(fallback)
    return fallback
  }

  fun forResult(id: String?, name: String): String =
    id?.ifEmpty { null } ?: pendingByName[name]?.removeFirstOrNull() ?: name
}

/**
 * A tool call as a part, or null when it has no name or malformed or truncated arguments, so the
 * caller reports it as malformed instead of running it.
 */
internal fun functionCallPart(
  name: String?,
  arguments: String?,
  id: String?,
  thoughtSignature: ByteArray?,
): Part? {
  if (name.isNullOrEmpty()) return null
  val args = parseToolArguments(arguments) ?: return null
  return Part(
    functionCall = FunctionCall(name = name, args = args, id = id?.ifEmpty { null }),
    thoughtSignature = thoughtSignature,
  )
}

/**
 * Parses a tool call's JSON-string arguments, or returns null when they are malformed or truncated.
 * Empty or literal `null` arguments mean the call takes none.
 */
private fun parseToolArguments(arguments: String?): Map<String, Any?>? =
  if (arguments.isNullOrBlank() || arguments.trim() == "null") {
    emptyMap()
  } else {
    runCatching { Json.fromJsonToMap(arguments) }.getOrNull()
  }
