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

@file:OptIn(ExperimentalAuthApi::class, FrameworkInternalApi::class, SecretAccess::class)

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.auth.adkSecretRevealingJson
import com.google.adk.kt.events.Event
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.sessions.State
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable

@Serializable private data class Order(val id: String, val quantity: Int, val tags: List<String>)

@Serializable private sealed interface Shape

@Serializable private data class Square(val side: Long) : Shape

@Serializable private data class Circle(val radius: Double) : Shape

private class NotSerializable(val secret: String)

@Serializable private data class Defaults(val x: Int = 1, val y: String? = null)

@Serializable private data class Envelope(val meta: Map<String, @Contextual Any>)

class TypedStateTest {

  @Test
  fun updateStateTyped_storesTheJsonForm() {
    val context = Context(testInvocationContext())

    context.updateStateTyped("order", Order("o-1", 3, listOf("rush")))

    assertEquals(
      mapOf("id" to "o-1", "quantity" to 3L, "tags" to listOf("rush")),
      context.actions.stateDelta["order"],
    )
  }

  @Test
  fun readStateTyped_returnsTheSameValueLiveAndAfterAReload() {
    val order = Order("o-1", 3, listOf("rush"))
    val writer = Context(testInvocationContext())
    writer.updateStateTyped("order", order)
    writer.updateStateTyped("count", 7)

    val live = Context(testInvocationContext(session = sessionWith(writer.actions.stateDelta)))
    val reloaded = Context(testInvocationContext(session = sessionWith(reload(writer))))

    assertEquals(order, live.readStateTyped<Order>("order"))
    assertEquals(order, reloaded.readStateTyped<Order>("order"))
    assertEquals(7, live.readStateTyped<Int>("count"))
    assertEquals(7, reloaded.readStateTyped<Int>("count"))
  }

  @Test
  fun readStateTyped_returnsAPlainValueWrittenWithUpdateState() {
    val context = Context(testInvocationContext())

    context.updateState("order", mapOf("id" to "o-2", "quantity" to 1L, "tags" to emptyList<Any>()))
    context.updateState("count", 5L)

    assertEquals(Order("o-2", 1, emptyList()), context.readStateTyped<Order>("order"))
    assertEquals(5, context.readStateTyped<Int>("count"))
  }

  @Test
  fun readStateTyped_returnsASealedTypeThroughItsDiscriminator() {
    val context = Context(testInvocationContext())

    context.updateStateTyped<Shape>("shape", Square(4))

    assertEquals(Square(4), context.readStateTyped<Shape>("shape"))
    assertFalse(context.readStateTyped<Shape>("shape") is Circle)
  }

  @Test
  fun readStateTyped_returnsCollectionsOfTypedValues() {
    val context = Context(testInvocationContext())
    val orders = listOf(Order("a", 1, emptyList()), Order("b", 2, listOf("x")))

    context.updateStateTyped("orders", orders)
    context.updateStateTyped("byId", orders.associateBy { it.id })

    assertEquals(orders, context.readStateTyped<List<Order>>("orders"))
    assertEquals(orders.associateBy { it.id }, context.readStateTyped<Map<String, Order>>("byId"))
  }

  @Test
  fun readStateTyped_missingKey_returnsNull() {
    val context = Context(testInvocationContext())

    assertNull(context.readStateTyped<Order>("absent"))
  }

  @Test
  fun readStateTyped_removedKey_returnsNull() {
    val context = Context(testInvocationContext(session = sessionWith(mapOf("k" to 1L))))

    context.updateState("k", State.REMOVED)

    assertNull(context.readStateTyped<Int>("k"))
  }

  @Test
  fun readStateTyped_removalSentinelInCommittedState_returnsNull() {
    val session = testSession().also { it.state.putAll(mapOf("k" to State.REMOVED)) }
    val readonly: ReadonlyContext = testInvocationContext(session = session).toReadonlyContext()

    assertNull(readonly.readStateTyped<Int>("k"))
  }

  @Test
  fun readStateTyped_valueOfAnotherShape_throwsWithoutQuotingIt() {
    val context = Context(testInvocationContext())
    context.updateState("order", mapOf("note" to SECRET))

    val error = assertFailsWith<IllegalArgumentException> { context.readStateTyped<Order>("order") }

    assertContains(error.message.orEmpty(), "state key 'order'")
    assertFalse(SECRET in error.message.orEmpty())
  }

  @Test
  fun readStateTyped_fractionAsInteger_throws() {
    val context = Context(testInvocationContext())
    context.updateState("count", 2.5)

    assertFailsWith<IllegalArgumentException> { context.readStateTyped<Int>("count") }
  }

  @Test
  fun readStateTyped_onAReadonlyContext_readsCommittedState() {
    val writer = Context(testInvocationContext())
    writer.updateStateTyped("order", Order("o-1", 3, emptyList()))
    val readonly: ReadonlyContext =
      testInvocationContext(session = sessionWith(reload(writer))).toReadonlyContext()

    assertEquals(Order("o-1", 3, emptyList()), readonly.readStateTyped<Order>("order"))
  }

  @Test
  fun updateStateTyped_typeWithoutSerializer_throwsAndStoresNothing() {
    val context = Context(testInvocationContext())

    val error =
      assertFailsWith<IllegalArgumentException> {
        context.updateStateTyped("x", NotSerializable(SECRET))
      }

    assertContains(error.message.orEmpty(), "no serializer")
    assertFalse(SECRET in error.message.orEmpty())
    assertNull(context.actions.stateDelta["x"])
  }

  @Test
  fun updateStateTyped_credential_throwsAndStoresNothing() {
    val context = Context(testInvocationContext())
    val credential = AuthCredential.ApiKey(Secret(SECRET))
    val config =
      AuthConfig(
        authScheme = AuthScheme.ApiKey(name = "key", location = AuthScheme.ApiKey.Location.QUERY),
        rawAuthCredential = credential,
      )

    val errors =
      mapOf<String, () -> Unit>(
          "cred" to { context.updateStateTyped("cred", credential) },
          "config" to { context.updateStateTyped("config", config) },
          "secret" to { context.updateStateTyped("secret", Secret(SECRET)) },
          "creds" to
            {
              context.updateStateTyped<Map<String, Any>>("creds", mapOf("k" to listOf(credential)))
            },
          "env" to { context.updateStateTyped("env", Envelope(mapOf("c" to credential))) },
          "keys" to { context.updateStateTyped<Map<Any, String>>("keys", mapOf(credential to "v")) },
        )
        .mapValues { (_, write) -> assertFailsWith<IllegalArgumentException> { write() } }

    for ((key, error) in errors) {
      assertContains(error.message.orEmpty(), "state key '$key' holds a credential")
      assertContains(error.message.orEmpty(), "getAuthResponse")
      assertFalse(SECRET in error.message.orEmpty())
      assertNull(context.actions.stateDelta[key])
    }
    // Neither output nor session storage sees the secret.
    context.updateStateTyped("n", 1)
    val event = Event(actions = context.actions)
    assertFalse(SECRET in adkJson.encodeToString(Event.serializer(), event))
    assertFalse(SECRET in adkSecretRevealingJson.encodeToString(Event.serializer(), event))
  }

  @Test
  fun readStateTyped_credentialTypeOrTypedCredential_throws() {
    val credential = AuthCredential.ApiKey(Secret(SECRET))
    val session =
      sessionWith(mapOf("cred" to credential, "creds" to mapOf("k" to listOf(credential))))
    val context = Context(testInvocationContext(session = session))
    val readonly: ReadonlyContext = testInvocationContext(session = session).toReadonlyContext()

    val asCredential =
      assertFailsWith<IllegalArgumentException> { context.readStateTyped<AuthCredential>("cred") }
    val asSecret =
      assertFailsWith<IllegalArgumentException> { context.readStateTyped<Secret>("none") }
    val holding =
      listOf(
        assertFailsWith<IllegalArgumentException> { context.readStateTyped<String>("cred") },
        assertFailsWith<IllegalArgumentException> { readonly.readStateTyped<Any>("cred") },
        assertFailsWith<IllegalArgumentException> {
          context.readStateTyped<Map<String, Any>>("creds")
        },
      )

    assertContains(asCredential.message.orEmpty(), "state key 'cred' is read as AuthCredential")
    assertContains(asSecret.message.orEmpty(), "state key 'none' is read as Secret")
    for (error in holding) {
      assertContains(error.message.orEmpty(), "holds a credential")
    }
    for (error in holding + asCredential + asSecret) {
      assertFalse(SECRET in error.message.orEmpty())
    }
  }

  @Test
  fun updateStateTyped_contentWithFunctionCallAndResponse_readsItBack() {
    val content =
      Content(
        role = "model",
        parts =
          listOf(
            Part(functionCall = FunctionCall("lookup", mapOf("q" to "tea"), id = "c1")),
            Part(functionResponse = FunctionResponse("lookup", mapOf("r" to "green"), id = "c1")),
          ),
      )
    val writer = Context(testInvocationContext())

    writer.updateStateTyped("content", content)

    val reader = Context(testInvocationContext(session = sessionWith(reload(writer))))
    assertEquals(content, reader.readStateTyped<Content>("content"))
  }

  @Test
  fun updateStateTyped_valueStoredUnderTheDeclaredType() {
    val context = Context(testInvocationContext())
    val shape: Shape = Circle(1.5)

    context.updateStateTyped("shape", shape)

    assertIs<Map<*, *>>(context.actions.stateDelta["shape"])
    assertEquals(Circle(1.5), context.readStateTyped<Shape>("shape"))
  }

  @Test
  fun updateStateTyped_defaultAndNullFields_storesThemAndReadsBack() {
    val context = Context(testInvocationContext())

    context.updateStateTyped("d", Defaults())

    assertEquals(mapOf("x" to 1L, "y" to null), context.actions.stateDelta["d"])
    val reloaded = Context(testInvocationContext(session = sessionWith(reload(context))))
    assertEquals(Defaults(), reloaded.readStateTyped<Defaults>("d"))
  }

  @Test
  fun updateStateTyped_removed_removesTheKey() {
    val context = Context(testInvocationContext(session = sessionWith(mapOf("k" to "v"))))

    context.updateStateTyped("k", State.REMOVED)

    assertSame(State.REMOVED, context.actions.stateDelta["k"])
    assertNull(context.readStateTyped<String>("k"))
  }

  @Test
  fun updateStateTyped_nonFiniteNumber_throws() {
    val context = Context(testInvocationContext())

    assertFailsWith<IllegalArgumentException> { context.updateStateTyped("x", Double.NaN) }
    assertFailsWith<IllegalArgumentException> {
      context.updateStateTyped<Map<String, Any>>("m", mapOf("ns" to listOf(Double.NaN)))
    }
    assertNull(context.actions.stateDelta["x"])
    assertNull(context.actions.stateDelta["m"])
  }

  /**
   * The state delta [context] wrote, after the JSON round trip a persistent session service does.
   */
  private fun reload(context: Context): Map<String, Any> {
    val json = adkJson.encodeToString(Event.serializer(), Event(actions = context.actions))
    return adkJson.decodeFromString(Event.serializer(), json).actions.stateDelta
  }

  private fun sessionWith(state: Map<String, Any>) =
    testSession().also { it.state.putAll(state.filterValues { v -> v !== State.REMOVED }) }

  companion object {
    /** Session content that no failure message may quote. */
    private const val SECRET = "private-user-text"
  }
}
