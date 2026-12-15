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

package com.example.ondeviceadk.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonFormatTest {

  @Test
  fun formatMapAsPrettyJson_emptyMapReturnsBraces() {
    assertEquals("{}", formatMapAsPrettyJson(emptyMap()))
  }

  @Test
  fun formatMapAsPrettyJson_formatsNestedStructures() {
    val rendered =
      formatMapAsPrettyJson(
        mapOf(
          "battery_percent" to 85,
          "charging" to true,
          "notes" to listOf(mapOf("title" to "Demo", "ok" to true)),
        )
      )
    assertTrue(rendered.contains("\"battery_percent\": 85"))
    assertTrue(rendered.contains("\"charging\": true"))
    assertTrue(rendered.contains("\"title\": \"Demo\""))
  }
}
