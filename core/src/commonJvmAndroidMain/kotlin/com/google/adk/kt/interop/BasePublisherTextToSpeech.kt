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

package com.google.adk.kt.interop

import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.models.TextToSpeech
import com.google.adk.kt.models.TtsEvent
import kotlinx.coroutines.flow.Flow
import org.reactivestreams.Publisher

/**
 * Java-friendly base class for a [TextToSpeech] stage: Java subclasses override [synthesizeJava] to
 * map a Reactive Streams [Publisher] of text deltas to a [Publisher] of events, which this base
 * adapts to the `Flow`-based [synthesize] contract that Java cannot express. Because this base
 * requests events one at a time, a publisher that checks demand itself (such as `PublishProcessor`
 * or `Flowable.create` with the `ERROR`, `DROP`, or `LATEST` strategy) fails or loses events when
 * it emits a burst, so apply `onBackpressureBuffer()` to it.
 */
@AdkJavaInteropApi
@ExperimentalCascadeLiveApi
abstract class BasePublisherTextToSpeech : TextToSpeech {

  /**
   * Returns audio synthesized from text deltas in [text], completing after [text] ends and
   * publishing finishes; an error from [text] reaches this stage only through `onError`, so the
   * reply fails only if the returned publisher fails. Subscribe to [text] at most once, return
   * promptly, and run blocking work (including reading [text]) on another thread; this runs on the
   * engine's coroutine thread and [text] signals use engine threads. Stop in-flight synthesis on
   * cancel (the engine cancels on user interruption); once the returned publisher ends or is
   * canceled, [text] ends with an error so a blocked reader returns.
   */
  protected abstract fun synthesizeJava(
    text: Publisher<String>
  ): Publisher<out @JvmWildcard TtsEvent>

  final override fun synthesize(text: Flow<String>): Flow<TtsEvent> =
    text.throughPublisherStage(::synthesizeJava)
}
