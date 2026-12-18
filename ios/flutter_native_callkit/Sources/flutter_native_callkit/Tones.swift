//
// @file        Tones.swift
// @description Ringback and busy tones on the call's audio session (design §6.3): AVAudioPlayer only, never a
//              session change (I-8). A bundle sound named in Info.plist (RingbackSound / BusySound) or a
//              generated 425 Hz tone (ringback 1 s on / 4 s off, busy 0.5 s on / 0.5 s off).
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18
//
// @functions
//  - TonePlayer.play(_:) / stop(): one tone at a time, looping until stopped
//  - ToneSynth.wav(frequency:on:off:): a 16-bit mono PCM WAV in memory
//

import AVFoundation
import Foundation

final class TonePlayer: TonePort {
    private let config: NativeCallKitConfiguration
    private var player: AVAudioPlayer?

    init(config: NativeCallKitConfiguration) {
        self.config = config
    }

    func play(_ tone: CallTone) {
        stop()
        do {
            let p = try makePlayer(tone)
            p.numberOfLoops = -1
            p.prepareToPlay()
            p.play()
            player = p
        } catch {
            Log.error("tone \(tone.rawValue) failed: \(CallKitErrors.describe(error))")
        }
    }

    func stop() {
        player?.stop()
        player = nil
    }

    private func makePlayer(_ tone: CallTone) throws -> AVAudioPlayer {
        let name: String?
        switch tone {
        case .ringback: name = config.ringbackSound
        case .busy: name = config.busySound
        }
        if let name, let url = Bundle.main.url(forResource: name, withExtension: nil) {
            return try AVAudioPlayer(contentsOf: url)
        }
        switch tone {
        case .ringback: return try AVAudioPlayer(data: ToneSynth.wav(frequency: 425, on: 1, off: 4))
        case .busy: return try AVAudioPlayer(data: ToneSynth.wav(frequency: 425, on: 0.5, off: 0.5))
        }
    }
}

enum ToneSynth {
    static let sampleRate = 16_000

    static func wav(frequency: Double, on: Double, off: Double) -> Data {
        let onSamples = Int(on * Double(sampleRate))
        let total = onSamples + Int(off * Double(sampleRate))
        let ramp = sampleRate / 100 // 10 ms fade in and out, no clicks
        var pcm = Data(capacity: total * 2)
        for i in 0..<total {
            var value: Double = 0
            if i < onSamples {
                let fade = min(1, Double(min(i, onSamples - 1 - i)) / Double(ramp))
                value = sin(2 * .pi * frequency * Double(i) / Double(sampleRate)) * 0.4 * fade
            }
            var s = Int16(value * Double(Int16.max)).littleEndian
            withUnsafeBytes(of: &s) { pcm.append(contentsOf: $0) }
        }
        var header = Data()
        func u32(_ v: UInt32) { var x = v.littleEndian; withUnsafeBytes(of: &x) { header.append(contentsOf: $0) } }
        func u16(_ v: UInt16) { var x = v.littleEndian; withUnsafeBytes(of: &x) { header.append(contentsOf: $0) } }
        header.append(contentsOf: Array("RIFF".utf8))
        u32(UInt32(36 + pcm.count))
        header.append(contentsOf: Array("WAVEfmt ".utf8))
        u32(16)
        u16(1)
        u16(1)
        u32(UInt32(sampleRate))
        u32(UInt32(sampleRate * 2))
        u16(2)
        u16(16)
        header.append(contentsOf: Array("data".utf8))
        u32(UInt32(pcm.count))
        return header + pcm
    }
}
