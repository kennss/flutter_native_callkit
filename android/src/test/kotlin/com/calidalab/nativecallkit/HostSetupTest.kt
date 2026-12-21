/**
 * @file        HostSetupTest.kt
 * @description Robolectric tests of the 1.1.0 host setup: attachHost keeps the host window's show-over-the-lock-screen in
 *              step with the accept grant (setShowWhenLocked on API 27+, the window flag on API 26 — the README host of
 *              1.0.0 crashed there) and drops the listener when the Activity is destroyed; ACCENT_COLOR takes a color
 *              resource or a color value.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-21
 * @lastUpdated 2026-12-21
 *
 * @functions
 *  - HostSetupTest: the cases
 */

package com.calidalab.nativecallkit

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HostSetupTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun lockedShown(a: Activity) = shadowOf(a).showWhenLocked

    @Test
    fun theHostWindowFollowsTheGrantUntilTheActivityIsDestroyed() {
        val grant = AcceptGrant()
        val locks = HostLocks(grant)
        (context as Application).registerActivityLifecycleCallbacks(locks)
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        val a = controller.get()
        locks.attach(a)
        assertFalse("no grant: not over the keyguard", lockedShown(a))
        grant.acceptPending(ID_A, 0)
        assertTrue(lockedShown(a))
        grant.callUnderWay(ID_A)
        assertTrue(lockedShown(a))
        grant.callEnded(ID_A)
        assertFalse(lockedShown(a))
        locks.attach(a)
        assertEquals("attaching twice keeps one listener", 1, locks.size)
        controller.destroy()
        assertEquals("destroyed: the listener is gone", 0, locks.size)
        grant.acceptPending(ID_A, 0)
        assertFalse("a destroyed host is not touched", lockedShown(a))
    }

    @Test
    fun aHostAttachedWhileAGrantIsUnderWayShowsAtOnce() {
        val grant = AcceptGrant()
        grant.acceptPending(ID_A, 0)
        val a = Robolectric.buildActivity(Activity::class.java).create().get()
        HostLocks(grant).attach(a)
        assertTrue("a cold start through Answer opens over the keyguard", lockedShown(a))
    }

    @Test
    @Config(sdk = [26])
    @Suppress("DEPRECATION") // FLAG_SHOW_WHEN_LOCKED is what API 26 has
    fun onApi26TheWindowFlagIsUsedInsteadOfSetShowWhenLocked() {
        val grant = AcceptGrant()
        val a = Robolectric.buildActivity(Activity::class.java).create().get()
        HostLocks(grant).attach(a)
        val flag = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        assertEquals(0, a.window.attributes.flags and flag)
        grant.acceptPending(ID_A, 0)
        assertEquals(flag, a.window.attributes.flags and flag)
        grant.clear()
        assertEquals(0, a.window.attributes.flags and flag)
    }

    @Test
    fun theAccentColorIsAColorResourceOrAColorValue() {
        assertNull("absent", CallKitConfig.accentColor(context, 0))
        assertEquals(
            "android:resource=\"@color/…\"",
            context.getColor(android.R.color.holo_red_dark),
            CallKitConfig.accentColor(context, android.R.color.holo_red_dark),
        )
        assertEquals("android:value=\"#RRGGBB\"", Color.RED, CallKitConfig.accentColor(context, Color.RED))
        assertEquals(0xFF336699.toInt(), CallKitConfig.accentColor(context, 0xFF336699.toInt()))
        assertNull("a drawable is not a color", CallKitConfig.accentColor(context, android.R.drawable.sym_call_incoming))
    }
}
