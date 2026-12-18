/**
 * @file        ProbeCallService.kt
 * @description Foreground service of the Telecom probe. Starts as phoneCall (or
 *              phoneCall|microphone) with the ringing notification and is promoted
 *              on answer; every startForeground outcome is logged, which is what
 *              S-2 and S-10 measure.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - ProbeCallService.promote(call, kind): startForeground with the wanted type, phoneCall-only retry
 *  - ProbeCallService.stopNow(): remove the notification and stop
 */

package com.calidalab.nativecallkit.telecom_probe

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class ProbeCallService : Service() {
    companion object {
        var instance: ProbeCallService? = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ProbeCore.log("SERVICE onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = intent?.getStringExtra(EXTRA_ID)?.let { ProbeCore.calls[it] }
        if (c == null) {
            // startForegroundService was called: the contract still needs startForeground.
            val n = NotificationCompat.Builder(this, "probe_ongoing_v1").setSmallIcon(android.R.drawable.sym_call_incoming).build()
            try { ServiceCompat.startForeground(this, 7099, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL) } catch (_: Exception) {}
            ProbeCore.log("SERVICE start for an unknown call -> stop")
            stopNow()
            return START_NOT_STICKY
        }
        promote(c, intent.getStringExtra("kind") ?: "ring")
        return START_NOT_STICKY
    }

    private fun typeName(t: Int): String {
        val p = t and ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL != 0
        val m = t and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
        return listOfNotNull(if (p) "phoneCall" else null, if (m) "microphone" else null).joinToString("|")
    }

    private fun tryFg(c: ProbeCall, n: android.app.Notification, type: Int, what: String): Boolean = try {
        ServiceCompat.startForeground(this, c.notifId, n, type)
        ProbeCore.log("FGS $what type=${typeName(type)} ok visible=${ProbeCore.visible}")
        true
    } catch (e: Exception) {
        ProbeCore.log("FGS $what type=${typeName(type)} FAILED visible=${ProbeCore.visible} ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    fun promote(c: ProbeCall, kind: String) {
        val ringing = kind == "ring"
        val n = Notifs.build(this, c, ringing)
        val wantMic = if (ringing) c.opts.fgs == "phonemic" else (c.opts.fgs == "phonemic" || c.opts.micOnAnswer)
        val phone = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        val first = if (wantMic) phone or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else phone
        if (tryFg(c, n, first, kind)) return
        if (wantMic && tryFg(c, n, phone, "$kind(retry)")) return
        ProbeCore.log("FGS not possible -> plain notification")
        Notifs.post(this, c, ringing)
        stopNow()
    }

    fun stopNow() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        ProbeCore.log("SERVICE onTaskRemoved")
        ProbeCore.endAll("taskRemoved")
    }

    override fun onDestroy() {
        instance = null
        ProbeCore.log("SERVICE onDestroy")
        super.onDestroy()
    }
}
