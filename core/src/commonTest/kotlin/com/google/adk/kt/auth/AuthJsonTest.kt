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
import com.google.adk.kt.serialization.anyToJsonElement
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Test

@OptIn(ExperimentalAuthApi::class, FrameworkInternalApi::class, SecretAccess::class)
class AuthJsonTest {

  @Test
  fun decodeFromPlainOrNull_plainMap_decodesIt() {
    assertEquals(
      AuthCredential.ApiKey(Secret("k")),
      decodeFromPlainOrNull(
        AuthCredentialSerializer,
        mapOf("authType" to "apiKey", "apiKey" to "k"),
      ),
    )
  }

  @Test
  fun decodeFromPlainOrNull_invalidValue_returnsNull() {
    val values =
      listOf(
        mapOf("authType" to "oauth2", "oauth2" to "not an object"),
        "not a map",
        null,
        // No JSON form, so the conversion itself fails.
        mapOf("authType" to "apiKey", "apiKey" to Any()),
      )

    for (value in values) assertNull(decodeFromPlainOrNull(AuthCredentialSerializer, value))
  }

  @Test
  fun decodeFromPlainOrNull_typedCredential_keepsItsSecrets() {
    val credential = AuthCredential.ApiKey(Secret("k"))

    assertEquals(credential, decodeFromPlainOrNull(AuthCredentialSerializer, credential))
  }

  @Test
  fun encodeToSecretJson_failureQuotingSecret_throwsWithoutQuotingIt() {
    val secret = "sentinel-secret-value"

    val failure =
      assertFailsWith<IllegalArgumentException> {
        encodeToSecretJson { throw IllegalArgumentException(secret, IllegalStateException(secret)) }
      }

    assertFalse(secret in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  @Test
  fun encodeForOutput_isIdempotent() {
    val value =
      mapOf(
        "typed" to AuthCredential.ApiKey(Secret("canary")),
        "plain" to mapOf("authType" to "apiKey", "apiKey" to "canary"),
        "adk_apiKey_39c5e4ced628d031_" to "canary",
      )
    val once =
      CredentialRedaction.encodeForOutput(JsonElement.serializer(), anyToJsonElement(value))

    assertFalse("canary" in once)
    assertEquals(once, CredentialRedaction.encodeForOutput(JsonElement.serializer(), json(once)))
  }

  @Test
  fun encodeForOutput_plainCredentialInAMap_writesItWithoutItsSecret() {
    val value = mapOf("credential" to mapOf("authType" to "apiKey", "apiKey" to "canary"))

    assertEquals(
      """{"credential":{"authType":"apiKey"}}""",
      CredentialRedaction.encodeForOutput(JsonElement.serializer(), anyToJsonElement(value)),
    )
  }

  @Test
  fun isCredentialStateKey_appScopedWorkflowKey_isTrue() {
    assertTrue("app:adk_oauth_credential:i".isCredentialStateKey())
  }

  @Test
  fun isCredentialStateKey_oauthStateKey_isTrue() {
    assertTrue("adk_oauth_state:i".isCredentialStateKey())
    assertTrue("temp:adk_oauth_state:i".isCredentialStateKey())
  }

  @Test
  fun isCredentialStateKey_otherKey_isFalse() {
    assertFalse("my_key".isCredentialStateKey())
  }

  @Test
  fun isCredentialStateKey_tempScopedDerivedKey_isTrue() {
    assertTrue("temp:adk_apiKey_39c5e4ced628d031_".isCredentialStateKey())
  }

  @Test
  fun isCredentialStateKey_twoScopes_isFalse() {
    assertFalse("temp:user:adk_apiKey_39c5e4ced628d031_".isCredentialStateKey())
  }

  @Test
  fun withoutSecrets_appFieldNamedTokenOutsideCredentialJson_keepsIt() {
    val json = json("""{"token": "page-2", "nested": {"apiKey": "app-value"}}""")

    assertEquals(json, json.withoutSecrets())
  }

  @Test
  fun withoutSecrets_barePrimitivesUnderCredentialStateKeys_redactsNonNullValues() {
    val key = "adk_apiKey_39c5e4ced628d031_"
    val json =
      json(
        """{"$key": "k", "temp:$key": 12345, "user:$key": true, "app:$key": null,
          "adk_oauth_credential:i": "k", "adk_oauth_state:i": "state-tok",
          "temp:adk_oauth_state:j": "state-tok-2", "other": "k"}"""
      )

    assertEquals(
      json(
        """{"$key": "<redacted>", "temp:$key": "<redacted>", "user:$key": "<redacted>",
          "app:$key": null, "adk_oauth_credential:i": "<redacted>",
          "adk_oauth_state:i": "<redacted>", "temp:adk_oauth_state:j": "<redacted>",
          "other": "k"}"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_oauth2ThreeLevelsDeepInAnArray_dropsItsTokens() {
    val json =
      json(
        """{"a": [{"b": {"c": {"authType": "oauth2",
          "oauth2": {"clientId": "id", "accessToken": "canary", "refreshToken": "canary"}}}}]}"""
      )

    assertEquals(
      json("""{"a": [{"b": {"c": {"authType": "oauth2", "oauth2": {"clientId": "id"}}}}]}"""),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_snakeCaseCredential_dropsItsSecrets() {
    val json = json("""{"auth_type": "SERVICE_ACCOUNT", "service_account": {"private_key": "k"}}""")

    assertEquals(
      json("""{"auth_type": "SERVICE_ACCOUNT", "service_account": {}}"""),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_credentialHoldingKeysWithoutAuthType_dropsSecrets() {
    val json =
      json(
        """{
          "rawAuthCredential": {"oauth2": {"clientSecret": "s1", "clientId": "id"}},
          "exchanged_auth_credential": {"oauth2": {"access_token": "s2"}},
          "requestedAuthConfigs": {"call-1": {"oauth2": {"authResponseUri": "https://cb?code=x"}}},
          "adk_apiKey_39c5e4ced628d031_": {"apiKey": "s3", "note": "keep"}
        }"""
      )

    assertEquals(
      json(
        """{
          "rawAuthCredential": {"oauth2": {"clientId": "id"}},
          "exchanged_auth_credential": {"oauth2": {}},
          "requestedAuthConfigs": {"call-1": {"oauth2": {}}},
          "adk_apiKey_39c5e4ced628d031_": {"note": "keep"}
        }"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_credentialCallAndResponseWithoutAuthType_dropsSecretsAndRedactsResult() {
    val json =
      json(
        """[
          {"name": "adk_request_credential",
            "args": {"authConfig": {"oauth2": {"clientSecret": "s1", "clientId": "id"}},
              "other": {"token": "keep"}}},
          {"name": "adk_request_credential",
            "response": {"oauth2": {"accessToken": "s2", "clientId": "id"}}},
          {"name": "adk_request_credential",
            "response": {"result": "bare-secret"}},
          {"name": "adk_request_credential",
            "response": {"result": 42}},
          {"name": "adk_request_credential",
            "response": {"result": true}},
          {"name": "adk_request_credential",
            "response": {"result": null}},
          {"name": "mock_function_call_for_required_user_auth",
            "response": {"result": "a2a-secret"}},
          {"name": "mock_function_call_for_required_user_auth",
            "response": {"oauth2": {"accessToken": "s3", "clientId": "id"}}}
        ]"""
      )

    assertEquals(
      json(
        """[
          {"name": "adk_request_credential",
            "args": {"authConfig": {"oauth2": {"clientId": "id"}},
              "other": {"token": "keep"}}},
          {"name": "adk_request_credential",
            "response": {"oauth2": {"clientId": "id"}}},
          {"name": "adk_request_credential",
            "response": {"result": "<redacted>"}},
          {"name": "adk_request_credential",
            "response": {"result": "<redacted>"}},
          {"name": "adk_request_credential",
            "response": {"result": "<redacted>"}},
          {"name": "adk_request_credential",
            "response": {"result": null}},
          {"name": "mock_function_call_for_required_user_auth",
            "response": {"result": "<redacted>"}},
          {"name": "mock_function_call_for_required_user_auth",
            "response": {"oauth2": {"clientId": "id"}}}
        ]"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_credentialCallResponseNonResultKey_redactsPrimitivesAndKeepsAuthMetadata() {
    val json =
      json(
        """[
          {"name": "adk_request_credential",
            "response": {"code": "sk-secret", "otp": "123456", "nested": {"pin": 9999}}},
          {"name": "adk_request_credential",
            "response": {"authType": "http",
              "http": {"scheme": "basic",
                "credentials": {"username": "alice", "password": "pw"}}}},
          {"name": "adk_request_credential",
            "response": {
              "authScheme": {"type": "oauth2", "flows": {"password": {"tokenUrl": "https://t"}}},
              "rawAuthCredential": {"authType": "oauth2",
                "oauth2": {"clientId": "id", "accessToken": "s2"}},
              "credentialKey": "k"}}
        ]"""
      )

    assertEquals(
      json(
        """[
          {"name": "adk_request_credential",
            "response": {"code": "<redacted>", "otp": "<redacted>",
              "nested": {"pin": "<redacted>"}}},
          {"name": "adk_request_credential",
            "response": {"authType": "http",
              "http": {"scheme": "basic", "credentials": {"username": "alice"}}}},
          {"name": "adk_request_credential",
            "response": {
              "authScheme": {"type": "oauth2", "flows": {"password": {"tokenUrl": "https://t"}}},
              "rawAuthCredential": {"authType": "oauth2", "oauth2": {"clientId": "id"}},
              "credentialKey": "k"}}
        ]"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_bareAuthSchemeInCredentialCallResponse_redactsIt() {
    val json =
      json("""{"name": "adk_request_credential", "response": {"authScheme": "canary-scheme"}}""")

    assertEquals(
      json("""{"name": "adk_request_credential", "response": {"authScheme": "<redacted>"}}"""),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_authSchemePasswordFlowUnderHoldingKey_keepsPasswordFlowAndDropsSecrets() {
    val json =
      json(
        """{
          "requestedAuthConfigs": {
            "call-1": {
              "authScheme": {"type": "oauth2", "flows": {"password": {"tokenUrl": "https://t"}}},
              "rawAuthCredential": {"oauth2": {"clientSecret": "s1", "clientId": "id"}}
            }
          },
          "name": "adk_request_credential",
          "args": {
            "authConfig": {
              "auth_scheme": {"type": "oauth2", "flows": {"password": {"tokenUrl": "https://t"}}},
              "raw_auth_credential": {"oauth2": {"access_token": "s2"}}
            }
          }
        }"""
      )

    assertEquals(
      json(
        """{
          "requestedAuthConfigs": {
            "call-1": {
              "authScheme": {"type": "oauth2", "flows": {"password": {"tokenUrl": "https://t"}}},
              "rawAuthCredential": {"oauth2": {"clientId": "id"}}
            }
          },
          "name": "adk_request_credential",
          "args": {
            "authConfig": {
              "auth_scheme": {"type": "oauth2", "flows": {"password": {"tokenUrl": "https://t"}}},
              "raw_auth_credential": {"oauth2": {}}
            }
          }
        }"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_arrayUnderCredentialHoldingOrStateKey_redactsElements() {
    val json =
      json(
        """{
          "rawAuthCredential": [{"oauth2": {"clientSecret": "s1", "clientId": "id"}}],
          "requestedAuthConfigs": [{"oauth2": {"accessToken": "s2"}}],
          "adk_apiKey_39c5e4ced628d031_":
            ["bare-secret", 99, true, null, {"apiKey": "s3", "note": "keep"}]
        }"""
      )

    assertEquals(
      json(
        """{
          "rawAuthCredential": [{"oauth2": {"clientId": "id"}}],
          "requestedAuthConfigs": [{"oauth2": {}}],
          "adk_apiKey_39c5e4ced628d031_":
            ["<redacted>", "<redacted>", "<redacted>", null, {"note": "keep"}]
        }"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_credentialCallArgsHoldingCredentialDirectly_dropsSecret() {
    val json =
      json("""{"name": "adk_request_credential", "args": {"authType": "apiKey", "apiKey": "s1"}}""")

    assertEquals(
      json("""{"name": "adk_request_credential", "args": {"authType": "apiKey"}}"""),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_nonPrimitiveAuthType_doesNotFail() {
    val json =
      json(
        """{"a": {"authType": {"nested": true}, "token": "keep"},
          "b": {"authType": ["apiKey"], "apiKey": "keep"}}"""
      )

    assertEquals(json, json.withoutSecrets())
  }

  @Test
  fun withoutSecrets_credentialHoldingKeyInCredentialCallResponse_redactsBareValue() {
    val json =
      json("""{"name": "adk_request_credential", "response": {"requestedAuthConfigs": "tok"}}""")

    assertEquals(
      json(
        """{"name": "adk_request_credential", "response": {"requestedAuthConfigs": "<redacted>"}}"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_bareValueUnderCredentialHoldingKeyInAppData_redactsIt() {
    val json = json("""{"exchangedAuthCredential": "canary-held", "keep": "app-value"}""")

    assertEquals(
      json("""{"exchangedAuthCredential": "<redacted>", "keep": "app-value"}"""),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_bareValueUnderCredentialHoldingKeyBesideAuthScheme_redactsItAndKeepsScheme() {
    val json =
      json(
        """{"name": "adk_request_credential",
          "response": {"authScheme": {"type": "apiKey"}, "exchangedAuthCredential": "canary-held"}}"""
      )

    assertEquals(
      json(
        """{"name": "adk_request_credential",
          "response": {"authScheme": {"type": "apiKey"}, "exchangedAuthCredential": "<redacted>"}}"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_credentialStateKeyInsideACredential_redactsItsBareValue() {
    val key = "adk_apiKey_39c5e4ced628d031_"
    val json = json("""{"authType": "apiKey", "apiKey": "s1", "$key": "tok", "note": "keep"}""")

    assertEquals(
      json("""{"authType": "apiKey", "$key": "<redacted>", "note": "keep"}"""),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_secretKeyInCredentialCallResponseThatIsNotACredential_dropsIt() {
    val json =
      json(
        """{"name": "adk_request_credential", "response": {"apiKey": "canary", "result": "r"}}"""
      )

    assertEquals(
      json("""{"name": "adk_request_credential", "response": {"result": "<redacted>"}}"""),
      json.withoutSecrets(),
    )
  }

  @Test
  fun withoutSecrets_arrayOfBarePrimitivesInCredentialCallResponse_redactsNonNullItems() {
    val json =
      json("""{"name": "adk_request_credential", "response": {"result": ["a", 1, true, null]}}""")

    assertEquals(
      json(
        """{"name": "adk_request_credential",
          "response": {"result": ["<redacted>", "<redacted>", "<redacted>", null]}}"""
      ),
      json.withoutSecrets(),
    )
  }

  @Test
  fun encodeForOutput_reifiedMapWithAnyValues_usesAdkJsonModuleAndRedacts() {
    val payload: Map<String, Any> =
      mapOf("credential" to mapOf("authType" to "apiKey", "apiKey" to "canary"))

    assertEquals(
      """{"credential":{"authType":"apiKey"}}""",
      CredentialRedaction.encodeForOutput(payload),
    )
  }

  @Test
  fun redactJson_plainCredentialBlankAndNonJson_redactsJsonAndPreservesOtherInput() {
    assertEquals(
      """{"credential":{"authType":"apiKey"}}""",
      CredentialRedaction.redactJson("""{"credential":{"authType":"apiKey","apiKey":"canary"}}"""),
    )
    assertEquals("", CredentialRedaction.redactJson(""))
    assertEquals("Internal Server Error", CredentialRedaction.redactJson("Internal Server Error"))
  }

  private fun json(text: String): JsonElement = Json.parseToJsonElement(text)
}
