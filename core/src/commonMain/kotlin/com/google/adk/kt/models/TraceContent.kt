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

import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part

/**
 * Returns this part without its thought signature. The model round-trips the signature through the
 * history, so a span would repeat its bytes on every later call.
 */
internal fun Part.withoutThoughtSignature(): Part =
  if (thoughtSignature == null) this else copy(thoughtSignature = null)

/**
 * Returns this part with the bytes left out of its function response's inline media, including a
 * [Part] left in its `response`, so a span never carries raw media.
 */
internal fun Part.withoutFunctionResponseBytes(): Part {
  val response = functionResponse ?: return this
  return copy(
    functionResponse =
      response.copy(
        response = response.response.withoutPartBytes(),
        parts = response.parts.map { it.copy(inlineData = it.inlineData?.copy(data = null)) },
      )
  )
}

/**
 * Returns [value] with the bytes left out of each [Part] in it, alone or in a [Content], map or
 * list, at any depth, and without `data` in a blob's wire form, as a reloaded session holds it. A
 * tool result can keep a part whose media did not move into the function response's parts, such
 * as one with no MIME type.
 */
internal fun withoutPartBytes(value: Any?): Any? =
  when (value) {
    is Part -> value.withoutInlineBytes()
    is Content -> value.copy(parts = value.parts.map { it.withoutInlineBytes() })
    is Map<*, *> -> value.withoutPartBytes()
    is List<*> -> value.map(::withoutPartBytes)
    else -> value
  }

private fun <K> Map<K, *>.withoutPartBytes(): Map<K, Any?> = mapValues { (key, entry) ->
  val blob = if (key is String && key in INLINE_DATA_KEYS) entry.asBlobWireForm() else null
  blob?.filterKeys { it != "data" } ?: withoutPartBytes(entry)
}

/** The keys a part's wire form holds its inline media under, in either JSON naming. */
private val INLINE_DATA_KEYS = setOf("inlineData", "inline_data")

private val BLOB_WIRE_KEYS = setOf("data", "mimeType", "mime_type", "displayName", "display_name")

/** This value if it is a blob's wire form with encoded bytes, else null. */
private fun Any?.asBlobWireForm(): Map<*, *>? =
  (this as? Map<*, *>)?.takeIf { map ->
    map["data"] is String && map.all { (k, v) -> k in BLOB_WIRE_KEYS && (v == null || v is String) }
  }

private fun Part.withoutInlineBytes(): Part =
  copy(inlineData = inlineData?.copy(data = null)).withoutFunctionResponseBytes()

/**
 * Returns this content with each inline media part replaced by its MIME type and byte count, and
 * the other parts [withoutThoughtSignature] and [withoutFunctionResponseBytes], so a span stays
 * small and readable.
 */
internal fun Content.withInlineDataSummarized(): Content =
  copy(
    parts =
      parts.map { part ->
        val blob =
          part.inlineData
            ?: return@map part.withoutThoughtSignature().withoutFunctionResponseBytes()
        val mimeType = blob.mimeType?.takeIf { it.isNotEmpty() } ?: "unknown"
        Part(text = "<inline_data: $mimeType, ${blob.data?.size ?: 0} bytes>")
      }
  )
