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

import com.google.adk.kt.models.AudioChunk;
import com.google.adk.kt.models.SpeechToText;
import com.google.adk.kt.models.SttEvent;
import com.google.adk.kt.models.TextToSpeech;
import com.google.adk.kt.models.TtsEvent;
import com.google.adk.kt.types.Blob;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;

/** Implements custom speech stages in plain Java, against only the Java-facing surface. */
@RunWith(JUnit4.class)
public final class PublisherSpeechJavaInteropTest {

  private static final Blob SPEECH =
      Blob.builder().mimeType("audio/pcm;rate=24000").data(new byte[] {1, 2}).build();

  private final ExecutorService worker = Executors.newCachedThreadPool();

  @After
  public void shutDownWorker() {
    worker.shutdownNow();
  }

  @Test
  public void transcribe_javaStage_receivesAudioAndReturnsEvents() {
    SpeechToText stt = new NamingStt();
    AudioChunk a = new AudioChunk(Blob.builder().displayName("a").build());
    AudioChunk b = new AudioChunk(Blob.builder().displayName("b").build());

    List<SttEvent> events =
        AsyncJavaHelpers.collect(
            stt.transcribe(AsyncJavaHelpers.asFlow(AsyncJavaHelpers.publisherOf(List.of(a, b)))));

    assertThat(events)
        .containsExactly(
            SttEvent.Transcript.finalTranscript("a"), SttEvent.Transcript.finalTranscript("b"))
        .inOrder();
  }

  @Test
  public void synthesize_javaStage_receivesTextAndReturnsEvents() {
    TextToSpeech tts = new JoiningTts();

    List<TtsEvent> events =
        AsyncJavaHelpers.collect(
            tts.synthesize(
                AsyncJavaHelpers.asFlow(AsyncJavaHelpers.publisherOf(List.of("Hi, ", "there.")))));

    assertThat(events)
        .containsExactly(
            new TtsEvent.Audio(new AudioChunk(SPEECH)), new TtsEvent.SpokenOutput("Hi, there."))
        .inOrder();
  }

  @Test
  public void synthesize_javaStageRecoversFromATextError_returnsItsFallback() {
    TextToSpeech tts = new FallbackTts();

    List<TtsEvent> events =
        AsyncJavaHelpers.collect(
            tts.synthesize(
                AsyncJavaHelpers.asFlow(failing(new IllegalStateException("model down")))));

    assertThat(events).containsExactly(new TtsEvent.SpokenOutput("Sorry, something went wrong."));
  }

  /** Transcribes each audio chunk as its display name, after reading all of them. */
  private final class NamingStt extends BasePublisherSpeechToText {
    @Override
    protected Publisher<SttEvent.Transcript> transcribeJava(Publisher<AudioChunk> audio) {
      return publishOnWorker(() -> {
        List<SttEvent.Transcript> transcripts = new ArrayList<>();
        AsyncJavaHelpers.forEach(
            audio,
            chunk ->
                transcripts.add(
                    SttEvent.Transcript.finalTranscript(chunk.getBlob().getDisplayName())));
        return transcripts;
      });
    }
  }

  /** Speaks all of its text as one sentence, after a fixed chunk of audio. */
  private final class JoiningTts extends BasePublisherTextToSpeech {
    @Override
    protected Publisher<TtsEvent> synthesizeJava(Publisher<String> text) {
      return publishOnWorker(() -> {
        StringBuilder sentence = new StringBuilder();
        AsyncJavaHelpers.forEach(text, sentence::append);
        return List.of(
            new TtsEvent.Audio(new AudioChunk(SPEECH)),
            new TtsEvent.SpokenOutput(sentence.toString()));
      });
    }
  }

  /** Speaks a fixed apology if reading its text fails. */
  private final class FallbackTts extends BasePublisherTextToSpeech {
    @Override
    protected Publisher<TtsEvent> synthesizeJava(Publisher<String> text) {
      return publishOnWorker(() -> {
        try {
          AsyncJavaHelpers.forEach(text, delta -> {});
        } catch (RuntimeException e) {
          return List.of(new TtsEvent.SpokenOutput("Sorry, something went wrong."));
        }
        return List.of();
      });
    }
  }

  /** Returns a publisher that fails each subscriber with {@code error}. */
  private static <T> Publisher<T> failing(Throwable error) {
    return subscriber -> {
      subscriber.onSubscribe(
          new Subscription() {
            @Override
            public void request(long n) {}

            @Override
            public void cancel() {}
          });
      subscriber.onError(error);
    };
  }

  /**
   * Returns a publisher that runs {@code work} on {@link #worker} for each subscriber and publishes
   * the results or failure, so the stage returns without blocking.
   */
  private <T> Publisher<T> publishOnWorker(Supplier<List<T>> work) {
    return subscriber ->
        worker.execute(() -> {
          List<T> items;
          try {
            items = work.get();
          } catch (Throwable t) {
            PublisherSpeechJavaInteropTest.<T>failing(t).subscribe(subscriber);
            return;
          }
          AsyncJavaHelpers.publisherOf(items).subscribe(subscriber);
        });
  }
}
