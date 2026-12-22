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

package com.google.adk.kt.examples.responses;

import com.google.adk.kt.agents.BaseAgent;
import com.google.adk.kt.models.openai.Responses;
import com.google.adk.kt.types.HttpOptions;
import com.google.auth.oauth2.GoogleCredentials;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Java port of the Responses on Vertex AI demo. Enable Grok on its Vertex AI Model Garden card,
 * then set {@code GOOGLE_CLOUD_PROJECT}; the model defaults to {@code xai/grok-4.6} (override with
 * {@code RESPONSES_MODEL}). Reads an Application Default Credentials token before each request,
 * refreshing it when expired.
 */
public final class ResponsesVertexDemoJava {

  private static final String DEFAULT_MODEL = "xai/grok-4.6";
  private static final @Nullable String PROJECT = nonBlankEnv("GOOGLE_CLOUD_PROJECT");

  private static final AtomicReference<@Nullable GoogleCredentials> credentials =
      new AtomicReference<>();

  public static final BaseAgent rootAgent =
      DiceAgentJava.diceAgent(
          "responses_vertex_demo",
          model(),
          "A hello-world agent calling a Vertex AI model via the Responses API that rolls dice and"
              + " checks whether numbers are prime.");

  private static Responses model() {
    String model = nonBlankEnv("RESPONSES_MODEL");
    return new Responses(
        model == null ? DEFAULT_MODEL : model,
        HttpOptions.builder()
            .baseUrl(
                "https://aiplatform.googleapis.com/v1/projects/"
                    + PROJECT
                    + "/locations/global/endpoints/openapi")
            .build(),
        ResponsesVertexDemoJava::accessToken);
  }

  private static String accessToken() {
    // Checked on use so the agent loads without it.
    if (PROJECT == null) {
      throw new IllegalStateException("Set GOOGLE_CLOUD_PROJECT.");
    }
    try {
      GoogleCredentials adc = credentials.get();
      if (adc == null) {
        GoogleCredentials loaded =
            GoogleCredentials.getApplicationDefault()
                .createScoped("https://www.googleapis.com/auth/cloud-platform");
        // If first calls race, the first to store its credentials wins.
        adc = credentials.compareAndSet(null, loaded) ? loaded : credentials.get();
      }
      adc.refreshIfExpired();
      return adc.getAccessToken().getTokenValue();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static @Nullable String nonBlankEnv(String name) {
    String value = System.getenv(name);
    return value == null || value.isBlank() ? null : value;
  }

  private ResponsesVertexDemoJava() {}
}
