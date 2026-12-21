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

package com.google.adk.kt.annotations

/**
 * Marks the experimental parts of `FileUriPolicy` that may change without notice: trusting whole
 * URI schemes, checking all request content, admitting a session's own artifacts, and reading those
 * options back. Opt in with `@OptIn(ExperimentalFileUriPolicyApi::class)`. These mirror the ADK
 * Java `FileUriPolicy` members marked `@Experimental`.
 */
@MustBeDocumented
@RequiresOptIn(
  message = "This part of FileUriPolicy is experimental and may change without notice.",
  level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(
  AnnotationTarget.CLASS,
  AnnotationTarget.FUNCTION,
  AnnotationTarget.PROPERTY,
  AnnotationTarget.CONSTRUCTOR,
  AnnotationTarget.TYPEALIAS,
)
annotation class ExperimentalFileUriPolicyApi
