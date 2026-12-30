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

package com.google.adk.kt.webserver.models

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.events.Event
import com.google.adk.kt.serialization.jsonElementToAny
import com.google.adk.kt.sessions.State
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Tool
import kotlinx.serialization.Contextual
import kotlinx.serialization.ContextualSerializer
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames

/**
 * Response for the `/version` endpoint.
 *
 * Exactly one of [languageVersion] and [legacyLanguageVersion] is set; `adkJson` omits the other,
 * so the response never carries both spellings for a strict decoder to reject.
 */
@Serializable
data class VersionInfo(
  val version: String,
  val language: String,
  val languageVersion: String? = null,
  @SerialName("language_version") val legacyLanguageVersion: String? = null,
) {
  companion object {
    /** Builds the response in the enforced camelCase spelling, or the default one. */
    fun of(version: String, language: String, languageVersion: String, camelCase: Boolean) =
      if (camelCase) VersionInfo(version, language, languageVersion = languageVersion)
      else VersionInfo(version, language, legacyLanguageVersion = languageVersion)
  }
}

/**
 * Body of `/run` and `/run_sse`.
 *
 * A top-level null value in [stateDelta] removes its key because session state cannot hold null. A
 * change to `app:` or `user:` state, which other sessions read, is refused with 400, but such keys
 * sent back unchanged from a session read are dropped.
 */
@Serializable
data class AgentRunRequest(
  @JsonNames("app_name") val appName: String,
  @JsonNames("user_id") val userId: String,
  @JsonNames("session_id") val sessionId: String? = null,
  @JsonNames("new_message") val newMessage: Content? = null,
  val streaming: Boolean = false,
  @JsonNames("state_delta")
  val stateDelta: Map<String, @Serializable(with = StateDeltaValueSerializer::class) Any>? = null,
  @JsonNames("invocation_id") val invocationId: String? = null,
)

/**
 * Reads a state-delta value like the contextual `Any` serializer, but maps JSON null to
 * [State.REMOVED] because session state cannot hold null.
 */
internal object StateDeltaValueSerializer : KSerializer<Any> {
  private val delegate = ContextualSerializer(Any::class)

  override val descriptor: SerialDescriptor = delegate.descriptor

  override fun serialize(encoder: Encoder, value: Any) = delegate.serialize(encoder, value)

  @OptIn(FrameworkInternalApi::class)
  override fun deserialize(decoder: Decoder): Any {
    if (decoder !is JsonDecoder) return delegate.deserialize(decoder)
    return jsonElementToAny(decoder.decodeJsonElement()) ?: State.REMOVED
  }
}

/**
 * Body of the session-creation routes; every field is optional, and a request carrying no body at
 * all is valid. The `{sessionId}` route takes its id from the path, so [sessionId] is read only by
 * `POST /apps/{app}/users/{uid}/sessions`; top-level null values in [state] are dropped, because
 * session state cannot hold them, and so are `app:` and `user:` keys, which other sessions read.
 */
@Serializable
internal data class CreateSessionRequest(
  @JsonNames("session_id") val sessionId: String? = null,
  val state: Map<String, @Contextual Any?>? = null,
  val events: List<Event>? = null,
)

/**
 * Body of `PATCH /apps/{app}/users/{uid}/sessions/{sessionId}`. [stateDelta] follows the rules of
 * [AgentRunRequest.stateDelta], except that `temp:` keys are dropped because no invocation runs,
 * and keys sent back unchanged are dropped because a read omits credential secrets.
 */
@Serializable
internal data class UpdateSessionRequest(
  @JsonNames("state_delta")
  val stateDelta: Map<String, @Serializable(with = StateDeltaValueSerializer::class) Any>
)

/**
 * Body of `POST /apps/{app}/users/{uid}/sessions/{sessionId}/artifacts` that names the artifact and
 * can attach [customMetadata] to the saved version. The route also takes a bare [Part].
 * [customMetadata] stays JSON so the route checks it before any service stores it.
 */
@Serializable
internal data class SaveArtifactRequest(
  val filename: String,
  val artifact: Part,
  @JsonNames("custom_metadata") val customMetadata: Map<String, JsonElement>? = null,
)

@Serializable internal data class RunResponse(val output: String, val sessionId: String)

/**
 * Terminal frame for `/run_sse` when a run fails after the stream has opened.
 *
 * Carries the `error` key, valued `"<Type>: <message>"`.
 */
@Serializable internal data class SseError(val error: String)

@Serializable
data class SessionDto(
  val id: String?,
  val appName: String,
  val userId: String,
  val state: Map<String, @Contextual Any>?,
  val events: List<Event>?,
  val lastUpdateTime: Long?,
)

/**
 * The JSON form of a [com.google.adk.kt.artifacts.ArtifactVersion]. [customMetadata] has no
 * default, so `adkJson` always emits it, even when empty.
 */
@Serializable
internal data class ArtifactVersionDto(
  val version: Int,
  val canonicalUri: String,
  val customMetadata: Map<String, @Contextual Any?>,
  @SerialName("createTime") val createTimeEpochSeconds: Double,
  val mimeType: String?,
)

/**
 * Response for the `/apps/{appName}/app-info` endpoint.
 *
 * [agents] holds every LLM agent reachable from the root agent, indexed by agent name, so a caller
 * grading a run can look up the instruction and tools behind any agent that produced an event.
 * [rootAgentName] names the app's entry point, which is absent from [agents] when it is not itself
 * an LLM agent.
 */
@Serializable
internal data class AppInfo(
  val name: String,
  val rootAgentName: String,
  val description: String,
  val language: String,
  val agents: Map<String, AgentInfo>,
)

/**
 * One LLM agent's metadata within an [AppInfo].
 *
 * [tools] and [subAgents] are always emitted, empty included: `adkJson` drops defaulted properties,
 * and a caller reading a required field should not have to tell "no tools" from "absent".
 */
@Serializable
internal data class AgentInfo(
  val name: String,
  val description: String,
  val instruction: String,
  @EncodeDefault(EncodeDefault.Mode.ALWAYS) val tools: List<Tool> = emptyList(),
  @EncodeDefault(EncodeDefault.Mode.ALWAYS) val subAgents: List<String> = emptyList(),
)
