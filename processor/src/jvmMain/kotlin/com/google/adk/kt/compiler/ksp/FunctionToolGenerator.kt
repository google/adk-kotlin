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

package com.google.adk.kt.compiler.ksp

import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.Context
import com.google.adk.kt.annotations.Param as ParamAnnotation
import com.google.adk.kt.annotations.Tool as ToolAnnotation
import com.google.adk.kt.events.Event
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.devtools.ksp.findActualType
import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Nullability
import com.google.devtools.ksp.symbol.Variance
import com.squareup.kotlinpoet.AnnotationSpec
import com.squareup.kotlinpoet.BOOLEAN
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.MAP
import com.squareup.kotlinpoet.MemberName
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.STAR
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.WildcardTypeName
import com.squareup.kotlinpoet.asClassName
import com.squareup.kotlinpoet.joinToCode
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.toTypeName
import com.squareup.kotlinpoet.ksp.writeTo

/**
 * Generates [FunctionTool] implementations for functions annotated with
 * [com.google.adk.kt.annotations.Tool].
 *
 * This generator uses KotlinPoet to build the tool source code. The generation logic covers various
 * Kotlin types including primitives, enums, data classes, Lists, and Maps, including nested
 * structures and nullability.
 *
 * Concerns about brittleness are mitigated by extensive testing in `FunctionToolProcessorTest.kt`,
 * which compiles generated code for numerous function signatures and edge cases to ensure
 * correctness and prevent regressions.
 */
internal class FunctionToolGenerator(
  private val codeGenerator: CodeGenerator,
  private val logger: KSPLogger,
) {

  /** Generates the tool implementation for the given function declaration. */
  fun generate(function: KSFunctionDeclaration): ClassName? {
    val functionName = function.simpleName.asString()
    val className = "${functionName.replaceFirstChar { it.uppercaseChar() }}Tool"

    val returnType = function.returnType?.resolve()
    val hasSingleResult = function.findAnnotation(SINGLE_RESULT_QUALIFIED_NAME) != null
    val isSinglePublisher = returnType != null && isPublisher(returnType) && hasSingleResult
    val isCompletionStage =
      returnType != null && !isStream(returnType) && isCompletionStage(returnType)
    if (hasSingleResult && (returnType == null || !isPublisher(returnType))) {
      logger.error(
        "@SingleResult can only be used on a @Tool function returning a Publisher: ${functionName}",
        function,
      )
      return null
    }
    val streams = returnType != null && isStream(returnType) && !isSinglePublisher
    if (returnType != null && (streams || isSinglePublisher || isCompletionStage)) {
      val kind =
        when {
          isPublisher(returnType) -> "Publisher"
          isCompletionStage -> "CompletionStage"
          else -> "Flow"
        }
      // The runtime only handles a non-null Flow, Publisher, or CompletionStage.
      if (returnType.isMarkedNullable) {
        logger.error("A @Tool function cannot return a nullable $kind: ${functionName}", function)
        return null
      }
      val elementType =
        if (isCompletionStage) completionStageElementType(returnType)
        else flowElementType(returnType)
      if (elementType == null) {
        logger.error(
          "A @Tool $kind return needs a concrete element type: ${functionName}",
          function,
        )
        return null
      }
      // Reactive Streams forbids null values, and asFlow()/awaitSingleOrNullChecked() need a
      // non-null element type.
      if (isPublisher(returnType) && elementType.isMarkedNullable) {
        logger.error(
          "A @Tool Publisher return cannot carry nullable values: ${functionName}",
          function,
        )
        return null
      }
    }
    // As in ReflectiveTools, the only Publisher a tool may take is the run's input.
    val publisherParameters = function.parameters.filter { isPublisher(it.type.resolve()) }
    if (
      publisherParameters.size > 1 ||
        publisherParameters.any { !isLiveInputParameter(it.type.resolve()) }
    ) {
      logger.error(
        "A @Tool function may take one Publisher parameter, declared as Publisher<LiveRequest> " +
          "or Publisher<out LiveRequest>, for the live input: ${functionName}",
        function,
      )
      return null
    }
    // The live input is set only while a returned stream runs, so any other return never hears it.
    if (publisherParameters.isNotEmpty() && !streams) {
      logger.error(
        if (isSinglePublisher) {
          "A @Tool function that takes the live input cannot be annotated with @SingleResult: " +
            functionName
        } else {
          "A @Tool function that takes the live input must return a Flow or a Publisher: " +
            functionName
        },
        function,
      )
      return null
    }

    val superclass = FunctionTool::class.asClassName()
    val typeBuilder = TypeSpec.classBuilder(className).superclass(superclass)

    val toolAnnotation = function.findAnnotation(TOOL_ANNOTATION_QUALIFIED_NAME)
    val isLongRunning =
      toolAnnotation?.arguments?.find { it.name?.asString() == "isLongRunning" }?.value as? Boolean
        ?: false
    val requiresConfirmation =
      toolAnnotation?.arguments?.find { it.name?.asString() == "requireConfirmation" }?.value
        as? Boolean ?: false
    val customName =
      toolAnnotation?.arguments?.find { it.name?.asString() == "name" }?.value as? String
    val toolName = if (!customName.isNullOrBlank()) customName else functionName

    val customDescription =
      toolAnnotation?.arguments?.find { it.name?.asString() == "description" }?.value as? String
    val baseDesc =
      if (!customDescription.isNullOrBlank()) {
        customDescription
      } else {
        extractFunctionDescription(function.docString).ifBlank { "Function ${functionName}" }
      }
    val functionDesc =
      if (isLongRunning) {
        if (baseDesc.isNotBlank()) {
          "$baseDesc\n\n${FunctionTool.LONG_RUNNING_OPERATION_NOTE}"
        } else {
          FunctionTool.LONG_RUNNING_OPERATION_NOTE
        }
      } else {
        baseDesc
      }
    // Add constructor parameters for base class
    typeBuilder.addSuperclassConstructorParameter("%S", toolName)
    typeBuilder.addSuperclassConstructorParameter("%S", functionDesc)
    typeBuilder.addSuperclassConstructorParameter("%L", isLongRunning)
    // `customMetadata` is built by customMetadataArg (source class/method for a member @Tool);
    // `requiresConfirmation` is forwarded from @Tool.
    typeBuilder.addSuperclassConstructorParameter(customMetadataArg(function, toolName))
    typeBuilder.addSuperclassConstructorParameter("%L", requiresConfirmation)
    // Known from the return type, so a live run can declare the tool before it is ever called.
    if (streams) {
      typeBuilder.addProperty(
        PropertySpec.builder("isStreaming", BOOLEAN, KModifier.OVERRIDE)
          .addAnnotation(
            AnnotationSpec.builder(ClassName("kotlin", "OptIn"))
              .addMember(
                "%T::class",
                ClassName("com.google.adk.kt.annotations", "FrameworkInternalApi"),
              )
              .build()
          )
          .initializer("true")
          .build()
      )
    }
    // A @Tool behavior other than UNSPECIFIED tells a live run how to declare the tool.
    val behaviorName = enumArgName(toolAnnotation, "behavior") ?: "UNSPECIFIED"
    if (behaviorName != "UNSPECIFIED") {
      val behaviorClass = ClassName("com.google.adk.kt.types", "Behavior")
      typeBuilder.addProperty(
        PropertySpec.builder("behavior", behaviorClass.copy(nullable = true), KModifier.OVERRIDE)
          .initializer("%T.%L", behaviorClass, behaviorName)
          .build()
      )
    }
    // Likewise, when set, @Tool responseScheduling becomes the tool-wide default for its responses.
    val schedulingName =
      enumArgName(toolAnnotation, "responseScheduling") ?: "SCHEDULING_UNSPECIFIED"
    if (schedulingName != "SCHEDULING_UNSPECIFIED") {
      val schedulingClass = ClassName("com.google.adk.kt.types", "FunctionResponseScheduling")
      typeBuilder.addProperty(
        PropertySpec.builder(
            "responseScheduling",
            schedulingClass.copy(nullable = true),
            KModifier.OVERRIDE,
          )
          .initializer("%T.%L", schedulingClass, schedulingName)
          .build()
      )
    }

    val instanceProperty = buildPrimaryConstructor(function, typeBuilder)

    val executeFun =
      buildExecuteFunction(function, instanceProperty, isSinglePublisher, isCompletionStage)

    if (executeFun == null) {
      logger.error("Failed to generate execute function for function ${functionName}", function)
      return null
    }
    typeBuilder.addFunction(executeFun)

    val declarationFun = buildDeclarationFunction(function, toolName, functionDesc, isLongRunning)
    if (declarationFun != null) {
      typeBuilder.addFunction(declarationFun)
    } else {
      logger.error("Failed to generate declaration for function ${functionName}", function)
      // If declaration generation fails, we should not generate the tool at all to avoid
      // shipping an incomplete or potentially invalid tool.
      return null
    }

    val packageName = function.packageName.asString()
    val fileSpec = FileSpec.builder(packageName, className).addType(typeBuilder.build()).build()

    val dependencies = resolveDependencies(function)
    fileSpec.writeTo(codeGenerator, dependencies)

    return ClassName(packageName, className)
  }

  /** The `customMetadata` constructor argument: a member @Tool's source class and method. */
  private fun customMetadataArg(function: KSFunctionDeclaration, toolName: String): CodeBlock {
    val entries = mutableListOf<Pair<String, CodeBlock>>()
    // Record a member @Tool's source class + method so a consumer can re-resolve it.
    (function.parentDeclaration as? KSClassDeclaration)?.let { parent ->
      entries.add(
        FunctionTool.SOURCE_CLASS_METADATA_KEY to
          CodeBlock.of("%S", parent.toClassName().reflectionName())
      )
      entries.add(
        FunctionTool.SOURCE_METHOD_METADATA_KEY to
          CodeBlock.of("%S", function.simpleName.asString())
      )
    }
    if (entries.isEmpty()) {
      return CodeBlock.of("emptyMap()")
    }
    val builder = CodeBlock.builder().add("mapOf(\n").indent()
    for ((key, value) in entries) {
      builder.add("%S to %L,\n", key, value)
    }
    return builder.unindent().add(")").build()
  }

  private fun buildPrimaryConstructor(
    function: KSFunctionDeclaration,
    typeBuilder: TypeSpec.Builder,
  ): String? {
    val parentClass = function.parentDeclaration as? KSClassDeclaration ?: return null
    val parentTypeName = parentClass.toClassName()

    val primaryConstructor =
      FunSpec.constructorBuilder().addParameter("instance", parentTypeName).build()

    typeBuilder.primaryConstructor(primaryConstructor)
    typeBuilder.addProperty(
      PropertySpec.builder("instance", parentTypeName, KModifier.PRIVATE)
        .initializer("instance")
        .build()
    )

    return "instance"
  }

  private fun buildExecuteFunction(
    function: KSFunctionDeclaration,
    instanceProperty: String?,
    isSinglePublisher: Boolean,
    isCompletionStage: Boolean,
  ): FunSpec? {
    val executeFun =
      FunSpec.builder("execute")
        .addModifiers(KModifier.OVERRIDE, KModifier.SUSPEND)
        .addParameter("context", ToolContext::class.asClassName())
        .addParameter(
          "args",
          MAP.parameterizedBy(
            String::class.asClassName(),
            Any::class.asClassName().copy(nullable = true),
          ),
        )
        .returns(Any::class.asClassName())

    if (isSinglePublisher) {
      executeFun.addAnnotation(
        AnnotationSpec.builder(ClassName("kotlin", "OptIn"))
          .addMember("%T::class", ClassName("com.google.adk.kt.annotations", "AdkJavaInteropApi"))
          .addMember(
            "%T::class",
            ClassName("com.google.adk.kt.annotations", "FrameworkInternalApi"),
          )
          .build()
      )
    }

    val invokeArgs = buildExecuteParameters(function, executeFun) ?: return null
    if (
      !buildExecuteReturn(
        function,
        executeFun,
        instanceProperty,
        invokeArgs,
        isSinglePublisher,
        isCompletionStage,
      )
    ) {
      return null
    }

    return executeFun.build()
  }

  private fun buildExecuteParameters(
    function: KSFunctionDeclaration,
    executeFun: FunSpec.Builder,
  ): List<String>? {
    if (!validateWireNames(function)) {
      return null
    }
    // Reports every absent argument at once, before any is read. A present null is a wrong type.
    val requiredNames =
      function.parameters
        .filter { !isInjectedParameter(it.type.resolve()) && executeRequired(it) }
        .map { CodeBlock.of("%S", wireName(it)) }
    if (requiredNames.isNotEmpty()) {
      executeFun.addStatement(
        "val missing = listOf(%L).filter·{·it·!in·args·}",
        requiredNames.joinToCode(),
      )
      executeFun.beginControlFlow("if (missing.isNotEmpty())")
      executeFun.addMissingFailure(CodeBlock.of("missing.joinToString(%L)", NEWLINE_LITERAL))
      executeFun.endControlFlow()
    }
    val invokeArgs = mutableListOf<String>()
    for (param in function.parameters) {
      val paramName = param.name?.asString() ?: continue
      val paramType = param.type.resolve()
      val typeNameString = paramType.declaration.qualifiedName?.asString()

      if (isContextParameter(paramType)) {
        invokeArgs.add("context")
        continue
      }
      if (isLiveInputParameter(paramType)) {
        // Signals the input on the run's dispatcher, as a Flow tool's collector receives it.
        executeFun.addStatement(
          "val arg_${paramName} = context.liveRequests.%M(%M())",
          ASPUBLISHER_MEMBER,
          CURRENT_COROUTINE_CONTEXT_MEMBER,
        )
        invokeArgs.add("arg_${paramName}")
        continue
      }

      val isNullable = paramType.isMarkedNullable
      if (param.hasDefault && !isNullable) {
        logger.error(
          "Default arguments must be nullable. Parameter '${paramName}' in " +
            "'${function.simpleName.asString()}' is not nullable.",
          param,
        )
        return null
      }

      // OPTIONAL is unsatisfiable when the code has no value to supply for an omitted arg: the
      // schema would tell the model the arg is optional while the signature still demands it.
      if (requirednessName(param) == "OPTIONAL" && !isNullable && !param.hasDefault) {
        logger.error(
          "@Param(required = OPTIONAL) on non-null, no-default parameter '${paramName}': make it " +
            "nullable or give it a default, or drop OPTIONAL.",
          param,
        )
        return null
      }

      val typeDeclaration = paramType.declaration as? KSClassDeclaration
      val keyName = wireName(param)
      // Execute-level enforcement is about producing a non-null value so the generated call
      // compiles; the model-facing "required" list is decided separately in the declaration.
      val isRequired = executeRequired(param)

      when {
        typeNameString in PRIMITIVE_OR_STRING_QUALIFIED_NAMES -> {
          buildPrimitiveParameter(paramName, keyName, typeNameString, isRequired, executeFun)
        }
        typeDeclaration?.classKind == ClassKind.ENUM_CLASS && typeNameString != null -> {
          buildEnumParameter(
            paramName,
            keyName,
            typeNameString,
            typeDeclaration,
            isRequired,
            executeFun,
          )
        }
        typeDeclaration?.isDataClass() == true -> {
          val targetVar = "arg_${paramName}"
          val origin = ARGS_ORIGIN
          if (
            !buildDataClassParameter(
              paramName,
              targetVar,
              paramType,
              typeDeclaration,
              isRequired,
              executeFun,
              origin,
              mutableSetOf(),
              keyName = keyName,
              pathName = keyName,
            )
          ) {
            return null
          }
        }
        typeNameString in LIST_QUALIFIED_NAMES -> {
          if (
            !buildListParameter(
              paramName,
              paramType,
              isRequired,
              executeFun,
              param,
              mutableSetOf(),
              keyName = keyName,
              pathName = keyName,
            )
          ) {
            return null
          }
        }
        typeNameString in MAP_QUALIFIED_NAMES -> {
          if (
            !buildMapParameter(
              paramName,
              paramType,
              isRequired,
              executeFun,
              param,
              mutableSetOf(),
              keyName = keyName,
              pathName = keyName,
            )
          ) {
            return null
          }
        }
        typeNameString == CALLBACK_CONTEXT_QUALIFIED_NAME -> {
          logger.error(
            "A tool call is not given a CallbackContext. Declare parameter '${paramName}' in " +
              "'${function.simpleName.asString()}' as Context or ToolContext instead.",
            param,
          )
          return null
        }
        else -> {
          logger.error(
            "Unsupported parameter type: ${typeNameString} for parameter " +
              "'${paramName}' in '${function.simpleName.asString()}'",
            param,
          )
          return null
        }
      }
      invokeArgs.add("arg_${paramName}")
    }
    return invokeArgs
  }

  private fun getPrimitiveCoercion(typeNameString: String?, baseExpr: String): String? {
    return when (typeNameString) {
      STRING_QUALIFIED_NAME -> "($baseExpr as? String)"
      INT_QUALIFIED_NAME -> "($baseExpr as? Number)?.toInt()"
      DOUBLE_QUALIFIED_NAME -> "($baseExpr as? Number)?.toDouble()"
      FLOAT_QUALIFIED_NAME -> "($baseExpr as? Number)?.toFloat()"
      BOOLEAN_QUALIFIED_NAME -> "($baseExpr as? Boolean)"
      else -> null
    }
  }

  private fun buildPrimitiveParameter(
    paramName: String,
    keyName: String,
    typeNameString: String?,
    isRequired: Boolean,
    executeFun: FunSpec.Builder,
  ) {
    val coerceLogic = getPrimitiveCoercion(typeNameString, "args[%S]") ?: return

    executeFun.addStatement("val arg_${paramName} = ${coerceLogic}", keyName)
    if (isRequired) {
      executeFun.beginControlFlow("if (arg_${paramName} == null)")
      executeFun.addTypeFailure(keyName, typeNameString.orEmpty().substringAfterLast('.'))
      executeFun.endControlFlow()
    }
  }

  private fun buildEnumParameter(
    paramName: String,
    keyName: String,
    typeNameString: String,
    typeDeclaration: KSClassDeclaration,
    isRequired: Boolean,
    executeFun: FunSpec.Builder,
  ) {
    executeFun.addStatement("val raw_${paramName} = args[%S] as? String", keyName)
    if (isRequired) {
      executeFun.beginControlFlow("if (raw_${paramName} == null)")
      executeFun.addTypeFailure(keyName, typeDeclaration.simpleName.asString())
      executeFun.endControlFlow()
    }
    val safeCall = if (isRequired) "" else "?"
    executeFun.beginControlFlow("val arg_${paramName} = try")
    executeFun.addStatement(
      "raw_${paramName}${safeCall}.let { %T.valueOf(it) }",
      typeDeclaration.toClassName(),
    )
    executeFun.nextControlFlow("catch(e: %T)", IllegalArgumentException::class.asClassName())
    executeFun.addStatement(
      "return mapOf(%T.ERROR_KEY to %P)",
      FunctionTool::class.asClassName(),
      "Invalid value for enum ${typeNameString}: \${raw_${paramName}}",
    )
    executeFun.endControlFlow()
  }

  private fun buildDataClassParameter(
    paramName: String,
    targetVar: String,
    paramType: KSType,
    typeDeclaration: KSClassDeclaration,
    isRequired: Boolean,
    executeFun: FunSpec.Builder,
    origin: String,
    visited: MutableSet<String>,
    keyName: String = paramName,
    isListItemContext: Boolean = false,
    pathName: String = paramName,
  ): Boolean {
    val qualifiedName = typeDeclaration.qualifiedName?.asString() ?: return false
    if (visited.contains(qualifiedName)) {
      logger.error("Circular dependency detected for type ${qualifiedName}")
      return false
    }
    visited.add(qualifiedName)

    // Star-projected so the cast is checkable; `Map<String, Any>` makes every consumer's build
    // warn. Values are read back through `get`, which yields `Any?` either way.
    val castFormat = "val raw_${paramName} = $origin as? Map<*, *>"
    if (isListItemContext) {
      executeFun.addStatement(castFormat) // `origin` is a bare expression here, no format arg.
    } else {
      executeFun.addStatement(castFormat, keyName)
    }
    if (isRequired) {
      executeFun.beginControlFlow("if (raw_${paramName} == null)")
      executeFun.addTypeFailure(pathName, typeDeclaration.simpleName.asString())
      executeFun.endControlFlow()
    }

    val constructorParams = typeDeclaration.primaryConstructor?.parameters ?: emptyList()
    val constructorArgs = mutableListOf<String>()

    for (cp in constructorParams) {
      val cpName = cp.name!!.asString()
      val cpType = cp.type.resolve()
      val cpIsNullable = cpType.isMarkedNullable

      if (cp.hasDefault && !cpIsNullable) {
        logger.error(
          "Default arguments must be nullable. Parameter '${cpName}' in " +
            "'${typeDeclaration.simpleName.asString()}' is not nullable.",
          cp,
        )
        return false
      }

      val cpTypeDeclaration = cpType.declaration as? KSClassDeclaration
      val cpTypeNameString = cpType.declaration.qualifiedName?.asString()
      val cpIsRequired = !cp.hasDefault && !cpIsNullable

      val tempVarName = "${targetVar}_${cpName}"

      when {
        cpTypeNameString in PRIMITIVE_OR_STRING_QUALIFIED_NAMES -> {
          val coerceLogic =
            getPrimitiveCoercion(cpTypeNameString, "raw_${paramName}?.get(%S)") ?: return false

          executeFun.addStatement("val ${tempVarName} = ${coerceLogic}", cpName)
          if (cpIsRequired) {
            executeFun.beginControlFlow("if (${tempVarName} == null)")
            executeFun.addTypeFailure(
              "${pathName}.${cpName}",
              cpTypeNameString.orEmpty().substringAfterLast('.'),
            )
            executeFun.endControlFlow()
          }
        }
        cpTypeDeclaration?.classKind == ClassKind.ENUM_CLASS && cpTypeNameString != null -> {
          executeFun.addStatement(
            "val raw_${tempVarName} = raw_${paramName}?.get(%S) as? String",
            cpName,
          )
          if (cpIsRequired) {
            executeFun.beginControlFlow("if (raw_${tempVarName} == null)")
            executeFun.addTypeFailure(
              "${pathName}.${cpName}",
              cpTypeDeclaration.simpleName.asString(),
            )
            executeFun.endControlFlow()
          }
          executeFun.beginControlFlow("val ${tempVarName} = try")
          executeFun.addStatement(
            "raw_${tempVarName}?.let { %T.valueOf(it) }",
            cpTypeDeclaration.toClassName(),
          )
          executeFun.nextControlFlow("catch(e: %T)", IllegalArgumentException::class.asClassName())
          executeFun.addStatement(
            "return mapOf(%T.ERROR_KEY to %P)",
            FunctionTool::class.asClassName(),
            "Invalid value for enum ${cpTypeNameString}: \${raw_${tempVarName}}",
          )
          executeFun.endControlFlow()
        }
        cpTypeDeclaration?.isDataClass() == true -> {
          if (
            !buildDataClassParameter(
              "${paramName}_${cpName}",
              tempVarName,
              cpType,
              cpTypeDeclaration,
              cpIsRequired,
              executeFun,
              "raw_${paramName}?.get(%S)",
              visited,
              cpName,
              pathName = "${pathName}.${cpName}",
            )
          ) {
            return false
          }
        }
        cpTypeNameString in LIST_QUALIFIED_NAMES -> {
          if (
            !buildListParameter(
              "${paramName}_${cpName}",
              cpType,
              cpIsRequired,
              executeFun,
              cp,
              visited,
              "raw_${paramName}?.get(%S)",
              cpName,
              pathName = "${pathName}.${cpName}",
              resultVar = tempVarName,
            )
          ) {
            return false
          }
        }
        cpTypeNameString in MAP_QUALIFIED_NAMES -> {
          if (
            !buildMapParameter(
              "${paramName}_${cpName}",
              cpType,
              cpIsRequired,
              executeFun,
              cp,
              visited,
              "raw_${paramName}?.get(%S)",
              cpName,
              pathName = "${pathName}.${cpName}",
              resultVar = tempVarName,
            )
          ) {
            return false
          }
        }
        else -> {
          logger.error(
            "Unsupported parameter type: ${cpTypeNameString} for parameter '${paramName}.${cpName}'",
            cp,
          )
          return false
        }
      }
      constructorArgs.add("${cpName} = ${tempVarName}")
    }

    val safeCall = if (isRequired) "" else "?"
    executeFun.addStatement(
      "val ${targetVar} = raw_${paramName}${safeCall}.let { %T(${constructorArgs.joinToString(", ")}) }",
      typeDeclaration.toClassName(),
    )
    visited.remove(qualifiedName)
    return true
  }

  private fun buildListParameter(
    paramName: String,
    paramType: KSType,
    isRequired: Boolean,
    executeFun: FunSpec.Builder,
    param: KSValueParameter,
    visited: MutableSet<String>,
    origin: String = ARGS_ORIGIN,
    keyName: String = paramName,
    pathName: String = paramName,
    // A data-class field passes the name its constructor call reads.
    resultVar: String = "arg_${paramName}",
  ): Boolean {
    val listTypeArg = paramType.arguments.firstOrNull()?.type?.resolve()
    val listTypeArgDeclaration = listTypeArg?.declaration as? KSClassDeclaration
    val listTypeNameString = listTypeArg?.declaration?.qualifiedName?.asString()
    val isListDataClass = listTypeArgDeclaration?.isDataClass() == true

    if (
      !isListDataClass &&
        (listTypeNameString == null || listTypeNameString !in PRIMITIVE_OR_STRING_QUALIFIED_NAMES)
    ) {
      logger.error(
        "Unsupported List type argument: ${listTypeNameString} for parameter '${paramName}'",
        param,
      )
      return false
    }

    executeFun.addStatement("val raw_${paramName} = $origin as? List<*>", keyName)
    if (isRequired) {
      executeFun.beginControlFlow("if (raw_${paramName} == null)")
      executeFun.addTypeFailure(pathName, "List")
      executeFun.endControlFlow()
    }

    val safeCall = if (isRequired) "" else "?"
    if (isListDataClass) {
      val listBuilder = "list_${paramName}"
      val itemVar = "item_${paramName}"
      val dataClassItem = "dc_${paramName}"
      executeFun.addStatement("val ${listBuilder} = mutableListOf<%T>()", listTypeArg.toClassName())
      executeFun.beginControlFlow("for (${itemVar} in raw_${paramName} ?: emptyList<Any?>())")
      if (
        !buildDataClassParameter(
          paramName + "_li",
          dataClassItem,
          listTypeArg,
          listTypeArgDeclaration,
          false,
          executeFun,
          itemVar,
          visited,
          keyName = "",
          isListItemContext = true,
          pathName = "${pathName}[]",
        )
      ) {
        return false
      }
      executeFun.beginControlFlow("if (${dataClassItem} == null)")
      executeFun.addFailure("Missing or invalid item in list ${pathName}")
      executeFun.endControlFlow()
      executeFun.addStatement("${listBuilder}.add(${dataClassItem})")
      executeFun.endControlFlow()
      executeFun.addStatement("val ${resultVar} = ${listBuilder}")
    } else {
      val elementCoercion = getPrimitiveCoercion(listTypeNameString, "it") ?: "it"
      executeFun.addStatement(
        "val ${resultVar} = raw_${paramName}${safeCall}.mapNotNull { ${elementCoercion} }"
      )
    }
    return true
  }

  private fun buildMapParameter(
    paramName: String,
    paramType: KSType,
    isRequired: Boolean,
    executeFun: FunSpec.Builder,
    param: KSValueParameter,
    visited: MutableSet<String>,
    origin: String = ARGS_ORIGIN,
    keyName: String = paramName,
    pathName: String = paramName,
    // A data-class field passes the name its constructor call reads.
    resultVar: String = "arg_${paramName}",
  ): Boolean {
    val valueTypeArg = paramType.arguments.getOrNull(1)?.type?.resolve()
    val valueTypeNameString = valueTypeArg?.declaration?.qualifiedName?.asString()
    val valueTypeArgDeclaration = valueTypeArg?.declaration as? KSClassDeclaration
    val isMapValueDataClass = valueTypeArgDeclaration?.isDataClass() == true

    if (
      !isMapValueDataClass &&
        valueTypeNameString != ANY_QUALIFIED_NAME &&
        (valueTypeNameString == null || valueTypeNameString !in PRIMITIVE_OR_STRING_QUALIFIED_NAMES)
    ) {
      logger.error(
        "Unsupported Map value type: ${valueTypeNameString} for parameter '${paramName}'",
        param,
      )
      return false
    }

    executeFun.addStatement("val raw_${paramName} = $origin as? Map<*, *>", keyName)
    if (isRequired) {
      executeFun.beginControlFlow("if (raw_${paramName} == null)")
      executeFun.addTypeFailure(pathName, "Map")
      executeFun.endControlFlow()
    }

    val safeCall = if (isRequired) "" else "?"
    if (isMapValueDataClass) {
      val mapBuilder = "map_${paramName}"
      val entryVar = "entry_${paramName}"
      val dataClassItem = "dc_${paramName}"
      // Named after the map, so a map inside its values does not shadow it.
      val keyVar = "key_${paramName}"
      executeFun.addStatement(
        "val ${mapBuilder} = mutableMapOf<String, %T>()",
        valueTypeArg.toClassName(),
      )
      executeFun.beginControlFlow(
        "for (${entryVar} in raw_${paramName}?.entries ?: emptySet<Map.Entry<Any?, Any?>>())"
      )
      executeFun.addStatement("val ${keyVar} = ${entryVar}.key as? String")
      executeFun.beginControlFlow("if (${keyVar} != null)")
      if (
        !buildDataClassParameter(
          paramName + "_mv",
          dataClassItem,
          valueTypeArg,
          valueTypeArgDeclaration,
          false,
          executeFun,
          "${entryVar}.value",
          visited,
          keyName = "",
          isListItemContext = true, // Treat map value as a list item context for raw value access.
          pathName = "${pathName}[\"\${${keyVar}}\"]",
        )
      ) {
        return false
      }
      executeFun.beginControlFlow("if (${dataClassItem} == null)")
      executeFun.addFailure("Missing or invalid value in map ${pathName} for key \${${keyVar}}")
      executeFun.endControlFlow()
      executeFun.addStatement("${mapBuilder}[${keyVar}] = ${dataClassItem}")
      executeFun.endControlFlow() // if key_<paramName> != null
      executeFun.endControlFlow() // for loop
      executeFun.addStatement("val ${resultVar} = ${mapBuilder}.toMap()")
    } else {
      val valueCoercion = getPrimitiveCoercion(valueTypeNameString, "it.value") ?: "it.value"

      executeFun.addStatement(
        "val ${resultVar} = raw_${paramName}${safeCall}.entries${safeCall}.mapNotNull { " +
          "val k = it.key as? String; val v = $valueCoercion; " +
          "if (k != null && v != null) k to v else null }${safeCall}.toMap()"
      )
    }
    return true
  }

  private fun buildOutputSerialization(
    valueExpr: String,
    type: KSType,
    visited: MutableSet<String>,
  ): String? {
    val typeName = type.declaration.qualifiedName?.asString()
    val typeDeclaration = type.declaration as? KSClassDeclaration
    // Only a data class can hold itself; a list or map met twice on one path is not a cycle.
    val dataClassName = typeDeclaration?.takeIf { it.isDataClass() }?.qualifiedName?.asString()

    if (dataClassName != null) {
      if (visited.contains(dataClassName)) {
        logger.error("Circular dependency detected for type ${dataClassName}", typeDeclaration)
        return null
      }
      visited.add(dataClassName)
    }

    val result =
      when {
        typeName in PRIMITIVE_OR_STRING_QUALIFIED_NAMES -> valueExpr
        // Passed through, so the runtime can send its media beside the response.
        typeName == PART_QUALIFIED_NAME -> valueExpr
        typeDeclaration?.classKind == ClassKind.ENUM_CLASS ->
          if (type.isMarkedNullable) "${valueExpr}?.name" else "${valueExpr}.name"
        typeName in LIST_QUALIFIED_NAMES -> {
          val listTypeArg = type.arguments.firstOrNull()?.type?.resolve()
          if (listTypeArg != null) {
            // `Any` element: pass the list through; the wire layer handles arbitrary `Any?`
            // elements.
            if (listTypeArg.declaration.qualifiedName?.asString() == ANY_QUALIFIED_NAME) {
              valueExpr
            } else {
              val elementExpr = buildOutputSerialization("it", listTypeArg, visited)
              if (elementExpr != null) {
                if (type.isMarkedNullable) {
                  "${valueExpr}?.map { ${elementExpr} }"
                } else {
                  "${valueExpr}.map { ${elementExpr} }"
                }
              } else {
                null
              }
            }
          } else {
            valueExpr
          }
        }
        typeName in MAP_QUALIFIED_NAMES -> {
          val mapValueTypeArg = type.arguments.getOrNull(1)?.type?.resolve()
          if (mapValueTypeArg != null) {
            // `Any` value: pass the map through; the wire layer handles arbitrary `Any?` values.
            if (mapValueTypeArg.declaration.qualifiedName?.asString() == ANY_QUALIFIED_NAME) {
              valueExpr
            } else {
              val valueSerialization =
                buildOutputSerialization("it.value", mapValueTypeArg, visited)
              if (valueSerialization != null) {
                if (type.isMarkedNullable) {
                  "${valueExpr}?.mapValues { ${valueSerialization} }"
                } else {
                  "${valueExpr}.mapValues { ${valueSerialization} }"
                }
              } else {
                null
              }
            }
          } else {
            valueExpr
          }
        }
        typeDeclaration?.isDataClass() == true -> {
          val params = typeDeclaration.primaryConstructor?.parameters ?: emptyList()
          val mapEntries = mutableListOf<String>()
          val innerValueExpr = if (type.isMarkedNullable) "it" else valueExpr
          for (cp in params) {
            val cpName = cp.name!!.asString()
            val cpType = cp.type.resolve()
            val propSer = buildOutputSerialization("${innerValueExpr}.${cpName}", cpType, visited)
            if (propSer == null) return null // Fail fast if any property fails
            mapEntries.add("\"${cpName}\" to ${propSer}")
          }
          val mapOfExpr = "mapOf(${mapEntries.joinToString(", ")})"
          if (type.isMarkedNullable) "${valueExpr}?.let { ${mapOfExpr} }" else mapOfExpr
        }
        else -> null
      }

    if (dataClassName != null) visited.remove(dataClassName)
    return result
  }

  private fun buildExecuteReturn(
    function: KSFunctionDeclaration,
    executeFun: FunSpec.Builder,
    instanceProperty: String?,
    invokeArgs: List<String>,
    isSinglePublisher: Boolean,
    isCompletionStage: Boolean,
  ): Boolean {
    val functionName = function.simpleName.asString()
    val callStatement =
      "${instanceProperty?.let { "${it}." } ?: ""}${functionName}(${invokeArgs.joinToString(", ")})"

    val returnType = function.returnType?.resolve()
    val returnTypeNameString = returnType?.declaration?.qualifiedName?.asString()

    // Exceptions thrown from the user function propagate naturally to
    // `InvocationContext.executeSingleFunctionCall`, which routes them through the framework's
    // error-tool callback pipeline (see `runErrorBaseToolCallbacks`) so plugins can either recover
    // them with a synthetic response or let them bubble up. The KSP-generated code must not
    // intercept them itself; catching here would deny callbacks the chance to recover.
    when {
      returnTypeNameString == UNIT_QUALIFIED_NAME || returnTypeNameString == null -> {
        executeFun.addStatement(callStatement)
        // For `Unit`-returning functions, return the `Unit` singleton directly. The framework
        // recognises `Unit` as the "no response yet" signal for long-running tools (suppressing
        // the function-response event) and answers it as `{"result": null}` for regular tools. See
        // `BaseTool.isLongRunning`.
        executeFun.addStatement("return Unit")
      }
      isSinglePublisher || isCompletionStage -> {
        val elementType =
          checkNotNull(
            if (isCompletionStage) completionStageElementType(returnType)
            else flowElementType(returnType)
          ) {
            "checked in generate"
          }
        val elementTypeName = elementType.declaration.qualifiedName?.asString()
        if (elementTypeName == UNIT_QUALIFIED_NAME || elementTypeName == JAVA_VOID_QUALIFIED_NAME) {
          if (isSinglePublisher) {
            executeFun.addStatement(
              "%T.awaitSingleOrNullChecked($callStatement, this.name)",
              BASE_SINGLE_PUBLISHER_TOOL,
            )
            executeFun.addStatement("return Unit")
          } else {
            executeFun.addStatement("val stage: %T = $callStatement", COMPLETION_STAGE_STAR)
            executeFun.addStatement("return stage.%M().let { Unit }", FUTURE_AWAIT_MEMBER)
          }
          return true
        }
        if (isSinglePublisher) {
          executeFun.addStatement(
            "val awaited = %T.awaitSingleOrNullChecked($callStatement, this.name)",
            BASE_SINGLE_PUBLISHER_TOOL,
          )
        } else {
          // Nullable covariant projection avoids primitive unboxing on null Java completions.
          val stageType =
            COMPLETION_STAGE.parameterizedBy(
              WildcardTypeName.producerOf(elementType.makeNullable().toTypeName())
            )
          executeFun.addStatement("val stage: %T = $callStatement", stageType)
          executeFun.addStatement("val awaited = stage.%M()", FUTURE_AWAIT_MEMBER)
        }
        executeFun.addStatement("val result = awaited ?: return Unit")
        when (elementTypeName) {
          FUNCTION_RESPONSE_QUALIFIED_NAME -> executeFun.addStatement("return result")
          ANY_QUALIFIED_NAME ->
            executeFun.addStatement(
              "return when (result) { Unit -> Unit; is %T -> result; else -> mapOf(%T.RESULT_KEY to result) }",
              FunctionResponse::class.asClassName(),
              BaseTool::class.asClassName(),
            )
          else -> {
            val serialized =
              buildOutputSerialization("result", elementType.makeNotNullable(), mutableSetOf())
            if (serialized == null) {
              logger.error(
                "Unsupported async return element type for serialization: $elementTypeName in $functionName",
                function,
              )
              return false
            }
            warnAboutDeepParts(function, elementType)
            executeFun.addStatement(
              "return mapOf(%T.RESULT_KEY to $serialized)",
              BaseTool::class.asClassName(),
            )
          }
        }
      }
      isStream(returnType) -> {
        val elementType = checkNotNull(flowElementType(returnType)) { "checked in generate" }
        // A Publisher becomes a Flow, so both are handled alike.
        val stream = if (isPublisher(returnType)) "$callStatement.%M()" else callStatement
        val streamArgs = if (isPublisher(returnType)) arrayOf<Any>(ASFLOW_MEMBER) else emptyArray()
        if (isPassThroughElement(elementType)) {
          // Passed through; the runtime routes Events, unwraps FunctionResponses, wraps the rest.
          executeFun.addStatement("return $stream", *streamArgs)
          return true
        }

        val element =
          buildOutputSerialization("value", elementType.makeNotNullable(), mutableSetOf())
        if (element == null) {
          logger.error(
            "Unsupported Flow element type for serialization: " +
              "${elementType.declaration.qualifiedName?.asString()} in ${functionName}",
            function,
          )
          return false
        }
        warnAboutDeepParts(function, elementType)

        val wrapped = "mapOf(%T.RESULT_KEY to $element)"
        val body =
          if (elementType.isMarkedNullable) "if (value == null) null else $wrapped" else wrapped
        // Each value answers like one `T` (a null stays null); `·` stops a wrap before the lambda.
        executeFun.addStatement(
          "return $stream.%M·{ value -> $body }",
          *streamArgs,
          FLOW_MAP_MEMBER,
          BaseTool::class.asClassName(),
        )
      }
      returnTypeNameString == FUNCTION_RESPONSE_QUALIFIED_NAME -> {
        executeFun.addStatement("val result = $callStatement")
        if (returnType.nullability != Nullability.NOT_NULL) {
          executeFun.addStatement("return result ?: Unit")
        } else {
          executeFun.addStatement("return result")
        }
      }
      else -> {
        executeFun.addStatement("val result = $callStatement")
        val serializedResult = buildOutputSerialization("result", returnType, mutableSetOf())
        if (serializedResult == null) {
          logger.error(
            "Unsupported return type for serialization: ${returnTypeNameString} in ${functionName}",
            function,
          )
          return false
        }
        warnAboutDeepParts(function, returnType)
        executeFun.addStatement(
          "return mapOf(%T.RESULT_KEY to $serializedResult)",
          BaseTool::class.asClassName(),
        )
      }
    }
    return true
  }

  private fun buildDeclarationFunction(
    function: KSFunctionDeclaration,
    toolName: String,
    functionDesc: String,
    isLongRunning: Boolean,
  ): FunSpec? {
    val funSpec =
      FunSpec.builder("declaration")
        .addModifiers(KModifier.OVERRIDE)
        .returns(FunctionDeclaration::class.asClassName().copy(nullable = true))

    funSpec.addCode("return %T(\n", FunctionDeclaration::class.asClassName())
    funSpec.addCode("  name = %S,\n", toolName)
    funSpec.addCode("  description = %S,\n", functionDesc)

    val paramTypes = function.parameters.filter { !isInjectedParameter(it.type.resolve()) }
    if (paramTypes.isNotEmpty()) {
      funSpec.addCode("  parameters = %T(\n", Schema::class.asClassName())
      funSpec.addCode("    type = %T.OBJECT,\n", Type::class.asClassName())
      funSpec.addCode("    properties = mapOf(\n")
      for (param in paramTypes) {
        if (param.name == null) continue
        val schemaName = wireName(param)
        val desc = getParamDescription(param, function.docString)
        val schemaCode =
          buildSchema(param.type.resolve(), desc, mutableSetOf(), schemaName) ?: return null
        funSpec.addCode("      %S to %L,\n", schemaName, schemaCode)
      }
      funSpec.addCode("    ),\n")

      paramTypes
        .filter { isRequiredParam(it) }
        .map { wireName(it) }
        .takeIf { it.isNotEmpty() }
        ?.let { required ->
          funSpec.addCode("    required = listOf(${required.joinToString(", ") { "\"$it\"" }}),\n")
        }
      funSpec.addCode("  ),\n")
    }

    buildResponseSchema(function, isLongRunning)?.let { responseSchema ->
      funSpec.addCode("  response = %L,\n", responseSchema)
    }
    funSpec.addCode(")\n")
    return funSpec.build()
  }

  /**
   * Builds the response schema for `mapOf(RESULT_KEY to ...)` around the return type (or the
   * element type of a returned [FLOW], `CompletionStage`, or `@SingleResult Publisher`), leaving
   * `result` optional. Returns `null` when the shape is unknown or passed through directly: `Unit`,
   * `Void`, `FunctionResponse`, a long-running tool, an async `Any`, a stream of
   * `Event`/`FunctionResponse`/`Any`, a type that can hold a `Part`, or a type that
   * [describesFaithfully] rejects.
   */
  private fun buildResponseSchema(
    function: KSFunctionDeclaration,
    isLongRunning: Boolean,
  ): CodeBlock? {
    if (isLongRunning) return null
    val declaredType = function.returnType?.resolve() ?: return null
    val isSinglePublisher =
      isPublisher(declaredType) && function.findAnnotation(SINGLE_RESULT_QUALIFIED_NAME) != null
    val isAsyncStage = !isStream(declaredType) && isCompletionStage(declaredType)
    val returnType =
      when {
        isAsyncStage || isSinglePublisher -> {
          val elem =
            (if (isAsyncStage) completionStageElementType(declaredType)
            else flowElementType(declaredType)) ?: return null
          val elemName = elem.declaration.qualifiedName?.asString()
          if (elemName == ANY_QUALIFIED_NAME || elemName == JAVA_VOID_QUALIFIED_NAME) {
            return null
          }
          elem
        }
        isStream(declaredType) ->
          flowElementType(declaredType)?.takeUnless { isPassThroughElement(it) } ?: return null
        else -> declaredType
      }
    val returnTypeName = returnType.declaration.qualifiedName?.asString() ?: return null
    if (
      returnTypeName == UNIT_QUALIFIED_NAME || returnTypeName == FUNCTION_RESPONSE_QUALIFIED_NAME
    ) {
      return null
    }
    if (partPaths(returnType).isNotEmpty()) return null
    if (!describesFaithfully(returnType, mutableSetOf())) return null

    val resultSchema =
      buildSchema(returnType, "", mutableSetOf(), BaseTool.RESULT_KEY) ?: return null

    return CodeBlock.builder()
      .add("%T(\n", Schema::class.asClassName())
      .indent()
      .add("type = %T.OBJECT,\n", Type::class.asClassName())
      .add(
        "properties = mapOf(%T.RESULT_KEY to %L),\n",
        BaseTool::class.asClassName(),
        resultSchema,
      )
      .unindent()
      .add(")")
      .build()
  }

  /**
   * Whether [buildSchema] can describe [type] without stating something untrue. It falls back to
   * `STRING` for a type it does not recognise, which is a harmless hint on a parameter but a false
   * promise on a response. The one shape that reaches here and hits that fallback is an `Any` list
   * element.
   */
  private fun describesFaithfully(type: KSType, visited: MutableSet<String>): Boolean {
    val qualifiedName = type.declaration.qualifiedName?.asString()
    val typeDeclaration = type.declaration as? KSClassDeclaration
    return when {
      qualifiedName in LIST_QUALIFIED_NAMES -> {
        val element = type.arguments.firstOrNull()?.type?.resolve() ?: return false
        element.declaration.qualifiedName?.asString() != ANY_QUALIFIED_NAME &&
          describesFaithfully(element, visited)
      }
      typeDeclaration?.isDataClass() == true -> {
        // `buildSchema` reports the cycle on its own walk, so stopping here is enough.
        if (qualifiedName != null && !visited.add(qualifiedName)) return true
        typeDeclaration.primaryConstructor?.parameters.orEmpty().all {
          describesFaithfully(it.type.resolve(), visited)
        }
      }
      else -> true
    }
  }

  /** Warns about each `Part` in a [resultType] value that sits deeper than the runtime looks. */
  private fun warnAboutDeepParts(function: KSFunctionDeclaration, resultType: KSType) {
    for ((path, depth) in partPaths(resultType, "${function.simpleName.asString()}()")) {
      if (depth > MAX_CONTAINERS_AROUND_PART) {
        logger.warn(
          "A Part more than one list, map or data class inside the returned value stays in the " +
            "response instead of reaching the model as media: $path",
          function,
        )
      }
    }
  }

  /**
   * The path to each `Part` that [type] can hold, paired with the number of lists, maps and data
   * classes around it. A path starts at [path] and writes a list element or map value as `[]`.
   */
  private fun partPaths(
    type: KSType,
    path: String = "",
    depth: Int = 0,
    enclosing: Set<String> = emptySet(),
  ): List<Pair<String, Int>> {
    val qualifiedName = type.declaration.qualifiedName?.asString()
    val typeDeclaration = type.declaration as? KSClassDeclaration
    return when {
      qualifiedName == PART_QUALIFIED_NAME -> listOf(path to depth)
      // Only a list's element or a map's value, its last type argument, is searched for media.
      qualifiedName in LIST_QUALIFIED_NAMES || qualifiedName in MAP_QUALIFIED_NAMES -> {
        val entry = type.arguments.lastOrNull()?.type?.resolve() ?: return emptyList()
        partPaths(entry, "$path[]", depth + 1, enclosing)
      }
      // A data class that holds itself fails to serialize, so stopping there is enough.
      typeDeclaration?.isDataClass() == true && qualifiedName !in enclosing ->
        typeDeclaration.primaryConstructor?.parameters.orEmpty().flatMap {
          partPaths(
            it.type.resolve(),
            "$path.${it.name!!.asString()}",
            depth + 1,
            enclosing + listOfNotNull(qualifiedName),
          )
        }
      else -> emptyList()
    }
  }

  private fun extractFunctionDescription(docString: String?): String {
    if (docString == null) return ""
    return docString
      .lines()
      .map { it.trim() }
      .takeWhile { !it.startsWith("@") }
      .joinToString("\n")
      .trim()
  }

  private fun extractParamDescription(docString: String?, paramName: String): String {
    if (docString == null) return ""
    val lines = docString.lines().map { it.trim() }
    val paramStartsIndex = lines.indexOfFirst { it.startsWith("@param ${paramName}") }
    if (paramStartsIndex == -1) return ""

    val descLines = mutableListOf<String>()
    descLines.add(lines[paramStartsIndex].substringAfter("@param ${paramName}").trim())
    for (i in (paramStartsIndex + 1) until lines.size) {
      val line = lines[i]
      if (line.startsWith("@")) break
      descLines.add(line)
    }
    return descLines.joinToString("\n").trim()
  }

  private fun getParamDescription(param: KSValueParameter, docString: String?): String {
    val paramName = param.name?.asString() ?: return ""
    val paramDesc =
      paramAnnotation(param)?.arguments?.firstOrNull { it.name?.asString() == "description" }?.value
        as? String
    if (!paramDesc.isNullOrBlank()) {
      return paramDesc
    }
    return extractParamDescription(docString, paramName)
  }

  private fun paramAnnotation(param: KSValueParameter) =
    param.findAnnotation(PARAM_ANNOTATION_QUALIFIED_NAME)

  /** The explicit [com.google.adk.kt.annotations.Param.name] if set, else the Kotlin name. */
  private fun wireName(param: KSValueParameter): String {
    val explicit =
      paramAnnotation(param)?.arguments?.firstOrNull { it.name?.asString() == "name" }?.value
        as? String
    return explicit?.takeIf { it.isNotEmpty() } ?: param.name?.asString().orEmpty()
  }

  /**
   * Fails generation on a blank `@Param(name = ...)` or on two parameters resolving to the same
   * wire name, since the schema and the `args[...]` lookup are both keyed by it (Kotlin only
   * guarantees unique parameter names, not wire names).
   */
  private fun validateWireNames(function: KSFunctionDeclaration): Boolean {
    val valueParams = function.parameters.filter { !isInjectedParameter(it.type.resolve()) }
    for (param in valueParams) {
      val explicit =
        paramAnnotation(param)?.arguments?.firstOrNull { it.name?.asString() == "name" }?.value
          as? String
      if (explicit != null && explicit.isNotEmpty() && explicit.isBlank()) {
        logger.error(
          "@Param(name = ...) on '${param.name?.asString()}' in " +
            "'${function.simpleName.asString()}' is blank; give it a non-blank name or drop it.",
          param,
        )
        return false
      }
    }
    val duplicates =
      valueParams.map { wireName(it) }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    if (duplicates.isNotEmpty()) {
      logger.error(
        "Duplicate @Param wire names in '${function.simpleName.asString()}': ${duplicates}; " +
          "parameter wire names must be unique.",
        function,
      )
      return false
    }
    return true
  }

  /**
   * The model-facing requiredness for the schema, honoring
   * [com.google.adk.kt.annotations.Param.required]; `AUTO` falls back to nullability.
   */
  private fun isRequiredParam(param: KSValueParameter): Boolean =
    when (requirednessName(param)) {
      "REQUIRED" -> true
      "OPTIONAL" -> false
      else -> !param.hasDefault && !param.type.resolve().isMarkedNullable
    }

  /**
   * Whether the generated `execute` must produce a non-null value: always for a non-null,
   * no-default parameter (otherwise the call would not compile), and whenever `REQUIRED` is set.
   * `OPTIONAL` on a non-null, no-default parameter is rejected earlier, so it never reaches here.
   */
  private fun executeRequired(param: KSValueParameter): Boolean {
    val isNullable = param.type.resolve().isMarkedNullable
    return (!param.hasDefault && !isNullable) || requirednessName(param) == "REQUIRED"
  }

  private fun requirednessName(param: KSValueParameter): String =
    enumArgName(paramAnnotation(param), "required") ?: "AUTO"

  /** The enum constant name of [annotation]'s [argName] argument, or null if it isn't there. */
  private fun enumArgName(annotation: KSAnnotation?, argName: String): String? {
    val raw =
      annotation?.arguments?.firstOrNull { it.name?.asString() == argName }?.value ?: return null
    return when (raw) {
      is KSType -> raw.declaration.simpleName.asString()
      is KSClassDeclaration -> raw.simpleName.asString()
      else -> raw.toString().substringAfterLast('.')
    }
  }

  private fun resolveDependencies(function: KSFunctionDeclaration) =
    if (function.containingFile != null) {
      Dependencies(aggregating = false, function.containingFile!!)
    } else {
      Dependencies(aggregating = false)
    }

  private fun buildSchema(
    type: KSType,
    description: String,
    visited: MutableSet<String>,
    path: String,
  ): CodeBlock? {
    val typeString = type.declaration.qualifiedName?.asString()
    val typeDeclaration = type.declaration as? KSClassDeclaration
    // Only a data class can hold itself; a list met twice on one path is not a cycle.
    val dataClassName = typeDeclaration?.takeIf { it.isDataClass() }?.qualifiedName?.asString()

    if (dataClassName != null) {
      if (visited.contains(dataClassName)) {
        logger.error(
          "Circular dependency detected in schema for type ${dataClassName} at path ${path}"
        )
        return null
      }
      visited.add(dataClassName)
    }

    val typeEnum =
      when {
        typeString == STRING_QUALIFIED_NAME -> "STRING"
        typeString == INT_QUALIFIED_NAME -> "INTEGER"
        typeString == DOUBLE_QUALIFIED_NAME || typeString == FLOAT_QUALIFIED_NAME -> "NUMBER"
        typeString == BOOLEAN_QUALIFIED_NAME -> "BOOLEAN"
        typeString in LIST_QUALIFIED_NAMES -> "ARRAY"
        typeString in MAP_QUALIFIED_NAMES -> "OBJECT"
        typeDeclaration?.classKind == ClassKind.ENUM_CLASS -> "STRING"
        typeDeclaration?.isDataClass() == true -> "OBJECT"
        else -> "STRING"
      }

    val resultBuilder = CodeBlock.builder()
    resultBuilder.add("%T(\n", Schema::class.asClassName())
    resultBuilder.indent()
    resultBuilder.add("type = %T.%L,\n", Type::class.asClassName(), typeEnum)
    resultBuilder.add("description = %S", description)
    // A nullable Kotlin type really does send JSON null, both as an argument the model may omit a
    // value for and as a returned value the runtime preserves, so the schema says so.
    if (type.isMarkedNullable) {
      resultBuilder.add(",\nnullable = true")
    }

    if (typeDeclaration?.classKind == ClassKind.ENUM_CLASS) {
      val enumValues =
        typeDeclaration.declarations
          .filterIsInstance<KSClassDeclaration>()
          .filter { it.classKind == ClassKind.ENUM_ENTRY }
          .map { it.simpleName.asString() }
          .toList()
      if (enumValues.isNotEmpty()) {
        resultBuilder.add(",\nenum = listOf(${enumValues.joinToString(", ") { "\"$it\"" }})")
      }
    }

    if (typeEnum == "OBJECT" && typeDeclaration?.isDataClass() == true) {
      val params = typeDeclaration.primaryConstructor?.parameters ?: emptyList()
      if (params.isNotEmpty()) {
        resultBuilder.add(",\nproperties = mapOf(\n")
        resultBuilder.indent()
        for (cp in params) {
          val pName = cp.name!!.asString()
          val pType = cp.type.resolve()
          val nestedSchema = buildSchema(pType, "", visited, "${path}.${pName}") ?: return null
          resultBuilder.add("%S to %L,\n", pName, nestedSchema)
        }
        resultBuilder.unindent()
        resultBuilder.add(")")
      }

      typeDeclaration.primaryConstructor
        ?.parameters
        ?.filter { !it.hasDefault && !it.type.resolve().isMarkedNullable }
        ?.mapNotNull { it.name?.asString() }
        ?.takeIf { it.isNotEmpty() }
        ?.let { required ->
          resultBuilder.add(",\nrequired = listOf(${required.joinToString(", ") { "\"$it\"" }})")
        }
    }

    if (typeEnum == "ARRAY") {
      val listTypeArg = type.arguments.firstOrNull()?.type?.resolve()
      if (listTypeArg == null) {
        logger.error("List type at path '${path}' is missing type arguments.", type.declaration)
        return null
      }
      val itemSchema = buildSchema(listTypeArg, "", visited, "${path}[]") ?: return null
      resultBuilder.add(",\nitems = %L", itemSchema)
    }

    resultBuilder.add("\n")
    resultBuilder.unindent()
    resultBuilder.add(")")

    if (dataClassName != null) visited.remove(dataClassName)
    return resultBuilder.build()
  }

  private fun KSClassDeclaration.isDataClass(): Boolean = modifiers.contains(Modifier.DATA)

  fun generateExtensions(
    classDeclaration: KSClassDeclaration?,
    file: KSFile?,
    tools: List<ClassName>,
    packageName: String,
  ) {
    val extensionName =
      classDeclaration?.toClassName()?.simpleNames?.joinToString("_")?.let {
        "${it}_GeneratedTools"
      } ?: file?.fileName?.removeSuffix(".kt")?.let { "${it}Kt_GeneratedTools" } ?: "GeneratedTools"
    val fileSpecBuilder = FileSpec.builder(packageName, extensionName)

    if (classDeclaration != null) {
      val funSpec =
        FunSpec.builder("generatedTools")
          .receiver(classDeclaration.toClassName())
          .returns(List::class.asClassName().parameterizedBy(FunctionTool::class.asClassName()))

      val codeBuilder = CodeBlock.builder()
      codeBuilder.add("return listOf(\n")
      for (tool in tools) {
        codeBuilder.add("  %T(this),\n", tool)
      }
      codeBuilder.add(")\n")
      funSpec.addCode(codeBuilder.build())
      fileSpecBuilder.addFunction(funSpec.build())
    } else if (file != null) {
      val fileName = file.fileName.removeSuffix(".kt")
      val funSpec =
        FunSpec.builder("get${fileName}GeneratedTools")
          .returns(List::class.asClassName().parameterizedBy(FunctionTool::class.asClassName()))

      val codeBuilder = CodeBlock.builder()
      codeBuilder.add("return listOf(\n")
      for (tool in tools) {
        codeBuilder.add("  %T(),\n", tool)
      }
      codeBuilder.add(")\n")
      funSpec.addCode(codeBuilder.build())
      fileSpecBuilder.addFunction(funSpec.build())
    }

    val dependencies = if (file != null) Dependencies(false, file) else Dependencies(false)
    fileSpecBuilder.build().writeTo(codeGenerator, dependencies)
  }

  // A template (%P), so a map key in [message] (`${key_items}`) names the actual key.
  private fun FunSpec.Builder.addFailure(message: String) {
    addStatement("return mapOf(%T.ERROR_KEY to %P)", FunctionTool::class.asClassName(), message)
  }

  /** Returns the missing-argument error naming [names], one per line, so the model can retry. */
  private fun FunSpec.Builder.addMissingFailure(names: CodeBlock) {
    addStatement(
      "return·mapOf(%T.ERROR_KEY·to·listOf(%P, %L, %S).joinToString(%L))",
      FunctionTool::class.asClassName(),
      "Invoking `\${this.name}()` failed as the following mandatory input parameters are not " +
        "present:",
      names,
      "You could retry calling this tool, but it is IMPORTANT for you to provide all the " +
        "mandatory parameters.",
      NEWLINE_LITERAL,
    )
  }

  /**
   * Returns the error for [name], an argument or a nested field such as `profile.address`, whose
   * value is not a [typeName]. A top-level argument is known to be present by then; a nested field
   * may be missing, which is a validation error on its argument rather than a missing argument.
   */
  private fun FunSpec.Builder.addTypeFailure(name: String, typeName: String) {
    addStatement(
      "return·mapOf(%T.ERROR_KEY·to·listOf(%P, %P, %S).joinToString(%L))",
      FunctionTool::class.asClassName(),
      "Invoking `\${this.name}()` failed due to argument validation errors:",
      // A template, so a map key in the path (`items["${key_items}"].field`) names the actual key.
      "Parameter '$name': expected type '$typeName'",
      "You could retry calling this tool with corrected argument types.",
      NEWLINE_LITERAL,
    )
  }

  companion object {
    private val STRING_QUALIFIED_NAME = String::class.qualifiedName
    private val INT_QUALIFIED_NAME = Int::class.qualifiedName
    private val BOOLEAN_QUALIFIED_NAME = Boolean::class.qualifiedName
    private val DOUBLE_QUALIFIED_NAME = Double::class.qualifiedName
    private val FLOAT_QUALIFIED_NAME = Float::class.qualifiedName
    private val UNIT_QUALIFIED_NAME = Unit::class.qualifiedName
    private val LIST_QUALIFIED_NAME = List::class.qualifiedName
    private val MAP_QUALIFIED_NAME = Map::class.qualifiedName
    // Hardcoded because Mutable*::class.qualifiedName resolves to the read-only name at runtime.
    private const val MUTABLE_LIST_QUALIFIED_NAME = "kotlin.collections.MutableList"
    private const val MUTABLE_MAP_QUALIFIED_NAME = "kotlin.collections.MutableMap"
    // Java collections reach KSP as the mutable variants, so accept both forms.
    private val LIST_QUALIFIED_NAMES = setOf(LIST_QUALIFIED_NAME, MUTABLE_LIST_QUALIFIED_NAME)
    private val MAP_QUALIFIED_NAMES = setOf(MAP_QUALIFIED_NAME, MUTABLE_MAP_QUALIFIED_NAME)
    private val ANY_QUALIFIED_NAME = Any::class.qualifiedName
    private val TOOL_ANNOTATION_QUALIFIED_NAME = ToolAnnotation::class.qualifiedName!!
    private val PARAM_ANNOTATION_QUALIFIED_NAME = ParamAnnotation::class.qualifiedName!!
    private val PART_QUALIFIED_NAME = Part::class.qualifiedName
    // ToolResultMedia.kt looks for media in the returned list, map or data class and one inside it.
    private const val MAX_CONTAINERS_AROUND_PART = 2
    // The source text of a "\n" literal; `%S` would render a newline as a multi-line raw string.
    private const val NEWLINE_LITERAL = "\"\\n\""
    // Where generated code reads a top-level argument; nested fields read their parent's raw map.
    private const val ARGS_ORIGIN = "args[%S]"
    // Accept an injected context parameter declared as either the base Context or ToolContext.
    private val CONTEXT_QUALIFIED_NAMES =
      setOfNotNull(Context::class.qualifiedName, ToolContext::class.qualifiedName)
    // CallbackContext is a Context subclass, but tool calls only receive a ToolContext at runtime;
    // reject it with a dedicated diagnostic.
    private val CALLBACK_CONTEXT_QUALIFIED_NAME = CallbackContext::class.qualifiedName
    private val PRIMITIVE_OR_STRING_QUALIFIED_NAMES =
      setOf(
        STRING_QUALIFIED_NAME,
        INT_QUALIFIED_NAME,
        DOUBLE_QUALIFIED_NAME,
        FLOAT_QUALIFIED_NAME,
        BOOLEAN_QUALIFIED_NAME,
      )

    private val FLOW = ClassName("kotlinx.coroutines.flow", "Flow")
    private val COMPLETION_STAGE = ClassName("java.util.concurrent", "CompletionStage")
    private val COMPLETION_STAGE_STAR = COMPLETION_STAGE.parameterizedBy(STAR)
    private val BASE_SINGLE_PUBLISHER_TOOL =
      ClassName("com.google.adk.kt.interop", "BaseSinglePublisherTool")
    private val FUNCTION_RESPONSE_QUALIFIED_NAME = FunctionResponse::class.qualifiedName
    private val PASS_THROUGH_QUALIFIED_NAMES =
      setOf(Event::class.qualifiedName, FUNCTION_RESPONSE_QUALIFIED_NAME, ANY_QUALIFIED_NAME)
    private val FLOW_MAP_MEMBER = MemberName("kotlinx.coroutines.flow", "map")
    private val ASFLOW_MEMBER = MemberName("kotlinx.coroutines.reactive", "asFlow")
    private val ASPUBLISHER_MEMBER = MemberName("kotlinx.coroutines.reactive", "asPublisher")
    private val FUTURE_AWAIT_MEMBER = MemberName("kotlinx.coroutines.future", "await")
    private val CURRENT_COROUTINE_CONTEXT_MEMBER =
      MemberName("kotlinx.coroutines", "currentCoroutineContext")
    private const val PUBLISHER_QUALIFIED_NAME = "org.reactivestreams.Publisher"
    private const val COMPLETION_STAGE_QUALIFIED_NAME = "java.util.concurrent.CompletionStage"
    private const val JAVA_VOID_QUALIFIED_NAME = "java.lang.Void"
    private const val SINGLE_RESULT_QUALIFIED_NAME = "com.google.adk.kt.interop.SingleResult"
    private const val LIVE_REQUEST_QUALIFIED_NAME = "com.google.adk.kt.agents.LiveRequest"

    /**
     * The annotation of class [qualifiedName] on this symbol, matched by its resolved type rather
     * than its short name so that an import alias or a `typealias` of it still matches.
     */
    private fun KSAnnotated.findAnnotation(qualifiedName: String): KSAnnotation? =
      annotations.firstOrNull {
        val declaration = it.annotationType.resolve().declaration
        val actual = if (declaration is KSTypeAlias) declaration.findActualType() else declaration
        actual.qualifiedName?.asString() == qualifiedName
      }

    /** Whether the class of [type] is [qualifiedName] or has it among its supertypes. */
    private fun isOrExtends(type: KSType, qualifiedName: String): Boolean {
      val declaration = type.declaration as? KSClassDeclaration ?: return false
      return declaration.qualifiedName?.asString() == qualifiedName ||
        declaration.getAllSuperTypes().any {
          it.declaration.qualifiedName?.asString() == qualifiedName
        }
    }

    /** Whether [type] is a [FLOW] or a subtype of one. */
    private fun isFlow(type: KSType): Boolean = isOrExtends(type, FLOW.canonicalName)

    /**
     * The `T` of [FLOW] as seen from the flow [type], resolved through any subtype's type
     * parameters, such as `List<Quote>` for `Paged<T> : Flow<List<T>>` used as `Paged<Quote>`.
     * Returns null when it is not concrete, as in `Flow<*>`. A Publisher's `T` resolves the same
     * way.
     */
    private fun flowElementType(type: KSType): KSType? {
      val declaration = type.declaration as? KSClassDeclaration ?: return null
      // A Publisher hands its `T` to `subscribe(Subscriber<in T>)` as a Flow does to `collect`.
      val (stream, consume) =
        if (isPublisher(type)) {
          PUBLISHER_QUALIFIED_NAME to "subscribe"
        } else {
          FLOW.canonicalName to "collect"
        }
      // asMemberOf reports a star-projected `T` as `Any`, so a star is caught here first.
      val parameter = flowParameterOf(declaration, stream)
      if (parameter != null) {
        val argument = type.arguments.getOrNull(declaration.typeParameters.indexOf(parameter))
        if (argument?.variance == Variance.STAR) return null
      }
      val flow =
        (sequenceOf(declaration) +
            declaration.getAllSuperTypes().mapNotNull { it.declaration as? KSClassDeclaration })
          .firstOrNull { it.qualifiedName?.asString() == stream } ?: return null
      val collect = flow.getDeclaredFunctions().firstOrNull { it.simpleName.asString() == consume }
      val collector = collect?.asMemberOf(type.makeNotNullable())?.parameterTypes?.singleOrNull()
      return collector?.arguments?.singleOrNull()?.type?.resolve()
    }

    /** The type parameter of [declaration] that [stream]'s `T` is bound to directly, if any. */
    private fun flowParameterOf(declaration: KSClassDeclaration, stream: String): KSTypeParameter? {
      if (declaration.qualifiedName?.asString() == stream) {
        return declaration.typeParameters.singleOrNull()
      }
      for (reference in declaration.superTypes) {
        val supertype = reference.resolve()
        val parent = supertype.declaration as? KSClassDeclaration ?: continue
        val parameter = flowParameterOf(parent, stream) ?: continue
        val argument = supertype.arguments.getOrNull(parent.typeParameters.indexOf(parameter))
        return argument?.type?.resolve()?.declaration as? KSTypeParameter
      }
      return null
    }

    /**
     * Whether a [FLOW] of [type] passes its values through unconverted (`Event`, `FunctionResponse`
     * or `Any`), for the runtime to route, unwrap or wrap.
     */
    private fun isPassThroughElement(type: KSType): Boolean =
      type.declaration.qualifiedName?.asString() in PASS_THROUGH_QUALIFIED_NAMES

    /** Whether [type] is a Reactive Streams Publisher, or a subtype such as RxJava's `Flowable`. */
    private fun isPublisher(type: KSType): Boolean = isOrExtends(type, PUBLISHER_QUALIFIED_NAME)

    /**
     * Whether [type] is a `java.util.concurrent.CompletionStage` (including `CompletableFuture`).
     */
    private fun isCompletionStage(type: KSType): Boolean =
      isOrExtends(type, COMPLETION_STAGE_QUALIFIED_NAME)

    /**
     * The `T` of `CompletionStage<T>` as seen from [type], resolved through any subtype's type
     * parameters. Returns null when star-projected, contravariant, or unresolvable.
     */
    private fun completionStageElementType(type: KSType): KSType? {
      val declaration = type.declaration as? KSClassDeclaration ?: return null
      val parameter = flowParameterOf(declaration, COMPLETION_STAGE_QUALIFIED_NAME)
      if (parameter != null) {
        val argument = type.arguments.getOrNull(declaration.typeParameters.indexOf(parameter))
        if (argument?.variance == Variance.STAR || argument?.variance == Variance.CONTRAVARIANT) {
          return null
        }
      }
      val stage =
        (sequenceOf(declaration) +
            declaration.getAllSuperTypes().mapNotNull { it.declaration as? KSClassDeclaration })
          .firstOrNull { it.qualifiedName?.asString() == COMPLETION_STAGE_QUALIFIED_NAME }
          ?: return null
      val toFuture =
        stage.getDeclaredFunctions().firstOrNull {
          it.simpleName.asString() == "toCompletableFuture"
        }
      val futureArg =
        toFuture?.asMemberOf(type.makeNotNullable())?.returnType?.arguments?.singleOrNull()
          ?: return null
      if (futureArg.variance == Variance.STAR || futureArg.variance == Variance.CONTRAVARIANT) {
        return null
      }
      return futureArg.type?.resolve()
    }

    /** Whether [type] is a Flow or a Publisher, which a live run streams. */
    private fun isStream(type: KSType): Boolean = isFlow(type) || isPublisher(type)

    /**
     * Whether [type] is the `Publisher<LiveRequest>` or `Publisher<out LiveRequest>` that receives
     * the run's input; a subtype such as `Flowable` or a nullable `LiveRequest?` element cannot
     * hold the `Publisher` the tool is handed.
     */
    private fun isLiveInputParameter(type: KSType): Boolean {
      if (type.declaration.qualifiedName?.asString() != PUBLISHER_QUALIFIED_NAME) return false
      val element = flowElementType(type)
      return element?.isMarkedNullable == false &&
        element.declaration.qualifiedName?.asString() == LIVE_REQUEST_QUALIFIED_NAME
    }

    /** Whether the framework, not the model, supplies a parameter of [type]. */
    private fun isInjectedParameter(type: KSType): Boolean =
      isContextParameter(type) || isLiveInputParameter(type)

    /** Returns true if [type] is an injected context parameter (`Context` or `ToolContext`). */
    private fun isContextParameter(type: KSType): Boolean =
      type.declaration.qualifiedName?.asString() in CONTEXT_QUALIFIED_NAMES
  }
}
