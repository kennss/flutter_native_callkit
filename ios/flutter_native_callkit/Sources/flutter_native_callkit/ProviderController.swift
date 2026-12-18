//
// @file        ProviderController.swift
// @description Drives CallKit, the audio session hooks and the events for every call (design §4–§6).
//              Everything runs on the CallStore queue, which is also the CXProvider delegate queue and the
//              PKPushRegistry queue. Method-channel calls arrive here through the plugin; system actions
//              arrive through ProviderDelegateAdapter.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18 (second review: the hub keeps a call's events while it has a record or a tombstone;
//              a timed-out action of a handled call is not queued)
//
// @functions
//  - ProviderController.reportIncoming / startOutgoing / reportConnecting / reportConnected / updateLabel /
//    answer / setMuted / setSpeaker / endCall / acknowledge / calls / playTone / stopTone: the Dart API
//  - ProviderController.performAnswer / performStart / performEnd / performMute: CallKit actions (true = fulfil)
//  - ProviderController.didActivate / didDeactivate / routeDidChange / didReset / timedOut: system callbacks
//  - ProviderController.reportFromPush(id:extra:done:): rule 4 of design §6.1 (a new call from a push)
//  - ProviderController.reportAndEnd(reason:done:): report a fresh UUID and end it at once, no event
//  - ProviderController.reportExisting(_:done:): report a live UUID again to meet the PushKit obligation
//  - ProviderDelegateAdapter: CXProviderDelegate → ProviderController
//  - CallKitFailure / Reply: the method-channel error codes and the single reply
//

import AVFoundation
import CallKit
import Foundation

/// A method-channel error (Docs/PROTOCOL.md §1). Messages are fixed texts (I-6).
struct CallKitFailure: Error, Equatable {
    let code: String
    let message: String

    static let invalidId = CallKitFailure(code: "invalidId", message: "invalid argument")
    static let busy = CallKitFailure(code: "busy", message: "another call is alive")
    static let alreadyEnded = CallKitFailure(code: "alreadyEnded", message: "the call has ended")
    static let unknownCall = CallKitFailure(code: "unknownCall", message: "no such call")
    static let platformRefused = CallKitFailure(code: "platformRefused", message: "the system refused the request")
    static let unsupported = CallKitFailure(code: "unsupported", message: "not available on iOS")
    static func failed(_ message: String) -> CallKitFailure { CallKitFailure(code: "failed", message: message) }
}

typealias Reply = (Result<Any?, CallKitFailure>) -> Void

/// Which call the audio session was handed to (design §6.3 pairing rule). Kept
/// apart from the record: CallKit deactivates the session after the call ended.
private struct AudioLink {
    let id: String
    /// The host got .activate.
    var activated: Bool
    /// The host got .enableWithoutActivation.
    var enabledOnly: Bool
}

protocol TonePort: AnyObject {
    func play(_ tone: CallTone)
    func stop()
}

final class ProviderController {
    /// Seconds without didActivate after an answer or start before audio is
    /// enabled anyway (design §6.3).
    static let activationFallback: TimeInterval = 2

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
    private var ringTimers: [String: Cancellable] = [:]
    private var fallbackTimers: [String: Cancellable] = [:]
    private var audioLink: AudioLink?
    /// Replies of answer calls made while one is on its way to CallKit.
    private var answerWaiters: [String: [Reply]] = [:]
    /// Replies of reports of an id whose first report CallKit has not answered.
    private var reportWaiters: [String: [Reply]] = [:]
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
            if store.live(id)?.direction != .incoming {
                // The id is a live outgoing call: not this incoming call.
                reply(.failure(.busy))
            } else if reportWaiters[id] != nil {
                // CallKit has not answered the first report yet: same result for both.
                reportWaiters[id]?.append(reply)
            } else {
                reply(.success(nil))
            }
        case .alreadyEnded:
            reply(.failure(.alreadyEnded))
        case .busy:
            Log.info("report refused: busy")
            reply(.failure(.busy))
        case .new:
            newIncoming(id: id, extra: extra, fromPush: false) { result in reply(result) }
        }
    }

    func startOutgoing(id: String, label: String?, reply: @escaping Reply) {
        check()
        switch store.admit(id: id) {
        case .sameLive:
            reply(store.live(id)?.direction == .outgoing ? .success(nil) : .failure(.busy))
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
                           extra: [:], label: label, now: now())
        store.insert(r)
        Log.info("start \(r.tag)")
        let action = CXStartCallAction(call: uuid, handle: CXHandle(type: .generic, value: config.anonymousLabel))
        action.isVideo = false
        callController.request(action) { [weak self] error in
            guard let self else { return }
            self.queue.async {
                guard let cur = self.store.live(id), cur === r else {
                    reply(.failure(.alreadyEnded))
                    return
                }
                if let error {
                    // D-17: no call without CallKit; the app folds the call.
                    Log.error("start \(r.tag) refused: \(CallKitErrors.describe(error))")
                    self.cancelTimers(id)
                    self.store.remove(id)
                    reply(.failure(.failed("CallKit refused the start")))
                    return
                }
                self.provider.reportLabel(uuid, label: label ?? self.config.anonymousLabel)
                reply(.success(nil))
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
        r.label = label
        if r.systemUi { provider.reportLabel(r.uuid, label: label) }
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
        if answerWaiters[r.id] != nil {
            // An answer is on its way: one CallKit request, every caller gets its result.
            answerWaiters[r.id]?.append(reply)
            return
        }
        answerWaiters[r.id] = [reply]
        callController.request(CXAnswerCallAction(call: r.uuid)) { [weak self] error in
            self?.queue.async {
                guard let self else { return }
                let result: Result<Any?, CallKitFailure>
                if let error {
                    Log.error("answer \(r.tag) refused: \(CallKitErrors.describe(error))")
                    result = .failure(.platformRefused)
                } else {
                    result = .success(nil)
                }
                self.answerWaiters.removeValue(forKey: r.id)?.forEach { $0(result) }
            }
        }
    }

    func setMuted(id: String, muted: Bool, reply: @escaping Reply) {
        check()
        guard let r = liveOrFail(id, reply) else { return }
        // Compared with the value already asked for, so mute then unmute in one
        // tick ends unmuted (the actions run in order).
        if (r.requestedMute ?? r.muted) == muted || !r.systemUi {
            // Unchanged: one event with the current value (design §5). No
            // CallKit UI: the record is the mute.
            r.muted = muted
            r.bump()
            hub.post(CallEventWire.muteChanged(r), id: r.id, now: now())
            reply(.success(nil))
            return
        }
        r.requestedMute = muted
        callController.request(CXSetMutedCallAction(call: r.uuid, muted: muted)) { [weak self] error in
            self?.queue.async {
                if r.requestedMute == muted { r.requestedMute = nil }
                if let error {
                    Log.error("mute \(r.tag) refused: \(CallKitErrors.describe(error))")
                    reply(.failure(.platformRefused))
                } else {
                    reply(.success(nil))
                }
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
        callController.request(CXEndCallAction(call: r.uuid)) { [weak self] error in
            guard let self else { return }
            self.queue.async {
                if let error, let cur = self.store.live(id), cur === r {
                    // CallKit no longer knows the call: end it here.
                    Log.error("end \(r.tag) request failed: \(CallKitErrors.describe(error))")
                    self.provider.reportEnded(r.uuid, reason: .failed)
                    self.finish(r, cause: cause)
                }
                reply(.success(nil))
            }
        }
    }

    func acknowledge(id: String, kind: AckKind, reply: @escaping Reply) {
        check()
        store.acknowledge(id, kind: kind)
        hub.purge(known: store.hasCall, now: now())
        reply(.success(nil))
    }

    func calls() -> [[String: Any]] {
        check()
        store.expire(now: now())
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
        r.muted = muted
        r.bump()
        hub.post(CallEventWire.muteChanged(r), id: r.id, now: now())
        return true
    }

    // MARK: - System callbacks

    func didActivate(_ session: AVAudioSession) {
        check()
        guard let r = store.liveRecords.first(where: { $0.systemUi && ($0.answered || $0.direction == .outgoing) }) else {
            Log.info("didActivate with no call")
            return
        }
        fallbackTimers.removeValue(forKey: r.id)?.cancel()
        r.audioActive = true
        r.bump()
        hub.post(CallEventWire.audioActivated(r), id: r.id, now: now())
        if var link = audioLink, link.id == r.id {
            if !link.activated {
                // Late didActivate after the fallback (design §6.3).
                link.activated = true
                audioLink = link
                host?.nativeCallKitAudio(.activate(session), callId: r.id)
                Log.info("didActivate late \(r.tag)")
            }
        } else {
            // A link of another call that never got its pair is closed first:
            // every step the host got is undone exactly once (design §6.3).
            if let stale = audioLink { closeLink(stale) }
            audioLink = AudioLink(id: r.id, activated: true, enabledOnly: false)
            host?.nativeCallKitAudio(.activate(session), callId: r.id)
            Log.info("didActivate \(r.tag)")
        }
        if let route = audio.currentRoute(), route != r.route {
            r.route = route
            r.bump()
            hub.post(CallEventWire.routeChanged(r, route), id: r.id, now: now())
        }
        startToneIfReady(r)
    }

    func didDeactivate(_ session: AVAudioSession) {
        check()
        stopTone()
        if let link = audioLink {
            audioLink = nil
            closeLink(link, session: session)
            if let r = store.live(link.id) {
                r.audioActive = false
                r.bump()
                hub.post(CallEventWire.audioDeactivated(r), id: r.id, now: now())
            }
        }
        Log.info("didDeactivate")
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
        if let link = audioLink {
            audioLink = nil
            closeLink(link)
        }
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

    func reportFromPush(id: String, extra: [String: String], done: @escaping () -> Void) {
        check()
        newIncoming(id: id, extra: extra, fromPush: true) { _ in done() }
    }

    /// Reports a fresh UUID and ends it at once, without a record or event.
    func reportAndEnd(reason: CXCallEndedReason, done: @escaping () -> Void) {
        check()
        let uuid = UUID()
        provider.reportNewIncomingCall(uuid, label: config.anonymousLabel) { [weak self] error in
            guard let self else { done(); return }
            self.queue.async {
                if error == nil { self.provider.reportEnded(uuid, reason: reason) }
                done()
            }
        }
    }

    /// Reports the UUID of a live call again (Apple DTS: meets the obligation
    /// without a second call UI). If CallKit takes it as a new call (the old
    /// one ended meanwhile), that call is ended at once, without an event.
    func reportExisting(_ r: CallRecord, done: @escaping () -> Void) {
        check()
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

    private func newIncoming(id: String, extra: [String: String], fromPush: Bool, done reply: @escaping Reply) {
        guard let uuid = UUID(uuidString: id) else {
            reply(.failure(.invalidId))
            return
        }
        reportWaiters[id] = []
        let done: Reply = { [weak self] result in
            reply(result)
            self?.reportWaiters.removeValue(forKey: id)?.forEach { $0(result) }
        }
        let r = CallRecord(id: id, uuid: uuid, direction: .incoming, phase: .ringing, systemUi: true,
                           extra: extra, label: nil, now: now())
        store.insert(r)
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
                    switch CallKitErrors.refusal(error) {
                    case .filtered:
                        // Focus or the block list: the user is not to be disturbed,
                        // so nothing rings in the app either (§15.6).
                        self.finish(r, cause: .unanswered)
                    case .alreadyExists:
                        // CallKit still knows this UUID: an id seen before (I-1).
                        self.finish(r, cause: .failed)
                    case .other where fromPush:
                        // No app code asked for this call: nobody would ring it.
                        self.finish(r, cause: .failed)
                    case .other:
                        // V3 (design §5): the record stays, with no system UI.
                        r.bump()
                    }
                    done(.failure(.platformRefused))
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

    private func markAnswered(_ r: CallRecord) {
        r.answered = true
        r.phase = .connecting
        r.pendingAcks.insert(.answered)
        ringTimers.removeValue(forKey: r.id)?.cancel()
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
        audioLink = AudioLink(id: r.id, activated: true, enabledOnly: false)
        host?.nativeCallKitAudio(.activate(audio.session), callId: r.id)
        if let route = audio.currentRoute() { r.route = route }
        startToneIfReady(r)
        return true
    }

    /// Undoes the step the host got for [link]: deactivate after activate,
    /// disable after an enable without activation (design §6.3).
    private func closeLink(_ link: AudioLink, session: AVAudioSession? = nil) {
        if link.activated {
            host?.nativeCallKitAudio(.deactivate(session ?? audio.session), callId: link.id)
        } else if link.enabledOnly {
            host?.nativeCallKitAudio(.disableWithoutDeactivation, callId: link.id)
        }
    }

    private func configureAudio(_ tag: String) {
        do {
            try audio.configureForCall()
        } catch {
            Log.error("category \(tag): \(CallKitErrors.describe(error))")
        }
    }

    private func scheduleFallback(_ r: CallRecord) {
        fallbackTimers[r.id]?.cancel()
        fallbackTimers[r.id] = scheduler.after(Self.activationFallback) { [weak self] in
            guard let self, let cur = self.store.live(r.id), cur === r else { return }
            self.fallbackTimers[r.id] = nil
            guard !r.audioActive, self.audioLink?.id != r.id else { return }
            // Another call's link still open (its didDeactivate not yet here) is
            // closed first, never overwritten (design §6.3).
            if let stale = self.audioLink { self.closeLink(stale) }
            self.fallbackCount += 1
            self.audioLink = AudioLink(id: r.id, activated: false, enabledOnly: true)
            self.host?.nativeCallKitAudio(.enableWithoutActivation, callId: r.id)
            Log.error("didActivate missing after 2 s \(r.tag), audio enabled (count \(self.fallbackCount))")
        }
    }

    private func startRingTimer(_ r: CallRecord) {
        ringTimers[r.id] = scheduler.after(config.ringSeconds) { [weak self] in
            guard let self, let cur = self.store.live(r.id), cur === r else { return }
            self.ringTimers[r.id] = nil
            guard !r.answered else { return }
            Log.info("unanswered \(r.tag)")
            if r.systemUi { self.provider.reportEnded(r.uuid, reason: .unanswered) }
            self.finish(r, cause: .unanswered)
        }
    }

    private func cancelTimers(_ id: String) {
        ringTimers.removeValue(forKey: id)?.cancel()
        fallbackTimers.removeValue(forKey: id)?.cancel()
    }

    private func finish(_ r: CallRecord, cause: EndCause) {
        cancelTimers(r.id)
        if r.tone != nil {
            r.tone = nil
            stopTone()
        }
        if let link = audioLink, link.id == r.id, !link.activated {
            // Enabled without CallKit's activation: no didDeactivate will come
            // for a session CallKit never activated (design §6.3).
            audioLink = nil
            closeLink(link)
        }
        if r.ownsSession {
            if let link = audioLink, link.id == r.id {
                audioLink = nil
                closeLink(link)
            }
            do {
                try audio.setActive(false)
            } catch {
                Log.error("session off \(r.tag): \(CallKitErrors.describe(error))")
            }
        }
        let t = store.end(r, cause: cause, now: now())
        hub.post(CallEventWire.ended(t), id: t.id, now: now())
        host?.nativeCallKitCallDidEnd(callId: r.id)
        Log.info("ended \(r.tag) \(cause.rawValue)")
        scheduleExpiry()
    }

    private func scheduleExpiry() {
        _ = scheduler.after(CallStore.endedLifetime + 0.1) { [weak self] in
            guard let self else { return }
            self.store.expire(now: self.now())
            self.hub.purge(known: self.store.hasCall, now: self.now())
        }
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
