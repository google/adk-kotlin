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

package com.google.adk.kt.models;

import static com.google.common.truth.Truth.assertThat;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Creates {@link SttEvent.Transcript} instances from plain Java using the named factories. */
@RunWith(JUnit4.class)
public final class SttEventJavaInteropTest {

  @Test
  public void partial_createsAnInterimTranscript() {
    SttEvent.Transcript transcript = SttEvent.Transcript.partial("what is");

    assertThat(transcript.getText()).isEqualTo("what is");
    assertThat(transcript.getPartial()).isTrue();
  }

  @Test
  public void finalTranscript_createsAFinalTranscript() {
    SttEvent.Transcript transcript = SttEvent.Transcript.finalTranscript("What is it?");

    assertThat(transcript.getText()).isEqualTo("What is it?");
    assertThat(transcript.getPartial()).isFalse();
  }
}
