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

package com.google.adk.firebase.models

import com.google.adk.firebase.utils.Conversions
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Blob
import com.google.adk.kt.types.Content as AdkContent
import com.google.adk.kt.types.FunctionCallingConfig
import com.google.adk.kt.types.FunctionCallingConfigMode
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob
import com.google.adk.kt.types.FunctionResponsePart as AdkFunctionResponsePart
import com.google.adk.kt.types.GenerateContentConfig
import com.google.adk.kt.types.GenerationConfigRoutingConfig
import com.google.adk.kt.types.GenerationConfigRoutingConfigAutoRoutingMode
import com.google.adk.kt.types.GoogleMaps
import com.google.adk.kt.types.GoogleSearch
import com.google.adk.kt.types.HarmBlockThreshold
import com.google.adk.kt.types.HarmCategory
import com.google.adk.kt.types.MediaResolution
import com.google.adk.kt.types.ModelRoutingPreference
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Retrieval
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.SafetySetting
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ServiceTier
import com.google.adk.kt.types.ThinkingConfig
import com.google.adk.kt.types.Tool
import com.google.adk.kt.types.ToolCodeExecution
import com.google.adk.kt.types.ToolConfig
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.UrlContext
import com.google.adk.kt.types.VertexAISearch
import com.google.common.truth.Truth.assertThat
import com.google.firebase.ai.FirebaseAI
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.type.Candidate
import com.google.firebase.ai.type.Content as FirebaseContent
import com.google.firebase.ai.type.FinishReason as FirebaseFinishReason
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerateContentResponse
import com.google.firebase.ai.type.GenerationConfig
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.SafetySetting as FirebaseSafetySetting
import com.google.firebase.ai.type.TextPart
import com.google.firebase.ai.type.Tool as FirebaseTool
import com.google.firebase.ai.type.ToolConfig as FirebaseToolConfig
import java.lang.reflect.Modifier
import java.util.AbstractList as JavaAbstractList
import java.util.Base64
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify

@RunWith(JUnit4::class)
class FirebaseModelCachingTest {

  private fun textResponse(text: String = "hello"): GenerateContentResponse {
    val content = mock<FirebaseContent> { on { parts } doReturn listOf(TextPart(text)) }
    val candidate =
      mock<Candidate> {
        on { this.content } doReturn content
        on { finishReason } doReturn FirebaseFinishReason.STOP
      }
    return mock {
      on { candidates } doReturn listOf(candidate)
      on { promptFeedback } doReturn null
    }
  }

  private fun countingFirebaseAi(
    responseForBuild: (Int, FirebaseContent?) -> String = { index, _ -> "model-$index" }
  ): Pair<FirebaseAI, AtomicInteger> {
    val createCount = AtomicInteger(0)
    val firebaseAI =
      mock<FirebaseAI> {
        on {
          generativeModel(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
          )
        } doAnswer
          { invocation ->
            val index = createCount.incrementAndGet()
            val sysInstruction = invocation.getArgument<FirebaseContent?>(5)
            val response = textResponse(responseForBuild(index, sysInstruction))
            mock<GenerativeModel> {
              on { runBlocking { generateContent(any<List<FirebaseContent>>()) } } doReturn response
              on { generateContentStream(any<List<FirebaseContent>>()) } doAnswer
                {
                  flowOf(response)
                }
            }
          }
      }
    return firebaseAI to createCount
  }

  @Test
  fun repeatedNonStreamingRequestsWithSameConfig_reuseGenerativeModel(): Unit = runBlocking {
    val turns = 20
    val (firebaseAI, createCount) = countingFirebaseAi()
    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
    val config =
      GenerateContentConfig(
        temperature = 0.2f,
        systemInstruction = AdkContent.fromText(Role.USER, "You are a helpful assistant."),
      )

    repeat(turns) { i ->
      val request =
        LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "turn $i")), config = config)
      val responses = model.generateContent(request, stream = false).toList()
      assertThat(responses.single().content?.text()).isEqualTo("model-1")
    }

    assertThat(createCount.get()).isEqualTo(1)
  }

  @Test
  fun streamingAndNonStreamingRequestsWithSameConfig_shareCachedGenerativeModel(): Unit =
    runBlocking {
      val (firebaseAI, createCount) = countingFirebaseAi()
      val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
      val config = GenerateContentConfig(temperature = 0.5f)

      repeat(10) { i ->
        val req =
          LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "s-$i")), config = config)
        val streamResponses = model.generateContent(req, stream = true).toList()
        val nonStreamResponses = model.generateContent(req, stream = false).toList()

        assertThat(streamResponses.last().content?.text()).isEqualTo("model-1")
        assertThat(nonStreamResponses.single().content?.text()).isEqualTo("model-1")
      }

      assertThat(createCount.get()).isEqualTo(1)
    }

  @Test
  fun distinctConfigs_createOneGenerativeModelPerConfigAndRouteToMatchingModel(): Unit =
    runBlocking {
      val (firebaseAI, createCount) =
        countingFirebaseAi { _, sysInstruction ->
          val tag = (sysInstruction?.parts?.singleOrNull() as? TextPart)?.text ?: "none"
          "reply-$tag"
        }
      val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
      val configA = GenerateContentConfig(systemInstruction = AdkContent.fromText(Role.USER, "A"))
      val configB = GenerateContentConfig(systemInstruction = AdkContent.fromText(Role.USER, "B"))

      repeat(5) { i ->
        val resA =
          model
            .generateContent(
              LlmRequest(
                contents = listOf(AdkContent.fromText(Role.USER, "a-$i")),
                config = configA,
              ),
              stream = false,
            )
            .toList()
        val resB =
          model
            .generateContent(
              LlmRequest(
                contents = listOf(AdkContent.fromText(Role.USER, "b-$i")),
                config = configB,
              ),
              stream = false,
            )
            .toList()

        assertThat(resA.single().content?.text()).isEqualTo("reply-A")
        assertThat(resB.single().content?.text()).isEqualTo("reply-B")
      }

      assertThat(createCount.get()).isEqualTo(2)
    }

  @Test
  fun generateContent_returnsColdFlowWithoutBuildingModelUntilCollected() {
    val (firebaseAI, createCount) = countingFirebaseAi()
    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
    val request =
      LlmRequest(
        contents = listOf(AdkContent.fromText(Role.USER, "cold")),
        config = GenerateContentConfig(temperature = 0.3f),
      )

    val nonStreamingFlow = model.generateContent(request, stream = false)
    val streamingFlow = model.generateContent(request, stream = true)

    assertThat(createCount.get()).isEqualTo(0)

    runBlocking {
      assertThat(nonStreamingFlow.toList()).hasSize(1)
      assertThat(createCount.get()).isEqualTo(1)
      assertThat(streamingFlow.toList()).isNotEmpty()
      assertThat(createCount.get()).isEqualTo(1)
    }
  }

  @Test
  fun cacheEvictsLeastRecentlyUsedConfigWhenCapacityExceeded(): Unit = runBlocking {
    val (firebaseAI, createCount) = countingFirebaseAi()
    val model = Firebase.createForTest("gemini-3.1-flash-lite", firebaseAI, maxCachedModels = 2)
    val cfg1 = GenerateContentConfig(systemInstruction = AdkContent.fromText(Role.USER, "s1"))
    val cfg2 = GenerateContentConfig(systemInstruction = AdkContent.fromText(Role.USER, "s2"))
    val cfg3 = GenerateContentConfig(systemInstruction = AdkContent.fromText(Role.USER, "s3"))

    suspend fun call(config: GenerateContentConfig) {
      model
        .generateContent(
          LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "hi")), config = config),
          stream = false,
        )
        .toList()
    }

    call(cfg1)
    call(cfg2)
    call(cfg1)
    call(cfg3)
    call(cfg1)
    call(cfg2)

    assertThat(createCount.get()).isEqualTo(4)
  }

  @Test
  fun edgeCapacities_singleSlotAndIntMaxValue_behaveSafely(): Unit = runBlocking {
    val (firebaseAI, createCount) = countingFirebaseAi()
    val singleSlot =
      Firebase.createForTest("gemini-3.1-flash-lite", firebaseAI, maxCachedModels = 1)
    val cfg1 = GenerateContentConfig(temperature = 0.1f)
    val cfg2 = GenerateContentConfig(temperature = 0.2f)

    singleSlot
      .generateContent(
        LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "1")), config = cfg1),
        stream = false,
      )
      .toList()
    singleSlot
      .generateContent(
        LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "1-hit")), config = cfg1),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(1)

    singleSlot
      .generateContent(
        LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "2")), config = cfg2),
        stream = false,
      )
      .toList()
    singleSlot
      .generateContent(
        LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "1-evicted")), config = cfg1),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(3)

    // Must not overflow initial capacity calculation or pre-allocate an enormous array.
    val hugeBound =
      Firebase.createForTest("gemini-3.1-flash-lite", firebaseAI, maxCachedModels = Int.MAX_VALUE)
    hugeBound
      .generateContent(
        LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "huge")), config = cfg1),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(4)
  }

  @Test
  fun standaloneUrlContextAndToolCodeExecution_produceEqualCacheKeysAndSupportedToolsReuseModel():
    Unit = runBlocking {
    // Standalone UrlContext() and ToolCodeExecution() instances compare equal in cache keys
    // without bundling a GoogleSearch field that masks tool conversion.
    val urlCfg1 = GenerateContentConfig(tools = listOf(Tool(urlContext = UrlContext())))
    val urlCfg2 = GenerateContentConfig(tools = listOf(Tool(urlContext = UrlContext())))
    val urlKey1 = Firebase.cacheKeyForTest(urlCfg1)
    val urlKey2 = Firebase.cacheKeyForTest(urlCfg2)
    assertThat(urlKey1).isNotNull()
    assertThat(urlKey1).isEqualTo(urlKey2)
    assertThat(urlKey1.hashCode()).isEqualTo(urlKey2.hashCode())

    val codeCfg1 =
      GenerateContentConfig(tools = listOf(Tool(codeExecution = ToolCodeExecution())))
    val codeCfg2 =
      GenerateContentConfig(tools = listOf(Tool(codeExecution = ToolCodeExecution())))
    val codeKey1 = Firebase.cacheKeyForTest(codeCfg1)
    val codeKey2 = Firebase.cacheKeyForTest(codeCfg2)
    assertThat(codeKey1).isNotNull()
    assertThat(codeKey1).isEqualTo(codeKey2)
    assertThat(codeKey1).isNotEqualTo(urlKey1)

    // End-to-end model reuse with Firebase-supported tools rebuilt freshly on each turn.
    val (firebaseAI, createCount) = countingFirebaseAi()
    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
    repeat(5) { i ->
      val config =
        GenerateContentConfig(
          tools =
            listOf(
              Tool(googleSearch = GoogleSearch()),
              Tool(
                functionDeclarations =
                  listOf(
                    FunctionDeclaration(
                      name = "lookup",
                      description = "Look up item",
                      parameters =
                        Schema(
                          type = Type.OBJECT,
                          properties = mapOf("id" to Schema(type = Type.STRING)),
                          required = listOf("id"),
                        ),
                    )
                  )
              ),
            )
        )
      model
        .generateContent(
          LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "q-$i")), config = config),
          stream = false,
        )
        .toList()
    }
    assertThat(createCount.get()).isEqualTo(1)
  }

  private data class CapturedModelArgs(
    val generationConfig: GenerationConfig?,
    val safetySettings: List<FirebaseSafetySetting>?,
    val tools: List<FirebaseTool>?,
    val toolConfig: FirebaseToolConfig?,
    val systemInstruction: FirebaseContent?,
  )

  @Test
  fun mutatingCallerListsMapsAndByteArrays_doesNotCorruptCachedModelOrKey(): Unit = runBlocking {
    val createCount = AtomicInteger(0)
    val capturedBuilds = mutableListOf<CapturedModelArgs>()
    val response = textResponse("ok")
    val firebaseAI =
      mock<FirebaseAI> {
        on {
          generativeModel(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
          )
        } doAnswer
          { invocation ->
            createCount.incrementAndGet()
            capturedBuilds.add(
              CapturedModelArgs(
                generationConfig = invocation.getArgument(1),
                safetySettings = invocation.getArgument(2),
                tools = invocation.getArgument(3),
                toolConfig = invocation.getArgument(4),
                systemInstruction = invocation.getArgument(5),
              )
            )
            mock<GenerativeModel> {
              on { runBlocking { generateContent(any<List<FirebaseContent>>()) } } doReturn response
            }
          }
      }

    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)

    val mutableStops = mutableListOf("END")
    val mutableModalities = mutableListOf("TEXT")
    val mutableSafety =
      mutableListOf(
        SafetySetting(
          category = HarmCategory.HARM_CATEGORY_HARASSMENT,
          threshold = HarmBlockThreshold.BLOCK_ONLY_HIGH,
        )
      )
    val mutableSchemaEnum = mutableListOf("YES")
    val mutableParamEnum = mutableListOf("FAST")
    val mutableRequired = mutableListOf("mode")
    val mutableProperties =
      mutableMapOf("mode" to Schema(type = Type.STRING, enum = mutableParamEnum))
    val mutableDeclarations =
      mutableListOf(
        FunctionDeclaration(
          name = "run_job",
          description = "Run job",
          parameters =
            Schema(type = Type.OBJECT, properties = mutableProperties, required = mutableRequired),
        )
      )
    val mutableTools = mutableListOf(Tool(functionDeclarations = mutableDeclarations))
    val mutableAllowedFns = mutableListOf("run_job")
    val inlineBytes = byteArrayOf(1, 2, 3)
    val signatureBytes = byteArrayOf(9, 8)
    val responseMediaBytes = byteArrayOf(4, 5)
    val mutableFnResponseList = mutableListOf("v1")
    val mutableFnResponseMap = mutableMapOf<String, Any?>("items" to mutableFnResponseList)
    val mutableFnResponseParts =
      mutableListOf(
        AdkFunctionResponsePart(
          inlineData = FunctionResponseBlob(mimeType = "text/plain", data = responseMediaBytes)
        )
      )

    fun freshOriginalConfig(): GenerateContentConfig =
      GenerateContentConfig(
        stopSequences = listOf("END"),
        responseModalities = listOf("TEXT"),
        safetySettings =
          listOf(
            SafetySetting(
              category = HarmCategory.HARM_CATEGORY_HARASSMENT,
              threshold = HarmBlockThreshold.BLOCK_ONLY_HIGH,
            )
          ),
        responseSchema = Schema(type = Type.STRING, enum = listOf("YES")),
        tools =
          listOf(
            Tool(
              functionDeclarations =
                listOf(
                  FunctionDeclaration(
                    name = "run_job",
                    description = "Run job",
                    parameters =
                      Schema(
                        type = Type.OBJECT,
                        properties =
                          mapOf("mode" to Schema(type = Type.STRING, enum = listOf("FAST"))),
                        required = listOf("mode"),
                      ),
                  )
                )
            )
          ),
        toolConfig =
          ToolConfig(
            functionCallingConfig =
              FunctionCallingConfig(
                mode = FunctionCallingConfigMode.ANY,
                allowedFunctionNames = listOf("run_job"),
              )
          ),
        systemInstruction =
          AdkContent(
            role = Role.USER,
            parts =
              listOf(
                Part(
                  inlineData = Blob(mimeType = "text/plain", data = byteArrayOf(1, 2, 3)),
                  thoughtSignature = byteArrayOf(9, 8),
                ),
                Part(
                  functionResponse =
                    FunctionResponse(
                      name = "run_job",
                      response = mapOf("items" to listOf("v1")),
                      parts =
                        listOf(
                          AdkFunctionResponsePart(
                            inlineData =
                              FunctionResponseBlob(
                                mimeType = "text/plain",
                                data = byteArrayOf(4, 5),
                              )
                          )
                        ),
                    )
                ),
              ),
          ),
      )

    val mutableConfig =
      GenerateContentConfig(
        stopSequences = mutableStops,
        responseModalities = mutableModalities,
        safetySettings = mutableSafety,
        responseSchema = Schema(type = Type.STRING, enum = mutableSchemaEnum),
        tools = mutableTools,
        toolConfig =
          ToolConfig(
            functionCallingConfig =
              FunctionCallingConfig(
                mode = FunctionCallingConfigMode.ANY,
                allowedFunctionNames = mutableAllowedFns,
              )
          ),
        systemInstruction =
          AdkContent(
            role = Role.USER,
            parts =
              listOf(
                Part(
                  inlineData = Blob(mimeType = "text/plain", data = inlineBytes),
                  thoughtSignature = signatureBytes,
                ),
                Part(
                  functionResponse =
                    FunctionResponse(
                      name = "run_job",
                      response = mutableFnResponseMap,
                      parts = mutableFnResponseParts,
                    )
                ),
              ),
          ),
      )

    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "first")),
          config = mutableConfig,
        ),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(1)

    // Mutate every top-level and nested caller-owned collection and byte array in place.
    mutableStops.add("STOP")
    mutableModalities.add("IMAGE")
    mutableSafety.clear()
    mutableSchemaEnum.add("NO")
    mutableParamEnum.add("SLOW")
    mutableRequired.clear()
    mutableProperties["extra"] = Schema(type = Type.INTEGER)
    mutableDeclarations.clear()
    mutableTools.clear()
    mutableAllowedFns.add("other_fn")
    inlineBytes[0] = 99
    signatureBytes[0] = 77
    responseMediaBytes[0] = 66
    mutableFnResponseList.add("v2")
    mutableFnResponseMap["extraKey"] = "extraVal"
    mutableFnResponseParts.clear()

    // Verify the already-built model arguments captured on turn 1 were NOT mutated in place.
    val firstBuild = capturedBuilds.single()
    val firstGenBuilder = firstBuild.generationConfig?.toBuilder()
    assertThat(firstGenBuilder?.stopSequences).containsExactly("END")
    assertThat(firstGenBuilder?.responseModalities).containsExactly(ResponseModality.TEXT)
    assertThat(firstGenBuilder?.responseSchema?.enum).containsExactly("YES")
    assertThat(firstBuild.safetySettings).hasSize(1)
    assertThat(firstBuild.tools).hasSize(1)
    assertThat(firstBuild.toolConfig).isNotNull()
    val firstSysParts = firstBuild.systemInstruction!!.parts
    val capturedInline = firstSysParts[0] as InlineDataPart
    assertThat(capturedInline.inlineData).isEqualTo(byteArrayOf(1, 2, 3))
    assertThat(Base64.getDecoder().decode(capturedInline.thoughtSignature))
      .isEqualTo(byteArrayOf(9, 8))
    val capturedFnResp = firstSysParts[1] as FunctionResponsePart
    assertThat(capturedFnResp.parts).hasSize(1)
    assertThat((capturedFnResp.parts.single() as InlineDataPart).inlineData)
      .isEqualTo(byteArrayOf(4, 5))

    // A fresh unmutated config must still hit the cached entry.
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "same-original")),
          config = freshOriginalConfig(),
        ),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(1)

    // Passing the mutated config must miss the cache and construct a 2nd GenerativeModel.
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "mutated")),
          config = mutableConfig,
        ),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(2)
    assertThat(capturedBuilds[1].generationConfig?.toBuilder()?.stopSequences)
      .containsExactly("END", "STOP")
  }

  @Test
  fun modelConfigKey_accountsForEveryGenerateContentConfigFieldAndConversionsIgnoresExcluded() {
    val allConfigFields =
      GenerateContentConfig::class
        .java
        .declaredFields
        .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
        .map { it.name }
        .toSet()
    val keyFields =
      setOf(
        "temperature",
        "maxOutputTokens",
        "topP",
        "topK",
        "presencePenalty",
        "frequencyPenalty",
        "stopSequences",
        "candidateCount",
        "responseMimeType",
        "responseSchema",
        "responseModalities",
        "thinkingConfig",
        "safetySettings",
        "tools",
        "toolConfig",
        "systemInstruction",
      )

    // Fields on GenerateContentConfig that Conversions.RequestConverter does not read.
    val knownIgnoredByFirebaseConversions =
      setOf(
        "labels",
        "mediaResolution",
        "serviceTier",
        "responseLogprobs",
        "routingConfig",
        "cachedContent",
        "seed",
        "continuationToken",
      )

    assertThat(allConfigFields).containsAtLeastElementsIn(keyFields)
    assertThat(keyFields + knownIgnoredByFirebaseConversions).isEqualTo(allConfigFields)
    assertThat(keyFields.intersect(knownIgnoredByFirebaseConversions)).isEmpty()

    // Behavioral drift guard: spy a GenerateContentConfig with all 8 ignored fields populated and
    // verify RequestConverter never reads any of them while positively proving the spy intercepts
    // consumed getters.
    val spyConfig =
      spy(
        GenerateContentConfig(
          temperature = 0.4f,
          responseSchema = Schema(type = Type.STRING),
          tools = listOf(Tool(googleSearch = GoogleSearch())),
          labels = mapOf("env" to "test"),
          mediaResolution = MediaResolution.MEDIA_RESOLUTION_HIGH,
          serviceTier = ServiceTier.STANDARD,
          responseLogprobs = true,
          routingConfig =
            GenerationConfigRoutingConfig(
              autoMode =
                GenerationConfigRoutingConfigAutoRoutingMode(
                  modelRoutingPreference = ModelRoutingPreference.BALANCED
                )
            ),
          cachedContent = "cachedContents/123",
          seed = 42,
          continuationToken = byteArrayOf(1, 2, 3),
        )
      )

    val converter = Conversions().forRequest(LlmRequest(config = spyConfig))
    converter.generationConfig()
    converter.safetySettings()
    converter.tools()
    converter.toolConfig()
    converter.systemInstruction()
    converter.requestOptions()

    // Positive anti-vacuity assertion: confirms inline Mockito spy intercepts final data-class
    // property getters on GenerateContentConfig.
    verify(spyConfig, atLeastOnce()).temperature
    verify(spyConfig, atLeastOnce()).responseSchema
    verify(spyConfig, atLeastOnce()).tools

    verify(spyConfig, never()).labels
    verify(spyConfig, never()).mediaResolution
    verify(spyConfig, never()).serviceTier
    verify(spyConfig, never()).responseLogprobs
    verify(spyConfig, never()).routingConfig
    verify(spyConfig, never()).cachedContent
    verify(spyConfig, never()).seed
    verify(spyConfig, never()).continuationToken
  }

  @Test
  fun varyingAnyModelConfigKeyField_bustsCache(): Unit = runBlocking {
    val (firebaseAI, createCount) = countingFirebaseAi()
    val model = Firebase.createForTest("gemini-3.1-flash-lite", firebaseAI, maxCachedModels = 32)
    val base = GenerateContentConfig()

    val distinctConfigs =
      listOf(
        base,
        base.copy(temperature = 0.7f),
        base.copy(maxOutputTokens = 256),
        base.copy(topP = 0.9f),
        base.copy(topK = 40),
        base.copy(presencePenalty = 0.3f),
        base.copy(frequencyPenalty = 0.4f),
        base.copy(stopSequences = listOf("STOP")),
        base.copy(candidateCount = 2),
        base.copy(responseMimeType = "application/json"),
        base.copy(responseSchema = Schema(type = Type.OBJECT)),
        base.copy(responseModalities = listOf("TEXT")),
        base.copy(thinkingConfig = ThinkingConfig(includeThoughts = true)),
        base.copy(
          safetySettings =
            listOf(
              SafetySetting(
                category = HarmCategory.HARM_CATEGORY_HARASSMENT,
                threshold = HarmBlockThreshold.BLOCK_ONLY_HIGH,
              )
            )
        ),
        base.copy(tools = listOf(Tool(googleSearch = GoogleSearch()))),
        base.copy(
          toolConfig =
            ToolConfig(
              functionCallingConfig = FunctionCallingConfig(mode = FunctionCallingConfigMode.AUTO)
            )
        ),
        base.copy(systemInstruction = AdkContent.fromText(Role.USER, "sys")),
      )

    assertThat(distinctConfigs).hasSize(17)
    for (cfg in distinctConfigs) {
      val req = LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "hi")), config = cfg)
      model.generateContent(req, stream = false).toList()
    }
    assertThat(createCount.get()).isEqualTo(distinctConfigs.size)

    // Repeating every config must be a 100% cache hit.
    for (cfg in distinctConfigs) {
      val req = LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "again")), config = cfg)
      model.generateContent(req, stream = false).toList()
    }
    assertThat(createCount.get()).isEqualTo(distinctConfigs.size)
  }

  @Test
  fun slowBuildModelOnCacheMiss_doesNotBlockConcurrentCacheHit(): Unit = runBlocking {
    val slowBuildEntered = CountDownLatch(1)
    val releaseSlowBuild = CountDownLatch(1)
    val firebaseAI =
      mock<FirebaseAI> {
        on {
          generativeModel(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
          )
        } doAnswer
          { invocation ->
            val sys = invocation.getArgument<FirebaseContent?>(5)
            val label = (sys?.parts?.singleOrNull() as? TextPart)?.text ?: "none"
            if (label == "slow") {
              slowBuildEntered.countDown()
              assertThat(releaseSlowBuild.await(5, TimeUnit.SECONDS)).isTrue()
            }
            val resp = textResponse("resp-$label")
            mock<GenerativeModel> {
              on { runBlocking { generateContent(any<List<FirebaseContent>>()) } } doReturn resp
            }
          }
      }

    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
    val fastConfig =
      GenerateContentConfig(systemInstruction = AdkContent.fromText(Role.USER, "fast"))
    val slowConfig =
      GenerateContentConfig(systemInstruction = AdkContent.fromText(Role.USER, "slow"))

    // Warm the cache for fastConfig.
    val warm =
      model
        .generateContent(
          LlmRequest(
            contents = listOf(AdkContent.fromText(Role.USER, "warm")),
            config = fastConfig,
          ),
          stream = false,
        )
        .toList()
    assertThat(warm.single().content?.text()).isEqualTo("resp-fast")

    val slowJob =
      async(Dispatchers.IO) {
        model
          .generateContent(
            LlmRequest(
              contents = listOf(AdkContent.fromText(Role.USER, "slow-call")),
              config = slowConfig,
            ),
            stream = false,
          )
          .toList()
      }

    try {
      assertThat(slowBuildEntered.await(5, TimeUnit.SECONDS)).isTrue()

      // While slowConfig is parked inside generativeModel(...), fastConfig must hit without
      // blocking.
      val hitWhileBlocked =
        withTimeout(2_000) {
          async(Dispatchers.Default) {
              model
                .generateContent(
                  LlmRequest(
                    contents = listOf(AdkContent.fromText(Role.USER, "fast-hit")),
                    config = fastConfig,
                  ),
                  stream = false,
                )
                .toList()
            }
            .await()
        }
      assertThat(hitWhileBlocked.single().content?.text()).isEqualTo("resp-fast")
      assertThat(slowJob.isCompleted).isFalse()
    } finally {
      releaseSlowBuild.countDown()
    }
    assertThat(slowJob.await().single().content?.text()).isEqualTo("resp-slow")
  }

  @Test
  fun concurrentColdMissesOnSameConfig_convergeOnSingleCachedInstance(): Unit = runBlocking {
    val startBarrier = CountDownLatch(1)
    val enteredCount = AtomicInteger(0)
    val bothEntered = CountDownLatch(2)
    val releaseBuild = CountDownLatch(1)

    val firebaseAI =
      mock<FirebaseAI> {
        on {
          generativeModel(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
          )
        } doAnswer
          {
            val idx = enteredCount.incrementAndGet()
            bothEntered.countDown()
            assertThat(releaseBuild.await(5, TimeUnit.SECONDS)).isTrue()
            val resp = textResponse("winner-$idx")
            mock<GenerativeModel> {
              on { runBlocking { generateContent(any<List<FirebaseContent>>()) } } doReturn resp
            }
          }
      }

    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
    val sharedConfig = GenerateContentConfig(temperature = 0.6f)
    val req =
      LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "race")), config = sharedConfig)

    val callers =
      (0 until 2).map {
        async(Dispatchers.IO) {
          assertThat(startBarrier.await(5, TimeUnit.SECONDS)).isTrue()
          model.generateContent(req, stream = false).toList().single().content?.text()
        }
      }
    try {
      startBarrier.countDown()
      assertThat(bothEntered.await(5, TimeUnit.SECONDS)).isTrue()
    } finally {
      releaseBuild.countDown()
    }

    val raceResults = callers.awaitAll()
    // Both concurrent callers must observe the single winner stored via getOrPut.
    assertThat(raceResults[0]).isEqualTo(raceResults[1])
    val buildsDuringRace = enteredCount.get()
    assertThat(buildsDuringRace).isAtMost(2)

    // Subsequent calls must reuse that single cached winner without further builds.
    val followUp = model.generateContent(req, stream = false).toList().single().content?.text()
    assertThat(followUp).isEqualTo(raceResults[0])
    assertThat(enteredCount.get()).isEqualTo(buildsDuringRace)
  }

  @Test
  fun concurrentGenerateContentCalls_safelyShareLruCacheAndRouteCorrectly(): Unit = runBlocking {
    val (firebaseAI, createCount) =
      countingFirebaseAi { _, sys ->
        val label = (sys?.parts?.singleOrNull() as? TextPart)?.text ?: "none"
        "out-$label"
      }
    val model = Firebase.createForTest("gemini-3.1-flash-lite", firebaseAI, maxCachedModels = 4)
    val configs =
      (0 until 6).map { i ->
        GenerateContentConfig(systemInstruction = AdkContent.fromText(Role.USER, "cfg-$i"))
      }

    val jobs =
      (0 until 40).map { i ->
        val cfgIndex = i % configs.size
        async(Dispatchers.Default) {
          val req =
            LlmRequest(
              contents = listOf(AdkContent.fromText(Role.USER, "concurrent-$i")),
              config = configs[cfgIndex],
            )
          val responses = model.generateContent(req, stream = i % 2 == 0).toList()
          cfgIndex to responses.last().content?.text()
        }
      }
    val results = jobs.awaitAll()

    assertThat(results).hasSize(40)
    results.forEach { (cfgIndex, text) -> assertThat(text).isEqualTo("out-cfg-$cfgIndex") }
    assertThat(createCount.get()).isAtLeast(configs.size)
  }

  @Test
  fun throwingBuildModel_doesNotCacheFailureInNonStreamingOrStreaming(): Unit = runBlocking {
    val createCount = AtomicInteger(0)
    val failNonStreaming = AtomicBoolean(true)
    val failStreaming = AtomicBoolean(true)
    val response = textResponse("recovered")
    val firebaseAI =
      mock<FirebaseAI> {
        on {
          generativeModel(
            any(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
            anyOrNull(),
          )
        } doAnswer
          { invocation ->
            createCount.incrementAndGet()
            val genCfgBuilder = invocation.getArgument<GenerationConfig?>(1)?.toBuilder()
            if (genCfgBuilder?.temperature == 0.1f && failNonStreaming.compareAndSet(true, false)) {
              throw IllegalStateException("transient non-streaming build error")
            }
            if (genCfgBuilder?.temperature == 0.2f && failStreaming.compareAndSet(true, false)) {
              throw IllegalStateException("transient streaming build error")
            }
            mock<GenerativeModel> {
              on { runBlocking { generateContent(any<List<FirebaseContent>>()) } } doReturn response
              on { generateContentStream(any<List<FirebaseContent>>()) } doAnswer
                {
                  flowOf(response)
                }
            }
          }
      }

    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
    val nonStreamReq =
      LlmRequest(
        contents = listOf(AdkContent.fromText(Role.USER, "hi")),
        config = GenerateContentConfig(temperature = 0.1f),
      )
    val streamReq =
      LlmRequest(
        contents = listOf(AdkContent.fromText(Role.USER, "stream-hi")),
        config = GenerateContentConfig(temperature = 0.2f),
      )

    assertFailsWith<IllegalStateException> {
      model.generateContent(nonStreamReq, stream = false).toList()
    }
    assertThat(model.generateContent(nonStreamReq, stream = false).toList()).hasSize(1)
    assertThat(model.generateContent(nonStreamReq, stream = false).toList()).hasSize(1)

    assertFailsWith<IllegalStateException> {
      model.generateContent(streamReq, stream = true).toList()
    }
    assertThat(model.generateContent(streamReq, stream = true).toList()).isNotEmpty()
    assertThat(model.generateContent(streamReq, stream = true).toList()).isNotEmpty()

    assertThat(createCount.get()).isEqualTo(4)
  }

  @Test
  fun createForTest_rejectsNonPositiveMaxCachedModels() {
    val (firebaseAI, _) = countingFirebaseAi()
    assertFailsWith<IllegalArgumentException> {
      Firebase.createForTest("gemini-3.1-flash-lite", firebaseAI, maxCachedModels = 0)
    }
    assertFailsWith<IllegalArgumentException> {
      Firebase.createForTest("gemini-3.1-flash-lite", firebaseAI, maxCachedModels = -1)
    }
  }

  @Test
  fun callerOwnedCollectionTraversal_runsOutsideCacheLock(): Unit = runBlocking {
    val (firebaseAI, createCount) = countingFirebaseAi()
    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
    val warmConfig = GenerateContentConfig(temperature = 0.1f)

    // Warm the cache first so any lookup path that probes the map under modelCacheLock is active.
    model
      .generateContent(
        LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "warm")), config = warmConfig),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(1)

    val enteredCallerList = CountDownLatch(1)
    val releaseCallerList = CountDownLatch(1)
    val blockingList =
      object : JavaAbstractList<String>() {
        override val size: Int = 2

        private fun awaitRelease() {
          enteredCallerList.countDown()
          assertThat(releaseCallerList.await(5, TimeUnit.SECONDS)).isTrue()
        }

        override fun get(index: Int): String {
          awaitRelease()
          return if (index == 0) "END" else "STOP"
        }

        override fun toArray(): Array<Any?> {
          awaitRelease()
          return arrayOf("END", "STOP")
        }

        override fun <T> toArray(a: Array<T>): Array<T> {
          awaitRelease()
          @Suppress("UNCHECKED_CAST")
          return arrayOf("END", "STOP") as Array<T>
        }
      }

    val blockedJob =
      async(Dispatchers.IO) {
        model
          .generateContent(
            LlmRequest(
              contents = listOf(AdkContent.fromText(Role.USER, "blocked")),
              config = GenerateContentConfig(stopSequences = blockingList),
            ),
            stream = false,
          )
          .toList()
      }

    try {
      assertThat(enteredCallerList.await(5, TimeUnit.SECONDS)).isTrue()
      // If modelCacheLock were held while reading blockingList, this warm lookup would deadlock.
      val hit =
        withTimeout(2_000) {
          async(Dispatchers.Default) {
              model
                .generateContent(
                  LlmRequest(
                    contents = listOf(AdkContent.fromText(Role.USER, "hit")),
                    config = warmConfig,
                  ),
                  stream = false,
                )
                .toList()
            }
            .await()
        }
      assertThat(hit.single().content?.text()).isEqualTo("model-1")
    } finally {
      releaseCallerList.countDown()
    }
    assertThat(blockedJob.await().single().content?.text()).isEqualTo("model-2")
    assertThat(createCount.get()).isEqualTo(2)
  }

  @Test
  fun ignoredNestedFields_andCyclesInsideThem_doNotCrashOrBustCache(): Unit = runBlocking {
    val (firebaseAI, createCount) = countingFirebaseAi()
    val model = Firebase.create("gemini-3.1-flash-lite", firebaseAI)

    val baseSchemaCfg = GenerateContentConfig(responseSchema = Schema(type = Type.STRING))
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "base")),
          config = baseSchemaCfg,
        ),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(1)

    // Cyclic Schema.default and mutable Date leaf in Schema.default are ignored on a warm cache.
    val cyclicList = mutableListOf<Any?>()
    cyclicList.add(cyclicList)
    val cyclicDefaultCfg =
      GenerateContentConfig(responseSchema = Schema(type = Type.STRING, default = cyclicList))
    val dateDefaultCfg =
      GenerateContentConfig(responseSchema = Schema(type = Type.STRING, default = Date(0L)))
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "cyclic-default")),
          config = cyclicDefaultCfg,
        ),
        stream = false,
      )
      .toList()
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "date-default")),
          config = dateDefaultCfg,
        ),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(1)

    // Cyclic and mutable Schema.additionalProperties are ignored on both empty and warm caches.
    val emptyModel = Firebase.create("gemini-3.1-flash-lite", firebaseAI)
    val cyclicProps = mutableMapOf<String, Schema>()
    val inner = Schema(type = Type.OBJECT, properties = cyclicProps)
    val outer = Schema(type = Type.STRING, additionalProperties = inner)
    cyclicProps["self"] = outer
    emptyModel
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "empty-cyclic-ap")),
          config = GenerateContentConfig(responseSchema = outer),
        ),
        stream = false,
      )
      .toList()
    val mutableApEnum = mutableListOf("A")
    val apCfg =
      GenerateContentConfig(
        responseSchema =
          Schema(
            type = Type.STRING,
            additionalProperties = Schema(type = Type.STRING, enum = mutableApEnum),
          )
      )
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "warm-cyclic-ap")),
          config = GenerateContentConfig(responseSchema = outer),
        ),
        stream = false,
      )
      .toList()
    mutableApEnum.add("B")
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "warm-mut-ap")),
          config = apCfg,
        ),
        stream = false,
      )
      .toList()
    // Only the separate emptyModel instance built a model; `model` hit on all ignored variants.
    assertThat(createCount.get()).isEqualTo(2)

    // Retrieval branch stays selectable (returns null, does not throw Unsupported tool type) and
    // shares one entry regardless of ignored retrieval payload.
    val retrievalCfg1 =
      GenerateContentConfig(
        tools =
          listOf(Tool(retrieval = Retrieval(vertexAiSearch = VertexAISearch(datastore = "ds-1"))))
      )
    val retrievalCfg2 =
      GenerateContentConfig(
        tools =
          listOf(Tool(retrieval = Retrieval(vertexAiSearch = VertexAISearch(datastore = "ds-2"))))
      )
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "r1")),
          config = retrievalCfg1,
        ),
        stream = false,
      )
      .toList()
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "r2")),
          config = retrievalCfg2,
        ),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(3)

    // GoogleSearch.excludeDomains, GoogleMaps.enableWidget, FunctionDeclaration.response, and
    // Part.partMetadata are ignored by Firebase AI and do not bust the cache.
    val ignoredToolsCfg1 =
      GenerateContentConfig(
        tools =
          listOf(
            Tool(googleSearch = GoogleSearch(excludeDomains = mutableListOf("a.example"))),
            Tool(googleMaps = GoogleMaps(enableWidget = true)),
            Tool(
              functionDeclarations =
                listOf(
                  FunctionDeclaration(
                    name = "fn",
                    description = "d",
                    response = Schema(type = Type.STRING),
                  )
                )
            ),
          ),
        systemInstruction =
          AdkContent(
            role = Role.USER,
            parts = listOf(Part(text = "hi", partMetadata = mapOf("k" to 1))),
          ),
      )
    val ignoredToolsCfg2 =
      GenerateContentConfig(
        tools =
          listOf(
            Tool(googleSearch = GoogleSearch(excludeDomains = mutableListOf("b.example"))),
            Tool(googleMaps = GoogleMaps(enableWidget = false)),
            Tool(
              functionDeclarations =
                listOf(
                  FunctionDeclaration(
                    name = "fn",
                    description = "d",
                    response = Schema(type = Type.INTEGER),
                  )
                )
            ),
          ),
        systemInstruction =
          AdkContent(
            role = Role.USER,
            parts = listOf(Part(text = "hi", partMetadata = mapOf("k" to Date(0L)))),
          ),
      )
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "t1")),
          config = ignoredToolsCfg1,
        ),
        stream = false,
      )
      .toList()
    model
      .generateContent(
        LlmRequest(
          contents = listOf(AdkContent.fromText(Role.USER, "t2")),
          config = ignoredToolsCfg2,
        ),
        stream = false,
      )
      .toList()
    assertThat(createCount.get()).isEqualTo(4)
  }

  @Test
  fun uncacheableConsumedPayloads_bypassCacheAndPreserveLruBoundAndJsonElements(): Unit =
    runBlocking {
      // Cyclic map in FunctionResponse.response returns null key on both cold and warm caches.
      val cyclicMap = mutableMapOf<String, Any?>()
      cyclicMap["self"] = cyclicMap
      val cyclicRespCfg =
        GenerateContentConfig(
          systemInstruction =
            AdkContent(
              role = Role.USER,
              parts =
                listOf(Part(functionResponse = FunctionResponse(name = "f", response = cyclicMap))),
            )
        )
      assertThat(Firebase.cacheKeyForTest(cyclicRespCfg)).isNull()

      // Mutable non-JSON leaf (Date) and non-finite floats bypass the cache.
      val mutableDate = Date(0L)
      val dateRespCfg =
        GenerateContentConfig(
          systemInstruction =
            AdkContent(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse =
                      FunctionResponse(name = "f", response = mapOf("when" to mutableDate))
                  )
                ),
            )
        )
      assertThat(Firebase.cacheKeyForTest(dateRespCfg)).isNull()
      val nanRespCfg =
        GenerateContentConfig(
          systemInstruction =
            AdkContent(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse =
                      FunctionResponse(name = "f", response = mapOf("x" to Double.NaN))
                  )
                ),
            )
        )
      assertThat(Firebase.cacheKeyForTest(nanRespCfg)).isNull()

      // Exponential DAG (2^30 paths) and excessive nesting depth (100) bypass quickly.
      var dag: Any = "leaf"
      repeat(30) { dag = listOf(dag, dag) }
      val dagRespCfg =
        GenerateContentConfig(
          systemInstruction =
            AdkContent(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse = FunctionResponse(name = "f", response = mapOf("d" to dag))
                  )
                ),
            )
        )
      assertThat(Firebase.cacheKeyForTest(dagRespCfg)).isNull()

      var deep: Any = "leaf"
      repeat(100) { deep = listOf(deep) }
      val deepRespCfg =
        GenerateContentConfig(
          systemInstruction =
            AdkContent(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse = FunctionResponse(name = "f", response = mapOf("d" to deep))
                  )
                ),
            )
        )
      assertThat(Firebase.cacheKeyForTest(deepRespCfg)).isNull()

      // Small shared DAG schemas still cache cleanly.
      val sharedLeaf = Schema(type = Type.STRING, enum = listOf("A", "B"))
      val smallDagCfg =
        GenerateContentConfig(
          responseSchema =
            Schema(
              type = Type.OBJECT,
              properties = mapOf("first" to sharedLeaf, "second" to sharedLeaf),
            )
        )
      val (firebaseAI, createCount) = countingFirebaseAi()
      val model = Firebase.createForTest("gemini-3.1-flash-lite", firebaseAI, maxCachedModels = 1)
      model
        .generateContent(
          LlmRequest(
            contents = listOf(AdkContent.fromText(Role.USER, "d1")),
            config = smallDagCfg,
          ),
          stream = false,
        )
        .toList()
      model
        .generateContent(
          LlmRequest(
            contents = listOf(AdkContent.fromText(Role.USER, "d2")),
            config = smallDagCfg,
          ),
          stream = false,
        )
        .toList()
      assertThat(createCount.get()).isEqualTo(1)

      // JsonObject and JsonArray values stay JsonElement, match plain Map/List, and convert.
      val jsonObj = JsonObject(mapOf("nested" to JsonArray(listOf(JsonPrimitive("ok")))))
      val jsonCfg =
        GenerateContentConfig(
          systemInstruction =
            AdkContent(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse =
                      FunctionResponse(name = "f", response = mapOf("payload" to jsonObj))
                  )
                ),
            )
        )
      val plainCfg =
        GenerateContentConfig(
          systemInstruction =
            AdkContent(
              role = Role.USER,
              parts =
                listOf(
                  Part(
                    functionResponse =
                      FunctionResponse(
                        name = "f",
                        response = mapOf("payload" to mapOf("nested" to listOf("ok"))),
                      )
                  )
                ),
            )
        )
      assertThat(Firebase.cacheKeyForTest(jsonCfg)).isNotNull()
      assertThat(Firebase.cacheKeyForTest(jsonCfg)).isEqualTo(Firebase.cacheKeyForTest(plainCfg))
      model
        .generateContent(
          LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "j1")), config = jsonCfg),
          stream = false,
        )
        .toList()
      model
        .generateContent(
          LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "j2")), config = plainCfg),
          stream = false,
        )
        .toList()
      assertThat(createCount.get()).isEqualTo(2)

      // End-to-end bypass on depth > MAX_KEY_DEPTH: builds each time and does not evict jsonCfg.
      model
        .generateContent(
          LlmRequest(
            contents = listOf(AdkContent.fromText(Role.USER, "deep1")),
            config = deepRespCfg,
          ),
          stream = false,
        )
        .toList()
      model
        .generateContent(
          LlmRequest(
            contents = listOf(AdkContent.fromText(Role.USER, "deep2")),
            config = deepRespCfg,
          ),
          stream = false,
        )
        .toList()
      assertThat(createCount.get()).isEqualTo(4)

      // jsonCfg must still be cached in the single-slot LRU cache after the two bypass calls.
      model
        .generateContent(
          LlmRequest(contents = listOf(AdkContent.fromText(Role.USER, "j3")), config = jsonCfg),
          stream = false,
        )
        .toList()
      assertThat(createCount.get()).isEqualTo(4)
    }

  @Test
  fun conversions_defensivelyCopiesConfigLists() {
    val stops = mutableListOf("END")
    val allowed = mutableListOf("run")
    val enumValues = mutableListOf("YES")
    val config =
      GenerateContentConfig(
        stopSequences = stops,
        responseSchema = Schema(type = Type.STRING, enum = enumValues),
        toolConfig =
          ToolConfig(
            functionCallingConfig =
              FunctionCallingConfig(
                mode = FunctionCallingConfigMode.ANY,
                allowedFunctionNames = allowed,
              )
          ),
      )

    val converter = Conversions().forRequest(LlmRequest(config = config))
    val genConfig = converter.generationConfig()
    val toolConfig = converter.toolConfig()

    stops.add("LATER")
    allowed.add("other")
    enumValues.add("NO")

    val genBuilder = genConfig.toBuilder()
    assertThat(genBuilder.stopSequences).containsExactly("END")
    assertThat(genBuilder.responseSchema?.enum).containsExactly("YES")
    assertThat(toolConfig).isNotNull()
    val fnCfg =
      toolConfig!!::class
        .java
        .getDeclaredField("functionCallingConfig")
        .apply { isAccessible = true }
        .get(toolConfig)!!
    val capturedAllowed =
      fnCfg::class
        .java
        .getDeclaredField("allowedFunctionNames")
        .apply { isAccessible = true }
        .get(fnCfg) as List<*>
    assertThat(capturedAllowed).containsExactly("run")
  }

  @Test
  fun firebaseBytecode_hidesInternalCacheConstantsTypesAndTestHooksFromJava() {
    val publicConstructors =
      Firebase::class
        .java
        .declaredConstructors
        .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }
    assertThat(publicConstructors).isEmpty()

    val publicFieldNames =
      Firebase::class
        .java
        .declaredFields
        .filter { Modifier.isPublic(it.modifiers) }
        .map { it.name }
    assertThat(publicFieldNames).doesNotContain("DEFAULT_MAX_CACHED_MODELS")

    val modelConfigKeyClass =
      Firebase::class.java.declaredClasses.singleOrNull { it.simpleName == "ModelConfigKey" }
    assertThat(modelConfigKeyClass).isNotNull()
    assertThat(Modifier.isPrivate(modelConfigKeyClass!!.modifiers)).isTrue()

    val companionMethods = Firebase.Companion::class.java.declaredMethods
    val testHookNames = setOf("createForTest", "cacheKeyForTest")
    for (hookName in testHookNames) {
      val matches = companionMethods.filter { it.name.startsWith(hookName) }
      assertThat(matches).isNotEmpty()
      matches.forEach { method -> assertThat(method.isSynthetic).isTrue() }
    }
    assertThat(companionMethods.filter { it.name.startsWith("probeKeyForTest") }).isEmpty()
    assertThat(companionMethods.filter { it.name.startsWith("modelConfigKeyFieldNamesForTest") })
      .isEmpty()
  }
}
