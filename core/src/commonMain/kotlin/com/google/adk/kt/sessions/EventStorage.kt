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

package com.google.adk.kt.sessions

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.auth.isSignInRequest
import com.google.adk.kt.auth.isSignInResponse
import com.google.adk.kt.collections.concurrentMutableMapOf
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.serialization.AnySerializer
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.serialization.jsonElementToAny
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.ToolCall
import com.google.adk.kt.types.ToolResponse
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer

private val freeFormMapSerializer = MapSerializer(String.serializer(), AnySerializer.nullable)

/**
 * Returns this event as a session store writes it, with typed credentials keeping their secrets
 * only in its sign-in fields, state delta, output and requested auth configs, which ADK reads back.
 * Elsewhere they lose them, since a reloaded value is plain and would show them to the model.
 *
 * Closed [Part] instances, closed lists ([FunctionCall.partialArgs], [FunctionResponse.parts]), and
 * binary payloads ([Part.inlineData], [Part.thoughtSignature], and inline media inside
 * [FunctionResponse.parts]) are reused by reference rather than cloned through JSON, so callers
 * must keep those byte arrays and caller-owned lists stable concurrently while encoding. Structural
 * containers ([Content.parts],
 * [EventActions], [EventActions.requestedToolConfirmations], [Event.customMetadata], and the five
 * non-exempt free-form [Part] maps) are snapshotted or canonicalized to empty immutable collections
 * so a later mutation cannot insert an unscrubbed secret before the revealing encoder runs. Exempt
 * sign-in call/response fields are passed through as built.
 */
internal fun Event.forStorage(): Event =
  copy(
    content = content?.forStorage(),
    customMetadata =
      customMetadata?.let { map ->
        if (map.isEmpty()) {
          emptyMap()
        } else {
          map.mapValues { (_, value) -> value?.withoutCredentialSecrets() }
        }
      },
    actions = actions.forStorage(),
  )

private fun EventActions.forStorage(): EventActions {
  val confirmations =
    if (requestedToolConfirmations.isEmpty()) {
      concurrentMutableMapOf()
    } else {
      requestedToolConfirmations.mapValuesTo(concurrentMutableMapOf()) { (_, confirmation) ->
        confirmation.copy(payload = confirmation.payload?.withoutCredentialSecrets())
      }
    }
  return copy(
    requestedToolConfirmations = confirmations,
    compaction = compaction?.let { it.copy(compactedContent = it.compactedContent.forStorage()) },
  )
}

private fun Content.forStorage(): Content =
  copy(parts = if (parts.isEmpty()) emptyList() else parts.map { it.forStorage() })

/**
 * Scrubs only the five fields on [Part] that can carry free-form `@Contextual Any?` values
 * ([Part.functionCall], [Part.functionResponse], [Part.toolCall], [Part.toolResponse], and
 * [Part.partMetadata]). Sign-in requests and responses are exempted per field so sibling metadata
 * or calls on the same [Part] are still scrubbed. Closed fields such as [Part.inlineData] and
 * [Part.thoughtSignature] are never round-tripped through JSON.
 */
private fun Part.forStorage(): Part {
  val call = functionCall
  val newCall = if (call != null && !call.isSignInRequest) call.forStorage() else call
  val response = functionResponse
  val newResponse =
    if (response != null && !response.isSignInResponse) response.forStorage() else response
  val tCall = toolCall
  val newToolCall = tCall?.forStorage()
  val tResponse = toolResponse
  val newToolResponse = tResponse?.forStorage()
  val metadata = partMetadata
  val newMetadata = metadata?.scrubFreeFormMap()
  if (
    newCall === call &&
      newResponse === response &&
      newToolCall === tCall &&
      newToolResponse === tResponse &&
      newMetadata === metadata
  ) {
    return this
  }
  return copy(
    functionCall = newCall,
    functionResponse = newResponse,
    toolCall = newToolCall,
    toolResponse = newToolResponse,
    partMetadata = newMetadata,
  )
}

private fun FunctionCall.forStorage(): FunctionCall {
  val newArgs = args.scrubFreeFormMap()
  return if (newArgs === args) this else copy(args = newArgs)
}

private fun FunctionResponse.forStorage(): FunctionResponse {
  val newResponse = response.scrubFreeFormMap()
  return if (newResponse === response) this else copy(response = newResponse)
}

private fun ToolCall.forStorage(): ToolCall {
  val newArgs = args?.scrubFreeFormMap()
  return if (newArgs === args) this else copy(args = newArgs)
}

private fun ToolResponse.forStorage(): ToolResponse {
  val newResponse = response?.scrubFreeFormMap()
  return if (newResponse === response) this else copy(response = newResponse)
}

/**
 * Round-trips a non-empty typed `Map<String, Any?>` through [adkJson] using
 * [freeFormMapSerializer], preserving iteration order, nulls, outer-map sentinel-key shape, and
 * numeric normalization identically to `Part.serializer()`. Empty maps are canonicalized to
 * [emptyMap] so a caller-owned mutable map cannot be mutated later before encoding.
 */
@OptIn(FrameworkInternalApi::class)
private fun Map<String, Any?>.scrubFreeFormMap(): Map<String, Any?> =
  if (isEmpty()) {
    emptyMap()
  } else {
    adkJson.decodeFromJsonElement(
      freeFormMapSerializer,
      adkJson.encodeToJsonElement(freeFormMapSerializer, this),
    )
  }

/** Returns this free-form value as JSON gives it back, its typed credentials without secrets. */
@OptIn(FrameworkInternalApi::class)
private fun Any.withoutCredentialSecrets(): Any? = jsonElementToAny(anyToJsonElement(this))
