# Kotlin 版 Agent Development Kit（ADK）

[![许可证](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Maven Central](https://img.shields.io/maven-central/v/com.google.adk/google-adk-kotlin-core)](https://search.maven.org/artifact/com.google.adk/google-adk-kotlin-core)
[![r/agentdevelopmentkit](https://img.shields.io/badge/Reddit-r%2Fagentdevelopmentkit-FF4500?style=flat&logo=reddit&logoColor=white)](https://www.reddit.com/r/agentdevelopmentkit/)
[![Ask DeepWiki](https://deepwiki.com/badge.svg)](https://deepwiki.com/google/adk-kotlin)

<html>
    <h2 align="center">
      <img src="https://raw.githubusercontent.com/google/adk-python/main/assets/agent-development-kit.png" width="256"/>
    </h2>
    <h3 align="center">
      一个开源、代码优先的 Kotlin 工具包，让你灵活、可控地构建、评估和部署复杂的 AI Agent。
    </h3>
    <h3 align="center">
      相关链接：
      <a href="https://google.github.io/adk-docs/">文档</a> &
      <a href="https://github.com/google/adk-samples">示例</a> &
      <a href="https://github.com/google/adk-python">Python ADK</a> &
      <a href="https://github.com/google/adk-java">Java ADK</a>。
    </h3>
</html>

Agent Development Kit（ADK）面向希望精细控制 AI Agent，并将其与 Google Cloud 服务紧密集成的开发者。你可以直接用代码定义 Agent 的行为、编排方式和工具调用，方便调试与版本管理，并将其部署在从笔记本电脑到云端的各种环境中。

Kotlin 版 ADK 现已进入稳定发布周期，遵循[语义化版本规范](https://semver.org/)，定期在 [Maven Central](https://search.maven.org/artifact/com.google.adk/google-adk-kotlin-core) 发布新版本。

--------------------------------------------------------------------------------

<a id="key-features"></a>

## ✨ 主要特性

- **丰富的工具生态**：使用现成工具、自定义函数、OpenAPI 规范，或接入已有工具，为 Agent 赋予多种能力，并与 Google 生态紧密集成。
- **代码优先的开发方式**：直接用 Kotlin 定义 Agent 逻辑、工具与编排流程，便于灵活调整、测试和版本管理。
- **模块化多 Agent 系统**：将多个专职 Agent 组成灵活的层级结构，构建可扩展的应用。
- **Android 端侧与云端 Agent**：通过 LiteRT-LM 或 ML Kit 提供的 Gemini Nano，让 Agent 完全在设备上运行，包括工具调用；也可以通过 Firebase AI 使用云端模型，或将两者组合成混合系统。详见 [Android 端侧与云端 Agent](#android-on-device-cloud-agents)。
- **完善的 Java 互操作支持**：除了 Kotlin，也能用纯 Java 和熟悉的 API 构建同样的 Agent，无须学习协程。详见[在 Java 中使用 ADK](#using-adk-from-java)。

## 🚀 安装

如果使用 Maven，在依赖中添加：

<!-- x-release-please-released-start-version -->

```xml
<dependency>
  <groupId>com.google.adk</groupId>
  <artifactId>google-adk-kotlin-core-jvm</artifactId>
  <version>2.2.0</version>
</dependency>
```

如果使用 Gradle：

```kotlin
implementation("com.google.adk:google-adk-kotlin-core:2.2.0")
```

<!-- x-release-please-released-end -->

## 📦 模块

所有模块均以 `com.google.adk` 为 group，版本与上文相同。

| 模块 | 构件 | 用途 |
| --- | --- | --- |
| `core` | `google-adk-kotlin-core` | Agent、模型、工具、会话、记忆、制品与运行器。大多数项目只需依赖此模块。 |
| `processor` | `google-adk-kotlin-processor` | KSP 处理器，为标注 `@Tool` 的函数生成工具。通过 `ksp(...)` 添加。 |
| `webserver` | `google-adk-kotlin-webserver` | 通过 HTTP 提供 Agent 服务，可无界面运行，也可搭配开发界面。 |
| `integrations` | `google-adk-kotlin-integrations` | 一次引入下列所有 `integrations/*` 模块。仅支持 JVM。 |
| `integrations/spring` | `google-adk-kotlin-integrations-spring` | 用任意 Spring AI `ChatModel`（OpenAI、Anthropic、Vertex 等）驱动 ADK Agent。仅支持 JVM。 |
| `integrations/anthropic` | `google-adk-kotlin-integrations-anthropic` | 基于 Anthropic 官方 Java SDK 接入 Claude 模型。仅支持 JVM。 |
| `integrations/openai` | `google-adk-kotlin-integrations-openai` | 通过 Chat Completions 或 Responses 接入 OpenAI 模型；也可通过 Chat Completions 接入 Gemini 等模型。支持 JVM 和 Android。 |
| `integrations/bigquery` | `google-adk-kotlin-integrations-bigquery` | BigQuery Agent 分析插件，将 Agent 调用事件记录到 BigQuery 表。仅支持 JVM。 |
| `a2a` | `google-adk-kotlin-a2a` | 支持 Agent2Agent（A2A）协议，与远程 Agent 通信。 |
| `litertlm` | `google-adk-kotlin-litertlm` | 通过 LiteRT-LM 使用端侧模型。需要 JDK 21 或更高版本；详见 [litertlm/README.md](litertlm/README.md)。 |
| `firebase` | `google-adk-kotlin-firebase-android` | 由 Firebase AI Logic 驱动的模型，仅支持 Android。 |
| `mlkit` | `google-adk-kotlin-mlkit-android` | 通过 ML Kit GenAI Prompt API 在 Android 设备上运行 Gemini Nano。以 `-beta` 预发布版本发布。 |

## 📚 文档

有关构建、评估和部署 Agent 的方法，请参阅 Kotlin 文档与示例：

- **[文档](https://google.github.io/adk-docs)**
- **[示例](https://github.com/google/adk-samples)**

## 🏁 功能速览

### 与 Python ADK 相近的功能和熟悉的接口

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

这个 Agent 通过 Vertex AI 调用 Gemini，使用应用默认凭据（执行 `gcloud auth application-default login` 获取），并从 `GOOGLE_CLOUD_PROJECT` 读取项目。

目前，基于 GenAI SDK 的 `Gemini` 在 Android 上不支持使用 `API_KEY` 和 `GoogleCredentials`；请改用 Firebase AI。

<a id="using-adk-from-java"></a>

### ☕ 在 Java 中使用 ADK

ADK Kotlin 也面向纯 Java 开发者。各构建器式 API 与 Kotlin API 对应，因此上面的搜索 Agent 也可以用 Java 编写：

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

Java 开发者无须直接处理协程。`com.google.adk.kt.interop` 包提供面向 Java 的基类，以 `CompletableFuture` 和 Reactive Streams 的 `Publisher` 替代引擎中的 `suspend` 函数与 `Flow`：

- **`PublisherRunner`** 包装运行器，以 `Publisher<Event>` 流式输出事件；只需一行代码，即可适配 RxJava（`Flowable.fromPublisher(...)`）、Reactor（`Flux.from(...)`）或 Spring WebFlux。`runLive` 也以同样方式处理实时对话，直到 `LiveRequestQueue` 关闭或模型结束会话。两者都在 `Dispatchers.IO` 加上你传入的 `coroutineContext` 上运行。例如，kotlinx-coroutines-slf4j 的 `MDCContext()` 可以将调用方的 MDC 传入模型和工具调用；传入 dispatcher 则会替换 IO dispatcher。
- **`CompletableFutureSessionService`、`CompletableFutureArtifactService` 和 `CompletableFutureMemoryService`** 分别包装会话、制品和记忆服务，使各方法返回 `CompletableFuture`，可供 Reactor 通过 `Mono.fromFuture(...)` 适配。关闭包装器时，如果底层服务实现了 `AutoCloseable`，也会将其关闭。
- **`BaseFutureTool`、`BaseSinglePublisherTool`、`BasePublisherTool`、`BaseFutureToolset`、`BaseFuturePlugin`、`BasePublisherModel`**，以及会话、记忆和制品服务对应的 `BaseFuture*` 类型，让你通过重写返回 `CompletableFuture` 或 `Publisher` 的方法，在 Java 中实现 ADK 扩展点。`BaseSinglePublisherTool` 会等待单个结果，并在普通轮次与实时运行中持久化最终响应。
- **`BaseFutureLiveConnection`** 让 Java 模型支持实时连接：继承此类，并从模型的 `BasePublisherModel.connectAsync` 实现中返回封装该实例的 `CompletableFuture`。发送和关闭操作返回 `CompletableFuture`，每一轮模型响应都是一个 `Publisher`。
- **`InteropContextView`** 让 Java 代码调用 `Context` 中的挂起方法，例如 `loadArtifact`、`addSessionToMemory` 和 `runNode`；这些调用都返回 `CompletableFuture`。
- **`@Tool`、`@Param` 和 `@SingleResult`** 注解也适用于 Java：对于仅使用 `javac` 的模块，`ReflectiveTools.fromMethod(...)` 可将带注解的普通方法（包括返回 `CompletionStage<T>` 的方法，以及标注 `@SingleResult`、返回单个结果 `Publisher<T>` 的方法）转换为工具；使用 Kotlin 工具链构建时，也可以让 KSP 直接处理 `@Tool`。

仓库中的 [`examples/java/`](examples/java) 提供了完全用 Java 编写、可运行的 Agent 移植示例。

<a id="android-on-device-cloud-agents"></a>

### 📱 Android 端侧与云端 Agent

ADK Kotlin Agent 既可在 Android 设备上**完全本地运行**——推理时无需 API Key 或联网，适合离线、低延迟或重视隐私的场景——也可调用**云端模型**。每种后端都通过同一 `LlmAgent` API 实现 `Model` 接口，切换时只需改动一行代码。

| 后端 | 模块 | 推理位置 | 工具调用 |
| --- | --- | --- | --- |
| LiteRT-LM | `google-adk-kotlin-litertlm` | 端侧 | ✅ 支持 |
| ML Kit | `google-adk-kotlin-mlkit-android` | 端侧 | ✅ 支持 |
| Firebase AI | `google-adk-kotlin-firebase-android` | 云端 | ✅ 支持 |

- **LiteRT-LM** 通过 Google 的端侧推理框架 [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM)，在设备上运行 Gemma 等开放模型。它**完整支持工具／函数调用**，端侧 Agent 因而能调用自定义工具。支持 Android 和 JVM（桌面）。详见 [litertlm/README.md](litertlm/README.md)。
- **ML Kit（Gemini Nano）** 通过 ML Kit GenAI Prompt API 运行设备内置的 Gemini Nano，支持**工具／函数调用**，让端侧 Agent 能调用自定义工具。工具调用需要 Gemini Nano 4 模型，且其 `getAvailableFeatures()` 返回的功能包含 `Feature.FUNCTION_CALLING`；部分设备只有使用 `ModelReleaseStage.PREVIEW` 模型配置才能获得该功能。对其他模型，ML Kit 会拒绝包含工具或函数调用历史的请求。这也影响带有子 Agent 或父 Agent 的 Agent，因为 ADK 会为其加入 `transfer_to_agent` 工具。此模块仅支持 Android，以 `-beta` 预发布版本发布。
- **Firebase AI** 通过 Firebase AI Logic 访问云端 Gemini 模型，完整支持工具调用。这是在 Android 上调用 Gemini、又无须将 API Key 嵌入应用的推荐方式。

#### 端侧与云端混合系统

端侧模型和云端模型都是可互换的 `Model` 实现，因此可以将它们**组合在同一个多 Agent 系统中**：端侧 Agent 处理需要离线运行、成本较低或涉及隐私的轮次，再把更复杂的任务交给云端 Agent；它们都处于同一个 `LlmAgent` 层级结构中。Agent 的组合方式见[模块化多 Agent 系统](#key-features)。

[`examples/android/`](examples/android) 中的 Compose 应用为这三种后端都提供了可运行的多轮聊天示例：**LiteRT-LM 聊天**、**ML Kit 聊天**和 **Firebase AI**。有关构建和运行应用、获取端侧模型及配置 Firebase 的方法，参阅 [Android 示例 README](examples/android/README.md)。

### 通过 HTTP 提供 Agent 服务

除核心构件外，再添加 `com.google.adk:google-adk-kotlin-webserver`。随后，`AdkApiServer` 即可在不启用开发界面的情况下，对外提供 Agent 运行时接口，包括应用发现、会话、制品、运行端点、健康检查与版本信息，适合无界面部署：

```kotlin
import com.google.adk.kt.webserver.AdkApiServer
import com.google.adk.kt.webserver.AdkServerConfig

fun main() = AdkApiServer(AdkServerConfig.inMemory(rootAgent)).start(wait = true)
```

服务默认监听 8080 端口。`inMemory` 将会话和制品状态保存在进程内，适合本地运行；若需同时提供多个 Agent，或持久化状态，可直接构建 `AdkServerConfig`。

像运行其他 `main` 类一样运行即可。若使用 Gradle 的 `application` 插件，应设置 `mainClass = "com.example.MainKt"`，再执行 `./gradlew run`。这是因为 `Main.kt` 中的顶层 `main` 会编译为 `MainKt`，而不是 `Main`。

这些端点未提供身份认证，因此服务器默认只绑定本机回环地址，并检查每个请求的连接对端、转发头、`Host`（防止 DNS 重绑定）和 `Origin`。在扩大 `host` 的监听范围前，请在服务前端加入自己的身份认证机制。如果把 `adkApiModule` 嵌入自有 Ktor 引擎并设置 `allowRemoteRequests = true`，或面向跨源浏览器设置 `allowOrigins`，也应如此：

```kotlin
import com.google.adk.kt.webserver.AdkApiServer
import com.google.adk.kt.webserver.AdkServerConfig

fun main() =
  AdkApiServer(AdkServerConfig.inMemory(rootAgent).copy(host = "0.0.0.0")).start(wait = true)
```

### 导出遥测数据

当标准 OpenTelemetry 配置指定了端点时，服务器会通过 OTLP 导出追踪数据；否则不导出：

```shell
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318 ./gradlew run
```

其他标准 `OTEL_*` 环境变量和 `otel.*` 系统属性也适用，例如 `OTEL_EXPORTER_OTLP_HEADERS`、`OTEL_SERVICE_NAME` 和 `OTEL_RESOURCE_ATTRIBUTES`。若未指定服务名，默认使用 `adk-web-server`。除非通过 `OTEL_EXPORTER_OTLP_PROTOCOL` 另行指定，否则 OTLP 使用 `http/protobuf`。类路径上的 OpenTelemetry 自动配置扩展同样生效，唯独 GCP 资源探测器例外：它查询元数据服务器时可能阻塞启动。如需启用，请将 `io.opentelemetry.contrib.gcp.resource.GCPResourceProvider` 以及你需要的其他资源提供器列入 `OTEL_JAVA_ENABLED_RESOURCE_PROVIDERS`；一旦指定该列表，未列出的提供器就会被禁用。

ADK 本身只记录追踪数据。因此，只有为你自己的监测手段设置 `OTEL_METRICS_EXPORTER` 或 `OTEL_LOGS_EXPORTER` 时，才会导出指标或日志。启用导出的同时，开发界面的追踪视图仍可使用。只有在开启 `captureMessageContent`（默认关闭）时，span 才会包含提示词、响应内容、异常事件和异常消息。关闭时，失败的 span 只记录 `error.type` 中的错误类型和 ERROR 状态；这比 Python ADK 更严格，后者始终记录 span 异常。

若配置无法生效，服务器会记录警告，并在不导出数据的情况下继续运行。如果应用在服务器启动前注册了 OpenTelemetry，服务器会直接使用现有配置，不应用上述设置，开发界面也不会显示追踪数据。不要设置 `otel.java.global-autoconfigure.enabled`：设置后，任何在服务器启动前请求 OpenTelemetry 的组件，都会绕过服务器配置而先行完成自动配置。

### 开发界面

与广受欢迎的 Python 版开发界面一样，内置的开发界面可用于测试、评估、调试和展示你的 Agent。

`AdkDevServer` 接收同样的配置，并在 `http://localhost:8080/dev-ui` 提供界面及其所需的追踪、Agent 关系图端点。即使扩大了 `host` 的监听范围，默认仍会拒绝来自非回环地址的连接，以及经过代理或隧道的请求；只有显式设置 `allowRemoteRequests = true` 才会放行：

```kotlin
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer

fun main() = AdkDevServer(AdkServerConfig.inMemory(rootAgent)).start(wait = true)
```

如果不想挂载界面，请设置 `AdkServerConfig` 的 `webUiEnabled` 字段：

```kotlin
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer

fun main() =
  AdkDevServer(AdkServerConfig.inMemory(rootAgent).copy(webUiEnabled = false)).start(wait = true)
```

是否挂载界面由以下三项决定，按优先级从高到低排列：

1. **系统属性** `adk.web.ui.enabled`：设置为不区分大小写的 `true` 或 `false` 时生效；其他值会被忽略并产生警告。
2. **`AdkServerConfig` 的 `webUiEnabled` 字段**：不为 `null` 时生效。
3. **服务器类**：`AdkApiServer` 默认不挂载界面，`AdkDevServer` 默认挂载。

因此，系统属性不只是字段的另一种设置方式，它的优先级更高。即使配置中写了 `webUiEnabled = false`，启动环境中遗留的 `-Dadk.web.ui.enabled=true` 仍会重新挂载界面。系统属性排在最前，是为了让无法修改代码的部署环境也能关闭界面。

若想先体验仓库自带的 Agent，而非自己编写，可以运行：

```
GOOGLE_CLOUD_PROJECT=my-project ./gradlew :google-adk-kotlin-examples:runServer --args="--dev"
```

<img src="https://raw.githubusercontent.com/google/adk-python/main/assets/adk-web-dev-ui-function-call.png"/>

### 实时语音对话

`LiveAgentDemo` 会通过电脑的麦克风和扬声器持续进行语音对话，直到你按下回车。它用 `LiveRequestQueue` 向实时模型传输音频流，播放模型生成的语音，并打印对话双方的内容，以及 `getWeather` 工具调用和结果。在模型说话时插话，会打断它当前的回复。示例没有回声消除功能，请使用耳机。启动命令：

```shell
./gradlew :google-adk-kotlin-examples:runLiveAgentDemo
```

在 macOS 上，请到“系统设置 → 隐私与安全性 → 麦克风”允许终端使用麦克风，否则示例只会收到静音。

实时示例通过 `us-central1` 的 Vertex AI 调用 `gemini-3.8-live`，因此需要应用默认凭据和项目：

```shell
gcloud auth application-default login
export GOOGLE_CLOUD_PROJECT=your-project
```

部分可以正常生成文本的项目，可能仍无法建立实时会话。

`CascadeLiveDemo` 也提供相同形式的对话，但使用文本模型而非实时模型。`CascadeLive` 在 `gemini-4-hydrogen` 前后分别加入语音转文本与文本转语音阶段：你的语音先被转写给模型，模型的回复再被读出来。示例将思考等级设为 `LOW`，让回复更快开始。此 API 仍处于实验阶段。它使用相同的凭据和项目访问 Vertex AI 的 `global` 区域；其中的语音转文本阶段也会建立实时会话。Java 版本名为 `CascadeLiveDemoJava`：

```shell
./gradlew :google-adk-kotlin-examples:runCascadeLiveDemo
./gradlew :google-adk-kotlin-examples-java:runCascadeLiveDemoJava
```

`LiveServerMain` 将一个实时 Agent 与内置开发界面一起提供服务：

```shell
./gradlew :google-adk-kotlin-examples:runLiveServer
```

打开 `http://localhost:8080/dev-ui`，选择 `room_assistant`，点击聊天框旁的麦克风按钮即可对话。这个 Agent 不支持在聊天框中输入文字：输入内容会作为普通的非实时请求发送，而 `gemini-3.8-live` 只接受实时会话。若要使用 8080 以外的端口，在 Gradle 命令后加上 `--args="--port 9000"`。

`LiveWorkflow` 以同样方式提供由多个实时 Agent 组成的工作流。每个 Agent 负责一项任务，完成后将结果交给下一个：第一个确认你是 John Doe，第二个核对出生日期（1985 年 7 月 12 日），第三个告知预约信息。如果两次尝试后出生日期仍不匹配，收尾 Agent 会结束通话，而不会透露预约信息。启动命令：

```shell
./gradlew :google-adk-kotlin-examples:runLiveWorkflow
```

然后在开发界面中选择 `workflow`，点击麦克风按钮，打声招呼即可。

`LiveNonBlockingToolAgent` 也以同样方式提供服务。它有一个耗时十秒、声明为非阻塞的工具，因此工具运行时模型仍能继续对话。启动命令：

```shell
./gradlew :google-adk-kotlin-examples:runLiveNonBlockingToolAgent
```

然后在开发界面中选择 `non_blocking_tool_agent`，点击麦克风按钮，请它启动一项耗时的后台任务，并在任务运行期间继续与它交谈。

`LiveAgentDemoJava`、`LiveNonBlockingToolAgentJava`、`LiveServerMainJava` 和 `LiveWorkflowJava` 分别是 `LiveAgentDemo`、`LiveNonBlockingToolAgent`、`LiveServerMain` 和 `LiveWorkflow` 的 Java 版本，配置要求相同：

```shell
./gradlew :google-adk-kotlin-examples-java:runLiveAgentDemoJava
./gradlew :google-adk-kotlin-examples-java:runLiveNonBlockingToolAgentJava
./gradlew :google-adk-kotlin-examples-java:runLiveServerJava
./gradlew :google-adk-kotlin-examples-java:runLiveWorkflowJava
```

`LiveParallelToolsAgent` 以同样方式提供一个家居助手，拥有 `turn_on_lights` 和 `turn_on_tv` 两个工具。启动它或其 Java 版本 `LiveParallelToolsAgentJava`：

```shell
./gradlew :google-adk-kotlin-examples:runLiveParallelToolsAgent
./gradlew :google-adk-kotlin-examples-java:runLiveParallelToolsAgentJava
```

然后在开发界面中选择 `parallel_tools_agent`，点击麦克风按钮，请它打开灯和电视；模型会在同一轮中调用两个工具。

`LiveToolCallbacksAgent` 展示工具调用如何经过多级回调：调用前记录日志，拒绝查询受限地点 `classified` 和 `secret` 的天气，并阻止除以零；调用后为结果添加元数据。启动它或其 Java 版本 `LiveToolCallbacksAgentJava`：

```shell
./gradlew :google-adk-kotlin-examples:runLiveToolCallbacksAgent
./gradlew :google-adk-kotlin-examples-java:runLiveToolCallbacksAgentJava
```

然后在开发界面中选择 `tool_callbacks_agent`，点击麦克风按钮，询问伦敦或 `classified` 的天气，或请它计算 10 除以 0。服务器控制台会显示各回调的执行情况。

`LiveToolsAgent` 有两个工具，会在对话过程中持续向模型推送更新：一个报告股票价格变化，另一个统计摄像头画面中的人数，并在人数变化时报告。模型可以调用 `stopStreaming` 停止其中任一工具。启动它或其 Java 版本 `LiveToolsAgentJava`：

```shell
./gradlew :google-adk-kotlin-examples:runLiveToolsAgent
./gradlew :google-adk-kotlin-examples-java:runLiveToolsAgentJava
```

然后在开发界面中选择 `tools_agent`，点击麦克风按钮，请它监控某只股票的价格。若要体验视频监控，还需点击摄像头按钮，请它留意画面中的人数。

`LiveStreamingToolEvents` 展示一个同时面向用户和模型的流式工具：它发出的每个 `Event` 都直接送达用户，不占用模型轮次；其余值则发送给模型，由模型用自己的话报告。启动它或其 Java 版本 `LiveStreamingToolEventsJava`：

```shell
./gradlew :google-adk-kotlin-examples:runLiveStreamingToolEvents
./gradlew :google-adk-kotlin-examples-java:runLiveStreamingToolEventsJava
```

然后在开发界面中选择 `streaming_tool_events`，点击麦克风按钮，请它监控某只股票的价格。诸如“Connected to the XYZ price feed.”的消息直接来自工具，价格提醒则由模型转述。

`LiveSingleAgent` 以同样方式提供一个骰子 Agent。请它掷骰子或判断哪些数字是质数，它会分别调用相应工具，并将掷骰结果保存在会话状态的 `rolls` 字段中。启动它或其 Java 版本 `LiveSingleAgentJava`：

```shell
./gradlew :google-adk-kotlin-examples:runLiveSingleAgent
./gradlew :google-adk-kotlin-examples-java:runLiveSingleAgentJava
```

然后在开发界面中选择 `single_agent`，点击麦克风按钮。

`LiveMultiAgent` 提供名为 `multi_agent` 的多 Agent 系统：根 Agent 回答天气问题，掷骰子交给 `roll_agent`，质数问题交给 `prime_agent`。每个 Agent 都通过各自 `Gemini` 的 `speechConfig` 设置声音，因此切换 Agent 时，你会听到声音变化。启动它或其 Java 版本 `LiveMultiAgentJava`：

```shell
./gradlew :google-adk-kotlin-examples:runLiveMultiAgent
./gradlew :google-adk-kotlin-examples-java:runLiveMultiAgentJava
```

然后在开发界面中选择 `multi_agent`，点击麦克风按钮，询问天气、请它掷骰子，或判断某个数字是否为质数。

## 📂 示例

上面的 Agent 代码只是简短展示。仓库中所有可运行的示例都位于 `examples` 目录下。

- [`examples/`](examples) —— JVM 示例。
- [`examples/java/`](examples/java) —— 用纯 Java 编写的相同 Agent；它们依赖已发布的 JVM 构件编译，用于验证面向 Java 的 API。
- [`examples/spring-boot/`](examples/spring-boot) —— 使用 Spring Boot WebFlux 的订单支持服务，同时提供 [Java](examples/spring-boot/java) 和 [Kotlin](examples/spring-boot/kotlin) 版本。它将 Gemini Agent、函数节点和由 Spring Bean 支持的工具编排成工作流，以 JSON 或服务器发送事件流响应请求。
- [`examples/android/`](examples/android) —— 展示 Android 能力的 Compose 应用，包括前文 [Android 端侧与云端 Agent](#android-on-device-cloud-agents) 一节介绍的端侧 Agent（LiteRT-LM、ML Kit）和云端 Agent（Firebase AI）。

除展示 API Key 认证的示例外，JVM 和 Java 示例都通过 Vertex AI 调用 Gemini。运行前请使用应用默认凭据登录（`gcloud auth application-default login`），并将 `GOOGLE_CLOUD_PROJECT` 设置为你的 Google Cloud 项目。

## 🤝 参与贡献

欢迎社区贡献！无论是报告问题、提出功能建议、改进文档还是贡献代码，都请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 📄 许可证

本项目采用 Apache 2.0 许可证，详情见 [LICENSE](LICENSE)。

--------------------------------------------------------------------------------

*祝你构建 Agent 顺利！*
