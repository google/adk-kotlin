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
import kotlin.jvm.JvmStatic

/**
 * Converts credentials to and from JSON with all their secrets in clear, OAuth2 `clientSecret`
 * included, for a [CredentialService] that stores them as text rather than in memory like
 * [InMemoryCredentialService]. Encrypt the output at rest or keep it in a protected store, and
 * never send it to a client, log or trace.
 */
@ExperimentalAuthApi
object CredentialJson {

  /** Returns [credential] as JSON, with its secrets. Expiry times drop any fraction of a second. */
  @SecretAccess
  @JvmStatic
  fun encode(credential: AuthCredential): String = encodeToSecretJson {
    adkSecretRevealingJson.encodeToString(AuthCredentialSerializer, credential)
  }

  /**
   * Returns the credential in [json], as [encode] writes it.
   *
   * @throws IllegalArgumentException if [json] doesn't hold a credential. The message quotes none
   *   of it.
   */
  @JvmStatic
  fun decode(json: String): AuthCredential = decodeFromSecretJson(AuthCredentialSerializer, json)
}
