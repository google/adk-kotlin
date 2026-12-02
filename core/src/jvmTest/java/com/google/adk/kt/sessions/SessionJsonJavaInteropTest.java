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

package com.google.adk.kt.sessions;

import static com.google.common.truth.Truth.assertThat;

import com.google.adk.kt.auth.AuthConfig;
import com.google.adk.kt.auth.AuthCredential;
import com.google.adk.kt.auth.AuthScheme;
import com.google.adk.kt.events.Event;
import com.google.adk.kt.events.EventActions;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exercises {@link SessionJson} static methods from plain Java. */
@RunWith(JUnit4.class)
public final class SessionJsonJavaInteropTest {

  private static final String SECRET = "java-session-secret";

  @Test
  public void encodeAndDecodeEvent_callableStaticallyWithSecretsPreserved() {
    // Arrange
    AuthConfig config =
        AuthConfig.builder()
            .authScheme(new AuthScheme.ApiKey("X-Key", AuthScheme.ApiKey.Location.HEADER))
            .rawAuthCredential(AuthCredential.ApiKey.builder().apiKey(SECRET).build())
            .build();
    Event event =
        Event.builder()
            .author("agent")
            .actions(
                EventActions.builder()
                    .requestedAuthConfigs(Map.of("call-1", config))
                    .stateDelta(Map.of("kept", "value", "temp:drop", "ephemeral"))
                    .build())
            .timestamp(1L)
            .build();

    // Act
    String json = SessionJson.encodeEvent(event);
    Event decoded = SessionJson.decodeEvent(json);

    // Assert
    assertThat(json).contains(SECRET);
    assertThat(decoded.getActions().getRequestedAuthConfigs()).containsExactly("call-1", config);
    assertThat(decoded.getActions().getStateDelta()).containsExactly("kept", "value");
  }

  @Test
  public void encodeAndDecodeState_stripsTempAndRemovedWhilePreservingSecrets() {
    // Arrange
    Map<String, Object> state =
        Map.of(
            "cred",
            AuthCredential.ApiKey.builder().apiKey(SECRET).build(),
            "temp:drop",
            "ephemeral",
            "removed",
            State.REMOVED);

    // Act
    String json = SessionJson.encodeState(state);
    Map<String, Object> decoded = SessionJson.decodeState(json);

    // Assert
    assertThat(json).contains(SECRET);
    assertThat(decoded).containsExactly("cred", Map.of("authType", "apiKey", "apiKey", SECRET));
  }

  @Test
  public void encodeScopedState_keepsTempKeysAndDropsRemovedWhilePreservingSecrets() {
    // Arrange
    Map<String, Object> state =
        Map.of(
            "cred",
            AuthCredential.ApiKey.builder().apiKey(SECRET).build(),
            "temp:scoped",
            "kept",
            "removed",
            State.REMOVED);

    // Act
    String json = SessionJson.encodeScopedState(state);
    Map<String, Object> decoded = SessionJson.decodeState(json);

    // Assert
    assertThat(json).contains(SECRET);
    assertThat(decoded)
        .containsExactly(
            "cred", Map.of("authType", "apiKey", "apiKey", SECRET), "temp:scoped", "kept");
  }
}
