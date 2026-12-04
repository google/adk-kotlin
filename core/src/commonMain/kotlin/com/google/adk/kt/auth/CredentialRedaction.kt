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

package com.google.adk.kt.auth

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.adkJson
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer

/** Writes values where no credential secret may appear, such as server responses. */
@FrameworkInternalApi
object CredentialRedaction {
  /**
   * Returns [value] as JSON text without credential secrets: typed ones as [adkJson] leaves them
   * out, and plain ones, such as a credential a session reloaded as a map or a bare token under an
   * ADK credential key.
   */
  fun <T> encodeForOutput(serializer: SerializationStrategy<T>, value: T): String =
    adkJson.encodeToJsonElement(serializer, value).withoutSecrets().toString()

  /** [encodeForOutput] with the serializer of [T] from [adkJson]. */
  inline fun <reified T> encodeForOutput(value: T): String =
    encodeForOutput(adkJson.serializersModule.serializer<T>(), value)

  /** Returns [element] without credential secrets at any depth. */
  fun redact(element: JsonElement): JsonElement = element.withoutSecrets()

  /** Returns JSON text [json] without credential secrets, leaving blank or non-JSON unchanged. */
  fun redactJson(json: String): String = json.withoutSecretsJson()
}
