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

package com.google.adk.kt.examples

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test

@OptIn(FrameworkInternalApi::class)
class ExampleTest {

  @Test
  fun decode_pythonExampleJson_readsInputAndOutput() {
    val json =
      """
      {"input": {"role": "user", "parts": [{"text": "Roll a die"}]},
       "output": [{"role": "model",
                   "parts": [{"function_call": {"name": "roll_die", "args": {"sides": 6}}}]}]}
      """

    val example = adkJson.decodeFromString(Example.serializer(), json)

    assertThat(example)
      .isEqualTo(
        Example(
          input = Content.fromText("user", "Roll a die"),
          output =
            listOf(
              Content(
                role = "model",
                parts =
                  listOf(
                    Part(
                      functionCall = FunctionCall(name = "roll_die", args = mapOf("sides" to 6L))
                    )
                  ),
              )
            ),
        )
      )
  }
}
