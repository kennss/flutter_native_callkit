/// @file        main.dart
/// @description Throw-away device probe for flutter_native_callkit design tests
///              S-6 and S-9c. A loopback WebRTC call (two peer connections in
///              this process, microphone -> pc1 -> pc2 -> playout) on
///              flutter_webrtc 1.4.1 — the version SnowChat ships — runs under
///              a CallKit call with RTCAudioSession.useManualAudio. Buttons pick
///              the call direction, the teardown order and the simulated
///              missing-didActivate mode; the native side logs every
///              AVAudioSession.setActive with its caller.
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18
///
/// @functions
///  - ProbePage._startLoopback(): two peer connections, microphone track, local ICE
///  - ProbePage._statsOnce(): capture level (pc1 media-source) and received audio (pc2 inbound-rtp)
///  - ProbePage._hangupA/B/C(): the three teardown orders under test
///  - ProbePage._toggleSpeakerNative(): speaker via AVAudioSession.overrideOutputAudioPort
library;

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';

const _native = MethodChannel('probe/native');
const _events = EventChannel('probe/events');

void main() => runApp(const ProbeApp());

class ProbeApp extends StatelessWidget {
  const ProbeApp({super.key});

  @override
  Widget build(BuildContext context) =>
      const MaterialApp(debugShowCheckedModeBanner: false, home: ProbePage());
}

class ProbePage extends StatefulWidget {
  const ProbePage({super.key});

  @override
  State<ProbePage> createState() => _ProbePageState();
}

class _ProbePageState extends State<ProbePage> {
  final _lines = <String>[];
  StreamSubscription<dynamic>? _sub;
  String? _callId;
  MediaStream? _stream;
  RTCPeerConnection? _pc1;
  RTCPeerConnection? _pc2;
  Timer? _stats;
  int _skipMode = 0;
  bool _disposeAfterDeactivate = false;
  bool _speaker = false;
  bool _speakerNative = false;

  @override
  void initState() {
    super.initState();
    _sub = _events.receiveBroadcastStream().listen((e) => _onEvent(e as String));
  }

  @override
  void dispose() {
    _sub?.cancel();
    _stats?.cancel();
    super.dispose();
  }

  void _show(String line) {
    if (!mounted) return;
    setState(() {
      _lines.insert(0, line);
      if (_lines.length > 400) _lines.removeLast();
    });
  }

  void _log(String s) {
    final t = DateTime.now().toIso8601String().substring(11, 23);
    _show('$t D $s');
    _native.invokeMethod('log', 'DART $s');
  }

  void _onEvent(String e) {
    if (e.startsWith('log:')) {
      _show(e.substring(4));
      return;
    }
    _log('EVENT $e');
    if (e.startsWith('answered:') || e.startsWith('started:')) {
      _callId = e.split(':')[1];
      unawaited(_startLoopback());
    } else if (e.startsWith('answered:') || e.startsWith('started:')) {
      // CallKit starts every call on the receiver: the toggle starts there too.
      _speakerNative = false;
    }
    if (e.startsWith('ended:')) {
      // Only the call this page runs: another call's end (a second incoming
      // declined) must not touch it.
      if (e.split(':')[1] != _callId) return;
      // Ended from the system UI: media goes after the CallKit end, like order C.
      if (_pc1 != null && !_disposeAfterDeactivate) {
        _log('ended while media alive -> dispose media after deactivation');
        _disposeAfterDeactivate = true;
      }
      _callId = null;
    } else if (e == 'deactivated' && _disposeAfterDeactivate) {
      _disposeAfterDeactivate = false;
      unawaited(_disposeMediaFully('after didDeactivate'));
    }
  }

  Future<void> _startLoopback() async {
    _log('loopback start');
    final stream = await navigator.mediaDevices.getUserMedia({'audio': true, 'video': false});
    _log('getUserMedia done');
    final config = <String, dynamic>{'iceServers': <dynamic>[], 'sdpSemantics': 'unified-plan'};
    final pc1 = await createPeerConnection(config);
    final pc2 = await createPeerConnection(config);
    final q1 = <RTCIceCandidate>[];
    final q2 = <RTCIceCandidate>[];
    var ready = false;
    pc1.onIceCandidate = (c) => ready ? pc2.addCandidate(c) : q1.add(c);
    pc2.onIceCandidate = (c) => ready ? pc1.addCandidate(c) : q2.add(c);
    pc2.onIceConnectionState = (s) => _log('pc2 ice ${s.name}');
    for (final t in stream.getAudioTracks()) {
      await pc1.addTrack(t, stream);
    }
    final offer = await pc1.createOffer({});
    await pc1.setLocalDescription(offer);
    await pc2.setRemoteDescription(offer);
    final answer = await pc2.createAnswer({});
    await pc2.setLocalDescription(answer);
    await pc1.setRemoteDescription(answer);
    ready = true;
    for (final c in q1) {
      await pc2.addCandidate(c);
    }
    for (final c in q2) {
      await pc1.addCandidate(c);
    }
    _stream = stream;
    _pc1 = pc1;
    _pc2 = pc2;
    _log('loopback negotiated');
    _startStats();
  }

  void _startStats() {
    var n = 0;
    _stats?.cancel();
    _stats = Timer.periodic(const Duration(seconds: 1), (_) async {
      n++;
      if (n > 45) {
        _stats?.cancel();
        return;
      }
      await _statsOnce();
    });
  }

  String _num(dynamic v) => v is num ? v.toStringAsFixed(4) : '$v';

  Future<void> _statsOnce() async {
    final p1 = _pc1;
    final p2 = _pc2;
    if (p1 == null || p2 == null) return;
    var src = '?';
    var inb = '?';
    try {
      for (final r in await p1.getStats()) {
        if (r.type == 'media-source' && r.values['kind'] == 'audio') {
          src = 'lvl=${_num(r.values['audioLevel'])} energy=${_num(r.values['totalAudioEnergy'])}';
        }
      }
      for (final r in await p2.getStats()) {
        if (r.type == 'inbound-rtp' && r.values['kind'] == 'audio') {
          inb = 'pkts=${r.values['packetsReceived']} lvl=${_num(r.values['audioLevel'])} energy=${_num(r.values['totalAudioEnergy'])}';
        }
      }
    } catch (e) {
      src = 'stats error $e';
    }
    final st = await _native.invokeMethod<String>('state');
    _log('STATS mic[$src] recv[$inb] $st');
  }

  Future<void> _logState(String tag) async {
    final st = await _native.invokeMethod<String>('state');
    _log('$tag $st');
  }

  Future<void> _endCallKit() async {
    final id = _callId;
    if (id == null) return;
    _callId = null;
    await _native.invokeMethod('endCall', id);
    await Future<void>.delayed(const Duration(milliseconds: 1500));
    await _logState('1.5 s after endCall');
  }

  /// Order A: SnowChat today (call_service.dart _cleanup) — PeerConnection
  /// close dispatched first while the local track is alive, track stop on the
  /// next macrotask, no dispose; then (design 3rd edition) isAudioEnabled off,
  /// then the CallKit end.
  Future<void> _hangupA() async {
    _log('HANGUP A: pc.close first, track stop next macrotask, then enabled=0, then endCall');
    _stats?.cancel();
    final stream = _stream;
    final p1 = _pc1;
    final p2 = _pc2;
    _stream = null;
    _pc1 = null;
    _pc2 = null;
    if (stream != null) {
      Future<void>(() {
        for (final t in stream.getTracks()) {
          t.stop();
        }
      });
    }
    if (p1 != null) unawaited(p1.close());
    if (p2 != null) unawaited(p2.close());
    await Future<void>.delayed(const Duration(milliseconds: 500));
    await _logState('A after media');
    await _native.invokeMethod('setAudioEnabled', false);
    await _endCallKit();
  }

  /// Order B: design 2nd edition — tracks stopped, stream and peer connections
  /// disposed, then isAudioEnabled off, then the CallKit end.
  Future<void> _hangupB() async {
    _log('HANGUP B: track stop + stream dispose + pc close/dispose, then enabled=0, then endCall');
    _stats?.cancel();
    await _disposeMediaFully('B');
    await _native.invokeMethod('setAudioEnabled', false);
    await _endCallKit();
  }

  /// Order C: CallKit end first; media disposed after didDeactivate.
  Future<void> _hangupC() async {
    _log('HANGUP C: endCall first, media disposed after didDeactivate');
    _stats?.cancel();
    _disposeAfterDeactivate = true;
    await _endCallKit();
  }

  Future<void> _disposeMediaFully(String tag) async {
    final stream = _stream;
    final p1 = _pc1;
    final p2 = _pc2;
    _stream = null;
    _pc1 = null;
    _pc2 = null;
    if (stream != null) {
      for (final t in stream.getTracks()) {
        await t.stop();
      }
      await stream.dispose();
    }
    await _logState('$tag after track stop + stream dispose');
    if (p1 != null) {
      await p1.close();
      await p1.dispose();
    }
    if (p2 != null) {
      await p2.close();
      await p2.dispose();
    }
    await _logState('$tag after pc close/dispose');
  }

  Future<void> _incoming() async {
    final id = await _native.invokeMethod<String>('reportIncoming');
    _log('reportIncoming -> ${id == null ? 'FAILED' : 'ok, answer it on the CallKit screen'}');
  }

  Future<void> _outgoing() async {
    final id = await _native.invokeMethod<String>('startOutgoing');
    _log('startOutgoing -> ${id ?? 'FAILED'}');
  }

  Future<void> _connected() async {
    final id = _callId;
    if (id != null) await _native.invokeMethod('reportConnected', id);
  }

  Future<void> _toggleSpeaker() async {
    _speaker = !_speaker;
    _log('Helper.setSpeakerphoneOn($_speaker)');
    await Helper.setSpeakerphoneOn(_speaker);
    await Future<void>.delayed(const Duration(milliseconds: 600));
    await _logState('after speaker $_speaker');
  }

  Future<void> _toggleSpeakerNative() async {
    _speakerNative = !_speakerNative;
    _log('native overrideOutputAudioPort speaker=$_speakerNative');
    await _native.invokeMethod('speakerNative', _speakerNative);
  }

  Future<void> _cycleSkip() async {
    _skipMode = (_skipMode + 1) % 3;
    await _native.invokeMethod('setSkipMode', _skipMode);
    setState(() {});
  }

  Widget _b(String label, Future<void> Function() f) => Padding(
        padding: const EdgeInsets.all(3),
        child: ElevatedButton(
          style: ElevatedButton.styleFrom(padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6)),
          onPressed: () => unawaited(f()),
          child: Text(label, style: const TextStyle(fontSize: 13)),
        ),
      );

  @override
  Widget build(BuildContext context) {
    const skipNames = ['normal', 'hold didActivate (late)', 'never apply didActivate'];
    return Scaffold(
      body: SafeArea(
        child: Column(
          children: [
            Wrap(children: [
              _b('Incoming', _incoming),
              _b('Outgoing', _outgoing),
              _b('Connected', _connected),
              _b('Hang up A', _hangupA),
              _b('Hang up B', _hangupB),
              _b('Hang up C', _hangupC),
              _b('Speaker (native)', _toggleSpeakerNative),
              _b('Speaker (webrtc)', _toggleSpeaker),
              _b('didActivate: ${skipNames[_skipMode]}', _cycleSkip),
              _b('State', () => _logState('STATE')),
              _b('9c same twice', () => _native.invokeMethod<void>('s9cSameTwice')),
              _b('9c ended+re-report', () => _native.invokeMethod<void>('s9cEndedRereport')),
            ]),
            const Divider(height: 1),
            Expanded(
              child: ListView.builder(
                itemCount: _lines.length,
                itemBuilder: (_, i) => Text(_lines[i], style: const TextStyle(fontSize: 10, fontFamily: 'Menlo')),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
