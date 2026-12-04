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

import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.LiveRequest
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Requiredness
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.events.Event
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Behavior
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.FunctionResponseScheduling
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type as JavaType
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import java.util.concurrent.CompletionStage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.future.await
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.asPublisher
import org.reactivestreams.Publisher

/**
 * Builds a [BaseTool] from a [Tool]-annotated Java method, on the JVM only, for javac-only modules;
 * prefer the KSP `@Tool` path whenever the code is built with the Kotlin compiler, which processes
 * `.java` sources too. It reads the same [Tool]/[Param] annotations, including
 * [Tool.requireConfirmation], relying on [Param.name]/[Param.required] because Java retains neither
 * parameter names nor nullability; every parameter needs [Param] except one [Context] or
 * [ToolContext] and one `Publisher<LiveRequest>` (or `Publisher<? extends LiveRequest>`), which
 * carries [ToolContext.liveRequests]. Like a KSP tool, the method runs in the calling coroutine and
 * keeps its context (such as MDC), so run blocking methods on a dispatcher meant for blocking work,
 * such as [PublisherRunner.runAsync]'s default; a returned [Publisher] streams unless annotated
 * with [SingleResult], and a returned [CompletionStage] is awaited as a single result (see
 * [BaseTool.run]).
 */
@AdkJavaInteropApi
object ReflectiveTools {

  /** Builds a [BaseTool] from the [Tool]-annotated method named [methodName] on [instance]. */
  @JvmStatic
  fun fromMethod(instance: Any, methodName: String): BaseTool {
    // Skip compiler-generated bridge/synthetic overloads so covariant returns don't look
    // overloaded.
    val named =
      instance.javaClass.methods.filter { it.name == methodName && !it.isSynthetic && !it.isBridge }
    require(named.isNotEmpty()) { "No method named '$methodName' on ${instance.javaClass.name}." }
    // Overloaded names are allowed as long as exactly one overload carries @Tool; select it.
    val annotated = named.filter { it.isAnnotationPresent(Tool::class.java) }
    require(annotated.isNotEmpty()) {
      "No @Tool-annotated method named '$methodName' on ${instance.javaClass.name}."
    }
    require(annotated.size == 1) {
      "Method '$methodName' on ${instance.javaClass.name} has multiple @Tool overloads; a tool" +
        " method's name must be unambiguous."
    }
    return fromMethod(instance, annotated.single())
  }

  /** Builds a [BaseTool] from an explicit [method] on [instance]. */
  @JvmStatic
  fun fromMethod(instance: Any, method: Method): BaseTool {
    val annotation =
      requireNotNull(method.getAnnotation(Tool::class.java)) {
        "Method ${method.name} is not annotated with @Tool."
      }
    require(annotation.description.isNotEmpty()) {
      "@Tool on ${method.name} needs a description; reflection cannot read the KDoc that the KSP" +
        " path falls back to."
    }
    require(!annotation.isLongRunning) {
      "@Tool.isLongRunning on ${method.name} is not supported by ReflectiveTools."
    }
    // A metadata consumer re-resolves the recorded method by name and picks the @Tool-annotated
    // overload, so exactly one overload sharing this name may carry @Tool.
    require(
      instance.javaClass.methods.count {
        it.name == method.name &&
          !it.isSynthetic &&
          !it.isBridge &&
          it.isAnnotationPresent(Tool::class.java)
      } == 1
    ) {
      "Method '${method.name}' on ${instance.javaClass.name} must be the sole @Tool-annotated" +
        " overload of its name so a metadata consumer can re-resolve it."
    }
    val name = annotation.name.ifEmpty { method.name }
    val behavior = annotation.behavior.takeUnless { it == Behavior.UNSPECIFIED }
    val responseScheduling =
      annotation.responseScheduling.takeUnless {
        it == FunctionResponseScheduling.SCHEDULING_UNSPECIFIED
      }
    return ReflectiveTool(
      instance,
      method,
      name,
      annotation.description,
      behavior,
      responseScheduling,
      annotation.requireConfirmation,
    )
  }

  private val PASS_THROUGH_ELEMENTS =
    setOf(Event::class.java, FunctionResponse::class.java, Any::class.java)

  /**
   * The `T` that [type] gives `Publisher<T>`, found through its supertypes as KSP does (a wildcard
   * gives its upper bound), or null if it gives none.
   */
  private fun publisherElement(
    type: JavaType,
    bindings: Map<TypeVariable<*>, JavaType> = emptyMap(),
  ): JavaType? {
    val raw = (if (type is ParameterizedType) type.rawType else type) as? Class<*> ?: return null
    val arguments =
      (type as? ParameterizedType)?.actualTypeArguments.orEmpty().map {
        if (it is TypeVariable<*>) bindings[it] ?: it else it
      }
    if (raw == Publisher::class.java) {
      val element = arguments.singleOrNull()
      return if (element is WildcardType) element.upperBounds.singleOrNull() else element
    }
    val scope = raw.typeParameters.zip(arguments).toMap<TypeVariable<*>, JavaType>()
    return (listOfNotNull(raw.genericSuperclass) + raw.genericInterfaces).firstNotNullOfOrNull {
      publisherElement(it, scope)
    }
  }

  private class Bound(val index: Int, val spec: Param, val type: Class<*>, val required: Boolean)

  private class ReflectiveTool(
    private val instance: Any,
    private val method: Method,
    name: String,
    description: String,
    override val behavior: Behavior?,
    override val responseScheduling: FunctionResponseScheduling?,
    requireConfirmation: Boolean,
  ) :
    FunctionTool(
      name,
      description,
      customMetadata =
        mapOf(
          SOURCE_CLASS_METADATA_KEY to instance.javaClass.name,
          SOURCE_METHOD_METADATA_KEY to method.name,
        ),
      requiresConfirmation = requireConfirmation,
    ) {

    // Match either Context or ToolContext explicitly (not isAssignableFrom, which would also match
    // CallbackContext and fail at invocation time).
    private val contextIndex: Int =
      method.parameterTypes.indexOfFirst {
        it == ToolContext::class.java || it == Context::class.java
      }

    private val returnsPublisher: Boolean =
      Publisher::class.java.isAssignableFrom(method.returnType)
    private val returnsCompletionStage: Boolean =
      !returnsPublisher && CompletionStage::class.java.isAssignableFrom(method.returnType)
    private val isSingleResult: Boolean =
      method.isAnnotationPresent(SingleResult::class.java).also { single ->
        require(!single || returnsPublisher) {
          "@SingleResult on ${method.name} requires a Publisher return type."
        }
      }

    // Read from the declared type, so a live run can mark the tool before calling it.
    @OptIn(FrameworkInternalApi::class)
    override val isStreaming: Boolean = returnsPublisher && !isSingleResult

    // The live input goes to the one Publisher<LiveRequest> parameter, which the model never sees.
    private val liveInputIndex: Int = findLiveInputIndex()

    // As in KSP, each published value answers like a single result unless the declared element is
    // Event, FunctionResponse or Object, which pass through unconverted.
    private val wrapsPublishedValues: Boolean =
      when (val element = publisherElement(method.genericReturnType)) {
        is Class<*> -> element !in PASS_THROUGH_ELEMENTS
        is ParameterizedType -> true
        else -> false
      }

    private fun findLiveInputIndex(): Int {
      val publishers =
        method.parameterTypes.indices.filter {
          Publisher::class.java.isAssignableFrom(method.parameterTypes[it])
        }
      require(publishers.size <= 1) {
        "${method.name} may take at most one Publisher parameter, for the live input."
      }
      val index = publishers.singleOrNull() ?: return -1

      val bound = publisherElement(method.genericParameterTypes[index])
      // A subtype such as Flowable cannot hold the plain Publisher the tool is handed.
      require(
        method.parameterTypes[index] == Publisher::class.java && bound == LiveRequest::class.java
      ) {
        "A Publisher parameter of ${method.name} must be a Publisher<LiveRequest>."
      }

      // The input runs only while a returned stream does, so no other return can hear it.
      require(isStreaming) {
        if (returnsPublisher) {
          "${method.name} takes the live input, so it cannot be annotated with @SingleResult."
        } else {
          "${method.name} takes the live input, so it must return a Publisher."
        }
      }
      return index
    }

    private val bound: List<Bound> =
      method.parameters
        .withIndex()
        .filter { it.index != contextIndex && it.index != liveInputIndex }
        .map { (i, parameter) ->
          val spec =
            requireNotNull(parameter.getAnnotation(Param::class.java)) {
              "Parameter #$i of ${method.name} needs @Param(name = ...): Java does not retain" +
                " parameter names in bytecode, so the FunctionDeclaration cannot be derived without it."
            }
          require(spec.name.isNotBlank()) {
            "Parameter #$i of ${method.name} needs a non-blank @Param(name = ...): Java does not" +
              " retain parameter names in bytecode."
          }
          // Java carries no nullability, so AUTO and REQUIRED both mean required; only OPTIONAL
          // opts out.
          val required = spec.required != Requiredness.OPTIONAL
          require(required || !parameter.type.isPrimitive) {
            "Optional parameter '${spec.name}' of ${method.name} must be a boxed type, not a" +
              " primitive: a primitive cannot receive the null passed when the argument is omitted."
          }
          Bound(i, spec, parameter.type, required)
        }

    init {
      method.isAccessible = true
      // Wire names key both the schema and the args lookup, so they must be unique.
      val duplicates = bound.groupingBy { it.spec.name }.eachCount().filterValues { it > 1 }.keys
      require(duplicates.isEmpty()) {
        "Tool '$name' has parameters with duplicate @Param names: $duplicates."
      }
    }

    override fun declaration(): FunctionDeclaration {
      if (bound.isEmpty()) {
        return FunctionDeclaration(name = name, description = description)
      }
      val parameters =
        Schema(
          type = Type.OBJECT,
          properties = bound.associate { it.spec.name to schemaFor(it.type, it.spec.description) },
          required = bound.filter { it.required }.map { it.spec.name }.ifEmpty { null },
        )
      return FunctionDeclaration(name = name, description = description, parameters = parameters)
    }

    override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any {
      val actual = arrayOfNulls<Any>(method.parameterCount)
      if (contextIndex >= 0) {
        actual[contextIndex] = context
      }
      if (liveInputIndex >= 0) {
        // Signals the input on the run's dispatcher, as a Flow tool's collector receives it.
        // A Java subscriber's request(n <= 0) is ignored, not failed as Reactive Streams 3.9 asks.
        actual[liveInputIndex] = context.liveRequests.asPublisher(currentCoroutineContext())
      }
      for (b in bound) {
        val raw = args[b.spec.name]
        require(raw != null || !b.required) {
          "Tool '$name' is missing required argument '${b.spec.name}'."
        }
        actual[b.index] = coerce(raw, b.type)
      }
      val result =
        try {
          method.invoke(instance, *actual)
        } catch (e: InvocationTargetException) {
          val cause = e.targetException ?: e
          throw when (cause) {
            is RuntimeException -> cause
            is Error -> cause
            else -> RuntimeException(cause)
          }
        }
      // Match KSP @Tool: a Kotlin `Unit?` method has JVM return type Unit, not void.
      return when {
        method.returnType == Void.TYPE || method.returnType == Unit::class.java -> Unit
        isSingleResult -> {
          val publisher =
            checkNotNull(result as? Publisher<*>) {
              "@SingleResult tool '$name' returned null instead of a Publisher."
            }
          @OptIn(FrameworkInternalApi::class)
          @Suppress("UNCHECKED_CAST") // Safe: Reactive Streams never emits null.
          wrapSingleValue(
            BaseSinglePublisherTool.awaitSingleOrNullChecked(publisher as Publisher<Any>, name)
          )
        }
        returnsCompletionStage -> {
          val stage =
            checkNotNull(result as? CompletionStage<*>) {
              "CompletionStage tool '$name' returned null instead of a CompletionStage."
            }
          wrapSingleValue(stage.await())
        }
        result is Publisher<*> -> {
          // Acts as a returned Flow does, rather than answering with the publisher itself.
          @Suppress("UNCHECKED_CAST") // Safe: Reactive Streams never emits null.
          val values = (result as Publisher<Any>).asFlow()
          if (wrapsPublishedValues) values.map { mapOf(BaseTool.RESULT_KEY to it) } else values
        }
        method.returnType == FunctionResponse::class.java -> result ?: Unit
        result is FunctionResponse -> result
        else -> mapOf(BaseTool.RESULT_KEY to result)
      }
    }

    private fun wrapSingleValue(value: Any?): Any =
      when (value) {
        null,
        Unit -> Unit
        is FunctionResponse -> value
        else -> mapOf(BaseTool.RESULT_KEY to value)
      }

    /** JSON has one number type; Java has six. Coerce rather than let [Method.invoke] throw. */
    private fun coerce(value: Any?, target: Class<*>): Any? {
      if (value == null || target.isInstance(value)) {
        return value
      }
      return when (target) {
        Int::class.javaPrimitiveType,
        Int::class.javaObjectType -> (value as Number).toInt()
        Long::class.javaPrimitiveType,
        Long::class.javaObjectType -> (value as Number).toLong()
        Double::class.javaPrimitiveType,
        Double::class.javaObjectType -> (value as Number).toDouble()
        Float::class.javaPrimitiveType,
        Float::class.javaObjectType -> (value as Number).toFloat()
        String::class.java -> value.toString()
        else ->
          if (target.isEnum) {
            val constants = target.enumConstants!!
            constants.firstOrNull { (it as Enum<*>).name == value.toString() }
              ?: throw IllegalArgumentException(
                "Tool '$name' received an unknown value for enum parameter of type" +
                  " ${target.simpleName}; expected one of ${constants.map { (it as Enum<*>).name }}."
              )
          } else {
            value
          }
      }
    }

    private fun schemaFor(type: Class<*>, description: String): Schema {
      val kind =
        when {
          type == String::class.java || type == CharSequence::class.java -> Type.STRING
          type == Int::class.javaPrimitiveType ||
            type == Int::class.javaObjectType ||
            type == Long::class.javaPrimitiveType ||
            type == Long::class.javaObjectType -> Type.INTEGER
          type == Double::class.javaPrimitiveType ||
            type == Double::class.javaObjectType ||
            type == Float::class.javaPrimitiveType ||
            type == Float::class.javaObjectType -> Type.NUMBER
          type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType ->
            Type.BOOLEAN
          type.isEnum -> Type.STRING
          // List/Map are unsupported: erased generics hide the element type, so the schema would
          // lack the `items`/`properties` Vertex needs. Use a String, number, boolean or enum.
          else ->
            throw IllegalArgumentException(
              "Tool parameter type ${type.name} has no JSON schema mapping. Use a String, number," +
                " boolean or enum."
            )
        }
      return Schema(
        type = kind,
        description = description.ifEmpty { null },
        enum = type.enumConstants?.map { (it as Enum<*>).name },
      )
    }
  }
}
