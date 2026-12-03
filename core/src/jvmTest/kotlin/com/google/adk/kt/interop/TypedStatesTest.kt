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

@file:OptIn(AdkJavaInteropApi::class, ExperimentalAuthApi::class, FrameworkInternalApi::class)

package com.google.adk.kt.interop

import com.fasterxml.jackson.core.type.TypeReference
import com.google.adk.kt.agents.Context
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.auth.Secret
import com.google.adk.kt.events.Event
import com.google.adk.kt.serialization.adkJson
import com.google.adk.kt.sessions.State
import com.google.adk.kt.testing.testInvocationContext
import com.google.adk.kt.testing.testSession
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionResponse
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

  /** A bean that Jackson writes through its getter, credential included. */
  class CredentialHolder(val cred: AuthCredential)

  /** The Kotlin twin of the Java record [JavaPortTypes.Ticket], with the same field names. */
  @Serializable
  private data class Ticket(
    val id: String,
    val priority: Int,
    val score: Double,
    val tags: List<String>,
  )

  private val ticket = JavaPortTypes.Ticket("t-1", 2, 0.5, listOf("vip"))

  @Test
  fun update_storesTheJsonForm_andReadReadsTheRecordBack() {
    val context = Context(testInvocationContext())

    TypedStates.update(context, "ticket", ticket)

    assertEquals(
      mapOf("id" to "t-1", "priority" to 2L, "score" to 0.5, "tags" to listOf("vip")),
      context.actions.stateDelta["ticket"],
    )
    assertEquals(ticket, TypedStates.read(context, "ticket", JavaPortTypes.Ticket::class.java))
  }

  @Test
  fun read_readsTheRecordAfterAReload() {
    val writer = Context(testInvocationContext())
    TypedStates.update(writer, "ticket", ticket)

    val reader = Context(testInvocationContext(session = sessionWith(reload(writer))))

    assertEquals(ticket, TypedStates.read(reader, "ticket", JavaPortTypes.Ticket::class.java))
  }

  @Test
  fun read_readsAGenericType() {
    val context = Context(testInvocationContext())
    TypedStates.update(context, "tickets", listOf(ticket))

    val tickets =
      TypedStates.read(context, "tickets", object : TypeReference<List<JavaPortTypes.Ticket>>() {})

    assertEquals(listOf(ticket), tickets)
  }

  @Test
  fun javaWrite_kotlinRead_andBack() {
    val context = Context(testInvocationContext())

    TypedStates.update(context, "fromJava", ticket)
    context.updateStateTyped("fromKotlin", Ticket("t-2", 1, 1.0, emptyList()))

    assertEquals(Ticket("t-1", 2, 0.5, listOf("vip")), context.readStateTyped<Ticket>("fromJava"))
    assertEquals(
      JavaPortTypes.Ticket("t-2", 1, 1.0, emptyList()),
      TypedStates.read(context, "fromKotlin", JavaPortTypes.Ticket::class.java),
    )
  }

  @Test
  fun read_missingKey_returnsNull() {
    assertNull(
      TypedStates.read(Context(testInvocationContext()), "absent", JavaPortTypes.Ticket::class.java)
    )
  }

  @Test
  fun read_valueOfAnotherShape_throws() {
    val context = Context(testInvocationContext())
    context.updateState("ticket", "not a ticket")

    assertFailsWith<IllegalArgumentException> {
      TypedStates.read(context, "ticket", JavaPortTypes.Ticket::class.java)
    }
  }

  @Test
  fun read_primitiveClass_readsTheBoxedValue() {
    val context = Context(testInvocationContext())
    context.updateState("count", 7L)

    assertEquals(7, TypedStates.read(context, "count", Int::class.java))
  }

  @Test
  fun update_nonFiniteNumber_throwsAndStoresNothing() {
    val context = Context(testInvocationContext())

    assertFailsWith<IllegalArgumentException> { TypedStates.update(context, "nan", Double.NaN) }
    assertFailsWith<IllegalArgumentException> {
      TypedStates.update(context, "ticket", JavaPortTypes.Ticket("t-1", 1, Double.NaN, emptyList()))
    }
    assertNull(context.actions.stateDelta["nan"])
    assertNull(context.actions.stateDelta["ticket"])
  }

  @Test
  fun update_typeJacksonCannotWrite_throwsWithoutQuotingIt() {
    val context = Context(testInvocationContext())

    // Jackson needs a module for Optional, and writes no plain Object.
    val unsupported =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.update(context, "x", Optional.of(SECRET))
      }
    val opaque =
      assertFailsWith<IllegalArgumentException> { TypedStates.update(context, "y", Any()) }

    assertContains(unsupported.message.orEmpty(), "state key 'x'", ignoreCase = true)
    assertFalse(SECRET in unsupported.message.orEmpty())
    assertContains(opaque.message.orEmpty(), "state key 'y'")
    assertNull(context.actions.stateDelta["x"])
    assertNull(context.actions.stateDelta["y"])
  }

  @Test
  fun updateOrRead_credential_throwsWithoutQuotingIt() {
    val context = Context(testInvocationContext())
    val credential = AuthCredential.ApiKey(Secret(SECRET))

    val inBean =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.update(context, "holder", CredentialHolder(credential))
      }
    val inMap =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.update(context, "creds", mapOf("k" to credential))
      }

    val inContent =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.update(
          context,
          "content",
          Content(
            role = "model",
            parts = listOf(Part(functionCall = FunctionCall("f", mapOf("c" to credential)))),
          ),
        )
      }
    val secret =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.update(context, "secrets", listOf(Secret(SECRET)))
      }

    val topLevel =
      assertFailsWith<IllegalArgumentException> { TypedStates.update(context, "cred", credential) }
    val read =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.read(context, "none", AuthCredential::class.java)
      }
    val readReference =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.read(context, "none", object : TypeReference<AuthConfig>() {})
      }

    assertContains(topLevel.message.orEmpty(), "state key 'cred' holds a credential")
    assertContains(read.message.orEmpty(), "state key 'none' is read as AuthCredential")
    assertContains(readReference.message.orEmpty(), "state key 'none' is read as AuthConfig")
    assertNull(context.actions.stateDelta["cred"])
    assertContains(inContent.message.orEmpty(), "state key 'content' holds a credential")
    assertContains(secret.message.orEmpty(), "state key 'secrets' holds a credential")
    assertNull(context.actions.stateDelta["content"])
    assertNull(context.actions.stateDelta["secrets"])
    assertContains(inBean.message.orEmpty(), "state key 'holder' holds a credential")
    assertContains(inMap.message.orEmpty(), "state key 'creds' holds a credential")
    for (error in listOf(inBean, inMap, inContent, secret, topLevel, read, readReference)) {
      assertFalse(SECRET in error.message.orEmpty())
    }
    assertNull(context.actions.stateDelta["holder"])
    assertNull(context.actions.stateDelta["creds"])
  }

  @Test
  fun read_polymorphicOrAbstractType_throws() {
    val context = Context(testInvocationContext())
    context.updateState("pet", mapOf("name" to "Rex"))
    context.updateState("n", 1L)

    val pet =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.read(context, "pet", JavaPortTypes.Pet::class.java)
      }
    val number =
      assertFailsWith<IllegalArgumentException> {
        TypedStates.read(context, "n", Number::class.java)
      }

    assertContains(pet.message.orEmpty(), "State key 'pet'")
    assertContains(number.message.orEmpty(), "State key 'n'")
  }

  @Test
  fun update_content_readReadsItAfterAReload() {
    val content = Content(role = "user", parts = listOf(Part(text = "hi")))
    val writer = Context(testInvocationContext())

    TypedStates.update(writer, "content", content)

    val reader = Context(testInvocationContext(session = sessionWith(reload(writer))))
    assertEquals(content, TypedStates.read(reader, "content", Content::class.java))
  }

  @Test
  fun update_contentWithFunctionCallAndResponse_readReadsItAfterAReload() {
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

    TypedStates.update(writer, "content", content)

    val reader = Context(testInvocationContext(session = sessionWith(reload(writer))))
    assertEquals(content, TypedStates.read(reader, "content", Content::class.java))
  }

  @Test
  fun update_removed_removesTheKey() {
    val context = Context(testInvocationContext(session = sessionWith(mapOf("k" to "v"))))

    TypedStates.update(context, "k", State.REMOVED)

    assertSame(State.REMOVED, context.actions.stateDelta["k"])
    assertNull(TypedStates.read(context, "k", String::class.java))
  }

  private fun reload(context: Context): Map<String, Any> {
    val json = adkJson.encodeToString(Event.serializer(), Event(actions = context.actions))
    return adkJson.decodeFromString(Event.serializer(), json).actions.stateDelta
  }

  private fun sessionWith(state: Map<String, Any>) = testSession().also { it.state.putAll(state) }

  companion object {
    /** Session content that no failure message may quote. */
    private const val SECRET = "private-user-text"
  }
}
