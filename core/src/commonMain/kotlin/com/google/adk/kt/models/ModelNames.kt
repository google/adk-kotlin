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
    modelName.startsWith("models/") ->
      if (modelName.indexOf('/', "models/".length) < 0) modelName.removePrefix("models/")
      else modelName
    // A malformed resource path stays whole, so its last segment is not taken for a Gemini id.
    modelName.startsWith("projects/") || modelName.startsWith("apigee/") -> modelName
    lastSegment.startsWith("gemini-") -> lastSegment
    else -> modelName
  }
}

/**
 * Whether [modelName] names a Gemini 3.0 or later Live model (including unnumbered current Live
 * names such as `gemini-flash-live-preview`); Live Translate and legacy `gemini-live-<0-2>*` names
 * are not.
 */
internal fun isGemini3LiveOrAbove(modelName: String?): Boolean {
  if (modelName.isNullOrEmpty()) return false
  val id = extractModelName(modelName)
  return isGeminiId3OrNewer(id) && "-live" in id && "-live-translate" !in id
}

/** Whether [modelName] names a Gemini native-audio model; tuned endpoints are not recognized. */
internal fun isGeminiLiveNativeAudio(modelName: String?): Boolean {
  if (modelName.isNullOrEmpty()) return false
  val id = extractModelName(modelName)
  return id.startsWith("gemini-") && '/' !in id && "-native-audio" in id
}

/** Whether [modelName] names a Gemini Live Translate model of any version. */
internal fun isGeminiLiveTranslate(modelName: String?): Boolean {
  if (modelName.isNullOrEmpty()) return false
  val id = extractModelName(modelName)
  return id.startsWith("gemini-") && '/' !in id && "-live-translate" in id
}

/**
 * Whether [modelName] names a Gemini model before 3.0, such as `gemini-live-2.5-flash` or
 * `gemini-pro`.
 */
internal fun isGeminiBefore3(modelName: String?): Boolean {
  if (modelName.isNullOrEmpty()) return false
  val id = extractModelName(modelName)
  return id.startsWith("gemini-") && '/' !in id && !isGeminiId3OrNewer(id)
}

private val GEMINI_WITH_LOWERCASE_LETTER = Regex("""gemini-(?!v\d)[a-z][^/]*""")
private val PRE_GEMINI_3_UNNUMBERED_NAME =
  Regex("""gemini-(?:(?:pro|ultra)(?:-vision)?|exp-\d+|robotics-er-1\.5(?:-.*)?)""")

/**
 * Whether an extracted Gemini id [id] is version 3.0 or later. An unnumbered current Gemini name
 * such as `gemini-flash-latest` counts as newer than every numbered version; legacy pre-3
 * unnumbered names do not.
 */
private fun isGeminiId3OrNewer(id: String): Boolean {
  if ('/' in id) return false
  // Some Live ids put the version after `live`, as in `gemini-live-2.5-flash-native-audio`.
  val versionId =
    if (id.startsWith("gemini-live-")) "gemini-${id.removePrefix("gemini-live-")}" else id
  val version = geminiMajorVersion(versionId)
  if (version != null) return version >= 3
  return GEMINI_WITH_LOWERCASE_LETTER.matches(versionId) &&
    !PRE_GEMINI_3_UNNUMBERED_NAME.matches(id)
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
internal fun capabilitiesForName(name: String, outputSchemaAndTools: Boolean): LlmCapabilities {
  val gemini3Live = isGemini3LiveOrAbove(name)
  val liveTranslate = isGeminiLiveTranslate(name)
  return LlmCapabilities(
    outputSchemaAndTools = outputSchemaAndTools,
    liveFinalInputTranscription = gemini3Live,
    liveAffectiveDialogAndProactivity = !gemini3Live,
    liveRealtimeText = gemini3Live,
    liveMediaByMimeType = gemini3Live || liveTranslate,
    // False for pre-3 or malformed Gemini names; endpoints, aliases and unknown names go to the
    // server.
    liveContextUpdates = !isGeminiBefore3(name) && !liveTranslate,
  )
}
