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

package com.google.adk.kt.agents

import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.Part

/**
 * The deepest container whose entries are searched for media: the value a tool returns, and one
 * container inside it. Searching further would walk a tool's own data on every call, and the bound
 * also stops a result that contains itself.
 */
private const val MAX_MEDIA_CONTAINER_DEPTH = 1

/** A tool result with its media taken out, and that media (empty when it had none). */
internal class ExtractedMedia(
  val remaining: Any?,
  val parts: List<FunctionResponsePart> = emptyList(),
)

/**
 * Moves the media in a tool's [result] into function-response parts: each [Part] holding bytes or a
 * file URI with a MIME type, found alone or in the returned [Map] or [List] or one container inside
 * it. A result without media comes back as it is, and one that was all media as an empty map. A map
 * holding only [BaseTool.RESULT_KEY] is searched as its value, because `@Tool` and reflective tools
 * wrap every result that way, and after-tool callbacks receive a non-map result wrapped the same
 * way.
 */
internal fun extractMediaParts(result: Any?): ExtractedMedia {
  if (result !is Map<*, *> || result.size != 1 || !result.containsKey(BaseTool.RESULT_KEY)) {
    return extractMedia(result, depth = 0)
  }
  val inner = extractMedia(result[BaseTool.RESULT_KEY], depth = 0)
  if (inner.parts.isEmpty()) return ExtractedMedia(result)
  val remaining = inner.remaining
  return ExtractedMedia(
    if (remaining.isEmptyMap()) remaining else mapOf(BaseTool.RESULT_KEY to remaining),
    inner.parts,
  )
}

private fun extractMedia(value: Any?, depth: Int): ExtractedMedia {
  value.asFunctionResponsePart()?.let {
    return ExtractedMedia(emptyMap<String, Any?>(), listOf(it))
  }
  val parts = mutableListOf<FunctionResponsePart>()
  val remaining: Any =
    when (value) {
      is Map<*, *> ->
        buildMap<Any?, Any?> {
          for ((key, entry) in value) {
            val kept = keptEntry(entry, parts, depth)
            if (kept !== Dropped) put(key, kept)
          }
        }
      is List<*> -> value.map { keptEntry(it, parts, depth) }.filter { it !== Dropped }
      else -> return ExtractedMedia(value)
    }
  if (parts.isEmpty()) return ExtractedMedia(value)
  val keptNothing =
    when (remaining) {
      is Map<*, *> -> remaining.isEmpty()
      is List<*> -> remaining.isEmpty()
      else -> false
    }
  return ExtractedMedia(if (keptNothing) emptyMap<String, Any?>() else remaining, parts)
}

/** Marks an entry that was media, or a container left empty once its media was taken out. */
private object Dropped

/** Adds the media in [entry] to [parts] and returns what is left of it, or [Dropped]. */
private fun keptEntry(entry: Any?, parts: MutableList<FunctionResponsePart>, depth: Int): Any? {
  entry.asFunctionResponsePart()?.let {
    parts += it
    return Dropped
  }
  if (depth >= MAX_MEDIA_CONTAINER_DEPTH || (entry !is Map<*, *> && entry !is List<*>)) return entry
  val nested = extractMedia(entry, depth + 1)
  if (nested.parts.isEmpty()) return entry
  parts += nested.parts
  return if (nested.remaining.isEmptyMap()) Dropped else nested.remaining
}

private fun Any?.isEmptyMap(): Boolean = this is Map<*, *> && isEmpty()

/** This value as function-response media, or null unless it is a [Part] whose media is typed. */
private fun Any?.asFunctionResponsePart(): FunctionResponsePart? {
  if (this !is Part) return null
  val bytes = inlineData?.data
  val blobType = inlineData?.mimeType
  if (bytes != null && !blobType.isNullOrEmpty()) {
    return FunctionResponsePart(
      inlineData = FunctionResponseBlob(mimeType = blobType, data = bytes)
    )
  }
  val uri = fileData?.fileUri
  val fileType = fileData?.mimeType
  if (!uri.isNullOrEmpty() && !fileType.isNullOrEmpty()) {
    return FunctionResponsePart(
      fileData = FunctionResponseFileData(mimeType = fileType, fileUri = uri)
    )
  }
  return null
}
