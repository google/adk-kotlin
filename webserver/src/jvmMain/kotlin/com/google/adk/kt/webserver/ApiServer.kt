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

@file:OptIn(ExperimentalAppInfoFeature::class)

package com.google.adk.kt.webserver

import com.google.adk.kt.VERSION
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.telemetry.TelemetryConfig
import com.google.adk.kt.webserver.models.VersionInfo
import com.google.adk.kt.webserver.routes.appInfoRoutes
import com.google.adk.kt.webserver.routes.appRoutes
import com.google.adk.kt.webserver.routes.artifactRoutes
import com.google.adk.kt.webserver.routes.installLiveWebSockets
import com.google.adk.kt.webserver.routes.isWebUiEnabled
import com.google.adk.kt.webserver.routes.liveRoutes
import com.google.adk.kt.webserver.routes.runRoutes
import com.google.adk.kt.webserver.routes.sessionRoutes
import com.google.adk.kt.webserver.routes.staticRoutes
import com.google.adk.kt.webserver.telemetry.ServerTelemetry
import io.ktor.events.EventHandler
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.util.AttributeKey
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.slf4j.event.Level

private const val STOP_GRACE_MILLIS = 1000L
private const val STOP_TIMEOUT_MILLIS = 5000L

/**
 * Short enough that the engine's stop (1 s grace, 5 s timeout by default) and then this flush
 * typically fit Cloud Run's 10 s between SIGTERM and SIGKILL.
 */
private val STOP_FLUSH_TIMEOUT = 3.seconds

private val logger = LoggerFactory.getLogger(AdkApiServer::class.java)

/**
 * The Development UI stays unmounted unless [AdkServerConfig.webUiEnabled] or the
 * `adk.web.ui.enabled` property asks for it.
 *
 * [AdkDevServer][com.google.adk.kt.webserver.dev.AdkDevServer] widens the surface with the
 * development-only endpoints. [start] and [stop] are safe to call from different threads; a [stop]
 * arriving while [start] is still binding aborts it, and a failed [start] leaves the engine
 * recorded, so call [stop] before retrying.
 */
open class AdkApiServer(protected val config: AdkServerConfig) {
  private val lifecycleLock = Any()
  private var server: EmbeddedServer<*, *>? = null

  /**
   * Installs this server's endpoint surface.
   *
   * An override replaces this body, so it must install everything the server serves. Call
   * `super.configure(application)` to add routes on top, or install a module that already contains
   * [adkApiModule] - as [AdkDevServer][com.google.adk.kt.webserver.dev.AdkDevServer] does with
   * [adkDevModule][com.google.adk.kt.webserver.dev.adkDevModule] - but not both, which fails at
   * start with a duplicate-plugin error.
   */
  protected open fun configure(application: Application) {
    val webUiEnabled = application.resolveWebUi(config)
    application.adkApiModule(config, webUiEnabled, bindHost = config.host)
    if (webUiEnabled) {
      logger.warn(
        "Serving the Development UI from the API server; its debug, evaluation and graph views " +
          "will not work. Use AdkDevServer for the full development surface."
      )
    }
  }

  /**
   * Starts the server on [AdkServerConfig.host] and [AdkServerConfig.port]; when [wait] is true,
   * blocks until the server stops. Calling it again before [stop] does nothing, even after a failed
   * start.
   */
  @JvmOverloads
  fun start(wait: Boolean = false) {
    // Released before the blocking call below, so stop() can still take it.
    val engine =
      synchronized(lifecycleLock) {
        if (server != null) return
        embeddedServer(Netty, port = config.port, host = config.host) { configure(this) }
          .also { server = it }
      }
    logger.info("{} starting on {}:{}", this::class.simpleName, config.host, config.port)
    engine.start(wait = wait)
  }

  /**
   * Stops the engine, which waits for [adkApiModule] to flush [AdkServerConfig.sessionService] and
   * buffered telemetry: up to 3 seconds more for a session flush that honors cancellation.
   */
  fun stop() {
    synchronized(lifecycleLock) {
      server?.stop(STOP_GRACE_MILLIS, STOP_TIMEOUT_MILLIS)
      server = null
    }
    logger.info("{} stopped", this::class.simpleName)
  }
}

private val REQUEST_LOGGED_KEY = AttributeKey<Unit>("AdkRequestLogged")

/**
 * Logs one line per call to [log], at WARN for a 5xx status and INFO otherwise. A 501 counts as
 * INFO, since the development endpoints answer it on purpose for features they do not implement.
 *
 * Replaces Ktor's CallLogging, which logs every call at one configured level.
 */
internal fun requestLoggingPlugin(log: (Level, String) -> Unit) =
  createApplicationPlugin("AdkRequestLogging") {
    on(ResponseSent) { call ->
      // ResponseSent fires per send; StatusPages and the engine's error fallback can send again.
      if (REQUEST_LOGGED_KEY in call.attributes) return@on
      call.attributes.put(REQUEST_LOGGED_KEY, Unit)
      val status = call.response.status()
      val level =
        if (status != null && status.value >= 500 && status != HttpStatusCode.NotImplemented) {
          Level.WARN
        } else {
          Level.INFO
        }
      log(
        level,
        "Status: $status, HTTP method: ${call.request.httpMethod.value}, URI: ${call.request.uri}",
      )
    }
  }

private val requestLogging = requestLoggingPlugin { level, message ->
  if (level == Level.WARN) logger.warn(message) else logger.info(message)
}

/**
 * Installs the ADK agent runtime (health, version, app discovery, sessions, artifacts, the run
 * endpoints including `/run_live`, and app-info when [AdkServerConfig.includeAppInfo] or the
 * `adk.app.info.enabled` property asks for it) with loopback peer and browser-origin guards,
 * installs Ktor `WebSockets` unless the application already did (install your own `WebSockets`
 * before this module, or startup fails), registers OpenTelemetry from the standard `OTEL_*`
 * settings unless the process already has one, and flushes [AdkServerConfig.sessionService] and
 * buffered telemetry when the application stops, waiting up to 3 seconds for a flush that honors
 * cancellation. Your own `WebSockets` should set `maxFrameSize` to at most 16 MiB and bound its
 * outgoing channel: Ktor reads a socket's first frames with the plugin's cap, before `/run_live`
 * sets its own.
 *
 * Set [AdkServerConfig.allowRemoteRequests] and [AdkServerConfig.allowOrigins] when serving remote
 * or cross-origin callers behind your own authentication.
 *
 * The Development UI stays unmounted unless [AdkServerConfig.webUiEnabled] or the
 * `adk.web.ui.enabled` property asks for it; the development surface is installed separately.
 *
 * Your engine decides the interface: [AdkServerConfig.host] is read by [AdkApiServer], not here.
 */
fun Application.adkApiModule(config: AdkServerConfig) {
  adkApiModule(config, bindHost = null)
}

internal fun Application.adkApiModule(config: AdkServerConfig, bindHost: String?) {
  adkApiModule(config, resolveWebUi(config), bindHost = bindHost)
}

/** [adkApiModule] with the Development UI decision already made, so it is resolved once. */
@OptIn(FrameworkInternalApi::class)
internal fun Application.adkApiModule(
  config: AdkServerConfig,
  webUiEnabled: Boolean,
  bindHost: String? = null,
) {
  val allowRemoteRequests =
    config.allowRemoteRequests ?: (bindHost != null && !isLoopbackAddress(bindHost))

  install(requestLogging)
  install(ContentNegotiation) { json(adkJson) }

  flushOnStop(config.sessionService)

  if (pluginOrNull(WebSockets) == null) {
    installLiveWebSockets()
  }

  ServerTelemetry.install(config.apiServerSpanExporter)

  // Dev UI trace views need message content, which can record PII or secrets in spans.
  TelemetryConfig.captureMessageContent = config.captureMessageContent
  if (config.captureMessageContent) {
    logger.warn(
      """
      ADK web server enabled telemetry message-content capture: prompt/response content and
      exception details (which may contain PII or secrets) will be recorded in trace spans. This is
      intended for local development only.
      """
        .trimIndent()
    )
  }

  val camelCase = resolveCamelCase(config)
  val appInfoEnabled = resolveAppInfoEnabled(config)
  routing {
    guardedAdkRoutes(
      allowRemoteRequests = allowRemoteRequests,
      allowOrigins = config.allowOrigins,
      bindHost = bindHost,
    ) {
      get("/health") { call.respond(mapOf("status" to "ok")) }
      if (!camelCase) {
        logger.warn(
          "Responses use the mixed spelling: /version emits `language_version` and the " +
            "development trace endpoints emit `span_id`. This default will change in a future " +
            "release; set camelCaseEnforced or {}=true to migrate now.",
          CAMEL_CASE_ENFORCED_PROPERTY,
        )
      }
      get("/version") {
        call.respond(
          VersionInfo.of(
            version = VERSION,
            language = "kotlin",
            languageVersion = System.getProperty("java.version") ?: "unknown",
            camelCase = camelCase,
          )
        )
      }
      appRoutes(config.servedApps)
      artifactRoutes(config.artifactService)
      liveRoutes(
        config.servedApps,
        config.sessionService,
        config.artifactService,
        config.plugins,
        avatarConfig = config.avatarConfig,
      )
      runRoutes(config.servedApps, config.sessionService, config.artifactService, config.plugins)
      sessionRoutes(config.sessionService)
      if (appInfoEnabled) {
        appInfoRoutes(config.servedApps)
      }
      if (webUiEnabled) {
        staticRoutes(this@adkApiModule)
      }
    }
  }
}

/**
 * Flushes [sessionService] when this application stops and buffered telemetry once it has stopped,
 * the two sharing [STOP_FLUSH_TIMEOUT] if the session flush honors cancellation. Ktor raises
 * [ApplicationStopping] on `stop()` and from its JVM shutdown hook, after the engine's shutdown
 * grace period, so the session flush also persists what calls cut off by the stop had buffered.
 * [ApplicationStopped] follows once those calls are cancelled and their spans have ended.
 */
private fun Application.flushOnStop(sessionService: SessionService) {
  var telemetryTimeout = STOP_FLUSH_TIMEOUT
  // Each unsubscribes, since a dev-mode reload reruns this module on the same monitor.
  monitor.subscribe(
    ApplicationStopping,
    object : EventHandler<Application> {
      override fun invoke(application: Application) {
        monitor.unsubscribe(ApplicationStopping, this)
        val sessionFlushStarted = TimeSource.Monotonic.markNow()
        try {
          flushSessionService(sessionService)
        } finally {
          telemetryTimeout = STOP_FLUSH_TIMEOUT - sessionFlushStarted.elapsedNow()
        }
      }
    },
  )
  monitor.subscribe(
    ApplicationStopped,
    object : EventHandler<Application> {
      override fun invoke(application: Application) {
        monitor.unsubscribe(ApplicationStopped, this)
        // Only here: a flush requested mid-flush returns the running one, missing later spans.
        val flush = ServerTelemetry.forceFlush()
        if (!flush.join(telemetryTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS).isDone) {
          logger.warn("Timed out flushing buffered telemetry on stop")
        }
      }
    },
  )
}

/** Flushes [sessionService], giving up after [STOP_FLUSH_TIMEOUT] if it honors cancellation. */
private fun flushSessionService(sessionService: SessionService) {
  try {
    runBlocking {
      withTimeoutOrNull(STOP_FLUSH_TIMEOUT) { sessionService.flush() }
        ?: logger.warn("Timed out flushing buffered session writes on stop")
    }
  } catch (e: Exception) {
    if (e is InterruptedException) Thread.currentThread().interrupt()
    // Type only: the message can carry session content, which a log must not.
    logger.warn("Failed to flush buffered session writes on stop: {}", e.javaClass.name)
  }
}

private fun Application.resolveWebUi(config: AdkServerConfig): Boolean =
  isWebUiEnabled(default = config.webUiEnabled ?: false)

/** Property that switches responses to the enforced camelCase spelling. */
internal const val CAMEL_CASE_ENFORCED_PROPERTY = "adk.wire.camelcase.enforced"

/**
 * Whether responses use the enforced camelCase spelling: the property first, then the Ktor config,
 * then [AdkServerConfig], else the pre-enforced spelling so the Development UI keeps working.
 *
 * The property deliberately beats an explicit setting, as it does for the Development UI: when this
 * default moves, a deployment whose code pins the wrong value needs a lever that does not require a
 * rebuild. Moving the default is a one-line change here.
 */
internal fun Application.resolveCamelCase(config: AdkServerConfig): Boolean =
  settingOrNull(CAMEL_CASE_ENFORCED_PROPERTY, System.getProperty(CAMEL_CASE_ENFORCED_PROPERTY))
    ?: settingOrNull(
      CAMEL_CASE_ENFORCED_PROPERTY,
      environment.config.propertyOrNull(CAMEL_CASE_ENFORCED_PROPERTY)?.getString(),
    )
    ?: config.camelCaseEnforced
    ?: false

/** Parses one configured value of [property]; null when absent or not a boolean, warning then. */
private fun settingOrNull(property: String, raw: String?): Boolean? {
  if (raw == null) return null
  return raw.trim().lowercase().toBooleanStrictOrNull().also {
    if (it == null) {
      logger.warn("Ignoring a non-boolean {}: \"{}\"", property, raw.trim())
    }
  }
}

/** Property that mounts `/apps/{appName}/app-info`. */
internal const val APP_INFO_ENABLED_PROPERTY = "adk.app.info.enabled"

/**
 * Whether `/apps/{appName}/app-info` is mounted: the property first, then the Ktor config, then
 * [AdkServerConfig], else off.
 *
 * The property beats an explicit setting, as it does for the Development UI and the camelCase
 * spelling: the endpoint reports every agent's instruction and tools, so a deployment that needs it
 * off needs a lever that does not require a rebuild.
 */
internal fun Application.resolveAppInfoEnabled(config: AdkServerConfig): Boolean =
  settingOrNull(APP_INFO_ENABLED_PROPERTY, System.getProperty(APP_INFO_ENABLED_PROPERTY))
    ?: settingOrNull(
      APP_INFO_ENABLED_PROPERTY,
      environment.config.propertyOrNull(APP_INFO_ENABLED_PROPERTY)?.getString(),
    )
    ?: config.includeAppInfo
    ?: false
