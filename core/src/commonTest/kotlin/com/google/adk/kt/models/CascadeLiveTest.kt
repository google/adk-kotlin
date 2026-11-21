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
@file:OptIn(ExperimentalCascadeLiveApi::class)

package com.google.adk.kt.models

import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalCascadeLiveApi
import com.google.adk.kt.runners.InMemoryRunner
import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/** Covers [CascadeLive] outside its live connection. */
class CascadeLiveTest {

  @Test
  fun name_staysMatchableByNameRules() {
    // An undecorated name keeps name-based rules, here the Gemini 2 output-schema one, working.
    val cascade = CascadeLive(ScriptedReasoner(name = "gemini-2.0-flash"), FakeStt(), FakeTts())

    assertThat(cascade.name).isEqualTo("gemini-2.0-flash")
    assertThat(cascade.takesOutputSchemaWithTools).isFalse()
  }

  @Test
  fun capabilities_areTheReasoners() {
    val reasoner =
      object : Model by ScriptedReasoner() {
        override val capabilities = LlmCapabilities(outputSchemaAndTools = false)
      }

    val cascade = CascadeLive(reasoner, FakeStt(), FakeTts())

    assertThat(cascade.capabilities).isEqualTo(LlmCapabilities(outputSchemaAndTools = false))
  }

  @Test
  fun nonLiveRun_answersWithTheReasonerAlone() =
    runBlocking<Unit> {
      val reasoner = ScriptedReasoner(listOf(listOf(modelText(ANSWER))))
      val stt = FakeStt()
      val tts = FakeTts()
      val agent = LlmAgent(name = "root_agent", model = CascadeLive(reasoner, stt, tts))

      val events =
        InMemoryRunner(agent = agent, appName = "app")
          .runAsync("u", "s", newMessage = user(UTTERANCE))
          .toList()

      assertThat(events.mapNotNull { it.content?.parts?.single()?.text }).containsExactly(ANSWER)
      assertThat(reasoner.requests.single().contents.last()).isEqualTo(user(UTTERANCE))
      assertThat(stt.sessions).isEqualTo(0)
      assertThat(tts.synthesized).isEmpty()
    }
}
