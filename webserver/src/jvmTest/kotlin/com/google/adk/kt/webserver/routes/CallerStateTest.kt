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

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.sessions.State
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class CallerStateTest {

  @Test
  fun withoutEchoedSharedKeys_nestedValueWithNumbersWrittenDifferently_isDropped() {
    val stored = mapOf<String, Any>("app:limits" to listOf(5.0, mapOf("max" to 10L)))
    val sent = mapOf<String, Any>("app:limits" to listOf(5L, mapOf("max" to 10.0)))

    assertThat(sent.withoutEchoedSharedKeys(stored)).isEmpty()
  }

  @Test
  fun withoutEchoedSharedKeys_largeLongEchoedRoundedByTheBrowser_isDropped() {
    // A browser's JSON.parse rounds 9007199254740993 to 9007199254740992, so its echo differs.
    val stored = mapOf<String, Any>("app:big" to 9007199254740993L)
    val sent = mapOf<String, Any>("app:big" to 9007199254740992L)

    assertThat(sent.withoutEchoedSharedKeys(stored)).isEmpty()
  }

  @Test
  fun withoutEchoedSharedKeys_distinctSmallNumbers_areKept() {
    val stored = mapOf<String, Any>("app:n" to 5L)
    val sent = mapOf<String, Any>("app:n" to 6L)

    assertThat(sent.withoutEchoedSharedKeys(stored)).isEqualTo(sent)
  }

  @Test
  fun withoutEchoedSharedKeys_changedNestedValues_areKept() {
    val stored = mapOf<String, Any>("app:list" to listOf(1L, 2L), "user:map" to mapOf("a" to 1L))
    val sent = mapOf<String, Any>("app:list" to listOf(1L, 2L, 3L), "user:map" to mapOf("b" to 1L))

    assertThat(sent.withoutEchoedSharedKeys(stored)).isEqualTo(sent)
  }

  @OptIn(ExperimentalAuthApi::class)
  @Test
  fun withoutEchoedSharedKeys_credentialEchoedWithoutItsSecret_isDropped() {
    // A session read writes a typed credential without its secret, and a client sends that back.
    val stored = mapOf<String, Any>("user:key" to AuthCredential.ApiKey(Secret("stored-secret")))
    val sent = mapOf<String, Any>("user:key" to mapOf("authType" to "apiKey"))

    assertThat(sent.withoutEchoedSharedKeys(stored)).isEmpty()
  }

  @Test
  fun withoutEchoedSharedKeys_storedValueWithNoJsonForm_isKept() {
    val sent = mapOf<String, Any>("app:x" to emptyMap<String, Any>())

    assertThat(sent.withoutEchoedSharedKeys(mapOf("app:x" to Any()))).isEqualTo(sent)
  }

  @Test
  fun withoutEchoedSharedKeys_removalOfAnExistingKey_isKept() {
    val stored = mapOf<String, Any>("app:x" to mapOf("__ADK_SENTINEL_REMOVED__" to true))
    val sent = mapOf<String, Any>("app:x" to State.REMOVED)

    assertThat(sent.withoutEchoedSharedKeys(stored)).isEqualTo(sent)
  }

  @Test
  fun withoutEchoedSharedKeys_echoedRemovalOfAnAbsentKey_isDropped() {
    // The dev UI accumulates a removal into its state and echoes it; the key is already gone.
    val sent = mapOf<String, Any>("app:gone" to State.REMOVED)

    assertThat(sent.withoutEchoedSharedKeys(emptyMap())).isEmpty()
  }

  @Test
  fun withoutEchoedSharedKeys_newSharedKey_isKept() {
    val sent = mapOf<String, Any>("app:new" to "v")

    assertThat(sent.withoutEchoedSharedKeys(emptyMap())).isEqualTo(sent)
  }

  @OptIn(ExperimentalAuthApi::class)
  @Test
  fun withoutEchoedKeys_dropsUnchangedSessionKeysToo() {
    val stored =
      mapOf<String, Any>("key" to AuthCredential.ApiKey(Secret("stored-secret")), "kept" to "a")
    val sent = mapOf<String, Any>("key" to mapOf("authType" to "apiKey"), "kept" to "b")

    assertThat(sent.withoutEchoedKeys(stored)).containsExactly("kept", "b")
  }

  @Test
  fun withoutEchoedKeys_sessionNumberOneRoundingAway_isKeptButASharedOneDropped() {
    // A client may write an exact 64-bit value; only shared keys tolerate the browser's rounding.
    val stored =
      mapOf<String, Any>(
        "id" to 9007199254740992L,
        "cfg" to mapOf("id" to 9007199254740992L),
        "ids" to listOf(9007199254740992L),
        "app:id" to 9007199254740992L,
        "app:cfg" to mapOf("id" to 9007199254740992L),
        "app:ids" to listOf(9007199254740992L),
      )
    val sent =
      mapOf<String, Any>(
        "id" to 9007199254740993L,
        "cfg" to mapOf("id" to 9007199254740993L),
        "ids" to listOf(9007199254740993L),
        "app:id" to 9007199254740993L,
        "app:cfg" to mapOf("id" to 9007199254740993L),
        "app:ids" to listOf(9007199254740993L),
      )

    assertThat(sent.withoutEchoedKeys(stored).keys).containsExactly("id", "cfg", "ids")
  }
}
