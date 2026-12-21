# flutter_native_callkit

[![ci](https://github.com/kennss/flutter_native_callkit/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/kennss/flutter_native_callkit/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/kennss/flutter_native_callkit)](https://github.com/kennss/flutter_native_callkit/releases)
[![license](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
![platforms](https://img.shields.io/badge/platforms-iOS%2015%2B%20%7C%20Android%208%2B-lightgrey)

Native call screens for Flutter messengers: **CallKit + PushKit on iOS**, **Jetpack Core-Telecom on Android**.

One call at a time, every action naming its call by id, nothing written to the system call log, and the
platform owning the audio session.

> **Status: 1.0.0** (2026-12-21). In production in [SnowChat](https://github.com/kennss/SnowChat-Client), an
> end-to-end encrypted messenger, on Android and iPhone. The API is stable: a breaking change comes only with a new
> major version. The contract is [Docs/PROTOCOL.md](Docs/PROTOCOL.md); the design behind it is
> [Docs/DESIGN.md](Docs/DESIGN.md). Changes: [CHANGELOG.md](CHANGELOG.md).

## Screens

On iPhone the plugin uses the system CallKit screens, the same ones a phone call shows. On Android an incoming call is
a call-style notification and the plugin's own full screen:

| iPhone, locked (CallKit) | Android, full screen (also over the lock screen) | Android, answering |
|---|---|---|
| <img src="Docs/images/ios-incoming-locked.png" width="200" alt="iPhone lock screen: CallKit incoming call with slide to answer"> | <img src="Docs/images/android-incoming-screen.png" width="200" alt="Android full-screen incoming call with the app icon, the label, Decline and Answer"> | <img src="Docs/images/android-incoming-answer.gif" width="200" alt="Reporting an incoming call, opening the full screen and answering it"> |

Android, app in use:

<img src="Docs/images/android-incoming-notification.png" width="400" alt="Android heads-up call notification with Decline and Answer">

The iPhone picture is SnowChat 1031 with the caller's name replaced. The Android pictures are the example app on the
stock emulator (API 36): the label is the anonymous default because the example sets none, and the icon is the host
app's. Colours, strings and the layout can be overridden (see below). The plugin's Android screens block screenshots
(`FLAG_SECURE`), so those were captured from the emulator host, not on the device.

## Why this exists

I built SnowChat on [flutter_callkit_incoming](https://github.com/hiennguyen92/flutter_callkit_incoming), the most
widely used Flutter call plugin, and I am grateful to its authors: it got our calls working. Over time, though,
most of our call debugging came down to how the plugin was built rather than to single bugs:

- **One global "current call".** Call state lived in a single shared slot, so overlapping events from two calls, or
  from a call that had just ended, could act on the wrong one.
- **Events reached only one listener.** Each new subscription replaced the native event sink, so a second listener
  silently took the events away from the first.
- **The Android side was not a real Telecom integration.** It registered a phone account, but the incoming-call and
  connection callbacks were empty. I implemented the self-managed ConnectionService, and it was merged upstream
  ([#809](https://github.com/hiennguyen92/flutter_callkit_incoming/pull/809)).
- **Audio session ownership.** On iOS, the plugin and CallKit both activated the audio session, which caused race
  conditions that dropped calls.

Each fix was possible on its own, and I sent them upstream as pull requests
([#809](https://github.com/hiennguyen92/flutter_callkit_incoming/pull/809),
[#906](https://github.com/hiennguyen92/flutter_callkit_incoming/pull/906),
[#907](https://github.com/hiennguyen92/flutter_callkit_incoming/pull/907)). Making calls per-id, keeping the record
in one owner, and moving Android to Jetpack Core-Telecom would mean rewriting the plugin's core, which a pull request
cannot do. So this plugin was written from scratch for one use case, a messenger's voice calls.

## What it does

| | iOS | Android |
|---|---|---|
| System call UI | CallKit | Jetpack `androidx.core:core-telecom` 1.1.0 (self-managed) |
| Wake-up push | PushKit, reported to CallKit before the push handler returns | Your FCM data message → `reportIncoming` |
| Lock screen | CallKit | Full-screen incoming screen, answer without unlocking, your app over the lock screen during the call |
| Audio | CallKit activates the session; the plugin hands each step to your audio stack | Telecom routes audio; speaker / Bluetooth / wired through `setSpeaker` |
| Proximity | CallKit turns the screen off at the ear | The plugin turns it off while the call is on the earpiece |
| Call history | None (`includesCallsInRecents = false`) | None (self-managed, not logged) |

Rules that hold on both platforms:

- **One call at a time.** Reporting or starting a second call while one is alive fails with `busy` before anything
  rings. Calls are named by a lowercase UUID you choose.
- **Exactly one end per call**, with a cause (`EndCause`). An id that ended less than 35 s ago is refused
  (`alreadyEnded`), so a late push cannot ring a call that is over.
- **Private by default.** A call is shown anonymously ("<App> Call") unless you set a label; labels live in memory
  only. Android notifications are always anonymous. No id, name, token or push payload is ever logged.
- **Nothing on disk.** Call records live in process memory.

Not included: video calls, group calls, holding or swapping calls, DTMF.

## Requirements

- Flutter 3.47 or later, Dart 3.11 or later
- iOS 15.0 or later
- Android 8.0 (API 26) or later (the plugin compiles against SDK 36)

## Install

From [pub.dev](https://pub.dev/packages/flutter_native_callkit):

```bash
flutter pub add flutter_native_callkit
```

Or as a git dependency pinned to a release tag or, stricter, to its commit:

```yaml
dependencies:
  flutter_native_callkit:
    git:
      url: https://github.com/kennss/flutter_native_callkit.git
      ref: v1.0.0          # or the tag's commit sha
```

## iOS setup

1. **Capabilities:** Push Notifications, and Background Modes with *Voice over IP* and *Audio*.
2. **Info.plist:** `NSMicrophoneUsageDescription`, and `UIBackgroundModes` containing `voip` and `audio`. The
   plugin checks both at start and fails loudly in debug builds when one is missing. Optional settings go in a
   `NativeCallKit` dictionary:

   | Key | Default |
   |---|---|
   | `AnonymousLabel` | "<display name> Call" |
   | `RingtoneSound`, `RingbackSound`, `BusySound` | system ringtone, generated 425 Hz tones |
   | `IconTemplateImage` | none |
   | `RingSeconds` | 35 (5–120) |
   | `PreferredSampleRate`, `PreferredIOBufferDuration` | 48000, 0.02 |

3. **AppDelegate:** start the plugin before `didFinishLaunching` returns, with a push delegate (turns a VoIP push
   into a call id) and a host delegate (receives the audio steps):

```swift
import flutter_native_callkit

final class PushDelegate: NativeCallKitPushDelegate {
    func nativeCallKitDecide(_ payload: [AnyHashable: Any]) -> NativeCallKitPushDecision {
        guard let id = payload["callId"] as? String else { return .reportAndFail }
        return .report(callId: id, extra: [:])
    }
}

final class HostDelegate: NativeCallKitHostDelegate {
    func nativeCallKitAudio(_ step: NativeCallKitAudioStep, callId: String) {
        // Forward to your audio stack, e.g. WebRTC's RTCAudioSession:
        // .activate(session) → audioSessionDidActivate(session) + isAudioEnabled = true, and so on.
    }
    func nativeCallKitDidAnswer(callId: String) {}
    func nativeCallKitCallDidEnd(callId: String) {}       // begin a background task here …
    func nativeCallKitEndAcknowledged(callId: String) {}  // … and end it here
}

// in application(_:didFinishLaunchingWithOptions:)
NativeCallKit.start(pushDelegate: pushDelegate, hostDelegate: hostDelegate)
```

iOS requires every VoIP push to report a call; `.reportAndFail` reports one and ends it at once for a push you
cannot use. Send the token from `NativeCallKit.voipToken()` (and later `VoipToken` events) to your server.
A development-signed build gets a sandbox VoIP token: test locked-phone pushes with a TestFlight or Ad Hoc build.

## Android setup

The plugin's manifest brings its permissions (`MANAGE_OWN_CALLS`, the phone-call and microphone foreground
service types, `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT`, `WAKE_LOCK`, `VIBRATE`), its call service and its
Activities. In your app:

1. **Register the host Activity** and let a call show it over the lock screen:

```kotlin
class MainActivity : FlutterActivity() {
    private val grantListener = AcceptGrant.Listener { applyGrant(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeCallKit.registerHost(this)
        val grant = NativeCallKit.acceptGrant(this)
        grant.addListener(grantListener)
        applyGrant(grant.state)
    }

    private fun applyGrant(state: AcceptGrant.State) = setShowWhenLocked(state != AcceptGrant.State.NONE)

    override fun onDestroy() {
        NativeCallKit.acceptGrant(this).removeListener(grantListener)
        super.onDestroy()
    }
}
```

2. **Ring from a push:** in your FCM background handler, call `NativeCallKit.reportIncoming(id)`. Reporting the same
   id again from the app later is harmless.
3. **Full-screen permission (Android 14+):** without it the lock screen shows only a notification. Check
   `NativeCallKit.canUseFullScreenIntent()` and send the user to `openFullScreenIntentSettings()`. Some vendors
   (Samsung) deny it by default.

Optional `<meta-data>` in `<application>`: `com.calidalab.nativecallkit.RING_SECONDS`, `SMALL_ICON`, `ACCENT_COLOR`,
`RINGTONE`, `RINGBACK`, `BUSY`, `NOTIFICATION_ID_BASE` (see [Docs/PROTOCOL.md §6](Docs/PROTOCOL.md)).

## Using it

```dart
import 'package:flutter_native_callkit/flutter_native_callkit.dart';

// Listen once, early. Every event names its call.
NativeCallKit.events.listen((event) async {
  switch (event) {
    case CallAnswered(:final id):
      await startMedia(id);                                   // your WebRTC session
      await NativeCallKit.acknowledge(id, AckKind.answered);
    case CallEnded(:final id, :final cause):
      await stopMedia(id, cause);
      await NativeCallKit.acknowledge(id, AckKind.ended);
    case MuteChanged(:final id, :final muted):
      setLocalMute(id, muted);
    case AudioRouteChanged(:final id, :final route):
      showRoute(id, route);
    default:
      break;
  }
});

// Incoming (from your push or socket):
await NativeCallKit.reportIncoming(callId, extra: {'pushNonce': nonce});
await NativeCallKit.updateLabel(callId, 'Alice');   // once you know who it is

// Outgoing:
await NativeCallKit.startOutgoing(callId, label: 'Alice');
await NativeCallKit.reportConnected(callId);        // when media flows

// During the call:
await NativeCallKit.setMuted(callId, true);
await NativeCallKit.setSpeaker(callId, true);

// Ending:
await NativeCallKit.endCall(callId, EndCause.remoteEnded);
```

- **Acknowledge** `answered` and `ended` once your app has handled them. Until then the plugin keeps them, and an
  engine that starts later (a cold start from the lock screen) receives them. `NativeCallKit.calls()` returns the
  live call and recent ends at any time.
- Errors are `CallKitException` with a `CallKitErrorCode` (`busy`, `alreadyEnded`, `platformRefused`, …).
- Ringback and busy tones: `playTone(id, CallTone.ringback)` / `stopTone(id)`.
- See [`example/`](example) for a runnable app.

## Customizing the Android screens

Override any plugin resource with one of the same name in your app:

- Strings: `nck_anonymous_label`, `nck_incoming`, `nck_answer`, `nck_decline`, `nck_hang_up`, `nck_ongoing`,
  `nck_ending`, `nck_channel_incoming`, `nck_channel_ongoing`
- Colours: `nck_incoming_background_top`, `nck_incoming_background_bottom`, `nck_incoming_text`,
  `nck_incoming_text_secondary`, `nck_answer`, `nck_decline`
- Layout: `nck_incoming_call` (keep the ids `nck_app_icon`, `nck_label`, `nck_answer`, `nck_decline`)

## Tests

```bash
flutter test                                          # Dart API
cd example/android && ./gradlew :flutter_native_callkit:testDebugUnitTest   # Android (JVM + Robolectric)
```

iOS XCTests run in the example app's scheme on a simulator. CI runs all three, plus `dart format` and `flutter analyze`, on every push and pull request. What unit tests cannot cover was
tested on devices (see Support).

## Support

**Tested on.** This plugin was built and tested while shipping a real messenger, on:

- iPhone 13 and iPad Pro, iOS / iPadOS 27
- Samsung Galaxy (SM-S731B), One UI 9 / Android 17
- the stock Android emulator, API 35 and 36

The minimum versions above (iOS 15, Android 8.0) are what the code allows, not what was tested on a device.

**Other devices.** I can only test on the devices above. Issues about other phones are fixed only when the problem
reproduces on an iPhone, a Galaxy or the stock emulator; otherwise they are closed. Pull requests that make other
devices work are welcome when they come with a test, name the device and OS version you tested on, and keep the
existing tests passing.

**Security guarantees.** The privacy rules of this plugin (nothing in the call log, no call data in logs or on disk,
lock-screen screens protected from screenshots) hold only as far as the operating system honours the platform APIs
it uses. Android builds that change Telecom, notifications, window security or logging — some vendor ROMs, custom
ROMs, rooted phones — are outside them.

## Security

Please report vulnerabilities privately — see [SECURITY.md](SECURITY.md).

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
