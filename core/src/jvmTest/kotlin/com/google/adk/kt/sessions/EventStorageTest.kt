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

@file:OptIn(ExperimentalAuthApi::class)

package com.google.adk.kt.sessions

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthConfigSerializer
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.AuthCredentialSerializer
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.auth.CredentialKey
import com.google.adk.kt.auth.RequestCredentialArgs
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.auth.SecretSerializer
import com.google.adk.kt.auth.SignInRequest
import com.google.adk.kt.auth.adkSecretRevealingJson
import com.google.adk.kt.auth.findCredentialRequest
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.EventCompaction
import com.google.adk.kt.events.ToolConfirmation
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.serialization.jsonElementToAny
import com.google.adk.kt.testing.modelMessage
import com.google.adk.kt.testing.testApiKeyConfig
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
import com.google.adk.kt.types.Outcome
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.PartMediaResolution
import com.google.adk.kt.types.PartialArg
import com.google.adk.kt.types.PartialArgValue
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolResponse
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.VideoMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class EventStorageTest {

  @Test
  fun forStorage_functionCallWithATypedCredential_leavesItsSecretOut() {
    val call = FunctionCall("f", mapOf("key" to AuthCredential.ApiKey(Secret("sk-123"))))
    val event = Event(author = "agent", content = modelMessage(Part(functionCall = call)))

    val stored = event.forStorage()

    assertEquals(
      mapOf("key" to mapOf("authType" to "apiKey")),
      stored.content!!.parts.single().functionCall!!.args,
    )
  }

  @Test
  fun forStorage_functionResponseWithATypedCredential_leavesItsSecretOut() {
    val response = FunctionResponse("f", mapOf("key" to AuthCredential.ApiKey(Secret("sk-123"))))
    val event = Event(author = "user", content = userMessage(Part(functionResponse = response)))

    val stored = event.forStorage()

    assertEquals(
      mapOf("key" to mapOf("authType" to "apiKey")),
      stored.content!!.parts.single().functionResponse!!.response,
    )
  }

  @Test
  fun forStorage_compactionWithATypedCredential_leavesItsSecretOut() {
    val call = FunctionCall("f", mapOf("key" to AuthCredential.ApiKey(Secret("sk-123"))))
    val compaction =
      EventCompaction(
        startTimestamp = 1,
        endTimestamp = 2,
        compactedContent = modelMessage(Part(functionCall = call)),
      )
    val event = Event(author = "agent", actions = EventActions(compaction = compaction))

    val stored = event.forStorage()

    assertEquals(
      mapOf("key" to mapOf("authType" to "apiKey")),
      stored.actions.compaction!!.compactedContent.parts.single().functionCall!!.args,
    )
  }

  @Test
  fun forStorage_customMetadataWithATypedCredential_leavesItsSecretOut() {
    val credential = AuthCredential.ApiKey(Secret("sk-123"))
    val event = Event(author = "agent", customMetadata = mapOf("key" to credential, "turn" to 2L))

    val stored = event.forStorage()

    assertEquals(mapOf("key" to mapOf("authType" to "apiKey"), "turn" to 2L), stored.customMetadata)
  }

  @Test
  fun forStorage_toolConfirmationPayloadWithATypedCredential_leavesItsSecretOut() {
    val payload = mapOf("key" to AuthCredential.ApiKey(Secret("sk-123")))
    val actions =
      EventActions(
        requestedToolConfirmations =
          mutableMapOf(
            "call-1" to ToolConfirmation(confirmed = false, payload = payload, hint = "ok?")
          )
      )
    val event = Event(author = "agent", actions = actions)

    val stored = event.forStorage()

    assertEquals(
      mapOf(
        "call-1" to
          ToolConfirmation(
            confirmed = false,
            payload = mapOf("key" to mapOf("authType" to "apiKey")),
            hint = "ok?",
          )
      ),
      stored.actions.requestedToolConfirmations,
    )
  }

  @Test
  fun forStorage_stateDeltaOutputAndRequestedAuthConfigs_keepTheirCredentials() {
    val credential = AuthCredential.ApiKey(Secret("sk-123"))
    val config = testApiKeyConfig(rawKey = "sk-123")
    val event =
      Event(
        author = "agent",
        content = modelMessage("text"),
        output = mapOf("key" to credential),
        actions =
          EventActions(requestedAuthConfigs = mutableMapOf("call-1" to config)).apply {
            stateDelta["key"] = credential
          },
      )

    val stored = event.forStorage()

    assertEquals(mapOf("key" to credential), stored.output)
    assertEquals(mapOf<String, Any>("key" to credential), stored.actions.stateDelta)
    assertEquals(mapOf("call-1" to config), stored.actions.requestedAuthConfigs)
  }

  @Test
  fun forStorage_contentWithoutCredentials_isUnchanged() {
    val call = FunctionCall("f", mapOf("query" to "ADK", "limit" to 3L), id = "call-1")
    val event =
      Event(
        author = "agent",
        content = modelMessage(Part(text = "Looking"), Part(functionCall = call)),
      )

    val stored = event.forStorage()

    assertEquals(event, stored)
  }

  @Test
  @OptIn(FrameworkInternalApi::class, SecretAccess::class)
  fun forStorage_signInRequest_stillMatchesItsConfigAfterAReload() {
    val config =
      AuthConfig(
        AuthScheme.OpenIdConnect(
          authorizationEndpoint = "https://a/auth",
          tokenEndpoint = "https://a/token",
          scopes = listOf("openid"),
        ),
        exchangedAuthCredential =
          AuthCredential.OAuth2(clientId = "cid", codeVerifier = Secret("verifier-sentinel")),
        credentialKey = CredentialKey("key"),
      )
    val args = RequestCredentialArgs("call-1", config).toMap()
    val call = FunctionCall(FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME, args, id = "req-1")
    val event = Event(author = "agent", content = modelMessage(Part(functionCall = call)))

    val json = adkSecretRevealingJson.encodeToString(Event.serializer(), event.forStorage())
    val reloaded = adkJson.decodeFromString(Event.serializer(), json)

    assertEquals(
      RequestCredentialArgs("call-1", config),
      listOf(reloaded).findCredentialRequest("req-1", mapOf("call-1" to listOf(config))),
    )
  }

  @Test
  @OptIn(FrameworkInternalApi::class, SecretAccess::class)
  fun forStorage_functionResponseMedia_survivesAReload() {
    val response =
      FunctionResponse(
        name = "render_chart",
        id = "call-1",
        parts =
          listOf(
            FunctionResponsePart(
              inlineData = FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(1))
            ),
            FunctionResponsePart(
              fileData = FunctionResponseFileData(mimeType = "image/png", fileUri = "gs://b/c.png")
            ),
          ),
      )
    val event = Event(author = "user", content = userMessage(Part(functionResponse = response)))

    // Written and read back as a session store does.
    val json = adkSecretRevealingJson.encodeToString(Event.serializer(), event.forStorage())

    assertEquals(event, adkJson.decodeFromString(Event.serializer(), json))
  }

  @Test
  fun forStorage_signInResponse_keepsItsToken() {
    val request = SignInRequest("req-1", testApiKeyConfig(credentialKey = "key"))
    val event =
      Event(
        author = "user",
        content = request.createResponse(AuthCredential.ApiKey(Secret("sk-123"))),
      )

    val stored = event.forStorage()

    assertEquals(event, stored)
  }

  @Test
  fun forStorage_closedPartsAndMediaPayloads_areReusedByReference() {
    val inlineBytes = byteArrayOf(1, 2, 3, 4)
    val signatureBytes = byteArrayOf(5, 6, 7)
    val responseBytes = byteArrayOf(8, 9, 10)
    val textPart = Part(text = "hello")
    val blobPart = Part(inlineData = Blob(mimeType = "image/png", data = inlineBytes))
    val thoughtPart = Part(thought = true, text = "hmm", thoughtSignature = signatureBytes)
    val responsePart =
      FunctionResponsePart(
        inlineData = FunctionResponseBlob(mimeType = "image/png", data = responseBytes)
      )
    val fnResponse =
      FunctionResponse(
        name = "render",
        response = mapOf("ok" to true),
        parts = listOf(responsePart),
      )
    val fnResponsePart = Part(functionResponse = fnResponse)
    val callSigBytes = byteArrayOf(11, 12, 13)
    val scrubbedCallWithSig =
      Part(
        functionCall = FunctionCall("search", mapOf("q" to "adk")),
        thoughtSignature = callSigBytes,
        inlineData = Blob(mimeType = "image/png", data = inlineBytes),
      )
    val emptyCallPart = Part(functionCall = FunctionCall("ping"))
    val event =
      Event(
        author = "model",
        content =
          Content(
            "model",
            listOf(
              textPart,
              blobPart,
              thoughtPart,
              fnResponsePart,
              emptyCallPart,
              scrubbedCallWithSig,
            ),
          ),
      )

    val stored = event.forStorage()
    val storedParts = stored.content!!.parts

    assertSame(textPart, storedParts[0])
    assertSame(blobPart, storedParts[1])
    assertSame(inlineBytes, storedParts[1].inlineData!!.data)
    assertSame(thoughtPart, storedParts[2])
    assertSame(signatureBytes, storedParts[2].thoughtSignature)
    assertSame(fnResponse.parts, storedParts[3].functionResponse!!.parts)
    assertSame(responseBytes, storedParts[3].functionResponse!!.parts.single().inlineData!!.data)
    assertSame(emptyCallPart, storedParts[4])
    assertNotSame(scrubbedCallWithSig, storedParts[5])
    assertSame(callSigBytes, storedParts[5].thoughtSignature)
    assertSame(inlineBytes, storedParts[5].inlineData!!.data)
  }

  @Test
  @OptIn(FrameworkInternalApi::class, SecretAccess::class)
  fun forStorage_signInPartWithSiblingFields_scrubsOnlyNonSignInFields() {
    val secret = AuthCredential.ApiKey(Secret("sk-sibling-secret"))
    val config = testApiKeyConfig(rawKey = "sk-keep-req")
    val signInCall =
      FunctionCall(
        FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME,
        RequestCredentialArgs("call-1", config).toMap(),
        id = "req-1",
      )
    val signInRequest = SignInRequest("req-2", testApiKeyConfig(credentialKey = "key"))
    val signInResp =
      signInRequest
        .createResponse(AuthCredential.ApiKey(Secret("sk-keep-resp")))
        .parts
        .single()
        .functionResponse!!

    val cases =
      listOf(
        // Sign-in call + partMetadata credential.
        Triple(
          Part(
            functionCall = signInCall,
            partMetadata = mapOf("leak" to secret, "keep" to "sibling-meta"),
          ),
          "sk-keep-req",
          listOf("sibling-meta"),
        ),
        // Sign-in response + toolCall / toolResponse credentials.
        Triple(
          Part(
            functionResponse = signInResp,
            toolCall = ToolCall(id = "t1", args = mapOf("leak" to secret, "keep" to "sibling-tc")),
            toolResponse =
              ToolResponse(id = "t1", response = mapOf("leak" to secret, "keep" to "sibling-tr")),
          ),
          "sk-keep-resp",
          listOf("sibling-tc", "sibling-tr"),
        ),
        // Sign-in call + unrelated non-sign-in functionResponse credential.
        Triple(
          Part(
            functionCall = signInCall,
            functionResponse =
              FunctionResponse("other", mapOf("leak" to secret, "keep" to "sibling-fr")),
          ),
          "sk-keep-req",
          listOf("sibling-fr"),
        ),
        // Sign-in response + unrelated non-sign-in functionCall and partMetadata credentials.
        Triple(
          Part(
            functionResponse = signInResp,
            functionCall = FunctionCall("other", mapOf("leak" to secret, "keep" to "sibling-fc")),
            partMetadata = mapOf("leak" to secret, "keep" to "sibling-pm"),
          ),
          "sk-keep-resp",
          listOf("sibling-fc", "sibling-pm"),
        ),
      )

    for ((part, expectedKept, expectedSiblings) in cases) {
      val stored = Event(author = "agent", content = modelMessage(part)).forStorage()
      val json = adkSecretRevealingJson.encodeToString(Event.serializer(), stored)
      assertFalse(json.contains("sk-sibling-secret"), "Sibling secret leaked in: $json")
      assertTrue(json.contains(expectedKept), "Sign-in secret missing in: $json")
      for (marker in expectedSiblings) {
        assertTrue(json.contains(marker), "Non-secret sibling '$marker' dropped in: $json")
      }
    }
  }

  @Test
  @OptIn(FrameworkInternalApi::class, SecretAccess::class)
  fun forStorage_mutationsAfterCall_cannotInjectSecretsIntoSnapshot() {
    val secret = AuthCredential.ApiKey(Secret("sk-late-secret"))
    val mutableArgs = mutableMapOf<String, Any?>()
    val mutableResp = mutableMapOf<String, Any?>()
    val mutableToolArgs = mutableMapOf<String, Any?>()
    val mutableToolResp = mutableMapOf<String, Any?>()
    val mutableMetadata = mutableMapOf<String, Any?>()
    val mutableNestedMap = mutableMapOf<String, Any?>("ok" to "v")
    val mutableNestedList = mutableListOf<Any?>("a")
    val mutableNonEmptyArgs =
      mutableMapOf<String, Any?>("m" to mutableNestedMap, "l" to mutableNestedList)
    val mutableCustom = mutableMapOf<String, Any?>()
    val mutablePayload = mutableMapOf<String, Any?>("k" to "v")
    val mutableConfirmations =
      mutableMapOf("c0" to ToolConfirmation(confirmed = true, payload = mutablePayload))
    val mutableEmptyConfirmations = mutableMapOf<String, ToolConfirmation>()
    val mutableCompactedParts = mutableListOf(Part(text = "summary"))
    val mutableEmptyParts = mutableListOf<Part>()
    val mutableParts =
      mutableListOf(
        Part(
          functionCall = FunctionCall("f", mutableArgs),
          functionResponse = FunctionResponse("r", mutableResp),
          toolCall = ToolCall(id = "tc", args = mutableToolArgs),
          toolResponse = ToolResponse(id = "tc", response = mutableToolResp),
          partMetadata = mutableMetadata,
        ),
        Part(functionCall = FunctionCall("f2", mutableNonEmptyArgs)),
      )
    val actions =
      EventActions(
        requestedToolConfirmations = mutableConfirmations,
        compaction =
          EventCompaction(
            startTimestamp = 1,
            endTimestamp = 2,
            compactedContent = Content("model", mutableCompactedParts),
          ),
      )
    val event =
      Event(
        author = "agent",
        content = Content("model", mutableParts),
        customMetadata = mutableCustom,
        actions = actions,
      )
    val emptyEvent =
      Event(
        author = "agent",
        content = Content("model", mutableEmptyParts),
        actions = EventActions(requestedToolConfirmations = mutableEmptyConfirmations),
      )

    val stored = event.forStorage()
    val storedEmpty = emptyEvent.forStorage()

    // Mutate every original mutable container after forStorage() returns.
    mutableArgs["leak"] = secret
    mutableResp["leak"] = secret
    mutableToolArgs["leak"] = secret
    mutableToolResp["leak"] = secret
    mutableMetadata["leak"] = secret
    mutableNestedMap["leak"] = secret
    mutableNestedList += secret
    mutableNonEmptyArgs["leak"] = secret
    mutableCustom["leak"] = secret
    mutablePayload["leak"] = secret
    mutableConfirmations["c1"] = ToolConfirmation(confirmed = false, payload = secret)
    mutableEmptyConfirmations["c1"] = ToolConfirmation(confirmed = false, payload = secret)
    mutableCompactedParts += Part(functionCall = FunctionCall("h", mapOf("k" to secret)))
    mutableEmptyParts += Part(functionCall = FunctionCall("g", mapOf("leak" to secret)))
    mutableParts += Part(functionCall = FunctionCall("g", mapOf("leak" to secret)))
    actions.compaction =
      EventCompaction(
        startTimestamp = 1,
        endTimestamp = 2,
        compactedContent =
          modelMessage(Part(functionCall = FunctionCall("h", mapOf("k" to secret)))),
      )

    val firstPart = stored.content!!.parts[0]
    assertNotSame(mutableParts, stored.content!!.parts)
    assertNotSame(mutableArgs, firstPart.functionCall!!.args)
    assertNotSame(mutableResp, firstPart.functionResponse!!.response)
    assertNotSame(mutableToolArgs, firstPart.toolCall!!.args)
    assertNotSame(mutableToolResp, firstPart.toolResponse!!.response)
    assertNotSame(mutableMetadata, firstPart.partMetadata)
    assertNotSame(mutableNonEmptyArgs, stored.content!!.parts[1].functionCall!!.args)
    assertNotSame(mutableCustom, stored.customMetadata)
    assertNotSame(mutableConfirmations, stored.actions.requestedToolConfirmations)
    assertNotSame(mutableEmptyParts, storedEmpty.content!!.parts)
    assertNotSame(mutableEmptyConfirmations, storedEmpty.actions.requestedToolConfirmations)
    val json = adkSecretRevealingJson.encodeToString(Event.serializer(), stored)
    val emptyJson = adkSecretRevealingJson.encodeToString(Event.serializer(), storedEmpty)
    assertFalse(json.contains("sk-late-secret"), "Post-forStorage mutation leaked in: $json")
    assertFalse(emptyJson.contains("sk-late-secret"), "Post-forStorage mutation leaked: $emptyJson")
  }

  @Test
  @OptIn(FrameworkInternalApi::class, SecretAccess::class)
  fun forStorage_matchesLegacyRoundTripAcrossCorpus() {
    val secret = AuthCredential.ApiKey(Secret("sk-corpus"))
    val nestedSignIn =
      Part(
        functionCall =
          FunctionCall(
            FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME,
            RequestCredentialArgs("c", testApiKeyConfig(rawKey = "sk-nested-signin")).toMap(),
          )
      )
    val markerKey = "__ADK_SENTINEL_REMOVED__"
    val corpus =
      listOf(
        Event(author = "model", content = modelMessage("plain text")),
        Event(author = "model", content = Content("model", emptyList())),
        Event(
          author = "user",
          content =
            Content(
              "user",
              listOf(
                Part(inlineData = Blob(mimeType = "image/png", data = byteArrayOf(1, 2, -1))),
                Part(fileData = FileData(mimeType = "application/pdf", fileUri = "gs://b/f.pdf")),
                Part(thought = true, text = "t", thoughtSignature = byteArrayOf(9, 8)),
                Part(
                  videoMetadata =
                    VideoMetadata(startOffset = (-5).seconds, endOffset = 3600.seconds, fps = 2.5)
                ),
                Part(executableCode = ExecutableCode(code = "print(1)")),
                Part(
                  codeExecutionResult =
                    CodeExecutionResult(outcome = Outcome.OUTCOME_OK, output = "1")
                ),
                Part(mediaResolution = PartMediaResolution(numTokens = 256)),
              ),
            ),
        ),
        Event(
          author = "model",
          content =
            modelMessage(
              Part(
                functionCall =
                  FunctionCall(
                    name = "complex",
                    id = "c1",
                    args =
                      mapOf(
                        "int" to 3,
                        "short" to 2.toShort(),
                        "byte" to 1.toByte(),
                        "float" to 1.5f,
                        "nullVal" to null,
                        "removed" to State.REMOVED,
                        "nestedMarker" to mapOf(markerKey to true),
                        "emptyObj" to JsonObject(emptyMap()),
                        "obj" to JsonObject(mapOf("a" to JsonPrimitive(1))),
                        "emptyArr" to JsonArray(emptyList()),
                        "arr" to JsonArray(listOf(JsonPrimitive("x"))),
                        "sci" to Json.parseToJsonElement("1e3"),
                        "nestedContent" to modelMessage(Part(partMetadata = mapOf("k" to secret))),
                        "nestedPart" to nestedSignIn,
                        "nestedSchema" to Schema(type = Type.OBJECT, additionalProperties = secret),
                        "nestedConfig" to testApiKeyConfig(rawKey = "sk-corpus-cfg"),
                        "collidingKeys" to mapOf(1 to "int", "1" to "str"),
                        "markerKeyObj" to
                          mapOf(
                            object {
                              override fun toString(): String = markerKey
                            } to true
                          ),
                        "secret" to Secret("sk-raw"),
                      ),
                    partialArgs =
                      listOf(
                        PartialArg(PartialArgValue.BoolValue(true), "$.a"),
                        PartialArg(PartialArgValue.NumberValue(4.5), "$.b"),
                        PartialArg(PartialArgValue.StringValue("s"), "$.c"),
                        PartialArg(PartialArgValue.NullValue, "$.d"),
                      ),
                    willContinue = false,
                  )
              )
            ),
        ),
        // Outer typed map with sole REMOVED_MARKER key must stay a Map, not collapse.
        Event(
          author = "model",
          content =
            modelMessage(
              Part(
                functionCall = FunctionCall("marker", mapOf(markerKey to true)),
                partMetadata = mapOf(markerKey to true),
              )
            ),
          customMetadata = mapOf(markerKey to true),
        ),
        Event(
          author = "model",
          content =
            modelMessage(
              Part(
                toolCall = ToolCall(id = "tc1", args = mapOf("k" to secret, "n" to 1)),
                toolResponse = ToolResponse(id = "tc1", response = mapOf("k" to secret, "n" to 2)),
                functionCall = FunctionCall("call_with_sig", mapOf("k" to secret, "q" to "ok")),
                thoughtSignature = byteArrayOf(3, 4, 5),
                partMetadata = mapOf("meta" to secret, "ok" to "yes"),
                functionResponse =
                  FunctionResponse(
                    name = "render",
                    id = "r1",
                    response = mapOf("k" to secret, "count" to 4),
                    parts =
                      listOf(
                        FunctionResponsePart(
                          inlineData =
                            FunctionResponseBlob(mimeType = "image/png", data = byteArrayOf(7, 8))
                        )
                      ),
                  ),
              )
            ),
        ),
        Event(
          author = "model",
          customMetadata = emptyMap(),
          actions =
            EventActions(
              requestedToolConfirmations =
                mutableMapOf(
                  "c1" to ToolConfirmation(confirmed = true, payload = mapOf(markerKey to true))
                )
            ),
        ),
      )

    for (event in corpus) {
      val actual = event.forStorage()
      val expected = event.legacyForStorage()
      assertEquals(expected, actual, "Mismatch for event: $event")
      val actualJson = adkSecretRevealingJson.encodeToString(Event.serializer(), actual)
      val expectedJson = adkSecretRevealingJson.encodeToString(Event.serializer(), expected)
      assertEquals(expectedJson, actualJson, "JSON mismatch for event: $event")
      assertFalse(actualJson.contains("sk-corpus"), "Secret leaked in: $actualJson")
      assertFalse(actualJson.contains("sk-nested-signin"), "Nested sign-in leaked: $actualJson")
      assertFalse(actualJson.contains("sk-raw"), "Raw secret leaked in: $actualJson")
    }

    // Unsupported non-JSON-native values and non-finite Doubles still fail identically.
    class Unsupported
    val failingEvents =
      listOf(
        Event(
          author = "model",
          content =
            modelMessage(Part(functionCall = FunctionCall("x", mapOf("u" to Unsupported())))),
        ),
        Event(
          author = "model",
          content = modelMessage(Part(functionCall = FunctionCall("x", mapOf("d" to Double.NaN)))),
        ),
        Event(
          author = "model",
          content =
            modelMessage(
              Part(functionCall = FunctionCall("x", mapOf("d" to Double.POSITIVE_INFINITY)))
            ),
        ),
        Event(
          author = "model",
          content =
            modelMessage(
              Part(functionCall = FunctionCall("x", mapOf("m" to mapOf(markerKey to Double.NaN))))
            ),
        ),
      )
    for (bad in failingEvents) {
      assertFailsWith<IllegalArgumentException> { bad.legacyForStorage() }
      assertFailsWith<IllegalArgumentException> { bad.forStorage() }
    }
  }

  @Test
  @OptIn(ExperimentalSerializationApi::class, FrameworkInternalApi::class)
  fun eventDescriptor_freeFormPathsMatchForStorageContract() {
    val paths = mutableSetOf<String>()
    collectFreeFormPaths(Event.serializer().descriptor, "Event", emptySet(), paths)
    assertEquals(
      setOf(
        "Event.content.parts[].functionCall.args<value>",
        "Event.content.parts[].functionResponse.response<value>",
        "Event.content.parts[].toolCall.args<value>",
        "Event.content.parts[].toolResponse.response<value>",
        "Event.content.parts[].partMetadata<value>",
        "Event.customMetadata<value>",
        "Event.output",
        "Event.actions.stateDelta<value>",
        "Event.actions.requestedToolConfirmations<value>.payload",
        // Closed Route type whose custom serializer delegates to JsonElement's descriptor.
        "Event.actions.route[]",
        // Closed recursive TypedData self-references (explicitly recorded so new cycles under Part
        // cannot silently hide free-form fields).
        "Event.actions.agentState<com.google.adk.kt.agents.TypedData.ListValue>.elements[]" +
          "<recursive:com.google.adk.kt.agents.TypedData>",
        "Event.actions.agentState<com.google.adk.kt.agents.TypedData.MapValue>.fields<value>" +
          "<recursive:com.google.adk.kt.agents.TypedData>",
        "Event.actions.compaction.compactedContent.parts[].functionCall.args<value>",
        "Event.actions.compaction.compactedContent.parts[].functionResponse.response<value>",
        "Event.actions.compaction.compactedContent.parts[].toolCall.args<value>",
        "Event.actions.compaction.compactedContent.parts[].toolResponse.response<value>",
        "Event.actions.compaction.compactedContent.parts[].partMetadata<value>",
        // Intentionally keeps credential secrets for storage.
        "Event.actions.requestedAuthConfigs<value>",
      ),
      paths,
      "Free-form or credential serialized paths under Event changed; update EventStorage.kt if " +
        "the new field can hold typed credentials.",
    )
  }

  @OptIn(ExperimentalSerializationApi::class, FrameworkInternalApi::class)
  private fun collectFreeFormPaths(
    descriptor: SerialDescriptor,
    path: String,
    visiting: Set<String>,
    out: MutableSet<String>,
  ) {
    val name = descriptor.serialName.removeSuffix("?")
    val flaggedNames =
      setOf(
        "kotlinx.serialization.ContextualSerializer",
        JsonElement.serializer().descriptor.serialName,
        SecretSerializer.descriptor.serialName,
        AuthCredentialSerializer.descriptor.serialName,
        AuthConfigSerializer.descriptor.serialName,
      )
    if (
      name in flaggedNames ||
        descriptor.kind == PolymorphicKind.OPEN ||
        descriptor.kind == SerialKind.CONTEXTUAL
    ) {
      out += path
      return
    }
    // Collections share serial names (e.g. kotlin.collections.ArrayList), so do not add them to
    // visiting; otherwise nested lists/maps like FunctionResponse.parts would be skipped.
    val isCollection = descriptor.kind == StructureKind.LIST || descriptor.kind == StructureKind.MAP
    if (!isCollection && name in visiting) {
      out += "$path<recursive:$name>"
      return
    }
    val nextVisiting = if (isCollection) visiting else visiting + name
    when (descriptor.kind) {
      StructureKind.LIST ->
        collectFreeFormPaths(descriptor.getElementDescriptor(0), "$path[]", nextVisiting, out)
      StructureKind.MAP -> {
        collectFreeFormPaths(descriptor.getElementDescriptor(0), "$path<key>", nextVisiting, out)
        collectFreeFormPaths(descriptor.getElementDescriptor(1), "$path<value>", nextVisiting, out)
      }
      PolymorphicKind.SEALED -> {
        if (
          descriptor.elementsCount == 2 &&
            descriptor.getElementDescriptor(1).kind == SerialKind.CONTEXTUAL
        ) {
          val variants = descriptor.getElementDescriptor(1)
          for (i in 0 until variants.elementsCount) {
            val variant = variants.getElementDescriptor(i)
            collectFreeFormPaths(variant, "$path<${variant.serialName}>", nextVisiting, out)
          }
        } else {
          for (i in 0 until descriptor.elementsCount) {
            val field = descriptor.getElementName(i)
            collectFreeFormPaths(
              descriptor.getElementDescriptor(i),
              "$path.$field",
              nextVisiting,
              out,
            )
          }
        }
      }
      else -> {
        for (i in 0 until descriptor.elementsCount) {
          val field = descriptor.getElementName(i)
          collectFreeFormPaths(
            descriptor.getElementDescriptor(i),
            "$path.$field",
            nextVisiting,
            out,
          )
        }
      }
    }
  }

  @OptIn(FrameworkInternalApi::class)
  private fun Event.legacyForStorage(): Event =
    copy(
      content = content?.legacyForStorage(),
      customMetadata =
        customMetadata?.mapValues { (_, v) -> v?.let { jsonElementToAny(anyToJsonElement(it)) } },
      actions =
        actions.copy(
          requestedToolConfirmations =
            actions.requestedToolConfirmations.mapValuesTo(concurrentMutableMapOf()) { (_, c) ->
              c.copy(payload = c.payload?.let { jsonElementToAny(anyToJsonElement(it)) })
            },
          compaction =
            actions.compaction?.let {
              it.copy(compactedContent = it.compactedContent.legacyForStorage())
            },
        ),
    )

  @OptIn(FrameworkInternalApi::class)
  private fun Content.legacyForStorage(): Content =
    copy(
      parts =
        parts.map { part ->
          val isSignIn =
            part.functionCall?.name == FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME ||
              part.functionResponse?.name == FunctionCall.REQUEST_EUC_FUNCTION_CALL_NAME
          if (isSignIn) {
            part
          } else {
            adkJson.decodeFromJsonElement(
              Part.serializer(),
              adkJson.encodeToJsonElement(Part.serializer(), part),
            )
          }
        }
    )
}
