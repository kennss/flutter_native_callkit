/**
 * @file        CallStore.kt
 * @description The only owner of call state on Android (design §4.1): live records, tombstones and the
 *              recently-ended ids of the process, shared by every Flutter engine. Main thread only; pure
 *              state — Telecom, notifications and events are driven by CallController.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18 (design 7th: knows() and hasPendingEnd() removed — nothing read them; releaseNotification)
 *
 * @functions
 *  - CallStore.admit(id): the I-1 / I-2 check before a report or a start
 *  - CallStore.insert / remove / live / liveRecord / tombstone / isRecentlyEnded: records
 *  - CallStore.end(record, cause, nowMs): record → tombstone + recently-ended
 *  - CallStore.rememberEnded(id, nowMs): an id ended before it was known (late invite)
 *  - CallStore.acknowledge(id, kind): clear a pending ack; a tombstone with none left is removed
 *  - CallStore.expire(nowMs) / snapshots()
 *  - CallStore.releaseNotification(id): an ended call gives its notification id up (all ids held, design §7.1)
 *  - CallStore.hasCall(id): a record or a tombstone (the app may still need its events)
 */

package com.calidalab.nativecallkit

enum class Admission { NEW, SAME_LIVE, ALREADY_ENDED, BUSY }

class CallStore {
    companion object {
        /** Tombstones and recently-ended ids live this long (design §4.1). */
        const val ENDED_LIFETIME_MS = 35_000L
    }

    private val records = LinkedHashMap<String, CallRecord>()
    private val tombstones = LinkedHashMap<String, Tombstone>()
    private val recentlyEnded = HashMap<String, Long>()

    fun live(id: String): CallRecord? = records[id]

    val liveRecord: CallRecord? get() = records.values.firstOrNull()

    val liveRecords: List<CallRecord> get() = records.values.toList()

    fun tombstone(id: String): Tombstone? = tombstones[id]

    val tombstoneList: List<Tombstone> get() = tombstones.values.toList()

    fun isRecentlyEnded(id: String): Boolean = recentlyEnded.containsKey(id)

    fun admit(id: String): Admission = when {
        records.containsKey(id) -> Admission.SAME_LIVE
        tombstones.containsKey(id) || recentlyEnded.containsKey(id) -> Admission.ALREADY_ENDED
        records.isNotEmpty() -> Admission.BUSY
        else -> Admission.NEW
    }

    fun insert(record: CallRecord) {
        check(!records.containsKey(record.id)) { "record exists" }
        records[record.id] = record
    }

    /** Removes a record without a tombstone (a start Telecom refused: there is no call, F5-12). */
    fun remove(id: String) {
        records.remove(id)
    }

    fun end(record: CallRecord, cause: EndCause, nowMs: Long): Tombstone {
        records.remove(record.id)
        val acks = LinkedHashSet(record.pendingAcks).apply { add(AckKind.ENDED) }
        val t = Tombstone(
            record.id, record.direction, cause, record.answered, record.extra, nowMs, record.seq + 1, acks,
            record.notificationId, record.added,
        )
        tombstones[record.id] = t
        recentlyEnded[record.id] = nowMs
        return t
    }

    fun rememberEnded(id: String, nowMs: Long) {
        recentlyEnded[id] = nowMs
    }

    fun acknowledge(id: String, kind: AckKind): Boolean {
        records[id]?.let {
            it.pendingAcks.remove(kind)
            return true
        }
        tombstones[id]?.let {
            val left = it.pendingAcks - kind
            if (left.isEmpty()) tombstones.remove(id) else tombstones[id] = it.copy(pendingAcks = left)
            return true
        }
        return recentlyEnded.containsKey(id)
    }

    fun expire(nowMs: Long) {
        tombstones.entries.removeAll { nowMs - it.value.endedAtMs >= ENDED_LIFETIME_MS }
        recentlyEnded.entries.removeAll { nowMs - it.value >= ENDED_LIFETIME_MS }
    }

    /**
     * A record or a tombstone: the app may still need this call's events. A call
     * the app fully acknowledged is not replayed to a new engine (design §4.2).
     */
    fun hasCall(id: String): Boolean = records.containsKey(id) || tombstones.containsKey(id)

    /** The ended call keeps its events but no notification: its id goes to a new call. */
    fun releaseNotification(id: String) {
        tombstones[id]?.let { tombstones[id] = it.copy(notificationId = CallNotifications.NO_NOTIFICATION, shown = false) }
    }

    fun snapshots(): List<Map<String, Any?>> =
        records.values.map { it.snapshot() } + tombstones.values.sortedBy { it.endedAtMs }.map { it.snapshot() }
}
