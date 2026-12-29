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

package com.google.adk.firebase.utils

import android.graphics.Bitmap
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.CodeExecutionResult
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.ExecutableCode
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionCallingConfig
import com.google.adk.kt.types.FunctionCallingConfigMode
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart as AdkFunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.GoogleMaps
import com.google.adk.kt.types.GoogleSearch
import com.google.adk.kt.types.HarmBlockMethod
import com.google.adk.kt.types.HarmBlockThreshold
import com.google.adk.kt.types.HarmCategory
import com.google.adk.kt.types.Language
import com.google.adk.kt.types.Outcome
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Retrieval
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SafetySetting
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.ThinkingLevel
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolCodeExecution
import com.google.adk.kt.types.ToolConfig
import com.google.adk.kt.types.ToolType
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.UrlContext
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.firebase.ai.type.CodeExecutionResultPart
import com.google.firebase.ai.type.Content as FirebaseContent
import com.google.firebase.ai.type.ExecutableCodePart
import com.google.firebase.ai.type.FileDataPart
import com.google.firebase.ai.type.FinishReason as FirebaseFinishReason
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.HarmBlockMethod as FirebaseHarmBlockMethod
import com.google.firebase.ai.type.HarmBlockThreshold as FirebaseHarmBlockThreshold
import com.google.firebase.ai.type.HarmCategory as FirebaseHarmCategory
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.Part as FirebasePart
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.TextPart
import com.google.firebase.ai.type.ThinkingLevel as FirebaseThinkingLevel
import com.google.firebase.ai.type.Tool as FirebaseTool
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

@RunWith(JUnit4::class)
class ConversionsTest {

  // TODO: Use proper subjects for truth assertions

  private fun assertContentEquals(expected: FirebaseContent, actual: FirebaseContent) {
    assertThat(actual.role).isEqualTo(expected.role)
    assertThat(actual.parts).hasSize(expected.parts.size)
    expected.parts.zip(actual.parts).forEach { (expectedPart, actualPart) ->
      assertPartEquals(expectedPart, actualPart)
    }
  }

  private fun assertPartEquals(expected: FirebasePart, actual: FirebasePart) {
    assertThat(actual).isInstanceOf(expected::class.java)
    when (expected) {
      is TextPart -> assertTextPartEquals(expected, actual as TextPart)
      is InlineDataPart -> assertInlineDataPartEquals(expected, actual as InlineDataPart)
      is FileDataPart -> assertFileDataPartEquals(expected, actual as FileDataPart)
      is FunctionCallPart -> assertFunctionCallPartEquals(expected, actual as FunctionCallPart)
      is FunctionResponsePart ->
        assertFunctionResponsePartEquals(expected, actual as FunctionResponsePart)
      else -> throw IllegalArgumentException("Unsupported part type: $expected")
    }
  }

  private fun assertTextPartEquals(expected: TextPart, actual: TextPart) {
    assertThat(actual.text).isEqualTo(expected.text)
  }

  private fun assertInlineDataPartEquals(expected: InlineDataPart, actual: InlineDataPart) {
    assertThat(actual.inlineData).isEqualTo(expected.inlineData)
    assertThat(actual.mimeType).isEqualTo(expected.mimeType)
    assertThat(actual.displayName).isEqualTo(expected.displayName)
  }

  private fun assertFileDataPartEquals(expected: FileDataPart, actual: FileDataPart) {
    assertThat(actual.uri).isEqualTo(expected.uri)
    assertThat(actual.mimeType).isEqualTo(expected.mimeType)
  }

  private fun assertFunctionCallPartEquals(expected: FunctionCallPart, actual: FunctionCallPart) {
    assertThat(actual.name).isEqualTo(expected.name)
    assertThat(actual.args).isEqualTo(expected.args)
    assertThat(actual.id).isEqualTo(expected.id)
  }

  private fun assertFunctionResponsePartEquals(
    expected: FunctionResponsePart,
    actual: FunctionResponsePart,
  ) {
    assertThat(actual.name).isEqualTo(expected.name)
    assertThat(actual.response).isEqualTo(expected.response)
    assertThat(actual.id).isEqualTo(expected.id)
    assertPartsEquals(expected.parts, actual.parts)
  }

  private fun assertPartsEquals(expected: List<FirebasePart>, actual: List<FirebasePart>) {
    assertThat(actual).hasSize(expected.size)
    expected.zip(actual).forEach { (expectedPart, actualPart) ->
      assertPartEquals(expectedPart, actualPart)
    }
  }

  @Test
  fun convertRequest_returnsFirebaseRequest() {
    // Arrange
    val conversions = Conversions()

    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = Role.USER, parts = listOf(Part(text = "Hello"))),
            Content(
              role = Role.MODEL,
              parts =
                listOf(
                  Part(text = "World"),
                  Part(
                    functionCall =
                      FunctionCall(
                        name = "test_fun",
                        args = mapOf("arg" to "value", "intArg" to 42),
                        id = "abc",
                      )
                  ),
                ),
            ),
          )
      )

    val expectedFirebaseContents =
      listOf(
        FirebaseContent(role = "user", parts = listOf(TextPart(text = "Hello"))),
        FirebaseContent(
          role = "model",
          parts =
            listOf(
              TextPart(text = "World"),
              FunctionCallPart(
                name = "test_fun",
                args = mapOf("arg" to JsonPrimitive("value"), "intArg" to JsonPrimitive(42)),
                id = "abc",
              ),
            ),
        ),
      )

    // Act
    val actualFirebaseRequestContents = conversions.convertRequest(request) { contents() }

    // Assert
    assertThat(expectedFirebaseContents.size).isEqualTo(actualFirebaseRequestContents.size)
    expectedFirebaseContents.zip(actualFirebaseRequestContents).forEach { (expected, actual) ->
      assertContentEquals(expected, actual)
    }
  }

  @Test
  fun toFirebaseText_returnsTextPart() {
    // Arrange
    val conversions = Conversions()

    val text = "Hello"

    val expectedFirebasePart = TextPart(text = "Hello")

    // Act
    val actualFirebasePart = conversions.toFirebaseText(text)

    // Assert
    assertTextPartEquals(expectedFirebasePart, actualFirebasePart)
  }

  @Test
  fun toInlineData_returnsInlineDataPart() {
    // Arrange
    val conversions = Conversions()

    val inlineData =
      Blob(data = byteArrayOf(1, 2, 3), mimeType = "image/png", displayName = "image")

    val expectedFirebasePart =
      InlineDataPart(
        inlineData = byteArrayOf(1, 2, 3),
        mimeType = "image/png",
        displayName = "image",
      )

    // Act
    val actualFirebasePart = conversions.toFirebaseInlineData(inlineData)

    // Assert
    assertInlineDataPartEquals(expectedFirebasePart, actualFirebasePart)
  }

  @Test
  fun toFirebaseFileData_returnsFileDataPart() {
    // Arrange
    val conversions = Conversions()

    val fileData =
      FileData(fileUri = "file://test.txt", mimeType = "text/plain", displayName = "test.txt")

    val expectedFirebasePart = FileDataPart(uri = "file://test.txt", mimeType = "text/plain")

    // Act
    val actualFirebasePart = conversions.toFirebaseFileData(fileData)

    // Assert
    assertFileDataPartEquals(expectedFirebasePart, actualFirebasePart)
  }

  @Test
  fun toFirebaseFunctionCall_returnsFunctionCallPart() {
    // Arrange
    val conversions = Conversions()

    val functionCall =
      FunctionCall(
        name = "testFunction",
        args = mapOf("stringArg" to "argValue", "intArg" to 5),
        id = "testId",
      )

    val expectedFirebasePart =
      FunctionCallPart(
        name = "testFunction",
        args = mapOf("stringArg" to JsonPrimitive("argValue"), "intArg" to JsonPrimitive(5)),
        id = "testId",
      )

    // Act
    val actualFirebasePart = conversions.toFirebaseFunctionCall(functionCall)

    // Assert
    assertFunctionCallPartEquals(expectedFirebasePart, actualFirebasePart)
  }

  @Test
  fun toFirebaseFunctionResponse_returnsFunctionResponsePart() {
    // Arrange
    val conversions = Conversions()

    val functionResponse =
      FunctionResponse(name = "testFunction", response = mapOf("result" to 42), id = "testId")

    val expectedFirebasePart =
      FunctionResponsePart(
        name = "testFunction",
        response =
          buildJsonObject {
            val unused = put("result", JsonPrimitive(42))
          },
        id = "testId",
      )

    // Act
    val actualFirebasePart = conversions.toFirebaseFunctionResponse(functionResponse)

    // Assert
    assertFunctionResponsePartEquals(expectedFirebasePart, actualFirebasePart)
  }

  @Test
  fun toFirebaseFunctionResponse_withParts_sendsInlineDataAndFileData() {
    val conversions = Conversions()
    val functionResponse =
      FunctionResponse(
        name = "render_chart",
        response = mapOf("status" to "ok"),
        id = "call-1",
        parts =
          listOf(
            AdkFunctionResponsePart(
              inlineData =
                FunctionResponseBlob(
                  data = byteArrayOf(1, 2, 3),
                  mimeType = "image/png",
                  displayName = "chart.png",
                )
            ),
            AdkFunctionResponsePart(
              fileData =
                FunctionResponseFileData(
                  fileUri = "gs://bucket/report.pdf",
                  mimeType = "application/pdf",
                )
            ),
          ),
      )
    val expected =
      FunctionResponsePart(
        name = "render_chart",
        response =
          buildJsonObject {
            val unused = put("status", JsonPrimitive("ok"))
          },
        id = "call-1",
        parts =
          listOf(
            InlineDataPart(
              inlineData = byteArrayOf(1, 2, 3),
              mimeType = "image/png",
              displayName = "chart.png",
            ),
            FileDataPart(uri = "gs://bucket/report.pdf", mimeType = "application/pdf"),
          ),
      )

    val actual = conversions.toFirebaseFunctionResponse(functionResponse)

    assertFunctionResponsePartEquals(expected, actual)
  }

  // Where the Android log stub throws, this also proves an empty part is not counted as dropped.
  @Test
  fun toFirebaseFunctionResponse_emptyMediaPart_sendsNoParts() {
    val conversions = Conversions()

    val actual =
      conversions.toFirebaseFunctionResponse(
        FunctionResponse(name = "render_chart", parts = listOf(AdkFunctionResponsePart()))
      )

    assertThat(actual.parts).isEmpty()
  }

  // A thought signature rebuilds the part through `createWithThinking`, which must keep the media.
  @Test
  fun convertRequest_functionResponseWithThoughtSignature_keepsParts() {
    val conversions = Conversions()
    val functionResponse =
      FunctionResponse(
        name = "render_chart",
        parts =
          listOf(
            AdkFunctionResponsePart(
              fileData =
                FunctionResponseFileData(
                  fileUri = "gs://bucket/report.pdf",
                  mimeType = "application/pdf",
                )
            )
          ),
      )
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = Role.USER,
              parts =
                listOf(
                  Part(functionResponse = functionResponse, thoughtSignature = byteArrayOf(9, 8, 7))
                ),
            )
          )
      )

    val actual =
      conversions.convertRequest(request) { contents() }.single().parts.single()
        as FunctionResponsePart

    assertPartsEquals(
      listOf(FileDataPart(uri = "gs://bucket/report.pdf", mimeType = "application/pdf")),
      actual.parts,
    )
    // "CQgH" is the standard base64 of bytes [9, 8, 7].
    assertThat(actual.thoughtSignature).isEqualTo("CQgH")
  }

  // History keeps the response, so throwing on incomplete media would fail every later request.
  @Test
  fun toFirebaseMedia_incompleteMedia_dropsIt() {
    val conversions = Conversions()
    val media =
      listOf(
        AdkFunctionResponsePart(inlineData = FunctionResponseBlob(mimeType = "image/png")),
        AdkFunctionResponsePart(inlineData = FunctionResponseBlob(data = byteArrayOf(1, 2, 3))),
        AdkFunctionResponsePart(fileData = FunctionResponseFileData(mimeType = "application/pdf")),
        AdkFunctionResponsePart(
          fileData = FunctionResponseFileData(fileUri = "gs://bucket/report.pdf")
        ),
        AdkFunctionResponsePart(),
        AdkFunctionResponsePart(
          fileData =
            FunctionResponseFileData(fileUri = "gs://bucket/chart.png", mimeType = "image/png")
        ),
      )

    val actual = conversions.toFirebaseMedia(media)

    assertPartsEquals(
      listOf(FileDataPart(uri = "gs://bucket/chart.png", mimeType = "image/png")),
      actual,
    )
  }

  @Test
  fun toFirebaseMedia_partWithInlineDataAndFileData_returnsBoth() {
    val conversions = Conversions()
    val media =
      listOf(
        AdkFunctionResponsePart(
          inlineData = FunctionResponseBlob(data = byteArrayOf(1, 2, 3), mimeType = "image/png"),
          fileData =
            FunctionResponseFileData(
              fileUri = "gs://bucket/report.pdf",
              mimeType = "application/pdf",
            ),
        )
      )

    val actual = conversions.toFirebaseMedia(media)

    assertPartsEquals(
      listOf(
        InlineDataPart(inlineData = byteArrayOf(1, 2, 3), mimeType = "image/png"),
        FileDataPart(uri = "gs://bucket/report.pdf", mimeType = "application/pdf"),
      ),
      actual,
    )
  }

  @Test
  fun toAdkFinishReason_returnsAdkFinishReason() {
    val conversions = Conversions()

    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.STOP))
      .isEqualTo(FinishReason.STOP)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.PROHIBITED_CONTENT))
      .isEqualTo(FinishReason.PROHIBITED_CONTENT)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.SAFETY))
      .isEqualTo(FinishReason.SAFETY)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.MAX_TOKENS))
      .isEqualTo(FinishReason.MAX_TOKENS)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.RECITATION))
      .isEqualTo(FinishReason.RECITATION)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.SPII))
      .isEqualTo(FinishReason.SPII)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.MALFORMED_FUNCTION_CALL))
      .isEqualTo(FinishReason.MALFORMED_FUNCTION_CALL)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.UNEXPECTED_TOOL_CALL))
      .isEqualTo(FinishReason.UNEXPECTED_TOOL_CALL)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.BLOCKLIST))
      .isEqualTo(FinishReason.BLOCKLIST)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.OTHER))
      .isEqualTo(FinishReason.OTHER)
    assertThat(conversions.toAdkFinishReason(FirebaseFinishReason.UNKNOWN))
      .isEqualTo(FinishReason.FINISH_REASON_UNSPECIFIED)
  }

  @Test
  fun toAdkContent_returnsAdkContent() {
    val conversions = Conversions()
    val firebaseContent = FirebaseContent(role = "user", parts = listOf(TextPart(text = "Hello")))

    val adkContent = conversions.toAdkContent(firebaseContent)

    assertThat(adkContent.role).isEqualTo(Role.USER)
    assertThat(adkContent.parts).hasSize(1)
    assertThat(adkContent.parts[0].text).isEqualTo("Hello")
  }

  /** A non-STOP finish with no block feedback falls back to the "Unknown error." message. */
  @Test
  fun toErrorMessage_nonStopFinish_returnsUnknownError() {
    assertThat(Conversions().toErrorMessage(FinishReason.MAX_TOKENS, message = null))
      .isEqualTo("Unknown error.")
  }

  /** A successful (STOP) finish is not flagged as an error. */
  @Test
  fun toErrorMessage_stopFinish_returnsNull() {
    assertThat(Conversions().toErrorMessage(FinishReason.STOP, message = null)).isNull()
  }

  /** No finish reason is not flagged as an error. */
  @Test
  fun toErrorMessage_noFinish_returnsNull() {
    assertThat(Conversions().toErrorMessage(finishReason = null, message = null)).isNull()
  }

  /** A STOP finish is never an error, even if a message is present. */
  @Test
  fun toErrorMessage_stopFinishWithMessage_returnsNull() {
    assertThat(Conversions().toErrorMessage(FinishReason.STOP, message = "ignored")).isNull()
  }

  /** A non-STOP finish uses the supplied message when one is present. */
  @Test
  fun toErrorMessage_nonStopWithMessage_returnsMessage() {
    assertThat(Conversions().toErrorMessage(FinishReason.MAX_TOKENS, message = "boom"))
      .isEqualTo("boom")
  }

  // History keeps parts carrying only a thought signature. Firebase carries one as an empty text
  // part, so the model still gets its own state back.
  @Test
  fun toFirebaseContent_keepsThoughtSignatureAsEmptyTextPart() {
    val conversions = Conversions()
    val adkContent =
      Content(
        role = Role.MODEL,
        parts = listOf(Part(text = "Hello"), Part(thoughtSignature = byteArrayOf(1, 2, 3))),
      )

    val firebaseContent = conversions.toFirebaseContent(adkContent)

    assertThat(firebaseContent.parts).hasSize(2)
    assertThat((firebaseContent.parts[0] as TextPart).text).isEqualTo("Hello")
    assertThat((firebaseContent.parts[1] as TextPart).text).isEmpty()
    // The empty text is only the vehicle; the signature is the payload that has to survive.
    assertThat((firebaseContent.parts[1] as TextPart).thoughtSignature).isEqualTo("AQID")
  }

  // Only the tool fields are unexpressible: a signature riding on a server-side tool part is state
  // the model has to get back, so the part is stripped rather than discarded.
  @Test
  fun toFirebaseContent_keepsSignatureRidingOnAServerSideToolPart() {
    val conversions = Conversions()
    val adkContent =
      Content(
        role = Role.MODEL,
        parts =
          listOf(
            Part(
              toolCall = ToolCall(id = "tc1", toolType = ToolType.URL_CONTEXT),
              thoughtSignature = byteArrayOf(1, 2, 3),
            )
          ),
      )

    val firebaseContent = conversions.toFirebaseContent(adkContent)

    assertThat(firebaseContent.parts).hasSize(1)
    assertThat((firebaseContent.parts[0] as TextPart).thoughtSignature).isEqualTo("AQID")
  }

  // A content whose parts are all unexpressible must not reach Firebase as an empty content.
  @Test
  fun requestContents_dropsContentLeftEmptyByStripping() {
    val conversions = Conversions()
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = Role.USER, parts = listOf(Part(text = "Hi"))),
            Content(
              role = Role.MODEL,
              parts = listOf(Part(toolCall = ToolCall(id = "tc1", toolType = ToolType.URL_CONTEXT))),
            ),
          )
      )

    val contents = conversions.RequestConverter(request).contents()

    assertThat(contents).hasSize(1)
    assertThat((contents[0].parts[0] as TextPart).text).isEqualTo("Hi")
  }

  // A server-side tool call belongs to the model instance that made it and Firebase cannot express
  // it, so it is dropped rather than failing the whole request.
  @Test
  fun toFirebaseContent_dropsServerSideToolParts() {
    val conversions = Conversions()
    val adkContent =
      Content(
        role = Role.MODEL,
        parts =
          listOf(
            Part(text = "Hello"),
            Part(toolCall = ToolCall(id = "tc1", toolType = ToolType.URL_CONTEXT)),
          ),
      )

    val firebaseContent = conversions.toFirebaseContent(adkContent)

    assertThat(firebaseContent.parts).hasSize(1)
    assertThat((firebaseContent.parts[0] as TextPart).text).isEqualTo("Hello")
  }

  @Test
  fun toFirebaseContent_returnsFirebaseContent() {
    val conversions = Conversions()
    val adkContent = Content(role = Role.USER, parts = listOf(Part(text = "Hello")))

    val firebaseContent = conversions.toFirebaseContent(adkContent)

    assertThat(firebaseContent.role).isEqualTo("user")
    assertThat(firebaseContent.parts).hasSize(1)
    assertThat((firebaseContent.parts[0] as TextPart).text).isEqualTo("Hello")
  }

  @Test
  fun toFirebaseThinkingLevel_returnsFirebaseThinkingLevel() {
    val conversions = Conversions()

    assertThat(conversions.toFirebaseThinkingLevel(ThinkingLevel.MINIMAL))
      .isEqualTo(FirebaseThinkingLevel.MINIMAL)

    assertThat(conversions.toFirebaseThinkingLevel(ThinkingLevel.MEDIUM))
      .isEqualTo(FirebaseThinkingLevel.MEDIUM)

    assertThat(conversions.toFirebaseThinkingLevel(ThinkingLevel.HIGH))
      .isEqualTo(FirebaseThinkingLevel.HIGH)

    assertThat(conversions.toFirebaseThinkingLevel(ThinkingLevel.LOW))
      .isEqualTo(FirebaseThinkingLevel.LOW)

    assertThat(conversions.toFirebaseThinkingLevel(ThinkingLevel.THINKING_LEVEL_UNSPECIFIED))
      .isNull()
  }

  // The drop path (a category Firebase cannot express) logs a warning, which reaches
  // android.util.Log and throws under the non-Robolectric host stub, so it is left to
  // Robolectric-backed coverage - as the sibling enum converters (e.g. response modality) already
  // are.
  @Test
  fun toFirebaseHarmCategory_returnsFirebaseHarmCategory() {
    val conversions = Conversions()

    assertThat(conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_HARASSMENT))
      .isEqualTo(FirebaseHarmCategory.HARASSMENT)
    assertThat(conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_HATE_SPEECH))
      .isEqualTo(FirebaseHarmCategory.HATE_SPEECH)
    assertThat(conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_SEXUALLY_EXPLICIT))
      .isEqualTo(FirebaseHarmCategory.SEXUALLY_EXPLICIT)
    assertThat(conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_DANGEROUS_CONTENT))
      .isEqualTo(FirebaseHarmCategory.DANGEROUS_CONTENT)
    assertThat(conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_CIVIC_INTEGRITY))
      .isEqualTo(FirebaseHarmCategory.CIVIC_INTEGRITY)
    assertThat(conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_IMAGE_HATE))
      .isEqualTo(FirebaseHarmCategory.IMAGE_HATE)
    assertThat(
        conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_IMAGE_DANGEROUS_CONTENT)
      )
      .isEqualTo(FirebaseHarmCategory.IMAGE_DANGEROUS_CONTENT)
    assertThat(conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_IMAGE_HARASSMENT))
      .isEqualTo(FirebaseHarmCategory.IMAGE_HARASSMENT)
    assertThat(
        conversions.toFirebaseHarmCategory(HarmCategory.HARM_CATEGORY_IMAGE_SEXUALLY_EXPLICIT)
      )
      .isEqualTo(FirebaseHarmCategory.IMAGE_SEXUALLY_EXPLICIT)
  }

  @Test
  fun toFirebaseHarmBlockThreshold_returnsFirebaseHarmBlockThreshold() {
    val conversions = Conversions()

    assertThat(conversions.toFirebaseHarmBlockThreshold(HarmBlockThreshold.BLOCK_LOW_AND_ABOVE))
      .isEqualTo(FirebaseHarmBlockThreshold.LOW_AND_ABOVE)
    assertThat(conversions.toFirebaseHarmBlockThreshold(HarmBlockThreshold.BLOCK_MEDIUM_AND_ABOVE))
      .isEqualTo(FirebaseHarmBlockThreshold.MEDIUM_AND_ABOVE)
    assertThat(conversions.toFirebaseHarmBlockThreshold(HarmBlockThreshold.BLOCK_ONLY_HIGH))
      .isEqualTo(FirebaseHarmBlockThreshold.ONLY_HIGH)
    assertThat(conversions.toFirebaseHarmBlockThreshold(HarmBlockThreshold.BLOCK_NONE))
      .isEqualTo(FirebaseHarmBlockThreshold.NONE)
    assertThat(conversions.toFirebaseHarmBlockThreshold(HarmBlockThreshold.OFF))
      .isEqualTo(FirebaseHarmBlockThreshold.OFF)

    assertThat(
        conversions.toFirebaseHarmBlockThreshold(
          HarmBlockThreshold.HARM_BLOCK_THRESHOLD_UNSPECIFIED
        )
      )
      .isNull()
  }

  @Test
  fun toFirebaseHarmBlockMethod_returnsFirebaseHarmBlockMethod() {
    val conversions = Conversions()

    assertThat(conversions.toFirebaseHarmBlockMethod(HarmBlockMethod.SEVERITY))
      .isEqualTo(FirebaseHarmBlockMethod.SEVERITY)
    assertThat(conversions.toFirebaseHarmBlockMethod(HarmBlockMethod.PROBABILITY))
      .isEqualTo(FirebaseHarmBlockMethod.PROBABILITY)
    assertThat(conversions.toFirebaseHarmBlockMethod(HarmBlockMethod.HARM_BLOCK_METHOD_UNSPECIFIED))
      .isNull()
  }

  @Test
  fun requestConverter_safetySettings_mapsSupportedSettings() {
    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            safetySettings =
              listOf(
                SafetySetting(
                  category = HarmCategory.HARM_CATEGORY_HARASSMENT,
                  threshold = HarmBlockThreshold.BLOCK_ONLY_HIGH,
                  method = HarmBlockMethod.SEVERITY,
                ),
                SafetySetting(
                  category = HarmCategory.HARM_CATEGORY_HATE_SPEECH,
                  threshold = HarmBlockThreshold.BLOCK_NONE,
                ),
              )
          )
      )

    val safetySettings = Conversions().forRequest(request).safetySettings()

    assertThat(safetySettings).hasSize(2)
  }

  @Test
  fun requestConverter_safetySettings_returnsNullWhenUnset() {
    val request = LlmRequest(config = GenerateContentConfig())

    assertThat(Conversions().forRequest(request).safetySettings()).isNull()
  }

  @Test
  fun toAdkPart_functionCall_returnsPart() {
    val conversions = Conversions()
    val firebaseFunctionCall =
      FunctionCallPart(
        name = "testFunction",
        args = mapOf("stringArg" to JsonPrimitive("argValue"), "intArg" to JsonPrimitive(5)),
        id = "testId",
      )

    val adkPart = conversions.toAdkPart(firebaseFunctionCall)

    assertThat(adkPart)
      .isEqualTo(
        Part(
          functionCall =
            FunctionCall(
              name = "testFunction",
              args = mapOf("stringArg" to "argValue", "intArg" to 5),
              id = "testId",
            )
        )
      )
  }

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun toAdkPart_thoughtSignature_isDecodedToBytes() {
    val conversions = Conversions()
    // "AQID" is the standard base64 of bytes [1, 2, 3].
    val firebasePart =
      TextPart.createWithThinking("thinking", isThought = true, thoughtSignature = "AQID")

    val adkPart = conversions.toAdkPart(firebasePart)

    assertThat(adkPart.text).isEqualTo("thinking")
    assertThat(adkPart.thought).isTrue()
    assertThat(adkPart.thoughtSignature).isEqualTo(byteArrayOf(1, 2, 3))
  }

  @Test
  fun toFirebasePart_thoughtSignature_isEncodedToBase64() {
    val conversions = Conversions()
    val adkPart = Part(text = "thinking", thought = true, thoughtSignature = byteArrayOf(1, 2, 3))

    val firebasePart = conversions.toFirebasePart(adkPart)

    assertThat(firebasePart).isInstanceOf(TextPart::class.java)
    val textPart = firebasePart as TextPart
    assertThat(textPart.text).isEqualTo("thinking")
    assertThat(textPart.isThought).isTrue()
    // "AQID" is the standard base64 of bytes [1, 2, 3].
    assertThat(textPart.thoughtSignature).isEqualTo("AQID")
  }

  @Test
  fun functionCallThoughtSignature_roundTrips() {
    val conversions = Conversions()
    // A Gemini-3 style function call: not a "thought" itself, but carries a signature.
    val adkPart =
      Part(
        functionCall = FunctionCall(name = "f", args = mapOf("a" to 1), id = "id-1"),
        thoughtSignature = byteArrayOf(9, 8, 7),
      )

    val firebasePart = conversions.toFirebasePart(adkPart) as FunctionCallPart
    // "CQgH" is the standard base64 of bytes [9, 8, 7].
    assertThat(firebasePart.thoughtSignature).isEqualTo("CQgH")

    val roundTripped = conversions.toAdkPart(firebasePart)
    assertThat(roundTripped.thoughtSignature).isEqualTo(byteArrayOf(9, 8, 7))
    assertThat(roundTripped.functionCall?.name).isEqualTo("f")
  }

  @Test
  fun toAdkPart_functionResponse_returnsPart() {
    val conversions = Conversions()
    val firebaseFunctionResponse =
      FunctionResponsePart(
        name = "testFunction",
        response =
          buildJsonObject {
            val unused = put("result", JsonPrimitive(42))
          },
        id = "testId",
      )

    val actualAdkPart = conversions.toAdkPart(firebaseFunctionResponse)

    assertThat(actualAdkPart)
      .isEqualTo(
        Part(
          functionResponse =
            FunctionResponse(name = "testFunction", response = mapOf("result" to 42), id = "testId")
        )
      )
  }

  @Test
  fun toAdkPart_functionResponseWithParts_returnsInlineDataAndFileData() {
    val conversions = Conversions()
    val firebaseFunctionResponse =
      FunctionResponsePart(
        name = "render_chart",
        response =
          buildJsonObject {
            val unused = put("status", JsonPrimitive("ok"))
          },
        id = "call-1",
        parts =
          listOf(
            InlineDataPart(
              inlineData = byteArrayOf(1, 2, 3),
              mimeType = "application/octet-stream",
              displayName = "data.bin",
            ),
            FileDataPart(uri = "gs://bucket/report.pdf", mimeType = "application/pdf"),
          ),
      )

    val actualAdkPart = conversions.toAdkPart(firebaseFunctionResponse)

    assertThat(actualAdkPart.functionResponse?.parts)
      .containsExactly(
        AdkFunctionResponsePart(
          inlineData =
            FunctionResponseBlob(
              data = byteArrayOf(1, 2, 3),
              mimeType = "application/octet-stream",
              displayName = "data.bin",
            )
        ),
        AdkFunctionResponsePart(
          fileData =
            FunctionResponseFileData(
              fileUri = "gs://bucket/report.pdf",
              mimeType = "application/pdf",
            )
        ),
      )
      .inOrder()
  }

  // Firebase decodes an inline image inside a function response into a bitmap, which ADK has no
  // part for.
  @Test
  fun toAdkFunctionResponseMedia_unsupportedPart_dropsIt() {
    val conversions = Conversions()
    val parts =
      listOf(
        object : FirebasePart {
          override val isThought: Boolean = false
        },
        FileDataPart(uri = "gs://bucket/report.pdf", mimeType = "application/pdf"),
      )

    val actual = conversions.toAdkFunctionResponseMedia(parts)

    assertThat(actual)
      .containsExactly(
        AdkFunctionResponsePart(
          fileData =
            FunctionResponseFileData(
              fileUri = "gs://bucket/report.pdf",
              mimeType = "application/pdf",
            )
        )
      )
  }

  @Test
  fun toFirebaseThinkingConfigBuilder_returnsThinkingConfigBuilder() {
    val conversions = Conversions()

    val actualThinkingConfigBuilder =
      conversions.toFirebaseThinkingConfigBuilder(
        ThinkingConfig(includeThoughts = true, thinkingLevel = ThinkingLevel.MEDIUM)
      )

    assertThat(actualThinkingConfigBuilder.thinkingLevel).isEqualTo(FirebaseThinkingLevel.MEDIUM)
    assertThat(actualThinkingConfigBuilder.includeThoughts).isTrue()
    assertThat(actualThinkingConfigBuilder.thinkingBudget).isNull()
  }

  @Test
  fun toAdkPart_textPart_returnsTextPart() {
    val conversions = Conversions()

    val actualTextPart = conversions.toAdkPart(TextPart(text = "test"))

    assertThat(actualTextPart).isEqualTo(Part(text = "test"))
  }

  @Test
  fun toAdkPart_inlineDataPart_returnsPart() {
    val conversions = Conversions()

    val actualPart =
      conversions.toAdkPart(
        InlineDataPart(
          inlineData = byteArrayOf(1, 2, 3),
          mimeType = "example/image",
          displayName = "displayName",
        )
      )

    assertThat(actualPart)
      .isEqualTo(
        Part(
          inlineData =
            Blob(
              mimeType = "example/image",
              displayName = "displayName",
              data = byteArrayOf(1, 2, 3),
            )
        )
      )
  }

  @Test
  fun toAdkPart_fileDataPart_returnsPart() {
    val conversions = Conversions()

    val actualPart =
      conversions.toAdkPart(FileDataPart(uri = "file://test_file", mimeType = "example/image"))

    assertThat(actualPart)
      .isEqualTo(
        Part(fileData = FileData(mimeType = "example/image", fileUri = "file://test_file"))
      )
  }

  @Test
  fun toAdkPart_unrecognizedPart_throws() {
    val conversions = Conversions()
    assertFailsWith<IllegalArgumentException> {
      conversions.toAdkPart(
        object : FirebasePart {
          override val isThought: Boolean = false
        }
      )
    }
  }

  @Test
  fun requestConverter_generationConfigBuilder_returnsBuilder() {
    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            temperature = 0.5f,
            maxOutputTokens = 123,
            topP = 23.4f,
            topK = 45,
            stopSequences = listOf("foo", "bar"),
            candidateCount = 42,
            responseMimeType = "example/response",
            presencePenalty = 0.6f,
            frequencyPenalty = 0.7f,
          )
      )

    val requestConverter = Conversions().forRequest(request)
    val actualBuilder = requestConverter.generationConfigBuilder()
    with(actualBuilder) {
      assertThat(temperature).isEqualTo(0.5f)
      assertThat(maxOutputTokens).isEqualTo(123)
      assertThat(topP).isEqualTo(23.4f)
      assertThat(topK).isEqualTo(45)
      assertThat(stopSequences).containsExactly("foo", "bar")
      assertThat(candidateCount).isEqualTo(42)
      assertThat(responseMimeType).isEqualTo("example/response")
      assertThat(presencePenalty).isEqualTo(0.6f)
      assertThat(frequencyPenalty).isEqualTo(0.7f)
    }
  }

  @Test
  fun requestConverter_generationConfigBuilder_mapsResponseSchema() {
    // An agent's output schema arrives as the response schema. Without it the request keeps only
    // the JSON MIME type, so the model may answer with any JSON shape.
    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            responseMimeType = "application/json",
            responseSchema =
              Schema(
                type = Type.OBJECT,
                properties =
                  mapOf(
                    "city" to Schema(type = Type.STRING),
                    "population" to Schema(type = Type.INTEGER),
                  ),
                required = listOf("city"),
              ),
          )
      )

    val schema = Conversions().forRequest(request).generationConfigBuilder().responseSchema

    assertThat(schema?.type).isEqualTo("OBJECT")
    assertThat(schema?.properties?.mapValues { it.value.type })
      .containsExactly("city", "STRING", "population", "INTEGER")
    assertThat(schema?.required).containsExactly("city")
  }

  @Test
  fun requestConverter_generationConfigBuilder_freeFormResponseSchema_isLeftOut() {
    // A tool argument with no properties becomes a string carrying JSON, but a response with that
    // schema would be a quoted string. The JSON MIME type alone still asks for an object.
    val freeFormSchemas =
      listOf(
        Schema(type = Type.OBJECT),
        Schema(type = Type.OBJECT, properties = emptyMap()),
        Schema(type = Type.TYPE_UNSPECIFIED),
        Schema(),
      )

    for (schema in freeFormSchemas) {
      val request =
        LlmRequest(
          config =
            GenerateContentConfig(responseMimeType = "application/json", responseSchema = schema)
        )

      val builder = Conversions().forRequest(request).generationConfigBuilder()

      assertWithMessage("responseSchema for $schema").that(builder.responseSchema).isNull()
      assertThat(builder.responseMimeType).isEqualTo("application/json")
    }
  }

  @Test
  fun requestConverter_generationConfigBuilder_nestedFreeFormResponseSchema_isLeftOut() {
    // A nested object with no properties would also become a string carrying JSON, so the model
    // would answer that field with a quoted string that the agent's output schema rejects.
    val freeForm = Schema(type = Type.OBJECT)
    val schemas =
      listOf(
        Schema(
          type = Type.OBJECT,
          properties = mapOf("fruit" to Schema(type = Type.STRING), "counts" to freeForm),
        ),
        Schema(
          type = Type.OBJECT,
          properties =
            mapOf("outer" to Schema(type = Type.OBJECT, properties = mapOf("inner" to Schema()))),
        ),
        Schema(type = Type.ARRAY, items = freeForm),
        Schema(
          type = Type.OBJECT,
          properties =
            mapOf("value" to Schema(anyOf = listOf(Schema(type = Type.STRING), freeForm))),
        ),
      )

    for (schema in schemas) {
      val request =
        LlmRequest(
          config =
            GenerateContentConfig(responseMimeType = "application/json", responseSchema = schema)
        )

      val builder = Conversions().forRequest(request).generationConfigBuilder()

      assertWithMessage("responseSchema for $schema").that(builder.responseSchema).isNull()
      assertThat(builder.responseMimeType).isEqualTo("application/json")
    }
  }

  @Test
  fun requestConverter_generationConfigBuilder_arrayWithoutItemsResponseSchema_isLeftOut() {
    val schemas =
      listOf(
        Schema(type = Type.ARRAY),
        Schema(type = Type.OBJECT, properties = mapOf("values" to Schema(type = Type.ARRAY))),
      )

    for (schema in schemas) {
      val request =
        LlmRequest(
          config =
            GenerateContentConfig(responseMimeType = "application/json", responseSchema = schema)
        )

      val builder = Conversions().forRequest(request).generationConfigBuilder()

      assertWithMessage("responseSchema for $schema").that(builder.responseSchema).isNull()
      assertThat(builder.responseMimeType).isEqualTo("application/json")
    }
  }

  @Test
  fun requestConverter_generationConfigBuilder_nonStringEnumResponseSchema_isLeftOut() {
    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            responseMimeType = "application/json",
            responseSchema =
              Schema(
                type = Type.OBJECT,
                properties =
                  mapOf("rating" to Schema(type = Type.INTEGER, enum = listOf("1", "2", "3"))),
              ),
          )
      )

    val builder = Conversions().forRequest(request).generationConfigBuilder()

    assertThat(builder.responseSchema).isNull()
    assertThat(builder.responseMimeType).isEqualTo("application/json")
  }

  @Test
  fun requestConverter_generationConfigBuilder_nullableIntegerResponseSchema_isKept() {
    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            responseMimeType = "application/json",
            responseSchema =
              Schema(
                type = Type.OBJECT,
                properties =
                  mapOf(
                    "rating" to
                      Schema(anyOf = listOf(Schema(type = Type.INTEGER), Schema(type = Type.NULL)))
                  ),
              ),
          )
      )

    val builder = Conversions().forRequest(request).generationConfigBuilder()
    val rating = builder.responseSchema?.properties?.get("rating")

    assertThat(rating?.type).isEqualTo("INTEGER")
    assertThat(rating?.nullable).isTrue()
    assertThat(builder.responseMimeType).isEqualTo("application/json")
  }

  @Test
  fun requestConverter_generationConfigBuilder_nullOnlyResponseSchemas_areLeftOut() {
    val nullSchema = Schema(type = Type.NULL)
    val nullOnlySchemas = listOf(nullSchema, Schema(anyOf = listOf(nullSchema, nullSchema)))

    for (schema in nullOnlySchemas) {
      val request =
        LlmRequest(
          config =
            GenerateContentConfig(
              responseMimeType = "application/json",
              responseSchema = Schema(type = Type.OBJECT, properties = mapOf("value" to schema)),
            )
        )

      val builder = Conversions().forRequest(request).generationConfigBuilder()

      assertWithMessage("responseSchema for $schema").that(builder.responseSchema).isNull()
      assertThat(builder.responseMimeType).isEqualTo("application/json")
    }
  }

  @Test
  fun requestConverter_generationConfigBuilder_nestedObjectWithProperties_isKept() {
    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            responseMimeType = "application/json",
            responseSchema =
              Schema(
                type = Type.OBJECT,
                properties =
                  mapOf(
                    "counts" to
                      Schema(
                        type = Type.OBJECT,
                        properties = mapOf("apples" to Schema(type = Type.INTEGER)),
                      )
                  ),
              ),
          )
      )

    val schema = Conversions().forRequest(request).generationConfigBuilder().responseSchema
    val counts = schema?.properties?.get("counts")

    assertThat(counts?.type).isEqualTo("OBJECT")
    assertThat(counts?.properties?.mapValues { it.value.type }).containsExactly("apples", "INTEGER")
  }

  @Test
  fun requestConverter_generationConfigBuilder_untypedUnionAndEnumResponseSchemas_areKept() {
    // Neither declares a type or properties, but each has a Firebase shape of its own, so only an
    // object without properties is left out.
    fun responseSchemaFor(schema: Schema) =
      Conversions()
        .forRequest(
          LlmRequest(
            config =
              GenerateContentConfig(responseMimeType = "application/json", responseSchema = schema)
          )
        )
        .generationConfigBuilder()
        .responseSchema

    val union =
      responseSchemaFor(
        Schema(anyOf = listOf(Schema(type = Type.STRING), Schema(type = Type.INTEGER)))
      )
    val enumeration = responseSchemaFor(Schema(enum = listOf("yes", "no")))

    assertThat(union?.anyOf?.map { it.type }).containsExactly("STRING", "INTEGER")
    assertThat(enumeration?.enum).containsExactly("yes", "no")
  }

  @Test
  fun requestConverter_generationConfigBuilder_mapsResponseModalities() {
    val request =
      LlmRequest(config = GenerateContentConfig(responseModalities = listOf("TEXT", "IMAGE")))

    val builder = Conversions().forRequest(request).generationConfigBuilder()

    assertThat(builder.responseModalities)
      .containsExactly(ResponseModality.TEXT, ResponseModality.IMAGE)
      .inOrder()
  }

  @Test
  fun requestConverter_toolConfig_mapsFunctionCallingMode() {
    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            toolConfig =
              ToolConfig(
                functionCallingConfig =
                  FunctionCallingConfig(
                    mode = FunctionCallingConfigMode.ANY,
                    allowedFunctionNames = listOf("getWeather"),
                  )
              )
          )
      )

    val toolConfig = Conversions().forRequest(request).toolConfig()

    assertThat(toolConfig).isNotNull()
  }

  @Test
  fun requestConverter_toolConfig_nullWhenAbsent() {
    val request = LlmRequest(config = GenerateContentConfig())

    assertThat(Conversions().forRequest(request).toolConfig()).isNull()
  }

  // Firebase's FunctionCallingConfig exposes no public fields to assert on, so the supported modes
  // are checked for a non-null result and the unset/unspecified modes for a silent null. VALIDATED
  // is left out: its drop path logs a warning, which the non-Robolectric host android.util.Log stub
  // rejects.
  @Test
  fun toFirebaseFunctionCallingConfig_mapsModes() {
    val conversions = Conversions()

    assertThat(conversions.toFirebaseFunctionCallingConfig(FunctionCallingConfig(mode = null)))
      .isNull()
    assertThat(
        conversions.toFirebaseFunctionCallingConfig(
          FunctionCallingConfig(mode = FunctionCallingConfigMode.MODE_UNSPECIFIED)
        )
      )
      .isNull()
    assertThat(
        conversions.toFirebaseFunctionCallingConfig(
          FunctionCallingConfig(mode = FunctionCallingConfigMode.AUTO)
        )
      )
      .isNotNull()
    assertThat(
        conversions.toFirebaseFunctionCallingConfig(
          FunctionCallingConfig(mode = FunctionCallingConfigMode.NONE)
        )
      )
      .isNotNull()
    assertThat(
        conversions.toFirebaseFunctionCallingConfig(
          FunctionCallingConfig(
            mode = FunctionCallingConfigMode.ANY,
            allowedFunctionNames = listOf("getWeather"),
          )
        )
      )
      .isNotNull()
    assertThat(
        conversions.toFirebaseFunctionCallingConfig(
          FunctionCallingConfig(mode = FunctionCallingConfigMode.ANY)
        )
      )
      .isNotNull()
  }

  @Test
  fun toFirebaseSchema_stringSchema_returnsSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(Schema(type = Type.STRING, description = "a string"))

    assertThat(actualSchema.type).isEqualTo("STRING")
    assertThat(actualSchema.description).isEqualTo("a string")
  }

  @Test
  fun toFirebaseSchema_nullSchema_returnsNullableString() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(Schema(type = Type.NULL, description = "always null"))

    assertThat(actualSchema.type).isEqualTo("STRING")
    assertThat(actualSchema.nullable).isTrue()
  }

  @Test
  fun unsupportedConstraints_formatOnANumber_isReported() {
    // Firebase takes a `format` on a string but has no parameter for one on a number, so `int32`
    // -- the only numeric format the backend accepts -- would otherwise vanish silently.
    val conversions = Conversions()

    val dropped = conversions.unsupportedConstraints(Schema(type = Type.INTEGER, format = "int32"))

    assertThat(dropped).contains("format")
  }

  @Test
  fun unsupportedConstraints_formatOnAString_isNotReported() {
    val conversions = Conversions()

    val dropped =
      conversions.unsupportedConstraints(Schema(type = Type.STRING, format = "date-time"))

    assertThat(dropped).isEmpty()
  }

  @Test
  fun unsupportedConstraints_boundsOnTheWrongType_areReported() {
    val conversions = Conversions()

    val dropped =
      conversions.unsupportedConstraints(
        Schema(type = Type.STRING, minimum = 1.0, maxItems = 3, pattern = "^a$")
      )

    assertThat(dropped).containsAtLeast("minimum", "maxItems", "pattern")
  }

  @Test
  fun unsupportedConstraints_objectPropertyBounds_areReported() {
    // Firebase's object schema has no property-count bounds, so they are always dropped.
    val conversions = Conversions()

    val dropped =
      conversions.unsupportedConstraints(
        Schema(type = Type.OBJECT, minProperties = 1, maxProperties = 5)
      )

    assertThat(dropped).containsAtLeast("minProperties", "maxProperties")
  }

  @Test
  fun unsupportedConstraints_boundsOnTheirOwnType_areNotReported() {
    val conversions = Conversions()

    val dropped =
      conversions.unsupportedConstraints(Schema(type = Type.INTEGER, minimum = 1.0, maximum = 9.0))

    assertThat(dropped).isEmpty()
  }

  @Test
  fun unsupportedConstraints_untypedUnion_reportsWhatTheUnionCannotCarry() {
    // Firebase builds a union from its alternatives alone, so anything it declares about itself
    // has nowhere to go.
    val conversions = Conversions()

    val dropped =
      conversions.unsupportedConstraints(
        Schema(
          anyOf = listOf(Schema(type = Type.STRING)),
          description = "an id",
          title = "Id",
          nullable = true,
        )
      )

    assertThat(dropped).containsAtLeast("description", "title", "nullable")
  }

  @Test
  fun toFirebaseSchema_arrayBoundsPastIntRange_areClamped() {
    val conversions = Conversions()

    val actual =
      conversions.toFirebaseSchema(
        Schema(type = Type.ARRAY, items = Schema(type = Type.STRING), maxItems = 5_000_000_000L)
      )

    assertThat(actual.maxItems).isEqualTo(Int.MAX_VALUE)
  }

  @Test
  fun toFirebaseSchema_objectWithoutProperties_becomesAJsonCarryingString() {
    // `{"type": "object"}` with no properties is how a free-form argument is declared. It used to
    // throw; it must not become `{"type":"OBJECT","properties":{}}` either, because the backend
    // rejects that with "should be non-empty for OBJECT type" and fails the entire request.
    val conversions = Conversions()

    val actualSchema = conversions.toFirebaseSchema(Schema(type = Type.OBJECT, description = "Any"))

    assertThat(actualSchema.type).isEqualTo("STRING")
    assertThat(actualSchema.description).isEqualTo("Any A JSON object, serialized as a string.")
  }

  @Test
  fun toFirebaseSchema_arrayWithoutItems_defaultsItemsToString() {
    val conversions = Conversions()

    val actualSchema = conversions.toFirebaseSchema(Schema(type = Type.ARRAY))

    assertThat(actualSchema.type).isEqualTo("ARRAY")
    assertThat(actualSchema.items?.type).isEqualTo("STRING")
  }

  @Test
  fun toFirebaseSchema_anyOfWithoutType_returnsUnion() {
    // A union carries no type of its own, which used to reach the unsupported-type branch and
    // throw.
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(
        Schema(anyOf = listOf(Schema(type = Type.STRING), Schema(type = Type.INTEGER)))
      )

    assertThat(actualSchema.anyOf).hasSize(2)
    assertThat(actualSchema.anyOf?.map { it.type }).containsExactly("STRING", "INTEGER")
  }

  @Test
  fun toFirebaseSchema_untypedSchema_becomesAJsonCarryingString() {
    // Nothing describes this schema, which is the same open shape as an object with no properties,
    // so it takes the same escape route rather than an empty OBJECT the backend would reject.
    val conversions = Conversions()

    val actualSchema = conversions.toFirebaseSchema(Schema(type = Type.TYPE_UNSPECIFIED))

    assertThat(actualSchema.type).isEqualTo("STRING")
  }

  @Test
  fun toFirebaseSchema_untypedSchemaWithProperties_staysAnObject() {
    // The properties are the only description this schema has, so they are worth keeping -- and a
    // non-empty OBJECT is a shape the backend accepts.
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(Schema(properties = mapOf("name" to Schema(type = Type.STRING))))

    assertThat(actualSchema.type).isEqualTo("OBJECT")
    assertThat(actualSchema.properties).containsKey("name")
  }

  @Test
  fun unsupportedConstraints_structureFieldsOnAUnion_areReported() {
    // A union is built from its alternatives alone, so anything describing a structure beside it
    // is dropped. Nothing said so, which is the one branch the report was missing.
    val conversions = Conversions()

    val unsupported =
      conversions.unsupportedConstraints(
        Schema(
          anyOf = listOf(Schema(type = Type.STRING)),
          properties = mapOf("a" to Schema(type = Type.STRING)),
          items = Schema(type = Type.STRING),
          required = listOf("a"),
        )
      )

    assertThat(unsupported).containsAtLeast("properties", "items", "required")
  }

  @Test
  fun unsupportedConstraints_boundsOnAnEnumeratedInteger_areReported() {
    // `FirebaseSchema.enumeration` takes only values, description, nullability and title, so a
    // bound declared beside an enum is lost however well the type would have carried it. This is
    // the shape GenAI's own `Schema.enum` KDoc uses: apartment numbers as enumerated integers.
    val conversions = Conversions()

    val unsupported =
      conversions.unsupportedConstraints(
        Schema(type = Type.INTEGER, enum = listOf("101", "201"), minimum = 100.0)
      )

    assertThat(unsupported).contains("minimum")
  }

  @Test
  fun unsupportedConstraints_enumFormat_isNotReported() {
    // `enumeration` sets `format = "enum"` itself, so that one spelling survives and reporting it
    // would be a false alarm.
    val conversions = Conversions()

    val unsupported =
      conversions.unsupportedConstraints(
        Schema(type = Type.STRING, format = "enum", enum = listOf("east", "west"))
      )

    assertThat(unsupported).doesNotContain("format")
  }

  @Test
  fun unsupportedConstraints_anotherFormatOnAnEnum_isReported() {
    val conversions = Conversions()

    val unsupported =
      conversions.unsupportedConstraints(
        Schema(type = Type.STRING, format = "date-time", enum = listOf("east", "west"))
      )

    assertThat(unsupported).contains("format")
  }

  @Test
  fun substitutesStringForEnumType_enumOnAnInteger_reportsTheSubstitution() {
    // The bounds are not the only loss: the declared INTEGER reaches the model as a string.
    val conversions = Conversions()

    val substitutes =
      conversions.substitutesStringForEnumType(
        Schema(type = Type.INTEGER, enum = listOf("101", "201"))
      )

    assertThat(substitutes).isTrue()
  }

  @Test
  fun substitutesStringForEnumType_enumOnAString_reportsNothing() {
    val conversions = Conversions()

    val substitutes =
      conversions.substitutesStringForEnumType(
        Schema(type = Type.STRING, enum = listOf("east", "west"))
      )

    assertThat(substitutes).isFalse()
  }

  @Test
  fun dropsUnionForItsType_typeDeclaredBesideAnyOf_dropsTheUnion() {
    // Firebase holds a type or a union, never both, so a schema declaring both resolves to the
    // type. Asserted on the decision rather than on the conversion, because the conversion warns
    // and the Android logging sink is a stub here.
    val conversions = Conversions()

    val drops =
      conversions.dropsUnionForItsType(
        Schema(type = Type.STRING, anyOf = listOf(Schema(type = Type.INTEGER)))
      )

    assertThat(drops).isTrue()
  }

  @Test
  fun dropsUnionForItsType_untypedUnion_keepsTheUnion() {
    val conversions = Conversions()

    val drops =
      conversions.dropsUnionForItsType(Schema(anyOf = listOf(Schema(type = Type.INTEGER))))

    assertThat(drops).isFalse()
  }

  @Test
  fun toFirebaseSchema_constraintFields_reachTheFirebaseSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(
        Schema(
          type = Type.INTEGER,
          description = "a bounded integer",
          nullable = true,
          title = "Count",
          minimum = 1.0,
          maximum = 10.0,
        )
      )

    assertThat(actualSchema.type).isEqualTo("INTEGER")
    assertThat(actualSchema.nullable).isTrue()
    assertThat(actualSchema.title).isEqualTo("Count")
    assertThat(actualSchema.minimum).isEqualTo(1.0)
    assertThat(actualSchema.maximum).isEqualTo(10.0)
  }

  @Test
  fun toFirebaseSchema_arrayBounds_reachTheFirebaseSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(
        Schema(
          type = Type.ARRAY,
          items = Schema(type = Type.STRING),
          title = "Tags",
          minItems = 1,
          maxItems = 5,
        )
      )

    assertThat(actualSchema.type).isEqualTo("ARRAY")
    assertThat(actualSchema.title).isEqualTo("Tags")
    assertThat(actualSchema.minItems).isEqualTo(1)
    assertThat(actualSchema.maxItems).isEqualTo(5)
  }

  @Test
  fun toFirebaseSchema_stringFormat_reachesTheFirebaseSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(Schema(type = Type.STRING, format = "date-time"))

    assertThat(actualSchema.format).isEqualTo("date-time")
  }

  @Test
  fun toFirebaseSchema_numberSchema_returnsSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(Schema(type = Type.NUMBER, description = "a number"))

    assertThat(actualSchema.type).isEqualTo("NUMBER")
    assertThat(actualSchema.description).isEqualTo("a number")
  }

  @Test
  fun toFirebaseSchema_integerSchema_returnsSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(Schema(type = Type.INTEGER, description = "an integer"))

    assertThat(actualSchema.type).isEqualTo("INTEGER")
    assertThat(actualSchema.description).isEqualTo("an integer")
  }

  @Test
  fun toFirebaseSchema_booleanSchema_returnsSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(Schema(type = Type.BOOLEAN, description = "a boolean"))

    assertThat(actualSchema.type).isEqualTo("BOOLEAN")
    assertThat(actualSchema.description).isEqualTo("a boolean")
  }

  @Test
  fun toFirebaseSchema_enumSchema_returnsSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(
        Schema(type = Type.STRING, enum = listOf("A", "B", "C"), description = "an enum")
      )

    assertThat(actualSchema.type).isEqualTo("STRING")
    assertThat(actualSchema.description).isEqualTo("an enum")
    assertThat(actualSchema.enum).containsExactly("A", "B", "C")
  }

  @Test
  fun toFirebaseSchema_objectSchema_returnsSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(
        Schema(
          type = Type.OBJECT,
          properties =
            mapOf(
              "name" to Schema(type = Type.STRING),
              "age" to Schema(type = Type.NUMBER),
              "isStudent" to Schema(type = Type.BOOLEAN),
              "dept" to Schema(enum = listOf("A", "B", "C")),
            ),
          required = listOf("name", "age"),
          description = "an object",
        )
      )

    assertThat(actualSchema.type).isEqualTo("OBJECT")
    assertThat(actualSchema.description).isEqualTo("an object")
    assertThat(actualSchema.properties?.size).isEqualTo(4)
    assertThat(actualSchema.properties?.get("name")?.type).isEqualTo("STRING")
    assertThat(actualSchema.properties?.get("age")?.type).isEqualTo("NUMBER")
    assertThat(actualSchema.properties?.get("isStudent")?.type).isEqualTo("BOOLEAN")
    assertThat(actualSchema.properties?.get("dept")?.enum).containsExactly("A", "B", "C")
    assertThat(actualSchema.required).containsExactly("name", "age")
  }

  @Test
  fun toFirebaseSchema_arraySchema_returnsSchema() {
    val conversions = Conversions()

    val actualSchema =
      conversions.toFirebaseSchema(
        Schema(type = Type.ARRAY, items = Schema(type = Type.STRING), description = "an array")
      )

    assertThat(actualSchema.type).isEqualTo("ARRAY")
    assertThat(actualSchema.description).isEqualTo("an array")
    assertThat(actualSchema.items?.type).isEqualTo("STRING")
  }

  @Test
  fun optionalParameters_emptyRequired_returnsOriginalList() {
    val conversions = Conversions()
    val actual =
      conversions.optionalParameters(
        Schema(properties = mapOf("key" to Schema(type = Type.STRING)))
      )

    assertThat(actual).containsExactly("key")
  }

  @Test
  fun optionalParameters_nonEmptyRequired_performsSubtraction() {
    val conversions = Conversions()
    val actual =
      conversions.optionalParameters(
        Schema(
          properties =
            mapOf("key" to Schema(type = Type.STRING), "key2" to Schema(type = Type.STRING)),
          required = listOf("key"),
        )
      )

    assertThat(actual).containsExactly("key2")
  }

  @Test
  fun optionalParameters_nullSchema_returnsEmptyList() {
    val conversions = Conversions()

    val actual = conversions.optionalParameters(null)

    assertThat(actual).isEmpty()
  }

  @Test
  fun optionalParameters_nullProperties_returnsEmptyList() {
    val conversions = Conversions()

    val actual = conversions.optionalParameters(Schema(type = Type.OBJECT))

    assertThat(actual).isEmpty()
  }

  @Test
  fun optionalParameters_nullRequired_returnsOriginalList() {
    val conversions = Conversions()
    val actual =
      conversions.optionalParameters(
        Schema(properties = mapOf("key" to Schema(type = Type.STRING)))
      )

    assertThat(actual).containsExactly("key")
  }

  private fun FirebaseTool.declaredField(name: String): Any? =
    FirebaseTool::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

  private fun FirebaseTool.populatedFieldNames(): List<String> =
    listOf("googleSearch", "googleMaps", "urlContext", "codeExecution", "functionDeclarations")
      .filter { declaredField(it) != null }

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun toAdkPart_executableCodePart_returnsPart() {
    val conversions = Conversions()
    val firebasePart =
      ExecutableCodePart.createWithThinking(
        language = "PYTHON",
        code = "print(1 + 1)",
        isThought = false,
        thoughtSignature = null,
      )

    val actual = conversions.toAdkPart(firebasePart)

    assertThat(actual)
      .isEqualTo(
        Part(executableCode = ExecutableCode(code = "print(1 + 1)", language = Language.PYTHON))
      )
  }

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun toAdkPart_executableCodePart_unknownLanguage_fallsBackToUnspecified() {
    val conversions = Conversions()
    val firebasePart =
      ExecutableCodePart.createWithThinking(
        language = "RUST",
        code = "fn main() {}",
        isThought = false,
        thoughtSignature = null,
      )

    val actual = conversions.toAdkPart(firebasePart)

    assertThat(actual.executableCode)
      .isEqualTo(ExecutableCode(code = "fn main() {}", language = Language.LANGUAGE_UNSPECIFIED))
  }

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun toAdkPart_executableCodePart_preservesThoughtAndSignature() {
    val conversions = Conversions()
    val firebasePart =
      ExecutableCodePart.createWithThinking(
        language = "PYTHON",
        code = "x = 2",
        isThought = true,
        thoughtSignature = "AQID",
      )

    val actual = conversions.toAdkPart(firebasePart)

    assertThat(actual.executableCode)
      .isEqualTo(ExecutableCode(code = "x = 2", language = Language.PYTHON))
    assertThat(actual.thought).isTrue()
    assertThat(actual.thoughtSignature).isEqualTo(byteArrayOf(1, 2, 3))
  }

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun toAdkPart_codeExecutionResultPart_returnsPartForKnownOutcomes() {
    val conversions = Conversions()
    val cases =
      listOf(
        "OUTCOME_OK" to Outcome.OUTCOME_OK,
        "OUTCOME_FAILED" to Outcome.OUTCOME_FAILED,
        "OUTCOME_DEADLINE_EXCEEDED" to Outcome.OUTCOME_DEADLINE_EXCEEDED,
      )
    for ((rawOutcome, expectedOutcome) in cases) {
      val firebasePart =
        CodeExecutionResultPart.createWithThinking(
          outcome = rawOutcome,
          output = "out",
          isThought = false,
          thoughtSignature = null,
        )

      val actual = conversions.toAdkPart(firebasePart)

      assertThat(actual)
        .isEqualTo(
          Part(codeExecutionResult = CodeExecutionResult(outcome = expectedOutcome, output = "out"))
        )
    }
  }

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun toAdkPart_codeExecutionResultPart_unknownOutcome_fallsBackToUnspecified() {
    val conversions = Conversions()
    val firebasePart =
      CodeExecutionResultPart.createWithThinking(
        outcome = "OUTCOME_FUTURE",
        output = "mystery",
        isThought = false,
        thoughtSignature = null,
      )

    val actual = conversions.toAdkPart(firebasePart)

    assertThat(actual.codeExecutionResult)
      .isEqualTo(CodeExecutionResult(outcome = Outcome.OUTCOME_UNSPECIFIED, output = "mystery"))
  }

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun toAdkPart_codeExecutionResultPart_preservesThoughtAndSignature() {
    val conversions = Conversions()
    val firebasePart =
      CodeExecutionResultPart.createWithThinking(
        outcome = "OUTCOME_OK",
        output = "42",
        isThought = true,
        thoughtSignature = "AQID",
      )

    val actual = conversions.toAdkPart(firebasePart)

    assertThat(actual.codeExecutionResult)
      .isEqualTo(CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "42"))
    assertThat(actual.thought).isTrue()
    assertThat(actual.thoughtSignature).isEqualTo(byteArrayOf(1, 2, 3))
  }

  @Test
  fun executableCode_roundTripsWithThinking() {
    val conversions = Conversions()
    val adkPart =
      Part(
        executableCode = ExecutableCode(code = "print('hi')", language = Language.PYTHON, id = "1"),
        thought = true,
        thoughtSignature = byteArrayOf(1, 2, 3),
      )

    val firebasePart = conversions.toFirebasePart(adkPart)
    assertThat(firebasePart).isInstanceOf(ExecutableCodePart::class.java)
    val codePart = firebasePart as ExecutableCodePart
    assertThat(codePart.language).isEqualTo("PYTHON")
    assertThat(codePart.code).isEqualTo("print('hi')")
    assertThat(codePart.isThought).isTrue()
    assertThat(codePart.thoughtSignature).isEqualTo("AQID")

    val roundTripped = conversions.toAdkPart(codePart)
    assertThat(roundTripped.executableCode)
      .isEqualTo(ExecutableCode(code = "print('hi')", language = Language.PYTHON, id = null))
    assertThat(roundTripped.thought).isTrue()
    assertThat(roundTripped.thoughtSignature).isEqualTo(byteArrayOf(1, 2, 3))
  }

  @Test
  fun toFirebasePart_executableCode_nullFields_usesDefaults() {
    val conversions = Conversions()
    val adkPart = Part(executableCode = ExecutableCode())

    val codePart = conversions.toFirebasePart(adkPart) as ExecutableCodePart

    assertThat(codePart.language).isEqualTo("LANGUAGE_UNSPECIFIED")
    assertThat(codePart.code).isEmpty()
    assertThat(codePart.isThought).isFalse()
    assertThat(codePart.thoughtSignature).isNull()
  }

  @Test
  fun codeExecutionResult_roundTripsWithThinking() {
    val conversions = Conversions()
    val adkPart =
      Part(
        codeExecutionResult =
          CodeExecutionResult(outcome = Outcome.OUTCOME_FAILED, output = "err", id = "1"),
        thought = true,
        thoughtSignature = byteArrayOf(9, 8, 7),
      )

    val firebasePart = conversions.toFirebasePart(adkPart)
    assertThat(firebasePart).isInstanceOf(CodeExecutionResultPart::class.java)
    val resultPart = firebasePart as CodeExecutionResultPart
    assertThat(resultPart.outcome).isEqualTo("OUTCOME_FAILED")
    assertThat(resultPart.output).isEqualTo("err")
    assertThat(resultPart.isThought).isTrue()
    assertThat(resultPart.thoughtSignature).isEqualTo("CQgH")

    val roundTripped = conversions.toAdkPart(resultPart)
    assertThat(roundTripped.codeExecutionResult)
      .isEqualTo(CodeExecutionResult(outcome = Outcome.OUTCOME_FAILED, output = "err", id = null))
    assertThat(roundTripped.thought).isTrue()
    assertThat(roundTripped.thoughtSignature).isEqualTo(byteArrayOf(9, 8, 7))
  }

  @Test
  fun toFirebasePart_codeExecutionResult_nullFields_usesDefaults() {
    val conversions = Conversions()
    val adkPart = Part(codeExecutionResult = CodeExecutionResult())

    val resultPart = conversions.toFirebasePart(adkPart) as CodeExecutionResultPart

    assertThat(resultPart.outcome).isEqualTo("OUTCOME_UNSPECIFIED")
    assertThat(resultPart.output).isEmpty()
    assertThat(resultPart.isThought).isFalse()
    assertThat(resultPart.thoughtSignature).isNull()
  }

  @Test
  fun toFirebaseContent_keepsUnsignedCodeExecutionParts() {
    val conversions = Conversions()
    val content =
      Content(
        role = Role.MODEL,
        parts =
          listOf(
            Part(executableCode = ExecutableCode(code = "1 + 1", language = Language.PYTHON)),
            Part(
              codeExecutionResult = CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "2")
            ),
          ),
      )

    val firebaseContent = conversions.toFirebaseContent(content)

    assertThat(firebaseContent.parts).hasSize(2)
    assertThat(firebaseContent.parts[0]).isInstanceOf(ExecutableCodePart::class.java)
    assertThat(firebaseContent.parts[1]).isInstanceOf(CodeExecutionResultPart::class.java)
  }

  @Test
  fun toFirebaseContent_keepsSignedCodeExecutionParts() {
    val conversions = Conversions()
    val content =
      Content(
        role = Role.MODEL,
        parts =
          listOf(
            Part(
              executableCode = ExecutableCode(code = "1 + 1", language = Language.PYTHON),
              thoughtSignature = byteArrayOf(1, 2, 3),
            ),
            Part(
              codeExecutionResult = CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "2"),
              thoughtSignature = byteArrayOf(9, 8, 7),
            ),
          ),
      )

    val firebaseContent = conversions.toFirebaseContent(content)

    assertThat(firebaseContent.parts).hasSize(2)
    val codePart = firebaseContent.parts[0] as ExecutableCodePart
    assertThat(codePart.code).isEqualTo("1 + 1")
    assertThat(codePart.thoughtSignature).isEqualTo("AQID")
    val resultPart = firebaseContent.parts[1] as CodeExecutionResultPart
    assertThat(resultPart.output).isEqualTo("2")
    assertThat(resultPart.thoughtSignature).isEqualTo("CQgH")
  }

  @OptIn(PublicPreviewAPI::class)
  @Test
  fun firebaseThoughtSignature_returnsSignatureForImageAndCodeExecutionParts() {
    assertThat(Conversions.firebaseThoughtSignature(ImagePart(mock<Bitmap>()))).isNull()
    assertThat(
        Conversions.firebaseThoughtSignature(
          ImagePart.createWithThinking(mock<Bitmap>(), null, false, "AQID")
        )
      )
      .isEqualTo("AQID")
    assertThat(
        Conversions.firebaseThoughtSignature(
          ExecutableCodePart.createWithThinking("PYTHON", "x", false, "CQgH")
        )
      )
      .isEqualTo("CQgH")
    assertThat(
        Conversions.firebaseThoughtSignature(
          CodeExecutionResultPart.createWithThinking("OUTCOME_OK", "1", false, "BAUG")
        )
      )
      .isEqualTo("BAUG")
  }

  @Test
  fun toAdkPart_imagePart_recycledBitmap_throwsIllegalStateException() {
    val conversions = Conversions()
    val recycledBitmap = mock<Bitmap> { on { isRecycled } doReturn true }

    assertFailsWith<IllegalStateException> { conversions.toAdkPart(ImagePart(recycledBitmap)) }
  }

  @Test
  fun toAdkPart_imagePart_compressReturnsFalse_throwsIllegalStateException() {
    val conversions = Conversions()
    // Mockito defaults give isRecycled == false and compress(...) == false.
    val bitmap = mock<Bitmap>()

    assertFailsWith<IllegalStateException> { conversions.toAdkPart(ImagePart(bitmap)) }
  }

  @Test
  fun toFirebaseTools_emptyTool_throwsIllegalArgumentException() {
    val conversions = Conversions()

    assertFailsWith<IllegalArgumentException> { conversions.toFirebaseTools(Tool()) }
  }

  @Test
  fun toFirebaseTools_standaloneTools_returnsSingleFirebaseTool() {
    val conversions = Conversions()
    val declaration = FunctionDeclaration(name = "get_weather", description = "Gets weather")
    val cases =
      listOf(
        Tool(googleSearch = GoogleSearch()) to "googleSearch",
        Tool(googleMaps = GoogleMaps()) to "googleMaps",
        Tool(urlContext = UrlContext()) to "urlContext",
        Tool(codeExecution = ToolCodeExecution()) to "codeExecution",
        Tool(functionDeclarations = listOf(declaration)) to "functionDeclarations",
      )

    for ((tool, expectedField) in cases) {
      val result = conversions.toFirebaseTools(tool)
      assertThat(result).hasSize(1)
      assertThat(result.single().populatedFieldNames()).containsExactly(expectedField)
    }
  }

  @Test
  fun toFirebaseTools_multiFieldTool_flattensInDeterministicOrder() {
    val conversions = Conversions()
    val declaration = FunctionDeclaration(name = "lookup", description = "Looks up data")
    val tool =
      Tool(
        functionDeclarations = listOf(declaration),
        googleSearch = GoogleSearch(),
        googleMaps = GoogleMaps(),
        urlContext = UrlContext(),
        codeExecution = ToolCodeExecution(),
      )

    val result = conversions.toFirebaseTools(tool)

    assertThat(result.map { it.populatedFieldNames().single() })
      .containsExactly(
        "googleSearch",
        "googleMaps",
        "urlContext",
        "codeExecution",
        "functionDeclarations",
      )
      .inOrder()
  }

  @Test
  fun toFirebaseTools_emptyFunctionDeclarationsAlone_returnsEmptyList() {
    val conversions = Conversions()

    assertThat(conversions.toFirebaseTools(Tool(functionDeclarations = emptyList()))).isEmpty()
  }

  @Test
  fun toFirebaseTools_emptyFunctionDeclarationsWithGoogleSearch_omitsEmptyDeclarations() {
    val conversions = Conversions()

    val result =
      conversions.toFirebaseTools(
        Tool(googleSearch = GoogleSearch(), functionDeclarations = emptyList())
      )

    assertThat(result).hasSize(1)
    assertThat(result.single().populatedFieldNames()).containsExactly("googleSearch")
  }

  @Test
  fun toFirebaseTools_retrievalUnderPlainJunit4_returnsEmptyList() {
    val conversions = Conversions()

    assertThat(conversions.toFirebaseTools(Tool(retrieval = Retrieval()))).isEmpty()
  }

  @Test
  fun requestConverter_tools_flattensMultipleToolsAndPreservesNull() {
    val conversions = Conversions()
    assertThat(conversions.forRequest(LlmRequest()).tools()).isNull()

    val request =
      LlmRequest(
        config =
          GenerateContentConfig(
            tools =
              listOf(
                Tool(googleSearch = GoogleSearch(), urlContext = UrlContext()),
                Tool(codeExecution = ToolCodeExecution()),
              )
          )
      )

    val result = conversions.forRequest(request).tools()
    assertThat(result?.map { it.populatedFieldNames().single() })
      .containsExactly("googleSearch", "urlContext", "codeExecution")
      .inOrder()
  }

  @Test
  fun toolSerializer_fieldCount_matchesToFirebaseTools() {
    assertEquals(6, Tool.serializer().descriptor.elementsCount)
  }
}
