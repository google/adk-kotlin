# ADK Kotlin: Live Workflow with Java Interop Demo

A standalone, pure-Java Gradle project demonstrating a live voice-agent workflow
built with ADK Kotlin `2.1.0` and served through the bundled ADK dev UI. It
compiles with `javac` alone (no Kotlin plugin or KSP) and uses ADK Kotlin's Java
interop APIs directly, without depending on ADK Java.

For the Kotlin equivalent of this workflow, see
[`LiveWorkflow.kt`](../../src/main/kotlin/com/google/adk/kt/examples/live/LiveWorkflow.kt).

## Workflow

The demo models a single inbound patient phone call handled by a care-team
assistant persona ("Daniel"). Each agent runs in `AgentMode.TASK` and talks
until it completes its task with `finish_task`; the first two hand a typed
`TaskResult` to the next node:

```
START ─▶ greeter_agent ─▶ dob_verifier_agent ─▶ route_on_verification
                                                  ├─ "verified"   ─▶ goals_agent
                                                  └─ "unverified" ─▶ closing_agent
```

-   **`greeter_agent`** (`LlmAgent`, `AgentMode.TASK`) — greets the caller and
    confirms they are speaking with **John Doe**, then completes with the
    confirmed name in `result`.
-   **`dob_verifier_agent`** (`LlmAgent`, `AgentMode.TASK`) — asks for the
    caller's date of birth, reads it back to confirm, and validates it with the
    `validate_date_of_birth` tool (`YYYY-MM-DD`). Completes with `"verified"` on
    a match, or `"unverified"` after two failed attempts.
-   **`route_on_verification`** (`FunctionNode`) — runs in Java via
    `FunctionNodes.of`. It routes to `"verified"` only when **both** the
    verifier returned `"verified"` **and** the tool recorded `dob_verified=true`
    in session state. Otherwise it routes to `"unverified"`, so the model cannot
    bypass verification on its own.
-   **`goals_agent`** (`LlmAgent`, `AgentMode.TASK`) — shares the mocked
    appointment (**Tuesday, June 16th at 3 PM with Dr. Example**), answers brief
    questions, and ends with `"Goodbye."`.
-   **`closing_agent`** (`LlmAgent`, `AgentMode.TASK`) — informs the caller that
    their identity could not be verified, directs them to the clinic's front
    desk, and ends with `"Goodbye."`.

## What it demonstrates

-   **Pure-Java ADK Kotlin usage.** Uses `Workflow.builder()`,
    `LlmAgent.builder()`, `App.builder()`, `Gemini.builder()`, and
    `FunctionNodes.of(...)` directly from Java 21, with `-parameters` enabled in
    [`build.gradle.kts`](build.gradle.kts) to preserve parameter names.
-   **Java interop without KSP or Kotlin.**
    -   `PatientRecords.validateDateOfBirth` is annotated with ADK Kotlin's
        `@Tool` and `@Param` and registered at runtime with
        `ReflectiveTools.fromMethod(...)`, since this project compiles with
        `javac` alone.
    -   In
        [`LiveWorkflowTest.java`](src/test/java/com/google/adk/kt/examples/live/LiveWorkflowTest.java),
        `BasePublisherModel`, `CompletableFutureSessionService`,
        `PublisherRunner`, and `AsyncJavaHelpers` drive the Kotlin runtime
        offline from Java.
-   **Tool-backed guardrails.** `validate_date_of_birth` writes `dob_verified`
    with `ToolContext.updateState(...)`, and `route_on_verification` checks that state flag
    before letting a caller reach `goals_agent`. The injected `toolContext`
    parameter is hidden from the model's tool declaration.
-   **Bundled dev UI over `AdkDevServer`.** Serves the `workflow` app in memory
    on loopback so a browser can connect with audio.

## Project layout

-   [`build.gradle.kts`](build.gradle.kts) — standalone Java 21 Gradle build
    depending on `google-adk-kotlin-core` and `google-adk-kotlin-webserver`
    (`2.1.0`), plus `picocli` and `jspecify`.
-   [`LiveWorkflow.java`](src/main/java/com/google/adk/kt/examples/live/LiveWorkflow.java)
    — workflow definition, `PatientRecords` mock tool, and `picocli` CLI
    entrypoint that starts `AdkDevServer`.
-   [`LiveWorkflowTest.java`](src/test/java/com/google/adk/kt/examples/live/LiveWorkflowTest.java)
    — offline JUnit 5 tests using a scripted `BasePublisherModel`.

## Prerequisites

-   JDK 21
-   Gradle (this demo has no wrapper of its own; run the repository root's
    `../../../gradlew`, or use a local Gradle 9 installation)
-   A Google Cloud project with Vertex AI enabled and access to a Gemini Live
    model (live models require a regional endpoint such as `us-central1`, not
    `global`)
-   Application Default Credentials configured via `gcloud`

## Run

Authenticate with Google Cloud, set your project ID, and start the dev server
from this directory:

```shell
gcloud auth application-default login
GOOGLE_CLOUD_PROJECT=my-project ../../../gradlew run
```

You can also pass CLI flags with `--args`:

```shell
../../../gradlew run --args="--project=my-project --location=us-central1 --port=8080 --model=gemini-3.8-live"
```

Options:

| Flag | Default | Description |
| --- | --- | --- |
| `--project` | `GOOGLE_CLOUD_PROJECT` | Google Cloud project ID. Always set this to your own project. |
| `--location` | `GOOGLE_CLOUD_LOCATION` or `us-central1` | Vertex AI region serving the live model. |
| `--model` | `gemini-3.8-live` | Gemini Live model name. |
| `--port` | `8080` | Port to listen on (`AdkServerConfig.DEFAULT_PORT`). |

Then open `http://localhost:8080/dev-ui` in your browser, select the `workflow`
app, and **click the microphone button** to start the call. Typed text goes to
`/run_sse`, which a live-only model rejects.

To try both branches, use the mocked patient record in `PatientRecords`:

-   **Caller name:** John Doe
-   **Date of birth (verified):** `1991-01-01` (January 1, 1991)
-   **Any other date of birth (twice):** routes to `closing_agent`

> Note: `AdkDevServer` binds loopback with no authentication and uses in-memory
> sessions; it is intended for local development and demos only.

## Test

Run the offline unit tests (no Google Cloud credentials or network access
required):

```shell
../../../gradlew test
```

The test suite verifies the `validate_date_of_birth` schema (exposing `dob`
only, not `toolContext`), both the verified and unverified routing paths, that a
spoofed `"verified"` result without a tool match still routes to
`closing_agent`, and CLI option parsing.
