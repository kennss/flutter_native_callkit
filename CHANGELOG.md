# Changelog

## 1.1.1 (2026-12-31)

A fix for Android. No API change; nothing to change in your app.

- **No notification banner over the incoming screen.** With the app in front, `showIncomingScreen` opened the full
  screen while the heads-up of the same call stayed on top of it for the whole ring. The plugin now shows one at a time:
  while the incoming screen is in front the notification stays in the shade, and the heads-up comes back when the user
  leaves the screen with the call still ringing.
- An app in front that does not call `showIncomingScreen` gets the heads-up 500 ms after the call is shown. To never see
  it, call `showIncomingScreen(id)` as soon as you get `CallShown` ([Docs/INTEGRATION.md](Docs/INTEGRATION.md), step 6.9).

## 1.1.0 (2026-12-21)

For integrators: everything an app needs is now in one guide, and the Android host setup is one call.

- **`NativeCallKit.attachHost(activity)` (Android).** Registers the host Activity and shows it over the lock screen
  exactly while the accept grant allows it — `setShowWhenLocked` on API 27+, `FLAG_SHOW_WHEN_LOCKED` on API 26 — and
  drops its listener when the Activity is destroyed. The host code shown in the 1.0.0 README and example called
  `setShowWhenLocked` on every API level, which does not exist on Android 8.0: a host copied from it crashes there.
  Replace it with `attachHost`. `registerHost` and `acceptGrant` are unchanged.
- **`ACCENT_COLOR` takes a color value** (`android:value="#RRGGBB"`) as well as a color resource. A value used to
  stop the plugin from starting; another resource type (a drawable, say) is now one log line and no accent.
- **Docs:** [Docs/INTEGRATION.md](Docs/INTEGRATION.md), the step-by-step guide for people and coding agents (the
  push format, runtime permissions, the WebRTC audio rules, cold start, the release checklist, troubleshooting), and
  [Docs/MIGRATING.md](Docs/MIGRATING.md) from flutter_callkit_incoming. The README states `minSdk = 26`, the Kotlin
  imports, `RECORD_AUDIO` and the permissions the app asks for. Its iOS sample validates the id and the nonce and
  forwards the four audio steps to WebRTC (1.0.0 left the body as a comment), and its event listener handles one
  event at a time (a replayed answer and end of the same call no longer overlap). The push nonce is `pushNonce` in
  every document and in the example. Snippets of files a Flutter app already has show only the lines to add. The
  example has a README. pub.dev's documentation link points to the guide.
- The formatter's line length (120) is set in `analysis_options.yaml`, so `dart format` formats the same way
  everywhere, pub.dev's analysis included.

## 1.0.0 (2026-12-21)

First stable release. The API and wire protocol in [Docs/PROTOCOL.md](Docs/PROTOCOL.md) are stable: a breaking change
comes only with 2.0.0. In production in SnowChat 1.0.0+1031 on Android and iPhone. Tested devices and the support
policy: README, Support.

- Android incoming screen (SnowChat device test 2026-12-21, Galaxy): layout `nck_incoming_call` — the app's own
  icon, the label, round Decline / Answer at the bottom; colours in `res/values/colors.xml` (`nck_*`, overridable
  like the strings). Before, two DeviceDefault Buttons that One UI drew as overlapping grey pills in the middle of the
  screen, where a hand picking the phone up touched Decline.
- Android proximity screen-off (SnowChat B-7, 2026-12-21): while the live call is on the earpiece and not ringing in,
  the plugin holds PROXIMITY_SCREEN_OFF_WAKE_LOCK, so an ear no longer presses the call screen. A route leaving the
  earpiece turns the screen on at once; after the end it comes on when the phone leaves the ear. One rule in
  CallController.applyProximity. iOS needs nothing: CallKit already turns the screen off (device test).
- Android Bluetooth answer while locked (SnowChat B-8, 2026-12-21, Galaxy + Galaxy Buds): the call ended 0.1 s after
  it was answered. The incoming screen finished before the host opened, Android removed its task and called the
  service's onTaskRemoved (it does for every task of the package), and the plugin read that as the app swiped away.
  onTaskRemoved now ignores tasks rooted at the plugin's own screens (isPluginScreen).
- Android 8.0 (API 26): the plugin's Activities no longer call setShowWhenLocked / setTurnScreenOn (API 27), which
  threw NoSuchMethodError; they set the window flags there.

### Before 1.0 (development, not released)

- First version: CallKit + PushKit on iOS, core-telecom on Android (design 6th revision).
- Design 7th revision (independent review X-01…X-10): Android collects a call's Telecom flows outside
  addCall's block so addCall returns when Telecom ends the call, runs adds one at a time, ends the record
  before Telecom is disconnected, ends a call it could not show as failed; requests waiting for a call's
  add share its result; iOS answers every CallKit request within 10 s, joins a mute already asked for,
  re-arms the audio fallback after a late didDeactivate, and reports nothing for a push that needs no
  report and names no call; reportConnected needs an answer; a label change bumps seq; plugin
  notification ids come from NOTIFICATION_ID_BASE; new error code invalidArgument; ActionTimedOut.action
  is an enum.
- Device tests (iPhone, Galaxy): iOS sends no MuteChanged for a CallKit mute perform that changes
  nothing — iOS performs an app-requested mute a second time.
- Design 8th (SnowChat integration): iOS Info.plist keys PreferredSampleRate and PreferredIOBufferDuration;
  the VoIP token PushKit already holds is read at start.
- SnowChat P4 review (M-2): a PushKit report CallKit refuses for a reason other than filtered / already
  known keeps its record with systemUi=false, like a report from the app (V3 applies whatever path
  reported first); the ring time ends it as unanswered.
- SnowChat P4 review round 2: a second report of a live incoming id (either platform; on iOS also a
  PushKit report under rule 2) adds the extra entries the record lacks — existing entries keep their
  values, nothing past 8 entries, seq +1 on a change (Docs/PROTOCOL.md §2). Before, a push's nonce was
  lost when the app had reported the call first.
- SnowChat P4 device test (iPhone 13, iOS 27, background end): new iOS host hook
  `NativeCallKitHostDelegate.nativeCallKitEndAcknowledged(callId:)` (empty default implementation, additive) —
  runs once per ended call, after `nativeCallKitCallDidEnd`, when the app acknowledges the end or when the
  tombstone expires unacknowledged after 35 s (Docs/PROTOCOL.md §7). A host keeps a background task across that
  window; before, a call declined from the lock screen of a backgrounded app was suspended before the app's own
  end handling ran. `nativeCallKitCallDidEnd` is the first step of an end — before a session the plugin owns
  (V3) goes off and before the `ended` event (SnowChat P4 review 3).
