import Foundation
import GooseBiohack

// Pure, deterministic 1-hour micro-oscilloscope engine (Beat Loom + Carbon Paper + Contact Print + Phase Engine).
// Zero UI dependencies, zero ambient locale/zone reads, zero fake interpolation across signal gaps.

public enum MicroSleepStage: String, Codable, Sendable, Hashable, CaseIterable {
    case deep, rem, light, awake, unknown

    public var label: String {
        switch self {
        case .deep: "DEEP SLEEP"
        case .rem: "REM SLEEP"
        case .light: "LIGHT SLEEP"
        case .awake: "AWAKE"
        case .unknown: "UNSTAGED"
        }
    }
}

/// One measured beat-to-beat R-R interval positioned inside the 1-hour micro window.
public struct MicroRrBeat: Codable, Sendable, Hashable {
    /// Seconds from the start of the 1-hour window (`0...3600`).
    public var offsetSec: Double
    /// Measured beat-to-beat interval in milliseconds (`250...2500`).
    public var rrMs: Double
    /// Instantaneous cardiac modulation `ln(RR_i / RR_{i-1})`, clamped to `[-0.25, +0.25]` for loom plotting.
    public var deltaLogRr: Double

    public init(offsetSec: Double, rrMs: Double, deltaLogRr: Double) {
        self.offsetSec = offsetSec
        self.rrMs = rrMs
        self.deltaLogRr = deltaLogRr
    }
}

/// An explicit unobserved hole inside the micro window where no valid beats arrived (`gap > 2.5 s`).
public struct MicroSignalGap: Codable, Sendable, Hashable {
    public var startOffsetSec: Double
    public var endOffsetSec: Double

    public init(startOffsetSec: Double, endOffsetSec: Double) {
        self.startOffsetSec = startOffsetSec
        self.endOffsetSec = endOffsetSec
    }

    /// The two beats that bound an interior dropout are still measurements.
    public func contains(_ offsetSec: Double) -> Bool {
        offsetSec > startOffsetSec && offsetSec < endOffsetSec
    }
}

/// A 30-second (or contiguous merged) sleep stage epoch aligned to the 1-hour window.
public struct MicroSleepEpoch: Codable, Sendable, Hashable {
    public var offsetSec: Double
    public var durationSec: Double
    public var stage: MicroSleepStage

    public init(offsetSec: Double, durationSec: Double, stage: MicroSleepStage) {
        self.offsetSec = offsetSec
        self.durationSec = durationSec
        self.stage = stage
    }
}

/// One decaying pharmacological clearance curve sampled across the 1-hour window (`count == 61`, 1 point/min).
public struct MicroClearanceSeries: Codable, Sendable, Hashable {
    public var label: String
    public var unit: String
    public var samples: [Double]
    public var isAlcohol: Bool

    public init(label: String, unit: String, samples: [Double], isAlcohol: Bool = false) {
        self.label = label
        self.unit = unit
        self.samples = samples
        self.isAlcohol = isAlcohol
    }

    public func value(atOffsetSec offsetSec: Double, windowDurationSec: Double) -> Double? {
        guard !samples.isEmpty, windowDurationSec > 0 else { return nil }
        let frac = min(max(offsetSec / windowDurationSec, 0), 1)
        let fIdx = frac * Double(samples.count - 1)
        let lo = Int(floor(fIdx))
        let hi = min(lo + 1, samples.count - 1)
        let t = fIdx - Double(lo)
        let v = samples[lo] + (samples[hi] - samples[lo]) * t
        return v.isFinite ? v : nil
    }
}

/// One complete 1-hour night slice ready for the Beat Loom + Sleep Epochs + Clearance + Phase Engine.
public struct MicroNightTrace: Codable, Sendable, Hashable {
    public var title: String
    public var subtitle: String
    public var windowStartSec: Int64
    public var windowDurationSec: Double
    public var beats: [MicroRrBeat]
    public var gaps: [MicroSignalGap]
    public var epochs: [MicroSleepEpoch]
    public var hrPerMin: [Double?]
    public var clearance: MicroClearanceSeries?
    public var summaryRmssdMs: Double?
    public var isDemo: Bool

    public init(title: String, subtitle: String, windowStartSec: Int64, windowDurationSec: Double = 3600,
                beats: [MicroRrBeat], gaps: [MicroSignalGap], epochs: [MicroSleepEpoch], hrPerMin: [Double?],
                clearance: MicroClearanceSeries?, summaryRmssdMs: Double?, isDemo: Bool) {
        self.title = title
        self.subtitle = subtitle
        self.windowStartSec = windowStartSec
        self.windowDurationSec = windowDurationSec
        self.beats = beats
        self.gaps = gaps
        self.epochs = epochs
        self.hrPerMin = hrPerMin
        self.clearance = clearance
        self.summaryRmssdMs = summaryRmssdMs
        self.isDemo = isDemo
    }

    /// A gap at either edge of the hour can also end at an unrecorded window boundary.
    public func isSignalGap(at offsetSec: Double) -> Bool {
        gaps.contains { gap in
            if gap.contains(offsetSec) { return true }
            guard offsetSec == gap.startOffsetSec || offsetSec == gap.endOffsetSec else { return false }
            return !beats.contains { $0.offsetSec == offsetSec }
        }
    }
}

/// Exact cross-section readout rendered in the Contact Print at one scrubbed offset.
public struct MicroContactPrint: Codable, Sendable, Hashable {
    public var epochSec: Int64
    public var offsetSec: Double
    public var stage: MicroSleepStage
    public var primaryHrBpm: Double?
    public var compareHrBpm: Double?
    public var primaryRmssdMs: Double?
    public var compareRmssdMs: Double?
    public var primaryLoad: Double?
    public var primaryLoadLabel: String?
    public var primaryLoadUnit: String?
    public var compareLoad: Double?
    public var compareLoadLabel: String?
    public var compareLoadUnit: String?
    public var isNoSignalGap: Bool
}

/// One scheduled haptic/piezo pulse for the Phase Engine dual-heart polyrhythm replay.
package struct PhaseEngineBeatEvent: Codable, Sendable, Hashable {
    package var delaySec: Double
    package var isPrimary: Bool
    package var rrMs: Double

    package init(delaySec: Double, isPrimary: Bool, rrMs: Double) {
        self.delaySec = delaySec
        self.isPrimary = isPrimary
        self.rrMs = rrMs
    }
}

public enum GooseSpacetimeMicroEngine {
    public static let gapThresholdSec: Double = 2.5
    public static let defaultWindowSec: Double = 3_600

    /// Builds a `MicroNightTrace` from raw measured R-R beats (epochSec, rrMs), optional HR samples, sleep epochs,
    /// and an optional pharmacological clearance curve. Never interpolates across gaps `> 2.5 s`.
    public static func buildFromRaw(
        title: String,
        subtitle: String,
        windowStartSec: Int64,
        windowDurationSec: Double = defaultWindowSec,
        rawRr: [(epochSec: Double, rrMs: Double)],
        rawHr: [(epochSec: Int64, bpm: Double)] = [],
        epochs: [MicroSleepEpoch] = [],
        clearance: MicroClearanceSeries? = nil,
        isDemo: Bool = false
    ) -> MicroNightTrace {
        let sorted = rawRr
            .filter { $0.epochSec.isFinite && $0.rrMs.isFinite && $0.rrMs >= 250 && $0.rrMs <= 2500 }
            .sorted { $0.epochSec < $1.epochSec }

        var beats: [MicroRrBeat] = []
        beats.reserveCapacity(sorted.count)
        var gaps: [MicroSignalGap] = []
        var prevOffset: Double?
        var prevRr: Double?
        var sumSqDiff = 0.0
        var diffCount = 0

        for sample in sorted {
            let offset = sample.epochSec - Double(windowStartSec)
            guard offset >= 0 && offset < windowDurationSec else { continue }
            var dLog = 0.0
            if let pOff = prevOffset, let pRr = prevRr {
                let dt = offset - pOff
                if dt > gapThresholdSec {
                    gaps.append(MicroSignalGap(startOffsetSec: pOff, endOffsetSec: offset))
                } else {
                    dLog = min(max(log(sample.rrMs / pRr), -0.25), 0.25)
                    let diff = sample.rrMs - pRr
                    sumSqDiff += diff * diff
                    diffCount += 1
                }
            }
            beats.append(MicroRrBeat(offsetSec: offset, rrMs: sample.rrMs, deltaLogRr: dLog))
            prevOffset = offset
            prevRr = sample.rrMs
        }

        let rmssd = diffCount >= 2 ? sqrt(sumSqDiff / Double(diffCount)) : nil

        // Minute-binned HR trace (60 bins) from raw HR samples, or derived from R-R intervals where HR absent.
        let bins = max(Int((windowDurationSec / 60.0).rounded()), 1)
        var hrSums = [Double](repeating: 0, count: bins)
        var hrCounts = [Int](repeating: 0, count: bins)
        for h in rawHr where h.bpm.isFinite && h.bpm >= 25 && h.bpm <= 240 {
            let offset = Double(h.epochSec - windowStartSec)
            guard offset >= 0 && offset < windowDurationSec else { continue }
            let idx = min(max(Int(offset / 60.0), 0), bins - 1)
            hrSums[idx] += h.bpm
            hrCounts[idx] += 1
        }
        if hrCounts.allSatisfy({ $0 == 0 }) {
            for b in beats {
                let idx = min(max(Int(b.offsetSec / 60.0), 0), bins - 1)
                hrSums[idx] += 60_000.0 / b.rrMs
                hrCounts[idx] += 1
            }
        }
        let hrPerMin: [Double?] = (0..<bins).map { i in
            hrCounts[i] > 0 ? hrSums[i] / Double(hrCounts[i]) : nil
        }

        return MicroNightTrace(
            title: title,
            subtitle: subtitle,
            windowStartSec: windowStartSec,
            windowDurationSec: windowDurationSec,
            beats: beats,
            gaps: gaps,
            epochs: epochs,
            hrPerMin: hrPerMin,
            clearance: clearance,
            summaryRmssdMs: rmssd,
            isDemo: isDemo
        )
    }

    /// Evaluates the exact Contact Print cross-section at `offsetSec` across `primary` and optional Carbon Paper `compare`.
    public static func contactPrint(
        primary: MicroNightTrace,
        compare: MicroNightTrace?,
        offsetSec: Double
    ) -> MicroContactPrint {
        let clamped = min(max(offsetSec, 0), primary.windowDurationSec)
        let inGap = primary.isSignalGap(at: clamped)
        let stage = epochStage(in: primary.epochs, at: clamped)
        let pHr = inGap ? nil : localHr(in: primary, at: clamped)
        let cHr = compare.flatMap { localHr(in: $0, at: clamped) }
        let pRmssd = inGap ? nil : localRmssd(in: primary.beats, around: clamped, halfWindowSec: 45)
        let cRmssd = compare.flatMap { localRmssd(in: $0.beats, around: clamped, halfWindowSec: 45) }
        let pLoad = primary.clearance?.value(atOffsetSec: clamped, windowDurationSec: primary.windowDurationSec)
        let cLoad = compare?.clearance?.value(atOffsetSec: clamped, windowDurationSec: compare?.windowDurationSec ?? primary.windowDurationSec)

        return MicroContactPrint(
            epochSec: primary.windowStartSec + Int64(clamped.rounded()),
            offsetSec: clamped,
            stage: stage,
            primaryHrBpm: pHr,
            compareHrBpm: cHr,
            primaryRmssdMs: pRmssd,
            compareRmssdMs: cRmssd,
            primaryLoad: pLoad,
            primaryLoadLabel: primary.clearance?.label,
            primaryLoadUnit: primary.clearance?.unit,
            compareLoad: cLoad,
            compareLoadLabel: compare?.clearance?.label,
            compareLoadUnit: compare?.clearance?.unit,
            isNoSignalGap: inGap
        )
    }

    /// Builds a chronological dual-heart beat replay schedule (`<= durationSec`) starting from `offsetSec`,
    /// aligned on the first beat of each trace so coincident beats lock together and divergent beats flam.
    package static func phaseEngineSchedule(
        primary: MicroNightTrace,
        compare: MicroNightTrace?,
        startOffsetSec: Double,
        durationSec: Double = 8.0
    ) -> [PhaseEngineBeatEvent] {
        var events: [PhaseEngineBeatEvent] = []
        func appendTrace(_ trace: MicroNightTrace, isPrimary: Bool) {
            let slice = trace.beats.filter { $0.offsetSec >= startOffsetSec && $0.offsetSec <= startOffsetSec + durationSec }
            guard let first = slice.first else { return }
            let base = first.offsetSec
            for b in slice {
                let d = b.offsetSec - base
                if d >= 0 && d <= durationSec {
                    events.append(PhaseEngineBeatEvent(delaySec: d, isPrimary: isPrimary, rrMs: b.rrMs))
                }
            }
        }
        appendTrace(primary, isPrimary: true)
        if let compare { appendTrace(compare, isPrimary: false) }
        return events.sorted { a, b in
            if abs(a.delaySec - b.delaySec) < 1e-6 { return a.isPrimary && !b.isPrimary }
            return a.delaySec < b.delaySec
        }
    }

    /// Deterministic 1-hour demo pair (`02:00–03:00` Deep → REM with a real `no signal` gap at `02:46` + Nov 14 Carbon
    /// Paper comparison night with alcohol fragmentation). Tagged `isDemo = true` for honest display.
    public static func buildDemoPair(
        windowStartSec: Int64,
        doses: [GooseDoseRecord] = [],
        mealEpochsSec: [Int64] = []
    ) -> (primary: MicroNightTrace, compare: MicroNightTrace) {
        let dur = defaultWindowSec
        // Primary: healthy Deep -> REM sleep (~51 bpm, strong RSA ~78 ms RMSSD), genuine 90s gap at 02:46 (2760..2850s)
        var rawPrimary: [(Double, Double)] = []
        var t = 0.0
        var idx = 0
        while t < dur {
            if t >= 2760 && t <= 2850 {
                t = 2851.0
                continue
            }
            let frac = t / dur
            let baseRr = frac < 0.58 ? 1175.0 : 1085.0
            // Respiratory sinus arrhythmia (~0.24 Hz breath wave + subtle harmonic)
            let rsa = sin(t * 2.0 * .pi * 0.23) * 58.0 + cos(t * 2.0 * .pi * 0.09) * 24.0
            let rr = min(max(baseRr + rsa, 780), 1450)
            rawPrimary.append((Double(windowStartSec) + t, rr))
            t += rr / 1000.0
            idx += 1
        }

        // Compare: alcohol-affected night (~63 bpm, dampened RSA ~34 ms RMSSD, awake spike around 02:38 = 2280s)
        var rawCompare: [(Double, Double)] = []
        var tc = 0.0
        while tc < dur {
            let spike = exp(-pow((tc - 2280.0) / 85.0, 2.0))
            let baseRr = 955.0 - spike * 185.0
            let rsa = sin(tc * 2.0 * .pi * 0.27) * (19.0 + spike * 62.0) + sin(tc * 2.0 * .pi * 0.61) * (spike * 35.0)
            let rr = min(max(baseRr + rsa, 640), 1250)
            rawCompare.append((Double(windowStartSec) + tc, rr))
            tc += rr / 1000.0
        }

        // 30-second sleep epochs (120 epochs = 1 hour)
        let primaryEpochs: [MicroSleepEpoch] = (0..<120).map { i in
            let off = Double(i) * 30.0
            let stage: MicroSleepStage = if i < 68 { .deep }
                else if i < 74 { .light }
                else if i < 104 { .rem }
                else if i < 108 { .light }
                else { .rem }
            return MicroSleepEpoch(offsetSec: off, durationSec: 30.0, stage: stage)
        }
        let compareEpochs: [MicroSleepEpoch] = (0..<120).map { i in
            let off = Double(i) * 30.0
            let stage: MicroSleepStage = if (i >= 74 && i <= 79) || (i >= 99 && i <= 102) { .awake }
                else if i < 42 { .light }
                else if i < 64 { .deep }
                else { .light }
            return MicroSleepEpoch(offsetSec: off, durationSec: 30.0, stage: stage)
        }

        // Primary PK clearance curve: compute real caffeine tail from passed doses if any, else realistic 24 -> 14 mg tail
        let cafSpec = PkCompoundCatalog.caffeine
        let epochs61 = (0...60).map { windowStartSec + Int64($0) * 60 }
        let cafDoses = doses.filter { $0.compoundId.lowercased() == cafSpec.id.lowercased() }.compactMap { try? $0.pkInput() }
        let primaryClearanceSamples: [Double]
        if !cafDoses.isEmpty,
           let levels = try? GoosePkSampling.levels(cafSpec, cafDoses, at: epochs61, meals: mealEpochsSec).central,
           levels.contains(where: { $0 > 0.5 }) {
            primaryClearanceSamples = levels
        } else {
            primaryClearanceSamples = (0...60).map { m in 23.5 * pow(0.5, Double(m) / (5.5 * 60.0)) }
        }
        let primaryClearance = MicroClearanceSeries(label: "CAF", unit: "mg", samples: primaryClearanceSamples, isAlcohol: false)
        let compareClearance = MicroClearanceSeries(
            label: "ALC",
            unit: "%",
            samples: (0...60).map { m in max(0.026 - Double(m) * 0.00024, 0.008) },
            isAlcohol: true
        )

        let primary = buildFromRaw(
            title: "Tonight",
            subtitle: "Deep → REM · Demo",
            windowStartSec: windowStartSec,
            rawRr: rawPrimary,
            epochs: primaryEpochs,
            clearance: primaryClearance,
            isDemo: true
        )
        let compare = buildFromRaw(
            title: "Nov 14",
            subtitle: "Carbon: Nov 14 (2 drinks)",
            windowStartSec: windowStartSec,
            rawRr: rawCompare,
            epochs: compareEpochs,
            clearance: compareClearance,
            isDemo: true
        )
        return (primary, compare)
    }

    // MARK: - Helpers

    private static func epochStage(in epochs: [MicroSleepEpoch], at offsetSec: Double) -> MicroSleepStage {
        epochs.first { offsetSec >= $0.offsetSec && offsetSec < $0.offsetSec + $0.durationSec }?.stage ?? .unknown
    }

    private static func localHr(in trace: MicroNightTrace, at offsetSec: Double) -> Double? {
        guard !trace.hrPerMin.isEmpty else { return nil }
        let idx = min(max(Int(offsetSec / 60.0), 0), trace.hrPerMin.count - 1)
        if let v = trace.hrPerMin[idx], v.isFinite { return v }
        return nil
    }

    private static func localRmssd(in beats: [MicroRrBeat], around offsetSec: Double, halfWindowSec: Double) -> Double? {
        let lo = offsetSec - halfWindowSec, hi = offsetSec + halfWindowSec
        var prev: MicroRrBeat?
        var sumSq = 0.0
        var count = 0
        for b in beats where b.offsetSec >= lo && b.offsetSec <= hi {
            if let p = prev, (b.offsetSec - p.offsetSec) <= gapThresholdSec {
                let d = b.rrMs - p.rrMs
                sumSq += d * d
                count += 1
            }
            prev = b
        }
        return count >= 2 ? sqrt(sumSq / Double(count)) : nil
    }
}
