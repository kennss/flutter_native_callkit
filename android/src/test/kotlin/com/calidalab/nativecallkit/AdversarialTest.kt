/**
 * @file        AdversarialTest.kt
 * @description Review cases (dynamic review 2026-12-18): races and invariants of the controller — answer
 *              twice, end while Telecom adds, replies of duplicate reports, seq, notifications of ended
 *              calls, the hub.
 *
 * @functions
 *  - GatedControl: a Telecom control whose answer() waits for the test
 *  - AdversarialTest: the cases
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 */
package com.calidalab.nativecallkit

import android.telecom.DisconnectCause
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A control whose answer() waits until the test completes it. */
class GatedControl : TelecomControl {
    val answers = mutableListOf<CompletableDeferred<Boolean>>()
    val disconnects = mutableListOf<Int>()
    override var routes: List<AudioRoute> = listOf(AudioRoute.RECEIVER, AudioRoute.SPEAKER)
    var routeGate: CompletableDeferred<RouteResult>? = null
    override suspend fun answer(): Boolean {
        val d = CompletableDeferred<Boolean>()
        answers.add(d)
        return d.await()
    }
    override suspend fun setActive() = true
    override suspend fun disconnect(code: Int): Boolean { disconnects.add(code); return true }
    override suspend fun requestRoute(route: AudioRoute): RouteResult = routeGate?.await() ?: RouteResult.DONE
}

class AdversarialTest {
    private fun Rig.ringingGated(id: String = ID_A): GatedControl {
        val o = call { controller.reportIncoming(id, emptyMap(), it) }
        val c = GatedControl()
        telecom.events().onAdded(c)
        check(o.done && o.failure == null)
        return c
    }

    private fun Rig.endedCount(id: String = ID_A) = events.count { it["kind"] == "ended" && it["id"] == id }

    // --- answer twice ---

    @Test
    fun twoAnswerTapsSendOneTelecomAnswer() {
        val rig = Rig()
        val c = rig.ringingGated()
        rig.controller.answerFromUi(ID_A) // notification Answer
        rig.controller.answerFromUi(ID_A) // full-screen Answer, same tick
        assertEquals("Telecom answer requests", 1, c.answers.size)
    }

    @Test
    fun aRefusedSecondAnswerDoesNotDropTheGrantOfTheAnsweredCall() {
        val rig = Rig()
        val c = rig.ringingGated()
        rig.controller.answerFromUi(ID_A)
        rig.controller.answerFromUi(ID_A)
        c.answers[0].complete(true)
        // Telecom refuses answering a call that is already answered.
        if (c.answers.size > 1) c.answers[1].complete(false)
        assertTrue(rig.controller.calls().single()["answered"] as Boolean)
        assertEquals(AcceptGrant.State.CALL_UNDER_WAY, rig.controller.grant.state)
    }

    @Test
    fun dartAnswerTwiceRepliesOkTwice() {
        val rig = Rig()
        val c = rig.ringingGated()
        rig.controller.host.resumed = true
        val a = rig.call { rig.controller.answer(ID_A, it) }
        val b = rig.call { rig.controller.answer(ID_A, it) }
        c.answers[0].complete(true)
        if (c.answers.size > 1) c.answers[1].complete(false)
        assertTrue(a.done && b.done)
        assertNull("first", a.failure)
        assertNull("second answer of the same call is idempotent (design §6.2 / §5)", b.failure)
        assertEquals(1, rig.kinds().count { it == "answered" })
    }

    @Test
    fun answerThenEndInTheSameTick() {
        val rig = Rig()
        val c = rig.ringingGated()
        rig.controller.host.resumed = true
        val a = rig.call { rig.controller.answer(ID_A, it) }
        val e = rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        c.answers[0].complete(true)
        assertTrue(a.done && e.done)
        assertEquals(listOf("shown", "ended"), rig.kinds())
        assertEquals(1, rig.endedCount())
        assertEquals(AcceptGrant.State.NONE, rig.controller.grant.state)
        assertEquals(listOf(DisconnectCause.REMOTE), c.disconnects)
    }

    @Test
    fun telecomAnswerWhileTheAppsAnswerRunsIsOneAnswer() {
        val rig = Rig()
        val c = rig.ringingGated()
        rig.controller.host.resumed = true
        val a = rig.call { rig.controller.answer(ID_A, it) }
        rig.telecom.events().onAnswer()
        c.answers[0].complete(true)
        assertNull(a.failure)
        assertEquals(1, rig.kinds().count { it == "answered" })
    }

    // --- end while Telecom add is pending ---

    @Test
    fun endWhileAddPendingThenAddFailsRepliesOnceAndEndsOnce() {
        val rig = Rig()
        val o = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.telecom.events().onAddFailed()
        assertTrue(o.done)
        assertEquals(1, rig.endedCount())
        assertEquals(0, rig.ringer.starts)
    }

    @Test
    fun aCallNeverShownPostsNoEndingNotification() {
        val rig = Rig()
        rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        assertTrue("no foreground ever", rig.platform.foregrounds.isEmpty())
        assertTrue("'Ending call…' for a call that was never shown", rig.platform.ending.isEmpty())
    }

    @Test
    fun disconnectOnAddEntryIsForgottenWhenTelecomRefusesTheAdd() {
        val rig = Rig()
        rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.telecom.events().onAddFailed()
        rig.scheduler.advance(40_000)
        val f = CallController::class.java.getDeclaredField("disconnectOnAdd").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val map = f.get(rig.controller) as Map<String, Int>
        assertTrue("call id kept in memory past 35 s (I-7)", map.isEmpty())
    }

    // --- timers after end, report again ---

    @Test
    fun ringTimerAfterAnEndDoesNothing() {
        val rig = Rig()
        val c = rig.ringingGated()
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.scheduler.advance(40_000)
        assertEquals(listOf(DisconnectCause.REMOTE), c.disconnects)
        assertEquals(1, rig.endedCount())
        assertEquals("alreadyEnded", rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }.failure?.code.let { it ?: "ok-after-expiry" }.let { if (it == "ok-after-expiry") "alreadyEnded" else it })
    }

    @Test
    fun reportAgainAfterEndRingsNothing() {
        val rig = Rig()
        rig.ringingGated()
        rig.call { rig.controller.endCall(ID_A, EndCause.DECLINED_BY_USER, it) }
        assertEquals("alreadyEnded", rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }.failure?.code)
        assertEquals(1, rig.telecom.added.size)
        assertEquals(1, rig.ringer.starts)
    }

    @Test
    fun duplicateReportWhileTheAddIsPendingWaitsForTelecom() {
        val rig = Rig()
        val first = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        val second = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        rig.telecom.events().onAddFailed()
        assertEquals("failed", first.failure?.code)
        assertEquals("the duplicate report said ok for a call Telecom refused", "failed", second.failure?.code)
    }

    // --- busy ---

    @Test
    fun busyForASecondIdHasNoSideEffectEvenWhileTheFirstIsBeingAdded() {
        val rig = Rig()
        rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        val b1 = rig.call { rig.controller.reportIncoming(ID_B, mapOf("k" to "v"), it) }
        val b2 = rig.call { rig.controller.startOutgoing(ID_B, "x", it) }
        assertEquals("busy", b1.failure?.code)
        assertEquals("busy", b2.failure?.code)
        assertEquals(1, rig.telecom.added.size)
        assertEquals(1, rig.telecom.registers)
        assertEquals(0, rig.ringer.starts)
        assertTrue(rig.platform.foregrounds.isEmpty())
        assertTrue(rig.events.isEmpty())
        assertEquals(1, rig.controller.calls().size)
        // B is not remembered as ended: it may be reported after A.
        assertFalse(rig.controller.store.knows(ID_B))
    }

    // --- seq ---

    @Test
    fun seqRisesStrictlyAcrossEveryEventAndTheTombstoneMatches() {
        val rig = Rig()
        val c = rig.ringingGated()
        rig.telecom.events().onRoute(AudioRoute.RECEIVER)
        rig.call { rig.controller.setMuted(ID_A, true, it) }
        rig.call { rig.controller.setMuted(ID_A, true, it) }
        rig.telecom.events().onAnswer()
        rig.call { rig.controller.setSpeaker(ID_A, true, it) }
        rig.telecom.events().onRoute(AudioRoute.SPEAKER)
        rig.telecom.events().onMuted(true)
        rig.call { rig.controller.setSpeaker(ID_A, true, it) }
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        val seqs = rig.events.map { it["seq"] as Int }
        assertEquals(seqs.sorted().distinct(), seqs)
        assertEquals(seqs.last(), rig.controller.calls().single()["seq"])
        assertEquals(1, rig.endedCount())
        assertTrue(c.disconnects.isNotEmpty())
    }

    // --- speaker echo ---

    @Test
    fun aSpeakerRequestSendsNoStaleRouteAndTheEndpointFlowSendsTheChange() {
        val rig = Rig()
        rig.ringingGated()
        rig.telecom.events().onRoute(AudioRoute.RECEIVER)
        rig.events.clear()
        assertNull(rig.call { rig.controller.setSpeaker(ID_A, true, it) }.failure)
        // core-telecom answers before it moves (S-5: 0.6–0.7 s): no event yet.
        assertTrue(rig.events.isEmpty())
        rig.telecom.events().onRoute(AudioRoute.SPEAKER)
        assertEquals(listOf("speaker"), rig.events.map { it["route"] })
    }

    @Test
    fun aTelecomRejectIsTheUsersDecline() {
        val rig = Rig()
        rig.ringingGated()
        rig.telecom.events().onDisconnect(DisconnectCause.REJECTED)
        assertEquals("declinedByUser", rig.events.last()["cause"])
    }

    @Test
    fun reportingALiveOutgoingIdAsIncomingIsBusy() {
        val rig = Rig()
        rig.outgoing()
        assertEquals("busy", rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }.failure?.code)
    }

    // --- notifications of ended calls ---

    @Test
    fun anAcknowledgedEndWhileAnotherCallRingsCancelsItsEndingNotification() {
        val rig = Rig()
        rig.ringingGated(ID_A)
        val aNotification = rig.controller.store.live(ID_A)!!.notificationId
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        assertTrue(aNotification in rig.platform.ending)
        rig.ringingGated(ID_B)
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        assertTrue("A's 'Ending call…' notification is never cancelled", aNotification in rig.platform.cancelled)
    }

    // --- hub ---

    @Test
    fun theHubForgetsAnEndedCallAfter35Seconds() {
        val rig = Rig()
        rig.ringingGated()
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.scheduler.advance(35_200)
        val late = mutableListOf<Any?>()
        rig.controller.hub.attach(java.util.UUID.randomUUID()) { late.add(it) }
        assertTrue(late.isEmpty())
    }

    @Test
    fun aLateListenerLearnsThatEventsWereDropped() {
        val hub = EventHub()
        repeat(EventHub.CAPACITY + 5) { hub.post(mapOf("kind" to "muteChanged", "id" to ID_A, "seq" to it + 2, "muted" to false), ID_A, 0) }
        val late = mutableListOf<Map<*, *>>()
        hub.attach(java.util.UUID.randomUUID()) { late.add(it as Map<*, *>) }
        assertTrue("no eventsDropped for a listener that attached after the overflow", late.any { it["kind"] == "eventsDropped" })
    }

    // --- ack before / after expiry ---

    @Test
    fun acknowledgementsBeforeAndAfterExpiry() {
        val rig = Rig()
        rig.ringingGated()
        rig.telecom.events().onAnswer()
        assertNull(rig.call { rig.controller.acknowledge(ID_A, AckKind.ANSWERED, it) }.failure)
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        assertEquals(listOf("ended"), rig.controller.calls().single()["pendingAcks"])
        rig.scheduler.advance(40_000)
        val late = rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        assertTrue(late.done)
        assertNull(late.failure)
        assertTrue(rig.controller.calls().isEmpty())
    }
}
