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

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.auth.adkSecretRevealingJson
import com.google.adk.kt.auth.decodeFromSecretJson
import com.google.adk.kt.auth.encodeToSecretJson
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.events.Event
import com.google.adk.kt.serialization.AnySerializer
import kotlin.jvm.JvmStatic
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer

/**
 * Converts events and session state to and from JSON with the credential secrets ADK reads back,
 * for a custom [SessionService] that stores JSON text. ADK's built-in session services keep the
 * same secrets, while a store that writes ADK's other JSON loses them and can't finish a pending
 * sign-in after a reload. Use it only for storage, and never send its output to a client, log or
 * trace.
 */
@ExperimentalAuthApi
object SessionJson {

  private val stateSerializer = MapSerializer(String.serializer(), AnySerializer)
  private val nullableStateSerializer = MapSerializer(String.serializer(), AnySerializer.nullable)

  /**
   * Returns [event] as JSON, as ADK's session services store it: typed credentials keep their
   * secrets in sign-in parts, state deltas, outputs and requested auth configs, and lose them
   * elsewhere. Top-level `temp:` keys in `event.actions.stateDelta` are omitted without mutating
   * [event].
   *
   * @throws IllegalArgumentException if a free-form value in [event] has no JSON form. The message
   *   quotes none of it.
   */
  @SecretAccess
  @JvmStatic
  fun encodeEvent(event: Event): String = encodeToSecretJson {
    adkSecretRevealingJson.encodeToString(
      Event.serializer(),
      event.withoutTempStateDelta().forStorage(),
    )
  }

  /**
   * Returns the event in [json], as [encodeEvent] writes it.
   *
   * @throws IllegalArgumentException if [json] doesn't hold an event. The message quotes none of
   *   it.
   */
  @JvmStatic fun decodeEvent(json: String): Event = decodeFromSecretJson(Event.serializer(), json)

  /**
   * Returns session [state] as a JSON object, keeping credential secrets and omitting top-level
   * `temp:` keys and [State.REMOVED].
   *
   * @throws IllegalArgumentException if a value in [state] has no JSON form. The message quotes
   *   none of it.
   */
  @SecretAccess
  @JvmStatic
  fun encodeState(state: Map<String, Any>): String = encodeState(state, stripTempKeys = true)

  /**
   * Returns already-scoped [state] as a JSON object, keeping credential secrets and omitting
   * [State.REMOVED]. Use this for separate `app:` or `user:` state maps whose scope prefix was
   * already removed so keys originally named `app:temp:*` or `user:temp:*` are preserved.
   *
   * @throws IllegalArgumentException if a value in [state] has no JSON form. The message quotes
   *   none of it.
   */
  @SecretAccess
  @JvmStatic
  fun encodeScopedState(state: Map<String, Any>): String = encodeState(state, stripTempKeys = false)

  /**
   * Returns the state in [json], as [encodeState] or [encodeScopedState] writes it, with explicit
   * `null` values dropped. Decoded values are plain JSON-native Kotlin types (`Map`, `List`,
   * `String`, numbers, booleans).
   *
   * @throws IllegalArgumentException if [json] doesn't hold a JSON object. The message quotes none
   *   of it.
   */
  @JvmStatic
  fun decodeState(json: String): Map<String, Any> = buildMap {
    for ((key, value) in decodeFromSecretJson(nullableStateSerializer, json)) {
      if (value != null) put(key, value)
    }
  }

  @SecretAccess
  private fun encodeState(state: Map<String, Any>, stripTempKeys: Boolean): String =
    encodeToSecretJson {
      val filtered = state.filter { (key, value) ->
        (!stripTempKeys || !key.startsWith(State.TEMP_PREFIX)) && value !== State.REMOVED
      }
      adkSecretRevealingJson.encodeToString(stateSerializer, filtered)
    }

  private fun Event.withoutTempStateDelta(): Event {
    if (actions.stateDelta.keys.none { it.startsWith(State.TEMP_PREFIX) }) return this
    val kept = concurrentMutableMapOf<String, Any>()
    for ((key, value) in actions.stateDelta) {
      if (!key.startsWith(State.TEMP_PREFIX)) kept[key] = value
    }
    return copy(actions = actions.copy(stateDelta = kept))
  }
}
