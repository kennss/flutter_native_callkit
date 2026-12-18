//
// @file        NativeCallKitPlugin.swift
// @description The Flutter side of the iOS plugin: one instance per engine, one method channel and one
//              event channel. Arguments are checked here; every call is answered exactly once, on the main
//              thread. The work runs on the process-wide CallKitCore queue.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18 (design 7th: label / extra out of the limits and malformed arguments are invalidArgument)
//
// @functions
//  - NativeCallKitPlugin.register(with:): channels for one engine
//  - NativeCallKitPlugin.handle(_:result:): the methods of Docs/PROTOCOL.md §2
//  - NativeCallKitPlugin.onListen / onCancel: attach this engine to the EventHub
//  - OnceReply: a reply that runs once and on the main thread
//

import Flutter
import Foundation
import UIKit

/// Answers a method call once, on the main thread.
final class OnceReply {
    private var result: FlutterResult?
    private let lock = NSLock()

    init(_ result: @escaping FlutterResult) {
        self.result = result
    }

    func callAsFunction(_ outcome: Result<Any?, CallKitFailure>) {
        lock.lock()
        let r = result
        result = nil
        lock.unlock()
        guard let r else {
            assertionFailure("a method call was answered twice")
            return
        }
        let value: Any?
        switch outcome {
        case .success(let v): value = v
        case .failure(let f): value = FlutterError(code: f.code, message: f.message, details: nil)
        }
        if Thread.isMainThread {
            r(value)
        } else {
            DispatchQueue.main.async { r(value) }
        }
    }
}

public final class NativeCallKitPlugin: NSObject, FlutterPlugin, FlutterStreamHandler {
    private let key = UUID()

    public static func register(with registrar: FlutterPluginRegistrar) {
        let instance = NativeCallKitPlugin()
        let methods = FlutterMethodChannel(name: "flutter_native_callkit/methods", binaryMessenger: registrar.messenger())
        let events = FlutterEventChannel(name: "flutter_native_callkit/events", binaryMessenger: registrar.messenger())
        registrar.addMethodCallDelegate(instance, channel: methods)
        events.setStreamHandler(instance)
        registrar.publish(instance)
    }

    public func detachFromEngine(for registrar: FlutterPluginRegistrar) {
        guard let core = CallKitCore.shared else { return }
        let key = self.key
        core.queue.async { core.controller.hub.forget(key) }
    }

    public func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        guard let core = CallKitCore.shared else {
            return FlutterError(code: "failed", message: "NativeCallKit.start was not called", details: nil)
        }
        let key = self.key
        core.queue.async { core.controller.hub.attach(key) { events($0) } }
        return nil
    }

    public func onCancel(withArguments arguments: Any?) -> FlutterError? {
        guard let core = CallKitCore.shared else { return nil }
        let key = self.key
        core.queue.async { core.controller.hub.detach(key) }
        return nil
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let reply = OnceReply(result)
        switch call.method {
        case "canUseFullScreenIntent", "openFullScreenIntentSettings", "showIncomingScreen":
            reply(.failure(.unsupported))
            return
        default:
            break
        }
        guard let core = CallKitCore.shared else {
            reply(.failure(.failed("NativeCallKit.start was not called")))
            return
        }
        let args = call.arguments as? [String: Any] ?? [:]
        let c = core.controller
        if call.method == "calls" {
            core.queue.async { reply(.success(c.calls())) }
            return
        }
        if call.method == "voipToken" {
            core.queue.async { reply(.success(c.hub.voipToken)) }
            return
        }
        guard let id = args["id"] as? String, CallIds.isValid(id) else {
            reply(call.method.isKnownMethod ? .failure(.invalidId) : .failure(.failed("unknown method")))
            return
        }
        switch call.method {
        case "reportIncoming":
            guard let extra = Self.stringMap(args["extra"]), CallIds.isValidExtra(extra) else {
                reply(.failure(.invalidArgument))
                return
            }
            core.queue.async { c.reportIncoming(id: id, extra: extra, reply: reply.callAsFunction) }
        case "startOutgoing":
            let label = args["label"] as? String
            if let label, !CallIds.isValidLabel(label) {
                reply(.failure(.invalidArgument))
                return
            }
            core.queue.async { c.startOutgoing(id: id, label: label, reply: reply.callAsFunction) }
        case "reportConnecting":
            core.queue.async { c.reportConnecting(id: id, reply: reply.callAsFunction) }
        case "reportConnected":
            core.queue.async { c.reportConnected(id: id, reply: reply.callAsFunction) }
        case "updateLabel":
            guard let label = args["label"] as? String, CallIds.isValidLabel(label) else {
                reply(.failure(.invalidArgument))
                return
            }
            core.queue.async { c.updateLabel(id: id, label: label, reply: reply.callAsFunction) }
        case "answer":
            core.queue.async { c.answer(id: id, reply: reply.callAsFunction) }
        case "setMuted":
            guard let muted = args["muted"] as? Bool else {
                reply(.failure(.invalidArgument))
                return
            }
            core.queue.async { c.setMuted(id: id, muted: muted, reply: reply.callAsFunction) }
        case "setSpeaker":
            guard let on = args["on"] as? Bool else {
                reply(.failure(.invalidArgument))
                return
            }
            core.queue.async { c.setSpeaker(id: id, on: on, reply: reply.callAsFunction) }
        case "endCall":
            guard let raw = args["cause"] as? String, let cause = EndCause(rawValue: raw) else {
                reply(.failure(.invalidArgument))
                return
            }
            core.queue.async { c.endCall(id: id, cause: cause, reply: reply.callAsFunction) }
        case "acknowledge":
            guard let raw = args["kind"] as? String, let kind = AckKind(rawValue: raw) else {
                reply(.failure(.invalidArgument))
                return
            }
            core.queue.async { c.acknowledge(id: id, kind: kind, reply: reply.callAsFunction) }
        case "playTone":
            guard let raw = args["tone"] as? String, let tone = CallTone(rawValue: raw) else {
                reply(.failure(.invalidArgument))
                return
            }
            core.queue.async { c.playTone(id: id, tone: tone, reply: reply.callAsFunction) }
        case "stopTone":
            core.queue.async { c.stopTone(id: id, reply: reply.callAsFunction) }
        default:
            reply(.failure(.failed("unknown method")))
        }
    }

    private static func stringMap(_ value: Any?) -> [String: String]? {
        guard let value else { return [:] }
        if value is NSNull { return [:] }
        guard let dict = value as? [String: Any] else { return nil }
        var out: [String: String] = [:]
        for (k, v) in dict {
            guard let s = v as? String else { return nil }
            out[k] = s
        }
        return out
    }
}

private extension String {
    var isKnownMethod: Bool {
        ["reportIncoming", "startOutgoing", "reportConnecting", "reportConnected", "updateLabel", "answer",
         "setMuted", "setSpeaker", "endCall", "acknowledge", "playTone", "stopTone"].contains(self)
    }
}
