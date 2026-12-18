//
// @file        S12ProbeApp.swift
// @description Throw-away device probe for design test S-12: does a CallKit
//              incoming call reported while the app is in the foreground play
//              the system ringtone, and which of two app-side conditions
//              silences it? (1) the app activates AVAudioSession
//              (playAndRecord + voiceChat + setActive(true)) before and after
//              reportNewIncomingCall, as flutter_callkit_incoming a609895 does
//              (configureAudioSession at P:350/353); (2) the provider's
//              ringtoneSound names a file that is not in the bundle
//              ("system_ringtone_default", P:635-637). No server, no push.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18
//
// @functions
//  - ProbeController.run(arm:delay:): reports one incoming call for an arm
//  - ProbeController.activateLikeFork(): the fork's configureAudioSession body
//  - provider delegate: fulfils answer/end, logs didActivate/didDeactivate
//
// Notes: every log line is os_log "%{public}@" with the prefix "S12PROBE" so
// `log collect` output can be filtered. Calls end themselves after 10 s
// (reported as unanswered). Nothing is stored.
//

import SwiftUI
import CallKit
import AVFoundation
import os

private let probeLog = OSLog(subsystem: "com.calidalab.nativecallkit.s12probe", category: "S12")

func plog(_ s: String) {
    os_log("S12PROBE %{public}@", log: probeLog, type: .default, s)
}

enum Arm: Int, CaseIterable, Identifiable {
    case clean = 1          // no session touch, default ringtone
    case activate = 2       // fork session activation, default ringtone
    case bogusTone = 3      // no session touch, ringtoneSound = missing file
    case production = 4     // both, as SnowChat 1029 does today
    var id: Int { rawValue }
    var title: String {
        switch self {
        case .clean: return "1 clean"
        case .activate: return "2 setActive before/after report"
        case .bogusTone: return "3 ringtoneSound missing file"
        case .production: return "4 both (= SnowChat today)"
        }
    }
}

final class ProbeController: NSObject, ObservableObject, CXProviderDelegate {
    @Published var status = "idle"
    private var provider: CXProvider?
    private var endTimer: DispatchWorkItem?
    private var bgTask: UIBackgroundTaskIdentifier = .invalid

    private func makeProvider(bogusTone: Bool) -> CXProvider {
        let c = CXProviderConfiguration()
        c.supportsVideo = false
        c.maximumCallGroups = 1
        c.maximumCallsPerCallGroup = 1
        c.includesCallsInRecents = false
        c.supportedHandleTypes = [.generic]
        if bogusTone { c.ringtoneSound = "system_ringtone_default" }
        let p = CXProvider(configuration: c)
        p.setDelegate(self, queue: nil)
        return p
    }

    // Body of the fork's configureAudioSession() with SnowChat's parameters.
    func activateLikeFork(_ tag: String) {
        let s = AVAudioSession.sharedInstance()
        do {
            try s.setCategory(.playAndRecord, options: [.allowBluetoothA2DP, .duckOthers, .allowBluetooth])
            try s.setMode(.voiceChat)
            try s.setActive(true)
            try s.setPreferredSampleRate(44100.0)
            try s.setPreferredIOBufferDuration(0.005)
            plog("\(tag) setActive(true) OK category=\(s.category.rawValue) mode=\(s.mode.rawValue)")
        } catch {
            plog("\(tag) setActive(true) FAILED \((error as NSError).code)")
        }
    }

    func run(arm: Arm, delay: Double) {
        status = "arm \(arm.rawValue) in \(Int(delay)) s"
        if delay > 0 {
            bgTask = UIApplication.shared.beginBackgroundTask { [weak self] in
                guard let self else { return }
                UIApplication.shared.endBackgroundTask(self.bgTask); self.bgTask = .invalid
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) { self.report(arm: arm) }
    }

    private func report(arm: Arm) {
        let appState = UIApplication.shared.applicationState.rawValue  // 0 active, 1 inactive, 2 background
        let bogus = (arm == .bogusTone || arm == .production)
        let activate = (arm == .activate || arm == .production)
        provider?.invalidate()
        provider = makeProvider(bogusTone: bogus)
        let uuid = UUID()
        let update = CXCallUpdate()
        update.remoteHandle = CXHandle(type: .generic, value: "")
        update.localizedCallerName = "S12 arm \(arm.rawValue)"
        update.hasVideo = false
        update.supportsHolding = false
        update.supportsDTMF = false
        update.supportsGrouping = false
        update.supportsUngrouping = false
        plog("arm=\(arm.rawValue) appState=\(appState) report begin otherAudio=\(AVAudioSession.sharedInstance().isOtherAudioPlaying)")
        if activate { activateLikeFork("arm=\(arm.rawValue) pre-report") }
        provider?.reportNewIncomingCall(with: uuid, update: update) { [weak self] error in
            guard let self else { return }
            if let error {
                plog("arm=\(arm.rawValue) report error \((error as NSError).code)")
                DispatchQueue.main.async { self.status = "report error" }
                return
            }
            plog("arm=\(arm.rawValue) report OK")
            if activate { self.activateLikeFork("arm=\(arm.rawValue) post-report") }
            DispatchQueue.main.async { self.status = "arm \(arm.rawValue) ringing — listen" }
            let work = DispatchWorkItem { [weak self] in
                self?.provider?.reportCall(with: uuid, endedAt: Date(), reason: .unanswered)
                plog("arm=\(arm.rawValue) auto-ended")
                self?.cleanup()
            }
            self.endTimer = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 10, execute: work)
        }
    }

    private func cleanup() {
        endTimer?.cancel(); endTimer = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        if bgTask != .invalid { UIApplication.shared.endBackgroundTask(bgTask); bgTask = .invalid }
        DispatchQueue.main.async { self.status = "idle" }
    }

    func providerDidReset(_ provider: CXProvider) { plog("providerDidReset") }
    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        plog("answer"); action.fulfill()
        provider.reportCall(with: action.callUUID, endedAt: Date(), reason: .remoteEnded)
        cleanup()
    }
    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        plog("end by user"); action.fulfill(); cleanup()
    }
    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) { plog("didActivate") }
    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) { plog("didDeactivate") }
}

@main
struct S12ProbeApp: App {
    @StateObject private var probe = ProbeController()
    var body: some Scene {
        WindowGroup {
            VStack(spacing: 14) {
                Text("S-12 probe").font(.title2)
                Text(probe.status).font(.footnote).foregroundStyle(.secondary)
                ForEach(Arm.allCases) { arm in
                    HStack {
                        Button(arm.title) { probe.run(arm: arm, delay: 0) }
                            .buttonStyle(.borderedProminent)
                        Button("+5 s") { probe.run(arm: arm, delay: 5) }
                            .buttonStyle(.bordered)
                    }
                }
                Text("Ring switch ON, volume up. '+5 s': lock the phone after tapping.")
                    .font(.footnote).multilineTextAlignment(.center).padding(.top)
            }.padding()
        }
    }
}
