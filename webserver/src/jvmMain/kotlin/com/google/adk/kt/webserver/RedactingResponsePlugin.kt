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

package com.google.adk.kt.webserver

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.auth.CredentialRedaction
import io.ktor.http.ContentType
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.util.pipeline.PipelinePhase

private val ADK_REDACT_JSON_PHASE = PipelinePhase("AdkRedactJson")

/**
 * Runs after `ContentNegotiation` and `DefaultTransform` serialize a response, and before
 * `ContentEncoding` (such as compression) transforms the bytes.
 */
private object BeforeContentEncoding : Hook<(OutgoingContent) -> OutgoingContent?> {
  override fun install(
    pipeline: ApplicationCallPipeline,
    handler: (OutgoingContent) -> OutgoingContent?,
  ) {
    pipeline.sendPipeline.insertPhaseBefore(
      ApplicationSendPipeline.ContentEncoding,
      ADK_REDACT_JSON_PHASE,
    )
    pipeline.sendPipeline.intercept(ADK_REDACT_JSON_PHASE) { content ->
      if (content is OutgoingContent) {
        handler(content)?.let { subject = it }
      }
    }
  }
}

/**
 * Redacts credential secrets from JSON responses sent by ADK routes, leaving embedder-defined
 * routes outside ADK unaffected.
 */
internal val jsonResponseRedactionPlugin: RouteScopedPlugin<Unit> =
  createRouteScopedPlugin("AdkJsonResponseRedaction") {
    on(BeforeContentEncoding) { content ->
      when (content) {
        is TextContent ->
          redactedJsonOrNull(content.contentType) { content.text }
            ?.let { TextContent(it, content.contentType, content.status) }
        is ByteArrayContent ->
          redactedJsonOrNull(content.contentType) { content.bytes().decodeToString() }
            ?.let { ByteArrayContent(it.encodeToByteArray(), content.contentType, content.status) }
        else -> null
      }
    }
  }

/**
 * Returns the [text] of a JSON body without credential secrets, or null if [contentType] isn't JSON
 * or redaction changed nothing, so the body is sent as it is.
 */
@OptIn(FrameworkInternalApi::class)
private inline fun redactedJsonOrNull(contentType: ContentType?, text: () -> String): String? {
  if (contentType?.match(ContentType.Application.Json) != true) return null
  val original = text()
  return CredentialRedaction.redactJson(original).takeIf { it != original }
}
