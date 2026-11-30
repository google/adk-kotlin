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

package com.google.adk.kt

import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.serialization.Json
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.serialization.jsonElementToAny
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlin.math.abs
import kotlin.reflect.KType
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.serializerOrNull

/** Utility class for validating and inferring schemas. */
object SchemaUtils {

  /**
   * How many union alternatives a single validation may try before giving up.
   *
   * Nested unions are all checked against the same value, so the work grows with the product of the
   * branch counts rather than their sum, and a schema whose alternatives share objects can describe
   * millions of combinations in a handful of them. A real schema tries a few dozen alternatives, so
   * this leaves generous room while keeping the worst case in milliseconds.
   */
  internal const val MAX_UNION_CHECKS = 1000

  /** The union alternatives still available to one validation, shared across its recursion. */
  internal class UnionBudget {
    private var remaining = MAX_UNION_CHECKS

    /** Takes one alternative from the budget, or reports that none is left. */
    fun spend(): Boolean {
      if (remaining <= 0) return false
      remaining--
      return true
    }
  }

  /**
   * Signals that validation gave up rather than explore a schema's unions exhaustively.
   *
   * A distinct type so the reason survives being passed back up: the caller reports a type mismatch
   * for a property, which this is not, and relabelling it would hide the real cause.
   */
  internal class SchemaTooComplexException(message: String) : IllegalArgumentException(message)

  /** A key the schema does not declare, kept apart because its message names the key. */
  private class UndeclaredKeyException(message: String) : IllegalArgumentException(message)

  private fun <T> tooComplex(argsName: String): Result<T> =
    Result.failure(
      SchemaTooComplexException(
        "$argsName schema is too complex to validate: it tried more than $MAX_UNION_CHECKS union " +
          "alternatives, so its `anyOf` branches multiply out beyond what can be checked"
      )
    )

  /**
   * Names [value]'s type for a message that must not show the value itself, such as an error about
   * user data.
   */
  private fun typeName(value: Any?): String =
    if (value == null) "null" else (value::class.simpleName ?: "an unnamed type")

  /**
   * Matches a value against a schema type.
   *
   * @param value The value to match.
   * @param schema The schema to match against.
   * @param argsName The name of the arguments being validated (e.g., "Input" or "Output").
   * @return [Result.success] if the value matches the schema type, [Result.failure] wrapping an
   *   [IllegalArgumentException] otherwise.
   */
  private fun matchType(
    value: Any?,
    schema: Schema,
    argsName: String,
    budget: UnionBudget,
  ): Result<Unit> {
    // A schema that declares itself nullable has to accept null, or the validator contradicts the
    // schema it is validating against.
    if (value == null && schema.nullable == true) {
      return Result.success(Unit)
    }

    // A union is satisfied when any one member is, and it constrains the value on its own: a schema
    // carrying only `anyOf` has no type, which would otherwise be read as "no constraint".
    //
    // An object is the exception. It hands this whole schema to [validateMapOnSchema] below, which
    // reads the same union again under the rule that also enforces a member's `required`. Checking
    // it here too would spend the budget twice over per level and judge one union by two
    // definitions of a match -- and the looser one here never gets the last word anyway.
    val anyOf = schema.anyOf
    if (anyOf != null && schema.type != Type.OBJECT) {
      var matched = false
      for (member in anyOf) {
        if (!budget.spend()) return tooComplex(argsName)
        val memberResult = matchType(value, member, argsName, budget)
        if (memberResult.isSuccess) {
          matched = true
          break
        }
        // Giving up is not the same as not matching, and the reason only survives if it is carried
        // out of the loop: the budget can run out inside the last member, leaving no later `spend`
        // to report it.
        val failure = memberResult.exceptionOrNull()
        if (failure is SchemaTooComplexException) return Result.failure(failure)
      }
      if (!matched) {
        return Result.failure(
          IllegalArgumentException(
            "$argsName value does not match any allowed schema: ${typeName(value)}"
          )
        )
      }
    }

    val type = schema.type ?: return Result.success(Unit) // If type is not specified, assume match.

    val matches =
      when (type) {
        Type.STRING -> value is String
        // JSON decoders such as Gson read every number as a double, so `1.0` counts as an integer.
        Type.INTEGER -> value is Int || value is Long || exactWholeLong(value) != null
        Type.BOOLEAN -> value is Boolean
        Type.NUMBER -> value is Number
        Type.ARRAY -> {
          if (value !is Collection<*>) {
            return Result.failure(
              IllegalArgumentException("$argsName value is not a list: ${typeName(value)}")
            )
          }
          val itemSchema = schema.items ?: return Result.success(Unit)
          for (item in value) {
            // Each element gets its own budget. The budget bounds how far a *schema* multiplies
            // out; the length of a list is data, not schema, and one shared budget made a long
            // list of ordinary values report the schema as too complex to validate. Every element
            // is checked against the same sub-schema, so the work per element is what needs
            // bounding, and the total stays linear in what the model actually sent.
            matchType(item, itemSchema, argsName, UnionBudget()).onFailure {
              return Result.failure(it)
            }
          }
          true
        }
        Type.OBJECT -> {
          if (value !is Map<*, *>) {
            return Result.failure(
              IllegalArgumentException("$argsName value is not a map: ${typeName(value)}")
            )
          }
          @Suppress("UNCHECKED_CAST")
          return validateMapOnSchema(value as Map<String, Any?>, schema, argsName, budget).map {}
        }
        Type.NULL -> value == null
        // No declared type is no constraint, the same as an absent one. Rejecting here would fail
        // a value the schema never said anything about.
        Type.TYPE_UNSPECIFIED -> return Result.success(Unit)
      }

    return if (matches) {
      Result.success(Unit)
    } else {
      Result.failure(
        IllegalArgumentException(
          "$argsName value of type ${typeName(value)} does not match type $type"
        )
      )
    }
  }

  /**
   * How to name a schema in a validation error.
   *
   * [Schema] has far more fields than a typical one sets, so printing the data class buries the
   * mismatch under `=null` pairs. Only the shape a reader needs in order to see why the value was
   * rejected is reported.
   */
  private fun Schema.summary(): String =
    buildList {
        type?.let { add("type=$it") }
        properties?.keys?.let { add("properties=$it") }
        required?.let { add("required=$it") }
        anyOf?.let { add("anyOf=${it.size} alternatives") }
        enum?.let { add("enum=$it") }
      }
      .joinToString(prefix = "Schema(", postfix = ")")

  /**
   * Validates a map against a schema.
   *
   * @param args The map to validate.
   * @param schema The schema to validate against.
   * @param argsName The name of the arguments being validated (e.g., "Input" or "Output").
   * @return [Result.success] if the map matches the schema, [Result.failure] wrapping an
   *   [IllegalArgumentException] describing the first validation error otherwise.
   */
  fun validateMapOnSchema(args: Map<String, Any?>, schema: Schema, argsName: String): Result<Unit> =
    validateMapOnSchema(args, schema, argsName, UnionBudget()).map {}

  /**
   * Returns whether every key was checked against declared keys. A key counts as declared if
   * [schema] declares it, an enclosing schema does ([inherited]), or the `anyOf` member that
   * matched checked it, so a member need not repeat its parent's keys; with `additionalProperties =
   * false` a schema takes only its own keys, as [ValueCoercer] reads it. [enclosingChecksKeys] says
   * whether an enclosing schema rejects a key that no member checked.
   */
  private fun validateMapOnSchema(
    args: Map<String, Any?>,
    schema: Schema,
    argsName: String,
    budget: UnionBudget,
    inherited: Set<String> = emptySet(),
    enclosingChecksKeys: Boolean = false,
  ): Result<Boolean> {
    // What is being validated is a map, so a schema declaring some other type describes it in no
    // way at all. Nothing further down reads `type`: the key check is what used to turn a
    // non-object schema away, and it only runs for a schema that names properties. Rejecting here
    // keeps that from depending on whether properties happen to be declared, and it is the same
    // question the union walk below asks of each member.
    if (!schema.canDescribeAMap()) {
      return Result.failure(
        IllegalArgumentException(
          "$argsName schema does not describe an object: ${schema.summary()}"
        )
      )
    }
    val open = schema.additionalProperties != false
    // A closed schema without properties takes no key, as ValueCoercer reads it.
    val properties = schema.properties ?: if (open) null else emptyMap()
    // Whether an open schema here or above needs a matched member to cover a key it lacks.
    val checksKeys = open && (enclosingChecksKeys || properties != null)
    var memberCheckedKeys = false
    // Every alternative is a schema in its own right and the map has to satisfy one of them. That
    // is ANDed with whatever else this schema declares, the way `matchType` reads a union for a
    // value -- a schema does not stop meaning what it says because it also carries an `anyOf`.
    val anyOf = schema.anyOf
    if (anyOf != null) {
      val declared = inherited + properties?.keys.orEmpty()
      val keyLeftOver = checksKeys && args.keys.any { it !in declared }
      var matched = false
      for (member in anyOf) {
        if (!budget.spend()) return tooComplex(argsName)
        // The check at the top of this function would turn such a member away anyway, but doing it
        // here skips building a failure only to discard it -- this loop runs up to the budget's
        // thousand alternatives, and each rejection allocates a message describing the schema.
        if (!member.canDescribeAMap()) continue
        val memberResult = validateMapOnSchema(args, member, argsName, budget, declared, checksKeys)
        if (memberResult.isSuccess) {
          matched = true
          memberCheckedKeys = memberResult.getOrThrow()
          // A member that checked no keys may leave one that a later member declares.
          if (memberCheckedKeys || !keyLeftOver) break
          continue
        }
        // As in `matchType`: a member that exhausted the budget did not fail to match, and saying
        // so is only possible if the reason is carried out of the loop rather than dropped.
        val failure = memberResult.exceptionOrNull()
        if (failure is SchemaTooComplexException) return Result.failure(failure)
      }
      if (!matched) {
        return Result.failure(
          IllegalArgumentException("$argsName args match no allowed schema: ${schema.summary()}")
        )
      }
    }
    // Only a schema that names properties, or a closed one, can say a key does not belong. An open
    // schema that names none -- a union, a member of one, or an object left open on purpose -- is
    // describing something other than the key set, and reading its absent property map as "no key
    // is allowed" would reject every argument. An empty map is not the same statement: that one
    // does say no key is allowed, and is still enforced.
    if (properties != null) {
      for ((key, value) in args) {
        // Check if the argument is in the schema.
        if (!properties.containsKey(key)) {
          // An enclosing schema or the matched member checks a key it declares.
          if (open && (key in inherited || memberCheckedKeys)) continue
          return Result.failure(
            UndeclaredKeyException(
              "$argsName arg: $key doesn't exist in ${argsName.lowercase()} schema: ${schema.summary()}"
            )
          )
        }
        // Check if the argument type matches the schema type.
        matchType(value, properties[key]!!, argsName, budget).onFailure {
          if (it is SchemaTooComplexException) return Result.failure(it)
          return Result.failure(
            IllegalArgumentException(
              "$argsName arg: $key type does not match ${argsName.lowercase()} schema: ${schema.summary()}",
              it,
            )
          )
        }
      }
    }
    // Check if all required arguments are present.
    schema.required?.forEach { required ->
      if (!args.containsKey(required)) {
        return Result.failure(
          IllegalArgumentException("$argsName args does not contain required $required")
        )
      }
    }
    return Result.success(properties != null || memberCheckedKeys)
  }

  /**
   * Parses a model output string as JSON and validates it against a schema.
   *
   * Mirrors `SchemaUtils.validateOutputSchema` in the Java ADK and `validate_schema` in the Python
   * ADK: [output] is expected to be a JSON object that matches [schema]. Like the Python ADK, and
   * unlike the Java one, this fills in defaults for missing properties and strips a markdown code
   * fence wrapping the entire [output].
   *
   * Only top-level object schemas are supported: [output] must parse to a JSON object (it is
   * decoded via [Json.fromJsonToMap]). Top-level array or primitive schemas are not supported and
   * will yield a [Result.failure]. This matches the Java ADK; the Python ADK additionally supports
   * list/primitive output schemas.
   *
   * @param output The model output string to parse and validate.
   * @param schema The schema to validate against.
   * @return [Result.success] wrapping the parsed map, with whole-number doubles in integer fields
   *   converted to [Long] and each missing property's [Schema.default] filled in, if it is valid
   *   JSON matching [schema]; [Result.failure] if the string is not a valid JSON object or does not
   *   match the schema.
   */
  fun validateOutputSchema(output: String, schema: Schema): Result<Map<String, Any?>> =
    runCatching {
      val parsed = Json.fromJsonToMap(stripJsonCodeFence(output))
      validateMapOnSchema(parsed, schema, "Output").getOrThrow()
      parsed.normalizedBySchema(schema)
    }

  /**
   * Checks any [value] against [schema] with the rules [validateMapOnSchema] applies to an
   * argument, and returns it normalized by [normalizeBySchema], defaults filled in; a null [value]
   * passes. A [Content] becomes its text, read as JSON unless [schema] takes a string or the text
   * is not JSON. A failure names [argsName] and, for a map, a reason that names only parts of the
   * schema, but never the value.
   */
  @OptIn(FrameworkInternalApi::class)
  internal fun validateValue(
    value: Any?,
    schema: Schema,
    argsName: String = "value",
  ): Result<Any?> {
    if (value == null) return Result.success(null)
    val data =
      if (value !is Content) value
      else value.text().let { if (acceptsString(schema)) it else readJsonOrText(it) }
    val detail: String?
    if (data is Map<*, *>) {
      val args = data.entries.associate { (k, v) -> k.toString() to v }
      val failure = validateMapOnSchema(args, schema, "Value").exceptionOrNull()
      if (failure == null) return Result.success(args.normalizedBySchema(schema))
      // An undeclared key is data, so it goes unnamed; other messages name only the schema's parts.
      detail =
        if (failure is UndeclaredKeyException) "it has a key the schema does not declare"
        else failure.message
    } else {
      val failure = matchType(data, schema, "Value", UnionBudget()).exceptionOrNull()
      if (failure == null)
        return Result.success(normalizeBySchema(data, schema, fillDefaults = true))
      // A nested map failure can name an undeclared key, which is data; only budget exhaustion is
      // shown.
      detail = (failure as? SchemaTooComplexException)?.message
    }
    val suffix = detail?.let { ": $it" } ?: "."
    return Result.failure(
      IllegalArgumentException("validation error: $argsName does not match its schema$suffix")
    )
  }

  /** Whether a map or list [value] passes [validateValue] for [schema], without normalizing it. */
  internal fun matches(value: Any, schema: Schema): Boolean =
    if (value is Map<*, *>) {
      val args = value.entries.associate { (k, v) -> k.toString() to v }
      validateMapOnSchema(args, schema, "Value").isSuccess
    } else {
      matchType(value, schema, "Value", UnionBudget()).isSuccess
    }

  /**
   * Strips any surrounding markdown code fence from model text [output] and parses it as JSON
   * against [schema]; a JSON `null` fails unless [schema] accepts null. If that fails and [schema]
   * accepts a string, returns the raw text. Blank text returns null.
   */
  internal fun parseModelOutput(schema: Schema, output: String): Any? {
    if (output.isBlank()) return null
    val parsed =
      readJson(stripJsonCodeFence(output)).mapCatching {
        require(it != null || matchType(null, schema, "Value", UnionBudget()).isSuccess) {
          "validation error: value does not match its schema."
        }
        validateValue(it, schema).getOrThrow()
      }
    return if (parsed.isFailure && acceptsString(schema)) output else parsed.getOrThrow()
  }

  /**
   * Strips a markdown code fence (such as ` ```json ... ``` `) when it wraps the entire [text],
   * which a model sometimes adds to structured output; otherwise returns [text] unchanged.
   */
  internal fun stripJsonCodeFence(text: String): String {
    val stripped = text.trim()
    if (stripped.length < 6 || !stripped.startsWith("```") || !stripped.endsWith("```")) return text
    // Slicing instead of one regex over the whole text, so an unclosed fence cannot backtrack.
    return stripped.substring(3, stripped.length - 3).replaceFirst(FENCE_LANGUAGE, "").trim()
  }

  /**
   * Matches an opening fence's language tag, such as `json`. The tag must start with a letter and
   * precede either whitespace and more content, or `{`, `[`, or `"` directly, so content such as
   * `1e-5` or `true` never matches as a tag.
   */
  private val FENCE_LANGUAGE = Regex("^[ \t]*[A-Za-z][A-Za-z0-9_+.-]*(?=\\s+\\S|[\\[{\"])")

  /**
   * Returns [value] as [schema] reads it, with defaults filled in; a null passes every schema, as
   * no output upstream.
   */
  internal fun checkedValue(value: Any?, schema: Schema, what: String): Any? =
    if (value == null) null
    else ValueCoercer.coerceValue(value, schema, what, fillDefaults = true).getOrThrow()

  /**
   * Checks [value] with [validateValue] and with the check a node runs on its input and output
   * ([checkedValue]), and returns [validateValue]'s result or the first failure; a null passes.
   * validateValue rejects quoted numbers and the node's check rejects values outside an enum, so a
   * value that passes here also passes a node with this [schema].
   */
  internal fun validateForNode(
    value: Any?,
    schema: Schema,
    argsName: String = "value",
  ): Result<Any?> {
    val validated = validateValue(value, schema, argsName)
    if (validated.isFailure || value == null) return validated
    val checked = ValueCoercer.coerceValue(value, schema, argsName, fillDefaults = true)
    return if (checked.isFailure) checked else validated
  }

  /** Whether [schema] takes a string, directly or through an `anyOf` alternative. */
  internal fun acceptsString(schema: Schema): Boolean =
    schema.type == Type.STRING || schema.anyOf.orEmpty().any { acceptsString(it) }

  /**
   * Reads [text] as JSON into plain Kotlin values. Fails for text that is not strict JSON, such as
   * an unquoted word the parser alone accepts as a literal, and for text nested more than
   * [MAX_JSON_DEPTH] levels deep. The failure message never quotes the text.
   */
  @OptIn(FrameworkInternalApi::class)
  internal fun readJson(text: String): Result<Any?> {
    val element =
      readJsonElement(text)
        ?: return Result.failure(
          IllegalArgumentException("validation error: value is not valid JSON.")
        )
    return Result.success(jsonElementToAny(element))
  }

  /**
   * Returns [text] read as JSON into plain Kotlin values, or [text] itself if it is not strict JSON
   * or is nested too deep to read.
   */
  @FrameworkInternalApi fun readJsonOrText(text: String): Any? = readJson(text).getOrDefault(text)

  /** Reads [text] into a [JsonElement], or returns null where [readJson] would fail. */
  @OptIn(FrameworkInternalApi::class)
  internal fun readJsonElement(text: String): JsonElement? {
    if (nestsTooDeep(text)) return null
    val element =
      try {
        adkJson.parseToJsonElement(text)
      } catch (e: SerializationException) {
        null
      }
    return element?.takeIf { isStrictJson(it) }
  }

  /**
   * The deepest nesting [readJson] reads, the cap ADK Python's BigQuery plugin uses. Parsing and
   * converting recurse once per level, so deeper text could overflow the stack.
   */
  internal const val MAX_JSON_DEPTH = 1_000

  /**
   * Whether [text] opens more than [MAX_JSON_DEPTH] arrays or objects at once, ignoring strings.
   */
  private fun nestsTooDeep(text: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
      when {
        escaped -> escaped = false
        inString && c == '\\' -> escaped = true
        inString -> inString = c != '"'
        c == '"' -> inString = true
        c == '[' || c == '{' -> if (++depth > MAX_JSON_DEPTH) return true
        c == ']' || c == '}' -> depth--
      }
    }
    return false
  }

  /** A JSON integer literal without a fractional or exponent part. */
  internal val JSON_INTEGER = Regex("""-?(0|[1-9]\d*)""")

  /** A JSON number literal, which has no plus sign, extra leading zero, whitespace or suffix. */
  internal val JSON_NUMBER = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

  /** Whether [element] is strict JSON, with no non-finite number or unquoted literal. */
  internal fun isStrictJson(element: JsonElement): Boolean =
    when (element) {
      is JsonObject -> element.values.all { isStrictJson(it) }
      is JsonArray -> element.all { isStrictJson(it) }
      is JsonPrimitive ->
        element is JsonNull ||
          element.isString ||
          element.content.toBooleanStrictOrNull() != null ||
          (JSON_NUMBER.matches(element.content) && element.doubleOrNull?.isFinite() == true)
    }

  /**
   * Infers a [Schema] for the JSON form of [kType] from its serializer, or `null` when it has none
   * or its shape cannot be described, such as `Any`, `Unit` or a polymorphic class. With
   * [forOutput], every class field is required; a field marked `@EncodeDefault(NEVER)` is the
   * exception this misses.
   */
  @OptIn(FrameworkInternalApi::class)
  internal fun inferSchema(kType: KType, forOutput: Boolean = false): Schema? {
    val nullable = if (kType.isMarkedNullable) true else null
    return when (kType.classifier) {
      // Neither has a serializer, but a value of either has a JSON form.
      Number::class -> Schema(type = Type.NUMBER, nullable = nullable)
      CharSequence::class -> Schema(type = Type.STRING, nullable = nullable)
      // A port carries a ByteArray as base64 text.
      ByteArray::class -> Schema(type = Type.STRING, nullable = nullable)
      else ->
        serializerFor(kType)?.descriptor?.let {
          schemaOf(it, kType.isMarkedNullable, forOutput = forOutput)
        }
    }
  }

  /** Returns the [adkJson] serializer for [kType], or `null` when there is none. */
  @OptIn(FrameworkInternalApi::class)
  internal fun serializerFor(kType: KType): KSerializer<Any?>? =
    try {
      adkJson.serializersModule.serializerOrNull(kType)
    } catch (e: Exception) {
      // A star projection, a type parameter, or a private object has no usable serializer.
      null
    }

  /**
   * Maps [descriptor] to the [Schema] of its JSON form, or `null` when that form is unconstrained
   * or cannot be described. A list of undescribable elements still maps to an array, a map to an
   * object, and a class field to an unconstrained schema; [forOutput] works as in [inferSchema].
   */
  private fun schemaOf(
    descriptor: SerialDescriptor,
    nullable: Boolean,
    forOutput: Boolean = false,
  ): Schema? = SchemaInference(forOutput).describe(descriptor, nullable).takeUnless { it === CYCLE }

  /** Marks a type that contains itself; it propagates up so the whole type has no schema. */
  private val CYCLE = Schema()

  /** JSON element types whose descriptor claims a narrower shape than the values they hold. */
  private val UNDESCRIBED_JSON_TYPES =
    setOf(
      JsonPrimitive.serializer().descriptor.serialName,
      JsonNull.serializer().descriptor.serialName,
    )

  /**
   * One [schemaOf] walk, tracking the classes it is inside; [forOutput] works as in [inferSchema].
   */
  private class SchemaInference(private val forOutput: Boolean) {
    private val visited = mutableSetOf<SerialDescriptor>()

    fun describe(descriptor: SerialDescriptor, nullable: Boolean): Schema? {
      val isNullable = nullable || descriptor.isNullable
      if (descriptor.isInline) return describe(descriptor.getElementDescriptor(0), isNullable)
      if (descriptor.serialName.removeSuffix("?") in UNDESCRIBED_JSON_TYPES) return null
      val nullableFlag = if (isNullable) true else null
      return when (descriptor.kind) {
        PrimitiveKind.STRING,
        PrimitiveKind.CHAR -> Schema(type = Type.STRING, nullable = nullableFlag)
        PrimitiveKind.INT,
        PrimitiveKind.LONG,
        PrimitiveKind.SHORT,
        PrimitiveKind.BYTE -> Schema(type = Type.INTEGER, nullable = nullableFlag)
        PrimitiveKind.FLOAT,
        PrimitiveKind.DOUBLE -> Schema(type = Type.NUMBER, nullable = nullableFlag)
        PrimitiveKind.BOOLEAN -> Schema(type = Type.BOOLEAN, nullable = nullableFlag)
        SerialKind.ENUM ->
          Schema(
            type = Type.STRING,
            enum = List(descriptor.elementsCount) { descriptor.getElementName(it) },
            nullable = nullableFlag,
          )
        StructureKind.LIST -> {
          val items = describe(descriptor.getElementDescriptor(0), nullable = false)
          if (items === CYCLE) CYCLE
          else Schema(type = Type.ARRAY, items = items, nullable = nullableFlag)
        }
        StructureKind.MAP -> Schema(type = Type.OBJECT, nullable = nullableFlag)
        StructureKind.CLASS -> classSchemaOf(descriptor, nullableFlag)
        // No shape to describe; this also keeps the recursive JsonElement descriptor finite.
        else -> null
      }
    }

    private fun classSchemaOf(descriptor: SerialDescriptor, nullable: Boolean?): Schema? {
      // Generated descriptors compare type arguments, so Box<Box<Int>> is not mistaken for a cycle.
      if (!visited.add(descriptor)) return CYCLE
      try {
        val properties = mutableMapOf<String, Schema>()
        val required = mutableListOf<String>()
        for (i in 0 until descriptor.elementsCount) {
          val name = descriptor.getElementName(i)
          val property = describe(descriptor.getElementDescriptor(i), nullable = false)
          if (property === CYCLE) return CYCLE
          // A field with no describable shape, such as a JsonElement, is unconstrained.
          properties[name] = property ?: Schema()
          if (forOutput || !descriptor.isElementOptional(i)) required += name
        }
        return Schema(
          type = Type.OBJECT,
          properties = properties,
          required = required.ifEmpty { null },
          nullable = nullable,
          additionalProperties = false,
        )
      } finally {
        visited.remove(descriptor)
      }
    }
  }
}

/**
 * Returns whether an output of this schema can be wired into an input expecting [target].
 *
 * Examples that fit:
 * - Same type (`STRING` -> `STRING`), or `INTEGER` widening to `NUMBER`.
 * - A narrower enum into a wider one (`["red"]` -> `["red", "blue"]` or `STRING`).
 * - An object with at least the target's required properties (`{id, note}` -> `{id}`).
 * - A single type into an `anyOf` that includes it (`INTEGER` -> `anyOf[INTEGER, STRING]`).
 * - An unconstrained schema (no `type`, e.g. `Schema()`, an open `OBJECT` with no `properties`, or
 *   an `ARRAY` with no `items`), which passes static validation and is checked at runtime.
 *
 * Examples that do not fit:
 * - Incompatible types (`STRING` -> `INTEGER`, or `NUMBER` narrowing to `INTEGER`).
 * - Nullable source into a non-nullable target (`INTEGER?` -> `INTEGER`).
 * - Object missing a property that [target] requires, or carrying a property that violates
 *   `target.additionalProperties = false`.
 * - An `anyOf` schema where some branch does not fit [target] (`anyOf[INTEGER, STRING]` ->
 *   `INTEGER`).
 */
internal fun Schema.fitsInto(target: Schema): Boolean {
  // 1. Identical schemas always fit (including an `anyOf` schema compared against itself).
  if (this == target) return true

  // 2. Source (`this`) has `anyOf`: its own top-level constraints and EVERY branch in `this.anyOf`
  //    must fit into `target`.
  if (anyOf != null) return sourceAnyOfFitsInto(anyOf, target)

  // 3. Source can produce null, so `target` must accept null.
  if ((nullable == true || type == Type.NULL) && !target.acceptsNull()) return false

  // 4. Source is strictly NULL, and `target` accepts null.
  if (type == Type.NULL) return true

  // 5. Nullability is satisfied; check the remaining non-null constraints.
  if (nullable == true) return copy(nullable = null).fitsInto(target)

  // 6. Source has no declared type, but restricts values to an `enum`: every enum entry must fit.
  if (declaredType == null && enum != null) return enumFitsInto(enum, target)

  // 7. Target has `anyOf`: source (`this`) must satisfy `target`'s top-level constraints and fit
  //    into AT LEAST ONE branch of `target.anyOf`.
  if (target.anyOf != null) {
    return fitsInto(target.copy(anyOf = null)) && target.anyOf.any { fitsInto(it) }
  }

  // 8. Any other source with no declared type (e.g. `Schema()`) is checked at runtime.
  if (declaredType == null) return true

  // 9. Target restricts values to an `enum`: source must declare an `enum` within `target.enum`.
  if (target.enum != null && (enum == null || !target.enum.containsAll(enum))) return false

  // 10. Both schemas declare a type: they must match (or widen `INTEGER` -> `NUMBER`).
  if (
    target.declaredType != null &&
      target.type != type &&
      !(type == Type.INTEGER && target.type == Type.NUMBER)
  ) {
    return false
  }

  // 11. For arrays and objects, recursively check element and property schemas.
  return when (type) {
    Type.ARRAY -> target.items == null || items == null || items.fitsInto(target.items)
    Type.OBJECT -> objectFitsInto(target)
    else -> true
  }
}

/**
 * Checks whether a source schema (`this`) that declares `anyOf` [alternatives] fits into [target].
 *
 * Since the source can produce a value from any branch in [alternatives], BOTH the source's own
 * top-level constraints (without `anyOf`) AND every branch in [alternatives] must fit into
 * [target].
 */
private fun Schema.sourceAnyOfFitsInto(alternatives: List<Schema>, target: Schema): Boolean {
  val takesNull = acceptsNull()
  if (takesNull && !target.acceptsNull()) return false
  // If the parent schema rejects null (e.g. `type = STRING, nullable = false`), strip `NULL` and
  // `nullable` from the branches so only their non-null values are checked.
  val branches =
    if (takesNull) alternatives
    else alternatives.filter { it.type != Type.NULL }.map { it.copy(nullable = null) }
  // An untyped union admits only its branches' values, so own keys, items or an enum take their
  // common type, if they share one. An own part with none of these is checked by its branches.
  val commonType =
    branches.filter { it.type != Type.NULL }.map { it.impliedType() }.distinct().singleOrNull()
  val constrainsItself = impliedType() != null || enum != null
  val ownType =
    if (declaredType == null && constrainsItself && commonType != null) commonType else type
  val own = copy(anyOf = null, type = ownType, nullable = if (takesNull) true else nullable)
  val parentHasType = declaredType != null
  return own.fitsInto(target) &&
    branches.all { branch ->
      // A branch inside `anyOf` that omits `type` (e.g. `{required: ["id"]}` under a `type =
      // OBJECT` parent) inherits the parent's `type`.
      val branchWithType =
        if (branch.declaredType == null && parentHasType) {
          branch.copy(type = type)
        } else {
          branch
        }
      branchWithType.fitsInto(target)
    }
}

/** Whether each value of [enum], and the literal it spells such as 1 for "1", fits [target]. */
private fun enumFitsInto(enum: List<String>, target: Schema): Boolean = enum.all { value ->
  val literal = SchemaUtils.readJson(value).getOrNull()?.takeIf { it !is String }
  listOfNotNull(value, literal).all {
    ValueCoercer.coerceValue(it, target, fillDefaults = false).isSuccess
  }
}

/**
 * Whether this schema accepts `null`: when `nullable = true`, `type = NULL`, or when `type` is
 * unspecified without an `enum` (and, if `anyOf` is present, at least one branch accepts `null`).
 */
internal fun Schema.acceptsNull(): Boolean =
  nullable == true ||
    type == Type.NULL ||
    (declaredType == null && enum == null && (anyOf?.any { it.acceptsNull() } ?: true))

/** Returns this map normalized by [normalizeBySchema] with defaults filled in, keyed by strings. */
internal fun Map<*, *>.normalizedBySchema(schema: Schema): Map<String, Any?> =
  (normalizeBySchema(this, schema, fillDefaults = true) as Map<*, *>).entries.associate {
    (key, value) ->
    key.toString() to value
  }

/**
 * Returns [value] normalized for [schema]: each whole-number double typed as an integer becomes a
 * [Long], and, with [fillDefaults], an object gains the [Schema.default] of each missing property.
 * The schema's own `properties`, `additionalProperties` and `items` come first; `anyOf` decides
 * only where the schema declares none of them, and a map or list follows the first branch that
 * validates it.
 *
 * Not [ValueCoercer.coerceValue], which also rejects enum mismatches and undeclared keys that
 * validation accepts.
 */
internal fun normalizeBySchema(value: Any?, schema: Schema?, fillDefaults: Boolean): Any? {
  if (schema == null) return value
  val branches = schema.anyOf?.filter { it.type != Type.NULL }.orEmpty()
  return when {
    value is Map<*, *> && (schema.properties != null || schema.extraSchema() != null) ->
      buildMap {
        for ((key, item) in value) {
          val name = key.toString()
          val itemSchema = schema.properties?.get(name) ?: schema.extraSchema()
          put(name, normalizeBySchema(item, itemSchema, fillDefaults))
        }
        if (fillDefaults) schema.putMissingDefaults(this)
      }
    value is List<*> && schema.items != null ->
      value.map { normalizeBySchema(it, schema.items, fillDefaults) }
    schema.type == Type.INTEGER -> exactWholeLong(value) ?: value
    branches.size == 1 -> normalizeBySchema(value, branches.single(), fillDefaults)
    // Like pydantic's union matching, the first branch that validates a map or list types it.
    value is Map<*, *> || value is List<*> ->
      branches
        .firstOrNull { SchemaUtils.matches(value, it) }
        ?.let { normalizeBySchema(value, it, fillDefaults) } ?: value
    // No NUMBER branch, so a whole double can only have matched INTEGER.
    branches.any { it.type == Type.INTEGER } && branches.none { it.type == Type.NUMBER } ->
      exactWholeLong(value) ?: value
    else -> value
  }
}

/**
 * [value] as a [Long] if it is a whole [Double] or [Float] that a double holds exactly, at most
 * 2^53 - 1 in magnitude; otherwise null. A larger JSON integer may already be rounded.
 */
private fun exactWholeLong(value: Any?): Long? {
  val number = (value as? Double) ?: (value as? Float)?.toDouble() ?: return null
  if (number % 1.0 != 0.0 || abs(number) > MAX_EXACT_DOUBLE_INTEGER) return null
  return number.toLong()
}

private const val MAX_EXACT_DOUBLE_INTEGER = 9_007_199_254_740_991.0

/**
 * Whether this schema could describe a map at all.
 *
 * A schema that declares no type constrains nothing, so it can; one that declares `OBJECT`
 * obviously can; one that declares any other type cannot, whatever else it says.
 */
internal fun Schema.canDescribeAMap(): Boolean = declaredType == null || type == Type.OBJECT

/** This schema's type, or null when it declares none. */
internal val Schema.declaredType: Type?
  get() = type.takeUnless { it == Type.TYPE_UNSPECIFIED }

/** Whether this schema constrains an object's keys; `additionalProperties = true` does not. */
internal fun Schema.declaresKeys(): Boolean =
  properties != null ||
    required != null ||
    (additionalProperties != null && additionalProperties != true)

/** This schema's type, or for an untyped schema the shape its keys or items describe. */
internal fun Schema.impliedType(): Type? =
  declaredType
    ?: when {
      declaresKeys() -> Type.OBJECT
      items != null -> Type.ARRAY
      else -> null
    }

/** Whether this schema, and each of its `anyOf` members, implies an object and nothing else. */
internal fun Schema.describesOnlyObjects(): Boolean =
  (listOf(this) + anyOf.orEmpty()).all { it.impliedType() == Type.OBJECT && it.nullable != true }

/**
 * Puts into [values] the [Schema.default] of each declared property missing from [values]. Like
 * pydantic, it does not validate the default.
 */
internal fun Schema.putMissingDefaults(values: MutableMap<String, Any?>) {
  properties?.forEach { (name, property) ->
    if (name !in values && property.default != null) values[name] = property.default
  }
}

/** The schema `additionalProperties` gives each undeclared key: a [Schema], or a JSON object. */
@OptIn(FrameworkInternalApi::class)
internal fun Schema.extraSchema(): Schema? =
  when (val extras = additionalProperties) {
    is Schema -> extras
    is Map<*, *> -> adkJson.decodeFromJsonElement(Schema.serializer(), anyToJsonElement(extras))
    else -> null
  }

private fun Schema.objectFitsInto(target: Schema): Boolean {
  // An open object schema with no key constraints is checked at runtime.
  if (!declaresKeys()) return true
  val given = properties.orEmpty()
  val wanted = target.properties.orEmpty()
  val targetRequired = target.required.orEmpty()
  // Every key required by `target` must also be required by this schema, and declared if `target`
  // declares its schema.
  if (!required.orEmpty().containsAll(targetRequired)) return false
  if (targetRequired.any { it in wanted && it !in given }) return false
  val targetExtras = target.additionalProperties
  // A key this schema requires must be one a closed target accepts.
  if (targetExtras == false && required.orEmpty().any { it !in wanted }) return false
  val targetExtraSchema = target.extraSchema()
  val sourceExtraSchema = extraSchema()
  if (
    sourceExtraSchema != null &&
      targetExtraSchema != null &&
      !sourceExtraSchema.fitsInto(targetExtraSchema)
  ) {
    return false
  }
  return given.all { (name, property) ->
    val declared = wanted[name]
    when {
      declared != null -> property.fitsInto(declared)
      targetExtras == false -> false
      else -> targetExtraSchema == null || property.fitsInto(targetExtraSchema)
    }
  }
}
