import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

/// Turns what the phone's stores hold into the snapshot inputs. Pure: the store reads happen in `GooseStoreCoordinator`.
/// Honest by construction: a metric the store does not have stays nil (the screens say "No data"), never a stand-in.
enum GooseLiveInputs {
    static let day: Int64 = 86_400
    static let journalDays = 90

    static func reader(_ store: WhoopStore) throws -> StoreReader {
        let registry = store.deviceRegistry
        let devices = try registry.all()
        let registered = devices.filter { $0.brand.caseInsensitiveCompare("WHOOP") == .orderedSame }.map(\.id)
        let active = try registry.activeDeviceId().flatMap { registered.contains($0) ? $0 : nil }
        return StoreReader(store: store, activeDeviceId: active ?? GooseStrapLink.canonicalDeviceId,
                           registeredWhoopIds: registered)
    }

    static func normalizeOxygen(_ value: Double?) -> Double? {
        guard let value, value.isFinite, value > 0, value <= 100 else { return nil }
        return value <= 1 ? value * 100 : value
    }

    /// Recovery and Strain as the core shows them (`CoreRead.scores`), on the days of the merge below, which holds the
    /// measurements only: the phone makes no choice between two scores.
    static func fillScores(_ scores: [String: CoreRead.DayScores], into days: inout [String: GooseDayMetrics]) {
        for (iso, score) in scores where score.charge != nil || score.effort != nil {
            var day = days[iso] ?? .init()
            day.recoveryPct = score.charge?.value
            day.dayStrain = score.effort?.value
            days[iso] = day
        }
    }

    /// The HRV of `days` is an RMSSD or missing (`SourceMergePolicy`). `sdnn` is, under its own name, the SDNN of each day that
    /// has no RMSSD.
    static func resolve(_ sources: [(id: String, rows: [DailyMetric])],
                        reader: StoreReader) -> (days: [String: GooseDayMetrics], sdnn: [String: Double]) {
        var samples: [MetricSample] = []
        // Daily rows lack intra-day sample times. Resolve equal-tier devices in the prescribed source order.
        // Keep the provenance timestamp unset (0) after resolution instead of inventing a measurement instant.
        for (priority, source) in sources.enumerated() {
            let kind: GooseMetricSourceKind
            if reader.computedReadIds.contains(source.id) { kind = .primaryStrap }
            else if reader.importedReadIds.contains(source.id) {
                kind = .whoopArchive
            } else if source.id == "apple-health" { kind = .appleHealth }
            else if source.id == "health-connect" { kind = .healthConnect }
            else { kind = .csvImport }
            for row in source.rows {
                func add(_ metric: GooseMetricKind, _ value: Double?, _ method: HrvMethod? = nil) {
                    guard let value else { return }
                    samples.append(.init(dayIso: row.day, metric: metric, value: value,
                                         provenance: .init(source: kind, deviceId: source.id, unit: metric.unit,
                                                           method: method, measuredAtEpochSec: -Int64(priority))))
                }
                add(.sleep, row.totalSleepMin)
                add(.restingHr, row.restingHr.map(Double.init))
                add(.spo2, normalizeOxygen(row.spo2Pct))
                add(.respRate, row.respRateBpm)
                add(.skinTempDev, row.skinTempDevC.flatMap { SkinTempDisplay.kind(of: $0) == .deviation ? $0 : nil })
                // The core's rows say which HRV a figure is, from every source (`AppleHealthDay`).
                if kind != .csvImport || source.id == "oura" { add(.hrv, row.avgHrv, .rmssd) }
                add(.hrv, row.avgSdnn, .sdnn)
            }
        }
        var days: [String: GooseDayMetrics] = [:]
        let merge = SourceMergePolicy.merge(samples)
        for sample in merge.merged where sample.isHeadline {
            var day = days[sample.dayIso] ?? .init(source: sample.provenance.source.displayKind)
            var provenance = sample.provenance
            provenance.measuredAtEpochSec = 0
            day.setProvenance(provenance, of: sample.metric)
            switch sample.metric {
            case .recovery, .strain: break   // the core's answer (`fillScores`)
            case .sleep: day.sleepMinutes = sample.value
            case .restingHr: day.restingHrBpm = sample.value
            case .hrv: day.hrvMs = sample.value
            case .spo2: day.spo2Pct = sample.value
            case .respRate: day.respRateBpm = sample.value
            case .skinTempDev: day.skinTempDevC = sample.value
            }
            days[sample.dayIso] = day
        }
        let alone = merge.isolated.filter { days[$0.dayIso]?.hrvMs == nil }
        return (days, Dictionary(alone.map { ($0.dayIso, $0.value) }, uniquingKeysWith: { first, _ in first }))
    }

    static func validNight(_ day: GooseDayMetrics) -> Bool {
        (day.hrvRmssdMs ?? 0) > 0 && (day.restingHrBpm ?? 0) > 0 && (day.sleepMinutes ?? 0) > 0
    }

    static func calibrate(_ days: inout [String: GooseDayMetrics], through end: PkLocalDate) -> GooseCalibrationStatus {
        var count = 0
        var last: Int64?
        func status(at day: Int64) -> GooseCalibrationStatus {
            .init(validNights: count, nightsSinceUpdate: Int(day - (last ?? day)))
        }
        for key in days.keys.sorted() {
            guard let date = PkLocalDate(iso: key), date <= end, var day = days[key] else { continue }
            day.recoveryPct = status(at: date.epochDay).displayedRecoveryPct(day.recoveryPct)
            if validNight(day) {
                count += 1
                last = date.epochDay
            }
            days[key] = day
        }
        return status(at: end.epochDay)
    }

    /// The phone's zone as data, with every offset change across the journal so day windows stay local through DST.
    static func zone(_ tz: TimeZone, from start: Date, to end: Date) -> GooseZoneRecord {
        var transitions: [GooseZoneRecord.Transition] = []
        var cursor = start
        while let next = tz.nextDaylightSavingTimeTransition(after: cursor), next < end {
            transitions.append(.init(epochSec: Int64(next.timeIntervalSince1970), offsetSec: tz.secondsFromGMT(for: next)))
            cursor = next
        }
        return GooseZoneRecord(offsetSec: tz.secondsFromGMT(for: start), transitions: transitions.isEmpty ? nil : transitions)
    }

    /// Every v6 field a logged dose carries. Dropping `injectionSite`, `programId` or `lotId` here would leave site
    /// rotation, program attribution and vial supply working on fixtures and silently dead on live data.
    static func dose(_ e: DoseEvent) -> GooseDoseRecord {
        GooseDoseRecord(id: e.id, compoundId: e.compoundId, amount: e.doseAmount, unit: e.doseUnit, takenAtEpochSec: e.takenAtEpochSec,
                        route: e.recordedRoute, formulation: e.formulation, fedState: e.fedState, doseUnknown: e.doseUnknown,
                        overrideHalfLifeHours: e.overrideHalfLifeHours, scheduleId: e.scheduleId, externalRefId: e.externalRefId,
                        injectionSite: e.injectionSite, programId: e.programId, lotId: e.lotId, presetId: e.presetId,
                        stackCaptureId: e.stackCaptureId, scheduleStepIndex: e.scheduleStepIndex, trialId: e.trialId,
                        utcOffsetSeconds: e.utcOffsetSeconds, heldMg: e.heldMg, unreadable: e.unreadable == nil ? nil : true,
                        routeUnrecorded: e.recordedRoute == nil ? true : nil,
                        journalQuantity: e.journalQuantity)
    }

    /// A record back as the event Core's adherence and rollup engines read, with the slot and step it was taken at and, for a
    /// dose in mL, the mass it held.
    static func event(_ d: GooseDoseRecord, compounds: GooseCompoundResolver) -> DoseEvent? {
        let spec = compounds.spec(d.compoundId)
        let quantity = DoseQuantity(d.amount, d.unit)
        let unknown = (d.doseUnknown ?? false) || d.journalQuantity != nil
        let origin: DoseRouteOrigin = if let r = d.route {
            .recorded(r)
        } else if d.routeUnrecorded == true {
            .omitted
        } else {
            .recorded(spec?.defaultRoute ?? .oral)
        }
        return try? DoseEvent(
            d.id.isEmpty ? "\(d.compoundId)@\(d.takenAtEpochSec)" : d.id,
            spec?.id ?? d.compoundId, spec?.name ?? d.compoundId,
            unknown ? 0 : (quantity.family == .mass ? quantity.toCanonical() : d.heldMg ?? 0), d.takenAtEpochSec,
            d.overrideHalfLifeHours ?? spec?.halfLifeHours ?? 0,
            doseAmount: unknown ? 0 : d.amount, doseUnit: d.unit, route: origin.recordedRoute ?? .oral,
            formulation: d.formulation ?? spec?.defaultFormulation ?? .immediateRelease, fedState: d.fedState ?? .auto,
            scheduleId: d.scheduleId, doseUnknown: unknown,
            overrideHalfLifeHours: d.overrideHalfLifeHours, externalRefId: d.externalRefId,
            journalQuantity: unknown ? d.journalQuantity : nil,
            utcOffsetSeconds: d.utcOffsetSeconds, injectionSite: d.injectionSite, programId: d.programId,
            lotId: d.lotId, scheduleStepIndex: d.scheduleStepIndex, routeOrigin: origin)
    }

    /// A food-log entry's totals (canonical `FoodNutrient` keys). An entry the wearer edited is labelled as such.
    static func food(_ e: FoodLogEntry) -> GooseFoodEntry {
        GooseFoodEntry(stored: e)
    }

    /// Stored `DailyMetric.strain` is NOOP's 0–100 Effort (`StrainScorer.maxStrain`); Today, Trends and the twin show
    /// WHOOP's 0–21 Day Strain, as Android's `GooseLogic.effortToWhoopStrain` does: × 21/100, clamped to 0…21, nil stays
    /// nil. Converted once, here. The twin's gear ledger (`GooseArchiveDay`) keeps the stored effort, as Android's
    /// `todayTwinGearRecord` does, and the demo scenario is already on 0–21.
    static func whoopStrain(fromEffort effort: Double?) -> Double? {
        effort.map { Swift.min(Swift.max($0 * (21.0 / 100.0), 0), 21) }
    }

    /// How many nights back a missing sleep need may be carried from. Older than this, Today shows no need at all.
    static let sleepNeedCarryNights = 3
    /// The `GooseDayMetrics.provenance` key that marks a carried sleep need: present only when the need came from an
    /// earlier night, `measuredAtEpochSec` = that night's civil day (`epochDay × 86 400`), so Today can say `need from
    /// Tue`. Sleep need has no `GooseMetricKind`; this key is the one provenance entry that is not a kind's raw value.
    static let carriedSleepNeedKey = "SLEEP_NEED_CARRIED"

    /// Tonight's sleep need in minutes and the night it was stored for: `day`'s own, else the newest of the
    /// `sleepNeedCarryNights` nights before it. Nil when none of those nights holds a need above 0: never an older
    /// need, never the cold-start population need.
    static func storedSleepNeed(_ traits: RestTraitLookup, day: String) -> (minutes: Double, night: String)? {
        guard let today = PkLocalDate(iso: day) else { return nil }
        let earliest = today.plusDays(-Int64(sleepNeedCarryNights)).description
        // A stored 0 (or a non-finite value) is no need: it is dropped before the night is chosen, so the day's own 0
        // never hides a real need carried from a night before it.
        let needs = traits.needMinByDay.filter { $0.value.isFinite && $0.value > 0 }
        let night = needs[day] != nil ? day : needs.keys.filter { $0 < day && $0 >= earliest }.max()
        guard let night, let need = needs[night] else { return nil }
        return (need, night)
    }

    static func storedSleepNeedMinutes(_ traits: RestTraitLookup, day: String) -> Double? {
        storedSleepNeed(traits, day: day)?.minutes
    }

    static func parseMale(sex: String?) -> Bool? {
        switch sex?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "male", "m": return true
        case "female", "f": return false
        default: return nil
        }
    }

    /// The meals the fed state may see, as one rule on both phones (PK parity spec §1.2): the wearer's food entries
    /// plus the last-meal times their metabolic logs record, both bounded by the window the doses come from.
    ///
    /// A fed-state effect is a statement about one dose and a meal beside it: a dose with no explicit `FED`/`FASTED`
    /// tag is fed when a meal falls in `[takenAt − 2 h, takenAt + 30 min]` (`PkSolver.isDoseFed`). So the list is every
    /// meal that could sit beside a dose in the read window — `[lookbackStart − 7200 s, windowEnd + 1800 s]` — and no
    /// older one: before this the iPhone saw no logged last-meal time at all, and the Swift core's own ops saw every
    /// one ever logged. An explicit tag still wins, here as everywhere.
    static func loggedMealEpochs(_ logs: [MetabolicDayLog], lookbackStart: Int64, windowEnd: Int64) -> [Int64] {
        let lo = lookbackStart - PkSolver.fedLookbackBeforeDoseSec
        let hi = windowEnd + PkSolver.fedLookaheadAfterDoseSec
        return logs.compactMap(\.lastMealEpochSec).filter { $0 >= lo && $0 <= hi }
    }

    /// The wearer's body for the one PK truth (PK parity spec §1.1), resolved once per bundle and handed to every
    /// input set that models a dose. Only the saturable ethanol model reads it (Widmark `Vd = W · r`, Holford `Vmax`),
    /// so no other number on any screen can move.
    ///
    /// Android's rule (`PkSnapshotLoader.readBodyContext`), with the two fallbacks independent: the latest measured
    /// weigh-in, else the newest day of the canonical weight series, else the profile weight, else the standard 75 kg;
    /// and the stored profile sex verbatim, else `unspecified` — never a guess, since "male" from an unset profile
    /// moves an ethanol peak by about 10 %. A weight that is not finite and above 0 is skipped here rather than passed
    /// on, so `PkBodyContext(weightKg:sex:)`'s throwing path is never reached. The iPhone has no manual-weight-override
    /// flag (Android's `profile.manualWeightOverride`), so a measured weigh-in always wins.
    static func bodyContext(weighInKg: Double?, dayWeightKg: Double?, profileWeightKg: Double?,
                            sex: String?) -> PkBodyContext {
        PkBodyContext.resolved(weightKg: weightKg(weighInKg: weighInKg, dayWeightKg: dayWeightKg, profileWeightKg: profileWeightKg), sex: sex)
    }

    /// The wearer's weight, in the order `bodyContext` gives. Nil when nobody measured or entered one.
    static func weightKg(weighInKg: Double?, dayWeightKg: Double?, profileWeightKg: Double?) -> Double? {
        [weighInKg, dayWeightKg, profileWeightKg].compactMap { $0 }.first { $0.isFinite && $0 > 0 }
    }

    struct Reads: Sendable {
        var now: Date
        var timeZone: TimeZone
        var doses: [GooseDoseRecord]
        var schedules: [GooseScheduleRecord]
        var food: [GooseFoodEntry]
        var rawFood: [FoodLogEntry] = []
        var foodFacts: [String: FoodScore.FoodFacts] = [:]
        var male: Bool? = nil
        /// The wearer's body as the stores hold it, for `bodyContext`: the newest `bodyWeightEntry` weigh-in on NOOP's
        /// own weight lane, the newest day of the canonical weight series (`WeightSeries`), the profile weight, and the
        /// profile sex verbatim (`male` above is the same answer parsed to a Bool for the diet targets).
        var weighInKg: Double? = nil
        var dayWeightKg: Double? = nil
        var profileWeightKg: Double? = nil
        var profileSex: String? = nil
        var metrics: [DailyMetric]
        var mainNight: GooseSpan? = nil
        var nadirEpochSec: Int64? = nil
        var resolved: [String: GooseDayMetrics]? = nil
        /// The SDNN of the days that have no HRV (`resolve`).
        var sdnnByDay: [String: Double] = [:]
        var dayCount: Int = GooseLiveInputs.journalDays
        /// The rest and sick days of those days (`CoreRead.daysLeftOut`), on no side of a comparison. Nil when they could
        /// not be read, so nothing is compared.
        var daysLeftOut: Set<String>? = []
        var journal: [JournalEntry] = []
        var dismissedSlotKeys: Set<String> = []
        /// The wearer's own compounds (`pk_custom_compounds`), which the catalog does not know.
        var customCompounds: [PkCompoundSpec] = []
        /// Their half-life overrides (`pk_compound_overrides`).
        var compoundOverrides: [GooseCompoundOverrideRecord] = []
        /// The core's bedtime of the day (`GooseBedtime.known`), planned or usual, and where it is from. Nil when it is assumed.
        var plannedBedtimeEpochSec: Int64? = nil
        var bedtimeFrom: String? = nil
        /// The last-meal times the wearer's metabolic logs record, already bounded by the dose window
        /// (`loggedMealEpochs`). They join the food entries in the one meal list the fed state reads.
        var loggedMealEpochsSec: [Int64] = []
        /// What the live program rollups and Bloodwork × Exposure read (`ResponseReads`).
        var responses = ResponseReads()
        /// Lab-interval deltas with their prior-interval exposure (`BiomarkerBridge.computeIntervalDeltas`).
        var biomarkerDeltas: [BiomarkerIntervalSummary] = []
        /// The sleep need each night's Rest was scored with: the daily pass's stored `sleep_need_min` series, in
        /// minutes (`RestTraitLookup.read`). Empty until the store read fills it; then Today's Sleep tile draws its bar.
        var restTraits: RestTraitLookup = .empty
        var stackRecipes: [StackRecipeRecord] = []
        var lots: [InventoryLot] = []
        var presets: [PkPreset] = []
        var dueState: DoseDueState? = nil
        /// Each day's scores as the core shows them (`CoreRead.scores`), by ISO day.
        var scores: [String: CoreRead.DayScores] = [:]
        /// Which days are not over (`CoreRead.openDays`): a trend marks them.
        var openDays: CoreRead.OpenDays? = nil
    }

    /// Per-night deep and REM minutes, from the first source (in resolve order) that staged the night.
    struct NightStages: Sendable, Equatable {
        var deepMin: Double?
        var remMin: Double?
    }

    /// The stores' raw program, schedule, dose, weight and lab rows, read once per bundle so live mode rolls programs
    /// up through the same Swift Core engines the golden fixtures pin (`ProgramResponseRollup`, `BiomarkerBridge`).
    struct ResponseReads: Sendable {
        var programs: [ProgramRecord] = []
        var schedules: [DoseSchedule] = []
        /// Every dose from the earliest program baseline or lab interval onwards, `programId`s intact.
        var doses: [DoseEvent] = []
        /// The canonical daily weight (`WeightSeries`: `BodyWeightStore` weigh-ins over Apple Health).
        var bodyWeights: [BodyWeightDaySample] = []
        var panels: [BiomarkerPanel] = []
        var labMarkers: [LabMarkerBridgeInput] = []
        var trials: [TrialRecord] = []
        var evidence: [EvidenceEntry] = []
        var stages: [String: NightStages] = [:]
    }

    /// The five input sets from one round of store reads.
    static func make(_ r: Reads) -> GooseScreenInputs {
        let nowSec = Int64(r.now.timeIntervalSince1970)
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = r.timeZone
        let dayCount = r.dayCount
        let journalStartDate = calendar.date(byAdding: .day, value: -(dayCount - 1), to: calendar.startOfDay(for: r.now)) ?? r.now
        let zone = zone(r.timeZone, from: journalStartDate.addingTimeInterval(-Double(day * 2)), to: r.now.addingTimeInterval(Double(day * 8)))
        let pkZone = zone.pkZone
        let todayDate = DoseDueSlots.logicalDay(nowSec: nowSec, zone: pkZone)
        let journalStart = todayDate.plusDays(-Int64(dayCount - 1))
        let isoDays = (0..<dayCount).map { journalStart.plusDays(Int64($0)).description }
        var byDay: [String: DailyMetric] = [:]
        for m in r.metrics { byDay[m.day] = m }
        // One meal list for the fed state: the food entries and the logged last-meal times of the same window,
        // de-duplicated and sorted (spec §1.2).
        let meals = Array(Set(r.food.map(\.loggedAtEpochSec) + r.loggedMealEpochsSec)).sorted()
        // One body for every curve this bundle draws (spec §1.1). It is not part of any input's JSON, by design, so it
        // reaches the builders through the in-memory `GooseScreenInputs` only; nothing on iOS encodes these inputs.
        let body = bodyContext(weighInKg: r.weighInKg, dayWeightKg: r.dayWeightKg,
                               profileWeightKg: r.profileWeightKg, sex: r.profileSex)
        let todayMetric = byDay[todayDate.description]
        var metrics = GooseDayMetrics(recoveryPct: todayMetric?.recovery, dayStrain: whoopStrain(fromEffort: todayMetric?.strain),
                                      sleepMinutes: todayMetric?.totalSleepMin, hrvMs: todayMetric?.avgHrv,
                                      restingHrBpm: todayMetric?.restingHr.map(Double.init), source: .primaryStrap)
        if let resolved = r.resolved {
            metrics = resolved[todayDate.description] ?? .init()
            metrics.dayStrain = whoopStrain(fromEffort: metrics.dayStrain)
        }
        let sleepNeed = storedSleepNeed(r.restTraits, day: todayDate.description)
        metrics.sleepNeedMinutes = sleepNeed?.minutes
        if let sleepNeed, sleepNeed.night != todayDate.description, let night = PkLocalDate(iso: sleepNeed.night) {
            var map = metrics.provenance ?? [:]
            map[carriedSleepNeedKey] = MetricProvenance(source: .primaryStrap, unit: .minutes,
                                                        measuredAtEpochSec: night.epochDay * 86_400)
            metrics.provenance = map
        }
        let resolved = r.resolved ?? byDay.mapValues {
            GooseDayMetrics(dayStrain: $0.strain, sleepMinutes: $0.totalSleepMin, hrvMs: $0.avgHrv,
                            restingHrBpm: $0.restingHr.map(Double.init))
        }
        let archive = isoDays.compactMap { iso -> GooseArchiveDay? in
            guard let metric = resolved[iso], let strain = metric.dayStrain else { return nil }
            return GooseArchiveDay(dayIso: iso, wristValid: validNight(metric), hrvMs: metric.hrvRmssdMs,
                                   restingHrBpm: metric.restingHrBpm.map { Int($0.rounded()) },
                                   sleepMinutes: metric.sleepMinutes, dayStrain: strain, hrvMethod: metric.hrvMethod)
        }
        let compounds = GooseCompoundResolver(customCompounds: r.customCompounds, compoundOverrides: r.compoundOverrides)
        let rawSchedules = r.responses.schedules.isEmpty
            ? r.schedules.compactMap { try? $0.schedule() }
            : r.responses.schedules
        // The live read carries the older doses a titration counts its steps by (`BiohackStore.titrationDoses`).
        let scheduleDoses = r.doses.map { ScheduleDose($0) }
        // Only open vials are listed; the closed ones are for the core to say why one cannot be used.
        let lotStatuses = JournalPage.evaluateLots(r.lots.filter(\.isActiveDraw), presets: r.presets, schedules: rawSchedules, doses: scheduleDoses,
                                                   now: nowSec, zone: pkZone)
        // The store's answer, whole: an empty one says nothing is due. Without it the snapshots would work out a list of their
        // own, which knows nothing of a snooze.
        let due = r.dueState.map { GooseDueList($0) }
        let activeLotAlerts = LotSupplyAlert.from(lotStatuses)
        let stackRecipes = r.stackRecipes.map(GooseStackRecipeSummary.init)
        let overridesById = Dictionary(uniqueKeysWithValues: r.compoundOverrides.map { ($0.compoundId, $0.overrideHalfLifeHours) })
        let doseEvents: [DoseEvent] = if !r.responses.doses.isEmpty {
            r.responses.doses
        } else {
            r.doses.compactMap { event($0, compounds: compounds) }
        }
        let programs = r.responses.programs.map {
            ProgramSummary.build(
                program: $0, schedules: rawSchedules, doses: doseEvents, specs: compounds.allSpecs,
                customCompounds: r.customCompounds, compoundOverrides: overridesById,
                mealEpochsSec: meals, todayIso: todayDate.description, nowEpochSec: nowSec, zone: pkZone,
                skippedSlotKeys: r.dismissedSlotKeys)
        }
        let activeStack = Set(r.doses.filter { $0.takenAtEpochSec >= nowSec - 7 * day }.map(\.compoundId)).count
        // No Momentum goals exist on iOS yet, so no day is reported met or missed (the row says "No data").
        let today = TodayInputs(zone: zone, nowEpochSec: nowSec,
                                plannedBedtimeEpochSec: r.plannedBedtimeEpochSec, doses: r.doses,
                                mealEpochsSec: meals, schedules: r.schedules, metrics: metrics,
                                mainNight: r.mainNight, nadirEpochSec: r.nadirEpochSec, momentumDays: [],
                                archive: archive, activeStackCount: activeStack,
                                customCompounds: r.customCompounds, compoundOverrides: r.compoundOverrides,
                                activeLotAlerts: activeLotAlerts,
                                bodyContext: body, due: due, skippedSlotKeys: r.dismissedSlotKeys)
        func dayStart(_ offset: Int) -> Int64 {
            let targetDay = todayDate.plusDays(Int64(offset))
            return Int64(DayWindow.civilInterval(for: targetDay.description, in: r.timeZone).start.timeIntervalSince1970)
        }
        let civilToday = PkLocalDate(epochSec: nowSec, zone: pkZone)
        let civilTodayStart = DayWindow.civilInterval(for: civilToday.description, in: r.timeZone).start
        let civilTomorrowStart = Int64(DayWindow.civilInterval(for: civilToday.plusDays(1).description, in: r.timeZone).start.timeIntervalSince1970)
        let foodDayEnd: Int64 = if todayDate < civilToday {
            Int64((calendar.nextDate(after: civilTodayStart,
                                     matching: DateComponents(hour: 4, minute: 0, second: 0),
                                     matchingPolicy: .nextTime)?.timeIntervalSince1970) ?? Double(civilTomorrowStart))
        } else {
            dayStart(1)
        }
        let substances = SubstancesInputs(zone: zone, riverStartEpochSec: dayStart(-20),
                                          riverEndEpochSec: foodDayEnd,
                                          nowEpochSec: nowSec, bedtimeEpochSec: r.plannedBedtimeEpochSec,
                                          doses: r.doses, mealEpochsSec: meals, schedules: r.schedules,
                                          customCompounds: r.customCompounds, compoundOverrides: r.compoundOverrides,
                                          stackRecipes: stackRecipes, programs: programs, inventoryLots: lotStatuses,
                                          bodyContext: body, due: due, skippedSlotKeys: r.dismissedSlotKeys)
        let trendDays = isoDays.compactMap { iso -> TrendsInputs.Day? in
            guard let metrics = resolved[iso] else { return nil }
            var day = TrendsInputs.Day(dayIso: iso, hrvMs: metrics.hrvRmssdMs, restingHrBpm: metrics.restingHrBpm,
                                       sleepMinutes: metrics.sleepMinutes, recoveryPct: metrics.recoveryPct,
                                       dayStrain: whoopStrain(fromEffort: metrics.dayStrain), spo2Pct: metrics.spo2Pct,
                                       recoverySource: metrics.recoveryPct == nil ? nil : r.scores[iso]?.charge?.source,
                                       strainSource: metrics.dayStrain == nil ? nil : r.scores[iso]?.effort?.source)
            if let open = r.openDays { day.mark(open) }
            return day
        }
        let deepMinByDay = r.responses.stages.compactMapValues(\.deepMin)
        var seenAlignable = Set<String>()
        let alignableIds = r.doses
            .map { (at: $0.takenAtEpochSec, id: compounds.canonicalId($0.compoundId)) }
            .sorted {
                $0.at != $1.at
                    ? $0.at > $1.at
                    : $0.id.utf16.lexicographicallyPrecedes($1.id.utf16)
            }
            .compactMap { seenAlignable.insert($0.id).inserted ? $0.id : nil }
        let similarDayMatches = alignableIds.flatMap {
            SimilarDayMatchSummary.build(
                compoundId: $0, doses: r.doses, days: trendDays, zone: pkZone,
                customCompounds: r.customCompounds, deepMinByDay: deepMinByDay, maxMatches: 4, leavingOut: r.daysLeftOut)
        }
        let programPhaseBandsByCompound = ProgramPhaseBand.bands(
            programs: r.responses.programs, schedules: rawSchedules, doses: scheduleDoses, windowStart: journalStart,
            days: dayCount, zone: pkZone, customCompounds: r.customCompounds)
        let detailCompound = mostDosed(r.doses) ?? PkCompoundCatalog.caffeine.id
        let detailCanonical = compounds.canonicalId(detailCompound)
        let behaviours = doseDetailBehaviours(from: r.journal, isoDays: isoDays)
        var doseDetail = doseDetailInputs(compoundId: detailCompound, doses: r.doses, isoDays: isoDays,
                                          resolved: resolved, behaviours: behaviours, zone: pkZone, compounds: compounds)
        if let detailSpec = compounds.spec(detailCanonical) {
            let isoLocalDates = isoDays.compactMap(PkLocalDate.init(iso:))
            let detailPkDoses = r.doses.filter { compounds.canonicalId($0.compoundId) == detailCanonical }.compactMap { try? $0.pkInput() }
            doseDetail.dailyExposure = (try? DailyPkExposurePoint.evaluate(
                compound: detailSpec, doses: detailPkDoses, days: isoLocalDates, zone: pkZone, mealEpochsSec: meals)) ?? []
        }
        doseDetail.similarDays = SimilarDayMatchSummary.build(
            compoundId: detailCanonical, doses: r.doses, days: trendDays, zone: pkZone,
            customCompounds: r.customCompounds, deepMinByDay: deepMinByDay, maxMatches: 4, leavingOut: r.daysLeftOut)
        doseDetail.daysLeftOut = (r.daysLeftOut ?? []).sorted()
        doseDetail.daysLeftOutUnread = r.daysLeftOut == nil
        doseDetail.biomarkerDeltas = r.biomarkerDeltas.filter {
            $0.linkedCompoundId == detailCanonical || $0.linkedCompoundId == nil
        }
        doseDetail.siteHistory = Array(
            r.doses.filter { compounds.canonicalId($0.compoundId) == detailCanonical }
                .sorted { $0.takenAtEpochSec > $1.takenAtEpochSec }
                .compactMap(\.injectionSite)
                .prefix(6)
        )
        // A stored meal shows on the day it was stored for, the same day its totals count to, so one logged after midnight
        // is on one day and not on both.
        let storedFoodDays = Dictionary(
            r.rawFood.compactMap { row -> (String, String)? in
                let trimmed = row.day.trimmingCharacters(in: .whitespacesAndNewlines)
                return trimmed.isEmpty ? nil : (row.id, trimmed)
            },
            uniquingKeysWith: { first, _ in first }
        )
        let todayIso = todayDate.description
        let foodWindow = DoseDueSlots.logicalDayWindow(todayDate, zone: pkZone)
        let foodDay = FoodDayInputs(dayIso: todayIso, dayStartEpochSec: foodWindow.start,
                                    entries: r.food.filter { entry in
                                        if let stored = storedFoodDays[entry.id] { return stored == todayIso }
                                        return entry.loggedAtEpochSec >= foodWindow.start && entry.loggedAtEpochSec < foodWindow.end
                                    },
                                    bodyContext: body, compoundOverrides: r.compoundOverrides)
        var trends = TrendsInputs(zone: zone, endDayIso: todayIso, days: trendDays,
                                  doses: r.doses, mealEpochsSec: meals, customCompounds: r.customCompounds,
                                  compoundOverrides: r.compoundOverrides, biomarkerDeltas: r.biomarkerDeltas,
                                  similarDayMatches: similarDayMatches,
                                  programPhaseBandsByCompound: programPhaseBandsByCompound)
        trends.daysLeftOut = (r.daysLeftOut ?? []).sorted()
        trends.daysLeftOutUnread = r.daysLeftOut == nil
        let weekLowerDay = todayDate.plusDays(-6).description
        let weekLowerSec = dayStart(-6)
        let weekFood = r.food.filter { entry in
            if let stored = storedFoodDays[entry.id] {
                return stored >= weekLowerDay && stored <= todayIso
            }
            return entry.loggedAtEpochSec >= weekLowerSec && entry.loggedAtEpochSec < foodDayEnd
        }
        let rawWeekFood = r.rawFood.filter { row in
            let trimmed = row.day.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty {
                return trimmed >= weekLowerDay && trimmed <= todayIso
            }
            let at = Int64(row.loggedAt)
            return at >= weekLowerSec && at < foodDayEnd
        }
        return GooseScreenInputs(today: today, substances: substances, doseDetail: doseDetail, foodDay: foodDay, trends: trends,
                                 weekFood: weekFood,
                                 rawWeekFood: rawWeekFood,
                                 foodFacts: r.foodFacts, male: r.male,
                                 weightKg: weightKg(weighInKg: r.weighInKg, dayWeightKg: r.dayWeightKg, profileWeightKg: r.profileWeightKg),
                                 resolvedMetrics: r.resolved, sdnnByDay: r.sdnnByDay,
                                 journalEntries: r.journal, dismissedSlotKeys: r.dismissedSlotKeys)
    }

    /// Maps daily journal answers onto `DoseDetailInputs.Behaviour` series aligned with `isoDays`.
    static func doseDetailBehaviours(from entries: [JournalEntry], isoDays: [String]) -> [DoseDetailInputs.Behaviour] {
        guard !entries.isEmpty, !isoDays.isEmpty else { return [] }
        var displayNames: [String: String] = [:]
        var byQuestion: [String: [String: Bool]] = [:]
        for entry in entries {
            let canonical = JournalRead.normalize(entry.question)
            guard !canonical.isEmpty else { continue }
            if displayNames[canonical] == nil {
                let trimmed = entry.question.trimmingCharacters(in: .whitespacesAndNewlines)
                displayNames[canonical] = trimmed.isEmpty ? canonical : trimmed
            }
            byQuestion[canonical, default: [:]][entry.day] = entry.answeredYes
        }
        return byQuestion.keys.sorted().compactMap { canonical in
            guard let answersByDay = byQuestion[canonical] else { return nil }
            let answers = isoDays.map { answersByDay[$0] }
            guard answers.contains(where: { $0 != nil }) else { return nil }
            return DoseDetailInputs.Behaviour(canonical: canonical, displayName: displayNames[canonical], answers: answers)
        }
    }

    /// A compound's page over the journal: taken or not on each day the strap scored, unknown otherwise.
    static func doseDetailInputs(compoundId: String, doses: [GooseDoseRecord], isoDays: [String], byDay: [String: DailyMetric],
                                 behaviours: [DoseDetailInputs.Behaviour] = [], zone: PkZone,
                                 compounds: GooseCompoundResolver = .init()) -> DoseDetailInputs {
        doseDetailInputs(compoundId: compoundId, doses: doses, isoDays: isoDays, resolved: byDay.mapValues {
            GooseDayMetrics(sleepMinutes: $0.totalSleepMin, hrvMs: $0.avgHrv, restingHrBpm: $0.restingHr.map(Double.init))
        }, behaviours: behaviours, zone: zone, compounds: compounds)
    }

    static func doseDetailInputs(compoundId: String, doses: [GooseDoseRecord], isoDays: [String],
                                 resolved: [String: GooseDayMetrics], behaviours: [DoseDetailInputs.Behaviour] = [],
                                 zone: PkZone, compounds: GooseCompoundResolver = .init()) -> DoseDetailInputs {
        let id = compounds.canonicalId(compoundId)
        let doseDays = doses.filter { compounds.canonicalId($0.compoundId) == id }
            .map { DoseDueSlots.logicalDay(nowSec: $0.takenAtEpochSec, zone: $0.captureZone(or: zone)) }
        // Which night answers which dose is the core's.
        return DoseDetailInputs(
            compoundId: id, startDayIso: isoDays.first ?? "1970-01-01",
            doseTaken: DoseNights.taken(doseDays: doseDays, window: isoDays.compactMap { PkLocalDate(iso: $0) },
                                        isScored: { resolved[$0.description] != nil }),
            outcomes: [.init(key: "hrv", polarity: .higherIsFavorable, values: isoDays.map { resolved[$0]?.hrvRmssdMs }),
                       .init(key: "rhr", polarity: .lowerIsFavorable, values: isoDays.map { resolved[$0]?.restingHrBpm }),
                       .init(key: "sleep", polarity: .higherIsFavorable, values: isoDays.map { resolved[$0]?.sleepMinutes })],
            behaviours: behaviours,
            sleepCovariateKey: "sleep",
            customCompounds: compounds.customCompounds)
    }

    static func mostDosed(_ doses: [GooseDoseRecord]) -> String? {
        var counts: [String: Int] = [:]
        for d in doses { counts[d.compoundId, default: 0] += 1 }
        return counts.max { a, b in a.value != b.value ? a.value < b.value : a.key > b.key }?.key
    }

    // MARK: - Live program response

    /// Deep and REM minutes per day, from the sources in the order `resolve` ranks them: the first source that staged
    /// a night wins it, and a night nobody staged stays absent (the rollup's deep/REM rows then abstain).
    static func nightStages(_ sources: [(id: String, rows: [DailyMetric])]) -> [String: NightStages] {
        var out: [String: NightStages] = [:]
        for source in sources {
            for row in source.rows where out[row.day] == nil {
                let deep = row.deepMin.flatMap { $0.isFinite && $0 >= 0 ? $0 : nil }
                let rem = row.remMin.flatMap { $0.isFinite && $0 >= 0 ? $0 : nil }
                if deep != nil || rem != nil { out[row.day] = NightStages(deepMin: deep, remMin: rem) }
            }
        }
        return out
    }

    /// The day observations a program rollup compares: the calibrated, merged headline metrics plus the night's stages.
    /// There is no persisted daily stress series on iOS (`CoreStress` scores one day from raw HR on demand), so
    /// `stressMean` stays nil and the rollup's stress row abstains rather than borrowing Strain.
    static func observations(_ resolved: [String: GooseDayMetrics], stages: [String: NightStages]) -> [WearableDayObservationInput] {
        resolved.keys.sorted().compactMap { iso in
            guard let day = resolved[iso] else { return nil }
            return WearableDayObservationInput(dayIso: iso, recoveryPct: day.recoveryPct, restingHrBpm: day.restingHrBpm,
                                               hrvMs: day.hrvRmssdMs, deepSleepMin: stages[iso]?.deepMin,
                                               remSleepMin: stages[iso]?.remMin, totalSleepMin: day.sleepMinutes)
        }
    }

    /// Every stored program's measured response, newest program first, through Core's `ProgramResponseRollup` with the
    /// wearer's weight series and lab panels, and the lab intervals each program was active across. A program whose
    /// dates Core refuses gets no rollup (its card then shows the plain schedule), never a made-up one.
    /// `leavingOut` are the rest and sick days of the days compared, nil when they could not be read.
    static func programRollups(_ r: Reads, resolved: [String: GooseDayMetrics], endDay: PkLocalDate,
                               leavingOut: Set<String>? = []) -> [ProgramRollupSnapshot] {
        let responses = r.responses
        guard !responses.programs.isEmpty else { return [] }
        let metrics = observations(resolved, stages: responses.stages)
        let specs = GooseCompoundResolver(customCompounds: r.customCompounds, compoundOverrides: r.compoundOverrides).allSpecs
        let zone = PkZone.timeZone(r.timeZone)
        let now = Int64(r.now.timeIntervalSince1970)
        return responses.programs
            .sorted { $0.startDayIso == $1.startDayIso ? $0.id < $1.id : $0.startDayIso > $1.startDayIso }
            .compactMap { program -> ProgramRollupSnapshot? in
                let trial = program.trialId.flatMap { id in responses.trials.first { $0.protocolSpec.trialId == id } }
                guard let summary = try? ProgramResponseRollup.evaluate(
                    program: program, schedules: responses.schedules, doses: responses.doses, compoundSpecs: specs,
                    metrics: metrics, bodyWeights: responses.bodyWeights, biomarkerPanels: responses.panels, trial: trial,
                    evidence: responses.evidence, todayIso: endDay.description, nowEpochSec: now, zone: zone,
                    leavingOut: leavingOut, skippedSlotKeys: r.dismissedSlotKeys) else { return nil }
                let labs = r.biomarkerDeltas.filter { $0.activeProgramIds.contains(program.id) }
                return ProgramRollupSnapshot(summary, biomarkerDeltas: labs)
            }
    }

    /// Lab-interval deltas over the wearer's panels and lab-book rows, each paired with the exposure of the interval
    /// before it (`BiomarkerBridge`). Empty, never fabricated, when there are fewer than one panel's worth of readings.
    static func biomarkerDeltas(_ responses: ResponseReads, specs: [PkCompoundSpec], timeZone: TimeZone) throws
        -> [BiomarkerIntervalSummary] {
        guard !responses.panels.isEmpty || !responses.labMarkers.isEmpty else { return [] }
        return try BiomarkerBridge.computeIntervalDeltas(panels: responses.panels, labMarkers: responses.labMarkers,
                                                         doses: responses.doses, specs: specs,
                                                         schedules: responses.schedules, zone: .timeZone(timeZone))
    }

    /// A lab-book row as the bridge reads it; nil for a row with no finite value.
    static func labMarker(_ row: LabMarkerRow) -> LabMarkerBridgeInput? {
        guard let value = row.value, value.isFinite else { return nil }
        return LabMarkerBridgeInput(id: row.id, markerKey: row.markerKey, category: row.category, dayIso: row.day,
                                    takenAtEpochSec: Int64(row.takenAt), value: value, unit: row.unit,
                                    source: row.source, note: row.note ?? "", valueText: row.valueText)
    }
}
