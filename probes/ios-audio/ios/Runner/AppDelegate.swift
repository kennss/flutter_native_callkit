//
// @file        AppDelegate.swift
// @description Audio probe app delegate: starts ProbeCore (CallKit provider,
//              PushKit, manual WebRTC audio) before the Flutter engine, as the
//              flutter_native_callkit design does (§6.1), and wires the probe's
//              MethodChannel / EventChannel once the engine exists.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18
//
// @functions
//  - application(_:didFinishLaunchingWithOptions:): ProbeCore.start()
//  - didInitializeImplicitFlutterEngine(_:): plugin registration + probe channels
//

import Flutter
import UIKit

@main
@objc class AppDelegate: FlutterAppDelegate, FlutterImplicitEngineDelegate {
  override func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
  ) -> Bool {
    ProbeCore.shared.start()
    return super.application(application, didFinishLaunchingWithOptions: launchOptions)
  }

  func didInitializeImplicitFlutterEngine(_ engineBridge: FlutterImplicitEngineBridge) {
    GeneratedPluginRegistrant.register(with: engineBridge.pluginRegistry)
    guard let registrar = engineBridge.pluginRegistry.registrar(forPlugin: "AudioProbe") else { return }
    let methods = FlutterMethodChannel(name: "probe/native", binaryMessenger: registrar.messenger())
    methods.setMethodCallHandler { call, result in ProbeCore.shared.handle(call, result: result) }
    let events = FlutterEventChannel(name: "probe/events", binaryMessenger: registrar.messenger())
    events.setStreamHandler(ProbeCore.shared)
  }
}
