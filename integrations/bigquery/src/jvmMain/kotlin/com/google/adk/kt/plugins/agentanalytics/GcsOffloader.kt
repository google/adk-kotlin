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

import com.google.api.gax.rpc.FixedHeaderProvider
import com.google.auth.Credentials
import com.google.cloud.http.HttpTransportOptions
import com.google.cloud.storage.BlobId
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.runInterruptible

/** Stores content that is too large or too binary to log inline, so that a row can reference it. */
internal interface ContentOffloader {
  /**
   * Uploads [data] as a new object at [path] and returns its URI; an object that already exists
   * there fails the upload rather than being replaced.
   */
  @Suppress("KotlinArray")
  suspend fun uploadContent(data: ByteArray, contentType: String, path: String): String
}

/**
 * Uploads content to [bucketName] in [ioContext], with a client that [openStorage] opens on the
 * first upload.
 */
internal class GcsOffloader(
  private val bucketName: String,
  private val ioContext: CoroutineContext,
  private val openStorage: () -> Storage,
) : ContentOffloader {
  private val storage: Storage by lazy(openStorage)

  @Suppress("KotlinArray")
  override suspend fun uploadContent(data: ByteArray, contentType: String, path: String): String {
    // Reports the length, not the name, which can hold ids the caller provides.
    val pathBytes = utf8ByteLength(path)
    require(path.isNotBlank() && pathBytes <= MAX_OBJECT_NAME_BYTES) {
      "An object name must not be blank or over $MAX_OBJECT_NAME_BYTES UTF-8 bytes, got $pathBytes."
    }
    return runInterruptible(ioContext) {
      val blob =
        BlobInfo.newBuilder(BlobId.of(bucketName, path)).setContentType(contentType).build()
      // Object names are unique per part, so an existing object is a collision to fail on.
      val unused = storage.create(blob, data, Storage.BlobTargetOption.doesNotExist())
      "gs://$bucketName/$path"
    }
  }

  companion object {
    private const val DEFAULT_EXTENSION = ".bin"
    private const val MAX_ATTEMPTS = 1
    private const val SOCKET_TIMEOUT_MILLIS = 10_000
    // Cloud Storage rejects longer object names.
    private const val MAX_OBJECT_NAME_BYTES = 1024

    private val EXTENSIONS =
      mapOf(
        "image/jpeg" to ".jpg",
        "image/png" to ".png",
        "image/gif" to ".gif",
        "image/webp" to ".webp",
        "image/bmp" to ".bmp",
        "image/tiff" to ".tiff",
        "image/svg+xml" to ".svg",
        "audio/mpeg" to ".mp3",
        "audio/ogg" to ".ogg",
        "audio/wav" to ".wav",
        "audio/x-wav" to ".wav",
        "audio/webm" to ".webm",
        "audio/aac" to ".aac",
        "audio/midi" to ".mid",
        "audio/mp4" to ".m4a",
        "audio/x-m4a" to ".m4a",
        "audio/flac" to ".flac",
        "video/mp4" to ".mp4",
        "video/mpeg" to ".mpeg",
        "video/ogg" to ".ogv",
        "video/webm" to ".webm",
        "video/avi" to ".avi",
        "video/x-msvideo" to ".avi",
        "video/quicktime" to ".mov",
        "application/pdf" to ".pdf",
        "text/plain" to ".txt",
        "text/csv" to ".csv",
        "text/html" to ".html",
        "application/json" to ".json",
        "application/xml" to ".xml",
        "text/xml" to ".xml",
      )

    /**
     * Returns an offloader to [config]'s bucket whose client is created on the first upload, with
     * [credentials] or, if they are null, Application Default Credentials.
     */
    fun create(
      config: BigQueryLoggerConfig,
      credentials: Credentials?,
      ioContext: CoroutineContext,
    ): GcsOffloader {
      val bucketName = requireNotNull(config.gcsBucketName) { "gcsBucketName is not set." }
      return GcsOffloader(bucketName, ioContext) { storageOptions(config, credentials).service }
    }

    /**
     * Returns the client options for [config]'s project, with [credentials] or, if they are null,
     * Application Default Credentials. Visible for tests.
     */
    fun storageOptions(config: BigQueryLoggerConfig, credentials: Credentials?): StorageOptions {
      val builder =
        StorageOptions.newBuilder()
          .setProjectId(config.projectId)
          .setHeaderProvider(
            FixedHeaderProvider.create(mapOf("user-agent" to BigQueryUtils.getVersionHeaderValue()))
          )
          // Bounds connect and read only; HTTP writes have no timeout and ignore interrupts.
          .setTransportOptions(
            HttpTransportOptions.newBuilder()
              .setConnectTimeout(SOCKET_TIMEOUT_MILLIS)
              .setReadTimeout(SOCKET_TIMEOUT_MILLIS)
              .build()
          )
          // One attempt, so a failed upload falls back inline without retrying.
          .setRetrySettings(
            StorageOptions.getDefaultRetrySettings()
              .toBuilder()
              .setMaxAttempts(MAX_ATTEMPTS)
              .build()
          )
      if (credentials != null) builder.setCredentials(credentials)
      return builder.build()
    }

    /** Returns the file extension for [mimeType], whose parameters are ignored, or `.bin`. */
    fun extensionForMimeType(mimeType: String): String =
      EXTENSIONS[mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)] ?: DEFAULT_EXTENSION
  }
}

// Keeps `<prefix>/<date>/<32-character trace id>/` within the 512 bytes a folder path may take.
private const val MAX_PATH_PREFIX_BYTES = 467
private const val SHA256_HEX_CHARS = 64
// Leaves room for `~` and the hash.
private const val MAX_HASHED_PREFIX_HEAD_BYTES = MAX_PATH_PREFIX_BYTES - 1 - SHA256_HEX_CHARS

/** Whether [prefix] has no control characters, backslashes, or `.` and `..` segments. */
internal fun isSafePathPrefix(prefix: String): Boolean =
  prefix.none { it.code <= 0x1F || it.code == 0x7F || it == '\\' } &&
    prefix.split('/').none { it == "." || it == ".." }

/**
 * Returns [prefix] as the folder path that object names start with, without empty segments, or `""`
 * if it has none.
 *
 * A path over 467 UTF-8 bytes is cut at a character boundary and ends in `~` and its SHA-256, so
 * that the folders named under it fit a bucket with a hierarchical namespace.
 */
internal fun normalizePathPrefix(prefix: String?): String {
  if (prefix.isNullOrEmpty()) return ""
  require(isSafePathPrefix(prefix)) {
    "A path prefix must not have control characters, backslashes, or '.' or '..' segments."
  }
  val path = prefix.split('/').filter { it.isNotEmpty() }.joinToString("/")
  if (utf8ByteLength(path) <= MAX_PATH_PREFIX_BYTES) return path
  val head = truncateUtf8Prefix(path, MAX_HASHED_PREFIX_HEAD_BYTES).trimEnd('/')
  return "$head~${sha256Hex(path)}"
}

/** Returns the UTF-8 length of [value] in bytes, capped at [Int.MAX_VALUE], without encoding it. */
internal fun utf8ByteLength(value: String): Int {
  var bytes = 0L
  var index = 0
  while (index < value.length) {
    val codePoint = value.codePointAt(index)
    bytes += utf8Width(codePoint)
    index += Character.charCount(codePoint)
  }
  return minOf(bytes, Int.MAX_VALUE.toLong()).toInt()
}

/** Returns the longest prefix of [value] that fits [maxBytes] of UTF-8 and splits no character. */
internal fun truncateUtf8Prefix(value: String, maxBytes: Int): String {
  var bytes = 0
  var index = 0
  while (index < value.length) {
    val codePoint = value.codePointAt(index)
    val width = utf8Width(codePoint)
    if (width > maxBytes - bytes) break
    bytes += width
    index += Character.charCount(codePoint)
  }
  return value.substring(0, index)
}

/** Returns the SHA-256 of [value]'s UTF-8 bytes as 64 lowercase hexadecimal characters. */
internal fun sha256Hex(value: String): String =
  HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(UTF_8)))

// An unpaired surrogate is encoded as `?`, which takes one byte.
private fun utf8Width(codePoint: Int): Int =
  when {
    codePoint < 0x80 -> 1
    codePoint < 0x800 -> 2
    codePoint in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code -> 1
    codePoint < 0x10000 -> 3
    else -> 4
  }
