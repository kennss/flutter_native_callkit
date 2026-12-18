/**
 * @file        PlatformRobolectricTest.kt
 * @description Robolectric tests of the Android pieces that need a framework: the Telecom call attributes
 *              (capabilities 0, no address, excluded from the log), the notifications (anonymous, full-screen
 *              intent, call intents without action, data or identifier), the lock-screen grant, the event hub
 *              and the argument checks.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18 (decline through the service while the engine is attached)
 *
 * @functions
 *  - PlatformRobolectricTest: the cases
 */

package com.calidalab.nativecallkit

import android.app.Notification
import android.content.Context
import android.net.Uri
import androidx.core.telecom.CallAttributesCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlatformRobolectricTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun callAttributesAreAnonymousWithoutCapabilitiesAndOffTheLog() {
        val a = CoreTelecom.attributes(CallSpec(ID_A, true, "Test Call"))
        assertEquals("Test Call", a.displayName.toString())
        assertEquals(Uri.EMPTY, a.address)
        assertEquals(CallAttributesCompat.DIRECTION_INCOMING, a.direction)
        assertEquals(CallAttributesCompat.CALL_TYPE_AUDIO_CALL, a.callType)
        assertEquals("no SUPPORTS_SET_INACTIVE (P5-06)", 0, a.callCapabilities)
        assertEquals(true, a.isLogExcluded)
        assertEquals(CallAttributesCompat.DIRECTION_OUTGOING, CoreTelecom.attributes(CallSpec(ID_A, false, "x")).direction)
    }

    @Test
    fun theRingingNotificationIsAnonymousWithAFullScreenIntent() {
        CallNotifications.channels(context)
        val config = CallKitConfig(35, android.R.drawable.sym_call_incoming, null, 0, 0, 0)
        val n = CallNotifications.build(context, config, ID_A, 7100, NotificationKind.RINGING, true)
        assertNotNull(n.fullScreenIntent)
        assertEquals(Notification.CATEGORY_CALL, n.category)
        assertEquals(CallNotifications.CHANNEL_INCOMING, n.channelId)
        val text = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT).joinToString { n.extras.getCharSequence(it).toString() }
        assertFalse(text.contains(ID_A))
        val ongoing = CallNotifications.build(context, config, ID_A, 7100, NotificationKind.ONGOING, true)
        assertNull(ongoing.fullScreenIntent)
        assertEquals(CallNotifications.CHANNEL_ONGOING, ongoing.channelId)
    }

    @Test
    fun declineGoesToTheServiceWhileTheEngineIsAttachedElseToTheActivity() {
        // Lock screen: SystemUI asks for the unlock before any Activity PendingIntent (design §7.4).
        val warm = CallNotifications.endIntent(context, 7100, ID_A, hostAlive = true)
        assertTrue(warm.isService)
        val cold = CallNotifications.endIntent(context, 7100, ID_A, hostAlive = false)
        assertTrue(cold.isActivity)
        val ringing = CallNotifications.build(context, CallKitConfig(35, android.R.drawable.sym_call_incoming, null, 0, 0, 0),
            ID_A, 7100, NotificationKind.RINGING, hostAlive = true)
        assertTrue("the decline button is the service", ringing.actions.any { it.actionIntent.isService })
        assertTrue("the answer button stays an Activity (a visible window for the microphone)", ringing.actions.any { it.actionIntent.isActivity })
    }

    @Test
    fun callIntentsCarryTheIdOnlyAsAnExtra() {
        val i = CallNotifications.callIntent(context, DeclineActivity::class.java, ID_A)
        assertNull(i.action)
        assertNull(i.data)
        assertNull(i.identifier)
        assertEquals(ID_A, i.getStringExtra(CallNotifications.EXTRA_ID))
    }

    @Test
    fun theGrantMovesAndExpires() {
        val g = AcceptGrant()
        val seen = mutableListOf<AcceptGrant.State>()
        g.addListener { seen.add(it) }
        g.acceptPending(ID_A, 0)
        assertTrue(g.showWhenLocked)
        g.expire(59_000)
        assertEquals(AcceptGrant.State.ACCEPT_PENDING, g.state)
        g.expire(60_000)
        assertEquals(AcceptGrant.State.NONE, g.state)
        g.acceptPending(ID_A, 0)
        g.callUnderWay(ID_A)
        g.expire(120_000)
        assertEquals("a call under way does not expire", AcceptGrant.State.CALL_UNDER_WAY, g.state)
        g.callEnded(ID_B)
        assertEquals(AcceptGrant.State.CALL_UNDER_WAY, g.state)
        g.callEnded(ID_A)
        assertEquals(AcceptGrant.State.NONE, g.state)
        assertEquals(
            listOf(AcceptGrant.State.ACCEPT_PENDING, AcceptGrant.State.NONE, AcceptGrant.State.ACCEPT_PENDING,
                AcceptGrant.State.CALL_UNDER_WAY, AcceptGrant.State.NONE),
            seen,
        )
    }

    @Test
    fun theHubDropsTheOldestAndTellsOnlyEnginesThatMissedThem() {
        val hub = EventHub()
        val got = mutableListOf<Map<*, *>>()
        hub.attach(java.util.UUID.randomUUID()) { got.add(it as Map<*, *>) }
        repeat(EventHub.CAPACITY + 2) { hub.post(mapOf("kind" to "providerReset", "count" to it), null, 0) }
        assertEquals("an attached engine received them all", 0, got.count { it["kind"] == "eventsDropped" })
        assertEquals(EventHub.CAPACITY + 2, got.size)
        assertEquals(EventHub.CAPACITY, hub.queuedCount)
        val late = mutableListOf<Map<*, *>>()
        hub.attach(java.util.UUID.randomUUID()) { late.add(it as Map<*, *>) }
        assertEquals(mapOf("kind" to "eventsDropped", "count" to 2), late.first())
        assertEquals(EventHub.CAPACITY + 1, late.size)
        hub.purge({ false }, 35_000)
        assertEquals(0, hub.queuedCount)
        val afterPurge = mutableListOf<Any?>()
        hub.attach(java.util.UUID.randomUUID()) { afterPurge.add(it) }
        assertTrue("nothing missed once the dropped events would be gone too", afterPurge.isEmpty())
    }

    @Test
    fun argumentChecks() {
        assertTrue(CallIds.isValid(ID_A))
        assertFalse(CallIds.isValid(ID_A.uppercase()))
        assertFalse(CallIds.isValid("x"))
        assertFalse(CallIds.isValid(null))
        assertFalse(CallIds.isValidExtra(mapOf("" to "v")))
        assertFalse(CallIds.isValidExtra((0..8).associate { "k$it" to "v" }))
        assertTrue(CallIds.isValidExtra(mapOf("pushNonce" to "n")))
        assertFalse(CallIds.isValidLabel("x".repeat(129)))
    }

    @Test
    fun theStoreKeepsTombstonesUntilAcknowledgedOr35Seconds() {
        val store = CallStore()
        val r = CallRecord(ID_A, CallDirection.INCOMING, CallPhase.RINGING, emptyMap(), null, 1)
        store.insert(r)
        assertEquals(Admission.SAME_LIVE, store.admit(ID_A))
        assertEquals(Admission.BUSY, store.admit(ID_B))
        store.end(r, EndCause.REMOTE_ENDED, 0)
        assertEquals(Admission.ALREADY_ENDED, store.admit(ID_A))
        assertEquals(Admission.NEW, store.admit(ID_B))
        assertTrue(AckKind.ENDED in store.tombstone(ID_A)!!.pendingAcks)
        store.acknowledge(ID_A, AckKind.ENDED)
        assertNull(store.tombstone(ID_A))
        assertTrue(store.isRecentlyEnded(ID_A))
        store.expire(35_000)
        assertFalse(store.hasCall(ID_A) || store.isRecentlyEnded(ID_A))
    }
}
