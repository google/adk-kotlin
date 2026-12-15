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
  java
  application
}

group = "com.google.adk.kt.examples"
version = "1.0.0"

repositories {
  mavenCentral()
  google()
}

java {
  sourceCompatibility = JavaVersion.VERSION_21
  targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach {
  options.compilerArgs.add("-parameters")
}

val adkVersion = "2.1.0"

dependencies {
  implementation("com.google.adk:google-adk-kotlin-core:$adkVersion")
  implementation("com.google.adk:google-adk-kotlin-webserver:$adkVersion")
  implementation("info.picocli:picocli:4.7.6")
  implementation("org.jspecify:jspecify:1.0.0")

  testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
  testImplementation("org.reactivestreams:reactive-streams:1.0.4")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
  useJUnitPlatform()
}

application {
  mainClass.set("com.google.adk.kt.examples.live.LiveWorkflow")
  applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}
