//
// @file        ProbeCore.swift
// @description Throw-away device probe for design tests S-6 and S-9c of
//              flutter_native_callkit (design 2026-12-18 §11). S-6: CallKit +
//              RTCAudioSession.useManualAudio + flutter_webrtc 1.4.1 — who
//              calls AVAudioSession.setActive and when, silence before
//              didActivate, the three teardown orders, speaker switching, the
//              2 s missing-didActivate fallback. S-9c: reporting a UUID that
//              CallKit already has (live or just ended), and whether such a
//              report fulfils the PushKit obligation.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18
//
// @functions
//  - ProbeCore.speakerNative: AVAudioSession.overrideOutputAudioPort without setActive
//  - ProbeCore.start(): provider, PushKit registry, manual audio, setActive tracer
//  - ProbeCore.handle(call:result:): Dart MethodChannel entry points
//  - provider delegate: answer / start / end actions, didActivate, didDeactivate
//  - pushRegistry delegate: VoIP token, push modes for S-9c
//  - AVAudioSession.probe_setActive*: swizzled setActive that logs its caller
//
// Notes: every line goes to os_log "%{public}@" with the prefix "AUDPROBE".
// This is a probe, not product code: it logs ids and tokens of its own test
// calls on purpose. Nothing is stored except the probe's VoIP token in
// Documents/voip_token.txt so the Mac can read it with devicectl.
//

import AVFoundation
import CallKit
import Flutter
import PushKit
import UIKit
import WebRTC
import os

final class ProbeCore: NSObject, CXProviderDelegate, PKPushRegistryDelegate, FlutterStreamHandler {
    static let shared = ProbeCore()

    private let osLog = OSLog(subsystem: "com.calidalab.nativecallkit.audioprobe", category: "probe")
    private var provider: CXProvider!
    private let controller = CXCallController()
    private var registry: PKPushRegistry?
    private var sink: FlutterEventSink?
    private var pendingEvents: [String] = []

    /// 0 = apply didActivate normally; 1 = hold didActivate, fallback at 2 s,
    /// apply the held didActivate late; 2 = never apply didActivate (fallback only).
    private var skipMode = 0
    private var liveId: UUID?
    private var fulfilledAt: Date?
    private var heldActivation: AVAudioSession?

    // MARK: - start

    func start() {
        AVAudioSession.probeInstallTracer { [weak self] line in self?.log(line) }
        let rtc = RTCAudioSession.sharedInstance()
        rtc.useManualAudio = true
        rtc.isAudioEnabled = false
        let c = CXProviderConfiguration()
        c.supportsVideo = false
        c.maximumCallGroups = 1
        c.maximumCallsPerCallGroup = 1
        c.includesCallsInRecents = false
        c.supportedHandleTypes = [.generic]
        provider = CXProvider(configuration: c)
        provider.setDelegate(self, queue: nil)
        let r = PKPushRegistry(queue: .main)
        r.delegate = self
        r.desiredPushTypes = [.voIP]
        registry = r
        NotificationCenter.default.addObserver(self, selector: #selector(routeChanged(_:)),
                                               name: AVAudioSession.routeChangeNotification, object: nil)
        log("start useManualAudio=1 appState=\(UIApplication.shared.applicationState.rawValue)")
    }

    // MARK: - logging and events

    func log(_ s: String) {
        os_log("AUDPROBE %{public}@", log: osLog, type: .default, s)
        emit("log:" + s)
    }

    private func emit(_ e: String) {
        DispatchQueue.main.async {
            if let sink = self.sink { sink(e) } else {
                self.pendingEvents.append(e)
                if self.pendingEvents.count > 200 { self.pendingEvents.removeFirst() }
            }
        }
    }

    func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        sink = events
        let backlog = pendingEvents
        pendingEvents.removeAll()
        backlog.forEach { events($0) }
        return nil
    }

    func onCancel(withArguments arguments: Any?) -> FlutterError? {
        sink = nil
        return nil
    }

    func liveCallCount() -> Int {
        controller.callObserver.calls.filter { !$0.hasEnded }.count
    }

    func stateLine() -> String {
        let s = AVAudioSession.sharedInstance()
        let rtc = RTCAudioSession.sharedInstance()
        var count = "?"
        if rtc.responds(to: NSSelectorFromString("activationCount")) {
            count = "\(rtc.value(forKey: "activationCount") ?? "?")"
        }
        let outs = s.currentRoute.outputs.map { $0.portType.rawValue }.joined(separator: ",")
        return "rtcActive=\(rtc.isActive ? 1 : 0) enabled=\(rtc.isAudioEnabled ? 1 : 0) count=\(count) cat=\(s.category.rawValue.replacingOccurrences(of: "AVAudioSessionCategory", with: "")) mode=\(s.mode.rawValue.replacingOccurrences(of: "AVAudioSessionMode", with: "")) out=\(outs) callkitLive=\(liveCallCount())"
    }

    private func sinceFulfil() -> String {
        guard let t = fulfilledAt else { return "-" }
        return "\(Int(Date().timeIntervalSince(t) * 1000))ms"
    }

    // MARK: - Dart entry points

    func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        switch call.method {
        case "log":
            os_log("AUDPROBE %{public}@", log: osLog, type: .default, (call.arguments as? String) ?? "")
            result(nil)
        case "state":
            result(stateLine())
        case "setSkipMode":
            skipMode = (call.arguments as? Int) ?? 0
            log("skipMode=\(skipMode)")
            result(nil)
        case "setAudioEnabled":
            let on = (call.arguments as? Bool) ?? false
            RTCAudioSession.sharedInstance().isAudioEnabled = on
            log("isAudioEnabled=\(on ? 1 : 0) by Dart " + stateLine())
            result(nil)
        case "reportIncoming":
            let id = UUID()
            report(id, label: "Audio probe") { err in
                if err == nil { self.liveId = id }
                result(err == nil ? id.uuidString : nil)
            }
        case "startOutgoing":
            let id = UUID()
            let action = CXStartCallAction(call: id, handle: CXHandle(type: .generic, value: "probe"))
            controller.request(CXTransaction(action: action)) { err in
                if let err {
                    self.log("startOutgoing request error \((err as NSError).code)")
                    result(nil)
                } else {
                    self.liveId = id
                    self.log("startOutgoing request OK")
                    result(id.uuidString)
                }
            }
        case "reportConnected":
            if let s = call.arguments as? String, let id = UUID(uuidString: s) {
                provider.reportOutgoingCall(with: id, connectedAt: Date())
                log("reportOutgoing connectedAt")
            }
            result(nil)
        case "endCall":
            guard let s = call.arguments as? String, let id = UUID(uuidString: s) else { result(nil); return }
            log("endCall request " + stateLine())
            controller.request(CXTransaction(action: CXEndCallAction(call: id))) { err in
                if let err { self.log("endCall request error \((err as NSError).code)") }
                result(nil)
            }
        case "speakerNative":
            let on = (call.arguments as? Bool) ?? false
            log("overrideOutputAudioPort(\(on ? "speaker" : "none")) before " + stateLine())
            do {
                try AVAudioSession.sharedInstance().overrideOutputAudioPort(on ? .speaker : .none)
                log("overrideOutputAudioPort ok")
            } catch {
                log("overrideOutputAudioPort FAILED \((error as NSError).code)")
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
                self.log("overrideOutputAudioPort +0.6s " + self.stateLine())
            }
            result(nil)
        case "s9cSameTwice":
            s9cSameTwice()
            result(nil)
        case "s9cEndedRereport":
            s9cEndedRereport()
            result(nil)
        case "voipToken":
            result(registry?.pushToken(for: .voIP).map { Self.hex($0) })
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    // MARK: - reporting helpers

    private func update(_ label: String) -> CXCallUpdate {
        let u = CXCallUpdate()
        u.remoteHandle = CXHandle(type: .generic, value: "")
        u.localizedCallerName = label
        u.hasVideo = false
        u.supportsHolding = false
        u.supportsDTMF = false
        u.supportsGrouping = false
        u.supportsUngrouping = false
        return u
    }

    private func report(_ id: UUID, label: String, done: @escaping (Error?) -> Void) {
        let t0 = Date()
        provider.reportNewIncomingCall(with: id, update: update(label)) { err in
            let ms = Int(Date().timeIntervalSince(t0) * 1000)
            if let err {
                let e = err as NSError
                self.log("REPORT \(label) id=\(id.uuidString.prefix(8)) error domain=\(e.domain) code=\(e.code) (\(ms)ms)")
            } else {
                self.log("REPORT \(label) id=\(id.uuidString.prefix(8)) OK (\(ms)ms)")
            }
            done(err)
        }
    }

    private func endLater(_ id: UUID, after s: Double, reason: CXCallEndedReason = .remoteEnded) {
        DispatchQueue.main.asyncAfter(deadline: .now() + s) {
            self.provider.reportCall(with: id, endedAt: Date(), reason: reason)
            if self.liveId == id { self.liveId = nil }
            self.log("auto-ended id=\(id.uuidString.prefix(8))")
        }
    }

    // MARK: - S-9c local

    private func s9cSameTwice() {
        let id = UUID()
        report(id, label: "9c same 1st") { err in
            guard err == nil else { return }
            self.liveId = id
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                self.report(id, label: "9c same 2nd") { _ in }
            }
            self.endLater(id, after: 8)
        }
    }

    private func s9cEndedRereport() {
        let id = UUID()
        report(id, label: "9c ended 1st") { err in
            guard err == nil else { return }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                self.provider.reportCall(with: id, endedAt: Date(), reason: .remoteEnded)
                self.log("9c ended: reported ended id=\(id.uuidString.prefix(8))")
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                    self.report(id, label: "9c ended re-report") { err2 in
                        if err2 == nil { self.endLater(id, after: 5) }
                    }
                }
            }
        }
    }

    // MARK: - CXProviderDelegate

    func providerDidReset(_ provider: CXProvider) {
        log("providerDidReset")
        liveId = nil
    }

    private func configureCategory(_ tag: String) {
        do {
            try AVAudioSession.sharedInstance().setCategory(.playAndRecord, mode: .voiceChat,
                                                            options: [.allowBluetooth, .allowBluetoothA2DP])
            log("\(tag): category set " + stateLine())
        } catch {
            log("\(tag): category FAILED \((error as NSError).code)")
        }
    }

    private func scheduleFallback() {
        guard skipMode != 0 else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) {
            let rtc = RTCAudioSession.sharedInstance()
            if !rtc.isAudioEnabled {
                rtc.isAudioEnabled = true
                self.log("FALLBACK isAudioEnabled=1 at \(self.sinceFulfil()) " + self.stateLine())
            }
        }
    }

    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        configureCategory("answer")
        fulfilledAt = Date()
        action.fulfill()
        log("answer fulfilled " + stateLine())
        emit("answered:" + action.callUUID.uuidString)
        scheduleFallback()
    }

    func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        configureCategory("start")
        fulfilledAt = Date()
        action.fulfill()
        provider.reportOutgoingCall(with: action.callUUID, startedConnectingAt: Date())
        log("start fulfilled " + stateLine())
        emit("started:" + action.callUUID.uuidString)
        scheduleFallback()
    }

    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        action.fulfill()
        if liveId == action.callUUID { liveId = nil }
        log("end action fulfilled " + stateLine())
        emit("ended:" + action.callUUID.uuidString)
    }

    func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        action.fulfill()
        log("muted=\(action.isMuted ? 1 : 0)")
    }

    func provider(_ provider: CXProvider, timedOutPerforming action: CXAction) {
        log("timedOutPerforming \(type(of: action))")
    }

    private func applyActivation(_ s: AVAudioSession, _ tag: String) {
        let rtc = RTCAudioSession.sharedInstance()
        rtc.audioSessionDidActivate(s)
        rtc.isAudioEnabled = true
        log("\(tag) applied at \(sinceFulfil()) " + stateLine())
        emit("activated")
    }

    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        log("didActivate at \(sinceFulfil()) " + stateLine())
        switch skipMode {
        case 1:
            heldActivation = audioSession
            log("didActivate HELD (simulated missing)")
            DispatchQueue.main.asyncAfter(deadline: .now() + 3.5) {
                if let s = self.heldActivation {
                    self.heldActivation = nil
                    self.applyActivation(s, "LATE didActivate")
                }
            }
        case 2:
            log("didActivate IGNORED (simulated missing)")
        default:
            applyActivation(audioSession, "didActivate")
        }
    }

    @objc func routeChanged(_ n: Notification) {
        let reason = (n.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt) ?? 0
        log("routeChange reason=\(reason) " + stateLine())
    }

    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        heldActivation = nil
        let rtc = RTCAudioSession.sharedInstance()
        rtc.audioSessionDidDeactivate(audioSession)
        rtc.isAudioEnabled = false
        log("didDeactivate " + stateLine())
        emit("deactivated")
    }

    // MARK: - PushKit (S-9c)

    static func hex(_ d: Data) -> String { d.map { String(format: "%02x", $0) }.joined() }

    func pushRegistry(_ registry: PKPushRegistry, didUpdate pushCredentials: PKPushCredentials, for type: PKPushType) {
        let token = Self.hex(pushCredentials.token)
        log("VOIPTOKEN \(token)")
        if let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            try? token.write(to: dir.appendingPathComponent("voip_token.txt"), atomically: true, encoding: .utf8)
        }
    }

    func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {
        log("VOIPTOKEN invalidated")
    }

    // iOS 26.4+: the system calls this variant (with mustReport) instead of the old one.
    @available(iOS 26.4, *)
    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingVoIPPushWith payload: PKPushPayload,
                      metadata: PKVoIPPushMetadata, withCompletionHandler completion: @escaping () -> Void) {
        handlePush(payload, must: metadata.mustReport ? "1" : "0", via: "metadata", completion: completion)
    }

    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload,
                      for type: PKPushType, completion: @escaping () -> Void) {
        handlePush(payload, must: "n/a", via: "legacy", completion: completion)
    }

    private func handlePush(_ payload: PKPushPayload, must: String, via: String, completion: @escaping () -> Void) {
        let mode = (payload.dictionaryPayload["mode"] as? String) ?? "fresh"
        log("PUSH via=\(via) mode=\(mode) mustReport=\(must) appState=\(UIApplication.shared.applicationState.rawValue) live=\(liveId.map { String($0.uuidString.prefix(8)) } ?? "-") callkitLive=\(liveCallCount())")
        switch mode {
        case "fresh-keep":
            let id = UUID()
            report(id, label: "push fresh-keep") { err in
                if err == nil { self.liveId = id; self.endLater(id, after: 40) }
                completion()
            }
        case "sameLive":
            guard let live = liveId else {
                log("sameLive with no live call: reporting fresh to stay within the rules")
                let id = UUID()
                report(id, label: "push sameLive-fallback") { err in
                    if err == nil { self.endLater(id, after: 3) }
                    completion()
                }
                return
            }
            report(live, label: "push sameLive") { _ in completion() }
        case "newWhileLive":
            let id = UUID()
            report(id, label: "push newWhileLive") { err in
                if err == nil { self.endLater(id, after: 3) }
                completion()
            }
        case "endedId":
            let id = UUID()
            report(id, label: "push endedId") { err in
                if err == nil {
                    self.provider.reportCall(with: id, endedAt: Date(), reason: .remoteEnded)
                    self.log("endedId: ended at once")
                }
                completion()
            }
        case "none":
            log("PUSH none: NOT reporting (control for the termination signature)")
            completion()
        default:
            let id = UUID()
            report(id, label: "push fresh") { err in
                if err == nil { self.endLater(id, after: 6) }
                completion()
            }
        }
    }
}

// MARK: - setActive tracer

private var probeTraceSink: ((String) -> Void)?

extension AVAudioSession {
    static func probeInstallTracer(_ sink: @escaping (String) -> Void) {
        probeTraceSink = sink
        let pairs = [("setActive:error:", "probe_setActive:error:"),
                     ("setActive:withOptions:error:", "probe_setActive:withOptions:error:")]
        for (orig, repl) in pairs {
            guard let m1 = class_getInstanceMethod(AVAudioSession.self, NSSelectorFromString(orig)),
                  let m2 = class_getInstanceMethod(AVAudioSession.self, NSSelectorFromString(repl)) else {
                sink("tracer: cannot swizzle \(orig)")
                continue
            }
            method_exchangeImplementations(m1, m2)
        }
        sink("tracer installed")
    }

    private static func probeCallers() -> String {
        Thread.callStackSymbols.dropFirst(2).prefix(7).map { line -> String in
            let parts = line.split(separator: " ", omittingEmptySubsequences: true)
            guard parts.count > 3 else { return String(line) }
            return "\(parts[1]):" + parts[3...].joined(separator: " ").components(separatedBy: " + ").first!
        }.joined(separator: " < ")
    }

    private static func probeTrace(_ active: Bool, _ opts: UInt, _ err: Error?) {
        let live = ProbeCore.shared.liveCallCount()
        let flag = live > 0 ? "UNDER_CALLKIT" : "no-callkit"
        let res = err.map { "FAILED code=\(($0 as NSError).code)" } ?? "ok"
        probeTraceSink?("SETACTIVE active=\(active ? 1 : 0) opts=\(opts) \(res) \(flag) callers: \(probeCallers())")
    }

    @objc(probe_setActive:error:)
    func probe_setActive(_ active: Bool) throws {
        do {
            try probe_setActive(active)
            AVAudioSession.probeTrace(active, 0, nil)
        } catch {
            AVAudioSession.probeTrace(active, 0, error)
            throw error
        }
    }

    @objc(probe_setActive:withOptions:error:)
    func probe_setActive(_ active: Bool, withOptions options: AVAudioSession.SetActiveOptions) throws {
        do {
            try probe_setActive(active, withOptions: options)
            AVAudioSession.probeTrace(active, options.rawValue, nil)
        } catch {
            AVAudioSession.probeTrace(active, options.rawValue, error)
            throw error
        }
    }
}
