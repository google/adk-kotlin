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
import static org.junit.Assert.assertThrows;

import com.google.adk.kt.interop.BasePublisherModel;
import com.google.adk.kt.interop.BasePublisherSpeechToText;
import com.google.adk.kt.interop.BasePublisherTextToSpeech;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.reactivestreams.Publisher;

/**
 * Builds a {@link CascadeLive} from plain Java using its builder, with or without text-to-speech.
 */
@RunWith(JUnit4.class)
public final class CascadeLiveJavaInteropTest {

  /** Stages that are never called: building a cascade does not open a connection. */
  private static final class UnusedModel extends BasePublisherModel {
    UnusedModel() {
      super("unused-model");
    }

    @Override
    protected Publisher<LlmResponse> generateContentJava(LlmRequest request, boolean stream) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class UnusedStt extends BasePublisherSpeechToText {
    @Override
    protected Publisher<SttEvent.Transcript> transcribeJava(Publisher<AudioChunk> audio) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class UnusedTts extends BasePublisherTextToSpeech {
    @Override
    protected Publisher<TtsEvent> synthesizeJava(Publisher<String> text) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  public void builder_allSet_buildsACascadeNamedAfterItsModel() {
    CascadeLive cascade =
        CascadeLive.builder()
            .model(new UnusedModel())
            .stt(new UnusedStt())
            .tts(new UnusedTts())
            .build();

    assertThat(cascade.getName()).isEqualTo("unused-model");
  }

  @Test
  public void builder_noModel_throwsNamingModel() {
    CascadeLive.Builder builder = CascadeLive.builder().stt(new UnusedStt()).tts(new UnusedTts());

    IllegalStateException e = assertThrows(IllegalStateException.class, builder::build);

    assertThat(e).hasMessageThat().contains("model");
  }

  @Test
  public void builder_noStt_throwsNamingStt() {
    CascadeLive.Builder builder =
        CascadeLive.builder().model(new UnusedModel()).tts(new UnusedTts());

    IllegalStateException e = assertThrows(IllegalStateException.class, builder::build);

    assertThat(e).hasMessageThat().contains("stt");
  }

  @Test
  public void builder_noTts_throwsNamingTts() {
    CascadeLive.Builder builder =
        CascadeLive.builder().model(new UnusedModel()).stt(new UnusedStt());

    IllegalStateException e = assertThrows(IllegalStateException.class, builder::build);

    assertThat(e).hasMessageThat().contains("tts");
  }

  @Test
  public void builder_nullTts_buildsAListenOnlyCascade() {
    CascadeLive cascade =
        CascadeLive.builder().model(new UnusedModel()).stt(new UnusedStt()).tts(null).build();

    assertThat(cascade.getName()).isEqualTo("unused-model");
  }
}
