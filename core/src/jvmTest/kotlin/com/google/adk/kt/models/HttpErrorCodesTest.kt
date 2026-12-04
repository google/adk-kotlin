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

import com.google.common.truth.Truth.assertThat
import com.google.genai.kotlin.ClientException
import com.google.genai.kotlin.GenAiApiException
import com.google.genai.kotlin.ServerException
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.test.Test

/** Covers which HTTP statuses and failed requests are worth sending again. */
class HttpErrorCodesTest {

  @Test
  fun transientStatuses_areTransientHttpErrorCodes() {
    for (code in listOf(408, 429, 500, 502, 503, 504, 529)) {
      assertThat(code.isTransientHttpErrorCode()).isTrue()
    }
    for (code in listOf(200, 400, 401, 403, 404, 501)) {
      assertThat(code.isTransientHttpErrorCode()).isFalse()
    }
  }

  @Test
  fun transientStatusesAndIoExceptions_areTransientHttpFailures() {
    for (code in listOf(408, 429)) {
      assertThat(ClientException(code, "ERROR", "failed").isTransientHttpFailure()).isTrue()
    }
    for (code in listOf(500, 502, 503, 504, 529)) {
      assertThat(ServerException(code, "ERROR", "failed").isTransientHttpFailure()).isTrue()
    }
    assertThat(IOException("connection reset").isTransientHttpFailure()).isTrue()
    assertThat(SocketTimeoutException().isTransientHttpFailure()).isTrue()
  }

  @Test
  fun refusalsAndBugs_areNotTransientHttpFailures() {
    for (code in listOf(400, 401, 403, 404)) {
      assertThat(ClientException(code, "ERROR", "failed").isTransientHttpFailure()).isFalse()
    }
    assertThat(ServerException(501, "ERROR", "failed").isTransientHttpFailure()).isFalse()
    assertThat(GenAiApiException(1008, "ConnectionClosed", "policy").isTransientHttpFailure())
      .isFalse()
    assertThat(IllegalStateException("bug").isTransientHttpFailure()).isFalse()
  }
}
