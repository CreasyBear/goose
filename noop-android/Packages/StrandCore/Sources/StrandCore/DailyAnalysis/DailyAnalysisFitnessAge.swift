import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// Median of a list (0 when empty) , used to denoise the 7-day resting-HR for Fitness Age.
    package static func medianOf(_ xs: [Double]) -> Double {
        guard !xs.isEmpty else { return 0 }
        let s = xs.sorted(); let n = s.count
        return n % 2 == 1 ? s[n / 2] : (s[n / 2 - 1] + s[n / 2]) / 2
    }
    /// The Saturday on-or-before a "yyyy-MM-dd" local-day string , the weekly key Fitness Age writes to.
    package nonisolated static func saturdayKey(onOrBefore dayStr: String) -> String {
        // A date has no zone. Where the clocks go forward at midnight, that midnight does not exist and the date could not be read.
        var cal = Calendar(identifier: .gregorian); cal.timeZone = TimeZone(secondsFromGMT: 0)!
        let fmt = DateFormatter(); fmt.calendar = cal; fmt.timeZone = cal.timeZone
        fmt.locale = Locale(identifier: "en_US_POSIX"); fmt.dateFormat = "yyyy-MM-dd"
        guard let d = fmt.date(from: dayStr) else { return dayStr }
        let back = cal.component(.weekday, from: d) % 7   // Sat(7)→0, Sun(1)→1 … Fri(6)→6
        let sat = cal.date(byAdding: .day, value: -back, to: d) ?? d
        return fmt.string(from: sat)
    }

    /// Assess Fitness Age readiness from `gateDays` (the merged last-7 the readiness card counts) and, when
    /// ready, build the fitness_age (+ optional vo2max) points for `satKey`. Empty when not ready. The
    /// SINGLE source of the gate + compute , shared by the recompute pass and the manual "refresh Fitness
    /// Age" button so the two can never drift. Profile passed as primitives (no cross-actor object read).
    /// Mirrors the Android `DailyAnalysis.fitnessAgeRows`.
    package static func fitnessAgeRows(
        gateDays: [DailyMetric], age: Int, sex: String, waistCm: Double, heightCm: Double, weightKg: Double,
        computedId: String, satKey: String, maxHR: Double? = nil,
    ) -> [MetricPoint] {
        let rhrs = gateDays.compactMap { $0.restingHr }.map(Double.init)
        // A day without a strain is not a day without effort. So the active days of the week are the share of the days that have
        // one, and with too few of those there is no age (`assessReadiness`).
        let known = gateDays.compactMap { $0.strain }, active = known.filter { $0 >= 30 }
        let activeDaysPerWeek = known.isEmpty ? 0 : Int((Double(active.count) / Double(known.count) * 7).rounded())
        let meanStrain = active.isEmpty ? 0 : active.reduce(0, +) / Double(active.count)
        let waist: Double? = waistCm > 0 ? waistCm : nil
        let ready = FitnessAgeEngine.assessReadiness(
            hasAge: age > 0, hasSex: !sex.isEmpty,
            rhrDays: rhrs.count, activityDays: known.count,
            hasHeightWeight: heightCm > 0 && weightKg > 0, hasWaist: waist != nil)
        guard ready.canCompute,
              let res = FitnessAgeEngine.compute(
                age: Double(age), sex: sex,
                restingHR: medianOf(rhrs),
                paIndex: FitnessAgeEngine.physicalActivityIndexFromStrain(
                    activeDaysPerWeek: activeDaysPerWeek, meanActiveStrain: meanStrain),
                waistCm: waist) else { return [] }
        var rows = [MetricPoint(day: satKey, key: "fitness_age", value: res.fitnessAge)]
        // #1391: offer a VO₂max even without a waist. res.vo2max is the Nes 2011 waist-based estimate (nil
        // when no waist is set). Fall back to the Uth 2004 HR-ratio estimate (15.3·HRmax/RHR — waist-free,
        // the SAME formula the calorie path already uses), so any user past the age+RHR fitness-age gate gets
        // a (rougher) VO₂max instead of a blank. HRmax is the one in force (`maxHR`, from `MaxHeartRate`;
        // Gellish when the caller passes none); RHR = the same median the Nes value used. Both persist under "vo2max_est"; the card
        // labels it "Estimated". Mirrors the Android twin.
        let vo2 = res.vo2max
            ?? Calories.vo2maxFor(hrmax: maxHR ?? MaxHeartRate.resolve(override: nil, age: Double(age)).bpm ?? 0,
                                  restingHR: medianOf(rhrs))
        if let v = vo2 { rows.append(MetricPoint(day: satKey, key: "vo2max_est", value: v)) }
        return rows
    }

    /// The weekly Vitality and Body Age points for `satKey` from the last seven computed days, empty when
    /// fewer than three inputs are present (`VitalityEngine`). An input that too few of the days have is missing
    /// (`MeanStretch.week`). Shared by the daily pass and the rebuild.
    package static func vitalityRows(last7: [DailyMetric], age: Int, satKey: String) -> [MetricPoint] {
        let week = MeanStretch.week
        let rhrs = week.enough(last7.compactMap { $0.restingHr }.map(Double.init))
        let nights = week.enough(last7.compactMap { $0.totalSleepMin }.map { Double($0) / 60.0 }.filter { $0 > 0 })
        let hrvs = week.enough(last7.compactMap { $0.avgHrv })
        let inputs = VitalityEngine.Inputs(
            chronoAge: Double(age),
            restingHR: rhrs.isEmpty ? nil : medianOf(rhrs),
            sleepHours: week.mean(nights),
            sleepConsistency: VitalityEngine.sleepConsistency(nightlyHours: nights),
            rmssd: hrvs.isEmpty ? nil : medianOf(hrvs),
            rmssdNorm: VitalityEngine.rmssdNorm(forAge: Double(age)),
            steps: week.mean(last7.compactMap { $0.steps }.map(Double.init)))
        guard let result = VitalityEngine.compute(inputs) else { return [] }
        return [MetricPoint(day: satKey, key: "vitality", value: result.vitality),
                MetricPoint(day: satKey, key: "body_age", value: result.bodyAge)]
    }

    /// THE writer of a week's Fitness Age, its VO₂max, or its Vitality. What the week no longer carries goes: a figure
    /// that an older rule made from one night does not stay beside those of the new one.
    static func storeWeek(_ points: [MetricPoint], keys: [String], satKey: String, provenance: [ScoreInputProvenanceRow] = [],
                          store: WhoopStore, computedId: String) async throws {
        if !points.isEmpty {
            try await store.persistMetricSeriesWithProvenance(points: points, provenance: provenance, deviceId: computedId)
        }
        for key in keys where !points.contains(where: { $0.key == key }) {
            try await store.deleteMetricSeriesPoint(deviceId: computedId, day: satKey, key: key)
        }
    }

    /// Estimator provenance captured with a newly computed VO₂max point.
    package static func vo2MaxProvenance(
        points: [MetricPoint], waistCm: Double
    ) -> [ScoreInputProvenanceRow] {
        guard let point = points.first(where: { $0.key == "vo2max_est" }) else { return [] }
        return [ScoreInputProvenanceRow(
            day: point.day,
            key: point.key,
            sourceId: Vo2MaxEstimator.forWaistCm(waistCm).rawValue
        )]
    }

    /// Score today's readout now, without waiting for the next analysis pass: the Lab switch calls this when
    /// it is turned on, so the card does not stay empty until tomorrow.
    package func rescoreRhythmAgeNow() async {
        guard let store = await repo.storeHandle() else { return }
        let wearer = StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
        let strapId = wearer.sourceIDs(for: .raw).first?.value ?? deviceId
        let computedId = wearer.sourceIDs(for: .computed).first?.value ?? (strapId + "-noop")
        let tzOffset = HostTimeZone.currentOffsetSec()
        let midnight = Self.midnightLocal(Int(Date().timeIntervalSince1970), offsetSec: tzOffset)
        let day = AnalyticsEngine.dayString(midnight, offsetSec: tzOffset)
        try? await Self.runRhythmAgePass(store: store, strapId: strapId, computedId: computedId,
                                    age: profile.age, sex: profile.sex, day: day, tzOffset: tzOffset, force: true)
    }

    /// Manual "refresh Fitness Age" (the button on the not-ready card): recompute the weekly Fitness Age NOW
    /// from the PERSISTED merged daily history , NO raw-HR rescoring , and upsert it. Same gate
    /// (`fitnessAgeRows`) + date/window logic as the recompute pass, so it reads exactly what the readiness
    /// card shows. Light + works offline (stored data only). Returns true if a value was written. Mirrors
    /// the Android `recomputeFitnessAgeOnly`.
    package func recomputeFitnessAgeOnly(maxDays: Int = 21) async -> Bool {
        guard let store = await repo.storeHandle() else { return false }
        let wearer = StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
        let computedId = wearer.sourceIDs(for: .computed).first?.value ?? (deviceId + "-noop")
        let now = Int(Date().timeIntervalSince1970)
        let tzOffset = HostTimeZone.offsetSec(forEpoch: now)
        let nowLocalMidnight = Self.midnightLocal(now, offsetSec: tzOffset)
        let newestDay = AnalyticsEngine.dayString(nowLocalMidnight, offsetSec: tzOffset)
        let oldestDay = AnalyticsEngine.dayString(nowLocalMidnight - (maxDays - 1) * 86_400, offsetSec: tzOffset)
        let gate7 = Array((await repo.dailyMetrics(fromDay: oldestDay, toDay: newestDay))
            .sorted { $0.day < $1.day }.suffix(7))
        let rows = Self.fitnessAgeRows(
            gateDays: gate7, age: profile.age, sex: profile.sex, waistCm: profile.waistCm,
            heightCm: profile.heightCm, weightKg: profile.weightKg, computedId: computedId,
            satKey: Self.saturdayKey(onOrBefore: newestDay), maxHR: maxHeartRateToday.bpm)
        if !rows.isEmpty {
            try? await store.persistMetricSeriesWithProvenance(
                points: rows,
                provenance: Self.vo2MaxProvenance(points: rows, waistCm: profile.waistCm),
                deviceId: computedId
            )
        }
        return !rows.isEmpty
    }
}
