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

package com.google.adk.kt.sessions.room

import androidx.room.TypeConverter
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.sessions.SessionJson

/**
 * Room `@TypeConverter`s for the state maps stored in TEXT columns, written with [SessionJson] so
 * that they keep credential secrets.
 */
@OptIn(ExperimentalAuthApi::class, SecretAccess::class)
internal object JsonConverters {

  /** Reads a state map, dropping any keys whose JSON value is explicitly `null`. */
  @TypeConverter fun fromStateJson(json: String): Map<String, Any> = SessionJson.decodeState(json)

  @TypeConverter
  fun toStateJson(state: Map<String, Any>): String =
    // Scope-stripped app/user rows keep their temp: keys.
    SessionJson.encodeScopedState(state)
}
