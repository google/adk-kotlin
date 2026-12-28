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

package com.google.adk.kt.plugins.agentanalytics

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.SanitizedText
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.decodeAsciiEscapes
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.isSensitiveKey
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.mapper
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.sanitizeText
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.smartTruncate
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.smartTruncateText
import com.google.adk.kt.plugins.agentanalytics.JsonFormatter.truncate
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.cloud.storage.StorageException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * Builds a row's `content` and `content_parts` values, with credentials redacted and each string
 * truncated to [maxLength] bytes.
 *
 * A parse given an offloader uploads binary parts, and text parts over 32 KiB or [maxLength], and
 * references each upload, with [connectionId] as its authorizer, instead of logging it inline. The
 * uploaded objects are named under [gcsPathPrefix], if it has any path segment.
 */
internal class Parser(
  private val maxLength: Int,
  private val connectionId: String? = null,
  gcsPathPrefix: String? = null,
  private val dateProvider: () -> LocalDate = { LocalDate.now(ZoneOffset.UTC) },
  private val uidProvider: () -> String = { UUID.randomUUID().toString().replace("-", "") },
) {
  // Empty, or the normalized prefix and the slash that ends it.
  private val folderPrefix: String =
    normalizePathPrefix(gcsPathPrefix).let { if (it.isEmpty()) it else "$it/" }

  internal data class ParsedContent(
    val parts: List<JsonNode>,
    val content: JsonNode,
    val isTruncated: Boolean,
  )

  private data class ParsedContentObject(
    val parts: ArrayNode,
    val summary: String,
    val isTruncated: Boolean,
  )

  /** Where one parse uploads parts: objects named [prefix], then the content and part ordinals. */
  private class Upload(val offloader: ContentOffloader, val prefix: String) {
    fun path(contentOrdinal: Int, partIndex: Int, extension: String): String =
      "${prefix}_c${contentOrdinal}_p$partIndex$extension"
  }

  /**
   * Parses [content]; with an [offloader], parts too large or binary to log inline are uploaded to
   * objects named after [traceId] and [spanId].
   */
  suspend fun parse(
    content: Any?,
    traceId: String = "",
    spanId: String = "",
    offloader: ContentOffloader? = null,
  ): ParsedContent {
    val upload = offloader?.let { Upload(it, objectPrefix(traceId, spanId)) }
    if (content is LlmRequest) {
      val jsonPayload = mapper.createObjectNode()
      val messages = mapper.createArrayNode()
      val contentParts = mapper.createArrayNode()
      var isTruncated = false

      for ((ordinal, c) in content.contents.withIndex()) {
        val res = parseContentObject(c, upload, ordinal)
        isTruncated = isTruncated || res.isTruncated
        contentParts.addAll(res.parts)
        val message = mapper.createObjectNode()
        message.put("role", c.role ?: UNKNOWN)
        message.put("content", res.summary)
        messages.add(message)
      }
      if (messages.size() > 0) {
        jsonPayload.set<JsonNode>("prompt", messages)
      }
      val sysInstruction = content.config.systemInstruction
      if (sysInstruction != null) {
        val res = parseContentObject(sysInstruction, upload, content.contents.size)
        isTruncated = isTruncated || res.isTruncated
        contentParts.addAll(res.parts)
        jsonPayload.put("system_prompt", res.summary)
      }
      return ParsedContent(contentParts.toList(), jsonPayload, isTruncated)
    }

    if (content is LlmResponse) {
      val jsonPayload = mapper.createObjectNode()
      var isTruncated = false
      content.content?.let {
        val formatted = formatContent(it)
        jsonPayload.put("response", formatted.text)
        isTruncated = formatted.isChanged
      }

      content.usageMetadata?.let { usage ->
        val usageNode = mapper.createObjectNode()
        usage.promptTokenCount?.let { usageNode.put("prompt", it) }
        usage.candidatesTokenCount?.let { usageNode.put("completion", it) }
        usage.totalTokenCount?.let { usageNode.put("total", it) }
        if (!usageNode.isEmpty) {
          jsonPayload.set<JsonNode>("usage", usageNode)
        }
      }

      val payload: JsonNode = if (jsonPayload.isEmpty) mapper.nullNode() else jsonPayload
      return ParsedContent(emptyList(), payload, isTruncated)
    }

    if (content is Content || content is Part) {
      val parsed = parseContentObject(content, upload, contentOrdinal = 0)
      val summaryNode = mapper.createObjectNode()
      summaryNode.put("text_summary", parsed.summary)
      return ParsedContent(parsed.parts.toList(), summaryNode, parsed.isTruncated)
    }

    val result =
      if (content is String) smartTruncateText(content, maxLength)
      else smartTruncate(content, maxLength)
    return ParsedContent(emptyList(), result.node, result.isTruncated)
  }

  /**
   * Formats [texts] as `text: '...'` entries joined by ` | `.
   *
   * [SanitizedText.isChanged] reports redaction as well as truncation.
   */
  fun formatText(texts: List<String>): SanitizedText {
    val sanitized = texts.map { sanitizeText(it, maxLength) }
    val joined = sanitized.joinToString(" | ") { "text: '${it.text}'" }
    val truncated = truncate(joined, maxLength)
    return SanitizedText(truncated, sanitized.any { it.isChanged } || truncated != joined)
  }

  /**
   * Formats the parts of [content] as entries such as `text: '...'` joined by ` | `, or as `None`.
   *
   * [SanitizedText.isChanged] reports redaction as well as truncation.
   */
  fun formatContent(content: Content): SanitizedText {
    if (content.parts.isEmpty()) return SanitizedText("None", isChanged = false)
    var isChanged = false
    val parts =
      content.parts.map { part ->
        val text = part.text
        val functionCall = part.functionCall
        val functionResponse = part.functionResponse
        val executableCode = part.executableCode
        val codeExecutionResult = part.codeExecutionResult
        when {
          !text.isNullOrEmpty() -> {
            val sanitized = sanitizeText(text, maxLength)
            isChanged = isChanged || sanitized.isChanged
            "text: '${sanitized.text}'"
          }
          functionCall != null -> {
            val sanitized = sanitizeText(functionCall.name, maxLength)
            isChanged = isChanged || sanitized.isChanged
            "call: ${sanitized.text}"
          }
          functionResponse != null -> {
            val sanitized = sanitizeText(functionResponse.name, maxLength)
            isChanged = isChanged || sanitized.isChanged
            "resp: ${sanitized.text}"
          }
          executableCode != null -> {
            val language = executableCode.language?.name?.ifEmpty { null } ?: UNKNOWN
            val sanitized = sanitizeText(executableCode.code.orEmpty(), maxLength)
            isChanged = isChanged || sanitized.isChanged
            "Executable code ($language): ${sanitized.text}"
          }
          codeExecutionResult != null -> {
            val outcome = codeExecutionResult.outcome?.name?.ifEmpty { null } ?: UNKNOWN
            val sanitized = sanitizeText(codeExecutionResult.output.orEmpty(), maxLength)
            isChanged = isChanged || sanitized.isChanged
            "Code execution result ($outcome): ${sanitized.text}"
          }
          else -> "other"
        }
      }
    val joined = parts.joinToString(" | ")
    val truncated = truncate(joined, maxLength)
    return SanitizedText(truncated, isChanged || truncated != joined)
  }

  private suspend fun parseContentObject(
    content: Any?,
    upload: Upload?,
    contentOrdinal: Int,
  ): ParsedContentObject {
    val parts: List<Part> =
      when (content) {
        is Content -> content.parts
        is Part -> listOf(content)
        else -> emptyList()
      }

    val contentParts = mapper.createArrayNode()
    val summaries = mutableListOf<String>()
    var isTruncated = false

    for ((index, part) in parts.withIndex()) {
      val res = processPart(part, index, upload, contentOrdinal)
      contentParts.add(res.node)
      isTruncated = isTruncated || res.isTruncated
      res.summary?.let { summaries.add(it) }
    }

    val summary = summaries.joinToString(" | ")
    val truncatedSummary = truncate(summary, maxLength)
    if (truncatedSummary != summary) isTruncated = true
    return ParsedContentObject(contentParts, truncatedSummary, isTruncated)
  }

  /** A `content_parts` entry and what it adds to the content summary. */
  private data class ProcessedPart(
    val node: JsonNode,
    val summary: String?,
    val isTruncated: Boolean,
  )

  private suspend fun processPart(
    part: Part,
    index: Int,
    upload: Upload?,
    contentOrdinal: Int,
  ): ProcessedPart {
    val partNode = mapper.createObjectNode()
    partNode.put("part_index", index)
    partNode.put("mime_type", "text/plain")
    partNode.putNull("uri")
    partNode.putNull("text")
    partNode.put("part_attributes", "{}")
    partNode.put("storage_mode", "INLINE")
    partNode.putNull("object_ref")

    val fileData = part.fileData
    if (fileData != null) {
      partNode.put("storage_mode", "EXTERNAL_URI")
      val uri = fileData.fileUri?.let { sanitizeExternalUri(it) }
      if (uri != null) partNode.put("uri", uri.text)
      fileData.mimeType?.let { partNode.put("mime_type", it) }
      return ProcessedPart(partNode, summary = null, isTruncated = uri?.isChanged == true)
    }

    val inlineData = part.inlineData
    if (inlineData != null) {
      val mimeType = inlineData.mimeType?.ifEmpty { null } ?: OCTET_STREAM_MIME_TYPE
      partNode.put("mime_type", mimeType)
      if (upload == null) {
        partNode.put("text", BINARY_DATA_MESSAGE)
      } else {
        val path = upload.path(contentOrdinal, index, GcsOffloader.extensionForMimeType(mimeType))
        val data = inlineData.data ?: ByteArray(0)
        val offloaded = offload(upload, data, mimeType, path, partNode, kind = "binary")
        partNode.put("text", if (offloaded) MEDIA_OFFLOADED_MESSAGE else UPLOAD_FAILED_MESSAGE)
      }
      return ProcessedPart(partNode, summary = null, isTruncated = false)
    }

    val text = part.text
    if (!text.isNullOrEmpty()) {
      // Redacted before it can be uploaded; only the inline copy is cut to the budget.
      val redacted = smartTruncateText(text, Int.MAX_VALUE)
      val safeText = redacted.node.asText()
      if (upload != null) {
        val utf8 = safeText.toByteArray(UTF_8)
        val path = upload.path(contentOrdinal, index, ".txt")
        if (
          (utf8.size > INLINE_TEXT_LIMIT_BYTES || utf8.size > maxLength) &&
            offload(upload, utf8, TEXT_MIME_TYPE, path, partNode, kind = "text")
        ) {
          partNode.put("text", offloadedPreview(utf8))
          // Offloaded text is referenced from content_parts, so the inline summary leaves it out.
          return ProcessedPart(partNode, summary = null, redacted.isTruncated)
        }
      }
      val cleanText = truncate(safeText, maxLength)
      partNode.put("text", cleanText)
      return ProcessedPart(partNode, cleanText, redacted.isTruncated || cleanText != safeText)
    }

    val fc = part.functionCall
    if (fc != null) {
      val res = serializePartModel("name" to fc.name, "args" to fc.args, "id" to fc.id)
      val name = res.node.path("name").asText().ifEmpty { UNKNOWN }
      val attributes = mapper.createObjectNode()
      // The name stays beside the call, for readers of rows that hold only the name.
      attributes.put("function_name", name)
      attributes.set<JsonNode>("function_call", res.node)
      partNode.put("mime_type", "application/json")
      partNode.put("text", "Function: $name")
      partNode.put("part_attributes", attributes.toString())
      return ProcessedPart(partNode, summary = null, isTruncated = res.isTruncated)
    }

    val functionResponse = part.functionResponse
    if (functionResponse != null) {
      val res =
        serializePartModel(
          "name" to functionResponse.name,
          "response" to functionResponse.response,
          "id" to functionResponse.id,
        )
      val summary = "Function response: ${res.node.path("name").asText().ifEmpty { UNKNOWN }}"
      partNode.put("mime_type", "application/json")
      partNode.put("text", summary)
      partNode.put("part_attributes", partAttributes("function_response", res.node))
      return ProcessedPart(partNode, summary, res.isTruncated)
    }

    val executableCode = part.executableCode
    if (executableCode != null) {
      val res =
        serializePartModel(
          "code" to executableCode.code,
          "language" to executableCode.language?.name,
          "id" to executableCode.id,
        )
      val language = res.node.path("language").asText().ifEmpty { UNKNOWN }
      val code = res.node.path("code").asText()
      partNode.put("text", code)
      partNode.put("part_attributes", partAttributes("executable_code", res.node))
      return ProcessedPart(partNode, "Executable code ($language): $code", res.isTruncated)
    }

    val codeExecutionResult = part.codeExecutionResult
    if (codeExecutionResult != null) {
      val res =
        serializePartModel(
          "outcome" to codeExecutionResult.outcome?.name,
          "output" to codeExecutionResult.output,
          "id" to codeExecutionResult.id,
        )
      val outcome = res.node.path("outcome").asText().ifEmpty { UNKNOWN }
      val output = res.node.path("output").asText()
      partNode.put("text", output)
      partNode.put("part_attributes", partAttributes("code_execution_result", res.node))
      return ProcessedPart(partNode, "Code execution result ($outcome): $output", res.isTruncated)
    }

    return ProcessedPart(partNode, summary = null, isTruncated = false)
  }

  /**
   * Uploads [data] to [path] and points [partNode] at it, or returns false if the upload fails.
   *
   * The warning names only the [kind] of part, the exception class and any HTTP status, never the
   * content.
   */
  private suspend fun offload(
    upload: Upload,
    data: ByteArray,
    mimeType: String,
    path: String,
    partNode: ObjectNode,
    kind: String,
  ): Boolean {
    val uri =
      try {
        upload.offloader.uploadContent(data, mimeType, path)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // The status tells a missing bucket (404) or grant (403) from an outage.
        val code = (e as? StorageException)?.code?.takeIf { it != StorageException.UNKNOWN_CODE }
        val status = if (code == null) "" else ", HTTP $code"
        logger.warn { "Failed to offload $kind content to GCS (${e::class.simpleName}$status)." }
        return false
      }
    partNode.put("storage_mode", GCS_REFERENCE)
    partNode.put("uri", uri)
    partNode.set<JsonNode>("object_ref", objectRef(uri, mimeType))
    return true
  }

  // BigQuery reads `details` as JSON, so the stream writer expects a JSON string.
  private fun objectRef(uri: String, mimeType: String): ObjectNode =
    mapper.createObjectNode().apply {
      put("uri", uri)
      putNull("version")
      put("authorizer", connectionId)
      put(
        "details",
        mapper.writeValueAsString(mapOf("gcs_metadata" to mapOf("content_type" to mimeType))),
      )
    }

  // Up to 200 UTF-8 bytes, within the budget and cut at a character boundary.
  private fun offloadedPreview(utf8: ByteArray): String {
    var end =
      minOf(MAX_OFFLOADED_PREVIEW_BYTES, maxLength - OFFLOADED_SUFFIX.length, utf8.size)
        .coerceAtLeast(0)
    // A continuation byte (10xxxxxx) at the cut would split a character.
    while (end in 1 until utf8.size && (utf8[end].toInt() and 0xC0) == 0x80) end--
    return String(utf8, 0, end, UTF_8) + OFFLOADED_SUFFIX
  }

  // `[<prefix>/]<UTC date>/<trace id>/<span id>_<uid>`; the uid keeps every parse's objects apart.
  private fun objectPrefix(traceId: String, spanId: String): String {
    val dateFolder = "$folderPrefix${dateProvider()}/"
    // The trace id closes the folder path, which a hierarchical namespace bounds.
    val maxTraceBytes =
      minOf(MAX_TRACE_BYTES, MAX_FOLDER_PATH_BYTES - utf8ByteLength(dateFolder) - 1)
        .coerceAtLeast(MIN_TRACE_BYTES)
    val trace = boundedSegment(pathSegment(traceId, NO_TRACE), maxTraceBytes)
    val span = boundedSegment(pathSegment(spanId, NO_SPAN), MAX_SPAN_BYTES)
    val uid = boundedSegment(uidProvider(), MAX_UID_BYTES)
    return "$dateFolder$trace/${span}_$uid"
  }

  // Drops null fields, redacts and bounds the rest.
  private fun serializePartModel(
    vararg fields: Pair<String, Any?>
  ): JsonFormatter.TruncationResult {
    val truncated = smartTruncate(fields.filter { it.second != null }.toMap(), maxLength)
    val sanitized = sanitizeStrings(truncated.node)
    return JsonFormatter.TruncationResult(
      sanitized.node,
      truncated.isTruncated || sanitized.isTruncated,
    )
  }

  private fun sanitizeStrings(node: JsonNode): JsonFormatter.TruncationResult =
    when {
      node.isTextual -> {
        val sanitized = sanitizeText(node.asText(), maxLength)
        JsonFormatter.TruncationResult(
          if (sanitized.text == node.asText()) node else mapper.valueToTree(sanitized.text),
          sanitized.isChanged,
        )
      }
      node.isObject -> {
        val out = mapper.createObjectNode()
        var changed = false
        var collisions = 0
        for ((key, value) in node.properties()) {
          val redactItem = isSensitiveKey(decodeAsciiEscapes(key))
          val sanitizedKey = sanitizeText(key, maxLength)
          var safeKey = sanitizedKey.text
          while (out.has(safeKey)) {
            collisions++
            safeKey = "[KEY_COLLISION_$collisions]${sanitizedKey.text}"
            changed = true
          }
          if (redactItem) {
            out.put(safeKey, JsonFormatter.REDACTED_MESSAGE)
            val itemReplaced = !value.isTextual || value.asText() != JsonFormatter.REDACTED_MESSAGE
            changed = changed || sanitizedKey.isChanged || itemReplaced
          } else {
            val safeValue = sanitizeStrings(value)
            out.set<JsonNode>(safeKey, safeValue.node)
            changed = changed || sanitizedKey.isChanged || safeValue.isTruncated
          }
        }
        JsonFormatter.TruncationResult(out, changed)
      }
      node.isArray -> {
        val out = mapper.createArrayNode()
        var changed = false
        for (element in node) {
          val safeElement = sanitizeStrings(element)
          out.add(safeElement.node)
          changed = changed || safeElement.isTruncated
        }
        JsonFormatter.TruncationResult(out, changed)
      }
      else -> JsonFormatter.TruncationResult(node, isTruncated = false)
    }

  private fun partAttributes(key: String, value: JsonNode): String =
    mapper.createObjectNode().set<JsonNode>(key, value).toString()

  /**
   * Redacts credentials in a file URI but keeps its location.
   *
   * A URI with userinfo is replaced whole. Otherwise key-named path segments and the segment after
   * them, sensitive query values, and credentials that [sanitizeText] finds in any component are
   * redacted, with percent-escapes decoded before the key checks.
   */
  private fun sanitizeExternalUri(uri: String): SanitizedText {
    val groups =
      URI_RE.matchEntire(uri)?.groups ?: return SanitizedText(REDACTED_URI, isChanged = true)
    if (groups[AUTHORITY_GROUP]?.value?.contains('@') == true) {
      return SanitizedText(REDACTED_URI, isChanged = true)
    }
    val sanitized = buildString {
      groups[SCHEME_GROUP]?.let { append(it.value) }
      groups[AUTHORITY_WITH_SLASHES_GROUP]?.let { append(it.value) }
      append(sanitizeUriPath(groups[PATH_GROUP]?.value.orEmpty()))
      groups[QUERY_GROUP]?.let { append('?').append(sanitizeUriQuery(it.value)) }
      groups[FRAGMENT_GROUP]?.let { append('#').append(redactUriComponent(it.value)) }
    }
    val result = truncate(sanitized, maxLength)
    return SanitizedText(result, result != uri)
  }

  // The whole URI is truncated afterwards, so a component gets no budget of its own.
  private fun redactUriComponent(text: String): String = sanitizeText(text, Int.MAX_VALUE).text

  private fun sanitizeUriPath(path: String): String {
    var redactNext = false
    return path.split('/').joinToString("/") { segment ->
      when {
        segment.isEmpty() -> segment
        redactNext -> {
          redactNext = false
          ENCODED_REDACTED
        }
        isSensitiveKey(decodeAsciiEscapes(segment)) -> {
          redactNext = true
          ENCODED_REDACTED
        }
        else -> {
          val redacted = redactUriComponent(segment)
          if (redacted == segment) segment else percentEncode(redacted)
        }
      }
    }
  }

  // Splits only on `&` so a `;` inside a value stays with its parameter.
  private fun sanitizeUriQuery(query: String): String =
    query.split('&').joinToString("&", transform = ::sanitizeQueryParameter)

  // A sensitive name hides its whole value; every key is still scrubbed for inline credentials.
  private fun sanitizeQueryParameter(parameter: String): String {
    val separator = parameter.indexOf('=')
    val rawKey = if (separator < 0) parameter else parameter.substring(0, separator)
    val safeKey = redactQueryComponent(rawKey)
    if (separator < 0) return safeKey ?: parameter
    if (isSensitiveQueryKey(rawKey)) return "${safeKey ?: rawKey}=$ENCODED_REDACTED"
    val rawValue = parameter.substring(separator + 1)
    val safeValue = redactQueryComponent(rawValue)
    // A parameter without a credential keeps its spelling, such as a literal `+`.
    if (safeKey == null && safeValue == null) return parameter
    return "${safeKey ?: rawKey}=${safeValue ?: rawValue}"
  }

  // Returns [raw] redacted and percent-encoded again, or null if it holds no credential.
  private fun redactQueryComponent(raw: String): String? {
    val literal = percentDecode(raw)
    val safeLiteral = redactUriComponent(literal)
    if ('+' !in raw) return safeLiteral.takeIf { it != literal }?.let(::percentEncode)
    val form = percentDecode(raw.replace('+', ' '))
    val safeForm = redactUriComponent(form)
    val literalChanged = safeLiteral != literal
    val formChanged = safeForm != form
    // Keep one reading when only it redacts or both agree; fail closed when they disagree.
    val chosen =
      when {
        !literalChanged && !formChanged -> return null
        literalChanged && !formChanged -> safeLiteral
        !literalChanged -> safeForm
        safeLiteral == safeForm -> safeLiteral
        isFormEncodedJson(literal, form) -> safeForm
        else -> REDACTED_TEXT_MESSAGE
      }
    return percentEncode(chosen)
  }

  companion object {
    private const val BINARY_DATA_MESSAGE = "[BINARY DATA]"
    private const val MEDIA_OFFLOADED_MESSAGE = "[MEDIA OFFLOADED]"
    private const val UPLOAD_FAILED_MESSAGE = "[UPLOAD FAILED]"
    private const val OFFLOADED_SUFFIX = "... [OFFLOADED]"
    private const val GCS_REFERENCE = "GCS_REFERENCE"
    private const val TEXT_MIME_TYPE = "text/plain"
    private const val OCTET_STREAM_MIME_TYPE = "application/octet-stream"
    private const val NO_TRACE = "no_trace"
    private const val NO_SPAN = "no_span"
    private const val UNKNOWN = "unknown"
    private const val REDACTED_URI = "[REDACTED_SENSITIVE_URI]"
    private const val REDACTED_TEXT_MESSAGE = "[REDACTED_SENSITIVE_TEXT]"
    private const val ENCODED_REDACTED = "%5BREDACTED%5D"

    // Text longer than this many UTF-8 bytes is uploaded to Cloud Storage instead of inline.
    private const val INLINE_TEXT_LIMIT_BYTES = 32 * 1024
    private const val MAX_OFFLOADED_PREVIEW_BYTES = 200

    // A hierarchical-namespace bucket caps a folder path, trailing slash included, at 512 bytes.
    private const val MAX_FOLDER_PATH_BYTES = 512
    // Bounds on the ids in an object name, which with the folder path keep it under 1024 bytes.
    private const val MAX_TRACE_BYTES = 128
    private const val MIN_TRACE_BYTES = 20
    private const val MAX_SPAN_BYTES = 128
    private const val MAX_UID_BYTES = 64
    private const val SEGMENT_HASH_CHARS = 16

    private val logger = LoggerFactory.getLogger(Parser::class)

    // Object names keep only these characters of the trace and span ids.
    private val UNSAFE_PATH_CHARS = Regex("[^A-Za-z0-9_-]")

    // RFC 3986 appendix B: every component is optional, so any string splits.
    private val URI_RE = Regex("""(?s)(([^:/?#]+):)?(//([^/?#]*))?([^?#]*)(\?([^#]*))?(#(.*))?""")
    private const val SCHEME_GROUP = 1
    private const val AUTHORITY_WITH_SLASHES_GROUP = 3
    private const val AUTHORITY_GROUP = 4
    private const val PATH_GROUP = 5
    private const val QUERY_GROUP = 7
    private const val FRAGMENT_GROUP = 9

    // Parses a run of `%XX` escapes into its bytes.
    private val PERCENT_ESCAPES: HexFormat = HexFormat.of().withPrefix("%")

    // Reads strict single-document JSON with no trailing tokens.
    private val JSON_READER = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    private fun pathSegment(id: String, fallback: String): String =
      id.replace(UNSAFE_PATH_CHARS, "_").ifEmpty { fallback }

    // Cuts a [segment] over [maxBytes] and ends it in a hash of the whole, so that it stays unique.
    private fun boundedSegment(segment: String, maxBytes: Int): String {
      if (utf8ByteLength(segment) <= maxBytes) return segment
      val hash = "_" + sha256Hex(segment).take(SEGMENT_HASH_CHARS)
      return truncateUtf8Prefix(segment, maxBytes - hash.length) + hash
    }

    // Whether a query parameter is named like a credential, however its name is escaped or padded.
    private fun isSensitiveQueryKey(rawKey: String): Boolean {
      fun matches(candidate: String): Boolean =
        isSensitiveKey(
          decodeAsciiEscapes(percentDecode(candidate)).trim { it.isWhitespace() || it == '\uFEFF' }
        )
      return matches(rawKey) || ('+' in rawKey && matches(rawKey.replace('+', ' ')))
    }

    // Decodes each run of %XX escapes as UTF-8; a `+` and a malformed escape stay as they are.
    private fun percentDecode(text: String): String {
      if ('%' !in text) return text
      return buildString(text.length) {
        var i = 0
        while (i < text.length) {
          var end = i
          while (isPercentEscape(text, end)) end += 3
          if (end == i) {
            append(text[i++])
          } else {
            append(PERCENT_ESCAPES.parseHex(text, i, end).toString(UTF_8))
            i = end
          }
        }
      }
    }

    private fun isPercentEscape(text: String, at: Int): Boolean =
      at + 2 < text.length &&
        text[at] == '%' &&
        HexFormat.isHexDigit(text[at + 1].code) &&
        HexFormat.isHexDigit(text[at + 2].code)

    // Whether every `+` decoded to a space lies outside JSON strings and [form] parses as JSON.
    private fun isFormEncodedJson(literal: String, form: String): Boolean {
      val trimmed = form.trimStart()
      if (!trimmed.startsWith('{') && !trimmed.startsWith('[')) return false
      var inString = false
      var escaped = false
      for (i in form.indices) {
        val c = form[i]
        if (inString && literal[i] != c) return false
        when {
          escaped -> escaped = false
          inString && c == '\\' -> escaped = true
          c == '"' -> inString = !inString
        }
      }
      return try {
        JSON_READER.readTree(form)
        true
      } catch (_: JsonProcessingException) {
        false
      }
    }

    // Leaves only RFC 3986 unreserved characters literal.
    private fun percentEncode(text: String): String =
      URLEncoder.encode(text, UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
  }
}
