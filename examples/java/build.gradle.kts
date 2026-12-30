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

// Java-only examples sub-project: no Kotlin plugin, so these ports are compiled by javac against
// the
// ADK modules' published JVM artifacts. That verifies the ADK is usable purely through its
// Java-facing surface, rather than as Java sources compiled inside the Kotlin/KMP examples project.
plugins { id("java") }

// The LiteRT-LM example and its SDK are compiled for Java 21, so this project needs a 21+
// toolchain.
val jdkVersion = providers.gradleProperty("jdkVersion").getOrElse("17").toInt()

java { toolchain { languageVersion = JavaLanguageVersion.of(maxOf(21, jdkVersion)) } }

dependencies {
  implementation(project(":google-adk-kotlin-core"))
  implementation(project(":google-adk-kotlin-a2a"))
  implementation(libs.a2a.sdk.client)
  implementation(libs.a2a.sdk.spec)
  implementation(libs.a2a.sdk.transport.jsonrpc)
  // The interop helpers hand back a kotlinx.coroutines Flow and a Reactive Streams Publisher, which
  // core exposes only as implementation dependencies, so Java callers need them on their own
  // compile classpath.
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.coroutines.reactive)
  // Adds Reactor for reading and building publishers, plus the mono builder for suspend calls.
  implementation(libs.kotlinx.coroutines.reactor)
  implementation(project(":google-adk-kotlin-litertlm"))
  implementation(libs.google.ai.edge.litertlm.jvm)
  // The OpenAI-compatible Vertex and MCP demos get access tokens from the auth library directly.
  implementation(libs.google.auth.oauth2.http)
  // LiveWorkflowJava marks an optional record field with JSpecify's @Nullable, which the workflow
  // reads at run time to accept a missing value.
  implementation(libs.jspecify)
  implementation(libs.opentelemetry.sdk)
  implementation(project(":google-adk-kotlin-integrations-anthropic"))
  implementation(project(":google-adk-kotlin-integrations-bigquery"))
  implementation(project(":google-adk-kotlin-integrations-openai"))
  implementation(project(":google-adk-kotlin-integrations-spring"))
  implementation(libs.spring.ai.google.genai)
  implementation(project(":google-adk-kotlin-webserver"))
  testImplementation(libs.junit)
  testImplementation(libs.google.truth)
}

tasks.test { useJUnit() }

// Runs a Java example agent in a REPL, e.g.:
//   ./gradlew :google-adk-kotlin-examples-java:runJavaExample \
//       --args="com.google.adk.kt.examples.hello.HelloAgentJava"
tasks.register<JavaExec>("runJavaExample") {
  group = "application"
  description = "Runs a Java example agent (pass its class name via --args)."
  mainClass.set("com.google.adk.kt.examples.JavaExampleRunner")
  classpath = sourceSets["main"].runtimeClasspath
  standardInput = System.`in`
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples-java:runCascadeLiveDemoJava
tasks.register<JavaExec>("runCascadeLiveDemoJava") {
  group = "application"
  description =
    "Holds a spoken conversation with a text model through speech-to-text and text-to-speech " +
      "stages until Enter."
  mainClass.set("com.google.adk.kt.examples.live.CascadeLiveDemoJava")
  classpath = sourceSets["main"].runtimeClasspath
  // Enter stops the demo, so the terminal's input must reach it.
  standardInput = System.`in`
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples-java:runLiveAgentDemoJava
tasks.register<JavaExec>("runLiveAgentDemoJava") {
  group = "application"
  description = "Holds a spoken conversation through the microphone and speaker until Enter."
  mainClass.set("com.google.adk.kt.examples.live.LiveAgentDemoJava")
  classpath = sourceSets["main"].runtimeClasspath
  // Enter stops the demo, so the terminal's input must reach it.
  standardInput = System.`in`
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples-java:runLiveMultiAgentJava
tasks.register<JavaExec>("runLiveMultiAgentJava") {
  group = "application"
  description = "Serves live agents with their own voices and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveMultiAgentJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g.:
//   GOOGLE_CLOUD_PROJECT=... ./gradlew \
//       :google-adk-kotlin-examples-java:runLiveNonBlockingToolAgentJava
tasks.register<JavaExec>("runLiveNonBlockingToolAgentJava") {
  group = "application"
  description = "Serves a live agent with a non-blocking tool and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveNonBlockingToolAgentJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew \
//     :google-adk-kotlin-examples-java:runLiveParallelToolsAgentJava
tasks.register<JavaExec>("runLiveParallelToolsAgentJava") {
  group = "application"
  description = "Serves a live agent with two tools and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveParallelToolsAgentJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples-java:runLiveServerJava
tasks.register<JavaExec>("runLiveServerJava") {
  group = "application"
  description = "Serves a live agent and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveServerMainJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples-java:runLiveSingleAgentJava
tasks.register<JavaExec>("runLiveSingleAgentJava") {
  group = "application"
  description = "Serves a live dice agent and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveSingleAgentJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew \
//     :google-adk-kotlin-examples-java:runLiveStreamingToolEventsJava
tasks.register<JavaExec>("runLiveStreamingToolEventsJava") {
  group = "application"
  description = "Serves a live agent with tool messages and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveStreamingToolEventsJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew \
//     :google-adk-kotlin-examples-java:runLiveToolCallbacksAgentJava
tasks.register<JavaExec>("runLiveToolCallbacksAgentJava") {
  group = "application"
  description = "Serves a live agent with tool callbacks and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveToolCallbacksAgentJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples-java:runLiveToolsAgentJava
tasks.register<JavaExec>("runLiveToolsAgentJava") {
  group = "application"
  description = "Serves a live agent with streaming tools and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveToolsAgentJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples-java:runLiveWorkflowJava
tasks.register<JavaExec>("runLiveWorkflowJava") {
  group = "application"
  description = "Serves a workflow of live agents and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveWorkflowJava")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_API_KEY=... \
//     ./gradlew :google-adk-kotlin-examples-java:runGeminiDecisionsWorkflowDemoJava
tasks.register<JavaExec>("runGeminiDecisionsWorkflowDemoJava") {
  group = "application"
  description = "Runs the Gemini Decisions batch classification and ClassifierNode workflow demo."
  mainClass.set("com.google.adk.kt.examples.classifiers.GeminiDecisionsWorkflowDemoJava")
  classpath = sourceSets["main"].runtimeClasspath
}
