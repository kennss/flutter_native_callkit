/// @file        main.dart
/// @description Throw-away Android probe for the flutter_native_callkit design
///              tests (S-2..S-13) on Jetpack core-telecom 1.1.0. The native side
///              (ProbeCore.kt) owns Telecom calls, the call service and the
///              CallStyle notifications; this page drives in-app calls and runs a
///              loopback WebRTC call (microphone -> pc1 -> pc2 -> playout) on
///              flutter_webrtc 1.4.1 — the version SnowChat ships — for S-5
///              (audio route, mute and focus under a Telecom call).
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18
///
/// @functions
///  - ProbePage._startLoopback(): two peer connections, microphone track, local ICE
///  - ProbePage._statsOnce(): capture level, received audio and the native audio state
///  - ProbePage._stopLoopback(): SnowChat's teardown order (pc close first, tracks next)
///  - ProbePage._outgoing() / _incoming() / _answer() / _end(): Telecom calls from the app
///  - ProbePage._toggleSpeaker() / _toggleMute(): the flutter_webrtc helpers SnowChat uses
///  - ProbePage._toggleSpeakerTelecom(): the speaker through Telecom (requestEndpointChange)
library;

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';

const _native = MethodChannel('probe/native');
const _events = EventChannel('probe/events');

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const ProbeApp());
  unawaited(_native.invokeMethod('dartReady'));
}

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
  bool _speaker = false;
  bool _muted = false;
  bool _autoLoopback = true;
  bool _connectedSent = false;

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
    final id = e.contains(':') ? e.split(':')[1] : null;
    if (e.startsWith('answered:') || e.startsWith('started:')) {
      _callId = id;
      _connectedSent = false;
      // A new call starts on the earpiece (REQ-AND-38): the toggle starts there too.
      _speaker = false;
      _muted = false;
      final resumed = WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed;
      if (_autoLoopback && resumed) {
        unawaited(_startLoopback());
      } else {
        _log('loopback not started (auto=$_autoLoopback resumed=$resumed)');
      }
    } else if (e.startsWith('ended:') && id == _callId) {
      _callId = null;
      unawaited(_stopLoopback('call ended'));
    }
  }

  Future<void> _startLoopback() async {
    if (_pc1 != null) return;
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
    pc2.onIceConnectionState = (s) {
      _log('pc2 ice ${s.name}');
      final id = _callId;
      if (s == RTCIceConnectionState.RTCIceConnectionStateConnected && id != null && !_connectedSent) {
        _connectedSent = true;
        unawaited(_native.invokeMethod('connected', id));
      }
    };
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
      if (n > 60) {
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

  /// SnowChat's order (call_service.dart _cleanup): pc close first while the
  /// local track is alive, track stop on the next macrotask.
  Future<void> _stopLoopback(String why) async {
    _stats?.cancel();
    final stream = _stream;
    final p1 = _pc1;
    final p2 = _pc2;
    _stream = null;
    _pc1 = null;
    _pc2 = null;
    if (p1 == null && stream == null) return;
    _log('loopback stop ($why)');
    if (stream != null) {
      Future<void>(() {
        for (final t in stream.getTracks()) {
          t.stop();
        }
      });
    }
    if (p1 != null) unawaited(p1.close());
    if (p2 != null) unawaited(p2.close());
    await Future<void>.delayed(const Duration(milliseconds: 800));
    final st = await _native.invokeMethod<String>('state');
    _log('after loopback stop $st');
  }

  Future<void> _register(String path) async {
    final p = await _native.invokeMethod<String>('register', path);
    _log('registered path=$p');
  }

  Future<void> _incoming() async {
    final id = await _native.invokeMethod<String>('incoming', <String, String>{});
    _log('in-app incoming ${id?.substring(0, 8)}');
  }

  Future<void> _outgoing() async {
    final id = await _native.invokeMethod<String>('outgoing', <String, String>{});
    _log('outgoing ${id == null || id.isEmpty ? 'busy' : id.substring(0, 8)}');
  }

  Future<void> _answer() async {
    final id = await _native.invokeMethod<String>('current');
    if (id != null) await _native.invokeMethod('answer', id);
  }

  Future<void> _end() async {
    final id = _callId ?? await _native.invokeMethod<String>('current');
    if (id == null) return;
    await _stopLoopback('hang up');
    await _native.invokeMethod('end', id);
  }

  Future<void> _toggleSpeaker() async {
    _speaker = !_speaker;
    _log('Helper.setSpeakerphoneOn($_speaker)');
    await Helper.setSpeakerphoneOn(_speaker);
    await Future<void>.delayed(const Duration(milliseconds: 600));
    _log('after speaker ${await _native.invokeMethod<String>('state')}');
  }

  Future<void> _toggleSpeakerTelecom() async {
    final id = _callId ?? await _native.invokeMethod<String>('current');
    if (id == null) return;
    _speaker = !_speaker;
    _log('telecom speaker -> $_speaker');
    await _native.invokeMethod('speaker', {'id': id, 'on': _speaker});
    await Future<void>.delayed(const Duration(milliseconds: 600));
    _log('after telecom speaker ${await _native.invokeMethod<String>('state')}');
  }

  Future<void> _toggleMute() async {
    final s = _stream;
    if (s == null) return;
    _muted = !_muted;
    for (final t in s.getAudioTracks()) {
      t.enabled = !_muted;
    }
    _log('track enabled=${!_muted}');
  }

  Widget _b(String label, VoidCallback onTap) => Padding(
        padding: const EdgeInsets.all(2),
        child: ElevatedButton(
          style: ElevatedButton.styleFrom(padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4)),
          onPressed: onTap,
          child: Text(label, style: const TextStyle(fontSize: 12)),
        ),
      );

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('Telecom probe'), toolbarHeight: 40),
        body: Column(
          children: [
            Wrap(
              children: [
                _b('Reg legacy', () => _register('legacy')),
                _b('Reg transactional', () => _register('transactional')),
                _b('State', () async => _log('STATE ${await _native.invokeMethod<String>('state')}')),
                _b('Incoming', _incoming),
                _b('Outgoing', _outgoing),
                _b('Answer', _answer),
                _b('Hang up', _end),
                _b('Loopback', _startLoopback),
                _b('Speaker', _toggleSpeaker),
                _b('Speaker (Telecom)', _toggleSpeakerTelecom),
                _b('Mute', _toggleMute),
                _b('Meter 6 s', () => _native.invokeMethod('meter', 6)),
                _b(_autoLoopback ? 'Auto loopback: on' : 'Auto loopback: off', () => setState(() => _autoLoopback = !_autoLoopback)),
                _b('Clear', () => setState(_lines.clear)),
              ],
            ),
            const Divider(height: 1),
            Expanded(
              child: ListView.builder(
                itemCount: _lines.length,
                itemBuilder: (_, i) => Text(_lines[i], style: const TextStyle(fontSize: 10, fontFamily: 'monospace')),
              ),
            ),
          ],
        ),
      );
}
