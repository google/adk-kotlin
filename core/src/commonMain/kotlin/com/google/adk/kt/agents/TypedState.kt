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

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.sessions.State
import com.google.adk.kt.workflow.NodeInputValidationException
import com.google.adk.kt.workflow.PortCodec
import com.google.adk.kt.workflow.ValueCodec
import kotlin.reflect.KClass
import kotlin.reflect.KType

/** Decodes [value], read from state key [key], as [kType]; a missing or removed value is `null`. */
@PublishedApi
internal fun decodeStateValue(value: Any?, key: String, kType: KType): Any? =
  decodeStateValue(value, key, kType.classifier as? KClass<*>) { ValueCodec<Any?>(kType) }

/** Encodes [value], written to state key [key], in the JSON form of [kType]'s serializer. */
@PublishedApi
internal fun encodeStateValue(value: Any, key: String, kType: KType): Any =
  encodeStateValue(value, key) { what -> ValueCodec<Any?>(kType).encodeWithoutSecrets(value, what) }

/**
 * Decodes [value], read from state key [key], as [type] with the codec from [codec]. Credentials
 * are rejected, as a [type] or as a typed [value], since converting one would reveal its secrets.
 */
internal fun decodeStateValue(
  value: Any?,
  key: String,
  type: KClass<*>?,
  codec: () -> PortCodec<*>,
): Any? {
  require(type == null || type !in CREDENTIAL_CLASSES) {
    "state key '$key' is read as ${type?.simpleName}, a credential type, which typed state does " +
      "not read. Read a credential the app sent back with Context.getAuthResponse."
  }
  // A pending delta or a committed-only state view can hold the removal sentinel, meaning absence.
  if (value == null || value === State.REMOVED) return null
  require(!holdsCredential(value)) { credentialMessage("state key '$key'") }
  return try {
    codec().coerce(value, "state key '$key'")
  } catch (e: NodeInputValidationException) {
    throw IllegalArgumentException(e.message, e)
  }
}

/**
 * Encodes [value], written to state key [key], with [encode], which names the value as it is given.
 * [State.REMOVED] is kept as it is, and a credential, also inside a map or list, is rejected.
 */
internal fun encodeStateValue(value: Any, key: String, encode: (what: String) -> Any?): Any {
  if (value === State.REMOVED) return value
  require(!holdsCredential(value)) { credentialMessage("state key '$key'") }
  val encoded = requireNotNull(encode("state key '$key'")) { "state key '$key' encodes to null." }
  require(isFinite(encoded)) {
    "state key '$key' holds a non-finite number, which has no JSON form."
  }
  return encoded
}

/** The credential classes typed state neither stores nor reads. */
@OptIn(ExperimentalAuthApi::class)
private val CREDENTIAL_CLASSES: Set<KClass<*>> =
  setOf(
    AuthCredential::class,
    AuthCredential.ApiKey::class,
    AuthCredential.Http::class,
    AuthCredential.OAuth2::class,
    AuthCredential.ServiceAccount::class,
    AuthConfig::class,
    Secret::class,
  )

/** Whether [value] is a credential or a map (key or value), list or array holding one. */
@OptIn(ExperimentalAuthApi::class)
private fun holdsCredential(value: Any?): Boolean =
  when (value) {
    is AuthCredential,
    is AuthConfig,
    is Secret -> true
    is Map<*, *> -> value.entries.any { (k, v) -> holdsCredential(k) || holdsCredential(v) }
    is Iterable<*> -> value.any { holdsCredential(it) }
    is Array<*> -> value.any { holdsCredential(it) }
    else -> false
  }

/** The message for a credential in [what], such as a state key, which typed state rejects. */
internal fun credentialMessage(what: String): String =
  "$what holds a credential, which typed state does not store or read. Save it with a " +
    "CredentialService, and read one the app sent back with getAuthResponse."

/** Whether every number in [value], a JSON form, is finite. */
private fun isFinite(value: Any?): Boolean =
  when (value) {
    is Double -> value.isFinite()
    is Map<*, *> -> value.values.all { isFinite(it) }
    is List<*> -> value.all { isFinite(it) }
    else -> true
  }
