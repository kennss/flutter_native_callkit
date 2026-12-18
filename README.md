# flutter_native_callkit

Native call screens for Flutter: **CallKit + PushKit on iOS**, **Jetpack Core-Telecom on Android**.

> **Status: 0.1.0 in development, not published.** Implemented on both platforms and tested on Android
> (emulators API 35/36, a Galaxy on Android 17); iOS device tests and the first app integration are next.
> The API may still change. The contract is [Docs/PROTOCOL.md](Docs/PROTOCOL.md).

## Goals

- **One call at a time, by design.** Every action names its call by UUID; there is no global "current call" state.
- **Private by default.** No entries in the system call log unless the app asks for them; no caller details in logs.
- **The platform owns the audio session.** The plugin never activates the iOS audio session itself; it hands over the one CallKit activates.
- **Small surface, tested.** Only what a messenger's voice and video calls need, with tests on both platforms.

## Platforms

| | Framework | Notes |
|---|---|---|
| iOS | CallKit, PushKit | VoIP push reported to CallKit within the time iOS allows |
| Android | `androidx.core:core-telecom` 1.1.0 | The ConnectionService path on every Android version (minSdk 26): the transactional path of Android 14+ cannot start the call's foreground service outside an FCM allow-list window |

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
