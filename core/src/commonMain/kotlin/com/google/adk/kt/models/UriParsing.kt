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

// URI parsing for FileUriPolicy. The policy lives in commonMain (it is a field on the Runner and
// InvocationContext and is enforced in the request flow), but the one platform primitive it needs
// is URI component extraction, provided per platform by [parseUri]. On JVM and Android the actual
// delegates to java.net.URI, the same parser the ADK Java port uses, so the policy's accept/deny
// behavior matches Java by construction. Keep the policy's accept/deny logic in sync with the Java
// port (FileUriPolicy.java) and the Go port (server/fileuri/policy.go).

/**
 * The components of a URI that [FileUriPolicy] inspects, mirroring the `java.net.URI` accessors the
 * Java port uses:
 * - [scheme] is non-null (a string with no valid scheme does not parse).
 * - [rawAuthority] / [rawPath] / [rawQuery] / [rawFragment] are the components as written
 *   (percent-escapes preserved), null when absent. An empty authority is null, as `java.net.URI`
 *   reports it.
 * - [path] is [rawPath] percent-decoded as UTF-8 (malformed bytes become U+FFFD, as
 *   `java.net.URI.getPath()` does), or null only when [rawPath] is null.
 * - [isOpaque] is true for an absolute URI whose scheme-specific part does not start with `/` (such
 *   as `mailto:x` or `data:x`); such a URI has no authority or path.
 */
internal class ParsedUri(
  val scheme: String,
  val rawAuthority: String?,
  val rawPath: String?,
  val path: String?,
  val rawQuery: String?,
  val rawFragment: String?,
  val isOpaque: Boolean,
)

/**
 * Parses [raw] into [ParsedUri], or returns null when it has no scheme or is malformed in a way the
 * platform URI parser (`java.net.URI`) rejects: a bad percent-escape, or a raw character it forbids
 * in that component. [FileUriPolicy] pre-encodes the illegal ASCII it allows in a path before
 * calling this.
 */
internal expect fun parseUri(raw: String): ParsedUri?
