import Foundation
import GooseAppState
import GooseBiohack
import GooseScreenInterfaces
import StrandCore
import StrandImport
import WhoopStore

/// Immutable result of a single admitted read. The screen contract carries the identity and
/// load state. Retain the dated recovery evidence even when the rest of the bundle is usable.
struct GooseDayPublication: Sendable {
    let context: ReadContext
    let range: Range<Int64>
    let source: GooseClock.Source
    let mode: GooseClock.Mode
    let recovery: CoreRead.DayScore?
    let missingReason: String?
    let bundle: GooseSnapshotBundle
}

extension GooseStoreCoordinator {
    func resolvedLiveDataPresence() async -> StoreReadStatus {
        // The journal is asked on its own first, so a strap store that fails does not hide that it is shut.
        do { try await openJournal() } catch {
            if let hold = Self.journalHold(for: error) { return .journalShut(hold) }
            return .lockedOrUnavailable(error.localizedDescription)
        }
        do {
            return try await withBothStores { whoop, biohack, _ in
                async let hasDoses = biohack.hasDoses()
                async let schedules = biohack.readableSchedules()
                async let physiology = whoop.hasStoredPhysiologyOrFood()
                let (hasDoseRows, scheduleRows, hasPhysiology) = try await (hasDoses, schedules, physiology)
                return hasPhysiology || hasDoseRows || !scheduleRows.schedules.isEmpty || !scheduleRows.unreadable.isEmpty ? .available(hasData: true) : .empty
            }
        } catch {
            return .lockedOrUnavailable(error.localizedDescription)
        }
    }

    /// Every screen's snapshot. Nothing in it depends on the palette: a palette change re-renders, it does not reload.
    /// `day` before today reads that day as it stood at its `lastSecond`; nothing logged after it reaches the snapshot. Nil (or
    /// today) is now.
    func liveBundle(day: PkLocalDate? = nil, now: Date? = nil, timeZone: TimeZone? = nil) async throws -> GooseSnapshotBundle {
        let time = sessionClock.snapshot()
        let sample = GooseClock.Snapshot(instant: now ?? time.instant, zone: timeZone ?? time.zone, source: time.source,
                                         sessionRevision: time.sessionRevision, mode: time.mode)
        return try await publication(day: day, sample: sample).bundle
    }

    func publication(day: PkLocalDate? = nil, sample: GooseClock.Snapshot) async throws -> GooseDayPublication {
        let now = sample.instant, timeZone = sample.zone
        let past = day.flatMap { $0 < sample.logicalDate ? $0 : nil }
        let endDay = past ?? sample.logicalDate
        let window = DoseDueSlots.logicalDayWindow(endDay, zone: .timeZone(timeZone))
        guard window.start < window.end,
              let logical = GooseScreenInterfaces.LogicalDay.parse(isoDate: endDay.description),
              let instant = GooseScreenInterfaces.GooseInstant.fromEpochMilliseconds(sample.epochMillis,
                                                                                     utcOffsetMinutes: sample.offsetSeconds / 60)
        else { throw GooseStoreError.zoneChanged }
        let wakeMinute = past == nil ? chosenWakeMinute() : nil
        let sleepTarget = chosenSleepTarget()
        let target = past == nil ? now : Date(timeIntervalSince1970: Double(window.end - 1))
        return try await withBothStores { whoop, biohack, _ in
            // The doses this day's meals give are made before the doses are read.
            let dayMeals = (try? await whoop.foodLogEntries(from: endDay.description, to: endDay.description)) ?? []
            if !dayMeals.isEmpty {
                do {
                    _ = try await self.performGuardedJournalMutation {
                        try await MealDoses.settle(day: endDay, meals: whoop, journal: biohack, zone: .timeZone(timeZone))
                    }
                } catch {
                    CoreAnalysis.PassLog.append("meals: their doses were not worked out: \(error)")
                }
            }
            var reads = try await Self.readLive(whoop, biohack, now: target, timeZone: timeZone, wakeMinute: wakeMinute,
                                                sleepTarget: sleepTarget)
            let reader = try GooseLiveInputs.reader(whoop)
            // Which score each day shows is the core's answer, asked once for the window. A read that fails throws.
            let windowStart = endDay.plusDays(-Int64(GooseLiveInputs.journalDays - 1))
            let scores = try await CoreRead.scores(from: windowStart.description, to: endDay.description, reader: reader, now: now)
            reads.scores = Dictionary(uniqueKeysWithValues: scores.map { ($0.day, $0) })
            var resolved = reads.resolved ?? [:]
            GooseLiveInputs.fillScores(reads.scores, into: &resolved)
            let calibration = GooseLiveInputs.calibrate(&resolved, through: endDay)
            // An open night has no final score yet, whatever the engine has already written: no page may show one.
            var night = await GooseNightStatus.read(reader, day: endDay.description, now: now)
            // A read that fails must not let an old score pass for this build's: the whole page says it did not load.
            let rebuild = try await CoreAnalysis.historyRebuild(in: whoop)
            if !night.settled || night.readFailed {
                reads.scores[endDay.description]?.charge = nil
                resolved[endDay.description]?.recoveryPct = nil
            }
            reads.resolved = resolved
            let measured = try await Self.readTelemetry(reader, reads: reads, historical: past != nil)
            reads.mainNight = measured.night
            reads.nadirEpochSec = measured.nadir
            reads.openDays = try await CoreRead.openDays(reader: reader, now: now)
            // The snapshot is built here, so the rest and sick days that no average or comparison takes are asked for here,
            // before the inputs that compare nights are made.
            reads.daysLeftOut = try? await CoreRead.daysLeftOut(from: windowStart.description, to: endDay.description, reader: reader)
            var inputs = GooseLiveInputs.make(reads)
            // Both live and sample publications use .live. Read the same journal as this day's doses.
            inputs.customBehaviours = try await biohack.listCustomBehaviours(activeOnly: true).map(\.title)
            let places = try await biohack.compoundPlaces()
            var bundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: timeZone, inputs: inputs,
                                                         slotReferenceEpochSec: Int64(now.timeIntervalSince1970),
                                                         compoundPlaces: places,
                                                         sampleVariant: GooseSamplePerson.sampleVariant(in: whoop))
            bundle.storesId = self.id
            bundle.bedtimeFrom = reads.bedtimeFrom
            bundle.isPastDay = past != nil
            bundle.nextDueChangeSec = past == nil ? reads.dueState?.wakeAtSec : nil
            bundle.snoozedUntilSec = past == nil ? reads.dueState?.snoozedUntilSec : nil
            bundle.programsNotRead = reads.dueState?.unreadable.count ?? 0
            for dose in reads.dueState?.due ?? [] {
                bundle.dueVials[dose.slotKey] = GooseDueVial(dose)
                if past == nil { bundle.dueSnoozes[dose.slotKey] = dose.snoozedUntilSec }
                if !dose.loggedByHand.isEmpty {
                    bundle.dueByHand[dose.slotKey] = GooseDueByHand(dose, nowSec: Int64(now.timeIntervalSince1970),
                                                                    zone: .timeZone(timeZone))
                }
            }
            bundle.vials = reads.lots
            bundle.vialPresets = reads.presets
            bundle.historyRebuild = rebuild
            bundle.openDays = reads.openDays
            bundle.scores = reads.scores
            var pair = GooseNightPair()
            do {
                pair.night = try await CoreRead.night(of: endDay.description, reader: reader)
                pair.figures = try await CoreRead.nightFigures(of: endDay.description, night: pair.night, reader: reader)
                pair.figuresBefore = try await CoreRead.nightFiguresBefore(endDay.description, reader: reader)
                pair.nightsRecorded = try await CoreRead.nightsRecorded(through: endDay.description, reader: reader)
            } catch {
                pair.failed = true
            }
            bundle.nightPair = pair
            night.rebuilding = bundle.rebuildWords(for: endDay.description) != nil
            bundle.night = night
            do {
                bundle.restModeOn = try past == nil ? Self.isRestModeOn(whoop, now: now) : Self.isRestDay(whoop, dayIso: endDay.description)
            } catch {
                bundle.isRestModeUnread = true
                GooseHost.diagnostic("rest mode was not read: \(type(of: error))")
            }
            // The days nothing is compared with, as the core gave them above. A failed read is not "none": each comparison
            // then says that it is not loaded.
            bundle.baselineExcludedDays = bundle.inputs.trends.leavingOut
            bundle.spacetime = measured.telemetry
            bundle.calibration = calibration
            bundle.baselineComparisons = BaselineComparisonSnapshot.lanes(
                of: bundle.trends, days: 90, calibration: CalibrationSnapshot(calibration))
            // Program rollups over the same calibrated days the screens show, so a live `.noopbak` restore draws its
            // Program Rollups and their body-weight deltas instead of an empty card.
            // A program's baseline can start before the days Trends draws, so these are asked for every day it compares.
            let programFrom = (Array(resolved.keys) + reads.responses.bodyWeights.map(\.dayIso)).min() ?? endDay.description
            // A day that is not over has figures that still move, so no program is judged by it yet.
            let notOver = Set([reads.openDays?.nightDay, reads.openDays?.strainDay].compactMap { $0 })
            let programOut = (try? await CoreRead.daysLeftOut(from: programFrom, to: endDay.description, reader: reader))?.union(notOver)
            bundle.programRollups = GooseLiveInputs.programRollups(reads, resolved: resolved, endDay: endDay, leavingOut: programOut)
            let trial = try await biohack.activeTrial()
            // A day that is over has no live heart rate, so no zone to judge it by.
            var zone4: Int?
            if past == nil { zone4 = await Self.zone4Bpm(whoop, reader: reader, day: endDay.description) }
            bundle.twinContext = Self.twinContext(reads, day: endDay, trial: trial,
                                                  activeSleep: measured.activeSleep, zone4Bpm: zone4)
            try Task.checkCancellation()
            guard let strap = StrapId.parse(reader.activeDeviceId) else { throw GooseStoreError.unavailable }
            let recovery = reads.scores[endDay.description]?.charge
            let state = DayState.snapshot(day: logical, strap: strap,
                                          loadState: night.readFailed ? .failed : recovery == nil ? .missing : .ready,
                                          capturedAt: instant)
            return GooseDayPublication(context: .scoped(day: state, sessionRevision: sample.sessionRevision),
                                       range: window.start..<window.end, source: sample.source, mode: sample.mode,
                                       recovery: recovery, missingReason: recovery == nil ? night.words ?? GooseMissing.notRecorded.text : nil,
                                       bundle: bundle)
        }
    }

    /// The stored sleep needs `GooseLiveInputs.storedSleepNeed` can use and no more: `sleep_need_min` (minutes) for
    /// `day` and the `sleepNeedCarryNights` nights before it, under `reader.sleepNeedReadIds` (active computed first,
    /// then other computed sources, then eligible imports — the order `StoreReader.restTraits` uses). Four nights per id,
    /// not the journal's 90 days plus a 30-day carry.
    nonisolated static func readSleepNeeds(_ reader: StoreReader, through day: PkLocalDate) async -> RestTraitLookup {
        let from = day.plusDays(-Int64(GooseLiveInputs.sleepNeedCarryNights)).description, to = day.description
        var need: [String: Double] = [:]
        for id in reader.sleepNeedReadIds {
            for point in (try? await reader.store.metricSeries(deviceId: id, key: RestTraitLookup.needKey, from: from, to: to)) ?? []
            where need[point.day] == nil && point.value.isFinite && point.value > 0 {
                need[point.day] = point.value
            }
        }
        return RestTraitLookup(needMinByDay: need, consistencyPctByDay: [:])
    }

    /// The core's bedtime of `day` (`GooseBedtime`), from what the phone has: the one logged for the day, and the bed-by that the sleep
    /// planner shows once the user chose a wake time. The planner has one night, so only today has such a plan.
    nonisolated static func bedtime(on day: PkLocalDate, logged: Int64?, wakeMinute: Int?, now: Date, timeZone: TimeZone,
                                    reader: StoreReader, sleepTarget: SleepTarget? = nil) async throws -> GooseBedtime {
        let zone = PkZone.timeZone(timeZone)
        var planned: Int64?
        if logged == nil, let wakeMinute {
            // As much of the need as the user aims for on the planner.
            let target = sleepTarget ?? SleepTarget.chosen()
            let need = target.minutes(of: try await CoreTonightNeed.read(reader: reader, now: now).totalMinutes)
            planned = GooseBedtime.bedBy(wakeMinute: wakeMinute, needMinutes: need, nowSec: Int64(now.timeIntervalSince1970), zone: zone)
        }
        return try await GooseBedtime.read(on: day, zone: zone, logged: logged, planned: planned, reader: reader)
    }

    /// The same for a page about another day than its bundle's, such as the evening before a night.
    func bedtime(on day: PkLocalDate, timeZone: TimeZone? = nil, sleepTarget: SleepTarget? = nil) async throws -> GooseBedtime {
        let time = sessionClock.snapshot(), timeZone = timeZone ?? time.zone
        let now = time.instant, wakeMinute = day == Self.today(now: now, in: timeZone) ? chosenWakeMinute() : nil
        let resolvedTarget = sleepTarget ?? chosenSleepTarget()
        return try await withBothStores { whoop, journal, _ in
            try await Self.bedtime(on: day, logged: try await journal.metabolicLog(day.description)?.bedtimeEpochSec, wakeMinute: wakeMinute,
                                   now: now, timeZone: timeZone, reader: try GooseLiveInputs.reader(whoop), sleepTarget: resolvedTarget)
        }
    }

    /// Production journal query, parameterized for the scaling test.
    nonisolated static func readLive(_ whoop: WhoopStore, _ biohack: SqliteBiohackStore, now: Date,
                                     timeZone: TimeZone, days: Int = GooseLiveInputs.journalDays,
                                     wakeMinute: Int? = nil, sleepTarget: SleepTarget? = nil) async throws -> GooseLiveInputs.Reads {
        let day = DoseDueSlots.logicalDay(nowSec: Int64(now.timeIntervalSince1970), zone: .timeZone(timeZone))
        let from = day.plusDays(-Int64(days - 1)).description
        let end = Int64(now.timeIntervalSince1970)
        let endDay = day.description
        let reader = try GooseLiveInputs.reader(whoop)
        let horizon = GooseCircadianWindow(anchor: end)
        let foodEnd = PkLocalDate(epochSec: horizon.range.upperBound - 1, zone: .timeZone(timeZone)).description
        async let sources = reader.dashboardDailySources(from: from, to: endDay)
        let doseStart = Int64(DayWindow.civilInterval(for: from, in: timeZone).start.timeIntervalSince1970)
        async let customCompounds = biohack.listCustomCompounds()
        async let compoundOverrides = biohack.listCompoundOverrides()
        async let schedules = biohack.listSchedules()
        async let suppressions = biohack.listFoodSuppressions()
        async let metabolic = biohack.listMetabolicLogs()
        async let recipeRows = biohack.listStackRecipes(activeOnly: true)
        async let lotRows = biohack.listInventoryLots(compoundId: nil, activeOnly: false)
        async let presetRows = biohack.listPresets()
        // As the widget has it, with the end of each snooze. For a day that is over none counts, by its time.
        async let dueState = DoseDueSlots.resolve(store: biohack, nowSec: end, zone: .timeZone(timeZone))
        async let food = whoop.foodLogEntries(from: from, to: foodEnd)
        async let journal = JournalRead.entries(reader: reader, from: from, to: endDay, aliases: [:], aliasOrder: [:])
        // Each night's stored sleep need (`metricSeries.sleep_need_min`, minutes, the computed ids), keyed by the same
        // biological day as the daily rows, so Today's Sleep bar measures against the need its Rest was scored with.
        async let restTraits = Self.readSleepNeeds(reader, through: day)
        // The window's own lookback: `max(45 d, 6 · t½)` over every compound the wearer could have dosed, their own
        // included, so a weekly depot (semaglutide, t½ 168 h) is already at its real level at the window's left edge.
        let customs = try await customCompounds
        let overrides = try await compoundOverrides.map {
            GooseCompoundOverrideRecord(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
        }
        let compounds = GooseCompoundResolver(customCompounds: customs, compoundOverrides: overrides)
        let lookbackStart = GoosePkSampling.recommendedWindowLookbackStart(specs: compounds.allSpecs, windowStart: doseStart)
        let doses = try await biohack.dosesForWindowWithLookback(
            startEpochSec: doseStart, endEpochSec: end,
            maxHalfLifeHours: Double(doseStart - lookbackStart) / 3_600.0 / 6.0)
        let resolvedSources = try await sources
        let liveFood = try await food.filter { Int64($0.loggedAt) <= end }
        var foodFacts: [String: FoodScore.FoodFacts] = [:]
        for id in Set(liveFood.compactMap(\.foodId)) where !id.hasPrefix("bls:") {
            if let found = await FoodLibrary.item(store: whoop, id: id) {
                foodFacts[id] = .init(group: found.group, nova: found.nova)
            }
        }
        // The body the wearer entered, from the core's one record. The sex goes verbatim to the ethanol model
        // (`PkBodyContext`), and parsed to a Bool to the diet targets. An absent one stays absent: `PkBodyContext.resolved`
        // then says "unspecified" rather than guessing.
        let body = try CoreAnalysis.bodyDetailsChecked(from: whoop)
        let profileSex = body.sex
        let male = GooseLiveInputs.parseMale(sex: profileSex)
        // The wearer's weight, in Android's order (`PkSnapshotLoader.readBodyContext`): the newest weigh-in on NOOP's
        // own weight lane (the only lane `CoreBody.weighIn` writes), else the newest day of the canonical series
        // (NOOP's weigh-ins merged over Apple Health and Health Connect), else the profile weight. Each is used only
        // when it is finite and above 0; with none of them the body stays the standard 75 kg.
        let weighInKg = try? await whoop.latestBodyWeight(deviceId: WhoopStore.noopWeightSourceId)?.weightKg
        let dayWeightKg = await WeightSeries.series(reader: reader, from: from, to: endDay).last?.value
        let profileWeightKg = body.weightKg
        let metabolicLogs = try await metabolic
        let bedtime = try await Self.bedtime(on: day, logged: metabolicLogs.first { $0.date == endDay }?.bedtimeEpochSec,
                                             wakeMinute: wakeMinute, now: now, timeZone: timeZone, reader: reader,
                                             sleepTarget: sleepTarget)
        // The last-meal times those logs record, bounded by the same window the doses above come from, so each dose in
        // the lookback is judged against the meals that actually surrounded it (spec §1.2).
        let loggedMeals = GooseLiveInputs.loggedMealEpochs(metabolicLogs, lookbackStart: lookbackStart, windowEnd: end)
        let rawSchedules = try await schedules
        var responses = try await readResponses(whoop, biohack, reader: reader, journalFrom: from, endDay: endDay,
                                                end: end, windowStart: doseStart, windowDoses: doses,
                                                schedules: rawSchedules, timeZone: timeZone)
        responses.stages = GooseLiveInputs.nightStages(resolvedSources)
        // A lab the engine refuses (a unit it cannot reconcile) leaves Bloodwork × Exposure empty; it never blanks the
        // other doors, and nothing stands in for the delta.
        let biomarkerDeltas = (try? GooseLiveInputs.biomarkerDeltas(responses, specs: compounds.allSpecs,
                                                                    timeZone: timeZone)) ?? []
        let (resolvedRecipes, resolvedLots, resolvedPresets, resolvedDueState) =
            try await (recipeRows, lotRows, presetRows, dueState)
        let merged = GooseLiveInputs.resolve(resolvedSources, reader: reader)
        return try await GooseLiveInputs.Reads(
            now: now, timeZone: timeZone, doses: doses.map(GooseLiveInputs.dose),
            schedules: rawSchedules.map { GooseScheduleRecord($0) },
            food: liveFood.map(GooseLiveInputs.food),
            rawFood: liveFood, foodFacts: foodFacts, male: male,
            weighInKg: weighInKg, dayWeightKg: dayWeightKg, profileWeightKg: profileWeightKg, profileSex: profileSex,
            metrics: [],
            resolved: merged.days, sdnnByDay: merged.sdnn, dayCount: days,
            journal: journal,
            dismissedSlotKeys: DoseDueSlots.skippedSlotKeys(suppressions, schedules: rawSchedules, zone: .timeZone(timeZone)),
            customCompounds: customs, compoundOverrides: overrides, plannedBedtimeEpochSec: bedtime.known, bedtimeFrom: bedtime.words,
            loggedMealEpochsSec: loggedMeals,
            responses: responses, biomarkerDeltas: biomarkerDeltas, restTraits: restTraits,
            stackRecipes: resolvedRecipes, lots: resolvedLots, presets: resolvedPresets, dueState: resolvedDueState
        )
    }

    /// The rows a live program rollup and the Bloodwork × Exposure card read: every program, trial and evidence entry,
    /// the biomarker panels and lab-book rows, the canonical weight series from the earliest program baseline, and the
    /// doses from the earliest baseline or lab interval (the journal window's own when it already reaches back far
    /// enough). Nothing is invented: an empty store gives empty rows, and the cards then say there is nothing to compare.
    nonisolated static func readResponses(_ whoop: WhoopStore, _ biohack: SqliteBiohackStore, reader: StoreReader,
                                          journalFrom: String, endDay: String, end: Int64, windowStart: Int64,
                                          windowDoses: [DoseEvent], schedules: [DoseSchedule],
                                          timeZone: TimeZone) async throws -> GooseLiveInputs.ResponseReads {
        async let programs = biohack.listPrograms(activeOnly: false)
        async let panels = biohack.listBiomarkerPanels()
        async let trials = biohack.listTrials()
        async let evidence = biohack.listEvidence()
        var labRows: [LabMarkerRow] = []
        var seen = Set<String>()
        for source in [reader.activeDeviceId, WhoopStore.labBookSourceId] + reader.importedReadIds
        where seen.insert(source).inserted {
            labRows += try await whoop.labMarkers(deviceId: source, category: LabMarkerCategory.bloodPanel.rawValue)
        }
        var out = GooseLiveInputs.ResponseReads(
            programs: try await programs, schedules: schedules, doses: windowDoses, bodyWeights: [],
            panels: try await panels, labMarkers: labRows.compactMap(GooseLiveInputs.labMarker),
            trials: try await trials, evidence: try await evidence)
        let baselineStarts = out.programs.compactMap {
            PkLocalDate(iso: $0.startDayIso)?.plusDays(-Int64(ProgramResponseRollup.defaultBaselineDays)).description
        }
        let labDays = out.panels.map(\.date) + out.labMarkers.map(\.dayIso)
        let earliest = (baselineStarts + labDays + [journalFrom]).filter { PkLocalDate(iso: $0) != nil }.min() ?? journalFrom
        let earliestSec = Int64(DayWindow.civilInterval(for: earliest, in: timeZone).start.timeIntervalSince1970)
        if earliestSec < windowStart {
            // The older doses join the window's own (which already carry their PK lookback), once each.
            let older = try await biohack.dosesForWindow(startEpochSec: earliestSec, endEpochSec: windowStart - 1)
            var seenDoses = Set<String>()
            out.doses = (older + windowDoses).filter { seenDoses.insert($0.id).inserted }
                .sorted { $0.takenAtEpochSec == $1.takenAtEpochSec ? $0.id < $1.id : $0.takenAtEpochSec < $1.takenAtEpochSec }
        }
        if !out.programs.isEmpty {
            let weightFrom = min(journalFrom, baselineStarts.min() ?? journalFrom)
            out.bodyWeights = await WeightSeries.series(reader: reader, from: weightFrom, to: endDay)
                .filter { $0.value.isFinite && $0.value > 0 }
                .map { BodyWeightDaySample(dayIso: $0.day, weightKg: $0.value) }
        }
        return out
    }

    nonisolated static func readTelemetry(_ reader: StoreReader, reads: GooseLiveInputs.Reads, historical: Bool)
        async throws -> (telemetry: GooseSpacetimeTelemetry, night: GooseSpan?, nadir: Int64?, activeSleep: GooseSpan?) {
        let anchor = Int64(reads.now.timeIntervalSince1970)
        let window = GooseCircadianWindow(anchor: anchor)
        let measuredEnd = historical ? anchor + 1 : window.range.upperBound
        // Include the Today seam and recent sleep without walking the journal's raw HR history.
        let lower = anchor - 72 * 3_600
        let queryEnd = measuredEnd - 1
        // A failed read is an error, never a night or a day with nothing in it.
        async let sleep = CoreRead.nightsChecked(from: Int(lower), to: Int(queryEnd), reader: reader)
        async let seamBuckets = CoreRead.heartRateChecked(from: Int(window.range.lowerBound), to: Int(queryEnd), reader: reader)
        async let earlierBuckets = CoreRead.heartRateChecked(from: Int(lower), to: Int(window.range.lowerBound - 1), reader: reader)
        let (nights, older, current) = try await (sleep, earlierBuckets, seamBuckets)
        let samples = current.compactMap { measuredPoint($0, lower: window.range.lowerBound) }
        let hr = older.compactMap { measuredPoint($0, lower: lower) } + samples
        let stages = nights.flatMap { night in
            night.stages.compactMap { stage -> GooseSpacetimeTelemetry.SleepStageSpan? in
                let start = max(Int64(stage.start), window.range.lowerBound)
                let end = min(Int64(stage.end), measuredEnd)
                guard end > start else { return nil }
                return .init(startEpochSec: start, endEpochSec: end, stage: mapLiveStage(stage.stage))
            }
        }
        // A past day is read to 04:00 the next morning, but the sleep that starts that evening is the next day's night.
        let civil = DayWindow.civilInterval(for: DayWindow.logicalDay(at: reads.now, in: reads.timeZone), in: reads.timeZone)
        let nightEnd = historical ? min(anchor, Int64(civil.end.timeIntervalSince1970) - 1) : anchor
        // The day's night is the one woken from on that day: before a new night is recorded there is none, never yesterday's.
        let main = nights.last { Int64($0.endTs) <= nightEnd && Int64($0.endTs) >= Int64(civil.start.timeIntervalSince1970) }
        let span = main.map { GooseSpan(startEpochSec: Int64($0.startTs), endEpochSec: Int64($0.endTs)) }
        let activeSleep = nights.last { Int64($0.startTs) <= nightEnd && nightEnd < Int64($0.endTs) }
            .map { GooseSpan(startEpochSec: Int64($0.startTs), endEpochSec: Int64($0.endTs)) }
        // The core's lowest rate of the night, from the points as it gave them: `measuredPoint` moves the first one.
        let points = older + current
        let nadir = main.flatMap { CoreRead.lowestHeartRate(of: $0, in: points) }.map { Int64($0.at) }
        let nightHr = span.map { Array(GooseCircadianWindow.slice(hr, from: $0.startEpochSec, to: $0.endEpochSec + 1, epoch: \.epochSec)) } ?? []
        let nightStages = (main?.stages ?? []).filter { $0.end > $0.start }.map {
            GooseSpacetimeTelemetry.SleepStageSpan(startEpochSec: Int64($0.start), endEpochSec: Int64($0.end), stage: mapLiveStage($0.stage))
        }
        let phase = phaseLockNights(nights.filter { Int64($0.endTs) > lower && Int64($0.endTs) <= nightEnd }, hr: hr, points: points,
                                    reads: reads)
        return (.init(hrSamples: samples, sleepStages: stages, phaseLockNights: phase, isMeasured: true,
                      window: window, measuredThroughEpochSec: anchor,
                      doseEvents: reads.doses.filter { window.range.contains($0.takenAtEpochSec) },
                      mealEpochsSec: reads.food.map(\.loggedAtEpochSec).filter(window.range.contains).sorted(),
                      nightHrSamples: nightHr, nightStages: nightStages, nightRef: main?.nightRef,
                      nightEdited: main?.edited ?? false), span, nadir, activeSleep)
    }

    /// Loads measured alignment curves on demand. Daily Trends already use the indexed daily sources in readLive.
    func historicalPhaseLockNights(through end: Date, timeZone: TimeZone) async throws -> [PhaseLockNight] {
        try await withBothStores { whoop, biohack, generation in
            let revision = await self.revisions.revision
            if let cached = await self.historicalNightsCache,
               cached.at == end, cached.zone == timeZone, cached.generation == generation, cached.revision == revision {
                return cached.nights
            }
            let reads = try await Self.readLive(whoop, biohack, now: end, timeZone: timeZone)
            let reader = try GooseLiveInputs.reader(whoop)
            let anchor = Int(end.timeIntervalSince1970)
            let from = anchor - (GooseLiveInputs.journalDays - 1) * 86_400
            let nights = try await CoreRead.nightsChecked(from: from, to: anchor, reader: reader)
            var history: [PhaseLockNight] = []
            for night in nights where (from...anchor).contains(night.endTs) {
                try Task.checkCancellation()
                let lower = night.startTs - 10_800
                let upper = min(anchor, max(night.endTs + 3_600, night.startTs + 28_800))
                let points = try await CoreRead.heartRateChecked(from: lower, to: upper, reader: reader)
                let hr = points.compactMap { Self.measuredPoint($0, lower: Int64(lower)) }
                history += Self.phaseLockNights([night], hr: hr, points: points, reads: reads)
            }
            if await self.revisions.revision == revision {
                await self.cacheHistoricalNights((end, timeZone, generation, revision, history))
            }
            return history
        }
    }

    private func cacheHistoricalNights(_ value: (Date, TimeZone, UInt64, UInt64, [PhaseLockNight])) {
        historicalNightsCache = value
    }

    private nonisolated static func measuredPoint(_ row: CoreRead.HeartPoint, lower: Int64) -> GooseSpacetimeTelemetry.HrPoint? {
        guard row.bpm.isFinite, (25...220).contains(row.bpm) else { return nil }
        return .init(epochSec: max(lower, Int64(row.ts)), bpm: row.bpm)
    }

    private nonisolated static func phaseLockNights(_ nights: [CoreRead.Night], hr: [GooseSpacetimeTelemetry.HrPoint],
                                                    points: [CoreRead.HeartPoint],
                                                    reads: GooseLiveInputs.Reads) -> [PhaseLockNight] {
        let compounds = GooseCompoundResolver(customCompounds: reads.customCompounds, compoundOverrides: reads.compoundOverrides)
        let caffeine = reads.doses.filter { compounds.canonicalId($0.compoundId) == PkCompoundCatalog.caffeine.id }
            .map(\.takenAtEpochSec).sorted()
        let meals = reads.food.map(\.loggedAtEpochSec).sorted()
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = reads.timeZone
        let formatter = Date.ISO8601FormatStyle(timeZone: reads.timeZone).year().month().day()
        return nights.compactMap { night in
            let onset = Int64(night.startTs), wake = Int64(night.endTs)
            let samples = GooseCircadianWindow.slice(hr, from: onset - 10_800, to: max(wake + 3600, onset + 28_800),
                                                      epoch: \.epochSec)
            guard samples.count >= 4 else { return nil }
            let nadir = CoreRead.lowestHeartRate(of: night, in: points).map { Int64($0.at) }
            let wakeDate = Date(timeIntervalSince1970: Double(wake))
            let dayIso = wakeDate.formatted(formatter)
            var triggers: [PhaseLockTrigger: Int64] = [
                .chrono: Int64(calendar.startOfDay(for: wakeDate).timeIntervalSince1970), .sleepOnset: onset
            ]
            triggers[.hrNadir] = nadir
            triggers[.lastCaffeine] = GooseCircadianWindow.slice(caffeine, from: onset - 64_800, to: onset + 1, epoch: \.self).last
            triggers[.dinner] = GooseCircadianWindow.slice(meals, from: onset - 36_000, to: onset + 1, epoch: \.self).last
            return PhaseLockNight(dayIso: dayIso, triggerEpochs: triggers,
                                  restingHrBpm: night.restingHr.map(Double.init),
                                  hrvMs: reads.resolved?[dayIso]?.hrvRmssdMs,
                                  sleepMinutes: night.minutes.map { $0.deep + $0.rem + $0.light },
                                  nadirEpochSec: nadir, hrSamples: samples.map { ($0.epochSec, $0.bpm) })
        }
    }

    private nonisolated static func mapLiveStage(_ stage: String) -> MicroSleepStage {
        switch stage.lowercased() {
        case "deep": .deep
        case "rem": .rem
        case "light": .light
        case "wake", "awake": .awake
        default: .unknown
        }
    }

    private nonisolated static func twinContext(_ reads: GooseLiveInputs.Reads, day: PkLocalDate,
                                               trial: TrialRecord?, activeSleep: GooseSpan?,
                                               zone4Bpm: Int?) -> GooseTwinHost.Context {
        // The week before, without rest and sick days. Its mean is the core's, from four nights on (`MeanStretch.week`).
        let history = reads.daysLeftOut.map { out in
            (1...7).map { day.plusDays(-Int64($0)).description }.filter { !out.contains($0) }
                .compactMap { reads.resolved?[$0] }.filter(GooseLiveInputs.validNight)
        } ?? []
        let meal = reads.food.max { $0.loggedAtEpochSec < $1.loggedAtEpochSec }
        let active = trial.map { trial in
            let phaseStart = trial.transitions.last { $0.to == trial.state }?.timestampSec
                ?? trial.protocolSpec.frozenAtEpochSec
            let phaseDay = PkLocalDate(epochSec: phaseStart, zone: .timeZone(reads.timeZone))
            let observations = trial.activeObservations + trial.washoutObservations + trial.baselineObservations
            return TwinTrialContext(trialId: trial.protocolSpec.trialId, compoundName: trial.protocolSpec.compound,
                                    state: trial.state, activeDayNumber: max(1, Int(day.epochDay - phaseDay.epochDay + 1)),
                                    loggedConfoundersToday: Set(observations.filter { $0.date == day.description }.flatMap(\.confounders)))
        }
        return .init(rmssdBaseline: GooseBaselineStats.trailingMean(history.map(\.hrvRmssdMs), excludingNewest: false),
                     rhrBaseline: GooseBaselineStats.trailingMean(history.map(\.restingHrBpm), excludingNewest: false),
                     lastMeal: meal, trial: active,
                     activeSleep: activeSleep, zone4Bpm: zone4Bpm)
    }

    func completeMicroTraces(bundle: GooseSnapshotBundle, windowStartSec: Int64)
        async -> (primary: MicroNightTrace, compare: MicroNightTrace?) {
        let clearance = GooseRRPresentation.liveClearanceSeries(windowStartSec: windowStartSec, doses: bundle.inputs.today.doses,
                                                               compounds: bundle.compounds,
                                                               mealEpochsSec: bundle.inputs.today.mealEpochsSec)
        do {
            return try await withStrapStore { whoop, _ in
                try await Self.completeMicroTraces(reader: GooseLiveInputs.reader(whoop), bundle: bundle,
                                                   windowStartSec: windowStartSec, clearance: clearance)
            }
        } catch {
            return (Self.emptyCompleteMicroTrace(windowStartSec: windowStartSec, subtitle: RRIntervalsReading.notRead,
                                                  clearance: clearance), nil)
        }
    }

    private nonisolated static func completeMicroTraces(reader: StoreReader,
        bundle: GooseSnapshotBundle, windowStartSec: Int64, clearance: MicroClearanceSeries?
    ) async throws -> (primary: MicroNightTrace, compare: MicroNightTrace?) {
        let doses = bundle.inputs.today.doses
        let meals = bundle.inputs.today.mealEpochsSec
        let winEndSec = windowStartSec + Int64(GooseSpacetimeMicroEngine.defaultWindowSec)
        let primaryRead = await reader.rrWithProvenance(from: Int(windowStartSec), to: Int(winEndSec))
        let rawRr = primaryRead.intervals
        let nights = try await CoreRead.nightsChecked(from: Int(windowStartSec - 14 * 86_400), to: Int(winEndSec + 12 * 3_600), reader: reader)
        let primaryNight = nights.last { Int64($0.startTs) < winEndSec && Int64($0.endTs) > windowStartSec }
        let epochs = Self.completeMicroEpochs(from: primaryNight, windowStartSec: windowStartSec, windowEndSec: winEndSec)

        let primaryTrace: MicroNightTrace
        if !primaryRead.truncated, rawRr.count >= 8 {
            let rrPairs = rawRr.map { (epochSec: Double($0.ts), rrMs: Double($0.rrMs)) }
            primaryTrace = Self.withOpenEnds(GooseSpacetimeMicroEngine.buildFromRaw(
                title: "Tonight",
                subtitle: "Measured R-R · \(rawRr.count) beats",
                windowStartSec: windowStartSec,
                windowDurationSec: GooseSpacetimeMicroEngine.defaultWindowSec,
                rawRr: rrPairs,
                epochs: epochs,
                clearance: clearance,
                isDemo: false
            ))
        } else {
            let subtitle: String
            if primaryRead.truncated {
                subtitle = RRIntervalsReading.coverageRefusal
            } else if let rhr = bundle.today.metrics.restingHrBpm, let hrv = bundle.today.metrics.hrvRmssdMs {
                subtitle = "Summary RHR \(Int(rhr.rounded())) bpm · HRV \(Int(hrv.rounded())) ms · no R-R in window"
            } else {
                subtitle = "No beat-to-beat R-R recorded in this hour"
            }
            primaryTrace = Self.emptyCompleteMicroTrace(
                windowStartSec: windowStartSec,
                subtitle: subtitle,
                epochs: epochs,
                clearance: clearance
            )
        }

        // Real prior-night Carbon Paper: the most recent prior night within 14d that has R-R intervals at the same offset from sleep
        // onset. The page names the night by its date, because it can be older than last night. An hour outside a night has no such
        // offset, and so nothing to compare with. Never fabricates a synthetic comparison night on live data.
        var compareTrace: MicroNightTrace?
        guard let primaryNight else { return (primaryTrace, nil) }
        let priorNights = nights.filter { $0.startTs != primaryNight.startTs && $0.endTs < primaryNight.startTs }
            .sorted { $0.startTs > $1.startTs }
        let primaryOffsetFromOnset = max(0, windowStartSec - Int64(primaryNight.startTs))
        let today = PkLocalDate(epochSec: bundle.today.nowEpochSec, zone: .timeZone(bundle.timeZone))
        for candidate in priorNights.prefix(7) {
            let cStart = Int64(candidate.startTs) + primaryOffsetFromOnset
            let cEnd = cStart + Int64(GooseSpacetimeMicroEngine.defaultWindowSec)
            let comparison = await reader.rrWithProvenance(from: Int(cStart), to: Int(cEnd))
            guard !comparison.truncated else { break } // an older night in its place would pass for this one
            let cRr = comparison.intervals
            guard cRr.count >= 16 else { continue }
            let cEpochs = Self.completeMicroEpochs(from: candidate, windowStartSec: cStart, windowEndSec: cEnd)
            let cClearance = GooseRRPresentation.liveClearanceSeries(windowStartSec: cStart, doses: doses,
                                                                          compounds: bundle.compounds, mealEpochsSec: meals)
            let label = GooseFormatter.shortDate(PkLocalDate(epochSec: Int64(candidate.endTs), zone: .timeZone(bundle.timeZone)), today: today)
            let shiftedRr = cRr.map { (epochSec: Double($0.ts) - Double(cStart) + Double(windowStartSec), rrMs: Double($0.rrMs)) }
            compareTrace = Self.withOpenEnds(GooseSpacetimeMicroEngine.buildFromRaw(
                title: label,
                subtitle: "Prior night · \(cRr.count) beats",
                windowStartSec: windowStartSec,
                windowDurationSec: GooseSpacetimeMicroEngine.defaultWindowSec,
                rawRr: shiftedRr,
                epochs: cEpochs,
                clearance: cClearance,
                isDemo: false
            ))
            break
        }

        return (primaryTrace, compareTrace)
    }

    /// The engine marks the time between two beats. The time before the first and after the last one has no beats either.
    private nonisolated static func withOpenEnds(_ trace: MicroNightTrace) -> MicroNightTrace {
        var trace = trace
        guard let first = trace.beats.first, let last = trace.beats.last else { return trace }
        if first.offsetSec > GooseSpacetimeMicroEngine.gapThresholdSec {
            trace.gaps.insert(MicroSignalGap(startOffsetSec: 0, endOffsetSec: first.offsetSec), at: 0)
        }
        if trace.windowDurationSec - last.offsetSec > GooseSpacetimeMicroEngine.gapThresholdSec {
            trace.gaps.append(MicroSignalGap(startOffsetSec: last.offsetSec, endOffsetSec: trace.windowDurationSec))
        }
        return trace
    }

    private nonisolated static func completeMicroEpochs(
        from night: CoreRead.Night?,
        windowStartSec: Int64,
        windowEndSec: Int64
    ) -> [MicroSleepEpoch] {
        guard let night else { return [] }
        return night.stages.compactMap { st -> MicroSleepEpoch? in
            let s0 = max(Int64(st.start), windowStartSec)
            let s1 = min(Int64(st.end), windowEndSec)
            guard s1 > s0 else { return nil }
            return MicroSleepEpoch(
                offsetSec: Double(s0 - windowStartSec),
                durationSec: Double(s1 - s0),
                stage: mapLiveStage(st.stage)
            )
        }
    }

    private nonisolated static func emptyCompleteMicroTrace(
        windowStartSec: Int64,
        subtitle: String,
        epochs: [MicroSleepEpoch] = [],
        clearance: MicroClearanceSeries? = nil
    ) -> MicroNightTrace {
        var trace = GooseSpacetimeMicroEngine.buildFromRaw(
            title: "Tonight",
            subtitle: subtitle,
            windowStartSec: windowStartSec,
            windowDurationSec: GooseSpacetimeMicroEngine.defaultWindowSec,
            rawRr: [],
            epochs: epochs,
            clearance: clearance,
            isDemo: false
        )
        trace.gaps = [MicroSignalGap(startOffsetSec: 0, endOffsetSec: GooseSpacetimeMicroEngine.defaultWindowSec)]
        return trace
    }

}
