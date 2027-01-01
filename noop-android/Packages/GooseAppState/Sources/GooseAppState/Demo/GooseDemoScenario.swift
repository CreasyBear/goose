import Foundation
import GooseBiohack

/// The deterministic demo-scale scenario the R6-02a bench measured (`DemoPkScenarios` scale): all 20 catalog compounds
/// dosed over 21 days at their catalog default dose and interval, 63 meals, 5 schedules, 90 days of HRV / resting HR /
/// sleep with 4 journal behaviours, and 7 days of food. UTC, a fixed seed, no store and no ambient zone: the same
/// inputs on every host, for the payload ceiling check, `NoopCoreCheck` and the tests.
///
/// One dose is due: today's magnesium, set for 09:00. The other scheduled doses of today were logged by hand in the same amount,
/// so they fill their slots.
package struct GooseDemoScenario: Sendable {
    package static let day: Int64 = 86_400
    /// The demo's pinned "today": the scenario's clock never moves past it.
    package static let today = PkLocalDate(year: 2026, month: 11, day: 20)!

    package let today: TodayInputs
    package let substances: SubstancesInputs
    package let doseDetail: DoseDetailInputs
    package let foodDay: FoodDayInputs
    package let trends: TrendsInputs

    package init(seed: UInt64 = 0x6007_5E) {
        var rng = SplitMix64Unit(seed)
        let todayDate = Self.today
        let todayStart = todayDate.epochDay * Self.day
        let now = todayStart + 14 * 3_600 + 1_234
        let windowStart = todayStart - 20 * Self.day
        let bedtime = todayStart + 22 * 3_600 + 1_800

        var meals: [Int64] = []
        for d in 0..<21 {
            for hour in [8.0, 12.5, 19.0] { meals.append(windowStart + Int64(d) * Self.day + Int64((hour + rng.next() - 0.5) * 3_600)) }
        }
        var doses: [GooseDoseRecord] = []
        var schedules: [GooseScheduleRecord] = []
        for (k, spec) in PkCompoundCatalog.all.enumerated() {
            let interval = spec.titrationCadence.first?.intervalHours ?? (k % 3 == 0 ? 12 : 24)
            var t = windowStart + Int64((7 + rng.next() * 3) * 3_600)
            var n = 0
            while t < now {
                if spec.id != "magnesium_glycinate" || t < todayStart {
                    doses.append(GooseDoseRecord(id: "\(spec.id)-\(n)", compoundId: spec.id, amount: spec.defaultDose.amount,
                                                 unit: spec.defaultDose.unit, takenAtEpochSec: t, route: spec.defaultRoute,
                                                 formulation: spec.defaultFormulation, fedState: n % 2 == 0 ? .fed : .fasted,
                                                 scheduleId: k % 4 == 0 && t < todayStart ? "sch-\(spec.id)" : nil))
                }
                n += 1
                t += Int64(interval * 3_600) + Int64((rng.next() - 0.5) * 1_800)
            }
            if k % 4 == 0 {
                let steps = spec.titrationCadence.isEmpty
                    ? [GooseScheduleRecord.Step(stepIndex: 0, amount: spec.defaultDose.amount, unit: spec.defaultDose.unit,
                                                intervalHours: interval, durationDays: 28)]
                    : spec.titrationCadence.map {
                        GooseScheduleRecord.Step(stepIndex: $0.stepIndex, amount: $0.doseQuantity.amount, unit: $0.doseQuantity.unit,
                                                 intervalHours: $0.intervalHours, durationDays: $0.durationDays,
                                                 label: $0.label.isEmpty ? nil : $0.label)
                    }
                schedules.append(GooseScheduleRecord(id: "sch-\(spec.id)", compoundId: spec.id, startEpochSec: windowStart + 9 * 3_600,
                                                     steps: steps, route: spec.defaultRoute, formulation: spec.defaultFormulation))
            }
        }

        let journalStart = todayDate.plusDays(-89)
        var hrv: [Double] = [], rhr: [Double] = [], sleep: [Double] = [], magnesium: [Bool?] = []
        var behaviours: [(String, [Bool?])] = [("alcohol", []), ("caffeine_late", []), ("late_meal", [])]
        for d in 0..<90 {
            let late = rng.next() < 0.4, alcohol = rng.next() < 0.2
            hrv.append((62 + 9 * sin(Double(d) / 6) - (alcohol ? 8 : 0) - (late ? 3 : 0) + rng.next() * 6).rounded())
            rhr.append((52 + 3 * cos(Double(d) / 9) + (alcohol ? 4 : 0) + rng.next() * 3).rounded())
            sleep.append((410 + 40 * sin(Double(d) / 4) - (late ? 25 : 0) + rng.next() * 30).rounded())
            behaviours[0].1.append(alcohol)
            behaviours[1].1.append(d % 9 == 4 ? nil : late)
            behaviours[2].1.append(rng.next() < 0.3)
            magnesium.append(d % 2 == 0)
        }
        let metrics = GooseDayMetrics(recoveryPct: 64, dayStrain: 9.4, sleepMinutes: sleep[89], sleepNeedMinutes: 470,
                                      hrvMs: hrv[89], restingHrBpm: rhr[89], source: .primaryStrap)
        let archive = (0..<90).map { (k: Int) -> GooseArchiveDay in
            let restingHr = Int(rhr[k])
            let strain = Double(restingHr % 21)
            let bedtimeCaffeine: Double = k % 3 == 0 ? 20 : 60
            return GooseArchiveDay(dayIso: journalStart.plusDays(Int64(k)).description, wristValid: k % 7 != 0, hrvMs: hrv[k],
                                   restingHrBpm: restingHr, sleepMinutes: sleep[k], sleepHrCoverage: 0.95, dayStrain: strain,
                                   restModeHonored: k % 11 == 0, bedtimeCaffeineMg: bedtimeCaffeine, hasConfirmedPkDose: k % 2 == 0)
        }
        let momentum = (0..<30).map { k in
            TodayInputs.MomentumDay(dayIso: todayDate.plusDays(Int64(k - 29)).description, met: k % 6 != 2)
        }
        let zone = GooseZoneRecord.utc

        today = TodayInputs(zone: zone, nowEpochSec: now, plannedBedtimeEpochSec: bedtime,
                            doses: doses, mealEpochsSec: meals, schedules: schedules, metrics: metrics,
                            mainNight: GooseSpan(startEpochSec: todayStart - 3_600 + 600, endEpochSec: todayStart + 6 * 3_600 + 2_400),
                            nadirEpochSec: todayStart + 3 * 3_600 + 900, momentumDays: momentum, archive: archive, activeStackCount: 3)
        substances = SubstancesInputs(zone: zone, riverStartEpochSec: windowStart, riverEndEpochSec: todayStart + Self.day,
                                      nowEpochSec: now, bedtimeEpochSec: bedtime, doses: doses, mealEpochsSec: meals,
                                      schedules: schedules, forecastDays: 7)
        doseDetail = DoseDetailInputs(
            compoundId: "magnesium_glycinate", startDayIso: journalStart.description, doseTaken: magnesium,
            outcomes: [.init(key: "hrv", polarity: .higherIsFavorable, values: hrv),
                       .init(key: "rhr", polarity: .lowerIsFavorable, values: rhr),
                       .init(key: "sleep", polarity: .higherIsFavorable, values: sleep)],
            behaviours: behaviours.map { .init(canonical: $0.0, answers: $0.1) } + [.init(canonical: "magnesium", answers: magnesium)],
            sleepCovariateKey: "sleep")

        var food: [GooseFoodEntry] = []
        let menu: [(String, String, Double, [Double])] = [  // name, food id, kcal/g, [protein, carbs, fat, fiber] g/g
            ("oat porridge", "en:oats", 1.3, [0.05, 0.2, 0.03, 0.04]), ("lentil salad", "en:lentils", 1.1, [0.09, 0.15, 0.02, 0.08]),
            ("salmon rice bowl", "en:salmon", 1.6, [0.12, 0.18, 0.06, 0.01]), ("cold brew", "en:coffee", 0.02, [0, 0, 0, 0]),
            ("apple", "en:apple", 0.5, [0.003, 0.13, 0.002, 0.024]), ("craft ipa", "en:beer", 0.45, [0.005, 0.04, 0, 0]),
        ]
        let offsets: [Int64] = [28_800, 45_000, 68_400, 36_000, 54_000, 72_000]
        for d in 0..<7 {
            for (m, item) in menu.enumerated() {
                let grams: Double = 150 + rng.next() * 200
                let per: [Double] = item.3
                let loggedAt: Int64 = todayStart + Int64(d - 6) * Self.day + offsets[m]
                let alcohol: Double = m == 5 ? grams * 0.05 : 0
                food.append(GooseFoodEntry(id: "f\(d)-\(m)", loggedAtEpochSec: loggedAt, name: item.0, grams: grams,
                                           kcal: grams * item.2, proteinG: grams * per[0], carbsG: grams * per[1], fatG: grams * per[2],
                                           fiberG: grams * per[3], alcoholG: alcohol))
            }
        }
        foodDay = FoodDayInputs(dayIso: todayDate.description, dayStartEpochSec: todayStart,
                                entries: food.filter { $0.loggedAtEpochSec >= todayStart && $0.loggedAtEpochSec < todayStart + Self.day },
                                restingKcalPerDay: 1_680,
                                activeEnergy: [.init(span: GooseSpan(startEpochSec: todayStart + 7 * 3_600, endEpochSec: todayStart + 8 * 3_600),
                                                     kcal: 420)])
        weekFood = food
        let trendDays = (0..<90).map { (k: Int) -> TrendsInputs.Day in
            let dayHrv: Double? = k % 13 == 5 ? nil : hrv[k]
            let recovery = 40 + Double(k % 50)
            let strain = Double(Int(rhr[k]) % 21)
            return TrendsInputs.Day(dayIso: journalStart.plusDays(Int64(k)).description, hrvMs: dayHrv, restingHrBpm: rhr[k],
                                    sleepMinutes: sleep[k], recoveryPct: recovery, dayStrain: strain)
        }
        trends = TrendsInputs(zone: zone, endDayIso: todayDate.description, days: trendDays, doses: doses, mealEpochsSec: meals)
    }

    /// The 7 days of food ending on the demo day, for hosts that score the AHEI week themselves.
    package let weekFood: [GooseFoodEntry]
}

/// SplitMix64 to a unit double, the bench scenario's generator.
struct SplitMix64Unit {
    var state: UInt64
    init(_ seed: UInt64) { state = seed }
    mutating func next() -> Double {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return Double((z ^ (z >> 31)) >> 11) * 0x1p-53
    }
}
