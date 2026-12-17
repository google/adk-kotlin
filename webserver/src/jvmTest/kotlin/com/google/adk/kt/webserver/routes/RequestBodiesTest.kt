/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.kt.webserver.routes

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.webserver.jsonBody
import com.google.common.truth.Truth.assertThat
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@OptIn(FrameworkInternalApi::class)
@RunWith(JUnit4::class)
class RequestBodiesTest {

  @Test
  fun requiredBody_decoderRaisingIllegalState_isUnprocessable() = testApplication {
    // A custom serializer may refuse a value with IllegalStateException, not a kotlinx exception.
    application {
      install(ContentNegotiation) { json(adkJson) }
      routing {
        post("/probe") {
          call.receiveRequiredBodyOrRespond<RefusedBody>() ?: return@post
          call.respond(HttpStatusCode.OK)
        }
      }
    }

    val response = client.post("/probe") { jsonBody("\"any\"") }

    assertThat(response.status).isEqualTo(HttpStatusCode.UnprocessableEntity)
  }

  @Serializable(with = RefusingSerializer::class) private class RefusedBody

  private object RefusingSerializer : KSerializer<RefusedBody> {
    override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("RefusedBody", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: RefusedBody) = encoder.encodeString("")

    override fun deserialize(decoder: Decoder): RefusedBody = throw IllegalStateException("refused")
  }
}
