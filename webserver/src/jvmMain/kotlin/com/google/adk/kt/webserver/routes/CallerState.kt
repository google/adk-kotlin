/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.kt.webserver.routes

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.sessions.State
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Whether [key] writes state that other sessions read: `app:` into state shared by every user of
 * the app, `user:` into state shared by every session that user owns.
 */
internal fun isSharedStateKey(key: String): Boolean =
  key.startsWith(State.APP_PREFIX) || key.startsWith(State.USER_PREFIX)

/** Whether this delta has a key that writes state other sessions read. See [isSharedStateKey]. */
internal fun Map<String, *>?.writesSharedState(): Boolean =
  this?.keys?.any(::isSharedStateKey) == true

/**
 * This caller-sent delta without the shared keys whose value equals [stored]'s, the state of the
 * session it names: the dev UI's "Update state" dialog sends back the whole state a read returned,
 * shared keys included. A key absent from [stored] reads as removed, so the UI's echo of a removed
 * key ([State.REMOVED]) is dropped too. Every other key is kept, changed or not, and a removal of a
 * key that still exists is refused.
 */
internal fun Map<String, Any>.withoutEchoedSharedKeys(stored: Map<String, Any>): Map<String, Any> =
  filterNot { (key, value) ->
    isSharedStateKey(key) &&
      if (key in stored) value !== State.REMOVED && sameJson(stored.getValue(key), value)
      else value === State.REMOVED
  }

/**
 * Whether [stored] and [sent] are the same JSON value. A session read writes [stored] the way
 * [anyToJsonElement] does, typed credentials without their secrets, and a client sends that back.
 * Numbers compare by value, since a browser sends a stored `5.0` back as `5`. A stored value with
 * no JSON form counts as different.
 */
@OptIn(FrameworkInternalApi::class)
private fun sameJson(stored: Any, sent: Any): Boolean =
  try {
    sameJson(anyToJsonElement(stored), anyToJsonElement(sent))
  } catch (_: IllegalArgumentException) {
    false
  }

private fun sameJson(a: JsonElement, b: JsonElement): Boolean =
  when {
    a is JsonPrimitive && b is JsonPrimitive && !a.isString && !b.isString -> {
      val x = a.content.toBigDecimalOrNull()
      val y = b.content.toBigDecimalOrNull()
      when {
        x == null || y == null -> a == b
        x.compareTo(y) == 0 -> true
        // The dev UI reads state as JSON, where a number above 2^53 loses precision, so its echo
        // comes back rounded. Count that as unchanged, which drops the key: a drop is never
        // applied.
        else -> x.toDouble() == y.toDouble()
      }
    }
    a is JsonObject && b is JsonObject ->
      a.keys == b.keys && a.all { (key, value) -> sameJson(value, b.getValue(key)) }
    a is JsonArray && b is JsonArray -> a.size == b.size && a.indices.all { sameJson(a[it], b[it]) }
    else -> a == b
  }
