/**
 * @file        ProbeTrigger.kt
 * @description adb entry point of the Telecom probe (explicit broadcast, guarded by the
 *              DUMP permission that only the shell holds) and the receiver of the
 *              notification buttons (NotifActionReceiver, not exported).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - ProbeTrigger.onReceive(): INCOMING / ANSWER / END / DECLINE / REGISTER / STATE / METER
 */

package com.calidalab.nativecallkit.telecom_probe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telecom.DisconnectCause
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

open class ProbeTrigger : BroadcastReceiver() {
    companion object {
        const val INCOMING = "com.calidalab.probe.INCOMING"
        const val ANSWER = "com.calidalab.probe.ANSWER"
        const val END = "com.calidalab.probe.END"
        const val DECLINE = "com.calidalab.probe.DECLINE"
        const val REGISTER = "com.calidalab.probe.REGISTER"
        const val STATE = "com.calidalab.probe.STATE"
        const val METER = "com.calidalab.probe.METER"
    }

    override fun onReceive(ctx: Context, i: Intent) {
        val id = i.getStringExtra(EXTRA_ID) ?: ProbeCore.calls.keys.firstOrNull()
        ProbeCore.log("TRIGGER ${i.action?.substringAfterLast('.')} via=${javaClass.simpleName} visible=${ProbeCore.visible} ${ProbeCore.bg()}")
        when (i.action) {
            INCOMING -> ProbeCore.reportIncoming(i.getStringExtra(EXTRA_ID) ?: UUID.randomUUID().toString(), ProbeOpts.from(i.extras), "trigger")
            ANSWER -> id?.let { ProbeCore.answer(it, "trigger") }
            END -> id?.let { ProbeCore.end(it, DisconnectCause.LOCAL, javaClass.simpleName) }
            DECLINE -> id?.let { ProbeCore.end(it, DisconnectCause.REJECTED, javaClass.simpleName) }
            REGISTER -> ProbeCore.register(i.getStringExtra("path") ?: "legacy")
            STATE -> ProbeCore.log("STATE ${ProbeCore.state()}")
            METER -> MicMeter.run(ctx, "manual", i.getStringExtra("seconds")?.toIntOrNull() ?: 6)
        }
        val pending = goAsync()
        ProbeCore.main.launch { delay(5000); pending.finish() }
    }
}

/** Receives the probe's own notification buttons (sent with the app's identity). */
class NotifActionReceiver : ProbeTrigger()
