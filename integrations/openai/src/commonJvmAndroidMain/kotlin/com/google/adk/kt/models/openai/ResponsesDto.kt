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

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer

/** A request to the OpenAI Responses API (`POST /responses`). */
@Serializable
internal data class ResponsesRequest(
  val model: String,
  val input: List<JsonObject>,
  val tools: List<ResponsesFunctionTool>? = null,
  @SerialName("tool_choice") val toolChoice: String? = null,
  val text: ResponsesTextConfig? = null,
  val temperature: Float? = null,
  @SerialName("top_p") val topP: Float? = null,
  @SerialName("max_output_tokens") val maxOutputTokens: Int? = null,
  val stream: Boolean? = null,
)

/** Flattened function tool definition sent on the Responses API. */
@Serializable
internal data class ResponsesFunctionTool(
  // Emitted unconditionally because `openAiJson` disables encoding defaults.
  @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String = "function",
  val name: String,
  @EncodeDefault(EncodeDefault.Mode.ALWAYS) val description: String = "",
  val parameters: JsonObject,
  @EncodeDefault(EncodeDefault.Mode.ALWAYS) val strict: Boolean = false,
)

/** Wrapper for structured-output configuration under `text`. */
@Serializable internal data class ResponsesTextConfig(val format: ResponsesTextFormat)

/**
 * Structured-output format: `json_object`, or `json_schema` with [name], [schema], and [strict].
 */
@Serializable
internal data class ResponsesTextFormat(
  val type: String,
  val name: String? = null,
  val schema: JsonObject? = null,
  val strict: Boolean? = null,
)

/** A Responses API response payload (unary body or embedded inside terminal stream events). */
@Serializable
internal data class ResponsesResponse(
  val model: String? = null,
  val status: String? = null,
  val output: List<ResponsesOutputItem>? = null,
  val usage: ResponsesUsage? = null,
  val error: OpenAiError? = null,
  @SerialName("incomplete_details") val incompleteDetails: IncompleteDetails? = null,
)

/** Reason an incomplete response stopped early. */
@Serializable internal data class IncompleteDetails(val reason: String? = null)

/** Union-shaped output item (`message`, `function_call`, or `reasoning`). */
@Serializable
internal data class ResponsesOutputItem(
  val type: String? = null,
  val status: String? = null,
  val id: String? = null,
  @SerialName("call_id") val callId: String? = null,
  val name: String? = null,
  val arguments: JsonElement? = null,
  @Serializable(with = LenientContentPartListSerializer::class)
  val content: List<ResponsesContentPart> = emptyList(),
  @Serializable(with = LenientContentPartListSerializer::class)
  val summary: List<ResponsesContentPart> = emptyList(),
  @SerialName("encrypted_content") val encryptedContent: String? = null,
) {
  /** The string JSON arguments for a `function_call`, or null if absent or non-string. */
  val argumentsText: String?
    get() = (arguments as? JsonPrimitive)?.takeIf { it.isString }?.content

  /** True when `arguments` is present and not a JSON string (invalid for `function_call`). */
  val hasMalformedArguments: Boolean
    get() = arguments != null && arguments !is JsonNull && argumentsText == null
}

/** Content or reasoning-summary fragment inside an output item or stream event. */
@Serializable
internal data class ResponsesContentPart(
  @Serializable(with = LenientStringSerializer::class) val type: String? = null,
  @Serializable(with = LenientStringSerializer::class) val text: String? = null,
  @Serializable(with = LenientStringSerializer::class) val refusal: String? = null,
)

/** Token counts reported by the Responses API. */
@Serializable
internal data class ResponsesUsage(
  @SerialName("input_tokens") val inputTokens: Int? = null,
  @SerialName("output_tokens") val outputTokens: Int? = null,
  @SerialName("total_tokens") val totalTokens: Int? = null,
  @SerialName("input_tokens_details") val inputTokensDetails: InputTokensDetails? = null,
  @SerialName("output_tokens_details") val outputTokensDetails: OutputTokensDetails? = null,
)

/** Breakdown of input tokens. */
@Serializable
internal data class InputTokensDetails(@SerialName("cached_tokens") val cachedTokens: Int? = null)

/** Breakdown of output tokens. */
@Serializable
internal data class OutputTokensDetails(
  @SerialName("reasoning_tokens") val reasoningTokens: Int? = null
)

/** Flat envelope covering Responses API SSE events so unknown event types decode harmlessly. */
@Serializable
internal data class ResponsesStreamEvent(
  val type: String? = null,
  @SerialName("output_index") val outputIndex: Int? = null,
  @SerialName("content_index") val contentIndex: Int? = null,
  @SerialName("summary_index") val summaryIndex: Int? = null,
  @SerialName("item_id") val itemId: String? = null,
  @SerialName("call_id") val callId: String? = null,
  val name: String? = null,
  @Serializable(with = LenientStringSerializer::class) val delta: String? = null,
  @Serializable(with = LenientStringSerializer::class) val text: String? = null,
  @Serializable(with = LenientStringSerializer::class) val arguments: String? = null,
  val part: ResponsesContentPart? = null,
  val item: ResponsesOutputItem? = null,
  val response: ResponsesResponse? = null,
  @Serializable(with = LenientOpenAiErrorSerializer::class) val error: OpenAiError? = null,
  val code: String? = null,
)

/** Decodes a JSON string primitive, turning non-string shapes in unknown variants into null. */
internal object LenientStringSerializer :
  JsonTransformingSerializer<String?>(String.serializer().nullable) {
  override fun transformDeserialize(element: JsonElement): JsonElement =
    if (element is JsonPrimitive && element.isString) element else JsonNull
}

/** Decodes an object error payload (`type`, `code`), turning non-object shapes into null. */
internal object LenientOpenAiErrorSerializer :
  JsonTransformingSerializer<OpenAiError?>(OpenAiError.serializer().nullable) {
  override fun transformDeserialize(element: JsonElement): JsonElement =
    if (element is JsonObject) element else JsonNull
}

/** Decodes an array of content-part objects, ignoring null, non-array, and non-object entries. */
internal object LenientContentPartListSerializer :
  JsonTransformingSerializer<List<ResponsesContentPart>>(
    ListSerializer(ResponsesContentPart.serializer())
  ) {
  override fun transformDeserialize(element: JsonElement): JsonElement =
    JsonArray((element as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty())
}
