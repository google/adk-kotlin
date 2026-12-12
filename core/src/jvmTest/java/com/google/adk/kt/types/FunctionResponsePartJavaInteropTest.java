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

package com.google.adk.kt.types;

import static com.google.common.truth.Truth.assertThat;

import java.util.Collections;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Builds a {@link FunctionResponse} carrying media from plain Java, which compiles only against its
 * Java surface.
 */
@RunWith(JUnit4.class)
public final class FunctionResponsePartJavaInteropTest {

  @Test
  public void builders_fileDataOnlyPart_reachesTheResponse() {
    // Arrange
    FileData chart = new FileData("image/png", /* displayName= */ null, "gs://bucket/chart.png");

    // Act
    FunctionResponsePart part = FunctionResponsePart.builder().fileData(chart).build();
    FunctionResponse response =
        FunctionResponse.builder()
            .name("render_chart")
            .parts(Collections.singletonList(part))
            .build();

    // Assert
    assertThat(part.getFileData()).isEqualTo(chart);
    assertThat(part.getInlineData()).isNull();
    assertThat(response.getParts()).containsExactly(part);
  }
}
