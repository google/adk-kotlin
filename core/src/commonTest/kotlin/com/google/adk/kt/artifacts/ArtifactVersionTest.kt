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

package com.google.adk.kt.artifacts

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@OptIn(AdkJavaInteropApi::class)
class ArtifactVersionTest {

  @Test
  fun toBuilder_everyPropertySet_matchesCopy() {
    assertThat(FULL.toBuilder().build()).isEqualTo(FULL.copy())
  }

  @Test
  fun toBuilder_oneFieldChanged_keepsTheOthers() {
    assertThat(FULL.toBuilder().mimeType("image/png").build())
      .isEqualTo(FULL.copy(mimeType = "image/png"))
  }

  @Test
  fun builder_requiredFieldsOnly_usesConstructorDefaults() {
    val version =
      ArtifactVersion.builder()
        .version(VERSION)
        .canonicalUri(CANONICAL_URI)
        .createTime(CREATE_TIME)
        .build()

    assertThat(version).isEqualTo(ArtifactVersion(VERSION, CANONICAL_URI, CREATE_TIME))
    assertThat(version.mimeType).isNull()
    assertThat(version.customMetadata).isEmpty()
  }

  @Test
  fun builder_createTimeEpochMillis_setsCreateTime() {
    val version =
      ArtifactVersion.builder()
        .version(VERSION)
        .canonicalUri(CANONICAL_URI)
        .createTimeEpochMillis(1_700_000_000_123L)
        .build()

    assertThat(version.createTime).isEqualTo(Instant.fromEpochMilliseconds(1_700_000_000_123L))
  }

  @Test
  fun builder_customMetadataMutatedAfterBuild_builtInstanceUnchanged() {
    val metadata = mutableMapOf<String, Any?>("author" to "user")
    val version =
      ArtifactVersion.builder()
        .version(VERSION)
        .canonicalUri(CANONICAL_URI)
        .createTime(CREATE_TIME)
        .customMetadata(metadata)
        .build()

    metadata["author"] = "someone-else"
    metadata["pages"] = 2

    assertThat(version.customMetadata).containsExactly("author", "user")
  }

  @Test
  fun build_withoutVersion_throwsIllegalState() {
    assertFailsWith<IllegalStateException> {
      ArtifactVersion.builder().canonicalUri(CANONICAL_URI).createTime(CREATE_TIME).build()
    }
  }

  @Test
  fun build_withoutCanonicalUri_throwsIllegalState() {
    assertFailsWith<IllegalStateException> {
      ArtifactVersion.builder().version(VERSION).createTime(CREATE_TIME).build()
    }
  }

  @Test
  fun build_withoutCreateTime_throwsIllegalState() {
    assertFailsWith<IllegalStateException> {
      ArtifactVersion.builder().version(VERSION).canonicalUri(CANONICAL_URI).build()
    }
  }

  companion object {
    private const val VERSION = 3
    private const val CANONICAL_URI = "memory://apps/app/users/user/artifacts/user:a.txt/versions/3"
    private val CREATE_TIME = Instant.fromEpochSeconds(1_700_000_000)
    private val FULL =
      ArtifactVersion(
        version = VERSION,
        canonicalUri = CANONICAL_URI,
        createTime = CREATE_TIME,
        mimeType = "text/plain",
        customMetadata = mapOf("author" to "user", "pages" to 2, "draft" to null),
      )
  }
}
