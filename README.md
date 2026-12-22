# deep-dive

A voice-driven Android agent that operates your phone for you. You talk to Gemini Live; it either controls the phone
itself (**Direct**) or hands the task to a backend agent such as ChatGPT (**Delegate**). Reading the screen and tapping
happen on the phone through Android's `AccessibilityService`; the model calls go to the cloud.

## Build and install

```bash
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds target Android 14+ on `arm64-v8a`. See [AGENTS.md](AGENTS.md) for the toolchain and conventions, and
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for how a request becomes taps.

## Set up

1. Open deep-dive, then the gear icon. Under **Gemini Live**, add a Gemini API key. Live needs it in both modes.
2. For Delegate, sign in to ChatGPT (or use the Gemini key) and pick the model under **AI**.
3. Under **Phone permissions**, turn on the accessibility service. The others are only needed by the tools that use them.

## License

MIT. deep-dive is a fork of [OpenPhoneUse](https://github.com/joungminsung/openphoneuse) by joungminsung; see [LICENSE](LICENSE).
