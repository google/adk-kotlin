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

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalFileUriPolicyApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import kotlin.jvm.JvmName
import kotlin.jvm.JvmStatic

// Keep the accept/deny behavior of this policy in sync with the ADK Java and ADK Go ports of
// FileUriPolicy. URI parsing is delegated to java.net.URI (see parseUri in UriParsing.kt), the
// same parser the Java port uses, so parsing matches the Java port directly.

/**
 * Decides which file URIs from a caller or a remote agent may reach the model.
 *
 * A model backend fetches a file URI with the agent's own credentials, so a URI chosen by a caller
 * or a remote agent can read anything the agent can. [denyAll] admits none but references to the
 * session's own artifacts.
 *
 * This is the ADK Kotlin counterpart of the ADK Java `FileUriPolicy`; its accept/deny behavior is
 * kept identical (see the cross-port sync note above). The public API is Java-callable via
 * [JvmStatic] factories and the fluent [Builder]. A policy is immutable and safe for concurrent
 * use.
 */
public class FileUriPolicy
private constructor(
  private val allowStandard: Boolean,
  private val allowedPrefixes: List<ParsedUri>,
  private val ownArtifactBuckets: Set<String>,
  private val trustedSchemes: Set<String>,
  private val predicate: ((FileUriContext) -> Boolean)?,
  onDisallowed: DisallowedAction,
  private val checkAllContent: Boolean,
  // Set by forSession: the session every file reference this policy sees arrived in.
  private val boundSession: FileUriContext?,
) {

  /**
   * Creates a policy admitting file URIs under [allowedPrefixes] (see [Builder.allowPrefix]), the
   * session's own artifacts in [ownArtifactBuckets] (see [Builder.allowOwnArtifacts]), and any URI
   * for which [predicate] returns true; a part it does not admit gets [onDisallowed]. To trust
   * whole URI schemes or check all request content, use the [Builder]; those options are
   * experimental.
   *
   * @throws IllegalArgumentException if a prefix is not an absolute URI with an authority, no query
   *   or fragment, and a path ending in '/', or a bucket is not a GCS bucket name
   */
  public constructor(
    allowedPrefixes: List<String> = emptyList(),
    ownArtifactBuckets: Set<String> = emptySet(),
    predicate: ((FileUriContext) -> Boolean)? = null,
    onDisallowed: DisallowedAction = DisallowedAction.PLACEHOLDER,
  ) : this(
    false,
    allowedPrefixes.map { validatedPrefix(it) },
    buildSet { for (bucket in ownArtifactBuckets) add(validatedBucket(bucket)) },
    emptySet(),
    predicate,
    onDisallowed,
    false,
    null,
  )

  /** What to do with a file part whose URI the policy does not admit. */
  public enum class DisallowedAction {
    /** Replace the part with a text note saying a file reference was not loaded. */
    PLACEHOLDER,
    /** Remove the part. */
    DROP,
    /**
     * Fail a caller's new message with [DisallowedFileUriException] before it is stored. Under
     * [Builder.checkAllContent], a disallowed URI elsewhere in a model request, such as one in the
     * session's history, becomes a placeholder instead, so it cannot fail every later model call.
     */
    REJECT,
  }

  /**
   * A file reference as seen by a policy predicate, with the ADK session it arrived in when the
   * caller knows it.
   */
  public class FileUriContext
  private constructor(
    public val uri: String,
    public val mimeType: String?,
    public val name: String?,
    public val appName: String?,
    public val userId: String?,
    public val sessionId: String?,
  ) {
    /** Returns a copy of this context that names the ADK session the file reference arrived in. */
    public fun withSession(appName: String, userId: String, sessionId: String): FileUriContext =
      FileUriContext(uri, mimeType, name, appName, userId, sessionId)

    public companion object {
      @JvmStatic
      public fun of(uri: String, mimeType: String?, name: String?): FileUriContext =
        FileUriContext(uri, mimeType, name, null, null, null)
    }
  }

  /**
   * Whether the file reference in [context] may be passed to the model.
   *
   * A Gemini Files API name such as `files/abc-123` has no scheme or authority, so only
   * [allowStandardUris] or a predicate can admit it.
   */
  public fun isAllowed(context: FileUriContext): Boolean {
    var ctx = context
    if (boundSession != null && ctx.sessionId == null) {
      ctx = ctx.withSession(boundSession.appName!!, boundSession.userId!!, boundSession.sessionId!!)
    }
    if (isOwnArtifactReference(ctx)) {
      return true
    }
    if (FILES_API_NAME.matches(ctx.uri)) {
      return allowStandard || (predicate != null && predicate.invoke(ctx))
    }
    if (trustedSchemes.isNotEmpty() && isTrustedSchemeUri(ctx.uri)) {
      return true
    }
    val uri = parseSafe(ctx.uri) ?: return false
    if (allowStandard) {
      return STANDARD_SCHEMES.contains(asciiLower(uri.scheme))
    }
    for (prefix in allowedPrefixes) {
      if (isUnder(uri, prefix)) {
        return true
      }
    }
    return isOwnArtifact(uri, ctx) || (predicate != null && predicate.invoke(ctx))
  }

  /** What happens to a file part whose URI this policy does not admit. */
  @get:JvmName("onDisallowed") public val onDisallowed: DisallowedAction = onDisallowed

  /**
   * Whether ADK also checks every model request, history included, or only a caller's new message;
   * see [Builder.checkAllContent].
   */
  @ExperimentalFileUriPolicyApi
  @get:JvmName("checksAllContent")
  public val checksAllContent: Boolean
    get() = checkAllContent

  /** Whether this policy admits a session's own artifacts; see [allowOwnArtifacts]. */
  @get:JvmName("allowsOwnArtifacts")
  public val allowsOwnArtifacts: Boolean
    get() = ownArtifactBuckets.isNotEmpty()

  /**
   * Returns this policy replacing each URI it does not admit with a placeholder, whatever its own
   * action. For use by ADK, which rejects only a caller's new message.
   */
  @FrameworkInternalApi
  public fun withPlaceholders(): FileUriPolicy =
    if (onDisallowed == DisallowedAction.PLACEHOLDER) this
    else
      FileUriPolicy(
        allowStandard,
        allowedPrefixes,
        ownArtifactBuckets,
        trustedSchemes,
        predicate,
        DisallowedAction.PLACEHOLDER,
        checkAllContent,
        boundSession,
      )

  /**
   * Returns this policy also admitting the session's own artifacts in [bucket]; see
   * [Builder.allowOwnArtifacts].
   */
  @ExperimentalFileUriPolicyApi
  public fun withOwnArtifacts(bucket: String): FileUriPolicy {
    require(GCS_BUCKET.matches(bucket)) {
      "Artifact bucket must be a GCS bucket name, without gs:// or a path"
    }
    if (ownArtifactBuckets.contains(bucket)) {
      return this
    }
    return FileUriPolicy(
      allowStandard,
      allowedPrefixes,
      ownArtifactBuckets + bucket,
      trustedSchemes,
      predicate,
      onDisallowed,
      checkAllContent,
      boundSession,
    )
  }

  /**
   * Returns this policy applied to file references that arrived in the given ADK session, for code
   * that takes a policy but not a session.
   */
  public fun forSession(appName: String, userId: String, sessionId: String): FileUriPolicy =
    FileUriPolicy(
      allowStandard,
      allowedPrefixes,
      ownArtifactBuckets,
      trustedSchemes,
      predicate,
      onDisallowed,
      checkAllContent,
      FileUriContext.of("", null, null).withSession(appName, userId, sessionId),
    )

  private fun isTrustedSchemeUri(raw: String): Boolean {
    val colon = raw.indexOf(':')
    if (colon <= 0 || !raw.startsWith("://", colon)) {
      return false
    }
    val uri = parseUri(encodeIllegalPathChars(raw)) ?: return false
    val scheme = uri.scheme
    if (
      uri.isOpaque ||
        !trustedSchemes.contains(asciiLower(scheme)) ||
        uri.rawQuery != null ||
        uri.rawFragment != null
    ) {
      return false
    }
    val authority = uri.rawAuthority
    val rawPath = uri.rawPath
    if (authority == null) {
      if (rawPath == null || !rawPath.startsWith("/") || rawPath.startsWith("//")) {
        return false
      }
    } else if (isDeniedAuthority(asciiLower(scheme), authority)) {
      return false
    }
    return !isDeniedPath(asciiLower(scheme), uri)
  }

  private fun isOwnArtifact(uri: ParsedUri, context: FileUriContext): Boolean {
    val appName = context.appName
    val authority = uri.rawAuthority
    if (
      appName.isNullOrEmpty() ||
        context.userId.isNullOrEmpty() ||
        context.sessionId.isNullOrEmpty() ||
        !asciiEqualsIgnoreCase(uri.scheme, "gs") ||
        authority == null ||
        !ownArtifactBuckets.contains(asciiLower(authority))
    ) {
      return false
    }
    val appPrefix = "/$appName/"
    val rawPath = uri.rawPath ?: return false
    if (appName.contains("%") || !rawPath.startsWith(appPrefix)) {
      return false
    }
    val segments = rawPath.substring(appPrefix.length).split('/')
    if (
      segments.size < 4 ||
        segments.last().isEmpty() ||
        segments.subList(0, 2).any { it.contains("%") } ||
        segments[0] != context.userId
    ) {
      return false
    }
    return segments[1] == context.sessionId ||
      (segments[1] == USER_NAMESPACE && segments[2].startsWith(USER_FILENAME_PREFIX))
  }

  /**
   * Fluent builder for [FileUriPolicy], provided primarily for Java callers. Any property left
   * unset falls back to the same default as the constructor.
   */
  @AdkJavaInteropApi
  public class Builder internal constructor() {
    private val allowedPrefixes = mutableListOf<ParsedUri>()
    private val ownArtifactBuckets = mutableSetOf<String>()
    private val trustedSchemes = mutableSetOf<String>()
    private var predicate: ((FileUriContext) -> Boolean)? = null
    private var onDisallowed: DisallowedAction = DisallowedAction.PLACEHOLDER
    private var checkAllContent: Boolean = false

    /**
     * Admits file URIs under [prefix], such as `gs://my-bucket/inbox/`. The prefix needs a scheme
     * and an authority and must end in `/`.
     */
    public fun allowPrefix(prefix: String): Builder {
      allowedPrefixes.add(validatedPrefix(prefix))
      return this
    }

    /**
     * Admits the artifacts that `GcsArtifactService` stored in [bucket] for the session the file
     * reference arrived in.
     */
    public fun allowOwnArtifacts(bucket: String): Builder {
      ownArtifactBuckets.add(validatedBucket(bucket))
      return this
    }

    /** Also admits file URIs for which [predicate] returns true. */
    public fun predicate(predicate: (FileUriContext) -> Boolean): Builder {
      this.predicate = predicate
      return this
    }

    /**
     * Admits every file URI with one of [schemes], such as `blobstore`, in the forms
     * `scheme://host/path` and `scheme:///path` (the second has no host, so no prefix or predicate
     * can admit it). URIs with a query or fragment, paths that climb out of their directory, and
     * hosts that are never safe stay denied. `file`, `data`, `javascript`, `ftp`, `jar`, `gs`,
     * `http`, `https` and ADK's own `artifact` cannot be trusted this way.
     *
     * The model fetches these URIs with the agent's credentials, so a caller who can choose one can
     * read anything the agent can under that scheme. Use this only for URIs the app produces
     * itself, when no caller or remote agent can put one in a message; otherwise attach the app's
     * files in a plugin, which ADK does not check by default.
     *
     * @throws IllegalArgumentException if a scheme is not a valid lowercase scheme name or is one
     *   that cannot be trusted this way
     */
    @ExperimentalFileUriPolicyApi
    public fun trustUriSchemes(vararg schemes: String): Builder {
      for (scheme in schemes) {
        require(
          SCHEME.matches(scheme) &&
            !DENIED_SCHEMES.contains(scheme) &&
            !STANDARD_SCHEMES.contains(scheme) &&
            scheme != ARTIFACT_SCHEME
        ) {
          "Trusted file URI scheme must be a lowercase scheme name other than file, data," +
            " javascript, ftp, jar, gs, http, https or artifact"
        }
      }
      trustedSchemes.addAll(schemes)
      return this
    }

    /** Sets what to do with a file part the policy does not admit; defaults to PLACEHOLDER. */
    public fun onDisallowed(onDisallowed: DisallowedAction): Builder {
      this.onDisallowed = onDisallowed
      return this
    }

    /** Also checks every model request, after the before-model callbacks. */
    @ExperimentalFileUriPolicyApi
    public fun checkAllContent(): Builder {
      this.checkAllContent = true
      return this
    }

    public fun build(): FileUriPolicy =
      FileUriPolicy(
        false,
        allowedPrefixes.toList(),
        ownArtifactBuckets.toSet(),
        trustedSchemes.toSet(),
        predicate,
        onDisallowed,
        checkAllContent,
        null,
      )
  }

  public companion object {
    // The schemes model backends fetch; allowStandardUris() admits no others.
    private val STANDARD_SCHEMES = setOf("gs", "http", "https")
    // Never fetched for a model, whichever policy is set.
    private val DENIED_SCHEMES = setOf("file", "data", "javascript", "ftp", "jar")
    // Loopback aliases, every name the GCE metadata server answers to, and the EC2 metadata names.
    private val DENIED_HOSTS =
      setOf(
        "localhost",
        "localhost.localdomain",
        "ip6-localhost",
        "ip6-loopback",
        "metadata",
        "metadata.goog",
        "metadata.google",
        "metadata.google.internal",
        "instance-data",
        "instance-data.ec2.internal",
      )
    private val DENIED_ENCODINGS = listOf("%2e", "%2f", "%5c")
    // An HTTP server reads an encoded "/" as part of a segment name (Firebase Storage links,
    // .../o/dir%2Ffile.png); dot segments are still checked once the path is decoded.
    private val DENIED_HTTP_ENCODINGS = listOf("%2e", "%5c")
    private val FILES_API_NAME = Regex("files/[a-z0-9-]{1,64}")
    private val GCS_BUCKET = Regex("[a-z0-9][a-z0-9._-]{1,220}[a-z0-9]")
    private val HOST_AND_PORT = Regex("([a-z0-9._-]+)(?::([0-9]{1,5}))?")
    // ASCII characters a URI rejects in a path, query or fragment. Non-ASCII is allowed there.
    private const val ILLEGAL_PATH_CHARS = " \"<>[]^`{|}"
    // A GCS object name is the whole string after the bucket, so "?" and "#" are part of it.
    private const val SEGMENT_SUFFIX_START = ";?#"
    private const val HEX = "0123456789ABCDEF"
    // GcsArtifactService keeps user-scoped artifacts under this name in place of a session id, and
    // gives their filenames this prefix.
    private const val USER_NAMESPACE = "user"
    private const val USER_FILENAME_PREFIX = "user:"

    private const val MAX_PLACEHOLDER_VALUE_LENGTH = 128
    private val LOGGED_URI_SCHEMES = listOf("gs", "https", "http", "file", "data", "ftp", "s3")

    // ADK's own artifact references, which only the session-scoped check may admit.
    private const val ARTIFACT_SCHEME = "artifact"
    // A scheme name: a letter, then letters, digits, "+", "-" or ".".
    private val SCHEME = Regex("[a-z][a-z0-9+.-]*")

    private val DENY_ALL =
      FileUriPolicy(
        false,
        emptyList(),
        emptySet(),
        emptySet(),
        null,
        DisallowedAction.PLACEHOLDER,
        false,
        null,
      )
    private val ALLOW_STANDARD =
      FileUriPolicy(
        true,
        emptyList(),
        emptySet(),
        emptySet(),
        null,
        DisallowedAction.PLACEHOLDER,
        false,
        null,
      )

    /**
     * The policy ADK applies when none is configured: [denyAll], which, like every policy, still
     * admits references to the session's own artifacts once bound to the session.
     */
    @JvmStatic public fun defaultPolicy(): FileUriPolicy = DENY_ALL

    /**
     * Admits no file URI but the session's own `artifact://` references, once bound to the session,
     * and replaces each other one with a placeholder.
     */
    @JvmStatic public fun denyAll(): FileUriPolicy = DENY_ALL

    /**
     * Admits `gs`, `http` and `https` URIs and Gemini Files API names, except those that are never
     * safe. Other schemes need a prefix or a predicate. Use only when every caller and remote agent
     * is trusted with the agent's access.
     */
    @JvmStatic public fun allowStandardUris(): FileUriPolicy = ALLOW_STANDARD

    /** Admits file URIs under any of [prefixes]; see [Builder.allowPrefix]. */
    @JvmStatic
    public fun allowPrefixes(vararg prefixes: String): FileUriPolicy =
      FileUriPolicy(allowedPrefixes = prefixes.toList())

    /**
     * Admits the artifacts that `GcsArtifactService` stored in [bucket] for the session the file
     * reference arrived in. See [Builder.allowOwnArtifacts].
     */
    @JvmStatic
    public fun allowOwnArtifacts(bucket: String): FileUriPolicy =
      FileUriPolicy(ownArtifactBuckets = setOf(bucket))

    /**
     * Returns a builder for a policy that admits nothing until prefixes or a predicate are added.
     */
    @AdkJavaInteropApi @JvmStatic public fun builder(): Builder = Builder()

    /**
     * Returns the placeholder text that stands for a file part a policy does not admit, given the
     * part's caller-chosen name and MIME type, kept on one line and inside their quotes. [name] and
     * [mimeType] are sanitized so they cannot break out of the surrounding brackets: brackets and
     * Unicode format characters (bidi overrides, zero-width, and supplementary-plane tag
     * characters) are dropped. [label] must be a trusted constant; it is interpolated without
     * sanitizing.
     */
    @FrameworkInternalApi
    @JvmStatic
    public fun placeholderText(label: String, name: String?, mimeType: String?): String =
      "[$label not loaded: name=\"${sanitizeForPlaceholder(name)}\", " +
        "mime=\"${sanitizeForPlaceholder(mimeType)}\"]"

    /** Names a URI's scheme for logs, without echoing caller-chosen text. For use by ADK. */
    @FrameworkInternalApi
    @JvmStatic
    public fun loggableScheme(uri: String?): String {
      if (uri == null) {
        return "none"
      }
      val lowerUri = asciiLower(uri)
      return LOGGED_URI_SCHEMES.firstOrNull { lowerUri.startsWith("$it:") } ?: "other"
    }

    private fun sanitizeForPlaceholder(value: String?): String {
      if (value == null) {
        return ""
      }
      val cleaned =
        buildString {
            // Iterate by code point so a supplementary-plane format character is seen whole, not as
            // two surrogate halves (each of category SURROGATE, not FORMAT).
            var i = 0
            while (i < value.length) {
              val c = value[i]
              if (c.isHighSurrogate()) {
                val low = if (i + 1 < value.length) value[i + 1] else '\u0000'
                if (low.isLowSurrogate()) {
                  val codePoint = 0x10000 + ((c.code - 0xD800) shl 10) + (low.code - 0xDC00)
                  // Keep a supplementary code point unless it is a format character (e.g. the Tags
                  // block, an invisible instruction-smuggling channel).
                  if (!isFormatCodePoint(codePoint)) {
                    append(c)
                    append(low)
                  }
                  i += 2
                } else {
                  // Lone high surrogate: drop it, so it cannot later stitch into a format
                  // character.
                  i += 1
                }
                continue
              }
              if (c.isLowSurrogate()) {
                // Lone low surrogate: drop it.
                i += 1
                continue
              }
              val replaced = if (isIsoControl(c) || c == '\u2028' || c == '\u2029') ' ' else c
              // Drop the quote and backslash (so the value stays inside its quotes), the brackets
              // (so it cannot break out of the "[... ]" wrapper), and Unicode format characters
              // (bidi overrides, zero-width, tags), which carry no legitimate name/MIME content.
              if (
                replaced != '"' &&
                  replaced != '\\' &&
                  replaced != '[' &&
                  replaced != ']' &&
                  !isFormatCodePoint(replaced.code)
              ) {
                append(replaced)
              }
              i += 1
            }
          }
          // Match java.lang.String.trim: strip only characters up to U+0020, not the wider set
          // Kotlin's no-arg trim() removes (Unicode whitespace such as U+00A0).
          .dropWhile { it <= ' ' }
          .dropLastWhile { it <= ' ' }
      // Cut at MAX_PLACEHOLDER_VALUE_LENGTH code points, so the cut never splits a surrogate pair.
      var codePoints = 0
      var index = 0
      while (index < cleaned.length && codePoints < MAX_PLACEHOLDER_VALUE_LENGTH) {
        val c = cleaned[index]
        index +=
          if (
            c.isHighSurrogate() && index + 1 < cleaned.length && cleaned[index + 1].isLowSurrogate()
          )
            2
          else 1
        codePoints++
      }
      return cleaned.substring(0, index)
    }

    private fun isUnder(uri: ParsedUri, prefix: ParsedUri): Boolean =
      asciiEqualsIgnoreCase(prefix.scheme, uri.scheme) &&
        asciiEqualsIgnoreCase(prefix.rawAuthority, uri.rawAuthority) &&
        (uri.rawPath ?: "").startsWith(prefix.rawPath ?: "")

    /**
     * Whether [context] is an ADK `artifact://` reference to an artifact of the session it arrived
     * in. A model cannot fetch such a reference, so every policy admits it once bound to the
     * session.
     */
    private fun isOwnArtifactReference(context: FileUriContext): Boolean {
      val appName = context.appName
      val userId = context.userId
      val sessionId = context.sessionId
      if (
        !isPlainSegment(appName) ||
          !isPlainSegment(userId) ||
          !isPlainSegment(sessionId) ||
          sessionId == USER_NAMESPACE
      ) {
        return false
      }
      val prefix = "artifact://apps/$appName/users/$userId/sessions/$sessionId/artifacts/"
      val uri = context.uri
      if (!uri.startsWith(prefix)) {
        return false
      }
      val rest = uri.substring(prefix.length)
      val versions = rest.lastIndexOf("/versions/")
      if (versions <= 0) {
        return false
      }
      val version = rest.substring(versions + "/versions/".length)
      if (version.isEmpty() || !version.all { it in '0'..'9' }) {
        return false
      }
      val filename = rest.substring(0, versions)
      if (filename.startsWith(USER_FILENAME_PREFIX)) {
        return false
      }
      return filename.split('/').all { isPlainSegment(it) }
    }

    private fun isPlainSegment(segment: String?): Boolean {
      if (segment.isNullOrEmpty() || segment == "." || segment == "..") {
        return false
      }
      return segment.none { c ->
        c == '/' ||
          c == '\\' ||
          c == '%' ||
          c == '?' ||
          c == '#' ||
          isIsoControl(c) ||
          c == '\u0085' ||
          c == '\u2028' ||
          c == '\u2029'
      }
    }

    /** Parses and validates a [Builder.allowPrefix]/constructor prefix, or throws if unusable. */
    private fun validatedPrefix(prefix: String): ParsedUri {
      val parsed = parseSafe(prefix)
      require(
        parsed != null &&
          parsed.rawQuery == null &&
          parsed.rawFragment == null &&
          (parsed.rawPath ?: "").endsWith("/")
      ) {
        "Allowed file URI prefix must be an absolute URI with an authority, no query or fragment," +
          " and a path ending in '/'"
      }
      return parsed
    }

    /** Validates an own-artifacts bucket name, or throws if it is not a GCS bucket name. */
    private fun validatedBucket(bucket: String): String {
      require(GCS_BUCKET.matches(bucket)) {
        "Artifact bucket must be a GCS bucket name, without gs:// or a path"
      }
      return bucket
    }

    /** Parses [raw], or returns null when it is malformed or never safe to fetch. */
    private fun parseSafe(raw: String?): ParsedUri? {
      if (raw == null) {
        return null
      }
      val uri = parseUri(encodeIllegalPathChars(raw)) ?: return null
      val scheme = uri.scheme
      val authority = uri.rawAuthority
      if (
        uri.isOpaque ||
          DENIED_SCHEMES.contains(asciiLower(scheme)) ||
          authority == null ||
          isDeniedAuthority(asciiLower(scheme), authority) ||
          isDeniedPath(asciiLower(scheme), uri)
      ) {
        return null
      }
      return uri
    }

    /**
     * Percent-encodes characters a URI rejects after the authority, such as the spaces in
     * `gs://bucket/my report.pdf`. For `gs://` it also encodes `?` and `#`, so the path checks see
     * the whole object name.
     */
    private fun encodeIllegalPathChars(raw: String): String {
      val isGcs = asciiLower(raw).startsWith("gs://")
      val toEncode = if (isGcs) ILLEGAL_PATH_CHARS + "?#" else ILLEGAL_PATH_CHARS
      val authorityStart = raw.indexOf("://") + 3
      val pathStart =
        if (isGcs) indexOfAny(raw, "/?#", authorityStart) else raw.indexOf('/', authorityStart)
      if (pathStart == -1) {
        return raw
      }
      val encoded = StringBuilder(raw.substring(0, pathStart))
      var i = pathStart
      while (i < raw.length) {
        val c = raw[i]
        val isEscape =
          c == '%' && i + 2 < raw.length && isHexDigit(raw[i + 1]) && isHexDigit(raw[i + 2])
        if (toEncode.contains(c) || (c == '%' && !isEscape)) {
          val code = c.code
          encoded.append('%').append(HEX[code shr 4]).append(HEX[code and 0xf])
        } else {
          encoded.append(c)
        }
        i++
      }
      return encoded.toString()
    }

    private fun isDeniedAuthority(scheme: String, authority: String): Boolean {
      var host = asciiLower(authority)
      if (scheme == "gs") {
        // A bucket name, not a network host; it may be all digits.
        return !GCS_BUCKET.matches(host)
      }
      val match = HOST_AND_PORT.matchEntire(host) ?: return true
      // Reject an out-of-range port (`:0`, `:65536`–`:99999`); a valid port is 1-65535. 6+ digit
      // ports are already rejected above because the regex caps the port at five digits.
      val port = match.groupValues[2]
      if (port.isNotEmpty()) {
        val p = port.toIntOrNull()
        if (p == null || p !in 1..65535) {
          return true
        }
      }
      host = match.groupValues[1].trimEnd('.')
      if (host.isEmpty() || DENIED_HOSTS.contains(host) || host.endsWith(".localhost")) {
        return true
      }
      val lastLabel = host.substring(host.lastIndexOf('.') + 1)
      return lastLabel.all { it in '0'..'9' } || lastLabel.startsWith("0x")
    }

    private fun isDeniedPath(scheme: String, uri: ParsedUri): Boolean {
      val rawPath = uri.rawPath ?: return true
      val lowerRawPath = asciiLower(rawPath)
      val deniedRawEncodings =
        if (scheme == "http" || scheme == "https") DENIED_HTTP_ENCODINGS else DENIED_ENCODINGS
      if (deniedRawEncodings.any { lowerRawPath.contains(it) }) {
        return true
      }
      val path = uri.path ?: return true
      if (path.contains('\\') || path.any { it.code < 0x20 || it.code == 0x7f }) {
        return true
      }
      val lowerPath = asciiLower(path)
      if (DENIED_ENCODINGS.any { lowerPath.contains(it) }) {
        return true
      }
      for (segment in path.split('/')) {
        val end = indexOfAny(segment, SEGMENT_SUFFIX_START, 0)
        val name = if (end >= 0) segment.substring(0, end) else segment
        if (name == "." || name == "..") {
          return true
        }
      }
      return false
    }

    // --- Pure-Kotlin helpers replacing Guava and java.lang.Character ---

    /** ASCII-only lowercasing, matching Guava `Ascii.toLowerCase` (never folds non-ASCII). */
    private fun asciiLower(s: String): String =
      buildString(s.length) {
        for (c in s) {
          append(if (c in 'A'..'Z') c + 32 else c)
        }
      }

    private fun asciiEqualsIgnoreCase(a: String?, b: String?): Boolean =
      if (a == null || b == null) a == b else asciiLower(a) == asciiLower(b)

    private fun isHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    /** Matches `java.lang.Character.isISOControl`: C0 (0x00-0x1F) and C1 (0x7F-0x9F) controls. */
    private fun isIsoControl(c: Char): Boolean = c.code <= 0x1f || (c.code in 0x7f..0x9f)

    private fun indexOfAny(s: String, chars: String, from: Int): Int {
      for (i in from until s.length) {
        if (chars.contains(s[i])) {
          return i
        }
      }
      return -1
    }
  }
}
