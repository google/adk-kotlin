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

/**
 * The model id in [modelName]: the id at the end of a resource path or after `models/`, or the last
 * segment of a provider-prefixed Gemini name such as `openrouter/google/gemini-3.8-flash`.
 */
private fun extractModelName(modelName: String): String {
  val pathId = PATH_PATTERNS.firstNotNullOfOrNull { it.matchEntire(modelName)?.groupValues?.get(1) }
  val lastSegment = modelName.substringAfterLast('/')
  return when {
    pathId != null -> pathId
    modelName.startsWith("models/") -> modelName.removePrefix("models/")
    // A malformed resource path stays whole, so its last segment is not taken for a Gemini id.
    modelName.startsWith("projects/") -> modelName
    lastSegment.startsWith("gemini-") -> lastSegment
    else -> modelName
  }
}

/** Whether [modelName] names a Gemini 3.0 or later Live model; Live Translate models are not. */
internal fun isGemini3LiveOrAbove(modelName: String?): Boolean {
  if (modelName.isNullOrEmpty()) return false
  val id = extractModelName(modelName)
  val major = geminiMajorVersion(id) ?: return false
  return major >= 3 && "-live" in id && !isGeminiLiveTranslate(modelName)
}

/** Whether [modelName] names a Gemini Live Translate model of any version. */
internal fun isGeminiLiveTranslate(modelName: String?): Boolean {
  if (modelName.isNullOrEmpty()) return false
  val id = extractModelName(modelName)
  return id.startsWith("gemini-") && "-live-translate" in id
}

/**
 * The major version in the Gemini model id [id], such as 3 for `gemini-3.8-live`, or null when [id]
 * is not a Gemini id or no release version such as `3`, `3.8` or `v4` follows `gemini-`.
 */
private fun geminiMajorVersion(id: String): Int? {
  if (!id.startsWith("gemini-")) return null
  val version = id.removePrefix("gemini-").substringBefore('-')
  return RELEASE_VERSION.matchEntire(version)?.groupValues?.get(1)?.toIntOrNull()
}

private val RELEASE_VERSION = Regex("[vV]?(\\d+)(\\.\\d+)*")

/**
 * The capabilities ADK assumes for a model named [name], with [outputSchemaAndTools] decided by the
 * caller.
 */
internal fun capabilitiesForName(name: String, outputSchemaAndTools: Boolean): LlmCapabilities =
  LlmCapabilities(
    outputSchemaAndTools = outputSchemaAndTools,
    liveFinalInputTranscription = isGemini3LiveOrAbove(name),
  )
