import Foundation
import GooseBiohack
import StrandCore
import WhoopStore

/// One food-log entry, with the nutrient totals the day needs.
public struct GooseFoodEntry: Codable, Sendable, Hashable {
    public var id: String
    public var loggedAtEpochSec: Int64
    public var name: String
    public var brand: String?
    public var grams: Double?
    public var kcal: Double
    public var proteinG: Double
    public var carbsG: Double
    public var fatG: Double
    public var fiberG: Double?
    public var alcoholG: Double?
    /// The numeric fields are required by the intake kernel and the existing wire format.
    /// Track absent keys separately so an unknown amount never becomes a measured zero.
    var missingMacros: [FoodNutrient]?
    public var source: GooseDataSourceKind?
    /// A dose typed on the form of this meal, for the save alone (`MealDoses.change`). No read gives one.
    public var typedDose: GooseDoseRecord?

    public init(stored entry: FoodLogEntry) {
        let amounts = NutrientAmounts(stored: entry.totals)
        self.init(id: entry.id, loggedAtEpochSec: Int64(entry.loggedAt), name: entry.name, brand: entry.brand,
                  grams: entry.grams, kcal: amounts[.energyKcal] ?? 0, proteinG: amounts[.proteinG] ?? 0,
                  carbsG: amounts[.carbsG] ?? 0, fatG: amounts[.fatG] ?? 0, fiberG: amounts[.fiberG],
                  alcoholG: amounts[.alcoholG], source: entry.updatedAt > entry.createdAt ? .userEdited : nil)
        let absent = FoodNutrient.macros.filter { amounts[$0] == nil }
        missingMacros = absent.isEmpty ? nil : absent
    }

    public init(id: String, loggedAtEpochSec: Int64, name: String, brand: String? = nil, grams: Double? = nil, kcal: Double,
                proteinG: Double, carbsG: Double, fatG: Double, fiberG: Double? = nil, alcoholG: Double? = nil,
                source: GooseDataSourceKind? = nil) {
        self.id = id
        self.loggedAtEpochSec = loggedAtEpochSec
        self.name = name
        self.brand = brand
        self.grams = grams
        self.kcal = kcal
        self.proteinG = proteinG
        self.carbsG = carbsG
        self.fatG = fatG
        self.fiberG = fiberG
        self.alcoholG = alcoholG
        self.source = source
    }
}

/// The AHEI food score (`StrandCore` `FoodScore.Result`), as the host scored it: the score needs the full food log type,
/// which lives in the store layer, so the host computes it and passes it in.
public struct GooseAheiScore: Codable, Sendable, Hashable {
    public struct Part: Codable, Sendable, Hashable {
        public var component: String
        public var points: Double
        public var amountPerDay: Double
        public var isLimit: Bool
        public init(component: String, points: Double, amountPerDay: Double, isLimit: Bool) {
            (self.component, self.points, self.amountPerDay, self.isLimit) = (component, points, amountPerDay, isLimit)
        }
    }

    public var score: Double
    public var parts: [Part]
    public var loggedDays: Int
    public var processedShare: Double?

    public init(score: Double, parts: [Part], loggedDays: Int, processedShare: Double? = nil) {
        (self.score, self.parts, self.loggedDays, self.processedShare) = (score, parts, loggedDays, processedShare)
    }
}

public struct FoodDayInputs: Codable, Sendable, Hashable {
    public var dayIso: String
    /// Start of the food day. Sampled channels span 86,400 s, while elapsed energy uses the logical day bounds.
    public var dayStartEpochSec: Int64
    public var entries: [GooseFoodEntry]
    /// Resting energy, kcal per day, spread evenly.
    public var restingKcalPerDay: Double?
    /// Active energy in spans (a workout, an hourly bucket), spread evenly over each span.
    public var activeEnergy: [ActiveEnergy]
    /// The 7-day AHEI score ending on the day, when there are enough logged days.
    public var aheiWeek: GooseAheiScore?
    /// The wearer's body for the ethanol channel drawn from logged alcohol (Widmark volume, Holford clearance); no other
    /// channel reads it. `.standard` (75 kg, "unspecified") unless the caller resolved a real one with
    /// `PkBodyContext.resolved`.
    ///
    /// Not part of the JSON form (absent from `CodingKeys`): the wire shape is unchanged and a decoded value carries
    /// `.standard`, as with `SubstancesInputs` and `TodayInputs`.
    public var bodyContext: PkBodyContext = .standard
    /// The store's place of each compound, as in `TodayInputs.compoundPlaces`.
    public var compoundPlaces: [String: Int]?
    /// The half-lives the user set, so that the caffeine of a meal falls as fast here as on every other page.
    public var compoundOverrides: [GooseCompoundOverrideRecord]?

    public struct ActiveEnergy: Codable, Sendable, Hashable {
        public var span: GooseSpan
        public var kcal: Double
        public init(span: GooseSpan, kcal: Double) { (self.span, self.kcal) = (span, kcal) }
    }

    public init(dayIso: String, dayStartEpochSec: Int64, entries: [GooseFoodEntry], restingKcalPerDay: Double? = nil,
                activeEnergy: [ActiveEnergy] = [], aheiWeek: GooseAheiScore? = nil, bodyContext: PkBodyContext = .standard,
                compoundPlaces: [String: Int]? = nil, compoundOverrides: [GooseCompoundOverrideRecord]? = nil) {
        self.compoundOverrides = compoundOverrides
        self.dayIso = dayIso
        self.dayStartEpochSec = dayStartEpochSec
        self.entries = entries
        self.restingKcalPerDay = restingKcalPerDay
        self.activeEnergy = activeEnergy
        self.aheiWeek = aheiWeek
        self.bodyContext = bodyContext
        self.compoundPlaces = compoundPlaces
    }

    /// Every stored property except `bodyContext`, under its own name.
    private enum CodingKeys: String, CodingKey {
        case dayIso, dayStartEpochSec, entries, restingKcalPerDay, activeEnergy, aheiWeek, compoundPlaces, compoundOverrides
    }
}

/// The food day as data: intake and burn energy-flux channels over 512 samples, the entries' macros, PK channels for
/// food-derived caffeine and ethanol, and the AHEI week score. Full snapshot over JNI (HONEST-FLOOR foodDay 1.426 ms).
public struct FoodDaySnapshot: Codable, Sendable, Hashable {
    public struct MacroRow: Codable, Sendable, Hashable {
        public var entryId: String
        public var loggedAtEpochSec: Int64
        public var kcal: Double
        public var proteinG: Double
        public var carbsG: Double
        public var fatG: Double
        public var source: GooseDataSourceKind
        public var fiberG: Double?
        public var alcoholG: Double?
        var missingMacros: [FoodNutrient]?

        public var nutrients: NutrientAmounts {
            var amounts = NutrientAmounts([.energyKcal: kcal, .proteinG: proteinG, .carbsG: carbsG, .fatG: fatG])
            for key in missingMacros ?? [] { amounts[key] = nil }
            amounts[.fiberG] = fiberG
            amounts[.alcoholG] = alcoholG
            return amounts
        }
    }

    public struct Totals: Codable, Sendable, Hashable {
        public var kcal: Double
        public var proteinG: Double
        public var carbsG: Double
        public var fatG: Double
        public var fiberG: Double
        public var alcoholG: Double
    }

    public struct DerivedChannel: Codable, Sendable, Hashable {
        public var compoundId: String
        public var slot: Int
        public var displayUnitLabel: String
        public var source: GooseDataSourceKind
        public var doseCount: Int
        public var canonicalSamples: Float32Samples
    }

    /// Absorption time constants of the intake kernel, s: carbohydrate fast, protein middle, fat slow.
    public static let intakeTauSec: (carbs: Double, protein: Double, fat: Double) = (2_700, 5_400, 10_800)

    public var dayIso: String
    public var dayStartEpochSec: Int64
    public var sampleCount: Int
    /// Energy released from logged food, kcal/h: each macro's kcal through a gamma(2) kernel `E·t/τ²·e^(−t/τ)`.
    public var intakeKcalPerHour: Float32Samples
    /// Energy burned, kcal/h: resting energy spread over the day plus each active span spread over its length.
    public var burnKcalPerHour: Float32Samples
    public var macroRows: [MacroRow]
    public var totals: Totals
    public var derived: [DerivedChannel]
    /// `Assumes 75 kg`, beside the level of alcohol from the day's drinks. Nil when the weight was given, or there is no such level.
    public var weightAssumed: String?
    public var aheiWeek: GooseAheiScore?

    public static func build(_ input: FoodDayInputs) throws -> FoodDaySnapshot {
        let start = input.dayStartEpochSec
        let epochs = GoosePkSampling.sampleEpochs(start: start)
        // By time, ties in input order.
        let entries = input.entries.enumerated().sorted { ($0.element.loggedAtEpochSec, $0.offset) < ($1.element.loggedAtEpochSec, $1.offset) }
            .map(\.element)

        var intake = [Double](repeating: 0, count: epochs.count)
        for e in entries {
            for (kcal, tau) in [(e.carbsG * 4, intakeTauSec.carbs), (e.proteinG * 4, intakeTauSec.protein), (e.fatG * 9, intakeTauSec.fat)]
            where kcal > 0 && kcal.isFinite {
                for (i, t) in epochs.enumerated() {
                    let dt = Double(t - e.loggedAtEpochSec)
                    if dt > 0 { intake[i] += kcal * dt / (tau * tau) * exp(-dt / tau) * 3_600 }
                }
            }
        }

        let resting = (finiteOrNil(input.restingKcalPerDay) ?? 0) / 24.0
        var burn = [Double](repeating: resting, count: epochs.count)
        for bucket in input.activeEnergy where bucket.span.endEpochSec > bucket.span.startEpochSec && bucket.kcal.isFinite {
            let rate = bucket.kcal / (Double(bucket.span.endEpochSec - bucket.span.startEpochSec) / 3_600)
            for (i, t) in epochs.enumerated() where t >= bucket.span.startEpochSec && t < bucket.span.endEpochSec { burn[i] += rate }
        }

        let derivedDoses = try entries.flatMap { e in
            try CoreFoodPkExtractor.extract(entryId: e.id, loggedAtEpochSec: e.loggedAtEpochSec, name: e.name, brand: e.brand,
                                            grams: e.grams, alcoholGrams: e.alcoholG)
        }
        let meals = entries.map(\.loggedAtEpochSec)
        var derived: [DerivedChannel] = []
        var byCompound: [String: [FoodDerivedDose]] = [:]
        for d in derivedDoses { byCompound[d.compoundId, default: []].append(d) }
        let slots = GooseCompoundPlaces.slots(input.compoundPlaces, drawing: derivedDoses.map {
            (compoundId: $0.compoundId, takenAtEpochSec: $0.takenAtEpochSec)
        }, customCompounds: [])
        let compounds = GooseCompoundResolver(compoundOverrides: input.compoundOverrides ?? [])
        for id in byCompound.keys.sorted(by: { Array($0.utf16).lexicographicallyPrecedes(Array($1.utf16)) }) {
            guard let spec = compounds.spec(id), let list = byCompound[id] else { continue }
            let inputs = try list.enumerated().map { k, d in
                try PkDoseInput(id: "food-\(id)-\(k)", compoundId: spec.id, quantity: d.quantity, takenAtEpochSec: d.takenAtEpochSec)
            }
            let levels = try GoosePkSampling.levels(spec, inputs, at: epochs, meals: meals,
                                                    bodyContext: input.bodyContext).central
            let source: GooseDataSourceKind = list.contains { $0.sourceKind == .foodLogEstimated } ? .modelEstimate : .importedHistory
            derived.append(DerivedChannel(compoundId: spec.id, slot: slots[spec.id] ?? 0,
                                          displayUnitLabel: GoosePkSampling.displayUnitLabel(spec), source: source,
                                          doseCount: list.count, canonicalSamples: levels.floats))
        }

        let rows = entries.map {
            MacroRow(entryId: $0.id, loggedAtEpochSec: $0.loggedAtEpochSec, kcal: finiteOrNil($0.kcal) ?? 0, proteinG: finiteOrNil($0.proteinG) ?? 0,
                     carbsG: finiteOrNil($0.carbsG) ?? 0, fatG: finiteOrNil($0.fatG) ?? 0, source: $0.source ?? .primaryStrap,
                     fiberG: finiteOrNil($0.fiberG), alcoholG: finiteOrNil($0.alcoholG), missingMacros: $0.missingMacros)
        }
        let logged = NutrientAmounts.sum(rows.map(\.nutrients))
        let totals = Totals(kcal: logged[.energyKcal] ?? 0, proteinG: logged[.proteinG] ?? 0,
                            carbsG: logged[.carbsG] ?? 0, fatG: logged[.fatG] ?? 0,
                            fiberG: logged[.fiberG] ?? 0, alcoholG: logged[.alcoholG] ?? 0)
        return FoodDaySnapshot(dayIso: input.dayIso, dayStartEpochSec: start, sampleCount: epochs.count,
                               intakeKcalPerHour: intake.floats, burnKcalPerHour: burn.floats, macroRows: rows, totals: totals,
                               derived: derived, weightAssumed: input.bodyContext.weightAssumed(for: byCompound.keys.compactMap(compounds.spec(_:))),
                               aheiWeek: input.aheiWeek)
    }

    /// Canonical through-now eaten step series and trapezoidally integrated burn series (`DC-P3FBW-001`, `DC-P3FBW-026`).
    /// Replaces screen/bundle-side `GooseFoodFlux` so `FoodDayProjection`, golden fixtures, and live bundles read one rule.
    /// Never projects measured burn past `nowEpochSec`; carries unlogged intake as `nil` while preserving measured `0.0`.
    public struct IntradayEvaluation: Equatable, Sendable {
        public let eatenRows: [MacroRow]
        public let energyKcal: Double?
        public let proteinG: Double?
        public let carbsG: Double?
        public let fatG: Double?
        public let fiberG: Double?
        public let alcoholG: Double?
        public let burnedThroughNowKcal: Double?
        public let traceEpochSec: [Int64]
        public let eatenKcal: [Double?]
        public let burnedKcal: [Double?]
        public let fedState: [Double?]
        public let estimatedGap: [Bool]
    }

    public func evaluateIntraday(nowEpochSec: Int64, fromEpochSec: Int64? = nil, throughEpochSec: Int64? = nil,
                                 elapsed: CoreEnergyDetail.Elapsed? = nil) -> IntradayEvaluation {
        let lowerBound = fromEpochSec ?? dayStartEpochSec
        let upperBound = min(throughEpochSec ?? (dayStartEpochSec + 86_400), nowEpochSec)
        let eligible = macroRows.filter { $0.loggedAtEpochSec >= lowerBound && $0.loggedAtEpochSec <= upperBound }
            .sorted { $0.loggedAtEpochSec < $1.loggedAtEpochSec }

        let logged = NutrientAmounts.sum(eligible.map(\.nutrients))
        // Earlier snapshots carried fibre and alcohol only as numeric day totals. Their zero
        // has no presence information, and a partial window cannot use the whole day's sum.
        let fullDay = !eligible.isEmpty && eligible.count == macroRows.count
        let fiber = logged[.fiberG] ?? (fullDay && totals.fiberG > 0 ? totals.fiberG : nil)
        let alcohol = logged[.alcoholG] ?? (fullDay && totals.alcoholG > 0 ? totals.alcoholG : nil)

        // Keep real meal and bucket boundaries even when the rate display is downsampled.
        // Standalone snapshots have only sampled rates. Integrate those over their actual
        // intervals, including the partial final interval, before selecting any display points.
        let rates = burnKcalPerHour.values
        let step = 86_400.0 / Double(max(rates.count - 1, 1))
        var cumulative = [0.0]
        if elapsed == nil, rates.count > 1, rates.contains(where: { $0 > 0 }),
           rates.allSatisfy({ $0.isFinite && $0 >= 0 }) {
            for i in 1..<rates.count {
                cumulative.append(cumulative[i - 1] + (Double(rates[i - 1]) + Double(rates[i])) * step / 7_200)
            }
        }
        func sampledBurn(at time: Int64) -> Double? {
            let seconds = Double(time - dayStartEpochSec)
            guard cumulative.count > 1, seconds >= 0, seconds <= 86_400 else { return nil }
            let i = min(Int(seconds / step), rates.count - 2)
            let remaining = seconds - Double(i) * step
            let initial = Double(rates[i])
            let final = initial + (Double(rates[i + 1]) - initial) * remaining / step
            return cumulative[i] + (initial + final) * remaining / 7_200
        }

        let points = elapsed?.points ?? []
        var times = Set(eligible.map(\.loggedAtEpochSec))
        var flux: [Int64: Double] = [:]
        if upperBound >= lowerBound {
            times.insert(lowerBound)
            times.insert(upperBound)
            for point in points where (lowerBound...upperBound).contains(Int64(point.epochSec)) {
                times.insert(Int64(point.epochSec))
            }
            for i in intakeKcalPerHour.values.indices {
                let time = dayStartEpochSec + Int64((Double(i) * step).rounded())
                if time > upperBound { break }
                if time >= lowerBound && (i % 16 == 0 || time == upperBound) {
                    times.insert(time)
                    if !eligible.isEmpty { flux[time] = Double(intakeKcalPerHour.values[i]) }
                }
            }
        }
        let traceTimes = times.sorted()
        var traceEaten: [Double?] = [], traceBurned: [Double?] = [], gaps: [Bool] = []
        var mealIndex = 0
        var eaten = 0.0
        for time in traceTimes {
            while mealIndex < eligible.count && eligible[mealIndex].loggedAtEpochSec <= time {
                eaten += eligible[mealIndex].kcal
                mealIndex += 1
            }
            traceEaten.append(logged[.energyKcal] == nil ? nil : eaten)
            let point = elapsed?.point(at: Int(time))
            traceBurned.append(point?.kcal ?? sampledBurn(at: time))
            gaps.append(point?.estimatedGap ?? false)
        }
        let burn: Double?
        if let elapsed {
            burn = Int64(elapsed.cutoffSec) == upperBound ? elapsed.totalKcal : elapsed.point(at: Int(upperBound))?.kcal
        } else {
            burn = sampledBurn(at: upperBound)
        }
        return IntradayEvaluation(
            eatenRows: eligible,
            energyKcal: logged[.energyKcal],
            proteinG: logged[.proteinG],
            carbsG: logged[.carbsG],
            fatG: logged[.fatG],
            fiberG: fiber,
            alcoholG: alcohol,
            burnedThroughNowKcal: burn,
            traceEpochSec: traceTimes,
            eatenKcal: traceEaten,
            burnedKcal: traceBurned,
            fedState: traceTimes.map { flux[$0] },
            estimatedGap: gaps
        )
    }
}
