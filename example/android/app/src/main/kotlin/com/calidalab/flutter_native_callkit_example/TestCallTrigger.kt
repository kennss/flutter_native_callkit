/**
 * @file        TestCallTrigger.kt
 * @description Example only: an adb entry point that reports an incoming test call natively, standing in for
 *              a push (design §10). Protected by android.permission.DUMP, which only the shell holds, so no
 *              other app can fake calls. Usage:
 *              adb shell am broadcast -n com.calidalab.flutter_native_callkit_example/.TestCallTrigger
 *                  --es id <lowercase uuid> [--es action end]
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - TestCallTrigger.onReceive(context, intent): report or end the test call
 */

package com.calidalab.flutter_native_callkit_example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.calidalab.nativecallkit.CallKitCore
import com.calidalab.nativecallkit.EndCause
import com.calidalab.nativecallkit.Reply

class TestCallTrigger : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val controller = CallKitCore.get(context).controller
        val pending = goAsync()
        val reply = Reply { _, _ -> pending.finish() }
        if (intent.getStringExtra("action") == "end") {
            controller.endCall(id, EndCause.REMOTE_ENDED, reply)
        } else {
            controller.reportIncoming(id, mapOf("source" to "adb"), reply)
        }
    }
}
