/**
 * @file        CallControllerTest.kt
 * @description JVM tests of the Android controller (design §12): record rules (I-1, I-2), Telecom add and
 *              refusal, the microphone order of each answer path (S-2, P5-05), end causes (§4.3 table), the
 *              ring deadline, the mute source rules (D-19), speaker routes (F5-08), the foreground-service
 *              lifetime, the lock-screen grant and the disconnect code table.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-19 (SnowChat P4 review round 2: a second report of a live incoming id adds the extra the
 *              record lacks)
 *
 * @functions
 *  - CallControllerTest: the cases
 */

package com.calidalab.nativecallkit

import android.telecom.DisconnectCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallControllerTest {
    // region reports (I-1, I-2)

    @Test
    fun reportRingsAfterTelecomAddsItAndOnlyOnce() {
        val rig = Rig()
        val o = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        assertFalse("the reply waits for Telecom", o.done)
        assertFalse(rig.ringer.ringing)
        rig.telecom.events().onAdded(FakeControl())
        assertTrue(o.done)
        assertNull(o.failure)
        assertTrue(rig.ringer.ringing)
        assertEquals(listOf(NotificationKind.RINGING to false), rig.platform.foregrounds)
        assertEquals(listOf("shown"), rig.kinds())
        assertEquals("Test Call", rig.telecom.added.single().first.displayName)
        // Same id again: nothing visible happens again.
        val again = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        assertNull(again.failure)
        assertEquals(1, rig.telecom.added.size)
        assertEquals(1, rig.ringer.starts)
        assertEquals(listOf("shown"), rig.kinds())
    }

    @Test
    fun aSecondReportOfALiveIncomingIdAddsTheExtraTheRecordLacks() {
        val rig = Rig()
        rig.call { rig.controller.reportIncoming(ID_A, mapOf("k" to "app"), it) }
        rig.telecom.events().onAdded(FakeControl())
        val seq = rig.controller.store.live(ID_A)!!.seq
        // The push's report after the app's: its nonce joins; the app's entry keeps its value.
        val o = rig.call { rig.controller.reportIncoming(ID_A, mapOf("k" to "push", "pushNonce" to "n"), it) }
        assertNull(o.failure)
        assertEquals(mapOf("k" to "app", "pushNonce" to "n"), rig.controller.store.live(ID_A)!!.extra)
        assertEquals(seq + 1, rig.controller.store.live(ID_A)!!.seq)
        assertEquals(1, rig.telecom.added.size)
        // Nothing new: no change, no seq.
        rig.call { rig.controller.reportIncoming(ID_A, mapOf("pushNonce" to "other"), it) }
        assertEquals("n", rig.controller.store.live(ID_A)!!.extra["pushNonce"])
        assertEquals(seq + 1, rig.controller.store.live(ID_A)!!.seq)
        // Past the limit of 8 entries: nothing is added.
        val many = (1..8).associate { "x$it" to "v" }
        rig.call { rig.controller.reportIncoming(ID_A, many, it) }
        assertEquals(2, rig.controller.store.live(ID_A)!!.extra.size)
        // The tombstone keeps the merged extra.
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        assertEquals("n", rig.controller.store.tombstone(ID_A)!!.extra["pushNonce"])
    }

    @Test
    fun anotherIdWhileOneIsAliveIsBusyBeforeTelecom() {
        val rig = Rig()
        rig.ringing()
        assertEquals("busy", rig.call { rig.controller.reportIncoming(ID_B, emptyMap(), it) }.failure?.code)
        assertEquals("busy", rig.call { rig.controller.startOutgoing(ID_B, null, it) }.failure?.code)
        assertEquals(1, rig.telecom.added.size)
    }

    @Test
    fun aRefusedReportLeavesNoCallAndDoesNotRingLater() {
        val rig = Rig()
        val o = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        rig.telecom.events().onAddFailed()
        assertEquals("failed", o.failure?.code)
        assertTrue(rig.controller.calls().isEmpty())
        assertEquals("alreadyEnded", rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }.failure?.code)
        assertTrue(rig.events.isEmpty())
    }

    @Test
    fun anEndBeforeTheReportKeepsTheIdFromRingingFor35Seconds() {
        val rig = Rig()
        assertNull(rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }.failure)
        assertEquals("alreadyEnded", rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }.failure?.code)
        rig.scheduler.advance(36_000)
        assertNull(rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }.failure)
    }

    @Test
    fun anEndWhileTelecomIsAddingDisconnectsOnAdd() {
        val rig = Rig()
        val o = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        val control = FakeControl()
        rig.telecom.events().onAdded(control)
        assertEquals(listOf(DisconnectCause.REMOTE), control.disconnects)
        assertEquals("alreadyEnded", o.failure?.code)
        assertFalse(rig.ringer.ringing)
    }

    @Test
    fun registrationHappensOnceAndOnlyWithNoCall() {
        val rig = Rig()
        rig.ringing()
        rig.controller.registerIfIdle()
        assertEquals(1, rig.telecom.registers)
    }

    // endregion

    // region answer paths and the microphone (S-2, P5-05)

    @Test
    fun theAppAnswersOnlyWhileTheHostIsVisible() {
        val rig = Rig()
        val control = rig.ringing()
        assertEquals("platformRefused", rig.call { rig.controller.answer(ID_A, it) }.failure?.code)
        rig.host.resumed = true
        rig.log.clear()
        assertNull(rig.call { rig.controller.answer(ID_A, it) }.failure)
        assertEquals("microphone before Telecom's answer", "foreground RINGING mic=true", rig.log[0])
        assertEquals("telecom.answer", rig.log[1])
        assertEquals(listOf("shown", "answered"), rig.kinds())
        assertEquals(AcceptGrant.State.CALL_UNDER_WAY, rig.controller.grant.state)
        assertFalse(rig.ringer.ringing)
        assertTrue(rig.platform.foregrounds.last().first == NotificationKind.ONGOING)
        assertEquals(0, control.disconnects.size)
    }

    @Test
    fun answerFromTheNotificationAttachesTheMicrophoneThenOpensTheHost() {
        val rig = Rig()
        rig.ringing()
        rig.log.clear()
        rig.controller.answerFromUi(ID_A)
        assertEquals(listOf("foreground RINGING mic=true", "telecom.answer"), rig.log.take(2))
        assertEquals(1, rig.platform.hostLaunches)
        assertEquals(AcceptGrant.State.CALL_UNDER_WAY, rig.controller.grant.state)
        val snap = rig.controller.calls().single()
        assertEquals(true, snap["answered"])
        assertEquals("connecting", snap["state"])
    }

    @Test
    fun aTelecomAnswerAttachesTheMicrophoneFirst() {
        val rig = Rig()
        rig.ringing()
        rig.log.clear()
        rig.telecom.events().onAnswer()
        assertEquals("foreground ONGOING mic=true", rig.log.first())
        assertEquals(listOf("shown", "answered"), rig.kinds())
        assertEquals(1, rig.platform.hostLaunches)
    }

    @Test
    fun theNotificationIsBuiltAgainWhenTheHostComesOrGoes() {
        val rig = Rig()
        rig.onHostChangedNoCall()
        rig.ringing()
        rig.platform.foregrounds.clear()
        rig.controller.onHostChanged()
        assertEquals("ringing, no microphone yet", listOf(NotificationKind.RINGING to false), rig.platform.foregrounds)
        rig.telecom.events().onAnswer()
        rig.platform.foregrounds.clear()
        rig.controller.onHostChanged()
        assertEquals(listOf(NotificationKind.ONGOING to true), rig.platform.foregrounds)
    }

    private fun Rig.onHostChangedNoCall() {
        controller.onHostChanged()
        assertTrue("no call: nothing posted", platform.foregrounds.isEmpty())
    }

    @Test
    fun aRefusedMicrophoneIsAskedAgainWhenTheHostResumes() {
        val rig = Rig()
        rig.platform.micAllowed = false
        rig.ringing()
        rig.telecom.events().onAnswer()
        rig.platform.micAllowed = true
        rig.platform.foregrounds.clear()
        rig.host.resumed = true
        rig.controller.onHostResumed()
        assertEquals(listOf(NotificationKind.ONGOING to true), rig.platform.foregrounds)
        rig.platform.foregrounds.clear()
        rig.controller.onHostResumed()
        assertTrue("held now: not asked again", rig.platform.foregrounds.isEmpty())
    }

    @Test
    fun outgoingHoldsTheMicrophoneAndTheGrantFromTheStart() {
        val rig = Rig()
        rig.outgoing()
        assertEquals(listOf(NotificationKind.ONGOING to true), rig.platform.foregrounds)
        assertEquals(AcceptGrant.State.CALL_UNDER_WAY, rig.controller.grant.state)
        assertTrue(rig.events.isEmpty())
        val snap = rig.controller.calls().single()
        assertEquals("dialing", snap["state"])
        assertEquals(false, snap["answered"])
    }

    @Test
    fun aRefusedStartLeavesNoCall() {
        val rig = Rig()
        val o = rig.call { rig.controller.startOutgoing(ID_A, null, it) }
        rig.telecom.events().onAddFailed()
        assertEquals("failed", o.failure?.code)
        assertTrue(rig.controller.calls().isEmpty())
        assertNull("an outgoing id may be used again", rig.call { rig.controller.startOutgoing(ID_A, null, it) }.failure)
    }

    @Test
    fun connectedSetsTelecomActive() {
        val rig = Rig()
        val control = rig.outgoing()
        rig.call { rig.controller.reportConnecting(ID_A, it) }
        rig.call { rig.controller.reportConnected(ID_A, it) }
        rig.call { rig.controller.reportConnected(ID_A, it) }
        assertEquals(1, control.setActiveCalls)
        assertEquals("active", rig.controller.calls().single()["state"])
    }

    // endregion

    // region ends (design §4.3)

    @Test
    fun declineFromTheUiIsTheUsersDecline() {
        val rig = Rig()
        val control = rig.ringing()
        rig.controller.grant.acceptPending(ID_A, 0)
        rig.controller.declineFromUi(ID_A)
        assertEquals(listOf(DisconnectCause.REJECTED), control.disconnects)
        assertEquals("declinedByUser", rig.events.last()["cause"])
        assertEquals(false, rig.events.last()["answered"])
        assertEquals(AcceptGrant.State.NONE, rig.controller.grant.state)
        assertFalse(rig.ringer.ringing)
    }

    @Test
    fun telecomEndsAreNotDeclines() {
        var rig = Rig()
        rig.ringing()
        rig.telecom.events().onDisconnect(DisconnectCause.LOCAL)
        assertEquals("unanswered", rig.events.last()["cause"])

        rig = Rig()
        rig.ringing()
        rig.telecom.events().onAnswer()
        rig.telecom.events().onDisconnect(DisconnectCause.LOCAL)
        assertEquals("endedByUser", rig.events.last()["cause"])
        assertEquals(true, rig.events.last()["answered"])
        assertEquals(1, rig.kinds().count { it == "ended" })
        rig.telecom.events().onFinished()
        assertEquals(1, rig.kinds().count { it == "ended" })
    }

    @Test
    fun appEndsCarryTheirCause() {
        val rig = Rig()
        val control = rig.ringing()
        rig.call { rig.controller.endCall(ID_A, EndCause.ANSWERED_ELSEWHERE, it) }
        rig.call { rig.controller.endCall(ID_A, EndCause.ANSWERED_ELSEWHERE, it) }
        assertEquals(listOf(DisconnectCause.ANSWERED_ELSEWHERE), control.disconnects)
        assertEquals(listOf("shown", "ended"), rig.kinds())
        assertEquals("answeredElsewhere", rig.events.last()["cause"])
    }

    @Test
    fun theRingTimeIsFixedAtTheReport() {
        val rig = Rig()
        val control = rig.ringing()
        rig.scheduler.advance(20_000)
        rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        rig.scheduler.advance(15_000)
        assertEquals(listOf(DisconnectCause.MISSED), control.disconnects)
        assertEquals("unanswered", rig.events.last()["cause"])
    }

    @Test
    fun anAnsweredCallDoesNotTimeOut() {
        val rig = Rig()
        val control = rig.ringing()
        rig.telecom.events().onAnswer()
        rig.scheduler.advance(120_000)
        assertTrue(control.disconnects.isEmpty())
    }

    @Test
    fun swipingTheAppAwayEndsACallUnderWayButNotARingingOne() {
        var rig = Rig()
        rig.ringing()
        rig.controller.onTaskRemoved()
        assertEquals(listOf("shown"), rig.kinds())
        rig = Rig()
        rig.ringing()
        rig.telecom.events().onAnswer()
        rig.controller.onTaskRemoved()
        assertEquals("endedByUser", rig.events.last()["cause"])
    }

    @Test
    fun theServiceStaysUntilTheAppHandledTheEnd() {
        val rig = Rig()
        rig.ringing()
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        assertEquals(0, rig.platform.stops)
        assertEquals(1, rig.platform.ending.size)
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        assertEquals(1, rig.platform.stops)
        assertTrue(rig.controller.calls().isEmpty())
    }

    @Test
    fun theServiceStopsAfter35SecondsWithoutAnAcknowledgement() {
        val rig = Rig()
        rig.ringing()
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.scheduler.advance(35_200)
        assertEquals(1, rig.platform.stops)
        assertEquals(0, rig.controller.hub.queuedCount)
    }

    @Test
    fun disconnectCodes() {
        assertEquals(DisconnectCause.REJECTED, CallController.disconnectCode(EndCause.DECLINED_BY_USER))
        assertEquals(DisconnectCause.LOCAL, CallController.disconnectCode(EndCause.ENDED_BY_USER))
        assertEquals(DisconnectCause.LOCAL, CallController.disconnectCode(EndCause.ENDED_BY_APP))
        assertEquals(DisconnectCause.REMOTE, CallController.disconnectCode(EndCause.REMOTE_ENDED))
        assertEquals(DisconnectCause.MISSED, CallController.disconnectCode(EndCause.UNANSWERED))
        assertEquals(DisconnectCause.ERROR, CallController.disconnectCode(EndCause.FAILED))
        assertEquals(DisconnectCause.ANSWERED_ELSEWHERE, CallController.disconnectCode(EndCause.ANSWERED_ELSEWHERE))
        assertEquals(DisconnectCause.OTHER, CallController.disconnectCode(EndCause.RESET))
    }

    // endregion

    // region mute (I-13, D-19)

    @Test
    fun aMuteTheAppSetIsNotOpenedByTheSystem() {
        val rig = Rig()
        rig.ringing()
        rig.telecom.events().onAnswer()
        rig.events.clear()
        rig.call { rig.controller.setMuted(ID_A, true, it) }
        rig.telecom.events().onMuted(false)
        assertEquals(listOf(true), rig.events.map { it["muted"] })
        assertEquals(true, rig.controller.calls().single()["muted"])
    }

    @Test
    fun aRemoteScreensMuteIsTheSystemsAndItsUnmuteUndoesIt() {
        val rig = Rig()
        rig.ringing()
        rig.events.clear()
        rig.telecom.events().onMuted(false)
        assertTrue("a first false is ignored", rig.events.isEmpty())
        rig.telecom.events().onMuted(true)
        rig.telecom.events().onMuted(false)
        assertEquals(listOf(true, false), rig.events.map { it["muted"] })
    }

    @Test
    fun theAppsUnmuteAlsoClearsTheDeviceMute() {
        val rig = Rig()
        rig.ringing()
        rig.telecom.events().onMuted(true)
        rig.audio.globalMute = true
        rig.call { rig.controller.setMuted(ID_A, false, it) }
        assertFalse(rig.audio.globalMute)
        assertEquals(false, rig.events.last()["muted"])
    }

    @Test
    fun anUnchangedSetMutedStillSendsAnEventAndSeqOnlyRises() {
        val rig = Rig()
        rig.ringing()
        rig.call { rig.controller.setMuted(ID_A, false, it) }
        rig.call { rig.controller.setMuted(ID_A, false, it) }
        assertEquals(listOf("shown", "muteChanged", "muteChanged"), rig.kinds())
        val seqs = rig.events.map { it["seq"] as Int }
        assertEquals(seqs.sorted().distinct(), seqs)
    }

    // endregion

    // region speaker (design §7.5)

    @Test
    fun speakerOnAndBackToThePreviousEndpoint() {
        val rig = Rig()
        val control = rig.ringing()
        control.routes = listOf(AudioRoute.RECEIVER, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        rig.telecom.events().onRoute(AudioRoute.RECEIVER)
        rig.telecom.events().onRoute(AudioRoute.BLUETOOTH)
        rig.events.clear()
        assertNull(rig.call { rig.controller.setSpeaker(ID_A, true, it) }.failure)
        assertTrue("the endpoint flow sends the change, not the request", rig.events.isEmpty())
        rig.telecom.events().onRoute(AudioRoute.SPEAKER)
        assertNull(rig.call { rig.controller.setSpeaker(ID_A, false, it) }.failure)
        assertEquals(listOf(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH), control.routeRequests)
    }

    @Test
    fun speakerOffWithoutAPreviousEndpointPrefersBluetoothThenWiredThenEarpiece() {
        val rig = Rig()
        val control = rig.ringing()
        control.routes = listOf(AudioRoute.RECEIVER, AudioRoute.SPEAKER, AudioRoute.WIRED)
        rig.telecom.events().onRoute(AudioRoute.SPEAKER)
        rig.call { rig.controller.setSpeaker(ID_A, false, it) }
        assertEquals(listOf(AudioRoute.WIRED), control.routeRequests)
    }

    @Test
    fun anUnchangedSpeakerRequestStillSendsTheRoute() {
        val rig = Rig()
        val control = rig.ringing()
        rig.telecom.events().onRoute(AudioRoute.SPEAKER)
        rig.events.clear()
        rig.call { rig.controller.setSpeaker(ID_A, true, it) }
        assertEquals(listOf("speaker"), rig.events.map { it["route"] })
        assertTrue(control.routeRequests.isEmpty())
    }

    @Test
    fun aMissingOrRefusedEndpointIsRefused() {
        val rig = Rig()
        val control = rig.ringing()
        control.routes = listOf(AudioRoute.RECEIVER)
        rig.telecom.events().onRoute(AudioRoute.RECEIVER)
        control.routeResult = RouteResult.NO_ENDPOINT
        assertEquals("platformRefused", rig.call { rig.controller.setSpeaker(ID_A, true, it) }.failure?.code)
    }

    // endregion

    // region tones, incoming screen, acknowledgements

    @Test
    fun tonesStopWithTheCall() {
        val rig = Rig()
        rig.outgoing()
        rig.call { rig.controller.playTone(ID_A, CallTone.RINGBACK, it) }
        assertEquals(listOf(CallTone.RINGBACK), rig.tones.played)
        rig.call { rig.controller.endCall(ID_A, EndCause.ENDED_BY_APP, it) }
        assertEquals(1, rig.tones.stops)
    }

    @Test
    fun theIncomingScreenOpensOnlyForARingingCallWhileTheHostIsVisible() {
        val rig = Rig()
        assertEquals("unknownCall", rig.call { rig.controller.showIncomingScreen(ID_A, it) }.failure?.code)
        rig.ringing()
        assertEquals("platformRefused", rig.call { rig.controller.showIncomingScreen(ID_A, it) }.failure?.code)
        rig.host.resumed = true
        assertNull(rig.call { rig.controller.showIncomingScreen(ID_A, it) }.failure)
        assertEquals(1, rig.platform.incomingScreens)
        rig.telecom.events().onAnswer()
        assertEquals("platformRefused", rig.call { rig.controller.showIncomingScreen(ID_A, it) }.failure?.code)
    }

    @Test
    fun aNewEngineGetsTheQueuedEventsOnce() {
        val rig = Rig()
        rig.ringing()
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        val late = mutableListOf<Any?>()
        val key = java.util.UUID.randomUUID()
        rig.controller.hub.attach(key) { late.add(it) }
        assertEquals(2, late.size)
        rig.controller.hub.detach(key)
        rig.controller.hub.attach(key) { late.add(it) }
        assertEquals(2, late.size)
    }

    @Test
    fun aFullyAcknowledgedCallIsNotReplayedToANewEngine() {
        val rig = Rig()
        rig.ringing()
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        val late = mutableListOf<Any?>()
        rig.controller.hub.attach(java.util.UUID.randomUUID()) { late.add(it) }
        assertTrue("handled by the app already", late.isEmpty())
        assertEquals("still refused as recently ended", "alreadyEnded",
            rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }.failure?.code)
    }

    @Test
    fun theLabelStaysInMemoryOnly() {
        val rig = Rig()
        rig.ringing()
        rig.call { rig.controller.updateLabel(ID_A, "Alice", it) }
        assertEquals("Alice", rig.controller.ringingCall?.label)
        assertEquals("Test Call", rig.telecom.added.single().first.displayName)
        assertFalse(rig.controller.calls().single().containsValue("Alice"))
    }

    // endregion
}
