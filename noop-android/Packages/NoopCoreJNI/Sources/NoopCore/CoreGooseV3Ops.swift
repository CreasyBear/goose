import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics

// Wave A1 lazy `CoreGoose` typed RPCs:
// - `goose.hardwareConsole` -> `HardwareConsoleSnapshot`
// - `goose.phaseLockNightCurves` -> `PhaseLockNightCurvesPage` (store-scoped fence tokens)
// - `goose.spacetime36h` -> `Spacetime36hSnapshot` (60s binned HR, NO raw 1 Hz R-R beats)
// - `goose.rrWindow` -> `RrWindowSnapshot` (lazy 1h raw R-R beat series)

extension CoreGoose {
    static func runV3Op(_ op: String, _ argsJSON: String) -> String? {
        switch op {
        case "goose.hardwareConsole":
            return encodeV3(argsJSON) { (input: HardwareConsoleArgs) in buildHardwareConsole(input) }
        case "goose.phaseLockNightCurves":
            return encodeV3(argsJSON) { (input: PhaseLockNightCurvesArgs) in try buildPhaseLockNightCurves(input) }
        case "goose.spacetime36h":
            return encodeV3(argsJSON) { (input: Spacetime36hArgs) in buildSpacetime36h(input) }
        case "goose.rrWindow":
            return encodeV3(argsJSON) { (input: RrWindowArgs) in buildRrWindow(input) }
        case CoreV4OpName.gooseDoseCommitPreview:
            return encodeV3(argsJSON) { (input: DoseCommitPreviewArgs) in try buildDoseCommitPreview(input) }
        case CoreV4OpName.gooseVitalBands:
            return encodeV3(argsJSON) { (input: VitalBandsArgs) in try buildVitalBands(input) }
        case "goose.foodTargets":
            return encodeV3(argsJSON) { (input: FoodTargetsArgs) in FoodTargets.forCalories(kcal: input.kcal) }
        case "goose.checkinSummary":
            return encodeV3(argsJSON) { (input: CheckinSummaryArgs) in
                CheckinSummary.compute(answeredCount: input.answeredCount, totalCount: input.totalCount)
            }
        case "goose.doseAmountCheck":
            return encodeV3(argsJSON) { (input: DoseAmountCheckArgs) in try checkDoseAmount(input) }
        case "goose.injectedRoutes":
            return encodeV3(argsJSON) { (_: NoArgs) in InjectedRoutesResponse() }
        case "goose.syringeDraws":
            return encodeV3(argsJSON) { (input: SyringeDrawsArgs) in try syringeDraws(input) }
        case "goose.doseUnitChange":
            return encodeV3(argsJSON) { (input: DoseUnitChangeArgs) in changeDoseUnit(input) }
        case "goose.newCompoundAssumes":
            return encodeV3(argsJSON) { (input: NewCompound) in NewCompoundAssumesResponse(assumes: input.assumes) }
        case "goose.doseNights":
            return encodeV3(argsJSON) { (input: DoseNightsArgs) in try buildDoseNights(input) }
        default:
            return nil
        }
    }

    private static func encodeV3<Input: Decodable, Output: Encodable>(
        _ argsJSON: String,
        _ build: (Input) throws -> Output
    ) -> String {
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

    // MARK: - goose.hardwareConsole

    struct HardwareConsoleArgs: Decodable {
        let batteryPct: Double?
        let batteryVoltageMv: Int?
        let batteryRemainingHours: Double?
        let drainSlopePctPerHour: Double?
        let drainSource: String?
        let batterySeries14d: [HardwareConsoleSnapshot.BatteryDrainPoint]?
        let bondState: String?
        let pendingRawBatches: Int?
        let coldBytes: Int64?
        let hotBytes: Int64?
        let alarmVerdict: String?
        let ecgReady: Bool?
        let imuReady: Bool?
        let storeLatched: Bool?
        let schemaVersion: Int?
        let availabilityStatus: String?
    }

    private static func buildHardwareConsole(_ args: HardwareConsoleArgs) -> HardwareConsoleSnapshot {
        let effectiveBond = args.bondState ?? "NO_DEVICE"
        let computedStatus: String
        if let explicit = args.availabilityStatus {
            computedStatus = explicit
        } else if args.storeLatched == true {
            computedStatus = "STORE_LATCHED"
        } else if effectiveBond == "NO_DEVICE" || effectiveBond == "UNPAIRED" || effectiveBond == "UNBONDED" || effectiveBond.isEmpty {
            computedStatus = "OFFLINE"
        } else {
            computedStatus = "READY"
        }
        return HardwareConsoleSnapshot(
            batteryPct: args.batteryPct,
            batteryVoltageMv: args.batteryVoltageMv,
            batteryRemainingHours: args.batteryRemainingHours,
            drainSlopePctPerHour: args.drainSlopePctPerHour,
            drainSource: args.drainSource ?? "NONE",
            batterySeries14d: args.batterySeries14d ?? [],
            bondState: effectiveBond,
            pendingRawBatches: args.pendingRawBatches ?? 0,
            coldBytes: args.coldBytes ?? 0,
            hotBytes: args.hotBytes ?? 0,
            alarmVerdict: args.alarmVerdict,
            ecgReady: args.ecgReady ?? false,
            imuReady: args.imuReady ?? false,
            storeLatched: args.storeLatched ?? false,
            schemaVersion: args.schemaVersion ?? GooseGoldenSnapshotV4.currentSchemaVersion,
            availabilityStatus: computedStatus
        )
    }

    // MARK: - goose.phaseLockNightCurves (Paged + Composite Fence Tokens)

    struct PhaseLockNightCurvesArgs: Decodable {
        let trigger: PhaseLockTrigger
        let nights: [PhaseLockNightArg]
        let cursor: Int?
        let limit: Int?
        let storeGeneration: UInt64
        let coreStoreRevision: UInt64
        let journalRevision: UInt64?
        let foodRevision: UInt64?
        let expectedCoreFence: CoreFenceToken?
        let expectedCompositeFence: CompositeFenceToken?
    }

    private static func buildPhaseLockNightCurves(_ args: PhaseLockNightCurvesArgs) throws -> PhaseLockNightCurvesPage {
        let isMixed = args.trigger == .lastCaffeine || args.trigger == .dinner
        let coreFence = CoreFenceToken(storeGeneration: args.storeGeneration, coreStoreRevision: args.coreStoreRevision)
        let compositeFence = CompositeFenceToken(
            storeGeneration: args.storeGeneration,
            coreStoreRevision: args.coreStoreRevision,
            journalRevision: args.journalRevision ?? 0,
            foodRevision: args.foodRevision ?? 0
        )

        let offset = max(0, args.cursor ?? 0)
        if offset > 0 {
            if isMixed {
                guard let expected = args.expectedCompositeFence else {
                    throw SnapshotTokenError.staleSnapshotToken(expected: compositeFence.opaqueKey, actual: "missing")
                }
                try expected.verify(matches: compositeFence)
            } else {
                guard let expected = args.expectedCoreFence else {
                    throw SnapshotTokenError.staleSnapshotToken(expected: coreFence.opaqueKey, actual: "missing")
                }
                try expected.verify(matches: coreFence)
            }
        }

        let limit = min(max(1, args.limit ?? PhaseLockNightCurvesPage.maxLimit), PhaseLockNightCurvesPage.maxLimit)
        let eligible = args.nights.compactMap { night -> PhaseLockNight? in
            var epochs: [PhaseLockTrigger: Int64] = [:]
            for (rawKey, ts) in night.triggerEpochs {
                if let key = PhaseLockTrigger(rawValue: rawKey) { epochs[key] = ts }
            }
            guard epochs[args.trigger] != nil else { return nil }
            return PhaseLockNight(
                dayIso: night.dayIso, triggerEpochs: epochs,
                restingHrBpm: night.restingHrBpm, hrvMs: night.hrvMs,
                sleepMinutes: night.sleepMinutes, nadirEpochSec: night.nadirEpochSec,
                hrSamples: zip(night.hrEpochs, night.hrBpms).map { ($0, $1) })
        }

        let slice = Array(eligible.dropFirst(offset).prefix(limit))
        let nextCursor = (offset + slice.count < eligible.count) ? String(offset + slice.count) : nil

        let nightCurves: [PhaseLockNightCurvesPage.NightCurve] = slice.compactMap { night in
            guard let anchor = night.triggerEpochs[args.trigger] else { return nil }
            let aligned = GoosePhaseLockEngine.align(nights: [night], trigger: args.trigger, isSummaryAnchor: false)
            guard aligned.latestCurve.count == PhaseLockNightCurvesPage.binCount else { return nil }
            return PhaseLockNightCurvesPage.NightCurve(
                dayIso: night.dayIso, anchorEpochSec: anchor, curveBpm: Float32Samples(aligned.latestCurve))
        }

        return PhaseLockNightCurvesPage(
            trigger: args.trigger,
            coreFence: isMixed ? nil : coreFence,
            compositeFence: isMixed ? compositeFence : nil,
            cursor: String(offset),
            nextCursor: nextCursor,
            limit: limit,
            nights: nightCurves
        )
    }

    // MARK: - goose.spacetime36h (Binned 60s HR, Zero Raw R-R Beats)

    struct Spacetime36hArgs: Decodable {
        let windowStartEpochSec: Int64
        let windowEndEpochSec: Int64
        let rawHr: [RawHrArg]?
        let sleepStages30s: [Spacetime36hSnapshot.SleepStageSpan]?
        let pkTrackIds: [String]?
        let events: [Spacetime36hSnapshot.EventMark]?
        let unmeasuredTailMinutes: Int?
    }

    private static func buildSpacetime36h(_ args: Spacetime36hArgs) -> Spacetime36hSnapshot {
        let stepSec = 60
        let span = max(0, args.windowEndEpochSec - args.windowStartEpochSec)
        let binCount = min(Spacetime36hSnapshot.maxHrBins, max(1, Int(span / Int64(stepSec)) + 1))
        var sums = [Double](repeating: 0, count: binCount)
        var counts = [Int](repeating: 0, count: binCount)
        for sample in args.rawHr ?? [] {
            guard sample.epochSec >= args.windowStartEpochSec, sample.epochSec <= args.windowEndEpochSec,
                  sample.bpm.isFinite, sample.bpm > 0 else { continue }
            let idx = Int((sample.epochSec - args.windowStartEpochSec) / Int64(stepSec))
            guard idx >= 0, idx < binCount else { continue }
            sums[idx] += sample.bpm
            counts[idx] += 1
        }
        let binned: [Float] = (0..<binCount).map { i in
            counts[i] > 0 ? Float(sums[i] / Double(counts[i])) : .nan
        }
        var gaps: [Spacetime36hSnapshot.GapSpan] = []
        var gapStart: Int?
        for i in 0..<binCount {
            if counts[i] == 0 {
                if gapStart == nil { gapStart = i }
            } else if let gs = gapStart {
                let s = args.windowStartEpochSec + Int64(gs * stepSec)
                let e = args.windowStartEpochSec + Int64(i * stepSec)
                if e - s > 2 { gaps.append(.init(startEpochSec: s, endEpochSec: e, durationSec: Double(e - s))) }
                gapStart = nil
            }
        }
        if let gs = gapStart {
            let s = args.windowStartEpochSec + Int64(gs * stepSec)
            let e = args.windowEndEpochSec
            if e - s > 2 { gaps.append(.init(startEpochSec: s, endEpochSec: e, durationSec: Double(e - s))) }
        }

        return Spacetime36hSnapshot(
            windowStartEpochSec: args.windowStartEpochSec,
            windowEndEpochSec: args.windowEndEpochSec,
            hrStepSec: stepSec,
            hrBinned60s: Float32Samples(binned),
            sleepStages30s: args.sleepStages30s ?? [],
            pkTrackIds: args.pkTrackIds ?? [],
            events: args.events ?? [],
            gaps: gaps,
            unmeasuredTailMinutes: args.unmeasuredTailMinutes ?? 0
        )
    }

    // MARK: - goose.rrWindow (Lazy 1h Raw R-R Oscilloscope)

    struct RrWindowArgs: Decodable {
        struct Beat: Decodable {
            let epochSec: Double
            let rrMs: Double
            let source: String?
        }
        let windowStartEpochSec: Int64
        let windowDurationSec: Double?
        let beats: [Beat]
    }

    private static func buildRrWindow(_ args: RrWindowArgs) -> RrWindowSnapshot {
        let sorted = args.beats.filter { $0.rrMs.isFinite && $0.rrMs > 0 }.sorted { $0.epochSec < $1.epochSec }
        var offsets: [Int32] = []
        var rrs: [Float] = []
        var sources: [String] = []
        var gaps: [Spacetime36hSnapshot.GapSpan] = []
        var prevEpoch: Double?
        for beat in sorted {
            let relMs = (beat.epochSec - Double(args.windowStartEpochSec)) * 1_000.0
            if let prev = prevEpoch, beat.epochSec - prev > 2.5 {
                gaps.append(.init(startEpochSec: Int64(prev), endEpochSec: Int64(beat.epochSec),
                                  durationSec: beat.epochSec - prev))
            }
            offsets.append(Int32(clamping: Int64(relMs.rounded())))
            rrs.append(Float(beat.rrMs))
            sources.append(beat.source ?? "PRIMARY_STRAP")
            prevEpoch = beat.epochSec
        }
        return RrWindowSnapshot(
            windowStartEpochSec: args.windowStartEpochSec,
            windowDurationSec: args.windowDurationSec ?? 3_600.0,
            beatOffsetsMs: offsets,
            rrIntervalsMs: Float32Samples(rrs),
            sourceProvenance: sources,
            gaps: gaps
        )
    }

    // MARK: - goose.doseCommitPreview (Pure — NO Store Lock)

    struct DoseCommitPreviewArgs: Decodable {
        struct LotArg: Decodable {
            let id: String
            let compoundId: String
            let presetId: String?
            let label: String
            let mode: String?
            let initialAmount: Double
            let remainingAmount: Double
            let lowThreshold: Double?
            let unitLabel: String
            let vialMg: Double?
            let diluentMl: Double?
            let reconstitutedAtEpochSec: Int64?
            let expiresAtEpochSec: Int64?
            let isActiveDraw: Bool?
            let updatedAtEpochSec: Int64?
            let closedAtEpochSec: Int64?
            let lastDayIso: String?

            func lot() throws -> InventoryLot {
                try InventoryLot(
                    id: id, compoundId: compoundId, presetId: presetId, label: label, mode: PkPresetMode.fromCodeOrDefault(mode),
                    initialAmount: initialAmount, remainingAmount: remainingAmount, lowThreshold: lowThreshold ?? 0.0, unitLabel: unitLabel,
                    vialMg: vialMg, diluentMl: diluentMl, reconstitutedAtEpochSec: reconstitutedAtEpochSec,
                    expiresAtEpochSec: expiresAtEpochSec, isActiveDraw: isActiveDraw ?? true, updatedAtEpochSec: updatedAtEpochSec ?? 0,
                    closedAtEpochSec: closedAtEpochSec, lastDayIso: lastDayIso)
            }
        }
        let draft: DoseDraftContract
        let lots: [LotArg]?
        /// The user's own compounds, so that their units are checked here as they are at the save. Without them nothing is said of a
        /// compound that is not in the core's list.
        let customCompounds: [PkCompoundSpec]?
        let nowMs: Int64
        let zone: GooseZoneRecord?
        let zoneId: String?
    }

    private static func buildDoseCommitPreview(_ args: DoseCommitPreviewArgs) throws -> DoseCommitPreviewResponse {
        let draft = try CoreBiohack.convertDraft(args.draft)
        let pkZone: PkZone
        if let zone = args.zone {
            pkZone = zone.pkZone
        } else if let tz = TimeZone(identifier: args.zoneId ?? args.draft.zoneId) {
            pkZone = .timeZone(tz)
        } else {
            pkZone = .utc
        }
        let lots = try (args.lots ?? []).map { try $0.lot() }
        switch PendingDoseCommit.make(draft, lots: lots, nowMs: args.nowMs, zone: pkZone, customCompounds: args.customCompounds ?? []) {
        case .success(let commit):
            return DoseCommitPreviewResponse(
                draftHash: commit.draftHash,
                sentence: commit.sentence(),
                spoken: commit.spoken(),
                draw: commit.draw.map(SyringeDrawContract.init),
                blockers: [],
                unitNotChecked: args.customCompounds != nil && !commit.isUnitChecked ? true : nil
            )
        case .failure(let err):
            let mapped = err.refusals.map(\.reason)
            let nowSec = args.nowMs >= 0 ? args.nowMs / 1_000 : ((args.nowMs - 999) / 1_000)
            let resolvedSec: Int64
            switch draft.when {
            case .now: resolvedSec = nowSec
            case .at(let ep): resolvedSec = ep
            }
            let hash = PendingDoseCommit.computeDraftHash(draft: draft, resolvedEpochSec: resolvedSec, zone: pkZone)
            let name = draft.compoundName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "dose" : draft.compoundName
            let sentence = "Cannot log \(name): \(mapped.map(\.rawValue).joined(separator: ", "))"
            return DoseCommitPreviewResponse(
                draftHash: hash,
                sentence: sentence,
                spoken: sentence,
                draw: nil,
                blockers: mapped,
                asksIfTaken: err.asksIfTaken ? true : nil
            )
        }
    }

    // MARK: - goose.doseAmountCheck (Pure)

    struct DoseAmountCheckArgs: Decodable {
        struct Amount: Decodable {
            let amount: Double
            let unit: DoseUnit
        }
        let compoundId: String
        let amount: Double
        let unit: DoseUnit
        /// The amounts the wearer has logged of this compound, the newest last. The core looks at the last five.
        let recent: [Amount]?
        let customCompounds: [PkCompoundSpec]?
        /// The vial the sheet names, for the two draws. Without it there are none.
        let lot: DoseCommitPreviewArgs.LotArg?
    }

    struct DoseAmountCheckResponse: Encodable {
        /// Ask before saving, and block nothing. The rest is what to say and to show side by side: "2.5 mg is `multiple` times your
        /// usual dose", the usual amount and the typed one, each with its draw from the same vial.
        let isLarge: Bool
        let usualAmount: Double?
        let usualUnit: DoseUnit?
        let multiple: Double?
        let typedAmount: Double?
        let typedUnit: DoseUnit?
        let usualDraw: SyringeDrawContract?
        let typedDraw: SyringeDrawContract?
    }

    private static func checkDoseAmount(_ args: DoseAmountCheckArgs) throws -> DoseAmountCheckResponse {
        let large = PendingDoseLargeAmount(
            DoseQuantity(args.amount, args.unit),
            usualOf: GoosePkSampling.resolveSpec(args.compoundId, customCompounds: args.customCompounds ?? []),
            recent: (args.recent ?? []).map { DoseQuantity($0.amount, $0.unit) }, from: try args.lot?.lot())
        return DoseAmountCheckResponse(
            isLarge: large != nil, usualAmount: large?.usual.amount, usualUnit: large?.usual.unit, multiple: large?.multiple,
            typedAmount: large?.typed.amount, typedUnit: large?.typed.unit, usualDraw: large?.usualDraw.map(SyringeDrawContract.init),
            typedDraw: large?.typedDraw.map(SyringeDrawContract.init))
    }

    // MARK: - goose.injectedRoutes (Pure)

    struct NoArgs: Decodable {}

    /// The routes that take an injection site and can draw from a vial. Neither phone keeps its own list.
    struct InjectedRoutesResponse: Encodable {
        let routes = Route.allCases.filter { InjectionSiteRotationAdvisor.requiresRotation(route: $0) }
    }

    // MARK: - goose.newCompoundAssumes (Pure)

    /// The arguments are the fields of `NewCompound`, as `biohack.addCompound` takes them. The name can be blank, because the line stands
    /// before one is typed.
    struct NewCompoundAssumesResponse: Encodable {
        /// What Goose takes for the figures that nobody gave, for the form to print. Absent when nothing is taken (`NewCompound.assumes`).
        let assumes: String?
    }

    // MARK: - goose.syringeDraws (Pure)

    struct SyringeDrawsArgs: Decodable {
        struct Item: Decodable {
            let amount: Double
            let unit: DoseUnit
            let lot: DoseCommitPreviewArgs.LotArg
        }
        let items: [Item]
    }

    struct SyringeDrawsResponse: Encodable {
        /// One for each item, in order. Each names its vial and its strength. Null where the vial has no strength, or the dose is in IU.
        let draws: [SyringeDrawContract?]
    }

    /// The same dose from two vials, one vial before and after its strength was changed, or two steps of a program from one vial.
    private static func syringeDraws(_ args: SyringeDrawsArgs) throws -> SyringeDrawsResponse {
        SyringeDrawsResponse(draws: try args.items.map { item in
            PendingSyringeDraw(DoseQuantity(item.amount, item.unit), from: try item.lot.lot()).map(SyringeDrawContract.init)
        })
    }

    // MARK: - goose.doseUnitChange (Pure)

    struct DoseUnitChangeArgs: Decodable {
        /// What is in the amount field, as typed.
        let amountText: String
        let unit: DoseUnit
        let toUnit: DoseUnit
    }

    struct DoseUnitChangeResponse: Encodable {
        /// What the field reads now: the same dose in the new unit, or blank when it has no value in it.
        let amountText: String
        let unit: DoseUnit
        let amount: Double?
    }

    private static func changeDoseUnit(_ args: DoseUnitChangeArgs) -> DoseUnitChangeResponse {
        var entry = DoseAmountEntry(text: args.amountText, unit: args.unit)
        entry.pickedUnit = args.toUnit
        return DoseUnitChangeResponse(amountText: entry.text, unit: entry.unit, amount: entry.quantity?.amount)
    }

    // MARK: - goose.doseNights (The store is read for the rest and sick days)

    struct DoseNightsArgs: Decodable {
        let compoundId: String
        /// When each dose of this compound was taken, amounts unknown included.
        let doseEpochsSec: [Int64]
        /// The nights of the window, each under the day it ended on.
        let days: [TrendsInputs.Day]
        let startDayIso: String
        let dayCount: Int
        let zone: GooseZoneRecord
    }

    struct DoseNightsResponse: Encodable {
        /// Aligned Nights: night 0 is the first sleep that ended after a dose.
        let aligned: AlignedNightsSnapshot
        /// Matched Nights: which nights of the window came after a dose, as indexes from `startDayIso`.
        let split: DoseNightSplit
        /// `true` when the rest and sick days could not be read, so that nothing is compared here. Left out otherwise.
        let daysNotLoaded: Bool?
    }

    private static func buildDoseNights(_ args: DoseNightsArgs) throws -> DoseNightsResponse {
        let zone = args.zone.pkZone
        // Only the compound and the time are read.
        let doses = args.doseEpochsSec.map {
            GooseDoseRecord(id: "", compoundId: args.compoundId, amount: 0, unit: .mg, takenAtEpochSec: $0, doseUnknown: true)
        }
        guard let start = PkLocalDate(iso: args.startDayIso) else { throw GooseSnapshotError.invalid("startDayIso") }
        // Every day that either of the two looks at. Without a store the days are sample data, and there is nobody to ask.
        let last = start.plusDays(Int64(max(args.dayCount, 1) - 1)).description
        let from = args.days.reduce(args.startDayIso) { min($0, $1.dayIso) }, to = args.days.reduce(last) { max($0, $1.dayIso) }
        var leftOut: Set<String>? = []
        if let reader = ShadowSession.reader { leftOut = try? CoreRead.daysLeftOutNow(from: from, to: to, reader: reader) }
        guard let split = DoseNightSplit.build(compoundId: args.compoundId, doses: doses, startDayIso: args.startDayIso, days: args.dayCount,
                                               zone: zone, leavingOut: leftOut) else { throw GooseSnapshotError.invalid("dayCount") }
        return DoseNightsResponse(
            aligned: AlignedNightsSnapshot.build(compoundId: args.compoundId, doses: doses, days: args.days, zone: zone, leavingOut: leftOut),
            split: split, daysNotLoaded: leftOut == nil ? true : nil)
    }

    // MARK: - goose.vitalBands (Pure — Min-N Guarded Vital Banding)

    struct VitalBandsArgs: Decodable {
        struct MetricInput: Decodable {
            let metricKey: String
            let value: Double?
            let unit: String
            let history: [Double?]
            let populationLow: Double
            let populationHigh: Double
        }
        let metrics: [MetricInput]
    }

    struct VitalBandsResponse: Encodable {
        let bands: [VitalBandContract]
    }

    private static func buildVitalBands(_ args: VitalBandsArgs) throws -> VitalBandsResponse {
        let requiredNights = Baselines.minNightsTrust
        let bands: [VitalBandContract] = args.metrics.map { m in
            let validHistory = m.history.compactMap { $0 }.filter { $0.isFinite }
            let measuredCount = validHistory.count
            let metricEnum: VitalBands.Metric?
            switch m.metricKey.lowercased() {
            case "hrv": metricEnum = .hrv
            case "rhr", "restinghr", "resting_hr": metricEnum = .restingHR
            case "resp", "respiration", "respiratory_rate": metricEnum = .respiration
            case "skintemp", "skin_temp", "temperature": metricEnum = .skinTemp
            case "spo2": metricEnum = .spo2
            default: metricEnum = nil
            }
            let popRange = min(m.populationLow, m.populationHigh)...max(m.populationLow, m.populationHigh)

            if measuredCount == 0 {
                return VitalBandContract(
                    metricKey: m.metricKey,
                    value: m.value,
                    unit: m.unit,
                    low: nil,
                    high: nil,
                    axisMin: nil,
                    axisMax: nil,
                    historyState: .none,
                    inUsualRange: nil
                )
            }
            if measuredCount < requiredNights {
                return VitalBandContract(
                    metricKey: m.metricKey,
                    value: m.value,
                    unit: m.unit,
                    low: nil,
                    high: nil,
                    axisMin: validHistory.min(),
                    axisMax: validHistory.max(),
                    historyState: .warmingUp(measuredNights: measuredCount, requiredNights: requiredNights),
                    inUsualRange: nil
                )
            }

            let low: Double?
            let high: Double?
            var calibratedInUsual: Bool? = nil
            if let metricEnum {
                if metricEnum == .hrv {
                    let lnHist = m.history.map { $0.flatMap(Baselines.hrvLn(ms:)) }
                    let st = Baselines.foldHistory(lnHist, cfg: Baselines.hrvLnCfg, rejectHardOutliers: false)
                    if st.trusted {
                        let sigma = 1.253 * st.spread
                        low = exp(st.baseline - VitalBands.sigmaK * sigma)
                        high = exp(st.baseline + VitalBands.sigmaK * sigma)
                        let res = VitalBands.band(metric: metricEnum, value: m.value, history: m.history, populationRange: popRange)
                        calibratedInUsual = res.band == .noData ? nil : (res.band == .inRange)
                    } else {
                        // P2: Never fall back to raw min/max as a "usual" band when the baseline is untrusted!
                        low = nil
                        high = nil
                        calibratedInUsual = nil
                    }
                } else if let cfg: MetricCfg = (metricEnum == .restingHR ? Baselines.restingHRCfg : (metricEnum == .respiration ? Baselines.respCfg : nil)) {
                    let st = Baselines.foldHistory(m.history, cfg: cfg, rejectHardOutliers: true)
                    if st.trusted {
                        let sigma = 1.253 * st.spread
                        low = st.baseline - VitalBands.sigmaK * sigma
                        high = st.baseline + VitalBands.sigmaK * sigma
                        let res = VitalBands.band(metric: metricEnum, value: m.value, history: m.history, populationRange: popRange)
                        calibratedInUsual = res.band == .noData ? nil : (res.band == .inRange)
                    } else {
                        low = nil
                        high = nil
                        calibratedInUsual = nil
                    }
                } else {
                    let res = VitalBands.band(metric: metricEnum, value: m.value, history: m.history, populationRange: popRange)
                    low = popRange.lowerBound
                    high = popRange.upperBound
                    calibratedInUsual = res.band == .noData ? nil : (res.band == .inRange)
                }
            } else {
                low = popRange.lowerBound
                high = popRange.upperBound
                calibratedInUsual = m.value.flatMap { $0.isFinite ? popRange.contains($0) : nil }
            }

            return VitalBandContract(
                metricKey: m.metricKey,
                value: m.value,
                unit: m.unit,
                low: low,
                high: high,
                axisMin: validHistory.min(),
                axisMax: validHistory.max(),
                historyState: .calibrated(measuredNights: measuredCount),
                inUsualRange: calibratedInUsual
            )
        }
        return VitalBandsResponse(bands: bands)
    }

    // MARK: - Canonical Truth Helpers: foodTargets & checkinSummary

    struct FoodTargetsArgs: Decodable {
        let kcal: Double?
    }

    struct CheckinSummaryArgs: Decodable {
        let answeredCount: Int
        let totalCount: Int
    }

    struct FoodTargets: Codable, Sendable, Equatable {
        let fiberTargetGrams: Double
        let fiberFloorGrams: Double
        let fiberPer1000Kcal: Double
        let citation: String

        static func forCalories(kcal: Double?) -> FoodTargets {
            let safeKcal = max(0.0, kcal ?? 0.0)
            let computed = (safeKcal / 1_000.0) * 14.0
            let floor = 25.0
            return FoodTargets(
                fiberTargetGrams: max(floor, computed),
                fiberFloorGrams: floor,
                fiberPer1000Kcal: 14.0,
                citation: "Dietary Guidelines for Americans 2020-2025 / IOM DRI (14 g per 1,000 kcal, 25 g floor)"
            )
        }
    }

    struct CheckinSummary: Codable, Sendable, Equatable {
        let answered: Int
        let total: Int

        static func compute(answeredCount: Int, totalCount: Int) -> CheckinSummary {
            let safeTotal = max(0, totalCount)
            let safeAnswered = min(max(0, answeredCount), safeTotal)
            return CheckinSummary(answered: safeAnswered, total: safeTotal)
        }
    }
}
