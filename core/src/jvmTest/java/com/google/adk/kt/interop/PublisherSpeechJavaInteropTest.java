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

package com.google.adk.kt.interop;

import static com.google.common.truth.Truth.assertThat;

import com.google.adk.kt.models.SpeechToText;
import com.google.adk.kt.models.SttEvent;
import com.google.adk.kt.models.TextToSpeech;
import com.google.adk.kt.models.TtsEvent;
import com.google.adk.kt.types.Blob;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.reactivestreams.Publisher;

/** Implements custom speech stages in plain Java, against only the Java-facing surface. */
@RunWith(JUnit4.class)
public final class PublisherSpeechJavaInteropTest {

  /** Transcribes each audio chunk as its display name, after reading all of them. */
  private static final class NamingStt extends BasePublisherSpeechToText {
    @Override
    protected Publisher<SttEvent.Transcript> transcribeJava(Publisher<Blob> audio) {
      return publishOnWorker(() -> {
        List<SttEvent.Transcript> transcripts = new ArrayList<>();
        AsyncJavaHelpers.forEach(
            audio,
            chunk -> transcripts.add(new SttEvent.Transcript(chunk.getDisplayName(), false)));
        return transcripts;
      });
    }
  }

  /** Speaks all of its text as one sentence. */
  private static final class JoiningTts extends BasePublisherTextToSpeech {
    @Override
    protected Publisher<TtsEvent> synthesizeJava(Publisher<String> text) {
      return publishOnWorker(() -> {
        StringBuilder sentence = new StringBuilder();
        AsyncJavaHelpers.forEach(text, sentence::append);
        return List.of(new TtsEvent.SpokenOutput(sentence.toString()));
      });
    }
  }

  /**
   * Returns a publisher that, for each subscriber, runs {@code work} on a new thread and then
   * publishes its results, so the stage returns without blocking.
   */
  private static <T> Publisher<T> publishOnWorker(Supplier<List<T>> work) {
    return subscriber ->
        new Thread(() -> AsyncJavaHelpers.publisherOf(work.get()).subscribe(subscriber)).start();
  }

  @Test
  public void transcribe_javaStage_receivesAudioAndReturnsEvents() {
    SpeechToText stt = new NamingStt();
    Blob a = Blob.builder().displayName("a").build();
    Blob b = Blob.builder().displayName("b").build();

    List<SttEvent> events =
        AsyncJavaHelpers.collect(
            stt.transcribe(AsyncJavaHelpers.asFlow(AsyncJavaHelpers.publisherOf(List.of(a, b)))));

    assertThat(events)
        .containsExactly(new SttEvent.Transcript("a", false), new SttEvent.Transcript("b", false))
        .inOrder();
  }

  @Test
  public void synthesize_javaStage_receivesTextAndReturnsEvents() {
    TextToSpeech tts = new JoiningTts();

    List<TtsEvent> events =
        AsyncJavaHelpers.collect(
            tts.synthesize(
                AsyncJavaHelpers.asFlow(AsyncJavaHelpers.publisherOf(List.of("Hi, ", "there.")))));

    assertThat(events).containsExactly(new TtsEvent.SpokenOutput("Hi, there."));
  }
}
