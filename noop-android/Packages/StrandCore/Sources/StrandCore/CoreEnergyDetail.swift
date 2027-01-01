import Foundation
import StrandAnalytics
import WhoopStore

public enum CoreEnergyDetail {
    public static let historyDays = 30

    public struct Output: Encodable, Sendable {
        public var today: String
        public var day: String
        public var summaries: [Summary]
        public var selected: Summary?
        /// From the beginning of the day, `dayStartTs`.
        public var points: [Point]
        public var bands: [Band]
        public var trainingKcal: Double?
        public var movementKcal: Double?
        public var comparison: String
        public var comparisonPoints: [Point]
        public var comparisonCaption: String?
        public var comparisonUnavailable: String?
        public var intake: [String: Double] = [:]
        /// The usual day when it was measured, for what a page draws and calls usual. nil with too few measured days.
        public var usualTotal: Double?
        /// The usual day as a plan starts from it: measured, or by the formula, and which of the two. nil without a body.
        public var usual: EnergyUsualDay?
        /// 04:00 of `day` (`GooseDay`), in unix seconds. The `start` of every point and band counts from it.
        public var dayStartTs: Int?
        /// Shared separated burn basis (`DC-P3FBW-167`, `DC-P3FBW-168`).
        public var burnBasis: CoreEnergyPlan.BurnBasis? = nil
        public var elapsed: Elapsed? = nil
    }
    /// Absolute seconds on the selected logical day. The total comes from EnergyEngine, even
    /// when its source has no timed slices from which a cumulative line could be drawn.
    public struct Elapsed: Encodable, Sendable {
        public let dayStartSec, dayEndSec, cutoffSec: Int
        public let totalKcal: Double?
        public private(set) var coveredSec = 0
        public private(set) var coveredKcal, uncoveredBasalKcal, coverage, rateKcalPerHour: Double?
        public private(set) var points: [CumulativePoint] = []

        public struct CumulativePoint: Encodable, Sendable {
            public let epochSec: Int
            public let kcal: Double
            /// The segment ending here contains estimated resting burn outside recorded buckets.
            public let estimatedGap: Bool
        }

        /// Interpolate only inside a recorded constant-rate bucket or a labelled resting gap.
        /// A day's aggregate alone gives no intermediate values.
        public func point(at epochSec: Int) -> CumulativePoint? {
            guard dayStartSec <= epochSec, epochSec <= cutoffSec else { return nil }
            var low = 0, high = points.count
            while low < high {
                let middle = (low + high) / 2
                if points[middle].epochSec < epochSec { low = middle + 1 } else { high = middle }
            }
            guard low < points.count else { return nil }
            let right = points[low]
            if right.epochSec == epochSec { return right }
            guard low > 0 else { return nil }
            let left = points[low - 1]
            let fraction = Double(epochSec - left.epochSec) / Double(right.epochSec - left.epochSec)
            return .init(epochSec: epochSec, kcal: left.kcal + fraction * (right.kcal - left.kcal),
                         estimatedGap: right.estimatedGap)
        }

        init?(span: Range<Int>, nowSec: Int, selected: Summary?, slices: [EnergyBurnRate.Slice]) {
            guard nowSec >= span.lowerBound, !span.isEmpty else { return nil }
            dayStartSec = span.lowerBound
            dayEndSec = span.upperBound
            cutoffSec = min(nowSec, dayEndSec)
            totalKcal = selected?.total
            let duration = cutoffSec - dayStartSec
            guard duration > 0, !slices.isEmpty else { return }

            // The bucket record can survive without a corresponding daily header. It still
            // supports coverage and a duration-weighted rate, never a made-up day total.
            var intervals: [(from: Int, to: Int, active: Double)] = []
            var covered = 0, bucketKcal = 0.0, bucketActive = 0.0
            for slice in slices.sorted(by: { $0.startSeconds < $1.startSeconds }) {
                guard let start = Int(exactly: slice.startSeconds), let length = Int(exactly: slice.durationSeconds),
                      start >= (intervals.last?.to ?? 0), length > 0,
                      slice.basalKcal.isFinite, slice.basalKcal >= 0,
                      slice.activeKcal.isFinite, slice.activeKcal >= 0 else { return }
                if start >= duration { break }
                let seconds = min(duration - start, length)
                let fraction = Double(seconds) / Double(length)
                bucketKcal += (slice.basalKcal + slice.activeKcal) * fraction
                bucketActive += slice.activeKcal * fraction
                covered += seconds
                intervals.append((start, start + seconds, slice.activeKcal * fraction))
            }
            guard covered > 0 else { return }
            coveredSec = covered
            coverage = Double(covered) / Double(duration)
            coveredKcal = bucketKcal
            rateKcalPerHour = bucketKcal * 3_600 / Double(covered)

            // Only reconstruct a selected strap estimate when all calibrated activity can be
            // attributed to its recorded times. Spread the selected basal over elapsed time once.
            guard let totalKcal, selected?.source == EnergySource.strapWornTime.rawValue,
                  let basal = selected?.basal, let active = selected?.active,
                  abs(bucketActive - active) < 0.0001 else { return }
            var curve = [CumulativePoint(epochSec: dayStartSec, kcal: 0, estimatedGap: false)]
            var cursor = 0, activity = 0.0
            let restingRate = basal / Double(duration)
            for interval in intervals {
                if interval.from > cursor {
                    curve.append(.init(epochSec: dayStartSec + interval.from,
                                       kcal: restingRate * Double(interval.from) + activity, estimatedGap: true))
                }
                activity += interval.active
                cursor = interval.to
                curve.append(.init(epochSec: dayStartSec + cursor, kcal: restingRate * Double(cursor) + activity,
                                   estimatedGap: false))
            }
            if cursor < duration {
                curve.append(.init(epochSec: cutoffSec, kcal: totalKcal, estimatedGap: true))
            } else {
                curve[curve.count - 1] = .init(epochSec: cutoffSec, kcal: totalKcal, estimatedGap: false)
            }
            let gap = restingRate * Double(duration - covered)
            uncoveredBasalKcal = gap
            coveredKcal = totalKcal - gap
            rateKcalPerHour = (totalKcal - gap) * 3_600 / Double(covered)
            points = curve
        }
    }

    public struct Summary: Encodable, Sendable {
        public var day: String
        public var total: Double?, active: Double?, basal: Double?, bmr24h: Double?
        public var projectedLow: Double?, projectedHigh: Double?, projected: Double?
        public var source: String, sourceLabel: String
        public var confidence: String, confidenceLabel: String
        public var compactLine: String?
        /// True when `day >= today` so multi-day averages never treat an open day's partial burn as a finished 24h day (`OPEN-1`).
        public var isOpenDay: Bool = false
        /// Machine-stable exclusion reason when a day cannot participate in finished-window averages (`DC-P3FBW-542`).
        public var exclusionReason: String? = nil
    }
    public struct Point: Encodable, Sendable { public var start: Double, duration: Double, kcalPerMinute: Double }
    public struct Band: Encodable, Sendable { public var start: Double, end: Double, sport: String }

    @MainActor
    public static func read(reader: StoreReader, settings: CoreEnergyPlan.Settings, day requested: String?, comparison: String,
                            now: Date = Date()) async -> Output {
        let today = GooseDay(of: now).iso
        let day = requested.flatMap { $0.isEmpty ? nil : $0 } ?? today
        let mode = ["previousDay", "sevenDay", "thirtyDay"].contains(comparison) ? comparison : "sevenDay"
        guard let profile = settings.energyProfile else {
            return Output(today: today, day: day, summaries: [], points: [], bands: [], comparison: mode, comparisonPoints: [])
        }
        // Opening a closed day before its week must use the same model. Keep the usual-burn
        // history anchored to now even when the selection is older than that history.
        let closed = day < today ? GooseDay(iso: day) : nil
        let outsideHistory = closed.map { $0.date.days(to: GooseDay(of: now).date) >= historyDays } ?? false
        let raw = await daySummaries(reader: reader, settings: settings, profile: profile, days: historyDays,
                                     now: now, preparing: outsideHistory ? nil : closed)
        let summaries = raw.map { summary($0, today: today) }
        let selected: Summary?
        if let closed, outsideHistory {
            let dated = await CoreEnergyPlan.summaries(reader: reader, settings: settings, profile: profile,
                days: historyDays, now: now, repairToday: false, preparing: closed...closed, endingOn: closed)
            selected = dated.last { $0.day == day }.map { summary($0, today: today) }
        } else {
            selected = summaries.last { $0.day == day }
        }
        let rate = await timedRate(reader: reader, settings: settings, day: day, now: now)
        var training: Double?, movement: Double?
        if let fraction = rate.fraction, let active = selected?.active {
            training = active * fraction
            movement = active - active * fraction
        }
        var compare: [EnergyBurnRate.Point] = []
        var caption: String?, unavailable: String?
        if mode == "previousDay" {
            if let previous = previousDay(day) {
                compare = await dayRate(reader: reader, settings: settings, day: previous, now: now).points
                if compare.isEmpty { unavailable = String(localized: "The day before has no minute-by-minute record.") }
            }
        } else {
            let window = mode == "sevenDay" ? 7 : 30
            if let reference = await referenceRate(reader: reader, profile: profile, before: day, windowDays: window) {
                compare = reference.points
                caption = String(localized: "Median of \(reference.sampleDays) of the last \(reference.windowDays) days")
            } else {
                unavailable = String(localized: "Not enough fully measured days yet to show a \(window)-day average.")
            }
        }
        func points(_ p: [EnergyBurnRate.Point]) -> [Point] {
            p.map { Point(start: $0.startSeconds, duration: $0.durationSeconds, kcalPerMinute: $0.kcalPerMinute) }
        }
        let oldest = summaries.map(\.day).min() ?? today
        let intake = await NutritionReads.nutritionByDay(store: reader.store, from: oldest, to: today).compactMapValues(\.calories)
        let metrics = await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: 4_000)
        let finished = CoreEnergyPlan.finishedDays(raw, today: today)
        let formulaKcal = CoreEnergyPlan.formulaTdee(profile: profile, metrics: metrics, activity: settings.activity, today: today)
        let measuredBurn = EnergyPlanning.measuredBurn(days: finished, windowDays: historyDays)
        let adaptive = await NutritionReads.adaptiveEstimate(reader: reader, asOf: now)?.estimatedDailyKcal
        let basis = CoreEnergyPlan.resolveBurnBasis(
            measuredMeanKcal: measuredBurn.measuredMeanKcal,
            allDaysMeanKcal: measuredBurn.allDaysMeanKcal,
            observedBalanceKcal: adaptive,
            formulaTdeeKcal: formulaKcal,
            measuredDays: measuredBurn.measuredDays,
            neededDays: measuredBurn.neededDays
        )
        let usual = EnergyUsualDay(days: finished, windowDays: historyDays, formulaKcal: formulaKcal)
        let span = GooseDay(iso: day)?.span
        let elapsed = span.flatMap { Elapsed(span: $0, nowSec: Int(now.timeIntervalSince1970),
                                             selected: selected, slices: rate.slices) }
        return Output(today: today, day: day, summaries: summaries, selected: selected, points: points(rate.points),
                      bands: rate.bands, trainingKcal: training, movementKcal: movement, comparison: mode,
                      comparisonPoints: points(compare), comparisonCaption: caption, comparisonUnavailable: unavailable,
                      intake: intake, usualTotal: usual.basis == .measured ? usual.kcal : nil, usual: usual,
                      dayStartTs: span?.lowerBound, burnBasis: basis, elapsed: elapsed)
    }

    /// Total and active burn from the same day summaries as Food & Energy, for a selected calendar window.
    public struct DailyBurn: Encodable, Sendable {
        public let day: String
        public let total: Double?
        public let active: Double?
    }

    @MainActor
    public static func daySummaries(reader: StoreReader, settings: CoreEnergyPlan.Settings, profile: UserProfile, days: Int,
                                    now: Date, preparing day: GooseDay? = nil) async -> [DailyEnergySummary] {
        let prior = await NutritionReads.adaptiveEstimate(reader: reader, asOf: now)?.estimatedDailyKcal
        return await CoreEnergyPlan.summaries(reader: reader, settings: settings, profile: profile, days: days,
                                              now: now, adaptivePrior: prior, preparing: day.map { $0...$0 })
    }

    @MainActor
    public static func burns(reader: StoreReader, settings: CoreEnergyPlan.Settings, from: String, to: String,
                             now: Date = Date()) async -> [DailyBurn] {
        let today = GooseDay(of: now)
        guard let profile = settings.energyProfile, let first = GooseDay(iso: from),
              let requestedEnd = GooseDay(iso: to), first <= requestedEnd, first <= today else { return [] }
        let last = min(requestedEnd, today)
        let count = first.date.days(to: last.date) + 1
        // A Food strip owns at most seven days of model preparation, however far back it is.
        // Longer history queries remain summary reads and leave backfill to the sync pipeline.
        let prior = await NutritionReads.adaptiveEstimate(reader: reader, asOf: now)?.estimatedDailyKcal
        let summaries = await CoreEnergyPlan.summaries(reader: reader, settings: settings, profile: profile,
            days: max(historyDays, count), now: now, adaptivePrior: prior, repairToday: count > FoodScore.window,
            preparing: first...last, endingOn: last)
        return summaries.filter { $0.day >= from && $0.day <= to }.map {
            DailyBurn(day: $0.day, total: $0.totalBurnedSoFar, active: $0.activeBurnedSoFar)
        }
    }

    public static func summary(_ s: DailyEnergySummary) -> Summary {
        summary(s, today: nil)
    }

    public static func summary(_ s: DailyEnergySummary, today: String?) -> Summary {
        let isOpen = today.map { s.day >= $0 } ?? false
        let exclusion: String?
        if isOpen {
            exclusion = "day_in_progress"
        } else if s.totalBurnedSoFar == nil || (s.source == .profileOnly && s.coverage.energy == nil) {
            exclusion = "no_measured_burn"
        } else {
            exclusion = nil
        }
        return Summary(day: s.day, total: s.totalBurnedSoFar, active: s.activeBurnedSoFar, basal: s.basalBurnedSoFar,
                       bmr24h: s.estimatedBMR24h, projectedLow: s.projectedRangeKcal?.lowerBound,
                       projectedHigh: s.projectedRangeKcal?.upperBound, projected: s.projectedTotalBurn, source: s.source.rawValue, sourceLabel: sourceLabel(s.source),
                       confidence: "\(s.confidence)", confidenceLabel: confidenceLabel(s.confidence), compactLine: compactLine(s),
                       isOpenDay: isOpen, exclusionReason: exclusion)
    }

    /// Evaluates a requested list of logical days against `summaries`, separating finished elapsed days from open/projected
    /// windows and assigning identical exclusion reasons across Swift and Android (`DC-P3FBW-542`).
    public struct WindowDayEvaluation: Equatable, Sendable {
        public let day: String
        public let elapsedBurnKcal: Double?
        public let projectedBurnKcal: Double?
        public let isOpenDay: Bool
        public let exclusionReason: String?

        public init(day: String, elapsedBurnKcal: Double?, projectedBurnKcal: Double?, isOpenDay: Bool, exclusionReason: String?) {
            self.day = day
            self.elapsedBurnKcal = elapsedBurnKcal
            self.projectedBurnKcal = projectedBurnKcal
            self.isOpenDay = isOpenDay
            self.exclusionReason = exclusionReason
        }
    }

    public static func evaluateWindow(
        requestedDays: [String],
        summaries: [Summary],
        today: String
    ) -> [WindowDayEvaluation] {
        let byDay = Dictionary(summaries.map { ($0.day, $0) }, uniquingKeysWith: { _, last in last })
        return requestedDays.map { day in
            let isOpen = day >= today
            guard let found = byDay[day] else {
                return WindowDayEvaluation(
                    day: day,
                    elapsedBurnKcal: nil,
                    projectedBurnKcal: nil,
                    isOpenDay: isOpen,
                    exclusionReason: isOpen ? "day_in_progress" : "missing_day"
                )
            }
            let exclusion = found.exclusionReason ?? (isOpen ? "day_in_progress" : (found.total == nil ? "missing_day" : nil))
            return WindowDayEvaluation(
                day: day,
                elapsedBurnKcal: found.total,
                projectedBurnKcal: isOpen ? found.projected : found.total,
                isOpenDay: isOpen,
                exclusionReason: exclusion
            )
        }
    }

    /// `EnergyProvenance.sourceLabel`.
    public static func sourceLabel(_ source: EnergySource) -> String {
        switch source {
        case .appleSplit:     return String(localized: "Apple Health (active + basal)")
        case .strapWornTime:  return String(localized: "Strap, worn-time estimate")
        case .mixed:          return String(localized: "Several sources")
        case .stepsEstimate:  return String(localized: "Steps estimate")
        case .loggedActivity: return String(localized: "Logged sessions + steps")
        case .profileOnly:    return String(localized: "Profile only")
        }
    }

    /// `EnergyProvenance.confidenceLabel`.
    public static func confidenceLabel(_ confidence: ScoreConfidence) -> String {
        switch confidence {
        case .solid:       return String(localized: "High")
        case .building:    return String(localized: "Partial")
        case .calibrating: return String(localized: "Low")
        }
    }

    /// `EnergyProvenance.compactLine`: "WHOOP · 87 % captured · ±8 %", nil without a coverage figure.
    public static func compactLine(_ s: DailyEnergySummary) -> String? {
        guard let energy = s.coverage.energy else { return nil }
        let source: String
        switch s.source {
        case .strapWornTime: source = "WHOOP"
        case .appleSplit:    source = "Apple Health"
        case .mixed, .stepsEstimate, .loggedActivity, .profileOnly: return nil
        }
        var line = "\(source) · \(Int((energy * 100).rounded())) % \(String(localized: "captured"))"
        if let uncertainty = s.uncertaintyFraction {
            line += " · ±\(Int((uncertainty * 100).rounded())) %"
        }
        return line
    }

    public static func previousDay(_ day: String) -> String? {
        GooseDay(iso: day)?.adding(-1)?.iso
    }

    /// `Repository.energyDayRate`: the stored five-minute buckets (active scaled by an active Watch calibration),
    /// the sessions inside the day (cross-source twins once) and the share of active energy inside them.
    /// Clamps measured buckets to `now` when supplied so future points are never emitted as measured (`DC-P3FBW-114`).
    public static func dayRate(reader: StoreReader, settings: CoreEnergyPlan.Settings, day: String, now: Date? = nil)
        async -> (points: [EnergyBurnRate.Point], bands: [Band], fraction: Double?) {
        let rate = await timedRate(reader: reader, settings: settings, day: day, now: now)
        return (rate.points, rate.bands, rate.fraction)
    }

    private static func timedRate(reader: StoreReader, settings: CoreEnergyPlan.Settings, day: String, now: Date?)
        async -> (points: [EnergyBurnRate.Point], bands: [Band], fraction: Double?, slices: [EnergyBurnRate.Slice]) {
        let store = reader.store
        guard let span = GooseDay(iso: day)?.span else { return ([], [], nil, []) }
        let startTs = span.lowerBound, endTs = span.upperBound
        let cutoffTs = now.map { min(endTs, Int($0.timeIntervalSince1970)) } ?? endTs
        let rows = ((try? await store.whoopEnergyBuckets(deviceId: reader.activeDeviceId, day: day)) ?? [])
            .filter { $0.bucketStart < cutoffTs }
        let activeFactor = await calibrationFactor(store: store, deviceId: reader.activeDeviceId,
                                                   optedIn: settings.energyCalibrationEnabled)
        let slices = rows.compactMap { row -> EnergyBurnRate.Slice? in
            let begin = max(row.bucketStart, startTs)
            let availableSec = min(row.durationSeconds - (begin - row.bucketStart), cutoffTs - begin)
            guard availableSec > 0, row.durationSeconds > 0 else { return nil }
            let scale = Double(availableSec) / Double(row.durationSeconds)
            return EnergyBurnRate.Slice(startSeconds: Double(begin - startTs), durationSeconds: Double(availableSec),
                                        basalKcal: row.basalKcal * scale, activeKcal: row.activeKcal * activeFactor * scale)
        }
        let sessions = WorkoutSource.dedupCrossSource(
            await reader.rawWorkoutRows(from: startTs - 2 * 86_400, to: cutoffTs,
                                        dismissedDetectedSpans: settings.dismissedWorkoutSpans))
            .filter { $0.endTs > startTs && $0.startTs < cutoffTs }
            .sorted { $0.startTs < $1.startTs }
        let bands = sessions.map { Band(start: Double(max($0.startTs, startTs) - startTs),
                                        end: Double(min($0.endTs, cutoffTs) - startTs), sport: $0.sport) }
        let split = EnergyBurnRate.activeSplit(slices: slices,
                                               training: bands.map { .init(startSeconds: $0.start, endSeconds: $0.end) })
        let total = split.training + split.movement
        return (EnergyBurnRate.measured(slices: slices), bands, total > 0 ? split.training / total : nil, slices)
    }

    /// The Watch reference multiplier on active energy, applied only while it is active (`energyCalibrationState`).
    public static func calibrationFactor(store: WhoopStore, deviceId: String, optedIn: Bool) async -> Double {
        guard optedIn, let row = try? await store.energyCalibrationModel(deviceId: deviceId),
              row.enabled, row.modelVersion == EnergyCalibrationFit.modelVersion else { return 1 }
        return row.factor
    }

    /// `Repository.energyReferenceRate`: the median hourly curve over the `windowDays` days before `day`, from the
    /// days of this model generation that were measured enough to qualify.
    public static func referenceRate(reader: StoreReader, profile: UserProfile, before day: String, windowDays: Int)
        async -> EnergyBurnRate.Reference? {
        let store = reader.store
        guard let date = GooseDay(iso: day), let from = date.adding(-windowDays)?.iso, let to = date.adding(-1)?.iso else { return nil }
        let hours = (try? await store.whoopEnergyHours(deviceId: reader.activeDeviceId, from: from, to: to)) ?? []
        let daily = (try? await store.whoopDailyEnergy(deviceId: reader.activeDeviceId, from: from, to: to)) ?? []
        let eligible = Set(daily.filter {
            EnergyBurnRate.dayQualifies(modelVersion: $0.modelVersion, representedSeconds: $0.representedSeconds)
        }.map(\.day))
        guard !eligible.isEmpty else { return nil }
        var byDay: [String: [Double]] = [:]
        for row in hours where eligible.contains(row.day) && (0...23).contains(row.hour) {
            byDay[row.day, default: [Double](repeating: 0, count: 24)][GooseDay.hour(clockHour: row.hour)] += row.activeKcal
        }
        // `bodyFatResolver`: the day's body fat for a formula that needs it, none otherwise.
        var dayProfile = profile
        dayProfile.bodyFatPercent = nil
        if profile.basalFormula.needsBodyFat {
            let metrics = await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: 4_000)
            dayProfile.bodyFatPercent = metrics.asOf("body_fat", day: day)?.value
        }
        return EnergyBurnRate.reference(
            days: byDay.sorted { $0.key < $1.key }.map { .init(day: $0.key, activeKcalByHour: $0.value) },
            windowDays: windowDays, basalKcalPerDay: Calories.bmrKcalPerDay(profile: dayProfile))
    }
}
