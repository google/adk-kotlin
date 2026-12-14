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
import com.google.adk.kt.serialization.NullToEmptyFunctionResponsePartListSerializer
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.Contextual
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable

/**
 * Represents a function response.
 *
 * @property name The name of the function.
 * @property response The response from the function.
 * @property id The unique identifier for this function response.
 * @property scheduling When a live model reacts to this response to a non-blocking call.
 * @property parts Media the function returned beside [response], such as an image it rendered.
 */
@Serializable
data class FunctionResponse
@JvmOverloads
constructor(
  val name: String,
  // Always emit response (even empty {}) to match the genai/Python golden shape.
  @EncodeDefault(EncodeDefault.Mode.ALWAYS)
  val response: Map<String, @Contextual Any?> = emptyMap(),
  val id: String? = null,
  val scheduling: FunctionResponseScheduling? = null,
  @Serializable(with = NullToEmptyFunctionResponsePartListSerializer::class)
  val parts: List<FunctionResponsePart> = emptyList(),
) {
  /**
   * Returns a [Builder] initialized with this instance's properties, primarily for Java callers.
   * Prefer it over `copy` from Java: `copy` takes every property positionally, so its signature
   * changes whenever a property is added.
   */
  @AdkJavaInteropApi
  fun toBuilder(): Builder =
    Builder().name(name).response(response).id(id).scheduling(scheduling).parts(parts)

  /**
   * Fluent builder for [FunctionResponse], provided primarily for Java callers. Any property left
   * unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  @Suppress("ScopeReceiverThis") // Java-style builder for Java interop.
  class Builder {
    private var name: String? = null
    private var response: Map<String, Any?> = emptyMap()
    private var id: String? = null
    private var scheduling: FunctionResponseScheduling? = null
    private var parts: List<FunctionResponsePart> = emptyList()

    fun name(name: String): Builder = apply { this.name = name }

    fun response(response: Map<String, Any?>): Builder = apply { this.response = response }

    fun id(id: String?): Builder = apply { this.id = id }

    fun scheduling(scheduling: FunctionResponseScheduling?): Builder = apply {
      this.scheduling = scheduling
    }

    fun parts(parts: List<FunctionResponsePart>): Builder = apply { this.parts = parts }

    fun build(): FunctionResponse =
      FunctionResponse(
        name = checkNotNull(name) { "FunctionResponse.Builder requires name to be set." },
        response = response,
        id = id,
        scheduling = scheduling,
        parts = parts,
      )
  }

  companion object {
    @AdkJavaInteropApi @JvmStatic fun builder(): Builder = Builder()
  }
}
