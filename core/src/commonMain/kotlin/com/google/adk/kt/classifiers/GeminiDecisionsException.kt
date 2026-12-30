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

package com.google.adk.kt.classifiers

import com.google.adk.kt.annotations.ExperimentalClassifierApi
import kotlin.jvm.JvmOverloads

/**
 * Thrown when a Gemini Decisions API request fails due to an HTTP error, transport or credential
 * failure, or a malformed or invalid response payload.
 *
 * @property statusCode HTTP status code for non-2xx responses, or `null` for transport, credential,
 *   or malformed-response failures.
 * @property errorCode Sanitized service error code when reported by an HTTP 400 error payload, or
 *   `null`.
 * @property requestId Sanitized request identifier from response headers when available, or `null`.
 * @param message Human-readable description of the failure without raw payloads or credentials.
 * @param cause Underlying failure when safe to expose, or `null`.
 */
@ExperimentalClassifierApi
class GeminiDecisionsException
@JvmOverloads
constructor(
  message: String,
  val statusCode: Int? = null,
  val errorCode: String? = null,
  val requestId: String? = null,
  cause: Throwable? = null,
) : RuntimeException(message, cause)
