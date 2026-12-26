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

plugins {
  kotlin("jvm")
  kotlin("plugin.serialization")
  alias(libs.plugins.ksp)
}

// The examples depend on the litertlm module and the litert-lm SDK, which are
// compiled for Java 21 (class-file version 65). This module must therefore use
// a JDK 21+ toolchain even though the rest of the project defaults to JDK 17.
// Honor a higher `jdkVersion` if one is explicitly requested.
val jdkVersion = providers.gradleProperty("jdkVersion").getOrElse("17").toInt()

kotlin { jvmToolchain(maxOf(21, jdkVersion)) }

sourceSets { main { java.srcDirs("src/main/kotlin", "src/main/java") } }

dependencies {
  implementation(project(":google-adk-kotlin-a2a"))
  implementation(project(":google-adk-kotlin-core"))
  implementation(project(":google-adk-kotlin-integrations-anthropic"))
  implementation(project(":google-adk-kotlin-integrations-bigquery"))
  implementation(project(":google-adk-kotlin-integrations-openai"))
  implementation(project(":google-adk-kotlin-integrations-spring"))
  implementation(libs.spring.ai.google.genai)
  implementation(libs.a2a.sdk.client)
  implementation(libs.a2a.sdk.spec)
  implementation(libs.a2a.sdk.transport.jsonrpc)
  implementation(project(":google-adk-kotlin-litertlm"))
  implementation(project(":google-adk-kotlin-webserver"))
  implementation(libs.clikt)
  implementation(libs.google.ai.edge.litertlm.jvm)
  implementation(libs.google.auth.oauth2.http)
  implementation(libs.google.cloud.storage)
  implementation(libs.kotlinx.coroutines.core)
  // kotlinx.serialization for the @Serializable data classes that workflow nodes take and return.
  implementation(libs.kotlinx.serialization)
  implementation(libs.opentelemetry.sdk)

  ksp(project(":google-adk-kotlin-processor"))

  testImplementation(libs.google.truth)
  testImplementation(libs.junit)
  testImplementation(libs.kotlin.test.junit)
}

// Convenience task to run the BigQuery Analytics Demo sample, e.g.:
//   export GOOGLE_CLOUD_PROJECT=my-gcp-project
//   export BIGQUERY_PROJECT_ID=my-gcp-project
//   export BIGQUERY_DATASET_ID=my_dataset
//   ./gradlew :google-adk-kotlin-examples:runBigQueryAnalyticsDemo
tasks.register<JavaExec>("runBigQueryAnalyticsDemo") {
  group = "application"
  description = "Runs the BigQuery Analytics Demo agent."
  mainClass.set("com.google.adk.kt.examples.plugins.BigQueryAnalyticsDemoAgentKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// Convenience task to run the Spring AI tools demo against Vertex Gemini, e.g.:
//   GOOGLE_CLOUD_PROJECT=my-project GOOGLE_API_USE_CLIENT_CERTIFICATE=false \
//       ./gradlew :google-adk-kotlin-examples:runSpringAiToolsDemo
tasks.register<JavaExec>("runSpringAiToolsDemo") {
  group = "application"
  description = "Runs the Spring AI adapter and tool-bridge demo cases."
  mainClass.set("com.google.adk.kt.examples.springai.SpringAiToolsDemoKt")
  classpath = sourceSets["main"].runtimeClasspath
  System.getenv("GOOGLE_CLOUD_PROJECT")?.let { environment("GOOGLE_CLOUD_PROJECT", it) }
  System.getenv("GOOGLE_CLOUD_LOCATION")?.let { environment("GOOGLE_CLOUD_LOCATION", it) }
  System.getenv("GOOGLE_API_USE_CLIENT_CERTIFICATE")?.let {
    environment("GOOGLE_API_USE_CLIENT_CERTIFICATE", it)
  }
}

// Convenience task to serve example agents and workflows over HTTP, e.g.:
//   GOOGLE_CLOUD_PROJECT=my-project ./gradlew :google-adk-kotlin-examples:runServer --args="--dev"
// then browse http://localhost:8080/dev-ui and pick an agent.
tasks.register<JavaExec>("runServer") {
  group = "application"
  description =
    "Serves example agents and workflows over HTTP, unauthenticated, with the Development UI " +
      "under --dev."
  mainClass.set("com.google.adk.kt.examples.server.ExampleServerKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runCascadeLiveDemo
tasks.register<JavaExec>("runCascadeLiveDemo") {
  group = "application"
  description =
    "Holds a spoken conversation with a text model through speech-to-text and text-to-speech " +
      "stages until Enter."
  mainClass.set("com.google.adk.kt.examples.live.CascadeLiveDemoKt")
  classpath = sourceSets["main"].runtimeClasspath
  // Enter stops the demo, so the terminal's input must reach it.
  standardInput = System.`in`
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveAgentDemo
tasks.register<JavaExec>("runLiveAgentDemo") {
  group = "application"
  description = "Holds a spoken conversation through the microphone and speaker until Enter."
  mainClass.set("com.google.adk.kt.examples.live.LiveAgentDemoKt")
  classpath = sourceSets["main"].runtimeClasspath
  // Enter stops the demo, so the terminal's input must reach it.
  standardInput = System.`in`
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveMultiAgent
tasks.register<JavaExec>("runLiveMultiAgent") {
  group = "application"
  description = "Serves live agents with their own voices and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveMultiAgentKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveNonBlockingToolAgent
tasks.register<JavaExec>("runLiveNonBlockingToolAgent") {
  group = "application"
  description = "Serves a live agent with a non-blocking tool and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveNonBlockingToolAgentKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveParallelToolsAgent
tasks.register<JavaExec>("runLiveParallelToolsAgent") {
  group = "application"
  description = "Serves a live agent with two tools and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveParallelToolsAgentKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveServer
tasks.register<JavaExec>("runLiveServer") {
  group = "application"
  description = "Serves a live agent and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveServerMainKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveSingleAgent
tasks.register<JavaExec>("runLiveSingleAgent") {
  group = "application"
  description = "Serves a live dice agent and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveSingleAgentKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveStreamingToolEvents
tasks.register<JavaExec>("runLiveStreamingToolEvents") {
  group = "application"
  description = "Serves a live agent with tool messages and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveStreamingToolEventsKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveToolCallbacksAgent
tasks.register<JavaExec>("runLiveToolCallbacksAgent") {
  group = "application"
  description = "Serves a live agent with tool callbacks and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveToolCallbacksAgentKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveToolsAgent
tasks.register<JavaExec>("runLiveToolsAgent") {
  group = "application"
  description = "Serves a live agent with streaming tools and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveToolsAgentKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_CLOUD_PROJECT=... ./gradlew :google-adk-kotlin-examples:runLiveWorkflow
tasks.register<JavaExec>("runLiveWorkflow") {
  group = "application"
  description = "Serves a workflow of live agents and the bundled dev UI on localhost."
  mainClass.set("com.google.adk.kt.examples.live.LiveWorkflowKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_API_KEY=... ./gradlew :google-adk-kotlin-examples:runGeminiDecisionsWorkflowDemo
tasks.register<JavaExec>("runGeminiDecisionsWorkflowDemo") {
  group = "application"
  description = "Runs the Gemini Decisions batch classification and ClassifierNode workflow demo."
  mainClass.set("com.google.adk.kt.examples.classifiers.GeminiDecisionsWorkflowDemoKt")
  classpath = sourceSets["main"].runtimeClasspath
}

// e.g. GOOGLE_API_KEY=... ./gradlew :google-adk-kotlin-examples:runClassifierToolGateDemo
tasks.register<JavaExec>("runClassifierToolGateDemo") {
  group = "application"
  description = "Runs the classifier-gated operations agent demo."
  mainClass.set("com.google.adk.kt.examples.hitl.ClassifierToolGateDemoAgentKt")
  classpath = sourceSets["main"].runtimeClasspath
}
