/**
 * @file        AcceptGrant.kt
 * @description The lock-screen grant (design §7.3): none → acceptPending → callUnderWay → none. The host
 *              activity shows over the keyguard only while the grant is not none. Memory only; an intent
 *              extra is never a reason to show over the keyguard.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - AcceptGrant.state / callId: the current grant
 *  - AcceptGrant.acceptPending(id, nowMs) / callUnderWay(id) / clear(): transitions (main thread)
 *  - AcceptGrant.expire(nowMs): an acceptPending older than 60 s without a call under way returns to none
 *  - AcceptGrant.addListener / removeListener: the host re-applies setShowWhenLocked on each change
 */

package com.calidalab.nativecallkit

class AcceptGrant internal constructor() {
    enum class State { NONE, ACCEPT_PENDING, CALL_UNDER_WAY }

    companion object {
        const val PENDING_LIFETIME_MS = 60_000L
    }

    fun interface Listener {
        fun onGrantChanged(state: State)
    }

    var state: State = State.NONE
        private set

    /** The call the grant is for; null when none. Not for logs (I-6). */
    internal var callId: String? = null
        private set

    private var pendingSinceMs = 0L
    private val listeners = LinkedHashSet<Listener>()

    val showWhenLocked: Boolean get() = state != State.NONE

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    internal fun acceptPending(id: String, nowMs: Long) {
        if (state == State.CALL_UNDER_WAY && callId == id) return
        callId = id
        pendingSinceMs = nowMs
        set(State.ACCEPT_PENDING)
    }

    internal fun callUnderWay(id: String) {
        callId = id
        set(State.CALL_UNDER_WAY)
    }

    /** The call [id] ended: every end path returns the grant to none. */
    internal fun callEnded(id: String) {
        if (callId == id) clear()
    }

    internal fun clear() {
        callId = null
        set(State.NONE)
    }

    internal fun expire(nowMs: Long) {
        if (state == State.ACCEPT_PENDING && nowMs - pendingSinceMs >= PENDING_LIFETIME_MS) clear()
    }

    private fun set(next: State) {
        if (state == next) return
        state = next
        listeners.toList().forEach { it.onGrantChanged(next) }
    }
}
