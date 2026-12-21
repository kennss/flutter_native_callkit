# flutter_native_callkit

[![ci](https://github.com/kennss/flutter_native_callkit/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/kennss/flutter_native_callkit/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/kennss/flutter_native_callkit)](https://github.com/kennss/flutter_native_callkit/releases)
[![license](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
![platforms](https://img.shields.io/badge/platforms-iOS%2015%2B%20%7C%20Android%208%2B-lightgrey)

Native call screens for Flutter messengers: **CallKit + PushKit on iOS**, **Jetpack Core-Telecom on Android**.

One call at a time, every action naming its call by id, nothing written to the system call log, and the
platform owning the audio session.

> **Status: 1.1.0** (2026-12-21). In production in [SnowChat](https://github.com/kennss/SnowChat-Client), an
> end-to-end encrypted messenger, on Android and iPhone. The API is stable: a breaking change comes only with a new
> major version. Changes: [CHANGELOG.md](CHANGELOG.md).

**Integrating it? Start with [Docs/INTEGRATION.md](Docs/INTEGRATION.md)** — the step-by-step guide with the MUST /
MUST NOT rules (push format, permissions, WebRTC audio, cold start, release checklist). It is written for people and
for coding agents alike; the setup below is its short form. Coming from flutter_callkit_incoming:
[Docs/MIGRATING.md](Docs/MIGRATING.md). The wire contract is [Docs/PROTOCOL.md](Docs/PROTOCOL.md); the design behind
it, with the reasons for each rule, is [Docs/DESIGN.md](Docs/DESIGN.md).

The plugin shows and tracks the call. It does **not** send pushes, carry your signalling or media, or ask for runtime
permissions: your server sends the wake-up push, your app runs WebRTC (or any media stack) and asks for the
microphone and notification permissions.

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
| Audio | CallKit activates the session; the plugin hands each step to your audio stack | Telecom routes audio; `setSpeaker` turns the speaker on and off (off returns to Bluetooth, wired or earpiece) |
| Proximity | CallKit turns the screen off at the ear | The plugin turns it off while the call is on the earpiece |
| Call history | None (`includesCallsInRecents = false`) | None (self-managed, not logged) |

Rules that hold on both platforms:

- **One call at a time.** Reporting or starting a second call while one is alive fails with `busy` before anything
  rings. Calls are named by a lowercase UUID you choose.
- **Exactly one end per call**, with a cause (`EndCause`). An id that ended less than 35 s ago is refused
  (`alreadyEnded`), so a late push cannot ring a call that is over.
- **Private by default.** A call is shown anonymously unless you set a label: iOS shows "<App> Call" (Info.plist
  `AnonymousLabel`), Android "Call" (string `nck_anonymous_label`). Labels live in memory only. Android
  notifications are always anonymous. No id, name, token or push payload is ever logged.
- **Nothing on disk.** Call records live in process memory.

Not included: video calls, group calls, holding or swapping calls, DTMF.

## Requirements

- Flutter 3.47 or later, Dart 3.11 or later
- iOS 15.0 or later; Swift Package Manager or CocoaPods (both supported)
- Android 8.0 (API 26) or later: set `minSdk = 26` in your app's `android/app/build.gradle(.kts)` — a new Flutter
  app defaults to 24 and the manifest merge fails. The plugin compiles against SDK 36.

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
      ref: v1.1.0          # or the tag's commit sha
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
   into a call id) and a host delegate (receives the audio steps). Add the two classes to
   `ios/Runner/AppDelegate.swift` (or a new Swift file of the Runner target), and the lines marked `added` to the
   `AppDelegate` class you have; keep everything else in the file. With WebRTC (`flutter_webrtc`):

```swift
import WebRTC                  // added: the WebRTC module comes with flutter_webrtc
import flutter_native_callkit  // added

final class PushDelegate: NativeCallKitPushDelegate {
    // Synchronous, on the plugin's queue: decide from the payload alone (no network, no await).
    func nativeCallKitDecide(_ payload: [AnyHashable: Any]) -> NativeCallKitPushDecision {
        // Ids are lowercase UUIDs; an extra value is at most 256 UTF-16 units. Anything else would be refused,
        // so check here and fail cleanly.
        guard let raw = payload["callId"] as? String, let nonce = payload["pushNonce"] as? String,
              UUID(uuidString: raw) != nil, !nonce.isEmpty, nonce.utf16.count <= 256 else {
            return .reportAndFail
        }
        return .report(callId: raw.lowercased(), extra: ["pushNonce": nonce])  // back to Dart in calls()
    }
}

final class HostDelegate: NativeCallKitHostDelegate {
    // CallKit owns the session: forward each step to WebRTC exactly like this, nothing more.
    func nativeCallKitAudio(_ step: NativeCallKitAudioStep, callId: String) {
        let rtc = RTCAudioSession.sharedInstance()
        switch step {
        case .activate(let session):
            rtc.audioSessionDidActivate(session)
            rtc.isAudioEnabled = true
        case .enableWithoutActivation:
            rtc.isAudioEnabled = true
        case .deactivate(let session):
            rtc.audioSessionDidDeactivate(session)
            rtc.isAudioEnabled = false
        case .disableWithoutDeactivation:
            rtc.isAudioEnabled = false
        }
    }
    // Background time from the answer or end until Dart acknowledged the end: Docs/INTEGRATION.md 2.3 and 2.4.
    func nativeCallKitDidAnswer(callId: String) {}
    func nativeCallKitCallDidEnd(callId: String) {}
    func nativeCallKitEndAcknowledged(callId: String) {}
}

// In your AppDelegate class:
    private let pushDelegate = PushDelegate()  // added
    private let hostDelegate = HostDelegate()  // added

    override func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        RTCAudioSession.sharedInstance().useManualAudio = true  // added: before start, before any call
        NativeCallKit.start(pushDelegate: pushDelegate, hostDelegate: hostDelegate)  // added: before the engine
        return super.application(application, didFinishLaunchingWithOptions: launchOptions)
    }
```

Without `useManualAudio = true` WebRTC activates the session itself, under CallKit, and calls drop; with it but
without the four steps forwarded, calls are silent. An app without WebRTC forwards the steps to its own audio engine
(Docs/INTEGRATION.md 2.4). The empty hooks above leave out the background task that lets a hang-up after a
lock-screen decline reach the peer; the full code is in Docs/INTEGRATION.md 2.4.

iOS requires every VoIP push to report a call; `.reportAndFail` reports one and ends it at once for a push you
cannot use. Send the token from `NativeCallKit.voipToken()` (and later `VoipToken` events) to your server.
A development-signed build gets a sandbox VoIP token, which works only with pushes sent to the APNs sandbox host
(`api.sandbox.push.apple.com`); a production token needs a TestFlight, Ad Hoc or App Store build. iOS calls do not
use Firebase or FCM. Your server sends the push with `apns-push-type: voip`, `apns-topic: <bundle id>.voip` and
`apns-priority: 10` (payload and Android's FCM message: Docs/INTEGRATION.md, "Server push").

## Android setup

The plugin's manifest brings its permissions (`MANAGE_OWN_CALLS`, the phone-call and microphone foreground
service types, `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT`, `WAKE_LOCK`, `VIBRATE`), its call service and its
Activities. It does not declare `RECORD_AUDIO` and asks for no permission at run time. In your app:

1. **Attach the host Activity** — one call registers it and shows it over the lock screen exactly while a call may
   (API-level differences and cleanup included). In your existing `MainActivity.kt`, keep the package line and
   what the class has, and add the marked lines:

```kotlin
import android.os.Bundle                          // added
import com.calidalab.nativecallkit.NativeCallKit  // added
import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {  // added (or add the call to your onCreate)
        super.onCreate(savedInstanceState)
        NativeCallKit.attachHost(this)                    // added, after super.onCreate
    }
}
```

   (1.0.0 showed a hand-written grant listener here; its `setShowWhenLocked` call crashes on Android 8.0. If you
   copied it, replace it with `attachHost`. `registerHost` and `acceptGrant` stay for hosts that need the grant
   themselves.)

2. **Microphone:** add `<uses-permission android:name="android.permission.RECORD_AUDIO"/>` to your app's
   `android/app/src/main/AndroidManifest.xml` and ask for it (and, on Android 13+, for `POST_NOTIFICATIONS`) before
   the first call — a prompt cannot show over the lock screen, and a call answered without it has no microphone.
   The plugin asks for nothing: use a permission plugin (for example `permission_handler`) or the platform API
   through your own code. Opening the microphone with `getUserMedia` outside a call is not a way to ask.
3. **Ring from a push:** your server sends a high-priority, data-only FCM message; your FCM background handler calls
   `NativeCallKit.reportIncoming(id)`. FCM needs a Firebase project and `firebase_messaging` in your app
   (Docs/INTEGRATION.md 3.3). Do not listen to `NativeCallKit.events` in that background isolate, and treat
   `busy` and `alreadyEnded` as normal answers. Reporting the same id again from the app later is harmless.
4. **Full-screen permission (Android 14+):** without it the lock screen shows only a notification. Check
   `NativeCallKit.canUseFullScreenIntent()` and send the user to `openFullScreenIntentSettings()`. Some vendors
   (Samsung) deny it by default.

Optional `<meta-data>`, added inside `<application>` of your manifest (all of them:
[Docs/PROTOCOL.md §6](Docs/PROTOCOL.md)):

```xml
<meta-data android:name="com.calidalab.nativecallkit.RING_SECONDS" android:value="45" />
<meta-data android:name="com.calidalab.nativecallkit.ACCENT_COLOR" android:value="#2E7D32" />
<!-- A resource named here must exist in your app (here res/drawable/ic_call.xml), or the build fails. -->
<meta-data android:name="com.calidalab.nativecallkit.SMALL_ICON" android:resource="@drawable/ic_call" />
```

`ACCENT_COLOR` also takes a colour resource (`android:resource="@color/…"`, which must exist too).

## Using it

```dart
import 'package:flutter_native_callkit/flutter_native_callkit.dart';

// Listen once, early, in the main isolate only, one event at a time. Every event names its call.
// asyncMap waits for each handler: on a cold start the answer and the end of one call are replayed back to back,
// and the end must not run while the answer's handler is still starting media.
NativeCallKit.events.asyncMap((event) async {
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
}).listen(null);

// Incoming. iOS: VoIP pushes are reported natively by your PushDelegate. Android: from your FCM handler.
// Both: from your socket when the app is open (the same id again is harmless; a second id is `busy`).
await NativeCallKit.reportIncoming(callId, extra: {'pushNonce': nonce}); // the key your push delegate stores
// What you gave in extra comes back in NativeCallKit.calls() and in CallEnded.extra.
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
- **WebRTC:** the platform owns the audio session. Close the `RTCPeerConnection` before disposing the tracks, never
  call flutter_webrtc's audio helpers (`Helper.setSpeakerphoneOn` and the like; use `setSpeaker`), and on Android
  configure flutter_webrtc not to manage audio focus or routing. The full list: Docs/INTEGRATION.md, "WebRTC audio".
- See [`example/`](example) for a runnable app (no media; it drives the call screens).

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

iOS XCTests run in the example app's scheme on a simulator. CI runs all three, plus `dart format` and
`flutter analyze`, on every push and pull request. What unit tests cannot cover was tested on devices (see Support).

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
