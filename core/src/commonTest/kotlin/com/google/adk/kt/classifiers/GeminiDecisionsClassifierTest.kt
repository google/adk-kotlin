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

@file:OptIn(ExperimentalClassifierApi::class, FrameworkInternalApi::class)

package com.google.adk.kt.classifiers

import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.models.GoogleCredentials
import com.google.adk.kt.models.TrackingHeaders
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.HttpOptions
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class GeminiDecisionsClassifierTest {

  private val sampleQuestion = Binary(instructions = "Is this valid?")
  private val sampleRequest =
    ClassifierRequest(ClassifierContent.Text("sample"), mapOf("q" to sampleQuestion))

  @Test
  fun constructorDefaultsAndToStringRedactSecrets() {
    val defaultClassifier = GeminiDecisionsClassifier()
    assertEquals(GeminiDecisionsClassifier.DEFAULT_MODEL, defaultClassifier.model)
    assertEquals("gemini-decision-2", defaultClassifier.name)
    assertNull(defaultClassifier.vertexCredentials)
    assertNull(defaultClassifier.httpOptions)

    val secretClassifier =
      GeminiDecisionsClassifier(model = "custom-decision", apiKey = "SECRET_API_KEY_VALUE")
    assertEquals("custom-decision", secretClassifier.name)
    assertEquals("GeminiDecisionsClassifier(model='custom-decision')", secretClassifier.toString())
    assertFalse(secretClassifier.toString().contains("SECRET_API_KEY_VALUE"))
  }

  @Test
  fun constructorRejectsBlankModelAndConflictingCredentials() {
    assertFailsWith<IllegalArgumentException> { GeminiDecisionsClassifier(model = "  ") }
    assertFailsWith<IllegalArgumentException> {
      GeminiDecisionsClassifier.builder().vertexAi(true).apiKey("key").build()
    }
    assertFailsWith<IllegalArgumentException> {
      GeminiDecisionsClassifier.builder()
        .vertexAi(false)
        .vertexCredentials(VertexCredentials(project = "p"))
        .build()
    }
    assertFailsWith<IllegalArgumentException> {
      GeminiDecisionsClassifier.builder()
        .apiKey("key")
        .vertexCredentials(VertexCredentials(project = "p"))
        .build()
    }
    val blankKeyWithVertex =
      GeminiDecisionsClassifier.builder().vertexAi(true).apiKey("   ").build()
    assertEquals("gemini-decision-2", blankKeyWithVertex.model)
  }

  @Test
  fun constructorValidatesVertexCredentialsAndHttpOptions() {
    val invalidProjects = listOf(".", "..", "bad project", "proj/1", "proj?x")
    for (project in invalidProjects) {
      assertFailsWith<IllegalArgumentException> {
        GeminiDecisionsClassifier(vertexCredentials = VertexCredentials(project = project))
      }
    }
    val invalidLocations = listOf("us.central1", "us/east", "us east")
    for (location in invalidLocations) {
      assertFailsWith<IllegalArgumentException> {
        GeminiDecisionsClassifier(
          vertexCredentials = VertexCredentials(project = "p", location = location)
        )
      }
    }
    assertFailsWith<IllegalArgumentException> {
      GeminiDecisionsClassifier(
        apiKey = "k",
        httpOptions = HttpOptions(apiVersion = "v1/beta"),
      )
    }

    val invalidUrls =
      listOf(
        "ftp://example.com",
        "file:///tmp/x",
        "https://example.com?a=1",
        "https://example.com#frag",
        "https://user@example.com",
        "https://example.com\\path",
        "https://[::1]:8080",
        "https://exa mple.com",
        "https://example.com:0",
        "https://example.com:70000",
        "https://example.com:abc",
        "https://example.com:1:2",
        "https://:8080",
        "https://.example.com",
        "https://example.com.",
        "https://a..b.com",
        "https://bad_host.com",
        "https://host:",
        "https://example.com ",
        "https://exa%20mple.com",
      )
    for (baseUrl in invalidUrls) {
      assertFailsWith<IllegalArgumentException> {
        GeminiDecisionsClassifier(apiKey = "k", httpOptions = HttpOptions(baseUrl = baseUrl))
      }
    }

    val invalidHeaders =
      listOf(
        mapOf("" to "v"),
        mapOf("bad name" to "v"),
        mapOf("bad:name" to "v"),
        mapOf("x-ok" to "bad\rvalue"),
        mapOf("x-ok" to "bad\nvalue"),
        mapOf("x-ok" to "bad\u0000value"),
      )
    for (headers in invalidHeaders) {
      assertFailsWith<IllegalArgumentException> {
        GeminiDecisionsClassifier(apiKey = "k", httpOptions = HttpOptions(headers = headers))
      }
    }

    assertFailsWith<IllegalArgumentException> {
      GeminiDecisionsClassifier(apiKey = "k", httpOptions = HttpOptions(timeout = (-1).seconds))
    }

    GeminiDecisionsClassifier(apiKey = "k", httpOptions = HttpOptions(timeout = Duration.ZERO))
    GeminiDecisionsClassifier(apiKey = "k", httpOptions = HttpOptions(timeout = Duration.INFINITE))
    GeminiDecisionsClassifier(
      vertexCredentials = VertexCredentials(project = "my-proj_1:2.3", location = "us-central1"),
      httpOptions =
        HttpOptions(baseUrl = "https://sub.example.com:8443/prefix/", apiVersion = "v1beta1"),
    )
  }

  @Test
  fun backendAutoDetectionAndEnvPrecedence() = runBlocking<Unit> {
    val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.8}}}""")

    val googleKeyWins =
      createClassifierForTest(
        transport = transport,
        env =
          mapOf(
            "GOOGLE_API_KEY" to "g-key",
            "GEMINI_API_KEY" to "gem-key",
            "GOOGLE_GENAI_USE_ENTERPRISE" to "true",
          )::get,
      )
    googleKeyWins.classify(sampleRequest)
    assertEquals(
      "https://generativelanguage.googleapis.com/v1beta/decisions",
      transport.lastUrl,
    )
    assertEquals("g-key", transport.lastHeaders["x-goog-api-key"])

    val geminiKeyFallback =
      createClassifierForTest(
        transport = transport,
        env = mapOf("GOOGLE_API_KEY" to "  ", "GEMINI_API_KEY" to "gem-key")::get,
      )
    geminiKeyFallback.classify(sampleRequest)
    assertEquals("gem-key", transport.lastHeaders["x-goog-api-key"])

    val enterpriseFalseOverridesVertexFlag =
      createClassifierForTest(
        transport = transport,
        env =
          mapOf(
            "GOOGLE_GENAI_USE_ENTERPRISE" to "false",
            "GOOGLE_GENAI_USE_VERTEXAI" to "true",
            "GOOGLE_CLOUD_PROJECT" to "p1",
          )::get,
      )
    assertFailsWith<IllegalArgumentException> {
      enterpriseFalseOverridesVertexFlag.classify(sampleRequest)
    }

    val vertexFallback =
      createClassifierForTest(
        transport = transport,
        env =
          mapOf(
            "GOOGLE_GENAI_USE_VERTEXAI" to "TRUE",
            "GOOGLE_CLOUD_PROJECT" to "p1",
          )::get,
        authProvider = FakeVertexAuthProvider(token = "tok-1"),
      )
    vertexFallback.classify(sampleRequest)
    assertEquals(
      "https://aiplatform.googleapis.com/v1beta1/projects/p1/locations/global/decisions",
      transport.lastUrl,
    )
    assertEquals("Bearer tok-1", transport.lastHeaders["authorization"])
  }

  @Test
  fun vertexRegionUrlsIgnoreCloudLocationEnvAndResolveProject() = runBlocking<Unit> {
    val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
    val auth = FakeVertexAuthProvider(token = "t", projectId = "cred-proj", quotaProjectId = "qp")

    val defaultGlobal =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(),
        transport = transport,
        authProvider = auth,
        env =
          mapOf(
            "GOOGLE_CLOUD_LOCATION" to "   ",
            "GOOGLE_CLOUD_REGION" to "europe-west1",
          )::get,
      )
    defaultGlobal.classify(sampleRequest)
    assertEquals(
      "https://aiplatform.googleapis.com/v1beta1/projects/cred-proj/locations/global/decisions",
      transport.lastUrl,
    )
    assertEquals("qp", transport.lastHeaders["x-goog-user-project"])

    val envLocation =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(),
        transport = transport,
        authProvider = auth,
        env = mapOf("GOOGLE_CLOUD_LOCATION" to " us-west1 ")::get,
      )
    envLocation.classify(sampleRequest)
    assertEquals(
      "https://us-west1-aiplatform.googleapis.com/v1beta1/" +
        "projects/cred-proj/locations/us-west1/decisions",
      transport.lastUrl,
    )

    val explicitLocationWins =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(location = "eu"),
        transport = transport,
        authProvider = auth,
        env = mapOf("GOOGLE_CLOUD_LOCATION" to "us-west1")::get,
      )
    explicitLocationWins.classify(sampleRequest)
    assertEquals(
      "https://aiplatform.eu.rep.googleapis.com/v1beta1/projects/cred-proj/locations/eu/decisions",
      transport.lastUrl,
    )

    val invalidEnvLocation =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(),
        transport = transport,
        authProvider = auth,
        env = mapOf("GOOGLE_CLOUD_LOCATION" to "../bad")::get,
      )
    assertFailsWith<IllegalArgumentException> { invalidEnvLocation.classify(sampleRequest) }

    val regionCases =
      listOf(
        "us" to
          "https://aiplatform.us.rep.googleapis.com/v1beta1/" +
            "projects/env-proj/locations/us/decisions",
        "eu" to
          "https://aiplatform.eu.rep.googleapis.com/v1beta1/" +
            "projects/env-proj/locations/eu/decisions",
        "us-central1" to
          "https://us-central1-aiplatform.googleapis.com/v1beta1/" +
            "projects/env-proj/locations/us-central1/decisions",
      )
    for ((location, expectedUrl) in regionCases) {
      val classifier =
        createClassifierForTest(
          vertexCredentials = VertexCredentials(location = location),
          transport = transport,
          authProvider = FakeVertexAuthProvider(token = "t"),
          env = mapOf("GOOGLE_CLOUD_PROJECT" to "env-proj")::get,
        )
      classifier.classify(sampleRequest)
      assertEquals(expectedUrl, transport.lastUrl)
    }

    val missingProject =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(),
        transport = transport,
        authProvider = FakeVertexAuthProvider(token = "t", projectId = null),
      )
    assertFailsWith<IllegalArgumentException> { missingProject.classify(sampleRequest) }
  }

  @Test
  fun adcHostSecurityGuardRejectsNonGoogleUrls() = runBlocking<Unit> {
    val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
    val auth = FakeVertexAuthProvider(token = "t")
    val disallowedUrls =
      listOf(
        "https://proxy.example.com",
        "http://aiplatform.googleapis.com",
        "https://aiplatform.googleapis.com:8443",
        "https://googleapis.com",
        "https://aiplatform.googleapis.com/extra",
      )
    for (url in disallowedUrls) {
      val classifier =
        createClassifierForTest(
          vertexCredentials = VertexCredentials(project = "p1"),
          httpOptions = HttpOptions(baseUrl = url),
          transport = transport,
          authProvider = auth,
        )
      assertFailsWith<IllegalArgumentException> { classifier.classify(sampleRequest) }
    }

    val allowedGoogleUrl =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(project = "p1"),
        httpOptions = HttpOptions(baseUrl = "https://aiplatform.googleapis.com:443/"),
        transport = transport,
        authProvider = auth,
      )
    allowedGoogleUrl.classify(sampleRequest)
    assertEquals(
      "https://aiplatform.googleapis.com:443/v1beta1/projects/p1/locations/global/decisions",
      transport.lastUrl,
    )
  }

  @Test
  fun headersStripProtectedKeysDedupCaseInsensitivelyAndGateTrackingHeaders() =
    runBlocking<Unit> {
    val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.6}}}""")
    val customHeaders =
      mapOf(
        "Host" to "evil.example.com",
        "Content-Length" to "999",
        "Transfer-Encoding" to "chunked",
        "Content-Type" to "text/plain",
        "Accept" to "text/html",
        "Authorization" to "Bearer evil",
        "X-Goog-Api-Key" to "evil-key",
        "X-Goog-User-Project" to "evil-proj",
        "X-Trace-Id" to "first",
        "x-trace-id" to "second",
      )

    val googleClassifier =
      createClassifierForTest(
        apiKey = "real-key",
        httpOptions = HttpOptions(headers = customHeaders),
        transport = transport,
        env = mapOf("K_SERVICE" to "svc")::get,
      )
    googleClassifier.classify(sampleRequest)
    assertEquals("real-key", transport.lastHeaders["x-goog-api-key"])
    assertEquals("application/json", transport.lastHeaders["content-type"])
    assertEquals("application/json", transport.lastHeaders["accept"])
    assertFalse("host" in transport.lastHeaders)
    assertFalse("content-length" in transport.lastHeaders)
    assertFalse("transfer-encoding" in transport.lastHeaders)
    assertFalse("authorization" in transport.lastHeaders)
    assertFalse("x-goog-user-project" in transport.lastHeaders)
    assertEquals("second", transport.lastHeaders["x-trace-id"])
    val trackingHeader = transport.lastHeaders["x-goog-api-client"]
    assertTrue(trackingHeader?.contains("${TrackingHeaders.ADK_TAG}+cloud_run") == true)

    val customProxyClassifier =
      createClassifierForTest(
        apiKey = "real-key",
        httpOptions = HttpOptions(baseUrl = "https://proxy.example.com/", headers = customHeaders),
        transport = transport,
        env = mapOf("K_SERVICE" to "svc")::get,
      )
    customProxyClassifier.classify(sampleRequest)
    assertEquals("second", transport.lastHeaders["x-trace-id"])
    assertFalse("x-goog-api-client" in transport.lastHeaders)
    assertFalse("user-agent" in transport.lastHeaders)
    assertFalse("host" in transport.lastHeaders)
  }

  @Test
  fun batchClassificationAndSafetyRefusal() = runBlocking<Unit> {
    val batchRequest =
      ClassifierRequest(
        input = ClassifierContent.Text("review"),
        questions =
          mapOf(
            "cat" to Choice("Pick", mapOf("a" to "A", "b" to "B")),
            "flag" to Binary("Flag?"),
            "score" to Score("Rate", listOf("Low", "High")),
          ),
      )
    val transport =
      FakeDecisionsTransport(
        """
        {
          "model_version": "gemini-decision-2-v1",
          "answers": {
            "cat": {"type": "choice", "choice": "a", "probabilities": {"a": 0.9, "b": 0.1}},
            "flag": {"type": "noul", "noul": 0.2, "confidence": 0.95},
            "score": {"type": "score", "score": 0.8, "probabilities": {"0": 0.2, "1": 0.8}}
          }
        }
        """
          .trimIndent()
      )
    val classifier = createClassifierForTest(apiKey = "k", transport = transport)
    val response = classifier.classify(batchRequest)
    assertEquals("gemini-decision-2-v1", response.modelVersion)
    assertEquals("a", assertIs<ChoiceAnswer>(response.answers["cat"]).choice)
    assertEquals(0.2, assertIs<BinaryAnswer>(response.answers["flag"]).probability)
    assertEquals(0.8, assertIs<ScoreAnswer>(response.answers["score"]).score)

    val refusalTransport =
      FakeDecisionsTransport(
        statusCode = 400,
        body = """{"error":{"code":"SAFETY","message":"blocked"}}""",
      )
    val refusalClassifier = createClassifierForTest(apiKey = "k", transport = refusalTransport)
    val refusal = refusalClassifier.classify(batchRequest)
    assertEquals(
      mapOf("cat" to RefusalAnswer, "flag" to RefusalAnswer, "score" to RefusalAnswer),
      refusal.answers,
    )
    val encodedPayload = Json.parseToJsonElement(refusalTransport.lastBody!!).jsonObject
    assertEquals("gemini-decision-2", encodedPayload["model"]?.jsonPrimitive?.content)
  }

  @Test
  fun classifierNodeWorkflowRoutingWithGeminiDecisionsClassifier() = runBlocking<Unit> {
    val transport =
      FakeDecisionsTransport(
        """
        {
          "answers": {
            "route": {
              "type": "choice",
              "choice": "billing",
              "probabilities": {"billing": 0.92, "support": 0.08}
            }
          }
        }
        """
          .trimIndent()
      )
    val classifier = createClassifierForTest(apiKey = "k", transport = transport)
    val visited = mutableListOf<String>()
    val classifierNode =
      ClassifierNode(
        name = "triage",
        classifier = classifier,
        question = Choice("Route request", mapOf("billing" to "Billing", "support" to "Support")),
        answerKey = "triage_answer",
      )
    val billingNode =
      node<Content, String>("billing_step") { _, input ->
        visited += "billing:${input.text()}"
        "billing_done"
      }
    val supportNode =
      node<Content, String>("support_step") { _, input ->
        visited += "support:${input.text()}"
        "support_done"
      }
    val wf =
      workflow("triage_wf") {
        Start.then(classifierNode).route {
          on("billing") then billingNode
          on("support") then supportNode
        }
      }

    InMemoryRunner(App(appName = "decisions_wf_test", rootNode = wf)).use { runner ->
      runner
        .runAsync(
          userId = "u1",
          sessionId = "s1",
          newMessage = Content.fromText(Role.USER, "Refund invoice #42"),
        )
        .toList()
      val session =
        runner.sessionService.getSession(
          SessionKey(appName = "decisions_wf_test", userId = "u1", id = "s1")
        )
      assertNotNull(session)
      assertNotNull(session.state["triage_answer"])
    }
    assertEquals(listOf("billing:Refund invoice #42"), visited)
  }

  @Test
  fun enterpriseDigitFlagsAndExplicitVertexAiFalseOverride() = runBlocking<Unit> {
    val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")

    val enterpriseOne =
      createClassifierForTest(
        transport = transport,
        authProvider = FakeVertexAuthProvider(token = "tok-1"),
        env =
          mapOf(
            "GOOGLE_GENAI_USE_ENTERPRISE" to "1",
            "GOOGLE_CLOUD_PROJECT" to "p1",
          )::get,
      )
    enterpriseOne.classify(sampleRequest)
    assertEquals(
      "https://aiplatform.googleapis.com/v1beta1/projects/p1/locations/global/decisions",
      transport.lastUrl,
    )

    val enterpriseZeroOverridesVertexFlag =
      createClassifierForTest(
        transport = transport,
        env =
          mapOf(
            "GOOGLE_GENAI_USE_ENTERPRISE" to "0",
            "GOOGLE_GENAI_USE_VERTEXAI" to "true",
            "GOOGLE_CLOUD_PROJECT" to "p1",
          )::get,
      )
    assertFailsWith<IllegalArgumentException> {
      enterpriseZeroOverridesVertexFlag.classify(sampleRequest)
    }

    val explicitVertexFalse =
      createClassifierForTest(
        vertexAi = false,
        transport = transport,
        env =
          mapOf(
            "GOOGLE_GENAI_USE_ENTERPRISE" to "true",
            "GOOGLE_CLOUD_PROJECT" to "p1",
          )::get,
      )
    assertFailsWith<IllegalArgumentException> { explicitVertexFalse.classify(sampleRequest) }

    val builderFalse =
      GeminiDecisionsClassifier.builder().vertexAi(false).build()
    assertEquals("gemini-decision-2", builderFalse.model)
  }

  @Test
  fun googleApiUrlWithNonEmptyPathOmitsTrackingHeadersAndRejectsAdc() = runBlocking<Unit> {
    val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
    val pathUrl = "https://generativelanguage.googleapis.com/custom"

    val devWithPath =
      createClassifierForTest(
        apiKey = "dev-key",
        httpOptions = HttpOptions(baseUrl = pathUrl),
        transport = transport,
      )
    devWithPath.classify(sampleRequest)
    assertEquals("$pathUrl/v1beta/decisions", transport.lastUrl)
    assertFalse("x-goog-api-client" in transport.lastHeaders)
    assertFalse("user-agent" in transport.lastHeaders)

    val adcWithPath =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(project = "p1"),
        httpOptions = HttpOptions(baseUrl = pathUrl),
        transport = transport,
        authProvider = FakeVertexAuthProvider(token = "t"),
      )
    assertFailsWith<IllegalArgumentException> { adcWithPath.classify(sampleRequest) }
  }

  @Test
  fun mixedCaseTrackingHeadersDeduplicateAndMergeOnGoogleApiUrls() = runBlocking<Unit> {
    val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
    val headers =
      mapOf(
        "User-Agent" to "first-ua/1.0",
        "user-agent" to "second-ua/2.0",
        "X-Goog-Api-Client" to "first-client/1.0",
        "x-goog-api-client" to "second-client/2.0",
      )
    val classifier =
      createClassifierForTest(
        apiKey = "k",
        httpOptions = HttpOptions(headers = headers),
        transport = transport,
      )
    classifier.classify(sampleRequest)

    val userAgent = transport.lastHeaders["user-agent"]
    assertNotNull(userAgent)
    assertTrue(userAgent.contains("second-ua/2.0"))
    assertFalse(userAgent.contains("first-ua/1.0"))
    assertTrue(userAgent.contains(TrackingHeaders.ADK_TAG))
    assertTrue(userAgent.contains("gl-kotlin/"))

    val apiClient = transport.lastHeaders["x-goog-api-client"]
    assertNotNull(apiClient)
    assertTrue(apiClient.contains("second-client/2.0"))
    assertFalse(apiClient.contains("first-client/1.0"))
    assertTrue(apiClient.contains(TrackingHeaders.ADK_TAG))
    assertTrue(apiClient.contains("gl-kotlin/"))
  }

  @Test
  fun slowOrCancelledAuthAcquisitionRespectsTimeoutAndCancellation() = runBlocking<Unit> {
    val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
    val slowAuth = VertexAuthProvider {
      delay(500.milliseconds)
      VertexAuthToken(accessToken = "slow-tok")
    }
    val timedClassifier =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(project = "p1"),
        httpOptions = HttpOptions(timeout = 50.milliseconds),
        transport = transport,
        authProvider = slowAuth,
      )
    val timeoutEx =
      assertFailsWith<GeminiDecisionsException> { timedClassifier.classify(sampleRequest) }
    assertNull(timeoutEx.statusCode)

    val cancellableAuth = VertexAuthProvider {
      delay(2000.milliseconds)
      VertexAuthToken(accessToken = "late-tok")
    }
    val cancellableClassifier =
      createClassifierForTest(
        vertexCredentials = VertexCredentials(project = "p1"),
        httpOptions = HttpOptions(timeout = 10.seconds),
        transport = transport,
        authProvider = cancellableAuth,
      )
    val startNanos = System.nanoTime()
    val job = async(Dispatchers.Default) { cancellableClassifier.classify(sampleRequest) }
    delay(50.milliseconds)
    job.cancel()
    assertFailsWith<CancellationException> { job.await() }
    val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
    assertTrue(elapsedMs < 1000, "Expected prompt auth cancellation, took ${elapsedMs}ms")
  }

  @Test
  fun concurrentClassifyCallsShareClassifierSafely() = runBlocking<Unit> {
    val echoingTransport = DecisionsTransport { _, _, body, _ ->
      val input =
        Json.parseToJsonElement(body).jsonObject["input"]?.jsonPrimitive?.content ?: ""
      val index = input.removePrefix("item-").toInt()
      val prob = (index + 1) / 10.0
      DecisionsHttpResponse(
        statusCode = 200,
        body = """{"answers":{"q":{"type":"noul","noul":$prob}}}""",
      )
    }
    val classifier = createClassifierForTest(apiKey = "k", transport = echoingTransport)

    val responses = coroutineScope {
      List(8) { index ->
        async(Dispatchers.Default) {
          classifier.classify(ClassifierRequest("item-$index", mapOf("q" to sampleQuestion)))
        }
      }.awaitAll()
    }
    for (index in 0 until 8) {
      val answer = assertIs<BinaryAnswer>(responses[index].answers["q"])
      assertEquals((index + 1) / 10.0, answer.probability)
    }
  }

  @Test
  fun headersAndCredentialsRejectControlCharsAndNonAsciiWhileAllowingTab() =
    runBlocking<Unit> {
      val invalidHeaderMaps =
        listOf(
          mapOf("" to "v"),
          mapOf("   " to "v"),
          mapOf("X-Bad-\u00E9" to "v"),
          mapOf("X-Ok" to "bad\u000Bvalue"),
          mapOf("X-Ok" to "bad\u001Fvalue"),
          mapOf("X-Ok" to "bad\u007Fvalue"),
        )
      for (headers in invalidHeaderMaps) {
        assertFailsWith<IllegalArgumentException> {
          GeminiDecisionsClassifier(apiKey = "k", httpOptions = HttpOptions(headers = headers))
        }
      }

      val transport = FakeDecisionsTransport("""{"answers":{"q":{"type":"noul","noul":0.5}}}""")
      val tabClassifier =
        createClassifierForTest(
          apiKey = "k",
          httpOptions = HttpOptions(headers = mapOf("X-Tab" to "a\tb")),
          transport = transport,
        )
      tabClassifier.classify(sampleRequest)
      assertEquals("a\tb", transport.lastHeaders["x-tab"])

      var transportCalls = 0
      val countingTransport = DecisionsTransport { _, _, _, _ ->
        transportCalls++
        DecisionsHttpResponse(200, """{"answers":{"q":{"type":"noul","noul":0.5}}}""")
      }
      val badApiKeys =
        listOf(
          "SECRET_KEY\r\nX-Evil: 1",
          "SECRET_KEY\nX-Evil: 1",
          "SECRET_KEY\u0000X",
          "SECRET_KEY\u000BX",
          "SECRET_KEY\u001FX",
          "SECRET_KEY\u007FX",
        )
      for (badKey in badApiKeys) {
        val explicitEx =
          assertFailsWith<IllegalArgumentException> {
            val classifier =
              createClassifierForTest(apiKey = badKey, transport = countingTransport)
            classifier.classify(sampleRequest)
          }
        assertFalse(explicitEx.message.orEmpty().contains("SECRET_KEY"))

        val envEx =
          assertFailsWith<IllegalArgumentException> {
            val classifier =
              createClassifierForTest(
                transport = countingTransport,
                env = mapOf("GOOGLE_API_KEY" to badKey)::get,
              )
            classifier.classify(sampleRequest)
          }
        assertFalse(envEx.message.orEmpty().contains("SECRET_KEY"))
      }
      assertEquals(0, transportCalls)

      val badTokenEx =
        assertFailsWith<GeminiDecisionsException> {
          val classifier =
            createClassifierForTest(
              vertexCredentials = VertexCredentials(project = "p1"),
              transport = countingTransport,
              authProvider = FakeVertexAuthProvider(token = "SECRET_TOK\r\nEvil: 1"),
            )
          classifier.classify(sampleRequest)
        }
      assertNull(badTokenEx.statusCode)
      assertFalse(badTokenEx.message!!.contains("SECRET_TOK"))

      val badQuotaEx =
        assertFailsWith<GeminiDecisionsException> {
          val classifier =
            createClassifierForTest(
              vertexCredentials = VertexCredentials(project = "p1"),
              transport = countingTransport,
              authProvider =
                FakeVertexAuthProvider(token = "good-tok", quotaProjectId = "SECRET_QP\nEvil: 1"),
            )
          classifier.classify(sampleRequest)
        }
      assertNull(badQuotaEx.statusCode)
      assertFalse(badQuotaEx.message!!.contains("SECRET_QP"))
      assertEquals(0, transportCalls)
    }

  @Test
  fun baseUrlAndCredentialIdentifierEdgeCasesAreRejected() {
    val invalidUrls =
      listOf(
        "https://example.com ",
        "https://example.com\n",
        "https://example.com\r",
        "https://example.com\t",
        "https://user%40host@evil.com",
        "https://u:p@example.com",
        "https://user%40example.com",
      )
    for (url in invalidUrls) {
      assertFailsWith<IllegalArgumentException> {
        GeminiDecisionsClassifier(apiKey = "k", httpOptions = HttpOptions(baseUrl = url))
      }
    }

    val invalidApiVersions = listOf("", "   ", "..", "v1\nbeta", "v1\rbeta")
    for (apiVersion in invalidApiVersions) {
      assertFailsWith<IllegalArgumentException> {
        GeminiDecisionsClassifier(
          apiKey = "k",
          httpOptions = HttpOptions(apiVersion = apiVersion),
        )
      }
    }

    val invalidProjects = listOf("", "   ", "p\r\n", "p/../q", "p\nq")
    for (project in invalidProjects) {
      assertFailsWith<IllegalArgumentException> {
        GeminiDecisionsClassifier(vertexCredentials = VertexCredentials(project = project))
      }
    }

    val invalidLocations = listOf("", "   ", "us\r", "us\n", "..")
    for (location in invalidLocations) {
      assertFailsWith<IllegalArgumentException> {
        GeminiDecisionsClassifier(
          vertexCredentials = VertexCredentials(project = "p1", location = location)
        )
      }
    }
  }

  private fun createClassifierForTest(
    model: String = GeminiDecisionsClassifier.DEFAULT_MODEL,
    vertexAi: Boolean? = null,
    apiKey: String? = null,
    vertexCredentials: VertexCredentials? = null,
    httpOptions: HttpOptions? = null,
    transport: DecisionsTransport,
    authProvider: VertexAuthProvider = FakeVertexAuthProvider(),
    env: (String) -> String? = { null },
  ): GeminiDecisionsClassifier =
    GeminiDecisionsClassifier.createForTesting(
      model = model,
      vertexAi = vertexAi,
      apiKey = apiKey,
      vertexCredentials = vertexCredentials,
      httpOptions = httpOptions,
      transport = transport,
      authProvider = authProvider,
      env = env,
    )

  private class FakeDecisionsTransport(
    private val body: String,
    private val statusCode: Int = 200,
    private val headers: Map<String, String> = emptyMap(),
  ) : DecisionsTransport {
    var lastUrl: String? = null
    var lastHeaders: Map<String, String> = emptyMap()
    var lastBody: String? = null

    override suspend fun post(
      url: String,
      headers: Map<String, String>,
      body: String,
      timeout: Duration?,
    ): DecisionsHttpResponse {
      lastUrl = url
      lastHeaders = headers.entries.associate { (k, v) -> k.lowercase() to v }
      lastBody = body
      return DecisionsHttpResponse(
        statusCode = statusCode,
        headers = this.headers,
        body = this.body,
      )
    }
  }

  private class FakeVertexAuthProvider(
    private val token: String = "fake-token",
    private val projectId: String? = null,
    private val quotaProjectId: String? = null,
  ) : VertexAuthProvider {
    override suspend fun acquireToken(credentials: GoogleCredentials?): VertexAuthToken =
      VertexAuthToken(
        accessToken = token,
        quotaProjectId = quotaProjectId,
        projectId = projectId,
      )
  }
}
