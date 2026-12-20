/**
 * @file        ProximityTest.kt
 * @description The proximity screen-off rule (proximity design 2026-12-21 §3, §5): held while the live call is on
 *              the earpiece and not ringing in, the screen on at once when the route leaves the earpiece and when
 *              the phone leaves the ear after the end, no repeated calls, nothing left for the next call.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-21
 * @lastUpdated 2026-12-21
 *
 * @functions
 *  - ProximityTest: the cases (§5 1–7)
 */

package com.calidalab.nativecallkit

import android.telecom.DisconnectCause
import org.junit.Assert.assertEquals
import org.junit.Test

class ProximityTest {
    @Test
    fun anOutgoingCallOnTheEarpieceHoldsItWhileDialing() {
        val rig = Rig()
        rig.outgoing()
        assertEquals("no route reported yet: the screen stays", emptyList<String>(), rig.proximity.calls)
        rig.telecom.events().onRoute(AudioRoute.RECEIVER)
        assertEquals(listOf("hold"), rig.proximity.calls)
    }

    @Test
    fun aRingingIncomingCallDoesNotHoldItTheAnsweredOneDoes() {
        val rig = Rig()
        rig.ringing()
        rig.telecom.events().onRoute(AudioRoute.RECEIVER)
        assertEquals("the screen is looked at to answer", emptyList<String>(), rig.proximity.calls)
        rig.host.resumed = true
        rig.call { rig.controller.answer(ID_A, it) }
        assertEquals(listOf("hold"), rig.proximity.calls)
    }

    @Test
    fun leavingTheEarpieceTurnsTheScreenOnAtOnceAndComingBackHoldsAgain() {
        val rig = Rig()
        rig.outgoing()
        val events = rig.telecom.events()
        events.onRoute(AudioRoute.RECEIVER)
        events.onRoute(AudioRoute.SPEAKER)
        events.onRoute(AudioRoute.RECEIVER)
        assertEquals(listOf("hold", "release:now", "hold"), rig.proximity.calls)
    }

    @Test
    fun noOtherRouteHoldsIt() {
        for (route in listOf(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH, AudioRoute.WIRED, AudioRoute.OTHER)) {
            val rig = Rig()
            rig.outgoing()
            rig.telecom.events().onRoute(route)
            assertEquals(route.wire, emptyList<String>(), rig.proximity.calls)
        }
    }

    @Test
    fun everyEndLetsTheScreenComeOnWhenThePhoneLeavesTheEarOnce() {
        val ends: List<Pair<String, (Rig) -> Unit>> = listOf(
            "app" to { r -> r.call { r.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) } },
            "telecom" to { r -> r.telecom.events().onDisconnect(DisconnectCause.LOCAL) },
            "finished" to { r -> r.telecom.events().onFinished() },
        )
        for ((name, end) in ends) {
            val rig = Rig()
            rig.outgoing()
            rig.telecom.events().onRoute(AudioRoute.RECEIVER)
            end(rig)
            end(rig)
            assertEquals(name, listOf("hold", "release:far"), rig.proximity.calls)
        }
    }

    @Test
    fun theSameRouteOrAnotherStateChangeCallsNothingMore() {
        val rig = Rig()
        rig.outgoing()
        val events = rig.telecom.events()
        events.onRoute(AudioRoute.RECEIVER)
        events.onRoute(AudioRoute.RECEIVER)
        rig.call { rig.controller.setMuted(ID_A, true, it) }
        rig.call { rig.controller.reportConnected(ID_A, it) }
        assertEquals(listOf("hold"), rig.proximity.calls)
    }

    @Test
    fun theNextCallStartsFromNothing() {
        val rig = Rig()
        rig.outgoing()
        rig.telecom.events().onRoute(AudioRoute.RECEIVER)
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.scheduler.advance(40_000)
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        rig.outgoing(ID_B)
        rig.telecom.events().onRoute(AudioRoute.RECEIVER)
        assertEquals(listOf("hold", "release:far", "hold"), rig.proximity.calls)
    }
}
