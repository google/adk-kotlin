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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlinx.serialization.json.Json

class ToolTest {

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun toBuilder_matchesCopy() {
    val tool =
      Tool(
        functionDeclarations = listOf(FunctionDeclaration(name = "getWeather", description = "d")),
        googleSearch = GoogleSearch(excludeDomains = listOf("example.com")),
        googleMaps = GoogleMaps(enableWidget = true),
        retrieval = Retrieval(),
        urlContext = UrlContext(),
        codeExecution = ToolCodeExecution(),
      )

    assertEquals(tool.copy(), tool.toBuilder().build())
    assertEquals(tool.copy(codeExecution = null), tool.toBuilder().codeExecution(null).build())
  }

  @Test
  fun urlContext_valueEqualityHashCodeToStringAndSerialization() {
    val first = UrlContext()
    val second = UrlContext()

    assertNotSame(first, second)
    assertEquals(first, first)
    assertEquals(first, second)
    assertEquals(second, first)
    assertEquals(first.hashCode(), second.hashCode())
    assertEquals("UrlContext()", first.toString())
    assertNotEquals<Any?>(first, null)
    assertNotEquals<Any?>(first, ToolCodeExecution())
    assertEquals(Tool(urlContext = first), Tool(urlContext = second))
    assertEquals(Tool(urlContext = first).hashCode(), Tool(urlContext = second).hashCode())

    val encoded = Json.encodeToString(Tool.serializer(), Tool(urlContext = first))
    val decoded = Json.decodeFromString(Tool.serializer(), encoded)
    assertEquals(Tool(urlContext = second), decoded)
  }

  @Test
  fun toolCodeExecution_valueEqualityHashCodeToStringAndSerialization() {
    val first = ToolCodeExecution()
    val second = ToolCodeExecution()

    assertNotSame(first, second)
    assertEquals(first, first)
    assertEquals(first, second)
    assertEquals(second, first)
    assertEquals(first.hashCode(), second.hashCode())
    assertEquals("ToolCodeExecution()", first.toString())
    assertNotEquals<Any?>(first, null)
    assertNotEquals<Any?>(first, UrlContext())
    assertEquals(Tool(codeExecution = first), Tool(codeExecution = second))
    assertEquals(Tool(codeExecution = first).hashCode(), Tool(codeExecution = second).hashCode())

    val encoded = Json.encodeToString(Tool.serializer(), Tool(codeExecution = first))
    val decoded = Json.decodeFromString(Tool.serializer(), encoded)
    assertEquals(Tool(codeExecution = second), decoded)
  }
}
