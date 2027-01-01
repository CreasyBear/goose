import Foundation
import GooseAppState
import GooseBiohack
import StrandCore
import WhoopStore

/// The `goose.*` snapshot ops (R6-02b): Android's door into `GooseAppState`, through the one `CoreCall` JNI entry point
/// (no new `@_cdecl`). Each op decodes its `GooseAppState` inputs from the arguments, builds the snapshot, and answers
/// JSON whose sample arrays are base64 little-endian `Float32` (`Float32Samples`). They write nothing and take no ambient
/// zone, so all five are in `CoreCall.pureReadOps`. Those that compare days (`goose.trends`, `goose.doseDetailCore` and
/// `goose.doseNights`) read the store for the rest and sick days. Kotlin calls them off main only (tools/perf/p07_main_thread.py).
///
/// HONEST-FLOOR (R6-02a, emulator p95 against the 2.0 ms gate) decides what each op answers:
/// - `goose.todayCore` (6.146 ms), `goose.substancesCore` (4.905 ms), `goose.doseDetailCore` (9.507 ms): over, so
///   `Core*` numerical records; Kotlin keeps its presentation assembly.
/// - `goose.foodDay` (1.426 ms) and `goose.trends` (0.984 ms): within, so the full snapshot.
enum CoreGoose {
    /// The op's JSON answer, or nil when `op` is not a snapshot op.
    static func run(_ op: String, _ argsJSON: String) -> String? {
        switch op {
        case "goose.todayCore":
            answer(argsJSON) { (args: TodayCoreArgs) -> CoreTodaySnapshot in
                let input = args.resolved(), today = try TodaySnapshot.answer(input)
                return CoreTodaySnapshot(today, onBoard: try GooseOnBoard.on(today.snapshot, input))
            }
        case "goose.substancesCore":
            answer(argsJSON) { (input: SubstancesInputs) in CoreSubstancesSnapshot(try SubstancesSnapshot.answer(input)) }
        case "goose.doseDetailCore":
            answer(argsJSON, doseDetail)
        case "goose.foodDay": answer(argsJSON) { (input: FoodDayArgs) in try FoodDaySnapshot.build(try input.resolved()) }
        case "goose.trends": answer(argsJSON, trends)
        case "goose.spacetimeMicro": answer(argsJSON) { (input: SpacetimeMicroArgs) in runSpacetimeMicro(input) }
        case "goose.phaseLock": answer(argsJSON) { (input: PhaseLockArgs) in try runPhaseLock(input) }
        default: runV3Op(op, argsJSON)
        }
    }

    /// The rest and sick days are the store's to say, whatever the caller sent (`CoreRead.daysLeftOut`). Without a store the
    /// days are sample data, and there is nobody to ask.
    private static func trends(_ input: TrendsInputs) throws -> TrendsAnswer {
        var input = input
        if let reader = ShadowSession.reader { input.askDaysLeftOutNow(reader: reader) }
        return TrendsAnswer(trends: try TrendsSnapshot.build(input), measures: try TrendsSnapshot.measures(input))
    }

    /// `TrendsSnapshot` with `measures` beside it, for a caller that sent the days of one. Android refuses a key it does not know in
    /// this answer, so a caller that sent none does not get the key.
    private struct TrendsAnswer: Encodable {
        let trends: TrendsSnapshot, measures: [TrendsSnapshot.Measure]
        private enum Keys: String, CodingKey { case measures }

        func encode(to encoder: Encoder) throws {
            try trends.encode(to: encoder)
            guard !measures.isEmpty else { return }
            var c = encoder.container(keyedBy: Keys.self)
            try c.encode(measures, forKey: .measures)
        }
    }

    /// The rest and sick days as in `trends`.
    private static func doseDetail(_ input: DoseDetailInputs) throws -> CoreDoseDetailSnapshot {
        var input = input
        if let reader = ShadowSession.reader { input.askDaysLeftOutNow(reader: reader) }
        var answer = CoreDoseDetailSnapshot(try DoseDetailSnapshot.build(input))
        if input.daysLeftOutUnread { answer.daysNotLoaded = true }
        return answer
    }

    // MARK: - Spacetime Bridge Ops (Wave-2B)

    struct RawRrArg: Decodable { let epochSec: Double; let rrMs: Double }
    struct RawHrArg: Decodable { let epochSec: Int64; let bpm: Double }

    struct TraceInputArg: Decodable {
        let title: String?
        let subtitle: String?
        let windowStartSec: Int64
        let windowDurationSec: Double?
        let rawRr: [RawRrArg]?
        let rawHr: [RawHrArg]?
        let epochs: [MicroSleepEpoch]?
        let clearance: MicroClearanceSeries?
        let isDemo: Bool?
    }

    struct SpacetimeMicroArgs: Decodable {
        let demo: Bool?
        let windowStartSec: Int64
        let windowDurationSec: Double?
        let title: String?
        let subtitle: String?
        let rawRr: [RawRrArg]?
        let rawHr: [RawHrArg]?
        let epochs: [MicroSleepEpoch]?
        let clearance: MicroClearanceSeries?
        let compare: TraceInputArg?
        let offsetSec: Double?
        let scheduleDurationSec: Double?
        let doses: [GooseDoseRecord]?
        let mealEpochsSec: [Int64]?
    }

    struct SpacetimeMicroWire: Encodable {
        let primary: MicroNightTrace
        let compare: MicroNightTrace?
        let contactPrint: MicroContactPrint?
        let phaseSchedule: [PhaseEngineBeatEvent]?
    }

    private static func buildTrace(_ t: TraceInputArg) -> MicroNightTrace {
        GooseSpacetimeMicroEngine.buildFromRaw(
            title: t.title ?? "Night",
            subtitle: t.subtitle ?? "",
            windowStartSec: t.windowStartSec,
            windowDurationSec: t.windowDurationSec ?? GooseSpacetimeMicroEngine.defaultWindowSec,
            rawRr: (t.rawRr ?? []).map { ($0.epochSec, $0.rrMs) },
            rawHr: (t.rawHr ?? []).map { ($0.epochSec, $0.bpm) },
            epochs: t.epochs ?? [],
            clearance: t.clearance,
            isDemo: t.isDemo ?? false
        )
    }

    private static func runSpacetimeMicro(_ input: SpacetimeMicroArgs) -> SpacetimeMicroWire {
        let primary: MicroNightTrace
        let compare: MicroNightTrace?
        let isSeededSampleStore = ShadowSession.storeAndPath.flatMap { GooseSamplePerson.sampleVariant(in: $0.0) } != nil
        if input.demo == true && !isSeededSampleStore && input.rawRr == nil {
            let pair = GooseSpacetimeMicroEngine.buildDemoPair(
                windowStartSec: input.windowStartSec,
                doses: input.doses ?? [],
                mealEpochsSec: input.mealEpochsSec ?? []
            )
            primary = pair.primary
            compare = pair.compare
        } else {
            primary = buildTrace(TraceInputArg(
                title: input.title,
                subtitle: input.subtitle,
                windowStartSec: input.windowStartSec,
                windowDurationSec: input.windowDurationSec,
                rawRr: input.rawRr,
                rawHr: input.rawHr,
                epochs: input.epochs,
                clearance: input.clearance,
                isDemo: false
            ))
            if isSeededSampleStore {
                compare = input.compare.flatMap { arg in
                    guard let rows = arg.rawRr, !rows.isEmpty else { return nil }
                    return buildTrace(TraceInputArg(
                        title: arg.title,
                        subtitle: arg.subtitle,
                        windowStartSec: arg.windowStartSec,
                        windowDurationSec: arg.windowDurationSec,
                        rawRr: rows,
                        rawHr: arg.rawHr,
                        epochs: arg.epochs,
                        clearance: arg.clearance,
                        isDemo: false
                    ))
                }
            } else {
                compare = input.compare.map(buildTrace)
            }
        }
        let contact = input.offsetSec.map {
            GooseSpacetimeMicroEngine.contactPrint(primary: primary, compare: compare, offsetSec: $0)
        }
        let schedule = input.offsetSec.map {
            GooseSpacetimeMicroEngine.phaseEngineSchedule(
                primary: primary,
                compare: compare,
                startOffsetSec: $0,
                durationSec: input.scheduleDurationSec ?? 8.0
            )
        }
        return SpacetimeMicroWire(primary: primary, compare: compare, contactPrint: contact, phaseSchedule: schedule)
    }

    struct PhaseLockNightArg: Decodable {
        let dayIso: String
        let triggerEpochs: [String: Int64]
        let restingHrBpm: Double?
        let hrvMs: Double?
        let sleepMinutes: Double?
        let nadirEpochSec: Int64?
        let hrEpochs: [Int64]
        let hrBpms: [Double]
    }

    struct PhaseLockArgs: Decodable {
        let trigger: PhaseLockTrigger?
        let nights: [PhaseLockNightArg]?
        let isSummaryAnchor: Bool?
        let trends: TrendsSnapshot?
        let trendsInputs: TrendsInputs?
        let days: Int?
        let today: TodaySnapshot?
        let todayInputs: TodayInputs?
        let doses: [GooseDoseRecord]?
        let mealEpochsSec: [Int64]?
        let zone: GooseZoneRecord?
    }

    struct PhaseLockWire: Encodable {
        let trigger: PhaseLockTrigger
        let historicalCurves: [[Float]]
        let latestCurve: [Float]
        let latestNadirRelMin: Int?
        let medianNadirRelMin: Int?
        let nadirDeltaMin: Int?
        let latestNadirBpm: Double?
        let validNightCount: Int
        let totalNightCount: Int
        let isSummaryAnchor: Bool
        let minBpm: Float
        let maxBpm: Float
    }

    private static func runPhaseLock(_ input: PhaseLockArgs) throws -> PhaseLockWire {
        let trigger = input.trigger ?? .sleepOnset
        let result: PhaseLockResult
        if let nightArgs = input.nights {
            let nights = nightArgs.map { night -> PhaseLockNight in
                var epochs: [PhaseLockTrigger: Int64] = [:]
                for (rawKey, ts) in night.triggerEpochs {
                    if let key = PhaseLockTrigger(rawValue: rawKey) {
                        epochs[key] = ts
                    }
                }
                return PhaseLockNight(
                    dayIso: night.dayIso,
                    triggerEpochs: epochs,
                    restingHrBpm: night.restingHrBpm,
                    hrvMs: night.hrvMs,
                    sleepMinutes: night.sleepMinutes,
                    nadirEpochSec: night.nadirEpochSec,
                    hrSamples: zip(night.hrEpochs, night.hrBpms).map { ($0, $1) }
                )
            }
            result = GoosePhaseLockEngine.align(
                nights: nights,
                trigger: trigger,
                isSummaryAnchor: input.isSummaryAnchor ?? false
            )
        } else {
            let trends = try input.trends ?? input.trendsInputs.map { try TrendsSnapshot.build($0) }
            let today = try input.today ?? input.todayInputs.map { try TodaySnapshot.build($0) }
            guard let trends, let today else {
                throw GooseSnapshotError.invalid("nights or (trends + today)")
            }
            result = GoosePhaseLockEngine.buildFromTrends(
                trends: trends,
                days: input.days ?? 21,
                today: today,
                doses: input.doses ?? [],
                mealEpochsSec: input.mealEpochsSec ?? [],
                zone: (input.zone ?? .utc).pkZone,
                trigger: trigger
            )
        }
        return PhaseLockWire(
            trigger: result.trigger,
            historicalCurves: result.historicalCurves,
            latestCurve: result.latestCurve,
            latestNadirRelMin: result.latestNadirRelMin,
            medianNadirRelMin: result.medianNadirRelMin,
            nadirDeltaMin: result.nadirDeltaMin,
            latestNadirBpm: result.latestNadirBpm,
            validNightCount: result.validNightCount,
            totalNightCount: result.totalNightCount,
            isSummaryAnchor: result.isSummaryAnchor,
            minBpm: result.minBpm,
            maxBpm: result.maxBpm
        )
    }

    static let encoder: JSONEncoder = {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.withoutEscapingSlashes, .sortedKeys]
        // A Float stat with no samples (a Welch mean over an empty arm) is NaN; org.json reads the string back as NaN.
        encoder.nonConformingFloatEncodingStrategy = .convertToString(positiveInfinity: "Infinity", negativeInfinity: "-Infinity",
                                                                      nan: "NaN")
        return encoder
    }()

    private static func answer<Input: Decodable, Output: Encodable>(_ argsJSON: String, _ build: (Input) throws -> Output) -> String {
        let input: Input
        do {
            input = try JSONDecoder().decode(Input.self, from: Data(argsJSON.utf8))
        } catch {
            return CoreRead.json(["error": "invalid arguments: \(error)"])
        }
        do {
            return String(decoding: try encoder.encode(try build(input)), as: UTF8.self)
        } catch {
            return CoreRead.json(["error": "\(error)"])
        }
    }

    /// `goose.todayCore` arguments: `TodayInputs`, plus the wearer's body.
    ///
    /// `TodayInputs.bodyContext` is deliberately outside the inputs' own JSON (`TodaySnapshot.swift`'s `CodingKeys`), so
    /// a decoded input always carried `.standard` — 75 kg, "unspecified" — and Today's ethanol channel was drawn for a
    /// body that was nobody's while `biohack.snapshot24h` already took `bodyWeightKg`/`bodySex`. The two keys are read
    /// here instead, in the shape `FoodDayArgs` uses for its own extra keys: the wire stays as it was, and a caller that
    /// sends neither key gets the answer it always got, because `PkBodyContext.resolved(weightKg: nil, sex: nil)` is
    /// exactly `.standard`. The body reaches only the ethanol model (Widmark volume, Holford clearance).
    struct TodayCoreArgs: Decodable {
        let input: TodayInputs
        /// The wearer's weight in kg. Absent, null or not above zero reads the standard 75 kg: `resolved` drops it
        /// before the throwing initialiser ever sees it, so a bad number is a default rather than a failed op.
        ///
        /// A non-finite weight cannot arrive here. `resolved`'s own `isFinite` branch is unreachable over this wire:
        /// Kotlin writes NaN and the infinities as the *strings* `"NaN"` / `"Infinity"`, and `decodeIfPresent(Double)`
        /// refuses a string, so such a value fails the whole op with `{"error": …}` instead - fail-closed, which is
        /// the "no numbers" rule, and the same shape `biohack.snapshot24h` has always had. The caller never sends one:
        /// `CoreBodyContext.resolve` filters `isFinite` on both of its weight sources.
        let bodyWeightKg: Double?
        /// The wearer's sex for the Widmark factor. Absent, null or blank reads "unspecified", never a guess.
        let bodySex: String?

        private enum Keys: String, CodingKey { case bodyWeightKg, bodySex }

        init(from decoder: Decoder) throws {
            input = try TodayInputs(from: decoder)
            let c = try decoder.container(keyedBy: Keys.self)
            bodyWeightKg = try c.decodeIfPresent(Double.self, forKey: .bodyWeightKg)
            bodySex = try c.decodeIfPresent(String.self, forKey: .bodySex)
        }

        func resolved() -> TodayInputs {
            var out = input
            out.bodyContext = PkBodyContext.resolved(weightKg: bodyWeightKg, sex: bodySex)
            return out
        }
    }

    /// `goose.foodDay` arguments: the day's inputs, plus the week of entries when the AHEI score should be computed here
    /// (it needs the store's food-log type, which `GooseAppState` does not see).
    struct FoodDayArgs: Decodable {
        struct WeekEntry: Decodable {
            let id: String
            let loggedAtEpochSec: Int64
            let name: String
            let brand: String?
            let grams: Double?
            let kcal: Double
            let proteinG: Double
            let carbsG: Double
            let fatG: Double
            let fiberG: Double?
            let alcoholG: Double?
            let foodId: String?
            let per100g: [String: Double]?
            let totals: [String: Double]?
            let sugarG: Double?
            let sodiumMg: Double?
            let saltG: Double?
            let epaG: Double?
            let dhaG: Double?
            let polyFatG: Double?
            let group: String?
            let nova: Int?
        }

        struct FactsWire: Decodable {
            let group: String?
            let nova: Int?
        }

        let input: FoodDayInputs
        let weekEntries: [WeekEntry]?
        let zone: GooseZoneRecord?
        let male: Bool?
        let sex: String?
        let facts: [String: FactsWire]?

        private enum Keys: String, CodingKey { case weekEntries, zone, male, sex, facts }

        init(from decoder: Decoder) throws {
            input = try FoodDayInputs(from: decoder)
            let c = try decoder.container(keyedBy: Keys.self)
            weekEntries = try c.decodeIfPresent([WeekEntry].self, forKey: .weekEntries)
            zone = try c.decodeIfPresent(GooseZoneRecord.self, forKey: .zone)
            male = try c.decodeIfPresent(Bool.self, forKey: .male)
            sex = try c.decodeIfPresent(String.self, forKey: .sex)
            facts = try c.decodeIfPresent([String: FactsWire].self, forKey: .facts)
        }

        func resolved() throws -> FoodDayInputs {
            guard input.aheiWeek == nil, let week = weekEntries else { return input }
            let pkZone = (zone ?? .utc).pkZone
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = TimeZone(secondsFromGMT: pkZone.offsetSec(atEpoch: input.dayStartEpochSec + 43_200)) ?? calendar.timeZone
            var resolvedFacts: [String: FoodScore.FoodFacts] = [:]
            if let facts {
                for (id, f) in facts { resolvedFacts[id] = FoodScore.FoodFacts(group: f.group, nova: f.nova) }
            }
            let entries = week.map { e -> FoodLogEntry in
                let at = Int(e.loggedAtEpochSec)
                var totals: [String: Double] = e.totals ?? [:]
                totals["energy_kcal"] = totals["energy_kcal"] ?? e.kcal
                totals["protein_g"] = totals["protein_g"] ?? e.proteinG
                totals["carbs_g"] = totals["carbs_g"] ?? e.carbsG
                totals["fat_g"] = totals["fat_g"] ?? e.fatG
                if let fiber = e.fiberG { totals["fiber_g"] = totals["fiber_g"] ?? fiber }
                if let alcohol = e.alcoholG { totals["alcohol_g"] = totals["alcohol_g"] ?? alcohol }
                if let sodium = e.sodiumMg { totals["sodium_mg"] = totals["sodium_mg"] ?? sodium }
                if let salt = e.saltG { totals["salt_g"] = totals["salt_g"] ?? salt }
                if let epa = e.epaG { totals["epa_g"] = totals["epa_g"] ?? epa }
                if let dha = e.dhaG { totals["dha_g"] = totals["dha_g"] ?? dha }
                if let poly = e.polyFatG { totals["poly_fat_g"] = totals["poly_fat_g"] ?? poly }
                var per100g = e.per100g
                if let sugar = e.sugarG {
                    var p = per100g ?? [:]
                    if p["sugar_g"] == nil { p["sugar_g"] = sugar }
                    per100g = p
                }
                if let foodId = e.foodId, (e.group != nil || e.nova != nil), resolvedFacts[foodId] == nil {
                    resolvedFacts[foodId] = FoodScore.FoodFacts(group: e.group, nova: e.nova)
                }
                return FoodLogEntry(id: e.id, loggedAt: at, day: PkLocalDate(epochSec: e.loggedAtEpochSec, zone: pkZone).description,
                                    foodId: e.foodId, name: e.name, brand: e.brand, grams: e.grams, per100g: per100g,
                                    totals: totals, origin: .search, createdAt: at, updatedAt: at)
            }
            let resolvedMale: Bool? = male ?? sex.flatMap { raw in
                switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
                case "male", "m": return true
                case "female", "f": return false
                default: return nil
                }
            }
            var out = input
            out.aheiWeek = FoodScore.week(entries: entries, lastDay: input.dayIso, facts: resolvedFacts,
                                          male: resolvedMale, calendar: calendar).map {
                GooseAheiScore(score: $0.score, parts: $0.parts.map {
                    GooseAheiScore.Part(component: $0.component.rawValue, points: $0.points, amountPerDay: $0.amountPerDay,
                                        isLimit: $0.component.isLimit)
                }, loggedDays: $0.loggedDays, processedShare: $0.processedShare)
            }
            return out
        }
    }
}
