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

@file:OptIn(
  ExperimentalAuthApi::class,
  ExperimentalWorkflowApi::class,
  FrameworkInternalApi::class,
  SecretAccess::class,
)

package com.google.adk.kt.agents

import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.ExperimentalWorkflowApi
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

@Serializable private data class Envelope(val meta: Map<String, @Contextual Any>)

/** Session content that no failure message may quote. */
private const val SECRET = "private-user-text"

class TypedStateTest {

  @Test
  fun setState_storesTheJsonForm() {
    val context = Context(testInvocationContext())

    context.setState("order", Order("o-1", 3, listOf("rush")))

    assertEquals(
      mapOf("id" to "o-1", "quantity" to 3L, "tags" to listOf("rush")),
      context.actions.stateDelta["order"],
    )
  }

  @Test
  fun getState_readsTheSameValueLiveAndAfterAReload() {
    val order = Order("o-1", 3, listOf("rush"))
    val writer = Context(testInvocationContext())
    writer.setState("order", order)
    writer.setState("count", 7)

    val live = Context(testInvocationContext(session = sessionWith(writer.actions.stateDelta)))
    val reloaded = Context(testInvocationContext(session = sessionWith(reload(writer))))

    assertEquals(order, live.getState<Order>("order"))
    assertEquals(order, reloaded.getState<Order>("order"))
    assertEquals(7, live.getState<Int>("count"))
    assertEquals(7, reloaded.getState<Int>("count"))
  }

  @Test
  fun getState_readsAPlainValueWrittenWithUpdateState() {
    val context = Context(testInvocationContext())

    context.updateState("order", mapOf("id" to "o-2", "quantity" to 1L, "tags" to emptyList<Any>()))
    context.updateState("count", 5L)

    assertEquals(Order("o-2", 1, emptyList()), context.getState<Order>("order"))
    assertEquals(5, context.getState<Int>("count"))
  }

  @Test
  fun getState_readsASealedTypeThroughItsDiscriminator() {
    val context = Context(testInvocationContext())

    context.setState<Shape>("shape", Square(4))

    assertEquals(Square(4), context.getState<Shape>("shape"))
    assertFalse(context.getState<Shape>("shape") is Circle)
  }

  @Test
  fun getState_readsCollectionsOfTypedValues() {
    val context = Context(testInvocationContext())
    val orders = listOf(Order("a", 1, emptyList()), Order("b", 2, listOf("x")))

    context.setState("orders", orders)
    context.setState("byId", orders.associateBy { it.id })

    assertEquals(orders, context.getState<List<Order>>("orders"))
    assertEquals(orders.associateBy { it.id }, context.getState<Map<String, Order>>("byId"))
  }

  @Test
  fun getState_missingKey_returnsNull() {
    val context = Context(testInvocationContext())

    assertNull(context.getState<Order>("absent"))
  }

  @Test
  fun getState_removedKey_returnsNull() {
    val context = Context(testInvocationContext(session = sessionWith(mapOf("k" to 1L))))

    context.updateState("k", State.REMOVED)

    assertNull(context.getState<Int>("k"))
  }

  @Test
  fun getState_removalSentinelInCommittedState_returnsNull() {
    val session = testSession().also { it.state.putAll(mapOf("k" to State.REMOVED)) }
    val readonly: ReadonlyContext = testInvocationContext(session = session).toReadonlyContext()

    assertNull(readonly.getState<Int>("k"))
  }

  @Test
  fun getState_valueOfAnotherShape_throwsWithoutQuotingIt() {
    val context = Context(testInvocationContext())
    context.updateState("order", mapOf("note" to SECRET))

    val error = assertFailsWith<IllegalArgumentException> { context.getState<Order>("order") }

    assertContains(error.message.orEmpty(), "state key 'order'")
    assertFalse(SECRET in error.message.orEmpty())
  }

  @Test
  fun getState_fractionAsInteger_throws() {
    val context = Context(testInvocationContext())
    context.updateState("count", 2.5)

    assertFailsWith<IllegalArgumentException> { context.getState<Int>("count") }
  }

  @Test
  fun getState_onAReadonlyContext_readsCommittedState() {
    val writer = Context(testInvocationContext())
    writer.setState("order", Order("o-1", 3, emptyList()))
    val readonly: ReadonlyContext =
      testInvocationContext(session = sessionWith(reload(writer))).toReadonlyContext()

    assertEquals(Order("o-1", 3, emptyList()), readonly.getState<Order>("order"))
  }

  @Test
  fun setState_typeWithoutSerializer_throwsAndStoresNothing() {
    val context = Context(testInvocationContext())

    val error =
      assertFailsWith<IllegalArgumentException> { context.setState("x", NotSerializable(SECRET)) }

    assertContains(error.message.orEmpty(), "no serializer")
    assertFalse(SECRET in error.message.orEmpty())
    assertNull(context.actions.stateDelta["x"])
  }

  @Test
  fun setState_valueStoredUnderTheDeclaredType() {
    val context = Context(testInvocationContext())
    val shape: Shape = Circle(1.5)

    context.setState("shape", shape)

    assertIs<Map<*, *>>(context.actions.stateDelta["shape"])
    assertEquals(Circle(1.5), context.getState<Shape>("shape"))
  }

  @Test
  fun setState_typedCredential_storesTheSameInstance() {
    val context = Context(testInvocationContext())
    val credential = AuthCredential.ApiKey(Secret(SECRET))

    context.setState("cred", credential)

    assertSame(credential, context.actions.stateDelta["cred"])
  }

  @Test
  fun getState_typedCredential_readsBackAfterAReload() {
    val credential = AuthCredential.ApiKey(Secret(SECRET))
    val writer = Context(testInvocationContext())
    writer.setState("cred", credential)
    // Session storage writes credentials with their secrets, unlike output JSON.
    val json =
      adkSecretRevealingJson.encodeToString(Event.serializer(), Event(actions = writer.actions))
    val stored = adkJson.decodeFromString(Event.serializer(), json).actions.stateDelta

    val reader = Context(testInvocationContext(session = sessionWith(stored)))

    assertIs<Map<*, *>>(stored["cred"])
    assertEquals(credential, reader.getState<AuthCredential>("cred"))
    assertEquals(credential, writer.getState<AuthCredential>("cred"))
  }

  @Test
  fun getState_credentialSubtype_readsBackAfterAReload() {
    val credential = AuthCredential.ApiKey(Secret(SECRET))
    val writer = Context(testInvocationContext())
    writer.setState("cred", credential)
    val json =
      adkSecretRevealingJson.encodeToString(Event.serializer(), Event(actions = writer.actions))
    val stored = adkJson.decodeFromString(Event.serializer(), json).actions.stateDelta

    val reader = Context(testInvocationContext(session = sessionWith(stored)))

    assertEquals(credential, reader.getState<AuthCredential.ApiKey>("cred"))
    assertFailsWith<IllegalArgumentException> { reader.getState<AuthCredential.OAuth2>("cred") }
  }

  @Test
  fun setState_credentialDeepInsideASerializableValue_throwsWithoutQuotingIt() {
    val context = Context(testInvocationContext())
    val envelope = Envelope(mapOf("c" to AuthCredential.ApiKey(Secret(SECRET))))

    val error = assertFailsWith<IllegalArgumentException> { context.setState("env", envelope) }

    assertContains(error.message.orEmpty(), "state key 'env'")
    assertFalse(SECRET in error.message.orEmpty())
    assertNull(context.actions.stateDelta["env"])
  }

  @Test
  fun getState_secretAndAuthConfig_readBackAfterAReload() {
    val secret = Secret(SECRET)
    val config =
      AuthConfig(
        authScheme = AuthScheme.ApiKey(name = "key", location = AuthScheme.ApiKey.Location.QUERY),
        rawAuthCredential = AuthCredential.ApiKey(secret),
      )
    val writer = Context(testInvocationContext())
    writer.setState("secret", secret)
    writer.setState("config", config)
    val json =
      adkSecretRevealingJson.encodeToString(Event.serializer(), Event(actions = writer.actions))
    val stored = adkJson.decodeFromString(Event.serializer(), json).actions.stateDelta

    val reader = Context(testInvocationContext(session = sessionWith(stored)))

    assertSame(secret, writer.actions.stateDelta["secret"])
    assertEquals(secret, reader.getState<Secret>("secret"))
    assertEquals(config, reader.getState<AuthConfig>("config"))
  }

  @Test
  fun setState_secretInsideAnotherValue_throws() {
    val context = Context(testInvocationContext())

    assertFailsWith<IllegalArgumentException> {
      context.setState<Map<String, Any>>("s", mapOf("k" to Secret(SECRET)))
    }
    assertNull(context.actions.stateDelta["s"])
  }

  @Test
  fun getState_credentialFromAnotherValue_throws() {
    val context = Context(testInvocationContext())
    context.updateState("cred", "plain text")

    val error =
      assertFailsWith<IllegalArgumentException> { context.getState<AuthCredential>("cred") }

    assertContains(error.message.orEmpty(), "state key 'cred'")
  }

  @Test
  fun setState_credentialInsideAnotherValue_throwsWithoutQuotingIt() {
    val context = Context(testInvocationContext())
    val credential = AuthCredential.ApiKey(Secret(SECRET))

    val error =
      assertFailsWith<IllegalArgumentException> {
        context.setState<Map<String, Any>>("creds", mapOf("k" to listOf(credential)))
      }

    assertContains(error.message.orEmpty(), "state key 'creds'")
    assertFalse(SECRET in error.message.orEmpty())
    assertNull(context.actions.stateDelta["creds"])
  }

  @Test
  fun setState_nonFiniteNumber_throws() {
    val context = Context(testInvocationContext())

    assertFailsWith<IllegalArgumentException> { context.setState("x", Double.NaN) }
    assertFailsWith<IllegalArgumentException> {
      context.setState<Map<String, Any>>("m", mapOf("ns" to listOf(Double.NaN)))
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
}
