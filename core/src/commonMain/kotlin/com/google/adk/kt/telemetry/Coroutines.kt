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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * Executes [block] within a new [Span], installing the span on the coroutine context via
 * `withContext` so nested OpenTelemetry instrumentation sees it as the active parent.
 *
 * **Do not call from inside `flow { }`.** The internal `withContext` switch violates Kotlin's flow
 * context-preservation invariant if [block] calls `emit`. For flow tracing use [Flow.trace] or
 * [tracedFlow]; for non-suspending code use [inSpan].
 */
internal suspend fun <T> withSpan(
  name: String,
  builder: SpanBuilder.() -> Unit = {},
  block: suspend CoroutineScope.(Span) -> T,
): T {
  val spanBuilder = Telemetry.tracer.spanBuilder(name)
  spanBuilder.apply(builder)
  val span = spanBuilder.startSpan()

  return try {
    withContext(Telemetry.tracer.contextWithSpan(span).asContextElement()) { block(span) }
  } catch (e: Throwable) {
    if (isFailure(e)) {
      span.recordFailure(e)
    }
    throw e
  } finally {
    span.end()
  }
}

/**
 * Runs [block], such as a user's callback, with [spanContext] current, or else the span on the
 * coroutine context. A flow that resumed from a suspended emit can have left another span current.
 */
internal suspend fun <T> withCoroutineSpanCurrent(
  spanContext: TelemetryContextElement? = null,
  block: suspend () -> T,
): T {
  val context = currentCoroutineContext()
  // withContext throws in a cancelled coroutine, so run the callbacks without the switch.
  if (!context.isActive) return block()
  val switchTo =
    spanContext
      ?: staleThreadContext(context[TelemetryContextElement])?.asContextElement()
      ?: return block()
  return withContext(switchTo) { block() }
}

/**
 * Executes the given [block] within a new [Span] synchronously.
 *
 * This function handles span lifecycle for non-suspending code: starting the span, recording any
 * exceptions, and ensuring the span is ended.
 *
 * @param name the name of the new span.
 * @param builder a lambda to configure the [SpanBuilder] before starting the span.
 * @param block the block of code to execute within the span.
 */
internal inline fun <T> inSpan(
  name: String,
  builder: SpanBuilder.() -> Unit = {},
  block: (Span) -> T,
): T {
  val spanBuilder = Telemetry.tracer.spanBuilder(name)
  spanBuilder.apply(builder)
  val span = spanBuilder.startSpan()
  val context = Telemetry.tracer.contextWithSpan(span)
  val scope = context.attach()

  return try {
    block(span)
  } catch (e: Throwable) {
    if (isFailure(e)) {
      span.recordFailure(e)
    }
    throw e
  } finally {
    context.detach(scope)
    span.end()
  }
}

/**
 * An operator that creates a new [Span] around the collection of the given [Flow].
 *
 * This function handles the span lifecycle for a flow: starting the span when collection begins,
 * applying it to the contextual execution of the upstream flow, recording the flow's own failure
 * but not the collector's, and ensuring the span is ended when collection finishes.
 *
 * The collector sees its own thread context while it handles each value, as in Python ADK's
 * `stream_in_scope`.
 *
 * @param name the name of the new span.
 * @param parent optional explicit parent context. When provided, the span is parented to it (e.g.
 *   the caller's ambient span captured at an entry point) so the resulting trace joins the caller's
 *   trace. When null, the span takes its parent as [parentInCoroutine] chooses.
 * @param restoresContextAtEnd whether the span roots a run, such as a runner's invocation, whose
 *   collector also gets its thread context back when the run ends, even nested inside ADK.
 * @param builder a lambda to configure the [SpanBuilder] before starting the span.
 */
internal fun <T> Flow<T>.trace(
  name: String,
  parent: TelemetryContext? = null,
  restoresContextAtEnd: Boolean = false,
  builder: SpanBuilder.() -> Unit = {},
): Flow<T> = flow {
  val collectorElement = currentCoroutineContext()[TelemetryContextElement]
  val traced = traceWithParent(name, parent ?: collectorElement?.let(::parentInCoroutine), builder)
  val collectorContext = collectorElement?.context ?: Telemetry.tracer.currentContext()
  try {
    // Without an element, the collector would keep whatever thread context ADK left.
    emitAll(
      if (collectorElement != null) traced else traced.flowOn(collectorContext.asContextElement())
    )
  } finally {
    // A resumed ADK coroutine's span stays current until its task ends, so end the task.
    if (restoresContextAtEnd && threadAdkSpanDiffersFrom(collectorContext)) {
      withContext(NonCancellable) { yield() }
    }
  }
}

private fun <T> Flow<T>.traceWithParent(
  name: String,
  parent: TelemetryContext?,
  builder: SpanBuilder.() -> Unit,
): Flow<T> = flow {
  val spanBuilder = Telemetry.tracer.spanBuilder(name)
  parent?.let { spanBuilder.setParent(it) }
  spanBuilder.apply(builder)
  val span = spanBuilder.startSpan()

  // A failure of the collector handling a value is not this span's own, as in Python ADK.
  var callerStop: Throwable? = null
  try {
    // We use flowOn to inject the span into the upstream coroutine context safely,
    // honoring Kotlin's Flow context preservation invariants without affecting the
    // downstream emission context.
    this@traceWithParent.flowOn(Telemetry.tracer.contextWithSpan(span).asContextElement()).collect {
      try {
        emit(it)
      } catch (e: Throwable) {
        callerStop = e
        throw e
      }
    }
  } catch (e: Throwable) {
    if (isFailure(e) && !e.isCollectorFailure(callerStop)) span.recordFailure(e)
    throw e
  } finally {
    span.end()
  }
}

/**
 * Builds a [Flow] whose emissions are traced by a new [Span], with synchronous backpressure: every
 * `emit` inside [block] suspends until the downstream collector has fully processed the value.
 *
 * [block] receives the [Span] and a [TelemetryContextElement] to apply via `.flowOn(spanContext)`
 * to upstream sub-flows; wrapping `emit` in `withContext(spanContext)` would re-introduce the
 * flow-invariant problem [withSpan] has. The span's parent is the span on the coroutine context
 * when there is one, else the thread's current context.
 *
 * @param isOwnFailure whether the given failure escaping [block] is the span's own, which the span
 *   records; it records nothing for any other, as Python ADK does.
 */
internal fun <T> tracedFlow(
  name: String,
  builder: SpanBuilder.() -> Unit = {},
  isOwnFailure: (Throwable) -> Boolean,
  block: suspend FlowCollector<T>.(span: Span, spanContext: TelemetryContextElement) -> Unit,
): Flow<T> = flow {
  val spanBuilder = Telemetry.tracer.spanBuilder(name)
  // After a suspended emit, the thread's context can still hold the collector's span.
  currentCoroutineContext()[TelemetryContextElement]?.let { spanBuilder.setParent(it.context) }
  spanBuilder.apply(builder)
  val span = spanBuilder.startSpan()
  val spanContext = Telemetry.tracer.contextWithSpan(span).asContextElement()

  try {
    block(span, spanContext)
  } catch (e: Throwable) {
    if (isFailure(e) && isOwnFailure(e)) span.recordFailure(e)
    throw e
  } finally {
    span.end()
  }
}
