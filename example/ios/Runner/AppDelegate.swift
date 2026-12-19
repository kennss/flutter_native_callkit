//
// @file        AppDelegate.swift
// @description Example host for flutter_native_callkit: starts the plugin before the engine (design §6.1),
//              decides VoIP pushes from a plain payload {"callId", "pushNonce"} and logs the host hooks
//              (the example links no WebRTC, so the audio steps are only logged).
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-19 (the end-acknowledged hook is logged too)
//
// @functions
//  - AppDelegate.application(_:didFinishLaunchingWithOptions:): NativeCallKit.start
//  - ExamplePushDelegate.nativeCallKitDecide(_:): report callId with the nonce, else reportAndFail
//  - ExampleHostDelegate: logs each hook with a fixed text (no ids, I-6)
//

import AVFoundation
import Flutter
import UIKit
import flutter_native_callkit
import os

final class ExamplePushDelegate: NativeCallKitPushDelegate {
    func nativeCallKitDecide(_ payload: [AnyHashable: Any]) -> NativeCallKitPushDecision {
        guard let id = payload["callId"] as? String else { return .reportAndFail }
        var extra: [String: String] = [:]
        if let nonce = payload["pushNonce"] as? String { extra["pushNonce"] = nonce }
        return .report(callId: id, extra: extra)
    }
}

final class ExampleHostDelegate: NativeCallKitHostDelegate {
    private let log = Logger(subsystem: "com.calidalab.nativecallkit.example", category: "host")

    func nativeCallKitAudio(_ step: NativeCallKitAudioStep, callId: String) {
        let name: String
        switch step {
        case .activate: name = "activate"
        case .enableWithoutActivation: name = "enableWithoutActivation"
        case .deactivate: name = "deactivate"
        case .disableWithoutDeactivation: name = "disableWithoutDeactivation"
        }
        log.log("audio step \(name, privacy: .public)")
    }

    func nativeCallKitDidAnswer(callId: String) {
        log.log("did answer")
    }

    func nativeCallKitCallDidEnd(callId: String) {
        log.log("did end")
    }

    func nativeCallKitEndAcknowledged(callId: String) {
        log.log("end acknowledged")
    }
}

@main
@objc class AppDelegate: FlutterAppDelegate, FlutterImplicitEngineDelegate {
    private let pushDelegate = ExamplePushDelegate()
    private let hostDelegate = ExampleHostDelegate()

    override func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        NativeCallKit.start(pushDelegate: pushDelegate, hostDelegate: hostDelegate)
        return super.application(application, didFinishLaunchingWithOptions: launchOptions)
    }

    func didInitializeImplicitFlutterEngine(_ engineBridge: FlutterImplicitEngineBridge) {
        GeneratedPluginRegistrant.register(with: engineBridge.pluginRegistry)
    }
}
