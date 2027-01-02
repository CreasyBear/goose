import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// What a bout of `day` gives a workout that it overlaps, and whose workout that is.
    struct WorkoutBackfill: Sendable {
        let deviceId, day: String
        let workout: WhoopStore.WorkedOutWorkout
    }

    struct ManualWorkoutRescoreCacheKey: Hashable, Sendable {
        let startTs: Int
        let endTs: Int
        let sport: String
        let distanceMBits: UInt64?
        let energyKcalBits: UInt64?
        let strainBits: UInt64?
        let avgHr: Int?
        let maxHr: Int?
        let hrMaxBits: UInt64?
        let restingHRBits: UInt64?
        let peakMETBits: UInt64?
        let profileCacheKey: String
    }

    struct ManualWorkoutRescoreCache: Sendable {
        var populated = false
        var evaluated: Set<ManualWorkoutRescoreCacheKey> = []

        mutating func reset() {
            populated = false
            evaluated.removeAll()
        }
    }

    struct RecordedWorkoutFillCacheKey: Hashable, Sendable {
        let startTs: Int
        let endTs: Int
        let sport: String
        let maxHRWhole: Int
        let profileMaxHRBits: UInt64?
        let profileHrMax: Int
        let restingHRBits: UInt64?
    }

    struct RecordedWorkoutFillCache: Sendable {
        var populated = false
        /// Maps each evaluated recorded-workout key to whether a persisted fill existed after evaluation.
        var evaluated: [RecordedWorkoutFillCacheKey: Bool] = [:]

        mutating func reset() {
            populated = false
            evaluated.removeAll()
        }
    }
    nonisolated static func allDaysInReused(from startDay: String, to endDay: String,
                                            reusedDays: Set<String>) -> Bool {
        guard !reusedDays.isEmpty else { return false }
        var day = startDay
        while day <= endDay {
            guard reusedDays.contains(day) else { return false }
            if day == endDay { break }
            day = HealthspanWindow.dayKey(day, plus: 1)
        }
        return true
    }

    /// Whether the scans that read `[startTs, endTs)` all found nothing new. A scan is of a date, so this asks for dates and not for the
    /// app's days: true when every local calendar day overlapped by `[startTs, endTs)` (using each endpoint's own
    /// local timezone offset via `StoreReader.localDayKey`, DST-safe) is present in `reusedDays`.
    nonisolated static func workoutSpansCleanDays(startTs: Int, endTs: Int,
                                                  reusedDays: Set<String>) -> Bool {
        let clampedEnd = max(startTs, endTs - 1)
        let startDay = StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(startTs)))
        let endDay = StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(clampedEnd)))
        return allDaysInReused(from: startDay, to: endDay, reusedDays: reusedDays)
    }
    /// Metric-series key for the max-HR override's EFFECTIVE-FROM history: one day-dated entry per
    /// change, stored beside `steps_est` and `steps_motion` under the same computed id.
    package static let hrmaxEffectiveKey = "hrmax_effective"

    /// Host-state key: the Effort recipe (`StrainScorer.effortRecipeId`) every computed day with raw heart rate was
    /// last re-scored with. Each computed day also carries it in its signature (`effortMethod=`).
    package static let strainRecipeKey = "strain_recipe"

    /// The level the last pass measured (`MaxHeartRate.measuredLevelKey`), nil when none is confirmed.
    var measuredMaxHeartRate: Double? {
        MaxHeartRate.Level(stored: host.storedString(MaxHeartRate.measuredLevelKey))?.bpm
    }

    /// The maximum heart rate in force today, for the paths outside the per-day scoring: the setting, the
    /// level the last pass measured, else Gellish (`MaxHeartRate`), else none.
    var maxHeartRateToday: MaxHeartRate.Resolved {
        MaxHeartRate.resolve(overrideBpm: profile.hrMaxOverride, age: Double(profile.age), measured: measuredMaxHeartRate)
    }

    /// Recorded and imported workouts `[start, end)` in `[from, to]`: inside them heart rate below 50 % HRR
    /// counts toward the day's Effort (#2438). Every row the Workouts list shows, read through the one union
    /// (`AnalysisDataServices.rawWorkoutRows`: every registered and retired strap, NOOP's own sessions, Apple
    /// Health, lifting and activity files, Oura; dismissed detected rows left out).
    ///
    /// The ONE resolver for this fact. The stored day and `LiveEffort` both read it, so
    /// the live Effort of today and the value stored for it once it is history cannot count different workout
    /// time. They did: the stored day read three namespaces of the canonical id while the live value read the
    /// whole union, so a lifting session or an activity file raised today's Effort and fell out of it the
    /// next morning.
    package static func effortWorkoutSpans(services: any AnalysisDataServices, from: Int, to: Int) async -> [Range<Int>] {
        effortWorkoutSpans(await services.rawWorkoutRows(from: from, to: to))
    }

    /// The `[start, end)` of each row with a positive length.
    package nonisolated static func effortWorkoutSpans(_ rows: [WorkoutRow]) -> [Range<Int>] {
        rows.filter { $0.endTs > $0.startTs }.map { $0.startTs ..< $0.endTs }
    }

    /// Which straps can have counted the steps of a day, the lowest number first, and whose heart rate stands beside that of the
    /// day's own strap, the first one first (`DayActivityWorker.Inputs`).
    nonisolated static func activityOwners(devices: [PairedDevice], activeId: String)
        -> (straps: [(owner: String, priority: Int)], heartRate: [String]) {
        var straps: [(owner: String, priority: Int)] = devices.map { device in
            let priority: Int
            if device.id == activeId { priority = 0 }
            else if device.status == .archived { priority = 4 }
            else if device.sourceKind == .activityFile { priority = 3 }
            else if device.isImportSource { priority = 2 }
            else { priority = 1 }
            return (device.id, priority)
        }
        if !straps.contains(where: { $0.owner == activeId }) { straps.append((activeId, 0)) }
        let whoops = devices.filter { $0.brand.caseInsensitiveCompare("WHOOP") == .orderedSame }.map(\.id)
        let heartRate = ([activeId] + whoops + [MetricResolver.whoopSource]).reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
        return (straps, heartRate)
    }

    /// The workout part of a day's reuse signature: an FNV-1a hash of the workout time and the dismissed bouts
    /// that lie in the day, given as its stretches (`GooseDay.ranges`). Nil on a day with neither. Stable across runs and
    /// platforms (never `hashValue`), and short however many workouts the day holds.
    nonisolated static func effortWorkoutSignature(day: [Range<Int>], spans: [Range<Int>],
                                                   dismissed: [Range<Int>]) -> String? {
        func isInDay(_ span: Range<Int>) -> Bool { day.contains { $0.overlaps(span) } }
        let parts = spans.filter(isInDay).map { "w\($0.lowerBound)-\($0.upperBound)" }
            + dismissed.filter(isInDay).map { "d\($0.lowerBound)-\($0.upperBound)" }
        guard !parts.isEmpty else { return nil }
        var hash: UInt64 = 0xcbf2_9ce4_8422_2325
        for byte in parts.sorted().joined(separator: ",").utf8 {
            hash = (hash ^ UInt64(byte)) &* 0x0000_0100_0000_01b3
        }
        return String(hash, radix: 16)
    }

    /// The strength load of the day that each session begins on, leaving out days without one.
    nonisolated static func strengthLoadByDay(_ sessions: [StrengthEffort.Session]) -> [String: Double] {
        var out: [String: Double] = [:]
        for session in sessions where session.load > 0 { out[GooseDay(of: session.startTs).iso, default: 0] += session.load }
        return out
    }

    /// Which max-HR override each day was — and stays — scored with: the newest entry dated at or
    /// before that day, or `fallback` when none is.
    ///
    /// Max HR used to be one pass-global number, so nudging the Settings stepper re-derived three
    /// weeks. Measured twice in one afternoon on a real device: `hrmax: 203 → 195` (681 s) and then
    /// `hrmax: 195 → 196` (259 s), for two taps. Nothing in the app even triggers a pass on the change
    /// — the stepper only writes the value, and whichever pass runs next pays for it.
    ///
    /// Re-scoring was not WRONG: max HR feeds Effort and, through the z2+ gate, which workouts are
    /// detected at all. It was wrong to apply it BACKWARDS. Max HR is a property of the wearer at a
    /// point in time; last month's nights were lived at last month's value, and re-scoring them against
    /// a number set today rewrites history with information that did not exist then. So a value takes
    /// effect from the day it is set and never moves an earlier day again — which is also what stops
    /// the re-derivation, since an untouched day keeps a matching fingerprint.
    ///
    /// The raw override is stored, not the resolved effective HR (`MaxHeartRate`): the signature component keeps
    /// its exact existing form that way, so seeding an install's history with its current value leaves
    /// every day's signature byte-identical and the changeover costs no re-derivation at all.
    ///
    /// Duplicates on one day resolve to the last given, matching the store's own (deviceId, day, key)
    /// uniqueness — several taps in one day are one entry, not several.
    package nonisolated static func hrmaxByDay(days: [String], journal: [(day: String, value: Int)],
                                       fallback: Int) -> [String: Int] {
        var byDay: [String: Int] = [:]
        for entry in journal { byDay[entry.day] = entry.value }
        let ordered = byDay.sorted { $0.key < $1.key }
        var out: [String: Int] = [:]
        for day in days {
            var resolved = fallback
            for entry in ordered where entry.key <= day { resolved = entry.value }
            out[day] = resolved
        }
        return out
    }
    /// #137: re-score under-sampled manual workouts. A `manual` workout is scored from the live HR
    /// captured during the session; on a 5/MG that stream is sparse, so calories/strain land near zero.
    /// The strap banks its own HR and offloads it on sync , once that denser HR covers the workout's
    /// window, recompute from it. Conservative + idempotent: only `manual` rows that look under-scored
    /// (negligible calories), and only when the recompute is a genuine improvement , so a well-scored
    /// 4.0 workout is never touched and a still-sparse window is a no-op.
    func rescoreManualWorkouts(store: WhoopStore, profile up: UserProfile,
                                       restingByDay: [String: Double],
                                       allowDayReuse: Bool = false,
                                       reusedDays: Set<String> = [],
                                       now: Int = Int(Date().timeIntervalSince1970)) async {
        if !allowDayReuse { manualWorkoutRescoreCache.reset() }
        let cacheGen = postLoopCacheGeneration
        let since = now - 14 * 86_400
        guard let rows = try? await store.workouts(deviceId: deviceId, from: since, to: now, limit: 200)
        else { unfinishedPasses += 1; return }
        // A manual row is eligible when it looks under-scored (negligible kcal, #137) OR it's missing
        // strain (the merged-workout case, where kcal is the SUM of inputs so it never looks under-scored
        // yet Effort stays blank forever). `improves` then accepts a strain-only gain for the latter.
        let eligible = rows.filter { row in
            row.source == "manual"
                && (ManualWorkoutRescore.looksUnderScored(currentKcal: row.energyKcal) || row.strain == nil)
        }
        guard !eligible.isEmpty else {
            if postLoopCacheGeneration == cacheGen {
                manualWorkoutRescoreCache.evaluated = manualWorkoutRescoreCache.evaluated.filter { $0.endTs >= since }
                manualWorkoutRescoreCache.populated = true
            }
            return
        }
        let hrMax = maxHeartRateToday.bpm
        let profileKey = up.cacheKey
        // The ceiling each day's energy model used, so a rescored session is priced on the curve its
        // day was. Days without one take the sport's table MET.
        let peakByDay = await repo.energyPeakMETByDay(
            fromDay: StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(since))),
            toDay: StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval(now))))
        let useCache = allowDayReuse && manualWorkoutRescoreCache.populated && postLoopCacheGeneration == cacheGen
        var workingEvaluated = useCache ? manualWorkoutRescoreCache.evaluated : Set<ManualWorkoutRescoreCacheKey>()
        // Without knowing whose figure a row holds, none is replaced.
        guard let marks = try? await store.workoutEnergySources(deviceId: deviceId, from: since, to: now)
        else { unfinishedPasses += 1; return }
        let wearer = StoreReader.wearer(of: deviceId, in: store, known: repo.sleepAnalysisDeviceIds)
        /// The figures to write, with the cache key of the row before and after it has them.
        var updated: [(workout: WhoopStore.WorkedOutWorkout, before: ManualWorkoutRescoreCacheKey,
                       after: ManualWorkoutRescoreCacheKey)] = []
        for row in eligible {
            let day = GooseDay(of: row.startTs).iso
            // The rate of the workout's own day, as that day's strain has it.
            let restingHR = RestingHeartRate.forDay(day, nights: restingByDay)?.bpm
            let peakMET = EnergyModelRefresh.peakMET(on: day, in: peakByDay)
            let cacheKey = ManualWorkoutRescoreCacheKey(
                startTs: row.startTs, endTs: row.endTs, sport: row.sport,
                distanceMBits: row.distanceM?.bitPattern,
                energyKcalBits: row.energyKcal?.bitPattern, strainBits: row.strain?.bitPattern,
                avgHr: row.avgHr, maxHr: row.maxHr,
                hrMaxBits: hrMax?.bitPattern, restingHRBits: restingHR?.bitPattern,
                peakMETBits: peakMET?.bitPattern, profileCacheKey: profileKey)
            let isCleanDay = useCache && Self.workoutSpansCleanDays(startTs: row.startTs, endTs: row.endTs,
                                                                    reusedDays: reusedDays)
            if isCleanDay && workingEvaluated.contains(cacheKey) {
                currentPassIncrementalStats.manualWorkoutRescoreSkipped += 1
                continue
            }
            currentPassIncrementalStats.manualWorkoutRescoreHrReads += 1
            let key = WorkoutKey(deviceId: deviceId, startTs: row.startTs, sport: row.sport), mark = marks[key]
            guard let trace = try? await WorkoutTrace.read(of: row, key: key, reader: wearer) else {
                // Not read is not done.
                workingEvaluated.remove(cacheKey)
                unfinishedPasses += 1
                continue
            }
            workingEvaluated.insert(cacheKey)
            guard let scored = ManualWorkoutRescore.scored(windowSamples: trace.samples, start: trace.start, end: trace.end,
                                                           profile: up, hrMax: hrMax,
                                                           restingHR: restingHR,
                                                           sport: row.sport,
                                                           distanceM: row.distanceM,
                                                           peakMET: peakMET) else { continue }
            // What the wearer gave stays. So does an energy of which nobody wrote down whose it is, unless it is the #137
            // figure of next to nothing. Such a row still gets its heart rate and its Effort.
            let given = GivenFigures(of: row, mark: mark, recorded: trace.isWhole)
            let mayPrice = !given.energy
                && (mark != nil || ManualWorkoutRescore.looksUnderScored(currentKcal: row.energyKcal))
            let s = mayPrice ? scored : scored.withoutEnergy
            guard ManualWorkoutRescore.improves(s, over: row.energyKcal, currentStrain: row.strain,
                                                allowStrainOnlyFill: true) else { continue }
            // Never lower a summed kcal: only take the recomputed kcal when it genuinely beats the stored
            // value; a strain-only fill (merged row) keeps the existing summed energyKcal.
            let kcalBeatsStored = (s.kcal ?? 0) > (row.energyKcal ?? 0) + ManualWorkoutRescore.improvementMarginKcal
            let energyKcal = kcalBeatsStored ? s.kcal : row.energyKcal
            let strain = given.strain ? row.strain : s.strain ?? row.strain
            // An average the wearer typed keeps no peak beside it, or it would be taken for a measured one.
            // The stored one is of readings that are not here, unless all of them are and are too few.
            let tooFew = trace.isWhole && !trace.isEnough
            let avgHr = given.averageHR ? row.avgHr : s.avgHr ?? (tooFew ? nil : row.avgHr)
            let maxHr = given.averageHR ? nil : s.maxHr ?? (tooFew ? nil : row.maxHr)
            let after = ManualWorkoutRescoreCacheKey(
                startTs: row.startTs, endTs: row.endTs, sport: row.sport,
                distanceMBits: row.distanceM?.bitPattern,
                energyKcalBits: energyKcal?.bitPattern, strainBits: strain?.bitPattern,
                avgHr: avgHr, maxHr: maxHr,
                hrMaxBits: hrMax?.bitPattern, restingHRBits: restingHR?.bitPattern,
                peakMETBits: peakMET?.bitPattern, profileCacheKey: profileKey)
            updated.append((workout: .init(read: row, energyKcal: energyKcal,
                                           energySource: kcalBeatsStored ? s.basis?.mark : nil,
                                           avgHr: avgHr, maxHr: maxHr, strain: strain, withoutZones: tooFew),
                            before: cacheKey, after: after))
        }
        if !updated.isEmpty {
            var kept: [WhoopStore.WorkedOutWorkout] = []
            do { kept = try await store.keepWorkedOut(updated.map(\.workout), deviceId: deviceId) }
            catch {
                host.diagnostic("workout figures not saved: \(error)", domain: .workouts)
                unfinishedPasses += 1
            }
            // Only what is in the store counts as done. Anything else is worked out again by the next pass.
            if kept.count < updated.count { unfinishedPasses += 1 }
            for item in updated {
                if kept.contains(item.workout) { workingEvaluated.insert(item.after) } else { workingEvaluated.remove(item.before) }
            }
        }
        if postLoopCacheGeneration == cacheGen {
            manualWorkoutRescoreCache.evaluated = workingEvaluated.filter { $0.endTs >= since }
            manualWorkoutRescoreCache.populated = true
        }
    }

    /// Incremental wrapper around `repo.fillRecordedWorkoutHeartRate(from:to:)`. On partial dirty passes
    /// (`allowDayReuse == true`) with a warm cache on this retained engine, skips re-reading `hrSamples`
    /// for clean past-day recorded workouts already evaluated at the exact same `maxHR` and resting HR,
    /// and scopes fill calls to dirty/unevaluated clusters only. On a cold cache (fresh engine, e.g.
    /// after `hrMaxOverride` / `age` change) or `allowDayReuse == false`, refills all candidates to guarantee
    /// exact parity with `WorkoutHeartRateFills.fillRecorded`.
    func fillRecordedWorkoutHeartRateIncremental(store: WhoopStore, activeStrapId: String,
                                                         registeredWhoopIds: [String],
                                                         from: Int, to: Int,
                                                         allowDayReuse: Bool,
                                                         reusedDays: Set<String>) async {
        if !allowDayReuse { recordedWorkoutFillCache.reset() }
        let cacheGen = postLoopCacheGeneration
        let maxHRWhole = maxHeartRateToday.wholeBpm
        let profileMaxHRBits = profile.analyticsProfile().maxHR?.bitPattern
        let profileHrMax = profile.hrMax
        let fillReader = StoreReader(store: store, activeDeviceId: activeStrapId,
                                     registeredWhoopIds: registeredWhoopIds + [deviceId])
        let candidateSourceIds = fillReader.sourceIDs(for: .raw).map(\.value)

        func loadCandidates() async -> [WorkoutRow]? {
            var rows: [WorkoutRow] = []
            for id in candidateSourceIds {
                var offset = 0
                while true {
                    guard let page = try? await store.workouts(deviceId: id, from: from, to: to,
                                                               limit: 500, offset: offset) else { return nil }
                    rows += page
                    if page.count < 500 { break }
                    offset += page.count
                }
            }
            return rows.filter {
                WorkoutSource.classify($0.source).isWearerLogged && $0.avgHr == nil && $0.endTs > $0.startTs
            }.sorted { $0.startTs < $1.startTs }
        }

        func restingByDayForCandidates(_ candidates: [WorkoutRow]) async -> [String: Double] {
            guard let first = candidates.first?.startTs, let last = candidates.last?.startTs else { return [:] }
            return await fillReader.restingHrByDay(
                fromDay: GooseDay(of: first).iso,
                toDay: GooseDay(of: last).iso
            )
        }

        if !allowDayReuse {
            currentPassIncrementalStats.recordedFillCalls += 1
            let succeeded = (try? await repo.fillRecordedWorkoutHeartRate(from: from, to: to)) != nil
            if !succeeded { unfinishedPasses += 1 }
            if succeeded, postLoopCacheGeneration == cacheGen, let candidates = await loadCandidates() {
                let ownResting = await restingByDayForCandidates(candidates)
                // What is not read is not remembered: the cache stays empty, and the next pass fills all of them.
                guard let postFills = try? await store.workoutHeartRateFills(
                    deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
                    from: candidates.first?.startTs ?? 0, to: candidates.last?.startTs ?? 0) else { return }
                guard postLoopCacheGeneration == cacheGen else { return }
                var evaluated: [RecordedWorkoutFillCacheKey: Bool] = [:]
                for row in candidates {
                    let startDay = GooseDay(of: row.startTs).iso
                    let resting = WorkoutHeartRateFill.restingHR(on: startDay, own: ownResting, apple: [:])
                    let fillKey = WorkoutKey(deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
                                             startTs: row.startTs, sport: row.sport)
                    let key = RecordedWorkoutFillCacheKey(
                        startTs: row.startTs, endTs: row.endTs, sport: row.sport,
                        maxHRWhole: maxHRWhole, profileMaxHRBits: profileMaxHRBits,
                        profileHrMax: profileHrMax, restingHRBits: resting?.bitPattern)
                    evaluated[key] = (postFills[fillKey] != nil)
                }
                recordedWorkoutFillCache.evaluated = evaluated
                recordedWorkoutFillCache.populated = true
            }
            return
        }

        guard let candidates = await loadCandidates() else {
            // Which workouts are done is not known now, so the next pass looks at all of them.
            recordedWorkoutFillCache.reset()
            currentPassIncrementalStats.recordedFillCalls += 1
            if (try? await repo.fillRecordedWorkoutHeartRate(from: from, to: to)) == nil { unfinishedPasses += 1 }
            return
        }
        guard let minStart = candidates.first?.startTs, let maxStart = candidates.last?.startTs else {
            currentPassIncrementalStats.recordedFillSkippedClean += 1
            if postLoopCacheGeneration == cacheGen {
                recordedWorkoutFillCache.evaluated.removeAll()
                recordedWorkoutFillCache.populated = true
            }
            return
        }
        let ownResting = await restingByDayForCandidates(candidates)
        let existingFills = (try? await store.workoutHeartRateFills(
            deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
            from: minStart, to: maxStart)) ?? [:]
        let useCache = recordedWorkoutFillCache.populated && postLoopCacheGeneration == cacheGen
        var workingEvaluated = useCache ? recordedWorkoutFillCache.evaluated : [:]

        var clusters: [(lo: Int, hi: Int, rows: [(row: WorkoutRow, key: RecordedWorkoutFillCacheKey)])] = []
        var activeCluster: (lo: Int, hi: Int, rows: [(row: WorkoutRow, key: RecordedWorkoutFillCacheKey)])?
        for row in candidates {
            let startDay = GooseDay(of: row.startTs).iso
            let isCleanDay = useCache && Self.workoutSpansCleanDays(startTs: row.startTs, endTs: row.endTs,
                                                                    reusedDays: reusedDays)
            let fillKey = WorkoutKey(deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
                                     startTs: row.startTs, sport: row.sport)
            let existingFill = existingFills[fillKey]
            let currentResting = WorkoutHeartRateFill.restingHR(on: startDay, own: ownResting, apple: [:])
            let cacheKey = RecordedWorkoutFillCacheKey(
                startTs: row.startTs, endTs: row.endTs, sport: row.sport,
                maxHRWhole: maxHRWhole, profileMaxHRBits: profileMaxHRBits,
                profileHrMax: profileHrMax, restingHRBits: currentResting?.bitPattern)
            let cachedHadFill = workingEvaluated[cacheKey]
            let persistedMatches: Bool
            if let expectedHadFill = cachedHadFill {
                if expectedHadFill {
                    persistedMatches = existingFill != nil && existingFill?.restingHrUsed == currentResting
                } else {
                    persistedMatches = existingFill == nil
                }
            } else {
                persistedMatches = false
            }
            if isCleanDay && persistedMatches {
                currentPassIncrementalStats.recordedFillSkippedClean += 1
                if let current = activeCluster {
                    clusters.append(current)
                    activeCluster = nil
                }
                continue
            }
            if var current = activeCluster {
                current.hi = max(current.hi, row.startTs)
                current.rows.append((row, cacheKey))
                activeCluster = current
            } else {
                activeCluster = (lo: row.startTs, hi: row.startTs, rows: [(row, cacheKey)])
            }
        }
        if let current = activeCluster { clusters.append(current) }

        for cluster in clusters {
            currentPassIncrementalStats.recordedFillCalls += 1
            if (try? await repo.fillRecordedWorkoutHeartRate(from: cluster.lo, to: cluster.hi)) != nil,
               let updatedFills = try? await store.workoutHeartRateFills(
                   deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
                   from: cluster.lo, to: cluster.hi) {
                for item in cluster.rows {
                    let fillKey = WorkoutKey(deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace,
                                             startTs: item.row.startTs, sport: item.row.sport)
                    workingEvaluated[item.key] = (updatedFills[fillKey] != nil)
                }
            } else {
                // Filled again by the next pass, also when an older fill still looks right.
                for item in cluster.rows { workingEvaluated[item.key] = nil }
                unfinishedPasses += 1
            }
        }
        if postLoopCacheGeneration == cacheGen {
            recordedWorkoutFillCache.evaluated = workingEvaluated.filter { $0.key.endTs >= from }
            recordedWorkoutFillCache.populated = true
        }
    }
}
