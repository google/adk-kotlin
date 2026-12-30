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

@file:OptIn(ExperimentalClassifierApi::class)

package com.google.adk.kt.classifiers

import com.google.adk.kt.SchemaUtils
import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.ExecutableCode
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.PartMediaResolution
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolResponse
import com.google.adk.kt.types.VideoMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class GeminiDecisionsWireTest {

  private val binaryQuestion = Binary(instructions = "Is this urgent?")

  private val choiceQuestion =
    Choice(
      instructions = "Classify sentiment",
      criteria = mapOf("positive" to "Happy tone", "negative" to null),
    )

  private val scoreQuestion =
    Score(
      instructions = "Rate quality",
      criteria = listOf("Poor", "Fair", "Excellent"),
    )

  @Test
  fun encodeTextAndJsonInputs() {
    val jsonObj = buildJsonObject {
      put("a", 1)
      put("b", "x")
    }
    val jsonArr = buildJsonArray {
      add(1)
      add("y")
    }

    val textWire =
      encodeToJsonObject(
        "gemini-decision-2",
        ClassifierRequest(ClassifierContent.Text("hello"), mapOf("q" to binaryQuestion)),
      )
    assertEquals("gemini-decision-2", textWire["model"]?.jsonPrimitive?.content)
    assertEquals("hello", textWire["input"]?.jsonPrimitive?.content)

    val objWire =
      encodeToJsonObject(
        "gemini-decision-2",
        ClassifierRequest(ClassifierContent.JsonObject(jsonObj), mapOf("q" to binaryQuestion)),
      )
    assertEquals("""{"a":1,"b":"x"}""", objWire["input"]?.jsonPrimitive?.content)

    val arrWire =
      encodeToJsonObject(
        "gemini-decision-2",
        ClassifierRequest(ClassifierContent.JsonArray(jsonArr), mapOf("q" to binaryQuestion)),
      )
    assertEquals("""[1,"y"]""", arrWire["input"]?.jsonPrimitive?.content)
  }

  @Test
  fun encodeMultimodalContentSkipsThoughtsAndIgnoresMetadata() {
    val content =
      Content(
        role = "user",
        parts =
          listOf(
            Part(text = "internal reasoning", thought = true),
            Part(
              text = "look at these",
              partMetadata = mapOf("source" to "test"),
              thoughtSignature = byteArrayOf(9, 8),
            ),
            Part(inlineData = Blob(mimeType = "IMAGE/PNG", data = byteArrayOf(1, 2, 3))),
            Part(inlineData = Blob(mimeType = "audio/mpeg", data = byteArrayOf(4, 5))),
            Part(inlineData = Blob(mimeType = "video/mp4", data = byteArrayOf(6, 7))),
            Part(inlineData = Blob(mimeType = "application/pdf", data = byteArrayOf(8, 9))),
            Part(fileData = FileData(mimeType = "TEXT/PLAIN", fileUri = "gs://bucket/doc.txt")),
          ),
      )

    val wire =
      encodeToJsonObject(
        "gemini-decision-2",
        ClassifierRequest(content, mapOf("q" to binaryQuestion)),
      )
    val items = wire["input"]!!.jsonArray
    assertEquals(6, items.size)

    assertEquals("text", items[0].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("look at these", items[0].jsonObject["text"]?.jsonPrimitive?.content)

    assertEquals("image", items[1].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("image/png", items[1].jsonObject["mime_type"]?.jsonPrimitive?.content)
    assertEquals("AQID", items[1].jsonObject["data"]?.jsonPrimitive?.content)

    assertEquals("audio", items[2].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("audio/mpeg", items[2].jsonObject["mime_type"]?.jsonPrimitive?.content)

    assertEquals("video", items[3].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("video/mp4", items[3].jsonObject["mime_type"]?.jsonPrimitive?.content)

    assertEquals("document", items[4].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("application/pdf", items[4].jsonObject["mime_type"]?.jsonPrimitive?.content)

    assertEquals("document", items[5].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("text/plain", items[5].jsonObject["mime_type"]?.jsonPrimitive?.content)
    assertEquals("gs://bucket/doc.txt", items[5].jsonObject["uri"]?.jsonPrimitive?.content)
  }

  @Test
  fun encodeFileDataBlockTypes() {
    val cases =
      listOf(
        "image/jpeg" to "image",
        "audio/wav" to "audio",
        "video/webm" to "video",
        "application/pdf" to "document",
      )
    for ((mime, expectedType) in cases) {
      val content =
        Content(
          parts = listOf(Part(fileData = FileData(mimeType = mime, fileUri = "gs://b/file")))
        )
      val wire =
        encodeToJsonObject(
          "gemini-decision-2",
          ClassifierRequest(content, mapOf("q" to binaryQuestion)),
        )
      val item = wire["input"]!!.jsonArray.single().jsonObject
      assertEquals(expectedType, item["type"]?.jsonPrimitive?.content)
      assertEquals(mime, item["mime_type"]?.jsonPrimitive?.content)
      assertEquals("gs://b/file", item["uri"]?.jsonPrimitive?.content)
    }
  }

  @Test
  fun encodeContentRejectsInvalidParts() {
    val invalidContents =
      listOf(
        Content(parts = emptyList()),
        Content(parts = listOf(Part())),
        Content(parts = listOf(Part(text = "thought", thought = true))),
        Content(
          parts =
            listOf(
              Part(
                text = "both",
                inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)),
              )
            )
        ),
        Content(
          parts =
            listOf(
              Part(
                text = "both",
                fileData = FileData(mimeType = "image/png", fileUri = "gs://b/a"),
              )
            )
        ),
        Content(
          parts =
            listOf(
              Part(
                inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1)),
                fileData = FileData(mimeType = "image/png", fileUri = "gs://b/a"),
              )
            )
        ),
        Content(parts = listOf(Part(inlineData = Blob(mimeType = " ", data = byteArrayOf(1))))),
        Content(
          parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf())))
        ),
        Content(parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = null)))),
        Content(parts = listOf(Part(fileData = FileData(mimeType = "", fileUri = "gs://b/a")))),
        Content(parts = listOf(Part(fileData = FileData(mimeType = "image/png", fileUri = "  ")))),
        Content(parts = listOf(Part(functionCall = FunctionCall(name = "fn")))),
        Content(parts = listOf(Part(functionResponse = FunctionResponse(name = "fn")))),
        Content(parts = listOf(Part(toolCall = ToolCall(id = "tc")))),
        Content(parts = listOf(Part(toolResponse = ToolResponse(id = "tr")))),
        Content(parts = listOf(Part(executableCode = ExecutableCode(code = "1+1")))),
        Content(parts = listOf(Part(codeExecutionResult = CodeExecutionResult(output = "2")))),
        Content(
          parts =
            listOf(
              Part(
                fileData = FileData(mimeType = "video/mp4", fileUri = "gs://b/v"),
                videoMetadata = VideoMetadata(fps = 1.0),
              )
            )
        ),
        Content(
          parts =
            listOf(
              Part(text = "hi", mediaResolution = PartMediaResolution(numTokens = 32))
            )
        ),
      )

    for (content in invalidContents) {
      assertFailsWith<IllegalArgumentException> {
        encodeToJsonObject(
          "gemini-decision-2",
          ClassifierRequest(content, mapOf("q" to binaryQuestion)),
        )
      }
    }
  }

  @Test
  fun encodeQuestionsChoiceBinaryAndScore() {
    val request =
      ClassifierRequest(
        input = ClassifierContent.Text("sample"),
        questions =
          mapOf(
            "c" to choiceQuestion,
            "b_no_criteria" to Binary(instructions = "Yes or no?"),
            "b_with_criteria" to Binary(instructions = "Flag?", criteria = "Unsafe content"),
            "s" to scoreQuestion,
          ),
      )
    val wire = encodeToJsonObject("gemini-decision-2", request)
    val questions = wire["questions"]!!.jsonObject

    val choiceObj = questions["c"]!!.jsonObject
    assertEquals("choice", choiceObj["type"]?.jsonPrimitive?.content)
    assertEquals("Classify sentiment", choiceObj["instructions"]?.jsonPrimitive?.content)
    assertEquals(
      "Happy tone",
      choiceObj["criteria"]!!.jsonObject["positive"]?.jsonPrimitive?.content,
    )
    assertEquals("", choiceObj["criteria"]!!.jsonObject["negative"]?.jsonPrimitive?.content)

    val binaryNoCriteria = questions["b_no_criteria"]!!.jsonObject
    assertEquals("noul", binaryNoCriteria["type"]?.jsonPrimitive?.content)
    assertEquals("Yes or no?", binaryNoCriteria["instructions"]?.jsonPrimitive?.content)
    assertFalse("criteria" in binaryNoCriteria)

    val binaryWithCriteria = questions["b_with_criteria"]!!.jsonObject
    assertEquals("noul", binaryWithCriteria["type"]?.jsonPrimitive?.content)
    assertEquals(
      "Unsafe content",
      binaryWithCriteria["criteria"]!!.jsonObject["true_description"]?.jsonPrimitive?.content,
    )

    val scoreObj = questions["s"]!!.jsonObject
    assertEquals("score", scoreObj["type"]?.jsonPrimitive?.content)
    assertEquals("Rate quality", scoreObj["instructions"]?.jsonPrimitive?.content)
    assertEquals(
      listOf("Poor", "Fair", "Excellent"),
      scoreObj["criteria"]!!.jsonArray.map { it.jsonPrimitive.content },
    )
  }

  @Test
  fun encodeStructuredQuestionInstructionsAndCriteria() {
    val instr = ClassifierContent.JsonObject(buildJsonObject { put("task", "rate") })
    val critObj = ClassifierContent.JsonObject(buildJsonObject { put("rule", 1) })
    val critArr = ClassifierContent.JsonArray(buildJsonArray { add("a"); add("b") })
    val request =
      ClassifierRequest(
        input = ClassifierContent.Text("x"),
        questions =
          mapOf(
            "c" to Choice(instructions = instr, criteria = mapOf("l1" to critObj, "l2" to critArr)),
            "b" to Binary(instructions = instr, criteria = critObj),
            "s" to Score(instructions = instr, criteria = listOf(critObj, critArr)),
          ),
      )

    val questions = encodeToJsonObject("gemini-decision-2", request)["questions"]!!.jsonObject
    assertEquals(
      """{"task":"rate"}""",
      questions["c"]!!.jsonObject["instructions"]?.jsonPrimitive?.content,
    )
    assertEquals(
      """{"rule":1}""",
      questions["c"]!!.jsonObject["criteria"]!!.jsonObject["l1"]?.jsonPrimitive?.content,
    )
    assertEquals(
      """["a","b"]""",
      questions["c"]!!.jsonObject["criteria"]!!.jsonObject["l2"]?.jsonPrimitive?.content,
    )
    val binaryCrit = questions["b"]!!.jsonObject["criteria"]!!.jsonObject
    assertEquals("""{"rule":1}""", binaryCrit["true_description"]?.jsonPrimitive?.content)
    assertEquals(
      listOf("""{"rule":1}""", """["a","b"]"""),
      questions["s"]!!.jsonObject["criteria"]!!.jsonArray.map { it.jsonPrimitive.content },
    )
  }

  @Test
  fun encodeQuestionsRejectsNullInstructions() {
    val nullQuestions =
      listOf(
        Choice(instructions = null, criteria = mapOf("a" to "A", "b" to "B")),
        Binary(instructions = null, criteria = "True"),
        Score(instructions = null, criteria = listOf("Low", "High")),
      )
    for (question in nullQuestions) {
      val error =
        assertFailsWith<IllegalArgumentException> {
          encodeToJsonObject(
            "gemini-decision-2",
            ClassifierRequest(ClassifierContent.Text("x"), mapOf("target_q" to question)),
          )
        }
      assertTrue(error.message?.contains("target_q") == true)
    }
  }

  @Test
  fun decodeValidBatchAnswersWithAndWithoutConfidenceAndModelVersion() {
    val request =
      ClassifierRequest(
        input = ClassifierContent.Text("hello"),
        questions = mapOf("c" to choiceQuestion, "b" to binaryQuestion, "s" to scoreQuestion),
      )
    val body =
      """
      {
        "model_version": "gemini-decision-2-001",
        "answers": {
          "c": {
            "type": "choice",
            "choice": "positive",
            "probabilities": {"positive": 0.85, "negative": 0.15},
            "confidence": 0.9
          },
          "b": {
            "type": "noul",
            "noul": 0.25
          },
          "s": {
            "type": "score",
            "score": 1.5,
            "probabilities": {"0": 0.1, "1": 0.3, "2": 0.6},
            "confidence": null
          },
          "unrequested": {"type": "noul", "noul": 0.5}
        }
      }
      """
        .trimIndent()

    val response = decodeResponse(200, body, request)
    assertEquals("gemini-decision-2-001", response.modelVersion)
    assertEquals(setOf("c", "b", "s"), response.answers.keys)

    val choiceAns = assertIs<ChoiceAnswer>(response.answers["c"])
    assertEquals("positive", choiceAns.choice)
    assertEquals(0.85, choiceAns.probabilities["positive"])
    assertEquals(0.15, choiceAns.probabilities["negative"])
    assertEquals(0.9, choiceAns.confidence)

    val binaryAns = assertIs<BinaryAnswer>(response.answers["b"])
    assertEquals(0.25, binaryAns.probability)
    assertNull(binaryAns.confidence)

    val scoreAns = assertIs<ScoreAnswer>(response.answers["s"])
    assertEquals(1.5, scoreAns.score)
    assertEquals(mapOf(0 to 0.1, 1 to 0.3, 2 to 0.6), scoreAns.probabilities)
    assertNull(scoreAns.confidence)
  }

  @Test
  fun decodeSupportsCamelCaseModelVersionAndAbsentModelVersion() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val camelBody = """{"modelVersion":"v2-camel","answers":{"b":{"type":"noul","noul":0.5}}}"""
    assertEquals("v2-camel", decodeResponse(200, camelBody, request).modelVersion)

    val nullBody = """{"model_version":null,"answers":{"b":{"type":"noul","noul":0.5}}}"""
    assertNull(decodeResponse(200, nullBody, request).modelVersion)

    val absentBody = """{"answers":{"b":{"type":"noul","noul":0.5}}}"""
    assertNull(decodeResponse(200, absentBody, request).modelVersion)

    val invalidModelVersion =
      """{"model_version":123,"answers":{"b":{"type":"noul","noul":0.5}}}"""
    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(200, invalidModelVersion, request)
    }
  }

  @Test
  fun decodeClampsWithinToleranceAndNormalizesNegativeZero() {
    val request =
      ClassifierRequest(
        "x",
        mapOf("b" to binaryQuestion, "s" to scoreQuestion),
      )
    val body =
      """
      {
        "answers": {
          "b": {
            "type": "noul",
            "noul": -5e-7,
            "confidence": 1.0000005
          },
          "s": {
            "type": "score",
            "score": 2.0000005,
            "probabilities": {"0": -0.0, "1": 1.0000005, "2": 0.0}
          }
        }
      }
      """
        .trimIndent()

    val response = decodeResponse(200, body, request)
    val binaryAns = assertIs<BinaryAnswer>(response.answers["b"])
    assertEquals(0.0.toBits(), binaryAns.probability.toBits())
    assertEquals(1.0, binaryAns.confidence)

    val scoreAns = assertIs<ScoreAnswer>(response.answers["s"])
    assertEquals(2.0, scoreAns.score)
    assertEquals(0.0.toBits(), scoreAns.probabilities[0]!!.toBits())
    assertEquals(1.0, scoreAns.probabilities[1])
  }

  @Test
  fun decodeRejectsInvalidNumbersAndUnderflow() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val invalidBodies =
      listOf(
        """{"answers":{"b":{"type":"noul","noul":-1.1e-6}}}""",
        """{"answers":{"b":{"type":"noul","noul":1.0000011}}}""",
        """{"answers":{"b":{"type":"noul","noul":0.5,"confidence":-0.01}}}""",
        """{"answers":{"b":{"type":"noul","noul":0.5,"confidence":1.01}}}""",
        """{"answers":{"b":{"type":"noul","noul":"0.5"}}}""",
        """{"answers":{"b":{"type":"noul","noul":true}}}""",
        """{"answers":{"b":{"type":"noul","noul":"NaN"}}}""",
        """{"answers":{"b":{"type":"noul","noul":NaN}}}""",
        """{"answers":{"b":{"type":"noul","noul":Infinity}}}""",
        """{"answers":{"b":{"type":"noul","noul":1e-400}}}""",
        """{"answers":{"b":{"type":"noul","noul":-1e-400}}}""",
      )

    for (body in invalidBodies) {
      assertFailsWith<GeminiDecisionsException> { decodeResponse(200, body, request) }
    }
  }

  @Test
  fun decodeRejectsMismatchedTypesKeysAndLabels() {
    val choiceReq = ClassifierRequest("x", mapOf("c" to choiceQuestion))
    val scoreReq = ClassifierRequest("x", mapOf("s" to scoreQuestion))
    val binaryReq = ClassifierRequest("x", mapOf("b" to binaryQuestion))

    val invalidPayloads =
      listOf(
        binaryReq to """{"answers":{}}""",
        binaryReq to """{"not_answers":{}}""",
        binaryReq to """{"answers":{"b":{"type":"choice","noul":0.5}}}""",
        choiceReq to
          """
          {"answers":{"c":{"type":"choice","choice":"unknown",
          "probabilities":{"positive":0.5,"negative":0.5}}}}
          """
            .trimIndent(),
        choiceReq to
          """
          {"answers":{"c":{"type":"choice","choice":"positive",
          "probabilities":{"positive":0.5}}}}
          """
            .trimIndent(),
        choiceReq to
          """
          {"answers":{"c":{"type":"choice","choice":"positive",
          "probabilities":{"positive":0.5,"negative":0.3,"extra":0.2}}}}
          """
            .trimIndent(),
        scoreReq to
          """
          {"answers":{"s":{"type":"score","score":2.01,
          "probabilities":{"0":0.0,"1":0.0,"2":1.0}}}}
          """
            .trimIndent(),
        scoreReq to
          """
          {"answers":{"s":{"type":"score","score":1.0,
          "probabilities":{"01":0.5,"0":0.2,"2":0.3}}}}
          """
            .trimIndent(),
        scoreReq to
          """
          {"answers":{"s":{"type":"score","score":1.0,
          "probabilities":{"-1":0.1,"0":0.4,"1":0.5,"2":0.0}}}}
          """
            .trimIndent(),
        scoreReq to
          """{"answers":{"s":{"type":"score","score":1.0,"probabilities":{"0":0.5,"1":0.5}}}}""",
      )

    for ((req, body) in invalidPayloads) {
      assertFailsWith<GeminiDecisionsException> { decodeResponse(200, body, req) }
    }
  }

  @Test
  fun http400BlockedCodesReturnRefusalForAllQuestions() {
    val request =
      ClassifierRequest(
        "x",
        mapOf("c" to choiceQuestion, "b" to binaryQuestion, "s" to scoreQuestion),
      )
    val blockedCodes =
      listOf(
        "safety",
        "PROHIBITED_CONTENT",
        "blocklist",
        "Image_Safety",
        "jailbreak",
        "model_armor",
        "content_blocked",
      )

    for (code in blockedCodes) {
      val body = """{"error":{"code":"$code","message":"blocked"}}"""
      val response = decodeResponse(400, body, request)
      assertEquals(setOf("c", "b", "s"), response.answers.keys)
      assertTrue(response.answers.values.all { it is RefusalAnswer })
    }
  }

  @Test
  fun httpNonBlockedErrorsAndRateLimitPreserveMetadataWithoutLeakingPayloads() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val secretBody = """{"error":{"code":"INVALID_ARGUMENT","message":"SECRET_PAYLOAD_LEAK"}}"""

    val badRequest =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(
          statusCode = 400,
          body = secretBody,
          request = request,
          headers = mapOf("X-Goog-Request-Id" to "req-123_abc:1"),
        )
      }
    assertEquals(400, badRequest.statusCode)
    assertEquals("INVALID_ARGUMENT", badRequest.errorCode)
    assertEquals("req-123_abc:1", badRequest.requestId)
    assertFalse(badRequest.message!!.contains("SECRET_PAYLOAD_LEAK"))

    val rateLimit =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(
          statusCode = 429,
          body = """{"error":{"message":"SECRET_QUOTA_DETAIL"}}""",
          request = request,
          headers = mapOf("x-request-id" to "req-429"),
        )
      }
    assertEquals(429, rateLimit.statusCode)
    assertEquals("req-429", rateLimit.requestId)
    assertFalse(rateLimit.message!!.contains("SECRET_QUOTA_DETAIL"))
    assertTrue(
      rateLimit.message!!.contains("rate", ignoreCase = true) ||
        rateLimit.message!!.contains("quota", ignoreCase = true)
    )

    val unsanitizedHeaders =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(
          statusCode = 400,
          body = """{"error":{"code":"bad code with spaces"}}""",
          request = request,
          headers = mapOf("x-request-id" to "bad id with spaces"),
        )
      }
    assertNull(unsanitizedHeaders.errorCode)
    assertNull(unsanitizedHeaders.requestId)
  }

  @Test
  fun promptFeedbackBlockReasonCheckedBeforeAnswers() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion, "c" to choiceQuestion))

    val blockedSnake =
      """{"model_version":"m-block","prompt_feedback":{"block_reason":"SAFETY"},"answers":null}"""
    val snakeResp = decodeResponse(200, blockedSnake, request)
    assertEquals("m-block", snakeResp.modelVersion)
    assertEquals(mapOf("b" to RefusalAnswer, "c" to RefusalAnswer), snakeResp.answers)

    val blockedCamel =
      """{"modelVersion":"m-camel","promptFeedback":{"blockReason":"PROHIBITED_CONTENT"}}"""
    val camelResp = decodeResponse(200, blockedCamel, request)
    assertEquals("m-camel", camelResp.modelVersion)
    assertEquals(mapOf("b" to RefusalAnswer, "c" to RefusalAnswer), camelResp.answers)

    val unspecified =
      """
      {
        "prompt_feedback": {"block_reason": "BLOCK_REASON_UNSPECIFIED"},
        "answers": {
          "b": {"type": "noul", "noul": 0.7},
          "c": {
            "type": "choice",
            "choice": "positive",
            "probabilities": {"positive": 0.9, "negative": 0.1}
          }
        }
      }
      """
        .trimIndent()
    val unblockedResp = decodeResponse(200, unspecified, request)
    assertIs<BinaryAnswer>(unblockedResp.answers["b"])
    assertIs<ChoiceAnswer>(unblockedResp.answers["c"])

    val emptyReason =
      """
      {
        "prompt_feedback": {"block_reason": ""},
        "answers": {
          "b": {"type": "noul", "noul": 0.2},
          "c": {
            "type": "choice",
            "choice": "negative",
            "probabilities": {"positive": 0.1, "negative": 0.9}
          }
        }
      }
      """
        .trimIndent()
    assertIs<BinaryAnswer>(decodeResponse(200, emptyReason, request).answers["b"])

    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(200, """{"prompt_feedback":"bad"}""", request)
    }
    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(200, """{"prompt_feedback":{"block_reason":123}}""", request)
    }
  }

  @Test
  fun preParseNestingDepthGuardPreventsStackOverflow() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val overLimit = SchemaUtils.MAX_JSON_DEPTH + 5
    val deeplyNested = "[".repeat(overLimit) + "]".repeat(overLimit)
    val ex =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(200, """{"data":$deeplyNested}""", request)
      }
    assertNull(ex.statusCode)
    assertFalse(ex.message!!.contains(deeplyNested))

    val bracketsInString = "[".repeat(overLimit)
    val validWithStringBrackets =
      """{"model_version":"$bracketsInString","answers":{"b":{"type":"noul","noul":0.4}}}"""
    val okResp = decodeResponse(200, validWithStringBrackets, request)
    assertEquals(bracketsInString, okResp.modelVersion)
  }

  @Test
  fun malformedPayloadErrorNeverLeaksBody() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val secret = "SECRET_TOKEN_987654"
    val ex =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(200, "not-json-$secret", request)
      }
    assertFalse(ex.message!!.contains(secret))
  }

  @Test
  fun exceptionPropertiesPreserveMetadata() {
    val cause = IllegalStateException("root")
    val ex =
      GeminiDecisionsException(
        message = "failed",
        statusCode = 503,
        errorCode = "UNAVAILABLE",
        requestId = "req-1",
        cause = cause,
      )
    assertEquals("failed", ex.message)
    assertEquals(503, ex.statusCode)
    assertEquals("UNAVAILABLE", ex.errorCode)
    assertEquals("req-1", ex.requestId)
    assertEquals(cause, ex.cause)
  }

  @Test
  fun encodeRejectsBlankModel() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    assertFailsWith<IllegalArgumentException> { encodeDecisionsRequest("", request) }
    assertFailsWith<IllegalArgumentException> { encodeDecisionsRequest("   ", request) }
  }

  @Test
  fun choiceEmptyStringLabelRoundTripsEncodeAndDecode() {
    val emptyLabelChoice =
      Choice(instructions = "Pick", criteria = mapOf("" to "Empty label", "other" to "Other"))
    val request = ClassifierRequest("x", mapOf("c" to emptyLabelChoice))

    val wire = encodeToJsonObject("gemini-decision-2", request)
    val criteriaObj = wire["questions"]!!.jsonObject["c"]!!.jsonObject["criteria"]!!.jsonObject
    assertEquals("Empty label", criteriaObj[""]?.jsonPrimitive?.content)

    val responseBody =
      """
      {
        "answers": {
          "c": {
            "type": "choice",
            "choice": "",
            "probabilities": {"": 0.8, "other": 0.2}
          }
        }
      }
      """
        .trimIndent()
    val decoded = decodeResponse(200, responseBody, request)
    val answer = assertIs<ChoiceAnswer>(decoded.answers["c"])
    assertEquals("", answer.choice)
    assertEquals(mapOf("" to 0.8, "other" to 0.2), answer.probabilities)
  }

  @Test
  fun modelVersionPrecedenceAndInvalidCamelCase() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))

    val bothPresent =
      """
      {
        "model_version": "snake-v1",
        "modelVersion": "camel-v2",
        "answers": {"b": {"type": "noul", "noul": 0.5}}
      }
      """
        .trimIndent()
    assertEquals("snake-v1", decodeResponse(200, bothPresent, request).modelVersion)

    val snakeNullFallback =
      """
      {
        "model_version": null,
        "modelVersion": "camel-v2",
        "answers": {"b": {"type": "noul", "noul": 0.5}}
      }
      """
        .trimIndent()
    assertEquals("camel-v2", decodeResponse(200, snakeNullFallback, request).modelVersion)

    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(
        200,
        """{"modelVersion":42,"answers":{"b":{"type":"noul","noul":0.5}}}""",
        request,
      )
    }
    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(
        200,
        """{"model_version":null,"modelVersion":42,"answers":{"b":{"type":"noul","noul":0.5}}}""",
        request,
      )
    }
  }

  @Test
  fun scoreAnswerBoundaryClampingAndToleranceRejection() {
    val twoLevelScore = Score(instructions = "Rate", criteria = listOf("Low", "High"))
    val request = ClassifierRequest("x", mapOf("s" to twoLevelScore))

    val zeroBody =
      """{"answers":{"s":{"type":"score","score":0.0,"probabilities":{"0":1.0,"1":0.0}}}}"""
    val zeroAns = assertIs<ScoreAnswer>(decodeResponse(200, zeroBody, request).answers["s"])
    assertEquals(0.0.toBits(), zeroAns.score.toBits())

    val negTinyBody =
      """{"answers":{"s":{"type":"score","score":-1e-7,"probabilities":{"0":1.0,"1":0.0}}}}"""
    val negTinyAns = assertIs<ScoreAnswer>(decodeResponse(200, negTinyBody, request).answers["s"])
    assertEquals(0.0.toBits(), negTinyAns.score.toBits())

    val upperToleranceBody =
      """{"answers":{"s":{"type":"score","score":1.000001,"probabilities":{"0":0.0,"1":1.0}}}}"""
    val upperAns =
      assertIs<ScoreAnswer>(decodeResponse(200, upperToleranceBody, request).answers["s"])
    assertEquals(1.0, upperAns.score)

    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(
        200,
        """{"answers":{"s":{"type":"score","score":-1e-5,"probabilities":{"0":1.0,"1":0.0}}}}""",
        request,
      )
    }
    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(
        200,
        """{"answers":{"s":{"type":"score","score":1.000002,"probabilities":{"0":0.0,"1":1.0}}}}""",
        request,
      )
    }
  }

  @Test
  fun http400MalformedAndNonStringErrorCodeClearMetadataWithoutLeak() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))

    val malformed =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(400, "not-json-SECRET_400", request)
      }
    assertEquals(400, malformed.statusCode)
    assertNull(malformed.errorCode)
    assertFalse(malformed.message!!.contains("SECRET_400"))

    val nonStringCode =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(400, """{"error":{"code":400,"message":"SECRET_MSG"}}""", request)
      }
    assertEquals(400, nonStringCode.statusCode)
    assertNull(nonStringCode.errorCode)
    assertFalse(nonStringCode.message!!.contains("SECRET_MSG"))
  }

  @Test
  fun promptFeedbackNullReasonAndSafetyAlongsideAnswers() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))

    val nullSnake =
      """{"prompt_feedback":{"block_reason":null},"answers":{"b":{"type":"noul","noul":0.3}}}"""
    val snakeAns = assertIs<BinaryAnswer>(decodeResponse(200, nullSnake, request).answers["b"])
    assertEquals(0.3, snakeAns.probability)

    val nullCamel =
      """{"promptFeedback":{"blockReason":null},"answers":{"b":{"type":"noul","noul":0.6}}}"""
    val camelAns = assertIs<BinaryAnswer>(decodeResponse(200, nullCamel, request).answers["b"])
    assertEquals(0.6, camelAns.probability)

    val blockedWithValidAnswers =
      """{"prompt_feedback":{"block_reason":"SAFETY"},"answers":{"b":{"type":"noul","noul":0.9}}}"""
    assertEquals(RefusalAnswer, decodeResponse(200, blockedWithValidAnswers, request).answers["b"])
  }

  @Test
  fun exactMaxJsonDepthBoundaryAndEscapedQuotesInStrings() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val innerAtLimit = SchemaUtils.MAX_JSON_DEPTH - 1
    val depth400Body =
      """{"extra":${"[".repeat(innerAtLimit)}${"]".repeat(innerAtLimit)},""" +
        """"answers":{"b":{"type":"noul","noul":0.5}}}"""
    val depth400Ans =
      assertIs<BinaryAnswer>(decodeResponse(200, depth400Body, request).answers["b"])
    assertEquals(0.5, depth400Ans.probability)

    val innerOverLimit = SchemaUtils.MAX_JSON_DEPTH
    val depth401Body =
      """{"extra":${"[".repeat(innerOverLimit)}${"]".repeat(innerOverLimit)},""" +
        """"answers":{"b":{"type":"noul","noul":0.5}}}"""
    assertFailsWith<GeminiDecisionsException> { decodeResponse(200, depth401Body, request) }

    val escapedInString = """a\"${"[".repeat(410)}\\\"${"[".repeat(410)}"""
    val escapedInStringBody =
      """{"model_version":"$escapedInString","answers":{"b":{"type":"noul","noul":0.4}}}"""
    val escapedResp = decodeResponse(200, escapedInStringBody, request)
    assertEquals(0.4, assertIs<BinaryAnswer>(escapedResp.answers["b"]).probability)

    val closedAfterEscapedBackslash =
      """{"model_version":"end\\","extra":${"[".repeat(innerOverLimit)}""" +
        """${"]".repeat(innerOverLimit)},"answers":{"b":{"type":"noul","noul":0.4}}}"""
    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(200, closedAfterEscapedBackslash, request)
    }
  }

  @Test
  fun decodeRejectsTrailingGarbageBomTruncatedWhitespaceAndNonObjectRoots() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val secret = "SECRET_2XX_PAYLOAD"
    val valid = """{"answers":{"b":{"type":"noul","noul":0.5}}}"""
    val malformedBodies =
      listOf(
        "\uFEFF$valid",
        "$valid garbage $secret",
        """$valid{"extra":"$secret"}""",
        """{"answers":{"b":{"type":"noul","noul":0."$secret""",
        "",
        "   \r\n\t ",
        "[]",
        """"$secret"""",
        "null",
        "123",
        "true",
      )

    for (body in malformedBodies) {
      val ex = assertFailsWith<GeminiDecisionsException> { decodeResponse(200, body, request) }
      assertNull(ex.statusCode)
      assertFalse(ex.message!!.contains(secret))
    }
  }

  @Test
  fun decodeRejectsMalformedNumbersAndHandlesScientificBoundaries() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val invalidNoulLiterals =
      listOf(
        "+0.5",
        ".5",
        "0.",
        "05",
        "-05",
        "1e+",
        "1e",
        "0x10",
        "null",
        "1e500",
        "-1e500",
        "1e-324",
        "0.00000000000000000001e-310",
      )
    for (literal in invalidNoulLiterals) {
      val ex =
        assertFailsWith<GeminiDecisionsException> {
          decodeResponse(200, """{"answers":{"b":{"type":"noul","noul":$literal}}}""", request)
        }
      assertNull(ex.statusCode)
    }

    val validBoundaryCases =
      listOf(
        "1e-300" to 1e-300.toBits(),
        "0.000e+0" to 0.0.toBits(),
        "-0.0e-500" to 0.0.toBits(),
        "1.000000999999" to 1.0.toBits(),
        "-9.999999e-7" to 0.0.toBits(),
      )
    for ((literal, expectedBits) in validBoundaryCases) {
      val body = """{"answers":{"b":{"type":"noul","noul":$literal}}}"""
      val ans = assertIs<BinaryAnswer>(decodeResponse(200, body, request).answers["b"])
      assertEquals(expectedBits, ans.probability.toBits())
    }

    val invalidConfidenceLiterals =
      listOf(""""0.5"""", "true", "{}", "[]", "1e-400", "1e500", "-1.1e-6", "1.0000011")
    for (literal in invalidConfidenceLiterals) {
      val body = """{"answers":{"b":{"type":"noul","noul":0.5,"confidence":$literal}}}"""
      val ex = assertFailsWith<GeminiDecisionsException> { decodeResponse(200, body, request) }
      assertNull(ex.statusCode)
    }
  }

  @Test
  fun decodeRejectsUnquotedPrimitivesTypeMismatchesAndValidatesDuplicateKeys() {
    val binaryReq = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val choiceReq = ClassifierRequest("x", mapOf("c" to choiceQuestion))
    val scoreReq = ClassifierRequest("x", mapOf("s" to scoreQuestion))

    val invalidCases =
      listOf(
        binaryReq to """{"answers":{"b":{"type":noul,"noul":0.5}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":positive,""" +
          """"probabilities":{"positive":0.8,"negative":0.2}}}}""",
        binaryReq to """{"model_version":v1,"answers":{"b":{"type":"noul","noul":0.5}}}""",
        binaryReq to """{"prompt_feedback":{"block_reason":SAFETY}}""",
        binaryReq to """{"answers":null}""",
        binaryReq to """{"answers":[]}""",
        binaryReq to """{"answers":"ok"}""",
        binaryReq to """{"answers":42}""",
        binaryReq to """{"answers":{"b":null}}""",
        binaryReq to """{"answers":{"b":[]}}""",
        binaryReq to """{"answers":{"b":"yes"}}""",
        binaryReq to """{"answers":{"b":42}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":"positive"}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":"positive","probabilities":null}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":"positive","probabilities":[]}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":"positive","probabilities":"all"}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":"positive",""" +
          """"probabilities":{"positive":1.0}}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":"positive",""" +
          """"probabilities":{"positive":0.5,"negative":0.3,"extra":0.2}}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":1,""" +
          """"probabilities":{"positive":0.5,"negative":0.5}}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":true,""" +
          """"probabilities":{"positive":0.5,"negative":0.5}}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":null,""" +
          """"probabilities":{"positive":0.5,"negative":0.5}}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":{},""" +
          """"probabilities":{"positive":0.5,"negative":0.5}}}}""",
        choiceReq to
          """{"answers":{"c":{"type":"choice","choice":"positive",""" +
          """"probabilities":{"Positive":0.8,"negative":0.2}}}}""",
        scoreReq to
          """{"answers":{"s":{"type":"score","score":1.0}}}""",
        scoreReq to
          """{"answers":{"s":{"type":"score","probabilities":{"0":0.5,"1":0.3,"2":0.2}}}}""",
        scoreReq to
          """{"answers":{"s":{"type":"score","score":null,""" +
          """"probabilities":{"0":0.5,"1":0.3,"2":0.2}}}}""",
        scoreReq to
          """{"answers":{"s":{"type":"score","score":1.0,"probabilities":null}}}""",
        scoreReq to
          """{"answers":{"s":{"type":"score","score":1.0,"probabilities":[]}}}""",
        scoreReq to
          """{"answers":{"s":{"type":"score","score":1.0,"probabilities":{"0":0.5,"1":0.5}}}}""",
        scoreReq to
          """{"answers":{"s":{"type":"score","score":1.0,""" +
          """"probabilities":{"0":0.2,"1":0.3,"2":0.4,"3":0.1}}}}""",
        scoreReq to
          """{"answers":{"s":{"type":"score","score":1.0,""" +
          """"probabilities":{"0":0.2,"1":0.3,"Two":0.5}}}}""",
      )
    for ((req, body) in invalidCases) {
      val ex = assertFailsWith<GeminiDecisionsException> { decodeResponse(200, body, req) }
      assertNull(ex.statusCode)
    }

    val dupAnswerBody =
      """{"answers":{"b":{"type":"noul","noul":0.1},"b":{"type":"noul","noul":0.8}}}"""
    val dupAns = assertIs<BinaryAnswer>(decodeResponse(200, dupAnswerBody, binaryReq).answers["b"])
    assertEquals(0.8, dupAns.probability)

    val dupProbsBody =
      """{"answers":{"c":{"type":"choice","choice":"positive",""" +
        """"probabilities":{"positive":0.1,"negative":0.2,"positive":0.8}}}}"""
    val dupChoice =
      assertIs<ChoiceAnswer>(decodeResponse(200, dupProbsBody, choiceReq).answers["c"])
    assertEquals(0.8, dupChoice.probabilities["positive"])

    val dupInvalidOverride =
      """{"answers":{"b":{"type":"noul","noul":0.5},"b":{"type":"noul","noul":2.0}}}"""
    assertFailsWith<GeminiDecisionsException> {
      decodeResponse(200, dupInvalidOverride, binaryReq)
    }
  }

  @Test
  fun decodeAdversarialNestingDepthAndUnicodeEscapedFormatting() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))
    val overLimit = SchemaUtils.MAX_JSON_DEPTH + 1
    val underflowAttempt =
      "}}}}}}]]]]]]${"[".repeat(overLimit)}${"]".repeat(overLimit)}"
    val exUnderflow =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(200, underflowAttempt, request)
      }
    assertNull(exUnderflow.statusCode)

    val interleavedAtLimit = interleavedNested(SchemaUtils.MAX_JSON_DEPTH - 1)
    val acceptedBody =
      """{"extra":$interleavedAtLimit,"answers":{"b":{"type":"noul","noul":0.5}}}"""
    val okAns = assertIs<BinaryAnswer>(decodeResponse(200, acceptedBody, request).answers["b"])
    assertEquals(0.5, okAns.probability)

    val interleavedOverLimit = interleavedNested(SchemaUtils.MAX_JSON_DEPTH)
    val rejectedBody =
      """{"extra":$interleavedOverLimit,"answers":{"b":{"type":"noul","noul":0.5}}}"""
    val exInterleaved =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(200, rejectedBody, request)
      }
    assertNull(exInterleaved.statusCode)

    val formattedUnicodeBody =
      "{\r\n\t\"answers\": {\r\n\t\t\"\\u0062\": {\r\n\t\t\t" +
        "\"\\u0074\\u0079\\u0070\\u0065\": \"\\u006e\\u006f\\u0075\\u006c\",\r\n\t\t\t" +
        "\"\\u006e\\u006f\\u0075\\u006c\": 0.75\r\n\t\t}\r\n\t}\r\n}"
    val unicodeAns =
      assertIs<BinaryAnswer>(decodeResponse(200, formattedUnicodeBody, request).answers["b"])
    assertEquals(0.75, unicodeAns.probability)
  }

  @Test
  fun http400SafetyTrimmedMalformedBodiesAndErrorCodeBoundaries() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion, "c" to choiceQuestion))

    val trimmedSafety =
      decodeResponse(400, """{"error":{"code":" safety "}}""", request)
    assertEquals(mapOf("b" to RefusalAnswer, "c" to RefusalAnswer), trimmedSafety.answers)

    val secret = "SECRET_400_LEAK"
    val deepJson = """{"error":{"code":"$secret"},"extra":${"[".repeat(405)}${"]".repeat(405)}}"""
    val malformed400Bodies =
      listOf(
        """{"error":"SAFETY"}""",
        """{"error":[]}""",
        """{"error":null}""",
        """{"error":{"code":["SAFETY"]}}""",
        """{"error":{"code":{"nested":"SAFETY"}}}""",
        deepJson,
        "<html>Bad Request $secret</html>",
        "",
      )
    for (body in malformed400Bodies) {
      val ex = assertFailsWith<GeminiDecisionsException> { decodeResponse(400, body, request) }
      assertEquals(400, ex.statusCode)
      assertNull(ex.errorCode)
      assertFalse(ex.message!!.contains(secret))
    }

    val code64 = "E".repeat(64)
    val ex64 =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(400, """{"error":{"code":"$code64"}}""", request)
      }
    assertEquals(code64, ex64.errorCode)

    val code65 = "E".repeat(65)
    val ex65 =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(400, """{"error":{"code":"$code65"}}""", request)
      }
    assertNull(ex65.errorCode)

    val invalidCodes = listOf("""BAD\nCODE""", """BAD\rCODE""", "BAD/CODE", "BAD<CODE")
    for (code in invalidCodes) {
      val ex =
        assertFailsWith<GeminiDecisionsException> {
          decodeResponse(400, """{"error":{"code":"$code"}}""", request)
        }
      assertNull(ex.errorCode)
    }
  }

  @Test
  fun requestIdSanitizationFallbackAndNon2xxStatusCodes() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion))

    val id128 = "r".repeat(128)
    val ex128 =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(
          400,
          """{"error":{"code":"INVALID"}}""",
          request,
          headers = mapOf("x-request-id" to id128),
        )
      }
    assertEquals(id128, ex128.requestId)

    val id129 = "r".repeat(129)
    val invalidRequestIds = listOf(id129, "req\r1", "req\n1", "req 1", "req\u00071")
    for (badId in invalidRequestIds) {
      val ex =
        assertFailsWith<GeminiDecisionsException> {
          decodeResponse(
            400,
            """{"error":{"code":"INVALID"}}""",
            request,
            headers = mapOf("x-request-id" to badId),
          )
        }
      assertNull(ex.requestId)
    }

    val fallbackCases =
      listOf(
        mapOf("x-request-id" to "   ", "x-goog-request-id" to "goog-1") to "goog-1",
        mapOf("x-request-id" to "bad id\n", "x-goog-request-id" to "goog-2") to "goog-2",
        mapOf("x-request-id" to id129, "x-goog-request-id" to "goog-3") to "goog-3",
      )
    for ((headers, expectedId) in fallbackCases) {
      val ex =
        assertFailsWith<GeminiDecisionsException> {
          decodeResponse(400, """{"error":{"code":"INVALID"}}""", request, headers = headers)
        }
      assertEquals(expectedId, ex.requestId)
    }

    val secret = "SECRET_HTML_ERROR"
    for (status in listOf(401, 403, 404, 502, 503)) {
      val ex =
        assertFailsWith<GeminiDecisionsException> {
          decodeResponse(status, "<html>$secret</html>", request)
        }
      assertEquals(status, ex.statusCode)
      assertNull(ex.errorCode)
      assertFalse(ex.message!!.contains(secret))
    }
  }

  @Test
  fun encodeTrimsMultimodalMimeTypeAndFileUri() {
    val content =
      Content(
        parts =
          listOf(
            Part(inlineData = Blob(mimeType = " image/png ", data = byteArrayOf(1, 2))),
            Part(
              fileData = FileData(mimeType = " video/mp4 ", fileUri = " gs://bucket/v.mp4 ")
            ),
          )
      )
    val wire =
      encodeToJsonObject(
        "gemini-decision-2",
        ClassifierRequest(content, mapOf("b" to binaryQuestion)),
      )
    val items = wire["input"]!!.jsonArray
    assertEquals(2, items.size)
    assertEquals("image", items[0].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("image/png", items[0].jsonObject["mime_type"]?.jsonPrimitive?.content)
    assertEquals("video", items[1].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("video/mp4", items[1].jsonObject["mime_type"]?.jsonPrimitive?.content)
    assertEquals("gs://bucket/v.mp4", items[1].jsonObject["uri"]?.jsonPrimitive?.content)
  }

  @Test
  fun promptFeedbackMalformedShapesAndNullFallbackToCamelCase() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion, "c" to choiceQuestion))
    val malformedFeedbackBodies =
      listOf(
        """{"prompt_feedback":[]}""",
        """{"prompt_feedback":true}""",
        """{"prompt_feedback":123}""",
        """{"prompt_feedback":{"block_reason":{}}}""",
        """{"prompt_feedback":{"block_reason":[]}}""",
        """{"prompt_feedback":{"block_reason":true}}""",
      )
    for (body in malformedFeedbackBodies) {
      val ex = assertFailsWith<GeminiDecisionsException> { decodeResponse(200, body, request) }
      assertNull(ex.statusCode)
    }

    val fallbackBody =
      """{"prompt_feedback":null,"promptFeedback":{"blockReason":"BLOCKLIST"}}"""
    val resp = decodeResponse(200, fallbackBody, request)
    assertEquals(mapOf("b" to RefusalAnswer, "c" to RefusalAnswer), resp.answers)
  }

  @Test
  fun encodeTrimsModelName() {
    val wire =
      encodeToJsonObject(
        "  gemini-decision-2\t\n",
        ClassifierRequest("x", mapOf("b" to binaryQuestion)),
      )
    assertEquals("gemini-decision-2", wire["model"]?.jsonPrimitive?.content)
  }

  @Test
  fun http400GoogleRpcStatusAndArrayWrappedErrorPayloads() {
    val request = ClassifierRequest("x", mapOf("b" to binaryQuestion, "c" to choiceQuestion))

    val rpcBody =
      """{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"SECRET_PAYLOAD"}}"""
    val rpcEx = assertFailsWith<GeminiDecisionsException> { decodeResponse(400, rpcBody, request) }
    assertEquals(400, rpcEx.statusCode)
    assertEquals("INVALID_ARGUMENT", rpcEx.errorCode)
    assertFalse(rpcEx.message!!.contains("SECRET_PAYLOAD"))

    val arrayWrappedBody =
      """[{"error":{"code":400,"status":"FAILED_PRECONDITION","message":"SECRET_ARRAY"}}]"""
    val arrayEx =
      assertFailsWith<GeminiDecisionsException> { decodeResponse(400, arrayWrappedBody, request) }
    assertEquals(400, arrayEx.statusCode)
    assertEquals("FAILED_PRECONDITION", arrayEx.errorCode)
    assertFalse(arrayEx.message!!.contains("SECRET_ARRAY"))

    val codePrecedenceBody = """{"error":{"code":"CUSTOM_CODE","status":"INVALID_ARGUMENT"}}"""
    val precedenceEx =
      assertFailsWith<GeminiDecisionsException> {
        decodeResponse(400, codePrecedenceBody, request)
      }
    assertEquals("CUSTOM_CODE", precedenceEx.errorCode)

    val safetyStatusBody = """{"error":{"code":400,"status":"PROHIBITED_CONTENT","message":"x"}}"""
    val safetyResponse = decodeResponse(400, safetyStatusBody, request)
    assertEquals(mapOf("b" to RefusalAnswer, "c" to RefusalAnswer), safetyResponse.answers)

    val emptyArrayEx =
      assertFailsWith<GeminiDecisionsException> { decodeResponse(400, "[]", request) }
    assertEquals(400, emptyArrayEx.statusCode)
    assertNull(emptyArrayEx.errorCode)
  }

  private fun interleavedNested(levels: Int): String {
    var acc = "1"
    for (i in levels - 1 downTo 0) {
      acc = if (i % 2 == 0) """{"k":$acc}""" else "[$acc]"
    }
    return acc
  }

  private fun encodeToJsonObject(model: String, request: ClassifierRequest): JsonObject =
    Json.parseToJsonElement(encodeDecisionsRequest(model, request)).jsonObject

  private fun decodeResponse(
    statusCode: Int,
    body: String,
    request: ClassifierRequest,
    headers: Map<String, String> = emptyMap(),
  ): ClassifierResponse = decodeDecisionsResponse(statusCode, body, request, headers)
}
