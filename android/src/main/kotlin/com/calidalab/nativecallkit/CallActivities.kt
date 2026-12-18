/**
 * @file        CallActivities.kt
 * @description The plugin's native Activities (no Flutter, I-11), all non-exported, excluded from Recents, in
 *              their own task affinity (design §7.2–§7.4): the incoming screen (shows over the keyguard,
 *              FLAG_SECURE, no Recents screenshot), the transparent answer Activity of the notification, and
 *              the transparent decline / hang-up Activity. None trusts its intent beyond the call id extra;
 *              the call record decides.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18 (design 7th: the 60 s close is cleared when the Activity goes, so an ended
 *              Activity is not held for it)
 *
 * @functions
 *  - IncomingCallActivity: the ringing screen — label from memory only, Answer / Decline
 *  - AnswerActivity: answers from the notification while visible, opens the host, closes once the host resumed
 *  - DeclineActivity: ends the call at once; opens the host only when no main engine is alive (S-4 cold)
 *  - declineFromScreen(activity, controller, id): the decline of both screens; opens the host from the visible
 *    Activity when no main engine is alive
 */

package com.calidalab.nativecallkit

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** An answering screen gives up waiting for the host after this long. */
private const val HOST_WAIT_MS = 60_000L

/** The answering screens' give-up timer; cleared in onDestroy (design §7.7). */
private class CloseTimer(activity: Activity) {
    private val handler = Handler(Looper.getMainLooper())
    private val close = Runnable { activity.finish() }

    fun start() = handler.postDelayed(close, HOST_WAIT_MS)

    fun clear() = handler.removeCallbacks(close)
}

private fun Activity.secureOverLock() {
    setShowWhenLocked(true)
    setTurnScreenOn(true)
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
}

class IncomingCallActivity : Activity() {
    private val controller get() = CallKitCore.get(this).controller
    private var label: TextView? = null
    /** Answered here: stay until the host is up, so the keyguard never shows between (REQ-AND-12). */
    private var answering = false
    private val observer: () -> Unit = { refresh() }
    private val timer = CloseTimer(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureOverLock()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(20, 24, 32))
            setPadding(48, 48, 48, 48)
        }
        label = TextView(this).apply {
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        col.addView(label)
        col.addView(TextView(this).apply {
            text = getString(R.string.nck_incoming)
            textSize = 16f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
        })
        col.addView(Button(this).apply {
            text = getString(R.string.nck_answer)
            setOnClickListener {
                val r = controller.ringingCall ?: return@setOnClickListener finish()
                answering = true
                controller.answerFromUi(r.id)
                timer.start()
                refresh()
            }
        })
        col.addView(Button(this).apply {
            text = getString(R.string.nck_decline)
            setOnClickListener {
                controller.ringingCall?.let { declineFromScreen(this@IncomingCallActivity, controller, it.id) }
                finish()
            }
        })
        setContentView(col)
        controller.observe(observer)
        refresh()
    }

    /** Re-reads the record: closes when the call is answered or over. */
    private fun refresh() {
        if (answering) {
            if (controller.host.resumed || controller.store.liveRecord == null) finish()
            return
        }
        val r = controller.ringingCall
        if (r == null) {
            finish()
            return
        }
        label?.text = r.label ?: getString(R.string.nck_anonymous_label)
    }

    override fun onDestroy() {
        timer.clear()
        controller.unobserve(observer)
        super.onDestroy()
    }
}

class AnswerActivity : Activity() {
    private val controller get() = CallKitCore.get(this).controller
    private val observer: () -> Unit = { closeWhenHostIsUp() }
    private val timer = CloseTimer(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        val id = intent.getStringExtra(CallNotifications.EXTRA_ID)
        val r = id?.let { controller.store.live(it) }
        if (r == null) {
            finish()
            return
        }
        // Visible window: the microphone type is allowed now (design §7.1).
        controller.answerFromUi(r.id)
        controller.observe(observer)
        timer.start()
        closeWhenHostIsUp()
    }

    /** No gap over the keyguard: close once the host is up, or the call is gone (REQ-AND-12). */
    private fun closeWhenHostIsUp() {
        val up = controller.host.resumed
        val gone = controller.store.liveRecord == null
        if (up || gone) finish()
    }

    override fun onDestroy() {
        timer.clear()
        controller.unobserve(observer)
        super.onDestroy()
    }
}

class DeclineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Runs over the keyguard: Decline and Hang up need no unlock (§7.4).
        setShowWhenLocked(true)
        val core = CallKitCore.get(this)
        val controller = core.controller
        val id = intent.getStringExtra(CallNotifications.EXTRA_ID)
        if (id != null) declineFromScreen(this, controller, id)
        finish()
    }
}

/**
 * Ends the call from a plugin screen; with no main engine the host opens from
 * this visible Activity so the app can tell the caller (design §7.4, S-4 cold).
 */
internal fun declineFromScreen(activity: Activity, controller: CallController, id: String) {
    if (!controller.declineFromScreen(id)) return
    activity.packageManager.getLaunchIntentForPackage(activity.packageName)?.let {
        runCatching { activity.startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { e -> Diag.error("host not opened: ${e.javaClass.simpleName}") }
    }
}
