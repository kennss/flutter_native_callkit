//
// @file        CallModel.swift
// @description The call record model shared by every iOS component (design §4.1): records, tombstones,
//              the wire enums, the per-call tag, and the snapshot / event maps sent to Dart.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18
//
// @functions
//  - CallDirection / CallPhase / EndCause / AckKind / AudioRoute / CallTone: wire enums (raw value = wire string)
//  - CallRecord: one live call; every change goes through CallStore on its queue
//  - Tombstone: an ended call for at most 35 s (no label)
//  - CallTag.make(): 4 random hex chars, never derived from the id (I-6)
//  - CallRecord.snapshot() / Tombstone.snapshot(): the calls() wire maps
//  - CallEventWire: builders of the event wire maps (design §4.3, Docs/PROTOCOL.md §5)
//

import Foundation

enum CallDirection: String {
    case incoming
    case outgoing
}

/// The state of a live record. A tombstone is reported as "ended".
enum CallPhase: String {
    case ringing
    case dialing
    case connecting
    case active
}

enum EndCause: String, CaseIterable {
    case declinedByUser
    case endedByUser
    case endedByApp
    case remoteEnded
    case unanswered
    case failed
    case answeredElsewhere
    case reset
}

enum AckKind: String, CaseIterable {
    case answered
    case ended
}

enum AudioRoute: String {
    case receiver
    case speaker
    case bluetooth
    case wired
    case other
}

enum CallTone: String {
    case ringback
    case busy
}

/// A random 4-hex tag for diagnostics. Never derived from the call id (I-6).
enum CallTag {
    static func make() -> String {
        String(format: "%04x", UInt16.random(in: 0...UInt16.max))
    }
}

/// One live call. Owned by CallStore; mutate only on its queue.
final class CallRecord {
    let id: String
    let uuid: UUID
    let direction: CallDirection
    let tag: String
    let createdAt: Date
    var phase: CallPhase
    /// False only for an incoming call CallKit refused to show (design §5).
    var systemUi: Bool
    var answered = false
    var muted = false
    var audioActive = false
    var route: AudioRoute?
    var seq = 1
    var extra: [String: String]
    /// In memory only; never logged (I-5, I-6).
    var label: String?
    var pendingAcks = Set<AckKind>()
    /// The cause the app gave for an end it asked CallKit to perform.
    var pendingEndCause: EndCause?
    /// The mute value asked of CallKit and not yet answered (I-13).
    var requestedMute: Bool?
    /// The plugin opened the audio session itself (systemUi == false).
    var ownsSession = false
    /// A tone asked for; plays once the audio session is active.
    var tone: CallTone?

    init(id: String, uuid: UUID, direction: CallDirection, phase: CallPhase, systemUi: Bool,
         extra: [String: String], label: String?, now: Date) {
        self.id = id
        self.uuid = uuid
        self.direction = direction
        self.phase = phase
        self.systemUi = systemUi
        self.extra = extra
        self.label = label
        self.tag = CallTag.make()
        self.createdAt = now
    }

    /// Raises seq for a change or an event of this record and returns it.
    @discardableResult
    func bump() -> Int {
        seq += 1
        return seq
    }

    func snapshot() -> [String: Any] {
        [
            "id": id,
            "direction": direction.rawValue,
            "state": phase.rawValue,
            "systemUi": systemUi,
            "answered": answered,
            "muted": muted,
            "audioActive": audioActive,
            "route": route?.rawValue ?? NSNull(),
            "seq": seq,
            "cause": NSNull(),
            "extra": extra,
            "pendingAcks": pendingAcks.map(\.rawValue).sorted(),
        ]
    }
}

/// An ended call (design §4.1). No label.
struct Tombstone {
    let id: String
    let direction: CallDirection
    let cause: EndCause
    let answered: Bool
    let extra: [String: String]
    let endedAt: Date
    let seq: Int
    /// False for a call CallKit refused to show (design §5).
    let systemUi: Bool
    var pendingAcks: Set<AckKind>

    func snapshot() -> [String: Any] {
        [
            "id": id,
            "direction": direction.rawValue,
            "state": "ended",
            "systemUi": systemUi,
            "answered": answered,
            "muted": false,
            "audioActive": false,
            "route": NSNull(),
            "seq": seq,
            "cause": cause.rawValue,
            "extra": extra,
            "pendingAcks": pendingAcks.map(\.rawValue).sorted(),
        ]
    }
}

/// Prints no id or extra (I-6).
extension Tombstone: CustomStringConvertible, CustomDebugStringConvertible {
    var description: String { "Tombstone(\(direction.rawValue), \(cause.rawValue), seq \(seq))" }
    var debugDescription: String { description }
}

/// Event wire maps (Docs/PROTOCOL.md §5).
enum CallEventWire {
    static func shown(_ r: CallRecord) -> [String: Any] {
        ["kind": "shown", "id": r.id, "seq": r.seq]
    }

    static func answered(_ r: CallRecord) -> [String: Any] {
        ["kind": "answered", "id": r.id, "seq": r.seq]
    }

    static func ended(_ t: Tombstone) -> [String: Any] {
        ["kind": "ended", "id": t.id, "seq": t.seq, "cause": t.cause.rawValue, "answered": t.answered, "extra": t.extra]
    }

    static func muteChanged(_ r: CallRecord) -> [String: Any] {
        ["kind": "muteChanged", "id": r.id, "seq": r.seq, "muted": r.muted]
    }

    static func audioActivated(_ r: CallRecord) -> [String: Any] {
        ["kind": "audioActivated", "id": r.id, "seq": r.seq]
    }

    static func audioDeactivated(_ r: CallRecord) -> [String: Any] {
        ["kind": "audioDeactivated", "id": r.id, "seq": r.seq]
    }

    static func routeChanged(_ r: CallRecord, _ route: AudioRoute) -> [String: Any] {
        ["kind": "routeChanged", "id": r.id, "seq": r.seq, "route": route.rawValue]
    }

    static func actionTimedOut(id: String, action: String) -> [String: Any] {
        ["kind": "actionTimedOut", "id": id, "action": action]
    }

    static func providerReset(count: Int) -> [String: Any] {
        ["kind": "providerReset", "count": count]
    }

    static func voipToken(_ token: String?) -> [String: Any] {
        ["kind": "voipToken", "token": token ?? NSNull()]
    }

    static func eventsDropped(count: Int) -> [String: Any] {
        ["kind": "eventsDropped", "count": count]
    }
}
