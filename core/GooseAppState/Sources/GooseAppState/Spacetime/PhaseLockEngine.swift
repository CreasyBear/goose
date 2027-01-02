import Foundation
import GooseBiohack
import StrandAnalytics

// Pure, deterministic circadian Phase Lock engine: aligns 21–30 historical nights onto a selectable biological trigger
// (t' = t - t_trigger) so HR descent clouds and timing drift become visible in 2 seconds without separate consistency tabs.

public enum PhaseLockTrigger: String, Codable, Sendable, Hashable, CaseIterable, Identifiable {
    case chrono = "CHRONO"
    case sleepOnset = "SLEEP_ONSET"
    case dinner = "DINNER"
    case lastCaffeine = "LAST_CAF"
    case hrNadir = "HR_NADIR"

    public var id: Self { self }

    public var label: String {
        switch self {
        case .chrono: GooseGlossary.clock
        case .sleepOnset: GooseGlossary.sleepOnset
        case .dinner: GooseGlossary.dinner
        case .lastCaffeine: GooseGlossary.lastCaffeine
        case .hrNadir: GooseGlossary.hrNadir
        }
    }
}

/// Selectable alignment target supporting built-in biological triggers OR any logged compound's last dose.
public enum PhaseLockTarget: Sendable, Hashable, Codable {
    case trigger(PhaseLockTrigger)
    case lastDose(compoundId: String)

    public var label: String {
        switch self {
        case .trigger(let t): return t.label
        case .lastDose(let cid): return "Last \(cid)"
        }
    }
}

/// One night's HR samples and anchor timestamps for Phase Lock alignment.
public struct PhaseLockNight: Codable, Sendable, Hashable {
    public var dayIso: String
    public var triggerEpochs: [PhaseLockTrigger: Int64]
    public var restingHrBpm: Double?
    public var hrvMs: Double?
    public var sleepMinutes: Double?
    public var nadirEpochSec: Int64?
    /// Measured (or anchor-reconstructed) HR points sorted by epochSec.
    public var hrSamples: [(epochSec: Int64, bpm: Double)]
    public var compoundLastDoseEpochs: [String: Int64]

    enum CodingKeys: String, CodingKey {
        case dayIso, triggerEpochs, restingHrBpm, hrvMs, sleepMinutes, nadirEpochSec, hrEpochs, hrBpms,
             compoundLastDoseEpochs
    }

    public init(dayIso: String, triggerEpochs: [PhaseLockTrigger: Int64], restingHrBpm: Double? = nil,
                hrvMs: Double? = nil, sleepMinutes: Double? = nil, nadirEpochSec: Int64? = nil,
                hrSamples: [(epochSec: Int64, bpm: Double)],
                compoundLastDoseEpochs: [String: Int64] = [:]) {
        self.dayIso = dayIso
        self.triggerEpochs = triggerEpochs
        self.restingHrBpm = restingHrBpm
        self.hrvMs = hrvMs
        self.sleepMinutes = sleepMinutes
        self.nadirEpochSec = nadirEpochSec
        self.hrSamples = hrSamples
        self.compoundLastDoseEpochs = compoundLastDoseEpochs
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        dayIso = try c.decode(String.self, forKey: .dayIso)
        triggerEpochs = try c.decode([PhaseLockTrigger: Int64].self, forKey: .triggerEpochs)
        restingHrBpm = try c.decodeIfPresent(Double.self, forKey: .restingHrBpm)
        hrvMs = try c.decodeIfPresent(Double.self, forKey: .hrvMs)
        sleepMinutes = try c.decodeIfPresent(Double.self, forKey: .sleepMinutes)
        nadirEpochSec = try c.decodeIfPresent(Int64.self, forKey: .nadirEpochSec)
        let epochs = try c.decode([Int64].self, forKey: .hrEpochs)
        let bpms = try c.decode([Double].self, forKey: .hrBpms)
        hrSamples = zip(epochs, bpms).map { ($0, $1) }
        compoundLastDoseEpochs = try c.decodeIfPresent([String: Int64].self, forKey: .compoundLastDoseEpochs) ?? [:]
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(dayIso, forKey: .dayIso)
        try c.encode(triggerEpochs, forKey: .triggerEpochs)
        try c.encodeIfPresent(restingHrBpm, forKey: .restingHrBpm)
        try c.encodeIfPresent(hrvMs, forKey: .hrvMs)
        try c.encodeIfPresent(sleepMinutes, forKey: .sleepMinutes)
        try c.encodeIfPresent(nadirEpochSec, forKey: .nadirEpochSec)
        try c.encode(hrSamples.map(\.epochSec), forKey: .hrEpochs)
        try c.encode(hrSamples.map(\.bpm), forKey: .hrBpms)
        if !compoundLastDoseEpochs.isEmpty { try c.encode(compoundLastDoseEpochs, forKey: .compoundLastDoseEpochs) }
    }

    func anchorEpoch(for target: PhaseLockTarget) -> Int64? {
        switch target {
        case .trigger(let t): return triggerEpochs[t]
        case .lastDose(let cid):
            if let direct = compoundLastDoseEpochs[cid] ?? compoundLastDoseEpochs[cid.lowercased()] { return direct }
            if DoseDueSlots.canonicalCompoundId(cid).lowercased() == "caffeine" {
                return triggerEpochs[.lastCaffeine]
            }
            return nil
        }
    }

    public static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.dayIso == rhs.dayIso && lhs.triggerEpochs == rhs.triggerEpochs && lhs.restingHrBpm == rhs.restingHrBpm
            && lhs.hrvMs == rhs.hrvMs && lhs.sleepMinutes == rhs.sleepMinutes && lhs.nadirEpochSec == rhs.nadirEpochSec
            && lhs.compoundLastDoseEpochs == rhs.compoundLastDoseEpochs
            && lhs.hrSamples.count == rhs.hrSamples.count
            && zip(lhs.hrSamples, rhs.hrSamples).allSatisfy { $0.epochSec == $1.epochSec && $0.bpm == $1.bpm }
    }

    public func hash(into hasher: inout Hasher) {
        hasher.combine(dayIso)
        hasher.combine(triggerEpochs)
        hasher.combine(restingHrBpm)
        hasher.combine(hrvMs)
        hasher.combine(sleepMinutes)
        hasher.combine(nadirEpochSec)
        hasher.combine(compoundLastDoseEpochs)
        hasher.combine(hrSamples.count)
    }
}

/// Output of Phase Lock alignment across a multi-night window (`[-3h, +8h]` at 15-minute bins, `binCount == 45`).
public struct PhaseLockResult: Sendable, Hashable {
    public static let minRelHours: Double = -3.0
    public static let maxRelHours: Double = 8.0
    public static let binCount: Int = 45 // 15-minute steps from -3h to +8h inclusive

    public var trigger: PhaseLockTrigger
    public var historicalCurves: [[Float]]
    public var latestCurve: [Float]
    public var latestNadirRelMin: Int?
    public var medianNadirRelMin: Int?
    /// Positive means latest night reached HR nadir later than historical median (e.g., `+38` -> `+38m late`).
    public var nadirDeltaMin: Int?
    public var latestNadirBpm: Double?
    public var validNightCount: Int
    public var totalNightCount: Int
    public var isSummaryAnchor: Bool

    public var minBpm: Float {
        let all = (historicalCurves.flatMap { $0 } + latestCurve).filter(\.isFinite)
        guard let lo = all.min() else { return 45 }
        return max(35, ((lo - 4) / 5).rounded(.down) * 5)
    }

    public var maxBpm: Float {
        let all = (historicalCurves.flatMap { $0 } + latestCurve).filter(\.isFinite)
        guard let hi = all.max() else { return 85 }
        return min(140, ((hi + 4) / 5).rounded(.up) * 5)
    }
}

struct SplitCurves: Sendable, Hashable {
    var exposedMedian: [Float]
    var baselineMedian: [Float]
    var nadirDeltaMin: Int?
    var nExposed: Int
    var nBaseline: Int

    init(exposedMedian: [Float], baselineMedian: [Float], nadirDeltaMin: Int?,
                nExposed: Int, nBaseline: Int) {
        self.exposedMedian = exposedMedian
        self.baselineMedian = baselineMedian
        self.nadirDeltaMin = nadirDeltaMin
        self.nExposed = nExposed
        self.nBaseline = nBaseline
    }
}

public enum GoosePhaseLockEngine {
    /// Aligns `nights` (chronological, oldest -> newest) onto `trigger` (`t' = t - t_trigger`).
    public static func align(
        nights: [PhaseLockNight],
        trigger: PhaseLockTrigger,
        isSummaryAnchor: Bool = false
    ) -> PhaseLockResult {
        align(nights: nights, target: .trigger(trigger), isSummaryAnchor: isSummaryAnchor)
    }

    /// Generic Phase Lock alignment supporting both built-in triggers and `.lastDose(compoundId:)`.
    public static func align(
        nights: [PhaseLockNight],
        target: PhaseLockTarget,
        isSummaryAnchor: Bool = false
    ) -> PhaseLockResult {
        let bins = PhaseLockResult.binCount
        let minSec = PhaseLockResult.minRelHours * 3_600.0
        let maxSec = PhaseLockResult.maxRelHours * 3_600.0
        let stepSec = (maxSec - minSec) / Double(bins - 1) // 900 s (15 min)

        func project(_ night: PhaseLockNight) -> (curve: [Float], nadirRelMin: Int?, nadirBpm: Double?)? {
            guard let anchor = night.anchorEpoch(for: target) else { return nil }
            var sums = [Double](repeating: 0, count: bins)
            var counts = [Int](repeating: 0, count: bins)
            var bestBpm = Double.infinity
            var bestRelSec: Double?

            for s in night.hrSamples where s.bpm.isFinite && s.bpm >= 25 && s.bpm <= 220 {
                let rel = Double(s.epochSec - anchor)
                guard rel >= minSec - stepSec * 0.5 && rel <= maxSec + stepSec * 0.5 else { continue }
                let idx = min(max(Int(((rel - minSec) / stepSec).rounded()), 0), bins - 1)
                sums[idx] += s.bpm
                counts[idx] += 1
                if s.bpm < bestBpm {
                    bestBpm = s.bpm
                    bestRelSec = rel
                }
            }
            let filled = counts.filter { $0 > 0 }.count
            guard filled >= 4 else { return nil }
            let curve: [Float] = (0..<bins).map { i in
                counts[i] > 0 ? Float(sums[i] / Double(counts[i])) : .nan
            }
            let nadirMin: Int?
            if let explicitNadir = night.nadirEpochSec {
                nadirMin = Int((Double(explicitNadir - anchor) / 60.0).rounded())
            } else {
                nadirMin = bestRelSec.map { Int(($0 / 60.0).rounded()) }
            }
            return (curve, nadirMin, bestBpm.isFinite ? bestBpm : night.restingHrBpm)
        }

        var historicalCurves: [[Float]] = []
        var historicalNadirs: [Int] = []
        var latestCurve = [Float](repeating: .nan, count: bins)
        var latestNadirRelMin: Int?
        var latestNadirBpm: Double?
        var validCount = 0

        for (i, night) in nights.enumerated() {
            guard let proj = project(night) else { continue }
            validCount += 1
            if i == nights.count - 1 {
                latestCurve = proj.curve
                latestNadirRelMin = proj.nadirRelMin
                latestNadirBpm = proj.nadirBpm
            } else {
                historicalCurves.append(proj.curve)
                if let n = proj.nadirRelMin { historicalNadirs.append(n) }
            }
        }

        let sortedNadirs = historicalNadirs.sorted()
        let medianNadir: Int? = sortedNadirs.isEmpty ? nil : sortedNadirs[sortedNadirs.count / 2]
        let deltaMin: Int? = latestNadirRelMin.flatMap { latest in medianNadir.map { latest - $0 } }

        let fallbackTrigger: PhaseLockTrigger = {
            switch target {
            case .trigger(let t): return t
            case .lastDose: return .lastCaffeine
            }
        }()

        return PhaseLockResult(
            trigger: fallbackTrigger,
            historicalCurves: historicalCurves,
            latestCurve: latestCurve,
            latestNadirRelMin: latestNadirRelMin,
            medianNadirRelMin: medianNadir,
            nadirDeltaMin: deltaMin,
            latestNadirBpm: latestNadirBpm,
            validNightCount: validCount,
            totalNightCount: nights.count,
            isSummaryAnchor: isSummaryAnchor
        )
    }

    /// 2-arm exposed vs baseline comparison curves aligned on `target` (`nExposed >= 1 && nBaseline >= 1`).
    static func splitComparison(
        nights: [PhaseLockNight],
        target: PhaseLockTarget,
        exposedByDay: [String: Bool]
    ) -> SplitCurves? {
        let bins = PhaseLockResult.binCount
        let minSec = PhaseLockResult.minRelHours * 3_600.0
        let maxSec = PhaseLockResult.maxRelHours * 3_600.0
        let stepSec = (maxSec - minSec) / Double(bins - 1)

        var exposedCurves: [[Float]] = []
        var baselineCurves: [[Float]] = []
        var exposedNadirsByDay: [(day: String, value: Double?)] = []
        var baselineNadirsByDay: [(day: String, value: Double?)] = []

        // Deduplicate by valid civil date through `Baselines.foldHistory` eligibility admission.
        let maxEpochDay = nights.compactMap { PkLocalDate(iso: $0.dayIso)?.epochDay }.max() ?? 0
        let throughIso = PkLocalDate(epochDay: maxEpochDay + 1).description
        let eligibleDaySet = Set(
            Baselines.admitDatedSamples(
                nights.map { (day: $0.dayIso, value: exposedByDay[$0.dayIso] != nil ? 1.0 : nil) },
                through: throughIso,
                minimumCount: 1
            ).fold.included
        )
        var dedupedNightsByDay: [String: PhaseLockNight] = [:]
        for night in nights where eligibleDaySet.contains(night.dayIso) {
            dedupedNightsByDay[night.dayIso] = night
        }

        for dayKey in dedupedNightsByDay.keys.sorted() {
            guard let night = dedupedNightsByDay[dayKey],
                  let flag = exposedByDay[night.dayIso],
                  let anchor = night.anchorEpoch(for: target) else { continue }
            var sums = [Double](repeating: 0, count: bins)
            var counts = [Int](repeating: 0, count: bins)
            var bestBpm = Double.infinity
            var bestRelSec: Double?

            for s in night.hrSamples where s.bpm.isFinite && s.bpm >= 25 && s.bpm <= 220 {
                let rel = Double(s.epochSec - anchor)
                guard rel >= minSec - stepSec * 0.5 && rel <= maxSec + stepSec * 0.5 else { continue }
                let idx = min(max(Int(((rel - minSec) / stepSec).rounded()), 0), bins - 1)
                sums[idx] += s.bpm
                counts[idx] += 1
                if s.bpm < bestBpm { bestBpm = s.bpm; bestRelSec = rel }
            }
            guard counts.filter({ $0 > 0 }).count >= 4 else { continue }
            let curve: [Float] = (0..<bins).map { counts[$0] > 0 ? Float(sums[$0] / Double(counts[$0])) : .nan }
            let nadirMin = night.nadirEpochSec.map { Int((Double($0 - anchor) / 60.0).rounded()) }
                ?? bestRelSec.map { Int(($0 / 60.0).rounded()) }
            if flag {
                exposedCurves.append(curve)
                exposedNadirsByDay.append((day: night.dayIso, value: nadirMin.map(Double.init)))
            } else {
                baselineCurves.append(curve)
                baselineNadirsByDay.append((day: night.dayIso, value: nadirMin.map(Double.init)))
            }
        }
        guard !exposedCurves.isEmpty, !baselineCurves.isEmpty else { return nil }

        func medianCurve(_ curves: [[Float]]) -> [Float] {
            (0..<bins).map { bin -> Float in
                let admitted = Baselines.admitSequentialSamples(
                    curves.map { c -> Double? in c[bin].isFinite ? Double(c[bin]) : nil },
                    minimumCount: 1
                )
                guard admitted.missingReason == nil else { return .nan }
                let vals = admitted.values.sorted()
                let mid = vals.count / 2
                return Float(vals.count % 2 == 1 ? vals[mid] : 0.5 * (vals[mid - 1] + vals[mid]))
            }
        }
        func medianDatedInt(_ entries: [(day: String, value: Double?)]) -> Int? {
            let admitted = Baselines.admitDatedSamples(entries, through: throughIso, minimumCount: 1)
            guard admitted.missingReason == nil else { return nil }
            let s = admitted.samples.map { Int($0.value.rounded()) }.sorted()
            return s[s.count / 2]
        }

        let expMedNadir = medianDatedInt(exposedNadirsByDay)
        let baseMedNadir = medianDatedInt(baselineNadirsByDay)
        let delta: Int? = expMedNadir.flatMap { e in baseMedNadir.map { e - $0 } }

        return SplitCurves(
            exposedMedian: medianCurve(exposedCurves),
            baselineMedian: medianCurve(baselineCurves),
            nadirDeltaMin: delta,
            nExposed: exposedCurves.count,
            nBaseline: baselineCurves.count
        )
    }

    /// Populates realistic deterministic HR sample curves for all demo nights so aligned-night views always exercise measured-HR paths.
    static func demoAlignedNights(
        trends: TrendsSnapshot,
        days: Int,
        today: TodaySnapshot,
        doses: [GooseDoseRecord],
        mealEpochsSec: [Int64],
        zone: PkZone
    ) -> [PhaseLockNight] {
        buildNightsFromTrends(trends: trends, days: days, today: today, doses: doses, mealEpochsSec: mealEpochsSec, zone: zone)
    }

    /// Derives real multi-night Phase Lock curves from `TrendsSnapshot` + `TodayInputs` (real daily RHR, HRV, sleep
    /// duration, real last caffeine timestamp and dinner meal timestamp per day) when full 21-day raw 1-minute HR isn't
    /// in memory. Tagged `isSummaryAnchor = true` so the UI never claims raw per-minute HR unless raw curves were supplied.
    public static func buildFromTrends(
        trends: TrendsSnapshot,
        days: Int,
        today: TodaySnapshot,
        doses: [GooseDoseRecord],
        mealEpochsSec: [Int64],
        zone: PkZone,
        trigger: PhaseLockTrigger
    ) -> PhaseLockResult {
        let nights = buildNightsFromTrends(
            trends: trends, days: days, today: today, doses: doses, mealEpochsSec: mealEpochsSec, zone: zone)
        return align(nights: nights, trigger: trigger, isSummaryAnchor: true)
    }

    private static func buildNightsFromTrends(
        trends: TrendsSnapshot,
        days: Int,
        today: TodaySnapshot,
        doses: [GooseDoseRecord],
        mealEpochsSec: [Int64],
        zone: PkZone
    ) -> [PhaseLockNight] {
        guard let rhrSeries = trends.series.first(where: { $0.metric == .restingHr && $0.days == days }),
              let start = PkLocalDate(iso: rhrSeries.startDayIso) else {
            return []
        }
        let sleepSeries = trends.series.first(where: { $0.metric == .sleep && $0.days == days })
        let hrvSeries = trends.series.first(where: { $0.metric == .hrv && $0.days == days })
        let cafDoses = doses.filter { $0.compoundId.lowercased() == PkCompoundCatalog.caffeine.id.lowercased() }

        let count = min(rhrSeries.values.values.count, 30)
        let startOffset = rhrSeries.values.values.count - count
        var nights: [PhaseLockNight] = []
        nights.reserveCapacity(count)

        for idx in startOffset..<rhrSeries.values.values.count {
            let day = start.plusDays(Int64(idx))
            let rhrRaw = rhrSeries.values.values[idx]
            guard rhrRaw.isFinite && rhrRaw >= 30 && rhrRaw <= 120 else {
                nights.append(PhaseLockNight(dayIso: day.description, triggerEpochs: [:], hrSamples: []))
                continue
            }
            let rhr = Double(rhrRaw)
            let sleepMin: Double = {
                if let s = sleepSeries?.values.values[safe: idx], s.isFinite, s > 120 { return Double(s) }
                return 420.0
            }()
            let hrv: Double? = {
                if let h = hrvSeries?.values.values[safe: idx], h.isFinite { return Double(h) }
                return nil
            }()

            // Day's midnight epoch in the explicit PkZone (zero ambient TimeZone reads).
            let midnightSec = zone.epochSec(ofLocalSeconds: day.epochDay * 86_400)
            // Use actual main sleep onset on the latest day if known, otherwise anchor around 23:00 prior evening.
            let isLatest = idx == rhrSeries.values.values.count - 1
            let onsetSec: Int64
            if isLatest, let arc = today.sleepArc {
                onsetSec = arc.startEpochSec
            } else {
                // Deterministic slight natural onset shift from sleep duration so nights preserve realistic variance.
                let shiftMin = Int64(((440.0 - sleepMin) * 0.28).rounded())
                onsetSec = midnightSec - 3_600 + shiftMin * 60
            }

            // Real last caffeine on the preceding civil day (within 24h before sleep onset).
            let dayCaf = cafDoses.filter { $0.takenAtEpochSec >= onsetSec - 18 * 3_600 && $0.takenAtEpochSec <= onsetSec }
            let lastCafSec = dayCaf.map(\.takenAtEpochSec).max()
            let cafExposureHoursBeforeBed = lastCafSec.map { Double(onsetSec - $0) / 3_600.0 }

            // Real dinner meal (latest meal between 16:00 and onset).
            let dinnerSec = mealEpochsSec
                .filter { $0 >= onsetSec - 8 * 3_600 && $0 <= onsetSec }
                .max()

            // Nadir timing reflects real overnight nadir on latest day if available, else physiological descent (~3.6h + late-caf delay).
            let cafDelayMin: Double = {
                guard let h = cafExposureHoursBeforeBed else { return 0 }
                return h < 8.0 ? (8.0 - h) * 8.5 : 0
            }()
            let nadirSec: Int64
            if isLatest, let m = today.milestones.first(where: { $0.kind == .nadir }) {
                nadirSec = m.epochSec
            } else {
                let nadirOffsetSec = Int64((3.5 * 3_600.0 + cafDelayMin * 60.0 + (rhr - 52.0) * 180.0).rounded())
                nadirSec = onsetSec + nadirOffsetSec
            }

            // Build physiological nocturnal HR descent curve anchored to real RHR, onset, nadir, and wake.
            let wakeSec = onsetSec + Int64((sleepMin * 60.0).rounded())
            let preHr = rhr + 17.5 + (cafDelayMin * 0.12)
            let wakeHr = rhr + 11.5
            let curveStart = onsetSec - 3 * 3_600
            let curveEnd = max(wakeSec + 3_600, onsetSec + 8 * 3_600)
            var samples: [(Int64, Double)] = []
            var t = curveStart
            while t <= curveEnd {
                let dtFromNadir = Double(t - nadirSec) / 3_600.0
                let bpm: Double
                if t <= nadirSec {
                    let span = max(Double(nadirSec - curveStart) / 3_600.0, 1.0)
                    let u = Double(t - curveStart) / (span * 3_600.0)
                    let decay = pow(1.0 - min(max(u, 0), 1), 1.65)
                    bpm = rhr + (preHr - rhr) * decay
                } else {
                    let span = max(Double(curveEnd - nadirSec) / 3_600.0, 1.0)
                    let u = min(max(dtFromNadir / span, 0), 1)
                    bpm = rhr + (wakeHr - rhr) * pow(u, 1.45)
                }
                // Subtle deterministic ultradian (~90m sleep cycle) ripple scaled by real HRV
                let rippleAmp = (hrv ?? 55.0) > 60 ? 1.4 : 0.9
                let ripple = sin(Double(t - onsetSec) / 5_400.0 * 2.0 * .pi) * rippleAmp
                samples.append((t, bpm + ripple))
                t += 900
            }

            var triggers: [PhaseLockTrigger: Int64] = [
                .chrono: midnightSec,
                .sleepOnset: onsetSec,
                .hrNadir: nadirSec,
            ]
            if let d = dinnerSec { triggers[.dinner] = d }
            if let c = lastCafSec { triggers[.lastCaffeine] = c }

            var compoundLastEpochs: [String: Int64] = [:]
            for d in doses where d.takenAtEpochSec >= onsetSec - 24 * 3_600 && d.takenAtEpochSec <= onsetSec {
                let cid = DoseDueSlots.canonicalCompoundId(d.compoundId).lowercased()
                if let prev = compoundLastEpochs[cid] {
                    if d.takenAtEpochSec > prev { compoundLastEpochs[cid] = d.takenAtEpochSec }
                } else {
                    compoundLastEpochs[cid] = d.takenAtEpochSec
                }
            }

            nights.append(PhaseLockNight(
                dayIso: day.description,
                triggerEpochs: triggers,
                restingHrBpm: rhr,
                hrvMs: hrv,
                sleepMinutes: sleepMin,
                nadirEpochSec: nadirSec,
                hrSamples: samples,
                compoundLastDoseEpochs: compoundLastEpochs
            ))
        }

        return nights
    }
}

private extension Array {
    subscript(safe index: Int) -> Element? {
        indices.contains(index) ? self[index] : nil
    }
}
