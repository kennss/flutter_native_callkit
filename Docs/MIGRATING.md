# Migrating from flutter_callkit_incoming

How to move an app from flutter_callkit_incoming (checked against 2.5.8) to flutter_native_callkit, and what to
clean up.

Read [INTEGRATION.md](INTEGRATION.md) for the full setup; this file covers only what changes and what must go.

## Why the models differ

flutter_callkit_incoming and this plugin solve the same problem with different state models. Most of the porting
work is adapting to these four differences, not renaming calls.

Each line: flutter_callkit_incoming → flutter_native_callkit.

- **Call state:** one shared "current call" on iOS, and on Android a list kept in SharedPreferences
  (`ACTIVE_CALLS`) that outlives the process → one record **per id**, owned by the plugin, in memory only;
  `calls()` returns them all.
- **Id:** any string → a **lowercase UUID**, the same on every path (push, socket, Dart).
- **Calls at once:** several (CallKit may show "End & Accept") → **one**: a second report or start fails with
  `busy` before anything rings.
- **Events:** lost while no Dart listener is attached, and a new subscription replaced the native sink → queued;
  `answered` and `ended` stay until you `acknowledge` them and are replayed to an engine that starts later.
- **Ended calls:** an id can ring again → an ended id is refused for 35 s (`alreadyEnded`).
- **End reason:** one event per kind (decline, ended, timeout) → one `CallEnded` with an `EndCause`.
- **Caller name:** passed when the call is shown (`nameCaller`, `handle`, `avatar`) → shown anonymously, named
  later with `updateLabel`, in memory only.
- **Call history:** `includesCallsInRecents` defaults to true on iOS → never in Recents or the system call log.
- **iOS audio session:** the plugin can call `setActive` (`audioSessionActive`, `configureAudioSession`) →
  CallKit only; your audio stack gets four forwarded steps.
- **Android:** its own notification UI and a self-managed ConnectionService → Jetpack core-telecom and the
  plugin's own call service (`phoneCall|microphone`).
- **iOS PushKit:** your AppDelegate owns `PKPushRegistry` and calls the plugin → the plugin owns
  `PKPushRegistry`; you only decide per push.

Three consequences to plan for:

1. **Ids.** If your server or caller used a non-UUID id (or upper case), switch to a lowercase UUID created once
   per call and sent unchanged in the push and in your signalling. Pushes that carry a different id than your socket
   invite produce two calls in the old plugin and a `busy` in this one.
2. **One owner, one listener.** Remove any second copy of call state in your app that the old plugin forced on
   you (watchdogs, "current call" caches, replay timers). Listen to `NativeCallKit.events` in one place in the main
   engine, read state with `calls()`, and acknowledge.
3. **Acknowledge.** Every `CallAnswered` and `CallEnded` must be acknowledged once handled
   (INTEGRATION.md 6.2). On Android the plugin's call service and "Ending call" notification stay until then (or
   35 s).

## API mapping

### Methods

| flutter_callkit_incoming | flutter_native_callkit | Notes |
|---|---|---|
| `showCallkitIncoming(params)` | `reportIncoming(id, extra: {…})` | `extra`: `Map<String, String>`, ≤ 8 entries |
| `CallKitParams.nameCaller` | `updateLabel(id, name)` after the report | the report itself is anonymous |
| `CallKitParams.handle`, `avatar`, `type` (video) | no equivalent | no handle or avatar is shown; audio only |
| `CallKitParams.duration` | Info.plist `RingSeconds` / meta-data `RING_SECONDS` | the old value is in **milliseconds** (default 30000): divide by 1000; the new one is seconds, 5–120, default 35 |
| `appName`, `textAccept`, `textDecline` | iOS: display name, `AnonymousLabel`; Android: `nck_*` strings | |
| `android.ringtonePath` / `ios.ringtonePath` | meta-data `RINGTONE` (raw resource) / Info.plist `RingtoneSound` | |
| `ios.audioSession*`, `configureAudioSession` | Info.plist `PreferredSampleRate`, `PreferredIOBufferDuration` | |
| `includesCallsInRecents` (native default true; not in 2.5.8's `IOSParams`) | no equivalent | always false |
| `startCall(params)` | `startOutgoing(id, label: …)` | throws `failed` / `busy`: do not place the call |
| `setCallConnected(id)` | `reportConnected(id)`, iOS also `reportConnecting(id)` | incoming: after `CallAnswered` |
| `endCall(id)` | `endCall(id, cause)` | pick the `EndCause` (INTEGRATION.md 6.6) |
| `endAllCalls()` | no equivalent | one call at a time: `endCall` the live record from `calls()` |
| `muteCall(id, isMuted: …)` | `setMuted(id, muted)` | the result is a `MuteChanged` event |
| `isMuted(id)` | `calls()` → `muted` | |
| `holdCall(id, …)` | no equivalent | hold is not supported |
| `activeCalls()` | `calls()` | typed `CallSnapshot`s, live records and recent ends |
| `getDevicePushTokenVoIP()` | `voipToken()` + `VoipToken` events | iOS only; Android throws `unsupported` |
| `showMissCallNotification(params)` | no equivalent | no missed-call notification: post your own if needed |
| `hideCallkitIncoming(params)` | `endCall(id, cause)` | the notification goes with the call |
| `silenceEvents()` / `unsilenceEvents()` | no equivalent | events queue until a listener and an acknowledge |
| `requestNotificationPermission(…)` | no equivalent | request `POST_NOTIFICATIONS` in your app (INTEGRATION.md 4) |
| `canUseFullScreenIntent()` | `canUseFullScreenIntent()` | Android; iOS throws `unsupported` |
| `requestFullIntentPermission()` | `openFullScreenIntentSettings()` | Android |
| `onEvent` | `events` | sealed `CallEvent` classes, one listener in the main engine |
| — | `answer(id)` | answer from your own in-app screen |
| — | `setSpeaker(id, on)` | replaces `flutter_webrtc` speaker helpers |
| — | `playTone` / `stopTone` | ringback and busy without touching the audio session |
| — | `showIncomingScreen(id)` | Android: open the incoming screen while your app is visible |

### Events

| flutter_callkit_incoming `Event` | flutter_native_callkit | Notes |
|---|---|---|
| `actionDidUpdateDevicePushTokenVoip` | `VoipToken(token)` | the current token first, to each new listener |
| `actionCallIncoming` | `CallShown(id)` | not sent for a push that could not become a call |
| `actionCallStart` | no event | `startOutgoing` returning is the start |
| `actionCallAccept` | `CallAnswered(id)` | acknowledge with `AckKind.answered` |
| `actionCallDecline` | `CallEnded(cause: declinedByUser)` | acknowledge with `AckKind.ended` |
| `actionCallEnded` | `CallEnded(cause: endedByUser, …)` | and every other cause; `answered` says if answered |
| `actionCallTimeout` | `CallEnded(cause: unanswered)` | |
| `actionCallConnected` | no event | you report it with `reportConnected` |
| `actionCallCallback` | no equivalent | no missed-call notification |
| `actionCallToggleMute` | `MuteChanged(id, muted)` | Android too |
| `actionCallToggleHold`, `…ToggleDmtf`, `…ToggleGroup` | no equivalent | not supported |
| `actionCallToggleAudioSession` | `AudioActivated` / `AudioDeactivated` | plus the iOS host delegate's audio steps |
| `actionCallCustom` | no equivalent | |
| — | `AudioRouteChanged`, `ActionTimedOut`, `ProviderReset`, `EventsDropped` | INTEGRATION.md 6.1 |

## Native setup differences

### iOS

- Your AppDelegate creates `PKPushRegistry` and implements `PKPushRegistryDelegate` → delete it;
  `NativeCallKit.start` creates the registry.
- `SwiftFlutterCallkitIncomingPlugin.sharedInstance?.showCallkitIncoming(data, fromPushKit: true)` → return
  `.report(callId:extra:)` from your `NativeCallKitPushDelegate`.
- `setDevicePushTokenVoIP(token)` in `didUpdate pushCredentials` → nothing; the plugin reads the token.
- `CallkitIncomingAppDelegate.onAccept` / `onDecline` / `onEnd` / `onTimeOut` → the Dart events; natively,
  `nativeCallKitDidAnswer` and `nativeCallKitCallDidEnd` (background task only).
- `didActivateAudioSession` / `didDeactivateAudioSession` → `nativeCallKitAudio(step, callId:)`, forwarded to
  `RTCAudioSession` (INTEGRATION.md 2.3).
- Your own `AVAudioSession.setActive` calls around calls → remove every one while a CallKit call exists.

Add `RTCAudioSession.sharedInstance().useManualAudio = true` before `NativeCallKit.start`. Any workaround that
woke WebRTC's audio by hand (fake interruption notifications, delayed replays of the activation) must go.

### Android

- `minSdk` as low as the old plugin allowed → `minSdk = 26`.
- Nothing in your MainActivity, or your own keyguard handling → `NativeCallKit.attachHost(this)` in `onCreate`
  (1.1.0).
- `showWhenLocked` on your Activity in the manifest, if you added it → remove it; the plugin's grant decides
  (INTEGRATION.md 3.2).
- `RECORD_AUDIO` declared or not → **declare it** in your manifest and request it before the first call.
- `FlutterCallkitIncoming.showCallkitIncoming` in the FCM handler → `NativeCallKit.reportIncoming`
  (INTEGRATION.md 3.3).
- Your own foreground service that kept the microphone in the background → remove it; the plugin's call service
  holds `phoneCall|microphone`.
- `Helper.setSpeakerphoneOn` for the speaker → `NativeCallKit.setSpeaker`, plus `setAndroidAudioConfiguration`
  (INTEGRATION.md 7.2).

The old plugin's manifest entries (its Activities, receiver, services, `DISABLE_KEYGUARD`,
`ACCESS_NOTIFICATION_POLICY`, `INTERNET`, the `PERMISSION_CALL` permission) leave with the dependency. Remove
anything your own manifest or code added for them (intent filters or actions under
`com.hiennv.flutter_callkit_incoming`). Check that your release manifest still gets
`android.permission.INTERNET` (`firebase_messaging` brings it; this plugin and `flutter_webrtc` do not): declare it
in `src/main/AndroidManifest.xml` if no other dependency does.

### Server and push payload

- Keep one lowercase UUID per call in every push and in your signalling (INTEGRATION.md 5.3).
- Remove the caller's name, handle and avatar from pushes: the call is shown anonymously and named with
  `updateLabel` after your app fetched the call.
- iOS: a VoIP push must still be one per incoming call, never for cancels or updates (INTEGRATION.md 5.1).
- Android: the FCM message must stay **data-only** and **high priority** (INTEGRATION.md 5.2).

## Data the old plugin leaves on the device

Removing the dependency does not remove what it stored on the user's device. Clean it up once per launch: each
step is idempotent and cheap (unregistering an account that is not there, or deleting a missing file or channel,
does nothing).

**Android:**

- The self-managed **PhoneAccount** the old plugin registered (`InAppCallManager`, present in 2.5.8):
  component `com.hiennv.flutter_callkit_incoming.CallkitConnectionService` in your package, account id
  `flutter_callkit_incoming_in_app_call_account`. core-telecom registers its own account and unregisters only that
  one, so the old one stays in Telecom until you remove it.
- The **SharedPreferences** file `flutter_callkit_incoming` (its stored active calls, with their ids and extras).
- The **notification channels** `callkit_incoming_channel_id`, `callkit_ongoing_channel_id` and
  `callkit_missed_channel_id`. They would stay in your app's notification settings, and old missed-call
  notifications go with them.
- Anything your app added around the old plugin (its own call preferences files or notification channels).

```kotlin
// android/app/src/main/kotlin/com/example/app/MainActivity.kt — keep your package line and what the class has;
// add the marked lines and the function.
package com.example.app

import android.app.NotificationManager            // added
import android.content.ComponentName              // added
import android.os.Bundle                          // added
import android.telecom.PhoneAccountHandle         // added
import android.telecom.TelecomManager             // added
import com.calidalab.nativecallkit.NativeCallKit  // added
import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeCallKit.attachHost(this)              // added (INTEGRATION.md 3.2)
        removeFlutterCallkitIncomingLeftovers()     // added
    }

    /** Added: what flutter_callkit_incoming left on the device. Idempotent; each step on its own. */
    private fun removeFlutterCallkitIncomingLeftovers() {
        runCatching {
            getSystemService(TelecomManager::class.java)?.unregisterPhoneAccount(
                PhoneAccountHandle(
                    ComponentName(packageName, "com.hiennv.flutter_callkit_incoming.CallkitConnectionService"),
                    "flutter_callkit_incoming_in_app_call_account",
                ),
            )
        }
        runCatching { deleteSharedPreferences("flutter_callkit_incoming") }
        val notifications = getSystemService(NotificationManager::class.java) ?: return
        val oldChannels = listOf(
            "callkit_incoming_channel_id",
            "callkit_ongoing_channel_id",
            "callkit_missed_channel_id",
        )
        for (channel in oldChannels) {
            runCatching { notifications.deleteNotificationChannel(channel) }
        }
    }
}
```

**iOS:**

- The **UserDefaults** key `DevicePushTokenVoIP` (the old plugin's copy of the VoIP token):
  `UserDefaults.standard.removeObject(forKey: "DevicePushTokenVoIP")` in `didFinishLaunching`.

**Server:** nothing changes in the tokens themselves. The VoIP token is the same PushKit token; keep it and keep
updating it from `VoipToken` events.

## Step list

1. Replace the dependency: remove `flutter_callkit_incoming`, `flutter pub add flutter_native_callkit` (1.1.0 or
   later, for `attachHost`). Set Android `minSdk = 26` and the iOS deployment target 15.0.
2. iOS: delete your `PKPushRegistry` code and the old plugin's AppDelegate calls; add the push and host delegates,
   `useManualAudio`, and `NativeCallKit.start` before `super` (INTEGRATION.md 2). Check the Info.plist keys.
3. Android: `attachHost`, `RECORD_AUDIO`, remove any `showWhenLocked` and your own call foreground service
   (INTEGRATION.md 3).
4. Make the call id one lowercase UUID end to end; drop names from pushes (INTEGRATION.md 5).
5. Dart: replace the `onEvent` listener with one `events` listener in the main engine, map the events (table
   above), add `acknowledge`, and read state with `calls()` at start (INTEGRATION.md 6).
6. Replace `showCallkitIncoming`, `startCall`, `setCallConnected`, `endCall`, `muteCall` with the new calls;
   pass an `EndCause` to every `endCall`; remove `endAllCalls`, hold and missed-call notification code.
7. Apply the WebRTC rules: no `setActive`, no speaker / mute helpers, cleanup order, Android audio configuration
   (INTEGRATION.md 7).
8. Add the leftover cleanup above.
9. Test on devices (INTEGRATION.md 8): locked and killed, both platforms, both directions, and a second call
   during a call (`busy`).
