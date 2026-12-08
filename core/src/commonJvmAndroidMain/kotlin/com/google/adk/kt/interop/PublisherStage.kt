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

import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asPublisher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription

/**
 * Runs this flow through a Java [stage] that maps an input [Publisher] to an output [Publisher].
 * Canceling collection cancels the output subscription; when the output ends, the operator cancels
 * this flow, fails every input subscriber, and waits up to [INPUT_TEARDOWN_TIMEOUT] for this flow
 * to finish. An error thrown by this flow reaches the stage only through its input subscriber's
 * `onError`, so the result fails only if the output fails.
 */
// Suspends in NonCancellable with a bounded wait so a canceled collector still tears down.
@Suppress("SuspendInFinally")
internal fun <I : Any, O : Any> Flow<I>.throughPublisherStage(
  stage: (Publisher<I>) -> Publisher<out O>
): Flow<O> = flow {
  // Keeps the collector's dispatcher (required by the model path) and other context elements.
  val inputContext = currentCoroutineContext().minusKey(Job)
  val input = ClosablePublisher(this@throughPublisherStage, inputContext)
  try {
    // Unlike asFlow(), cancels a subscription whose onSubscribe arrives after collection ends.
    emitAll(stage(input).asFlowOneAtATime())
  } finally {
    input.close()
    withContext(NonCancellable) {
      withTimeoutOrNull(INPUT_TEARDOWN_TIMEOUT) { input.awaitTeardown() }
    }
  }
}

/**
 * Bounds how long a stage waits for its input to finish canceling, in case it ignores cancellation.
 */
private val INPUT_TEARDOWN_TIMEOUT = 5.seconds

/**
 * Ends a stage's input subscriptions once its output ends; because it is not a cancellation, it
 * fails them.
 */
private class StageOutputEndedException : RuntimeException("The stage's output ended.")

/**
 * Publishes [upstream] in [context] and fails every subscription after the first. Calling [close]
 * cancels [upstream] and ends every current and future subscription with
 * [StageOutputEndedException].
 */
private class ClosablePublisher<T : Any>(upstream: Flow<T>, context: CoroutineContext) :
  Publisher<T> {
  private val lock = Any()
  private val ended = CompletableDeferred<Unit>()
  private val tornDown = CompletableDeferred<Unit>()
  private var closed = false
  private var started = false
  private var subscribed = false

  private val delegate: Publisher<T> =
    flow {
        synchronized(lock) {
          if (closed) throw StageOutputEndedException()
          started = true
        }
        try {
          coroutineScope {
            // Failing the scope cancels upstream; kotlinx then ends the subscription.
            val watcher = launch {
              ended.await()
              throw StageOutputEndedException()
            }
            try {
              emitAll(upstream)
            } finally {
              watcher.cancel()
            }
          }
        } finally {
          // Before kotlinx signals the subscriber, so the stage sees teardown as finished.
          tornDown.complete(Unit)
        }
      }
      .asPublisher(context)

  override fun subscribe(subscriber: Subscriber<in T>) {
    val rejection =
      synchronized(lock) {
        when {
          closed -> StageOutputEndedException()
          subscribed -> IllegalStateException("A stage may subscribe to its input only once.")
          else -> {
            subscribed = true
            null
          }
        }
      }
    if (rejection == null) {
      delegate.subscribe(subscriber)
    } else {
      val subscription = RejectedSubscription()
      subscriber.onSubscribe(subscription)
      if (!subscription.cancelled) subscriber.onError(rejection)
    }
  }

  fun close() {
    val running =
      synchronized(lock) {
        closed = true
        started
      }
    ended.complete(Unit)
    // A subscription that has not started never will, so there is nothing to wait for.
    if (!running) tornDown.complete(Unit)
  }

  /** Waits for [upstream] to finish after [close]. */
  suspend fun awaitTeardown() = tornDown.await()

  /** Delivers nothing; records [cancel] calls so a subscriber that cancels receives no error. */
  private class RejectedSubscription : Subscription {
    @Volatile var cancelled = false

    override fun request(n: Long) {}

    override fun cancel() {
      cancelled = true
    }
  }
}
