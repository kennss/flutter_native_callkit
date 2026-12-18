/**
 * @file        CallKitConfig.kt
 * @description Configuration read from the host app's manifest meta-data and resources (Docs/PROTOCOL.md
 *              §6). No Dart configure: the FCM background engine and the main engine see the same values.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - CallKitConfig.load(context): meta-data com.calidalab.nativecallkit.* with defaults
 *  - CallKitConfig.text(context, name, fallback): a string resource the app may override, else English
 */

package com.calidalab.nativecallkit

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle

data class CallKitConfig(
    val ringSeconds: Int,
    val smallIcon: Int,
    val accentColor: Int?,
    val ringtoneRes: Int,
    val ringbackRes: Int,
    val busyRes: Int,
) {
    companion object {
        private const val PREFIX = "com.calidalab.nativecallkit."

        fun load(context: Context): CallKitConfig {
            val meta: Bundle = try {
                context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
                    ?: Bundle()
            } catch (e: PackageManager.NameNotFoundException) {
                Bundle()
            }
            val seconds = meta.getInt(PREFIX + "RING_SECONDS", 35).coerceIn(5, 120)
            val icon = meta.getInt(PREFIX + "SMALL_ICON", 0).takeIf { it != 0 } ?: context.applicationInfo.icon
            val color = meta.getInt(PREFIX + "ACCENT_COLOR", 0).takeIf { it != 0 }?.let { context.getColor(it) }
            return CallKitConfig(
                ringSeconds = seconds,
                smallIcon = icon,
                accentColor = color,
                ringtoneRes = meta.getInt(PREFIX + "RINGTONE", 0),
                ringbackRes = meta.getInt(PREFIX + "RINGBACK", 0),
                busyRes = meta.getInt(PREFIX + "BUSY", 0),
            )
        }

        /** The app's override of a nck_ string, else the plugin's English default. */
        fun text(context: Context, resId: Int): String = context.getString(resId)
    }
}
