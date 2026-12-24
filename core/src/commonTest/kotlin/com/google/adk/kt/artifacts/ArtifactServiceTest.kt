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

import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.testing.DummyArtifactService
import com.google.adk.kt.types.Part
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking

/** Unit tests for the default members of [ArtifactService]. */
class ArtifactServiceTest {

  @Test
  fun saveArtifactWithCustomMetadata_notOverridden_savesThroughThreeArgumentOverload(): Unit =
    runBlocking {
      val saved = mutableListOf<Triple<SessionKey, String, Part>>()
      val service =
        object : DummyArtifactService() {
          override suspend fun saveArtifact(
            sessionKey: SessionKey,
            filename: String,
            artifact: Part,
          ): Int {
            saved += Triple(sessionKey, filename, artifact)
            return 4
          }
        }

      val version = service.saveArtifact(KEY, FILENAME, Part(text = "x"), mapOf("stage" to "draft"))

      assertThat(version).isEqualTo(4)
      assertThat(saved).containsExactly(Triple(KEY, FILENAME, Part(text = "x")))
    }

  @Test
  fun listArtifactVersions_notOverridden_throwsUnsupportedOperation(): Unit = runBlocking {
    assertFailsWith<UnsupportedOperationException> {
      DummyArtifactService().listArtifactVersions(KEY, FILENAME)
    }
  }

  @Test
  fun getArtifactVersion_listNotOverridden_throwsUnsupportedOperation(): Unit = runBlocking {
    assertFailsWith<UnsupportedOperationException> {
      DummyArtifactService().getArtifactVersion(KEY, FILENAME)
    }
  }

  @Test
  fun getArtifactVersion_listOverridden_derivesFromList(): Unit = runBlocking {
    val service =
      object : DummyArtifactService() {
        override suspend fun listArtifactVersions(
          sessionKey: SessionKey,
          filename: String,
        ): List<ArtifactVersion> = VERSIONS
      }

    assertThat(service.getArtifactVersion(KEY, FILENAME)).isEqualTo(VERSIONS[1])
    assertThat(service.getArtifactVersion(KEY, FILENAME, 2)).isEqualTo(VERSIONS[1])
    // Versions are matched by number, not by position in the list.
    assertThat(service.getArtifactVersion(KEY, FILENAME, 1)).isNull()
  }

  companion object {
    private val KEY = SessionKey("app", "user", "session")
    private const val FILENAME = "report.txt"
    private val VERSIONS =
      listOf(0, 2).map { ArtifactVersion(it, "test://$it", Instant.fromEpochSeconds(it.toLong())) }
  }
}
