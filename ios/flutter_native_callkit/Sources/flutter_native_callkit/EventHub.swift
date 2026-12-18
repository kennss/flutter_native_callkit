//
// @file        EventHub.swift
// @description The process-wide event queue (design §4.2): at most 64 events, each sent to every attached
//              engine; an engine that attaches gets the queued events it has not received. An event of a
//              call leaves the queue once the call has neither record nor tombstone (fully acknowledged,
//              or at most 35 s after the end, I-7). Runs on the CallStore queue; sinks are called on the main thread.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18 (a call's events kept while it has a record or a tombstone)
//
// @functions
//  - EventHub.post(_:id:): queue an event and send it to every attached sink
//  - EventHub.attach(_:sink:) / detach(_:) / forget(_:): engine listeners, keyed by a per-engine token
//  - EventHub.purge(known:now:): drop events of calls with neither record nor tombstone (fully acknowledged
//    or 35 s after the end), and id-less events older than 35 s
//  - EventHub.setVoipToken(_:): the current VoIP token; a new listener gets it first
//  - Overflow: the oldest events are dropped; an engine that attaches later and would have received
//    them gets one eventsDropped(count) first (attached engines already received them)
//

import Foundation

/// Where events go: a Flutter event sink, or a test recorder.
typealias EventSink = (Any) -> Void

final class EventHub {
    static let capacity = 64
    static let idlessLifetime: TimeInterval = 35
    /// At most this many dropped events are remembered for the count.
    static let droppedMemory = 1024

    private struct Item {
        let number: Int
        let id: String?
        let map: [String: Any]
        let at: Date
    }

    private struct Listener {
        var sink: EventSink?
        var delivered: Int
    }

    private let queue: DispatchQueue
    private let deliver: (@escaping () -> Void) -> Void
    private var items: [Item] = []
    /// Events dropped by overflow (no map kept), purged like the queue, so a
    /// late engine learns how many it missed.
    private var dropped: [(number: Int, id: String?, at: Date)] = []
    private var next = 1
    private var listeners: [UUID: Listener] = [:]
    private var token: String?
    private var tokenKnown = false

    /// [deliver] runs a closure on the thread sinks expect (main in the app,
    /// inline in tests).
    init(queue: DispatchQueue, deliver: @escaping (@escaping () -> Void) -> Void) {
        self.queue = queue
        self.deliver = deliver
    }

    var queuedCount: Int {
        dispatchPrecondition(condition: .onQueue(queue))
        return items.count
    }

    func post(_ map: [String: Any], id: String?, now: Date) {
        dispatchPrecondition(condition: .onQueue(queue))
        let item = Item(number: next, id: id, map: map, at: now)
        next += 1
        items.append(item)
        for key in listeners.keys {
            send(key, upTo: item.number)
        }
        while items.count > Self.capacity {
            let old = items.removeFirst()
            dropped.append((old.number, old.id, old.at))
            Log.info("event queue full, oldest dropped")
        }
        if dropped.count > Self.droppedMemory { dropped.removeFirst(dropped.count - Self.droppedMemory) }
    }

    func attach(_ key: UUID, sink: @escaping EventSink) {
        dispatchPrecondition(condition: .onQueue(queue))
        var listener = listeners[key] ?? Listener(sink: nil, delivered: 0)
        listener.sink = sink
        listeners[key] = listener
        if tokenKnown {
            let map = CallEventWire.voipToken(token)
            deliver { sink(map) }
        }
        send(key, upTo: next - 1)
    }

    /// The engine stopped listening; what it has received is remembered.
    func detach(_ key: UUID) {
        dispatchPrecondition(condition: .onQueue(queue))
        listeners[key]?.sink = nil
    }

    /// The engine is gone.
    func forget(_ key: UUID) {
        dispatchPrecondition(condition: .onQueue(queue))
        listeners[key] = nil
    }

    func purge(known: (String) -> Bool, now: Date) {
        dispatchPrecondition(condition: .onQueue(queue))
        items.removeAll { item in
            if let id = item.id { return !known(id) }
            return now.timeIntervalSince(item.at) >= Self.idlessLifetime
        }
        dropped.removeAll { item in
            if let id = item.id { return !known(id) }
            return now.timeIntervalSince(item.at) >= Self.idlessLifetime
        }
    }

    func setVoipToken(_ value: String?) {
        dispatchPrecondition(condition: .onQueue(queue))
        if tokenKnown && token == value { return }
        token = value
        tokenKnown = true
        let map = CallEventWire.voipToken(value)
        for listener in listeners.values {
            if let sink = listener.sink { deliver { sink(map) } }
        }
    }

    var voipToken: String? {
        dispatchPrecondition(condition: .onQueue(queue))
        return token
    }

    private func send(_ key: UUID, upTo number: Int) {
        guard var listener = listeners[key], let sink = listener.sink else { return }
        var pending = items.filter { $0.number > listener.delivered && $0.number <= number }.map(\.map)
        let missed = dropped.filter { $0.number > listener.delivered && $0.number <= number }.count
        if missed > 0 { pending.insert(CallEventWire.eventsDropped(count: missed), at: 0) }
        if let lastDropped = dropped.last(where: { $0.number <= number }) {
            listener.delivered = max(listener.delivered, lastDropped.number)
        }
        if let last = items.last(where: { $0.number <= number }) {
            listener.delivered = max(listener.delivered, last.number)
        }
        listeners[key] = listener
        guard !pending.isEmpty else { return }
        deliver { pending.forEach { sink($0) } }
    }
}
