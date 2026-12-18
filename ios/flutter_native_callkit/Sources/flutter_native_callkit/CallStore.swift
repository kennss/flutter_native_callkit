//
// @file        CallStore.swift
// @description The only owner of call state on iOS (design §4.1). Live records, tombstones and the
//              recently-ended ids, all on one serial queue (the CXProvider delegate queue). Pure state:
//              CallKit, audio and events are driven by ProviderController.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18 (hasCall: what the event hub keeps events for)
//
// @functions
//  - CallStore.live(_:) / liveRecord / tombstone(_:) / isRecentlyEnded(_:): lookups
//  - CallStore.admit(id:): the I-1 / I-2 check before a report or a start
//  - CallStore.insert(_:) / remove(_:): records
//  - CallStore.end(_:cause:now:): record → tombstone + recently-ended; returns the tombstone
//  - CallStore.rememberEnded(_:now:): an id ended before it was known (late invite, design §4.1)
//  - CallStore.acknowledge(_:kind:): clear a pending ack; a tombstone with none left is removed
//  - CallStore.expire(now:): drop tombstones and recently-ended ids older than 35 s
//  - CallStore.knows(_:): the id has a record, a tombstone or a recently-ended entry
//  - CallStore.hasCall(_:): the id has a record or a tombstone (the app may still need its events)
//  - CallStore.snapshots(): live records then tombstones, as wire maps
//

import Foundation

/// Why a report or a start may not go ahead.
enum Admission: Equatable {
    case new
    /// The same id is live: refresh nothing (I-1).
    case sameLive
    case alreadyEnded
    case busy
}

final class CallStore {
    /// Tombstones and recently-ended ids live this long (design §4.1).
    static let endedLifetime: TimeInterval = 35

    private let queue: DispatchQueue
    private var records: [String: CallRecord] = [:]
    private var order: [String] = []
    private var tombstones: [String: Tombstone] = [:]
    private var recentlyEnded: [String: Date] = [:]

    init(queue: DispatchQueue) {
        self.queue = queue
    }

    private func check() {
        dispatchPrecondition(condition: .onQueue(queue))
    }

    func live(_ id: String) -> CallRecord? {
        check()
        return records[id]
    }

    func live(uuid: UUID) -> CallRecord? {
        live(uuid.uuidString.lowercased())
    }

    /// The one live record, if any (I-2).
    var liveRecord: CallRecord? {
        check()
        return order.first.flatMap { records[$0] }
    }

    var liveRecords: [CallRecord] {
        check()
        return order.compactMap { records[$0] }
    }

    func tombstone(_ id: String) -> Tombstone? {
        check()
        return tombstones[id]
    }

    func isRecentlyEnded(_ id: String) -> Bool {
        check()
        return recentlyEnded[id] != nil
    }

    func admit(id: String) -> Admission {
        check()
        if records[id] != nil { return .sameLive }
        if tombstones[id] != nil || recentlyEnded[id] != nil { return .alreadyEnded }
        if !records.isEmpty { return .busy }
        return .new
    }

    func insert(_ record: CallRecord) {
        check()
        precondition(records[record.id] == nil, "record exists")
        records[record.id] = record
        order.append(record.id)
    }

    /// Removes a record without a tombstone (an outgoing start CallKit refused,
    /// design D-17: there is no call).
    func remove(_ id: String) {
        check()
        records[id] = nil
        order.removeAll { $0 == id }
    }

    @discardableResult
    func end(_ record: CallRecord, cause: EndCause, now: Date) -> Tombstone {
        check()
        records[record.id] = nil
        order.removeAll { $0 == record.id }
        var acks = record.pendingAcks
        acks.insert(.ended)
        let t = Tombstone(id: record.id, direction: record.direction, cause: cause, answered: record.answered,
                          extra: record.extra, endedAt: now, seq: record.seq + 1, systemUi: record.systemUi,
                          pendingAcks: acks)
        tombstones[record.id] = t
        recentlyEnded[record.id] = now
        return t
    }

    func rememberEnded(_ id: String, now: Date) {
        check()
        recentlyEnded[id] = now
    }

    /// Returns false when nothing knows the id.
    @discardableResult
    func acknowledge(_ id: String, kind: AckKind) -> Bool {
        check()
        if let r = records[id] {
            r.pendingAcks.remove(kind)
            return true
        }
        if var t = tombstones[id] {
            t.pendingAcks.remove(kind)
            tombstones[id] = t.pendingAcks.isEmpty ? nil : t
            return true
        }
        return recentlyEnded[id] != nil
    }

    func expire(now: Date) {
        check()
        tombstones = tombstones.filter { now.timeIntervalSince($0.value.endedAt) < Self.endedLifetime }
        recentlyEnded = recentlyEnded.filter { now.timeIntervalSince($0.value) < Self.endedLifetime }
    }

    /// A record or a tombstone: the app may still need this call's events. A
    /// call the app fully acknowledged is not replayed to a new engine (§4.2).
    func hasCall(_ id: String) -> Bool {
        check()
        return records[id] != nil || tombstones[id] != nil
    }

    func knows(_ id: String) -> Bool {
        check()
        return records[id] != nil || tombstones[id] != nil || recentlyEnded[id] != nil
    }

    func snapshots() -> [[String: Any]] {
        check()
        let live = order.compactMap { records[$0]?.snapshot() }
        let ended = tombstones.values.sorted { $0.endedAt < $1.endedAt }.map { $0.snapshot() }
        return live + ended
    }
}
