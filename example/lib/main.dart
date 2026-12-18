/// @file        main.dart
/// @description Example and device-test runner for flutter_native_callkit: report an incoming call,
///              start an outgoing one, answer, mute, speaker, tones, end with a cause, acknowledge, and a
///              live list of calls() and of every event. Test ids are random UUIDs made here.
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18 (events also to the debug log for device tests)
///
/// @functions
///  - main(): runs the example
///  - _HomeState: buttons for each API call, the calls() list and the event log
///  - _uuid(): a random lowercase UUID v4 for test calls
library;

import 'dart:async';
import 'dart:math';

import 'package:flutter/material.dart';
import 'package:flutter_native_callkit/flutter_native_callkit.dart';

void main() => runApp(const MaterialApp(home: _Home()));

final Random _random = Random.secure();

String _uuid() {
  final b = List<int>.generate(16, (_) => _random.nextInt(256));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  final h = b.map((x) => x.toRadixString(16).padLeft(2, '0')).join();
  return '${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}';
}

class _Home extends StatefulWidget {
  const _Home();

  @override
  State<_Home> createState() => _HomeState();
}

class _HomeState extends State<_Home> {
  final List<String> _log = [];
  List<CallSnapshot> _calls = const [];
  StreamSubscription<CallEvent>? _sub;
  String? _current;
  bool _muted = false;
  AudioRoute? _route;

  @override
  void initState() {
    super.initState();
    _sub = NativeCallKit.events.listen(_onEvent);
    unawaited(_refresh());
  }

  @override
  void dispose() {
    unawaited(_sub?.cancel());
    super.dispose();
  }

  void _onEvent(CallEvent e) {
    if (e is MuteChanged) _muted = e.muted;
    if (e is AudioRouteChanged) _route = e.route;
    if (e is CallEnded) unawaited(NativeCallKit.acknowledge(e.id, AckKind.ended));
    if (e is CallAnswered) unawaited(NativeCallKit.acknowledge(e.id, AckKind.answered));
    _add('event $e');
    unawaited(_refresh());
  }

  void _add(String line) {
    final t = DateTime.now().toIso8601String().substring(11, 23);
    // Device tests read the log (no ids: event and snapshot texts carry none, I-6).
    debugPrint('NCKX $line');
    setState(() {
      _log.insert(0, '$t $line');
      if (_log.length > 200) _log.removeLast();
    });
  }

  Future<void> _refresh() async {
    try {
      final calls = await NativeCallKit.calls();
      if (!mounted) return;
      setState(() {
        _calls = calls;
        final live = calls.where((c) => !c.isEnded).toList();
        if (live.isNotEmpty) {
          _current = live.first.id;
          _muted = live.first.muted;
          _route = live.first.route;
        }
      });
    } on CallKitException catch (e) {
      _add('calls failed $e');
    }
  }

  Future<void> _run(String what, Future<void> Function() action) async {
    try {
      await action();
      _add('$what ok');
    } on CallKitException catch (e) {
      _add('$what $e');
    }
    await _refresh();
  }

  @override
  Widget build(BuildContext context) {
    final id = _current;
    final buttons = <(String, Future<void> Function()?)>[
      (
        'Report incoming',
        () async {
          final n = _uuid();
          _current = n;
          await NativeCallKit.reportIncoming(n, extra: const {'source': 'example'});
        },
      ),
      (
        'Start outgoing',
        () async {
          final n = _uuid();
          _current = n;
          await NativeCallKit.startOutgoing(n, label: 'Example peer');
        },
      ),
      ('Connecting', id == null ? null : () => NativeCallKit.reportConnecting(id)),
      ('Connected', id == null ? null : () => NativeCallKit.reportConnected(id)),
      ('Label', id == null ? null : () => NativeCallKit.updateLabel(id, 'Example peer')),
      ('Answer', id == null ? null : () => NativeCallKit.answer(id)),
      (_muted ? 'Unmute' : 'Mute', id == null ? null : () => NativeCallKit.setMuted(id, !_muted)),
      (
        _route == AudioRoute.speaker ? 'Speaker off' : 'Speaker on',
        id == null ? null : () => NativeCallKit.setSpeaker(id, _route != AudioRoute.speaker),
      ),
      ('Ringback', id == null ? null : () => NativeCallKit.playTone(id, CallTone.ringback)),
      ('Busy tone', id == null ? null : () => NativeCallKit.playTone(id, CallTone.busy)),
      ('Stop tone', id == null ? null : () => NativeCallKit.stopTone(id)),
      ('End (app)', id == null ? null : () => NativeCallKit.endCall(id, EndCause.endedByApp)),
      ('End (remote)', id == null ? null : () => NativeCallKit.endCall(id, EndCause.remoteEnded)),
      ('Incoming screen', id == null ? null : () => NativeCallKit.showIncomingScreen(id)),
      ('Full-screen allowed?', () async => _add('fullScreen ${await NativeCallKit.canUseFullScreenIntent()}')),
      ('VoIP token', () async => _add('token ${await NativeCallKit.voipToken() == null ? 'none' : 'set'}')),
    ];
    return Scaffold(
      appBar: AppBar(title: const Text('NativeCallKit example')),
      body: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: const EdgeInsets.all(8),
            child: Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                for (final (label, action) in buttons)
                  FilledButton.tonal(onPressed: action == null ? null : () => _run(label, action), child: Text(label)),
              ],
            ),
          ),
          const Divider(height: 1),
          for (final c in _calls)
            ListTile(
              dense: true,
              title: Text('${c.direction.name} ${c.state.name}${c.cause == null ? '' : ' (${c.cause!.name})'}'),
              subtitle: Text(
                'seq ${c.seq} answered ${c.answered} muted ${c.muted} route ${c.route?.name ?? '-'} '
                'systemUi ${c.systemUi} audio ${c.audioActive} acks ${c.pendingAcks.map((a) => a.name).join(',')}',
              ),
            ),
          const Divider(height: 1),
          Expanded(
            child: ListView(
              padding: const EdgeInsets.all(8),
              children: [for (final l in _log) Text(l, style: const TextStyle(fontFamily: 'monospace', fontSize: 11))],
            ),
          ),
        ],
      ),
    );
  }
}
