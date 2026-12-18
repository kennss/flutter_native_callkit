/**
 * @file        CallController.kt
 * @description Drives Telecom, the call service, notifications, the ringer, tones, the lock-screen grant and
 *              the events for every call on Android (design §4, §5, §7). Main thread only. Method-channel
 *              calls, the plugin's Activities and Telecom callbacks all arrive here.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18 (second review: declineFromScreen, onHostChanged, the hub purge by record or tombstone)
 *
 * @functions
 *  - CallController.reportIncoming / startOutgoing / reportConnecting / reportConnected / updateLabel / answer /
 *    setMuted / setSpeaker / endCall / acknowledge / calls / playTone / stopTone / showIncomingScreen: the Dart API
 *  - CallController.answerFromUi(id) / declineFromUi(id): the plugin's Activities (visible windows)
 *  - CallController.onHostResumed() / onTaskRemoved(): host and service lifecycle
 *  - CallController.disconnectCode(cause): EndCause → android.telecom.DisconnectCause code
 *  - Failure / Reply: the method-channel error codes and the single reply
 *  - PlatformPort / SchedulerPort / AudioPort: what the controller asks of Android (fakes in tests)
 */

package com.calidalab.nativecallkit

import android.telecom.DisconnectCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A method-channel error (Docs/PROTOCOL.md §1). Messages are fixed texts (I-6). */
data class Failure(val code: String, val message: String) {
    companion object {
        val INVALID = Failure("invalidId", "invalid argument")
        val BUSY = Failure("busy", "another call is alive")
        val ALREADY_ENDED = Failure("alreadyEnded", "the call has ended")
        val UNKNOWN = Failure("unknownCall", "no such call")
        val REFUSED = Failure("platformRefused", "the system refused the request")
        val UNSUPPORTED = Failure("unsupported", "not available on Android")
        fun failed(message: String) = Failure("failed", message)
    }
}

/** Answers one method call. */
fun interface Reply {
    fun done(value: Any?, failure: Failure?)
}

fun Reply.ok(value: Any? = null) = done(value, null)

fun Reply.fail(failure: Failure) = done(null, failure)

enum class NotificationKind { RINGING, ONGOING, ENDING }

interface PlatformPort {
    /**
     * Makes [r]'s notification the foreground one, of [kind], with the
     * microphone type when [mic]. [onMic] gets whether the microphone type is
     * held (maybe later, when the service starts).
     */
    fun foreground(r: CallRecord, kind: NotificationKind, mic: Boolean, onMic: (Boolean) -> Unit)
    /** The anonymous "Ending call…" notification of an ended call the app has not handled yet. */
    fun ending(t: Tombstone)
    /** Removes a call's notification and cancels its PendingIntents. */
    fun cancel(notificationId: Int)
    fun stopForeground()
    /** Opens the host activity with a neutral launcher intent (design §7.2). */
    fun launchHost(): Boolean
    fun openIncomingScreen(): Boolean
    fun canUseFullScreenIntent(): Boolean
    fun openFullScreenIntentSettings(): Boolean
}

interface AudioPort {
    fun isMicrophoneMute(): Boolean
    fun unmuteMicrophone()
}

fun interface Cancellable {
    fun cancel()
}

interface SchedulerPort {
    fun after(ms: Long, block: () -> Unit): Cancellable
}

/** Host activity state, set by HostTracker. */
class HostState {
    var alive = false
    var resumed = false
}

class CallController(
    private val config: CallKitConfig,
    private val anonymousLabel: String,
    private val telecom: TelecomPort,
    private val platform: PlatformPort,
    private val ringer: RingerPort,
    private val tones: TonePort,
    private val audio: AudioPort,
    private val scheduler: SchedulerPort,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
) {
    val store = CallStore()
    val hub = EventHub()
    val grant = AcceptGrant()
    val host = HostState()

    private val controls = HashMap<String, TelecomControl>()
    /** Calls ended before Telecom added them: disconnect on add. */
    private val disconnectOnAdd = HashMap<String, Int>()
    private val ringTimers = HashMap<String, Cancellable>()
    /** Replies of reports of an id Telecom is still adding: same result as the first. */
    private val addWaiters = HashMap<String, MutableList<Reply>>()
    /** Callers of an answer already on its way to Telecom: one request, one result. */
    private val answering = HashMap<String, MutableList<(Boolean) -> Unit>>()
    private val observers = LinkedHashSet<() -> Unit>()
    private var registered = false
    private var nextNotificationId = 7_100

    /** Activities follow the calls through this (incoming screen, answer, decline). */
    fun observe(observer: () -> Unit) {
        observers.add(observer)
    }

    fun unobserve(observer: () -> Unit) {
        observers.remove(observer)
    }

    private fun changed() {
        observers.toList().forEach { it() }
    }

    /** Once per process and only with no call alive (A-03). */
    fun registerIfIdle(): Boolean {
        if (!registered && store.liveRecords.isEmpty()) registered = telecom.register()
        return registered
    }

    // region Dart API

    fun reportIncoming(id: String, extra: Map<String, String>, reply: Reply) {
        when (store.admit(id)) {
            Admission.SAME_LIVE -> {
                val waiting = addWaiters[id]
                return when {
                    // The id is a live outgoing call: not this incoming call.
                    store.live(id)?.direction != CallDirection.INCOMING -> reply.fail(Failure.BUSY)
                    waiting != null -> waiting.add(reply).let { }
                    else -> reply.ok()
                }
            }
            Admission.ALREADY_ENDED -> return reply.fail(Failure.ALREADY_ENDED)
            Admission.BUSY -> {
                Diag.info("report refused: busy")
                return reply.fail(Failure.BUSY)
            }
            Admission.NEW -> Unit
        }
        if (!registerIfIdle()) return reply.fail(Failure.failed("Telecom registration failed"))
        val r = CallRecord(id, CallDirection.INCOMING, CallPhase.RINGING, extra, null, clock(), nextNotificationId++)
        store.insert(r)
        startRingTimer(r)
        Diag.info("report ${r.tag}")
        addWaiters[id] = mutableListOf(reply)
        telecom.addCall(CallSpec(id, true, anonymousLabel), Events(r) { failure ->
            addWaiters.remove(id)?.forEach { if (failure == null) it.ok() else it.fail(failure) }
        })
    }

    fun startOutgoing(id: String, label: String?, reply: Reply) {
        when (store.admit(id)) {
            Admission.SAME_LIVE ->
                return if (store.live(id)?.direction == CallDirection.OUTGOING) reply.ok() else reply.fail(Failure.BUSY)
            Admission.ALREADY_ENDED -> return reply.fail(Failure.ALREADY_ENDED)
            Admission.BUSY -> {
                Diag.info("start refused: busy")
                return reply.fail(Failure.BUSY)
            }
            Admission.NEW -> Unit
        }
        if (!registerIfIdle()) return reply.fail(Failure.failed("Telecom registration failed"))
        val r = CallRecord(id, CallDirection.OUTGOING, CallPhase.DIALING, emptyMap(), label, clock(), nextNotificationId++)
        store.insert(r)
        Diag.info("start ${r.tag}")
        telecom.addCall(CallSpec(id, false, anonymousLabel), Events(r) { failure ->
            if (failure == null) reply.ok() else reply.fail(failure)
        })
    }

    fun reportConnecting(id: String, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        if (r.direction == CallDirection.OUTGOING && r.phase == CallPhase.DIALING) {
            r.phase = CallPhase.CONNECTING
            r.bump()
        }
        reply.ok()
    }

    fun reportConnected(id: String, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        if (r.phase != CallPhase.ACTIVE) {
            r.phase = CallPhase.ACTIVE
            r.bump()
            controls[id]?.let { c -> scope.launch { if (!c.setActive()) Diag.error("setActive refused ${r.tag}") } }
            Diag.info("connected ${r.tag}")
        }
        reply.ok()
    }

    fun updateLabel(id: String, label: String, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        // Memory only: the incoming screen shows it; Telecom and notifications never do (D-15).
        r.label = label
        changed()
        reply.ok()
    }

    fun answer(id: String, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        if (r.direction != CallDirection.INCOMING) return reply.fail(Failure.failed("not an incoming call"))
        if (r.answered) return reply.ok()
        // Only a visible host may answer: an answer from the background keeps
        // no microphone on Android 17 (S-2 ③, design §7.1).
        if (!host.resumed) return reply.fail(Failure.REFUSED)
        answerVisible(r) { ok -> if (ok) reply.ok() else reply.fail(Failure.REFUSED) }
    }

    fun setMuted(id: String, muted: Boolean, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        r.muted = muted
        r.muteSource = MuteSource.APP
        r.bump()
        hub.post(CallEventWire.muteChanged(r), r.id, clock())
        // The app's unmute also clears a device-wide mute a remote screen set (D-19).
        if (!muted && audio.isMicrophoneMute()) audio.unmuteMicrophone()
        reply.ok()
    }

    fun setSpeaker(id: String, on: Boolean, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        val control = controls[id] ?: return reply.fail(Failure.REFUSED)
        val target: AudioRoute? = if (on) {
            AudioRoute.SPEAKER
        } else {
            // Back to the endpoint before the speaker, else Bluetooth → wired → earpiece (F5-08).
            listOfNotNull(r.routeBeforeSpeaker, AudioRoute.BLUETOOTH, AudioRoute.WIRED, AudioRoute.RECEIVER)
                .firstOrNull { it != AudioRoute.SPEAKER && it in control.routes }
        }
        if (target == null) return reply.fail(Failure.REFUSED)
        if (on && r.route != AudioRoute.SPEAKER) r.routeBeforeSpeaker = r.route
        if (target == r.route) {
            echoRoute(r)
            return reply.ok()
        }
        scope.launch {
            when (control.requestRoute(target)) {
                RouteResult.DONE -> {
                    // A request, not a change: the endpoint flow sends the change
                    // when Telecom has moved (design §5). core-telecom answers
                    // before it moves, so an echo here would carry the old route.
                    reply.ok()
                }
                RouteResult.NO_ENDPOINT, RouteResult.REFUSED -> reply.fail(Failure.REFUSED)
            }
        }
    }

    fun endCall(id: String, cause: EndCause, reply: Reply) {
        val r = store.live(id)
        if (r == null) {
            if (store.tombstone(id) == null && !store.isRecentlyEnded(id)) {
                // An end before the report (design §4.1): a late report must not ring.
                store.rememberEnded(id, clock())
                scheduleExpiry()
            }
            return reply.ok()
        }
        endWithTelecom(r, cause)
        reply.ok()
    }

    fun acknowledge(id: String, kind: AckKind, reply: Reply) {
        val notificationId = store.tombstone(id)?.notificationId
        store.acknowledge(id, kind)
        // A tombstone fully handled is gone: its notification and intents too (§7.2).
        if (notificationId != null && store.tombstone(id) == null) platform.cancel(notificationId)
        hub.purge(store::hasCall, clock())
        settleForeground()
        reply.ok()
    }

    fun calls(): List<Map<String, Any?>> {
        store.expire(clock())
        return store.snapshots()
    }

    fun playTone(id: String, tone: CallTone, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        r.tone = tone
        tones.play(tone)
        reply.ok()
    }

    fun stopTone(id: String, reply: Reply) {
        store.live(id)?.let {
            if (it.tone != null) {
                it.tone = null
                tones.stop()
            }
        }
        reply.ok()
    }

    fun showIncomingScreen(id: String, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        if (r.direction != CallDirection.INCOMING || r.phase != CallPhase.RINGING || !host.resumed) {
            return reply.fail(Failure.REFUSED)
        }
        if (platform.openIncomingScreen()) reply.ok() else reply.fail(Failure.REFUSED)
    }

    fun canUseFullScreenIntent(): Boolean = platform.canUseFullScreenIntent()

    fun openFullScreenIntentSettings(): Boolean = platform.openFullScreenIntentSettings()

    // endregion

    // region Activities and lifecycle

    /** The ringing call the incoming screen shows, if any. */
    val ringingCall: CallRecord?
        get() = store.liveRecord?.takeIf { it.direction == CallDirection.INCOMING && it.phase == CallPhase.RINGING }

    /** Answer from a plugin Activity the user sees (design §7.3). */
    fun answerFromUi(id: String) {
        val r = store.live(id) ?: return
        if (r.direction != CallDirection.INCOMING || r.answered) return
        grant.acceptPending(id, clock())
        scheduler.after(AcceptGrant.PENDING_LIFETIME_MS) { grant.expire(clock()) }
        answerVisible(r) { ok -> if (!ok) grant.callEnded(id) }
        if (!host.resumed) platform.launchHost()
    }

    /** Decline or hang up from a plugin Activity or notification (design §7.4). */
    fun declineFromUi(id: String) {
        val r = store.live(id) ?: return
        val cause = if (r.direction == CallDirection.INCOMING && !r.answered) EndCause.DECLINED_BY_USER else EndCause.ENDED_BY_USER
        endWithTelecom(r, cause)
    }

    /**
     * Decline or hang up from a plugin screen the user sees (the full-screen
     * incoming screen, DeclineActivity). Returns whether the host must open:
     * without the main engine nobody would tell the caller (§7.4, S-4). The
     * caller opens it from its own visible Activity.
     */
    fun declineFromScreen(id: String): Boolean {
        if (store.live(id) == null) return false
        declineFromUi(id)
        return !host.alive
    }

    /**
     * The host attached or went away: the live call's notification is built
     * again, so its decline / hang up takes the path that works now (§7.4).
     */
    fun onHostChanged() {
        val r = store.liveRecord ?: return
        if (!r.added) return
        val ringing = r.direction == CallDirection.INCOMING && r.phase == CallPhase.RINGING
        val kind = if (ringing) NotificationKind.RINGING else NotificationKind.ONGOING
        platform.foreground(r, kind, r.micHeld) { held -> if (held) r.micHeld = true }
    }

    fun onHostResumed() {
        grant.expire(clock())
        // A microphone type Android refused earlier is asked for again (F5-10).
        store.liveRecord?.let { r ->
            if ((r.answered || r.direction == CallDirection.OUTGOING) && !r.micHeld) {
                platform.foreground(r, NotificationKind.ONGOING, true) { held -> r.micHeld = held }
            }
        }
        changed()
    }

    /** The app was swiped away: a call under way ends as the user's (design §4.3). */
    fun onTaskRemoved() {
        val r = store.liveRecord ?: return
        if (r.answered || r.direction == CallDirection.OUTGOING) endWithTelecom(r, EndCause.ENDED_BY_USER)
    }

    // endregion

    // region Telecom

    private inner class Events(private val r: CallRecord, private val done: (Failure?) -> Unit) : TelecomEvents {
        private var replied = false

        private fun reply(failure: Failure?) {
            if (replied) return
            replied = true
            done(failure)
        }

        override fun onAdded(control: TelecomControl) {
            disconnectOnAdd.remove(r.id)?.let { code ->
                // Ended while Telecom was adding it.
                scope.launch { control.disconnect(code) }
                reply(Failure.ALREADY_ENDED)
                return
            }
            if (store.live(r.id) !== r) {
                scope.launch { control.disconnect(DisconnectCause.LOCAL) }
                reply(Failure.ALREADY_ENDED)
                return
            }
            controls[r.id] = control
            r.added = true
            if (r.direction == CallDirection.INCOMING) {
                // Ringing: phoneCall only — the microphone is refused while ringing (S-2 ②).
                platform.foreground(r, NotificationKind.RINGING, false) { held -> r.micHeld = held }
                ringer.start()
                r.bump()
                hub.post(CallEventWire.shown(r), r.id, clock())
                Diag.info("shown ${r.tag}")
            } else {
                // startOutgoing is called while the app is visible: microphone at start.
                grant.callUnderWay(r.id)
                platform.foreground(r, NotificationKind.ONGOING, true) { held -> r.micHeld = held }
            }
            // Notifications of ended calls give way to this call's (§7.2).
            settleForeground()
            changed()
            reply(null)
        }

        override fun onAddFailed() {
            disconnectOnAdd.remove(r.id)
            if (store.live(r.id) === r) {
                Diag.error("Telecom refused ${r.tag}")
                cancelRing(r.id)
                store.remove(r.id)
                // An incoming id Telecom refused must not ring again from a late push.
                if (r.direction == CallDirection.INCOMING) {
                    store.rememberEnded(r.id, clock())
                    scheduleExpiry()
                }
                changed()
            }
            reply(Failure.failed("Telecom refused the call"))
        }

        override fun onAnswer() {
            if (store.live(r.id) !== r || r.answered) return
            // Bluetooth, watch, car: the microphone type is allowed in this
            // callback (S-2 ④); attach it before anything else.
            platform.foreground(r, NotificationKind.ONGOING, true) { held -> r.micHeld = held }
            markAnswered(r)
            if (!host.resumed) platform.launchHost()
        }

        override fun onDisconnect(code: Int) {
            if (store.live(r.id) !== r) return
            controls.remove(r.id)
            // core-telecom's legacy path reports REJECTED for Telecom's reject
            // (watch, car, Bluetooth — CallSessionLegacy.onReject) and LOCAL for
            // its other ends: only a reject is the user's decline (§4.3).
            val ringing = r.direction == CallDirection.INCOMING && r.phase == CallPhase.RINGING
            val cause = when {
                ringing && code == DisconnectCause.REJECTED -> EndCause.DECLINED_BY_USER
                ringing -> EndCause.UNANSWERED
                else -> EndCause.ENDED_BY_USER
            }
            finish(r, cause)
        }

        override fun onRoute(route: AudioRoute) {
            if (store.live(r.id) !== r || route == r.route) return
            r.route = route
            r.bump()
            hub.post(CallEventWire.routeChanged(r, route), r.id, clock())
        }

        override fun onMuted(muted: Boolean) {
            if (store.live(r.id) !== r) return
            onTelecomMuted(r, muted)
        }

        override fun onFinished() {
            controls.remove(r.id)
            if (store.live(r.id) === r) onDisconnect(DisconnectCause.LOCAL)
        }
    }

    /**
     * Telecom's device-wide mute (design §7.5, D-19): a remote screen's mute
     * mutes the call as the system's; an unmute only undoes a system mute, so a
     * mute the user set in the app is never opened by audioswitch (R-08).
     */
    internal fun onTelecomMuted(r: CallRecord, muted: Boolean) {
        if (muted) {
            if (r.muted && r.muteSource == MuteSource.SYSTEM) return
            if (r.muted) return
            r.muted = true
            r.muteSource = MuteSource.SYSTEM
            r.bump()
            hub.post(CallEventWire.muteChanged(r), r.id, clock())
        } else if (r.muted && r.muteSource == MuteSource.SYSTEM) {
            r.muted = false
            r.bump()
            hub.post(CallEventWire.muteChanged(r), r.id, clock())
        }
    }

    // endregion

    // region Internals

    private fun liveOrFail(id: String, reply: Reply): CallRecord? {
        store.live(id)?.let { return it }
        reply.fail(if (store.tombstone(id) != null || store.isRecentlyEnded(id)) Failure.ALREADY_ENDED else Failure.UNKNOWN)
        return null
    }

    /** Microphone first, from the visible window, then Telecom's answer (P5-05). */
    private fun answerVisible(r: CallRecord, done: (Boolean) -> Unit) {
        answering[r.id]?.let {
            it.add(done)
            return
        }
        val control = controls[r.id] ?: return done(false)
        answering[r.id] = mutableListOf(done)
        platform.foreground(r, NotificationKind.RINGING, true) { held -> r.micHeld = held }
        scope.launch {
            val ok = control.answer()
            if (!ok) Diag.error("answer refused ${r.tag}")
            if (ok && store.live(r.id) === r && !r.answered) markAnswered(r)
            answering.remove(r.id)?.forEach { it(ok) }
        }
    }

    private fun markAnswered(r: CallRecord) {
        r.answered = true
        r.phase = CallPhase.CONNECTING
        r.pendingAcks.add(AckKind.ANSWERED)
        cancelRing(r.id)
        ringer.stop()
        r.bump()
        hub.post(CallEventWire.answered(r), r.id, clock())
        grant.callUnderWay(r.id)
        platform.foreground(r, NotificationKind.ONGOING, !r.micHeld) { held -> if (held) r.micHeld = true }
        Diag.info("answered ${r.tag}")
        changed()
    }

    private fun echoRoute(r: CallRecord) {
        r.bump()
        hub.post(CallEventWire.routeChanged(r, r.route ?: AudioRoute.RECEIVER), r.id, clock())
    }

    private fun startRingTimer(r: CallRecord) {
        ringTimers[r.id] = scheduler.after(config.ringSeconds * 1000L) {
            ringTimers.remove(r.id)
            if (store.live(r.id) === r && !r.answered) {
                Diag.info("unanswered ${r.tag}")
                endWithTelecom(r, EndCause.UNANSWERED)
            }
        }
    }

    private fun cancelRing(id: String) {
        ringTimers.remove(id)?.cancel()
    }

    private fun endWithTelecom(r: CallRecord, cause: EndCause) {
        val code = disconnectCode(cause)
        val control = controls.remove(r.id)
        if (control != null) {
            scope.launch { control.disconnect(code) }
        } else if (!r.added) {
            disconnectOnAdd[r.id] = code
        }
        finish(r, cause)
    }

    private fun finish(r: CallRecord, cause: EndCause) {
        cancelRing(r.id)
        ringer.stop()
        if (r.tone != null) {
            r.tone = null
            tones.stop()
        }
        val t = store.end(r, cause, clock())
        grant.callEnded(r.id)
        hub.post(CallEventWire.ended(t), t.id, clock())
        Diag.info("ended ${r.tag} ${cause.wire}")
        scheduleExpiry()
        settleForeground()
        changed()
    }

    /** Keeps the service while a call is alive or an end is not handled yet (A-09); else stops it. */
    private fun settleForeground() {
        // Only a call that was shown kept the service; it stays until the app
        // handled the end. While another call is alive its notification is the
        // only one.
        val idle = store.liveRecords.isEmpty()
        val pending = store.tombstoneList.filter { it.shown && AckKind.ENDED in it.pendingAcks }
        for (t in store.tombstoneList) {
            if (idle && t in pending) platform.ending(t) else platform.cancel(t.notificationId)
        }
        if (idle && pending.isEmpty()) platform.stopForeground()
    }

    private fun scheduleExpiry() {
        scheduler.after(CallStore.ENDED_LIFETIME_MS + 100) {
            val ended = store.tombstoneList.map { it.notificationId }
            store.expire(clock())
            val left = store.tombstoneList.map { it.notificationId }.toSet()
            ended.filter { it !in left }.forEach { platform.cancel(it) }
            hub.purge(store::hasCall, clock())
            settleForeground()
        }
    }

    // endregion

    companion object {
        /** EndCause → android.telecom.DisconnectCause code (design §4.3). */
        fun disconnectCode(cause: EndCause): Int = when (cause) {
            EndCause.DECLINED_BY_USER -> DisconnectCause.REJECTED
            EndCause.ENDED_BY_USER, EndCause.ENDED_BY_APP -> DisconnectCause.LOCAL
            EndCause.REMOTE_ENDED -> DisconnectCause.REMOTE
            EndCause.UNANSWERED -> DisconnectCause.MISSED
            EndCause.FAILED -> DisconnectCause.ERROR
            EndCause.ANSWERED_ELSEWHERE -> DisconnectCause.ANSWERED_ELSEWHERE
            EndCause.RESET -> DisconnectCause.OTHER
        }
    }
}
