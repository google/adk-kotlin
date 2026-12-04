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

package com.google.adk.kt.auth

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.sessions.withoutStateScope
import com.google.adk.kt.types.FunctionCall
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.modules.SerializersModule

/**
 * Registered only in [adkSecretRevealingJson]'s serializers module, so it marks an encoder that
 * writes secrets in clear, also in a `Json` built from that module with more serializers added.
 */
@Serializable private object RevealsSecrets

/** Whether this encoder writes credential secrets in clear, as [adkSecretRevealingJson] does. */
internal fun Encoder.revealsSecrets(): Boolean =
  serializersModule.getContextual(RevealsSecrets::class) != null

/**
 * [adkJson] that writes credential secrets in clear, for session and credential storage, credential
 * keys and internal round trips. [adkJson] leaves them out, so ADK writes one only through this
 * instance or a `Json` built from it.
 */
@SecretAccess
@OptIn(ExperimentalAuthApi::class, FrameworkInternalApi::class)
internal val adkSecretRevealingJson: Json =
  Json(from = adkJson) {
    serializersModule = SerializersModule {
      include(adkJson.serializersModule)
      contextual(RevealsSecrets::class, RevealsSecrets.serializer())
    }
  }

/**
 * Returns the JSON form of [value] if it is an [AuthCredential], an [AuthConfig] or a [Secret], or
 * null if it is none of them. Its secrets are written only when this is [adkSecretRevealingJson] or
 * derived from it.
 */
@OptIn(ExperimentalAuthApi::class)
internal fun Json.encodeCredentialOrNull(value: Any): JsonElement? =
  when (value) {
    is AuthCredential -> encodeToJsonElement(AuthCredentialSerializer, value)
    is AuthConfig -> encodeToJsonElement(AuthConfigSerializer, value)
    is Secret -> encodeToJsonElement(SecretSerializer, value)
    else -> null
  }

/**
 * Returns [value], a plain value as session state or function call arguments hold it, decoded with
 * [deserializer], or null if it has no JSON form or [deserializer] rejects it with an
 * `IllegalArgumentException`, which includes `SerializationException`.
 */
@OptIn(ExperimentalAuthApi::class, FrameworkInternalApi::class, SecretAccess::class)
internal fun <T> decodeFromPlainOrNull(deserializer: DeserializationStrategy<T>, value: Any?): T? =
  try {
    // Revealing, so that a typed credential inside [value] keeps its secrets.
    adkJson.decodeFromJsonElement(deserializer, anyToJsonElement(value, adkSecretRevealingJson))
  } catch (e: IllegalArgumentException) {
    null
  }

/**
 * Runs [encode] on a value that can hold secrets in clear.
 *
 * @throws IllegalArgumentException if encoding fails. Its message names no input and it keeps no
 *   cause, since a serializer's message can quote partial output or map keys.
 */
internal inline fun encodeToSecretJson(encode: () -> String): String =
  try {
    encode()
  } catch (e: IllegalArgumentException) {
    throw IllegalArgumentException(UNENCODABLE_JSON)
  }

/**
 * Returns [json], which can hold secrets in clear, decoded with [deserializer].
 *
 * @throws IllegalArgumentException if [json] isn't that shape. Its message names no input and it
 *   keeps no cause, since a parser's message can quote the secrets in [json].
 */
@OptIn(FrameworkInternalApi::class)
internal fun <T> decodeFromSecretJson(deserializer: DeserializationStrategy<T>, json: String): T =
  try {
    adkJson.decodeFromString(deserializer, json)
  } catch (e: IllegalArgumentException) {
    throw IllegalArgumentException(MALFORMED_JSON)
  } catch (e: IllegalStateException) {
    // AnySerializer reports a JSON null where a value must be.
    throw IllegalArgumentException(MALFORMED_JSON)
  }

private const val UNENCODABLE_JSON = "Value cannot be encoded as JSON."
private const val MALFORMED_JSON = "Malformed JSON."

/**
 * Returns this JSON without credential secrets at any depth, covering credential objects,
 * credential-holding fields, credential calls and responses, and ADK credential state keys.
 * Non-null primitives under ADK credential state keys or in a credential call's response become
 * [REDACTED], while `authScheme`, `AuthConfig`, and `AuthCredential` metadata stays intact.
 */
internal fun JsonElement.withoutSecrets(): JsonElement =
  when (this) {
    is JsonObject ->
      when {
        looksLikeCredential() -> redactAsCredential()
        looksLikeCredentialCall() -> redactAsCredentialCall()
        else -> mapFields { key, value -> value.redactAsValueOf(key) }
      }
    is JsonArray -> mapItems { it.withoutSecrets() }
    is JsonPrimitive -> this
  }

/**
 * Returns this object, the `args` of a call named [callName], without credential secrets. A call
 * named in [FunctionCall.CREDENTIAL_CALL_NAMES] has its `authConfig` redacted as a credential, as
 * [withoutSecrets] does for the whole call; any other call's args are redacted by [withoutSecrets].
 */
@OptIn(FrameworkInternalApi::class)
internal fun JsonObject.withoutSecretsAsArgsOf(callName: String): JsonObject =
  if (callName in FunctionCall.CREDENTIAL_CALL_NAMES) {
    redactAsCredentialCallArgs() as JsonObject
  } else {
    withoutSecrets() as JsonObject
  }

/**
 * Returns this object, the `response` of a call named [callName], without credential secrets. A
 * response to a call named in [FunctionCall.CREDENTIAL_CALL_NAMES] has every bare value outside a
 * recognizable credential turned into [REDACTED], as [withoutSecrets] does for the whole response;
 * any other response is redacted by [withoutSecrets].
 */
@OptIn(FrameworkInternalApi::class)
internal fun JsonObject.withoutSecretsAsResponseOf(callName: String): JsonObject =
  if (callName in FunctionCall.CREDENTIAL_CALL_NAMES) {
    redactAsCredentialCallResponse() as JsonObject
  } else {
    withoutSecrets() as JsonObject
  }

/** A call or response that asks for or returns a credential: its `args` and `response` hold one. */
private fun JsonObject.redactAsCredentialCall(): JsonObject = mapFields { key, value ->
  when {
    key == "args" && value is JsonObject -> value.redactAsCredentialCallArgs()
    key == "response" -> value.redactAsCredentialCallResponse()
    else -> value.redactAsValueOf(key)
  }
}

/** Redacts this value by the key that holds it, outside any credential. */
private fun JsonElement.redactAsValueOf(key: String): JsonElement =
  when {
    key.isCredentialStateKey() || key in CREDENTIAL_HOLDING_KEYS -> redactAsCredentialStateValue()
    else -> withoutSecrets()
  }

/** Arguments of a credential call: `authConfig` holds a credential, the rest are app values. */
private fun JsonObject.redactAsCredentialCallArgs(): JsonElement =
  if (looksLikeCredential()) {
    redactAsCredential()
  } else {
    mapFields { key, value ->
      if (key in AUTH_CONFIG_ARG_KEYS) value.redactAsCredential() else value.redactAsValueOf(key)
    }
  }

/** Drops secret fields at any depth, keeping auth schemes and other credential metadata. */
private fun JsonElement.redactAsCredential(): JsonElement =
  when (this) {
    is JsonObject ->
      withoutSecretFields().mapFields { key, value ->
        when {
          key in AUTH_SCHEME_KEYS -> value.withoutSecrets()
          key.isCredentialStateKey() || key in CREDENTIAL_HOLDING_KEYS ->
            value.redactAsCredentialStateValue()
          else -> value.redactAsCredential()
        }
      }
    is JsonArray -> mapItems { it.redactAsCredential() }
    is JsonPrimitive -> this
  }

/**
 * A value under an ADK credential state key or a credential-holding key: a bare value is a secret,
 * an object a credential.
 */
private fun JsonElement.redactAsCredentialStateValue(): JsonElement =
  when (this) {
    is JsonObject -> redactAsCredential()
    is JsonArray -> mapItems { it.redactAsCredentialStateValue() }
    is JsonPrimitive -> redacted()
  }

/**
 * A credential call's response, whose shape the app chooses: every bare value is a secret unless it
 * sits in a recognizable credential.
 */
private fun JsonElement.redactAsCredentialCallResponse(): JsonElement =
  when (this) {
    is JsonObject ->
      if (looksLikeCredential() || hasAuthSchemeOrCredentialField()) {
        redactAsCredential()
      } else {
        withoutSecretFields().mapFields { key, value ->
          when {
            key in CREDENTIAL_PAYLOAD_KEYS && value is JsonObject -> value.redactAsCredential()
            else -> value.redactAsCredentialCallResponse()
          }
        }
      }
    is JsonArray -> mapItems { it.redactAsCredentialCallResponse() }
    is JsonPrimitive -> redacted()
  }

/**
 * Whether this object looks like a credential's JSON form, typed or as a session reloads it. It
 * goes by the `authType` value rather than a decode, so one that fails to decode still counts.
 */
private fun JsonObject.looksLikeCredential(): Boolean = AUTH_TYPE_KEYS.any { key ->
  val kind = this[key] as? JsonPrimitive
  kind != null && kind.isString && kind.content in AUTH_TYPE_VALUES
}

/**
 * Whether this object looks like a call or response named in [FunctionCall.CREDENTIAL_CALL_NAMES].
 */
@OptIn(FrameworkInternalApi::class)
private fun JsonObject.looksLikeCredentialCall(): Boolean {
  val name = this["name"] as? JsonPrimitive
  return name != null && name.isString && name.content in FunctionCall.CREDENTIAL_CALL_NAMES
}

private fun JsonObject.hasAuthSchemeOrCredentialField(): Boolean =
  AUTH_SCHEME_KEYS.any { this[it] is JsonObject } ||
    CREDENTIAL_HOLDING_KEYS.any { this[it] is JsonObject }

private fun JsonObject.withoutSecretFields(): JsonObject =
  JsonObject(filterKeys { it !in CREDENTIAL_SECRET_KEYS })

private inline fun JsonObject.mapFields(
  transform: (key: String, value: JsonElement) -> JsonElement
): JsonObject = JsonObject(mapValues { (key, value) -> transform(key, value) })

private inline fun JsonArray.mapItems(transform: (JsonElement) -> JsonElement): JsonArray =
  JsonArray(map(transform))

private fun JsonPrimitive.redacted(): JsonPrimitive =
  if (this is JsonNull) this else JsonPrimitive(REDACTED)

/** Returns JSON text without credential secrets, leaving blank or non-JSON text unchanged. */
@OptIn(FrameworkInternalApi::class)
internal fun String.withoutSecretsJson(): String {
  if (isBlank()) return this
  val parsed =
    try {
      adkJson.parseToJsonElement(this)
    } catch (_: SerializationException) {
      return this
    }
  return parsed.withoutSecrets().toString()
}

/**
 * Returns whether this state key is one under which ADK stores a credential or OAuth2 state token,
 * with or without an `app:`, `user:` or `temp:` scope. A custom credential key isn't recognized, so
 * a credential stored under one is the app's.
 */
@OptIn(ExperimentalAuthApi::class)
internal fun String.isCredentialStateKey(): Boolean {
  val key = withoutStateScope()
  return key.startsWith(OAUTH_CREDENTIAL_KEY_PREFIX) ||
    key.startsWith(OAUTH_STATE_KEY_PREFIX) ||
    CredentialKey.isDerived(key)
}

/** Secret fields of a credential's JSON form, in camelCase and snake_case. */
private val CREDENTIAL_SECRET_KEYS: Set<String> =
  setOf(
    "apiKey",
    "api_key",
    "password",
    "token",
    "additionalHeaders",
    "additional_headers",
    "clientSecret",
    "client_secret",
    "authResponseUri",
    "auth_response_uri",
    "authCode",
    "auth_code",
    "accessToken",
    "access_token",
    "refreshToken",
    "refresh_token",
    "idToken",
    "id_token",
    "codeVerifier",
    "code_verifier",
    "privateKeyId",
    "private_key_id",
    "privateKey",
    "private_key",
  )

internal val AUTH_TYPE_KEYS: Set<String> = setOf("authType", "auth_type")

private val AUTH_SCHEME_KEYS: Set<String> = setOf("authScheme", "auth_scheme")

/**
 * Fields that hold a credential by name, so its secrets are dropped even when the value has no
 * `authType`, such as a credential a session reloaded as a map.
 */
private val CREDENTIAL_HOLDING_KEYS: Set<String> =
  setOf(
    "rawAuthCredential",
    "raw_auth_credential",
    "exchangedAuthCredential",
    "exchanged_auth_credential",
    "requestedAuthConfigs",
    "requested_auth_configs",
  )

private val CREDENTIAL_PAYLOAD_KEYS: Set<String> =
  setOf("http", "oauth2", "serviceAccount", "service_account")

internal val AUTH_CONFIG_ARG_KEYS: Set<String> = setOf("authConfig", "auth_config")

/** Credential kinds, in camelCase, snake_case, and upper-case enum names. */
internal val AUTH_TYPE_VALUES: Set<String> =
  setOf(
    "apiKey",
    "api_key",
    "API_KEY",
    "http",
    "HTTP",
    "oauth2",
    "OAUTH2",
    "openIdConnect",
    "open_id_connect",
    "OPEN_ID_CONNECT",
    "serviceAccount",
    "service_account",
    "SERVICE_ACCOUNT",
  )
