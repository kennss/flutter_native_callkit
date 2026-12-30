# flutter_native_callkit — integration guide

The one document a developer or an AI coding agent follows, step by step, to add flutter_native_callkit to an app.

Version: 1.1.1. Where an earlier version differs, the text says so; `attachHost` (step 3.2) and an `ACCENT_COLOR` colour value
need 1.1.0, so depend on `flutter_native_callkit: ^1.1.0`. The method, event and error reference is
[PROTOCOL.md](PROTOCOL.md); the reasons behind each rule are in [DESIGN.md](DESIGN.md). You do not need either to
integrate: every rule you must follow is in this file.

## Read this first

**What the plugin does.** It shows a call and tracks it:

- iOS: CallKit + PushKit.
- Android: Jetpack core-telecom (self-managed), a call-style notification, a full-screen incoming screen and its
  own foreground service.

It keeps one record per call, named by a lowercase UUID, and tells your Dart code what happened to the call:
answered, ended and why, muted, the audio route. On iOS it reports every VoIP push to CallKit before PushKit's
deadline. On iOS it also tells your audio stack when it may start (CallKit owns the audio session).

**What it does not do.**

- It does not **send** pushes: your server does (step 5).
- It does not **receive** FCM: your app does, with `firebase_messaging` (step 3).
- It does not carry **signalling** (offer, answer, hang-up to the peer) or **media**: bring your own, e.g.
  `flutter_webrtc` (step 7).
- No video, no group calls, no hold, no DTMF, one call at a time.
- No call history: nothing goes to the system call log or to disk.
- No ring timeout for outgoing calls: run your own timer.

**How to read the steps.** **MUST** and **MUST NOT** are rules; breaking one breaks calls on some device or
state. Each step ends with **Check:** lines that tell you how to verify it. Snippets compile as shown, with their
imports. Snippets of files a new Flutter app already has (`AndroidManifest.xml`, `MainActivity.kt`,
`AppDelegate.swift`, `build.gradle.kts`, `Podfile`) show what to **add**, marked `added`: merge them into your
file and keep everything else in it; never paste one over your file. Names such as `com.example.app`, `callId` and
the push field `pushNonce` (your server's token for fetching the call) are placeholders for your own; whatever
names you pick must be the same in the server push, the iOS push delegate, the FCM handler and Dart.

**The model in five lines.**

1. Every call has one id: a lowercase UUID, created once by the caller or the server, the same in the push, in
   your signalling and in every plugin call.
2. One call at a time: reporting or starting a second id while one is live fails with `busy`.
3. The plugin owns the call's state. Dart gets events and reads the state with `NativeCallKit.calls()`.
4. Every `answered` and `ended` event stays queued until you `acknowledge` it, so an engine that starts later
   (a cold start from the lock screen) still receives it.
5. An ended id is refused for 35 s (`alreadyEnded`), so a late push cannot ring a call that is over.

---

## 1. Dependency and platform minimums

- **MUST** use Flutter 3.47 or later (Dart 3.11 or later).
- **MUST** set the Android app's `minSdk` to **26**. The Flutter template's default (`flutter.minSdkVersion`,
  24) fails the manifest merge. The app's `compileSdk` must be 36 or higher (the Flutter 3.47 default); Java 17.
- **MUST** set the iOS deployment target to **15.0** or later: the Runner target, and `platform :ios` in the
  Podfile when you use CocoaPods. The Flutter 3.47 template already sets 15.0 on the Runner target (a Podfile it
  generates for CocoaPods has the line commented out); older projects must raise it.
- iOS installs through **Swift Package Manager or CocoaPods**: the plugin ships both a `Package.swift` and a
  podspec, and Flutter picks the one your project uses. Nothing to add to the Podfile by hand.
- No R8 / ProGuard keep rules and no core-library desugaring are needed.

```bash
flutter pub add flutter_native_callkit                 # 1.1.0 or later: pubspec `flutter_native_callkit: ^1.1.0`
flutter pub add flutter_webrtc firebase_core firebase_messaging uuid   # what the snippets below also use
```

`flutter_webrtc` is the media stack of step 7, `firebase_core` and `firebase_messaging` receive Android's call
pushes (step 3.3; iOS calls do not use them), and `uuid` creates call ids (step 6.5). The plugin itself depends on
none of them.

```kotlin
// android/app/build.gradle.kts — change this value in the file you have
android {
    defaultConfig {
        minSdk = 26          // core-telecom needs API 26; the Flutter default (24) fails the manifest merge
    }
}
```

```ruby
# ios/Podfile (CocoaPods projects only) — uncomment or change this line in the file you have
platform :ios, '15.0'
```

Known on 1.x: every Android build prints a warning that the plugin applies the Kotlin Gradle Plugin (KGP). It
builds with the Flutter 3.47 template (`android.builtInKotlin=false`); the warning is about future Flutter
versions.

**Check:** `flutter build apk --debug` passes (no "minSdkVersion 24 cannot be smaller than version 26").
`flutter build ios --simulator --no-codesign` passes.

---

## 2. iOS project

### 2.1 Capabilities, entitlements, Info.plist

- **MUST** enable, in Xcode (Runner target, Signing & Capabilities): **Push Notifications**, and **Background
  Modes** with **Voice over IP** and **Audio, AirPlay, and Picture in Picture**. The App ID needs the Push
  Notifications capability in the Apple developer portal.
- **MUST** have `Runner/Runner.entitlements` with `aps-environment` (`development` for debug signing; the
  distribution profile signs `production`), referenced by `CODE_SIGN_ENTITLEMENTS` of the Runner target. Xcode
  writes both when you add Push Notifications. An agent editing files must write them itself: the file below, and
  the line `CODE_SIGN_ENTITLEMENTS = Runner/Runner.entitlements;` in each of the Runner target's three build
  configurations (Debug, Release, Profile) in `ios/Runner.xcodeproj/project.pbxproj`, next to
  `PRODUCT_BUNDLE_IDENTIFIER` (not in the RunnerTests configurations).
- **MUST** have, in `Info.plist`: `NSMicrophoneUsageDescription`, and `UIBackgroundModes` containing `voip` and
  `audio`. The plugin checks these at start: a missing one is an assertion failure (a crash) in debug builds and
  one error line in release builds, and calls do not work.
- Optional settings go in a `NativeCallKit` dictionary in `Info.plist`:

| Key | Type | Default |
|---|---|---|
| `AnonymousLabel` | String | "<display name> Call" (shown until you set a label) |
| `RingtoneSound` | file name in the app bundle | system ringtone |
| `RingbackSound`, `BusySound` | file name in the app bundle | generated 425 Hz tones |
| `IconTemplateImage` | asset catalog image name | none |
| `RingSeconds` | Number, 5–120 | 35 |
| `PreferredSampleRate` | Number (Hz), 8000–48000 | 48000 |
| `PreferredIOBufferDuration` | Number (s), 0.002–0.1 | 0.02 |

The provider name CallKit shows is your app's display name (`CFBundleDisplayName`).

```xml
<!-- ios/Runner/Info.plist (inside the top-level <dict>) -->
<key>NSMicrophoneUsageDescription</key>
<string>Calls use the microphone.</string>
<key>UIBackgroundModes</key>
<array>
    <string>audio</string>
    <string>voip</string>
</array>
<key>NativeCallKit</key>
<dict>
    <key>AnonymousLabel</key>
    <string>Example Call</string>
    <key>RingSeconds</key>
    <integer>35</integer>
</dict>
```

```xml
<!-- ios/Runner/Runner.entitlements -->
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>aps-environment</key>
    <string>development</string>
</dict>
</plist>
```

**Check:** a debug run on a device starts without the assertion "Info.plist is missing: …".
`NativeCallKit.voipToken()` returns a hex string on a device (it stays null without the entitlement).

### 2.2 The push delegate: from a VoIP push to a call id

The plugin owns the `PKPushRegistry`. For every VoIP push it calls your `NativeCallKitPushDelegate`
**synchronously, on the plugin's queue**, and reports to CallKit what you decide, before PushKit's deadline.

- **MUST** return `.report(callId:extra:)` with the id as a **lowercase** UUID. Swift's `UUID().uuidString` and
  many server libraries produce upper case: lower-case it. An id that is not a lowercase UUID is treated as a
  push that cannot become a call: it is reported and ended at once as `failed` (a brief flash of the call UI) and
  your app gets no event.
- **MUST** pass the push values your Dart code needs to fetch the call (your nonce, a server reference) in
  `extra`. Dart reads them from `NativeCallKit.calls()` (step 6.3). At most 8 entries; key 1–64 characters, value
  up to 256 characters (UTF-16 code units). Out of the limits is treated like a bad id, so check the values in the
  delegate and return `.reportAndFail` yourself. This guide's push carries the nonce as `pushNonce` and the
  delegate stores it under the same key.
- **MUST NOT** put a caller's name in `extra` or in the push. The call is shown anonymously; you set a name later
  with `updateLabel` (step 6.7).
- **MUST** return `.reportAndFail` for a push that cannot become a call: a payload without a valid id, or a
  device that has not been unlocked since it started, when your app cannot read its keys before the first
  unlock. iOS requires every VoIP push to be reported; the plugin then reports it and ends it, or reuses the live
  call when there is one.
- **MUST NOT** block in the delegate: no network, no keychain reads that can wait, no file reads that can fail
  while the phone is locked.

### 2.3 The host delegate: audio steps and background time

CallKit activates the audio session; the plugin decides **when** your audio stack may use it and calls
`nativeCallKitAudio` with one of four steps. With WebRTC (`flutter_webrtc`), forward each step to
`RTCAudioSession`:

| Step | Forward as |
|---|---|
| `.activate(session)` | `audioSessionDidActivate(session)`, then `isAudioEnabled = true` |
| `.enableWithoutActivation` | `isAudioEnabled = true` only (CallKit's activation did not come within 2 s) |
| `.deactivate(session)` | `audioSessionDidDeactivate(session)`, then `isAudioEnabled = false` |
| `.disableWithoutDeactivation` | `isAudioEnabled = false` only |

- **MUST** set `RTCAudioSession.sharedInstance().useManualAudio = true` in `didFinishLaunching`, **before**
  `NativeCallKit.start` and before any engine can create a track. Without it WebRTC activates the session itself
  before CallKit does: a priority race that drops calls. With it set but the steps not forwarded, calls are
  silent.
- **MUST** forward the four steps exactly as in the table, nothing more. The plugin pairs them (every activate
  or enable gets one deactivate or disable).
- **MUST NOT** call `AVAudioSession.setActive`, or a plugin that calls it (e.g. `audio_session`), while a CallKit
  call exists. The plugin sets the category, mode and preferred values inside CallKit's actions.
- **SHOULD** keep the process running from the end of a call until your app has handled the end: iOS suspends
  a backgrounded app as soon as nothing holds it, and a hang-up your Dart code sends to the peer after a
  lock-screen decline would never leave. Begin a background task in `nativeCallKitDidAnswer` or
  `nativeCallKitCallDidEnd` (whichever comes first) and end it in `nativeCallKitEndAcknowledged`, which runs once
  per ended call when your Dart code acknowledges the end, or 35 s after the end if it never does.
- Every hook runs on the plugin's serial queue, **not the main thread**. Do not block in them.

### 2.4 AppDelegate

- **MUST** call `NativeCallKit.start(pushDelegate:hostDelegate:)` in `application(_:didFinishLaunchingWithOptions:)`
  **before** `super.application(...)` returns and before `GeneratedPluginRegistrant`. PushKit delivers a pending
  push right after start (a cold start for a call). Until `start` runs, every Dart method fails with `failed`
  ("NativeCallKit.start was not called").
- **MUST** call it once. Keep the delegates as properties; the plugin also holds them strongly.
- **MUST NOT** create your own `PKPushRegistry` for VoIP, and **MUST NOT** implement `PKPushRegistryDelegate`
  anywhere else: the plugin is the only VoIP push receiver.

```swift
// ios/Runner/AppDelegate.swift — Flutter 3.47 template (implicit engine + SceneDelegate). Add the imports, the two
// delegate classes and the lines marked `added` in the AppDelegate class; keep everything else your file has.
import AVFoundation                // added
import Flutter
import UIKit
import WebRTC                      // added: the WebRTC module comes with flutter_webrtc
import flutter_native_callkit      // added

final class PushDelegate: NativeCallKitPushDelegate {
    /// Synchronous, on the plugin queue: no network, no keychain reads that can wait.
    func nativeCallKitDecide(_ payload: [AnyHashable: Any]) -> NativeCallKitPushDecision {
        guard let raw = payload["callId"] as? String,
              let nonce = payload["pushNonce"] as? String else { return .reportAndFail }
        let callId = raw.lowercased()          // the plugin takes lowercase UUIDs only
        // An extra value is at most 256 UTF-16 code units: out of the limits fails here, cleanly.
        guard UUID(uuidString: callId) != nil, !nonce.isEmpty, nonce.utf16.count <= 256 else {
            return .reportAndFail
        }
        return .report(callId: callId, extra: ["pushNonce": nonce])
    }
}

final class HostDelegate: NativeCallKitHostDelegate {
    private let rtc = RTCAudioSession.sharedInstance()
    private let lock = NSLock()
    private var tasks: [String: UIBackgroundTaskIdentifier] = [:]

    /// Main thread, before NativeCallKit.start.
    func prepareAudio() {
        rtc.useManualAudio = true
    }

    func nativeCallKitAudio(_ step: NativeCallKitAudioStep, callId: String) {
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

    func nativeCallKitDidAnswer(callId: String) { beginTask(callId) }
    func nativeCallKitCallDidEnd(callId: String) { beginTask(callId) }
    func nativeCallKitEndAcknowledged(callId: String) { endTask(callId) }

    /// One background task per call, from its answer or its end until Dart acknowledged the end.
    private func beginTask(_ callId: String) {
        lock.lock()
        defer { lock.unlock() }
        guard tasks[callId] == nil else { return }
        let task = UIApplication.shared.beginBackgroundTask(withName: "call") { [weak self] in
            self?.endTask(callId)              // expiry ends the task, never the call
        }
        if task != .invalid { tasks[callId] = task }
    }

    private func endTask(_ callId: String) {
        lock.lock()
        let task = tasks.removeValue(forKey: callId)
        lock.unlock()
        if let task { UIApplication.shared.endBackgroundTask(task) }
    }
}

@main
@objc class AppDelegate: FlutterAppDelegate, FlutterImplicitEngineDelegate {
    private let pushDelegate = PushDelegate()  // added
    private let hostDelegate = HostDelegate()  // added

    override func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        hostDelegate.prepareAudio()                                                  // added: 1. manual audio
        NativeCallKit.start(pushDelegate: pushDelegate, hostDelegate: hostDelegate)  // added: 2. before the engine
        return super.application(application, didFinishLaunchingWithOptions: launchOptions)
    }

    func didInitializeImplicitFlutterEngine(_ engineBridge: FlutterImplicitEngineBridge) {
        GeneratedPluginRegistrant.register(with: engineBridge.pluginRegistry)
    }
}
```

An app from an older template (`GeneratedPluginRegistrant.register(with: self)` inside `didFinishLaunching`)
puts the two call lines before that registration. An app without WebRTC keeps the same structure and forwards the
steps to its own audio engine with the same meaning (start audio I/O on activate or enable, stop it on deactivate or
disable; never activate the session itself).

**Check:**

- On a device, with an outgoing test call (`startOutgoing`), the Xcode console shows the plugin's
  "started" line and you hear your media after `AudioActivated`.
- After the call ends, `RTCAudioSession.sharedInstance().activationCount` is 0 about 2 s after the deactivate
  step. A value off 0 means a cleanup-order problem (step 7.1) and breaks later calls.
- Decline a call from the lock screen with the app in the background: your Dart end handling (e.g. the hang-up to
  the peer) still completes.

---

## 3. Android project

### 3.1 Manifest

The plugin's manifest brings `MANAGE_OWN_CALLS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_PHONE_CALL`,
`FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT`, `VIBRATE`, `WAKE_LOCK`, its
call service and its Activities.

- **MUST** declare `android.permission.RECORD_AUDIO` in **your** app manifest. The plugin does not declare it.
  Its call service runs with the foreground-service types `phoneCall|microphone` (the microphone type on
  Android 11+, API 30+; below that `phoneCall` alone, which needs no microphone type). Without a granted
  RECORD_AUDIO, Android 11+ refuses the microphone type, the service falls back to `phoneCall` alone, and the
  microphone is cut while the app is in the background (a call answered from the lock screen is silent).
- Your signalling and media need `android.permission.INTERNET` in release builds. The Flutter template declares it
  only in the debug and profile manifests; `firebase_messaging` brings it, the plugin and `flutter_webrtc` do not.
  Without such a dependency, declare it in `src/main/AndroidManifest.xml`.
- **MUST** make the Activity that hosts Flutter your **launcher** Activity (or the Activity the launcher shows
  directly). The plugin opens your app with the package's launch intent; a splash Activity in between is not
  shown over the lock screen.
- **MUST NOT** post your own notifications with ids `NOTIFICATION_ID_BASE` … `NOTIFICATION_ID_BASE + 64`
  (default 7100–7164) without a tag: the plugin uses them for calls.

Optional `<meta-data>` in `<application>`. Resources use `android:resource`; numbers use `android:value`:

| meta-data name | Value | Default |
|---|---|---|
| `com.calidalab.nativecallkit.RING_SECONDS` | integer, 5–120 | 35 |
| `com.calidalab.nativecallkit.SMALL_ICON` | drawable (monochrome, for the status bar) | the app icon |
| `com.calidalab.nativecallkit.ACCENT_COLOR` | `@color/…` resource or `#RRGGBB` value (1.1.0) | none |
| `com.calidalab.nativecallkit.RINGTONE` | raw resource | default ringtone |
| `com.calidalab.nativecallkit.RINGBACK`, `…BUSY` | raw resource | system tones |
| `com.calidalab.nativecallkit.NOTIFICATION_ID_BASE` | integer | 7100 |

On **1.0.0**, `ACCENT_COLOR` accepts only a color resource (`android:resource="@color/…"`): a `#RRGGBB` value
makes the plugin fail to start.

Add these lines to the `android/app/src/main/AndroidManifest.xml` you have. Do not replace the file: the template's
Activity attributes (`configChanges`, `windowSoftInputMode`, …), its meta-data and `<queries>` must stay.

```xml
<!-- added, directly inside <manifest>, before <application>: -->
<uses-permission android:name="android.permission.RECORD_AUDIO" />

<!-- added, optional, inside <application>. A resource named here must exist in your app (here
     res/drawable/ic_stat_call.xml), or the build fails. A colour value needs no resource. -->
<meta-data android:name="com.calidalab.nativecallkit.SMALL_ICON" android:resource="@drawable/ic_stat_call" />
<meta-data android:name="com.calidalab.nativecallkit.ACCENT_COLOR" android:value="#2E7D32" />
```

Strings, colours and the incoming-screen layout are resources you can override by name (README, "Customizing
the Android screens").

### 3.2 The host Activity: `attachHost`

- **MUST** call `NativeCallKit.attachHost(this)` once in the host Activity's `onCreate`, **after**
  `super.onCreate`. It registers the host (the plugin then knows whether your Flutter engine is alive and
  visible), keeps the window's show-over-the-lock-screen in step with the plugin's accept grant
  (`setShowWhenLocked` on API 27+, `FLAG_SHOW_WHEN_LOCKED` on API 26), and drops its listener when the Activity is
  destroyed.
- **MUST NOT** set `android:showWhenLocked="true"` on the host in the manifest: your app would show over the lock
  screen at all times, not only during a call.
- `FlutterActivity` and `FlutterFragmentActivity` work the same way.
- `attachHost` exists from 1.1.0 on (step 1).

```kotlin
// android/app/src/main/kotlin/com/example/app/MainActivity.kt — keep your package line and what the class has;
// add the marked lines.
package com.example.app

import android.os.Bundle                          // added
import com.calidalab.nativecallkit.NativeCallKit  // added
import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {  // added (or put the call in the onCreate you have)
        super.onCreate(savedInstanceState)
        NativeCallKit.attachHost(this)                    // added, after super.onCreate
    }
}
```

**On 1.0.0, or a host that needs the grant itself** (for example to combine it with its own app lock), use
`registerHost` and `acceptGrant` directly. `setShowWhenLocked` is API 27: calling it without the SDK check
crashes the app at launch on Android 8.0 (API 26) with `NoSuchMethodError`. Merge it into your MainActivity the same
way, instead of `attachHost`:

```kotlin
package com.example.app

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import com.calidalab.nativecallkit.AcceptGrant
import com.calidalab.nativecallkit.NativeCallKit
import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    private val grantListener = AcceptGrant.Listener { applyGrant(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeCallKit.registerHost(this)
        val grant = NativeCallKit.acceptGrant(this)
        grant.addListener(grantListener)
        applyGrant(grant.state)
    }

    @Suppress("DEPRECATION")
    private fun applyGrant(state: AcceptGrant.State) {
        val show = state != AcceptGrant.State.NONE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(show)
        } else if (show) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
    }

    override fun onDestroy() {
        NativeCallKit.acceptGrant(this).removeListener(grantListener)
        super.onDestroy()
    }
}
```

### 3.3 FCM data message → `reportIncoming`

On Android the wake-up is your FCM data message (format in step 5.2); your handler reports the call. iOS calls do
not use FCM (step 2.2): an app that uses Firebase only for calls initializes it on Android only.

**Firebase on Android.** The plugin does not need Firebase; your push path does:

- A Firebase project with your Android app in it, and `firebase_core` + `firebase_messaging` (step 1).
- Either run `flutterfire configure`, which writes `lib/firebase_options.dart`, and pass
  `DefaultFirebaseOptions.currentPlatform` to every `Firebase.initializeApp` (the snippets below do); or add
  `android/app/google-services.json` and the `com.google.gms.google-services` Gradle plugin (in
  `android/settings.gradle.kts` and `android/app/build.gradle.kts`) and call `Firebase.initializeApp()` with no
  options.
- **MUST** initialize Firebase in the background handler too, with the same options as in `main()`: the handler
  runs in its own isolate, also when `main()` never ran (the app was not running).

Rules:

- **MUST** report from a top-level `@pragma('vm:entry-point')` background handler registered with
  `FirebaseMessaging.onBackgroundMessage`. The plugin keeps one process-wide record and event hub, so a report
  from the background isolate is the same call the main engine sees later.
- **MUST** lower-case the id and check it with `isCallId`, and check the nonce against the `extra` limits (value
  ≤ `maxExtraValueLength`, 256), before reporting.
- **MUST** catch `CallKitException`. `busy` (another call is live) and `alreadyEnded` (the call ended before
  its push came) are **normal answers**, not errors.
- The background isolate has its own channel to the same plugin: `reportIncoming`, `calls` and `endCall` work
  there as in the main engine, and they are all a push handler needs.
- **MUST NOT** subscribe to `NativeCallKit.events` or call `acknowledge` in the background isolate. Every engine
  that listens gets every event; an acknowledge there takes the replay away from your main engine.
- **MUST NOT** call `answer` or `showIncomingScreen` there: both need your host Activity to be visible and
  answer `platformRefused` otherwise.
- When the app is in the foreground, `firebase_messaging` delivers the message to `FirebaseMessaging.onMessage`
  in the main isolate instead: handle it there with the same function, or report from your socket invite (the
  same id merges into the same record).
- **Cancel** (the caller hung up before the answer, step 5.2): end the ringing call with
  `endCall(id, EndCause.remoteEnded)`. Leave an answered call alone: its end comes through your signalling.
  `endCall` of an id with no record is not an error (there is no `unknownCall` for it): the id is remembered as
  ended for 35 s, so an incoming push for it that arrives later does not ring. The `CallEnded` it produces waits for
  your main engine's acknowledge: the anonymous "Ending call" notification and the call service stay until then,
  or 35 s after the end when the app does not start. That is expected.

```dart
// lib/call_push.dart
import 'package:firebase_core/firebase_core.dart';
import 'package:firebase_messaging/firebase_messaging.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter_native_callkit/flutter_native_callkit.dart';

import 'firebase_options.dart'; // written by `flutterfire configure`

/// Handles a call push: an incoming call or its cancel. Android only; iOS pushes are reported natively (step 2.2).
Future<void> handleCallPush(Map<String, dynamic> data) async {
  if (defaultTargetPlatform != TargetPlatform.android) return;
  final rawId = data['callId'];
  final nonce = data['pushNonce'];
  // The plugin's limits for an extra value: a push outside them is dropped here, cleanly.
  if (rawId is! String || nonce is! String || nonce.isEmpty || nonce.length > maxExtraValueLength) return;
  final callId = rawId.toLowerCase();
  if (!isCallId(callId)) return;
  try {
    switch (data['type']) {
      case 'incoming_call':
        // Anonymous: no label here. The nonce lets the main engine fetch the call later.
        await NativeCallKit.reportIncoming(callId, extra: {'pushNonce': nonce});
      case 'call_cancel':
        await _cancelFromPush(callId, nonce);
    }
  } on CallKitException catch (e) {
    switch (e.code) {
      case CallKitErrorCode.busy: // another call is live
      case CallKitErrorCode.alreadyEnded: // the call ended before its push came
        break; // normal answers
      default:
        debugPrint('call push not applied: ${e.code.name}');
    }
  }
}

/// The caller hung up before the answer.
Future<void> _cancelFromPush(String callId, String nonce) async {
  for (final c in await NativeCallKit.calls()) {
    // Answered: the end comes through your signalling. Another nonce: not this push's call.
    if (c.id == callId && !c.isEnded && (c.answered || c.extra['pushNonce'] != nonce)) return;
  }
  // Also when there is no record yet: the id is remembered as ended, so its incoming push does not ring later.
  await NativeCallKit.endCall(callId, EndCause.remoteEnded);
}

@pragma('vm:entry-point')
Future<void> firebaseBackgroundHandler(RemoteMessage message) async {
  await Firebase.initializeApp(options: DefaultFirebaseOptions.currentPlatform); // the same options as main()
  await handleCallPush(message.data); // no events.listen, no acknowledge in this isolate
}
```

`main()` registers both paths on Android (step 7.4 shows it whole):

```dart
// In main(), Android only, after Firebase.initializeApp(options: DefaultFirebaseOptions.currentPlatform):
//   FirebaseMessaging.onBackgroundMessage(firebaseBackgroundHandler);
//   FirebaseMessaging.onMessage.listen((m) => handleCallPush(m.data));
```

### 3.4 Full-screen intent (Android 14+)

Without the full-screen-intent permission a locked phone shows only a notification (no full screen, and
answering needs an unlock); an unlocked phone shows a heads-up that collapses after a few seconds. Android 14+
makes it a user setting, and some vendors (Samsung) deny it by default.

- **MUST** check `NativeCallKit.canUseFullScreenIntent()` (true below Android 14) and, when false, explain and
  send the user to `NativeCallKit.openFullScreenIntentSettings()`. Do it at onboarding or in settings, not while a
  call rings.

**Check (step 3):**

- `./gradlew :app:lintDebug` reports no NewApi error in `MainActivity`.
- With the phone locked and the app swiped away, a test call (step 8) shows the full screen; answering opens your
  app over the lock screen; after the call the lock screen returns.
- Android 11+ (API 30+): `adb shell dumpsys activity services <your.package>` during an answered call shows the
  plugin's `CallService` with type `phoneCall|microphone` (logcat tag `NativeCallKit` prints "microphone type
  refused" when it is not). Below API 30 the service runs as `phoneCall` and needs no microphone type.

---

## 4. Runtime permissions — who asks, and when

The plugin requests **no** runtime permission. Your app does, **before the first call** (at onboarding): a
permission prompt cannot appear while the phone is locked or while the system call UI is up, and a call answered
from the lock screen cannot wait for one.

| Permission | Platform | Asked by | Without it |
|---|---|---|---|
| Microphone (`NSMicrophoneUsageDescription`) | iOS | your app, before the first call | no microphone |
| `RECORD_AUDIO` (declared in your manifest) | Android | your app, before the first call | no mic in background (3.1) |
| `POST_NOTIFICATIONS` | Android 13+ | your app, before the first call | Samsung: **no** ringing UI |
| Full-screen intent | Android 14+ | the user, in settings (3.4) | lock screen: notification only |

- **MUST** request each with a permission plugin or the platform API through your own code. For example
  `permission_handler` (`Permission.microphone`, `Permission.notification`); or, natively,
  `AVAudioApplication.requestRecordPermission` (iOS 17+; `AVAudioSession.requestRecordPermission` before) and
  `ActivityCompat.requestPermissions` for `RECORD_AUDIO` and `POST_NOTIFICATIONS` on Android. The plugin depends on
  none of them; pick one.
- **MUST NOT** open the microphone (`getUserMedia`) outside a call to make the prompt appear: on Android that is
  media outside a Telecom call (step 7.2), on iOS it activates the audio session outside CallKit.
- **SHOULD** ask one prompt at a time: Android answers a second request made while a prompt is showing as denied,
  without showing it.
- **SHOULD** tell the user when notifications are off (Android): with notifications off, Samsung (One UI)
  shows neither the full screen nor the notification of an incoming call; only the ringtone plays. While your app
  is visible you can still open the plugin's incoming screen with `showIncomingScreen(id)` (step 6.9).
- iOS needs no notification permission for calls: CallKit shows them.

**Check:** on a fresh install, the prompts appear during onboarding, never during the first call.

---

## 5. Server push contract

The plugin never sends pushes. Your server sends one wake-up push per incoming call to each of the callee's
devices. **MUST NOT** put a caller's name or account in any push: the call is shown anonymously, and your app adds
the name after it has fetched the call through your own channel.

### 5.1 iOS: a PushKit VoIP push through APNs

- **MUST** send to APNs HTTP/2 `POST /3/device/<VoIP token>` with:

| Header | Value |
|---|---|
| `apns-push-type` | `voip` |
| `apns-topic` | `<your bundle id>.voip` |
| `apns-priority` | `10` |
| `apns-expiration` | `0` (a call push is useful now or never) |
| `authorization` | `bearer <JWT signed with your APNs auth key>` (or a VoIP Services certificate) |

- **MUST** use the token the app gets from `NativeCallKit.voipToken()` and `VoipToken` events (lowercase hex; null
  when invalidated). It is not the FCM token and not the alert APNs token.
- **MUST** pair the token with the right host: a development-signed build gets a **sandbox** token
  (`api.sandbox.push.apple.com`); TestFlight, Ad Hoc and App Store builds get **production** tokens
  (`api.push.apple.com`). A token sent to the wrong host is refused (`BadDeviceToken`).
- **MUST** put the call id as a lowercase UUID in the payload, and your nonce (at most 256 characters, the plugin's
  limit for an `extra` value), under the keys your push delegate reads (`callId`, `pushNonce` in step 2.4). The
  payload is yours; the plugin hands the whole dictionary to `nativeCallKitDecide`.
- **MUST NOT** send a VoIP push for anything that is not a new incoming call (messages, cancels, updates). iOS
  requires every VoIP push to be reported to CallKit and terminates apps that do not; the plugin reports a push it
  cannot use and ends it at once, which shows a brief call UI. Cancel an iOS call through your socket or let the
  ring time end it.
- **SHOULD** remove a token APNs refuses for good (`BadDeviceToken`, `Unregistered`).

```bash
curl --http2 \
  --header "authorization: bearer $APNS_JWT" \
  --header "apns-push-type: voip" \
  --header "apns-topic: com.example.app.voip" \
  --header "apns-priority: 10" \
  --header "apns-expiration: 0" \
  --data '{"type":"incoming_call","callId":"6f1c2e8a-4b7d-4c1e-9a3f-2d5b8e7c1a90","pushNonce":"<your fetch token>"}' \
  "https://api.sandbox.push.apple.com/3/device/$VOIP_TOKEN"
```

### 5.2 Android: a high-priority, data-only FCM message

- **MUST** be **data-only**: no `notification` block. A message with one is shown by the system tray and does not
  run your background handler while the app is in the background.
- **MUST** set `android.priority` to `high`, so the message arrives in Doze and your handler runs at once.
- **SHOULD** set `android.ttl` to your caller's ring window (e.g. 30 s): a call push delivered later rings a call
  that is over.
- **MUST** keep each data value within the plugin's `extra` limits where the app stores it: the nonce at most
  256 characters.
- To cancel a ringing call before it is answered (the caller hung up), send a second data-only high-priority
  message with `type: call_cancel`, the same `callId` and `pushNonce`; the handler of step 3.3 ends the call with
  `EndCause.remoteEnded`.

```json
{
  "message": {
    "token": "<FCM registration token>",
    "data": {
      "type": "incoming_call",
      "callId": "6f1c2e8a-4b7d-4c1e-9a3f-2d5b8e7c1a90",
      "pushNonce": "<your fetch token>"
    },
    "android": { "priority": "high", "ttl": "30s" }
  }
}
```

The cancel is the same message with `"type": "call_cancel"`.

### 5.3 Ids

- **MUST** create the call id **once** (by the caller's app or by your server) as a lowercase UUID and send that
  same id in the VoIP push, the FCM message and your signalling invite. The plugin keeps one record per id: the
  push path and the socket path of the same call merge, and their `extra` entries are combined.
- An id that ended less than 35 s ago is refused (`alreadyEnded`): never reuse ids.

**Check:** a push sent while the app is killed rings the phone (iOS: locked and unlocked; Android: locked, with
the app swiped away). A late push for a call that already ended does not ring.

---

## 6. Dart

All Dart calls are static methods of `NativeCallKit`. Import
`package:flutter_native_callkit/flutter_native_callkit.dart`.

### 6.1 Events: listen in one place, in the main engine

- **MUST** listen to `NativeCallKit.events` in **one** place, in the main engine, as early as `main()` or your
  call service's start. Two listeners would handle (and acknowledge) the same answer or end twice.
- **MUST NOT** listen in a background isolate (step 3.3).
- **MUST** handle events one at a time, in order (`asyncMap` as in 6.3, or your own queue): on a cold start the
  answer and the end of the same call are replayed back to back, and the end's handler must not run while the
  answer's handler is still starting media.
- **MUST** start media on `CallAnswered` only, never after `answer()` returns: the event comes for every answer
  path (your screen, the system UI, Bluetooth, a watch, a car).
- Every record event carries `seq`, which rises with every change of that call. Apply an event or a `calls()`
  value only when its `seq` is greater than the last one you applied for that id.

| Event | Meaning | Your app |
|---|---|---|
| `CallShown(id)` | the incoming call's system UI is up | fetch the call (`extra` from `calls()`) |
| `CallAnswered(id)` | answered by the user or the system | start media, `acknowledge(id, answered)` |
| `CallEnded(id, cause, answered, extra)` | the call ended | stop media, tell the peer, `acknowledge(id, ended)` |
| `MuteChanged(id, muted)` | mute changed (also the answer to `setMuted`) | apply to your track and button |
| `AudioRouteChanged(id, route)` | route changed (also the answer to `setSpeaker`) | draw the speaker button |
| `AudioActivated` / `AudioDeactivated` | iOS: CallKit (de)activated the session | nothing required |
| `ActionTimedOut(id, action)` | iOS: CallKit timed out an action | log; state comes from other events |
| `ProviderReset(count)` | iOS: CallKit reset; each live call first gets `CallEnded(reset)` | none beyond the ends |
| `VoipToken(token)` | iOS: the VoIP token (the current one first) | send it to your server |
| `EventsDropped(count)` | the queue (64) overflowed before you listened | read `calls()` again |

### 6.2 Acknowledge

- **MUST** call `acknowledge(id, AckKind.answered)` once you have taken over an answered call, and
  `acknowledge(id, AckKind.ended)` once you have **finished** handling an end (for example after the hang-up to the
  peer was sent, or gave up). Until then the plugin keeps the event and replays it to an engine that starts
  listening later.
- **MUST** acknowledge every end, also the ends your app caused with `endCall`: they arrive as `CallEnded` too.
  On iOS the end-acknowledged hook (step 2.3) and on Android the "Ending call" notification and the call's
  foreground service last until you acknowledge, or 35 s after the end.

### 6.3 Cold start recovery

A call can be answered or declined before your Dart code runs (a lock-screen answer that starts the app, a
decline while the app is dead).

- **MUST**, when the main engine starts: subscribe to `events` **first**, then read `calls()`.
- Unacknowledged `answered` and `ended` events (and the other events of calls still known) are replayed to the
  new listener: handle them in the listener, not a second time from `calls()`.
- Use `calls()` for **state**: which call is live, whether it was answered (`answered` stays true), `muted`,
  `route`, `systemUi`, and the `extra` you reported (your nonce). `CallShown` and `CallAnswered` carry no
  `extra`; `calls()` and `CallEnded` do.
- On `EventsDropped`, read `calls()` again.

```dart
// lib/call_bridge.dart
import 'dart:async';

import 'package:flutter_native_callkit/flutter_native_callkit.dart';

/// What your app does for each step. Implement with your signalling and media.
abstract interface class CallHooks {
  Future<void> onShown(String id, Map<String, String> extra);
  Future<void> onAnswered(String id, Map<String, String> extra);
  Future<void> onEnded(String id, EndCause cause, bool answered, Map<String, String> extra);
  void onMute(String id, bool muted);
  void onRoute(String id, AudioRoute route);
  void onVoipToken(String? token);
}

/// The one listener of the main engine.
final class CallBridge {
  CallBridge(this._hooks);

  final CallHooks _hooks;
  final Map<String, int> _seq = {};
  StreamSubscription<void>? _sub;

  Future<void> start() async {
    // First: replays unacknowledged events. asyncMap runs one handler at a time, so an end never overtakes the
    // answer of the same call.
    _sub ??= NativeCallKit.events.asyncMap(_onEvent).listen(null);
    await _readState();
  }

  Future<void> stop() async => _sub?.cancel();

  Future<CallSnapshot?> _record(String id) async {
    for (final c in await NativeCallKit.calls()) {
      if (c.id == id) return c;
    }
    return null;
  }

  /// State only: muted and route of the live call. Answers and ends come as events.
  Future<void> _readState() async {
    for (final c in await NativeCallKit.calls()) {
      if (c.isEnded || !_newer(c.id, c.seq)) continue;
      _hooks.onMute(c.id, c.muted);
      final route = c.route;
      if (route != null) _hooks.onRoute(c.id, route);
    }
  }

  bool _newer(String id, int seq) {
    if (seq <= (_seq[id] ?? 0)) return false;
    _seq[id] = seq;
    return true;
  }

  Future<void> _onEvent(CallEvent event) async {
    switch (event) {
      case CallShown(:final id):
        await _hooks.onShown(id, (await _record(id))?.extra ?? const {});
      case CallAnswered(:final id):
        await _hooks.onAnswered(id, (await _record(id))?.extra ?? const {});
        await NativeCallKit.acknowledge(id, AckKind.answered);
      case CallEnded(:final id, :final cause, :final answered, :final extra):
        await _hooks.onEnded(id, cause, answered, extra); // e.g. send the hang-up to the peer
        await NativeCallKit.acknowledge(id, AckKind.ended);
        _seq.remove(id);
      case MuteChanged(:final id, :final seq, :final muted):
        if (_newer(id, seq)) _hooks.onMute(id, muted);
      case AudioRouteChanged(:final id, :final seq, :final route):
        if (_newer(id, seq)) _hooks.onRoute(id, route);
      case VoipToken(:final token):
        _hooks.onVoipToken(token);
      case EventsDropped():
        await _readState();
      case AudioActivated():
      case AudioDeactivated():
      case ActionTimedOut():
      case ProviderReset():
        break;
    }
  }
}
```

### 6.4 Incoming calls

- Android: every path reports with `reportIncoming(id, extra: …)` (FCM handler and socket invite).
- iOS: a VoIP push is reported natively by your push delegate. Call `reportIncoming` only for an invite that came
  by your socket (the app in the foreground before the push). Reporting an id that already rings is harmless: it
  adds the `extra` entries the record lacks.
- **MUST** catch `busy` (another call is live: your signalling tells the caller "busy") and `alreadyEnded`.
- iOS only: if `reportIncoming` throws `platformRefused`, CallKit refused to show the call. Read the record with
  `calls()`: a call a Focus or block-list filter refused has already ended (`unanswered`); for other refusals the
  plugin keeps the record with `systemUi == false`, so show your own in-app incoming screen while the app is
  visible. The ring time ends it as `unanswered`.
- Answer from your own screen with `answer(id)`. Android: only while your host Activity is visible, else
  `platformRefused`; from the background the user answers on the notification or the full screen.

### 6.5 Outgoing calls

- **MUST** call `startOutgoing(id, label: …)` before you open the microphone or create media. If it throws
  (`failed`, `busy`), do not place the call: the system refused it, and audio without a system call does not
  work on iOS (no call priority) and has no microphone in the background on Android.
- Ringback: `playTone(id, CallTone.ringback)` right after `startOutgoing`. On iOS the tone waits for
  `AudioActivated`; it never touches the audio session.
- `reportConnecting(id)` when your signalling starts connecting (iOS: CallKit shows the call connecting; Android:
  the record's state and `seq` only, no Telecom change).
- `reportConnected(id)` when media flows. It is required for **incoming** calls too, after `CallAnswered`; for an
  incoming call not answered yet it throws `failed` and changes nothing.
- The plugin has **no** ring timeout for outgoing calls: run your own and end with `EndCause.unanswered`.
- The peer is busy: `playTone(id, CallTone.busy)`, wait 2–3 s, then `endCall(id, EndCause.remoteEnded)`. Tones
  play only while the call is live.
- Ids: `const Uuid().v4()` from `package:uuid` (step 1) is lowercase; check foreign ids with `isCallId`.

### 6.6 Ending, and which `EndCause` to pass

`endCall(id, cause)` ends the call once. An unknown id is not an error: it is remembered as ended for 35 s, so a
push or invite that comes later does not ring (a cancel that overtook its invite). Pass the cause that says what
happened:

| Situation | `EndCause` |
|---|---|
| The user hangs up on your in-app screen (or cancels an outgoing call there) | `endedByApp` |
| The user declines on your in-app incoming screen | `declinedByUser` |
| The peer hung up, or the caller cancelled before the answer, or the peer is busy | `remoteEnded` |
| Your outgoing ring timeout ran out; or your own incoming time limit | `unanswered` |
| The call was answered on another of the user's devices | `answeredElsewhere` |
| Media, signalling or verification failed | `failed` |

Causes the plugin sets itself and you do not pass: `endedByUser` (the user ended it on the system UI, a
notification, Bluetooth, or swiped your app away during a call on Android), `declinedByUser` from the system UI,
`unanswered` from the ring time, `failed` from a refused report or start, `reset` (iOS provider reset). On
Android a ringing call that Telecom ends for another reason (for example a SIM call answered) is `unanswered`, not
a decline. A user's `declinedByUser` / `endedByUser` is usually the moment to tell the peer.

### 6.7 Labels and privacy

- `reportIncoming` has no name parameter: an incoming call is shown as `AnonymousLabel` (iOS) /
  `nck_anonymous_label` (Android) until you call `updateLabel(id, name)`. An outgoing call's `label` is the peer
  the user picked.
- Labels live in memory only. Android notifications are always anonymous; the name appears only on the plugin's
  full-screen incoming screen.
- **MUST NOT** put names in `extra` (memory only too, but it travels in snapshots and events).
- Nothing the plugin logs contains an id, a name, a token, a nonce or `extra`. Keep the same rule in your code.

### 6.8 Mute and speaker

- **MUST** treat the plugin record as the one source of mute: your button calls `setMuted(id, value)`; your
  track and button change only on `MuteChanged` (and the `muted` read from `calls()`). On iOS a mute from the
  lock screen arrives the same way. On Android the plugin does not mute your microphone: your app enables or
  disables its track on `MuteChanged`. On unmute (`setMuted(id, false)`) the plugin also clears a device-wide
  microphone mute that a car or watch may have set through Telecom.
- If `setMuted(id, true)` throws `platformRefused`, mute your track anyway and keep the button muted (no audio
  leaks).
- **MUST** use `setSpeaker(id, on)` for the speaker and draw the button from `AudioRouteChanged` / `route`. Every
  call starts on the earpiece; do not carry a speaker bool into the next call.

### 6.9 Platform-only methods

| Method | iOS | Android |
|---|---|---|
| `voipToken()` | yes | throws `unsupported` |
| `canUseFullScreenIntent()`, `openFullScreenIntentSettings()` | throws `unsupported` | yes |
| `showIncomingScreen(id)` | throws `unsupported` | a ringing call while your host Activity is visible |

Guard with `Platform.isIOS` / `Platform.isAndroid` (or `defaultTargetPlatform`).

**Android, one incoming UI at a time (1.1.1).** While the incoming screen is in front, the plugin keeps the ringing
notification in the shade; when the user leaves the screen and the call still rings, the heads-up comes back. If your
app is in front when a call comes, the heads-up waits 500 ms for `showIncomingScreen(id)`: call it as soon as you
get `CallShown` (or `reportIncoming` returns) and no heads-up appears over the screen. If you do not call it, the
heads-up follows.

### 6.10 Errors

Every method throws `CallKitException` with a `CallKitErrorCode`:

| Code | Means | Usually |
|---|---|---|
| `busy` | another call is live (report / start) | normal: answer the caller "busy" through your signalling |
| `alreadyEnded` | the id ended less than 35 s ago | normal: a late push or invite |
| `unknownCall` | no live record for the id | the call ended meanwhile |
| `platformRefused` | the system refused; Android `answer` / `showIncomingScreen` while not visible | per method |
| `invalidId` | not a lowercase UUID | a bug: lower-case and check with `isCallId` |
| `invalidArgument` | label > 128 or `extra` out of limits | a bug |
| `unsupported` | the method does not exist on this platform | a bug: guard by platform |
| `failed` | anything else: `startOutgoing` refused, `reportConnected` before the answer, iOS not started | per method |

Every method answers exactly once, also when the system never answers (iOS answers a CallKit request with no
completion after 10 s).

**Check (step 6):** answer from the lock screen with the app killed: your media starts, `calls()` shows no pending
acks afterwards. Hang up from the system UI: your peer is told and the end is acknowledged. Mute on the iOS lock
screen: your in-app button shows muted, and unmuting in the app works.

---

## 7. WebRTC audio rules (`flutter_webrtc`)

The plugin owns the call's audio session (iOS: CallKit) and route (Android: Telecom). `flutter_webrtc` must not
fight it.

### 7.1 iOS

- **MUST** set `useManualAudio = true` and forward the four audio steps (step 2.3).
- **MUST** clean up in this order: **close the PeerConnection first**, while the local track is still alive;
  **then** stop and dispose the tracks and the stream; **then** `endCall` (if the end did not come from the
  system). The other order makes `flutter_webrtc` call `setActive:NO` under CallKit (error -12988) and leaves
  `RTCAudioSession`'s activation count off by one for the rest of the process, so later calls break too. A call
  ended from the system UI (`CallEnded` first) cleans up in the same order.
- **MUST NOT** dispose the `MediaStream` before the PeerConnection while a CallKit call exists.
- **MUST NOT** call `AVAudioSession.setActive`, `audio_session` or `audioplayers` during a call (ringback and
  busy are `playTone`).

### 7.2 Android

- **MUST** call, at Dart start in each engine that opens media and right before `getUserMedia`:

```dart
// lib/webrtc_audio.dart
import 'package:flutter_webrtc/flutter_webrtc.dart';

Future<void> handAudioToTelecom() async {
  // audioswitch picks no route in NORMAL mode and, without audio focus management, touches neither the mode
  // nor the focus: Telecom stays the only owner of mode and route on every Android version.
  await Helper.setAndroidAudioConfiguration(
    AndroidAudioConfiguration(
      manageAudioFocus: false,
      androidAudioMode: AndroidAudioMode.normal,
      forceHandleAudioRouting: false,
    ),
  );
}
```

- **MUST** open the microphone (`getUserMedia`) only inside a Telecom call: after `startOutgoing` succeeded for an
  outgoing call, after `CallAnswered` for an incoming one.
- **MUST NOT** call `audio_session` focus or activation methods during a call.

### 7.3 Forbidden `flutter_webrtc` helpers (both platforms)

| Helper | Why | Use instead |
|---|---|---|
| `Helper.setSpeakerphoneOn` | iOS: unbalances the activation count; Android: fights Telecom | `setSpeaker` |
| `Helper.setSpeakerphoneOnButPreferBluetooth` | iOS: calls `setActive:YES` | `NativeCallKit.setSpeaker` |
| `Helper.selectAudioOutput` | changes the route behind the system | the system UI / device connection |
| `Helper.clearAndroidCommunicationDevice` | changes the route behind Telecom | — |
| `Helper.setMicrophoneMute` | Android: device-wide mute, out of step with the call | `NativeCallKit.setMuted` + your track |
| setting `RTCVideoRenderer.muted` | calls `Helper.setMicrophoneMute` | `NativeCallKit.setMuted` + your track |
| `MediaStreamTrack.enableSpeakerphone` | same as `setSpeakerphoneOn` | `NativeCallKit.setSpeaker` |
| `Helper.setAppleAudioConfiguration`, `Helper.setAppleAudioIOMode` | iOS: set category and mode over the plugin's | Info.plist `PreferredSampleRate` / `PreferredIOBufferDuration` |

A lint in CI is cheap; this must find nothing:

```bash
grep -rnE "setSpeakerphoneOn|selectAudioOutput|setMicrophoneMute|enableSpeakerphone" lib/
grep -rnE "clearAndroidCommunicationDevice|setAppleAudio|\.muted *=" lib/
```

**Check:** ten calls in a row on one process all have audio both ways; on iOS the activation count is 0 after
each (step 2.4).

### 7.4 Putting it together

The pieces above in one app: `main()`, the listener (`CallBridge`, step 6.3) and a minimal `CallHooks` that opens
and closes WebRTC media in the order of 7.1 and 7.2. With `lib/call_push.dart` (3.3), `lib/call_bridge.dart` (6.3),
`lib/webrtc_audio.dart` (7.2) and `lib/firebase_options.dart` (`flutterfire configure`, 3.3) this compiles. Your
signalling goes where the comments say.

```dart
// lib/main.dart
import 'package:firebase_core/firebase_core.dart';
import 'package:firebase_messaging/firebase_messaging.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import 'call_bridge.dart';
import 'call_media.dart';
import 'call_push.dart';
import 'firebase_options.dart';
import 'webrtc_audio.dart';

final callMedia = CallMedia();

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  if (defaultTargetPlatform == TargetPlatform.android) {
    // Android call pushes only (3.3); iOS calls need no Firebase.
    await Firebase.initializeApp(options: DefaultFirebaseOptions.currentPlatform);
    FirebaseMessaging.onBackgroundMessage(firebaseBackgroundHandler);
    FirebaseMessaging.onMessage.listen((m) => handleCallPush(m.data));
    await handAudioToTelecom(); // 7.2: at Dart start
  }
  await CallBridge(callMedia).start(); // 6.3: subscribe first, then calls()
  runApp(
    const MaterialApp(
      home: Scaffold(body: Center(child: Text('Calls'))),
    ),
  );
}
```

```dart
// lib/call_media.dart
import 'package:flutter/foundation.dart';
import 'package:flutter_native_callkit/flutter_native_callkit.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';

import 'call_bridge.dart';
import 'webrtc_audio.dart';

/// The media of the one call, driven by the plugin's events.
final class CallMedia implements CallHooks {
  RTCPeerConnection? _pc;
  MediaStream? _local;

  /// Outgoing: the system call first, then the microphone (6.5, 7.2).
  Future<void> callOut(String id, String label) async {
    try {
      await NativeCallKit.startOutgoing(id, label: label);
    } on CallKitException {
      return; // failed or busy: there is no system call, so do not place it
    }
    await NativeCallKit.playTone(id, CallTone.ringback);
    await _open();
    // Send your invite for id. On the peer's answer: stopTone(id); once media flows: reportConnected(id).
  }

  /// The user hung up in your call screen: media first, then the end (7.1).
  Future<void> hangUp(String id) async {
    await _close();
    await NativeCallKit.endCall(id, EndCause.endedByApp);
  }

  Future<void> _open() async {
    if (defaultTargetPlatform == TargetPlatform.android) await handAudioToTelecom(); // right before getUserMedia
    final local = await navigator.mediaDevices.getUserMedia({'audio': true, 'video': false});
    final pc = await createPeerConnection({'iceServers': <Map<String, dynamic>>[]});
    _local = local;
    _pc = pc;
    for (final track in local.getAudioTracks()) {
      await pc.addTrack(track, local);
    }
  }

  /// 7.1: the PeerConnection first, while the track is alive; then the tracks and the stream.
  Future<void> _close() async {
    final pc = _pc;
    final local = _local;
    _pc = null;
    _local = null;
    await pc?.close();
    if (local == null) return;
    for (final track in local.getTracks()) {
      await track.stop();
    }
    await local.dispose();
  }

  @override
  Future<void> onShown(String id, Map<String, String> extra) async {
    // Fetch the call from your server with extra['pushNonce'], then NativeCallKit.updateLabel(id, name).
  }

  @override
  Future<void> onAnswered(String id, Map<String, String> extra) async {
    await _open();
    // Answer the caller's offer through your signalling; once media flows:
    await NativeCallKit.reportConnected(id);
  }

  @override
  Future<void> onEnded(String id, EndCause cause, bool answered, Map<String, String> extra) async {
    await _close(); // nothing left to close after hangUp
    // declinedByUser / endedByUser: tell the peer now. CallBridge acknowledges when this returns.
  }

  @override
  void onMute(String id, bool muted) {
    for (final track in _local?.getAudioTracks() ?? const <MediaStreamTrack>[]) {
      track.enabled = !muted;
    }
  }

  @override
  void onRoute(String id, AudioRoute route) {} // redraw your speaker button

  @override
  void onVoipToken(String? token) {} // iOS: send it to your server
}
```

---

## 8. Testing

- **Unit tests:** `NativeCallKit.transport` is replaceable in tests (`@visibleForTesting`): give it a fake
  `NativeCallKitTransport` to drive events and answers without a device.
- **Example app** (`example/` in the repository): one button per API call, the live `calls()` list and an event
  log. It has no push wiring, no FCM and no WebRTC (iOS audio steps are only logged), and no entitlements file, so
  it gets no VoIP token on a device.
- **Android test calls without a push** (example app only): its `TestCallTrigger` receiver is protected by
  `android.permission.DUMP`, which no ordinary app can hold (adb's shell does):

```bash
adb shell am broadcast -n com.calidalab.flutter_native_callkit_example/.TestCallTrigger \
  --es id 6f1c2e8a-4b7d-4c1e-9a3f-2d5b8e7c1a90
adb shell am broadcast -n com.calidalab.flutter_native_callkit_example/.TestCallTrigger \
  --es id 6f1c2e8a-4b7d-4c1e-9a3f-2d5b8e7c1a90 --es action end
```

  For your own app, send a real FCM message (step 5.2); do not ship a receiver like this one.
- **What needs a real device:** PushKit (VoIP pushes), the CallKit lock screen, CallKit audio activation,
  Bluetooth / watch / car answers, Samsung behaviour (full-screen intent denied by default, notifications off).
  The stock emulator allows full-screen intents and shows UI with notifications off, so it hides the Samsung cases.
- **iOS pushes:** a development-signed build gets a sandbox token (send to `api.sandbox.push.apple.com`);
  TestFlight and Ad Hoc builds get production tokens (`api.push.apple.com`). Test the release path on a TestFlight
  or Ad Hoc build before you ship.
- **Release builds:** test on a release build on a device too (R8 on Android, Release configuration on iOS).

Test matrix worth running before a release: incoming while unlocked, locked, app killed (both platforms); answer
and decline from each surface (system UI, notification, full screen, in-app, Bluetooth); outgoing to answer,
decline, busy, no answer; mute and speaker from the system UI and from the app; two calls at once (the second is
`busy`); a late push after the caller cancelled (does not ring).

---

## 9. Release checklist

**Google Play (Play Console → App content):**

- [ ] Foreground service declaration for `FOREGROUND_SERVICE_PHONE_CALL` and `FOREGROUND_SERVICE_MICROPHONE`
      (the plugin's call service uses `phoneCall|microphone`); describe the call use and attach a video if asked.
- [ ] Full-screen intent declaration for `USE_FULL_SCREEN_INTENT` (apps targeting Android 14+: calling apps).

**App Store (App Store Connect):**

- [ ] Remove **China** from the app's storefronts: apps using CallKit are not allowed on the China App Store.
- [ ] Your app's own `PrivacyInfo.xcprivacy`. The plugin ships its own privacy manifest (no tracking, no
      collected data, no required-reason APIs); it does not cover your code.
- [ ] `NSMicrophoneUsageDescription` text that says calls use the microphone.
- [ ] The `voip` background mode is used only for calls, and every VoIP push your server sends is a call (5.1).
- [ ] Your server sends to the production APNs host for App Store / TestFlight tokens.

**Both:**

- [ ] A release build installed on a device opens, rings from a push while locked, and has two-way audio.

---

## 10. Troubleshooting

Each entry: symptom — cause — fix.

**Build and start**

- Build: "minSdkVersion 24 cannot be smaller than version 26" — app `minSdk` left at the Flutter default —
  `minSdk = 26` (step 1).
- The app does not open on Android 8.0 (`NoSuchMethodError: setShowWhenLocked`) — the host calls an API 27
  method — `attachHost`, or the SDK check (step 3.2).
- A debug iOS build crashes at launch with "Info.plist is missing: …" — `UIBackgroundModes` voip / audio or
  `NSMicrophoneUsageDescription` missing — step 2.1.
- Every Dart call fails with `failed`, or `events` delivers an error and nothing more, on iOS —
  `NativeCallKit.start` not called, or called after Dart started listening — step 2.4.
- `invalidId` — an id in upper case or not a UUID — lower-case it, check with `isCallId`.

**No ring**

- No ring on Samsung (Android) — the FCM message has a `notification` block or normal priority; notifications are
  off; the full-screen intent is denied — steps 5.2, 4, 3.4.
- The lock screen shows only a notification and answering asks to unlock — full-screen intent not allowed
  (Android 14+) — step 3.4.
- iOS: no ring while the app is killed — token sent to the wrong APNs host, topic without `.voip`, push type not
  `voip`, or no `aps-environment` entitlement — steps 5.1, 2.1.
- iOS: a push shows a call UI that closes at once, with no event — the push delegate returned `.reportAndFail`, or
  the id was not a lowercase UUID — step 2.2.
- A report throws `alreadyEnded` — the id ended less than 35 s ago (a late push, or a reused id) — step 5.3.

**Silent call**

- Silent call on iOS — `useManualAudio` not set, or the audio steps not forwarded — step 2.3.
- iOS: the first call is fine, later calls are silent or drop — cleanup disposed the tracks before closing the
  PeerConnection, or a `flutter_webrtc` speaker helper was used — steps 7.1, 7.3.
- Android: no microphone when answered locked or in the background — `RECORD_AUDIO` not declared or not granted,
  so the microphone service type was refused — steps 3.1, 4.
- Android: no audio or the wrong route on API 26–30 — `flutter_webrtc`'s audio defaults fight Telecom, or media
  opened before `startOutgoing` — step 7.2.
- The speaker button does nothing, or works only on the second tap — a `flutter_webrtc` speaker helper, or a
  speaker bool carried over from the last call — steps 6.8, 7.3.

**The call ends at once, or ends twice**

- `reportConnected` throws `failed` — called for an incoming call before `CallAnswered` (nothing changes) — call
  it after the answer (step 6.5).
- The call ends at once as `failed` — Android: the call could not be shown (logcat tag `NativeCallKit`, "call not
  shown"); iOS: CallKit did not answer a `startOutgoing` within 10 s, refused a report as an id it already knows
  (a reused id), or the answer of a call CallKit refused (`systemUi == false`) could not open the audio session —
  steps 5.3, 6.4, 6.5.
- `startOutgoing` throws `failed` or `busy` and the app placed the call anyway — no system call exists, so iOS
  audio has no call priority and Android has no background microphone — do not place it (step 6.5).
- Android: an answered call ends as `endedByUser` when the user leaves — the user swiped the app away from Recents;
  this ends the call by design.
- Android: `answer(id)` throws `platformRefused` — your host Activity is not visible — let the user answer on the
  notification or the full screen.
- An answer or an end is handled twice — two `events` listeners, or one in the FCM isolate — steps 6.1, 3.3.
- iOS: declined from the lock screen, but the caller keeps ringing — the app was suspended before it told the
  peer — a background task until the end is acknowledged (step 2.3), acknowledge after the send (step 6.2).

**Other**

- Screenshots of the Android incoming screen are black — the plugin's screens set `FLAG_SECURE` by design —
  capture from the emulator host.
- Calls appear in the iPhone's Phone app Recents — not this plugin (`includesCallsInRecents` is always false) —
  another call plugin is still installed (see [MIGRATING.md](MIGRATING.md)).
