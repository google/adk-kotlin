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

import java.net.URI
import java.net.URISyntaxException

/**
 * Delegates to `java.net.URI`, the parser the ADK Java port uses, so [FileUriPolicy]'s accept/deny
 * behavior matches the Java port. Returns null when [raw] has no scheme or `java.net.URI` rejects
 * it as malformed.
 */
internal actual fun parseUri(raw: String): ParsedUri? {
  val uri =
    try {
      URI(raw)
    } catch (_: URISyntaxException) {
      return null
    }
  val scheme = uri.scheme ?: return null
  return ParsedUri(
    scheme = scheme,
    rawAuthority = uri.rawAuthority,
    rawPath = uri.rawPath,
    path = uri.path,
    rawQuery = uri.rawQuery,
    rawFragment = uri.rawFragment,
    isOpaque = uri.isOpaque,
  )
}
