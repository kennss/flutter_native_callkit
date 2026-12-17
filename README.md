# flutter_native_callkit

Native call screens for Flutter: **CallKit + PushKit on iOS**, **Jetpack Core-Telecom on Android**.

> **Status: design stage, not usable yet.** There is no API to depend on.

## Goals

- **One call at a time, by design.** Every action names its call by UUID; there is no global "current call" state.
- **Private by default.** No entries in the system call log unless the app asks for them; no caller details in logs.
- **The platform owns the audio session.** The plugin never activates the iOS audio session itself; it hands over the one CallKit activates.
- **Small surface, tested.** Only what a messenger's voice and video calls need, with tests on both platforms.

## Platforms

| | Framework | Notes |
|---|---|---|
| iOS | CallKit, PushKit | VoIP push reported to CallKit within the time iOS allows |
| Android | `androidx.core:core-telecom` | ConnectionService below Android 14, the platform's call APIs from 14 on (handled by the library) |

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
