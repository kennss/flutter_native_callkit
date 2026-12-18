//
// @file        AudioPairing.swift
// @description The audio pairing rule of design §6.3, apart from ProviderController: which call the shared
//              audio session was handed to, and the one host step that undoes each step the host got.
//              Every .activate is undone by one .deactivate and every .enableWithoutActivation by one
//              .disableWithoutDeactivation; a link of another call is closed before a new one opens, never
//              overwritten. Runs on the CallStore queue.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18
//
// @functions
//  - AudioPairing.activated(id:session:): CallKit's didActivate (or the plugin's own session) for a call
//  - AudioPairing.enabledWithoutActivation(id:): the 2 s fallback for a call
//  - AudioPairing.sessionDeactivated(session:): CallKit's didDeactivate — closes the open link, returns its id
//  - AudioPairing.callEnded(id:ownsSession:): the end of a call whose step no didDeactivate will undo
//  - AudioPairing.closeAll(): provider reset
//  - AudioPairing.isLinked(_:): the call holds the session link now
//

import AVFoundation
import Foundation

final class AudioPairing {
    /// Which call holds the session and what the host got for it.
    private struct Link {
        let id: String
        /// The host got .activate.
        var activated: Bool
    }

    private var link: Link?
    /// Sends one step to the host (NativeCallKitHostDelegate.nativeCallKitAudio).
    private let send: (NativeCallKitAudioStep, String) -> Void
    /// The shared session, for a step that has none from CallKit.
    private let session: () -> AVAudioSession

    init(session: @escaping () -> AVAudioSession, send: @escaping (NativeCallKitAudioStep, String) -> Void) {
        self.session = session
        self.send = send
    }

    func isLinked(_ id: String) -> Bool { link?.id == id }

    /// The session is on for [id]. Returns false when the host already had
    /// .activate for it (nothing sent).
    @discardableResult
    func activated(id: String, session: AVAudioSession) -> Bool {
        if var l = link, l.id == id {
            if l.activated { return false }
            // A late didActivate after the fallback: paired too (design §6.3).
            l.activated = true
            link = l
            send(.activate(session), id)
            return true
        }
        closeOpen()
        link = Link(id: id, activated: true)
        send(.activate(session), id)
        return true
    }

    /// No didActivate within the fallback time: audio enabled without it.
    func enabledWithoutActivation(id: String) {
        guard link?.id != id else { return }
        closeOpen()
        link = Link(id: id, activated: false)
        send(.enableWithoutActivation, id)
    }

    /// CallKit turned the shared session off. It names no call, so whatever
    /// link is open closes; returns the call it belonged to.
    func sessionDeactivated(session s: AVAudioSession) -> String? {
        guard let l = link else { return nil }
        link = nil
        close(l, session: s)
        return l.id
    }

    /// A call ended. Its link closes here only when no didDeactivate will come
    /// for it: an enable CallKit never activated, or a session the plugin opened.
    func callEnded(id: String, ownsSession: Bool) {
        guard let l = link, l.id == id, ownsSession || !l.activated else { return }
        link = nil
        close(l, session: session())
    }

    func closeAll() {
        closeOpen()
    }

    private func closeOpen() {
        guard let l = link else { return }
        link = nil
        close(l, session: session())
    }

    private func close(_ l: Link, session s: AVAudioSession) {
        send(l.activated ? .deactivate(s) : .disableWithoutDeactivation, l.id)
    }
}
