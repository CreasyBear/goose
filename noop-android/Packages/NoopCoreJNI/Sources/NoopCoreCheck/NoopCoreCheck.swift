import CoreFoundation
import GRDB
import Foundation
import NoopCore
import StrandAnalytics
import StrandCore
import StrandImport
import WhoopProtocol
import WhoopStore

// Pure-Swift Xcode-free verification runner for SwiftCore canonical foundation & Phase B biometrics.
// 100% synthetic test fixtures; zero network calls; zero XCTest dependency.

private struct CheckFailure: Error, CustomStringConvertible {
    let message: String
    var description: String { message }
}

private func expect(_ condition: @autoclosure () -> Bool, _ message: String) throws {
    if !condition() { throw CheckFailure(message: message) }
}

private func expectEqual<T: Equatable>(_ actual: T, _ expected: T, _ label: String) throws {
    if actual != expected {
        throw CheckFailure(message: "\(label): expected \(expected), got \(actual)")
    }
}

private func expectClose(_ actual: Double, _ expected: Double, tol: Double = 1e-6, _ label: String) throws {
    guard actual.isFinite, expected.isFinite, abs(actual - expected) <= tol else {
        throw CheckFailure(message: "\(label): expected \(expected) ± \(tol), got \(actual)")
    }
}

private func parseJSONDict(_ json: String) throws -> [String: Any] {
    guard let data = json.data(using: .utf8),
          let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
        throw CheckFailure(message: "Invalid JSON object: \(json)")
    }
    return obj
}

private func utcEpoch(_ year: Int, _ month: Int, _ day: Int, _ hour: Int = 0, _ min: Int = 0) -> Int {
    var cal = Calendar(identifier: .gregorian)
    cal.timeZone = TimeZone(secondsFromGMT: 0)!
    let comps = DateComponents(year: year, month: month, day: day, hour: hour, minute: min, second: 0)
    return Int(cal.date(from: comps)!.timeIntervalSince1970)
}

/// Fixed whole-hour UTC offset (`-39600...43200`, i.e., `UTC-11`...`UTC+12`) placing `nowTs`
/// inside local hour `12:00...12:59`. Keeps local morning sleep fixtures (e.g., `05:00`/`06:00`)
/// safely in the past and local midnight ~11h away regardless of wall-clock UTC hour.
private func noonAnchoredFixedOffsetSec(for nowTs: Int) -> Int {
    let utcSecOfDay = ((nowTs % 86_400) + 86_400) % 86_400
    let utcHour = utcSecOfDay / 3600
    return (12 - utcHour) * 3600
}

// MARK: - 1. T-1 HostTimeZone & DST Plumbing

private func testHostTimeZoneDST() async throws {
    defer { HostTimeZone.reset() }

    let janEpoch = utcEpoch(2026, 1, 15, 12, 0)
    let julEpoch = utcEpoch(2026, 7, 15, 12, 0)
    let lateEveningUtc = utcEpoch(2026, 1, 15, 2, 30) // 2026-01-14 21:30 EST

    // 1a. IANA TimeZone(identifier:) resolution
    HostTimeZone.configure(tzId: "America/New_York", tzOffsetSec: nil, transitions: nil)
    try expectEqual(HostTimeZone.offsetSec(forEpoch: janEpoch), -18_000, "IANA NY Jan offset")
    try expectEqual(HostTimeZone.offsetSec(forEpoch: julEpoch), -14_400, "IANA NY Jul offset")
    try expectEqual(HostTimeZone.dayKey(forEpoch: lateEveningUtc), "2026-01-14", "Non-UTC local day key (EST)")
    try expectEqual(StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(lateEveningUtc))),
                    "2026-01-14", "StoreReader.localDayKey uses HostTimeZone")

    // 1b. Transition-table fallback (simulating Android without /usr/share/zoneinfo)
    let springForward2026 = Int64(utcEpoch(2026, 3, 8, 7, 0))   // 2026-03-08 02:00 EST -> 03:00 EDT
    let fallBack2026 = Int64(utcEpoch(2026, 11, 1, 6, 0))       // 2026-11-01 02:00 EDT -> 01:00 EST
    let nyTransitions: [[Int64]] = [
        [Int64(utcEpoch(2025, 11, 2, 6, 0)), -18_000],
        [springForward2026, -14_400],
        [fallBack2026, -18_000],
    ]
    HostTimeZone.configure(tzId: "Synthetic/NoZoneInfo", tzOffsetSec: 0, transitions: nyTransitions)
    try expectEqual(HostTimeZone.offsetSec(forEpoch: janEpoch), -18_000, "Transition table NY Jan offset")
    try expectEqual(HostTimeZone.offsetSec(forEpoch: julEpoch), -14_400, "Transition table NY Jul offset")
    try expectEqual(HostTimeZone.offsetSec(forEpoch: Int(springForward2026) - 60), -18_000, "1m before spring forward")
    try expectEqual(HostTimeZone.offsetSec(forEpoch: Int(springForward2026) + 60), -14_400, "1m after spring forward")

    // 1c. Waking-day bounds stay exact across DST transitions (23h spring-forward day, 25h fall-back day)
    let springBounds = HostTimeZone.dayBoundsEpoch(forDayKey: "2026-03-08")
    let fallBounds = HostTimeZone.dayBoundsEpoch(forDayKey: "2026-11-01")
    try expectEqual(springBounds.map { $0.end - $0.start }, 23 * 3600, "Spring-forward day is 23h")
    try expectEqual(fallBounds.map { $0.end - $0.start }, 25 * 3600, "Fall-back day is 25h")

    // 1d. core.setTimeZone RPC
    let rpcResp = await CoreCall.run("core.setTimeZone", """
        {"tzId":"America/New_York","tzOffsetSec":-18000,"transitions":[[\(utcEpoch(2025,11,2,6,0)),-18000],[\(springForward2026),-14400],[\(fallBack2026),-18000]]}
        """)
    let dict = try parseJSONDict(rpcResp)
    try expectEqual(dict["ok"] as? Bool, true, "core.setTimeZone ok")
    try expectEqual(HostTimeZone.offsetSec(forEpoch: janEpoch), -18_000, "RPC Jan offset")
    try expectEqual(HostTimeZone.offsetSec(forEpoch: julEpoch), -14_400, "RPC Jul offset")
}

// MARK: - 2. W2 T-1 Recovery Soft Cap, Constrained Weights, Discordance Guard & Calibration

private func testRecoveryW2T1AndLnHRV() throws {
    // Verify constrained weights invariant
    try expectClose(RecoveryScorer.wHRV, 0.50, "wHRV")
    try expect(RecoveryScorer.wRHR >= 0.20, "wRHR >= 0.20 invariant")
    try expectClose(RecoveryScorer.wSleep, 0.20, "wSleep")
    try expectClose(RecoveryScorer.wResp, 0.05, "wResp")
    try expectClose(RecoveryScorer.wSkinTemp, 0.05, "wSkinTemp")
    try expectEqual(RecoveryScorer.Calibration.v1.k, 1.60, "v1 k")
    try expectEqual(RecoveryScorer.Calibration.v1.z0, -0.20, "v1 z0")
    try expectEqual(RecoveryScorer.Calibration.v2.k, 1.45, "v2 k")
    try expectEqual(RecoveryScorer.Calibration.v2.z0, -0.60, "v2 z0")

    // W2 T-1: +4σ HRV / +2σ RHR (elevated -> rhrZ = -2.0) / 0σ Sleep MUST yield <= 66% (Yellow, NOT Green)
    let muLn = log(60.0)
    let spreadLn = 0.10
    let sigmaLn = 1.253 * spreadLn
    let hrvPlus4Sigma = exp(muLn + 4.0 * sigmaLn)

    let muRhr = 54.0
    let spreadRhr = 2.0
    let sigmaRhr = 1.253 * spreadRhr
    let rhrPlus2Sigma = muRhr + 2.0 * sigmaRhr  // rhrZ = (mu - rhr)/sigma = -2.0

    let hrvBase = BaselineState(baseline: muLn, spread: spreadLn, nValid: 20, nightsSinceUpdate: 0, status: .trusted)
    let rhrBase = BaselineState(baseline: muRhr, spread: spreadRhr, nValid: 20, nightsSinceUpdate: 0, status: .trusted)

    guard let score = RecoveryScorer.recovery(
        hrv: hrvPlus4Sigma, rhr: rhrPlus2Sigma, resp: nil,
        hrvBaseline: hrvBase, rhrBaseline: rhrBase, respBaseline: nil,
        sleepPerf: RecoveryScorer.sleepPerfCenter
    ) else { throw CheckFailure(message: "W2 T-1 score unexpectedly nil") }

    try expect(score <= 66.0, "W2 T-1 score must be <= 66.0 (Yellow ceiling), got \(score)")
    try expectEqual(RecoveryScorer.band(score), "yellow", "W2 T-1 band must be yellow, not green")

    // ChargeDrivers must display exp(mu_ln) ms baseline (~60 ms), NOT ln(60) (~4 ms)
    let drivers = RecoveryScorer.chargeDrivers(
        hrv: hrvPlus4Sigma, rhr: rhrPlus2Sigma, resp: nil,
        hrvBaseline: hrvBase, rhrBaseline: rhrBase, respBaseline: nil,
        sleepPerf: RecoveryScorer.sleepPerfCenter
    )
    guard let hrvDriver = drivers.first(where: { $0.label == "Heart rate variability" }) else {
        throw CheckFailure(message: "Missing HRV ChargeDriver")
    }
    try expectEqual(hrvDriver.baselineText, "60 ms baseline", "ChargeDrivers ln-HRV display back-conversion")

    // Verify v2 calibration curve produces a distinct score from v1 on a normal neutral night
    let sV1 = RecoveryScorer.recovery(hrv: 60, rhr: 54, resp: nil, hrvBaseline: hrvBase,
                                      rhrBaseline: rhrBase, respBaseline: nil,
                                      sleepPerf: RecoveryScorer.sleepPerfCenter, calibration: .v1)!
    let sV2 = RecoveryScorer.recovery(hrv: 60, rhr: 54, resp: nil, hrvBaseline: hrvBase,
                                      rhrBaseline: rhrBase, respBaseline: nil,
                                      sleepPerf: RecoveryScorer.sleepPerfCenter, calibration: .v2)!
    try expect(sV2 > sV1, "v2 calibration (z0=-0.60) should differ from v1 (z0=-0.20)")

    // Audit P1 regression: HRV <= 5.6 ms (5.5 ms) against ln baseline (mean=3.5, spread=0.10)
    // MUST NOT invert sign to Green; MUST score Red (< 34%) and display exp(3.5) ≈ 33 ms baseline.
    let lnBase35 = BaselineState(baseline: 3.5, spread: 0.10, nValid: 20, nightsSinceUpdate: 0, status: .trusted)
    try expectEqual(RecoveryScorer.isLogDomainHRVBaseline(RecoveryScorer.DriverBaseline(lnBase35)), true,
                    "ln HRV baseline (mean=3.5, spread=0.10) must be detected as log-domain")
    try expectEqual(RecoveryScorer.isLogDomainHRVBaseline(RecoveryScorer.DriverBaseline(mean: 5.0, spread: 5.0)), false,
                    "Linear HRV baseline (floorSpread=5.0) must not be mistaken for log-domain")

    guard let lowHrvScore = RecoveryScorer.recovery(
        hrv: 5.5, rhr: muRhr, resp: nil,
        hrvBaseline: lnBase35, rhrBaseline: rhrBase, respBaseline: nil,
        sleepPerf: RecoveryScorer.sleepPerfCenter
    ) else { throw CheckFailure(message: "Low-HRV (5.5 ms) score unexpectedly nil") }
    try expect(lowHrvScore < RecoveryScorer.bandRedMax,
               "HRV 5.5 ms vs ln(mean=3.5, spread=0.10) must score Red (<34%), got \(lowHrvScore)")
    try expectEqual(RecoveryScorer.band(lowHrvScore), "red",
                    "HRV 5.5 ms vs ln baseline must be Red, never Green")

    let lowHrvDrivers = RecoveryScorer.chargeDrivers(
        hrv: 5.5, rhr: muRhr, resp: nil,
        hrvBaseline: lnBase35, rhrBaseline: rhrBase, respBaseline: nil,
        sleepPerf: RecoveryScorer.sleepPerfCenter
    )
    guard let lowHrvDriver = lowHrvDrivers.first(where: { $0.label == "Heart rate variability" }) else {
        throw CheckFailure(message: "Missing HRV ChargeDriver for 5.5 ms regression")
    }
    try expectEqual(lowHrvDriver.baselineText, "33 ms baseline",
                    "ChargeDrivers must display exp(3.5) ≈ 33 ms baseline, never 4 ms")
    try expect(lowHrvDriver.deltaPoints < 0,
               "HRV 5.5 ms vs 33 ms baseline must have negative deltaPoints, got \(lowHrvDriver.deltaPoints)")
}

// MARK: - 3. Fever Night Skip-and-Hold

private func testFeverSkipAndHold() throws {
    var nights: [ChargeBaselines.NightInput] = []
    for i in 1...16 {
        let day = String(format: "2026-02-%02d", i)
        nights.append(ChargeBaselines.NightInput(
            day: day,
            hrvMs: 65.0 + Double(i % 3) * 2.0,
            rhr: 54.0 + Double(i % 2),
            resp: 14.5,
            skinTempC: 33.4,
            skinTempDevC: 0.0
        ))
    }
    let beforeFever = ChargeBaselines.foldWithFeverGuard(nights)

    // Fever night: skinTempDevC = +1.3°C, crashed HRV (28 ms), elevated RHR (68 bpm)
    let feverNight = ChargeBaselines.NightInput(
        day: "2026-02-17", hrvMs: 28.0, rhr: 68.0, resp: 18.5,
        skinTempC: 34.7, skinTempDevC: 1.3
    )
    // Score fever night using pre-fever baseline (zero-lookahead)
    let hrvZ = RecoveryScorer.hrvZScore(28.0, baseline: RecoveryScorer.DriverBaseline(beforeFever.hrv))
    let rhrZ = RecoveryScorer.zScore(beforeFever.restingHR.baseline, mean: 68.0, spread: beforeFever.restingHR.spread)
    let isFever = RecoveryScorer.isFever(skinTempDevC: 1.3, rhrZ: rhrZ, hrvZ: hrvZ)
    try expect(isFever, "skinTempDevC = +1.3°C must trigger isFever")

    let feverRecovery = RecoveryScorer.recovery(
        hrv: 28.0, rhr: 68.0, resp: 18.5,
        hrvBaseline: beforeFever.hrv, rhrBaseline: beforeFever.restingHR,
        respBaseline: beforeFever.resp, sleepPerf: 0.70, skinTempDev: 1.3
    )
    try expect(feverRecovery != nil, "Fever night must still compute a non-null Recovery score")
    try expectEqual(RecoveryScorer.band(feverRecovery!), "red", "Fever night Recovery preserves Red warning")

    // Fold including fever night -> skip-and-hold leaves HRV & RHR EWMA center & spread unchanged
    let afterFever = ChargeBaselines.foldWithFeverGuard(nights + [feverNight])
    try expect(afterFever.feverDays.contains("2026-02-17"), "Fever day recorded in feverDays")
    try expectClose(afterFever.hrv.baseline, beforeFever.hrv.baseline, tol: 1e-12, "HRV center unchanged on fever")
    try expectClose(afterFever.hrv.spread, beforeFever.hrv.spread, tol: 1e-12, "HRV spread unchanged on fever")
    try expectClose(afterFever.restingHR.baseline, beforeFever.restingHR.baseline, tol: 1e-12, "RHR center unchanged on fever")
    try expectClose(afterFever.restingHR.spread, beforeFever.restingHR.spread, tol: 1e-12, "RHR spread unchanged on fever")
    try expectClose(afterFever.skinTemp.baseline, beforeFever.skinTemp.baseline, tol: 1e-12, "Skin temp center unchanged on fever")
}

// MARK: - 4. EXP-B3 DaytimeStress Adaptive 30s MG Gate, Sleep Anchor & No-Gravity Masking

private func testDaytimeStressExpB3() throws {
    try expectEqual(DaytimeStress.daytimeRMSSDScoringEnabled, false, "daytimeRMSSDScoringEnabled remains false")

    let baseTs = utcEpoch(2026, 4, 10, 0, 0) // UTC midnight

    // Build 30s banked MG stream across waking hours:
    // - Sleep: 00:00..07:00 (buffered to 07:15)
    // - Hours 08:00, 09:00, 10:00, 11:00: 50% coverage = 60 samples spaced 30s (span = 59 * 30 = 1770s >= 1740s) -> ALL SCORED
    // - Hour 12:00: 25% fragment = 30 samples spaced 30s (span = 29 * 30 = 870s < 1740s) -> REJECTED
    // - Hour 13:00: workout hour (overlapping workoutSpan + elevated HR) with gravity.isEmpty -> MASKED ("workout")
    // - Hour 14:00: post-workout shadow hour (meanHR > refHR + 8 bpm) -> MASKED ("post_workout_shadow")
    // - Hour 22:00: late waking hour (still awake, outside hardcoded 06-22!) -> SCORED under sleep_anchored!
    var hr: [HRSample] = []
    func add30s(hour: Int, count: Int, bpm: Int) {
        let start = baseTs + hour * 3600
        for i in 0..<count {
            hr.append(HRSample(ts: start + i * 30, bpm: bpm))
        }
    }
    add30s(hour: 3, count: 60, bpm: 50)   // inside sleep
    add30s(hour: 8, count: 60, bpm: 62)   // 50% coverage, span=1770s
    add30s(hour: 9, count: 60, bpm: 64)   // 50% coverage, span=1770s
    add30s(hour: 10, count: 60, bpm: 68)  // 50% coverage, span=1770s
    add30s(hour: 11, count: 60, bpm: 75)  // 50% coverage, span=1770s
    add30s(hour: 12, count: 30, bpm: 72)  // 25% fragment, span=870s -> MUST BE REJECTED
    add30s(hour: 13, count: 60, bpm: 135) // workout hour, gravity.isEmpty -> MUST BE MASKED
    add30s(hour: 14, count: 60, bpm: 84)  // post-workout shadow (> refHR ~63 + 8) -> MUST BE MASKED
    add30s(hour: 22, count: 60, bpm: 66)  // late waking hour -> SCORED with sleep anchor

    let sleepInterval = (start: baseTs, end: baseTs + 7 * 3600)
    let workoutSpan = (baseTs + 13 * 3600 + 300)..<(baseTs + 13 * 3600 + 2700)

    let res = DaytimeStress.analyze(
        hr: hr, rr: [], gravity: [],
        tzOffsetSeconds: 0,
        mode: .dayRelative,
        includeTimeline: false,
        sleepIntervals: [sleepInterval],
        workoutSpans: [workoutSpan],
        restingHR: 55.0,
        maxHR: 185.0
    )

    try expectEqual(res.windowSource, .sleepAnchored, "windowSource should be sleep_anchored")
    try expectEqual(res.densityMode, .banked30s, "densityMode should be 30s_banked")
    let byHour = Dictionary(uniqueKeysWithValues: res.hours.map { ($0.hour, $0) })

    // Sleep hour 3 excluded
    try expect(byHour[3] == nil, "Sleep hour 03:00 must be excluded")
    // 50% coverage hours 8, 9, 10, 11, 22 all scored!
    for h in [8, 9, 10, 11, 22] {
        try expect(byHour[h]?.level != nil, "50% 30s banked hour \(h) must be scored")
    }
    // 25% fragment hour 12 rejected
    try expect(byHour[12]?.level == nil && byHour[12]?.meanHR == nil, "25% fragment hour 12 must be rejected")
    // Workout hour 13 masked with reason "workout" even though gravity is empty
    try expectEqual(byHour[13]?.maskedForActivity, true, "Hour 13 workout must be masked with empty gravity")
    try expectEqual(byHour[13]?.maskReason, .workout, "Hour 13 maskReason must be workout")
    try expect(byHour[13]?.level == nil, "Masked workout hour must have nil level")
    // Post-workout shadow hour 14 masked with reason "post_workout_shadow"
    try expectEqual(byHour[14]?.maskedForActivity, true, "Hour 14 post-workout shadow must be masked")
    try expectEqual(byHour[14]?.maskReason, .postWorkoutShadow, "Hour 14 maskReason must be post_workout_shadow")
}

// MARK: - 5. StrainScorer Dropout Gap + Modality Gate + AutoWorkoutDetector Sparse/Empty Gravity

private func testStrainAndAutoWorkout() throws {
    // 5a. StrainScorer credits 0 min across >120s dropout gap
    // Build 30 samples at 30s cadence (14.5 min) then a 10-min (600s) dropout gap, then 5 samples at 30s.
    let t0 = utcEpoch(2026, 4, 11, 10, 0)
    var continuousHR: [HRSample] = []
    var gappedHR: [HRSample] = []
    for i in 0..<25 {
        let s = HRSample(ts: t0 + i * 30, bpm: 155)
        continuousHR.append(s)
        gappedHR.append(s)
    }
    // Insert a 600s dropout gap (> 120s) before final 5 samples
    for i in 0..<5 {
        continuousHR.append(HRSample(ts: t0 + (25 + i) * 30, bpm: 155))
        gappedHR.append(HRSample(ts: t0 + 24 * 30 + 600 + i * 30, bpm: 155))
    }
    guard let sContinuous = StrainScorer.strain(continuousHR, maxHR: 190, restingHR: 55, lowIntensity: .counted),
          let sGapped = StrainScorer.strain(gappedHR, maxHR: 190, restingHR: 55, lowIntensity: .counted) else {
        throw CheckFailure(message: "StrainScorer returned nil on valid 30s stream")
    }
    // Gapped stream has one fewer credited 30s interval (0 min credited across the 600s gap, NOT 2 min!)
    try expect(sGapped <= sContinuous, "Dropout gap >120s must credit 0 min (gapped \(sGapped) <= continuous \(sContinuous))")

    // 5b. StrengthLoad strictly gated to .strengthLifting && userRpe != nil
    try expect(StrainScorer.strengthLoad(modality: .strengthLifting, userRpe: 8.0, minutes: 45) > 0,
               "strengthLifting with RPE must produce positive strengthLoad")
    try expectEqual(StrainScorer.strengthLoad(modality: .strengthLifting, userRpe: nil, minutes: 45), 0.0,
                    "strengthLifting without RPE must yield 0")
    for nonLifting: StrainScorer.StrengthModality in [.isometric, .yoga, .sailing, .cardio, .other] {
        try expectEqual(StrainScorer.strengthLoad(modality: nonLifting, userRpe: 8.0, minutes: 45), 0.0,
                        "\(nonLifting.rawValue) must never receive strengthLoad")
    }

    // 5c. AutoWorkoutDetector: must NOT drop workout when gravity/motion is empty OR sparse (<50% span)
    var workoutHR: [(ts: Int, bpm: Int)] = []
    for sec in stride(from: 0, through: 15 * 60, by: 10) {
        workoutHR.append((ts: t0 + sec, bpm: 135))
    }
    let detectedNoGrav = AutoWorkoutDetector.detect(hr: workoutHR, restingBpm: 55, motion: [])
    try expectEqual(detectedNoGrav.count, 1, "Empty gravity must not drop workout")

    // Motion samples exist elsewhere in day and only cover 20% of workout window (sparse) with 0.01 intensity
    var sparseMotion: [AutoWorkoutDetector.MotionPoint] = [
        AutoWorkoutDetector.MotionPoint(ts: t0 - 3600, intensity: 0.02),
    ]
    for sec in stride(from: 0, through: 150, by: 10) { // 150s / 900s = 16.7% < 50%
        sparseMotion.append(AutoWorkoutDetector.MotionPoint(ts: t0 + sec, intensity: 0.01))
    }
    let detectedSparse = AutoWorkoutDetector.detect(hr: workoutHR, restingBpm: 55, motion: sparseMotion)
    try expectEqual(detectedSparse.count, 1, "Sparse gravity (<50% span) must fall back to HR-only and keep workout")

    // Dense stationary motion (>= 50% span, intensity 0.01 < 0.05) MUST filter out non-workout
    var denseStillMotion: [AutoWorkoutDetector.MotionPoint] = []
    for sec in stride(from: 0, through: 15 * 60, by: 10) {
        denseStillMotion.append(AutoWorkoutDetector.MotionPoint(ts: t0 + sec, intensity: 0.01))
    }
    let detectedStill = AutoWorkoutDetector.detect(hr: workoutHR, restingBpm: 55, motion: denseStillMotion)
    try expectEqual(detectedStill.count, 0, "Dense stationary motion must reject false workout")
}

// MARK: - 6. VitalBands (Directional + ln-HRV), IllnessSignalEngine & SleepDebt

private func testVitalBandsIllnessAndSleepDebt() throws {
    // 6a. VitalBands: +2.4σ HRV and -2.4σ RHR are favorable (NOT adverse)
    let hrvHist: [Double?] = (0..<20).map { 60.0 + Double($0 % 3 - 1) * 3.0 }
    let hrvState = Baselines.foldHistory(hrvHist.map { $0.flatMap(Baselines.hrvLn(ms:)) },
                                         cfg: Baselines.hrvLnCfg, rejectHardOutliers: false)
    let hrvSigma = Baselines.sigma(hrvState)
    let hrvPlus24 = exp(hrvState.baseline + 2.4 * hrvSigma)
    let hrvMinus24 = exp(hrvState.baseline - 2.4 * hrvSigma)

    let hrvFav = VitalBands.band(metric: .hrv, value: hrvPlus24, history: hrvHist, populationRange: 40...120)
    try expectEqual(hrvFav.status, .favorable, "+2.4σ HRV must be favorable")
    try expectEqual(hrvFav.band, .inRange, "+2.4σ HRV must not be outOfRange/adverse")

    let hrvAdv = VitalBands.band(metric: .hrv, value: hrvMinus24, history: hrvHist, populationRange: 40...120)
    try expectEqual(hrvAdv.status, .adverse, "-2.4σ HRV must be adverse")
    try expectEqual(hrvAdv.band, .outOfRange, "-2.4σ HRV must be outOfRange")

    let rhrHist: [Double?] = (0..<20).map { 55.0 + Double($0 % 3 - 1) * 1.5 }
    let rhrState = Baselines.foldHistory(rhrHist, cfg: Baselines.restingHRCfg)
    let rhrSigma = Baselines.sigma(rhrState)
    let rhrMinus24 = rhrState.baseline - 2.4 * rhrSigma
    let rhrPlus24 = rhrState.baseline + 2.4 * rhrSigma

    let rhrFav = VitalBands.band(metric: .restingHR, value: rhrMinus24, history: rhrHist, populationRange: 45...75)
    try expectEqual(rhrFav.status, .favorable, "-2.4σ RHR must be favorable")
    try expectEqual(rhrFav.band, .inRange, "-2.4σ RHR must not be outOfRange/adverse")

    let rhrAdv = VitalBands.band(metric: .restingHR, value: rhrPlus24, history: rhrHist, populationRange: 45...75)
    try expectEqual(rhrAdv.status, .adverse, "+2.4σ RHR must be adverse")

    // Skin temp remains two-sided
    let skinHist: [Double?] = Array(repeating: 0.0, count: 20)
    let skinHigh = VitalBands.band(metric: .skinTemp, value: 1.0, history: skinHist, populationRange: -0.6...0.6)
    let skinLow = VitalBands.band(metric: .skinTemp, value: -1.0, history: skinHist, populationRange: -0.6...0.6)
    try expectEqual(skinHigh.status, .adverse, "Warm skin temp out-of-range must be adverse")
    try expectEqual(skinLow.status, .adverse, "Cold skin temp out-of-range must be adverse")

    // 6b. IllnessSignalEngine: lutealPhase suppression + 2-night / fever / Mahalanobis gates
    // Score >= 50 (6.6 + 24.2 + 4.4 + 26.4 = 61.6) & signalCount == 4, while HRV-RHR D_M(2.3, 2.2) = 2.48 < 2.8.
    let moderateInputs = IllnessSignalEngine.Inputs(
        restingHR: .init(zIllnessward: 2.3),
        skinTemp: .init(zIllnessward: 3.1),
        hrv: .init(zIllnessward: 2.2),
        respiration: .init(zIllnessward: 3.2)
    )
    // Luteal phase dampens by 0.45 and suppresses
    let lutealRes = IllnessSignalEngine.evaluate(moderateInputs, context: .init(lutealPhase: true, baselineTrusted: true))
    try expectEqual(lutealRes.level, .suppressed, "lutealPhase must suppress")
    try expect(lutealRes.suppressionReasons.contains(.lutealPhase), "suppressionReasons must include lutealPhase")

    // Single moderate night (D_M < 2.8, skinTempDevC < 1.0, no priorNightElevated) stays .mild
    let dmMod = IllnessSignalEngine.mahalanobis2D(rhrIllnessZ: 2.3, hrvIllnessZ: 2.2)
    try expect(dmMod < 2.8, "Moderate inputs D_M should be < 2.8, got \(dmMod)")
    let singleNight = IllnessSignalEngine.evaluate(moderateInputs, context: .init(baselineTrusted: true, priorNightElevated: false, skinTempDevC: 0.5))
    try expectEqual(singleNight.level, .mild, "Single moderate night without fever/Mahalanobis must stay mild")

    // 2nd consecutive night raises
    let secondNight = IllnessSignalEngine.evaluateConsecutive(
        previous: (moderateInputs, .init(baselineTrusted: true)),
        current: moderateInputs,
        context: .init(baselineTrusted: true)
    )
    try expectEqual(secondNight.level, .raised, "2 consecutive elevated nights must raise")

    // Single night with skinTempDevC >= +1.0 && signalCount >= 2 raises
    let feverRaise = IllnessSignalEngine.evaluate(moderateInputs, context: .init(baselineTrusted: true, skinTempDevC: 1.1))
    try expectEqual(feverRaise.level, .raised, "Single night with skinTempDevC >= +1.0 must raise")

    // Single night with 2D covariance-adjusted Mahalanobis D_M >= 2.8 (rho = -0.65) raises
    let strongInputs = IllnessSignalEngine.Inputs(restingHR: .init(zIllnessward: 3.1), hrv: .init(zIllnessward: 3.1))
    let dmStrong = IllnessSignalEngine.mahalanobis2D(rhrIllnessZ: 3.1, hrvIllnessZ: 3.1)
    try expect(dmStrong >= 2.8, "Strong HRV-RHR inputs D_M must be >= 2.8, got \(dmStrong)")
    let mahaRaise = IllnessSignalEngine.evaluate(strongInputs, context: .init(baselineTrusted: true))
    try expectEqual(mahaRaise.level, .raised, "Mahalanobis D_M >= 2.8 must raise on single night")

    // Audit P2 regression: off-axis (rhrIllnessZ = +2.6, hrvIllnessZ = +0.01, score < 50) must NOT raise .raised!
    let offAxisInputs = IllnessSignalEngine.Inputs(
        restingHR: .init(zIllnessward: 2.6),
        skinTemp: .init(zIllnessward: 2.6),
        hrv: .init(zIllnessward: 0.01)
    )
    let dmOffAxis = IllnessSignalEngine.mahalanobis2D(rhrIllnessZ: 2.6, hrvIllnessZ: 0.01)
    try expect(dmOffAxis >= IllnessSignalEngine.mahalanobisRaiseThreshold,
               "Raw off-axis D_M(2.6, 0.01) should exceed 2.8 before firing gate, got \(dmOffAxis)")
    let offAxisRes = IllnessSignalEngine.evaluate(offAxisInputs, context: .init(baselineTrusted: true))
    try expect(offAxisRes.score < IllnessSignalEngine.raiseThreshold,
               "Off-axis composite score should be < 50, got \(offAxisRes.score)")
    try expectEqual(offAxisRes.level, .mild,
                    "Off-axis (rhr=+2.6, hrv=+0.01, score<50) must NOT trigger single-night .raised")

    // 6c. SleepDebt decays across 7-day wear gap to < 2% (clears to 0 below 10 min)
    let gapSeries: [(day: String, totalSleepMin: Double?)] = [
        ("2026-03-01", 240.0),  // 4h slept vs 8h need -> 132 min debt
        ("2026-03-09", 480.0),  // 7-day gap (Mar 2..Mar 8) -> 132 * 0.55^7 = 2.01 min -> clears to 0
    ]
    let ledger = SleepDebt.ledger(series: gapSeries, needHours: 8.0)
    try expectEqual(ledger.balanceMin, 0.0, "SleepDebt must decay across 7-day wear gap to 0")
}

// MARK: - 7. WhoopExportImporter & WhoopImporter P1 Fixes

private func testWhoopImporterP1() async throws {
    let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("noop-import-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmpDir) }

    // 7a. Loose single sleeps.csv with main sleep + nap
    let sleepsCSV = """
        Cycle start time,Cycle timezone,Sleep onset,Wake onset,Nap,Sleep performance %,Respiratory rate (rpm),Asleep duration (min),In bed duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min),Sleep efficiency %
        2026-05-01 22:30:00,UTC,2026-05-01 23:00:00,2026-05-02 07:00:00,false,90,14.2,450,480,220,110,120,30,93.75
        2026-05-02 14:00:00,UTC,2026-05-02 14:05:00,2026-05-02 14:45:00,true,100,14.0,35,40,35,0,0,5,87.5
        """
    let sleepsURL = tmpDir.appendingPathComponent("sleeps.csv")
    try sleepsCSV.write(to: sleepsURL, atomically: true, encoding: .utf8)

    let parsedSleeps = try WhoopExportImporter().import(from: sleepsURL)
    try expectEqual(parsedSleeps.sleeps.count, 2, "Loose sleeps.csv must parse both main sleep and nap")
    try expectEqual(parsedSleeps.sleeps.filter(\.isNap).count, 1, "Loose sleeps.csv preserves isNap flag")

    // 7b. Loose journal_entries.csv with "yes", "1", "Y", "no", "0"
    let journalCSV = """
        Cycle start time,Cycle timezone,Question text,Answered yes,Notes
        2026-05-01 22:30:00,UTC,Magnesium,yes,300mg
        2026-05-01 22:30:00,UTC,Late caffeine,1,
        2026-05-01 22:30:00,UTC,Sauna,Y,
        2026-05-01 22:30:00,UTC,Alcohol,no,
        2026-05-01 22:30:00,UTC,Nicotine,0,
        """
    let journalURL = tmpDir.appendingPathComponent("journal_entries.csv")
    try journalCSV.write(to: journalURL, atomically: true, encoding: .utf8)

    let store = try await WhoopStore.inMemory()
    _ = try await WhoopImporter.importExport(url: sleepsURL, into: store, deviceId: "my-whoop")
    _ = try await WhoopImporter.importExport(url: journalURL, into: store, deviceId: "my-whoop")

    let storedSleeps = try await store.sleepSessions(deviceId: "my-whoop", from: 0, to: Int.max, limit: 100)
    try expectEqual(storedSleeps.count, 2, "WhoopImporter must persist BOTH main sleep and nap")

    let storedJournal = try await store.journalEntries(deviceId: "my-whoop", from: "2026-05-01", to: "2026-05-03")
    let jMap = Dictionary(uniqueKeysWithValues: storedJournal.map { ($0.question, $0.answeredYes) })
    try expectEqual(jMap["Magnesium"], true, "journal 'yes' -> true")
    try expectEqual(jMap["Late caffeine"], true, "journal '1' -> true")
    try expectEqual(jMap["Sauna"], true, "journal 'Y' -> true")
    try expectEqual(jMap["Alcohol"], false, "journal 'no' -> false")
    try expectEqual(jMap["Nicotine"], false, "journal '0' -> false")
}

// MARK: - 8. End-to-End Store & RPCs: Split-ID Baselines, Edit Rescore, Persisted HRmax, Journal, Integrity, Backup

@MainActor
private func testEndToEndCoreRPCsAndPersistence() async throws {
    let nowTs = Int(Date().timeIntervalSince1970)
    HostTimeZone.configure(tzId: nil, tzOffsetSec: noonAnchoredFixedOffsetSec(for: nowTs), transitions: nil)
    defer { HostTimeZone.reset() }

    let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("noop-e2e-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmpDir) }

    let dbPath = tmpDir.appendingPathComponent("noop-core.sqlite").path
    let rc = ShadowSession.start(path: dbPath, deviceId: "whoop-999")
    try expectEqual(rc, 0, "ShadowSession.start")
    defer { ShadowSession.stop() }

    ShadowSession.setDevices(activeDeviceId: "whoop-999", registeredWhoopIds: ["whoop-999", "my-whoop"])
    guard let (store, _) = ShadowSession.storeAndPath, let reader = ShadowSession.reader else {
        throw CheckFailure(message: "ShadowSession store/reader unavailable")
    }

    // Seed 20 days of historical imported data under canonical "my-whoop"
    let todayKey = HostTimeZone.dayKey(forEpoch: nowTs)
    var importedRows: [DailyMetric] = []
    for back in stride(from: 20, through: 1, by: -1) {
        let day = HealthspanWindow.dayKey(todayKey, plus: -back)
        importedRows.append(DailyMetric(
            day: day, totalSleepMin: 450, efficiency: 0.91,
            deepMin: 95, remMin: 110, lightMin: 245, disturbances: 2,
            restingHr: 54 + (back % 3), avgHrv: 64.0 + Double(back % 5) * 2.0,
            recovery: 72.0, strain: 45.0, exerciseCount: 1,
            spo2Pct: 97.0, skinTempDevC: 0.0, respRateBpm: 14.4,
            skinTempC: 33.4
        ))
    }
    _ = try await store.upsertDailyMetrics(importedRows, deviceId: "my-whoop")

    // Seed today's row under live strap computed namespace "whoop-999-noop" + an unedited sleep session
    let todayMidnight = HostTimeZone.startOfDayEpoch(forDayKey: todayKey)!
    let sleepStart = todayMidnight - 3600       // 23:00 yesterday
    let sleepEnd = todayMidnight + 6 * 3600     // 06:00 today (7h)
    let stagesBefore = AnalyticsEngine.encodeStages([
        StageSegment(start: sleepStart, end: sleepStart + 2 * 3600, stage: "deep"),
        StageSegment(start: sleepStart + 2 * 3600, end: sleepStart + 4 * 3600, stage: "rem"),
        StageSegment(start: sleepStart + 4 * 3600, end: sleepEnd, stage: "light"),
    ])
    _ = try await store.upsertSleepSessions([
        CachedSleepSession(startTs: sleepStart, endTs: sleepEnd, efficiency: 0.92,
                           restingHr: 55, avgHrv: 70.0, stagesJSON: stagesBefore)
    ], deviceId: "whoop-999-noop")
    _ = try await store.upsertDailyMetrics([
        DailyMetric(day: todayKey, totalSleepMin: 420, efficiency: 0.92,
                    deepMin: 120, remMin: 120, lightMin: 180, disturbances: 1,
                    restingHr: 55, avgHrv: 70.0, recovery: 74.0, strain: 30.0,
                    exerciseCount: 0, skinTempDevC: 0.1, respRateBpm: 14.3, skinTempC: 33.5)
    ], deviceId: "whoop-999-noop")

    // 8a. CoreRead.day, read.day RPC & charge.drivers see "my-whoop" 20-day baseline when active strap is "whoop-999"!
    let beforeDay = await CoreRead.day(todayKey, reader: reader)
    try expect(beforeDay != nil, "CoreRead.day must return today")
    try expectEqual(beforeDay?.editedSleep, false, "editedSleep initially false")
    try expect((beforeDay?.chargeBaselineNights ?? 0) >= 14, "Split-ID baseline must see my-whoop history (>=14 nights)")
    try expectEqual(beforeDay?.chargeConfidence, "solid", "chargeConfidence must be solid from my-whoop baseline")
    try expectEqual(beforeDay?.feverFlagged, false, "feverFlagged false on normal night")

    let readDayJSON = await CoreCall.run("read.day", #"{"day":"\#(todayKey)"}"#)
    let readDayObj = try parseJSONDict(readDayJSON)
    try expectEqual(readDayObj["editedSleep"] as? Bool, false, "read.day RPC editedSleep initially false")
    try expectEqual(readDayObj["chargeConfidence"] as? String, "solid", "read.day RPC chargeConfidence solid")
    try expectEqual(readDayObj["feverFlagged"] as? Bool, false, "read.day RPC feverFlagged false")
    try expect(readDayObj["sleepSettled"] is Bool, "read.day RPC includes sleepSettled bool")

    let driversJSON = await CoreCall.run("charge.drivers", #"{"day":"\#(todayKey)"}"#)
    let driversObj = try parseJSONDict(driversJSON)
    try expectEqual(driversObj["confidence"] as? String, "solid", "charge.drivers confidence solid")
    try expect(((driversObj["baselineNights"] as? NSNumber)?.intValue ?? 0) >= 14, "charge.drivers baselineNights >= 14")
    try expectEqual(driversObj["feverFlagged"] as? Bool, false, "charge.drivers feverFlagged false")
    let driverList = driversObj["drivers"] as? [[String: Any]] ?? []
    try expect(!driverList.isEmpty, "charge.drivers must return non-empty driver list")

    // 8a2. stress.day RPC accepts {"day","personal"} and returns sleep-anchored window metadata + 30s_banked density
    let yesterdayKey = HealthspanWindow.dayKey(todayKey, plus: -1)
    let yesterdayMidnight = HostTimeZone.startOfDayEpoch(forDayKey: yesterdayKey)!
    let ySleepStart = yesterdayMidnight - 3600
    let ySleepEnd = yesterdayMidnight + 6 * 3600
    _ = try await store.upsertSleepSessions([
        CachedSleepSession(startTs: ySleepStart, endTs: ySleepEnd, efficiency: 0.91,
                           restingHr: 55, avgHrv: 68.0, stagesJSON: nil)
    ], deviceId: "whoop-999-noop")
    var bankedHR: [HRSample] = []
    for sec in stride(from: 6 * 3600, to: 10 * 3600, by: 30) {
        bankedHR.append(HRSample(ts: yesterdayMidnight + sec, bpm: 64 + (sec / 1800) % 4))
    }
    try await store.insert(Streams(hr: bankedHR), deviceId: "whoop-999", clock: .strapClockRaw)

    let stressDayJSON = await CoreCall.run("stress.day", #"{"day":"\#(yesterdayKey)","personal":true}"#)
    let stressDayObj = try parseJSONDict(stressDayJSON)
    try expectEqual(stressDayObj["windowSource"] as? String, "sleep_anchored", "stress.day RPC uses sleep_anchored window")
    try expectEqual(stressDayObj["densityMode"] as? String, "30s_banked", "stress.day RPC reports 30s_banked densityMode")
    try expect(stressDayObj["windowStartTs"] is NSNumber, "stress.day RPC returns windowStartTs")
    try expect(stressDayObj["windowEndTs"] is NSNumber, "stress.day RPC returns windowEndTs")
    let stressHours = stressDayObj["hours"] as? [[String: Any]] ?? []
    try expect(!stressHours.isEmpty, "stress.day RPC returns scored waking hours for 30s banked data")

    // 8b. Apply a sleep edit (shorten sleep to 5h) -> CoreRead.day immediately reflects edit AND rescoreAfterEdit succeeds
    let newEnd = todayMidnight + 4 * 3600 // 5h total instead of 7h
    let stagesEdited = AnalyticsEngine.encodeStages([
        StageSegment(start: sleepStart, end: sleepStart + 2 * 3600, stage: "deep"),
        StageSegment(start: sleepStart + 2 * 3600, end: sleepStart + 3 * 3600, stage: "rem"),
        StageSegment(start: sleepStart + 3 * 3600, end: newEnd, stage: "light"),
    ])
    _ = try await store.applySleepEdit(deviceId: "whoop-999-noop", detectedStartTs: sleepStart,
                                       newStartTs: sleepStart, newEndTs: newEnd, stagesJSON: stagesEdited)

    let editedDay = await CoreRead.day(todayKey, reader: reader)
    try expectEqual(editedDay?.editedSleep, true, "CoreRead.day must set editedSleep = true")
    try expectClose(editedDay?.sleepMinutes ?? 0, 300.0, tol: 1.0, "CoreRead.day must reflect edited sleep (300 min)")

    let rescoreJSON = await CoreCall.run("analysis.rescoreAfterEdit", #"{"day":"\#(todayKey)","days":7}"#)
    let rescoreObj = try parseJSONDict(rescoreJSON)
    try expectEqual(rescoreObj["ok"] as? Bool, true, "analysis.rescoreAfterEdit ok")
    try expectEqual(rescoreObj["day"] as? String, todayKey, "analysis.rescoreAfterEdit day")

    // 8c. Persisted HRmax survives cold launch (clearing in-memory Host caches)
    let measured = MaxHeartRate.Level(bpm: 196.0, confirmedOn: todayKey).stored
    store.setCoreHostState(measured, forKey: MaxHeartRate.measuredLevelKey)
    CoreAnalysis.clearInMemoryHostCache()
    let resolvedMax = CoreAnalysis.passHRmax(overrideBpm: 0, age: 35, store: store)
    try expectEqual(resolvedMax.wholeBpm, 196, "Persisted measured HRmax must survive cold launch")

    // 8d. journal.write ("yes"/"no"/"skip") writes ONLY under "noop-journal", never mutates "my-whoop"
    _ = try await store.upsertJournal([
        JournalEntry(day: todayKey, question: "Caffeine", answeredYes: true, notes: "imported", numericValue: nil)
    ], deviceId: "my-whoop")

    let jWriteNo = await CoreCall.run("journal.write", #"{"day":"\#(todayKey)","question":"Caffeine","state":"no"}"#)
    try expectEqual((try parseJSONDict(jWriteNo))["ok"] as? Bool, true, "journal.write no ok")

    let jDayOverridden = try parseJSONDict(await CoreCall.run("journal.day", #"{"day":"\#(todayKey)"}"#))
    let entriesOver = jDayOverridden["entries"] as? [[String: Any]] ?? []
    try expectEqual(entriesOver.first?["answeredYes"] as? Bool, false, "Native journal overrides imported on read")

    let jWriteSkip = await CoreCall.run("journal.write", #"{"day":"\#(todayKey)","question":"Caffeine","state":"skip"}"#)
    try expectEqual((try parseJSONDict(jWriteSkip))["ok"] as? Bool, true, "journal.write skip ok")

    // Imported "my-whoop" row MUST remain completely intact!
    let importedJournal = try await store.journalEntries(deviceId: "my-whoop", from: todayKey, to: todayKey)
    try expectEqual(importedJournal.count, 1, "journal.write 'skip' must leave imported 'my-whoop' row intact")
    try expectEqual(importedJournal.first?.answeredYes, true, "Imported 'my-whoop' answer unchanged")
    let nativeJournal = try await store.journalEntries(deviceId: JournalRead.nativeSource, from: todayKey, to: todayKey)
    try expectEqual(nativeJournal.count, 0, "journal.write 'skip' deletes only 'noop-journal' row")

    // 8e. db.integrityCheck RPC
    let integrityJSON = await CoreCall.run("db.integrityCheck", "{}")
    let integrityObj = try parseJSONDict(integrityJSON)
    try expectEqual(integrityObj["ok"] as? Bool, true, "db.integrityCheck ok")
    try expectEqual(integrityObj["integrity"] as? String, "ok", "db.integrityCheck integrity == ok")
    try expectEqual(integrityObj["walCheckpointed"] as? Bool, true, "db.integrityCheck walCheckpointed == true")

    // Exercise the Android bridge, not a test-supplied set of wanted entries.
    let archive = tmpDir.appendingPathComponent("test.noopbak").path
    let scratch = tmpDir.appendingPathComponent("scratch", isDirectory: true)
    let exportExtras = scratch.appendingPathComponent("export-extras", isDirectory: true)
    try FileManager.default.createDirectory(at: exportExtras, withIntermediateDirectories: true)
    let sidecars = [
        "goose_biohack.sqlite": Data("SQLite-sidecar-synthetic-payload-12345".utf8),
        "goose_prefs.json": Data(#"{"theme":"dark","units":"metric"}"#.utf8),
        "noop_link_ledger.db": Data("SQLite format 3\0synthetic-ledger".utf8),
    ]
    for (name, bytes) in sidecars {
        try bytes.write(to: exportExtras.appendingPathComponent(name))
    }
    _ = await CoreCall.run("sleep.editBase", #"{"deviceId":"whoop-999","startTs":4242,"value":"KEPT-ORIGINAL"}"#)
    let exportResult = await Task.detached {
        Bridge.exportBackup(to: archive, scratch: scratch.path, appVersion: "1.0.0", appBuild: "1")
    }.value
    try expectEqual(exportResult, "done", "Bridge.exportBackup with staged sidecars")

    // Restore in a separate session, as a receiver importing somebody else's archive would.
    ShadowSession.stop()
    let receiver = tmpDir.appendingPathComponent("receiver.sqlite").path
    try expectEqual(ShadowSession.start(path: receiver, deviceId: "whoop-999"), 0, "Receiver session")
    let importResult = await Task.detached {
        Bridge.importBackup(from: archive, scratch: scratch.path, allowOversize: false)
    }.value
    try expectEqual(importResult, "imported", "Bridge.importBackup with staged sidecars")
    let keptAfterRestore = await CoreCall.run("sleep.editBase", #"{"deviceId":"whoop-999","startTs":4242}"#)
    try expect(keptAfterRestore.contains("KEPT-ORIGINAL"), "P3: a kept original survives backup export and restore")
    let restored = CoreBackup.restoredExtrasDirectoryURL(scratch: scratch.path)
    for (name, bytes) in sidecars {
        try expectEqual(try Data(contentsOf: restored.appendingPathComponent(name)), bytes, "Restored \(name)")
    }
}

// MARK: - 9. Audit Regressions: Non-UTC HostTimeZone Alignment (LiveEffort, CoreSleepDebt, DaytimeStressMode)

private final class SpyDaytimeStressSource: DaytimeStressSource {
    let stressSourceId = "spy-strap"
    var queriedWindows: [(from: Int, to: Int)] = []
    var hrSampleCalls = 0
    /// Local hour (0...23) at which synthetic daytime HR samples are injected for every queried day window.
    var localDaytimeStartHour = 10

    func hrFingerprintUnion(from: Int, to: Int) async -> String {
        "spy:\(from):\(to)"
    }

    func hrSamples(from: Int, to: Int, limit: Int) async -> [HRSample] {
        hrSampleCalls += 1
        queriedWindows.append((from: from, to: to))
        var samples: [HRSample] = []
        // Place 60 samples per hour at 30s spacing in local hours [10..15] relative to `from` (local midnight).
        for h in localDaytimeStartHour..<(localDaytimeStartHour + 5) {
            let start = from + h * 3600
            guard start + 1800 <= to else { continue }
            for i in 0..<60 {
                samples.append(HRSample(ts: start + i * 30, bpm: 64 + (h % 3) * 2))
            }
        }
        return samples
    }

    func rrIntervals(from: Int, to: Int, limit: Int) async -> [RRInterval] { [] }
    func gravitySamplesUnion(from: Int, to: Int, limit: Int) async -> [GravitySample] { [] }
}

@MainActor
private func testNonUtcHostTimeZoneAlignment() async throws {
    defer {
        HostTimeZone.reset()
        StressLensCache.shared.clear()
    }

    // 9a. LiveEffortScore.window aligns strictly to local HostTimeZone midnight (NOT UTC midnight).
    HostTimeZone.configure(tzId: "America/New_York", tzOffsetSec: nil, transitions: nil)
    // 2026-01-15 07:30 UTC == 2026-01-15 02:30 EST -> before 04:00 logical rollover -> logical day is 2026-01-14 EST!
    let nyLateNight = Date(timeIntervalSince1970: TimeInterval(utcEpoch(2026, 1, 15, 7, 30)))
    let nyWin = LiveEffortScore.window(now: nyLateNight)
    try expectEqual(nyWin.from, utcEpoch(2026, 1, 14, 5, 0),
                    "LiveEffortScore.window in America/New_York must anchor to EST midnight (05:00 UTC)")
    try expectEqual(nyWin.to, utcEpoch(2026, 1, 15, 7, 30), "LiveEffortScore.window.to matches now")

    HostTimeZone.configure(tzId: "Asia/Singapore", tzOffsetSec: nil, transitions: nil)
    // 2026-01-14 22:00 UTC == 2026-01-15 06:00 SGT -> after 04:00 rollover -> logical day is 2026-01-15 SGT (midnight = Jan 14 16:00 UTC)!
    let sgMorning = Date(timeIntervalSince1970: TimeInterval(utcEpoch(2026, 1, 14, 22, 0)))
    let sgWin = LiveEffortScore.window(now: sgMorning)
    try expectEqual(sgWin.from, utcEpoch(2026, 1, 14, 16, 0),
                    "LiveEffortScore.window in Asia/Singapore must anchor to SGT midnight (16:00 UTC prev day)")

    // 9b. CoreSleepDebt.read under Asia/Singapore (+08:00): main sleep ending 05:00 SGT (21:00 UTC prev day)
    // and afternoon nap 14:00-15:00 SGT (06:00-07:00 UTC) MUST group on the same local day 2026-01-15 and credit the 60m nap!
    let debtStore = try await WhoopStore.inMemory()
    let debtReader = StoreReader(store: debtStore, activeDeviceId: "whoop-sg", registeredWhoopIds: ["whoop-sg"])
    let mainStart = utcEpoch(2026, 1, 14, 15, 0) // 2026-01-14 23:00 SGT
    let mainEnd   = utcEpoch(2026, 1, 14, 21, 0) // 2026-01-15 05:00 SGT (360 min; Jan 14 in UTC!)
    let napStart  = utcEpoch(2026, 1, 15, 6, 0)  // 2026-01-15 14:00 SGT
    let napEnd    = utcEpoch(2026, 1, 15, 7, 0)  // 2026-01-15 15:00 SGT (60 min; Jan 15 in UTC!)
    let mainStages = AnalyticsEngine.encodeStages([
        StageSegment(start: mainStart, end: mainStart + 2 * 3600, stage: "deep"),
        StageSegment(start: mainStart + 2 * 3600, end: mainStart + 4 * 3600, stage: "rem"),
        StageSegment(start: mainStart + 4 * 3600, end: mainEnd, stage: "light"),
    ])
    let napStages = AnalyticsEngine.encodeStages([
        StageSegment(start: napStart, end: napEnd, stage: "light"),
    ])
    _ = try await debtStore.upsertSleepSessions([
        CachedSleepSession(startTs: mainStart, endTs: mainEnd, efficiency: 0.95, restingHr: 54, avgHrv: 65, stagesJSON: mainStages),
        CachedSleepSession(startTs: napStart, endTs: napEnd, efficiency: 0.95, restingHr: 56, avgHrv: 62, stagesJSON: napStages),
    ], deviceId: "whoop-sg-noop")
    _ = try await debtStore.upsertDailyMetrics([
        DailyMetric(day: "2026-01-15", totalSleepMin: 360, efficiency: 0.95,
                    deepMin: 120, remMin: 120, lightMin: 120, disturbances: 0,
                    restingHr: 54, avgHrv: 65, recovery: 70, strain: 30, exerciseCount: 0)
    ], deviceId: "whoop-sg-noop")

    let debtNow = Date(timeIntervalSince1970: TimeInterval(utcEpoch(2026, 1, 15, 10, 0))) // 18:00 SGT
    let debtOut = await CoreSleepDebt.read(reader: debtReader, now: debtNow)
    try expectEqual(debtOut.nightCount, 1, "CoreSleepDebt should count 1 night")
    // Need = 480m, main = 360m, credited nap = 60m => credited = 420m => delta = -60m (would be -120m under UTC drift!)
    try expectClose(debtOut.deltas.first ?? 0, -60.0, tol: 1.0,
                    "CoreSleepDebt in Asia/Singapore must credit same-local-day nap (delta -60m, not -120m)")
    try expectClose(debtOut.balanceMin, -33.0, tol: 1.0,
                    "CoreSleepDebt balance should reflect credited nap (-33.0m, not -66.0m)")
    // Per-day series: the last entry is the headline, carries that day's own need, and a wider window keeps the headline.
    try expectClose(debtOut.balanceByDay.last?.balanceMin ?? 99, debtOut.balanceMin, tol: 0.01, "balanceByDay last equals balanceMin")
    try expectClose(debtOut.balanceByDay.last?.needMin ?? 0, debtOut.needMin, tol: 0.01, "balanceByDay last needMin equals needMin")
    let wideDebt = await CoreSleepDebt.read(reader: debtReader, now: debtNow, historyFrom: "2025-01-01")
    try expectClose(wideDebt.balanceMin, debtOut.balanceMin, tol: 0.01, "historyFrom must not change the headline ledger")

    // 9c. DaytimeStressMode.selected aligns to HostTimeZone across DST transitions & invalidates StressLensCache on TZ change.
    StressLensCache.shared.clear()
    let springForward2026 = Int64(utcEpoch(2026, 3, 8, 7, 0))   // 2026-03-08 02:00 EST -> 03:00 EDT
    let nyTransitions: [[Int64]] = [
        [Int64(utcEpoch(2025, 11, 2, 6, 0)), -18_000],
        [springForward2026, -14_400],
    ]
    HostTimeZone.configure(tzId: "America/New_York", tzOffsetSec: -18_000, transitions: nyTransitions)
    let spy = SpyDaytimeStressSource()
    let modeNY = await DaytimeStressMode.selected(repo: spy, dayKey: "2026-03-15", personalBaseline: true)
    guard case .baselineRelative = modeNY else {
        throw CheckFailure(message: "DaytimeStressMode.selected in America/New_York should produce baselineRelative")
    }
    try expectEqual(spy.hrSampleCalls, 30, "Initial NY fold reads 30 prior days")
    // Verify DST-exact day bounds across spring-forward (2026-03-08 is 23h; Mar 7 starts 05:00 UTC; Mar 9 starts 04:00 UTC)
    let mar7 = spy.queriedWindows.first { $0.from == utcEpoch(2026, 3, 7, 5, 0) }
    let mar8 = spy.queriedWindows.first { $0.from == utcEpoch(2026, 3, 8, 5, 0) }
    let mar9 = spy.queriedWindows.first { $0.from == utcEpoch(2026, 3, 9, 4, 0) }
    try expect(mar7 != nil && (mar7!.to - mar7!.from + 1) == 24 * 3600, "2026-03-07 EST day is 24h starting 05:00 UTC")
    try expect(mar8 != nil && (mar8!.to - mar8!.from + 1) == 23 * 3600, "2026-03-08 DST spring-forward day is 23h")
    try expect(mar9 != nil && (mar9!.to - mar9!.from + 1) == 24 * 3600, "2026-03-09 EDT day is 24h starting 04:00 UTC")

    // Repeat call in same HostTimeZone -> StressLensCache HIT (no new hrSamples reads)
    let callsAfterNY = spy.hrSampleCalls
    _ = await DaytimeStressMode.selected(repo: spy, dayKey: "2026-03-15", personalBaseline: true)
    try expectEqual(spy.hrSampleCalls, callsAfterNY, "StressLensCache must hit for unchanged HostTimeZone")

    // Travel timezone change -> StressLensCache MUST invalidate and re-query in Asia/Singapore bounds!
    HostTimeZone.configure(tzId: "Asia/Singapore", tzOffsetSec: nil, transitions: nil)
    spy.queriedWindows.removeAll()
    _ = await DaytimeStressMode.selected(repo: spy, dayKey: "2026-03-15", personalBaseline: true)
    try expect(spy.hrSampleCalls > callsAfterNY, "StressLensCache must invalidate on HostTimeZone change")
    let sgDay = spy.queriedWindows.first { $0.from == utcEpoch(2026, 3, 13, 16, 0) } // 2026-03-14 00:00 SGT
    try expect(sgDay != nil, "Post-travel DaytimeStressMode must query Asia/Singapore local day bounds (16:00 UTC)")
}

// MARK: - 10. Audit Regressions: DailyAnalysis vs CoreRead Fever Guard, Shared Epochs & Weight Calendar

@MainActor
private func testDailyAnalysisFeverEpochAndCalendarParity() async throws {
    let nowTs = Int(Date().timeIntervalSince1970)
    HostTimeZone.configure(tzId: nil, tzOffsetSec: noonAnchoredFixedOffsetSec(for: nowTs), transitions: nil)
    defer { HostTimeZone.reset() }

    let store = try await WhoopStore.inMemory()
    let deviceId = "whoop-fever-parity"
    let reader = StoreReader(store: store, activeDeviceId: deviceId, registeredWhoopIds: [deviceId, "my-whoop"])

    let todayKey = HostTimeZone.dayKey(forEpoch: nowTs)
    let feverDayKey = HealthspanWindow.dayKey(todayKey, plus: -1)

    // Seed 15 steady healthy imported nights (D-16 ... D-2) under canonical "my-whoop"
    var imported: [DailyMetric] = []
    for back in stride(from: 16, through: 2, by: -1) {
        let day = HealthspanWindow.dayKey(todayKey, plus: -back)
        imported.append(DailyMetric(
            day: day, totalSleepMin: 450, efficiency: 0.90,
            deepMin: 90, remMin: 110, lightMin: 250, disturbances: 1,
            restingHr: 54, avgHrv: 65.0, recovery: 60.0, strain: 35.0,
            exerciseCount: 0, spo2Pct: 97.0, skinTempDevC: 0.0, respRateBpm: 14.5, skinTempC: 33.4
        ))
    }
    // D-1 (yesterday): crashed HRV (18 ms) & elevated RHR (78 bpm), but NORMAL skin temp (0.0°C)
    // so ONLY the journal `userLoggedFever` flag can trigger fever skip-and-hold!
    imported.append(DailyMetric(
        day: feverDayKey, totalSleepMin: 400, efficiency: 0.85,
        deepMin: 70, remMin: 90, lightMin: 240, disturbances: 3,
        restingHr: 78, avgHrv: 18.0, recovery: 12.0, strain: 15.0,
        exerciseCount: 0, spo2Pct: 96.0, skinTempDevC: 0.0, respRateBpm: 17.0, skinTempC: 33.4
    ))
    _ = try await store.upsertDailyMetrics(imported, deviceId: "my-whoop")

    // Seed today's raw HR (54 bpm) + RR (~65 ms RMSSD) + user-edited sleep window so DailyAnalysis scores today.
    let todayMidnight = HostTimeZone.startOfDayEpoch(forDayKey: todayKey)!
    let sleepStart = todayMidnight - 3600        // 23:00 yesterday
    let sleepEnd   = todayMidnight + 5 * 3600    // 05:00 today (6h)
    var hrRows: [HRSample] = []
    var rrRows: [RRInterval] = []
    var beatIdx = 0
    for ts in stride(from: sleepStart, to: sleepEnd, by: 30) {
        hrRows.append(HRSample(ts: ts, bpm: 54))
    }
    for ts in stride(from: sleepStart + 1800, to: sleepEnd - 1800, by: 2) {
        // Alternating RR intervals (1100 ms / 1035 ms) -> successive diff = 65 ms -> RMSSD ≈ 65 ms
        let rrMs = (beatIdx % 2 == 0) ? 1100 : 1035
        beatIdx += 1
        rrRows.append(RRInterval(ts: ts, rrMs: rrMs))
    }
    try await store.insert(Streams(hr: hrRows, rr: rrRows), deviceId: deviceId, clock: .strapClockRaw)
    let sleepStages = AnalyticsEngine.encodeStages([
        StageSegment(start: sleepStart, end: sleepStart + 2 * 3600, stage: "deep"),
        StageSegment(start: sleepStart + 2 * 3600, end: sleepStart + 4 * 3600, stage: "rem"),
        StageSegment(start: sleepStart + 4 * 3600, end: sleepEnd, stage: "light"),
    ])
    _ = try await store.upsertSleepSessions([
        CachedSleepSession(startTs: sleepStart, endTs: sleepEnd, efficiency: 0.92,
                           restingHr: 54, avgHrv: 65.0, stagesJSON: sleepStages)
    ], deviceId: deviceId + "-noop")
    _ = try await store.applySleepEdit(deviceId: deviceId + "-noop", detectedStartTs: sleepStart,
                                       newStartTs: sleepStart, newEndTs: sleepEnd, stagesJSON: sleepStages)

    let profile = CoreAnalysis.Profile(age: 32, sex: "male", weightKg: 75, heightCm: 178, hrMaxOverride: 0)

    // Pass 1 (NO journal fever on D-1): D-1 crashes the EWMA baseline, inflating today's recovery score.
    let runWithoutFever = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                                                 settings: .standard, days: 5, registeredWhoopIds: [deviceId, "my-whoop"])
    guard let recWithoutFever = runWithoutFever?.charge else {
        throw CheckFailure(message: "DailyAnalysis pass without fever journal produced nil Charge")
    }

    // Pass 2 (WITH journal `Fever = yes` on D-1 under noop-journal): DailyAnalysis MUST skip D-1 identically to CoreRead!
    _ = try await store.upsertJournal([
        JournalEntry(day: feverDayKey, question: "Fever", answeredYes: true, notes: nil, numericValue: nil)
    ], deviceId: JournalRead.nativeSource)

    let runWithFever = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                                              settings: .standard, days: 5, registeredWhoopIds: [deviceId, "my-whoop"])
    guard let recWithFever = runWithFever?.charge else {
        throw CheckFailure(message: "DailyAnalysis pass with fever journal produced nil Charge")
    }
    // Skipping the crashed D-1 night keeps baseline HRV higher (~65 ms instead of dragged down), so today's Charge is LOWER!
    try expect(recWithFever < recWithoutFever - 1.0,
               "DailyAnalysis must skip userLoggedFever night in EWMA fold (withFever \(recWithFever) < withoutFever \(recWithoutFever))")

    var incremental = CoreAnalysis.Settings.standard
    incremental.rawMutation = true
    let repeatedFever = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                                              settings: incremental, days: 5, registeredWhoopIds: [deviceId, "my-whoop"])
    try expectEqual(repeatedFever?.charge, runWithFever?.charge, "incremental fever fold equals forced")
    // Verify DailyAnalysis's folded baseline matches CoreRead's fever-guarded baseline (exact parity!)
    let coreReadDrivers = await CoreRead.chargeDrivers(todayKey, reader: reader)
    try expectEqual(coreReadDrivers.baselineNights, 15,
                    "CoreRead skips userLoggedFever D-1 night, keeping 15 valid baseline nights")
    let hrvBaselineText = coreReadDrivers.drivers.first(where: { $0.label == "Heart rate variability" })?.baselineText
    try expectEqual(hrvBaselineText, "65 ms baseline",
                    "CoreRead baseline stays anchored at 65 ms when D-1 fever night is skipped")

    // With fever cleared, an open dated Rest interval excludes the same outlier. Closing
    // before its day makes that night eligible in the next fold, with identical raw inputs.
    _ = try await store.upsertJournal([
        JournalEntry(day: feverDayKey, question: "Fever", answeredYes: false, notes: nil, numericValue: nil)
    ], deviceId: JournalRead.nativeSource)
    let restOwner = SleepOverrideDevice(deviceId)!
    let restStart = HealthspanWindow.dayKey(feverDayKey, plus: -1)
    let restWindow = SleepOverrideDevice.RestWindow(deviceToken: restOwner.token, startDay: restStart, endDay: nil)
    try JournalRead.updateRestWindow(store: store, owner: restOwner, record: restWindow, now: Date())
    func restScore(_ settings: CoreAnalysis.Settings) async throws -> Double {
        let today = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                                           settings: settings, days: 5, registeredWhoopIds: [deviceId, "my-whoop"])
        guard let score = today?.charge else { throw CheckFailure(message: "missing Rest Mode score") }
        return score
    }
    let openRest = try await restScore(incremental)
    try expectEqual(openRest, try await restScore(.standard), "open Rest Mode causal fold")
    let close = HostTimeZone.startOfDayEpoch(forDayKey: feverDayKey)!
    try JournalRead.updateRestWindow(store: store, owner: restOwner, record: nil,
                                     now: Date(timeIntervalSince1970: Double(close)))
    let closedRest = try await restScore(incremental)
    try expectEqual(closedRest, try await restScore(.standard), "closed Rest Mode causal fold")
    try expect(openRest < closedRest, "closed window releases the outlying baseline night")
    // Restore the original fixture policy for the calibration witnesses below.
    try await store.registryWriter.write { db in
        _ = try WhoopStore.delete(db: db, key: restOwner.prefix(.restMode) + restStart)
        try restOwner.refreshRestModeMarker(in: db)
    }
    _ = try await store.upsertJournal([
        JournalEntry(day: feverDayKey, question: "Fever", answeredYes: true, notes: nil, numericValue: nil)
    ], deviceId: JournalRead.nativeSource)
    // 10b. Shared recalibration epochs via CoreHostStateStore (`coreHostState`):
    // Setting epochs on CoreAnalysis.run persists to `coreHostState` and CoreRead immediately sees the exact same cut!
    let cutoffDay = HealthspanWindow.dayKey(todayKey, plus: -4)
    let cutoffEpoch = Double(HostTimeZone.utcMidnightEpoch(forDayKey: cutoffDay)!)
    var recalSettings = CoreAnalysis.Settings.standard
    recalSettings.hrvBaselineEpoch = cutoffEpoch
    recalSettings.recoveryBaselineEpoch = cutoffEpoch
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                               settings: recalSettings, days: 5, registeredWhoopIds: [deviceId, "my-whoop"])

    try expectEqual(store.coreHostStateDouble(forKey: Baselines.hrvBaselineEpochKey), cutoffEpoch,
                    "CoreAnalysis persists hrvBaselineEpoch in coreHostState")
    try expectEqual(store.coreHostStateDouble(forKey: Baselines.recoveryBaselineEpochKey), cutoffEpoch,
                    "CoreAnalysis persists recoveryBaselineEpoch in coreHostState")

    // Cold-launch simulation: clear in-memory caches and confirm CoreRead reads the persisted epoch!
    CoreAnalysis.clearInMemoryHostCache()
    let recalDrivers = await CoreRead.chargeDrivers(todayKey, reader: reader)
    // Between D-4..D-1 there are 3 healthy nights (D-4, D-3, D-2) + 1 skipped fever night (D-1) => 3 valid nights!
    try expectEqual(recalDrivers.baselineNights, 3,
                    "CoreRead must read persisted coreHostState recalibration epoch (3 post-epoch valid nights)")

    // 10c. DailyAnalysis.weightByDay defaults to HostTimeZone.calendar() (non-UTC safe).
    HostTimeZone.configure(tzId: "Asia/Singapore", tzOffsetSec: nil, transitions: nil)
    let wObs = [
        CausalWeightObservation(timestamp: utcEpoch(2026, 2, 10, 12, 0), weightKg: 74.0, source: .manual),
    ]
    let resolvedWeights = DailyAnalysis.weightByDay(days: ["2026-02-10"], observations: wObs, fallbackKg: 70.0)
    try expectClose(resolvedWeights["2026-02-10"] ?? 0, 74.0, tol: 0.5,
                    "DailyAnalysis.weightByDay resolves using default HostTimeZone.calendar()")
}

// MARK: - 11. Battery Source: Kotlin DAO SQL, Swift Insert, Same-Second Multi-Source & Backup Round-Trip

private func testBatterySourceProvenanceAndRoundTrip() async throws {
    let tmpDir = FileManager.default.temporaryDirectory
        .appendingPathComponent("noop-core-check-w14-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer {
        ShadowSession.stop()
        try? FileManager.default.removeItem(at: tmpDir)
    }

    let dbPath = tmpDir.appendingPathComponent("core-w14.sqlite").path
    let deviceId = "whoop-mg-w14"
    // Recreate the immediately preceding on-disk schema before starting the real v91 migrator.
    // All other tables are identical in v90 and v91.
    do {
        let seed = try await WhoopStore(path: dbPath)
        try await seed.registryWriter.write { db in
            try db.execute(sql: """
                DROP TABLE battery;
                CREATE TABLE battery (
                    deviceId TEXT NOT NULL, ts INTEGER NOT NULL, soc DOUBLE, mv INTEGER,
                    synced INTEGER NOT NULL DEFAULT 0, charging BOOLEAN, PRIMARY KEY (deviceId, ts)
                );
                DROP TABLE hrSampleAlt;
                ALTER TABLE hrSample DROP COLUMN recv_ms;
                ALTER TABLE hrSample DROP COLUMN ts_source;
                ALTER TABLE rrInterval DROP COLUMN recv_ms;
                ALTER TABLE rrInterval DROP COLUMN ts_source;
                DELETE FROM grdb_migrations WHERE identifier = 'v92-ts-source';
                DELETE FROM grdb_migrations WHERE identifier = 'v91-battery-source';
                """)
            try db.execute(sql: """
                INSERT INTO battery (deviceId, ts, soc, mv, synced, charging) VALUES (?, ?, ?, ?, ?, ?)
                """, arguments: [deviceId, 1_736_000_000, 77.5, 3980, 1, false])
        }
    }
    try expectEqual(ShadowSession.start(path: dbPath, deviceId: deviceId), 0, "ShadowSession.start w14")
    guard let store = ShadowSession.storeAndPath?.store else {
        throw CheckFailure(message: "ShadowSession.storeAndPath nil")
    }

    // 11b. Swift StreamStore.insert + literal Kotlin CoreWhoopDao SQL at T and T+120 AND same second T.
    let t0 = 1_736_001_000
    let t120 = t0 + 120
    let swiftInserted = try await store.insert(Streams(battery: [
        BatterySample(ts: t0, soc: 84.4, mv: 4060, charging: false, source: BatterySample.sourceEvent),
        BatterySample(ts: t120, soc: 84.0, mv: nil, charging: nil, source: BatterySample.sourceCommand),
    ]), deviceId: deviceId, clock: .strapClockRaw)
    try expectEqual(swiftInserted.battery, 2, "Swift StreamStore inserts event@T and command@T+120")

    // Kotlin CoreWhoopDao SQL preserves 2A19 at T, T+120 and at a newer standard-only timestamp.
    let daoSql = "INSERT OR IGNORE INTO `battery` (`deviceId`, `ts`, `soc`, `mv`, `charging`, `synced`, `source`, `normalizedPct`) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
    let daoExec = try parseJSONDict(await CoreCall.run("sql.exec", """
        {"statements":[
            {"sql":"\(daoSql)","args":["\(deviceId)",\(t0),85.0,null,null,0,"std_2a19",85.0]},
            {"sql":"\(daoSql)","args":["\(deviceId)",\(t120),85.0,null,null,0,"std_2a19",85.0]},
            {"sql":"\(daoSql)","args":["\(deviceId)",\(t0),85.0,null,null,0,"std_2a19",85.0]},
            {"sql":"\(daoSql)","args":["\(deviceId)",\(t0),84.2,null,null,0,"command_response",84.2]},
            {"sql":"\(daoSql)","args":["\(deviceId)",\(t120 + 1),83.0,null,null,0,"std_2a19",83.0]}
        ]}
        """))
    try expectEqual(daoExec["changes"] as? [Int], [1, 1, 0, 1, 1], "DAO SQL multi-source insert & idempotent replay")

    let beforeBackup = try await store.batteryReadings(deviceId: deviceId, from: 0, to: Int.max, limit: 20)
    let expected = [
        BatterySample(ts: 1_736_000_000, soc: 77.5, mv: 3980, charging: false,
                      source: "unknown", synced: 1),
        BatterySample(ts: t0, soc: 84.4, mv: 4060, charging: false,
                      source: "battery_level_event", normalizedPct: 84.4, synced: 0),
        BatterySample(ts: t0, soc: 84.2, mv: nil, source: "command_response", normalizedPct: 84.2, synced: 0),
        BatterySample(ts: t0, soc: 85.0, mv: nil, source: "std_2a19", normalizedPct: 85.0, synced: 0),
        BatterySample(ts: t120, soc: 84.0, mv: nil, source: "command_response", normalizedPct: 84.0, synced: 0),
        BatterySample(ts: t120, soc: 85.0, mv: nil, source: "std_2a19", normalizedPct: 85.0, synced: 0),
        BatterySample(ts: t120 + 1, soc: 83.0, mv: nil, source: "std_2a19", normalizedPct: 83.0, synced: 0),
    ]
    try expectEqual(beforeBackup, expected, "Migrated legacy tuple and all new provenance tuples")

    // 11d. Deterministic latestBattery tie-break excluding std_2a19: at T+120, command_response beats std_2a19;
    // at T (if we query <= T), battery_level_event beats command_response and std_2a19!
    let latestAtT = try parseJSONDict(await CoreCall.run("sql.query", """
        {"sql":"SELECT ts, soc, source FROM battery WHERE deviceId = ? AND ts <= ? AND source <> 'std_2a19' ORDER BY ts DESC, CASE source WHEN 'battery_level_event' THEN 0 WHEN 'command_response' THEN 1 ELSE 2 END ASC LIMIT 1","args":["\(deviceId)",\(t0)]}
        """))
    let latestAtTRows = latestAtT["rows"] as? [[Any]] ?? []
    try expectEqual(latestAtTRows.first?[2] as? String, "battery_level_event",
                    "Deterministic latestBattery tie-break prefers battery_level_event over command_response")
    let swiftLatest = try await store.latestBattery(deviceId: deviceId)
    try expectEqual(swiftLatest?.ts, t120, "Swift latestBattery returns T+120")
    try expectEqual(swiftLatest?.soc, 84.0, "Swift latestBattery excludes std_2a19 (85.0) and returns command_response (84.0)")
    let legacySeries = try await store.batterySamples(deviceId: deviceId, from: 0, to: Int.max, limit: 20)
    try expectEqual(legacySeries.compactMap(\.soc), [77.5, 84.4, 84.2, 84.0], "Legacy series excludes 2A19")

    // 11e. .noopbak export/restore round-trip preserves every tagged row intact.
    let archive = tmpDir.appendingPathComponent("w14.noopbak").path
    let scratch = tmpDir.appendingPathComponent("scratch", isDirectory: true)
    try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
    let exportRes = await Task.detached {
        Bridge.exportBackup(to: archive, scratch: scratch.path, appVersion: "1.0.0", appBuild: "1")
    }.value
    try expectEqual(exportRes, "done", "w14 Bridge.exportBackup")

    ShadowSession.stop()
    let receiverPath = tmpDir.appendingPathComponent("receiver-w14.sqlite").path
    try expectEqual(ShadowSession.start(path: receiverPath, deviceId: deviceId), 0, "Receiver session w14")
    let importRes = await Task.detached {
        Bridge.importBackup(from: archive, scratch: scratch.path, allowOversize: false)
    }.value
    try expectEqual(importRes, "imported", "w14 Bridge.importBackup")

    // Reopen the restored file (importBackup atomically replaced receiverPath on disk; host restarts after restore).
    ShadowSession.stop()
    let reopened = try await WhoopStore(path: receiverPath)
    let restored = try await reopened.batteryReadings(deviceId: deviceId, from: 0, to: Int.max, limit: 20)
    try expectEqual(restored, beforeBackup, "Restored .noopbak preserves every full battery tuple")

    // 11f. Verify schema columns, default 'unknown', and 3-column PK (deviceId, ts, source) via PRAGMA table_info.
    try expectEqual(ShadowSession.start(path: receiverPath, deviceId: deviceId), 0, "Reopened session w14")
    let damagedArchive = tmpDir.appendingPathComponent("damaged.noopbak")
    try Data([0, 1, 2]).write(to: damagedArchive)
    let damagedPath = damagedArchive.path
    let refused = await Task.detached {
        Bridge.importBackup(from: damagedPath, scratch: scratch.path, allowOversize: false)
    }.value
    try expect(refused.hasPrefix("failed"), "Malformed .noopbak is refused")
    let unchanged = try await WhoopStore(path: receiverPath)
    let afterFailedRestore = try await unchanged.batteryReadings(deviceId: deviceId, from: 0, to: Int.max, limit: 20)
    try expectEqual(afterFailedRestore, beforeBackup, "Refusing damaged backup leaves the on-disk battery intact")
    let pragmaQ = try parseJSONDict(await CoreCall.run("sql.query", """
        {"sql":"PRAGMA table_info(battery)","args":[]}
        """))
    let pragmaRows = pragmaQ["rows"] as? [[Any]] ?? []
    let colNames = pragmaRows.compactMap { $0[1] as? String }
    try expectEqual(colNames, ["deviceId", "ts", "soc", "mv", "synced", "charging", "source", "normalizedPct"],
                    "v91 battery column order matches oracle")
    let sourceRow = pragmaRows.first { ($0[1] as? String) == "source" }
    try expectEqual(sourceRow?[4] as? String, "'unknown'", "v91 battery.source declares SQL DEFAULT 'unknown'")
    let pkCols = pragmaRows.compactMap { r -> (Int, String)? in
        guard let pk = r[5] as? Int, pk > 0, let name = r[1] as? String else { return nil }
        return (pk, name)
    }.sorted { $0.0 < $1.0 }.map(\.1)
    try expectEqual(pkCols, ["deviceId", "ts", "source"], "v91 battery primary key is (deviceId, ts, source)")

    // 11g. Device alias re-key preserves distinct-source peers at same ts while keeping canonical on true conflict.
    _ = try await reopened.insert(Streams(battery: [
        BatterySample(ts: t0, soc: 11.0, mv: 3600, charging: false, source: BatterySample.sourceEvent),
        BatterySample(ts: t0, soc: 83.5, mv: nil, charging: nil, source: BatterySample.sourceUnknown),
    ]), deviceId: "whoop-alias-w14", clock: .strapClockRaw)
    try DeviceRegistryStore(dbQueue: reopened.registryWriter).reKeyDeviceData(from: "whoop-alias-w14", to: deviceId)
    let afterRekey = try await reopened.batteryReadings(deviceId: deviceId, from: t0, to: t0, limit: 20)
    try expectEqual(afterRekey.compactMap(\.source), ["battery_level_event", "command_response", "std_2a19", "unknown"],
                    "reKeyDeviceData merges distinct-source peer while preserving canonical rows")
    try expectClose(afterRekey.first(where: { $0.source == "battery_level_event" })?.soc ?? 0.0, 84.4, tol: 1e-6,
                    "reKeyDeviceData keeps canonical event row over alias conflict")
    try expectEqual(afterRekey.last?.normalizedPct, 83.5, "Alias move preserves the stored normalization")

    // Both polls cross the native session queue before a single collector flush.
    let receivedAt = 1_736_005_000
    let cmd26Valid = frameFromPayload([0x01, 0x00, 0x88, 0x01], type: 36, seq: 1, cmd: 26)
    let cmd26Second = frameFromPayload([0x02, 0x01, 0x7E, 0x01], type: 36, seq: 2, cmd: 26)
    try expect(ShadowSession.send(.family(whoop5: false)), "Core queued WHOOP 4.0 family")
    try expect(ShadowSession.send(.live(cmd26Valid, receivedAt: receivedAt)), "Core queued first reply")
    try expect(ShadowSession.send(.live(cmd26Second, receivedAt: receivedAt + 120)), "Core queued second reply")
    try expect(ShadowSession.send(.flush), "Core queued live flush")
    let settled = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
    try expect(settled, "Native live flush settled")
    let colRows = try await reopened.batteryReadings(deviceId: deviceId, from: receivedAt, to: Int.max, limit: 10)
    try expectEqual(colRows.map(\.ts), [receivedAt, receivedAt + 120], "Original receipt seconds survive the native queue")
    try expectEqual(colRows.compactMap(\.source), ["command_response", "command_response"],
                    "Collector tags COMMAND_RESPONSE battery rows")
    try expectEqual(colRows.compactMap(\.normalizedPct), [39.2, 38.2], "Both cmd 26 payloads, including FAILURE(0)")

    // 11i. Swift wire bounds & pack isolation + uncapped BatteryEstimator.measuredRatePctPerHour.
    let w4Wild = parseFrame(frameFromPayload([0x01, 0x01, 0x4D, 0x04], type: 36, seq: 1, cmd: 26), family: .whoop4)
    try expect(w4Wild.parsed["battery_pct"] == nil, "4.0 cmd 26 >1100 rejected")
    let w5Wild = parseFrame(puffinCommandFrame(cmd: 26, seq: 1, payload: [1, 1, 101], type: 36), family: .whoop5)
    try expect(w5Wild.ok, "5/MG cmd 26 bound witness has a valid envelope")
    try expect(w5Wild.parsed["battery_pct"] == nil, "5/MG cmd 26 >100 rejected")
    let w4Ext = parseFrame(frameFromPayload([0x01, 0x01, 0, 0, 0, 0, 0, 0x04, 0x10], type: 36, seq: 1, cmd: 98), family: .whoop4)
    try expect(extractStreams([w4Ext], deviceClockRef: 0, wallClockRef: 1000, family: .whoop4).battery.isEmpty,
               "4.0 cmd 98 pack voltage never leaks into strap battery stream")
    let uncapped = BatteryEstimator.measuredRatePctPerHour(samples: [
        (ts: 0, soc: 25.0), (ts: 50 * 3600, soc: 17.0), (ts: 100 * 3600, soc: 9.0),
    ])
    try expectClose(uncapped ?? 0.0, 0.16, tol: 1e-9,
                    "Swift BatteryEstimator.measuredRatePctPerHour returns uncapped 0.16 pp/h")
}

// MARK: - 12. Timestamp Provenance (v92-ts-source) & Dual-Value Coexistence (#92, #93, #94, #101)

private func testTimestampProvenanceAndDualValueCoexistence() async throws {
    let tmpDir = FileManager.default.temporaryDirectory
        .appendingPathComponent("noop-core-check-w44-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer {
        ShadowSession.stop()
        try? FileManager.default.removeItem(at: tmpDir)
    }

    let dbPath = tmpDir.appendingPathComponent("core-w44.sqlite").path
    let deviceId = "whoop-mg-w44"
    let legacyTs = 1_736_100_000

    // 12a. Seed pre-v92 (v91) schema with legacy HR, R-R, and v91 battery rows, then migrate to v92-ts-source.
    do {
        let seed = try await WhoopStore(path: dbPath)
        try await seed.registryWriter.write { db in
            try db.execute(sql: """
                DROP TABLE hrSampleAlt;
                DROP TABLE hrSample;
                CREATE TABLE hrSample (
                    deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL,
                    synced INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (deviceId, ts)
                );
                DROP TABLE rrInterval;
                CREATE TABLE rrInterval (
                    deviceId TEXT NOT NULL, ts INTEGER NOT NULL, rrMs INTEGER NOT NULL,
                    seq INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0,
                    ord INTEGER, srcChannel INTEGER, tsSuspect INTEGER, transport INTEGER,
                    PRIMARY KEY (deviceId, ts, rrMs, seq)
                );
                CREATE INDEX rrInterval_source_suspect ON rrInterval (srcChannel, tsSuspect);
                DELETE FROM grdb_migrations WHERE identifier = 'v92-ts-source';
                """)
            try db.execute(sql: """
                INSERT INTO hrSample (deviceId, ts, bpm, synced) VALUES (?, ?, ?, ?)
                """, arguments: [deviceId, legacyTs, 58, 1])
            try db.execute(sql: """
                INSERT INTO rrInterval (deviceId, ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, transport)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, arguments: [deviceId, legacyTs, 840, 0, 0, 0, 6, nil, 1])
            try db.execute(sql: """
                INSERT INTO battery (deviceId, ts, soc, mv, synced, charging, source, normalizedPct)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, arguments: [deviceId, legacyTs, 81.0, 4010, 0, false, "battery_level_event", 81.0])
        }
    }

    try expectEqual(ShadowSession.start(path: dbPath, deviceId: deviceId), 0, "ShadowSession.start w44")
    guard let store = ShadowSession.storeAndPath?.store else {
        throw CheckFailure(message: "ShadowSession.storeAndPath nil")
    }

    let legacyHrQ = try parseJSONDict(await CoreCall.run("sql.query", """
        {"sql":"SELECT bpm, synced, ts_source, recv_ms FROM hrSample WHERE deviceId = ? AND ts = ?","args":["\(deviceId)",\(legacyTs)]}
        """))
    let legacyHrRow = (legacyHrQ["rows"] as? [[Any]])?.first
    try expectEqual(legacyHrRow?[0] as? Int, 58, "Legacy HR bpm preserved")
    try expectEqual(legacyHrRow?[1] as? Int, 1, "Legacy HR synced preserved")
    try expectEqual(legacyHrRow?[2] as? String, "unknown-legacy", "Legacy HR reads unknown-legacy")
    try expect(legacyHrRow?[3] is NSNull, "Legacy HR recv_ms is NULL")

    let legacyRrQ = try parseJSONDict(await CoreCall.run("sql.query", """
        {"sql":"SELECT rrMs, srcChannel, transport, ts_source, recv_ms FROM rrInterval WHERE deviceId = ? AND ts = ?","args":["\(deviceId)",\(legacyTs)]}
        """))
    let legacyRrRow = (legacyRrQ["rows"] as? [[Any]])?.first
    try expectEqual(legacyRrRow?[0] as? Int, 840, "Legacy RR rrMs preserved")
    try expectEqual(legacyRrRow?[3] as? String, "unknown-legacy", "Legacy RR reads unknown-legacy")
    try expect(legacyRrRow?[4] is NSNull, "Legacy RR recv_ms is NULL")

    let v91Bat = try await store.batteryReadings(deviceId: deviceId, from: legacyTs, to: legacyTs, limit: 5)
    try expectEqual(v91Bat.count, 1, "v91 battery row preserved across v92 migration")

    // The running native writer uses the decoded strap second when no live correction is applied.
    let frameTs = legacyTs + 20_000
    func le(_ value: UInt32, count: Int) -> [UInt8] {
        (0..<count).map { UInt8(truncatingIfNeeded: value >> ($0 * 8)) }
    }
    var type40: [UInt8] = [40, 1] + le(UInt32(frameTs), count: 4)
    type40 += [0, 0, 68, 1] + le(850, count: 2)
    let length = le(UInt32(type40.count + 4), count: 2)
    let liveFrame: [UInt8] = [0xaa] + length + [crc8(length)] + type40 + le(crc32(type40), count: 4)
    try expect(ShadowSession.send(.family(whoop5: false)), "Shadow accepted WHOOP4 family")
    try expect(ShadowSession.send(.live(liveFrame, receivedAt: frameTs + 120)), "Shadow accepted live type 40")
    try expect(ShadowSession.send(.flush), "Shadow accepted live flush")
    let flushed = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
    try expect(flushed, "Shadow completed live flush")
    try await store.registryWriter.read { db in
        for (table, valueColumn, value) in [("hrSample", "bpm", 68), ("rrInterval", "rrMs", 850)] {
            let row = try Row.fetchOne(db, sql: """
                SELECT \(valueColumn), ts_source, recv_ms FROM \(table) WHERE deviceId = ? AND ts = ?
                """, arguments: [deviceId, frameTs])
            try expectEqual(row?[valueColumn] as Int?, value, "Shadow type-40 \(table) kept the strap second")
            try expectEqual(row?["ts_source"] as String?, "strap-clock-raw", "Shadow type-40 \(table) raw tag")
            try expect((row?["recv_ms"] as Int64?) == nil, "Shadow type-40 \(table) has no phone receipt")
        }
    }

    // 12b. Negative DML rejection: NULL, '', bogus, phone-receipt without recv_ms, unknown-legacy with recv_ms.
    let hrDaoSql = "INSERT INTO `hrSample` (`deviceId`, `ts`, `bpm`, `synced`, `ts_source`, `recv_ms`) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(`deviceId`, `ts`) DO NOTHING"
    let badPayloads = [
        """
        {"statements":[{"sql":"\(hrDaoSql)","args":["\(deviceId)",\(legacyTs + 1),60,0,null,null]}]}
        """,
        """
        {"statements":[{"sql":"\(hrDaoSql)","args":["\(deviceId)",\(legacyTs + 2),60,0,"",null]}]}
        """,
        """
        {"statements":[{"sql":"\(hrDaoSql)","args":["\(deviceId)",\(legacyTs + 3),60,0,"bogus",null]}]}
        """,
        """
        {"statements":[{"sql":"\(hrDaoSql)","args":["\(deviceId)",\(legacyTs + 4),60,0,"phone-receipt",null]}]}
        """,
        """
        {"statements":[{"sql":"\(hrDaoSql)","args":["\(deviceId)",\(legacyTs + 5),60,0,"phone-receipt",0]}]}
        """,
        """
        {"statements":[{"sql":"\(hrDaoSql)","args":["\(deviceId)",\(legacyTs + 6),60,0,"unknown-legacy",1736100006000]}]}
        """,
    ]
    for (idx, payload) in badPayloads.enumerated() {
        let res = try parseJSONDict(await CoreCall.run("sql.exec", payload))
        try expectEqual(res["error"] as? String, "sql", "Negative DML #\(idx) must error")
    }

    var threwMissingRecv = false
    do {
        _ = try await store.insert(Streams(hr: [HRSample(ts: legacyTs + 10, bpm: 62)]),
                                   deviceId: deviceId, clock: .phoneReceipt)
    } catch WriteClockError.missingReceiveTime {
        threwMissingRecv = true
    }
    try expect(threwMissingRecv, "Swift insert(.phoneReceipt) without recvMs throws WriteClockError.missingReceiveTime")

    // 12c. Legacy primary row ignores history replay and writes ZERO hrSampleAlt rows.
    let overLegacy = try await store.insert(Streams(hr: [HRSample(ts: legacyTs, bpm: 99)]),
                                            deviceId: deviceId, clock: .strapClockRaw)
    try expectEqual(overLegacy.hr, 0, "History over legacy primary is ignored")
    let altAfterLegacyQ = try parseJSONDict(await CoreCall.run("sql.query", """
        {"sql":"SELECT COUNT(*) FROM hrSampleAlt WHERE deviceId = ? AND ts = ?","args":["\(deviceId)",\(legacyTs)]}
        """))
    try expectEqual((altAfterLegacyQ["rows"] as? [[Any]])?.first?.first as? Int, 0,
                    "Legacy primary writes zero hrSampleAlt rows")

    // 12d. R-R write-once provenance across transport & srcChannel promotion.
    let rrTs = legacyTs + 50
    let rrRx: Int64 = Int64(rrTs) * 1000 + 321
    _ = try await store.insert(Streams(rr: [
        RRInterval(ts: rrTs, rrMs: 800, srcChannel: .whoop5Standard, transport: .whoopRealtime, recvMs: rrRx)
    ]), deviceId: deviceId, clock: .phoneReceipt)
    _ = try await store.insert(Streams(rr: [
        RRInterval(ts: rrTs, rrMs: 800, srcChannel: .whoop5Historical, transport: .whoopHistorical)
    ]), deviceId: deviceId, clock: .strapClockRaw)
    let rrPromQ = try parseJSONDict(await CoreCall.run("sql.query", """
        {"sql":"SELECT srcChannel, transport, ts_source, recv_ms FROM rrInterval WHERE deviceId = ? AND ts = ?","args":["\(deviceId)",\(rrTs)]}
        """))
    let rrPromRow = (rrPromQ["rows"] as? [[Any]])?.first
    try expectEqual(rrPromRow?[0] as? Int, 5, "RR srcChannel promoted to whoop5Historical")
    try expectEqual(rrPromRow?[1] as? Int, 2, "RR transport promoted to whoopHistorical")
    try expectEqual(rrPromRow?[2] as? String, "phone-receipt", "RR ts_source stays write-once")
    try expectEqual((rrPromRow?[3] as? NSNumber)?.int64Value, rrRx, "RR recv_ms stays write-once")

    // 12e. Dual-value #101 in BOTH arrival orders: 10s live + 10s history, 3 differing BPMs.
    let baseA = legacyTs + 1000
    let liveRowsA = (0..<10).map { i in
        HRSample(ts: baseA + i, bpm: 70 + i, recvMs: Int64(baseA + i) * 1000 + 450)
    }
    let histRowsA = (0..<10).map { i in
        let delta = (i == 2 || i == 5 || i == 8) ? 3 : 0
        return HRSample(ts: baseA + i, bpm: 70 + i + delta)
    }
    let liveInsA = try await store.insert(Streams(hr: liveRowsA), deviceId: deviceId, clock: .phoneReceipt)
    try expectEqual(liveInsA.hr, 10, "Live-first inserts 10 primary rows")
    let histInsA = try await store.insert(Streams(hr: histRowsA), deviceId: deviceId, clock: .strapClockRaw)
    try expectEqual(histInsA.hr, 0, "History-second ignores all 10 primary conflicts")
    let diffA = try await store.hrDifferingSeconds(deviceId: deviceId, from: baseA, to: baseA + 9)
    try expectEqual(diffA, 3, "Live-first hrDifferingSeconds == 3")

    // Reverse order (history-first, then live-second) on a second deviceId.
    let devB = "whoop-mg-w44-rev"
    let histInsB = try await store.insert(Streams(hr: histRowsA), deviceId: devB, clock: .strapClockRaw)
    try expectEqual(histInsB.hr, 10, "History-first inserts 10 primary rows")
    let liveInsB = try await store.insert(Streams(hr: liveRowsA), deviceId: devB, clock: .phoneReceipt)
    try expectEqual(liveInsB.hr, 0, "Live-second ignores all 10 primary conflicts")
    let diffB = try await store.hrDifferingSeconds(deviceId: devB, from: baseA, to: baseA + 9)
    try expectEqual(diffB, 3, "History-first hrDifferingSeconds == 3")

    // Idempotent replay writes no extra side rows.
    _ = try await store.insert(Streams(hr: histRowsA), deviceId: deviceId, clock: .strapClockRaw)
    try await store.registryWriter.read { db in
        for (id, primary, alternate) in [(deviceId, liveRowsA, histRowsA), (devB, histRowsA, liveRowsA)] {
            let rows = try Row.fetchAll(db, sql: """
                SELECT h.ts, h.bpm, h.recv_ms, a.rowid AS altRowid, a.bpm AS altBpm, a.recv_ms AS altReceipt
                  FROM hrSample h JOIN hrSampleAlt a USING (deviceId, ts)
                 WHERE h.deviceId = ? AND h.ts BETWEEN ? AND ? ORDER BY h.ts
                """, arguments: [id, baseA, baseA + 9])
            try expectEqual(rows.map { $0["ts"] as Int }, primary.map(\.ts), "10 paired seconds for \(id)")
            try expectEqual(rows.map { $0["bpm"] as Int }, primary.map(\.bpm), "Primary BPM unchanged for \(id)")
            try expectEqual(rows.map { $0["recv_ms"] as Int64? }, primary.map(\.recvMs), "Primary receives for \(id)")
            try expectEqual(rows.map { $0["altBpm"] as Int }, alternate.map(\.bpm), "All alternate BPMs for \(id)")
            try expectEqual(rows.map { $0["altReceipt"] as Int64? }, alternate.map(\.recvMs), "Alternate receives for \(id)")
            try expect(rows.allSatisfy { ($0["altRowid"] as Int64) > 0 }, "hrSampleAlt has rowids")
        }
    }

    // Multiple distinct alt sources differing on the same second count ONCE via COUNT(DISTINCT a.ts).
    let devMulti = "whoop-mg-w44-multi"
    let multiTs = baseA + 500
    _ = try await store.insert(
        Streams(hr: [HRSample(ts: multiTs, bpm: 70, recvMs: Int64(multiTs) * 1000 + 100)]),
        deviceId: devMulti, clock: .phoneReceipt
    )
    _ = try await store.insert(Streams(hr: [HRSample(ts: multiTs, bpm: 74)]),
                               deviceId: devMulti, clock: .strapClockRaw)
    _ = try await store.insert(Streams(hr: [HRSample(ts: multiTs, bpm: 76)]),
                               deviceId: devMulti, clock: .strapClockCorrected)
    let multiDiff = try await store.hrDifferingSeconds(deviceId: devMulti, from: multiTs, to: multiTs)
    try expectEqual(multiDiff, 1, "Two differing alt sources on one second count once")

    // 12f. Alias re-key & delete cover hrSampleAlt; .noopbak round-trip preserves hrSampleAlt.
    try DeviceRegistryStore(dbQueue: store.registryWriter).reKeyDeviceData(from: devB, to: "whoop-mg-w44-moved")
    let diffMoved = try await store.hrDifferingSeconds(deviceId: "whoop-mg-w44-moved", from: baseA, to: baseA + 9)
    try expectEqual(diffMoved, 3, "reKeyDeviceData moves hrSampleAlt rows")
    try DeviceRegistryStore(dbQueue: store.registryWriter).deleteAllData(deviceId: "whoop-mg-w44-moved")
    let altAfterDelete = try await store.registryWriter.read { db in
        try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM hrSampleAlt WHERE deviceId = 'whoop-mg-w44-moved'")
    }
    try expectEqual(altAfterDelete, 0, "deleteAllData clears hrSampleAlt rows without relying on the HR join")

    // 12g. .noopbak backup/restore round-trip preserves ts_source, recv_ms, and hrSampleAlt.
    let archive = tmpDir.appendingPathComponent("w44.noopbak").path
    let scratch = tmpDir.appendingPathComponent("scratch", isDirectory: true)
    try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
    let exportRes = await Task.detached {
        Bridge.exportBackup(to: archive, scratch: scratch.path, appVersion: "1.0.0", appBuild: "1")
    }.value
    try expectEqual(exportRes, "done", "w44 Bridge.exportBackup")
    ShadowSession.stop()
    let receiverPath = tmpDir.appendingPathComponent("receiver-w44.sqlite").path
    try expectEqual(ShadowSession.start(path: receiverPath, deviceId: deviceId), 0, "Receiver session w44")
    let importRes = await Task.detached {
        Bridge.importBackup(from: archive, scratch: scratch.path, allowOversize: false)
    }.value
    try expectEqual(importRes, "imported", "w44 Bridge.importBackup")
    ShadowSession.stop()
    let restoredStore = try await WhoopStore(path: receiverPath)
    let diffRestored = try await restoredStore.hrDifferingSeconds(deviceId: deviceId, from: baseA, to: baseA + 9)
    try expectEqual(diffRestored, 3, "Restored .noopbak preserves hrSampleAlt and hrDifferingSeconds")

    // 12h. RoomStoreAdoption copies legacy Room v42 HR/RR rows as unknown-legacy with zero drops.
    let roomPath = tmpDir.appendingPathComponent("room-v42-w44.sqlite").path
    do {
        let roomQ = try DatabaseQueue(path: roomPath)
        try await roomQ.write { db in
            try db.execute(sql: """
                CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT);
                CREATE TABLE android_metadata (locale TEXT);
                PRAGMA user_version = 42;
                CREATE TABLE hrSample (deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL,
                    synced INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (deviceId, ts));
                CREATE TABLE rrInterval (deviceId TEXT NOT NULL, ts INTEGER NOT NULL, rrMs INTEGER NOT NULL,
                    seq INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (deviceId, ts, rrMs, seq));
                """)
            try db.execute(sql: "INSERT INTO hrSample VALUES ('S', 1760054400, 61, 0), ('S', 1760054401, 62, 0)")
            try db.execute(sql: "INSERT INTO rrInterval VALUES ('S', 1760054400, 980, 0, 0)")
        }
        try roomQ.close()
    }
    let adoptStore = try await WhoopStore(path: tmpDir.appendingPathComponent("adopt-w44.sqlite").path)
    let adoptReport = try await adoptStore.adoptRoomStore(atPath: roomPath)
    try expectEqual(adoptReport.copiedRows["hrSample"], 2, "RoomStoreAdoption copies both legacy HR rows")
    try expectEqual(adoptReport.copiedRows["rrInterval"], 1, "RoomStoreAdoption copies legacy RR row")
    let adoptedHrSources = try await adoptStore.registryWriter.read { db in
        try String.fetchAll(db, sql: "SELECT ts_source FROM hrSample WHERE deviceId = 'S'")
    }
    try expectEqual(adoptedHrSources, ["unknown-legacy", "unknown-legacy"], "Adopted Room HR rows read unknown-legacy")

    // 12i. WhoopRowFold moves hrSampleAlt onto canonical my-whoop & TimestampHeal purges bad-clock alt rows.
    let foldStore = try await WhoopStore.inMemory()
    let goodTs = 1_736_300_000
    let badTs = 100
    _ = try await foldStore.insert(
        Streams(hr: [
            HRSample(ts: goodTs, bpm: 70, recvMs: Int64(goodTs) * 1000 + 100),
            HRSample(ts: badTs, bpm: 71, recvMs: 100_100),
        ]),
        deviceId: "whoop-alias-fold",
        clock: .phoneReceipt
    )
    _ = try await foldStore.insert(
        Streams(hr: [HRSample(ts: goodTs, bpm: 75), HRSample(ts: badTs, bpm: 76)]),
        deviceId: "whoop-alias-fold",
        clock: .strapClockRaw
    )
    try WhoopRowFold.fold(writer: foldStore.registryWriter, identityFrom: nil)
    let diffAfterFold = try await foldStore.hrDifferingSeconds(deviceId: "my-whoop", from: 0, to: goodTs + 10)
    try expectEqual(diffAfterFold, 2, "WhoopRowFold moves hrSampleAlt onto my-whoop")
    let healRes = try await foldStore.healImplausibleTimestamps(now: goodTs + 3600, todayLocalDayKey: "2025-01-08")
    try expect(healRes.didChange, "TimestampHeal purges bad-clock rows")
    let remainingAlt = try await foldStore.registryWriter.read { db in
        try Int.fetchAll(db, sql: "SELECT ts FROM hrSampleAlt WHERE deviceId = 'my-whoop'")
    }
    try expectEqual(remainingAlt, [goodTs], "TimestampHeal purges bad-clock hrSampleAlt and preserves valid rows")

    // 12j. Swift Collector standard HR & StandardHRMapping stamp phone-receipt + exact recvMs on HR and spread RR.
    let collectorStore = try await WhoopStore.inMemory()
    let collectorRx: Int64 = 1_736_400_000_997
    let collector = await MainActor.run {
        let c = Collector(store: collectorStore, deviceId: "whoop-col")
        c.ingestStandardHR(hr: 67, rr: [800, 810], contact: .supportedDetected,
                           family: .whoop5, atRecvMs: collectorRx)
        return c
    }
    await collector.flushStandardHR()
    let colHrRow = try await collectorStore.registryWriter.read { db in
        try Row.fetchOne(db, sql: "SELECT ts, bpm, ts_source, recv_ms FROM hrSample WHERE deviceId = 'whoop-col'")
    }
    try expectEqual(colHrRow?["ts"] as Int?, Int(collectorRx / 1000), "Collector standard HR ts == recvMs / 1000")
    try expectEqual(colHrRow?["ts_source"] as String?, "phone-receipt", "Collector standard HR ts_source")
    try expectEqual(colHrRow?["recv_ms"] as Int64?, collectorRx, "Collector standard HR exact recv_ms")
    let colRrRows = try await collectorStore.registryWriter.read { db in
        try Row.fetchAll(db, sql: "SELECT ts, ts_source, recv_ms FROM rrInterval WHERE deviceId = 'whoop-col' ORDER BY ts")
    }
    try expectEqual(colRrRows.count, 2, "Collector standard HR persists both spread RR rows")
    try expectEqual(colRrRows.map { $0["ts"] as Int }, [Int(collectorRx / 1000) - 1, Int(collectorRx / 1000)],
                    "Collector spreads standard beats without inventing a receipt time")
    for r in colRrRows {
        try expectEqual(r["ts_source"] as String?, "phone-receipt", "Collector standard RR ts_source")
        try expectEqual(r["recv_ms"] as Int64?, collectorRx, "Collector standard RR exact recv_ms")
    }
    let stdMapped = StandardHRMapping.samples(fromHR: 64, rr: [900], contact: .supportedDetected, atRecvMs: collectorRx)
    let stdMappedIns = try await collectorStore.insert(stdMapped, deviceId: "std-map", clock: .phoneReceipt)
    try expectEqual(stdMappedIns.hr, 1, "StandardHRMapping atRecvMs inserts HR under phone-receipt")
    try expectEqual(stdMappedIns.rr, 1, "StandardHRMapping atRecvMs inserts RR under phone-receipt")

    let correctedTs = frameTs + 120
    await MainActor.run {
        collector.clockRef = ClockRef(device: frameTs, wall: correctedTs)
        collector.ingest(liveFrame, receivedAt: correctedTs)
    }
    await collector.flush()
    try await collectorStore.registryWriter.read { db in
        for (table, valueColumn, value) in [("hrSample", "bpm", 68), ("rrInterval", "rrMs", 850)] {
            let row = try Row.fetchOne(db, sql: """
                SELECT \(valueColumn), ts_source, recv_ms FROM \(table) WHERE deviceId = 'whoop-col' AND ts = ?
                """, arguments: [correctedTs])
            try expectEqual(row?[valueColumn] as Int?, value, "Corrected type-40 \(table) kept the mapped second")
            try expectEqual(row?["ts_source"] as String?, "strap-clock-corrected", "Corrected type-40 \(table) tag")
            try expect((row?["recv_ms"] as Int64?) == nil, "Corrected type-40 \(table) has no phone receipt")
        }
    }

    // 12k. Schema oracle (columns, notNull, default, PK) & CoreWhoopDao column lockstep check.
    let pkgRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent()
    let oracleURL = pkgRoot.appendingPathComponent("WhoopStore/Tests/WhoopStoreTests/Resources/schema_oracle.json")
    do {
        let oracleData = try Data(contentsOf: oracleURL)
        guard let oracleObj = try JSONSerialization.jsonObject(with: oracleData) as? [String: Any],
              let oracleMigrations = oracleObj["grdbMigrations"] as? [String] else {
            throw CheckFailure(message: "Missing GRDB schema oracle migrations")
        }
        let appliedMigrations = try await collectorStore.registryWriter.read { db in
            try String.fetchAll(db, sql: "SELECT identifier FROM grdb_migrations ORDER BY rowid")
        }
        try expectEqual(appliedMigrations, oracleMigrations,
                        "GRDB migrations match schema_oracle.json verbatim")
        let tablesObj = oracleObj["tables"] as? [String: [String: Any]] ?? [:]
        try await collectorStore.registryWriter.read { db in
            for tableName in ["hrSample", "rrInterval", "hrSampleAlt"] {
                let pragmaCols = try Row.fetchAll(db, sql: "PRAGMA table_info(\(tableName))")
                let oracleCols = tablesObj[tableName]?["columns"] as? [[String: Any]] ?? []
                let actualNames = pragmaCols.compactMap { $0["name"] as String? }
                let oracleNames = oracleCols.compactMap { $0["name"] as? String }
                try expectEqual(actualNames, oracleNames, "Oracle columns match PRAGMA table_info(\(tableName))")
                for (actual, expected) in zip(pragmaCols, oracleCols) {
                    let colName = actual["name"] as String? ?? ""
                    try expectEqual(actual["type"] as String?, expected["affinity"] as? String,
                                    "Oracle type \(tableName).\(colName)")
                    let actualNotNull = (actual["notnull"] as Int?) == 1
                    let expectedNotNull = expected["notNull"] as? Bool ?? false
                    try expectEqual(actualNotNull, expectedNotNull, "Oracle notNull \(tableName).\(colName)")
                    let actualDefault = actual["dflt_value"] as String?
                    let expectedDefault = expected["default"] as? String
                    try expectEqual(actualDefault, expectedDefault, "Oracle default \(tableName).\(colName)")
                }
                let actualPk = try db.primaryKey(tableName).columns
                let expectedPk = tablesObj[tableName]?["primaryKey"] as? [String] ?? []
                try expectEqual(actualPk, expectedPk, "Oracle primaryKey \(tableName)")
            }
        }
    }
    let daoURL = pkgRoot.deletingLastPathComponent()
        .appendingPathComponent("android/app/src/main/java/com/noop/data/CoreWhoopDao.kt")
    do {
        let daoSrc = try String(contentsOf: daoURL, encoding: .utf8)
        let schema: [String: Set<String>] = try await collectorStore.registryWriter.read { db in
            let tables = try String.fetchAll(db, sql: "SELECT name FROM sqlite_master WHERE type = 'table'")
            var out: [String: Set<String>] = [:]
            for t in tables { out[t] = Set(try db.columns(in: t).map(\.name)) }
            return out
        }
        let insertRegex = try NSRegularExpression(pattern: #"(?:INSERT|REPLACE)[A-Z ]* INTO `(\w+)` \(([^)]*)\)"#)
        let ns = daoSrc as NSString
        var checkedCols = 0
        for m in insertRegex.matches(in: daoSrc, range: NSRange(location: 0, length: ns.length)) {
            let tbl = ns.substring(with: m.range(at: 1))
            guard let known = schema[tbl] else {
                throw CheckFailure(message: "CoreWhoopDao writes unknown table \(tbl)")
            }
            for part in ns.substring(with: m.range(at: 2)).split(separator: ",") {
                let col = part.trimmingCharacters(in: CharacterSet(charactersIn: " `"))
                if col.isEmpty { continue }
                checkedCols += 1
                if !known.contains(col) {
                    throw CheckFailure(message: "CoreWhoopDao writes unknown column \(tbl).\(col)")
                }
            }
        }
        try expect(checkedCols > 100, "AndroidDaoColumns lockstep checked >100 columns")
    }
}

// MARK: - 13. W5.2 HRV/RHR Parity Oracle, 900-Day Baseline Safety & Stale-Shadow Clear (#66)

private func jsonValuesAgree(_ expected: Any, _ actual: Any, path: String, tol: Double = 1e-6) -> String? {
    switch (expected, actual) {
    case (is NSNull, is NSNull): return nil
    case (let e as NSNumber, let a as NSNumber):
        if CFGetTypeID(e) == CFBooleanGetTypeID() || CFGetTypeID(a) == CFBooleanGetTypeID() {
            return CFGetTypeID(e) == CFGetTypeID(a) && e.boolValue == a.boolValue
                ? nil : "\(path): expected \(e), got \(a)"
        }
        let x = e.doubleValue, y = a.doubleValue
        let component = path.split(separator: ".").last ?? ""
        let discrete = component.hasPrefix("classes[") || component.hasPrefix("n") && !component.hasPrefix("nn")
            || component.hasPrefix("beats") || component.hasPrefix("windows") || component.hasSuffix("Seconds")
            || component.hasSuffix("Reason") || component == "ruleVersion" || component == "affectedOriginals"
        return (discrete ? x == y : abs(x - y) <= tol) ? nil : "\(path): expected \(x), got \(y)"
    case (let e as String, let a as String):
        return e == a ? nil : "\(path): expected \(e), got \(a)"
    case (let e as [Any], let a as [Any]):
        guard e.count == a.count else { return "\(path): expected \(e.count) items, got \(a.count)" }
        for (idx, pair) in zip(e, a).enumerated() {
            if let d = jsonValuesAgree(pair.0, pair.1, path: "\(path)[\(idx)]", tol: tol) { return d }
        }
        return nil
    case (let e as [String: Any], let a as [String: Any]):
        guard Set(e.keys) == Set(a.keys) else { return "\(path): keys differ" }
        for (k, v) in e {
            if let d = jsonValuesAgree(v, a[k]!, path: "\(path).\(k)", tol: tol) { return d }
        }
        return nil
    default:
        return "\(path): expected \(expected), got \(actual)"
    }
}

// MARK: - 13. W5.5 Effort Curve Freeze, 4 Committed Oracles & Read-Only RPCs (#69)

private func oracleValuesDiffer(_ expected: Any, _ actual: Any, _ path: String) -> String? {
    switch (expected, actual) {
    case (is NSNull, is NSNull): return nil
    case (let e as NSNumber, let a as NSNumber):
        let eBool = CFGetTypeID(e) == CFBooleanGetTypeID()
        let aBool = CFGetTypeID(a) == CFBooleanGetTypeID()
        if eBool || aBool {
            return eBool && aBool && e.boolValue == a.boolValue ? nil : "\(path): expected \(e), got \(a)"
        }
        let x = e.doubleValue, y = a.doubleValue
        if path.hasSuffix(".load") || path.hasSuffix(".coverage") {
            return abs(x - y) <= 1e-6 ? nil : "\(path): expected \(x), got \(y)"
        }
        if path.hasSuffix(".value") {
            return (x * 100).rounded() == (y * 100).rounded() && abs(x - y) <= 1e-9
                ? nil : "\(path): expected score \(x), got \(y)"
        }
        return x == y ? nil : "\(path): expected \(x), got \(y)"
    case (let e as String, let a as String):
        return e == a ? nil : "\(path): expected \(e), got \(a)"
    case (let e as [Any], let a as [Any]):
        guard e.count == a.count else { return "\(path): expected \(e.count) items, got \(a.count)" }
        for (idx, pair) in zip(e, a).enumerated() {
            if let d = oracleValuesDiffer(pair.0, pair.1, "\(path)[\(idx)]") { return d }
        }
        return nil
    case (let e as [String: Any], let a as [String: Any]):
        guard Set(e.keys) == Set(a.keys) else {
            return "\(path): keys differ expected=\(Set(e.keys).sorted()) actual=\(Set(a.keys).sorted())"
        }
        for k in e.keys.sorted() {
            if let d = oracleValuesDiffer(e[k]!, a[k]!, "\(path).\(k)") { return d }
        }
        return nil
    default:
        return "\(path): expected \(expected), got \(actual)"
    }
}

private func evalHrvRhrOracleInput(_ input: [String: Any]) throws -> Any {
    func nn(_ v: Any?) -> Any { v ?? NSNull() }
    guard let kind = input["kind"] as? String else {
        throw CheckFailure(message: "Missing kind in HRVAnalyzer.hrv_rhr case")
    }
    switch kind {
    case "arithmetic":
        let nnArr = (input["nn"] as! [NSNumber]).map(\.doubleValue)
        let contig = input["contiguous"] as! [Bool]
        return [
            "rmssd": nn(HRVAnalyzer.rmssdGapAware(nnArr, contig)),
            "sdnn": nn(HRVAnalyzer.sdnnRaw(nnArr)),
            "pnn50": nn(HRVAnalyzer.pnn50GapAware(nnArr, contig)),
            "jitterR1": nn(HRVArtefacts.lag1DiffAutocorrelation(nnArr, contig)),
        ]
    case "features":
        let qs = (input["quantileSample"] as! [NSNumber]).map(\.doubleValue)
        let rr = (input["rr"] as! [NSNumber]).map(\.doubleValue)
        let idxs = (input["indices"] as! [NSNumber]).map(\.intValue)
        let feat = HRVArtefacts.computeFeatures(rr)
        return [
            "q25": HRVArtefacts.linearQuantile(qs, p: 0.25),
            "q75": HRVArtefacts.linearQuantile(qs, p: 0.75),
            "m": idxs.map { feat.m[$0] },
            "th1": idxs.map { feat.th1[$0] },
            "th2": idxs.map { feat.th2[$0] },
        ]
    case "artefacts":
        let rr = (input["rr"] as! [NSNumber]).map(\.doubleValue)
        let dropOnly = input["dropOnly"] as? Bool ?? false
        let res: HRVArtefacts.CleanResult
        if let rawOv = input["overrideClasses"] as? [NSNumber] {
            let classes = rawOv.map { HRVArtefacts.BeatClass(rawValue: $0.intValue)! }
            res = HRVArtefacts.correct(rr, classes: classes, dropOnly: dropOnly)
        } else {
            res = HRVArtefacts.clean(rr, dropOnly: dropOnly)
        }
        return [
            "classes": res.classes.map(\.rawValue),
            "nn": res.series.nn,
            "contiguous": res.series.contiguous,
            "isObserved": res.isObserved,
            "rmssd": nn(HRVAnalyzer.rmssdGapAware(res.series.nn, res.series.contiguous)),
            "elapsedSum": res.series.nn.reduce(0.0, +),
            "counts": [
                "nInput": res.counts.nInput,
                "nObservedNormal": res.counts.nObservedNormal,
                "nReconstructed": res.counts.nReconstructed,
                "nEctopic": res.counts.nEctopic,
                "nMissed": res.counts.nMissed,
                "nExtra": res.counts.nExtra,
                "nLongShort": res.counts.nLongShort,
                "nRangeRejected": res.counts.nRangeRejected,
                "affectedOriginalCount": res.counts.affectedOriginalCount,
            ],
        ]
    case "nightly":
        let sessions = (input["sessions"] as! [[Any]]).map { row -> SleepSession in
            SleepSession(
                start: (row[0] as! NSNumber).intValue,
                end: (row[1] as! NSNumber).intValue,
                efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil,
                hrOnly: (row[2] as! Bool)
            )
        }
        var quarantined: [Int] = []
        let rr = (input["rr"] as! [[Any]]).compactMap { row -> RRInterval? in
            let ts = (row[0] as! NSNumber).intValue
            if row.count > 4, (row[4] as? NSNumber)?.intValue == 1 {
                quarantined.append(ts)
                return nil
            }
            let ms = (row[1] as! NSNumber).intValue
            let ord = (row[2] as? NSNumber)?.intValue
            let ch = (row[3] as? NSNumber).flatMap { RRSourceChannel(rawValue: $0.intValue) }
            return RRInterval(ts: ts, rrMs: ms, srcChannel: ch, ord: ord)
        }
        let hrSamples = (input["hr"] as! [[NSNumber]]).map { HRSample(ts: $0[0].intValue, bpm: $0[1].intValue) }
        let aux = (input["aux"] as! [[Any]]).map { row -> V18AuxSample in
            V18AuxSample(
                ts: (row[0] as! NSNumber).intValue,
                hrQualityFlags: (row[1] as? NSNumber)?.intValue,
                opticalBaselineA: row.count > 4 ? (row[4] as? NSNumber)?.intValue : nil,
                opticalBaselineB: row.count > 5 ? (row[5] as? NSNumber)?.intValue : nil,
                opticalAmpA: (row[2] as? NSNumber)?.intValue,
                opticalAmpB: (row[3] as? NSNumber)?.intValue
            )
        }
        let sleepState = (input["sleepState"] as! [[Any]]).map { row -> SleepStateSample in
            SleepStateSample(
                ts: (row[0] as! NSNumber).intValue,
                state: (row[1] as! NSNumber).intValue,
                rawByte: (row[2] as? NSNumber)?.intValue
            )
        }
        let wristOff = (input["wristOff"] as! [[NSNumber]]).map {
            (start: $0[0].intValue, end: $0[1].intValue)
        }
        let mask = NightlyVitals.HardwareQuality.mask(
            aux: aux, sleepState: sleepState, wristOff: wristOff,
            start: (input["maskStart"] as! NSNumber).intValue,
            end: (input["maskEnd"] as! NSNumber).intValue
        )
        let rule: NightlyVitals.Rule
        switch input["rule"] as! String {
        case "lt-v1-strict": rule = .ltV1Strict
        case "lt-v1-ticks": rule = NightlyVitals.Rule(id: "lt-v1-ticks", version: 1, rrScale: 1000.0 / 1024.0)
        case "lt-v1-e07": rule = NightlyVitals.Rule(id: "lt-v1-e07", version: 1, minCleanBeats: 4, minLegalPairs: 2, minNormalSumMs: 0.0, minValidWindows: 1, requireHalfFullBins: false)
        case "malik-v1": rule = .malikV1
        default: rule = .ltV1
        }
        let res = NightlyVitals.evaluate(sessions: sessions, rr: rr, hr: hrSamples, mask: mask,
                                         rule: rule, quarantinedRRSeconds: quarantined)
        let a = res.audit
        return [
            "hrvMs": nn(res.hrvMs),
            "hrvReason": res.hrvReason.rawValue,
            "rhrLow5": nn(res.rhrLow5),
            "rhrLow30": nn(res.rhrLow30),
            "rhrReason": res.rhrReason.rawValue,
            "audit": [
                "ruleId": a.ruleId,
                "ruleVersion": a.ruleVersion,
                "rrScale": a.rrScale,
                "beatsIn": a.beatsIn,
                "beatsUsed": a.beatsUsed,
                "affectedOriginals": a.affectedOriginals,
                "artefactFraction": a.artefactFraction,
                "nEctopic": a.nEctopic,
                "nMissed": a.nMissed,
                "nExtra": a.nExtra,
                "nLongShort": a.nLongShort,
                "nRangeRejected": a.nRangeRejected,
                "nHardwareGated": a.nHardwareGated,
                "nHrRrMismatch": a.nHrRrMismatch,
                "nFillRejected": a.nFillRejected,
                "windowsValid": a.windowsValid,
                "windowsTotal": a.windowsTotal,
                "gatedSeconds": a.gatedSeconds,
                "maskCoverage": a.maskCoverage,
                "bit7ClearSeconds": a.bit7ClearSeconds,
                "wristOffSeconds": a.wristOffSeconds,
                "opticalMarker128Seconds": a.opticalMarker128Seconds,
                "opticalInconsistentSeconds": a.opticalInconsistentSeconds,
                "notOnWristSeconds": a.notOnWristSeconds,
                "jitterR1": nn(a.jitterR1),
                "rrHrRatio": nn(a.rrHrRatio),
            ],
        ]
    default:
        throw CheckFailure(message: "Unknown HRVAnalyzer.hrv_rhr kind \(kind)")
    }
}

@MainActor
private func testW52HrvRhrOracleBaselineSafetyAndRefusalClear() async throws {
    // 13a. Verify committed dual-side parity oracle HRVAnalyzer.hrv_rhr.json directly in Swift.
    let noopAndroidRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent()
    let oracleURL = noopAndroidRoot
        .appendingPathComponent("android/app/src/test/resources/core_parity/HRVAnalyzer.hrv_rhr.json")
    let oracleData = try Data(contentsOf: oracleURL)
    guard let root = try JSONSerialization.jsonObject(with: oracleData) as? [String: Any],
          let cases = root["cases"] as? [[String: Any]], !cases.isEmpty else {
        throw CheckFailure(message: "Failed to parse HRVAnalyzer.hrv_rhr.json")
    }
    try expectEqual(root["function"] as? String, "HRVAnalyzer.hrv_rhr", "W5.2 fixture name")
    var byId: [String: [String: Any]] = [:]
    for (idx, c) in cases.enumerated() {
        guard let input = c["input"] as? [String: Any] else {
            throw CheckFailure(message: "Oracle case \(idx) missing input")
        }
        guard let cid = input["id"] as? String, byId[cid] == nil else {
            throw CheckFailure(message: "Oracle case \(idx) missing or repeats its ID")
        }
        let rawActual = try evalHrvRhrOracleInput(input)
        let reencoded = try JSONSerialization.data(withJSONObject: ["v": rawActual])
        let actual = (try JSONSerialization.jsonObject(with: reencoded) as? [String: Any])?["v"] ?? NSNull()
        let expected = c["output"] ?? NSNull()
        if let diff = jsonValuesAgree(expected, actual, path: "HRVAnalyzer.hrv_rhr[\(cid)]", tol: 1e-6) {
            throw CheckFailure(message: diff)
        }
        if let dict = actual as? [String: Any] { byId[cid] = dict }
    }
    // Pin independent hand-derived mathematical truths for key falsifiers E01–E14:
    try expectClose((byId["E01a"]?["rmssd"] as? NSNumber)?.doubleValue ?? -1, (8750.0 / 3.0).squareRoot(), tol: 1e-6, "E01a RMSSD")
    try expectClose((byId["E01a"]?["pnn50"] as? NSNumber)?.doubleValue ?? -1, 100.0 / 3.0, tol: 1e-6, "E01a pNN50 strict >50")
    try expectClose((byId["E03"]?["rmssd"] as? NSNumber)?.doubleValue ?? -1, 0.0, tol: 1e-9, "E03 missed repair RMSSD=0")
    try expectClose((byId["E04a"]?["rmssd"] as? NSNumber)?.doubleValue ?? -1, 0.0, tol: 1e-9, "E04a extra repair RMSSD=0")
    try expectClose((byId["E07"]?["hrvMs"] as? NSNumber)?.doubleValue ?? -1, 10.0, tol: 1e-6, "E07 90s gap split RMSSD=10")
    try expectClose((byId["E07b_defaultGap"]?["hrvMs"] as? NSNumber)?.doubleValue ?? -1, 6.0, tol: 1e-6, "E07b 30s reconnect gap RMSSD=6")
    for id in ["E07c_quarantined", "E07d_pathChange", "E08d_maskScopeAndWristOffSeam"] {
        try expectClose((byId[id]?["hrvMs"] as? NSNumber)?.doubleValue ?? -1, 10.0, "\(id) never splices a gap")
    }
    try expectClose((byId["E09a_exact10pct"]?["hrvMs"] as? NSNumber)?.doubleValue ?? -1, 4.0, tol: 1e-6, "E09a exact 10% cap passes")
    try expect(byId["E09b_antiLaunder"]?["hrvMs"] is NSNull, "E09b 121/1200 refuses anti-laundering")
    try expectClose((byId["E09c_oneBadThreeClean"]?["hrvMs"] as? NSNumber)?.doubleValue ?? -1, 4.0, tol: 1e-6, "E09c 31/1200 3 clean passes")
    try expectClose((byId["E09e_equalMean"]?["hrvMs"] as? NSNumber)?.doubleValue ?? -1, 14.0 / 3.0, tol: 1e-6, "E09e equal arithmetic mean 14/3")
    try expectClose((byId["E10b_scale125_128"]?["hrvMs"] as? NSNumber)?.doubleValue ?? -1, 4.0 * 125.0 / 128.0, tol: 1e-6, "E10b 125/128 scale arm")
    try expectClose((byId["E12a_full7"]?["rhrLow5"] as? NSNumber)?.doubleValue ?? -1, 55.5, tol: 1e-6, "E12a rhr_low5=55.5")
    try expectClose((byId["E12a_full7"]?["rhrLow30"] as? NSNumber)?.doubleValue ?? -1, 55.75, tol: 1e-6, "E12a rhr_low30=55.75")
    try expectClose((byId["E12b_exact240"]?["rhrLow30"] as? NSNumber)?.doubleValue ?? -1, 96930.0 / 1740.0, tol: 1e-6, "E12b exact 240 boundary")
    try expect(byId["E12c_239fails30m"]?["rhrLow30"] is NSNull, "E12c 239 refuses rhr_low30")
    try expect(byId["E12d_sparse24refuses"]?["rhrLow5"] is NSNull, "E12d sparse 24 bpm refuses")
    try expectEqual((byId["E14_overCountNoNapFallback"]?["hrvReason"] as? NSNumber)?.intValue,
                    NightlyVitals.Reason.overCount.rawValue, "E14 overCount with zero nap fallback")

    // 13b. End-to-end 900-day `my-whoop` baseline safety + shadow-only persistence + stale-shadow clear on refusal.
    HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
    defer { HostTimeZone.reset() }

    let store = try await WhoopStore.inMemory()
    let deviceId = "whoop-mg-w52"
    let computedId = deviceId + "-noop"
    let nowTs = Int(Date().timeIntervalSince1970)
    let todayKey = HealthspanWindow.dayKey(HostTimeZone.dayKey(forEpoch: nowTs), plus: -1)

    // Seed 900 imported days before the scored fixture day.
    var imported900: [DailyMetric] = []
    imported900.reserveCapacity(900)
    for back in stride(from: 900, through: 1, by: -1) {
        let day = HealthspanWindow.dayKey(todayKey, plus: -back)
        imported900.append(DailyMetric(
            day: day,
            totalSleepMin: 440.0 + Double(back % 30),
            efficiency: 0.90,
            deepMin: 85.0,
            remMin: 105.0,
            lightMin: 250.0 + Double(back % 30),
            disturbances: 1,
            restingHr: 52 + (back % 5),
            avgHrv: 58.0 + Double(back % 12),
            recovery: 65.0,
            strain: 32.0,
            exerciseCount: 0,
            spo2Pct: 97.0,
            skinTempDevC: 0.0,
            respRateBpm: 14.5,
            skinTempC: 33.4
        ))
    }
    _ = try await store.upsertDailyMetrics(imported900, deviceId: "my-whoop")
    let importedBefore = try await store.dailyMetrics(deviceId: "my-whoop", from: "1900-01-01", to: "2999-12-31")
    try expectEqual(importedBefore.count, 900, "Seeded 900 imported my-whoop daily rows")

    // Score a completed 4h night; the fixture must work during the first three hours of the day too.
    let fixtureMidnight = HostTimeZone.startOfDayEpoch(forDayKey: todayKey)!
    let sleepStart = fixtureMidnight - 3600
    let sleepEnd = fixtureMidnight + 3 * 3600
    var hrRows: [HRSample] = []
    var rrRows: [RRInterval] = []
    var auxRows: [V18AuxSample] = []
    var ssRows: [SleepStateSample] = []
    hrRows.reserveCapacity(sleepEnd - sleepStart)
    rrRows.reserveCapacity(sleepEnd - sleepStart)
    auxRows.reserveCapacity(sleepEnd - sleepStart)
    ssRows.reserveCapacity(sleepEnd - sleepStart)
    for offset in 0..<(sleepEnd - sleepStart) {
        let ts = sleepStart + offset
        let bpm = (offset < 1800) ? 58 : 60
        let rrMs = (offset % 2 == 0) ? 996 : 1004  // successive diff = 8 ms -> clean RMSSD = 8.0 ms (|d| < m/100 floor)
        hrRows.append(HRSample(ts: ts, bpm: bpm))
        rrRows.append(RRInterval(ts: ts, rrMs: rrMs, srcChannel: .whoop5Historical, transport: .whoopHistorical))
        auxRows.append(V18AuxSample(ts: ts, hrQualityFlags: 0x8D, opticalBaselineA: 128, opticalBaselineB: 80, opticalAmpA: 36, opticalAmpB: 28))
        ssRows.append(SleepStateSample(ts: ts, state: 2, rawByte: 0x20 | (ts & 3)))
    }
    _ = try await store.insert(
        Streams(hr: hrRows, rr: rrRows, sleepState: ssRows, v18Aux: auxRows),
        deviceId: deviceId,
        clock: .strapClockRaw
    )
    let sleepStages = AnalyticsEngine.encodeStages([
        StageSegment(start: sleepStart, end: sleepStart + 3600, stage: "deep"),
        StageSegment(start: sleepStart + 3600, end: sleepStart + 2 * 3600, stage: "rem"),
        StageSegment(start: sleepStart + 2 * 3600, end: sleepEnd, stage: "light"),
    ])
    // A device-provided night fixes the W5.2 observation window even when every HR second is rejected.
    let referenceNight = CachedSleepSession(startTs: sleepStart, endTs: sleepEnd, efficiency: 0.95,
                                           restingHr: 55, avgHrv: 40.0, stagesJSON: sleepStages)
    _ = try await store.upsertSleepSessions([referenceNight], deviceId: deviceId)
    _ = try await store.upsertSleepSessions([referenceNight], deviceId: computedId)
    _ = try await store.applySleepEdit(deviceId: computedId, detectedStartTs: sleepStart,
                                       newStartTs: sleepStart, newEndTs: sleepEnd, stagesJSON: sleepStages)

    let profile = CoreAnalysis.Profile(age: 32, sex: "male", weightKg: 75, heightCm: 178, hrMaxOverride: 0)
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                               settings: .standard, days: 3, registeredWhoopIds: [deviceId, "my-whoop"])

    // Snapshot shipped daily rows & ChargeBaselines after clean pass.
    let importedAfterPass1 = try await store.dailyMetrics(deviceId: "my-whoop", from: "1900-01-01", to: "2999-12-31")
    try expectEqual(importedAfterPass1, importedBefore, "All 900 my-whoop rows remain 100% byte-identical")
    let whoopShadow = try await store.metricSeries(deviceId: "my-whoop", key: "hrv_lt_rmssd", from: "1900-01-01", to: "2999-12-31")
    try expect(whoopShadow.isEmpty, "my-whoop receives ZERO hrv_lt_* shadow keys")

    let computedPass1 = try await store.dailyMetrics(deviceId: computedId, from: todayKey, to: todayKey)
    try expectEqual(computedPass1.count, 1, "Computed daily row exists for today")
    let baselinePass1 = ChargeBaselines.resolve(imported: importedAfterPass1, own: computedPass1, scoredDay: todayKey, hrvEpoch: 0, recoveryEpoch: 0)

    let shadowHrv1 = try await store.metricSeries(deviceId: computedId, key: "hrv_lt_rmssd", from: todayKey, to: todayKey)
    let shadowReason1 = try await store.metricSeries(deviceId: computedId, key: "hrv_lt_reason", from: todayKey, to: todayKey)
    for (key, expected) in [("hrv_lt_mean_rr", 1000.0), ("rr_gap_mnar", 0), ("rr_gap_ambiguous", 0)] {
        let points = try await store.metricSeries(deviceId: computedId, key: key, from: todayKey, to: todayKey)
        try expectClose(points.first?.value ?? -1, expected, tol: 1e-6, "Accepted paired RR and gap audit: " + key)
    }
    let reader = StoreReader(store: store, activeDeviceId: deviceId, registeredWhoopIds: [deviceId, "my-whoop"])
    let drivers = await CoreRead.chargeDrivers(todayKey, reader: reader)
    try expectEqual(drivers.saturationEvidence?.saturationVerdict, "insufficientBaseline", "One matched night reaches Charge drivers")
    let provenance = await CoreRead.chargeProvenance(todayKey, reader: reader)
    try expectEqual(provenance.saturationEvidence, drivers.saturationEvidence, "Drivers and provenance use the same matched pair")
    let shadowRhr5_1 = try await store.metricSeries(deviceId: computedId, key: "rhr_low5", from: todayKey, to: todayKey)
    let shadowRhr30_1 = try await store.metricSeries(deviceId: computedId, key: "rhr_low30", from: todayKey, to: todayKey)
    let shadowScale1 = try await store.metricSeries(deviceId: computedId, key: "hrv_rr_scale", from: todayKey, to: todayKey)
    try expectEqual(shadowHrv1.count, 1, "Clean pass writes hrv_lt_rmssd shadow key")
    try expectClose(shadowHrv1[0].value, 8.0, tol: 1e-6, "Clean pass hrv_lt_rmssd == 8.0")
    try expectEqual(shadowReason1.first?.value, 0.0, "Clean pass hrv_lt_reason == ok (0)")
    try expectClose(shadowRhr5_1.first?.value ?? 0.0, 58.0, tol: 1e-6, "Clean pass rhr_low5 == 58.0")
    try expectClose(shadowRhr30_1.first?.value ?? 0.0, 58.0, tol: 1e-6, "Clean pass rhr_low30 == 58.0")
    try expectClose(shadowScale1.first?.value ?? 0.0, 1.0, tol: 1e-9, "Unit-neutral default hrv_rr_scale == 1.0")

    // Change only R18 quality; the new rows stamp analysis revisions without moving HR/RR.
    try await store.registryWriter.write { db in
        try db.execute(sql: "DELETE FROM v18AuxSample WHERE deviceId = ?", arguments: [deviceId])
    }
    let badAuxRows = (0..<(sleepEnd - sleepStart)).map { offset in
        V18AuxSample(ts: sleepStart + offset, hrQualityFlags: 0x0D, opticalAmpA: 36, opticalAmpB: 28)
    }
    _ = try await store.insert(Streams(v18Aux: badAuxRows), deviceId: deviceId, clock: .strapClockRaw)
    var reuseSettings = CoreAnalysis.Settings.standard
    reuseSettings.historyRescore = true
    let fingerprintBefore = try await store.dayScanFingerprints(deviceId: computedId, from: todayKey, to: todayKey)
    try expect(fingerprintBefore[todayKey] != nil, "E15 clean pass banks a reusable fingerprint")

    // E16: Abort the diagnostics write after the replacement's scoped delete; the old snapshot must survive.
    try await store.registryWriter.write { db in
        try db.execute(sql: """
            CREATE TRIGGER w52_shadow_refusal_probe BEFORE INSERT ON metricSeries
            WHEN NEW.key = 'rhr_reason'
            BEGIN SELECT RAISE(ABORT, 'synthetic W5.2 write refusal'); END
            """)
    }
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                               settings: reuseSettings, registeredWhoopIds: [deviceId, "my-whoop"])
    let afterFault = try await store.metricSeries(deviceId: computedId, key: "hrv_lt_rmssd", from: todayKey, to: todayKey)
    let reasonAfterFault = try await store.metricSeries(deviceId: computedId, key: "hrv_lt_reason", from: todayKey, to: todayKey)
    let fingerprintAfterFault = try await store.dayScanFingerprints(deviceId: computedId, from: todayKey, to: todayKey)
    try expectEqual(afterFault, shadowHrv1, "E16 rollback preserves prior numeric point")
    try expectEqual(reasonAfterFault, shadowReason1, "E16 rollback preserves prior reason")
    try expectEqual(fingerprintAfterFault, fingerprintBefore, "E15 failed snapshot cannot earn reuse")
    try await store.registryWriter.write { db in
        try db.execute(sql: "DROP TRIGGER w52_shadow_refusal_probe")
    }

    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                               settings: reuseSettings, registeredWhoopIds: [deviceId, "my-whoop"])

    // Verify stale shadow values were CLEARED on refusal while shipped daily metrics & baselines stay 100% unchanged!
    let shadowHrv2 = try await store.metricSeries(deviceId: computedId, key: "hrv_lt_rmssd", from: todayKey, to: todayKey)
    let shadowReason2 = try await store.metricSeries(deviceId: computedId, key: "hrv_lt_reason", from: todayKey, to: todayKey)
    let shadowRhr5_2 = try await store.metricSeries(deviceId: computedId, key: "rhr_low5", from: todayKey, to: todayKey)
    let shadowRhr30_2 = try await store.metricSeries(deviceId: computedId, key: "rhr_low30", from: todayKey, to: todayKey)
    let shadowRhrReason2 = try await store.metricSeries(deviceId: computedId, key: "rhr_reason", from: todayKey, to: todayKey)
    try expect(shadowHrv2.isEmpty, "Refusal MUST clear stale hrv_lt_rmssd shadow row")
    try expectEqual(shadowReason2.first?.value, Double(NightlyVitals.Reason.hardwareGated.rawValue),
                    "Refusal writes hrv_lt_reason == hardwareGated (4)")
    try expect(shadowRhr5_2.isEmpty, "Refusal MUST clear stale rhr_low5 shadow row")
    try expect(shadowRhr30_2.isEmpty, "Refusal MUST clear stale rhr_low30 shadow row")
    try expectEqual(shadowRhrReason2.first?.value, Double(NightlyVitals.Reason.hardwareGated.rawValue),
                    "Refusal writes rhr_reason == hardwareGated (4)")
    let refusedFingerprint = try await store.dayScanFingerprints(deviceId: computedId, from: todayKey, to: todayKey)
    try expect(refusedFingerprint[todayKey]?.inputRevision != fingerprintBefore[todayKey]?.inputRevision,
               "E15 quality-only ingest invalidates reuse")

    let computedPass2 = try await store.dailyMetrics(deviceId: computedId, from: todayKey, to: todayKey)
    let importedAfterPass2 = try await store.dailyMetrics(deviceId: "my-whoop", from: "1900-01-01", to: "2999-12-31")
    let baselinePass2 = ChargeBaselines.resolve(imported: importedAfterPass2, own: computedPass2, scoredDay: todayKey, hrvEpoch: 0, recoveryEpoch: 0)
    try expectEqual(computedPass2.map(\.avgHrv), computedPass1.map(\.avgHrv), "Shipped daily.avgHrv unchanged")
    try expectEqual(computedPass2.map(\.restingHr), computedPass1.map(\.restingHr), "Shipped daily.restingHr unchanged")
    try expectEqual(importedAfterPass2, importedBefore, "All 900 my-whoop rows stay 100% unchanged after refusal pass")
    try expectEqual(baselinePass2, baselinePass1, "ChargeBaselines remain 100% bit-identical before and after W5.2 shadow refusal")

    // E15: The retention delete has no input revision. Reuse must still observe lost aux evidence.
    try await store.registryWriter.write { db in
        try db.execute(sql: "DELETE FROM v18AuxSample WHERE deviceId = ?", arguments: [deviceId])
    }
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                               settings: reuseSettings, registeredWhoopIds: [deviceId, "my-whoop"])
    let afterPrune = try await store.metricSeries(deviceId: computedId, key: "hrv_lt_rmssd", from: todayKey, to: todayKey)
    try expectClose(afterPrune.first?.value ?? -1, 8, "E15 pruned aux fails open after a reuse-enabled pass")
}

private func testW52E11TransportProjection() async throws {
    let store = try await WhoopStore.inMemory()
    let source = "synthetic-transport"
    let t = 1_700_000_100
    func path(_ start: Int, _ count: Int, _ ms: Int, _ channel: RRSourceChannel) -> [RRInterval] {
        (0..<count).map { RRInterval(ts: t + start + $0, rrMs: ms, srcChannel: channel) }
    }
    let inserted = path(0, 4, 990, .whoop5Historical) + path(0, 5, 1000, .whoop5Standard)
        + path(300, 3, 990, .whoop5Historical) + path(300, 5, 1000, .whoop5Standard)
        + path(600, 5, 1010, .whoop5Realtime)
    _ = try await store.insert(Streams(rr: inserted), deviceId: source, clock: .strapClockRaw)
    let full = try await store.rrIntervals(deviceId: source, from: t, to: t + 899,
                                          limit: .max, unlabelledAliasOfWhoop5: false)
    try expectEqual(full.map(\.rrMs), Array(repeating: 990, count: 4) +
                    Array(repeating: 1000, count: 5) + Array(repeating: 1010, count: 5),
                    "E11 exact 4/5 selects history; 3/5 selects standard; realtime-only survives")
    let crop = try await store.rrIntervals(deviceId: source, from: t + 2, to: t + 302,
                                          limit: .max, unlabelledAliasOfWhoop5: false)
    try expectEqual(crop, full.filter { $0.ts >= t + 2 && $0.ts <= t + 302 }, "E11 crop agrees with full projection")
}

private func parseW55Evidence(_ any: Any?) -> [Int: StrainScorer.HrValidityEvidence]? {
    guard let raw = any as? [String: [Any]], !raw.isEmpty else { return nil }
    var out: [Int: StrainScorer.HrValidityEvidence] = [:]
    for (k, arr) in raw {
        guard let ts = Int(k), arr.count >= 5 else { continue }
        func optInt(_ i: Int) -> Int? { (arr[i] as? NSNumber).map(\.intValue) }
        out[ts] = StrainScorer.HrValidityEvidence(
            hrQualityFlags: optInt(0),
            opticalBaselineA: optInt(1),
            opticalBaselineB: optInt(2),
            sleepStateRawByte: optInt(3),
            corruptOrAmbiguous: (arr[4] as? Bool) ?? false
        )
    }
    return out
}

private func parseW55Hr(_ any: Any?) -> [HRSample] {
    (any as? [[NSNumber]] ?? []).compactMap { p in
        p.count >= 2 ? HRSample(ts: p[0].intValue, bpm: p[1].intValue) : nil
    }
}

private func testW55EffortOraclesAndRPCs() async throws {
    // 13a. Assert #2438 Effort curve constants are frozen verbatim.
    try expectEqual(StrainScorer.effortCurveA, 5.4591, "effortCurveA frozen")
    try expectEqual(StrainScorer.effortCurveK, 12.2245, "effortCurveK frozen")
    try expectEqual(StrainScorer.effortWeightBeta, 0.5646, "effortWeightBeta frozen")
    try expectEqual(StrainScorer.effortWeightReference, 55.0, "effortWeightReference frozen")
    try expectEqual(StrainScorer.effortFloor, 20.0, "effortFloor frozen")
    try expectEqual(StrainScorer.effortFloorWidth, 3.0, "effortFloorWidth frozen")
    try expectEqual(StrainScorer.effortCapExponent, 8.0, "effortCapExponent frozen")
    try expectEqual(StrainScorer.effortOutsideWorkoutFloor, 50.0, "effortOutsideWorkoutFloor frozen")

    // 13b. Assert score(..., validity: .report).value == strain(...) bit-identically.
    let dense = (0..<600).map { HRSample(ts: $0, bpm: 132) }
    let quiet = (0..<600).map { HRSample(ts: $0, bpm: 60) }
    let lowHr = (0..<600).map { HRSample(ts: $0, bpm: 108) }
    let gapped = (0..<300).map { HRSample(ts: $0, bpm: 132) } + (420..<720).map { HRSample(ts: $0, bpm: 132) }
    for (label, series, li, str) in [
        ("dense", dense, StrainScorer.LowIntensity.countedIn([]), 0.0),
        ("quiet", quiet, StrainScorer.LowIntensity.countedIn([]), 0.0),
        ("workout_counted", lowHr, StrainScorer.LowIntensity.counted, 4.5),
        ("workout_span", lowHr, StrainScorer.LowIntensity.countedIn([120..<300]), 0.0),
        ("gapped", gapped, StrainScorer.LowIntensity.counted, 0.0),
    ] {
        let fromScore = StrainScorer.score(
            series, maxHR: 180, restingHR: 60, lowIntensity: li, strengthLoad: str,
            validity: .report, zoneScheme: .hrr50
        ).value
        let fromStrain = StrainScorer.strain(
            series, maxHR: 180, restingHR: 60, lowIntensity: li, strengthLoad: str
        )
        try expectEqual(fromScore, fromStrain, "score(.report).value == strain() (\(label))")
    }

    // 13c. Verify all 4 committed core_parity JSON oracles directly from disk.
    let pkgRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent()
    let parityDir = pkgRoot.deletingLastPathComponent()
        .appendingPathComponent("android/app/src/test/resources/core_parity", isDirectory: true)

    func loadCases(_ fileName: String) throws -> [[String: Any]] {
        let url = parityDir.appendingPathComponent(fileName)
        let data = try Data(contentsOf: url)
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let cases = root["cases"] as? [[String: Any]] else {
            throw CheckFailure(message: "Malformed oracle \(fileName)")
        }
        try expect(!cases.isEmpty, "\(fileName) has cases")
        let ids = cases.compactMap { ($0["input"] as? [String: Any])?["id"] as? String }
        try expectEqual(Set(ids).count, cases.count, "\(fileName) has distinct case IDs")
        return cases
    }

    func roundTrip(_ v: Any) throws -> Any {
        let data = try JSONSerialization.data(withJSONObject: ["v": v])
        let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any]
        return obj?["v"] ?? NSNull()
    }

    // Oracle 1: StrainScorer.strain.json
    for c in try loadCases("StrainScorer.strain.json") {
        let input = c["input"] as! [String: Any]
        let winArr = input["window"] as? [NSNumber]
        let window: Range<Int>? = (winArr != nil && winArr!.count == 2)
            ? (winArr![0].intValue..<winArr![1].intValue) : nil
        let maxHr = (input["maxHr"] as? NSNumber)?.doubleValue
        let rhr = (input["restingHr"] as? NSNumber)?.doubleValue ?? StrainScorer.defaultRestingHR
        let counted = (input["counted"] as? Bool) ?? false
        let spans = (input["spans"] as? [[NSNumber]] ?? []).compactMap { p -> Range<Int>? in
            p.count == 2 && p[0].intValue < p[1].intValue ? (p[0].intValue..<p[1].intValue) : nil
        }
        let r = StrainScorer.score(
            parseW55Hr(input["hr"]),
            window: window,
            maxHR: maxHr,
            maxHRSource: maxHr != nil ? "provided" : "default",
            restingHR: rhr,
            restingHRSource: "daily",
            lowIntensity: counted ? .counted : .countedIn(spans),
            strengthLoad: (input["strengthLoad"] as? NSNumber)?.doubleValue ?? 0.0,
            validity: StrainScorer.Validity(rawValue: input["validity"] as? String ?? "report") ?? .report,
            zoneScheme: StrainScorer.ZoneScheme(rawValue: input["zoneScheme"] as? String ?? "hrr50") ?? .hrr50,
            validityEvidence: parseW55Evidence(input["evidence"])
        )
        let actual = try roundTrip([
            "recipeId": r.recipeId,
            "value": r.value as Any? ?? NSNull(),
            "refusal": r.refusal?.rawValue as Any? ?? NSNull(),
            "load": r.load as Any? ?? NSNull(),
            "samplesTotal": r.samplesTotal,
            "samplesDistinct": r.samplesDistinct,
            "samplesUsed": r.samplesUsed,
            "rejectedKnown": r.rejectedKnown,
            "excludedUnknown": r.excludedUnknown,
            "ungatedSamples": r.ungatedSamples,
            "rejected": r.rejected,
            "uncountedLowIntensity": r.uncountedLowIntensity,
            "creditedSeconds": r.creditedSeconds,
            "coveredSeconds": r.coveredSeconds,
            "windowSeconds": r.windowSeconds,
            "gapCount": r.gapCount,
            "uncreditedGapSeconds": r.uncreditedGapSeconds,
            "coverage": r.coverage as Any? ?? NSNull(),
            "lowCoverage": r.lowCoverage,
            "zoneScheme": r.zoneScheme,
            "zoneSeconds": r.zoneSeconds as Any? ?? NSNull(),
        ] as [String: Any])
        if let diff = oracleValuesDiffer(c["output"] ?? NSNull(), actual, "StrainScorer.strain.\(input["id"]!)") {
            throw CheckFailure(message: diff)
        }
    }

    // Oracle 2: StrainScorer.sustainedPeak.json
    for c in try loadCases("StrainScorer.sustainedPeak.json") {
        let input = c["input"] as! [String: Any]
        let actual: Any
        if let d = StrainScorer.sustainedPeakDetail(parseW55Hr(input["hr"])) {
            actual = try roundTrip(["bpm": d.bpm, "span": d.span, "endTs": d.endTs])
        } else {
            actual = NSNull()
        }
        if let diff = oracleValuesDiffer(c["output"] ?? NSNull(), actual, "StrainScorer.sustainedPeak.\(input["id"]!)") {
            throw CheckFailure(message: diff)
        }
    }

    // Oracle 3: HeartRateRecovery.strict60.json
    for c in try loadCases("HeartRateRecovery.strict60.json") {
        let input = c["input"] as! [String: Any]
        let outcome = HeartRateRecovery.assessStrict60(
            samples: parseW55Hr(input["hr"]),
            workoutStart: (input["workoutStart"] as! NSNumber).intValue,
            cessationTs: (input["cessationTs"] as! NSNumber).intValue,
            maxHR: (input["maxHr"] as! NSNumber).doubleValue,
            isAuthoritativeCessation: (input["isAuthoritativeCessation"] as? Bool) ?? true,
            resumedAtTs: (input["resumedAtTs"] as? NSNumber)?.intValue,
            hasContinuousContact: (input["hasContinuousContact"] as? Bool) ?? true,
            validityEvidence: parseW55Evidence(input["evidence"])
        )
        let actual: Any
        switch outcome {
        case .success(let res):
            actual = try roundTrip([
                "endHr": res.endHR,
                "post60MedianHr": res.post60MedianHR,
                "hrr60Bpm": res.hrr60Bpm,
                "supportCount": res.supportCount,
            ])
        case .failure(let reason):
            actual = NSNull()
            if let expected = input["refusalReason"] as? String {
                try expectEqual(reason.rawValue, expected, "strict60.\(input["id"]!) refusal reason")
            }
        }
        if let diff = oracleValuesDiffer(c["output"] ?? NSNull(), actual, "HeartRateRecovery.strict60.\(input["id"]!)") {
            throw CheckFailure(message: diff)
        }
    }

    // Oracle 4: WorkoutTrim.trim.json
    for c in try loadCases("WorkoutTrim.trim.json") {
        let input = c["input"] as! [String: Any]
        let r = WorkoutTrim.trim(
            hr: parseW55Hr(input["hr"]),
            window: (input["start"] as! NSNumber).intValue..<(input["end"] as! NSNumber).intValue,
            restingHR: (input["restingHr"] as! NSNumber).doubleValue
        )
        let actual = try roundTrip(["start": r.start, "end": r.end, "trimmed": r.trimmed])
        if let diff = oracleValuesDiffer(c["output"] ?? NSNull(), actual, "WorkoutTrim.trim.\(input["id"]!)") {
            throw CheckFailure(message: diff)
        }
    }

    // 13d. Verify math.strain "counted": true vs omitted spans parity via CoreCall.
    let hrJson = lowHr.map { "[\($0.ts),\($0.bpm)]" }.joined(separator: ",")
    let countedResp = try parseJSONDict(await CoreCall.run(
        "math.strain", #"{"hr":[\#(hrJson)],"maxHR":180,"restingHR":60,"counted":true}"#
    ))
    let uncountedResp = try parseJSONDict(await CoreCall.run(
        "math.strain", #"{"hr":[\#(hrJson)],"maxHR":180,"restingHR":60}"#
    ))
    let vCounted = (countedResp["value"] as? NSNumber)?.doubleValue ?? -1
    let vUncounted = (uncountedResp["value"] as? NSNumber)?.doubleValue ?? -1
    try expectClose(vCounted, 7.81, tol: 1e-9, "E06 whole-workout RPC scores sub-50 %HRR")
    // v2 (R5-14c): 600 s below 50 %HRR at 0.30 weigh what 180 s in full did, so the day scores v1's 120..300 span.
    try expectEqual(vUncounted, 2.6, "math.strain without spans weighs sub-50 %HRR at 0.30")
    let spanned = try parseJSONDict(await CoreCall.run(
        "math.strain", #"{"hr":[\#(hrJson)],"maxHR":180,"restingHR":60,"workoutSpans":[[120,300]]}"#
    ))
    try expectClose((spanned["value"] as? NSNumber)?.doubleValue ?? -1, 4.27, tol: 1e-9, "E06 span RPC")
    let rated = try parseJSONDict(await CoreCall.run(
        "math.strain", #"{"hr":[\#(hrJson)],"maxHR":180,"restingHR":60,"strengthLoad":10}"#
    ))
    try expectEqual((rated["value"] as? NSNumber)?.doubleValue,
                    StrainScorer.score(lowHr, maxHR: 180, restingHR: 60, strengthLoad: 10).value,
                    "E06 rated load crosses the RPC")
    let badReserve = try parseJSONDict(await CoreCall.run(
        "math.strain", #"{"hr":[\#(hrJson)],"maxHR":60,"restingHR":60,"strengthLoad":10}"#
    ))
    try expect(badReserve["value"] is NSNull, "E05 invalid reserve RPC answers explicit null")
    try await testW55ReadSeams()
}

private func testW55ReadSeams() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("noop-w55-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer {
        HostTimeZone.reset()
        try? FileManager.default.removeItem(at: dir)
    }
    HostTimeZone.configure(tzId: "America/New_York")
    let store = try await WhoopStore(path: dir.appendingPathComponent("test.sqlite").path)
    let primary = "whoop-synthetic-active", secondary = "whoop-synthetic-archived"
    let reader = StoreReader(store: store, activeDeviceId: primary, registeredWhoopIds: [primary, secondary])
    let s = 1_741_496_400, e = 1_741_579_200
    let stop = s + 10_000, workoutStart = stop - 150

    try await store.registryWriter.write { db in
        let hr = try db.cachedStatement(sql: """
            INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES (?, ?, ?, ?, ?)
            """)
        try hr.execute(arguments: [primary, s - 1, 220, "strap-clock-raw", nil])
        try hr.execute(arguments: [primary, e, 220, "strap-clock-raw", nil])
        for offset in 0..<600 {
            try hr.execute(arguments: [primary, s + offset, 108, "strap-clock-raw", nil])
        }
        let aux = try db.cachedStatement(sql: "INSERT INTO v18AuxSample (deviceId, ts, fields) VALUES (?, ?, ?)")
        try aux.execute(arguments: [secondary, s, Data([2, 8, 0, 0, 0, 0])])
        try aux.execute(arguments: [primary, s + 1, Data([2, 8, 0, 0, 0, 0])])
        try aux.execute(arguments: [primary, s + 2, Data([2, 8, 16, 0, 0, 0])])
        try aux.execute(arguments: [primary, s + 6, Data([2, 8, 48, 0, 0, 128, 0, 0])])
        try db.execute(sql: "INSERT INTO sleepStateSample (deviceId, ts, state, rawByte) VALUES (?, ?, 0, 0)",
                       arguments: [primary, s + 5])
        let workout = try db.cachedStatement(sql: """
            INSERT INTO workout (deviceId, startTs, endTs, sport, source) VALUES (?, ?, ?, 'Running', ?)
            """)
        try workout.execute(arguments: [primary, s - 90_000, s + 30, "whoop-csv"])
        try workout.execute(arguments: [primary + "-noop", s + 300, s + 360, primary + "-noop"])
        try workout.execute(arguments: [primary, workoutStart, stop, "manual"])
    }
    let day = await CoreRead.dayEffort(day: "2025-03-09", hrMaxOverride: 180, age: 30, restingHr: 60,
                                      dismissedWorkouts: ["\(s + 320):\(s + 340)"], reader: reader)
    try expectEqual(day?.windowStart, s, "E08 day read starts at New York's local midnight")
    try expectEqual(day?.windowEnd, e, "E08 day read ends at next midnight, not +86400")
    try expectEqual(day?.effort.samplesUsed, 600, "E08 sentinels excluded on store read")
    try expectEqual(day?.effort.rejected["qualityClear"], 1, "E07 other sensor and partial blob cannot supply a veto")
    try expectEqual(day?.effort.rejected["opticalOff"], 1, "E07 optical pair veto recorded without clear quality bit")
    try expectEqual(day?.effort.rejected["corruptEvidence"], 1, "E07 partial v2 payload is ambiguous")
    try expectEqual(day?.effort.rejected["unknownWristCode"], 0, "E07 zero wrist code is neutral")
    try expectEqual(day?.effort.ungatedSamples, 599, "E07 missing or partial retained evidence counts as ungated")
    try expectEqual(day?.effort.uncountedLowIntensity, 570, "E10 crossing span clipped and dismissed span omitted")
    let fall = await CoreRead.dayEffort(day: "2025-11-02", hrMaxOverride: 180, age: 30, reader: reader)
    try expectEqual(fall?.effort.windowSeconds, 90_000, "E09 day read retains the repeated hour")
    try expectEqual(fall?.effort.coverage, nil, "E11 empty observed envelope is not measured zero")

    try await store.registryWriter.write { db in
        let hr = try db.cachedStatement(sql: """
            INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES (?, ?, ?, 'phone-receipt', ?)
            """)
        for ts in workoutStart...(stop + 65) {
            try hr.execute(arguments: [ts <= stop + 54 ? primary : secondary, ts, ts < stop ? 160 : 120, ts * 1_000])
        }
        try db.execute(sql: "INSERT INTO event (deviceId, ts, kind, payloadJSON) VALUES (?, ?, ?, ?)",
                       arguments: [primary, stop - 20, StandardHRMapping.contactEventKind,
                                   #"{"contact":"supported_detected"}"#])
    }
    func recovery(authoritative: Bool = true) async -> CoreRead.WorkoutEffortOutput? {
        await CoreRead.workoutEffort(start: workoutStart, end: stop, source: "manual", deviceId: primary,
            sport: "Running", hrMaxOverride: 180, age: 30, restingHr: 60,
            isAuthoritativeCessation: authoritative, reader: reader)
    }
    let mixed = await recovery()
    try expectEqual(mixed?.hrr60, nil, "E13 other sensor cannot fill recovery")
    try expectEqual(mixed?.hrrRefusalReason, "discontinuousTrace", "E13 reason is a broken trace")
    try await store.registryWriter.write { db in
        let hr = try db.cachedStatement(sql: """
            INSERT INTO hrSample (deviceId, ts, bpm, ts_source, recv_ms) VALUES (?, ?, 120, 'phone-receipt', ?)
            """)
        for dt in 55...65 {
            let ts = stop + dt
            try hr.execute(arguments: [primary, ts, ts * 1_000])
        }
    }
    let complete = await recovery()
    try expectEqual(complete?.hrr60, 40, "E12 complete same-device contact and trace")
    let retroactive = await recovery(authoritative: false)
    try expectEqual(retroactive?.hrr60, nil, "E13 a matching manual row does not prove Stop")
    try expectEqual(retroactive?.hrrRefusalReason, "nonAuthoritativeCessation", "E13 reason is lack of tracked Stop")
    try await store.registryWriter.write { db in
        try db.execute(sql: "INSERT INTO event (deviceId, ts, kind, payloadJSON) VALUES (?, ?, ?, ?)",
                       arguments: [primary, stop + 20, StandardHRMapping.contactEventKind,
                                   #"{"contact":"supported_not_detected"}"#])
    }
    let lost = await recovery()
    try expectEqual(lost?.hrr60, nil, "E13 loss of contact vetoes even dense plausible HR")
    try expectEqual(lost?.hrrRefusalReason, "unverifiedContact", "E13 reason distinguishes contact veto")
    let rows = try await store.workouts(deviceId: primary, from: workoutStart, to: workoutStart, limit: 1)
    try expectEqual(rows.first?.endTs, stop, "E16 derived operation does not rewrite the original Stop")
}

// MARK: - 14. W5.4 Charge Provenance, Missing Reasons, Shadow Challengers & Store Round-Trip (#68)

private func testW54ChargeProvenanceOraclesAndStore() async throws {
    // 14a. expectClose rejects NaN and Inf (hardening verification)
    var nanThrew = false
    do { try expectClose(Double.nan, 1.0, tol: 1e-6, "nan check") } catch { nanThrew = true }
    try expect(nanThrew, "expectClose must reject NaN actual")
    var nanExpThrew = false
    do { try expectClose(1.0, Double.nan, tol: 1e-6, "nan exp check") } catch { nanExpThrew = true }
    try expect(nanExpThrew, "expectClose must reject NaN expected")
    var infinityThrew = false
    do { try expectClose(.infinity, .infinity, "infinite operands") } catch { infinityThrew = true }
    try expect(infinityThrew, "expectClose must reject infinities")

    // 14b. Frozen v1 constants golden + SHA-256 fingerprint
    let v1 = ChargeModelConstants.v1
    try expectEqual(v1.versionId, "recovery-v1", "v1 versionId")
    try expectEqual(v1.ordinal, 1, "v1 ordinal")
    try expectClose(v1.wHrv, 0.50, tol: 1e-12, "v1 wHrv")
    try expectClose(v1.wRhr, 0.20, tol: 1e-12, "v1 wRhr")
    try expectClose(v1.wRest, 0.20, tol: 1e-12, "v1 wRest")
    try expectClose(v1.wResp, 0.05, tol: 1e-12, "v1 wResp")
    try expectClose(v1.wSkin, 0.05, tol: 1e-12, "v1 wSkin")
    try expectClose(v1.logisticK, 1.60, tol: 1e-12, "v1 logisticK")
    try expectClose(v1.logisticZ0, -0.20, tol: 1e-12, "v1 logisticZ0")
    try expectClose(v1.tanhCap, 2.5, tol: 1e-12, "v1 tanhCap")
    try expectEqual(v1.minNightsSeed, 4, "v1 minNightsSeed")
    try expectEqual(v1.minNightsTrust, 14, "v1 minNightsTrust")
    try expectEqual(v1.windowDays, 90, "v1 windowDays")
    try expectEqual(v1.fingerprint, "4b093721ad662ce3400f56c770b53d891d1fd093dfeb791a176c5829c14423b3", "v1 SHA-256 fingerprint")
    try expectEqual(ChargeModelVersion.shippedDefault, .recoveryV1, "shippedDefault stays recovery-v1")

    // 14c. Verify all 4 committed dual-side parity oracle JSONs from disk
    let oracleDir = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .appendingPathComponent("android/app/src/test/resources/core_parity")

    func loadCases(_ fileName: String) throws -> [[String: Any]] {
        let data = try Data(contentsOf: oracleDir.appendingPathComponent(fileName))
        let root = try JSONSerialization.jsonObject(with: data) as! [String: Any]
        let cases = root["cases"] as! [[String: Any]]
        try expect(!cases.isEmpty, "\(fileName) must not be empty")
        return cases
    }

    func roundTrip(_ value: Any) throws -> Any {
        let data = try JSONSerialization.data(withJSONObject: value, options: [.sortedKeys])
        return try JSONSerialization.jsonObject(with: data)
    }

    func chargeValuesDiffer(_ expected: Any, _ actual: Any, _ path: String) -> String? {
        switch (expected, actual) {
        case (is NSNull, is NSNull): return nil
        case (let e as NSNumber, let a as NSNumber):
            let eBool = CFGetTypeID(e) == CFBooleanGetTypeID()
            let aBool = CFGetTypeID(a) == CFBooleanGetTypeID()
            if eBool || aBool {
                return eBool && aBool && e.boolValue == a.boolValue ? nil : "\(path): expected \(e), got \(a)"
            }
            let x = e.doubleValue, y = a.doubleValue
            guard x.isFinite, y.isFinite else { return "\(path): non-finite expected=\(x) actual=\(y)" }
            return abs(x - y) <= 1e-9 * max(1.0, abs(x)) ? nil : "\(path): expected \(x), got \(y)"
        case (let e as String, let a as String):
            return e == a ? nil : "\(path): expected \(e), got \(a)"
        case (let e as [Any], let a as [Any]):
            guard e.count == a.count else { return "\(path): expected \(e.count) items, got \(a.count)" }
            for (idx, pair) in zip(e, a).enumerated() {
                if let d = chargeValuesDiffer(pair.0, pair.1, "\(path)[\(idx)]") { return d }
            }
            return nil
        case (let e as [String: Any], let a as [String: Any]):
            let ek = Set(e.keys), ak = Set(a.keys)
            guard ek == ak else { return "\(path): keys differ expected=\(ek.sorted()) actual=\(ak.sorted())" }
            for k in ek.sorted() {
                if let d = chargeValuesDiffer(e[k]!, a[k]!, "\(path).\(k)") { return d }
            }
            return nil
        default:
            return "\(path): expected \(expected), got \(actual)"
        }
    }

    func parseBase(_ raw: Any?) -> TermBaseline? {
        guard let d = raw as? [String: Any] else { return nil }
        let stWire = d["status"] as? String ?? "calibrating"
        let st: BaselineStatusCode
        switch stWire {
        case "provisional": st = .provisional
        case "trusted": st = .trusted
        case "stale": st = .stale
        default: st = .calibrating
        }
        let dom: BaselineDomain = (d["domain"] as? String) == "ln" ? .lnMs : .linear
        return TermBaseline(
            mean: (d["mean"] as! NSNumber).doubleValue,
            spread: (d["spread"] as! NSNumber).doubleValue,
            nValid: (d["nValid"] as! NSNumber).intValue,
            nightsSinceUpdate: (d["nightsSinceUpdate"] as? NSNumber)?.intValue ?? 0,
            status: st,
            domain: dom
        )
    }

    // Oracle 1: ChargeModel.recoveryV1.json + bit-for-bit parity with RecoveryScorer.recovery
    for c in try loadCases("ChargeModel.recoveryV1.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let inputs = ChargeInputs(
            hrvMs: (i["hrvMs"] as? NSNumber)?.doubleValue,
            rhrBpm: (i["rhrBpm"] as? NSNumber)?.doubleValue,
            respBpm: (i["respBpm"] as? NSNumber)?.doubleValue,
            restQuality: (i["restQuality"] as? NSNumber)?.doubleValue,
            skinTempDevC: (i["skinTempDevC"] as? NSNumber)?.doubleValue,
            hrvBaseline: parseBase(i["hrvBaseline"]),
            rhrBaseline: parseBase(i["rhrBaseline"]),
            respBaseline: parseBase(i["respBaseline"]),
            respEstimated: (i["respEstimated"] as? Bool) ?? false,
            respRrCoverageFailed: (i["respRrCoverageFailed"] as? Bool) ?? false
        )
        let r = ChargeModel.score(inputs: inputs, constants: .v1)
        let sens = ChargeModel.sensitivity(inputs: inputs, constants: .v1)
        var sensDict: [String: Any] = [:]
        for tid in ChargeModel.termOrder {
            let s = sens[tid]!
            sensDict[tid] = [
                "plus1Sigma": s.plus1Sigma as Any? ?? NSNull(),
                "minus1Sigma": s.minus1Sigma as Any? ?? NSNull(),
                "plusReason": s.plusReason as Any? ?? NSNull(),
                "minusReason": s.minusReason as Any? ?? NSNull(),
            ]
        }
        let actual = try roundTrip([
            "status": r.status.rawValue,
            "scoreRaw": r.scoreRaw as Any? ?? NSNull(),
            "preCapRaw": r.preCapRaw as Any? ?? NSNull(),
            "displayInt": r.displayInt as Any? ?? NSNull(),
            "band": r.band as Any? ?? NSNull(),
            "compositeZ": r.compositeZ as Any? ?? NSNull(),
            "totalWeight": r.totalWeight as Any? ?? NSNull(),
            "discordancePredicate": r.discordancePredicate,
            "discordanceCapApplied": r.discordanceCapApplied,
            "fingerprint": ChargeModelConstants.v1.fingerprint,
            "sensitivity": sensDict,
        ] as [String: Any])
        if let diff = chargeValuesDiffer(c["output"] ?? NSNull(), actual, "ChargeModel.recoveryV1.\(id)") {
            throw CheckFailure(message: diff)
        }
        // Check bit-for-bit equality with RecoveryScorer.recovery on scored ln-domain in-bounds nights
        if r.status == .scored, let h = inputs.hrvMs, let rhr = inputs.rhrBpm,
           let hb = inputs.hrvBaseline, hb.domain == .lnMs,
           !inputs.respRrCoverageFailed,
           (inputs.respBpm == nil || (inputs.respBpm! >= 8.0 && inputs.respBpm! <= 25.0)) {
            let legacy = RecoveryScorer.recovery(
                hrv: h, rhr: rhr, resp: inputs.respBpm,
                hrvBaseline: RecoveryScorer.DriverBaseline(mean: hb.mean, spread: hb.spread),
                rhrBaseline: inputs.rhrBaseline.flatMap { $0.usable ? RecoveryScorer.DriverBaseline(mean: $0.mean, spread: $0.spread) : nil },
                respBaseline: inputs.respBaseline.flatMap { $0.usable ? RecoveryScorer.DriverBaseline(mean: $0.mean, spread: $0.spread) : nil },
                sleepPerf: inputs.restQuality,
                skinTempDev: inputs.skinTempDevC,
                hrvBaselineUsable: hb.usable,
                calibration: .v1
            )
            try expectClose(r.scoreRaw ?? -1, legacy ?? -2, tol: 1e-12, "ChargeModel == RecoveryScorer (\(id))")
        }
    }

    // Oracle 2: ChargeProvenance.build.json
    for c in try loadCases("ChargeProvenance.build.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let actual: Any
        if (i["kind"] as? String) == "decode_raw" {
            let rawMap = (i["points"] as! [String: NSNumber]).mapValues(\.doubleValue)
            let decoded = ChargeProvenanceKeys.decode(day: i["day"] as! String, valuesByKey: rawMap)!
            actual = try roundTrip([
                "state": decoded.state,
                "reason": decoded.reason,
                "reasonCode": decoded.reasonCode,
                "confidence": decoded.confidence,
                "confidenceCode": decoded.confidenceCode,
                "lowCausesMask": decoded.lowCausesMask,
                "flagsMask": decoded.flagsMask,
                "scoreRaw": decoded.scoreRaw as Any? ?? NSNull(),
                "displayInt": decoded.displayInt as Any? ?? NSNull(),
                "band": decoded.band as Any? ?? NSNull(),
                "roundTripEqual": false,
            ] as [String: Any])
        } else {
            let inputs = ChargeInputs(
                hrvMs: (i["hrvMs"] as? NSNumber)?.doubleValue,
                rhrBpm: (i["rhrBpm"] as? NSNumber)?.doubleValue,
                respBpm: (i["respBpm"] as? NSNumber)?.doubleValue,
                restQuality: (i["restQuality"] as? NSNumber)?.doubleValue,
                skinTempDevC: (i["skinTempDevC"] as? NSNumber)?.doubleValue,
                hrvBaseline: parseBase(i["hrvBaseline"]),
                rhrBaseline: parseBase(i["rhrBaseline"]),
                respBaseline: parseBase(i["respBaseline"]),
                respEstimated: (i["respEstimated"] as? Bool) ?? false,
                respRrCoverageFailed: (i["respRrCoverageFailed"] as? Bool) ?? false
            )
            let ev = ChargeEvidence(
                hrvWindowsValid: (i["hrvWindowsValid"] as? NSNumber)?.intValue,
                stagingCoverage: (i["stagingCoverage"] as? NSNumber)?.doubleValue,
                correctedBeatFrac: (i["correctedBeatFrac"] as? NSNumber)?.doubleValue
            )
            let built = ChargeProvenanceBuilder.build(ChargeProvenanceBuilder.Context(
                day: i["day"] as! String,
                anchorDay: i["anchorDay"] as? String,
                inputs: inputs,
                hasSleepSession: (i["hasSleepSession"] as? Bool) ?? true,
                sleepSettled: (i["sleepSettled"] as? Bool) ?? true,
                offWristVeto: (i["offWristVeto"] as? Bool) ?? false,
                hrvRefusedOvercount: (i["hrvRefusedOvercount"] as? Bool) ?? false,
                hrvRefusedLowConfidence: (i["hrvRefusedLowConfidence"] as? Bool) ?? false,
                hrvOvercountDiagnostic: (i["hrvOvercountDiagnostic"] as? Bool) ?? false,
                seededByImport: (i["seededByImport"] as? Bool) ?? false,
                feverDetected: (i["feverDetected"] as? Bool) ?? false,
                feverUserLogged: (i["feverUserLogged"] as? Bool) ?? false,
                feverExcludedFromBaseline: (i["feverExcludedFromBaseline"] as? Bool) ?? false,
                hrvEpochDay: i["hrvEpochDay"] as? String,
                evidence: ev
            ))
            let decoded = ChargeProvenanceKeys.decode(day: built.provenance.day, points: built.points)
            let rt = decoded.map { ChargeProvenanceKeys.encode($0) == built.points } ?? false
            var dict: [String: Any] = [
                "state": built.provenance.state,
                "reason": built.provenance.reason,
                "reasonCode": built.provenance.reasonCode,
                "confidence": built.provenance.confidence,
                "confidenceCode": built.provenance.confidenceCode,
                "lowCausesMask": built.provenance.lowCausesMask,
                "flagsMask": built.provenance.flagsMask,
                "scoreRaw": built.provenance.scoreRaw as Any? ?? NSNull(),
                "displayInt": built.provenance.displayInt as Any? ?? NSNull(),
                "band": built.provenance.band as Any? ?? NSNull(),
                "roundTripEqual": rt,
            ]
            if let det = built.provenance.reasonDetail {
                dict["reasonHave"] = det.have
                dict["reasonNeed"] = det.need
            }
            actual = try roundTrip(dict)
        }
        if let diff = chargeValuesDiffer(c["output"] ?? NSNull(), actual, "ChargeProvenance.build.\(id)") {
            throw CheckFailure(message: diff)
        }
    }

    // Oracle 3: ChargeChallengers.lnRmssd7v60.json
    for c in try loadCases("ChargeChallengers.lnRmssd7v60.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let nights = (i["priorNights"] as! [[String: Any]]).map { o in
            ChallengerNightInput(
                day: o["day"] as! String,
                hrvMs: (o["hrvMs"] as? NSNumber)?.doubleValue,
                isFever: (o["isFever"] as? Bool) ?? false
            )
        }
        let r = ChargeChallengers.lnRmssd7v60(day: i["day"] as! String, priorNights: nights)
        let actual = try roundTrip([
            "available": r.available,
            "reason": r.reason as Any? ?? NSNull(),
            "n7": r.n7,
            "n60": r.n60,
            "m7": r.m7 as Any? ?? NSNull(),
            "m60": r.m60 as Any? ?? NSNull(),
            "sd60": r.sd60 as Any? ?? NSNull(),
            "lowerEdge": r.lowerEdge as Any? ?? NSNull(),
            "upperEdge": r.upperEdge as Any? ?? NSNull(),
            "z": r.z as Any? ?? NSNull(),
            "band": r.band?.wire as Any? ?? NSNull(),
        ] as [String: Any])
        if let diff = chargeValuesDiffer(c["output"] ?? NSNull(), actual, "ChargeChallengers.lnRmssd7v60.\(id)") {
            throw CheckFailure(message: diff)
        }
    }

    // Oracle 4: ChargeChallengers.madDeadzone.json
    for c in try loadCases("ChargeChallengers.madDeadzone.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let nights = (i["priorNights"] as! [[String: Any]]).map { o in
            ChallengerNightInput(
                day: o["day"] as! String,
                hrvMs: (o["hrvMs"] as? NSNumber)?.doubleValue,
                rhrBpm: (o["rhrBpm"] as? NSNumber)?.doubleValue,
                respBpm: (o["respBpm"] as? NSNumber)?.doubleValue,
                isFever: (o["isFever"] as? Bool) ?? false
            )
        }
        let to = i["today"] as! [String: Any]
        let today = ChallengerTodayInput(
            hrvMs: (to["hrvMs"] as? NSNumber)?.doubleValue,
            rhrBpm: (to["rhrBpm"] as? NSNumber)?.doubleValue,
            respBpm: (to["respBpm"] as? NSNumber)?.doubleValue,
            restQuality: (to["restQuality"] as? NSNumber)?.doubleValue,
            skinTempDevC: (to["skinTempDevC"] as? NSNumber)?.doubleValue
        )
        let r = ChargeChallengers.madDeadzone(day: i["day"] as! String, priorNights: nights, today: today)
        let actual = try roundTrip([
            "available": r.available,
            "reason": r.reason as Any? ?? NSNull(),
            "nHrv": r.nHrv,
            "nRhr": r.nRhr,
            "nResp": r.nResp,
            "hrvMedian": r.hrvMedian as Any? ?? NSNull(),
            "hrvMad": r.hrvMad as Any? ?? NSNull(),
            "hrvSigma": r.hrvSigma as Any? ?? NSNull(),
            "rawHrvZ": r.rawHrvZ as Any? ?? NSNull(),
            "dzHrvZ": r.dzHrvZ as Any? ?? NSNull(),
            "compositeZ": r.compositeZ as Any? ?? NSNull(),
            "shadowScore": r.shadowScore as Any? ?? NSNull(),
            "displayInt": r.displayInt as Any? ?? NSNull(),
            "band": r.band as Any? ?? NSNull(),
            "discordanceCapApplied": r.discordanceCapApplied,
        ] as [String: Any])
        if let diff = chargeValuesDiffer(c["output"] ?? NSNull(), actual, "ChargeChallengers.madDeadzone.\(id)") {
            throw CheckFailure(message: diff)
        }
    }

    // 14d. C01 gap (absent vs explicit null rows) + 90-day edge + cutoff
    func w54Daily(day: String, restingHr: Int? = nil, avgHrv: Double? = nil, recovery: Double? = nil,
                  skinTempC: Double? = nil, respRateBpm: Double? = nil, totalSleepMin: Double? = nil,
                  efficiency: Double? = nil) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: totalSleepMin, efficiency: efficiency,
                    deepMin: nil, remMin: nil, lightMin: nil, disturbances: 0,
                    restingHr: restingHr, avgHrv: avgHrv, recovery: recovery,
                    strain: nil, exerciseCount: 0,
                    respRateBpm: respRateBpm, skinTempC: skinTempC)
    }

    let c01Day = "2026-04-15"
    let c01OwnAbsent: [DailyMetric] = (-7 ... -4).map { off in
        w54Daily(day: HealthspanWindow.dayKey(c01Day, plus: off), restingHr: 55, avgHrv: exp(4.0))
    } + [
        w54Daily(day: c01Day, restingHr: 96, avgHrv: exp(5.3)),
        w54Daily(day: HealthspanWindow.dayKey(c01Day, plus: 1), restingHr: 96, avgHrv: exp(5.3)),
    ]
    let c01OwnExplicitNull = c01OwnAbsent + (-3 ... -1).map { off in
        w54Daily(day: HealthspanWindow.dayKey(c01Day, plus: off), restingHr: nil, avgHrv: nil)
    }
    let resAbsent = ChargeBaselines.resolve(imported: [], own: c01OwnAbsent, scoredDay: c01Day, hrvEpoch: 0, recoveryEpoch: 0)
    let resExplicit = ChargeBaselines.resolve(imported: [], own: c01OwnExplicitNull, scoredDay: c01Day, hrvEpoch: 0, recoveryEpoch: 0)
    try expectClose(resAbsent.hrv.baseline, 4.0, tol: 1e-6, "C01 absent center == 4")
    try expectClose(resAbsent.hrv.spread, 0.08, tol: 1e-6, "C01 absent spread == 0.08")
    try expectEqual(resAbsent.hrv.nValid, 4, "C01 absent nValid == 4")
    try expectEqual(resAbsent.hrv.nightsSinceUpdate, 3, "C01 absent age == 3")
    try expectEqual(resAbsent.hrv.status, .provisional, "C01 absent provisional")
    try expectEqual(resAbsent.hrv, resExplicit.hrv, "C01 absent vs explicit null HRV state identical")

    let c01Edge: [DailyMetric] = [
        w54Daily(day: HealthspanWindow.dayKey(c01Day, plus: -91), restingHr: 96, avgHrv: exp(5.3)),
    ] + (-90 ... -87).map { off in
        w54Daily(day: HealthspanWindow.dayKey(c01Day, plus: off), restingHr: 55, avgHrv: exp(4.0))
    } + [
        w54Daily(day: c01Day, restingHr: 96, avgHrv: exp(5.3)),
        w54Daily(day: HealthspanWindow.dayKey(c01Day, plus: 1), restingHr: 96, avgHrv: exp(5.3)),
    ]
    let resEdge = ChargeBaselines.resolve(imported: [], own: c01Edge, scoredDay: c01Day, hrvEpoch: 0, recoveryEpoch: 0)
    try expectClose(resEdge.hrv.baseline, 4.0, tol: 1e-6, "C01 edge center == 4")
    try expectEqual(resEdge.hrv.nValid, 4, "C01 edge count == 4 (admits [-90..-87] only)")

    // 14e. C02 fever handoff seed-arm (13 eligible own + 1 febrile own retains 2 disjoint import seeds -> totalAccepted == 15)
    let c02Day = "2026-04-20"
    let c02Own: [DailyMetric] = (-14 ... -2).map { off in
        w54Daily(day: HealthspanWindow.dayKey(c02Day, plus: off), restingHr: 55, avgHrv: exp(4.0),
                 skinTempC: 33.0, respRateBpm: 15.0)
    } + [
        w54Daily(day: HealthspanWindow.dayKey(c02Day, plus: -1), restingHr: 65, avgHrv: exp(4.0 - 4.0 * 0.10024),
                 skinTempC: 34.0, respRateBpm: 15.0),
    ]
    let c02Imported: [DailyMetric] = (-20 ... -19).map { off in
        w54Daily(day: HealthspanWindow.dayKey(c02Day, plus: off), restingHr: 55, avgHrv: exp(4.0), respRateBpm: 15.0)
    }
    let resC02 = ChargeBaselines.resolve(imported: c02Imported, own: c02Own, scoredDay: c02Day, hrvEpoch: 0, recoveryEpoch: 0)
    try expectEqual(resC02.hrvHistory.ownValidNights, 13, "C02 seed-arm ownAccepted == 13 (febrile night excluded)")
    try expect(resC02.hrvHistory.seededByImport, "C02 seed-arm retains import seed when ownAccepted == 13")
    try expectEqual(resC02.hrv.nValid, 15, "C02 seed-arm totalAccepted == 15 (13 own + 2 disjoint imports)")

    // 14f. RecoveryScorer+Trace logs discordance cap and saturates easedHrvZ
    let (_, capLines) = RecoveryScorer.recoveryTrace(
        hrv: exp(4.5012), rhr: 64.0, resp: nil,
        hrvBaseline: BaselineState(baseline: 4.0, spread: 0.10, nValid: 20, nightsSinceUpdate: 0, status: .trusted),
        rhrBaseline: BaselineState(baseline: 56.0, spread: 4.0 / 1.253, nValid: 20, nightsSinceUpdate: 0, status: .trusted),
        respBaseline: nil, sleepPerf: 0.85
    )
    try expect(capLines.contains { $0.contains("discordanceCapped=true") }, "recoveryTrace logs discordanceCapped=true")

    // 14g. Store round-trip (persistComputedScores -> read.chargeProvenance & Range), accepted->refused stale-clear,
    // and charge.drivers byte-identity
    let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("noop-w54-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmpDir) }
    let store = try await WhoopStore(path: tmpDir.appendingPathComponent("w54.sqlite").path)
    let devId = "whoop-w54-synth"
    let compId = devId + "-noop"
    let reader = StoreReader(store: store, activeDeviceId: devId, registeredWhoopIds: [devId])

    let scoredDay = "2026-04-15"
    let c03BaseHrv = TermBaseline(mean: 4.0, spread: 0.10, nValid: 20, nightsSinceUpdate: 0, status: .trusted, domain: .lnMs)
    let c03BaseRhr = TermBaseline(mean: 56.0, spread: 4.0 / 1.253, nValid: 20, nightsSinceUpdate: 0, status: .trusted, domain: .linear)
    let builtAccepted = ChargeProvenanceBuilder.build(ChargeProvenanceBuilder.Context(
        day: scoredDay,
        anchorDay: "2026-04-14",
        inputs: ChargeInputs(hrvMs: exp(4.5012), rhrBpm: 63.0, restQuality: 0.85,
                             hrvBaseline: c03BaseHrv, rhrBaseline: c03BaseRhr)
    ))
    let dailyRow = w54Daily(day: scoredDay, restingHr: 63, avgHrv: exp(4.5012),
                            recovery: builtAccepted.provenance.scoreRaw, totalSleepMin: 460, efficiency: 0.90)
    try await store.persistComputedScores(
        dailyMetrics: [dailyRow],
        metricPoints: [MetricPoint(day: scoredDay, key: "sleep_performance", value: 85.0)],
        provenance: [ScoreInputProvenanceRow(day: scoredDay, key: "recovery", sourceId: devId)],
        deviceId: compId, from: scoredDay, to: scoredDay,
        replaceMetricKeys: ChargeProvenanceKeys.all
    )
    let driversBefore = CoreRead.json(await CoreRead.chargeDrivers(scoredDay, reader: reader))
    try await store.upsertMetricSeries(builtAccepted.points, deviceId: compId)
    // The fallback lane keeps an accepted snapshot after the active lane transitions to refused.
    let fallbackId = MetricResolver.whoopSource + "-noop"
    try await store.upsertMetricSeries(builtAccepted.points, deviceId: fallbackId)
    let readBack = await CoreRead.chargeProvenance(scoredDay, reader: reader)
    try expectEqual(readBack.state, "stored", "store round-trip state == stored")
    try expectEqual(readBack.modelVersion, "recovery-v1", "store round-trip modelVersion == recovery-v1")
    try expectEqual(readBack.displayInt, 86, "store round-trip displayInt == 86")
    try expectEqual(readBack.band, "green", "store round-trip band == green")
    try expectEqual(readBack.anchorDay, "2026-04-14", "store round-trip anchorDay preserved")

    // Check charge.drivers remains intact & byte-identical before/after provenance storage
    try expectEqual(readBack, builtAccepted.provenance, "stored provenance preserves the complete snapshot")
    let driversAfter = CoreRead.json(await CoreRead.chargeDrivers(scoredDay, reader: reader))
    try expectEqual(driversBefore, driversAfter, "charge.drivers remains deterministic/byte-identical")

    // Accepted -> refused stale-clear in single persistComputedScores transaction
    let builtRefused = ChargeProvenanceBuilder.build(ChargeProvenanceBuilder.Context(
        day: scoredDay,
        anchorDay: "2026-04-14",
        inputs: ChargeInputs(hrvMs: nil, rhrBpm: 63.0, restQuality: 0.85,
                             hrvBaseline: c03BaseHrv, rhrBaseline: c03BaseRhr),
        hasSleepSession: true,
        sleepSettled: true
    ))
    let unscoredRow = w54Daily(day: scoredDay, restingHr: 63, avgHrv: nil, recovery: nil,
                               totalSleepMin: 460, efficiency: 0.90)
    try await store.persistComputedScores(
        dailyMetrics: [unscoredRow],
        metricPoints: builtRefused.points,
        provenance: [],
        deviceId: compId, from: scoredDay, to: scoredDay,
        replaceMetricKeys: ChargeProvenanceKeys.all
    )
    let readRefused = await CoreRead.chargeProvenance(scoredDay, reader: reader)
    try expectEqual(readRefused.state, "stored", "stale-clear keeps stored state")
    try expectEqual(readRefused.reason, "hrv_missing", "stale-clear updates reason to hrv_missing")
    try expectEqual(readRefused.scoreRaw, nil, "stale-clear clears charge_score_raw")
    try expectEqual(readRefused.compositeZ, nil, "stale-clear clears charge_composite_z")
    let staleZ = try await store.metricSeries(deviceId: compId, key: "charge_hrv_z", from: scoredDay, to: scoredDay)
    try expect(staleZ.isEmpty, "stale-clear removes old charge_hrv_z row")

    // Range read cap & demo seeding verification
    let demoStore = try await WhoopStore(path: tmpDir.appendingPathComponent("demo.sqlite").path)
    _ = try await CoreDemo.seedIfEmpty(store: demoStore, deviceId: "demo-strap", now: demoNoonToday())
    let demoReader = StoreReader(store: demoStore, activeDeviceId: "demo-strap", registeredWhoopIds: ["demo-strap"])
    let allDemoDays = try await demoStore.dailyMetrics(deviceId: "demo-strap-noop", from: "2000-01-01", to: "2099-12-31")
    try expectEqual(allDemoDays.count, CoreDemo.days, "demo daily fixture present")
    let firstD = allDemoDays.first!.day, lastD = allDemoDays.last!.day
    let seeded = await CoreRead.chargeProvenanceRange(from: firstD, to: lastD, reader: demoReader)
    try expect(seeded.contains { $0.state == "stored" && $0.confidence == "solid" }, "CoreDemo seeds solid night")
    try expect(seeded.contains { $0.state == "stored" && $0.confidence == "low" }, "CoreDemo seeds low-confidence night")
    try expect(seeded.contains { $0.state == "stored" && $0.confidence == "calibrating" }, "CoreDemo seeds calibrating night")
    try expect(seeded.contains { $0.state == "legacy" }, "CoreDemo seeds legacy night")

    let lastInCap = HealthspanWindow.dayKey(scoredDay, plus: 399)
    let firstBeyond = HealthspanWindow.dayKey(scoredDay, plus: 400)
    try await store.upsertMetricSeries([lastInCap, firstBeyond].map {
        MetricPoint(day: $0, key: "charge_reason", value: 11)
    }, deviceId: compId)
    let capped = await CoreRead.chargeProvenanceRange(from: scoredDay, to: firstBeyond, reader: reader)
    try expectEqual(capped.map(\.day), [scoredDay, lastInCap], "range cap is 400 calendar days inclusive")
}

// MARK: - 15. W5.3 Sleep Provenance Oracles, Byte-Identity, Store Round-Trip & S04/S07/S08/S12 (#67)

private func testW53SleepProvenanceOraclesStoreAndLifecycle() async throws {
    let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    let oracleDir = repoRoot.appendingPathComponent("noop-android/android/app/src/test/resources/core_parity")

    func loadCases(_ file: String) throws -> [[String: Any]] {
        let url = oracleDir.appendingPathComponent(file)
        let data = try Data(contentsOf: url)
        let root = try JSONSerialization.jsonObject(with: data) as! [String: Any]
        return root["cases"] as! [[String: Any]]
    }

    func roundTrip(_ value: Any) throws -> Any {
        let data = try JSONSerialization.data(withJSONObject: value)
        return try JSONSerialization.jsonObject(with: data)
    }

    func sleepDiffer(_ expected: Any, _ actual: Any, _ path: String) -> String? {
        switch (expected, actual) {
        case (is NSNull, is NSNull): return nil
        case (let e as NSNumber, let a as NSNumber):
            if CFGetTypeID(e) == CFBooleanGetTypeID() || CFGetTypeID(a) == CFBooleanGetTypeID() {
                return CFGetTypeID(e) == CFGetTypeID(a) && e.boolValue == a.boolValue ? nil : "\(path): expected \(e), got \(a)"
            }
            let x = e.doubleValue, y = a.doubleValue
            return abs(x - y) <= 1e-9 * max(1.0, abs(x)) ? nil : "\(path): expected \(x), got \(y)"
        case (let e as String, let a as String):
            return e == a ? nil : "\(path): expected \(e), got \(a)"
        case (let e as [Any], let a as [Any]):
            guard e.count == a.count else { return "\(path): expected \(e.count) items, got \(a.count)" }
            for (idx, pair) in zip(e, a).enumerated() {
                if let d = sleepDiffer(pair.0, pair.1, "\(path)[\(idx)]") { return d }
            }
            return nil
        case (let e as [String: Any], let a as [String: Any]):
            guard Set(e.keys) == Set(a.keys) else { return "\(path): keys differ" }
            for k in e.keys {
                if let d = sleepDiffer(e[k]!, a[k]!, "\(path).\(k)") { return d }
            }
            return nil
        default:
            return "\(path): expected \(expected), got \(actual)"
        }
    }

    // 15a. All 10 W5.3 Parity Oracles
    // Oracle 1: SleepStreamCoverage.compute.json
    for c in try loadCases("SleepStreamCoverage.compute.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let hr = (i["hr"] as! [[NSNumber]]).map { ($0[0].intValue, $0[1].intValue) }
        let grav = (i["gravity"] as! [[NSNumber]]).map { ($0[0].intValue, $0[1].doubleValue, $0[2].doubleValue, $0[3].doubleValue) }
        let rr = (i["rr"] as! [[NSNumber]]).map { ($0[0].intValue, $0[1].intValue) }
        let skin = (i["skinTemp"] as! [[NSNumber]]).map { ($0[0].intValue, $0[1].doubleValue) }
        let band = (i["bandTs"] as! [NSNumber]).map(\.intValue)
        let cov = SleepStreamCoverage.compute(start: (i["start"] as! NSNumber).intValue, end: (i["end"] as! NSNumber).intValue,
                                              hr: hr, gravity: grav, rr: rr, skinTemp: skin, bandTs: band)
        let actual = try roundTrip([
            "expectedSeconds": cov.expectedSeconds, "hrSeconds": cov.hrSeconds, "gravitySeconds": cov.gravitySeconds,
            "rrSeconds": cov.rrSeconds, "skinTempSeconds": cov.skinTempSeconds, "bandSeconds": cov.bandSeconds,
            "isGravitySparse": cov.isGravitySparse,
            "hrText": cov.percentText(cov.hrSeconds) as Any? ?? NSNull(),
            "gravityText": cov.percentText(cov.gravitySeconds) as Any? ?? NSNull(),
            "rrText": cov.percentText(cov.rrSeconds) as Any? ?? NSNull(),
            "skinText": cov.percentText(cov.skinTempSeconds) as Any? ?? NSNull(),
        ] as [String: Any])
        if let d = sleepDiffer(c["output"]!, actual, "SleepStreamCoverage.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 2: SleepEpochConfidence.posterior.json
    for c in try loadCases("SleepEpochConfidence.posterior.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let ems = (i["emissions"] as! [[String: NSNumber]]).map { $0.mapValues(\.doubleValue) }
        let tr = (i["transition"] as! [String: [String: NSNumber]]).mapValues { $0.mapValues(\.doubleValue) }
        let pi = (i["logPrior"] as! [String: NSNumber]).mapValues(\.doubleValue)
        let labels = i["labels"] as! [String]
        let mask = i["validMask"] as? [Bool]
        let res = SleepEpochConfidence.posterior(emissions: ems, transition: tr, logPrior: pi, labels: labels, validMask: mask)
        let actual: Any
        if id == "underflow_safe_200" {
            actual = try roundTrip([
                "firstConf": res.first?.conf as Any? ?? NSNull(),
                "midConf": res[100].conf as Any? ?? NSNull(),
                "lastConf": res.last?.conf as Any? ?? NSNull(),
            ] as [String: Any])
        } else {
            actual = try roundTrip([
                "epochs": res.map { [
                    "conf": $0.conf as Any? ?? NSNull(),
                    "margin": $0.margin as Any? ?? NSNull(),
                    "binaryAsleepProb": $0.binaryAsleepProb as Any? ?? NSNull(),
                ] as [String: Any] }
            ])
        }
        if let d = sleepDiffer(c["output"]!, actual, "SleepEpochConfidence.posterior.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 3: SleepEpochConfidence.classify.json
    for c in try loadCases("SleepEpochConfidence.classify.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let post: [Double?]? = (i["posterior"] as? [Any])?.map { ($0 as? NSNumber)?.doubleValue }
        let r = SleepEpochConfidence.classify(
            posterior: post,
            hrPresent: i["hrPresent"] as! [Bool],
            gravityPresent: i["gravityPresent"] as! [Bool],
            offWrist: i["offWrist"] as! [Bool],
            onWristBad: i["onWristBad"] as? [Bool],
            hrFlagBad: i["hrFlagBad"] as? [Bool],
            rrCountBad: i["rrCountBad"] as? [Bool],
            rrBeatTimeMs: (i["rrBeatTimeMs"] as? [NSNumber])?.map(\.intValue),
            epochDurationS: (i["epochDurationS"] as? [NSNumber])?.map(\.intValue),
            explicitUnscored: i["explicitUnscored"] as? [Bool]
        )
        let dict: [String: Any]
        switch id {
        case "s03_r18_five_excluded_one_clean":
            dict = ["scored": r.scored, "unsure": r.unsure, "unscored": r.unscored, "excludedUnion": r.excludedUnion,
                    "excludedOffWrist": r.excludedOffWrist, "excludedOnWrist": r.excludedOnWrist,
                    "excludedHrFlag": r.excludedHrFlag, "excludedRrCount": r.excludedRrCount,
                    "excludedRrOvercount": r.excludedRrOvercount, "kinds": r.kinds.map(\.rawValue)]
        case "s03_beat_time_33000_vs_33001":
            dict = ["scored": r.scored, "unsure": r.unsure, "unscored": r.unscored, "excludedUnion": r.excludedUnion,
                    "kinds": r.kinds.map(\.rawValue)]
        case "s05_boundary_0_60_and_all_unscored", "s05_all_unscored_nil_fraction":
            dict = ["scored": r.scored, "unsure": r.unsure, "unscored": r.unscored, "excludedUnion": r.excludedUnion,
                    "unsureFraction": r.unsureFraction as Any? ?? NSNull(), "kinds": r.kinds.map(\.rawValue)]
        default:
            dict = ["scored": r.scored, "unsure": r.unsure, "unscored": r.unscored, "excludedUnion": r.excludedUnion,
                    "unsureFraction": r.unsureFraction as Any? ?? NSNull()]
        }
        if let d = sleepDiffer(c["output"]!, try roundTrip(dict), "SleepEpochConfidence.classify.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 4: SleepEpochSidecar.codec.json
    for c in try loadCases("SleepEpochSidecar.codec.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let kinds = (i["kinds"] as! [NSNumber]).map { SleepEpochKind(rawValue: $0.intValue)! }
        let conf = (i["conf"] as! [Any]).map { ($0 as? NSNumber)?.doubleValue }
        let stages = i["stagesJSON"] as! String
        let enc = SleepEpochSidecar.encode(
            start: (i["start"] as! NSNumber).intValue, end: (i["end"] as! NSNumber).intValue,
            method: (i["method"] as! NSNumber).intValue, engine: (i["engine"] as! NSNumber).intValue,
            stagesJSON: stages, epochs: SleepEpochConfidence(kinds: kinds, confidence: conf)
        )
        let actual = try roundTrip([
            "encoded": enc,
            "decodedValid": SleepEpochSidecar.decode(enc, expectingStagesJSON: stages) != nil,
            "wrongSigValid": SleepEpochSidecar.decode(enc, expectingStagesJSON: stages + " ") != nil,
            "badSumValid": SleepEpochSidecar.decode(enc.replacingOccurrences(of: "\"n\":4", with: "\"n\":5"), expectingStagesJSON: stages) != nil,
            "sigHex": SleepProvenanceMath.hex64(SleepEpochSidecar.signature(stages)),
        ] as [String: Any])
        if let d = sleepDiffer(c["output"]!, actual, "SleepEpochSidecar.codec.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 5: SleepProvenance.build.json
    for c in try loadCases("SleepProvenance.build.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let kinds = (i["kinds"] as! [NSNumber]).map { SleepEpochKind(rawValue: $0.intValue)! }
        let conf = (i["conf"] as! [Any]).map { ($0 as? NSNumber)?.doubleValue }
        let ep = SleepEpochConfidence(kinds: kinds, confidence: conf,
                                      excludedOffWrist: kinds.filter { $0 == .excludedOffWrist }.count)
        let cov: SleepStreamCoverage? = (i["covExp"] as? NSNumber).map { expS in
            SleepStreamCoverage(expectedSeconds: expS.intValue, hrSeconds: (i["covHr"] as! NSNumber).intValue,
                                gravitySeconds: (i["covGrav"] as! NSNumber).intValue, rrSeconds: (i["covRr"] as! NSNumber).intValue,
                                skinTempSeconds: (i["covSkin"] as! NSNumber).intValue, bandSeconds: (i["covBand"] as! NSNumber).intValue)
        }
        let reg: SleepRegularity? = (i["sri"] as? NSNumber).map { sri in
            SleepRegularity(sri: sri.doubleValue, matchedPairs: (i["sriPairs"] as! NSNumber).intValue,
                            dayPairs: (i["sriDays"] as! NSNumber).intValue, midsleepMin: (i["midMin"] as! NSNumber).intValue,
                            midsleepMeanMin: (i["midMean"] as! NSNumber).intValue, midsleepSdMin: (i["midSd"] as! NSNumber).doubleValue)
        }
        let ch: SleepAbComparison.Arm? = (i["chMethod"] as? String).map { m in
            SleepAbComparison.Arm(method: m, tstMin: (i["chTst"] as! NSNumber).doubleValue,
                                  deepMin: (i["chDeep"] as! NSNumber).doubleValue, remMin: (i["chRem"] as! NSNumber).doubleValue,
                                  lightMin: (i["chLight"] as! NSNumber).doubleValue, wakeMin: (i["chWake"] as! NSNumber).doubleValue)
        }
        let built = SleepProvenanceBuilder.build(SleepProvenanceBuilder.Context(
            day: i["day"] as! String, originCode: (i["originCode"] as! NSNumber).intValue,
            method: i["method"] as? String, engine: (i["engine"] as! NSNumber).intValue,
            sessions: [.init(detectedStartTs: (i["start"] as! NSNumber).intValue, effectiveStartTs: (i["start"] as! NSNumber).intValue,
                             endTs: (i["end"] as! NSNumber).intValue, stagesJSON: i["stagesJSON"] as! String, epochs: ep)],
            coverage: cov, clock: SleepClockSource(rawValue: (i["clock"] as! NSNumber).intValue) ?? .unknownLegacy,
            clockOffsetS: (i["clockOffsetS"] as! NSNumber).intValue,
            bandVeto: SleepBandVeto(rawValue: (i["bandVeto"] as! NSNumber).intValue) ?? .off,
            confidenceBasis: (i["confidenceBasis"] as? NSNumber)?.intValue ?? 1,
            detectorStartTs: (i["detectorStartTs"] as? NSNumber)?.intValue,
            detectorEndTs: (i["detectorEndTs"] as? NSNumber)?.intValue,
            regularity: reg, challenger: ch
        ))
        let decoded = SleepProvenanceKeys.decode(day: built.provenance.day, points: built.points)
        let rtOk = decoded.map { $0.signature == built.signature && SleepProvenanceKeys.encode($0.provenance, signature: $0.signature) == built.points } ?? false
        let actual = try roundTrip([
            "state": built.provenance.state.rawValue, "isGravitySparse": built.provenance.isGravitySparse,
            "flagsMask": built.provenance.flagsMask, "epochsScored": built.provenance.epochsScored,
            "epochsUnsure": built.provenance.epochsUnsure, "epochsUnscored": built.provenance.epochsUnscored,
            "excludedOffWrist": built.provenance.excludedOffWrist,
            "unsurePercent": built.provenance.unsurePercent as Any? ?? NSNull(),
            "roundTripEqual": rtOk, "sigHex": SleepProvenanceMath.hex64(built.signature),
        ] as [String: Any])
        if let d = sleepDiffer(c["output"]!, actual, "SleepProvenance.build.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 6: SleepClock.assign.json
    func parseZone(_ o: [String: Any]) -> SleepClock.ZoneRule {
        let trs = (o["transitions"] as! [[String: Any]]).map {
            SleepClock.ZoneRule.Transition(utcEpoch: ($0["utcEpoch"] as! NSNumber).intValue, offsetSec: ($0["offsetSec"] as! NSNumber).intValue)
        }
        return SleepClock.ZoneRule(defaultOffsetSec: (o["defaultOffsetSec"] as! NSNumber).intValue, transitions: trs)
    }
    for c in try loadCases("SleepClock.assign.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let anchors = (i["anchors"] as! [[NSNumber]]).map { SleepClock.Anchor(strapUnix: $0[0].intValue, wallUnix: $0[1].intValue) }
        let r = SleepClock.assign(
            rawStart: (i["rawStart"] as! NSNumber).intValue, rawEnd: (i["rawEnd"] as! NSNumber).intValue,
            anchors: anchors, zone: parseZone(i["zone"] as! [String: Any]),
            alreadyCorrected: i["alreadyCorrected"] as! Bool
        )
        let actual = try roundTrip([
            "startTs": r.startTs as Any? ?? NSNull(), "endTs": r.endTs as Any? ?? NSNull(),
            "durationS": r.durationS, "fullEpochs30": r.fullEpochs30, "appliedOffsetS": r.appliedOffsetS,
            "clockSource": r.clockSource.wire, "wakeDay": r.wakeDay as Any? ?? NSNull(), "badClock": r.badClock,
        ] as [String: Any])
        if let d = sleepDiffer(c["output"]!, actual, "SleepClock.assign.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 7: SleepRegularity.sri.json
    for c in try loadCases("SleepRegularity.sri.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let eps = (i["epochs"] as! [[Any]]).map {
            SleepRegularity.SriEpoch(ts: ($0[0] as! NSNumber).intValue, asleep: $0[1] as! Bool)
        }
        let r = SleepRegularity.sri(epochs: eps)
        let actual = try roundTrip(["sri": r.sri as Any? ?? NSNull(), "matchedPairs": r.matchedPairs, "agreedPairs": r.agreedPairs] as [String: Any])
        if let d = sleepDiffer(c["output"]!, actual, "SleepRegularity.sri.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 8: SleepRegularity.midsleep.json
    for c in try loadCases("SleepRegularity.midsleep.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let z = parseZone(i["zone"] as! [String: Any])
        let nights = (i["nights"] as! [[String: Any]]).map {
            SleepRegularity.NightSpan(day: $0["day"] as! String, asleepStartTs: ($0["start"] as! NSNumber).intValue,
                                      asleepEndTs: ($0["end"] as! NSNumber).intValue)
        }
        let r = SleepRegularity.midsleep(nights: nights, offsetSecFor: { z.offsetSec(at: $0) })
        let actual = try roundTrip([
            "meanSec": r.meanSec as Any? ?? NSNull(), "meanMin": r.meanMin as Any? ?? NSNull(),
            "nightsUsed": r.nightsUsed, "resultantLength": r.resultantLength as Any? ?? NSNull(),
        ] as [String: Any])
        if let d = sleepDiffer(c["output"]!, actual, "SleepRegularity.midsleep.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 9: SleepAbComparison.diff.json
    for c in try loadCases("SleepAbComparison.diff.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        func parseSegs(_ arr: [[String: Any]]) -> [StageSegment] {
            arr.map { StageSegment(start: ($0["start"] as! NSNumber).intValue, end: ($0["end"] as! NSNumber).intValue, stage: $0["stage"] as! String) }
        }
        let ref = SleepAbComparison.arm(method: "stored", stages: parseSegs(i["reference"] as! [[String: Any]]))
        let arms = (i["arms"] as! [[String: Any]]).map {
            SleepAbComparison.arm(method: $0["method"] as! String, stages: parseSegs($0["stages"] as! [[String: Any]]))
        }
        let deltas = SleepAbComparison.diff(reference: ref, arms: arms)
        let actual = try roundTrip([
            "deltas": deltas.map { [
                "method": $0.method, "tstMin": $0.tstMin, "deepMin": $0.deepMin, "remMin": $0.remMin,
                "lightMin": $0.lightMin, "wakeMin": $0.wakeMin, "unscoredMin": $0.unscoredMin,
                "onsetMin": $0.onsetMin as Any? ?? NSNull(), "finalWakeMin": $0.finalWakeMin as Any? ?? NSNull(),
            ] as [String: Any] }
        ])
        if let d = sleepDiffer(c["output"]!, actual, "SleepAbComparison.diff.\(id)") { throw CheckFailure(message: d) }
    }

    // Oracle 10: SleepNapStaging.twoClass.json
    for c in try loadCases("SleepNapStaging.twoClass.json") {
        let i = c["input"] as! [String: Any]
        let id = i["id"] as! String
        let actual: Any
        if let cs = (i["candStart"] as? NSNumber)?.intValue {
            let ce = (i["candEnd"] as! NSNumber).intValue
            let acc = (i["accepted"] as! [[NSNumber]]).map { (start: $0[0].intValue, end: $0[1].intValue) }
            let dis = Set(i["dismissed"] as! [String])
            let resolved = SleepNapCandidate.resolve(start: cs, end: ce, meanHr: 65, order: 0.8, acceptedWindows: acc, dismissedIds: dis)
            actual = try roundTrip(["id": resolved.id, "state": resolved.state.rawValue])
        } else {
            let s = (i["start"] as! NSNumber).intValue
            let dur = (i["durationS"] as! NSNumber).intValue
            let hasRaw = i["hasRaw"] as! Bool
            let grav = hasRaw ? (0..<dur).map { GravitySample(ts: s + $0, x: 0, y: 0, z: 1) } : []
            var hr: [HRSample] = []
            if hasRaw {
                let wr = i["wakeOffsetRange"] as! [NSNumber]
                let wLo = wr[0].intValue, wHi = wr[1].intValue
                let aBpm = (i["asleepBpm"] as! NSNumber).intValue
                let wBpm = (i["wakeBpm"] as! NSNumber).intValue
                hr = (0..<dur).map { off in HRSample(ts: s + off, bpm: (off >= wLo && off < wHi) ? wBpm : aBpm) }
            }
            let r = SleepNapStaging.twoClass(start: s, end: s + dur, gravity: grav, hr: hr,
                                             awakeAnchorBpm: (i["anchorBpm"] as? NSNumber)?.doubleValue, allowNoRawFallback: true)
            actual = try roundTrip([
                "asleepSeconds": r.asleepSeconds, "wakeSeconds": r.wakeSeconds, "unscoredSeconds": r.unscoredSeconds,
                "qualifiedSuggestion": r.qualifiedSuggestion,
                "binaryOnly": r.segments.allSatisfy { $0.stage == "asleep" || $0.stage == "wake" },
                "segmentStages": r.segments.map(\.stage),
            ] as [String: Any])
        }
        if let d = sleepDiffer(c["output"]!, actual, "SleepNapStaging.twoClass.\(id)") { throw CheckFailure(message: d) }
    }

    // 15b. S04 Strap-on-table rejection (empty HR & whole-window WRIST_OFF)
    let tableStart = 1_735_682_400 // 22:00 UTC
    let tableGrav = (0..<(8 * 3600)).map { GravitySample(ts: tableStart + $0, x: 0, y: 0, z: 1) }
    let tableSessions = SleepStager.detectSleep(hr: [], gravity: tableGrav, method: .v3)
    try expectEqual(tableSessions.count, 0, "S04: strap on table with empty HR yields 0 sessions")
    let phantomHr = (0..<(8 * 3600)).map { HRSample(ts: tableStart + $0, bpm: 55) }
    let wristOffSessions = SleepStager.detectSleep(hr: phantomHr, gravity: tableGrav,
                                                   wristOff: [(tableStart, tableStart + 8 * 3600)], method: .v3)
    try expectEqual(wristOffSessions.count, 0, "S04: whole-window WRIST_OFF vetoes phantom HR")
    let desk = SleepEvidence(phantomHr.map { V18AuxSample(ts: $0.ts, opticalBaselineA: 0, opticalBaselineB: 0) })
    let deskHR = phantomHr.filter { !desk.rejectedHR.contains($0.ts) }
    try expectEqual(SleepStager.detectSleep(hr: deskHR, gravity: tableGrav, method: .v3).count, 0,
                    "S04: paired-zero baselines veto phantom HR")
    let holeStart = 1_700_000_010
    let holeGravity = (0..<1560).compactMap { i -> GravitySample? in
        guard i < 30 || i >= 1530 else { return nil }
        return GravitySample(ts: holeStart + i, x: 0, y: 0, z: 1)
    }
    let holeStages = SleepStagerV2.stageSession(start: holeStart, end: holeStart + 1560, grav: holeGravity,
                                               hr: [], rr: [], resp: [])
    try expectEqual(holeStages.filter { $0.stage == "unscored" },
                    [StageSegment(start: holeStart + 30, end: holeStart + 1530, stage: "unscored")],
                    "S02: actual staging retains exactly the unobserved 25 minutes")

    // 15c. S12 Adaptive z-angle exact 75-min still window check + no-wear rejection
    let zStart = 1_735_689_600
    let zGrav = (0..<4500).map { GravitySample(ts: zStart + $0, x: 0, y: 0, z: 1) }
    let zWin = SleepStager.detectAdaptiveZAngleWindows(gravity: zGrav)
    try expectClose(zWin.q10Deg ?? -1, 0.0, tol: 1e-12, "S12: q10 == 0 deg")
    try expectClose(zWin.thresholdDeg ?? -1, 0.13, tol: 1e-12, "S12: theta clamped to 0.13 deg")
    try expectEqual(zWin.runs.count, 1, "S12: 1 adaptive run")
    try expectEqual(zWin.runs.first?.start, zStart + 150, "S12: first m_j at cell 30 (+150 s)")
    try expectEqual(zWin.runs.first?.end, zStart + 4500, "S12: run ends at +4500 s (4350 s)")
    try expectEqual(SleepStager.shadow(.hdczaWindow, hr: [], gravity: zGrav).count, 0, "S12: no wear -> 0 shadow sessions")

    // 15d. S08 Hand-edit efficiency lock on upsertSleepSessions + reclipPreservingUnscored
    let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("noop-w53-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmpDir) }
    let dbPath = tmpDir.appendingPathComponent("w53.sqlite").path
    try expectEqual(ShadowSession.start(path: dbPath, deviceId: "w53-demo"), 0, "W5.3 ShadowSession start")
    defer { ShadowSession.stop() }
    guard let (store, _) = ShadowSession.storeAndPath else { throw CheckFailure(message: "Missing W5.3 shadow store") }
    let demoCount = try await CoreDemo.seedIfEmpty(store: store, deviceId: "w53-demo", now: demoNoonToday())
    try expectEqual(demoCount, CoreDemo.days, "W5.3 CoreDemo seeds all days")
    let demoReader = StoreReader(store: store, activeDeviceId: "w53-demo", registeredWhoopIds: ["w53-demo"])
    let demoDays = try await store.dailyMetrics(deviceId: "w53-demo-noop", from: "2000-01-01", to: "2099-12-31").map(\.day).sorted()
    let latestDay = demoDays.last!

    // Byte-identity guard on existing reads across ALL 6 new W5.3 read-only RPCs
    let dayBefore = await CoreCall.run("read.day", "{\"day\":\"\(latestDay)\"}")
    let sessBefore = await CoreCall.run("read.sleepSessions", "{\"from\":0,\"to\":2100000000,\"computed\":1}")
    let midBefore = await CoreCall.run("read.habitualMidsleep", "{\"from\":0,\"to\":2100000000}")
    let debtBefore = await CoreCall.run("sleep.debt", "{}")

    let allProv = await CoreRead.sleepProvenanceRange(from: demoDays.first!, to: latestDay, reader: demoReader)
    try expect(allProv.contains { $0.isGravitySparse && $0.coverage?.percent($0.coverage!.gravitySeconds) == 25 }, "CoreDemo seeds 25% sparse-gravity night")
    try expect(allProv.contains { $0.epochsUnsure > 0 && $0.unsurePercent != nil }, "CoreDemo seeds unsure-epochs night")
    try expect(allProv.contains { $0.epochsUnscored == 50 }, "CoreDemo seeds 25m-hole-unscored (50 epochs) night")
    try expect(allProv.contains { $0.state == .edited && $0.originCode == 3 && $0.detectorStartTs != nil }, "CoreDemo seeds hand-edited night")
    try expect(allProv.contains { $0.state == .legacy }, "CoreDemo seeds legacy night")

    // Verify detected-nap demo scenario (back == 1)
    let napDay = demoDays[demoDays.count - 2]
    let napResp = await CoreRead.sleepNapCandidates(day: napDay, dismissedIds: [], config: NapDetector.Config(enabled: true), reader: demoReader)
    try expectEqual(napResp.candidates.count, 1, "CoreDemo back==1 detected-nap candidate surfaced")
    try expectEqual(napResp.candidates.first?.state, .pending, "CoreDemo nap candidate is pending")

    // Call all 6 new read-only RPCs via CoreCall
    _ = await CoreCall.run("read.sleepProvenance", "{\"day\":\"\(latestDay)\"}")
    _ = await CoreCall.run("read.sleepProvenanceRange", "{\"from\":\"\(demoDays.first!)\",\"to\":\"\(latestDay)\"}")
    _ = await CoreCall.run("read.sleepEpochs", "{\"day\":\"\(latestDay)\",\"features\":1}")
    _ = await CoreCall.run("read.sleepRegularity", "{\"day\":\"\(latestDay)\",\"window\":7}")
    _ = await CoreCall.run("read.sleepAbCompare", "{\"day\":\"\(latestDay)\",\"methods\":[\"v1\",\"v3\",\"adaptive-zangle-v1\"]}")
    _ = await CoreCall.run("read.sleepNapCandidates", "{\"day\":\"\(napDay)\",\"dismissed\":[]}")

    try expectEqual(await CoreCall.run("read.day", "{\"day\":\"\(latestDay)\"}"), dayBefore, "I1: read.day byte-identical")
    try expectEqual(await CoreCall.run("read.sleepSessions", "{\"from\":0,\"to\":2100000000,\"computed\":1}"), sessBefore, "I1: read.sleepSessions byte-identical")
    try expectEqual(await CoreCall.run("read.habitualMidsleep", "{\"from\":0,\"to\":2100000000}"), midBefore, "I1: read.habitualMidsleep byte-identical")
    try expectEqual(await CoreCall.run("sleep.debt", "{}"), debtBefore, "I1: sleep.debt byte-identical")

    let sriDevice = "w53-sri"
    let sriStart = 1_700_000_010
    let sriRows = (0..<2).flatMap { dayOffset in
        (0...243).flatMap { cell in
            (0..<15).map { second in
                let t = sriStart + dayOffset * 86_400 + cell * 30 + second
                let state = cell == 240 ? 1 : 0
                return SleepStateSample(ts: t, state: state, rawByte: (state << 4) | (cell % 4))
            }
        }
    }
    let sriAux = sriRows.compactMap { row -> V18AuxSample? in
        let offset = (row.ts - sriStart) % 86_400
        // One raw-code-1 cell has no contact, another wake cell has just 14 corroborated observations.
        if offset / 30 == 241 || (offset / 30 == 243 && offset % 30 == 14) { return nil }
        return V18AuxSample(ts: row.ts, opticalBaselineA: 128, opticalBaselineB: 80)
    }
    let eventStart = sriStart + 242 * 30
    let events = [WhoopEvent(ts: eventStart, kind: "WRIST_OFF", payload: [:]),
                  WhoopEvent(ts: eventStart + 30, kind: "WRIST_ON", payload: [:])]
    _ = try await store.insert(Streams(sleepState: sriRows, v18Aux: sriAux, events: events),
                               deviceId: sriDevice, clock: .strapClockRaw)
    let sriDay = HostTimeZone.dayKey(forEpoch: sriStart + 86_400 + 240 * 30)
    let sriReader = StoreReader(store: store, activeDeviceId: sriDevice, registeredWhoopIds: [sriDevice])
    let observedSRI = await CoreRead.sleepRegularity(day: sriDay, windowDays: 3, reader: sriReader)
    try expectEqual(observedSRI.matchedPairs, 240, "S09: worn wake pairs count; still is not wake")
    try expectEqual(observedSRI.sri, 100, "S09: identical worn outside-session wake pairs agree")

    // S08: Hand-edit efficiency lock in MetricsCache.upsertSleepSessions + reclipPreservingUnscored
    let editStart = 1_700_100_000
    let editOrigStages = "[{\"end\":\(editStart + 30),\"stage\":\"wake\",\"start\":\(editStart)},{\"end\":\(editStart + 120),\"stage\":\"light\",\"start\":\(editStart + 30)}]"
    let reclippedUnscored = SleepWindowReclip.reclipPreservingUnscored(stagesJSON: editOrigStages, sessionStart: editStart, oldEnd: editStart + 120, newStart: editStart + 30, newEnd: editStart + 150)
    try expect(reclippedUnscored?.contains("\"unscored\"") == true, "S08: reclipPreservingUnscored marks extended tail unscored")
    _ = try await store.upsertSleepSessions([
        CachedSleepSession(startTs: editStart, endTs: editStart + 150, efficiency: 0.91, restingHr: 52, avgHrv: 70,
                           stagesJSON: reclippedUnscored, userEdited: true, startTsAdjusted: editStart + 30)
    ], deviceId: "w53-demo-noop")
    _ = try await store.upsertSleepSessions([
        CachedSleepSession(startTs: editStart, endTs: editStart + 180, efficiency: 0.50, restingHr: 52, avgHrv: 70,
                           stagesJSON: editOrigStages, userEdited: false, startTsAdjusted: nil)
    ], deviceId: "w53-demo-noop")
    let afterLock = try await store.sleepSessions(deviceId: "w53-demo-noop", from: editStart - 10, to: editStart + 300, limit: 10).first
    try expectClose(afterLock?.efficiency ?? -1, 0.91, tol: 1e-9, "S08: upsertSleepSessions preserves efficiency on userEdited row")

    // S07: sleep.restage method "nap2" returns binary asleep/wake stages
    let napRestageJson = await CoreCall.run("sleep.restage", "{\"deviceId\":\"w53-demo\",\"start\":\(editStart + 40_000),\"end\":\(editStart + 41_800),\"method\":\"nap2\"}")
    try expect(napRestageJson.contains("asleep"), "S07: sleep.restage nap2 emits binary asleep")
    try expect(!napRestageJson.contains("light") && !napRestageJson.contains("deep") && !napRestageJson.contains("rem"),
               "S07: nap2 never emits 4-class stages")
    let napDebtCredit = SleepDebt.creditedSleepMin(mainSleepMin: 420.0, napSleepMin: 38.0)
    try expectClose(napDebtCredit ?? -1, 458.0, tol: 1e-9, "S07: accepted nap credits SleepDebt")

    // Binding mismatch -> .stale (Invariant I4)
    let staleTargetDay = demoDays.last!
    try await store.upsertMetricSeries([MetricPoint(day: staleTargetDay, key: "slp_sig_lo", value: 12345)], deviceId: "w53-demo-noop")
    let staleRead = await CoreRead.sleepProvenance(staleTargetDay, reader: demoReader)
    try expectEqual(staleRead.state, .stale, "I4: signature mismatch reads as .stale")
}

// MARK: - 16. W5.3 Sleep Bench Swift Emitter (Synthetic Corpus -> epochs.jsonl)

private func testW53SleepBenchEmitEpochs() async throws {
    let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    let corpusURL = repoRoot.appendingPathComponent("tools/calibration/sleep_corpus.json")
    let corpusData = try Data(contentsOf: corpusURL)
    let corpus = try JSONSerialization.jsonObject(with: corpusData) as! [String: Any]
    let baseSeed = UInt64((corpus["seed"] as! NSNumber).intValue)
    let nights = corpus["nights"] as! [[String: Any]]

    struct LCG {
        var s: UInt64
        mutating func nextDouble() -> Double {
            s = s &* 6364136223846793005 &+ 1442695040888963407
            return Double((s >> 11) & 0x1F_FFFF_FFFF_FFFF) / Double(1 << 53)
        }
        mutating func nextSigned() -> Double { nextDouble() * 2.0 - 1.0 }
    }

    var lines: [String] = []
    for (nIdx, night) in nights.enumerated() {
        let nightId = night["id"] as! String
        let startTs = (night["start_ts"] as! NSNumber).intValue
        let baseHr = (night["base_hr"] as! NSNumber).doubleValue
        let segs = night["segments"] as! [[String: Any]]

        var truth: [Int] = []
        for seg in segs {
            let st = (seg["stage"] as! NSNumber).intValue
            let cnt = (seg["epochs"] as! NSNumber).intValue
            truth.append(contentsOf: repeatElement(st, count: cnt))
        }
        let nEpochs = truth.count
        let nightDur = nEpochs * 30
        let endTs = startTs + nightDur

        var rng = LCG(s: baseSeed &* 1009 &+ UInt64(nIdx + 1))
        var hr: [HRSample] = []
        var grav: [GravitySample] = []
        var rr: [RRInterval] = []
        hr.reserveCapacity(nightDur + 10_800)
        grav.reserveCapacity(nightDur + 10_800)
        rr.reserveCapacity(nightDur + 10_800)

        // 2h pre-sleep active period so full end-to-end detector locates onset cleanly without reference boundaries.
        for s in (startTs - 7200)..<startTs {
            let bpm = Int((baseHr + 20.0 + 4.0 * rng.nextSigned()).rounded())
            hr.append(HRSample(ts: s, bpm: bpm))
            let a = Double(s % 20) * 0.35
            grav.append(GravitySample(ts: s, x: 0.35 * sin(a) + 0.08 * rng.nextSigned(),
                                      y: 0.35 * cos(a) + 0.08 * rng.nextSigned(), z: 0.85))
            rr.append(RRInterval(ts: s, rrMs: max(400, min(1400, Int((60000.0 / Double(max(40, bpm))).rounded())))))
        }

        // Night 1 Hz synthetic streams per truth epoch (0=wake, 1=light, 2=deep, 3=rem).
        for epIdx in 0..<nEpochs {
            let st = truth[epIdx]
            let epStart = startTs + epIdx * 30
            for off in 0..<30 {
                let s = epStart + off
                let t = Double(s - startTs)
                let bpmD: Double
                let gx: Double, gy: Double, gz: Double
                let rrMsD: Double
                switch st {
                case 0: // wake: elevated HR + bursty motion
                    bpmD = baseHr + 15.0 + 5.0 * sin(t / 11.0) + 3.5 * rng.nextSigned()
                    let burst = (off % 5 == 0) ? 0.28 : 0.04
                    gx = burst * rng.nextSigned()
                    gy = burst * rng.nextSigned()
                    gz = 1.0 - 0.1 * abs(gx)
                    rrMsD = 60000.0 / max(45.0, bpmD) + 25.0 * rng.nextSigned()
                case 2: // deep: lowest flattest HR + motionless + strong 0.25 Hz sinusoidal RSA
                    bpmD = baseHr - 5.0 + 0.15 * rng.nextSigned()
                    gx = 0.0002 * rng.nextSigned()
                    gy = 0.0002 * rng.nextSigned()
                    gz = 1.0
                    rrMsD = (60000.0 / max(40.0, bpmD)) + 55.0 * sin(2.0 * Double.pi * 0.25 * t)
                case 3: // rem: elevated variable HR + still + irregular R-R
                    bpmD = baseHr + 5.5 + 4.5 * sin(t / 17.0) + 3.2 * rng.nextSigned()
                    gx = 0.0005 * rng.nextSigned()
                    gy = 0.0005 * rng.nextSigned()
                    gz = 1.0
                    rrMsD = (60000.0 / max(42.0, bpmD)) + 65.0 * rng.nextSigned()
                default: // light: moderate HR + gentle slow wave + mild noise
                    bpmD = baseHr + 1.5 + 1.8 * sin(t / 29.0) + 1.2 * rng.nextSigned()
                    gx = 0.0012 * rng.nextSigned()
                    gy = 0.0012 * rng.nextSigned()
                    gz = 1.0
                    rrMsD = (60000.0 / max(42.0, bpmD)) + 20.0 * sin(2.0 * Double.pi * 0.22 * t) + 18.0 * rng.nextSigned()
                }
                let bpm = max(35, min(180, Int(bpmD.rounded())))
                hr.append(HRSample(ts: s, bpm: bpm))
                grav.append(GravitySample(ts: s, x: gx, y: gy, z: gz))
                rr.append(RRInterval(ts: s, rrMs: max(350, min(1800, Int(rrMsD.rounded())))))
            }
        }

        // 1h post-wake active period
        for s in endTs..<(endTs + 3600) {
            let bpm = Int((baseHr + 20.0 + 4.0 * rng.nextSigned()).rounded())
            hr.append(HRSample(ts: s, bpm: bpm))
            let a = Double(s % 20) * 0.35
            grav.append(GravitySample(ts: s, x: 0.35 * sin(a) + 0.08 * rng.nextSigned(),
                                      y: 0.35 * cos(a) + 0.08 * rng.nextSigned(), z: 0.85))
            rr.append(RRInterval(ts: s, rrMs: max(400, min(1400, Int((60000.0 / Double(max(40, bpm))).rounded())))))
        }

        func project(_ sessions: [SleepSession]) -> [Int] {
            var pred = [Int](repeating: 0, count: nEpochs) // outside detected window on worn stream = operational wake
            for sess in sessions {
                for seg in sess.stages {
                    let code: Int
                    switch seg.stage.lowercased() {
                    case "wake", "awake": code = 0
                    case "light": code = 1
                    case "deep": code = 2
                    case "rem": code = 3
                    default: code = 4
                    }
                    for i in 0..<nEpochs {
                        let e0 = startTs + i * 30
                        let eMid = e0 + 15
                        if eMid >= seg.start && eMid < seg.end {
                            pred[i] = code
                        }
                    }
                }
            }
            return pred
        }

        let runs: [(String, [SleepSession])] = [
            ("v3", SleepStager.detectSleep(hr: hr, rr: rr, gravity: grav, tzOffsetSeconds: 0, method: .v3)),
            ("v1", SleepStager.detectSleep(hr: hr, rr: rr, gravity: grav, tzOffsetSeconds: 0, method: .v1)),
            (SleepStager.Challenger.hdczaWindow.rawValue,
             SleepStager.shadow(.hdczaWindow, hr: hr, rr: rr, gravity: grav, tzOffsetSeconds: 0)),
        ]
        for (methodName, sessions) in runs {
            let pred = project(sessions)
            let obj: [String: Any] = [
                "night": nightId,
                "method": methodName,
                "epochS": 30,
                "truth": truth,
                "pred": pred,
                "kind": [Int](repeating: 0, count: nEpochs),
            ]
            let data = try JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys])
            lines.append(String(data: data, encoding: .utf8)!)
        }
    }

    let outDir = repoRoot.appendingPathComponent("noop-android/android/app/build/swift-core-host/sleep-bench")
    try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
    let outFile = outDir.appendingPathComponent("epochs.jsonl")
    try (lines.joined(separator: "\n") + "\n").write(to: outFile, atomically: true, encoding: .utf8)
    try expectEqual(lines.count, nights.count * 3, "sleepBench emitted 3 methods × \(nights.count) nights")
}

// MARK: - Main Runner

private func testS4WorkoutEvidence() async throws {
    let root: [String: Any] = ["workoutId": "fixture", "start": 0, "end": 1200]
    func evaluate(_ request: [String: Any]) async throws -> [String: Any] {
        let bytes = try JSONSerialization.data(withJSONObject: request)
        return try parseJSONDict(await CoreCall.run("workout.decoupling", String(decoding: bytes, as: UTF8.self)))
    }
    func stream(_ value: Int) -> [String: Any] {
        ["workoutId": "fixture", "samples": (0..<1200).map { ["timestampSec": $0, "value": value, "qualityAccepted": true] as [String: Any] }]
    }
    var args = root
    args["heartRate"] = stream(120)
    let missing = try await evaluate(args)
    try expectEqual(missing["unavailable"] as? String, "missingWorkload", "HR alone cannot produce workload")
    args["powerWatts"] = stream(200)
    let measured = try await evaluate(args)
    try expectEqual(measured["decouplingPct"] as? Double, 0, "Constant paired HR and workload")
    var other = stream(200)
    other["workoutId"] = "other"
    args["powerWatts"] = other
    let wrong = try await evaluate(args)
    try expectEqual(wrong["error"] as? String, "invalidArguments", "Workload belongs to another workout")
}

private func testMGSpreadFrameAdmission() async throws {
    let epoch = 1_760_000_000
    func frame(_ t: Int, count: Int, words: [Int], flags: Int = 128, contact: Int = 128) -> ParsedFrame {
        var body = [UInt8](repeating: 0, count: 109)
        func put(_ value: Int, at offset: Int, width: Int) {
            for i in 0..<width { body[offset-11+i] = UInt8(truncatingIfNeeded: value >> (8*i)) }
        }
        put(t, at: 11, width: 4)
        put(epoch+t, at: 15, width: 4)
        put(55, at: 22, width: 1)
        put(count, at: 23, width: 1)
        for (i, value) in words.enumerated() { put(value, at: 24+2*i, width: 2) }
        put(flags, at: 36, width: 1)
        put(0x3f800000, at: 53, width: 4)
        put(contact, at: 106, width: 1)
        put(contact, at: 107, width: 1)
        let bytes = puffinCommandFrame(cmd: 0, seq: 18, payload: body, type: 47)
        let parsed = parseFrame(bytes, family: .whoop5)
        precondition(parsed.ok)
        return parsed
    }
    func readChunks(_ batches: [[ParsedFrame]]) async throws -> ([RRInterval], [V18AuxSample]) {
        let store = try await WhoopStore.inMemory()
        for frames in batches {
            let streams = extractHistoricalStreams(frames, deviceClockRef: epoch, wallClockRef: epoch, family: .whoop5)
            _ = try await store.insert(streams, deviceId: "synthetic", clock: .strapClockRaw)
        }
        let rr = try await store.rrIntervals(deviceId: "synthetic", from: epoch, to: epoch + 200, limit: 200)
        let aux = try await store.v18AuxSamples(deviceId: "synthetic", from: epoch, to: epoch + 200)
        return (rr, aux)
    }
    func read(_ frames: [ParsedFrame]) async throws -> ([RRInterval], [V18AuxSample]) {
        try await readChunks([frames])
    }
    let neighbor = frame(128, count: 1, words: [840])
    for (count, flags, contact) in [(5,128,128), (2,0,128), (2,128,0)] {
        let bad = frame(130, count: count, words: [900,1000], flags: flags, contact: contact)
        for at129 in [[], [frame(129, count: 0, words: [])], [frame(129, count: 1, words: [850])]] {
            let (beats, aux) = try await read([neighbor] + at129 + [bad])
            let evidence = SleepEvidence(aux)
            try expectEqual(beats.suffix(2).map(\.ts), [epoch + 129, epoch + 130], "Decoder spread")
            let expected = aux.contains { $0.ts == epoch + 129 && $0.rrCount == 1 } ? [840,850,900] : [840]
            try expectEqual(evidence.admitRR(beats).map(\.rrMs), expected, "Bad frame spills into prior second")
            let session = SleepSession(start: epoch, end: epoch + 300, efficiency: 1,
                                       stages: [], restingHR: nil, avgHRV: nil)
            let gated = NightlyVitals.evaluate(sessions: [session], rr: beats, hr: [], rule: .ltV1Strict, evidence: evidence)
            try expectEqual(gated.audit.nHardwareGated, beats.count - expected.count, "Forced source gates remain in the W5.2 audit")
            if count == 5 {
                let hr = [HRSample(ts: epoch + 130, bpm: 55)]
                try expectEqual(evidence.admitHR(hr), hr, "RR count preserves HR")
            }
            let cells = evidence.cells(start: epoch + 120, end: epoch + 150, hr: [],
                gravity: [GravitySample(ts: epoch + 130, x: 0, y: 0, z: 1)], rr: [], wristOff: [])
            try expectEqual(cells.masked, [false], "Bad frame preserves gravity")
        }
        let a = try await read([frame(129, count: 1, words: [0]), bad])
        let b = try await read([frame(129, count: 1, words: [900]),
                                frame(130, count: count, words: [1000], flags: flags, contact: contact)])
        try expectEqual(a.0, b.0, "Different histories archive identical RR values, ordinals and transport")
        try expectEqual(a.1, b.1, "Different histories archive identical aux")
        try expectEqual(SleepEvidence(a.1).admitRR(a.0).map(\.rrMs), [900], "Preserve ambiguous neighbor")
    }
    let (independent, independentAux) = try await read([frame(128, count: 1, words: [900], flags: 0),
        frame(129, count: 1, words: [850]), frame(130, count: 5, words: [1000])])
    try expectEqual(SleepEvidence(independentAux).admitRR(independent).map(\.rrMs), [850],
                    "An independently occupied bad second cannot force a good neighbor into the suffix")
    let neighborBatch = frame(129, count: 2, words: [850,1000])
    let singleton = frame(130, count: 5, words: [1900])
    let (overlap, overlapAux) = try await read([neighborBatch, singleton])
    try expectEqual(SleepEvidence(overlapAux).admitRR(overlap).map(\.rrMs), [850,1000],
                    "A valid neighbor can independently spread to the same earlier second")
    let four = frame(130, count: 5, words: [728,820,600,600])
    let (beats, aux) = try await read([frame(127, count: 1, words: [850]), four])
    try expectEqual(beats.map { $0.ts - epoch }, [127,128,129,129,130], "Cumulative suffix rounds once")
    try expectEqual(SleepEvidence(aux).admitRR(beats).map(\.rrMs), [850], "Four-word spread and valid neighbor")
    let (collision, collisionAux) = try await read([frame(128, count: 0, words: []),
                                                    frame(129, count: 1, words: [0]), four])
    let evidence = SleepEvidence(collisionAux)
    try expectEqual(collision.map { [$0.ts - epoch, $0.rrMs] }, [[128,728],[129,820],[129,600],[130,600]],
                    "Stored landing seconds and word order")
    let night = SleepSession(start: epoch, end: epoch + 300, efficiency: 1, stages: [], restingHR: nil, avgHRV: nil)
    let gated = NightlyVitals.evaluate(sessions: [night], rr: collision, hr: [], evidence: evidence)
    try expectEqual(evidence.admitRR(collision).map { [$0.ts - epoch, $0.rrMs] }, [[129,820],[129,600]],
                    "Each required suffix word at 129 can also come from a good insert")
    try expectEqual(gated.audit.nHardwareGated, 2, "Only the 128 anchor and 130 terminal are forced bad")

    let empty128 = frame(128, count: 0, words: [])
    let empty129 = frame(129, count: 1, words: [0])
    let first = try await read([empty128, empty129, frame(130, count: 5, words: [728,900,600]),
                                frame(131, count: 2, words: [820,1500])])
    let firstTwin = try await read([empty128, empty129, frame(130, count: 5, words: [728,900,820,600]),
                                    frame(131, count: 2, words: [0,1500])])
    let later = frame(131, count: 2, words: [1500,600])
    let second = try await read([empty128, empty129, frame(130, count: 5, words: [828,1000]), later])
    let secondTwin = try await read([empty128, frame(129, count: 1, words: [828]),
                                     frame(130, count: 5, words: [1000]), later])
    let forced = try await read([empty128, frame(129, count: 0, words: []),
                                 frame(130, count: 5, words: [828,1000]), later])
    try expectEqual(first.0.map { [$0.ts - epoch, $0.rrMs] }, [[128,728],[129,900],[129,820],[130,600],[131,1500]],
                    "Overlapping spills on second 129")
    try expectEqual(second.0.map { [$0.ts - epoch, $0.rrMs] }, [[129,828],[130,1000],[130,1500],[131,600]],
                    "Overlapping terminal and spill on second 130")
    for (archive, twin) in [(first, firstTwin), (second, secondTwin)] {
        try expectEqual(archive.0, twin.0, "Source histories have identical persisted RR")
        try expectEqual(archive.1, twin.1, "Source histories have identical persisted aux")
    }
    let honestSecondTwin = try await read([empty128, frame(129, count: 1, words: [828]),
        frame(131, count: 2, words: [1000,600]), frame(130, count: 5, words: [1500])])
    try expectEqual(second.0, honestSecondTwin.0, "Good 1000 archives all the same RR fields, including ordinals")
    try expectEqual(second.1, honestSecondTwin.1, "Good 1000 archives all the same aux")
    let chunked = try await readChunks([[frame(130, count: 2, words: [800,400], flags: 0)],
                                        [frame(131, count: 2, words: [300,600])]])
    let chunkTwin = try await readChunks([[frame(130, count: 2, words: [300,400], flags: 0)],
                                          [frame(131, count: 2, words: [800,600])]])
    try expectEqual(chunked.0, chunkTwin.0, "Good 300 and good 800 archive identical RR")
    try expectEqual(chunked.1, chunkTwin.1, "Good 300 and good 800 archive identical frame evidence")
    try expectEqual(chunked.0.map { [$0.ts - epoch, $0.rrMs, $0.ord ?? -1] },
                    [[130,300,0],[130,800,0],[130,400,1],[131,600,0]], "Chunk-local ordinals")
    let good131 = frame(131, count: 2, words: [1500,1000])
    let bad130 = frame(130, count: 1, words: [900], flags: 0)
    let ascending = try await read([bad130, good131]), descending = try await read([good131, bad130])
    let swapped = try await read([frame(131, count: 2, words: [900,1000]),
                                  frame(130, count: 1, words: [1500], flags: 0)])
    try expectEqual(ascending.0, swapped.0, "Reversing delivery can give either 900 or 1500 a good owner")
    try expectEqual(ascending.1, swapped.1, "Reversed delivery preserves aux")
    func result(_ archive: ([RRInterval], [V18AuxSample])) -> [Int] {
        let evidence = SleepEvidence(archive.1)
        let gated = NightlyVitals.evaluate(sessions: [night], rr: archive.0, hr: [], evidence: evidence).audit.nHardwareGated
        return [gated] + evidence.admitRR(archive.0).map(\.rrMs).sorted()
    }
    let before = frame(130, count: 2, words: [800,900], flags: 0)
    let after = frame(131, count: 2, words: [900,1000])
    let split = try await readChunks([[before],[after]])
    let splitReversed = try await readChunks([[after],[before]])
    try expectEqual(split.0, splitReversed.0, "Both chunk orders persist the same RR identities")
    try expectEqual(split.1, splitReversed.1, "Both chunk orders persist the same source evidence")
    try expectEqual(split.0.map { [$0.ts - epoch, $0.rrMs, $0.seq, $0.ord ?? -1] },
                    [[129,800,0,0],[130,900,0,0],[131,1000,0,0]], "Shared 900 is stored once")
    let repeated = frame(130, count: 3, words: [800,300,300], flags: 0)
    for goodWords in [[300,700], [300,300,700]] {
        let archive = try await readChunks([[repeated], [frame(131, count: goodWords.count, words: goodWords)]])
        let admitted = SleepEvidence(archive.1).admitRR(archive.0)
        try expectEqual(admitted.filter { $0.rrMs == 300 }.map(\.seq), Array(0..<(goodWords.count - 1)),
                        "Only equal-word sequence keys the good chunk can emit survive")
        try expectEqual(result(archive).first, 4 - goodWords.count, "Gate counts distinct persisted keys")
    }
    let healthyTail = (132...164).map { frame($0, count: 2, words: [1000,0]) }
    let extended = try await readChunks([[frame(130, count: 2, words: [800,400], flags: 0)],
                                         [frame(131, count: 2, words: [300,600])] + healthyTail])
    try expectEqual(result(extended), [1,300,600,800] + Array(repeating: 1000, count: healthyTail.count),
                    "An independent healthy tail preserves the original chunk ordinals and forced 400 gate")
    let competing = (0..<63).map { j in
        let t = 131 + j, landing = 128 + j / 21
        return frame(t, count: 2, words: [800 + j % 21, 1000 * (t - landing)])
    }
    let dense = try await read([frame(130, count: 3, words: [799,1801,1800], flags: 0)] + competing)
    try expectEqual(dense.0.count, 129, "Every declared slot is represented in the dense archive")
    let denseResult = result(dense)
    let forcedMs = [799,1801,1800]
    let denseGates = [denseResult[0]] + forcedMs.filter { !denseResult.dropFirst().contains($0) }
    let firstMerged = try await readChunks([[empty128, frame(130, count: 5, words: [728,900,600]),
                                             frame(131, count: 2, words: [820,1500])],
                                            [frame(129, count: 1, words: [900])]])
    let fourMerged = try await readChunks([[empty128, four], [frame(129, count: 1, words: [820])]])
    let fourMergedLater = try await readChunks([[empty128, four], [frame(129, count: 1, words: [600])]])
    try expectEqual(firstMerged.0, first.0, "Good 129 can duplicate the bad source's 900 ms word")
    try expectEqual(firstMerged.1, first.1, "A merged good 900 preserves the original aux")
    try expectEqual(fourMerged.0, collision, "Good 129 can duplicate the bad source's 820 ms word")
    try expectEqual(fourMerged.1, collisionAux, "A merged good 820 preserves the original aux")
    try expectEqual(fourMergedLater.0, collision, "Conflict keeps the first stored ordinal even when a later insert uses zero")
    try expectEqual(fourMergedLater.1, collisionAux, "A merged good 600 preserves the original aux")
    try expectEqual([result(split), result(splitReversed), denseGates],
                    [[1,900,1000],[1,900,1000],[3,799,1801,1800]],
                    "Merged row in either chunk order and compulsory suffix beyond the candidate limit")
    try expectEqual(denseResult.dropFirst().sorted(), dense.0.map(\.rrMs).filter { !forcedMs.contains($0) }.sorted(),
                    "Each of the 63 good frames retains both of its observations")
    var observed = [result(chunked), result(ascending), result(descending)]
    var expected = [[1,300,600,800],[0,900,1000,1500],[0,900,1000,1500]]
    for size in [4,16,32,33,38,40] {
        let tail = (0..<(size - 4)).map { frame(132 + $0, count: 2, words: [1000,0]) }
        let archive = try await read([frame(130, count: 2, words: [800,1500], flags: 0),
                                      frame(131, count: 2, words: [900,600])] + tail)
        try expectEqual(archive.0.count, size, "Full healthy tail read back")
        observed.append(result(archive))
        expected.append([2,600,900] + Array(repeating: 1000, count: size - 4))
    }
    let mismatches = observed.indices.filter { observed[$0] != expected[$0] }
    try expect(mismatches.isEmpty, "Source/gate mismatch at chunk, ascending, descending, 4/16/32/33/38/40: "
        + "\(mismatches.map { [$0] + Array(observed[$0].prefix(4)) })")
    // Forty frames compete for the same landing, including a second bad source. Even
    // when the ambiguous frontier reaches its budget, the 128 anchor still forces 1500.
    let crowded = (132...171).map { t in
        frame(t, count: 2, words: [700 + t - 132, (t - 130) * 1000], flags: t == 132 ? 0 : 128)
    }
    let wide = try await read([frame(130, count: 2, words: [800,1500], flags: 0),
                               frame(131, count: 2, words: [900,600])] + crowded)
    let retained = result(wide)
    try expectEqual(retained, [3] + wide.0.map(\.rrMs).filter { ![800,1500,2000].contains($0) }.sorted(),
                    "Forced suffix survives a crowded frontier")

    var admitted: [[Int]] = [], gatedCounts: [Int] = []
    for (rr, aux) in [first, second, forced] {
        let evidence = SleepEvidence(aux)
        admitted.append(evidence.admitRR(rr).map(\.rrMs))
        gatedCounts.append(NightlyVitals.evaluate(sessions: [night], rr: rr, hr: [], evidence: evidence).audit.nHardwareGated)
    }
    try expectEqual(admitted + [gatedCounts], [[900,820,1500],[828,1000,1500,600],[1500,600],[2,0,2]],
                    "Full-history assignment in both consumers (including the count-zero 828 control)")


    for (flags, contact) in [(0,128), (128,0)] {
        let (rr, aux) = try await read([empty128, frame(129, count: 0, words: []),
            frame(130, count: 2, words: [828,1000], flags: flags, contact: contact), later])
        let evidence = SleepEvidence(aux)
        try expectEqual(evidence.admitRR(rr).map(\.rrMs), [1500,600], "Quality and contact follow the source")
        for off in [[], [(start: epoch + 130, end: epoch + 131)]] {
            let mask = NightlyVitals.HardwareQuality.mask(aux: aux, sleepState: [], wristOff: off,
                                                          start: night.start, end: night.end)
            let result = NightlyVitals.evaluate(sessions: [night], rr: rr, hr: [], mask: mask,
                                                rule: .ltV1Strict, evidence: evidence)
            try expectEqual(result.audit.nHardwareGated, off.isEmpty ? 2 : 3,
                            "Source eligibility preserves the independent explicit OFF gate")
        }
    }
}

/// Enumerate wire histories forward, group by identical archived values and ordinals, and
/// compare the union of their good owners to the read-time inverse for every distinct archive.
private func testMGFrameAssignmentAgainstForwardHistories() async throws {
    struct Word: Hashable { let ts, ms: Int }
    struct Key: Hashable { let word: Word; let seq: Int }
    struct Stored: Hashable { let key: Key; let ord: Int }
    let times = [128,129,130]
    let evidence = SleepEvidence([V18AuxSample(ts: 128, rrCount: 1), V18AuxSample(ts: 129, rrCount: 5),
                                 V18AuxSample(ts: 130, rrCount: 2)])
    func batches(upTo capacity: Int) -> [[Int]] {
        var result: [[Int]] = [[]]
        var layer: [[Int]] = [[]]
        for _ in 0..<capacity {
            layer = layer.flatMap { prefix in [600,1500].map { prefix + [$0] } }
            result += layer
        }
        return result
    }
    var archives: [[Stored]: Set<Stored>] = [:]
    let middleBatches = batches(upTo: 4), lastBatches = batches(upTo: 2)
    for a in batches(upTo: 1) {
        for b in middleBatches {
            for c in lastBatches {
                let batches = zip(times, [a,b,c]).map { t, values in
                    RrBatchTimestamps.spread(frameTs: t, rrMs: values).map { Word(ts: $0.ts, ms: $0.rrMs) }
                }
                for order in [[0,1,2],[0,2,1],[1,0,2],[1,2,0],[2,0,1],[2,1,0]] {
                    for cuts in 0..<4 {
                        var stored = [Key: Stored](), good = Set<Key>()
                        var ord = [Int: Int](), seq = [Word: Int]()
                        for (j, source) in order.enumerated() {
                            if j > 0 && cuts & (1 << (j - 1)) != 0 { ord.removeAll(); seq.removeAll() }
                            for word in batches[source] {
                                let key = Key(word: word, seq: seq[word, default: 0])
                                if stored[key] == nil { stored[key] = Stored(key: key, ord: ord[word.ts, default: 0]) }
                                if source != 1 { good.insert(key) }
                                seq[word, default: 0] += 1
                                ord[word.ts, default: 0] += 1
                            }
                        }
                        let archive = stored.values.sorted {
                            ($0.key.word.ts, $0.ord, $0.key.word.ms, $0.key.seq) < ($1.key.word.ts, $1.ord, $1.key.word.ms, $1.key.seq)
                        }
                        archives[archive, default: []].formUnion(good.map { stored[$0]! })
                    }
                }
            }
        }
    }
    for (archive, possibleGood) in archives {
        let rr = archive.map { row in
            RRInterval(ts: row.key.word.ts, rrMs: row.key.word.ms, srcChannel: .whoop5Historical,
                       transport: .whoopHistorical, ord: row.ord, seq: row.key.seq)
        }
        try expectEqual(evidence.admitRR(rr), zip(archive, rr).compactMap { possibleGood.contains($0) ? $1 : nil },
                        "All forward histories and chunk partitions for \(archive)")
    }

    // Some W5.2 archives carry per-second flags without any declared frame counts.
    let qualityOnly = [V18AuxSample(ts: 129, hrQualityFlags: 0), V18AuxSample(ts: 130, hrQualityFlags: 128)]
    let singles = [129,130].map { RRInterval(ts: $0, rrMs: 1000, srcChannel: .whoop5Historical) }
    try expectEqual(SleepEvidence(qualityOnly).admitRR(singles), [singles[1]],
                    "A missing count cannot establish a good spill across a known quality gate")

    // A chain of overlapping count-two frames exceeds the bounded search. Each interior
    // singleton could be good; the last bad frame's terminal has no possible good source.
    let long = (0..<40).map { RRInterval(ts: $0, rrMs: 1000, srcChannel: .whoop5Historical) }
    let aux = long.map { V18AuxSample(ts: $0.ts, rrCount: 2, hrQualityFlags: $0.ts % 2 == 0 ? 128 : 0) }
    try expectEqual(SleepEvidence(aux).admitRR(long), Array(long.dropLast()), "Bounded component fallback")
}

private func testMGUnmatchedOffRecovery() async throws {
    let hr = (100...400).map { HRSample(ts: $0, bpm: 55) }
    let evidence = SleepEvidence(hr.map { V18AuxSample(ts: $0.ts, opticalBaselineA: 0, opticalBaselineB: 0) })
    let off = WhoopEvent(ts: 90, kind: "WRIST_OFF(10)", payload: [:])
    let spans = evidence.offWristIntervals(events: [off], windowEnd: 500, hr: hr)
    try expectEqual(spans.map { [$0.start, $0.end] }, [[90,500]], "Recovery requires admitted HR")
}

private func testMGConfirmedOverlapHeal() async throws {
    HostTimeZone.configure(tzId: "Australia/Perth", tzOffsetSec: 8 * 3600, transitions: nil)
    defer { HostTimeZone.reset() }
    let store = try await WhoopStore.inMemory()
    let owner = "synthetic-perth", computed = owner + "-noop"
    let start = HostTimeZone.startOfDayEpoch(for: Date()) - 86400 - 3600
    let day = HostTimeZone.dayKey(forEpoch: start + 7199)
    let hr = (0..<7200).map { HRSample(ts: start + $0, bpm: 55) }
    let gravity = hr.map { GravitySample(ts: $0.ts, x: 0, y: 0, z: 1) }
    let aux = hr.map { V18AuxSample(ts: $0.ts, hrQualityFlags: 128, opticalBaselineA: 128, opticalBaselineB: 80) }
    _ = try await store.insert(Streams(hr: hr, gravity: gravity, v18Aux: aux), deviceId: owner, clock: .strapClockRaw)
    let profile = CoreAnalysis.Profile(age: 30, sex: "male", weightKg: 75, heightCm: 178, hrMaxOverride: 0)
    _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, days: 3)
    guard let night = try await store.sleepSessions(deviceId: computed, from: start - 3600, to: start + 7200, limit: 4).first,
          let namespace = SleepOverrideDevice(computed) else { throw CheckFailure(message: "Missing staged Perth night") }
    let confirmed = night.withStartTs(night.startTs - 60)
    let wake = SleepOverrideDevice.StoredWake(deviceToken: namespace.token, nightDate: day, startTs: confirmed.startTs,
        confirmedEndEpochMs: confirmed.endTs * 1000, confirmedAtEpochMs: confirmed.endTs * 1000)
    let key = namespace.prefix(.wakeConfirm) + day
    let json = String(decoding: try JSONEncoder().encode(wake), as: UTF8.self)
    try store.setThrowing(key, value: json)
    let sidecar = "sleep.epochs.v1:\(computed):\(confirmed.startTs)"
    try store.setThrowing(sidecar, value: "confirmed-sidecar")
    _ = try await store.upsertSleepSessions([confirmed], deviceId: computed)
    try await store.registryWriter.write { db in
        try db.execute(sql: "UPDATE dayScanFingerprint SET scoringVersion = 1 WHERE deviceId = ?", arguments: [computed])
    }
    _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, days: 3)
    let after = try await store.sleepSessions(deviceId: computed, from: start - 3600, to: start + 7200, limit: 4)
    try expect(after.contains { $0.startTs == confirmed.startTs }, "Overlap heal deleted the wake-confirmed twin")
    try expectEqual(try store.getThrowing(key), json, "Confirmation survived overlap heal")
    try expectEqual(try store.getThrowing(sidecar), "confirmed-sidecar", "Confirmed sidecar survived overlap heal")
}

private func testMGHeartRateOnlyRestage(nextDayMotion: Bool = false) async throws {
    HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
    defer { HostTimeZone.reset() }
    let start = Int(Date().timeIntervalSince1970) / 86400 * 86400 - 86400 + (nextDayMotion ? 21 * 3600 + 1800 : 3600)
    let owner = "synthetic-hr-only"
    let store = try await WhoopStore.inMemory()
    let hr = (0..<7200).map { HRSample(ts: start + $0, bpm: 55) }
    let aux = hr.map { V18AuxSample(ts: $0.ts, hrQualityFlags: 128, opticalBaselineA: 128, opticalBaselineB: 80) }
    let gravity = nextDayMotion ? [start + 9060, start + 9090].map { GravitySample(ts: $0, x: 0, y: 0, z: 1) } : []
    _ = try await store.insert(Streams(hr: hr, gravity: gravity, v18Aux: aux), deviceId: owner, clock: .strapClockRaw)
    let profile = CoreAnalysis.Profile(age: 30, sex: "male", weightKg: 75, heightCm: 178, hrMaxOverride: 0)
    _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, days: 2)
    let reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [owner])
    let comparison = await CoreRead.sleepAbCompare(day: HostTimeZone.dayKey(forEpoch: start),
                                                   methods: ["v1", "v3"], reader: reader)
    try expectEqual(comparison.reference?.tstMin, 7199.0 / 60, "Ordinary HR-only night")
    try expectEqual(comparison.arms.count, 2, "Both active methods restaged")
    for arm in comparison.arms {
        try expectEqual(arm.tstMin, comparison.reference?.tstMin, "HR-only sleep for \(arm.method)")
        try expectEqual(arm.unscoredMin, 0, "HR-only coverage for \(arm.method)")
    }
}

private func testMGContactPolicy() async throws {
    HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
    defer { HostTimeZone.reset() }
    let start = Int(Date().timeIntervalSince1970) / 86400 * 86400 - 86400 + 3600 + 7
    let duration = 434 * 30
    let owner = "synthetic-mg"
    let profile = CoreAnalysis.Profile(age: 30, sex: "male", weightKg: 75, heightCm: 178, hrMaxOverride: 0)
    let hr = (0..<duration).map { HRSample(ts: start + $0, bpm: 55) }
    let gravity = hr.map { GravitySample(ts: $0.ts, x: 0, y: 0, z: 1) }
    let aux = hr.map { V18AuxSample(ts: $0.ts, hrQualityFlags: 128, opticalBaselineA: 128, opticalBaselineB: 80) }
    var reference: CachedSleepSession?
    var referenceSidecar: SleepEpochSidecar?
    var referenceArms: [SleepAbComparison.Arm]?
    for pattern in ["clean", "mg-50.38.1.0", "zero", "other", "nil", "expired", "quality", "off-cell", "desk"] {
        let store = try await WhoopStore.inMemory()
        let states = (0..<duration).map { i -> SleepStateSample in
            let state = i < 30 ? 1 : i >= duration - 30 ? 3 : 2
            let code: Int?
            switch pattern {
            case "mg-50.38.1.0": code = (300..<330).contains(i) || i % 17 == 0 ? 1 : 0
            case "zero": code = 0
            case "other": code = 12 | (i % 4)
            case "nil": code = nil
            default: code = 1
            }
            return SleepStateSample(ts: start + i, state: state, rawByte: code.map { (state << 4) | $0 })
        }
        if pattern == "mg-50.38.1.0" {
            let survivors = (0..<434).filter { i in states[i*30..<i*30+30].allSatisfy { ($0.rawByte! & 3) == 1 } }
            try expectEqual(survivors, [10], "Old raw-code cell veto")
        }
        let samples: [V18AuxSample]
        switch pattern {
        case "expired": samples = []
        case "desk": samples = hr.map { V18AuxSample(ts: $0.ts, opticalBaselineA: 0, opticalBaselineB: 0) }
        case "quality", "off-cell":
            // Place the proven-off cell on the same session-relative grid as the clean night.
            let cell = reference!.startTs + 900
            samples = aux.enumerated().map { i, row in
                let off = pattern == "off-cell" && (cell..<cell + 30).contains(row.ts)
                return V18AuxSample(ts: row.ts, hrQualityFlags: i < 300 && i % 25 == 0 ? 0 : 128,
                                    opticalBaselineA: off ? 0 : 128, opticalBaselineB: off ? 0 : 80)
            }
        default: samples = aux
        }
        _ = try await store.insert(Streams(hr: hr, gravity: gravity, sleepState: states, v18Aux: samples), deviceId: owner, clock: .strapClockRaw)
        let staleKey = "sleep.epochs.v1:\(owner)-noop:\(start)"
        if pattern == "desk" {
            let old = CachedSleepSession(startTs: start, endTs: start + duration, efficiency: nil,
                                         restingHr: 55, avgHrv: nil, stagesJSON: nil)
            _ = try await store.upsertSleepSessions([old], deviceId: owner + "-noop")
            try store.setThrowing(staleKey, value: "old-sidecar")
            try store.setThrowing("sleep.epochs.index.v1", value: "[\"\(staleKey)\"]")
        }
        _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, days: 2)
        let nights = try await store.sleepSessions(deviceId: owner + "-noop", from: start - 60, to: start + duration + 60, limit: 4)
        if pattern == "desk" {
            try expect(nights.isEmpty, "Paired-zero throughout rejects phantom HR")
            try expectEqual(try store.getThrowing(staleKey), nil, "Retire rejected night sidecar")
            try expectEqual(try store.getThrowing("sleep.epochs.index.v1"), "[]", "Retire rejected night from index")
            continue
        }
        try expectEqual(nights.count, 1, "MG night count " + pattern)
        let night = nights[0]
        let day = HostTimeZone.dayKey(forEpoch: night.endTs)
        let metrics = try await store.dailyMetrics(deviceId: owner + "-noop", from: day, to: day)
        try expect((metrics.first?.totalSleepMin ?? 0) > 180, "MG stages sustained sleep " + pattern)
        let key = "sleep.epochs.v1:\(owner)-noop:\(night.startTs)"
        guard let text = try store.getThrowing(key), let stages = night.stagesJSON,
              let sidecar = SleepEpochSidecar.decode(text, expectingStagesJSON: stages) else {
            throw CheckFailure(message: "Missing signed sidecar " + pattern)
        }
        let reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [owner])
        let comparison = await CoreRead.sleepAbCompare(day: day, methods: ["v3", "adaptive-zangle-v1"], reader: reader)
        try expectEqual(comparison.arms.count, 2, "Active and challenger restaged")
        try expectEqual(comparison.arms.first?.tstMin, comparison.reference?.tstMin, "A/B agrees with stored night")
        if pattern == "off-cell" || pattern == "quality" {
            let offCount = pattern == "off-cell" ? 1 : 0
            let expanded = sidecar.expand()
            try expectEqual(expanded.kinds.filter(\.isExcluded).count, offCount, "Store exclusion union " + pattern)
            try expectEqual(expanded.kinds.filter { $0 == .excludedOnWrist }.count, offCount, "Optical cell attribution")
            try expectEqual(comparison.arms.first?.unscoredMin, comparison.reference?.unscoredMin, "A/B mask duration")
            try expectEqual(night.startTs, reference?.startTs, "Mixed quality preserves onset")
            try expectEqual(night.endTs, reference?.endTs, "Mixed quality preserves end")
            continue
        }
        if let control = reference {
            try expectEqual(night.startTs, control.startTs, pattern + " start")
            try expectEqual(night.endTs, control.endTs, pattern + " end")
            try expectEqual(night.stagesJSON, control.stagesJSON, pattern + " stages")
            try expectEqual(sidecar, referenceSidecar, pattern + " epoch kinds and confidence")
            try expectEqual(comparison.arms, referenceArms, pattern + " restage arms")
        } else {
            reference = night
            referenceSidecar = sidecar
            referenceArms = comparison.arms
        }
    }
}

private func testS4GravityAndWriteWitness() async throws {
    HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
    defer { HostTimeZone.reset() }
    let base = Int(Date().timeIntervalSince1970) / 86400 * 86400 - 2 * 86400
    let profile = CoreAnalysis.Profile(age: 30, sex: "male", weightKg: 75, heightCm: 178, hrMaxOverride: 0)
    func analyze(masked: Bool, offWrist: Bool, emptyHR: Bool, clearFlag: Bool = true, failWrite: Bool = false) async throws -> [Int] {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
        let owner = "fixture"
        try expectEqual(ShadowSession.start(path: dir.appendingPathComponent("test.sqlite").path, deviceId: owner), 0, "open store")
        guard let store = ShadowSession.storeAndPath?.store else { throw CheckFailure(message: "missing store") }
        // The wake-day window contains an awake afternoon and a low, steady overnight run.
        let lo = base - 16 * 3600
        let hr = emptyHR ? [] : stride(from: 0, to: 86400, by: 5).map { i in
            HRSample(ts: lo + i, bpm: i < 16 * 3600 ? 74 + Int(sin(Double(i)/500)*11) : 59)
        }
        let stamps = [base + 1, base + 2]
        let gravity = masked ? stamps.map { GravitySample(ts: $0, x: 0, y: 0, z: 1) } : []
        var bad = masked ? stamps.map { V18AuxSample(ts: $0, hrQualityFlags: clearFlag ? 0 : 128, opticalAmpA: 0, opticalAmpB: 0) } : []
        if offWrist { bad += hr.map { V18AuxSample(ts: $0.ts, opticalBaselineA: 0, opticalBaselineB: 0) } }
        let wear = stride(from: lo, to: lo + 86400, by: 30).map {
            SleepStateSample(ts: $0, state: 0, rawByte: offWrist ? 0 : 1)
        }
        _ = try await store.insert(Streams(hr: hr, gravity: gravity, sleepState: wear, v18Aux: bad), deviceId: owner, clock: .strapClockRaw)
        if failWrite {
            try await store.registryWriter.write { db in
                try db.execute(sql: "CREATE TRIGGER fail_score BEFORE INSERT ON dailyMetric BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            }
        }
        let request: ShadowSession.AnalysisReceipt?
        if failWrite {
            request = ShadowSession.queueAnalysis(owner: owner, profile: profile, settings: .standard)
            let drained = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
            try expect(drained, "Failed request reached its transaction")
        } else {
            request = nil
            _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, days: 4)
        }
        let witness = try parseJSONDict(await CoreCall.run("analysis.witness", "{}"))
        if failWrite {
            try expectEqual(witness["outcome"] as? String, "failed", "Failed score transaction")
            try await store.registryWriter.write { db in try db.execute(sql: "DROP TRIGGER fail_score") }
            let other = "fixture-other"
            ShadowSession.setDevices(activeDeviceId: other, registeredWhoopIds: [])
            _ = try await store.insert(Streams(hr: hr, sleepState: wear), deviceId: other, clock: .strapClockRaw)
            let committed = await Task.detached { ShadowSession.queueAnalysis(owner: other, profile: profile, settings: .standard)?.wait() == true }.value
            try expect(committed, "Second owner commits")
            let firstResult = await Task.detached { request?.wait() }.value
            try expectEqual(firstResult, false, "A failed receipt stays false after B commits")
            if let scope = SleepOverrideDevice(other) {
                try store.setThrowing(scope.prefix(.restMode) + "2025-01-02", value: "{")
                var replay = CoreAnalysis.Settings.standard
                replay.historyRescore = true
                let afterCorruption = ShadowSession.queueAnalysis(owner: other, profile: profile, settings: replay)
                let refused = await Task.detached { afterCorruption?.wait() }.value
                try expectEqual(refused, false, "Corrupt owner policy refuses daily analysis commit")
            }
            try expectEqual(witness["writeCommitted"] as? Bool, false, "Failed transaction cannot advance commit")
        } else if !emptyHR {
            try expectEqual(witness["writeCommitted"] as? Bool, true, "Successful score transaction")
        }
        let sessions = try await store.sleepSessions(deviceId: owner + "-noop", from: lo - 86400, to: base + 86400, limit: 30)
        return sessions.map { $0.endTs - $0.startTs }
    }
    let control = try await analyze(masked: false, offWrist: false, emptyHR: false)
    try expect(!control.isEmpty, "Worn HR produces an overnight session")
    let masked = try await analyze(masked: true, offWrist: false, emptyHR: false)
    let sparse = try await analyze(masked: true, offWrist: false, emptyHR: false, clearFlag: false)
    try expectEqual(masked, sparse, "Independent sparse motion takes the same path with either HR quality flag")
    let off = try await analyze(masked: false, offWrist: true, emptyHR: false)
    try expect(off.isEmpty, "Off-wrist HR cannot create a night")
    let empty = try await analyze(masked: true, offWrist: false, emptyHR: true)
    try expect(empty.isEmpty, "Missing HR cannot create a night")
    _ = try await analyze(masked: true, offWrist: false, emptyHR: false, failWrite: true)
}

/// WRITES P1: a manual workout fused with an overlapping strap workout keeps the session id it was first linked
/// under (the old sport). After the wearer edits the sport, the page asks for the new sport's id; it must still find
/// the session (and its heart rate), also on a cold reopen with nothing carried over.
private func testFusedSessionFoundAfterSportEdit() async throws {
    let store = try await WhoopStore.inMemory()
    let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: ["my-whoop"])
    let start = Int(Date().timeIntervalSince1970) - 3 * 3_600
    func row(_ sport: String, _ source: String, _ s: Int, _ e: Int) -> WorkoutRow {
        WorkoutRow(startTs: s, endTs: e, sport: sport, source: source, durationS: Double(e - s), energyKcal: nil,
                   avgHr: nil, maxHr: nil, strain: nil, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
    }
    _ = try await store.upsertWorkouts([row("Rowing", "my-whoop", start + 60, start + 2_880),
                                        row("Running", "manual", start, start + 2_700)], deviceId: "my-whoop")
    let zones = HRZones.zones(maxHR: 190)
    let before = await CoreTrainingSession.read(reader: reader, id: "session|manual|\(start)|running", zoneSet: zones, dismissed: [])
    try expect(before != nil, "P1: the fused Running session is found under its own id")
    let links = try await store.trainingSessionLinks()
    try expect(links.contains { $0.componentKey == "my-whoop|\(start + 60)|rowing" && $0.sessionId == "session|manual|\(start)|running" },
               "P1: fusion linked the strap Rowing under the manual Running id")

    // The edit sheet's save: delete the old row, write the new sport.
    _ = try await store.deleteWorkouts(deviceId: "my-whoop", sport: "Running", from: start, to: start)
    _ = try await store.upsertWorkouts([row("Cycling", "manual", start, start + 2_700)], deviceId: "my-whoop")
    let after = await CoreTrainingSession.read(reader: reader, id: "session|manual|\(start)|cycling", zoneSet: zones, dismissed: [])
    try expect(after != nil, "P1: after a sport edit the fused session is still found under the member's new key")
    try expectEqual(after?.bucketSeconds, before?.bucketSeconds, "P1: same session window, same trace grain")
    let none = await CoreTrainingSession.read(reader: reader, id: "session|manual|\(start)|swimming", zoneSet: zones, dismissed: [])
    try expect(none == nil, "P1: a key no member has still finds nothing")
}

/// WRITES P2: a totals-only night ([{"stage","min"}], WHOOP CSV / Health Connect / demo) edited +5 min with no raw
/// to restage keeps every staged minute; the 5 min are unscored. Twin of Kotlin SleepTotalsEditTest.
private func testTotalsOnlyNightEditKeepsStages() throws {
    let start = 1_764_890_000, end = start + 34_200
    let totals = #"[{"stage":"light","min":90},{"stage":"deep","min":60},{"stage":"light","min":80},{"stage":"rem","min":70},{"stage":"deep","min":40},{"stage":"light","min":120},{"stage":"rem","min":50},{"stage":"awake","min":60}]"#
    guard let before = SleepNight.minutes(totals) else { throw CheckFailure(message: "P2: fixture has no minutes") }
    let edited = SleepWindowReclip.reclipPreservingUnscored(stagesJSON: totals, sessionStart: start, oldEnd: end,
                                                            newStart: start, newEnd: end + 300)
    guard let after = SleepNight.minutes(edited), let rollup = SleepStageTotals.minutes(fromStagesJSON: edited) else {
        throw CheckFailure(message: "P2: edited night lost its stage minutes: \(edited ?? "nil")")
    }
    try expectClose(after.asleep, before.asleep, "P2: asleep minutes kept")
    try expectClose(after.deep, before.deep, "P2: deep kept")
    try expectClose(after.rem, before.rem, "P2: rem kept")
    try expectClose(after.awake, before.awake, "P2: awake kept")
    try expectClose(after.unscored, 5, "P2: the added 5 min are unscored")
    try expectClose(rollup.asleep, before.asleep, "P2: the day rollup reads the edited night")
    let back = SleepWindowReclip.reclipPreservingUnscored(stagesJSON: edited, sessionStart: start, oldEnd: end + 300,
                                                          newStart: start, newEnd: end)
    try expectClose(SleepNight.minutes(back)?.unscored ?? -1, 0, "P2: moving the wake back removes the unscored minutes")
    try expectClose(SleepNight.minutes(back)?.asleep ?? -1, before.asleep, "P2: and keeps the night")
}

/// WRITES P3: the kept original of an edited night (`sleep.editBase`) is written once, replaced on request, cleared,
/// and removed with the device's data; an edited day reads the computed Rest or none, never the imported one.
@MainActor
private func testSleepEditBaseAndEditedDayRest() async throws {
    let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("noop-p3-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmp) }
    try expectEqual(ShadowSession.start(path: tmp.appendingPathComponent("noop-core.sqlite").path, deviceId: "p3dev"), 0,
                    "P3: session starts")
    defer { ShadowSession.stop() }
    ShadowSession.setDevices(activeDeviceId: "p3dev", registeredWhoopIds: ["p3dev"])
    guard let (store, _) = ShadowSession.storeAndPath, let reader = ShadowSession.reader else {
        throw CheckFailure(message: "P3: store/reader unavailable")
    }
    func base(_ args: String) async -> String { await CoreCall.run("sleep.editBase", args) }
    let id = #""deviceId":"p3dev","startTs":1000"#
    let first = await base("{\(id)}")
    try expect(first.contains("\"value\":null") || !first.contains("\"value\":\""), "P3: nothing kept yet reads null: \(first)")
    _ = await base("{\(id),\"value\":\"A\"}")
    _ = await base("{\(id),\"value\":\"B\"}")
    let afterTwo = await base("{\(id)}")
    try expect(afterTwo.contains("\"A\""), "P3: the first original sticks")
    _ = await base("{\(id),\"value\":\"B\",\"overwrite\":true}")
    let afterOverwrite = await base("{\(id)}")
    try expect(afterOverwrite.contains("\"B\""), "P3: overwrite replaces it")
    _ = await base("{\(id),\"clear\":true}")
    let afterClear = await base("{\(id)}")
    try expect(!afterClear.contains("\"B\""), "P3: clear removes it")
    _ = await base("{\(id),\"value\":\"A\"}")
    _ = await base(#"{"deviceId":"p3dev-noop","startTs":2000,"value":"A"}"#)
    try await store.deleteAllData(deviceId: "p3dev")
    let afterDelete = await base("{\(id)}")
    let afterDeleteNoop = await base(#"{"deviceId":"p3dev-noop","startTs":2000}"#)
    try expect(!afterDelete.contains("\"A\""), "P3: deleting the device's data removes its kept originals")
    try expect(!afterDeleteNoop.contains("\"A\""), "P3: and its computed twin's")

    // Rest on an edited day: the computed score or none.
    let edited = 1_764_892_800 + 7 * 3600, plain = edited + 86_400, bare = plain + 86_400
    let editedDay = HostTimeZone.dayKey(forEpoch: edited), plainDay = HostTimeZone.dayKey(forEpoch: plain),
        bareDay = HostTimeZone.dayKey(forEpoch: bare)
    func night(_ end: Int, edited: Bool) -> CachedSleepSession {
        CachedSleepSession(startTs: end - 28_800, endTs: end, efficiency: 0.9, restingHr: nil, avgHrv: nil,
                           stagesJSON: #"[{"stage":"light","min":300},{"stage":"deep","min":100},{"stage":"awake","min":80}]"#,
                           userEdited: edited)
    }
    _ = try await store.upsertSleepSessions([night(edited, edited: true), night(plain, edited: false),
                                             night(bare, edited: true)], deviceId: "p3dev")
    _ = try await store.upsertMetricSeries([MetricPoint(day: editedDay, key: "sleep_performance", value: 92),
                                            MetricPoint(day: plainDay, key: "sleep_performance", value: 90),
                                            MetricPoint(day: bareDay, key: "sleep_performance", value: 91)], deviceId: "p3dev")
    _ = try await store.upsertMetricSeries([MetricPoint(day: editedDay, key: "sleep_performance", value: 80)],
                                           deviceId: "p3dev-noop")
    let rest = await CoreRead.series(.rest, from: editedDay, to: bareDay, reader: reader)
    func value(_ day: String) -> Double? { rest.first { $0.day == day }?.value }
    try expectEqual(value(editedDay), 80, "P3: an edited day reads the computed Rest, not the imported 92")
    try expectEqual(value(plainDay), 90, "P3: an unedited day still reads the imported Rest")
    try expect(value(bareDay) == nil, "P3: an edited day with no computed Rest has none")
}

private func testSleepOverrideIntegerRekey() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    let source = "fixture", destination = "fixture-next", day = HostTimeZone.dayKey(forEpoch: 3500)
    guard let owner = SleepOverrideDevice(source), let next = SleepOverrideDevice(destination) else {
        throw CheckFailure(message: "missing fixture scopes")
    }
    let wake = #"{"version":1,"deviceToken":"\#(owner.token)","nightDate":"\#(day)","startTs":1000,"confirmedEndEpochMs":3500000,"confirmedAtEpochMs":8000000}"#
    let split = #"{"version":1,"deviceToken":"\#(owner.token)","nightDate":"\#(day)","starts":[1000,5000],"createdAtEpochMs":8000000}"#
    let cases: [(SleepOverrideDevice.Kind, String, String)] = [
        (.wakeConfirm, "version", "1.0000000000000000000001"),
        (.wakeConfirm, "startTs", "1000.0"),
        (.wakeConfirm, "confirmedEndEpochMs", "3500000.0"),
        (.wakeConfirm, "confirmedAtEpochMs", "8000000.0"),
        (.splitMerge, "version", "1.0"),
        (.splitMerge, "starts", "[1000.0,5000]"),
        (.splitMerge, "starts", "[1000,5.0000000000000000000001e3]"),
        (.splitMerge, "createdAtEpochMs", "8000000.0"),
        (.splitMerge, "starts", "[1000,5000]")
    ]
    for (index, item) in cases.enumerated() {
        let (kind, field, token) = item
        try expectEqual(ShadowSession.start(path: dir.appendingPathComponent("\(index).sqlite").path, deviceId: source), 0, "open fixture")
        defer { ShadowSession.stop() }
        guard let reader = ShadowSession.reader else { throw CheckFailure(message: "missing reader") }
        let store = reader.store
        let rows = [(1000, 3500), (5000, 7000)].map { start, end in
            CachedSleepSession(startTs: start, endTs: end, efficiency: nil, restingHr: nil, avgHrv: nil,
                               stagesJSON: #"{"light":30}"#, deviceId: source)
        }
        _ = try await store.upsertSleepSessions(rows, deviceId: source)
        func mutate(_ raw: String) -> String {
            raw.replacingOccurrences(of: #""\#(field)":(?:\[[0-9,]+\]|[0-9]+)"#, with: #""\#(field)":\#(token)"#, options: .regularExpression)
        }
        let w = kind == .wakeConfirm ? mutate(wake) : wake
        let s = kind == .splitMerge ? mutate(split) : split
        let valid = index == cases.count - 1
        try expectEqual(w == wake && s == split, valid, "fixture mutation")
        try store.setThrowing(owner.prefix(.wakeConfirm) + day, value: w)
        try store.setThrowing(owner.prefix(.splitMerge) + day, value: s)
        func physicalRows() async throws -> [String] {
            try await store.registryWriter.read { db in
                let state = try String.fetchAll(db, sql: """
                    SELECT rowid || ':' || typeof(key) || ':' || hex(key) || ':' || typeof(value) || ':' || hex(value)
                    FROM coreHostState ORDER BY rowid
                    """)
                return state + (try String.fetchAll(db, sql: "SELECT rowid || ':' || deviceId || ':' || startTs FROM sleepSession ORDER BY rowid"))
            }
        }
        let before = try await physicalRows()
        let wakeRead = try SleepNightOverrides.readWakeConfirm(store: store, deviceId: source, nightDate: day)
        let splitRead = try SleepNightOverrides.readSplitMerge(store: store, deviceId: source, nightDate: day)
        let reply = try parseJSONDict(await CoreCall.run("device.reKey", #"{"from":"fixture","to":"fixture-next"}"#))
        if valid {
            try expectEqual(reply["ok"] as? Bool, true, "integer control rekeys")
            try expectEqual(try SleepNightOverrides.readWakeConfirm(store: store, deviceId: destination, nightDate: day)?.sessionId,
                            destination + ":1000", "destination wake")
            try expectEqual(try SleepNightOverrides.readSplitMerge(store: store, deviceId: destination, nightDate: day)?.sessionIds,
                            [destination + ":1000", destination + ":5000"], "destination split")
            try expectEqual(try store.getThrowing(owner.prefix(.wakeConfirm) + day), nil, "source wake moved")
            try expectEqual(try store.getThrowing(owner.prefix(.splitMerge) + day), nil, "source split moved")
        } else {
            let label = kind.rawValue + "." + field + " " + token
            try expectEqual(wakeRead != nil, kind != .wakeConfirm, label + " wake read")
            try expectEqual(splitRead != nil, kind != .splitMerge, label + " split read")
            try expectEqual(reply["error"] as? String, "reKeyFailed", label + " atomic refusal")
            try expectEqual(try await physicalRows(), before, label + " physical rollback")
            try expectEqual(try store.getThrowing(next.prefix(.wakeConfirm) + day), nil, label + " empty destination wake")
            try expectEqual(try store.getThrowing(next.prefix(.splitMerge) + day), nil, label + " empty destination split")
        }
    }
}

private func testRestModeRekeyValidation() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: dir) }
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let source = "fixture", destination = "fixture-next"
    guard let owner = SleepOverrideDevice(source), let next = SleepOverrideDevice(destination) else {
        throw CheckFailure(message: "missing fixture scopes")
    }
    let prefix = owner.prefix(.restMode), day = "2025-01-02"
    for (name, mutation) in [
        ("blob-key", "key = CAST(key AS BLOB)"),
        ("blob-value", "value = CAST(value AS BLOB)"),
        ("duplicate-member", #"value = '{"version":1,' || substr(value, 2)"#),
        ("fractional-version", #"value = replace(value, '"version":1', '"version":1.0000000000000000000001')"#),
        ("fractional-activation", #"value = '{"activatedAtEpochMs":253402300799999.01,' || substr(value, 2)"#),
        ("fractional-expiry", #"value = '{"activatedAtEpochMs":1000,"expiresAtEpochMs":253402300799999.01,"endDay":"2025-01-02",' || substr(value, 2)"#)
    ] {
        let path = dir.appendingPathComponent(name + ".sqlite").path
        try expectEqual(ShadowSession.start(path: path, deviceId: source), 0, "open fixture")
        defer { ShadowSession.stop() }
        guard let reader = ShadowSession.reader else { throw CheckFailure(message: "missing fixture reader") }
        func call(_ op: String, _ fields: [String: Any]) async throws -> [String: Any] {
            let data = try JSONSerialization.data(withJSONObject: fields)
            return try parseJSONDict(await CoreCall.run(op, String(decoding: data, as: UTF8.self)))
        }
        for start in ["2025-01-01", day] {
            var fields: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": start]
            if start != day { fields["endDay"] = start }
            try expectEqual(try await call("restMode.sync", fields)["ok"] as? Bool, true, "seed policy")
        }
        let session = CachedSleepSession(startTs: 1000, endTs: 4600, efficiency: nil, restingHr: nil, avgHrv: nil,
                                         stagesJSON: #"{"light":60}"#, deviceId: source)
        _ = try await reader.store.upsertSleepSessions([session], deviceId: source)
        let writer = reader.store.registryWriter
        try await writer.write { db in try db.execute(sql: "UPDATE coreHostState SET " + mutation + " WHERE key = ?", arguments: [prefix + day]) }
        func snapshot() async throws -> [String] {
            try await writer.read { db in
                let rows = try String.fetchAll(db, sql: """
                    SELECT rowid || ':' || typeof(key) || ':' || hex(key) || ':' || typeof(value) || ':' || hex(value)
                    FROM coreHostState ORDER BY rowid
                    """)
                let sessions = try String.fetchAll(db, sql: "SELECT deviceId FROM sleepSession ORDER BY rowid")
                return rows + sessions + (try String.fetchAll(db, sql: "SELECT key FROM hostInputOwnership WHERE key IN (?, ?) ORDER BY key",
                                                   arguments: [owner.restModeMarker, next.restModeMarker]))
            }
        }
        let before = try await snapshot()
        var refused = false
        do { _ = try await JournalRead.baselinePolicy(reader: reader, from: day, to: "2025-01-03") }
        catch JournalRead.PolicyError.corruptRestWindow { refused = true }
        let latest = try await call("restMode.latest", ["deviceToken": owner.token])
        let rekey = try await call("device.reKey", ["from": source, "to": destination])
        let unchanged = try await snapshot() == before
        let destinationWindows = try JournalRead.restWindows(store: reader.store, owner: next)
        try expect(destinationWindows.isEmpty, name + " leaves destination empty")
        try expect(refused, name + " refuses baseline policy")
        try expectEqual(latest["error"] as? String, "storeFailed", name + " refuses latest")
        try expectEqual(rekey["error"] as? String, "reKeyFailed", name + " refuses rekey")
        try expect(unchanged, name + " retains exact rows and ownership markers")
    }
}

private func testOwnerPolicyAndJournalReplay() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let id = "fixture"
    try expectEqual(ShadowSession.start(path: dir.appendingPathComponent("test.sqlite").path, deviceId: id), 0, "open store")
    guard let owner = SleepOverrideDevice(id), let reader = ShadowSession.reader else { throw CheckFailure(message: "Missing fixture owner") }
    func call(_ op: String, _ fields: [String: Any]) async throws -> [String: Any] {
        let data = try JSONSerialization.data(withJSONObject: fields)
        return try parseJSONDict(await CoreCall.run(op, String(decoding: data, as: UTF8.self)))
    }
    let closed: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": "2025-01-02", "endDay": "2025-01-02",
                                 "activatedAtEpochMs": 1000, "expiresAtEpochMs": 2000]
    let open: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": "2025-01-01", "activatedAtEpochMs": 3000]
    for fields in [closed, open] {
        try expectEqual(try await call("restMode.sync", fields)["ok"] as? Bool, true, "persist civil window")
    }
    let latest = try await call("restMode.latest", ["deviceToken": owner.token])
    try expectEqual(latest["startDay"] as? String, "2025-01-01", "later activation crosses civil boundary")
    // Replay a fast clock, including a bounded future record that was already closed.
    let nowMs = Int(Date().timeIntervalSince1970 * 1000) - 10
    let currentDay = StoreReader.localDayKey(Date()), futureDay = StoreReader.localDayKey(Date().addingTimeInterval(172800))
    var future: [String: Any] = ["version": 1, "deviceToken": owner.token, "startDay": futureDay,
                                 "activatedAtEpochMs": nowMs + 172800000]
    var current = future
    current["startDay"] = currentDay
    current["activatedAtEpochMs"] = nowMs
    for bounded in [false, true] {
        if bounded { future["endDay"] = futureDay; future["expiresAtEpochMs"] = nowMs + 172801000 }
        try expectEqual(try await call("restMode.sync", future)["ok"] as? Bool, true, "write future interval")
        try expectEqual(try await call("restMode.sync", current)["ok"] as? Bool, true, "activate after clock rollback")
        try expectEqual(try await call("restMode.latest", ["deviceToken": owner.token])["startDay"] as? String, currentDay, "current window wins")
        // A second future replay must neither replace the current selection nor survive Disable.
        _ = try await call("restMode.sync", future)
        try expectEqual(try await call("restMode.latest", ["deviceToken": owner.token])["startDay"] as? String, currentDay, "pending record cannot mask current")
        try expectEqual(try await call("restMode.close", ["deviceToken": owner.token])["ok"] as? Bool, true, "atomic disable")
        let policy = try JournalRead.exclusions(store: reader.store, deviceId: id, feverDays: [])
        try expect(!policy.isExcluded(day: futureDay), "disable releases future civil dates")
    }
    let storageKey = owner.prefix(.restMode) + currentDay
    try await reader.store.registryWriter.write { db in
        try db.execute(sql: "UPDATE coreHostState SET key = key || X'00' || 'suffix' WHERE key = ?", arguments: [storageKey])
    }
    do {
        _ = try JournalRead.restWindows(store: reader.store, owner: owner)
        throw CheckFailure(message: "Embedded-NUL key accepted")
    } catch JournalRead.PolicyError.corruptRestWindow { }
    try await reader.store.registryWriter.write { db in
        try db.execute(sql: "UPDATE coreHostState SET key = ? WHERE key = ? || X'00' || 'suffix'", arguments: [storageKey, storageKey])
    }
    let key = owner.prefix(.restMode) + "2025-01-01"
    try reader.store.setThrowing(key, value: "{")
    let result = try await call("momentum.feed", [:])
    try expectEqual(result["error"] as? String, "goalState", "unreadable policy refuses momentum")
    do {
        _ = try await JournalRead.baselinePolicy(reader: reader, from: "2025-01-02", to: "2025-01-03")
        throw CheckFailure(message: "Corrupt quarantine was released")
    } catch JournalRead.PolicyError.corruptRestWindow { }
    let day = "2025-01-03"
    _ = try await reader.store.upsertJournal([JournalEntry(day: day, question: " DURATION ", answeredYes: true,
                                                          notes: nil, numericValue: 3.5)], deviceId: id)
    let inserted = try await call("journal.insertIfAbsent", ["source": JournalRead.nativeSource, "day": day,
                                                             "question": "Duration", "answeredYes": false])
    try expectEqual(inserted["inserted"] as? Bool, false, "imported numeric alias wins")
    let entries = try await JournalRead.entriesThrowing(reader: reader, from: day, to: day, aliases: [:], aliasOrder: [:])
    try expectEqual(entries.map(\.numericValue), [3.5], "conditional write preserves the numeric answer")

    let catalog = #"[{"canonical":"Duration logged","kind":{"bool":{}},"group":"other","sortIndex":0,"hidden":false,"custom":false,"aliases":["Synthetic duration"]}]"#
    _ = try await reader.store.upsertJournal([JournalEntry(day: day, question: "Synthetic duration", answeredYes: true, notes: nil,
                                                           numericValue: 3.5)], deviceId: "my-whoop")
    let collision = try await call("journal.insertIfAbsent", ["source": JournalRead.nativeSource, "expectedOwner": id, "day": day,
        "question": "Duration logged", "answeredYes": false, "journalCatalog": catalog])
    try expectEqual(collision["inserted"] as? Bool, false, "Check-In catalog alias retains numeric import")
    let stored = try await reader.store.journalEntries(deviceId: "my-whoop", from: day, to: day)
    try expectEqual(stored.first?.numericValue, 3.5, "alias value retained")

    try await reader.store.registryWriter.write { db in try db.execute(sql: "DROP TABLE coreHostState") }
    do {
        _ = try await JournalRead.baselinePolicy(reader: reader, from: day, to: day)
        throw CheckFailure(message: "Loss of an initialized policy table went undetected")
    } catch JournalRead.PolicyError.corruptRestWindow { }

    _ = try await call("coach.state", [:])
    let today = StoreReader.localDayKey(Date())
    _ = try await reader.store.upsertMetricSeries([MetricPoint(day: today, key: "hrv_lt_rmssd", value: 40),
                                                   MetricPoint(day: today, key: "hrv_lt_mean_rr", value: 900)], deviceId: id + "-noop")
    let refreshed = try await call("coach.state", [:])
    try expect(refreshed["saturationEvidence"] is [String: Any], "Warmed coach sees a newly paired observation")

    let start = Int(Date().timeIntervalSince1970) - 7200, end = start + 1800
    let activity = ActivityCandidateRow(deviceId: id, track: "walk", startTs: start, endTs: end, ruleVersion: "fixture",
                                       avgBpm: 110, peakBpm: 130, load: 1, cadence: 100, locomotionShare: 1, kinds: ["walk"])
    try await reader.store.replaceActivityCandidates(deviceId: id, from: start, to: end, rows: [activity])
    let inbox = try await call("activity.list", [:])["inbox"] as? [[String: Any]]
    guard let candidate = inbox?.first?["id"] as? String else { throw CheckFailure(message: "missing candidate") }
    for (answer, accepted) in [("walk", true), ("everyday", false), ("dismiss", false)] {
        let reply = try await call("activity.answer", ["id": candidate, "answer": answer, "origin": "inbox"])
        try expectEqual(reply["ok"] as? Bool == true, accepted, "workout ownership after " + answer)
    }
    try expectEqual(try await call("activity.undo", ["track": "walk", "start": start, "end": end])["ok"] as? Bool, true, "checked undo")

    guard let midnight = HostTimeZone.startOfDayEpoch(forDayKey: day) else { throw CheckFailure(message: "invalid fixture day") }
    let blocks = [(0, 3600), (5400, 9000), (14400, 15000)].map { lo, hi in
        CachedSleepSession(startTs: midnight + lo, endTs: midnight + hi, efficiency: nil, restingHr: nil,
                           avgHrv: nil, stagesJSON: #"{"light":10}"#, deviceId: id)
    }
    _ = try await reader.store.upsertSleepSessions(blocks, deviceId: id)
    let members = blocks.prefix(2).compactMap(SleepNightOverrides.sessionId)
    let merge = try await call("sleep.mergeSplit", ["nightDate": day, "deviceId": id, "sessionIds": members])
    try expectEqual(merge["ok"] as? Bool, true, "split wake members persisted")
    let group = await SleepNightOverrides.wakeGroup(blocks, reader: reader, now: midnight + 18000)
    try expectEqual(group.max(by: { $0.endTs < $1.endTs }).flatMap(SleepNightOverrides.sessionId), members.last, "wake target excludes nap")

    var acquisitions = 0
    func acquire(_ arg: Int) -> String? { acquisitions += 1; return nil }
    guard case .decoded(nil) = JNIText.optional(nil as Int?, decode: acquire), acquisitions == 0,
          case .failed = JNIText.optional(1, decode: acquire), acquisitions == 1
    else { throw CheckFailure(message: "JNI optional string lost its allocation failure") }
}

private func testClaspJournalReplay() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
    try expectEqual(ShadowSession.start(path: dir.appendingPathComponent("clasp.db").path, deviceId: "mg"), 0, "ECG store")
    let json = """
    {"id":"strip","deviceId":"mg","startTs":100,"endTs":102,"resultCode":37,"unreadableMask":0,"interruptions":1,
     "packets":[{"sequence":4,"strapSeconds":100,"strapSubseconds":0,"isPlaceholder":false,"samples":[-32768,42,32767]},
                {"sequence":5,"isPlaceholder":true,"samples":[]},
                {"sequence":6,"strapSeconds":102,"strapSubseconds":0,"isPlaceholder":false,"samples":[91]},
                {"sequence":7,"strapSeconds":102,"strapSubseconds":16384,"isPlaceholder":false,"samples":[92]}]}
    """
    for _ in 0..<2 {
        let saved = try parseJSONDict(await CoreCall.run("ecg.save", json))
        try expectEqual(saved["saved"] as? Bool, true, "atomic capture commit")
    }
    let rejected = try parseJSONDict(await CoreCall.run("ecg.save", json.replacingOccurrences(of: "42,", with: "32768,")))
    try expect(rejected["error"] != nil, "out-of-range samples must fail before replacement")
    let list = try parseJSONDict(await CoreCall.run("ecg.readings", "{}"))
    try expectEqual((list["readings"] as? [[String: Any]])?.count, 1, "replay is idempotent")
    let detail = try parseJSONDict(await CoreCall.run("ecg.reading", #"{"id":"strip"}"#))
    let samples = detail["samples"] as? [Any]
    try expectEqual(samples?.count, 350, "partial packets preserve strap tick offsets")
    try expectEqual(samples?.first as? Int, -32768, "signed count")
    try expect(samples?[3] is NSNull && samples?[199] is NSNull, "short tail and missing second")
    try expectEqual(samples?[250] as? Int, 92, "half-second cadence remains on its time grid")
    try expectEqual(samples?[200] as? Int, 91, "later packet retains its sample offset")
    try expectEqual((detail["reading"] as? [String: Any])?["resultCode"] as? Int, 37, "raw result code")
    for _ in 0..<2 {
        let deleted = try parseJSONDict(await CoreCall.run("ecg.delete", #"{"id":"strip"}"#))
        try expectEqual((deleted["readings"] as? [[String: Any]])?.count, 0, "retryable capture deletion")
    }
    let children = try await ShadowSession.storeAndPath!.store.ecgReadingPackets(id: "strip")
    try expect(children.isEmpty, "no deleted packet remains")

}

@MainActor
private func testScopedReceipt() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { ShadowSession.stop(); try? FileManager.default.removeItem(at: dir) }
    let path = dir.appendingPathComponent("fixture.sqlite").path
    try expectEqual(ShadowSession.start(path: path, deviceId: "fixture"), 0, "start")
    let attempt: Int64 = 1 << 39, r: Int64 = 1 << 43
    let payload: [UInt8] = [1, 0, 0, 100, 0, 0, 0, 0, 0, 0, 11, 0, 0, 0, 33, 44, 55, 66]
    let frame = frameFromPayload(payload, type: 49, cmd: 2)
    let truncated = frameFromPayload(Array(payload.dropLast()), type: 49, cmd: 2)
    try expect(ShadowSession.beginAttempt(attempt, continued: false), "begin")
    try expect(!ShadowSession.offer(attempt, frame: truncated, receipt: r), "CRC cannot supply missing token byte")
    try expect(ShadowSession.offer(attempt, frame: frame, receipt: r), "offer")
    try expect(!ShadowSession.awaitReceipt(attempt, receipt: r, timeout: 0), "probe before ingest")
    // Holding the stream actor for this short real budget makes timeout-before-commit deterministic.
    let start = ProcessInfo.processInfo.systemUptime
    try expect(!ShadowSession.awaitReceipt(attempt, receipt: r, timeout: 0.02), "bounded wait")
    try expect(ProcessInfo.processInfo.systemUptime - start < 2, "timeout exceeded budget")
    try expect(ShadowSession.offer(attempt, frame: frame, receipt: r + 1), "fresh offer")
    async let first = Task.detached { ShadowSession.awaitReceipt(attempt, receipt: r + 1, timeout: 5) }.value
    async let second = Task.detached { ShadowSession.awaitReceipt(attempt, receipt: r + 1, timeout: 5) }.value
    let pair = await (first, second)
    try expect(pair.0 && pair.1, "both waiters see the same commit")
    try expect(ShadowSession.awaitReceipt(attempt, receipt: r + 1, timeout: 0), "early proof")
    try expect(!ShadowSession.awaitReceipt(attempt, receipt: r, timeout: 0), "timeout remains retired")
    let cursor = try await ShadowSession.storeAndPath?.store.cursor("strap_trim")
    try expectEqual(cursor, 11, "durable cursor")
    let otherFrame = frameFromPayload(payload, type: 49, seq: 9, cmd: 2)
    try expect(ShadowSession.offer(attempt, frame: otherFrame, receipt: r + 2), "same token, different full frame")
    try expect(!ShadowSession.awaitReceipt(attempt, receipt: r + 2, timeout: 0), "old token commit cannot satisfy another frame")
    ShadowSession.endAttempt(attempt)
    try expect(!ShadowSession.awaitReceipt(attempt, receipt: r + 2, timeout: 0), "retirement wakes with failure")
    try expect(ShadowSession.beginAttempt(attempt + 1, continued: true), "replacement begin")
    ShadowSession.endAttempt(attempt)
    try expect(!ShadowSession.awaitReceipt(attempt + 1, receipt: r + 1, timeout: 0), "old proof isolated")
    try expect(ShadowSession.offer(attempt + 1, frame: frame, receipt: r + 3), "late close ignored")
    let committed = await Task.detached { ShadowSession.awaitReceipt(attempt + 1, receipt: r + 3, timeout: 5) }.value
    try expect(committed, "replacement committed")
}

@MainActor
private func testIncrementalStore() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    let owner = "cache-fixture", computed = owner + "-noop"
    let midnight = HostTimeZone.startOfDayEpoch(for: Date())
    let starts = [midnight - 5 * 86400 + 3600, midnight - 86400 + 3600]
    var profile = CoreAnalysis.Profile(age: 33, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 175)
    var incremental = CoreAnalysis.Settings.standard
    CoreAnalysis.applyExtras(#"{"analysisCause":"rawMutation"}"#, to: &incremental, profile: &profile)
    func run(_ path: String, reuse: Bool) async throws -> [[Row]] {
        CoreAnalysis.clearInMemoryHostCache()
        try expectEqual(ShadowSession.start(path: path, deviceId: owner), 0, "open equivalent store")
        defer { ShadowSession.stop() }
        guard let store = ShadowSession.storeAndPath?.store else { throw CheckFailure(message: "missing store") }
        for start in starts {
            let hr = (0..<7200).map { HRSample(ts: start + $0, bpm: 55) }
            let gravity = hr.map { GravitySample(ts: $0.ts, x: 0, y: 0, z: 1) }
            _ = try await store.insert(Streams(hr: hr, gravity: gravity), deviceId: owner, clock: .strapClockRaw)
        }
        func score(_ settings: CoreAnalysis.Settings) async {
            _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile, settings: settings,
                                       days: 7, registeredWhoopIds: [owner])
        }
        await score(.standard)
        let before = try await store.sensorWriteSeq()
        try await store.registryWriter.write { db in
            try db.execute(sql: "UPDATE dayScanFingerprint SET scoringVersion = 1 WHERE deviceId = ?", arguments: [computed])
            try db.execute(sql: "UPDATE dailyMetric SET totalSleepMin = -1 WHERE deviceId = ?", arguments: [computed])
            try db.execute(sql: "UPDATE coreHostState SET value = 'stale' WHERE key GLOB 'sleep.epochs.v1:*'")
        }
        try store.setThrowing("noop.analyzeWatermark", value: "\(before)|w52-v1|-1")
        let settings: CoreAnalysis.Settings = reuse ? incremental : .standard
        await score(settings)
        try expectEqual(try await store.sensorWriteSeq(), before, "upgrade preserves raw revision")
        let upgraded = try await store.registryWriter.read { db in
            try Int.fetchOne(db, sql: "SELECT count(*) FROM dayScanFingerprint WHERE scoringVersion = 2") ?? 0
        }
        try expect(upgraded >= 2, "upgrade rescans both nights")
        await score(settings)
        let witness = try parseJSONDict(await CoreCall.run("analysis.witness", "{}"))
        print("S6 unchanged (incremental=\(reuse)): scanned=\(witness["scannedDays"] ?? "?") reused=\(witness["reusedDays"] ?? "?")")
        try expect((witness["reusedDays"] as? Int ?? -1) == (reuse ? upgraded : 0), "expected unchanged-day reuse: \(witness)")
        _ = try await store.insert(Streams(hr: [HRSample(ts: starts[1] + 7200, bpm: 69)]), deviceId: owner, clock: .strapClockRaw)
        await score(settings)
        let mixed = try parseJSONDict(await CoreCall.run("analysis.witness", "{}"))
        print("S6 overlapping raw insert (incremental=\(reuse)): scanned=\(mixed["scannedDays"] ?? "?") reused=\(mixed["reusedDays"] ?? "?")")
        if reuse {
            try expect((mixed["reusedDays"] as? Int ?? 0) > 0 && (mixed["scannedDays"] as? Int ?? 0) > 0,
                       "changed window scans while distant days reuse: \(mixed)")
        }
        func snapshot() async throws -> [[Row]] {
            try await store.registryWriter.read { db in
                try ["SELECT * FROM dailyMetric ORDER BY deviceId,day",
                     "SELECT * FROM sleepSession ORDER BY deviceId,startTs",
                     "SELECT * FROM metricSeries ORDER BY deviceId,day,key",
                     "SELECT * FROM scoreInputProvenance ORDER BY deviceId,day,key",
                     "SELECT key,value FROM coreHostState WHERE key GLOB 'sleep.epochs*' ORDER BY key"].map {
                    try Row.fetchAll(db, sql: $0)
                }
            }
        }
        var snapshots = try await snapshot()
        let recent = HostTimeZone.dayKey(forEpoch: starts[1])
        let older = HostTimeZone.dayKey(forEpoch: starts[0])
        try await store.registryWriter.write { db in
            try db.execute(sql: "DELETE FROM dayScanFingerprint WHERE deviceId=? AND day=?", arguments: [computed, older])
            try db.execute(sql: "DELETE FROM dailyMetric WHERE deviceId=? AND day=?", arguments: [computed, recent])
        }
        await score(settings)
        let rebuilt = try await store.dailyMetrics(deviceId: computed, from: recent, to: recent)
        try expectEqual(rebuilt.count, 1, "missing row restored")
        let fp = try await store.dayScanFingerprints(deviceId: computed, from: older, to: older)
        try expect(fp[older] != nil, "missing fingerprint restored")
        snapshots += try await snapshot()

        try await store.upsertDevice(id: owner, mac: nil, name: nil)
        try await store.registryWriter.write { db in
            try db.execute(sql: "UPDATE hrSample SET bpm=68 WHERE deviceId=? AND ts=?", arguments: [owner, starts[1]])
            try WhoopStore.markHostWrite(db)
        }
        await score(settings)
        snapshots += try await snapshot()
        // A wake confirmation persists forever: it must invalidate the window once through the
        // signature, then let unchanged days reuse again instead of rescanning every pass.
        func scanCounts() async throws -> (scanned: Int, reused: Int) {
            let w = try parseJSONDict(await CoreCall.run("analysis.witness", "{}"))
            return (w["scannedDays"] as? Int ?? -1, w["reusedDays"] as? Int ?? -1)
        }
        func olderSignature() async throws -> String? {
            try await store.dayScanFingerprints(deviceId: computed, from: older, to: older)[older]?.semanticSignature
        }
        guard let wakeNight = try await store.sleepSessions(deviceId: computed, from: starts[0], to: starts[0] + 7200, limit: 1).first
        else { throw CheckFailure(message: "wake-confirm night absent") }
        let unconfirmed = try await olderSignature()
        try await SleepNightOverrides(deviceId: computed, nightDate: HostTimeZone.dayKey(forEpoch: wakeNight.endTs))
            .confirmWake(store: store, sessionId: "\(computed):\(wakeNight.startTs)",
                         endEpochMs: wakeNight.endTs * 1000, nowEpochMs: wakeNight.endTs * 1000)
        await score(settings)
        let confirmed = try await olderSignature()
        try expect(confirmed != nil && confirmed != unconfirmed, "wake confirmation re-signs the stored fingerprint")
        if reuse { try expectEqual(try await scanCounts().reused, 0, "wake confirmation invalidates every day once") }
        snapshots += try await snapshot()
        await score(settings)
        let settled = try await scanCounts()
        print("S6 after wake confirmation (incremental=\(reuse)): scanned=\(settled.scanned) reused=\(settled.reused)")
        if reuse { try expect(settled.reused >= 1, "wake confirmation must not disable reuse: \(settled)") }
        try expectEqual(try await olderSignature(), confirmed, "settled pass keeps the confirmed signature")
        let settledRecentRevision = try await store.dayScanFingerprints(deviceId: computed, from: recent, to: recent)[recent]?.inputRevision
        _ = try await store.insert(Streams(hr: [HRSample(ts: starts[1] + 7300, bpm: 64)]), deviceId: owner, clock: .strapClockRaw)
        await score(settings)
        let newest = try await scanCounts()
        print("S6 newest-day insert after wake confirmation (incremental=\(reuse)): scanned=\(newest.scanned) reused=\(newest.reused)")
        if reuse { try expect(newest.scanned > settled.scanned && newest.reused >= 1, "newest day rescans while distant days reuse: \(newest)") }
        let recentRevision = try await store.dayScanFingerprints(deviceId: computed, from: recent, to: recent)[recent]?.inputRevision
        try expect(recentRevision != nil && recentRevision != settledRecentRevision, "newest-day insert advances its input revision")
        snapshots += try await snapshot()
        let night = try await store.sleepSessions(deviceId: computed, from: starts[1], to: starts[1]+7200, limit: 1)
        guard let row = night.first else { throw CheckFailure(message: "edited night absent") }
        _ = try await store.applySleepEdit(deviceId: computed, detectedStartTs: row.startTs,
                                           newStartTs: row.startTs + 60, newEndTs: row.endTs, stagesJSON: row.stagesJSON)
        await score(settings)
        let edited = try await store.sleepSessions(deviceId: computed, from: row.startTs, to: row.startTs, limit: 1)
        try expectEqual(edited.first?.effectiveStartTs, row.startTs + 60, "incremental preserves edit")
        snapshots += try await snapshot()
        var dismissed = settings
        dismissed.dismissedSleepSpans = ["\(starts[0]):\(starts[0]+7200)"]
        await score(dismissed)
        snapshots += try await snapshot()
        let malformedKey = SleepOverrideDevice(computed)!.prefix(.wakeConfirm) + recent
        try store.setThrowing(malformedKey, value: "{")
        await score(settings)
        snapshots += try await snapshot()
        _ = try store.deleteThrowing(malformedKey)
        await score(settings)
        snapshots += try await snapshot()
        let alternate = "alternate-source"
        let altHr = (0..<1200).map { HRSample(ts: starts[0] + $0, bpm: 72) }
        _ = try await store.insert(Streams(hr: altHr), deviceId: alternate, clock: .strapClockRaw)
        let registry = DeviceRegistryStore(dbQueue: store.registryWriter)
        try registry.setDayOwner(day: older, deviceId: alternate, locked: true)
        await score(settings)
        let owned = try await store.dayScanFingerprints(deviceId: computed, from: older, to: older)
        try expectEqual(owned[older]?.ownerId, alternate, "overridden day owner")
        snapshots += try await snapshot()
        return snapshots
    }
    let reference = try await run(dir.appendingPathComponent("reference.sqlite").path, reuse: false)
    let candidate = try await run(dir.appendingPathComponent("candidate.sqlite").path, reuse: true)
    let labels = ["daily metrics", "owned sessions", "metric series", "score input ownership", "epoch sidecars"]
    try expectEqual(reference.count, candidate.count, "same scenario count")
    for i in reference.indices {
        let label = "scenario \(i / labels.count) \(labels[i % labels.count])"
        try expect(!reference[i].isEmpty, "fixture must exercise \(label)")
        if reference[i] != candidate[i] {
            let first = zip(reference[i], candidate[i]).first { $0 != $1 }
            throw CheckFailure(message: "\(label): counts \(reference[i].count)/\(candidate[i].count), first difference \(String(describing: first).prefix(600))")
        }
    }
}

// MARK: - RC-H4.1a: 6-Night Charge ln(RMSSD) Regression & CoreHealthExport Delta Ledger

@MainActor
private func testRcH41aChargeLnRmssdSixNightsAndParity() async throws {
    let nowTs = Int(Date().timeIntervalSince1970)
    HostTimeZone.configure(tzId: nil, tzOffsetSec: noonAnchoredFixedOffsetSec(for: nowTs), transitions: nil)
    defer { HostTimeZone.reset() }

    let todayKey = HostTimeZone.dayKey(forEpoch: nowTs)
    let sixDays = (-5 ... 0).map { HealthspanWindow.dayKey(todayKey, plus: $0) }
    let profile = CoreAnalysis.Profile(age: 34, sex: "male", weightKg: 74, heightCm: 178, hrMaxOverride: 0)

    func seedLiveNights(store: WhoopStore, deviceId: String, days: [String]) async throws {
        let computedId = deviceId + "-noop"
        var hrRows: [HRSample] = []
        var rrRows: [RRInterval] = []
        var sleeps: [CachedSleepSession] = []
        for (nightIdx, day) in days.enumerated() {
            let midnight = HostTimeZone.startOfDayEpoch(forDayKey: day)!
            let sleepStart = midnight - 3600       // 23:00 prior night
            let sleepEnd   = midnight + 5 * 3600   // 05:00 wake (360 min)
            let bpm = 46 + (nightIdx % 2)
            for ts in stride(from: sleepStart, to: sleepEnd, by: 30) {
                hrRows.append(HRSample(ts: ts, bpm: bpm))
            }
            var beatIdx = 0
            // Alternating RR intervals -> successive diff = 82 ms -> RMSSD ≈ 82 ms (well above ln-domain maxVal 5.521!)
            for ts in stride(from: sleepStart + 1800, to: sleepEnd - 1800, by: 2) {
                let rrMs = (beatIdx % 2 == 0) ? 1300 : 1218
                beatIdx += 1
                rrRows.append(RRInterval(ts: ts, rrMs: rrMs))
            }
            let stages = AnalyticsEngine.encodeStages([
                StageSegment(start: sleepStart, end: sleepStart + 2 * 3600, stage: "deep"),
                StageSegment(start: sleepStart + 2 * 3600, end: sleepStart + 4 * 3600, stage: "rem"),
                StageSegment(start: sleepStart + 4 * 3600, end: sleepEnd, stage: "light"),
            ])
            sleeps.append(CachedSleepSession(startTs: sleepStart, endTs: sleepEnd, efficiency: 0.92,
                                             restingHr: bpm, avgHrv: 82.0, stagesJSON: stages))
        }
        try await store.insert(Streams(hr: hrRows, rr: rrRows), deviceId: deviceId, clock: .strapClockRaw)
        _ = try await store.upsertSleepSessions(sleeps, deviceId: computedId)
        for s in sleeps {
            _ = try await store.applySleepEdit(deviceId: computedId, detectedStartTs: s.startTs,
                                               newStartTs: s.startTs, newEndTs: s.endTs, stagesJSON: s.stagesJSON)
        }
    }

    // (a) 6 live nights with zero recent imports -> Days 1..4 calibrating (have=0..3), Days 5..6 scored.
    do {
        let store = try await WhoopStore.inMemory()
        let deviceId = "my-whoop"
        let computedId = deviceId + "-noop"
        try await seedLiveNights(store: store, deviceId: deviceId, days: sixDays)

        let today = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                                           settings: .standard, days: 21, registeredWhoopIds: [deviceId])
        guard let todayCharge = today?.charge else {
            throw CheckFailure(message: "RC-H4.1a(a): Day 6 live night still produced nil charge")
        }
        try expect(todayCharge > 0 && todayCharge <= 100, "RC-H4.1a(a): Day 6 charge in 1..100 (got \(todayCharge))")

        let reader = StoreReader(store: store, activeDeviceId: deviceId, registeredWhoopIds: [deviceId])
        let storedRows = Dictionary(uniqueKeysWithValues:
            (try await store.dailyMetrics(deviceId: computedId, from: sixDays.first!, to: sixDays.last!)).map { ($0.day, $0) })
        let reasons = Dictionary(uniqueKeysWithValues:
            (try await store.metricSeries(deviceId: computedId, key: "charge_reason", from: sixDays.first!, to: sixDays.last!)).map { ($0.day, $0.value) })

        for (idx, day) in sixDays.enumerated() {
            guard let row = storedRows[day] else { throw CheckFailure(message: "RC-H4.1a(a): missing row for \(day)") }
            let prov = await CoreRead.chargeProvenance(day, reader: reader)
            let drivers = await CoreRead.chargeDrivers(day, reader: reader)
            try expectEqual(drivers.baselineNights, idx, "RC-H4.1a(a): day \(idx + 1) baselineNights == \(idx)")
            if idx < 4 {
                try expectEqual(row.recovery, nil, "RC-H4.1a(a): day \(idx + 1) must calibrate (nil recovery)")
                try expectClose(reasons[day] ?? -1, 9.0, tol: 1e-9, "RC-H4.1a(a): day \(idx + 1) charge_reason == 9")
                try expectEqual(prov.reason, "hrv_baseline_calibrating", "RC-H4.1a(a): day \(idx + 1) provenance calibrating")
            } else {
                guard let rec = row.recovery else {
                    throw CheckFailure(message: "RC-H4.1a(a): day \(idx + 1) expected scored recovery, got nil")
                }
                try expectClose(reasons[day] ?? -1, 0.0, tol: 1e-9, "RC-H4.1a(a): day \(idx + 1) charge_reason == 0")
                try expectEqual(prov.state, "stored", "RC-H4.1a(a): day \(idx + 1) provenance stored")
                try expectEqual(prov.modelVersion, "recovery-v1", "RC-H4.1a(a): day \(idx + 1) modelVersion == recovery-v1")
                try expectEqual(prov.reason, "scored", "RC-H4.1a(a): day \(idx + 1) provenance reason scored")
                try expectClose(prov.scoreRaw ?? -1, rec, tol: 1e-6, "RC-H4.1a(a): day \(idx + 1) DailyAnalysis vs provenance parity")
                try expect(!drivers.drivers.isEmpty, "RC-H4.1a(a): day \(idx + 1) chargeDrivers populated")
            }
        }
    }

    // (b) 6 live nights with stale (30-day-old) my-whoop imports -> Day 1 stale, Days 2..6 scored.
    do {
        let store = try await WhoopStore.inMemory()
        let deviceId = "whoop-mg-stale"
        let computedId = deviceId + "-noop"
        let staleImports: [DailyMetric] = (-49 ... -30).map { off in
            DailyMetric(
                day: HealthspanWindow.dayKey(todayKey, plus: off),
                totalSleepMin: 440, efficiency: 0.90,
                deepMin: 90, remMin: 100, lightMin: 250, disturbances: 1,
                restingHr: 48, avgHrv: 78.0, recovery: 65.0, strain: 30.0,
                exerciseCount: 0, spo2Pct: 97.0, skinTempDevC: 0.0, respRateBpm: 14.5, skinTempC: 33.4
            )
        }
        _ = try await store.upsertDailyMetrics(staleImports, deviceId: "my-whoop")
        try await seedLiveNights(store: store, deviceId: deviceId, days: sixDays)

        let today = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                                           settings: .standard, days: 21, registeredWhoopIds: [deviceId, "my-whoop"])
        try expect(today?.charge != nil, "RC-H4.1a(b): Day 6 scored after stale import")

        let reader = StoreReader(store: store, activeDeviceId: deviceId, registeredWhoopIds: [deviceId, "my-whoop"])
        let storedRows = Dictionary(uniqueKeysWithValues:
            (try await store.dailyMetrics(deviceId: computedId, from: sixDays.first!, to: sixDays.last!)).map { ($0.day, $0) })
        let reasons = Dictionary(uniqueKeysWithValues:
            (try await store.metricSeries(deviceId: computedId, key: "charge_reason", from: sixDays.first!, to: sixDays.last!)).map { ($0.day, $0.value) })

        for (idx, day) in sixDays.enumerated() {
            guard let row = storedRows[day] else { throw CheckFailure(message: "RC-H4.1a(b): missing row for \(day)") }
            let prov = await CoreRead.chargeProvenance(day, reader: reader)
            let drivers = await CoreRead.chargeDrivers(day, reader: reader)
            if idx == 0 {
                try expectEqual(row.recovery, nil, "RC-H4.1a(b): Day 1 must be stale (nil recovery)")
                try expectClose(reasons[day] ?? -1, 6.0, tol: 1e-9, "RC-H4.1a(b): Day 1 charge_reason == 6 (low_confidence)")
                try expectEqual(prov.reason, "low_confidence", "RC-H4.1a(b): Day 1 provenance low_confidence")
            } else {
                guard let rec = row.recovery else {
                    throw CheckFailure(message: "RC-H4.1a(b): Day \(idx + 1) expected scored recovery after Day 1 live night")
                }
                try expectClose(reasons[day] ?? -1, 0.0, tol: 1e-9, "RC-H4.1a(b): Day \(idx + 1) charge_reason == 0")
                try expectEqual(prov.modelVersion, "recovery-v1", "RC-H4.1a(b): Day \(idx + 1) modelVersion == recovery-v1")
                try expectClose(prov.scoreRaw ?? -1, rec, tol: 1e-6, "RC-H4.1a(b): Day \(idx + 1) DailyAnalysis vs provenance parity")
                try expectEqual(prov.confidence, "low", "RC-H4.1a(b): Day \(idx + 1) provenance marks import-seeded confidence as low")
                try expectEqual(drivers.confidence, "solid", "RC-H4.1a(b): Day \(idx + 1) chargeDrivers reports trusted baseline confidence")
                try expectEqual(drivers.baselineNights, 20 + idx, "RC-H4.1a(b): Day \(idx + 1) baselineNights == 20 imports + \(idx) live own")
                try expect(!drivers.drivers.isEmpty, "RC-H4.1a(b): Day \(idx + 1) chargeDrivers populated")
            }
        }
    }

    // (c) Cross-id priorOwnRows union: older computed rows under canonical `my-whoop-noop` outside the pass window
    //     feed `whoop-mg-migrated` identically in DailyAnalysis and CoreRead (`StoreReader.computedReadIds`).
    do {
        let store = try await WhoopStore.inMemory()
        let deviceId = "whoop-mg-migrated"
        let computedId = deviceId + "-noop"
        let olderOwn: [DailyMetric] = (-18 ... -7).map { off in
            DailyMetric(
                day: HealthspanWindow.dayKey(todayKey, plus: off),
                totalSleepMin: 430, efficiency: 0.90,
                deepMin: 85, remMin: 95, lightMin: 250, disturbances: 1,
                restingHr: 47, avgHrv: 80.0, recovery: 70.0, strain: 25.0,
                exerciseCount: 0, spo2Pct: 97.0, skinTempDevC: 0.0, respRateBpm: 14.5, skinTempC: 33.4
            )
        }
        _ = try await store.upsertDailyMetrics(olderOwn, deviceId: "my-whoop-noop")
        let recentTwo = Array(sixDays.suffix(2))
        try await seedLiveNights(store: store, deviceId: deviceId, days: recentTwo)

        // Pass window = 5 days, so -18...-7 live strictly in `priorOwnRows` under `my-whoop-noop`!
        let today = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile,
                                           settings: .standard, days: 5, registeredWhoopIds: [deviceId, "my-whoop"])
        guard let rec = today?.charge else {
            throw CheckFailure(message: "RC-H4.1a(c): priorOwnRows union failed to seed migrated strap")
        }
        let reader = StoreReader(store: store, activeDeviceId: deviceId, registeredWhoopIds: [deviceId, "my-whoop"])
        let prov = await CoreRead.chargeProvenance(todayKey, reader: reader)
        let drivers = await CoreRead.chargeDrivers(todayKey, reader: reader)
        try expectEqual(prov.modelVersion, "recovery-v1", "RC-H4.1a(c): modelVersion == recovery-v1")
        try expectClose(prov.scoreRaw ?? -1, rec, tol: 1e-6, "RC-H4.1a(c): DailyAnalysis vs provenance parity")
        try expectEqual(drivers.baselineNights, 13, "RC-H4.1a(c): 12 prior my-whoop-noop + 1 recent migrated own night == 13")
        let row = try await store.dailyMetrics(deviceId: computedId, from: todayKey, to: todayKey).first
        try expectClose(row?.recovery ?? -1, rec, tol: 1e-6, "RC-H4.1a(c): persisted recovery matches CoreAnalysis.Today")
    }
}

private func testRcH41aCoreHealthExportDeltaLedger() async throws {
    let tmpDir = FileManager.default.temporaryDirectory
        .appendingPathComponent("noop-hc-export-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer {
        ShadowSession.stop()
        try? FileManager.default.removeItem(at: tmpDir)
    }

    let dbPath = tmpDir.appendingPathComponent("hc-export.sqlite").path
    let rc = ShadowSession.start(path: dbPath, deviceId: "my-whoop")
    try expectEqual(rc, 0, "ShadowSession.start succeeded for CoreHealthExport RPC check")
    guard let (store, _) = ShadowSession.storeAndPath else {
        throw CheckFailure(message: "ShadowSession store unavailable")
    }

    let floorSec = 1_795_000_000
    let key = "noop-hrv-2026-11-28"

    // Unprefixed Apple HealthKit key in ms must remain isolated from `hc|` Android keys in seconds.
    let hkPlan = try await store.planHealthExports([(id: key, fingerprint: "hk-v1")], versionFloor: 1_795_000_000_000)
    try await store.commitHealthExports(hkPlan)

    func parseObj(_ json: String) throws -> [String: Any] {
        guard let obj = try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any] else {
            throw CheckFailure(message: "Invalid JSON object: \(json)")
        }
        return obj
    }

    // 1. Plan via CoreCall -> needsSave = true, revision = floorSec (seconds)
    let plan1Raw = await CoreCall.run(
        "health.planExports",
        #"{"versionFloor":1795000000,"items":[{"id":"noop-hrv-2026-11-28","fingerprint":"fp-1"}]}"#
    )
    let v1 = ((try parseObj(plan1Raw))["versions"] as? [[String: Any]])?.first
    try expectEqual(v1?["id"] as? String, key, "CoreCall planExports strips hc| prefix")
    try expectEqual((v1?["revision"] as? NSNumber)?.intValue, floorSec, "CoreCall planExports uses seconds floor")
    try expectEqual((v1?["needsSave"] as? Bool), true, "CoreCall initial plan needsSave == true")

    // 2. Commit via CoreCall -> subsequent plan returns needsSave = false
    let commitRaw = await CoreCall.run(
        "health.commitExports",
        #"{"versions":[{"id":"noop-hrv-2026-11-28","revision":1795000000}]}"#
    )
    try expectEqual((try parseObj(commitRaw))["ok"] as? Bool, true, "CoreCall commitExports ok")

    let plan2Raw = await CoreCall.run(
        "health.planExports",
        #"{"versionFloor":1795000060,"items":[{"id":"noop-hrv-2026-11-28","fingerprint":"fp-1"}]}"#
    )
    let v2 = ((try parseObj(plan2Raw))["versions"] as? [[String: Any]])?.first
    try expectEqual((v2?["revision"] as? NSNumber)?.intValue, floorSec, "committed entry keeps revision")
    try expectEqual((v2?["needsSave"] as? Bool), false, "committed identical fingerprint needsSave == false")

    // 3. Invalidate via CoreCall -> forces re-save with higher revision without touching Apple HK key
    let invRaw = await CoreCall.run(
        "health.invalidateExports",
        #"{"ids":["noop-hrv-2026-11-28"]}"#
    )
    try expectEqual((try parseObj(invRaw))["ok"] as? Bool, true, "CoreCall invalidateExports ok")

    let plan3Raw = await CoreCall.run(
        "health.planExports",
        #"{"versionFloor":1795000000,"items":[{"id":"noop-hrv-2026-11-28","fingerprint":"fp-1"}]}"#
    )
    let v3 = ((try parseObj(plan3Raw))["versions"] as? [[String: Any]])?.first
    try expectEqual((v3?["revision"] as? NSNumber)?.intValue, floorSec + 1, "invalidated entry bumps revision")
    try expectEqual((v3?["needsSave"] as? Bool), true, "invalidated entry needsSave == true")

    // Apple HK key untouched
    let hkAfter = try await store.planHealthExports([(id: key, fingerprint: "hk-v1")], versionFloor: 1_795_000_000_000)
    try expectEqual(hkAfter.first?.needsSave, false, "hc| invalidation never touches unprefixed Apple HK entry")
}

// MARK: - RC-H4.1b: Post-Offload Background Policy, CPU Telemetry & Non-Hanging AnalysisReceipt

@MainActor
private func testRcH41bPostOffloadBackgroundPolicyAndNonHangingReceipt() async throws {
    CoreAnalysis.Background.resetForTesting(background: true)
    defer { CoreAnalysis.Background.resetForTesting(background: true) }

    // 1. Pure RescoreBackgroundPolicy constants, pacing & decision rules
    try expectEqual(RescoreBackgroundPolicy.backgroundSpacingSeconds, 1800, "backgroundSpacingSeconds == 1800")
    try expectEqual(RescoreBackgroundPolicy.backgroundWorkQuantumSeconds, 10, "backgroundWorkQuantumSeconds == 10")
    try expectEqual(RescoreBackgroundPolicy.maxBackgroundRestSeconds, 30, "maxBackgroundRestSeconds == 30")
    try expectClose(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 9.5, isBackground: true), 0, tol: 1e-9, "below quantum rests 0")
    try expectClose(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 10.0, isBackground: true), 10.0, tol: 1e-9, "10s work rests 10s")
    try expectClose(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 60.0, isBackground: true), 30.0, tol: 1e-9, "rest capped at 30s")
    try expectClose(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 20.0, isBackground: false), 0, tol: 1e-9, "foreground never rests")
    try expectClose(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: .nan, isBackground: true), 0, tol: 1e-9, "NaN rests 0")
    try expectEqual(RescoreBackgroundPolicy.decide(isBackground: false, rescoreAlreadyOwed: true, secondsSinceLastAttempt: 60),
                    .run, "foreground never defers")
    if case .deferToBackgroundTask = RescoreBackgroundPolicy.decide(isBackground: true, isRealUpdate: false, rescoreAlreadyOwed: false) {
        // expected
    } else {
        throw CheckFailure(message: "background backstop tick must defer")
    }

    // 2. Cost line formatting & getrusage CPU telemetry
    try expectEqual(CoreAnalysis.passCostLine(cpuSeconds: 12.34, elapsedSeconds: 20),
                    "re-score: cost cpu=12.3s elapsed=20.0s cpuShare=62%", "cost line format")
    try expectEqual(CoreAnalysis.passCostLine(cpuSeconds: nil, elapsedSeconds: 3),
                    "re-score: cost cpu=n/a elapsed=3.0s cpuShare=n/a", "cost line nil cpu")
    try expect(CoreAnalysis.processCPUSeconds() != nil, "getrusage returns CPU seconds")

    // 3. PassLog bounded buffer & analysis.passLog RPC drain
    _ = CoreAnalysis.PassLog.drain()
    for i in 0..<(CoreAnalysis.PassLog.capacity + 5) { CoreAnalysis.PassLog.append("line \(i)") }
    let drainedCap = CoreAnalysis.PassLog.drain()
    try expectEqual(drainedCap.count, CoreAnalysis.PassLog.capacity, "PassLog bounded to capacity")
    try expectEqual(drainedCap.first, "line 5", "PassLog drops oldest lines")
    try expectEqual(CoreAnalysis.PassLog.drain(), [], "PassLog drain empties buffer")

    // 4. afterOffload skip-if-unchanged, day reuse, SQLite coreHostState watermark persistence & parity with full pass
    CoreAnalysis.Background.resetForTesting(background: false)
    let profile = CoreAnalysis.Profile(age: 40, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0)
    func daytimeHR(daysAgo: Int) -> [HRSample] {
        let midnight = Calendar.current.startOfDay(for: Date().addingTimeInterval(-Double(daysAgo) * 86_400))
        let start = Int(midnight.timeIntervalSince1970) + 8 * 3_600
        return (0..<(12 * 60)).map { HRSample(ts: start + $0 * 60, bpm: 70 + ($0 % 30)) }
    }
    func makeSettings(afterOffload: Bool, rawMutation: Bool = false) -> CoreAnalysis.Settings {
        var s = CoreAnalysis.Settings.standard
        s.afterOffload = afterOffload
        s.rawMutation = rawMutation
        return s
    }

    let store = try await WhoopStore.inMemory()
    for daysAgo in 2...4 {
        try await store.insert(Streams(hr: daytimeHR(daysAgo: daysAgo)), deviceId: "my-whoop", clock: .strapClockRaw)
    }
    _ = CoreAnalysis.PassLog.drain()
    _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                               settings: makeSettings(afterOffload: false), days: 5)
    let fullLines = CoreAnalysis.PassLog.drain()
    try expect(fullLines.contains { $0.hasPrefix("re-score: cost cpu=") }, "full pass logs CPU cost")
    try expect(store.coreHostStateString(forKey: DailyAnalysis.analyzeWatermarkKey) != nil,
               "analyzeWatermarkKey persisted in SQLite coreHostState")

    // Simulate process restart by clearing in-memory cache; watermark must still skip unchanged offload.
    CoreAnalysis.clearInMemoryHostCache()
    _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                               settings: makeSettings(afterOffload: true), days: 5)
    let skipLines = CoreAnalysis.PassLog.drain()
    try expect(skipLines.contains { $0.contains("newData=no") && $0.contains("skipped") },
               "afterOffload skips unchanged offload across restart: \(skipLines)")

    // Add yesterday's HR (strictly in the past even between 00:00-08:00 local) -> afterOffload must reuse unchanged past days and match full pass byte-for-byte.
    try await store.insert(Streams(hr: daytimeHR(daysAgo: 1)), deviceId: "my-whoop", clock: .strapClockRaw)
    _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                               settings: makeSettings(afterOffload: true), days: 5)
    let reuseLines = CoreAnalysis.PassLog.drain()
    guard let reuseSummary = reuseLines.first(where: { $0.hasPrefix("reuse summary:") }),
          let reusedToken = reuseSummary.split(separator: " ").first(where: { $0.hasPrefix("reused=") }),
          let reusedCount = Int(reusedToken.dropFirst("reused=".count)) else {
        throw CheckFailure(message: "missing reuse summary in passLog: \(reuseLines)")
    }
    try expect(reusedCount >= 2, "expected >= 2 reused days, got \(reusedCount) (\(reuseSummary))")
    func scoreSnapshot() async throws -> [String] {
        try await store.dailyMetrics(deviceId: "my-whoop-noop", from: "2000-01-01", to: "2100-01-01").map {
            "\($0.day) strain=\(String(describing: $0.strain)) recovery=\(String(describing: $0.recovery)) sleep=\(String(describing: $0.totalSleepMin)) rhr=\(String(describing: $0.restingHr))"
        }
    }
    let afterReuse = try await scoreSnapshot()
    try expect(!afterReuse.isEmpty, "afterOffload wrote computed rows")
    _ = await CoreAnalysis.run(store: store, deviceId: "my-whoop", profile: profile,
                               settings: makeSettings(afterOffload: false), days: 5)
    _ = CoreAnalysis.PassLog.drain()
    let afterFull = try await scoreSnapshot()
    try expectEqual(afterReuse, afterFull, "afterOffload reuse matches full pass scores")

    // 5. AnalysisRuns coalescing preserves strictest pass
    do {
        final class Held: @unchecked Sendable { var value = true }
        let holding = Held()
        var observed: [(afterOffload: Bool, rawMutation: Bool)] = []
        let runs = AnalysisRuns(hold: { holding.value }, pollStep: .milliseconds(5)) {
            observed.append(($0.settings.afterOffload, $0.settings.rawMutation))
        }
        func checkPair(_ a: CoreAnalysis.Settings, _ b: CoreAnalysis.Settings,
                       wantOffload: Bool, wantRaw: Bool, label: String) async throws {
            observed = []; holding.value = true
            runs.request(.init(profile: profile, settings: a, deviceId: "a"))
            runs.request(.init(profile: profile, settings: b, deviceId: "a"))
            holding.value = false
            await runs.settled()
            try expectEqual(observed.count, 1, "\(label): coalesced to 1")
            try expectEqual(observed[0].afterOffload, wantOffload, "\(label): afterOffload")
            try expectEqual(observed[0].rawMutation, wantRaw, "\(label): rawMutation")
        }
        try await checkPair(makeSettings(afterOffload: false), makeSettings(afterOffload: true), wantOffload: false, wantRaw: false, label: "full+offload")
        try await checkPair(makeSettings(afterOffload: true), makeSettings(afterOffload: false), wantOffload: false, wantRaw: false, label: "offload+full")
        try await checkPair(makeSettings(afterOffload: true), makeSettings(afterOffload: true), wantOffload: true, wantRaw: false, label: "offload+offload")
        try await checkPair(makeSettings(afterOffload: false, rawMutation: true), makeSettings(afterOffload: true), wantOffload: false, wantRaw: true, label: "raw+offload")
    }

    // 6. Background spacing + CRITICAL DEADLOCK GUARD on ShadowSession.AnalysisReceipt.wait()
    CoreAnalysis.Background.resetForTesting(background: true)
    let tmpDir = FileManager.default.temporaryDirectory
        .appendingPathComponent("noop-rc-h4-1b-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer {
        ShadowSession.stop()
        try? FileManager.default.removeItem(at: tmpDir)
    }
    let dbPath = tmpDir.appendingPathComponent("bg-pacing.sqlite").path
    try expectEqual(ShadowSession.start(path: dbPath, deviceId: "my-whoop"), 0, "ShadowSession.start for RC-H4.1b")
    guard let (sessionStore, _) = ShadowSession.storeAndPath else {
        throw CheckFailure(message: "ShadowSession store missing")
    }
    try await sessionStore.insert(Streams(hr: daytimeHR(daysAgo: 1)), deviceId: "my-whoop", clock: .strapClockRaw)
    CoreAnalysis.Background.passWillWork(now: Date())
    _ = CoreAnalysis.PassLog.drain()

    guard let receipt = ShadowSession.queueAnalysis(
        owner: "my-whoop", profile: profile, settings: makeSettings(afterOffload: true)) else {
        throw CheckFailure(message: "queueAnalysis returned nil")
    }
    let receiptOutcome: Bool? = await withCheckedContinuation { continuation in
        DispatchQueue.global().async {
            let sem = DispatchSemaphore(value: 0)
            final class Box: @unchecked Sendable { var value: Bool? }
            let box = Box()
            DispatchQueue.global().async {
                box.value = receipt.wait()
                sem.signal()
            }
            let finishedInTime = sem.wait(timeout: .now() + 5.0) == .success
            continuation.resume(returning: finishedInTime ? box.value : nil)
        }
    }
    try expectEqual(receiptOutcome, false, "deferred background AnalysisReceipt.wait() must return false immediately without hanging")

    let passLogRpcRaw = await CoreCall.run("analysis.passLog", "{}")
    guard let passLogObj = try JSONSerialization.jsonObject(with: Data(passLogRpcRaw.utf8)) as? [String: Any],
          let passLogLines = passLogObj["lines"] as? [String] else {
        throw CheckFailure(message: "invalid analysis.passLog JSON: \(passLogRpcRaw)")
    }
    try expect(passLogLines.contains { $0.hasPrefix("re-score: deferred (post-offload)") },
               "analysis.passLog surfaces background deferral: \(passLogLines)")

    // Returning to foreground via analysis.background flushes the owed pass cleanly (no double-leave crash).
    let fgRaw = await CoreCall.run("analysis.background", #"{"background":false}"#)
    try expectEqual(fgRaw, #"{"ok":true}"#, "analysis.background foreground returns ok")
    let drained: Bool = await withCheckedContinuation { continuation in
        DispatchQueue.global().async { continuation.resume(returning: ShadowSession.awaitQueuedEvents()) }
    }
    try expect(drained, "ShadowSession.awaitQueuedEvents drained foreground-flushed pass")
    let fgPassLogRaw = await CoreCall.run("analysis.passLog", "{}")
    guard let fgObj = try JSONSerialization.jsonObject(with: Data(fgPassLogRaw.utf8)) as? [String: Any],
          let fgLines = fgObj["lines"] as? [String] else {
        throw CheckFailure(message: "invalid foreground analysis.passLog JSON: \(fgPassLogRaw)")
    }
    try expect(fgLines.contains { $0.hasPrefix("re-score: cost cpu=") },
               "foreground flush executed owed pass and logged CPU cost: \(fgLines)")

    // 7. L2 regression: overlapping activePasses counter preserves passInProgress until all passes finish
    CoreAnalysis.Background.resetForTesting(background: true)
    let overlapStart = Date()
    CoreAnalysis.Background.passWillWork(now: overlapStart)
    let overlapReq = AnalysisRuns.Request(profile: profile, settings: makeSettings(afterOffload: true), deviceId: "my-whoop")
    CoreAnalysis.Background.passRunning(true)
    CoreAnalysis.Background.passRunning(true)
    CoreAnalysis.Background.passRunning(false)
    try expectEqual(CoreAnalysis.Background.admit(overlapReq, now: overlapStart.addingTimeInterval(60)), true,
                    "L2: one overlapping pass still active keeps passInProgress true")
    CoreAnalysis.Background.passRunning(false)
    CoreAnalysis.Background.passRunning(false) // underflow guard
    try expectEqual(CoreAnalysis.Background.admit(overlapReq, now: overlapStart.addingTimeInterval(60)), false,
                    "L2: once all active passes finish, background spacing defers again")
    _ = CoreAnalysis.PassLog.drain()
}

// MARK: - 37. RC-H5.2A CoreCoachData Journal Writes Persist to noop-journal Without Mutating my-whoop

private func testRcH52aCoreCoachDataJournalWrites() async throws {
    let day = "2026-11-28"
    let store = try await WhoopStore.inMemory()
    let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
    let settings = CoreGoals.Settings(profileSex: "male", lastSync: nil, agelessEnabled: false, dismissedWorkoutSpans: [])
    let anchor = Date(timeIntervalSince1970: TimeInterval(utcEpoch(2026, 11, 28, 12, 0)))

    // Seed an imported WHOOP row that must remain untouched after Coach writes.
    let importedRow = JournalEntry(day: day, question: "Did you drink any alcohol?", answeredYes: false,
                                   notes: "imported-csv", numericValue: nil)
    _ = try await store.upsertJournal([importedRow], deviceId: "my-whoop")

    let coach = await MainActor.run { CoreCoachData(reader: reader, settings: settings, now: anchor) }

    await coach.saveJournalAnswer(day: day, question: "Did you drink any alcohol?", answeredYes: true,
                                  notes: "coach-logged")
    await coach.saveJournalNumeric(day: day, question: "Magnesium", value: 400.0, notes: "glycinate")
    // Invalid inputs are ignored safely without writing rows.
    await coach.saveJournalAnswer(day: "", question: "Ignored", answeredYes: true, notes: nil)
    await coach.saveJournalAnswer(day: day, question: "   ", answeredYes: true, notes: nil)
    await coach.saveJournalNumeric(day: day, question: "NaN Check", value: .nan, notes: nil)

    let nativeRows = try await store.journalEntries(deviceId: JournalRead.nativeSource, from: day, to: day)
    try expectEqual(nativeRows.count, 2, "Coach wrote exactly 2 rows under noop-journal")

    guard let nativeAlcohol = nativeRows.first(where: { $0.question == "Did you drink any alcohol?" }) else {
        throw CheckFailure(message: "Missing Coach boolean journal row under noop-journal")
    }
    try expectEqual(nativeAlcohol.answeredYes, true, "Coach boolean answer persisted as yes")
    try expectEqual(nativeAlcohol.notes, "coach-logged", "Coach boolean notes persisted")
    try expect(nativeAlcohol.numericValue == nil, "Coach boolean row keeps numericValue nil")

    guard let nativeMag = nativeRows.first(where: { $0.question == "Magnesium" }) else {
        throw CheckFailure(message: "Missing Coach numeric journal row under noop-journal")
    }
    try expectEqual(nativeMag.answeredYes, true, "Coach numeric row sets answeredYes=true")
    try expectClose(nativeMag.numericValue ?? -1, 400.0, "Coach numericValue persisted")
    try expectEqual(nativeMag.notes, "glycinate", "Coach numeric notes persisted")

    // Imported my-whoop row must remain completely intact!
    let importedAfter = try await store.journalEntries(deviceId: "my-whoop", from: day, to: day)
    try expectEqual(importedAfter, [importedRow], "Imported my-whoop row untouched by Coach writes")

    // Merged read through Coach resolves native override on collision + includes numeric entry.
    let merged = await coach.journalEntries(days: 7)
    try expectEqual(merged.first(where: { $0.question == "Did you drink any alcohol?" })?.answeredYes, true,
                    "Merged read surfaces native Coach answer over imported row")
    try expectClose(merged.first(where: { $0.question == "Magnesium" })?.numericValue ?? -1, 400.0,
                    "Merged read surfaces Coach numeric row")
}

// MARK: - 38. RC-H6.1A Backstop Background Policy, Scoped CoreSql Revision & Owed/Foreground Coalescing

@MainActor
private func testRcH61aBackstopPolicyScopedSqlAndCoalescing() async throws {
    CoreAnalysis.Background.resetForTesting(background: true)
    defer { CoreAnalysis.Background.resetForTesting(background: true) }

    let profile = CoreAnalysis.Profile(age: 40, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0)
    func makeSettings(afterOffload: Bool = false, backstop: Bool = false, rawMutation: Bool = false) -> CoreAnalysis.Settings {
        var s = CoreAnalysis.Settings.standard
        s.afterOffload = afterOffload
        s.backstop = backstop
        s.rawMutation = rawMutation
        return s
    }

    // 1. CoreAnalysis.applyExtras parses & resets `backstop`, and Background.admit defers backgrounded backstop ticks
    var parsedSettings = CoreAnalysis.Settings.standard
    var parsedProfile = profile
    CoreAnalysis.applyExtras(#"{"backstop":true,"analysisCause":"rawMutation"}"#, to: &parsedSettings, profile: &parsedProfile)
    try expectEqual(parsedSettings.backstop, true, "applyExtras parses backstop=true")
    try expectEqual(parsedSettings.rawMutation, true, "applyExtras parses rawMutation alongside backstop")
    CoreAnalysis.applyExtras("{}", to: &parsedSettings, profile: &parsedProfile)
    try expectEqual(parsedSettings.backstop, false, "absent backstop key resets backstop=false")

    _ = CoreAnalysis.PassLog.drain()
    let backstopReq = AnalysisRuns.Request(
        profile: profile,
        settings: makeSettings(backstop: true, rawMutation: true),
        deviceId: "my-whoop"
    )
    try expectEqual(CoreAnalysis.Background.admit(backstopReq), false,
                    "backgrounded backstop tick must defer via RescoreBackgroundPolicy(isRealUpdate: false)")
    let backstopLog = CoreAnalysis.PassLog.drain()
    try expect(backstopLog.contains { $0.hasPrefix("re-score: deferred (backstop)") && $0.contains("backstop tick") },
               "backstop deferral logs reason: \(backstopLog)")
    try expect(CoreAnalysis.Background.set(background: false) == nil,
               "deferred idle backstop tick must not fabricate an owed pass")

    // Foreground backstop tick is admitted.
    try expectEqual(CoreAnalysis.Background.admit(backstopReq), true,
                    "foreground backstop tick is admitted")

    // Existing owed post-offload pass is preserved when a background backstop tick later defers.
    _ = CoreAnalysis.Background.set(background: true)
    let started = Date()
    CoreAnalysis.Background.passWillWork(now: started)
    let offloadReq = AnalysisRuns.Request(profile: profile, settings: makeSettings(afterOffload: true), deviceId: "my-whoop")
    try expectEqual(CoreAnalysis.Background.admit(offloadReq, now: started.addingTimeInterval(60)), false,
                    "spaced post-offload pass defers and records owed")
    try expectEqual(CoreAnalysis.Background.admit(backstopReq, now: started.addingTimeInterval(120)), false,
                    "subsequent backstop tick defers")
    let preservedOwed = CoreAnalysis.Background.set(background: false)
    try expectEqual(preservedOwed?.settings.afterOffload, true,
                    "deferred backstop tick must preserve existing owed afterOffload pass")
    try expectEqual(preservedOwed?.settings.backstop, false,
                    "preserved owed pass remains afterOffload, not backstop")
    _ = CoreAnalysis.PassLog.drain()

    // 2. CoreSql.exec scoped invalidation: non-scoring tables never bump analysisDeviceRevision;
    //    per-day hrSample INSERT stamps only that UTC day; UPDATE hrSample / sleepSession / scoring metricSeries bump deviceRevision.
    let tmpDir = FileManager.default.temporaryDirectory
        .appendingPathComponent("noop-rc-h6-1a-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer {
        ShadowSession.stop()
        try? FileManager.default.removeItem(at: tmpDir)
    }
    let dbPath = tmpDir.appendingPathComponent("rc-h6-1a.sqlite").path
    try expectEqual(ShadowSession.start(path: dbPath, deviceId: "my-whoop"), 0, "ShadowSession.start for RC-H6.1A")
    guard let (store, _) = ShadowSession.storeAndPath else {
        throw CheckFailure(message: "ShadowSession store missing for RC-H6.1A")
    }
    try await store.upsertDevice(id: "my-whoop", mac: "AA:BB:CC:DD:EE:FF", name: "WHOOP")
    let dayOld = utcEpoch(2026, 11, 20, 12, 0)
    let dayRecent = utcEpoch(2026, 11, 28, 12, 0)
    try await store.insert(Streams(hr: [
        HRSample(ts: dayOld, bpm: 64),
        HRSample(ts: dayRecent, bpm: 68),
    ]), deviceId: "my-whoop", clock: .strapClockRaw)

    func runSql(_ sql: String, args: [Any]) async throws {
        let payload: [String: Any] = ["statements": [["sql": sql, "args": args]]]
        let data = try JSONSerialization.data(withJSONObject: payload)
        let raw = await CoreCall.run("sql.exec", String(decoding: data, as: UTF8.self))
        let obj = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]
        try expect(obj?["error"] == nil, "sql.exec failed for \(sql): \(raw)")
        let changes = (obj?["changes"] as? [NSNumber])?.map(\.intValue) ?? []
        try expect(changes.first ?? 0 > 0, "sql.exec expected >0 changes for \(sql): \(raw)")
    }

    let rev0Old = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayOld, to: dayOld)
    let rev0Recent = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayRecent, to: dayRecent)
    let seq0 = try await store.sensorWriteSeq()

    // Non-scoring writes: battery, device, pairedDevice, journal, liveSession, labMarker, coachMessage, non-scoring metricSeries.
    try await runSql(
        "INSERT OR IGNORE INTO `battery` (`deviceId`, `ts`, `soc`, `mv`, `charging`, `synced`, `source`, `normalizedPct`) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        args: ["my-whoop", dayRecent + 60, 82, 4050, 0, 0, "std_2a19", 82.0]
    )
    try await runSql(
        "INSERT OR REPLACE INTO `device` (`id`, `mac`, `name`, `firstSeen`, `lastSeen`) VALUES (?, ?, ?, ?, ?)",
        args: ["my-whoop", "AA:BB:CC:DD:EE:FF", "WHOOP 5", dayOld, dayRecent + 120]
    )
    try await runSql(
        "INSERT OR REPLACE INTO `pairedDevice` (`id`, `brand`, `model`, `nickname`, `peripheralId`, `sourceKind`, `capabilities`, `status`, `addedAt`, `lastSeenAt`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        args: ["my-whoop", "WHOOP", "5.0", "Band", "periph-1", "liveBLE", "hr", "active", dayOld, dayRecent + 120]
    )
    try await runSql(
        "INSERT INTO `journal` (`deviceId`, `day`, `question`, `answeredYes`, `notes`, `numericValue`) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(`deviceId`, `day`, `question`) DO UPDATE SET `answeredYes` = excluded.`answeredYes`",
        args: ["noop-journal", "2026-11-28", "Hydrated?", 1, "yes", NSNull()]
    )
    try await runSql(
        "INSERT INTO `liveSession` (`deviceId`, `startTs`, `endTs`, `chargeAtStart`, `floorBpm`, `ceilingBpm`, `inBandSec`, `belowSec`, `aboveSec`, `pushCount`, `easeCount`, `hrSource`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        args: ["my-whoop", dayRecent, dayRecent + 600, 75.0, 120.0, 150.0, 500.0, 50.0, 50.0, 1, 0, "strap"]
    )
    try await runSql(
        "INSERT OR REPLACE INTO `labMarker` (`id`, `deviceId`, `markerKey`, `category`, `day`, `takenAt`, `value`, `valueText`, `unit`, `source`, `note`, `referenceText`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        args: ["lab-1", "my-whoop", "ferritin", "blood", "2026-11-28", dayRecent, 80.0, "80", "ng/mL", "manual", "", ""]
    )
    try await runSql(
        "INSERT OR REPLACE INTO `coachMessage` (`id`, `role`, `text`, `provider`, `createdAt`, `orderIndex`) VALUES (?, ?, ?, ?, ?, ?)",
        args: ["msg-1", "user", "hello", "local", dayRecent, 1]
    )
    try await runSql(
        "INSERT INTO `metricSeries` (`deviceId`, `day`, `key`, `value`) VALUES (?, ?, ?, ?) ON CONFLICT(`deviceId`, `day`, `key`) DO UPDATE SET `value` = excluded.`value`",
        args: ["health-connect", "2026-11-28", "water_ml", 2000.0]
    )

    let revAfterNonScoringOld = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayOld, to: dayOld)
    let revAfterNonScoringRecent = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayRecent, to: dayRecent)
    let seqAfterNonScoring = try await store.sensorWriteSeq()
    try expectEqual(revAfterNonScoringOld, rev0Old, "non-scoring CoreSql writes must not bump old day inputRevision or deviceRevision")
    try expectEqual(revAfterNonScoringRecent, rev0Recent, "non-scoring CoreSql writes must not bump recent day inputRevision or deviceRevision")
    try expectEqual(seqAfterNonScoring, seq0, "non-scoring CoreSql writes must not bump sensorWriteSeq")

    // Per-day hrSample INSERT stamps ONLY the touched UTC day without bumping deviceRevision (keeps past 20/59 days cached).
    try await runSql(
        "INSERT INTO `hrSample` (`deviceId`, `ts`, `bpm`, `synced`, `ts_source`, `recv_ms`) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(`deviceId`, `ts`) DO NOTHING",
        args: ["my-whoop", dayRecent + 300, 74, 0, "phone-receipt", (dayRecent + 300) * 1000]
    )
    let revAfterHrInsertOld = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayOld, to: dayOld)
    let revAfterHrInsertRecent = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayRecent, to: dayRecent)
    try expectEqual(revAfterHrInsertOld.deviceRevision, rev0Old.deviceRevision, "per-day hrSample INSERT must not bump deviceRevision")
    try expectEqual(revAfterHrInsertOld.inputRevision, rev0Old.inputRevision, "per-day hrSample INSERT must leave distant day inputRevision untouched")
    try expect(revAfterHrInsertRecent.inputRevision > rev0Recent.inputRevision, "per-day hrSample INSERT must bump touched day inputRevision")

    // UPDATE hrSample bumps analysisDeviceRevision conservatively.
    try await runSql(
        "UPDATE `hrSample` SET `bpm` = ? WHERE `deviceId` = ? AND `ts` = ?",
        args: [76, "my-whoop", dayRecent + 300]
    )
    let revAfterHrUpdate = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayOld, to: dayOld)
    try expect(revAfterHrUpdate.deviceRevision > revAfterHrInsertOld.deviceRevision,
               "UPDATE hrSample via CoreSql.exec must bump analysisDeviceRevision")

    // sleepSession write bumps analysisDeviceRevision.
    try await runSql(
        "INSERT INTO `sleepSession` (`deviceId`, `startTs`, `endTs`, `efficiency`, `restingHr`, `avgHrv`, `stagesJSON`, `userEdited`, `startTsAdjusted`, `motionJSON`, `sleepStateJSON`, `stagingSparse`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        args: ["my-whoop-noop", dayRecent - 8 * 3600, dayRecent - 3600, 92.0, 52, 65.0, NSNull(), 1, NSNull(), NSNull(), NSNull(), 0]
    )
    let revAfterSleep = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayOld, to: dayOld)
    try expect(revAfterSleep.deviceRevision > revAfterHrUpdate.deviceRevision,
               "sleepSession write via CoreSql.exec must bump analysisDeviceRevision")

    // Scoring metricSeries keys ("vo2max", "body_fat") bump analysisDeviceRevision.
    try await runSql(
        "INSERT INTO `metricSeries` (`deviceId`, `day`, `key`, `value`) VALUES (?, ?, ?, ?) ON CONFLICT(`deviceId`, `day`, `key`) DO UPDATE SET `value` = excluded.`value`",
        args: ["health-connect", "2026-11-28", "vo2max", 48.5]
    )
    let revAfterScoringMetric = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayOld, to: dayOld)
    try expect(revAfterScoringMetric.deviceRevision > revAfterSleep.deviceRevision,
               "scoring metricSeries key (vo2max) must bump analysisDeviceRevision")

    try await runSql(
        "INSERT INTO `metricSeries` (`deviceId`, `day`, `key`, `value`) VALUES (?, ?, ?, ?) ON CONFLICT(`deviceId`, `day`, `key`) DO UPDATE SET `value` = excluded.`value`",
        args: ["health-connect", "2026-11-28", "body_fat", 16.4]
    )
    let revAfterBodyFat = try await store.analysisInputRevision(deviceId: "my-whoop", from: dayOld, to: dayOld)
    try expect(revAfterBodyFat.deviceRevision > revAfterScoringMetric.deviceRevision,
               "scoring metricSeries key (body_fat) must bump analysisDeviceRevision")

    // 3. AnalysisRuns coalesces an owed pass (completions.isEmpty, afterOffload=true) with an incoming foreground pass
    //    (non-empty completion, backstop=true or full), running ONCE and invoking all completions cleanly.
    do {
        final class Held: @unchecked Sendable { var value = true }
        final class CompletionLog: @unchecked Sendable {
            let lock = NSLock()
            var values: [Bool] = []
            func append(_ v: Bool) { lock.withLock { values.append(v) } }
            var snapshot: [Bool] { lock.withLock { values } }
        }
        let holding = Held()
        var ran: [AnalysisRuns.Request] = []
        let runs = AnalysisRuns(hold: { holding.value }, pollStep: .milliseconds(5)) { req in
            ran.append(req)
            req.completions.forEach { $0(true) }
        }

        // 3a. owed (afterOffload=true, completions=[]) + foreground wake (backstop=true, rawMutation=true, completions=[cb])
        let log1 = CompletionLog()
        runs.request(AnalysisRuns.Request(
            profile: profile,
            settings: makeSettings(afterOffload: true, rawMutation: true),
            deviceId: "my-whoop"
        ))
        runs.request(AnalysisRuns.Request(
            profile: profile,
            settings: makeSettings(backstop: true, rawMutation: true),
            deviceId: "my-whoop",
            completions: [{ log1.append($0) }]
        ))
        holding.value = false
        await runs.settled()
        try expectEqual(ran.count, 1, "owed + foreground backstop wake must coalesce into 1 pass")
        try expectEqual(ran[0].settings.afterOffload, true, "coalesced owed+backstop stays afterOffload")
        try expectEqual(ran[0].settings.backstop, false, "coalesced owed+backstop promotes backstop to afterOffload")
        try expectEqual(ran[0].settings.rawMutation, false, "coalesced owed+backstop does not force non-skipping rawMutation")
        try expectEqual(log1.snapshot, [true], "coalesced foreground wake completion invoked exactly once")

        // 3b. owed (afterOffload=true, completions=[]) + foreground full pass (completions=[cb2], days=30)
        ran = []
        holding.value = true
        let log2 = CompletionLog()
        runs.request(AnalysisRuns.Request(
            profile: profile,
            settings: makeSettings(afterOffload: true),
            deviceId: "my-whoop",
            days: 21
        ))
        runs.request(AnalysisRuns.Request(
            profile: profile,
            settings: makeSettings(afterOffload: false, backstop: false, rawMutation: false),
            deviceId: "my-whoop",
            days: 30,
            completions: [{ log2.append($0) }]
        ))
        holding.value = false
        await runs.settled()
        try expectEqual(ran.count, 1, "owed + foreground full pass must coalesce into 1 pass")
        try expectEqual(ran[0].settings.afterOffload, false, "coalesced owed+full stays full")
        try expectEqual(ran[0].settings.backstop, false, "coalesced owed+full clears backstop")
        try expectEqual(ran[0].days, 30, "coalesced request keeps max days window")
        try expectEqual(log2.snapshot, [true], "coalesced full pass completion invoked exactly once")

        // 3c. Two completion-less requests preserve latest-wins profile semantics (L1)
        ran = []
        holding.value = true
        let newerProfile = CoreAnalysis.Profile(age: 41, sex: "male", weightKg: 85, heightCm: 180, hrMaxOverride: 0)
        runs.request(AnalysisRuns.Request(
            profile: profile,
            settings: makeSettings(afterOffload: true),
            deviceId: "my-whoop"
        ))
        runs.request(AnalysisRuns.Request(
            profile: newerProfile,
            settings: makeSettings(afterOffload: true),
            deviceId: "my-whoop"
        ))
        holding.value = false
        await runs.settled()
        try expectEqual(ran.count, 1, "two completion-less requests coalesce into 1 pass")
        try expectEqual(ran[0].profile, newerProfile, "two completion-less requests keep latest profile")
    }

    // 4. analysis.rescoreAfterEdit serializes through ShadowSession's AnalysisRuns queue cleanly
    //    and foreground backstop=true skips cleanly when unchanged.
    let todayKey = StoreReader.localDayKey(Date())
    let yesterdayMidnight = Int(Calendar.current.startOfDay(for: Date().addingTimeInterval(-86_400)).timeIntervalSince1970)
    let yesterdayHr = (0..<(12 * 60)).map { HRSample(ts: yesterdayMidnight + 8 * 3_600 + $0 * 60, bpm: 68 + ($0 % 24)) }
    let nowSec = Int(Date().timeIntervalSince1970)
    let todayMidnight = Int(Calendar.current.startOfDay(for: Date()).timeIntervalSince1970)
    let todayStart = max(todayMidnight + 60, nowSec - 6 * 3_600)
    let todayHr = (0..<max(1, min(360, (nowSec - todayStart) / 60))).map {
        HRSample(ts: todayStart + $0 * 60, bpm: 70 + ($0 % 20))
    }
    try await store.insert(Streams(hr: yesterdayHr + todayHr), deviceId: "my-whoop", clock: .strapClockRaw)
    let editRescoreRaw = await CoreCall.run("analysis.rescoreAfterEdit", #"{"day":"\#(todayKey)","days":7}"#)
    let editRescoreObj = try JSONSerialization.jsonObject(with: Data(editRescoreRaw.utf8)) as? [String: Any]
    let witnessRaw = await CoreCall.run("analysis.witness", "{}")
    try expectEqual(editRescoreObj?["ok"] as? Bool, true, "queued analysis.rescoreAfterEdit returns ok=true (witness=\(witnessRaw))")
    try expectEqual(editRescoreObj?["day"] as? String, todayKey, "queued analysis.rescoreAfterEdit echoes day")

    // Unchanged foreground backstop tick is an instant no-op (force=false, skipIfUnchanged=true) and logs no cost line.
    _ = CoreAnalysis.PassLog.drain()
    _ = await CoreAnalysis.run(
        store: store,
        deviceId: "my-whoop",
        profile: profile,
        settings: makeSettings(backstop: true, rawMutation: true),
        days: 7
    )
    let unchangedBackstopLog = CoreAnalysis.PassLog.drain()
    try expect(!unchangedBackstopLog.contains { $0.hasPrefix("re-score: cost cpu=") },
               "unchanged foreground backstop tick must skip without running a full pass: \(unchangedBackstopLog)")
}

@MainActor
private func testRcH62aV2LatticeReuseAndRetainedDayCycleCache() async throws {
    HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
    defer {
        CoreAnalysis.resetRetainedEngineStatsForTesting()
        HostTimeZone.reset()
    }

    let tmpDir = FileManager.default.temporaryDirectory
        .appendingPathComponent("rc-h6-p2a-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmpDir) }

    let storeA = try await WhoopStore(path: tmpDir.appendingPathComponent("storeA.sqlite").path)
    let storeB = try await WhoopStore(path: tmpDir.appendingPathComponent("storeB.sqlite").path)
    let owner = "my-whoop"
    let profile = CoreAnalysis.Profile(age: 32, sex: "male", weightKg: 76, heightCm: 179, hrMaxOverride: 0)

    // Build 2 synthetic days with an awake afternoon + 7h overnight sleep + step counter ticks so both
    // SleepStagerV2 (with provenance sidecar) and DayCycleIntelligenceIntegration (cycles + loads) populate.
    let nowSec = Int(Date().timeIntervalSince1970)
    let todayMidnight = nowSec / 86_400 * 86_400
    let ydayMidnight = todayMidnight - 86_400
    let nightStart = ydayMidnight - 2 * 3_600  // 22:00 two evenings ago -> 05:00 yesterday
    let nightEnd = ydayMidnight + 5 * 3_600
    let awakeStart = ydayMidnight - 8 * 3_600  // 16:00 -> 22:00 awake lead-in
    let dayEnd = min(nowSec - 60, todayMidnight + 12 * 3_600)

    var hr: [HRSample] = []
    var rr: [RRInterval] = []
    var grav: [GravitySample] = []
    var steps: [StepSample] = []
    var stepCounter: UInt16 = 100
    for ts in stride(from: awakeStart, to: dayEnd, by: 15) {
        let inNight1 = ts >= nightStart && ts < nightEnd
        let inNight2 = ts >= (todayMidnight - 2 * 3_600) && ts < (todayMidnight + 5 * 3_600)
        let asleep = inNight1 || inNight2
        let phase = Double(ts % 5400) / 5400.0
        let bpm: Int
        let rrMs: Int
        let gx: Double
        if asleep {
            bpm = phase < 0.35 ? 52 : (phase < 0.7 ? 56 : 60)
            rrMs = phase < 0.35 ? 1080 + ((ts / 15) % 5) * 14 : 980 + ((ts / 15) % 4) * 18
            gx = 0.0005 * sin(Double(ts) / 600.0)
        } else {
            bpm = 78 + Int(10.0 * sin(Double(ts) / 300.0))
            rrMs = 760 + ((ts / 15) % 3) * 10
            gx = 0.22 * sin(Double(ts) / 20.0)
            stepCounter = stepCounter &+ 12
        }
        hr.append(HRSample(ts: ts, bpm: bpm))
        rr.append(RRInterval(ts: ts, rrMs: rrMs))
        grav.append(GravitySample(ts: ts, x: gx, y: 0.0, z: 1.0))
        if ts % 60 == 0 {
            steps.append(StepSample(ts: ts, counter: Int(stepCounter)))
        }
    }
    _ = try await storeA.insert(Streams(hr: hr, rr: rr, gravity: grav, steps: steps), deviceId: owner, clock: .strapClockRaw)
    _ = try await storeB.insert(Streams(hr: hr, rr: rr, gravity: grav, steps: steps), deviceId: owner, clock: .strapClockRaw)

    // 1. T2.1: Verify AnalyticsEngine.analyzeDay returns exact V2 StagedLattice matching SleepStagerV2.stageLattice,
    //    and that V2 staging runs ONLY ONCE per night across analyzeDay + SleepProvenanceBuilder!
    let ydayKey = AnalyticsEngine.dayString(ydayMidnight, offsetSec: 0)
    let winFrom = ydayMidnight - 30 * 3_600
    let winTo = ydayMidnight + 24 * 3_600
    let ydayHr = hr.filter { $0.ts >= winFrom && $0.ts <= winTo }
    let ydayRr = rr.filter { $0.ts >= winFrom && $0.ts <= winTo }
    let ydayGrav = grav.filter { $0.ts >= winFrom && $0.ts <= winTo }
    let ydaySteps = steps.filter { $0.ts >= winFrom && $0.ts <= winTo }
    let userProfile = UserProfile(weightKg: 76, heightCm: 179, age: 32, sex: "male")

    SleepStagerV2.resetUncachedEvaluationsForTesting()
    let dayResV2 = AnalyticsEngine.analyzeDay(
        day: ydayKey, hr: ydayHr, rr: ydayRr, gravity: ydayGrav, steps: ydaySteps,
        profile: userProfile, tzOffsetSeconds: 0, useSleepStagerV2: true, method: .v2
    )
    let evalsAfterAnalyzeDay = SleepStagerV2.uncachedEvaluationsForTesting
    try expect(!dayResV2.sleepSessions.isEmpty, "T2.1 fixture must detect at least one sleep session")
    let firstSession = dayResV2.sleepSessions[0]
    guard let returnedLat = dayResV2.sessionV2Lattices[firstSession.start] else {
        throw CheckFailure(message: "T2.1 DayResult.sessionV2Lattices must carry precomputed V2 lattice")
    }
    let directLat = SleepStagerV2.stageLattice(
        start: firstSession.start, end: firstSession.end,
        grav: ydayGrav, hr: ydayHr, rr: ydayRr
    )
    try expectEqual(returnedLat, directLat, "T2.1 precomputed V2 lattice must be value-identical to direct stageLattice")
    try expectEqual(SleepStagerV2.uncachedEvaluationsForTesting, evalsAfterAnalyzeDay,
                    "T2.1 direct stageLattice on same session must hit V2 cache without re-running staging")

    // Verify full DailyAnalysis pass (via CoreAnalysis.run) reuses precomputed V2 lattices in SleepProvenanceBuilder
    // with ZERO fallback stageLattice invocations across all detected nights!
    let freshStore = try await WhoopStore(path: tmpDir.appendingPathComponent("freshV2.sqlite").path)
    // Shift timestamps by +7s so SleepStagerV2's memo cache is guaranteed cold for this night.
    let shiftedHr = ydayHr.map { HRSample(ts: $0.ts + 7, bpm: $0.bpm) }
    let shiftedRr = ydayRr.map { RRInterval(ts: $0.ts + 7, rrMs: $0.rrMs) }
    let shiftedGrav = ydayGrav.map { GravitySample(ts: $0.ts + 7, x: $0.x, y: $0.y, z: $0.z) }
    _ = try await freshStore.insert(Streams(hr: shiftedHr, rr: shiftedRr, gravity: shiftedGrav), deviceId: owner, clock: .strapClockRaw)
    var v3Settings = CoreAnalysis.Settings.standard
    v3Settings.sleepStagerMethod = .v3
    v3Settings.dayCycleMode = "sleepOnset"
    DailyAnalysis.resetSleepProvenanceLatticeReuseForTesting()
    CoreAnalysis.resetRetainedEngineStatsForTesting()
    _ = await CoreAnalysis.run(store: freshStore, deviceId: owner, profile: profile, settings: v3Settings, days: 3)
    let provReuse = DailyAnalysis.sleepProvenanceLatticeReuseForTesting()
    let freshSessions = try await freshStore.sleepSessions(deviceId: owner + "-noop", from: winFrom, to: winTo + 86_400, limit: 10)
    try expect(!freshSessions.isEmpty, "T2.1 fresh pass must persist sleep sessions")
    try expect(provReuse.reused >= freshSessions.count,
               "T2.1 SleepProvenanceBuilder must reuse precomputed V2 lattices (reused=\(provReuse.reused), sessions=\(freshSessions.count))")
    try expectEqual(provReuse.fallbacks, 0,
                    "T2.1 SleepProvenanceBuilder must not run fallback V2 stageLattice on unmasked nights")
    let sidecarKey = "sleep.epochs.v1:\(owner)-noop:\(freshSessions[0].startTs)"
    guard let sidecarText = try freshStore.getThrowing(sidecarKey),
          let stagesJSON = freshSessions[0].stagesJSON,
          SleepEpochSidecar.decode(sidecarText, expectingStagesJSON: stagesJSON) != nil else {
        throw CheckFailure(message: "T2.1 sleep provenance sidecar must still be persisted and valid")
    }

    // 2. T2.2: Verify retained DailyAnalysis + DayCycleIntelligenceIntegration cache reuse across passes
    //    and clean invalidation on settings / profile / device / store / full-pass changes.
    CoreAnalysis.resetRetainedEngineStatsForTesting()
    func makeOnsetSettings(
        dayCycleMode: String? = "sleepOnset",
        method: SleepStager.Method = .v3,
        effortStrengthBonus: Bool = false,
        rawMutation: Bool = false,
        afterOffload: Bool = false
    ) -> CoreAnalysis.Settings {
        var s = CoreAnalysis.Settings.standard
        s.dayCycleMode = dayCycleMode
        s.sleepStagerMethod = method
        s.effortStrengthBonus = effortStrengthBonus
        s.rawMutation = rawMutation
        s.afterOffload = afterOffload
        return s
    }

    // Pass 1: cold miss -> creates DailyAnalysis and warms DayCycleIntelligenceIntegration cache.
    _ = await CoreAnalysis.run(store: storeA, deviceId: owner, profile: profile,
                               settings: makeOnsetSettings(rawMutation: true), days: 3)
    let stats1 = await CoreAnalysis.retainedEngineStats()
    try expectEqual(stats1.lastPassReusedEngine, false, "T2.2 pass 1 must be a cold engine create")
    try expectEqual(stats1.missCount, 1, "T2.2 pass 1 missCount")
    try expectEqual(stats1.hitCount, 0, "T2.2 pass 1 hitCount")
    try expect((stats1.dayCycleStats?.cycleEntries ?? 0) > 0,
               "T2.2 pass 1 must populate DayCycleIntelligenceIntegration cycle cache")

    // Pass 2 & Pass 3: consecutive rawMutation passes with identical store/device/profile/settings ->
    // REUSE retained DailyAnalysis engine & hit DayCycleIntelligenceIntegration's cycle cache!
    // (Pass 2 transitions dayWitness from Pass 1's pre-cycle calendar steps to the persisted onset-cycle steps;
    // Pass 3 is pure steady-state and hits cache.cycles directly without re-scanning stepSamplesPage.)
    _ = await CoreAnalysis.run(store: storeA, deviceId: owner, profile: profile,
                               settings: makeOnsetSettings(rawMutation: true), days: 3)
    let stats2 = await CoreAnalysis.retainedEngineStats()
    try expectEqual(stats2.lastPassReusedEngine, true, "T2.2 pass 2 must reuse retained DailyAnalysis engine")
    try expectEqual(stats2.hitCount, 1, "T2.2 pass 2 hitCount")
    try expectEqual(stats2.missCount, 1, "T2.2 pass 2 missCount unchanged")

    _ = await CoreAnalysis.run(store: storeA, deviceId: owner, profile: profile,
                               settings: makeOnsetSettings(rawMutation: true), days: 3)
    let stats3 = await CoreAnalysis.retainedEngineStats()
    try expectEqual(stats3.lastPassReusedEngine, true, "T2.2 pass 3 must reuse retained DailyAnalysis engine")
    try expectEqual(stats3.hitCount, 2, "T2.2 pass 3 hitCount")
    try expect((stats3.dayCycleStats?.cycleHits ?? 0) > 0,
               "T2.2 pass 3 must hit DayCycleIntelligenceIntegration cycle cache across passes (stats=\(String(describing: stats3.dayCycleStats)))")

    // Invalidation 1: dayCycleMode change
    _ = await CoreAnalysis.run(store: storeA, deviceId: owner, profile: profile,
                               settings: makeOnsetSettings(dayCycleMode: "midnight", rawMutation: true), days: 3)
    let statsMode = await CoreAnalysis.retainedEngineStats()
    try expectEqual(statsMode.lastPassReusedEngine, false, "T2.2 dayCycleMode change must invalidate retained engine")
    try expectEqual(statsMode.invalidationCount, 1, "T2.2 invalidationCount after dayCycleMode change")

    // Invalidation 2: sleepStagerMethod change
    _ = await CoreAnalysis.run(store: storeA, deviceId: owner, profile: profile,
                               settings: makeOnsetSettings(dayCycleMode: "midnight", method: .v2, rawMutation: true), days: 3)
    let statsMethod = await CoreAnalysis.retainedEngineStats()
    try expectEqual(statsMethod.lastPassReusedEngine, false, "T2.2 sleepStagerMethod change must invalidate retained engine")
    try expectEqual(statsMethod.invalidationCount, 2, "T2.2 invalidationCount after sleepStagerMethod change")

    // Invalidation 3: effortStrengthBonus change
    _ = await CoreAnalysis.run(store: storeA, deviceId: owner, profile: profile,
                               settings: makeOnsetSettings(dayCycleMode: "midnight", method: .v2, effortStrengthBonus: true, rawMutation: true), days: 3)
    let statsBonus = await CoreAnalysis.retainedEngineStats()
    try expectEqual(statsBonus.lastPassReusedEngine, false, "T2.2 effortStrengthBonus change must invalidate retained engine")
    try expectEqual(statsBonus.invalidationCount, 3, "T2.2 invalidationCount after effortStrengthBonus change")

    // Invalidation 4: profile change
    var heavierProfile = profile
    heavierProfile.weightKg = 84
    _ = await CoreAnalysis.run(store: storeA, deviceId: owner, profile: heavierProfile,
                               settings: makeOnsetSettings(dayCycleMode: "midnight", method: .v2, effortStrengthBonus: true, rawMutation: true), days: 3)
    let statsProfile = await CoreAnalysis.retainedEngineStats()
    try expectEqual(statsProfile.lastPassReusedEngine, false, "T2.2 profile change must invalidate retained engine")
    try expectEqual(statsProfile.invalidationCount, 4, "T2.2 invalidationCount after profile change")

    // Invalidation 5: full = true forced pass (no rawMutation/afterOffload/backstop/historyRescore)
    _ = await CoreAnalysis.run(store: storeA, deviceId: owner, profile: heavierProfile,
                               settings: makeOnsetSettings(dayCycleMode: "midnight", method: .v2, effortStrengthBonus: true, rawMutation: false, afterOffload: false), days: 3)
    let statsFull = await CoreAnalysis.retainedEngineStats()
    try expectEqual(statsFull.lastPassReusedEngine, false, "T2.2 full=true forced pass must invalidate retained engine")
    try expectEqual(statsFull.invalidationCount, 5, "T2.2 invalidationCount after full=true pass")

    // Invalidation 6: deviceId change
    _ = await CoreAnalysis.run(store: storeA, deviceId: "whoop-other", profile: heavierProfile,
                               settings: makeOnsetSettings(dayCycleMode: "midnight", method: .v2, effortStrengthBonus: true, rawMutation: true), days: 3)
    let statsDevice = await CoreAnalysis.retainedEngineStats()
    try expectEqual(statsDevice.lastPassReusedEngine, false, "T2.2 deviceId change must invalidate retained engine")
    try expectEqual(statsDevice.invalidationCount, 6, "T2.2 invalidationCount after deviceId change")

    // Invalidation 7: store identity change
    _ = await CoreAnalysis.run(store: storeB, deviceId: "whoop-other", profile: heavierProfile,
                               settings: makeOnsetSettings(dayCycleMode: "midnight", method: .v2, effortStrengthBonus: true, rawMutation: true), days: 3)
    let statsStore = await CoreAnalysis.retainedEngineStats()
    try expectEqual(statsStore.lastPassReusedEngine, false, "T2.2 store identity change must invalidate retained engine")
    try expectEqual(statsStore.invalidationCount, 7, "T2.2 invalidationCount after store identity change")
}

private func testRcH62cChunkedBackupHabitualWindowAndRrParity() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rc-h6-p2c-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }

    // 1. Chunked BackupSnapshot (small pagesPerStep forces multi-step copy) produces a byte-clean DB + goal payload.
    let srcPath = dir.appendingPathComponent("src.sqlite").path
    let store = try await WhoopStore(path: srcPath)
    _ = try await CoreDemo.seedIfEmpty(store: store, deviceId: "my-whoop", now: demoNoonToday())
    let snapPath = dir.appendingPathComponent("chunked-snap.sqlite").path
    _ = try await store.writeBackupSnapshot(to: snapPath, pagesPerStep: 2, stepYieldMs: 1)
    try expectEqual(DatabaseIntegrity.quickCheckFailure(atPath: snapPath), nil,
                    "chunked writeBackupSnapshot must pass PRAGMA quick_check")
    let snapStore = try await WhoopStore(path: snapPath)
    let srcDays = try await store.dailyMetrics(deviceId: "my-whoop-noop", from: "0000-01-01", to: "9999-12-31")
    let snapDays = try await snapStore.dailyMetrics(deviceId: "my-whoop-noop", from: "0000-01-01", to: "9999-12-31")
    try expectEqual(snapDays, srcDays, "chunked snapshot preserves every daily metric row")

    // CoreBackup.export cleans up its uncompressed snapshot scratch directory immediately before returning.
    let exportScratch = dir.appendingPathComponent("export-scratch", isDirectory: true)
    try FileManager.default.createDirectory(at: exportScratch, withIntermediateDirectories: true)
    let bakPath = dir.appendingPathComponent("out.noopbak").path
    let exportResult = await CoreBackup.export(
        store: store, dbPath: srcPath, to: bakPath, scratch: exportScratch.path,
        appVersion: "13.0.0", appBuild: "1"
    )
    try expectEqual(exportResult, .done, "CoreBackup.export succeeds with chunked snapshot")
    let leftover = (try? FileManager.default.contentsOfDirectory(atPath: exportScratch.path)) ?? []
    try expect(leftover.isEmpty, "CoreBackup.export removes temporary snapshot dir immediately: \(leftover)")

    // Restore exercises chunked BackupArchive.snapshotLiveDatabase on an existing live WAL store.
    let targetPath = dir.appendingPathComponent("target.sqlite").path
    let targetStore = try await WhoopStore(path: targetPath)
    _ = try await targetStore.upsertDailyMetrics([
        DailyMetric(day: "2026-01-01", totalSleepMin: 390, efficiency: nil, deepMin: nil, remMin: nil,
                    lightMin: nil, disturbances: nil, restingHr: 51, avgHrv: 64, recovery: 74, strain: nil,
                    exerciseCount: nil)
    ], deviceId: "my-whoop")
    let restoreResult = CoreBackup.restore(from: bakPath, toDatabaseAt: targetPath, scratch: exportScratch.path)
    try expectEqual(restoreResult, .imported, "CoreBackup.restore succeeds with chunked rollback snapshot")

    let swapScratch = dir.appendingPathComponent("two-store-swap", isDirectory: true)
    try FileManager.default.createDirectory(at: swapScratch, withIntermediateDirectories: true)
    try Data("synthetic-journal".utf8).write(to: swapScratch.appendingPathComponent("prepare-dose-swap"))
    let swap = CoreBackup.restore(from: bakPath, toDatabaseAt: targetPath, scratch: swapScratch.path)
    try expectEqual(swap, .imported, "prepared two-store restore succeeds")
    let candidate = swapScratch.appendingPathComponent("prepared-core.sqlite")
    try expect(FileManager.default.fileExists(atPath: candidate.path), "cold recovery retains a complete native replacement")
    try expectEqual(DatabaseIntegrity.quickCheckFailure(atPath: candidate.path), nil, "prepared recovery copy passes quick_check")
    let candidateStore = try await WhoopStore(path: candidate.path)
    let candidateDays = try await candidateStore.dailyMetrics(deviceId: "my-whoop-noop", from: "0000-01-01", to: "9999-12-31")
    try expectEqual(candidateDays, srcDays, "cold recovery preserves the archived native rows")

    // 1b. Bounded SQLITE_BUSY/SQLITE_LOCKED retry cap in BackupArchive.snapshotLiveDatabase (H1).
    let lockedSrcURL = dir.appendingPathComponent("locked-src.sqlite")
    let lockedDstURL = dir.appendingPathComponent("locked-dst.sqlite")
    var lockHandle: OpaquePointer?
    try expectEqual(sqlite3_open_v2(lockedSrcURL.path, &lockHandle, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil),
                    SQLITE_OK, "open source DB for exclusive lock test")
    defer { if let h = lockHandle { sqlite3_close(h) } }
    try expectEqual(sqlite3_exec(lockHandle, "PRAGMA journal_mode=DELETE; CREATE TABLE t(x INTEGER); INSERT INTO t VALUES (1);", nil, nil, nil),
                    SQLITE_OK, "seed rollback-mode source DB")
    try expectEqual(sqlite3_exec(lockHandle, "BEGIN EXCLUSIVE; INSERT INTO t VALUES (2);", nil, nil, nil),
                    SQLITE_OK, "acquire exclusive lock on source DB")
    let lockStart = Date()
    var caughtBusyError: NSError?
    do {
        try BackupArchive.snapshotLiveDatabase(from: lockedSrcURL, to: lockedDstURL,
                                               maxConsecutiveBusySteps: 5, stepYieldMs: 1)
    } catch let err as NSError {
        caughtBusyError = err
    }
    let lockElapsed = Date().timeIntervalSince(lockStart)
    try expectEqual(caughtBusyError?.domain, "BackupArchive", "bounded busy abort throws BackupArchive error")
    try expectEqual(caughtBusyError?.code, 4, "bounded busy abort throws failure code 4")
    try expect(caughtBusyError?.localizedDescription.contains("5 consecutive retries") == true,
               "error message reports bounded retry cap: \(caughtBusyError?.localizedDescription ?? "nil")")
    try expect(lockElapsed < 2.0, "bounded retry cap exits quickly without hanging (\(lockElapsed)s)")
    try expectEqual(sqlite3_exec(lockHandle, "COMMIT;", nil, nil, nil), SQLITE_OK, "release exclusive lock")
    try? FileManager.default.removeItem(at: lockedDstURL)
    try BackupArchive.snapshotLiveDatabase(from: lockedSrcURL, to: lockedDstURL,
                                           maxConsecutiveBusySteps: 5, stepYieldMs: 1)
    try expectEqual(DatabaseIntegrity.quickCheckFailure(atPath: lockedDstURL.path), nil,
                    "snapshot succeeds cleanly once exclusive lock is released")

    // 2. V18AuxCodec.unpackStrict matches pack(unpack(blob)) == blob without re-packing.
    let validAux = V18AuxSample(ts: 1_750_000_000, hrQualityFlags: 0x08, opticalBaselineA: 42, opticalBaselineB: 99)
    let validBlob = V18AuxCodec.pack(validAux)
    try expectEqual(V18AuxCodec.unpackStrict(validBlob, ts: 1_750_000_000), validAux,
                    "unpackStrict decodes canonical v2 blob identically")
    try expectEqual(V18AuxCodec.unpackStrict(Data(), ts: 5), V18AuxSample(ts: 5),
                    "unpackStrict preserves empty Data semantics")
    try expect(V18AuxCodec.unpackStrict(Data([2, 8, 16, 0, 0, 0]), ts: 5) == nil,
               "unpackStrict rejects truncated v2 payload")
    try expect(V18AuxCodec.unpackStrict(Data([1, 8, 0, 0, 0, 0]), ts: 5) == nil,
               "unpackStrict rejects v1 payload")
    try expect(V18AuxCodec.unpackStrict(Data([2, 0, 0, 0, 0]), ts: 5) == nil,
               "unpackStrict rejects zero-bitmap header")
    try expect(V18AuxCodec.unpackStrict(validBlob + Data([0xFF]), ts: 5) == nil,
               "unpackStrict rejects trailing bytes")

    // 3. Bounded 90-day habitualMidsleepSec window & EXISTS-backed gap detection in CoreRead.nights/naps.
    try expectEqual(CoreRead.habitualMidsleepWindowDays, 90, "habitualMidsleepSec bounded to 90 days")
    let sleepStore = try await WhoopStore(path: dir.appendingPathComponent("sleep.sqlite").path)
    let devId = "whoop-p2c"
    let compId = devId + "-noop"
    let anchorDay = 1_760_000_000 - (1_760_000_000 % 86_400) // UTC midnight
    var sessions: [CachedSleepSession] = []
    // 20 old nights (> 130 days before anchor) with midsleep 02:00 (22:00..06:00) — would outvote
    // recent nights under the old 4000-day window, but are excluded by the 90-day rolling window.
    for d in 130..<150 {
        let dayStart = anchorDay - d * 86_400
        let s = dayStart - 2 * 3600, e = dayStart + 6 * 3600
        sessions.append(CachedSleepSession(
            startTs: s, endTs: e,
            efficiency: 0.95, restingHr: 50, avgHrv: 70,
            stagesJSON: AnalyticsEngine.encodeStages([StageSegment(start: s, end: e, stage: "light")])
        ))
    }
    // 15 recent nights (>= habitualMinDays=14, within 90 days) with midsleep 12:00 (08:00..16:00).
    for d in 5..<20 {
        let dayStart = anchorDay - d * 86_400
        let s = dayStart + 8 * 3600, e = dayStart + 16 * 3600
        sessions.append(CachedSleepSession(
            startTs: s, endTs: e,
            efficiency: 0.95, restingHr: 50, avgHrv: 70,
            stagesJSON: AnalyticsEngine.encodeStages([StageSegment(start: s, end: e, stage: "light")])
        ))
    }
    // Target day: two equal 3h blocks separated by 6.5h (never merge) — 01:00..04:00 (midsleep 02:30)
    // and 10:30..13:30 (midsleep 12:00, matches recent 90-day window).
    let blockAStart = anchorDay + 3600
    let blockAEnd = anchorDay + 4 * 3600
    let blockBStart = anchorDay + 10 * 3600 + 1800
    let blockBEnd = anchorDay + 13 * 3600 + 1800
    sessions.append(CachedSleepSession(
        startTs: blockAStart, endTs: blockAEnd,
        efficiency: 0.9, restingHr: 52, avgHrv: 65,
        stagesJSON: AnalyticsEngine.encodeStages([StageSegment(start: blockAStart, end: blockAEnd, stage: "light")])
    ))
    sessions.append(CachedSleepSession(
        startTs: blockBStart, endTs: blockBEnd,
        efficiency: 0.9, restingHr: 52, avgHrv: 65,
        stagesJSON: AnalyticsEngine.encodeStages([StageSegment(start: blockBStart, end: blockBEnd, stage: "light")])
    ))
    _ = try await sleepStore.upsertSleepSessions(sessions, deviceId: compId)
    let sleepReader = StoreReader(store: sleepStore, activeDeviceId: devId, registeredWhoopIds: [devId])
    let queriedNights = await CoreRead.nights(from: anchorDay, to: anchorDay + 18 * 3600,
                                              reader: sleepReader, offsetSec: 0)
    try expectEqual(queriedNights.count, 1, "one main night selected on target day")
    try expectEqual(queriedNights.first?.startTs, blockBStart,
                    "90-day habitual window selects the 10:30..13:30 block matching recent midsleep, ignoring >130d sessions")
    let queriedNaps = await CoreRead.naps(from: anchorDay, to: anchorDay + 18 * 3600,
                                          reader: sleepReader, offsetSec: 0)
    try expectEqual(queriedNaps.count, 1, "earlier block classified as nap under 90-day habitual window")

    // 4. Non-Oura rrIntervals skips ouraHour CTE while preserving exact WHOOP 5, WHOOP 4, and Oura parity.
    let rrStore = try await WhoopStore(path: dir.appendingPathComponent("rr.sqlite").path)
    let reg = DeviceRegistryStore(dbQueue: rrStore.registryWriter)
    try reg.add(PairedDevice(id: "whoop-5-dev", brand: "WHOOP", model: "WHOOP 5.0",
                             peripheralId: "AA:BB:CC:DD:EE:05", sourceKind: .historyBLE,
                             capabilities: [], status: .active, addedAt: 1, lastSeenAt: 1))
    try reg.add(PairedDevice(id: "whoop-4-dev", brand: "WHOOP", model: "WHOOP 4.0",
                             peripheralId: "AA:BB:CC:DD:EE:04", sourceKind: .historyBLE,
                             capabilities: [], status: .paired, addedAt: 1, lastSeenAt: 1))
    try reg.add(PairedDevice(id: "oura-dev", brand: "Oura", model: "Oura Ring Gen 3",
                             peripheralId: "AA:BB:CC:DD:EE:09", sourceKind: .historyBLE,
                             capabilities: [], status: .paired, addedAt: 1, lastSeenAt: 1))
    let t0 = 1_750_003_200
    _ = try await rrStore.insert(Streams(rr: [
        RRInterval(ts: t0 + 1, rrMs: 810, srcChannel: .whoop5Historical, transport: .whoopHistorical),
        RRInterval(ts: t0 + 2, rrMs: 820, srcChannel: .whoop5Historical, transport: .whoopHistorical),
        RRInterval(ts: t0 + 3, rrMs: 900, srcChannel: .spo2Ibi),
    ]), deviceId: "whoop-5-dev", clock: .strapClockRaw)
    let w5Read = try await rrStore.rrIntervals(deviceId: "whoop-5-dev", from: t0, to: t0 + 10, limit: 100)
    try expectEqual(w5Read.map(\.rrMs), [810, 820], "WHOOP 5 non-Oura fast path returns exact reconciled beats")

    _ = try await rrStore.insert(Streams(rr: [
        RRInterval(ts: t0 + 1, rrMs: 790),
        RRInterval(ts: t0 + 2, rrMs: 805),
    ]), deviceId: "whoop-4-dev", clock: .strapClockRaw)
    let w4Read = try await rrStore.rrIntervals(deviceId: "whoop-4-dev", from: t0, to: t0 + 10, limit: 100)
    try expectEqual(w4Read.map(\.rrMs), [790, 805], "WHOOP 4 non-Oura fast path returns exact beats")

    var ouraRows: [RRInterval] = []
    for i in 0..<8 { ouraRows.append(RRInterval(ts: t0 + i, rrMs: 1000 + i, srcChannel: .ibiAmplitude)) }
    for i in 0..<3 { ouraRows.append(RRInterval(ts: t0 + 2 * i, rrMs: 900 + i, srcChannel: .greenQuality)) }
    _ = try await rrStore.insert(Streams(rr: ouraRows), deviceId: "oura-dev", clock: .strapClockRaw)
    let ouraRead = try await rrStore.rrIntervals(deviceId: "oura-dev", from: t0, to: t0 + 100, limit: 100)
    try expectEqual(ouraRead.map(\.rrMs), Array(1000...1007),
                    "Oura device retains per-hour ouraHour CTE channel selection")
}

private func testRcH63cV93IndexesIncrementalVacuumAndColdTierArchive() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rc-h6-p3c-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }

    // 1. Clean v92 -> v93 additive migration (partial indexes + coldHourBlock WITHOUT ROWID).
    let upgradePath = dir.appendingPathComponent("upgrade-v92-v93.sqlite").path
    _ = try await WhoopStore(path: upgradePath)
    do {
        let rawQueue = try DatabaseQueue(path: upgradePath)
        try await rawQueue.write { db in
            try db.execute(sql: """
                DROP TABLE IF EXISTS coldHourBlock;
                DROP INDEX IF EXISTS idx_sleepSession_device_userEdited;
                DROP INDEX IF EXISTS idx_rrInterval_device_suspect_ts;
                DELETE FROM grdb_migrations WHERE identifier = 'v93-cold-tier-and-indexes';
                INSERT OR IGNORE INTO device (id, name) VALUES ('u1', 'WHOOP');
                INSERT INTO sleepSession (deviceId, startTs, endTs, userEdited) VALUES ('u1', 1000, 29000, 1);
                INSERT INTO rrInterval (deviceId, ts, rrMs, seq, tsSuspect, ts_source) VALUES ('u1', 1500, 820, 0, 1, 'strap-clock-raw');
                """)
        }
    }
    let upgradedStore = try await WhoopStore(path: upgradePath)
    try await upgradedStore.registryWriter.read { db in
        try expectEqual(try db.tableExists("coldHourBlock"), true, "v93 creates coldHourBlock")
        let sleepIdx = Set(try db.indexes(on: "sleepSession").map(\.name))
        let rrIdx = Set(try db.indexes(on: "rrInterval").map(\.name))
        try expect(sleepIdx.contains("idx_sleepSession_device_userEdited"), "v93 creates idx_sleepSession_device_userEdited")
        try expect(rrIdx.contains("idx_rrInterval_device_suspect_ts"), "v93 creates idx_rrInterval_device_suspect_ts")
        let editedCount = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM sleepSession WHERE deviceId = 'u1' AND userEdited = 1")
        try expectEqual(editedCount, 1, "v93 upgrade preserves existing sleepSession rows")
        let suspectCount = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM rrInterval WHERE deviceId = 'u1' AND tsSuspect = 1")
        try expectEqual(suspectCount, 1, "v93 upgrade preserves existing rrInterval rows")
    }

    // 2. Bit-for-bit lossless ColdBlockCodec round-trip & >5x compression on 1h 1Hz dataset.
    let benchHour: Int64 = 1_750_000_800
    var hrRows: [ColdHrRow] = [], gravRows: [ColdGravityRow] = [], tempRows: [ColdSkinTempRow] = []
    var sleepRows: [ColdSleepStateRow] = [], stepRows: [ColdStepRow] = [], rrRows: [ColdRrRow] = []
    for i in 0..<3600 {
        let ts = benchHour + Int64(i)
        hrRows.append(ColdHrRow(ts: ts, bpm: Int64(56 + (i / 120) % 10), tsSource: "strap-clock-raw"))
        gravRows.append(ColdGravityRow(ts: ts, x: Double(Float(0.12 + Double(i % 5) * 0.001)),
                                       y: Double(Float(-0.31)), z: Double(Float(0.94)), dynAccel: 0.02))
        tempRows.append(ColdSkinTempRow(ts: ts, raw: Int64(3330 + (i / 600)), aux1Raw: 333, aux2Raw: 332))
        sleepRows.append(ColdSleepStateRow(ts: ts, state: Int64((i / 900) % 4), rawByte: 0x25))
        stepRows.append(ColdStepRow(ts: ts, counter: Int64(500 + i / 30), activityClass: 0))
        rrRows.append(ColdRrRow(ts: ts, rrMs: Int64(940 + (i % 30)), seq: 0, ord: 0,
                                srcChannel: Int64(RRSourceChannel.whoop5Historical.rawValue),
                                transport: Int64(RRTransport.whoopHistorical.rawValue),
                                tsSource: "strap-clock-raw"))
    }
    let benchBlock = ColdHourBlock(hourTs: benchHour, hr: hrRows, gravity: gravRows, skinTemp: tempRows,
                                   sleepState: sleepRows, steps: stepRows, rr: rrRows)
    let rawBytes = try ColdBlockCodec.packCanonical(benchBlock)
    let encoded = try ColdBlockCodec.encode(benchBlock)
    let decoded = try ColdBlockCodec.decode(encoded.payload, expectedSha256: encoded.sha256)
    try expectEqual(decoded, benchBlock, "ColdBlockCodec bit-for-bit lossless round-trip")
    let ratio = Double(rawBytes.count) / Double(encoded.payload.count)
    try expect(ratio > 5.0, "ColdBlockCodec compression ratio must exceed 5x (got \(String(format: "%.2f", ratio))x)")

    // 3. Fresh file DB auto_vacuum = INCREMENTAL, storage.compactColdHours RPC, transparent hydration & late backfill merge.
    let dbPath = dir.appendingPathComponent("cold-rpc.sqlite").path
    let rc = ShadowSession.start(path: dbPath, deviceId: "whoop-p3c")
    try expectEqual(rc, 0, "ShadowSession.start succeeds for RC-H6.3C")
    defer { ShadowSession.stop() }
    guard let (store, _) = ShadowSession.storeAndPath else {
        throw CheckFailure(message: "ShadowSession.storeAndPath missing")
    }
    let autoVac: Int = try await store.registryWriter.read { db in
        try Int.fetchOne(db, sql: "PRAGMA auto_vacuum") ?? -1
    }
    try expectEqual(autoVac, 2, "fresh WhoopStore enables PRAGMA auto_vacuum = INCREMENTAL (2)")

    let nowSec: Int64 = 1_760_000_400
    let oldHour = Int(nowSec - 20 * 86_400)
    let recentHour = Int(nowSec - 2 * 86_400)
    let oldStreams = Streams(
        hr: (0..<30).map { HRSample(ts: oldHour + $0 * 60, bpm: 60 + ($0 % 10)) },
        rr: (0..<30).map { RRInterval(ts: oldHour + $0 * 60, rrMs: 880 + $0, srcChannel: .whoop5Historical, transport: .whoopHistorical) },
        skinTemp: (0..<30).map { SkinTempSample(ts: oldHour + $0 * 60, raw: 3340 + $0, aux1Raw: 334, aux2Raw: 333) },
        gravity: (0..<30).map { GravitySample(ts: oldHour + $0 * 60, x: 0.1, y: -0.2, z: 0.97, dynAccel: 0.03) },
        steps: (0..<30).map { StepSample(ts: oldHour + $0 * 60, counter: 200 + $0, activityClass: 1) },
        sleepState: (0..<30).map { SleepStateSample(ts: oldHour + $0 * 60, state: 2, rawByte: 0x22) }
    )
    let recentStreams = Streams(hr: [HRSample(ts: recentHour + 10, bpm: 72)])
    _ = try await store.insert(oldStreams, deviceId: "whoop-p3c", clock: .strapClockRaw)
    _ = try await store.insert(recentStreams, deviceId: "whoop-p3c", clock: .strapClockRaw)

    let preHr = try await store.hrSamples(deviceId: "whoop-p3c", from: oldHour, to: recentHour + 100, limit: 1000)
    let preGrav = try await store.gravitySamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000)
    let preTemp = try await store.skinTempSamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000)
    let preSleep = try await store.sleepStateSamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000)
    let preSteps = try await store.stepSamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000)
    let preRr = try await store.rrIntervals(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000)
    // H2 & M2 pre-compaction baselines (all remaining Swift readers + fingerprints).
    let preEarliest = try await store.earliestHeartRateSampleTs()
    let preLatest = try await store.latestHRSampleTs(deviceId: "whoop-p3c")
    let preStepCov = try await store.stepTimestampCoverage(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3600)
    let preHasStepClass = try await store.hasStepActivityClasses(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3600)
    let preHrStats = try await store.hrWindowStats(primaryId: "whoop-p3c", secondaryId: "whoop-p3c", from: oldHour, to: oldHour + 3599)
    let preStepMins = try await store.stepMinutes(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3600)
    let preGravFp = try await store.gravityFingerprint(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599)
    let preHrFpScoped = try await store.hrFingerprint(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599)
    let preHrFpGlobal = try await store.hrFingerprint()
    let preAnalysisFp = try await store.analysisFingerprint()
    let preDayFp = try await store.dayStreamFingerprint(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599)

    let rpcOut = await CoreCall.run(
        "storage.compactColdHours",
        #"{"olderThanDays":14,"maxHoursPerRun":48,"nowSec":\#(nowSec)}"#
    )
    let rpcObj = (try? JSONSerialization.jsonObject(with: Data(rpcOut.utf8)) as? [String: Any]) ?? [:]
    try expectEqual(rpcObj["ok"] as? Bool, true, "storage.compactColdHours ok")
    try expectEqual(rpcObj["hoursCompacted"] as? Int, 1, "storage.compactColdHours compacted 1 old hour")
    try expectEqual(rpcObj["hotRowsDeleted"] as? Int, 180, "storage.compactColdHours deleted 180 old hot rows")

    try expectEqual(try await store.hrSamples(deviceId: "whoop-p3c", from: oldHour, to: recentHour + 100, limit: 1000), preHr, "hydrated hrSamples parity")
    try expectEqual(try await store.gravitySamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000), preGrav, "hydrated gravitySamples parity")
    try expectEqual(try await store.skinTempSamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000), preTemp, "hydrated skinTempSamples parity")
    try expectEqual(try await store.sleepStateSamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000), preSleep, "hydrated sleepStateSamples parity")
    try expectEqual(try await store.stepSamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000), preSteps, "hydrated stepSamples parity")
    try expectEqual(try await store.rrIntervals(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000), preRr, "hydrated rrIntervals parity")

    // H2: remaining Swift >14d readers match pre-compaction exactly.
    try expectEqual(try await store.earliestHeartRateSampleTs(), preEarliest, "H2 earliestHeartRateSampleTs hydrated")
    try expectEqual(try await store.latestHRSampleTs(deviceId: "whoop-p3c"), preLatest, "H2 latestHRSampleTs hydrated")
    let postStepCov = try await store.stepTimestampCoverage(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3600)
    try expectEqual(postStepCov.first, preStepCov.first, "H2 stepTimestampCoverage.first hydrated")
    try expectEqual(postStepCov.last, preStepCov.last, "H2 stepTimestampCoverage.last hydrated")
    try expectEqual(try await store.hasStepActivityClasses(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3600), preHasStepClass, "H2 hasStepActivityClasses hydrated")
    try expectEqual(try await store.hrWindowStats(primaryId: "whoop-p3c", secondaryId: "whoop-p3c", from: oldHour, to: oldHour + 3599), preHrStats, "H2 hrWindowStats hydrated")
    try expectEqual(try await store.stepMinutes(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3600), preStepMins, "H2 stepMinutes hydrated")

    // H2: CoreRead.hasBiometricSignalInGap & CoreRead.effortTrace hydrate compacted >14d hours.
    let gapHasSignal: Bool? = try await store.registryWriter.read { db in
        try WhoopStore.hasBiometricSignalInGapHydrated(db, deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3600)
    }
    try expectEqual(gapHasSignal, true, "H2 hasBiometricSignalInGapHydrated detects compacted signal")
    let effortRows: [WhoopStore.ColdEffortTraceRow]? = try await store.registryWriter.read { db in
        try WhoopStore.hydrateEffortTraceRows(db, deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599)
    }
    try expectEqual(effortRows?.count, 30, "H2 hydrateEffortTraceRows returns all 30 compacted HR+sleepState rows")
    try expectEqual(effortRows?.first?.sleepRawByte, 0x22, "H2 hydrateEffortTraceRows preserves sleepState rawByte")

    // M2: fingerprints remain 100% compaction-stable (zero re-score / StepsMotionCache churn).
    let postGravFp = try await store.gravityFingerprint(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599)
    try expectEqual(postGravFp.count, preGravFp.count, "M2 gravityFingerprint.count stable across compaction")
    try expectEqual(postGravFp.maxTs, preGravFp.maxTs, "M2 gravityFingerprint.maxTs stable across compaction")
    let postHrFpScoped = try await store.hrFingerprint(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599)
    try expectEqual(postHrFpScoped.count, preHrFpScoped.count, "M2 scoped hrFingerprint.count stable across compaction")
    try expectEqual(postHrFpScoped.maxTs, preHrFpScoped.maxTs, "M2 scoped hrFingerprint.maxTs stable across compaction")
    let postHrFpGlobal = try await store.hrFingerprint()
    try expectEqual(postHrFpGlobal.count, preHrFpGlobal.count, "M2 global hrFingerprint.count stable across compaction")
    try expectEqual(postHrFpGlobal.maxTs, preHrFpGlobal.maxTs, "M2 global hrFingerprint.maxTs stable across compaction")
    try expectEqual(try await store.analysisFingerprint(), preAnalysisFp, "M2 analysisFingerprint stable across compaction")
    try expectEqual(try await store.dayStreamFingerprint(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599), preDayFp, "M2 dayStreamFingerprint stable across compaction")

    // L3: unknown-family device whose ONLY WHOOP 5 tagged RR beats are compacted stays classified as WHOOP 5.
    try expectEqual(try await store.isWhoop5RRSource(deviceId: "whoop-p3c"), true, "L3 isWhoop5RRSource checks coldHourBlock")

    // Late backfill merge + M1 conflict/promotion precedence.
    // Conflicting hot HR at existing ts (oldHour) must NOT overwrite existing cold HR (60 bpm, strap-clock-raw).
    _ = try await store.insert(
        Streams(hr: [
            HRSample(ts: oldHour, bpm: 199, recvMs: Int64(oldHour) * 1000),
            HRSample(ts: oldHour + 35, bpm: 67, recvMs: Int64(oldHour + 35) * 1000),
        ]),
        deviceId: "whoop-p3c",
        clock: .phoneReceipt
    )
    let mixedHr = try await store.hrSamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000)
    try expectEqual(mixedHr.first(where: { $0.ts == oldHour })?.bpm, 60, "M1 mixed read preserves canonical cold HR on PK tie")
    let mergeReport = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
    try expectEqual(mergeReport.hoursCompacted, 1, "late backfill re-compacts into existing coldHourBlock")
    let mergedHr = try await store.hrSamples(deviceId: "whoop-p3c", from: oldHour, to: oldHour + 3599, limit: 1000)
    try expectEqual(mergedHr.count, 31, "late backfill merged without losing prior 30 rows")
    try expectEqual(mergedHr.first(where: { $0.ts == oldHour })?.bpm, 60, "M1 compaction preserves canonical cold HR on PK tie")
    try expect(mergedHr.contains(HRSample(ts: oldHour + 35, bpm: 67)), "late backfill row present in merged cold block")

    // M1 RR conflict/promotion rules: sticky tsSuspect=1, max transport, upward-only srcChannel promotion.
    let rrBase = ColdHourBlock(
        hourTs: Int64(oldHour),
        rr: [
            ColdRrRow(ts: Int64(oldHour + 10), rrMs: 500, seq: 0, ord: 1, srcChannel: 5, tsSuspect: 1, transport: 2, tsSource: "strap-clock-raw"),
            ColdRrRow(ts: Int64(oldHour + 11), rrMs: 810, seq: 0, ord: 0, srcChannel: 6, tsSuspect: nil, transport: 1, tsSource: "strap-clock-raw"),
        ]
    )
    let rrIncoming = ColdHourBlock(
        hourTs: Int64(oldHour),
        rr: [
            ColdRrRow(ts: Int64(oldHour + 10), rrMs: 500, seq: 0, ord: 9, srcChannel: 6, tsSuspect: nil, transport: 1, tsSource: "phone-receipt"),
            ColdRrRow(ts: Int64(oldHour + 11), rrMs: 810, seq: 0, ord: 4, srcChannel: 5, tsSuspect: nil, transport: 3, tsSource: "strap-clock-raw"),
        ]
    )
    let rrMerged = WhoopStore.mergeColdBlocks(existing: rrBase, incoming: rrIncoming)
    try expectEqual(rrMerged.rr[0].srcChannel, 5, "M1 RR never demotes whoop5Historical (5) to realtime (6)")
    try expectEqual(rrMerged.rr[0].ord, 1, "M1 RR keeps canonical ord when not promoted")
    try expectEqual(rrMerged.rr[0].tsSuspect, 1, "M1 RR preserves sticky tsSuspect=1")
    try expectEqual(rrMerged.rr[0].transport, 2, "M1 RR preserves max transport")
    try expectEqual(rrMerged.rr[1].srcChannel, 5, "M1 RR promotes realtime (6) to whoop5Historical (5)")
    try expectEqual(rrMerged.rr[1].ord, 4, "M1 RR adopts promoted ord")
    try expectEqual(rrMerged.rr[1].transport, 3, "M1 RR takes max transport (3)")

    // L2: bpm == 0 measured HR in coldHourBlock suppresses PPG fallback in hrBuckets.
    let l2Store = try await WhoopStore(path: dir.appendingPathComponent("l2-buckets.sqlite").path)
    _ = try await l2Store.insert(
        Streams(
            hr: [HRSample(ts: oldHour + 10, bpm: 0), HRSample(ts: oldHour + 20, bpm: 64)],
            ppgHr: [PpgHrSample(ts: oldHour + 10, bpm: 150, conf: 0.9), PpgHrSample(ts: oldHour + 30, bpm: 66, conf: 0.8)]
        ),
        deviceId: "whoop-l2",
        clock: .strapClockRaw
    )
    let preL2Buckets = try await l2Store.hrBuckets(deviceId: "whoop-l2", from: oldHour, to: oldHour + 60, bucketSeconds: 60)
    _ = try await l2Store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
    let postL2Buckets = try await l2Store.hrBuckets(deviceId: "whoop-l2", from: oldHour, to: oldHour + 60, bucketSeconds: 60)
    try expectEqual(postL2Buckets, preL2Buckets, "L2 bpm==0 measured HR suppresses PPG fallback identically post-compaction")

    // H1: Overlapping-hour coldHourBlock merge in BOTH DeviceRegistryStore.reKeyDeviceData & WhoopRowFold.foldStep.
    let h1Store = try await WhoopStore(path: dir.appendingPathComponent("h1-overlap.sqlite").path)
    // Seed overlapping hour on "dev-from" (ts +1, +2) and "dev-to" (ts +2 canonical=70, +3) and compact both.
    _ = try await h1Store.insert(
        Streams(hr: [HRSample(ts: oldHour + 1, bpm: 61), HRSample(ts: oldHour + 2, bpm: 99)]),
        deviceId: "dev-from", clock: .strapClockRaw
    )
    _ = try await h1Store.insert(
        Streams(hr: [HRSample(ts: oldHour + 2, bpm: 70), HRSample(ts: oldHour + 3, bpm: 73)]),
        deviceId: "dev-to", clock: .strapClockRaw
    )
    _ = try await h1Store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
    try await h1Store.reKeyDeviceData(from: "dev-from", to: "dev-to")
    let rekeyedHr = try await h1Store.hrSamples(deviceId: "dev-to", from: oldHour, to: oldHour + 10, limit: 100)
    try expectEqual(rekeyedHr, [
        HRSample(ts: oldHour + 1, bpm: 61),
        HRSample(ts: oldHour + 2, bpm: 70), // canonical destination wins tie
        HRSample(ts: oldHour + 3, bpm: 73),
    ], "H1 reKeyDeviceData merges colliding coldHourBlock hours with zero data loss")
    try expectEqual(try await h1Store.hrSamples(deviceId: "dev-from", from: oldHour, to: oldHour + 10, limit: 100).count, 0,
                    "H1 reKeyDeviceData empties source device coldHourBlock")

    // WhoopRowFold overlapping-hour fold into canonical "my-whoop".
    let h1FoldStore = try await WhoopStore(path: dir.appendingPathComponent("h1-fold.sqlite").path)
    let reg = DeviceRegistryStore(dbQueue: h1FoldStore.registryWriter)
    try reg.add(PairedDevice(id: "whoop-FOLD1", brand: "WHOOP", model: "WHOOP 5.0",
                             peripheralId: "AA:BB:CC:DD:EE:FF", sourceKind: .historyBLE,
                             capabilities: [.hr], status: .paired, addedAt: 10, lastSeenAt: 10))
    _ = try await h1FoldStore.insert(
        Streams(hr: [HRSample(ts: oldHour + 10, bpm: 62), HRSample(ts: oldHour + 20, bpm: 88)]),
        deviceId: "whoop-FOLD1", clock: .strapClockRaw
    )
    _ = try await h1FoldStore.insert(
        Streams(hr: [HRSample(ts: oldHour + 20, bpm: 65), HRSample(ts: oldHour + 30, bpm: 68)]),
        deviceId: "my-whoop", clock: .strapClockRaw
    )
    _ = try await h1FoldStore.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: nowSec)
    while !(try WhoopRowFold.foldStep(writer: h1FoldStore.registryWriter, identityFrom: nil).done) {}
    let foldedHr = try await h1FoldStore.hrSamples(deviceId: "my-whoop", from: oldHour, to: oldHour + 60, limit: 100)
    try expectEqual(foldedHr, [
        HRSample(ts: oldHour + 10, bpm: 62),
        HRSample(ts: oldHour + 20, bpm: 65), // canonical my-whoop wins tie
        HRSample(ts: oldHour + 30, bpm: 68),
    ], "H1 WhoopRowFold merges colliding coldHourBlock hours with zero data loss")

    // L1: corrupt count / overflow hardening throws ColdBlockCodecError instead of OOM or trapping.
    var craftedCount = Data([0x4E, 0x43, 0x42, 0x31, 0x01, 0x00]) // "NCB1", v1
    craftedCount.append(contentsOf: [UInt8](repeating: 0, count: 8)) // hourTs = 0
    craftedCount.append(contentsOf: [0xFF, 0xFF, 0xFF, 0x7F]) // hrCount = 2_147_483_647
    var l1Threw = false
    do { _ = try ColdBlockCodec.unpackCanonical(craftedCount) } catch is ColdBlockCodecError { l1Threw = true }
    try expectEqual(l1Threw, true, "L1 unpackCanonical rejects crafted huge count cleanly")
}

private func testRcH7A3HydratedStoreRpcsL1CacheAndL2Parity() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rc-h7-a3-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }

    let dbPath = dir.appendingPathComponent("a3-parity.sqlite").path
    let rc = ShadowSession.start(path: dbPath, deviceId: "whoop-a3")
    try expectEqual(rc, 0, "ShadowSession.start succeeds for RC-H7.A3")
    defer { ShadowSession.stop() }
    guard let (store, _) = ShadowSession.storeAndPath else {
        throw CheckFailure(message: "ShadowSession.storeAndPath missing")
    }

    let nowSec: Int64 = 1_765_000_000 - (1_765_000_000 % 3600) // UTC hour boundary
    let dayAnchor = Int(nowSec - (nowSec % 86_400))
    let oldDayStart = dayAnchor - 20 * 86_400
    let oldHour = oldDayStart + 3600
    let oldHour2 = oldDayStart + 2 * 3600
    let recentHour = Int(nowSec - 2 * 86_400)

    // Seed Device A ("whoop-a3"): >14d rows across all 6 compacted tables + ppgHr + hrSampleAlt + v18Aux + contact event + workout + sleep.
    let devA = "whoop-a3"
    let workoutStart = oldHour + 100
    let workoutEnd = oldHour + 400
    // Phone-receipt HR around workout end for strict HRR-60s recoveryTrace parity (L2).
    // Needs >= 120s of >= 70% maxHR sustained before cessation plus 60s+ post-cessation trace.
    var hrrHr: [HRSample] = []
    for dt in -150...75 {
        let ts = workoutEnd + dt
        let bpm = dt <= 0 ? 152 : max(95, 152 - dt / 2)
        hrrHr.append(HRSample(ts: ts, bpm: bpm, recvMs: Int64(ts) * 1000 + 250))
    }
    _ = try await store.insert(Streams(hr: hrrHr), deviceId: devA, clock: .phoneReceipt)

    // Strap-clock-raw HR + all sibling streams in oldHour & oldHour2.
    var oldHr: [HRSample] = []
    var oldPpg: [PpgHrSample] = []
    var oldGrav: [GravitySample] = []
    var oldTemp: [SkinTempSample] = []
    var oldSleep: [SleepStateSample] = []
    var oldSteps: [StepSample] = []
    var oldRr: [RRInterval] = []
    var oldAux: [V18AuxSample] = []
    for i in 0..<40 {
        let ts = oldHour + 1000 + i * 30
        oldHr.append(HRSample(ts: ts, bpm: 64 + (i % 9)))
        oldGrav.append(GravitySample(ts: ts, x: 0.11, y: -0.22, z: 0.96, dynAccel: 0.04))
        oldTemp.append(SkinTempSample(ts: ts, raw: 3350 + i, aux1Raw: 335, aux2Raw: 334))
        oldSteps.append(StepSample(ts: ts, counter: 400 + i * 5, activityClass: i % 3))
        oldRr.append(RRInterval(ts: ts, rrMs: 850 + i, srcChannel: .whoop5Historical, transport: .whoopHistorical, ord: 0, seq: 0))
        oldRr.append(RRInterval(ts: ts, rrMs: 855 + i, srcChannel: .whoop5Standard, transport: .standardHeartRate, ord: 1, seq: 0))
        if i % 5 == 0 {
            oldRr.append(RRInterval(ts: ts, rrMs: 900, srcChannel: .spo2Ibi, ord: 2, seq: 0))
        }
    }
    // PPG fallback at timestamps WITHOUT hrSample (and one timestamp WITH hrSample to verify anti-join).
    oldPpg.append(PpgHrSample(ts: oldHour + 1000, bpm: 177, conf: 0.9))
    oldPpg.append(PpgHrSample(ts: oldHour + 1005, bpm: 71, conf: 0.85))
    // 28-day SRI worn wake cell at oldHour2 (20 seconds of worn optical contact + state == 0).
    for s in 0..<25 {
        let ts = oldHour2 + 60 + s
        oldSleep.append(SleepStateSample(ts: ts, state: 0, rawByte: 0x05))
        oldAux.append(V18AuxSample(ts: ts, hrQualityFlags: 0x01, opticalBaselineA: 100, opticalBaselineB: 100))
    }
    _ = try await store.insert(
        Streams(hr: oldHr, rr: oldRr, skinTemp: oldTemp, gravity: oldGrav, steps: oldSteps,
                sleepState: oldSleep, ppgHr: oldPpg, v18Aux: oldAux),
        deviceId: devA,
        clock: .strapClockRaw
    )
    // Add one hrSampleAlt differing at oldHour + 1000 + 30 (for hrDifferingSeconds & hrTimed alt=1 parity).
    try await store.registryWriter.write { db in
        try db.execute(sql: """
            INSERT INTO hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms)
            VALUES (?, ?, 'phone-receipt', 99, ?)
            """, arguments: [devA, oldHour + 1030, Int64(oldHour + 1030) * 1000])
        // Contact anchor event & manual workout for strict HRR-60s recoveryTrace (L2).
        try db.execute(sql: """
            INSERT INTO event (deviceId, ts, kind, payloadJSON, synced)
            VALUES (?, ?, ?, '{"contact":"supported_detected"}', 0)
            """, arguments: [devA, workoutStart, StandardHRMapping.contactEventKind])
        try db.execute(sql: """
            INSERT INTO workout (deviceId, startTs, endTs, sport, source, durationS)
            VALUES (?, ?, ?, 'Running', 'manual', ?)
            """, arguments: [devA, workoutStart, workoutEnd, Double(workoutEnd - workoutStart)])
    }
    // Add sleep sessions at T-20d and T-1d so 28-day sleepRegularity exercises compacted T-20d sleepState!
    let sOldStart = oldDayStart + 6 * 3600, sOldEnd = oldDayStart + 13 * 3600
    let sNewStart = dayAnchor - 86_400 + 6 * 3600, sNewEnd = dayAnchor - 86_400 + 13 * 3600
    _ = try await store.upsertSleepSessions([
        CachedSleepSession(startTs: sOldStart, endTs: sOldEnd, efficiency: 0.92, restingHr: 52, avgHrv: 70,
                           stagesJSON: AnalyticsEngine.encodeStages([StageSegment(start: sOldStart, end: sOldEnd, stage: "light")])),
        CachedSleepSession(startTs: sNewStart, endTs: sNewEnd, efficiency: 0.94, restingHr: 51, avgHrv: 72,
                           stagesJSON: AnalyticsEngine.encodeStages([StageSegment(start: sNewStart, end: sNewEnd, stage: "light")])),
    ], deviceId: "\(devA)-noop")
    // Recent hot row (<14d) on devA
    _ = try await store.insert(Streams(hr: [HRSample(ts: recentHour + 10, bpm: 68)]), deviceId: devA, clock: .strapClockRaw)

    // Seed Device B ("whoop-a3-w4"): WHOOP 4 channels 8/9/10/nil + HR + gravity.
    let devW4 = "whoop-a3-w4"
    _ = try await store.insert(
        Streams(
            hr: [HRSample(ts: oldHour + 1000, bpm: 88), HRSample(ts: oldHour + 1015, bpm: 74)],
            rr: [
                RRInterval(ts: oldHour + 1000, rrMs: 780, srcChannel: .whoop4Historical, ord: 0),
                RRInterval(ts: oldHour + 1000, rrMs: 785, srcChannel: .whoop4Realtime, ord: 1),
                RRInterval(ts: oldHour2 + 10, rrMs: 795, srcChannel: .whoop4Standard, ord: 0),
            ],
            gravity: [GravitySample(ts: oldHour + 1000, x: 0.0, y: 0.0, z: 1.0)]
        ),
        deviceId: devW4,
        clock: .strapClockRaw
    )

    // Seed Device C ("oura-a3"): Oura per-hour green vs amp selection.
    let devOura = "oura-a3"
    var ouraRr: [RRInterval] = []
    for i in 0..<6 { ouraRr.append(RRInterval(ts: oldHour + 200 + i, rrMs: 910 + i, srcChannel: .greenQuality, ord: 0)) }
    for i in 0..<2 { ouraRr.append(RRInterval(ts: oldHour + 200 + i, rrMs: 950 + i, srcChannel: .ibiAmplitude, ord: 1)) }
    for i in 0..<5 { ouraRr.append(RRInterval(ts: oldHour2 + 200 + i, rrMs: 960 + i, srcChannel: .ibiAmplitude, ord: 0)) }
    for i in 0..<1 { ouraRr.append(RRInterval(ts: oldHour2 + 200 + i, rrMs: 920 + i, srcChannel: .greenQuality, ord: 1)) }
    _ = try await store.insert(Streams(rr: ouraRr), deviceId: devOura, clock: .strapClockRaw)

    // Seed Device D ("whoop-a3-legacy"): unlabelled RR only -> legacyWithheld == true.
    let devLegacy = "whoop-a3-legacy"
    _ = try await store.insert(
        Streams(rr: [RRInterval(ts: oldHour + 50, rrMs: 840)]),
        deviceId: devLegacy,
        clock: .strapClockRaw
    )

    // Verify all 8 store.* RPCs are registered in pureReadOps.
    for op in ["store.hrSamples", "store.hrBuckets", "store.hrWindowStats", "store.timedSamples",
               "store.rrIntervals", "store.sensorSamples", "store.stepQuery", "store.meta"] {
        try expect(CoreCall.pureReadOps.contains(op), "pureReadOps must include \(op)")
    }

    let reader = StoreReader(store: store, activeDeviceId: devA, registeredWhoopIds: [devA])
    let todayKey = HostTimeZone.dayKey(forEpoch: dayAnchor)

    // Helper to invoke all 8 RPCs + sub-modes and capture a complete deterministic snapshot.
    func snapshotAll() async throws -> [String: String] {
        var snap: [String: String] = [:]
        snap["hrSamples.ppg"] = await CoreCall.run("store.hrSamples", #"{"deviceId":"\#(devA)","from":\#(oldHour),"to":\#(recentHour + 60),"limit":5000,"includePpg":true}"#)
        snap["hrSamples.raw"] = await CoreCall.run("store.hrSamples", #"{"deviceId":"\#(devA)","from":\#(oldHour),"to":\#(recentHour + 60),"limit":5000,"includePpg":false}"#)
        snap["hrBuckets.60"] = await CoreCall.run("store.hrBuckets", #"{"deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599),"bucketSeconds":60}"#)
        snap["hrBuckets.300"] = await CoreCall.run("store.hrBuckets", #"{"deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599),"bucketSeconds":300}"#)
        snap["hrWindowStats.union"] = await CoreCall.run("store.hrWindowStats", #"{"primaryId":"\#(devA)","secondaryId":"\#(devW4)","from":\#(oldHour),"to":\#(oldHour + 3599)}"#)
        snap["timed.hr"] = await CoreCall.run("store.timedSamples", #"{"stream":"hr","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3600),"limit":5000}"#)
        snap["timed.rr"] = await CoreCall.run("store.timedSamples", #"{"stream":"rr","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3600),"limit":5000}"#)
        snap["timed.claspRr"] = await CoreCall.run("store.timedSamples", #"{"stream":"claspRr","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599)}"#)
        snap["rr.scored.oura"] = await CoreCall.run("store.rrIntervals", #"{"deviceId":"\#(devOura)","from":\#(oldHour),"to":\#(oldHour2 + 3599),"limit":5000,"mode":"scored"}"#)
        snap["rr.raw"] = await CoreCall.run("store.rrIntervals", #"{"deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599),"limit":5000,"mode":"raw"}"#)
        snap["rr.whoop5"] = await CoreCall.run("store.rrIntervals", #"{"deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599),"limit":5000,"mode":"whoop5"}"#)
        snap["rr.whoop4"] = await CoreCall.run("store.rrIntervals", #"{"deviceId":"\#(devW4)","from":\#(oldHour),"to":\#(oldHour2 + 3599),"limit":5000,"mode":"whoop4"}"#)
        snap["sensor.gravity"] = await CoreCall.run("store.sensorSamples", #"{"stream":"gravity","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599),"limit":5000}"#)
        snap["sensor.skinTemp"] = await CoreCall.run("store.sensorSamples", #"{"stream":"skinTemp","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599),"limit":5000}"#)
        snap["sensor.sleepState"] = await CoreCall.run("store.sensorSamples", #"{"stream":"sleepState","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour2 + 3599),"limit":5000}"#)
        snap["sensor.steps"] = await CoreCall.run("store.sensorSamples", #"{"stream":"steps","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599),"limit":5000}"#)
        snap["step.page"] = await CoreCall.run("store.stepQuery", #"{"kind":"page","deviceId":"\#(devA)","afterExclusive":\#(oldHour + 1000),"endExclusive":\#(oldHour + 3600),"limit":10}"#)
        snap["step.before"] = await CoreCall.run("store.stepQuery", #"{"kind":"before","deviceId":"\#(devA)","onset":\#(oldHour + 1200)}"#)
        snap["step.hasClass"] = await CoreCall.run("store.stepQuery", #"{"kind":"hasActivityClasses","deviceId":"\#(devA)","onset":\#(oldHour),"endExclusive":\#(oldHour + 3600)}"#)
        snap["step.coverage"] = await CoreCall.run("store.stepQuery", #"{"kind":"coverage","deviceId":"\#(devA)","onset":\#(oldHour),"endExclusive":\#(oldHour + 3600)}"#)
        snap["meta.analysisFp"] = await CoreCall.run("store.meta", #"{"kind":"analysisFingerprint"}"#)
        snap["meta.dayStreamFp"] = await CoreCall.run("store.meta", #"{"kind":"dayStreamFingerprint","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour2 + 3599)}"#)
        snap["meta.hrFp"] = await CoreCall.run("store.meta", #"{"kind":"hrFingerprint"}"#)
        snap["meta.hrFpWin"] = await CoreCall.run("store.meta", #"{"kind":"hrFingerprintWindow","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599)}"#)
        snap["meta.gravFpWin"] = await CoreCall.run("store.meta", #"{"kind":"gravityFingerprintWindow","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599)}"#)
        snap["meta.hasHr"] = await CoreCall.run("store.meta", #"{"kind":"hasHrInWindow","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599)}"#)
        snap["meta.presence"] = await CoreCall.run("store.meta", #"{"kind":"streamPresence","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599)}"#)
        snap["meta.rawCounts"] = await CoreCall.run("store.meta", #"{"kind":"rawCountsByDevice","from":\#(oldHour),"to":\#(oldHour2 + 3599)}"#)
        snap["meta.latestHrTs"] = await CoreCall.run("store.meta", #"{"kind":"latestHrTs","deviceId":"\#(devW4)"}"#)
        snap["meta.latestHr"] = await CoreCall.run("store.meta", #"{"kind":"latestHr","deviceId":"\#(devW4)"}"#)
        snap["meta.hrDiff"] = await CoreCall.run("store.meta", #"{"kind":"hrDifferingSeconds","deviceId":"\#(devA)","from":\#(oldHour),"to":\#(oldHour + 3599)}"#)
        snap["meta.hasW5"] = await CoreCall.run("store.meta", #"{"kind":"rrPolicyMeta","query":"hasWhoop5","deviceId":"\#(devA)"}"#)
        snap["meta.hasW4h"] = await CoreCall.run("store.meta", #"{"kind":"rrPolicyMeta","query":"hasWhoop4Historical","deviceId":"\#(devW4)"}"#)
        snap["meta.legacyWithheld"] = await CoreCall.run("store.meta", #"{"kind":"rrPolicyMeta","query":"legacyWithheld","deviceId":"\#(devLegacy)","from":\#(oldHour),"to":\#(oldHour + 3599)}"#)
        snap["meta.firstW5"] = await CoreCall.run("store.meta", #"{"kind":"rrPolicyMeta","query":"firstScorableWhoop5","deviceId":"\#(devA)"}"#)
        snap["meta.firstRec"] = await CoreCall.run("store.meta", #"{"kind":"rrPolicyMeta","query":"firstRecorded","deviceId":"\#(devLegacy)"}"#)
        return snap
    }

    let preSnap = try await snapshotAll()
    let preCounts = try await store.daoStorageCounts()
    let preRawCounts = Dictionary(uniqueKeysWithValues: try await store.rawSampleCountsByDevice(from: oldHour, to: oldHour2 + 3599))
    let preStepDiag = try await store.stepDiagnosticMotionCounts(deviceId: devA, from: oldHour, to: oldHour + 3600)
    let preEffort = await CoreRead.workoutEffort(
        start: workoutStart, end: workoutEnd, source: "manual", deviceId: devA, sport: "Running",
        hrMaxOverride: 190, age: 30, restingHr: 52, isAuthoritativeCessation: true, reader: reader
    )
    let preSri = await CoreRead.sleepRegularity(day: todayKey, windowDays: 28, reader: reader)

    // Sanity check pre-compaction non-trivial values!
    try expect(preSnap["meta.hrDiff"] == #"{"value":1}"#, "pre-compaction hrDifferingSeconds == 1 (got \(preSnap["meta.hrDiff"] ?? ""))")
    try expect(preSnap["meta.legacyWithheld"] == #"{"value":true}"#, "pre-compaction legacyWithheld == true")
    try expect(preEffort?.hrr60 != nil, "L2 pre-compaction workoutEffort produced strict HRR-60s (refusal=\(preEffort?.hrrRefusalReason ?? "nil"))")
    try expect(preStepDiag.gravity == 40, "L2 pre-compaction stepDiagnosticMotionCounts gravity == 40")

    // Compact all >14d hours into coldHourBlock and confirm hot >14d rows are completely deleted.
    let compactReport = try await store.compactColdHours(olderThanDays: 14, maxHoursPerRun: 500, nowSec: nowSec)
    try expect(compactReport.hoursCompacted >= 6, "compacted all >14d device-hours (got \(compactReport.hoursCompacted))")
    try expect(compactReport.hotRowsDeleted > 0, "deleted hot >14d rows")

    let cutoffSec = Int(nowSec - 14 * 86_400)
    try await store.registryWriter.read { db in
        for tbl in ["hrSample", "gravitySample", "skinTempSample", "sleepStateSample", "stepSample", "rrInterval"] {
            let leftover = try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \(tbl) WHERE ts < ?", arguments: [cutoffSec]) ?? -1
            try expectEqual(leftover, 0, "post-compaction \(tbl) must have 0 hot rows older than 14d")
        }
    }

    // Re-snapshot ALL 8 RPCs + L2 readers post-compaction and assert exact parity!
    let postSnap = try await snapshotAll()
    for (k, preVal) in preSnap.sorted(by: { $0.key < $1.key }) {
        try expectEqual(postSnap[k], preVal, "A3 hydrated RPC parity mismatch for \(k)")
    }

    let postCounts = try await store.daoStorageCounts()
    try expectEqual(postCounts.hr, preCounts.hr, "A3 storageCounts.hr parity")
    try expectEqual(postCounts.rr, preCounts.rr, "A3 storageCounts.rr parity")
    try expectEqual(postCounts.skinTemp, preCounts.skinTemp, "A3 storageCounts.skinTemp parity")
    try expectEqual(postCounts.steps, preCounts.steps, "A3 storageCounts.steps parity")
    try expectEqual(postCounts.sleepState, preCounts.sleepState, "A3 storageCounts.sleepState parity")
    try expectEqual(postCounts.gravity, preCounts.gravity, "A3 storageCounts.gravity parity")
    try expect(postCounts.coldHourBlock >= 6, "A3 storageCounts.coldHourBlock > 0")

    let byteEst = try await store.storageByteEstimates()
    try expect((byteEst["coldHourBlock"] ?? 0) > 0, "storageByteEstimates attributes coldHourBlock bytes")

    let postRawCounts = Dictionary(uniqueKeysWithValues: try await store.rawSampleCountsByDevice(from: oldHour, to: oldHour2 + 3599))
    try expectEqual(postRawCounts, preRawCounts, "L2 rawSampleCountsByDevice parity post-compaction")

    let postStepDiag = try await store.stepDiagnosticMotionCounts(deviceId: devA, from: oldHour, to: oldHour + 3600)
    try expectEqual(postStepDiag.gravity, preStepDiag.gravity, "L2 stepDiagnosticMotionCounts.gravity parity")
    try expectEqual(postStepDiag.aux, preStepDiag.aux, "L2 stepDiagnosticMotionCounts.aux parity")

    let postEffort = await CoreRead.workoutEffort(
        start: workoutStart, end: workoutEnd, source: "manual", deviceId: devA, sport: "Running",
        hrMaxOverride: 190, age: 30, restingHr: 52, isAuthoritativeCessation: true, reader: reader
    )
    try expectEqual(postEffort?.hrr60, preEffort?.hrr60, "L2 CoreRead.recoveryTrace HRR-60s parity post-compaction")
    try expectEqual(postEffort?.hrrEndHr, preEffort?.hrrEndHr, "L2 CoreRead.recoveryTrace endHr parity post-compaction")
    try expectEqual(postEffort?.hrrRefusalReason, preEffort?.hrrRefusalReason, "L2 CoreRead.recoveryTrace refusal parity post-compaction")

    let postSri = await CoreRead.sleepRegularity(day: todayKey, windowDays: 28, reader: reader)
    try expectEqual(postSri, preSri, "L2 CoreRead.sleepRegularity 28d SRI parity post-compaction")

    // L1 O(1) coldAnalysisFingerprintSummary cache verification (0 block decodes on repeated calls + invalidation).
    WhoopStore.resetColdSummaryCacheStatsForTesting()
    let fp1 = try await store.analysisFingerprint()
    let s1 = WhoopStore.coldSummaryCacheStats()
    try expectEqual(s1.misses, 1, "L1 first analysisFingerprint populates cache (1 miss)")
    try expectEqual(s1.hits, 0, "L1 first call has 0 hits")
    try expect(s1.blocksDecoded >= 6, "L1 first call decoded compacted blocks")

    for _ in 0..<25 {
        let fpN = try await store.analysisFingerprint()
        try expectEqual(fpN, fp1, "L1 cached analysisFingerprint stays identical")
        _ = try await store.hrFingerprint()
        _ = try await store.daoStorageCounts()
    }
    let s2 = WhoopStore.coldSummaryCacheStats()
    try expectEqual(s2.misses, 1, "L1 repeated fingerprint/count calls incur 0 additional cache misses")
    try expectEqual(s2.blocksDecoded, s1.blocksDecoded, "L1 repeated calls decode 0 coldHourBlock blobs")
    try expectEqual(s2.hits, 75, "L1 75 subsequent reads hit the O(1) cold summary cache")

    // Deleting a device invalidates the cache immediately and updates counts cleanly.
    try await store.deleteAllData(deviceId: devLegacy)
    let afterDeleteCounts = try await store.daoStorageCounts()
    try expectEqual(afterDeleteCounts.rr, postCounts.rr - 1, "L1 deleteAllData invalidates cold summary cache immediately")
}

// MARK: - RC-H7.B1 Per-Line Food Provenance & Local LAN Vision Gate

@MainActor
private func testRcH7B1FoodLogCartProvenanceAndCustomVision() async throws {
    // 1. Verify new FoodLogEntry.Origin raw values ("voice", "photo") exist with 0 SQLite migrations.
    try expectEqual(FoodLogEntry.Origin(rawValue: "voice"), .voice, "FoodLogEntry.Origin voice rawValue")
    try expectEqual(FoodLogEntry.Origin(rawValue: "photo"), .photo, "FoodLogEntry.Origin photo rawValue")

    let tmpDir = FileManager.default.temporaryDirectory
        .appendingPathComponent("noop-rc-h7-b1-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmpDir) }

    HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
    defer { HostTimeZone.reset() }

    let dbPath = tmpDir.appendingPathComponent("b1-food.sqlite").path
    let rc = ShadowSession.start(path: dbPath, deviceId: "whoop-b1")
    try expectEqual(rc, 0, "ShadowSession.start for B1 food provenance")
    defer { ShadowSession.stop() }
    guard let (store, _) = ShadowSession.storeAndPath else {
        throw CheckFailure(message: "B1 ShadowSession store unavailable")
    }

    func encodeFoodItem(_ item: FoodItem) throws -> [String: Any] {
        let data = try JSONEncoder().encode(item)
        guard let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw CheckFailure(message: "Failed to encode FoodItem \(item.id)")
        }
        return obj
    }

    let salmon = FoodItem(
        id: "bls:T123000", source: .bls, name: "Lachs gegart", nameEn: "Salmon cooked",
        per100g: NutrientAmounts([.energyKcal: 208, .proteinG: 20, .carbsG: 0, .fatG: 13])
    )
    let oats = FoodItem(
        id: "bls:C133000", source: .bls, name: "Haferflocken", nameEn: "Rolled oats",
        per100g: NutrientAmounts([.energyKcal: 372, .proteinG: 13.5, .carbsG: 58.7, .fatG: 7.0])
    )
    let bar = FoodItem(
        id: "off:4008400404127", source: .off, name: "Protein Bar",
        per100g: NutrientAmounts([.energyKcal: 380, .proteinG: 30, .carbsG: 35, .fatG: 12]),
        barcode: "4008400404127"
    )
    let rice = FoodItem(
        id: "bls:C150000", source: .bls, name: "Reis gegart", nameEn: "Rice cooked",
        per100g: NutrientAmounts([.energyKcal: 130, .proteinG: 2.7, .carbsG: 28.0, .fatG: 0.3])
    )

    let eatenAt = utcEpoch(2026, 11, 28, 12, 30)
    let cartArgs: [String: Any] = [
        "at": eatenAt,
        "meal": "lunch",
        "origin": "label",
        "photoId": "cart-fallback-photo",
        "items": [
            ["item": try encodeFoodItem(salmon), "grams": 180.0, "origin": "photo", "photoId": "plate-42"],
            ["item": try encodeFoodItem(oats), "grams": 80.0, "origin": "voice"],
            ["item": try encodeFoodItem(bar), "grams": 60.0, "origin": "barcode", "photoId": "scan-99"],
            ["item": try encodeFoodItem(rice), "grams": 150.0],
        ],
    ]
    let cartArgsData = try JSONSerialization.data(withJSONObject: cartArgs)
    let cartArgsJson = String(data: cartArgsData, encoding: .utf8)!
    let logResp = await CoreCall.run("food.logCart", cartArgsJson)
    let logObj = try parseJSONDict(logResp)
    let loggedWire = logObj["entries"] as? [[String: Any]] ?? []
    try expectEqual(loggedWire.count, 4, "food.logCart returned 4 entries")

    // Verify wire output preserves per-line origin & photoId (and falls back cleanly to cart-level values).
    let byFoodId = Dictionary(uniqueKeysWithValues: loggedWire.compactMap { row -> (String, [String: Any])? in
        guard let fid = row["foodId"] as? String else { return nil }
        return (fid, row)
    })
    try expectEqual(byFoodId["bls:T123000"]?["origin"] as? String, "photo", "wire salmon origin == photo")
    try expectEqual(byFoodId["bls:T123000"]?["photoId"] as? String, "plate-42", "wire salmon photoId == plate-42")
    try expectEqual(byFoodId["bls:C133000"]?["origin"] as? String, "voice", "wire oats origin == voice")
    try expectEqual(byFoodId["bls:C133000"]?["photoId"] as? String, "cart-fallback-photo", "wire oats falls back to cart photoId")
    try expectEqual(byFoodId["off:4008400404127"]?["origin"] as? String, "barcode", "wire bar origin == barcode")
    try expectEqual(byFoodId["off:4008400404127"]?["photoId"] as? String, "scan-99", "wire bar photoId == scan-99")
    try expectEqual(byFoodId["bls:C150000"]?["origin"] as? String, "label", "wire rice falls back to cart origin == label")

    // Verify SQLite round-trip via WhoopStore preserves every origin & photoId cleanly.
    let stored = try await store.foodLogEntries(from: "2026-11-28", to: "2026-11-28")
    try expectEqual(stored.count, 4, "SQLite persisted 4 foodLogEntry rows")
    let storedByFoodId = Dictionary(uniqueKeysWithValues: stored.compactMap { e -> (String, FoodLogEntry)? in
        guard let fid = e.foodId else { return nil }
        return (fid, e)
    })
    try expectEqual(storedByFoodId["bls:T123000"]?.origin, .photo, "SQLite salmon origin == .photo")
    try expectEqual(storedByFoodId["bls:T123000"]?.photoId, "plate-42", "SQLite salmon photoId == plate-42")
    try expectEqual(storedByFoodId["bls:C133000"]?.origin, .voice, "SQLite oats origin == .voice")
    try expectEqual(storedByFoodId["off:4008400404127"]?.origin, .barcode, "SQLite bar origin == .barcode")
    try expectEqual(storedByFoodId["off:4008400404127"]?.photoId, "scan-99", "SQLite bar photoId == scan-99")
    try expectEqual(storedByFoodId["bls:C150000"]?.origin, .label, "SQLite rice origin == .label")

    let coffee = FoodLogEntry(id: "F-synthetic-coffee", loggedAt: utcEpoch(2026, 12, 2, 16, 53), day: "2026-12-02",
                              foodId: "fixture-coffee", name: "Black coffee, brewed", grams: 240,
                              per100g: ["caffeine_mg": 40, "salt_g": 0.005, "protein_g": 0.1],
                              totals: ["caffeine_mg": 96, "salt_g": 0.012, "protein_g": 0.24], origin: .search,
                              recipeId: "recipe", createdAt: 42, updatedAt: 84,
                              estimatedKeys: ["caffeine_mg"], photoId: "fixture-photo")
    try expectEqual(try await store.saveFoodLogEntries([coffee]), true, "Stored synthetic coffee")
    let selected = #"{"ids":["F-synthetic-coffee"]}"#
    let recipeJob = #"{"ids":["F-synthetic-coffee"],"name":"Morning coffee","recipeId":"retry-synthetic","servings":1}"#
    for _ in 0..<2 {
        let item = try parseJSONDict(await CoreCall.run("food.makeRecipe", recipeJob))
        try expectEqual(item["id"] as? String, "recipe:retry-synthetic", "Retry uses the same recipe without logging Food again")
    }
    try expectEqual(try await store.foodRecipes().filter { $0.id == "retry-synthetic" }.count, 1, "One saved recipe")
    let snapshot = try parseJSONDict(await CoreCall.run("food.snapshot", selected))
    guard let recovery = snapshot["entries"] as? [[String: Any]], recovery.count == 1 else {
        throw CheckFailure(message: "Food owner did not return the original coffee for Undo")
    }
    let restore = String(decoding: try JSONSerialization.data(withJSONObject: ["entries": recovery]), as: UTF8.self)
    _ = await CoreCall.run("food.delete", selected)
    try expectEqual(try await store.foodLogEntry(id: coffee.id), nil, "Deleted source")
    for expectedWrites in [1, 0] {
        let result = try parseJSONDict(await CoreCall.run("food.restore", restore))
        try expectEqual(result["inserted"] as? Int, expectedWrites, "Only missing food is a mutation")
        try expectEqual(try await store.foodLogEntries(from: coffee.day, to: coffee.day), [coffee], "Exact Food restore after receipt loss")
    }
    var corrected = coffee
    corrected.name = "Changed coffee"
    _ = try await store.saveFoodLogEntries([corrected])
    let conflict = try parseJSONDict(await CoreCall.run("food.restore", restore))
    try expectEqual(conflict["error"] as? String, "conflict", "Conflicting food is preserved")
    try expectEqual(try await store.foodLogEntry(id: coffee.id), corrected, "Concurrent food correction survives")
    _ = try await store.saveFoodLogEntries([coffee])
    let editArguments: [String: Any] = ["id": coffee.id, "grams": 360.0]
    let editResponse = try parseJSONDict(await CoreCall.run("food.edit",
        String(decoding: try JSONSerialization.data(withJSONObject: editArguments), as: UTF8.self)))
    func reverse(recovering: Bool) async throws -> [String: Any] {
        let values: [String: Any] = ["expected": editResponse["updatedVersion"] as Any,
                                    "previous": editResponse["previousVersion"] as Any, "recovering": recovering]
        let args = String(decoding: try JSONSerialization.data(withJSONObject: values), as: UTF8.self)
        return try parseJSONDict(await CoreCall.run("food.revertEdit", args))
    }
    let saved360 = try await store.foodLogEntry(id: coffee.id)
    try expectEqual(saved360?.grams, 360, "Save 360 g with fractional nutrient totals")
    let firstReversal = try await reverse(recovering: false)
    try expectEqual(firstReversal["changed"] as? Bool, true, "360 g edit must revert to the original 240 g")
    try expectEqual(try await store.foodLogEntry(id: coffee.id), coffee, "Restore every original Food field")
    let alreadyRestored = try await reverse(recovering: true)
    try expectEqual(alreadyRestored["changed"] as? Bool, false, "Lost acknowledgement must not write twice")
    var newer = saved360 ?? coffee
    newer.photoId = "new-photo"
    _ = try await store.saveFoodLogEntries([newer])
    let stale = try await reverse(recovering: true)
    try expectEqual(stale["error"] as? String, "conflict", "A newer version with the same grams must survive")
    try expectEqual(try await store.foodLogEntry(id: coffee.id), newer, "The later edit is untouched")
    _ = try await store.deleteFoodLogEntries(ids: [coffee.id])

    // Verify food.quick supports explicit origin="voice" and photoId, and defaults to "quick".
    let quickVoiceResp = await CoreCall.run("food.quick", #"{"name":"Protein shake","kcal":320,"proteinG":40,"carbsG":15,"fatG":8,"at":\#(eatenAt + 60),"origin":"voice"}"#)
    let quickVoiceEntries = (try parseJSONDict(quickVoiceResp))["entries"] as? [[String: Any]] ?? []
    try expectEqual(quickVoiceEntries.count, 1, "food.quick voice logged 1 entry")
    try expectEqual(quickVoiceEntries.first?["origin"] as? String, "voice", "food.quick preserves origin=voice")

    // Verify coach.acceptsPhotos relaxes to allow connected Local LAN Custom, OpenAI, Anthropic, and Gemini
    // while failing closed when coach is OFF or Custom is disconnected.
    defer {
        Task { @MainActor in
            _ = await CoreCall.run("coach.configure", #"{"enabled":false,"provider":"openai","customConnected":false,"key":""}"#)
        }
    }
    _ = await CoreCall.run("coach.configure", #"{"enabled":false,"provider":"custom","customConnected":true,"customBaseUrl":"http://192.168.1.42:11434/v1"}"#)
    let offAccepts = (try parseJSONDict(await CoreCall.run("coach.acceptsPhotos", "{}")))["accepts"] as? Bool
    try expectEqual(offAccepts, false, "coach.acceptsPhotos must be false when coach is OFF")
    let offFoodPhotos = (try parseJSONDict(await CoreCall.run("coach.foodPhotos", "{}")))["reads"] as? Bool
    try expectEqual(offFoodPhotos, false, "coach.foodPhotos must be false when coach is OFF")

    _ = await CoreCall.run("coach.configure", #"{"enabled":true,"provider":"custom","customConnected":false,"customBaseUrl":"http://192.168.1.42:11434/v1"}"#)
    let customDisconnected = (try parseJSONDict(await CoreCall.run("coach.acceptsPhotos", "{}")))["accepts"] as? Bool
    try expectEqual(customDisconnected, false, "coach.acceptsPhotos must be false when customConnected is false")
    let customDisconnectedFood = (try parseJSONDict(await CoreCall.run("coach.foodPhotos", "{}")))["reads"] as? Bool
    try expectEqual(customDisconnectedFood, false, "M1: coach.foodPhotos must fail closed when customConnected is false")

    _ = await CoreCall.run("coach.configure", #"{"enabled":true,"provider":"custom","customConnected":true,"customBaseUrl":"http://192.168.1.42:11434/v1"}"#)
    let customConnected = (try parseJSONDict(await CoreCall.run("coach.acceptsPhotos", "{}")))["accepts"] as? Bool
    try expectEqual(customConnected, true, "coach.acceptsPhotos must be true when customConnected is true")
    let customConnectedFood = (try parseJSONDict(await CoreCall.run("coach.foodPhotos", "{}")))["reads"] as? Bool
    try expectEqual(customConnectedFood, true, "M1: coach.foodPhotos must be true when customConnected is true")

    for provider in ["openai", "anthropic", "gemini"] {
        _ = await CoreCall.run("coach.configure", #"{"enabled":true,"provider":"\#(provider)","key":"sk-synthetic-test"}"#)
        let providerAccepts = (try parseJSONDict(await CoreCall.run("coach.acceptsPhotos", "{}")))["accepts"] as? Bool
        try expectEqual(providerAccepts, true, "coach.acceptsPhotos must be true for \(provider)")
        let providerFood = (try parseJSONDict(await CoreCall.run("coach.foodPhotos", "{}")))["reads"] as? Bool
        try expectEqual(providerFood, true, "M1: coach.foodPhotos must be true for configured \(provider)")
    }
    _ = await CoreCall.run("coach.configure", #"{"enabled":false,"provider":"openai","customConnected":false,"key":""}"#)
}

// MARK: - RC-H8 Lane 3: 100% English Food Search, Zero German Leakage & Combo Split

@MainActor
private func testRcH8Lane3EnglishFoodSearchAndZeroGermanLeakage() async throws {
    let savedLang = FoodCatalog.nameLanguage
    let savedResDir = FoodCatalog.resourceDirectory
    defer {
        FoodCatalog.nameLanguage = savedLang
        FoodCatalog.resourceDirectory = savedResDir
    }

    // 1. Default language is English ("en"), never hardcoded German ("de").
    try expectEqual(FoodCatalog.nameLanguage, "en", "FoodCatalog.nameLanguage must default to en")

    let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("noop-rch8-food-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmpDir) }

    // Wire resourceDirectory to bundled StrandCore resources + protocol schema so core.setResources works end-to-end.
    let resDir = tmpDir.appendingPathComponent("res", isDirectory: true)
    try FileManager.default.createDirectory(at: resDir, withIntermediateDirectories: true)
    let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent() // NoopCoreCheck
        .deletingLastPathComponent() // Sources
        .deletingLastPathComponent() // NoopCoreJNI
        .deletingLastPathComponent() // Packages
    let blsTsvSrc = repoRoot.appendingPathComponent("StrandCore/Sources/StrandCore/Resources/food-bls.tsv")
    let blsJsonSrc = repoRoot.appendingPathComponent("StrandCore/Sources/StrandCore/Resources/food-bls.json")
    let usdaTsvSrc = repoRoot.appendingPathComponent("StrandCore/Sources/StrandCore/Resources/food-usda.tsv")
    let usdaJsonSrc = repoRoot.appendingPathComponent("StrandCore/Sources/StrandCore/Resources/food-usda.json")
    let protoJsonSrc = repoRoot.appendingPathComponent("WhoopProtocol/Sources/WhoopProtocol/Resources/whoop_protocol.json")
    try FileManager.default.copyItem(at: blsTsvSrc, to: resDir.appendingPathComponent("food-bls.tsv"))
    try FileManager.default.copyItem(at: blsJsonSrc, to: resDir.appendingPathComponent("food-bls.json"))
    try FileManager.default.copyItem(at: usdaTsvSrc, to: resDir.appendingPathComponent("food-usda.tsv"))
    try FileManager.default.copyItem(at: usdaJsonSrc, to: resDir.appendingPathComponent("food-usda.json"))
    try FileManager.default.copyItem(at: protoJsonSrc, to: resDir.appendingPathComponent("whoop_protocol.json"))

    let homeDir = tmpDir.appendingPathComponent("home", isDirectory: true)
    try FileManager.default.createDirectory(at: homeDir, withIntermediateDirectories: true)

    let setResResp = await CoreCall.run("core.setResources", #"{"dir":"\#(resDir.path)","home":"\#(homeDir.path)","language":"en-AU"}"#)
    try expectEqual((try parseJSONDict(setResResp))["ok"] as? Bool, true, "core.setResources ok")
    try expectEqual(FoodCatalog.nameLanguage, "en", "en-AU resolves to en")

    // Verify core.setLanguage switches to de and back to en (and falls back non-de locales to en).
    _ = await CoreCall.run("core.setLanguage", #"{"language":"de-DE"}"#)
    try expectEqual(FoodCatalog.nameLanguage, "de", "de-DE resolves to de")
    _ = await CoreCall.run("core.setLanguage", #"{"language":"fr-FR"}"#)
    try expectEqual(FoodCatalog.nameLanguage, "en", "non-de locale falls back to en")

    let dbPath = tmpDir.appendingPathComponent("noop-core.sqlite").path
    try expectEqual(ShadowSession.start(path: dbPath, deviceId: "whoop-rch8-3"), 0, "ShadowSession.start")
    defer { ShadowSession.stop() }
    guard let (store, _) = ShadowSession.storeAndPath else {
        throw CheckFailure(message: "ShadowSession store unavailable")
    }

    // 2. Cold-start food.search works BEFORE calling food.prepare!
    let coldSearchResp = await CoreCall.run("food.search", #"{"query":"eggs on toast","limit":20}"#)
    let coldSearch = try parseJSONDict(coldSearchResp)
    let coldItems = coldSearch["items"] as? [[String: Any]] ?? []
    try expect(!coldItems.isEmpty, "Cold-start food.search(\"eggs on toast\") must return results")
    try expectEqual(coldItems.first?["name"] as? String, "Eggs on toast", "Top hit for 'eggs on toast'")
    let coldCombo = coldSearch["combo"] as? [String: Any]
    let coldParts = coldCombo?["parts"] as? [[String: Any]] ?? []
    try expectEqual(coldParts.count, 2, "'eggs on toast' must include 2-part combo suggestion")

    // Explicit prepare builds both USDA (primary English) and BLS (German & legacy compatibility) cleanly.
    let prepResp = await CoreCall.run("food.prepare", "{}")
    try expectEqual((try parseJSONDict(prepResp))["ok"] as? Bool, true, "food.prepare ok")

    let attrObj = try parseJSONDict(await CoreCall.run("food.attribution", "{}"))
    let usdaMeta = attrObj["usda"] as? [String: Any]
    try expectEqual(usdaMeta?["licence"] as? String, "CC0 1.0", "USDA FoodData Central licence must be CC0 1.0")
    try expect(((usdaMeta?["rows"] as? NSNumber)?.intValue ?? 0) >= 10_000, "USDA FNDDS+Foundation+SR catalog must carry >=10,000 foods")

    let germanUmlautSet = CharacterSet(charactersIn: "äöüßÄÖÜ")
    func search(_ q: String, limit: Int = 20) async throws -> (items: [[String: Any]], combo: [String: Any]?) {
        let escaped = q.replacingOccurrences(of: "\"", with: "\\\"")
        let raw = await CoreCall.run("food.search", #"{"query":"\#(escaped)","limit":\#(limit)}"#)
        let obj = try parseJSONDict(raw)
        let items = obj["items"] as? [[String: Any]] ?? []
        for item in items {
            let id = item["id"] as? String ?? ""
            let name = item["name"] as? String ?? ""
            try expect(!id.hasPrefix("bls:"),
                       "English search '\(q)' must use USDA/curated corpus, not German BLS row: \(id) \(name)")
            try expect(name.rangeOfCharacter(from: germanUmlautSet) == nil,
                       "Query '\(q)' leaked German umlaut/ß in display name: \(name)")
            try expect(!name.contains("\""),
                       "Query '\(q)' leaked quoted name: \(name)")
        }
        return (items, obj["combo"] as? [String: Any])
    }

    // Verify real USDA FNDDS / SR Legacy `fdc:*` items with household portion sizes appear in English search!
    let usdaLatte = try await search("coffee latte", limit: 15)
    let fdcLatte = usdaLatte.items.first { ($0["id"] as? String)?.hasPrefix("fdc:") == true }
    try expect(fdcLatte != nil, "Query 'coffee latte' must include official USDA FNDDS fdc:* entries")
    try expect(((fdcLatte?["servingG"] as? NSNumber)?.doubleValue ?? 0) > 0, "USDA FNDDS latte must carry household servingG")
    try expect(((fdcLatte?["servingLabel"] as? String)?.isEmpty == false), "USDA FNDDS latte must carry household servingLabel")

    let usdaBroccoli = try await search("broccoli", limit: 15)
    try expect(usdaBroccoli.items.contains { ($0["id"] as? String)?.hasPrefix("fdc:") == true },
               "Query 'broccoli' must surface official USDA fdc:* rows")

    let usdaQuinoa = try await search("quinoa", limit: 15)
    try expect(usdaQuinoa.items.contains { ($0["id"] as? String)?.hasPrefix("fdc:") == true },
               "Query 'quinoa' must surface official USDA fdc:* rows")

    // 3. Required everyday English queries return accurate, 100% English top results.
    let requiredQueries: [(query: String, mustContainInTop3: String)] = [
        ("eggs on toast", "eggs on toast"),
        ("avocado toast", "avocado toast"),
        ("flat white", "flat white"),
        ("oat flat white", "oat milk flat white"),
        ("greek yogurt", "greek yogurt"),
        ("greek yoghurt", "greek yogurt"),
        ("yoghurt", "yogurt"),
        ("protein shake", "protein shake"),
        ("whey protein", "whey protein"),
        ("latte", "latte"),
        ("cappuccino", "cappuccino"),
        ("scrambled eggs", "scrambled eggs"),
        ("poached eggs", "poached egg"),
        ("fried egg", "fried egg"),
        ("oatmeal", "oatmeal"),
        ("porridge", "porridge"),
        ("oats", "oat"),
        ("chicken breast", "chicken breast"),
        ("grilled salmon", "salmon"),
        ("chicken rice", "chicken and rice"),
        ("steak and rice", "steak and rice"),
        ("peanut butter", "peanut butter"),
        ("peanut butter on toast", "peanut butter on toast"),
        ("overnight oats", "overnight oats"),
        ("caesar salad", "caesar salad"),
        ("banana protein smoothie", "banana protein smoothie"),
        ("poke bowl", "poke bowl"),
        ("ground beef", "ground beef"),
        ("cilantro", "cilantro"),
        ("eggplant", "eggplant"),
        ("arugula", "arugula"),
        ("sourdough", "sourdough"),
        ("blueberries", "blueberr"),
        ("sweet potatoes", "sweet potato"),
        ("bananas", "banana"),
    ]
    for (q, expectedSub) in requiredQueries {
        let res = try await search(q, limit: 15)
        try expect(!res.items.isEmpty, "Query '\(q)' returned 0 results")
        let top3 = res.items.prefix(3).compactMap { ($0["name"] as? String)?.lowercased() }
        try expect(top3.contains(where: { $0.contains(expectedSub) }),
                   "Query '\(q)' top-3 \(top3) missing expected '\(expectedSub)'")
    }

    // 4. Zero German suffix false positives ("latte" NEVER puff pastry; "beer" NEVER strawberry cake; "ham" NEVER mushroom).
    let latteRes = try await search("latte", limit: 40)
    try expect(latteRes.items.allSatisfy {
        let n = ($0["name"] as? String ?? "").lowercased()
        return !n.contains("pastry") && !n.contains("puff") && !n.contains("crescent") && !n.contains("blatterteig")
    }, "Query 'latte' must NEVER return puff pastry/Blätterteig: \(latteRes.items.prefix(5).compactMap { $0["name"] })")

    let beerRes = try await search("beer", limit: 40)
    try expect(beerRes.items.allSatisfy {
        let n = ($0["name"] as? String ?? "").lowercased()
        return !n.contains("strawberry cake") && !n.contains("raspberry tart")
    }, "Query 'beer' must NEVER return German Erdbeerkuchen/Himbeertörtchen false positives")

    let hamRes = try await search("ham", limit: 40)
    try expect(hamRes.items.allSatisfy {
        let n = ($0["name"] as? String ?? "").lowercased()
        return !n.contains("mushroom") && !n.contains("champignon")
    }, "Query 'ham' must NEVER return German Champignon mushroom false positives")

    // 5. Staple ranking: "egg" beats Egg liqueur/nog, "milk" beats Milk chocolate, "toast" beats gluten-free.
    let eggTop3 = (try await search("egg", limit: 10)).items.prefix(3).compactMap { ($0["name"] as? String)?.lowercased() }
    try expect(eggTop3.allSatisfy { !$0.contains("liqueur") && !$0.contains("nog") && !$0.contains("pate") },
               "Query 'egg' top-3 must be real eggs, got \(eggTop3)")
    let milkTop3 = (try await search("milk", limit: 10)).items.prefix(3).compactMap { ($0["name"] as? String)?.lowercased() }
    try expect(milkTop3.allSatisfy { !$0.contains("chocolate") && !$0.contains("mushroom") },
               "Query 'milk' top-3 must be real milk, got \(milkTop3)")
    let toastTop3 = (try await search("toast", limit: 10)).items.prefix(3).compactMap { ($0["name"] as? String)?.lowercased() }
    try expect(toastTop3.allSatisfy { !$0.contains("gluten") },
               "Query 'toast' top-3 must not lead with gluten-free, got \(toastTop3)")

    // 6. Combo split suggestions work across multi-item phrases.
    for phrase in ["eggs on toast", "salmon and rice", "yogurt with berries", "banana and peanut butter"] {
        let res = try await search(phrase, limit: 10)
        let parts = (res.combo?["parts"] as? [[String: Any]]) ?? []
        try expectEqual(parts.count, 2, "Combo phrase '\(phrase)' must return 2 constituent parts")
        for p in parts {
            let g = (p["suggestedGrams"] as? NSNumber)?.doubleValue ?? 0
            try expect(g > 0, "Combo part for '\(phrase)' must have positive suggestedGrams")
        }
    }

    // 7. Zero German leakage on food.day, food.recents, food.habit, and food.nutrients for pre-existing German-named bls:* rows.
    let cal = Calendar.current
    var legacyEntries: [FoodLogEntry] = []
    for dayOffset in 0..<4 {
        let dayStr = String(format: "2026-11-%02d", 25 + dayOffset)
        let dayDate = WeightSeries.date(forDay: dayStr)!
        let breakfastAt = cal.date(bySettingHour: 8, minute: 0, second: 0, of: dayDate)!
        let ts = Int(breakfastAt.timeIntervalSince1970)
        legacyEntries.append(FoodLogEntry(
            id: "legacy-oats-\(dayOffset)", loggedAt: ts, day: dayStr, meal: "breakfast",
            foodId: "bls:C133000", name: "Hafer Flocken", grams: 80,
            per100g: ["energy_kcal": 348, "protein_g": 13.2, "iron_mg": 4.3],
            totals: ["energy_kcal": 278.4, "protein_g": 10.56, "iron_mg": 3.44],
            origin: .search, createdAt: ts, updatedAt: ts
        ))
        legacyEntries.append(FoodLogEntry(
            id: "legacy-bread-\(dayOffset)", loggedAt: ts + 60, day: dayStr, meal: "breakfast",
            foodId: "bls:B101000", name: "Vollkornbrot", grams: 60,
            per100g: ["energy_kcal": 210, "protein_g": 7.16, "fiber_g": 10.04],
            totals: ["energy_kcal": 126.0, "protein_g": 4.3, "fiber_g": 6.02],
            origin: .search, createdAt: ts, updatedAt: ts
        ))
    }
    try await store.saveFoodLogEntries(legacyEntries)

    let dayObj = try parseJSONDict(await CoreCall.run("food.day", #"{"day":"2026-11-28"}"#))
    let dayMeals = dayObj["meals"] as? [[String: Any]] ?? []
    let dayEntryNames = dayMeals.flatMap { ($0["entries"] as? [[String: Any]] ?? []).compactMap { $0["name"] as? String } }
    try expectEqual(Set(dayEntryNames), Set(["Oat flakes", "Wholemeal bread"]), "food.day must render English names")

    let recentsObj = try parseJSONDict(await CoreCall.run("food.recents", #"{"limit":10}"#))
    let recentItems = (recentsObj["items"] as? [[String: Any]] ?? []).compactMap { $0["item"] as? [String: Any] }
    let recentNames = recentItems.compactMap { $0["name"] as? String }
    try expectEqual(Set(recentNames), Set(["Oat flakes", "Wholemeal bread"]), "food.recents must render English names")
    try expect(recentItems.allSatisfy { ($0["nameEn"] as? String)?.isEmpty == false }, "food.recents must populate nameEn")

    let habitNow = Int(cal.date(bySettingHour: 8, minute: 30, second: 0, of: WeightSeries.date(forDay: "2026-11-29")!)!.timeIntervalSince1970)
    let habitObj = try parseJSONDict(await CoreCall.run("food.habit", #"{"day":"2026-11-29","now":\#(habitNow)}"#))
    let habitEntryNames = (habitObj["entries"] as? [[String: Any]] ?? []).compactMap { $0["name"] as? String }
    try expectEqual(Set(habitEntryNames), Set(["Oat flakes", "Wholemeal bread"]), "food.habit must render English names")

    let nutrObj = try parseJSONDict(await CoreCall.run("food.nutrients", #"{"day":"2026-11-28","sex":"male","age":35,"span":"week"}"#))
    let nutrRows = nutrObj["rows"] as? [[String: Any]] ?? []
    let topFoodNames = nutrRows.flatMap { ($0["topFoods"] as? [[String: Any]] ?? []).compactMap { $0["name"] as? String } }
    try expect(!topFoodNames.isEmpty, "food.nutrients topFoods must be non-empty")
    try expect(topFoodNames.allSatisfy { $0 != "Hafer Flocken" && $0 != "Vollkornbrot" },
               "food.nutrients topFoods must never leak German names: \(topFoodNames)")

    // 8. Sanitization cleans BLS typo & umlauts.
    try expectEqual(FoodItem.sanitizedEnglishName("Potatoe peeled, raw"), "Potato peeled, raw", "Potatoe typo fixed")
    try expectEqual(FoodItem.sanitizedEnglishName("Bergkäse (Alpine cheese) min. 45 %"), "Alpine cheese min. 45 %", "Bergkäse cleaned")
    try expectEqual(FoodItem.sanitizedEnglishName("Wickelklöße wrapped potato dumplings"), "Wrapped potato dumplings", "Wickelklöße cleaned")

    // 9. M2 + L1: AHEI-2010 FoodScore accurately scores USDA (`fdc:*`) and curated (`en:*`) single-letter group codes
    // via `food.week` RPC, and white potatoes (`K`) are never misclassified as vegetables (`G`).
    let fdcBroccoliItem = usdaBroccoli.items.first { ($0["id"] as? String)?.hasPrefix("fdc:") == true }!
    let fdcBroccoliId = fdcBroccoliItem["id"] as! String
    let usdaApple = try await search("apple raw", limit: 15)
    let fdcAppleId = (usdaApple.items.first { ($0["id"] as? String)?.hasPrefix("fdc:") == true }?["id"] as? String) ?? "en:apple"
    let usdaWhitePotato = try await search("white potato baked", limit: 15)
    let fdcPotatoItem = usdaWhitePotato.items.first { ($0["id"] as? String)?.hasPrefix("fdc:") == true }
    if let pGroup = fdcPotatoItem?["group"] as? String {
        try expectEqual(pGroup, "K", "L1: USDA white potato must have group K, not G")
    }
    let fdcPotatoId = (fdcPotatoItem?["id"] as? String) ?? "en:potato-baked"

    var usdaWeekEntries: [FoodLogEntry] = []
    for dayNum in 10...14 {
        let dayStr = String(format: "2026-10-%02d", dayNum)
        let lunchAt = cal.date(bySettingHour: 12, minute: 30, second: 0, of: WeightSeries.date(forDay: dayStr)!)!
        let ts = Int(lunchAt.timeIntervalSince1970)
        usdaWeekEntries.append(FoodLogEntry(
            id: "usda-veg-\(dayNum)", loggedAt: ts, day: dayStr, meal: "lunch",
            foodId: fdcBroccoliId, name: "Broccoli", grams: 160,
            per100g: ["energy_kcal": 35, "protein_g": 2.4],
            totals: ["energy_kcal": 56, "protein_g": 3.84],
            origin: .search, createdAt: ts, updatedAt: ts
        ))
        usdaWeekEntries.append(FoodLogEntry(
            id: "usda-pot-\(dayNum)", loggedAt: ts + 30, day: dayStr, meal: "lunch",
            foodId: fdcPotatoId, name: "Baked potato", grams: 200,
            per100g: ["energy_kcal": 93, "carbs_g": 21.2],
            totals: ["energy_kcal": 186, "carbs_g": 42.4],
            origin: .search, createdAt: ts, updatedAt: ts
        ))
        usdaWeekEntries.append(FoodLogEntry(
            id: "usda-fruit-\(dayNum)", loggedAt: ts + 60, day: dayStr, meal: "lunch",
            foodId: fdcAppleId, name: "Apple", grams: 160,
            per100g: ["energy_kcal": 52, "carbs_g": 13.8],
            totals: ["energy_kcal": 83.2, "carbs_g": 22.08],
            origin: .search, createdAt: ts, updatedAt: ts
        ))
        usdaWeekEntries.append(FoodLogEntry(
            id: "en-nuts-\(dayNum)", loggedAt: ts + 90, day: dayStr, meal: "snack",
            foodId: "en:almonds-raw", name: "Almonds, raw", grams: 28,
            per100g: ["energy_kcal": 579, "fat_g": 49.9],
            totals: ["energy_kcal": 162.1, "fat_g": 13.97],
            origin: .search, createdAt: ts, updatedAt: ts
        ))
    }
    try await store.saveFoodLogEntries(usdaWeekEntries)

    let weekObj = try parseJSONDict(await CoreCall.run("food.week", #"{"day":"2026-10-14","today":"2026-10-14","score":true,"sex":"male"}"#))
    let weekScore = weekObj["score"] as? [String: Any]
    try expect(weekScore != nil, "M2: food.week score must be non-nil for 5 USDA logged days")
    let scoreParts = weekScore?["parts"] as? [[String: Any]] ?? []
    let partByComp = Dictionary(uniqueKeysWithValues: scoreParts.compactMap { p -> (String, Double)? in
        guard let c = p["component"] as? String, let amt = (p["amountPerDay"] as? NSNumber)?.doubleValue else { return nil }
        return (c, amt)
    })
    try expectClose(partByComp["vegetables"] ?? 0, 2.0, tol: 0.05, "M2: USDA broccoli (160g/d) scores 2.0 veg portions and excludes white potato")
    try expectClose(partByComp["fruit"] ?? 0, 2.0, tol: 0.05, "M2: USDA/en apple (160g/d) scores 2.0 fruit portions")
    try expectClose(partByComp["nutsLegumes"] ?? 0, 1.0, tol: 0.05, "M2: en:almonds-raw (28g/d) scores 1.0 nut portion")
}

// FIX-1: a WHOOP 5/MG clamps R-R to exact 333 ms and 2,400 ms. On a scored WHOOP 5 transport (5, 7), with the
// strap's same-second heart rate under 100 bpm, the row is MARKED tsSuspect = 1 at ingest and, for rows already on
// disk, by v94-rr-whoop5-sentinel. Everything one condition away stays untouched; the migration is idempotent.
// Mirrors Android `Whoop5RRSqliteTest.whoop5Sentinel*`.
private func testFix1Whoop5RrSaturationSentinels() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("fix1-sentinel-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    let t0 = 1_790_000_000
    func marks(_ path: String, device: String) throws -> [[Int]] {
        try DatabaseQueue(path: path).read { db in
            try Row.fetchAll(db, sql: "SELECT ts, rrMs, tsSuspect FROM rrInterval WHERE deviceId = ? ORDER BY ts, rrMs",
                             arguments: [device])
                .map { [($0["ts"] as Int) - t0, $0["rrMs"] as Int, ($0["tsSuspect"] as Int?) ?? 0] }
        }
    }

    // 1. Ingest.
    let ingestPath = dir.appendingPathComponent("ingest.sqlite").path
    do {
        let store = try await WhoopStore(path: ingestPath)
        let hr = [70, 99, 100, 70, 70, 70, 70, 70, 70].enumerated().map { HRSample(ts: t0 + $0.offset, bpm: $0.element) }
        let rr = [
            RRInterval(ts: t0, rrMs: 333, srcChannel: .whoop5Historical),       // low sentinel: marked
            RRInterval(ts: t0, rrMs: 860, srcChannel: .whoop5Historical),       // real beat, same second
            RRInterval(ts: t0 + 1, rrMs: 2400, srcChannel: .whoop5Standard),    // high sentinel at 99 bpm: marked
            RRInterval(ts: t0 + 2, rrMs: 333, srcChannel: .whoop5Standard),     // 100 bpm: kept
            RRInterval(ts: t0 + 3, rrMs: 334, srcChannel: .whoop5Historical),   // not a sentinel
            RRInterval(ts: t0 + 4, rrMs: 2399, srcChannel: .whoop5Historical),  // not a sentinel
            RRInterval(ts: t0 + 5, rrMs: 333, srcChannel: .whoop5Realtime),     // channel 6 is never scored
            RRInterval(ts: t0 + 6, rrMs: 2400, srcChannel: .whoop4Historical),  // a WHOOP 4.0
            RRInterval(ts: t0 + 7, rrMs: 333),                                  // no transport label
            RRInterval(ts: t0 + 9, rrMs: 2400, srcChannel: .whoop5Historical),  // no heart rate that second
        ]
        _ = try await store.insert(Streams(hr: hr, rr: rr), deviceId: "my-whoop", clock: .strapClockRaw)
    }
    let ingested = try marks(ingestPath, device: "my-whoop")
    try expectEqual(ingested.count, 10, "FIX-1 ingest deletes nothing")
    try expectEqual(ingested.filter { $0[2] == 1 }.map { [$0[0], $0[1]] }, [[0, 333], [1, 2400]],
                    "FIX-1 ingest marks only a 333 / 2,400 ms WHOOP 5 beat under 100 bpm")

    // 2. v94 over rows banked before it, then again: same marks.
    let upgradePath = dir.appendingPathComponent("upgrade.sqlite").path
    _ = try await WhoopStore(path: upgradePath)
    let seed = """
        DELETE FROM grdb_migrations WHERE identifier = 'v94-rr-whoop5-sentinel';
        INSERT OR IGNORE INTO device (id, name) VALUES ('u1', 'WHOOP');
        INSERT OR IGNORE INTO hrSample (deviceId, ts, bpm) VALUES ('u1', \(t0), 70), ('u1', \(t0 + 1), 120),
            ('u1', \(t0 + 2), 70), ('u1', \(t0 + 3), 70), ('u1', \(t0 + 4), 70);
        INSERT OR IGNORE INTO rrInterval (deviceId, ts, rrMs, seq, ord, srcChannel) VALUES
            ('u1', \(t0), 333, 0, 0, 5), ('u1', \(t0 + 1), 333, 0, 0, 7), ('u1', \(t0 + 2), 2400, 0, 0, 7),
            ('u1', \(t0 + 3), 334, 0, 0, 5), ('u1', \(t0 + 4), 2400, 0, 0, 8);
        """
    let expected = [[0, 333, 1], [1, 333, 0], [2, 2400, 1], [3, 334, 0], [4, 2400, 0]]
    for pass in 1...2 {
        try await DatabaseQueue(path: upgradePath).write { db in try db.execute(sql: seed) }
        _ = try await WhoopStore(path: upgradePath)
        try expectEqual(try marks(upgradePath, device: "u1"), expected, "FIX-1 v94 marks stored sentinels (pass \(pass))")
    }
}

// FIX-1 cold tier: an hour `compactColdHours` moved into coldHourBlock BEFORE v94 holds an unmarked channel-5
// 333 ms sentinel. After v94 it must read exactly like the same hour left hot: the sentinel marked in the block,
// and rrIntervals and dayStreamFingerprint identical between the two stores.
private func testFix1ColdTierSentinelParity() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("fix1-cold-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    let hour = 1_790_000_000 / 3600 * 3600
    let now = Int64(hour + 30 * 86_400)
    let seed = """
        DELETE FROM grdb_migrations WHERE identifier = 'v94-rr-whoop5-sentinel';
        INSERT OR IGNORE INTO device (id, name) VALUES ('u1', 'WHOOP');
        INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('u1', \(hour + 10), 70), ('u1', \(hour + 11), 70),
            ('u1', \(hour + 12), 120);
        INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ord, srcChannel) VALUES
            ('u1', \(hour + 10), 860, 0, 0, 5), ('u1', \(hour + 11), 333, 0, 0, 5),
            ('u1', \(hour + 11), 870, 1, 1, 5), ('u1', \(hour + 12), 333, 0, 0, 5);
        """
    func open(_ name: String, compact: Bool) async throws -> (WhoopStore, String) {
        let path = dir.appendingPathComponent(name).path
        let first = try await WhoopStore(path: path)
        try await DatabaseQueue(path: path).write { db in try db.execute(sql: seed) }
        if compact {
            let report = try await first.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: now)
            try expectEqual(report.hoursCompacted, 1, "FIX-1 cold: the seed hour is compacted before v94")
            let preV94 = try await first.rrIntervals(deviceId: "u1", from: hour, to: hour + 3599, limit: 100)
            try expect(preV94.contains { $0.rrMs == 333 && $0.ts == hour + 11 },
                       "FIX-1 cold: before v94 the compacted sentinel is still scored (the gap this closes)")
        }
        return (try await WhoopStore(path: path), path)
    }
    let (hot, _) = try await open("hot.sqlite", compact: false)
    let (cold, coldPath) = try await open("cold.sqlite", compact: true)

    let block = try await DatabaseQueue(path: coldPath).read { db -> ColdHourBlock in
        let row = try Row.fetchOne(db, sql: "SELECT payload, sha256 FROM coldHourBlock WHERE deviceId = 'u1'")!
        return try ColdBlockCodec.decode(row["payload"] as Data, expectedSha256: row["sha256"] as String)
    }
    try expectEqual(block.rr.map { [$0.ts - Int64(hour), $0.rrMs, $0.tsSuspect ?? 0] },
                    [[10, 860, 0], [11, 333, 1], [11, 870, 0], [12, 333, 0]],
                    "FIX-1 cold: v94 marks only the resting sentinel inside the block")
    let hotRr = try await hot.rrIntervals(deviceId: "u1", from: hour, to: hour + 3599, limit: 100)
    let coldRr = try await cold.rrIntervals(deviceId: "u1", from: hour, to: hour + 3599, limit: 100)
    try expectEqual(hotRr.map { [$0.ts, $0.rrMs] }, [[hour + 10, 860], [hour + 11, 870], [hour + 12, 333]],
                    "FIX-1 hot: the resting sentinel is excluded, the 120 bpm 333 ms beat kept")
    try expectEqual(coldRr.map { [$0.ts, $0.rrMs] }, hotRr.map { [$0.ts, $0.rrMs] },
                    "FIX-1 cold: rrIntervals equal to the uncompacted hour")
    let hotPrint = try await hot.dayStreamFingerprint(deviceId: "u1", from: hour, to: hour + 3599)
    let coldPrint = try await cold.dayStreamFingerprint(deviceId: "u1", from: hour, to: hour + 3599)
    try expectEqual(coldPrint, hotPrint, "FIX-1 cold: dayStreamFingerprint equal to the uncompacted hour")
}

// FIX-1 cold tier, failure path: a corrupt coldHourBlock (payload that does not match its SHA-256) next to a valid
// compacted sentinel hour. v94 must still complete (the store opens), leave the corrupt row byte for byte, and mark
// the valid hour exactly as the same hour left hot.
private func testFix1ColdTierCorruptBlockIsSkipped() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("fix1-corrupt-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    let hour = 1_790_000_000 / 3600 * 3600
    let badHour = hour - 7 * 3600
    let now = Int64(hour + 30 * 86_400)
    let seed = """
        DELETE FROM grdb_migrations WHERE identifier = 'v94-rr-whoop5-sentinel';
        INSERT OR IGNORE INTO device (id, name) VALUES ('u1', 'WHOOP');
        INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('u1', \(hour + 10), 70), ('u1', \(hour + 11), 70);
        INSERT INTO rrInterval (deviceId, ts, rrMs, seq, ord, srcChannel) VALUES
            ('u1', \(hour + 10), 860, 0, 0, 5), ('u1', \(hour + 11), 333, 0, 0, 5), ('u1', \(hour + 11), 870, 1, 1, 5);
        """
    let corrupt = """
        INSERT INTO coldHourBlock (deviceId, hourTs, codecVersion, sampleCount, rrCount, payload, sha256)
        VALUES ('u1', \(badHour), \(ColdBlockCodec.currentVersion), 1, 1, X'00DEADBEEF', 'not-the-sha256');
        """
    let hotPath = dir.appendingPathComponent("hot.sqlite").path
    let coldPath = dir.appendingPathComponent("cold.sqlite").path
    _ = try await WhoopStore(path: hotPath)
    try await DatabaseQueue(path: hotPath).write { db in try db.execute(sql: seed) }
    let first = try await WhoopStore(path: coldPath)
    try await DatabaseQueue(path: coldPath).write { db in try db.execute(sql: seed) }
    let report = try await first.compactColdHours(olderThanDays: 14, maxHoursPerRun: 48, nowSec: now)
    try expectEqual(report.hoursCompacted, 1, "FIX-1 corrupt: the valid hour is compacted before v94")
    try await DatabaseQueue(path: coldPath).write { db in try db.execute(sql: corrupt) }

    let hot = try await WhoopStore(path: hotPath)
    let cold: WhoopStore
    do { cold = try await WhoopStore(path: coldPath) } catch {
        throw CheckFailure(message: "FIX-1 corrupt: v94 must not throw on a corrupt cold block (\(error))")
    }
    let (badRow, applied) = try await DatabaseQueue(path: coldPath).read { db in
        (try Row.fetchOne(db, sql: "SELECT payload, sha256 FROM coldHourBlock WHERE deviceId = 'u1' AND hourTs = ?",
                          arguments: [badHour])!,
         try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM grdb_migrations WHERE identifier = 'v94-rr-whoop5-sentinel')")!)
    }
    try expect(applied, "FIX-1 corrupt: v94 is recorded, so it never runs again")
    try expectEqual(badRow["payload"] as Data, Data([0x00, 0xDE, 0xAD, 0xBE, 0xEF]), "FIX-1 corrupt: payload untouched")
    try expectEqual(badRow["sha256"] as String, "not-the-sha256", "FIX-1 corrupt: sha256 untouched")
    let hotRr = try await hot.rrIntervals(deviceId: "u1", from: hour, to: hour + 3599, limit: 100)
    let coldRr = try await cold.rrIntervals(deviceId: "u1", from: hour, to: hour + 3599, limit: 100)
    try expectEqual(hotRr.map { [$0.ts, $0.rrMs] }, [[hour + 10, 860], [hour + 11, 870]],
                    "FIX-1 corrupt: the hot hour excludes its resting sentinel")
    try expectEqual(coldRr.map { [$0.ts, $0.rrMs] }, hotRr.map { [$0.ts, $0.rrMs] },
                    "FIX-1 corrupt: the valid compacted hour is marked like the hot hour")
}

@main
struct NoopCoreCheckMain {
    static func main() async {
        let suite: [(String, () async throws -> Void)] = [
            ("RC-H8.3 100% English Food Search, Zero German Leakage & Combo Split", testRcH8Lane3EnglishFoodSearchAndZeroGermanLeakage),
            ("RC-H7.B1 Per-Line Food Provenance & Local LAN Vision Gate", testRcH7B1FoodLogCartProvenanceAndCustomVision),
            ("RC-H7.A3 Hydrated Store RPCs, L1 O(1) Cold Cache & L2 Recovery/SRI Parity", testRcH7A3HydratedStoreRpcsL1CacheAndL2Parity),
            ("FIX-1 WHOOP 5 R-R 333 / 2,400 ms Saturation Sentinels & Idempotent v94", testFix1Whoop5RrSaturationSentinels),
            ("FIX-1 Cold-Tier Sentinel Parity: Hours Compacted Before v94 Read Like Hot Hours", testFix1ColdTierSentinelParity),
            ("FIX-1 Cold-Tier Corrupt Block: v94 Skips It, Opens the Store and Marks the Valid Hour", testFix1ColdTierCorruptBlockIsSkipped),
            ("RC-H6.3C Atomic v93 Indexes, Incremental Vacuum & Lossless Cold-Tier Archive", testRcH63cV93IndexesIncrementalVacuumAndColdTierArchive),
            ("RC-H6.2A Single-Pass V2 Lattice Reuse & Retained DayCycle Cache Invalidation", testRcH62aV2LatticeReuseAndRetainedDayCycleCache),
            ("RC-H6.2C Chunked BackupSnapshot, 90d Habitual Midsleep, Strict V18Aux & Non-Oura RR Parity", testRcH62cChunkedBackupHabitualWindowAndRrParity),
            ("RC-H6.1A Backstop Background Policy, Scoped CoreSql Revision & Owed/Foreground Coalescing", testRcH61aBackstopPolicyScopedSqlAndCoalescing),
            ("RC-H5.2A CoreCoachData Journal Writes Persist to noop-journal Without Mutating my-whoop", testRcH52aCoreCoachDataJournalWrites),
            ("RC-H4.1b Post-Offload Background Policy, CPU Cost Telemetry & Non-Hanging Receipt", testRcH41bPostOffloadBackgroundPolicyAndNonHangingReceipt),
            ("RC-H4.1a 6-Night Charge ln(RMSSD) ownNights & Cross-ID Parity", testRcH41aChargeLnRmssdSixNightsAndParity),
            ("RC-H4.1a CoreHealthExport Delta Ledger & hc| Isolation", testRcH41aCoreHealthExportDeltaLedger),
            ("S6 forced versus incremental stored scores and sidecars", testIncrementalStore),
            ("S6 scoped END durable receipts", testScopedReceipt),
            ("T-1 HostTimeZone & DST Plumbing", testHostTimeZoneDST),
            ("W2 T-1 Recovery Soft Cap, Discordance Guard & ln-HRV", testRecoveryW2T1AndLnHRV),
            ("Fever Night Skip-and-Hold", testFeverSkipAndHold),
            ("EXP-B3 DaytimeStress 30s MG Gate & No-Gravity Mask", testDaytimeStressExpB3),
            ("StrainScorer Dropout Gap, Modality Gate & AutoWorkoutDetector", testStrainAndAutoWorkout),
            ("VitalBands Directional, IllnessSignalEngine & SleepDebt Gap Decay", testVitalBandsIllnessAndSleepDebt),
            ("WhoopExportImporter & WhoopImporter P1 Fixes", testWhoopImporterP1),
            ("End-to-End Core RPCs, Split-ID Baselines, Persisted HRmax & Backup", testEndToEndCoreRPCsAndPersistence),
            ("Audit Regressions: Non-UTC HostTimeZone Alignment (LiveEffort, SleepDebt, DaytimeStress)", testNonUtcHostTimeZoneAlignment),
            ("Audit Regressions: DailyAnalysis vs CoreRead Fever Guard, Shared Epochs & Weight Calendar", testDailyAnalysisFeverEpochAndCalendarParity),
            ("Battery Source: Kotlin DAO SQL, Swift Insert, Same-Second Multi-Source & Backup Round-Trip", testBatterySourceProvenanceAndRoundTrip),
            ("Timestamp Provenance (v92-ts-source) & Dual-Value Coexistence (#92, #93, #94, #101)", testTimestampProvenanceAndDualValueCoexistence),
            ("W5.2 HRV/RHR Parity Oracle, 900-Day Baseline Safety & Stale-Shadow Clear (#66)", testW52HrvRhrOracleBaselineSafetyAndRefusalClear),
            ("W5.2 E11 Swift store transport selection", testW52E11TransportProjection),
            ("W5.5 Effort Curve Freeze, Parity Oracles, Strict HRR-60s & Read-Only RPCs (#69)", testW55EffortOraclesAndRPCs),
            ("W5.4 Charge Provenance, Missing Reasons, Shadow Challengers & Store Round-Trip (#68)", testW54ChargeProvenanceOraclesAndStore),
            ("W5.3 Sleep Provenance Oracles, Byte-Identity, Store Round-Trip & S04/S07/S08/S12 (#67)", testW53SleepProvenanceOraclesStoreAndLifecycle),
            ("S4 workout decoupling input attribution", testS4WorkoutEvidence),
            ("S5 MG 50.38.1.0 contact, cache sidecars and A/B restage", testMGContactPolicy),
            ("S5 historical spread RR source frame", testMGSpreadFrameAdmission),
            ("S5 RR source assignment against forward histories", testMGFrameAssignmentAgainstForwardHistories),
            ("S5 unmatched OFF retains its tail", testMGUnmatchedOffRecovery),
            ("S5 active A/B HR-only restage", { try await testMGHeartRateOnlyRestage() }),
            ("S5 active A/B HR-only night before next-day gravity", { try await testMGHeartRateOnlyRestage(nextDayMotion: true) }),
            ("S5 Perth wake-confirmed overlap heal", testMGConfirmedOverlapHeal),
            ("S4 effective gravity, wear veto and per-request commit result", testS4GravityAndWriteWitness),
            ("S4 exact sleep override integers and atomic rekey", testSleepOverrideIntegerRekey),
            ("WRITES P1 fused session found after a sport edit", testFusedSessionFoundAfterSportEdit),
            ("WRITES P2 totals-only night edit keeps its stages", { try testTotalsOnlyNightEditKeepsStages() }),
            ("WRITES P3 kept original and edited-day Rest", testSleepEditBaseAndEditedDayRest),
            ("S4 Rest Mode storage class and atomic rekey validation", testRestModeRekeyValidation),
            ("S4 owner policy, civil travel and merged journal replay", testOwnerPolicyAndJournalReplay),
            ("MG Wave 2 clasp journal replay and GRDB commit", testClaspJournalReplay),
            ("W5.3 Sleep Bench Swift Emitter (Synthetic Corpus -> epochs.jsonl)", testW53SleepBenchEmitEpochs),
            ("Food times read in the host zone (UTC+8 and UTC-5): 07:30 breakfast, copy-to-day, pacing", testFoodTimesReadInHostZone),
            ("Caller-owned demo writes no days or heart rate, and the nap only once", testCallerOwnedDemoWritesOnlyTheNapOnce),
            ("Today's Effort: day and series agree on the logical day, before and after 04:00", testTodayEffortDayAndSeriesAgree),
            ("Today's Effort: timing of effortAsShown over a full day of 1 Hz heart rate", testTodayEffortTiming),
            ("BIO-2: diagnostic nightly HRV helper & rc-h16 Malik-mean sessionAvgHRV parity", testNightlyHrvSub20JitterGateAndMean),
            ("BIO-3: -8 h westward timezone jump preserves 21-day historical night keys", testDailyAnalysisWestwardTzJump21DayPersistence),
            ("R5-11: a forwarded workout peak in hrmax_effective heals on upgrade, once, and only when never manual", testR511HrmaxJournalHeal),
            ("R5-14b D30: a forwarded hrmax_effective with no heart rate at all heals in one pass", testD30HrmaxHealWithoutHeartRate),
            ("R5-14b: 1,000 fixed-seed days agree across math.hrMax, math.strain, the day curve and the core scorer", testR514bStrainUnificationProperty),
            ("R5-14b: read.dayEffort's curve ends on the day's Effort on 23 h, 24 h and 25 h days", testR514bDayEffortCurveEndToEnd),
            ("R5-14c: effort.curve2438.v2 goldens: no false-zero day, workouts bit-identical to v1, static and additive", testR514cRecipeGoldens),
            ("R5-14c: the recipe pass re-scores computed days once and never an imported WHOOP row", testR514cRecipeUpgradeRescore),
        ]

        var passed = 0
        var failed = 0
        for (name, body) in suite {
            do {
                try await body()
                print("PASS: \(name)")
                passed += 1
            } catch {
                print("FAIL: \(name) -> \(error)")
                failed += 1
            }
        }
        print("Summary: \(passed) passed, \(failed) failed (\(suite.count) total)")
        if failed > 0 {
            exit(1)
        }
    }
}

/// Three days of brisk walking (140 bpm bursts between 70 bpm) under a max-HR journal a v0.2.0 install wrote from a
/// forwarded 205 bpm workout peak, then the upgrade pass. Synthetic streams only.
@MainActor
private func testR511HrmaxJournalHeal() async throws {
    let nowTs = Int(Date().timeIntervalSince1970)
    let offset = noonAnchoredFixedOffsetSec(for: nowTs)
    HostTimeZone.configure(tzId: nil, tzOffsetSec: offset, transitions: nil)
    defer { HostTimeZone.reset() }
    let midnight = nowTs - ((nowTs + offset) % 86_400 + 86_400) % 86_400
    let days = (0...2).map { HostTimeZone.dayKey(forEpoch: midnight - $0 * 86_400) }   // D-0, D-1, D-2
    let deviceId = "my-whoop", computedId = "my-whoop-noop"
    let key = DailyAnalysis.hrmaxEffectiveKey

    func seeded() async throws -> WhoopStore {
        let store = try await WhoopStore.inMemory()
        var hr: [HRSample] = []
        for k in 0...2 {
            let walk = midnight - k * 86_400 + 8 * 3600
            hr += (0..<7200).map { HRSample(ts: walk + $0, bpm: ($0 / 240) % 2 == 0 ? 140 : 70) }
        }
        _ = try await store.insert(Streams(hr: hr), deviceId: deviceId, clock: .strapClockRaw)
        // v0.2.0: the app forwarded the peak as the setting, so the core journaled and scored with it.
        let poisoned = CoreAnalysis.Profile(age: 31, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 205)
        _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: poisoned, settings: .standard, days: 3)
        return store
    }
    func effort(_ store: WhoopStore, _ day: String) async throws -> Double? {
        try await store.dailyMetrics(deviceId: computedId, from: day, to: day).first?.strain
    }
    func journal(_ store: WhoopStore) async throws -> [Int] {
        try await store.metricSeries(deviceId: computedId, key: key, from: "0000-01-01", to: "9999-12-31")
            .map { Int($0.value.rounded()) }
    }
    let upgraded = CoreAnalysis.Profile(age: 31, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0)

    // 1. The poisoned install: every day scores low (v1: 0.0; v2 counts the sub-floor walking at 0.30) and the journal
    //    holds the peak.
    let store = try await seeded()
    var poisonedEffort: [String: Double] = [:]
    for day in days { poisonedEffort[day] = try await effort(store, day) ?? -1 }
    let poisonedJournal = try await journal(store)
    try expect(poisonedJournal.contains(205), "R5-11 poisoned journal holds the forwarded peak")

    // 2. Upgrade: a backstop tick with an unchanged raw watermark still runs the heal and re-scores every day.
    var backstop = CoreAnalysis.Settings.standard
    backstop.backstop = true
    backstop.hrMaxNeverManual = true
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: upgraded, settings: backstop, days: 3)
    for day in days {
        let value = try await effort(store, day) ?? 0
        try expect(value > (poisonedEffort[day] ?? .infinity), "R5-11 healed \(day) scores above its poisoned \(value)")
    }
    let healed = try await journal(store)
    try expect(!healed.isEmpty && healed.allSatisfy { $0 == 0 }, "R5-11 every journal entry is healed to 0: \(healed)")

    // 3. The next backstop tick has nothing to heal and nothing new: no loop, no re-score.
    let fingerprints = try await store.dayScanFingerprints(deviceId: computedId, from: "0000-01-01", to: "9999-12-31")
    let rows = try await store.dailyMetrics(deviceId: computedId, from: "0000-01-01", to: "9999-12-31")
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: upgraded, settings: backstop, days: 3)
    try expectEqual(try await store.dayScanFingerprints(deviceId: computedId, from: "0000-01-01", to: "9999-12-31"),
                    fingerprints, "R5-11 second backstop re-scores no day")
    try expectEqual(try await store.dailyMetrics(deviceId: computedId, from: "0000-01-01", to: "9999-12-31"), rows,
                    "R5-11 second backstop leaves every row")
    try expectEqual(try await journal(store), healed, "R5-11 second backstop writes no journal entry")

    // 4. Control: a wearer who once set a max HR keeps their journal; the past day stays scored with it.
    let control = try await seeded()
    var manual = CoreAnalysis.Settings.standard
    manual.hrMaxNeverManual = false
    _ = await CoreAnalysis.run(store: control, deviceId: deviceId, profile: upgraded, settings: manual, days: 3)
    try expectEqual(try await effort(control, days[2]), poisonedEffort[days[2]], "R5-11 control D-2 stays scored with its setting")
    let controlJournal = try await journal(control)
    try expect(controlJournal.contains(205), "R5-11 control journal keeps the 205 entry")
}

/// D30: a store whose journal holds a v0.2.0 forwarded peak but no raw heart rate at all. The pass has no day to persist,
/// and still has to commit the heal, or every later pass repeats a forced one. Synthetic only.
@MainActor
private func testD30HrmaxHealWithoutHeartRate() async throws {
    let nowTs = Int(Date().timeIntervalSince1970)
    let offset = noonAnchoredFixedOffsetSec(for: nowTs)
    HostTimeZone.configure(tzId: nil, tzOffsetSec: offset, transitions: nil)
    defer { HostTimeZone.reset() }
    let midnight = nowTs - ((nowTs + offset) % 86_400 + 86_400) % 86_400
    let days = (0...2).map { HostTimeZone.dayKey(forEpoch: midnight - $0 * 86_400) }
    let deviceId = "my-whoop", computedId = "my-whoop-noop"
    let key = DailyAnalysis.hrmaxEffectiveKey
    func poisoned() async throws -> WhoopStore {
        let store = try await WhoopStore.inMemory()
        _ = try await store.upsertMetricSeries(days.map { MetricPoint(day: $0, key: key, value: 205) }, deviceId: computedId)
        return store
    }
    func journal(_ store: WhoopStore) async throws -> [Int] {
        try await store.metricSeries(deviceId: computedId, key: key, from: "0000-01-01", to: "9999-12-31")
            .map { Int($0.value.rounded()) }
    }
    let profile = CoreAnalysis.Profile(age: 31, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0)
    var heal = CoreAnalysis.Settings.standard
    heal.backstop = true
    heal.hrMaxNeverManual = true

    let store = try await poisoned()
    let before = try await journal(store)
    try expect(before.contains(205), "D30 poisoned journal holds the forwarded peak")
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile, settings: heal, days: 3)
    let healed = try await journal(store)
    try expect(healed.count == before.count && healed.allSatisfy { $0 == 0 },
               "D30 pass 1 heals every entry with no heart rate: \(healed)")
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile, settings: heal, days: 3)
    try expectEqual(try await journal(store), healed, "D30 pass 2 has nothing to heal and writes nothing")

    let control = try await poisoned()
    var manual = heal
    manual.hrMaxNeverManual = false
    _ = await CoreAnalysis.run(store: control, deviceId: deviceId, profile: profile, settings: manual, days: 3)
    let kept = try await journal(control)
    try expect(kept.contains(205), "D30 control (once set by hand) keeps the 205 entry: \(kept)")
}

/// R5-14c `effort.curve2438.v2` goldens (`R5-14-LOCAL-CALIBRATION.md` §6.5 traces, 1 Hz, RHR 50, HRmax 186), on 0–21.
/// The curve is v1's; only day readings below 50 %HRR outside workouts move, from 0 to 0.30 of their weight. Synthetic.
private func testR514cRecipeGoldens() async throws {
    try expectEqual(StrainScorer.effortRecipeId, "effort.curve2438.v2", "R5-14c recipe id")
    try expectEqual(StrainScorer.effortOutsideWorkoutSubFloorWeight, 0.30, "R5-14c sub-floor weight")
    /// Contiguous 1 Hz segments `(seconds, bpm)` from `start`.
    func trace(_ segments: [(Int, Int)], start: Int = 0) -> [HRSample] {
        var ts = start, out: [HRSample] = []
        for (seconds, bpm) in segments {
            out += (0..<seconds).map { HRSample(ts: ts + $0, bpm: bpm) }
            ts += seconds
        }
        return out
    }
    func score(_ hr: [HRSample], _ li: StrainScorer.LowIntensity) -> StrainScorer.EffortResult {
        StrainScorer.score(hr, maxHR: 186, restingHR: 50, lowIntensity: li)
    }
    func strain21(_ r: StrainScorer.EffortResult) -> Double { r.load.map { StrainScorer.effortScore21(load: $0) } ?? -1 }
    /// v1, written out: every credited reading at its full weight, in order (a 1 Hz workout credits 1 s each).
    func v1WorkoutLoad(_ hr: [HRSample]) -> Double {
        var load = 0.0
        for i in hr.indices {
            let gap = i + 1 < hr.count ? hr[i + 1].ts - hr[i].ts : (i > 0 ? hr[i].ts - hr[i - 1].ts : 1)
            guard gap > 0 && gap <= StrainScorer.maxSampleGapSeconds || i + 1 == hr.count else { continue }
            let x = min(100, max(0, (Double(hr[i].bpm) - 50) / 136 * 100))
            load += StrainScorer.effortWeight(pctHRR: x) * (Double(gap) / 60.0)
        }
        return load
    }

    // G1 desk day and G2 unlogged brisk walk: no false zero (v1 scored both 0.000, every reading uncounted).
    let desk = score(trace([(8 * 3600, 48), (16 * 3600, 70)]), .countedIn([]))
    try expect(abs(strain21(desk) - 1.657) <= 0.005, "R5-14c G1 desk day \(strain21(desk))")
    try expectEqual(desk.uncountedLowIntensity, 86_400, "R5-14c G1 every reading sub-floor outside a workout")
    let walk = score(trace([(8 * 3600, 48), (7 * 3600, 70), (2 * 3600, 115), (7 * 3600, 70)]), .countedIn([]))
    try expect(abs(strain21(walk) - 6.469) <= 0.005, "R5-14c G2 unlogged walk \(strain21(walk))")

    // G3, G4, G6, G8 workouts (`.counted`): v1's numbers, and v1's load bit for bit.
    let g3 = trace([(900, 150), (900, 160), (900, 170)])
    let g4 = trace([(7200, 140)])
    let g6 = trace([(600, 160)]) + trace([(600, 160)], start: 1200)
    let g8 = trace([(3600, 110)])
    for (label, hr, v1) in [("G3", g3, 15.533), ("G4", g4, 15.964), ("G6", g6, 11.374)] {
        let r = score(hr, .counted)
        try expectEqual(r.load, v1WorkoutLoad(hr), "R5-14c \(label) workout load is v1's bit for bit")
        try expect(abs(strain21(r) - v1) <= 0.0005, "R5-14c \(label) workout \(strain21(r)) == v1 \(v1)")
        try expectEqual(r.value, score(hr, .countedIn([hr[0].ts ..< hr[hr.count - 1].ts + 1])).value,
                        "R5-14c \(label) the day inside its workout reads the workout")
    }
    let lifting = StrainScorer.strengthLoad(modality: .strengthLifting, userRpe: 8, minutes: 60)
    try expectEqual(lifting, 0.11 * 8 * 60, "R5-14c G8 rated lifting load")
    try expectEqual(StrainScorer.strengthLoad(modality: .strengthLifting, userRpe: nil, minutes: 60), 0,
                    "R5-14c an unrated lifting session adds nothing (no imputed RPE)")
    try expectEqual(StrainScorer.strengthLoad(modality: .cardio, userRpe: 8, minutes: 60), 0, "R5-14c rated cardio adds nothing")
    let g8r = StrainScorer.score(g8, maxHR: 186, restingHR: 50, lowIntensity: .counted, strengthLoad: lifting)
    try expect(abs(strain21(g8r) - 11.324) <= 0.0005, "R5-14c G8 rated lifting workout \(strain21(g8r))")

    // G5: several walks on one day add up. Readings are weighed one by one, so a span set's load is the sum of
    // what each span adds over the day with none (inclusion-exclusion, exact to rounding).
    var g5Segments: [(Int, Int)] = [(8 * 3600, 48)]
    var walks: [Range<Int>] = []
    var at = 8 * 3600
    for _ in 0..<4 {
        g5Segments += [(3 * 3600, 70), (1800, 110)]
        walks.append((at + 3 * 3600) ..< (at + 3 * 3600 + 1800))
        at += 3 * 3600 + 1800
    }
    g5Segments.append((86_400 - at, 70))
    let g5 = trace(g5Segments)
    let none = score(g5, .countedIn([])).load ?? -1
    let all = score(g5, .countedIn(walks)).load ?? -1
    let added = try walks.map { w -> Double in (score(g5, .countedIn([w])).load ?? -1) - none }.reduce(0, +)
    try expect(abs(all - (none + added)) <= 1e-9, "R5-14c G5 the walks add: \(all) vs \(none + added)")
    try expect(all > none, "R5-14c G5 logged walks count in full")

    // Static weights (FTO): reordering equal-length sub-floor segments outside workouts moves nothing.
    let parts = [(3600, 60), (3600, 70), (3600, 80), (3600, 90), (3600, 100)]
    let base = score(trace(parts), .countedIn([]))
    var maxDelta = 0.0
    var rng = SplitMix64(state: 0x5214_C000)
    for _ in 0..<50 {
        var shuffled = parts
        for i in stride(from: shuffled.count - 1, to: 0, by: -1) { shuffled.swapAt(i, rng.int(0...i)) }
        let r = score(trace(shuffled), .countedIn([]))
        maxDelta = max(maxDelta, abs((r.value ?? -1) - (base.value ?? -1)))
        try expect(abs((r.load ?? -1) - (base.load ?? -1)) <= 1e-9, "R5-14c reordered day load \(r.load ?? -1)")
    }
    try expectEqual(maxDelta, 0, "R5-14c path independence max delta")

    // G7: 300 s is below the gate under either recipe.
    try expect(score(trace([(300, 120)]), .countedIn([])).value == nil, "R5-14c G7 gated")
    print("R5-14c goldens (0–21): G1 " + String(format: "%.3f", strain21(desk)) + ", G2 " + String(format: "%.3f", strain21(walk))
          + ", G3 " + String(format: "%.3f", strain21(score(g3, .counted))) + ", G5 " + String(format: "%.3f", StrainScorer.effortScore21(load: all))
          + String(format: ", path-independence max delta %.6f", maxDelta))
}

/// R5-14c upgrade: a store scored under `effort.curve2438.v1` (brisk-walk days at 0.0 with their raw heart rate, D-1 and
/// D-30 past the 21-day window, signed `effortMethod=curve2438`) and an imported WHOOP day (8.4, no raw heart rate).
/// A cancelled pass leaves no mark; pass 1 re-scores both computed days under v2 and leaves the import bit-exact; pass 2
/// re-derives nothing and writes nothing. An empty store converges. Synthetic only.
@MainActor
private func testR514cRecipeUpgradeRescore() async throws {
    let nowTs = Int(Date().timeIntervalSince1970)
    let offset = noonAnchoredFixedOffsetSec(for: nowTs)
    HostTimeZone.configure(tzId: nil, tzOffsetSec: offset, transitions: nil)
    defer { HostTimeZone.reset() }
    let midnight = nowTs - ((nowTs + offset) % 86_400 + 86_400) % 86_400
    let walkDay = HostTimeZone.dayKey(forEpoch: midnight - 86_400)
    let oldWalkDay = HostTimeZone.dayKey(forEpoch: midnight - 30 * 86_400)
    let importedDay = HostTimeZone.dayKey(forEpoch: midnight - 5 * 86_400)
    let deviceId = "my-whoop", computedId = "my-whoop-noop"
    let profile = CoreAnalysis.Profile(age: 31, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0)
    let store = try await WhoopStore.inMemory()
    // On D-1 and D-30: a quiet night at 52 bpm, then a two-hour walk at 100 bpm (below 50 %HRR), every second.
    for back in [1, 30] {
        let night = midnight - back * 86_400 + 2 * 3600
        _ = try await store.insert(Streams(hr: (0..<(6 * 3600)).map { HRSample(ts: night + $0, bpm: 52) }
                                           + (0..<7200).map { HRSample(ts: night + 8 * 3600 + $0, bpm: 100) }),
                                   deviceId: deviceId, clock: .strapClockRaw)
    }
    let imported = DailyMetric(day: importedDay, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil,
                               lightMin: nil, disturbances: nil, restingHr: nil, avgHrv: nil, recovery: nil,
                               strain: 8.4, exerciseCount: nil)
    _ = try await store.upsertDailyMetrics([imported], deviceId: deviceId)
    var backstop = CoreAnalysis.Settings.standard
    backstop.backstop = true
    var history = CoreAnalysis.Settings.standard
    history.historyRescore = true
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile, settings: history, days: 3)
    try expectEqual(store.coreHostStateString(forKey: DailyAnalysis.strainRecipeKey), "effort.curve2438.v2",
                    "R5-14c a fresh store is marked without a recipe pass")

    // Wind the store back to v1: the day's stored Effort 0.0, its signature v1's, and no recipe mark.
    for day in [walkDay, oldWalkDay] {
        let scored = try await store.dailyMetrics(deviceId: computedId, from: day, to: day).first?.strain ?? 0
        try expect(scored > 0, "R5-14c the walk day \(day) scores under v2: \(scored)")
    }
    func windBack() async throws {
        _ = try await store.updateDailyStrains([(day: walkDay, strain: 0.0), (day: oldWalkDay, strain: 0.0)],
                                               deviceId: computedId)
        let prints = try await store.dayScanFingerprints(deviceId: computedId, from: "0000-01-01", to: "9999-12-31")
        _ = try await store.upsertDayScanFingerprints(prints.values.map { f in
            DayScanFingerprint(day: f.day, ownerId: f.ownerId, hrCount: f.hrCount, hrMaxTs: f.hrMaxTs,
                               nightlySkinC: f.nightlySkinC, traits: f.traits, inputRevision: f.inputRevision,
                               deviceRevision: f.deviceRevision, scoringVersion: f.scoringVersion,
                               semanticSignature: f.semanticSignature?.replacingOccurrences(
                                of: "effortMethod=effort.curve2438.v2", with: "effortMethod=curve2438"))
        }, deviceId: computedId)
        store.setCoreHostState(nil, forKey: DailyAnalysis.strainRecipeKey)
    }
    let v2Prints = try await store.dayScanFingerprints(deviceId: computedId, from: "0000-01-01", to: "9999-12-31")
    try expect(v2Prints.values.contains { $0.semanticSignature?.contains("effortMethod=effort.curve2438.v2") == true },
               "R5-14c computed days carry their recipe")
    try await windBack()

    // A cancelled pass marks nothing, so the recipe pass is still owed.
    let cancelled = Task { @MainActor in
        _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile, settings: backstop, days: 3)
    }
    cancelled.cancel()
    await cancelled.value
    try expect(store.coreHostStateString(forKey: DailyAnalysis.strainRecipeKey) == nil, "R5-14c a cancelled pass leaves no mark")
    try await windBack()   // whatever the cancelled pass reached

    // Pass 1: the launch backstop (3-day window) re-scores every computed day with raw heart rate; the import is not touched.
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile, settings: backstop, days: 3)
    for day in [walkDay, oldWalkDay] {
        let upgraded = try await store.dailyMetrics(deviceId: computedId, from: day, to: day).first?.strain ?? 0
        try expect(upgraded > 0, "R5-14c pass 1 re-scores the v1 walk day \(day): \(upgraded)")
    }
    try expectEqual(store.coreHostStateString(forKey: DailyAnalysis.strainRecipeKey), "effort.curve2438.v2",
                    "R5-14c pass 1 marks the recipe")
    let importedAfter = try await store.dailyMetrics(deviceId: deviceId, from: importedDay, to: importedDay).first?.strain
    try expectEqual(importedAfter?.bitPattern, 8.4.bitPattern, "R5-14c the imported WHOOP day stays 8.4 bit for bit")
    let overImported = try await store.dailyMetrics(deviceId: computedId, from: importedDay, to: importedDay)
    try expect(overImported.isEmpty, "R5-14c no computed row appears over the imported day")

    // Pass 2: nothing to re-score, nothing written.
    let prints = try await store.dayScanFingerprints(deviceId: computedId, from: "0000-01-01", to: "9999-12-31")
    let computedRows = try await store.dailyMetrics(deviceId: computedId, from: "0000-01-01", to: "9999-12-31")
    let importedRows = try await store.dailyMetrics(deviceId: deviceId, from: "0000-01-01", to: "9999-12-31")
    _ = await CoreAnalysis.run(store: store, deviceId: deviceId, profile: profile, settings: backstop, days: 3)
    try expectEqual(try await store.dayScanFingerprints(deviceId: computedId, from: "0000-01-01", to: "9999-12-31"),
                    prints, "R5-14c pass 2 re-derives no day")
    try expectEqual(try await store.dailyMetrics(deviceId: computedId, from: "0000-01-01", to: "9999-12-31"),
                    computedRows, "R5-14c pass 2 writes no computed row")
    try expectEqual(try await store.dailyMetrics(deviceId: deviceId, from: "0000-01-01", to: "9999-12-31"),
                    importedRows, "R5-14c pass 2 writes no imported row")

    // An empty store has no older day: it owes no recipe pass, and after two passes it still holds no computed day.
    let empty = try await WhoopStore.inMemory()
    for _ in 0..<2 {
        _ = await CoreAnalysis.run(store: empty, deviceId: deviceId, profile: profile, settings: backstop, days: 3)
    }
    let emptyPrints = try await empty.dayScanFingerprints(deviceId: computedId, from: "0000-01-01", to: "9999-12-31")
    try expect(emptyPrints.values.allSatisfy { $0.semanticSignature?.contains("effortMethod=effort.curve2438.v2|") == true },
               "R5-14c an empty store converges on v2")
    try expectEqual(empty.coreHostStateString(forKey: DailyAnalysis.strainRecipeKey), "effort.curve2438.v2",
                    "R5-14c an empty store is marked once read, so it never owes a recipe pass")
}

/// A fixed-seed generator (SplitMix64), so every run draws the same synthetic days.
private struct SplitMix64 {
    var state: UInt64
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
    mutating func int(_ range: ClosedRange<Int>) -> Int { range.lowerBound + Int(next() % UInt64(range.count)) }
    mutating func chance(_ percent: Int) -> Bool { int(0...99) < percent }
}

/// What Android prints for a stored Effort: `GooseLogic.effortToWhoopStrain` then `formatStrain`.
private func shownStrain(_ effort: Double?) -> String {
    effort.map { String(format: "%.1f", min(max($0 * 0.21, 0), 21)) } ?? "—"
}

/// R5-14b: 1,000 synthetic days (23 h, 24 h and 25 h; 119/120/121/599/601 s dropouts; <30 and >250 bpm spikes; days
/// without heart rate; sub-50 %HRR walking; 0, 1 or several overlapping or adjacent workouts on sample edges; lifting
/// with and without RPE; manual, measured, Gellish and fallback HRmax). Each crosses the doors Android reads
/// (`math.hrMax`, `math.strain`) and the day curve, and must equal the core's own scorer exactly.
@MainActor
private func testR514bStrainUnificationProperty() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("noop-r514b-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    try expectEqual(ShadowSession.start(path: dir.appendingPathComponent("core.sqlite").path, deviceId: "whoop-999"), 0,
                    "R5-14b session")
    defer { ShadowSession.stop() }
    guard let (store, _) = ShadowSession.storeAndPath else { throw CheckFailure(message: "R5-14b store unavailable") }

    var rng = SplitMix64(state: 0x5214_B000)
    let dropouts = [119, 120, 121, 599, 601]
    var sources: [String: Int] = [:]
    var zeroDays = 0, refusedDays = 0, curvePoints = 0, quietZeroDays = 0
    // The largest gap seen between a door's answer and the core's, on the 0–100 axis (nil against a value is infinite).
    var maxDelta = 0.0
    func delta(_ a: Double?, _ b: Double?) -> Double {
        a == nil && b == nil ? 0 : abs((a ?? .infinity) - (b ?? -.infinity))
    }
    // A mirror left by an earlier check would answer for the measured level; this check sets the store's own.
    CoreAnalysis.clearInMemoryHostCache()
    let started = Date()
    for i in 0..<1000 {
        let length = [82_800, 86_400, 90_000][i % 3]
        let start = 1_741_496_400 + i * 100_000, end = start + length
        let rhr = Double(rng.int(42...78))

        // Every 20th day has no heart rate; every 20th from the 10th is a quiet day below 50 %HRR with no workout.
        let quiet = i % 20 == 10
        var hr: [HRSample] = []
        if i % 20 != 0 {
            var ts = start + rng.int(0...900)
            while ts < end {
                let bpm: Int
                switch quiet ? 2 : rng.int(0...19) {
                case 0: bpm = rng.int(0...29)
                case 1: bpm = rng.int(251...300)
                case 2...11: bpm = rng.int(Int(rhr)...Int(rhr) + (quiet ? 15 : 45))
                default: bpm = rng.int(110...200)
                }
                hr.append(HRSample(ts: ts, bpm: bpm))
                ts += rng.chance(3) ? dropouts[rng.int(0...4)] : rng.int(1...90)
            }
        }
        var spans: [Range<Int>] = []
        for _ in 0..<(quiet ? 0 : rng.int(0...3)) {
            let from = (rng.chance(30) ? spans.last?.upperBound : nil)
                ?? (hr.isEmpty ? start + rng.int(0...length - 7200) : hr[rng.int(0...hr.count - 1)].ts)
            let to = hr.first(where: { $0.ts >= from + rng.int(600...5400) })?.ts ?? min(end, from + 3600)
            if from < to { spans.append(from..<to) }
        }
        let strength = rng.chance(20)
            ? StrainScorer.strengthLoad(modality: .strengthLifting, userRpe: rng.chance(50) ? Double(rng.int(1...10)) : nil,
                                        minutes: Double(rng.int(10...90)))
            : 0

        // HRmax: manual, measured (a decayed level above the formula), Gellish, fallback (no age).
        let state = i % 4
        let age = state == 3 ? 0 : rng.int(18...80)
        let overrideBpm = state == 0 ? rng.int(160...210) : 0
        let level = state == 1
            ? MaxHeartRate.Level(bpm: (MaxHeartRate.gellish(age: Double(age)) ?? 190) + Double(rng.int(10...200)) / 10,
                                 confirmedOn: "2025-01-01").stored
            : nil
        store.setCoreHostState(level, forKey: MaxHeartRate.measuredLevelKey)
        let resolved = CoreAnalysis.passHRmax(overrideBpm: overrideBpm, age: age, storedLevel: level)
        let wireMax = try parseJSONDict(await CoreCall.run("math.hrMax", #"{"hrMaxOverride":\#(overrideBpm),"age":\#(age)}"#))
        try expectEqual(wireMax["bpm"] as? Int, resolved.wholeBpm, "R5-14b \(i) math.hrMax bpm")
        try expectEqual(wireMax["source"] as? String, resolved.source.rawValue, "R5-14b \(i) math.hrMax source")
        sources[resolved.source.rawValue, default: 0] += 1

        // Day Strain: Android's wire (whole-bpm HRmax, `[start, end)` spans) against the pass's scorer.
        func wire(_ samples: [HRSample], _ extra: String) async throws -> Double? {
            let hrJson = samples.map { "[\($0.ts),\($0.bpm)]" }.joined(separator: ",")
            let args = #"{"hr":[\#(hrJson)],"maxHR":\#(resolved.wholeBpm),"restingHR":\#(rhr)\#(extra)}"#
            return (try parseJSONDict(await CoreCall.run("math.strain", args))["value"] as? NSNumber)?.doubleValue
        }
        var dayExtra = spans.isEmpty ? "" : #","workoutSpans":["#
            + spans.map { "[\($0.lowerBound),\($0.upperBound)]" }.joined(separator: ",") + "]"
        if strength > 0 { dayExtra += #","strengthLoad":\#(strength)"# }
        let dayWire = try await wire(hr, dayExtra)
        let dayCore = StrainScorer.strain(hr, maxHR: resolved.bpm, restingHR: rhr, lowIntensity: .countedIn(spans),
                                          strengthLoad: strength)
        maxDelta = max(maxDelta, delta(dayWire, dayCore))
        try expectEqual(dayWire, dayCore, "R5-14b \(i) day Strain over the wire")
        try expectEqual(shownStrain(dayWire), shownStrain(dayCore), "R5-14b \(i) day Strain as shown")
        if dayCore == nil { refusedDays += 1 } else if dayCore == 0 { zeroDays += 1; if quiet { quietZeroDays += 1 } }

        // Workout Strain: the whole workout counted, as a saved or live workout is scored.
        for span in spans {
            let inSpan = hr.filter { span.contains($0.ts) }
            let workoutWire = try await wire(inSpan, #","counted":true"#)
            let workoutCore = StrainScorer.score(inSpan, maxHR: resolved.bpm, restingHR: rhr, lowIntensity: .counted).value
            maxDelta = max(maxDelta, delta(workoutWire, workoutCore))
            try expectEqual(workoutWire, workoutCore, "R5-14b \(i) workout Strain over the wire")
            try expectEqual(shownStrain(workoutWire), shownStrain(workoutCore), "R5-14b \(i) workout Strain as shown")
        }

        // The chronograph: built from the trace in reverse (so its one clip and sort must hold), each point checked
        // against an independent score of the whole trace over `[start, t)`, ending on the day's Effort exactly.
        func score(_ samples: [HRSample], _ window: Range<Int>) -> StrainScorer.EffortResult {
            StrainScorer.score(samples, window: window, maxHR: resolved.bpm, maxHRSource: resolved.source.rawValue,
                               restingHR: rhr, lowIntensity: .countedIn(spans))
        }
        let curve = CoreRead.effortCurve(Array(hr.reversed()), from: start, to: end, maxHR: resolved.bpm, restingHR: rhr,
                                         lowIntensity: .countedIn(spans))
        try expectEqual(curve.count, (length + CoreRead.curveStepSeconds - 1) / CoreRead.curveStepSeconds,
                        "R5-14b \(i) one curve point per five minutes")
        for point in curve {
            let independent = score(hr, start..<Int(point[0])).value ?? 0
            maxDelta = max(maxDelta, delta(point[1], independent))
            try expectEqual(point[1], independent, "R5-14b \(i) curve point at \(Int(point[0])) is the prefix's own score")
        }
        // `.enforce` drops the <30 / >250 bpm spikes before interval accounting: the one pass must agree there too.
        if i % 10 == 1 {
            let cuts = curve.map { Int($0[0]) }
            let enforced = StrainScorer.effortCurve(hr, start: start, cuts: cuts, maxHR: resolved.bpm, restingHR: rhr,
                                                    lowIntensity: .countedIn(spans), validity: .enforce)
            for (t, value) in zip(cuts, enforced) {
                let independent = StrainScorer.score(hr, window: start..<t, maxHR: resolved.bpm, restingHR: rhr,
                                                     lowIntensity: .countedIn(spans), validity: .enforce).value ?? 0
                maxDelta = max(maxDelta, delta(value, independent))
                try expectEqual(value, independent, "R5-14c \(i) enforced curve point at \(t)")
            }
            curvePoints += cuts.count
        }
        try expectEqual(curve.last?[0], Double(end), "R5-14b \(i) curve ends at the window end")
        try expectEqual(shownStrain(curve.last?[1]), shownStrain(score(hr, start..<end).value ?? 0),
                        "R5-14b \(i) curve end as shown")
        curvePoints += curve.count
    }
    store.setCoreHostState(nil, forKey: MaxHeartRate.measuredLevelKey)
    try expect(["override", "measured", "gellish", "default"].allSatisfy { (sources[$0] ?? 0) >= 200 },
               "R5-14b covers every HRmax source: \(sources)")
    // v2 (R5-14c): a quiet day below 50 %HRR is no longer a false 0.0; refused days stay refused.
    try expect(quietZeroDays == 0 && refusedDays > 0, "R5-14c no quiet day scores 0.0 (\(quietZeroDays)), refused \(refusedDays)")
    try expectEqual(maxDelta, 0, "R5-14c max delta (curve, wire and core agree bit for bit)")
    print("R5-14b property: 1000 days, sources \(sources.sorted { $0.key < $1.key }), 0.0 days \(zeroDays), "
          + "refused \(refusedDays), curve points \(curvePoints), "
          + String(format: "max delta %.6f, %.1f s", maxDelta, Date().timeIntervalSince(started)))
}

/// The store door itself: `read.dayEffort` with `curve` on New York's 23 h, 24 h and 25 h days. Synthetic only.
private func testR514bDayEffortCurveEndToEnd() async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("noop-r514b-e2e-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer {
        HostTimeZone.reset()
        try? FileManager.default.removeItem(at: dir)
    }
    HostTimeZone.configure(tzId: "America/New_York")
    let store = try await WhoopStore(path: dir.appendingPathComponent("test.sqlite").path)
    let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
    var hr: [HRSample] = []
    // Every 5 s on New York's 23 h, 24 h and 25 h days; every second on a fourth, the strap's live rate.
    for (day, every) in [("2025-03-09", 5), ("2025-06-10", 5), ("2025-11-02", 5), ("2025-06-11", 1)] {
        guard let b = HostTimeZone.dayBoundsEpoch(forDayKey: day) else { throw CheckFailure(message: "bounds \(day)") }
        hr += stride(from: b.start, to: b.end, by: every).map { HRSample(ts: $0, bpm: ($0 / 1800) % 3 == 0 ? 150 : 72) }
    }
    try await store.insert(Streams(hr: hr), deviceId: "my-whoop", clock: .strapClockRaw)
    for (day, hours) in [("2025-03-09", 23), ("2025-06-10", 24), ("2025-11-02", 25), ("2025-06-11", 24)] {
        let started = Date()
        guard let out = await CoreRead.dayEffort(day: day, hrMaxOverride: 0, age: 35, restingHr: 58, curve: true,
                                                 reader: reader),
              let curve = out.curve else { throw CheckFailure(message: "R5-14b \(day) read.dayEffort curve") }
        try expectEqual(out.windowEnd - out.windowStart, hours * 3600, "R5-14b \(day) window length")
        try expectEqual(curve.count, hours * 12, "R5-14b \(day) one point per five minutes")
        try expectEqual(curve.last, [Double(out.windowEnd), out.effort.value ?? -1], "R5-14b \(day) curve ends on the day's Effort")
        try expect((out.effort.value ?? 0) > 0, "R5-14b \(day) scores")
        let seconds = Date().timeIntervalSince(started)
        let plainStarted = Date()
        _ = await CoreRead.dayEffort(day: day, hrMaxOverride: 0, age: 35, restingHr: 58, reader: reader)
        print("R5-14b \(day): \(out.effort.samplesTotal) samples, curve \(curve.count) points in "
              + String(format: "%.2f s (%.2f s without the curve)", seconds, Date().timeIntervalSince(plainStarted)))
        // Each point independently: the store's own trace scored over `[windowStart, t)` with the day's yardstick.
        let dayHr = hr.filter { $0.ts >= out.windowStart && $0.ts < out.windowEnd }
        for point in curve {
            let t = Int(point[0])
            let own = StrainScorer.score(dayHr, window: out.windowStart..<t, maxHR: out.effort.hrMax,
                                         restingHR: 58, lowIntensity: .countedIn([])).value ?? 0
            try expectEqual(point[1], own, "R5-14b \(day) curve point at \(t)")
        }
    }
    let plain = await CoreRead.dayEffort(day: "2025-06-10", hrMaxOverride: 0, age: 35, reader: reader)
    try expect(plain?.curve == nil, "R5-14b the curve is computed only when asked for")
}

/// Noon today: after every demo night has ended, so a check seeds the same days at any hour.
func demoNoonToday() -> Date {
    Calendar.current.date(bySettingHour: 12, minute: 0, second: 0, of: Date()) ?? Date()
}

private func testCallerOwnedDemoWritesOnlyTheNapOnce() async throws {
    let store = try await WhoopStore.inMemory()
    let now = demoNoonToday()
    let nowTs = Int(now.timeIntervalSince1970)
    let first = try await CoreDemo.seedIfEmpty(store: store, deviceId: "my-whoop", now: now, appOwnsHistory: true)
    try expectEqual(first, 0, "caller-owned demo writes no days")
    let days = try await store.dailyMetrics(deviceId: "my-whoop-noop", from: "0000-01-01", to: "9999-12-31")
    try expect(days.isEmpty, "no daily rows")
    let hr = try await store.hrSamples(deviceId: "my-whoop", from: nowTs - 3 * 86_400, to: nowTs + 86_400, limit: 1)
    try expect(hr.isEmpty, "no heart rate from the core")
    try expect(store.coreHostStateString(forKey: "demo.nap.v1") != nil, "nap marked written")
    // A later launch (a day on) must not write it again.
    store.setCoreHostState(nil, forKey: "demo.nap.v1")
    _ = try await CoreDemo.seedIfEmpty(store: store, deviceId: "my-whoop", now: now, appOwnsHistory: true)
    try expect(store.coreHostStateString(forKey: "demo.nap.v1") != nil, "control: without the marker it writes")
    let again = try await CoreDemo.seedIfEmpty(store: store, deviceId: "my-whoop", now: now.addingTimeInterval(86_400), appOwnsHistory: true)
    try expectEqual(again, 0, "marker present: returns before writing")
}

/// Today's Effort has one owner: `day(_:)` and `series(.effort)` return the live score floored at the stored
/// row for the LOGICAL day (rolls at 04:00), against one `now`; every other day is its stored row.
@MainActor
private func testTodayEffortDayAndSeriesAgree() async throws {
    HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
    defer { HostTimeZone.reset() }
    // (now, logical today, the day before it, a calendar day that already has a row after midnight)
    let cases: [(label: String, hour: Int, minute: Int, today: String, before: String)] = [
        ("02:30 (before the rollover)", 2, 30, "2026-01-14", "2026-01-13"),
        ("15:00 (after the rollover)", 15, 0, "2026-01-15", "2026-01-14"),
    ]
    for c in cases {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let now = Date(timeIntervalSince1970: TimeInterval(utcEpoch(2026, 1, 15, c.hour, c.minute)))
        let win = LiveEffortScore.window(now: now)
        let hr = (0..<3_600).map { HRSample(ts: win.from + 600 + $0, bpm: 150) }
        try await store.insert(Streams(hr: hr), deviceId: "my-whoop", clock: .strapClockRaw)
        let past = "2026-01-10"
        _ = try await store.upsertDailyMetrics([
            effortRow(past, 33.0),
            effortRow(c.before, 1.0),
            effortRow(c.today, 1.0),
            // The calendar day after the logical one: its own row, outside the live window.
            effortRow("2026-01-15", c.today == "2026-01-15" ? 1.0 : 2.0),
        ], deviceId: "my-whoop-noop")
        let live = await CoreRead.liveEffort(reader: reader, hrMaxOverride: 0, age: StrainScorer.defaultAge,
                                             restingHr: 55, storedEffort: 1.0, now: now)
        try expect((live ?? 0) > 1.0, "\(c.label): the heart rate earns more than the stored 1.0")
        let day = await CoreRead.day(c.today, reader: reader, now: now)
        let series = await CoreRead.series(.effort, from: past, to: "2026-01-15", reader: reader, now: now)
        let byDay = Dictionary(series.map { ($0.day, $0.value) }, uniquingKeysWith: { a, _ in a })
        try expectEqual(day?.effort, live, "\(c.label): day(today) is the live score")
        try expectEqual(byDay[c.today], live, "\(c.label): series(today) equals day(today)")
        try expectEqual(byDay[past], 33.0, "\(c.label): a past day is its stored row")
        if c.today != "2026-01-15" {
            try expectEqual(byDay["2026-01-15"], 2.0,
                            "\(c.label): a calendar-today row past the logical day does not get yesterday's live score")
            try expectEqual(byDay[c.before], 1.0, "\(c.label): the day before keeps its stored row")
        }
    }
}

private func effortRow(_ day: String, _ strain: Double) -> DailyMetric {
    DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil,
        disturbances: nil, restingHr: 55, avgHrv: nil, recovery: nil, strain: strain, exerciseCount: nil)
}

private func testFoodTimesReadInHostZone() throws {
    defer { HostTimeZone.reset() }
    for id in ["Asia/Singapore", "America/Bogota", "Pacific/Tongatapu"] {
        HostTimeZone.configure(tzId: id)
        let cal = HostTimeZone.calendar
        func at0730(_ day: String) throws -> Date {
            let noon = try require(HostTimeZone.noon(forDayKey: day), "noon \(day)")
            return try require(cal.date(bySettingHour: 7, minute: 30, second: 0, of: noon), "07:30 \(day)")
        }
        func hm(_ d: Date) -> [Int] {
            let p = cal.dateComponents([.hour, .minute], from: d)
            return [p.hour ?? -1, p.minute ?? -1]
        }
        let breakfast = try at0730("2026-12-05")
        try expectEqual(hm(breakfast), [7, 30], "\(id) 07:30 reads back at 07:30 local")
        try expectEqual(StoreReader.localDayKey(breakfast), "2026-12-05", "\(id) lands on the local day")
        try expect(FoodLog.MealKind.around(breakfast) == .breakfast, "\(id) 07:30 is breakfast, not snack")
        let source = FoodLogEntry(id: "e", loggedAt: Int(try at0730("2026-12-04").timeIntervalSince1970), day: "2026-12-04",
                                  foodId: nil, name: "Oats", grams: 100, per100g: ["energy_kcal": 100],
                                  totals: ["energy_kcal": 100], origin: .search, createdAt: 0, updatedAt: 0)
        let copy = try require(FoodLog.copies(of: [source], toDays: ["2026-12-05"]).first, "copy")
        try expectEqual(copy.day, "2026-12-05", "\(id) copy lands on the target day")
        try expectEqual(hm(Date(timeIntervalSince1970: TimeInterval(copy.loggedAt))), [7, 30], "\(id) copy keeps 07:30 local")
        let start = try require(HostTimeZone.startOfDayEpoch(forDayKey: "2026-12-05"), "start")
        let noon = Date(timeIntervalSince1970: TimeInterval(start + 12 * 3600))
        try expectClose(DietActiveDay.elapsedFraction(day: "2026-12-05", now: noon), 0.5, tol: 1e-9, "\(id) half the local day at local noon")
        // Day keys read their own weekday: two Mondays are Monday (weekday 2) in every zone, also at UTC+13.
        let mondays = DietTrainingDays.usualWeekdays(logged: ["2026-11-30", "2026-12-07"], today: try require(HostTimeZone.noon(forDayKey: "2026-12-08"), "today"))
        try expectEqual(mondays, [2], "\(id) a Monday key is a Monday")
    }
    try testFoodHoursAcrossDaylightSaving()
}

/// Sydney clocks went forward on 2026-10-04: a breakfast eaten the week before keeps its hour, and a copy of it
/// forward lands at the same local time, with the transition table the Android host supplies.
private func testFoodHoursAcrossDaylightSaving() throws {
    HostTimeZone.configure(tzId: "Australia/Sydney", transitions: [[1_767_225_600 - 365 * 86_400, 36_000], [1_791_043_200, 39_600]])
    defer { HostTimeZone.reset() }
    let eaten = Date(timeIntervalSince1970: 1_790_890_200)            // 2026-10-02 07:30 at +10
    try expect(FoodLog.MealKind.around(Date(timeIntervalSince1970: 1_790_813_700)) == .breakfast, "10:15 at +10 is still breakfast after the change")
    let source = FoodLogEntry(id: "e", loggedAt: Int(eaten.timeIntervalSince1970), day: "2026-10-02", foodId: nil, name: "Oats",
                              grams: 100, per100g: ["energy_kcal": 100], totals: ["energy_kcal": 100], origin: .search,
                              createdAt: 0, updatedAt: 0)
    let copy = try require(FoodLog.copies(of: [source], toDays: ["2026-10-06"], now: Date(timeIntervalSince1970: 1_791_300_000)).first, "copy")
    try expectEqual(copy.loggedAt, 1_791_232_200, "copy across the change is 07:30 at +11")
    try expectEqual(copy.day, "2026-10-06", "copy day across the change")
}

private func require<T>(_ value: T?, _ label: String) throws -> T {
    guard let value else { throw CheckFailure(message: "missing \(label)") }
    return value
}

/// Timing only: `day(today)` (which runs `effortAsShown`) over a logical day of heart rate at the density a strap
/// gives (1 Hz, 23 h worn), cold then warm. Prints milliseconds; fails only if the answer is wrong.
@MainActor
private func testTodayEffortTiming() async throws {
    HostTimeZone.configure(tzId: "UTC", tzOffsetSec: 0, transitions: nil)
    defer { HostTimeZone.reset() }
    let store = try await WhoopStore.inMemory()
    let reader = StoreReader(store: store, activeDeviceId: "my-whoop", registeredWhoopIds: [])
    let now = Date(timeIntervalSince1970: TimeInterval(utcEpoch(2026, 1, 15, 23, 0)))
    let win = LiveEffortScore.window(now: now)
    var bpm = 60
    let hr = (win.from..<win.to).map { ts -> HRSample in
        bpm = 60 + Int(95 * abs(sin(Double(ts - win.from) / 5_400.0)))
        return HRSample(ts: ts, bpm: bpm)
    }
    try await store.insert(Streams(hr: hr), deviceId: "my-whoop", clock: .strapClockRaw)
    _ = try await store.upsertDailyMetrics([effortRow("2026-01-15", 1.0)], deviceId: "my-whoop-noop")
    func ms(_ body: () async -> Double?) async -> (Double?, Double) {
        let t0 = DispatchTime.now().uptimeNanoseconds
        let v = await body()
        return (v, Double(DispatchTime.now().uptimeNanoseconds - t0) / 1e6)
    }
    let cold = await ms { await CoreRead.day("2026-01-15", reader: reader, now: now)?.effort }
    let warm = await ms { await CoreRead.day("2026-01-15", reader: reader, now: now)?.effort }
    print("TIMING effortAsShown samples=\(hr.count) cold=\(String(format: "%.1f", cold.1)) ms warm=\(String(format: "%.1f", warm.1)) ms effort=\(cold.0 ?? -1)")
    try expect((cold.0 ?? 0) > 1.0, "the full day of heart rate scores above the stored 1.0")
    try expectEqual(cold.0, warm.0, "repeat read agrees")
}

/// BIO-3: Persistence of captured `tzOffset` across a -8 h westward timezone jump over 21 days.
@MainActor
private func testDailyAnalysisWestwardTzJump21DayPersistence() async throws {
    defer { HostTimeZone.reset() }
    try expectEqual(DailyAnalysis.recordedTzOffset(fromSemanticSignature: "height=1|tz=28800|hrvEpoch=0"),
                    28_800, "recordedTzOffset parses positive offset")
    try expectEqual(DailyAnalysis.recordedTzOffset(fromSemanticSignature: "tz=-28800|sleepMethod=v1"),
                    -28_800, "recordedTzOffset parses negative offset")
    try expectEqual(DailyAnalysis.recordedTzOffset(fromSemanticSignature: "height=1|hrvEpoch=0"),
                    nil, "recordedTzOffset returns nil when missing")

    let nowEpoch = Int(Date().timeIntervalSince1970)
    let utcHour = ((nowEpoch % 86_400) + 86_400) % 86_400 / 3600
    let oldOffHrs = utcHour >= 13 ? (27 - utcHour) : (3 - utcHour)
    let oldTz = oldOffHrs * 3600
    let newTz = (oldOffHrs - 8) * 3600

    HostTimeZone.configure(tzId: nil, tzOffsetSec: oldTz, transitions: nil)
    let store = try await WhoopStore.inMemory()
    let owner = "tz-jump-check", computed = owner + "-noop"
    let registry = DeviceRegistryStore(dbQueue: store.registryWriter)
    try registry.add(PairedDevice(id: owner, brand: "WHOOP", model: "5.0", sourceKind: .liveBLE,
                                  capabilities: [.hr], status: .paired, addedAt: 1, lastSeenAt: 1))
    try registry.setActive(owner)

    let oldTodayMid = DailyAnalysis.midnightLocal(nowEpoch, offsetSec: oldTz)
    var hrAll: [HRSample] = []
    var gravAll: [GravitySample] = []
    var auxAll: [V18AuxSample] = []
    var expectedDays: [String] = []
    for k in (0..<21).reversed() {
        let dayMid = oldTodayMid - k * 86_400
        let dayKey = AnalyticsEngine.dayString(dayMid, offsetSec: oldTz)
        expectedDays.append(dayKey)
        let sleepStart = dayMid - 9_000
        let sleepEnd = dayMid + 5_400
        for ts in (sleepStart - 3_600)..<sleepStart {
            hrAll.append(HRSample(ts: ts, bpm: 82))
            gravAll.append(GravitySample(ts: ts, x: 0.35 * sin(Double(ts)), y: 0.35 * cos(Double(ts)), z: 0.85))
            auxAll.append(V18AuxSample(ts: ts, hrQualityFlags: 128, opticalBaselineA: 128, opticalBaselineB: 80))
        }
        for ts in sleepStart..<sleepEnd {
            hrAll.append(HRSample(ts: ts, bpm: 55))
            gravAll.append(GravitySample(ts: ts, x: 0, y: 0, z: 1))
            auxAll.append(V18AuxSample(ts: ts, hrQualityFlags: 128, opticalBaselineA: 128, opticalBaselineB: 80))
        }
    }
    try await store.insert(Streams(hr: hrAll, gravity: gravAll, v18Aux: auxAll),
                           deviceId: owner, clock: .strapClockRaw)

    let profile = CoreAnalysis.Profile(age: 35, sex: "male", weightKg: 80, heightCm: 180, hrMaxOverride: 0)
    var reuseSettings = CoreAnalysis.Settings.standard
    reuseSettings.rawMutation = true
    reuseSettings.sleepStagerMethod = .v1

    _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile,
                               settings: reuseSettings, days: 21, registeredWhoopIds: [owner])

    let firstDay = try require(expectedDays.first, "firstDay")
    let lastDay = try require(expectedDays.last, "lastDay")
    let beforeRows = try await store.dailyMetrics(deviceId: computed, from: firstDay, to: lastDay)
    try expectEqual(beforeRows.count, 21, "BIO-3 baseline: all 21 historical nights scored in oldTz")
    try expectEqual(beforeRows.map(\.day), expectedDays, "BIO-3 baseline day keys")
    try expect(beforeRows.allSatisfy { ($0.totalSleepMin ?? 0) > 180 },
               "BIO-3 baseline sleep: \(beforeRows.map { "\($0.day)=\($0.totalSleepMin ?? -1)" })")

    let beforeFps = try await store.dayScanFingerprints(deviceId: computed, from: firstDay, to: lastDay)
    try expectEqual(beforeFps.count, 21, "BIO-3 baseline fingerprints")
    for day in expectedDays {
        try expectEqual(DailyAnalysis.recordedTzOffset(fromSemanticSignature: beforeFps[day]?.semanticSignature),
                        oldTz, "BIO-3 fingerprint \(day) carries captured tz=\(oldTz)")
    }

    // Jump -8 h westward so `lastDay` moves back 1 day (old day 21 sits at `lastDay + 1`).
    HostTimeZone.configure(tzId: nil, tzOffsetSec: newTz, transitions: nil)
    _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile,
                               settings: reuseSettings, days: 21, registeredWhoopIds: [owner])

    let afterReuseRows = try await store.dailyMetrics(deviceId: computed, from: firstDay, to: lastDay)
    let afterReuseByDay = Dictionary(uniqueKeysWithValues: afterReuseRows.map { ($0.day, $0) })
    for row in beforeRows {
        let kept = try require(afterReuseByDay[row.day], "BIO-3 reuse night \(row.day) vanished after -8 h TZ jump")
        try expectClose(kept.totalSleepMin ?? -1, row.totalSleepMin ?? -2, tol: 1e-9,
                        "BIO-3 reuse night \(row.day) sleep preserved")
        try expectEqual(kept.restingHr, row.restingHr, "BIO-3 reuse night \(row.day) RHR preserved")
    }

    // Also verify forced full rescan (`allowDayReuse = false`) preserves historical day keys.
    var rescoreSettings = CoreAnalysis.Settings.standard
    rescoreSettings.sleepStagerMethod = .v1
    _ = await CoreAnalysis.run(store: store, deviceId: owner, profile: profile,
                               settings: rescoreSettings, days: 21, registeredWhoopIds: [owner])
    let afterRescoreRows = try await store.dailyMetrics(deviceId: computed, from: firstDay, to: lastDay)
    let afterRescoreByDay = Dictionary(uniqueKeysWithValues: afterRescoreRows.map { ($0.day, $0) })
    for row in beforeRows {
        let kept = try require(afterRescoreByDay[row.day], "BIO-3 rescore night \(row.day) vanished after -8 h TZ jump")
        try expectClose(kept.totalSleepMin ?? -1, row.totalSleepMin ?? -2, tol: 1e-9,
                        "BIO-3 rescore night \(row.day) sleep preserved")
    }
}

/// BIO-2: Diagnostic `analyzeNightlyWindow` helper + `sessionAvgHRV` rc-h16 Malik-mean parity.
private func testNightlyHrvSub20JitterGateAndMean() async throws {
    func sinusWindow(startTs: Int, count: Int = 285, meanMs: Double = 1050.0, ampMs: Double = 44.0) -> [RRInterval] {
        var cumMs = 0
        return (0..<count).map { i in
            let rr = Int((meanMs + ampMs * sin(2.0 * Double.pi * Double(i) / 4.2)).rounded())
            let row = RRInterval(ts: startTs + cumMs / 1000, rrMs: rr)
            cumMs += rr
            return row
        }
    }
    func injectJitter(_ base: [RRInterval], indices: [Int], factors: [Double]) -> [RRInterval] {
        var map: [Int: Double] = [:]
        for (k, idx) in indices.enumerated() { map[idx] = factors[k % factors.count] }
        return base.enumerated().map { i, row in
            guard let f = map[i] else { return row }
            return RRInterval(ts: row.ts, rrMs: Int((Double(row.rrMs) * (1.0 + f)).rounded()))
        }
    }

    let base = sinusWindow(startTs: 1_700_000_000)
    let rawTrue = try require(HRVAnalyzer.rmssdRaw(base.map { Double($0.rrMs) }), "BIO-2 rawTrue")
    let clean = HRVAnalyzer.analyzeNightlyWindow(base.map { Double($0.rrMs) })
    try expect(!clean.rejectedForArtefacts && clean.affectedBeats == 0, "BIO-2 clean RSA passes")
    try expectClose(clean.rmssd ?? -1, rawTrue, tol: 1e-9, "BIO-2 clean RMSSD unchanged")

    let mags = [0.18, -0.16, 0.14, -0.12, 0.10, -0.17]
    let idx5 = (0..<15).map { 10 + 18 * $0 }
    let idx10 = (0..<29).map { 5 + 9 * $0 }
    for (label, indices) in [("5%", idx5), ("10%", idx10)] {
        let j = HRVAnalyzer.analyzeNightlyWindow(injectJitter(base, indices: indices, factors: mags).map { Double($0.rrMs) })
        try expect(j.rejectedForArtefacts && j.rmssd == nil, "BIO-2 \(label) sub-20% jitter rejects window")
    }
    let idx2 = [20, 65, 110, 155, 200, 245]
    let j2 = HRVAnalyzer.analyzeNightlyWindow(injectJitter(base, indices: idx2, factors: mags).map { Double($0.rrMs) })
    if !j2.rejectedForArtefacts {
        let val = try require(j2.rmssd, "BIO-2 2% cleaned value")
        try expect(abs(val - rawTrue) / rawTrue <= 0.05, "BIO-2 2% jitter stays within 5% of truth")
    }

    let t0 = 1_700_010_000
    let five = [20.0, 25.0, 30.0, 35.0, 95.0].enumerated().flatMap { i, amp in
        sinusWindow(startTs: t0 + i * 300, count: 240, meanMs: 1000.0, ampMs: amp)
    }
    let avg = try require(SleepStager.sessionAvgHRV(start: t0, end: t0 + 1500, rr: five), "BIO-2 5-window mean")
    let wins = SleepStager.sessionHrvWindows(start: t0, end: t0 + 1500, rr: five, stages: []).compactMap(\.rmssd)
    try expectEqual(wins.count, 5, "BIO-2 5 valid windows")
    try expectClose(avg, wins.reduce(0, +) / Double(wins.count), tol: 1e-9, "BIO-2 sessionAvgHRV uses rc-h16 mean")

    // Verify exact Malik-only parity with rc-h16 on a window with an isolated spike.
    let single = (0..<240).map { i in
        RRInterval(ts: t0 + i, rrMs: i == 100 ? 1500 : 900)
    }
    let cleaned = HRVAnalyzer.cleanRRGapAware(single.map { Double($0.rrMs) })
    let expectedSingle = try require(HRVAnalyzer.rmssdGapAware(cleaned.nn, cleaned.contiguous), "BIO-2 expectedSingle")
    let actualSingle = try require(SleepStager.sessionAvgHRV(start: t0, end: t0 + 300, rr: single), "BIO-2 actualSingle")
    try expectClose(actualSingle, expectedSingle, tol: 1e-9, "BIO-2 sessionAvgHRV matches rc-h16 Malik-mean")
}
