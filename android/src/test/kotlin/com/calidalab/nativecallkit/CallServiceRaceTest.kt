/**
 * @file        CallServiceRaceTest.kt
 * @description Review cases (dynamic review 2026-12-18): CallService start and stop races.
 *
 * @functions
 *  - CallServiceRaceTest: the cases
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 */
package com.calidalab.nativecallkit

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallServiceRaceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val config = CallKitConfig(35, android.R.drawable.sym_call_incoming, null, 0, 0, 0)

    @After
    fun tearDown() {
        CallService.stop()
    }

    private fun n(kind: NotificationKind, id: Int = 7100) = CallNotifications.build(context, config, ID_A, id, kind, true)

    @Test
    fun twoRequestsBeforeTheServiceIsCreatedDoNotStopIt() {
        CallNotifications.channels(context)
        val app = shadowOf(context as Application)
        app.clearStartedServices()
        val mic = mutableListOf<Boolean>()
        // e.g. AnswerActivity: microphone request, then markAnswered's ONGOING request, before onCreate.
        CallService.request(context, ForegroundRequest(7100, n(NotificationKind.RINGING), true)) { mic.add(it) }
        CallService.request(context, ForegroundRequest(7100, n(NotificationKind.ONGOING), true)) { mic.add(it) }
        var starts = 0
        while (app.nextStartedService != null) starts++
        assertEquals("one start while the service starts", 1, starts)
        val ctl = Robolectric.buildService(CallService::class.java).create()
        ctl.startCommand(0, 1)
        // A stray second onStartCommand with nothing pending leaves the call's service alone.
        ctl.startCommand(0, 2)
        val s = shadowOf(ctl.get())
        assertFalse("the call's service stopped itself", s.isStoppedBySelf)
        assertEquals(7100, s.lastForegroundNotificationId)
        assertEquals("both requests applied", 2, mic.size)
    }

    @Test
    fun aNewCallsRequestWhileTheServiceIsStoppingKeepsAService() {
        CallNotifications.channels(context)
        val app = shadowOf(context as Application)
        CallService.request(context, ForegroundRequest(7100, n(NotificationKind.ONGOING), true)) { }
        val ctl = Robolectric.buildService(CallService::class.java).create()
        ctl.startCommand(0, 1)
        // Call A acknowledged: stop. onDestroy comes later (AMS round trip).
        CallService.stop()
        app.clearStartedServices()
        var micB: Boolean? = null
        CallService.request(context, ForegroundRequest(7101, n(NotificationKind.ONGOING, 7101), true)) { micB = it }
        assertNull("not applied to the service that is stopping", micB)
        ctl.destroy()
        assertNotNull("a foreground service is started for call B", app.nextStartedService)
        val next = Robolectric.buildService(CallService::class.java).create()
        next.startCommand(0, 1)
        assertEquals(true, micB)
        assertEquals(7101, shadowOf(next.get()).lastForegroundNotificationId)
    }
}
