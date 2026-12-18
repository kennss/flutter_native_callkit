/// @file        flutter_native_callkit.dart
/// @description Public API of flutter_native_callkit: CallKit + PushKit on iOS, Jetpack core-telecom on
///              Android. Exports only; the code is in src/.
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18
///
/// @functions
///  - (exports) NativeCallKit, CallEvent and its subclasses, CallSnapshot and the enums, CallKitException
library;

export 'src/call_event.dart';
export 'src/errors.dart';
export 'src/models.dart' hide enumFromWire;
export 'src/native_call_kit.dart'
    show
        NativeCallKit,
        NativeCallKitTransport,
        MethodChannelNativeCallKit,
        isCallId,
        maxExtraEntries,
        maxExtraKeyLength,
        maxExtraValueLength,
        maxLabelLength,
        nativeCallKitMethodChannel,
        nativeCallKitEventChannel;
