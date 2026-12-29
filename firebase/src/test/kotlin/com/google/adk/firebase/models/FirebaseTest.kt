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

package com.google.adk.firebase.models

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.ai.FirebaseAI
import com.google.firebase.ai.type.GenerativeBackend
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Unit tests for [Firebase]. Nothing here calls the network. */
@RunWith(AndroidJUnit4::class)
class FirebaseTest {
  private lateinit var firebaseApp: FirebaseApp

  @Before
  fun setUp() {
    firebaseApp =
      FirebaseApp.initializeApp(
        ApplicationProvider.getApplicationContext(),
        FirebaseOptions.Builder()
          .setApiKey("fake-api-key")
          .setApplicationId("1:1234567890:android:0123456789abcdef")
          .setProjectId("fake-project")
          .build(),
        "adk-firebase-test",
      )
  }

  @After
  fun tearDown() {
    firebaseApp.delete()
  }

  private fun model(name: String): Firebase =
    Firebase.create(name, FirebaseAI.getInstance(firebaseApp, GenerativeBackend.googleAI()))

  @Test
  fun capabilities_reportDeferredFunctionResponses_andKeepNameDerivedValues() {
    val gemini2 = model("gemini-2.5-flash").capabilities
    val gemini3 = model("gemini-3.1-flash-lite").capabilities

    assertThat(gemini2.deferredFunctionResponses).isTrue()
    assertThat(gemini3.deferredFunctionResponses).isTrue()
    assertThat(gemini2.outputSchemaAndTools).isFalse()
    assertThat(gemini3.outputSchemaAndTools).isTrue()
  }
}
