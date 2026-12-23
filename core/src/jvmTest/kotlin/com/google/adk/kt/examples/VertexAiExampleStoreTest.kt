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

package com.google.adk.kt.examples

import com.google.adk.kt.examples.VertexAiExampleStore.Companion.exampleStoreSearchUrl
import com.google.adk.kt.gcp.GoogleApiClient
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.google.common.truth.Truth.assertThat
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class VertexAiExampleStoreTest {

  private lateinit var server: MockWebServer
  private lateinit var httpClient: HttpClient
  private lateinit var store: VertexAiExampleStore

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
    httpClient = HttpClient(Java)
    store =
      VertexAiExampleStore(
        searchUrl = server.url(SEARCH_PATH).toString(),
        apiClient = GoogleApiClient(httpClient, fakeCredentials()),
      )
  }

  @After
  fun tearDown() {
    httpClient.close()
    server.close()
  }

  @Test
  fun getExamples_postsTheQueryAsTheSearchKey() {
    server.enqueue(jsonResponse("{}"))

    val examples = runBlocking { store.getExamples("What is the weather in Lyon?") }

    assertThat(examples).isEmpty()
    val request = server.takeRequest()
    assertThat(request.method).isEqualTo("POST")
    assertThat(request.target).isEqualTo(SEARCH_PATH)
    assertThat(request.headers["Authorization"]).isEqualTo("Bearer fake-token")
    assertThat(request.headers["Content-Type"]).startsWith("application/json")
    assertThat(Json.parseToJsonElement(assertNotNull(request.body).utf8()))
      .isEqualTo(
        Json.parseToJsonElement(
          """
          {"storedContentsExampleParameters": {"contentSearchKey": {
            "contents": [{"role": "user", "parts": [{"text": "What is the weather in Lyon?"}]}],
            "searchKeyGenerationMethod": {"lastEntry": {}}}},
           "topK": 10}
          """
        )
      )
  }

  @Test
  fun getExamples_keepsResultsWithASimilarityOfAtLeastHalf() {
    server.enqueue(
      jsonResponse(
        """
        {"results": [
          ${result("low", 0.49)},
          ${result("edge", 0.5)},
          ${result("high", 0.9)},
          {"example": {"storedContentsExample": {"searchKey": "unscored"}}}]}
        """
      )
    )

    val examples = runBlocking { store.getExamples("q") }

    assertThat(examples.map { it.input.text() }).containsExactly("edge", "high").inOrder()
  }

  @Test
  fun getExamples_resultWithoutExample_isSkipped() {
    server.enqueue(
      jsonResponse(
        """
        {"results": [
          {"similarityScore": 0.9},
          {"similarityScore": 0.9, "example": {"storedContentsExample": {"searchKey": "kept"}}}]}
        """
      )
    )

    val example = runBlocking { store.getExamples("q") }.single()

    assertThat(example.input.text()).isEqualTo("kept")
  }

  @Test
  fun getExamples_resultWithoutStoredContentsExample_isSkipped() {
    server.enqueue(jsonResponse("""{"results": [{"similarityScore": 0.9, "example": {}}]}"""))

    val examples = runBlocking { store.getExamples("q") }

    assertThat(examples).isEmpty()
  }

  @Test
  fun getExamples_mapsTheSearchKeyAndExpectedContents() {
    server.enqueue(
      jsonResponse(
        """
        {"results": [{"similarityScore": 0.85, "example": {"storedContentsExample": {
          "searchKey": "What is the weather in Paris?",
          "contentsExample": {
            "contents": [{"role": "user", "parts": [{"text": "What is the weather in Paris?"}]}],
            "expectedContents": [
              {"content": {"role": "model", "parts": [
                {"functionCall": {"name": "get_weather", "args": {"city": "Paris"}}}]}},
              {},
              {"content": {"role": "user", "parts": [
                {"functionResponse": {"name": "get_weather", "response": {"temp": 20}}}]}},
              {"content": {"role": "model", "parts": [
                {"inlineData": {"mimeType": "image/png", "data": "AQI="}},
                {"text": "Sunny, 20C."}]}}]}}}}]}
        """
      )
    )

    val example = runBlocking { store.getExamples("q") }.single()

    assertThat(example.input.role).isEqualTo("user")
    assertThat(example.input.text()).isEqualTo("What is the weather in Paris?")
    assertThat(example.output.map { it.role }).containsExactly("model", "user", "model").inOrder()
    assertThat(example.output[0].parts.single().functionCall?.name).isEqualTo("get_weather")
    assertThat(example.output[1].parts.single().functionResponse?.name).isEqualTo("get_weather")
    assertThat(example.output[2].parts[0].inlineData?.data).isEqualTo(byteArrayOf(1, 2))
    assertThat(example.output[2].text()).isEqualTo("Sunny, 20C.")
  }

  @Test
  fun getExamples_withoutSearchKey_usesAnEmptyInputText() {
    server.enqueue(
      jsonResponse(
        """{"results": [{"similarityScore": 0.9, "example": {"storedContentsExample": {}}}]}"""
      )
    )

    val example = runBlocking { store.getExamples("q") }.single()

    assertThat(example.input.parts.single().text).isEmpty()
    assertThat(example.output).isEmpty()
  }

  @Test
  fun getExamples_nullFields_countAsMissing() {
    server.enqueue(
      jsonResponse(
        """
        {"results": [
          {"similarityScore": null,
           "example": {"storedContentsExample": {"searchKey": "unscored"}}},
          {"similarityScore": 0.9, "example": {"storedContentsExample": {
            "searchKey": "kept", "contentsExample": {"expectedContents": null}}}}]}
        """
      )
    )

    val example = runBlocking { store.getExamples("q") }.single()

    assertThat(example.input.text()).isEqualTo("kept")
    assertThat(example.output).isEmpty()
  }

  @Test
  fun getExamples_nullResults_returnsNoExamples() {
    server.enqueue(jsonResponse("""{"results": null}"""))

    val examples = runBlocking { store.getExamples("q") }

    assertThat(examples).isEmpty()
  }

  @Test
  fun getExamples_emptyBody_returnsNoExamples() {
    server.enqueue(MockResponse(code = 200, body = ""))

    val examples = runBlocking { store.getExamples("q") }

    assertThat(examples).isEmpty()
  }

  @Test
  fun getExamples_httpError_throwsWithTheStatusOnly() {
    server.enqueue(MockResponse(code = 400, body = """{"error": {"message": "bad Lyon query"}}"""))

    val thrown = assertFailsWith<IOException> { runBlocking { store.getExamples("Lyon weather") } }

    assertThat(thrown).hasMessageThat().contains("400")
    assertThat(thrown).hasMessageThat().doesNotContain("Lyon")
  }

  @Test
  fun getExamples_invalidResponse_throwsWithoutTheBody() {
    server.enqueue(jsonResponse("not json about Lyon"))

    val thrown = assertFailsWith<IOException> { runBlocking { store.getExamples("q") } }

    assertThat(thrown).hasMessageThat().doesNotContain("Lyon")
    assertThat(thrown.cause).isNull()
  }

  @Test
  fun exampleStoreSearchUrl_regionalName_usesTheRegionalHost() {
    val url = exampleStoreSearchUrl("projects/p/locations/us-central1/exampleStores/123") { null }

    assertThat(url)
      .isEqualTo(
        "https://us-central1-aiplatform.googleapis.com/v1beta1/" +
          "projects/p/locations/us-central1/exampleStores/123:searchExamples"
      )
  }

  @Test
  fun exampleStoreSearchUrl_globalLocation_usesTheGlobalHost() {
    val url = exampleStoreSearchUrl("projects/p/locations/global/exampleStores/123") { null }

    assertThat(url)
      .isEqualTo(
        "https://aiplatform.googleapis.com/v1beta1/" +
          "projects/p/locations/global/exampleStores/123:searchExamples"
      )
  }

  @Test
  fun exampleStoreSearchUrl_shortName_takesProjectAndLocationFromTheEnvironment() {
    val url = exampleStoreSearchUrl("exampleStores/123", ENV::get)

    assertThat(url)
      .isEqualTo(
        "https://us-central1-aiplatform.googleapis.com/v1beta1/" +
          "projects/env-project/locations/us-central1/exampleStores/123:searchExamples"
      )
  }

  @Test
  fun exampleStoreSearchUrl_fullName_ignoresTheEnvironment() {
    val url = exampleStoreSearchUrl("projects/p/locations/europe-west4/exampleStores/1", ENV::get)

    assertThat(url)
      .isEqualTo(
        "https://europe-west4-aiplatform.googleapis.com/v1beta1/" +
          "projects/p/locations/europe-west4/exampleStores/1:searchExamples"
      )
  }

  @Test
  fun exampleStoreSearchUrl_domainScopedProject_isKept() {
    val env = ENV + ("GOOGLE_CLOUD_PROJECT" to "example.com:env-project")

    val fromFullName =
      exampleStoreSearchUrl("projects/example.com:p/locations/us-central1/exampleStores/1") { null }
    val fromEnvironment = exampleStoreSearchUrl("exampleStores/1", env::get)

    assertThat(fromFullName).contains("/projects/example.com:p/locations/")
    assertThat(fromEnvironment).contains("/projects/example.com:env-project/locations/")
  }

  @Test
  fun exampleStoreSearchUrl_shortNameWithoutEnvironment_throws() {
    for (variable in ENV.keys) {
      val env = ENV - variable

      assertFailsWith<IllegalArgumentException>(variable) {
        exampleStoreSearchUrl("exampleStores/123", env::get)
      }
    }
  }

  @Test
  fun exampleStoreSearchUrl_emptyLocationSegment_throws() {
    assertFailsWith<IllegalArgumentException> {
      exampleStoreSearchUrl("projects/p/locations//exampleStores/1", ENV::get)
    }
  }

  @Test
  fun exampleStoreSearchUrl_locationOutsideOneSegment_throws() {
    assertFailsWith<IllegalArgumentException> {
      exampleStoreSearchUrl("projects/p/locations/evil.example#/exampleStores/1") { null }
    }
  }

  @Test
  fun exampleStoreSearchUrl_projectFromTheEnvironmentOutsideOneSegment_throws() {
    val env = ENV + ("GOOGLE_CLOUD_PROJECT" to "p/../q")

    assertFailsWith<IllegalArgumentException> {
      exampleStoreSearchUrl("exampleStores/123", env::get)
    }
  }

  @Test
  fun exampleStoreSearchUrl_projectInTheNameOutsideOneSegment_throws() {
    for (project in listOf("", "a?b", "a..b", "a#", ".a", "a:")) {
      assertFailsWith<IllegalArgumentException>(project) {
        exampleStoreSearchUrl("projects/$project/locations/us-central1/exampleStores/1") { null }
      }
    }
  }

  @Test
  fun exampleStoreSearchUrl_idOutsideOneSegment_throws() {
    for (name in
      listOf(
        "exampleStores/1#",
        "exampleStores/..",
        "exampleStores/",
        "projects/p/locations/us-central1/exampleStores/1?alt=media",
      )) {
      assertFailsWith<IllegalArgumentException>(name) { exampleStoreSearchUrl(name, ENV::get) }
    }
  }

  @Test
  fun exampleStoreSearchUrl_otherShape_throws() {
    for (name in
      listOf(
        "123",
        "/exampleStores/1",
        "other/1",
        "exampleStores/1/extra",
        "other/p/locations/us-central1/exampleStores/1",
        "projects/p/regions/us-central1/exampleStores/1",
        "projects/p/locations/us-central1/exampleStores",
        "projects/p/locations/us-central1/exampleStores/1/extra",
        "projects/p/locations/us-central1/other/1",
        "projects/p/locations/us-central1/../../v1/other:action#",
      )) {
      assertFailsWith<IllegalArgumentException>(name) { exampleStoreSearchUrl(name, ENV::get) }
    }
  }

  @Test
  fun constructor_invalidName_throwsBeforeLoadingCredentials() {
    assertFailsWith<IllegalArgumentException> { VertexAiExampleStore("exampleStores/1#") }
  }

  companion object {
    private const val SEARCH_PATH =
      "/v1beta1/projects/test-project/locations/us-central1/exampleStores/123:searchExamples"

    private val ENV =
      mapOf("GOOGLE_CLOUD_PROJECT" to "env-project", "GOOGLE_CLOUD_LOCATION" to "us-central1")

    private fun result(searchKey: String, score: Double): String =
      """{"similarityScore": $score, "example": """ +
        """{"storedContentsExample": {"searchKey": "$searchKey"}}}"""

    private fun jsonResponse(body: String): MockResponse =
      MockResponse(headers = Headers.headersOf("Content-Type", "application/json"), body = body)

    private fun fakeCredentials(): GoogleCredentials {
      val expiry = Date(Instant.now().plus(1, ChronoUnit.DAYS).toEpochMilli())
      return GoogleCredentials.newBuilder()
        .setAccessToken(AccessToken("fake-token", expiry))
        .build()
    }
  }
}
