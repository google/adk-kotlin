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

package com.google.adk.kt.interop

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.jsontype.TypeSerializer
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.ser.std.StdSerializer
import com.google.adk.kt.agents.credentialMessage
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.workflow.PortCodec
import com.google.adk.kt.workflow.ValueCodec
import kotlin.reflect.KClass

// Java FunctionNode port codecs for TypedStates, rejecting typed credentials on write.

/** The codec a Java input port of [type] uses, to read state key [key] as Java ports do. */
internal fun <T> javaStateReader(type: Class<*>, key: String): PortCodec<T> =
  portCodec(javaType(type), "state key '$key'", KOTLIN_CODEC_TYPES, ::requireReadable)

/** Like [javaStateReader], for a generic type such as `List<String>`. */
internal fun <T> javaStateReader(type: TypeReference<*>, key: String): PortCodec<T> =
  portCodec(javaType(type), "state key '$key'", KOTLIN_CODEC_TYPES, ::requireReadable)

/**
 * Returns the JSON form of [value], named [what], as a Java output port of its class writes it,
 * except that a credential inside [value] fails, since typed state does not store credentials:
 * Jackson would drop its secrets, and the Kotlin codec would write them as plain text.
 */
internal fun encodeJavaStateValue(value: Any, what: String): Any? {
  val javaType = javaType(value.javaClass)
  KOTLIN_CODEC_TYPES[javaType.rawClass]?.let {
    return ValueCodec<Any?>(it).encodeWithoutSecrets(value, what)
  }
  requireWritable(javaType, what)
  val tree: JsonNode =
    try {
      STATE_MAPPER.valueToTree(value)
    } catch (e: IllegalArgumentException) {
      // Jackson's message can quote the value, so no cause.
      require(generateSequence<Throwable>(e) { it.cause }.none { it.isCredentialRejection() }) {
        credentialMessage(what)
      }
      throw IllegalArgumentException("$what has no JSON form as ${javaType.toCanonical()}.")
    }
  return jsonNative(tree)
}

/** Whether this is the failure [CredentialRejector] throws. */
private fun Throwable.isCredentialRejection(): Boolean =
  this is JsonMappingException && originalMessage == CREDENTIAL_INSIDE_VALUE

/** [MAPPER] that fails to write a typed credential, for state values. */
@OptIn(ExperimentalAuthApi::class)
private val STATE_MAPPER: ObjectMapper =
  MAPPER.copy()
    .registerModule(
      SimpleModule("AdkStateCredentials")
        .addSerializer(AuthCredential::class.java, CredentialRejector)
        .addSerializer(AuthConfig::class.java, CredentialRejector)
        .addSerializer(Secret::class.java, CredentialRejector)
    )

/** Fails to write a typed credential, naming no part of it. */
private object CredentialRejector : StdSerializer<Any>(Any::class.java) {
  override fun serialize(value: Any, gen: JsonGenerator, provider: SerializerProvider) {
    throw JsonMappingException.from(gen, CREDENTIAL_INSIDE_VALUE)
  }

  override fun serializeWithType(
    value: Any,
    gen: JsonGenerator,
    provider: SerializerProvider,
    typeSer: TypeSerializer,
  ) {
    throw JsonMappingException.from(gen, CREDENTIAL_INSIDE_VALUE)
  }
}

/** The message [CredentialRejector] fails with, so [encodeJavaStateValue] can name the value. */
private const val CREDENTIAL_INSIDE_VALUE = "A typed credential has no JSON form inside a value."

/** The class Jackson reads for [type], such as `List` for `List<String>`. */
internal fun javaRawClass(type: TypeReference<*>): KClass<*> = javaType(type).rawClass.kotlin
