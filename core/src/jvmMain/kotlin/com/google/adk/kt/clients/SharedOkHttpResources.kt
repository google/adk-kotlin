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

package com.google.adk.kt.clients

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Delegating [ExecutorService] whose [shutdown], [shutdownNow], and [close] methods are no-ops.
 *
 * Used for process-shared OkHttp dispatchers so that closing an engine sharing the dispatcher can
 * never terminate the shared thread pool for sibling clients. Explicitly implementing
 * [AutoCloseable] with a no-op [close] prevents both the JDK 19+ `ExecutorService.close()` infinite
 * `awaitTermination` loop on JDK 17 bytecode and Kotlin delegation forwarding `close()` to
 * [delegate] when compiled against JDK 19+ APIs.
 */
internal class NonShutdownExecutorService(private val delegate: ExecutorService) :
  ExecutorService by delegate, AutoCloseable {

  override fun shutdown() {}

  override fun shutdownNow(): List<Runnable> = emptyList()

  override fun close() {}
}

/**
 * Creates a cached daemon [ExecutorService] wrapped in [NonShutdownExecutorService] for
 * process-shared OkHttp dispatchers.
 */
internal fun createSharedDaemonExecutor(threadNamePrefix: String): ExecutorService =
  NonShutdownExecutorService(createStandaloneDaemonExecutor(threadNamePrefix))

/**
 * Creates a cached daemon [ExecutorService] whose threads do not keep the JVM alive and that can be
 * shut down normally when its owning client closes.
 */
internal fun createStandaloneDaemonExecutor(threadNamePrefix: String): ExecutorService {
  val nextId = AtomicLong(0)
  return Executors.newCachedThreadPool { task ->
    Thread(task, "$threadNamePrefix-${nextId.incrementAndGet()}").apply { isDaemon = true }
  }
}
