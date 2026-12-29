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

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.clients.validateSegment
import com.google.adk.kt.gcp.GoogleApiClient
import com.google.adk.kt.platform.getEnv
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.auth.oauth2.GoogleCredentials
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * An [ExampleProvider] that searches a Vertex AI Example Store with the query and returns up to 10
 * stored examples with a similarity of at least 0.5.
 */
@OptIn(FrameworkInternalApi::class)
class VertexAiExampleStore
internal constructor(private val searchUrl: String, private val apiClient: GoogleApiClient) :
  ExampleProvider {

  /**
   * Creates a store that searches [exampleStoreName] with application-default credentials.
   *
   * @param exampleStoreName `projects/{project}/locations/{location}/exampleStores/{id}`, or
   *   `exampleStores/{id}` with the project and location in `GOOGLE_CLOUD_PROJECT` and
   *   `GOOGLE_CLOUD_LOCATION`.
   * @throws IllegalArgumentException if the name has neither form, a short name lacks
   *   `GOOGLE_CLOUD_PROJECT` or `GOOGLE_CLOUD_LOCATION`, or its project, location or id does not
   *   fit in one URL path segment.
   */
  constructor(
    exampleStoreName: String
  ) : this(
    exampleStoreSearchUrl(exampleStoreName, ::getEnv),
    defaultApiClient(GoogleApiClient.defaultCredentials()),
  )

  @Suppress("UnusedException") // Chaining the cause would quote the response.
  override suspend fun getExamples(query: String): List<Example> {
    val response = apiClient.execute {
      method = HttpMethod.Post
      url(searchUrl)
      contentType(ContentType.Application.Json)
      setBody(searchRequest(query))
    }
    if (!response.status.isSuccess()) {
      throw IOException(
        "Example store search failed: HTTP ${response.status.value} ${response.status.description}"
      )
    }
    val body = response.bodyAsText()
    if (body.isEmpty()) return emptyList()
    val results =
      try {
        adkJson.decodeFromString(SearchExamplesResponse.serializer(), body).results
      } catch (e: SerializationException) {
        throw IOException("Example store returned an invalid response")
      }
    return results.orEmpty().mapNotNull { result ->
      val stored = result.example?.storedContentsExample
      if ((result.similarityScore ?: 0.0) < SIMILARITY_THRESHOLD || stored == null) {
        null
      } else {
        Example(
          input = Content.fromText(Role.USER, stored.searchKey.orEmpty()),
          output = stored.contentsExample?.expectedContents.orEmpty().mapNotNull { it.content },
        )
      }
    }
  }

  private fun searchRequest(query: String): String {
    val request = buildJsonObject {
      putJsonObject("storedContentsExampleParameters") {
        putJsonObject("contentSearchKey") {
          putJsonArray("contents") {
            add(
              adkJson.encodeToJsonElement(Content.serializer(), Content.fromText(Role.USER, query))
            )
          }
          putJsonObject("searchKeyGenerationMethod") { putJsonObject("lastEntry") {} }
        }
      }
      put("topK", TOP_K)
    }
    return request.toString()
  }

  companion object {
    private const val TOP_K = 10

    // Below this an example is more likely to mislead the model than help it.
    private const val SIMILARITY_THRESHOLD = 0.5

    private const val PROJECT_ENV = "GOOGLE_CLOUD_PROJECT"
    private const val LOCATION_ENV = "GOOGLE_CLOUD_LOCATION"

    // Unlike `validateSegment`, allows a domain-scoped project such as `example.com:my-project`.
    private val PROJECT_PATTERN = Regex("^[a-zA-Z0-9_-]+([.:][a-zA-Z0-9_-]+)*$")

    /** Builds the shared-client transport used by the public [VertexAiExampleStore] constructor. */
    internal fun defaultApiClient(credentials: GoogleCredentials): GoogleApiClient =
      GoogleApiClient(credentials = credentials, httpClient = GoogleApiClient.sharedHttpClient)

    /**
     * The `searchExamples` URL for [exampleStoreName], whose project, location and id are each
     * checked before they go into the URL. A short name takes its project and location from [env].
     */
    internal fun exampleStoreSearchUrl(exampleStoreName: String, env: (String) -> String?): String {
      val parts = exampleStoreName.split('/')
      val qualified =
        parts.size == 6 &&
          parts[0] == "projects" &&
          parts[2] == "locations" &&
          parts[4] == "exampleStores"
      require(qualified || (parts.size == 2 && parts[0] == "exampleStores")) {
        "An example store name must be projects/{project}/locations/{location}/exampleStores/{id}" +
          " or exampleStores/{id}."
      }
      val project = if (qualified) parts[1] else env(PROJECT_ENV)
      val location = if (qualified) parts[3] else env(LOCATION_ENV)
      require(project != null && location != null) {
        "Example store $exampleStoreName needs $PROJECT_ENV and $LOCATION_ENV to be set."
      }
      require(PROJECT_PATTERN.matches(project)) {
        "Invalid project: it must match ${PROJECT_PATTERN.pattern}."
      }
      validateSegment(location, "location")
      val id = validateSegment(parts.last(), "example store id")
      val host =
        if (location == "global") "aiplatform.googleapis.com"
        else "$location-aiplatform.googleapis.com"
      return "https://$host/v1beta1/projects/$project/locations/$location/exampleStores/$id" +
        ":searchExamples"
    }
  }
}

@Serializable private class SearchExamplesResponse(val results: List<SearchResult>? = null)

@Serializable
private class SearchResult(val example: StoredExample? = null, val similarityScore: Double? = null)

@Serializable private class StoredExample(val storedContentsExample: StoredContentsExample? = null)

@Serializable
private class StoredContentsExample(
  val searchKey: String? = null,
  val contentsExample: ContentsExample? = null,
)

@Serializable private class ContentsExample(val expectedContents: List<ExpectedContent>? = null)

@Serializable private class ExpectedContent(val content: Content? = null)
