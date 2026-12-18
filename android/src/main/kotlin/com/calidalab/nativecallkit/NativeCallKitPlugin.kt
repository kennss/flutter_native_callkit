/**
 * @file        NativeCallKitPlugin.kt
 * @description The Flutter side of the Android plugin: one instance per engine (the FCM background engine
 *              and the main one), one method channel and one event channel, all on the main thread. Arguments
 *              are checked here; every call is answered exactly once.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - NativeCallKitPlugin.onAttachedToEngine / onDetachedFromEngine: channels and the process core
 *  - NativeCallKitPlugin.onMethodCall(call, result): the methods of Docs/PROTOCOL.md §2
 *  - NativeCallKitPlugin.onListen / onCancel: attach this engine to the EventHub
 *  - CallIds.isValid / isValidExtra / isValidLabel: argument checks
 *  - OnceReply: a Reply that answers once
 */

package com.calidalab.nativecallkit

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.UUID

object CallIds {
    const val MAX_EXTRA_ENTRIES = 8
    const val MAX_EXTRA_KEY = 64
    const val MAX_EXTRA_VALUE = 256
    const val MAX_LABEL = 128
    private val pattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    fun isValid(id: String?): Boolean = id != null && pattern.matches(id)

    fun isValidExtra(extra: Map<String, String>): Boolean =
        extra.size <= MAX_EXTRA_ENTRIES && extra.all { (k, v) -> k.isNotEmpty() && k.length <= MAX_EXTRA_KEY && v.length <= MAX_EXTRA_VALUE }

    fun isValidLabel(label: String): Boolean = label.length <= MAX_LABEL
}

/** Answers a method call once (CONVENTIONS.md §5). */
class OnceReply(private var result: MethodChannel.Result?) : Reply {
    override fun done(value: Any?, failure: Failure?) {
        val r = result ?: error("a method call was answered twice")
        result = null
        if (failure == null) r.success(value) else r.error(failure.code, failure.message, null)
    }
}

class NativeCallKitPlugin : FlutterPlugin, MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    private val key = UUID.randomUUID()
    private var methods: MethodChannel? = null
    private var events: EventChannel? = null
    private var core: CallKitCore? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        core = CallKitCore.get(binding.applicationContext)
        methods = MethodChannel(binding.binaryMessenger, "flutter_native_callkit/methods").also { it.setMethodCallHandler(this) }
        events = EventChannel(binding.binaryMessenger, "flutter_native_callkit/events").also { it.setStreamHandler(this) }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods?.setMethodCallHandler(null)
        events?.setStreamHandler(null)
        core?.controller?.hub?.forget(key)
        methods = null
        events = null
    }

    override fun onListen(arguments: Any?, sink: EventChannel.EventSink) {
        core?.controller?.hub?.attach(key) { sink.success(it) }
    }

    override fun onCancel(arguments: Any?) {
        core?.controller?.hub?.detach(key)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val reply = OnceReply(result)
        val c = core?.controller ?: return reply.fail(Failure.failed("plugin not attached"))
        when (call.method) {
            "calls" -> return reply.ok(c.calls())
            "voipToken" -> return reply.fail(Failure.UNSUPPORTED)
            "canUseFullScreenIntent" -> return reply.ok(c.canUseFullScreenIntent())
            "openFullScreenIntentSettings" -> {
                c.openFullScreenIntentSettings()
                return reply.ok()
            }
        }
        val id = call.argument<String>("id")
        if (id == null || !CallIds.isValid(id)) {
            return reply.fail(if (call.method in KNOWN) Failure.INVALID else Failure.failed("unknown method"))
        }
        when (call.method) {
            "reportIncoming" -> {
                val extra = stringMap(call.argument<Any>("extra")) ?: return reply.fail(Failure.INVALID)
                if (!CallIds.isValidExtra(extra)) return reply.fail(Failure.INVALID)
                c.reportIncoming(id, extra, reply)
            }
            "startOutgoing" -> {
                val label = call.argument<String>("label")
                if (label != null && !CallIds.isValidLabel(label)) return reply.fail(Failure.INVALID)
                c.startOutgoing(id, label, reply)
            }
            "reportConnecting" -> c.reportConnecting(id, reply)
            "reportConnected" -> c.reportConnected(id, reply)
            "updateLabel" -> {
                val label = call.argument<String>("label")
                if (label == null || !CallIds.isValidLabel(label)) return reply.fail(Failure.INVALID)
                c.updateLabel(id, label, reply)
            }
            "answer" -> c.answer(id, reply)
            "setMuted" -> {
                val muted = call.argument<Boolean>("muted") ?: return reply.fail(Failure.INVALID)
                c.setMuted(id, muted, reply)
            }
            "setSpeaker" -> {
                val on = call.argument<Boolean>("on") ?: return reply.fail(Failure.INVALID)
                c.setSpeaker(id, on, reply)
            }
            "endCall" -> {
                val cause = EndCause.fromWire(call.argument<String>("cause")) ?: return reply.fail(Failure.INVALID)
                c.endCall(id, cause, reply)
            }
            "acknowledge" -> {
                val kind = AckKind.fromWire(call.argument<String>("kind")) ?: return reply.fail(Failure.INVALID)
                c.acknowledge(id, kind, reply)
            }
            "playTone" -> {
                val tone = CallTone.fromWire(call.argument<String>("tone")) ?: return reply.fail(Failure.INVALID)
                c.playTone(id, tone, reply)
            }
            "stopTone" -> c.stopTone(id, reply)
            "showIncomingScreen" -> c.showIncomingScreen(id, reply)
            else -> reply.fail(Failure.failed("unknown method"))
        }
    }

    private fun stringMap(value: Any?): Map<String, String>? {
        if (value == null) return emptyMap()
        if (value !is Map<*, *>) return null
        val out = LinkedHashMap<String, String>()
        for ((k, v) in value) {
            if (k !is String || v !is String) return null
            out[k] = v
        }
        return out
    }

    private companion object {
        val KNOWN = setOf(
            "reportIncoming", "startOutgoing", "reportConnecting", "reportConnected", "updateLabel", "answer",
            "setMuted", "setSpeaker", "endCall", "acknowledge", "playTone", "stopTone", "showIncomingScreen",
        )
    }
}
