/**
 * @file        HostLock.kt
 * @description NativeCallKit.attachHost (1.1.0): the host Activity's window shows over the keyguard exactly while the
 *              accept grant is not NONE (design §7.3), until the Activity is destroyed. Before, every host wrote this
 *              itself — a listener, an API-level split (setShowWhenLocked is API 27; API 26 needs the window flag)
 *              and the removal in onDestroy; the README and example versions missed the split and crashed on 8.0.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-21
 * @lastUpdated 2026-12-21
 *
 * @functions
 *  - HostLocks.attach(activity): follow the grant now and on every change (idempotent per Activity)
 *  - HostLocks.onActivityDestroyed(activity): drop that Activity's listener (and any whose Activity is gone)
 *  - applyShowWhenLocked(activity, allowed): setShowWhenLocked on API 27+, FLAG_SHOW_WHEN_LOCKED on API 26
 */

package com.calidalab.nativecallkit

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import java.lang.ref.WeakReference

/** The Activities attached with attachHost and the grant listener each holds. Main thread only. */
internal class HostLocks(private val grant: AcceptGrant) : Application.ActivityLifecycleCallbacks {
    /** Weak: a listener never keeps its Activity alive, even if onActivityDestroyed were missed. */
    private val bound = ArrayList<Pair<WeakReference<Activity>, AcceptGrant.Listener>>()

    /** The number of attached Activities still held; for tests. */
    internal val size: Int get() = bound.size

    fun attach(activity: Activity) {
        if (bound.none { it.first.get() === activity }) {
            val ref = WeakReference(activity)
            val listener = AcceptGrant.Listener { state ->
                ref.get()?.let { applyShowWhenLocked(it, state != AcceptGrant.State.NONE) }
            }
            bound.add(ref to listener)
            grant.addListener(listener)
        }
        applyShowWhenLocked(activity, grant.showWhenLocked)
    }

    override fun onActivityDestroyed(activity: Activity) {
        val i = bound.iterator()
        while (i.hasNext()) {
            val (ref, listener) = i.next()
            val a = ref.get()
            if (a == null || a === activity) {
                grant.removeListener(listener)
                i.remove()
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

/** Shows [activity] over the keyguard or stops it; Activity.setShowWhenLocked does not exist on API 26. */
internal fun applyShowWhenLocked(activity: Activity, allowed: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        activity.setShowWhenLocked(allowed)
    } else {
        @Suppress("DEPRECATION")
        val flag = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        if (allowed) activity.window.addFlags(flag) else activity.window.clearFlags(flag)
    }
}
