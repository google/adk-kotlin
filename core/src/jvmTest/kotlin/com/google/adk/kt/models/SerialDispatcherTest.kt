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
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Covers which dispatcher [serialDispatcherFor] runs coroutines on, one at a time. */
class SerialDispatcherTest {

  private val executor = Executors.newSingleThreadExecutor { Thread(it, EXECUTOR_THREAD) }

  @AfterTest
  fun stopExecutor() {
    executor.shutdownNow()
  }

  @Test
  fun dispatchingDispatcher_isKept() =
    runBlocking<Unit> {
      assertThat(threadOf(serialDispatcherFor(executor.asCoroutineDispatcher())))
        .startsWith(EXECUTOR_THREAD)
    }

  @Test
  fun noDispatcher_fallsBackToTheDefaultOne() =
    runBlocking<Unit> {
      assertThat(threadOf(serialDispatcherFor(EmptyCoroutineContext))).startsWith(DEFAULT_THREAD)
    }

  @Test
  fun inPlaceDispatcher_fallsBackToTheDefaultOne() =
    runBlocking<Unit> {
      val inPlace =
        object : CoroutineDispatcher() {
          override fun isDispatchNeeded(context: CoroutineContext) = false

          override fun dispatch(context: CoroutineContext, block: Runnable) =
            executor.execute(block)
        }

      assertThat(threadOf(serialDispatcherFor(inPlace))).startsWith(DEFAULT_THREAD)
    }

  @Test
  fun immediateMainDispatcher_fallsBackToTheDefaultOne() =
    runBlocking<Unit> {
      assertThat(threadOf(serialDispatcherFor(ImmediateMain(executor)))).startsWith(DEFAULT_THREAD)
    }

  @Test
  fun dispatcherThatCannotBeLimited_fallsBackToTheDefaultOne() =
    runBlocking<Unit> {
      val unlimitable =
        object : CoroutineDispatcher() {
          override fun dispatch(context: CoroutineContext, block: Runnable) =
            executor.execute(block)

          override fun limitedParallelism(parallelism: Int, name: String?): CoroutineDispatcher =
            throw UnsupportedOperationException("Cannot be limited.")
        }

      assertThat(threadOf(serialDispatcherFor(unlimitable))).startsWith(DEFAULT_THREAD)
    }

  @Test
  fun coroutines_runOneAtATime() {
    val pool = Executors.newFixedThreadPool(4)
    try {
      assertThat(maxRunningAtOnce(pool.asCoroutineDispatcher())).isEqualTo(1)
      assertThat(maxRunningAtOnce(EmptyCoroutineContext)).isEqualTo(1)
    } finally {
      pool.shutdownNow()
    }
  }

  /** Peak number of concurrent coroutines among 8 launched on [context]'s serial dispatcher. */
  private fun maxRunningAtOnce(context: CoroutineContext): Int = runBlocking {
    val serial = serialDispatcherFor(context)
    val lock = Any()
    var running = 0
    var max = 0
    List(8) {
        launch(serial) {
          synchronized(lock) { max = maxOf(max, ++running) }
          Thread.sleep(20)
          synchronized(lock) { running-- }
        }
      }
      .joinAll()
    max
  }

  private suspend fun threadOf(dispatcher: CoroutineDispatcher): String =
    withContext(dispatcher) { Thread.currentThread().name }

  /** Like `Dispatchers.Main.immediate`, whose `immediate` is itself. */
  private class ImmediateMain(private val executor: Executor) : MainCoroutineDispatcher() {
    override val immediate: MainCoroutineDispatcher
      get() = this

    override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)
  }

  companion object {
    private const val EXECUTOR_THREAD = "serial-dispatcher-test"
    private const val DEFAULT_THREAD = "DefaultDispatcher-worker"
  }
}
