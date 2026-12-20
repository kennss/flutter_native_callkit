/**
 * @file        Proximity.kt
 * @description The proximity screen-off of a call under way on the earpiece (design
 *              2026-12-21-call-proximity-design.md §3): Android turns the screen off while something is near the
 *              sensor, so an ear does not press the call screen. The controller decides when (one rule, one place);
 *              this file only holds or lets go of the wake lock.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-21
 * @lastUpdated 2026-12-21
 *
 * @functions
 *  - ProximityPort.hold() / release(screenOnNow): what the controller asks for (a fake in tests)
 *  - AndroidProximity: PROXIMITY_SCREEN_OFF_WAKE_LOCK, a no-op on a device without the sensor level
 *  - wantsProximity(record): the rule — a live call on the earpiece that is not ringing in
 */

package com.calidalab.nativecallkit

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager

interface ProximityPort {
    fun hold()

    /**
     * [screenOnNow]: the route left the earpiece — the screen comes on at once. Otherwise (the call ended) it
     * comes on when the phone leaves the ear (RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY), as in AOSP's in-call UI.
     */
    fun release(screenOnNow: Boolean)
}

/** The rule of design §3.1: not while ringing in (the screen is looked at to answer), only on the earpiece. */
internal fun wantsProximity(r: CallRecord?): Boolean =
    r != null &&
        !(r.direction == CallDirection.INCOMING && r.phase == CallPhase.RINGING) &&
        r.route == AudioRoute.RECEIVER

class AndroidProximity(context: Context) : ProximityPort {
    private val power = context.getSystemService(PowerManager::class.java)

    /** Null on a device without the proximity level: nothing to hold. Tag names no call (I-6). */
    private val lock: PowerManager.WakeLock? =
        if (power?.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) == true) {
            power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "NativeCallKit:proximity")
                .apply { setReferenceCounted(false) }
        } else {
            null
        }

    // No timeout: a call can last hours and a timeout would turn the screen back on at the ear mid-call.
    // The controller releases it on every end path (one rule, design §3.2); process death releases it too.
    @SuppressLint("WakelockTimeout")
    override fun hold() {
        val l = lock ?: return
        if (!l.isHeld) l.acquire()
    }

    override fun release(screenOnNow: Boolean) {
        val l = lock ?: return
        if (!l.isHeld) return
        l.release(if (screenOnNow) 0 else PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
    }
}
