//
// @file        SystemPorts.swift
// @description The system services the plugin drives, behind protocols so XCTest can replace them:
//              CXProvider (reports), CXCallController (requests), AVAudioSession (category, speaker,
//              route, and setActive only for a call with no CallKit UI), and timers.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-19 (design 8th L-1: the audio session preferences come from the configuration)
//
// @functions
//  - ProviderPort / CallKitProvider: reportNewIncomingCall, reportCall(endedAt:), outgoing progress, updates
//  - ControllerPort / CallKitController: CXCallController.request of one action
//  - AudioSessionPort / SystemAudioSession: configureForCall, setActive (systemUi == false only, I-8),
//    overrideSpeaker, currentRoute (port types only, never names — I-6)
//  - SchedulerPort / QueueScheduler: cancellable timers on the CallStore queue
//  - CallKitErrors.isAlreadyExists(_:): CXErrorCodeIncomingCallError.callUUIDAlreadyExists
//

import AVFoundation
import CallKit
import Foundation

protocol ProviderPort: AnyObject {
    func reportNewIncomingCall(_ uuid: UUID, label: String, completion: @escaping (Error?) -> Void)
    func reportEnded(_ uuid: UUID, reason: CXCallEndedReason)
    func reportStartedConnecting(_ uuid: UUID)
    func reportConnected(_ uuid: UUID)
    func reportLabel(_ uuid: UUID, label: String)
}

protocol ControllerPort: AnyObject {
    func request(_ action: CXCallAction, completion: @escaping (Error?) -> Void)
}

protocol AudioSessionPort: AnyObject {
    var session: AVAudioSession { get }
    /// Category, mode, options, preferred rate and buffer. Inside a CallKit
    /// action only (I-8).
    func configureForCall() throws
    /// Only for a call with no CallKit UI (design §6.3).
    func setActive(_ active: Bool) throws
    func overrideSpeaker(_ on: Bool) throws
    func currentRoute() -> AudioRoute?
}

protocol Cancellable {
    func cancel()
}

protocol SchedulerPort: AnyObject {
    func after(_ seconds: TimeInterval, _ block: @escaping () -> Void) -> Cancellable
}

enum CallKitErrors {
    enum Refusal {
        /// Do Not Disturb / Focus or the block list filtered the call.
        case filtered
        /// CallKit already knows the UUID.
        case alreadyExists
        case other
    }

    static func refusal(_ error: Error) -> Refusal {
        let e = error as NSError
        guard e.domain == CXErrorDomainIncomingCall else { return .other }
        switch CXErrorCodeIncomingCallError.Code(rawValue: e.code) {
        case .filteredByDoNotDisturb, .filteredByBlockList: return .filtered
        case .callUUIDAlreadyExists: return .alreadyExists
        default: return .other
        }
    }

    static func isAlreadyExists(_ error: Error) -> Bool {
        let e = error as NSError
        return e.domain == CXErrorDomainIncomingCall && e.code == CXErrorCodeIncomingCallError.Code.callUUIDAlreadyExists.rawValue
    }

    /// Domain and code only (I-6).
    static func describe(_ error: Error) -> String {
        let e = error as NSError
        return "\(e.domain) \(e.code)"
    }
}

/// The live CXProvider. Configuration is set again before each report
/// (design §6.1, iOS 18.4.1+).
final class CallKitProvider: ProviderPort {
    let provider: CXProvider
    private let configuration: CXProviderConfiguration

    init(configuration: CXProviderConfiguration) {
        self.configuration = configuration
        provider = CXProvider(configuration: configuration)
    }

    static func anonymousUpdate(label: String) -> CXCallUpdate {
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

    func reportNewIncomingCall(_ uuid: UUID, label: String, completion: @escaping (Error?) -> Void) {
        provider.configuration = configuration
        provider.reportNewIncomingCall(with: uuid, update: Self.anonymousUpdate(label: label), completion: completion)
    }

    func reportEnded(_ uuid: UUID, reason: CXCallEndedReason) {
        provider.reportCall(with: uuid, endedAt: Date(), reason: reason)
    }

    func reportStartedConnecting(_ uuid: UUID) {
        provider.reportOutgoingCall(with: uuid, startedConnectingAt: Date())
    }

    func reportConnected(_ uuid: UUID) {
        provider.reportOutgoingCall(with: uuid, connectedAt: Date())
    }

    func reportLabel(_ uuid: UUID, label: String) {
        // The whole anonymous update, so an outgoing call also says no hold,
        // DTMF or grouping (CallKit's defaults for a started call allow them).
        provider.reportCall(with: uuid, updated: Self.anonymousUpdate(label: label))
    }
}

final class CallKitController: ControllerPort {
    private let controller: CXCallController

    init(queue: DispatchQueue) {
        controller = CXCallController(queue: queue)
    }

    func request(_ action: CXCallAction, completion: @escaping (Error?) -> Void) {
        controller.request(CXTransaction(action: action), completion: completion)
    }
}

final class SystemAudioSession: AudioSessionPort {
    var session: AVAudioSession { AVAudioSession.sharedInstance() }
    private let sampleRate: Double
    private let ioBufferDuration: TimeInterval

    init(sampleRate: Double, ioBufferDuration: TimeInterval) {
        self.sampleRate = sampleRate
        self.ioBufferDuration = ioBufferDuration
    }

    func configureForCall() throws {
        // HFP must be allowed for a headset microphone (design §6.3, F5-05).
        // .allowBluetoothHFP is available from iOS 1.0 in the iOS 26 SDK
        // (0x4, the value .allowBluetooth had; that name is deprecated).
        try session.setCategory(.playAndRecord, mode: .voiceChat,
                                options: [.allowBluetoothHFP, .allowBluetoothA2DP, .duckOthers])
        try session.setPreferredSampleRate(sampleRate)
        try session.setPreferredIOBufferDuration(ioBufferDuration)
    }

    func setActive(_ active: Bool) throws {
        if active {
            try session.setActive(true)
        } else {
            try session.setActive(false, options: .notifyOthersOnDeactivation)
        }
    }

    func overrideSpeaker(_ on: Bool) throws {
        try session.overrideOutputAudioPort(on ? .speaker : .none)
    }

    func currentRoute() -> AudioRoute? {
        guard let port = session.currentRoute.outputs.first?.portType else { return nil }
        return Self.route(of: port)
    }

    static func route(of port: AVAudioSession.Port) -> AudioRoute {
        switch port {
        case .builtInReceiver: return .receiver
        case .builtInSpeaker: return .speaker
        case .bluetoothHFP, .bluetoothA2DP, .bluetoothLE: return .bluetooth
        case .headphones, .headsetMic, .usbAudio, .lineOut: return .wired
        default: return .other
        }
    }
}

private final class WorkItemHandle: Cancellable {
    let item: DispatchWorkItem
    init(_ item: DispatchWorkItem) { self.item = item }
    func cancel() { item.cancel() }
}

final class QueueScheduler: SchedulerPort {
    private let queue: DispatchQueue

    init(queue: DispatchQueue) {
        self.queue = queue
    }

    func after(_ seconds: TimeInterval, _ block: @escaping () -> Void) -> Cancellable {
        let item = DispatchWorkItem(block: block)
        queue.asyncAfter(deadline: .now() + seconds, execute: item)
        return WorkItemHandle(item)
    }
}
