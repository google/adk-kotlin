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

package com.google.adk.kt.skills

import com.google.common.truth.Truth.assertThat
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class NewFileSystemSourceIoTest {

  private lateinit var tempDir: Path
  private lateinit var callerExecutor: ExecutorService
  private lateinit var callerDispatcher: CoroutineDispatcher
  private lateinit var callerThread: Thread

  @Before
  fun setUp() {
    tempDir = Files.createTempDirectory("new_file_system_source_io_test")
    callerExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "simulated-main-thread").apply { isDaemon = true }
    }
    callerDispatcher = callerExecutor.asCoroutineDispatcher()
    callerThread = runBlocking(callerDispatcher) { Thread.currentThread() }
  }

  @After
  fun tearDown() {
    callerExecutor.shutdownNow()
    tempDir.toFile().deleteRecursively()
  }

  private fun writeSkill(
    baseDir: Path,
    name: String,
    description: String = "Description for $name",
    instructions: String = "Instructions for $name",
    references: Map<String, String> = emptyMap(),
  ) {
    val skillDir = baseDir.resolve(name)
    Files.createDirectories(skillDir)
    skillDir
      .resolve("SKILL.md")
      .writeText("---\nname: $name\ndescription: $description\n---\n$instructions\n")
    if (references.isNotEmpty()) {
      val refsDir = skillDir.resolve("references")
      Files.createDirectories(refsDir)
      for ((fileName, content) in references) {
        refsDir.resolve(fileName).writeText(content)
      }
    }
  }

  @Test
  fun allMethods_executeBlockingIoOnInjectedDispatcher_fixtureLifetimeProof() {
    val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "test-io-worker").apply { isDaemon = true }
    }
    val activeFixtureDir = AtomicReference<Path>()
    val activeCleanupLatch = AtomicReference<CountDownLatch>()
    val setupError = AtomicReference<Throwable>()
    val observedThreads = Collections.synchronizedList(mutableListOf<Thread>())

    val fixtureLifetimeDispatcher =
      object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
          ioExecutor.execute {
            val dir = activeFixtureDir.get()
            val cleanupLatch = activeCleanupLatch.get()
            var created = false
            try {
              try {
                writeSkill(
                  baseDir = dir,
                  name = "alpha",
                  instructions = "Alpha instructions",
                  references = mapOf("note.txt" to "alpha-note"),
                )
                created = true
              } catch (t: Throwable) {
                setupError.compareAndSet(null, t)
              }
              observedThreads.add(Thread.currentThread())
              block.run()
            } finally {
              if (created) {
                dir.toFile().deleteRecursively()
              }
              cleanupLatch?.countDown()
            }
          }
        }
      }

    fun <T> runWithEphemeralFixture(
      callName: String,
      invoke: suspend (NewFileSystemSource) -> T,
    ): T {
      val callDir = tempDir.resolve("ephemeral-$callName")
      assertThat(Files.exists(callDir)).isFalse()
      val cleanupLatch = CountDownLatch(1)
      activeFixtureDir.set(callDir)
      activeCleanupLatch.set(cleanupLatch)
      observedThreads.clear()

      val source = NewFileSystemSource.createForTest(callDir.toString(), fixtureLifetimeDispatcher)
      val result = runBlocking(callerDispatcher) { withTimeout(30.seconds) { invoke(source) } }

      assertThat(cleanupLatch.await(30, TimeUnit.SECONDS)).isTrue()
      assertThat(setupError.get()).isNull()
      assertThat(Files.exists(callDir)).isFalse()
      assertThat(observedThreads).isNotEmpty()
      assertThat(observedThreads).doesNotContain(callerThread)
      return result
    }

    try {
      val frontmatters =
        runWithEphemeralFixture("listFrontmatters") { it.listFrontmatters().getOrThrow() }
      assertThat(frontmatters.map { it.name }).containsExactly("alpha")

      val resources =
        runWithEphemeralFixture("listResources") {
          it.listResources("alpha", "references").getOrThrow()
        }
      assertThat(resources).containsExactly("references/note.txt")

      val frontmatter =
        runWithEphemeralFixture("loadFrontmatter") { it.loadFrontmatter("alpha").getOrThrow() }
      assertThat(frontmatter.name).isEqualTo("alpha")

      val instructions =
        runWithEphemeralFixture("loadInstructions") { it.loadInstructions("alpha").getOrThrow() }
      assertThat(instructions).isEqualTo("Alpha instructions")

      val bytes =
        runWithEphemeralFixture("loadResource") {
          it.loadResource("alpha", "references/note.txt").getOrThrow()
        }
      assertThat(bytes.decodeToString()).isEqualTo("alpha-note")
    } finally {
      ioExecutor.shutdownNow()
    }
  }

  @Test
  fun publicConstructor_allMethods_offloadToDispatchersIo() {
    writeSkill(
      baseDir = tempDir,
      name = "alpha",
      instructions = "Alpha instructions",
      references = mapOf("note.txt" to "alpha-note"),
    )
    val source = NewFileSystemSource(tempDir.toString())
    val recorder = ContextRecorder()

    fun <T> verifyOffloaded(invoke: suspend () -> T): T {
      recorder.clear()
      val result = runBlocking(callerDispatcher + recorder) { withTimeout(30.seconds) { invoke() } }
      assertThat(recorder.observations).isNotEmpty()
      assertThat(
          recorder.observations.any { (thread, interceptor) ->
            thread != callerThread && interceptor === Dispatchers.IO
          }
        )
        .isTrue()
      return result
    }

    assertThat(verifyOffloaded { source.listFrontmatters().getOrThrow() }.map { it.name })
      .containsExactly("alpha")
    assertThat(verifyOffloaded { source.listResources("alpha", "references").getOrThrow() })
      .containsExactly("references/note.txt")
    assertThat(verifyOffloaded { source.loadFrontmatter("alpha").getOrThrow() }.name)
      .isEqualTo("alpha")
    assertThat(verifyOffloaded { source.loadInstructions("alpha").getOrThrow() })
      .isEqualTo("Alpha instructions")
    assertThat(
        verifyOffloaded { source.loadResource("alpha", "references/note.txt").getOrThrow() }
          .decodeToString()
      )
      .isEqualTo("alpha-note")
  }

  @Test
  fun listFrontmatters_slowIo_doesNotBlockCallerThread() {
    writeSkill(baseDir = tempDir, name = "alpha")
    val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "gated-io-worker").apply { isDaemon = true }
    }
    val ioEntered = CompletableDeferred<Unit>()
    val releaseIo = CountDownLatch(1)

    val gatedIoDispatcher =
      object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
          ioExecutor.execute {
            ioEntered.complete(Unit)
            releaseIo.await(5, TimeUnit.SECONDS)
            block.run()
          }
        }
      }

    val source = NewFileSystemSource.createForTest(tempDir.toString(), gatedIoDispatcher)
    try {
      runBlocking(callerDispatcher) {
        withTimeout(5.seconds) {
          val deferred = async { source.listFrontmatters() }
          ioEntered.await()

          var heartbeats = 0
          val sibling = launch {
            repeat(5) {
              assertThat(Thread.currentThread()).isSameInstanceAs(callerThread)
              heartbeats++
              yield()
            }
          }
          sibling.join()

          assertThat(heartbeats).isEqualTo(5)
          assertThat(deferred.isCompleted).isFalse()

          releaseIo.countDown()
          val frontmatters = deferred.await().getOrThrow()
          assertThat(frontmatters.map { it.name }).containsExactly("alpha")
        }
      }
    } finally {
      releaseIo.countDown()
      ioExecutor.shutdownNow()
    }
  }

  @Test
  fun listFrontmatters_cancelledMidScan_stopsEarly() = runBlocking {
    for (i in 1..10) {
      writeSkill(baseDir = tempDir, name = "skill-$i")
    }

    val visited = AtomicInteger(0)
    val enteredFirst = CompletableDeferred<Unit>()
    val allowContinue = CountDownLatch(1)
    val boundaryOutcome = AtomicReference<String>()

    val source =
      NewFileSystemSource.createForTest(
        skillsBaseDir = tempDir.toString(),
        ioDispatcher = Dispatchers.IO,
        onScanEntry = {
          if (visited.incrementAndGet() == 1) {
            enteredFirst.complete(Unit)
            awaitIgnoringInterrupts(allowContinue)
            Thread.interrupted()
          }
        },
      )

    val job =
      launch(callerDispatcher) {
        try {
          source.listFrontmatters()
          boundaryOutcome.set("returned")
        } catch (e: CancellationException) {
          boundaryOutcome.set("cancelled")
          throw e
        }
      }

    try {
      withTimeout(5.seconds) { enteredFirst.await() }
      job.cancel()
      allowContinue.countDown()
      withTimeout(5.seconds) { job.join() }

      assertThat(visited.get()).isEqualTo(1)
      assertThat(boundaryOutcome.get()).isEqualTo("cancelled")
    } finally {
      allowContinue.countDown()
      job.cancel()
    }
  }

  @Test
  fun listResources_cancelledMidWalk_stopsEarly() = runBlocking {
    val references = (1..10).associate { i -> "file-$i.txt" to "body-$i" }
    writeSkill(baseDir = tempDir, name = "alpha", references = references)

    val visited = AtomicInteger(0)
    val enteredFirst = CompletableDeferred<Unit>()
    val allowContinue = CountDownLatch(1)
    val boundaryOutcome = AtomicReference<String>()

    val source =
      NewFileSystemSource.createForTest(
        skillsBaseDir = tempDir.toString(),
        ioDispatcher = Dispatchers.IO,
        onScanEntry = {
          if (visited.incrementAndGet() == 1) {
            enteredFirst.complete(Unit)
            awaitIgnoringInterrupts(allowContinue)
            Thread.interrupted()
          }
        },
      )

    val job =
      launch(callerDispatcher) {
        try {
          source.listResources("alpha", "references")
          boundaryOutcome.set("returned")
        } catch (e: CancellationException) {
          boundaryOutcome.set("cancelled")
          throw e
        }
      }

    try {
      withTimeout(5.seconds) { enteredFirst.await() }
      job.cancel()
      allowContinue.countDown()
      withTimeout(5.seconds) { job.join() }

      assertThat(visited.get()).isEqualTo(1)
      assertThat(boundaryOutcome.get()).isEqualTo("cancelled")
    } finally {
      allowContinue.countDown()
      job.cancel()
    }
  }

  private class ContextRecorder : ThreadContextElement<Unit> {
    override val key: CoroutineContext.Key<*> = Key

    val observations: MutableList<Pair<Thread, ContinuationInterceptor?>> =
      Collections.synchronizedList(mutableListOf())

    fun clear() = observations.clear()

    override fun updateThreadContext(context: CoroutineContext) {
      observations.add(Thread.currentThread() to context[ContinuationInterceptor])
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: Unit) {}

    private companion object Key : CoroutineContext.Key<ContextRecorder>
  }

  private fun awaitIgnoringInterrupts(latch: CountDownLatch, timeoutMs: Long = 5_000L): Boolean {
    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
      val remainingNanos = deadlineNanos - System.nanoTime()
      if (remainingNanos <= 0L) return false
      try {
        return latch.await(remainingNanos, TimeUnit.NANOSECONDS)
      } catch (_: InterruptedException) {
        // Ignore interrupt so cancellation must be observed via checkCancelled().
      }
    }
  }
}
