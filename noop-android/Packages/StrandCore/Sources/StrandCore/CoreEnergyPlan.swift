import Foundation
import StrandAnalytics
import WhoopStore

public enum CoreEnergyPlan {
    public static let windowDays = 30

    /// Canonical burn-basis separation shared across `FoodDay`, `Energy`, and `DietPlan` (`DC-P3FBW-168`).
    /// Keeps strap/Health measured burn, intake+weight observed expenditure, and profile formula TDEE distinct.
    public struct BurnBasis: Equatable, Sendable, Codable {
        public enum Kind: String, Sendable, Codable {
            case measured
            case observed
            case formula
            case unavailable
        }

        public var activeKind: Kind
        public var resolvedDailyBurnKcal: Double?
        public var measuredMeanKcal: Double?
        public var allDaysMeanKcal: Double?
        public var observedBalanceKcal: Double?
        public var formulaTdeeKcal: Double?
        public var measuredDays: Int
        public var neededDays: Int

        public init(
            activeKind: Kind,
            resolvedDailyBurnKcal: Double?,
            measuredMeanKcal: Double?,
            allDaysMeanKcal: Double?,
            observedBalanceKcal: Double?,
            formulaTdeeKcal: Double?,
            measuredDays: Int,
            neededDays: Int
        ) {
            self.activeKind = activeKind
            self.resolvedDailyBurnKcal = resolvedDailyBurnKcal
            self.measuredMeanKcal = measuredMeanKcal
            self.allDaysMeanKcal = allDaysMeanKcal
            self.observedBalanceKcal = observedBalanceKcal
            self.formulaTdeeKcal = formulaTdeeKcal
            self.measuredDays = measuredDays
            self.neededDays = neededDays
        }
    }

    /// CONTRACT: resolveBurnBasis(measuredMeanKcal:allDaysMeanKcal:observedBalanceKcal:formulaTdeeKcal:measuredDays:neededDays:preferObserved:)
    ///   Requires: numeric inputs, when non-nil, represent daily kcal expenditure estimates.
    ///   Ensures:  returns one `BurnBasis` keeping measured, observed, and formula values separate without cross-contaminating fields;
    ///             selects `.measured` first when finite > 0, `.observed` only when `preferObserved` and finite > 0, else `.formula`.
    ///   Invariant: non-positive or non-finite inputs sanitize to `nil` and never fabricate a fallback burn.
    ///   On violation: returns `.unavailable` with `resolvedDailyBurnKcal == nil`.
    public static func resolveBurnBasis(
        measuredMeanKcal: Double?,
        allDaysMeanKcal: Double?,
        observedBalanceKcal: Double?,
        formulaTdeeKcal: Double?,
        measuredDays: Int,
        neededDays: Int = MeanStretch(days: CoreEnergyPlan.windowDays).daysNeeded,
        preferObserved: Bool = false
    ) -> BurnBasis {
        func valid(_ v: Double?) -> Double? {
            guard let v, v.isFinite, v > 0 else { return nil }
            return v
        }
        let cleanMeasured = valid(measuredMeanKcal)
        let cleanAllDays = valid(allDaysMeanKcal)
        let cleanObserved = valid(observedBalanceKcal)
        let cleanFormula = valid(formulaTdeeKcal)

        if preferObserved, let cleanObserved {
            return BurnBasis(
                activeKind: .observed,
                resolvedDailyBurnKcal: cleanObserved,
                measuredMeanKcal: cleanMeasured,
                allDaysMeanKcal: cleanAllDays,
                observedBalanceKcal: cleanObserved,
                formulaTdeeKcal: cleanFormula,
                measuredDays: max(0, measuredDays),
                neededDays: neededDays
            )
        }
        if let measured = cleanMeasured ?? cleanAllDays {
            return BurnBasis(
                activeKind: .measured,
                resolvedDailyBurnKcal: measured,
                measuredMeanKcal: cleanMeasured,
                allDaysMeanKcal: cleanAllDays,
                observedBalanceKcal: cleanObserved,
                formulaTdeeKcal: cleanFormula,
                measuredDays: max(0, measuredDays),
                neededDays: neededDays
            )
        }
        if let cleanObserved {
            return BurnBasis(
                activeKind: .observed,
                resolvedDailyBurnKcal: cleanObserved,
                measuredMeanKcal: nil,
                allDaysMeanKcal: nil,
                observedBalanceKcal: cleanObserved,
                formulaTdeeKcal: cleanFormula,
                measuredDays: max(0, measuredDays),
                neededDays: neededDays
            )
        }
        if let cleanFormula {
            return BurnBasis(
                activeKind: .formula,
                resolvedDailyBurnKcal: cleanFormula,
                measuredMeanKcal: nil,
                allDaysMeanKcal: nil,
                observedBalanceKcal: nil,
                formulaTdeeKcal: cleanFormula,
                measuredDays: max(0, measuredDays),
                neededDays: neededDays
            )
        }
        return BurnBasis(
            activeKind: .unavailable,
            resolvedDailyBurnKcal: nil,
            measuredMeanKcal: nil,
            allDaysMeanKcal: nil,
            observedBalanceKcal: nil,
            formulaTdeeKcal: nil,
            measuredDays: max(0, measuredDays),
            neededDays: neededDays
        )
    }

    public struct Settings: Sendable {
        public var profileSex: String
        public var energyProfile: UserProfile?
        public var energyCalibrationEnabled: Bool = false
        public var energyManualVO2: PeakMETResolver.ManualEntry?
        public var energyActivityLevel: JurcaFitness.ActivityLevel?
        public var dismissedWorkoutSpans: [String] = []
        /// How active the wearer says they are, for what the formula gives (`EnergyPlanning.formulaTdee`).
        public var activity = ActivityLevel.light

        public init(profileSex: String = "",
                    energyProfile: UserProfile? = nil,
                    energyCalibrationEnabled: Bool = false,
                    energyManualVO2: PeakMETResolver.ManualEntry? = nil,
                    energyActivityLevel: JurcaFitness.ActivityLevel? = nil,
                    dismissedWorkoutSpans: [String] = [],
                    activity: ActivityLevel = .light) {
            self.profileSex = profileSex
            self.energyProfile = energyProfile
            self.energyCalibrationEnabled = energyCalibrationEnabled
            self.energyManualVO2 = energyManualVO2
            self.energyActivityLevel = energyActivityLevel
            self.dismissedWorkoutSpans = dismissedWorkoutSpans
            self.activity = activity
        }
    }

    public static func settings(_ args: [String: Any]) -> Settings {
        let sex = args["sex"] as? String ?? ""
        var settings = Settings(profileSex: sex, dismissedWorkoutSpans: args["dismissedWorkouts"] as? [String] ?? [],
                                activity: (args["activity"] as? String).flatMap(ActivityLevel.init(rawValue:)) ?? .light)
        if let raw = args["energyProfile"] as? [String: Any],
           let weight = raw["weightKg"] as? NSNumber, let height = raw["heightCm"] as? NSNumber,
           let age = raw["age"] as? NSNumber, let maxHR = raw["maxHR"] as? NSNumber,
           [weight.doubleValue, height.doubleValue, age.doubleValue, maxHR.doubleValue].allSatisfy({ $0.isFinite && $0 > 0 }) {
            let formula = BmrFormulaLog.decode(args["formulaLog"] as? String ?? "").current
            settings.energyProfile = UserProfile(weightKg: weight.doubleValue, heightCm: height.doubleValue,
                age: age.doubleValue, sex: sex, maxHR: maxHR.doubleValue, basalFormula: formula)
        }
        settings.energyCalibrationEnabled = args["energyCalibration"] as? Bool ?? false
        if let value = args["manualVO2max"] as? NSNumber, value.doubleValue.isFinite, value.doubleValue > 0,
           let day = args["manualVO2maxDay"] as? String, day.count == 10 {
            let weight = (args["manualVO2maxWeightKg"] as? NSNumber)?.doubleValue
            settings.energyManualVO2 = .init(vo2max: value.doubleValue, day: day, weightKg: weight.flatMap { $0 > 0 ? $0 : nil })
        }
        settings.energyActivityLevel = (args["activityLevelOverride"] as? NSNumber)
            .flatMap { JurcaFitness.ActivityLevel(rawValue: $0.intValue) }
        return settings
    }

    private struct RepairKey: Equatable, Sendable { let device: String, day: String }
    /// The device and the day that this store's today was last repaired for.
    private static let repaired = StoreMemo<RepairKey, Bool>()
    private static let stepCache = EnergyStepMovementCache()

    @MainActor
    public static func repairToday(reader: StoreReader, settings: Settings, dailyRows: [DailyMetric],
                                  profile: UserProfile, now: Date) async {
        let key = RepairKey(device: reader.activeDeviceId, day: GooseDay(of: now).iso)
        guard repaired.value(for: key, in: reader.store) == nil else { return }
        // Before the work, so that a second call in the meantime does not do it too.
        repaired.keep(true, for: key, in: reader.store)
        let inputs = refreshInputs(settings: settings, dailyRows: dailyRows)
        let done = await EnergyModelRefresh.perform(reader: reader, days: 1, profile: profile, now: now,
                                                    inputs: inputs, stepCache: stepCache)
        if !done.ok { repaired.forget() }
    }

    private static func refreshInputs(settings: Settings, dailyRows: [DailyMetric]) -> EnergyModelRefresh.Inputs {
        EnergyModelRefresh.Inputs(dailyRows: dailyRows, manualVO2: settings.energyManualVO2,
            activityLevelOverride: settings.energyActivityLevel, calibrationEnabled: settings.energyCalibrationEnabled,
            refreshMaxDays: EnergyModelRefresh.refreshMaxDays, dismissedDetectedSpans: settings.dismissedWorkoutSpans,
            latestPeakMET: nil)
    }

    /// Fill only gaps in the requested strip. Existing current-generation rows belong to the
    /// normal sync/refresh pipeline. Days without HR need no model write and retain other sources.
    @MainActor
    private static func prepare(_ dates: ClosedRange<GooseDay>, reader: StoreReader, settings: Settings,
                                dailyRows: [DailyMetric], profile: UserProfile, now: Date) async {
        guard let rows = try? await reader.store.whoopDailyEnergy(deviceId: reader.activeDeviceId,
                  from: dates.lowerBound.iso, to: dates.upperBound.iso) else { return }
        let ready = Set(rows.filter { $0.modelVersion == WhoopDailyEnergyEstimate.modelVersion }.map(\.day))
        let days = GooseDay.days(from: dates.lowerBound, to: dates.upperBound)
        let inputs = refreshInputs(settings: settings, dailyRows: dailyRows)
        for missing in days.split(whereSeparator: { ready.contains($0.iso) }) {
            guard !Task.isCancelled, let last = missing.last else { return }
            let outcome = await EnergyModelRefresh.perform(reader: reader, days: missing.count, profile: profile,
                now: now, inputs: inputs, stepCache: stepCache, endingOn: last)
            guard outcome.ok else { return }
        }
    }

    public struct Output: Encodable, Sendable {
        public var today: String
        public var available: Bool
        public var measuredMeanKcal: Double?
        public var allDaysMeanKcal: Double?
        public var measuredDays: Int
        public var totalDays: Int
        /// The fewest days that either mean rests on. With fewer measured days there is no `observedKcalPerKg` either.
        public var neededDays = MeanStretch(days: CoreEnergyPlan.windowDays).daysNeeded
        public var burnQuality: String?
        public var balanceIntakeDays: Int?
        public var balanceKcal: Double?
        public var balanceLowKcal: Double?
        public var balanceHighKcal: Double?
        public var balanceConfidence: String?
        public var balanceWindowDays: Int?
        public var intakeDays: Int
        public var thermicEffectKcal: Double?
        public var todayIntakeKcal: Double?
        public var todayProteinG: Double?
        public var todayCarbsG: Double?
        public var todayFatG: Double?
        public var todayProjectedBurnKcal: Double?
        public var todayBalanceKcal: Double?
        public var todayVerdict: String?
        public var activity: String
        public var targetKgPerWeek: Double
        public var targetDailyKcal: Double?
        public var dailyDeltaKcal: Double?
        public var observedKcalPerKg: Double?
        public var currentFormula: String
        public var formulaTdeeKcal: Double?
        public var formulas: [Formula]
        public var corridorKcal: [Double]
        public var corridorSpreadKcal: Double?
        public var burnedByDay: [String: Double] = [:]
        public var burnBasis: BurnBasis? = nil
    }
    public struct Formula: Encodable, Sendable { public var formula: String; public var basalKcal: Double?; public var available: Bool; public var switchDeltaKcal: Double? }

    @MainActor
    public static func plan(reader: StoreReader, settings: Settings, activity: ActivityLevel, targetKgPerWeek: Double,
                            now: Date = Date()) async -> Output {
        let today = GooseDay(of: now).iso
        guard let profile = settings.energyProfile else {
            return Output(today: today, available: false, measuredDays: 0, totalDays: 0, intakeDays: 0,
                          activity: activity.rawValue, targetKgPerWeek: targetKgPerWeek, currentFormula: BasalFormula.revisedHarrisBenedict.rawValue,
                          formulas: [], corridorKcal: [])
        }
        let metrics = await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: 4_000)
        let balance = await NutritionReads.adaptiveEstimate(reader: reader, asOf: now)
        let summaries = await summaries(reader: reader, settings: settings, profile: profile, days: windowDays, now: now,
                                        adaptivePrior: balance?.estimatedDailyKcal)
        // Today is excluded: a day still in progress has a partial total.
        let burn = EnergyPlanning.measuredBurn(days: finishedDays(summaries, today: today), windowDays: windowDays)
        let nutrition = await NutritionReads.nutritionByDay(store: reader.store,
            from: StoreReader.localDayKey(now.addingTimeInterval(-Double(windowDays) * 86_400)), to: today)
        let intake = nutrition.compactMapValues(\.calories)
        let thermic = intake.compactMap { day, kcal in
            EnergyPlanning.thermicEffect(intakeKcal: kcal, proteinG: nutrition[day]?.proteinG,
                                         carbsG: nutrition[day]?.carbsG, fatG: nutrition[day]?.fatG)
        }
        let todayNutrition = nutrition[today]
        let todaySummary = summaries.last { $0.day == today }
        let todayBalance = EnergyPlanning.dailyBalance(
            intakeKcal: todayNutrition?.calories,
            thermicKcal: EnergyPlanning.thermicEffect(intakeKcal: todayNutrition?.calories, proteinG: todayNutrition?.proteinG,
                                                      carbsG: todayNutrition?.carbsG, fatG: todayNutrition?.fatG),
            projectedBurnKcal: todaySummary?.projectedTotalBurn, projectedBurnRange: todaySummary?.projectedRangeKcal)

        // The formula page and the corridor, as `EnergyPlanModel` derives them from today's body data.
        let current = profile.basalFormula
        let weight = metrics.value("weight", on: today) ?? profile.weightKg
        let height = metrics.value("height", on: today) ?? profile.heightCm
        let bodyFat = metrics.asOf("body_fat", day: today)?.value
        func basal(_ f: BasalFormula) -> Double? { basalKcal(f, profile: profile, metrics: metrics, today: today) }
        let formulaTdee = formulaTdee(profile: profile, metrics: metrics, activity: activity, today: today)
        let basis = resolveBurnBasis(
            measuredMeanKcal: burn.measuredMeanKcal,
            allDaysMeanKcal: burn.allDaysMeanKcal,
            observedBalanceKcal: balance?.estimatedDailyKcal,
            formulaTdeeKcal: formulaTdee,
            measuredDays: burn.measuredDays,
            neededDays: burn.neededDays
        )
        let corridor = EnergyCorridor(formulaKcal: basis.formulaTdeeKcal, measuredKcal: basis.measuredMeanKcal ?? basis.allDaysMeanKcal,
                                      balanceKcal: basis.observedBalanceKcal)
        // The wearer's own figure rests on measured days only.
        var observed: Double?
        if let balance, let measured = burn.measuredMeanKcal {
            let days = Double(balance.windowDays)
            observed = EnergyPlanning.observedKcalPerKg(intakeKcal: balance.averageCaloriesIn * days, burnKcal: measured * days,
                                                        weightChangeKg: balance.weightChangeKgPerDay * days)
        }
        return Output(
            today: today, available: true,
            measuredMeanKcal: burn.measuredMeanKcal, allDaysMeanKcal: burn.allDaysMeanKcal,
            measuredDays: burn.measuredDays, totalDays: burn.totalDays, neededDays: burn.neededDays, burnQuality: burn.quality.rawValue,
            balanceIntakeDays: balance?.intakeDays,
            balanceKcal: balance?.estimatedDailyKcal, balanceLowKcal: balance?.lowerBoundKcal, balanceHighKcal: balance?.upperBoundKcal,
            balanceConfidence: balance.map { "\($0.confidence)" }, balanceWindowDays: balance?.windowDays,
            intakeDays: intake.count, thermicEffectKcal: MeanStretch(days: windowDays).mean(thermic),
            todayIntakeKcal: todayNutrition?.calories, todayProteinG: todayNutrition?.proteinG,
            todayCarbsG: todayNutrition?.carbsG, todayFatG: todayNutrition?.fatG,
            todayProjectedBurnKcal: todaySummary?.projectedTotalBurn,
            todayBalanceKcal: todayBalance?.balanceKcal, todayVerdict: todayBalance.map { "\($0.verdict)" },
            activity: activity.rawValue, targetKgPerWeek: targetKgPerWeek,
            targetDailyKcal: targetKgPerWeek == 0 ? nil : EnergyPlanning.dailyEnergyDelta(targetKgPerWeek: targetKgPerWeek),
            dailyDeltaKcal: EnergyPlanning.dailyEnergyDelta(targetKgPerWeek: targetKgPerWeek,
                                                            kcalPerKg: observed ?? EnergyPlanning.wishnofskyKcalPerKg),
            observedKcalPerKg: observed, currentFormula: current.rawValue, formulaTdeeKcal: formulaTdee,
            formulas: BasalFormula.allCases.map { f in
                Formula(formula: f.rawValue, basalKcal: basal(f), available: !f.needsBodyFat || bodyFat != nil,
                        switchDeltaKcal: BasalRate.switchDelta(from: current, to: f, weightKg: weight, heightCm: height,
                                                               age: profile.age, sex: profile.sex, bodyFatPercent: bodyFat))
            },
            corridorKcal: corridor.present, corridorSpreadKcal: corridor.spreadKcal,
            burnedByDay: Dictionary(summaries.compactMap { s in s.totalBurnedSoFar.map { (s.day, $0) } },
                                    uniquingKeysWith: { _, last in last }),
            burnBasis: basis)
    }

    /// The basal rate of today's body by `formula`: what was last measured of it, else what the profile says.
    private static func basalKcal(_ formula: BasalFormula, profile: UserProfile, metrics: BodyMetrics, today: String) -> Double? {
        BasalRate.kcalPerDay(formula, weightKg: metrics.value("weight", on: today) ?? profile.weightKg,
                             heightCm: metrics.value("height", on: today) ?? profile.heightCm, age: profile.age, sex: profile.sex,
                             bodyFatPercent: metrics.asOf("body_fat", day: today)?.value)
    }

    /// What the wearer's formula gives for a whole day of today's body: one figure for the calorie goal and for the usual day.
    static func formulaTdee(profile: UserProfile, metrics: BodyMetrics, activity: ActivityLevel, today: String) -> Double? {
        basalKcal(profile.basalFormula, profile: profile, metrics: metrics, today: today)
            .flatMap { EnergyPlanning.formulaTdee(basalKcal: $0, activity: activity) }
    }

    /// The burn of each day before `today`, whose own total is still running.
    static func finishedDays(_ summaries: [DailyEnergySummary], today: String) -> [BurnDay] {
        summaries.filter { $0.day < today }.compactMap { s in
            s.totalBurnedSoFar.map { BurnDay(day: s.day, totalKcal: $0, source: s.source, coverage: s.coverage.energy) }
        }
    }

    /// The day summaries of the last `days` days as Apple's `energySummaries` builds them: daily rows, logged
    /// sessions with their heart-rate fills, the activity shape and today's repair.
    @MainActor
    public static func summaries(reader: StoreReader, settings: Settings, profile: UserProfile, days: Int,
                                 now: Date = Date(), adaptivePrior: Double? = nil, repairToday: Bool = true,
                                 preparing dates: ClosedRange<GooseDay>? = nil,
                                 endingOn: GooseDay? = nil) async -> [DailyEnergySummary] {
        // Bound historical reads to the selected strip. Keep the real clock for open/closed decisions.
        let readThrough: Date
        if let span = endingOn?.span {
            readThrough = min(now, Date(timeIntervalSince1970: Double(span.upperBound - 1)))
        } else {
            readThrough = now
        }
        let last = GooseDay(of: readThrough).iso
        let windowDays = days
        let from = StoreReader.localDayKey(readThrough.addingTimeInterval(-Double(windowDays + 1) * 86_400))
        let daily = StoreReader.mergeDaily(imported: await reader.unionDailyMetrics(from: from, to: last),
                                           computed: await reader.unionComputedDailyMetrics(from: from, to: last))
        if let dates, dates.lowerBound.date.days(to: dates.upperBound.date) < FoodScore.window {
            await prepare(dates, reader: reader, settings: settings, dailyRows: daily, profile: profile, now: now)
        }
        // Logged sessions as the Apple summaries read them: one row per session, heart-rate fills overlaid.
        let raw = await reader.rawWorkoutRows(from: Int(readThrough.timeIntervalSince1970) - (windowDays + 2) * 86_400,
            to: Int(readThrough.timeIntervalSince1970) + 86_400, dismissedDetectedSpans: settings.dismissedWorkoutSpans)
        let workouts = await WorkoutHeartRateFills.overlay(WorkoutSource.dedupCrossSource(raw).sorted { $0.startTs > $1.startTs },
                                                           store: reader.store)
        let shape = await EnergySummaryStoreReads.activityShape(reader: reader, now: now)
        return await EnergySummaryStoreReads.summaries(reader: reader, days: windowDays, dailyRows: daily,
            workouts: workouts, profile: profile, hrMax: profile.maxHR, calibrationEnabled: settings.energyCalibrationEnabled,
            now: now, shape: shape, adaptivePrior: adaptivePrior, readThrough: readThrough) {
            if repairToday {
                await Self.repairToday(reader: reader, settings: settings, dailyRows: daily, profile: profile, now: now)
            }
        }
    }

    /// Records today's intake (a typed zero means "ate nothing"), keeping any macros already entered.
    public static func recordIntake(store: WhoopStore, kcal: Double, now: Date = Date()) async -> Bool {
        let today = GooseDay(of: now).iso
        let existing = await NutritionReads.manualNutrition(store: store, on: today)
        return await NutritionReads.recordManualNutrition(store: store, .init(
            day: today, calories: kcal, proteinG: kcal == 0 ? nil : existing?.proteinG,
            carbsG: kcal == 0 ? nil : existing?.carbsG, fatG: kcal == 0 ? nil : existing?.fatG, isConfirmedNoIntake: kcal == 0))
    }
}
