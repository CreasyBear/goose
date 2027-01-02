import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

package enum ReadScope: Sendable { case imported, raw, computed }

package enum SourceIDError: Error, Sendable, Equatable {
    case empty
    case invalidCharacters
}

package struct SourceID: Hashable, Sendable {
    package let value: String

    package init(validating value: String) throws {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw SourceIDError.empty }
        guard trimmed == value,
              !trimmed.utf8.contains(where: { $0 < 0x20 || $0 == 0x7F }) else {
            throw SourceIDError.invalidCharacters
        }
        self.value = trimmed
    }
}

/// Reads over the union of source ids one wearer's history lives under (Android plan B3 step 4, moved from
/// `Repository`). The active strap comes first so its live, measured rows win a day; every other registered
/// WHOOP follows in registry order; the canonical import namespace ("my-whoop") is the final fallback. A
/// single-device install reads one id and gets exactly the rows it always did.
///
/// The app keeps the registry snapshot (`Repository.registeredWhoopIds`) and builds one of these per read.
public struct StoreReader: Sendable {
    public let store: WhoopStore
    /// The strap the app is connected to now.
    public let activeDeviceId: String
    /// Every registered WHOOP, in registry order.
    public let registeredWhoopIds: [String]

    public init(store: WhoopStore, activeDeviceId: String, registeredWhoopIds: [String]) {
        self.store = store
        self.activeDeviceId = activeDeviceId
        self.registeredWhoopIds = registeredWhoopIds
    }

    /// The person who wears `deviceId`, with every strap they have worn (`CoreAnalysis.resolvedRegisteredWhoopIds`).
    /// `known` are the straps the caller was told of beside the registry's.
    static func wearer(of deviceId: String, in store: WhoopStore, known: [String] = []) -> StoreReader {
        StoreReader(store: store, activeDeviceId: deviceId, registeredWhoopIds: CoreAnalysis.resolvedRegisteredWhoopIds(
            store: store, activeDeviceId: deviceId, provided: known))
    }

    /// Source rows in dashboard precedence order. Keep device identity through metric resolution.
    public func dashboardDailySources(from: String, to: String) async throws -> [(id: String, rows: [DailyMetric])] {
        let computedIds = sourceIDs(for: .computed).map(\.value)
        let importedIds = sourceIDs(for: .imported).map(\.value)
        let known = computedIds + importedIds + [WorkoutSource.appleHealthSource]
        let others = try await store.distinctDailyMetricDeviceIds()
        var seen = Set<String>()
        var sources: [(id: String, rows: [DailyMetric])] = []
        for id in known + others where seen.insert(id).inserted {
            sources.append((id: id, rows: try await store.dailyMetrics(deviceId: id, from: from, to: to)))
        }
        let computedSet = Set(computedIds)
        let importedSet = Set(importedIds)
        let superseded = try await supersededHrOnlySleepDays(
            from: from, to: to,
            imported: sources.filter { importedSet.contains($0.id) }.flatMap(\.rows),
            computed: sources.filter { computedSet.contains($0.id) }.flatMap(\.rows))
        guard !superseded.isEmpty else { return sources }
        return sources.map { source in
            guard computedSet.contains(source.id) else { return source }
            return (id: source.id, rows: source.rows.map {
                $0.sleepHrOnly == true && superseded.contains($0.day) ? $0.clearingSleepFields() : $0
            })
        }
    }

    /// Days in `[from, to]` where an unedited computed night was staged from heart rate alone (`sleepHrOnly == true`)
    /// while the same wearer's imported daily row already records measured sleep (`totalSleepMin > 0`) that has not been
    /// dismissed. On those days, an HR-only fallback (e.g. calm daytime heart rate on a totals-only imported day) does not
    /// supersede the wearer's imported sleep or Rest score; legitimate HR-only nights without an import, real staged sleep,
    /// user-edited nights, and dismissed nights remain untouched.
    func supersededHrOnlySleepDays(from: String, to: String,
                                   imported: [DailyMetric]? = nil,
                                   computed: [DailyMetric]? = nil) async throws -> Set<String> {
        let importedRows: [DailyMetric]
        if let imported { importedRows = imported }
        else { importedRows = try await unionDailyMetricsChecked(from: from, to: to) }
        let importedSleepDays = Set(importedRows.filter { ($0.totalSleepMin ?? 0) > 0 && $0.sleepHrOnly != true }.map(\.day))
        guard !importedSleepDays.isEmpty else { return [] }
        let computedRows: [DailyMetric]
        if let computed { computedRows = computed }
        else { computedRows = try await unionComputedDailyMetricsChecked(from: from, to: to) }
        let hrOnlyDays = Set(computedRows.filter { $0.sleepHrOnly == true }.map(\.day)).intersection(importedSleepDays)
        guard !hrOnlyDays.isEmpty else { return [] }
        let lo = (HostTimeZone.startOfDayEpoch(forDayKey: from) ?? 0) - 86_400
        let hi = (HostTimeZone.startOfDayEpoch(forDayKey: to) ?? Int(Date().timeIntervalSince1970)) + 2 * 86_400
        let editedDays = Self.userEditedDays(try await allSleepSessionsChecked(from: lo, to: hi))
        let importedIds = Set(sourceIDs(for: .imported).map(\.value))
        let dismissedImportDays = try await store.withSleepUndoRead { ctx -> Set<String> in
            var days = Set<String>()
            for id in importedIds {
                for span in try SleepAnalysisInputs.laneSleepDismissals(ctx: ctx, owner: id, includeCanonicalDismissals: false)
                where span.end >= lo && span.start <= hi {
                    days.insert(Self.sleepEndDayKey(span.end))
                }
            }
            return days
        }
        return hrOnlyDays.subtracting(editedDays).subtracting(dismissedImportDays)
    }

    public struct RrRead: Sendable {
        public let intervals: [RRInterval]
        public let sources: [RrSourceRead]
        public var truncated: Bool { sources.contains(where: \.truncated) }
    }

    /// Complete, half-open read for interactive playback. The locked scoring path uses rrIntervals.
    public func rrWithProvenance(from: Int, to: Int, pageSize: Int = 4096, maxRowsPerSource: Int? = nil) async -> RrRead {
        let activeWhoop5 = (try? await store.isWhoop5RRSource(deviceId: activeDeviceId)) == true
        var sources: [RrSourceRead] = []
        for id in sourceIDs(for: .raw) {
            sources.append(await store.rrWithProvenance(deviceId: id.value, from: from, to: to, pageSize: pageSize,
                                                        maxRows: maxRowsPerSource,
                                                        unlabelledAliasOfWhoop5: activeWhoop5 && id.value == MetricResolver.whoopSource))
        }
        let lists = sources.map(\.intervals)
        return RrRead(intervals: lists.count == 1 ? lists[0] : Self.mergeRRByIdentity(lists), sources: sources)
    }

    private static func normalizedPhysicalSourceID(_ raw: String) -> SourceID? {
        var trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while trimmed.hasSuffix("-noop"), trimmed.count > 5 {
            trimmed.removeLast(5)
        }
        return try? SourceID(validating: trimmed)
    }

    /// Single typed source-ID resolver (`DC-OWN-045`):
    /// - `.imported`: distinct active strap first, then canonical `"my-whoop"`.
    /// - `.raw`: distinct active strap first, other registered WHOOP straps in stable registry order, canonical `"my-whoop"` last.
    /// - `.computed`: `.raw` order mapped with exactly one `"-noop"` suffix.
    package static func resolveSourceIDs(for scope: ReadScope,
                                         activeDeviceId: String,
                                         registeredWhoopIds: [String]) -> [SourceID] {
        guard let canonical = try? SourceID(validating: MetricResolver.whoopSource) else { return [] }
        var ordered: [SourceID] = []
        var seen = Set<SourceID>()
        func appendUnique(_ candidate: SourceID?) {
            guard let candidate, seen.insert(candidate).inserted else { return }
            ordered.append(candidate)
        }

        switch scope {
        case .imported:
            appendUnique(normalizedPhysicalSourceID(activeDeviceId))
            appendUnique(canonical)
            return ordered
        case .raw:
            appendUnique(normalizedPhysicalSourceID(activeDeviceId))
            for id in registeredWhoopIds {
                guard let candidate = normalizedPhysicalSourceID(id), candidate != canonical else { continue }
                appendUnique(candidate)
            }
            appendUnique(canonical)
            return ordered
        case .computed:
            return resolveSourceIDs(for: .raw, activeDeviceId: activeDeviceId, registeredWhoopIds: registeredWhoopIds)
                .compactMap { try? SourceID(validating: $0.value + "-noop") }
        }
    }

    package func sourceIDs(for scope: ReadScope) -> [SourceID] {
        Self.resolveSourceIDs(for: scope, activeDeviceId: activeDeviceId, registeredWhoopIds: registeredWhoopIds)
    }

    /// The distinct IMPORTED/MEASURED source ids to union for a dashboard read: the active strap (live raw,
    /// #814) and the canonical imported id. Active strap FIRST so per-day dedup lets the measured/live row
    /// win over the imported one. Deduped, so a single-device install (active id == canonical) reads one id.
    public static func importedReadIds(activeDeviceId: String) -> [String] {
        resolveSourceIDs(for: .imported, activeDeviceId: activeDeviceId, registeredWhoopIds: []).map(\.value)
    }
    /// `yyyy-MM-dd` in the device's local zone, matching how `DailyMetric.day` is stored.
    public static func localDayKey(_ date: Date) -> String { HostTimeZone.dayKey(for: date) }

    /// `yyyy-MM-dd` on the Gregorian calendar in `timeZone`, matching how `DailyMetric.day` is stored.
    public static func localDayKey(_ date: Date, timeZone: TimeZone) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let components = calendar.dateComponents([.year, .month, .day], from: date)
        if let year = components.year, let month = components.month, let day = components.day {
            return String(format: "%04d-%02d-%02d", year, month, day)
        }
        let ts = Int(floor(date.timeIntervalSince1970))
        return AnalyticsEngine.dayString(ts, offsetSec: timeZone.secondsFromGMT(for: date))
    }

    public var importedReadIds: [String] { sourceIDs(for: .imported).map(\.value) }
    /// The distinct COMPUTED ("-noop") source ids to union: the sibling of every strap of the wearer, the active one
    /// first, the canonical one last. What is worked out from the nights belongs to the wearer. So a strap that gets a
    /// new id, and a second strap, go on with the baselines, the usual ranges, the sleep debt and the load there are.
    public var computedReadIds: [String] {
        sourceIDs(for: .computed).map(\.value)
    }
    /// Raw physiological streams are a worn timeline, not a property of whichever strap is active now:
    /// every registered physical WHOOP, active first, the canonical import namespace last. Archived devices
    /// remain, since archive means "stop connecting, keep data".
    public var rawPhysiologyReadIds: [String] {
        sourceIDs(for: .raw).map(\.value)
    }

    /// The subset of [workoutNamespaces] a DELETE may touch: the strap namespaces only.
    ///
    /// Imported history is read-only, and that is enforced everywhere else: the row menu offers only
    /// "Duplicate as manual…" for an imported row, `bulkDeleteWorkouts` skips those classes outright, and
    /// `mergeWorkouts` refuses them with "never rewrite imported history". A delete that swept the import
    /// namespaces would reach underneath all three guards and destroy a wearer's imported Apple Health,
    /// Hevy/Liftosaur or FIT/GPX/TCX row, which nothing in the UI ever offers to remove.
    ///
    /// That a cross-source twin is COLLAPSED into one row at display time does not license deleting the
    /// imported half of the pair: the dedup is a presentation decision, and the surviving import is
    /// exactly the history this repository promises not to rewrite.
    ///
    /// A `.manual` row, the only class the delete button is offered for, is written under a strap id, so
    /// this set is what a delete actually needs.
    public static func deletableWorkoutNamespaces(rawIds: [String]) -> [String] {
        let bases = rawIds.compactMap(normalizedPhysicalSourceID)
        var ordered: [String] = []
        var seen = Set<String>()
        for id in bases.map(\.value) + bases.map({ $0.value + "-noop" }) where seen.insert(id).inserted {
            ordered.append(id)
        }
        return ordered
    }

    /// Every namespace the Workouts list reads a row out of, in read order, duplicates collapsed.
    ///
    /// Why this exists: the list unions many device ids while `deleteWorkout` deleted from exactly ONE,
    /// the active strap. A row banked under any other namespace (a retained strap, a computed `-noop`
    /// sibling, Apple Health, Health Connect, an imported lifting session or activity file) was therefore VISIBLE BUT
    /// UNDELETABLE: the delete reported nothing, the reload re-read the row from the namespace the delete
    /// never touched, and it came straight back. Reported as workouts that ignore the delete button
    /// (#2278).
    ///
    /// Deriving both sides from one function is the point. Spelling the union out twice is what let them
    /// disagree, and a future namespace added to the read alone would reintroduce exactly this bug.
    public static func workoutNamespaces(rawIds: [String]) -> [String] {
        deletableWorkoutNamespaces(rawIds: rawIds)
            + [WorkoutSource.appleHealthSource, "lifting", WorkoutSource.hevySource, "activity-file",
               WorkoutSource.ouraSource, WorkoutSource.healthConnectSource]
    }

    /// Daily-metric rows across the imported union for a day range, DEDUPED per day with the ACTIVE STRAP
    /// winning over the canonical import (a live/measured row beats an imported one for the same day). The
    /// single returned row per day feeds the existing imported-vs-computed `mergeDaily` unchanged.
    public func unionDailyMetrics(from: String, to: String) async -> [DailyMetric] {
        (try? await unionDailyMetricsChecked(from: from, to: to)) ?? []
    }

    /// `unionDailyMetrics`, throwing when a row could not be read, so a failed read is never an empty history.
    public func unionDailyMetricsChecked(from: String, to: String) async throws -> [DailyMetric] {
        try await union(of: sourceIDs(for: .imported), from: from, to: to)
    }

    /// Daily rows of `ids`, one per day. The first id claims each column and the next ones fill its gaps.
    private func union(of ids: [SourceID], from: String, to: String) async throws -> [DailyMetric] {
        var byDay: [String: DailyMetric] = [:]
        for id in ids {
            for m in try await store.dailyMetrics(deviceId: id.value, from: from, to: to) {
                byDay[m.day] = byDay[m.day].map { Self.coalesceDay($0, m) } ?? m
            }
        }
        return byDay.values.sorted { $0.day < $1.day }
    }

    /// Computed ("-noop") daily-metric rows of every strap (`computedReadIds`), DEDUPED per day: the active strap's
    /// own claim each column and the others fill its gaps.
    public func unionComputedDailyMetrics(from: String, to: String) async -> [DailyMetric] {
        (try? await unionComputedDailyMetricsChecked(from: from, to: to)) ?? []
    }

    /// `unionComputedDailyMetrics`, throwing when a row could not be read.
    public func unionComputedDailyMetricsChecked(from: String, to: String) async throws -> [DailyMetric] {
        try await union(of: sourceIDs(for: .computed), from: from, to: to)
    }

    /// The values of `key` the core worked out itself, one per day, from every strap (`computedReadIds`). The active
    /// strap's own goes first. Throws when a strap could not be read.
    public func computedSeriesChecked(key: String, from: String, to: String) async throws -> [MetricPoint] {
        var byDay: [String: MetricPoint] = [:]
        for id in sourceIDs(for: .computed) {
            for point in try await store.metricSeries(deviceId: id.value, key: key, from: from, to: to) where byDay[point.day] == nil {
                byDay[point.day] = point
            }
        }
        return byDay.values.sorted { $0.day < $1.day }
    }

    /// metricSeries points across the imported union for a key + day range, DEDUPED per day with the active
    /// strap winning (same precedence as `unionDailyMetrics`).
    public func unionMetricSeries(key: String, from: String, to: String) async -> [MetricPoint] {
        var byDay: [String: MetricPoint] = [:]
        for id in sourceIDs(for: .imported) {
            for p in (try? await store.metricSeries(deviceId: id.value, key: key, from: from, to: to)) ?? [] where byDay[p.day] == nil {
                byDay[p.day] = p
            }
        }
        return byDay.values.sorted { $0.day < $1.day }
    }

    /// Daily series for any metric key from a given source. When `source` is the canonical WHOOP id, the active
    /// strap is unioned in so a series stored under a re-added strap's id still surfaces beside the canonical
    /// history (deduped per day, active strap wins); other sources read verbatim. A wake-day in
    /// `suppressedSleepWakeDays` (an explicit sleep deletion) hides its sleep values.
    public func series(key: String, source: String, from: String, to: String,
                       suppressedSleepWakeDays: Set<String>) async -> [(day: String, value: Double)] {
        let pts: [MetricPoint]
        if sourceIDs(for: .imported).contains(where: { $0.value == source }) {
            pts = await unionMetricSeries(key: key, from: from, to: to)
        } else {
            pts = (try? await store.metricSeries(deviceId: source, key: key, from: from, to: to)) ?? []
        }
        let suppressed = MetricResolver.isSleepDayMetricKey(key) ? suppressedSleepWakeDays : Set<String>()
        return pts.filter { !suppressed.contains($0.day) }.map { ($0.day, $0.value) }
    }

    /// Sleep sessions across every registered WHOOP source for a ts range, keeping ALL sessions per day (a nap + a main
    /// night both survive) and collapsing near-identical nights recorded under different union ids.
    /// The downstream `mergeSleep`/`userEditedDays` do the per-day collapse, exactly as before.
    public func unionSleepSessions(from: Int, to: Int, limit: Int = 4000) async -> [CachedSleepSession] {
        Self.dedupBlocks(await unionRawSleepBlocks(ids: sourceIDs(for: .raw).map(\.value), from: from, to: to, limit: limit))
    }

    /// Computed ("-noop") sleep sessions across every registered WHOOP source, keeping ALL sessions per day
    /// and collapsing near-identical nights recorded under different computed siblings.
    public func unionComputedSleepSessions(from: Int, to: Int, limit: Int = 4000) async -> [CachedSleepSession] {
        Self.dedupBlocks(await unionRawSleepBlocks(ids: sourceIDs(for: .computed).map(\.value), from: from, to: to, limit: limit))
    }

    /// Every sleep block the Sleep screens browse between `from` and `to` (unix seconds), oldest to newest by
    /// onset: imported blocks of the whole union, then computed blocks for the days no import covers, each layer
    /// with near-identical cross-source copies collapsed. All blocks of a day stay (a split night and a nap
    /// both), and days the wearer deleted (`suppressedWakeDays`, local end-day keys) are left out.
    public func allSleepSessions(from: Int, to: Int, suppressedWakeDays: Set<String> = []) async -> [CachedSleepSession] {
        (try? await allSleepSessionsChecked(from: from, to: to, suppressedWakeDays: suppressedWakeDays)) ?? []
    }

    /// `allSleepSessions`, throwing when a source could not be read, so a failed read is never an empty source.
    public func allSleepSessionsChecked(from: Int, to: Int,
                                        suppressedWakeDays: Set<String> = []) async throws -> [CachedSleepSession] {
        let imported = try await unionRawSleepBlocksChecked(ids: sourceIDs(for: .raw).map(\.value), from: from, to: to)
        let computed = try await unionRawSleepBlocksChecked(ids: sourceIDs(for: .computed).map(\.value), from: from, to: to)
        let windows = try await sleepDismissalWindows()
        return Self.mergedSleepSessions(imported: Self.keepingSleep(imported, windows: windows),
                                        computed: Self.keepingSleep(computed, windows: windows),
                                        suppressedWakeDays: suppressedWakeDays)
    }

    private func sleepDismissalWindows() async throws -> [(start: Int, end: Int)] {
        let ids = sourceIDs(for: .raw).map(\.value)
        return try await store.withSleepUndoRead { ctx in
            try SleepAnalysisInputs.sleepDismissals(ctx: ctx, deviceIds: ids).map { ($0.start, $0.end) }
        }
    }

    private static func keepingSleep(_ rows: [CachedSleepSession], windows: [(start: Int, end: Int)])
        -> [CachedSleepSession] {
        guard !windows.isEmpty else { return rows }
        return rows.filter {
            !DismissedSleepSpans.isSuppressed(sessionStart: $0.effectiveStartTs, sessionEnd: $0.endTs, windows: windows)
        }
    }

    static func mergedSleepSessions(imported: [CachedSleepSession], computed: [CachedSleepSession],
                                    suppressedWakeDays: Set<String> = []) -> [CachedSleepSession] {
        func endDayKey(_ row: CachedSleepSession) -> String { HostTimeZone.dayKey(forEpoch: row.endTs) }
        let imported = dedupBlocks(imported).filter { !suppressedWakeDays.contains(endDayKey($0)) }
        let computed = dedupBlocks(computed).filter { !suppressedWakeDays.contains(endDayKey($0)) }
        // A nap the wearer added is no import of the day: it does not hide the night the strap found.
        let importedDays = Set(imported.filter { !SleepNight.isBinaryNap($0) }.map(endDayKey))
        let computedKept = computed.filter { !importedDays.contains(endDayKey($0)) || SleepNight.isBinaryNap($0) }
        return (imported + computedKept).sorted { $0.effectiveStartTs < $1.effectiveStartTs }
    }

    /// The wearer's learned habitual midsleep (local seconds of the day) from the sleep blocks between `from`
    /// and `to`, the imported and computed unions each de-duplicated, keyed by the local day of each block's
    /// midpoint (`SleepStageTotals.habitualMidsleepSec`). nil during the cold start. (#547)
    public func habitualMidsleepSec(from: Int, to: Int, offsetSec: Int) async -> Int? {
        try? await habitualMidsleepSecChecked(from: from, to: to, offsetSec: offsetSec)
    }

    /// `habitualMidsleepSec`, throwing when the blocks could not be read.
    public func habitualMidsleepSecChecked(from: Int, to: Int, offsetSec: Int) async throws -> Int? {
        SleepStageTotals.habitualMidsleepSec(
            try await sleepHistoryBlocksChecked(from: from, to: to, offsetSec: offsetSec), offsetSec: offsetSec)
    }

    /// The sleep history the habitual learners read, as `HistoryBlock`s keyed by the local day of each block's
    /// midpoint: the imported and the computed union, each de-duplicated.
    public func sleepHistoryBlocks(from: Int, to: Int, offsetSec: Int) async -> [SleepStageTotals.HistoryBlock] {
        (try? await sleepHistoryBlocksChecked(from: from, to: to, offsetSec: offsetSec)) ?? []
    }

    /// `sleepHistoryBlocks`, throwing when a source could not be read.
    public func sleepHistoryBlocksChecked(from: Int, to: Int,
                                          offsetSec: Int) async throws -> [SleepStageTotals.HistoryBlock] {
        let windows = try await sleepDismissalWindows()
        let imported = try await unionRawSleepBlocksChecked(ids: sourceIDs(for: .raw).map(\.value), from: from, to: to)
        let computed = try await unionRawSleepBlocksChecked(ids: sourceIDs(for: .computed).map(\.value), from: from, to: to)
        let sessions = Self.dedupBlocks(Self.keepingSleep(imported, windows: windows))
            + Self.dedupBlocks(Self.keepingSleep(computed, windows: windows))
        return sessions.compactMap { s -> SleepStageTotals.HistoryBlock? in
            let start = s.effectiveStartTs, end = s.endTs
            guard end > start else { return nil }
            let mid = start + (end - start) / 2
            return SleepStageTotals.HistoryBlock(start: start, end: end,
                                                 dayKey: AnalyticsEngine.dayString(mid, offsetSec: offsetSec))
        }
    }

    /// ALL sleep blocks across `ids` for a ts range, concatenated (NOT collapsed to one per day, used by
    /// `allSleepSessions`, which expands split sleeps). Active strap first.
    public func unionRawSleepBlocks(ids: [String], from: Int, to: Int, limit: Int = 4000) async -> [CachedSleepSession] {
        (try? await unionRawSleepBlocksChecked(ids: ids, from: from, to: to, limit: limit)) ?? []
    }

    /// `unionRawSleepBlocks`, throwing when a source could not be read.
    public func unionRawSleepBlocksChecked(ids: [String], from: Int, to: Int,
                                           limit: Int = 4000) async throws -> [CachedSleepSession] {
        var blocks: [CachedSleepSession] = []
        for id in ids {
            blocks += try await store.sleepSessions(deviceId: id, from: from, to: to, limit: limit)
        }
        return blocks
    }

    /// Latest HR-sample ts across the imported union, or nil. The auto-land Today anchor (#597) uses this,
    /// so a re-added strap's live raw AND the canonical history both count toward "the most recent data day".
    public func unionLatestHRSampleTs() async -> Int? { try? await unionLatestHRSampleTsChecked() }

    /// `unionLatestHRSampleTs`, throwing when a source could not be read.
    public func unionLatestHRSampleTsChecked() async throws -> Int? {
        var latest: Int?
        for id in sourceIDs(for: .imported) {
            if let ts = try await store.latestHRSampleTs(deviceId: id.value) {
                latest = max(latest ?? ts, ts)
            }
        }
        return latest
    }

    /// The parts of `gap`, between two blocks of a night, in which the strap that found them read nothing. Empty for an import: no
    /// strap was asked. Throws when the readings could not be read.
    public func unreadParts(of gap: Range<Int>, owner: String?) async throws -> [Range<Int>] {
        guard let owner, owner.hasSuffix("-noop"), !gap.isEmpty else { return [] }
        let strap = String(owner.dropLast(5))
        return SleepEpochConfidence.unread(
            in: gap,
            hr: try await store.hrSamples(deviceId: strap, from: gap.lowerBound, to: gap.upperBound - 1, limit: gap.count),
            gravity: try await store.gravitySamples(deviceId: strap, from: gap.lowerBound, to: gap.upperBound - 1, limit: gap.count))
    }

    /// `unreadParts(of:owner:)` between the blocks of each day, where they can be one night. `strap` is the one that read them, when
    /// the caller knows it; else each block belongs to the id it is stored under.
    public func unreadParts(betweenBlocksOf sessions: [CachedSleepSession], strap: String? = nil) async throws -> [Range<Int>] {
        var unread: [Range<Int>] = []
        for day in SleepNight.days(sessions) {
            for blocks in Dictionary(grouping: day.filter { !SleepNight.isBinaryNap($0) },
                                     by: { strap.map { $0 + "-noop" } ?? $0.deviceId }) {
                let gaps = SleepNightOverrides.wakeGaps(in: blocks.value.sorted { $0.effectiveStartTs < $1.effectiveStartTs })
                for gap in gaps where gap.count < SleepStageTotals.nightTailBridgeMaxMin * 60 {
                    unread += try await unreadParts(of: gap, owner: blocks.key)
                }
            }
        }
        return unread
    }

    /// The same for the days that have a sleep the wearer edited: what `applyingEditedSleepSessions` needs.
    func unreadPartsOfEditedNights(_ sessions: [CachedSleepSession]) async throws -> [Range<Int>] {
        try await unreadParts(betweenBlocksOf: SleepNight.days(sessions).filter { $0.contains(where: \.userEdited) }.flatMap { $0 })
    }

    /// Whether any strap has a heart rate between `from` and `to` (unix seconds, both included).
    public func hasHeartRate(from: Int, to: Int) async throws -> Bool {
        for id in sourceIDs(for: .raw) {
            if try await store.hrFingerprint(deviceId: id.value, from: from, to: to).count > 0 { return true }
        }
        return false
    }

    /// Resting heart rate per local day, for pricing a session whose energy nobody recorded.
    ///
    /// Per DAY rather than "the current one", for the reason `CausalWeightResolver` exists: a session
    /// last August belongs to the body that did it. And it is not a nicety — the resting rate sets
    /// the activity gate the Keytel estimate is measured against, so the same 77-minute session at an
    /// average of 103 bpm prices at 649 kcal against a resting rate of 45 and at 99 kcal against 70,
    /// where the average falls below the gate entirely. A default would not be an approximation.
    ///
    /// The nights are `measuredResting`'s: every score takes its resting rate from the same ones. Which of them a day
    /// uses is `RestingHeartRate`'s to say.
    public func restingHrByDay(fromDay: String, toDay: String) async -> [String: Double] {
        (try? await restingHrByDayChecked(fromDay: fromDay, toDay: toDay)) ?? [:]
    }

    /// `restingHrByDay`, throwing when the nights could not be read.
    public func restingHrByDayChecked(fromDay: String, toDay: String) async throws -> [String: Double] {
        Self.measuredResting(imported: try await unionDailyMetricsChecked(from: fromDay, to: toDay),
                             computed: try await unionComputedDailyMetricsChecked(from: fromDay, to: toDay))
    }

    /// The measured resting rate of each night. Where a night has both, the strap's own goes before the import's: it
    /// belongs to the heart rate the scores are worked out from.
    public static func measuredResting(imported: [DailyMetric], computed: [DailyMetric]) -> [String: Double] {
        var byDay: [String: Double] = [:]
        for row in imported + computed {
            if let resting = row.restingHr, resting > 0 { byDay[row.day] = Double(resting) }
        }
        return byDay
    }

    /// #856: the same dedup over an EXPLICIT id list, so a workout's zone minutes bin the rows its own
    /// recording strap banked rather than the day-level active ∪ canonical. Order is precedence.
    public func hrSamples(deviceIds: [String], from: Int, to: Int, limit: Int = 8000) async -> [HRSample] {
        (try? await hrSamplesChecked(deviceIds: deviceIds, from: from, to: to, limit: limit)) ?? []
    }

    public func hrSamples(from: Int, to: Int, limit: Int = 8000) async -> [HRSample] {
        await hrSamples(deviceIds: sourceIDs(for: .raw).map(\.value), from: from, to: to, limit: limit)
    }

    /// `hrSamples`, throwing when a strap could not be read. Without `deviceIds` it reads every strap the wearer has,
    /// so the trend shows whether the day's heart rate sits under the re-added strap or the canonical history.
    /// One sample per second, the first id's; oldest first.
    public func hrSamplesChecked(deviceIds: [String]? = nil, from: Int, to: Int,
                                 limit: Int = 8000) async throws -> [HRSample] {
        let ids = deviceIds ?? sourceIDs(for: .raw).map(\.value)
        guard let first = ids.first else { return [] }
        guard ids.count > 1 else { return try await store.hrSamples(deviceId: first, from: from, to: to, limit: limit) }
        var byTs: [Int: HRSample] = [:]
        for id in ids {
            for s in try await store.hrSamples(deviceId: id, from: from, to: to, limit: limit) where byTs[s.ts] == nil {
                byTs[s.ts] = s
            }
        }
        return byTs.values.sorted { $0.ts < $1.ts }
    }

    /// The HR fingerprint over the UNION `hrSamples(from:to:limit:)` reads, as one opaque string: one COUNT and
    /// one MAX per raw id over the `(deviceId, ts)` index, no rows. A fingerprint narrower than the read it guards
    /// would let a caller reuse a result after a backfill landed rows under an alias id, so it walks the same ids.
    /// Compared only to itself in memory; empty when nothing could be read ("cannot tell", never "unchanged").
    public func hrFingerprintUnion(from: Int, to: Int) async -> String {
        var parts: [String] = []
        for id in sourceIDs(for: .raw) {
            guard let fp = try? await store.hrFingerprint(deviceId: id.value, from: from, to: to) else { return "" }
            parts.append("\(id.value):\(fp.count):\(fp.maxTs)")
        }
        return parts.joined(separator: "|")
    }

    /// R-R beats across the active physical WHOOP and canonical history. Exact duplicates are removed
    /// active-first, while same-timestamp distinct beats remain intact. Only the ambiguous canonical alias
    /// inherits WHOOP 5's unit guard; a confirmed WHOOP 4 keeps its policy.
    public func rrIntervals(from: Int, to: Int, limit: Int = 8000) async -> [RRInterval] {
        let activeWhoop5 = (try? await store.isWhoop5RRSource(deviceId: activeDeviceId)) == true
        let ids = sourceIDs(for: .raw)
        guard ids.count != 1 else {
            let primary = ids.first?.value ?? activeDeviceId
            return (try? await store.rrIntervals(deviceId: primary, from: from, to: to, limit: limit)) ?? []
        }
        var lists: [[RRInterval]] = []
        for id in ids {
            lists.append((try? await store.rrIntervals(deviceId: id.value, from: from, to: to, limit: limit,
                unlabelledAliasOfWhoop5: activeWhoop5 && id.value == MetricResolver.whoopSource)) ?? [])
        }
        return Self.mergeRRByIdentity(lists)
    }

    /// Wrist gravity across the raw ids, active strap first so it wins any shared timestamp.
    public func gravitySamplesUnion(from: Int, to: Int, limit: Int = 200_000) async -> [GravitySample] {
        var lists: [[GravitySample]] = []
        for id in sourceIDs(for: .raw) {
            lists.append((try? await store.gravitySamples(deviceId: id.value, from: from, to: to, limit: limit)) ?? [])
        }
        return Self.mergeGravityByTs(lists)
    }

    public func hrBuckets(deviceIds: [String], from: Int, to: Int, bucketSeconds: Int = 300) async -> [HRBucket] {
        (try? await hrBucketsChecked(deviceIds: deviceIds, from: from, to: to, bucketSeconds: bucketSeconds)) ?? []
    }

    /// `hrBuckets`, throwing when a strap could not be read. Without `deviceIds` it reads every strap the wearer has.
    public func hrBucketsChecked(deviceIds: [String]? = nil, from: Int, to: Int,
                                 bucketSeconds: Int = 300) async throws -> [HRBucket] {
        let ids = deviceIds ?? sourceIDs(for: .raw).map(\.value)
        guard let first = ids.first else { return [] }
        guard ids.count > 1 else {
            return try await store.hrBuckets(deviceId: first, from: from, to: to, bucketSeconds: bucketSeconds)
        }
        var byStart: [Int: HRBucket] = [:]
        for id in ids {
            for b in try await store.hrBuckets(deviceId: id, from: from, to: to, bucketSeconds: bucketSeconds)
            where byStart[b.ts] == nil {
                byStart[b.ts] = b
            }
        }
        return byStart.values.sorted { $0.ts < $1.ts }
    }

    public func hrBuckets(from: Int, to: Int, bucketSeconds: Int = 300) async -> [HRBucket] {
        // UNION all registered WHOOP straps + canonical for the trend chart. Per bucket-start the active strap wins; a
        // raw HR window almost never overlaps between the two namespaces (different time periods), so the
        // per-bucket mean stays faithful. Single-device install reads one id (byte-identical).
        return await hrBuckets(deviceIds: sourceIDs(for: .raw).map(\.value), from: from, to: to,
                               bucketSeconds: bucketSeconds)
    }

    /// The same source-preserving read over an EXPLICIT window. A screen that needs the canonical
    /// session for ONE workout fuses the hours around it instead of the whole library: the fusion is
    /// quadratic in the rows it is handed, so "which session is this?" must not cost a full-history pass.
    public func rawWorkoutRows(from lo: Int, to hi: Int,
                               dismissedDetectedSpans: [String]) async -> [WorkoutRow] {
        (try? await rawWorkoutRowsChecked(from: lo, to: hi, dismissedDetectedSpans: dismissedDetectedSpans)) ?? []
    }

    /// `rawWorkoutRows`, throwing when a source could not be read.
    public func rawWorkoutRowsChecked(from lo: Int, to hi: Int,
                                      dismissedDetectedSpans: [String]) async throws -> [WorkoutRow] {
        // UNION every registered WHOOP + canonical (and computed siblings) so workouts banked before a
        // re-add remain visible alongside every retained strap's live workouts.
        // De-dup identical same-source rows that appear under both union ids by natural key (the cross-SOURCE
        // dedup below only collapses strap-vs-Apple twins, not a row present in two strap namespaces).
        var rows: [WorkoutRow] = []
        // Every namespace in one list, shared with `deleteWorkout` so the two cannot disagree about where a
        // row lives (#2278). File-imported lifting sessions (Hevy / Liftosaur exports) live under "lifting";
        // API-synced Hevy sessions deliberately use their own source so an export and its API twin can be
        // fused instead of one silently overwriting the other. #29: imported activity FILES (FIT / GPX /
        // TCX) live under "activity-file", or a successful file import never appears here at all.
        for id in Self.workoutNamespaces(rawIds: sourceIDs(for: .raw).map(\.value)) {
            let page = try await pagedWorkoutRows(deviceId: id, from: lo, to: hi)
            rows += id == WorkoutSource.ouraSource ? page.map(WorkoutSource.normalizedOuraRow) : page
        }
        // Native sessions remain normalized in the training tables. Their read-time envelope makes
        // them visible to Workouts and session fusion without persisting a duplicate workout row.
        rows += try await store.nativeWorkoutSummaryRows(from: lo, to: hi).get()
        rows = Self.dedupWorkoutsByNaturalKey(rows)
        let lifecycleLinks = try await store.trainingSessionLinks().filter { $0.origin == "native-lifecycle" }
        rows = Self.hidingLegacyStrengthRecordings(rows, links: lifecycleLinks)
        let spans = WorkoutSource.parseDismissedSpans(dismissedDetectedSpans)
        let filtered = rows.filter { !WorkoutSource.isDismissed($0, spans: spans) }
        return filtered.sorted { $0.startTs > $1.startTs }
    }

    /// The workouts under the ids of the straps: recorded, typed, or from a WHOOP export. For what goes to a health app, which has those of
    /// other apps already. One for each start and sport, and that of the active strap goes first.
    public func strapWorkoutsChecked(from lo: Int, to hi: Int) async throws -> [WorkoutRow] {
        var seen = Set<String>(), rows: [WorkoutRow] = []
        for id in Self.deletableWorkoutNamespaces(rawIds: sourceIDs(for: .raw).map(\.value)) {
            rows += try await pagedWorkoutRows(deviceId: id, from: lo, to: hi).filter { seen.insert("\($0.startTs) \($0.sport)").inserted }
        }
        return rows.sorted { $0.startTs < $1.startTs }
    }

    private func pagedWorkoutRows(deviceId: String, from: Int, to: Int) async throws -> [WorkoutRow] {
        let pageSize = 500
        var offset = 0
        var values: [WorkoutRow] = []
        while true {
            let page = try await store.workouts(deviceId: deviceId, from: from, to: to, limit: pageSize, offset: offset)
            values.append(contentsOf: page)
            guard page.count == pageSize else { break }
            offset += pageSize
        }
        return values
    }

    /// Before the single active session, a native strength workout could be accompanied by a second,
    /// manually recorded "Strength Training" row of the same session. Both are kept in storage; the list
    /// shows the session once. A recording is hidden only when it is that twin: a strength row that is not
    /// itself native, overlapping at least half of a native row that the lifecycle linked to a session.
    public static func hidingLegacyStrengthRecordings(_ rows: [WorkoutRow],
                                                           links: [TrainingSessionLinkRow]) -> [WorkoutRow] {
        guard !links.isEmpty else { return rows }
        let linkedKeys = Set(links.map(\.componentKey))
        let strength = WorkoutSource.sportKey("Strength Training")
        let natives = rows.filter { row in
            row.source.hasPrefix("native-training")
                && linkedKeys.contains("\(row.source)|\(row.startTs)|\(WorkoutSource.sportKey(row.sport))")
        }
        guard !natives.isEmpty else { return rows }
        return rows.filter { row in
            guard !row.source.hasPrefix("native-training"),
                  WorkoutSource.sportKey(row.sport) == strength else { return true }
            return !natives.contains { isLegacyStrengthTwin(row, of: $0) }
        }
    }

    /// True when `recording` is the legacy manual twin of `native`: the two overlap by at least half of
    /// the shorter one. A ZERO-LENGTH side (a start/stop inside the same second, listed as "0m") has no
    /// half to overlap, so it counts as a twin when its instant falls inside the other span. Without that
    /// fallback the twin of an accidental start was never hidden, the list showed the session twice, and
    /// deleting one copy left the other on screen (#2278). Sport is the caller's check.
    public static func isLegacyStrengthTwin(_ recording: WorkoutRow, of native: WorkoutRow) -> Bool {
        let overlap = min(recording.endTs, native.endTs) - max(recording.startTs, native.startTs)
        let shorter = min(recording.endTs - recording.startTs, native.endTs - native.startTs)
        if shorter > 0 { return overlap * 2 >= shorter }
        return overlap >= 0
    }

    /// One day held by two source ids in the SAME bucket, folded into `winner`'s row: `winner` keeps every
    /// column it carries (NON-nil — a measured zero is a reading) and `filler` supplies only the ones it
    /// left nil. Whole-row first-wins let a hollow row (steps and nothing else) discard a complete one, and
    /// nothing downstream healed it — `mergeDaily` only bridges imported/computed/phone, never two straps.
    /// Columns that only mean something together move as a GROUP, whole and from one row, so a sleep total
    /// never sits beside another strap's stage minutes: the sleep block, and the raw red/IR PPG pair.
    /// Across-bucket precedence (`mergeDaily`) is untouched. Ported from tanarchytan/noop @de370b85, reduced
    /// to the columns this DailyMetric carries. Byte-identical twin of Kotlin WhoopRepository.coalesceDay.
    public static func coalesceDay(_ winner: DailyMetric, _ filler: DailyMetric) -> DailyMetric {
        let sleepFromFiller = winner.totalSleepMin == nil && winner.efficiency == nil &&
            winner.deepMin == nil && winner.remMin == nil && winner.lightMin == nil &&
            winner.disturbances == nil
        let rawSpo2FromFiller = winner.spo2Red == nil && winner.spo2Ir == nil
        return DailyMetric(
            day: winner.day,
            totalSleepMin: sleepFromFiller ? filler.totalSleepMin : winner.totalSleepMin,
            efficiency: sleepFromFiller ? filler.efficiency : winner.efficiency,
            deepMin: sleepFromFiller ? filler.deepMin : winner.deepMin,
            remMin: sleepFromFiller ? filler.remMin : winner.remMin,
            lightMin: sleepFromFiller ? filler.lightMin : winner.lightMin,
            disturbances: sleepFromFiller ? filler.disturbances : winner.disturbances,
            restingHr: winner.restingHr ?? filler.restingHr,
            avgHrv: winner.avgHrv ?? filler.avgHrv,
            recovery: winner.recovery ?? filler.recovery,
            strain: winner.strain ?? filler.strain,
            exerciseCount: winner.exerciseCount ?? filler.exerciseCount,
            spo2Pct: winner.spo2Pct ?? filler.spo2Pct,
            skinTempDevC: winner.skinTempDevC ?? filler.skinTempDevC,
            respRateBpm: winner.respRateBpm ?? filler.respRateBpm,
            steps: winner.steps ?? filler.steps,
            activeKcalEst: winner.activeKcalEst ?? filler.activeKcalEst,
            spo2Red: rawSpo2FromFiller ? filler.spo2Red : winner.spo2Red,
            spo2Ir: rawSpo2FromFiller ? filler.spo2Ir : winner.spo2Ir,
            // Strap-only, like raw SpO2: an imported winner carries no absolute skin temp, so take the
            // filler's rather than let the union blank a value the strap did record (#1636).
            skinTempC: winner.skinTempC ?? filler.skinTempC,
            // Part of the SLEEP GROUP, not an independent column (#1801): it describes how the stage
            // figures above were derived, so it has to come from whichever row supplied them. A plain
            // `winner ?? filler` would caption the winner's own hypnogram with the filler's staging.
            sleepHrOnly: sleepFromFiller ? filler.sleepHrOnly : winner.sleepHrOnly
        )
    }

    // Activity-file steps: moved from `Repository` so the shared core merges the days as the iPhone does.

    public static func mergeActivityFileSteps(into base: [DailyMetric],
                                                   _ activityFile: [DailyMetric]) -> [DailyMetric] {
        guard !activityFile.isEmpty else { return base }
        // Last-wins on a duplicate day rather than `uniqueKeysWithValues`, which TRAPS (crashes) if `base`
        // ever carries two rows for one day. Matches the Kotlin twin's graceful merge and this file's own
        // safe convention (the other `Dictionary(…, uniquingKeysWith:)` builders here).
        var byDay = Dictionary(base.map { ($0.day, $0) }, uniquingKeysWith: { _, last in last })
        for row in activityFile {
            guard let steps = row.steps, steps > 0 else { continue }
            if let existing = byDay[row.day] {
                if existing.steps == nil {
                    byDay[row.day] = DailyMetric(
                        day: existing.day,
                        totalSleepMin: existing.totalSleepMin,
                        efficiency: existing.efficiency,
                        deepMin: existing.deepMin,
                        remMin: existing.remMin,
                        lightMin: existing.lightMin,
                        disturbances: existing.disturbances,
                        restingHr: existing.restingHr,
                        avgHrv: existing.avgHrv,
                        recovery: existing.recovery,
                        strain: existing.strain,
                        exerciseCount: existing.exerciseCount,
                        spo2Pct: existing.spo2Pct,
                        skinTempDevC: existing.skinTempDevC,
                        respRateBpm: existing.respRateBpm,
                        steps: steps,
                        activeKcalEst: existing.activeKcalEst,
                        spo2Red: existing.spo2Red,
                        spo2Ir: existing.spo2Ir,
                        skinTempC: existing.skinTempC
                    )
                }
            } else {
                byDay[row.day] = row
            }
        }
        return byDay.values.sorted { $0.day < $1.day }
    }

    // Edited sleep (H5, #509): moved from `Repository` so the shared core merges a corrected night as the iPhone does.

    /// The set of LOCAL wake-days that carry a user-edited sleep session , keyed exactly as
    /// `DailyMetric.day` is (the engine's cached-offset local-day keyer, matching `mergeSleep.endDay`).
    /// Drives the H5 edit-merge precedence in `mergeDaily`.
    public static func userEditedDays(_ sessions: [CachedSleepSession]) -> Set<String> {
        var days = Set<String>()
        for s in sessions where s.userEdited && !SleepNight.isBinaryNap(s) {
            days.insert(sleepEndDayKey(s.endTs))
        }
        return days
    }

    /// Local wake-day key for a sleep endpoint. Resolve the GMT offset at the endpoint itself so an edit
    /// across a daylight-saving boundary is filed under the same day as the session and daily metric.
    public static func sleepEndDayKey(_ endTs: Int) -> String {
        HostTimeZone.dayKey(forEpoch: endTs)
    }

    /// Rebuild the sleep-only fields for days with a manually corrected session. Historical imports have no
    /// raw streams, so `IntelligenceEngine` cannot always create a computed daily row after an edit; deriving
    /// this overlay from the stored, re-clipped stages makes the edited duration immediately authoritative.
    /// `unread` is `unreadPartsOfEditedNights` of the same sessions.
    public static func applyingEditedSleepSessions(_ sessions: [CachedSleepSession], to days: [DailyMetric],
                                                   unread: [Range<Int>] = []) -> [DailyMetric] {
        let sessions = sessions.filter { !SleepNight.isBinaryNap($0) }
        guard sessions.contains(where: \.userEdited) else { return days }
        let habitualBlocks = sessions.compactMap { session -> SleepStageTotals.HistoryBlock? in
            let start = session.effectiveStartTs, end = session.endTs
            guard end > start else { return nil }
            let midpoint = start + (end - start) / 2
            return SleepStageTotals.HistoryBlock(
                start: start,
                end: end,
                dayKey: HostTimeZone.dayKey(forEpoch: midpoint)
            )
        }
        let currentOffsetSec = HostTimeZone.currentOffsetSec()
        let habitualMidsleepSec = SleepStageTotals.habitualMidsleepSec(
            habitualBlocks, offsetSec: currentOffsetSec)
        let sessionsByDay = Dictionary(grouping: sessions) { session in
            sleepEndDayKey(session.endTs)
        }

        return days.map { daily in
            guard let daySessions = sessionsByDay[daily.day], daySessions.contains(where: \.userEdited) else {
                return daily
            }
            let editedStages = Dictionary(
                daySessions.filter(\.userEdited).map { ($0.startTs, $0.stagesJSON) },
                uniquingKeysWith: { first, _ in first }
            )
            let onsets = Dictionary(
                daySessions.map { ($0.startTs, $0.effectiveStartTs) },
                uniquingKeysWith: { first, _ in first }
            )
            guard let aggregate = SleepStageTotals.dailyAggregateHonoringEdits(
                detected: daySessions.map { (startTs: $0.startTs, stagesJSON: $0.stagesJSON) },
                edited: editedStages,
                onsetByStart: onsets,
                offsetSec: HostTimeZone.offsetSec(forEpoch: daySessions[0].endTs),
                habitualMidsleepSec: habitualMidsleepSec,
                endByStart: Dictionary(daySessions.map { ($0.startTs, $0.endTs) }, uniquingKeysWith: { first, _ in first }),
                unread: unread
            ), aggregate.editApplied else {
                return daily
            }
            return daily.takingEditedSleepFields(from: aggregate.sleep)
        }
    }

    /// Imported daily values win field-by-field; computed rows fill only nil imported fields.
    /// This preserves official export/import values while allowing fresh local analysis to populate
    /// Charge, skin temperature deviation, activity totals, or other fields missing from that row.
    ///
    /// The scores are the exception: `CoreRead.shownLane` chooses Recovery and Strain, for a row as for a page.
    ///
    /// H5 (#509): a day in `userEditedDays` is one the user hand-edited the sleep of (a corrected
    /// bed/wake time, an added nap, a deleted night). For those days the COMPUTED row's SLEEP fields
    /// take precedence over the import , otherwise a re-imported WHOOP/Apple night would silently mask
    /// the user's correction. Non-sleep fields (HRV/RHR/activity…) still follow the normal imports-win
    /// merge, and every NON-edited day is unchanged.
    public static func mergeDaily(imported: [DailyMetric], computed: [DailyMetric],
                                       userEditedDays: Set<String> = []) -> [DailyMetric] {
        var byDay: [String: DailyMetric] = [:]
        for d in computed { byDay[d.day] = d.withoutDailySpO2() }
        for d in imported {
            if let existing = byDay[d.day] {
                let merged = d.fillingNilFields(from: existing).takingScores(from: existing)
                byDay[d.day] = userEditedDays.contains(d.day)
                    ? merged.takingSleepFields(from: existing)   // edited night: computed sleep wins
                    : merged
            } else {
                byDay[d.day] = d
            }
        }
        return byDay.values.sorted { $0.day < $1.day }
    }

    /// Same precedence for sleep sessions, keyed by the day the night ends on.
    /// Keys through `AnalyticsEngine.dayString(_:offsetSec:)` , the canonical LOCAL-day keyer
    /// `analyzeDay` attributes sessions with , NOT the unzoned `Repository.dayFormatter`, which formats
    /// in whatever the live device zone is and so disagreed with the engine's cached-offset attribution
    /// across a midnight boundary for non-UTC users (the Swift half of #406; mirrors the Android #304 fix
    /// pinned by MergeSleepLocalDayTest).
    public static func mergeSleep(imported: [CachedSleepSession], computed: [CachedSleepSession]) -> [CachedSleepSession] {
        func endDay(_ s: CachedSleepSession) -> String {
            HostTimeZone.dayKey(forEpoch: s.endTs)
        }
        // #715, preserve EVERY session (a day with a main night + a nap must keep both); imported still
        // wins per end-day. Shared, unit-tested grouping (WhoopStore.SleepMerge / SleepMergeTests) replaces
        // the old per-day dictionary that silently dropped a second same-day session.
        return SleepMerge.merge(imported: imported, computed: computed, endDay: endDay)
    }

    /// Keep the active source's copy of a night when another source recorded nearly the same interval.
    /// Require a majority of BOTH intervals to overlap so a short nap inside a long night survives.
    /// Separate blocks from one source remain distinct, including split sleeps.
    public static func dedupBlocks(_ blocks: [CachedSleepSession]) -> [CachedSleepSession] {
        var seen = Set<[Int]>()
        var out: [CachedSleepSession] = []
        for b in blocks {
            let key = [b.startTs, b.endTs]
            guard seen.insert(key).inserted else { continue }
            let overlapsOtherSource = out.contains { kept in
                guard let source = b.deviceId, let keptSource = kept.deviceId,
                      source != keptSource, b.isAddedByHand == kept.isAddedByHand else { return false }
                let start = max(b.effectiveStartTs, kept.effectiveStartTs)
                let end = min(b.endTs, kept.endTs)
                let bDuration = b.endTs - b.effectiveStartTs
                let keptDuration = kept.endTs - kept.effectiveStartTs
                let overlap = end - start
                return bDuration > 0 && keptDuration > 0 &&
                    overlap > bDuration / 2 && overlap > keptDuration / 2
            }
            if !overlapsOtherSource { out.append(b) }
        }
        return out
    }

    /// Drop workout rows that share a (startTs, endTs, sport, source) key, the same session recorded under
    /// both union device ids, keeping the first (active strap). Distinct sessions are preserved; the
    /// downstream `dedupCrossSource` still collapses strap-vs-Apple twins by time.
    public static func dedupWorkoutsByNaturalKey(_ rows: [WorkoutRow]) -> [WorkoutRow] {
        var seen = Set<String>()
        var out: [WorkoutRow] = []
        for r in rows {
            let key = "\(r.startTs)-\(r.endTs)-\(r.sport)-\(r.source)"
            if seen.insert(key).inserted { out.append(r) }
        }
        return out
    }

    /// Merge gravity lists into one time-ordered stream, deduped by timestamp with the FIRST list (the
    /// active strap) winning a tie. A single-id read is returned UNCHANGED, so a single-device install
    /// performs exactly the read it did before the union existed.
    ///
    /// Byte-identical rule to Kotlin `mergeGravityByTs`. Pure + static so the dedup is unit-tested
    /// without a store — the property that actually matters here is "active wins, nothing double-counts".
    public static func mergeGravityByTs(_ lists: [[GravitySample]]) -> [GravitySample] {
        if lists.count == 1 { return lists[0] }
        var byTs: [Int: GravitySample] = [:]
        for list in lists {
            for s in list where byTs[s.ts] == nil { byTs[s.ts] = s }
        }
        return byTs.values.sorted { $0.ts < $1.ts }
    }

    /// Merge R-R reads without treating a timestamp as a beat identity. Several real beats can share a
    /// one-second timestamp; only the complete storage identity `(ts, rrMs, seq)` is a duplicate across
    /// namespaces. The first list is the active strap and therefore wins exact duplicates.
    public static func mergeRRByIdentity(_ lists: [[RRInterval]]) -> [RRInterval] {
        if lists.count == 1 { return lists[0] }
        struct BeatKey: Hashable { let ts: Int; let rrMs: Int; let seq: Int }
        var seen = Set<BeatKey>()
        var out: [RRInterval] = []
        for list in lists {
            for beat in list where seen.insert(BeatKey(ts: beat.ts, rrMs: beat.rrMs, seq: beat.seq)).inserted {
                out.append(beat)
            }
        }
        if out.contains(where: { $0.srcChannel?.isWhoop5Transport == true || $0.srcChannel == .whoop4Historical }) {
            // Retain the selected stream's emission order within a second. Value sorting corrupts
            // successive differences; original offsets also keep owner precedence deterministic.
            return out.enumerated().sorted {
                $0.element.ts != $1.element.ts ? $0.element.ts < $1.element.ts : $0.offset < $1.offset
            }.map(\.element)
        }
        return out.sorted {
            if $0.ts != $1.ts { return $0.ts < $1.ts }
            if $0.seq != $1.seq { return $0.seq < $1.seq }
            if $0.rrMs != $1.rrMs { return $0.rrMs < $1.rrMs }
            return ($0.ord ?? Int.min) < ($1.ord ?? Int.min)
        }
    }
}

public extension DailyMetric {
    /// A copy of self where every nil field is backfilled from `fallback`. Used by the field-by-field
    /// daily merge so an imported export keeps its own values while a computed row fills the gaps it
    /// doesn't carry (e.g. on-device Charge / skin-temp deviation / activity totals).
    func fillingNilFields(from fallback: DailyMetric) -> DailyMetric {
        fillingNilFields(from: fallback, spo2Pct: spo2Pct)
    }

    fileprivate func withoutDailySpO2() -> DailyMetric {
        spo2Pct == nil ? self : fillingNilFields(from: self, spo2Pct: nil)
    }

    private func fillingNilFields(from fallback: DailyMetric, spo2Pct: Double?) -> DailyMetric {
        DailyMetric(
            day: day,
            totalSleepMin: totalSleepMin ?? fallback.totalSleepMin,
            efficiency: efficiency ?? fallback.efficiency,
            deepMin: deepMin ?? fallback.deepMin,
            remMin: remMin ?? fallback.remMin,
            lightMin: lightMin ?? fallback.lightMin,
            disturbances: disturbances ?? fallback.disturbances,
            restingHr: restingHr ?? fallback.restingHr,
            avgHrv: avgHrv ?? fallback.avgHrv,
            recovery: recovery ?? fallback.recovery,
            strain: strain ?? fallback.strain,
            exerciseCount: exerciseCount ?? fallback.exerciseCount,
            // Computed blood oxygen percentages have no calibration provenance.
            spo2Pct: spo2Pct,
            skinTempDevC: skinTempDevC ?? fallback.skinTempDevC,
            respRateBpm: respRateBpm ?? fallback.respRateBpm,
            steps: steps ?? fallback.steps,
            activeKcalEst: activeKcalEst ?? fallback.activeKcalEst,
            // Raw SpO2 is on-device only (imports never carry it), so the imported row's nil is
            // backfilled from the computed fallback — otherwise the nightly means would be lost. (#93)
            spo2Red: spo2Red ?? fallback.spo2Red,
            spo2Ir: spo2Ir ?? fallback.spo2Ir,
            avgSdnn: avgSdnn ?? fallback.avgSdnn,
            energyCoverageSeconds: energyCoverageSeconds ?? fallback.energyCoverageSeconds,
            // On-device only (imports never carry it), so an imported row's nil is backfilled from the
            // computed fallback — otherwise the night's absolute would be lost. (#1636)
            skinTempC: skinTempC ?? fallback.skinTempC,
            // Same shape, same reason (#1801): only a scoring pass knows how the night was staged, so an
            // imported row's nil takes the computed answer rather than erasing it.
            sleepHrOnly: sleepHrOnly ?? fallback.sleepHrOnly
        )
    }

    /// A copy of this imported row with the scores that the day shows, `source` being the row Goose worked out.
    fileprivate func takingScores(from source: DailyMetric) -> DailyMetric {
        let recovery = CoreRead.shownLane(own: source.recovery, imported: self.recovery)?.value
        let strain = CoreRead.shownLane(own: source.strain, imported: self.strain)?.value
        return DailyMetric(
            day: day, totalSleepMin: totalSleepMin, efficiency: efficiency, deepMin: deepMin, remMin: remMin,
            lightMin: lightMin, disturbances: disturbances, restingHr: restingHr, avgHrv: avgHrv,
            recovery: recovery, strain: strain, exerciseCount: exerciseCount,
            spo2Pct: spo2Pct, skinTempDevC: skinTempDevC, respRateBpm: respRateBpm, steps: steps,
            activeKcalEst: activeKcalEst, spo2Red: spo2Red, spo2Ir: spo2Ir, avgSdnn: avgSdnn,
            energyCoverageSeconds: energyCoverageSeconds, skinTempC: skinTempC, sleepHrOnly: sleepHrOnly)
    }

    /// A copy of self where the SLEEP fields are overridden by `source` , used by the H5 edit-merge so a
    /// hand-edited night's computed sleep figures win over the import for that day (#509). Only the sleep
    /// columns move; every other field (recovery/strain/HRV/RHR/activity/in-sleep vitals) is left as-is, so
    /// the import still wins for non-sleep metrics on the edited day.
    func takingSleepFields(from source: DailyMetric) -> DailyMetric {
        DailyMetric(
            day: day,
            totalSleepMin: source.totalSleepMin,
            efficiency: source.efficiency,
            deepMin: source.deepMin,
            remMin: source.remMin,
            lightMin: source.lightMin,
            disturbances: source.disturbances,
            restingHr: restingHr,
            avgHrv: avgHrv,
            recovery: recovery,
            strain: strain,
            exerciseCount: exerciseCount,
            spo2Pct: spo2Pct,
            skinTempDevC: skinTempDevC,
            respRateBpm: respRateBpm,
            steps: steps,
            activeKcalEst: activeKcalEst,
            spo2Red: spo2Red,   // non-sleep field: preserved as-is (#93)
            spo2Ir: spo2Ir,
            avgSdnn: avgSdnn,   // non-sleep (HRV) field: preserved as-is
            energyCoverageSeconds: energyCoverageSeconds,
            skinTempC: skinTempC, // non-sleep (thermal) field: preserved as-is (#1636)
            // MOVES with the sleep columns, unlike the others here: it describes how the very stage
            // figures being taken were derived, so leaving `self`'s behind would caption the source's
            // hypnogram with the import's staging — and an import's is always nil. (#1801)
            sleepHrOnly: source.sleepHrOnly
        )
    }

    /// Applies the stage totals re-derived from a user-edited session while retaining fields that stages
    /// cannot truthfully recompute, such as disturbances and overnight vitals.
    func takingEditedSleepFields(from source: SleepStageTotals.DailySleep) -> DailyMetric {
        DailyMetric(
            day: day,
            totalSleepMin: source.totalSleepMin,
            efficiency: source.efficiency,
            deepMin: source.deepMin,
            remMin: source.remMin,
            lightMin: source.lightMin,
            disturbances: disturbances,
            restingHr: restingHr,
            avgHrv: avgHrv,
            recovery: recovery,
            strain: strain,
            exerciseCount: exerciseCount,
            spo2Pct: spo2Pct,
            skinTempDevC: skinTempDevC,
            respRateBpm: respRateBpm,
            steps: steps,
            activeKcalEst: activeKcalEst,
            spo2Red: spo2Red,
            spo2Ir: spo2Ir,
            avgSdnn: avgSdnn,
            energyCoverageSeconds: energyCoverageSeconds,
            skinTempC: skinTempC,
            // Explicitly nil, not carried (#1801): these stage figures came from `SleepStageTotals`, which
            // records no derivation, and the night they describe was hand-edited. Keeping `self`'s flag
            // would caption the user's own hypnogram with how the SUPERSEDED one was staged — a claim
            // nothing here can attribute. Nil is what the caption already reads as "not known".
            sleepHrOnly: nil
        )
    }

    /// Preserve non-sleep outcomes while making an explicitly deleted wake-day absent from sleep-facing
    /// cards and series.
    func clearingSleepFields() -> DailyMetric {
        DailyMetric(
            day: day,
            totalSleepMin: nil,
            efficiency: nil,
            deepMin: nil,
            remMin: nil,
            lightMin: nil,
            disturbances: nil,
            restingHr: restingHr,
            avgHrv: avgHrv,
            recovery: recovery,
            strain: strain,
            exerciseCount: exerciseCount,
            spo2Pct: spo2Pct,
            skinTempDevC: skinTempDevC,
            respRateBpm: respRateBpm,
            steps: steps,
            activeKcalEst: activeKcalEst,
            spo2Red: spo2Red,
            spo2Ir: spo2Ir,
            avgSdnn: avgSdnn,
            energyCoverageSeconds: energyCoverageSeconds,
            skinTempC: skinTempC, // non-sleep (thermal) field: preserved as-is (#1636)
            // Goes with the sleep columns it describes: with no stages left there is no staging to
            // caption. (#1801)
            sleepHrOnly: nil
        )
    }
}
