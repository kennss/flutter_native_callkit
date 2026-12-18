/**
 * @file        MicMeter.kt
 * @description Native microphone meter of the Telecom probe: records VOICE_COMMUNICATION
 *              audio with AudioRecord and logs RMS, peak and the system silencing flag
 *              once a second. Zero energy with silenced=true is the "App op 27
 *              missing, silencing record" state S-2 looks for.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - MicMeter.run(ctx, tag, seconds): meter in the background
 *  - MicMeter.stop(): stop metering
 */

package com.calidalab.nativecallkit.telecom_probe

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

object MicMeter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    fun stop() { job?.cancel(); job = null }

    @SuppressLint("MissingPermission")
    fun run(ctx: Context, tag: String, seconds: Int) {
        stop()
        job = scope.launch {
            val am = ctx.getSystemService(AudioManager::class.java)
            val sr = 16000
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, sr, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, max(minBuf, sr / 5 * 2))
            } catch (e: Exception) {
                ProbeCore.log("MIC $tag create FAILED ${e.javaClass.simpleName}: ${e.message}")
                return@launch
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                ProbeCore.log("MIC $tag not initialized"); rec.release(); return@launch
            }
            try {
                rec.startRecording()
                ProbeCore.log("MIC $tag start recordingState=${rec.recordingState} visible=${ProbeCore.visible}")
                val buf = ShortArray(sr / 10)
                for (s in 1..seconds) {
                    if (!isActive) break
                    var sum = 0.0; var peak = 0; var n = 0
                    repeat(10) {
                        val r = rec.read(buf, 0, buf.size)
                        if (r > 0) {
                            for (k in 0 until r) { val v = abs(buf[k].toInt()); sum += v.toDouble() * v; if (v > peak) peak = v }
                            n += r
                        }
                    }
                    val silenced = am.activeRecordingConfigurations
                        .firstOrNull { it.clientAudioSessionId == rec.audioSessionId }?.isClientSilenced
                    ProbeCore.log("MIC $tag s=$s rms=${sqrt(sum / max(n, 1)).toInt()} peak=$peak silenced=$silenced visible=${ProbeCore.visible} mode=${am.mode}")
                }
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                ProbeCore.log("MIC $tag stop")
            }
        }
    }
}
