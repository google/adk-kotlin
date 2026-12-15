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

// Pure-Kotlin URI parsing for FileUriPolicy, replacing java.net.URI so the policy can live in
// commonMain. It reproduces the component extraction and the character/escape rejection that
// java.net.URI performs and that FileUriPolicy relies on: scheme, raw authority, raw and decoded
// path, raw query/fragment, and whether the URI is opaque. A java.net.URI does not reach the model
// in commonMain, so these rejections are reimplemented here and pinned by a tokt differential test
// against the real java.net.URI. Keep in sync with the Java port (FileUriPolicy.java) and the Go
// port (server/fileuri/policy.go).

/**
 * The components of a URI that [FileUriPolicy] inspects, mirroring the `java.net.URI` accessors it
 * used in the Java port:
 * - [scheme] is non-null (a string with no valid scheme does not parse).
 * - [rawAuthority] / [rawPath] / [rawQuery] / [rawFragment] are the components as written
 *   (percent-escapes preserved), null when absent. An empty authority is null, as java.net.URI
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

// A scheme: a letter followed by letters, digits, "+", "-" or "." (case-insensitive here; the
// policy lowercases before comparing).
private val GENERIC_SCHEME = Regex("[a-zA-Z][a-zA-Z0-9+.\\-]*")

// ASCII characters java.net.URI rejects raw (unencoded) in each component. Brackets are legal in a
// query or fragment but not in a path or authority; "#" is additionally illegal in a fragment
// (a second "#"). Space is illegal everywhere raw. Controls and the C1/Unicode-separator sets are
// rejected separately, in every component, by [hasIllegalChar].
private val QUERY_ILLEGAL = setOf(' ', '"', '<', '>', '\\', '^', '`', '{', '|', '}')
private val FRAGMENT_ILLEGAL = QUERY_ILLEGAL + '#'
private val PATH_ILLEGAL = QUERY_ILLEGAL + '[' + ']'

// An authority with a bracket (an IPv6 literal) does not parse; the policy denies IP-literal hosts
// anyway, so the outcome is the same deny.
private val AUTHORITY_ILLEGAL = PATH_ILLEGAL

/**
 * Parses [raw] into [ParsedUri], or returns null when it has no scheme or is malformed in a way
 * `java.net.URI` would reject: a bad percent-escape, or a raw character it forbids in that
 * component (an ASCII control or DEL, a C1 control `U+0080`-`U+009F`, a Unicode space or line or
 * paragraph separator, or the component's own illegal ASCII punctuation). Callers may pre-encode
 * the illegal ASCII in the path, but the checks here stand on their own so the parser is sound.
 */
internal fun parseUri(raw: String): ParsedUri? {
  // Fragment: everything after the first '#'.
  var s = raw
  var rawFragment: String? = null
  val hash = s.indexOf('#')
  if (hash >= 0) {
    rawFragment = s.substring(hash + 1)
    s = s.substring(0, hash)
  }

  // Scheme: up to the first ':', which must come before any '/'.
  val colon = s.indexOf(':')
  val firstSlash = s.indexOf('/')
  if (colon <= 0 || (firstSlash in 0 until colon)) {
    return null
  }
  val scheme = s.substring(0, colon)
  if (!GENERIC_SCHEME.matches(scheme)) {
    return null
  }
  var rest = s.substring(colon + 1)

  // Opaque: an absolute URI whose scheme-specific part does not start with '/'. It is always denied
  // by the policy, but validate it as java.net.URI does (non-empty, valid escapes, and the same
  // illegal ASCII as a query) so the parser matches field for field.
  if (!rest.startsWith("/")) {
    if (rest.isEmpty() || !validEscapes(rest) || hasIllegalChar(rest, QUERY_ILLEGAL)) {
      return null
    }
    if (
      rawFragment != null &&
        (!validEscapes(rawFragment) || hasIllegalChar(rawFragment, FRAGMENT_ILLEGAL))
    ) {
      return null
    }
    return ParsedUri(scheme, null, null, null, null, rawFragment, isOpaque = true)
  }

  // Hierarchical. An authority follows "//", ending at the next '/' or '?' (or end). An empty
  // authority is null, as java.net.URI reports it, so `scheme:///path` is treated as hostless.
  var rawAuthority: String? = null
  if (rest.startsWith("//")) {
    val afterSlashes = rest.substring(2)
    val end = indexOfAny(afterSlashes, "/?")
    val authEnd = if (end < 0) afterSlashes.length else end
    val auth = afterSlashes.substring(0, authEnd)
    rawAuthority = if (auth.isEmpty()) null else auth
    rest = afterSlashes.substring(authEnd)
  }

  // Query: everything after the first '?'. The rest is the path (possibly empty).
  var rawQuery: String? = null
  var rawPath = rest
  val q = rest.indexOf('?')
  if (q >= 0) {
    rawQuery = rest.substring(q + 1)
    rawPath = rest.substring(0, q)
  }

  if (
    rawAuthority != null &&
      (!validEscapes(rawAuthority) || hasIllegalChar(rawAuthority, AUTHORITY_ILLEGAL))
  ) {
    return null
  }
  if (!validEscapes(rawPath) || hasIllegalChar(rawPath, PATH_ILLEGAL)) {
    return null
  }
  if (rawQuery != null && (!validEscapes(rawQuery) || hasIllegalChar(rawQuery, QUERY_ILLEGAL))) {
    return null
  }
  if (
    rawFragment != null &&
      (!validEscapes(rawFragment) || hasIllegalChar(rawFragment, FRAGMENT_ILLEGAL))
  ) {
    return null
  }

  val decodedPath = percentDecode(rawPath)
  return ParsedUri(
    scheme,
    rawAuthority,
    rawPath,
    decodedPath,
    rawQuery,
    rawFragment,
    isOpaque = false,
  )
}

/** Whether every '%' in [s] begins a valid two-hex-digit escape. */
private fun validEscapes(s: String): Boolean {
  var i = 0
  while (i < s.length) {
    if (s[i] == '%') {
      if (i + 2 >= s.length || hexValue(s[i + 1]) < 0 || hexValue(s[i + 2]) < 0) {
        return false
      }
      i += 3
    } else {
      i++
    }
  }
  return true
}

/**
 * Whether [s] holds a raw character java.net.URI rejects in a component: an ASCII control or DEL, a
 * C1 control (`U+0080`-`U+009F`), a Unicode space or line or paragraph separator (matching
 * `Character.isSpaceChar`), or one of the component's own [illegalAscii] punctuation characters.
 */
private fun hasIllegalChar(s: String, illegalAscii: Set<Char>): Boolean {
  for (c in s) {
    val code = c.code
    when {
      code < 0x20 || code == 0x7f -> return true // C0 controls and DEL
      code in 0x80..0x9f -> return true // C1 controls
      code < 0x80 -> if (c in illegalAscii) return true // other ASCII: per-component set
      isUnicodeSpaceOrSeparator(code) -> return true // Zs, Zl, Zp
    }
  }
  return false
}

/**
 * The non-ASCII code points `Character.isSpaceChar` reports true for (categories Zs, Zl, Zp); all
 * are in the BMP. java.net.URI rejects these raw in any component.
 */
private fun isUnicodeSpaceOrSeparator(code: Int): Boolean =
  code == 0x00A0 ||
    code == 0x1680 ||
    code in 0x2000..0x200A ||
    code == 0x2028 ||
    code == 0x2029 ||
    code == 0x202F ||
    code == 0x205F ||
    code == 0x3000

/**
 * Percent-decodes [s] as UTF-8, replacing malformed bytes with U+FFFD as `java.net.URI.getPath()`
 * does. Escapes are already validated by [validEscapes], so this does not fail.
 */
private fun percentDecode(s: String): String {
  val out = StringBuilder()
  val bytes = ArrayList<Byte>()

  fun flushBytes() {
    if (bytes.isNotEmpty()) {
      out.append(bytes.toByteArray().decodeToString())
      bytes.clear()
    }
  }

  var i = 0
  while (i < s.length) {
    val c = s[i]
    if (c == '%' && i + 2 < s.length) {
      val h = hexValue(s[i + 1])
      val l = hexValue(s[i + 2])
      if (h >= 0 && l >= 0) {
        bytes.add(((h shl 4) or l).toByte())
        i += 3
        continue
      }
    }
    flushBytes()
    out.append(c)
    i++
  }
  flushBytes()
  return out.toString()
}

private fun hexValue(c: Char): Int =
  when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
  }

private fun indexOfAny(s: String, chars: String): Int {
  for (i in s.indices) {
    if (chars.contains(s[i])) {
      return i
    }
  }
  return -1
}
