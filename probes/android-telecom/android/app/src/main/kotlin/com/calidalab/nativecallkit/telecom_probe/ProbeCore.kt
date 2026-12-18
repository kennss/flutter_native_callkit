/**
 * @file        ProbeCore.kt
 * @description Throw-away device probe for the flutter_native_callkit design tests
 *              S-2, S-3, S-4, S-5, S-7, S-8, S-10, S-11 and S-13 (Android). One
 *              process-wide call store on top of Jetpack core-telecom 1.1.0:
 *              CallsManager registration on either path (ConnectionService via
 *              the maximum backwardsCompatSdkLevel, or the 34+ transactional
 *              path), addCall per call, the ringing / ongoing CallStyle
 *              notification through ProbeCallService, and a log line for every
 *              step (tag TCPROBE). Probe ids are random test UUIDs; the probe
 *              logs them shortened — it never carries real call data.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - ProbeCore.init(app): activity visibility tracking, channels, Telecom registration
 *  - ProbeCore.register(path): registerAppWithTelecom on "legacy" or "transactional"
 *  - ProbeCore.reportIncoming(id, opts, via) / startOutgoing(opts): addCall per call
 *  - ProbeCore.answer / connected / end / endAll: CallControlScope actions
 *  - ProbeCore.speaker(id, on): requestEndpointChange to the speaker or the earpiece
 *    (S-5: AudioManager speakerphone has no effect under a Telecom call)
 *  - ProbeCore.onAnswered(call, via): FGS promotion, host launch, microphone meter
 *  - ProbeCore.state(): one line of process, audio and keyguard state
 *  - ProbeCore.handle(call, result): the probe/native method channel
 */

package com.calidalab.nativecallkit.telecom_probe

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.KeyguardManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID

const val EXTRA_ID = "id"
const val ACTION_ANSWER_UI = "com.calidalab.probe.ANSWER_UI"
const val ACTION_DECLINE_HOST = "com.calidalab.probe.DECLINE_HOST"
const val ACTION_HOST_ACCEPT = "com.calidalab.probe.HOST_ACCEPT"

/** Per-call probe options; every value can come from adb (--es key value) or Dart. */
data class ProbeOpts(
    val fgs: String = "phone",        // FGS at ring time: none | phone | phonemic
    val micOnAnswer: Boolean = true,  // add the microphone FGS type when the call is answered
    val ui: String = "fsi",           // ringing UI: fsi (full-screen intent) | direct (startActivity) | none
    val vis: String = "private",      // notification visibility: public | private | secret
    val decline: String = "activity", // notification decline button: activity (host) | broadcast
    val addr: String = "sip",         // Telecom address: sip | empty
    val name: String = "Alice Probe", // person name on the CallStyle notification (display test only)
    val meter: Int = 8,               // seconds of native microphone metering after the answer, 0 = off
    val host: Boolean = true,         // open MainActivity after an answer
    val ring: Boolean = true,         // play the default ringtone while ringing
    val logx: Boolean = true,         // CallAttributesCompat isLogExcluded (honoured on 36.1+)
) {
    companion object {
        fun from(get: (String) -> String?): ProbeOpts {
            val d = ProbeOpts()
            fun b(k: String, def: Boolean) = get(k)?.let { it == "1" || it == "true" } ?: def
            return ProbeOpts(
                fgs = get("fgs") ?: d.fgs,
                micOnAnswer = b("micOnAnswer", d.micOnAnswer),
                ui = get("ui") ?: d.ui,
                vis = get("vis") ?: d.vis,
                decline = get("decline") ?: d.decline,
                addr = get("addr") ?: d.addr,
                name = get("name") ?: d.name,
                meter = get("meter")?.toIntOrNull() ?: d.meter,
                host = b("host", d.host),
                ring = b("ring", d.ring),
                logx = b("logx", d.logx),
            )
        }
        fun from(b: Bundle?) = from { k -> b?.get(k)?.toString() }
        fun from(m: Map<*, *>?) = from { k -> m?.get(k)?.toString() }
    }
}

class ProbeCall(val id: String, val incoming: Boolean, val opts: ProbeOpts, val notifId: Int) {
    val reportedAt: Long = SystemClock.elapsedRealtime()
    var scope: CallControlScope? = null
    // Last list Telecom sent on availableEndpoints; requestEndpointChange takes one of these.
    var endpoints: List<CallEndpointCompat> = emptyList()
    var answered = false
    var ended = false
    val tag: String get() = id.take(8)
}

object ProbeCore {
    private const val TAG = "TCPROBE"
    lateinit var app: Application
    val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var manager: CallsManager? = null
    var path = "none"
    val calls = LinkedHashMap<String, ProbeCall>()
    private val sinks = LinkedHashSet<(String) -> Unit>()
    private var started = 0
    val visible: Boolean get() = started > 0
    private var ringtone: Ringtone? = null
    private var nextNotif = 7100

    fun init(a: Application) {
        app = a
        a.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(x: Activity) { started++; log("VISIBLE+ ${x.javaClass.simpleName} started=$started") }
            override fun onActivityStopped(x: Activity) { started--; log("VISIBLE- ${x.javaClass.simpleName} started=$started") }
            override fun onActivityCreated(x: Activity, b: Bundle?) {}
            override fun onActivityResumed(x: Activity) {}
            override fun onActivityPaused(x: Activity) {}
            override fun onActivitySaveInstanceState(x: Activity, b: Bundle) {}
            override fun onActivityDestroyed(x: Activity) {}
        })
        Notifs.channels(a)
        log("INIT pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT} sdkFull=${sdkFull()} ${Build.MANUFACTURER} ${Build.MODEL} sinceProcessStart=${sinceStart()}ms ${bg()}")
        register(a.getSharedPreferences("probe", Context.MODE_PRIVATE).getString("path", "legacy") ?: "legacy")
    }

    fun sinceStart(): Long = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()

    private fun sdkFull(): String =
        try { Build.VERSION::class.java.getField("SDK_INT_FULL").get(null).toString() } catch (e: Throwable) { "n/a" }

    fun log(s: String) {
        Log.i(TAG, s)
        val line = "log:$s"
        mainHandler.post { sinks.toList().forEach { it(line) } }
    }

    private fun event(e: String) {
        Log.i(TAG, "EVENT $e")
        mainHandler.post { sinks.toList().forEach { it(e) } }
    }

    fun addSink(f: (String) -> Unit) { sinks.add(f) }
    fun removeSink(f: (String) -> Unit) { sinks.remove(f) }

    fun bg(): String {
        val ri = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(ri)
        val bucket = (app.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager).appStandbyBucket
        return "importance=${ri.importance} bucket=$bucket"
    }

    private val am get() = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val locked get() = (app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    fun state(): String {
        val comm = if (Build.VERSION.SDK_INT >= 31) am.communicationDevice?.type?.toString() ?: "none" else "n/a"
        val cs = calls.values.joinToString(",") { "${it.tag}:${if (it.answered) "answered" else "ringing"}" }
        return "path=$path visible=$visible locked=$locked calls=[$cs] ${bg()} audio[mode=${am.mode} speaker=${am.isSpeakerphoneOn} micMute=${am.isMicrophoneMute} comm=$comm]"
    }

    fun register(p: String) {
        if (calls.isNotEmpty()) { log("REGISTER refused: live calls"); return }
        val m = manager ?: CallsManager(app).also { manager = it }
        // core-telecom clamps the level to [33, current SDK]; the ConnectionService
        // path runs when the current SDK is at most the level.
        val level = if (p == "transactional") 33 else Int.MAX_VALUE
        try {
            m.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE, level)
            path = p
            app.getSharedPreferences("probe", Context.MODE_PRIVATE).edit().putString("path", p).apply()
            log("REGISTER path=$p backwardsCompatSdkLevel=$level sdk=${Build.VERSION.SDK_INT}")
        } catch (e: Throwable) {
            log("REGISTER FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun reportIncoming(id: String, o: ProbeOpts, via: String) {
        if (calls.isNotEmpty()) { log("REPORT ${id.take(8)} busy via=$via"); return }
        val c = ProbeCall(id, true, o, nextNotif++)
        calls[id] = c
        log("REPORT incoming ${c.tag} via=$via path=$path $o visible=$visible locked=$locked ${bg()}")
        main.launch { runCall(c) }
    }

    fun startOutgoing(o: ProbeOpts): String {
        val c = ProbeCall(UUID.randomUUID().toString(), false, o, nextNotif++)
        if (calls.isNotEmpty()) { log("OUTGOING busy"); return "" }
        calls[c.id] = c
        log("OUTGOING ${c.tag} path=$path $o")
        main.launch { runCall(c) }
        return c.id
    }

    private fun ep(e: CallEndpointCompat) = "${e.type}:${e.name}"

    private suspend fun runCall(c: ProbeCall) {
        val m = manager ?: run { log("no CallsManager"); finish(c, "noManager"); return }
        val address = if (c.opts.addr == "empty") Uri.EMPTY else Uri.parse("sip:probe@invalid")
        val attrs = CallAttributesCompat(
            "Telecom probe", address,
            if (c.incoming) CallAttributesCompat.DIRECTION_INCOMING else CallAttributesCompat.DIRECTION_OUTGOING,
            CallAttributesCompat.CALL_TYPE_AUDIO_CALL, 0, null, c.opts.logx,
        )
        try {
            m.addCall(
                attrs,
                { type -> log("onAnswer(Telecom) ${c.tag} type=$type visible=$visible"); onAnswered(c, "telecom") },
                { cause -> log("onDisconnect(Telecom) ${c.tag} code=${cause.code} reason=${cause.reason}"); finish(c, "telecom code=${cause.code}") },
                { log("onSetActive(Telecom) ${c.tag}") },
                { log("onSetInactive(Telecom) ${c.tag}") },
            ) {
                c.scope = this
                log("ADDED ${c.tag} +${SystemClock.elapsedRealtime() - c.reportedAt}ms incoming=${c.incoming} visible=$visible ${bg()}")
                launch { isMuted.collect { log("telecom isMuted=$it") } }
                launch { currentCallEndpoint.collect { log("telecom endpoint=${ep(it)}") } }
                launch { availableEndpoints.collect { l -> c.endpoints = l; log("telecom endpoints=${l.joinToString(",") { ep(it) }}") } }
                onAdded(c)
            }
            log("addCall returned ${c.tag}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("addCall FAILED ${c.tag} ${e.javaClass.simpleName}: ${e.message}")
            finish(c, "addCallFailed")
        }
    }

    private fun onAdded(c: ProbeCall) {
        if (c.ended) return
        if (c.incoming) {
            if (c.opts.ring) startRing()
            if (c.opts.fgs == "none") Notifs.post(app, c, true) else startService(c, "ring")
            if (c.opts.ui == "direct") {
                tryStartActivity(Intent(app, IncomingCallActivity::class.java).putExtra(EXTRA_ID, c.id), "incoming UI (direct)")
            }
        } else {
            startService(c, "ongoing")
            event("started:${c.id}")
        }
    }

    private fun startService(c: ProbeCall, kind: String) {
        val i = Intent(app, ProbeCallService::class.java).putExtra(EXTRA_ID, c.id).putExtra("kind", kind)
        try {
            app.startForegroundService(i)
            log("startForegroundService($kind) called visible=$visible")
        } catch (e: Exception) {
            log("startForegroundService($kind) FAILED ${e.javaClass.simpleName}: ${e.message}")
            Notifs.post(app, c, kind == "ring")
        }
    }

    fun tryStartActivity(i: Intent, what: String) {
        try {
            app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            log("startActivity($what) called visible=$visible locked=$locked")
        } catch (e: Exception) {
            log("startActivity($what) FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun onAnswered(c: ProbeCall, via: String) {
        if (c.answered || c.ended) return
        c.answered = true
        stopRing()
        log("ANSWERED ${c.tag} via=$via visible=$visible locked=$locked ${bg()}")
        val svc = ProbeCallService.instance
        when {
            svc != null -> svc.promote(c, "ongoing")
            c.opts.fgs != "none" -> startService(c, "ongoing") // e.g. the ring-time start was refused
            else -> Notifs.post(app, c, false)
        }
        event("answered:${c.id}")
        if (via == "telecom" && c.opts.host) {
            tryStartActivity(Intent(app, MainActivity::class.java).setAction(ACTION_HOST_ACCEPT).putExtra(EXTRA_ID, c.id), "host after Telecom answer")
        }
        if (c.opts.meter > 0) MicMeter.run(app, c.tag, c.opts.meter)
    }

    fun answer(id: String, via: String) {
        val c = calls[id] ?: run { log("ANSWER unknown ${id.take(8)} via=$via"); return }
        main.launch {
            val s = c.scope ?: run { log("ANSWER ${c.tag} before ADDED via=$via"); return@launch }
            val r = s.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL)
            log("answer() ${c.tag} via=$via -> $r")
            if (r is CallControlResult.Success) onAnswered(c, via)
        }
    }

    fun connected(id: String) {
        val c = calls[id] ?: return
        main.launch {
            val r = c.scope?.setActive()
            log("setActive() ${c.tag} -> $r")
        }
    }

    fun end(id: String, code: Int, via: String) {
        val c = calls[id] ?: run { log("END unknown ${id.take(8)} via=$via"); return }
        main.launch {
            val s = c.scope
            if (s != null) {
                val r = s.disconnect(DisconnectCause(code))
                log("disconnect($code) ${c.tag} via=$via -> $r")
            }
            finish(c, "local code=$code via=$via")
        }
    }

    fun speaker(id: String, on: Boolean) {
        val c = calls[id] ?: run { log("SPEAKER unknown ${id.take(8)}"); return }
        main.launch {
            val s = c.scope ?: run { log("SPEAKER ${c.tag} before ADDED"); return@launch }
            val want = if (on) CallEndpointCompat.TYPE_SPEAKER else CallEndpointCompat.TYPE_EARPIECE
            val target = c.endpoints.firstOrNull { it.type == want }
                ?: run { log("SPEAKER ${c.tag} no endpoint type=$want in ${c.endpoints.joinToString(",") { ep(it) }}"); return@launch }
            val r = s.requestEndpointChange(target)
            log("requestEndpointChange(${ep(target)}) ${c.tag} -> $r")
        }
    }

    fun endAll(why: String) { calls.keys.toList().forEach { end(it, DisconnectCause.LOCAL, why) } }

    private fun finish(c: ProbeCall, why: String) {
        if (c.ended) return
        c.ended = true
        calls.remove(c.id)
        stopRing()
        MicMeter.stop()
        Notifs.cancel(app, c)
        if (calls.isEmpty()) ProbeCallService.instance?.stopNow()
        log("ENDED ${c.tag} why=$why")
        event("ended:${c.id}")
    }

    private fun startRing() {
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_RINGTONE) ?: return
            val r = RingtoneManager.getRingtone(app, uri) ?: return
            r.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
            r.play()
            ringtone = r
            log("RING start ringerMode=${am.ringerMode}")
        } catch (e: Exception) {
            log("RING FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun stopRing() {
        ringtone?.stop()
        ringtone = null
    }

    fun handle(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "log" -> { log(call.arguments as String); result.success(null) }
            "dartReady" -> { log("DART ready sinceProcessStart=${sinceStart()}ms"); result.success(null) }
            "state" -> result.success(state())
            "register" -> { register(call.arguments as String); result.success(path) }
            "incoming" -> {
                val id = UUID.randomUUID().toString()
                reportIncoming(id, ProbeOpts.from(call.arguments as? Map<*, *>), "dart")
                result.success(id)
            }
            "outgoing" -> result.success(startOutgoing(ProbeOpts.from(call.arguments as? Map<*, *>)))
            "connected" -> { connected(call.arguments as String); result.success(null) }
            "answer" -> { answer(call.arguments as String, "dart"); result.success(null) }
            "end" -> { end(call.arguments as String, DisconnectCause.LOCAL, "dart"); result.success(null) }
            "meter" -> { MicMeter.run(app, "manual", call.arguments as Int); result.success(null) }
            "speaker" -> {
                val a = call.arguments as Map<*, *>
                speaker(a["id"] as String, a["on"] as Boolean); result.success(null)
            }
            "current" -> result.success(calls.keys.firstOrNull())
            else -> result.notImplemented()
        }
    }
}
