/// @file        native_call_kit_test.dart
/// @description Dart side of the plugin: argument checks before the channel, the method names and
///              arguments sent, error mapping, wire decoding of snapshots and events (malformed input
///              dropped), and that no toString carries an id or extra value (I-6).
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18 (design 7th: generated ids, invalidArgument, TimedOutAction)
///
/// @functions
///  - _Transport: records invocations, answers from a queue, feeds wire events
///  - main(): the cases
library;

import 'dart:async';
import 'dart:math';

import 'package:flutter/services.dart';
import 'package:flutter_native_callkit/flutter_native_callkit.dart';
import 'package:flutter_test/flutter_test.dart';

class _Transport implements NativeCallKitTransport {
  final calls = <(String, Map<String, Object?>?)>[];
  Object? Function(String method, Map<String, Object?>? args) answer = (_, _) => null;
  final wire = StreamController<Object?>.broadcast();

  @override
  Future<Object?> invoke(String method, [Map<String, Object?>? arguments]) async {
    calls.add((method, arguments));
    return answer(method, arguments);
  }

  @override
  Stream<Object?> get wireEvents => wire.stream;
}

/// A fresh lowercase UUID v4 per run (CONVENTIONS.md §9: ids are generated in the test).
String _newId() {
  final r = Random.secure();
  final b = List<int>.generate(16, (_) => r.nextInt(256));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  final h = b.map((x) => x.toRadixString(16).padLeft(2, '0')).join();
  return '${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}';
}

final _id = _newId();

Map<String, Object?> _snap({String state = 'active', int seq = 3}) => {
  'id': _id,
  'direction': 'incoming',
  'state': state,
  'systemUi': true,
  'answered': true,
  'muted': true,
  'audioActive': true,
  'route': 'speaker',
  'seq': seq,
  'cause': state == 'ended' ? 'remoteEnded' : null,
  'extra': {'pushNonce': 'n1'},
  'pendingAcks': ['ended'],
};

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  late _Transport t;
  setUp(() {
    t = _Transport();
    NativeCallKit.transport = t;
  });

  group('ids and limits', () {
    test('only a lowercase UUID is a call id', () {
      expect(isCallId(_id), isTrue);
      expect(isCallId(_id.toUpperCase()), isFalse);
      expect(isCallId('not-a-uuid'), isFalse);
      expect(isCallId('${_id}0'), isFalse);
      expect(isCallId(''), isFalse);
    });

    test('a bad id fails before the channel', () async {
      await expectLater(
        NativeCallKit.reportIncoming('ABC'),
        throwsA(isA<CallKitException>().having((e) => e.code, 'code', CallKitErrorCode.invalidId)),
      );
      await expectLater(NativeCallKit.setMuted(_id.toUpperCase(), true), throwsA(isA<CallKitException>()));
      await expectLater(NativeCallKit.endCall('x', EndCause.endedByApp), throwsA(isA<CallKitException>()));
      expect(t.calls, isEmpty);
    });

    test('extra and label limits', () async {
      final many = {for (var i = 0; i < maxExtraEntries + 1; i++) 'k$i': 'v'};
      await expectLater(NativeCallKit.reportIncoming(_id, extra: many), throwsA(isA<CallKitException>()));
      await expectLater(NativeCallKit.reportIncoming(_id, extra: {'': 'v'}), throwsA(isA<CallKitException>()));
      await expectLater(
        NativeCallKit.reportIncoming(_id, extra: {'k': 'v' * (maxExtraValueLength + 1)}),
        throwsA(isA<CallKitException>()),
      );
      await expectLater(
        NativeCallKit.updateLabel(_id, 'x' * (maxLabelLength + 1)),
        throwsA(isA<CallKitException>().having((e) => e.code, 'code', CallKitErrorCode.invalidArgument)),
      );
      expect(t.calls, isEmpty);
      await NativeCallKit.reportIncoming(_id, extra: {'pushNonce': 'n'});
      expect(t.calls.single.$1, 'reportIncoming');
      expect(t.calls.single.$2, {
        'id': _id,
        'extra': {'pushNonce': 'n'},
      });
    });
  });

  test('method names and arguments', () async {
    await NativeCallKit.startOutgoing(_id, label: 'L');
    await NativeCallKit.reportConnecting(_id);
    await NativeCallKit.reportConnected(_id);
    await NativeCallKit.updateLabel(_id, 'L');
    await NativeCallKit.answer(_id);
    await NativeCallKit.setMuted(_id, true);
    await NativeCallKit.setSpeaker(_id, false);
    await NativeCallKit.endCall(_id, EndCause.remoteEnded);
    await NativeCallKit.acknowledge(_id, AckKind.ended);
    await NativeCallKit.showIncomingScreen(_id);
    await NativeCallKit.playTone(_id, CallTone.busy);
    await NativeCallKit.stopTone(_id);
    await NativeCallKit.openFullScreenIntentSettings();
    expect(t.calls.map((c) => c.$1).toList(), [
      'startOutgoing',
      'reportConnecting',
      'reportConnected',
      'updateLabel',
      'answer',
      'setMuted',
      'setSpeaker',
      'endCall',
      'acknowledge',
      'showIncomingScreen',
      'playTone',
      'stopTone',
      'openFullScreenIntentSettings',
    ]);
    expect(t.calls.map((c) => c.$2).toList(), [
      {'id': _id, 'label': 'L'},
      {'id': _id},
      {'id': _id},
      {'id': _id, 'label': 'L'},
      {'id': _id},
      {'id': _id, 'muted': true},
      {'id': _id, 'on': false},
      {'id': _id, 'cause': 'remoteEnded'},
      {'id': _id, 'kind': 'ended'},
      {'id': _id},
      {'id': _id, 'tone': 'busy'},
      {'id': _id},
      null,
    ]);
  });

  test('results are decoded', () async {
    t.answer = (m, _) => switch (m) {
      'voipToken' => 'abcd',
      'canUseFullScreenIntent' => true,
      'calls' => [
        _snap(),
        {'id': 3},
        _snap(state: 'ended', seq: 9),
      ],
      _ => null,
    };
    expect(await NativeCallKit.voipToken(), 'abcd');
    expect(await NativeCallKit.canUseFullScreenIntent(), isTrue);
    final calls = await NativeCallKit.calls();
    expect(calls, hasLength(2));
    final live = calls.first;
    expect(live.id, _id);
    expect(live.direction, CallDirection.incoming);
    expect(live.state, CallState.active);
    expect(live.muted, isTrue);
    expect(live.route, AudioRoute.speaker);
    expect(live.seq, 3);
    expect(live.extra, {'pushNonce': 'n1'});
    expect(live.pendingAcks, {AckKind.ended});
    expect(calls.last.isEnded, isTrue);
    expect(calls.last.cause, EndCause.remoteEnded);
  });

  test('a snapshot without seq or with an unknown state is dropped', () {
    expect(CallSnapshot.fromWire({..._snap(), 'seq': null}), isNull);
    expect(CallSnapshot.fromWire({..._snap(), 'state': 'held'}), isNull);
    expect(CallSnapshot.fromWire('x'), isNull);
  });

  test('a platform error becomes a CallKitException', () async {
    final channel = MethodChannel('test/methods');
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      throw PlatformException(code: call.method == 'answer' ? 'platformRefused' : 'weird', message: 'fixed text');
    });
    final transport = MethodChannelNativeCallKit(methods: channel);
    await expectLater(
      transport.invoke('answer', {'id': _id}),
      throwsA(
        isA<CallKitException>()
            .having((e) => e.code, 'code', CallKitErrorCode.platformRefused)
            .having((e) => e.message, 'message', 'fixed text'),
      ),
    );
    await expectLater(
      transport.invoke('x'),
      throwsA(isA<CallKitException>().having((e) => e.code, 'code', CallKitErrorCode.failed)),
    );
  });

  test('a missing native side is unsupported', () async {
    final transport = MethodChannelNativeCallKit(methods: const MethodChannel('test/none'));
    await expectLater(
      transport.invoke('calls'),
      throwsA(isA<CallKitException>().having((e) => e.code, 'code', CallKitErrorCode.unsupported)),
    );
  });

  group('events', () {
    test('every kind decodes; malformed and unknown ones are dropped', () async {
      final got = <CallEvent>[];
      final sub = NativeCallKit.events.listen(got.add);
      for (final e in <Object?>[
        {'kind': 'shown', 'id': _id, 'seq': 1},
        {'kind': 'answered', 'id': _id, 'seq': 2},
        {'kind': 'muteChanged', 'id': _id, 'seq': 3, 'muted': true},
        {'kind': 'routeChanged', 'id': _id, 'seq': 4, 'route': 'bluetooth'},
        {'kind': 'audioActivated', 'id': _id, 'seq': 5},
        {'kind': 'audioDeactivated', 'id': _id, 'seq': 6},
        {
          'kind': 'ended',
          'id': _id,
          'seq': 7,
          'cause': 'declinedByUser',
          'answered': false,
          'extra': {'pushNonce': 'n'},
        },
        {'kind': 'actionTimedOut', 'id': _id, 'action': 'answer'},
        {'kind': 'providerReset', 'count': 1},
        {'kind': 'voipToken', 'token': null},
        {'kind': 'voipToken', 'token': 'ab'},
        {'kind': 'eventsDropped', 'count': 4},
        // dropped:
        {'kind': 'shown', 'id': _id},
        {'kind': 'muteChanged', 'id': _id, 'seq': 1},
        {'kind': 'ended', 'id': _id, 'seq': 1, 'cause': 'nope'},
        {'kind': 'routeChanged', 'id': _id, 'seq': 1, 'route': 'car'},
        {'kind': 'mystery'},
        'not a map',
        null,
      ]) {
        t.wire.add(e);
      }
      await pumpEventQueue();
      expect(got, [
        CallShown(_id, 1),
        CallAnswered(_id, 2),
        MuteChanged(_id, 3, muted: true),
        AudioRouteChanged(_id, 4, route: AudioRoute.bluetooth),
        AudioActivated(_id, 5),
        AudioDeactivated(_id, 6),
        CallEnded(_id, 7, cause: EndCause.declinedByUser, answered: false, extra: {'pushNonce': 'n'}),
        ActionTimedOut(_id, TimedOutAction.answer),
        const ProviderReset(1),
        const VoipToken(null),
        const VoipToken('ab'),
        const EventsDropped(4),
      ]);
      await sub.cancel();
    });

    test('one native listener serves every Dart listener', () async {
      var listens = 0;
      final wire = StreamController<Object?>.broadcast(onListen: () => listens++);
      NativeCallKit.transport = _WireOnly(wire.stream);
      final a = <CallEvent>[], b = <CallEvent>[];
      final s1 = NativeCallKit.events.listen(a.add);
      final s2 = NativeCallKit.events.listen(b.add);
      wire.add({'kind': 'shown', 'id': _id, 'seq': 1});
      await pumpEventQueue();
      expect(a, hasLength(1));
      expect(b, hasLength(1));
      expect(listens, 1);
      await s1.cancel();
      await s2.cancel();
    });
  });

  test('an action name this version does not know is other; invalidArgument decodes', () {
    expect(
      CallEvent.fromWire({'kind': 'actionTimedOut', 'id': _id, 'action': 'playDTMF'}),
      ActionTimedOut(_id, TimedOutAction.other),
    );
    expect(CallEvent.fromWire({'kind': 'actionTimedOut', 'id': _id, 'action': 3}), isNull);
    expect(CallKitErrorCode.fromWire('invalidArgument'), CallKitErrorCode.invalidArgument);
  });

  test('no toString carries an id, a token or an extra value (I-6)', () {
    final texts = [
      CallShown(_id, 1),
      CallEnded(_id, 2, cause: EndCause.failed, answered: true, extra: {'pushNonce': 'secretnonce'}),
      MuteChanged(_id, 3, muted: false),
      AudioRouteChanged(_id, 4, route: AudioRoute.wired),
      ActionTimedOut(_id, TimedOutAction.end),
      const VoipToken('deadbeef'),
      CallSnapshot.fromWire(_snap())!,
      const CallKitException(CallKitErrorCode.busy, 'another call is alive'),
    ].map((e) => e.toString());
    for (final s in texts) {
      expect(s, isNot(contains(_id.substring(0, 8))));
      expect(s, isNot(contains('secretnonce')));
      expect(s, isNot(contains('n1')));
      expect(s, isNot(contains('deadbeef')));
    }
  });
}

class _WireOnly implements NativeCallKitTransport {
  _WireOnly(this.wireEvents);

  @override
  final Stream<Object?> wireEvents;

  @override
  Future<Object?> invoke(String method, [Map<String, Object?>? arguments]) async => null;
}
