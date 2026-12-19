//
// @file        PushController.swift
// @description PushKit: the VoIP token and the push rules of design §6.1. Runs on the CallStore queue (the
//              registry is created with it). Every push that must be reported is reported to CallKit before
//              its completion handler runs (I-9).
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-19 (SnowChat P4 review round 2: rule 2 adds the push's extra entries the live record lacks).
//              Earlier 2026-12-18 (design 7th: rule 1 handles another live call like rule 3, and reports nothing when
//              the push needs no report)
//
// @functions
//  - PushController.handle(payload:mustReport:completion:): rules 1–4 of design §6.1
//  - PushController.pushRegistry(...): token updates, both incoming-push delegate methods (26.4+ metadata and older)
//  - PushController.hex(_:): lowercase hex of the token
//

import Foundation
import PushKit

final class PushController: NSObject, PKPushRegistryDelegate {
    /// Held strongly (PROTOCOL §7).
    var delegate: NativeCallKitPushDelegate?
    private let queue: DispatchQueue
    private let controller: ProviderController

    init(queue: DispatchQueue, controller: ProviderController) {
        self.queue = queue
        self.controller = controller
    }

    static func hex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    // MARK: - PKPushRegistryDelegate

    func pushRegistry(_ registry: PKPushRegistry, didUpdate pushCredentials: PKPushCredentials, for type: PKPushType) {
        guard type == .voIP else { return }
        controller.hub.setVoipToken(Self.hex(pushCredentials.token))
        Log.info("voip token updated")
    }

    func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {
        guard type == .voIP else { return }
        controller.hub.setVoipToken(nil)
        Log.info("voip token invalidated")
    }

    // iOS 26.4+: the system calls only this variant (S-9c).
    @available(iOS 26.4, *)
    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingVoIPPushWith payload: PKPushPayload,
                      metadata: PKVoIPPushMetadata, withCompletionHandler completion: @escaping () -> Void) {
        handle(payload: payload.dictionaryPayload, mustReport: metadata.mustReport, completion: completion)
    }

    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload,
                      for type: PKPushType, completion: @escaping () -> Void) {
        guard type == .voIP else {
            completion()
            return
        }
        // Before 26.4 there is no metadata: every push must be reported.
        handle(payload: payload.dictionaryPayload, mustReport: true, completion: completion)
    }

    // MARK: - Rules (design §6.1)

    func handle(payload: [AnyHashable: Any], mustReport: Bool, completion: @escaping () -> Void) {
        dispatchPrecondition(condition: .onQueue(queue))
        let started = Date()
        let done = {
            Log.info("push handled in \(Int(Date().timeIntervalSince(started) * 1000)) ms")
            completion()
        }
        let store = controller.store
        let decision = delegate?.nativeCallKitDecide(payload)
        guard case let .report(callId, extra) = decision,
              CallIds.isValid(callId), CallIds.isValidExtra(extra) else {
            // Rule 1: no delegate, malformed, or the app cannot take a call.
            if let other = store.liveRecord {
                reportForOther(other, mustReport: mustReport, done: done)
            } else if mustReport {
                controller.reportAndEnd(reason: .failed, done: done)
            } else {
                // No obligation: no "failed call" flash for a push nobody must see (X-07).
                Log.info("push not reported (mustReport false)")
                done()
            }
            return
        }
        if let r = store.live(callId) {
            // Rule 2: the socket path reported it first. The push's extra (its
            // nonce) joins the record (P4 review round 2).
            if r.direction == .incoming { controller.mergeExtra(r, extra) }
            guard mustReport else {
                Log.info("push for a live call, not reported (mustReport false)")
                done()
                return
            }
            if r.systemUi {
                controller.reportExisting(r, done: done)
            } else {
                // CallKit refused this call before (V3): treat it as ended (rule 2a).
                controller.reportAndEnd(reason: .remoteEnded, done: done)
            }
            return
        }
        if store.tombstone(callId) != nil || store.isRecentlyEnded(callId) {
            // Rule 2a: a late push of an ended call.
            if mustReport { controller.reportAndEnd(reason: .remoteEnded, done: done) } else { done() }
            return
        }
        if let other = store.liveRecord {
            // Rule 3: another call is alive (I-2). No event; busy is the socket path's.
            reportForOther(other, mustReport: mustReport, done: done)
            return
        }
        // Rule 4: a new call — reported even when mustReport is false (the push
        // may be the only ring when the socket missed the invite).
        controller.reportFromPush(id: callId, extra: extra, done: done)
    }

    /// Rules 1 and 3 with another call alive: its UUID again when CallKit shows
    /// it; a live call CallKit never showed has no UUID to report again, so a
    /// fresh one is reported and ended (the brief UI cannot be avoided, I-9).
    private func reportForOther(_ other: CallRecord, mustReport: Bool, done: @escaping () -> Void) {
        if !mustReport {
            done()
        } else if other.systemUi {
            controller.reportExisting(other, done: done)
        } else {
            controller.reportAndEnd(reason: .failed, done: done)
        }
    }
}

/// Argument checks shared by the plugin and PushKit (Docs/PROTOCOL.md §1).
enum CallIds {
    static let maxExtraEntries = 8
    static let maxExtraKeyLength = 64
    static let maxExtraValueLength = 256
    static let maxLabelLength = 128

    private static let hex = Set("0123456789abcdef")

    /// A lowercase UUID (I-1).
    static func isValid(_ id: String) -> Bool {
        let chars = Array(id)
        guard chars.count == 36 else { return false }
        for (i, c) in chars.enumerated() {
            if i == 8 || i == 13 || i == 18 || i == 23 {
                if c != "-" { return false }
            } else if !hex.contains(c) {
                return false
            }
        }
        return true
    }

    static func isValidExtra(_ extra: [String: String]) -> Bool {
        guard extra.count <= maxExtraEntries else { return false }
        return extra.allSatisfy { key, value in
            !key.isEmpty && key.utf16.count <= maxExtraKeyLength && value.utf16.count <= maxExtraValueLength
        }
    }

    static func isValidLabel(_ label: String) -> Bool {
        label.utf16.count <= maxLabelLength
    }
}
