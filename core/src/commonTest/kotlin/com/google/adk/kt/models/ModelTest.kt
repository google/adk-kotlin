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

package com.google.adk.kt.models

import com.google.adk.kt.testing.DummyModel
import com.google.adk.kt.types.Content
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking

/**
 * Covers the optional-capability default on [Model.connect], and the blocking
 * [LiveConnection.close] bridge that runs [LiveConnection.closeSession].
 */
class ModelTest {

  /** Holds no transport; this test only needs to count teardowns. */
  private class CountingLiveConnection : LiveConnection {
    var closeSessionCalls = 0

    override suspend fun sendHistory(history: List<Content>) {}

    override suspend fun sendContent(content: Content, partial: Boolean) {}

    override suspend fun sendRealtime(input: RealtimeInput) {}

    override fun receive(): Flow<LlmResponse> = emptyFlow()

    override suspend fun closeSession() {
      closeSessionCalls++
    }
  }

  @Test
  fun connect_modelWithoutLiveSupport_throwsNamingTheModel(): Unit = runBlocking {
    val failure =
      assertFailsWith<UnsupportedOperationException> {
        DummyModel("non-live-model").connect(LlmRequest())
      }

    assertContains(
      failure.message.orEmpty(),
      "non-live-model",
      message = "the refusal must name the model so a caller knows which one lacks live support",
    )
  }

  @Test
  fun close_onALiveConnection_runsCloseSessionOnce() {
    val connection = CountingLiveConnection()

    connection.close()

    assertEquals(1, connection.closeSessionCalls)
  }

  @Test
  fun capabilities_byDefault_followTheGemini2NameRule() {
    // Arrange: name to whether a response schema may go beside tools, as before capabilities.
    val expected =
      mapOf(
        "gemini-2.5-flash" to false,
        "models/gemini-2.0-flash" to false,
        "projects/p/locations/global/publishers/google/models/gemini-2.5-pro" to false,
        "gemini-3.8-flash" to true,
        "models/gemini-3.8-flash" to true,
        "claude-sonnet-4-5" to true,
        "GenaiPrompt" to true,
        "gemini-nano" to true,
        "my-model" to true,
      )

    // Act
    val reported = expected.keys.associateWith { DummyModel(it).capabilities.outputSchemaAndTools }
    val decided = expected.keys.associateWith { DummyModel(it).takesOutputSchemaWithTools }

    // Assert
    assertEquals(expected, reported)
    assertEquals(expected, decided)
  }

  @Test
  fun takesOutputSchemaWithTools_renamedDelegatingWrapper_followsItsDelegate() {
    // Arrange: `Model by delegate` forwards `capabilities`, so each reports its delegate's value.
    val gemini2Name =
      object : Model by DummyModel("my-model") {
        override val name = "gemini-2.5-flash"
      }
    val otherName =
      object : Model by DummyModel("gemini-2.5-flash") {
        override val name = "my-model"
      }

    // Act & Assert
    assertEquals(true, gemini2Name.takesOutputSchemaWithTools)
    assertEquals(false, otherName.takesOutputSchemaWithTools)
  }

  @Test
  fun takesOutputSchemaWithTools_override_winsOverTheName() {
    // Arrange
    val forcedOff =
      object : Model by DummyModel("my-model") {
        override val capabilities = LlmCapabilities(outputSchemaAndTools = false)
      }
    val forcedOn =
      object : Model by DummyModel("gemini-2.5-flash") {
        override val capabilities = LlmCapabilities(outputSchemaAndTools = true)
      }

    // Act & Assert
    assertEquals(false, forcedOff.takesOutputSchemaWithTools)
    assertEquals(true, forcedOn.takesOutputSchemaWithTools)
  }

  @Test
  fun resolvedCapabilities_nullCapabilities_areDecidedByTheName() {
    // Arrange: getters that break their non-null type, as an unstubbed Mockito mock does.
    val model =
      object : Model by DummyModel("gemini-2.5-flash") {
        override val capabilities: LlmCapabilities
          get() = uncheckedNull()
      }
    val liveModel =
      object : Model by DummyModel("gemini-3.8-live") {
        override val capabilities: LlmCapabilities
          get() = uncheckedNull()
      }

    // Act & Assert
    assertEquals(false, model.takesOutputSchemaWithTools)
    assertEquals(true, liveModel.resolvedCapabilities.liveFinalInputTranscription)
  }

  @Test
  fun isGemini3LiveOrAbove_modelNames_matchOnlyGemini3OrAboveLiveIds() {
    // Arrange
    val expected =
      mapOf(
        "gemini-3.8-live" to true,
        "gemini-3.5-flash-lite-live-preview" to true,
        "projects/p/locations/us-central1/publishers/google/models/gemini-3.8-live" to true,
        "apigee/v1/gemini-3.8-live" to true,
        "models/gemini-3.8-live" to true,
        // Only the `models/` prefix is dropped, so a nested path names no Gemini id.
        "models/nested/gemini-3.8-live" to false,
        "gemini/gemini-3.8-live" to true,
        "openrouter/google/gemini-3.8-live" to true,
        // Malformed, so kept whole rather than read by its last segment.
        "projects/x/models/gemini-3.8-live" to false,
        "gemini-3.5-live-translate-preview" to false,
        "gemini-3.8-flash" to false,
        "gemini-live-2.5-flash" to false,
        "gemini-2.5-flash-native-audio-preview" to false,
        "models/gemini-2.5-flash-live" to false,
        "" to false,
        // Any Gemini 3.0 or later Live model, whatever its minor version, except Live Translate.
        "gemini-3-flash-live" to true,
        "gemini-4-live" to true,
        "models/gemini-4-live" to true,
        "gemini-4.0-live" to true,
        "gemini-4.1-flash-live" to true,
        "projects/123/locations/us-central1/publishers/google/models/gemini-4-live" to true,
        "gemini-v4-live" to true,
        "gemini-4-live-translate" to false,
        "gemini-4.0-pro" to false,
        "gemini-live-2.5-flash-native-audio" to false,
        "gemini-live-2.0-flash" to false,
        "gemini-live-2.5" to false,
        "gemini-live-2." to false,
        "gemini-live-v2.-flash" to false,
        "gemini-live-" to false,
        "gemini-flash-live-preview" to true,
        "models/gemini-flash-live-preview" to true,
        "projects/123/locations/us-central1/publishers/google/models/gemini-flash-live-preview" to
          true,
        "gemini-exp-live" to true,
        "palm-4-live" to false,
        "4-live" to false,
        "gemini-3.-live" to false,
        "gemini--live" to false,
        "gemini-v2.-live" to false,
        "models/gemini-3.8-flash/foo-live" to false,
        "gemini-3.8-flash/foo-live" to false,
        "apigee/a/b/c/gemini-3.8-live" to false,
      )

    // Act
    val decided = expected.keys.associateWith { isGemini3LiveOrAbove(it) }

    // Assert
    assertEquals(expected, decided)
    assertEquals(false, isGemini3LiveOrAbove(null))
  }

  @Test
  fun isGeminiLiveNativeAudio_modelNames_matchNativeAudioIds() {
    // Arrange
    val expected =
      mapOf(
        "gemini-live-2.5-flash-native-audio" to true,
        "projects/p/locations/us-central1/publishers/google/models/gemini-live-2.5-flash-native-audio" to
          true,
        "gemini-2.5-flash-native-audio-preview-09-2025" to true,
        "gemini-live-2.5-flash" to false,
        "gemini-3.8-live" to false,
        "projects/p/locations/us-central1/endpoints/123" to false,
        "palm-2.5-native-audio" to false,
        "projects/x/models/gemini-live-2.5-flash-native-audio" to false,
        "" to false,
      )

    // Act
    val decided = expected.keys.associateWith { isGeminiLiveNativeAudio(it) }

    // Assert
    assertEquals(expected, decided)
    assertEquals(false, isGeminiLiveNativeAudio(null))
  }

  @Test
  fun isGeminiLiveTranslate_modelNames_matchTranslateIdsOfAnyVersion() {
    // Arrange
    val expected =
      mapOf(
        "gemini-3.5-live-translate-preview" to true,
        "projects/p/locations/global/publishers/google/models/gemini-3.5-live-translate" to true,
        "models/gemini-3.5-live-translate-preview" to true,
        "gemini/gemini-3.5-live-translate-preview" to true,
        "gemini-4-live-translate" to true,
        "projects/p/locations/us-central1/publishers/google/models/gemini-4-live-translate" to true,
        "palm-4-live-translate" to false,
        "gemini-4-live" to false,
        "projects/x/models/gemini-3.5-live-translate-preview" to false,
        "gemini-3.5-flash-live" to false,
        "gemini-3.8-live" to false,
        "gemini-live-2.5-flash" to false,
        "" to false,
      )

    // Act
    val decided = expected.keys.associateWith { isGeminiLiveTranslate(it) }

    // Assert
    assertEquals(expected, decided)
    assertEquals(false, isGeminiLiveTranslate(null))
  }

  @Test
  fun isGeminiBefore3_modelNames_matchOnlyGeminiIdsBefore3() {
    // Arrange
    val expected =
      mapOf(
        "gemini-1.5-pro" to true,
        "gemini-2.0-flash-live-001" to true,
        "gemini-2.5-flash-live" to true,
        // The Live form with the version after `live`.
        "gemini-live-2.5-flash-native-audio" to true,
        "gemini-live-2.5-flash" to true,
        "models/gemini-2.5-flash-live" to true,
        "models/gemini-live-2.5-flash-native-audio" to true,
        "projects/p/locations/us-central1/publishers/google/models/gemini-2.5-flash-live" to true,
        "projects/p/locations/global/publishers/google/models/gemini-live-2.5-flash" to true,
        "gemini-3.8-live" to false,
        "gemini-4-live" to false,
        "gemini-3.5-live-translate-preview" to false,
        "gemini-flash-latest" to false,
        "gemini-pro-latest" to false,
        "gemini-flash-live-preview" to false,
        "gemini-early-exp" to false,
        "my-live-alias" to false,
        "gemini-live-test" to false,
        "gemini-pro" to true,
        "models/gemini-pro" to true,
        "gemini-pro-vision" to true,
        "gemini-ultra" to true,
        "gemini-exp-1206" to true,
        "gemini-live-2.0-flash" to true,
        "gemini-live-2.5" to true,
        "gemini-live-2." to true,
        "gemini-live-v2.-flash" to true,
        "gemini-live-" to true,
        "gemini-robotics-er-1.5-preview" to true,
        "gemini-3.-live" to true,
        "gemini--live" to true,
        "gemini-v2." to true,
        "projects/p/locations/us-central1/endpoints/1234567890" to false,
        "" to false,
      )

    // Act
    val decided = expected.keys.associateWith { isGeminiBefore3(it) }

    // Assert
    assertEquals(expected, decided)
    assertEquals(false, isGeminiBefore3(null))
  }

  @Test
  fun capabilitiesForName_liveNames_deriveLiveCapabilities() {
    // Arrange: a name ADK knows nothing special about derives the constructor defaults.
    val gemini3Live =
      LlmCapabilities(
        liveFinalInputTranscription = true,
        liveAffectiveDialogAndProactivity = false,
        liveRealtimeText = true,
        liveMediaByMimeType = true,
      )
    val before3 = LlmCapabilities(liveContextUpdates = false)
    val translate = LlmCapabilities(liveMediaByMimeType = true, liveContextUpdates = false)
    val expected =
      mapOf(
        "gemini-3.8-live" to gemini3Live,
        "projects/p/locations/us-central1/publishers/google/models/gemini-3.8-live" to gemini3Live,
        "gemini-4-live" to gemini3Live,
        "gemini-flash-live-preview" to gemini3Live,
        "gemini-live-test" to gemini3Live,
        "gemini-live-2.5-flash" to before3,
        "gemini-live-2.5-flash-native-audio" to before3,
        "gemini-3.5-live-translate-preview" to translate,
        "gemini-4-live-translate" to translate,
        "projects/p/locations/us-central1/endpoints/123" to LlmCapabilities(),
        "my-live-alias" to LlmCapabilities(),
        "" to LlmCapabilities(),
      )

    // Act: outputSchemaAndTools is the caller's, so it is set to the constructor default.
    val decided =
      expected.keys.associateWith { capabilitiesForName(it, outputSchemaAndTools = false) }

    // Assert
    assertEquals(expected, decided)
  }

  @Suppress("UNCHECKED_CAST") private fun <T> uncheckedNull(): T = null as T
}
