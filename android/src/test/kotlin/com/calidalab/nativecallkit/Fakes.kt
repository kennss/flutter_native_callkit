/**
 * @file        Fakes.kt
 * @description Test doubles for the Android controller: Telecom, one added call, the platform (service,
 *              notifications, Activities), ringer, tones, the device mute and a manual clock/scheduler.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-30 (FakePlatform.inUse). Earlier 2026-12-21 (FakeProximity — proximity design §5). Earlier 2026-12-18 (design 7th: generated ids, a settable host, a reentrant disconnect, a platform that
 *              throws while showing)
 *
 * @functions
 *  - FakeTelecom / FakeControl: addCall records the events object; the test drives Telecom
 *  - FakePlatform: records foreground requests (kind, mic) in order with the other calls
 *  - FakeProximity: records hold / release (now or when the phone leaves the ear)
 *  - ManualScheduler: timers fired by advance(ms)
 *  - Rig: a CallController wired to the fakes, with its events and helpers
 */

package com.calidalab.nativecallkit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

class FakeControl : TelecomControl {
    var answerOk = true
    val disconnects = mutableListOf<Int>()
    var setActiveCalls = 0
    override var routes: List<AudioRoute> = listOf(AudioRoute.RECEIVER, AudioRoute.SPEAKER)
    val routeRequests = mutableListOf<AudioRoute>()
    var routeResult = RouteResult.DONE
    var log: MutableList<String>? = null
    /** Runs inside disconnect, as Telecom may on Main.immediate (the call's end reaching us before it returns). */
    var duringDisconnect: ((Int) -> Unit)? = null

    override suspend fun answer(): Boolean {
        log?.add("telecom.answer")
        return answerOk
    }

    override suspend fun setActive(): Boolean {
        setActiveCalls++
        return true
    }

    override suspend fun disconnect(code: Int): Boolean {
        disconnects.add(code)
        duringDisconnect?.invoke(code)
        return true
    }

    override suspend fun requestRoute(route: AudioRoute): RouteResult {
        routeRequests.add(route)
        return routeResult
    }
}

class FakeTelecom : TelecomPort {
    var registerOk = true
    var registers = 0
    val added = mutableListOf<Pair<CallSpec, TelecomEvents>>()

    override fun register(): Boolean {
        registers++
        return registerOk
    }

    override fun addCall(spec: CallSpec, events: TelecomEvents) {
        added.add(spec to events)
    }

    fun events(i: Int = added.lastIndex) = added[i].second
}

class FakePlatform(private val log: MutableList<String>) : PlatformPort {
    var micAllowed = true
    /** foreground throws, as a refused notification or service would (design §7.1). */
    var failForeground = false
    val foregrounds = mutableListOf<Pair<NotificationKind, Boolean>>()
    val ending = mutableListOf<Int>()
    val cancelled = mutableListOf<Int>()
    var stops = 0
    var hostLaunches = 0
    var incomingScreens = 0
    var inUse = true

    override fun foreground(r: CallRecord, kind: NotificationKind, mic: Boolean, onMic: (Boolean) -> Unit) {
        if (failForeground) throw IllegalStateException("refused")
        foregrounds.add(kind to mic)
        log.add("foreground ${kind.name} mic=$mic")
        onMic(mic && micAllowed)
    }

    override fun ending(t: Tombstone) {
        ending.add(t.notificationId)
    }

    override fun cancel(notificationId: Int) {
        cancelled.add(notificationId)
    }

    override fun stopForeground() {
        stops++
    }

    override fun launchHost(): Boolean {
        hostLaunches++
        return true
    }

    override fun openIncomingScreen(): Boolean {
        incomingScreens++
        return true
    }

    override fun phoneInUse() = inUse
    override fun canUseFullScreenIntent() = true
    override fun openFullScreenIntentSettings() = true
}

class FakeRinger : RingerPort {
    var ringing = false
    var starts = 0
    override fun start() {
        ringing = true
        starts++
    }
    override fun stop() {
        ringing = false
    }
}

class FakeTones : TonePort {
    val played = mutableListOf<CallTone>()
    var stops = 0
    override fun play(tone: CallTone) {
        played.add(tone)
    }
    override fun stop() {
        stops++
    }
}

class FakeAudio : AudioPort {
    var globalMute = false
    override fun isMicrophoneMute() = globalMute
    override fun unmuteMicrophone() {
        globalMute = false
    }
}

/** Records the proximity calls: "hold", "release:now", "release:far". */
class FakeProximity : ProximityPort {
    val calls = mutableListOf<String>()
    override fun hold() {
        calls.add("hold")
    }
    override fun release(screenOnNow: Boolean) {
        calls.add(if (screenOnNow) "release:now" else "release:far")
    }
}

class ManualScheduler : SchedulerPort {
    private class Timer(val at: Long, val block: () -> Unit) {
        var cancelled = false
    }

    var now = 0L
    private val timers = mutableListOf<Timer>()

    override fun after(ms: Long, block: () -> Unit): Cancellable {
        val t = Timer(now + ms, block)
        timers.add(t)
        return Cancellable { t.cancelled = true }
    }

    fun advance(ms: Long) {
        now += ms
        while (true) {
            val t = timers.filter { !it.cancelled && it.at <= now }.minByOrNull { it.at } ?: break
            t.cancelled = true
            t.block()
        }
    }
}

/** Generated per run (CONVENTIONS.md §9); java.util.UUID prints lowercase. */
val ID_A: String = java.util.UUID.randomUUID().toString()
val ID_B: String = java.util.UUID.randomUUID().toString()

class Rig(ringSeconds: Int = 35) {
    val log = mutableListOf<String>()
    val telecom = FakeTelecom()
    val platform = FakePlatform(log)
    val ringer = FakeRinger()
    val tones = FakeTones()
    val audio = FakeAudio()
    val proximity = FakeProximity()
    val scheduler = ManualScheduler()
    val host = MutableHostState()
    val controller = CallController(
        config = CallKitConfig(ringSeconds, 0, null, 0, 0, 0),
        anonymousLabel = "Test Call",
        telecom = telecom,
        platform = platform,
        ringer = ringer,
        tones = tones,
        audio = audio,
        proximity = proximity,
        scheduler = scheduler,
        scope = CoroutineScope(Dispatchers.Unconfined),
        clock = { scheduler.now },
        host = host,
    )
    val events = mutableListOf<Map<*, *>>()

    init {
        controller.hub.attach(java.util.UUID.randomUUID()) { events.add(it as Map<*, *>) }
    }

    class Outcome {
        var value: Any? = null
        var failure: Failure? = null
        var done = false
    }

    fun reply(): Pair<Reply, Outcome> {
        val o = Outcome()
        return Reply { v, f ->
            check(!o.done) { "answered twice" }
            o.done = true
            o.value = v
            o.failure = f
        } to o
    }

    fun call(body: (Reply) -> Unit): Outcome {
        val (r, o) = reply()
        body(r)
        return o
    }

    fun kinds() = events.map { it["kind"] }

    /** Reports [id] and lets Telecom add it; returns the call's control. */
    fun ringing(id: String = ID_A): FakeControl {
        val o = call { controller.reportIncoming(id, mapOf("pushNonce" to "n"), it) }
        val control = FakeControl().also { it.log = log }
        telecom.events().onAdded(control)
        check(o.done && o.failure == null)
        return control
    }

    fun outgoing(id: String = ID_A): FakeControl {
        val o = call { controller.startOutgoing(id, "Peer", it) }
        val control = FakeControl().also { it.log = log }
        telecom.events().onAdded(control)
        check(o.done && o.failure == null)
        return control
    }
}
