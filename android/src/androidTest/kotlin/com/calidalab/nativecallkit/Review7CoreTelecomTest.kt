/**
 * @file        Review7CoreTelecomTest.kt
 * @description Adversarial instrumented checks (emulator) of the design's 7th revision on the real core-telecom
 *              1.1.0: an onAdded that throws, the add of a call that ended before Telecom added it with the next
 *              add waiting behind it, and the CallController on the live CoreTelecom — one ended event per call
 *              when Telecom's end comes back inside disconnect (Main.immediate), an end during the add, and an
 *              error while showing (X-01, X-03, X-09b, X-10). Ids are generated per run.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - Review7CoreTelecomTest: the cases
 *  - Probe: TelecomEvents that count down latches, optionally throwing or disconnecting in onAdded
 *  - Tap: a TelecomPort that counts down a latch when each call's addCall returned (onFinished)
 *  - QuietPlatform / SilentRinger / SilentTones / QuietAudio: controller ports with no Android side effects
 *  - Answer: one method reply, counted
 */

package com.calidalab.nativecallkit

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.DisconnectCause
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private fun newCallId(): String = UUID.randomUUID().toString()

@RunWith(AndroidJUnit4::class)
class Review7CoreTelecomTest {
    private class Probe(
        private val scope: CoroutineScope,
        private val throwOnAdded: Boolean = false,
        private val disconnectOnAdded: Boolean = false,
    ) : TelecomEvents {
        val added = CountDownLatch(1)
        val finished = CountDownLatch(1)
        @Volatile var addFailed = false
        @Volatile var control: TelecomControl? = null

        override fun onAdded(control: TelecomControl) {
            this.control = control
            added.countDown()
            if (throwOnAdded) throw IllegalStateException("show failed")
            // What the controller does for a call that ended while Telecom added it.
            if (disconnectOnAdded) scope.launch { control.disconnect(DisconnectCause.LOCAL) }
        }
        override fun onAddFailed() {
            addFailed = true
            added.countDown()
        }
        override fun onAnswer() = Unit
        override fun onDisconnect(code: Int) = Unit
        override fun onRoute(route: AudioRoute) = Unit
        override fun onMuted(muted: Boolean) = Unit
        override fun onFinished() = finished.countDown()
    }

    /** Counts down per call id when addCall returned (Telecom no longer has the call). */
    private class Tap(private val real: TelecomPort) : TelecomPort {
        private val finished = ConcurrentHashMap<String, CountDownLatch>()
        fun finishedOf(id: String): CountDownLatch = finished.getOrPut(id) { CountDownLatch(1) }
        override fun register() = real.register()
        override fun addCall(spec: CallSpec, events: TelecomEvents) {
            val done = finishedOf(spec.id)
            real.addCall(spec, object : TelecomEvents by events {
                override fun onFinished() {
                    events.onFinished()
                    done.countDown()
                }
            })
        }
    }

    private class QuietPlatform : PlatformPort {
        @Volatile var fail = false
        override fun foreground(r: CallRecord, kind: NotificationKind, mic: Boolean, onMic: (Boolean) -> Unit) {
            if (fail) throw IllegalStateException("refused")
            onMic(mic)
        }
        override fun ending(t: Tombstone) = Unit
        override fun cancel(notificationId: Int) = Unit
        override fun stopForeground() = Unit
        override fun launchHost() = true
        override fun openIncomingScreen() = true
        override fun canUseFullScreenIntent() = true
        override fun openFullScreenIntentSettings() = true
    }

    private class SilentRinger : RingerPort {
        override fun start() = Unit
        override fun stop() = Unit
    }

    private class SilentTones : TonePort {
        override fun play(tone: CallTone) = Unit
        override fun stop() = Unit
    }

    private class QuietAudio : AudioPort {
        override fun isMicrophoneMute() = false
        override fun unmuteMicrophone() = Unit
    }

    private class Answer {
        val done = CountDownLatch(1)
        @Volatile var failure: Failure? = null
        @Volatile var count = 0
        val reply = Reply { _, f ->
            count++
            failure = f
            done.countDown()
        }
    }

    private lateinit var scope: CoroutineScope
    private lateinit var telecom: CoreTelecom
    private val main = Handler(Looper.getMainLooper())

    private fun onMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        var error: Throwable? = null
        main.post {
            try {
                block()
            } catch (e: Throwable) {
                error = e
            }
            done.countDown()
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        error?.let { throw it }
    }

    private fun CountDownLatch.within10s() = await(10, TimeUnit.SECONDS)

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        telecom = CoreTelecom(context, scope)
        var ok = false
        onMain { ok = telecom.register() }
        assertTrue("registration", ok)
    }

    @After
    fun tearDown() = scope.cancel()

    private fun spec() = CallSpec(newCallId(), true, "Test Call")

    @Test
    fun anOnAddedThatThrowsEndsTheTelecomCallAndTheNextAddRuns() {
        val bad = Probe(scope, throwOnAdded = true)
        onMain { telecom.addCall(spec(), bad) }
        assertTrue(bad.added.within10s())
        assertFalse(bad.addFailed)
        assertTrue("Telecom kept a call whose onAdded threw (X-03)", bad.finished.within10s())
        val next = Probe(scope)
        onMain { telecom.addCall(spec(), next) }
        assertTrue("the queue stalled after the throw", next.added.within10s())
        assertFalse(next.addFailed)
        onMain { scope.launch { next.control!!.disconnect(DisconnectCause.LOCAL) } }
        assertTrue(next.finished.within10s())
    }

    @Test
    fun aCallEndedBeforeItsAddIsDisconnectedOnAddAndTheQueuedAddFollows() {
        val ghost = Probe(scope, disconnectOnAdded = true)
        val next = Probe(scope)
        onMain {
            telecom.addCall(spec(), ghost)
            telecom.addCall(spec(), next)
        }
        assertTrue(ghost.added.within10s())
        assertTrue("the ended call stayed in Telecom", ghost.finished.within10s())
        assertTrue(next.added.within10s())
        assertFalse("the add behind it was refused", next.addFailed)
        onMain { scope.launch { next.control!!.disconnect(DisconnectCause.LOCAL) } }
        assertTrue(next.finished.within10s())
    }

    @Test
    fun theControllerOnRealTelecomEndsEachCallOnce() {
        val tap = Tap(telecom)
        val platform = QuietPlatform()
        val events = Collections.synchronizedList(mutableListOf<Map<*, *>>())
        lateinit var controller: CallController
        onMain {
            controller = CallController(
                CallKitConfig(35, 0, null, 0, 0, 0), "Test Call", tap, platform, SilentRinger(), SilentTones(),
                QuietAudio(), HandlerScheduler(), scope, SystemClock::elapsedRealtime, MutableHostState(),
            )
            controller.hub.attach(UUID.randomUUID()) { events.add(it as Map<*, *>) }
        }
        fun ended(id: String) = synchronized(events) { events.filter { it["kind"] == "ended" && it["id"] == id }.map { it["cause"] } }

        // 1. Shown, then ended by the app: Telecom's end comes back inside disconnect.
        val a = newCallId()
        val ra = Answer()
        onMain { controller.reportIncoming(a, emptyMap(), ra.reply) }
        assertTrue(ra.done.within10s())
        assertNull(ra.failure)
        val ea = Answer()
        onMain { controller.endCall(a, EndCause.REMOTE_ENDED, ea.reply) }
        assertTrue("Telecom never finished the call (X-01)", tap.finishedOf(a).within10s())
        assertEquals(listOf("remoteEnded"), ended(a))
        assertEquals(1, ea.count)

        // 2. An end while Telecom adds the call, and the next report queued behind that add.
        val b = newCallId()
        val c = newCallId()
        val rb = Answer()
        val rc = Answer()
        onMain {
            controller.reportIncoming(b, emptyMap(), rb.reply)
            controller.endCall(b, EndCause.REMOTE_ENDED, Answer().reply)
            controller.reportIncoming(c, emptyMap(), rc.reply)
        }
        assertTrue(rb.done.within10s())
        assertEquals("alreadyEnded", rb.failure?.code)
        assertTrue("the queued add never ran (X-09b)", rc.done.within10s())
        assertNull(rc.failure)
        assertTrue("the ended call's Telecom add was never disconnected", tap.finishedOf(b).within10s())
        assertEquals(listOf("remoteEnded"), ended(b))
        onMain { controller.endCall(c, EndCause.ENDED_BY_APP, Answer().reply) }
        assertTrue(tap.finishedOf(c).within10s())
        assertEquals(listOf("endedByApp"), ended(c))

        // 3. An error while showing: failed, one ended event, and Telecom ends the call (X-03).
        val d = newCallId()
        val rd = Answer()
        platform.fail = true
        onMain { controller.reportIncoming(d, emptyMap(), rd.reply) }
        assertTrue(rd.done.within10s())
        assertEquals("failed", rd.failure?.code)
        assertTrue("Telecom kept a call nobody shows (X-03)", tap.finishedOf(d).within10s())
        assertEquals(listOf("failed"), ended(d))
        assertEquals(listOf(1, 1, 1), listOf(rb.count, rc.count, rd.count))
        platform.fail = false
    }
}
