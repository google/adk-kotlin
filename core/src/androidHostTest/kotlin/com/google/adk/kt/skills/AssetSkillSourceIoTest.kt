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

import android.content.Context
import android.content.res.AssetManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@RunWith(AndroidJUnit4::class)
class AssetSkillSourceIoTest {

  private lateinit var context: Context
  private lateinit var realAssets: AssetManager
  private lateinit var callerExecutor: ExecutorService
  private lateinit var callerDispatcher: CoroutineDispatcher
  private lateinit var callerThread: Thread

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    realAssets = context.assets
    callerExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "simulated-android-main").apply { isDaemon = true }
    }
    callerDispatcher = callerExecutor.asCoroutineDispatcher()
    callerThread = runBlocking(callerDispatcher) { Thread.currentThread() }
  }

  @After
  fun tearDown() {
    callerExecutor.shutdownNow()
  }

  @Test
  fun allMethods_invokeAssetManagerOffCallerThread() {
    val observedThreads = Collections.synchronizedList(mutableListOf<Thread>())
    val wrappedAssets = mock<AssetManager>()
    whenever(wrappedAssets.list(any())).thenAnswer { invocation ->
      observedThreads.add(Thread.currentThread())
      realAssets.list(invocation.getArgument(0))
    }
    whenever(wrappedAssets.open(any())).thenAnswer { invocation ->
      observedThreads.add(Thread.currentThread())
      realAssets.open(invocation.getArgument(0))
    }

    val listingSource = AssetSkillSource(wrappedAssets, skillsBaseDir = "skills-for-listing")
    val skillSource = AssetSkillSource(wrappedAssets, skillsBaseDir = "skills")

    fun <T> verifyOffCallerThread(invoke: suspend () -> T): T {
      observedThreads.clear()
      val result = runBlocking(callerDispatcher) { withTimeout(30.seconds) { invoke() } }
      assertThat(observedThreads).isNotEmpty()
      assertThat(observedThreads).doesNotContain(callerThread)
      return result
    }

    assertThat(
        verifyOffCallerThread { listingSource.listFrontmatters().getOrThrow() }.map { it.name }
      )
      .containsExactly("skill1", "skill2")
    assertThat(
        verifyOffCallerThread {
          skillSource.listResources("valid-skill", "references").getOrThrow()
        }
      )
      .containsExactly("references/file1.txt", "references/file2.txt", "references/sub/nested.txt")
    assertThat(
        verifyOffCallerThread { skillSource.loadFrontmatter("valid-skill").getOrThrow() }.name
      )
      .isEqualTo("valid-skill")
    assertThat(verifyOffCallerThread { skillSource.loadInstructions("valid-skill").getOrThrow() })
      .isEqualTo("Instructions for valid-skill")
    assertThat(
        verifyOffCallerThread {
            skillSource.loadResource("valid-skill", "references/file1.txt").getOrThrow()
          }
          .decodeToString()
      )
      .isEqualTo("content1")
  }

  @Test
  fun fromContext_allMethods_offloadToDispatchersIo() {
    val listingSource = AssetSkillSource.fromContext(context, skillsBaseDir = "skills-for-listing")
    val skillSource = AssetSkillSource.fromContext(context, skillsBaseDir = "skills")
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

    assertThat(verifyOffloaded { listingSource.listFrontmatters().getOrThrow() }.map { it.name })
      .containsExactly("skill1", "skill2")
    assertThat(
        verifyOffloaded { skillSource.listResources("valid-skill", "references").getOrThrow() }
      )
      .containsExactly("references/file1.txt", "references/file2.txt", "references/sub/nested.txt")
    assertThat(verifyOffloaded { skillSource.loadFrontmatter("valid-skill").getOrThrow() }.name)
      .isEqualTo("valid-skill")
    assertThat(verifyOffloaded { skillSource.loadInstructions("valid-skill").getOrThrow() })
      .isEqualTo("Instructions for valid-skill")
    assertThat(
        verifyOffloaded {
            skillSource.loadResource("valid-skill", "references/file1.txt").getOrThrow()
          }
          .decodeToString()
      )
      .isEqualTo("content1")
  }

  @Test
  fun listFrontmatters_slowAssetManager_doesNotBlockCallerThread() {
    val ioEntered = CompletableDeferred<Unit>()
    val releaseIo = CountDownLatch(1)
    val mockAssets = mock<AssetManager>()
    whenever(mockAssets.list("skills")).thenAnswer {
      ioEntered.complete(Unit)
      releaseIo.await(5, TimeUnit.SECONDS)
      arrayOf("skill1")
    }
    whenever(mockAssets.list("skills/skill1")).thenReturn(arrayOf("SKILL.md"))
    whenever(mockAssets.open("skills/skill1/SKILL.md")).thenAnswer {
      ByteArrayInputStream(skillMd("skill1").toByteArray())
    }

    val source = AssetSkillSource(mockAssets, skillsBaseDir = "skills")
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
          assertThat(frontmatters.map { it.name }).containsExactly("skill1")
        }
      }
    } finally {
      releaseIo.countDown()
    }
  }

  @Test
  fun listFrontmatters_cancelledDuringRootList_stopsBeforeListingSkills() = runBlocking {
    val descendantPaths = (1..10).map { "skill-$it/SKILL.md" }.toTypedArray()
    val childListCalls = AtomicInteger(0)
    val openCalls = AtomicInteger(0)
    val enteredRoot = CompletableDeferred<Unit>()
    val allowContinue = CountDownLatch(1)
    val boundaryOutcome = AtomicReference<String>()

    val mockAssets = mock<AssetManager>()
    whenever(mockAssets.list(any())).thenAnswer { invocation ->
      val path = invocation.getArgument<String>(0)
      if (path == "skills") {
        enteredRoot.complete(Unit)
        awaitIgnoringInterrupts(allowContinue)
        Thread.interrupted()
        descendantPaths
      } else {
        childListCalls.incrementAndGet()
        arrayOf("SKILL.md")
      }
    }
    whenever(mockAssets.open(any())).thenAnswer { invocation ->
      openCalls.incrementAndGet()
      val path = invocation.getArgument<String>(0)
      val name = path.removePrefix("skills/").substringBefore('/')
      ByteArrayInputStream(skillMd(name).toByteArray())
    }

    val source = AssetSkillSource(mockAssets, skillsBaseDir = "skills")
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
      withTimeout(30.seconds) { enteredRoot.await() }
      job.cancel()
      allowContinue.countDown()
      withTimeout(30.seconds) { job.join() }

      assertThat(childListCalls.get()).isEqualTo(0)
      assertThat(openCalls.get()).isEqualTo(0)
      assertThat(boundaryOutcome.get()).isEqualTo("cancelled")
    } finally {
      allowContinue.countDown()
      job.cancel()
    }
  }

  @Test
  fun listFrontmatters_cancelledMidScan_stopsEarly() = runBlocking {
    val skillNames = (1..10).map { "skill-$it" }.toTypedArray()
    val skillListCalls = AtomicInteger(0)
    val openCalls = AtomicInteger(0)
    val enteredFirst = CompletableDeferred<Unit>()
    val allowContinue = CountDownLatch(1)
    val boundaryOutcome = AtomicReference<String>()

    val mockAssets = mock<AssetManager>()
    whenever(mockAssets.list(any())).thenAnswer { invocation ->
      val path = invocation.getArgument<String>(0)
      if (path == "skills") {
        skillNames
      } else {
        if (skillListCalls.incrementAndGet() == 1) {
          enteredFirst.complete(Unit)
          awaitIgnoringInterrupts(allowContinue)
          Thread.interrupted()
        }
        arrayOf("SKILL.md")
      }
    }
    whenever(mockAssets.open(any())).thenAnswer { invocation ->
      openCalls.incrementAndGet()
      val path = invocation.getArgument<String>(0)
      val name = path.removePrefix("skills/").substringBefore('/')
      ByteArrayInputStream(skillMd(name).toByteArray())
    }

    val source = AssetSkillSource(mockAssets, skillsBaseDir = "skills")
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

      assertThat(skillListCalls.get()).isEqualTo(1)
      assertThat(openCalls.get()).isEqualTo(0)
      assertThat(boundaryOutcome.get()).isEqualTo("cancelled")
    } finally {
      allowContinue.countDown()
      job.cancel()
    }
  }

  @Test
  fun listResources_cancelledMidWalk_stopsEarly() = runBlocking {
    val fileNames = (1..10).map { "file-$it.txt" }.toTypedArray()
    val childListCalls = AtomicInteger(0)
    val openedPaths = Collections.synchronizedList(mutableListOf<String>())
    val enteredFirst = CompletableDeferred<Unit>()
    val allowContinue = CountDownLatch(1)
    val boundaryOutcome = AtomicReference<String>()

    val mockAssets = mock<AssetManager>()
    whenever(mockAssets.list(any())).thenAnswer { invocation ->
      when (val path = invocation.getArgument<String>(0)) {
        "skills" -> arrayOf("my-skill")
        "skills/my-skill" -> arrayOf("SKILL.md", "references")
        "skills/my-skill/references" -> fileNames
        else -> {
          if (path.startsWith("skills/my-skill/references/file-")) {
            if (childListCalls.incrementAndGet() == 1) {
              enteredFirst.complete(Unit)
              awaitIgnoringInterrupts(allowContinue)
              Thread.interrupted()
            }
          }
          emptyArray()
        }
      }
    }
    whenever(mockAssets.open(any())).thenAnswer { invocation ->
      val path = invocation.getArgument<String>(0)
      openedPaths.add(path)
      when {
        path == "skills/my-skill/SKILL.md" ->
          ByteArrayInputStream(skillMd("my-skill").toByteArray())
        path.startsWith("skills/my-skill/references/file-") ->
          ByteArrayInputStream("resource-body".toByteArray())
        else -> throw FileNotFoundException(path)
      }
    }

    val source = AssetSkillSource(mockAssets, skillsBaseDir = "skills")
    val job =
      launch(callerDispatcher) {
        try {
          source.listResources("my-skill", "references")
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

      assertThat(childListCalls.get()).isEqualTo(1)
      assertThat(openedPaths.none { it.contains("/references/file-") }).isTrue()
      assertThat(boundaryOutcome.get()).isEqualTo("cancelled")
    } finally {
      allowContinue.countDown()
      job.cancel()
    }
  }

  private fun skillMd(name: String): String =
    "---\nname: $name\ndescription: Description for $name\n---\nInstructions for $name\n"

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
