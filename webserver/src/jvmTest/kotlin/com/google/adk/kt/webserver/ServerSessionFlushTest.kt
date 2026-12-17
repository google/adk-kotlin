/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.kt.webserver

import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionException
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.webserver.telemetry.ApiServerSpanExporter
import com.google.adk.kt.webserver.telemetry.OtlpReceiver
import com.google.adk.kt.webserver.telemetry.ServerTelemetry
import com.google.adk.kt.webserver.telemetry.withSystemProperties
import com.google.common.truth.Truth.assertThat
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.application.install
import io.ktor.server.testing.testApplication
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.util.Collections
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/** Covers when the server flushes its session service and telemetry outside a run. */
@RunWith(JUnit4::class)
class ServerSessionFlushTest {

  @Test
  fun createSessionWithEvents_flushesTheSessionBeforeResponding() {
    val sessionService = RecordingSessionService()

    testApplication {
      application {
        adkApiModule(testConfig(sessionService))
        recordResponsesIn(sessionService.calls)
      }

      val response =
        client.post("/apps/mock-agent/users/u/sessions") {
          jsonBody("""{"sessionId":"s1","events":[$USER_EVENT,$MODEL_EVENT]}""")
        }

      assertThat(response.status).isEqualTo(HttpStatusCode.OK)
      assertThat(sessionService.calls)
        .containsExactly("append", "append", "flush:s1", "respond")
        .inOrder()
    }
  }

  @Test
  fun createSessionWithEventsAndNoId_flushesTheGeneratedSession() {
    val sessionService = RecordingSessionService()

    testApplication {
      application { adkApiModule(testConfig(sessionService)) }

      val response =
        client.post("/apps/mock-agent/users/u/sessions") {
          jsonBody("""{"events":[$USER_EVENT]}""")
        }

      assertThat(response.status).isEqualTo(HttpStatusCode.OK)
      val created = sessionService.listSessions("mock-agent", "u").sessions.single()
      assertThat(sessionService.calls)
        .containsExactly("append", "flush:${created.key.id}")
        .inOrder()
    }
  }

  @Test
  fun createSessionByPathWithEvents_flushesTheSessionBeforeResponding() {
    val sessionService = RecordingSessionService()

    testApplication {
      application {
        adkApiModule(testConfig(sessionService))
        recordResponsesIn(sessionService.calls)
      }

      val response =
        client.post("/apps/mock-agent/users/u/sessions/s1") {
          jsonBody("""{"events":[$USER_EVENT]}""")
        }

      assertThat(response.status).isEqualTo(HttpStatusCode.OK)
      assertThat(sessionService.calls).containsExactly("append", "flush:s1", "respond").inOrder()
    }
  }

  @Test
  fun createSessionWithEvents_flushFails_failsTheRequest() {
    val sessionService =
      RecordingSessionService(onFlush = { throw SessionException("flush failed") })

    testApplication {
      application { adkApiModule(testConfig(sessionService)) }

      val response =
        client.post("/apps/mock-agent/users/u/sessions") {
          jsonBody("""{"sessionId":"s3","events":[$USER_EVENT]}""")
        }

      // No StatusPages is installed, so the engine returns a 500 for the failure.
      assertThat(response.status).isEqualTo(HttpStatusCode.InternalServerError)
      assertThat(sessionService.calls).containsExactly("append", "flush:s3").inOrder()
    }
  }

  @Test
  fun createSessionWithoutEvents_doesNotFlush() {
    val sessionService = RecordingSessionService()

    testApplication {
      application { adkApiModule(testConfig(sessionService)) }

      val response =
        client.post("/apps/mock-agent/users/u/sessions") { jsonBody("""{"sessionId":"s2"}""") }

      assertThat(response.status).isEqualTo(HttpStatusCode.OK)
      assertThat(sessionService.calls).isEmpty()
    }
  }

  @Test
  fun updateSession_flushesTheSessionBeforeResponding() {
    val sessionService = RecordingSessionService()

    testApplication {
      application {
        adkApiModule(testConfig(sessionService))
        recordResponsesIn(sessionService.calls)
      }
      client.post("/apps/mock-agent/users/u/sessions/s1")
      sessionService.calls.clear()

      val response =
        client.patch("/apps/mock-agent/users/u/sessions/s1") {
          jsonBody("""{"stateDelta":{"k":"v"}}""")
        }

      assertThat(response.status).isEqualTo(HttpStatusCode.OK)
      assertThat(sessionService.calls).containsExactly("append", "flush:s1", "respond").inOrder()
    }
  }

  @Test
  fun updateSession_flushFails_answersAFixedErrorAndLogsOnlyItsType() {
    val sessionService =
      RecordingSessionService(onFlush = { throw SessionException("store-details-sentinel") })

    val log = captureStandardError {
      testApplication {
        application { adkApiModule(testConfig(sessionService)) }
        client.post("/apps/mock-agent/users/u/sessions/s1")

        val response =
          client.patch("/apps/mock-agent/users/u/sessions/s1") {
            jsonBody("""{"stateDelta":{"k":"v"}}""")
          }

        assertThat(response.status).isEqualTo(HttpStatusCode.InternalServerError)
        assertThat(response.bodyAsText()).isEqualTo("Session could not be updated")
      }
    }

    assertThat(log).contains("Updating the session failed: SessionException")
    assertThat(log).doesNotContain("store-details-sentinel")
  }

  @Test
  fun applicationStop_flushesEverySession() {
    val sessionService = RecordingSessionService()

    testApplication { application { adkApiModule(testConfig(sessionService)) } }

    assertThat(sessionService.calls).containsExactly("flush:all")
  }

  @Test
  fun applicationStop_unsubscribesTheFlush() {
    val sessionService = RecordingSessionService()
    lateinit var stopped: Application

    testApplication {
      application {
        adkApiModule(testConfig(sessionService))
        stopped = this
      }
    }
    // A dev-mode reload keeps the monitor, so a later stop on it must not flush this service again.
    stopped.monitor.raise(ApplicationStopping, stopped)

    assertThat(sessionService.calls).containsExactly("flush:all")
  }

  @Test
  fun applicationStop_flushFails_logsOnlyTheFailureType() {
    val sessionService =
      RecordingSessionService(onFlush = { throw IllegalStateException("store down") })

    val log = captureStandardError {
      testApplication { application { adkApiModule(testConfig(sessionService)) } }
    }

    assertThat(sessionService.calls).containsExactly("flush:all")
    assertThat(log)
      .contains("Failed to flush buffered session writes on stop: java.lang.IllegalStateException")
    assertThat(log).doesNotContain("store down")
  }

  @Test(timeout = 20_000)
  fun applicationStop_flushHangs_stopsAfterTheTimeout() {
    val sessionService = RecordingSessionService(onFlush = { awaitCancellation() })
    lateinit var stopStarted: TimeMark

    val log = captureStandardError {
      testApplication {
        application { adkApiModule(testConfig(sessionService)) }
        startApplication()
        stopStarted = TimeSource.Monotonic.markNow()
      }
    }

    val stopTime = stopStarted.elapsedNow()
    assertThat(sessionService.calls).containsExactly("flush:all")
    assertThat(stopTime).isAtLeast(3.seconds)
    assertThat(stopTime).isLessThan(10.seconds)
    assertThat(log).contains("Timed out flushing buffered session writes on stop")
  }

  @Test(timeout = 20_000)
  fun applicationStop_telemetryFlushHangs_stopsAfterTheTimeout() {
    withHangingTelemetry {
      lateinit var stopStarted: TimeMark

      val log = captureStandardError {
        testApplication {
          application { adkApiModule(testConfig(RecordingSessionService())) }
          startApplication()
          stopStarted = TimeSource.Monotonic.markNow()
        }
      }

      val stopTime = stopStarted.elapsedNow()
      assertThat(stopTime).isAtLeast(3.seconds)
      assertThat(stopTime).isLessThan(10.seconds)
      assertThat(log).contains("Timed out flushing buffered telemetry on stop")
    }
  }

  @Test(timeout = 20_000)
  fun applicationStop_bothFlushesHang_shareTheTimeout() {
    val sessionService = RecordingSessionService(onFlush = { awaitCancellation() })
    withHangingTelemetry {
      lateinit var stopStarted: TimeMark

      val log = captureStandardError {
        testApplication {
          application { adkApiModule(testConfig(sessionService)) }
          startApplication()
          stopStarted = TimeSource.Monotonic.markNow()
        }
      }

      // Two separate timeouts would take at least 6 s.
      val stopTime = stopStarted.elapsedNow()
      assertThat(stopTime).isAtLeast(3.seconds)
      assertThat(stopTime).isLessThan(5.seconds)
      assertThat(log).contains("Timed out flushing buffered session writes on stop")
      assertThat(log).contains("Timed out flushing buffered telemetry on stop")
    }
  }

  @Test(timeout = 20_000)
  fun applicationStop_unsubscribesTheTelemetryFlush() {
    withHangingTelemetry {
      lateinit var stopped: Application
      testApplication {
        application {
          adkApiModule(testConfig(RecordingSessionService()))
          stopped = this
        }
      }

      // A dev-mode reload keeps the monitor, so a later stop on it must not flush telemetry again.
      val log = captureStandardError { stopped.monitor.raise(ApplicationStopped, stopped) }

      assertThat(log).doesNotContain("Timed out flushing buffered telemetry on stop")
    }
  }

  @Test(timeout = 20_000)
  fun applicationStop_exportsSpansThatEndDuringTheStop() {
    OtlpReceiver().use { receiver ->
      ServerTelemetry.resetForTest()
      try {
        withSystemProperties(
          "otel.exporter.otlp.traces.endpoint" to "${receiver.endpoint}/v1/traces"
        ) {
          testApplication {
            application {
              adkApiModule(testConfig(RecordingSessionService()))
              // Ends a span after the module's stopping handler, like a call the stop cancels.
              monitor.subscribe(ApplicationStopping) { emitSpan("during-stop") }
            }
            startApplication()
            emitSpan("before-stop")
          }
        }

        assertThat(receiver.received("before-stop")).isTrue()
        assertThat(receiver.received("during-stop")).isTrue()
      } finally {
        ServerTelemetry.resetForTest()
      }
    }
  }

  /** Runs [block] with telemetry whose every flush waits on a span export that never finishes. */
  private fun withHangingTelemetry(block: () -> Unit) {
    val pendingExport = CompletableResultCode()
    val hangingExporter =
      object : SpanExporter {
        override fun export(spans: Collection<SpanData>) = pendingExport

        override fun flush() = CompletableResultCode.ofSuccess()

        override fun shutdown() = CompletableResultCode.ofSuccess()
      }
    ServerTelemetry.resetForTest()
    try {
      // The server reuses this installation instead of installing its own.
      ServerTelemetry.install(hangingExporter)
      emitSpan("pending")
      block()
    } finally {
      pendingExport.succeed()
      ServerTelemetry.resetForTest()
    }
  }

  private fun emitSpan(name: String) {
    GlobalOpenTelemetry.getTracer("test").spanBuilder(name).startSpan().end()
  }

  /** Records each sent response in [calls], so a test can see whether a flush came before it. */
  private fun Application.recordResponsesIn(calls: MutableList<String>) {
    install(createApplicationPlugin("RecordResponses") { on(ResponseSent) { calls += "respond" } })
  }

  private fun testConfig(sessionService: SessionService) =
    AdkServerConfig(
      appLoader = FakeAppLoader(),
      sessionService = sessionService,
      artifactService = FakeArtifactService(),
      apiServerSpanExporter = ApiServerSpanExporter(),
    )

  private companion object {
    const val USER_EVENT = """{"author":"user","content":{"role":"user","parts":[{"text":"hi"}]}}"""
    const val MODEL_EVENT =
      """{"author":"mock-agent","content":{"role":"model","parts":[{"text":"hello"}]}}"""
  }
}

/**
 * An [InMemorySessionService] that records appends and flushes in [calls], and runs [onFlush] on
 * each flush.
 */
internal class RecordingSessionService(
  private val onFlush: suspend () -> Unit = {},
  private val delegate: SessionService = InMemorySessionService(),
) : SessionService by delegate {
  val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

  override suspend fun appendEvent(session: Session, event: Event): Event {
    calls += "append"
    return delegate.appendEvent(session, event)
  }

  override suspend fun flush(key: SessionKey?) {
    calls += if (key == null) "flush:all" else "flush:${key.id}"
    onFlush()
  }
}
