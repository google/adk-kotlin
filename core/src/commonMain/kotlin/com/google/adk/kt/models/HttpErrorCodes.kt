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

package com.google.adk.kt.models

import com.google.genai.kotlin.GenAiApiException

/**
 * HTTP statuses after which the same request may succeed if sent again: the GenAI SDK's default
 * retry codes, including the non-standard 529 (overloaded).
 */
private val TRANSIENT_HTTP_STATUSES = setOf(408, 429, 500, 502, 503, 504, 529)

/** Whether this HTTP status means the same request may succeed if sent again. */
internal fun Int.isTransientHttpErrorCode(): Boolean = this in TRANSIENT_HTTP_STATUSES

/**
 * Whether a failed request may succeed if sent again: an API error with a transient HTTP status, or
 * an I/O exception.
 */
internal fun Throwable.isTransientHttpFailure(): Boolean =
  (this is GenAiApiException && code.isTransientHttpErrorCode()) || isIoException()
