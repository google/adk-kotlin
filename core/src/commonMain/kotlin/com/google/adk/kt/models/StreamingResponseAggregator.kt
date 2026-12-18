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

package com.google.adk.kt.models

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.logging.Logger
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.types.CitationMetadata
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.PartialArg
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.UsageMetadata
import kotlin.jvm.JvmOverloads
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Aggregates partial streaming responses into a single, cohesive response.
 *
 * This class processes a stream of [LlmResponse] objects, handling partial text and function call
 * arguments by buffering and merging them into complete [Part]s as they arrive.
 *
 * The [processResponse] method should be called for each response in the stream. After all
 * responses have been processed, the [aggregate] method should be called to retrieve the final
 * aggregated [LlmResponse] containing all parts in the order they were received by the aggregator.
 */
@FrameworkInternalApi
class StreamingResponseAggregator
internal constructor(private val dedupByModelId: Boolean, private val logger: Logger) {

  /**
   * @param dedupByModelId whether the final response keeps only the first function call per
   *   model-provided ID and logs a warning when a dropped call differs from the kept one; on by
   *   default for every caller. A provider that identifies a call by its position, so two calls
   *   with one ID are two calls, must pass false. Calls without a model-provided ID are always
   *   kept.
   */
  @JvmOverloads constructor(dedupByModelId: Boolean = true) : this(dedupByModelId, defaultLogger)

  private val mutex = Mutex()
  private var lastResponse: LlmResponse? = null
  private var usageMetadata: UsageMetadata? = null
  private var groundingMetadata: GroundingMetadata? = null
  private var citationMetadata: CitationMetadata? = null
  private var finishReason: FinishReason? = null
  private var errorMessage: String? = null

  private val partsSequence = mutableListOf<Part>()
  private val currentTextBuffer = StringBuilder()
  private var currentTextIsThought: Boolean? = null

  // Kept apart from the function call's slot below so an interleaved chunk cannot flush one part
  // carrying the other's signature.
  private var currentTextThoughtSignature: ByteArray? = null

  private var currentFcName: String? = null
  private val currentFcArgs = mutableMapOf<String, Any?>()
  // String chunks per parsed path, joined once on flush; joining on every chunk is quadratic.
  private val currentFcArgBuffers = mutableMapOf<List<Any>, StringBuilder>()
  private var currentFcId: String? = null
  private var currentThoughtSignature: ByteArray? = null
  // Where the call started in partsSequence, so parts that arrive later stay after it.
  private var currentFcIndex = -1

  /**
   * Processes a single model response from a stream, adding its content to the aggregation buffer.
   *
   * This method buffers consecutive text parts and merges partial function call arguments received
   * in streaming responses. When the type of content changes (e.g., from text to a function call,
   * or from thought to non-thought text), or when a function call stream ends, the buffered content
   * is flushed as a single [Part] to an internal list. It also accumulates metadata like
   * [UsageMetadata] and [FinishReason] across all responses.
   *
   * @param response The response chunk to process.
   * @return The [LlmResponse] corresponding to the current chunk, marked as partial.
   */
  suspend fun processResponse(response: LlmResponse): LlmResponse = mutex.withLock {
    this.lastResponse = response

    response.usageMetadata?.let { usageMetadata = it }
    response.groundingMetadata?.let { groundingMetadata = it }
    response.citationMetadata?.let { citationMetadata = it }
    response.finishReason?.let { finishReason = it }
    response.errorMessage?.let { errorMessage = it }

    val parts = mutableListOf<Part>()
    for (part in response.content?.parts.orEmpty()) {
      when {
        !part.text.isNullOrEmpty() -> {
          processTextPart(part)
          parts.add(part)
        }
        part.functionCall != null -> parts.add(processFunctionCallPart(part))
        // An empty text part that carries something else falls through to survive on its own;
        // one carrying nothing at all just ends a Gemini 3 stream: the partial keeps it, the final
        // drops it.
        part.isStreamTerminator() -> parts.add(part)
        else -> {
          // Other non-text parts (blobs, etc.)
          flushTextBufferToSequence()
          partsSequence.add(part)
          parts.add(part)
        }
      }
    }

    // In Progressive SSE mode, all intermediate chunks are partial (with any generated ids).
    response.copy(content = response.content?.copy(parts = parts), partial = true)
  }

  /**
   * Flushes any buffered content and returns the final aggregated response.
   *
   * This method should be called once after all streaming responses have been processed via
   * [processResponse]. It ensures any pending text or function call data is added to the parts
   * list, and then constructs a single [LlmResponse] containing all aggregated parts and metadata,
   * with `partial` set to `false`. Calls that repeat a model-provided ID are dropped unless the
   * aggregator was created with `dedupByModelId = false`.
   *
   * @return The final aggregated [LlmResponse], or null if no responses were processed.
   */
  suspend fun aggregate(): LlmResponse? = mutex.withLock {
    val last = lastResponse ?: return@withLock null

    flushTextBufferToSequence()
    flushFunctionCallToSequence()

    val finalErrorCode = finishReason?.takeIf { it != FinishReason.STOP }?.name
    val finalErrorMessage = errorMessage?.takeIf { finishReason != FinishReason.STOP }
    val finalContent =
      if (partsSequence.isEmpty()) {
        null
      } else {
        val parts =
          if (dedupByModelId) partsSequence.withoutRepeatedModelIds() else partsSequence.toList()
        Content(role = Role.MODEL, parts = parts)
      }

    LlmResponse(
      content = finalContent,
      usageMetadata = usageMetadata,
      finishReason = finishReason,
      errorCode = finalErrorCode,
      errorMessage = finalErrorMessage,
      partial = false,
      modelVersion = last.modelVersion,
      citationMetadata = citationMetadata,
      groundingMetadata = groundingMetadata,
    )
  }

  private fun flushTextBufferToSequence() {
    if (currentTextBuffer.isNotEmpty()) {
      partsSequence.add(
        Part(
          text = currentTextBuffer.toString(),
          thought = currentTextIsThought,
          thoughtSignature = currentTextThoughtSignature,
        )
      )
      currentTextBuffer.clear()
      currentTextIsThought = null
      currentTextThoughtSignature = null
    }
  }

  private fun processTextPart(part: Part) {
    // Flush before capturing this chunk's signature below, or the signature of the run starting
    // here lands on the run being flushed.
    if (currentTextBuffer.isNotEmpty() && part.thought != currentTextIsThought) {
      flushTextBufferToSequence()
    }

    // Keep the first signature of the run, as ADK Python does; the merged part takes it in
    // flushTextBufferToSequence.
    if (currentTextThoughtSignature == null && part.thoughtSignature?.isNotEmpty() == true) {
      currentTextThoughtSignature = part.thoughtSignature
    }
    currentTextIsThought = part.thought
    currentTextBuffer.append(part.text)
  }

  /**
   * Aggregates a function call part and returns it for the partial response with an id: the
   * model's, else the open call's for a streamed chunk, else a generated one.
   */
  private fun processFunctionCallPart(part: Part): Part {
    val fc =
      part.functionCall
        ?: throw IllegalStateException(
          "Expected functionCall to be non-null when processing a function call part."
        )

    val name = fc.name.takeIf { it.isNotEmpty() }
    val modelId = fc.id?.takeIf { it.isNotEmpty() }
    // A part without args belongs to the open call; Gemini ends a call with an empty one.
    val streamedPart =
      fc.partialArgs?.isNotEmpty() == true ||
        fc.willContinue == true ||
        (currentFcId != null && fc.args.isEmpty())
    if (!streamedPart) {
      val withId =
        if (modelId != null) part
        else part.copy(functionCall = fc.copy(id = FunctionCall.generateId()))
      // A complete call ends the open one; a nameless one with no open call is dropped and does
      // not split the text.
      if (name != null || currentFcId != null) {
        flushTextBufferToSequence()
        flushFunctionCallToSequence()
      }
      if (name != null) {
        partsSequence.add(withId)
      }
      return withId
    }

    // A new name means a different tool, so the open call ends here.
    if (name != null && currentFcName != null && name != currentFcName) {
      flushTextBufferToSequence()
      flushFunctionCallToSequence()
    }
    val callId =
      currentFcId
        ?: run {
          // Text before the call is complete; parts that arrive while the call is open go after it.
          flushTextBufferToSequence()
          currentFcIndex = partsSequence.size
          (modelId ?: FunctionCall.generateId()).also { currentFcId = it }
        }
    if (name != null) {
      currentFcName = name
    }
    if (part.thoughtSignature?.isNotEmpty() == true && currentThoughtSignature == null) {
      currentThoughtSignature = part.thoughtSignature
    }
    processStreamingFunctionCall(fc)
    // A continuation without its own id carries the call's, so partials and the final match.
    return if (modelId != null) part else part.copy(functionCall = fc.copy(id = callId))
  }

  private fun processStreamingFunctionCall(fc: FunctionCall) {
    for (partialArg in fc.partialArgs.orEmpty()) {
      val jsonPath = partialArg.jsonPath ?: continue
      val pathKeys = jsonPath.toJsonPathKeys()
      if (pathKeys.isEmpty()) continue
      val chunk = partialArg.stringValue
      if (chunk != null) {
        var buffer = currentFcArgBuffers[pathKeys]
        if (buffer == null) {
          // A string at this path always has a live buffer, so a new buffer starts empty.
          buffer = StringBuilder()
          currentFcArgBuffers[pathKeys] = buffer
          // Reserves the key, so the joined value keeps the order its path first arrived in.
          setValueByPath(pathKeys, "")
        }
        buffer.append(chunk)
        continue
      }
      val parsed = parsePartialArg(partialArg) ?: continue
      setValueByPath(pathKeys, parsed.value)
      // The value replaces the path and everything under it, so their buffers must not come back.
      currentFcArgBuffers.keys.removeAll {
        it.size >= pathKeys.size && it.subList(0, pathKeys.size) == pathKeys
      }
    }

    if (fc.willContinue != true) {
      flushTextBufferToSequence()
      flushFunctionCallToSequence()
    }
  }

  private fun flushFunctionCallToSequence() {
    val name = currentFcName
    if (name != null) {
      for ((pathKeys, buffer) in currentFcArgBuffers) {
        setValueByPath(pathKeys, buffer.toString())
      }
      partsSequence.add(
        currentFcIndex,
        Part(
          functionCall = FunctionCall(name = name, args = currentFcArgs.toMap(), id = currentFcId),
          thoughtSignature = currentThoughtSignature,
        ),
      )
    }

    // A call that never got a name is dropped, but its args must not leak into the next one.
    currentFcName = null
    currentFcArgs.clear()
    currentFcArgBuffers.clear()
    currentFcId = null
    currentThoughtSignature = null
    currentFcIndex = -1
  }

  private class ParsedArg(val value: Any?)

  /**
   * The keys of a `jsonPath` such as `$.items[1].name` or `$['a.b']`: names as [String], indices as
   * [Int]. Tokenizes and unescapes as ADK Python's `_parse_json_path`.
   */
  private fun String.toJsonPathKeys(): List<Any> {
    val path = removePrefix("$").removePrefix(".")
    return JSON_PATH_TOKEN.findAll(path)
      .map { match ->
        val (index, singleQuoted, doubleQuoted, name) = match.destructured
        when {
          // An index too large for an Int is out of range, so the value is dropped.
          index.isNotEmpty() -> index.toIntOrNull() ?: Int.MAX_VALUE
          match.groups[2] != null -> singleQuoted.unescapeJsonPathKey()
          match.groups[3] != null -> doubleQuoted.unescapeJsonPathKey()
          else -> name.unescapeJsonPathKey()
        }
      }
      .toList()
  }

  private fun String.unescapeJsonPathKey(): String =
    JSON_PATH_ESCAPE.replace(this) { match ->
      val (hex, char) = match.destructured
      if (hex.isNotEmpty()) {
        hex.toInt(16).toChar().toString()
      } else {
        when (char) {
          "n" -> "\n"
          "r" -> "\r"
          "t" -> "\t"
          "b" -> "\b"
          "f" -> "\u000C"
          else -> char
        }
      }
    }

  private fun parsePartialArg(partialArg: PartialArg): ParsedArg? {
    return when {
      partialArg.numberValue != null -> ParsedArg(partialArg.numberValue)
      partialArg.boolValue != null -> ParsedArg(partialArg.boolValue)
      partialArg.nullValue == true -> ParsedArg(null)
      else -> null
    }
  }

  /**
   * Sets [value] at [pathKeys], creating maps and lists on the way and padding a list with nulls up
   * to an index, as ADK Python does. A key that does not fit the value found there is ignored.
   */
  @Suppress("UNCHECKED_CAST")
  private fun setValueByPath(pathKeys: List<Any>, value: Any?) {
    var current: Any = currentFcArgs
    for ((i, key) in pathKeys.withIndex()) {
      val isLast = i == pathKeys.lastIndex
      val next: Any? =
        when {
          isLast -> value
          pathKeys[i + 1] is Int -> mutableListOf<Any?>()
          else -> mutableMapOf<String, Any?>()
        }
      current =
        if (key is Int) {
          val list = current as? MutableList<Any?> ?: return
          if (key > MAX_ARRAY_INDEX) return
          while (list.size <= key) list.add(null)
          if (isLast || list[key] == null) list[key] = next
          list[key]
        } else {
          val map = current as? MutableMap<String, Any?> ?: return
          if (isLast) map[key as String] = next else map.getOrPut(key as String) { next }
          map[key]
        } ?: return
    }
  }

  /**
   * Returns whether this is the empty-text terminator Gemini 3 ends a stream with: empty text and
   * nothing else worth keeping. Rebuilt rather than compared to a single constant, so a terminator
   * that also carries an explicit `thought = false` is still recognised.
   */
  private fun Part.isStreamTerminator(): Boolean =
    text?.isEmpty() == true && this == Part(text = "", thought = thought)

  // Only the final response runs tools, so partial responses may still show a repeated call.
  private fun List<Part>.withoutRepeatedModelIds(): List<Part> {
    val firstById = mutableMapOf<String, FunctionCall>()
    var differing = 0
    val kept = filter { part ->
      val call = part.functionCall
      val id = call?.id
      if (id == null || id.startsWith(FunctionCall.ADK_FUNCTION_CALL_ID_PREFIX)) return@filter true
      val first = firstById[id]
      if (first == null) {
        firstById[id] = call
        return@filter true
      }
      if (first.name != call.name || first.args != call.args) differing++
      false
    }
    // An identical repeat loses nothing; a different call under a kept ID won't run.
    if (differing > 0) {
      logger.warn {
        "Dropped $differing function call(s) that share a model-provided ID with a different call."
      }
    }
    return kept
  }

  private companion object {
    val defaultLogger = LoggerFactory.getLogger(StreamingResponseAggregator::class)

    // Possessive: java.util.regex would recurse once per character and overflow on a long key.
    val JSON_PATH_TOKEN =
      Regex(
        """\[\s*(\d+)\s*]|\['((?:[^'\\]|\\.)*+)']|\["((?:[^"\\]|\\.)*+)"]|\.?((?:[^.\[\]\\]|\\.)++)"""
      )
    val JSON_PATH_ESCAPE = Regex("""\\u([0-9a-fA-F]{4})|\\(.)""")
    const val MAX_ARRAY_INDEX = 10_000
  }
}
