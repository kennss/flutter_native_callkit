//
// @file        ProviderController.swift
// @description Drives CallKit, the audio session hooks and the events for every call (design §4–§6).
//              Everything runs on the CallStore queue, which is also the CXProvider delegate queue and the
//              PKPushRegistry queue. Method-channel calls arrive here through the plugin; system actions
//              arrive through ProviderDelegateAdapter.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-19 (SnowChat P4 review 3: finish() runs the host's end hook first — before a session the
//              plugin owns (V3) goes off and before the ended event — so the host's background task exists before the
//              process can lose its audio assertion; SnowChat P4 device test, background end: the host hears when an end is settled —
//              nativeCallKitEndAcknowledged on the app's acknowledge of the end, or when its tombstone expires
//              unacknowledged; SnowChat P4 review round 2: a second report of a live incoming id — the app's or the
//              push's — adds the extra entries the record lacks, mergeExtra; P4 review M-2: a push report CallKit refuses for another reason keeps its record with
//              systemUi false, as a socket report does — V3 applies whatever path reported first; device P2: a mute perform that changes nothing sends no event; design 7th: one CallSession per call; a 10 s watchdog answers every CallKit request;
//              a mute already asked for joins that request; the pairing rule lives in AudioPairing and a
//              didDeactivate re-arms the fallback of a live call; reportConnected needs an answer; a label
//              change bumps seq; the same outgoing id takes only a new label)
//
// @functions
//  - ProviderController.reportIncoming / startOutgoing / reportConnecting / reportConnected / updateLabel /
//    answer / setMuted / setSpeaker / endCall / acknowledge / calls / playTone / stopTone: the Dart API
//  - ProviderController.performAnswer / performStart / performEnd / performMute: CallKit actions (true = fulfil)
//  - ProviderController.didActivate / didDeactivate / routeDidChange / didReset / timedOut: system callbacks
//  - ProviderController.reportFromPush(id:extra:done:): rule 4 of design §6.1 (a new call from a push)
//  - ProviderController.mergeExtra(_:_:): a second report of a live incoming id adds the extra it lacks
//  - ProviderController.settleDropped(_:): ends dropped unacknowledged with their tombstone → the host's
//    nativeCallKitEndAcknowledged
//  - ProviderController.reportAndEnd(reason:done:): report a fresh UUID and end it at once, no event
//  - ProviderController.reportExisting(_:done:): report a live UUID again to meet the PushKit obligation
//  - ProviderDelegateAdapter: CXProviderDelegate → ProviderController
//  - CallKitFailure / Reply: the method-channel error codes and the single reply
//  - PendingRequest / CallSession: one CallKit request and its replies; the plumbing of one call (design §7.7)
//

import AVFoundation
import CallKit
import Foundation

/// A method-channel error (Docs/PROTOCOL.md §1). Messages are fixed texts (I-6).
struct CallKitFailure: Error, Equatable {
    let code: String
    let message: String

    static let invalidId = CallKitFailure(code: "invalidId", message: "invalid id")
    static let invalidArgument = CallKitFailure(code: "invalidArgument", message: "invalid argument")
    static let busy = CallKitFailure(code: "busy", message: "another call is alive")
    static let alreadyEnded = CallKitFailure(code: "alreadyEnded", message: "the call has ended")
    static let unknownCall = CallKitFailure(code: "unknownCall", message: "no such call")
    static let platformRefused = CallKitFailure(code: "platformRefused", message: "the system refused the request")
    static let unsupported = CallKitFailure(code: "unsupported", message: "not available on iOS")
    static func failed(_ message: String) -> CallKitFailure { CallKitFailure(code: "failed", message: message) }
}

typealias Reply = (Result<Any?, CallKitFailure>) -> Void

/// One CallKit request and the replies waiting for it, answered once: by the
/// completion, by the 10 s watchdog, or when the call ends (design §6.4, §7.7).
private final class PendingRequest {
    private var replies: [Reply] = []
    private(set) var settled = false
    var watchdog: Cancellable?

    init(_ reply: @escaping Reply) {
        replies = [reply]
    }

    func join(_ reply: @escaping Reply) {
        replies.append(reply)
    }

    /// Answers every waiting reply; false when already answered.
    @discardableResult
    func settle(_ result: Result<Any?, CallKitFailure>) -> Bool {
        guard !settled else { return false }
        settled = true
        watchdog?.cancel()
        watchdog = nil
        let waiting = replies
        replies = []
        waiting.forEach { $0(result) }
        return true
    }
}

/// The plumbing of one call's requests in flight (design §7.7): not call state
/// (that is the store's), made with the record and dropped in one place when
/// the call ends.
private final class CallSession {
    var ringTimer: Cancellable?
    var fallbackTimer: Cancellable?
    /// The first report or start, still waiting for CallKit.
    var add: PendingRequest?
    var answer: PendingRequest?
    /// The mute value asked of CallKit and not yet answered (I-13, X-06).
    var mute: (value: Bool, request: PendingRequest)?

    func cancelTimers() {
        ringTimer?.cancel()
        ringTimer = nil
        fallbackTimer?.cancel()
        fallbackTimer = nil
    }
}

protocol TonePort: AnyObject {
    func play(_ tone: CallTone)
    func stop()
}

final class ProviderController {
    /// Seconds without didActivate after an answer or start before audio is
    /// enabled anyway (design §6.3).
    static let activationFallback: TimeInterval = 2
    /// Seconds a CallKit request may go unanswered before its reply goes
    /// first (design §6.4, X-05).
    static let requestTimeout: TimeInterval = 10

    let queue: DispatchQueue
    let config: NativeCallKitConfiguration
    let store: CallStore
    let hub: EventHub
    /// Held strongly: the host passes it once at start and may keep no other
    /// reference (PROTOCOL §7).
    var host: NativeCallKitHostDelegate?

    private let provider: ProviderPort
    private let callController: ControllerPort
    private let audio: AudioSessionPort
    private let scheduler: SchedulerPort
    private let tones: TonePort
    private let now: () -> Date
    private var sessions: [String: CallSession] = [:]
    private lazy var pairing = AudioPairing(session: { [audio] in audio.session }) { [weak self] step, id in
        self?.host?.nativeCallKitAudio(step, callId: id)
    }
    private var playingTone: CallTone?
    /// Diagnostics: how often didActivate did not come in time.
    private(set) var fallbackCount = 0

    init(queue: DispatchQueue, config: NativeCallKitConfiguration, hub: EventHub, provider: ProviderPort,
         callController: ControllerPort, audio: AudioSessionPort, scheduler: SchedulerPort, tones: TonePort,
         now: @escaping () -> Date) {
        self.queue = queue
        self.config = config
        self.store = CallStore(queue: queue)
        self.hub = hub
        self.provider = provider
        self.callController = callController
        self.audio = audio
        self.scheduler = scheduler
        self.tones = tones
        self.now = now
    }

    private func check() {
        dispatchPrecondition(condition: .onQueue(queue))
    }

    // MARK: - Dart API

    func reportIncoming(id: String, extra: [String: String], reply: @escaping Reply) {
        check()
        switch store.admit(id: id) {
        case .sameLive:
            guard let live = store.live(id), live.direction == .incoming else {
                // The id is a live outgoing call: not this incoming call.
                reply(.failure(.busy))
                return
            }
            mergeExtra(live, extra)
            if let add = sessions[id]?.add {
                // CallKit has not answered the first report yet: same result for
                // both; after the watchdog, the same refusal until CallKit answers.
                if add.settled { reply(.failure(.platformRefused)) } else { add.join(reply) }
            } else {
                reply(.success(nil))
            }
        case .alreadyEnded:
            reply(.failure(.alreadyEnded))
        case .busy:
            Log.info("report refused: busy")
            reply(.failure(.busy))
        case .new:
            newIncoming(id: id, extra: extra) { result in reply(result) }
        }
    }

    func startOutgoing(id: String, label: String?, reply: @escaping Reply) {
        check()
        switch store.admit(id: id) {
        case .sameLive:
            guard let live = store.live(id), live.direction == .outgoing else {
                reply(.failure(.busy))
                return
            }
            // Same id again: only a new label (Docs/PROTOCOL.md §3).
            let add = sessions[id]?.add
            if let label, label != live.label {
                live.label = label
                live.bump()
                // While CallKit starts it, the completion shows the record's label.
                if live.systemUi && add == nil { provider.reportLabel(live.uuid, label: label) }
            }
            if let add { add.join(reply) } else { reply(.success(nil)) }
            return
        case .alreadyEnded:
            reply(.failure(.alreadyEnded))
            return
        case .busy:
            Log.info("start refused: busy")
            reply(.failure(.busy))
            return
        case .new:
            break
        }
        guard let uuid = UUID(uuidString: id) else {
            reply(.failure(.invalidId))
            return
        }
        let r = CallRecord(id: id, uuid: uuid, direction: .outgoing, phase: .dialing, systemUi: true,
                           extra: [:], label: label)
        let add = open(r, reply: reply)
        Log.info("start \(r.tag)")
        add.watchdog = scheduler.after(Self.requestTimeout) { [weak self] in
            // D-17: the app folds a call CallKit never started; CallKit is told too.
            guard let self, add.settle(.failure(.failed("CallKit did not answer the start"))) else { return }
            Log.error("start \(r.tag) timed out")
            guard let cur = self.store.live(id), cur === r else { return }
            self.provider.reportEnded(uuid, reason: .failed)
            self.finish(r, cause: .failed)
        }
        let action = CXStartCallAction(call: uuid, handle: CXHandle(type: .generic, value: config.anonymousLabel))
        action.isVideo = false
        callController.request(action) { [weak self] error in
            guard let self else { return }
            self.queue.async {
                guard let cur = self.store.live(id), cur === r else {
                    // Ended meanwhile (the watchdog's end included): a start
                    // CallKit performed after all has no call left here.
                    if error == nil { self.provider.reportEnded(uuid, reason: .failed) }
                    add.settle(.failure(.alreadyEnded))
                    return
                }
                if self.sessions[id]?.add === add { self.sessions[id]?.add = nil }
                if let error {
                    // D-17: no call without CallKit; the app folds the call.
                    Log.error("start \(r.tag) refused: \(CallKitErrors.describe(error))")
                    self.sessions.removeValue(forKey: id)?.cancelTimers()
                    self.store.remove(id)
                    add.settle(.failure(.failed("CallKit refused the start")))
                    return
                }
                self.provider.reportLabel(uuid, label: r.label ?? self.config.anonymousLabel)
                add.settle(.success(nil))
            }
        }
    }

    func reportConnecting(id: String, reply: @escaping Reply) {
        check()
        guard let r = liveOrFail(id, reply) else { return }
        if r.direction == .outgoing && r.phase == .dialing {
            r.phase = .connecting
            r.bump()
            if r.systemUi { provider.reportStartedConnecting(r.uuid) }
        }
        reply(.success(nil))
    }

    func reportConnected(id: String, reply: @escaping Reply) {
        check()
        guard let r = liveOrFail(id, reply) else { return }
        // States run in order: an incoming call is active only after its answer (Docs/PROTOCOL.md §3).
        if r.direction == .incoming && !r.answered {
            reply(.failure(.failed("not answered")))
            return
        }
        if r.phase != .active {
            r.phase = .active
            r.bump()
            if r.direction == .outgoing && r.systemUi { provider.reportConnected(r.uuid) }
            Log.info("connected \(r.tag)")
        }
        reply(.success(nil))
    }

    func updateLabel(id: String, label: String, reply: @escaping Reply) {
        check()
        guard let r = liveOrFail(id, reply) else { return }
        if label != r.label {
            r.label = label
            r.bump()
            if r.systemUi { provider.reportLabel(r.uuid, label: label) }
        }
        reply(.success(nil))
    }

    func answer(id: String, reply: @escaping Reply) {
        check()
        guard let r = liveOrFail(id, reply) else { return }
        guard r.direction == .incoming else {
            reply(.failure(.failed("not an incoming call")))
            return
        }
        if r.answered {
            reply(.success(nil))
            return
        }
        guard r.systemUi else {
            reply(answerWithoutCallKit(r) ? .success(nil) : .failure(.failed("audio session refused")))
            return
        }
        guard let s = sessions[r.id] else {
            reply(.failure(.alreadyEnded))
            return
        }
        if let pending = s.answer {
            // An answer is on its way: one CallKit request, every caller gets its result.
            pending.join(reply)
            return
        }
        let request = PendingRequest(reply)
        s.answer = request
        request.watchdog = scheduler.after(Self.requestTimeout) {
            // A later perform still answers the call as usual (design §6.4).
            if s.answer === request { s.answer = nil }
            if request.settle(.failure(.platformRefused)) { Log.error("answer \(r.tag) timed out") }
        }
        callController.request(CXAnswerCallAction(call: r.uuid)) { [weak self] error in
            self?.queue.async {
                if s.answer === request { s.answer = nil }
                if let error {
                    Log.error("answer \(r.tag) refused: \(CallKitErrors.describe(error))")
                    request.settle(.failure(.platformRefused))
                } else {
                    request.settle(.success(nil))
                }
            }
        }
    }

    func setMuted(id: String, muted: Bool, reply: @escaping Reply) {
        check()
        guard let r = liveOrFail(id, reply) else { return }
        guard r.systemUi, let s = sessions[r.id] else {
            // No CallKit UI: the record is the mute.
            r.muted = muted
            r.bump()
            hub.post(CallEventWire.muteChanged(r), id: r.id, now: now())
            reply(.success(nil))
            return
        }
        if let pending = s.mute, pending.value == muted {
            // The same value is already on its way: its result, and the record
            // waits for CallKit's perform (X-06, I-13).
            pending.request.join(reply)
            return
        }
        if s.mute == nil && r.muted == muted {
            // Unchanged: one event with the current value (design §5).
            r.bump()
            hub.post(CallEventWire.muteChanged(r), id: r.id, now: now())
            reply(.success(nil))
            return
        }
        // A new value — also one that differs from a request still on its way:
        // the actions run in order, so mute then unmute ends unmuted.
        let request = PendingRequest(reply)
        s.mute = (muted, request)
        let refused = { [weak self] (why: String) in
            guard let self else { return }
            if s.mute?.request === request { s.mute = nil }
            guard request.settle(.failure(.platformRefused)) else { return }
            Log.error("mute \(r.tag) \(why)")
            // The app shows the value the call really has (design §6.4).
            guard let cur = self.store.live(r.id), cur === r else { return }
            r.bump()
            self.hub.post(CallEventWire.muteChanged(r), id: r.id, now: self.now())
        }
        request.watchdog = scheduler.after(Self.requestTimeout) { refused("timed out") }
        callController.request(CXSetMutedCallAction(call: r.uuid, muted: muted)) { [weak self] error in
            self?.queue.async {
                if let error {
                    refused("refused: \(CallKitErrors.describe(error))")
                    return
                }
                if s.mute?.request === request { s.mute = nil }
                request.settle(.success(nil))
            }
        }
    }

    func setSpeaker(id: String, on: Bool, reply: @escaping Reply) {
        check()
        guard let r = liveOrFail(id, reply) else { return }
        do {
            try audio.overrideSpeaker(on)
        } catch {
            Log.error("speaker \(r.tag) refused: \(CallKitErrors.describe(error))")
            reply(.failure(.platformRefused))
            return
        }
        // One event with the route read now, also when nothing changed
        // (design §5); a later route notification sends the change if the
        // system applies it after this read.
        // Event and snapshot carry the same route at the same seq.
        let route = audio.currentRoute() ?? r.route ?? (on ? .speaker : .receiver)
        r.route = route
        r.bump()
        hub.post(CallEventWire.routeChanged(r, route), id: r.id, now: now())
        reply(.success(nil))
    }

    func endCall(id: String, cause: EndCause, reply: @escaping Reply) {
        check()
        guard let r = store.live(id) else {
            if store.tombstone(id) == nil && !store.isRecentlyEnded(id) {
                // An end before the report (design §4.1): a late report of it
                // must not ring.
                store.rememberEnded(id, now: now())
                scheduleExpiry()
            }
            reply(.success(nil))
            return
        }
        guard r.systemUi else {
            finish(r, cause: cause)
            reply(.success(nil))
            return
        }
        if let reason = Self.reportedReason(cause) {
            provider.reportEnded(r.uuid, reason: reason)
            finish(r, cause: cause)
            reply(.success(nil))
            return
        }
        r.pendingEndCause = cause
        let request = PendingRequest(reply)
        // No answer from CallKit, or an error: the call ends here (design §6.4).
        let endHere = { [weak self] (why: String) in
            guard let self else { return }
            if let cur = self.store.live(id), cur === r {
                Log.error("end \(r.tag) \(why)")
                self.provider.reportEnded(r.uuid, reason: .failed)
                self.finish(r, cause: cause)
            }
            request.settle(.success(nil))
        }
        request.watchdog = scheduler.after(Self.requestTimeout) { endHere("timed out") }
        callController.request(CXEndCallAction(call: r.uuid)) { [weak self] error in
            self?.queue.async {
                if request.settled { return }
                if let error {
                    endHere("request failed: \(CallKitErrors.describe(error))")
                } else {
                    request.settle(.success(nil))
                }
            }
        }
    }

    func acknowledge(id: String, kind: AckKind, reply: @escaping Reply) {
        check()
        let outcome = store.acknowledge(id, kind: kind)
        hub.purge(known: store.hasCall, now: now())
        reply(.success(nil))
        if outcome == .endAcknowledged { host?.nativeCallKitEndAcknowledged(callId: id) }
    }

    func calls() -> [[String: Any]] {
        check()
        settleDropped(store.expire(now: now()))
        return store.snapshots()
    }

    func playTone(id: String, tone: CallTone, reply: @escaping Reply) {
        check()
        guard let r = liveOrFail(id, reply) else { return }
        r.tone = tone
        startToneIfReady(r)
        reply(.success(nil))
    }

    func stopTone(id: String, reply: @escaping Reply) {
        check()
        if let r = store.live(id), r.tone != nil {
            r.tone = nil
            stopTone()
        }
        reply(.success(nil))
    }

    // MARK: - CallKit actions (return true to fulfil)

    func performAnswer(_ uuid: UUID) -> Bool {
        check()
        guard let r = store.live(uuid: uuid), r.direction == .incoming else { return false }
        if r.answered { return true }
        configureAudio(r.tag)
        markAnswered(r)
        scheduleFallback(r)
        return true
    }

    func performStart(_ uuid: UUID) -> Bool {
        check()
        guard let r = store.live(uuid: uuid), r.direction == .outgoing else { return false }
        configureAudio(r.tag)
        scheduleFallback(r)
        return true
    }

    func performEnd(_ uuid: UUID) -> Bool {
        check()
        guard let r = store.live(uuid: uuid) else { return true }
        let cause = r.pendingEndCause
            ?? (r.direction == .incoming && !r.answered ? EndCause.declinedByUser : .endedByUser)
        finish(r, cause: cause)
        return true
    }

    func performMute(_ uuid: UUID, muted: Bool) -> Bool {
        check()
        guard let r = store.live(uuid: uuid) else { return false }
        // iOS performs an app-requested mute twice: after the first perform,
        // callservicesd sets audioSessionMuted and commits the same action again
        // (iPhone, iOS 27, 2026-12-19). Nothing changed: no event (PROTOCOL §3).
        guard r.muted != muted else { return true }
        r.muted = muted
        r.bump()
        hub.post(CallEventWire.muteChanged(r), id: r.id, now: now())
        return true
    }

    // MARK: - System callbacks

    func didActivate(_ session: AVAudioSession) {
        check()
        guard let r = store.liveRecords.first(where: needsAudio) else {
            Log.info("didActivate with no call")
            return
        }
        if let s = sessions[r.id] {
            s.fallbackTimer?.cancel()
            s.fallbackTimer = nil
        }
        r.audioActive = true
        r.bump()
        hub.post(CallEventWire.audioActivated(r), id: r.id, now: now())
        // Another call's link still open is closed first; a late didActivate
        // after the fallback is paired too (design §6.3).
        if pairing.activated(id: r.id, session: session) { Log.info("didActivate \(r.tag)") }
        if let route = audio.currentRoute(), route != r.route {
            r.route = route
            r.bump()
            hub.post(CallEventWire.routeChanged(r, route), id: r.id, now: now())
        }
        startToneIfReady(r)
    }

    /// The shared session is off (it names no call): the open link closes. A
    /// call that had only the fallback's enable gets no event, and a live call
    /// that needs audio waits for its session again (design §6.3, X-02).
    func didDeactivate(_ session: AVAudioSession) {
        check()
        Log.info("didDeactivate")
        guard let id = pairing.sessionDeactivated(session: session), let r = store.live(id) else { return }
        if r.audioActive {
            stopTone()
            r.audioActive = false
            r.bump()
            hub.post(CallEventWire.audioDeactivated(r), id: r.id, now: now())
        }
        if needsAudio(r) { scheduleFallback(r) }
    }

    func routeDidChange() {
        check()
        guard let r = store.liveRecord, r.audioActive, let route = audio.currentRoute(), route != r.route else { return }
        r.route = route
        r.bump()
        hub.post(CallEventWire.routeChanged(r, route), id: r.id, now: now())
    }

    func didReset() {
        check()
        let live = store.liveRecords
        Log.error("provider reset, calls \(live.count)")
        for r in live { finish(r, cause: .reset) }
        pairing.closeAll()
        hub.post(CallEventWire.providerReset(count: live.count), id: nil, now: now())
        // The id-less event also leaves the queue after 35 s.
        scheduleExpiry()
    }

    func timedOut(_ uuid: UUID, action: String) {
        check()
        let id = uuid.uuidString.lowercased()
        // A call the app fully handled is not replayed (Docs/PROTOCOL.md §5).
        guard store.hasCall(id) else { return }
        Log.error("action timed out: \(action)")
        hub.post(CallEventWire.actionTimedOut(id: id, action: action), id: id, now: now())
    }

    // MARK: - Push paths (design §6.1)

    /// A second report of a live incoming call — the other path's (the push's
    /// after the app's, or the reverse) — adds the extra entries the record
    /// lacks (Docs/PROTOCOL.md §2). Entries the record has keep their values;
    /// entries that would take it past the limit are not added. A change
    /// bumps seq.
    func mergeExtra(_ r: CallRecord, _ extra: [String: String]) {
        check()
        let missing = extra.filter { r.extra[$0.key] == nil }
        guard !missing.isEmpty, r.extra.count + missing.count <= CallIds.maxExtraEntries else { return }
        r.extra.merge(missing) { current, _ in current }
        r.bump()
    }

    func reportFromPush(id: String, extra: [String: String], done: @escaping () -> Void) {
        check()
        newIncoming(id: id, extra: extra) { _ in done() }
    }

    /// Reports a fresh UUID and ends it at once, without a record or event.
    func reportAndEnd(reason: CXCallEndedReason, done: @escaping () -> Void) {
        check()
        let uuid = UUID()
        let complete = pushCompletion(done)
        provider.reportNewIncomingCall(uuid, label: config.anonymousLabel) { [weak self] error in
            guard let self else { complete(); return }
            self.queue.async {
                if error == nil { self.provider.reportEnded(uuid, reason: reason) }
                complete()
            }
        }
    }

    /// Reports the UUID of a live call again (Apple DTS: meets the obligation
    /// without a second call UI). If CallKit takes it as a new call (the old
    /// one ended meanwhile), that call is ended at once, without an event.
    func reportExisting(_ r: CallRecord, done: @escaping () -> Void) {
        check()
        let done = pushCompletion(done)
        provider.reportNewIncomingCall(r.uuid, label: config.anonymousLabel) { [weak self] error in
            guard let self else { done(); return }
            self.queue.async {
                if error == nil {
                    Log.info("re-report taken as a new call; ended")
                    self.provider.reportEnded(r.uuid, reason: .failed)
                } else if let error, !CallKitErrors.isAlreadyExists(error) {
                    Log.error("re-report: \(CallKitErrors.describe(error))")
                }
                done()
            }
        }
    }

    // MARK: - Internals

    /// A PushKit completion that runs once: when CallKit answered the report, or
    /// after the 10 s watchdog (design §6.4); a late answer still does its state.
    private func pushCompletion(_ done: @escaping () -> Void) -> () -> Void {
        let request = PendingRequest { _ in done() }
        request.watchdog = scheduler.after(Self.requestTimeout) {
            if request.settle(.success(nil)) { Log.error("push report timed out") }
        }
        return { request.settle(.success(nil)) }
    }

    private func newIncoming(id: String, extra: [String: String], done reply: @escaping Reply) {
        guard let uuid = UUID(uuidString: id) else {
            reply(.failure(.invalidId))
            return
        }
        let r = CallRecord(id: id, uuid: uuid, direction: .incoming, phase: .ringing, systemUi: true,
                           extra: extra, label: nil)
        let add = open(r, reply: reply)
        // The record stays: a late result applies as usual, none at all ends it
        // at the ring time (design §6.4). A push's completion goes now.
        add.watchdog = scheduler.after(Self.requestTimeout) {
            // Kept in the session until CallKit answers: a report of the same id
            // meanwhile gets the same refusal, not a success nothing showed.
            if add.settle(.failure(.platformRefused)) { Log.error("report \(r.tag) timed out") }
        }
        let done: Reply = { [weak self] result in
            if self?.sessions[id]?.add === add { self?.sessions[id]?.add = nil }
            add.settle(result)
        }
        startRingTimer(r)
        Log.info("report \(r.tag)")
        let started = now()
        provider.reportNewIncomingCall(uuid, label: config.anonymousLabel) { [weak self] error in
            guard let self else { return }
            self.queue.async {
                let ms = Int(self.now().timeIntervalSince(started) * 1000)
                guard let cur = self.store.live(id), cur === r else {
                    // Ended while the report ran: CallKit missed that end.
                    if error == nil { self.provider.reportEnded(uuid, reason: .remoteEnded) }
                    done(.failure(.alreadyEnded))
                    return
                }
                if let error {
                    Log.error("report \(r.tag) refused (\(ms) ms): \(CallKitErrors.describe(error))")
                    // CallKit never showed it, whatever happens next.
                    r.systemUi = false
                    // Answered before an end below would answer alreadyEnded.
                    done(.failure(.platformRefused))
                    switch CallKitErrors.refusal(error) {
                    case .filtered:
                        // Focus or the block list: the user is not to be disturbed,
                        // so nothing rings in the app either (§15.6).
                        self.finish(r, cause: .unanswered)
                    case .alreadyExists:
                        // CallKit still knows this UUID: an id seen before (I-1).
                        self.finish(r, cause: .failed)
                    case .other:
                        // V3 (design §5), whichever path reported first: the
                        // record stays with no system UI — the app reads the
                        // invite and rings it on its own screen; the ring timer
                        // still ends it as unanswered.
                        r.bump()
                    }
                    return
                }
                Log.info("shown \(r.tag) (\(ms) ms)")
                r.bump()
                self.hub.post(CallEventWire.shown(r), id: r.id, now: self.now())
                done(.success(nil))
            }
        }
    }

    private func liveOrFail(_ id: String, _ reply: Reply) -> CallRecord? {
        if let r = store.live(id) { return r }
        reply(.failure(store.tombstone(id) != nil || store.isRecentlyEnded(id) ? .alreadyEnded : .unknownCall))
        return nil
    }

    /// Inserts a new record with its session; [reply] waits for CallKit's add.
    private func open(_ r: CallRecord, reply: @escaping Reply) -> PendingRequest {
        store.insert(r)
        let s = CallSession()
        let add = PendingRequest(reply)
        s.add = add
        sessions[r.id] = s
        return add
    }

    /// A call whose audio comes from CallKit: answered, or outgoing.
    private func needsAudio(_ r: CallRecord) -> Bool {
        r.systemUi && (r.answered || r.direction == .outgoing)
    }

    private func markAnswered(_ r: CallRecord) {
        r.answered = true
        r.phase = .connecting
        r.pendingAcks.insert(.answered)
        if let s = sessions[r.id] {
            s.ringTimer?.cancel()
            s.ringTimer = nil
        }
        r.bump()
        hub.post(CallEventWire.answered(r), id: r.id, now: now())
        host?.nativeCallKitDidAnswer(callId: r.id)
        Log.info("answered \(r.tag)")
    }

    /// A call CallKit refused to show: the plugin opens the session (no
    /// CallKit call exists, so I-8 does not apply — design §6.3).
    /// False when the session could not be opened: the call ends as failed, a
    /// call with no audio is not left running.
    private func answerWithoutCallKit(_ r: CallRecord) -> Bool {
        markAnswered(r)
        do {
            try audio.configureForCall()
            try audio.setActive(true)
        } catch {
            Log.error("session \(r.tag): \(CallKitErrors.describe(error))")
            finish(r, cause: .failed)
            return false
        }
        r.ownsSession = true
        r.audioActive = true
        r.bump()
        hub.post(CallEventWire.audioActivated(r), id: r.id, now: now())
        pairing.activated(id: r.id, session: audio.session)
        if let route = audio.currentRoute() { r.route = route }
        startToneIfReady(r)
        return true
    }

    private func configureAudio(_ tag: String) {
        do {
            try audio.configureForCall()
        } catch {
            Log.error("category \(tag): \(CallKitErrors.describe(error))")
        }
    }

    private func scheduleFallback(_ r: CallRecord) {
        guard let s = sessions[r.id] else { return }
        s.fallbackTimer?.cancel()
        s.fallbackTimer = scheduler.after(Self.activationFallback) { [weak self] in
            guard let self, let cur = self.store.live(r.id), cur === r else { return }
            s.fallbackTimer = nil
            guard !r.audioActive, !self.pairing.isLinked(r.id) else { return }
            // Another call's link still open (its didDeactivate not yet here) is
            // closed first, never overwritten (design §6.3).
            self.fallbackCount += 1
            self.pairing.enabledWithoutActivation(id: r.id)
            Log.error("didActivate missing after 2 s \(r.tag), audio enabled (count \(self.fallbackCount))")
        }
    }

    private func startRingTimer(_ r: CallRecord) {
        guard let s = sessions[r.id] else { return }
        s.ringTimer = scheduler.after(config.ringSeconds) { [weak self] in
            guard let self, let cur = self.store.live(r.id), cur === r else { return }
            s.ringTimer = nil
            guard !r.answered else { return }
            Log.info("unanswered \(r.tag)")
            if r.systemUi { self.provider.reportEnded(r.uuid, reason: .unanswered) }
            self.finish(r, cause: .unanswered)
        }
    }

    /// Ends a live record once (I-10); its session goes with it. The host
    /// hears of the end first (PROTOCOL §7): a host that keeps the process
    /// running for the app's end handling (a background task) holds it before
    /// a session the plugin owns (V3) goes off — losing the audio could let
    /// iOS suspend a backgrounded app before the task exists — and before the
    /// app can see the end.
    private func finish(_ r: CallRecord, cause: EndCause) {
        guard let cur = store.live(r.id), cur === r else { return }
        host?.nativeCallKitCallDidEnd(callId: r.id)
        if let s = sessions.removeValue(forKey: r.id) {
            s.cancelTimers()
            // Requests still waiting for CallKit: the call is over.
            s.add?.settle(.failure(.alreadyEnded))
            s.answer?.settle(.failure(.alreadyEnded))
            s.mute?.request.settle(.failure(.alreadyEnded))
        }
        if r.tone != nil {
            r.tone = nil
            stopTone()
        }
        // An enable CallKit never activated, or the plugin's own session: no
        // didDeactivate will come for it (design §6.3).
        pairing.callEnded(id: r.id, ownsSession: r.ownsSession)
        if r.ownsSession {
            do {
                try audio.setActive(false)
            } catch {
                Log.error("session off \(r.tag): \(CallKitErrors.describe(error))")
            }
        }
        let t = store.end(r, cause: cause, now: now())
        hub.post(CallEventWire.ended(t), id: t.id, now: now())
        Log.info("ended \(r.tag) \(cause.rawValue)")
        scheduleExpiry()
    }

    private func scheduleExpiry() {
        _ = scheduler.after(CallStore.endedLifetime + 0.1) { [weak self] in
            guard let self else { return }
            self.settleDropped(self.store.expire(now: self.now()))
            self.hub.purge(known: self.store.hasCall, now: self.now())
        }
    }

    /// Ends whose tombstone expired before the app acknowledged them: the
    /// plugin drops them, and the host learns they are settled (PROTOCOL §7) —
    /// a background task held for the app's handling ends with them.
    private func settleDropped(_ ids: [String]) {
        guard !ids.isEmpty else { return }
        Log.info("ends dropped unacknowledged: \(ids.count)")
        for id in ids { host?.nativeCallKitEndAcknowledged(callId: id) }
    }

    private func startToneIfReady(_ r: CallRecord) {
        guard let tone = r.tone, r.audioActive, playingTone != tone else { return }
        playingTone = tone
        tones.play(tone)
    }

    private func stopTone() {
        guard playingTone != nil else { return }
        playingTone = nil
        tones.stop()
    }

    /// Causes CallKit learns from reportCall(endedAt:reason:) (design §4.3).
    static func reportedReason(_ cause: EndCause) -> CXCallEndedReason? {
        switch cause {
        case .remoteEnded: return .remoteEnded
        case .unanswered: return .unanswered
        case .failed: return .failed
        case .answeredElsewhere: return .answeredElsewhere
        case .declinedByUser, .endedByUser, .endedByApp, .reset: return nil
        }
    }
}

/// CXProviderDelegate on the CallStore queue.
final class ProviderDelegateAdapter: NSObject, CXProviderDelegate {
    private let controller: ProviderController

    init(controller: ProviderController) {
        self.controller = controller
    }

    func providerDidReset(_ provider: CXProvider) {
        controller.didReset()
    }

    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        controller.performAnswer(action.callUUID) ? action.fulfill() : action.fail()
    }

    func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        controller.performStart(action.callUUID) ? action.fulfill() : action.fail()
    }

    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        controller.performEnd(action.callUUID) ? action.fulfill() : action.fail()
    }

    func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        controller.performMute(action.callUUID, muted: action.isMuted) ? action.fulfill() : action.fail()
    }

    func provider(_ provider: CXProvider, perform action: CXSetHeldCallAction) {
        // Holding is declared unsupported (design §6.4).
        Log.info("hold refused")
        action.fail()
    }

    func provider(_ provider: CXProvider, perform action: CXPlayDTMFCallAction) {
        action.fail()
    }

    func provider(_ provider: CXProvider, perform action: CXSetGroupCallAction) {
        action.fail()
    }

    func provider(_ provider: CXProvider, timedOutPerforming action: CXAction) {
        guard let call = action as? CXCallAction else { return }
        let name: String
        switch action {
        case is CXAnswerCallAction: name = "answer"
        case is CXEndCallAction: name = "end"
        case is CXStartCallAction: name = "start"
        case is CXSetMutedCallAction: name = "mute"
        default: name = "other"
        }
        controller.timedOut(call.callUUID, action: name)
    }

    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        controller.didActivate(audioSession)
    }

    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        controller.didDeactivate(audioSession)
    }
}
