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

@file:OptIn(ExperimentalClassifierApi::class)

package com.google.adk.kt.classifiers

import com.google.adk.kt.SchemaUtils
import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.Part
import com.google.genai.kotlin.types.ByteArrayAsBase64Serializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val WIRE_TYPE_CHOICE = "choice"
private const val WIRE_TYPE_NOUL = "noul"
private const val WIRE_TYPE_SCORE = "score"

private const val MAX_ERROR_CODE_LENGTH = 64
private const val MAX_REQUEST_ID_LENGTH = 128
private const val PROBABILITY_TOLERANCE = 1e-6

private val MEDIA_BLOCK_TYPES = setOf("image", "audio", "video")
private val ERROR_CODE_PATTERN = Regex("^[A-Za-z0-9_.-]+$")
private val REQUEST_ID_PATTERN = Regex("^[A-Za-z0-9_.:-]+$")

private val SAFETY_ERROR_CODES =
  setOf(
    "safety",
    "prohibited_content",
    "blocklist",
    "image_safety",
    "jailbreak",
    "model_armor",
    "content_blocked",
  )

/** Encodes [model] and [request] as a Gemini Decisions API v2 JSON request payload. */
internal fun encodeDecisionsRequest(model: String, request: ClassifierRequest): String =
  encodeDecisionsRequestJson(model, request).toString()

/** Encodes [model] and [request] as a Gemini Decisions API v2 [JsonObject]. */
internal fun encodeDecisionsRequestJson(model: String, request: ClassifierRequest): JsonObject {
  val normalizedModel = model.trim()
  require(normalizedModel.isNotEmpty()) { "Model name must not be blank." }
  require(request.questions.isNotEmpty()) { "ClassifierRequest requires at least one question." }
  return buildJsonObject {
    put("model", normalizedModel)
    put("input", encodeInput(request.input))
    put(
      "questions",
      buildJsonObject {
        for ((questionId, question) in request.questions) {
          put(questionId, encodeQuestion(questionId, question))
        }
      },
    )
  }
}

/**
 * Decodes an HTTP response from the Gemini Decisions API v2 into a [ClassifierResponse], or throws
 * [GeminiDecisionsException] without exposing raw request or response payloads.
 */
internal fun decodeDecisionsResponse(
  statusCode: Int,
  body: String,
  request: ClassifierRequest,
  headers: Map<String, String> = emptyMap(),
): ClassifierResponse {
  val requestId = extractRequestId(headers)
  if (statusCode in 200..299) {
    return decodeDecisionsSuccessBody(body, request, requestId)
  }
  if (statusCode == 400) {
    return handleBadRequestResponse(body, request, requestId)
  }
  throw buildHttpErrorException(statusCode, requestId)
}

/** Decodes a 2xx JSON response [body] into a [ClassifierResponse]. */
internal fun decodeDecisionsSuccessBody(
  body: String,
  request: ClassifierRequest,
  requestId: String? = null,
): ClassifierResponse {
  val root = parseDecisionsJsonObject(body, requestId)
  val modelVersion = readOptionalModelVersion(root, requestId)
  if (isPromptBlocked(root, requestId)) {
    return ClassifierResponse(
      answers = request.questions.keys.associateWith { RefusalAnswer },
      modelVersion = modelVersion,
    )
  }
  val answersObj =
    root["answers"] as? JsonObject
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API response is missing an 'answers' object.",
        requestId = requestId,
      )
  val answers =
    request.questions.mapValues { (questionId, question) ->
      val rawAnswer =
        answersObj[questionId] as? JsonObject
          ?: throw GeminiDecisionsException(
            "Gemini Decisions API response is missing an answer object for question '$questionId'.",
            requestId = requestId,
          )
      decodeAnswer(questionId, question, rawAnswer, requestId)
    }
  return ClassifierResponse(answers = answers, modelVersion = modelVersion)
}

/** Extracts and sanitizes a request identifier from response [headers]. */
internal fun extractRequestId(headers: Map<String, String>): String? =
  sanitizeRequestId(headerIgnoreCase(headers, "x-request-id"))
    ?: sanitizeRequestId(headerIgnoreCase(headers, "x-goog-request-id"))

internal fun sanitizeRequestId(raw: String?): String? {
  val trimmed = raw?.trim()?.ifEmpty { null } ?: return null
  return trimmed.takeIf { it.length <= MAX_REQUEST_ID_LENGTH && REQUEST_ID_PATTERN.matches(it) }
}

internal fun sanitizeErrorCode(raw: String?): String? {
  val trimmed = raw?.trim()?.ifEmpty { null } ?: return null
  return trimmed.takeIf { it.length <= MAX_ERROR_CODE_LENGTH && ERROR_CODE_PATTERN.matches(it) }
}

private fun headerIgnoreCase(headers: Map<String, String>, name: String): String? =
  headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

private fun encodeInput(input: ClassifierInput): JsonElement =
  when (input) {
    is ClassifierContent -> JsonPrimitive(renderClassifierContent(input))
    is ClassifierInput.Content -> encodeMultimodalParts(input.content.parts)
  }

private fun encodeMultimodalParts(parts: List<Part>): JsonArray {
  val nonThoughtParts = parts.filter { it.thought != true }
  require(nonThoughtParts.isNotEmpty()) {
    "ClassifierInput.Content must contain at least one non-thought part."
  }
  return buildJsonArray {
    for (part in nonThoughtParts) {
      add(encodePart(part))
    }
  }
}

private fun encodePart(part: Part): JsonObject {
  require(!part.hasUnsupportedDecisionsFields()) {
    "ClassifierInput.Content contains unsupported Part fields."
  }
  val contentFieldCount =
    listOf(part.text != null, part.inlineData != null, part.fileData != null).count { it }
  require(contentFieldCount == 1) {
    "Each Part in ClassifierInput.Content must set exactly one of text, inlineData, or fileData."
  }
  return when {
    part.text != null -> encodeTextPart(part.text)
    part.inlineData != null -> encodeInlineDataPart(part.inlineData)
    else -> encodeFileDataPart(requireNotNull(part.fileData))
  }
}

private fun Part.hasUnsupportedDecisionsFields(): Boolean =
  functionCall != null ||
    functionResponse != null ||
    toolCall != null ||
    toolResponse != null ||
    executableCode != null ||
    codeExecutionResult != null ||
    videoMetadata != null ||
    mediaResolution != null

private fun encodeTextPart(text: String): JsonObject = buildJsonObject {
  put("type", "text")
  put("text", text)
}

private fun encodeInlineDataPart(blob: Blob): JsonObject {
  val mimeType =
    blob.mimeType?.takeIf { it.isNotBlank() }
      ?: throw IllegalArgumentException("Inline data Part requires a non-blank mimeType.")
  val data =
    blob.data?.takeIf { it.isNotEmpty() }
      ?: throw IllegalArgumentException("Inline data Part requires non-empty data.")
  val normalizedMime = mimeType.trim().lowercase()
  return buildJsonObject {
    put("type", blockType(normalizedMime))
    put("mime_type", normalizedMime)
    put("data", Json.encodeToJsonElement(ByteArrayAsBase64Serializer, data))
  }
}

private fun encodeFileDataPart(fileData: FileData): JsonObject {
  val mimeType =
    fileData.mimeType?.takeIf { it.isNotBlank() }
      ?: throw IllegalArgumentException("File data Part requires a non-blank mimeType.")
  val fileUri =
    fileData.fileUri?.takeIf { it.isNotBlank() }
      ?: throw IllegalArgumentException("File data Part requires a non-blank fileUri.")
  val normalizedMime = mimeType.trim().lowercase()
  val normalizedUri = fileUri.trim()
  return buildJsonObject {
    put("type", blockType(normalizedMime))
    put("mime_type", normalizedMime)
    put("uri", normalizedUri)
  }
}

private fun blockType(normalizedMimeType: String): String {
  val mediaType = normalizedMimeType.substringBefore('/')
  return if (mediaType in MEDIA_BLOCK_TYPES) mediaType else "document"
}

private fun encodeQuestion(questionId: String, question: Question): JsonObject {
  val instructions =
    question.instructions
      ?: throw IllegalArgumentException(
        "Question '$questionId' requires non-null instructions for Gemini Decisions API."
      )
  val renderedInstructions = renderClassifierContent(instructions)
  return when (question) {
    is Choice ->
      buildJsonObject {
        put("type", WIRE_TYPE_CHOICE)
        put("instructions", renderedInstructions)
        put(
          "criteria",
          buildJsonObject {
            for ((label, description) in question.criteria) {
              put(label, description?.let(::renderClassifierContent).orEmpty())
            }
          },
        )
      }
    is Binary ->
      buildJsonObject {
        put("type", WIRE_TYPE_NOUL)
        put("instructions", renderedInstructions)
        question.criteria?.let { criteria ->
          put(
            "criteria",
            buildJsonObject { put("true_description", renderClassifierContent(criteria)) },
          )
        }
      }
    is Score ->
      buildJsonObject {
        put("type", WIRE_TYPE_SCORE)
        put("instructions", renderedInstructions)
        put(
          "criteria",
          buildJsonArray {
            for (level in question.criteria) {
              add(JsonPrimitive(renderClassifierContent(level)))
            }
          },
        )
      }
  }
}

private fun renderClassifierContent(content: ClassifierContent): String =
  when (content) {
    is ClassifierContent.Text -> content.text
    is ClassifierContent.JsonObject -> content.json.toString()
    is ClassifierContent.JsonArray -> content.json.toString()
  }

private fun handleBadRequestResponse(
  body: String,
  request: ClassifierRequest,
  requestId: String?,
): ClassifierResponse {
  val rawCode = extractBadRequestErrorCode(body)
  if (rawCode != null && rawCode.lowercase() in SAFETY_ERROR_CODES) {
    return ClassifierResponse(answers = request.questions.keys.associateWith { RefusalAnswer })
  }
  val sanitizedCode = sanitizeErrorCode(rawCode)
  val message =
    if (sanitizedCode != null) {
      "Gemini Decisions API request failed with HTTP 400 (errorCode=$sanitizedCode)."
    } else {
      "Gemini Decisions API request failed with HTTP 400."
    }
  throw GeminiDecisionsException(
    message = message,
    statusCode = 400,
    errorCode = sanitizedCode,
    requestId = requestId,
  )
}

@Suppress("UnusedException") // Omitting cause prevents raw response body leakage.
private fun extractBadRequestErrorCode(body: String): String? {
  if (body.isBlank() || nestsTooDeep(body)) return null
  val element =
    try {
      Json.parseToJsonElement(body)
    } catch (e: SerializationException) {
      return null
    }
  // Google APIs such as Vertex AI may wrap the error in a JSON array and name it by `status`
  // while putting the numeric HTTP status in `code`.
  val wrapper = (element as? JsonArray)?.firstOrNull() ?: element
  val root = wrapper as? JsonObject ?: return null
  val errorObj = root["error"] as? JsonObject ?: return null
  return errorObj["code"]?.stringOrNull()?.trim()?.ifEmpty { null }
    ?: errorObj["status"]?.stringOrNull()?.trim()?.ifEmpty { null }
}

private fun buildHttpErrorException(statusCode: Int, requestId: String?): GeminiDecisionsException {
  val message =
    when (statusCode) {
      429 ->
        "Gemini Decisions API rate limit exceeded (HTTP 429). Reduce request rate, retry with " +
          "backoff, or check API quota."
      401,
      403 ->
        "Gemini Decisions API request failed with HTTP $statusCode (authentication or permission " +
          "error)."
      in 300..399 ->
        "Gemini Decisions API request failed with unexpected HTTP redirect status $statusCode."
      else -> "Gemini Decisions API request failed with HTTP $statusCode."
    }
  return GeminiDecisionsException(message = message, statusCode = statusCode, requestId = requestId)
}

@Suppress("UnusedException") // Omitting cause prevents raw response body leakage.
private fun parseDecisionsJsonObject(body: String, requestId: String?): JsonObject {
  if (nestsTooDeep(body)) {
    throw GeminiDecisionsException(
      "Gemini Decisions API response exceeds maximum JSON nesting depth.",
      requestId = requestId,
    )
  }
  val element =
    try {
      Json.parseToJsonElement(body)
    } catch (e: SerializationException) {
      throw GeminiDecisionsException(
        "Gemini Decisions API returned malformed JSON.",
        requestId = requestId,
      )
    }
  return element as? JsonObject
    ?: throw GeminiDecisionsException(
      "Gemini Decisions API response must be a JSON object.",
      requestId = requestId,
    )
}

private fun nestsTooDeep(text: String): Boolean {
  var depth = 0
  var inString = false
  var escaped = false
  for (ch in text) {
    when {
      escaped -> escaped = false
      inString && ch == '\\' -> escaped = true
      inString -> inString = ch != '"'
      ch == '"' -> inString = true
      ch == '[' || ch == '{' -> if (++depth > SchemaUtils.MAX_JSON_DEPTH) return true
      ch == ']' || ch == '}' -> if (depth > 0) depth--
    }
  }
  return false
}

private fun readOptionalModelVersion(root: JsonObject, requestId: String?): String? {
  val snake = root["model_version"]
  if (snake != null && snake !is JsonNull) {
    return snake.stringOrNull()
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API response field 'model_version' must be a string.",
        requestId = requestId,
      )
  }
  val camel = root["modelVersion"]
  if (camel != null && camel !is JsonNull) {
    return camel.stringOrNull()
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API response field 'modelVersion' must be a string.",
        requestId = requestId,
      )
  }
  return null
}

private fun isPromptBlocked(root: JsonObject, requestId: String?): Boolean {
  val feedbackElement =
    root["prompt_feedback"]?.takeUnless { it is JsonNull }
      ?: root["promptFeedback"]?.takeUnless { it is JsonNull }
      ?: return false
  val feedbackObj =
    feedbackElement as? JsonObject
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API response field 'prompt_feedback' must be a JSON object.",
        requestId = requestId,
      )
  val reasonElement =
    feedbackObj["block_reason"]?.takeUnless { it is JsonNull }
      ?: feedbackObj["blockReason"]?.takeUnless { it is JsonNull }
      ?: return false
  val reason =
    reasonElement.stringOrNull()
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API response field 'block_reason' must be a string.",
        requestId = requestId,
      )
  return reason.isNotEmpty() && !reason.equals("BLOCK_REASON_UNSPECIFIED", ignoreCase = true)
}

private fun decodeAnswer(
  questionId: String,
  question: Question,
  rawAnswer: JsonObject,
  requestId: String?,
): Answer {
  val expectedType = expectedWireType(question)
  val actualType = rawAnswer["type"]?.stringOrNull()
  if (actualType != expectedType) {
    throw GeminiDecisionsException(
      "Gemini Decisions API returned unexpected answer type for question '$questionId' " +
        "(expected '$expectedType').",
      requestId = requestId,
    )
  }
  val confidence = readOptionalConfidence(rawAnswer, questionId, requestId)
  return when (question) {
    is Binary -> decodeBinaryAnswer(questionId, rawAnswer, confidence, requestId)
    is Choice -> decodeChoiceAnswer(questionId, question, rawAnswer, confidence, requestId)
    is Score -> decodeScoreAnswer(questionId, question, rawAnswer, confidence, requestId)
  }
}

private fun expectedWireType(question: Question): String =
  when (question) {
    is Binary -> WIRE_TYPE_NOUL
    is Choice -> WIRE_TYPE_CHOICE
    is Score -> WIRE_TYPE_SCORE
  }

private fun decodeBinaryAnswer(
  questionId: String,
  rawAnswer: JsonObject,
  confidence: Double?,
  requestId: String?,
): BinaryAnswer {
  val probability =
    readClampedNumber(
      element = rawAnswer["noul"],
      high = 1.0,
      field = "noul",
      questionId = questionId,
      requestId = requestId,
    )
  return BinaryAnswer(probability = probability, confidence = confidence)
}

private fun decodeChoiceAnswer(
  questionId: String,
  question: Choice,
  rawAnswer: JsonObject,
  confidence: Double?,
  requestId: String?,
): ChoiceAnswer {
  val choice =
    rawAnswer["choice"]?.stringOrNull()
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API answer for question '$questionId' is missing a string 'choice'.",
        requestId = requestId,
      )
  if (choice !in question.criteria) {
    throw GeminiDecisionsException(
      "Gemini Decisions API returned an unknown choice label for question '$questionId'.",
      requestId = requestId,
    )
  }
  val probsObj =
    rawAnswer["probabilities"] as? JsonObject
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API answer for question '$questionId' is missing a 'probabilities' " +
          "object.",
        requestId = requestId,
      )
  if (probsObj.keys != question.criteria.keys) {
    throw GeminiDecisionsException(
      "Gemini Decisions API returned mismatched probability keys for question '$questionId'.",
      requestId = requestId,
    )
  }
  val probabilities =
    question.criteria.keys.associateWith { label ->
      readClampedNumber(
        element = probsObj[label],
        high = 1.0,
        field = "probabilities.$label",
        questionId = questionId,
        requestId = requestId,
      )
    }
  return ChoiceAnswer(choice = choice, probabilities = probabilities, confidence = confidence)
}

private fun decodeScoreAnswer(
  questionId: String,
  question: Score,
  rawAnswer: JsonObject,
  confidence: Double?,
  requestId: String?,
): ScoreAnswer {
  val top = question.criteria.size - 1
  val score =
    readClampedNumber(
      element = rawAnswer["score"],
      high = top.toDouble(),
      field = "score",
      questionId = questionId,
      requestId = requestId,
    )
  val probsObj =
    rawAnswer["probabilities"] as? JsonObject
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API answer for question '$questionId' is missing a 'probabilities' " +
          "object.",
        requestId = requestId,
      )
  val expectedKeys = (0..top).map { it.toString() }.toSet()
  if (probsObj.keys != expectedKeys) {
    throw GeminiDecisionsException(
      "Gemini Decisions API returned mismatched score probability keys for question '$questionId'.",
      requestId = requestId,
    )
  }
  val probabilities =
    (0..top).associateWith { level ->
      val key = level.toString()
      readClampedNumber(
        element = probsObj[key],
        high = 1.0,
        field = "probabilities.$key",
        questionId = questionId,
        requestId = requestId,
      )
    }
  return ScoreAnswer(score = score, probabilities = probabilities, confidence = confidence)
}

private fun readOptionalConfidence(
  rawAnswer: JsonObject,
  questionId: String,
  requestId: String?,
): Double? {
  val element = rawAnswer["confidence"] ?: return null
  if (element is JsonNull) return null
  return readClampedNumber(
    element = element,
    high = 1.0,
    field = "confidence",
    questionId = questionId,
    requestId = requestId,
  )
}

private fun readClampedNumber(
  element: JsonElement?,
  high: Double,
  field: String,
  questionId: String,
  requestId: String?,
): Double {
  val primitive =
    element as? JsonPrimitive
      ?: throw GeminiDecisionsException(
        "Gemini Decisions API returned missing or non-numeric '$field' for question " +
          "'$questionId'.",
        requestId = requestId,
      )
  val literal = primitive.content
  if (primitive.isString || !SchemaUtils.JSON_NUMBER.matches(literal)) {
    throw GeminiDecisionsException(
      "Gemini Decisions API returned a non-numeric '$field' for question '$questionId'.",
      requestId = requestId,
    )
  }
  val parsed = literal.toDoubleOrNull()
  if (parsed == null || !parsed.isFinite()) {
    throw GeminiDecisionsException(
      "Gemini Decisions API returned a non-finite '$field' for question '$questionId'.",
      requestId = requestId,
    )
  }
  if (parsed == 0.0 && hasNonZeroSignificandDigit(literal)) {
    throw GeminiDecisionsException(
      "Gemini Decisions API returned an underflowed '$field' for question '$questionId'.",
      requestId = requestId,
    )
  }
  // Allow minimal binary floating-point rounding slack above (high + 1e-6) so exact decimal
  // boundary values such as 1.000001 behave symmetrically with -0.000001.
  val upperBound = high + PROBABILITY_TOLERANCE + 1e-12
  if (parsed < -PROBABILITY_TOLERANCE || parsed > upperBound) {
    throw GeminiDecisionsException(
      "Gemini Decisions API returned out-of-range '$field' for question '$questionId'.",
      requestId = requestId,
    )
  }
  val clamped = parsed.coerceIn(0.0, high)
  return clamped + 0.0
}

private fun hasNonZeroSignificandDigit(literal: String): Boolean {
  for (ch in literal) {
    if (ch == 'e' || ch == 'E') break
    if (ch in '1'..'9') return true
  }
  return false
}

private fun JsonElement.stringOrNull(): String? =
  (this as? JsonPrimitive)?.takeIf { it.isString }?.content
