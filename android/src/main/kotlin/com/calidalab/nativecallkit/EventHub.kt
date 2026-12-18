/**
 * @file        EventHub.kt
 * @description The process-wide event queue (design §4.2): at most 64 events, each sent to every attached
 *              engine; an engine that attaches gets the queued events it has not received. An event of a
 *              call leaves the queue once the call has neither record nor tombstone (fully acknowledged,
 *              or at most 35 s after the end, I-7). Main thread only.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18 (a call's events kept while it has a record or a tombstone)
 *
 * @functions
 *  - EventHub.post(map, id, nowMs): queue an event and send it to every attached sink
 *  - EventHub.attach(key, sink) / detach(key) / forget(key): engine listeners
 *  - EventHub.purge(known, nowMs): drop events of calls with neither record nor tombstone (fully acknowledged
 *    or 35 s after the end) and id-less events older than 35 s
 *  - Overflow: the oldest events are dropped; an engine that attaches later and would have received them
 *    gets one eventsDropped(count) first (attached engines already received them)
 */

package com.calidalab.nativecallkit

import java.util.UUID

class EventHub {
    companion object {
        const val CAPACITY = 64
        const val IDLESS_LIFETIME_MS = 35_000L
        /** At most this many dropped events are remembered for the count. */
        const val DROPPED_MEMORY = 1024
    }

    private class Item(val number: Long, val id: String?, val map: Map<String, Any?>, val atMs: Long)

    private class Listener(var sink: ((Any?) -> Unit)?, var delivered: Long)

    private val items = ArrayDeque<Item>()
    /** Events dropped by overflow, map not kept, purged like the queue. */
    private val dropped = ArrayDeque<Item>()
    private var next = 1L
    private val listeners = LinkedHashMap<UUID, Listener>()

    val queuedCount: Int get() = items.size

    /** Any engine is listening now. */
    val hasListener: Boolean get() = listeners.values.any { it.sink != null }

    fun post(map: Map<String, Any?>, id: String?, nowMs: Long) {
        val item = Item(next++, id, map, nowMs)
        items.addLast(item)
        for (key in listeners.keys.toList()) send(key, item.number)
        while (items.size > CAPACITY) {
            val old = items.removeFirst()
            dropped.addLast(Item(old.number, old.id, emptyMap(), old.atMs))
            Diag.info("event queue full, oldest dropped")
        }
        while (dropped.size > DROPPED_MEMORY) dropped.removeFirst()
    }

    fun attach(key: UUID, sink: (Any?) -> Unit) {
        val l = listeners.getOrPut(key) { Listener(null, 0) }
        l.sink = sink
        send(key, next - 1)
    }

    fun detach(key: UUID) {
        listeners[key]?.sink = null
    }

    fun forget(key: UUID) {
        listeners.remove(key)
    }

    fun purge(known: (String) -> Boolean, nowMs: Long) {
        val gone = { item: Item ->
            val id = item.id
            if (id != null) !known(id) else nowMs - item.atMs >= IDLESS_LIFETIME_MS
        }
        items.removeAll(gone)
        dropped.removeAll(gone)
    }

    private fun send(key: UUID, upTo: Long) {
        val l = listeners[key] ?: return
        val sink = l.sink ?: return
        val pending = items.filter { it.number > l.delivered && it.number <= upTo }
        val missed = dropped.count { it.number > l.delivered && it.number <= upTo }
        items.lastOrNull { it.number <= upTo }?.let { l.delivered = maxOf(l.delivered, it.number) }
        dropped.lastOrNull { it.number <= upTo }?.let { l.delivered = maxOf(l.delivered, it.number) }
        if (missed > 0) sink(CallEventWire.eventsDropped(missed))
        pending.forEach { sink(it.map) }
    }
}
