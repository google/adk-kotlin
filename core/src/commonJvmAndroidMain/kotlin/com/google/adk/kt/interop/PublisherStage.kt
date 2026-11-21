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

import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.asPublisher
import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription

/**
 * Runs this flow through a Java [stage] that maps an input [Publisher] to an output [Publisher].
 * Canceling collection cancels the output subscription; when the output ends, the operator cancels
 * this flow and fails every input subscriber. An error this flow raises while an input subscription
 * is live fails the result even if the output completes.
 */
internal fun <I : Any, O : Any> Flow<I>.throughPublisherStage(
  stage: (Publisher<I>) -> Publisher<out O>
): Flow<O> = flow {
  // Unconfined like AsyncJavaHelpers.asPublisher; keeps the collector's other context elements.
  val inputContext = currentCoroutineContext().minusKey(Job).minusKey(ContinuationInterceptor)
  val input = ClosablePublisher(this@throughPublisherStage, inputContext)
  try {
    emitAll(stage(input).asFlow())
  } finally {
    input.close()
  }
  input.error?.let { throw it }
}

/**
 * Ends a stage's input subscriptions once its output ends; because it is not a cancellation, it
 * fails them.
 */
private class StageOutputEndedException : Exception("The stage's output ended.")

/**
 * Publishes [upstream] in [context] until [close] cancels [upstream] and ends every current and
 * future subscription with [StageOutputEndedException]. Records in [error] the first error
 * [upstream] raises while its subscription is live.
 */
private class ClosablePublisher<T : Any>(upstream: Flow<T>, context: CoroutineContext) :
  Publisher<T> {
  private val lock = Any()
  private val ended = CompletableDeferred<Unit>()
  private var closed = false
  private var firstError: Throwable? = null

  val error: Throwable?
    get() = synchronized(lock) { firstError }

  private val delegate: Publisher<T> =
    flow {
        if (synchronized(lock) { closed }) throw StageOutputEndedException()
        coroutineScope {
          // Failing the scope cancels upstream; kotlinx then ends the subscription.
          val watcher = launch {
            ended.await()
            throw StageOutputEndedException()
          }
          try {
            emitAll(
              upstream.catch {
                if (currentCoroutineContext().isActive) recordError(it) else throw it
              }
            )
          } finally {
            watcher.cancel()
          }
        }
      }
      .asPublisher(context)

  private fun recordError(e: Throwable): Nothing {
    synchronized(lock) { if (!closed && firstError == null) firstError = e }
    throw e
  }

  override fun subscribe(subscriber: Subscriber<in T>) {
    if (synchronized(lock) { closed }) {
      subscriber.onSubscribe(NoOpSubscription)
      subscriber.onError(StageOutputEndedException())
    } else {
      delegate.subscribe(subscriber)
    }
  }

  fun close() {
    synchronized(lock) { closed = true }
    ended.complete(Unit)
  }

  private object NoOpSubscription : Subscription {
    override fun request(n: Long) {}

    override fun cancel() {}
  }
}
