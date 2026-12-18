/// @file        event_stream_test.dart
/// @description The Dart event stream across listen and cancel (review 2026-12-18): one native listener for
///              every Dart listener, cancelled when the last one cancels so native keeps what this engine has
///              not received, and the current VoIP token for a listener that joins later.
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18
///
/// @functions
///  - main(): the cases
library;

import 'dart:async';

import 'package:flutter_native_callkit/flutter_native_callkit.dart';
import 'package:flutter_test/flutter_test.dart';

class _Wire implements NativeCallKitTransport {
  _Wire(this.wireEvents);

  @override
  final Stream<Object?> wireEvents;

  @override
  Future<Object?> invoke(String method, [Map<String, Object?>? arguments]) async => null;
}

void main() {
  test('the native listener stops with the last Dart listener and starts again with the next', () async {
    var listens = 0, cancels = 0;
    final wire = StreamController<Object?>.broadcast(onListen: () => listens++, onCancel: () => cancels++);
    NativeCallKit.transport = _Wire(wire.stream);
    final a = NativeCallKit.events.listen((_) {});
    final b = NativeCallKit.events.listen((_) {});
    expect(listens, 1);
    await a.cancel();
    expect(cancels, 0);
    await b.cancel();
    expect(cancels, 1, reason: 'native must learn that no Dart listener is left');
    final c = NativeCallKit.events.listen((_) {});
    expect(listens, 2, reason: 'native replays what this engine missed on the new listen');
    await c.cancel();
    await wire.close();
  });

  test('a listener that joins later gets the current VoIP token first', () async {
    final wire = StreamController<Object?>.broadcast();
    NativeCallKit.transport = _Wire(wire.stream);
    final first = <CallEvent>[];
    final a = NativeCallKit.events.listen(first.add);
    wire.add({'kind': 'voipToken', 'token': 'ab12'});
    await pumpEventQueue();
    final second = <CallEvent>[];
    final b = NativeCallKit.events.listen(second.add);
    await pumpEventQueue();
    expect(second.single, isA<VoipToken>().having((e) => e.token, 'token', 'ab12'));
    expect(first, hasLength(1));
    await a.cancel();
    await b.cancel();
    await wire.close();
  });
}
