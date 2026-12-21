/**
 * @file        CallKitConfig.kt
 * @description Configuration read from the host app's manifest meta-data and resources (Docs/PROTOCOL.md
 *              §6). No Dart configure: the FCM background engine and the main engine see the same values.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-21 (1.1.0: ACCENT_COLOR takes a color resource or a color value; it crashed the start on a
 *              value). Earlier 2026-12-18 (design 7th: NOTIFICATION_ID_BASE)
 *
 * @functions
 *  - CallKitConfig.load(context): meta-data com.calidalab.nativecallkit.* with defaults
 *  - notificationIdBase: the first of the plugin's notification ids (base…base+CALL_IDS, design §7.1)
 *  - accentColor(context, raw): ACCENT_COLOR as a color resource (android:resource) or a color value (android:value)
 */

package com.calidalab.nativecallkit

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Bundle

data class CallKitConfig(
    val ringSeconds: Int,
    val smallIcon: Int,
    val accentColor: Int?,
    val ringtoneRes: Int,
    val ringbackRes: Int,
    val busyRes: Int,
    /** First notification id the plugin uses (Docs/PROTOCOL.md §6); the app keeps clear of the range. */
    val notificationIdBase: Int = DEFAULT_NOTIFICATION_ID_BASE,
) {
    init {
        // 0 means "no notification" to the call service (design §7.1).
        require(notificationIdBase >= 1 && notificationIdBase <= Int.MAX_VALUE - CallNotifications.CALL_IDS) {
            "notification id base out of range"
        }
    }

    companion object {
        private const val PREFIX = "com.calidalab.nativecallkit."
        const val DEFAULT_NOTIFICATION_ID_BASE = 7_100

        /**
         * The configured base when its whole range is usable: ids from 1 (0 is
         * "no notification" and startForeground refuses it) to Int.MAX_VALUE.
         * Anything else is a configuration error: one log line and the default.
         */
        /**
         * ACCENT_COLOR as written in the manifest: android:resource="@color/…" gives a resource id,
         * android:value="#RRGGBB" gives the color itself. 0 (absent) → none. A resource that is a
         * color → its value; an id of another type (a drawable, say) → a configuration error: one
         * log line and none; anything else is the color value. Before 1.1.0 a value went to
         * getColor and the plugin failed to start.
         */
        fun accentColor(context: Context, raw: Int): Int? {
            if (raw == 0) return null
            val type = try {
                context.resources.getResourceTypeName(raw)
            } catch (e: Resources.NotFoundException) {
                return raw
            }
            if (type == "color") return context.getColor(raw)
            Diag.error("ACCENT_COLOR is a $type resource, not a color: none used")
            return null
        }

        fun notificationIdBase(configured: Int): Int {
            if (configured >= 1 && configured <= Int.MAX_VALUE - CallNotifications.CALL_IDS) return configured
            Diag.error("NOTIFICATION_ID_BASE out of range, default used")
            return DEFAULT_NOTIFICATION_ID_BASE
        }

        fun load(context: Context): CallKitConfig {
            val meta: Bundle = try {
                context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
                    ?: Bundle()
            } catch (e: PackageManager.NameNotFoundException) {
                Bundle()
            }
            val seconds = meta.getInt(PREFIX + "RING_SECONDS", 35).coerceIn(5, 120)
            val icon = meta.getInt(PREFIX + "SMALL_ICON", 0).takeIf { it != 0 } ?: context.applicationInfo.icon
            val color = accentColor(context, meta.getInt(PREFIX + "ACCENT_COLOR", 0))
            return CallKitConfig(
                ringSeconds = seconds,
                smallIcon = icon,
                accentColor = color,
                ringtoneRes = meta.getInt(PREFIX + "RINGTONE", 0),
                ringbackRes = meta.getInt(PREFIX + "RINGBACK", 0),
                busyRes = meta.getInt(PREFIX + "BUSY", 0),
                notificationIdBase = notificationIdBase(meta.getInt(PREFIX + "NOTIFICATION_ID_BASE", DEFAULT_NOTIFICATION_ID_BASE)),
            )
        }
    }
}
