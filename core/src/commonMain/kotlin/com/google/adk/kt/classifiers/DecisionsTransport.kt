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

@file:OptIn(ExperimentalClassifierApi::class, FrameworkInternalApi::class)

package com.google.adk.kt.classifiers

import com.google.adk.kt.annotations.ExperimentalClassifierApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.models.GoogleCredentials
import com.google.adk.kt.models.TrackingHeaders
import com.google.adk.kt.models.parseUri
import kotlin.time.Duration

internal const val GEMINI_DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
internal const val GEMINI_DEFAULT_API_VERSION = "v1beta"
internal const val VERTEX_DEFAULT_API_VERSION = "v1beta1"
internal const val VERTEX_DEFAULT_LOCATION = "global"
internal const val VERTEX_CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform"

private val PROJECT_PATTERN = Regex("^[A-Za-z0-9._:-]+$")
private val LOCATION_PATTERN = Regex("^[A-Za-z0-9_-]+$")
private val API_VERSION_PATTERN = Regex("^[A-Za-z0-9_-]+$")
private val DNS_HOST_PATTERN = Regex("^[A-Za-z0-9.-]+$")
private val GOOGLE_API_HOST_PATTERN = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)*\\.googleapis\\.com$")

private val PROTECTED_HEADERS =
  setOf(
    "host",
    "content-length",
    "transfer-encoding",
    "content-type",
    "accept",
    "authorization",
    "x-goog-api-key",
    "x-goog-user-project",
  )

/** Raw HTTP response returned by [DecisionsTransport]. */
internal data class DecisionsHttpResponse(
  val statusCode: Int,
  val body: String,
  val headers: Map<String, String> = emptyMap(),
)

/** Abstraction over platform HTTPS POST execution for Gemini Decisions API v2. */
internal fun interface DecisionsTransport {
  suspend fun post(
    url: String,
    headers: Map<String, String>,
    body: String,
    timeout: Duration?,
  ): DecisionsHttpResponse
}

/** Access token and optional project metadata acquired from Vertex AI credentials. */
internal data class VertexAuthToken(
  val accessToken: String,
  val quotaProjectId: String? = null,
  val projectId: String? = null,
)

/** Abstraction over platform credential resolution and OAuth token refresh for Vertex AI. */
internal fun interface VertexAuthProvider {
  suspend fun acquireToken(credentials: GoogleCredentials?): VertexAuthToken
}

/** Returns the default platform [DecisionsTransport]. */
internal expect fun defaultDecisionsTransport(): DecisionsTransport

/** Returns the default platform [VertexAuthProvider]. */
internal expect fun defaultVertexAuthProvider(): VertexAuthProvider

internal fun validateProject(project: String): String {
  require(project != "." && project != ".." && PROJECT_PATTERN.matches(project)) {
    "Invalid Google Cloud project identifier."
  }
  return project
}

internal fun validateLocation(location: String): String {
  require(LOCATION_PATTERN.matches(location)) { "Invalid Google Cloud location identifier." }
  return location
}

internal fun validateApiVersion(apiVersion: String): String {
  require(API_VERSION_PATTERN.matches(apiVersion)) { "Invalid API version identifier." }
  return apiVersion
}

internal fun validateAndNormalizeBaseUrl(rawBaseUrl: String): String {
  require('?' !in rawBaseUrl && '#' !in rawBaseUrl) {
    "Base URL must not contain a query string or fragment."
  }
  val uri = parseUri(rawBaseUrl)
  require(uri != null && !uri.isOpaque) { "Base URL must be a valid hierarchical URI." }
  require(uri.scheme.lowercase() in setOf("http", "https")) {
    "Base URL scheme must be http or https."
  }
  require(uri.rawQuery == null && uri.rawFragment == null) {
    "Base URL must not contain a query string or fragment."
  }
  val (host, portStr) = parseAuthority(uri.rawAuthority)
  if (portStr != null) {
    val port = parsePort(portStr)
    require(port in 1..65535) { "Base URL port must be in 1..65535." }
  }
  validateDnsHost(host)
  return rawBaseUrl.trimEnd('/')
}

internal fun isGoogleApiBaseUrl(baseUrl: String): Boolean {
  val uri = parseUri(baseUrl) ?: return false
  if (uri.isOpaque || !uri.scheme.equals("https", ignoreCase = true)) return false
  if (!uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return false
  if (uri.rawQuery != null || uri.rawFragment != null) return false
  val (host, portStr) = parseAuthorityOrNull(uri.rawAuthority) ?: return false
  if (portStr != null && parsePortOrNull(portStr) != 443) return false
  val lowerHost = host.lowercase()
  if (!isValidDnsHost(lowerHost)) return false
  return lowerHost.length > ".googleapis.com".length && GOOGLE_API_HOST_PATTERN.matches(lowerHost)
}

internal fun isValidHeaderValue(value: String): Boolean =
  value.none { (it < ' ' && it != '\t') || it.code == 0x7F }

internal fun validateHeaders(headers: Map<String, String>) {
  for ((name, value) in headers) {
    require(name.isNotBlank()) { "HTTP header name must not be blank." }
    require(name.all { it.code in 0x21..0x7E && it != ':' }) {
      "HTTP header name contains illegal characters."
    }
    require(isValidHeaderValue(value)) {
      "HTTP header value contains illegal control characters."
    }
  }
}

internal fun defaultVertexBaseUrl(location: String): String =
  when (location) {
    "global" -> "https://aiplatform.googleapis.com"
    "us",
    "eu" -> "https://aiplatform.$location.rep.googleapis.com"
    else -> "https://$location-aiplatform.googleapis.com"
  }

internal fun buildDecisionsHeaders(
  callerHeaders: Map<String, String>?,
  authHeaders: Map<String, String>,
  baseUrl: String,
  env: (String) -> String?,
): Map<String, String> {
  val deduplicated = LinkedHashMap<String, Pair<String, String>>()
  if (callerHeaders != null) {
    for ((name, value) in callerHeaders) {
      val lower = name.lowercase()
      if (lower in PROTECTED_HEADERS) continue
      deduplicated[lower] = name to value
    }
  }
  val mergedCaller = buildMap {
    for ((_, entry) in deduplicated) {
      put(entry.first, entry.second)
    }
  }
  val withTracking =
    if (isGoogleApiBaseUrl(baseUrl)) {
      TrackingHeaders.mergeInto(mergedCaller, env, includeRuntimeTag = true)
    } else {
      mergedCaller
    }
  return buildMap {
    putAll(withTracking)
    put("Content-Type", "application/json")
    put("Accept", "application/json")
    putAll(authHeaders)
  }
}

private fun parseAuthority(rawAuthority: String?): Pair<String, String?> =
  parseAuthorityOrNull(rawAuthority)
    ?: throw IllegalArgumentException("Base URL must specify a valid host authority.")

private fun parseAuthorityOrNull(rawAuthority: String?): Pair<String, String?>? {
  if (rawAuthority.isNullOrEmpty()) return null
  if (
    rawAuthority.any {
      it == '@' || it == '\\' || it == '[' || it == ']' || it <= ' ' || it.code == 0x7F
    }
  ) {
    return null
  }
  val colonIndex = rawAuthority.indexOf(':')
  if (colonIndex < 0) return rawAuthority to null
  if (rawAuthority.indexOf(':', colonIndex + 1) >= 0) return null
  val host = rawAuthority.substring(0, colonIndex)
  val portStr = rawAuthority.substring(colonIndex + 1)
  if (host.isEmpty()) return null
  return host to portStr
}

private fun parsePort(portStr: String): Int =
  parsePortOrNull(portStr) ?: throw IllegalArgumentException("Base URL port must be numeric.")

private fun parsePortOrNull(portStr: String): Int? {
  if (portStr.length !in 1..5 || portStr.any { it !in '0'..'9' }) return null
  return portStr.toIntOrNull()?.takeIf { it in 1..65535 }
}

private fun validateDnsHost(host: String) {
  require(isValidDnsHost(host)) { "Base URL must contain a valid ASCII DNS host." }
}

private fun isValidDnsHost(host: String): Boolean =
  host.isNotEmpty() &&
    !host.startsWith('.') &&
    !host.endsWith('.') &&
    ".." !in host &&
    DNS_HOST_PATTERN.matches(host)
