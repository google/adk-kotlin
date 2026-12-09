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
import com.google.adk.kt.platform.getEnv

/**
 * Headers that let Google APIs attribute model calls to ADK, in the format all ADK SDKs use. A
 * header value is a space-separated list of `name/version` tags.
 */
@FrameworkInternalApi
object TrackingHeaders {

  /** ADK's own tag without a runtime suffix: `google-adk/<ADK version>`. */
  const val ADK_TAG: String = "google-adk/$VERSION"

  /** The tag on a cascaded live connection's reasoning requests. */
  internal const val CASCADE_LIVE_TAG: String = "google-adk-cascade-live/$VERSION"

  /** [ADK_TAG] followed by `gl-kotlin/<Kotlin version>`. */
  @Deprecated("Omits the runtime suffix; build the value from adkTag() instead.")
  val VALUE: String = "$ADK_TAG gl-kotlin/${KotlinVersion.CURRENT}"

  /** The names of the tracking headers: `x-goog-api-client` and `user-agent`. */
  val HEADER_NAMES: Set<String> = setOf("x-goog-api-client", "user-agent")

  /**
   * ADK's tag as sent to Google APIs: [ADK_TAG] with the hosting runtime, detected through [env],
   * as a build-metadata suffix, for example `google-adk/1.0.0+cloud_run`, unless
   * [includeRuntimeTag] is false.
   */
  fun adkTag(env: (String) -> String? = ::getEnv, includeRuntimeTag: Boolean = true): String {
    if (!includeRuntimeTag) return ADK_TAG
    return runtimeTag(env)?.let { "$ADK_TAG+$it" } ?: ADK_TAG
  }

  /**
   * Returns the hosting runtime, or null when none is detected. Only checks whether variables the
   * platform sets are non-empty; their values are never sent.
   */
  private fun runtimeTag(env: (String) -> String?): String? {
    // A variable the platform denies reading, for example under a SecurityManager, counts as
    // unset, so the tracking headers never fail a request.
    fun isSet(name: String) =
      try {
        !env(name).isNullOrEmpty()
      } catch (e: RuntimeException) {
        false
      }
    // Most specific first: Agent Engine may also set K_*, Cloud Run on GKE KUBERNETES_SERVICE_HOST.
    return when {
      isSet("GOOGLE_CLOUD_AGENT_ENGINE_ID") -> "remote_reasoning_engine"
      isSet("K_SERVICE") || isSet("CLOUD_RUN_JOB") -> "cloud_run"
      isSet("KUBERNETES_SERVICE_HOST") -> "k8s"
      else -> null
    }
  }

  /**
   * Headers for a GenAI SDK client, which puts its own `gl-kotlin` tag first: both set to [adkTag]
   * alone.
   */
  internal fun genAiSdkHeaders(env: (String) -> String?): Map<String, String> {
    val tag = adkTag(env)
    return HEADER_NAMES.associateWith { tag }
  }

  /**
   * Returns [headers] with each tracking header, matched case-insensitively, followed by [adkTag]
   * and `gl-kotlin/<Kotlin version>` unless it already has a tag of that name. The runtime suffix
   * is left out when [includeRuntimeTag] is false.
   */
  fun mergeInto(
    headers: Map<String, String>,
    env: (String) -> String? = ::getEnv,
    includeRuntimeTag: Boolean = true,
  ): Map<String, String> =
    mergeInto(headers, "${adkTag(env, includeRuntimeTag)} gl-kotlin/${KotlinVersion.CURRENT}")

  /**
   * Returns [headers] with each tracking header, matched case-insensitively, followed by every tag
   * of [tags] whose name it lacks.
   */
  internal fun mergeInto(headers: Map<String, String>, tags: String): Map<String, String> {
    val callerValues = mutableMapOf<String, String>()
    return buildMap {
      for ((name, value) in headers) {
        val trackingName = name.lowercase()
        if (trackingName in HEADER_NAMES) {
          callerValues[trackingName] = callerValues[trackingName]?.let { "$it $value" } ?: value
        } else {
          put(name, value)
        }
      }
      for (name in HEADER_NAMES) put(name, extend(callerValues[name].orEmpty(), tags))
    }
  }

  /** Returns [callerValue] followed by each tag of [tags] whose name it lacks. */
  private fun extend(callerValue: String, tags: String): String {
    val callerTags = callerValue.split(' ').filter { it.isNotEmpty() }
    val names = callerTags.mapTo(mutableSetOf()) { it.substringBefore('/') }
    val missing = tags.split(' ').filter { it.isNotEmpty() && it.substringBefore('/') !in names }
    return (callerTags + missing).joinToString(" ")
  }
}
