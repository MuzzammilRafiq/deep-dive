# AGENTS.md

## Overview & Stack

**deep-dive** is a standalone, 100% on-device Android agentic phone-control app (forked from `OpenPhoneUse`). The app is Gemini Live plus Settings: there is no text chat. All phone perception and gesture control run on-device via Android's `AccessibilityService`; LLM calls go to the cloud.

- **Package & Identity:** `applicationId = "com.deep.dive"`, app label `deep-dive`, Kotlin `namespace = "com.deep.dive"`. Co-installable alongside original `OpenPhoneUse` (`com.phoneuse`) with completely isolated Android sandbox storage (`chat.db`, `usage.db`, DataStore, Keystore, `FileProvider` `${applicationId}.attachments`).
- **Toolchain:** Kotlin `2.5.0`, AGP `9.5.3`, Gradle `9.9.4`, Java 17 target, Jetpack Compose (`compose-bom 2026.09.00`), OkHttp `5.5.1`, Kotlinx Serialization `1.13.0`, DataStore, SQLite.
- **Primary Target Device:** Samsung Galaxy S24 Ultra (`SM_S928B`, `arm64-v8a`, Android 14+ / API 34+). Debug builds optimize specifically for this device (`minSdk = 34`, `arm64-v8a` only, `en` resources only, uncompressed DEX, Compose source/trace markers off, `-Xbackend-threads=4`, `aboutlibraries` plugin release-only).

## Commands

```bash
# Run full JVM unit test suite (~1,440 tests)
./gradlew testDebugUnitTest

# Fast incremental debug APK (app/build/outputs/apk/debug/app-debug.apk)
./gradlew assembleDebug

# Verify R8 shrinking after ProGuard/dependency edits
./gradlew :app:minifyReleaseWithR8

# Install over Wireless ADB (find/reconnect IP:port from Developer Options -> Wireless debugging)
~/Library/Android/sdk/platform-tools/adb devices -l
~/Library/Android/sdk/platform-tools/adb connect <ip>:<port>
~/Library/Android/sdk/platform-tools/adb -s <ip>:<port> install -r app/build/outputs/apk/debug/app-debug.apk

# Pull verbose on-device logs (Settings > Logs) and open log.html
scripts/pull-logs.sh          # newest session
scripts/pull-logs.sh --all    # all sessions
```

## Architecture & Key Packages

All sources live under `app/src/main/java/com/deep/dive/` (tests under `app/src/test/java/com/deep/dive/`).

- **`app/`:** Process singletons (`AppGraph`), settings (`SettingsStore`), model provider wiring (`ModelProviders`, `ModelBackend`), execution orchestration (`AgentRunner`, `OverlaySession`).
  - *Important:* `AgentRunner.runBody` is close to a D8 register limit that can trigger `VerifyError` on device—keep new logic extracted into small helper methods.
- **`live/`:** Gemini Live (`BidiGenerateContent` WebSocket) voice-to-phone-control subsystem.
  - `LiveContracts.kt`: Shared interfaces (`LiveSessionController`, `LiveTransport`, `LiveAudioIO`, `LiveForegroundHost`, `LiveUiState`, `LiveTaskMode`).
  - `GeminiLiveClient.kt`: `v1beta BidiGenerateContent` WebSocket client with `contextWindowCompression` (`slidingWindow`), `sessionResumption`, `inputAudioTranscription`, `outputAudioTranscription`, thought filtering, and `NON_BLOCKING` tool support.
  - `LiveAudioEngine.kt`: 16 kHz mono PCM capture (`AudioRecord`) and optional 24 kHz playback (`AudioTrack`). Defaults to `playAudio = false` (silent text-only replies on screen, `VOICE_RECOGNITION` source, no `MODE_IN_COMMUNICATION` hijack, no echo gating).
  - `LiveCallService.kt`: `FOREGROUND_SERVICE_TYPE_MICROPHONE` + wake/Wi-Fi locks so the mic and WebSocket stay alive while deep-dive operates other apps.
  - `LiveRecovery.kt`: What survives a broken connection (retry waits, the open request and its steps) and the per-minute token count in the log.
  - `GeminiLiveController.kt`, `LiveDirectExecutor.kt`, `LiveDelegateBridge.kt`, `LiveToolSchemas.kt`: Coordinates **Direct** and **Delegate** execution modes.
- **`agent/`:** Core loop (`AgentLoop`), tool execution (`ToolExecutor`, `ToolRegistry`, `ScreenToolSpecs`), loop/revisit tracking (`ScreenJournal`), speculative reload watch (`ScreenWatch`), and safety (`RiskJudge`, `ConfirmPolicyGate`, `UserGate`).
- **`service/` & `screen/`:** On-device perception and gestures (`PhoneUseAccessibilityService`, `AccessibilityDeviceController`, `AccessibilityTreeReader`, `IdleWaiter`, `MarkPainter`, `VisualHash`, `ScreenCoordinates`, `TreeCompressor`, `ScreenBusy`, `NodeMatch`).
- **`overlay/`:** Accessibility overlays (`OverlayManager` for touch blocking, edge glow, touch marks, and the steering dock; `LiveBubbleOverlay` for the always-on single circular floating Live bubble).
- **`chat/` & `memory/`:** Stored conversations (`chat.db`; Delegate runs and their history) and user memories. There is no chat screen.
- **`model/` & `auth/`:** Cloud clients (`OpenAiResponsesClient`, `ChatCompletionsClient`, `LoggedModelClient`) and ChatGPT OAuth PKCE (`PlanAuth`, `LoopbackServer`).
- **`log/`:** Verbose diagnostic logger (`Log`, `AppLog`, `LogStore`, `LogPage`, `LogSetup`, `LogRedact`, `HttpLog`, `TapLog`, `LogActivity`). Writes `log.txt`, `log.html`, and `shots/` under `/sdcard/Android/data/com.deep.dive/files/logs/`.
- **`ui/`:** Jetpack Compose UI (`MainActivity`, `ui/theme/`, `ui/live/LiveVoiceScreen.kt` as the home screen, `ui/settings/`, `ui/memory/`, `ui/usage/`).

## LLM Providers & Gemini Live Rules

- **Exactly two providers (`AuthMode`):**
  1. `AuthMode.CHATGPT` — ChatGPT subscription OAuth (`PlanAuth` → `OpenAiResponsesClient`).
  2. `AuthMode.GEMINI` — Gemini API key (`ChatCompletionsClient` for REST; `GeminiLiveClient` for Live).
  - Do not reintroduce removed providers (`API_KEY`, `CLAUDE`, `GROK`, `COMPATIBLE`, `anthropic-java`, `kotlin-reflect`).
  - `SettingsStore.providerKey(AuthMode.GEMINI)` is stored independently of `authMode`, so users can stay signed into ChatGPT as the task backend while supplying a Gemini API key for Gemini Live.
- **Gemini Live wire constraints:**
  - Free Tier Live models (`gemini-3.8-live`, `gemini-4-live`, `gemini-2.5-flash-native-audio-latest`) reject `responseModalities: ["TEXT"]` with close code `1007`. Keep `responseModalities: ["AUDIO"]` + `outputAudioTranscription: {}` on the wire and mute speaker output client-side (`playAudio = false`) for silent text-only replies.
  - `-thinking` Live models (e.g. `gemini-3.8-live-extended-thinking`) do not call `NON_BLOCKING` async tools—disable `behavior: "NON_BLOCKING"` and send async updates as text notes instead (`isThinkingLiveModel()`).
  - Functions run async by default on current Live models. Direct tools must be declared `behavior: "BLOCKING"` (except on `-thinking` models, which reject it), since each step is chosen on the screen the last one returned.
  - Gemini closes a session (1008, no `GoAway`) after 120 s without client messages; pings don't count. `GeminiLiveController.keepAlive` covers muted calls, so never stop sending audio without it.
  - Stop (`GeminiLiveController.stopTask`) must still answer every open tool call, as Gemini waits for it; `Call.halted` refuses further calls until the user speaks again.
  - A connection that breaks mid-call is dialed again with the resumption handle (`LiveRecovery.kt`: `RetrySchedule`, `OpenRequest`). Steps already done are told to the new session, never repeated by the app.
  - Respect the Free Tier **65K TPM** ceiling on `gemini-3.8-live` / `gemini-4-live`: keep `contextWindowCompression` enabled, tool schemas concise, screen trees capped (trimmed to `TIGHT_TREE_CHARS` with speculative refreshes skipped when rolling 1-minute usage reaches `TOKENS_TRIM` = 45K), and screenshots event-driven (not continuous video).
- **Live execution modes (`LiveTaskMode`):**
  - `DIRECT`: Gemini Live calls compact screen tools directly (`LiveDirectExecutor`), using quick settles (`settleQuick`, no `ScreenWatch`), command revalidation, and bounded late-screen refreshes.
  - `DELEGATE`: Gemini Live talks and delegates tasks to `AgentRunner` (`run_phone_task`, `steer_phone_task`, `check_phone_task`, `answer_task_approval`, `stop_phone_task`). `LiveDelegateBridge` keeps the tasks in line (`run_phone_task` during a run queues, `steer_phone_task` changes the running one) and hands them to `AgentRunner` (`LeftTask`) when the call is lost. Every run comes from Live: it stays in the target app, observes the current screen first when over another app, skips result notifications while the call is active, and passes recent Live transcript context.

## Removed on purpose

Routines and reminders, home-screen widgets, nudges, notification analysis, Today and the daily summary, Google and MCP connectors, the side-button assistant, dictation, the chat UI and its result cards (`show_card`), foldable layouts and Arabic. Do not bring them back by merging upstream. Their stored data is cleaned up on upgrade (`SettingsStore.RETIRED_*`, `AppGraph.dropRetiredFiles`, schema v10).

## Screen Control, Vision & Overlays

- **Unified coordinate space:** All model-facing coordinates (both `AgentLoop` and Live `DIRECT` mode) use normalized **`0..1000`** via `ScreenCoordinates`, converted at the `ToolExecutor` boundary to display pixels. `MarkPainter` scales element bounds independently on X and Y onto the captured bitmap.
- **Coordinate gestures:** Explicit `(x, y)` taps/long-presses always dispatch real touch gestures (`device.tap` / `device.longPress`) and never fall back to container `ACTION_CLICK`.
- **Visual change & freshness:**
  - `VisualHash` computes a perceptual hash on raw screenshots before painting numbered marks; `ToolExecutor.unchanged()` and `ScreenJournal` combine tree + visual hash + coordinates/direction so canvas/game/WebView updates are detected accurately.
  - `IdleWaiter` extends settling up to `busyCapMs` while `ScreenBusy.isBusy()` sees a spinner/loading label, and `AccessibilityDeviceController` resynchronizes tree + screenshot if UI events arrive mid-capture.
- **Overlays during Live:**
  - `LiveBubbleOverlay` stays always-on over other apps as a single draggable 44 dp mic orb, always dark. It opens Stop/End controls on tap (the mic then mutes), becomes a text panel for each assistant reply (`replyShownMs`), and turns into `AskCard` while `pendingApproval` is set: the dock is hidden during a call, so nothing else there can take an answer.
  - Pulses over other apps are stepped (`SteppedPulse.kt`, ~15 Hz), never `rememberInfiniteTransition`, which holds the panel at 120 Hz. Pausing an overlay's lifecycle stops Compose's frame clock but not a `delay` loop.
  - `OverlayManager` suppresses the bottom `PhoneUse dock` whenever `AppGraph.live.state.value.active` is true, and hides both overlays (`captureDepth > 0`) before every screenshot capture.
- **Action confirmations:** `RiskyActionsGate` decides for both modes: MONEY and final DELETE always ask, SEND asks while `SettingsStore.confirmSend` is on, SECURITY and CHANGE go ahead. `ToolExecutor` finds them by keywords (`inlineRisk = false`), and `trustUserAuthorized = false`, as the voice model wrote the task. `approvalQuestion` words the card.

## Logging & Debugging Conventions

- Prefer `com.deep.dive.log.Log` over `android.util.Log` in app code so entries land in both logcat and the on-device HTML/text verbose log (`AppLog`).
- Never bypass `LogRedact` or log raw auth headers, OAuth tokens, or API keys.

## Guardrails

- **Git branch:** Commit only on `main` (do not create or switch to other branches) unless the user explicitly asks otherwise.
- **GitHub APK uploads:** Before uploading a new or replacement APK to GitHub, increment `versionCode` and bump `versionName` in `app/build.gradle.kts`. Rebuild the APK and verify that its embedded version code and name match the updated values before uploading.
- **Secrets:** Never print, stage, or commit API keys, tokens, `key.txt`, `local.properties`, or keystore files.
- **Own-package checks:** Always use `com.deep.dive.BuildConfig.APPLICATION_ID` (never hardcoded `"com.deep.dive"`) when ignoring or matching deep-dive's own package name.
- **Unit test locale & pins:** `app/build.gradle.kts` pins JVM unit tests to `ko-KR`, and many existing tests assert Korean strings—keep `tr(en, ko)` intact unless migrating tests deliberately. Update `app/src/test/java/com/deep/dive/agent/ToolSpecsPinTest.kt` whenever tool schemas change.
- **Verification:** Run `./gradlew testDebugUnitTest assembleDebug` after code changes and verify zero test failures before finishing.
