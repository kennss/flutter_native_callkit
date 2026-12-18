/**
 * @file        Ringer.kt
 * @description Incoming ringtone and vibration (design §7.7, REQ-AND-23/24): honours silent and vibrate
 *              modes, keeps ringing with the screen off, and holds a partial wake lock only while ringing —
 *              released on every path that stops the ring. Call tones (ringback, busy) on the voice-call
 *              stream through ToneGenerator or a configured raw resource, without audio focus or mode
 *              changes (Telecom owns those, design §7.5).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - Ringer.start() / stop(): the ringtone of the one ringing call
 *  - TonePlayer.play(tone) / stop(): ringback or busy for the call under way
 */

package com.calidalab.nativecallkit

import android.content.ContentResolver
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

interface RingerPort {
    fun start()
    fun stop()
}

interface TonePort {
    fun play(tone: CallTone)
    fun stop()
}

class Ringer(private val context: Context, private val config: CallKitConfig) : RingerPort {
    private var ringtone: Ringtone? = null
    private var vibrating = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun start() {
        if (ringtone != null || vibrating) return
        val audio = context.getSystemService(AudioManager::class.java)
        val mode = audio.ringerMode
        if (mode == AudioManager.RINGER_MODE_SILENT) return
        wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NativeCallKit:ring")
            .apply { acquire((config.ringSeconds + 5) * 1000L) }
        if (mode == AudioManager.RINGER_MODE_NORMAL) playTone()
        vibrate()
    }

    override fun stop() {
        ringtone?.stop()
        ringtone = null
        if (vibrating) {
            vibrator()?.cancel()
            vibrating = false
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun playTone() {
        try {
            val uri = if (config.ringtoneRes != 0) {
                Uri.parse(ContentResolver.SCHEME_ANDROID_RESOURCE + "://" + context.packageName + "/" + config.ringtoneRes)
            } else {
                RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
            } ?: return
            val r = RingtoneManager.getRingtone(context, uri) ?: return
            r.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
            r.play()
            ringtone = r
        } catch (e: Exception) {
            Diag.error("ringtone failed: ${e.javaClass.simpleName}")
        }
    }

    private fun vibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Vibrator::class.java)
    }

    private fun vibrate() {
        val v = vibrator() ?: return
        if (!v.hasVibrator()) return
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
        @Suppress("DEPRECATION")
        v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 1), attrs)
        vibrating = true
    }
}

class TonePlayer(private val context: Context, private val config: CallKitConfig) : TonePort {
    private var generator: ToneGenerator? = null
    private var player: MediaPlayer? = null

    override fun play(tone: CallTone) {
        stop()
        val res = if (tone == CallTone.RINGBACK) config.ringbackRes else config.busyRes
        try {
            if (res != 0) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                player = MediaPlayer.create(context, res, attrs, 0)?.apply {
                    isLooping = true
                    start()
                }
            } else {
                generator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80).apply {
                    startTone(if (tone == CallTone.RINGBACK) ToneGenerator.TONE_SUP_RINGTONE else ToneGenerator.TONE_SUP_BUSY)
                }
            }
        } catch (e: Exception) {
            Diag.error("tone failed: ${e.javaClass.simpleName}")
        }
    }

    override fun stop() {
        generator?.stopTone()
        generator?.release()
        generator = null
        player?.stop()
        player?.release()
        player = null
    }
}
