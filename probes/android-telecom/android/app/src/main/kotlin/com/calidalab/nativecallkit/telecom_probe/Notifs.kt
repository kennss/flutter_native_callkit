/**
 * @file        Notifs.kt
 * @description CallStyle notifications of the Telecom probe: ringing (answer / decline,
 *              optional full-screen intent, visibility under test) and ongoing (hang up).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - Notifs.channels(ctx): ringing (high) and ongoing channels
 *  - Notifs.build(ctx, call, ringing): the CallStyle notification for a call
 *  - Notifs.post(ctx, call, ringing) / cancel(ctx, call): without a foreground service
 */

package com.calidalab.nativecallkit.telecom_probe

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person

object Notifs {
    private const val CH_RING = "probe_ring_v1"
    private const val CH_ONGOING = "probe_ongoing_v1"

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_RING, "Incoming probe calls", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        nm.createNotificationChannel(NotificationChannel(CH_ONGOING, "Ongoing probe calls", NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) })
    }

    private fun vis(v: String) = when (v) {
        "public" -> NotificationCompat.VISIBILITY_PUBLIC
        "secret" -> NotificationCompat.VISIBILITY_SECRET
        else -> NotificationCompat.VISIBILITY_PRIVATE
    }

    fun build(ctx: Context, c: ProbeCall, ringing: Boolean): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val person = Person.Builder().setName(c.opts.name).setImportant(true).build()
        val base = c.notifId * 10
        val ch = if (ringing) CH_RING else CH_ONGOING
        val b = NotificationCompat.Builder(ctx, ch)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setVisibility(vis(c.opts.vis))
        if (c.opts.vis == "private") {
            b.setPublicVersion(
                NotificationCompat.Builder(ctx, ch).setSmallIcon(android.R.drawable.sym_call_incoming)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setContentTitle(if (ringing) "Incoming call" else "Ongoing call").build(),
            )
        }
        if (ringing) {
            val fsi = PendingIntent.getActivity(ctx, base + 1,
                Intent(ctx, IncomingCallActivity::class.java).putExtra(EXTRA_ID, c.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION), flags)
            val answer = PendingIntent.getActivity(ctx, base + 2,
                Intent(ctx, IncomingCallActivity::class.java).setAction(ACTION_ANSWER_UI).putExtra(EXTRA_ID, c.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
            val decline = if (c.opts.decline == "broadcast") {
                PendingIntent.getBroadcast(ctx, base + 3,
                    Intent(ctx, NotifActionReceiver::class.java).setAction(ProbeTrigger.DECLINE).putExtra(EXTRA_ID, c.id), flags)
            } else {
                PendingIntent.getActivity(ctx, base + 3,
                    Intent(ctx, MainActivity::class.java).setAction(ACTION_DECLINE_HOST).putExtra(EXTRA_ID, c.id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
            }
            b.setStyle(NotificationCompat.CallStyle.forIncomingCall(person, decline, answer))
                .setContentIntent(fsi)
                .setPriority(NotificationCompat.PRIORITY_MAX)
            if (c.opts.ui == "fsi") b.setFullScreenIntent(fsi, true)
        } else {
            val hang = PendingIntent.getBroadcast(ctx, base + 4,
                Intent(ctx, NotifActionReceiver::class.java).setAction(ProbeTrigger.END).putExtra(EXTRA_ID, c.id), flags)
            val open = PendingIntent.getActivity(ctx, base + 5,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
            b.setStyle(NotificationCompat.CallStyle.forOngoingCall(person, hang)).setContentIntent(open)
        }
        return b.build()
    }

    @SuppressLint("MissingPermission")
    fun post(ctx: Context, c: ProbeCall, ringing: Boolean) {
        val nmc = NotificationManagerCompat.from(ctx)
        try {
            nmc.notify(c.notifId, build(ctx, c, ringing))
            ProbeCore.log("notify(no FGS, ringing=$ringing) ok enabled=${nmc.areNotificationsEnabled()}")
        } catch (e: Exception) {
            ProbeCore.log("notify(no FGS, ringing=$ringing) FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun cancel(ctx: Context, c: ProbeCall) {
        NotificationManagerCompat.from(ctx).cancel(c.notifId)
    }
}
