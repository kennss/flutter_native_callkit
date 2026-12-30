/**
 * @file        CallController.kt
 * @description Drives Telecom, the call service, notifications, the ringer, tones, the lock-screen grant and
 *              the events for every call on Android (design §4, §5, §7). Main thread only. Method-channel
 *              calls, the plugin's Activities and Telecom callbacks all arrive here.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-30 (one incoming UI at a time — design §7.2: the ringing notification shows a banner only
 *              while the incoming screen is not in front; applyRingingNotice). Earlier 2026-12-21 (proximity: applyProximity holds the proximity screen-off while the live call is on the
 *              earpiece and not ringing in, from changed() and onRoute — design 2026-12-21-call-proximity-design.md
 *              §3). Earlier 2026-12-19 (SnowChat P4 review round 2: a second report of a live incoming id adds the extra
 *              entries the record lacks — the push nonce a cancel push is matched with, when the app reported
 *              first). Earlier 2026-12-18 (design 7th: one CallSession per call, the record ends before Telecom is disconnected,
 *              outgoing adds share the first result, an error while showing ends the call failed,
 *              reportConnected needs an answer, a label change bumps seq, notification ids in a range never
 *              shared with a call still kept, an answer that cannot start or whose call ends is answered)
 *
 * @functions
 *  - CallController.reportIncoming / startOutgoing / reportConnecting / reportConnected / updateLabel / answer /
 *    setMuted / setSpeaker / endCall / acknowledge / calls / playTone / stopTone / showIncomingScreen: the Dart API
 *  - CallController.answerFromUi(id) / declineFromUi(id): the plugin's Activities (visible windows)
 *  - CallController.mergeExtra(record, extra): a second report of a live incoming id adds the extra it lacks
 *  - CallController.onHostResumed() / onTaskRemoved(): host and service lifecycle
 *  - CallController.disconnectCode(cause): EndCause → android.telecom.DisconnectCause code
 *  - Failure / Reply: the method-channel error codes and the single reply
 *  - PlatformPort / SchedulerPort / AudioPort: what the controller asks of Android (fakes in tests)
 *  - HostState / MutableHostState: the host activity, read live (HostTracker in the app, a settable one in tests)
 *  - CallSession: the plumbing of one call's requests in flight (design §7.7)
 *  - CallController.onIncomingScreen(screen, inFront): the incoming screen came to the front or left it
 *  - CallController.onDisplayBack(screen): the display is on again after the screen left the front with it off
 *  - CallController.applyRingingNotice(record): banner or no banner for the ringing call (design §7.2)
 *  - CallController.applyProximity(): the proximity screen-off follows wantsProximity of the live call (Proximity.kt)
 */

package com.calidalab.nativecallkit

import android.telecom.DisconnectCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A method-channel error (Docs/PROTOCOL.md §1). Messages are fixed texts (I-6). */
data class Failure(val code: String, val message: String) {
    companion object {
        val INVALID = Failure("invalidId", "invalid id")
        val INVALID_ARGUMENT = Failure("invalidArgument", "invalid argument")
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

enum class NotificationKind {
    /** Ringing: a banner over what the user is doing, or the full-screen intent on a locked phone. */
    RINGING,
    /** Ringing with the incoming screen in front (or about to be): in the shade only, no banner over the screen. */
    RINGING_QUIET,
    ONGOING,
    ENDING,
}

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
    /** The display is on and no lock screen is up: a notification shows as a banner, not as the full screen. */
    fun phoneInUse(): Boolean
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

/** The host activity, read live (design §7.7): HostTracker in the app. */
interface HostState {
    /** A host activity exists and is not finishing (its engine is attached). */
    val alive: Boolean
    /** A host activity is resumed (the app is visible). */
    val resumed: Boolean
}

/** A HostState the tests set. */
class MutableHostState : HostState {
    override var alive = false
    override var resumed = false
}

class CallController(
    private val config: CallKitConfig,
    private val anonymousLabel: String,
    private val telecom: TelecomPort,
    private val platform: PlatformPort,
    private val ringer: RingerPort,
    private val tones: TonePort,
    private val audio: AudioPort,
    private val proximity: ProximityPort,
    private val scheduler: SchedulerPort,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    val host: HostState = MutableHostState(),
) {
    val store = CallStore()
    val hub = EventHub()
    val grant = AcceptGrant()

    /**
     * The plumbing of one call's requests in flight (design §7.7): not call
     * state (that is the store's), made with the record and dropped in one
     * place when the call ends or its add fails.
     */
    private class CallSession(val events: Events) {
        var control: TelecomControl? = null
        var ringTimer: Cancellable? = null
        /** Replies waiting for Telecom's add: they all get its result; null once it came. */
        var addReplies: MutableList<Reply>? = null
        /** Running while the incoming screen may still open: the banner waits for it (design §7.2). */
        var screenWait: Cancellable? = null
        /** The app asked for the incoming screen (showIncomingScreen): the banner waits longer, once per call. */
        var screenAsked = false
        /** The incoming screen was in front, so the full-screen intent has nothing left to open. */
        var screenSeen = false
        /** The ringing notification was last posted without a banner. */
        var quiet = false
        /** Callers of an answer already on its way to Telecom: one request, one result (null = answered). */
        var answering: MutableList<(Failure?) -> Unit>? = null
    }

    private val sessions = HashMap<String, CallSession>()
    private val observers = LinkedHashSet<() -> Unit>()
    private var registered = false
    private var notificationTurn = 0

    /** Activities follow the calls through this (incoming screen, answer, decline). */
    fun observe(observer: () -> Unit) {
        observers.add(observer)
    }

    fun unobserve(observer: () -> Unit) {
        observers.remove(observer)
    }

    private fun changed() {
        applyProximity()
        observers.toList().forEach { it() }
    }

    /** The incoming screens in front, by the token each Activity keeps over a rotation. */
    private val screens = HashSet<Any>()

    /**
     * The incoming screen came to the front or left it. A screen of the call before may leave after this call's
     * came, so each is counted by its own [screen] token.
     */
    fun onIncomingScreen(screen: Any, inFront: Boolean) {
        val changed = if (inFront) screens.add(screen) else screens.remove(screen)
        if (!changed) return
        val r = ringingCall ?: return
        if (inFront) {
            stopScreenWait(r.id)
            sessions[r.id]?.screenSeen = true
        }
        applyRingingNotice(r)
    }

    /**
     * The display is back on after [screen] left the front with it off. Mostly the screen is back at once; if it is
     * not (something else opened over it), the call is shown as if no screen had come yet.
     */
    fun onDisplayBack(screen: Any) {
        if (!screens.remove(screen) || screens.isNotEmpty()) return
        val r = ringingCall ?: return
        sessions[r.id]?.screenSeen = false
        waitForScreen(r, SCREEN_START_MS)
    }

    /**
     * One incoming UI at a time (design §7.2): with the incoming screen in front, a banner of the same call would
     * lie over it. The banner is for a user who does not see the screen — none opened, or the user left it while the
     * call still rings.
     */
    private fun applyRingingNotice(r: CallRecord) {
        val s = sessions[r.id] ?: return
        // Not shown yet, over, or answered: another place posts its notification.
        if (store.live(r.id) !== r || !r.added || r.phase != CallPhase.RINGING || s.answering != null) return
        if (s.quiet == wantsQuiet(s)) return
        postRinging(r, r.micHeld) { held -> r.micHeld = held }
    }

    private fun wantsQuiet(s: CallSession): Boolean = screens.isNotEmpty() || s.screenWait != null

    /** Posts the ringing notification as the rule wants it now. */
    private fun postRinging(r: CallRecord, mic: Boolean, onMic: (Boolean) -> Unit = { held -> if (held) r.micHeld = true }) {
        val s = sessions[r.id]
        val wasQuiet = s?.quiet == true
        val quiet = s != null && wantsQuiet(s)
        s?.quiet = quiet
        if (quiet) return platform.foreground(r, NotificationKind.RINGING_QUIET, mic, onMic)
        // The user left the screen on the lock screen: the call's card is there. An alert would not show as a banner,
        // but would light the display again at the next press of the power button.
        val leftOnLockScreen = s?.screenSeen == true && !platform.phoneInUse()
        if (!wasQuiet || leftOnLockScreen) return platform.foreground(r, NotificationKind.RINGING, mic, onMic)
        // As a new notification: for an updated one Android shows no banner a second time and never opens the full
        // screen — also not when the display goes off a moment after this post.
        val old = r.notificationId
        r.notificationId = nextNotificationId()
        platform.foreground(r, NotificationKind.RINGING, mic, onMic)
        platform.cancel(old)
    }

    /** Holds the banner back for [ms]: the incoming screen may be about to open. */
    private fun waitForScreen(r: CallRecord, ms: Long) {
        val s = sessions[r.id] ?: return
        s.screenWait?.cancel()
        s.screenWait = scheduler.after(ms) {
            s.screenWait = null
            applyRingingNotice(r)
        }
    }

    private fun stopScreenWait(id: String) {
        sessions[id]?.let {
            it.screenWait?.cancel()
            it.screenWait = null
        }
    }

    /** What the proximity port was last told; the port is called only when the rule's answer changes. */
    private var proximityHeld = false

    /**
     * The one place the proximity screen-off follows the call (proximity design §3.2): every state change goes
     * through changed(), a route change through onRoute. A route leaving the earpiece turns the screen on at
     * once; a call that ended lets it come on when the phone leaves the ear.
     */
    private fun applyProximity() {
        val live = store.liveRecord
        val want = wantsProximity(live)
        if (want == proximityHeld) return
        proximityHeld = want
        if (want) proximity.hold() else proximity.release(screenOnNow = live != null)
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
                val live = store.live(id)
                // The id is a live outgoing call: not this incoming call.
                if (live?.direction != CallDirection.INCOMING) return reply.fail(Failure.BUSY)
                mergeExtra(live, extra)
                return joinAdd(id, reply)
            }
            Admission.ALREADY_ENDED -> return reply.fail(Failure.ALREADY_ENDED)
            Admission.BUSY -> {
                Diag.info("report refused: busy")
                return reply.fail(Failure.BUSY)
            }
            Admission.NEW -> Unit
        }
        if (!registerIfIdle()) return reply.fail(Failure.failed("Telecom registration failed"))
        val r = CallRecord(id, CallDirection.INCOMING, CallPhase.RINGING, extra, null, nextNotificationId())
        val events = open(r, reply)
        startRingTimer(r)
        Diag.info("report ${r.tag}")
        telecom.addCall(CallSpec(id, true, anonymousLabel), events)
    }

    fun startOutgoing(id: String, label: String?, reply: Reply) {
        when (store.admit(id)) {
            Admission.SAME_LIVE -> {
                val live = store.live(id)
                if (live?.direction != CallDirection.OUTGOING) return reply.fail(Failure.BUSY)
                // Same id again: only a new label (Docs/PROTOCOL.md §3).
                if (label != null && label != live.label) {
                    live.label = label
                    live.bump()
                    changed()
                }
                return joinAdd(id, reply)
            }
            Admission.ALREADY_ENDED -> return reply.fail(Failure.ALREADY_ENDED)
            Admission.BUSY -> {
                Diag.info("start refused: busy")
                return reply.fail(Failure.BUSY)
            }
            Admission.NEW -> Unit
        }
        if (!registerIfIdle()) return reply.fail(Failure.failed("Telecom registration failed"))
        val r = CallRecord(id, CallDirection.OUTGOING, CallPhase.DIALING, emptyMap(), label, nextNotificationId())
        val events = open(r, reply)
        Diag.info("start ${r.tag}")
        telecom.addCall(CallSpec(id, false, anonymousLabel), events)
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
        // States run in order: an incoming call is active only after its answer (Docs/PROTOCOL.md §3).
        if (r.direction == CallDirection.INCOMING && !r.answered) return reply.fail(Failure.failed("not answered"))
        if (r.phase != CallPhase.ACTIVE) {
            r.phase = CallPhase.ACTIVE
            r.bump()
            sessions[id]?.control?.let { c -> scope.launch { if (!c.setActive()) Diag.error("setActive refused ${r.tag}") } }
            Diag.info("connected ${r.tag}")
        }
        reply.ok()
    }

    fun updateLabel(id: String, label: String, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        // Memory only: the incoming screen shows it; Telecom and notifications never do (D-15).
        if (label != r.label) {
            r.label = label
            r.bump()
            changed()
        }
        reply.ok()
    }

    fun answer(id: String, reply: Reply) {
        val r = liveOrFail(id, reply) ?: return
        if (r.direction != CallDirection.INCOMING) return reply.fail(Failure.failed("not an incoming call"))
        if (r.answered) return reply.ok()
        // Only a visible host may answer: an answer from the background keeps
        // no microphone on Android 17 (S-2 ③, design §7.1).
        if (!host.resumed) return reply.fail(Failure.REFUSED)
        answerVisible(r) { failure -> if (failure == null) reply.ok() else reply.fail(failure) }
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
        val control = sessions[id]?.control ?: return reply.fail(Failure.REFUSED)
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
        if (notificationId != null && store.tombstone(id) == null) cancelNotification(notificationId)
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
        if (!platform.openIncomingScreen()) return reply.fail(Failure.REFUSED)
        // The running wait gets the time a screen needs to start, once: an app that keeps asking for a screen that
        // never comes does not hold the banner back.
        sessions[r.id]?.let {
            if (!it.screenAsked && it.screenWait != null) waitForScreen(r, SCREEN_START_MS)
            it.screenAsked = true
        }
        reply.ok()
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
        answerVisible(r) { failure -> if (failure != null) grant.callEnded(id) }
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
        if (r.direction == CallDirection.INCOMING && r.phase == CallPhase.RINGING) return postRinging(r, r.micHeld)
        platform.foreground(r, NotificationKind.ONGOING, r.micHeld) { held -> if (held) r.micHeld = true }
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

    private inner class Events(private val r: CallRecord) : TelecomEvents {
        /** Ended before Telecom added it: the code to disconnect with on add. */
        var endedCode: Int? = null

        override fun onAdded(control: TelecomControl) {
            val s = sessions[r.id]
            if (store.live(r.id) !== r || s == null) {
                // Ended while Telecom was adding it; its replies already got alreadyEnded.
                scope.launch { control.disconnect(endedCode ?: DisconnectCause.LOCAL) }
                return
            }
            s.control = control
            try {
                show(r)
            } catch (e: Exception) {
                // A call nobody sees must not stay in Telecom (design §7.1); its
                // tombstone is not "shown", so no "Ending call" follows it.
                Diag.error("call not shown ${r.tag}: ${e.javaClass.simpleName}")
                settleAdd(s, Failure.failed("the call could not be shown"))
                endWithTelecom(r, EndCause.FAILED)
                return
            }
            r.added = true
            // Connected before Telecom added it: Telecom learns it now.
            if (r.phase == CallPhase.ACTIVE) {
                scope.launch { if (!control.setActive()) Diag.error("setActive refused ${r.tag}") }
            }
            settleAdd(s, null)
        }

        override fun onAddFailed() {
            if (store.live(r.id) !== r) return
            Diag.error("Telecom refused ${r.tag}")
            val s = sessions.remove(r.id)
            s?.ringTimer?.cancel()
            s?.screenWait?.cancel()
            store.remove(r.id)
            // An incoming id Telecom refused must not ring again from a late push.
            if (r.direction == CallDirection.INCOMING) {
                store.rememberEnded(r.id, clock())
                scheduleExpiry()
            }
            changed()
            s?.let { settleAdd(it, Failure.failed("Telecom refused the call")) }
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
            applyProximity()
        }

        override fun onMuted(muted: Boolean) {
            if (store.live(r.id) !== r) return
            onTelecomMuted(r, muted)
        }

        /** Telecom no longer has the call: a call still live here ends (design §7.1). */
        override fun onFinished() {
            if (store.live(r.id) === r) onDisconnect(DisconnectCause.LOCAL)
        }
    }

    /** Puts an added call on screen: the ringing UI, or the outgoing call's microphone. */
    private fun show(r: CallRecord) {
        if (r.direction == CallDirection.INCOMING) {
            // Ringing: phoneCall only — the microphone is refused while ringing (S-2 ②).
            // The app in front opens the incoming screen itself (showIncomingScreen): give it the time to ask. Not
            // on a locked phone or with the display off: Android starts the full-screen intent only for a
            // notification's first post, so that one has to be the loud one.
            if (host.resumed && platform.phoneInUse()) {
                waitForScreen(r, if (sessions[r.id]?.screenAsked == true) SCREEN_START_MS else SCREEN_ASK_MS)
            }
            postRinging(r, false) { held -> r.micHeld = held }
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

    /** Inserts a new record with its session; [reply] waits for Telecom's add. */
    private fun open(r: CallRecord, reply: Reply): Events {
        store.insert(r)
        val events = Events(r)
        sessions[r.id] = CallSession(events).also { it.addReplies = mutableListOf(reply) }
        return events
    }

    /**
     * A second report of a live incoming call — the other path's (the push's after the app's, or the reverse) —
     * adds the extra entries the record lacks: the push nonce a cancel push is matched with is in the push's
     * report only (Docs/PROTOCOL.md §2). Entries the record has keep their values; entries that would take the
     * record past CallIds.MAX_EXTRA_ENTRIES are not added. A change bumps seq.
     */
    private fun mergeExtra(r: CallRecord, extra: Map<String, String>) {
        val missing = extra.filterKeys { it !in r.extra }
        if (missing.isEmpty() || r.extra.size + missing.size > CallIds.MAX_EXTRA_ENTRIES) return
        r.extra = r.extra + missing
        r.bump()
    }

    /** A request for a live id: the first request's result if Telecom is still adding it (§7.1). */
    private fun joinAdd(id: String, reply: Reply) {
        val waiting = sessions[id]?.addReplies
        if (waiting != null) waiting.add(reply) else reply.ok()
    }

    /** Answers every reply waiting for the add, once. */
    private fun settleAdd(s: CallSession, failure: Failure?) {
        val replies = s.addReplies ?: return
        s.addReplies = null
        replies.forEach { if (failure == null) it.ok() else it.fail(failure) }
    }

    /**
     * The next notification id in turn from the configured base that no call
     * still kept holds — an ended call keeps its id (and the intents built on
     * it) until it is handled or 35 s passed (design §7.1, Docs/PROTOCOL.md §6).
     * When every id is held, the oldest ended call gives its notification up.
     */
    private fun nextNotificationId(): Int {
        val held = HashSet<Int>()
        store.liveRecords.forEach { held.add(it.notificationId) }
        store.tombstoneList.forEach { held.add(it.notificationId) }
        for (i in 0 until CallNotifications.CALL_IDS) {
            val turn = (notificationTurn + i) % CallNotifications.CALL_IDS
            val id = config.notificationIdBase + turn
            if (id !in held) {
                notificationTurn = (turn + 1) % CallNotifications.CALL_IDS
                return id
            }
        }
        val oldest = store.tombstoneList.minByOrNull { it.endedAtMs } ?: error("no free notification id")
        Diag.info("notification ids all held: the oldest ended call's notification is removed")
        platform.cancel(oldest.notificationId)
        store.releaseNotification(oldest.id)
        return oldest.notificationId
    }

    /** Cancels a notification and its intents; an ended call that gave its id up has none. */
    private fun cancelNotification(id: Int) {
        if (id != CallNotifications.NO_NOTIFICATION) platform.cancel(id)
    }

    /** Microphone first, from the visible window, then Telecom's answer (P5-05). */
    private fun answerVisible(r: CallRecord, done: (Failure?) -> Unit) {
        val s = sessions[r.id] ?: return done(Failure.ALREADY_ENDED)
        s.answering?.let {
            it.add(done)
            return
        }
        val control = s.control ?: return done(Failure.REFUSED)
        try {
            postRinging(r, true) { held -> r.micHeld = held }
        } catch (e: Exception) {
            Diag.error("answer not started ${r.tag}: ${e.javaClass.simpleName}")
            return done(Failure.failed("the call could not be answered"))
        }
        val callers = mutableListOf(done)
        s.answering = callers
        scope.launch {
            val ok = control.answer()
            if (!ok) Diag.error("answer refused ${r.tag}")
            if (ok && store.live(r.id) === r && !r.answered) markAnswered(r)
            // A call that ended meanwhile already answered its callers.
            if (s.answering !== callers) return@launch
            s.answering = null
            callers.forEach { it(if (ok) null else Failure.REFUSED) }
            // Refused: it rings on, and the screen may have gone while the answer was on its way.
            applyRingingNotice(r)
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
        val s = sessions[r.id] ?: return
        s.ringTimer = scheduler.after(config.ringSeconds * 1000L) {
            s.ringTimer = null
            if (store.live(r.id) === r && !r.answered) {
                Diag.info("unanswered ${r.tag}")
                endWithTelecom(r, EndCause.UNANSWERED)
            }
        }
    }

    private fun cancelRing(id: String) {
        sessions[id]?.let {
            it.ringTimer?.cancel()
            it.ringTimer = null
        }
    }

    /**
     * Ends the call here first, then in Telecom (design §7.1): on Main.immediate
     * the disconnect may run Telecom's end of the call (onFinished) before it
     * returns, and that must find the call already ended (I-10).
     */
    private fun endWithTelecom(r: CallRecord, cause: EndCause) {
        val code = disconnectCode(cause)
        val s = sessions[r.id]
        val control = s?.control
        if (control == null) s?.events?.endedCode = code
        finish(r, cause)
        if (control != null) scope.launch { control.disconnect(code) }
    }

    /** Ends a live record once; a call already ended does nothing (I-10). */
    private fun finish(r: CallRecord, cause: EndCause) {
        if (store.live(r.id) !== r) return
        val s = sessions.remove(r.id)
        s?.ringTimer?.cancel()
        s?.screenWait?.cancel()
        // Requests still waiting for Telecom: the call is over.
        s?.let { settleAdd(it, Failure.ALREADY_ENDED) }
        s?.answering?.let { callers ->
            s.answering = null
            callers.forEach { it(Failure.ALREADY_ENDED) }
        }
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
            if (idle && t in pending) platform.ending(t) else cancelNotification(t.notificationId)
        }
        if (idle && pending.isEmpty()) platform.stopForeground()
    }

    private fun scheduleExpiry() {
        scheduler.after(CallStore.ENDED_LIFETIME_MS + 100) {
            val ended = store.tombstoneList.map { it.notificationId }
            store.expire(clock())
            val left = store.tombstoneList.map { it.notificationId }.toSet()
            ended.filter { it !in left }.forEach { cancelNotification(it) }
            hub.purge(store::hasCall, clock())
            settleForeground()
        }
    }

    // endregion

    companion object {
        /** With the app in front, how long the banner waits for showIncomingScreen (device log: asked after 10 ms). */
        const val SCREEN_ASK_MS = 500L
        /** After showIncomingScreen, how long the banner waits for the screen to start. */
        const val SCREEN_START_MS = 2_000L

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
