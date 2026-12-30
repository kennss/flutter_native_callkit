/**
 * @file        CallService.kt
 * @description The call's foreground service (design §7.1): type phoneCall while ringing, phoneCall|microphone
 *              once the call is answered (incoming) or started (outgoing). startForeground is called again only
 *              to add the microphone type or to move to another call's notification; every call falls back to
 *              phoneCall alone when Android refuses the microphone (P5-04). Content changes go through
 *              NotificationManager.notify with the same id.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-30 (a refused move to another notification removes the one before — design §7.2).
 *              Earlier 2026-12-21 (onTaskRemoved ignores the tasks of the plugin's own screens: answering from a Bluetooth
 *              headset while locked removed the incoming screen's task and ended the call — B-8)
 *
 * @functions
 *  - CallService.request(context, request, onMic): apply now if running, else start the service
 *  - CallService.stop(): remove the notification and stop; the next request starts the service again
 *  - CallService.replacePending / dropPending: a call that ended before the first start is not shown ringing
 *  - CallService.postWithoutService(nm, request): the notification with no foreground service (no CallStyle)
 *  - CallService.onStartCommand: applies every request made while it started (one start per service start);
 *    a start from the notification's decline / hang up ends that call (design §7.4)
 *  - CallService.onTaskRemoved(rootIntent): a call under way ends as the user's (design §4.3), unless the task
 *    removed is one of the plugin's own screens (isPluginScreen)
 *  - isPluginScreen(rootIntent): whether a task's root is IncomingCallActivity, AnswerActivity or DeclineActivity
 */

package com.calidalab.nativecallkit

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat

/**
 * One foreground request. withoutService builds the notification posted when no
 * foreground service is possible: Android rejects a CallStyle notification that
 * has neither a foreground service nor a full-screen intent (IllegalArgumentException
 * from NotificationManagerService.checkDisqualifyingFeatures).
 */
class ForegroundRequest(
    val notificationId: Int,
    val notification: Notification,
    val mic: Boolean,
    val withoutService: () -> Notification = { notification },
)

class CallService : Service() {
    companion object {
        /** The service in the foreground now; null while starting or after stop(). */
        private var instance: CallService? = null
        /** Requests made while the service starts, applied in order by its onStartCommand. */
        private val pending = ArrayList<Pair<ForegroundRequest, (Boolean) -> Unit>>()

        fun request(context: Context, request: ForegroundRequest, onMic: (Boolean) -> Unit) {
            val running = instance
            if (running != null) {
                onMic(running.apply(request))
                return
            }
            val starting = pending.isNotEmpty()
            pending.add(request to onMic)
            // One start per service start: a second startForegroundService would
            // bring a second onStartCommand.
            if (starting) return
            try {
                context.startForegroundService(Intent(context, CallService::class.java))
            } catch (e: Exception) {
                // No foreground service possible: post the notifications plainly.
                Diag.error("call service not started: ${e.javaClass.simpleName}")
                val nm = context.getSystemService(NotificationManager::class.java)
                val failed = pending.toList()
                pending.clear()
                for ((r, mic) in failed) {
                    postWithoutService(nm, r)
                    mic(false)
                }
            }
        }

        /** Posts a request's notification with no foreground service behind it (never a CallStyle without one). */
        internal fun postWithoutService(nm: NotificationManager, request: ForegroundRequest) {
            try {
                nm.notify(request.notificationId, request.withoutService())
            } catch (e: RuntimeException) {
                Diag.error("notification not posted: ${e.javaClass.simpleName}")
            }
        }

        /**
         * The call ended before the service's first start: its queued request
         * becomes the ending notification, so the start does not bring the ringing
         * one back. Returns whether a request was queued.
         */
        fun replacePending(notificationId: Int, notification: Notification): Boolean {
            val i = pending.indexOfFirst { it.first.notificationId == notificationId }
            if (i < 0) return false
            pending.removeAll { it.first.notificationId == notificationId }
            pending.add(i, ForegroundRequest(notificationId, notification, false) to { _: Boolean -> })
            return true
        }

        /** The call's notification is gone: nothing of it is applied later. */
        fun dropPending(notificationId: Int) {
            pending.removeAll { it.first.notificationId == notificationId }
        }

        fun stop() {
            pending.clear()
            instance?.let {
                // Forgotten at once: a request from here on starts the service
                // again instead of going to the one that is stopping.
                instance = null
                it.currentId = 0
                it.currentMic = false
                ServiceCompat.stopForeground(it, ServiceCompat.STOP_FOREGROUND_REMOVE)
                it.stopSelf()
            }
        }

        /** Microphone first, else phoneCall alone (P5-04). */
        fun types(mic: Boolean): IntArray {
            val phone = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            return if (mic && Build.VERSION.SDK_INT >= 30) intArrayOf(phone or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, phone) else intArrayOf(phone)
        }
    }

    internal var currentId = 0
    internal var currentMic = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(CallNotifications.EXTRA_END, false) == true) {
            // Decline / hang up from the notification (design §7.4): the record decides.
            val controller = CallKitCore.get(this).controller
            intent.getStringExtra(CallNotifications.EXTRA_ID)?.let { id ->
                if (controller.host.alive) {
                    controller.declineFromUi(id)
                } else {
                    // The engine went away after the shade drew this button: ending
                    // here would leave nobody to tell the caller. The notification is
                    // built again with the Activity path, which wakes the engine.
                    Diag.error("decline without the main engine: notification rebuilt")
                    controller.onHostChanged()
                }
            }
            // Started only for this (not in the foreground): nothing to keep.
            if (instance !== this && pending.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        val requests = pending.toList()
        pending.clear()
        if (requests.isEmpty()) {
            if (instance === this) return START_NOT_STICKY
            // Started with nothing to show (stop() came first): startForegroundService
            // still needs a startForeground before the stop.
            // The plugin's own placeholder id: never one of the app's notifications (design §7.1).
            val placeholder = CallKitCore.get(this).config.notificationIdBase + CallNotifications.CALL_IDS
            val n = CallNotifications.build(this, CallKitCore.get(this).config, "", placeholder, NotificationKind.ENDING, false)
            runCatching { ServiceCompat.startForeground(this, placeholder, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL) }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        instance = this
        for ((request, onMic) in requests) onMic(apply(request))
        if (currentId == 0) {
            // No startForeground succeeded: stop before Android's deadline. Safe:
            // a refusal by policy comes after Android cleared the start-foreground
            // requirement (ActiveServices.setServiceForegroundInnerLocked, design §7.1).
            instance = null
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Returns whether the microphone type is held after this request. */
    private fun apply(request: ForegroundRequest): Boolean {
        val needsStart = currentId != request.notificationId || (request.mic && !currentMic)
        if (!needsStart) {
            try {
                getSystemService(NotificationManager::class.java).notify(request.notificationId, request.notification)
            } catch (e: RuntimeException) {
                // The service still holds the call's previous notification.
                Diag.error("notification not updated: ${e.javaClass.simpleName}")
            }
            return currentMic
        }
        for (type in types(request.mic || (currentMic && currentId == request.notificationId))) {
            try {
                ServiceCompat.startForeground(this, request.notificationId, request.notification, type)
                currentId = request.notificationId
                currentMic = type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
                if (request.mic && !currentMic) Diag.error("microphone type refused; phoneCall only until the app is visible")
                return currentMic
            } catch (e: RuntimeException) {
                Diag.error("startForeground refused: ${e.javaClass.simpleName}")
            }
        }
        // Still in the foreground with another notification (a ringing call's before it got this one, or the last
        // call's): its buttons are dead, and only leaving the foreground removes it.
        if (currentId != 0 && currentId != request.notificationId) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            currentId = 0
            currentMic = false
        }
        postWithoutService(getSystemService(NotificationManager::class.java), request)
        return false
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Android calls this for every task of the package that goes away, the
        // plugin's own screens included (ActiveServices.cleanUpServices matches by
        // package). Answered from a Bluetooth headset while locked, the incoming
        // screen finishes before the host opens and its task is removed: that is
        // not the user swiping the app away (B-8).
        if (isPluginScreen(rootIntent)) return
        CallKitCore.get(this).controller.onTaskRemoved()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }
}

/** The plugin's own screens: each runs in a task of its own (taskAffinity), never the app's. */
private val PLUGIN_SCREENS = setOf(
    IncomingCallActivity::class.java.name,
    AnswerActivity::class.java.name,
    DeclineActivity::class.java.name,
)

/** Whether a removed task's root is one of the plugin's own screens (onTaskRemoved). */
internal fun isPluginScreen(rootIntent: Intent?): Boolean {
    val name: String = rootIntent?.component?.className ?: return false
    return name in PLUGIN_SCREENS
}
