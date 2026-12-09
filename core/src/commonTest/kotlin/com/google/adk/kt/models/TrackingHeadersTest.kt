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

import com.google.adk.kt.VERSION
import com.google.adk.kt.annotations.FrameworkInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(FrameworkInternalApi::class)
class TrackingHeadersTest {

  @Test
  fun mergeInto_addsOnlyTheTagsACallerValueLacks() {
    val merged =
      TrackingHeaders.mergeInto(
        mapOf(
          "User-Agent" to "my-app/1.0 gl-kotlin/1.9.0",
          "X-Goog-Api-Client" to "my-lib/2.0 google-adk/0.0.1",
          "X-Custom" to "v",
        ),
        env = { null },
      )

    assertEquals(
      mapOf(
        "X-Custom" to "v",
        "x-goog-api-client" to "my-lib/2.0 google-adk/0.0.1 gl-kotlin/${KotlinVersion.CURRENT}",
        "user-agent" to "my-app/1.0 gl-kotlin/1.9.0 ${TrackingHeaders.ADK_TAG}",
      ),
      merged,
    )
  }

  @Test
  fun mergeInto_noCallerValues_addsTrackingHeaders() {
    val value = "${TrackingHeaders.ADK_TAG} gl-kotlin/${KotlinVersion.CURRENT}"

    assertEquals(
      mapOf("x-goog-api-client" to value, "user-agent" to value),
      TrackingHeaders.mergeInto(emptyMap(), env = { null }),
    )
  }

  @Test
  fun adkTag_noRuntimeVariable_hasNoSuffix() {
    assertEquals(TrackingHeaders.ADK_TAG, TrackingHeaders.adkTag(env = { null }))
  }

  @Test
  fun adkTag_runtimeVariables_addTheMostSpecificRuntime() {
    // The tags are literals because they are a wire format parsed server-side.
    val cases =
      listOf(
        setOf(AGENT_ENGINE) to "remote_reasoning_engine",
        setOf(K_SERVICE) to "cloud_run",
        setOf(CLOUD_RUN_JOB) to "cloud_run",
        setOf(K_SERVICE, CLOUD_RUN_JOB) to "cloud_run",
        setOf(KUBERNETES) to "k8s",
        // Knative and Cloud Run on GKE set both; cloud_run wins.
        setOf(K_SERVICE, KUBERNETES) to "cloud_run",
        RUNTIME_VARIABLES.toSet() to "remote_reasoning_engine",
      )

    for ((names, runtime) in cases) {
      val env = names.associateWith { "value" }

      assertEquals(
        "${TrackingHeaders.ADK_TAG}+$runtime",
        TrackingHeaders.adkTag(env::get),
        "$names",
      )
    }
  }

  @Test
  fun adkTag_emptyRuntimeVariable_isIgnored() {
    for (name in RUNTIME_VARIABLES) {
      val env = mapOf(name to "")

      assertEquals(TrackingHeaders.ADK_TAG, TrackingHeaders.adkTag(env::get), name)
    }
  }

  @Test
  fun adkTag_blankRuntimeVariable_countsAsSet() {
    val env = mapOf(K_SERVICE to " ")

    assertEquals("${TrackingHeaders.ADK_TAG}+cloud_run", TrackingHeaders.adkTag(env::get))
  }

  @Test
  fun adkTag_readsTheEnvironmentOnEachCall() {
    val env = mutableMapOf<String, String>()
    val first = TrackingHeaders.adkTag(env::get)
    env[CLOUD_RUN_JOB] = "my-job"

    assertEquals(TrackingHeaders.ADK_TAG, first)
    assertEquals("${TrackingHeaders.ADK_TAG}+cloud_run", TrackingHeaders.adkTag(env::get))
  }

  @Test
  fun mergeInto_runtimeVariable_addsTheSuffixedTag() {
    val env = mapOf(K_SERVICE to "service")
    val value = "${TrackingHeaders.ADK_TAG}+cloud_run gl-kotlin/${KotlinVersion.CURRENT}"

    assertEquals(
      mapOf("x-goog-api-client" to value, "user-agent" to value),
      TrackingHeaders.mergeInto(emptyMap(), env::get),
    )
  }

  @Test
  fun mergeInto_runtimeTagExcluded_addsThePlainTag() {
    val env = mapOf(K_SERVICE to "service")
    val value = "${TrackingHeaders.ADK_TAG} gl-kotlin/${KotlinVersion.CURRENT}"

    assertEquals(
      mapOf("x-goog-api-client" to value, "user-agent" to value),
      TrackingHeaders.mergeInto(emptyMap(), env::get, includeRuntimeTag = false),
    )
  }

  @Test
  fun adkTag_runtimeTagExcluded_readsNoEnvironment() {
    val read = mutableListOf<String>()

    val tag =
      TrackingHeaders.adkTag(
        env = { name ->
          read += name
          null
        },
        includeRuntimeTag = false,
      )

    assertEquals(TrackingHeaders.ADK_TAG, tag)
    assertEquals(emptyList(), read)
  }

  @Test
  fun adkTag_unreadableEnvironment_isThePlainTag() {
    val tag = TrackingHeaders.adkTag(env = { throw IllegalStateException("getenv denied") })

    assertEquals(TrackingHeaders.ADK_TAG, tag)
  }

  @Test
  fun adkTag_oneUnreadableVariable_checksTheOthers() {
    val env = { name: String ->
      if (name == AGENT_ENGINE) throw IllegalStateException("getenv denied") else "set"
    }

    assertEquals("${TrackingHeaders.ADK_TAG}+cloud_run", TrackingHeaders.adkTag(env))
  }

  @Test
  fun genAiSdkHeaders_runtimeVariable_setsTheSuffixedTagAlone() {
    val env = mapOf(KUBERNETES to "10.0.0.1")
    val tag = "${TrackingHeaders.ADK_TAG}+k8s"

    assertEquals(
      mapOf("x-goog-api-client" to tag, "user-agent" to tag),
      TrackingHeaders.genAiSdkHeaders(env::get),
    )
  }

  @Test
  fun mergeInto_givenTags_addsOnlyTheGivenTagsEachHeaderLacks() {
    val merged =
      TrackingHeaders.mergeInto(
        mapOf("User-Agent" to "my-app/1.0 google-adk/$VERSION", "X-Custom" to "v"),
        tags = "${TrackingHeaders.ADK_TAG} extra/2",
      )

    assertEquals(
      mapOf(
        "X-Custom" to "v",
        "x-goog-api-client" to "${TrackingHeaders.ADK_TAG} extra/2",
        "user-agent" to "my-app/1.0 google-adk/$VERSION extra/2",
      ),
      merged,
    )
  }

  private companion object {
    const val AGENT_ENGINE = "GOOGLE_CLOUD_AGENT_ENGINE_ID"
    const val K_SERVICE = "K_SERVICE"
    const val CLOUD_RUN_JOB = "CLOUD_RUN_JOB"
    const val KUBERNETES = "KUBERNETES_SERVICE_HOST"
    val RUNTIME_VARIABLES = listOf(AGENT_ENGINE, K_SERVICE, CLOUD_RUN_JOB, KUBERNETES)
  }
}
