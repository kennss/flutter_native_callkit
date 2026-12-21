/**
 * @file        NotificationPathTest.kt
 * @description The notification's decline / hang up through the call service while a host is alive and through
 *              DeclineActivity without one (design §7.4), the notification rebuilt when the host comes or goes,
 *              several hosts, the full-screen Decline without a host, queued service starts after the end, the
 *              plain notification without a foreground service, and the hub purge by record or tombstone
 *              (§4.2). From the second dynamic review (2026-12-18), over the real AndroidPlatform and CallService.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-21 (the incoming screen's buttons are found by id — layout nck_incoming_call; a11: the
 *              screen shows the app icon and the label, both buttons are named for TalkBack, Answer answers; a12: on
 *              API 26 the screen shows over the lock with the window flags; a13: removing a plugin screen's task does
 *              not end the call, swiping the app away does — B-8)
 *
 * @functions
 *  - LiveRig: a CallController with fake Telecom over the real AndroidPlatform, CallService and notifications,
 *    installed as the process core so CallService and the Activities reach it
 *  - NotificationPathTest: the cases
 */

package com.calidalab.nativecallkit

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telecom.DisconnectCause
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The controller over the live Android platform pieces; Telecom, ringer, tones and audio are fakes. */
class LiveRig(val context: Context) {
    val telecom = FakeTelecom()
    val scheduler = ManualScheduler()
    val config = CallKitConfig(35, android.R.drawable.sym_call_incoming, null, 0, 0, 0)
    val tracker = HostTracker()
    val platform = AndroidPlatform(context, config) { tracker.alive }
    val controller = CallController(
        config = config,
        anonymousLabel = "Test Call",
        telecom = telecom,
        platform = platform,
        ringer = FakeRinger(),
        tones = FakeTones(),
        audio = FakeAudio(),
        proximity = FakeProximity(),
        scheduler = scheduler,
        scope = CoroutineScope(Dispatchers.Unconfined),
        clock = { scheduler.now },
        host = tracker,
    )
    val events = mutableListOf<Map<*, *>>()
    val nm: NotificationManager = context.getSystemService(NotificationManager::class.java)
    var service: CallService? = null
    private var startId = 0

    init {
        CallNotifications.channels(context)
        tracker.controller = controller
        (context as Application).registerActivityLifecycleCallbacks(tracker)
        controller.hub.attach(UUID.randomUUID()) { events.add(it as Map<*, *>) }
        install()
    }

    /** Makes this controller the process core without running CallKitCore's constructor. */
    private fun install() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val core = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, CallKitCore::class.java) as CallKitCore
        val fields = listOf(
            "app" to context, "config" to config, "scope" to CoroutineScope(Dispatchers.Unconfined),
            "tracker" to tracker, "controller" to controller,
        )
        for ((name, value) in fields) CallKitCore::class.java.getDeclaredField(name).apply { isAccessible = true }.set(core, value)
        CallKitCore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, core)
    }

    fun dispose() {
        (context as Application).unregisterActivityLifecycleCallbacks(tracker)
    }

    fun ok(): Reply = Reply { _, failure -> check(failure == null) { "failed: " + failure?.code } }

    fun ringing(id: String = ID_A): FakeControl {
        controller.reportIncoming(id, emptyMap(), ok())
        val control = FakeControl()
        telecom.events().onAdded(control)
        return control
    }

    /** Delivers one service start (as the system would), creating the service on the first. */
    fun start(intent: Intent = Intent(context, CallService::class.java)): CallService {
        val s = service ?: Robolectric.buildService(CallService::class.java).create().get().also { service = it }
        s.onStartCommand(intent, 0, ++startId)
        return s
    }

    fun notification(id: Int = 7100): Notification? = shadowOf(nm).getNotification(id)

    fun text(n: Notification?): String? = n?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    /** "service", "activity" or null: where the notification's decline / hang up goes. */
    fun endTarget(id: Int = 7100): String? {
        val n = notification(id) ?: return null
        for (a in n.actions ?: emptyArray()) {
            if (a.actionIntent.isService) return "service"
            if (shadowOf(a.actionIntent).savedIntent.component?.className == DeclineActivity::class.java.name) return "activity"
        }
        return null
    }

    fun kinds() = events.map { it["kind"] }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationPathTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var rig: LiveRig? = null

    private fun rig(): LiveRig = LiveRig(context).also { rig = it }

    @After
    fun tearDown() {
        CallService.stop()
        CallService::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        (CallService::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(null) as ArrayList<*>).clear()
        CallKitCore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        rig?.dispose()
    }

    private fun host() = Robolectric.buildActivity(Activity::class.java).create()

    /** getLaunchIntentForPackage resolves, as it does in an app. */
    private fun addLauncher() {
        val c = ComponentName(context.packageName, "com.calidalab.nativecallkit.TestLauncher")
        val pm = shadowOf(context.packageManager)
        pm.addActivityIfNotPresent(c)
        pm.addIntentFilterForActivity(c, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
    }

    // region A: decline / hang up through the call service

    @Test
    fun a01_serviceDeclineEndsTheRingingCallWithoutAnActivityAndKeepsTheServiceUntilTheAck() {
        val r = rig()
        r.tracker.register(host().get())
        val control = r.ringing()
        val svc = r.start()
        assertEquals("service", r.endTarget())
        val pi = r.notification()!!.actions.first { it.actionIntent.isService }.actionIntent
        shadowOf(context as Application).clearNextStartedActivities()
        r.start(shadowOf(pi).savedIntent)
        assertEquals(listOf(DisconnectCause.REJECTED), control.disconnects)
        assertEquals("declinedByUser", r.events.last()["cause"])
        assertFalse("the call's foreground service stopped itself", shadowOf(svc).isStoppedBySelf)
        assertEquals(context.getString(R.string.nck_ending), r.text(r.notification()))
        assertNull("no Activity on the service path", shadowOf(context as Application).nextStartedActivity)
        r.controller.acknowledge(ID_A, AckKind.ENDED, r.ok())
        assertTrue("stopped once the app handled the end", shadowOf(svc).isForegroundStopped)
    }

    @Test
    fun a02_hangUpThroughTheServiceIsTheUsersEndForAnsweredAndOutgoingCalls() {
        var r = rig()
        r.tracker.register(host().get())
        r.ringing()
        r.start()
        r.telecom.events().onAnswer()
        assertEquals("service", r.endTarget())
        r.start(shadowOf(CallNotifications.endIntent(context, 7100, ID_A, true)).savedIntent)
        assertEquals("endedByUser", r.events.last()["cause"])
        assertEquals(true, r.events.last()["answered"])
        tearDown()
        r = rig()
        r.tracker.register(host().get())
        r.controller.startOutgoing(ID_B, null, r.ok())
        r.telecom.events().onAdded(FakeControl())
        r.start()
        assertEquals("service", r.endTarget())
        r.start(shadowOf(CallNotifications.endIntent(context, 7100, ID_B, true)).savedIntent)
        assertEquals("endedByUser", r.events.last()["cause"])
    }

    @Test
    fun a03_aDoubleTapOrAStaleEndChangesNothingAndAServiceStartedOnlyForItStops() {
        val r = rig()
        r.tracker.register(host().get())
        r.ringing()
        val svc = r.start()
        val end = shadowOf(CallNotifications.endIntent(context, 7100, ID_A, true)).savedIntent
        r.start(end)
        r.start(end)
        assertEquals(1, r.kinds().count { it == "ended" })
        assertFalse(shadowOf(svc).isStoppedBySelf)
        // A stale end in a fresh process (no call): the service it started stops.
        tearDown()
        val fresh = rig()
        val s2 = fresh.start(end)
        assertTrue(shadowOf(s2).isStoppedBySelf)
        assertTrue(fresh.events.isEmpty())
    }

    @Test
    fun a04_theNotificationIsRebuiltWhenTheHostComesAndGoesWithoutAlertingAgain() {
        val r = rig()
        r.ringing()
        r.start()
        assertEquals("no host: the decline wakes the engine", "activity", r.endTarget())
        val h = host()
        r.tracker.register(h.get())
        assertEquals("service", r.endTarget())
        val n = r.notification()!!
        assertTrue("onlyAlertOnce on the rebuild", n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertNotNull(n.fullScreenIntent)
        assertEquals(context.getString(R.string.nck_incoming), r.text(n))
        h.destroy()
        assertEquals("activity", r.endTarget())
        // Answered: the hang up follows the host too, and the microphone type stays.
        r.telecom.events().onAnswer()
        val svc = r.service!!
        assertTrue(svc.currentMic)
        r.tracker.register(host().get())
        assertEquals("service", r.endTarget())
        assertEquals(context.getString(R.string.nck_ongoing), r.text(r.notification()))
        assertTrue("microphone type kept after the rebuild", svc.currentMic)
    }

    @Test
    fun a05_aHostChangeDuringTheTelecomAddPostsNothingAndTheAddUsesTheHostOfThatMoment() {
        val r = rig()
        r.controller.reportIncoming(ID_A, emptyMap(), r.ok())
        r.tracker.register(host().get())
        assertNull(CallService::class.java.getDeclaredField("instance").apply { isAccessible = true }.get(null))
        assertNull(r.notification())
        r.telecom.events().onAdded(FakeControl())
        r.start()
        assertEquals("service", r.endTarget())
    }

    @Test
    fun a06_cancelIntentsCancelsBothDeclinePathsAndTheEndIntentCarriesNoCallData() {
        val svcPi = CallNotifications.endIntent(context, 7100, ID_A, true)
        val actPi = CallNotifications.endIntent(context, 7100, ID_A, false)
        assertNotSame(svcPi, actPi)
        assertTrue(svcPi.isService)
        assertTrue(actPi.isActivity)
        assertTrue(svcPi.isImmutable)
        val i = shadowOf(svcPi).savedIntent
        assertNull(i.action)
        assertNull(i.data)
        assertNull(i.identifier)
        assertEquals(ID_A, i.getStringExtra(CallNotifications.EXTRA_ID))
        assertTrue(i.getBooleanExtra(CallNotifications.EXTRA_END, false))
        CallNotifications.cancelIntents(context, 7100)
        assertTrue("service decline cancelled", shadowOf(svcPi).isCanceled)
        assertTrue("activity decline cancelled", shadowOf(actPi).isCanceled)
        assertNull(
            PendingIntent.getService(
                context, 7100 * 4 + 2, Intent(context, CallService::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            ),
        )
    }

    @Test
    fun a07_aCallThatEndsBeforeTheServicesFirstStartIsNotShownRingingAgain() {
        // Pre-existing request queue: the remote end arrives between startForegroundService and onStartCommand.
        val r = rig()
        r.tracker.register(host().get())
        r.ringing()
        r.controller.endCall(ID_A, EndCause.REMOTE_ENDED, r.ok())
        assertEquals(context.getString(R.string.nck_ending), r.text(r.notification()))
        r.start()
        val n = r.notification()
        assertEquals("the ended call's notification after the service's first start",
            context.getString(R.string.nck_ending), r.text(n))
        assertNull("a full-screen intent for an ended call", n?.fullScreenIntent)
        assertNull("Answer / Decline buttons for an ended call", n?.actions?.firstOrNull())
    }

    @Test
    fun a08_aDeclineDeliveredBeforeTheServicesFirstStartDoesNotBringTheRingingBack() {
        val r = rig()
        r.tracker.register(host().get())
        r.ringing()
        // The user's END start reaches the service first; the first foreground start follows.
        r.start(shadowOf(CallNotifications.endIntent(context, 7100, ID_A, true)).savedIntent)
        assertEquals("declinedByUser", r.events.last()["cause"])
        r.start()
        assertEquals(context.getString(R.string.nck_ending), r.text(r.notification()))
    }

    @Test
    fun a09_theFullScreenDeclineWithoutAHostWakesTheEngineLikeTheDeclineActivity() {
        addLauncher()
        val r = rig()
        r.ringing()
        r.start()
        assertFalse(r.controller.host.alive)
        // Reference: the notification's Activity path opens the host (design §7.4 step 3).
        val viaActivity = Robolectric.buildActivity(
            DeclineActivity::class.java,
            CallNotifications.callIntent(context, DeclineActivity::class.java, ID_A),
        ).create()
        assertNotNull("DeclineActivity opens the host", shadowOf(viaActivity.get()).nextStartedActivity)
        tearDown()
        addLauncher()
        val r2 = rig()
        r2.ringing()
        r2.start()
        val screen = Robolectric.buildActivity(IncomingCallActivity::class.java).create().get()
        screen.findViewById<View>(R.id.nck_decline).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("declinedByUser", r2.events.last()["cause"])
        assertNotNull(
            "the full-screen Decline with no main engine opens no host: the sealed call_end is never sent",
            shadowOf(screen).nextStartedActivity,
        )
    }

    @Test
    fun a11_theIncomingScreenShowsTheAppIconAndTheLabelAndItsAnswerAnswers() {
        val r = rig()
        r.ringing()
        r.start()
        val screen = Robolectric.buildActivity(IncomingCallActivity::class.java).create().get()
        assertEquals(
            context.getString(R.string.nck_anonymous_label),
            screen.findViewById<TextView>(R.id.nck_label).text.toString(),
        )
        assertNotNull("the app's own icon", screen.findViewById<ImageView>(R.id.nck_app_icon).drawable)
        assertEquals(context.getString(R.string.nck_answer), screen.findViewById<View>(R.id.nck_answer).contentDescription)
        assertEquals(context.getString(R.string.nck_decline), screen.findViewById<View>(R.id.nck_decline).contentDescription)
        screen.findViewById<View>(R.id.nck_answer).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Answer answers the ringing call", r.events.any { it["kind"] == "answered" })
    }

    @Test
    @Config(sdk = [26])
    fun a12_onAndroid8TheScreensShowOverTheLockWithTheWindowFlags() {
        // API 26 has no Activity.setShowWhenLocked / setTurnScreenOn: calling them threw NoSuchMethodError.
        val r = rig()
        r.ringing()
        r.start()
        val screen = Robolectric.buildActivity(IncomingCallActivity::class.java).create().get()
        val flags = screen.window.attributes.flags
        @Suppress("DEPRECATION")
        assertTrue(flags and android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED != 0)
        @Suppress("DEPRECATION")
        assertTrue(flags and android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON != 0)
    }


    @Test
    fun a13_removingAPluginScreensTaskDoesNotEndTheCallButSwipingTheAppDoes() {
        // B-8: answered from a Bluetooth headset while locked, the incoming screen
        // finished before the host opened; Android removed its task and called the
        // service's onTaskRemoved, which ended the call as the user's.
        val r = rig()
        r.ringing()
        val s = r.start()
        r.telecom.events().onAnswer()
        for (screen in listOf(IncomingCallActivity::class.java, AnswerActivity::class.java, DeclineActivity::class.java)) {
            s.onTaskRemoved(Intent(context, screen))
        }
        assertFalse(r.kinds().contains("ended"))
        val app = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).setComponent(ComponentName(context.packageName, "com.example.MainActivity"))
        s.onTaskRemoved(app)
        assertEquals("endedByUser", r.events.last()["cause"])
    }

    @Test
    fun a10_aSecondHostGoingAwayLeavesTheFirstHostsEngineWithTheServicePath() {
        val r = rig()
        val a1 = host()
        val a2 = host()
        r.tracker.register(a1.get())
        r.tracker.register(a2.get())
        a2.destroy()
        assertTrue("host 1 and its engine are still there", r.tracker.alive)
    }

    @Test
    fun a12_aServiceDeclineWithNoHostLeftDoesNotEndTheCallButRebuildsTheNotification() {
        val r = rig()
        val h = host()
        r.tracker.register(h.get())
        val control = r.ringing()
        r.start()
        val stale = shadowOf(CallNotifications.endIntent(context, 7100, ID_A, true)).savedIntent
        h.destroy()
        r.start(stale)
        assertTrue("nobody would tell the caller: the call keeps ringing", control.disconnects.isEmpty())
        assertTrue(r.kinds().none { it == "ended" })
        assertEquals("activity", r.endTarget())
    }

    @Test
    fun a13_theServiceDeclineIsCancelledWhenTheHostGoes() {
        val r = rig()
        val h = host()
        r.tracker.register(h.get())
        r.ringing()
        r.start()
        val svcPi = r.notification()!!.actions.first { it.actionIntent.isService }.actionIntent
        h.destroy()
        assertTrue(shadowOf(svcPi).isCanceled)
    }

    @Test
    fun a14_aFinishingHostCountsAsGone() {
        val r = rig()
        val h = host()
        r.tracker.register(h.get())
        r.ringing()
        r.start()
        h.start().resume()
        h.get().finish()
        h.pause()
        assertFalse("its engine is being torn down", r.tracker.alive)
        assertEquals("activity", r.endTarget())
    }

    @Test
    fun a15_withoutAForegroundServiceTheOngoingNotificationIsNotACallStyle() {
        val r = rig()
        r.ringing()
        r.start()
        r.telecom.events().onAnswer()
        val rec = r.controller.store.liveRecord!!
        val request = ForegroundRequest(rec.notificationId, r.notification()!!, true) {
            CallNotifications.build(context, r.config, ID_A, rec.notificationId, NotificationKind.ONGOING, false, callStyle = false)
        }
        r.nm.cancelAll()
        CallService.postWithoutService(r.nm, request)
        val n = r.notification()!!
        assertTrue("Android refuses an ongoing CallStyle without a foreground service",
            n.extras.getString(Notification.EXTRA_TEMPLATE)?.contains("CallStyle") != true)
        assertEquals(context.getString(R.string.nck_hang_up), n.actions.single().title.toString())
        assertEquals(context.getString(R.string.nck_ongoing), r.text(n))
    }

    @Test
    fun a11_withTheSecondHostGoneTheVisibleFirstHostCannotAnswerFromTheApp() {
        val r = rig()
        val a1 = host()
        r.tracker.register(a1.get())
        a1.start().resume()
        val a2 = host()
        r.tracker.register(a2.get())
        a1.pause().stop()
        a2.start().resume()
        a2.pause().stop().destroy()
        a1.restart().resume()
        r.ringing()
        r.start()
        var code: String? = "no reply"
        r.controller.answer(ID_A, Reply { _, failure -> code = failure?.code })
        assertNull("host 1 is resumed and may answer", code)
    }

    // endregion

    // region B: the hub keeps a call's events while it has a record or a tombstone

    @Test
    fun b01_anEndAckedBeforeTheAnswerAckStillReplaysTheCall() {
        val rig = Rig()
        rig.ringing()
        rig.telecom.events().onAnswer()
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        val late = mutableListOf<Map<*, *>>()
        rig.controller.hub.attach(UUID.randomUUID()) { late.add(it as Map<*, *>) }
        assertEquals(listOf("shown", "answered", "ended"), late.map { it["kind"] })
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ANSWERED, it) }
        val later = mutableListOf<Any?>()
        rig.controller.hub.attach(UUID.randomUUID()) { later.add(it) }
        assertTrue(later.isEmpty())
    }

    @Test
    fun b02_theAckOfOneCallKeepsTheNextCallsEvents() {
        val rig = Rig()
        rig.ringing(ID_A)
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.ringing(ID_B)
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        val late = mutableListOf<Map<*, *>>()
        rig.controller.hub.attach(UUID.randomUUID()) { late.add(it as Map<*, *>) }
        assertEquals(listOf("shown" to ID_B), late.map { it["kind"] to it["id"] })
    }

    @Test
    fun b03_droppedEventsCountOnlyForCallsStillKnown() {
        val rig = Rig()
        rig.ringing(ID_A)
        repeat(EventHub.CAPACITY + 4) { rig.call { rig.controller.setMuted(ID_A, false, it) } }
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        val mid = mutableListOf<Map<*, *>>()
        rig.controller.hub.attach(UUID.randomUUID()) { mid.add(it as Map<*, *>) }
        assertEquals("eventsDropped", mid.first()["kind"])
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        val late = mutableListOf<Any?>()
        rig.controller.hub.attach(UUID.randomUUID()) { late.add(it) }
        assertTrue("nothing (not even eventsDropped) for a handled call", late.isEmpty())
        assertEquals(0, rig.controller.hub.queuedCount)
    }

    @Test
    fun b04_anAttachedListenerKeepsReceivingAfterPurges() {
        val rig = Rig()
        rig.ringing(ID_A)
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.call { rig.controller.acknowledge(ID_A, AckKind.ENDED, it) }
        rig.ringing(ID_B)
        rig.call { rig.controller.endCall(ID_B, EndCause.REMOTE_ENDED, it) }
        assertEquals(listOf("shown", "ended", "shown", "ended"), rig.kinds())
        val seqs = rig.events.filter { it["id"] == ID_B }.map { it["seq"] as Int }
        assertEquals(seqs.sorted().distinct(), seqs)
    }

    @Test
    fun b06_anUnacknowledgedCallReplaysUntilItsTombstoneExpiresThenNothing() {
        val rig = Rig()
        rig.ringing(ID_A)
        rig.call { rig.controller.endCall(ID_A, EndCause.REMOTE_ENDED, it) }
        rig.scheduler.advance(CallStore.ENDED_LIFETIME_MS - 1)
        val mid = mutableListOf<Map<*, *>>()
        rig.controller.hub.attach(UUID.randomUUID()) { mid.add(it as Map<*, *>) }
        assertEquals(listOf("shown", "ended"), mid.map { it["kind"] })
        rig.scheduler.advance(201) // the expiry timer runs at ENDED_LIFETIME_MS + 100
        val late = mutableListOf<Any?>()
        rig.controller.hub.attach(UUID.randomUUID()) { late.add(it) }
        assertTrue(late.isEmpty())
    }

    @Test
    fun b05_aCallTelecomRefusedLeavesNoEventsBehindAfterTheNextPurge() {
        val rig = Rig()
        rig.call { rig.controller.reportIncoming(ID_A, emptyMap(), it) }
        // The app mutes before Telecom answered the add (the record exists).
        rig.call { rig.controller.setMuted(ID_A, true, it) }
        rig.telecom.events().onAddFailed()
        rig.ringing(ID_B)
        rig.call { rig.controller.endCall(ID_B, EndCause.REMOTE_ENDED, it) }
        rig.call { rig.controller.acknowledge(ID_B, AckKind.ENDED, it) }
        val late = mutableListOf<Map<*, *>>()
        rig.controller.hub.attach(UUID.randomUUID()) { late.add(it as Map<*, *>) }
        assertTrue(late.isEmpty())
    }

    // endregion
}
