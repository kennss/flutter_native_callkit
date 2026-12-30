/**
 * @file        CallNotifications.kt
 * @description CallStyle notifications of the plugin (design §7.2, §7.6): ringing (answer / decline,
 *              full-screen intent to the native incoming screen), ongoing (hang up) and ending. Always
 *              anonymous — no name ever reaches a notification, whose history Android may keep on disk
 *              (D-15). Decline and hang up go to the call service while the main engine is attached
 *              (no screen, no unlock on the lock screen — design §7.4), else to the decline Activity, which
 *              wakes the engine; the other buttons go to plugin Activities. Intents carry no call data in
 *              action, data or identifier — the id goes in an extra and calls are told apart by request
 *              code (C5-04).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-30 (RINGING_QUIET on the ongoing channel, which shows no banner — design §7.2, one incoming
 *              UI at a time). Earlier 2026-12-18 (design 7th: CALL_IDS and NO_NOTIFICATION, the range of the
 *              plugin's notification ids)
 *
 * @functions
 *  - CallNotifications.channels(context): incoming (high, silent: the plugin rings) and ongoing channels
 *  - CallNotifications.build(context, config, id, notificationId, kind, hostAlive, callStyle): the notification;
 *    callStyle false gives a plain ongoing notification for when no foreground service is possible
 *  - CallNotifications.endIntent(context, notificationId, id, hostAlive): the decline / hang-up PendingIntent
 *  - CallNotifications.cancelServiceEnd(context, notificationId): drop the service decline once no engine is left
 *  - CallNotifications.cancelIntents(context, notificationId): cancel a call's PendingIntents
 *  - CallNotifications.callIntent(context, cls, id): an explicit intent with the id as an extra only
 */

package com.calidalab.nativecallkit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.Person

object CallNotifications {
    /** Calls take ids base…base+CALL_IDS-1 in turn; base+CALL_IDS is the service's placeholder (design §7.1). */
    const val CALL_IDS = 64
    /** A tombstone that gave its notification id up (CallStore.releaseNotification). */
    const val NO_NOTIFICATION = 0
    const val CHANNEL_INCOMING = "nck_incoming_v1"
    const val CHANNEL_ONGOING = "nck_ongoing_v1"
    const val EXTRA_ID = "com.calidalab.nativecallkit.id"
    /** Marks a call-service start as the user's decline / hang up (the id in EXTRA_ID). */
    const val EXTRA_END = "com.calidalab.nativecallkit.end"

    private const val RC_FULL_SCREEN = 0
    private const val RC_ANSWER = 1
    private const val RC_DECLINE = 2
    private const val RC_OPEN = 3

    fun channels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_INCOMING, context.getString(R.string.nck_channel_incoming), NotificationManager.IMPORTANCE_HIGH)
                .apply {
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ONGOING, context.getString(R.string.nck_channel_ongoing), NotificationManager.IMPORTANCE_DEFAULT)
                .apply {
                    setSound(null, null)
                    enableVibration(false)
                },
        )
    }

    /** Explicit, no action, no data, no identifier; the id only as an extra (C5-04). */
    fun callIntent(context: Context, cls: Class<*>, id: String): Intent =
        Intent(context, cls).putExtra(EXTRA_ID, id)

    private fun requestCode(notificationId: Int, slot: Int) = notificationId * 4 + slot

    private fun activityIntent(context: Context, notificationId: Int, slot: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(
            context, requestCode(notificationId, slot), intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /**
     * Decline / hang up. With the main engine attached the call service ends the
     * call natively: no Activity, so SystemUI asks no unlock on the lock screen
     * (design §7.4). Without it the decline Activity wakes the engine.
     */
    fun endIntent(context: Context, notificationId: Int, id: String, hostAlive: Boolean): PendingIntent =
        if (hostAlive) {
            PendingIntent.getService(
                context, requestCode(notificationId, RC_DECLINE),
                callIntent(context, CallService::class.java, id).putExtra(EXTRA_END, true),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        } else {
            activityIntent(context, notificationId, RC_DECLINE, callIntent(context, DeclineActivity::class.java, id))
        }

    private fun hostIntent(context: Context): Intent? =
        context.packageManager.getLaunchIntentForPackage(context.packageName)

    fun build(
        context: Context,
        config: CallKitConfig,
        id: String,
        notificationId: Int,
        kind: NotificationKind,
        hostAlive: Boolean,
        callStyle: Boolean = true,
    ): Notification {
        val label = context.getString(R.string.nck_anonymous_label)
        val person = Person.Builder().setName(label).setImportant(true).build()
        // On a phone in use only the incoming channel's importance (high) shows a banner, and it alone starts the
        // full-screen intent.
        val loud = kind == NotificationKind.RINGING
        val channel = if (loud) CHANNEL_INCOMING else CHANNEL_ONGOING
        val b = NotificationCompat.Builder(context, channel)
            .setSmallIcon(config.smallIcon)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        config.accentColor?.let { b.setColor(it).setColorized(true) }
        when (kind) {
            NotificationKind.RINGING, NotificationKind.RINGING_QUIET -> {
                val screen = activityIntent(context, notificationId, RC_FULL_SCREEN,
                    callIntent(context, IncomingCallActivity::class.java, id).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
                val answer = activityIntent(context, notificationId, RC_ANSWER, callIntent(context, AnswerActivity::class.java, id))
                val decline = endIntent(context, notificationId, id, hostAlive)
                b.setStyle(NotificationCompat.CallStyle.forIncomingCall(person, decline, answer))
                    .setContentText(context.getString(R.string.nck_incoming))
                    .setContentIntent(screen)
                    // Kept without a banner too: a CallStyle needs it when there is no foreground service.
                    .setFullScreenIntent(screen, true)
                    .setPriority(if (loud) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_DEFAULT)
            }
            NotificationKind.ONGOING -> {
                val hangUp = endIntent(context, notificationId, id, hostAlive)
                if (callStyle) {
                    b.setStyle(NotificationCompat.CallStyle.forOngoingCall(person, hangUp))
                } else {
                    // No foreground service: Android refuses an ongoing CallStyle (see ForegroundRequest).
                    b.setContentTitle(label).addAction(0, context.getString(R.string.nck_hang_up), hangUp)
                }
                b.setContentText(context.getString(R.string.nck_ongoing))
                hostIntent(context)?.let { b.setContentIntent(activityIntent(context, notificationId, RC_OPEN, it)) }
            }
            NotificationKind.ENDING -> {
                b.setContentTitle(label).setContentText(context.getString(R.string.nck_ending))
            }
        }
        return b.build()
    }

    /** The service decline of a call: cancelled once no engine would hear of the end (design §7.4). */
    fun cancelServiceEnd(context: Context, notificationId: Int) {
        PendingIntent.getService(
            context, requestCode(notificationId, RC_DECLINE), Intent(context, CallService::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        )?.cancel()
    }

    fun cancelIntents(context: Context, notificationId: Int) {
        val classes = listOf(
            RC_FULL_SCREEN to IncomingCallActivity::class.java,
            RC_ANSWER to AnswerActivity::class.java,
            RC_DECLINE to DeclineActivity::class.java,
        )
        for ((slot, cls) in classes) {
            PendingIntent.getActivity(
                context, requestCode(notificationId, slot), Intent(context, cls),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            )?.cancel()
        }
        cancelServiceEnd(context, notificationId)
        hostIntent(context)?.let {
            PendingIntent.getActivity(
                context, requestCode(notificationId, RC_OPEN), it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            )?.cancel()
        }
    }
}
