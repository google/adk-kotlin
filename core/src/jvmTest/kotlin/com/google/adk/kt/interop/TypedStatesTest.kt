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
  AdkJavaInteropApi::class,
  ExperimentalAuthApi::class,
  ExperimentalWorkflowApi::class,
  FrameworkInternalApi::class,
  SecretAccess::class,
)

package com.google.adk.kt.interop

import com.fasterxml.jackson.core.type.TypeReference
import com.google.adk.kt.agents.Context
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.ExperimentalWorkflowApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.auth.adkSecretRevealingJson
import com.google.adk.kt.events.Event
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.serialization.Serializable

class TypedStatesTest {

  /** The Kotlin twin of the Java record [JavaPortTypes.Ticket], with the same field names. */
  @Serializable
  private data class Ticket(
    val id: String,
    val priority: Int,
    val score: Double,
    val tags: List<String>,
  )

  /** A bean that Jackson writes through its getter, credential included. */
  class CredentialHolder(val cred: AuthCredential)

  /** A bean that Jackson writes through its getter, secret included. */
  class SecretHolder(val secret: Secret)

  private val ticket = JavaPortTypes.Ticket("t-1", 2, 0.5, listOf("vip"))

  @Test
  fun set_storesTheJsonForm_andGetReadsTheRecordBack() {
    val context = Context(testInvocationContext())

    TypedStates.set(context, "ticket", ticket)

    assertEquals(
      mapOf("id" to "t-1", "priority" to 2L, "score" to 0.5, "tags" to listOf("vip")),
      context.actions.stateDelta["ticket"],
    )
    assertEquals(ticket, TypedStates.get(context, "ticket", JavaPortTypes.Ticket::class.java))
  }

  @Test
  fun get_readsTheRecordAfterAReload() {
    val writer = Context(testInvocationContext())
    TypedStates.set(writer, "ticket", ticket)

    val reader = Context(testInvocationContext(session = sessionWith(reload(writer))))

    assertEquals(ticket, TypedStates.get(reader, "ticket", JavaPortTypes.Ticket::class.java))
  }

  @Test
  fun get_readsAGenericType() {
    val context = Context(testInvocationContext())
    TypedStates.set(context, "tickets", listOf(ticket))

    val tickets =
      TypedStates.get(context, "tickets", object : TypeReference<List<JavaPortTypes.Ticket>>() {})

    assertEquals(listOf(ticket), tickets)
  }

  @Test
  fun javaWrite_kotlinRead_andBack() {
    val context = Context(testInvocationContext())

    TypedStates.set(context, "fromJava", ticket)
    context.setState("fromKotlin", Ticket("t-2", 1, 1.0, emptyList()))

    assertEquals(Ticket("t-1", 2, 0.5, listOf("vip")), context.getState<Ticket>("fromJava"))
    assertEquals(
      JavaPortTypes.Ticket("t-2", 1, 1.0, emptyList()),
      TypedStates.get(context, "fromKotlin", JavaPortTypes.Ticket::class.java),
    )
  }

  @Test
  fun get_missingKey_returnsNull() {
    assertNull(
      TypedStates.get(Context(testInvocationContext()), "absent", JavaPortTypes.Ticket::class.java)
    )
  }

  @Test
  fun get_valueOfAnotherShape_throws() {
    val context = Context(testInvocationContext())
    context.updateState("ticket", "not a ticket")

    assertFailsWith<IllegalArgumentException> {
      TypedStates.get(context, "ticket", JavaPortTypes.Ticket::class.java)
    }
  }

  @Test
  fun get_primitiveClass_readsTheBoxedValue() {
    val context = Context(testInvocationContext())
    context.updateState("count", 7L)

    assertEquals(7, TypedStates.get(context, "count", Int::class.java))
  }

  @Test
  fun set_nonFiniteNumber_throwsAndStoresNothing() {
    val context = Context(testInvocationContext())

    assertFailsWith<IllegalArgumentException> { TypedStates.set(context, "nan", Double.NaN) }
    assertFailsWith<IllegalArgumentException> {
      TypedStates.set(context, "ticket", JavaPortTypes.Ticket("t-1", 1, Double.NaN, emptyList()))
    }
    assertNull(context.actions.stateDelta["nan"])
    assertNull(context.actions.stateDelta["ticket"])
  }

  @Test
  fun set_typeJacksonCannotWrite_throwsWithoutQuotingIt() {
    val context = Context(testInvocationContext())

    // Jackson needs a module for Optional, and writes no plain Object.
    val unsupported =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.set(context, "x", Optional.of(SECRET))
      }
    val opaque = assertFailsWith<IllegalArgumentException> { TypedStates.set(context, "y", Any()) }

    assertContains(unsupported.message.orEmpty(), "state key 'x'", ignoreCase = true)
    assertFalse(SECRET in unsupported.message.orEmpty())
    assertContains(opaque.message.orEmpty(), "state key 'y'")
    assertNull(context.actions.stateDelta["x"])
    assertNull(context.actions.stateDelta["y"])
  }

  @Test
  fun set_typedCredential_storesTheSameInstance_andGetReadsItAfterAReload() {
    val credential = AuthCredential.ApiKey(Secret(SECRET))
    val writer = Context(testInvocationContext())

    TypedStates.set(writer, "cred", credential)
    val json =
      adkSecretRevealingJson.encodeToString(Event.serializer(), Event(actions = writer.actions))
    val stored = adkJson.decodeFromString(Event.serializer(), json).actions.stateDelta
    val reader = Context(testInvocationContext(session = sessionWith(stored)))

    assertSame(credential, writer.actions.stateDelta["cred"])
    assertEquals(credential, TypedStates.get(reader, "cred", AuthCredential::class.java))
  }

  @Test
  fun get_credentialSubtypeOrTypeReference_readsItAfterAReload() {
    val credential = AuthCredential.ApiKey(Secret(SECRET))
    val writer = Context(testInvocationContext())
    TypedStates.set(writer, "cred", credential)
    val json =
      adkSecretRevealingJson.encodeToString(Event.serializer(), Event(actions = writer.actions))
    val stored = adkJson.decodeFromString(Event.serializer(), json).actions.stateDelta

    val reader = Context(testInvocationContext(session = sessionWith(stored)))

    assertEquals(credential, TypedStates.get(reader, "cred", AuthCredential.ApiKey::class.java))
    assertEquals(
      credential,
      TypedStates.get(reader, "cred", object : TypeReference<AuthCredential>() {}),
    )
  }

  @Test
  fun set_credentialInsideABean_throws() {
    val context = Context(testInvocationContext())

    val error =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.set(context, "holder", CredentialHolder(AuthCredential.ApiKey(Secret(SECRET))))
      }

    assertFalse(SECRET in error.message.orEmpty())
    assertNull(context.actions.stateDelta["holder"])
  }

  @Test
  fun set_contentHoldingACredential_throws() {
    val context = Context(testInvocationContext())
    val call = FunctionCall(name = "f", args = mapOf("c" to AuthCredential.ApiKey(Secret(SECRET))))
    val content = Content(role = "model", parts = listOf(Part(functionCall = call)))

    val error =
      assertFailsWith<IllegalArgumentException> { TypedStates.set(context, "content", content) }

    assertFalse(SECRET in error.message.orEmpty())
    assertNull(context.actions.stateDelta["content"])
  }

  @Test
  fun set_secretInsideABean_throws() {
    val context = Context(testInvocationContext())

    assertFailsWith<IllegalArgumentException> {
      TypedStates.set(context, "holder", SecretHolder(Secret(SECRET)))
    }
    assertNull(context.actions.stateDelta["holder"])
  }

  @Test
  fun set_credentialInsideAnotherValue_throws() {
    val context = Context(testInvocationContext())
    val credential = AuthCredential.ApiKey(Secret(SECRET))

    val error =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.set(context, "creds", mapOf("k" to credential))
      }
    assertFailsWith<IllegalArgumentException> {
      TypedStates.set(context, "keys", mapOf(credential to "x"))
    }

    assertFalse(SECRET in error.message.orEmpty())
    assertNull(context.actions.stateDelta["creds"])
    assertNull(context.actions.stateDelta["keys"])
  }

  private fun reload(context: Context): Map<String, Any> {
    val json = adkJson.encodeToString(Event.serializer(), Event(actions = context.actions))
    return adkJson.decodeFromString(Event.serializer(), json).actions.stateDelta
  }

  private fun sessionWith(state: Map<String, Any>) = testSession().also { it.state.putAll(state) }

  private companion object {
    /** Session content that no failure message may quote. */
    const val SECRET = "private-user-text"
  }
}
