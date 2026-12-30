/**
 * @file        CallKitCore.kt
 * @description The process-wide core on Android: one CallController shared by every Flutter engine (the FCM
 *              background engine and the main one), the live platform ports, the host tracker, and the
 *              public native API for the host activity (design §5, §7.3, §7.4).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-30 (AndroidPlatform.phoneInUse — design §7.2). Earlier 2026-12-21 (1.1.0: NativeCallKit.attachHost — register the host and follow the grant in one call,
 *              HostLocks). Earlier 2026-12-21 (the controller gets AndroidProximity — proximity design §3.3); 2026-12-18
 *              (design 7th: the controller reads the host state live from HostTracker)
 *
 * @functions
 *  - CallKitCore.get(context): the process core (created on first use with the application context)
 *  - NativeCallKit.attachHost(activity): registerHost + the window follows the accept grant until destroyed (1.1.0)
 *  - NativeCallKit.registerHost(activity): the activity that hosts the main engine
 *  - NativeCallKit.acceptGrant(context): the lock-screen grant the host follows
 *  - AndroidPlatform: PlatformPort on CallService, CallNotifications and the Activities
 *  - HandlerScheduler / SystemAudio: SchedulerPort and AudioPort on Android
 */

package com.calidalab.nativecallkit

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** The native API for the host app (Docs/PROTOCOL.md §7). */
object NativeCallKit {
    /**
     * The one call a host Activity needs (1.1.0): from its onCreate, after super.onCreate. Registers it
     * as the host (registerHost) and shows its window over the keyguard exactly while the accept grant
     * is not NONE — setShowWhenLocked on API 27+, FLAG_SHOW_WHEN_LOCKED on API 26 — until the Activity
     * is destroyed. Calling it again for the same Activity only re-applies the grant.
     */
    @JvmStatic
    fun attachHost(activity: Activity) {
        val core = CallKitCore.get(activity)
        core.tracker.register(activity)
        core.hostLocks.attach(activity)
    }

    /**
     * Call from the host activity's onCreate: it hosts the main Flutter engine (design §7.4). attachHost
     * does this and the lock-screen handling; use registerHost alone only when the host applies the
     * grant itself.
     */
    @JvmStatic
    fun registerHost(activity: Activity) {
        CallKitCore.get(activity).tracker.register(activity)
    }

    /** The lock-screen grant (design §7.3): show over the keyguard only while it is not NONE. */
    @JvmStatic
    fun acceptGrant(context: Context): AcceptGrant = CallKitCore.get(context).controller.grant
}

class CallKitCore private constructor(context: Context) {
    companion object {
        @Volatile
        private var instance: CallKitCore? = null

        fun get(context: Context): CallKitCore {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                return CallKitCore(context.applicationContext).also { instance = it }
            }
        }
    }

    val app: Context = context
    val config = CallKitConfig.load(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val tracker = HostTracker()
    val controller: CallController
    internal val hostLocks: HostLocks

    init {
        CallNotifications.channels(context)
        controller = CallController(
            config = config,
            anonymousLabel = context.getString(R.string.nck_anonymous_label),
            telecom = CoreTelecom(context, scope),
            platform = AndroidPlatform(context, config) { tracker.alive },
            ringer = Ringer(context, config),
            tones = TonePlayer(context, config),
            audio = SystemAudio(context),
            proximity = AndroidProximity(context),
            scheduler = HandlerScheduler(),
            scope = scope,
            clock = SystemClock::elapsedRealtime,
            host = tracker,
        )
        tracker.controller = controller
        hostLocks = HostLocks(controller.grant)
        (context as Application).registerActivityLifecycleCallbacks(tracker)
        context.registerActivityLifecycleCallbacks(hostLocks)
        controller.registerIfIdle()
    }
}

/**
 * Follows the host activities (registerHost) through their lifecycle. More than
 * one host may exist at a time; a finishing host counts as gone, since its
 * engine is being torn down (design §7.4). The controller reads it live, so a
 * host that called finish() is gone before its onPause (design §7.7).
 */
class HostTracker : Application.ActivityLifecycleCallbacks, HostState {
    var controller: CallController? = null
    private val hosts = ArrayList<WeakReference<Activity>>()
    private val resumedHosts = ArrayList<WeakReference<Activity>>()
    /** "alive" as last told to the controller: the notification is rebuilt when it flips. */
    private var toldAlive = false

    override val alive: Boolean get() = hosts.any { usable(it.get()) }

    override val resumed: Boolean get() = resumedHosts.any { r -> r.get().let { usable(it) && it != null && isHost(it) } }

    private fun usable(a: Activity?) = a != null && !a.isFinishing

    private fun isHost(a: Activity) = hosts.any { it.get() === a }

    fun register(activity: Activity) {
        if (!isHost(activity)) hosts.add(WeakReference(activity))
        update()
    }

    /** Recomputes the host state; the notification is rebuilt when "alive" flips. */
    private fun update() {
        hosts.removeAll { !usable(it.get()) }
        resumedHosts.removeAll { r -> r.get().let { !usable(it) || (it != null && !isHost(it)) } }
        val c = controller ?: return
        val now = alive
        // The notification's decline goes to the service with an engine, else
        // to the Activity that wakes one (design §7.4).
        if (now != toldAlive) {
            toldAlive = now
            c.onHostChanged()
        }
    }

    override fun onActivityResumed(activity: Activity) {
        if (!isHost(activity)) return
        if (resumedHosts.none { it.get() === activity }) resumedHosts.add(WeakReference(activity))
        update()
        controller?.onHostResumed()
    }

    override fun onActivityPaused(activity: Activity) {
        if (!isHost(activity)) return
        resumedHosts.removeAll { it.get() === activity }
        update()
    }

    override fun onActivityStopped(activity: Activity) {
        if (isHost(activity)) update()
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (!isHost(activity)) return
        hosts.removeAll { it.get() === activity }
        resumedHosts.removeAll { it.get() === activity }
        update()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

class AndroidPlatform(
    private val context: Context,
    private val config: CallKitConfig,
    private val hostAlive: () -> Boolean,
) : PlatformPort {
    private val nm = context.getSystemService(NotificationManager::class.java)

    override fun foreground(r: CallRecord, kind: NotificationKind, mic: Boolean, onMic: (Boolean) -> Unit) {
        val alive = hostAlive()
        // No engine: a service decline the shade may still show would end the
        // call with nobody to tell the caller (design §7.4).
        if (!alive) CallNotifications.cancelServiceEnd(context, r.notificationId)
        val n = CallNotifications.build(context, config, r.id, r.notificationId, kind, alive)
        val request = ForegroundRequest(r.notificationId, n, mic) {
            CallNotifications.build(context, config, r.id, r.notificationId, kind, alive, callStyle = false)
        }
        CallService.request(context, request, onMic)
    }

    override fun ending(t: Tombstone) {
        val n = CallNotifications.build(context, config, t.id, t.notificationId, NotificationKind.ENDING, false)
        // A start still on its way would post the ringing notification over it.
        CallService.replacePending(t.notificationId, n)
        nm.notify(t.notificationId, n)
    }

    override fun cancel(notificationId: Int) {
        CallService.dropPending(notificationId)
        nm.cancel(notificationId)
        CallNotifications.cancelIntents(context, notificationId)
    }

    override fun stopForeground() {
        CallService.stop()
    }

    override fun launchHost(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return false
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            Diag.error("host not opened: ${e.javaClass.simpleName}")
            false
        }
    }

    override fun openIncomingScreen(): Boolean = try {
        context.startActivity(Intent(context, IncomingCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        Diag.error("incoming screen not opened: ${e.javaClass.simpleName}")
        false
    }

    override fun phoneInUse(): Boolean =
        context.getSystemService(PowerManager::class.java).isInteractive &&
            !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    override fun canUseFullScreenIntent(): Boolean =
        Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()

    override fun openFullScreenIntentSettings(): Boolean {
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + context.packageName))
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
        }
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            false
        }
    }
}

class HandlerScheduler : SchedulerPort {
    private val handler = Handler(Looper.getMainLooper())

    override fun after(ms: Long, block: () -> Unit): Cancellable {
        val r = Runnable(block)
        handler.postDelayed(r, ms)
        return Cancellable { handler.removeCallbacks(r) }
    }
}

class SystemAudio(context: Context) : AudioPort {
    private val am = context.getSystemService(AudioManager::class.java)

    override fun isMicrophoneMute(): Boolean = am.isMicrophoneMute

    override fun unmuteMicrophone() {
        am.isMicrophoneMute = false
    }
}
