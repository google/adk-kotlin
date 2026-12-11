# Agent Development Kit (ADK) for Kotlin

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Maven Central](https://img.shields.io/maven-central/v/com.google.adk/google-adk-kotlin-core)](https://search.maven.org/artifact/com.google.adk/google-adk-kotlin-core)
[![r/agentdevelopmentkit](https://img.shields.io/badge/Reddit-r%2Fagentdevelopmentkit-FF4500?style=flat&logo=reddit&logoColor=white)](https://www.reddit.com/r/agentdevelopmentkit/)
[![Ask DeepWiki](https://deepwiki.com/badge.svg)](https://deepwiki.com/google/adk-kotlin)

<html>
    <h2 align="center">
      <img src="https://raw.githubusercontent.com/google/adk-python/main/assets/agent-development-kit.png" width="256"/>
    </h2>
    <h3 align="center">
      An open-source, code-first Kotlin toolkit for building, evaluating, and deploying sophisticated AI agents with flexibility and control.
    </h3>
    <h3 align="center">
      Important Links:
      <a href="https://google.github.io/adk-docs/">Docs</a> &
      <a href="https://github.com/google/adk-samples">Samples</a> &
      <a href="https://github.com/google/adk-python">Python ADK</a> &
      <a href="https://github.com/google/adk-java">Java ADK</a>.
    </h3>
</html>

Agent Development Kit (ADK) is designed for developers seeking fine-grained
control and flexibility when building advanced AI agents that are tightly
integrated with services in Google Cloud. It allows you to define agent
behavior, orchestration, and tool use directly in code, enabling robust
debugging, versioning, and deployment anywhere – from your laptop to the cloud.

ADK for Kotlin now follows a stable release cycle, with regular releases
published to
[Maven Central](https://search.maven.org/artifact/com.google.adk/google-adk-kotlin-core)
under [semantic versioning](https://semver.org/).

--------------------------------------------------------------------------------

## ✨ Key Features

-   **Rich Tool Ecosystem**: Utilize pre-built tools, custom functions, OpenAPI
    specs, or integrate existing tools to give agents diverse capabilities, all
    for tight integration with the Google ecosystem.

-   **Code-First Development**: Define agent logic, tools, and orchestration
    directly in Kotlin for ultimate flexibility, testability, and versioning.

-   **Modular Multi-Agent Systems**: Design scalable applications by composing
    multiple specialized agents into flexible hierarchies.

-   **On-device & Cloud Agents on Android**: Run agents fully on-device, tool
    calling included, with LiteRT-LM or Gemini Nano via ML Kit, reach the cloud
    with Firebase AI, and compose on-device and cloud models into a single
    hybrid system. See
    [On-device and Cloud Agents on Android](#-on-device-and-cloud-agents-on-android).

-   **First-Class Java Interop**: Build the same agents from plain Java, not just
    Kotlin, with a familiar, idiomatic API and no coroutines to learn. See
    [Using ADK from Java](#-using-adk-from-java).

## 🚀 Installation

If you're using Maven, add the following to your dependencies:

<!-- x-release-please-released-start-version -->

```xml
<dependency>
  <groupId>com.google.adk</groupId>
  <artifactId>google-adk-kotlin-core-jvm</artifactId>
  <version>2.0.0</version>
</dependency>
```

If you're using Gradle:

```kotlin
implementation("com.google.adk:google-adk-kotlin-core:2.0.0")
```

<!-- x-release-please-released-end -->

## 📦 Modules

Every module is published under the `com.google.adk` group and shares the
version shown above.

| Module                   | Artifact                                   | What it is for                                                                                              |
| ------------------------ | ------------------------------------------ | ----------------------------------------------------------------------------------------------------------- |
| `core`                   | `google-adk-kotlin-core`                   | Agents, models, tools, sessions, memory, artifacts and runners. The only dependency most projects need.     |
| `processor`              | `google-adk-kotlin-processor`              | KSP processor that generates tools from `@Tool`-annotated functions. Add it with `ksp(...)`.                |
| `webserver`              | `google-adk-kotlin-webserver`              | HTTP serving for your agents, headless or with the Development UI.                                          |
| `integrations`           | `google-adk-kotlin-integrations`           | All of the `integrations/*` modules below, in one dependency. JVM only.                                     |
| `integrations/spring`    | `google-adk-kotlin-integrations-spring`    | Use any Spring AI `ChatModel` (OpenAI, Anthropic, Vertex, ...) to drive an ADK agent. JVM only.             |
| `integrations/anthropic` | `google-adk-kotlin-integrations-anthropic` | Anthropic Claude models, built on the official Anthropic Java SDK. JVM only.                                |
| `integrations/openai`    | `google-adk-kotlin-integrations-openai`    | OpenAI models, and others behind a compatible Chat Completions endpoint, such as Gemini. JVM and Android.   |
| `integrations/bigquery`  | `google-adk-kotlin-integrations-bigquery`  | BigQuery agent analytics: a plugin that logs agent invocation events to a BigQuery table. JVM only.         |
| `a2a`                    | `google-adk-kotlin-a2a`                    | Agent2Agent (A2A) support for talking to remote agents.                                                     |
| `litertlm`               | `google-adk-kotlin-litertlm`               | On-device models through LiteRT-LM. Requires JDK 21+; see [litertlm/README.md](litertlm/README.md).         |
| `firebase`               | `google-adk-kotlin-firebase-android`       | Android-only model backed by Firebase AI Logic.                                                             |
| `mlkit`                  | `google-adk-kotlin-mlkit-android`          | Android-only on-device Gemini Nano through the ML Kit GenAI Prompt API. Published as a `-beta` pre-release. |

## 📚 Documentation

For building, evaluating, and deploying agents by follow the Kotlin
documentation & samples:

*   **[Documentation](https://google.github.io/adk-docs)**
*   **[Samples](https://github.com/google/adk-samples)**

## 🏁 Feature Highlight

### Same Features & Familiar Interface As Python ADK:

```kotlin
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.VertexCredentials
import com.google.adk.kt.tools.GoogleSearchTool

val rootAgent = LlmAgent(
    name = "search_assistant",
    description = "An assistant that can search the web.",
    model = Gemini(
        name = "gemini-4-hydrogen",
        vertexCredentials = VertexCredentials(location = "global"),
    ),
    instruction = Instruction("You are a helpful assistant. Answer user questions using Google Search when needed."),
    tools = listOf(GoogleSearchTool())
)
```

The agent calls Gemini on Vertex AI with Application Default Credentials
(`gcloud auth application-default login`) and the project from
`GOOGLE_CLOUD_PROJECT`.

GenAI SDK based `Gemini` currently prevents usage of `API_KEY` and
`GoogleCredentials` on Android. Use Firebase AI instead.

### ☕ Using ADK from Java

ADK Kotlin is built to be called from plain Java too, not only from Kotlin. Every
builder-style API mirrors the Kotlin one, so the search agent above is the same
agent in Java:

```java
import com.google.adk.kt.agents.BaseAgent;
import com.google.adk.kt.agents.LlmAgent;
import com.google.adk.kt.models.Gemini;
import com.google.adk.kt.models.VertexCredentials;
import com.google.adk.kt.tools.GoogleSearchTool;

BaseAgent rootAgent =
    LlmAgent.builder()
        .name("search_assistant")
        .description("An assistant that can search the web.")
        .model(
            new Gemini("gemini-4-hydrogen", VertexCredentials.builder().location("global").build()))
        .instruction(
            "You are a helpful assistant. Answer user questions using Google Search when needed.")
        .tools(GoogleSearchTool.builder().build())
        .build();
```

Coroutines stay out of the way. The `com.google.adk.kt.interop` package exposes
Java-facing base types that replace the engine's `suspend` functions and `Flow`
with `CompletableFuture` and Reactive Streams `Publisher`:

-   **`PublisherRunner`** wraps a runner and streams events as a
    `Publisher<Event>`, which adapts in one line to RxJava
    (`Flowable.fromPublisher(...)`), Reactor (`Flux.from(...)`), or Spring
    WebFlux; `runLive` does the same for a live conversation,
    which ends when its `LiveRequestQueue` is closed or the model ends the
    session. Both run on `Dispatchers.IO` plus what you pass as
    `coroutineContext`. For example, `MDCContext()` from
    kotlinx-coroutines-slf4j carries the caller's MDC into model and tool
    calls, and a dispatcher replaces IO.
-   **`CompletableFutureSessionService`, `CompletableFutureArtifactService`, and
    `CompletableFutureMemoryService`** wrap a session, artifact, or memory
    service so that each call returns a `CompletableFuture`, which Reactor
    adapts with `Mono.fromFuture(...)`. Closing a wrapper also closes the
    service it wraps, if that service is `AutoCloseable`.
-   **`BaseFutureTool`, `BaseSinglePublisherTool`, `BasePublisherTool`,
    `BaseFutureToolset`, `BaseFuturePlugin`, `BasePublisherModel`**, and the
    `BaseFuture*` session, memory, and artifact services let you implement ADK
    extension points in Java by overriding `CompletableFuture`- or
    `Publisher`-returning methods (`BaseSinglePublisherTool` awaits a single
    result and persists its final response in both turn-based and live runs).
-   **`BaseFutureLiveConnection`** lets a Java model support live
    connections: subclass it and return an instance in a `CompletableFuture`
    from the model's `BasePublisherModel.connectAsync` override. Its sends and
    close return `CompletableFuture`s, and each model turn is a `Publisher`.
-   **`InteropContextView`** lets Java code call a `Context`'s suspending
    methods, such as `loadArtifact`, `addSessionToMemory` and `runNode`, each of
    which returns a `CompletableFuture`.
-   **`@Tool` / `@Param` / `@SingleResult`** annotations work from Java:
    `ReflectiveTools.fromMethod(...)` turns an annotated plain method (including
    `CompletionStage<T>` and `@SingleResult` `Publisher<T>` single-result tools)
    into a tool for `javac`-only modules, or KSP can process `@Tool` directly
    when you build with the Kotlin toolchain.

See [`examples/java/`](examples/java) for runnable ports of this repository's
agents written entirely in Java.

### 📱 On-device and Cloud Agents on Android

ADK Kotlin agents run on Android either **fully on-device** — no API key and no
network at inference time, for offline, low-latency, or privacy-sensitive use —
or against the **cloud**. Every backend is a `Model` behind the same `LlmAgent`
API, so switching between them is a one-line change.

Backend     | Module                               | Inference | Tools
----------- | ------------------------------------ | --------- | -----
LiteRT-LM   | `google-adk-kotlin-litertlm`         | On-device | ✅ Yes
ML Kit      | `google-adk-kotlin-mlkit-android`    | On-device | ✅ Yes
Firebase AI | `google-adk-kotlin-firebase-android` | Cloud     | ✅ Yes

-   **LiteRT-LM** runs open models such as Gemma on-device through
    [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM), Google's on-device
    inference framework, with **full tool / function calling** so an on-device
    agent can drive custom tools. It runs on both Android and the JVM (desktop).
    See [litertlm/README.md](litertlm/README.md).
-   **ML Kit (Gemini Nano)** runs the built-in Gemini Nano model through the ML
    Kit GenAI Prompt API, with **tool / function calling** so an on-device agent
    can drive custom tools. Tool calling needs a Gemini Nano 4 model, whose
    `getAvailableFeatures()` include `Feature.FUNCTION_CALLING`; some devices
    reach it only through the `ModelReleaseStage.PREVIEW` model config. On any
    other model, ML Kit rejects requests with tools or function-call history;
    this affects agents with sub-agents or a parent because ADK adds the
    `transfer_to_agent` tool to them. It is Android-only and published as a
    `-beta` pre-release.
-   **Firebase AI** reaches a cloud Gemini model through Firebase AI Logic — the
    recommended way to call Gemini from Android without embedding an API key —
    with full tool calling.

#### Hybrid on-device + cloud systems

Because on-device and cloud models are interchangeable `Model` implementations,
you can **compose them into a single multi-agent system**: an on-device agent
can handle offline, cheap, or privacy-sensitive turns and delegate harder tasks
to a cloud agent, all within one `LlmAgent` hierarchy. See
[Modular Multi-Agent Systems](#-key-features) for how agents are composed.

All three backends have runnable multi-turn chat examples in the
[`examples/android/`](examples/android) Compose app — **LiteRT-LM chat**, **ML
Kit chat**, and **Firebase AI**. See the
[Android examples README](examples/android/README.md) for how to build and run
the app, obtain the on-device models, and configure Firebase.

### Serving agents over HTTP

Add `com.google.adk:google-adk-kotlin-webserver` alongside the core artifact.
`AdkApiServer` then serves the agent runtime contract — app discovery, sessions,
artifacts, the run endpoints, health and version — without the development
surface, so it can be deployed headlessly:

```kotlin
import com.google.adk.kt.webserver.AdkApiServer
import com.google.adk.kt.webserver.AdkServerConfig

fun main() = AdkApiServer(AdkServerConfig.inMemory(rootAgent)).start(wait = true)
```

That listens on port 8080. `inMemory` keeps session and artifact state in the
process, so it suits a local run; build `AdkServerConfig` directly to serve
several agents or to persist state.

Run it however you run any other main class. With the Gradle `application`
plugin that is `mainClass = "com.example.MainKt"` — a top-level `main` in
`Main.kt` compiles to `MainKt`, not `Main` — and then `./gradlew run`.

The server binds loopback, because these endpoints are unauthenticated, and
enforces per-request connection-peer, forwarding-header, DNS-rebinding (`Host`),
and `Origin` checks behind that default. Put your own authentication in front of
it before widening `host` (or setting `allowRemoteRequests = true` when
embedding `adkApiModule` into your own Ktor engine, and `allowOrigins` when
serving cross-origin browsers):

```kotlin
import com.google.adk.kt.webserver.AdkApiServer
import com.google.adk.kt.webserver.AdkServerConfig

fun main() =
  AdkApiServer(AdkServerConfig.inMemory(rootAgent).copy(host = "0.0.0.0")).start(wait = true)
```

### Exporting telemetry

The server exports traces over OTLP when a standard OpenTelemetry setting names
an endpoint, and exports nothing otherwise:

```shell
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318 ./gradlew run
```

The other standard `OTEL_*` environment variables and `otel.*` system properties
apply too, such as `OTEL_EXPORTER_OTLP_HEADERS`, `OTEL_SERVICE_NAME` and
`OTEL_RESOURCE_ATTRIBUTES`; the service is named `adk-web-server` unless they
name it. OTLP goes over `http/protobuf` unless `OTEL_EXPORTER_OTLP_PROTOCOL`
says otherwise. Any OpenTelemetry autoconfigure extensions on your classpath
also apply, except the GCP resource detector, whose metadata-server query can
block startup. To turn it on, list
`io.opentelemetry.contrib.gcp.resource.GCPResourceProvider` in
`OTEL_JAVA_ENABLED_RESOURCE_PROVIDERS`, together with any other resource
providers you want, since that list turns off the ones it leaves out.

ADK records traces only, so metrics and logs are exported only when
`OTEL_METRICS_EXPORTER` or `OTEL_LOGS_EXPORTER` asks for them, for example for
your own instruments. The Development UI trace view keeps working alongside the
export. Spans carry prompt and response content, exception events, and exception
messages only when `captureMessageContent` is on (off by default). When it is
off, failed spans record only the error type as `error.type` and the ERROR
status (stricter than Python ADK, which always records span exceptions).

If the settings fail to apply, the server logs a warning and runs without
exporting. If your application registers OpenTelemetry before the server starts,
the server uses it as it is: it applies none of these settings, and the
Development UI shows no traces. Don't set
`otel.java.global-autoconfigure.enabled`: with it set, anything that asks for
OpenTelemetry before the server starts configures it without the server's
settings.

### Development UI

Same as the beloved Python Development UI.
A built-in development UI to help you test, evaluate, debug, and showcase your agent(s).

`AdkDevServer` takes the same config and adds the UI at
`http://localhost:8080/dev-ui`, together with the trace and agent-graph
endpoints it drives (rejecting non-loopback peers and proxied or tunneled
requests even if `host` is widened, unless explicitly enabled via
`allowRemoteRequests = true`):

```kotlin
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer

fun main() = AdkDevServer(AdkServerConfig.inMemory(rootAgent)).start(wait = true)
```

To leave the UI unmounted, set the `webUiEnabled` field on `AdkServerConfig`:

```kotlin
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer

fun main() =
  AdkDevServer(AdkServerConfig.inMemory(rootAgent).copy(webUiEnabled = false)).start(wait = true)
```

Three things decide whether the UI is mounted. Highest wins:

1.  the `adk.web.ui.enabled` **system property**, when it is set to `true` or
    `false` in any casing — any other value is ignored with a warning
2.  the `webUiEnabled` **field on `AdkServerConfig`**, when it is not null
3.  the **server class**: `AdkApiServer` leaves the UI unmounted, `AdkDevServer`
    mounts it

So the system property is not an alternative to the field, it outranks it: a
stray `-Dadk.web.ui.enabled=true` in the launch environment re-mounts the UI even
though the config says `webUiEnabled = false`. It ranks highest so that a
deployment which cannot change code can still turn the UI off.

To try a few of this repository's own agents rather than your own:

```
GOOGLE_CLOUD_PROJECT=my-project ./gradlew :google-adk-kotlin-examples:runServer --args="--dev"
```

<img src="https://raw.githubusercontent.com/google/adk-python/main/assets/adk-web-dev-ui-function-call.png"/>

### Holding a live conversation

`LiveAgentDemo` holds a spoken conversation through the machine's microphone and
speaker until you press Enter. It streams audio through a `LiveRequestQueue` to
a live model, plays the model's voice, and prints both sides along with any
`getWeather` call and its result. Talking over the model cuts its reply short.
Use headphones, as there is no echo cancellation. To start it:

```shell
./gradlew :google-adk-kotlin-examples:runLiveAgentDemo
```

On macOS, allow your terminal to use the microphone (System Settings, Privacy
& Security, Microphone), or the demo hears only silence.

The live examples talk to `gemini-3.8-live` on Vertex AI in `us-central1`, so
they need application default credentials and a project:

```shell
gcloud auth application-default login
export GOOGLE_CLOUD_PROJECT=your-project
```

Some projects that work for text generation are refused a live session.

`CascadeLiveDemo` holds the same conversation with a text model instead of a
live one. `CascadeLive` wraps `gemini-4-hydrogen` in speech-to-text and
text-to-speech stages, so your speech is transcribed for the model and its reply
is spoken. It sets `LOW` thinking so replies start quickly. This API is
experimental. The demo calls Vertex AI's `global` location with the same
credentials and project, and its speech-to-text stage also opens a live session.
Its Java port is `CascadeLiveDemoJava`:

```shell
./gradlew :google-adk-kotlin-examples:runCascadeLiveDemo
./gradlew :google-adk-kotlin-examples-java:runCascadeLiveDemoJava
```

`LiveServerMain` serves one live agent together with the bundled dev UI:

```shell
./gradlew :google-adk-kotlin-examples:runLiveServer
```

Open `http://localhost:8080/dev-ui`, pick `room_assistant`, and click the
microphone button next to the chat box to talk to it. Typing in the chat box
doesn't work with this agent: typed text reaches the model as a regular,
non-live request, and `gemini-3.8-live` accepts only live sessions. To use a
port other than `8080`, add `--args="--port 9000"` to the Gradle command.

`LiveWorkflow` serves a workflow of live agents the same way. Each agent is a
task that talks until it is done: the first confirms you are John Doe and the
second checks your date of birth (July 12th, 1985), each passing its result to
the next, and the third tells you about your appointment. If your date of birth
does not match after two tries, a closing agent ends the call without sharing
it. To start it:

```shell
./gradlew :google-adk-kotlin-examples:runLiveWorkflow
```

Then pick `workflow` in the dev UI, click the microphone button, and say hello.

`LiveNonBlockingToolAgent` serves an agent the same way, with a tool that takes
ten seconds and is declared non-blocking, so the model keeps talking while it
runs. To start it:

```shell
./gradlew :google-adk-kotlin-examples:runLiveNonBlockingToolAgent
```

Then pick `non_blocking_tool_agent` in the dev UI, click the microphone button,
ask it to start a slow background task, and keep talking while it runs.

`LiveAgentDemoJava`, `LiveNonBlockingToolAgentJava`, `LiveServerMainJava` and
`LiveWorkflowJava` are the Java ports of `LiveAgentDemo`,
`LiveNonBlockingToolAgent`, `LiveServerMain` and `LiveWorkflow` and take the
same settings:

```shell
./gradlew :google-adk-kotlin-examples-java:runLiveAgentDemoJava
./gradlew :google-adk-kotlin-examples-java:runLiveNonBlockingToolAgentJava
./gradlew :google-adk-kotlin-examples-java:runLiveServerJava
./gradlew :google-adk-kotlin-examples-java:runLiveWorkflowJava
```

`LiveParallelToolsAgent` serves a home helper with two tools, `turn_on_lights`
and `turn_on_tv`, the same way. To start it, or its Java port
`LiveParallelToolsAgentJava`:

```shell
./gradlew :google-adk-kotlin-examples:runLiveParallelToolsAgent
./gradlew :google-adk-kotlin-examples-java:runLiveParallelToolsAgentJava
```

Then pick `parallel_tools_agent` in the dev UI, click the microphone button, and
ask it to turn on the lights and the TV: the model calls both tools in one turn.

`LiveToolCallbacksAgent` serves an agent whose tool calls pass through chains of
callbacks. Before a call runs, they log it, refuse weather for the restricted
locations `classified` and `secret`, and stop a division by zero; after it runs,
they add metadata to its result. To start it, or its Java port
`LiveToolCallbacksAgentJava`:

```shell
./gradlew :google-adk-kotlin-examples:runLiveToolCallbacksAgent
./gradlew :google-adk-kotlin-examples-java:runLiveToolCallbacksAgentJava
```

Then pick `tool_callbacks_agent` in the dev UI, click the microphone button, and
ask for the weather in London and in `classified`, or to divide 10 by 0. The
server's console shows each callback as it runs.

`LiveToolsAgent` serves an agent whose two tools keep streaming updates to the
model during the conversation: one reports a stock's price as it changes, and
the other counts the people in your camera's view and reports when the number
changes. The model stops either one by calling `stopStreaming`. To start it, or
its Java port `LiveToolsAgentJava`:

```shell
./gradlew :google-adk-kotlin-examples:runLiveToolsAgent
./gradlew :google-adk-kotlin-examples-java:runLiveToolsAgentJava
```

Then pick `tools_agent` in the dev UI, click the microphone button, and ask it
to monitor the price of a stock. To try the video monitor, also click the camera
button and ask it to watch how many people are in the video.

`LiveStreamingToolEvents` serves an agent whose streaming tool talks to two
audiences: each `Event` it emits goes straight to you, costing no model turn,
and every other value goes to the model, which reports it in its own words. To
start it, or its Java port `LiveStreamingToolEventsJava`:

```shell
./gradlew :google-adk-kotlin-examples:runLiveStreamingToolEvents
./gradlew :google-adk-kotlin-examples-java:runLiveStreamingToolEventsJava
```

Then pick `streaming_tool_events` in the dev UI, click the microphone button,
and ask it to monitor the price of a stock. Messages such as "Connected to the
XYZ price feed." come from the tool itself, while the price alerts come in the
model's words.

`LiveSingleAgent` serves a dice agent the same way. Ask it to roll a die or to
check which numbers are prime, and it calls a tool for each, storing rolls in
session state under `rolls`. To start it, or its Java port
`LiveSingleAgentJava`:

```shell
./gradlew :google-adk-kotlin-examples:runLiveSingleAgent
./gradlew :google-adk-kotlin-examples-java:runLiveSingleAgentJava
```

Then pick `single_agent` in the dev UI and click the microphone button.

`LiveMultiAgent` serves `multi_agent`, whose root agent answers weather
questions and hands the call to `roll_agent` for dice and `prime_agent` for
primes. Each agent's `Gemini` sets its own voice through `speechConfig`, so a
hand-over changes the voice you hear. To start it, or its Java port
`LiveMultiAgentJava`:

```shell
./gradlew :google-adk-kotlin-examples:runLiveMultiAgent
./gradlew :google-adk-kotlin-examples-java:runLiveMultiAgentJava
```

Then pick `multi_agent` in the dev UI, click the microphone button, and ask for
the weather, a dice roll, or whether a number is prime.

## 📂 Examples

The agent snippet above is the short version. Every runnable example lives under
the `examples` directory of this repository.

*   [`examples/`](examples) — JVM examples.

*   [`examples/java/`](examples/java) — the same agents written in plain Java,
    compiled against the published JVM artifacts to exercise the Java-facing
    surface.

*   [`examples/spring-boot/`](examples/spring-boot) — an order-support service
    with Spring Boot WebFlux, in [Java](examples/spring-boot/java) and in
    [Kotlin](examples/spring-boot/kotlin): a workflow of Gemini agents, function
    nodes, and tools backed by a Spring bean, answering requests with JSON or a
    stream of server-sent events.

*   [`examples/android/`](examples/android) — a Compose app showing the Android
    side, including the on-device (LiteRT-LM, ML Kit) and cloud (Firebase AI)
    agents described in
    [On-device and Cloud Agents on Android](#-on-device-and-cloud-agents-on-android).

The JVM and Java examples call Gemini on Vertex AI, except those that show
API-key authentication. Sign in with Application Default Credentials
(`gcloud auth application-default login`) and set `GOOGLE_CLOUD_PROJECT` to your
Google Cloud project before running them.

## 🤝 Contributing

We welcome contributions from the community! Whether it's bug reports, feature
requests, documentation improvements, or code contributions, please see our
[CONTRIBUTING.md](CONTRIBUTING.md) to get started.

## 📄 License

This project is licensed under the Apache 2.0 License - see the
[LICENSE](LICENSE) file for details.

--------------------------------------------------------------------------------

*Happy Agent Building!*
