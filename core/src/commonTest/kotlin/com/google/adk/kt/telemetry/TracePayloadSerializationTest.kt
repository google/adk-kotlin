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

package com.google.adk.kt.telemetry

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.toTracePayload
import com.google.adk.kt.models.withInlineDataSummarized
import com.google.adk.kt.models.withoutPartBytes
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.sessions.SessionJson
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.UsageMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Serialization of the four content payloads recorded on `call_llm`/`execute_tool` spans
 * (`llm_request`, `llm_response`, `tool_call_args`, `tool_response`).
 *
 * These assertions run on every KMP target from the shared `commonTest` source. Because the
 * payloads are built by the shared `adkJson` serializer, the exact JSON asserted here is identical
 * on JVM and Android, which is what this suite guards.
 */
class TracePayloadSerializationTest {

  private val inlineBlob =
    FunctionResponseBlob(mimeType = "image/png", displayName = "c.png", data = byteArrayOf(1))
  private val fileDataPng =
    FunctionResponseFileData(mimeType = "image/png", fileUri = "gs://b/c.png")
  private val inlineChart = FunctionResponsePart(inlineData = inlineBlob)
  private val fileChart = FunctionResponsePart(fileData = fileDataPng)
  private val bothChart = FunctionResponsePart(inlineData = inlineBlob, fileData = fileDataPng)

  @Test
  fun llmResponse_summarizesInlineData_andLeavesOutThoughtSignature() {
    val response =
      LlmResponse(
        content =
          modelMessage(
            Part(text = "signed", thoughtSignature = ByteArray(8)),
            Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1, 2, 3))),
          )
      )

    assertEquals(
      "{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"signed\"}," +
        "{\"text\":\"<inline_data: image/png, 3 bytes>\"}]}}",
      response.toTracePayload().toString(),
    )
  }

  @Test
  fun llmResponse_serializesStructuredJson_excludingNulls() {
    val response =
      LlmResponse(
        content = modelMessage("Hi"),
        usageMetadata = UsageMetadata(promptTokenCount = 5, candidatesTokenCount = 7),
        finishReason = FinishReason.STOP,
        modelVersion = "gemini",
      )

    assertEquals(
      "{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Hi\"}]}," +
        "\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":7}," +
        "\"finishReason\":\"STOP\",\"modelVersion\":\"gemini\"}",
      response.toTracePayload().toString(),
    )
  }

  @Test
  fun llmResponse_doesNotDegradeDomainObjectsToToString() {
    val json = LlmResponse(content = modelMessage("Hi")).toTracePayload().toString()

    // The old Android formatter wrapped non-primitive values as {"value": obj.toString()}; verify
    // the domain graph is real JSON instead.
    assertFalse(json.contains("\"value\""), "unexpected degraded payload: $json")
    assertFalse(json.contains("Content("), "unexpected toString payload: $json")
  }

  @Test
  fun llmRequest_dropsInlineDataParts_andExcludesResponseSchema() {
    val request =
      LlmRequest(
        contents =
          listOf(
            userMessage(
              Part(text = "hello"),
              Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1, 2, 3))),
            )
          ),
        config =
          GenerateContentConfig(responseSchema = Schema(description = "x"), temperature = 0.5f),
      )

    assertEquals(
      "{\"config\":{\"temperature\":0.5}," +
        "\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"hello\"}]}]}",
      request.toTracePayload().toString(),
    )
  }

  @Test
  fun llmRequest_functionResponseMedia_leavesOutInlineBytesAndKeepsFileUris() {
    val request =
      LlmRequest(
        contents =
          listOf(userMessage(Part(functionResponse = renderedChart(inlineChart, bothChart))))
      )

    assertEquals(
      "{\"config\":{},\"contents\":[{\"role\":\"user\",\"parts\":[{\"functionResponse\":" +
        "{\"name\":\"render_chart\",\"response\":{},\"parts\":[" +
        "{\"inlineData\":{\"mimeType\":\"image/png\",\"displayName\":\"c.png\"}}," +
        "{\"inlineData\":{\"mimeType\":\"image/png\",\"displayName\":\"c.png\"}," +
        "\"fileData\":{\"mimeType\":\"image/png\",\"fileUri\":\"gs://b/c.png\"}}]}}]}]}",
      request.toTracePayload().toString(),
    )
  }

  @Test
  fun llmRequest_partLeftInFunctionResponse_leavesOutItsBytes() {
    val untyped = Part(inlineData = Blob(data = byteArrayOf(1, 2, 3)))
    val response =
      FunctionResponse(name = "render_chart", response = mapOf("charts" to listOf(untyped)))
    val request = LlmRequest(contents = listOf(userMessage(Part(functionResponse = response))))

    assertEquals(
      "{\"config\":{},\"contents\":[{\"role\":\"user\",\"parts\":[{\"functionResponse\":" +
        "{\"name\":\"render_chart\",\"response\":{\"charts\":[{\"inlineData\":{}}]}}}]}]}",
      request.toTracePayload().toString(),
    )
  }

  @OptIn(SecretAccess::class)
  @Test
  fun llmRequest_partLeftInAReloadedFunctionResponse_leavesOutItsBytes() {
    val untyped = Part(inlineData = Blob(data = byteArrayOf(1, 2, 3)))
    val response = FunctionResponse(name = "render_chart", response = mapOf("chart" to untyped))
    val stored = Event(author = "agent", content = userMessage(Part(functionResponse = response)))
    val reloaded = SessionJson.decodeEvent(SessionJson.encodeEvent(stored))

    val json = LlmRequest(contents = listOfNotNull(reloaded.content)).toTracePayload().toString()

    assertFalse("AQID" in json)
    assertTrue("\"chart\":{\"inlineData\":{}}" in json)
  }

  @Test
  fun withoutPartBytes_inlineDataKeyThatIsNotABlob_keepsItsData() {
    val value = mapOf("inlineData" to mapOf("data" to mapOf("count" to 5)))

    assertEquals(value, withoutPartBytes(value))
  }

  @Test
  fun withoutPartBytes_functionResponseInALeftoverContent_leavesOutItsMediaBytes() {
    val reply = Content(parts = listOf(Part(functionResponse = renderedChart(inlineChart))))

    val stripped = withoutPartBytes(mapOf("reply" to reply)) as Map<*, *>

    val media =
      checkNotNull((stripped["reply"] as Content).parts.single().functionResponse).parts.single()
    assertEquals(null, media.inlineData?.data)
    assertEquals(inlineChart.inlineData?.mimeType, media.inlineData?.mimeType)
  }

  @Test
  fun liveHistory_functionResponseMedia_leavesOutInlineBytes() {
    val history = userMessage(Part(functionResponse = renderedChart(inlineChart, fileChart)))

    assertEquals(
      userMessage(
        Part(
          functionResponse =
            renderedChart(
              FunctionResponsePart(
                inlineData = FunctionResponseBlob(mimeType = "image/png", displayName = "c.png")
              ),
              fileChart,
            )
        )
      ),
      history.withInlineDataSummarized(),
    )
  }

  @Test
  fun llmRequest_thoughtSignature_isLeftOut() {
    val request =
      LlmRequest(
        contents = listOf(userMessage(Part(text = "signed", thoughtSignature = ByteArray(8))))
      )

    val json = request.toTracePayload().toString()

    assertTrue("{\"text\":\"signed\"}" in json)
    assertFalse("thoughtSignature" in json)
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun toolCallArgs_serializeAsStructuredJson() {
    assertEquals(
      "{\"city\":\"Paris\",\"days\":3}",
      anyToJsonElement(mapOf("city" to "Paris", "days" to 3)).toString(),
    )
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun toolResponse_serializesNestedMapsAndLists() {
    val response = mapOf("result" to mapOf("temp" to 20, "unit" to "C"), "tags" to listOf("a", "b"))

    assertEquals(
      "{\"result\":{\"temp\":20,\"unit\":\"C\"},\"tags\":[\"a\",\"b\"]}",
      anyToJsonElement(response).toString(),
    )
  }

  @OptIn(FrameworkInternalApi::class)
  @Test
  fun toolResponse_partLeftInIt_serializesInItsWireForm() {
    val untyped = Part(fileData = FileData(fileUri = "gs://b/c"))

    // Compared as a result, so a part with no JSON form fails this assertion instead of throwing.
    assertEquals(
      Result.success("{\"result\":{\"fileData\":{\"fileUri\":\"gs://b/c\"}}}"),
      runCatching { anyToJsonElement(mapOf("result" to untyped)).toString() },
    )
  }

  private fun renderedChart(vararg parts: FunctionResponsePart) =
    FunctionResponse(name = "render_chart", parts = parts.toList())
}
