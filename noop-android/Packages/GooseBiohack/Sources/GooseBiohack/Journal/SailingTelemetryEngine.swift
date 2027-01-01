import Foundation

// `SailingTelemetryEngine.kt`: on-water sailing physiology (isometric Z1-Z2 base, anaerobic tack bursts, cardiac drift,
// sweat debt, ACWR). The report types are the store's (`Store/BiohackStoreModels.swift`); this file adds the engine.

/// One 1 Hz (or faster) heart-rate sample with an optional R-R interval.
struct HrRrSample: Sendable, Hashable {
    var timestampSec: Int64
    var bpm: Double
    var rrMs: Double?

    init(timestampSec: Int64, bpm: Double, rrMs: Double? = nil) {
        self.timestampSec = timestampSec
        self.bpm = bpm
        self.rrMs = rrMs
    }
}

/// One GPX track point synced alongside on-water HR.
struct GpxTrackPoint: Sendable, Hashable {
    var timestampSec: Int64
    var lat: Double
    var lon: Double
    var speedKnots: Double?

    init(timestampSec: Int64, lat: Double, lon: Double, speedKnots: Double? = nil) {
        self.timestampSec = timestampSec
        self.lat = lat
        self.lon = lon
        self.speedKnots = speedKnots
    }
}

extension CardiacDriftSeverity {
    public var label: String {
        switch self {
        case .low: "STABLE"
        case .moderate: "DRIFTING"
        case .high: "HIGH DRIFT"
        }
    }
}

extension AcwrBand {
    public var label: String {
        switch self {
        case .calibrating: "CALIBRATING"
        case .underload: "FRESH"
        case .sweetSpot: "OPTIMAL"
        case .caution: "HIGH LOAD"
        case .overreach: "OVERREACH"
        }
    }
}

extension SailingSessionReport {
    public var durationMinutes: Double { Double(durationSec) / 60.0 }
    public var tackBurstCount: Int { tackBursts.count }
}

enum SailingTelemetryEngine {
    private static let earthRadiusM = 6_371_000.0
    private static let metersPerNauticalMile = 1852.0
    private static let mpsToKnots = 1.9438444924406
    /// JDK 9+ `Math.toRadians(x)` is `x * DEGREES_TO_RADIANS`.
    private static let degreesToRadians = 0.017453292519943295

    /// Analyzes HR/R-R telemetry and an optional GPX track. `priorDailyLoads` are up to 27 prior days, oldest first;
    /// today's load is appended for the 7 d / 28 d ACWR.
    static func analyze(sessionId: String, title: String, hrSamples: [HrRrSample], gpxPoints: [GpxTrackPoint] = [],
                               maxHr: Int = 190, ambientTempC: Double = 24.0, sodiumMgPerLiter: Double = 900.0,
                               priorDailyLoads: [Double] = [], minBurstDurationSec: Int64 = 5,
                               burstMergeGapSec: Int64 = 10) throws -> SailingSessionReport {
        try pkRequire(hrSamples.count >= 2, "At least 2 HR samples are required to analyze a sailing session")
        let safeMaxHr = Double(min(max(maxHr, 130), 220))
        let sorted = stableSorted(hrSamples, by: \.timestampSec)
        let startedAt = sorted[0].timestampSec
        let endedAt = sorted[sorted.count - 1].timestampSec
        let durationSec = (endedAt &- startedAt).coerceAtLeast(1)

        let avgHr = average(sorted.map(\.bpm))
        let peakHr = sorted.dropFirst().reduce(sorted[0].bpm) { kotlinMax($0, $1.bpm) }

        // 1. Zone time (Z1 50-60 %, Z2 60-70 %, Z3 70-80 %, Z4 80-90 %, Z5 >= 90 %); index 0 is below Z1
        var zoneSec = [Double](repeating: 0, count: 6)
        var totalSampledSec = 0.0
        for i in sorted.indices {
            let stepSec = i + 1 < sorted.count ? Double(sorted[i + 1].timestampSec &- sorted[i].timestampSec).coerceIn(0.5, 10.0) : 1.0
            zoneSec[zoneForBpm(sorted[i].bpm, safeMaxHr)] += stepSec
            totalSampledSec += stepSec
        }
        var zoneMinutes: [Int: Double] = [:]
        for z in 1...5 { zoneMinutes[z] = zoneSec[z] / 60.0 }
        let safeTotal = totalSampledSec.coerceAtLeast(1.0)
        let isometricBasePct = ((zoneSec[1] + zoneSec[2]) / safeTotal) * 100.0
        let anaerobicPct = ((zoneSec[4] + zoneSec[5]) / safeTotal) * 100.0

        // 2. Anaerobic tack / gybe / grind bursts
        let burstThreshold = safeMaxHr * 0.80
        let bursts = detectTackBursts(sorted, burstThreshold, minBurstDurationSec, burstMergeGapSec)
        let peakBurstHr = bursts.isEmpty ? nil : bursts.dropFirst().reduce(bursts[0].peakHr) { kotlinMax($0, $1.peakHr) }

        // 3. Cardiac drift: final window vs first window at sub-burst effort
        let windowSec: Int64 = durationSec >= 7200 ? 3600 : (durationSec / 3).coerceAtLeast(60)
        let firstWindow = sorted.filter { $0.timestampSec <= startedAt &+ windowSec }
        let finalWindow = sorted.filter { $0.timestampSec >= endedAt &- windowSec }
        let firstSteady = firstWindow.filter { $0.bpm < burstThreshold }
        let finalSteady = finalWindow.filter { $0.bpm < burstThreshold }
        let firstHr = average((firstSteady.isEmpty ? firstWindow : firstSteady).map(\.bpm))
        let finalHr = average((finalSteady.isEmpty ? finalWindow : finalSteady).map(\.bpm))
        let cardiacDriftPct = firstHr > 0.0 ? ((finalHr - firstHr) / firstHr) * 100.0 : 0.0
        let driftSeverity: CardiacDriftSeverity = cardiacDriftPct >= 10.0 ? .high : (cardiacDriftPct >= 5.0 ? .moderate : .low)

        // 4. Electrolyte and hydration debt
        let durationHours = Double(durationSec) / 3600.0
        let intensityRatio = (avgHr / safeMaxHr).coerceIn(0.45, 0.95)
        let tempBonusLPerHr = (ambientTempC - 18.0).coerceAtLeast(0.0) * 0.03
        let sweatRateLPerHr = (0.55 + (intensityRatio - 0.50).coerceAtLeast(0.0) * 1.1 + tempBonusLPerHr).coerceIn(0.4, 2.2)
        let fluidLossLiters = sweatRateLPerHr * durationHours
        let sodiumLossMg = fluidLossLiters * sodiumMgPerLiter.coerceIn(400.0, 2000.0)

        // 5. Session load and ACWR (7-day acute vs 28-day chronic)
        let zoneLoad = zoneMinutes[1]! * 0.5 + zoneMinutes[2]! * 1.0 + zoneMinutes[3]! * 1.8 + zoneMinutes[4]! * 3.0 + zoneMinutes[5]! * 4.5
        let sessionLoad = zoneLoad + Double(bursts.count) * 2.5
        let allLoads = priorDailyLoads + [sessionLoad]
        let acute7d = allLoads.count >= 3 ? average(Array(allLoads.suffix(7))) : nil
        let chronic28d = allLoads.count >= 7 ? average(Array(allLoads.suffix(28))) : nil
        let acwr: Double? = if let acute7d, let chronic28d, chronic28d > 0.0 { acute7d / chronic28d } else { nil }
        let acwrBand: AcwrBand = acwr.map { $0 < 0.8 ? .underload : $0 <= 1.3 ? .sweetSpot : $0 <= 1.5 ? .caution : .overreach } ?? .calibrating

        // 6. Optional GPX distance and speed
        let (distNm, avgKnots, maxKnots) = analyzeGpx(gpxPoints)

        return SailingSessionReport(
            sessionId: sessionId, title: title, startedAtSec: startedAt, durationSec: durationSec, avgHr: avgHr, peakHr: peakHr,
            zoneMinutes: zoneMinutes, isometricZ1Z2BasePct: isometricBasePct, anaerobicZ4Z5Pct: anaerobicPct, tackBursts: bursts,
            peakBurstHr: peakBurstHr, firstWindowBaselineHr: firstHr, finalWindowBaselineHr: finalHr, cardiacDriftPct: cardiacDriftPct,
            driftSeverity: driftSeverity, estimatedFluidLossLiters: fluidLossLiters, estimatedSodiumLossMg: sodiumLossMg,
            sessionLoadScore: sessionLoad, acuteLoad7d: acute7d, chronicLoad28d: chronic28d, acwr: acwr, acwrBand: acwrBand,
            distanceNm: distNm, avgSpeedKnots: avgKnots, maxSpeedKnots: maxKnots)
    }

    private static let trkptRegex = JavaRegex(
        #"<trkpt\s+[^>]*lat=["']([^"']+)["'][^>]*lon=["']([^"']+)["'][^>]*>(.*?)</trkpt>"#, ignoreCase: true, dotAll: true)
    private static let timeRegex = JavaRegex(#"<time>([^<]+)</time>"#, ignoreCase: true)
    private static let speedRegex = JavaRegex(#"<speed>([^<]+)</speed>"#, ignoreCase: true)

    /// Minimal local GPX `<trkpt lat=".." lon="..">` reader. A point without a parseable `<time>` gets a synthetic
    /// 0, 1, 2... second; `<speed>` is m/s.
    static func parseGpxTrack(_ gpxXml: String) -> [GpxTrackPoint] {
        var out: [GpxTrackPoint] = []
        var syntheticSec: Int64 = 0
        for match in trkptRegex.findAll(gpxXml) {
            guard let lat = kotlinToDoubleOrNull(match.group(1)), let lon = kotlinToDoubleOrNull(match.group(2)) else { continue }
            let inner = match.group(3)
            let ts: Int64
            if let raw = timeRegex.find(inner)?.group(1).kotlinTrim(), let parsed = javaInstantParseEpochSecond(raw) {
                ts = parsed
            } else {
                ts = syntheticSec
                syntheticSec += 1
            }
            let speedKnots = speedRegex.find(inner).flatMap { kotlinToDoubleOrNull($0.group(1)) }.map { $0 * mpsToKnots }
            out.append(GpxTrackPoint(timestampSec: ts, lat: lat, lon: lon, speedKnots: speedKnots))
        }
        return stableSorted(out, by: \.timestampSec)
    }

    static func zoneForBpm(_ bpm: Double, _ maxHr: Double) -> Int {
        let pct = (bpm / maxHr) * 100.0
        return pct >= 90.0 ? 5 : pct >= 80.0 ? 4 : pct >= 70.0 ? 3 : pct >= 60.0 ? 2 : pct >= 50.0 ? 1 : 0
    }

    private static func detectTackBursts(_ sorted: [HrRrSample], _ threshold: Double, _ minBurstDurationSec: Int64,
                                         _ mergeGapSec: Int64) -> [TackBurstEvent] {
        var rawSegments: [[HrRrSample]] = []
        var current: [HrRrSample]?
        for sample in sorted {
            if sample.bpm >= threshold {
                current = (current ?? []) + [sample]
            } else if let seg = current, sample.timestampSec &- seg[seg.count - 1].timestampSec > mergeGapSec {
                rawSegments.append(seg)
                current = nil
            }
        }
        if let current { rawSegments.append(current) }

        return rawSegments.compactMap { seg in
            let start = seg[0].timestampSec, end = seg[seg.count - 1].timestampSec
            let dur = (end &- start).coerceAtLeast(1)
            if dur < minBurstDurationSec { return nil }
            return TackBurstEvent(startSec: start, endSec: end, durationSec: dur,
                                  peakHr: seg.dropFirst().reduce(seg[0].bpm) { kotlinMax($0, $1.bpm) }, avgHr: average(seg.map(\.bpm)))
        }
    }

    private static func analyzeGpx(_ points: [GpxTrackPoint]) -> (Double?, Double?, Double?) {
        if points.count < 2 { return (nil, nil, nil) }
        let sorted = stableSorted(points, by: \.timestampSec)
        var totalMeters = 0.0
        var speeds: [Double] = []
        for i in 1..<sorted.count {
            let prev = sorted[i - 1], curr = sorted[i]
            let distM = haversineMeters(prev.lat, prev.lon, curr.lat, curr.lon)
            totalMeters += distM
            if let explicit = curr.speedKnots {
                speeds.append(explicit)
            } else {
                let dt = Double(curr.timestampSec &- prev.timestampSec)
                if dt > 0.0 { speeds.append((distM / dt) * mpsToKnots) }
            }
        }
        let maxKnots = speeds.isEmpty ? nil : speeds.dropFirst().reduce(speeds[0], kotlinMax)
        return (totalMeters / metersPerNauticalMile, speeds.isEmpty ? nil : average(speeds), maxKnots)
    }

    private static func haversineMeters(_ lat1: Double, _ lon1: Double, _ lat2: Double, _ lon2: Double) -> Double {
        let dLat = (lat2 - lat1) * degreesToRadians
        let dLon = (lon2 - lon1) * degreesToRadians
        let a = sin(dLat / 2.0) * sin(dLat / 2.0)
            + cos(lat1 * degreesToRadians) * cos(lat2 * degreesToRadians) * sin(dLon / 2.0) * sin(dLon / 2.0)
        let c = 2.0 * atan2(a.squareRoot(), (1.0 - a).coerceAtLeast(0.0).squareRoot())
        return earthRadiusM * c
    }

    static func formatDurationHm(_ durationSec: Int64) -> String {
        let mins = (Double(durationSec) / 60.0).kotlinRoundToInt
        let h = mins / 60, m = mins % 60
        return h > 0 ? "\(h)h \(m >= 0 && m < 10 ? "0" : "")\(m)m" : "\(m)m"
    }
}

/// Kotlin `Iterable<Double>.average()`: a left-to-right sum over the count; NaN when empty.
func average(_ values: [Double]) -> Double {
    values.isEmpty ? .nan : values.reduce(0.0, +) / Double(values.count)
}

/// Kotlin `sortedBy` (stable): the original index breaks key ties, because Swift's `sort` is not stable.
func stableSorted<T, K: Comparable>(_ items: [T], by key: (T) -> K) -> [T] {
    items.enumerated().sorted { a, b in
        let ka = key(a.element), kb = key(b.element)
        return ka != kb ? ka < kb : a.offset < b.offset
    }.map(\.element)
}

/// Java 12+ `Instant.parse(text).epochSecond` (`ISO_INSTANT`): `yyyy-MM-ddTHH:mm:ss[.f{1,9}]` then `Z` or `±HH:MM[:SS]`,
/// case-insensitive `T`/`Z`; as in `InstantPrinterParser`, seconds are required, `24:00:00` is the next midnight and the
/// leap second `23:59:60` reads as `23:59:59`. `nil` where Java throws. (JDK 11 refuses numeric offsets.)
/// shortcut: the expanded-year form (`+10000-03-01T10:00:00Z`, which Java accepts) is refused; no GPX writer emits it.
func javaInstantParseEpochSecond(_ text: String) -> Int64? {
    let u = Array(text.utf8)
    func num(_ i: Int, _ n: Int) -> Int? {
        guard i + n <= u.count else { return nil }
        var v = 0
        for k in i..<(i + n) {
            guard u[k] >= 48, u[k] <= 57 else { return nil }
            v = v * 10 + Int(u[k] - 48)
        }
        return v
    }
    func at(_ i: Int, _ c: UInt8) -> Bool { i < u.count && (u[i] == c || (c >= 65 && c <= 90 && u[i] == c + 32)) }
    guard let year = num(0, 4), at(4, 45), let month = num(5, 2), at(7, 45), let day = num(8, 2), at(10, 84),
          let hour = num(11, 2), at(13, 58), let minute = num(14, 2), at(16, 58), var second = num(17, 2),
          let date = PkLocalDate(year: year, month: month, day: day) else { return nil }
    var i = 19
    var nanoZero = true
    if at(i, 46) {
        var digits = 0
        i += 1
        while i < u.count, u[i] >= 48, u[i] <= 57 {
            if u[i] != 48 { nanoZero = false }
            digits += 1
            i += 1
        }
        guard digits <= 9 else { return nil }
    }
    var offset = 0
    if at(i, 90) {
        i += 1
    } else if at(i, 43) || at(i, 45) {
        let sign = u[i] == 45 ? -1 : 1
        guard let oh = num(i + 1, 2), at(i + 3, 58), let om = num(i + 4, 2), oh <= 18, om <= 59 else { return nil }
        var os = 0
        i += 6
        if at(i, 58) {
            guard let s = num(i + 1, 2), s <= 59 else { return nil }
            os = s
            i += 3
        }
        offset = sign * (oh * 3600 + om * 60 + os)
        // java.time.ZoneOffset caps the total at ±18:00, so `+18:30` and `-18:01` throw in Java (D38 B1).
        guard abs(offset) <= 18 * 3600 else { return nil }
    } else {
        return nil
    }
    guard i == u.count else { return nil }
    if hour == 24 && minute == 0 && second == 0 && nanoZero { return (date.epochDay + 1) * 86_400 - Int64(offset) }
    if hour == 23 && minute == 59 && second == 60 { second = 59 }
    guard hour <= 23, minute <= 59, second <= 59 else { return nil }
    return date.epochDay * 86_400 + Int64(hour * 3600 + minute * 60 + second) - Int64(offset)
}
