/// @file        native_call_kit.dart
/// @description The Dart API of the plugin (design §5): one static entry point, NativeCallKit, over one method
///              channel and one event channel. Arguments are checked here first (ids are lowercase UUIDs,
///              bounded extra and label) and again by native code.
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-21 (reportConnecting doc: the state changes on Android too). Earlier 2026-12-18
///              (design 7th: label / extra out of range is invalidArgument)
///
/// @functions
///  - NativeCallKit methods: the API of design §5 — each method answers exactly once or throws CallKitException
///  - NativeCallKit.events: a broadcast stream of CallEvent; malformed wire events are dropped
///  - isCallId(id): the lowercase UUID check
///  - MethodChannelNativeCallKit: the channel transport; NativeCallKit.transport can be replaced in tests
library;

import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'call_event.dart';
import 'errors.dart';
import 'models.dart';

/// The method channel name.
const String nativeCallKitMethodChannel = 'flutter_native_callkit/methods';

/// The event channel name.
const String nativeCallKitEventChannel = 'flutter_native_callkit/events';

/// The most entries [NativeCallKit.reportIncoming] takes in extra.
const int maxExtraEntries = 8;

/// The longest extra key, in UTF-16 code units.
const int maxExtraKeyLength = 64;

/// The longest extra value, in UTF-16 code units.
const int maxExtraValueLength = 256;

/// The longest label, in UTF-16 code units.
const int maxLabelLength = 128;

final RegExp _callIdPattern = RegExp(r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$');

/// Whether [id] is a call id: a lowercase UUID (I-1).
bool isCallId(String id) => _callIdPattern.hasMatch(id);

/// The way NativeCallKit reaches native code.
abstract interface class NativeCallKitTransport {
  /// Invokes [method] with [arguments]; throws [CallKitException].
  Future<Object?> invoke(String method, [Map<String, Object?>? arguments]);

  /// The raw wire events.
  Stream<Object?> get wireEvents;
}

/// The channel transport.
final class MethodChannelNativeCallKit implements NativeCallKitTransport {
  MethodChannelNativeCallKit({
    MethodChannel methods = const MethodChannel(nativeCallKitMethodChannel),
    EventChannel events = const EventChannel(nativeCallKitEventChannel),
  }) : _methods = methods,
       _events = events;

  final MethodChannel _methods;
  final EventChannel _events;
  Stream<Object?>? _wire;

  @override
  Future<Object?> invoke(String method, [Map<String, Object?>? arguments]) async {
    try {
      return await _methods.invokeMethod<Object?>(method, arguments);
    } on PlatformException catch (e) {
      throw CallKitException(CallKitErrorCode.fromWire(e.code), e.message);
    } on MissingPluginException {
      throw const CallKitException(CallKitErrorCode.unsupported, 'no native implementation');
    }
  }

  @override
  Stream<Object?> get wireEvents => _wire ??= _events.receiveBroadcastStream();
}

/// The plugin (design §5). All methods are static; ids are lowercase UUIDs.
abstract final class NativeCallKit {
  static NativeCallKitTransport _transport = MethodChannelNativeCallKit();
  static int _listeners = 0;
  static VoipToken? _token;

  /// Replaces the transport (tests).
  @visibleForTesting
  static set transport(NativeCallKitTransport transport) {
    _transport = transport;
    _listeners = 0;
    _token = null;
  }

  /// Every event, decoded; malformed ones are dropped. One native listener is
  /// shared by every Dart listener, and it stops when the last Dart listener
  /// cancels, so native keeps what this engine has not received (design §4.2).
  /// A listener that joins while others listen gets the current VoIP token first,
  /// as native gives it to the first.
  static Stream<CallEvent> get events => Stream<CallEvent>.multi((listener) {
    final token = _token;
    if (_listeners > 0 && token != null) listener.add(token);
    _listeners++;
    final sub = _transport.wireEvents
        .map(CallEvent.fromWire)
        .where((e) => e != null)
        .cast<CallEvent>()
        .listen(
          (event) {
            if (event is VoipToken) _token = event;
            listener.add(event);
          },
          onError: listener.addError,
          onDone: listener.close,
        );
    listener
      ..onPause = sub.pause
      ..onResume = sub.resume
      ..onCancel = () {
        _listeners--;
        // Native gives the token again to the next first listener.
        if (_listeners == 0) _token = null;
        return sub.cancel();
      };
  }, isBroadcast: true);

  /// An incoming call (Android: every path; iOS: paths other than PushKit).
  /// Shown anonymously; a name comes only with [updateLabel] (I-5). A report of
  /// an id the system is still adding gets that first report's result.
  static Future<void> reportIncoming(String id, {Map<String, String> extra = const {}}) async {
    _checkId(id);
    _checkExtra(extra);
    await _transport.invoke('reportIncoming', {'id': id, 'extra': extra});
  }

  /// An outgoing call. Throws [CallKitErrorCode.failed] or [CallKitErrorCode.busy]
  /// when it cannot start; the app then folds the call (D-17). The same id again
  /// only applies a new [label] and gets the first start's result.
  static Future<void> startOutgoing(String id, {String? label}) async {
    _checkId(id);
    if (label != null) _checkLabel(label);
    await _transport.invoke('startOutgoing', {'id': id, 'label': label});
  }

  /// The outgoing call started connecting: its state moves from dialing to
  /// connecting (iOS also tells CallKit; Android has no system step for it).
  static Future<void> reportConnecting(String id) => _call('reportConnecting', id);

  /// The media is connected (iOS connectedAt, Android setActive). An incoming
  /// call must be answered first, else [CallKitErrorCode.failed].
  static Future<void> reportConnected(String id) => _call('reportConnected', id);

  /// The name shown for the call, in memory only (I-5). A new name raises the
  /// record's seq.
  static Future<void> updateLabel(String id, String label) async {
    _checkId(id);
    _checkLabel(label);
    await _transport.invoke('updateLabel', {'id': id, 'label': label});
  }

  /// Answer from the app's own screen. Android: only while the app's host
  /// activity is visible, else [CallKitErrorCode.platformRefused] (design §7.1).
  static Future<void> answer(String id) => _call('answer', id);

  /// Ask for the call's mute. The state changes only with the [MuteChanged]
  /// that follows — sent even when nothing changed (I-13, design §5).
  static Future<void> setMuted(String id, bool muted) async {
    _checkId(id);
    await _transport.invoke('setMuted', {'id': id, 'muted': muted});
  }

  /// Ask for the speaker. The route changes only with the [AudioRouteChanged]
  /// that follows — sent even when nothing changed (design §5).
  static Future<void> setSpeaker(String id, bool on) async {
    _checkId(id);
    await _transport.invoke('setSpeaker', {'id': id, 'on': on});
  }

  /// Ends the call with [cause] (design §4.3). An unknown id is remembered as
  /// recently ended, so a late report of it does not ring (design §4.1).
  static Future<void> endCall(String id, EndCause cause) async {
    _checkId(id);
    await _transport.invoke('endCall', {'id': id, 'cause': cause.name});
  }

  /// Marks an event of the call as handled (design §4.2).
  static Future<void> acknowledge(String id, AckKind kind) async {
    _checkId(id);
    await _transport.invoke('acknowledge', {'id': id, 'kind': kind.name});
  }

  /// The live records and the tombstones; malformed entries are dropped.
  static Future<List<CallSnapshot>> calls() async {
    final raw = await _transport.invoke('calls');
    if (raw is! List) return const [];
    return List.unmodifiable(raw.map(CallSnapshot.fromWire).whereType<CallSnapshot>());
  }

  /// iOS: the current VoIP push token, or null.
  static Future<String?> voipToken() async {
    final raw = await _transport.invoke('voipToken');
    return raw is String ? raw : null;
  }

  /// Android 14+: whether full-screen incoming calls are allowed.
  static Future<bool> canUseFullScreenIntent() async => await _transport.invoke('canUseFullScreenIntent') == true;

  /// Android 14+: opens the system setting for full-screen intents.
  static Future<void> openFullScreenIntentSettings() async {
    await _transport.invoke('openFullScreenIntentSettings');
  }

  /// Android: opens the incoming call screen of a ringing call while the app
  /// is visible (D-11).
  static Future<void> showIncomingScreen(String id) => _call('showIncomingScreen', id);

  /// Plays [tone] for the call without touching the audio session.
  static Future<void> playTone(String id, CallTone tone) async {
    _checkId(id);
    await _transport.invoke('playTone', {'id': id, 'tone': tone.name});
  }

  /// Stops the call's tone; an unknown or ended id is not an error.
  static Future<void> stopTone(String id) => _call('stopTone', id);

  static Future<void> _call(String method, String id) async {
    _checkId(id);
    await _transport.invoke(method, {'id': id});
  }

  static void _checkId(String id) {
    if (!isCallId(id)) throw const CallKitException(CallKitErrorCode.invalidId, 'not a lowercase UUID');
  }

  static void _checkLabel(String label) {
    if (label.length > maxLabelLength) throw const CallKitException(CallKitErrorCode.invalidArgument, 'label too long');
  }

  static void _checkExtra(Map<String, String> extra) {
    if (extra.length > maxExtraEntries) {
      throw const CallKitException(CallKitErrorCode.invalidArgument, 'too many extra entries');
    }
    for (final e in extra.entries) {
      if (e.key.isEmpty || e.key.length > maxExtraKeyLength || e.value.length > maxExtraValueLength) {
        throw const CallKitException(CallKitErrorCode.invalidArgument, 'extra entry out of range');
      }
    }
  }
}
