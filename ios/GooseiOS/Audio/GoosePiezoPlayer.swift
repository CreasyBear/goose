import AVFoundation
import CoreHaptics
import Foundation
import GooseAppState
import os

/// iOS player for the shared procedural piezo patches (`GooseAppState.GoosePiezoSynth`, the same PCM as Android).
///
/// Audio citizenship, matching Android's `USAGE_ASSISTANCE_SONIFICATION` without audio focus:
/// - `AVAudioSession` category `.ambient`: mixes with other audio and is silenced by the ring/silent switch.
/// - Per-patch refractory interval (`GoosePiezoPatch.minIntervalMs`); a throttled call does nothing.
/// - Haptics through `CHHapticEngine` only where the hardware supports them, and they run when sound is off.
/// Every engine failure (no audio route, Simulator, no haptics) is swallowed: a cue never throws or crashes.
///
/// An actor, so synthesis and buffer scheduling stay off the main thread and the non-Sendable engines are isolated.
actor GoosePiezoPlayer {
    static let shared = GoosePiezoPlayer()
    static let primaryPhaseClickPcm = GoosePiezoSynth.synthesizePcm16(
        .crankClick,
        custom: PiezoSynthParams(durationMs: 22, fPeakHz: 520, peakGain: 0.22)
    )
    static let comparePhaseClickPcm = GoosePiezoSynth.synthesizePcm16(.crankClick)

    private let engine = AVAudioEngine()
    private let node = AVAudioPlayerNode()
    private let format = AVAudioFormat(standardFormatWithSampleRate: Double(GoosePiezoSynth.sampleRateHz), channels: 1)
    private var audioReady = false
    private var haptics: CHHapticEngine?
    private var hapticsChecked = false
    private var lastFiredMs: [GoosePiezoPatch: Int64] = [:]
    private let epochLock = OSAllocatedUnfairLock<UInt64>(initialState: 0)

    /// Monotonic token incremented on every stop so stale queued beat tasks drop cleanly.
    nonisolated var playbackEpoch: UInt64 { epochLock.withLock { $0 } }

    @discardableResult
    nonisolated func advancePlaybackEpoch() -> UInt64 {
        epochLock.withLock { state in
            state &+= 1
            return state
        }
    }

    init() {}

    /// Plays `patch` unless it fired less than `minIntervalMs` ago. `soundEnabled` is the user's sound preference.
    /// Custom params that `isPlayable` rejects play nothing: a NaN would trap in the synth's `Float -> Int` conversions.
    func play(_ patch: GoosePiezoPatch, custom: PiezoSynthParams? = nil,
              soundEnabled: Bool, hapticsEnabled: Bool = true) {
        if let custom, !Self.isPlayable(custom) { return }
        let now = Int64(ProcessInfo.processInfo.systemUptime * 1000)
        guard GoosePiezoSynth.isRefractoryReady(lastFiredMs: lastFiredMs[patch] ?? -1, nowMs: now,
                                                minIntervalMs: patch.minIntervalMs) else { return }
        lastFiredMs[patch] = now
        if hapticsEnabled { playHaptic(patch) }
        if soundEnabled { playSound(GoosePiezoSynth.synthesizePcm16(patch, custom: custom)) }
    }

    /// Every float finite and inside what `GoosePiezoSynth` can render: pitches in (0, Nyquist], fractions and gain
    /// in 0...1. The duration needs no check, the synth clamps it to 10...350 ms.
    nonisolated static func isPlayable(_ p: PiezoSynthParams) -> Bool {
        let nyquist = Float(GoosePiezoSynth.sampleRateHz) / 2
        let pitches = [p.fStartHz, p.fPeakHz, p.fEndHz]
        let unit = [p.peakFrac, p.dutyCycle, p.formantMix, p.peakGain]
        return pitches.allSatisfy { $0.isFinite && $0 > 0 && $0 <= nyquist } && unit.allSatisfy { $0.isFinite && (0...1).contains($0) }
    }

    /// Dual-heart Phase Engine beat: primary fires a warm rounded haptic knock + lower 520 Hz tick; compare fires a
    /// crisp haptic tick + higher 780 Hz tick when `soundEnabled` is true.
    /// When `epoch` is provided, stale tasks whose epoch no longer matches `playbackEpoch` are dropped.
    @discardableResult
    func playPhaseBeat(isPrimary: Bool, soundEnabled: Bool, hapticsEnabled: Bool, epoch: UInt64? = nil) -> Bool {
        if let epoch, epoch != playbackEpoch { return false }
        if hapticsEnabled {
            let tap = Self.phaseBeatHaptic(isPrimary: isPrimary)
            playHapticEvents([(tap.intensity, tap.sharpness, 0)])
        }
        if soundEnabled {
            playSound(isPrimary ? Self.primaryPhaseClickPcm : Self.comparePhaseClickPcm)
        }
        return true
    }

    nonisolated static func phaseBeatHaptic(isPrimary: Bool) -> (intensity: Float, sharpness: Float) {
        isPrimary ? (0.72, 0.18) : (0.45, 0.85)
    }

    func stopAll() {
        _ = advancePlaybackEpoch()
        node.stop()
        haptics?.stop()
    }

    // MARK: - Audio

    private func playSound(_ pcm: [Int16]) {
        guard let format, !pcm.isEmpty, startAudio(format),
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(pcm.count)),
              let channel = buffer.floatChannelData?[0] else { return }
        buffer.frameLength = AVAudioFrameCount(pcm.count)
        for (i, s) in pcm.enumerated() { channel[i] = Float(s) / 32_768 }
        // shortcut: a new cue cuts the one still sounding (Android allows two at once); add a second node if that matters.
        node.scheduleBuffer(buffer, at: nil, options: .interrupts)
        // Unconditionally: after a route change or interruption restarted the engine, the node can still report
        // `isPlaying` while its render is stopped, and a guarded `play()` would leave every later cue silent.
        node.play()
    }

    /// Attaches once, then (re)starts the engine; a route or configuration change stops it, so this runs per cue.
    private func startAudio(_ format: AVAudioFormat) -> Bool {
        if !audioReady {
            #if os(iOS)
            do {
                try AVAudioSession.sharedInstance().setCategory(.ambient)
                try AVAudioSession.sharedInstance().setActive(true)
            } catch {
                return false
            }
            #endif
            engine.attach(node)
            engine.connect(node, to: engine.mainMixerNode, format: format) // the mixer resamples 22,050 Hz
            audioReady = true
        }
        if engine.isRunning { return true }
        do {
            try engine.start()
            return true
        } catch {
            return false
        }
    }

    // MARK: - Haptics

    private func playHaptic(_ patch: GoosePiezoPatch) {
        playHapticEvents(Self.taps(patch))
    }

    private func playHapticEvents(_ taps: [(intensity: Float, sharpness: Float, atSec: TimeInterval)]) {
        if !hapticsChecked {
            hapticsChecked = true
            guard CHHapticEngine.capabilitiesForHardware().supportsHaptics else { return }
            haptics = try? CHHapticEngine()
            haptics?.isAutoShutdownEnabled = true
            haptics?.playsHapticsOnly = true
        }
        guard let haptics else { return }
        do {
            try haptics.start()
            let events = taps.map { tap in
                CHHapticEvent(eventType: .hapticTransient, parameters: [
                    CHHapticEventParameter(parameterID: .hapticIntensity, value: tap.intensity),
                    CHHapticEventParameter(parameterID: .hapticSharpness, value: tap.sharpness),
                ], relativeTime: tap.atSec)
            }
            try haptics.makePlayer(with: CHHapticPattern(events: events, parameters: [])).start(atTime: CHHapticTimeImmediate)
        } catch {
            // Haptics are an accompaniment: a busy or reset engine just skips this cue.
        }
    }

    /// Android `GooseTactileEngine` compositions: click sharpness 0.8, tick 0.5, low tick / thud 0.2.
    private static func taps(_ patch: GoosePiezoPatch) -> [(intensity: Float, sharpness: Float, atSec: TimeInterval)] {
        switch patch {
        case .classicHonk: [(0.72, 0.8, 0), (0.45, 0.5, 0.035)]
        case .espressoDoubleHonk: [(0.75, 0.8, 0), (0.80, 0.8, 0.064)]
        case .sleepyMurmur: [(0.25, 0.2, 0)]
        case .unlockChirp: [(0.40, 0.5, 0), (0.55, 0.5, 0.036), (0.85, 0.8, 0.072)]
        case .crankClick: [(0.78, 0.5, 0)]
        case .offWristHonk: [(0.42, 0.2, 0)]
        case .waterPlop: [(0.34, 0.2, 0)]
        case .happyCoo: [(0.28, 0.2, 0), (0.36, 0.2, 0.068)]
        }
    }
}
