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
 * Media a [FunctionResponse] carries beside its JSON response, such as an image a tool rendered.
 * Set either [inlineData] or [fileData].
 *
 * @property inlineData The media's bytes.
 * @property fileData The media's URI.
 */
@Serializable
data class FunctionResponsePart
@JvmOverloads
constructor(
  @JsonNames("inline_data") val inlineData: FunctionResponseBlob? = null,
  @JsonNames("file_data") val fileData: FunctionResponseFileData? = null,
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi fun toBuilder(): Builder = Builder().inlineData(inlineData).fileData(fileData)

  /**
   * Fluent builder for [FunctionResponsePart], provided primarily for Java callers. Any property
   * left unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var inlineData: FunctionResponseBlob? = null
    private var fileData: FunctionResponseFileData? = null

    fun inlineData(inlineData: FunctionResponseBlob?): Builder = apply {
      this.inlineData = inlineData
    }

    fun fileData(fileData: FunctionResponseFileData?): Builder = apply { this.fileData = fileData }

    fun build(): FunctionResponsePart =
      FunctionResponsePart(inlineData = inlineData, fileData = fileData)
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
