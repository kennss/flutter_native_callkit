/**
 * @file        OneIncomingUiTest.kt
 * @description One incoming UI at a time (design §7.2, 2026-12-30): while the incoming screen is in front the ringing
 *              notification stays in the shade; the banner comes when no screen opens and comes back when the user
 *              leaves the screen with the call still ringing. Over the real AndroidPlatform, CallService and
 *              IncomingCallActivity; the channel of the posted notification decides whether Android shows a banner.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-30
 * @lastUpdated 2026-12-30
 *
 * @functions
 *  - OneIncomingUiTest: the cases
 */

package com.calidalab.nativecallkit

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.os.Looper
import android.os.PowerManager
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OneIncomingUiTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var rig: LiveRig? = null

    @After
    fun tearDown() {
        CallService.stop()
        CallService::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        (CallService::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(null) as ArrayList<*>).clear()
        CallKitCore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        rig?.dispose()
    }

    /** A ringing call; [visible]: the app is in front when it comes. */
    private fun ring(visible: Boolean): LiveRig {
        val r = LiveRig(context).also { rig = it }
        if (visible) {
            val host = Robolectric.buildActivity(Activity::class.java).create()
            r.tracker.register(host.get())
            host.start().resume()
        }
        r.ringing()
        r.start()
        return r
    }

    private fun screen(): ActivityController<IncomingCallActivity> =
        Robolectric.buildActivity(IncomingCallActivity::class.java).create().start().resume()

    private fun keyguard(locked: Boolean) =
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(locked)

    private fun display(on: Boolean) = shadowOf(context.getSystemService(PowerManager::class.java)).turnScreenOn(on)

    /** The live call's notification id: another one each time the banner has to come again. */
    private fun LiveRig.nid(): Int = controller.store.liveRecord!!.notificationId

    /** Whether Android may show the call's notification as a banner: only the high-importance channel does. */
    private fun LiveRig.banner(): Boolean = notification(nid())!!.channelId == CallNotifications.CHANNEL_INCOMING

    /** The call has one notification, a new one since [before]: only those get a banner or open the full screen. */
    private fun LiveRig.assertNewSince(before: Int) {
        assertTrue("a new notification", nid() != before)
        assertNull("the one before is gone", notification(before))
        assertEquals(nid(), service!!.currentId)
    }

    @Test
    fun theAppInFrontOpensTheScreenAndNoBannerIsEverPosted() {
        val r = ring(visible = true)
        assertTrue("the banner waits for the app to ask for the screen", !r.banner())
        r.controller.showIncomingScreen(ID_A, r.ok())
        r.scheduler.advance(1_000)
        assertTrue("the screen is on its way", !r.banner())
        screen()
        r.scheduler.advance(10_000)
        assertTrue("the screen is in front", !r.banner())
        assertEquals("service", r.endTarget(r.nid()))
        assertNotNull("still a call notification Android accepts without a service", r.notification()!!.fullScreenIntent)
    }

    @Test
    fun theAppInFrontWithoutTheScreenGetsTheBanner() {
        val r = ring(visible = true)
        r.scheduler.advance(499)
        assertTrue(!r.banner())
        r.scheduler.advance(1)
        assertTrue(r.banner())
    }

    @Test
    fun aScreenThatNeverStartsLeavesTheBanner() {
        val r = ring(visible = true)
        r.controller.showIncomingScreen(ID_A, r.ok())
        r.scheduler.advance(2_000)
        assertTrue(r.banner())
    }

    @Test
    fun anotherAppInFrontOrALockedPhoneGetsTheBannerAndTheFullScreenIntentAtOnce() {
        val r = ring(visible = false)
        assertTrue(r.banner())
        assertNotNull(r.notification()!!.fullScreenIntent)
        // The full-screen intent opened the screen: the banner goes.
        screen()
        assertTrue(!r.banner())
    }

    @Test
    fun leavingTheScreenWhileItRingsBringsTheBannerBackAndReturningTakesItAway() {
        val r = ring(visible = false)
        val s = screen()
        val before = r.nid()
        s.pause().stop()
        assertTrue(r.banner())
        r.assertNewSince(before)
        s.restart().resume()
        assertTrue(!r.banner())
    }

    @Test
    fun theDisplayGoingOffIsNotLeavingTheScreen() {
        val r = ring(visible = false)
        val s = screen()
        display(on = false)
        s.pause().stop()
        assertTrue("the display would come on again", !r.banner())
        display(on = true)
        s.restart().resume()
        assertTrue(!r.banner())
        s.pause().stop()
        assertTrue(r.banner())
    }

    @Test
    fun leavingJustBeforeTheDisplayGoesOffBringsTheBannerWhenItIsBack() {
        // Home, then the power button before Android stopped the screen: it stops with the display off, and nothing
        // starts it again.
        val r = ring(visible = false)
        val s = screen()
        display(on = false)
        s.pause().stop()
        r.scheduler.advance(10_000)
        assertTrue("nothing while the display is off", !r.banner())
        display(on = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the screen may be coming back", !r.banner())
        val before = r.nid()
        r.scheduler.advance(2_000)
        assertTrue(r.banner())
        r.assertNewSince(before)
    }

    @Test
    fun theDisplayBackOnWithTheScreenPostsNoBanner() {
        val r = ring(visible = false)
        val s = screen()
        display(on = false)
        s.pause().stop()
        display(on = true)
        shadowOf(Looper.getMainLooper()).idle()
        s.restart().resume()
        r.scheduler.advance(10_000)
        assertTrue(!r.banner())
    }

    @Test
    fun theDisplayGoingOffOverTheAppLeavesTheFullScreenIntentItsFirstPost() {
        // SystemUI starts the full-screen intent only when a notification is added, not when it is updated.
        display(on = false)
        assertTrue(ring(visible = true).banner())
    }

    @Test
    fun theAppOverTheLockScreenLeavesTheFullScreenIntentItsFirstPost() {
        keyguard(locked = true)
        assertTrue(ring(visible = true).banner())
    }

    @Test
    fun homeThenThePowerButtonBeforeTheScreenStoppedBringsTheBannerAtHome() {
        val r = ring(visible = false)
        val s = screen()
        val before = r.nid()
        s.pause()
        assertTrue("left with the display on", r.banner())
        r.assertNewSince(before)
        display(on = false)
        s.stop()
        assertTrue(r.banner())
    }

    @Test
    fun leavingTheScreenOnTheLockScreenDoesNotAlertAgain() {
        // An alert there would light the display again at the next power press (SystemUI escalates it).
        keyguard(locked = true)
        val r = ring(visible = false)
        val before = r.nid()
        screen().pause().stop()
        assertTrue(r.banner())
        assertEquals(before, r.nid())
    }

    @Test
    fun aPhoneLockedBeforeTheScreenOpenedGetsTheFullScreenIntentAsANewNotification() {
        val r = ring(visible = true)
        val before = r.nid()
        keyguard(locked = true)
        r.scheduler.advance(500)
        assertTrue(r.banner())
        assertNotNull(r.notification(r.nid())!!.fullScreenIntent)
        r.assertNewSince(before)
    }

    @Test
    fun aNewNotificationKeepsTheServiceInTheForeground() {
        val r = ring(visible = true)
        display(on = false)
        r.scheduler.advance(500)
        assertTrue(r.banner())
        assertTrue(!shadowOf(r.service).isForegroundStopped)
        val now = r.nid()
        r.controller.declineFromUi(ID_A)
        assertEquals(context.getString(R.string.nck_ending), r.text(r.notification(now)))
        r.controller.acknowledge(ID_A, AckKind.ENDED, r.ok())
        assertNull(r.notification(now))
    }

    @Test
    fun askingAgainForAScreenThatNeverStartsDoesNotHoldTheBannerBack() {
        val r = ring(visible = true)
        r.controller.showIncomingScreen(ID_A, r.ok())
        r.scheduler.advance(1_900)
        r.controller.showIncomingScreen(ID_A, r.ok())
        r.scheduler.advance(100)
        assertTrue(r.banner())
        r.controller.showIncomingScreen(ID_A, r.ok())
        assertTrue("until a screen is really in front", r.banner())
    }

    @Test
    fun askingBeforeTelecomAddedTheCallGivesTheScreenItsFullTime() {
        val r = LiveRig(context).also { rig = it }
        val host = Robolectric.buildActivity(Activity::class.java).create()
        r.tracker.register(host.get())
        host.start().resume()
        r.controller.reportIncoming(ID_A, emptyMap(), r.ok())
        r.controller.showIncomingScreen(ID_A, r.ok())
        r.telecom.events().onAdded(FakeControl())
        r.start()
        r.scheduler.advance(1_999)
        assertTrue(!r.banner())
        r.scheduler.advance(1)
        assertTrue(r.banner())
    }

    @Test
    fun theAnswerAndDeclineOfTheNewNotificationReachTheCall() {
        val r = ring(visible = true)
        r.scheduler.advance(500)
        val n = r.notification(r.nid())!!
        assertEquals("service", r.endTarget(r.nid()))
        for (a in n.actions) assertTrue(!shadowOf(a.actionIntent).isCanceled)
        assertTrue(!shadowOf(n.fullScreenIntent).isCanceled)
        assertTrue(!shadowOf(n.contentIntent).isCanceled)
    }

    @Test
    fun aRefusedForegroundForTheNewNotificationLeavesOnlyTheNewOne() {
        val r = ring(visible = true)
        val before = r.nid()
        shadowOf(r.service).setThrowInStartForeground(SecurityException("refused"))
        r.scheduler.advance(500)
        assertTrue(r.banner())
        assertNull("the one before is gone", r.notification(before))
        assertTrue(shadowOf(r.service).isForegroundStopped)
    }

    @Test
    fun aCallThatEndsWhileTheBannerWaitsLeavesNoNotification() {
        val r = ring(visible = true)
        r.controller.showIncomingScreen(ID_A, r.ok())
        r.scheduler.advance(100)
        r.controller.endCall(ID_A, EndCause.REMOTE_ENDED, r.ok())
        r.controller.acknowledge(ID_A, AckKind.ENDED, r.ok())
        r.scheduler.advance(10_000)
        assertNull(r.notification())
    }

    @Test
    fun aRotationPostsNoBanner() {
        val r = ring(visible = false)
        val s = screen()
        val channels = mutableListOf<String>()
        r.controller.observe { r.notification(r.nid())?.let { channels.add(it.channelId) } }
        s.recreate()
        assertTrue(!r.banner())
        assertTrue(channels.none { it == CallNotifications.CHANNEL_INCOMING })
        s.pause().stop()
        assertTrue("the new instance is the screen now", r.banner())
    }

    @Test
    fun theLastCallsScreenGoingAwayDoesNotBringABannerOverThisCallsScreen() {
        val r = ring(visible = false)
        val old = screen()
        r.controller.declineFromUi(ID_A)
        r.controller.acknowledge(ID_A, AckKind.ENDED, r.ok())
        r.ringing(ID_B)
        r.start()
        val n = r.controller.ringingCall!!.notificationId
        assertEquals("a closing screen does not count", CallNotifications.CHANNEL_INCOMING, r.notification(n)!!.channelId)
        screen()
        old.pause().stop().destroy()
        assertEquals(CallNotifications.CHANNEL_ONGOING, r.notification(n)!!.channelId)
    }

    @Test
    fun answeringOnTheScreenPostsNoBanner() {
        val r = ring(visible = false)
        val s = screen()
        s.get().findViewById<View>(R.id.nck_answer).performClick()
        assertEquals(context.getString(R.string.nck_ongoing), r.text(r.notification()))
        s.pause().stop().destroy()
        assertEquals(context.getString(R.string.nck_ongoing), r.text(r.notification(r.nid())))
        assertNull(r.controller.ringingCall)
    }

    @Test
    fun anAnswerTelecomRefusesLeavesACallTheUserCanStillSee() {
        val r = LiveRig(context).also { rig = it }
        val control = r.ringing()
        r.start()
        control.answerOk = false
        val s = screen()
        s.get().findViewById<View>(R.id.nck_answer).performClick()
        s.pause().stop().destroy()
        assertTrue(r.banner())
    }

    @Test
    fun theHostComingAndGoingKeepsTheKind() {
        val r = ring(visible = false)
        screen()
        val host = Robolectric.buildActivity(Activity::class.java).create()
        r.tracker.register(host.get())
        assertEquals("service", r.endTarget(r.nid()))
        assertTrue(!r.banner())
        host.destroy()
        assertEquals("activity", r.endTarget(r.nid()))
        assertTrue(!r.banner())
    }
}
