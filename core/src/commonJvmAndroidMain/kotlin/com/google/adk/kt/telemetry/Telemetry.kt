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
package com.google.adk.kt.telemetry

import com.google.adk.kt.VERSION
import com.google.adk.kt.telemetry.otel.OtelTelemetryContext
import com.google.adk.kt.telemetry.otel.OtelTracer
import com.google.adk.kt.telemetry.otel.OtelTracer.Companion.ADK_SPAN
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.trace.Span as OpenTelemetrySpan
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey
import java.lang.ThreadLocal

/**
 * Resolves the default [Tracer] shared by the JVM and Android platforms.
 *
 * This relies on [GlobalOpenTelemetry] to provide the underlying tracer. It is expected that the
 * host application using this library (e.g., via a Java Agent, the OpenTelemetry Android SDK, or
 * explicit OpenTelemetry SDK initialization) will have configured the global OpenTelemetry
 * instance. If unconfigured, this safely defaults to a No-Op tracer provided by OpenTelemetry,
 * preventing any crashes or side effects.
 *
 * Emitted spans carry the `gcp.vertex.agent` instrumentation scope name and the ADK library
 * [VERSION].
 */
internal actual fun defaultTracer(): Tracer =
  OtelTracer(
    GlobalOpenTelemetry.getTracerProvider()
      .tracerBuilder(TelemetryAttributes.SYSTEM_GCP_VERTEX_AGENT)
      .setInstrumentationVersion(VERSION)
      .build()
  )

/** The [markedInWorkflow] mark, which derived OpenTelemetry contexts keep. */
private val IN_WORKFLOW: ContextKey<Boolean> = ContextKey.named("adk-in-workflow")

internal actual fun markedInWorkflow(context: TelemetryContext): TelemetryContext {
  val otelContext = (context as? OtelTelemetryContext)?.otelContext ?: return context
  return OtelTelemetryContext(otelContext.with(IN_WORKFLOW, true))
}

internal actual fun isMarkedInWorkflow(context: TelemetryContext): Boolean =
  (context as? OtelTelemetryContext)?.otelContext?.get(IN_WORKFLOW) == true

/** Captures the ambient OpenTelemetry [Context] (the host's active span, if any) on this thread. */
internal actual fun currentTelemetryContext(): TelemetryContext =
  OtelTelemetryContext(Context.current())

internal actual fun parentInCoroutine(element: TelemetryContextElement): TelemetryContext? {
  val context = element.context
  val elementContext = (context as? OtelTelemetryContext)?.otelContext ?: return context
  return if (threadHoldsAdkSpanOf(elementContext)) null else context
}

internal actual fun threadAdkSpanDiffersFrom(context: TelemetryContext): Boolean {
  val otelContext = (context as? OtelTelemetryContext)?.otelContext ?: return false
  return !threadHoldsAdkSpanOf(otelContext)
}

/** Whether the thread's context has the same innermost ADK span as [context], or both have none. */
private fun threadHoldsAdkSpanOf(context: Context): Boolean =
  Context.current().get(ADK_SPAN) === context.get(ADK_SPAN)

internal actual fun staleThreadContext(element: TelemetryContextElement?): TelemetryContext? {
  val context = element?.context as? OtelTelemetryContext ?: return null
  if (context.otelContext.get(ADK_SPAN) == null) return null
  return parentInCoroutine(element)
}

/**
 * The telemetry for a child that this thread starts in a node run with [nodeTelemetry], or `null`
 * to keep this thread's context. A thread that holds a valid span keeps it; one with an empty
 * context gets [nodeTelemetry], and one with other entries, such as baggage, gets them plus the
 * node's ADK span.
 */
internal fun childTelemetryOrNull(
  nodeTelemetry: TelemetryContextElement?
): TelemetryContextElement? {
  val current = Context.current()
  if (OpenTelemetrySpan.fromContext(current).spanContext.isValid) return null
  if (current == Context.root()) return nodeTelemetry
  val nodeContext = (nodeTelemetry?.context as? OtelTelemetryContext)?.otelContext ?: return null
  val adkSpan = nodeContext.get(ADK_SPAN) ?: return null
  val withSpan = current.with(OpenTelemetrySpan.fromContext(nodeContext)).with(ADK_SPAN, adkSpan)
  // The node's workflow mark rides along too, so a workflow started there is still nested.
  val withMark =
    if (nodeContext.get(IN_WORKFLOW) == true) withSpan.with(IN_WORKFLOW, true) else withSpan
  return OtelTelemetryContext(withMark).asContextElement()
}

private val testTracerOverride = ThreadLocal<Tracer>()

internal actual fun internalSetTestTracer(tracer: Tracer) {
  testTracerOverride.set(tracer)
}

internal actual fun getTestTracer(): Tracer? = testTracerOverride.get()

internal actual fun internalResetTestTracer() {
  testTracerOverride.remove()
}
