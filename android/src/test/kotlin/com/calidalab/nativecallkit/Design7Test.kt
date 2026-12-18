/**
 * @file        Design7Test.kt
 * @description The rules of the design's 7th revision on the Android controller (§15.11, X-01…X-10): the
 *              record ends before Telecom is disconnected, so a Telecom end that arrives inside disconnect
 *              finds it ended; an error while showing ends the call failed; requests that wait for Telecom's
 *              add share its result; reportConnected needs an answer; a label change bumps seq; adds run one
 *              at a time; notification ids stay in the configured range; a second answer of a method call
 *              only throws in a debuggable app.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - Design7Test: the cases, on the fakes of Fakes.kt
 */

package com.calidalab.nativecallkit

import android.telecom.DisconnectCause
import io.flutter.plugin.common.MethodChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Design7Test {
    private fun Rig.ended(id: String = ID_A) = events.filter { it["kind"] == "ended" && it["id"] == id }

    private fun Rig.seq(id: String = ID_A) = controller.calls().first { it["id"] == id }["seq"] as Int

    // --- X-01: the record ends first, Telecom after ---

    @Test
    fun aTelecomEndInsideDisconnectFindsTheCallEnded() {
        val rig = Rig()
        val c = rig.ringing()
        val events = rig.telecom.events()
        // Main.immediate: Telecom's end of the call reaches us before disconnect returns.
        c.duringDisconnect = {
            events.onDisconnect(DisconnectCause.LOCAL)
            events.onFinished()
        }
        val o = rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        assertNull(o.failure)
        assertEquals(listOf(DisconnectCause.REMOTE), c.disconnects)
        val ended = rig.ended()
        assertEquals("one ended event per call (I-10)", 1, ended.size)
        assertEquals("the app's cause, not Telecom's echo", "remoteEnded", ended.single()["cause"])
    }

    @Test
    fun theEndedEventCarriesAHigherSeqThanEveryEventBefore() {
        val rig = Rig()
        val c = rig.ringing()
        val events = rig.telecom.events()
        c.duringDisconnect = { events.onFinished() }
        rig.call { rig.controller.endCall(ID_A, EndCause.ENDED_BY_APP, it) }
        val seqs = rig.events.filter { it["id"] == ID_A }.map { it["seq"] as Int }
        assertEquals(seqs.sorted().distinct(), seqs)
    }

    // --- X-03: an error while showing ---

    @Test
    fun anErrorWhileShowingEndsTheCallFailedAndDisconnectsIt() {
        val rig = Rig()
        rig.platform.failForeground = true
        val o = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        val c = FakeControl()
        rig.telecom.events().onAdded(c)
        assertEquals("failed", o.failure?.code)
        assertEquals(listOf(DisconnectCause.ERROR), c.disconnects)
        assertEquals("failed", rig.ended().single()["cause"])
        assertFalse(rig.ringer.ringing)
        assertNull(rig.controller.store.live(ID_A))
        assertFalse("not shown", rig.kinds().contains("shown"))
    }

    // --- X-10: requests waiting for the add ---

    @Test
    fun aSecondStartWhileTelecomAddsGetsTheFirstResultAndOnlyANewLabel() {
        val rig = Rig()
        val first = rig.call { rig.controller.startOutgoing(ID_A, "Alice", it) }
        val second = rig.call { rig.controller.startOutgoing(ID_A, "Alice B", it) }
        assertFalse("answered before Telecom added the call", second.done)
        assertEquals(1, rig.telecom.added.size)
        assertEquals("Alice B", rig.controller.store.live(ID_A)?.label)
        rig.telecom.events().onAdded(FakeControl())
        assertTrue(first.done && first.failure == null)
        assertTrue(second.done && second.failure == null)
    }

    @Test
    fun aSecondStartWhileTelecomAddsFailsWithTheFirstWhenTelecomRefuses() {
        val rig = Rig()
        val first = rig.call { rig.controller.startOutgoing(ID_A, null, it) }
        val second = rig.call { rig.controller.startOutgoing(ID_A, null, it) }
        rig.telecom.events().onAddFailed()
        assertEquals("failed", first.failure?.code)
        assertEquals("failed", second.failure?.code)
    }

    @Test
    fun aCallThatEndsWhileTelecomAddsItAnswersAlreadyEndedAndIsDisconnectedOnAdd() {
        val rig = Rig()
        val report = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        val again = rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        assertEquals("alreadyEnded", report.failure?.code)
        assertEquals("alreadyEnded", again.failure?.code)
        val c = FakeControl()
        rig.telecom.events().onAdded(c)
        assertEquals(listOf(DisconnectCause.REMOTE), c.disconnects)
        assertFalse(rig.kinds().contains("shown"))
        assertEquals(0, rig.ringer.starts)
        assertEquals(1, rig.ended().size)
    }

    @Test
    fun theSameOutgoingIdAfterTheAddRefreshesOnlyTheLabel() {
        val rig = Rig()
        rig.outgoing()
        val before = rig.seq()
        val o = rig.call { rig.controller.startOutgoing(ID_A, "New name", it) }
        assertTrue(o.done && o.failure == null)
        assertEquals(1, rig.telecom.added.size)
        assertEquals("New name", rig.controller.store.live(ID_A)?.label)
        assertEquals(before + 1, rig.seq())
        rig.call { rig.controller.startOutgoing(ID_A, "New name", it) }
        assertEquals("the same label changes nothing", before + 1, rig.seq())
    }

    // --- X-08: states run in order ---

    @Test
    fun reportConnectedOfAnUnansweredIncomingCallFails() {
        val rig = Rig()
        rig.ringing()
        val before = rig.seq()
        val o = rig.call { rig.controller.reportConnected(ID_A, it) }
        assertEquals("failed", o.failure?.code)
        assertEquals("ringing", rig.controller.calls().single()["state"])
        assertEquals(before, rig.seq())
        rig.telecom.events().onAnswer()
        assertNull(rig.call { rig.controller.reportConnected(ID_A, it) }.failure)
        assertEquals("active", rig.controller.calls().single()["state"])
    }

    // --- label seq ---

    @Test
    fun aNewLabelBumpsSeqAndTheSameLabelDoesNot() {
        val rig = Rig()
        rig.ringing()
        val before = rig.seq()
        rig.call { rig.controller.updateLabel(ID_A, "Bob", it) }
        assertEquals(before + 1, rig.seq())
        rig.call { rig.controller.updateLabel(ID_A, "Bob", it) }
        assertEquals(before + 1, rig.seq())
    }

    // --- X-04: notification ids ---

    @Test
    fun notificationIdsTakeTurnsInsideTheConfiguredRange() {
        val rig = Rig()
        val base = CallKitConfig.DEFAULT_NOTIFICATION_ID_BASE
        val seen = mutableListOf<Int>()
        repeat(CallNotifications.CALL_IDS + 2) {
            val id = java.util.UUID.randomUUID().toString()
            rig.call { rig.controller.reportIncoming(id, emptyMap(), it) }
            seen.add(rig.controller.store.live(id)!!.notificationId)
            rig.telecom.events().onAddFailed()
        }
        assertTrue(seen.all { it in base until base + CallNotifications.CALL_IDS })
        assertEquals(CallNotifications.CALL_IDS, seen.take(CallNotifications.CALL_IDS).distinct().size)
        assertEquals("ids come round again", seen[0], seen[CallNotifications.CALL_IDS])
    }

    // --- X-09b: one add at a time ---

    @Test
    fun addsRunOneAtATimeAndTheNextStartsWhenTheFirstSettles() {
        val q = OneAtATime()
        val log = mutableListOf<String>()
        var settleA: (() -> Unit)? = null
        q.submit { s -> log.add("a"); settleA = s }
        q.submit { s -> log.add("b"); s() }
        q.submit { s -> log.add("c"); s() }
        assertEquals(listOf("a"), log)
        settleA!!()
        assertEquals(listOf("a", "b", "c"), log)
        settleA!!()
        assertEquals("a second settle starts nothing", listOf("a", "b", "c"), log)
        q.submit { s -> log.add("d"); s() }
        assertEquals(listOf("a", "b", "c", "d"), log)
    }

    // --- channel layer: one answer ---

    private class Recording : MethodChannel.Result {
        val answers = mutableListOf<String>()
        override fun success(result: Any?) {
            answers.add("ok")
        }
        override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
            answers.add(errorCode)
        }
        override fun notImplemented() {
            answers.add("notImplemented")
        }
    }

    @Test
    fun aSecondAnswerIsDroppedInAReleaseApp() {
        val r = Recording()
        val reply = OnceReply(r, strict = false)
        reply.ok()
        reply.fail(Failure.BUSY)
        assertEquals(listOf("ok"), r.answers)
    }

    @Test(expected = IllegalStateException::class)
    fun aSecondAnswerThrowsInADebuggableApp() {
        val reply = OnceReply(Recording(), strict = true)
        reply.ok()
        reply.ok()
    }
}
