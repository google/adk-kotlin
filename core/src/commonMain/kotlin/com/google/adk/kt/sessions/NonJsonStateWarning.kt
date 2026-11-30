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

package com.google.adk.kt.sessions

import com.google.adk.kt.SchemaUtils
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Schema
import kotlinx.serialization.json.JsonElement

/**
 * Warns once per value type that a state value has no JSON form. The warning names only the type,
 * since state keys and values are session content.
 */
internal object NonJsonStateWarning {
  private val logger = LoggerFactory.getLogger(NonJsonStateWarning::class)

  private val reported: MutableMap<String, Boolean> = concurrentMutableMapOf()

  /** Warns about each type with no JSON form in [values], state values, not reported yet. */
  fun warnOnNonJsonValues(values: Iterable<Any>) {
    val types = mutableSetOf<String>()
    values.forEach { collectNonJsonTypes(it, types) }
    for (type in types) {
      if (reported.put(type, true) != null) continue
      logger.warn {
        "A state value of type $type has no JSON form, so a persistent session service cannot " +
          "save it. Store a String, Boolean, number, or a List or Map of them, or use setState " +
          "to store another type."
      }
    }
  }

  /** Adds to [types] the simple name of every type in [value] that has no JSON form. */
  @OptIn(ExperimentalAuthApi::class)
  private fun collectNonJsonTypes(value: Any?, types: MutableSet<String>) {
    when (value) {
      null,
      State.REMOVED,
      is String,
      is Boolean,
      is Int,
      is Long,
      is Short,
      is Byte,
      is Schema,
      is AuthCredential,
      is AuthConfig,
      is Secret -> Unit
      // A part's call arguments, responses and metadata are free-form values too.
      is Content ->
        value.parts.forEach {
          collectNonJsonTypes(it.functionCall?.args, types)
          collectNonJsonTypes(it.functionResponse?.response, types)
          collectNonJsonTypes(it.toolCall?.args, types)
          collectNonJsonTypes(it.toolResponse?.response, types)
          collectNonJsonTypes(it.partMetadata, types)
        }
      is JsonElement -> if (!SchemaUtils.isStrictJson(value)) types += "non-strict JsonElement"
      is Double -> if (!value.isFinite()) types += "non-finite Double"
      is Float -> if (!value.isFinite()) types += "non-finite Float"
      is Map<*, *> -> value.values.forEach { collectNonJsonTypes(it, types) }
      is List<*> -> value.forEach { collectNonJsonTypes(it, types) }
      else -> types += value::class.simpleName ?: "an unnamed type"
    }
  }
}
