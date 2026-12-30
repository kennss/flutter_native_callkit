/**
 * @file        Review7AdversarialTest.kt
 * @description Adversarial checks of the design's 7th revision on Android (dynamic review): sequences that try to
 *              break the add plumbing (X-10), the record-first end order (X-01), an error while showing (X-03),
 *              the notification id range (X-04) and an answer on its way to Telecom. Every case asserts the
 *              documented behaviour, so a failing case is a reproduced defect. Ids are generated per run.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-30 (CapturingPlatform.phoneInUse). Earlier 2026-12-21 (the controller takes a ProximityPort)
 *
 * @functions
 *  - Review7AdversarialTest: controller sequences on the fakes of Fakes.kt
 *  - Review7PlatformTest: the notification id sequence and the foreground service on Robolectric (real
 *    AndroidPlatform, CallNotifications and CallService)
 *  - SuspendingControl: a TelecomControl whose answer waits until the test gives Telecom's result
 *  - CapturingPlatform: AndroidPlatform plus the PendingIntents each ringing notification holds
 */

package com.calidalab.nativecallkit

import android.app.PendingIntent
import android.content.Context
import android.telecom.DisconnectCause
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private fun newId(): String = UUID.randomUUID().toString()

/** A Telecom control whose answer waits until the test completes [answerResult]. */
private class SuspendingControl : TelecomControl {
    val answerResult = CompletableDeferred<Boolean>()
    val disconnects = mutableListOf<Int>()
    override val routes: List<AudioRoute> = listOf(AudioRoute.RECEIVER, AudioRoute.SPEAKER)
    override suspend fun answer(): Boolean = answerResult.await()
    override suspend fun setActive(): Boolean = true
    override suspend fun disconnect(code: Int): Boolean {
        disconnects.add(code)
        return true
    }
    override suspend fun requestRoute(route: AudioRoute): RouteResult = RouteResult.DONE
}

class Review7AdversarialTest {
    private fun Rig.ended(id: String) = events.filter { it["kind"] == "ended" && it["id"] == id }

    /**
     * A flood the app does not acknowledge (no engine listening): CALL_IDS calls, one every 500 ms, each added
     * by Telecom, shown and ended by the caller. Returns their ids; the first one's tombstone is still there.
     */
    private fun Rig.floodOfEndedCalls(): List<String> {
        val ids = List(CallNotifications.CALL_IDS) { newId() }
        for (id in ids) {
            call { controller.reportIncoming(id, emptyMap(), it) }
            telecom.events().onAdded(FakeControl())
            call { controller.endCall(id, EndCause.REMOTE_ENDED, it) }
            scheduler.advance(500)
        }
        return ids
    }

    /** The next call after the flood, reported and added by Telecom; returns its notification id. */
    private fun Rig.ringingAfterFlood(first: String, live: String): Int {
        call { controller.reportIncoming(live, emptyMap(), it) }
        val n = controller.store.live(live)!!.notificationId
        // Every id was held by an ended call: the oldest gave its notification up for this call.
        assertEquals("the oldest ended call gave its id up", CallNotifications.NO_NOTIFICATION,
            controller.store.tombstone(first)?.notificationId)
        assertTrue("no ended call still holds the live call's id", controller.store.tombstoneList.none { it.notificationId == n })
        platform.cancelled.clear()
        telecom.events().onAdded(FakeControl())
        return n
    }

    // --- X-04: notification ids that come round while a tombstone still holds them ---

    @Test
    fun x04ShowingTheCallDoesNotCancelItsOwnRecycledNotificationId() {
        val rig = Rig()
        val first = rig.floodOfEndedCalls()
        val live = newId()
        val n = rig.ringingAfterFlood(first[0], live)
        assertEquals("ringing", rig.controller.calls().first { it["id"] == live }["state"])
        assertFalse(
            "settleForeground cancelled the ringing call's own notification id (AndroidPlatform.cancel: its queued " +
                "start, its notification and its PendingIntents)",
            n in rig.platform.cancelled,
        )
    }

    @Test
    fun x04AcknowledgingTheOldCallDoesNotCancelTheRingingCallsNotification() {
        val rig = Rig()
        val first = rig.floodOfEndedCalls()
        val n = rig.ringingAfterFlood(first[0], newId())
        rig.platform.cancelled.clear()
        rig.call { rig.controller.acknowledge(first[0], AckKind.ENDED, it) }
        assertFalse("acknowledge() cancelled the ringing call's notification id", n in rig.platform.cancelled)
    }

    @Test
    fun x04TheOldCallsExpiryDoesNotCancelTheRingingCallsNotification() {
        val rig = Rig()
        val first = rig.floodOfEndedCalls()
        val live = newId()
        val n = rig.ringingAfterFlood(first[0], live)
        rig.platform.cancelled.clear()
        // 35.2 s after the first end: its tombstone expires while the new call still rings.
        rig.scheduler.advance(3_200)
        assertNull(rig.controller.store.tombstone(first[0]))
        assertNotNull("still ringing", rig.controller.store.live(live))
        assertFalse("scheduleExpiry() cancelled the ringing call's notification id", n in rig.platform.cancelled)
    }

    // --- PROTOCOL §2: an answer on its way when the call ends ---

    @Test
    fun anAnswerOnItsWayWhenTheCallEndsAnswersAlreadyEnded() {
        val rig = Rig()
        rig.host.resumed = true
        val id = newId()
        rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        val c = SuspendingControl()
        rig.telecom.events().onAdded(c)
        val first = rig.call { rig.controller.answer(id, it) }
        val second = rig.call { rig.controller.answer(id, it) }
        assertFalse("precondition: Telecom has not answered yet", first.done)
        rig.call { rig.controller.endCall(id, EndCause.REMOTE_ENDED, it) }
        val answeredAtTheEnd = first.done
        // Telecom's answer comes back after the end.
        c.answerResult.complete(true)
        assertEquals(
            "PROTOCOL §2: if the call ends meanwhile they all get alreadyEnded (answered at the end: $answeredAtTheEnd)",
            "alreadyEnded", first.failure?.code,
        )
        assertEquals("alreadyEnded", second.failure?.code)
        assertEquals(1, rig.ended(id).size)
    }

    // --- X-03 outside onAdded: the same failure while answering ---

    @Test
    fun aForegroundThatThrowsWhileAnsweringDoesNotWedgeTheNextAnswer() {
        val rig = Rig()
        rig.host.resumed = true
        val id = newId()
        rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        rig.telecom.events().onAdded(FakeControl())
        rig.platform.failForeground = true
        val first = rig.call { rig.controller.answer(id, it) }
        assertEquals("the failed attempt is answered", "failed", first.failure?.code)
        rig.platform.failForeground = false
        val second = rig.call { rig.controller.answer(id, it) }
        assertTrue(
            "the next answer is never answered: CallSession.answering still holds the attempt that threw",
            second.done,
        )
    }

    // --- states and Telecom: reportConnected before Telecom added the call ---

    @Test
    fun anOutgoingCallConnectedBeforeTelecomAddedItBecomesActiveInTelecom() {
        val rig = Rig()
        val id = newId()
        val start = rig.call { rig.controller.startOutgoing(id, null, it) }
        val connected = rig.call { rig.controller.reportConnected(id, it) }
        assertNull(connected.failure)
        val c = FakeControl()
        rig.telecom.events().onAdded(c)
        assertTrue(start.done && start.failure == null)
        assertEquals("active", rig.controller.calls().single()["state"])
        assertEquals("Telecom's call never gets setActive: it stays DIALING in Telecom", 1, c.setActiveCalls)
    }

    // --- X-01: every end path, with Telecom's end arriving inside disconnect ---

    /** Telecom's end reaching us inside disconnect (Main.immediate): a reject echo, then addCall returning. */
    private fun Rig.echoInsideDisconnect(c: FakeControl) {
        val events = telecom.events()
        c.duringDisconnect = {
            events.onDisconnect(DisconnectCause.REJECTED)
            events.onFinished()
        }
    }

    @Test
    fun theRingTimeEndsTheCallOnceWhenTelecomEchoesInsideDisconnect() {
        val rig = Rig(ringSeconds = 30)
        val id = newId()
        rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        val c = FakeControl()
        rig.telecom.events().onAdded(c)
        rig.echoInsideDisconnect(c)
        rig.scheduler.advance(30_000)
        assertEquals(listOf(DisconnectCause.MISSED), c.disconnects)
        assertEquals(listOf("unanswered"), rig.ended(id).map { it["cause"] })
    }

    @Test
    fun aDeclineEndsTheCallOnceWhenTelecomEchoesInsideDisconnect() {
        val rig = Rig()
        val id = newId()
        rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        val c = FakeControl()
        rig.telecom.events().onAdded(c)
        rig.echoInsideDisconnect(c)
        rig.controller.declineFromUi(id)
        assertEquals(listOf(DisconnectCause.REJECTED), c.disconnects)
        assertEquals(listOf("declinedByUser"), rig.ended(id).map { it["cause"] })
    }

    @Test
    fun aSwipedAwayCallEndsOnceWhenTelecomEchoesInsideDisconnect() {
        val rig = Rig()
        val id = newId()
        rig.call { rig.controller.startOutgoing(id, null, it) }
        val c = FakeControl()
        rig.telecom.events().onAdded(c)
        rig.echoInsideDisconnect(c)
        rig.controller.onTaskRemoved()
        assertEquals(listOf(DisconnectCause.LOCAL), c.disconnects)
        assertEquals(listOf("endedByUser"), rig.ended(id).map { it["cause"] })
    }

    @Test
    fun aShowFailureEndsOnceWhenTelecomEchoesInsideDisconnect() {
        val rig = Rig()
        rig.platform.failForeground = true
        val id = newId()
        val o = rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        val c = FakeControl()
        rig.echoInsideDisconnect(c)
        rig.telecom.events().onAdded(c)
        assertEquals("failed", o.failure?.code)
        assertEquals(listOf(DisconnectCause.ERROR), c.disconnects)
        assertEquals(listOf("failed"), rig.ended(id).map { it["cause"] })
        // The next call is admitted: nothing of the failed one is left alive.
        assertNull(rig.call { rig.controller.reportIncoming(newId(), emptyMap(), it) }.failure)
    }

    @Test
    fun anObserverThatThrowsWhileShowingEndsTheCallOnceAndAnswersOnce() {
        val rig = Rig()
        rig.controller.observe { throw IllegalStateException("observer") }
        val id = newId()
        val o = rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        val c = FakeControl()
        // TelecomPort's own net: a block that throws disconnects with ERROR.
        runCatching { rig.telecom.events().onAdded(c) }.onFailure { c.disconnects.add(DisconnectCause.ERROR) }
        assertEquals("failed", o.failure?.code)
        assertNull(rig.controller.store.live(id))
        assertEquals(listOf("failed"), rig.ended(id).map { it["cause"] })
        assertEquals("Telecom disconnected once", 1, c.disconnects.size)
    }

    // --- X-10: requests that wait for Telecom's add ---

    @Test
    fun aJoinedReportThenARefusedAddFailsBothAndTheIdStaysEnded() {
        val rig = Rig()
        val id = newId()
        val a = rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        val b = rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        rig.telecom.events().onAddFailed()
        assertEquals("failed", a.failure?.code)
        assertEquals("failed", b.failure?.code)
        assertEquals("alreadyEnded", rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }.failure?.code)
        assertTrue("no event for a call nothing showed", rig.events.none { it["id"] == id })
    }

    @Test
    fun anEndDuringTheAddThenARefusedAddEndsOnce() {
        val rig = Rig()
        val id = newId()
        val a = rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        rig.call { rig.controller.endCall(id, EndCause.REMOTE_ENDED, it) }
        rig.telecom.events().onAddFailed()
        assertEquals("alreadyEnded", a.failure?.code)
        assertEquals(listOf("remoteEnded"), rig.ended(id).map { it["cause"] })
    }

    @Test
    fun aLateAddOfAnEndedCallDisconnectsOnlyThatCall() {
        val rig = Rig()
        val old = newId()
        rig.call { rig.controller.reportIncoming(old, emptyMap(), it) }
        rig.call { rig.controller.endCall(old, EndCause.ANSWERED_ELSEWHERE, it) }
        val next = newId()
        val r = rig.call { rig.controller.reportIncoming(next, emptyMap(), it) }
        val oldControl = FakeControl()
        rig.telecom.events(0).onAdded(oldControl)
        assertEquals(listOf(DisconnectCause.ANSWERED_ELSEWHERE), oldControl.disconnects)
        assertFalse("the next call is untouched", r.done)
        // The old call's Telecom end comes back late.
        rig.telecom.events(0).onDisconnect(DisconnectCause.LOCAL)
        rig.telecom.events(0).onFinished()
        val nextControl = FakeControl()
        rig.telecom.events(1).onAdded(nextControl)
        assertTrue(r.done && r.failure == null)
        assertEquals(listOf("shown"), rig.events.filter { it["id"] == next }.map { it["kind"] })
        assertEquals(1, rig.ended(old).size)
        assertTrue(nextControl.disconnects.isEmpty())
    }

    @Test
    fun aStartTelecomRefusedThenReportConnectedIsUnknown() {
        val rig = Rig()
        val id = newId()
        val a = rig.call { rig.controller.startOutgoing(id, null, it) }
        val b = rig.call { rig.controller.startOutgoing(id, "Label", it) }
        rig.telecom.events().onAddFailed()
        assertEquals("failed", a.failure?.code)
        assertEquals("failed", b.failure?.code)
        assertEquals("unknownCall", rig.call { rig.controller.reportConnected(id, it) }.failure?.code)
        assertTrue(rig.events.none { it["id"] == id })
    }

    @Test
    fun anAnswerFromTheScreenOfAnEndedCallDoesNothing() {
        // The incoming screen of an ended call: answerFromUi of its id after the end does nothing.
        val rig = Rig()
        val id = newId()
        rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
        rig.telecom.events().onAdded(FakeControl())
        rig.call { rig.controller.endCall(id, EndCause.REMOTE_ENDED, it) }
        rig.controller.answerFromUi(id)
        assertTrue(rig.events.none { it["kind"] == "answered" })
    }

    // --- OneAtATime (X-09b) ---

    @Test
    fun aStartSubmittedFromInsideAStartRunsAfterItSettles() {
        val q = OneAtATime()
        val log = mutableListOf<String>()
        q.submit { s ->
            q.submit { s2 ->
                log.add("inner")
                s2()
            }
            log.add("outer")
            s()
        }
        assertEquals(listOf("outer", "inner"), log)
        q.submit { s ->
            log.add("after")
            s()
        }
        assertEquals(listOf("outer", "inner", "after"), log)
    }
}

/** AndroidPlatform, plus the answer and full-screen PendingIntents each ringing notification holds. */
private class CapturingPlatform(private val context: Context, private val config: CallKitConfig) : PlatformPort {
    private val real = AndroidPlatform(context, config) { true }
    val answers = HashMap<Int, PendingIntent>()
    val screens = HashMap<Int, PendingIntent>()

    override fun foreground(r: CallRecord, kind: NotificationKind, mic: Boolean, onMic: (Boolean) -> Unit) {
        real.foreground(r, kind, mic, onMic)
        if (kind == NotificationKind.RINGING) {
            // Built again with the same request codes: FLAG_UPDATE_CURRENT hands back the very
            // PendingIntents the notification just posted holds.
            val n = CallNotifications.build(context, config, r.id, r.notificationId, kind, true)
            answers[r.notificationId] = n.actions.first { it.actionIntent.isActivity }.actionIntent
            screens[r.notificationId] = n.fullScreenIntent
        }
    }

    override fun ending(t: Tombstone) = real.ending(t)
    override fun cancel(notificationId: Int) = real.cancel(notificationId)
    override fun stopForeground() = real.stopForeground()
    override fun launchHost() = true
    override fun openIncomingScreen() = true
    override fun phoneInUse() = true
    override fun canUseFullScreenIntent() = true
    override fun openFullScreenIntentSettings() = true
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Review7PlatformTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val config = CallKitConfig(35, android.R.drawable.sym_call_incoming, null, 0, 0, 0)

    @Test
    fun x04TheRingingCallsButtonsStayLiveWhenItsNotificationIdComesRound() {
        CallService.stop()
        CallNotifications.channels(context)
        val platform = CapturingPlatform(context, config)
        val telecom = FakeTelecom()
        val scheduler = ManualScheduler()
        val controller = CallController(
            config, "Test Call", telecom, platform, FakeRinger(), FakeTones(), FakeAudio(), FakeProximity(), scheduler,
            CoroutineScope(Dispatchers.Unconfined), { scheduler.now }, MutableHostState(),
        )
        val first = newId()
        repeat(CallNotifications.CALL_IDS) { i ->
            val id = if (i == 0) first else newId()
            controller.reportIncoming(id, emptyMap()) { _, _ -> }
            telecom.events().onAdded(FakeControl())
            controller.endCall(id, EndCause.REMOTE_ENDED) { _, _ -> }
            scheduler.advance(500)
        }
        val live = newId()
        controller.reportIncoming(live, emptyMap()) { _, _ -> }
        telecom.events().onAdded(FakeControl())
        val n = controller.store.live(live)!!.notificationId
        assertTrue("no ended call still holds the live call's id", controller.store.tombstoneList.none { it.notificationId == n })
        val answer = platform.answers.getValue(n)
        assertEquals("the PendingIntent is the live call's", live, shadowOf(answer).savedIntent.getStringExtra(CallNotifications.EXTRA_ID))
        assertFalse("the ringing call's Answer button was cancelled", shadowOf(answer).isCanceled)
        assertFalse("the ringing call's full-screen intent was cancelled", shadowOf(platform.screens.getValue(n)).isCanceled)
    }

    private fun startedWith(notificationId: Int): CallService {
        CallService.stop()
        CallNotifications.channels(context)
        val n = CallNotifications.build(context, config, newId(), notificationId, NotificationKind.RINGING, true)
        CallService.request(context, ForegroundRequest(notificationId, n, false)) { }
        return Robolectric.buildService(CallService::class.java).create().startCommand(0, 1).get()
    }

    @Test
    fun aCallNotificationIdOfTheDefaultRangePutsTheServiceInTheForeground() {
        val service = startedWith(CallKitConfig.DEFAULT_NOTIFICATION_ID_BASE)
        assertNotNull(shadowOf(service).lastForegroundNotification)
        CallService.stop()
    }

    @Test
    fun aNotificationIdBaseOutOfRangeFallsBackToTheDefault() {
        // A base of 0 would give a call id 0, which CallService reads as "nothing in the foreground";
        // the base is checked when read, and the config refuses one out of range.
        val default = CallKitConfig.DEFAULT_NOTIFICATION_ID_BASE
        assertEquals(default, CallKitConfig.notificationIdBase(0))
        assertEquals(default, CallKitConfig.notificationIdBase(-64))
        assertEquals(default, CallKitConfig.notificationIdBase(Int.MAX_VALUE))
        assertEquals(1, CallKitConfig.notificationIdBase(1))
        assertEquals(Int.MAX_VALUE - CallNotifications.CALL_IDS, CallKitConfig.notificationIdBase(Int.MAX_VALUE - CallNotifications.CALL_IDS))
        assertTrue(runCatching { CallKitConfig(35, 0, null, 0, 0, 0, notificationIdBase = 0) }.isFailure)
    }
}
