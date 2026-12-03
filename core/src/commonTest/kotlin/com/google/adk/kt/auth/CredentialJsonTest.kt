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
import com.google.adk.kt.annotations.SecretAccess
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import org.junit.Test

@OptIn(ExperimentalAuthApi::class)
class CredentialJsonTest {

  @OptIn(SecretAccess::class)
  @Test
  fun encode_apiKeyCredential_roundTripsWithSecret() {
    val credential = AuthCredential.ApiKey(Secret(SECRET))

    val json = CredentialJson.encode(credential)

    assertTrue(SECRET in json)
    assertEquals(credential, CredentialJson.decode(json))
  }

  @OptIn(SecretAccess::class)
  @Test
  fun encode_httpBearerCredential_roundTripsWithToken() {
    val credential =
      AuthCredential.Http(
        scheme = "bearer",
        credentials = AuthCredential.Http.Credentials(token = Secret(SECRET)),
      )

    val json = CredentialJson.encode(credential)

    assertTrue(SECRET in json)
    assertEquals(credential, CredentialJson.decode(json))
  }

  @OptIn(SecretAccess::class)
  @Test
  fun encode_httpBasicCredential_roundTripsWithPassword() {
    val credential =
      AuthCredential.Http(
        scheme = "basic",
        credentials = AuthCredential.Http.Credentials(username = "user", password = Secret(SECRET)),
      )

    val json = CredentialJson.encode(credential)

    assertTrue(SECRET in json)
    assertEquals(credential, CredentialJson.decode(json))
  }

  @OptIn(SecretAccess::class)
  @Test
  fun encode_httpCredentialWithAdditionalHeaders_roundTripsWithHeaderSecrets() {
    val credential =
      AuthCredential.Http(
        scheme = "bearer",
        credentials = AuthCredential.Http.Credentials(token = Secret("bearer-token")),
        additionalHeaders = mapOf("X-Key" to Secret(SECRET)),
      )

    val json = CredentialJson.encode(credential)

    assertTrue("bearer-token" in json)
    assertTrue(SECRET in json)
    assertEquals(credential, CredentialJson.decode(json))
  }

  @OptIn(SecretAccess::class)
  @Test
  fun encode_oauth2Credential_roundTripsWithSecrets() {
    val credential =
      AuthCredential.OAuth2(
        clientId = "cid",
        clientSecret = Secret("oauth-client-secret"),
        authResponseUri = Secret("https://app.example.com/cb?code=123"),
        authCode = Secret("oauth-auth-code"),
        accessToken = Secret("oauth-access-token"),
        refreshToken = Secret("oauth-refresh-token"),
        idToken = Secret("oauth-id-token"),
        codeVerifier = Secret("oauth-code-verifier"),
        expiresAt = Instant.fromEpochSeconds(1_700_000_000L),
        expiresIn = 3600.seconds,
      )

    val json = CredentialJson.encode(credential)

    assertTrue("oauth-client-secret" in json)
    assertTrue("oauth-access-token" in json)
    assertTrue("oauth-refresh-token" in json)
    assertTrue("oauth-code-verifier" in json)
    assertEquals(credential, CredentialJson.decode(json))
  }

  @OptIn(SecretAccess::class)
  @Test
  fun encode_openIdConnectCredential_roundTripsWithSecrets() {
    val credential =
      AuthCredential.OAuth2(
        variant = AuthCredential.OAuth2.Variant.OPEN_ID_CONNECT,
        accessToken = Secret("oidc-access-token"),
        idToken = Secret("oidc-id-token"),
      )

    val json = CredentialJson.encode(credential)

    assertTrue("oidc-access-token" in json)
    assertTrue("oidc-id-token" in json)
    assertEquals(credential, CredentialJson.decode(json))
  }

  @OptIn(SecretAccess::class)
  @Test
  fun encode_serviceAccountCredential_roundTripsWithPrivateKey() {
    val credential =
      AuthCredential.ServiceAccount(
        serviceAccountCredential =
          AuthCredential.ServiceAccount.Credential(
            projectId = "project",
            privateKeyId = Secret("sa-key-id"),
            privateKey = Secret(SECRET),
            clientEmail = "sa@example.com",
            clientId = "client",
            authUri = "https://accounts.example.com/auth",
            tokenUri = "https://accounts.example.com/token",
            authProviderX509CertUrl = "https://accounts.example.com/certs",
            clientX509CertUrl = "https://accounts.example.com/sa",
            universeDomain = "example.com",
          )
      )

    val json = CredentialJson.encode(credential)

    assertTrue("sa-key-id" in json)
    assertTrue(SECRET in json)
    assertEquals(credential, CredentialJson.decode(json))
  }

  @OptIn(SecretAccess::class)
  @Test
  fun encode_applicationDefaultServiceAccount_roundTrips() {
    val credential = AuthCredential.ServiceAccount.applicationDefault()

    assertEquals(credential, CredentialJson.decode(CredentialJson.encode(credential)))
  }

  @Test
  fun decode_malformedJson_throwsWithoutQuotingIt() {
    val failure =
      assertFailsWith<IllegalArgumentException> {
        CredentialJson.decode("""{"authType": "apiKey", "apiKey": "$SECRET"} trailing""")
      }

    assertFalse(SECRET in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  @Test
  fun decode_unknownAuthType_throwsWithoutQuotingIt() {
    // The parser names an unknown enum value in its message.
    val failure =
      assertFailsWith<IllegalArgumentException> {
        CredentialJson.decode("""{"authType": "$SECRET"}""")
      }

    assertFalse(SECRET in failure.message.orEmpty())
    assertNull(failure.cause)
  }

  companion object {
    private const val SECRET = "sentinel-secret-value"
  }
}
