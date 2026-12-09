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
import kotlin.test.Test
import kotlin.test.assertEquals

class ThinkingConfigTest {

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun toBuilder_matchesCopy() {
    val config =
      ThinkingConfig(
        includeThoughts = true,
        thinkingBudget = 1024,
        thinkingLevel = ThinkingLevel.LOW,
      )

    assertEquals(config.copy(), config.toBuilder().build())
    assertEquals(
      config.copy(thinkingLevel = ThinkingLevel.HIGH),
      config.toBuilder().thinkingLevel(ThinkingLevel.HIGH).build(),
    )
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_everySetter_setsItsProperty() {
    val config =
      ThinkingConfig.builder()
        .includeThoughts(true)
        .thinkingBudget(1024)
        .thinkingLevel(ThinkingLevel.LOW)
        .build()

    assertEquals(
      ThinkingConfig(
        includeThoughts = true,
        thinkingBudget = 1024,
        thinkingLevel = ThinkingLevel.LOW,
      ),
      config,
    )
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun builder_unsetProperties_matchConstructorDefaults() {
    assertEquals(ThinkingConfig(), ThinkingConfig.builder().build())
  }
}
