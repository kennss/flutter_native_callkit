//
// @file        RunnerTests.swift
// @description XCTest for the iOS side of flutter_native_callkit (design §12): CallKit, the audio session,
//              timers and tones are fakes; every case runs on the plugin queue like production. Covers the
//              record rules (I-1, I-2), reports and refusals, ends and their causes, the setActive count
//              (I-8), the audio pairing rule with and without didActivate, mute (I-13), speaker events,
//              the PushKit rules of §6.1, the event hub and acknowledgements.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-19 (SnowChat P4 review 3: the end hook runs before a session the plugin owns goes off and
//              before the ended event; SnowChat P4 device test, background end: EndAcknowledgedHookTests — the host's
//              end-acknowledged hook after the end hook, once per call, on the app's acknowledge or the tombstone's
//              expiry; SnowChat P4 review round 2: a second report of a live incoming id adds the extra it
//              lacks, also a PushKit report under rule 2; P4 review M-2: a push report CallKit refuses for another reason keeps its record;
//              design 8th L-1: audio preference keys; device P2: the second perform of the same mute; design 7th: generated ids, a CallKit that does not answer, Design7Tests;
//              Review7DynamicTests of the dynamic review)
//
// @functions
//  - FakeProvider / FakeController / FakeAudio / ManualScheduler / FakeTones / FakeHost / FakePushDelegate: fakes
//  - Harness: one ProviderController + PushController on a test queue, with the events it posted
//  - RunnerTests: the cases
//  - Design7Tests: the 7th revision's rules (X-02, X-05, X-06, X-07, X-08, label seq, same outgoing id)
//  - Review7DynamicTests: adversarial sequences of the dynamic review (watchdog then late completion, mute
//    crossings, provider reset in flight, a late didDeactivate, push rules 1–3, PushKit completions)
//  - EndAcknowledgedHookTests: nativeCallKitEndAcknowledged (Docs/PROTOCOL.md §7) — order end → ack, exactly
//    once per call, never for an id without an end hook; the end hook before an owned session goes off and before
//    the ended event
//  - HostWithoutAckHook: a host that does not implement the new hook (the default applies)
//

import AVFoundation
import CallKit
import XCTest

@testable import flutter_native_callkit

final class FakeProvider: ProviderPort {
    var reports: [UUID] = []
    var ended: [(UUID, CXCallEndedReason)] = []
    var connecting: [UUID] = []
    var connected: [UUID] = []
    var labels: [String] = []
    /// Answer every report with this error; nil = accepted.
    var reportError: ((UUID) -> Error?) = { _ in nil }
    var hold = false
    var held: [() -> Void] = []

    func reportNewIncomingCall(_ uuid: UUID, label: String, completion: @escaping (Error?) -> Void) {
        reports.append(uuid)
        let error = reportError(uuid)
        if hold { held.append { completion(error) } } else { completion(error) }
    }
    func reportEnded(_ uuid: UUID, reason: CXCallEndedReason) { ended.append((uuid, reason)) }
    func reportStartedConnecting(_ uuid: UUID) { connecting.append(uuid) }
    func reportConnected(_ uuid: UUID) { connected.append(uuid) }
    func reportLabel(_ uuid: UUID, label: String) { labels.append(label) }
}

final class FakeController: ControllerPort {
    var actions: [CXCallAction] = []
    var error: Error?
    /// Called with each action before the completion, like CallKit performing it.
    var perform: ((CXCallAction) -> Void)?
    /// CallKit does not answer: neither perform nor completion until release().
    var hold = false
    var held: [() -> Void] = []

    func request(_ action: CXCallAction, completion: @escaping (Error?) -> Void) {
        actions.append(action)
        let error = self.error
        let run = { [weak self] in
            if error == nil { self?.perform?(action) }
            completion(error)
        }
        if hold { held.append(run) } else { run() }
    }

    /// CallKit answers the held requests now, in order.
    func release() {
        let pending = held
        held = []
        pending.forEach { $0() }
    }
}

final class FakeAudio: AudioSessionPort {
    var session: AVAudioSession { AVAudioSession.sharedInstance() }
    var configured = 0
    var active: [Bool] = []
    var speaker: [Bool] = []
    var route: AudioRoute? = .receiver
    var speakerError: Error?

    func configureForCall() throws { configured += 1 }
    func setActive(_ value: Bool) throws { active.append(value) }
    func overrideSpeaker(_ on: Bool) throws {
        if let speakerError { throw speakerError }
        speaker.append(on)
        route = on ? .speaker : .receiver
    }
    func currentRoute() -> AudioRoute? { route }
}

final class ManualScheduler: SchedulerPort {
    final class Timer: Cancellable {
        let at: TimeInterval
        let block: () -> Void
        var cancelled = false
        init(at: TimeInterval, block: @escaping () -> Void) { self.at = at; self.block = block }
        func cancel() { cancelled = true }
    }
    var now: TimeInterval = 0
    var timers: [Timer] = []

    func after(_ seconds: TimeInterval, _ block: @escaping () -> Void) -> Cancellable {
        let t = Timer(at: now + seconds, block: block)
        timers.append(t)
        return t
    }

    /// Advances time and fires due timers in order.
    func advance(_ seconds: TimeInterval) {
        now += seconds
        while let t = timers.filter({ !$0.cancelled && $0.at <= now }).min(by: { $0.at < $1.at }) {
            t.cancelled = true
            t.block()
        }
    }
}

final class FakeTones: TonePort {
    var played: [CallTone] = []
    var stops = 0
    func play(_ tone: CallTone) { played.append(tone) }
    func stop() { stops += 1 }
}

final class FakeHost: NativeCallKitHostDelegate {
    var steps: [String] = []
    var answered = 0
    var ended = 0
    /// The answer / end / end-acknowledged hooks in order, with their ids
    /// (test ids only — nothing is logged).
    var hooks: [String] = []
    func nativeCallKitAudio(_ step: NativeCallKitAudioStep, callId: String) {
        switch step {
        case .activate: steps.append("activate")
        case .enableWithoutActivation: steps.append("enable")
        case .deactivate: steps.append("deactivate")
        case .disableWithoutDeactivation: steps.append("disable")
        }
    }
    func nativeCallKitDidAnswer(callId: String) {
        answered += 1
        hooks.append("answer " + callId)
    }
    /// Runs inside the end hook (a test reads the plugin's state at that moment).
    var onEnd: (() -> Void)?
    func nativeCallKitCallDidEnd(callId: String) {
        onEnd?()
        ended += 1
        hooks.append("end " + callId)
    }
    func nativeCallKitEndAcknowledged(callId: String) { hooks.append("ack " + callId) }
}

/// A host written before nativeCallKitEndAcknowledged: it builds unchanged
/// (the hook has an empty default implementation).
final class HostWithoutAckHook: NativeCallKitHostDelegate {
    var ended = 0
    func nativeCallKitAudio(_ step: NativeCallKitAudioStep, callId: String) {}
    func nativeCallKitDidAnswer(callId: String) {}
    func nativeCallKitCallDidEnd(callId: String) { ended += 1 }
}

final class FakePushDelegate: NativeCallKitPushDelegate {
    var decision: NativeCallKitPushDecision = .reportAndFail
    func nativeCallKitDecide(_ payload: [AnyHashable: Any]) -> NativeCallKitPushDecision { decision }
}

struct TestError: Error {}

final class Harness {
    let queue = DispatchQueue(label: "test.calls")
    let provider = FakeProvider()
    let calls = FakeController()
    let audio = FakeAudio()
    let scheduler = ManualScheduler()
    let tones = FakeTones()
    let host = FakeHost()
    let pushDelegate = FakePushDelegate()
    let controller: ProviderController
    let push: PushController
    var events: [[String: Any]] = []
    let listener = UUID()

    init() {
        let config = NativeCallKitConfiguration(anonymousLabel: "Test Call", ringSeconds: 35, ringtoneSound: nil,
                                                iconTemplateImage: nil, ringbackSound: nil, busySound: nil,
                                                preferredSampleRate: 48_000, preferredIOBufferDuration: 0.02)
        let hub = EventHub(queue: queue) { block in block() }
        let scheduler = self.scheduler
        controller = ProviderController(queue: queue, config: config, hub: hub, provider: provider,
                                        callController: calls, audio: audio, scheduler: scheduler, tones: tones,
                                        now: { Date(timeIntervalSince1970: scheduler.now) })
        controller.host = host
        push = PushController(queue: queue, controller: controller)
        push.delegate = pushDelegate
        calls.perform = { [unowned self] action in
            switch action {
            case let a as CXAnswerCallAction: _ = self.controller.performAnswer(a.callUUID)
            case let a as CXEndCallAction: _ = self.controller.performEnd(a.callUUID)
            case let a as CXSetMutedCallAction: _ = self.controller.performMute(a.callUUID, muted: a.isMuted)
            case let a as CXStartCallAction: _ = self.controller.performStart(a.callUUID)
            default: break
            }
        }
        queue.sync { hub.attach(listener) { [unowned self] in self.events.append($0 as! [String: Any]) } }
    }

    /// Runs [body] on the queue, then drains what it queued.
    func run(_ body: (ProviderController) -> Void) {
        queue.sync { body(controller) }
        drain()
    }

    func drain() {
        for _ in 0..<4 { queue.sync {} }
    }

    /// Calls a Reply-taking method and returns its outcome.
    func call(_ body: (ProviderController, @escaping Reply) -> Void) -> Result<Any?, CallKitFailure>? {
        var out: Result<Any?, CallKitFailure>?
        run { c in body(c) { out = $0 } }
        return out
    }

    func kinds() -> [String] { events.map { $0["kind"] as! String } }

    func advance(_ s: TimeInterval) {
        queue.sync { scheduler.advance(s) }
        drain()
    }

    func snapshots() -> [[String: Any]] {
        var out: [[String: Any]] = []
        queue.sync { out = controller.calls() }
        return out
    }
}

/// Generated per run (CONVENTIONS.md §9), lowercase like every call id (I-1).
let idA = UUID().uuidString.lowercased()
let idB = UUID().uuidString.lowercased()

func failure(_ r: Result<Any?, CallKitFailure>?) -> String? {
    if case .failure(let f)? = r { return f.code }
    return nil
}

func succeeded(_ r: Result<Any?, CallKitFailure>?) -> Bool {
    if case .success? = r { return true }
    return false
}

final class RunnerTests: XCTestCase {
    // MARK: reports (I-1, I-2)

    func testReportShowsOnceAndSameIdRefreshesNothing() {
        let h = Harness()
        XCTAssertTrue(succeeded(h.call { $0.reportIncoming(id: idA, extra: ["pushNonce": "n"], reply: $1) }))
        XCTAssertTrue(succeeded(h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }))
        XCTAssertEqual(h.provider.reports.count, 1)
        XCTAssertEqual(h.kinds(), ["shown"])
        let snap = h.snapshots().first!
        XCTAssertEqual(snap["state"] as? String, "ringing")
        XCTAssertEqual(snap["extra"] as? [String: String], ["pushNonce": "n"])
        XCTAssertEqual(snap["seq"] as? Int, h.events[0]["seq"] as? Int)
    }

    /// SnowChat P4 review round 2: a second report of a live incoming id adds
    /// the extra entries the record lacks; entries it has keep their values.
    func testASecondReportOfALiveIncomingIdAddsTheExtraItLacks() {
        let h = Harness()
        XCTAssertTrue(succeeded(h.call { $0.reportIncoming(id: idA, extra: ["k": "app"], reply: $1) }))
        let seq = h.snapshots().first!["seq"] as? Int
        XCTAssertTrue(succeeded(h.call { $0.reportIncoming(id: idA, extra: ["k": "push", "pushNonce": "n"], reply: $1) }))
        var snap = h.snapshots().first!
        XCTAssertEqual(snap["extra"] as? [String: String], ["k": "app", "pushNonce": "n"])
        XCTAssertEqual(snap["seq"] as? Int, seq.map { $0 + 1 })
        XCTAssertEqual(h.provider.reports.count, 1)
        // Past the limit of 8 entries: nothing is added.
        var many: [String: String] = [:]
        for i in 1...8 { many["x\(i)"] = "v" }
        _ = h.call { $0.reportIncoming(id: idA, extra: many, reply: $1) }
        snap = h.snapshots().first!
        XCTAssertEqual((snap["extra"] as? [String: String])?.count, 2)
    }

    func testAnotherIdWhileLiveIsBusyBeforeAnyReport() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        XCTAssertEqual(failure(h.call { $0.reportIncoming(id: idB, extra: [:], reply: $1) }), "busy")
        XCTAssertEqual(failure(h.call { $0.startOutgoing(id: idB, label: nil, reply: $1) }), "busy")
        XCTAssertEqual(h.provider.reports.count, 1)
        XCTAssertTrue(h.calls.actions.isEmpty)
    }

    func testAnEndedIdDoesNotRingAgainFor35Seconds() {
        let h = Harness()
        // An end before the report (late invite).
        XCTAssertTrue(succeeded(h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }))
        XCTAssertEqual(failure(h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }), "alreadyEnded")
        h.advance(36)
        XCTAssertTrue(succeeded(h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }))
    }

    func testARefusedReportKeepsARecordWithoutSystemUi() {
        let h = Harness()
        h.provider.reportError = { _ in TestError() }
        XCTAssertEqual(failure(h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }), "platformRefused")
        XCTAssertTrue(h.events.isEmpty, "no shown for a refused report")
        XCTAssertEqual(h.snapshots().first?["systemUi"] as? Bool, false)
        // Answer opens the session itself (no CallKit call: I-8 does not apply).
        XCTAssertTrue(succeeded(h.call { $0.answer(id: idA, reply: $1) }))
        XCTAssertTrue(h.calls.actions.isEmpty)
        XCTAssertEqual(h.audio.active, [true])
        XCTAssertEqual(h.host.steps, ["activate"])
        XCTAssertEqual(h.kinds(), ["answered", "audioActivated"])
        // Mute is the record's.
        _ = h.call { $0.setMuted(id: idA, muted: true, reply: $1) }
        XCTAssertEqual(h.events.last?["muted"] as? Bool, true)
        _ = h.call { $0.endCall(id: idA, cause: .endedByApp, reply: $1) }
        XCTAssertEqual(h.host.steps, ["activate", "deactivate"])
        XCTAssertEqual(h.audio.active, [true, false])
        XCTAssertEqual(h.events.last?["cause"] as? String, "endedByApp")
    }

    func testAReportThatEndsWhileRunningIsEndedInCallKit() {
        let h = Harness()
        h.provider.hold = true
        var out: Result<Any?, CallKitFailure>?
        h.run { c in c.reportIncoming(id: idA, extra: [:]) { out = $0 } }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        h.queue.sync { h.provider.held.forEach { $0() } }
        h.drain()
        XCTAssertEqual(failure(out), "alreadyEnded")
        XCTAssertEqual(h.provider.ended.count, 2, "reported ended again after the report completed")
        XCTAssertFalse(h.kinds().contains("shown"))
    }

    // MARK: answer, ends, causes (I-10)

    func testCallKitAnswerAndAudioPairing() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        XCTAssertTrue(succeeded(h.call { $0.answer(id: idA, reply: $1) }))
        XCTAssertTrue(h.calls.actions.first is CXAnswerCallAction)
        XCTAssertEqual(h.audio.configured, 1)
        XCTAssertTrue(h.audio.active.isEmpty, "no setActive under CallKit (I-8)")
        XCTAssertEqual(h.host.answered, 1)
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        h.advance(3)
        XCTAssertEqual(h.host.steps, ["activate"], "no fallback after didActivate")
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.host.steps, ["activate", "deactivate"])
        XCTAssertEqual(h.kinds(), ["shown", "answered", "audioActivated", "routeChanged", "audioDeactivated"])
        XCTAssertEqual(h.events[3]["route"] as? String, "receiver")
        XCTAssertTrue(h.audio.active.isEmpty)
    }

    func testMissingDidActivateFallsBackAndALateOneIsPaired() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.advance(2)
        XCTAssertEqual(h.host.steps, ["enable"])
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.host.steps, ["enable", "activate"])
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.host.steps, ["enable", "activate", "deactivate"])
    }

    func testNoDidActivateAtAllDisablesWithoutDeactivation() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.advance(2)
        _ = h.call { $0.endCall(id: idA, cause: .endedByApp, reply: $1) }
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.host.steps, ["enable", "disable"])
        XCTAssertTrue(h.audio.active.isEmpty)
    }

    func testEndCauses() {
        // Declined while ringing.
        var h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.run { _ = $0.performEnd(UUID(uuidString: idA)!) }
        XCTAssertEqual(h.events.last?["cause"] as? String, "declinedByUser")
        XCTAssertEqual(h.events.last?["answered"] as? Bool, false)
        // Ended by the user after the answer; answered stays true.
        h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.run { _ = $0.performEnd(UUID(uuidString: idA)!) }
        XCTAssertEqual(h.events.last?["cause"] as? String, "endedByUser")
        XCTAssertEqual(h.events.last?["answered"] as? Bool, true)
        // Ended by the app through CXEndCallAction: not a user action.
        h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .endedByApp, reply: $1) }
        XCTAssertTrue(h.calls.actions.last is CXEndCallAction)
        XCTAssertEqual(h.events.last?["cause"] as? String, "endedByApp")
        // Remote end reported with a reason; one end event only.
        h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        XCTAssertEqual(h.provider.ended.map(\.1), [.remoteEnded])
        XCTAssertEqual(h.kinds().filter { $0 == "ended" }.count, 1)
        XCTAssertEqual(h.host.ended, 1)
    }

    func testRingTimeIsFixedAtTheReport() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.advance(20)
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.advance(15)
        XCTAssertEqual(h.provider.ended.map(\.1), [.unanswered])
        XCTAssertEqual(h.events.last?["cause"] as? String, "unanswered")
    }

    func testAnAnsweredCallDoesNotTimeOut() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.advance(60)
        XCTAssertTrue(h.provider.ended.isEmpty)
    }

    func testProviderResetEndsEveryCall() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.run { $0.didReset() }
        XCTAssertEqual(h.kinds(), ["shown", "ended", "providerReset"])
        XCTAssertEqual(h.events[1]["cause"] as? String, "reset")
    }

    // MARK: outgoing (D-17)

    func testOutgoingStartAndRefusal() {
        var h = Harness()
        XCTAssertTrue(succeeded(h.call { $0.startOutgoing(id: idA, label: "Peer", reply: $1) }))
        XCTAssertTrue(h.calls.actions.first is CXStartCallAction)
        XCTAssertEqual(h.provider.labels, ["Peer"])
        _ = h.call { $0.reportConnecting(id: idA, reply: $1) }
        _ = h.call { $0.reportConnected(id: idA, reply: $1) }
        XCTAssertEqual(h.provider.connecting.count, 1)
        XCTAssertEqual(h.provider.connected.count, 1)
        XCTAssertEqual(h.snapshots().first?["state"] as? String, "active")
        XCTAssertEqual(h.snapshots().first?["answered"] as? Bool, false)

        h = Harness()
        h.calls.error = TestError()
        XCTAssertEqual(failure(h.call { $0.startOutgoing(id: idA, label: nil, reply: $1) }), "failed")
        XCTAssertTrue(h.snapshots().isEmpty, "no record after a refused start")
    }

    // MARK: mute (I-13) and speaker

    func testMuteFollowsTheActionAndAnUnchangedOneStillSendsAnEvent() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.events.removeAll()
        _ = h.call { $0.setMuted(id: idA, muted: false, reply: $1) }
        XCTAssertEqual(h.kinds(), ["muteChanged"])
        XCTAssertFalse(h.calls.actions.contains { $0 is CXSetMutedCallAction })
        _ = h.call { $0.setMuted(id: idA, muted: true, reply: $1) }
        XCTAssertTrue(h.calls.actions.last is CXSetMutedCallAction)
        XCTAssertEqual(h.events.last?["muted"] as? Bool, true)
        // The lock screen's mute.
        h.run { _ = $0.performMute(UUID(uuidString: idA)!, muted: false) }
        XCTAssertEqual(h.events.last?["muted"] as? Bool, false)
        let seqs = h.events.map { $0["seq"] as! Int }
        XCTAssertEqual(seqs, seqs.sorted())
        XCTAssertEqual(Set(seqs).count, seqs.count)
        h.calls.error = TestError()
        XCTAssertEqual(failure(h.call { $0.setMuted(id: idA, muted: true, reply: $1) }), "platformRefused")
    }

    // MARK: configuration (design 8th L-1)

    func testAudioPreferencesComeFromInfoPlistInsideTheirRange() {
        XCTAssertEqual(NativeCallKitConfiguration.bounded(0.005, default: 0.02, 0.002...0.1), 0.005)
        XCTAssertEqual(NativeCallKitConfiguration.bounded(nil, default: 0.02, 0.002...0.1), 0.02)
        XCTAssertEqual(NativeCallKitConfiguration.bounded(5, default: 0.02, 0.002...0.1), 0.02, "out of range")
        XCTAssertEqual(NativeCallKitConfiguration.bounded("x", default: 48_000, 8_000...48_000), 48_000, "not a number")
        XCTAssertEqual(NativeCallKitConfiguration.bounded(NSNumber(value: 44_100), default: 48_000, 8_000...48_000), 44_100)
    }

    func testTheSystemsSecondPerformOfTheSameMuteSendsNoEvent() {
        // Device P2 (2026-12-19): callservicesd commits an app-requested mute a
        // second time; the app got two MuteChanged for one tap.
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.events.removeAll()
        _ = h.call { $0.setMuted(id: idA, muted: true, reply: $1) }
        var fulfilled = false
        h.run { fulfilled = $0.performMute(UUID(uuidString: idA)!, muted: true) }
        XCTAssertTrue(fulfilled, "the echo is fulfilled, not failed")
        XCTAssertEqual(h.kinds(), ["muteChanged"])
        XCTAssertEqual(h.events.last?["muted"] as? Bool, true)
    }

    func testSpeakerSendsTheRouteEvenWhenUnchanged() {
        let h = Harness()
        _ = h.call { $0.startOutgoing(id: idA, label: nil, reply: $1) }
        h.events.removeAll()
        _ = h.call { $0.setSpeaker(id: idA, on: true, reply: $1) }
        _ = h.call { $0.setSpeaker(id: idA, on: true, reply: $1) }
        XCTAssertEqual(h.events.map { $0["route"] as? String }, ["speaker", "speaker"])
        XCTAssertTrue(h.audio.active.isEmpty)
        h.audio.speakerError = TestError()
        XCTAssertEqual(failure(h.call { $0.setSpeaker(id: idA, on: false, reply: $1) }), "platformRefused")
    }

    // MARK: tones

    func testATonePlaysOnlyOnceTheSessionIsActive() {
        let h = Harness()
        _ = h.call { $0.startOutgoing(id: idA, label: nil, reply: $1) }
        _ = h.call { $0.playTone(id: idA, tone: .ringback, reply: $1) }
        XCTAssertTrue(h.tones.played.isEmpty)
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.tones.played, [.ringback])
        _ = h.call { $0.endCall(id: idA, cause: .endedByApp, reply: $1) }
        XCTAssertEqual(h.tones.stops, 1)
    }

    // MARK: acknowledgements and the hub (design §4.2)

    func testAcknowledgeRemovesTheTombstoneAndTheHubReplaysToANewEngine() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        var late: [[String: Any]] = []
        let key = UUID()
        h.queue.sync { h.controller.hub.attach(key) { late.append($0 as! [String: Any]) } }
        XCTAssertEqual(late.map { $0["kind"] as! String }, ["shown", "ended"])
        h.queue.sync { h.controller.hub.detach(key) }
        h.queue.sync { h.controller.hub.attach(key) { late.append($0 as! [String: Any]) } }
        XCTAssertEqual(late.count, 2, "no replay of what the engine already received")
        _ = h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }
        XCTAssertTrue(h.snapshots().isEmpty)
        XCTAssertEqual(failure(h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }), "alreadyEnded",
                       "the recently-ended entry outlives the tombstone")
        h.advance(36)
        var queued = -1
        h.queue.sync { queued = h.controller.hub.queuedCount }
        XCTAssertEqual(queued, 0, "events of a forgotten call leave the queue (I-7)")
    }

    func testHubOverflowTellsOnlyListenersThatMissedEvents() {
        let h = Harness()
        var late: [[String: Any]] = []
        h.queue.sync {
            for i in 0..<(EventHub.capacity + 3) {
                h.controller.hub.post(["kind": "providerReset", "count": i], id: nil, now: Date())
            }
            h.controller.hub.attach(UUID()) { late.append($0 as! [String: Any]) }
        }
        XCTAssertEqual(h.events.filter { $0["kind"] as? String == "eventsDropped" }.count, 0,
                       "an attached listener received every event")
        XCTAssertEqual(late.first?["kind"] as? String, "eventsDropped")
        XCTAssertEqual(late.first?["count"] as? Int, 3)
        XCTAssertEqual(late.count, EventHub.capacity + 1)
    }

    func testAFullyAcknowledgedCallIsNotReplayedToANewListener() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }
        var late: [[String: Any]] = []
        h.queue.sync { h.controller.hub.attach(UUID()) { late.append($0 as! [String: Any]) } }
        XCTAssertTrue(late.isEmpty, "replayed: \(late.map { $0["kind"] as? String ?? "" })")
        XCTAssertEqual(failure(h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }), "alreadyEnded")
    }

    func testTheVoipTokenGoesToANewListenerFirst() {
        let h = Harness()
        h.queue.sync { h.controller.hub.setVoipToken("ab12") }
        var got: [[String: Any]] = []
        h.queue.sync { h.controller.hub.attach(UUID()) { got.append($0 as! [String: Any]) } }
        XCTAssertEqual(got.first?["token"] as? String, "ab12")
    }

    // MARK: PushKit rules (design §6.1, I-9)

    private func push(_ h: Harness, mustReport: Bool = true) -> Int {
        var completions = 0
        h.run { _ in h.push.handle(payload: [:], mustReport: mustReport) { completions += 1 } }
        return completions
    }

    func testPushForANewCallReportsIt() {
        let h = Harness()
        h.pushDelegate.decision = .report(callId: idA, extra: ["pushNonce": "n"])
        XCTAssertEqual(push(h, mustReport: false), 1)
        XCTAssertEqual(h.provider.reports, [UUID(uuidString: idA)!])
        XCTAssertEqual(h.kinds(), ["shown"])
    }

    func testPushForALiveCall() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.pushDelegate.decision = .report(callId: idA, extra: [:])
        XCTAssertEqual(push(h, mustReport: false), 1)
        XCTAssertEqual(h.provider.reports.count, 1, "mustReport false: not reported")
        h.provider.reportError = { _ in NSError(domain: CXErrorDomainIncomingCall, code: 2) }
        XCTAssertEqual(push(h), 1)
        XCTAssertEqual(h.provider.reports, [UUID(uuidString: idA)!, UUID(uuidString: idA)!], "same UUID again")
        XCTAssertTrue(h.provider.ended.isEmpty)
        XCTAssertEqual(h.kinds(), ["shown"])
    }

    /// SnowChat P4 review round 2: the socket path reported first; the push's
    /// nonce joins the record (rule 2), with or without a report to meet.
    func testPushForALiveCallAddsItsExtra() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.pushDelegate.decision = .report(callId: idA, extra: ["pushNonce": "n"])
        XCTAssertEqual(push(h, mustReport: false), 1)
        XCTAssertEqual(h.snapshots().first!["extra"] as? [String: String], ["pushNonce": "n"])
        XCTAssertEqual(h.provider.reports.count, 1)
    }

    func testPushForAnEndedCallReportsAFreshUuidAndEndsIt() {
        let h = Harness()
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        h.pushDelegate.decision = .report(callId: idA, extra: [:])
        XCTAssertEqual(push(h), 1)
        XCTAssertEqual(h.provider.reports.count, 1)
        XCTAssertNotEqual(h.provider.reports[0], UUID(uuidString: idA)!)
        XCTAssertEqual(h.provider.ended.map(\.1), [.remoteEnded])
        XCTAssertTrue(h.events.isEmpty)
    }

    func testPushForAnotherCallWhileOneIsAliveUsesTheLiveUuid() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.provider.reportError = { _ in NSError(domain: CXErrorDomainIncomingCall, code: 2) }
        h.pushDelegate.decision = .report(callId: idB, extra: [:])
        XCTAssertEqual(push(h), 1)
        XCTAssertEqual(h.provider.reports.last, UUID(uuidString: idA)!)
        XCTAssertEqual(h.kinds(), ["shown"], "no event for the other call")
        XCTAssertEqual(h.snapshots().count, 1)
    }

    func testAMalformedOrLockedPushIsReportedAndEndedWithoutEvents() {
        let h = Harness()
        h.pushDelegate.decision = .report(callId: "NOT-A-UUID", extra: [:])
        XCTAssertEqual(push(h), 1)
        h.pushDelegate.decision = .reportAndFail
        XCTAssertEqual(push(h), 1)
        XCTAssertEqual(h.provider.reports.count, 2)
        XCTAssertEqual(h.provider.ended.map(\.1), [.failed, .failed])
        XCTAssertTrue(h.events.isEmpty)
        XCTAssertTrue(h.snapshots().isEmpty)
    }

    func testCompletionWaitsForTheReport() {
        let h = Harness()
        h.provider.hold = true
        h.pushDelegate.decision = .report(callId: idA, extra: [:])
        XCTAssertEqual(push(h), 0, "not completed before CallKit answered the report")
        var completions = 0
        h.run { _ in h.push.handle(payload: [:], mustReport: true) { completions += 1 } }
        h.queue.sync { h.provider.held.forEach { $0() } }
        h.drain()
        XCTAssertEqual(completions, 1)
    }

    // MARK: arguments

    func testCallIds() {
        XCTAssertTrue(CallIds.isValid(idA))
        XCTAssertFalse(CallIds.isValid(idA.uppercased()))
        XCTAssertFalse(CallIds.isValid("x"))
        XCTAssertFalse(CallIds.isValidExtra(["": "v"]))
        XCTAssertFalse(CallIds.isValidExtra(Dictionary(uniqueKeysWithValues: (0..<9).map { ("k\($0)", "v") })))
        XCTAssertTrue(CallIds.isValidExtra(["pushNonce": "n"]))
    }

    func testToneSynthIsAWav() {
        let data = ToneSynth.wav(frequency: 425, on: 0.5, off: 0.5)
        XCTAssertEqual(String(data: data.prefix(4), encoding: .ascii), "RIFF")
        XCTAssertNoThrow(try AVAudioPlayer(data: data))
    }
}


// MARK: - Review cases (races, push rules, pairing — added by the dynamic review, 2026-12-18)

final class HoldController: ControllerPort {
    var queued: [(CXCallAction, (Error?) -> Void)] = []
    var perform: ((CXCallAction) -> Void)?
    /// Error returned for the request at index (by order of release); nil = accepted.
    var requestError: ((CXCallAction) -> Error?) = { _ in nil }
    func request(_ action: CXCallAction, completion: @escaping (Error?) -> Void) {
        queued.append((action, completion))
    }
    /// CallKit: the request completes, then the provider performs the action.
    func releaseFirst() {
        let (a, c) = queued.removeFirst()
        let e = requestError(a)
        c(e)
        if e == nil { perform?(a) }
    }
}

final class HHarness {
    let queue = DispatchQueue(label: "test.calls2")
    let provider = FakeProvider()
    let calls = HoldController()
    let audio = FakeAudio()
    let scheduler = ManualScheduler()
    let tones = FakeTones()
    let host = FakeHost()
    let pushDelegate = FakePushDelegate()
    let controller: ProviderController
    let push: PushController
    var events: [[String: Any]] = []

    init() {
        let config = NativeCallKitConfiguration(anonymousLabel: "Test Call", ringSeconds: 35, ringtoneSound: nil,
                                                iconTemplateImage: nil, ringbackSound: nil, busySound: nil,
                                                preferredSampleRate: 48_000, preferredIOBufferDuration: 0.02)
        let hub = EventHub(queue: queue) { block in block() }
        let scheduler = self.scheduler
        controller = ProviderController(queue: queue, config: config, hub: hub, provider: provider,
                                        callController: calls, audio: audio, scheduler: scheduler, tones: tones,
                                        now: { Date(timeIntervalSince1970: scheduler.now) })
        controller.host = host
        push = PushController(queue: queue, controller: controller)
        push.delegate = pushDelegate
        calls.perform = { [unowned self] action in
            switch action {
            case let a as CXAnswerCallAction: _ = self.controller.performAnswer(a.callUUID)
            case let a as CXEndCallAction: _ = self.controller.performEnd(a.callUUID)
            case let a as CXSetMutedCallAction: _ = self.controller.performMute(a.callUUID, muted: a.isMuted)
            case let a as CXStartCallAction: _ = self.controller.performStart(a.callUUID)
            default: break
            }
        }
        queue.sync { hub.attach(UUID()) { [unowned self] in self.events.append($0 as! [String: Any]) } }
    }
    func drain() { for _ in 0..<4 { queue.sync {} } }
    func run(_ body: (ProviderController) -> Void) { queue.sync { body(controller) }; drain() }
    func start(_ body: (ProviderController, @escaping Reply) -> Void) -> () -> Result<Any?, CallKitFailure>? {
        var out: Result<Any?, CallKitFailure>?
        run { c in body(c) { out = $0 } }
        return { out }
    }
    func release() { queue.sync { calls.releaseFirst() }; drain() }
    func kinds() -> [String] { events.map { $0["kind"] as! String } }
}

final class DynamicReviewTests: XCTestCase {
    private func endedCount(_ h: Harness) -> Int { h.kinds().filter { $0 == "ended" }.count }

    // §6.3 pairing: every enable is paired with one disable.
    func testFallbackEnableIsUndoneWhenTheCallEndsWithoutSessionCallbacks() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.advance(2)
        XCTAssertEqual(h.host.steps, ["enable"])
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        h.advance(40)
        XCTAssertEqual(h.host.steps, ["enable", "disable"], "isAudioEnabled left true after the call ended")
    }

    func testFallbackOfOneCallIsPairedBeforeTheNextCallActivates() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.advance(2)
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.reportIncoming(id: idB, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idB, reply: $1) }
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.host.steps, ["enable", "disable", "activate", "deactivate"])
    }

    // PLAUSIBLE: CallKit keeps the session for a call that starts before the previous one's didDeactivate.
    func testAnActivationIsNotOverwrittenByTheNextCallsFallback() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.reportIncoming(id: idB, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idB, reply: $1) }
        h.advance(2)
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.host.steps.filter { $0 == "activate" }.count, h.host.steps.filter { $0 == "deactivate" }.count,
                       "steps \(h.host.steps)")
    }

    func testResetAfterTheFallbackDisables() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.advance(2)
        h.run { $0.didReset() }
        XCTAssertEqual(h.host.steps, ["enable", "disable"])
        XCTAssertEqual(endedCount(h), 1)
    }

    func testTimersAfterAnEndDoNothing() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        h.advance(40)
        XCTAssertTrue(h.host.steps.isEmpty)
        XCTAssertEqual(endedCount(h), 1)
        XCTAssertEqual(h.provider.ended.count, 1)
    }

    // Races with a CallKit that performs later.
    func testMuteThenUnmuteInOneTickEndsUnmuted() {
        let h = HHarness()
        _ = h.start { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        let ans = h.start { $0.answer(id: idA, reply: $1) }
        h.release()
        XCTAssertNotNil(ans())
        let m1 = h.start { $0.setMuted(id: idA, muted: true, reply: $1) }
        let m2 = h.start { $0.setMuted(id: idA, muted: false, reply: $1) }
        while !h.calls.queued.isEmpty { h.release() }
        XCTAssertNotNil(m1()); XCTAssertNotNil(m2())
        var muted: Bool?
        h.queue.sync { muted = h.controller.store.live(idA)?.muted }
        XCTAssertEqual(muted, false, "the user's last request was unmute; events \(h.events.compactMap { $0["muted"] as? Bool })")
    }

    func testAnswerThenRemoteEndInOneTick() {
        let h = HHarness()
        _ = h.start { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        let ans = h.start { $0.answer(id: idA, reply: $1) }
        let end = h.start { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        h.release()
        h.queue.sync { h.scheduler.advance(3) }
        XCTAssertNotNil(ans()); XCTAssertNotNil(end())
        XCTAssertEqual(h.kinds(), ["shown", "ended"])
        XCTAssertEqual(h.host.answered, 0)
        XCTAssertTrue(h.host.steps.isEmpty)
    }

    func testAnswerTwiceInOneTickIsIdempotent() {
        let h = HHarness()
        _ = h.start { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        let a1 = h.start { $0.answer(id: idA, reply: $1) }
        let a2 = h.start { $0.answer(id: idA, reply: $1) }
        XCTAssertEqual(h.calls.queued.count, 1, "two CXAnswerCallAction requests for one call")
        // PLAUSIBLE: CallKit refuses a second answer transaction for a call already being answered.
        var n = 0
        h.calls.requestError = { _ in n += 1; return n > 1 ? NSError(domain: CXErrorDomainRequestTransaction, code: 6) : nil }
        while !h.calls.queued.isEmpty { h.release() }
        XCTAssertTrue(succeeded(a1()))
        XCTAssertTrue(succeeded(a2()), "second answer: \(String(describing: failure(a2())))")
        XCTAssertEqual(h.kinds().filter { $0 == "answered" }.count, 1)
    }

    func testEndOfAnOutgoingCallWhileItsStartIsPending() {
        let h = HHarness()
        let s = h.start { $0.startOutgoing(id: idA, label: nil, reply: $1) }
        let e = h.start { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        h.release()
        XCTAssertEqual(failure(s()), "alreadyEnded")
        XCTAssertTrue(succeeded(e()))
        XCTAssertEqual(h.kinds().filter { $0 == "ended" }.count, 1)
    }

    func testSeqRisesStrictlyAndTheTombstoneMatches() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        _ = h.call { $0.setMuted(id: idA, muted: true, reply: $1) }
        _ = h.call { $0.setMuted(id: idA, muted: true, reply: $1) }
        _ = h.call { $0.setSpeaker(id: idA, on: true, reply: $1) }
        _ = h.call { $0.setSpeaker(id: idA, on: true, reply: $1) }
        h.audio.route = .bluetooth
        h.run { $0.routeDidChange() }
        _ = h.call { $0.reportConnected(id: idA, reply: $1) }
        h.run { _ = $0.performMute(UUID(uuidString: idA)!, muted: false) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        let seqs = h.events.compactMap { $0["seq"] as? Int }
        XCTAssertEqual(seqs, Array(Set(seqs)).sorted())
        XCTAssertEqual(h.snapshots().first?["seq"] as? Int, seqs.last)
        XCTAssertEqual(endedCount(h), 1)
    }

    // Push rules (design §6.1).
    private func push(_ h: Harness, mustReport: Bool) -> Int {
        var completions = 0
        h.run { _ in h.push.handle(payload: [:], mustReport: mustReport) { completions += 1 } }
        return completions
    }

    func testPushRule2ForACallCallKitRefusedEndsAFreshReport() {
        let h = Harness()
        h.provider.reportError = { _ in TestError() }
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.provider.reportError = { _ in nil }
        h.pushDelegate.decision = .report(callId: idA, extra: [:])
        XCTAssertEqual(push(h, mustReport: false), 1)
        XCTAssertEqual(h.provider.reports.count, 1)
        XCTAssertEqual(push(h, mustReport: true), 1)
        XCTAssertEqual(h.provider.reports.count, 2)
        XCTAssertNotEqual(h.provider.reports[1], UUID(uuidString: idA)!)
        XCTAssertEqual(h.provider.ended.map(\.1), [.remoteEnded])
        XCTAssertTrue(h.events.isEmpty)
        XCTAssertEqual(h.snapshots().first?["systemUi"] as? Bool, false)
    }

    func testPushRules2aAnd3WithMustReportFalseReportNothing() {
        let h = Harness()
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        h.pushDelegate.decision = .report(callId: idA, extra: [:])
        XCTAssertEqual(push(h, mustReport: false), 1)
        _ = h.call { $0.reportIncoming(id: idB, extra: [:], reply: $1) }
        let reports = h.provider.reports.count
        h.pushDelegate.decision = .report(callId: "2b3c4d5e-6f7a-4b8c-9d0e-1f2a3b4c5d6e", extra: [:])
        XCTAssertEqual(push(h, mustReport: false), 1)
        h.pushDelegate.decision = .reportAndFail
        XCTAssertEqual(push(h, mustReport: false), 1)
        XCTAssertEqual(h.provider.reports.count, reports)
        XCTAssertEqual(h.kinds(), ["shown"])
    }

    func testPushWithNoDelegateIsReportedAndEnded() {
        let h = Harness()
        h.push.delegate = nil
        XCTAssertEqual(push(h, mustReport: true), 1)
        XCTAssertEqual(h.provider.ended.map(\.1), [.failed])
        XCTAssertTrue(h.events.isEmpty)
    }

    // Rule 3 when the live call has no CallKit UI: there is no UUID to report
    // again, so a fresh one is reported and ended; the V3 call is untouched.
    func testPushRule3WhileTheLiveCallHasNoSystemUi() {
        let h = Harness()
        h.provider.reportError = { _ in TestError() }
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.provider.reportError = { _ in nil }
        h.pushDelegate.decision = .report(callId: idB, extra: [:])
        XCTAssertEqual(push(h, mustReport: true), 1)
        XCTAssertNotEqual(h.provider.reports.last, UUID(uuidString: idA)!)
        XCTAssertEqual(h.provider.ended.map(\.1), [.failed])
        XCTAssertEqual(h.snapshots().first?["state"] as? String, "ringing")
    }

    // Rule 4 refused for another reason (P4 review M-2): V3 applies whatever
    // path reported first — the record stays ringing with no system UI and no
    // event, the app's later socket report of the same id succeeds on it (the
    // app reads systemUi false and rings it on its own screen), and the ring
    // time still ends it as unanswered.
    func testPushRule4RefusedByCallKitKeepsTheRecordWithoutSystemUi() {
        let h = Harness()
        h.provider.reportError = { _ in TestError() }
        h.pushDelegate.decision = .report(callId: idA, extra: [:])
        XCTAssertEqual(push(h, mustReport: true), 1)
        XCTAssertTrue(h.events.isEmpty, "no event: the record stays")
        XCTAssertTrue(h.provider.ended.isEmpty)
        XCTAssertEqual(h.snapshots().first?["systemUi"] as? Bool, false)
        XCTAssertEqual(h.snapshots().first?["state"] as? String, "ringing")
        XCTAssertTrue(succeeded(h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }))
        XCTAssertEqual(h.provider.reports.count, 1, "the same record: not reported again")
        XCTAssertEqual(h.snapshots().first?["systemUi"] as? Bool, false)
        h.advance(36)
        XCTAssertEqual(h.kinds(), ["ended"])
        XCTAssertEqual(h.events.first?["cause"] as? String, "unanswered")
    }

    // Focus / block list: the user is not to be disturbed — the call ends as
    // unanswered on either path, nothing rings in the app.
    func testAFilteredReportEndsUnanswered() {
        let h = Harness()
        h.provider.reportError = { _ in
            NSError(domain: CXErrorDomainIncomingCall,
                    code: CXErrorCodeIncomingCallError.Code.filteredByDoNotDisturb.rawValue)
        }
        XCTAssertEqual(failure(h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }), "platformRefused")
        XCTAssertEqual(h.kinds(), ["ended"])
        XCTAssertEqual(h.events.first?["cause"] as? String, "unanswered")
    }

    func testAReportCallKitAlreadyKnowsEndsFailed() {
        let h = Harness()
        h.provider.reportError = { _ in
            NSError(domain: CXErrorDomainIncomingCall,
                    code: CXErrorCodeIncomingCallError.Code.callUUIDAlreadyExists.rawValue)
        }
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        XCTAssertEqual(h.events.first?["cause"] as? String, "failed")
    }

    func testADuplicateReportWhileTheFirstIsPendingGetsTheSameResult() {
        let h = HHarness()
        h.provider.hold = true
        h.provider.reportError = { _ in TestError() }
        let r1 = h.start { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        let r2 = h.start { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        XCTAssertNil(r2(), "answered before CallKit did")
        h.queue.sync {
            h.provider.held.forEach { $0() }
            h.provider.held.removeAll()
        }
        h.drain()
        XCTAssertEqual(failure(r1()), "platformRefused")
        XCTAssertEqual(failure(r2()), "platformRefused")
    }

    // Hub (design §4.2).
    func testAnIdlessEventLeavesTheQueueAfter35Seconds() {
        let h = Harness()
        h.run { $0.didReset() }
        h.advance(100)
        var late: [[String: Any]] = []
        h.queue.sync { h.controller.hub.attach(UUID()) { late.append($0 as! [String: Any]) } }
        XCTAssertTrue(late.isEmpty, "replayed: \(late.map { $0["kind"] as! String })")
    }

    func testALateListenerLearnsThatEventsWereDropped() {
        let q = DispatchQueue(label: "hub")
        let hub = EventHub(queue: q) { $0() }
        var late: [[String: Any]] = []
        q.sync {
            for i in 0..<(EventHub.capacity + 5) {
                hub.post(["kind": "muteChanged", "id": idA, "seq": i + 2, "muted": false], id: idA, now: Date())
            }
            hub.attach(UUID()) { late.append($0 as! [String: Any]) }
        }
        XCTAssertTrue(late.contains { $0["kind"] as? String == "eventsDropped" })
    }

    func testReportOfALiveOutgoingIdIsNotAnIncomingCall() {
        let h = Harness()
        _ = h.call { $0.startOutgoing(id: idA, label: nil, reply: $1) }
        let r = h.call { $0.reportIncoming(id: idA, extra: ["pushNonce": "n"], reply: $1) }
        XCTAssertNotNil(failure(r), "reportIncoming of a live outgoing id answered success")
    }

    func testAcknowledgementsBeforeAndAfterExpiry() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        XCTAssertTrue(succeeded(h.call { $0.acknowledge(id: idA, kind: .answered, reply: $1) }))
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        XCTAssertEqual(h.snapshots().first?["pendingAcks"] as? [String], ["ended"])
        h.advance(40)
        XCTAssertTrue(succeeded(h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }))
        XCTAssertTrue(h.snapshots().isEmpty)
    }
}

/// The hub keeps a call's events while it has a record or a tombstone (second dynamic review, 2026-12-18).
final class HubPurgeTests: XCTestCase {
    /// A listener attached now; the harness hub delivers inline, so the list is complete on return.
    private func attachLate(_ h: Harness) -> [[String: Any]] {
        var late: [[String: Any]] = []
        h.queue.sync { h.controller.hub.attach(UUID()) { late.append($0 as! [String: Any]) } }
        return late
    }

    func testAnEndAckedBeforeTheAnswerAckStillReplaysTheCall() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }
        XCTAssertEqual(attachLate(h).map { $0["kind"] as! String }, ["shown", "answered", "ended"])
        _ = h.call { $0.acknowledge(id: idA, kind: .answered, reply: $1) }
        XCTAssertTrue(attachLate(h).isEmpty)
    }

    func testTheAckOfOneCallKeepsTheNextCallsEvents() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.reportIncoming(id: idB, extra: [:], reply: $1) }
        _ = h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }
        let late = attachLate(h)
        XCTAssertEqual(late.map { $0["kind"] as! String }, ["shown"])
        XCTAssertEqual(late.first?["id"] as? String, idB)
    }

    func testDroppedEventsCountOnlyForCallsStillKnown() {
        let h = Harness()
        h.provider.reportError = { _ in TestError() }
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        for _ in 0..<(EventHub.capacity + 5) { _ = h.call { $0.setMuted(id: idA, muted: true, reply: $1) } }
        _ = h.call { $0.endCall(id: idA, cause: .endedByApp, reply: $1) }
        XCTAssertEqual(attachLate(h).first?["kind"] as? String, "eventsDropped")
        _ = h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }
        XCTAssertTrue(attachLate(h).isEmpty, "nothing, not even eventsDropped, for a handled call")
        var queued = -1
        h.queue.sync { queued = h.controller.hub.queuedCount }
        XCTAssertEqual(queued, 0)
    }

    func testAListenerAttachedThroughoutKeepsReceivingAfterPurges() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }
        _ = h.call { $0.reportIncoming(id: idB, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: idB, cause: .remoteEnded, reply: $1) }
        XCTAssertEqual(h.kinds(), ["shown", "ended", "shown", "ended"])
    }

    func testAProviderResetAckedLeavesOnlyTheIdlessEvent() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.run { $0.didReset() }
        _ = h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }
        XCTAssertEqual(attachLate(h).map { $0["kind"] as! String }, ["providerReset"])
        h.advance(36)
        XCTAssertTrue(attachLate(h).isEmpty)
    }

    func testATimedOutActionOfAHandledCallIsNotReplayed() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.acknowledge(id: idA, kind: .ended, reply: $1) }
        h.run { $0.timedOut(UUID(uuidString: idA)!, action: "end") }
        let late = attachLate(h)
        XCTAssertTrue(late.isEmpty, "replayed: \(late.map { $0["kind"] as? String ?? "" })")
    }
}


/// The rules of the design's 7th revision on iOS (§15.11): a late didDeactivate of the previous call
/// (X-02), the 10 s watchdog of CallKit requests (X-05), a mute already asked for (X-06), push rule 1
/// (X-07), the order of states (X-08), the label's seq and the same outgoing id.
final class Design7Tests: XCTestCase {
    /// Every answer a reply got, in order — a second one is a defect.
    final class Replies {
        var results: [Result<Any?, CallKitFailure>] = []
        var codes: [String] { results.map { if case .failure(let f) = $0 { return f.code } else { return "ok" } } }
    }

    private func send(_ h: Harness, _ body: @escaping (ProviderController, @escaping Reply) -> Void) -> Replies {
        let r = Replies()
        h.run { c in body(c) { r.results.append($0) } }
        return r
    }

    private func seq(_ h: Harness, _ id: String = idA) -> Int {
        h.snapshots().first { $0["id"] as? String == id }?["seq"] as? Int ?? -1
    }

    private func pushNow(_ h: Harness, mustReport: Bool) -> Bool {
        var completed = false
        h.run { _ in h.push.handle(payload: [:], mustReport: mustReport) { completed = true } }
        return completed
    }

    // MARK: X-02 — a late didDeactivate

    func testALateDeactivateOfThePreviousCallReArmsTheNextCallsFallback() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.reportIncoming(id: idB, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idB, reply: $1) }
        h.advance(2)
        XCTAssertEqual(h.host.steps, ["activate", "deactivate", "enable"])
        let before = h.events.count
        // A's didDeactivate arrives after B's fallback: it closes B's enable.
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.host.steps, ["activate", "deactivate", "enable", "disable"])
        XCTAssertFalse(h.events[before...].contains { $0["kind"] as? String == "audioDeactivated" },
                       "B never had audioActivated")
        // B waits for its session again instead of staying silent.
        h.advance(2)
        XCTAssertEqual(h.host.steps, ["activate", "deactivate", "enable", "disable", "enable"])
        _ = h.call { $0.endCall(id: idB, cause: .remoteEnded, reply: $1) }
        XCTAssertEqual(h.host.steps.last, "disable")
    }

    func testADeactivateOfAnActiveCallSendsTheEventAndWaitsAgain() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.kinds().last, "audioDeactivated")
        h.advance(2)
        XCTAssertEqual(h.host.steps, ["activate", "deactivate", "enable"])
    }

    // MARK: X-05 — CallKit requests that never answer

    func testAnAnswerCallKitNeverAnswersGetsPlatformRefusedAt10Seconds() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.calls.hold = true
        let a = send(h) { $0.answer(id: idA, reply: $1) }
        let b = send(h) { $0.answer(id: idA, reply: $1) }
        XCTAssertTrue(a.results.isEmpty)
        h.advance(10)
        XCTAssertEqual(a.codes, ["platformRefused"])
        XCTAssertEqual(b.codes, ["platformRefused"])
        // A late perform answers the call as usual; no second reply.
        h.queue.sync { h.calls.release() }
        h.drain()
        XCTAssertEqual(a.codes, ["platformRefused"])
        XCTAssertEqual(h.snapshots().first?["answered"] as? Bool, true)
    }

    func testAStartCallKitNeverAnswersFailsAndEndsTheCall() {
        let h = Harness()
        h.calls.hold = true
        let s = send(h) { $0.startOutgoing(id: idA, label: nil, reply: $1) }
        h.advance(10)
        XCTAssertEqual(s.codes, ["failed"])
        XCTAssertEqual(h.events.last?["cause"] as? String, "failed")
        XCTAssertEqual(h.provider.ended.map(\.1), [.failed])
        // A late success: the call is gone here, so CallKit ends it too.
        h.queue.sync { h.calls.release() }
        h.drain()
        XCTAssertEqual(s.codes, ["failed"])
        XCTAssertEqual(h.provider.ended.map(\.1), [.failed, .failed])
        XCTAssertEqual(h.kinds().filter { $0 == "ended" }.count, 1)
    }

    func testAnEndCallKitNeverAnswersEndsTheCallHere() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.calls.hold = true
        let e = send(h) { $0.endCall(id: idA, cause: .endedByApp, reply: $1) }
        XCTAssertTrue(e.results.isEmpty)
        h.advance(10)
        XCTAssertEqual(e.codes, ["ok"])
        XCTAssertEqual(h.events.last?["cause"] as? String, "endedByApp")
        XCTAssertEqual(h.provider.ended.map(\.1), [.failed])
        h.queue.sync { h.calls.release() }
        h.drain()
        XCTAssertEqual(e.codes, ["ok"])
        XCTAssertEqual(h.kinds().filter { $0 == "ended" }.count, 1)
    }

    func testAReportCallKitNeverAnswersIsRefusedAndTheRingTimeEndsIt() {
        let h = Harness()
        h.provider.hold = true
        let r = send(h) { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.advance(10)
        XCTAssertEqual(r.codes, ["platformRefused"])
        XCTAssertEqual(h.snapshots().first?["state"] as? String, "ringing", "the record stays")
        h.advance(26)
        XCTAssertEqual(h.events.last?["cause"] as? String, "unanswered")
        XCTAssertEqual(r.codes, ["platformRefused"])
    }

    func testAPushReportCallKitNeverAnswersCompletesThePushAt10Seconds() {
        let h = Harness()
        h.provider.hold = true
        h.pushDelegate.decision = .report(callId: idA, extra: [:])
        var completed = false
        h.run { _ in h.push.handle(payload: [:], mustReport: true) { completed = true } }
        XCTAssertFalse(completed, "PushKit waits for CallKit's report")
        h.advance(10)
        // The push path's reply is the PushKit completion.
        XCTAssertTrue(completed)
        XCTAssertEqual(h.snapshots().count, 1, "the record stays")
    }

    // MARK: X-06 — a mute already asked for

    func testTheSameMuteWhileOneIsOnItsWayJoinsItAndARefusalKeepsTheRecord() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.calls.hold = true
        h.calls.error = TestError()
        let a = send(h) { $0.setMuted(id: idA, muted: true, reply: $1) }
        let b = send(h) { $0.setMuted(id: idA, muted: true, reply: $1) }
        XCTAssertEqual(h.calls.actions.filter { $0 is CXSetMutedCallAction }.count, 1, "one CallKit request")
        XCTAssertTrue(b.results.isEmpty, "the second waits for the first")
        XCTAssertEqual(h.snapshots().first?["muted"] as? Bool, false, "the record waits for CallKit")
        h.queue.sync { h.calls.release() }
        h.drain()
        XCTAssertEqual(a.codes, ["platformRefused"])
        XCTAssertEqual(b.codes, ["platformRefused"])
        XCTAssertEqual(h.snapshots().first?["muted"] as? Bool, false)
        XCTAssertEqual(h.events.last?["kind"] as? String, "muteChanged")
        XCTAssertEqual(h.events.last?["muted"] as? Bool, false, "the app is told the real value")
    }

    func testAMuteCallKitNeverAnswersIsRefusedAt10Seconds() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: idA, reply: $1) }
        h.calls.hold = true
        let a = send(h) { $0.setMuted(id: idA, muted: true, reply: $1) }
        h.advance(10)
        XCTAssertEqual(a.codes, ["platformRefused"])
        // Nothing waits any more: the same value asks CallKit again.
        _ = send(h) { $0.setMuted(id: idA, muted: true, reply: $1) }
        XCTAssertEqual(h.calls.actions.filter { $0 is CXSetMutedCallAction }.count, 2)
    }

    func testRequestsStillWaitingWhenTheCallEndsAnswerAlreadyEnded() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.calls.hold = true
        let a = send(h) { $0.answer(id: idA, reply: $1) }
        h.calls.hold = false
        _ = h.call { $0.endCall(id: idA, cause: .remoteEnded, reply: $1) }
        XCTAssertEqual(a.codes, ["alreadyEnded"])
        h.advance(40)
        XCTAssertEqual(a.codes, ["alreadyEnded"], "the watchdog went with the call")
    }

    // MARK: X-07 — push rule 1

    func testAPushThatNeedsNoReportAndNamesNoCallReportsNothing() {
        let h = Harness()
        h.push.delegate = nil
        XCTAssertTrue(pushNow(h, mustReport: false))
        XCTAssertTrue(h.provider.reports.isEmpty, "no failed-call flash for a push nobody must see")
        h.pushDelegate.decision = .reportAndFail
        h.push.delegate = h.pushDelegate
        XCTAssertTrue(pushNow(h, mustReport: false))
        XCTAssertTrue(h.provider.reports.isEmpty)
    }

    func testRule1WithALiveCallCallKitNeverShowedReportsAFreshUuid() {
        let h = Harness()
        h.provider.reportError = { _ in TestError() }
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        h.provider.reportError = { _ in nil }
        h.pushDelegate.decision = .reportAndFail
        XCTAssertTrue(pushNow(h, mustReport: true))
        XCTAssertEqual(h.provider.reports.count, 2)
        XCTAssertNotEqual(h.provider.reports.last, UUID(uuidString: idA)!, "a V3 call's UUID is not reported again")
        XCTAssertEqual(h.provider.ended.map(\.1), [.failed])
        XCTAssertEqual(h.snapshots().first?["systemUi"] as? Bool, false, "the live call is untouched")
    }

    // MARK: X-08, label

    func testReportConnectedOfAnUnansweredIncomingCallFails() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        let before = seq(h)
        XCTAssertEqual(failure(h.call { $0.reportConnected(id: idA, reply: $1) }), "failed")
        XCTAssertEqual(h.snapshots().first?["state"] as? String, "ringing")
        XCTAssertEqual(seq(h), before)
        _ = h.call { $0.answer(id: idA, reply: $1) }
        XCTAssertTrue(succeeded(h.call { $0.reportConnected(id: idA, reply: $1) }))
        XCTAssertEqual(h.snapshots().first?["state"] as? String, "active")
    }

    func testANewLabelBumpsSeqAndTheSameLabelDoesNot() {
        let h = Harness()
        _ = h.call { $0.reportIncoming(id: idA, extra: [:], reply: $1) }
        let before = seq(h)
        _ = h.call { $0.updateLabel(id: idA, label: "Bob", reply: $1) }
        XCTAssertEqual(seq(h), before + 1)
        _ = h.call { $0.updateLabel(id: idA, label: "Bob", reply: $1) }
        XCTAssertEqual(seq(h), before + 1)
        XCTAssertEqual(h.provider.labels, ["Bob"])
    }

    func testTheSameOutgoingIdTakesOnlyANewLabel() {
        let h = Harness()
        XCTAssertTrue(succeeded(h.call { $0.startOutgoing(id: idA, label: "Alice", reply: $1) }))
        let before = seq(h)
        XCTAssertTrue(succeeded(h.call { $0.startOutgoing(id: idA, label: "Alice B", reply: $1) }))
        XCTAssertEqual(h.calls.actions.filter { $0 is CXStartCallAction }.count, 1)
        XCTAssertEqual(h.provider.labels, ["Alice", "Alice B"])
        XCTAssertEqual(seq(h), before + 1)
    }

    func testTheSameOutgoingIdWhileCallKitStartsItGetsTheFirstResult() {
        let h = Harness()
        h.calls.hold = true
        let a = send(h) { $0.startOutgoing(id: idA, label: "Alice", reply: $1) }
        let b = send(h) { $0.startOutgoing(id: idA, label: "Alice B", reply: $1) }
        XCTAssertTrue(b.results.isEmpty)
        h.queue.sync { h.calls.release() }
        h.drain()
        XCTAssertEqual(a.codes, ["ok"])
        XCTAssertEqual(b.codes, ["ok"])
        XCTAssertEqual(h.provider.labels, ["Alice B"], "the completion shows the latest label")
    }
}

/// Adversarial checks of the design's 7th revision (dynamic review, 2026-12-18): CallKit requests whose
/// watchdog fires before a late completion (X-05), mute values that cross refusals and timeouts (X-06), a
/// provider reset with requests in flight, the audio pairing across two calls (X-02) and the push rules 1–3
/// for every mustReport / systemUi (X-07). Each case asserts the documented behaviour (Docs/PROTOCOL.md §2,
/// design §6.4): a failing case is a reproduced defect. Ids are generated per run.
final class Review7DynamicTests: XCTestCase {
    final class Replies {
        var results: [Result<Any?, CallKitFailure>] = []
        var codes: [String] { results.map { if case .failure(let f) = $0 { return f.code } else { return "ok" } } }
    }

    private let alreadyExists = NSError(domain: CXErrorDomainIncomingCall,
                                        code: CXErrorCodeIncomingCallError.Code.callUUIDAlreadyExists.rawValue)

    private func send(_ h: Harness, _ body: @escaping (ProviderController, @escaping Reply) -> Void) -> Replies {
        let r = Replies()
        h.run { c in body(c) { r.results.append($0) } }
        return r
    }

    /// CallKit answers every held request now, in order.
    private func release(_ h: Harness) {
        h.queue.sync { h.calls.release() }
        h.drain()
    }

    /// CallKit answers every held report now, in order.
    private func releaseReports(_ h: Harness) {
        h.queue.sync {
            let held = h.provider.held
            h.provider.held = []
            held.forEach { $0() }
        }
        h.drain()
    }

    private func newId() -> String { UUID().uuidString.lowercased() }

    private func endedCount(_ h: Harness, _ id: String) -> Int {
        h.events.filter { $0["kind"] as? String == "ended" && $0["id"] as? String == id }.count
    }

    // MARK: X-05 — the watchdog, then the late completion

    func testAReportOfTheSameIdAfterTheReportWatchdogDoesNotAnswerSuccess() {
        let h = Harness()
        let a = newId()
        h.provider.hold = true
        let first = send(h) { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        h.advance(10)
        XCTAssertEqual(first.codes, ["platformRefused"])
        // The other path reports the id again; CallKit has still shown nothing.
        let again = send(h) { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        XCTAssertFalse(h.kinds().contains("shown"))
        XCTAssertNotEqual(again.codes.first, "ok",
                          "success for a call CallKit never showed, while the first report of the id got platformRefused")
        releaseReports(h)
        XCTAssertEqual(first.codes, ["platformRefused"])
        XCTAssertLessThanOrEqual(again.codes.count, 1)
    }

    func testAnAnswerAfterTheAnswerWatchdogThenBothLatePerformsAnswerOnceEach() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        h.calls.hold = true
        let first = send(h) { $0.answer(id: a, reply: $1) }
        h.advance(10)
        let second = send(h) { $0.answer(id: a, reply: $1) }
        XCTAssertEqual(h.calls.actions.filter { $0 is CXAnswerCallAction }.count, 2)
        release(h)
        XCTAssertEqual(first.codes, ["platformRefused"])
        XCTAssertEqual(second.codes, ["ok"])
        XCTAssertEqual(h.kinds().filter { $0 == "answered" }.count, 1)
        XCTAssertEqual(h.host.answered, 1)
    }

    func testAnEndWatchdogWithAnAnswerWaitingAnswersItAlreadyEnded() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        h.calls.hold = true
        let end = send(h) { $0.endCall(id: a, cause: .declinedByUser, reply: $1) }
        h.advance(5)
        let answer = send(h) { $0.answer(id: a, reply: $1) }
        h.advance(5)
        XCTAssertEqual(end.codes, ["ok"])
        XCTAssertEqual(answer.codes, ["alreadyEnded"])
        release(h)
        h.advance(10)
        XCTAssertEqual(end.codes, ["ok"])
        XCTAssertEqual(answer.codes, ["alreadyEnded"])
        XCTAssertEqual(endedCount(h, a), 1)
        XCTAssertEqual(h.events.last { $0["kind"] as? String == "ended" }?["cause"] as? String, "declinedByUser")
        XCTAssertFalse(h.kinds().contains("answered"))
    }

    func testTwoEndsTheFirstHeldTheSecondReportedEndTheCallOnce() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: a, reply: $1) }
        h.calls.hold = true
        let first = send(h) { $0.endCall(id: a, cause: .endedByUser, reply: $1) }
        let second = send(h) { $0.endCall(id: a, cause: .remoteEnded, reply: $1) }
        XCTAssertEqual(second.codes, ["ok"])
        release(h)
        h.advance(10)
        XCTAssertEqual(first.codes, ["ok"])
        XCTAssertEqual(endedCount(h, a), 1)
        XCTAssertEqual(h.events.last { $0["kind"] as? String == "ended" }?["cause"] as? String, "remoteEnded")
    }

    // MARK: X-05 on the push paths — every PushKit push is completed

    func testARule4PushReportCompletesOnceWhenCallKitAnswersAfterTheWatchdog() {
        let h = Harness()
        let a = newId()
        h.provider.hold = true
        h.pushDelegate.decision = .report(callId: a, extra: [:])
        var completed = 0
        h.run { _ in h.push.handle(payload: [:], mustReport: true) { completed += 1 } }
        h.advance(10)
        XCTAssertEqual(completed, 1)
        releaseReports(h)
        XCTAssertEqual(completed, 1)
        XCTAssertEqual(h.kinds(), ["shown"], "a late success applies as usual")
    }

    func testARule1ReportAndEndCallKitNeverAnswersCompletesThePushAt10Seconds() {
        let h = Harness()
        h.push.delegate = nil
        h.provider.hold = true
        var completed = 0
        h.run { _ in h.push.handle(payload: [:], mustReport: true) { completed += 1 } }
        XCTAssertEqual(h.provider.reports.count, 1, "reported (I-9)")
        h.advance(10)
        XCTAssertEqual(completed, 1,
                       "design §6.4: a reportNewIncomingCall with no completion in 10 s completes the PushKit path")
        releaseReports(h)
        XCTAssertEqual(completed, 1)
    }

    func testARule2ReportExistingCallKitNeverAnswersCompletesThePushAt10Seconds() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        let exists = alreadyExists
        h.provider.reportError = { _ -> Error? in exists }
        h.provider.hold = true
        h.pushDelegate.decision = .report(callId: a, extra: [:])
        var completed = 0
        h.run { _ in h.push.handle(payload: [:], mustReport: true) { completed += 1 } }
        XCTAssertEqual(h.provider.reports.count, 2, "the live UUID reported again (I-9)")
        h.advance(10)
        XCTAssertEqual(completed, 1,
                       "design §6.4: a reportNewIncomingCall with no completion in 10 s completes the PushKit path")
        releaseReports(h)
        XCTAssertEqual(completed, 1)
    }

    // MARK: X-06 — mute values that cross refusals and timeouts

    func testMuteValuesThatAllTimeOutThenPerformLateEndOnTheLastValue() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: a, reply: $1) }
        h.calls.hold = true
        let m1 = send(h) { $0.setMuted(id: a, muted: true, reply: $1) }
        let m2 = send(h) { $0.setMuted(id: a, muted: false, reply: $1) }
        let m3 = send(h) { $0.setMuted(id: a, muted: true, reply: $1) }
        let m4 = send(h) { $0.setMuted(id: a, muted: true, reply: $1) }
        XCTAssertEqual(h.calls.actions.filter { $0 is CXSetMutedCallAction }.count, 3, "the fourth joins the third")
        h.advance(10)
        XCTAssertEqual([m1.codes, m2.codes, m3.codes, m4.codes], Array(repeating: ["platformRefused"], count: 4))
        release(h)
        XCTAssertEqual([m1.codes, m2.codes, m3.codes, m4.codes], Array(repeating: ["platformRefused"], count: 4),
                       "one reply each")
        let snap = h.snapshots().first!
        XCTAssertEqual(snap["muted"] as? Bool, true, "CallKit performed true, false, true")
        let last = h.events.last { $0["kind"] as? String == "muteChanged" }
        XCTAssertEqual(last?["muted"] as? Bool, true)
        XCTAssertEqual(last?["seq"] as? Int, snap["seq"] as? Int)
    }

    func testARefusedMuteBetweenTwoOthersTellsTheRealValueAndAnswersEachOnce() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: a, reply: $1) }
        h.calls.hold = true
        let m1 = send(h) { $0.setMuted(id: a, muted: true, reply: $1) }
        h.calls.error = TestError()
        let m2 = send(h) { $0.setMuted(id: a, muted: false, reply: $1) }
        h.calls.error = nil
        let m3 = send(h) { $0.setMuted(id: a, muted: true, reply: $1) }
        let before = h.events.count
        release(h)
        XCTAssertEqual(m1.codes, ["ok"])
        XCTAssertEqual(m2.codes, ["platformRefused"])
        XCTAssertEqual(m3.codes, ["ok"])
        let mutes = h.events[before...].filter { $0["kind"] as? String == "muteChanged" }.map { $0["muted"] as? Bool }
        // The third perform finds the call already muted: no event (device P2, 2026-12-19); the
        // refusal's event, sent after the third request, already told the app the value.
        XCTAssertEqual(mutes, [true, true], "perform, the refusal's real value")
        XCTAssertEqual(h.snapshots().first?["muted"] as? Bool, true)
        h.advance(10)
        XCTAssertEqual([m1.codes.count, m2.codes.count, m3.codes.count], [1, 1, 1])
    }

    // MARK: provider reset with requests in flight

    func testAProviderResetWithRequestsInFlightAnswersEachOnce() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        h.calls.hold = true
        let answer = send(h) { $0.answer(id: a, reply: $1) }
        let mute = send(h) { $0.setMuted(id: a, muted: true, reply: $1) }
        let end = send(h) { $0.endCall(id: a, cause: .endedByUser, reply: $1) }
        h.run { $0.didReset() }
        XCTAssertEqual(answer.codes, ["alreadyEnded"])
        XCTAssertEqual(mute.codes, ["alreadyEnded"])
        h.advance(10)
        release(h)
        h.advance(40)
        XCTAssertEqual(answer.codes, ["alreadyEnded"])
        XCTAssertEqual(mute.codes, ["alreadyEnded"])
        XCTAssertEqual(end.codes.count, 1, "the end is answered once")
        XCTAssertEqual(endedCount(h, a), 1)
        XCTAssertEqual(h.events.first { $0["kind"] as? String == "ended" }?["cause"] as? String, "reset")
        XCTAssertEqual(h.kinds().filter { $0 == "providerReset" }.count, 1)
    }

    func testAProviderResetWhileCallKitStartsACallAnswersTheStartOnce() {
        let h = Harness()
        let a = newId()
        h.calls.hold = true
        let start = send(h) { $0.startOutgoing(id: a, label: nil, reply: $1) }
        h.run { $0.didReset() }
        XCTAssertEqual(start.codes, ["alreadyEnded"])
        release(h)
        h.advance(10)
        XCTAssertEqual(start.codes, ["alreadyEnded"])
        XCTAssertEqual(endedCount(h, a), 1)
        XCTAssertEqual(h.provider.ended.map(\.1), [.failed], "a start CallKit performed after the reset is ended")
    }

    // MARK: X-02 — a late didDeactivate after the next call's real didActivate

    func testALateDeactivateAfterTheNextCallsActivateKeepsEveryHostStepPaired() {
        let h = Harness()
        let a = newId()
        let b = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: a, reply: $1) }
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        _ = h.call { $0.endCall(id: a, cause: .remoteEnded, reply: $1) }
        _ = h.call { $0.reportIncoming(id: b, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: b, reply: $1) }
        h.run { $0.didActivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.host.steps, ["activate", "deactivate", "activate"])
        // A's didDeactivate, late: the shared session is off now.
        h.run { $0.didDeactivate(AVAudioSession.sharedInstance()) }
        XCTAssertEqual(h.kinds().last, "audioDeactivated")
        h.advance(2)
        XCTAssertEqual(h.host.steps.last, "enable", "B waits for its session again")
        _ = h.call { $0.endCall(id: b, cause: .remoteEnded, reply: $1) }
        let steps = h.host.steps
        XCTAssertEqual(steps.filter { $0 == "activate" }.count, steps.filter { $0 == "deactivate" }.count)
        XCTAssertEqual(steps.filter { $0 == "enable" }.count, steps.filter { $0 == "disable" }.count)
    }

    // MARK: X-07 — push rules 1 and 3 for every mustReport and systemUi

    func testPushRules1And3ForEveryMustReportAndSystemUi() {
        for rule in [1, 3] {
            for mustReport in [true, false] {
                for systemUi in [true, false] {
                    let label = "rule \(rule) mustReport \(mustReport) systemUi \(systemUi)"
                    let h = Harness()
                    let live = newId()
                    let liveUUID = UUID(uuidString: live)!
                    if !systemUi { h.provider.reportError = { _ in TestError() } }
                    _ = h.call { $0.reportIncoming(id: live, extra: [:], reply: $1) }
                    // Real CallKit answers a UUID it still shows with callUUIDAlreadyExists.
                    let exists = alreadyExists
                    h.provider.reportError = { uuid -> Error? in uuid == liveUUID ? exists : nil }
                    h.pushDelegate.decision = rule == 1 ? .reportAndFail : .report(callId: newId(), extra: [:])
                    let reports = h.provider.reports.count
                    let events = h.events.count
                    var completions = 0
                    h.run { _ in h.push.handle(payload: [:], mustReport: mustReport) { completions += 1 } }
                    XCTAssertEqual(completions, 1, label)
                    let reported = Array(h.provider.reports[reports...])
                    if !mustReport {
                        XCTAssertTrue(reported.isEmpty, label)
                    } else if systemUi {
                        XCTAssertEqual(reported, [liveUUID], label)
                        XCTAssertTrue(h.provider.ended.isEmpty, label)
                    } else {
                        XCTAssertEqual(reported.count, 1, label)
                        XCTAssertNotEqual(reported.first, liveUUID, label)
                        XCTAssertEqual(h.provider.ended.map(\.1), [.failed], label)
                    }
                    XCTAssertEqual(h.events.count, events, "no event: " + label)
                    XCTAssertEqual(h.snapshots().first?["id"] as? String, live, label)
                    XCTAssertEqual(h.snapshots().first?["state"] as? String, "ringing", label)
                }
            }
        }
    }
}


/// The end-acknowledged hook (Docs/PROTOCOL.md §7; SnowChat P4 device test 2026-12-19: a lock-screen decline of a
/// backgrounded app was suspended 165 ms after the end, before the app's end handling ran — the host holds a
/// background task from the end hook to this one).
final class EndAcknowledgedHookTests: XCTestCase {
    private func newId() -> String { UUID().uuidString.lowercased() }

    func testADeclineIsSettledOnlyWhenTheAppAcknowledgesTheEnd() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        h.run { _ = $0.performEnd(UUID(uuidString: a)!) }
        XCTAssertEqual(h.events.last?["cause"] as? String, "declinedByUser")
        XCTAssertEqual(h.host.hooks, ["end " + a], "the end alone does not settle it")
        _ = h.call { $0.acknowledge(id: a, kind: .answered, reply: $1) }
        XCTAssertEqual(h.host.hooks, ["end " + a], "an answered ack settles no end")
        XCTAssertTrue(succeeded(h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }))
        XCTAssertEqual(h.host.hooks, ["end " + a, "ack " + a])
        _ = h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }
        h.advance(40)
        XCTAssertEqual(h.host.hooks, ["end " + a, "ack " + a], "once per call: a second ack and the expiry add none")
    }

    func testAnAnsweredCallEndedFromCallKitWaitsForTheEndAckNotTheAnswerAck() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: a, reply: $1) }
        h.run { _ = $0.performEnd(UUID(uuidString: a)!) }
        XCTAssertEqual(h.events.last?["cause"] as? String, "endedByUser")
        XCTAssertEqual(h.host.hooks, ["answer " + a, "end " + a])
        // The tombstone still holds the answered ack: the end is settled anyway.
        _ = h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }
        XCTAssertEqual(h.host.hooks, ["answer " + a, "end " + a, "ack " + a])
        XCTAssertEqual(h.snapshots().first?["pendingAcks"] as? [String], ["answered"])
        _ = h.call { $0.acknowledge(id: a, kind: .answered, reply: $1) }
        XCTAssertTrue(h.snapshots().isEmpty)
        XCTAssertEqual(h.host.hooks.count, 3)
    }

    func testAnOutgoingCallCancelledFromCallKitIsSettledOnTheAck() {
        let h = Harness()
        let a = newId()
        XCTAssertTrue(succeeded(h.call { $0.startOutgoing(id: a, label: nil, reply: $1) }))
        h.run { _ = $0.performEnd(UUID(uuidString: a)!) }
        XCTAssertEqual(h.host.hooks, ["end " + a])
        _ = h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }
        XCTAssertEqual(h.host.hooks, ["end " + a, "ack " + a])
    }

    func testAnEndTheAppNeverAcknowledgesIsSettledWhenItsTombstoneExpires() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: a, cause: .remoteEnded, reply: $1) }
        h.advance(34)
        XCTAssertEqual(h.host.hooks, ["end " + a])
        h.advance(2)
        XCTAssertEqual(h.host.hooks, ["end " + a, "ack " + a], "the plugin dropped the end: settled")
        _ = h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }
        h.advance(40)
        XCTAssertEqual(h.host.hooks.filter { $0.hasPrefix("ack") }.count, 1)
    }

    func testAnExpiryFoundByCallsSettlesOnceAndTheTimerAddsNone() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        _ = h.call { $0.endCall(id: a, cause: .remoteEnded, reply: $1) }
        // Time passes without the expiry timer firing; calls() expires first.
        h.queue.sync { h.scheduler.now += 35 }
        XCTAssertTrue(h.snapshots().isEmpty)
        XCTAssertEqual(h.host.hooks, ["end " + a, "ack " + a])
        h.advance(1)
        XCTAssertEqual(h.host.hooks, ["end " + a, "ack " + a])
    }

    func testAnAcknowledgeOfALiveRecordOrAnUnknownIdRunsNoHook() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        XCTAssertTrue(succeeded(h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }))
        XCTAssertTrue(succeeded(h.call { $0.acknowledge(id: self.newId(), kind: .ended, reply: $1) }))
        XCTAssertTrue(h.host.hooks.isEmpty, "an ack before the end settles nothing")
        h.run { _ = $0.performEnd(UUID(uuidString: a)!) }
        XCTAssertEqual(h.host.hooks, ["end " + a], "the early ack did not pre-acknowledge the end")
        _ = h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }
        XCTAssertEqual(h.host.hooks, ["end " + a, "ack " + a])
    }

    func testAProviderResetSettlesEachEndOnItsOwnAck() {
        let h = Harness()
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        _ = h.call { $0.answer(id: a, reply: $1) }
        h.run { $0.didReset() }
        XCTAssertEqual(h.host.hooks, ["answer " + a, "end " + a])
        _ = h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }
        XCTAssertEqual(h.host.hooks, ["answer " + a, "end " + a, "ack " + a])
    }

    func testIdsWithoutARecordHaveNeitherHook() {
        let h = Harness()
        // A push the app could not read: a fresh UUID reported and ended, no record.
        h.pushDelegate.decision = .reportAndFail
        h.run { _ in h.push.handle(payload: [:], mustReport: true) {} }
        // An end before the report (design §4.1).
        _ = h.call { $0.endCall(id: self.newId(), cause: .remoteEnded, reply: $1) }
        // A start CallKit refused (D-17).
        h.calls.error = TestError()
        _ = h.call { $0.startOutgoing(id: self.newId(), label: nil, reply: $1) }
        h.advance(40)
        XCTAssertTrue(h.host.hooks.isEmpty)
    }

    // SnowChat P4 review 3: the end hook runs before a session the plugin owns
    // (V3) goes off and before the ended event — the host's background task
    // exists before the process can lose its audio.
    func testTheEndHookRunsBeforeAnOwnedSessionGoesOffAndBeforeTheEvent() {
        let h = Harness()
        let a = newId()
        h.provider.reportError = { _ in TestError() }
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        XCTAssertTrue(succeeded(h.call { $0.answer(id: a, reply: $1) }))
        XCTAssertEqual(h.audio.active, [true], "a V3 record owns its session")
        var activeAtEnd: [Bool]?
        var stepsAtEnd: [String]?
        var eventsAtEnd: Int?
        h.host.onEnd = { [unowned h] in
            activeAtEnd = h.audio.active
            stepsAtEnd = h.host.steps
            eventsAtEnd = h.events.count
        }
        let eventsBefore = h.events.count
        _ = h.call { $0.endCall(id: a, cause: .endedByApp, reply: $1) }
        XCTAssertEqual(activeAtEnd, [true], "the session was still on when the host heard of the end")
        XCTAssertEqual(stepsAtEnd, ["activate"], "no deactivate step before the end hook")
        XCTAssertEqual(eventsAtEnd, eventsBefore, "the ended event is posted after the hook")
        XCTAssertEqual(h.audio.active, [true, false])
        XCTAssertEqual(h.host.steps, ["activate", "deactivate"])
        XCTAssertEqual(h.events.last?["cause"] as? String, "endedByApp")
        XCTAssertEqual(h.host.hooks, ["answer " + a, "end " + a])
    }

    func testAHostWithoutTheHookStillGetsItsEnd() {
        let h = Harness()
        let old = HostWithoutAckHook()
        h.controller.host = old
        let a = newId()
        _ = h.call { $0.reportIncoming(id: a, extra: [:], reply: $1) }
        h.run { _ = $0.performEnd(UUID(uuidString: a)!) }
        _ = h.call { $0.acknowledge(id: a, kind: .ended, reply: $1) }
        XCTAssertEqual(old.ended, 1)
    }
}
