/// @file        errors.dart
/// @description The one error type of the plugin. Native code answers a failed call with one of the
///              CallKitErrorCode names; anything else is mapped to failed.
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18 (design 7th: invalidArgument)
///
/// @functions
///  - CallKitErrorCode.fromWire(code): maps a native error code string, unknown → failed
///  - CallKitException: the error every NativeCallKit method throws; toString holds no call id (I-6)
library;

import 'package:flutter/foundation.dart';

/// Why a call failed. The names are the wire codes native code sends.
enum CallKitErrorCode {
  /// The id is not a lowercase UUID.
  invalidId,

  /// An argument other than the id is missing, of the wrong type or out of
  /// range (label, extra).
  invalidArgument,

  /// Another call is alive (I-2: one call at a time).
  busy,

  /// The id ended less than the tombstone time ago (I-1).
  alreadyEnded,

  /// No record for this id.
  unknownCall,

  /// The system refused the request (CallKit / Telecom error, app not visible).
  platformRefused,

  /// The method does not exist on this platform.
  unsupported,

  /// Anything else.
  failed;

  /// [code] as sent by native code; an unknown code is [failed].
  static CallKitErrorCode fromWire(String code) {
    for (final value in values) {
      if (value.name == code) return value;
    }
    return failed;
  }
}

/// A NativeCallKit method failed.
@immutable
final class CallKitException implements Exception {
  const CallKitException(this.code, [this.message]);

  final CallKitErrorCode code;

  /// A fixed diagnostic text from native code; never holds an id, a name or
  /// a token (I-6).
  final String? message;

  @override
  bool operator ==(Object other) => other is CallKitException && other.code == code && other.message == message;

  @override
  int get hashCode => Object.hash(code, message);

  @override
  String toString() => message == null ? 'CallKitException(${code.name})' : 'CallKitException(${code.name}: $message)';
}
