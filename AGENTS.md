# AGENTS.md — flutter_native_callkit

Instructions for any coding agent (Claude Code, Codex, Cursor, …) working in this repository.
Integrating the plugin into another app instead? This file is not for you: follow `Docs/INTEGRATION.md`.
Claude Code reads `CLAUDE.md`, which imports this file and `CONVENTIONS.md`.

## What this is

A Flutter plugin that puts a messenger's voice calls on the system call UI (no video, by design):
**CallKit + PushKit on iOS**, **Jetpack `androidx.core:core-telecom` on Android**.
It replaces `flutter_callkit_incoming` in SnowChat (an E2EE messenger), but has no
SnowChat-specific code: anything app-specific comes in through configuration
(`Info.plist` / manifest `meta-data` / resources) or through the Dart API.

- License: Apache-2.0 (`LICENSE`, `NOTICE`). Public since 2026-12-21.
- Owner and sole author: Kennt Kim (Calida Lab).
- Status: 1.1.0 (2026-12-21; the API in Docs/PROTOCOL.md is stable, breaking it needs 2.0.0) — design 8th revision; device tests (P2 iPhone, P3 Android) and the SnowChat integration (P4) done;
  in production in SnowChat since build 1031 (2026-12-21).

## The design is the specification

The design document is the source of truth. Read the relevant section **before** changing code,
and change the design first when the code has to differ from it.

- Design: `Docs/DESIGN.md` — read this one if you are not the owner. The original is
  `SnowChat-voip/Documentation/TO-DO/2026-12-18-native-callkit-design.md` (owner's private repository; written in
  Korean). Audit reports and investigations sit next to it in
  `2026-12-18-native-callkit/`. The public contract is `Docs/PROTOCOL.md`; the English edition of the design is
  `Docs/DESIGN.md` (keep it in step when the design changes).
- Confirmation tests behind each decision are in the design's §15.4 (S-1 … S-14). The probe apps that ran
  them are in `probes/` (not part of the plugin, never shipped).

## Invariants (design §2) — never break these

| # | Rule |
|---|---|
| I-1 | A call's id is the app's `callId` (lowercase UUID) on every path. Reporting a known id again only refreshes the display. An id that ended less than 35 s ago is refused (`alreadyEnded`). |
| I-2 | One call at a time. A report or start for **another** id while a call is alive fails with `busy` before any notification, ringtone or Telecom registration. CallKit does **not** enforce this (it accepts a second call even with `maximumCallGroups = 1`). The plugin never sends anything to the remote side. |
| I-3 | A bad id is a defined error, never a crash. |
| I-4 | No system call history: iOS `includesCallsInRecents = false`; Android self-managed only, `isLogExcluded` where available; no call-back handler. |
| I-5 | Calls are shown anonymously; a name only via `updateLabel` or an outgoing call's `startOutgoing(label:)`, held in memory. Android notifications are always anonymous (D-15). |
| I-6 | No call id, nonce, name or token in any log of any build. A random per-call tag is allowed. |
| I-7 | No call data on disk. Records and tombstones live in process memory; after the end, at most 35 s, without names. |
| I-8 | While a CallKit call exists, neither plugin nor app calls `AVAudioSession.setActive`. Speaker = `overrideOutputAudioPort` only. Single instrumented exception: design §6.3 "didActivate never came". |
| I-9 | Every PushKit push that must be reported is reported to CallKit before its completion handler runs, or iOS kills the app. |
| I-10 | Exactly one end event per call, with an `EndCause`. |
| I-11 | Android: the plugin never opens an Activity that hosts Flutter and never creates a second engine. |
| I-12 | Tests travel with the code. What cannot be unit-tested is in the device test table. |
| I-13 | One mute source per call: the record's `muted` (on iOS, CallKit's). The app asks with `setMuted` and follows only `MuteChanged` / `calls().muted`. |

## Layout (design §3)

```
lib/                       Dart API (NativeCallKit), sealed CallEvent, CallSnapshot, EndCause, CallKitException
ios/flutter_native_callkit/Sources/flutter_native_callkit/
                           SwiftPM target (also used by the podspec): CallStore (serial queue), ProviderController
                           (CXProvider/CXCallController), PushController (PKPushRegistry), EventHub, Tones,
                           SystemPorts (the seams the tests fake), NativeCallKit (public host API)
example/ios/RunnerTests/   XCTest with fakes for CXProvider / CXCallController / audio session / scheduler
android/src/main/kotlin/com/calidalab/nativecallkit/
                           CallController (all rules), CallStore, TelecomPort (core-telecom), CallService (FGS),
                           CallNotifications (CallStyle), CallActivities (native, no Flutter), AcceptGrant,
                           EventHub, Ringer/TonePlayer, CallKitCore (process core + public host API)
android/src/test/          JUnit / Robolectric
test/                      Dart unit tests
example/                   Runs the device test table (Android: adb TestCallTrigger for incoming test calls)
scripts/                   check_conventions.sh, git hooks (install_hooks.sh)
probes/                    Throw-away confirmation-test apps (not built with the plugin)
```

## Pinned platform facts (from confirmation tests — do not "fix" them back)

- iOS: `UIBackgroundModes` must contain `voip`, or callservicesd refuses CallKit with no error (S-12).
- iOS: close the PeerConnection **before** disposing tracks; the other order makes WebRTC call
  `setActive(false)` under CallKit and the activation count stays wrong for the life of the process (S-6).
- iOS: `flutter_webrtc` `Helper.setSpeakerphoneOn` leaks +1 on the RTCAudioSession activation count — never use it (S-6 ⑥).
- iOS: CallKit mute makes iOS mute the app's audio input itself until all calls end (S-9a).
- Android: microphone FGS type is refused while ringing; allowed after a **Telecom** answer even when the app is not visible;
  an app-side `answer()` from the background stays silent on Android 17 (S-2). Answer only through Telecom or a visible Activity.
- Android: under a Telecom call `Helper.setSpeakerphoneOn` has no effect; use `requestEndpointChange` (S-5).
- Android: ConnectionService (backwards-compat) path only; the 34+ transactional path cannot start the FGS without an FCM allow-list window (S-10).
- Android: notification buttons are never broadcasts (S-4, trampoline rules). Answer is `getActivity`; Decline / Hang up are
  `getService` while a host is alive (the lock screen asks an unlock for any Activity PendingIntent, §15.8) and
  `getActivity` to `DeclineActivity` without one (only an Activity can wake the engine).
- Android: `androidx.core:core-telecom` is pinned to **1.1.0** (1.2.0-alpha needs compileSdk 37 / AGP 9.1). minSdk 26.

## Working rules

- **No guess-debugging.** Read the code and the logs, confirm the cause from evidence, then fix.
- **No technical debt, no scaffolding to "replace later".** Implement the durable design; if a shortcut exists, mention it, don't ship it.
- **Docs first.** Non-trivial changes: design note → review → code → two reviews (static and dynamic).
- **Every change carries tests** (Dart, XCTest, JUnit/Robolectric) or a row in the device test table.
- **Dependencies:** none beyond Flutter, AndroidX (core-telecom, core, lifecycle) and Apple frameworks without the owner's
  approval and an audit (what we call reaches a real platform call, tests, no secrets, state model, maintainer response, transitive deps).
- **Never commit, push, tag or publish** unless the owner asks, each step separately. Commit directly to `main`.
  **Never add a `Co-Authored-By` trailer** or any AI attribution.
- No secrets, keys, device logs with identifiers, or real tokens in the repository (probe logs included).
- Code, comments, identifiers, strings, commit messages: **English**. Talk to the owner in Korean.
- Follow `CONVENTIONS.md` (file headers, naming, threading, logging, errors, tests).

## Commands

```bash
bash scripts/check_conventions.sh                     # headers, English only, logging bans, TODO docs
flutter analyze && flutter test                       # Dart
cd example && flutter build ios --simulator --debug   # iOS compile check
cd example/ios && xcodebuild test -workspace Runner.xcworkspace -scheme Runner -destination 'platform=iOS Simulator,name=iPhone 17,OS=27.2'
cd example/android && ./gradlew :flutter_native_callkit:testDebugUnitTest   # Android unit tests
```
Toolchain: Flutter 3.47.9, AGP 8.11.1, Gradle 8.14, Kotlin 2.2.20, compileSdk 36, minSdk 26, JVM 17, Xcode 27.
The Flutter tool warns that AGP 8 / Kotlin 2.2 support will be dropped; the pins stay until core-telecom 1.2 is stable
(it needs compileSdk 37 / AGP 9). Build the example with `--android-skip-build-dependency-validation`.
Run `scripts/install_hooks.sh` once per clone.
