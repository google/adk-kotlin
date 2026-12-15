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

import com.google.adk.kt.annotations.AdkJavaInteropApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class GetSessionConfigTest {

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun toBuilder_matchesCopy() {
    val config =
      GetSessionConfig(numRecentEvents = 3, afterTimestamp = Instant.fromEpochMilliseconds(1_000))

    assertEquals(config.copy(), config.toBuilder().build())
    assertEquals(
      config.copy(numRecentEvents = null),
      config.toBuilder().numRecentEvents(null).build(),
    )
  }

  @Test
  fun init_negativeNumRecentEvents_throwsIllegalArgumentException() {
    assertFailsWith<IllegalArgumentException> { GetSessionConfig(numRecentEvents = -1) }
    assertFailsWith<IllegalArgumentException> { GetSessionConfig(numRecentEvents = Int.MIN_VALUE) }
  }

  @Test
  fun copy_negativeNumRecentEvents_throwsIllegalArgumentException() {
    val config = GetSessionConfig(numRecentEvents = 1)

    assertFailsWith<IllegalArgumentException> { config.copy(numRecentEvents = -1) }
    assertFailsWith<IllegalArgumentException> { config.copy(numRecentEvents = Int.MIN_VALUE) }
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builderBuild_negativeNumRecentEvents_throwsIllegalArgumentException() {
    assertFailsWith<IllegalArgumentException> {
      GetSessionConfig.builder().numRecentEvents(-1).build()
    }
    assertFailsWith<IllegalArgumentException> {
      GetSessionConfig.builder().numRecentEvents(Int.MIN_VALUE).build()
    }
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun toBuilderBuild_negativeNumRecentEvents_throwsIllegalArgumentException() {
    val config = GetSessionConfig(numRecentEvents = 1)

    assertFailsWith<IllegalArgumentException> { config.toBuilder().numRecentEvents(-1).build() }
    assertFailsWith<IllegalArgumentException> {
      config.toBuilder().numRecentEvents(Int.MIN_VALUE).build()
    }
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun initAndBuilder_validNumRecentEvents_succeeds() {
    for (value in listOf(null, 0, 1, Int.MAX_VALUE)) {
      val fromConstructor = GetSessionConfig(numRecentEvents = value)
      val fromBuilder = GetSessionConfig.builder().numRecentEvents(value).build()

      assertEquals(value, fromConstructor.numRecentEvents)
      assertEquals(fromConstructor, fromBuilder)
    }
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun initAndBuilder_preEpochAfterTimestamp_succeeds() {
    val preEpoch = Instant.fromEpochMilliseconds(-1_000)

    val fromConstructor = GetSessionConfig(afterTimestamp = preEpoch)
    val fromBuilder = GetSessionConfig.builder().afterTimestamp(preEpoch).build()

    assertEquals(preEpoch, fromConstructor.afterTimestamp)
    assertEquals(fromConstructor, fromBuilder)
  }
}
