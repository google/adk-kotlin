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

// typeOf<T>() is a compiler intrinsic and does not require kotlin-reflect.
@file:Suppress("KotlinReflectNeeded")

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.ExperimentalWorkflowApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthConfigSerializer
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.AuthCredentialSerializer
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.auth.SecretSerializer
import com.google.adk.kt.auth.decodeFromPlainOrNull
import com.google.adk.kt.sessions.State
import com.google.adk.kt.workflow.NodeInputValidationException
import com.google.adk.kt.workflow.PortCodec
import com.google.adk.kt.workflow.ValueCodec
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlinx.serialization.KSerializer

/** Like [Context.getState], for a read-only context. */
@ExperimentalWorkflowApi
inline fun <reified T> ReadonlyContext.getState(key: String): T? =
  decodeStateValue(state[key], key, typeOf<T>()) as T?

/** Decodes [value], read from state key [key], as [kType]; a missing or removed value is `null`. */
@PublishedApi
@OptIn(ExperimentalWorkflowApi::class)
internal fun decodeStateValue(value: Any?, key: String, kType: KType): Any? =
  decodeStateValue(value, key, kType.classifier as? KClass<*>) { ValueCodec<Any?>(kType) }

/** Encodes [value], written to state key [key], in the JSON form of [kType]'s serializer. */
@PublishedApi
@OptIn(ExperimentalWorkflowApi::class)
internal fun encodeStateValue(value: Any, key: String, kType: KType): Any =
  encodeStateValue(value, key) { what -> ValueCodec<Any?>(kType).encodeWithoutSecrets(value, what) }

/**
 * Decodes [value], read from state key [key], as [type] with the codec from [codec], or as a typed
 * credential when [type] is one, since those have no public serializer.
 */
@OptIn(ExperimentalWorkflowApi::class)
internal fun decodeStateValue(
  value: Any?,
  key: String,
  type: KClass<*>?,
  codec: () -> PortCodec<*>,
): Any? {
  // A committed-only state view can still hold the removal sentinel, which stands for absence.
  if (value == null || value === State.REMOVED) return null
  val serializer = type?.let { credentialSerializer(it) }
  if (type != null && serializer != null) {
    val credential = if (type.isInstance(value)) value else decodeFromPlainOrNull(serializer, value)
    require(type.isInstance(credential)) {
      "validation error: state key '$key' does not hold a ${type.simpleName}."
    }
    return credential
  }
  return try {
    codec().coerce(value, "state key '$key'")
  } catch (e: NodeInputValidationException) {
    throw IllegalArgumentException(e.message, e)
  }
}

/**
 * Encodes [value], written to state key [key], with [encode], which names the value as it is given
 * and rejects a credential inside it. A typed credential itself is kept as it is.
 */
@OptIn(ExperimentalAuthApi::class)
internal fun encodeStateValue(value: Any, key: String, encode: (what: String) -> Any?): Any {
  if (value is AuthCredential || value is AuthConfig || value is Secret) return value
  val encoded = requireNotNull(encode("state key '$key'")) { "state key '$key' encodes to null." }
  require(isFinite(encoded)) {
    "state key '$key' holds a non-finite number, which has no JSON form."
  }
  return encoded
}

/** The serializer of [type] when it is a typed credential class, which has no public serializer. */
@OptIn(ExperimentalAuthApi::class)
private fun credentialSerializer(type: KClass<*>): KSerializer<*>? =
  when (type) {
    AuthCredential::class,
    AuthCredential.ApiKey::class,
    AuthCredential.Http::class,
    AuthCredential.OAuth2::class,
    AuthCredential.ServiceAccount::class -> AuthCredentialSerializer
    AuthConfig::class -> AuthConfigSerializer
    Secret::class -> SecretSerializer
    else -> null
  }

/** Whether every number in [value], a JSON form, is finite. */
private fun isFinite(value: Any?): Boolean =
  when (value) {
    is Double -> value.isFinite()
    is Float -> value.isFinite()
    is Map<*, *> -> value.values.all { isFinite(it) }
    is List<*> -> value.all { isFinite(it) }
    else -> true
  }
