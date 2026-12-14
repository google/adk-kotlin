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

package com.google.adk.kt.artifacts

import com.google.adk.kt.annotations.AdkJavaInteropApi
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.time.Instant

/**
 * Metadata describing one stored version of an artifact.
 *
 * @property version the version number; later saves of the same artifact get higher numbers.
 * @property canonicalUri an opaque, service-defined URI-style identifier for this version's
 *   payload; its segments are not guaranteed to be percent-encoded.
 * @property createTime when this version was saved.
 * @property mimeType the payload's MIME type, or null when the service does not know it.
 * @property customMetadata metadata stored with this version; empty when there is none.
 */
data class ArtifactVersion
@JvmOverloads
constructor(
  val version: Int,
  val canonicalUri: String,
  val createTime: Instant,
  val mimeType: String? = null,
  val customMetadata: Map<String, Any?> = emptyMap(),
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder()
      .version(version)
      .canonicalUri(canonicalUri)
      .createTime(createTime)
      .mimeType(mimeType)
      .customMetadata(customMetadata)

  /**
   * Fluent builder for [ArtifactVersion], provided primarily for Java callers. Any property left
   * unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var version: Int? = null
    private var canonicalUri: String? = null
    private var createTime: Instant? = null
    private var mimeType: String? = null
    private var customMetadata: Map<String, Any?> = emptyMap()

    fun version(version: Int): Builder = apply { this.version = version }

    fun canonicalUri(canonicalUri: String): Builder = apply { this.canonicalUri = canonicalUri }

    fun createTime(createTime: Instant): Builder = apply { this.createTime = createTime }

    /** Java-friendly alternative to [createTime], as epoch milliseconds. */
    fun createTimeEpochMillis(createTimeEpochMillis: Long): Builder = apply {
      this.createTime = Instant.fromEpochMilliseconds(createTimeEpochMillis)
    }

    fun mimeType(mimeType: String?): Builder = apply { this.mimeType = mimeType }

    fun customMetadata(customMetadata: Map<String, Any?>): Builder = apply {
      // Copy so later changes to a caller's mutable map cannot reach the built instance.
      this.customMetadata = customMetadata.toMap()
    }

    fun build(): ArtifactVersion =
      ArtifactVersion(
        version = checkNotNull(version) { "ArtifactVersion.Builder requires version to be set." },
        canonicalUri =
          checkNotNull(canonicalUri) { "ArtifactVersion.Builder requires canonicalUri to be set." },
        createTime =
          checkNotNull(createTime) { "ArtifactVersion.Builder requires createTime to be set." },
        mimeType = mimeType,
        customMetadata = customMetadata,
      )
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
