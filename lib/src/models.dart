/// @file        models.dart
/// @description Call records as seen from Dart (design §4.1, §5): CallSnapshot and its enums, decoded from
///              the maps native code returns from calls().
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18
///
/// @functions
///  - CallSnapshot.fromWire(map): decodes one record; null when a required field is missing or malformed
///  - CallDirection / CallState / EndCause / AckKind / AudioRoute / CallTone: the wire enums (names are the wire strings)
///  - enumFromWire(values, name): the enum value whose name is [name], or null
library;

import 'package:flutter/foundation.dart';

/// Who placed the call.
enum CallDirection { incoming, outgoing }

/// The state of a record. [ended] is a tombstone (design §4.1).
enum CallState { ringing, dialing, connecting, active, ended }

/// Why a call ended (design §4.3).
enum EndCause {
  /// The user declined while it rang.
  declinedByUser,

  /// The user ended it after answering, or while it was dialing.
  endedByUser,

  /// The app ended it (endCall with this cause).
  endedByApp,

  /// The app reported that the remote side ended it.
  remoteEnded,

  /// It rang until the ring time ran out.
  unanswered,

  /// The report or the start failed, or the system ended it with an error.
  failed,

  /// It was answered on another device.
  answeredElsewhere,

  /// The system call provider reset (iOS).
  reset,
}

/// Events the app marks as handled (design §4.2).
enum AckKind { answered, ended }

/// An audio output route (design §6.3, §7.5).
enum AudioRoute { receiver, speaker, bluetooth, wired, other }

/// A tone the plugin plays without touching the audio session (design §6.3, §5).
enum CallTone {
  /// The caller hears it while the other side rings.
  ringback,

  /// The other side is busy; played before the call is ended.
  busy,
}

/// The value of [values] named [name], or null. Internal: not exported.
T? enumFromWire<T extends Enum>(List<T> values, Object? name) {
  if (name is! String) return null;
  for (final value in values) {
    if (value.name == name) return value;
  }
  return null;
}

/// One call record (design §4.1). [extra] holds what the app gave on report;
/// it never holds a name and must not be logged (I-6).
@immutable
final class CallSnapshot {
  const CallSnapshot({
    required this.id,
    required this.direction,
    required this.state,
    required this.systemUi,
    required this.answered,
    required this.muted,
    required this.audioActive,
    required this.route,
    required this.seq,
    required this.cause,
    required this.extra,
    required this.pendingAcks,
  });

  /// The call id (lowercase UUID).
  final String id;
  final CallDirection direction;
  final CallState state;

  /// False only for an iOS call CallKit refused to show (design §5).
  final bool systemUi;

  /// The call was answered. Kept until the record is gone (design §4.1).
  final bool answered;

  /// The call's one mute (I-13).
  final bool muted;

  /// iOS: CallKit activated the audio session for this call.
  final bool audioActive;

  /// The last output route read, or null before the first one.
  final AudioRoute? route;

  /// Rises by one with every change of the record; events carry the same
  /// value (design §5 "read rules").
  final int seq;

  /// Set on a tombstone ([state] == [CallState.ended]).
  final EndCause? cause;

  final Map<String, String> extra;

  /// Events not yet acknowledged.
  final Set<AckKind> pendingAcks;

  bool get isEnded => state == CallState.ended;

  /// Decodes [map] from native code; null when it is malformed.
  static CallSnapshot? fromWire(Object? map) {
    if (map is! Map) return null;
    final id = map['id'];
    final direction = enumFromWire(CallDirection.values, map['direction']);
    final state = enumFromWire(CallState.values, map['state']);
    final seq = map['seq'];
    if (id is! String || direction == null || state == null || seq is! int) return null;
    final extra = <String, String>{};
    final rawExtra = map['extra'];
    if (rawExtra is Map) {
      rawExtra.forEach((k, v) {
        if (k is String && v is String) extra[k] = v;
      });
    }
    final acks = <AckKind>{};
    final rawAcks = map['pendingAcks'];
    if (rawAcks is List) {
      for (final a in rawAcks) {
        final kind = enumFromWire(AckKind.values, a);
        if (kind != null) acks.add(kind);
      }
    }
    return CallSnapshot(
      id: id,
      direction: direction,
      state: state,
      systemUi: map['systemUi'] != false,
      answered: map['answered'] == true,
      muted: map['muted'] == true,
      audioActive: map['audioActive'] == true,
      route: enumFromWire(AudioRoute.values, map['route']),
      seq: seq,
      cause: enumFromWire(EndCause.values, map['cause']),
      extra: Map.unmodifiable(extra),
      pendingAcks: Set.unmodifiable(acks),
    );
  }

  @override
  bool operator ==(Object other) =>
      other is CallSnapshot &&
      other.id == id &&
      other.direction == direction &&
      other.state == state &&
      other.systemUi == systemUi &&
      other.answered == answered &&
      other.muted == muted &&
      other.audioActive == audioActive &&
      other.route == route &&
      other.seq == seq &&
      other.cause == cause &&
      mapEquals(other.extra, extra) &&
      setEquals(other.pendingAcks, pendingAcks);

  @override
  int get hashCode => Object.hash(
    id,
    direction,
    state,
    systemUi,
    answered,
    muted,
    audioActive,
    route,
    seq,
    cause,
    Object.hashAllUnordered(extra.entries.map((e) => Object.hash(e.key, e.value))),
    Object.hashAllUnordered(pendingAcks),
  );

  /// No id, no extra (I-6).
  @override
  String toString() => 'CallSnapshot(${direction.name}, ${state.name}, seq $seq)';
}
