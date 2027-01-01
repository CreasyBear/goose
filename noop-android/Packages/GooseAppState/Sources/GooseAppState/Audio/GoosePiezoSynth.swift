import Foundation

// Pure-Swift port of the eight procedural piezo patches in Android `GoosePiezoSynth.kt` (22,050 Hz mono PCM16).
// Every expression keeps Kotlin's operand types and evaluation order: `Float` where Kotlin computes in `Float`, `Double`
// where Kotlin widens (`PI * i`, `phase`, `sin(2.0 * PI * ...)`), and Kotlin's `Float` transcendental functions
// (`exp`, `pow`) as `Double` calls rounded back to `Float`. `PiezoSynthParityTests.swift` pins 160 waveforms against
// Kotlin-generated goldens (`Tools/parity_cases/audio/piezo_pcm_160.json`), Int16 sample-for-sample.

/// Android `GoosePiezoPatch`. Raw values are the Kotlin enum names; cases are in Kotlin ordinal order.
public enum GoosePiezoPatch: String, CaseIterable, Sendable {
    case classicHonk = "CLASSIC_HONK"
    case espressoDoubleHonk = "ESPRESSO_DOUBLE_HONK"
    case sleepyMurmur = "SLEEPY_MURMUR"
    case unlockChirp = "UNLOCK_CHIRP"
    case crankClick = "CRANK_CLICK"
    case offWristHonk = "OFF_WRIST_HONK"
    case waterPlop = "WATER_PLOP"
    case happyCoo = "HAPPY_COO"

    /// Per-patch refractory interval (Kotlin `minIntervalMs`).
    public var minIntervalMs: Int64 {
        switch self {
        case .classicHonk: 160
        case .espressoDoubleHonk: 180
        case .sleepyMurmur: 220
        case .unlockChirp: 250
        case .crankClick: 24
        case .offWristHonk: 200
        case .waterPlop: 70
        case .happyCoo: 190
        }
    }
}

/// Android `PiezoSynthParams`, with the same defaults.
public struct PiezoSynthParams: Sendable, Hashable {
    public var durationMs: Int32 = 110
    public var fStartHz: Float = 330
    public var fPeakHz: Float = 520
    public var fEndHz: Float = 280
    public var peakFrac: Float = 0.32
    public var dutyCycle: Float = 0.42
    public var formantMix: Float = 0.18
    public var peakGain: Float = 0.22

    public init(durationMs: Int32 = 110, fStartHz: Float = 330, fPeakHz: Float = 520, fEndHz: Float = 280,
                peakFrac: Float = 0.32, dutyCycle: Float = 0.42, formantMix: Float = 0.18, peakGain: Float = 0.22) {
        self.durationMs = durationMs
        self.fStartHz = fStartHz
        self.fPeakHz = fPeakHz
        self.fEndHz = fEndHz
        self.peakFrac = peakFrac
        self.dutyCycle = dutyCycle
        self.formantMix = formantMix
        self.peakGain = peakGain
    }
}

public enum GoosePiezoSynth {
    public static let sampleRateHz: Int32 = 22_050
    private static let sr: Float = 22_050
    private static let srD: Double = 22_050

    /// Kotlin `isRefractoryReady`: `true` when never fired, the clock went backwards, or `minIntervalMs` has elapsed.
    public static func isRefractoryReady(lastFiredMs: Int64, nowMs: Int64, minIntervalMs: Int64) -> Bool {
        if lastFiredMs < 0 { return true }
        let elapsed = nowMs &- lastFiredMs
        return elapsed < 0 || elapsed >= minIntervalMs
    }

    /// Kotlin `synthesizePcm16`: the patch's waveform with the 32-sample raised-cosine edge taper applied.
    public static func synthesizePcm16(_ patch: GoosePiezoPatch, custom: PiezoSynthParams? = nil) -> [Int16] {
        var pcm: [Int16] = switch patch {
        case .classicHonk: classicHonk(custom ?? PiezoSynthParams())
        case .espressoDoubleHonk: espressoDoubleHonk(custom)
        case .sleepyMurmur: sleepyMurmur(custom)
        case .unlockChirp: unlockChirp(custom)
        case .crankClick: crankClick(custom)
        case .offWristHonk: offWristHonk(custom)
        case .waterPlop: waterPlop(custom)
        case .happyCoo: happyCoo(custom)
        }
        applyEdgeDeClick(&pcm)
        return pcm
    }

    // MARK: - Kotlin semantics

    /// Kotlin `coerceIn` (comparison order matters for NaN: it passes through).
    private static func coerce<T: Comparable>(_ x: T, _ lo: T, _ hi: T) -> T { x < lo ? lo : (x > hi ? hi : x) }
    private static func atLeast<T: Comparable>(_ x: T, _ lo: T) -> T { x < lo ? lo : x }
    /// Kotlin `Float.pow(Float)` = `Math.pow(a.toDouble(), b.toDouble()).toFloat()`.
    private static func pow(_ a: Float, _ b: Float) -> Float { Float(Foundation.pow(Double(a), Double(b))) }
    /// Kotlin `exp(Float)` = `Math.exp(x.toDouble()).toFloat()`.
    private static func exp(_ x: Float) -> Float { Float(Foundation.exp(Double(x))) }
    private static func sinF(_ x: Double) -> Float { Float(Foundation.sin(x)) }

    /// `x.roundToInt().coerceIn(-32767, 32767).toShort()`. `roundToInt` is Java `Math.round(float)`: floor(x + 0.5),
    /// exact here because `Double` holds `x + 0.5` without rounding for any `Float` below 2^29.
    private static func pcm16(_ x: Float) -> Int16 {
        precondition(!x.isNaN, "Cannot round NaN value.") // Kotlin throws IllegalArgumentException
        let r = (Double(x) + 0.5).rounded(.down)
        return Int16(coerce(r, -32767, 32767))
    }

    private static func sampleCount(_ durationMs: Int32) -> Int {
        Int(atLeast((coerce(durationMs, 10, 350) * 22_050 + 500) / 1000, 64))
    }

    /// `i.toFloat() / (n - 1).coerceAtLeast(1)`.
    private static func unit(_ i: Int, _ n: Int) -> Float { Float(i) / Float(atLeast(n - 1, 1)) }

    private static func applyEdgeDeClick(_ pcm: inout [Int16]) {
        let fade = min(32, pcm.count / 6)
        if fade <= 1 { return }
        for i in 0..<fade {
            let w: Float = 0.5 * (1 - Float(Foundation.cos(Double.pi * Double(i) / Double(fade))))
            pcm[i] = pcm16(Float(pcm[i]) * w)
            let tail = pcm.count - 1 - i
            pcm[tail] = pcm16(Float(pcm[tail]) * w)
        }
    }

    // MARK: - Patches

    private static func classicHonk(_ p: PiezoSynthParams) -> [Int16] {
        let n = sampleCount(p.durationMs)
        var out = [Int16](repeating: 0, count: n)
        let attackSamples = atLeast(Int(pcm16Round((2.5 as Float * sr) / 1000)), 8)
        let tauSec = (Float(atLeast(p.durationMs, 10)) / 1000) * 0.44
        let safeGain = p.peakGain.isFinite ? coerce(p.peakGain, 0.01, 0.45) : 0.22
        let safeDuty = p.dutyCycle.isFinite ? coerce(p.dutyCycle, 0.15, 0.85) : 0.42
        let safeFormant = p.formantMix.isFinite ? coerce(p.formantMix, 0, 0.5) : 0.18
        let safePeakFrac = p.peakFrac.isFinite ? coerce(p.peakFrac, 0.08, 0.85) : 0.32
        let fStart: Float = p.fStartHz.isFinite && p.fStartHz > 20 ? p.fStartHz : 330
        let fPeak: Float = p.fPeakHz.isFinite && p.fPeakHz > 20 ? p.fPeakHz : 520
        let fEnd: Float = p.fEndHz.isFinite && p.fEndHz > 20 ? p.fEndHz : 280
        var phase = 0.0
        for i in 0..<n {
            let u = unit(i, n)
            let tSec = Float(i) / sr
            let freq: Float
            if u < safePeakFrac {
                let k = coerce(u / safePeakFrac, 0, 1)
                freq = fStart * pow(fPeak / fStart, k)
            } else {
                let k = coerce((u - safePeakFrac) / (1 - safePeakFrac), 0, 1)
                freq = fPeak * pow(fEnd / fPeak, k)
            }
            phase = (phase + Double(freq) / srD).truncatingRemainder(dividingBy: 1.0)
            let pulse: Float = phase < Double(safeDuty) ? 1 : -1
            let formant = sinF(2.0 * Double.pi * 3.0 * phase) * (phase < Double(safeDuty) ? 1 : 0.25)
            let raw = (1 - safeFormant) * pulse + safeFormant * formant
            let attack: Float = i < attackSamples
                ? 0.5 * (1 - Float(Foundation.cos(Double.pi * Double(i) / Double(attackSamples)))) : 1
            let env = attack * exp(-tSec / tauSec)
            out[i] = pcm16(raw * env * safeGain * 32767)
        }
        return out
    }

    /// Kotlin `roundToInt()` without the Int16 clamp.
    private static func pcm16Round(_ x: Float) -> Int32 { Int32((Double(x) + 0.5).rounded(.down)) }

    private static func espressoDoubleHonk(_ custom: PiezoSynthParams?) -> [Int16] {
        let durMs = custom?.durationMs ?? 120
        let pitchScale = coerce((custom?.fPeakHz ?? 680) / 680, 0.5, 2.0)
        let duty = coerce(custom?.dutyCycle ?? 0.32, 0.15, 0.85)
        let formant = coerce(custom?.formantMix ?? 0.22, 0, 0.5)
        let gain = coerce(custom?.peakGain ?? 0.21, 0.01, 0.45)
        let n = sampleCount(durMs)
        var out = [Int16](repeating: 0, count: n)
        var phase = 0.0
        for i in 0..<n {
            let u = unit(i, n)
            let tSec = Float(i) / sr
            if u >= 0.38 && u <= 0.53 { out[i] = 0; continue }
            let isSecond = u > 0.53
            let localU: Float = !isSecond ? u / 0.38 : (u - 0.53) / 0.47
            let f0 = (!isSecond ? 410 : 460) * pitchScale
            let fPk = (!isSecond ? 640 : 720) * pitchScale
            let f1 = (!isSecond ? 390 : 360) * pitchScale
            let baseF = localU < 0.35
                ? f0 * pow(fPk / f0, localU / 0.35)
                : fPk * pow(f1 / fPk, (localU - 0.35) / 0.65)
            let fmTremor = 1 + 0.05 * sinF(2.0 * Double.pi * 28.0 * Double(tSec))
            phase = (phase + Double((baseF * fmTremor) / sr)).truncatingRemainder(dividingBy: 1.0)
            let pulse: Float = phase < Double(duty) ? 1 : -1
            let reed = sinF(2.0 * Double.pi * 3.0 * phase)
            let env = pow(atLeast(sinF(Double.pi * Double(coerce(localU, 0, 1))), 0), 0.45)
            out[i] = pcm16(((1 - formant) * pulse + formant * reed) * env * gain * 32767)
        }
        return out
    }

    private static func sleepyMurmur(_ custom: PiezoSynthParams?) -> [Int16] {
        let durMs = custom?.durationMs ?? 135
        let fScale = coerce((custom?.fStartHz ?? 195) / 195, 0.5, 2.0)
        let duty = coerce(custom?.dutyCycle ?? 0.50, 0.2, 0.8)
        let gain = coerce(custom?.peakGain ?? 0.11, 0.01, 0.16)
        let n = sampleCount(durMs)
        var out = [Int16](repeating: 0, count: n)
        var phase = 0.0
        var lpState: Float = 0
        let rcAlpha: Float = 0.23
        for i in 0..<n {
            let u = unit(i, n)
            let tSec = Float(i) / sr
            let freq = (u < 0.40
                ? 195 * pow(235 / 195, u / 0.40)
                : 235 * pow(165 / 235, (u - 0.40) / 0.60)) * fScale
            phase = (phase + Double(freq / sr)).truncatingRemainder(dividingBy: 1.0)
            let sq: Float = phase < Double(duty) ? 1 : -1
            lpState += rcAlpha * (sq - lpState)
            let purr = 0.78 + 0.22 * sinF(2.0 * Double.pi * 7.5 * Double(tSec))
            let env = atLeast(sinF(Double.pi * Double(u)), 0) * exp(-u * 1.1)
            out[i] = pcm16(lpState * purr * env * gain * 32767)
        }
        return out
    }

    private static func unlockChirp(_ custom: PiezoSynthParams?) -> [Int16] {
        let durMs = custom?.durationMs ?? 180
        let pitchScale = coerce((custom?.fStartHz ?? 523.25) / 523.25, 0.5, 2.0)
        let duty = coerce(custom?.dutyCycle ?? 0.25, 0.15, 0.85)
        let gain = coerce(custom?.peakGain ?? 0.19, 0.01, 0.45)
        let notes: [Float] = [523.25, 659.25, 783.99, 1046.50]
        let n = sampleCount(durMs)
        var out = [Int16](repeating: 0, count: n)
        var phase = 0.0
        var phase2 = 0.0
        for i in 0..<n {
            let u = Float(i) / Float(n)
            let stepIdx = u < 0.20 ? 0 : u < 0.40 ? 1 : u < 0.60 ? 2 : 3
            let stepLocalU: Float = stepIdx < 3 ? (u - Float(stepIdx) * 0.20) / 0.20 : (u - 0.60) / 0.40
            let f = notes[stepIdx] * pitchScale
            phase = (phase + Double(f / sr)).truncatingRemainder(dividingBy: 1.0)
            let p1: Float = phase < Double(duty) ? 1 : -1
            let sig: Float
            if stepIdx == 3 {
                phase2 = (phase2 + Double((f * 1.0023) / sr)).truncatingRemainder(dividingBy: 1.0)
                sig = 0.65 * p1 + 0.35 * (phase2 < Double(duty) ? 1 : -1)
            } else {
                sig = p1
            }
            let env = (1 - 0.55 * stepLocalU) * (stepLocalU < 0.06 ? stepLocalU / 0.06 : 1)
            out[i] = pcm16(sig * env * gain * 32767)
        }
        return out
    }

    private static func crankClick(_ custom: PiezoSynthParams?) -> [Int16] {
        let durMs = coerce(custom?.durationMs ?? 18, 10, 60)
        let fRes = coerce(custom?.fPeakHz ?? 780, 180, 3000)
        let gain = coerce(custom?.peakGain ?? 0.24, 0.01, 0.45)
        let n = sampleCount(durMs)
        var out = [Int16](repeating: 0, count: n)
        var lfsr: Int32 = 0x7FF1
        var phase = 0.0
        for i in 0..<n {
            let tSec = Float(i) / sr
            let lsb = lfsr & 1
            lfsr = Int32(bitPattern: UInt32(bitPattern: lfsr) >> 1)
            if lsb != 0 { lfsr ^= 0x6000 }
            let noise: Float = tSec < 0.004 ? (lsb != 0 ? 0.55 : -0.55) * exp(-tSec / 0.0014) : 0
            let chirpF: Float = tSec < 0.0025 ? 1850 - (930 * (tSec / 0.0025)) : fRes
            phase = (phase + Double(chirpF / sr)).truncatingRemainder(dividingBy: 1.0)
            let body = sinF(2.0 * Double.pi * phase) * exp(-tSec / 0.0038)
            out[i] = pcm16((noise + 0.75 * body) * gain * 32767)
        }
        return out
    }

    private static func offWristHonk(_ custom: PiezoSynthParams?) -> [Int16] {
        let durMs = custom?.durationMs ?? 170
        let pitchScale = coerce((custom?.fStartHz ?? 310) / 310, 0.5, 2.0)
        let formant = coerce(custom?.formantMix ?? 0.24, 0, 0.5)
        let gain = coerce(custom?.peakGain ?? 0.20, 0.01, 0.45)
        let n = sampleCount(durMs)
        var out = [Int16](repeating: 0, count: n)
        var phase = 0.0
        for i in 0..<n {
            let u = unit(i, n)
            if u >= 0.365 && u <= 0.447 { out[i] = 0; continue }
            let note2 = u > 0.447
            let lu: Float = !note2 ? u / 0.365 : (u - 0.447) / 0.553
            let f = (!note2 ? 310 * pow(275 / 310, lu) : 247 * pow(168 / 247, lu)) * pitchScale
            let sagDuty = coerce(0.46 - 0.24 * u, 0.15, 0.85)
            phase = (phase + Double(f / sr)).truncatingRemainder(dividingBy: 1.0)
            let pulse: Float = phase < Double(sagDuty) ? 1 : -1
            let hollow = sinF(2.0 * Double.pi * 2.0 * phase)
            let env = pow(atLeast(sinF(Double.pi * Double(coerce(lu, 0, 1))), 0), 0.4) *
                (note2 ? 1 - 0.45 * lu : 0.9)
            out[i] = pcm16(((1 - formant) * pulse + formant * hollow) * env * gain * 32767)
        }
        return out
    }

    private static func waterPlop(_ custom: PiezoSynthParams?) -> [Int16] {
        let durMs = coerce(custom?.durationMs ?? 65, 20, 120)
        let pitchScale = coerce((custom?.fStartHz ?? 420) / 420, 0.5, 2.0)
        let gain = coerce(custom?.peakGain ?? 0.18, 0.01, 0.45)
        let n = sampleCount(durMs)
        var out = [Int16](repeating: 0, count: n)
        var dropPhase = 0.0
        var bubblePhase = 0.0
        for i in 0..<n {
            let u = unit(i, n)
            var dropSample: Float = 0
            if u < 0.44 {
                let du = coerce(u / 0.44, 0, 1)
                let fDrop = 420 * pow(210 / 420, du) * pitchScale
                dropPhase = (dropPhase + Double(fDrop / sr)).truncatingRemainder(dividingBy: 1.0)
                let wave = 0.85 * sinF(2.0 * Double.pi * dropPhase) + 0.15 * sinF(4.0 * Double.pi * dropPhase)
                let env = pow(atLeast(sinF(Double.pi * Double(du)), 0), 0.55) * exp(-du * 1.4)
                dropSample = wave * env * 0.72
            }
            var bubbleSample: Float = 0
            if u >= 0.28 {
                let bu = coerce((u - 0.28) / 0.72, 0, 1)
                let fBubble = 260 * pow(680 / 260, bu) * pitchScale
                bubblePhase = (bubblePhase + Double(fBubble / sr)).truncatingRemainder(dividingBy: 1.0)
                let wave = 0.88 * sinF(2.0 * Double.pi * bubblePhase) + 0.12 * sinF(4.0 * Double.pi * bubblePhase)
                let attack: Float = bu < 0.14 ? bu / 0.14 : 1
                let env = attack * exp(-bu * 3.1)
                bubbleSample = wave * env
            }
            out[i] = pcm16((dropSample + bubbleSample) * gain * 32767)
        }
        return out
    }

    private static func happyCoo(_ custom: PiezoSynthParams?) -> [Int16] {
        let durMs = coerce(custom?.durationMs ?? 140, 40, 220)
        let pitchScale = coerce((custom?.fStartHz ?? 290) / 290, 0.5, 2.0)
        let gain = coerce(custom?.peakGain ?? 0.14, 0.01, 0.28)
        let n = sampleCount(durMs)
        var out = [Int16](repeating: 0, count: n)
        var phase = 0.0
        var lpState: Float = 0
        let rcAlpha: Float = 0.20
        for i in 0..<n {
            let u = unit(i, n)
            let tSec = Float(i) / sr
            let isSecond = u >= 0.43
            let lu = !isSecond ? coerce(u / 0.43, 0, 1) : coerce((u - 0.43) / 0.57, 0, 1)
            let baseFreq: Float = !isSecond
                ? 290 * pow(340 / 290, lu)
                : lu < 0.45
                ? 335 * pow(370 / 335, lu / 0.45)
                : 370 * pow(340 / 370, (lu - 0.45) / 0.55)
            let flutter = 0.86 + 0.14 * sinF(2.0 * Double.pi * 14.0 * Double(tSec))
            let fm = 1 + 0.014 * sinF(2.0 * Double.pi * 14.0 * Double(tSec))
            phase = (phase + Double((baseFreq * pitchScale * fm) / sr)).truncatingRemainder(dividingBy: 1.0)
            let warmWave = 0.74 * sinF(2.0 * Double.pi * phase) + 0.26 * sinF(4.0 * Double.pi * phase)
            lpState += rcAlpha * (warmWave - lpState)
            let env = pow(atLeast(sinF(Double.pi * Double(lu)), 0), 0.55)
            out[i] = pcm16(lpState * flutter * env * gain * 32767)
        }
        return out
    }
}
