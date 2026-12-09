import Foundation
import StrandAnalytics
import WhoopProtocol
import StrandCore
import WhoopStore

/// The demo build's history in the core's store (Android plan E-3): six weeks of scored days, nights with stages
/// and Rest, so the screens show something on an emulator without a strap. Deterministic, so a screenshot taken
/// twice on the same day matches; written only into an empty store and only by the demo flavour.
public enum CoreDemo {
    public static let days = 42

    /// Sets the host OS local timezone offset (seconds from GMT) on platforms like Android where
    /// POSIX `TimeZone.current` defaults to UTC. Nil clears the override.
    public static func setHostTimeZoneOffsetSec(_ offsetSec: Int?) {
        HostTimeZone.setFallbackOffsetSec(offsetSec)
    }

    public static func resolvedTimeZone() -> TimeZone {
        HostTimeZone.resolvedTimeZone()
    }

    /// Writes the demo history under `deviceId`'s computed namespace when the store has no scored day yet;
    /// returns how many days it wrote (0 when the store already had some). A night that has not ended by `now` is not
    /// written, nor is its day. `appOwnsHistory: true` (the Android demo) leaves every day, night, score and the
    /// heart-rate trace to the caller, which seeds them from one source; only the detected-nap readings are written.
    @discardableResult
    public static func seedIfEmpty(store: WhoopStore, deviceId: String, now: Date = Date(), appOwnsHistory: Bool = false,
                                   timeZone: TimeZone = CoreDemo.resolvedTimeZone()) async throws -> Int {
        let computed = deviceId + "-noop"
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let today = StoreReader.localDayKey(now)
        let hasScoredDays = try await store.dailyMetrics(deviceId: computed, from: "0000-01-01", to: today).isEmpty == false
        // The caller-owned demo writes only the nap's still gravity, once: a later launch would put it on a new "yesterday".
        let napKey = "demo.nap.v1"
        if appOwnsHistory {
            guard store.coreHostStateString(forKey: napKey) == nil else { return 0 }
        } else {
            guard !hasScoredDays else { return 0 }
        }
        var rows: [DailyMetric] = [], rest: [MetricPoint] = [], nights: [CachedSleepSession] = []
        var chargeProvPoints: [MetricPoint] = []
        var sleepProvPoints: [MetricPoint] = []
        var sleepSidecars: [(startTs: Int, json: String)] = []
        var demoGrav: [GravitySample] = []
        var demoHrExtra: [HRSample] = []
        var demoHoles: [Range<Int>] = []
        var priorNights: [ChallengerNightInput] = []
        func seedNap(on date: Date, rhr: Int) {
            guard let napBase = calendar.date(bySettingHour: 14, minute: 0, second: 0, of: date) else { return }
            let napStart = Int(napBase.timeIntervalSince1970)
            let napDur = 35 * 60
            // The caller-owned demo writes its own heart rate over these minutes; only the still gravity is the core's.
            for offsetS in 0..<1800 where !appOwnsHistory {
                demoHrExtra.append(HRSample(ts: napStart - 3600 + offsetS, bpm: 79))
            }
            for offsetS in 0..<napDur {
                demoGrav.append(GravitySample(ts: napStart + offsetS, x: 0.0, y: 0.0, z: 1.0))
                if !appOwnsHistory { demoHrExtra.append(HRSample(ts: napStart + offsetS, bpm: max(46, rhr))) }
            }
        }
        for back in (0..<days).reversed() {
            guard let date = calendar.date(byAdding: .day, value: -back, to: now) else { continue }
            let day = StoreReader.localDayKey(date)
            let t = Double(days - back)
            let wave = sin(t / 3.1), slow = sin(t / 9.0)
            let deep = 78 + 14 * wave, rem = 96 + 12 * slow, light = 228 + 20 * sin(t / 2.3)
            let sleep = deep + rem + light
            let hrv = (78 + 12 * wave + 4 * slow).rounded()
            let rhr = Int((52 - 4 * wave).rounded())
            let restVal = (84 + 10 * wave).rounded()
            let respVal = 14.4 + 0.4 * slow
            let skinDev = 0.2 * slow
            if appOwnsHistory {
                if back == 1 { seedNap(on: date, rhr: rhr) }
                continue
            }
            let isCalibratingDemoDay = (back == days - 2)
            let isLegacyDemoDay = (back == 5)
            let isLowConfDemoDay = (back == 2)
            let anchor = ChargeBaselines.anchorDay(forScoredDay: day)

            let hrvBase = TermBaseline(
                mean: log(76.0), spread: 0.11,
                nValid: isCalibratingDemoDay ? 2 : max(4, min(28, days - back)),
                nightsSinceUpdate: 0,
                status: isCalibratingDemoDay ? .calibrating : ((days - back) < 14 ? .provisional : .trusted),
                domain: .lnMs
            )
            let rhrBase = TermBaseline(mean: 52.0, spread: 2.0, nValid: 24, nightsSinceUpdate: 0, status: .trusted, domain: .linear)
            let respBase = TermBaseline(mean: 14.5, spread: 0.5, nValid: 21, nightsSinceUpdate: 0, status: .trusted, domain: .linear)
            let skinBase = TermBaseline(mean: 34.2, spread: 0.3, nValid: 21, nightsSinceUpdate: 0, status: .trusted, domain: .linear)

            let chargeInputs = ChargeInputs(
                hrvMs: hrv,
                rhrBpm: Double(rhr),
                respBpm: respVal,
                restQuality: restVal / 100.0,
                skinTempDevC: skinDev,
                hrvBaseline: hrvBase,
                rhrBaseline: rhrBase,
                respBaseline: respBase,
                skinTempBaseline: skinBase,
                respEstimated: false
            )
            let chA = ChargeChallengers.lnRmssd7v60(day: day, priorNights: priorNights)
            let chB = ChargeChallengers.madDeadzone(
                day: day,
                priorNights: priorNights,
                today: ChallengerTodayInput(hrvMs: hrv, rhrBpm: Double(rhr), respBpm: respVal,
                                            restQuality: restVal / 100.0, skinTempDevC: skinDev)
            )
            let challengers: ChargeChallengerSummary? = (chA.summary != nil || chB.summary != nil)
                ? ChargeChallengerSummary(lnRmssd7v60: chA.summary, madDeadzone: chB.summary)
                : nil
            let evidence = isLowConfDemoDay
                ? ChargeEvidence(hrvWindowsValid: 3, stagingCoverage: 0.72, correctedBeatFrac: 0.04)
                : ChargeEvidence(hrvWindowsValid: 12, stagingCoverage: 0.94, correctedBeatFrac: 0.02)

            let built = ChargeProvenanceBuilder.build(ChargeProvenanceBuilder.Context(
                day: day,
                anchorDay: anchor,
                inputs: chargeInputs,
                model: .shippedDefault,
                hasSleepSession: true,
                sleepSettled: true,
                evidence: evidence,
                challengers: challengers
            ))

            let charge: Double? = isCalibratingDemoDay
                ? nil
                : (isLegacyDemoDay ? (62 + 22 * wave + 8 * slow).rounded() : built.provenance.scoreRaw)

            guard let wake = calendar.date(bySettingHour: 7, minute: Int(20 + 15 * slow), second: 0, of: date) else {
                continue
            }
            // Nothing is later than now: a night still going on has neither a session nor a scored day yet.
            if wake > now { continue }
            rows.append(DailyMetric(day: day, totalSleepMin: sleep.rounded(), efficiency: 0.9 + 0.04 * wave,
                                    deepMin: deep.rounded(), remMin: rem.rounded(), lightMin: light.rounded(),
                                    disturbances: 3, restingHr: rhr, avgHrv: hrv, recovery: charge,
                                    strain: (48 + 18 * sin(t / 1.7)).rounded(), exerciseCount: back % 3 == 0 ? 1 : 0,
                                    spo2Pct: 96 + wave, skinTempDevC: skinDev, respRateBpm: respVal,
                                    steps: Int(8_500 + 2_500 * sin(t / 1.3))))
            rest.append(MetricPoint(day: day, key: "sleep_performance", value: restVal))
            if !isLegacyDemoDay {
                chargeProvPoints.append(contentsOf: built.points)
            }
            priorNights.append(ChallengerNightInput(day: day, hrvMs: hrv, rhrBpm: Double(rhr), respBpm: respVal))
            let end = Int(wake.timeIntervalSince1970)
            let start = end - Int(sleep * 60) - 25 * 60
            let isSparseGravDemo = (back == 7)
            let isUnsureDemo = (back == 3)
            let isHoleUnscoredDemo = (back == 4)
            let isDetectedNapDemo = (back == 1)
            let isHandEditedDemo = (back == 6)

            let firstHole = start + ((end - start + 29) / 30 / 3) * 30
            let hole = isHoleUnscoredDemo ? firstHole..<(firstHole + 1500) : nil
            if let hole { demoHoles.append(hole) }
            let segJson = stagesJSON(start: start, end: end, deep: deep, rem: rem, hole: hole)
            let session = CachedSleepSession(
                startTs: start,
                endTs: end,
                efficiency: 0.9 + 0.04 * wave,
                restingHr: rhr,
                avgHrv: hrv,
                stagesJSON: segJson,
                userEdited: isHandEditedDemo,
                startTsAdjusted: isHandEditedDemo ? (start + 300) : nil,
                stagingSparse: isSparseGravDemo
            )
            nights.append(session)

            // Build deterministic W5.3 sleep provenance & epoch sidecar for each demo night (skip legacy day back == 5).
            if !isLegacyDemoDay {
                let effStart = session.effectiveStartTs
                let dur = max(30, end - effStart)
                let nEp = max(1, (dur + 29) / 30)
                let gravCovS = isSparseGravDemo ? (dur / 4) : (dur * 96 / 100)
                let cov = SleepStreamCoverage(
                    expectedSeconds: dur,
                    hrSeconds: isHoleUnscoredDemo ? max(0, dur - 1500) : (dur * 98 / 100),
                    gravitySeconds: isHoleUnscoredDemo ? max(0, dur - 1500) : gravCovS,
                    rrSeconds: dur * 88 / 100,
                    skinTempSeconds: dur * 92 / 100,
                    bandSeconds: dur * 95 / 100
                )
                var hrPresent = [Bool](repeating: true, count: nEp)
                var gravPresent = [Bool](repeating: true, count: nEp)
                var post: [Double?]? = isHandEditedDemo ? nil : [Double?](repeating: 0.86, count: nEp)
                if isHoleUnscoredDemo && nEp > 100 {
                    let holeStart = nEp / 3
                    for i in holeStart..<min(nEp, holeStart + 50) {
                        hrPresent[i] = false
                        gravPresent[i] = false
                    }
                }
                if isUnsureDemo, var p = post {
                    let unsureCnt = max(1, (nEp * 12) / 100)
                    let uStart = nEp / 4
                    for i in uStart..<min(nEp, uStart + unsureCnt) { p[i] = 0.44 }
                    post = p
                }
                let epConf = SleepEpochConfidence.classify(
                    posterior: post,
                    hrPresent: hrPresent,
                    gravityPresent: gravPresent,
                    offWrist: [Bool](repeating: false, count: nEp)
                )
                let builtSleep = SleepProvenanceBuilder.build(SleepProvenanceBuilder.Context(
                    day: day,
                    originCode: isHandEditedDemo ? 3 : 1,
                    method: isHandEditedDemo ? nil : SleepProvenanceConstants.activeMethod,
                    engine: SleepProvenanceConstants.activeEngine,
                    sessions: [.init(detectedStartTs: start, effectiveStartTs: effStart, endTs: end,
                                     stagesJSON: segJson, epochs: epConf)],
                    coverage: cov,
                    clock: .strapClockCorrected,
                    clockOffsetS: 0,
                    bandVeto: .off,
                    confidenceBasis: isHandEditedDemo ? 0 : 1,
                    detectorStartTs: isHandEditedDemo ? start : nil,
                    detectorEndTs: isHandEditedDemo ? (end + 600) : nil
                ))
                sleepProvPoints.append(contentsOf: builtSleep.points)
                if isSparseGravDemo || isUnsureDemo || isHoleUnscoredDemo || back <= 2 {
                    sleepSidecars.append(contentsOf: builtSleep.sidecars)
                }
            }

            // Scenario `detected-nap` (back == 1): insert 35-min afternoon still gravity + low HR so
            // `read.sleepNapCandidates` returns a live pending candidate from raw streams.
            if isDetectedNapDemo { seedNap(on: date, rhr: rhr) }
        }
        // The scores with their input provenance, as the daily analysis writes them, so the hero names its source.
        let provenance = rows.flatMap { row in
            (["strain", "sleep_performance"] + (row.recovery != nil ? ["recovery"] : [])).map {
                ScoreInputProvenanceRow(day: row.day, key: $0, sourceId: deviceId)
            }
        }
        if let first = rows.first?.day, let last = rows.last?.day {
            try await store.persistComputedScores(dailyMetrics: rows,
                                                  metricPoints: rest + chargeProvPoints + sleepProvPoints,
                                                  provenance: provenance, deviceId: computed,
                                                  from: first, to: last,
                                                  replaceMetricKeys: ChargeProvenanceKeys.all + SleepProvenanceKeys.all)
            store.setCoreHostState(ChargeModelVersion.shippedDefault.rawValue, forKey: "charge.model.active")
            store.setCoreHostState("1", forKey: "charge.provenance.schema")
            store.setCoreHostState("\(SleepProvenanceConstants.schemaVersion)", forKey: "sleep.provenance.schema")
            store.setCoreHostState("\(SleepProvenanceConstants.activeEngine)", forKey: "sleep.engine.active")
            store.setCoreHostState(SleepProvenanceConstants.activeMethod, forKey: "sleep.method.active")
        }
        let nowSec = Int(now.timeIntervalSince1970)
        let existingHr = (try? await store.hrSamples(deviceId: deviceId, from: nowSec - 3 * 86_400,
                                                     to: nowSec + 86_400, limit: 1)) ?? []
        if appOwnsHistory || existingHr.isEmpty {
            let extraSeconds = Set(demoHrExtra.map(\.ts))
            let backgroundHr = appOwnsHistory ? [] : heartRate(endingAt: now, timeZone: timeZone).filter { h in
                !extraSeconds.contains(h.ts) && !demoHoles.contains { $0.contains(h.ts) }
            }
            _ = try await store.insert(Streams(hr: backgroundHr + demoHrExtra, gravity: demoGrav),
                                       deviceId: deviceId, clock: .imported)
            if appOwnsHistory { store.setCoreHostState("1", forKey: napKey) }
        }
        _ = try await store.upsertSleepSessions(nights, deviceId: computed)
        var sidecarKeys: [String] = []
        for sc in sleepSidecars.reversed() {
            let k = "sleep.epochs.v1:\(computed):\(sc.startTs)"
            store.setCoreHostState(sc.json, forKey: k)
            sidecarKeys.append(k)
        }
        if !appOwnsHistory, let idxData = try? JSONEncoder().encode(sidecarKeys),
           let idxText = String(data: idxData, encoding: .utf8) {
            store.setCoreHostState(idxText, forKey: "sleep.epochs.index.v1")
        }
        return rows.count
    }

    /// The last three days at one sample a minute: low and steady at night, higher and busier by day, with a
    /// workout late in the afternoon in local wall-clock time, so the Today trace has a day's shape.
    private static func heartRate(endingAt now: Date, timeZone: TimeZone) -> [HRSample] {
        let end = Int(now.timeIntervalSince1970) / 60 * 60
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        return stride(from: end - 3 * 86_400, through: end, by: 60).map { ts in
            let hour = Double(calendar.component(.hour, from: Date(timeIntervalSince1970: TimeInterval(ts))))
            let t = Double(ts) / 60
            let awake = hour >= 7 && hour < 23
            var bpm = awake ? 72 + 8 * sin(t / 47) + 4 * sin(t / 7.3) : 50 + 2 * sin(t / 31)
            if hour >= 17 && hour < 18 { bpm += 55 + 10 * sin(t / 5) }
            return HRSample(ts: ts, bpm: Int(bpm.rounded()))
        }
    }

    /// Four ninety-minute cycles: light into deep early, REM growing towards morning, short wakes between.
    private static func stagesJSON(start: Int, end: Int, deep: Double, rem: Double, hole: Range<Int>?) -> String {
        var segments: [StageSegment] = []
        var t = start
        func add(_ stage: String, _ minutes: Double) {
            let next = min(end, t + Int(minutes * 60))
            if next > t { segments.append(StageSegment(start: t, end: next, stage: stage)) }
            t = next
        }
        add("wake", 12)
        let deepShare = [0.4, 0.3, 0.2, 0.1], remShare = [0.1, 0.2, 0.3, 0.4]
        for cycle in 0..<4 where t < end {
            add("light", 30)
            add("deep", deep * deepShare[cycle])
            add("light", 20)
            add("rem", rem * remShare[cycle])
            if cycle < 3 { add("wake", 3) }
        }
        add("light", Double(end - t) / 60)
        if let hole {
            var clipped = [StageSegment(start: hole.lowerBound, end: hole.upperBound, stage: "unscored")]
            for s in segments {
                if s.start < hole.lowerBound {
                    clipped.append(.init(start: s.start, end: min(s.end, hole.lowerBound), stage: s.stage))
                }
                if s.end > hole.upperBound {
                    clipped.append(.init(start: max(s.start, hole.upperBound), end: s.end, stage: s.stage))
                }
            }
            segments = clipped.sorted { $0.start < $1.start }
        }
        let data = (try? JSONEncoder().encode(segments)) ?? Data()
        return String(data: data, encoding: .utf8) ?? "[]"
    }
}
