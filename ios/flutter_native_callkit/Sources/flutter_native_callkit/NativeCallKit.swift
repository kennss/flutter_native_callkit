//
// @file        NativeCallKit.swift
// @description The public native API for the host app (design §5, §6.1): NativeCallKit.start, the push and
//              host delegate protocols, the configuration read from Info.plist, and the process-wide core
//              that every Flutter engine of the process shares.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-19 (SnowChat P4 device test, background end: the host hook nativeCallKitEndAcknowledged —
//              the app acknowledged a call's end, or the plugin dropped it unacknowledged after 35 s; design 8th
//              L-1/L-2: PreferredSampleRate and PreferredIOBufferDuration keys; the VoIP token PushKit already holds
//              is read at start)
//
// @functions
//  - NativeCallKit.start(pushDelegate:hostDelegate:): call from application(_:didFinishLaunchingWithOptions:)
//    before it returns; creates the CXProvider and the PKPushRegistry
//  - NativeCallKitPushDelegate.nativeCallKitDecide(_:): the app reads a VoIP push (synchronous, on the plugin queue)
//  - NativeCallKitHostDelegate: audio steps for RTCAudioSession, answer, end and end-acknowledged hooks (on the
//    plugin queue); nativeCallKitEndAcknowledged has an empty default (an additive requirement)
//  - NativeCallKitConfiguration.load(from:): the Info.plist dictionary "NativeCallKit"
//  - CallKitCore: queue, store, hub, provider controller, push controller — one per process
//

import AVFoundation
import CallKit
import Foundation
import PushKit
import UIKit

/// What the app decided about a VoIP push.
public enum NativeCallKitPushDecision {
    /// Report the call [callId] (lowercase UUID) with [extra] (e.g. a push
    /// nonce; memory only, never logged).
    case report(callId: String, extra: [String: String])
    /// The push cannot become a call (device locked before first unlock,
    /// malformed payload), no event (design §6.1 rule 1): with another call
    /// live, handled as rule 3; else a fresh UUID is reported and ended at
    /// once — and nothing is reported when PushKit does not require it.
    case reportAndFail
}

public protocol NativeCallKitPushDelegate: AnyObject {
    /// Called on the plugin queue, synchronously, for every VoIP push. Do not
    /// block: no network, no keychain reads that can wait.
    func nativeCallKitDecide(_ payload: [AnyHashable: Any]) -> NativeCallKitPushDecision
}

/// An audio step the host forwards to RTCAudioSession (design §5, §6.3). The
/// plugin decides when; the host only calls through.
public enum NativeCallKitAudioStep {
    /// audioSessionDidActivate(session) and isAudioEnabled = true.
    case activate(AVAudioSession)
    /// isAudioEnabled = true only — CallKit's didActivate did not come within
    /// 2 s (the one I-8 exception, design §6.3).
    case enableWithoutActivation
    /// audioSessionDidDeactivate(session) and isAudioEnabled = false.
    case deactivate(AVAudioSession)
    /// isAudioEnabled = false only — the call was enabled without activation.
    case disableWithoutDeactivation
}

public protocol NativeCallKitHostDelegate: AnyObject {
    /// Called on the plugin queue (the CXProvider delegate queue). Must not block.
    func nativeCallKitAudio(_ step: NativeCallKitAudioStep, callId: String)
    /// An incoming call was answered (by the user or the system). A good place
    /// to begin one background task for the call. Plugin queue.
    func nativeCallKitDidAnswer(callId: String)
    /// The call ended (any cause). Plugin queue. The app has not handled the
    /// end yet: a host that keeps the process running for the app (a
    /// background task) keeps it until nativeCallKitEndAcknowledged.
    func nativeCallKitCallDidEnd(callId: String)
    /// The end of the call is settled (Docs/PROTOCOL.md §7): the app
    /// acknowledged it (acknowledge(id, ended)), or the plugin dropped it
    /// unacknowledged with its tombstone, 35 s after the end. Exactly once per
    /// call that had nativeCallKitCallDidEnd, always after it; never for an id
    /// that had no end hook. No end is settled at once — every end waits for
    /// the app or for those 35 s. Plugin queue.
    func nativeCallKitEndAcknowledged(callId: String)
}

public extension NativeCallKitHostDelegate {
    /// Empty by default, so a host written before this hook still builds; a
    /// host that holds a background task across the end implements it.
    func nativeCallKitEndAcknowledged(callId: String) {}
}

/// Read from the Info.plist dictionary "NativeCallKit" (Docs/PROTOCOL.md §6).
struct NativeCallKitConfiguration {
    var anonymousLabel: String
    var ringSeconds: TimeInterval
    var ringtoneSound: String?
    var iconTemplateImage: String?
    var ringbackSound: String?
    var busySound: String?
    /// Audio session preferences while a call holds it (hertz, seconds).
    var preferredSampleRate: Double
    var preferredIOBufferDuration: TimeInterval

    static func load(from bundle: Bundle) -> NativeCallKitConfiguration {
        let dict = bundle.object(forInfoDictionaryKey: "NativeCallKit") as? [String: Any] ?? [:]
        let appName = (bundle.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String)
            ?? (bundle.object(forInfoDictionaryKey: "CFBundleName") as? String) ?? "App"
        let seconds = (dict["RingSeconds"] as? NSNumber)?.doubleValue ?? 35
        return NativeCallKitConfiguration(
            anonymousLabel: (dict["AnonymousLabel"] as? String) ?? "\(appName) Call",
            ringSeconds: min(max(seconds, 5), 120),
            ringtoneSound: dict["RingtoneSound"] as? String,
            iconTemplateImage: dict["IconTemplateImage"] as? String,
            ringbackSound: dict["RingbackSound"] as? String,
            busySound: dict["BusySound"] as? String,
            preferredSampleRate: Self.bounded(dict["PreferredSampleRate"], default: 48_000, 8_000...48_000),
            preferredIOBufferDuration: Self.bounded(dict["PreferredIOBufferDuration"], default: 0.02, 0.002...0.1)
        )
    }

    /// A number from Info.plist inside its range; anything else is the default.
    static func bounded(_ value: Any?, default fallback: Double, _ range: ClosedRange<Double>) -> Double {
        guard let n = (value as? NSNumber)?.doubleValue, range.contains(n) else {
            if value != nil { Log.error("NativeCallKit value out of range, default used") }
            return fallback
        }
        return n
    }

    /// Fixed values (I-4): no recents, audio only, one call, generic handles.
    func providerConfiguration() -> CXProviderConfiguration {
        let c = CXProviderConfiguration()
        c.supportsVideo = false
        c.maximumCallGroups = 1
        c.maximumCallsPerCallGroup = 1
        c.supportedHandleTypes = [.generic]
        c.includesCallsInRecents = false
        if let sound = ringtoneSound { c.ringtoneSound = sound }
        if let name = iconTemplateImage, let image = UIImage(named: name) { c.iconTemplateImageData = image.pngData() }
        return c
    }
}

public enum NativeCallKit {
    /// Creates the call provider and the VoIP push registry. Call once, from
    /// application(_:didFinishLaunchingWithOptions:), before it returns —
    /// PushKit delivers a pending push right after (design §6.1).
    public static func start(pushDelegate: NativeCallKitPushDelegate, hostDelegate: NativeCallKitHostDelegate) {
        CallKitCore.start(pushDelegate: pushDelegate, hostDelegate: hostDelegate)
    }
}

/// One per process. Every Flutter engine's plugin instance talks to it.
final class CallKitCore {
    private static var instance: CallKitCore?
    private static let lock = NSLock()

    static var shared: CallKitCore? {
        lock.lock()
        defer { lock.unlock() }
        return instance
    }

    static func start(pushDelegate: NativeCallKitPushDelegate, hostDelegate: NativeCallKitHostDelegate) {
        lock.lock()
        defer { lock.unlock() }
        guard instance == nil else {
            Log.error("start called twice; ignored")
            return
        }
        StartupCheck.run(bundle: .main)
        instance = CallKitCore(pushDelegate: pushDelegate, hostDelegate: hostDelegate)
    }

    let queue = DispatchQueue(label: "com.calidalab.nativecallkit.calls")
    let controller: ProviderController
    let push: PushController
    private let providerAdapter: ProviderDelegateAdapter
    private let registry: PKPushRegistry
    private var routeObserver: NSObjectProtocol?

    private init(pushDelegate: NativeCallKitPushDelegate, hostDelegate: NativeCallKitHostDelegate) {
        let config = NativeCallKitConfiguration.load(from: .main)
        let provider = CallKitProvider(configuration: config.providerConfiguration())
        let hub = EventHub(queue: queue) { block in DispatchQueue.main.async(execute: block) }
        controller = ProviderController(
            queue: queue,
            config: config,
            hub: hub,
            provider: provider,
            callController: CallKitController(queue: queue),
            audio: SystemAudioSession(sampleRate: config.preferredSampleRate,
                                      ioBufferDuration: config.preferredIOBufferDuration),
            scheduler: QueueScheduler(queue: queue),
            tones: TonePlayer(config: config),
            now: Date.init
        )
        controller.host = hostDelegate
        push = PushController(queue: queue, controller: controller)
        push.delegate = pushDelegate
        providerAdapter = ProviderDelegateAdapter(controller: controller)
        provider.provider.setDelegate(providerAdapter, queue: queue)
        registry = PKPushRegistry(queue: queue)
        registry.delegate = push
        registry.desiredPushTypes = [.voIP]
        // A token PushKit already holds is valid now; didUpdate may not come
        // again in this process (design §8.1 L-2).
        let r = registry
        let h = hub
        queue.async {
            if let token = r.pushToken(for: .voIP) { h.setVoipToken(PushController.hex(token)) }
        }
        let q = queue
        let c = controller
        routeObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification, object: nil, queue: nil
        ) { _ in
            q.async { c.routeDidChange() }
        }
        Log.info("started")
    }
}

/// Loud errors for a host that cannot work (design §6.4, REQ-iOS-32, S-12).
enum StartupCheck {
    static func run(bundle: Bundle) {
        let modes = bundle.object(forInfoDictionaryKey: "UIBackgroundModes") as? [String] ?? []
        var missing: [String] = []
        if !modes.contains("voip") { missing.append("UIBackgroundModes voip") }
        if !modes.contains("audio") { missing.append("UIBackgroundModes audio") }
        if bundle.object(forInfoDictionaryKey: "NSMicrophoneUsageDescription") == nil {
            missing.append("NSMicrophoneUsageDescription")
        }
        guard !missing.isEmpty else { return }
        let text = "Info.plist is missing: " + missing.joined(separator: ", ") + " — calls will not work"
        Log.error(text)
        assertionFailure(text)
    }
}
