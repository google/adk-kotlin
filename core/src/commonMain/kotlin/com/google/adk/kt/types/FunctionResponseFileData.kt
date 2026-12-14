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

package com.google.adk.kt.types

import com.google.adk.kt.annotations.AdkJavaInteropApi
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

/**
 * Media a [FunctionResponsePart] carries by URI.
 *
 * @property mimeType The IANA MIME type of the file.
 * @property displayName A name for the media, which [FunctionResponse.response] can reference as
 *   `{"$ref": "<displayName>"}`.
 * @property fileUri The URI of the file.
 */
@Serializable
data class FunctionResponseFileData
@JvmOverloads
constructor(
  @JsonNames("mime_type") val mimeType: String? = null,
  @JsonNames("display_name") val displayName: String? = null,
  @JsonNames("file_uri") val fileUri: String? = null,
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder = Builder().mimeType(mimeType).displayName(displayName).fileUri(fileUri)

  /**
   * Fluent builder for [FunctionResponseFileData], provided primarily for Java callers. Any
   * property left unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var mimeType: String? = null
    private var displayName: String? = null
    private var fileUri: String? = null

    fun mimeType(mimeType: String?): Builder = apply { this.mimeType = mimeType }

    fun displayName(displayName: String?): Builder = apply { this.displayName = displayName }

    fun fileUri(fileUri: String?): Builder = apply { this.fileUri = fileUri }

    fun build(): FunctionResponseFileData =
      FunctionResponseFileData(mimeType = mimeType, displayName = displayName, fileUri = fileUri)
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
