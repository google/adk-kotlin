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

import com.google.adk.kt.models.FileUriPolicy.DisallowedAction
import com.google.adk.kt.models.FileUriPolicy.FileUriContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Ported from the ADK Java `FileUriPolicyTest`, case for case, so the two ports accept and reject
 * the same URIs. The two Java cases that pass a `null` scheme/prefix are dropped: Kotlin's non-null
 * parameter types make those uncompilable (and so unreachable) here.
 */
class FileUriPolicyTest {

  private fun context(uri: String): FileUriContext = FileUriContext.of(uri, null, null)

  private fun sessionContext(uri: String): FileUriContext =
    context(uri).withSession("app", "u1", "s1")

  private fun allowed(policy: FileUriPolicy, uri: String): Boolean =
    policy.isAllowed(FileUriContext.of(uri, null, null))

  @Test
  fun ownArtifactReference_admitsOnlyPlainReferencesToTheBoundSession() {
    val policy = FileUriPolicy.denyAll().forSession("app", "u1", "s1")
    val prefix = "artifact://apps/app/users/u1/sessions/s1/artifacts/"

    assertTrue(policy.isAllowed(context(prefix + "report.pdf/versions/0")))
    assertTrue(policy.isAllowed(context(prefix + "dir/report.pdf/versions/12")))
    for (filename in
      listOf(
        "../secret",
        "a/../secret",
        "a\u2028/../secret",
        "a\u2029/../secret",
        "a\u0085/../secret",
        "..\\other\\secret",
        "/etc/passwd",
        "./x",
        "a//b",
        "a%2F..%2Fsecret",
        "a?b",
        "a#b",
        "a\tb",
        "user:secret.pdf",
        "",
      )) {
      assertFalse(policy.isAllowed(context(prefix + filename + "/versions/0")), filename)
    }
    assertFalse(policy.isAllowed(context(prefix + "report.pdf/versions/x")))
    assertFalse(policy.isAllowed(context(prefix + "report.pdf")))
    assertFalse(
      policy.isAllowed(context("artifact://apps/app/users/u1/sessions/s2/artifacts/a/versions/0"))
    )
    assertFalse(policy.isAllowed(context("artifact://apps/app/users/u1/artifacts/a/versions/0")))
    assertFalse(FileUriPolicy.denyAll().isAllowed(context(prefix + "report.pdf/versions/0")))
  }

  @Test
  fun ownArtifactReference_unsafeSessionIdsAdmitNothing() {
    for (sessionId in listOf("..", ".", "s%2F1", "s\\1", "s?1", "user")) {
      val policy = FileUriPolicy.denyAll().forSession("app", "u1", sessionId)
      assertFalse(
        policy.isAllowed(
          context("artifact://apps/app/users/u1/sessions/$sessionId/artifacts/a/versions/0")
        ),
        sessionId,
      )
    }
  }

  @Test
  fun withOwnArtifacts_keepsTheRestOfThePolicy() {
    val policy =
      FileUriPolicy.builder()
        .allowPrefix("gs://shared/inbox/")
        .predicate { it.uri.endsWith(".ok") }
        .onDisallowed(DisallowedAction.REJECT)
        .checkAllContent()
        .build()

    val withArtifacts = policy.withOwnArtifacts("artifacts").forSession("app", "user", "session")

    assertEquals(DisallowedAction.REJECT, withArtifacts.onDisallowed())
    assertTrue(withArtifacts.checksAllContent())
    assertTrue(withArtifacts.isAllowed(FileUriContext.of("gs://shared/inbox/a.pdf", null, null)))
    assertTrue(withArtifacts.isAllowed(FileUriContext.of("gs://elsewhere/b.ok", null, null)))
    assertTrue(
      withArtifacts.isAllowed(
        FileUriContext.of("gs://artifacts/app/user/session/report.pdf/0", null, null)
      )
    )
    assertFalse(withArtifacts.isAllowed(FileUriContext.of("gs://elsewhere/c.pdf", null, null)))
  }

  @Test
  fun withPlaceholders_keepsTheRestOfThePolicy() {
    val policy =
      FileUriPolicy.builder()
        .allowPrefix("gs://shared/inbox/")
        .allowOwnArtifacts("artifacts")
        .predicate { it.uri.endsWith(".ok") }
        .onDisallowed(DisallowedAction.REJECT)
        .checkAllContent()
        .build()

    val placeholder = policy.forSession("app", "user", "session").withPlaceholders()

    assertEquals(DisallowedAction.PLACEHOLDER, placeholder.onDisallowed())
    assertTrue(placeholder.checksAllContent())
    assertTrue(placeholder.isAllowed(FileUriContext.of("gs://shared/inbox/a.pdf", null, null)))
    assertTrue(placeholder.isAllowed(FileUriContext.of("gs://elsewhere/b.ok", null, null)))
    assertTrue(
      placeholder.isAllowed(
        FileUriContext.of("gs://artifacts/app/user/session/report.pdf/0", null, null)
      )
    )
    assertFalse(placeholder.isAllowed(FileUriContext.of("gs://elsewhere/c.pdf", null, null)))
  }

  @Test
  fun denyAll_deniesEveryUri() {
    val policy = FileUriPolicy.denyAll()

    assertFalse(policy.isAllowed(context("gs://bucket/f")))
    assertFalse(policy.isAllowed(context("https://example.com/f.png")))
    assertEquals(DisallowedAction.PLACEHOLDER, policy.onDisallowed())
  }

  @Test
  fun defaultPolicy_deniesEveryUri() {
    assertSame(FileUriPolicy.denyAll(), FileUriPolicy.defaultPolicy())
  }

  @Test
  fun trustUriSchemes_admitsHostlessAndHostedUrisOfThatScheme() {
    val policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build()

    assertTrue(allowed(policy, "blobstore:///blobstore/prod/support/upload/abc123"))
    assertTrue(allowed(policy, "blobstore://blob-123"))
    assertTrue(allowed(policy, "BLOBSTORE:///blobstore/prod/abc"))
  }

  @Test
  fun trustUriSchemes_admitsBlobstoreNamesAsAppsMintThem() {
    val policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build()

    for (uri in
      listOf(
        "blobstore:///blobstore/global/support-guidance/upload/prod/0b7e4c1a-1f2e-4d3c-9a8b-7c6d5e4f3a2b",
        "blobstore:///support-guidance/clone/prod/global::0b7e4c1a-1f2e-4d3c",
        "blobstore:///blobstore/prod:support-attachments/0b7e4c1a",
      )) {
      assertTrue(allowed(policy, uri), uri)
    }
  }

  @Test
  fun trustUriSchemes_keepsOtherSchemesDenied() {
    val policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build()

    assertFalse(allowed(policy, "gs://victim-bucket/salaries.csv"))
    assertFalse(allowed(policy, "other:///blobstore/prod/abc"))
    assertFalse(allowed(policy, "files/abc-123"))
  }

  @Test
  fun trustUriSchemes_stillDeniesNeverSafeHostsAndTraversal() {
    val policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build()

    assertFalse(allowed(policy, "blobstore:///blobstore/prod/../../etc/passwd"))
    assertFalse(allowed(policy, "blobstore:///blobstore/%2e%2e/secret"))
    assertFalse(allowed(policy, "blobstore://localhost/abc"))
    assertFalse(allowed(policy, "blobstore://169.254.169.254/abc"))
    assertFalse(allowed(policy, "blobstore:abc"))
  }

  @Test
  fun trustUriSchemes_deniesQueryFragmentAndHostSmuggling() {
    val policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build()

    for (uri in
      listOf(
        "blobstore:///prod/?/../../etc/passwd",
        "blobstore:///prod/a#/../../etc/passwd",
        "blobstore:///prod/?%2e%2e/secret",
        "blobstore://?x=../../etc/passwd",
        "blobstore://#../../etc/passwd",
        "blobstore:////localhost/etc/passwd",
        "blobstore:////169.254.169.254/computeMetadata/v1/",
        "blobstore:/prod/abc",
        "blobstore://u:p@localhost/abc",
        "blobstore://[::1]/abc",
        "blobstore:///prod/%252e%252e/secret",
        "blobstore:///prod/..;x/secret",
      )) {
      assertFalse(allowed(policy, uri), uri)
    }
  }

  @Test
  fun trustUriSchemes_doesNotWidenTheSessionScopedArtifactCheck() {
    val policy =
      FileUriPolicy.builder().trustUriSchemes("blobstore").build().forSession("app", "u", "s")

    assertFalse(
      allowed(policy, "artifact://apps/app/users/other/sessions/s2/artifacts/secret.pdf/versions/0")
    )
  }

  @Test
  fun trustUriSchemes_rejectsSchemesThatCannotBeTrusted() {
    val builder = FileUriPolicy.builder()

    for (scheme in
      listOf(
        "file",
        "data",
        "javascript",
        "ftp",
        "jar",
        "gs",
        "https",
        "http",
        "artifact",
        "Blobstore",
        "",
        "1x",
      )) {
      assertFailsWith<IllegalArgumentException> { builder.trustUriSchemes(scheme) }
    }
    assertFailsWith<IllegalArgumentException> { builder.trustUriSchemes("blobstore", "file") }
    assertFalse(allowed(builder.build(), "blobstore:///prod/abc"))
  }

  @Test
  fun trustUriSchemes_survivesPolicyCopies() {
    val policy =
      FileUriPolicy.builder()
        .trustUriSchemes("blobstore")
        .onDisallowed(DisallowedAction.REJECT)
        .build()
        .withPlaceholders()
        .withOwnArtifacts("artifacts")
        .forSession("app", "user", "session")

    assertTrue(allowed(policy, "blobstore:///blobstore/prod/abc"))
  }

  @Test
  fun allowStandardUris_deniesOtherSchemes() {
    val policy = FileUriPolicy.allowStandardUris()

    for (uri in
      listOf(
        "ftps://h.example.com/x",
        "sftp://h.example.com/x",
        "gopher://h.example.com/x",
        "dict://h.example.com:2628/x",
        "ldap://h.example.com/x",
        "smb://h.example.com/x",
        "blobstore://test/file.pdf",
      )) {
      assertFalse(policy.isAllowed(context(uri)), uri)
    }
    assertTrue(policy.isAllowed(context("HTTP://example.com/f")))
  }

  @Test
  fun predicateOrPrefix_canAdmitOtherSchemes() {
    assertTrue(
      FileUriPolicy.builder()
        .predicate { it.uri.startsWith("blobstore://") }
        .build()
        .isAllowed(context("blobstore://test/file.pdf"))
    )
    assertTrue(
      FileUriPolicy.allowPrefixes("blobstore://test/")
        .isAllowed(context("blobstore://test/file.pdf"))
    )
  }

  @Test
  fun allowStandardUris_admitsOrdinaryUris() {
    val policy = FileUriPolicy.allowStandardUris()

    assertTrue(policy.isAllowed(context("gs://bucket/path/f.pdf")))
    assertTrue(policy.isAllowed(context("https://example.com/f.png?x=1")))
    assertTrue(policy.isAllowed(context("https://example.com:8443/f.png")))
    assertTrue(policy.isAllowed(context("gs://123456/f.pdf")))
    assertTrue(policy.isAllowed(context("gs://0xbucket/f.pdf")))
    assertTrue(policy.isAllowed(context("gs://my_bucket.example.com/f.pdf")))
  }

  @Test
  fun unencodedArtifactNames_areJudgedLikeEncodedOnes() {
    val prefixes = FileUriPolicy.allowPrefixes("gs://artifacts/app/user/")
    val spaces = context("gs://artifacts/app/user/session/my report.pdf/0")
    val percentAndBrackets = context("gs://artifacts/app/user/session/100% done [v2].txt/1")
    val nonAsciiAndBraces = context("gs://artifacts/app/user/session/caf\u00e9 {d}.md/0")

    assertTrue(FileUriPolicy.allowStandardUris().isAllowed(spaces))
    assertTrue(FileUriPolicy.allowStandardUris().isAllowed(percentAndBrackets))
    assertTrue(FileUriPolicy.allowStandardUris().isAllowed(nonAsciiAndBraces))
    assertTrue(prefixes.isAllowed(spaces))
    assertTrue(prefixes.isAllowed(percentAndBrackets))
    assertTrue(prefixes.isAllowed(nonAsciiAndBraces))
    assertFalse(prefixes.isAllowed(context("gs://artifacts/app/other/s/my report.pdf/0")))
  }

  @Test
  fun unencodedPath_withShortHost_isEncodedFromTheFirstSlash() {
    val shortHost = context("https://a.co/my report.pdf")

    assertTrue(FileUriPolicy.allowStandardUris().isAllowed(shortHost))
    assertTrue(FileUriPolicy.allowPrefixes("https://a.co/").isAllowed(shortHost))
  }

  @Test
  fun allowPrefixes_admitsHttpPathWithEncodedSlash() {
    val firebaseLink = "https://firebasestorage.googleapis.com/v0/b/bkt/o/dir%2Ffile.png?alt=media"

    assertTrue(
      FileUriPolicy.allowPrefixes("https://firebasestorage.googleapis.com/v0/b/bkt/o/")
        .isAllowed(context(firebaseLink))
    )
    assertTrue(FileUriPolicy.allowStandardUris().isAllowed(context(firebaseLink)))
  }

  @Test
  fun allowPrefixes_readsGcsQuestionMarkAndHashAsPartOfObjectName() {
    val policy = FileUriPolicy.allowPrefixes("gs://shared/inbox/")

    assertTrue(policy.isAllowed(context("gs://shared/inbox/C# notes.md")))
    assertTrue(policy.isAllowed(context("gs://shared/inbox/why?.txt")))
    assertFalse(policy.isAllowed(context("gs://shared/inbox?/a")))
    assertFalse(policy.isAllowed(context("gs://shared/in#box/a")))
  }

  @Test
  fun allowStandardUris_admitsPathsWithEmptySegments() {
    for (uri in
      listOf(
        "https://example.com/a//b",
        "https://web.archive.org/web/2020/https://example.com/x",
        "gs://bucket//f",
      )) {
      assertTrue(FileUriPolicy.allowStandardUris().isAllowed(context(uri)), uri)
    }
    assertFalse(
      FileUriPolicy.allowPrefixes("https://example.com/inbox/")
        .isAllowed(context("https://example.com//inbox/x"))
    )
  }

  @Test
  fun allowStandardUris_admitsHostWithTrailingDot() {
    assertTrue(FileUriPolicy.allowStandardUris().isAllowed(context("https://cdn.example.com./f")))
    assertFalse(FileUriPolicy.allowStandardUris().isAllowed(context("http://localhost./f")))
  }

  @Test
  fun allowPrefixes_comparesHostCaseInAsciiOnly() {
    val policy = FileUriPolicy.allowPrefixes("https://k.example.com/")

    assertTrue(policy.isAllowed(context("https://K.EXAMPLE.COM/f")))
    assertFalse(policy.isAllowed(context("https://\u212A.example.com/f")))
  }

  @Test
  fun filesApiName_isAdmittedOnlyByAllowStandardUrisOrPredicate() {
    val filesApiName = context("files/abc-123")

    assertFalse(FileUriPolicy.denyAll().isAllowed(filesApiName))
    assertFalse(FileUriPolicy.allowPrefixes("gs://inbox/in/").isAllowed(filesApiName))
    assertTrue(FileUriPolicy.allowStandardUris().isAllowed(filesApiName))
    assertTrue(
      FileUriPolicy.builder()
        .predicate { it.uri.startsWith("files/") }
        .build()
        .isAllowed(filesApiName)
    )
  }

  @Test
  fun allowPrefixes_admitsUrisUnderPrefix() {
    val policy = FileUriPolicy.allowPrefixes("gs://shared/inbox/")

    assertTrue(policy.isAllowed(context("gs://shared/inbox/f.pdf")))
    assertTrue(policy.isAllowed(context("gs://shared/inbox/sub/f.pdf")))
    assertTrue(policy.isAllowed(context("GS://SHARED/inbox/f.pdf")))
  }

  @Test
  fun allowPrefixes_deniesUrisOutsidePrefix() {
    val policy = FileUriPolicy.allowPrefixes("gs://shared/inbox/")

    assertFalse(policy.isAllowed(context("gs://shared/inbox-other/f.pdf")))
    assertFalse(policy.isAllowed(context("gs://shared-other/inbox/f.pdf")))
    assertFalse(policy.isAllowed(context("gs://shared/f.pdf")))
    assertFalse(policy.isAllowed(context("gs://shared/INBOX/f.pdf")))
    assertFalse(policy.isAllowed(context("https://shared/inbox/f.pdf")))
    assertFalse(policy.isAllowed(context("gs://shared/inbox/../secret")))
    assertFalse(policy.isAllowed(context("gs://shared/inbox/%2e%2e/secret")))
  }

  @Test
  fun allowPrefixes_matchesAnyOfSeveralPrefixes() {
    val policy = FileUriPolicy.allowPrefixes("gs://inbox/in/", "https://cdn.example.com/")

    assertTrue(policy.isAllowed(context("gs://inbox/in/f")))
    assertTrue(policy.isAllowed(context("https://cdn.example.com/img.png")))
    assertFalse(policy.isAllowed(context("https://cdn.example.com.evil.test/img.png")))
  }

  @Test
  fun allowPrefix_rejectsMalformedPrefixes() {
    val builder = FileUriPolicy.builder()

    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("gs://bucket/a\tb/") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("gs://bucket") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("gs://bucket/path") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("gs://") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("bucket/path/") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("file:///tmp/") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("http://127.0.0.1/") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("https://example.com/?q=1/") }
    assertFailsWith<IllegalArgumentException> { builder.allowPrefix("gs://bucket/../") }
  }

  @Test
  fun predicate_admitsWhatPrefixesDoNot() {
    val policy =
      FileUriPolicy.builder()
        .allowPrefix("gs://inbox/in/")
        .predicate { it.mimeType == "image/png" && it.uri.startsWith("https://") }
        .build()

    assertTrue(policy.isAllowed(context("gs://inbox/in/f")))
    assertTrue(policy.isAllowed(FileUriContext.of("https://x.test/i.png", "image/png", null)))
    assertFalse(
      policy.isAllowed(FileUriContext.of("https://x.test/i.pdf", "application/pdf", null))
    )
  }

  @Test
  fun builder_setsDisallowedAction() {
    val policy = FileUriPolicy.builder().onDisallowed(DisallowedAction.REJECT).build()

    assertEquals(DisallowedAction.REJECT, policy.onDisallowed())
  }

  @Test
  fun allowOwnArtifacts_admitsSessionAndUserScopedArtifacts() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")

    assertTrue(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/report.pdf/0")))
    assertTrue(policy.isAllowed(sessionContext("gs://artifacts/app/u1/user/user:notes/3")))
    assertTrue(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/dir/my report.pdf/1")))
    assertTrue(policy.isAllowed(sessionContext("GS://ARTIFACTS/app/u1/s1/report.pdf/0")))
  }

  @Test
  fun allowOwnArtifacts_deniesArtifactsOfOtherSessions() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")

    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s2/report.pdf/0")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u2/s1/report.pdf/0")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u2/user/notes/0")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/other/u1/s1/report.pdf/0")))
    assertFalse(policy.isAllowed(sessionContext("gs://elsewhere/app/u1/s1/report.pdf/0")))
    assertFalse(policy.isAllowed(sessionContext("https://artifacts/app/u1/s1/report.pdf/0")))
  }

  @Test
  fun allowOwnArtifacts_deniesPathsThatAreNotArtifactObjects() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")

    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/report.pdf")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/report.pdf/")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/../s2/a/0")))
  }

  @Test
  fun allowOwnArtifacts_readsQuestionMarkAndHashAsPartOfTheObjectName() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")

    assertTrue(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/C# notes/0")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1?/a/0")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1#/s1/a/0")))
  }

  @Test
  fun allowOwnArtifacts_deniesWithoutSession() {
    assertFalse(
      FileUriPolicy.allowOwnArtifacts("artifacts")
        .isAllowed(context("gs://artifacts/app/u1/s1/report.pdf/0"))
    )
  }

  @Test
  fun allowOwnArtifacts_comparesWholeSegments() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")
    val slashUser = context("gs://artifacts/app/u1/s1/s1/a/0").withSession("app", "u1/s1", "s1")

    assertFalse(policy.isAllowed(slashUser))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1x/s1/a/0")))
  }

  @Test
  fun allowOwnArtifacts_deniesIdsThatArePercentEncoded() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")
    val encodedForAtSign =
      context("gs://artifacts/app/a%40x/s1/a/0").withSession("app", "a@x", "s1")
    val literalPercent =
      context("gs://artifacts/app/a%40x/s1/a/0").withSession("app", "a%40x", "s1")
    val literalAtSign = context("gs://artifacts/app/a@x/s1/a/0").withSession("app", "a@x", "s1")

    val encodedApp = context("gs://artifacts/a%40x/u1/s1/a/0").withSession("a%40x", "u1", "s1")
    val encodedSession =
      context("gs://artifacts/app/u1/a%40x/a/0").withSession("app", "u1", "a%40x")

    assertFalse(policy.isAllowed(encodedForAtSign))
    assertFalse(policy.isAllowed(encodedApp))
    assertFalse(policy.isAllowed(encodedSession))
    assertFalse(policy.isAllowed(literalPercent))
    assertTrue(policy.isAllowed(literalAtSign))
  }

  @Test
  fun allowOwnArtifacts_deniesOtherContextWhoseIdExtendsTheCallers() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")
    val caller =
      context("gs://artifacts/app/A2A_USER_X/user/X/user/secret.pdf/0")
        .withSession("app", "A2A_USER_X", "X")
    val ownUserArtifact =
      context("gs://artifacts/app/A2A_USER_X/user/user:notes/0")
        .withSession("app", "A2A_USER_X", "X")

    assertFalse(policy.isAllowed(caller))
    assertTrue(policy.isAllowed(ownUserArtifact))
  }

  @Test
  fun allowOwnArtifacts_matchesAppNameThatContainsSlashes() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")
    val engine = "projects/p/locations/us-central1/reasoningEngines/123"

    assertTrue(
      policy.isAllowed(
        context("gs://artifacts/$engine/u1/s1/report.pdf/0").withSession(engine, "u1", "s1")
      )
    )
    assertFalse(
      policy.isAllowed(
        context("gs://artifacts/projects/p/locations/us-central1/reasoningEngines/1234/u1/s1/a/0")
          .withSession(engine, "u1", "s1")
      )
    )
    assertFalse(
      policy.isAllowed(
        context("gs://artifacts/projects/p/u1/s1/report.pdf/0").withSession(engine, "u1", "s1")
      )
    )
  }

  @Test
  fun allowOwnArtifacts_deniesEmptyIdsAndEmptySegments() {
    val policy = FileUriPolicy.allowOwnArtifacts("artifacts")

    assertFalse(
      policy.isAllowed(context("gs://artifacts/app/u1//f/0").withSession("app", "u1", ""))
    )
    assertFalse(
      policy.isAllowed(context("gs://artifacts/app//s1/f/0").withSession("app", "", "s1"))
    )
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u1//f/0")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app//s1/f/0")))
    assertTrue(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/dir//f/0")))
  }

  @Test
  fun forSession_onBoundPolicy_replacesTheSession() {
    val rebound =
      FileUriPolicy.allowOwnArtifacts("artifacts")
        .forSession("app", "u1", "s1")
        .forSession("app", "u2", "s2")

    assertTrue(rebound.isAllowed(context("gs://artifacts/app/u2/s2/a.pdf/0")))
    assertFalse(rebound.isAllowed(context("gs://artifacts/app/u1/s1/a.pdf/0")))
  }

  @Test
  fun forSession_keepsSessionNamedByTheContext() {
    val bound = FileUriPolicy.allowOwnArtifacts("artifacts").forSession("app", "u1", "s1")

    assertTrue(
      bound.isAllowed(context("gs://artifacts/app/u2/s2/a.pdf/0").withSession("app", "u2", "s2"))
    )
    assertFalse(
      bound.isAllowed(context("gs://artifacts/app/u1/s1/a.pdf/0").withSession("app", "u2", "s2"))
    )
  }

  @Test
  fun forSession_bindsTheSessionForOwnArtifacts() {
    val bound = FileUriPolicy.allowOwnArtifacts("artifacts").forSession("app", "u1", "s1")

    assertTrue(bound.isAllowed(context("gs://artifacts/app/u1/s1/a.pdf/0")))
    assertFalse(bound.isAllowed(context("gs://artifacts/app/u2/s1/a.pdf/0")))
    assertTrue(bound.allowsOwnArtifacts())
    assertEquals(DisallowedAction.PLACEHOLDER, bound.onDisallowed())
    assertFalse(FileUriPolicy.allowStandardUris().allowsOwnArtifacts())
  }

  @Test
  fun allowOwnArtifacts_rejectsBucketThatIsNotABucketName() {
    assertFailsWith<IllegalArgumentException> { FileUriPolicy.allowOwnArtifacts("gs://b") }
    assertFailsWith<IllegalArgumentException> { FileUriPolicy.allowOwnArtifacts("b/app") }
    assertFailsWith<IllegalArgumentException> { FileUriPolicy.allowOwnArtifacts("Bucket") }
  }

  @Test
  fun builder_combinesOwnArtifactsWithPrefixes() {
    val policy =
      FileUriPolicy.builder()
        .allowPrefix("gs://shared/inbox/")
        .allowOwnArtifacts("artifacts")
        .build()

    assertTrue(policy.isAllowed(sessionContext("gs://shared/inbox/a.pdf")))
    assertTrue(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/a.pdf/0")))
    assertFalse(policy.isAllowed(sessionContext("gs://artifacts/app/u2/s1/a.pdf/0")))
  }

  // --- Adversarial cases the Java suite leaves to java.net.URI. Kept as regression coverage for
  // encodeIllegalPathChars + parseUri, after a security review found query/fragment and
  // control/separator bypasses. ---

  @Test
  fun deniesRawControlCharsInQueryAndFragment() {
    val standard = FileUriPolicy.allowStandardUris()
    val prefix = FileUriPolicy.allowPrefixes("https://example.com/")

    for (uri in
      listOf(
        "https://example.com/f?a=1\r\nX-Injected: 1",
        "https://example.com/f?a=1\u0000",
        "https://example.com/f?a=1\t",
        "https://example.com/f?a=1\u007f",
        "https://example.com/f?p=..\\secret",
        "https://example.com/f#frag\r\n",
        "https://example.com/f#a\u0000b",
        "https://example.com/f#a#b",
        "https://example.com/f#..\\secret",
        "https://example.com?q=a b",
        "https://example.com?q=a b/c",
        "https://example.com#a b",
      )) {
      assertFalse(standard.isAllowed(context(uri)), uri)
      assertFalse(prefix.isAllowed(context(uri)), uri)
    }
  }

  @Test
  fun deniesC1AndUnicodeSeparatorsInEveryComponent() {
    for (uri in
      listOf(
        "https://example.com/a\u0085b",
        "https://example.com/a\u2028b",
        "https://example.com/a\u2029b",
        "https://example.com/a\u00a0b",
        "https://example.com/a\u3000b",
        "https://example.com/a\u0080b",
        "https://example.com/f?a\u2028b",
        "https://example.com/f#a\u00a0b",
        "gs://bucket/a\u2028b",
      )) {
      assertFalse(FileUriPolicy.allowStandardUris().isAllowed(context(uri)), uri)
    }
    // A hostless trusted-scheme path with a separator is denied too.
    val trusted = FileUriPolicy.builder().trustUriSchemes("blobstore").build()
    assertFalse(allowed(trusted, "blobstore:///prod/a\u2028b"))
    // A separator in a prefix is rejected at build time.
    assertFailsWith<IllegalArgumentException> {
      FileUriPolicy.builder().allowPrefix("https://example.com/a\u2028/")
    }
  }

  @Test
  fun allowsBracketsInQueryAndFragmentAsJavaDoes() {
    val standard = FileUriPolicy.allowStandardUris()

    assertTrue(standard.isAllowed(context("https://example.com?a=[1]")))
    assertTrue(standard.isAllowed(context("https://example.com#a=[1]")))
    assertTrue(standard.isAllowed(context("https://example.com/f?x=1")))
  }

  @Test
  fun invalidUtf8EscapesAreAdmittedWithReplacementLikeJava() {
    val standard = FileUriPolicy.allowStandardUris()

    // java.net.URI.getPath() replaces malformed bytes with U+FFFD rather than failing, so these
    // are admitted (the raw path still matches prefixes by its percent-encoded form).
    assertTrue(standard.isAllowed(context("https://example.com/caf%E9.pdf")))
    assertTrue(standard.isAllowed(context("https://example.com/%FF")))
    assertTrue(standard.isAllowed(context("https://example.com/%C0%AE%C0%AE/x")))
    // A valid multi-byte escape decodes normally.
    assertTrue(standard.isAllowed(context("https://example.com/%F0%9F%98%80")))
    // A literal "%2e" encoded dot segment stays denied.
    assertFalse(standard.isAllowed(context("https://example.com/%2e%2e/x")))
  }

  @Test
  fun placeholderText_countsCodePointsAndTrimsAsciiOnly() {
    // Truncation must not split a surrogate pair: 127 'a's + an emoji is exactly 128 code points.
    val name = "a".repeat(127) + "\uD83D\uDE00"
    val text = FileUriPolicy.placeholderText("File", name, null)
    assertTrue(text.contains("\uD83D\uDE00"), "surrogate pair preserved")
    assertFalse(text.contains("\uD83D\""), "no lone high surrogate before the closing quote")

    // java.lang.String.trim strips only up to U+0020, so a leading/trailing NBSP is kept.
    val nbsp = FileUriPolicy.placeholderText("File", "\u00a0x\u00a0", null)
    assertTrue(nbsp.contains("\u00a0x\u00a0"), nbsp)

    // Quotes and backslashes are dropped; control characters become spaces then trim.
    val cleaned = FileUriPolicy.placeholderText("File", "a\"b\\c\td", "text/plain")
    assertEquals("[File not loaded: name=\"abc d\", mime=\"text/plain\"]", cleaned)
  }

  @Test
  fun placeholderText_stripsBracketsAndFormatChars() {
    // A caller-chosen name cannot break out of the "[... ]" wrapper with its own brackets, nor
    // smuggle bidi/zero-width format characters (U+202E override, U+200B zero-width space).
    val name = "a]b[c\u202Ed\u200Be"
    val text = FileUriPolicy.placeholderText("File", name, "text/plain")
    assertEquals("[File not loaded: name=\"abcde\", mime=\"text/plain\"]", text)
  }

  @Test
  fun placeholderText_stripsSupplementaryFormatAndLoneSurrogates() {
    // A supplementary-plane format character (the Tags block U+E0000–U+E007F is an invisible
    // instruction-smuggling channel) is dropped, even though each surrogate half is not FORMAT.
    val tag = "a\uDB40\uDC41b" // a + U+E0041 TAG LATIN CAPITAL LETTER A + b
    assertEquals(
      "[File not loaded: name=\"ab\", mime=\"\"]",
      FileUriPolicy.placeholderText("File", tag, ""),
    )

    // Dropping the bracket between two surrogates cannot stitch them into a surviving code point:
    // the now-lone surrogates are dropped too.
    val stitch = "\uDB40]\uDC41"
    assertEquals(
      "[File not loaded: name=\"\", mime=\"\"]",
      FileUriPolicy.placeholderText("File", stitch, ""),
    )

    // A legitimate supplementary non-format character (emoji U+1F600) is preserved.
    val emoji = "x\uD83D\uDE00y"
    assertEquals(
      "[File not loaded: name=\"x\uD83D\uDE00y\", mime=\"\"]",
      FileUriPolicy.placeholderText("File", emoji, ""),
    )
  }

  @Test
  fun deniesMalformedEscapesInQueryAndFragment() {
    val standard = FileUriPolicy.allowStandardUris()

    // With no path after the host, encodeIllegalPathChars is a no-op, so a malformed escape in the
    // query or fragment reaches the parser and is rejected (as java.net.URI would throw). (With a
    // path present a lone '%' is first encoded to %25, which both ports then admit as a literal.)
    assertFalse(standard.isAllowed(context("https://example.com?a=%zz")))
    assertFalse(standard.isAllowed(context("https://example.com?a%")))
    assertFalse(standard.isAllowed(context("https://example.com#%")))
  }

  @Test
  fun deniesIllegalCharsInAuthority() {
    val standard = FileUriPolicy.allowStandardUris()

    assertFalse(standard.isAllowed(context("https://ex ample.com/f")))
    assertFalse(standard.isAllowed(context("https://h\u2028.com/f")))
    assertFalse(standard.isAllowed(context("https://h\u0085.com/f")))
  }

  @Test
  fun deniesOutOfRangePorts() {
    val standard = FileUriPolicy.allowStandardUris()

    // Valid ports 1-65535 under an allowed host are fine, including non-default custom ports.
    assertTrue(standard.isAllowed(context("https://example.com:443/f")))
    assertTrue(standard.isAllowed(context("https://example.com:8080/f")))
    assertTrue(standard.isAllowed(context("https://example.com:65535/f")))

    // Port 0 and ports above 65535 are out of range and denied.
    assertFalse(standard.isAllowed(context("https://example.com:0/f")))
    assertFalse(standard.isAllowed(context("https://example.com:65536/f")))
    assertFalse(standard.isAllowed(context("https://example.com:99999/f")))
  }

  @Test
  fun deniesAndroidContentSchemes() {
    // content:// and android.resource:// are Android-local schemes a ContentResolver could resolve
    // to on-device data; they are never admitted, through any path.
    val content = "content://com.android.providers.media.documents/document/image%3A1"
    val resource = "android.resource://com.example.app/drawable/icon"

    assertFalse(FileUriPolicy.allowStandardUris().isAllowed(context(content)))
    assertFalse(FileUriPolicy.allowStandardUris().isAllowed(context(resource)))

    // A permissive predicate cannot re-admit them: the scheme is rejected before the predicate
    // runs, case-insensitively.
    val permissive = FileUriPolicy.builder().predicate { true }.build()
    assertFalse(permissive.isAllowed(context(content)))
    assertFalse(permissive.isAllowed(context(resource)))
    assertFalse(permissive.isAllowed(context("CONTENT://authority/path")))
    assertFalse(permissive.isAllowed(context("ANDROID.RESOURCE://com.example.app/drawable/icon")))

    // Neither scheme can be trusted or allowed by prefix.
    assertFailsWith<IllegalArgumentException> { FileUriPolicy.builder().trustUriSchemes("content") }
    assertFailsWith<IllegalArgumentException> {
      FileUriPolicy.builder().trustUriSchemes("android.resource")
    }
    assertFailsWith<IllegalArgumentException> {
      FileUriPolicy.builder().allowPrefix("content://authority/path/")
    }
    assertFailsWith<IllegalArgumentException> {
      FileUriPolicy.builder().allowPrefix("android.resource://com.example.app/drawable/")
    }
  }

  @Test
  fun placeholderText_dropsAWholeTrailingSurrogatePairPastTheLimit() {
    // 128 'a's fills the budget, so the 129th code point (an emoji) is dropped entirely rather than
    // leaving a lone surrogate.
    val name = "a".repeat(128) + "\uD83D\uDE00"
    val text = FileUriPolicy.placeholderText("File", name, null)
    assertFalse(text.contains("\uD83D"), "no high surrogate")
    assertFalse(text.contains("\uDE00"), "no low surrogate")
    assertTrue(text.contains("a".repeat(128)))
  }

  @Test
  fun loggableScheme_namesSchemeWithoutEchoingUri() {
    assertEquals("gs", FileUriPolicy.loggableScheme("gs://bucket/secret.csv"))
    assertEquals("https", FileUriPolicy.loggableScheme("https://example.com/x"))
    assertEquals("other", FileUriPolicy.loggableScheme("blobstore://x"))
    assertEquals("none", FileUriPolicy.loggableScheme(null))
  }
}
