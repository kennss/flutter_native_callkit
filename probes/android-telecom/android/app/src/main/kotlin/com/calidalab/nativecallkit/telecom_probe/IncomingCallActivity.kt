/**
 * @file        IncomingCallActivity.kt
 * @description Native ringing screen of the Telecom probe (no Flutter): shows over the
 *              keyguard, FLAG_SECURE, answer / decline. Answer from the notification
 *              arrives here with ACTION_ANSWER_UI and answers at once.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - IncomingCallActivity.handle(intent): log, answer at once or show the screen
 *  - IncomingCallActivity.accept(call) / decline(call): the two buttons
 */

package com.calidalab.nativecallkit.telecom_probe

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class IncomingCallActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent) {
        val c = i.getStringExtra(EXTRA_ID)?.let { ProbeCore.calls[it] }
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        ProbeCore.log("INCOMING_UI action=${i.action} call=${c?.tag} +${c?.let { SystemClock.elapsedRealtime() - it.reportedAt }}ms locked=$locked")
        if (c == null) { finish(); return }
        if (i.action == ACTION_ANSWER_UI) { accept(c); return }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(20, 24, 32))
            setPadding(48, 48, 48, 48)
        }
        col.addView(TextView(this).apply { text = "Incoming probe call"; textSize = 26f; setTextColor(Color.WHITE) })
        col.addView(TextView(this).apply { text = c.opts.name; textSize = 18f; setTextColor(Color.LTGRAY) })
        col.addView(Button(this).apply { text = "Answer"; setOnClickListener { accept(c) } })
        col.addView(Button(this).apply { text = "Decline"; setOnClickListener { decline(c) } })
        setContentView(col)
    }

    private fun accept(c: ProbeCall) {
        ProbeCore.answer(c.id, "incomingUi")
        if (c.opts.host) {
            startActivity(Intent(this, MainActivity::class.java).setAction(ACTION_HOST_ACCEPT).putExtra(EXTRA_ID, c.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }

    private fun decline(c: ProbeCall) {
        if (c.opts.decline == "activity") {
            startActivity(Intent(this, MainActivity::class.java).setAction(ACTION_DECLINE_HOST).putExtra(EXTRA_ID, c.id)
                .putExtra("tapAt", SystemClock.elapsedRealtime()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            ProbeCore.end(c.id, DisconnectCause.REJECTED, "incomingUi")
        }
        finish()
    }
}
