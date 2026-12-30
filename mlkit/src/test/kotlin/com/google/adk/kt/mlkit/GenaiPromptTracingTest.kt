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
@file:OptIn(ExperimentalGenAiApi::class)

package com.google.adk.kt.mlkit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.ExecutableCode
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.InteractionStatus
import com.google.adk.kt.types.Language
import com.google.adk.kt.types.Outcome
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.PartMediaResolution
import com.google.adk.kt.types.PartMediaResolutionLevel
import com.google.adk.kt.types.PartialArg
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.ThinkingLevel
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolResponse
import com.google.adk.kt.types.ToolType
import com.google.adk.kt.types.Transcription
import com.google.adk.kt.types.TurnCompleteReason
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.UsageMetadata
import com.google.common.truth.Truth.assertThat
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.common.FunctionCall as MlKitFunctionCall
import com.google.mlkit.genai.prompt.Candidate as MlKitCandidate
import com.google.mlkit.genai.prompt.Content as MlKitContent
import com.google.mlkit.genai.prompt.FunctionCallPart
import com.google.mlkit.genai.prompt.FunctionResponsePart as MlKitFunctionResponsePart
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerateContentResponse
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.schema.tools.FunctionDeclaration as MlKitFunctionDeclaration
import java.math.BigDecimal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.robolectric.shadows.ShadowLog

@RunWith(AndroidJUnit4::class)
class GenaiPromptTracingTest {

  private val fakeModel =
    object : Model {
      override val name = "test-model"

      override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> =
        emptyFlow()
    }

  @Test
  fun formatLlmRequest_redactsTextParts() {
    val request =
      LlmRequest(
        model = fakeModel,
        contents = listOf(Content(role = Role.USER, parts = listOf(Part(text = "secret hello")))),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).doesNotContain("secret hello")
    assertThat(trace).contains("[REDACTED - length 12 chars]")
  }

  @Test
  fun formatLlmRequest_redactsSystemInstruction() {
    val request =
      LlmRequest(
        model = fakeModel,
        config =
          GenerateContentConfig(
            systemInstruction = Content(parts = listOf(Part(text = "be helpful"))),
            temperature = 0.5f,
          ),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).doesNotContain("be helpful")
    assertThat(trace).contains("[REDACTED - length 10 chars]")
    // Non-sensitive config metadata is preserved.
    assertThat(trace).contains("temperature=0.5")
  }

  @Test
  fun formatLlmRequest_redactsFunctionCallArgValuesButKeepsKeys() {
    val request =
      LlmRequest(
        model = fakeModel,
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionCall =
                      FunctionCall(
                        name = "get_weather",
                        args = mapOf("location" to "Zurich", "days" to 3),
                      )
                  )
                ),
            )
          ),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).doesNotContain("Zurich")
    // Function name and argument keys are kept; only the values are redacted.
    assertThat(trace).contains("get_weather")
    assertThat(trace).contains("location=[REDACTED - length 6 chars]")
    assertThat(trace).contains("days=[REDACTED - length 1 chars]")
  }

  @Test
  fun formatLlmRequest_redactsFunctionResponseValuesButKeepsKeys() {
    val request =
      LlmRequest(
        model = fakeModel,
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse =
                      FunctionResponse(
                        name = "get_weather",
                        response = mapOf("temperature" to "20C"),
                      )
                  )
                ),
            )
          ),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).doesNotContain("20C")
    assertThat(trace).contains("temperature=[REDACTED - length 3 chars]")
  }

  @Test
  fun formatLlmRequest_redactsFunctionResponseMediaButKeepsMimeTypes() {
    val response =
      FunctionResponse(
        name = "render_chart",
        parts =
          listOf(
            FunctionResponsePart(
              inlineData =
                FunctionResponseBlob(
                  mimeType = "image/png",
                  displayName = "secret.png",
                  data = byteArrayOf(7, 7, 7),
                )
            ),
            FunctionResponsePart(
              fileData =
                FunctionResponseFileData(
                  mimeType = "application/pdf",
                  displayName = "secret-report.pdf",
                  fileUri = "gs://secret/report.pdf",
                )
            ),
          ),
      )
    val request =
      LlmRequest(
        model = fakeModel,
        contents =
          listOf(Content(role = Role.USER, parts = listOf(Part(functionResponse = response)))),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).doesNotContain("secret")
    assertThat(trace).contains("FunctionResponseBlob(mimeType=image/png, bytes=3)")
    assertThat(trace).contains("mimeType=image/png")
    assertThat(trace).contains("mimeType=application/pdf")
    assertThat(trace).contains("fileUri=[REDACTED - length 22 chars]")
  }

  @Test
  fun formatLlmRequest_keepsModelName() {
    val request = LlmRequest(model = fakeModel)

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).contains("model=test-model")
  }

  @Test
  fun formatLlmResponse_redactsContentText() {
    val response =
      LlmResponse(
        content = Content(role = Role.MODEL, parts = listOf(Part(text = "response text"))),
        finishReason = FinishReason.STOP,
      )

    val trace = GenaiPromptTracing.format(response)

    assertThat(trace).doesNotContain("response text")
    assertThat(trace).contains("[REDACTED - length 13 chars]")
    // Non-sensitive metadata is preserved.
    assertThat(trace).contains("finishReason=STOP")
  }

  /** Whether thinking was requested is metadata, not content, so it is traced verbatim. */
  @Test
  fun formatGenerateContentRequest_reportsThinkingMode() {
    val request =
      GenerateContentRequest.Builder(TextPart("secret hello"))
        .apply { enableThinking = true }
        .build()

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace)
      .isEqualTo(
        "generateContentRequest: text: [REDACTED - length 12 chars], " +
          "systemInstruction: [REDACTED - length 0 chars], images: 0, " +
          "functionCalls: 0, functionResponses: 0, tools: [], enableThinking: true"
      )
  }

  /** Part counts and tool names are traced; call arguments and response values are not. */
  @Test
  fun formatGenerateContentRequest_reportsFunctionPartCountsAndToolNames() {
    val request =
      GenerateContentRequest.Builder(
          listOf(
            MlKitContent.builder()
              .setRole(MlKitContent.Role.USER)
              .addPart(TextPart("weather?"))
              .build(),
            MlKitContent.builder()
              .setRole(MlKitContent.Role.MODEL)
              .addPart(
                FunctionCallPart(
                  MlKitFunctionCall(
                    name = "get_weather",
                    arguments = mapOf("city" to FunctionArgValue.StringValue("Zurich")),
                    id = "call-1",
                  )
                )
              )
              .build(),
            MlKitContent.builder()
              .setRole(MlKitContent.Role.USER)
              .addPart(
                MlKitFunctionResponsePart(
                  id = "call-1",
                  name = "get_weather",
                  response = mapOf("temperature" to "20C"),
                )
              )
              .build(),
          )
        )
        .setTools(
          listOf(
            MlKitFunctionDeclaration(name = "get_weather", description = "Looks up the weather."),
            MlKitFunctionDeclaration(name = "get_time", description = "Tells the time."),
          )
        )
        .build()

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace)
      .isEqualTo(
        "generateContentRequest: text: [REDACTED - length 8 chars], " +
          "systemInstruction: [REDACTED - length 0 chars], images: 0, " +
          "functionCalls: 1, functionResponses: 1, tools: [get_weather, get_time], " +
          "enableThinking: false"
      )
    assertThat(trace).doesNotContain("Zurich")
    assertThat(trace).doesNotContain("20C")
    assertThat(trace).doesNotContain("weather?")
  }

  @After
  fun tearDown() {
    ShadowLog.clear()
  }

  @Test
  fun formatLlmRequest_summarizesInlineDataAndThoughtSignatureWithoutRawBytes() {
    val largeBlob = ByteArray(1024 * 1024) { (it % 127).toByte() }
    val signature = byteArrayOf(11, 22, 33, 44, 55)
    val request =
      LlmRequest(
        model = fakeModel,
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    inlineData =
                      Blob(
                        mimeType = "image/jpeg",
                        displayName = "secret-photo.jpg",
                        data = largeBlob,
                      ),
                    thoughtSignature = signature,
                  ),
                  Part(inlineData = Blob(mimeType = "image/png", data = null)),
                ),
            )
          ),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).contains("Blob(mimeType=image/jpeg, bytes=1048576)")
    assertThat(trace).contains("Blob(mimeType=image/png, bytes=null)")
    assertThat(trace).contains("thoughtSignature=[REDACTED - 5 bytes]")
    assertThat(trace).doesNotContain("secret-photo.jpg")
    assertThat(trace).doesNotContain("11, 22, 33")
    assertThat(trace.length).isLessThan(500)
  }

  @Test
  fun formatLlmRequest_redactsFileDataCodeToolCallsAndContinuationToken() {
    val request =
      LlmRequest(
        model = fakeModel,
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    fileData =
                      FileData(
                        mimeType = "application/pdf",
                        displayName = "secret.pdf",
                        fileUri = "https://example.com/secret/doc.pdf",
                      ),
                    toolCall =
                      ToolCall(
                        id = "tc-secret-id",
                        toolType = ToolType.GOOGLE_SEARCH_WEB,
                        args = mapOf("secret_query_key" to "secret value"),
                      ),
                    toolResponse =
                      ToolResponse(
                        id = "tr-secret-id",
                        toolType = ToolType("CUSTOM_SECRET_TOOL"),
                        response = mapOf("secret_resp_key" to "secret result"),
                      ),
                    executableCode =
                      ExecutableCode(language = Language.PYTHON, code = "print('s')"),
                    codeExecutionResult =
                      CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "secret stdout"),
                    partMetadata = mapOf("secret_meta_key" to "secret_meta_val"),
                    mediaResolution =
                      PartMediaResolution(
                        level = PartMediaResolutionLevel.MEDIA_RESOLUTION_LOW,
                        numTokens = 64,
                      ),
                  ),
                  Part(
                    functionResponse =
                      FunctionResponse(
                        name = "both_media",
                        parts =
                          listOf(
                            FunctionResponsePart(
                              inlineData =
                                FunctionResponseBlob(
                                  mimeType = "image/png",
                                  data = byteArrayOf(1, 2),
                                ),
                              fileData =
                                FunctionResponseFileData(
                                  mimeType = "text/plain",
                                  fileUri = "gs://bucket/secret.txt",
                                ),
                            )
                          ),
                      )
                  ),
                ),
            )
          ),
        config =
          GenerateContentConfig(
            thinkingConfig =
              ThinkingConfig(
                includeThoughts = true,
                thinkingBudget = 128,
                thinkingLevel = ThinkingLevel.LOW,
              ),
            labels = mapOf("secret_label_key" to "secret_label_val"),
            continuationToken = byteArrayOf(9, 8, 7, 6),
          ),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).doesNotContain("secret")
    assertThat(trace).doesNotContain("CUSTOM_SECRET_TOOL")
    assertThat(trace).doesNotContain("print('s')")
    assertThat(trace).doesNotContain("9, 8, 7, 6")
    assertThat(trace).contains("fileUri=[REDACTED - length 34 chars]")
    assertThat(trace).contains("toolType=GOOGLE_SEARCH_WEB, argsCount=1")
    assertThat(trace).contains("toolType=[REDACTED], responseCount=1")
    assertThat(trace).contains("code=[REDACTED - length 10 chars]")
    assertThat(trace).contains("output=[REDACTED - length 13 chars]")
    assertThat(trace).contains("partMetadataCount=1")
    assertThat(trace).contains("PartMediaResolution(level=MEDIA_RESOLUTION_LOW, numTokens=64)")
    assertThat(trace).contains("FunctionResponseBlob(mimeType=image/png, bytes=2)")
    assertThat(trace)
      .contains(
        "FunctionResponseFileData(mimeType=text/plain, fileUri=[REDACTED - length 22 chars])"
      )
    assertThat(trace)
      .contains("ThinkingConfig(includeThoughts=true, thinkingBudget=128, thinkingLevel=LOW)")
    assertThat(trace).contains("labelsCount=1")
    assertThat(trace).contains("continuationToken=[REDACTED - 4 bytes]")
  }

  @Test
  fun formatLlmRequest_neverCallsToStringOnArbitraryValuesAndRedactsBooleans() {
    val throwingSentinel =
      object {
        override fun toString(): String = throw AssertionError("toString must not be called")
      }
    val throwingNumber =
      object : Number() {
        override fun toByte(): Byte = 0
        override fun toDouble(): Double = 0.0
        override fun toFloat(): Float = 0f
        override fun toInt(): Int = 0
        override fun toLong(): Long = 0L
        override fun toShort(): Short = 0
        override fun toString(): String = throw AssertionError("Number.toString must not be called")
      }
    val cyclic = mutableMapOf<String, Any?>()
    cyclic["self"] = cyclic
    val hugeKey = "k".repeat(200)
    val args =
      linkedMapOf<String, Any?>(
        "flagTrue" to true,
        "flagFalse" to false,
        "missing" to null,
        "ch" to 'x',
        "raw" to byteArrayOf(1, 2, 3, 4),
        "blob" to Blob(mimeType = "image/png", data = byteArrayOf(5, 6)),
        "sentinel" to throwingSentinel,
        "num" to throwingNumber,
        "big" to BigDecimal("1234567890"),
        "cycle" to cyclic,
        hugeKey to "v",
        "bad\nkey" to "v",
        "https://secret.example/x" to "v",
      )
    val request =
      LlmRequest(
        model = fakeModel,
        contents =
          listOf(
            Content(
              role = "custom_secret_role",
              parts = listOf(Part(functionCall = FunctionCall(name = "fn", args = args))),
            )
          ),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).contains("role=[REDACTED]")
    assertThat(trace).contains("flagTrue=[REDACTED - boolean]")
    assertThat(trace).contains("flagFalse=[REDACTED - boolean]")
    assertThat(trace).contains("missing=[REDACTED - null]")
    assertThat(trace).contains("ch=[REDACTED - length 1 chars]")
    assertThat(trace).contains("raw=[REDACTED - 4 bytes]")
    assertThat(trace).contains("blob=[REDACTED - 2 bytes]")
    assertThat(trace).contains("sentinel=[REDACTED]")
    assertThat(trace).contains("num=[REDACTED]")
    assertThat(trace).contains("big=[REDACTED]")
    assertThat(trace).contains("cycle=[REDACTED]")
    assertThat(trace).doesNotContain(hugeKey)
    assertThat(trace).doesNotContain("bad\nkey")
    assertThat(trace).doesNotContain("secret.example")
    assertThat(trace).contains("[REDACTED_KEY]=[REDACTED - length 1 chars]")
  }

  @Test
  fun formatLlmRequest_truncatesExcessFunctionCallKeys() {
    val args = (1..50).associate { "k$it" to "v" }
    val request =
      LlmRequest(
        model = fakeModel,
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts = listOf(Part(functionCall = FunctionCall(name = "fn", args = args))),
            )
          ),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).contains("k32=[REDACTED - length 1 chars]")
    assertThat(trace).doesNotContain("k33=")
    assertThat(trace).contains("... (truncated)")
  }

  @Test
  fun formatLlmResponse_omitsSensitiveFieldsAndRedactsErrorMessage() {
    val response =
      LlmResponse(
        content = Content(role = Role.MODEL, parts = listOf(Part(text = "secret reply"))),
        finishReason = FinishReason.STOP,
        errorMessage = "secret error detail",
        errorCode = "SECRET_ERR_CODE",
        modelVersion = "secret-model-v1",
        usageMetadata =
          UsageMetadata(promptTokenCount = 10, candidatesTokenCount = 5, totalTokenCount = 15),
        customMetadata = mapOf("secret_custom_key" to "secret_custom_val"),
        inputTranscription = Transcription(text = "secret input speech", finished = true),
        outputTranscription = Transcription(text = "secret output speech", finished = true),
      )

    val trace = GenaiPromptTracing.format(response)

    assertThat(trace).doesNotContain("secret")
    assertThat(trace).doesNotContain("SECRET_ERR_CODE")
    assertThat(trace).contains("finishReason=STOP")
    assertThat(trace).contains("errorMessage=[REDACTED - length 19 chars]")
    assertThat(trace)
      .contains("UsageMetadata(promptTokenCount=10, candidatesTokenCount=5, totalTokenCount=15)")
    assertThat(trace).contains("customMetadataCount=1")
  }

  @Test
  fun generateContent_isColdAndLogsOncePerCollectionAtVerbose() {
    val request =
      LlmRequest(
        model = fakeModel,
        contents = listOf(Content(role = Role.USER, parts = listOf(Part(text = "secret")))),
      )
    val failure = IllegalStateException("stop after trace")
    val mockModel =
      mock<GenerativeModel> {
        on { generateContentStream(any<GenerateContentRequest>()) } doThrow failure
      }
    runBlocking {
      org.mockito.kotlin
        .whenever(mockModel.generateContent(any<GenerateContentRequest>()))
        .thenThrow(failure)
    }
    val prompt = GenaiPrompt.create(mockModel)

    for (stream in listOf(false, true)) {
      ShadowLog.clear()
      ShadowLog.setLoggable("GenaiPrompt", Log.VERBOSE)

      val flow = prompt.generateContent(request, stream = stream)
      val beforeCollect =
        ShadowLog.getLogsForTag("GenaiPrompt").filter { it.msg.startsWith("request:") }
      assertThat(beforeCollect).isEmpty()

      val firstResult = runBlocking { runCatching { flow.collect {} } }
      assertThat(firstResult.exceptionOrNull()).isSameInstanceAs(failure)
      val afterFirst =
        ShadowLog.getLogsForTag("GenaiPrompt").filter { it.msg.startsWith("request:") }
      assertThat(afterFirst).hasSize(1)
      assertThat(afterFirst[0].msg).contains("stream: $stream")
      assertThat(afterFirst[0].msg).doesNotContain("secret")

      val secondResult = runBlocking { runCatching { flow.collect {} } }
      assertThat(secondResult.exceptionOrNull()).isSameInstanceAs(failure)
      val afterSecond =
        ShadowLog.getLogsForTag("GenaiPrompt").filter { it.msg.startsWith("request:") }
      assertThat(afterSecond).hasSize(2)
    }
  }

  @Test
  fun generateContent_atDefaultInfoLevel_emitsNoRequestTraceEvenWhenCollected() {
    val request =
      LlmRequest(
        model = fakeModel,
        contents = listOf(Content(role = Role.USER, parts = listOf(Part(text = "secret")))),
      )
    val failure = IllegalStateException("stop")
    val mockModel =
      mock<GenerativeModel> {
        on { generateContentStream(any<GenerateContentRequest>()) } doReturn emptyFlow()
      }
    runBlocking {
      org.mockito.kotlin
        .whenever(mockModel.generateContent(any<GenerateContentRequest>()))
        .thenThrow(failure)
    }
    val prompt = GenaiPrompt.create(mockModel)

    for (stream in listOf(false, true)) {
      ShadowLog.clear()
      runBlocking { runCatching { prompt.generateContent(request, stream = stream).collect {} } }
      val traceLogs =
        ShadowLog.getLogsForTag("GenaiPrompt").count { it.msg.startsWith("request:") }
      assertThat(traceLogs).isEqualTo(0)
    }
  }

  @Test
  fun formatLlmRequest_sanitizesIdentifiersMimeTypesConfigAndBoundaries() {
    val hostile = "bad\nhttps://secret.example/x"
    val len64 = "a".repeat(64)
    val len65 = "b".repeat(65)
    val declarations =
      listOf(FunctionDeclaration(name = hostile, description = "secret")) +
        (1..65).map { i -> FunctionDeclaration(name = "tool_$i", description = "secret desc $i") }
    val request =
      LlmRequest(
        model = fakeModel,
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(inlineData = Blob(mimeType = hostile, data = byteArrayOf(1))),
                  Part(fileData = FileData(mimeType = hostile, fileUri = "gs://a/b")),
                  Part(
                    functionCall =
                      FunctionCall(
                        name = hostile,
                        args =
                          mapOf(
                            len64 to "v",
                            len65 to "v",
                            "nullBlob" to FunctionResponseBlob(mimeType = "image/png", data = null),
                          ),
                        partialArgs = listOf(PartialArg(jsonPath = "$.x")),
                        willContinue = true,
                      )
                  ),
                  Part(
                    functionResponse =
                      FunctionResponse(
                        name = hostile,
                        parts =
                          listOf(
                            FunctionResponsePart(
                              inlineData = FunctionResponseBlob(mimeType = hostile),
                              fileData = FunctionResponseFileData(mimeType = hostile),
                            )
                          ),
                      )
                  ),
                ),
            )
          ),
        config =
          GenerateContentConfig(
            responseMimeType = hostile,
            tools = listOf(Tool(functionDeclarations = declarations)),
            cachedContent = "cachedContents/secret-cache-id",
            stopSequences = listOf("SECRET_STOP"),
            responseSchema = Schema(type = Type.OBJECT, description = "secret schema desc"),
          ),
      )

    val trace = GenaiPromptTracing.format(request)

    assertThat(trace).doesNotContain("secret")
    assertThat(trace).doesNotContain("SECRET_STOP")
    assertThat(trace).doesNotContain("bad\n")
    assertThat(trace).contains("cachedContent=[REDACTED - length 30 chars]")
    assertThat(trace).contains("stopSequencesCount=1")
    assertThat(trace).contains("responseSchema=[present]")
    assertThat(trace).contains("functionDeclarations=[[REDACTED], tool_1,")
    assertThat(trace).contains("tool_63")
    assertThat(trace).doesNotContain("tool_64")
    assertThat(trace).contains("... (truncated)")
    assertThat(trace).contains("$len64=[REDACTED - length 1 chars]")
    assertThat(trace).doesNotContain(len65)
    assertThat(trace).contains("nullBlob=[REDACTED - bytes=null]")
    assertThat(trace).contains("partialArgsCount=1")
    assertThat(trace).contains("willContinue=true")
  }

  @Test
  fun formatGenerateContentRequestAndResponse_sanitizeAndBoundToolNames() {
    val hostile = "bad\nname https://secret/x"
    val mlKitTools =
      (1..65).map { i -> MlKitFunctionDeclaration(name = "t_$i", description = "d") } +
        MlKitFunctionDeclaration(name = hostile, description = "d")
    val genReq =
      GenerateContentRequest.Builder(TextPart("hi"))
        .setTools(listOf(MlKitFunctionDeclaration(name = hostile, description = "d")) + mlKitTools)
        .build()

    val reqTrace = GenaiPromptTracing.format(genReq)
    assertThat(reqTrace).doesNotContain("secret")
    assertThat(reqTrace).doesNotContain("bad\n")
    assertThat(reqTrace).contains("tools: [[REDACTED], t_1,")
    assertThat(reqTrace).contains("t_63, ... (truncated)]")
    assertThat(reqTrace).doesNotContain("t_64")

    val calls =
      listOf(MlKitFunctionCall(name = hostile, arguments = emptyMap(), id = "1")) +
        (1..65).map { i -> MlKitFunctionCall(name = "c_$i", arguments = emptyMap(), id = "$i") }
    val candidate =
      mock<MlKitCandidate> {
        on { text } doReturn "secret candidate"
        on { functionCalls } doReturn calls
        on { finishReason } doReturn 1
      }
    val genResp =
      mock<GenerateContentResponse> {
        on { candidates } doReturn listOf(candidate)
        on { thoughtProcess } doReturn emptyList()
      }

    val respTrace = GenaiPromptTracing.format(genResp)
    assertThat(respTrace).doesNotContain("secret")
    assertThat(respTrace).doesNotContain("bad\n")
    assertThat(respTrace).contains("text: [REDACTED - length 16 chars]")
    assertThat(respTrace).contains("functionCalls: [[REDACTED], c_1,")
    assertThat(respTrace).contains("c_63, ... (truncated)]")
    assertThat(respTrace).doesNotContain("c_64")
    assertThat(respTrace).contains("finishReason: 1")
  }

  @Test
  fun formatLlmResponse_includesAllowlistedLifecycleFields() {
    val response =
      LlmResponse(
        partial = true,
        interrupted = true,
        turnComplete = false,
        turnCompleteReason = TurnCompleteReason.NEED_MORE_INPUT,
        interactionStatus = InteractionStatus.IN_PROGRESS,
      )

    val trace = GenaiPromptTracing.format(response)

    assertThat(trace).contains("partial=true")
    assertThat(trace).contains("interrupted=true")
    assertThat(trace).contains("turnComplete=false")
    assertThat(trace).contains("turnCompleteReason=NEED_MORE_INPUT")
    assertThat(trace).contains("interactionStatus=IN_PROGRESS")
  }
}
