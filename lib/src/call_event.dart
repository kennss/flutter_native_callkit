/// @file        call_event.dart
/// @description Events native code sends to Dart (design §4.3), as a sealed class. Each wire event is a flat map
///              with a "kind" key; unknown kinds and malformed maps decode to null and are dropped.
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18 (design 7th: ActionTimedOut.action is an enum)
///
/// @functions
///  - CallEvent.fromWire(map): decodes one wire event, null when unknown or malformed
///  - CallShown / CallAnswered / CallEnded / MuteChanged / AudioActivated / AudioDeactivated / AudioRouteChanged /
///  -   ActionTimedOut / ProviderReset / VoipToken / EventsDropped: the events; toString holds no id (I-6)
///  - TimedOutAction: the CallKit action that timed out (unknown names → other)
library;

import 'package:flutter/foundation.dart';

import 'models.dart';

/// An event of a call or of the plugin.
@immutable
sealed class CallEvent {
  const CallEvent();

  /// Decodes [map]; null for an unknown kind or a malformed map.
  static CallEvent? fromWire(Object? map) {
    if (map is! Map) return null;
    final kind = map['kind'];
    if (kind is! String) return null;
    switch (kind) {
      case 'providerReset':
        final count = map['count'];
        return count is int ? ProviderReset(count) : null;
      case 'eventsDropped':
        final count = map['count'];
        return count is int ? EventsDropped(count) : null;
      case 'voipToken':
        final token = map['token'];
        return token == null || token is String ? VoipToken(token as String?) : null;
    }
    final id = map['id'];
    if (id is! String) return null;
    if (kind == 'actionTimedOut') {
      final action = map['action'];
      if (action is! String) return null;
      return ActionTimedOut(id, enumFromWire(TimedOutAction.values, action) ?? TimedOutAction.other);
    }
    final seq = map['seq'];
    if (seq is! int) return null;
    switch (kind) {
      case 'shown':
        return CallShown(id, seq);
      case 'answered':
        return CallAnswered(id, seq);
      case 'ended':
        final cause = enumFromWire(EndCause.values, map['cause']);
        if (cause == null) return null;
        final extra = <String, String>{};
        final rawExtra = map['extra'];
        if (rawExtra is Map) {
          rawExtra.forEach((k, v) {
            if (k is String && v is String) extra[k] = v;
          });
        }
        return CallEnded(id, seq, cause: cause, answered: map['answered'] == true, extra: Map.unmodifiable(extra));
      case 'muteChanged':
        final muted = map['muted'];
        return muted is bool ? MuteChanged(id, seq, muted: muted) : null;
      case 'audioActivated':
        return AudioActivated(id, seq);
      case 'audioDeactivated':
        return AudioDeactivated(id, seq);
      case 'routeChanged':
        final route = enumFromWire(AudioRoute.values, map['route']);
        return route == null ? null : AudioRouteChanged(id, seq, route: route);
    }
    return null;
  }
}

/// An event about one call. [seq] is the record's seq after the change.
sealed class CallRecordEvent extends CallEvent {
  const CallRecordEvent(this.id, this.seq);

  final String id;
  final int seq;

  @override
  bool operator ==(Object other) =>
      other.runtimeType == runtimeType && other is CallRecordEvent && other.id == id && other.seq == seq;

  @override
  int get hashCode => Object.hash(runtimeType, id, seq);

  @override
  String toString() => '$runtimeType(seq $seq)';
}

/// The system call UI is up. Not sent for a BFU report, a busy refusal or a
/// report that fails (design §4.3).
final class CallShown extends CallRecordEvent {
  const CallShown(super.id, super.seq);
}

/// The user or the system (Bluetooth, watch, car) answered. Acknowledge with
/// [AckKind.answered].
final class CallAnswered extends CallRecordEvent {
  const CallAnswered(super.id, super.seq);
}

/// The call ended. Acknowledge with [AckKind.ended].
final class CallEnded extends CallRecordEvent {
  const CallEnded(super.id, super.seq, {required this.cause, required this.answered, required this.extra});

  final EndCause cause;
  final bool answered;
  final Map<String, String> extra;

  @override
  bool operator ==(Object other) =>
      super == other &&
      other is CallEnded &&
      other.cause == cause &&
      other.answered == answered &&
      mapEquals(other.extra, extra);

  @override
  int get hashCode => Object.hash(super.hashCode, cause, answered);

  @override
  String toString() => 'CallEnded(${cause.name}, answered $answered, seq $seq)';
}

/// The call's mute changed — from the system UI or as the result of
/// setMuted (I-13). Also sent once for a setMuted that changed nothing.
final class MuteChanged extends CallRecordEvent {
  const MuteChanged(super.id, super.seq, {required this.muted});

  final bool muted;

  @override
  bool operator ==(Object other) => super == other && other is MuteChanged && other.muted == muted;

  @override
  int get hashCode => Object.hash(super.hashCode, muted);

  @override
  String toString() => 'MuteChanged($muted, seq $seq)';
}

/// iOS: CallKit activated the audio session for this call.
final class AudioActivated extends CallRecordEvent {
  const AudioActivated(super.id, super.seq);
}

/// iOS: CallKit deactivated the audio session.
final class AudioDeactivated extends CallRecordEvent {
  const AudioDeactivated(super.id, super.seq);
}

/// The output route changed. Also sent once for a setSpeaker that changed
/// nothing (design §5).
final class AudioRouteChanged extends CallRecordEvent {
  const AudioRouteChanged(super.id, super.seq, {required this.route});

  final AudioRoute route;

  @override
  bool operator ==(Object other) => super == other && other is AudioRouteChanged && other.route == route;

  @override
  int get hashCode => Object.hash(super.hashCode, route);

  @override
  String toString() => 'AudioRouteChanged(${route.name}, seq $seq)';
}

/// The CallKit action that timed out (design §4.3).
enum TimedOutAction {
  answer,
  end,
  start,
  mute,

  /// Any other action, or a name this version does not know.
  other,
}

/// iOS: CallKit timed out performing an action of this call.
final class ActionTimedOut extends CallEvent {
  const ActionTimedOut(this.id, this.action);

  final String id;

  final TimedOutAction action;

  @override
  bool operator ==(Object other) => other is ActionTimedOut && other.id == id && other.action == action;

  @override
  int get hashCode => Object.hash(id, action);

  @override
  String toString() => 'ActionTimedOut(${action.name})';
}

/// iOS: the call provider reset; every record became a tombstone with
/// [EndCause.reset].
final class ProviderReset extends CallEvent {
  const ProviderReset(this.count);

  final int count;

  @override
  bool operator ==(Object other) => other is ProviderReset && other.count == count;

  @override
  int get hashCode => count.hashCode;

  @override
  String toString() => 'ProviderReset($count)';
}

/// iOS: the VoIP push token, or null when it was invalidated. A new listener
/// gets the current value first.
final class VoipToken extends CallEvent {
  const VoipToken(this.token);

  final String? token;

  @override
  bool operator ==(Object other) => other is VoipToken && other.token == token;

  @override
  int get hashCode => token.hashCode;

  /// No token (I-6).
  @override
  String toString() => 'VoipToken(${token == null ? 'none' : 'set'})';
}

/// The event queue overflowed; read calls() again.
final class EventsDropped extends CallEvent {
  const EventsDropped(this.count);

  final int count;

  @override
  bool operator ==(Object other) => other is EventsDropped && other.count == count;

  @override
  int get hashCode => count.hashCode;

  @override
  String toString() => 'EventsDropped($count)';
}
