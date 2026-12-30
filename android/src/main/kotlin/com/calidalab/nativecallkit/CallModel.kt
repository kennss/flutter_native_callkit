/**
 * @file        CallModel.kt
 * @description The call record model on Android (design §4.1): records, tombstones, the wire enums, the
 *              per-call tag and the snapshot / event maps sent to Dart (Docs/PROTOCOL.md §4, §5).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-30 (a ringing call's notification id can change — design §7.2). Earlier 2026-12-19 (SnowChat P4 review round 2: a record's extra gains the entries a later report of the
 *              same live incoming id carries — CallController.mergeExtra). Earlier 2026-12-18 (design 7th: no creation
 *              time or pending end cause — nothing read them)
 *
 * @functions
 *  - CallDirection / CallPhase / EndCause / AckKind / AudioRoute / CallTone / MuteSource: wire enums
 *  - CallRecord: one live call; mutate only through CallStore / CallController on the main thread
 *  - Tombstone: an ended call for at most 35 s (no label)
 *  - CallTag.make(): 4 random hex chars, never derived from the id (I-6)
 *  - CallEventWire: builders of the event wire maps
 */

package com.calidalab.nativecallkit

import java.security.SecureRandom

enum class CallDirection(val wire: String) { INCOMING("incoming"), OUTGOING("outgoing") }

enum class CallPhase(val wire: String) { RINGING("ringing"), DIALING("dialing"), CONNECTING("connecting"), ACTIVE("active") }

enum class EndCause(val wire: String) {
    DECLINED_BY_USER("declinedByUser"),
    ENDED_BY_USER("endedByUser"),
    ENDED_BY_APP("endedByApp"),
    REMOTE_ENDED("remoteEnded"),
    UNANSWERED("unanswered"),
    FAILED("failed"),
    ANSWERED_ELSEWHERE("answeredElsewhere"),
    RESET("reset");

    companion object {
        fun fromWire(value: String?): EndCause? = entries.firstOrNull { it.wire == value }
    }
}

enum class AckKind(val wire: String) {
    ANSWERED("answered"),
    ENDED("ended");

    companion object {
        fun fromWire(value: String?): AckKind? = entries.firstOrNull { it.wire == value }
    }
}

enum class AudioRoute(val wire: String) { RECEIVER("receiver"), SPEAKER("speaker"), BLUETOOTH("bluetooth"), WIRED("wired"), OTHER("other") }

enum class CallTone(val wire: String) {
    RINGBACK("ringback"),
    BUSY("busy");

    companion object {
        fun fromWire(value: String?): CallTone? = entries.firstOrNull { it.wire == value }
    }
}

/** Who set the record's mute last (design §7.5, D-19). */
enum class MuteSource { APP, SYSTEM }

object CallTag {
    private val random = SecureRandom()

    /** Random, never derived from the call id (I-6). */
    fun make(): String = "%04x".format(random.nextInt(0x10000))
}

/** One live call. Owned by CallStore; main thread only. */
class CallRecord(
    val id: String,
    val direction: CallDirection,
    var phase: CallPhase,
    /** Grows only: a later report of the same live incoming id adds the keys it lacks (CallController.mergeExtra). */
    var extra: Map<String, String>,
    /** In memory only; never logged, never in Telecom or a notification (I-5, D-15). */
    var label: String?,
    /**
     * Notification id of this call; different per call (design §7.1 step 4). A ringing call gets another one when its
     * banner has to come (again): Android opens the full screen only for a new notification (design §7.2).
     */
    var notificationId: Int,
) {
    val tag: String = CallTag.make()
    var answered = false
    var muted = false
    var muteSource = MuteSource.APP
    var route: AudioRoute? = null
    /** The endpoint before the speaker was turned on (design §7.5 setSpeaker off). */
    var routeBeforeSpeaker: AudioRoute? = null
    var seq = 1
    val pendingAcks = linkedSetOf<AckKind>()
    /** Telecom added the call (addCall's block ran). */
    var added = false
    /** The microphone foreground-service type is held for this call. */
    var micHeld = false
    var tone: CallTone? = null

    fun bump(): Int {
        seq += 1
        return seq
    }

    fun snapshot(): Map<String, Any?> = mapOf(
        "id" to id,
        "direction" to direction.wire,
        "state" to phase.wire,
        "systemUi" to true,
        "answered" to answered,
        "muted" to muted,
        "audioActive" to false,
        "route" to route?.wire,
        "seq" to seq,
        "cause" to null,
        "extra" to extra,
        "pendingAcks" to pendingAcks.map { it.wire }.sorted(),
    )
}

/** An ended call (design §4.1). No label. */
data class Tombstone(
    val id: String,
    val direction: CallDirection,
    val cause: EndCause,
    val answered: Boolean,
    val extra: Map<String, String>,
    val endedAtMs: Long,
    val seq: Int,
    val pendingAcks: Set<AckKind>,
    val notificationId: Int,
    /** Telecom added the call, so it was on screen and held the service. */
    val shown: Boolean,
) {
    /** No id or extra (I-6). */
    override fun toString() = "Tombstone(${direction.wire}, ${cause.wire}, seq $seq)"

    fun snapshot(): Map<String, Any?> = mapOf(
        "id" to id,
        "direction" to direction.wire,
        "state" to "ended",
        "systemUi" to true,
        "answered" to answered,
        "muted" to false,
        "audioActive" to false,
        "route" to null,
        "seq" to seq,
        "cause" to cause.wire,
        "extra" to extra,
        "pendingAcks" to pendingAcks.map { it.wire }.sorted(),
    )
}

object CallEventWire {
    fun shown(r: CallRecord) = mapOf("kind" to "shown", "id" to r.id, "seq" to r.seq)
    fun answered(r: CallRecord) = mapOf("kind" to "answered", "id" to r.id, "seq" to r.seq)
    fun ended(t: Tombstone) = mapOf(
        "kind" to "ended", "id" to t.id, "seq" to t.seq, "cause" to t.cause.wire, "answered" to t.answered, "extra" to t.extra,
    )
    fun muteChanged(r: CallRecord) = mapOf("kind" to "muteChanged", "id" to r.id, "seq" to r.seq, "muted" to r.muted)
    fun routeChanged(r: CallRecord, route: AudioRoute) =
        mapOf("kind" to "routeChanged", "id" to r.id, "seq" to r.seq, "route" to route.wire)
    fun eventsDropped(count: Int) = mapOf("kind" to "eventsDropped", "count" to count)
}
