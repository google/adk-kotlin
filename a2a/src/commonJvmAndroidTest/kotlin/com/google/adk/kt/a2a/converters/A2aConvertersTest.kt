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
package com.google.adk.kt.a2a.converters

import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.DisallowedFileUriException
import com.google.adk.kt.models.FileUriPolicy
import com.google.adk.kt.models.FileUriPolicy.DisallowedAction
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyAgent
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.testing.userMessage
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.ExecutableCode
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.Language
import com.google.adk.kt.types.Outcome
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.PartMediaResolution
import com.google.adk.kt.types.PartMediaResolutionLevel
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolResponse
import com.google.adk.kt.types.ToolType
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.types.VideoMetadata
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.util.Base64
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import org.a2aproject.sdk.client.ClientEvent
import org.a2aproject.sdk.client.MessageEvent
import org.a2aproject.sdk.client.TaskEvent
import org.a2aproject.sdk.client.TaskUpdateEvent
import org.a2aproject.sdk.spec.Artifact
import org.a2aproject.sdk.spec.DataPart
import org.a2aproject.sdk.spec.FilePart
import org.a2aproject.sdk.spec.FileWithBytes
import org.a2aproject.sdk.spec.FileWithUri
import org.a2aproject.sdk.spec.Message
import org.a2aproject.sdk.spec.Part as A2APart
import org.a2aproject.sdk.spec.Task
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent
import org.a2aproject.sdk.spec.TaskState
import org.a2aproject.sdk.spec.TaskStatus
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent
import org.a2aproject.sdk.spec.TextPart
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class A2aConvertersTest {

  private val testAgent = DummyAgent(name = "test_agent")

  private val invocationContext =
    InvocationContext(
      invocationId = "invocation-1",
      agent = testAgent,
      branch = "main",
      session = testSession(),
      runConfig = null,
    )

  @Test
  fun toAdk_withTextPart_returnsAdkTextPart() {
    val textPart = TextPart("Hello")
    val result = textPart.toAdk()
    assertThat(result.text).isEqualTo("Hello")
  }

  @Test
  fun toA2A_withTextPart_returnsTextPart() {
    val part = Part(text = "Hello")
    val result = part.toA2A()
    assertThat((result as TextPart).text).isEqualTo("Hello")
    assertThat(result.metadata).isNull()
  }

  @Test
  fun toA2A_withThoughtTextPart_marksTextPartThought() {
    val part = Part(text = "Hello", thought = true)

    val result = part.toA2A() as TextPart

    assertThat(result.text).isEqualTo("Hello")
    assertThat(result.metadata).isEqualTo(mapOf(MetadataKeys.THOUGHT to true))
  }

  @Test
  fun toAdk_withThoughtTextPart_returnsThoughtPart() {
    val textPart = TextPart("Thinking...", mapOf(MetadataKeys.THOUGHT to true))

    val result = textPart.toAdk()

    assertThat(result).isEqualTo(Part(text = "Thinking...", thought = true))
  }

  @Test
  fun toAdk_withFilePartUri_returnsAdkFilePart() {
    val filePart = FilePart(FileWithUri("text/plain", "file.txt", "http://file.txt"))
    val result = filePart.toAdk()
    val fileData = result.fileData
    assertThat(fileData).isNotNull()
    assertThat(fileData!!.mimeType).isEqualTo("text/plain")
    assertThat(fileData.fileUri).isEqualTo("http://file.txt")
    assertThat(fileData.displayName).isEqualTo("file.txt")
  }

  @Test
  fun toA2A_withFileDataPart_returnsFilePartWithUriAndName() {
    val part =
      Part(
        fileData =
          FileData(mimeType = "text/plain", displayName = "file.txt", fileUri = "http://file.txt")
      )
    val result = part.toA2A()
    assertThat((result as FilePart).file.mimeType()).isEqualTo("text/plain")
    assertThat((result.file as FileWithUri).uri()).isEqualTo("http://file.txt")
    assertThat(result.file.name()).isEqualTo("file.txt")
    assertThat(result.metadata).isNull()
  }

  @Test
  fun toAdk_withFilePartBytes_returnsAdkBlobPart() {
    val bytes = "file content".toByteArray()
    val encoded = Base64.getEncoder().encodeToString(bytes)
    val filePart = FilePart(FileWithBytes("text/plain", "file.txt", encoded))
    val result = filePart.toAdk()
    val blob = result.inlineData
    assertThat(blob).isNotNull()
    assertThat(blob!!.mimeType).isEqualTo("text/plain")
    assertThat(blob.displayName).isEqualTo("file.txt")
    assertThat(blob.data).isNotNull()
    assertThat(String(blob.data!!)).isEqualTo("file content")
  }

  @Test
  fun toA2A_withInlineDataPart_returnsFilePartWithBytes() {
    val bytes = "content".toByteArray()
    val part =
      Part(inlineData = Blob(mimeType = "text/plain", displayName = "file.txt", data = bytes))
    val result = part.toA2A()
    assertThat((result as FilePart).file.mimeType()).isEqualTo("text/plain")
    assertThat(result.file.name()).isEqualTo("file.txt")
    assertThat((result.file as FileWithBytes).bytes())
      .isEqualTo(Base64.getEncoder().encodeToString(bytes))
    assertThat(result.metadata).isNull()
  }

  @Test
  fun toAdk_withFilePartEmptyName_leavesDisplayNameUnset() {
    val encoded = Base64.getEncoder().encodeToString("content".toByteArray())

    val uriResult = FilePart(FileWithUri("text/plain", "", "gs://bucket/file.txt")).toAdk()
    val bytesResult = FilePart(FileWithBytes("text/plain", "", encoded)).toAdk()

    assertThat(uriResult.fileData?.displayName).isNull()
    assertThat(bytesResult.inlineData?.displayName).isNull()
  }

  @Test
  fun toAdk_withFilePartUriNullName_leavesDisplayNameUnset() {
    // The SDK builds a nameless URI file with a null name, which Kotlin cannot pass directly.
    val file =
      FileWithUri::class
        .java
        .getDeclaredConstructor(String::class.java, String::class.java, String::class.java)
        .newInstance("text/plain", null, "gs://bucket/file.txt")

    val result = FilePart(file).toAdk()

    assertThat(result.fileData?.fileUri).isEqualTo("gs://bucket/file.txt")
    assertThat(result.fileData?.displayName).isNull()
  }

  @Test
  fun toA2A_withInlineDataVideoMetadata_putsVideoMetadataInMetadata() {
    val part =
      Part(
        inlineData = Blob(mimeType = "video/mp4", data = "video".toByteArray()),
        videoMetadata = VideoMetadata(fps = 30.0),
      )

    val result = part.toA2A() as FilePart

    assertThat(result.metadata)
      .isEqualTo(mapOf(MetadataKeys.VIDEO_METADATA to mapOf("fps" to 30.0)))
  }

  @Test
  fun toA2A_withFileDataMediaResolution_putsMediaResolutionInMetadata() {
    val part =
      Part(
        fileData = FileData(mimeType = "image/png", fileUri = "gs://bucket/image.png"),
        mediaResolution =
          PartMediaResolution(
            level = PartMediaResolutionLevel.MEDIA_RESOLUTION_HIGH,
            numTokens = 64,
          ),
      )

    val result = part.toA2A() as FilePart

    assertThat(result.metadata)
      .isEqualTo(
        mapOf(
          MetadataKeys.MEDIA_RESOLUTION to
            mapOf("level" to "MEDIA_RESOLUTION_HIGH", "numTokens" to 64L)
        )
      )
  }

  @Test
  fun toAdk_withFilePartMediaControlMetadata_setsVideoMetadataAndMediaResolution() {
    val encoded = Base64.getEncoder().encodeToString("video".toByteArray())
    val metadata =
      mapOf(
        MetadataKeys.VIDEO_METADATA to mapOf("fps" to 30.0, "startOffset" to "1.5s"),
        MetadataKeys.MEDIA_RESOLUTION to
          mapOf("level" to "media_resolution_high", "numTokens" to 64.0),
      )

    val result = FilePart(FileWithBytes("video/mp4", "clip.mp4", encoded), metadata).toAdk()

    assertThat(result.videoMetadata).isEqualTo(VideoMetadata(startOffset = 1.5.seconds, fps = 30.0))
    assertThat(result.mediaResolution)
      .isEqualTo(
        PartMediaResolution(level = PartMediaResolutionLevel.MEDIA_RESOLUTION_HIGH, numTokens = 64)
      )
  }

  @Test
  fun toAdk_withFilePartMalformedVideoMetadata_keepsFileWithoutVideoMetadata() {
    val metadata = mapOf(MetadataKeys.VIDEO_METADATA to mapOf("startOffset" to "not a duration"))
    val filePart = FilePart(FileWithUri("video/mp4", "clip.mp4", "gs://bucket/clip.mp4"), metadata)

    val result = filePart.toAdk()

    assertThat(result.fileData?.fileUri).isEqualTo("gs://bucket/clip.mp4")
    assertThat(result.videoMetadata).isNull()
  }

  @Test
  fun toAdk_withFilePartUnknownMediaResolutionLevel_leavesLevelUnset() {
    fun convert(resolution: Map<String, Any>) =
      FilePart(
          FileWithUri("image/png", "image.png", "gs://bucket/image.png"),
          mapOf(MetadataKeys.MEDIA_RESOLUTION to resolution),
        )
        .toAdk()

    val withTokens =
      convert(mapOf("level" to "MEDIA_RESOLUTION_FROM_THE_FUTURE", "numTokens" to 64.0))
    val levelOnly = convert(mapOf("level" to "MEDIA_RESOLUTION_FROM_THE_FUTURE"))

    assertThat(withTokens.mediaResolution).isEqualTo(PartMediaResolution(numTokens = 64))
    assertThat(levelOnly.mediaResolution).isNull()
  }

  @Test
  fun toAdk_withFilePartSnakeCaseNumTokens_setsNumTokens() {
    val metadata = mapOf(MetadataKeys.MEDIA_RESOLUTION to mapOf("num_tokens" to 64.0))
    val filePart =
      FilePart(FileWithUri("image/png", "image.png", "gs://bucket/image.png"), metadata)

    val result = filePart.toAdk()

    assertThat(result.mediaResolution).isEqualTo(PartMediaResolution(numTokens = 64))
  }

  @Test
  fun toAdk_withFilePartFractionalNumTokens_leavesNumTokensUnset() {
    val resolution = mapOf("level" to "MEDIA_RESOLUTION_HIGH", "numTokens" to 64.5)
    val metadata = mapOf(MetadataKeys.MEDIA_RESOLUTION to resolution)
    val filePart =
      FilePart(FileWithUri("image/png", "image.png", "gs://bucket/image.png"), metadata)

    val result = filePart.toAdk()

    assertThat(result.mediaResolution)
      .isEqualTo(PartMediaResolution(level = PartMediaResolutionLevel.MEDIA_RESOLUTION_HIGH))
  }

  @Test
  fun toAdk_withDataPartFunctionCall_returnsAdkFunctionCallPart() {
    val data = mapOf("name" to "func", "id" to "1", "args" to mapOf<String, Any>())
    val metadata = mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL)
    val dataPart = DataPart(data, metadata)
    val result = dataPart.toAdk()
    val functionCall = result.functionCall
    assertThat(functionCall).isNotNull()
    assertThat(functionCall!!.name).isEqualTo("func")
    assertThat(functionCall.id).isEqualTo("1")
    assertThat(functionCall.args).isEqualTo(mapOf<String, Any>())
  }

  @Test
  fun toA2A_withFunctionCallPart_returnsDataPart() {
    val part = Part(functionCall = FunctionCall(name = "func", id = "1", args = mapOf()))
    val result = part.toA2A()
    val dataPart = result as DataPart
    val data = dataPart.data as Map<*, *>
    assertThat(data["name"]).isEqualTo("func")
    assertThat(data["id"]).isEqualTo("1")
    assertThat(dataPart.metadata?.get(MetadataKeys.TYPE)).isEqualTo(TYPE_FUNCTION_CALL)
  }

  @Test
  fun toA2A_withPartialFunctionCallPart_marksDataPartPartial() {
    val part = Part(functionCall = FunctionCall(name = "func", id = "1", args = mapOf()))

    val result = part.toA2A(isPartial = true) as DataPart

    assertThat(result.metadata)
      .isEqualTo(mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.PARTIAL to true))
  }

  @Test
  fun toA2A_withFunctionCallThoughtSignature_putsSignatureInMetadata() {
    val signature = "gemini3_signature_bytes".encodeToByteArray()
    val part =
      Part(
        functionCall = FunctionCall(name = "my_tool", id = "fc_1", args = mapOf()),
        thoughtSignature = signature,
      )

    val result = part.toA2A() as DataPart

    assertThat(result.metadata)
      .isEqualTo(
        mapOf(
          MetadataKeys.TYPE to TYPE_FUNCTION_CALL,
          MetadataKeys.THOUGHT_SIGNATURE to Base64.getEncoder().encodeToString(signature),
        )
      )
  }

  @Test
  fun toAdk_withTypedDataPartThoughtSignature_restoresSignature() {
    val signature = "restored_signature".encodeToByteArray()
    val dataByType =
      mapOf(
        TYPE_FUNCTION_CALL to mapOf("name" to "my_tool", "args" to mapOf<String, Any>()),
        TYPE_FUNCTION_RESPONSE to mapOf("name" to "my_tool", "response" to mapOf<String, Any>()),
        TYPE_EXECUTABLE_CODE to mapOf("code" to "print(1)"),
        TYPE_CODE_EXECUTION_RESULT to mapOf("output" to "1"),
        TYPE_TOOL_CALL to mapOf("id" to "t1"),
        TYPE_TOOL_RESPONSE to mapOf("id" to "t1"),
      )

    for ((type, data) in dataByType) {
      val metadata =
        mapOf(
          MetadataKeys.TYPE to type,
          MetadataKeys.THOUGHT_SIGNATURE to Base64.getEncoder().encodeToString(signature),
        )

      val result = DataPart(data, metadata).toAdk()

      assertWithMessage(type).that(result.thoughtSignature).isEqualTo(signature)
    }
  }

  @Test
  fun toAdk_withUntypedDataPartThoughtSignature_ignoresSignature() {
    val signature = Base64.getEncoder().encodeToString("signature".encodeToByteArray())
    val dataPart =
      DataPart(mapOf("key" to "value"), mapOf(MetadataKeys.THOUGHT_SIGNATURE to signature))

    val result = dataPart.toAdk()

    assertThat(result.inlineData).isNotNull()
    assertThat(result.thoughtSignature).isNull()
  }

  @Test
  fun toAdk_withDataPartInvalidBase64ThoughtSignature_dropsOnlySignature() {
    val dataPart =
      DataPart(
        mapOf("name" to "my_tool", "id" to "fc_1", "args" to mapOf<String, Any>()),
        mapOf(
          MetadataKeys.TYPE to TYPE_FUNCTION_CALL,
          MetadataKeys.THOUGHT_SIGNATURE to "not_valid_base64!!!",
        ),
      )

    val result = dataPart.toAdk()

    assertThat(result)
      .isEqualTo(Part(functionCall = FunctionCall(name = "my_tool", id = "fc_1", args = mapOf())))
  }

  @Test
  fun toAdk_withDataPartFunctionResponse_returnsAdkFunctionResponsePart() {
    val data = mapOf("name" to "func", "id" to "1", "response" to mapOf<String, Any>())
    val metadata = mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_RESPONSE)
    val dataPart = DataPart(data, metadata)
    val result = dataPart.toAdk()
    val functionResponse = result.functionResponse
    assertThat(functionResponse).isNotNull()
    assertThat(functionResponse!!.name).isEqualTo("func")
    assertThat(functionResponse.id).isEqualTo("1")
    assertThat(functionResponse.response).isEqualTo(mapOf<String, Any>())
  }

  @Test
  fun toA2A_withFunctionResponsePart_returnsDataPart() {
    val part =
      Part(functionResponse = FunctionResponse(name = "func", id = "1", response = mapOf()))
    val result = part.toA2A()
    val dataPart = result as DataPart
    val data = dataPart.data as Map<*, *>
    assertThat(data["name"]).isEqualTo("func")
    assertThat(data["id"]).isEqualTo("1")
    assertThat(dataPart.metadata?.get(MetadataKeys.TYPE)).isEqualTo(TYPE_FUNCTION_RESPONSE)
  }

  @Test
  fun functionResponseWithMedia_roundTripsThroughDataPart() {
    val part =
      Part(
        functionResponse =
          FunctionResponse(
            name = "render_chart",
            id = "1",
            parts =
              listOf(
                FunctionResponsePart(
                  inlineData =
                    FunctionResponseBlob(
                      mimeType = "image/png",
                      displayName = "chart.png",
                      data = byteArrayOf(1, 2, 3),
                    )
                ),
                FunctionResponsePart(
                  fileData =
                    FunctionResponseFileData(
                      mimeType = "application/pdf",
                      fileUri = "gs://bucket/report.pdf",
                    )
                ),
              ),
          )
      )

    val dataPart = part.toA2A() as DataPart

    assertThat((dataPart.data as Map<*, *>)["parts"])
      .isEqualTo(
        listOf(
          mapOf(
            "inlineData" to
              mapOf("mimeType" to "image/png", "displayName" to "chart.png", "data" to "AQID")
          ),
          mapOf(
            "fileData" to
              mapOf("mimeType" to "application/pdf", "fileUri" to "gs://bucket/report.pdf")
          ),
        )
      )
    assertThat(dataPart.toAdk()).isEqualTo(part)
  }

  @Test
  fun toAdk_withDataPartExecutableCode_returnsAdkExecutableCodePart() {
    val data = mapOf("code" to "print('hi')", "language" to "PYTHON")
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_EXECUTABLE_CODE))

    val result = dataPart.toAdk()

    assertThat(result.executableCode)
      .isEqualTo(ExecutableCode(code = "print('hi')", language = Language.PYTHON))
  }

  @Test
  fun toA2A_withExecutableCodePart_returnsDataPart() {
    val part =
      Part(executableCode = ExecutableCode(code = "print('hi')", language = Language.PYTHON))

    val result = part.toA2A() as DataPart

    assertThat(result.data).isEqualTo(mapOf("code" to "print('hi')", "language" to "PYTHON"))
    assertThat(result.metadata).isEqualTo(mapOf(MetadataKeys.TYPE to TYPE_EXECUTABLE_CODE))
  }

  @Test
  fun toAdk_withDataPartCodeExecutionResult_returnsAdkCodeExecutionResultPart() {
    val data = mapOf("outcome" to "OUTCOME_OK", "output" to "hi")
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_CODE_EXECUTION_RESULT))

    val result = dataPart.toAdk()

    assertThat(result.codeExecutionResult)
      .isEqualTo(CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "hi"))
  }

  @Test
  fun toAdk_withDataPartExecutableCodeInLowercaseLanguage_returnsKnownLanguage() {
    val data = mapOf("code" to "print('hi')", "language" to "python")
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_EXECUTABLE_CODE))

    val result = dataPart.toAdk()

    assertThat(result.executableCode)
      .isEqualTo(ExecutableCode(code = "print('hi')", language = Language.PYTHON))
  }

  @Test
  fun toAdk_withDataPartExecutableCodeWithNonStringLanguage_returnsUnspecifiedLanguage() {
    val data = mapOf("code" to "print('hi')", "language" to 1)
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_EXECUTABLE_CODE))

    val result = dataPart.toAdk()

    assertThat(result.executableCode)
      .isEqualTo(ExecutableCode(code = "print('hi')", language = Language.LANGUAGE_UNSPECIFIED))
  }

  @Test
  fun toAdk_withDataPartCodeExecutionResultWithUnknownOutcome_returnsUnspecifiedOutcome() {
    val data = mapOf("outcome" to "OUTCOME_NOT_YET_DEFINED", "output" to "hi")
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_CODE_EXECUTION_RESULT))

    val result = dataPart.toAdk()

    assertThat(result.codeExecutionResult)
      .isEqualTo(CodeExecutionResult(outcome = Outcome.OUTCOME_UNSPECIFIED, output = "hi"))
  }

  @Test
  fun toA2A_withCodeExecutionResultPart_returnsDataPart() {
    val part =
      Part(codeExecutionResult = CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "hi"))

    val result = part.toA2A() as DataPart

    assertThat(result.data).isEqualTo(mapOf("outcome" to "OUTCOME_OK", "output" to "hi"))
    assertThat(result.metadata).isEqualTo(mapOf(MetadataKeys.TYPE to TYPE_CODE_EXECUTION_RESULT))
  }

  @Test
  fun toA2A_withToolCallPart_returnsDataPart() {
    val part =
      Part(
        toolCall =
          ToolCall(id = "t1", toolType = ToolType.URL_CONTEXT, args = mapOf("urls" to listOf("u")))
      )

    val result = part.toA2A() as DataPart

    assertThat(result.data)
      .isEqualTo(
        mapOf("id" to "t1", "toolType" to "URL_CONTEXT", "args" to mapOf("urls" to listOf("u")))
      )
    assertThat(result.metadata).isEqualTo(mapOf(MetadataKeys.TYPE to TYPE_TOOL_CALL))
  }

  @Test
  fun toAdk_withDataPartToolCall_returnsAdkToolCallPart() {
    val data =
      mapOf("id" to "t1", "toolType" to "URL_CONTEXT", "args" to mapOf("urls" to listOf("u")))
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_TOOL_CALL))

    val result = dataPart.toAdk()

    assertThat(result.toolCall)
      .isEqualTo(
        ToolCall(id = "t1", toolType = ToolType.URL_CONTEXT, args = mapOf("urls" to listOf("u")))
      )
  }

  @Test
  fun toAdk_withDataPartToolCallInSnakeCase_returnsAdkToolCallPart() {
    val data = mapOf("id" to "t1", "tool_type" to "URL_CONTEXT")
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_TOOL_CALL))

    val result = dataPart.toAdk()

    assertThat(result.toolCall).isEqualTo(ToolCall(id = "t1", toolType = ToolType.URL_CONTEXT))
  }

  @Test
  fun toA2A_withToolResponsePart_returnsDataPart() {
    val part =
      Part(
        toolResponse =
          ToolResponse(id = "t1", toolType = ToolType.URL_CONTEXT, response = mapOf("ok" to true))
      )

    val result = part.toA2A() as DataPart

    assertThat(result.data)
      .isEqualTo(
        mapOf("id" to "t1", "toolType" to "URL_CONTEXT", "response" to mapOf("ok" to true))
      )
    assertThat(result.metadata).isEqualTo(mapOf(MetadataKeys.TYPE to TYPE_TOOL_RESPONSE))
  }

  @Test
  fun toAdk_withDataPartToolResponse_returnsAdkToolResponsePart() {
    val data = mapOf("id" to "t1", "toolType" to "URL_CONTEXT", "response" to mapOf("ok" to true))
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_TOOL_RESPONSE))

    val result = dataPart.toAdk()

    assertThat(result.toolResponse)
      .isEqualTo(
        ToolResponse(id = "t1", toolType = ToolType.URL_CONTEXT, response = mapOf("ok" to true))
      )
  }

  @Test
  fun toAdk_convertsAllSupportedParts() {
    val a2aParts =
      listOf(TextPart("text"), FilePart(FileWithUri("text/plain", "file.txt", "http://file.txt")))
    val result = a2aParts.toAdk(FileUriPolicy.allowStandardUris())
    assertThat(result.size).isEqualTo(2)
    assertThat(result[0].text).isEqualTo("text")
    assertThat(result[1].fileData).isNotNull()
  }

  @Test
  fun toAdk_fileUriPolicyDisallows_replacesWithPlaceholderKeepingMetadata() {
    // allowStandardUris admits gs/http/https; file:// is never safe, so it is not admitted and the
    // default action (PLACEHOLDER) replaces it with a text note, keeping the part's metadata.
    val filePart =
      FilePart(FileWithUri("text/plain", "secret.txt", "file:///etc/passwd"), mapOf("k" to "v"))

    val result = listOf<A2APart<*>>(filePart).toAdk(FileUriPolicy.allowStandardUris())

    assertThat(result).hasSize(1)
    assertThat(result[0].fileData).isNull()
    assertThat(result[0].text)
      .isEqualTo("[A2A file reference not loaded: name=\"secret.txt\", mime=\"text/plain\"]")
    assertThat(result[0].partMetadata).isEqualTo(mapOf("k" to "v"))
  }

  @Test
  fun toAdk_fileUriPolicyDrop_removesDisallowedPart() {
    val parts =
      listOf<A2APart<*>>(
        TextPart("keep"),
        FilePart(FileWithUri("text/plain", "secret.txt", "file:///etc/passwd")),
      )

    val result = parts.toAdk(FileUriPolicy(onDisallowed = DisallowedAction.DROP))

    assertThat(result.map { it.text }).containsExactly("keep")
  }

  @Test
  fun toAdk_fileUriPolicyReject_throws() {
    val parts =
      listOf<A2APart<*>>(FilePart(FileWithUri("text/plain", "secret.txt", "file:///etc/passwd")))

    assertFailsWith<DisallowedFileUriException> {
      parts.toAdk(FileUriPolicy(onDisallowed = DisallowedAction.REJECT))
    }
  }

  @Test
  fun toAdk_filePartWithNullUri_appliesDisallowedAction() {
    // Pins toAdkChecked's null-URI guard: treats a null URI as disallowed without throwing NPE
    // (which convertParts would otherwise swallow and drop).
    val file =
      FileWithUri::class
        .java
        .getDeclaredConstructor(String::class.java, String::class.java, String::class.java)
        .newInstance("text/plain", "file.txt", null)
    val parts = listOf<A2APart<*>>(FilePart(file))

    val result = parts.toAdk(FileUriPolicy.allowStandardUris())

    assertThat(result).hasSize(1)
    assertThat(result[0].fileData).isNull()
    assertThat(result[0].text)
      .isEqualTo("[A2A file reference not loaded: name=\"file.txt\", mime=\"text/plain\"]")
    assertFailsWith<DisallowedFileUriException> {
      parts.toAdk(FileUriPolicy(onDisallowed = DisallowedAction.REJECT))
    }
  }

  @Test
  fun toAdk_disallowedFileUri_logsSchemeWithoutEchoingUri() {
    // Pins logDisallowedFileUri logging only the scheme and action, never echoing the blocked URI.
    val filePart =
      FilePart(FileWithUri("application/pdf", "report.pdf", "gs://secret-bucket/private.pdf"))
    val (fileResult, fileRecords) =
      captureConverterLogs { listOf<A2APart<*>>(filePart).toAdk(FileUriPolicy.defaultPolicy()) }

    assertThat(fileResult).hasSize(1)
    assertThat(fileResult[0].text).doesNotContain("secret-bucket")
    assertThat(fileRecords).hasSize(1)
    assertThat(fileRecords.single().message).contains("scheme: gs")
    assertThat(fileRecords.single().message).contains("action: PLACEHOLDER")
    assertThat(fileRecords.single().message).doesNotContain("secret-bucket")
    assertThat(fileRecords.single().message).doesNotContain("private.pdf")
    assertThat(fileRecords.single().thrown).isNull()

    val functionResponsePart =
      DataPart(
        mapOf(
          "name" to "fetch",
          "response" to emptyMap<String, Any?>(),
          "parts" to
            listOf(mapOf("fileData" to mapOf("fileUri" to "gs://victim-bucket/secret.pdf"))),
        ),
        mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_RESPONSE),
      )
    val (_, fnRecords) =
      captureConverterLogs {
        listOf<A2APart<*>>(functionResponsePart).toAdk(FileUriPolicy.defaultPolicy())
      }

    assertThat(fnRecords).hasSize(1)
    assertThat(fnRecords.single().message).contains("scheme: gs")
    assertThat(fnRecords.single().message).contains("action: PLACEHOLDER")
    assertThat(fnRecords.single().message).doesNotContain("victim-bucket")
    assertThat(fnRecords.single().message).doesNotContain("secret.pdf")
    assertThat(fnRecords.single().thrown).isNull()
  }

  @Test
  fun toAdk_functionResponseFileUri_policyDropsOnlyTheDisallowedNestedPart() {
    // A remote agent can smuggle a file URI through a function_response's nested parts; the policy
    // must check those too. allowStandardUris admits gs:// but not file://.
    val data =
      mapOf(
        "name" to "fetch",
        "response" to emptyMap<String, Any?>(),
        "parts" to
          listOf(
            mapOf("fileData" to mapOf("fileUri" to "file:///etc/passwd")),
            mapOf("fileData" to mapOf("fileUri" to "gs://okbucket/allowed.pdf")),
          ),
      )
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_RESPONSE))

    val result = listOf<A2APart<*>>(dataPart).toAdk(FileUriPolicy.allowStandardUris())

    assertThat(result).hasSize(1)
    val parts = result[0].functionResponse?.parts
    assertThat(parts?.map { it.fileData?.fileUri }).containsExactly("gs://okbucket/allowed.pdf")
  }

  @Test
  fun toAdk_functionResponseFileUri_policyKeepsInlineDataSibling() {
    // Pins FunctionResponse.withPolicyCheckedFileParts keeping inlineData siblings while dropping
    // disallowed nested fileData parts.
    val data =
      mapOf(
        "name" to "fetch",
        "response" to emptyMap<String, Any?>(),
        "parts" to
          listOf(
            mapOf("fileData" to mapOf("fileUri" to "gs://victim-bucket/secret.pdf")),
            mapOf(
              "inlineData" to
                mapOf("mimeType" to "image/png", "displayName" to "chart.png", "data" to "AQID")
            ),
          ),
      )
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_RESPONSE))

    val result = listOf<A2APart<*>>(dataPart).toAdk(FileUriPolicy.defaultPolicy())

    assertThat(result).hasSize(1)
    val parts = result[0].functionResponse?.parts
    assertThat(parts)
      .containsExactly(
        FunctionResponsePart(
          inlineData =
            FunctionResponseBlob(
              mimeType = "image/png",
              displayName = "chart.png",
              data = byteArrayOf(1, 2, 3),
            )
        )
      )
  }

  @Test
  fun toAdk_functionResponseFileUri_rejectThrows() {
    val data =
      mapOf(
        "name" to "fetch",
        "response" to emptyMap<String, Any?>(),
        "parts" to listOf(mapOf("fileData" to mapOf("fileUri" to "file:///etc/passwd"))),
      )
    val dataPart = DataPart(data, mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_RESPONSE))

    assertFailsWith<DisallowedFileUriException> {
      listOf<A2APart<*>>(dataPart).toAdk(FileUriPolicy(onDisallowed = DisallowedAction.REJECT))
    }
  }

  @Test
  fun toAdk_withDataPartWithEmptyStringCoercedToEmptyMap() {
    val data = mapOf("name" to "func", "id" to "1", "args" to "")
    val metadata = mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL)
    val dataPart = DataPart(data, metadata)
    val result = dataPart.toAdk()
    val functionCall = result.functionCall
    assertThat(functionCall).isNotNull()
    assertThat(functionCall!!.args).isEqualTo(mapOf<String, Any>())
  }

  @Test
  fun toAdk_withDataPartWithNonMapCoercedToMap() {
    val data = mapOf("name" to "func", "id" to "1", "args" to 123)
    val metadata = mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL)
    val dataPart = DataPart(data, metadata)
    val result = dataPart.toAdk()
    val functionCall = result.functionCall
    assertThat(functionCall).isNotNull()
    // adkJson decodes untyped integers as Long (longOrNull before doubleOrNull).
    assertThat(functionCall!!.args).isEqualTo(mapOf("value" to 123L))
  }

  @Test
  fun toAdk_withDataPartWithJsonStringCoercedToMap() {
    val data = mapOf("name" to "func", "id" to "1", "args" to "{\"key\": \"value\"}")
    val metadata = mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL)
    val dataPart = DataPart(data, metadata)
    val result = dataPart.toAdk()
    val functionCall = result.functionCall
    assertThat(functionCall).isNotNull()
    assertThat(functionCall!!.args).isEqualTo(mapOf("key" to "value"))
  }

  @Test
  fun toAdk_withDataPartWithInvalidJsonStringCoercedToMap() {
    val data = mapOf("name" to "func", "id" to "1", "args" to "{invalid}")
    val metadata = mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL)
    val dataPart = DataPart(data, metadata)
    val result = assertWarningHidesPayload("{invalid}") { dataPart.toAdk() }
    val functionCall = result.functionCall
    assertThat(functionCall).isNotNull()
    assertThat(functionCall!!.args).isEqualTo(mapOf("value" to "{invalid}"))
  }

  @Test
  fun toAdk_withFilePartBytes_handlesInvalidBase64() {
    assertFailsWith<IllegalArgumentException> { invalidBase64Part().toAdk() }
  }

  @Test
  fun toAdk_withUnlabelledDataPart_returnsInlineJson() {
    val result = DataPart(mapOf("temperature" to 25.5)).toAdk()

    assertThat(result.inlineData?.mimeType).isEqualTo("text/plain")
    assertThat(result.inlineData?.data?.decodeToString())
      .isEqualTo("<a2a_datapart_json>{\"temperature\":25.5}</a2a_datapart_json>")
  }

  @Test
  fun toAdk_withNonObjectData_returnsInlineJson() {
    val result = DataPart(listOf("a", "b")).toAdk()

    assertThat(result.inlineData?.data?.decodeToString())
      .isEqualTo("<a2a_datapart_json>[\"a\",\"b\"]</a2a_datapart_json>")
  }

  @Test
  fun toAdk_withUnlabelledDataPartMetadata_keepsMetadataOnPart() {
    val result = DataPart(mapOf("key" to "value"), mapOf("meta" to "data")).toAdk()

    assertThat(result.inlineData?.data?.decodeToString())
      .isEqualTo("<a2a_datapart_json>{\"key\":\"value\"}</a2a_datapart_json>")
    assertThat(result.partMetadata).isEqualTo(mapOf("meta" to "data"))
  }

  @Test
  fun toA2A_withTaggedInlineJson_returnsDataPartWithMetadata() {
    val json = "<a2a_datapart_json>{\"key\":\"value\"}</a2a_datapart_json>"
    val part =
      Part(
        inlineData = Blob(mimeType = "text/plain", data = json.encodeToByteArray()),
        partMetadata = mapOf("meta" to "data"),
      )

    val result = part.toA2A() as DataPart

    assertThat(result.data).isEqualTo(mapOf("key" to "value"))
    assertThat(result.metadata).isEqualTo(mapOf("meta" to "data"))
  }

  @Test
  fun toA2A_withTaggedInlineJsonAndNullMetadataValue_dropsTheNullEntry() {
    val json = "<a2a_datapart_json>{\"key\":\"value\"}</a2a_datapart_json>"
    val part =
      Part(
        inlineData = Blob(mimeType = "text/plain", data = json.encodeToByteArray()),
        partMetadata = mapOf("meta" to "data", "dropped" to null),
      )

    val result = part.toA2A() as DataPart

    assertThat(result.metadata).isEqualTo(mapOf("meta" to "data"))
  }

  @Test
  fun toA2A_withTaggedInlineJsonWithoutMetadata_returnsDataPartWithoutMetadata() {
    val json = "<a2a_datapart_json>[\"a\",\"b\"]</a2a_datapart_json>"
    val part = Part(inlineData = Blob(mimeType = "text/plain", data = json.encodeToByteArray()))

    val result = part.toA2A() as DataPart

    assertThat(result.data).isEqualTo(listOf("a", "b"))
    assertThat(result.metadata).isNull()
  }

  @Test
  fun toA2A_withTaggedJsonScalar_returnsDataPart() {
    val data = "<a2a_datapart_json>42</a2a_datapart_json>".encodeToByteArray()

    val result = Part(inlineData = Blob(mimeType = "text/plain", data = data)).toA2A()

    assertThat((result as DataPart).data).isEqualTo(42L)
  }

  @Test
  fun toA2A_withTaggedInvalidJson_returnsFilePart() {
    val data = "<a2a_datapart_json>not json</a2a_datapart_json>".encodeToByteArray()

    val result = Part(inlineData = Blob(mimeType = "text/plain", data = data)).toA2A()

    assertThat((result as FilePart).file.mimeType()).isEqualTo("text/plain")
    assertThat((result.file as FileWithBytes).bytes())
      .isEqualTo(Base64.getEncoder().encodeToString(data))
  }

  @Test
  fun toA2A_withTaggedJsonNull_returnsFilePart() {
    val data = "<a2a_datapart_json>null</a2a_datapart_json>".encodeToByteArray()

    val result = Part(inlineData = Blob(mimeType = "text/plain", data = data)).toA2A()

    assertThat(result).isInstanceOf(FilePart::class.java)
  }

  @Test
  fun toA2A_withTaggedJsonOfOtherMimeType_returnsFilePart() {
    val data = "<a2a_datapart_json>{}</a2a_datapart_json>".encodeToByteArray()

    val result = Part(inlineData = Blob(mimeType = "application/json", data = data)).toA2A()

    assertThat(result).isInstanceOf(FilePart::class.java)
  }

  @Test
  fun toAdkThenToA2A_withUnlabelledDataPart_keepsDataAndMetadata() {
    val metadata = mapOf("meta" to "data", "mime_type" to "application/json")

    val result = DataPart(mapOf("content" to "some data"), metadata).toAdk().toA2A() as DataPart

    assertThat(result.data).isEqualTo(mapOf("content" to "some data"))
    assertThat(result.metadata).isEqualTo(metadata)
  }

  @Test
  fun messageToEvent_withUnconvertiblePart_skipsOnlyThatPart() {
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("before"), invalidBase64Part(), TextPart("after")))
        .build()

    val result = a2aMessage.toAdkEvent(invocationContext)

    assertThat(result?.content?.parts?.map { it.text }).containsExactly("before", "after").inOrder()
  }

  @Test
  fun messageToEvent_withFunctionCallPartWithNonObjectData_skipsOnlyThatPart() {
    val malformedCall = DataPart("not an object", mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL))
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("before"), malformedCall))
        .build()

    val result = a2aMessage.toAdkEvent(invocationContext)

    assertThat(result?.content?.parts?.map { it.text }).containsExactly("before")
  }

  @Test
  fun messageToEvent_withOnlyUnconvertibleParts_returnsNull() {
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(invalidBase64Part()))
        .build()

    assertThat(a2aMessage.toAdkEvent(invocationContext)).isNull()
  }

  @Test
  fun clientEventToEvent_withUnconvertiblePartInStatusUpdate_skipsOnlyThatPart() {
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("thought-1"), invalidBase64Part()))
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)

    val result = TaskUpdateEvent(task, updateEvent).toAdkEvent(invocationContext)

    assertThat(result?.content?.parts?.map { it.text }).containsExactly("thought-1")
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertiblePartsInWorkingStatusUpdate_returnsNull() {
    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(invalidBase64Part())).build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)

    assertThat(TaskUpdateEvent(task, updateEvent).toAdkEvent(invocationContext)).isNull()
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertiblePartsInFinalStatusUpdate_returnsTurnComplete() {
    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(invalidBase64Part())).build()
    val status = TaskStatus(TaskState.TASK_STATE_COMPLETED, statusMessage, null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)

    val result = TaskUpdateEvent(task, updateEvent).toAdkEvent(invocationContext)

    assertThat(result?.turnComplete).isTrue()
    assertThat(result?.partial).isFalse()
    assertThat(result?.content).isNull()
  }

  @Test
  fun clientEventToEvent_withMetadataOnUpdateAndArtifact_prefersArtifactAndFillsInMissingKeys() {
    val artifact = artifact("artifact-1", mapOf(MetadataKeys.ERROR_CODE to "SAFETY"))
    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .taskId("task-1")
        .contextId("context-1")
        .artifact(artifact)
        .lastChunk(true)
        .metadata(mapOf(MetadataKeys.ERROR_CODE to "MAX_TOKENS", MetadataKeys.USAGE to USAGE_7))
        .build()

    val result =
      TaskUpdateEvent(peerTask(TaskState.TASK_STATE_WORKING), updateEvent)
        .toAdkEvent(invocationContext)

    assertNotNull(result)
    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.usageMetadata?.totalTokenCount).isEqualTo(7)
  }

  @Test
  fun clientEventToEvent_withMetadataOnUpdateAndStatusMessage_prefersMessage() {
    val event =
      statusUpdateWithParts(
        TaskState.TASK_STATE_COMPLETED,
        TextPart("Blocked"),
        messageMetadata = mapOf(MetadataKeys.ERROR_CODE to "SAFETY"),
        updateMetadata =
          mapOf(MetadataKeys.ERROR_CODE to "MAX_TOKENS", MetadataKeys.USAGE to USAGE_7),
      )

    val result = event.toAdkEvent(invocationContext)

    assertNotNull(result)
    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.usageMetadata?.totalTokenCount).isEqualTo(7)
  }

  @Test
  fun clientEventToEvent_withNullKeyOnStatusMessage_keepsUpdatesKey() {
    val event =
      statusUpdateWithParts(
        TaskState.TASK_STATE_COMPLETED,
        TextPart("Blocked"),
        messageMetadata = metadataWithNull(MetadataKeys.ERROR_CODE),
        updateMetadata = mapOf(MetadataKeys.ERROR_CODE to "SAFETY"),
      )

    assertThat(event.toAdkEvent(invocationContext)?.errorCode).isEqualTo("SAFETY")
  }

  @Test
  fun clientEventToEvent_withMetadataOnFailedStatusMessage_readsIt() {
    val event =
      statusUpdateWithParts(
        TaskState.TASK_STATE_FAILED,
        TextPart("Blocked"),
        messageMetadata = mapOf(MetadataKeys.ERROR_CODE to "SAFETY"),
        updateMetadata = INVOCATION_METADATA,
      )

    val result = event.toAdkEvent(invocationContext)

    assertNotNull(result)
    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.errorMessage).isEqualTo("Blocked")
  }

  @Test
  fun clientEventToEvent_withMetadataOnStatusMessageOfWorkingUpdate_readsIt() {
    val event =
      statusUpdateWithParts(
        TaskState.TASK_STATE_WORKING,
        TextPart("Searching"),
        messageMetadata = mapOf(MetadataKeys.USAGE to USAGE_7),
        updateMetadata = INVOCATION_METADATA,
      )

    val result = event.toAdkEvent(invocationContext)

    assertNotNull(result)
    assertThat(result.turnComplete).isFalse()
    assertThat(result.usageMetadata?.totalTokenCount).isEqualTo(7)
  }

  @Test
  fun taskToEvent_withMetadataOnArtifactAndStatusMessage_readsOnlyArtifact() {
    val task =
      Task.builder(
          taskWithStatusParts(
            TaskState.TASK_STATE_COMPLETED,
            TextPart("Done"),
            messageMetadata =
              mapOf(MetadataKeys.ERROR_CODE to "MAX_TOKENS", MetadataKeys.USAGE to USAGE_7),
          )
        )
        .artifacts(listOf(artifact("artifact-1", mapOf(MetadataKeys.ERROR_CODE to "SAFETY"))))
        .metadata(INVOCATION_METADATA)
        .build()

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.usageMetadata).isNull()
  }

  @Test
  fun taskToEvent_withMetadataOnTwoArtifacts_takesFirstThatSetsAField() {
    val task =
      peerTask(
        TaskState.TASK_STATE_COMPLETED,
        artifacts =
          listOf(
            artifact("artifact-1", INVOCATION_METADATA),
            artifact("artifact-2", mapOf(MetadataKeys.ERROR_CODE to "SAFETY")),
            artifact(
              "artifact-3",
              mapOf(MetadataKeys.ERROR_CODE to "MAX_TOKENS", MetadataKeys.USAGE to USAGE_7),
            ),
          ),
      )

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.usageMetadata).isNull()
  }

  @Test
  fun taskToEvent_withStructUsageOnFirstArtifact_skipsLaterArtifacts() {
    // A2A metadata is a protobuf Struct, whose numbers arrive as doubles.
    val task = taskWithFirstArtifact(MetadataKeys.USAGE to mapOf("totalTokenCount" to 7.0))

    assertThat(task.toAdkEvent(invocationContext).errorCode).isNull()
  }

  @Test
  fun taskToEvent_withGroundingOnFirstArtifact_readsIt() {
    val grounding = mapOf("webSearchQueries" to listOf("weather"))
    val result =
      taskWithFirstArtifact(MetadataKeys.GROUNDING to grounding).toAdkEvent(invocationContext)

    assertThat(result.groundingMetadata?.webSearchQueries).containsExactly("weather")
    assertThat(result.errorCode).isNull()
  }

  @Test
  fun taskToEvent_withCustomMetadataJsonOnFirstArtifact_skipsLaterArtifacts() {
    val task = taskWithFirstArtifact(MetadataKeys.CUSTOM to "{\"topic\":\"weather\"}")

    assertThat(task.toAdkEvent(invocationContext).errorCode).isNull()
  }

  @Test
  fun taskToEvent_withCitationOnFirstArtifact_skipsLaterArtifacts() {
    val task =
      taskWithFirstArtifact(MetadataKeys.CITATION to mapOf("citations" to emptyList<Any>()))

    assertThat(task.toAdkEvent(invocationContext).errorCode).isNull()
  }

  @Test
  fun taskToEvent_withEmptyErrorCodeOnFirstArtifact_skipsLaterArtifacts() {
    val task = taskWithFirstArtifact(MetadataKeys.ERROR_CODE to "")

    assertThat(task.toAdkEvent(invocationContext).errorCode).isNull()
  }

  @Test
  fun taskToEvent_withUnparseableFieldOnFirstArtifact_takesNextArtifact() {
    val task =
      peerTask(
        TaskState.TASK_STATE_COMPLETED,
        artifacts =
          listOf(
            artifact("artifact-1", mapOf(MetadataKeys.USAGE to "not json")),
            artifact("artifact-2", mapOf(MetadataKeys.ERROR_CODE to "SAFETY")),
          ),
      )

    assertThat(task.toAdkEvent(invocationContext).errorCode).isEqualTo("SAFETY")
  }

  @Test
  fun taskToEvent_withMetadataOnStatusMessageOfEmptyWorkingTask_readsIt() {
    // A working task with nothing to show still gives an event carrying its metadata.
    val task =
      Task.builder(
          taskWithStatusParts(
            TaskState.TASK_STATE_WORKING,
            invalidBase64Part(),
            messageMetadata = mapOf(MetadataKeys.USAGE to USAGE_7),
          )
        )
        .metadata(INVOCATION_METADATA)
        .build()

    assertThat(task.toAdkEvent(invocationContext).usageMetadata?.totalTokenCount).isEqualTo(7)
  }

  @Test
  fun taskToEvent_withMetadataOnFailedStatusMessage_readsErrorCode() {
    val task =
      taskWithStatusParts(
        TaskState.TASK_STATE_FAILED,
        TextPart("Blocked by safety"),
        messageMetadata = mapOf(MetadataKeys.ERROR_CODE to "SAFETY"),
      )

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.errorMessage).isEqualTo("Blocked by safety")
  }

  @Test
  fun taskToEvent_withArtifactWithoutEventFields_readsStatusMessage() {
    val task =
      Task.builder(
          taskWithStatusParts(
            TaskState.TASK_STATE_FAILED,
            TextPart("Blocked by safety"),
            messageMetadata = mapOf(MetadataKeys.ERROR_CODE to "SAFETY"),
          )
        )
        .artifacts(listOf(artifact("artifact-1", INVOCATION_METADATA)))
        .build()

    assertThat(task.toAdkEvent(invocationContext).errorCode).isEqualTo("SAFETY")
  }

  @Test
  fun taskToEvent_withMetadataOnTaskAndStatusMessage_fillsInMissingKeys() {
    val task =
      Task.builder(
          taskWithStatusParts(
            TaskState.TASK_STATE_COMPLETED,
            TextPart("Blocked"),
            messageMetadata = mapOf(MetadataKeys.ERROR_CODE to "SAFETY"),
          )
        )
        .metadata(mapOf(MetadataKeys.ERROR_CODE to "MAX_TOKENS", MetadataKeys.USAGE to USAGE_7))
        .build()

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.usageMetadata?.totalTokenCount).isEqualTo(7)
  }

  @Test
  fun taskToEvent_withUnconvertiblePartBeforeLongRunningCall_keepsLongRunningId() {
    val longRunningPart =
      DataPart(
        mapOf("name" to "lrTool", "id" to "call_lr", "args" to mapOf<String, Any>()),
        mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.IS_LONG_RUNNING to true),
      )
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(invalidBase64Part(), longRunningPart))
        .build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, statusMessage, null))
        .build()

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.longRunningToolIds).containsExactly("call_lr")
    assertThat(result.content?.parts).hasSize(1)
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertibleArtifactPart_returnsNull() {
    val artifact =
      Artifact.builder().artifactId("artifact-1").parts(listOf(invalidBase64Part())).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .build()
    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .append(true)
        .lastChunk(false)
        .contextId("context-1")
        .artifact(artifact)
        .taskId("task-1")
        .build()

    assertThat(TaskUpdateEvent(task, updateEvent).toAdkEvent(invocationContext)).isNull()
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertibleArtifactPartAndErrorCode_keepsEvent() {
    val result =
      unconvertibleArtifactUpdate(append = false, lastChunk = true, artifactErrorCode = "SAFETY")
        .toAdkEvent(invocationContext)

    assertNotNull(result)
    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.content).isNull()
    assertThat(result.partial).isFalse()
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertibleAppendedLastChunkAndErrorCode_isFinal() {
    val result =
      unconvertibleArtifactUpdate(append = true, lastChunk = true, artifactErrorCode = "SAFETY")
        .toAdkEvent(invocationContext)

    assertNotNull(result)
    assertThat(result.partial).isFalse()
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertibleMidStreamChunkAndErrorCode_isPartial() {
    val result =
      unconvertibleArtifactUpdate(append = true, lastChunk = false, artifactErrorCode = "SAFETY")
        .toAdkEvent(invocationContext)

    assertNotNull(result)
    assertThat(result.partial).isTrue()
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertibleArtifactPartAndErrorCodeOnUpdate_returnsNull() {
    // As in ADK Python, only the artifact's own error code keeps an event with no content.
    val result =
      unconvertibleArtifactUpdate(append = false, lastChunk = true, updateErrorCode = "SAFETY")
        .toAdkEvent(invocationContext)

    assertThat(result).isNull()
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertiblePartsAndErrorCodeInWorkingStatusUpdate_keepsEvent() {
    val event =
      statusUpdateWithParts(
        TaskState.TASK_STATE_WORKING,
        invalidBase64Part(),
        messageMetadata = mapOf(MetadataKeys.ERROR_CODE to "SAFETY"),
      )

    val result = event.toAdkEvent(invocationContext)

    assertNotNull(result)
    assertThat(result.errorCode).isEqualTo("SAFETY")
    assertThat(result.content).isNull()
    assertThat(result.turnComplete).isFalse()
  }

  @Test
  fun clientEventToEvent_withOnlyUnconvertiblePartsAndErrorCodeOnWorkingStatusUpdate_returnsNull() {
    // As in ADK Python, only the status message's own error code keeps an event with no content.
    val event =
      statusUpdateWithParts(
        TaskState.TASK_STATE_WORKING,
        invalidBase64Part(),
        updateMetadata = mapOf(MetadataKeys.ERROR_CODE to "SAFETY"),
      )

    assertThat(event.toAdkEvent(invocationContext)).isNull()
  }

  @Test
  fun clientEventToEvent_withMessageEvent_returnsEvent() {
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_USER)
        .parts(listOf(TextPart("Hello")))
        .build()
    val messageEvent = MessageEvent(a2aMessage)

    val result = messageEvent.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.author).isEqualTo("test_agent")
    assertThat(result.content?.parts?.get(0)?.text).isEqualTo("Hello")
  }

  @Test
  fun clientEventToEvent_withPolicy_appliesItToEveryEventKind() {
    // Pins policy forwarding through every ClientEvent branch (kills dropping `, policy` on
    // MessageEvent and TaskStatusUpdateEvent).
    val peerUri = "gs://peer-artifacts/app/peer.pdf"
    val otherUri = "gs://elsewhere/app/other.pdf"
    val allowPeer = FileUriPolicy.allowPrefixes("gs://peer-artifacts/")
    val peerFilePart = FilePart(FileWithUri("application/pdf", "peer.pdf", peerUri))
    val otherFilePart = FilePart(FileWithUri("application/pdf", "other.pdf", otherUri))
    val parts = listOf<A2APart<*>>(peerFilePart, otherFilePart)

    val message =
      Message.builder().messageId("msg-1").role(Message.Role.ROLE_AGENT).parts(parts).build()
    val artifact = Artifact.builder().artifactId("artifact-1").parts(parts).build()
    val taskWithArtifact = peerTask(TaskState.TASK_STATE_COMPLETED, artifacts = listOf(artifact))
    val taskWithStatusMessage =
      taskWithStatusParts(TaskState.TASK_STATE_COMPLETED, peerFilePart, otherFilePart)
    val statusUpdate =
      statusUpdateWithParts(TaskState.TASK_STATE_COMPLETED, peerFilePart, otherFilePart)
    val artifactUpdate =
      TaskUpdateEvent(
        peerTask(TaskState.TASK_STATE_WORKING),
        TaskArtifactUpdateEvent.builder()
          .lastChunk(true)
          .contextId("context-1")
          .artifact(artifact)
          .taskId("task-1")
          .build(),
      )

    val events: List<Pair<String, ClientEvent>> =
      listOf(
        "MessageEvent" to MessageEvent(message),
        "TaskEvent(artifact)" to TaskEvent(taskWithArtifact),
        "TaskEvent(statusMessage)" to TaskEvent(taskWithStatusMessage),
        "TaskStatusUpdateEvent" to statusUpdate,
        "TaskArtifactUpdateEvent" to artifactUpdate,
      )

    for ((label, clientEvent) in events) {
      val withDefault = assertNotNull(clientEvent.toAdkEvent(invocationContext))
      val withPolicy = assertNotNull(clientEvent.toAdkEvent(invocationContext, allowPeer))

      assertWithMessage("default fileUris, $label")
        .that(withDefault.content?.parts?.mapNotNull { it.fileData?.fileUri })
        .isEmpty()
      assertWithMessage("default placeholders, $label")
        .that(withDefault.content?.parts?.mapNotNull { it.text })
        .containsExactly(
          "[A2A file reference not loaded: name=\"peer.pdf\", mime=\"application/pdf\"]",
          "[A2A file reference not loaded: name=\"other.pdf\", mime=\"application/pdf\"]",
        )
        .inOrder()
      assertWithMessage("policy fileUris, $label")
        .that(withPolicy.content?.parts?.mapNotNull { it.fileData?.fileUri })
        .containsExactly(peerUri)
      assertWithMessage("policy placeholders, $label")
        .that(withPolicy.content?.parts?.mapNotNull { it.text })
        .containsExactly(
          "[A2A file reference not loaded: name=\"other.pdf\", mime=\"application/pdf\"]"
        )
    }
  }

  @Test
  fun messageToEvent_withOnlyUnconvertiblePartsAndErrorCode_keepsEvent() {
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(invalidBase64Part()))
        .metadata(mapOf(MetadataKeys.ERROR_CODE to "\"SAFETY\""))
        .build()

    val result = a2aMessage.toAdkEvent(invocationContext)

    // The quoted code is decoded on the way through updateEventMetadata.
    assertThat(result?.errorCode).isEqualTo("SAFETY")
    assertThat(result?.content).isNull()
  }

  @Test
  fun messageToEvent_withOnlyUnconvertiblePartsAndEmptyErrorCode_returnsNull() {
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(invalidBase64Part()))
        .metadata(mapOf(MetadataKeys.ERROR_CODE to ""))
        .build()

    assertThat(a2aMessage.toAdkEvent(invocationContext)).isNull()
  }

  @Test
  fun decodeErrorCode_readsBareAndJsonStrings() {
    assertThat(decodeErrorCode("SAFETY")).isEqualTo("SAFETY")
    assertThat(decodeErrorCode("\"SAFETY\"")).isEqualTo("SAFETY")
  }

  @Test
  fun decodeErrorCode_emptyOrNotAString_readsNone() {
    for (value in listOf(null, "", "\"\"", "null", " null ", 5.0)) {
      assertWithMessage("$value").that(decodeErrorCode(value)).isNull()
    }
  }

  @Test
  fun decodeErrorCode_notAJsonString_readsTextAsIs() {
    for (text in listOf("418", "true", "{}", "  ")) {
      assertWithMessage(text).that(decodeErrorCode(text)).isEqualTo(text)
    }
  }

  @Test
  fun decodeErrorCode_whitespaceJsonString_readsIt() {
    assertThat(decodeErrorCode("\"  \"")).isEqualTo("  ")
  }

  @Test
  fun messageToEvent_convertsMessage() {
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_USER)
        .parts(listOf(TextPart("test-message")))
        .build()

    val result = a2aMessage.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.author).isEqualTo("test_agent")
    assertThat(result.content?.role).isEqualTo("model")
    assertThat(result.content?.parts?.get(0)?.text).isEqualTo("test-message")
  }

  @Test
  fun messageToEvent_withoutTaskId_recordsContextIdAndForwardedMetadata() {
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_AGENT)
        .contextId("context-1")
        .parts(listOf(TextPart("Hi")))
        .metadata(mapOf(MetadataKeys.CUSTOM to mapOf("trace" to "t-1")))
        .build()

    val result = a2aMessage.toAdkEvent(invocationContext)

    assertThat(result!!.customMetadata)
      .containsExactly("a2a:context_id", "context-1", "adk_context_id", "context-1", "trace", "t-1")
  }

  @Test
  fun messageToEvent_withoutTaskIdButForwardedIds_keepsOnlyItsOwnIds() {
    val forwarded = mapOf("a2a:task_id" to "downstream-task", "adk_task_id" to "downstream-task")
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_AGENT)
        .contextId("context-1")
        .parts(listOf(TextPart("Hi")))
        .metadata(mapOf(MetadataKeys.CUSTOM to forwarded))
        .build()

    val result = a2aMessage.toAdkEvent(invocationContext)

    assertThat(result!!.customMetadata)
      .containsExactly("a2a:context_id", "context-1", "adk_context_id", "context-1")
  }

  @Test
  fun messageToEvent_withoutIdsButForwardedIds_recordsNoIds() {
    val forwarded =
      mapOf(
        "a2a:task_id" to "downstream-task",
        "a2a:context_id" to "downstream-context",
        "adk_task_id" to "downstream-task",
        "adk_context_id" to "downstream-context",
      )
    val a2aMessage =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("Hi")))
        .metadata(mapOf(MetadataKeys.CUSTOM to forwarded))
        .build()

    val result = a2aMessage.toAdkEvent(invocationContext)

    assertThat(result!!.customMetadata).isEmpty()
  }

  @Test
  fun taskToEvent_withArtifacts_returnsEventFromLastArtifact() {
    val a2aPart = TextPart("Artifact content")
    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(a2aPart)).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .artifacts(listOf(artifact))
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.content?.parts?.get(0)?.text).isEqualTo("Artifact content")
  }

  @Test
  fun taskToEvent_withStatusMessage_returnsEvent() {
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("Status message")))
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .artifacts(emptyList())
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.content?.parts?.get(0)?.text).isEqualTo("Status message")
  }

  @Test
  fun taskToEvent_withPendingState_marksPartsAsThoughts() {
    val artifact =
      Artifact.builder().artifactId("artifact-1").parts(listOf(TextPart("Draft"))).build()
    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(TextPart("Working"))).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null))
        .artifacts(listOf(artifact))
        .build()

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.content?.parts?.map { it.thought }).containsExactly(true, true)
  }

  @Test
  fun taskToEvent_withFailedState_setsErrorCode() {
    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(TextPart("Task failed"))).build()
    val status = TaskStatus(TaskState.TASK_STATE_FAILED, statusMessage, null)
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .artifacts(emptyList())
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.errorMessage).isEqualTo("Task failed")
  }

  @Test
  fun taskToEvent_withFailedStateAndMultipleStatusParts_keepsPartsAsContent() {
    // Only a single-part status message becomes the error text; multi-part stays as content.
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("First"), TextPart("Second")))
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_FAILED, statusMessage, null)
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .artifacts(emptyList())
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result.content?.parts?.map { it.text }).containsExactly("First", "Second").inOrder()
    assertThat(result.errorMessage).isEqualTo("A2A task failed")
  }

  @Test
  fun taskToEvent_withInputRequired_parsesLongRunningToolIds() {
    val data = mapOf("name" to "myTool", "id" to "call_123", "args" to mapOf<String, Any>())
    val metadata =
      mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.IS_LONG_RUNNING to true)
    val dataPart = DataPart(data, metadata)

    val statusData =
      mapOf("name" to "messageTools", "id" to "msg_123", "args" to mapOf<String, Any>())
    val statusMetadata =
      mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.IS_LONG_RUNNING to true)
    val statusDataPart = DataPart(statusData, statusMetadata)

    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(statusDataPart)).build()
    val status = TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, statusMessage, null)

    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(dataPart)).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .artifacts(listOf(artifact))
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.longRunningToolIds).isEqualTo(setOf("call_123", "msg_123"))
  }

  @Test
  fun taskToEvent_withAuthRequired_parsesLongRunningToolIds() {
    val data = mapOf("name" to "myTool", "id" to "call_123", "args" to mapOf<String, Any>())
    val metadata =
      mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.IS_LONG_RUNNING to true)
    val dataPart = DataPart(data, metadata)

    val statusData =
      mapOf("name" to "messageTools", "id" to "msg_123", "args" to mapOf<String, Any>())
    val statusMetadata =
      mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.IS_LONG_RUNNING to true)
    val statusDataPart = DataPart(statusData, statusMetadata)

    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(statusDataPart)).build()
    val status = TaskStatus(TaskState.TASK_STATE_AUTH_REQUIRED, statusMessage, null)

    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(dataPart)).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .artifacts(listOf(artifact))
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.longRunningToolIds).isEqualTo(setOf("call_123", "msg_123"))
    assertThat(result.turnComplete).isTrue()
  }

  @Test
  fun taskToEvent_inputRequired_replacesLastTextWithLongRunningCall() {
    val task =
      taskWithStatusParts(TaskState.TASK_STATE_INPUT_REQUIRED, TextPart("Hi."), TextPart("Color?"))

    val result = task.toAdkEvent(invocationContext)

    val parts = result.content?.parts.orEmpty()
    assertThat(parts.map { it.text }).containsExactly("Hi.", null).inOrder()
    val call = parts[1].functionCall
    assertThat(call?.name).isEqualTo("mock_function_call_for_required_user_input")
    assertThat(call?.args).containsExactly("input_required", "Color?")
    assertThat(result.longRunningToolIds).containsExactly(call?.id)
  }

  @Test
  fun taskToEvent_authRequired_replacesTextWithAuthCall() {
    val task = taskWithStatusParts(TaskState.TASK_STATE_AUTH_REQUIRED, TextPart("Sign in."))

    val result = task.toAdkEvent(invocationContext)

    val call = result.content?.parts?.single()?.functionCall
    assertThat(call?.name).isEqualTo("mock_function_call_for_required_user_auth")
    assertThat(call?.args).containsExactly("auth_required", "Sign in.")
    assertThat(result.longRunningToolIds).containsExactly(call?.id)
  }

  @Test
  fun taskToEvent_inputRequiredWithRemoteLongRunningCall_keepsText() {
    val task =
      taskWithStatusParts(
        TaskState.TASK_STATE_INPUT_REQUIRED,
        TextPart("Approve?"),
        longRunningCallPart("call_lr"),
      )

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.content?.parts?.first()?.text).isEqualTo("Approve?")
    assertThat(result.longRunningToolIds).containsExactly("call_lr")
  }

  @Test
  fun taskToEvent_inputRequiredWithoutPrompt_keepsParts() {
    val file = FilePart(FileWithUri("image/png", "a.png", "gs://bucket/a.png"))
    val task = taskWithStatusParts(TaskState.TASK_STATE_INPUT_REQUIRED, file, TextPart(""))

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.content?.parts?.map { it.functionCall }).containsExactly(null, null)
    assertThat(result.longRunningToolIds).isEmpty()
  }

  @Test
  fun taskToEvent_inputRequiredWithPromptOnlyInArtifact_replacesArtifactText() {
    val file = FilePart(FileWithUri("image/png", "a.png", "gs://bucket/a.png"))
    val task =
      Task.builder(taskWithStatusParts(TaskState.TASK_STATE_INPUT_REQUIRED, file))
        .artifacts(
          listOf(
            Artifact.builder().artifactId("artifact-1").parts(listOf(TextPart("Pick"))).build()
          )
        )
        .build()

    val result = task.toAdkEvent(invocationContext)

    val call = result.content?.parts?.first()?.functionCall
    assertThat(call?.args).containsExactly("input_required", "Pick")
  }

  @Test
  fun taskToEvent_inputRequired_skipsPlaceholderAndUsesEarlierPrompt() {
    // A disallowed file becomes a placeholder; it must not be taken as the user-input prompt, so
    // the
    // earlier real text is used instead (mirrors ADK Python's _extract_user_input_prompt).
    val file = FilePart(FileWithUri("image/png", "a.png", "gs://bucket/a.png"))
    val task = taskWithStatusParts(TaskState.TASK_STATE_INPUT_REQUIRED, TextPart("Approve?"), file)

    val result = task.toAdkEvent(invocationContext)

    val parts = result.content?.parts.orEmpty()
    val call = parts.firstNotNullOfOrNull { it.functionCall }
    assertThat(call?.name).isEqualTo("mock_function_call_for_required_user_input")
    assertThat(call?.args).containsExactly("input_required", "Approve?")
    assertThat(parts.any { it.text?.startsWith("[A2A file reference not loaded:") == true })
      .isTrue()
  }

  @Test
  fun taskToEvent_inputRequiredWithDataPrompt_usesItsData() {
    val data = mapOf("question" to "Pick one", "options" to listOf("a", "b"))
    val task = taskWithStatusParts(TaskState.TASK_STATE_INPUT_REQUIRED, DataPart(data))

    val result = task.toAdkEvent(invocationContext)

    val call = result.content?.parts?.single()?.functionCall
    assertThat(call?.args).containsExactly("input_required", data)
  }

  @Test
  fun taskToEvent_inputRequiredWithListDataPrompt_usesIt() {
    val task =
      taskWithStatusParts(TaskState.TASK_STATE_INPUT_REQUIRED, DataPart(listOf("red", "blue")))

    val result = task.toAdkEvent(invocationContext)

    val call = result.content?.parts?.single()?.functionCall
    assertThat(call?.args).containsExactly("input_required", listOf("red", "blue"))
  }

  @Test
  fun taskToEvent_inputRequiredWithFalsyDataPrompts_usesEarlierText() {
    val falsyPrompts =
      listOf(false, 0, "", listOf<Any>(), mapOf<String, Any>()).map { DataPart(it) }
    val task =
      taskWithStatusParts(
        TaskState.TASK_STATE_INPUT_REQUIRED,
        TextPart("Pick"),
        *falsyPrompts.toTypedArray(),
      )

    val result = task.toAdkEvent(invocationContext)

    val parts = result.content?.parts.orEmpty()
    assertThat(parts[0].functionCall?.args).containsExactly("input_required", "Pick")
    assertThat(parts.drop(1).mapNotNull { it.inlineData }).hasSize(5)
  }

  @Test
  fun taskToEvent_completed_keepsText() {
    val task = taskWithStatusParts(TaskState.TASK_STATE_COMPLETED, TextPart("Done."))

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.content?.parts?.single()?.text).isEqualTo("Done.")
    assertThat(result.longRunningToolIds).isEmpty()
  }

  @Test
  fun clientEventToEvent_inputRequiredStatusUpdate_replacesTextWithLongRunningCall() {
    val event = statusUpdateWithParts(TaskState.TASK_STATE_INPUT_REQUIRED, TextPart("Color?"))

    val result = event.toAdkEvent(invocationContext)

    val call = result?.content?.parts?.single()?.functionCall
    assertThat(call?.name).isEqualTo("mock_function_call_for_required_user_input")
    assertThat(result?.longRunningToolIds).containsExactly(call?.id)
    assertThat(result?.turnComplete).isTrue()
  }

  @Test
  fun clientEventToEvent_inputRequiredStatusUpdateWithRemoteLongRunningCall_keepsIt() {
    val event =
      statusUpdateWithParts(
        TaskState.TASK_STATE_INPUT_REQUIRED,
        TextPart("Approve?"),
        longRunningCallPart("call_lr"),
      )

    val result = event.toAdkEvent(invocationContext)

    assertThat(result?.content?.parts?.first()?.text).isEqualTo("Approve?")
    assertThat(result?.longRunningToolIds).containsExactly("call_lr")
  }

  @Test
  fun clientEventToEvent_workingStatusUpdateWithRemoteLongRunningCall_keepsNoIds() {
    val event = statusUpdateWithParts(TaskState.TASK_STATE_WORKING, longRunningCallPart("call_lr"))

    val result = event.toAdkEvent(invocationContext)

    assertThat(result?.content?.parts?.single()?.functionCall?.id).isEqualTo("call_lr")
    assertThat(result?.longRunningToolIds).isEmpty()
  }

  @Test
  fun taskToEvent_completedWithOutput_skipsSummarization() {
    val result =
      taskWithStatusParts(TaskState.TASK_STATE_COMPLETED, TextPart("Done."))
        .toAdkEvent(invocationContext)

    assertThat(result.actions.skipSummarization).isTrue()
  }

  @Test
  fun taskToEvent_completedWithFunctionResponse_isFinalResponse() {
    val response =
      DataPart(
        mapOf("name" to "lookup", "id" to "fr-1", "response" to mapOf("color" to "blue")),
        mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_RESPONSE),
      )
    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(response)).build()

    val result =
      peerTask(TaskState.TASK_STATE_COMPLETED, artifacts = listOf(artifact))
        .toAdkEvent(invocationContext)

    assertThat(result.actions.skipSummarization).isTrue()
    assertThat(result.isFinalResponse).isTrue()
  }

  @Test
  fun taskToEvent_canceledWithOutput_skipsSummarization() {
    val result =
      taskWithStatusParts(TaskState.TASK_STATE_CANCELED, TextPart("Stopped."))
        .toAdkEvent(invocationContext)

    assertThat(result.actions.skipSummarization).isTrue()
  }

  @Test
  fun taskToEvent_failedWithText_skipsSummarization() {
    val result =
      taskWithStatusParts(TaskState.TASK_STATE_FAILED, TextPart("Gave up."))
        .toAdkEvent(invocationContext)

    assertThat(result.errorMessage).isEqualTo("Gave up.")
    assertThat(result.actions.skipSummarization).isTrue()
  }

  @Test
  fun taskToEvent_completedWithoutOutput_keepsSkipSummarizationOff() {
    val result = peerTask(TaskState.TASK_STATE_COMPLETED).toAdkEvent(invocationContext)

    assertThat(result.actions.skipSummarization).isFalse()
  }

  @Test
  fun taskToEvent_failedWithoutOutput_keepsSkipSummarizationOff() {
    val result = peerTask(TaskState.TASK_STATE_FAILED).toAdkEvent(invocationContext)

    assertThat(result.actions.skipSummarization).isFalse()
  }

  @Test
  fun taskToEvent_rejectedWithOutput_keepsSkipSummarizationOff() {
    val result =
      taskWithStatusParts(TaskState.TASK_STATE_REJECTED, TextPart("No."))
        .toAdkEvent(invocationContext)

    assertThat(result.actions.skipSummarization).isFalse()
  }

  @Test
  fun taskToEvent_workingWithOutput_keepsSkipSummarizationOff() {
    val result =
      taskWithStatusParts(TaskState.TASK_STATE_WORKING, TextPart("Working."))
        .toAdkEvent(invocationContext)

    assertThat(result.actions.skipSummarization).isFalse()
  }

  @Test
  fun taskToEvent_inputRequiredWithOutput_keepsSkipSummarizationOff() {
    val result =
      taskWithStatusParts(TaskState.TASK_STATE_INPUT_REQUIRED, TextPart("Which color?"))
        .toAdkEvent(invocationContext)

    assertThat(result.actions.skipSummarization).isFalse()
  }

  @Test
  fun taskToEvent_withGroundingMetadata_returnsEvent() {
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("Status message")))
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)

    val groundingMetadataJson = "{\"imageSearchQueries\":[\"test-query\"]}"
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .metadata(mapOf(MetadataKeys.GROUNDING to groundingMetadataJson))
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.groundingMetadata).isNotNull()
  }

  @Test
  fun taskToEvent_withCustomMetadata_returnsEvent() {
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("Status message")))
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)

    val customMetadataMap = mapOf("test-key" to "test-value")
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .metadata(mapOf(MetadataKeys.CUSTOM to customMetadataMap))
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.customMetadata?.get("a2a:task_id")).isEqualTo("task-1")
    assertThat(result.customMetadata?.get("a2a:context_id")).isEqualTo("context-1")
    assertThat(result.customMetadata?.get("test-key")).isEqualTo("test-value")
  }

  @Test
  fun taskToEvent_customMetadataWithIds_keepsThisTasksIds() {
    // A remote agent that itself calls a remote agent forwards that call's ids in its metadata.
    val forwarded =
      mapOf(
        "a2a:task_id" to "downstream-task",
        "a2a:context_id" to "downstream-context",
        "adk_task_id" to "legacy-task",
        "adk_context_id" to "legacy-context",
      )
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .metadata(mapOf(MetadataKeys.CUSTOM to forwarded))
        .build()

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.customMetadata)
      .containsAtLeast(
        "a2a:task_id",
        "task-1",
        "a2a:context_id",
        "context-1",
        "adk_task_id",
        "task-1",
        "adk_context_id",
        "context-1",
      )
  }

  @Test
  fun taskToEvent_withEmptyErrorCode_hasNoErrorCode() {
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .metadata(mapOf(MetadataKeys.ERROR_CODE to ""))
        .build()

    assertThat(task.toAdkEvent(invocationContext).errorCode).isNull()
  }

  @Test
  fun taskToEvent_withErrorCode_returnsEvent() {
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("Status message")))
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)

    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .metadata(mapOf(MetadataKeys.ERROR_CODE to "STOP"))
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.errorCode).isEqualTo("STOP")
  }

  @Test
  fun clientEventToEvent_withTaskUpdateEventAndThought_returnsThoughtEvent() {
    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(TextPart("thought-1"))).build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()

    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val event = TaskUpdateEvent(task, updateEvent)

    val result = event.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.content?.parts?.get(0)?.text).isEqualTo("thought-1")
    assertThat(result.content?.parts?.get(0)?.thought).isEqualTo(true)
  }

  @Test
  fun clientEventToEvent_withCompletedTaskUpdateEventThoughtPart_keepsThought() {
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(
          listOf(TextPart("reasoning", mapOf(MetadataKeys.THOUGHT to true)), TextPart("answer"))
        )
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_COMPLETED, statusMessage, null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskUpdateEvent(task, TaskStatusUpdateEvent("task-1", status, "context-1", null))

    val result = event.toAdkEvent(invocationContext)

    assertThat(result?.content?.parts?.map { it.thought }).containsExactly(true, null).inOrder()
  }

  @Test
  fun clientEventToEvent_withTaskArtifactUpdateEvent_withLastChunkTrue_returnsTaskEvent() {
    val a2aPart = TextPart("Artifact content")
    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(a2aPart)).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .artifacts(listOf(artifact))
        .build()

    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .lastChunk(true)
        .contextId("context-1")
        .artifact(artifact)
        .taskId("task-id-1")
        .build()
    val event = TaskUpdateEvent(task, updateEvent)

    val result = event.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.content?.parts?.get(0)?.text).isEqualTo("Artifact content")
  }

  @Test
  fun clientEventToEvent_withTaskArtifactUpdateEvent_withLastChunkFalse_returnsHandlingPartialEvent() {
    val a2aPart = TextPart("Artifact content")
    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(a2aPart)).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .artifacts(listOf(artifact))
        .build()

    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .lastChunk(false)
        .append(false)
        .contextId("context-1")
        .artifact(artifact)
        .taskId("task-id-1")
        .build()
    val event = TaskUpdateEvent(task, updateEvent)

    val result = event.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.partial).isEqualTo(true)
  }

  @Test
  fun clientEventToEvent_withTaskArtifactUpdateEvent_lastChunkTrueNotAppend_returnsNonPartialEvent() {
    val a2aPart = TextPart("Artifact content")
    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(a2aPart)).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .artifacts(listOf(artifact))
        .build()

    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .lastChunk(true)
        .append(false)
        .contextId("context-1")
        .artifact(artifact)
        .taskId("task-id-1")
        .build()
    val event = TaskUpdateEvent(task, updateEvent)

    val result = event.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.partial).isEqualTo(false)
  }

  @Test
  fun clientEventToEvent_withFinalTaskStatusUpdateEvent_withMessage_returnsEvent() {
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("Final status message")))
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_COMPLETED, statusMessage, null)
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskUpdateEvent(task, updateEvent)

    val result = event.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.content?.parts?.get(0)?.text).isEqualTo("Final status message")
    assertThat(result.partial).isEqualTo(false)
    assertThat(result.turnComplete).isEqualTo(true)
  }

  @Test
  fun clientEventToEvent_withFailedTaskStatusUpdateEvent_returnsErrorEvent() {
    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(TextPart("Task failed"))).build()
    val status = TaskStatus(TaskState.TASK_STATE_FAILED, statusMessage, null)
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskUpdateEvent(task, updateEvent)

    val result = event.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.errorMessage).isEqualTo("Task failed")
    assertThat(result.turnComplete).isEqualTo(true)
  }

  @Test
  fun toA2aParts_validContent_returnsParts() {
    val textPart = Part(text = "hello")
    val content = Content(parts = listOf(textPart))
    val list = content.toA2aParts(false)
    assertThat(list.size).isEqualTo(1)
    assertThat((list[0] as TextPart).text).isEqualTo("hello")
  }

  @Test
  fun toA2aMessage_withUserAuthor_returnsUserRole() {
    val event = Event(author = "user", content = userMessage("hello"))
    val result = event.toA2aMessage()
    assertThat(result.role).isEqualTo(Message.Role.ROLE_USER)
  }

  @Test
  fun toA2aMessage_withAgentAuthor_returnsAgentRole() {
    val event = Event(author = "agent", content = modelMessage("hello"))
    val result = event.toA2aMessage()
    assertThat(result.role).isEqualTo(Message.Role.ROLE_AGENT)
  }

  @Test
  fun toA2aMessage_addsAuthorToMetadata() {
    val event = Event(author = "test_author", content = userMessage("hello"))
    val result = event.toA2aMessage()
    assertThat(result.metadata?.get(MetadataKeys.AUTHOR)).isEqualTo("test_author")
  }

  @Test
  fun extractA2aParts_sessionHasEvents_returnsFormattedParts() {
    val userEvent = Event(author = Role.USER, content = userMessage("hello"))
    val agentEvent = Event(author = "test_agent", content = modelMessage("hi"))
    val otherAgentEvent = Event(author = "other_agent", content = modelMessage("hey"))

    val session =
      Session(
        key = SessionKey(appName = "demo", userId = "user", id = "session-1"),
        events = mutableListOf(userEvent, agentEvent, otherAgentEvent),
      )

    val mockAgent = DummyAgent(name = "test_agent")
    val ctx = InvocationContext(agent = mockAgent, session = session, runConfig = null)

    val parts = ctx.extractA2aParts()
    assertThat(parts.size).isEqualTo(2)
    assertThat((parts[0] as TextPart).text).isEqualTo("For context:")
    assertThat((parts[1] as TextPart).text).isEqualTo("[other_agent] said: hey")
  }

  @Test
  fun shouldBuffer_withTaskUpdateEventNonStatus_returnsTrue() {
    val artifact =
      Artifact.builder().artifactId("artifact-1").parts(listOf(TextPart("content"))).build()
    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .artifact(artifact)
        .taskId("task-1")
        .contextId("context-1")
        .build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .build()
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.shouldBuffer()).isTrue()
  }

  @Test
  fun shouldBuffer_withTaskUpdateEventStatus_returnsFalse() {
    val status = TaskStatus(TaskState.TASK_STATE_WORKING)
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.shouldBuffer()).isFalse()
  }

  @Test
  fun shouldBuffer_withTaskEventWithArtifacts_returnsTrue() {
    val artifact =
      Artifact.builder().artifactId("artifact-1").parts(listOf(TextPart("content"))).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .artifacts(listOf(artifact))
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .build()
    val event = TaskEvent(task)

    assertThat(event.shouldBuffer()).isTrue()
  }

  @Test
  fun shouldBuffer_withTaskEventWithoutArtifacts_returnsFalse() {
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .artifacts(emptyList())
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .build()
    val event = TaskEvent(task)

    assertThat(event.shouldBuffer()).isFalse()
  }

  @Test
  fun shouldBuffer_withOtherEvent_returnsTrue() {
    val message =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_USER)
        .parts(listOf(TextPart("hello")))
        .build()
    val event = MessageEvent(message)

    assertThat(event.shouldBuffer()).isTrue()
  }

  @Test
  fun shouldResetBuffer_withTaskUpdateEventArtifactNotAppendNotLast_returnsTrue() {
    val artifact =
      Artifact.builder().artifactId("artifact-1").parts(listOf(TextPart("content"))).build()
    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .artifact(artifact)
        .append(false)
        .lastChunk(false)
        .taskId("task-1")
        .contextId("context-1")
        .build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .build()
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.shouldResetBuffer()).isTrue()
  }

  @Test
  fun shouldResetBuffer_withTaskUpdateEventArtifactAppend_returnsFalse() {
    val artifact =
      Artifact.builder().artifactId("artifact-1").parts(listOf(TextPart("content"))).build()
    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .artifact(artifact)
        .append(true)
        .lastChunk(false)
        .taskId("task-1")
        .contextId("context-1")
        .build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .build()
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.shouldResetBuffer()).isFalse()
  }

  @Test
  fun shouldResetBuffer_withTaskUpdateEventArtifactLast_returnsFalse() {
    val artifact =
      Artifact.builder().artifactId("artifact-1").parts(listOf(TextPart("content"))).build()
    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .artifact(artifact)
        .append(false)
        .lastChunk(true)
        .taskId("task-1")
        .contextId("context-1")
        .build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .build()
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.shouldResetBuffer()).isFalse()
  }

  @Test
  fun shouldResetBuffer_withTaskUpdateEventNonArtifact_returnsFalse() {
    val status = TaskStatus(TaskState.TASK_STATE_WORKING)
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.shouldResetBuffer()).isFalse()
  }

  @Test
  fun shouldResetBuffer_withNonTaskUpdateEvent_returnsFalse() {
    val message =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_USER)
        .parts(listOf(TextPart("hello")))
        .build()
    val event = MessageEvent(message)

    assertThat(event.shouldResetBuffer()).isFalse()
  }

  @Test
  fun shouldResetBuffer_withTaskEvent_returnsTrue() {
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .build()
    val event = TaskEvent(task)

    assertThat(event.shouldResetBuffer()).isTrue()
  }

  @Test
  fun isCompleted_withTaskEventCompleted_returnsTrue() {
    val status = TaskStatus(TaskState.TASK_STATE_COMPLETED)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskEvent(task)

    assertThat(event.isCompleted()).isTrue()
  }

  @Test
  fun isCompleted_withTaskEventNotCompleted_returnsFalse() {
    val status = TaskStatus(TaskState.TASK_STATE_WORKING)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskEvent(task)

    assertThat(event.isCompleted()).isFalse()
  }

  @Test
  fun isCompleted_withTaskUpdateEventCompleted_returnsTrue() {
    val status = TaskStatus(TaskState.TASK_STATE_COMPLETED)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.isCompleted()).isTrue()
  }

  @Test
  fun isCompleted_withTaskUpdateEventNotCompleted_returnsFalse() {
    val status = TaskStatus(TaskState.TASK_STATE_WORKING)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.isCompleted()).isFalse()
  }

  @Test
  fun isCompleted_withTaskEventFailed_returnsTrue() {
    val status = TaskStatus(TaskState.TASK_STATE_FAILED)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskEvent(task)

    assertThat(event.isCompleted()).isTrue()
  }

  @Test
  fun isCompleted_withTaskEventInputRequired_returnsTrue() {
    val status = TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskEvent(task)

    assertThat(event.isCompleted()).isTrue()
  }

  @Test
  fun isCompleted_withTaskEventAuthRequired_returnsTrue() {
    val status = TaskStatus(TaskState.TASK_STATE_AUTH_REQUIRED)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskEvent(task)

    assertThat(event.isCompleted()).isTrue()
  }

  @Test
  fun isCompleted_withTaskUpdateEventFailed_returnsTrue() {
    val status = TaskStatus(TaskState.TASK_STATE_FAILED)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.isCompleted()).isTrue()
  }

  @Test
  fun isCompleted_withTaskUpdateEventInputRequired_returnsTrue() {
    val status = TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.isCompleted()).isTrue()
  }

  @Test
  fun isCompleted_withTaskUpdateEventAuthRequired_returnsTrue() {
    val status = TaskStatus(TaskState.TASK_STATE_AUTH_REQUIRED)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val event = TaskUpdateEvent(task, updateEvent)

    assertThat(event.isCompleted()).isTrue()
  }

  @Test
  fun isCompleted_withOtherEvent_returnsFalse() {
    val message =
      Message.builder()
        .messageId("msg-1")
        .role(Message.Role.ROLE_USER)
        .parts(listOf(TextPart("hello")))
        .build()
    val event = MessageEvent(message)

    assertThat(event.isCompleted()).isFalse()
  }

  @Test
  fun clientEventToEvent_withTaskArtifactUpdateEvent_withLastChunkAndPartial_returnsNull() {
    val a2aPart = TextPart("Artifact content")
    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(a2aPart)).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .artifacts(listOf(artifact))
        .build()

    val updateEvent =
      TaskArtifactUpdateEvent.builder()
        .lastChunk(true)
        .metadata(mapOf(MetadataKeys.PARTIAL to true))
        .contextId("context-1")
        .artifact(artifact)
        .taskId("task-id-1")
        .build()
    val event = TaskUpdateEvent(task, updateEvent)

    val result = event.toAdkEvent(invocationContext)
    assertThat(result).isNull()
  }

  @Test
  fun taskToEvent_withNonInputRequiredState_assertLongRunningToolIdsIsEmpty() {
    val data = mapOf("name" to "myTool", "id" to "call_123", "args" to mapOf<String, Any>())
    val metadata =
      mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.IS_LONG_RUNNING to true)
    val dataPart = DataPart(data, metadata)

    val statusData =
      mapOf("name" to "messageTools", "id" to "msg_123", "args" to mapOf<String, Any>())
    val statusMetadata =
      mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.IS_LONG_RUNNING to true)
    val statusDataPart = DataPart(statusData, statusMetadata)

    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(statusDataPart)).build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)

    val artifact = Artifact.builder().artifactId("artifact-1").parts(listOf(dataPart)).build()
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .artifacts(listOf(artifact))
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result.longRunningToolIds).isEmpty()
  }

  @Test
  fun clientEventToEvent_withFailedTaskStatusUpdateEvent_noTextPart_returnsFallbackErrorMessage() {
    val nonTextPart = FilePart(FileWithUri("text/plain", "file.txt", "http://file.txt"))
    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(nonTextPart)).build()
    val status = TaskStatus(TaskState.TASK_STATE_FAILED, statusMessage, null)
    val updateEvent = TaskStatusUpdateEvent("task-1", status, "context-1", null)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    val event = TaskUpdateEvent(task, updateEvent)

    val result = event.toAdkEvent(invocationContext)
    assertThat(result).isNotNull()
    assertThat(result!!.errorMessage).isEqualTo(DEFAULT_ERROR_MESSAGE)
    assertThat(result.turnComplete).isEqualTo(true)
  }

  @Test
  fun taskToEvent_withFailedState_noTextPart_returnsFallbackErrorMessage() {
    // An allowed (non-placeholder) file stays as non-text fileData, so the single-text-part
    // error-message path does not apply and the fallback message is used. A disallowed file would
    // become placeholder text, which (mirroring Java/Python) IS used as the error message.
    val nonTextPart = FilePart(FileWithUri("text/plain", "file.txt", "gs://okbucket/file.txt"))
    val statusMessage =
      Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(nonTextPart)).build()
    val status = TaskStatus(TaskState.TASK_STATE_FAILED, statusMessage, null)
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .artifacts(emptyList())
        .build()

    val result = task.toAdkEvent(invocationContext, FileUriPolicy.allowStandardUris())
    assertThat(result).isNotNull()
    assertThat(result.errorMessage).isEqualTo(DEFAULT_ERROR_MESSAGE)
  }

  @Test
  fun taskToEvent_failedState_disallowedFile_usesPlaceholderAsErrorMessage() {
    // Mirrors Java/Python: a disallowed file in a failed task's status becomes placeholder text,
    // and
    // that text IS used as the error message. (The user-input path skips placeholders; this one
    // does
    // not.)
    val file = FilePart(FileWithUri("text/plain", "a.txt", "gs://bucket/a.txt"))
    val statusMessage = Message.builder().role(Message.Role.ROLE_AGENT).parts(listOf(file)).build()
    val status = TaskStatus(TaskState.TASK_STATE_FAILED, statusMessage, null)
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .artifacts(emptyList())
        .build()

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.errorMessage).startsWith("[A2A file reference not loaded:")
    assertThat(result.errorMessage).contains("a.txt")
    assertThat(result.content?.parts.orEmpty()).isEmpty()
  }

  @Test
  fun toAdk_withUnsupportedPartType_throwsException() {
    val unsupportedPart = object : A2APart<Any> {}
    val exception = assertFailsWith<IllegalArgumentException> { unsupportedPart.toAdk() }
    assertThat(exception.message).contains("Unsupported A2A Part type")
  }

  @Test
  fun toA2A_withUnsupportedAdkPart_throwsException() {
    val emptyPart = Part()
    val exception = assertFailsWith<IllegalArgumentException> { emptyPart.toA2A() }
    assertThat(exception.message).contains("Unsupported ADK Part content")
  }

  @Test
  fun toAdk_withDataPartFunctionResponseWithNonMapCoercedToMap() {
    val data = mapOf("name" to "func", "id" to "1", "response" to 456)
    val metadata = mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_RESPONSE)
    val dataPart = DataPart(data, metadata)
    val result = dataPart.toAdk()
    val functionResponse = result.functionResponse
    assertThat(functionResponse).isNotNull()
    // adkJson decodes untyped integers as Long (longOrNull before doubleOrNull).
    assertThat(functionResponse!!.response).isEqualTo(mapOf("value" to 456L))
  }

  @Test
  fun taskToEvent_withUsageMetadata_returnsEvent() {
    val statusMessage =
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(listOf(TextPart("Status message")))
        .build()
    val status = TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null)

    val usageJson = "{\"promptTokenCount\":5,\"totalTokenCount\":12}"
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(status)
        .metadata(mapOf(MetadataKeys.USAGE to usageJson))
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result.usageMetadata).isNotNull()
    assertThat(result.usageMetadata?.promptTokenCount).isEqualTo(5)
    assertThat(result.usageMetadata?.totalTokenCount).isEqualTo(12)
  }

  @Test
  fun taskToEvent_withInputRequiredState_emptyContent_returnsFinalEvent() {
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
        .artifacts(emptyList())
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result.turnComplete).isTrue()
    assertThat(result.content).isNull()
  }

  @Test
  fun taskToEvent_withCompletedState_emptyContent_returnsFinalEvent() {
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_COMPLETED))
        .artifacts(emptyList())
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result.turnComplete).isTrue()
    assertThat(result.content).isNull()
  }

  @Test
  fun taskToEvent_withWorkingState_emptyContent_returnsEmptyEvent() {
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_WORKING))
        .artifacts(emptyList())
        .build()

    val result = task.toAdkEvent(invocationContext)
    assertThat(result.content?.parts).isEmpty()
    assertThat(result.turnComplete).isNotEqualTo(true)
  }

  @Test
  fun taskToEvent_submittedWithoutContent_keepsTaskAndContextIds() {
    val task =
      Task.builder()
        .id("task-1")
        .contextId("context-1")
        .status(TaskStatus(TaskState.TASK_STATE_SUBMITTED))
        .build()

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.content?.parts).isEmpty()
    assertThat(result.taskId).isEqualTo("task-1")
    assertThat(result.contextId).isEqualTo("context-1")
  }

  @Test
  fun taskToEvent_withStructMetadataOnArtifact_readsWholeNumberDoubles() {
    val grounding =
      mapOf(
        "groundingSupports" to
          listOf(
            mapOf("groundingChunkIndices" to listOf(0.0, 1.0), "confidenceScores" to listOf(0.5))
          )
      )
    val usage = mapOf("totalTokenCount" to 7.0)
    val task =
      peerTask(
        TaskState.TASK_STATE_COMPLETED,
        artifacts =
          listOf(
            artifact(
              "artifact-1",
              mapOf(MetadataKeys.USAGE to usage, MetadataKeys.GROUNDING to grounding),
            )
          ),
      )

    val result = task.toAdkEvent(invocationContext)

    assertThat(result.usageMetadata?.totalTokenCount).isEqualTo(7)
    val support = result.groundingMetadata?.groundingSupports?.single()
    assertThat(support?.groundingChunkIndices).containsExactly(0, 1).inOrder()
    assertThat(support?.confidenceScores).containsExactly(0.5f)
  }

  @Test
  fun taskToEvent_withWholeNumberDoubleInJsonString_readsIt() {
    val task =
      peerTask(
        TaskState.TASK_STATE_COMPLETED,
        artifacts =
          listOf(artifact("artifact-1", mapOf(MetadataKeys.USAGE to "{\"totalTokenCount\":7.0}"))),
      )

    assertThat(task.toAdkEvent(invocationContext).usageMetadata?.totalTokenCount).isEqualTo(7)
  }

  @Test
  fun taskToEvent_withFractionalUsageCount_dropsUsage() {
    val usage = mapOf("totalTokenCount" to 7.5)
    val task =
      peerTask(
        TaskState.TASK_STATE_COMPLETED,
        artifacts = listOf(artifact("artifact-1", mapOf(MetadataKeys.USAGE to usage))),
      )

    assertThat(task.toAdkEvent(invocationContext).usageMetadata).isNull()
  }

  @Test
  fun serializerFor_knownMetadataTypes_returnsSerializer() {
    assertThat(serializerFor(GroundingMetadata::class)).isNotNull()
    assertThat(serializerFor(UsageMetadata::class)).isNotNull()
  }

  @Test
  fun serializerFor_unknownType_returnsNull() {
    assertThat(serializerFor(String::class)).isNull()
  }

  @Test
  fun taskToEvent_withMalformedMetadata_dropsMetadataWithoutLoggingPayload() {
    val secret = "{secret-metadata-payload"
    val task =
      Task.builder(peerTask(TaskState.TASK_STATE_WORKING))
        .metadata(mapOf(MetadataKeys.GROUNDING to secret))
        .build()
    val result = assertWarningHidesPayload(secret) { task.toAdkEvent(invocationContext) }
    assertThat(result.groundingMetadata).isNull()
  }

  private fun <T> assertWarningHidesPayload(payload: String, block: () -> T): T {
    val (result, records) = captureConverterLogs(block)
    assertThat(records).hasSize(1)
    assertThat(records.single().message).contains("(JsonDecodingException)")
    assertThat(records.single().message).doesNotContain(payload)
    assertThat(records.single().thrown).isNull()
    return result
  }

  private fun <T> captureConverterLogs(block: () -> T): Pair<T, List<LogRecord>> {
    val records = mutableListOf<LogRecord>()
    val handler =
      object : Handler() {
        override fun publish(record: LogRecord?) {
          if (record != null) records += record
        }

        override fun flush() {}

        override fun close() {}
      }
    val logger = Logger.getLogger("A2aConverters")
    logger.addHandler(handler)
    val result =
      try {
        block()
      } finally {
        logger.removeHandler(handler)
      }
    return result to records
  }

  /** A file part whose bytes are not valid base64, so it cannot be converted. */
  private fun invalidBase64Part() = FilePart(FileWithBytes("text/plain", "bad.txt", "!!!"))

  /** A function-call data part with call id [id] that the remote agent marks long-running. */
  private fun longRunningCallPart(id: String) =
    DataPart(
      mapOf("name" to "lrTool", "id" to id, "args" to mapOf<String, Any>()),
      mapOf(MetadataKeys.TYPE to TYPE_FUNCTION_CALL, MetadataKeys.IS_LONG_RUNNING to true),
    )

  private fun statusWithParts(
    state: TaskState,
    parts: List<A2APart<*>>,
    messageMetadata: Map<String, Any> = emptyMap(),
  ) =
    TaskStatus(
      state,
      Message.builder()
        .role(Message.Role.ROLE_AGENT)
        .parts(parts)
        .metadata(messageMetadata)
        .build(),
      null,
    )

  /** Metadata mapping [key] to JSON null, which the SDK keeps although its type says otherwise. */
  @Suppress("UNCHECKED_CAST")
  private fun metadataWithNull(key: String) = mapOf(key to null) as Map<String, Any>

  /** A completed task whose first artifact has [field] and whose second has error code SAFETY. */
  private fun taskWithFirstArtifact(field: Pair<String, Any>): Task =
    peerTask(
      TaskState.TASK_STATE_COMPLETED,
      artifacts =
        listOf(
          artifact("artifact-1", mapOf(field)),
          artifact("artifact-2", mapOf(MetadataKeys.ERROR_CODE to "SAFETY")),
        ),
    )

  /** An artifact update for task-1 whose only part does not convert. */
  private fun unconvertibleArtifactUpdate(
    append: Boolean,
    lastChunk: Boolean,
    artifactErrorCode: String? = null,
    updateErrorCode: String? = null,
  ): TaskUpdateEvent {
    val artifact =
      Artifact.builder()
        .artifactId("artifact-1")
        .parts(listOf(invalidBase64Part()))
        .metadata(artifactErrorCode?.let { mapOf(MetadataKeys.ERROR_CODE to it) } ?: emptyMap())
        .build()
    val update =
      TaskArtifactUpdateEvent.builder()
        .append(append)
        .lastChunk(lastChunk)
        .contextId("context-1")
        .artifact(artifact)
        .taskId("task-1")
        .metadata(updateErrorCode?.let { mapOf(MetadataKeys.ERROR_CODE to it) } ?: emptyMap())
        .build()
    return TaskUpdateEvent(peerTask(TaskState.TASK_STATE_WORKING), update)
  }

  /** An artifact with one text part and [metadata]. */
  private fun artifact(id: String, metadata: Map<String, Any>) =
    Artifact.builder().artifactId(id).parts(listOf(TextPart("Answer"))).metadata(metadata).build()

  /** Task-1 in context-1, in [state], with [artifacts] and no status message. */
  private fun peerTask(state: TaskState, artifacts: List<Artifact> = emptyList()): Task =
    Task.builder()
      .id("task-1")
      .contextId("context-1")
      .status(TaskStatus(state))
      .artifacts(artifacts)
      .build()

  private fun taskWithStatusParts(
    state: TaskState,
    vararg parts: A2APart<*>,
    messageMetadata: Map<String, Any> = emptyMap(),
  ): Task =
    Task.builder()
      .id("task-1")
      .contextId("context-1")
      .status(statusWithParts(state, parts.toList(), messageMetadata))
      .build()

  private fun statusUpdateWithParts(
    state: TaskState,
    vararg parts: A2APart<*>,
    messageMetadata: Map<String, Any> = emptyMap(),
    updateMetadata: Map<String, Any> = emptyMap(),
  ): TaskUpdateEvent {
    val status = statusWithParts(state, parts.toList(), messageMetadata)
    val task = Task.builder().id("task-1").contextId("context-1").status(status).build()
    return TaskUpdateEvent(
      task,
      TaskStatusUpdateEvent("task-1", status, "context-1", updateMetadata),
    )
  }

  companion object {
    // Invocation metadata an ADK Python agent writes on every task and update; no event field.
    private val INVOCATION_METADATA =
      mapOf("adk_app_name" to "app", "adk_user_id" to "user", "adk_session_id" to "session")

    private const val USAGE_7 = "{\"totalTokenCount\":7}"
  }
}
