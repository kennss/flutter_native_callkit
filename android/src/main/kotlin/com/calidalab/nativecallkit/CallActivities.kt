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
 * @lastUpdated 2026-12-30 (the incoming screen tells the controller when it is in front, so no banner lies over
 *              it — design §7.2; finish() and the display's return, onDisplayBack). Earlier 2026-12-21 (showOverLock: the window flags on API 26, where setShowWhenLocked / setTurnScreenOn
 *              do not exist — lint NewApi, the screens threw NoSuchMethodError on Android 8.0; the incoming screen is the layout nck_incoming_call — the app's icon, the label,
 *              round Decline / Answer at the bottom; before, two DeviceDefault Buttons that One UI drew as
 *              overlapping grey pills in the middle of the screen). Earlier 2026-12-18 (design 7th: the 60 s
 *              close is cleared when the Activity goes, so an ended Activity is not held for it)
 *
 * @functions
 *  - IncomingCallActivity: the ringing screen (layout nck_incoming_call) — label from memory only, Answer / Decline
 *  - AnswerActivity: answers from the notification while visible, opens the host, closes once the host resumed
 *  - DeclineActivity: ends the call at once; opens the host only when no main engine is alive (S-4 cold)
 *  - declineFromScreen(activity, controller, id): the decline of both screens; opens the host from the visible
 *    Activity when no main engine is alive
 */

package com.calidalab.nativecallkit

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Outline
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageView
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

/**
 * Shows the Activity over the keyguard. setShowWhenLocked / setTurnScreenOn are API 27; on Android 8.0 (API 26,
 * the plugin's minSdk) they do not exist — calling them threw NoSuchMethodError there — and the window flags do
 * the same.
 */
@Suppress("DEPRECATION")
private fun Activity.showOverLock(turnScreenOn: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        setShowWhenLocked(true)
        if (turnScreenOn) setTurnScreenOn(true)
    } else {
        var flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        if (turnScreenOn) flags = flags or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        window.addFlags(flags)
    }
}

private fun Activity.secureOverLock() {
    showOverLock(turnScreenOn = true)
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
    /** This screen for the controller; the instance a rotation makes keeps it. */
    private lateinit var token: Any
    /** Registered from the pause with the display off until the screen is resumed. */
    private var displayBack: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        token = lastNonConfigurationInstance ?: Any()
        secureOverLock()
        setContentView(R.layout.nck_incoming_call)
        label = findViewById(R.id.nck_label)
        findViewById<ImageView>(R.id.nck_app_icon)?.let { showAppIcon(it) }
        findViewById<View>(R.id.nck_answer)?.setOnClickListener {
            val r = controller.ringingCall ?: return@setOnClickListener finish()
            answering = true
            controller.answerFromUi(r.id)
            timer.start()
            refresh()
        }
        findViewById<View>(R.id.nck_decline)?.setOnClickListener {
            controller.ringingCall?.let { declineFromScreen(this@IncomingCallActivity, controller, it.id) }
            finish()
        }
        controller.observe(observer)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        stopWaitingForDisplay()
        if (!isFinishing) controller.onIncomingScreen(token, inFront = true)
    }

    /**
     * Not onStop: after Home it comes only when the animation is over (0.5 s), and a power press in between would
     * look like the display going off over this screen.
     */
    override fun onPause() {
        if (!isChangingConfigurations) {
            // The display went off: this stays the top of the lock screen and is back with the display. A banner now
            // would turn the display on again.
            if (getSystemService(PowerManager::class.java).isInteractive) {
                controller.onIncomingScreen(token, inFront = false)
            } else {
                waitForDisplay()
            }
        }
        super.onPause()
    }

    /** A closing screen does not count: a call that rings before Android has stopped it needs its own UI. */
    override fun finish() {
        controller.onIncomingScreen(token, inFront = false)
        super.finish()
    }

    private fun waitForDisplay() {
        if (displayBack != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                stopWaitingForDisplay()
                controller.onDisplayBack(token)
            }
        }
        // A protected system broadcast: no export flag is asked for (Android 14).
        registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON))
        displayBack = receiver
    }

    private fun stopWaitingForDisplay() {
        displayBack?.let { unregisterReceiver(it) }
        displayBack = null
    }

    @Deprecated("Activity, no Fragment here", ReplaceWith("token"))
    override fun onRetainNonConfigurationInstance(): Any = token

    /** The host app's own launcher icon, clipped to a circle — the screen names the app, never the caller's face. */
    private fun showAppIcon(view: ImageView) {
        view.setImageDrawable(packageManager.getApplicationIcon(applicationInfo))
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) = outline.setOval(0, 0, v.width, v.height)
        }
        view.clipToOutline = true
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
        stopWaitingForDisplay()
        if (!isChangingConfigurations) controller.onIncomingScreen(token, inFront = false)
        super.onDestroy()
    }
}

class AnswerActivity : Activity() {
    private val controller get() = CallKitCore.get(this).controller
    private val observer: () -> Unit = { closeWhenHostIsUp() }
    private val timer = CloseTimer(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLock(turnScreenOn = false)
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
        showOverLock(turnScreenOn = false)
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
        runCatching { activity.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { e -> Diag.error("host not opened: ${e.javaClass.simpleName}") }
    }
}
