# flutter_native_callkit — wire protocol and record rules

Status: normative for 1.x (1.1.0, 2026-12-21; a breaking change to it needs a new major version). This is the
contract between the Dart API and the native code — for integrating the plugin into an app, read
[INTEGRATION.md](INTEGRATION.md) first. The rules marked "(7th)" come from the design's 7th revision (2026-12-18,
independent review X-01…X-10). The design behind it is [DESIGN.md](DESIGN.md) (the English edition of the author's
design document); "design §n" here and in code comments refers to it. The code and this file are the contract:
where they disagree with each other or with DESIGN.md, that is a bug in this repository. People: report it on the
issue tracker. Coding agents: tell your user; do not file it yourself.

## 1. Channels

| Channel | Name | Notes |
|---|---|---|
| Method | `flutter_native_callkit/methods` | One per engine. Every call is answered **exactly once**. |
| Event | `flutter_native_callkit/events` | One per engine. Native keeps one process-wide hub (§4.2). |

Errors are `FlutterError` / `result.error(code, message, null)` with `code` one of:
`invalidId, invalidArgument, busy, alreadyEnded, unknownCall, platformRefused, unsupported, failed`.
Every call is answered even when the system never answers: on iOS a CallKit request with no completion
within 10 s is answered first (design §6.4; table in §2 below) (7th).
`message` is a fixed English text; it never holds an id, a name, extra values or a token (I-6).

Ids: lowercase UUID, `^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`. Native checks again;
a bad id is `invalidId`, never a crash (I-3). Limits (native checks too, `invalidArgument` when exceeded (7th)):
extra ≤ 8 entries, key 1…64 chars, value ≤ 256 chars; label ≤ 128 chars.

## 2. Methods

| Method | Arguments | Result | iOS | Android |
|---|---|---|---|---|
| `reportIncoming` | id, extra: {String:String} | null | §6.1 (non-PushKit paths: CXProvider.reportNewIncomingCall). CallKit refusal → `platformRefused`; the record: Focus / block list filtered → ended `unanswered`; UUID already known → ended `failed`; any other refusal → kept with systemUi=false (V3, §5) — the same for a PushKit report: V3 applies whatever path reported first, and a later report of that id succeeds on the same record (read `calls()` for its systemUi) | §7.1 addCall incoming + ringing UI; Telecom refusal → `failed`, no record, no event |
| `startOutgoing` | id, label: String? | null | CXStartCallAction; refused → `failed`, no record (D-17). Same live outgoing id → only a new label is applied (7th) | addCall outgoing; refused → `failed`, no record (F5-12). Same id while Telecom adds it → the first request's result (7th) |
| `reportConnecting` | id | null | reportOutgoingCall(startedConnectingAt) for outgoing; state → connecting | state → connecting (no Telecom call) |
| `reportConnected` | id | null | outgoing: reportOutgoingCall(connectedAt); state → active. An incoming call not answered yet → `failed`, nothing changes (7th) | setActive(); state → active. Same rule for an unanswered incoming call (7th) |
| `updateLabel` | id, label | null | CXCallUpdate.localizedCallerName only; seq +1 (7th) | incoming screen text + record label; never Telecom/notification (D-15); seq +1 (7th) |
| `answer` | id | null | CXAnswerCallAction; systemUi=false → app-owned session (§6.3; a session that cannot open ends the call `failed` and answers `failed`) | only while the registered host is resumed, else `platformRefused` (§7.1) |
| `setMuted` | id, muted: bool | null | same value → MuteChanged only; a request for the value already asked for and not yet answered joins that request and gets its result — the record is not written first (7th); else CXSetMutedCallAction (refused → `platformRefused` and one MuteChanged with the current value (7th)); systemUi=false → record + event | record (muteSource=app) + MuteChanged; muted=false also clears global mic mute when set (§7.5) |
| `setSpeaker` | id, on: bool | null | overrideOutputAudioPort(.speaker/.none), then one AudioRouteChanged with the route read after it (also when unchanged) | target already current → one AudioRouteChanged with it; else requestEndpointChange (§7.5) and the AudioRouteChanged comes when Telecom reports the new endpoint (core-telecom answers before it moves) |
| `endCall` | id, cause: EndCause name | null | §4.3 mapping (reportCall(endedAt:reason:) or CXEndCallAction) | disconnect with the cause's DisconnectCause |
| `acknowledge` | id, kind: answered/ended | null | §4.2 | §4.2 |
| `calls` | — | [Snapshot] | live records then tombstones | same |
| `voipToken` | — | String? | current PushKit token (hex lowercase) | `unsupported` |
| `canUseFullScreenIntent` | — | bool | `unsupported` | NotificationManager.canUseFullScreenIntent (API 34+), true below |
| `openFullScreenIntentSettings` | — | null | `unsupported` | ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT (API 34+), app details below |
| `showIncomingScreen` | id | null | `unsupported` | ringing incoming record + host resumed, else `unknownCall`/`alreadyEnded`/`platformRefused` (§5) |
| `playTone` | id, tone: ringback/busy | null | AVAudioPlayer on in-memory PCM, never touches the session; only after AudioActivated (or the app-owned session) | ToneGenerator on STREAM_VOICE_CALL |
| `stopTone` | id | null | stops; an unknown or ended id also answers null (stopping after the end is normal) | same |

Common errors: `invalidId` (bad id), `invalidArgument` (label / extra out of the limits, 7th), `unknownCall` (no live record), `alreadyEnded` (tombstone or
RecentlyEnded), `busy` (another live record, or the id is a live call of the other direction, for
report/start), `unsupported`, `failed`.

Calls that overlap get one result: a `reportIncoming` or `startOutgoing` (7th) of an id whose first request
the system has not answered yet, and an `answer` while an answer of the same call is on its way, wait for that
one and get its result (one system request). If the call ends meanwhile they all get `alreadyEnded`.

A `reportIncoming` of a live incoming id — from the app or, on iOS, a PushKit report under rule 2 of §6.1 —
adds the extra entries the record lacks; entries it has keep their values, and entries that would take it past
8 are not added; a change raises seq. The push's nonce thus reaches the record whichever path reported first
(review, 2026-12-19).

Android, one incoming UI at a time (design §7.2): the ringing notification shows no heads-up while the incoming screen
is in front, nor for 500 ms after an incoming call is shown with the host resumed on a phone in use (display on, no
lock screen; 2 s once `showIncomingScreen` was called) until the screen starts. When the user leaves the screen
and the call still rings, the heads-up comes back (on the lock screen Android shows the notification's card instead).

iOS, no CallKit completion within 10 s (7th, design §6.4) — the reply goes first, a late completion only
updates state:

| Request | Reply at 10 s | State |
|---|---|---|
| answer, setMuted | `platformRefused` | unchanged; a later perform applies as usual |
| startOutgoing | `failed` | the record ends `failed` and CallKit is told `.failed`; a late success ends that UUID `.failed` |
| endCall | null | as an error completion: a live record is reported `.failed` and ends |
| reportIncoming / PushKit report | `platformRefused` / PushKit completion | the record stays; a late result applies as usual, none at all → the ring time ends it `unanswered` |
`endCall` of an unknown id is **not** an error: it adds the id to RecentlyEnded (§4.1) and answers null.
`endCall`/`acknowledge` on a tombstone answer null.

## 3. The record (design §4.1)

```
Record { id, direction(incoming|outgoing), state(ringing|dialing|connecting|active), systemUi, answered,
         muted, muteSource(app|system, Android), audioActive, route?, seq, extra, label?, ringDeadline,
         pendingAcks, tag }
Tombstone { id, direction, cause, answered, extra, endedAt, seq, pendingAcks }
RecentlyEnded { id, endedAt }
```

- One owner: `CallStore` (iOS: its serial queue = the CXProvider delegate queue; Android: the main thread).
- **seq** starts at 1 when the record is created and rises by 1 with every change of any field and with every
  record event, echo events included (a `setMuted` / `setSpeaker` that changed nothing). Each event of the
  record carries the seq after its change, so a listener can drop anything not newer than what it holds.
  The tombstone keeps the last seq + 1.
- **One call at a time (I-2)**: report/start with another id while a live record exists → `busy`, before any
  notification, ringtone, Telecom or CallKit call. Tombstones do not count.
- **Same id again (I-1)**: report of a live id refreshes nothing visible except a new label; no new
  notification, ring, Telecom call, event or deadline. Report of a tombstone or RecentlyEnded id → `alreadyEnded`.
- **Ring time**: `ringDeadline` = creation + ringSeconds (default 35, config). At the deadline an unanswered
  incoming record ends with `unanswered`. Fixed at creation (REQ-AND-02).
- **Tombstone**: made at the end; removed when its pendingAcks are empty or 35 s after the end, whichever
  comes first. **RecentlyEnded**: every ended id for 35 s, independent of acks.
- **Android, incoming report refused by Telecom** (`addCall` fails): the record is removed, the id goes to
  RecentlyEnded, the reply is `failed` and no event is sent (nothing was shown). Adds run one at a time
  (core-telecom refuses an add while another is in flight), so a refusal is never caused by the previous
  call's add (7th).
- **Android, an error while the call is being shown** (notification, ringer or service throws in onAdded):
  the call ends `failed` (an `ended` event), Telecom is disconnected, the reply is `failed` (7th).
- **Android, ending**: the record ends first, then Telecom is disconnected; a Telecom end that arrives for an
  ended record does nothing (one `ended` per call, I-10) (7th).
- **Android, systemUi** is always true (no record exists without Telecom).
- **Android, Telecom ends a ringing call**: Telecom's reject (watch, car, Bluetooth — DisconnectCause REJECTED)
  → `declinedByUser`; any other Telecom end while ringing → `unanswered`; after the answer → `endedByUser`.
- The tombstone keeps `systemUi` (false for a call CallKit refused to show).
- **tag**: 4 hex chars from a random source at creation, never derived from the id; the only per-call value
  allowed in logs (I-6).

States: incoming `ringing → connecting (answered) → active (reportConnected)`; outgoing
`dialing → connecting (reportConnecting, iOS) → active`. `answered` becomes true on the answer of an incoming
call and stays true; outgoing calls never set it.

## 4. Snapshot (calls()) — wire map

```
{ id, direction, state ("ended" for a tombstone), systemUi: bool, answered: bool, muted: bool,
  audioActive: bool, route: receiver|speaker|bluetooth|wired|other|null, seq: int,
  cause: EndCause name|null, extra: {String:String}, pendingAcks: [answered|ended] }
```

## 5. Events — wire maps

Every event is a flat map with `kind`. Record events carry `id` and `seq`.

| kind | fields | when |
|---|---|---|
| `shown` | id, seq | incoming call's system UI up (not for BFU, busy refusal, failed report). Outgoing calls have none: the `startOutgoing` reply means it |
| `answered` | id, seq | user or system answered; adds pendingAck answered |
| `ended` | id, seq, cause, answered, extra | end; adds pendingAck ended |
| `muteChanged` | id, seq, muted | mute changed, or a setMuted that changed nothing — a system perform with the value the call already has sends none (iOS performs an app-requested mute twice, device P2 2026-12-19) |
| `audioActivated` / `audioDeactivated` | id, seq | iOS didActivate / didDeactivate for the record. `audioDeactivated` only for a record that had `audioActivated` (7th) |
| `routeChanged` | id, seq, route | route changed, or a setSpeaker that changed nothing |
| `actionTimedOut` | id, action: answer/end/start/mute/other (an enum in Dart, 7th) | iOS timedOutPerforming |
| `providerReset` | count | iOS providerDidReset; each live record first gets its own `ended` with cause `reset` (I-10) |
| `voipToken` | token: String? | iOS token change; a new listener gets the current value first |
| `eventsDropped` | count | queue overflow: sent first to an engine that starts listening and missed `count` events (engines listening at the time received them all) |

**Hub (design §4.2)**: one process-wide queue (max 64). Each engine that listens gets every new event. When an
engine starts listening it first gets the queued events it has not received. An event leaves the queue when
its call has neither a record nor a tombstone — the app acknowledged it fully, or 35 s passed after the end
(I-7); a call the app already handled is not replayed to a new engine. RecentlyEnded only refuses reports. On overflow the oldest
are dropped; an engine that attaches later and would have received them gets `eventsDropped` first. Events are sent on
the platform main thread. On the Dart side one native listener serves every Dart listener and stops when the
last Dart listener cancels (so native keeps what the engine has not received); a Dart listener that joins
while others listen gets the current `voipToken` first.

## 6. Configuration (read natively at startup; no Dart configure)

iOS — `Info.plist` dictionary `NativeCallKit`:

| Key | Type | Default |
|---|---|---|
| `AnonymousLabel` | String | "<CFBundleDisplayName> Call" (CallKit shows the app's name as the provider) |
| `RingtoneSound` | String (bundle file) | system default |
| `IconTemplateImage` | String (asset name) | none |
| `RingSeconds` | Number, clamped 5…120 | 35 |
| `RingbackSound` | String (bundle file) | generated 425 Hz, 1 s on / 4 s off |
| `BusySound` | String (bundle file) | generated 425 Hz, 0.5 s on / 0.5 s off |
| `PreferredSampleRate` | Number (Hz), 8000…48000 (8th) | 48000 |
| `PreferredIOBufferDuration` | Number (s), 0.002…0.1 (8th) | 0.02 |

The provider's name is the app's display name: `CXProviderConfiguration.localizedName` is "No longer supported" since iOS 14. At start the plugin reads the VoIP token PushKit already holds (8th), so `voipToken()` has it even when `didUpdate` does not come again.

Fixed (not configurable): includesCallsInRecents=false, supportsVideo=false, maximumCallGroups=1,
maximumCallsPerCallGroup=1, supportedHandleTypes=[.generic], supportsHolding=false, supportsGrouping=false,
supportsUngrouping=false, supportsDTMF=false. `UIBackgroundModes` must contain `voip` and `audio` (S-12) and
`NSMicrophoneUsageDescription` must exist — checked at start; a missing entry is one fixed error line and an
assertion failure in debug builds.

Android — `<meta-data>` in the app manifest's `<application>` and resources:

| meta-data name | Type | Default |
|---|---|---|
| `com.calidalab.nativecallkit.RING_SECONDS` | integer, clamped 5…120 | 35 |
| `com.calidalab.nativecallkit.SMALL_ICON` | drawable resource | app icon |
| `com.calidalab.nativecallkit.ACCENT_COLOR` | color resource (`android:resource`) or color value (`android:value="#RRGGBB"`, 1.1.0) | none |
| `com.calidalab.nativecallkit.RINGTONE` | raw resource | default ringtone |
| `com.calidalab.nativecallkit.RINGBACK` | raw resource | ToneGenerator TONE_SUP_RINGTONE |
| `com.calidalab.nativecallkit.BUSY` | raw resource | ToneGenerator TONE_SUP_BUSY |
| `com.calidalab.nativecallkit.NOTIFICATION_ID_BASE` | integer | 7100. The plugin uses ids base…base+64 (64 call notifications in turn, base+64 a placeholder); the app must not post its own notifications with these ids — `startForeground` takes no tag (7th) |

Strings are resources the app can override: `nck_anonymous_label`, `nck_channel_incoming`,
`nck_channel_ongoing`, `nck_incoming`, `nck_ongoing`, `nck_ending`, `nck_answer`, `nck_decline`,
`nck_hang_up`. Defaults are English.

## 7. Native host API

iOS (Runner):

```swift
NativeCallKit.start(pushDelegate: NativeCallKitPushDelegate, hostDelegate: NativeCallKitHostDelegate)
// call from application(_:didFinishLaunchingWithOptions:) before returning; creates CXProvider and
// PKPushRegistry (design §6.1).

public enum NativeCallKitPushDecision {
  case report(callId: String, extra: [String: String])   // ring (push rules 2–4 of §6.1 apply)
  case reportAndFail                                     // malformed or unanswerable (BFU), no event (I-9): with a live call, rule 3;
                                                         // else a fresh UUID reported and ended failed — nothing when mustReport is false (7th)
}
public protocol NativeCallKitPushDelegate: AnyObject {
  func nativeCallKitDecide(_ payload: [AnyHashable: Any]) -> NativeCallKitPushDecision   // synchronous, on the plugin queue
}
public enum NativeCallKitAudioStep {
  case activate(AVAudioSession)       // CallKit's didActivate: RTCAudioSession.audioSessionDidActivate + isAudioEnabled = true
  case enableWithoutActivation        // no didActivate within 2 s (§6.3 fallback): isAudioEnabled = true only
  case deactivate(AVAudioSession)     // CallKit's didDeactivate: audioSessionDidDeactivate + isAudioEnabled = false
  case disableWithoutDeactivation     // the call ended after the fallback: isAudioEnabled = false only
}
public protocol NativeCallKitHostDelegate: AnyObject {
  func nativeCallKitAudio(_ step: NativeCallKitAudioStep, callId: String)   // on the plugin queue (serial, not main)
  func nativeCallKitDidAnswer(callId: String)         // e.g. begin a background task
  func nativeCallKitCallDidEnd(callId: String)        // the end; the app has not handled it yet
  func nativeCallKitEndAcknowledged(callId: String)   // the end is settled (below); empty default implementation
}
```

**End-acknowledged hook** (device test, 2026-12-19): a call's end reaches the app as an `ended` event and the app
still has work to do for it (for example sending a hang-up to the peer). iOS suspends a background app as soon as
nothing keeps it running — on the device a decline from the lock screen was followed by suspension 165 ms later,
before the app's hang-up left, and the caller rang to its timeout. The host keeps the process
running from `nativeCallKitCallDidEnd` to `nativeCallKitEndAcknowledged` (a background task), and the app
acknowledges the end once it has handled it. Rules:

- `nativeCallKitCallDidEnd(id)` is the first step of an end: before the plugin deactivates a session it owns (a record
  CallKit refused, design §6.3) and before the `ended` event — the host's background task exists before the process can
  lose its audio or the app can acknowledge the end.
- `nativeCallKitEndAcknowledged(id)` runs exactly once for each call that had `nativeCallKitCallDidEnd`, always
  after it, on the plugin queue: when `acknowledge(id, ended)` clears that tombstone's pending end, or — the app
  never acknowledged it — when the tombstone expires 35 s after the end (§3) and the plugin drops the end.
- No end is settled at once: every end the plugin makes (every cause, `reset` included, also the ends the app
  asked for with `endCall` — the app acknowledges those on their event) adds the pending ack `ended` (§5).
  Ids that never had a record — a push reported and failed (`reportAndFail`, rule 1 and 2a of §6.1), `endCall`
  of an unknown id, a start CallKit refused (D-17) — have neither the end hook nor this one.
- An `acknowledge(id, answered)`, a second `acknowledge(id, ended)`, an acknowledge of a live record or of an
  unknown id run no hook.

Both delegates are held strongly from `start` on. All hooks run on the plugin's serial queue.
The plugin decides when to send each audio step (pairing rule §6.3: every activate/enable is paired with one
deactivate/disable; a late didActivate after the fallback is paired too); the host forwards to RTCAudioSession.
A didDeactivate closes whichever link is open (the session is off); if that call is live and needs audio, the
2 s fallback is armed again (7th, design §6.3).

Android (host activity):

```kotlin
NativeCallKit.attachHost(activity)                   // 1.1.0, in onCreate after super.onCreate: registerHost + the
                                                     // window shows over the keyguard while the grant is not none
NativeCallKit.registerHost(activity)                 // in onCreate; the plugin tracks resumed/destroyed
NativeCallKit.acceptGrant(context): AcceptGrant      // state none|acceptPending|callUnderWay + listener (§7.3)
```

`attachHost` applies the grant now and on every change — `setShowWhenLocked` on API 27+, `FLAG_SHOW_WHEN_LOCKED` on API
26 — and drops its listener when the Activity is destroyed. A host that applies the grant itself calls `registerHost`
and follows `acceptGrant` the same way (`setShowWhenLocked` does not exist on API 26). Notification buttons carry the id
as an extra only; calls are told apart by request code. Answer → `AnswerActivity` and the full-screen intent →
`IncomingCallActivity` (`PendingIntent.getActivity`). Decline and the ongoing call's Hang up go to the call service
(`PendingIntent.getService`) while a host Activity is alive and not finishing — the lock screen asks no unlock for it —
and to `DeclineActivity` (`getActivity`) otherwise, so the host opens and its engine can tell the caller; the
notification is built again when the host comes or goes, and a service decline that arrives with no host only rebuilds
it. A decline on `IncomingCallActivity` also opens the host when none is alive. Several host activities may be
registered. None of the Activities hosts Flutter (I-11).

## 8. Logging (I-6)

Allowed: fixed texts, state names, error codes, counts, durations, the record tag, route/port **types**.
Never: id (any part), nonce, token, label, extra, Bluetooth/port names, addresses. iOS uses `os_log` with
subsystem `com.calidalab.nativecallkit` and `%{public}` only for allowed values; Android tag `NativeCallKit`.
