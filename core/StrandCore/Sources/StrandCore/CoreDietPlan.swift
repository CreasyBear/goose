import Foundation
import CoreFoundation
import StrandAnalytics
import WhoopStore

public enum CoreDietPlan {
    /// Standard Goose assumed body weight (`copy-and-formats.md`: "The whole app assumes one body: 70 kg, 170 cm, 30 years").
    public static let assumedWeightKg: Double = 70.0
    public static let assumedHeightCm: Double = 170.0
    public static let assumedAgeYears: Int = 30
    /// Shared preference key storing the plan's baseline daily burn (`DC-DUR-048`, `DC-P3FBW-138`, `DC-P3FBW-140`).
    public static let planBurnStorageKey = "goose.food.planBurnKcal"

    /// Unified day target resolution shared by `FoodDay`, `DietPlan`, and `GooseCore+Food` (`DC-P3FBW-140`).
    public struct ResolvedDayTargets: Equatable, Sendable, Codable {
        public var kcal: Int
        public var proteinG: Double
        public var carbsG: Double
        public var fatG: Double
        public var fiberG: Double
        public var basis: FoodTargets.CalorieBasis
        public var assumesWeightText: String?

        public init(
            kcal: Int,
            proteinG: Double,
            carbsG: Double,
            fatG: Double,
            fiberG: Double,
            basis: FoodTargets.CalorieBasis,
            assumesWeightText: String? = nil
        ) {
            self.kcal = kcal
            self.proteinG = proteinG
            self.carbsG = carbsG
            self.fatG = fatG
            self.fiberG = fiberG
            self.basis = basis
            self.assumesWeightText = assumesWeightText
        }
    }

    /// Exports `food.plan` in portable v2 via `DietPlan` codec (`DC-DUR-047`).
    public static func exportPortablePlan(from defaults: any GoalPreferenceStorage = GoalPreferences.standard) -> String? {
        guard let raw = defaults.object(forKey: DietPlan.storageKey) as? String,
              let plan = DietPlan.decode(raw) else { return nil }
        return plan.encoded()
    }

    /// Validates and applies portable v2 `food.plan` without copying local permissions (`DC-DUR-047`).
    @discardableResult
    public static func applyPortablePlan(_ raw: Any?, to defaults: any GoalPreferenceStorage = GoalPreferences.standard) -> Bool {
        guard let text = raw as? String,
              let plan = DietPlan.decode(text),
              plan.startWeightKg.isFinite, plan.startWeightKg > 0,
              let canonical = plan.encoded() else { return false }
        defaults.set(canonical, forKey: DietPlan.storageKey)
        return true
    }

    /// Exports `goose.food.planBurnKcal` in portable v2 only when stored as a positive finite `Double` (`DC-DUR-048`).
    public static func exportPortablePlanBurnKcal(from defaults: any GoalPreferenceStorage = GoalPreferences.standard) -> Double? {
        guard let num = defaults.object(forKey: planBurnStorageKey) as? NSNumber,
              CFGetTypeID(num) != CFBooleanGetTypeID() else { return nil }
        let value = num.doubleValue
        return (value.isFinite && value > 0) ? value : nil
    }

    /// Validates and applies portable v2 `goose.food.planBurnKcal` as a positive finite `Double` (`DC-DUR-048`).
    @discardableResult
    public static func applyPortablePlanBurnKcal(_ raw: Any?, to defaults: any GoalPreferenceStorage = GoalPreferences.standard) -> Bool {
        guard let num = raw as? NSNumber,
              CFGetTypeID(num) != CFBooleanGetTypeID() else { return false }
        let value = num.doubleValue
        guard value.isFinite, value > 0 else { return false }
        defaults.set(value, forKey: planBurnStorageKey)
        return true
    }

    /// Persists `plan` and optional `burnKcal` atomically into `defaults` (`DC-P3FBW-138`).
    @discardableResult
    public static func savePlan(
        _ plan: DietPlan?,
        burnKcal: Double?,
        to defaults: any GoalPreferenceStorage = GoalPreferences.standard
    ) -> Bool {
        guard let plan else {
            defaults.removeObject(forKey: DietPlan.storageKey)
            defaults.removeObject(forKey: planBurnStorageKey)
            return true
        }
        guard plan.startWeightKg.isFinite, plan.startWeightKg > 0, let encoded = plan.encoded() else {
            return false
        }
        defaults.set(encoded, forKey: DietPlan.storageKey)
        if let burnKcal, burnKcal.isFinite, burnKcal > 0 {
            defaults.set(burnKcal, forKey: planBurnStorageKey)
        }
        return true
    }

    /// Single owner for daily energy & macro targets across `FoodDay` and `DietPlan` (`DC-P3FBW-140`).
    /// Supply only a finished day's burn. Without a plan or fixed goal it remains a measured
    /// maintenance estimate. Food displays only visible saved plans and explicit goals.
    public static func resolveTargets(
        day: String? = nil,
        fullDayBurnKcal: Double = 0,
        male: Bool? = nil,
        weightKg: Double? = nil,
        heightCm: Double? = nil,
        age: Int? = nil,
        isSampleMode: Bool = false,
        forFoodDisplay: Bool = false,
        defaults: any GoalPreferenceStorage = GoalPreferences.standard
    ) -> ResolvedDayTargets? {
        let savedPlan = (defaults.object(forKey: DietPlan.storageKey) as? String).flatMap(DietPlan.decode)
        let storedPlanBurn = exportPortablePlanBurnKcal(from: defaults)
        let cleanFullDayBurn = (fullDayBurnKcal.isFinite && fullDayBurnKcal > 0) ? fullDayBurnKcal : nil

        if let plan = savedPlan {
            guard !forFoodDisplay || !plan.hideNumbers else { return nil }
            let effectiveBurn = cleanFullDayBurn ?? storedPlanBurn
            guard let burn = effectiveBurn else { return nil }
            let resolvedWeight = (weightKg.flatMap { $0.isFinite && $0 > 0 ? $0 : nil }) ?? assumedWeightKg
            let assumesText = (!isSampleMode && (weightKg == nil || (weightKg ?? 0) <= 0)) ? "Assumes 70 kg" : nil
            let person = DietPerson(weightKg: resolvedWeight, heightCm: heightCm, age: age, male: male)
            let targets = DietTargets.resolve(plan, person: person, burnKcal: burn)
            let resolvedDay = day ?? plan.startDay
            let kcalVal = max(Int(DietTargets.kcal(on: resolvedDay, plan: plan, result: targets).rounded()), Int(FoodTargets.minimumKcal))
            let macros = FoodTargets.macros(plan: plan, result: targets, day: resolvedDay)
            let refs = FoodReference.values(
                profileSex: male == true ? "male" : (male == false ? "female" : ""),
                age: age ?? assumedAgeYears,
                weightKg: resolvedWeight,
                heightCm: heightCm,
                energyKcal: Double(kcalVal)
            )
            let fiber = refs[.fiberG]?.amount ?? 30.0
            return ResolvedDayTargets(
                kcal: kcalVal,
                proteinG: macros.proteinG,
                carbsG: macros.carbsG,
                fatG: macros.fatG,
                fiberG: fiber,
                basis: .plan,
                assumesWeightText: assumesText
            )
        }

        let fixedRaw = (defaults.object(forKey: FoodTargets.Keys.calories) as? NSNumber)?.doubleValue
        let planFallback = cleanFullDayBurn.flatMap {
            FoodTargets.calories(measuredMeanKcal: $0, allDaysMeanKcal: nil, formulaTdeeKcal: nil, dailyDeltaKcal: 0)
        }
        guard let cal = FoodTargets.calories(fixedKcal: fixedRaw, plan: planFallback),
              !forFoodDisplay || cal.basis == .fixed else {
            return nil
        }
        let pShare = (defaults.object(forKey: FoodTargets.Keys.proteinPercent) as? NSNumber)?.doubleValue ?? FoodTargets.defaultSplit.protein
        let cShare = (defaults.object(forKey: FoodTargets.Keys.carbsPercent) as? NSNumber)?.doubleValue ?? FoodTargets.defaultSplit.carbs
        let fShare = (defaults.object(forKey: FoodTargets.Keys.fatPercent) as? NSNumber)?.doubleValue ?? FoodTargets.defaultSplit.fat
        guard let macros = FoodTargets.macros(kcal: cal.kcal, protein: pShare, carbs: cShare, fat: fShare) else {
            return nil
        }
        let refs = FoodReference.values(
            profileSex: male == true ? "male" : (male == false ? "female" : ""),
            age: age ?? assumedAgeYears,
            weightKg: weightKg,
            heightCm: heightCm,
            energyKcal: cal.kcal
        )
        return ResolvedDayTargets(
            kcal: Int(cal.kcal.rounded()),
            proteinG: macros.proteinG,
            carbsG: macros.carbsG,
            fatG: macros.fatG,
            fiberG: refs[.fiberG]?.amount ?? 30.0,
            basis: cal.basis,
            assumesWeightText: nil
        )
    }
    public struct Resolved: Encodable, Sendable {
        public var result: DietTargets.Result
        public var forecast: DietForecast.Forecast
        public var dayKcal: Double
        public var dayMacros: FoodTargets.Macros
    }

    public struct ProgressWire: Encodable, Sendable {
        var kind: String
        var goal: String?
        var startKg: Double
        var trendKg: Double
        var goalKg: Double?
        var fraction: Double?
        var stage: String?
        var doneKg: Double?
        var leftKg: Double?
        var inRange: Bool?
        var weeksInRange: Int?
        var weightSteady: Bool?
        var working: Bool?
        var bodyFatChange: Double?
        var waistChangeCm: Double?
        var strengthChangePercent: Double?
        /// The lifts behind `strengthChangePercent`, each with its two sessions and their days.
        var strengthLifts: [LiftChange]?

        init(_ p: DietProgress.Progress) {
            switch p {
            case .way(let w):
                kind = "way"; goal = w.goal.rawValue; startKg = w.startKg; trendKg = w.trendKg; goalKg = w.goalKg
                fraction = w.fraction; stage = w.stage.rawValue; doneKg = w.doneKg; leftKg = w.leftKg
            case .hold(let h):
                kind = "hold"; startKg = h.startKg; trendKg = h.trendKg; inRange = h.inRange; weeksInRange = h.weeksInRange
            case .recomp(let r):
                kind = "recomp"; startKg = r.startKg; trendKg = r.trendKg; weightSteady = r.weightSteady; working = r.working
                bodyFatChange = r.bodyFatChange; waistChangeCm = r.waistChangeCm; strengthChangePercent = r.strengthChangePercent
            }
        }
    }

    /// One day of the plan as the Food page shows it (`DietDayResolver`), with the reads iOS's `ForgeFoodModel` makes.
    public struct DayWire: Encodable, Sendable {
        var result: DietTargets.Result
        var dayKcal: Double
        var dayMacros: FoodTargets.Macros
        var phase: String
        var activeBonusKcal: Double
        var isTrainingDay: Bool
        var planBurnKcal: Double
        var dayComplete: Bool
        /// `estimate` with the real burn, or `missing` with what it still needs.
        var expenditure: String
        var realBurnKcal: Double?
        var realBurnLowKcal: Double?
        var realBurnHighKcal: Double?
        var strapKcal: Double?
        /// The completely logged days that `strapKcal` rests on, or that the strap measured so far.
        var strapDays: Int?
        var trendKgPerWeek: Double?
        var completeDays: Int
        var weighIns: Int?
        /// iOS shows "Training day" or "Rest day" only when the plan shifts calories and the week mixes both.
        var showsTrainingLabel: Bool
        /// iOS names the active-day extra once it reaches `DietActiveDay.shownFromKcal`.
        var showsActiveBonus: Bool
        /// What the real burn needs (`DietExpenditure.minCompleteDays`, `minWeighIns`), for the card that says so.
        var needCompleteDays = DietExpenditure.minCompleteDays
        var needWeighIns = DietExpenditure.minWeighIns
    }

    /// The resolved strength history (imports and NOOP's own sessions) of the last year.
    public static func strengthHistory(reader: StoreReader, dismissed: [String], now: Int) async -> ResolvedStrengthHistory {
        let fusion = await TrainingSessionResolver.read(reader: reader, from: now - 365 * 86_400, to: now + 86_400,
                                                        dismissedDetectedSpans: dismissed)
        return await StrengthHistoryReader.read(store: reader.store, days: 365, now: now) { fusion }
    }

    /// The strength days the plan counts as training: logged strength work (decoupled from CoachPlanStore).
    public static func trainingDays(reader: StoreReader, dismissed: [String], now: Int,
                                    history known: ResolvedStrengthHistory? = nil) async -> DietTrainingDays {
        let history: ResolvedStrengthHistory
        if let known { history = known } else { history = await strengthHistory(reader: reader, dismissed: dismissed, now: now) }
        let offset = HostTimeZone.offsetSec(forEpoch: now)
        let logged = Set(TrainingLoadLanes.strengthByDay(history.workouts, tzOffsetSeconds: offset).filter { $0.value > 0 }.keys)
        return DietTrainingDays(planned: [], logged: logged)
    }

    public static func strengthChanges(_ history: ResolvedStrengthHistory, since: String) -> [LiftChange] {
        StrengthSession.mainLiftChanges(workouts: history.workouts, templates: history.templates, since: since,
                                        tzOffsetSeconds: HostTimeZone.offsetSec(forEpoch: Int(Date().timeIntervalSince1970)))
    }

    public struct DayContext {
        public var day: DietDayResolver.Day
        public var person: DietPerson
        public var complete: Set<String>
        public var weights: [(day: String, kg: Double)]
        public var history: ResolvedStrengthHistory
        public var assumedBodyFields: [String] = []
    }

    public static func dayContext(plan: DietPlan, person: DietPerson, burn: Double, kcalPerKg: Double?, args: [String: Any],
                                  store: WhoopStore, reader: StoreReader, day: String,
                                  now: Date = Date(), assumedBodyFields: [String] = []) async -> DayContext {
        let today = StoreReader.localDayKey(now)
        let cal = HostTimeZone.calendar(at: now)
        let from = cal.date(byAdding: .day, value: -(DietExpenditure.windowDays - 1), to: now)
            .map(StoreReader.localDayKey) ?? today
        let complete = (try? await store.foodCompleteDays(from: from, to: today)) ?? []
        let intake = (await NutritionReads.nutritionByDay(store: store, from: from, to: today)).compactMapValues { $0.calories }
        let weighFrom = cal.date(byAdding: .day, value: -120, to: now).map(StoreReader.localDayKey) ?? today
        let weights = await WeightSeries.series(reader: reader, from: weighFrom, to: today).map { (day: $0.day, kg: $0.value) }
        var burned: [String: Double] = [:]
        for (k, v) in args["burnedByDay"] as? [String: Any] ?? [:] { if let n = v as? NSNumber { burned[k] = n.doubleValue } }
        var withFat = person
        let metrics = await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: 365)
        withFat.bodyFatPercent = metrics.latest("body_fat")?.value
        let nowSec = Int(now.timeIntervalSince1970)
        let dismissed = args["dismissedWorkouts"] as? [String] ?? []
        let history = await strengthHistory(reader: reader, dismissed: dismissed, now: nowSec)
        let training = await trainingDays(reader: reader, dismissed: dismissed, now: nowSec, history: history)
        let inputs = DietDayResolver.Inputs(plan: plan, person: withFat, strapBurnKcal: burn, kcalPerKg: kcalPerKg,
                                            burnedByDay: burned, completeDays: complete, intakeByDay: intake,
                                            weighIns: weights, training: training, today: today)
        return DayContext(day: DietDayResolver.resolve(inputs, day: day, now: now), person: withFat,
                          complete: complete, weights: weights, history: history, assumedBodyFields: assumedBodyFields)
    }

    /// The week a dismissed suggestion belongs to: this week's Monday, as iOS's `ForgeFoodModel.adviceWeek`.
    public static var adviceWeek: String {
        adviceWeek(at: Date())
    }

    public static func adviceWeek(at now: Date) -> String {
        var c = HostTimeZone.calendar(at: now)
        c.firstWeekday = 2
        return StoreReader.localDayKey(c.dateInterval(of: .weekOfYear, for: now)?.start ?? now)
    }

    /// This week's suggestions for the plan (`DietAdvice`) from the same inputs iOS's `ForgeFoodModel.loadAdvice` reads.
    /// Excludes unfinished `today` unless `ctx.complete` marks `today` complete (`OPEN-1`), preventing a morning breakfast
    /// from lowering the 7-day protein mean and triggering false `proteinLow` advice.
    public static func advice(plan: DietPlan, context ctx: DayContext, kcalPerKg: Double?, dismissedRaw: [String],
                              store: WhoopStore, now: Date = Date()) async -> (suggestions: [DietAdvice.Suggestion], proteinMeanG: Double?, proteinDays: Int,
                                                           lifts: [LiftChange]) {
        let cal = HostTimeZone.calendar(at: now)
        func key(_ back: Int) -> String { StoreReader.localDayKey(cal.date(byAdding: .day, value: -back, to: now) ?? now) }
        let today = key(0)
        let main = DietTargets.resolve(plan, person: ctx.person, burnKcal: ctx.day.planBurnKcal, kcalPerKg: kcalPerKg)
        let days21 = await FoodLog.totals(store: store, from: key(20), to: today)
            .filter { !$0.totals.isEmpty && ($0.day < today || ctx.complete.contains($0.day)) }
        let last7 = days21.filter { $0.day >= key(6) }
        let proteins = last7.compactMap { $0.totals[.proteinG] }
        let weights7 = ctx.weights.filter { $0.day >= key(6) }.count
        let trend = DietAdjust.slopePerWeek(ctx.weights.filter { $0.day >= key(20) }, halves: key(10))
        let age = WeightSeries.date(forDay: plan.startDay).flatMap { cal.dateComponents([.day], from: $0, to: now).day } ?? 0
        let proteinMean = MeanStretch.week.mean(proteins)
        let lifts = strengthChanges(ctx.history, since: key(28))
        let inputs = DietAdvice.Inputs(goal: main.goal, proteinMeanG: proteinMean, proteinGoalG: main.proteinG,
                                       weighInsLast7: weights7, loggedDaysLast7: last7.count,
                                       strengthChange4WeeksPercent: LiftChange.averagePercent(lifts),
                                       trend3WeeksKgPerWeek: trend, loggedDaysLast21: days21.count,
                                       inBreakOrHolding: ctx.day.phase != .main, planAgeDays: age)
        let week = adviceWeek(at: now)
        let dismissed = Set(dismissedRaw.filter { $0.hasPrefix(week + ":") }
            .compactMap { DietAdvice.Kind(rawValue: String($0.dropFirst(week.count + 1))) })
        return (DietAdvice.suggestions(inputs, dismissed: dismissed), proteinMean, proteins.count, lifts)
    }

    public static func run(_ op: String, args: [String: Any], store: WhoopStore, reader: StoreReader) async -> String {
        func double(_ k: String) -> Double? {
            guard let v = (args[k] as? NSNumber)?.doubleValue, v.isFinite, v > 0 else { return nil }
            return v
        }
        let sex = (args["sex"] as? String ?? "").lowercased()
        let explicitWeight = double("weightKg")
        let explicitHeight = double("heightCm")
        let explicitAge = (args["age"] as? Int).flatMap { $0 > 0 ? $0 : nil }
        var assumed: [String] = []
        if explicitWeight == nil { assumed.append("weight_assumed_70kg") }
        let person = DietPerson(weightKg: explicitWeight ?? assumedWeightKg, heightCm: explicitHeight,
                                age: explicitAge,
                                male: sex == "male" ? true : sex == "female" ? false : nil)
        let explicitBurn = double("burnKcal") ?? exportPortablePlanBurnKcal()
        let formulaFallback = BasalRate.kcalPerDay(
            .mifflinStJeor,
            weightKg: person.weightKg,
            heightCm: person.heightCm ?? assumedHeightCm,
            age: Double(person.age ?? assumedAgeYears),
            sex: sex,
            bodyFatPercent: nil
        ).flatMap { EnergyPlanning.formulaTdee(basalKcal: $0, activity: .light) }
        if explicitBurn == nil { assumed.append("burn_formula_assumed") }
        let burn = explicitBurn ?? formulaFallback ?? FoodTargets.minimumKcal
        let kcalPerKg = double("kcalPerKg")
        let now = Date()
        let today = StoreReader.localDayKey(now)

        switch op {
        case "food.planResolve":
            guard let plan = DietPlan.decode(args["plan"] as? String) else { return "null" }
            let result = DietTargets.resolve(plan, person: person, burnKcal: burn, kcalPerKg: kcalPerKg)
            let day = args["day"] as? String ?? today
            let forecast = DietForecast.project(startKg: person.weightKg, goalKg: result.goalWeightKg, intakeKcal: result.averageKcal,
                                                burnKcal: result.burnKcal, kcalPerKg: kcalPerKg ?? DietTargets.defaultKcalPerKg,
                                                dietBreakEveryWeeks: DietProgram.dietBreakEveryWeeks(plan))
            return CoreRead.json(Resolved(result: result, forecast: forecast,
                                          dayKcal: DietTargets.kcal(on: day, plan: plan, result: result),
                                          dayMacros: FoodTargets.macros(plan: plan, result: result, day: day)))
        case "food.planDay":
            guard let plan = DietPlan.decode(args["plan"] as? String) else { return "null" }
            let day = args["day"] as? String ?? today
            let ctx = await dayContext(plan: plan, person: person, burn: burn, kcalPerKg: kcalPerKg, args: args,
                                       store: store, reader: reader, day: day, now: now, assumedBodyFields: assumed)
            let r = ctx.day
            let complete = ctx.complete
            let training = await trainingDays(reader: reader, dismissed: args["dismissedWorkouts"] as? [String] ?? [],
                                              now: Int(Date().timeIntervalSince1970), history: ctx.history)
            let isComplete = ((try? await store.foodCompleteDays(from: day, to: day)) ?? []).contains(day)
            var wire = DayWire(result: r.result, dayKcal: r.calories.kcal, dayMacros: r.macros, phase: r.phase.rawValue,
                               activeBonusKcal: r.activeBonusKcal, isTrainingDay: r.isTrainingDay, planBurnKcal: r.planBurnKcal,
                               dayComplete: isComplete, expenditure: "missing", completeDays: complete.count,
                               showsTrainingLabel: plan.effectiveDayShift > 0
                                   && (1...6).contains(DietTargets.weekTrainingCount(day, plan: plan, training: training)),
                               showsActiveBonus: r.activeBonusKcal >= DietActiveDay.shownFromKcal)
            switch r.expenditure {
            case .estimate(let e):
                wire.expenditure = "estimate"; wire.realBurnKcal = e.burnKcal
                wire.realBurnLowKcal = e.rangeKcal.lowerBound; wire.realBurnHighKcal = e.rangeKcal.upperBound
                wire.strapKcal = e.strapKcal; wire.strapDays = e.strapDays; wire.trendKgPerWeek = e.trendKgPerWeek; wire.completeDays = e.completeDays
            case .missing(let days, let weighIns):
                wire.completeDays = days; wire.weighIns = weighIns
            }
            return CoreRead.json(wire)
        case "food.planAdvice":
            // This week's suggestions on the plan page (iOS `DietAdviceCard`): kind and action, at most three, without
            // those dismissed this week. `dismissed` holds the stored "week:kind" entries under iOS's key.
            guard let plan = DietPlan.decode(args["plan"] as? String) else { return "null" }
            let ctx = await dayContext(plan: plan, person: person, burn: burn, kcalPerKg: kcalPerKg, args: args,
                                       store: store, reader: reader, day: today, now: now, assumedBodyFields: assumed)
            let a = await advice(plan: plan, context: ctx, kcalPerKg: kcalPerKg,
                                 dismissedRaw: args["dismissed"] as? [String] ?? [], store: store, now: now)
            struct Item: Encodable { var kind: String; var action: String }
            struct Source: Encodable { var group: String; var grams: Int }
            struct Wire: Encodable {
                var suggestions: [Item]; var week: String
                /// The mean of the last seven days and the days it rests on. No mean below `MeanStretch.week`.
                var proteinMeanG: Double?; var proteinDays: Int
                /// The protein page: the plan's goal, the groups the plan allows and the portions that close the gap.
                var proteinGoalG: Double; var proteinFoods: [Source]; var proteinPortions: Int
                /// The lifts of the last four weeks behind `strengthStalled`, each with its two sessions and their days.
                var strengthLifts: [LiftChange]
            }
            let goalG = DietTargets.resolve(plan, person: ctx.person, burnKcal: ctx.day.planBurnKcal, kcalPerKg: kcalPerKg).proteinG
            return CoreRead.json(Wire(suggestions: a.suggestions.map { Item(kind: $0.kind.rawValue, action: $0.action.rawValue) },
                                      week: adviceWeek, proteinMeanG: a.proteinMeanG, proteinDays: a.proteinDays, proteinGoalG: goalG,
                                      proteinFoods: DietProteinSources.groups(addon: plan.addon)
                                          .map { Source(group: $0.group.rawValue, grams: $0.grams) },
                                      proteinPortions: a.proteinMeanG.map { DietProteinSources.portionsToClose(goalG: goalG, meanG: $0) } ?? 0,
                                      strengthLifts: a.lifts))
        case "food.planApplyAdvice":
            // The plan after taking a suggestion that changes it (`DietAdvice.applying`); null for one that opens a page.
            guard let plan = DietPlan.decode(args["plan"] as? String),
                  let kind = DietAdvice.Kind(rawValue: args["kind"] as? String ?? ""),
                  let action = DietAdvice.Action(rawValue: args["action"] as? String ?? ""),
                  let next = DietAdvice.applying(.init(kind: kind, action: action), to: plan, today: today),
                  let text = next.encoded() else { return "null" }
            return text
        case "food.planTraining":
            // The planner's training-day step: the planner's sessions in the coming week and the usual weekdays
            // from logged strength training (`DietTrainingDays.usualWeekdays`), as iOS's `ForgeFoodModel` reads them.
            let now = Date()
            let training = await trainingDays(reader: reader, dismissed: args["dismissedWorkouts"] as? [String] ?? [],
                                              now: Int(now.timeIntervalSince1970))
            let until = Calendar.current.date(byAdding: .day, value: 6, to: now).map(StoreReader.localDayKey) ?? today
            let planned = training.planned.filter { $0 >= today && $0 <= until }.sorted()
            struct Wire: Encodable { var plannedThisWeek: [String]; var usualWeekdays: [Int] }
            return CoreRead.json(Wire(plannedThisWeek: planned, usualWeekdays: DietTrainingDays.usualWeekdays(logged: training.logged)))
        case "food.planDayComplete":
            // Whether a day is marked as completely logged; the Food page shows the mark with or without a plan.
            let day = args["day"] as? String ?? today
            let marked = ((try? await store.foodCompleteDays(from: day, to: day)) ?? []).contains(day)
            return #"{"complete":\#(marked)}"#
        case "food.planSetDayComplete":
            // Only completely logged days count toward the real burn. Propagate store write failures (`ERR-1`).
            do {
                try await store.setFoodDayComplete(args["day"] as? String ?? today, args["complete"] as? Bool ?? true)
                return #"{"ok":true}"#
            } catch is CancellationError {
                return #"{"ok":false,"error":"cancelled"}"#
            } catch {
                return #"{"ok":false,"error":"writeFailed"}"#
            }
        case "food.planSuggest":
            let from = Calendar.current.date(byAdding: .day, value: -14, to: Date()).map(StoreReader.localDayKey) ?? today
            let entries = ((try? await store.foodLogEntries(from: from, to: today)) ?? []).map(FoodLogEntryLite.init)
            let keep = (args["keep"] as? [String] ?? []).compactMap(DietPlan.Keep.init(rawValue:))
            let mode = DietPlan.Mode(rawValue: args["mode"] as? String ?? "") ?? .simple
            let s = DietSuggest.top(entries: entries, keep: keep, likesRules: args["likesRules"] as? Bool ?? false,
                                    strength: args["strength"] as? Bool ?? false, mode: mode)
            return CoreRead.json(["suggestions": s])
        case "food.planWeekly":
            guard let plan = DietPlan.decode(args["plan"] as? String) else { return "null" }
            let result = DietTargets.resolve(plan, person: person, burnKcal: burn, kcalPerKg: kcalPerKg)
            let from = Calendar.current.date(byAdding: .day, value: -21, to: Date()).map(StoreReader.localDayKey) ?? today
            let weights = await WeightSeries.series(reader: reader, from: from, to: today).map { (day: $0.day, kg: $0.value) }
            let weekStart = HostTimeZone.calendar(at: now).date(byAdding: .day, value: -6, to: now).map(StoreReader.localDayKey) ?? today
            let completeToday = ((try? await store.foodCompleteDays(from: today, to: today)) ?? []).contains(today)
            let logged = Set(((try? await store.foodLogEntries(from: weekStart, to: today)) ?? [])
                .map(\.day)
                .filter { $0 < today || completeToday }).count
            // `kcalPerKg` and `measuredDays` are those of `energy.plan`, so that the answer says what its step rests on.
            let outcome = DietAdjust.weekly(plan: plan, result: result, weighIns: weights, loggedDays: logged, today: today,
                                            kcalPerKg: kcalPerKg, measuredDays: (args["measuredDays"] as? NSNumber)?.intValue)
            return CoreRead.json(outcome)
        case "food.planProgress":
            // The way to the goal weight (`DietProgress`), as the plan page and Today's diet goal card show it: the
            // goal weight as planned, the smoothed weight trend, and for recomposition body fat and the waist.
            guard let plan = DietPlan.decode(args["plan"] as? String), !plan.hideNumbers else { return "null" }
            let from = Calendar.current.date(byAdding: .day, value: -120, to: Date()).map(StoreReader.localDayKey) ?? today
            let weights = await WeightSeries.series(reader: reader, from: from, to: today).map { (day: $0.day, kg: $0.value) }
            var bodyFat: [(day: String, value: Double)] = []
            var waist: [(day: String, value: Double)] = []
            var lifts: [LiftChange]?
            if args["body"] as? Bool == true {
                let metrics = await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: 365)
                bodyFat = metrics.series("body_fat").map { ($0.day, $0.value) }
                waist = metrics.series("waist").map { ($0.day, $0.value) }
                // iOS's plan page also weighs the main lifts since the plan began for recomposition.
                let history = await strengthHistory(reader: reader, dismissed: args["dismissedWorkouts"] as? [String] ?? [],
                                                    now: Int(Date().timeIntervalSince1970))
                lifts = strengthChanges(history, since: plan.startDay)
            }
            guard let progress = DietProgress.resolve(plan: plan, goalWeightKg: DietTargets.plannedGoalWeight(plan, person: person),
                                                      weighIns: weights, bodyFat: bodyFat, waist: waist,
                                                      strengthChangePercent: lifts.flatMap(LiftChange.averagePercent)) else { return "null" }
            var wire = ProgressWire(progress)
            if wire.strengthChangePercent != nil { wire.strengthLifts = lifts }
            return CoreRead.json(wire)
        case "food.planFit":
            // Whether a food (by id or stored group) suits the plan: 1 suits, -1 kept rare, 0 neutral.
            guard let plan = DietPlan.decode(args["plan"] as? String),
                  let motif = FoodGroupMotif.forFoodId(args["foodId"] as? String) ?? FoodGroupMotif.forGroup(args["group"] as? String)
            else { return #"{"fit":0}"# }
            return #"{"fit":\#(plan.form.fit(motif, addon: plan.addon))}"#
        default:
            return #"{"error":"unknownOp"}"#
        }
    }
}
