/**
 * @file        TelecomPort.kt
 * @description Jetpack core-telecom behind an interface so JVM tests can replace it (design §7.1). The
 *              live implementation registers once per process on the ConnectionService path (maximum
 *              backwardsCompatSdkLevel, D-13), adds each call with callCapabilities 0 and isLogExcluded,
 *              and collects the endpoint, endpoint-list and mute flows once per call (P5-03).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - TelecomPort.register() / addCall(spec, events): the process CallsManager
 *  - TelecomEvents: what Telecom reports for one call (added, answer, disconnect, endpoint, mute, finished)
 *  - TelecomControl: answer / setActive / disconnect / requestRoute for one added call
 *  - CoreTelecom: the live CallsManager implementation
 *  - CoreTelecom.attributes(spec): the CallAttributesCompat of a call (unit-tested: capabilities 0, no address)
 *  - routeOf(type): CallEndpointCompat type → AudioRoute
 */

package com.calidalab.nativecallkit

import android.content.Context
import android.net.Uri
import android.telecom.DisconnectCause
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

data class CallSpec(val id: String, val incoming: Boolean, val displayName: String) {
    /** No id or name (I-6). */
    override fun toString() = if (incoming) "CallSpec(incoming)" else "CallSpec(outgoing)"
}

/** Calls arrive on the main thread and must return quickly (Telecom's 5 s limit). */
interface TelecomEvents {
    fun onAdded(control: TelecomControl)
    fun onAddFailed()
    /** Telecom asked to answer (Bluetooth, watch, car). */
    fun onAnswer()
    /** Telecom ended the call; the legacy path always says LOCAL (design §4.3). */
    fun onDisconnect(code: Int)
    fun onRoute(route: AudioRoute)
    fun onMuted(muted: Boolean)
    /** addCall returned: Telecom no longer has the call. */
    fun onFinished()
}

enum class RouteResult { DONE, NO_ENDPOINT, REFUSED }

interface TelecomControl {
    suspend fun answer(): Boolean
    suspend fun setActive(): Boolean
    suspend fun disconnect(code: Int): Boolean
    /** The available routes, as Telecom last listed them. */
    val routes: List<AudioRoute>
    suspend fun requestRoute(route: AudioRoute): RouteResult
}

interface TelecomPort {
    fun register(): Boolean
    fun addCall(spec: CallSpec, events: TelecomEvents)
}

fun routeOf(type: Int): AudioRoute = when (type) {
    CallEndpointCompat.TYPE_EARPIECE -> AudioRoute.RECEIVER
    CallEndpointCompat.TYPE_SPEAKER -> AudioRoute.SPEAKER
    CallEndpointCompat.TYPE_BLUETOOTH -> AudioRoute.BLUETOOTH
    CallEndpointCompat.TYPE_WIRED_HEADSET -> AudioRoute.WIRED
    else -> AudioRoute.OTHER
}

class CoreTelecom(private val context: Context, private val scope: CoroutineScope) : TelecomPort {
    private var manager: CallsManager? = null

    companion object {
        /**
         * Anonymous, no address, audio only, no capabilities — the default is
         * SUPPORTS_SET_INACTIVE (P5-06) — and excluded from the call log (I-4).
         */
        fun attributes(spec: CallSpec): CallAttributesCompat = CallAttributesCompat(
            spec.displayName,
            Uri.EMPTY,
            if (spec.incoming) CallAttributesCompat.DIRECTION_INCOMING else CallAttributesCompat.DIRECTION_OUTGOING,
            CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
            0,
            null,
            true,
        )
    }

    override fun register(): Boolean = try {
        val m = manager ?: CallsManager(context).also { manager = it }
        // core-telecom clamps the level to [33, SDK]; at the maximum every
        // version runs the ConnectionService path (D-13).
        m.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE, Int.MAX_VALUE)
        true
    } catch (e: Exception) {
        Diag.error("telecom registration failed: ${e.javaClass.simpleName}")
        false
    }

    override fun addCall(spec: CallSpec, events: TelecomEvents) {
        val m = manager
        if (m == null) {
            events.onAddFailed()
            return
        }
        // One coroutine per call, never cancelled: a call ends with disconnect (A-10).
        scope.launch {
            var added = false
            try {
                m.addCall(
                    attributes(spec),
                    { _ -> events.onAnswer() },
                    { cause -> events.onDisconnect(cause.code) },
                    { },
                    { },
                ) {
                    added = true
                    val control = LiveControl(this)
                    launch { currentCallEndpoint.collect { events.onRoute(routeOf(it.type)) } }
                    launch { availableEndpoints.collect { control.endpoints = it } }
                    launch { isMuted.collect { events.onMuted(it) } }
                    events.onAdded(control)
                }
                events.onFinished()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.error("addCall failed: ${e.javaClass.simpleName}")
                if (added) events.onFinished() else events.onAddFailed()
            }
        }
    }

    private class LiveControl(private val scope: CallControlScope) : TelecomControl {
        @Volatile
        var endpoints: List<CallEndpointCompat> = emptyList()

        override val routes: List<AudioRoute> get() = endpoints.map { routeOf(it.type) }

        override suspend fun answer(): Boolean =
            guarded("answer", false) { scope.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) is CallControlResult.Success }

        override suspend fun setActive(): Boolean =
            guarded("setActive", false) { scope.setActive() is CallControlResult.Success }

        override suspend fun disconnect(code: Int): Boolean =
            guarded("disconnect", false) { scope.disconnect(DisconnectCause(code)) is CallControlResult.Success }

        override suspend fun requestRoute(route: AudioRoute): RouteResult {
            val target = endpoints.firstOrNull { routeOf(it.type) == route } ?: return RouteResult.NO_ENDPOINT
            return guarded("endpoint", RouteResult.REFUSED) {
                if (scope.requestEndpointChange(target) is CallControlResult.Success) RouteResult.DONE else RouteResult.REFUSED
            }
        }

        /** A Telecom call that throws is a refusal, never a lost reply or a crash. */
        private suspend fun <T> guarded(what: String, refused: T, block: suspend () -> T): T = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Diag.error("$what failed: ${e.javaClass.simpleName}")
            refused
        }
    }
}
