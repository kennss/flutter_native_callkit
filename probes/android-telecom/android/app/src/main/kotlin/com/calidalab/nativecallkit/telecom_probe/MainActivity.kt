/**
 * @file        MainActivity.kt
 * @description Host activity of the Telecom probe (Flutter): logs how it was started
 *              (S-4: decline through the host; S-13: host after a Telecom answer)
 *              and bridges the probe/native and probe/events channels.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - MainActivity.handleIntent(intent): decline / accept-grant actions
 *  - MainActivity.configureFlutterEngine(engine): method and event channels
 */

package com.calidalab.nativecallkit.telecom_probe

import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.telecom.DisconnectCause
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private val locked get() = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    override fun onCreate(savedInstanceState: Bundle?) {
        ProbeCore.log("HOST onCreate action=${intent?.action} sinceProcessStart=${ProbeCore.sinceStart()}ms locked=$locked")
        handleIntent(intent)
        super.onCreate(savedInstanceState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        ProbeCore.log("HOST onNewIntent action=${intent.action} locked=$locked")
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        ProbeCore.log("HOST onResume locked=$locked")
    }

    private fun handleIntent(i: Intent?) {
        val id = i?.getStringExtra(EXTRA_ID) ?: return
        when (i.action) {
            ACTION_DECLINE_HOST -> {
                val tap = i.getLongExtra("tapAt", 0L)
                val since = if (tap > 0) "+${SystemClock.elapsedRealtime() - tap}ms since tap" else "(notification button)"
                ProbeCore.log("HOST decline ${id.take(8)} $since")
                ProbeCore.end(id, DisconnectCause.REJECTED, "host")
            }
            ACTION_HOST_ACCEPT -> {
                setShowWhenLocked(true)
                ProbeCore.log("HOST accept grant ${id.take(8)} locked=$locked")
            }
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        MethodChannel(messenger, "probe/native").setMethodCallHandler { call, result -> ProbeCore.handle(call, result) }
        EventChannel(messenger, "probe/events").setStreamHandler(object : EventChannel.StreamHandler {
            private var sink: ((String) -> Unit)? = null
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                val f: (String) -> Unit = { events.success(it) }
                sink = f
                ProbeCore.addSink(f)
            }
            override fun onCancel(arguments: Any?) {
                sink?.let { ProbeCore.removeSink(it) }
                sink = null
            }
        })
    }
}
