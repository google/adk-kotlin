# Changelog

## [3.0.0](https://github.com/google/adk-kotlin/compare/v2.2.0...v3.0.0) (2026-12-18)


### ⚠ BREAKING CHANGES

* This release removes `AgentLoader`, `SingleAgentLoader`, `MultiAgentLoader`, `AdkServerConfig.agentLoader`, `AdkServerConfig.Builder.agentLoader()`, and `State.getREMOVED()`. Serve agents through `AppLoader`, for example `InMemoryAppLoader(App(appName = "my_app", rootAgent = agent))`. From Java, read the `State.REMOVED` field instead of `State.getREMOVED()`. `AdkServerConfig` now requires a non-null `AdkServerConfig.appLoader` as its first constructor parameter. `Builder.build()` throws `IllegalStateException` if callers omit it. `AdkServerConfig.inMemory(agent)` throws `IllegalArgumentException` when the agent's name is not a valid app name, such as a name with a dot, a space, or a leading underscore or digit. Serve such an agent with `AdkServerConfig.inMemory(App(appName = "support_bot", rootAgent = agent))`.
* This release removes the `ExperimentalWorkflowApi` and `ExperimentalLiveApi` annotations. The workflow and live APIs need no opt-in. Delete every `@OptIn` and any other use of either annotation, and remove them from `-opt-in` compiler options, where they would otherwise produce an "unresolved marker" warning.

### Features

* add `CHAT` and `SINGLE_TURN` modes to `LlmAgent` ([cefb13b](https://github.com/google/adk-kotlin/commit/cefb13b85ecfc07297765a52cb11057a2f85d5c7))
* add `TASK` mode to `LlmAgent` ([8dc2f62](https://github.com/google/adk-kotlin/commit/8dc2f62ee4ea6323713f2833e2acbfa2c0fb1958))
* add a batch writer for the Storage Write API ([e863fac](https://github.com/google/adk-kotlin/commit/e863facc7faa6ec0b91b2d9080e68bd5d22fda2f))
* add CompletableFuture wrappers for the session, artifact, and memory services ([2f50281](https://github.com/google/adk-kotlin/commit/2f502817381be4cb1ca152ad6b221eeeb45f7dc3))
* add FunctionNodes.requestInput(RequestInput) and a State.REMOVED field for Java ([dd72922](https://github.com/google/adk-kotlin/commit/dd72922786fb4ca5b57ac3889a2f145148598cdf))
* add FunctionResponse.parts for media in function responses ([d201be5](https://github.com/google/adk-kotlin/commit/d201be581ee57ff5af2422fb3bf2df6ed41e000f))
* add isolation scopes for agents ([7bc2057](https://github.com/google/adk-kotlin/commit/7bc2057b724e6d9e7c220ce415a7c8fea1339126))
* add NodeInfo.name, runId, and parentRunId, and Event.nodeName ([408f038](https://github.com/google/adk-kotlin/commit/408f0386f24fd9079ae3abb86d94868bc6d95957))
* add ThinkingConfig builder and CascadeLive voice demo ([87f0238](https://github.com/google/adk-kotlin/commit/87f02382539e15724483deb2632ca8f80b117d28))
* **auth:** add an internal serializer for API key and HTTP credentials ([a8ee84c](https://github.com/google/adk-kotlin/commit/a8ee84c5fdb0720e05217cbe6acf69c28486fcc8))
* **auth:** add AuthConfig ([c01be47](https://github.com/google/adk-kotlin/commit/c01be471d16242ebce053b6fab0fa8c3248083bc))
* **auth:** add Context.requestCredential and getAuthResponse ([4b84da4](https://github.com/google/adk-kotlin/commit/4b84da42dc1b2504c8e6e8b49bd937bc97b1b8c7))
* **auth:** add CredentialJson so custom credential stores keep credential secrets ([3f0348d](https://github.com/google/adk-kotlin/commit/3f0348da07a3ad0499005ba99931bd833a08f79a))
* **auth:** add CredentialService and InMemoryCredentialService ([79adeeb](https://github.com/google/adk-kotlin/commit/79adeeb3fc57e4a7ddd932c3e71bee2cfb6c560a))
* **auth:** add EventActions.requestedAuthConfigs ([9a43913](https://github.com/google/adk-kotlin/commit/9a4391387e33bc730e5961e259b03e88d3caaeb8))
* **auth:** add factories for API key schemes and credentials and OAuth2 access tokens ([f36845c](https://github.com/google/adk-kotlin/commit/f36845c86667c586a823ff8edde1113d6bcd9b06))
* **auth:** add internal authorization URL building ([72b068f](https://github.com/google/adk-kotlin/commit/72b068f81ef890d7272f415313f841b1deb95140))
* **auth:** add internal PKCE code verifier and S256 challenge ([02b2985](https://github.com/google/adk-kotlin/commit/02b298513435ab5ef54fce5e99a567f0a029362b))
* **auth:** add internal secure random string generation ([3d2d6aa](https://github.com/google/adk-kotlin/commit/3d2d6aaac26e907cff21441514166ade5baefccc))
* **auth:** add SessionStateCredentialService ([580af74](https://github.com/google/adk-kotlin/commit/580af7408e5a8ccf8e1e8b6315743146336cf3fa))
* **auth:** add SignInRequest and Event.signInRequests ([8b1dbe5](https://github.com/google/adk-kotlin/commit/8b1dbe501258324f6ed2096004082e7cf7134826))
* **auth:** add the OpenID Connect schemes ([d93eb79](https://github.com/google/adk-kotlin/commit/d93eb795fc8358052190e6f4e2801e3391933845))
* **auth:** build the sign-in request for a credential ([eb9361b](https://github.com/google/adk-kotlin/commit/eb9361b4000357d76f5d4e5fe35d8b8f869ba1ef))
* **auth:** derive a credential key when none is given ([3855a99](https://github.com/google/adk-kotlin/commit/3855a99913f66f9749c1e7dc5ea5246bacefa892))
* **auth:** emit sign-in requests and end the agent call ([d245af1](https://github.com/google/adk-kotlin/commit/d245af13e0cb411c5e6837cdf309a273ef813149))
* **auth:** let Java leave out optional auth type arguments ([057027f](https://github.com/google/adk-kotlin/commit/057027f4de4eda157e16c84f321729945fca1cf6))
* **auth:** make AuthConfig.credentialKey a CredentialKey ([c6c7168](https://github.com/google/adk-kotlin/commit/c6c7168c371eeb08744f4124cd9121c223f5cf8a))
* **auth:** store sign-in responses and re-run the tools that asked ([024c8ff](https://github.com/google/adk-kotlin/commit/024c8ff170fce7a0280607938fd40e675628f00f))
* **bigquery:** add gcsPathPrefix and split large batches ([a2dec5c](https://github.com/google/adk-kotlin/commit/a2dec5cc365d8a77483d2b41885f7daa79eaab8b))
* **bigquery:** offload binary and large text parts to Cloud Storage ([f1927c3](https://github.com/google/adk-kotlin/commit/f1927c30fa069532c33a9738e69a9dca9bb357ff))
* **bigquery:** write analytics rows in background batches ([3d002e1](https://github.com/google/adk-kotlin/commit/3d002e103e6406fb71bdc744eb4a73c2683bf5c8))
* carry a Java caller's coroutine context into runs and reflective tools ([73cfb2e](https://github.com/google/adk-kotlin/commit/73cfb2e64de557e1c635cf08b3b0b78e60b76c99))
* **classifiers:** add ClassifierNode for workflow routing ([0e1417c](https://github.com/google/adk-kotlin/commit/0e1417c7ae42028f2672a93dc3e0b719822e71e8))
* **classifiers:** add Java future bridges for Classifier ([c1b4910](https://github.com/google/adk-kotlin/commit/c1b491014bf44596ee0f0827de4be3a90cdd9d5d))
* **classifiers:** add LlmClassifier backed by Model ([9c011fb](https://github.com/google/adk-kotlin/commit/9c011fbd4330c5a1b1025a8858bf8e217616b245))
* **classifiers:** add the experimental Classifier interface and its question and answer types ([98f6a8e](https://github.com/google/adk-kotlin/commit/98f6a8e762333f27835f5d0a2cb9a090b2fcc85a))
* **classifiers:** serialize questions and answers as JSON ([03978aa](https://github.com/google/adk-kotlin/commit/03978aaa9a977f1d481c92da7ed82dc926b1070d))
* **core:** add an artifact version-metadata API ([9c81b0d](https://github.com/google/adk-kotlin/commit/9c81b0d5f7ddcc5cd13336c44b826bdd77f10bdc))
* **core:** add ToolExecutionMode to RunConfig for sequential tool calls ([f778bff](https://github.com/google/adk-kotlin/commit/f778bffa5da3abd5df65c0e73269ab7abc44d18d))
* **core:** report artifact version metadata in file and GCS services ([4dbf8ea](https://github.com/google/adk-kotlin/commit/4dbf8eab67c10bce5cd718869ef4f2b1d4c3d8a5))
* **core:** store and read typed session state with updateStateTyped and readStateTyped ([244ddb7](https://github.com/google/adk-kotlin/commit/244ddb74a4630eb1ab6a8730bbf2e1cbe75a6725))
* Expand BigQueryAgentAnalyticsPlugin to support full agent execution lifecycle logging ([0ba6825](https://github.com/google/adk-kotlin/commit/0ba6825a8b05801c97b327be900f0a3e3f4fb59c))
* fill in schema defaults for omitted properties ([6682a0a](https://github.com/google/adk-kotlin/commit/6682a0a682fd8a0ed691d36e9a3c0c63b046bbc9))
* **firebase:** bump Firebase BOM to 35.0.2 (firebase-ai 18.0.0) and add ADK usage label ([4426528](https://github.com/google/adk-kotlin/commit/4426528d4f7b0fdbb2c789bc2f9498168a81b46f))
* follow `transfer_to_agent` handoffs as workflow nodes ([8058f6d](https://github.com/google/adk-kotlin/commit/8058f6d445f62968d4a35781dd82437218eede73))
* **interop:** add @SingleResult for single-result Publisher tools ([a5980cb](https://github.com/google/adk-kotlin/commit/a5980cbeb659bcaebc950a73580f790b4798274d))
* **interop:** add BaseSinglePublisherTool and unwrap non-streaming FunctionResponse ([719ff4f](https://github.com/google/adk-kotlin/commit/719ff4f12c7d7ce86b62d0a24afb50d532f2ba26))
* **interop:** expose artifact version metadata to Java ([165ff20](https://github.com/google/adk-kotlin/commit/165ff20e81802f6d722e61e769ba27bb09df6346))
* **interop:** support CompletionStage return types in @Tool methods ([83ee48c](https://github.com/google/adk-kotlin/commit/83ee48c581ae6bbdb23f91da22e77b716519598f))
* keep a node agent's history to its own node path ([7e4ee2d](https://github.com/google/adk-kotlin/commit/7e4ee2dd446b1e38b53b2d392199e073206b25d3))
* let a typed node ask the user to approve a run ([b565666](https://github.com/google/adk-kotlin/commit/b565666ebd145cde83fe2abbabb662f305a561b4))
* let a typed workflow node body ask for human input with requestInput ([af8ad2c](https://github.com/google/adk-kotlin/commit/af8ad2c02bec0b1eeeb38b255b892b8b83a97984))
* let Java code call a Context's suspend methods through InteropContextView ([d5ee7bf](https://github.com/google/adk-kotlin/commit/d5ee7bf1bd8bbb0d8534b974a7f358f8c88cbf7a))
* let models report whether they take an output schema with tools ([b7f1081](https://github.com/google/adk-kotlin/commit/b7f1081545ad165a7bc7cf2ad1d7679fb73552d3))
* let tools stream through a Reactive Streams Publisher ([5083147](https://github.com/google/adk-kotlin/commit/50831474c063909afb76c90bc40787792f40faa4))
* **litertlm:** add `Content.VideoFrames` and `VideoFrame` to LiteRT-LM Kotlin API ([c2cdbfa](https://github.com/google/adk-kotlin/commit/c2cdbfa1039950d5a41b9c4ba0c7f7520f9d43ef))
* **live:** accept text beside a function response on the live queue ([0d670ef](https://github.com/google/adk-kotlin/commit/0d670ef57ace53e343df56ee262c535c74ace344))
* **live:** add an avatar configuration for live conversations ([6e45a79](https://github.com/google/adk-kotlin/commit/6e45a791fb371ecd58953c8e4ab849531a99b905))
* **live:** add BaseTool.behavior to declare tools blocking or non-blocking ([2740a81](https://github.com/google/adk-kotlin/commit/2740a81849866bc936dc99a94eb4fc6fa7620138))
* **live:** add GeminiStt, a Gemini speech-to-text stage ([92a7b94](https://github.com/google/adk-kotlin/commit/92a7b9474b719d4a644616f8e62b573b89693613))
* **live:** add GeminiTts, a Gemini text-to-speech stage ([83d3b8e](https://github.com/google/adk-kotlin/commit/83d3b8e2d6ef626dd6c4555e28a9e051302c3cd9))
* **live:** add LiveConnection.sendContextUpdate ([989c9c4](https://github.com/google/adk-kotlin/commit/989c9c48efcd69ed6f17c2dfa9f7d7d645599071))
* **live:** add LiveRunConfig.handoverDelay defaulting to 100 ms ([0e3ca7b](https://github.com/google/adk-kotlin/commit/0e3ca7b8fb4557d62fdb8ffaa16f654e6a65c458))
* **live:** add PrewarmingLiveModel to open live connections ahead of time ([48caeec](https://github.com/google/adk-kotlin/commit/48caeecda75852066bc80f73fda05c25b55e5523))
* **live:** add Publisher bases for Java speech-to-text and text-to-speech stages ([524fd93](https://github.com/google/adk-kotlin/commit/524fd9343e67481adb8adc1c5693a250d5f47ebf))
* **live:** add RunConfig.saveLiveBlob to record live audio as artifacts ([29694fa](https://github.com/google/adk-kotlin/commit/29694fa80641c2798b1d6bf4a1b7e90fbc38e27b))
* **live:** add Runner.runLive, the public entrypoint ([79396fa](https://github.com/google/adk-kotlin/commit/79396fa1a3c4a979a9b95cdb26b26d013321de6e))
* **live:** add the SpeechToText and TextToSpeech stage interfaces ([72d1969](https://github.com/google/adk-kotlin/commit/72d1969db327098ef425397fcc882999d60fae4c))
* **live:** declare streaming tools NON_BLOCKING to the model ([a8c4c7f](https://github.com/google/adk-kotlin/commit/a8c4c7f5753aa3266699d4bad771c3cc1eb193e3))
* **live:** decode live client frames and encode live events ([d8ef5d8](https://github.com/google/adk-kotlin/commit/d8ef5d84d950bc84fdde92f0be21f09c3fd37af3))
* **live:** deliver a streaming tool's Events to the caller only ([0ee2f30](https://github.com/google/adk-kotlin/commit/0ee2f30befc547ff898d046ea70efc885b22987c))
* **live:** expose LiveRequestQueue.isClosed and InvocationContext.liveRequestQueue ([01647af](https://github.com/google/adk-kotlin/commit/01647af3770940be9396cd31617d826e9516eca0))
* **live:** fail a second live node before it connects ([966ff56](https://github.com/google/adk-kotlin/commit/966ff5680bcf96199154e6aa83d1eadee10dd090))
* **live:** keep a live task's media out of the session and save its unsaved audio ([4a3716f](https://github.com/google/adk-kotlin/commit/4a3716f3d4e76fa434d7ece8cc51520cef7ae92b))
* **live:** keep CascadeLive from talking over a user who is still speaking ([ab346c8](https://github.com/google/adk-kotlin/commit/ab346c87ff0309d73cfb428c72dc2c902ab1c412))
* **live:** keep CascadeLive listening during non-blocking calls and honor their scheduling ([edd4b3d](https://github.com/google/adk-kotlin/commit/edd4b3d337d6c7368d721caa54d573b03407f11b))
* **live:** let a streaming tool read the live input from Context.liveRequests ([248cb5b](https://github.com/google/adk-kotlin/commit/248cb5b03955ce1a200f571f540dac84d2ff1c84))
* **live:** let CascadeLive listen without speaking when it has no text-to-speech stage ([630a2ed](https://github.com/google/adk-kotlin/commit/630a2edb290679b562b85c56ac03e28292324a3b))
* **live:** let the operator pick the avatar for VIDEO sessions ([193b343](https://github.com/google/adk-kotlin/commit/193b343b3df9be33afb5cb3dad92380e8db11147))
* **live:** let tools set when the model reacts to their responses ([a4a0a33](https://github.com/google/adk-kotlin/commit/a4a0a33a91ee6adbaefb0dd7ce2963d5ca4bf513))
* **live:** record a final answer for each stream that ends ([ec60fae](https://github.com/google/adk-kotlin/commit/ec60faea47fd3d4c57bd00d8d0663f8d432ba278))
* **live:** run a graph agent node's transfer target live ([2158f73](https://github.com/google/adk-kotlin/commit/2158f73979b080686633a1619172c5b50deeebf6))
* **live:** run a text model live with speech-to-text and text-to-speech stages ([9688643](https://github.com/google/adk-kotlin/commit/96886438dc014451704026a0d321a6ea6c988da8))
* **live:** run a workflow root with Runner.runLive ([0832116](https://github.com/google/adk-kotlin/commit/0832116d8398a699d460bd0f1561c34d0f82e508))
* **live:** run chat agent nodes live ([f02e750](https://github.com/google/adk-kotlin/commit/f02e7508795893e52ced25a4fc877049885ad9b4))
* **live:** run graph task agent nodes live ([b750bfc](https://github.com/google/adk-kotlin/commit/b750bfc0ad2a9214d531b40f97467e27d9cf0e41))
* **live:** run SequentialAgent in live mode ([c65cc1b](https://github.com/google/adk-kotlin/commit/c65cc1bc137fe247839500f34bda6b3e2efc0891))
* **live:** run task agents live from runNode and chat nodes ([7908992](https://github.com/google/adk-kotlin/commit/7908992d3d2f056d8eb7440e57c0da8d3797cddf))
* **live:** run task agents that delegate to task sub-agents live ([7ae31a0](https://github.com/google/adk-kotlin/commit/7ae31a01da54903adcd0aa604e1210ec8c4d1958))
* **live:** run tool calls in the background ([d340d85](https://github.com/google/adk-kotlin/commit/d340d8524e551fcc0db025749e120c2c9370cb9c))
* **live:** save the user's image frames with saveLiveBlob ([6de2457](https://github.com/google/adk-kotlin/commit/6de24575584b36564027281242abe87c36465b3c))
* **live:** serve /run_live from adkApiModule and the servers ([01fa7ad](https://github.com/google/adk-kotlin/commit/01fa7ad040446f7b5ac14bfda37b974405341038))
* **live:** stop a streaming tool when the model calls stop_streaming ([ae938af](https://github.com/google/adk-kotlin/commit/ae938afc1b157db5184e2ed40f4fcb9f2de8afd9))
* **live:** stream a repeated tool call once ([0355356](https://github.com/google/adk-kotlin/commit/0355356e47e2a622212f4f6abb2ae5dfd3bcd9b8))
* **live:** stream a run to Java with PublisherRunner.runLive ([bc40fdd](https://github.com/google/adk-kotlin/commit/bc40fddea3ee68915fc634aaa4bb9ab487f1823a))
* **live:** stream results from tools that return a Flow ([3f1afd0](https://github.com/google/adk-kotlin/commit/3f1afd0c0be8d3cbb511519af3cc2dd1fa2dd456))
* **live:** support response scheduling on @Tool ([d5066b3](https://github.com/google/adk-kotlin/commit/d5066b3e8fc9c514aabadd164b0fdcc65d1abaa5))
* **live:** support transfer_to_agent in live runs ([2a087fd](https://github.com/google/adk-kotlin/commit/2a087fd1e9c7622bf96b026ad70f4472e4c39b14))
* **live:** wait up to 10 s for background tool calls when a live run ends ([68f9442](https://github.com/google/adk-kotlin/commit/68f9442cac661bbaa9cbcc60ddf0ea51cc21d252))
* **mlkit:** support on-device tool calling with ML Kit GenAI 1.0.0 ([94fb400](https://github.com/google/adk-kotlin/commit/94fb4004ad5b6b9e828ddd6caec13ef91a94c38d))
* **models:** add LlmRequest.tools ([c4959b2](https://github.com/google/adk-kotlin/commit/c4959b2d4a1ba8d5a7124cfe18b6770d867c0591))
* **models:** tag Google API tracking headers with the hosting runtime ([72e46d2](https://github.com/google/adk-kotlin/commit/72e46d254f5301919e51e291fe698ec93db56c9c))
* move BigQuery agent analytics to its own integrations-bigquery module ([5383188](https://github.com/google/adk-kotlin/commit/5383188b7029e9da066b2607f95e1584e927c831))
* move media a tool returns into function-response parts ([ada6585](https://github.com/google/adk-kotlin/commit/ada658577d9f0ff81ab0e2b7614b0745c2634759))
* **plugins:** add Plugin.onAgentError ([82bc729](https://github.com/google/adk-kotlin/commit/82bc7294354a216f2949551aa0651e39d2a2bf08))
* **processor:** let @Tool functions return a Flow ([cabec44](https://github.com/google/adk-kotlin/commit/cabec44d807d25d8dbd3bd4a368bda6463a0c11a))
* reject a workflow node output that has no JSON form at the node ([c40cc40](https://github.com/google/adk-kotlin/commit/c40cc409e127b6011e42106c26a32e5cc82769e8))
* remove the deprecated AgentLoader API and State.getREMOVED ([eca16d8](https://github.com/google/adk-kotlin/commit/eca16d813f189b332e43ee7b021df163f67fb328))
* remove the ExperimentalWorkflowApi and ExperimentalLiveApi annotations ([0d56dca](https://github.com/google/adk-kotlin/commit/0d56dcabd3d8c9f5bf6f510750b06bfe9f948d69))
* replay finished workflow children when a node retries ([7b26476](https://github.com/google/adk-kotlin/commit/7b2647603dc0c9f27e2103cbdfbc51de3602d141))
* run a parentless `LlmAgent` workflow node as a single turn ([ae85023](https://github.com/google/adk-kotlin/commit/ae850232f9249d5f6a2494242bba6b6dd2c20c46))
* run a root `LlmAgent` passed as a node as a workflow node ([7c696c4](https://github.com/google/adk-kotlin/commit/7c696c41d48fb99ae47340d7ffaf82373980daf2))
* run a single-turn `LlmAgent` node without history by default ([d6559ae](https://github.com/google/adk-kotlin/commit/d6559ae9c6d93e97004a31b9c34d969293e9b336))
* run Java calls in the caller's context ([abe2aa4](https://github.com/google/adk-kotlin/commit/abe2aa4c313c5c13ab72045e30d3f23bc5c09201))
* **runners:** add autoCreateSession and check sessions in the runner ([bb02e3d](https://github.com/google/adk-kotlin/commit/bb02e3d007556c8cd6af1d8811e13198dc96e445))
* **runners:** limit the session events a run loads with RunConfig.sessionLoadConfig ([2531905](https://github.com/google/adk-kotlin/commit/2531905ffc493af6bfa01596aed4345fcde33dab))
* **schema:** read schema values as JSON and check schema compatibility ([e7e9541](https://github.com/google/adk-kotlin/commit/e7e9541dfcfa73d98c809fbbfa8f6e95a1b9278c))
* send function-response media to Claude and OpenAI ([f6e877b](https://github.com/google/adk-kotlin/commit/f6e877b24187f277332d8abc2d0aeeb24336f8df))
* send function-response media to Firebase, Spring AI, and LiteRT-LM models ([9547805](https://github.com/google/adk-kotlin/commit/9547805caedd3447bd65e7328c3cded567e8ba1f))
* **sessions:** add an optional read cache to BufferedSessionService ([34f0016](https://github.com/google/adk-kotlin/commit/34f001672c6d89614875bd66b711cc6a6611d930))
* **sessions:** add BufferedSessionService to persist session writes in the background ([1fc0124](https://github.com/google/adk-kotlin/commit/1fc01247a9a19c73b2122f96431142c48300a978))
* **sessions:** add SessionJson so custom session stores keep credential secrets ([4cf3159](https://github.com/google/adk-kotlin/commit/4cf3159475b2a3d318352ec4bd243dc7de3a7f0e))
* **sessions:** use SessionJson without the experimental auth opt-in ([14baa6c](https://github.com/google/adk-kotlin/commit/14baa6cb0449825520ab495ca6b99087d077cc0b))
* stop requiring opt-in for the workflow and live APIs ([6e2e1f5](https://github.com/google/adk-kotlin/commit/6e2e1f57743f3b263a83e5d86d3c671f7e229667))
* support requireConfirmation in ReflectiveTools ([f44991b](https://github.com/google/adk-kotlin/commit/f44991ba71a6fb2346ffdcf90d373059c6c063f2))
* **telemetry:** mark failed spans with an ERROR status ([1059162](https://github.com/google/adk-kotlin/commit/1059162b74b30732f3f7217b9733f5b121430a5e))
* **telemetry:** trace each model call in a generate_content span ([d465344](https://github.com/google/adk-kotlin/commit/d465344480c5cded6151048b62a7ab5b9833d2bf))
* **tools:** add BuiltInCodeExecutionTool for Gemini's server-side code execution ([d1c5074](https://github.com/google/adk-kotlin/commit/d1c507404f73509ef5e014e23b8e10e53b08c3d8))
* **tools:** add BuiltInCodeExecutionTool for Gemini's server-side code execution ([4d6d38a](https://github.com/google/adk-kotlin/commit/4d6d38a14fc171cd6660ec131950f5537d1fd30c))
* **tools:** add BuiltInCodeExecutionTool for Gemini's server-side code execution ([c9959e9](https://github.com/google/adk-kotlin/commit/c9959e914a8f882d967f834c2b1594acea3f7613))
* **tools:** let NodeTool set its live behavior and response scheduling ([f68c056](https://github.com/google/adk-kotlin/commit/f68c056b8a8fb0e2204980f34b6aee45588f816a))
* typed workflow node outputs travel as JSON, with Context.setOutput ([8b21add](https://github.com/google/adk-kotlin/commit/8b21add4ed3e992254b1502ddb0d52c6695d9762))
* **types:** add Schema.additionalProperties ([5381372](https://github.com/google/adk-kotlin/commit/538137200eae4db55327cec1fada1efb2eec8920))
* **types:** add the Google Maps fields to GroundingMetadata ([dbdc27a](https://github.com/google/adk-kotlin/commit/dbdc27a60f4cf7559d0bd10124d04344a23c6f69))
* upgrade google-genai-kotlin to 2.4.0 ([4a24133](https://github.com/google/adk-kotlin/commit/4a24133e8ec08190c24a8b15bbc916e6015c9458))
* upgrade google-genai-kotlin to 2.5.0 ([f4d4de7](https://github.com/google/adk-kotlin/commit/f4d4de7d4f54df1f23de04dcf0ef68e0442e0c8d))
* **webserver:** add PATCH to update a session's state ([647e30f](https://github.com/google/adk-kotlin/commit/647e30f02242ee58187d1fc9c529e3ffa3262614))
* **webserver:** export traces over OTLP when OTEL_* endpoints are set ([db1a637](https://github.com/google/adk-kotlin/commit/db1a637c20ba3b39155cc169c47931f4d34cb100))
* **webserver:** let Java start the server without passing wait ([471b4dc](https://github.com/google/adk-kotlin/commit/471b4dc53081f58828e21f9170112e0ba3f4da62))
* **webserver:** serve artifact version metadata ([21dc93d](https://github.com/google/adk-kotlin/commit/21dc93d13cdec353b3fedb1dda645c2db526b583))
* **workflow:** add NodeTool to run a workflow node as an agent tool ([ebd8b0b](https://github.com/google/adk-kotlin/commit/ebd8b0b527d12687d6923746801117b0167dc518))
* **workflow:** check edges into and out of Java typed ports at build time ([3b8837a](https://github.com/google/adk-kotlin/commit/3b8837a1534b6582a7cf0da6ba9e0fe773e5494b))
* **workflow:** check workflow edges by assignability ([f5c25d9](https://github.com/google/adk-kotlin/commit/f5c25d957bf0463df5a4174fc0de804322287288))
* **workflow:** give NodeTool its own experimental opt-in ([8b9bfbe](https://github.com/google/adk-kotlin/commit/8b9bfbec907a0af9cac1ff6158ffe1cd32bffcc2))
* **workflow:** hand on the checked value of custom node, join, workflow and state schemas ([a13dd8d](https://github.com/google/adk-kotlin/commit/a13dd8d74ab50d586bd2aff22c960493d6026a92))
* **workflow:** Java interop for FunctionNode ([1955435](https://github.com/google/adk-kotlin/commit/19554358f3e963f3a49505327ad255464e8c1087))
* **workflow:** Java typed workflow ports follow the port coercion rules ([db1e3db](https://github.com/google/adk-kotlin/commit/db1e3db7a558e74a7842ec1e64145452dc53fe17))
* **workflow:** let a Java FunctionNode body run child nodes with InteropContextView.runNodeBlocking ([37c2eef](https://github.com/google/adk-kotlin/commit/37c2eefe36ccdf7961f3e7a4d2639d17f59264a4))
* **workflow:** let a Java FunctionNode body send events with InteropContextView.emit ([ac59fad](https://github.com/google/adk-kotlin/commit/ac59fada7c00a87945abc373602ea73f5fb50221))
* **workflow:** let a tool node's tool run workflow nodes ([b6a8fae](https://github.com/google/adk-kotlin/commit/b6a8faeadbce078b98b8b61f357b0410a33f3587))
* **workflow:** let Java FunctionNode builders require confirmation ([7d920c9](https://github.com/google/adk-kotlin/commit/7d920c987349401776f5fe239627e680aab715a3))
* **workflow:** let Java pass retry exception types as Class ([5b94e6f](https://github.com/google/adk-kotlin/commit/5b94e6f478fc90d0c4308edb3d361d233c8257bc))
* **workflow:** let Java read node timeouts and retry delay defaults in millis ([99b4450](https://github.com/google/adk-kotlin/commit/99b445095b1e7cda037ba201150c27f7f7421de8))
* **workflow:** let Java write new Edge(from, to) ([12cec28](https://github.com/google/adk-kotlin/commit/12cec28b334548f8b1ba6d70ec269664ae00ca29))
* **workflow:** let live tools run workflow nodes ([bb279d6](https://github.com/google/adk-kotlin/commit/bb279d63a44f53bcf2a9217b661f76c091f83a59))
* **workflow:** let LlmAgent nodes set a retry policy and timeout ([b05c82b](https://github.com/google/adk-kotlin/commit/b05c82b7f6f57af29b3eee8f97912d5e93420293))
* **workflow:** let RetryConfig match exceptions by class ([9948e13](https://github.com/google/adk-kotlin/commit/9948e13039254ad03004a68a77b24d61f32bf4b2))
* **workflow:** let tools run workflow nodes ([9fff925](https://github.com/google/adk-kotlin/commit/9fff9256fd671039d90d5471333c1e2c44562624))
* **workflow:** make a returned Content a function node's output and reject other output paths ([32a7482](https://github.com/google/adk-kotlin/commit/32a7482a98bf19292953e577f5118b88a3ce7cf7))
* **workflow:** name every node failure by its own class ([45ee185](https://github.com/google/adk-kotlin/commit/45ee1850d4449e857908118168a0f52756e72b6b))
* **workflow:** read message text on Java String ports ([b9ce132](https://github.com/google/adk-kotlin/commit/b9ce13285052e4dbdb2d6709b0c91100aa11c333))
* **workflow:** read numbers, booleans, chars and enums strictly in FunctionNode ports ([6f8f94b](https://github.com/google/adk-kotlin/commit/6f8f94ba43bba810184850ed96ab8e6b2b4904f4))
* **workflow:** read resume answers as JSON ([5c07112](https://github.com/google/adk-kotlin/commit/5c071121bc7d254d28ec4d229d197866b71a61d0))
* **workflow:** read typed node ports as JSON with quoted literals only ([9a03757](https://github.com/google/adk-kotlin/commit/9a037572587e08a11e76b610ef73bbfd407dbf46))
* **workflow:** run Java FunctionNode bodies on a dispatcher for blocking work ([9060bc5](https://github.com/google/adk-kotlin/commit/9060bc5bb199962353f2e4f306dd25fd0eca2fe2))
* **workflow:** trace workflows and nodes as invoke_workflow and invoke_node spans ([e82b358](https://github.com/google/adk-kotlin/commit/e82b358561be70f6ea6a7063d5b32e3278a2ab6d))


### Bug Fixes

* **a2a:** carry file names and media control fields over A2A ([c3c003f](https://github.com/google/adk-kotlin/commit/c3c003f28dbc0bb08bb4a95f833b128db3389c8d))
* **a2a:** give the merged and no-parts events their branch ([8ce1941](https://github.com/google/adk-kotlin/commit/8ce1941fbea16d56d37dacd17f3706b44edd1650))
* **a2a:** keep an update's error code when none of its parts convert ([1be5a84](https://github.com/google/adk-kotlin/commit/1be5a84897aeda4ba966f3f6e833e86acd7481cb))
* **a2a:** keep streamed chunks' metadata on the merged event ([c1a5662](https://github.com/google/adk-kotlin/commit/c1a5662c88199d9a9f6c293a744077d5705585e8))
* **a2a:** keep the context of a message reply ([1a25e31](https://github.com/google/adk-kotlin/commit/1a25e31c6ad5473ec0ff0e86c730fe83f1fd271d))
* **a2a:** let the app answer a remote task that asks for input ([10344ab](https://github.com/google/adk-kotlin/commit/10344ab3c7f902e671d237911d809036fc3c0cec))
* **a2a:** read a remote's error code as ADK Python does ([3a04be3](https://github.com/google/adk-kotlin/commit/3a04be31e0091206f013e985bd27717642498256))
* **a2a:** read ADK metadata where ADK Python writes it ([17b4c0b](https://github.com/google/adk-kotlin/commit/17b4c0b2277ff14c2108cd7170fb430e45621ec7))
* **a2a:** read usage and grounding sent as a protobuf Struct ([74e25c4](https://github.com/google/adk-kotlin/commit/74e25c4eb78e45ccdafe35eaa589bb0b67801a84))
* **a2a:** record a failed request to the remote agent ([5c69f45](https://github.com/google/adk-kotlin/commit/5c69f45320a73137241105f2a0f3393b3ef9c750))
* **a2a:** record task and context ids under ADK Python's keys ([ac0d2e7](https://github.com/google/adk-kotlin/commit/ac0d2e76caf30b8d42ec662d00ef2fa72cccd74d))
* **a2a:** record the A2A request and response as objects ([e07a121](https://github.com/google/adk-kotlin/commit/e07a121c3f318d801d45824620d670593c07375b))
* **a2a:** record the A2A response on merged streaming events ([d004360](https://github.com/google/adk-kotlin/commit/d004360cd32d1a3932e58e546d07d0692a33836c))
* **a2a:** resume a paused remote task on a plain-text reply ([cacfc7f](https://github.com/google/adk-kotlin/commit/cacfc7f7ecec66856cc1d8123d630c9612732add))
* **a2a:** send untyped data parts back as data parts with their metadata ([05e6155](https://github.com/google/adk-kotlin/commit/05e6155ce21ca7d7a1a3dd070518d0041fd29030))
* **a2a:** stop failing the run when a remote request fails ([4e07889](https://github.com/google/adk-kotlin/commit/4e0788965b0cbb8f64c2129af3a2fbbd0b993cb0))
* **a2a:** stop logging exception messages on A2A parse failures ([f0885fb](https://github.com/google/adk-kotlin/commit/f0885fbe42e760bd4ee21e238488efa15d30c6eb))
* **a2a:** treat a finished remote task's output as its final response ([781d183](https://github.com/google/adk-kotlin/commit/781d1838bf634221b657b8d5a2efbd93241f0aa8))
* accept null optional fields in set_model_response arguments ([619ae29](https://github.com/google/adk-kotlin/commit/619ae296afba924d6944560f80c8e866a69387ff))
* accept whole-number doubles for integer schema fields ([5a5819e](https://github.com/google/adk-kotlin/commit/5a5819e41b936564a69cc9346425933168f86ce2))
* **agents:** keep a single-turn agent tool's turn while its caller talks ([608cd68](https://github.com/google/adk-kotlin/commit/608cd68d0244242cd387d4fe336dbd2d3cdb177b))
* **agents:** make ParallelAgent sub-agents see their own earlier events ([e83085d](https://github.com/google/adk-kotlin/commit/e83085deeea10117c58bd298a1ff3b5ab757c094))
* align JSON depth cap and live wire alias precedence with kotlinx.serialization 1.13 ([ccb9f96](https://github.com/google/adk-kotlin/commit/ccb9f96cacb788400aa4bca8d159ff76696e1154))
* assemble streamed function call arguments with array indices ([b430dcb](https://github.com/google/adk-kotlin/commit/b430dcba22f26c59d3db8e65ba19be15dc30724c))
* **auth:** give typed credentials in free-form values a JSON form ([3d20a31](https://github.com/google/adk-kotlin/commit/3d20a31e77b8a8aa2004a6efc211d81527fe9068))
* **auth:** leave credential secrets out of serialized output ([d6493be](https://github.com/google/adk-kotlin/commit/d6493bedbe69b1a045e901a430111eb92766e06b))
* **auth:** leave secrets of sign-in responses sent over HTTP out of output ([cef955b](https://github.com/google/adk-kotlin/commit/cef955b0c39d642042f1b195f44ff0b8efa32076))
* **auth:** leave sign-in secrets out of serialized events ([9c55ab5](https://github.com/google/adk-kotlin/commit/9c55ab50699aca287f5a9be14fdf3335088325bf))
* **auth:** write the API key scheme location as "in" ([71a4542](https://github.com/google/adk-kotlin/commit/71a4542a4efac786bee084b94a46ccecdbe60a8d))
* **bigquery:** isolate per-run traces and harden error callbacks ([0ff51e3](https://github.com/google/adk-kotlin/commit/0ff51e3c3938d6bcee7f2e8a5a0fbfe355512202))
* **bigquery:** skip disabled client setup and harden schema, shutdown, and tool errors ([58a0c90](https://github.com/google/adk-kotlin/commit/58a0c902d44a961c1fadde1775c5df12f6a282a7))
* bump google-genai-kotlin to 1.7.0 ([69f6096](https://github.com/google/adk-kotlin/commit/69f6096ed40f6625c8ed913209baf5bd6436f8b4))
* bump LiteRT-LM to 0.16.1 and support 0.15 through 0.18.1 ([60c4527](https://github.com/google/adk-kotlin/commit/60c4527fd6124e4a91f5e1ddd453b4e1c89ff6b1))
* carry code execution parts through A2A and agent history ([544489e](https://github.com/google/adk-kotlin/commit/544489ec10295cca4f52dd01e0aa56fd61edceae))
* carry thought flags and thought signatures over A2A ([2809a83](https://github.com/google/adk-kotlin/commit/2809a837752644f3720eaa759d2cb5144ba1a84e))
* contain skill names to the skills directory ([d0fc0ad](https://github.com/google/adk-kotlin/commit/d0fc0adcaa830acf0f7586629286e47a16ec7a46))
* convert tool call and response parts to and from A2A ([8f242e2](https://github.com/google/adk-kotlin/commit/8f242e27a4e503d276b530334c69873a45779974))
* copy the maps passed to EventActions.Builder ([2d377c1](https://github.com/google/adk-kotlin/commit/2d377c10f24dd03b82dd64adf4b68864b12de2e5))
* **core:** cap JSON nesting at 1,000 levels ([9c960db](https://github.com/google/adk-kotlin/commit/9c960db7d7a6ed6266dbe44c1033244e78948c61))
* **core:** keep nested artifacts separate in FileArtifactService ([a14aef8](https://github.com/google/adk-kotlin/commit/a14aef8dd589e0c5330f0bde32998d239c186564))
* **core:** record saveArtifact's returned version during rewind ([c01f77f](https://github.com/google/adk-kotlin/commit/c01f77f5480247e5568a71e94ebc57d64668781f))
* **core:** report value types instead of raw values in SchemaUtils errors ([6b61b9e](https://github.com/google/adk-kotlin/commit/6b61b9eae84110bdc096e9cea637e7feae0f877e))
* **core:** resume confirmed calls to toolset tools ([da37cff](https://github.com/google/adk-kotlin/commit/da37cfff94dd34b5605ddf064f354f5e34ac7162))
* **core:** support rewind tombstones across artifact services ([86e31b9](https://github.com/google/adk-kotlin/commit/86e31b990cdec68fbad88ae2450bbc11037ded23))
* **core:** throw on non-404 GCS failures in GcsArtifactService.loadArtifact ([ecdd16c](https://github.com/google/adk-kotlin/commit/ecdd16ce5aedd46d6a08bef0a03713b1844a73f8))
* declare set_model_response parameters as an object ([d442ce1](https://github.com/google/adk-kotlin/commit/d442ce11932fcfa5722e7fb3f60f64dfbc24190e))
* deliver the streamed Gemini chunk sent just before an error ([c823a8a](https://github.com/google/adk-kotlin/commit/c823a8a03199a3d4ed4c20f349693246deb8a948))
* downgrade kotlinx-coroutines to 1.10.2 and Ktor to 3.4.3 ([db97db5](https://github.com/google/adk-kotlin/commit/db97db5e3992ed531f3fa41b0be8ef4880191ca7))
* drop a delegating node's own output, as adk-python does ([445f3a1](https://github.com/google/adk-kotlin/commit/445f3a1f8537ceacc9a37d24ab0c547cba49f8df))
* drop unanswered function calls from the model's history ([07137dc](https://github.com/google/adk-kotlin/commit/07137dca61f1da927ec0f64b27a26120591a42e8))
* end the run when a blocking remote call returns ([47be658](https://github.com/google/adk-kotlin/commit/47be658ea3f27cf30eaacd2830e3191c3209d411))
* extend tracking headers on Vertex AI OpenAI-compatible and Claude calls ([7e60b20](https://github.com/google/adk-kotlin/commit/7e60b2019987bc011b5a335fff12343bcdd75731))
* fail a Flow tool call outside a live run ([7d7f458](https://github.com/google/adk-kotlin/commit/7d7f458893ab9b4e6bea035a6a89b0ce798e1058))
* fail Chat Completions streams cut mid-body ([2924f6f](https://github.com/google/adk-kotlin/commit/2924f6fbce88db1d12259086dcda46098554d28e))
* fail unknown-tool runs past ReflectAndRetryToolPlugin limits ([3ef6dd5](https://github.com/google/adk-kotlin/commit/3ef6dd5b9b94a048d2e1ce7dbed7205a18e1648b))
* **firebase:** send the response schema and penalties to Firebase ([2c7ec9d](https://github.com/google/adk-kotlin/commit/2c7ec9dcfc91e43aed933f0a4c62460cb8eced39))
* fix replay branches and delegated outputs on resume ([5f697a6](https://github.com/google/adk-kotlin/commit/5f697a631d3cab4105f4629692c3e9d329be56b0))
* forward every state change of an agent tool's child agent ([abec5bf](https://github.com/google/adk-kotlin/commit/abec5bfd552aeed12e70d3f4b054987c59c054f9))
* hold the retry limit when another callback answers the error ([d89b915](https://github.com/google/adk-kotlin/commit/d89b915eca0d8d771d36bfe32a0981daa3504768))
* **interop:** let Java publisher agents and nodes see state set by their earlier events ([e8933d0](https://github.com/google/adk-kotlin/commit/e8933d00e702ece01d35b9923ecc5e76a1da63cf))
* keep a function response out of a paused task's scope ([60bedcd](https://github.com/google/adk-kotlin/commit/60bedcdada080ef1413bbd388d0e1e708891a975))
* keep credentials out of requests to remote agents ([cab085a](https://github.com/google/adk-kotlin/commit/cab085a08d54c80a8af7b469641e2ee464138889))
* keep model output out of LlmAgent's outputSchema mismatch log ([bd056b2](https://github.com/google/adk-kotlin/commit/bd056b2a7d4d4c05a14735688a9bf8c477b6d96c))
* keep temp: state for the rest of an invocation in workflows ([a995844](https://github.com/google/adk-kotlin/commit/a99584486f4db51f0715dae18d6a89f05701da47))
* keep the caller's context in background coroutines ([27868ff](https://github.com/google/adk-kotlin/commit/27868ff8b6bd907e7ece8240f37d7b2e703b1e8e))
* keep whitespace-only text in the LLM context ([299ed66](https://github.com/google/adk-kotlin/commit/299ed66f0ba46910f4ea582b400180dd66079f1b))
* leave part metadata out of Vertex AI requests ([07689c6](https://github.com/google/adk-kotlin/commit/07689c6ab9353788c2bcc0eda1a3c64183142cd6))
* let set_model_response retry a value outside its enum ([722849c](https://github.com/google/adk-kotlin/commit/722849c77af9056e3da45f35a2effc51cb50ba28))
* **live:** adapt live sessions to Gemini 3.0+ Live models ([205a7b6](https://github.com/google/adk-kotlin/commit/205a7b638c08d413ecff85e540beb7ba3c6fbd95))
* **live:** answer a live tool call that throws with an error ([0e3f362](https://github.com/google/adk-kotlin/commit/0e3f36253fc592875e7478aa2609c9389468fab7))
* **live:** apply GlobalInstructionPlugin to live connections ([2947364](https://github.com/google/adk-kotlin/commit/29473645877b9bbe277c9c12b2b226b3db1ac1dc))
* **live:** default GeminiTts to one prebuilt voice ([8fbcda0](https://github.com/google/adk-kotlin/commit/8fbcda09754ddee68c027f714cb2a1130acd471c))
* **live:** deliver buffered tool events when the connection closes cleanly ([ed72946](https://github.com/google/adk-kotlin/commit/ed72946db797ee49de724bbcfec7dc98a4acc13b))
* **live:** drop thought signatures from a live session's opening history ([fcaeda7](https://github.com/google/adk-kotlin/commit/fcaeda7b43dea204f501e150d6362596856bc0d2))
* **live:** end a dropped GeminiStt utterance with an empty final transcript ([c0cab5b](https://github.com/google/adk-kotlin/commit/c0cab5b462995dac1d9fae5c49e7860ba22d7f1b))
* **live:** finish the model's turn before reconnecting on a go-away ([f24169f](https://github.com/google/adk-kotlin/commit/f24169f6928e8a418d3dcb0c2e0833d852c41a03))
* **live:** handle background tool pauses and task_completed ([331a9bc](https://github.com/google/adk-kotlin/commit/331a9bcb7b70ce1377df3b035ca9ec3bf2274dea))
* **live:** keep a live node's tool calls and answers when its round ends early ([ab49a2f](https://github.com/google/adk-kotlin/commit/ab49a2fa9092b48977bcd16c2ab56b2d1d6e27aa))
* **live:** keep a task node's output after a long-running call ([20dca1e](https://github.com/google/adk-kotlin/commit/20dca1e2f1389ff23fbeeb2dddc7c247df9cd1be))
* **live:** keep finished tool answers when a run fails or pauses ([0b3ed8c](https://github.com/google/adk-kotlin/commit/0b3ed8c7b059b8e83d6c6f40d84145fe2a20807d))
* **live:** keep the last resumption handle when an update has none ([0fac8c4](https://github.com/google/adk-kotlin/commit/0fac8c45f20b115eb422c43448da0feb349f21a3))
* **live:** keep unfinished CascadeLive speech out of history before a tool call ([8b6dffa](https://github.com/google/adk-kotlin/commit/8b6dffad1d7423cc6c379d41e7649f632583e500))
* **live:** let a CascadeLive reply finish before a background transfer ([fa7f1c7](https://github.com/google/adk-kotlin/commit/fa7f1c742920af410d03bc531a42d2397119c655))
* **live:** let one live connection read a LiveRequestQueue at a time ([63b4d8d](https://github.com/google/adk-kotlin/commit/63b4d8d7b68c3000878dd3d40e1315aa2c2af97f))
* **live:** let the first of two transfers in one response win ([dbc374f](https://github.com/google/adk-kotlin/commit/dbc374f134e45377dd50c4b927008b1d616e84d6))
* **live:** mark Gemini 3.0+ Live input transcriptions finished on arrival ([a794ff9](https://github.com/google/adk-kotlin/commit/a794ff93b89cd75340af46c0096406bba370008d))
* **live:** pause the run when a streaming tool pauses its node ([53ada95](https://github.com/google/adk-kotlin/commit/53ada95a5c65e1934941eb470a82ea7fd3e13b94))
* **live:** re-send unconsumed client input on transparent session resumption ([5222ef9](https://github.com/google/adk-kotlin/commit/5222ef920cf9c9a4e722e8f2b09d9ec46d4bb845))
* **live:** reconnect after a live socket is lost without a close frame ([53f577d](https://github.com/google/adk-kotlin/commit/53f577d93315943d9b2b46b250d135625a721212))
* **live:** restart the reconnect attempt count when a connection opens ([0f002bf](https://github.com/google/adk-kotlin/commit/0f002bfcb57698ebb45806f4d460a13b881f90b3))
* **live:** run before-model callbacks on speech before after-model callbacks can transfer ([ec8c9a1](https://github.com/google/adk-kotlin/commit/ec8c9a13eeaf3ba2c829d874ba7dbed22c80ac6e))
* **live:** run ordinary tools in the background in live chat nodes ([3483102](https://github.com/google/adk-kotlin/commit/3483102760b30cca7e8aba6a52df15a04b4a2235))
* **live:** save a turn's recordings before its turn-end event ([4700f92](https://github.com/google/adk-kotlin/commit/4700f9240ccbfb6ad2f630fba61ab7140bebb383))
* **live:** save model audio that arrives with an interruption ([18a48d6](https://github.com/google/adk-kotlin/commit/18a48d69e0fb9fe43d42a34fab919be206a634cf))
* **live:** screen the user's speech before any tool call runs ([b55f16d](https://github.com/google/adk-kotlin/commit/b55f16d7b8167c77d804b36150908bd43c321d2c))
* **live:** skip 5 s handover write wait on ended connections ([93bad11](https://github.com/google/adk-kotlin/commit/93bad11cd090d4167a8fdbf8b65bb162fd1d2215))
* **live:** start no CascadeLive reasoning turn for a handover's tool answer ([eaae490](https://github.com/google/adk-kotlin/commit/eaae4904beab13f68d5f9631e9c2433572ea9478))
* **live:** start no stream answered alongside a handover ([d595404](https://github.com/google/adk-kotlin/commit/d595404fc5928428e15fdec3b8155e0c07b73f99))
* **live:** stop defaulting transparent session resumption on Vertex AI reconnects ([352bf96](https://github.com/google/adk-kotlin/commit/352bf96b1fc10af54afafbd1fb15db66212646cf))
* **live:** stop offering set_model_response in live runs ([96e11dd](https://github.com/google/adk-kotlin/commit/96e11dda03cf91de4c0f94efe75cf43787c59030))
* **live:** store a queued typed turn when the run stops right after an answer ([45899af](https://github.com/google/adk-kotlin/commit/45899af5b9763703a543c76f2b96edb159cc1f1b))
* **live:** store an agent's speech before each tool call, so a handover keeps it ([b29fe0a](https://github.com/google/adk-kotlin/commit/b29fe0a9c58391834240bde24fda7ad97fb94424))
* **live:** store each answer before the next queued input ([f3bd87c](https://github.com/google/adk-kotlin/commit/f3bd87c540f9abbaca8b6bff955c842c7af183c3))
* **live:** treat Gemini names without a version number as current models ([87bee18](https://github.com/google/adk-kotlin/commit/87bee18345ebf0400fa50abf6be84be8dc0c328c))
* **live:** wait for a delegating step's own tool answers in chat nodes ([76b514d](https://github.com/google/adk-kotlin/commit/76b514dad56d02337e56dd3c6d21370f42b1084d))
* **live:** warn once per unsupported blob type in saveLiveBlob ([af6ce90](https://github.com/google/adk-kotlin/commit/af6ce9044b8b492004463f813e967338916cb00a))
* **live:** word streaming-tool warnings as in ADK Python ([c0a1e05](https://github.com/google/adk-kotlin/commit/c0a1e05de788de62ee1bf895f92cf54816e5f4a6))
* load artifacts from all parallel tool responses ([61b471d](https://github.com/google/adk-kotlin/commit/61b471d5429fa44c85c7a36a858e4c216b79b428))
* make the experimental Workflow.runAsync internal so workflows run only through a Runner ([d9dfe23](https://github.com/google/adk-kotlin/commit/d9dfe230822cd6cc5aa5fd93ad8979c349735bce))
* mark a string enum with format=enum so Gemini Live enforces it ([bb80b83](https://github.com/google/adk-kotlin/commit/bb80b83909b229993a3d7deba51dc6f871895255))
* **mcp:** omit header values from connection parameter toString output ([06fd56d](https://github.com/google/adk-kotlin/commit/06fd56dfd7082fa1bb8a9cd7a3829135bcdbbac2))
* **memory:** return the ten best visible keyword matches ([851fa80](https://github.com/google/adk-kotlin/commit/851fa8001b1346d9e9e36c99804ecc5f80a75652))
* **models:** drop part metadata from Vertex AI system instructions ([0d15cb7](https://github.com/google/adk-kotlin/commit/0d15cb72b9e739711331c498dd96b0092f89f0fd))
* **models:** keep a streamed function call where it started ([b66924f](https://github.com/google/adk-kotlin/commit/b66924f2d21b578e75b3fd04a7a0a4547a1a8fc6))
* **models:** keep one ID per streamed function call and stop merging calls ([985cbdf](https://github.com/google/adk-kotlin/commit/985cbdfb7977f4da8b86b2e3448a24067b27be1c))
* **models:** request v1beta for Gemini API clients using the default SDK version ([d9cf34b](https://github.com/google/adk-kotlin/commit/d9cf34b3aa182d252ddc5c5854c08ec5203a76fc))
* **models:** run a function call that repeats a model ID once ([78fdc7e](https://github.com/google/adk-kotlin/commit/78fdc7e167b487a8c0323abdf94dd5551c5d6c30))
* **models:** wire a per-request v1beta into Gemini for clients on the SDK default version ([39691b9](https://github.com/google/adk-kotlin/commit/39691b9236579213e9da2b649dd5ec33703e2f50))
* never retry a WorkflowConfigurationException ([7b80a90](https://github.com/google/adk-kotlin/commit/7b80a90d7b58a3f35d6dae60a14471c9ea53e688))
* omit caller values from artifact and Vertex AI session errors ([a1eff64](https://github.com/google/adk-kotlin/commit/a1eff643a8ad896b4544ce4d9cf4c4292be0a9b6))
* pair reused tool call IDs by occurrence during compaction and history rewrite ([553dd47](https://github.com/google/adk-kotlin/commit/553dd4740e34df8a67ec3b56b83a50c8f6781d1e))
* pass an explicit cause to SendChannel.close for coroutines before 1.11 ([39856c3](https://github.com/google/adk-kotlin/commit/39856c34e47b607134ed7943c407c992f53b8576))
* **plugins:** leave private keys out of DebugLoggingPlugin output ([8274fd5](https://github.com/google/adk-kotlin/commit/8274fd5ba1121bde41f971dedc457db6d682c21b))
* **processor:** handle nested collections and warn on deep Parts ([55584f5](https://github.com/google/adk-kotlin/commit/55584f5054ff0790382b50f1f156acb46d9a92df))
* **processor:** honor @Tool and @Param arguments under an import alias or typealias ([f6b0092](https://github.com/google/adk-kotlin/commit/f6b00920964437a073e32eabc0d68640e87a0b28))
* **processor:** name every missing @Tool argument, worded as in ADK Python ([9c55bcf](https://github.com/google/adk-kotlin/commit/9c55bcf368e8085b62c6e94ed76913198ae70857))
* propagate non-404 GCS listing errors ([7ef30ff](https://github.com/google/adk-kotlin/commit/7ef30ff8d841d801145db5e85002504bc533ef6c))
* reject agent names that can't be node names when they run as nodes ([3020978](https://github.com/google/adk-kotlin/commit/3020978ad14ecbc8198db337a78a17e8978e84a2))
* reject reserved artifact names in FileArtifactService ([2bd0480](https://github.com/google/adk-kotlin/commit/2bd04807c64549190ba2d416d6b2ef056682164a))
* reject routing-map entries started after the routing map is built ([c6b8393](https://github.com/google/adk-kotlin/commit/c6b8393da722a840ce0f7109953c43872760052a))
* relay only the parts ADK Python relays from other agents' events ([ab2d83c](https://github.com/google/adk-kotlin/commit/ab2d83c767ca8225d581dd03e376b940d5244724))
* rerun a resumed workflow agent only for a reply meant for it ([925d87f](https://github.com/google/adk-kotlin/commit/925d87f6a60b858c4429d70019d45ad335acef3e))
* restrict transfer_to_agent to sub-agents, parent, and peers ([70b9409](https://github.com/google/adk-kotlin/commit/70b9409cb132ea09b2b66f6f587ee4133855accf))
* resume paused peer and parent transfer targets ([9284fea](https://github.com/google/adk-kotlin/commit/9284fea89ad9dc35c70f0c282b1395eebf88e8af))
* return set_model_response validation errors to the model ([a0dde7f](https://github.com/google/adk-kotlin/commit/a0dde7f7f74bc16153c7cd3886145a252e623a83))
* run afterRun when the caller stops collecting early ([1fdb56a](https://github.com/google/adk-kotlin/commit/1fdb56a6b27c95831f1f6e02e18e7542724e2c36))
* run agents off the Ktor call thread ([ad1961d](https://github.com/google/adk-kotlin/commit/ad1961d37a067f348231035d927ac1d908e032b8))
* run error callbacks when a tool or run times out ([c232980](https://github.com/google/adk-kotlin/commit/c2329806fb37cbfeac40e30f3fe402c218add6be))
* run Vertex AI session and memory services on Ktor's OkHttp engine ([9897bab](https://github.com/google/adk-kotlin/commit/9897bab39f0840a97fd1561b1a9fc6c5b78f5dba))
* **runners:** close the tools of parallel workflow nodes ([8a38eb4](https://github.com/google/adk-kotlin/commit/8a38eb421c09c3207f6a3b3a057b479a2508f715))
* **runners:** make every message a user turn and keep user content on resume ([970e62d](https://github.com/google/adk-kotlin/commit/970e62d2f209c14e80f03525a9ec3257deca43f5))
* send Claude only the current turn's thinking blocks ([9e83a53](https://github.com/google/adk-kotlin/commit/9e83a533d69c69eb36eeabf3c912b6693d167e7d))
* send one ADK tag and one Kotlin tag on every Gemini request ([a9011cb](https://github.com/google/adk-kotlin/commit/a9011cb3900a25594bafca5fca5d853690859b0d))
* serialize longRunningToolIds as a sorted list ([7fd87c8](https://github.com/google/adk-kotlin/commit/7fd87c8fc0e55d123cd13bf35302017255d988fe))
* **sessions:** complete buffered writes in order when BufferedSessionService stops ([68ce04d](https://github.com/google/adk-kotlin/commit/68ce04dac10281cf582416d7f1bf2d1af08bac47))
* **sessions:** reject negative numRecentEvents in GetSessionConfig ([d1525d7](https://github.com/google/adk-kotlin/commit/d1525d7331611a9bc5c497a948f30992189fb304))
* skip agent after-tool callbacks when a plugin replaces the result ([4b97cd0](https://github.com/google/adk-kotlin/commit/4b97cd0941e07afbe7df24d39b0ec26b980b5f10))
* skip compaction when the summary is unusable ([26974ad](https://github.com/google/adk-kotlin/commit/26974adc69f37d94b97f3e6b04e152a6f02d2c20))
* **spring-ai:** report cached prompt tokens in usage metadata ([7b5abf0](https://github.com/google/adk-kotlin/commit/7b5abf0eed8bb892de05e0e678a7c41bbbec4488))
* strip a code fence around structured model output ([655fcc7](https://github.com/google/adk-kotlin/commit/655fcc753b216bd7d4ee8a0d0c2a8088335084a9))
* **telemetry:** keep a shell agent's sub-agents under its span ([80e6dd4](https://github.com/google/adk-kotlin/commit/80e6dd44fa8c25535d60dd0a95276297e7b426bf))
* **telemetry:** keep model calls after a tool under their agent span ([8a49f71](https://github.com/google/adk-kotlin/commit/8a49f710c0541342ba4bc7c3cbb7eb15732ef67b))
* **telemetry:** keep the caller's span current while it collects events ([c126c78](https://github.com/google/adk-kotlin/commit/c126c78f00e926e6a771cb6ecc6292d0eb4eb5c3))
* **telemetry:** leave thought signatures and inline media out of model-call traces ([2ee7361](https://github.com/google/adk-kotlin/commit/2ee73610ace6dcc3d72e54ea34b61220ae8b1096))
* **telemetry:** mark a tool's reported failure on its execute_tool span ([94038f9](https://github.com/google/adk-kotlin/commit/94038f9805227223d5ed1ddf5c6ba89bda452b91))
* **telemetry:** match Python's schema v1 span attributes ([53e4d85](https://github.com/google/adk-kotlin/commit/53e4d85f12c06ac3e7850a007fa5fee127edb874))
* **telemetry:** open a workflow root's invoke_workflow span around the whole turn ([6aea6b2](https://github.com/google/adk-kotlin/commit/6aea6b2ab11dfbc649b29b3f288ef7837e8adfff))
* **telemetry:** record a recovered model failure only on generate_content ([534a78a](https://github.com/google/adk-kotlin/commit/534a78ace96b05efc481fdb3cdc89ca661b3f0cf))
* **telemetry:** record span exception details only when captureMessageContent is on ([5f30c44](https://github.com/google/adk-kotlin/commit/5f30c44cfcd51d260a4ca8aa1bba836542c27e0c))
* **telemetry:** record top_p as configured ([f86c4f1](https://github.com/google/adk-kotlin/commit/f86c4f168425c898e1cf983e145f85e4d19baa17))
* **telemetry:** run callbacks inside the span they observe ([e199792](https://github.com/google/adk-kotlin/commit/e1997927a131eb121d80829d4e7e31231b0be2e0))
* **tools:** return a failed wrapped agent's error message from AgentTool ([f641e0b](https://github.com/google/adk-kotlin/commit/f641e0b6730b28bbc126571e69ebe8c301038b0c))
* use set_model_response on the Gemini API and for Vertex AI models that fail in JSON mode ([3ecdde3](https://github.com/google/adk-kotlin/commit/3ecdde370929240d2571b3182aaa5ec2455f8672))
* **webserver:** accept null stateDelta values on /run and /run_sse ([5e7ac49](https://github.com/google/adk-kotlin/commit/5e7ac49f8bbc22af7df954afe0673d4f53b30ab9))
* **webserver:** answer 404 for runs on a session that does not exist ([462ed14](https://github.com/google/adk-kotlin/commit/462ed1443a783020e80bea24285fb3232e515d83))
* **webserver:** defer /run_sse headers until first event ([1b831e1](https://github.com/google/adk-kotlin/commit/1b831e1e4ad7b4b553dd010bde3a9b6d188eaa32))
* **webserver:** keep caller state out of app- and user-scoped state ([756f364](https://github.com/google/adk-kotlin/commit/756f36438012266ea5f98e6b8dd0570f218ce0d1))
* **webserver:** reject remote peers, rebound hosts, and untrusted origins ([b580447](https://github.com/google/adk-kotlin/commit/b58044779e27c9c34854eda4a6a4e04099f2a0ec))
* **webserver:** serve artifact versions by path ([dd48efa](https://github.com/google/adk-kotlin/commit/dd48efa534a3d2e6a032eb322b94f3e2485d7a31))
* **webserver:** show runs without a model call in the session trace view ([968852e](https://github.com/google/adk-kotlin/commit/968852ec12b3ccc426e72a10ad5a3319124f3739))
* **webserver:** stop /run and /run_sse from recreating a deleted session ([136b4f4](https://github.com/google/adk-kotlin/commit/136b4f43be7b73a7222408137efcc8da560d5121))
* **webserver:** stop /run_live from recreating a deleted session ([43a6b88](https://github.com/google/adk-kotlin/commit/43a6b8818a72a16c7fb4c77c413db80fb1d1b19b))
* **workflow:** check a tool node's state writes when the tool writes them ([4c015c4](https://github.com/google/adk-kotlin/commit/4c015c4b35f6be02ddf1723ea4d88488529ecbce))
* **workflow:** fail a helper thread's InteropContextView.emit after its Java body returned ([e433b73](https://github.com/google/adk-kotlin/commit/e433b7369f24be069fd53f5377df39cf495de845))
* **workflow:** give a tool node's rerun tool its resume inputs ([649a705](https://github.com/google/adk-kotlin/commit/649a7059ce1f473c698086f2aba793b267997432))
* **workflow:** keep a helper thread's runNodeBlocking child in the node's trace ([6a4a41b](https://github.com/google/adk-kotlin/commit/6a4a41b597c45365f102840301c9c9a9eeb1d5d5))
* **workflow:** keep a node waiting on an interrupt it raises again ([4658fb6](https://github.com/google/adk-kotlin/commit/4658fb6918558055d7dd621939638b5073f71eaa))
* **workflow:** keep a node's message output a message after a resume ([d27dd7f](https://github.com/google/adk-kotlin/commit/d27dd7f6eec11d1bfe4e8bc0be10c668d0ea13ff))
* **workflow:** keep a tool-run node's turn while a live root agent talks ([6089719](https://github.com/google/adk-kotlin/commit/6089719827b68a293c839cb26d1ad464a70acd33))
* **workflow:** keep an LlmAgent node's history after an earlier node's interrupt ([c0ae040](https://github.com/google/adk-kotlin/commit/c0ae0401be69b7eab52a2f2d0b0f3a8bdab0d582))
* **workflow:** let a task agent retry finish_task with a value outside its enum ([3e2a225](https://github.com/google/adk-kotlin/commit/3e2a225e6e109535c4fafee9879390e3379a69a4))
* **workflow:** list no associated events on a failed node attempt ([f051336](https://github.com/google/adk-kotlin/commit/f0513369da2099f4d66e77dd1ae88adb615481c0))
* **workflow:** make raiseOnWait check the agent a handoff ends with ([55e3024](https://github.com/google/adk-kotlin/commit/55e3024db738aaa6bfc3595262e4693eb5117719))
* **workflow:** pass a workflow step's skipSummarization to the caller ([5bd33bc](https://github.com/google/adk-kotlin/commit/5bd33bcdbfdde7042396d97d0aed2156e13aaeb9))
* **workflow:** pause a tool node when its tool asks for confirmation ([5210ea0](https://github.com/google/adk-kotlin/commit/5210ea0d289a34c006bff699d5ecd977cc8b9723))
* **workflow:** read an enum port's name with or without JSON quotes ([b4f7f62](https://github.com/google/adk-kotlin/commit/b4f7f62f95394b429a3a2c590ed2991a289d0c03))
* **workflow:** read Java enums and booleans written as numbers ([0cdde71](https://github.com/google/adk-kotlin/commit/0cdde7133dd562f4624d412335f5db96a395d739))
* **workflow:** reimplement adk-python's replay sequence barrier ([7859a63](https://github.com/google/adk-kotlin/commit/7859a6307768896e27f7f25aa8b674397db14a0c))
* **workflow:** reject INTEGER outputs connected to NUMBER inputs ([f69ee6c](https://github.com/google/adk-kotlin/commit/f69ee6c92696560bdca3243d5aaafd873e5ced5e))
* **workflow:** report every input decode failure as a validation error ([da251da](https://github.com/google/adk-kotlin/commit/da251da9c0c0b958bdd171940ec9a839e1ff533e))
* **workflow:** skip the state schema for keys with a colon ([421718c](https://github.com/google/adk-kotlin/commit/421718cf0849e00880654d6bda16d2d4544c387d))
* **workflow:** store checked state values as a stored session reads them back ([e56acb9](https://github.com/google/adk-kotlin/commit/e56acb9c69b8614efbffbff36c2a93f336e6f966))
* **workflow:** tell the model that finish_task cancels background tool calls ([3635eb3](https://github.com/google/adk-kotlin/commit/3635eb3fa583a327f4282b0b41206704c09f6e39))
* wrap non-object output schemas for set_model_response ([2cd2ef9](https://github.com/google/adk-kotlin/commit/2cd2ef91675ede157a90beb08146229f2bca8463))


### Performance Improvements

* **models:** join streamed string arguments once ([0c6a6ee](https://github.com/google/adk-kotlin/commit/0c6a6eee9e7fb3187336f3232662acc14b4d2318))


### Reverts

* Revert MCP SDK version update from 2.1.0 back to 2.0.0 ([f6b9c61](https://github.com/google/adk-kotlin/commit/f6b9c61dbeea9114990e93370e83b355df7a098d))


### Documentation

* add a Spring Boot WebFlux order-support service in Kotlin ([158d70b](https://github.com/google/adk-kotlin/commit/158d70b13d04069d72817389ff39af9447134161))
* **examples:** add a BufferedSessionService example ([1e4c074](https://github.com/google/adk-kotlin/commit/1e4c074570eda01a18781c2d30e646468a328a50))
* **examples:** add a classifier node workflow sample ([8fbbaf9](https://github.com/google/adk-kotlin/commit/8fbbaf96ec4d42fa550bd167d54a0b32600be63d))
* **examples:** add a live multi-agent example and its Java port ([9feda93](https://github.com/google/adk-kotlin/commit/9feda934f4b6b7ea4fe7e1a8f0bf1fdae10fed93))
* **examples:** add a live non-blocking tool example and its Java port ([04c0b92](https://github.com/google/adk-kotlin/commit/04c0b92cc88ab4cd951406d67ef27b9064feaff6))
* **examples:** add a live parallel tools example and its Java port ([5f45eb3](https://github.com/google/adk-kotlin/commit/5f45eb3a2ce3ed801a3bad0c2de41f62025dc428))
* **examples:** add a live single-agent example and its Java port ([9339a84](https://github.com/google/adk-kotlin/commit/9339a8404fdd0b37ba678cf20e6c39b3bb326cc4))
* **examples:** add a live streaming tool events example and its Java port ([07e173f](https://github.com/google/adk-kotlin/commit/07e173fef72cd4e3ab4fa731b4f0dcf91206339e))
* **examples:** add a live streaming tools example and its Java port ([f038e9f](https://github.com/google/adk-kotlin/commit/f038e9f4aab7b19d5f6830faa1d3b5e435808128))
* **examples:** add a live tool callbacks example and its Java port ([8ea86e6](https://github.com/google/adk-kotlin/commit/8ea86e6e834118b748af1084027fa41ab76a21a7))
* **examples:** add a live workflow example and its Java port ([34b64da](https://github.com/google/adk-kotlin/commit/34b64dabe471a09a983a380f7a3d86bc4fa8c11c))
* **examples:** add a voice demo in Kotlin and Java ([f7386a6](https://github.com/google/adk-kotlin/commit/f7386a6aa5c6f75a85b8db83edeed684f878014e))
* **examples:** add an example for the read cache of BufferedSessionService ([34d90e3](https://github.com/google/adk-kotlin/commit/34d90e3aee88ce05bf18f96552fbd76934597633))
* **examples:** add android-on-device and live-workflow-java-interop demos ([f7450cd](https://github.com/google/adk-kotlin/commit/f7450cdb5a69b4646a2f42f02efa7528afd668e1))
* **examples:** add the PCM format and a bounded device open in Kotlin and Java ([e665796](https://github.com/google/adk-kotlin/commit/e66579634f6a12630e1ac1e31ef6953aff4f5a01))
* **examples:** align the Java workflow twins with their Kotlin examples ([d4c9be3](https://github.com/google/adk-kotlin/commit/d4c9be351d12af9a3d600a69300a27b3220d38e7))
* **examples:** call device tools from the ML Kit chat example ([1d953a5](https://github.com/google/adk-kotlin/commit/1d953a55bd5d18e65c4f3b331228fb9aaa2d4ba9))
* **examples:** capture microphone audio in Kotlin and Java ([6b2fba3](https://github.com/google/adk-kotlin/commit/6b2fba34f54394683804b890a770461b0d1cdb15))
* **examples:** fix workflow example behavior and comments ([f1433c6](https://github.com/google/adk-kotlin/commit/f1433c6fd76046b8679b01e45c0bc29b74913b33))
* **examples:** fix workflow example comments ([7bc125d](https://github.com/google/adk-kotlin/commit/7bc125dee60bc43ea8eb27c25c1c7a07c1a099b4))
* **examples:** open the workflow examples with their graph ([6c54b6d](https://github.com/google/adk-kotlin/commit/6c54b6dd98698931a3c57e15b7a312b8b1f1b49d))
* **examples:** pass agent answers between workflow nodes ([7d8a75b](https://github.com/google/adk-kotlin/commit/7d8a75b5b12f9d6a2c0bbfc914674724c95b14cd))
* **examples:** pass Map.of state deltas directly in the Java workflow samples ([948cc5e](https://github.com/google/adk-kotlin/commit/948cc5e324437c65923cd1f69d455f0c2ff94db5))
* **examples:** pass the user's request to single-turn agent nodes through state ([2733258](https://github.com/google/adk-kotlin/commit/2733258a843784414cf09a9fd01ca060ad1521f1))
* **examples:** play the model's voice in Kotlin and Java ([0c04f5b](https://github.com/google/adk-kotlin/commit/0c04f5b97593f5928044ca572e1fa223b3354f9b))
* **examples:** port four Java workflow samples to FunctionNodes with emit ([0b041a1](https://github.com/google/adk-kotlin/commit/0b041a1888c0f7646c34fa11557d8a4f4590973c))
* **examples:** port the agent_in_workflow and input_output_schema samples ([26feef0](https://github.com/google/adk-kotlin/commit/26feef0ed9d16f078002c2db664cd1e37ace85b8))
* **examples:** port the dynamic_nodes, dynamic_fan_out_fan_in and use_as_output samples ([f55d84b](https://github.com/google/adk-kotlin/commit/f55d84b5369fcfcacf6f8a6d655e5468df090b2d))
* **examples:** port the fan_out_fan_in, parallel_worker and request_input_advanced samples ([9b00ef0](https://github.com/google/adk-kotlin/commit/9b00ef083638f6cb8aa5238cdf3522e70537e9c3))
* **examples:** port the request_input and request_input_rerun workflow samples ([b961c9e](https://github.com/google/adk-kotlin/commit/b961c9e4aa50c79dbf4c17d870ab5629424a5e49))
* **examples:** port the sequence, route and loop workflow samples ([336add2](https://github.com/google/adk-kotlin/commit/336add2554be275940eb7c2b409e9f24e5741d7f))
* **examples:** port the task_sub_agent and single_turn_sub_agent samples ([80157fb](https://github.com/google/adk-kotlin/commit/80157fb80449dc3f6994f2298d3cc5874b7fe17e))
* **examples:** read the user's message as text in three workflow examples ([b557afb](https://github.com/google/adk-kotlin/commit/b557afb8054d829cfc9412206a6101160deb0ad2))
* **examples:** run child nodes in three Java workflow samples as the Kotlin samples do ([47832b5](https://github.com/google/adk-kotlin/commit/47832b52c27d5541c35347ef96b31f5c53c0aa8b))
* **examples:** send the workflow samples' state and routes as events ([a8bf644](https://github.com/google/adk-kotlin/commit/a8bf644b8c53f979b6e8e2b1df23f8021945b97e))
* **examples:** serve a live agent to the dev UI in Kotlin and Java ([a690ae1](https://github.com/google/adk-kotlin/commit/a690ae19e374f7631baad904a3eb23d7ed16efb0))
* **examples:** serve the workflow samples from the example servers ([01e0792](https://github.com/google/adk-kotlin/commit/01e0792f8dbd635ae64b5d8830411929794dfd0b))
* **examples:** show the reject and decline paths in workflow demos ([00fe0fa](https://github.com/google/adk-kotlin/commit/00fe0fa35bfd3c83c0a60a0ccda161ca3db79e89))
* **examples:** switch the Gemini examples to `gemini-4-hydrogen` ([f21074d](https://github.com/google/adk-kotlin/commit/f21074d919fb642c3e31e4954318767479a42cf1))
* **examples:** write two Java orchestrators as FunctionNodes ([b071efc](https://github.com/google/adk-kotlin/commit/b071efcf553b7f5d2f53dd662aad1b3b7e826573))
* **firebase:** use the Agent Platform backend in examples and integration tests ([11d6139](https://github.com/google/adk-kotlin/commit/11d613945b1600ae307061d47480949d0e336826))
* **live:** clarify how CascadeLive records TtsEvent.SpokenOutput ([73a123f](https://github.com/google/adk-kotlin/commit/73a123feee3108a76aad21f04316532b975f7ccf))
* port the Spring Boot WebFlux order-support service to Java ([223dcbb](https://github.com/google/adk-kotlin/commit/223dcbb3b7cdda12bcabf72afaa4da235b06597b))
* run Gemini on Vertex AI with gemini-3.8-flash ([7d9248f](https://github.com/google/adk-kotlin/commit/7d9248f6a8ef5aad6149d3bb12f762652b2af598))
* **workflow:** document which schema fields workflow checks read ([1980a05](https://github.com/google/adk-kotlin/commit/1980a05a0ef0b792fae147e4b370bba7520b4498))
* **workflow:** fix runNodeBlocking and NodeBody KDoc on fan-out, pauses, and join ([2b36c9e](https://github.com/google/adk-kotlin/commit/2b36c9e518dc8c62d6f8ca123ce3c731802ec817))
* **workflow:** name the Java form in the KDoc of Kotlin-only APIs ([fe7622c](https://github.com/google/adk-kotlin/commit/fe7622c8c5c0a5d682e470f5535a3a107a18b343))

## [2.2.0](https://github.com/google/adk-kotlin/compare/v2.1.0...v2.2.0) (2026-12-18)


### Features

* **core:** report artifact version metadata in file and GCS services ([4dbf8ea](https://github.com/google/adk-kotlin/commit/4dbf8eab67c10bce5cd718869ef4f2b1d4c3d8a5))
* **interop:** expose artifact version metadata to Java ([165ff20](https://github.com/google/adk-kotlin/commit/165ff20e81802f6d722e61e769ba27bb09df6346))
* **live:** accept text beside a function response on the live queue ([0d670ef](https://github.com/google/adk-kotlin/commit/0d670ef57ace53e343df56ee262c535c74ace344))
* **live:** expose LiveRequestQueue.isClosed and InvocationContext.liveRequestQueue ([01647af](https://github.com/google/adk-kotlin/commit/01647af3770940be9396cd31617d826e9516eca0))
* move media a tool returns into function-response parts ([ada6585](https://github.com/google/adk-kotlin/commit/ada658577d9f0ff81ab0e2b7614b0745c2634759))
* **plugins:** add Plugin.onAgentError ([82bc729](https://github.com/google/adk-kotlin/commit/82bc7294354a216f2949551aa0651e39d2a2bf08))
* **runners:** limit the session events a run loads with RunConfig.sessionLoadConfig ([2531905](https://github.com/google/adk-kotlin/commit/2531905ffc493af6bfa01596aed4345fcde33dab))
* send function-response media to Firebase, Spring AI, and LiteRT-LM models ([9547805](https://github.com/google/adk-kotlin/commit/9547805caedd3447bd65e7328c3cded567e8ba1f))
* **webserver:** add PATCH to update a session's state ([647e30f](https://github.com/google/adk-kotlin/commit/647e30f02242ee58187d1fc9c529e3ffa3262614))
* **webserver:** serve artifact version metadata ([21dc93d](https://github.com/google/adk-kotlin/commit/21dc93d13cdec353b3fedb1dda645c2db526b583))


### Bug Fixes

* **agents:** keep a single-turn agent tool's turn while its caller talks ([608cd68](https://github.com/google/adk-kotlin/commit/608cd68d0244242cd387d4fe336dbd2d3cdb177b))
* **core:** keep nested artifacts separate in FileArtifactService ([a14aef8](https://github.com/google/adk-kotlin/commit/a14aef8dd589e0c5330f0bde32998d239c186564))
* **core:** record saveArtifact's returned version during rewind ([c01f77f](https://github.com/google/adk-kotlin/commit/c01f77f5480247e5568a71e94ebc57d64668781f))
* **core:** support rewind tombstones across artifact services ([86e31b9](https://github.com/google/adk-kotlin/commit/86e31b990cdec68fbad88ae2450bbc11037ded23))
* **core:** throw on non-404 GCS failures in GcsArtifactService.loadArtifact ([ecdd16c](https://github.com/google/adk-kotlin/commit/ecdd16ce5aedd46d6a08bef0a03713b1844a73f8))
* **live:** apply GlobalInstructionPlugin to live connections ([2947364](https://github.com/google/adk-kotlin/commit/29473645877b9bbe277c9c12b2b226b3db1ac1dc))
* **live:** stop defaulting transparent session resumption on Vertex AI reconnects ([352bf96](https://github.com/google/adk-kotlin/commit/352bf96b1fc10af54afafbd1fb15db66212646cf))
* **live:** treat Gemini names without a version number as current models ([87bee18](https://github.com/google/adk-kotlin/commit/87bee18345ebf0400fa50abf6be84be8dc0c328c))
* **processor:** handle nested collections and warn on deep Parts ([55584f5](https://github.com/google/adk-kotlin/commit/55584f5054ff0790382b50f1f156acb46d9a92df))
* **sessions:** reject negative numRecentEvents in GetSessionConfig ([d1525d7](https://github.com/google/adk-kotlin/commit/d1525d7331611a9bc5c497a948f30992189fb304))
* **webserver:** accept null stateDelta values on /run and /run_sse ([5e7ac49](https://github.com/google/adk-kotlin/commit/5e7ac49f8bbc22af7df954afe0673d4f53b30ab9))


### Performance Improvements

* **models:** join streamed string arguments once ([0c6a6ee](https://github.com/google/adk-kotlin/commit/0c6a6eee9e7fb3187336f3232662acc14b4d2318))


### Documentation

* **examples:** add android-on-device and live-workflow-java-interop demos ([f7450cd](https://github.com/google/adk-kotlin/commit/f7450cdb5a69b4646a2f42f02efa7528afd668e1))

## [2.1.0](https://github.com/google/adk-kotlin/compare/v2.0.0...v2.1.0) (2026-12-14)


### Features

* add FunctionResponse.parts for media in function responses ([d201be5](https://github.com/google/adk-kotlin/commit/d201be581ee57ff5af2422fb3bf2df6ed41e000f))
* add ThinkingConfig builder and CascadeLive voice demo ([87f0238](https://github.com/google/adk-kotlin/commit/87f02382539e15724483deb2632ca8f80b117d28))
* **bigquery:** add gcsPathPrefix and split large batches ([a2dec5c](https://github.com/google/adk-kotlin/commit/a2dec5cc365d8a77483d2b41885f7daa79eaab8b))
* **core:** add an artifact version-metadata API ([9c81b0d](https://github.com/google/adk-kotlin/commit/9c81b0d5f7ddcc5cd13336c44b826bdd77f10bdc))
* **interop:** add @SingleResult for single-result Publisher tools ([a5980cb](https://github.com/google/adk-kotlin/commit/a5980cbeb659bcaebc950a73580f790b4798274d))
* **interop:** support CompletionStage return types in @Tool methods ([83ee48c](https://github.com/google/adk-kotlin/commit/83ee48c581ae6bbdb23f91da22e77b716519598f))
* **live:** add GeminiStt, a Gemini speech-to-text stage ([92a7b94](https://github.com/google/adk-kotlin/commit/92a7b9474b719d4a644616f8e62b573b89693613))
* **live:** add GeminiTts, a Gemini text-to-speech stage ([83d3b8e](https://github.com/google/adk-kotlin/commit/83d3b8e2d6ef626dd6c4555e28a9e051302c3cd9))
* **live:** add Publisher bases for Java speech-to-text and text-to-speech stages ([524fd93](https://github.com/google/adk-kotlin/commit/524fd9343e67481adb8adc1c5693a250d5f47ebf))
* **live:** add the SpeechToText and TextToSpeech stage interfaces ([72d1969](https://github.com/google/adk-kotlin/commit/72d1969db327098ef425397fcc882999d60fae4c))
* **live:** keep CascadeLive from talking over a user who is still speaking ([ab346c8](https://github.com/google/adk-kotlin/commit/ab346c87ff0309d73cfb428c72dc2c902ab1c412))
* **live:** keep CascadeLive listening during non-blocking calls and honor their scheduling ([edd4b3d](https://github.com/google/adk-kotlin/commit/edd4b3d337d6c7368d721caa54d573b03407f11b))
* **live:** let CascadeLive listen without speaking when it has no text-to-speech stage ([630a2ed](https://github.com/google/adk-kotlin/commit/630a2edb290679b562b85c56ac03e28292324a3b))
* **live:** run a graph agent node's transfer target live ([2158f73](https://github.com/google/adk-kotlin/commit/2158f73979b080686633a1619172c5b50deeebf6))
* **live:** run a text model live with speech-to-text and text-to-speech stages ([9688643](https://github.com/google/adk-kotlin/commit/96886438dc014451704026a0d321a6ea6c988da8))
* **live:** run task agents that delegate to task sub-agents live ([7ae31a0](https://github.com/google/adk-kotlin/commit/7ae31a01da54903adcd0aa604e1210ec8c4d1958))
* **live:** run tool calls in the background ([d340d85](https://github.com/google/adk-kotlin/commit/d340d8524e551fcc0db025749e120c2c9370cb9c))
* **live:** save the user's image frames with saveLiveBlob ([6de2457](https://github.com/google/adk-kotlin/commit/6de24575584b36564027281242abe87c36465b3c))
* **mlkit:** support on-device tool calling with ML Kit GenAI 1.0.0 ([94fb400](https://github.com/google/adk-kotlin/commit/94fb4004ad5b6b9e828ddd6caec13ef91a94c38d))
* **models:** add LlmRequest.tools ([c4959b2](https://github.com/google/adk-kotlin/commit/c4959b2d4a1ba8d5a7124cfe18b6770d867c0591))
* **models:** tag Google API tracking headers with the hosting runtime ([72e46d2](https://github.com/google/adk-kotlin/commit/72e46d254f5301919e51e291fe698ec93db56c9c))
* send function-response media to Claude and OpenAI ([f6e877b](https://github.com/google/adk-kotlin/commit/f6e877b24187f277332d8abc2d0aeeb24336f8df))
* **tools:** let NodeTool set its live behavior and response scheduling ([f68c056](https://github.com/google/adk-kotlin/commit/f68c056b8a8fb0e2204980f34b6aee45588f816a))
* **types:** add the Google Maps fields to GroundingMetadata ([dbdc27a](https://github.com/google/adk-kotlin/commit/dbdc27a60f4cf7559d0bd10124d04344a23c6f69))
* upgrade google-genai-kotlin to 2.5.0 ([f4d4de7](https://github.com/google/adk-kotlin/commit/f4d4de7d4f54df1f23de04dcf0ef68e0442e0c8d))
* **workflow:** let live tools run workflow nodes ([bb279d6](https://github.com/google/adk-kotlin/commit/bb279d63a44f53bcf2a9217b661f76c091f83a59))


### Bug Fixes

* align JSON depth cap and live wire alias precedence with kotlinx.serialization 1.13 ([ccb9f96](https://github.com/google/adk-kotlin/commit/ccb9f96cacb788400aa4bca8d159ff76696e1154))
* **bigquery:** isolate per-run traces and harden error callbacks ([0ff51e3](https://github.com/google/adk-kotlin/commit/0ff51e3c3938d6bcee7f2e8a5a0fbfe355512202))
* deliver the streamed Gemini chunk sent just before an error ([c823a8a](https://github.com/google/adk-kotlin/commit/c823a8a03199a3d4ed4c20f349693246deb8a948))
* **live:** adapt live sessions to Gemini 3.0+ Live models ([205a7b6](https://github.com/google/adk-kotlin/commit/205a7b638c08d413ecff85e540beb7ba3c6fbd95))
* **live:** default GeminiTts to one prebuilt voice ([8fbcda0](https://github.com/google/adk-kotlin/commit/8fbcda09754ddee68c027f714cb2a1130acd471c))
* **live:** drop thought signatures from a live session's opening history ([fcaeda7](https://github.com/google/adk-kotlin/commit/fcaeda7b43dea204f501e150d6362596856bc0d2))
* **live:** end a dropped GeminiStt utterance with an empty final transcript ([c0cab5b](https://github.com/google/adk-kotlin/commit/c0cab5b462995dac1d9fae5c49e7860ba22d7f1b))
* **live:** keep the last resumption handle when an update has none ([0fac8c4](https://github.com/google/adk-kotlin/commit/0fac8c45f20b115eb422c43448da0feb349f21a3))
* **live:** keep unfinished CascadeLive speech out of history before a tool call ([8b6dffa](https://github.com/google/adk-kotlin/commit/8b6dffad1d7423cc6c379d41e7649f632583e500))
* **live:** let a CascadeLive reply finish before a background transfer ([fa7f1c7](https://github.com/google/adk-kotlin/commit/fa7f1c742920af410d03bc531a42d2397119c655))
* **live:** mark Gemini 3.0+ Live input transcriptions finished on arrival ([a794ff9](https://github.com/google/adk-kotlin/commit/a794ff93b89cd75340af46c0096406bba370008d))
* **live:** reconnect after a live socket is lost without a close frame ([53f577d](https://github.com/google/adk-kotlin/commit/53f577d93315943d9b2b46b250d135625a721212))
* **live:** restart the reconnect attempt count when a connection opens ([0f002bf](https://github.com/google/adk-kotlin/commit/0f002bfcb57698ebb45806f4d460a13b881f90b3))
* **live:** run ordinary tools in the background in live chat nodes ([3483102](https://github.com/google/adk-kotlin/commit/3483102760b30cca7e8aba6a52df15a04b4a2235))
* **live:** save a turn's recordings before its turn-end event ([4700f92](https://github.com/google/adk-kotlin/commit/4700f9240ccbfb6ad2f630fba61ab7140bebb383))
* **live:** save model audio that arrives with an interruption ([18a48d6](https://github.com/google/adk-kotlin/commit/18a48d69e0fb9fe43d42a34fab919be206a634cf))
* **live:** start no CascadeLive reasoning turn for a handover's tool answer ([eaae490](https://github.com/google/adk-kotlin/commit/eaae4904beab13f68d5f9631e9c2433572ea9478))
* **live:** warn once per unsupported blob type in saveLiveBlob ([af6ce90](https://github.com/google/adk-kotlin/commit/af6ce9044b8b492004463f813e967338916cb00a))
* **models:** drop part metadata from Vertex AI system instructions ([0d15cb7](https://github.com/google/adk-kotlin/commit/0d15cb72b9e739711331c498dd96b0092f89f0fd))
* **models:** keep a streamed function call where it started ([b66924f](https://github.com/google/adk-kotlin/commit/b66924f2d21b578e75b3fd04a7a0a4547a1a8fc6))
* **models:** keep one ID per streamed function call and stop merging calls ([985cbdf](https://github.com/google/adk-kotlin/commit/985cbdfb7977f4da8b86b2e3448a24067b27be1c))
* **models:** run a function call that repeats a model ID once ([78fdc7e](https://github.com/google/adk-kotlin/commit/78fdc7e167b487a8c0323abdf94dd5551c5d6c30))
* **runners:** close the tools of parallel workflow nodes ([8a38eb4](https://github.com/google/adk-kotlin/commit/8a38eb421c09c3207f6a3b3a057b479a2508f715))
* **webserver:** defer /run_sse headers until first event ([1b831e1](https://github.com/google/adk-kotlin/commit/1b831e1e4ad7b4b553dd010bde3a9b6d188eaa32))
* **webserver:** keep caller state out of app- and user-scoped state ([756f364](https://github.com/google/adk-kotlin/commit/756f36438012266ea5f98e6b8dd0570f218ce0d1))
* **workflow:** keep a tool-run node's turn while a live root agent talks ([6089719](https://github.com/google/adk-kotlin/commit/6089719827b68a293c839cb26d1ad464a70acd33))
* **workflow:** make raiseOnWait check the agent a handoff ends with ([55e3024](https://github.com/google/adk-kotlin/commit/55e3024db738aaa6bfc3595262e4693eb5117719))
* **workflow:** tell the model that finish_task cancels background tool calls ([3635eb3](https://github.com/google/adk-kotlin/commit/3635eb3fa583a327f4282b0b41206704c09f6e39))


### Documentation

* **examples:** add a live multi-agent example and its Java port ([9feda93](https://github.com/google/adk-kotlin/commit/9feda934f4b6b7ea4fe7e1a8f0bf1fdae10fed93))
* **examples:** add a live non-blocking tool example and its Java port ([04c0b92](https://github.com/google/adk-kotlin/commit/04c0b92cc88ab4cd951406d67ef27b9064feaff6))
* **examples:** add a live single-agent example and its Java port ([9339a84](https://github.com/google/adk-kotlin/commit/9339a8404fdd0b37ba678cf20e6c39b3bb326cc4))
* **examples:** call device tools from the ML Kit chat example ([1d953a5](https://github.com/google/adk-kotlin/commit/1d953a55bd5d18e65c4f3b331228fb9aaa2d4ba9))
* **live:** clarify how CascadeLive records TtsEvent.SpokenOutput ([73a123f](https://github.com/google/adk-kotlin/commit/73a123feee3108a76aad21f04316532b975f7ccf))

## [2.0.0](https://github.com/google/adk-kotlin/compare/v1.7.0...v2.0.0) (2026-12-04)


### ⚠ BREAKING CHANGES

* This release removes `AgentLoader`, `SingleAgentLoader`, `MultiAgentLoader`, `AdkServerConfig.agentLoader`, `AdkServerConfig.Builder.agentLoader()`, and `State.getREMOVED()`. Serve agents through `AppLoader`, for example `InMemoryAppLoader(App(appName = "my_app", rootAgent = agent))`. From Java, read the `State.REMOVED` field instead of `State.getREMOVED()`. `AdkServerConfig` now requires a non-null `AdkServerConfig.appLoader` as its first constructor parameter. `Builder.build()` throws `IllegalStateException` if callers omit it. `AdkServerConfig.inMemory(agent)` throws `IllegalArgumentException` when the agent's name is not a valid app name, such as a name with a dot, a space, or a leading underscore or digit. Serve such an agent with `AdkServerConfig.inMemory(App(appName = "support_bot", rootAgent = agent))`.
* This release removes the `ExperimentalWorkflowApi` and `ExperimentalLiveApi` annotations. The workflow and live APIs need no opt-in. Delete every `@OptIn` and any other use of either annotation, and remove them from `-opt-in` compiler options, where they would otherwise produce an "unresolved marker" warning.

### Features

* **auth:** add CredentialJson so custom credential stores keep credential secrets ([3f0348d](https://github.com/google/adk-kotlin/commit/3f0348da07a3ad0499005ba99931bd833a08f79a))
* **auth:** add SessionStateCredentialService ([580af74](https://github.com/google/adk-kotlin/commit/580af7408e5a8ccf8e1e8b6315743146336cf3fa))
* **core:** store and read typed session state with updateStateTyped and readStateTyped ([244ddb7](https://github.com/google/adk-kotlin/commit/244ddb74a4630eb1ab6a8730bbf2e1cbe75a6725))
* **interop:** add BaseSinglePublisherTool and unwrap non-streaming FunctionResponse ([719ff4f](https://github.com/google/adk-kotlin/commit/719ff4f12c7d7ce86b62d0a24afb50d532f2ba26))
* **live:** add LiveRunConfig.handoverDelay defaulting to 100 ms ([0e3ca7b](https://github.com/google/adk-kotlin/commit/0e3ca7b8fb4557d62fdb8ffaa16f654e6a65c458))
* **live:** wait up to 10 s for background tool calls when a live run ends ([68f9442](https://github.com/google/adk-kotlin/commit/68f9442cac661bbaa9cbcc60ddf0ea51cc21d252))
* remove the deprecated AgentLoader API and State.getREMOVED ([eca16d8](https://github.com/google/adk-kotlin/commit/eca16d813f189b332e43ee7b021df163f67fb328))
* remove the ExperimentalWorkflowApi and ExperimentalLiveApi annotations ([0d56dca](https://github.com/google/adk-kotlin/commit/0d56dcabd3d8c9f5bf6f510750b06bfe9f948d69))
* **sessions:** add SessionJson so custom session stores keep credential secrets ([4cf3159](https://github.com/google/adk-kotlin/commit/4cf3159475b2a3d318352ec4bd243dc7de3a7f0e))
* **sessions:** use SessionJson without the experimental auth opt-in ([14baa6c](https://github.com/google/adk-kotlin/commit/14baa6cb0449825520ab495ca6b99087d077cc0b))
* stop requiring opt-in for the workflow and live APIs ([6e2e1f5](https://github.com/google/adk-kotlin/commit/6e2e1f57743f3b263a83e5d86d3c671f7e229667))
* upgrade google-genai-kotlin to 2.4.0 ([4a24133](https://github.com/google/adk-kotlin/commit/4a24133e8ec08190c24a8b15bbc916e6015c9458))
* **workflow:** add NodeTool to run a workflow node as an agent tool ([ebd8b0b](https://github.com/google/adk-kotlin/commit/ebd8b0b527d12687d6923746801117b0167dc518))
* **workflow:** give NodeTool its own experimental opt-in ([8b9bfbe](https://github.com/google/adk-kotlin/commit/8b9bfbec907a0af9cac1ff6158ffe1cd32bffcc2))
* **workflow:** let a tool node's tool run workflow nodes ([b6a8fae](https://github.com/google/adk-kotlin/commit/b6a8faeadbce078b98b8b61f357b0410a33f3587))
* **workflow:** let LlmAgent nodes set a retry policy and timeout ([b05c82b](https://github.com/google/adk-kotlin/commit/b05c82b7f6f57af29b3eee8f97912d5e93420293))
* **workflow:** let tools run workflow nodes ([9fff925](https://github.com/google/adk-kotlin/commit/9fff9256fd671039d90d5471333c1e2c44562624))


### Bug Fixes

* **a2a:** keep an update's error code when none of its parts convert ([1be5a84](https://github.com/google/adk-kotlin/commit/1be5a84897aeda4ba966f3f6e833e86acd7481cb))
* **a2a:** keep streamed chunks' metadata on the merged event ([c1a5662](https://github.com/google/adk-kotlin/commit/c1a5662c88199d9a9f6c293a744077d5705585e8))
* **a2a:** read usage and grounding sent as a protobuf Struct ([74e25c4](https://github.com/google/adk-kotlin/commit/74e25c4eb78e45ccdafe35eaa589bb0b67801a84))
* **a2a:** stop logging exception messages on A2A parse failures ([f0885fb](https://github.com/google/adk-kotlin/commit/f0885fbe42e760bd4ee21e238488efa15d30c6eb))
* **bigquery:** skip disabled client setup and harden schema, shutdown, and tool errors ([58a0c90](https://github.com/google/adk-kotlin/commit/58a0c902d44a961c1fadde1775c5df12f6a282a7))
* **core:** report value types instead of raw values in SchemaUtils errors ([6b61b9e](https://github.com/google/adk-kotlin/commit/6b61b9eae84110bdc096e9cea637e7feae0f877e))
* drop unanswered function calls from the model's history ([07137dc](https://github.com/google/adk-kotlin/commit/07137dca61f1da927ec0f64b27a26120591a42e8))
* forward every state change of an agent tool's child agent ([abec5bf](https://github.com/google/adk-kotlin/commit/abec5bfd552aeed12e70d3f4b054987c59c054f9))
* **live:** deliver buffered tool events when the connection closes cleanly ([ed72946](https://github.com/google/adk-kotlin/commit/ed72946db797ee49de724bbcfec7dc98a4acc13b))
* **live:** handle background tool pauses and task_completed ([331a9bc](https://github.com/google/adk-kotlin/commit/331a9bcb7b70ce1377df3b035ca9ec3bf2274dea))
* **live:** keep a task node's output after a long-running call ([20dca1e](https://github.com/google/adk-kotlin/commit/20dca1e2f1389ff23fbeeb2dddc7c247df9cd1be))
* **live:** keep finished tool answers when a run fails or pauses ([0b3ed8c](https://github.com/google/adk-kotlin/commit/0b3ed8c7b059b8e83d6c6f40d84145fe2a20807d))
* **live:** let the first of two transfers in one response win ([dbc374f](https://github.com/google/adk-kotlin/commit/dbc374f134e45377dd50c4b927008b1d616e84d6))
* **live:** pause the run when a streaming tool pauses its node ([53ada95](https://github.com/google/adk-kotlin/commit/53ada95a5c65e1934941eb470a82ea7fd3e13b94))
* **live:** skip 5 s handover write wait on ended connections ([93bad11](https://github.com/google/adk-kotlin/commit/93bad11cd090d4167a8fdbf8b65bb162fd1d2215))
* **live:** wait for a delegating step's own tool answers in chat nodes ([76b514d](https://github.com/google/adk-kotlin/commit/76b514dad56d02337e56dd3c6d21370f42b1084d))
* **mcp:** omit header values from connection parameter toString output ([06fd56d](https://github.com/google/adk-kotlin/commit/06fd56dfd7082fa1bb8a9cd7a3829135bcdbbac2))
* skip compaction when the summary is unusable ([26974ad](https://github.com/google/adk-kotlin/commit/26974adc69f37d94b97f3e6b04e152a6f02d2c20))
* **telemetry:** record span exception details only when captureMessageContent is on ([5f30c44](https://github.com/google/adk-kotlin/commit/5f30c44cfcd51d260a4ca8aa1bba836542c27e0c))
* **workflow:** pass a workflow step's skipSummarization to the caller ([5bd33bc](https://github.com/google/adk-kotlin/commit/5bd33bcdbfdde7042396d97d0aed2156e13aaeb9))
* **workflow:** reject INTEGER outputs connected to NUMBER inputs ([f69ee6c](https://github.com/google/adk-kotlin/commit/f69ee6c92696560bdca3243d5aaafd873e5ced5e))


### Documentation

* **examples:** add a live streaming tool events example and its Java port ([07e173f](https://github.com/google/adk-kotlin/commit/07e173fef72cd4e3ab4fa731b4f0dcf91206339e))
* **examples:** add a live streaming tools example and its Java port ([f038e9f](https://github.com/google/adk-kotlin/commit/f038e9f4aab7b19d5f6830faa1d3b5e435808128))
* **examples:** add a live tool callbacks example and its Java port ([8ea86e6](https://github.com/google/adk-kotlin/commit/8ea86e6e834118b748af1084027fa41ab76a21a7))
* **examples:** switch the Gemini examples to `gemini-4-hydrogen` ([f21074d](https://github.com/google/adk-kotlin/commit/f21074d919fb642c3e31e4954318767479a42cf1))

## [1.7.0](https://github.com/google/adk-kotlin/compare/v1.6.0...v1.7.0) (2026-11-30)


### Features

* **auth:** add factories for API key schemes and credentials and OAuth2 access tokens ([f36845c](https://github.com/google/adk-kotlin/commit/f36845c86667c586a823ff8edde1113d6bcd9b06))
* **auth:** let Java leave out optional auth type arguments ([057027f](https://github.com/google/adk-kotlin/commit/057027f4de4eda157e16c84f321729945fca1cf6))
* **bigquery:** offload binary and large text parts to Cloud Storage ([f1927c3](https://github.com/google/adk-kotlin/commit/f1927c30fa069532c33a9738e69a9dca9bb357ff))
* fill in schema defaults for omitted properties ([6682a0a](https://github.com/google/adk-kotlin/commit/6682a0a682fd8a0ed691d36e9a3c0c63b046bbc9))
* **litertlm:** add `Content.VideoFrames` and `VideoFrame` to LiteRT-LM Kotlin API ([c2cdbfa](https://github.com/google/adk-kotlin/commit/c2cdbfa1039950d5a41b9c4ba0c7f7520f9d43ef))
* **live:** add LiveConnection.sendContextUpdate ([989c9c4](https://github.com/google/adk-kotlin/commit/989c9c48efcd69ed6f17c2dfa9f7d7d645599071))
* **live:** add PrewarmingLiveModel to open live connections ahead of time ([48caeec](https://github.com/google/adk-kotlin/commit/48caeecda75852066bc80f73fda05c25b55e5523))
* **live:** fail a second live node before it connects ([966ff56](https://github.com/google/adk-kotlin/commit/966ff5680bcf96199154e6aa83d1eadee10dd090))
* **live:** keep a live task's media out of the session and save its unsaved audio ([4a3716f](https://github.com/google/adk-kotlin/commit/4a3716f3d4e76fa434d7ece8cc51520cef7ae92b))
* **live:** let tools set when the model reacts to their responses ([a4a0a33](https://github.com/google/adk-kotlin/commit/a4a0a33a91ee6adbaefb0dd7ce2963d5ca4bf513))
* **live:** run a workflow root with Runner.runLive ([0832116](https://github.com/google/adk-kotlin/commit/0832116d8398a699d460bd0f1561c34d0f82e508))
* **live:** run chat agent nodes live ([f02e750](https://github.com/google/adk-kotlin/commit/f02e7508795893e52ced25a4fc877049885ad9b4))
* **live:** run graph task agent nodes live ([b750bfc](https://github.com/google/adk-kotlin/commit/b750bfc0ad2a9214d531b40f97467e27d9cf0e41))
* **live:** run task agents live from runNode and chat nodes ([7908992](https://github.com/google/adk-kotlin/commit/7908992d3d2f056d8eb7440e57c0da8d3797cddf))
* **live:** support response scheduling on @Tool ([d5066b3](https://github.com/google/adk-kotlin/commit/d5066b3e8fc9c514aabadd164b0fdcc65d1abaa5))
* **runners:** add autoCreateSession and check sessions in the runner ([bb02e3d](https://github.com/google/adk-kotlin/commit/bb02e3d007556c8cd6af1d8811e13198dc96e445))
* **tools:** add BuiltInCodeExecutionTool for Gemini's server-side code execution ([d1c5074](https://github.com/google/adk-kotlin/commit/d1c507404f73509ef5e014e23b8e10e53b08c3d8))
* **tools:** add BuiltInCodeExecutionTool for Gemini's server-side code execution ([4d6d38a](https://github.com/google/adk-kotlin/commit/4d6d38a14fc171cd6660ec131950f5537d1fd30c))
* **tools:** add BuiltInCodeExecutionTool for Gemini's server-side code execution ([c9959e9](https://github.com/google/adk-kotlin/commit/c9959e914a8f882d967f834c2b1594acea3f7613))
* **workflow:** check edges into and out of Java typed ports at build time ([3b8837a](https://github.com/google/adk-kotlin/commit/3b8837a1534b6582a7cf0da6ba9e0fe773e5494b))
* **workflow:** let a Java FunctionNode body run child nodes with InteropContextView.runNodeBlocking ([37c2eef](https://github.com/google/adk-kotlin/commit/37c2eefe36ccdf7961f3e7a4d2639d17f59264a4))
* **workflow:** let a Java FunctionNode body send events with InteropContextView.emit ([ac59fad](https://github.com/google/adk-kotlin/commit/ac59fada7c00a87945abc373602ea73f5fb50221))
* **workflow:** let Java pass retry exception types as Class ([5b94e6f](https://github.com/google/adk-kotlin/commit/5b94e6f478fc90d0c4308edb3d361d233c8257bc))
* **workflow:** read numbers, booleans, chars and enums strictly in FunctionNode ports ([6f8f94b](https://github.com/google/adk-kotlin/commit/6f8f94ba43bba810184850ed96ab8e6b2b4904f4))


### Bug Fixes

* **a2a:** read a remote's error code as ADK Python does ([3a04be3](https://github.com/google/adk-kotlin/commit/3a04be31e0091206f013e985bd27717642498256))
* **a2a:** read ADK metadata where ADK Python writes it ([17b4c0b](https://github.com/google/adk-kotlin/commit/17b4c0b2277ff14c2108cd7170fb430e45621ec7))
* **auth:** give typed credentials in free-form values a JSON form ([3d20a31](https://github.com/google/adk-kotlin/commit/3d20a31e77b8a8aa2004a6efc211d81527fe9068))
* **auth:** leave credential secrets out of serialized output ([d6493be](https://github.com/google/adk-kotlin/commit/d6493bedbe69b1a045e901a430111eb92766e06b))
* **auth:** leave secrets of sign-in responses sent over HTTP out of output ([cef955b](https://github.com/google/adk-kotlin/commit/cef955b0c39d642042f1b195f44ff0b8efa32076))
* **auth:** leave sign-in secrets out of serialized events ([9c55ab5](https://github.com/google/adk-kotlin/commit/9c55ab50699aca287f5a9be14fdf3335088325bf))
* **auth:** write the API key scheme location as "in" ([71a4542](https://github.com/google/adk-kotlin/commit/71a4542a4efac786bee084b94a46ccecdbe60a8d))
* copy the maps passed to EventActions.Builder ([2d377c1](https://github.com/google/adk-kotlin/commit/2d377c10f24dd03b82dd64adf4b68864b12de2e5))
* **core:** cap JSON nesting at 1,000 levels ([9c960db](https://github.com/google/adk-kotlin/commit/9c960db7d7a6ed6266dbe44c1033244e78948c61))
* **core:** resume confirmed calls to toolset tools ([da37cff](https://github.com/google/adk-kotlin/commit/da37cfff94dd34b5605ddf064f354f5e34ac7162))
* fail unknown-tool runs past ReflectAndRetryToolPlugin limits ([3ef6dd5](https://github.com/google/adk-kotlin/commit/3ef6dd5b9b94a048d2e1ce7dbed7205a18e1648b))
* **firebase:** send the response schema and penalties to Firebase ([2c7ec9d](https://github.com/google/adk-kotlin/commit/2c7ec9dcfc91e43aed933f0a4c62460cb8eced39))
* let set_model_response retry a value outside its enum ([722849c](https://github.com/google/adk-kotlin/commit/722849c77af9056e3da45f35a2effc51cb50ba28))
* **live:** answer a live tool call that throws with an error ([0e3f362](https://github.com/google/adk-kotlin/commit/0e3f36253fc592875e7478aa2609c9389468fab7))
* **live:** finish the model's turn before reconnecting on a go-away ([f24169f](https://github.com/google/adk-kotlin/commit/f24169f6928e8a418d3dcb0c2e0833d852c41a03))
* **live:** keep a live node's tool calls and answers when its round ends early ([ab49a2f](https://github.com/google/adk-kotlin/commit/ab49a2fa9092b48977bcd16c2ab56b2d1d6e27aa))
* **live:** let one live connection read a LiveRequestQueue at a time ([63b4d8d](https://github.com/google/adk-kotlin/commit/63b4d8d7b68c3000878dd3d40e1315aa2c2af97f))
* **live:** stop offering set_model_response in live runs ([96e11dd](https://github.com/google/adk-kotlin/commit/96e11dda03cf91de4c0f94efe75cf43787c59030))
* **live:** store an agent's speech before each tool call, so a handover keeps it ([b29fe0a](https://github.com/google/adk-kotlin/commit/b29fe0a9c58391834240bde24fda7ad97fb94424))
* mark a string enum with format=enum so Gemini Live enforces it ([bb80b83](https://github.com/google/adk-kotlin/commit/bb80b83909b229993a3d7deba51dc6f871895255))
* **models:** request v1beta for Gemini API clients using the default SDK version ([d9cf34b](https://github.com/google/adk-kotlin/commit/d9cf34b3aa182d252ddc5c5854c08ec5203a76fc))
* **models:** wire a per-request v1beta into Gemini for clients on the SDK default version ([39691b9](https://github.com/google/adk-kotlin/commit/39691b9236579213e9da2b649dd5ec33703e2f50))
* **processor:** honor @Tool and @Param arguments under an import alias or typealias ([f6b0092](https://github.com/google/adk-kotlin/commit/f6b00920964437a073e32eabc0d68640e87a0b28))
* run error callbacks when a tool or run times out ([c232980](https://github.com/google/adk-kotlin/commit/c2329806fb37cbfeac40e30f3fe402c218add6be))
* strip a code fence around structured model output ([655fcc7](https://github.com/google/adk-kotlin/commit/655fcc753b216bd7d4ee8a0d0c2a8088335084a9))
* **telemetry:** open a workflow root's invoke_workflow span around the whole turn ([6aea6b2](https://github.com/google/adk-kotlin/commit/6aea6b2ab11dfbc649b29b3f288ef7837e8adfff))
* **telemetry:** record top_p as configured ([f86c4f1](https://github.com/google/adk-kotlin/commit/f86c4f168425c898e1cf983e145f85e4d19baa17))
* **webserver:** stop /run and /run_sse from recreating a deleted session ([136b4f4](https://github.com/google/adk-kotlin/commit/136b4f43be7b73a7222408137efcc8da560d5121))
* **webserver:** stop /run_live from recreating a deleted session ([43a6b88](https://github.com/google/adk-kotlin/commit/43a6b8818a72a16c7fb4c77c413db80fb1d1b19b))
* **workflow:** check a tool node's state writes when the tool writes them ([4c015c4](https://github.com/google/adk-kotlin/commit/4c015c4b35f6be02ddf1723ea4d88488529ecbce))
* **workflow:** fail a helper thread's InteropContextView.emit after its Java body returned ([e433b73](https://github.com/google/adk-kotlin/commit/e433b7369f24be069fd53f5377df39cf495de845))
* **workflow:** keep a helper thread's runNodeBlocking child in the node's trace ([6a4a41b](https://github.com/google/adk-kotlin/commit/6a4a41b597c45365f102840301c9c9a9eeb1d5d5))
* **workflow:** keep a node's message output a message after a resume ([d27dd7f](https://github.com/google/adk-kotlin/commit/d27dd7f6eec11d1bfe4e8bc0be10c668d0ea13ff))
* **workflow:** let a task agent retry finish_task with a value outside its enum ([3e2a225](https://github.com/google/adk-kotlin/commit/3e2a225e6e109535c4fafee9879390e3379a69a4))
* **workflow:** read an enum port's name with or without JSON quotes ([b4f7f62](https://github.com/google/adk-kotlin/commit/b4f7f62f95394b429a3a2c590ed2991a289d0c03))
* **workflow:** reimplement adk-python's replay sequence barrier ([7859a63](https://github.com/google/adk-kotlin/commit/7859a6307768896e27f7f25aa8b674397db14a0c))
* **workflow:** store checked state values as a stored session reads them back ([e56acb9](https://github.com/google/adk-kotlin/commit/e56acb9c69b8614efbffbff36c2a93f336e6f966))


### Reverts

* Revert MCP SDK version update from 2.1.0 back to 2.0.0 ([f6b9c61](https://github.com/google/adk-kotlin/commit/f6b9c61dbeea9114990e93370e83b355df7a098d))


### Documentation

* **examples:** add a live parallel tools example and its Java port ([5f45eb3](https://github.com/google/adk-kotlin/commit/5f45eb3a2ce3ed801a3bad0c2de41f62025dc428))
* **examples:** add a live workflow example and its Java port ([34b64da](https://github.com/google/adk-kotlin/commit/34b64dabe471a09a983a380f7a3d86bc4fa8c11c))
* **examples:** pass Map.of state deltas directly in the Java workflow samples ([948cc5e](https://github.com/google/adk-kotlin/commit/948cc5e324437c65923cd1f69d455f0c2ff94db5))
* **examples:** port four Java workflow samples to FunctionNodes with emit ([0b041a1](https://github.com/google/adk-kotlin/commit/0b041a1888c0f7646c34fa11557d8a4f4590973c))
* **examples:** run child nodes in three Java workflow samples as the Kotlin samples do ([47832b5](https://github.com/google/adk-kotlin/commit/47832b52c27d5541c35347ef96b31f5c53c0aa8b))
* **examples:** send the workflow samples' state and routes as events ([a8bf644](https://github.com/google/adk-kotlin/commit/a8bf644b8c53f979b6e8e2b1df23f8021945b97e))
* **examples:** serve the workflow samples from the example servers ([01e0792](https://github.com/google/adk-kotlin/commit/01e0792f8dbd635ae64b5d8830411929794dfd0b))
* **examples:** write two Java orchestrators as FunctionNodes ([b071efc](https://github.com/google/adk-kotlin/commit/b071efcf553b7f5d2f53dd662aad1b3b7e826573))
* **workflow:** document which schema fields workflow checks read ([1980a05](https://github.com/google/adk-kotlin/commit/1980a05a0ef0b792fae147e4b370bba7520b4498))
* **workflow:** fix runNodeBlocking and NodeBody KDoc on fan-out, pauses, and join ([2b36c9e](https://github.com/google/adk-kotlin/commit/2b36c9e518dc8c62d6f8ca123ce3c731802ec817))
* **workflow:** name the Java form in the KDoc of Kotlin-only APIs ([fe7622c](https://github.com/google/adk-kotlin/commit/fe7622c8c5c0a5d682e470f5535a3a107a18b343))

## [1.6.0](https://github.com/google/adk-kotlin/compare/v1.5.0...v1.6.0) (2026-11-17)


### Features

* add a batch writer for the Storage Write API ([e863fac](https://github.com/google/adk-kotlin/commit/e863facc7faa6ec0b91b2d9080e68bd5d22fda2f))
* add FunctionNodes.requestInput(RequestInput) and a State.REMOVED field for Java ([dd72922](https://github.com/google/adk-kotlin/commit/dd72922786fb4ca5b57ac3889a2f145148598cdf))
* **auth:** add Context.requestCredential and getAuthResponse ([4b84da4](https://github.com/google/adk-kotlin/commit/4b84da42dc1b2504c8e6e8b49bd937bc97b1b8c7))
* **auth:** add CredentialService and InMemoryCredentialService ([79adeeb](https://github.com/google/adk-kotlin/commit/79adeeb3fc57e4a7ddd932c3e71bee2cfb6c560a))
* **auth:** add internal authorization URL building ([72b068f](https://github.com/google/adk-kotlin/commit/72b068f81ef890d7272f415313f841b1deb95140))
* **auth:** add internal PKCE code verifier and S256 challenge ([02b2985](https://github.com/google/adk-kotlin/commit/02b298513435ab5ef54fce5e99a567f0a029362b))
* **auth:** add internal secure random string generation ([3d2d6aa](https://github.com/google/adk-kotlin/commit/3d2d6aaac26e907cff21441514166ade5baefccc))
* **auth:** add SignInRequest and Event.signInRequests ([8b1dbe5](https://github.com/google/adk-kotlin/commit/8b1dbe501258324f6ed2096004082e7cf7134826))
* **auth:** build the sign-in request for a credential ([eb9361b](https://github.com/google/adk-kotlin/commit/eb9361b4000357d76f5d4e5fe35d8b8f869ba1ef))
* **auth:** emit sign-in requests and end the agent call ([d245af1](https://github.com/google/adk-kotlin/commit/d245af13e0cb411c5e6837cdf309a273ef813149))
* **auth:** make AuthConfig.credentialKey a CredentialKey ([c6c7168](https://github.com/google/adk-kotlin/commit/c6c7168c371eeb08744f4124cd9121c223f5cf8a))
* **auth:** store sign-in responses and re-run the tools that asked ([024c8ff](https://github.com/google/adk-kotlin/commit/024c8ff170fce7a0280607938fd40e675628f00f))
* **bigquery:** write analytics rows in background batches ([3d002e1](https://github.com/google/adk-kotlin/commit/3d002e103e6406fb71bdc744eb4a73c2683bf5c8))
* carry a Java caller's coroutine context into runs and reflective tools ([73cfb2e](https://github.com/google/adk-kotlin/commit/73cfb2e64de557e1c635cf08b3b0b78e60b76c99))
* **classifiers:** add ClassifierNode for workflow routing ([0e1417c](https://github.com/google/adk-kotlin/commit/0e1417c7ae42028f2672a93dc3e0b719822e71e8))
* **classifiers:** add Java future bridges for Classifier ([c1b4910](https://github.com/google/adk-kotlin/commit/c1b491014bf44596ee0f0827de4be3a90cdd9d5d))
* **classifiers:** add LlmClassifier backed by Model ([9c011fb](https://github.com/google/adk-kotlin/commit/9c011fbd4330c5a1b1025a8858bf8e217616b245))
* **classifiers:** add the experimental Classifier interface and its question and answer types ([98f6a8e](https://github.com/google/adk-kotlin/commit/98f6a8e762333f27835f5d0a2cb9a090b2fcc85a))
* **classifiers:** serialize questions and answers as JSON ([03978aa](https://github.com/google/adk-kotlin/commit/03978aaa9a977f1d481c92da7ed82dc926b1070d))
* **core:** add ToolExecutionMode to RunConfig for sequential tool calls ([f778bff](https://github.com/google/adk-kotlin/commit/f778bffa5da3abd5df65c0e73269ab7abc44d18d))
* let Java code call a Context's suspend methods through InteropContextView ([d5ee7bf](https://github.com/google/adk-kotlin/commit/d5ee7bf1bd8bbb0d8534b974a7f358f8c88cbf7a))
* let models report whether they take an output schema with tools ([b7f1081](https://github.com/google/adk-kotlin/commit/b7f1081545ad165a7bc7cf2ad1d7679fb73552d3))
* let tools stream through a Reactive Streams Publisher ([5083147](https://github.com/google/adk-kotlin/commit/50831474c063909afb76c90bc40787792f40faa4))
* **live:** add an avatar configuration for live conversations ([6e45a79](https://github.com/google/adk-kotlin/commit/6e45a791fb371ecd58953c8e4ab849531a99b905))
* **live:** add BaseTool.behavior to declare tools blocking or non-blocking ([2740a81](https://github.com/google/adk-kotlin/commit/2740a81849866bc936dc99a94eb4fc6fa7620138))
* **live:** declare streaming tools NON_BLOCKING to the model ([a8c4c7f](https://github.com/google/adk-kotlin/commit/a8c4c7f5753aa3266699d4bad771c3cc1eb193e3))
* **live:** let a streaming tool read the live input from Context.liveRequests ([248cb5b](https://github.com/google/adk-kotlin/commit/248cb5b03955ce1a200f571f540dac84d2ff1c84))
* **live:** let the operator pick the avatar for VIDEO sessions ([193b343](https://github.com/google/adk-kotlin/commit/193b343b3df9be33afb5cb3dad92380e8db11147))
* **live:** serve /run_live from adkApiModule and the servers ([01fa7ad](https://github.com/google/adk-kotlin/commit/01fa7ad040446f7b5ac14bfda37b974405341038))
* **processor:** let @Tool functions return a Flow ([cabec44](https://github.com/google/adk-kotlin/commit/cabec44d807d25d8dbd3bd4a368bda6463a0c11a))
* run Java calls in the caller's context ([abe2aa4](https://github.com/google/adk-kotlin/commit/abe2aa4c313c5c13ab72045e30d3f23bc5c09201))
* support requireConfirmation in ReflectiveTools ([f44991b](https://github.com/google/adk-kotlin/commit/f44991ba71a6fb2346ffdcf90d373059c6c063f2))
* **telemetry:** mark failed spans with an ERROR status ([1059162](https://github.com/google/adk-kotlin/commit/1059162b74b30732f3f7217b9733f5b121430a5e))
* **telemetry:** trace each model call in a generate_content span ([d465344](https://github.com/google/adk-kotlin/commit/d465344480c5cded6151048b62a7ab5b9833d2bf))
* **webserver:** export traces over OTLP when OTEL_* endpoints are set ([db1a637](https://github.com/google/adk-kotlin/commit/db1a637c20ba3b39155cc169c47931f4d34cb100))
* **webserver:** let Java start the server without passing wait ([471b4dc](https://github.com/google/adk-kotlin/commit/471b4dc53081f58828e21f9170112e0ba3f4da62))
* **workflow:** Java typed workflow ports follow the port coercion rules ([db1e3db](https://github.com/google/adk-kotlin/commit/db1e3db7a558e74a7842ec1e64145452dc53fe17))
* **workflow:** let Java FunctionNode builders require confirmation ([7d920c9](https://github.com/google/adk-kotlin/commit/7d920c987349401776f5fe239627e680aab715a3))
* **workflow:** let Java read node timeouts and retry delay defaults in millis ([99b4450](https://github.com/google/adk-kotlin/commit/99b445095b1e7cda037ba201150c27f7f7421de8))
* **workflow:** let Java write new Edge(from, to) ([12cec28](https://github.com/google/adk-kotlin/commit/12cec28b334548f8b1ba6d70ec269664ae00ca29))
* **workflow:** let RetryConfig match exceptions by class ([9948e13](https://github.com/google/adk-kotlin/commit/9948e13039254ad03004a68a77b24d61f32bf4b2))
* **workflow:** name every node failure by its own class ([45ee185](https://github.com/google/adk-kotlin/commit/45ee1850d4449e857908118168a0f52756e72b6b))
* **workflow:** read message text on Java String ports ([b9ce132](https://github.com/google/adk-kotlin/commit/b9ce13285052e4dbdb2d6709b0c91100aa11c333))
* **workflow:** run Java FunctionNode bodies on a dispatcher for blocking work ([9060bc5](https://github.com/google/adk-kotlin/commit/9060bc5bb199962353f2e4f306dd25fd0eca2fe2))
* **workflow:** trace workflows and nodes as invoke_workflow and invoke_node spans ([e82b358](https://github.com/google/adk-kotlin/commit/e82b358561be70f6ea6a7063d5b32e3278a2ab6d))


### Bug Fixes

* **a2a:** carry file names and media control fields over A2A ([c3c003f](https://github.com/google/adk-kotlin/commit/c3c003f28dbc0bb08bb4a95f833b128db3389c8d))
* **a2a:** give the merged and no-parts events their branch ([8ce1941](https://github.com/google/adk-kotlin/commit/8ce1941fbea16d56d37dacd17f3706b44edd1650))
* **a2a:** keep the context of a message reply ([1a25e31](https://github.com/google/adk-kotlin/commit/1a25e31c6ad5473ec0ff0e86c730fe83f1fd271d))
* **a2a:** let the app answer a remote task that asks for input ([10344ab](https://github.com/google/adk-kotlin/commit/10344ab3c7f902e671d237911d809036fc3c0cec))
* **a2a:** record a failed request to the remote agent ([5c69f45](https://github.com/google/adk-kotlin/commit/5c69f45320a73137241105f2a0f3393b3ef9c750))
* **a2a:** record task and context ids under ADK Python's keys ([ac0d2e7](https://github.com/google/adk-kotlin/commit/ac0d2e76caf30b8d42ec662d00ef2fa72cccd74d))
* **a2a:** record the A2A request and response as objects ([e07a121](https://github.com/google/adk-kotlin/commit/e07a121c3f318d801d45824620d670593c07375b))
* **a2a:** record the A2A response on merged streaming events ([d004360](https://github.com/google/adk-kotlin/commit/d004360cd32d1a3932e58e546d07d0692a33836c))
* **a2a:** resume a paused remote task on a plain-text reply ([cacfc7f](https://github.com/google/adk-kotlin/commit/cacfc7f7ecec66856cc1d8123d630c9612732add))
* **a2a:** send untyped data parts back as data parts with their metadata ([05e6155](https://github.com/google/adk-kotlin/commit/05e6155ce21ca7d7a1a3dd070518d0041fd29030))
* **a2a:** stop failing the run when a remote request fails ([4e07889](https://github.com/google/adk-kotlin/commit/4e0788965b0cbb8f64c2129af3a2fbbd0b993cb0))
* **a2a:** treat a finished remote task's output as its final response ([781d183](https://github.com/google/adk-kotlin/commit/781d1838bf634221b657b8d5a2efbd93241f0aa8))
* accept null optional fields in set_model_response arguments ([619ae29](https://github.com/google/adk-kotlin/commit/619ae296afba924d6944560f80c8e866a69387ff))
* accept whole-number doubles for integer schema fields ([5a5819e](https://github.com/google/adk-kotlin/commit/5a5819e41b936564a69cc9346425933168f86ce2))
* **agents:** make ParallelAgent sub-agents see their own earlier events ([e83085d](https://github.com/google/adk-kotlin/commit/e83085deeea10117c58bd298a1ff3b5ab757c094))
* assemble streamed function call arguments with array indices ([b430dcb](https://github.com/google/adk-kotlin/commit/b430dcba22f26c59d3db8e65ba19be15dc30724c))
* carry code execution parts through A2A and agent history ([544489e](https://github.com/google/adk-kotlin/commit/544489ec10295cca4f52dd01e0aa56fd61edceae))
* carry thought flags and thought signatures over A2A ([2809a83](https://github.com/google/adk-kotlin/commit/2809a837752644f3720eaa759d2cb5144ba1a84e))
* contain skill names to the skills directory ([d0fc0ad](https://github.com/google/adk-kotlin/commit/d0fc0adcaa830acf0f7586629286e47a16ec7a46))
* convert tool call and response parts to and from A2A ([8f242e2](https://github.com/google/adk-kotlin/commit/8f242e27a4e503d276b530334c69873a45779974))
* declare set_model_response parameters as an object ([d442ce1](https://github.com/google/adk-kotlin/commit/d442ce11932fcfa5722e7fb3f60f64dfbc24190e))
* downgrade kotlinx-coroutines to 1.10.2 and Ktor to 3.4.3 ([db97db5](https://github.com/google/adk-kotlin/commit/db97db5e3992ed531f3fa41b0be8ef4880191ca7))
* end the run when a blocking remote call returns ([47be658](https://github.com/google/adk-kotlin/commit/47be658ea3f27cf30eaacd2830e3191c3209d411))
* fail a Flow tool call outside a live run ([7d7f458](https://github.com/google/adk-kotlin/commit/7d7f458893ab9b4e6bea035a6a89b0ce798e1058))
* fix replay branches and delegated outputs on resume ([5f697a6](https://github.com/google/adk-kotlin/commit/5f697a631d3cab4105f4629692c3e9d329be56b0))
* **interop:** let Java publisher agents and nodes see state set by their earlier events ([e8933d0](https://github.com/google/adk-kotlin/commit/e8933d00e702ece01d35b9923ecc5e76a1da63cf))
* keep credentials out of requests to remote agents ([cab085a](https://github.com/google/adk-kotlin/commit/cab085a08d54c80a8af7b469641e2ee464138889))
* keep the caller's context in background coroutines ([27868ff](https://github.com/google/adk-kotlin/commit/27868ff8b6bd907e7ece8240f37d7b2e703b1e8e))
* keep whitespace-only text in the LLM context ([299ed66](https://github.com/google/adk-kotlin/commit/299ed66f0ba46910f4ea582b400180dd66079f1b))
* leave part metadata out of Vertex AI requests ([07689c6](https://github.com/google/adk-kotlin/commit/07689c6ab9353788c2bcc0eda1a3c64183142cd6))
* **live:** store a queued typed turn when the run stops right after an answer ([45899af](https://github.com/google/adk-kotlin/commit/45899af5b9763703a543c76f2b96edb159cc1f1b))
* **live:** store each answer before the next queued input ([f3bd87c](https://github.com/google/adk-kotlin/commit/f3bd87c540f9abbaca8b6bff955c842c7af183c3))
* **live:** word streaming-tool warnings as in ADK Python ([c0a1e05](https://github.com/google/adk-kotlin/commit/c0a1e05de788de62ee1bf895f92cf54816e5f4a6))
* load artifacts from all parallel tool responses ([61b471d](https://github.com/google/adk-kotlin/commit/61b471d5429fa44c85c7a36a858e4c216b79b428))
* pair reused tool call IDs by occurrence during compaction and history rewrite ([553dd47](https://github.com/google/adk-kotlin/commit/553dd4740e34df8a67ec3b56b83a50c8f6781d1e))
* **plugins:** leave private keys out of DebugLoggingPlugin output ([8274fd5](https://github.com/google/adk-kotlin/commit/8274fd5ba1121bde41f971dedc457db6d682c21b))
* **processor:** name every missing @Tool argument, worded as in ADK Python ([9c55bcf](https://github.com/google/adk-kotlin/commit/9c55bcf368e8085b62c6e94ed76913198ae70857))
* propagate non-404 GCS listing errors ([7ef30ff](https://github.com/google/adk-kotlin/commit/7ef30ff8d841d801145db5e85002504bc533ef6c))
* relay only the parts ADK Python relays from other agents' events ([ab2d83c](https://github.com/google/adk-kotlin/commit/ab2d83c767ca8225d581dd03e376b940d5244724))
* rerun a resumed workflow agent only for a reply meant for it ([925d87f](https://github.com/google/adk-kotlin/commit/925d87f6a60b858c4429d70019d45ad335acef3e))
* return set_model_response validation errors to the model ([a0dde7f](https://github.com/google/adk-kotlin/commit/a0dde7f7f74bc16153c7cd3886145a252e623a83))
* run agents off the Ktor call thread ([ad1961d](https://github.com/google/adk-kotlin/commit/ad1961d37a067f348231035d927ac1d908e032b8))
* **runners:** make every message a user turn and keep user content on resume ([970e62d](https://github.com/google/adk-kotlin/commit/970e62d2f209c14e80f03525a9ec3257deca43f5))
* send Claude only the current turn's thinking blocks ([9e83a53](https://github.com/google/adk-kotlin/commit/9e83a533d69c69eb36eeabf3c912b6693d167e7d))
* serialize longRunningToolIds as a sorted list ([7fd87c8](https://github.com/google/adk-kotlin/commit/7fd87c8fc0e55d123cd13bf35302017255d988fe))
* skip agent after-tool callbacks when a plugin replaces the result ([4b97cd0](https://github.com/google/adk-kotlin/commit/4b97cd0941e07afbe7df24d39b0ec26b980b5f10))
* **spring-ai:** report cached prompt tokens in usage metadata ([7b5abf0](https://github.com/google/adk-kotlin/commit/7b5abf0eed8bb892de05e0e678a7c41bbbec4488))
* **telemetry:** keep a shell agent's sub-agents under its span ([80e6dd4](https://github.com/google/adk-kotlin/commit/80e6dd44fa8c25535d60dd0a95276297e7b426bf))
* **telemetry:** keep model calls after a tool under their agent span ([8a49f71](https://github.com/google/adk-kotlin/commit/8a49f710c0541342ba4bc7c3cbb7eb15732ef67b))
* **telemetry:** keep the caller's span current while it collects events ([c126c78](https://github.com/google/adk-kotlin/commit/c126c78f00e926e6a771cb6ecc6292d0eb4eb5c3))
* **telemetry:** leave thought signatures and inline media out of model-call traces ([2ee7361](https://github.com/google/adk-kotlin/commit/2ee73610ace6dcc3d72e54ea34b61220ae8b1096))
* **telemetry:** mark a tool's reported failure on its execute_tool span ([94038f9](https://github.com/google/adk-kotlin/commit/94038f9805227223d5ed1ddf5c6ba89bda452b91))
* **telemetry:** match Python's schema v1 span attributes ([53e4d85](https://github.com/google/adk-kotlin/commit/53e4d85f12c06ac3e7850a007fa5fee127edb874))
* **telemetry:** record a recovered model failure only on generate_content ([534a78a](https://github.com/google/adk-kotlin/commit/534a78ace96b05efc481fdb3cdc89ca661b3f0cf))
* **telemetry:** run callbacks inside the span they observe ([e199792](https://github.com/google/adk-kotlin/commit/e1997927a131eb121d80829d4e7e31231b0be2e0))
* **tools:** return a failed wrapped agent's error message from AgentTool ([f641e0b](https://github.com/google/adk-kotlin/commit/f641e0b6730b28bbc126571e69ebe8c301038b0c))
* use set_model_response on the Gemini API and for Vertex AI models that fail in JSON mode ([3ecdde3](https://github.com/google/adk-kotlin/commit/3ecdde370929240d2571b3182aaa5ec2455f8672))
* **webserver:** answer 404 for runs on a session that does not exist ([462ed14](https://github.com/google/adk-kotlin/commit/462ed1443a783020e80bea24285fb3232e515d83))
* **webserver:** reject remote peers, rebound hosts, and untrusted origins ([b580447](https://github.com/google/adk-kotlin/commit/b58044779e27c9c34854eda4a6a4e04099f2a0ec))
* **webserver:** serve artifact versions by path ([dd48efa](https://github.com/google/adk-kotlin/commit/dd48efa534a3d2e6a032eb322b94f3e2485d7a31))
* **webserver:** show runs without a model call in the session trace view ([968852e](https://github.com/google/adk-kotlin/commit/968852ec12b3ccc426e72a10ad5a3319124f3739))
* **workflow:** give a tool node's rerun tool its resume inputs ([649a705](https://github.com/google/adk-kotlin/commit/649a7059ce1f473c698086f2aba793b267997432))
* **workflow:** keep a node waiting on an interrupt it raises again ([4658fb6](https://github.com/google/adk-kotlin/commit/4658fb6918558055d7dd621939638b5073f71eaa))
* **workflow:** keep an LlmAgent node's history after an earlier node's interrupt ([c0ae040](https://github.com/google/adk-kotlin/commit/c0ae0401be69b7eab52a2f2d0b0f3a8bdab0d582))
* **workflow:** list no associated events on a failed node attempt ([f051336](https://github.com/google/adk-kotlin/commit/f0513369da2099f4d66e77dd1ae88adb615481c0))
* **workflow:** pause a tool node when its tool asks for confirmation ([5210ea0](https://github.com/google/adk-kotlin/commit/5210ea0d289a34c006bff699d5ecd977cc8b9723))
* **workflow:** read Java enums and booleans written as numbers ([0cdde71](https://github.com/google/adk-kotlin/commit/0cdde7133dd562f4624d412335f5db96a395d739))
* **workflow:** skip the state schema for keys with a colon ([421718c](https://github.com/google/adk-kotlin/commit/421718cf0849e00880654d6bda16d2d4544c387d))
* wrap non-object output schemas for set_model_response ([2cd2ef9](https://github.com/google/adk-kotlin/commit/2cd2ef91675ede157a90beb08146229f2bca8463))


### Documentation

* **examples:** add a classifier node workflow sample ([8fbbaf9](https://github.com/google/adk-kotlin/commit/8fbbaf96ec4d42fa550bd167d54a0b32600be63d))
* **examples:** add a voice demo in Kotlin and Java ([f7386a6](https://github.com/google/adk-kotlin/commit/f7386a6aa5c6f75a85b8db83edeed684f878014e))
* **examples:** add the PCM format and a bounded device open in Kotlin and Java ([e665796](https://github.com/google/adk-kotlin/commit/e66579634f6a12630e1ac1e31ef6953aff4f5a01))
* **examples:** align the Java workflow twins with their Kotlin examples ([d4c9be3](https://github.com/google/adk-kotlin/commit/d4c9be351d12af9a3d600a69300a27b3220d38e7))
* **examples:** capture microphone audio in Kotlin and Java ([6b2fba3](https://github.com/google/adk-kotlin/commit/6b2fba34f54394683804b890a770461b0d1cdb15))
* **examples:** fix workflow example behavior and comments ([f1433c6](https://github.com/google/adk-kotlin/commit/f1433c6fd76046b8679b01e45c0bc29b74913b33))
* **examples:** fix workflow example comments ([7bc125d](https://github.com/google/adk-kotlin/commit/7bc125dee60bc43ea8eb27c25c1c7a07c1a099b4))
* **examples:** open the workflow examples with their graph ([6c54b6d](https://github.com/google/adk-kotlin/commit/6c54b6dd98698931a3c57e15b7a312b8b1f1b49d))
* **examples:** pass agent answers between workflow nodes ([7d8a75b](https://github.com/google/adk-kotlin/commit/7d8a75b5b12f9d6a2c0bbfc914674724c95b14cd))
* **examples:** pass the user's request to single-turn agent nodes through state ([2733258](https://github.com/google/adk-kotlin/commit/2733258a843784414cf09a9fd01ca060ad1521f1))
* **examples:** play the model's voice in Kotlin and Java ([0c04f5b](https://github.com/google/adk-kotlin/commit/0c04f5b97593f5928044ca572e1fa223b3354f9b))
* **examples:** port the agent_in_workflow and input_output_schema samples ([26feef0](https://github.com/google/adk-kotlin/commit/26feef0ed9d16f078002c2db664cd1e37ace85b8))
* **examples:** port the dynamic_nodes, dynamic_fan_out_fan_in and use_as_output samples ([f55d84b](https://github.com/google/adk-kotlin/commit/f55d84b5369fcfcacf6f8a6d655e5468df090b2d))
* **examples:** port the fan_out_fan_in, parallel_worker and request_input_advanced samples ([9b00ef0](https://github.com/google/adk-kotlin/commit/9b00ef083638f6cb8aa5238cdf3522e70537e9c3))
* **examples:** port the request_input and request_input_rerun workflow samples ([b961c9e](https://github.com/google/adk-kotlin/commit/b961c9e4aa50c79dbf4c17d870ab5629424a5e49))
* **examples:** port the sequence, route and loop workflow samples ([336add2](https://github.com/google/adk-kotlin/commit/336add2554be275940eb7c2b409e9f24e5741d7f))
* **examples:** port the task_sub_agent and single_turn_sub_agent samples ([80157fb](https://github.com/google/adk-kotlin/commit/80157fb80449dc3f6994f2298d3cc5874b7fe17e))
* **examples:** read the user's message as text in three workflow examples ([b557afb](https://github.com/google/adk-kotlin/commit/b557afb8054d829cfc9412206a6101160deb0ad2))
* **examples:** serve a live agent to the dev UI in Kotlin and Java ([a690ae1](https://github.com/google/adk-kotlin/commit/a690ae19e374f7631baad904a3eb23d7ed16efb0))
* **examples:** show the reject and decline paths in workflow demos ([00fe0fa](https://github.com/google/adk-kotlin/commit/00fe0fa35bfd3c83c0a60a0ccda161ca3db79e89))
* **firebase:** use the Agent Platform backend in examples and integration tests ([11d6139](https://github.com/google/adk-kotlin/commit/11d613945b1600ae307061d47480949d0e336826))
* port the Spring Boot WebFlux order-support service to Java ([223dcbb](https://github.com/google/adk-kotlin/commit/223dcbb3b7cdda12bcabf72afaa4da235b06597b))

## [1.5.0](https://github.com/google/adk-kotlin/compare/v1.4.0...v1.5.0) (2026-10-28)


### Features

* add `CHAT` and `SINGLE_TURN` modes to `LlmAgent` ([cefb13b](https://github.com/google/adk-kotlin/commit/cefb13b85ecfc07297765a52cb11057a2f85d5c7))
* add `TASK` mode to `LlmAgent` ([8dc2f62](https://github.com/google/adk-kotlin/commit/8dc2f62ee4ea6323713f2833e2acbfa2c0fb1958))
* add CompletableFuture wrappers for the session, artifact, and memory services ([2f50281](https://github.com/google/adk-kotlin/commit/2f502817381be4cb1ca152ad6b221eeeb45f7dc3))
* add isolation scopes for agents ([7bc2057](https://github.com/google/adk-kotlin/commit/7bc2057b724e6d9e7c220ce415a7c8fea1339126))
* add NodeInfo.name, runId, and parentRunId, and Event.nodeName ([408f038](https://github.com/google/adk-kotlin/commit/408f0386f24fd9079ae3abb86d94868bc6d95957))
* add parallel worker fan-out to workflow nodes ([282c68a](https://github.com/google/adk-kotlin/commit/282c68ad8f80f56acd68177bd4b85bd707cac9cd))
* **auth:** add an internal serializer for API key and HTTP credentials ([a8ee84c](https://github.com/google/adk-kotlin/commit/a8ee84c5fdb0720e05217cbe6acf69c28486fcc8))
* **auth:** add AuthConfig ([c01be47](https://github.com/google/adk-kotlin/commit/c01be471d16242ebce053b6fab0fa8c3248083bc))
* **auth:** add AuthScheme with API key and HTTP schemes ([855aed0](https://github.com/google/adk-kotlin/commit/855aed0db3ef39afae32afdb961f4adc9c496205))
* **auth:** add EventActions.requestedAuthConfigs ([9a43913](https://github.com/google/adk-kotlin/commit/9a4391387e33bc730e5961e259b03e88d3caaeb8))
* **auth:** add the OAuth2 scheme ([68d89e7](https://github.com/google/adk-kotlin/commit/68d89e7374b93caabe73d9635afc422b642da446))
* **auth:** add the OpenID Connect schemes ([d93eb79](https://github.com/google/adk-kotlin/commit/d93eb795fc8358052190e6f4e2801e3391933845))
* **auth:** derive a credential key when none is given ([3855a99](https://github.com/google/adk-kotlin/commit/3855a99913f66f9749c1e7dc5ea5246bacefa892))
* Expand BigQueryAgentAnalyticsPlugin to support full agent execution lifecycle logging ([0ba6825](https://github.com/google/adk-kotlin/commit/0ba6825a8b05801c97b327be900f0a3e3f4fb59c))
* **firebase:** bump Firebase BOM to 35.0.2 (firebase-ai 18.0.0) and add ADK usage label ([4426528](https://github.com/google/adk-kotlin/commit/4426528d4f7b0fdbb2c789bc2f9498168a81b46f))
* follow `transfer_to_agent` handoffs as workflow nodes ([8058f6d](https://github.com/google/adk-kotlin/commit/8058f6d445f62968d4a35781dd82437218eede73))
* keep a node agent's history to its own node path ([7e4ee2d](https://github.com/google/adk-kotlin/commit/7e4ee2dd446b1e38b53b2d392199e073206b25d3))
* let a typed node ask the user to approve a run ([b565666](https://github.com/google/adk-kotlin/commit/b565666ebd145cde83fe2abbabb662f305a561b4))
* let a typed workflow node body ask for human input with requestInput ([af8ad2c](https://github.com/google/adk-kotlin/commit/af8ad2c02bec0b1eeeb38b255b892b8b83a97984))
* **live:** add RunConfig.saveLiveBlob to record live audio as artifacts ([29694fa](https://github.com/google/adk-kotlin/commit/29694fa80641c2798b1d6bf4a1b7e90fbc38e27b))
* **live:** add Runner.runLive, the public entrypoint ([79396fa](https://github.com/google/adk-kotlin/commit/79396fa1a3c4a979a9b95cdb26b26d013321de6e))
* **live:** decode live client frames and encode live events ([d8ef5d8](https://github.com/google/adk-kotlin/commit/d8ef5d84d950bc84fdde92f0be21f09c3fd37af3))
* **live:** deliver a streaming tool's Events to the caller only ([0ee2f30](https://github.com/google/adk-kotlin/commit/0ee2f30befc547ff898d046ea70efc885b22987c))
* **live:** persist user turns and resume live runs across connections ([f18c62c](https://github.com/google/adk-kotlin/commit/f18c62cc929e20af5726e3bd8c0fce3ab61e0cdc))
* **live:** record a final answer for each stream that ends ([ec60fae](https://github.com/google/adk-kotlin/commit/ec60faea47fd3d4c57bd00d8d0663f8d432ba278))
* **live:** run SequentialAgent in live mode ([c65cc1b](https://github.com/google/adk-kotlin/commit/c65cc1bc137fe247839500f34bda6b3e2efc0891))
* **live:** stop a streaming tool when the model calls stop_streaming ([ae938af](https://github.com/google/adk-kotlin/commit/ae938afc1b157db5184e2ed40f4fcb9f2de8afd9))
* **live:** stream a repeated tool call once ([0355356](https://github.com/google/adk-kotlin/commit/0355356e47e2a622212f4f6abb2ae5dfd3bcd9b8))
* **live:** stream a run to Java with PublisherRunner.runLive ([bc40fdd](https://github.com/google/adk-kotlin/commit/bc40fddea3ee68915fc634aaa4bb9ab487f1823a))
* **live:** stream results from tools that return a Flow ([3f1afd0](https://github.com/google/adk-kotlin/commit/3f1afd0c0be8d3cbb511519af3cc2dd1fa2dd456))
* **live:** support transfer_to_agent in live runs ([2a087fd](https://github.com/google/adk-kotlin/commit/2a087fd1e9c7622bf96b026ad70f4472e4c39b14))
* move BigQuery agent analytics to its own integrations-bigquery module ([5383188](https://github.com/google/adk-kotlin/commit/5383188b7029e9da066b2607f95e1584e927c831))
* reject a workflow node output that has no JSON form at the node ([c40cc40](https://github.com/google/adk-kotlin/commit/c40cc409e127b6011e42106c26a32e5cc82769e8))
* replay finished workflow children when a node retries ([7b26476](https://github.com/google/adk-kotlin/commit/7b2647603dc0c9f27e2103cbdfbc51de3602d141))
* run a parentless `LlmAgent` workflow node as a single turn ([ae85023](https://github.com/google/adk-kotlin/commit/ae850232f9249d5f6a2494242bba6b6dd2c20c46))
* run a root `LlmAgent` passed as a node as a workflow node ([7c696c4](https://github.com/google/adk-kotlin/commit/7c696c41d48fb99ae47340d7ffaf82373980daf2))
* run a single-turn `LlmAgent` node without history by default ([d6559ae](https://github.com/google/adk-kotlin/commit/d6559ae9c6d93e97004a31b9c34d969293e9b336))
* **schema:** read schema values as JSON and check schema compatibility ([e7e9541](https://github.com/google/adk-kotlin/commit/e7e9541dfcfa73d98c809fbbfa8f6e95a1b9278c))
* **sessions:** add an optional read cache to BufferedSessionService ([34f0016](https://github.com/google/adk-kotlin/commit/34f001672c6d89614875bd66b711cc6a6611d930))
* **sessions:** add BufferedSessionService to persist session writes in the background ([1fc0124](https://github.com/google/adk-kotlin/commit/1fc01247a9a19c73b2122f96431142c48300a978))
* typed workflow node outputs travel as JSON, with Context.setOutput ([8b21add](https://github.com/google/adk-kotlin/commit/8b21add4ed3e992254b1502ddb0d52c6695d9762))
* **types:** add Schema.additionalProperties ([5381372](https://github.com/google/adk-kotlin/commit/538137200eae4db55327cec1fada1efb2eec8920))
* **workflow:** check workflow edges by assignability ([f5c25d9](https://github.com/google/adk-kotlin/commit/f5c25d957bf0463df5a4174fc0de804322287288))
* **workflow:** hand on the checked value of custom node, join, workflow and state schemas ([a13dd8d](https://github.com/google/adk-kotlin/commit/a13dd8d74ab50d586bd2aff22c960493d6026a92))
* **workflow:** Java interop for FunctionNode ([1955435](https://github.com/google/adk-kotlin/commit/19554358f3e963f3a49505327ad255464e8c1087))
* **workflow:** make a returned Content a function node's output and reject other output paths ([32a7482](https://github.com/google/adk-kotlin/commit/32a7482a98bf19292953e577f5118b88a3ce7cf7))
* **workflow:** read resume answers as JSON ([5c07112](https://github.com/google/adk-kotlin/commit/5c071121bc7d254d28ec4d229d197866b71a61d0))
* **workflow:** read typed node ports as JSON with quoted literals only ([9a03757](https://github.com/google/adk-kotlin/commit/9a037572587e08a11e76b610ef73bbfd407dbf46))


### Bug Fixes

* bump google-genai-kotlin to 1.7.0 ([69f6096](https://github.com/google/adk-kotlin/commit/69f6096ed40f6625c8ed913209baf5bd6436f8b4))
* bump LiteRT-LM to 0.16.1 and support 0.15 through 0.18.1 ([60c4527](https://github.com/google/adk-kotlin/commit/60c4527fd6124e4a91f5e1ddd453b4e1c89ff6b1))
* drop a delegating node's own output, as adk-python does ([445f3a1](https://github.com/google/adk-kotlin/commit/445f3a1f8537ceacc9a37d24ab0c547cba49f8df))
* extend tracking headers on Vertex AI OpenAI-compatible and Claude calls ([7e60b20](https://github.com/google/adk-kotlin/commit/7e60b2019987bc011b5a335fff12343bcdd75731))
* fail Chat Completions streams cut mid-body ([2924f6f](https://github.com/google/adk-kotlin/commit/2924f6fbce88db1d12259086dcda46098554d28e))
* hold the retry limit when another callback answers the error ([d89b915](https://github.com/google/adk-kotlin/commit/d89b915eca0d8d771d36bfe32a0981daa3504768))
* keep a function response out of a paused task's scope ([60bedcd](https://github.com/google/adk-kotlin/commit/60bedcdada080ef1413bbd388d0e1e708891a975))
* keep model output out of LlmAgent's outputSchema mismatch log ([bd056b2](https://github.com/google/adk-kotlin/commit/bd056b2a7d4d4c05a14735688a9bf8c477b6d96c))
* keep temp: state for the rest of an invocation in workflows ([a995844](https://github.com/google/adk-kotlin/commit/a99584486f4db51f0715dae18d6a89f05701da47))
* **live:** run before-model callbacks on speech before after-model callbacks can transfer ([ec8c9a1](https://github.com/google/adk-kotlin/commit/ec8c9a13eeaf3ba2c829d874ba7dbed22c80ac6e))
* **live:** screen the user's speech before any tool call runs ([b55f16d](https://github.com/google/adk-kotlin/commit/b55f16d7b8167c77d804b36150908bd43c321d2c))
* **live:** start no stream answered alongside a handover ([d595404](https://github.com/google/adk-kotlin/commit/d595404fc5928428e15fdec3b8155e0c07b73f99))
* make the experimental Workflow.runAsync internal so workflows run only through a Runner ([d9dfe23](https://github.com/google/adk-kotlin/commit/d9dfe230822cd6cc5aa5fd93ad8979c349735bce))
* never retry a WorkflowConfigurationException ([7b80a90](https://github.com/google/adk-kotlin/commit/7b80a90d7b58a3f35d6dae60a14471c9ea53e688))
* omit caller values from artifact and Vertex AI session errors ([a1eff64](https://github.com/google/adk-kotlin/commit/a1eff643a8ad896b4544ce4d9cf4c4292be0a9b6))
* pass an explicit cause to SendChannel.close for coroutines before 1.11 ([39856c3](https://github.com/google/adk-kotlin/commit/39856c34e47b607134ed7943c407c992f53b8576))
* reject agent names that can't be node names when they run as nodes ([3020978](https://github.com/google/adk-kotlin/commit/3020978ad14ecbc8198db337a78a17e8978e84a2))
* reject routing-map entries started after the routing map is built ([c6b8393](https://github.com/google/adk-kotlin/commit/c6b8393da722a840ce0f7109953c43872760052a))
* restrict transfer_to_agent to sub-agents, parent, and peers ([70b9409](https://github.com/google/adk-kotlin/commit/70b9409cb132ea09b2b66f6f587ee4133855accf))
* resume paused peer and parent transfer targets ([9284fea](https://github.com/google/adk-kotlin/commit/9284fea89ad9dc35c70f0c282b1395eebf88e8af))
* run afterRun when the caller stops collecting early ([1fdb56a](https://github.com/google/adk-kotlin/commit/1fdb56a6b27c95831f1f6e02e18e7542724e2c36))
* run Vertex AI session and memory services on Ktor's OkHttp engine ([9897bab](https://github.com/google/adk-kotlin/commit/9897bab39f0840a97fd1561b1a9fc6c5b78f5dba))
* send one ADK tag and one Kotlin tag on every Gemini request ([a9011cb](https://github.com/google/adk-kotlin/commit/a9011cb3900a25594bafca5fca5d853690859b0d))
* **sessions:** complete buffered writes in order when BufferedSessionService stops ([68ce04d](https://github.com/google/adk-kotlin/commit/68ce04dac10281cf582416d7f1bf2d1af08bac47))
* **workflow:** report every input decode failure as a validation error ([da251da](https://github.com/google/adk-kotlin/commit/da251da9c0c0b958bdd171940ec9a839e1ff533e))


### Documentation

* add a Spring Boot WebFlux order-support service in Kotlin ([158d70b](https://github.com/google/adk-kotlin/commit/158d70b13d04069d72817389ff39af9447134161))
* **examples:** add a BufferedSessionService example ([1e4c074](https://github.com/google/adk-kotlin/commit/1e4c074570eda01a18781c2d30e646468a328a50))
* **examples:** add an example for the read cache of BufferedSessionService ([34d90e3](https://github.com/google/adk-kotlin/commit/34d90e3aee88ce05bf18f96552fbd76934597633))
* run Gemini on Vertex AI with gemini-3.8-flash ([7d9248f](https://github.com/google/adk-kotlin/commit/7d9248f6a8ef5aad6149d3bb12f762652b2af598))

## [1.4.0](https://github.com/google/adk-kotlin/compare/v1.3.0...v1.4.0) (2026-10-14)


### Features

* accept workflow node groups as varargs in the edges builder ([5578be3](https://github.com/google/adk-kotlin/commit/5578be3300f194c11f94ce45b0795128e0c52822))
* add a Kotlin DSL for building workflow graphs ([1feff45](https://github.com/google/adk-kotlin/commit/1feff451944f92ca5c383c8f2ab9f1f3b855c85d))
* add Anthropic Claude model backend ([4e07995](https://github.com/google/adk-kotlin/commit/4e0799598a57f2fd991580f4022b6985a44a8f25))
* add chain(...) to the workflow edges DSL, and Kotlin workflow graph examples including ports of adk-python's workflow samples ([5f72bb8](https://github.com/google/adk-kotlin/commit/5f72bb8659e6b0c7d8e31e7412a70e1e101a3fce))
* add Chat Completions model backend ([af736a7](https://github.com/google/adk-kotlin/commit/af736a7410275b2b5bc62f41680dd5c2a9de6331))
* add dynamic node dispatch via Context.runNode to workflows ([cffe728](https://github.com/google/adk-kotlin/commit/cffe728f67541774237fb385e3a4e04915de40aa))
* add Environment interface ([762da2f](https://github.com/google/adk-kotlin/commit/762da2f31fe5c19ec330e11ca88076f4621a01f4))
* add EnvironmentToolset for file I/O and command execution ([240e28b](https://github.com/google/adk-kotlin/commit/240e28b1c7e283a680b861a137db6d5019edc16f))
* add extended thinking, image input, prompt caching, and structured output to Claude ([5046161](https://github.com/google/adk-kotlin/commit/504616150a0bef7399b38a1301f81401b8799117))
* add FinishReason.TOO_MANY_TOOL_CALLS ([8ac466b](https://github.com/google/adk-kotlin/commit/8ac466b778eaa06d35c3965e5e64ae4063f969f2))
* add FunctionNode and the node(...) factory for typed workflow steps ([d6ab0e3](https://github.com/google/adk-kotlin/commit/d6ab0e33aba5631934d1acd8c4b4405cf4294946))
* add GlobalInstructionPlugin to give every agent an app-wide instruction ([ea17a82](https://github.com/google/adk-kotlin/commit/ea17a826442b74c61f6e854d3c7e2fa1b8ea4958))
* add Java ports of the workflow graph examples ([cc23c02](https://github.com/google/adk-kotlin/commit/cc23c029514cbf523fbe25413dee45c75c8137b4))
* add JVM LocalEnvironment implementation ([94a6dbe](https://github.com/google/adk-kotlin/commit/94a6dbe7071ef18b95b0bc118a9c75f959d18b97))
* add parallelNode workflow nodes that fan out over list inputs ([a86f913](https://github.com/google/adk-kotlin/commit/a86f9137b48607f94a91c6634a48feffbfa6b763))
* add ReflectAndRetryToolPlugin to retry failed tool calls with reflection guidance ([081ea5d](https://github.com/google/adk-kotlin/commit/081ea5d97ecdd17843b641b12236eaa3bb62bb82))
* add resume, rehydration, and human-in-the-loop input to workflows ([d454827](https://github.com/google/adk-kotlin/commit/d4548273afaba0575237a995d2e5fc770ccb835f))
* add SaveFilesAsArtifactsPlugin to save uploaded files as artifacts ([040f602](https://github.com/google/adk-kotlin/commit/040f602d9f520fbf0e2d4f8082c87b232308cea7))
* add Vertex AI backend for the Claude model ([0f4ef3b](https://github.com/google/adk-kotlin/commit/0f4ef3b80f11bdbe2a5db7221980bf353af41c85))
* **auth:** add AuthCredential with API key and HTTP credentials ([32b78f6](https://github.com/google/adk-kotlin/commit/32b78f6ab2235233df69b71ff9c4634b12646396))
* **auth:** add Secret and the experimental auth opt-in annotations ([a24edbc](https://github.com/google/adk-kotlin/commit/a24edbc94eca48df454839399966eac50a3fb27c))
* **auth:** add the OAuth2 credential ([e878e5c](https://github.com/google/adk-kotlin/commit/e878e5cfe281ec6f58409980af5cc0a1adccdb95))
* **auth:** add the service account credential ([83be43d](https://github.com/google/adk-kotlin/commit/83be43d819ea377434903aee61c168ab95f565cc))
* draw workflow graphs in the Dev UI ([7b5e4b4](https://github.com/google/adk-kotlin/commit/7b5e4b49c74850faa8a89f5b96e877f07ae1e3f1))
* **events:** add live session fields to Event ([20bdd4d](https://github.com/google/adk-kotlin/commit/20bdd4de28facd4308be8a442d8843b27dd5afea))
* infer workflow schemas from Kotlin types through their serializers, and persist Content in workflow outputs ([1ffee7f](https://github.com/google/adk-kotlin/commit/1ffee7fc729cf9cb187f3037a65671327849df2e))
* **live:** add a Java-interop builder for LiveRequest ([aefdbba](https://github.com/google/adk-kotlin/commit/aefdbba3afc0eea3a92165783156388d7a63a4cf))
* **live:** add live server fields to LlmResponse ([da3eb68](https://github.com/google/adk-kotlin/commit/da3eb68c6be46c459bdf3be1b6561aeebc738256))
* **live:** add the live connection interfaces and request queue ([6450f67](https://github.com/google/adk-kotlin/commit/6450f6756624e691e65e6b6ce7cf9945b13ccf5e))
* **live:** implement live connections on Gemini ([0015305](https://github.com/google/adk-kotlin/commit/0015305accba9f08fc1744b549c3bb64cc6350c9))
* **live:** let Java models implement live connections ([d6fbe1f](https://github.com/google/adk-kotlin/commit/d6fbe1fa55d46e1fa0cb13ea076f35426d01eac1))
* **live:** run a live conversation on an agent, from queue to caller's events ([9ddab7f](https://github.com/google/adk-kotlin/commit/9ddab7f594dda3ed23f679bbbb80139537b5b93c))
* **live:** trace live history seeding in a send_data span ([621a6ed](https://github.com/google/adk-kotlin/commit/621a6ed2bce28a52605f33c5661ff06c8a5164be))
* load apps, agents and workflows through the new AppLoader and InMemoryAppLoader; deprecate AgentLoader ([469288c](https://github.com/google/adk-kotlin/commit/469288c34a35d42e0aaf317a475d7771b0724238))
* make workflows, the edges DSL, node config and a Java node base class available to Java callers ([a973bdf](https://github.com/google/adk-kotlin/commit/a973bdfe80f9486d5751f186f71c14f7661b8c3a))
* **mcp:** add shared JVM and Android MCP toolset ([ff010b6](https://github.com/google/adk-kotlin/commit/ff010b6c06e9d9821738904d7f7ef4e910e27065))
* port adk-python's state, node_output and retry workflow samples, and build the workflow examples from function nodes ([1a9de8c](https://github.com/google/adk-kotlin/commit/1a9de8cbc8bc4a5f6c34cfdaeeb8f3fd7dc67905))
* **retry:** add RetryPolicy and ExponentialBackoff ([a8e5bb3](https://github.com/google/adk-kotlin/commit/a8e5bb30b0aa31becf0c88b1ded9903745804a6d))
* run skill scripts in an Environment via SkillToolset ([df8c670](https://github.com/google/adk-kotlin/commit/df8c670f94b6da5e111871a79afc502b1213501b))
* **runners:** flush buffered session writes before final responses and at the end of each run ([d49ead0](https://github.com/google/adk-kotlin/commit/d49ead0f4397c3fddeeeda94fb333fb6e54b8282))
* serve an app's structure, including workflow graphs, to the Dev UI ([fe051b4](https://github.com/google/adk-kotlin/commit/fe051b4767344bf38098cf3b66755bb1deb1b7eb))
* **sessions:** add OrderedEventWriter, which writes one session's events in order ([8731464](https://github.com/google/adk-kotlin/commit/87314645e5ed125ab2340b97fb424606d3afcba2))
* **sessions:** add SessionService.flush for services that buffer writes ([49dcf35](https://github.com/google/adk-kotlin/commit/49dcf350f32538f8bb153a42c0f37c8cd2566361))
* **sessions:** add SessionWriteBuffer, which buffers the writes of many sessions ([ffb8b5b](https://github.com/google/adk-kotlin/commit/ffb8b5beab2d310407330f911c5886df04c5d757))
* upgrade Ktor to 3.6.0 and google-genai-kotlin to 1.6.0 ([75619d3](https://github.com/google/adk-kotlin/commit/75619d3b9dcd085d5d6e54fbf88489b935d0f134))
* **webserver:** flush buffered session writes on shutdown and after seeding a session ([4035d0a](https://github.com/google/adk-kotlin/commit/4035d0a7340d5d2f88fc7700bb28fd4d3461fe46))
* **webserver:** refresh the bundled Development UI to adk-web 1.0.7 ([89c796c](https://github.com/google/adk-kotlin/commit/89c796cddfa12a2ca5513cb08c2afa55bf7692d4))
* **webserver:** serve the development endpoints under the /dev/apps prefix ([2808a6b](https://github.com/google/adk-kotlin/commit/2808a6b9ea913d769f07c48209f47ad4428d2aaa))


### Bug Fixes

* **a2a:** skip an unconvertible remote A2A part instead of failing the turn ([377d21b](https://github.com/google/adk-kotlin/commit/377d21b8544e1856ef7a9c8b90d5ce3b069e23b0))
* **agents:** route only model failures to onModelError ([9ed4244](https://github.com/google/adk-kotlin/commit/9ed4244fef52bfc30d6245cecb6f392a727f8283))
* apply edge styles in the event graph's DOT source ([043e3a1](https://github.com/google/adk-kotlin/commit/043e3a1f55196f968c61ac76643331e9786d8e81))
* close the tools of workflow nodes when a runner closes ([7bb7b7c](https://github.com/google/adk-kotlin/commit/7bb7b7c03ab8f869f9ede64b6d6c6c62a18d4cf9))
* **core:** keep an event's id when an onEvent plugin replaces it ([f899671](https://github.com/google/adk-kotlin/commit/f8996712ae402cb8f2bd3bc5c0a1368f9064ed16))
* emit events for model responses carrying only an error code or grounding metadata ([195cb88](https://github.com/google/adk-kotlin/commit/195cb88d4b804debc4e51a4b8d614c41cc581d4a))
* end a turn on set_model_response only when ADK's own tool validated it ([ba1a880](https://github.com/google/adk-kotlin/commit/ba1a8804304dff1398bbb0ea650eb313579e3b1d))
* honor workflow-context interrupts in runNode, validate run IDs on every dispatch path, and rename WorkflowConfigurationError to WorkflowConfigurationException ([d1c0a00](https://github.com/google/adk-kotlin/commit/d1c0a000df11f7a8d3a0447e0cbed29c2ccaf4e3))
* **mcp:** skip MCP server tools that reuse ADK's own tool names ([efbd4f7](https://github.com/google/adk-kotlin/commit/efbd4f762fd557d7ce9b31f2ad2edfe30e418fd6))
* reject the default route sentinel as a Route.Tag value ([3492476](https://github.com/google/adk-kotlin/commit/349247692aae2e569fc743a808018b0caff718ef))
* replay stored live transcriptions and narrate live events as context ([3ecb554](https://github.com/google/adk-kotlin/commit/3ecb554b6aafde366dd9c5d394af9b6e2749f147))
* resolve function responses to their invocation on workflow node roots ([a76dc4c](https://github.com/google/adk-kotlin/commit/a76dc4c9ef882f6265098092e5b40dcd179838dc))
* route a function response to the agent that issued the call, on its branch ([e63b67e](https://github.com/google/adk-kotlin/commit/e63b67e5d5e1c90439f8721a72e40df0a49bfa1a))
* run after-tool callbacks when a before-tool callback replaces the tool result ([92ac35f](https://github.com/google/adk-kotlin/commit/92ac35f7ba7364b32c899676ea71a896b861d369))
* stop losing event fields on Vertex AI session reloads ([c7a1ab9](https://github.com/google/adk-kotlin/commit/c7a1ab9df5db1c071f84e2a6565182ea965769f5))
* **workflow:** jitter RetryConfig delays once the backoff overflows ([9d8c0ea](https://github.com/google/adk-kotlin/commit/9d8c0eac04598c3c4ed77afd270b59f31e913046))
* **workflow:** keep a failed node's error when processing its error event fails ([6c69053](https://github.com/google/adk-kotlin/commit/6c690539a712440e1e7e2dc8645e22d81a0fd23c))


### Documentation

* codify backward-compatibility rules for public data classes ([0094a39](https://github.com/google/adk-kotlin/commit/0094a39fcb2eafb1192a9ba76cba68ddf33099be))

## [1.3.0](https://github.com/google/adk-kotlin/compare/v1.2.0...v1.3.0) (2026-10-02)


### Features

* **core:** add @ExperimentalLiveApi opt-in marker ([bd44d44](https://github.com/google/adk-kotlin/commit/bd44d44dcc54f86de7b1380314d57b8d5e1935c5))
* default Event.author to an empty string ([c6dfd80](https://github.com/google/adk-kotlin/commit/c6dfd808c1b2ad58596c175bae9a369ac657ad49))
* resume Gemini generations paused with a continuation token ([4247201](https://github.com/google/adk-kotlin/commit/424720157dbc61aa58e35d97d27c55cb35db3db9))
* retry transient failures in the clients Gemini builds ([d1146cc](https://github.com/google/adk-kotlin/commit/d1146cc99c407500a5c9aeebe9c174d1dd2f8ce7))


### Bug Fixes

* accept snake_case spellings for every EventActions property ([296ac5c](https://github.com/google/adk-kotlin/commit/296ac5c9f90400b9c9ed86f31b11a8ee664c32b4))
* **core:** keep one event id across the chunks of a streamed reply ([a320392](https://github.com/google/adk-kotlin/commit/a32039273cd6313c436509027f67833ed6e9df2f))
* keep a differently cased user turn out of the context cache ([4322839](https://github.com/google/adk-kotlin/commit/4322839cbd9cd835d8f77f1d1df0fde1a5e6cfbe))
* never send empty contents after applying a context cache ([5fb949c](https://github.com/google/adk-kotlin/commit/5fb949c35357e9582bacbe217635fdec10becb47))
* record the last emitted model event id on the call_llm span ([efd571b](https://github.com/google/adk-kotlin/commit/efd571b4700cf23ea82de78e5d0d4fc4f2a8b670))
* record the thinking level on the call_llm telemetry span ([9206972](https://github.com/google/adk-kotlin/commit/92069722a950b60a964179f12bdb23850aa9fe7e))
* use the server-reported context cache expiry ([6d9a622](https://github.com/google/adk-kotlin/commit/6d9a6223d6a8209e394c6ba68eba475f38503fb1))
* wrap ReflectiveTools results under "result" to match KSP @Tool tools ([87e1030](https://github.com/google/adk-kotlin/commit/87e10302055fd2a3f9de32bc542d97ab4bf7fd42))


### Reverts

* keep one generated id per streamed function call ([75b6298](https://github.com/google/adk-kotlin/commit/75b6298a9a6f748dba5de09482d902c987047a9f))

## [1.2.0](https://github.com/google/adk-kotlin/compare/v1.1.0...v1.2.0) (2026-09-28)


### Features

* accept a session initialization body when creating a session ([79d07e0](https://github.com/google/adk-kotlin/commit/79d07e07cb15b070a1cf39bfb6b07aa694ab9be1))
* accept Context as a @Tool injected parameter ([07f3d04](https://github.com/google/adk-kotlin/commit/07f3d046e35c5ee6c06483e8fb1b8c9f020a7507))
* accept snake_case and camelCase in web server request bodies ([94dcdd1](https://github.com/google/adk-kotlin/commit/94dcdd1353028b5a95aaf05dcbaafe9002cd7dd4))
* accept snake_case names and fractional-second timestamps when decoding events ([8500c42](https://github.com/google/adk-kotlin/commit/8500c428f10dfca3c4856d2cfa7259b60c2615e0))
* add a client-side Vertex AI RAG retrieval tool ([2ac2835](https://github.com/google/adk-kotlin/commit/2ac2835c40da3e611d65b70e7273638bfd74af68))
* add a setting for enforcing camelCase spelling for webserver ([0e9de9d](https://github.com/google/adk-kotlin/commit/0e9de9df494eea668bc1f7bdd540e21a0dec0e4b))
* add an identity processor that tells the model the agent's name ([894e56f](https://github.com/google/adk-kotlin/commit/894e56f7c6d532f88b8ea02ef0810b781431166a))
* add BaseTool.asNode to run a tool as a workflow node ([d74d83c](https://github.com/google/adk-kotlin/commit/d74d83c0ca8ce8d990b304267a268ca37502b23f))
* add input, output, and state schemas to workflow nodes ([bdf576c](https://github.com/google/adk-kotlin/commit/bdf576c67d155889fdea33a0d41333a3cf22c135))
* add JoinNode to join parallel workflow branches ([86b1a73](https://github.com/google/adk-kotlin/commit/86b1a73745b485a820d29d4d2abb06c4c3330bdc))
* add node retry policies and timeouts to the workflow engine ([084e102](https://github.com/google/adk-kotlin/commit/084e102db5a659ff677bbc3a5ce70cb64fc04ce8))
* add Spring AI ChatModel adapter (SpringAiModel) ([393919e](https://github.com/google/adk-kotlin/commit/393919ee362331cd55920d5d9ed8acb5542248d0))
* add Spring AI tool bridge (SpringAiTool) ([7834dd0](https://github.com/google/adk-kotlin/commit/7834dd0b1924f4a52f2b43a54c36e73b4f377c8e))
* add the experimental workflow graph structure ([5c3d97d](https://github.com/google/adk-kotlin/commit/5c3d97d55d0626bede38a6001e2a326ad6d068f3))
* add the experimental workflow scheduler and runtime ([3ee51c3](https://github.com/google/adk-kotlin/commit/3ee51c3be53333b412645feeb25440a214e10528))
* add the workflow single-node runner and node execution context ([c71629e](https://github.com/google/adk-kotlin/commit/c71629e55a336fa69310fe5cbe24b7be542bd5cf))
* add toBuilder() to data classes with Java builders ([db703e7](https://github.com/google/adk-kotlin/commit/db703e748247a01a3a1739f615cf9952c97fa36a))
* added agents.md and useful skill ([77623f7](https://github.com/google/adk-kotlin/commit/77623f75cbf96c884815ec961ac7f2c5b71dc33e))
* allow a Node to be an application root, deprecating the agent field ([8bf96f0](https://github.com/google/adk-kotlin/commit/8bf96f0bb9a9f524fe24e33369f8c2686ab311fe))
* expose MCP tool annotations as an SDK-agnostic data class ([e0b109a](https://github.com/google/adk-kotlin/commit/e0b109a273fa138f1bfb7ae3c19479c9089c4d1d))
* introduce experimental workflow event seams ([183a212](https://github.com/google/adk-kotlin/commit/183a2128243ad3b336dedb07629ee5786020ed83))
* introduce the experimental Node and BaseNode workflow abstractions ([146b779](https://github.com/google/adk-kotlin/commit/146b779ddf5679771c6e68d1c2cd26441b3f6857))
* **live:** add the live conversation types and their Gen AI SDK converters ([a5900c6](https://github.com/google/adk-kotlin/commit/a5900c60abed07894f7147a7b36127cb2296efe6))
* mark the app-info endpoint experimental ([eca8b55](https://github.com/google/adk-kotlin/commit/eca8b55f85d311992c1fb0981d840ddf08974274))
* record a @Tool's source class and method in its generated metadata ([ce6bc85](https://github.com/google/adk-kotlin/commit/ce6bc85a7eaf49c026521d0ec6546d1b66ebd8c2))
* report every LLM agent from the app-info endpoint ([5ab36b4](https://github.com/google/adk-kotlin/commit/5ab36b47456e666233600720e92aa1c3cf17ab84))
* run any workflow Node as an invocation root ([84b234c](https://github.com/google/adk-kotlin/commit/84b234caf6b538048a86dd00072661ed106af2af))
* upgrade the GenAI SDK to 1.1 and map additional SDK fields in ADK Kotlin and Firebase ([c15bc0c](https://github.com/google/adk-kotlin/commit/c15bc0c930c58a4420352016125c14590a969bcd))
* validate workflow graphs at construction time ([9d585be](https://github.com/google/adk-kotlin/commit/9d585be39360b8f2f935f79e560140ada572eb9b))


### Bug Fixes

* align getEvents(currentBranch) with the reference branch-scoping rule ([1f83223](https://github.com/google/adk-kotlin/commit/1f83223c73937a412804f94d98a7b3dcc988f8f1))
* allow a text instruction together with staticInstruction ([1d03c68](https://github.com/google/adk-kotlin/commit/1d03c68aa61b335ef224b4217daec6443cf3d138))
* answer 400 rather than 415 for an empty request body ([a43fe9e](https://github.com/google/adk-kotlin/commit/a43fe9e82246e4e632d0d5509fb70edb8ff87fb2))
* answer 400 when a request sends no body and no Content-Type ([4284355](https://github.com/google/adk-kotlin/commit/42843556a632760e22af0f8530566f0e622616d7))
* answer 422 when a request body parses but does not match the endpoint ([61838c1](https://github.com/google/adk-kotlin/commit/61838c10f5cd73271833de2a66cc062982419c9e))
* apply temp-prefixed session state to the live session without persisting it ([254d05b](https://github.com/google/adk-kotlin/commit/254d05b98e5763a9ed16497753dc558ae4c5425f))
* apply Vertex session state only after the remote append succeeds ([1bc97e4](https://github.com/google/adk-kotlin/commit/1bc97e46ed1bf639c8e7e76466415cd9aeb5f6ca))
* count tool call and response payloads in the prompt token estimate ([498a938](https://github.com/google/adk-kotlin/commit/498a9385930b2f312afbd4d63a2bd646874960df))
* emit an SSE error frame when a run fails after the stream opens ([4cd9aea](https://github.com/google/adk-kotlin/commit/4cd9aea5cecbd7396e345258042100fae3cbeb7e))
* fire every default route edge of a workflow node ([a1061ae](https://github.com/google/adk-kotlin/commit/a1061ae374b1d4b2101ca6160edd14c57b407e3d))
* give each streamed model event its own EventActions snapshot ([56b5ced](https://github.com/google/adk-kotlin/commit/56b5ced73c2abdd462c9f9913d817b1a989a1525))
* give tool response events the id recorded on their execute_tool span ([20a91dd](https://github.com/google/adk-kotlin/commit/20a91dd56a3c24de803db01dcae7b94c46c44134))
* honor the `StreamableHttp` url path instead of always sending requests to `<host>/mcp` ([a0f51a0](https://github.com/google/adk-kotlin/commit/a0f51a047574894e9cc709762bf1c2cf57d3ec37))
* keep one generated id for a function call streamed over several chunks ([e1aa212](https://github.com/google/adk-kotlin/commit/e1aa212bda344899a60eef5c109175d300942255))
* key the LiteRT-LM conversation cache on system instruction and tools ([5cea50f](https://github.com/google/adk-kotlin/commit/5cea50f577a18f5747e23c62fc2d04813c0138f2))
* measure the compaction token threshold against the agent's own prompt ([772b2e5](https://github.com/google/adk-kotlin/commit/772b2e58c933212d0db958af202604bbd45beed9))
* render null state values as empty strings in instruction placeholders ([e73dd23](https://github.com/google/adk-kotlin/commit/e73dd23a51efaf1e82155468423112d41d59d16b))
* require an artifact service for artifact placeholders in instructions ([ebd4e4b](https://github.com/google/adk-kotlin/commit/ebd4e4b2660ad951020b0ecccc5f228491ba8fab))
* require opt-in for every workflow member of Node ([21c967f](https://github.com/google/adk-kotlin/commit/21c967f5ec4d7d9009cee19ab4835396ecae526e))
* restore the 1.1.0 constructor parameter order of App and InvocationContext ([4750540](https://github.com/google/adk-kotlin/commit/4750540a8fd704e5832a5d565785aabd159dc122))
* rethrow CancellationException instead of swallowing it in error recovery ([af252f9](https://github.com/google/adk-kotlin/commit/af252f9f3de441de92083c0de8b1c019f69376e5))
* route beforeRun early-exit events through onEvent plugin callbacks ([12564f8](https://github.com/google/adk-kotlin/commit/12564f89124aa931ee3b5cac39102687060d242b))
* scope app, user and temp prefixes in a Room session's initial state ([efdf8f6](https://github.com/google/adk-kotlin/commit/efdf8f639d3f17a14f44d8e0ea8c6462c9ff8607))
* scope app, user and temp prefixes in an InMemory session's initial state ([c95b5c0](https://github.com/google/adk-kotlin/commit/c95b5c0375cdfa5e2fadd1bb9ca07fa3c255a2a4))
* send `{"result": null}` for tools that return nothing ([159087d](https://github.com/google/adk-kotlin/commit/159087d4f70c7a4c8e825ea7a689b8e72196f096))
* **sessions:** reject a duplicate session id instead of overwriting the session ([22b0584](https://github.com/google/adk-kotlin/commit/22b058429db005aa18fc4bd69d9d5211f07474ae))
* set an invocation id on compaction events created by LlmEventSummarizer ([8209deb](https://github.com/google/adk-kotlin/commit/8209debd6c83922307422ab2b912035251324951))
* skip compaction when summarization fails instead of failing the turn ([b15c7da](https://github.com/google/adk-kotlin/commit/b15c7da8d5f1bf3c829acc5d3771d0c1468f52ad))
* skip persisting partial events in InMemorySessionService ([a613325](https://github.com/google/adk-kotlin/commit/a613325056cd8d51ff769082e1c7c06b5d71a1cd))
* stop a rejected request body appearing in the resulting error ([591f487](https://github.com/google/adk-kotlin/commit/591f487fcab57c48108342f25a1a7bab9f3dbb23))
* stop the LlmAgent turn loop when a model stream ends on a partial event ([1b5157f](https://github.com/google/adk-kotlin/commit/1b5157fdff8037bb9d744bcc194d009164f84d27))
* stop the prompt token count scan at a compaction event ([a303484](https://github.com/google/adk-kotlin/commit/a3034840b42d231ea157ef99d7e62e436622fb9b))


### Documentation

* add placeholder AGENTS.md, CLAUDE.md, and .gemini styleguide ([ebb8b44](https://github.com/google/adk-kotlin/commit/ebb8b4421eee4974f364faa6aad130fa17a2f0b6))
* fix modules table and document Java interop in `README.md` ([2fa08e4](https://github.com/google/adk-kotlin/commit/2fa08e4f6a3196737e8d8e650965e1a6b87b9372))

## [1.1.0](https://github.com/google/adk-kotlin/compare/v1.0.0...v1.1.0) (2026-09-14)


### Features

* add a custom SkillSource example and a BaseFutureSkillSource base for Java ([2992b26](https://github.com/google/adk-kotlin/commit/2992b263c46db6c3103fe2cf2dd7a0d14a30a29b))
* add an app's AppFunctions guidance to the model's instructions ([7620e9f](https://github.com/google/adk-kotlin/commit/7620e9fa7d0b1e982080a40d17b7208d6993c100))
* add AppFunctionsToolset for Android AppFunctions ([6f349ef](https://github.com/google/adk-kotlin/commit/6f349ef5af9f777ed10e220896e747a847b3bd78))
* add Java ports of the dynamic and resumable-value long-running tool examples ([b1eb988](https://github.com/google/adk-kotlin/commit/b1eb9888c034b43cd6e661ce9aa4647c521bf777))
* add Plugin onRunError notification callback ([77aea89](https://github.com/google/adk-kotlin/commit/77aea89604e64a293ff68827f223a2786c7c66c0))
* add the Android AppFunctions conversion layer ([cc2928f](https://github.com/google/adk-kotlin/commit/cc2928fb3ac8577c41e1ba69abbb77f893e86d92))


### Bug Fixes

* answer an unknown tool name instead of ending the invocation ([93c4beb](https://github.com/google/adk-kotlin/commit/93c4beb889ac11a215a66a3eab6dfeb9e0ac69fe))
* answer an unknown tool name instead of ending the invocation ([22c1af4](https://github.com/google/adk-kotlin/commit/22c1af461435d9a4e01d0be27b021b39f97a3c0e))
* correct session-resumability completion and resume for workflow agents ([00de2d5](https://github.com/google/adk-kotlin/commit/00de2d5e69320847ee3deb1fc383b61b41aa9ec2))
* drop non-ASCII characters from the LiteRT-LM Java example ([53185de](https://github.com/google/adk-kotlin/commit/53185deb04a439dca38c7e0a03d5fdf2cd7abc09))
* keep the agent turn alive when an MCP server rejects a request ([245a74a](https://github.com/google/adk-kotlin/commit/245a74a2b3c9a826965e3434e323fb8009197e64))
* return a JSON-native result from the load_memory tool ([3dccec4](https://github.com/google/adk-kotlin/commit/3dccec4a380b6abd2496de3b055c3e73fb90372c))
* **runner:** persist the post-onEvent event, not the pre-callback one ([7c8a801](https://github.com/google/adk-kotlin/commit/7c8a8019f9764ffdc7f4bda5e75f2289c5d05961))
* **sessions:** forward the caller-supplied session id in VertexAiSessionService ([6ca8185](https://github.com/google/adk-kotlin/commit/6ca8185f8c2cf6fe943f5fb7f1719e14f7272abb))


### Documentation

* recommend StreamableHttp over Sse for MCP connections ([35c2277](https://github.com/google/adk-kotlin/commit/35c22777c14e87c58539dbf144aedc86c4dfb9ba))
* show Spring WebFlux adaptation in the Java interop examples ([c2bf608](https://github.com/google/adk-kotlin/commit/c2bf608ac8feb26a953d044de426d125a9ed7aa4))

## [1.0.1](https://github.com/google/adk-kotlin/compare/v1.0.0...v1.0.1) (2026-09-10)


### Bug Fixes

* return a JSON-native result from the load_memory tool ([2c0dc63](https://github.com/google/adk-kotlin/commit/2c0dc63e067efec9334f52c66493c0b75b27e32a))

## [1.0.0](https://github.com/google/adk-kotlin/compare/v0.9.0...v1.0.0) (2026-09-07)

ADK for Kotlin 1.0 is generally available. This release brings full feature parity with ADK 1.0 Core to Kotlin, Java, and Android developers through an idiomatic Kotlin API, and adds Android-first, on-device extensions for building agents on the JVM or on-device.

### Full ADK 1.0 core parity

* Hierarchical multi-agent systems: chain agents and delegate to specialized child agents
* Context compaction and multi-turn conversations to stay within token limits
* Human-in-the-loop (HITL) and confirmation flows: pause, confirm, and resume
* Long-running and annotation-based tools with compile-time schema generation (`@Tool`/`@Param`, KSP, zero runtime reflection)
* Session resumability: pause, serialize, and restore active interactions
* First-party Java interoperability
* Gemini Enterprise Agent Platform (formerly Vertex AI) integration: `VertexAiSessionService`, `VertexAiRagMemoryService`, `VertexAiMemoryBankService`

### Android-first and on-device extensions

* On-device Gemini Nano via ML Kit GenAI (beta): `google-adk-kotlin-mlkit-android`
* On-device LLMs such as Gemma via the LiteRT-LM engine: `google-adk-kotlin-litertlm`
* Cloud Gemini via Firebase AI Logic: `google-adk-kotlin-firebase-android`
* Persistent sessions with Room / SQLite and semantic on-device memory with AppSearch
* Local file artifacts and APK asset-packaged skills

### Changes since 0.9.0

#### Features

* add a Java web server example, MultiAgentLoader, and an AdkServerConfig Java builder ([2cca5bb](https://github.com/google/adk-kotlin/commit/2cca5bb6ac996c318fad9f4cbfc31ec7ff18bd70))
* add Content.text and Event.contentText accessors ([c73935e](https://github.com/google/adk-kotlin/commit/c73935eddeee3950d9e5963e4d3df83ed990c0f9))
* add Java examples for the Publisher/Future interop base classes ([363ed89](https://github.com/google/adk-kotlin/commit/363ed891088fc439b37d1cc9b33a44b79b365cdd))
* add Java ports of the callbacks, memory, compaction, HITL, and long-running examples ([e3fd625](https://github.com/google/adk-kotlin/commit/e3fd625ff75635a51f0438e3041ce79f70926456))
* add Java ports of the structural, service, MCP, and BigQuery examples ([d016357](https://github.com/google/adk-kotlin/commit/d0163572c95e21786fee7653c9a01fd6b0d05201))
* add Java-friendly interop base classes and MCP/BigQuery config builders ([87eedc6](https://github.com/google/adk-kotlin/commit/87eedc602e972a6e1e5f81fcee88d259dcec9b37))
* build tools from @Tool-annotated Java methods via ReflectiveTools ([ce72036](https://github.com/google/adk-kotlin/commit/ce720369c0686820f9360de5b349434dc291f5f8))
* remove the deprecated AdkWebServer surface, deprecated since 0.9.0: removes `com.google.adk.kt.webserver.AdkWebServer`, `.adkModule`, `.AgentGraphGenerator`, and in `com.google.adk.kt.webserver.routes` `debugRoutes`, `evalRoutes`, `graphRoutes`, `extractGraphParams`, `GraphRoutesError`, `GraphRoutesErrors`, `GraphParams` and `GraphRoutesResult`; replacements live in `com.google.adk.kt.webserver.dev` and `com.google.adk.kt.webserver.dev.routes` ([a3e9eb3](https://github.com/google/adk-kotlin/commit/a3e9eb3ed79bd74853a86a023694183a7012a367))


#### Bug Fixes

* always serialize Event timestamp and id ([683d517](https://github.com/google/adk-kotlin/commit/683d517d95f0fb927e31a9e2951eb6987cfca7ef))
* continue a resumable invocation after a long-running tool returns a value ([2af60cf](https://github.com/google/adk-kotlin/commit/2af60cfe0ecdf259e7dc0e83e44448d5bf1a9a8d))
* enhance Gemini quota (429) errors with mitigation guidance ([f880351](https://github.com/google/adk-kotlin/commit/f880351ea2a8bcb9082b865de2c7f24276ca3df2))
* resume into a transferred peer or parent agent, not only a descendant ([4143a77](https://github.com/google/adk-kotlin/commit/4143a77b6dbe28d00d6f128bf39ad4ee4ca5036d))
* scope `user:`-prefixed artifacts to the user in InMemoryArtifactService ([258cd34](https://github.com/google/adk-kotlin/commit/258cd348ec54f593978330cd7920e1e3b3f6ef32))
* **serialization:** serialize Blob and thought-signature bytes as base64 ([0e79ca7](https://github.com/google/adk-kotlin/commit/0e79ca73873a270ccfae90b7a82aecc52ce3cecc))
* **serialization:** serialize video metadata offsets as duration strings ([9abcec8](https://github.com/google/adk-kotlin/commit/9abcec813d8cb905b651a5b752f8b19c3be154cb))


#### Documentation

* add long-running tool examples (dynamic, and resumable value return) ([7ea0c11](https://github.com/google/adk-kotlin/commit/7ea0c11531716fb6724afe3c82662af1b1d824db))
* log persistence in the Java service examples instead of reading back through the service ([6225c7a](https://github.com/google/adk-kotlin/commit/6225c7a673c1cc93a11aa10f8136dc72f665e115))
* note the stable release cycle ([6169014](https://github.com/google/adk-kotlin/commit/6169014fac30e01327e723dbfa88d8c2e4d102d8))
* show the PublisherRunner event stream and its RxJava/Reactor adapters in the Java examples ([ee8af34](https://github.com/google/adk-kotlin/commit/ee8af345f1f12b06a67e4393c3e7a47482e92651))
* use the new Content and Event text accessors in the examples ([3445ba3](https://github.com/google/adk-kotlin/commit/3445ba3e47eab7c28a2029f00644124cb2bdd4f5))

## [0.9.0](https://github.com/google/adk-kotlin/compare/v0.8.0...v0.9.0) (2026-08-28)


### Features

* accept Java List/Map params in @Tool and add a Java function-tool example ([bc89fb2](https://github.com/google/adk-kotlin/commit/bc89fb27180ab25220a2f694865e7633f75df120))
* add AdkApiServer and AdkDevServer ([0f2a76e](https://github.com/google/adk-kotlin/commit/0f2a76ef619c5f3a872d705c00c749dbf41193d3))
* add Java-friendly builders for LlmRequest and Session ([dc1c3b6](https://github.com/google/adk-kotlin/commit/dc1c3b63e83b6c36dc8d787826fff6c463ff27c5))
* add minProperties and maxProperties to Schema ([3a824fc](https://github.com/google/adk-kotlin/commit/3a824fc365efc287c72858cc8cba06520d5e82e5))
* add streaming response mode to the Firebase AI Android example ([d259617](https://github.com/google/adk-kotlin/commit/d259617150948845616a6b0ff9c3715d0ac51573))
* allow disabling the ADK Development UI with adk.web.ui.enabled ([ba02d25](https://github.com/google/adk-kotlin/commit/ba02d2587707644d5fcbdcd62048f0f11676488a))
* **mlkit:** support thinking mode on the on-device Gemini Nano model ([f8d502c](https://github.com/google/adk-kotlin/commit/f8d502c7344ee63eb362a180062890323afb8561))
* serve example agents over HTTP with runServer ([0a892e3](https://github.com/google/adk-kotlin/commit/0a892e3faa85cc685e5d6d45057021a4614583a4))
* **sessions:** support session expiry in VertexAiSessionService ([776351a](https://github.com/google/adk-kotlin/commit/776351ae74690347ed78640dcc2630393a7dc114))
* show Gemini Nano's thinking in the Android ML Kit chat example ([9e5dea7](https://github.com/google/adk-kotlin/commit/9e5dea7cab39d4cb5ac8f9b8155462d6b853d825))


### Bug Fixes

* AdkWebServer.stop() when started with wait = true ([e554455](https://github.com/google/adk-kotlin/commit/e554455d00176a0bea16f064095debe85db7e28e))
* align aggregation of LiteRT-LM streaming responses with the other model backends ([2e34319](https://github.com/google/adk-kotlin/commit/2e34319791a19240d0e461921cb510fcd8d63930))
* bind AdkApiServer and AdkDevServer to loopback by default ([b4e83ad](https://github.com/google/adk-kotlin/commit/b4e83add3d896547784b6045226755cdbd33175a))
* omit empty content from an LlmResponse built from a content-less candidate ([e856bce](https://github.com/google/adk-kotlin/commit/e856bcede6be53c933037b7ac7ad637785eff19c))
* restore the deprecated graph route types at their previous package ([91b653d](https://github.com/google/adk-kotlin/commit/91b653da4b5e4ee6b8cc48dd90bd0fc673ac425f))


### Performance Improvements

* read session events from memory instead of re-fetching them each step ([a560b38](https://github.com/google/adk-kotlin/commit/a560b38a64b4a263484cec63a13fc42a337249ff))


### Documentation

* document Android on-device and cloud agents in the README ([548968c](https://github.com/google/adk-kotlin/commit/548968cb48b5dbc1081ce79d85ea785802176de2))
* document serving agents over HTTP ([224365b](https://github.com/google/adk-kotlin/commit/224365b5617841a1f21f2e0fd4bf0c6aa2457db6))

## [0.8.0](https://github.com/google/adk-kotlin/compare/v0.7.0...v0.8.0) (2026-08-15)


### Features

* add a BigQuery agent analytics plugin ([485f1f8](https://github.com/google/adk-kotlin/commit/485f1f81b0445bf5bab44b941359a42353d1f51b))
* add an on-device LiteRT-LM chat example to the Android examples app ([39fd962](https://github.com/google/adk-kotlin/commit/39fd962418847cd2ec45411daec8bafcb656c549))
* add first batch of Java-friendly builders to ADK Kotlin ([f8308fc](https://github.com/google/adk-kotlin/commit/f8308fc7e8a6bd3b2d11462d73b29b3ccbc21ea9))
* add Java ports of the first wave of ADK Kotlin examples ([e13b607](https://github.com/google/adk-kotlin/commit/e13b6070db5953db32341030035e2de91f04d042))
* add Java-friendly interop layer to ADK Kotlin ([d6e4fb7](https://github.com/google/adk-kotlin/commit/d6e4fb7ab32d570f29c725225efbb37912872ae7))
* add MCP tool demo example ([c04d6d9](https://github.com/google/adk-kotlin/commit/c04d6d93e629b72c30860824b9c3cbaed8169994))
* add streaming response support in the Firebase model backend ([805a131](https://github.com/google/adk-kotlin/commit/805a131c92bdb95608bf1489af5b97705260c54b))
* capture the place-answer text on Maps grounding chunks ([a47dda0](https://github.com/google/adk-kotlin/commit/a47dda0e3f9ca40a7ddef172b8b55ad8e33900af))
* carry the JSON Schema constraint fields on Schema ([d0547f9](https://github.com/google/adk-kotlin/commit/d0547f99c33bca84e415636f5a38d2cb5fae3ac3))
* keep thought signature and tool call parts through streaming and history ([17e7519](https://github.com/google/adk-kotlin/commit/17e75193731a461d02f8226a806f5a22d83d72a4))
* **mcp:** keep MCP tool schema constraints and surface tool output schemas ([cbc9d0a](https://github.com/google/adk-kotlin/commit/cbc9d0a9b2491393ffd98b10e37528abb57b1c0c))
* preserve nested null values when converting to the GenAI SDK ([22e1d59](https://github.com/google/adk-kotlin/commit/22e1d59acbd576474b3ffc708dc5abd0636d51a3))
* preserve null values in event custom metadata ([b3cfe8f](https://github.com/google/adk-kotlin/commit/b3cfe8f462c5769fad0adb3d698d22f775219a49))
* preserve null values in tool arguments ([d698275](https://github.com/google/adk-kotlin/commit/d6982754d10ee377780701ee5b2063105e78f1ec))
* preserve null values in tool FunctionResponse ([9164ed7](https://github.com/google/adk-kotlin/commit/9164ed77d2d41cd6caa9c359499ad97a2b1460f5))
* **processor:** declare the response shape of @Tool functions ([6f1009a](https://github.com/google/adk-kotlin/commit/6f1009a25ceec9003d8d650ad11fb644dd7c2632))


### Bug Fixes

* **a2a:** put JSpecify on the compile classpath ([72731ca](https://github.com/google/adk-kotlin/commit/72731ca703377af34458b1356d7b313a65fead11))
* align ML Kit streaming responses with the other model backends ([c597ded](https://github.com/google/adk-kotlin/commit/c597ded26e2beff008c8274c5a4cccc90f67effc))
* carry model-callback actions onto the emitted event ([35f04af](https://github.com/google/adk-kotlin/commit/35f04af718db680b80944a5c201b9f922f4322b4))
* **core:** only resume tool confirmations for calls this agent emitted ([00cbc52](https://github.com/google/adk-kotlin/commit/00cbc525ef73f9f7333febd224315162477c9c56))
* emit a final streaming response when a turn ends without text ([cb236b4](https://github.com/google/adk-kotlin/commit/cb236b483262939203055ca8a94d5c4cb0052815))
* **mcp:** stop failing on null-typed MCP tool schemas and keep enum values ([06e7926](https://github.com/google/adk-kotlin/commit/06e7926b0f19fb4c595906775401fa6e1b63487d))
* **mcp:** stop toolFilter dropping the tools useMcpResources adds ([07e7fb7](https://github.com/google/adk-kotlin/commit/07e7fb7de83c72afb08aacebdb4d2d29af43f27c))
* **processor:** stop generating an unchecked cast for data class parameters ([80b2dd8](https://github.com/google/adk-kotlin/commit/80b2dd837c905feaf5f0a7397d5d1e203f5e284b))
* propagate the model response error code and custom metadata to events ([be9ecec](https://github.com/google/adk-kotlin/commit/be9ecec0b86dc416ccaaafe00a349fa9ff09f067))
* release a cancelled LiteRT-LM conversation promptly instead of stalling ([df91e30](https://github.com/google/adk-kotlin/commit/df91e308609d4e24bcfea3da9ad93528e61da973))
* stop the ML Kit model echoing role markers and earlier turns ([f02a07c](https://github.com/google/adk-kotlin/commit/f02a07cc8cb2308b8fb5e3268a6b28917ee63a60))
* update Kotlin ADK RemoteA2AAgent to handle all terminal and interrupted task states ([e1d3474](https://github.com/google/adk-kotlin/commit/e1d3474c170eb4ddeb8fab4f696c790cfbce33d9))


### Performance Improvements

* Improved the InMemorySessionService performance ([7e07177](https://github.com/google/adk-kotlin/commit/7e071776daf0d35546b69d79ecc3430799fca801))


### Documentation

* add runnable long-running tool examples (resumable and non-resumable) ([21340d2](https://github.com/google/adk-kotlin/commit/21340d29d04c196490968f98e0c2a024383e384a))

## [0.7.0](https://github.com/google/adk-kotlin/compare/v0.6.0...v0.7.0) (2026-08-03)


### Features

* accept plugins on the agent-based InMemoryRunner constructor ([3fc4af7](https://github.com/google/adk-kotlin/commit/3fc4af75805b6325987a4995dd5c4bf8b9b9549e))
* add a context-caching demo agent example ([89d1ee1](https://github.com/google/adk-kotlin/commit/89d1ee1692f2f5224a80f053e10573ef702db733))
* add a Vertex AI Memory Bank-backed `MemoryService` ([d8e96e7](https://github.com/google/adk-kotlin/commit/d8e96e713a3990d4dbebb6214ad6192365674cff))
* add a Vertex AI RAG-backed `MemoryService` ([d0cc79d](https://github.com/google/adk-kotlin/commit/d0cc79df9ad510bf88b7c52c2cd2b7661296fdf3))
* add a Vertex AI-backed `SessionService` ([c746941](https://github.com/google/adk-kotlin/commit/c746941f0bf8f6a7d3ae41f84f988a0adbda9c9e))
* add conformance harness, grounding metadata, and web server plugins ([1d6b45c](https://github.com/google/adk-kotlin/commit/1d6b45cb63356d0cc86fca581177be323883501d))
* add createHttpOptions to ContextCacheConfig ([52f54d5](https://github.com/google/adk-kotlin/commit/52f54d5f6a2843ccd0fc17bafc29e486ae0a912d))
* add memory-write helpers to `CallbackContext` ([9be9908](https://github.com/google/adk-kotlin/commit/9be99087cda43179b8422c71dc5c67badac1e518))
* drop the internal opaqueData field in Part ([e40cfe1](https://github.com/google/adk-kotlin/commit/e40cfe1173c40af340254e1ddd6566b44d489eb5))
* make McpToolset headerProvider a suspend function ([1021557](https://github.com/google/adk-kotlin/commit/10215577296cbd887bf9eb311f51bfe353f33ad0))
* **mcp:** give McpToolset a typed, paged internal resource API ([29b232c](https://github.com/google/adk-kotlin/commit/29b232cfbb02d7c70689cf9caa5bbb934f276842))
* **mcp:** load MCP resources by name or URI ([c986cc6](https://github.com/google/adk-kotlin/commit/c986cc6628430d89d99ae6b6ba99eeed9ef06797))
* **mcp:** make McpToolset tool filtering context-aware via the shared ToolFilter ([81583be](https://github.com/google/adk-kotlin/commit/81583be2631ff60e23642d035dcc7c290c942d9e))
* **mcp:** make the MCP resource-template flow usable end to end ([80b91b4](https://github.com/google/adk-kotlin/commit/80b91b4d81501d53db7f0e6329767b1f758226ca))
* **memory:** add on-device AppSearchMemoryService for Android ([03b63cb](https://github.com/google/adk-kotlin/commit/03b63cbbb299be2984f84c36efee140a7d4eaa62))
* **tools:** add ToolFilter and ToolPredicate for context-aware tool selection ([8fae51e](https://github.com/google/adk-kotlin/commit/8fae51ea53c1f3998d2dc90c4dd52012271a6acf))
* warn when an MCP tool schema declares a union type ([c26bfa3](https://github.com/google/adk-kotlin/commit/c26bfa375a67a5024de20da7617c4e87131eb20d))


### Bug Fixes

* allow hyphens in App names ([34ff744](https://github.com/google/adk-kotlin/commit/34ff7447da5fc53d64ce8620f53747645a29a028))
* make Session.events thread-safe against concurrent modification ([6c2a295](https://github.com/google/adk-kotlin/commit/6c2a29568621b2674b3f4463194d932be6e5c8c8))
* marshal MCP tool-call results into JSON-native maps ([4fc6a25](https://github.com/google/adk-kotlin/commit/4fc6a25c4f6d2c6ee6868fc25b45fdbda3bd73d4))
* **mcp:** send a progress token on MCP tool calls so progress consumers fire ([2d2fc72](https://github.com/google/adk-kotlin/commit/2d2fc72617d860c4a1dfd37ecd3be9c5a3e95007))
* migrate web server serialization from Gson to kotlinx-serialization ([e0b9255](https://github.com/google/adk-kotlin/commit/e0b925540dff5403edafb38a2564fed74937e35d))
* **sessions:** apply afterTimestamp and numRecentEvents together in VertexAiSessionService ([000b120](https://github.com/google/adk-kotlin/commit/000b1209051bfb7f01047eb411b7c8a2d4419cd6))
* **sessions:** apply numRecentEvents and afterTimestamp together in InMemorySessionService ([e2f7b49](https://github.com/google/adk-kotlin/commit/e2f7b49562cc5c07f3b314b9cb2793570cac3f6d))
* **sessions:** enforce Vertex AI session ownership and report backend user id ([9675990](https://github.com/google/adk-kotlin/commit/96759909075e912b69ae35d1a8d2cd0b3595df34))
* Set the user role on Content created by AgentTool ([43b5592](https://github.com/google/adk-kotlin/commit/43b5592bea271511c735e1bd98ae81f62a900cc0))
* tear down all MCP sessions on McpToolset.close and share one pooled session ([93a1c80](https://github.com/google/adk-kotlin/commit/93a1c807926a3a1d87374e8459f1ab2ec8cfca81))
* validate agent names in BaseAgent ([dad9854](https://github.com/google/adk-kotlin/commit/dad98546e0985c7cf8f73ee56de961a1bc2b72cc))
* **webserver:** stream SSE via the async channel to avoid truncating large responses ([4337546](https://github.com/google/adk-kotlin/commit/4337546b820084511bb3c8e08fd0a3e04b1f5f3b))


### Documentation

* summarize the published modules and point at the examples directory ([ada78af](https://github.com/google/adk-kotlin/commit/ada78af3298c227fd5564552765b7e3a8154b3c4))

## [0.6.0](https://github.com/google/adk-kotlin/compare/v0.5.0...v0.6.0) (2026-07-20)


### Features

* **a2a:** add an A2A v1.0 client for JVM and deprecate the v0.3 JvmA2AAgent ([54feaf9](https://github.com/google/adk-kotlin/commit/54feaf9877ecd3d6501a41c8846d69768f6c4aa6))
* add a Firebase AI example to the Android examples app ([8e09662](https://github.com/google/adk-kotlin/commit/8e09662ec4cabde0a6ecfbe0a6577c763301d167))
* Add CacheMetadata model for ADK Kotlin context caching ([6faa0bd](https://github.com/google/adk-kotlin/commit/6faa0bdfc84b151377fa492495aa6da31e458183))
* add callbackContextData to InvocationContext ([723c814](https://github.com/google/adk-kotlin/commit/723c81440a49359b15908c73d2f4adb9b68ef7ae))
* Add context-cache fields to LlmRequest/LlmResponse/Event for ADK Kotlin ([788edd9](https://github.com/google/adk-kotlin/commit/788edd9f1fb54628de7dc107ee5d75fbed6bde46))
* Add ContextCacheConfig data class for ADK Kotlin ([458af23](https://github.com/google/adk-kotlin/commit/458af23598cfd66366f156c6cbe85f7c2953eb36))
* Add ContextCacheRequestProcessor and register it in the LLM flow ([8ccda14](https://github.com/google/adk-kotlin/commit/8ccda14e476c3d84d0a3248af5b5547405bce51d))
* Add GeminiContextCacheManager and wire context caching into the Gemini model ([18701fb](https://github.com/google/adk-kotlin/commit/18701fbe015fb0393f7520baf3c1285b054f5876))
* add latestPromptTokenCount helper for token-threshold compaction ([8c28b7e](https://github.com/google/adk-kotlin/commit/8c28b7eadac19dee4afa736ac3a7d342d644bd5f))
* add on-device ML Kit Gemini Nano multi-turn chat Android example ([e0552ce](https://github.com/google/adk-kotlin/commit/e0552cea1baa8a3bbf6543274d7b6435fba69394))
* add token-threshold fields to EventsCompactionConfig ([7668206](https://github.com/google/adk-kotlin/commit/7668206025ba4e2212e759e83839c780e9a156b1))
* add TokenThresholdEventCompactor tail-retention strategy ([a667bcf](https://github.com/google/adk-kotlin/commit/a667bcf91973bf890a37fc2fbfc8a4bc4a872c5b))
* add VertexAiRagRetrieval tool for Gemini-native RAG ([f6f68d6](https://github.com/google/adk-kotlin/commit/f6f68d64264ef496fc791d432d957f7da2ab764e))
* **core:** migrate from the Java Gen AI SDK to the Kotlin Gen AI SDK ([067dae1](https://github.com/google/adk-kotlin/commit/067dae149a99fcfaa6b380158a3aab29f82b7d8c))
* Fold cache scope into the context-cache fingerprint ([4383556](https://github.com/google/adk-kotlin/commit/4383556a0e56dd474857c0361d502fd09cc0298d))
* **plugins:** add DebugLoggingPlugin and align LoggingPlugin with ADK Python ([ca22048](https://github.com/google/adk-kotlin/commit/ca220480d4f8d6f2a3f5cfdf94888118c29b6cfa))
* Propagate context cache config from App through Runner to InvocationContext ([64240db](https://github.com/google/adk-kotlin/commit/64240db5811e8c72cea392575311224cb72c526c))
* round-trip GenerateContentConfig labels and support routingConfig ([d65becd](https://github.com/google/adk-kotlin/commit/d65becd2c7820cc3ae7abcdc0250f25a15c11a0d))
* run token-threshold compaction before model calls ([4feb461](https://github.com/google/adk-kotlin/commit/4feb4616fa39e97a32be9f17f89c108096fc37ef))
* **serialization:** expose the shared kotlinx Json instance and Any&lt;-&gt;JsonElement helpers ([91419ad](https://github.com/google/adk-kotlin/commit/91419ad14df02b4c76ca778d1a6d0fa8cddc9b96))
* set the ADK version on the telemetry instrumentation scope ([b50e621](https://github.com/google/adk-kotlin/commit/b50e621d561a292a938fc4909f400339fbd50fbb))


### Bug Fixes

* align Ktor and kotlinx-coroutines with the GenAI SDK's Ktor 2.x ([c94daef](https://github.com/google/adk-kotlin/commit/c94daef829ea21f067446fbaf7e5c2f60a460d7b))
* build and run the core module's Android instrumented tests ([fd4fc45](https://github.com/google/adk-kotlin/commit/fd4fc45cef11e73199f117de4c14496ba767d48d))
* clear streaming Dev UI error ([97cf537](https://github.com/google/adk-kotlin/commit/97cf5372bc9858d393ccf5ed460638735e948ceb))
* correct the Skills example button label in the Android examples app ([00a9653](https://github.com/google/adk-kotlin/commit/00a9653a3b8c159496967b275f2601fb37a75ebe))
* Fixed the `resolveScopedArtifactDir` function where jvm (in windows) ignoring path which start with '/' as absolute path. ([3a773ed](https://github.com/google/adk-kotlin/commit/3a773edd26469aa765a1bba398745fd94257fa26))
* generate function-call ids and re-attach thought signatures in the streaming aggregator ([007bc4c](https://github.com/google/adk-kotlin/commit/007bc4cf2a5dd299c6cc2a7737f8248c941aeb8e))
* handle window insets in the Android examples ([ee48523](https://github.com/google/adk-kotlin/commit/ee4852353fb157f7ab5616a98770867f7d99a109))
* keep Android example screens alive across rotation ([852fab7](https://github.com/google/adk-kotlin/commit/852fab70a6a91c0578b2498b3bed8c51e4d6b125))
* keep retained events visible at a same-millisecond compaction boundary ([11298af](https://github.com/google/adk-kotlin/commit/11298af0df26db3436b4b6cbe08731a700abe773))
* **logging:** stop logging sensitive data outside of the opt-in logging plugins ([39e79ca](https://github.com/google/adk-kotlin/commit/39e79cafc49ba94dc7d58481ebbbb4caa83699f4))
* nest engine spans under the caller's active span ([a8cca93](https://github.com/google/adk-kotlin/commit/a8cca9355d7fea60219fe1b1f0ad770a7cc7b80e))
* pin published kotlin-stdlib to 2.1 for Kotlin 2.1 consumer compatibility ([7342e3d](https://github.com/google/adk-kotlin/commit/7342e3df44c3aad9505af274865cd8e6e6af7291))
* preserve Firebase thought signatures across session serialization ([7a63ee1](https://github.com/google/adk-kotlin/commit/7a63ee12ec2471568a4987329d0b13984777acc3))
* reassemble streamed function-call arguments in Gemini streaming ([36add61](https://github.com/google/adk-kotlin/commit/36add619bbf085dbf0e40d9f1d8c203de2ff1186))
* recover compacted function calls during prompt assembly ([fc31aba](https://github.com/google/adk-kotlin/commit/fc31aba1c37cb43475025651f2bd2881faa05b31))
* seed AgentTool child session from parent session state ([64f79e6](https://github.com/google/adk-kotlin/commit/64f79e6036441a852e73244a2140876b253484e1))
* unify JVM/Android trace payload JSON via kotlinx serialization ([4585b47](https://github.com/google/adk-kotlin/commit/4585b475d0922025a5c03baf2b636f22507b753f))


### Documentation

* **mlkit:** document existing GenaiPrompt behaviour ([536873f](https://github.com/google/adk-kotlin/commit/536873fe9c2e911cb3b7aef2ee26faca24ec87df))

## [0.5.0](https://github.com/google/adk-kotlin/compare/v0.4.0...v0.5.0) (2026-07-03)


### Features

* add `addEventsToMemory` to MemoryService ([93e40d9](https://github.com/google/adk-kotlin/commit/93e40d9a5ad97df44813c6473bc58920c79988f4))
* add `addMemory` to MemoryService ([ebe280e](https://github.com/google/adk-kotlin/commit/ebe280ec3bee8f6fdaed39df15e501425232f1c0))
* add built-in request_input and get_user_choice human-in-the-loop tools ([7c0de10](https://github.com/google/adk-kotlin/commit/7c0de10705fac5cf9bdd21bbc288f5aa0b91012e))
* **agents:** support RunConfig.maxLlmCalls ([70f69c3](https://github.com/google/adk-kotlin/commit/70f69c3b6c9beb5568dadc0177dc5681f4d12778))
* **firebase:** map citation/usage/grounding fields and errorCode in Firebase conversions ([932e2e1](https://github.com/google/adk-kotlin/commit/932e2e14162c15d0c4d6cca894987066f4c4d78c))
* handle long-running input requests in the debug REPL ([1e0d96e](https://github.com/google/adk-kotlin/commit/1e0d96eaa4970f755f20f18882d42799062e31b5))
* implement bypassMultiToolsLimit for google_search ([1ed4481](https://github.com/google/adk-kotlin/commit/1ed44811f070a7fa6c689ff1062b68c639bb7d29))
* implement bypassMultiToolsLimit for vertex_ai_search ([d4e9353](https://github.com/google/adk-kotlin/commit/d4e93530b13f0f4a7ff5bd4d152cc07385b35603))
* **models:** add errorCode and customMetadata to LlmResponse ([9834ded](https://github.com/google/adk-kotlin/commit/9834ded59cc60ff94dc94331b03b53f695ae6e1a))
* **telemetry:** honor ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS env var ([23250e6](https://github.com/google/adk-kotlin/commit/23250e617e2bad7fb77c8c65a240264e0d7b628e))
* **telemetry:** propagate gcp.mcp.server.destination.id on execute_tool ([7b13efd](https://github.com/google/adk-kotlin/commit/7b13efd214d47975d433e80dea1edc4d3e6ef036))
* **telemetry:** record full token-usage and reasoning-budget attributes ([89cf418](https://github.com/google/adk-kotlin/commit/89cf41801f860ca3fbfef7d2352cdf6451b4dbd1))
* **types:** add avgLogprobs and logprobsResult to LlmResponse ([37a5fbf](https://github.com/google/adk-kotlin/commit/37a5fbf8c781a0da59a0472b2d50e3bb642e7119))
* **types:** add penalties, responseLogprobs, mediaResolution and serviceTier to GenerateContentConfig ([2bb2ac2](https://github.com/google/adk-kotlin/commit/2bb2ac2e761e7eca5377551b9ab7703da98f8a69))
* **types:** add safetySettings to GenerateContentConfig ([e6d7bce](https://github.com/google/adk-kotlin/commit/e6d7bce808056fc06b8fe1d766b7c5fb8fb2485e))
* **types:** add thoughts/tool-use token counts and modality details to UsageMetadata ([79330ef](https://github.com/google/adk-kotlin/commit/79330ef3d7194a0466d4d9889566f34ac9e55673))
* **types:** add toolConfig/FunctionCallingConfig to GenerateContentConfig ([8898fe2](https://github.com/google/adk-kotlin/commit/8898fe29d496bb0855b645789c21f419c6b0b926))
* **types:** add videoMetadata and partMetadata to Part ([40775ea](https://github.com/google/adk-kotlin/commit/40775ea7fe92ebc0a991bf0353ffdf96247ef283))
* **types:** carry grounding chunks/supports/search payload in GroundingMetadata ([af3c573](https://github.com/google/adk-kotlin/commit/af3c57343ef36bddc81854bfce9aac3e1997a04d))
* **types:** carry uri and span indices on Citation ([46ac924](https://github.com/google/adk-kotlin/commit/46ac924a8ec11a37a9148d87167f3e90ff8db5e0))


### Bug Fixes

* add artifact sharing in `AgentTool` between the parent and wrapped agent ([b26adbe](https://github.com/google/adk-kotlin/commit/b26adbeaa8a235c0e898123fe9c616cd175dc31e))
* **agents:** don't route the next user turn into a workflow agent's child ([1a686e9](https://github.com/google/adk-kotlin/commit/1a686e9e231551be5527636bed6ed55523af388e))
* **agents:** support resuming from a pending transfer_to_agent call ([ead993d](https://github.com/google/adk-kotlin/commit/ead993d2c21b0d8a9b0b7038e2b6ed36a26c4c94))
* **build:** avoid OOM in adk-kotlin gradle build ([0e61328](https://github.com/google/adk-kotlin/commit/0e61328e71f1eb6daecbeee30fad613809cd675f))
* fix agent transfer to return control to the parent after a sub-agent completes ([339deca](https://github.com/google/adk-kotlin/commit/339deca1883fa2c2bff7adef84be9dbecef6e577))
* fix long-running result replay ([895827e](https://github.com/google/adk-kotlin/commit/895827eb00fec744b296c07669d81bb13844d788))
* fix per-turn loop termination for tool confirmations ([8e31b5b](https://github.com/google/adk-kotlin/commit/8e31b5b93a04ed05916bb3309daeae79cc25f2b7))
* keep adk_request_input events in LLM context so the model sees the answer ([d28e7ed](https://github.com/google/adk-kotlin/commit/d28e7edf7600dec2ff34d7bd01462ab39f1e815a))
* make `AgentTool` run wrapped agent in an isolated session ([7b280cf](https://github.com/google/adk-kotlin/commit/7b280cfe0ed384904bf6a2ce12f1cace8719b91b))
* merge`stateDelta` into session state before `onUserMessage/agent` run ([faa9816](https://github.com/google/adk-kotlin/commit/faa98161e5a6c5e9373762d361a3d398cae8a2c2))
* pass plugins from parent to wrapped agent's runner ([e107906](https://github.com/google/adk-kotlin/commit/e107906af70b9f2e41575a2b19efbe288a99e5e8))
* scope ADK Kotlin docs release analyzer to a single language ([563a4f7](https://github.com/google/adk-kotlin/commit/563a4f72501b0cdecc35935f5dd042c24c792963))
* stop gating built-in tools on model name ([0858301](https://github.com/google/adk-kotlin/commit/0858301c26c680140b2d0e204f27d9ba8a55eee8))
* suppress function-response for long-running tools that return Unit ([1269fa6](https://github.com/google/adk-kotlin/commit/1269fa69ec668fad627f7308aeea146c1a38c60f))
* **telemetry:** drop inline_data and response_schema from traced llm_request ([553e5ed](https://github.com/google/adk-kotlin/commit/553e5ed566130aaeba3de839ace3d8ec6121588e))
* **types:** tolerate unknown FinishReason values when deserializing ([5bf2036](https://github.com/google/adk-kotlin/commit/5bf20365fe149ab68d924252dcb0af5e0589378d))
* widen ADK Kotlin Frontmatter.metadata type to Map&lt;String, Any?&gt; ([2f69ddd](https://github.com/google/adk-kotlin/commit/2f69ddd017695e58c9f3c5fd02e81bf386013e91))


### Documentation

* document the null default of Toolset.getTools readonlyContext ([f7f4e81](https://github.com/google/adk-kotlin/commit/f7f4e8136e5d54a846800e1130378daa62b0f965))

## [0.4.0](https://github.com/google/adk-kotlin/compare/v0.3.0...v0.4.0) (2026-06-22)


### Features

* add `AssetSkillSource` and introduce `SkillMdParsing` to reuse existing code ([cef3bad](https://github.com/google/adk-kotlin/commit/cef3bad84521fd5492d3cd38ba3b6d6839e75d6e))
* add `endInvocation()` to `CallbackContext` and `ToolContext` ([1bb5e3b](https://github.com/google/adk-kotlin/commit/1bb5e3ba0d38e8f2a08760769c209433d2d15065))
* add decoding of `response` wrapped confirmation response ([f123f6e](https://github.com/google/adk-kotlin/commit/f123f6e9bd3856f1520ad404a3f23b82b028e0e3))
* add filesystem-backed FileArtifactService ([affc9bf](https://github.com/google/adk-kotlin/commit/affc9bf4ace5fc385831d601facf18ea6af96658))
* add GitHub release-docs analyzer (Kotlin) ([d30f824](https://github.com/google/adk-kotlin/commit/d30f82451e736f9a4c1c06a13a045ca137587ca3))
* add LiteRT-LM model integration to Kotlin ADK ([2d9557c](https://github.com/google/adk-kotlin/commit/2d9557c047c9143debcebfb9adb299dedcb21494))
* Add maxSteps to Kotlin LlmAgent ([912379e](https://github.com/google/adk-kotlin/commit/912379ecdf2297ef69a502ffcae09455bc5b067f))
* Add outputKey to LlmAgent to save final text responses to session state ([1a16943](https://github.com/google/adk-kotlin/commit/1a169434b574946bbbf428b6e7671524e2770c2f))
* add Room storage primitives for Android sessions ([8b52926](https://github.com/google/adk-kotlin/commit/8b5292635337ec8fbccb75900e72139bde57cb2d))
* add Room-backed RoomSessionService for Android ([3371551](https://github.com/google/adk-kotlin/commit/3371551c31ed312015c815099401b69f2468118c))
* add Skills example to the examples module ([f1a88a4](https://github.com/google/adk-kotlin/commit/f1a88a4be3d571ce18154578b6ab5f0453bc5a21))
* add sliding-window event compaction strategy ([625e065](https://github.com/google/adk-kotlin/commit/625e065c16a7d6ef5771a4d2c5bc4a83f64efe16))
* Add support for outputSchema in LlmAgent ([1b94ec5](https://github.com/google/adk-kotlin/commit/1b94ec5e921a866f87b0c29a5b13bd82399e6047))
* Add UrlContextTool to ADK Kotlin ([3e7b94e](https://github.com/google/adk-kotlin/commit/3e7b94e01c06f29c83e08d7cce10f7f19e35a039))
* apply context-compaction summaries when building LLM request contents ([9c771ee](https://github.com/google/adk-kotlin/commit/9c771eef736f61c51f004729c0b91ec5c336db30))
* include thoughts and tool calls in compaction summaries, aligned with Python ([2c71902](https://github.com/google/adk-kotlin/commit/2c719026efcc2c9e4c6a5d1a7da586889201c6a7))
* move plugins and resumability configuration onto App ([c7ee0b7](https://github.com/google/adk-kotlin/commit/c7ee0b7408d99bf85284f5407fbaf87940848cfc))
* serialize the Event graph with kotlinx.serialization ([6146119](https://github.com/google/adk-kotlin/commit/614611985002e04390e5902a00e5e2cf56f75068))
* support constructing a Runner from an App ([e6f02e5](https://github.com/google/adk-kotlin/commit/e6f02e531230cd60a9635e7399023d665f5f9596))
* **telemetry:** align telemetry spans with Python ADK ([4035a3a](https://github.com/google/adk-kotlin/commit/4035a3ac0d0ff5a443dbe7a532096bb7c7f3594a))
* wire sliding-window context compaction into the runner ([65b383b](https://github.com/google/adk-kotlin/commit/65b383bf51f8932f67ae001ac533b8d3483c6b15))


### Bug Fixes

* add empty map as sentinel in `FunctionResponse` suppression in `LongRunningTool` ([ac8b9e6](https://github.com/google/adk-kotlin/commit/ac8b9e69452270ca8d2a2440e9eb720246728127))
* **agents:** emit all sub-agent events from LoopAgent before pausing or exiting ([ea10225](https://github.com/google/adk-kotlin/commit/ea102254d8573dfe7168de3d5c67a4c32366ed37))
* **agents:** keep the parent branch across agent runs and transfers ([8c41c8c](https://github.com/google/adk-kotlin/commit/8c41c8ce991c7786f7054084e74fa1e83d1aa1dd))
* exclude rewound invocations from sliding-window compaction ([fe96d97](https://github.com/google/adk-kotlin/commit/fe96d9761fcce62de01678013c7ae43b6c219eba))
* **models:** align Gemini tracking headers with other ADK SDKs ([1d61358](https://github.com/google/adk-kotlin/commit/1d613586571fe3e4f0e27838039330bab5da9785))
* **runners:** no-op when resuming an already-final invocation ([b8cb0bb](https://github.com/google/adk-kotlin/commit/b8cb0bbc3b68d49c2c3d92f2de3aa8adb3bd02bb))
* support custom name and description in @Tool annotation ([8bed997](https://github.com/google/adk-kotlin/commit/8bed9976a1b2874e515a97e1280f62b88f5f1097))
* **telemetry:** align execute_tool span name with Python/Java ADK ([501b618](https://github.com/google/adk-kotlin/commit/501b6183536588a0d5f41270bcd48c701c05f17e))
* **telemetry:** emit OpenTelemetry spans on Android ([0ccce75](https://github.com/google/adk-kotlin/commit/0ccce759be48b5afa0186c92f1acb543b8bd7e92))
* **telemetry:** set gen_ai.tool.type to the tool class name ([fe0cbff](https://github.com/google/adk-kotlin/commit/fe0cbff99d4d460a8abe5b5e6598cf56fd1aff4b))
* **telemetry:** use gcp.vertex.agent as the instrumentation scope name ([19de1c2](https://github.com/google/adk-kotlin/commit/19de1c2caca8600d4d052537fd88c073763d36a7))


### Documentation

* add a limitation remark about session persistence in Firebase ([8fc1d2e](https://github.com/google/adk-kotlin/commit/8fc1d2e35927353c7692a2ed2b38e0416de4738f))
* add an on-device Room session example app ([ce49924](https://github.com/google/adk-kotlin/commit/ce499247d1acfa3e02183786413446dc3879705c))
* **telemetry:** clarify captureMessageContent intentionally defaults off ([d7a5a14](https://github.com/google/adk-kotlin/commit/d7a5a148e52ba2eca3e40cd822bd449f33e2b882))

## [0.3.0](https://github.com/google/adk-kotlin/compare/v0.2.1-SNAPSHOT...v0.3.0) (2026-06-12)


### Features

* A2A Agent remote sample added ([ab34dd8](https://github.com/google/adk-kotlin/commit/ab34dd8507cb70aa89c13a173467abde71a28d57))
* Add AgentTransferDemoAgent for demonstrating agent-to-agent transfer ([00a02e2](https://github.com/google/adk-kotlin/commit/00a02e27b3cf875ba0cac42ed81ca11a749cf76c))
* Add GoogleSearchExample to the examples ([09bc61c](https://github.com/google/adk-kotlin/commit/09bc61c79e6755172948b7dcf308d3b7e8114577))
* Add HitlDemoAgent example ([dd75810](https://github.com/google/adk-kotlin/commit/dd758100d653a3c4098a295e139a0988d6592971))
* add Runner.rewindAsync to undo session state and artifacts ([96c6319](https://github.com/google/adk-kotlin/commit/96c63191fa43677a3ea2cd9b7b7467cd7befa098))
* Add TelemetryDemoAgent example ([d9ac998](https://github.com/google/adk-kotlin/commit/d9ac99877aa4d31ef32bf20a36d7ce56bc822561))
* introduce App data class for Kotlin ADK ([e86d9f6](https://github.com/google/adk-kotlin/commit/e86d9f68e0e78d7f7ef2711c6b4489198b9d1613))
* introduce EventCompaction and add it to EventActions ([aeb43b5](https://github.com/google/adk-kotlin/commit/aeb43b533c52299a59a815fc3d37021a7dd6d798))
* introduce EventSummarizer interface ([5fc6b14](https://github.com/google/adk-kotlin/commit/5fc6b147b090daa5cdd437df68a258400652015e))
* introduce LlmEventSummarizer ([9c50e12](https://github.com/google/adk-kotlin/commit/9c50e12ed108db0f47c4fef800394b8cde9449b9))


### Bug Fixes

* honor rewindBeforeInvocationId in HistoryRewriterProcessor ([33195bf](https://github.com/google/adk-kotlin/commit/33195bfe51828a8b7b6b49b7d85c57d96c7b80a6))
* make `NewFileSystemSource.kt` compatible with AndroidSDK 26+ ([04195c1](https://github.com/google/adk-kotlin/commit/04195c10ceb4da49ef7ae761365a75c68de9278d))
* Update tracing in GenaiPrompt: redact prompts and function calls ([a93e5d6](https://github.com/google/adk-kotlin/commit/a93e5d639c31c4dc760a308b53ec6e8a2d1d6310))

## [0.2.0](https://github.com/google/adk-kotlin/compare/v0.1.1...v0.2.0) (2026-05-26)


### Features

* Added structural agent demos: LoopAgentDemo, ParallelAgentDemo, and SequentialAgentDemo ([2a93053](https://github.com/google/adk-kotlin/commit/2a9305317766b094563cee13f7c3823c4738c62e))
* Add a new example agent demonstrating callbacks ([9183250](https://github.com/google/adk-kotlin/commit/918325061412ef62f32c1d958a5927328b9c9bfa))
* Add a new ReportGeneratorAgent example ([c6ea965](https://github.com/google/adk-kotlin/commit/c6ea96552ca259ff047a63cd04eac177ea8daac4))
* Add input schema validation to AgentTool ([3df572f](https://github.com/google/adk-kotlin/commit/3df572f86ef795682b92461e774dca5e8b837f5b))


### Bug Fixes

* exclude protobuf-java transitive dependency in android ([3b2100c](https://github.com/google/adk-kotlin/commit/3b2100c2efd67489f372ad1336cefd5ae7ee0ec0))
* **processor:** support Map&lt;String, Any&gt; and List&lt;Any&gt; as @Tool return types ([26c3f9d](https://github.com/google/adk-kotlin/commit/26c3f9d8231828c323e0329cb0d969f3670e322b))

## 0.1.0 (2026-05-19)

ADK Kotlin 0.1 release. Provides core features for building AI agents on JVM and Android, including:
* LLM agents, custom agents
* Multi - agent orchestration
* Function tools, Agent Skills, and long-running operations
* In-memory session and memory services
* Model integrations: 
  * Gemini on JVM/Android (Google GenAI SDK, Firebase AI),
  * On-device Gemini Nano and Gemma (ML Kit)
* ADK web UI interface

For full details, please visit the official documentation at https://adk.dev.

**Full Changelog**: https://github.com/google/adk-kotlin/commits/v0.1.0
