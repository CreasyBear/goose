import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics
import StrandImport

// DailyAnalysis+Healthspan.swift — fork feature (backlog plan HEALTHSPAN_AGE_PLAN, spec S5): the weekly
// healthspan age and Pace of Aging, kept in its own file so the shared analysis pass gains one call only.
//
// Two steps per pass. (1) Zone minutes need raw HR, which the store keeps for about five weeks, so they are
// banked per day for the pass window (on the first run, for every day the raw HR still covers). (2) Every weekly row is re-derived from banked and permanent per-day
// values (daily rows, sleep sessions, workouts, series), so a row can never go stale. Weeks follow the
// Fitness Age convention: keyed to the Saturday on or before, refining until the week ends.


extension DailyAnalysis {

    package nonisolated static let healthspanAgeKey = "healthspan_age"
    package nonisolated static let healthspanPaceKey = "healthspan_pace"
    package nonisolated static let healthspanCoveredDaysKey = "healthspan_covered_days"
    package nonisolated static let healthspanZone13Key = "hs_zone13_min"
    package nonisolated static let healthspanZone45Key = "hs_zone45_min"
    /// Training VO₂max days AI-21 banked before the estimator moved to Training Load's; AI-22 deletes them.
    package nonisolated static let healthspanLegacyTrainingVO2Key = "hs_vo2_training"
    /// Which `HealthspanVO2.Source` a week's VO₂max came from.
    package nonisolated static let healthspanVO2SourceKey = "hs_vo2_source"
    /// The window input behind a week's age, so the card's breakdown is computed from the same numbers.
    package nonisolated static func healthspanInputKey(_ c: HealthspanEngine.Component) -> String { "hs_in_" + c.rawValue }
    /// The last-30-days input behind a week's pace, for the detail screen's second marker.
    package nonisolated static func healthspanRecentInputKey(_ c: HealthspanEngine.Component) -> String {
        "hs_in30_" + c.rawValue
    }
    /// What a week's input stands on (`HealthspanBasis.counts`; for VO₂max, its readings), since AI-23.
    package nonisolated static func healthspanCountKey(_ c: HealthspanEngine.Component) -> String { "hs_n_" + c.rawValue }
    /// The day of the newest VO₂max reading behind a week, as `HealthspanBasis.dayNumber`.
    package nonisolated static let healthspanVO2DayKey = "hs_vo2_day"
    /// The least VO₂max the week's long walks and runs allow (`HealthspanVO2.enduranceFloor`), since AI-26. A
    /// plausibility bound shown beside the measure, never its value.
    package nonisolated static let healthspanVO2FloorKey = "hs_vo2_floor"
    /// The day of the body-fat reading behind a week's lean mass, as `HealthspanBasis.dayNumber`.
    package nonisolated static let healthspanBodyFatDayKey = "hs_fat_day"
    /// For the current week only, when it has no age: its nights of sleep data and the core measures it lacks
    /// (`HealthspanWindow.Gap`), since AI-29, so the screen says what is missing.
    package nonisolated static let healthspanGapNightsKey = "hs_gap_nights"
    package nonisolated static let healthspanGapMissingKey = "hs_gap_missing"

    /// Every key a weekly row writes, so a rewrite can clear what a week no longer has.
    package nonisolated static var healthspanWeeklyKeys: [String] {
        [healthspanAgeKey, healthspanPaceKey, healthspanCoveredDaysKey, healthspanVO2SourceKey, healthspanVO2DayKey,
         healthspanBodyFatDayKey, healthspanVO2FloorKey, healthspanGapNightsKey, healthspanGapMissingKey]
            + HealthspanEngine.Component.allCases.flatMap {
                [healthspanInputKey($0), healthspanRecentInputKey($0), healthspanCountKey($0)]
            }
    }

    /// Banks zone minutes for `[oldestDay, newestDay]`, then rewrites the weekly rows of the weeks that window
    /// touches. On the first run (no stored week) it banks every day the band's raw heart rate still covers
    /// (`HealthspanWindow.rawRetentionDays`) and writes every week back to the first sleep data. Writes nothing
    /// for a profile sex without targets, and nothing at all when a read fails: a failed read is
    /// not an empty history, and replacing the weeks with it would erase them.
    ///
    /// `manualVO2max` is the value the wearer entered with its day; `longSessions` the walks and runs of an hour
    /// or more with their oxygen cost, for the endurance floor (`Repository.agelessLongSessions`); `bodyFat` every
    /// body-fat reading, entered or from Apple Health. Since AI-26 no estimate from walks or runs is a VO₂max source.
    /// `steps` is the day's count from the app's one step resolver (`Repository.resolvedSteps`: the strap's count,
    /// then the phone's, then the estimate from motion), since AI-29; a day missing from it falls back to the
    /// strap's own daily row.
    /// In-memory memoization for immutable past-day Healthspan HR zone-minute summaries on a retained
    /// `DailyAnalysis` instance. Invalidated on `allowDayReuse == false`, cache reset, or when a day is
    /// not in `reusedDays` (dirty) or any input (`restingHR`, `maxHR`, clipped workout spans) moves.
    struct HealthspanZoneCacheKey: Hashable, Sendable {
        struct Span: Hashable, Sendable {
            let start: Int
            let end: Int
        }
        let strapId: String
        let day: String
        let tzOffset: Int
        let restingHRBits: UInt64
        let maxHRBits: UInt64
        let spans: [Span]
    }

    struct HealthspanZoneSourceRevision: Hashable, Sendable {
        let sourceId: String
        let inputRevision: Int
        let deviceRevision: Int
    }

    struct HealthspanZoneCacheEntry: Sendable {
        let key: HealthspanZoneCacheKey
        let revisions: [HealthspanZoneSourceRevision]?
        let hasHR: Bool
        let zone13: Double
        let zone45: Double
    }

    struct HealthspanZoneCache: Sendable {
        var computedId: String = ""
        var populated = false
        var byDay: [String: HealthspanZoneCacheEntry] = [:]

        mutating func reset(computedId: String = "") {
            self.computedId = computedId
            self.populated = false
            self.byDay.removeAll()
        }
    }

    /// Memoizes `bodyMetrics(days: 4_000).series("body_fat")` across steady-state passes on a retained
    /// `DailyAnalysis` instance, guarded by a lightweight indexed fingerprint over `labMarker` + `metricSeries`.
    struct HealthspanBodyFatCache: Sendable {
        var deviceId: String = ""
        var newestDay: String = ""
        var fingerprint: String = ""
        var populated = false
        var readings: [(day: String, value: Double)] = []

        mutating func reset() {
            deviceId = ""
            newestDay = ""
            fingerprint = ""
            populated = false
            readings = []
        }
    }

    /// Exact order-sensitive fingerprint of all `body_fat` rows feeding `BodyMetricsReader.read(...).series("body_fat")`.
    /// Queries only `body_fat` rows in `labMarker` and `metricSeries` (avoiding `WeightSeries` and unrelated markers)
    /// and hashes every row in deterministic order so any interior date, timestamp, value, or source edit invalidates
    /// the cache with zero aggregate collisions.
    private nonisolated static func bodyFatStoreFingerprint(store: WhoopStore, activeDeviceId: String) async -> String? {
        guard let snapshot = try? await store.bodyFatRowsForFingerprint(
            categoryRawValue: LabMarkerCategory.bodyMeasurement.rawValue,
            activeDeviceId: activeDeviceId,
            healthStores: BodyMetricsReader.healthStores
        ) else { return nil }
        var parts: [String] = []
        parts.reserveCapacity(snapshot.labMarkers.count + snapshot.metricSeries.count + 2)
        parts.append("lm:\(snapshot.labMarkers.count)")
        for r in snapshot.labMarkers {
            parts.append("\(r.id)|\(r.deviceId)|\(r.day)|\(r.takenAt)|\(r.value.bitPattern)|\(r.source)")
        }
        parts.append("ms:\(snapshot.metricSeries.count)")
        for r in snapshot.metricSeries {
            parts.append("\(r.day)|\(r.value.bitPattern)")
        }
        return ChargeModelHash.sha256Hex(parts.joined(separator: "\n"))
    }

    func cachedHealthspanBodyFat(store: WhoopStore, allowDayReuse: Bool,
                                 newestDay: String) async -> [(day: String, value: Double)] {
        if !allowDayReuse { healthspanBodyFatCache.reset() }
        let cacheGen = postLoopCacheGeneration
        let fp = await Self.bodyFatStoreFingerprint(store: store, activeDeviceId: deviceId)
        if allowDayReuse, let fp, healthspanBodyFatCache.populated,
           postLoopCacheGeneration == cacheGen,
           healthspanBodyFatCache.deviceId == deviceId,
           healthspanBodyFatCache.newestDay == newestDay,
           healthspanBodyFatCache.fingerprint == fp {
            currentPassIncrementalStats.healthspanBodyMetricsCacheHits += 1
            return healthspanBodyFatCache.readings
        }
        currentPassIncrementalStats.healthspanBodyMetricsReads += 1
        let readings = await repo.bodyMetrics(days: 4_000).series("body_fat").map { (day: $0.day, value: $0.value) }
        if let fp, postLoopCacheGeneration == cacheGen {
            healthspanBodyFatCache = HealthspanBodyFatCache(deviceId: deviceId, newestDay: newestDay,
                                                            fingerprint: fp, populated: true, readings: readings)
        }
        return readings
    }

    /// Incremental Healthspan pass on a retained `DailyAnalysis` instance: reuses memoized immutable
    /// past-day zone-minute summaries for clean days in `reusedDays` when `allowDayReuse == true`.
    func runHealthspanPassIncremental(wearer: StoreReader, computedId: String, age: Int,
                                      sex: String, hrMaxOverride: Int, measuredMaxHR: Double? = nil,
                                      oldestDay: String, newestDay: String, tzOffset: Int,
                                      manualVO2max: (day: String, value: Double)? = nil,
                                      longSessions: [HealthspanVO2.LongSession] = [],
                                      bodyFat: [(day: String, value: Double)] = [],
                                      steps: [String: Double] = [:],
                                      allowDayReuse: Bool, reusedDays: Set<String>) async {
        guard age > 0, let parsedSex = HealthspanEngine.Sex(profileValue: sex) else { return }
        let cacheGen = postLoopCacheGeneration
        let useCache = allowDayReuse && healthspanZoneCache.populated && healthspanZoneCache.computedId == computedId
        var workingCache = useCache ? healthspanZoneCache : HealthspanZoneCache(computedId: computedId)
        var hrReads = 0
        var dayCacheHits = 0
        do {
            try await Self.healthspanPass(wearer: wearer, computedId: computedId, age: age,
                                          sex: parsedSex, hrMaxOverride: hrMaxOverride,
                                          measuredMaxHR: measuredMaxHR, oldestDay: oldestDay,
                                          newestDay: newestDay, tzOffset: tzOffset,
                                          manualVO2max: manualVO2max, longSessions: longSessions,
                                          bodyFat: bodyFat, steps: steps,
                                          useCache: useCache, reusedDays: reusedDays,
                                          zoneCache: &workingCache, hrReads: &hrReads,
                                          dayCacheHits: &dayCacheHits)
            if postLoopCacheGeneration == cacheGen {
                workingCache.populated = true
                healthspanZoneCache = workingCache
            }
            currentPassIncrementalStats.healthspanHrReads += hrReads
            currentPassIncrementalStats.healthspanDayCacheHits += dayCacheHits
        } catch {
            // Leave every stored row as it was; the next pass tries again.
        }
    }

    /// The AI-21/AI-22 rebuild: deletes every AgeLess week and the training VO₂max days AI-21 banked, under the
    /// computed owner of every strap, so the next pass finds no history and rebuilds. Banked zone minutes are kept: their raw
    /// heart rate may be gone.
    package nonisolated static func deleteHealthspanWeeks(store: WhoopStore, deviceId: String) async throws {
        for owner in StoreReader.wearer(of: deviceId, in: store).sourceIDs(for: .computed) {
            for key in healthspanWeeklyKeys + [healthspanLegacyTrainingVO2Key] {
                try await store.deleteMetricSeries(deviceId: owner.value, key: key)
            }
        }
    }

    /// Whether any AgeLess week of the wearer is stored in the last 400 days, by whichever strap; none means the next
    /// pass is a first run.
    nonisolated static func healthspanHasHistory(wearer: StoreReader, newestDay: String) async throws -> Bool {
        !(try await wearer.computedSeriesChecked(key: healthspanAgeKey, from: HealthspanWindow.dayKey(newestDay, plus: -400),
                                                 to: newestDay)).isEmpty
    }

    /// Ordered `(sourceId, inputRevision, deviceRevision)` snapshot across every `rawPhysiologyReadIds` source
    /// `wearer.hrSamplesChecked` reads over the half-open `GooseDay` interval `[dayStart, dayEnd)` (queried
    /// inclusively through `dayEnd - 1`). Returns `nil` when the span or source list is empty or any revision
    /// query fails, forcing a fail-closed recompute.
    private nonisolated static func healthspanZoneRevisions(
        wearer: StoreReader, dayStart: Int, dayEnd: Int
    ) async -> [HealthspanZoneSourceRevision]? {
        guard dayEnd > dayStart else { return nil }
        let sources = wearer.sourceIDs(for: .raw)
        guard !sources.isEmpty else { return nil }
        var revisions: [HealthspanZoneSourceRevision] = []
        revisions.reserveCapacity(sources.count)
        for id in sources {
            guard let rev = try? await wearer.store.analysisInputRevision(
                deviceId: id.value, from: dayStart, to: dayEnd - 1
            ) else {
                return nil
            }
            revisions.append(HealthspanZoneSourceRevision(
                sourceId: id.value,
                inputRevision: rev.inputRevision,
                deviceRevision: rev.deviceRevision
            ))
        }
        return revisions
    }

    /// Reads the days of every strap the wearer has worn, so their age goes on when the strap gets a new id. Writes
    /// under `computedId`.
    private nonisolated static func healthspanPass(wearer: StoreReader, computedId: String, age: Int,
                                                   sex: HealthspanEngine.Sex, hrMaxOverride: Int,
                                                   measuredMaxHR: Double?, oldestDay: String,
                                                   newestDay: String, tzOffset: Int,
                                                   manualVO2max: (day: String, value: Double)?,
                                                   longSessions: [HealthspanVO2.LongSession],
                                                   bodyFat: [(day: String, value: Double)],
                                                   steps: [String: Double],
                                                   useCache: Bool, reusedDays: Set<String>,
                                                   zoneCache: inout HealthspanZoneCache,
                                                   hrReads: inout Int, dayCacheHits: inout Int) async throws {
        let store = wearer.store
        let hasHistory = try await healthspanHasHistory(wearer: wearer, newestDay: newestDay)
        let bankFrom = hasHistory ? oldestDay
            : min(oldestDay, HealthspanWindow.dayKey(newestDay, plus: -(HealthspanWindow.rawRetentionDays - 1)))
        guard let windowBounds = Self.civilWindowBounds(fromDay: bankFrom, toDay: newestDay, offsetSec: tzOffset) else { return }
        let (windowStart, windowEnd) = (windowBounds.lowerBound, windowBounds.upperBound)
        guard let maxHR = MaxHeartRate.resolve(overrideBpm: hrMaxOverride, age: Double(age),
                                               measured: measuredMaxHR).bpm else { return }

        // (1) Bank zone minutes while raw HR exists. A day counts as worn when it has a computed daily row; a
        // worn day whose raw HR is already gone keeps the value banked while it still existed.
        let recentWorkouts = try await healthspanWorkouts(wearer: wearer, from: windowStart - 86_400, to: windowEnd - 1)
        let worn = Set(try await wearer.unionComputedDailyMetricsChecked(from: bankFrom, to: newestDay).map(\.day))
        let sleepHR = Dictionary(try await wearer.computedSeriesChecked(key: "rhr_primary_session",
                                                                        from: bankFrom, to: newestDay)
            .map { ($0.day, $0.value) }, uniquingKeysWith: { a, _ in a })
        let existingZone13: [String: Double]
        let existingZone45: [String: Double]
        if useCache {
            existingZone13 = Dictionary(try await store.metricSeries(deviceId: computedId, key: healthspanZone13Key,
                                                                     from: bankFrom, to: newestDay)
                .map { ($0.day, $0.value) }, uniquingKeysWith: { _, b in b })
            existingZone45 = Dictionary(try await store.metricSeries(deviceId: computedId, key: healthspanZone45Key,
                                                                     from: bankFrom, to: newestDay)
                .map { ($0.day, $0.value) }, uniquingKeysWith: { _, b in b })
        } else {
            existingZone13 = [:]
            existingZone45 = [:]
        }
        var banked: [MetricPoint] = []
        var day = bankFrom
        while day <= newestDay {
            defer { day = HealthspanWindow.dayKey(day, plus: 1) }
            guard worn.contains(day), let restingHR = RestingHeartRate.forDay(day, nights: sleepHR)?.bpm,
                  let span = GooseDay(iso: day)?.span
            else { continue }
            let (dayStart, dayEnd) = (span.lowerBound, span.upperBound)
            let daySpans = recentWorkouts.compactMap { w -> HealthspanZoneCacheKey.Span? in
                guard w.end > dayStart && w.start < dayEnd else { return nil }
                return .init(start: max(w.start, dayStart), end: min(w.end, dayEnd))
            }
            let cacheKey = HealthspanZoneCacheKey(
                strapId: wearer.activeDeviceId, day: day, tzOffset: tzOffset,
                restingHRBits: restingHR.bitPattern, maxHRBits: maxHR.bitPattern, spans: daySpans
            )
            // `reusedDays` witnesses the date's night-scan window, whereas `GooseDay` runs 04:00 to 04:00 across
            // the following early morning. Compare `analysisInputRevision` (input + device) for every ordered
            // `rawPhysiologyReadIds` source over `[dayStart, dayEnd - 1]`, bound to the entry when populated.
            let preReadRevisions = await healthspanZoneRevisions(wearer: wearer, dayStart: dayStart, dayEnd: dayEnd)
            if useCache, reusedDays.contains(day),
               let currentRevisions = preReadRevisions,
               let cached = zoneCache.byDay[day],
               cached.key == cacheKey,
               let cachedRevisions = cached.revisions,
               cachedRevisions == currentRevisions {
                dayCacheHits += 1
                if cached.hasHR,
                   existingZone13[day] != cached.zone13 || existingZone45[day] != cached.zone45 {
                    banked += [MetricPoint(day: day, key: healthspanZone13Key, value: cached.zone13),
                               MetricPoint(day: day, key: healthspanZone45Key, value: cached.zone45)]
                }
                continue
            }
            hrReads += 1
            let hasHR = !(try await wearer.hrSamplesChecked(from: dayStart, to: dayEnd - 1, limit: 1)).isEmpty
            guard hasHR else {
                let postRead = await healthspanZoneRevisions(wearer: wearer, dayStart: dayStart, dayEnd: dayEnd)
                let boundRevisions = (preReadRevisions != nil && postRead == preReadRevisions) ? preReadRevisions : nil
                zoneCache.byDay[day] = HealthspanZoneCacheEntry(
                    key: cacheKey, revisions: boundRevisions, hasHR: false, zone13: 0, zone45: 0)
                continue
            }
            var zone13 = 0.0, zone45 = 0.0, isMeasured = true
            for span in daySpans {
                hrReads += 1
                let hr = try await wearer.hrSamplesChecked(from: span.start, to: span.end - 1, limit: Int.max)
                // An activity that the strap did not see has no zone minutes, which is not none. So the day has no figure.
                guard WorkoutHeartRateFill.hasUsableCoverage(hr, start: span.start, end: span.end),
                      let m = HealthspanEngine.zoneMinutes(hr: hr, restingHR: restingHR, maxHR: maxHR)
                else { isMeasured = false; break }
                zone13 += m.zone13; zone45 += m.zone45
            }
            let postRead = await healthspanZoneRevisions(wearer: wearer, dayStart: dayStart, dayEnd: dayEnd)
            let boundRevisions = (preReadRevisions != nil && postRead == preReadRevisions) ? preReadRevisions : nil
            guard isMeasured else {
                zoneCache.byDay[day] = HealthspanZoneCacheEntry(
                    key: cacheKey, revisions: boundRevisions, hasHR: false, zone13: 0, zone45: 0)
                for key in [healthspanZone13Key, healthspanZone45Key] {
                    try await store.deleteMetricSeriesPoint(deviceId: computedId, day: day, key: key)
                }
                continue
            }
            zoneCache.byDay[day] = HealthspanZoneCacheEntry(
                key: cacheKey, revisions: boundRevisions, hasHR: true, zone13: zone13, zone45: zone45)
            banked += [MetricPoint(day: day, key: healthspanZone13Key, value: zone13),
                       MetricPoint(day: day, key: healthspanZone45Key, value: zone45)]
        }
        zoneCache.byDay = zoneCache.byDay.filter { $0.key >= bankFrom }

        // (2) Weekly rows. First run: every week back to the first computed day; afterwards: the pass window.
        let currentSaturday = saturdayKey(onOrBefore: newestDay)
        var firstSaturday = saturdayKey(onOrBefore: oldestDay)
        if !hasHistory,
           let firstDay = try await wearer.unionComputedDailyMetricsChecked(
               from: HealthspanWindow.dayKey(newestDay, plus: -365), to: newestDay).map(\.day).min() {
            firstSaturday = min(firstSaturday, saturdayKey(onOrBefore: firstDay))
        }
        let readFrom = HealthspanWindow.dayKey(firstSaturday, plus: -(HealthspanWindow.ageWindowDays - 1))
        // Banked first, so the weeks below read today's zone minutes.
        if !banked.isEmpty { _ = try await store.upsertMetricSeries(banked, deviceId: computedId) }
        let days = try await healthspanDays(wearer: wearer, from: readFrom, to: newestDay, tzOffset: tzOffset,
                                            steps: steps)
        let appleVO2 = try await store.metricSeries(deviceId: MetricResolver.appleHealthSource, key: "vo2max",
                                                    from: readFrom, to: newestDay).map { (day: $0.day, value: $0.value) }
        var weekly: [MetricPoint] = []
        var saturday = firstSaturday
        while saturday <= currentSaturday {
            defer { saturday = HealthspanWindow.dayKey(saturday, plus: 7) }
            let end = min(HealthspanWindow.dayKey(saturday, plus: 6), newestDay)
            let vo2 = HealthspanVO2.resolve(manual: manualVO2max, appleHealth: appleVO2, endingOn: end)
            let vo2Floor = HealthspanVO2.enduranceFloor(longSessions, endingOn: end)
            let fat = HealthspanVO2.latestBodyFat(bodyFat, endingOn: end)
            guard let w = HealthspanWindow.weekly(
                days: days, endingOn: end, age: Double(age), sex: sex, vo2max: vo2?.window,
                recentVO2max: vo2?.recent, leanMassPct: fat.map { 100 - $0.value })
            else {
                // Only the current week says why, for the screen that has no age to show.
                if saturday == currentSaturday {
                    let gap = HealthspanWindow.gap(days: days, endingOn: end)
                    weekly += [MetricPoint(day: saturday, key: healthspanGapNightsKey, value: Double(gap.nights)),
                               MetricPoint(day: saturday, key: healthspanGapMissingKey, value: gap.missingMask)]
                }
                continue
            }
            weekly.append(MetricPoint(day: saturday, key: healthspanAgeKey, value: w.result.healthspanAge))
            if let vo2 {
                weekly.append(MetricPoint(day: saturday, key: healthspanVO2SourceKey, value: Double(vo2.source.rawValue)))
                weekly.append(MetricPoint(day: saturday, key: healthspanCountKey(.vo2max), value: Double(vo2.readings)))
                if let d = HealthspanBasis.dayNumber(vo2.latestDay) {
                    weekly.append(MetricPoint(day: saturday, key: healthspanVO2DayKey, value: d))
                }
            }
            if let d = fat.flatMap({ HealthspanBasis.dayNumber($0.day) }) {
                weekly.append(MetricPoint(day: saturday, key: healthspanBodyFatDayKey, value: d))
            }
            if let vo2Floor { weekly.append(MetricPoint(day: saturday, key: healthspanVO2FloorKey, value: vo2Floor)) }
            for (c, n) in w.counts {
                weekly.append(MetricPoint(day: saturday, key: healthspanCountKey(c), value: Double(n)))
            }
            weekly.append(MetricPoint(day: saturday, key: healthspanCoveredDaysKey, value: Double(w.coveredDays)))
            if let pace = w.pace { weekly.append(MetricPoint(day: saturday, key: healthspanPaceKey, value: pace)) }
            for c in HealthspanEngine.Component.allCases {
                if let v = w.inputs.value(c) {
                    weekly.append(MetricPoint(day: saturday, key: healthspanInputKey(c), value: v))
                }
                if let v = w.recentInputs?.value(c) {
                    weekly.append(MetricPoint(day: saturday, key: healthspanRecentInputKey(c), value: v))
                }
            }
        }
        // Every read above succeeded, so replacing the whole span cannot erase weeks on a failed read; a week
        // that lost a measure (or its age) keeps no stale row.
        _ = try await store.replaceMetricSeriesWindow(weekly, deviceId: computedId, keys: healthspanWeeklyKeys,
                                                      from: firstSaturday, to: currentSaturday)
    }

    /// Per-day healthspan values from NOOP's own computed data: daily rows (sleep, steps), the sleep-mean HR,
    /// banked zone minutes, timing consistency from sleep sessions, and strength minutes from workouts. A day is
    /// one the band covered (it has a computed daily row); its steps come from `steps` (the app's step resolver)
    /// where that has the day, so a strap without a step counter still has them.
    nonisolated static func healthspanDays(wearer: StoreReader, from: String, to: String, tzOffset: Int,
                                           steps: [String: Double] = [:]) async throws -> [HealthspanDay] {
        guard let windowBounds = Self.civilWindowBounds(fromDay: from, toDay: to, offsetSec: tzOffset) else { return [] }
        let (fromTs, toTs) = (windowBounds.lowerBound, windowBounds.upperBound)
        func series(_ key: String) async throws -> [String: Double] {
            Dictionary(try await wearer.computedSeriesChecked(key: key, from: from, to: to)
                .map { ($0.day, $0.value) }, uniquingKeysWith: { a, _ in a })
        }
        var byDay: [String: HealthspanDay] = [:]
        func edit(_ day: String, _ f: (inout HealthspanDay) -> Void) {
            var d = byDay[day] ?? HealthspanDay(day: day); f(&d); byDay[day] = d
        }
        for d in try await wearer.unionComputedDailyMetricsChecked(from: from, to: to) {
            edit(d.day) {
                $0.sleepHours = d.totalSleepMin.flatMap { $0 > 0 ? $0 / 60 : nil }
                // The strap does not stand in on a day without a count of the phone, when the wearer chose the phone.
                let own = StepsSource.current == .phone ? nil : d.steps.map(Double.init)
                $0.steps = (steps[d.day] ?? own).flatMap { $0 > 0 ? $0 : nil }
            }
        }
        for (day, v) in try await series("rhr_primary_session") { edit(day) { $0.sleepMeanHR = v } }
        for (day, v) in try await series(healthspanZone13Key) { edit(day) { $0.zone13Min = v } }
        for (day, v) in try await series(healthspanZone45Key) { edit(day) { $0.zone45Min = v } }

        // Consistency for each night: the day's main-night group is the main sleep; naps count too.
        let sessions = StoreReader.dedupBlocks(try await wearer.unionRawSleepBlocksChecked(
            ids: wearer.sourceIDs(for: .computed).map(\.value), from: fromTs - 5 * 86_400, to: toTs - 1, limit: 100_000))
            .map { SleepTimingConsistency.Interval(start: $0.effectiveStartTs, end: $0.endTs) }
        let habitual = try await wearer.habitualMidsleepSecChecked(
            from: toTs - CoreRead.habitualMidsleepWindowDays * 86_400, to: toTs, offsetSec: tzOffset)
        let consistency = SleepTimingConsistency.scoresByDay(sessions: sessions, from: fromTs, to: toTs, offsetSec: tzOffset,
                                                             habitualMidsleepSec: habitual) {
            AnalyticsEngine.dayString($0, offsetSec: tzOffset)
        }
        for (day, c) in consistency { edit(day) { $0.sleepConsistencyPct = c } }

        // Strength minutes and sessions by the day they begin on; overlapping rows from several sources count once.
        var strengthByDay: [String: Double] = [:]
        var sessionsByDay: [String: Int] = [:]
        let workouts = try await healthspanWorkouts(wearer: wearer, from: fromTs, to: toTs, strengthOnly: true)
        for w in workouts {
            let day = GooseDay(of: w.start).iso
            strengthByDay[day, default: 0] += Double(w.end - w.start) / 60
            sessionsByDay[day, default: 0] += 1
        }
        for day in byDay.keys {
            edit(day) { $0.strengthMin = strengthByDay[day] ?? 0; $0.strengthSessions = sessionsByDay[day] ?? 0 }
        }
        return byDay.values.sorted { $0.day < $1.day }
    }

    /// Weekly rows for `--demo-seed`: habits improving week by week, run through the real engine so the card
    /// renders under the demo exactly as it would on a wearer's data. Each week's pace compares its window
    /// with a slightly better last 30 days, as an improving wearer's would. `--demo-ageless-older` seeds the
    /// other story instead: habits slipping, an age above the actual one and a pace above the calendar.
    package nonisolated static func healthspanDemoRows(saturdays: [String],
                                               older: Bool = CommandLine.arguments.contains("--demo-ageless-older"))
        -> [MetricPoint] {
        func inputs(_ t: Double) -> HealthspanEngine.Inputs {
            func lerp(_ a: Double, _ b: Double) -> Double { a + (b - a) * min(1.25, t) }
            if older {
                return HealthspanEngine.Inputs(age: 35, sex: .male, sleepHours: lerp(6.9, 6.0),
                                               sleepConsistencyPct: lerp(62, 45), dailySteps: lerp(6500, 4000),
                                               zone13MinPerWeek: lerp(90, 25), zone45MinPerWeek: lerp(8, 0),
                                               strengthMinPerWeek: lerp(30, 0), vo2max: lerp(40, 35),
                                               restingHR: lerp(62, 71), leanMassPct: lerp(74, 70))
            }
            return HealthspanEngine.Inputs(age: 35, sex: .male, sleepHours: lerp(6.8, 7.4),
                                           sleepConsistencyPct: lerp(60, 76), dailySteps: lerp(6800, 9400),
                                           zone13MinPerWeek: lerp(70, 170), zone45MinPerWeek: lerp(3, 18),
                                           strengthMinPerWeek: lerp(15, 55), vo2max: lerp(44, 50),
                                           restingHR: lerp(63, 57), leanMassPct: lerp(76, 79))
        }
        var out: [MetricPoint] = []
        let last = Double(max(1, saturdays.count - 1))
        for (i, day) in saturdays.enumerated() {
            let window = inputs(Double(i) / last), recent = inputs((Double(i) + 2) / last)
            guard let r = HealthspanEngine.compute(window) else { continue }
            out.append(MetricPoint(day: day, key: healthspanAgeKey, value: r.healthspanAge))
            out.append(MetricPoint(day: day, key: healthspanVO2SourceKey,
                                   value: Double(HealthspanVO2.Source.appleHealth.rawValue)))
            let covered = min(182, 30 + 7 * i)
            out.append(MetricPoint(day: day, key: healthspanCoveredDaysKey, value: Double(covered)))
            // The basis lines: nearly every night worn, a few step-less days, a month of zone minutes at most, one
            // strength session a week, a walk or run every five days and a body-fat reading a month back.
            let counts: [HealthspanEngine.Component: Int] = [
                .sleepDuration: covered - covered / 20, .sleepConsistency: covered - covered / 12,
                .dailySteps: covered - covered / 10, .restingHR: covered - covered / 20,
                .zone13: min(covered, 35), .zone45: min(covered, 35), .strength: covered / 7, .vo2max: covered / 5]
            for (c, n) in counts { out.append(MetricPoint(day: day, key: healthspanCountKey(c), value: Double(n))) }
            for (key, back) in [(healthspanVO2DayKey, 3), (healthspanBodyFatDayKey, 30)] {
                if let d = HealthspanBasis.dayNumber(HealthspanWindow.dayKey(day, plus: -back)) {
                    out.append(MetricPoint(day: day, key: key, value: d))
                }
            }
            if let pace = HealthspanEngine.paceOfAging(window: window, last30Days: recent) {
                out.append(MetricPoint(day: day, key: healthspanPaceKey, value: pace))
            }
            for c in HealthspanEngine.Component.allCases {
                if let v = window.value(c) { out.append(MetricPoint(day: day, key: healthspanInputKey(c), value: v)) }
                if let v = recent.value(c) { out.append(MetricPoint(day: day, key: healthspanRecentInputKey(c), value: v)) }
            }
        }
        return out
    }

    /// Workouts from every source the Workouts list reads (`StoreReader.workoutNamespaces`), merged into non-overlapping intervals so a session logged twice counts once.
    nonisolated static func healthspanWorkouts(wearer: StoreReader, from: Int, to: Int,
                                               strengthOnly: Bool = false) async throws -> [(start: Int, end: Int)] {
        var rows: [WorkoutRow] = []
        for source in StoreReader.workoutNamespaces(rawIds: wearer.sourceIDs(for: .raw).map(\.value)) {
            rows += try await wearer.store.workouts(deviceId: source, from: from, to: to, limit: 100_000)
        }
        let intervals = rows
            .filter { $0.endTs > $0.startTs && (!strengthOnly || HealthspanWindow.countsAsStrength(storedName: $0.sport)) }
            .map { (start: $0.startTs, end: $0.endTs) }
            .sorted { $0.start < $1.start }
        var merged: [(start: Int, end: Int)] = []
        for i in intervals {
            if let last = merged.last, i.start <= last.end {
                merged[merged.count - 1].end = max(last.end, i.end)
            } else {
                merged.append(i)
            }
        }
        return merged
    }
}
