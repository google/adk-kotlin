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

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.adk.kt.mlkit.GenaiPromptConversions.buildLlmResponse
import com.google.adk.kt.mlkit.GenaiPromptConversions.includeThoughts
import com.google.adk.kt.mlkit.GenaiPromptConversions.selectThoughtText
import com.google.adk.kt.mlkit.GenaiPromptConversions.toGenerateContentRequest
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FileData
import com.google.adk.kt.types.FinishReason
import com.google.adk.kt.types.FunctionCall as AdkFunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart as AdkFunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.GoogleSearch
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.ThinkingLevel
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.Type
import com.google.common.truth.Truth.assertThat
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.common.FunctionCall as MlKitFunctionCall
import com.google.mlkit.genai.prompt.Candidate.FinishReason as MlKitFinishReason
import com.google.mlkit.genai.prompt.Content as MlKitContent
import com.google.mlkit.genai.prompt.FunctionCallPart
import com.google.mlkit.genai.prompt.FunctionResponsePart
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.schema.tools.FunctionType
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

/**
 * Tests for the ML Kit request/response conversions: per-turn roles, text, images, config, tools,
 * function calls and responses, thinking, and response mapping.
 */
@RunWith(AndroidJUnit4::class)
class GenaiPromptConversionsTest {
  private lateinit var imageUri: Uri

  private val imageBytes: ByteArray = run {
    val testBitmap = Bitmap.createBitmap(intArrayOf(1, 2, 3, 4), 1, 1, Bitmap.Config.ARGB_8888)
    val bytes = ByteArrayOutputStream()
    testBitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
    bytes.toByteArray()
  }

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    MlKitContext.initializeIfNeeded(context)
    val file = File(context.cacheDir, "test-image.png")
    context.assets.open("test-image.png").use { input ->
      file.outputStream().use { output -> input.copyTo(output) }
    }
    imageUri = file.toUri()
  }

  @Test
  fun toGenerateContentRequest_textOnly_success() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts = listOf(Part(text = "Hello World"), Part(text = "Another text")),
            )
          )
      )

    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstTextPart.textString)
      .isEqualTo("Hello World\n\nAnother text")
    assertThat(generateContentRequest.firstImagePart).isNull()
  }

  @Ignore("throws java.lang.VerifyError")
  fun toGenerateContentRequest_textAndImage_success() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts =
                listOf(
                  Part(text = "Hello World"),
                  Part(text = "Another text"),
                  Part(inlineData = Blob(mimeType = "image/png", data = imageBytes)),
                ),
            )
          )
      )
    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstTextPart.textString)
      .isEqualTo("Hello World\n\nAnother text")
    assertThat(generateContentRequest.firstImagePart?.bitmap).isNotNull()
  }

  @Ignore("throws java.lang.VerifyError")
  fun toGenerateContentRequest_textAndFileUriImage_success() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts =
                listOf(
                  Part(text = "Hello World"),
                  Part(text = "Another text"),
                  Part(fileData = FileData(mimeType = "image/png", fileUri = imageUri.toString())),
                ),
            )
          )
      )
    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstTextPart.textString)
      .isEqualTo("Hello World\n\nAnother text")
    assertThat(generateContentRequest.firstImagePart?.bitmap).isNotNull()
  }

  @Ignore("throws java.lang.VerifyError")
  fun toGenerateContentRequest_imageOnly_success() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts = listOf(Part(inlineData = Blob(mimeType = "image/png", data = imageBytes))),
            )
          )
      )
    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstTextPart.textString).isEmpty()
    assertThat(generateContentRequest.firstImagePart?.bitmap).isNotNull()
  }

  @Ignore("throws java.lang.VerifyError")
  fun toGenerateContentRequest_fileUriImageOnly_success() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts =
                listOf(
                  Part(fileData = FileData(mimeType = "image/png", fileUri = imageUri.toString()))
                ),
            )
          )
      )
    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstTextPart.textString).isEmpty()
    assertThat(generateContentRequest.firstImagePart?.bitmap).isNotNull()
  }

  @Ignore("throws java.lang.VerifyError")
  fun toGenerateContentRequest_multipleImages_success() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts =
                listOf(
                  Part(inlineData = Blob(mimeType = "image/png", data = imageBytes)),
                  Part(fileData = FileData(mimeType = "image/png", fileUri = imageUri.toString())),
                ),
            )
          )
      )
    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstImagePart?.bitmap).isNotNull()
    // All images are sent; the first one is the 1x1 inline image.
    assertThat(generateContentRequest.firstImagePart?.width).isEqualTo(1)
    assertThat(generateContentRequest.firstImagePart?.height).isEqualTo(1)
  }

  @Test
  fun toGenerateContentRequest_textAndSystemInstruction_usesSystemInstructionField() {
    val request =
      LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(text = "Hello World")))),
        config =
          GenerateContentConfig(
            systemInstruction =
              Content(
                parts =
                  listOf(
                    Part(text = "Test system instruction"),
                    Part(text = "Another system instruction"),
                  )
              )
          ),
      )
    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstTextPart.textString).isEqualTo("Hello World")
    assertThat(generateContentRequest.firstImagePart).isNull()
    assertThat(generateContentRequest.systemInstruction?.textString)
      .isEqualTo("Test system instruction\n\nAnother system instruction")
  }

  @Ignore("throws java.lang.VerifyError")
  fun toGenerateContentRequest_textAndSystemInstructionAndImage_keepsInstructionSeparate() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts =
                listOf(
                  Part(text = "Hello World"),
                  Part(text = "Another text"),
                  Part(inlineData = Blob(mimeType = "image/png", data = imageBytes)),
                ),
            )
          ),
        config =
          GenerateContentConfig(
            systemInstruction =
              Content(
                parts =
                  listOf(
                    Part(text = "Test prompt prefix"),
                    Part(text = "Another system instruction"),
                  )
              )
          ),
      )
    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstTextPart.textString)
      .isEqualTo("Hello World\n\nAnother text")
    assertThat(generateContentRequest.systemInstruction?.textString)
      .isEqualTo("Test prompt prefix\n\nAnother system instruction")
    assertThat(generateContentRequest.firstImagePart?.bitmap).isNotNull()
  }

  @Test
  fun toGenerateContentRequest_configValues_success() {
    val request =
      LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(text = "Hello World")))),
        config =
          GenerateContentConfig(
            temperature = 0.5f,
            topK = 40,
            candidateCount = 1,
            maxOutputTokens = 100,
          ),
      )

    val generateContentRequest = request.toGenerateContentRequest()

    assertThat(generateContentRequest.temperature).isEqualTo(0.5f)
    assertThat(generateContentRequest.topK).isEqualTo(40)
    assertThat(generateContentRequest.candidateCount).isEqualTo(1)
    assertThat(generateContentRequest.maxOutputTokens).isEqualTo(100)
  }

  @Test
  fun toGenerateContentRequest_singleTurn_noRoleMarker() {
    val request =
      LlmRequest(contents = listOf(Content(role = "user", parts = listOf(Part(text = "Hello")))))

    val generateContentRequest = request.toGenerateContentRequest()

    val texts = generateContentRequest.texts
    assertThat(texts).containsExactly("Hello")
    // Single-turn requests get no default multi-turn system instruction.
    assertThat(generateContentRequest.systemInstruction).isNull()
  }

  /**
   * A thought from an earlier turn is the model's private reasoning, so it never goes back to the
   * model - it would otherwise be replayed inside the `[model]:` turn.
   */
  @Test
  fun toGenerateContentRequest_historyWithThought_dropsTheThought() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "How much?"))),
            Content(
              role = "model",
              parts =
                listOf(
                  Part(text = "the shop charges 5 for 3", thought = true),
                  Part(text = "20 dollars"),
                ),
            ),
            Content(role = "user", parts = listOf(Part(text = "And for six?"))),
          )
      )

    val texts = request.toGenerateContentRequest().texts

    assertThat(texts)
      .containsExactly("[user]: How much?", "[model]: 20 dollars", "[user]: And for six?")
      .inOrder()
  }

  /** A turn that is nothing but a thought contributes no content at all. */
  @Test
  fun toGenerateContentRequest_historyWithThoughtOnlyTurn_dropsTheTurn() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "How much?"))),
            Content(role = "model", parts = listOf(Part(text = "reasoning", thought = true))),
          )
      )

    val texts = request.toGenerateContentRequest().texts

    assertThat(texts).containsExactly("[user]: How much?")
  }

  @Test
  fun toGenerateContentRequest_multiTurn_addsRoleMarkers() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "Hello"))),
            Content(role = "model", parts = listOf(Part(text = "Hi there"))),
            Content(role = "user", parts = listOf(Part(text = "How are you?"))),
          )
      )

    val generateContentRequest = request.toGenerateContentRequest()

    val texts = generateContentRequest.texts
    assertThat(texts)
      .containsExactly("[user]: Hello", "[model]: Hi there", "[user]: How are you?")
      .inOrder()
  }

  @Test
  fun toGenerateContentRequest_multiTurn_groupsTextPartsUnderSingleRoleMarker() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "Hi"))),
            Content(
              role = "model",
              parts = listOf(Part(text = "First line"), Part(text = "Second line")),
            ),
          )
      )

    val texts = request.toGenerateContentRequest().texts
    // A turn's text parts are joined with "\n\n" and carry a single leading role marker.
    assertThat(texts).containsExactly("[user]: Hi", "[model]: First line\n\nSecond line").inOrder()
  }

  @Test
  fun toGenerateContentRequest_multiTurn_nullRole_defaultsToUserMarker() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(parts = listOf(Part(text = "First"))),
            Content(role = "model", parts = listOf(Part(text = "Second"))),
          )
      )

    val texts = request.toGenerateContentRequest().texts
    assertThat(texts).containsExactly("[user]: First", "[model]: Second").inOrder()
  }

  @Test
  fun toGenerateContentRequest_multiTurn_addsDefaultSystemInstruction() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "Hello"))),
            Content(role = "model", parts = listOf(Part(text = "Hi there"))),
          )
      )

    val systemInstruction = request.toGenerateContentRequest().systemInstruction?.textString

    assertThat(systemInstruction).contains("Never write a marker yourself")
    assertThat(systemInstruction).contains("Write only your own reply")
  }

  @Test
  fun toGenerateContentRequest_multiTurn_combinesWithUserSystemInstruction() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "Hello"))),
            Content(role = "model", parts = listOf(Part(text = "Hi there"))),
          ),
        config =
          GenerateContentConfig(
            systemInstruction = Content(parts = listOf(Part(text = "Be concise.")))
          ),
      )

    val systemInstruction = request.toGenerateContentRequest().systemInstruction?.textString

    assertThat(systemInstruction).contains("Never write a marker yourself")
    // The caller's instruction comes last, so it is not overridden by the default guidance.
    assertThat(systemInstruction).endsWith("\n\nBe concise.")
  }

  @Test
  fun toGenerateContentRequest_withTools_multiTurn_setsRoles() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "Hello"))),
            Content(role = "model", parts = listOf(Part(text = "Hi there"))),
            Content(role = "user", parts = listOf(Part(text = "How are you?"))),
          )
      )

    val generateContentRequest = request.withTool().toGenerateContentRequest()

    assertThat(generateContentRequest.contents.map { it.role })
      .containsExactly(MlKitContent.Role.USER, MlKitContent.Role.MODEL, MlKitContent.Role.USER)
      .inOrder()
    assertThat(generateContentRequest.texts)
      .containsExactly("Hello", "Hi there", "How are you?")
      .inOrder()
    assertThat(generateContentRequest.systemInstruction).isNull()
  }

  @Test
  fun toGenerateContentRequest_withTools_multiTurn_groupsTextParts() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "Hi"))),
            Content(
              role = "model",
              parts = listOf(Part(text = "First line"), Part(text = "Second line")),
            ),
          )
      )

    val generateContentRequest = request.withTool().toGenerateContentRequest()

    assertThat(generateContentRequest.contents[0].parts.map { (it as TextPart).textString })
      .containsExactly("Hi")
    assertThat(generateContentRequest.contents[1].parts.map { (it as TextPart).textString })
      .containsExactly("First line\n\nSecond line")
  }

  @Test
  fun toGenerateContentRequest_withTools_multiTurn_nullRole_defaultsToUser() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(parts = listOf(Part(text = "First"))),
            Content(role = "model", parts = listOf(Part(text = "Second"))),
          )
      )

    val generateContentRequest = request.withTool().toGenerateContentRequest()
    assertThat(generateContentRequest.contents.map { it.role })
      .containsExactly(MlKitContent.Role.USER, MlKitContent.Role.MODEL)
      .inOrder()
  }

  /** Multi-turn requests carry the caller's system instruction unchanged, with nothing added. */
  @Test
  fun toGenerateContentRequest_withTools_multiTurn_keepsOnlyTheUserSystemInstruction() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "user", parts = listOf(Part(text = "Hello"))),
            Content(role = "model", parts = listOf(Part(text = "Hi there"))),
          ),
        config =
          GenerateContentConfig(
            systemInstruction = Content(parts = listOf(Part(text = "Be concise.")))
          ),
      )

    val generateContentRequest = request.withTool().toGenerateContentRequest()

    assertThat(generateContentRequest.systemInstruction?.textString).isEqualTo("Be concise.")
  }

  @Test
  fun toGenerateContentRequest_withTools_systemRole_sendsUserTurn() {
    val request =
      LlmRequest(
        contents =
          listOf(Content(role = "system", parts = listOf(Part(text = "System instruction"))))
      )

    val content = request.withTool().toGenerateContentRequest().contents.single()

    assertThat(content.role).isEqualTo(MlKitContent.Role.USER)
    assertThat(content.parts).containsExactly(TextPart("System instruction"))
  }

  /** Builds a minimal request carrying [thinkingConfig] and converts it. */
  private fun thinkingRequest(thinkingConfig: ThinkingConfig?) =
    LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(text = "Hello World")))),
        config = GenerateContentConfig(thinkingConfig = thinkingConfig),
      )
      .toGenerateContentRequest()

  /** Without a thinking config the request explicitly disables thinking. */
  @Test
  fun toGenerateContentRequest_noThinkingConfig_disablesThinking() {
    assertThat(thinkingRequest(null).enableThinking).isFalse()
  }

  /** Asking for a thinking config at all is enough to turn thinking on. */
  @Test
  fun toGenerateContentRequest_emptyThinkingConfig_enablesThinking() {
    assertThat(thinkingRequest(ThinkingConfig()).enableThinking).isTrue()
  }

  @Test
  fun toGenerateContentRequest_includeThoughts_enablesThinking() {
    assertThat(thinkingRequest(ThinkingConfig(includeThoughts = true)).enableThinking).isTrue()
  }

  /** A zero budget is genai's encoding of DISABLED. */
  @Test
  fun toGenerateContentRequest_zeroThinkingBudget_disablesThinking() {
    assertThat(thinkingRequest(ThinkingConfig(thinkingBudget = 0)).enableThinking).isFalse()
  }

  /** A zero budget wins over a request for thoughts: there is nothing to think about. */
  @Test
  fun toGenerateContentRequest_zeroThinkingBudgetWithIncludeThoughts_disablesThinking() {
    val config = ThinkingConfig(thinkingBudget = 0, includeThoughts = true)

    assertThat(thinkingRequest(config).enableThinking).isFalse()
  }

  /** -1 is genai's AUTOMATIC, which ML Kit expresses as simply on. */
  @Test
  fun toGenerateContentRequest_automaticThinkingBudget_enablesThinking() {
    assertThat(thinkingRequest(ThinkingConfig(thinkingBudget = -1)).enableThinking).isTrue()
  }

  /** ML Kit has no token budget, so a positive one still just turns thinking on. */
  @Test
  fun toGenerateContentRequest_positiveThinkingBudget_enablesThinking() {
    assertThat(thinkingRequest(ThinkingConfig(thinkingBudget = 2048)).enableThinking).isTrue()
  }

  /** ML Kit has no thinking level, so any level still just turns thinking on. */
  @Test
  fun toGenerateContentRequest_thinkingLevel_enablesThinking() {
    val config = ThinkingConfig(thinkingLevel = ThinkingLevel.HIGH)

    assertThat(thinkingRequest(config).enableThinking).isTrue()
  }

  /** An unspecified level is not a level, so it is neither honored nor reported as unsupported. */
  @Test
  fun toGenerateContentRequest_unspecifiedThinkingLevel_enablesThinking() {
    val config = ThinkingConfig(thinkingLevel = ThinkingLevel.THINKING_LEVEL_UNSPECIFIED)

    assertThat(thinkingRequest(config).enableThinking).isTrue()
  }

  /**
   * The gate itself, not just the flag that feeds it: with the thoughts declined nothing is
   * surfaced however many the model returned. This is the mirror's only coverage of that branch,
   * since Gradle cannot build a thought-bearing ML Kit response.
   */
  @Test
  fun selectThoughtText_thoughtsDeclined_returnsNull() {
    assertThat(
        selectThoughtText(listOf("counting things"), candidateCount = 1, includeThoughts = false)
      )
      .isNull()
  }

  @Test
  fun selectThoughtText_thoughtsRequested_returnsTheThought() {
    assertThat(
        selectThoughtText(listOf("counting things"), candidateCount = 1, includeThoughts = true)
      )
      .isEqualTo("counting things")
  }

  /** Attaching another candidate's reasoning to this answer would be worse than attaching none. */
  @Test
  fun selectThoughtText_severalThoughts_returnsNull() {
    val thoughts = listOf("first thought", "second thought")

    assertThat(selectThoughtText(thoughts, candidateCount = 1, includeThoughts = true)).isNull()
  }

  /** AI Core leaves its channel name on the first line; it is not part of the reasoning. */
  @Test
  fun selectThoughtText_channelHeader_isStripped() {
    val thought = "thought\nLet B be the cost of the bat."

    assertThat(selectThoughtText(listOf(thought), candidateCount = 1, includeThoughts = true))
      .isEqualTo("Let B be the cost of the bat.")
  }

  /** Reasoning that merely opens with the word is left alone. */
  @Test
  fun selectThoughtText_thoughtWordInProse_isKept() {
    val thought = "thought about it for a while.\nThen decided."

    assertThat(selectThoughtText(listOf(thought), candidateCount = 1, includeThoughts = true))
      .isEqualTo(thought)
  }

  /** One thought but several candidates is the same unknowable pairing, so nothing is surfaced. */
  @Test
  fun selectThoughtText_oneThoughtSeveralCandidates_returnsNull() {
    val thoughts = listOf("the reasoning")

    assertThat(selectThoughtText(thoughts, candidateCount = 3, includeThoughts = true)).isNull()
  }

  /** An empty thought is nothing to show. */
  @Test
  fun selectThoughtText_emptyThought_returnsNull() {
    assertThat(selectThoughtText(listOf(""), candidateCount = 1, includeThoughts = true)).isNull()
  }

  @Test
  fun selectThoughtText_noThoughts_returnsNull() {
    assertThat(selectThoughtText(emptyList(), candidateCount = 1, includeThoughts = true)).isNull()
  }

  /**
   * Whether the caller wants the thoughts back is read straight off the config. The response side
   * of the gate needs a fabricated ML Kit response, which the public artifact cannot build.
   */
  @Test
  fun includeThoughts_requestedOnThinkingConfig_isTrue() {
    val request =
      LlmRequest(
        config = GenerateContentConfig(thinkingConfig = ThinkingConfig(includeThoughts = true))
      )

    assertThat(request.includeThoughts()).isTrue()
  }

  @Test
  fun includeThoughts_declinedOnThinkingConfig_isFalse() {
    val request =
      LlmRequest(
        config = GenerateContentConfig(thinkingConfig = ThinkingConfig(includeThoughts = false))
      )

    assertThat(request.includeThoughts()).isFalse()
  }

  /** Thinking may still be on via the budget; that alone does not ask for the thoughts. */
  @Test
  fun includeThoughts_thinkingConfigWithoutTheFlag_isFalse() {
    val request =
      LlmRequest(
        config = GenerateContentConfig(thinkingConfig = ThinkingConfig(thinkingBudget = -1))
      )

    assertThat(request.includeThoughts()).isFalse()
  }

  @Test
  fun includeThoughts_noThinkingConfig_isFalse() {
    assertThat(LlmRequest().includeThoughts()).isFalse()
  }

  /** A thought part that also carries a call must hide the reasoning and keep the call. */
  @Test
  fun toGenerateContentRequest_thoughtPartWithCallAndText_keepsCallHidesText() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "model",
              parts =
                listOf(
                  Part(
                    text = "private reasoning",
                    functionCall = AdkFunctionCall(name = "test_tool", args = emptyMap()),
                    thought = true,
                  )
                ),
            )
          )
      )

    val parts = request.toGenerateContentRequest().contents.flatMap { it.parts }
    assertThat(parts.filterIsInstance<FunctionCallPart>()).hasSize(1)
    assertThat(parts.filterIsInstance<TextPart>().joinToString("") { it.textString })
      .doesNotContain("private reasoning")
  }

  /** A call the model still expects back survives the thought flag, as core does. */
  @Test
  fun toGenerateContentRequest_thoughtMarkedFunctionCall_keepsIt() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "model",
              parts =
                listOf(
                  Part(
                    functionCall = AdkFunctionCall(name = "test_tool", args = emptyMap()),
                    thought = true,
                  )
                ),
            )
          )
      )

    val parts = request.toGenerateContentRequest().contents.flatMap { it.parts }
    assertThat(parts.filterIsInstance<FunctionCallPart>()).hasSize(1)
  }

  /** An image marked as a thought is reasoning too, so it is dropped like any other thought. */
  @Test
  fun toGenerateContentRequest_thoughtMarkedImage_isDropped() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "model",
              parts =
                listOf(
                  Part(inlineData = Blob(mimeType = "image/png", data = imageBytes), thought = true)
                ),
            )
          )
      )

    val parts = request.toGenerateContentRequest().contents.flatMap { it.parts }
    assertThat(parts.filterIsInstance<ImagePart>()).isEmpty()
  }

  @Ignore("throws java.lang.VerifyError")
  fun toGenerateContentRequest_nonImageMimeType_isIgnored() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts =
                listOf(
                  Part(text = "Hello World"),
                  Part(
                    inlineData =
                      Blob(mimeType = "example/data", data = "example data".toByteArray())
                  ),
                  Part(
                    fileData = FileData(mimeType = "example/data", fileUri = "file://example/data")
                  ),
                  Part(inlineData = Blob(mimeType = "image/png", data = imageBytes)),
                ),
            )
          )
      )
    val generateContentRequest = request.toGenerateContentRequest()
    assertThat(generateContentRequest.firstTextPart.textString).isEqualTo("Hello World")
    assertThat(generateContentRequest.firstImagePart?.bitmap).isNotNull()
  }

  /** A part that is dropped must not split the text around it into two parts. */
  @Test
  fun toGenerateContentRequest_droppedPartBetweenTexts_keepsTextJoined() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "user",
              parts =
                listOf(
                  Part(text = "Before."),
                  Part(text = ""),
                  Part(text = "Thinking.", thought = true),
                  Part(text = "After."),
                ),
            )
          )
      )

    val parts = request.toGenerateContentRequest().contents.single().parts

    assertThat(parts).containsExactly(TextPart("Before.\n\nAfter."))
  }

  @Test
  fun toGenerateContentRequest_withTools_convertsTools() {
    val adkTool =
      object : BaseTool("test_tool", "A test tool") {
        override fun declaration() =
          FunctionDeclaration(
            name = "test_tool",
            description = "A test tool",
            parameters =
              Schema(
                type = Type.OBJECT,
                properties =
                  mapOf("param1" to Schema(type = Type.STRING, description = "A string parameter")),
                required = listOf("param1"),
              ),
          )

        override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = "ok"
      }

    val request =
      LlmRequest(
          contents = listOf(Content(role = "user", parts = listOf(Part(text = "Use the tool."))))
        )
        .appendTools(listOf(adkTool))

    val generateContentRequest = request.toGenerateContentRequest()
    val dynamicTools = assertNotNull(generateContentRequest.dynamicTools)
    assertThat(dynamicTools).hasSize(1)
    val tool = dynamicTools[0]
    assertThat(tool.name).isEqualTo("test_tool")
    assertThat(tool.description).isEqualTo("A test tool")
    val params = assertNotNull(tool.parameters)
    assertThat(params.type).isEqualTo(FunctionType.OBJECT)
    assertThat(params.required).containsExactly("param1")
    val param1Schema = assertNotNull(params.properties?.get("param1"))
    assertThat(param1Schema.type).isEqualTo(FunctionType.STRING)
    assertThat(param1Schema.description).isEqualTo("A string parameter")
  }

  @Test
  fun toGenerateContentRequest_builtInTools_areIgnored() {
    val request =
      LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(text = "Search for cats.")))),
        config = GenerateContentConfig(tools = listOf(Tool(googleSearch = GoogleSearch()))),
      )

    // The built-in tool has no function declarations, so no dynamic tools are sent.
    assertThat(request.toGenerateContentRequest().dynamicTools).isNull()
  }

  @Test
  fun toGenerateContentRequest_withFunctionCall_convertsToNativePart() {
    val functionCall =
      AdkFunctionCall(
        name = "test_tool",
        args = mapOf("param1" to "value1", "param2" to 42),
        id = "call_id_123",
      )
    val request =
      LlmRequest(
        contents =
          listOf(Content(role = "model", parts = listOf(Part(functionCall = functionCall))))
      )

    val generateContentRequest = request.toGenerateContentRequest()
    val contents = generateContentRequest.contents
    assertThat(contents).hasSize(1)
    val content = contents[0]
    assertThat(content.role).isEqualTo(MlKitContent.Role.MODEL)
    assertThat(content.parts).hasSize(1)
    val part = content.parts[0]
    val fcPart = assertIs<FunctionCallPart>(part)
    assertThat(fcPart.functionCall.name).isEqualTo("test_tool")
    assertThat(fcPart.functionCall.id).isEqualTo("call_id_123")
    assertThat(fcPart.functionCall.arguments["param1"])
      .isEqualTo(FunctionArgValue.StringValue("value1"))
    assertThat(fcPart.functionCall.arguments["param2"]).isEqualTo(FunctionArgValue.IntValue(42))
  }

  @Test
  fun toGenerateContentRequest_withFunctionResponse_convertsToNativePart() {
    val functionResponse =
      FunctionResponse(
        name = "test_tool",
        response = mapOf("result" to "success", "code" to 200),
        id = "call_id_123",
      )
    val request =
      LlmRequest(
        contents =
          listOf(Content(role = "user", parts = listOf(Part(functionResponse = functionResponse))))
      )

    val generateContentRequest = request.toGenerateContentRequest()
    val contents = generateContentRequest.contents
    assertThat(contents).hasSize(1)
    val content = contents[0]
    assertThat(content.role).isEqualTo(MlKitContent.Role.USER)
    assertThat(content.parts).hasSize(1)
    val part = content.parts[0]
    val frPart = assertIs<FunctionResponsePart>(part)
    assertThat(frPart.name).isEqualTo("test_tool")
    assertThat(frPart.id).isEqualTo("call_id_123")
    assertThat(frPart.response["result"]).isEqualTo("success")
    assertThat(frPart.response["code"]).isEqualTo(200)
  }

  @Test
  fun toGenerateContentRequest_functionResponseWithMedia_convertsAndWarnsOnce() {
    fun requestWith(response: FunctionResponse) =
      LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(functionResponse = response))))
      )
    fun warnings() =
      ShadowLog.getLogsForTag("GenaiPromptConversions")
        .filter { it.type == Log.WARN }
        .map { it.msg }

    val inlineResponse =
      FunctionResponse(
        name = "chart_tool",
        response = mapOf("title" to "Q4"),
        parts =
          listOf(
            AdkFunctionResponsePart(
              inlineData = FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(1))
            )
          ),
      )
    val fileResponse =
      FunctionResponse(
        name = "doc_tool",
        parts =
          listOf(
            AdkFunctionResponsePart(
              fileData =
                FunctionResponseFileData(
                  mimeType = "application/pdf",
                  fileUri = "gs://bucket/doc.pdf",
                )
            )
          ),
      )

    GenaiPromptConversions.warnedToolResponseMedia.set(false)
    ShadowLog.clear()
    try {
      val plain =
        requestWith(FunctionResponse(name = "plain_tool", response = mapOf("ok" to true)))
          .toGenerateContentRequest()
      assertThat(plain.contents).hasSize(1)
      assertThat(warnings()).isEmpty()

      val converted =
        requestWith(inlineResponse).toGenerateContentRequest().contents.single().parts.single()
      val frPart = assertIs<FunctionResponsePart>(converted)
      assertThat(frPart.name).isEqualTo("chart_tool")
      assertThat(frPart.response).containsExactly("title", "Q4")
      val second = requestWith(fileResponse).toGenerateContentRequest()
      assertThat(second.contents).hasSize(1)
      assertThat(warnings()).containsExactly("ML Kit drops media attached to function responses.")

      GenaiPromptConversions.warnedToolResponseMedia.set(false)
      ShadowLog.clear()
      val fileOnly = requestWith(fileResponse).toGenerateContentRequest()
      assertThat(fileOnly.contents).hasSize(1)
      assertThat(warnings()).containsExactly("ML Kit drops media attached to function responses.")
    } finally {
      GenaiPromptConversions.warnedToolResponseMedia.set(false)
    }
  }

  /** A function response without declared tools or a function call still selects native roles. */
  @Test
  fun toGenerateContentRequest_multiTurnFunctionResponseOnly_usesNativeRoles() {
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(role = "model", parts = listOf(Part(text = "Checking."))),
            Content(
              role = "user",
              parts =
                listOf(
                  Part(functionResponse = FunctionResponse(name = "test_tool", id = "call_id_123"))
                ),
            ),
          )
      )

    val generateContentRequest = request.toGenerateContentRequest()

    assertThat(generateContentRequest.contents.map { it.role })
      .containsExactly(MlKitContent.Role.MODEL, MlKitContent.Role.USER)
      .inOrder()
    assertThat(generateContentRequest.texts).containsExactly("Checking.")
    assertThat(generateContentRequest.systemInstruction).isNull()
  }

  @Test
  fun toGenerateContentRequest_functionCallArgs_mapEveryScalarType() {
    val functionCall =
      AdkFunctionCall(
        name = "test_tool",
        args =
          mapOf(
            "string" to "s",
            "boolean" to true,
            "int" to 1,
            "long" to 2L,
            "double" to 3.5,
            "float" to 4.5f,
            "list" to listOf("a", 1),
          ),
        id = "call_id_123",
      )
    val request =
      LlmRequest(
        contents =
          listOf(Content(role = "model", parts = listOf(Part(functionCall = functionCall))))
      )

    val part =
      request.toGenerateContentRequest().contents.single().parts.single() as FunctionCallPart
    val arguments = part.functionCall.arguments
    assertThat(arguments["string"]).isEqualTo(FunctionArgValue.StringValue("s"))
    assertThat(arguments["boolean"]).isEqualTo(FunctionArgValue.BoolValue(true))
    assertThat(arguments["int"]).isEqualTo(FunctionArgValue.IntValue(1))
    assertThat(arguments["long"]).isEqualTo(FunctionArgValue.LongValue(2L))
    assertThat(arguments["double"]).isEqualTo(FunctionArgValue.DoubleValue(3.5))
    // ML Kit has no float variant, so floats widen to double.
    assertThat(arguments["float"]).isEqualTo(FunctionArgValue.DoubleValue(4.5))
    assertThat(arguments["list"])
      .isEqualTo(
        FunctionArgValue.ListValue(
          listOf(FunctionArgValue.StringValue("a"), FunctionArgValue.IntValue(1))
        )
      )
  }

  @Test
  fun toGenerateContentRequest_nullFunctionCallArg_becomesEmptyString() {
    // ML Kit's FunctionArgValue has no null variant.
    val request =
      LlmRequest(
        contents =
          listOf(
            Content(
              role = "model",
              parts =
                listOf(
                  Part(
                    functionCall = AdkFunctionCall(name = "test_tool", args = mapOf("x" to null))
                  )
                ),
            )
          )
      )

    val part =
      request.toGenerateContentRequest().contents.single().parts.single() as FunctionCallPart
    assertThat(part.functionCall.arguments["x"]).isEqualTo(FunctionArgValue.StringValue(""))
  }

  @Test
  fun toGenerateContentRequest_unsupportedFunctionCallArg_throwsWithoutItsValue() {
    val functionCall =
      AdkFunctionCall(name = "test_tool", args = mapOf("x" to UnsupportedArg(secret = "s3cr3t")))
    val request =
      LlmRequest(
        contents =
          listOf(Content(role = "model", parts = listOf(Part(functionCall = functionCall))))
      )

    val e = assertFailsWith<IllegalArgumentException> { request.toGenerateContentRequest() }
    assertThat(e).hasMessageThat().contains("UnsupportedArg")
    assertThat(e).hasMessageThat().doesNotContain("s3cr3t")
  }

  @Test
  fun toGenerateContentRequest_nestedMapArg_mapsToObjectValue() {
    val functionCall =
      AdkFunctionCall(
        name = "test_tool",
        args = mapOf("param1" to mapOf("nested" to "value", "count" to 2)),
        id = "call_id_123",
      )
    val request =
      LlmRequest(
        contents =
          listOf(Content(role = "model", parts = listOf(Part(functionCall = functionCall))))
      )

    val part =
      request.toGenerateContentRequest().contents.single().parts.single() as FunctionCallPart
    assertThat(part.functionCall.arguments["param1"])
      .isEqualTo(
        FunctionArgValue.MapValue(
          mapOf(
            "nested" to FunctionArgValue.StringValue("value"),
            "count" to FunctionArgValue.IntValue(2),
          )
        )
      )
  }

  @Test
  fun toGenerateContentRequest_nestedFunctionResponseValue_isPassedThroughUnchanged() {
    // ML Kit takes an untyped Map<String, Any?> here; the nested map is passed through unchanged.
    val functionResponse =
      FunctionResponse(
        name = "test_tool",
        response = mapOf("nested" to mapOf("temperature" to 20)),
        id = "call_id_123",
      )
    val request =
      LlmRequest(
        contents =
          listOf(Content(role = "user", parts = listOf(Part(functionResponse = functionResponse))))
      )

    val part =
      request.toGenerateContentRequest().contents.single().parts.single() as FunctionResponsePart
    assertThat(part.response["nested"]).isEqualTo(mapOf("temperature" to 20))
  }

  @Test
  fun toGenerateContentRequest_toolWithNestedObjectParameter_convertsNestedProperties() {
    val request =
      requestWithToolParameters(
        Schema(
          type = Type.OBJECT,
          properties =
            mapOf(
              "location" to
                Schema(
                  type = Type.OBJECT,
                  description = "Where to look up the weather.",
                  properties =
                    mapOf(
                      "city" to Schema(type = Type.STRING),
                      "country" to Schema(type = Type.STRING),
                    ),
                  required = listOf("city"),
                )
            ),
          required = listOf("location"),
        )
      )

    val parameters = request.toGenerateContentRequest().dynamicTools!!.single().parameters!!
    val location = assertNotNull(parameters.properties?.get("location"))
    assertThat(location.type).isEqualTo(FunctionType.OBJECT)
    assertThat(location.description).isEqualTo("Where to look up the weather.")
    assertThat(location.required).containsExactly("city")
    assertThat(location.properties?.keys).containsExactly("city", "country")
  }

  @Test
  fun toGenerateContentRequest_toolWithoutSchemaType_infersObjectFromProperties() {
    val request =
      requestWithToolParameters(
        Schema(properties = mapOf("city" to Schema(type = Type.STRING)), required = listOf("city"))
      )

    val parameters = request.toGenerateContentRequest().dynamicTools!!.single().parameters!!
    assertThat(parameters.type).isEqualTo(FunctionType.OBJECT)
  }

  // Every constraint ML Kit's FunctionSchema can hold is forwarded natively; only `default` is not.

  @Test
  fun toGenerateContentRequest_toolWithEnum_setsNativeEnum() {
    val unit =
      toolParameterProperty(Schema(type = Type.STRING, enum = listOf("celsius", "fahrenheit")))
    assertThat(unit.type).isEqualTo(FunctionType.STRING)
    // enum is carried natively, not folded into the description.
    assertThat(unit.enum).containsExactly("celsius", "fahrenheit").inOrder()
    assertThat(unit.description).isNull()
  }

  @Test
  fun toGenerateContentRequest_toolWithStringConstraints_forwardsNatively() {
    val unit =
      toolParameterProperty(
        Schema(
          type = Type.STRING,
          description = "The temperature unit.",
          pattern = "[a-z]+",
          minLength = 1,
          maxLength = 10,
          enum = listOf("celsius", "fahrenheit"),
        )
      )
    // Every constraint is forwarded natively; the description is left untouched.
    assertThat(unit.description).isEqualTo("The temperature unit.")
    assertThat(unit.pattern).isEqualTo("[a-z]+")
    assertThat(unit.minLength).isEqualTo(1L)
    assertThat(unit.maxLength).isEqualTo(10L)
    assertThat(unit.enum).containsExactly("celsius", "fahrenheit").inOrder()
  }

  @Test
  fun toGenerateContentRequest_toolWithArrayItems_forwardsItemsNatively() {
    val cities =
      toolParameterProperty(
        Schema(type = Type.ARRAY, items = Schema(type = Type.STRING), minItems = 1, maxItems = 5)
      )
    assertThat(cities.type).isEqualTo(FunctionType.ARRAY)
    assertThat(cities.items!!.type).isEqualTo(FunctionType.STRING)
    assertThat(cities.minItems).isEqualTo(1L)
    assertThat(cities.maxItems).isEqualTo(5L)
    assertThat(cities.description).isNull()
  }

  @Test
  fun toGenerateContentRequest_toolWithArrayItemEnum_forwardsItemEnumNatively() {
    val colors =
      toolParameterProperty(
        Schema(
          type = Type.ARRAY,
          items = Schema(type = Type.STRING, enum = listOf("red", "green", "blue")),
        )
      )
    assertThat(colors.items!!.enum).containsExactly("red", "green", "blue").inOrder()
  }

  @Test
  fun toGenerateContentRequest_toolWithAnyOfParam_forwardsAnyOfNatively() {
    val id =
      toolParameterProperty(
        Schema(anyOf = listOf(Schema(type = Type.STRING), Schema(type = Type.INTEGER)))
      )
    // No declared type beside the anyOf, so the type is UNSPECIFIED rather than a guessed STRING.
    assertThat(id.type).isEqualTo(FunctionType.UNSPECIFIED)
    assertThat(assertNotNull(id.anyOf).map { it.type })
      .containsExactly(FunctionType.STRING, FunctionType.INTEGER)
      .inOrder()
  }

  @Test
  fun toGenerateContentRequest_toolWithFormat_forwardsFormatNatively() {
    val whenParam = toolParameterProperty(Schema(type = Type.STRING, format = "date-time"))
    assertThat(whenParam.format).isEqualTo("date-time")
  }

  @Test
  fun toGenerateContentRequest_toolWithNullable_forwardsNullableNatively() {
    val note = toolParameterProperty(Schema(type = Type.STRING, nullable = true))
    assertThat(note.nullable).isTrue()
  }

  @Test
  fun toGenerateContentRequest_toolWithNumericConstraints_forwardsBoundsNatively() {
    val count = toolParameterProperty(Schema(type = Type.INTEGER, minimum = 0.0, maximum = 10.0))
    assertThat(count.minimum).isEqualTo(0.0)
    assertThat(count.maximum).isEqualTo(10.0)
  }

  @Test
  fun toGenerateContentRequest_toolWithObjectConstraints_forwardsPropertyBoundsAndTitleNatively() {
    val address =
      toolParameterProperty(
        Schema(
          type = Type.OBJECT,
          title = "Address",
          minProperties = 1,
          maxProperties = 5,
          properties = mapOf("city" to Schema(type = Type.STRING)),
        )
      )
    assertThat(address.title).isEqualTo("Address")
    assertThat(address.minProperties).isEqualTo(1L)
    assertThat(address.maxProperties).isEqualTo(5L)
  }

  @Test
  fun toGenerateContentRequest_toolWithDefault_appendsDefaultToDescription() {
    // `default` has no ML Kit field, so it stays in the description.
    val unit =
      toolParameterProperty(
        Schema(type = Type.STRING, description = "The unit.", default = "celsius")
      )
    assertThat(unit.description).isEqualTo("The unit. Default: celsius.")
  }

  @Test
  fun toGenerateContentRequest_toolWithResponseSchema_forwardsResponseSchema() {
    val tool =
      object : BaseTool("test_tool", "A test tool") {
        override fun declaration() =
          FunctionDeclaration(
            name = "test_tool",
            description = "A test tool",
            parameters = Schema(type = Type.OBJECT),
            response = Schema(type = Type.STRING, description = "The result."),
          )

        override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = "ok"
      }
    val responseSchema =
      LlmRequest(
          contents = listOf(Content(role = "user", parts = listOf(Part(text = "Use the tool."))))
        )
        .appendTools(listOf(tool))
        .toGenerateContentRequest()
        .dynamicTools!!
        .single()
        .responseSchema
    assertThat(assertNotNull(responseSchema).type).isEqualTo(FunctionType.STRING)
    assertThat(responseSchema.description).isEqualTo("The result.")
  }

  @Test
  fun toGenerateContentRequest_toolWithNullType_mapsToNullType() {
    assertThat(typeOfToolParameters(Schema(type = Type.NULL))).isEqualTo(FunctionType.NULL)
  }

  @Test
  fun toGenerateContentRequest_toolWithoutType_mapsToUnspecified() {
    // No type and no properties: both a null type and TYPE_UNSPECIFIED map to UNSPECIFIED, not a
    // guessed STRING.
    assertThat(typeOfToolParameters(Schema(description = "no type")))
      .isEqualTo(FunctionType.UNSPECIFIED)
    assertThat(typeOfToolParameters(Schema(type = Type.TYPE_UNSPECIFIED)))
      .isEqualTo(FunctionType.UNSPECIFIED)
  }

  /** STOP is the normal completion, so the text passes through unflagged. */
  @Test
  fun buildLlmResponse_stopFinishReason_hasTextAndNoError() {
    val response =
      buildLlmResponse(
        text = "Hello World",
        mlKitFinishReason = MlKitFinishReason.STOP,
        hasThoughtProcess = false,
      )

    assertThat(response.content?.parts?.firstOrNull()?.text).isEqualTo("Hello World")
    assertThat(response.finishReason).isEqualTo(FinishReason.STOP)
    assertThat(response.errorMessage).isNull()
  }

  /** Generated content is attributed to the model role, not the user. */
  @Test
  fun buildLlmResponse_contentRoleIsModel() {
    val response =
      buildLlmResponse(
        text = "Hello World",
        mlKitFinishReason = MlKitFinishReason.STOP,
        hasThoughtProcess = false,
      )

    assertThat(response.content?.role).isEqualTo("model")
  }

  /** Truncated output keeps its text but is still flagged. */
  @Test
  fun buildLlmResponse_maxTokensFinishReason_hasErrorMessage() {
    val response =
      buildLlmResponse(
        text = "Hello World",
        mlKitFinishReason = MlKitFinishReason.MAX_TOKENS,
        hasThoughtProcess = false,
      )

    assertThat(response.content?.parts?.firstOrNull()?.text).isEqualTo("Hello World")
    assertThat(response.finishReason).isEqualTo(FinishReason.MAX_TOKENS)
    assertThat(response.errorMessage).contains("MAX_TOKENS")
  }

  /** Any finish reason other than STOP is surfaced as an error. */
  @Test
  fun buildLlmResponse_otherFinishReason_hasErrorMessage() {
    val response =
      buildLlmResponse(
        text = "Hello World",
        mlKitFinishReason = MlKitFinishReason.OTHER,
        hasThoughtProcess = false,
      )

    assertThat(response.finishReason).isEqualTo(FinishReason.OTHER)
    assertThat(response.errorMessage).contains("OTHER")
  }

  /** Streaming chunks arrive without a finish reason and must not be flagged. */
  @Test
  fun buildLlmResponse_noFinishReason_hasNoErrorMessage() {
    val response =
      buildLlmResponse(text = "Hello World", mlKitFinishReason = null, hasThoughtProcess = false)

    assertThat(response.content?.parts?.firstOrNull()?.text).isEqualTo("Hello World")
    assertThat(response.finishReason).isNull()
    assertThat(response.errorMessage).isNull()
  }

  /** A response with neither text, function calls nor thoughts is an error. */
  @Test
  fun buildLlmResponse_noCandidate_hasErrorMessage() {
    val response =
      buildLlmResponse(text = null, mlKitFinishReason = null, hasThoughtProcess = false)

    assertThat(response.content).isNull()
    assertThat(response.finishReason).isNull()
    assertThat(response.errorMessage).isEqualTo("No candidates returned.")
  }

  /**
   * ML Kit's thought chunks carry no candidate. With the thought suppressed - the caller did not
   * set `includeThoughts` - the chunk is empty, but it is still not an error.
   */
  @Test
  fun buildLlmResponse_noCandidateButThoughtProcess_hasNoErrorMessage() {
    val response = buildLlmResponse(text = null, mlKitFinishReason = null, hasThoughtProcess = true)

    assertThat(response.content).isNull()
    assertThat(response.errorMessage).isNull()
  }

  @Test
  fun buildLlmResponse_withFunctionCalls_convertsFunctionCalls() {
    val mlKitFunctionCall =
      MlKitFunctionCall(
        name = "test_tool",
        arguments =
          mapOf(
            "param1" to FunctionArgValue.StringValue("value1"),
            "param2" to FunctionArgValue.IntValue(42),
            "param3" to FunctionArgValue.BoolValue(true),
            "param4" to FunctionArgValue.DoubleValue(1.5),
            "param5" to FunctionArgValue.LongValue(5_000_000_000L),
            "param6" to
              FunctionArgValue.ListValue(
                listOf(FunctionArgValue.StringValue("a"), FunctionArgValue.IntValue(1))
              ),
          ),
        id = "call_id_123",
      )
    val llmResponse =
      buildLlmResponse(
        text = "I am calling a tool.",
        mlKitFinishReason = MlKitFinishReason.STOP,
        hasThoughtProcess = false,
        functionCalls = listOf(mlKitFunctionCall),
      )
    val content = assertNotNull(llmResponse.content)
    assertThat(content.role).isEqualTo("model")
    assertThat(content.parts).hasSize(2)

    val textPart = content.parts[0]
    assertThat(textPart.text).isEqualTo("I am calling a tool.")

    val fcPart = content.parts[1]
    val fc = assertNotNull(fcPart.functionCall)
    assertThat(fc.name).isEqualTo("test_tool")
    assertThat(fc.id).isEqualTo("call_id_123")
    assertThat(fc.args)
      .containsExactly(
        "param1",
        "value1",
        "param2",
        42,
        "param3",
        true,
        "param4",
        1.5,
        "param5",
        5_000_000_000L,
        "param6",
        listOf("a", 1),
      )
  }

  /** A function-call-only response has empty (not null) text, which must not become a text part. */
  @Test
  fun buildLlmResponse_functionCallOnlyEmptyText_omitsEmptyTextPart() {
    val response =
      buildLlmResponse(
        text = "",
        mlKitFinishReason = MlKitFinishReason.STOP,
        hasThoughtProcess = false,
        functionCalls =
          listOf(MlKitFunctionCall(name = "test_tool", arguments = emptyMap(), id = "call_id_123")),
      )

    val parts = response.content!!.parts
    assertThat(parts).hasSize(1)
    assertThat(parts.single().functionCall).isNotNull()
    assertThat(parts.none { it.text != null }).isTrue()
    assertThat(response.errorMessage).isNull()
  }

  /** An object argument maps back to a nested map, and a call without text is not an error. */
  @Test
  fun buildLlmResponse_objectValueArg_mapsBackToNestedMap() {
    val llmResponse =
      buildLlmResponse(
        text = null,
        mlKitFinishReason = MlKitFinishReason.STOP,
        hasThoughtProcess = false,
        functionCalls =
          listOf(
            MlKitFunctionCall(
              name = "test_tool",
              arguments =
                mapOf(
                  "param1" to
                    FunctionArgValue.MapValue(
                      mapOf("nested" to FunctionArgValue.StringValue("value"))
                    )
                ),
              id = "call_id_123",
            )
          ),
      )

    val functionCall = llmResponse.content?.parts?.single()?.functionCall
    assertThat(functionCall?.args).isEqualTo(mapOf("param1" to mapOf("nested" to "value")))
    assertThat(llmResponse.errorMessage).isNull()
  }

  /**
   * An empty-text chunk that carries a non-STOP finish reason surfaces that reason, not "No
   * candidates returned" - empty text (not null) with no calls is still a candidate.
   */
  @Test
  fun buildLlmResponse_emptyTextWithMaxTokens_reportsFinishReason() {
    val response =
      buildLlmResponse(
        text = "",
        mlKitFinishReason = MlKitFinishReason.MAX_TOKENS,
        hasThoughtProcess = false,
      )

    assertThat(response.content).isNull()
    assertThat(response.finishReason).isEqualTo(FinishReason.MAX_TOKENS)
    assertThat(response.errorMessage).contains("MAX_TOKENS")
  }

  /** With includeThoughts the thought leads, so a reader meets the reasoning before the answer. */
  @Test
  fun buildLlmResponse_includeThoughts_thoughtPartLeads() {
    val response =
      buildLlmResponse(
        text = "the answer",
        mlKitFinishReason = MlKitFinishReason.STOP,
        hasThoughtProcess = true,
        thoughtText = "the reasoning",
      )

    val parts = response.content!!.parts
    assertThat(parts.map { it.text }).containsExactly("the reasoning", "the answer").inOrder()
    assertThat(parts.map { it.thought }).containsExactly(true, null).inOrder()
  }

  /** Without includeThoughts the gate returns null, so no thought part is emitted. */
  @Test
  fun buildLlmResponse_withoutThoughtText_hasAnswerOnly() {
    val response =
      buildLlmResponse(
        text = "the answer",
        mlKitFinishReason = MlKitFinishReason.STOP,
        hasThoughtProcess = true,
      )

    val parts = response.content!!.parts
    assertThat(parts.map { it.text }).containsExactly("the answer")
    assertThat(parts.single().thought).isNull()
  }

  /** A thought-only response is not an error, even with no text and no calls. */
  @Test
  fun buildLlmResponse_thoughtOnly_hasNoError() {
    val response =
      buildLlmResponse(
        text = null,
        mlKitFinishReason = null,
        hasThoughtProcess = true,
        thoughtText = "the reasoning",
      )

    assertThat(response.errorMessage).isNull()
    assertThat(response.content!!.parts.single().thought).isTrue()
  }

  /** Builds an [LlmRequest] carrying a single tool whose declaration uses [parameters]. */
  private fun requestWithToolParameters(parameters: Schema): LlmRequest {
    val tool =
      object : BaseTool("test_tool", "A test tool") {
        override fun declaration() =
          FunctionDeclaration(
            name = "test_tool",
            description = "A test tool",
            parameters = parameters,
          )

        override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = "ok"
      }
    return LlmRequest(
        contents = listOf(Content(role = "user", parts = listOf(Part(text = "Use the tool."))))
      )
      .appendTools(listOf(tool))
  }

  private fun typeOfToolParameters(parameters: Schema): Int =
    requestWithToolParameters(parameters)
      .toGenerateContentRequest()
      .dynamicTools!!
      .single()
      .parameters!!
      .type

  /** Converts a tool whose only parameter `p` uses [schema], and returns `p`'s ML Kit schema. */
  private fun toolParameterProperty(schema: Schema) =
    requestWithToolParameters(Schema(type = Type.OBJECT, properties = mapOf("p" to schema)))
      .toGenerateContentRequest()
      .dynamicTools!!
      .single()
      .parameters!!
      .properties!!["p"]!!

  /** Adds a function declaration, so the request uses function calling and keeps native roles. */
  private fun LlmRequest.withTool(): LlmRequest =
    copy(
      config =
        config.copy(
          tools =
            listOf(
              Tool(
                functionDeclarations =
                  listOf(FunctionDeclaration(name = "tool", description = "A tool."))
              )
            )
        )
    )

  private data class UnsupportedArg(val secret: String)
}

/** Every text part's text, across all turns, in order. */
private val GenerateContentRequest.texts: List<String>
  get() = contents.flatMap { it.parts }.filterIsInstance<TextPart>().map { it.textString }

/**
 * The first text part, or an empty one; mirrors ML Kit's deprecated `GenerateContentRequest.text`.
 */
private val GenerateContentRequest.firstTextPart: TextPart
  get() = contents.flatMap { it.parts }.filterIsInstance<TextPart>().firstOrNull() ?: TextPart("")

/** The first image part, if any; mirrors ML Kit's deprecated `GenerateContentRequest.image`. */
private val GenerateContentRequest.firstImagePart: ImagePart?
  get() = contents.flatMap { it.parts }.filterIsInstance<ImagePart>().firstOrNull()
