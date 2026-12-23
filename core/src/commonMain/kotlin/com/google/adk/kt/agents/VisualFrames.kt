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

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.platform.storedZip
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.types.Blob
import kotlin.math.round
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** One visual frame of a live run and when it was received, in epoch milliseconds. */
internal data class VisualFrame(val blob: Blob, val timestampMillis: Long)

/** A packed archive and the metadata to save with it: the manifest without its frame list. */
internal class PackedVisualFrames(val archive: ByteArray, val metadata: Map<String, Any?>)

private const val FORMAT_VERSION = 1
private const val DEFAULT_MIME_TYPE = "image/jpeg"
private const val DEFAULT_EXTENSION = "jpeg"
private const val METADATA_FILE_NAME = "metadata.json"

// Other mime types are named .jpeg; readers find each frame through the manifest.
private val FRAME_EXTENSIONS =
  mapOf(
    "image/jpeg" to "jpeg",
    "image/jpg" to "jpeg",
    "image/png" to "png",
    "image/gif" to "gif",
    "image/webp" to "webp",
    "image/bmp" to "bmp",
    "image/tiff" to "tiff",
    "image/heic" to "heic",
    "image/heif" to "heif",
    "image/avif" to "avif",
    "image/svg+xml" to "svg",
  )

private val MANIFEST_JSON = Json {
  prettyPrint = true
  prettyPrintIndent = "  "
}

/**
 * Writes [frames] as an uncompressed ZIP archive, each frame under `frames/` and then a
 * `metadata.json` manifest in format version 1, and returns it with the metadata to save with it.
 * List the frames in the order they were received. Throws [IllegalArgumentException] if [frames] is
 * empty, a frame has no bytes, or a timestamp is lower than the one before it.
 */
@OptIn(FrameworkInternalApi::class)
internal fun packVisualFrames(frames: List<VisualFrame>): PackedVisualFrames {
  require(frames.isNotEmpty()) { "Cannot pack an empty frame list." }
  val payloads: List<ByteArray> = frames.mapIndexed { index, frame ->
    val data = frame.blob.data
    require(data != null && data.isNotEmpty()) { "Frame $index must contain non-empty byte data." }
    require(index == 0 || frame.timestampMillis >= frames[index - 1].timestampMillis) {
      "Frame timestamps must be non-decreasing (frame $index)."
    }
    data
  }
  val mimeTypes = frames.map {
    (it.blob.mimeType?.ifEmpty { null } ?: DEFAULT_MIME_TYPE).lowercase()
  }
  val fileNames = mimeTypes.mapIndexed { index, mimeType ->
    val extension = FRAME_EXTENSIONS[mimeType.substringBefore(';').trim()] ?: DEFAULT_EXTENSION
    "frames/frame_${index.toString().padStart(4, '0')}.$extension"
  }

  val start = frames.first().timestampMillis
  val end = frames.last().timestampMillis
  val duration = end - start
  // Whole numbers are Long, as they read back from a service that stores the metadata as JSON.
  val summary: Map<String, Any?> =
    mapOf(
      "formatVersion" to FORMAT_VERSION.toLong(),
      "type" to "video_frame_sequence",
      "frameCount" to frames.size.toLong(),
      "startTimestampMs" to start,
      "endTimestampMs" to end,
      "durationMs" to duration,
      // Frame-gap rate (0.0 within 1 ms); intentionally rounds scaled binary Double, not decimal.
      "estimatedFps" to
        if (duration > 0) round((frames.size - 1) * 1000.0 / duration * 100) / 100 else 0.0,
    )
  val manifest = buildJsonObject {
    for ((key, value) in summary) put(key, anyToJsonElement(value))
    putJsonArray("frames") {
      frames.forEachIndexed { index, frame ->
        addJsonObject {
          put("frameIndex", index)
          put("offsetMs", frame.timestampMillis - start)
          put("fileName", fileNames[index])
          put("mimeType", mimeTypes[index])
          put("sizeBytes", payloads[index].size)
        }
      }
    }
  }
  val metadata = MANIFEST_JSON.encodeToString(JsonObject.serializer(), manifest)
  val archive =
    storedZip(fileNames.zip(payloads) + (METADATA_FILE_NAME to metadata.encodeToByteArray()))
  return PackedVisualFrames(archive, summary)
}
