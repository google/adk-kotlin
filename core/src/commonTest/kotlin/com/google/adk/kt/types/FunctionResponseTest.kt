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
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.adkJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlinx.serialization.SerializationException

class FunctionResponseTest {

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun toBuilder_matchesCopy() {
    val response =
      FunctionResponse(
        name = "getWeather",
        response = mapOf("temperature" to 21, "note" to null),
        id = "call_1",
        scheduling = FunctionResponseScheduling.WHEN_IDLE,
        parts =
          listOf(
            FunctionResponsePart(
              fileData = FunctionResponseFileData(fileUri = "gs://bucket/map.png")
            )
          ),
      )

    assertEquals(response.copy(), response.toBuilder().build())
    assertEquals(response.copy(id = "call_2"), response.toBuilder().id("call_2").build())
  }

  @OptIn(AdkJavaInteropApi::class)
  @Test
  fun mediaToBuilder_matchesCopy() {
    val blob =
      FunctionResponseBlob(
        mimeType = "image/png",
        displayName = "chart.png",
        data = byteArrayOf(1, 2, 3),
      )
    val fileData =
      FunctionResponseFileData(
        mimeType = "image/png",
        displayName = "map.png",
        fileUri = "gs://bucket/map.png",
      )
    val part = FunctionResponsePart(inlineData = blob, fileData = fileData)

    assertEquals(blob.copy(), blob.toBuilder().build())
    assertEquals(fileData.copy(), fileData.toBuilder().build())
    assertEquals(part.copy(), part.toBuilder().build())
  }

  @Test
  fun blobEquals_comparesEveryPropertyAndBytesByContent() {
    val blob =
      FunctionResponseBlob(mimeType = "image/png", displayName = "c.png", data = byteArrayOf(1, 2))
    val same =
      FunctionResponseBlob(mimeType = "image/png", displayName = "c.png", data = byteArrayOf(1, 2))
    val changed =
      listOf(
        blob.copy(mimeType = "image/jpeg"),
        blob.copy(displayName = "d.png"),
        blob.copy(data = byteArrayOf(1, 3)),
      )

    assertEquals(blob, same)
    assertEquals(blob.hashCode(), same.hashCode())
    for (other in changed) {
      assertNotEquals(blob, other)
    }
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun serialization_writesSchedulingByItsWireNameOnlyWhenSet() {
    val unscheduled = FunctionResponse(name = "f", id = "c1")
    val silent = unscheduled.copy(scheduling = FunctionResponseScheduling.SILENT)

    val silentJson = adkJson.encodeToString(FunctionResponse.serializer(), silent)

    assertEquals(
      """{"name":"f","response":{},"id":"c1"}""",
      adkJson.encodeToString(FunctionResponse.serializer(), unscheduled),
    )
    assertEquals("""{"name":"f","response":{},"id":"c1","scheduling":"SILENT"}""", silentJson)
    assertEquals(silent, adkJson.decodeFromString(FunctionResponse.serializer(), silentJson))
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun serialization_writesPartsOnlyWhenSet() {
    val withoutParts = FunctionResponse(name = "f")
    val withParts =
      withoutParts.copy(
        parts =
          listOf(
            FunctionResponsePart(
              inlineData = FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(1, 2, 3))
            ),
            FunctionResponsePart(
              fileData = FunctionResponseFileData(mimeType = "image/png", fileUri = "gs://b/c.png")
            ),
          )
      )

    val withPartsJson = adkJson.encodeToString(FunctionResponse.serializer(), withParts)

    assertEquals(
      """{"name":"f","response":{}}""",
      adkJson.encodeToString(FunctionResponse.serializer(), withoutParts),
    )
    assertEquals(
      """{"name":"f","response":{},"parts":[""" +
        """{"inlineData":{"mimeType":"image/png","data":"AQID"}},""" +
        """{"fileData":{"mimeType":"image/png","fileUri":"gs://b/c.png"}}]}""",
      withPartsJson,
    )
    assertEquals(withParts, adkJson.decodeFromString(FunctionResponse.serializer(), withPartsJson))
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun decode_nullOmittedOrEmptyParts_readsEmptyList() {
    for (json in
      listOf("""{"name":"f","parts":null}""", """{"name":"f"}""", """{"name":"f","parts":[]}""")) {
      assertEquals(
        emptyList(),
        adkJson.decodeFromString(FunctionResponse.serializer(), json).parts,
        json,
      )
    }
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun blobDecode_acceptsStandardAndUrlSafeBase64AndRejectsNumberArray() {
    val expected = FunctionResponseBlob(data = byteArrayOf(-5, -1, -2))

    assertEquals(
      expected,
      adkJson.decodeFromString(FunctionResponseBlob.serializer(), """{"data":"+//+"}"""),
    )
    assertEquals(
      expected,
      adkJson.decodeFromString(FunctionResponseBlob.serializer(), """{"data":"-__-"}"""),
    )
    assertFailsWith<SerializationException> {
      adkJson.decodeFromString(FunctionResponseBlob.serializer(), """{"data":[1,2,3]}""")
    }
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun decode_withUnknownScheduling_readsUnspecified() {
    val decoded =
      adkJson.decodeFromString(
        FunctionResponse.serializer(),
        """{"name":"f","response":{},"scheduling":"SOMETHING_NEW"}""",
      )

    assertEquals(FunctionResponseScheduling.SCHEDULING_UNSPECIFIED, decoded.scheduling)
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun decode_withNonStringScheduling_fails() {
    assertFailsWith<SerializationException> {
      adkJson.decodeFromString(
        FunctionResponse.serializer(),
        """{"name":"f","response":{},"scheduling":1}""",
      )
    }
  }
}
