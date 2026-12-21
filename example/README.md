# flutter_native_callkit example

A test bench for the plugin's call screens: buttons for every Dart API call and a live list of the calls and events.
It is **not** a full messenger: it has no server, no push sending and no media (no WebRTC), so a call that
"connects" carries no audio. For wiring a real app, follow [Docs/INTEGRATION.md](../Docs/INTEGRATION.md).

## Run it

```bash
cd example
flutter run            # an Android phone or emulator (API 26+), or an iPhone / iOS simulator
```

The buttons:

| Button | What it calls |
|---|---|
| Report incoming / Start outgoing | `reportIncoming` / `startOutgoing` with a new random id |
| Connecting / Connected | `reportConnecting` / `reportConnected` |
| Label | `updateLabel` (the call shows a name instead of the anonymous label) |
| Answer | `answer` (as if your app's own screen answered) |
| Mute / Speaker on | `setMuted` / `setSpeaker` |
| Ringback / Busy tone / Stop tone | `playTone` / `stopTone` |
| End (app) / End (remote) | `endCall` with `EndCause.endedByApp` / `EndCause.remoteEnded` |
| Incoming screen | `showIncomingScreen` (Android) |
| Full-screen allowed? / VoIP token | `canUseFullScreenIntent` / `voipToken` |

## An incoming call with the app closed or the phone locked (Android)

The example has an adb-only receiver, `TestCallTrigger`, that reports a call natively — standing in for your FCM
handler. It is protected by `android.permission.DUMP`, which no ordinary app can hold (the adb shell does); do not
copy it into an app.

```bash
ID=$(uuidgen | tr 'A-Z' 'a-z')
adb shell am broadcast -n com.calidalab.flutter_native_callkit_example/.TestCallTrigger --es id "$ID"
adb shell am broadcast -n com.calidalab.flutter_native_callkit_example/.TestCallTrigger --es id "$ID" --es action end
```

Lock the phone, or swipe the app away, before the first command to see the lock-screen and cold-start paths. On
Android 14+ the full screen over the lock screen needs the full-screen intent permission (button "Full-screen
allowed?"; stock emulators grant it, Samsung phones deny it by default).

## iPhone

On iOS a call reported with "Report incoming" shows the CallKit screen. A real VoIP push needs your own push setup
(capabilities, an entitlements file, a server sending to the VoIP token), which the example does not have. A
development build gets a sandbox token, which works only with pushes sent to the APNs sandbox host
(`api.sandbox.push.apple.com`); a production token needs a TestFlight, Ad Hoc or App Store build — see
[Docs/INTEGRATION.md](../Docs/INTEGRATION.md). Audio steps are only logged: the example has no WebRTC.

## Tests

```bash
flutter test                                                                   # in the repository root: Dart
cd example/android && ./gradlew :flutter_native_callkit:testDebugUnitTest      # Android (JVM + Robolectric)
```

iOS XCTests (`example/ios/RunnerTests`) run from the Runner scheme on a simulator.
