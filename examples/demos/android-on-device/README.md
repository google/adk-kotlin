# ADK Kotlin: On-Device Android Demo

A standalone Android app built with Kotlin and Jetpack Compose that runs an ADK
Kotlin `LlmAgent` completely on-device using Gemini Nano via the ML Kit GenAI
Prompt API. It requires no API key, no cloud backend, and no runtime Android
permissions — after Gemini Nano is provisioned by AICore, inference and tool
calls run offline.

Unlike the combined [Android examples app](../../android) (which lives inside
the multi-module repository build and includes a simpler ML Kit chat), this
directory is a self-contained Gradle project depending on the published ADK
Kotlin `2.1.0` artifacts (and `google-adk-kotlin-mlkit-android:2.1.0-beta`) so
it can be opened and built on its own. On top of that example, it adds
`STABLE`/`PREVIEW` × `FULL`/`FAST` model probing with download progress (falling
back to the default client), extra tools (current time, storage info, and
persistent `SharedPreferences` notes), an interactive debug inspector, and
streaming Markdown rendering.

## What it demonstrates

-   **On-device inference with Gemini Nano.** Probes ML Kit GenAI Prompt model
    configurations (`STABLE/FULL`, `STABLE/FAST`, `PREVIEW/FULL`,
    `PREVIEW/FAST`) to pick one that advertises `Feature.FUNCTION_CALLING`. If a
    candidate is `DOWNLOADABLE`, it triggers the download and reports progress.
    If none advertises function calling, it falls back to the default Gemini
    Nano client and runs chat offline without tools.
-   **KSP-generated `@Tool` functions.** Six local tools are declared in
    [`OnDeviceTools.kt`](app/src/main/kotlin/com/example/ondeviceadk/tools/OnDeviceTools.kt)
    and wired into the agent via `OnDeviceTools.generatedTools()`, generated at
    build time by `com.google.adk:google-adk-kotlin-processor`.
-   **Streaming and non-streaming runs.** A toggle in the composer switches
    `RunConfig.streamingMode` between `StreamingMode.SSE` (default) and
    `StreamingMode.NONE`, with a per-turn `maxLlmCalls` cap of `8` and
    streaming-safe Markdown rendering.
-   **Interactive debug inspector.** Toggling **Debug** in the top bar reveals:
    -   A collapsible status header with the resolved base model name, release
        stage/preference, `TOOLS ON`/`TOOLS OFF` badge, session ID, turn and
        tool-call counts, warmup time, advertised ML Kit features, registered
        `@Tool` signatures, the startup model probe log, and a **Clear Saved
        Notes** button.
    -   Full inline tool-call trace cards with pretty-printed JSON arguments,
        responses, durations, and event IDs (when Debug is off, tool calls show
        as compact pills that can be tapped to expand).
    -   A per-turn metrics footer beneath each agent reply showing total
        latency, time to first token (TTFT), stream chunk count, finish reason,
        tool count, and expandable model thoughts and raw ADK event timeline.

## Tools

All six tools read real local device state or store notes in app-private
`SharedPreferences` without requesting runtime permissions:

| Tool | Description |
| --- | --- |
| `get_battery_status` | Battery percentage, charging state, power source, and temperature (if reported). |
| `get_device_info` | Hardware/OS info for `property`: `model`, `manufacturer`, `android_version`, `api_level`, or `all`. |
| `get_current_time` | Current local date, time, day of week, and timezone. |
| `get_storage_info` | Available and total internal storage in GB, plus used percentage. |
| `save_note` | Saves a note (`title`, `content`) locally; overwrites an existing note with the same title (case-insensitive). |
| `list_notes` | Returns all locally saved notes. |

Conversation history is kept in memory via `InMemoryRunner` and
`InMemorySessionService`, so it resets when starting a new session (refresh
icon) or restarting the app. Saved notes persist in `SharedPreferences` across
sessions until cleared via **Clear Saved Notes** in the expanded Debug header.

## Project layout

-   [`MainActivity.kt`](app/src/main/kotlin/com/example/ondeviceadk/MainActivity.kt)
    — hosts the Compose UI and retains `OnDeviceChatController` in a
    `ViewModel` across configuration changes.
-   [`OnDeviceChatController.kt`](app/src/main/kotlin/com/example/ondeviceadk/chat/OnDeviceChatController.kt)
    — manages Gemini Nano probing and warmup, builds the `LlmAgent` and
    `InMemoryRunner`, collects `runAsync` events, and publishes `ChatUiState`.
-   [`ChatModels.kt`](app/src/main/kotlin/com/example/ondeviceadk/chat/ChatModels.kt)
    — UI state, chat timeline items, diagnostics, tool traces, and turn metrics.
-   [`JsonFormat.kt`](app/src/main/kotlin/com/example/ondeviceadk/chat/JsonFormat.kt)
    — pretty-prints tool arguments and responses as JSON for the debug view.
-   [`OnDeviceTools.kt`](app/src/main/kotlin/com/example/ondeviceadk/tools/OnDeviceTools.kt)
    — the six `@Tool` functions plus `NoteStore` (`SharedPrefsNoteStore` and
    `InMemoryNoteStore`).
-   [`ChatScreen.kt`](app/src/main/kotlin/com/example/ondeviceadk/ui/ChatScreen.kt),
    [`DebugComponents.kt`](app/src/main/kotlin/com/example/ondeviceadk/ui/DebugComponents.kt),
    [`MarkdownText.kt`](app/src/main/kotlin/com/example/ondeviceadk/ui/MarkdownText.kt),
    [`Theme.kt`](app/src/main/kotlin/com/example/ondeviceadk/ui/Theme.kt) —
    Jetpack Compose Material 3 chat UI, debug inspector, and streaming Markdown
    renderer.
-   [`app/src/test/kotlin/com/example/ondeviceadk/`](app/src/test/kotlin/com/example/ondeviceadk/)
    — JVM unit tests covering `OnDeviceTools` (and `generatedTools()`), JSON
    formatting, and the Markdown parser.

## Prerequisites

-   An Android device that supports **AICore** and **Gemini Nano** via ML Kit
    GenAI (`minSdk = 26`; `BIND_SERVICE` for AICore is declared in
    [`AndroidManifest.xml`](app/src/main/AndroidManifest.xml)). Function calling
    requires a Gemini Nano build that advertises `Feature.FUNCTION_CALLING`.
-   Android SDK with API 37 installed (`compileSdk = 37`, required transitively
    by `google-adk-kotlin-core`).
-   `ANDROID_HOME` set, or `sdk.dir` configured in `local.properties`.
-   JDK 17 or newer (Java source/target compatibility is 17).
-   Gradle (this demo has no wrapper of its own; run the repository root's
    `../../../gradlew`, or use a local Gradle 9 installation).

## Build & run

From this directory, with a supported Android device connected (or by opening
this folder directly in Android Studio):

```shell
../../../gradlew :app:installDebug
```

Then launch **On-Device ADK** on the device. Wait for the status dot under the
title to turn green (the first run may download Gemini Nano), then tap one of
the suggested prompts or enter your own:

-   *"What's my battery level and charging status?"*
-   *"What phone model and Android version is this?"*
-   *"What time is it and how much storage is free?"*
-   *"Save a note titled Demo with 'On-device ADK works offline'"*
-   *"List all my saved notes"*

To verify everything runs locally, enable airplane mode once the model is ready.

## Test

Run the JVM unit tests without a connected device:

```shell
../../../gradlew :app:testDebugUnitTest
```
