import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension AnalysisProfileSource {
    /// The wearer's body as this source holds it, 0 and "" read as missing.
    var body: BodyDetails {
        BodyDetails(weightKg: weightKg, heightCm: heightCm, ageYears: age, sex: sex, maxHeartRate: hrMaxOverride)
    }
}

/// On-device "intelligence": computes recovery / day-strain / sleep from the raw strap streams using
/// the same model shape WHOOP uses (HRV vs personal baseline ~60%, resting HR ~20%, sleep ~15%,
/// respiration ~5%; strain 0–21 from cardiovascular load). This is what makes NOOP independent of
/// WHOOP's cloud , for any day the strap collected raw data with NOOP connected, NOOP scores it
/// itself rather than relying on the values WHOOP computed in the imported CSV.
@MainActor
package final class DailyAnalysis {
    /// Observed by the platform before each published change (SwiftUI on Apple).
    package nonisolated let observation = AnalysisObservation()
    /// Text the platform translates.
    let messages: (AnalysisMessage) -> String

    /// Minimum raw HR samples required before a day is scored. Shared by the gate and its diagnostics so
    /// the threshold cannot drift between code paths (RyanBR #1538 parity).
    package nonisolated static let minHrSamples = 200

    /// Per-pass and cumulative telemetry for dirty-day incremental post-loop scoring (T3.2).
    package struct PostLoopIncrementalStats: Sendable, Equatable {
        package var maxHRPeakHrReads = 0
        package var maxHRPeakCacheHits = 0
        package var manualWorkoutRescoreHrReads = 0
        package var manualWorkoutRescoreSkipped = 0
        package var recordedFillCalls = 0
        package var recordedFillSkippedClean = 0
        package var healthspanBodyMetricsReads = 0
        package var healthspanBodyMetricsCacheHits = 0
        package var healthspanHrReads = 0
        package var healthspanDayCacheHits = 0
        package var rhythmAgeGravityReads = 0
        package var rhythmAgeSkipped = 0
        package var hrvDiagDeepSweeps = 0
        package var hrvDiagFastPathSkips = 0

        package var totalPostLoopHrReads: Int {
            maxHRPeakHrReads + manualWorkoutRescoreHrReads + healthspanHrReads
        }

        mutating func accumulate(_ other: PostLoopIncrementalStats) {
            maxHRPeakHrReads += other.maxHRPeakHrReads
            maxHRPeakCacheHits += other.maxHRPeakCacheHits
            manualWorkoutRescoreHrReads += other.manualWorkoutRescoreHrReads
            manualWorkoutRescoreSkipped += other.manualWorkoutRescoreSkipped
            recordedFillCalls += other.recordedFillCalls
            recordedFillSkippedClean += other.recordedFillSkippedClean
            healthspanBodyMetricsReads += other.healthspanBodyMetricsReads
            healthspanBodyMetricsCacheHits += other.healthspanBodyMetricsCacheHits
            healthspanHrReads += other.healthspanHrReads
            healthspanDayCacheHits += other.healthspanDayCacheHits
            rhythmAgeGravityReads += other.rhythmAgeGravityReads
            rhythmAgeSkipped += other.rhythmAgeSkipped
            hrvDiagDeepSweeps += other.hrvDiagDeepSweeps
            hrvDiagFastPathSkips += other.hrvDiagFastPathSkips
        }
    }
    /// Post-loop incremental stats for the most recently executed `analyzeRecent` pass.
    package internal(set) var lastPassIncrementalStats = PostLoopIncrementalStats()
    /// Cumulative post-loop incremental stats across all passes on this retained `DailyAnalysis` instance.
    package internal(set) var cumulativeIncrementalStats = PostLoopIncrementalStats()
    var currentPassIncrementalStats = PostLoopIncrementalStats()

    /// Monotonic generation bumped on every `invalidatePostLoopCaches()` call so post-`await` cache
    /// writebacks from an interleaved pass cannot overwrite a newer reset.
    var postLoopCacheGeneration: UInt64 = 0
    var workoutPeakCache = WorkoutPeakCache()
    var manualWorkoutRescoreCache = ManualWorkoutRescoreCache()
    var recordedWorkoutFillCache = RecordedWorkoutFillCache()
    var healthspanBodyFatCache = HealthspanBodyFatCache()
    var healthspanZoneCache = HealthspanZoneCache()
    var rhythmAgeNoDataCache: RhythmAgeNoDataCacheKey?

    /// Clear all in-memory post-loop caches (called on full non-reuse passes and data deletes).
    package func invalidatePostLoopCaches() {
        postLoopCacheGeneration &+= 1
        workoutPeakCache.reset()
        manualWorkoutRescoreCache.reset()
        recordedWorkoutFillCache.reset()
        healthspanBodyFatCache.reset()
        healthspanZoneCache.reset()
        rhythmAgeNoDataCache = nil
    }

    /// True when every calendar day from `startDay` through `endDay` inclusive is present in `reusedDays`.
    package static let analysisLastRunKey = "noop.analysisMaintenance.lastRun"

    package enum AnalysisMaintenancePhase: Equatable {
        case idle
        case checking
        case migrating(from: Int, to: Int)
        /// A slice of the rebuild is done and the rest is owed.
        case paused
        case completed(Date)
        case failed(String)
    }

    package let dayActivityWorker: DayActivityWorker

    let repo: any AnalysisDataServices
    let profile: any AnalysisProfileSource
    /// The CANONICAL id under whose `-noop` sibling this engine WRITES the computed daily rows, and from
    /// which it reads the imported-only baseline (`hist`). STABLE on "my-whoop", it must NOT follow the
    /// active strap, or a remove+re-add would orphan the computed history banked under the canonical id
    /// (the #814 follow-up union model). The engine still reads + scores a re-added strap's RAW streams:
    /// per-day owner resolution (`resolveDayOwner`) reads the registry's OWN active id directly (`regActiveId`
    /// below) and pulls each day's raw under the resolved owner, then persists the result to this STABLE
    /// canonical `-noop` sibling. The Repository's union read then surfaces both the canonical computed
    /// history and the active strap's live data together. So this never moves after construction.
    let deviceId: String

    package var results: [Computed] = [] { willSet { observation.willChange() } }      // newest first
    package var computing = false { willSet { observation.willChange() } }
    package var note: String? { willSet { observation.willChange() } }
    package internal(set) var analysisRecipeVersion = 0 { willSet { observation.willChange() } }
    package internal(set) var analysisMaintenancePhase: AnalysisMaintenancePhase = .idle { willSet { observation.willChange() } }
    /// Live progress of the running pass, or nil when none is in flight. See `AnalysisProgress` for why a
    /// spinner was not enough. Written once per day (plus one per surrounding stage) from the detached
    /// scan through a main-actor hop, so it costs one published write per ~15 s of work.
    package internal(set) var analysisProgress: AnalysisProgress? { willSet { observation.willChange() } }

    /// Accept a progress step, refusing any that would move the day counter BACKWARDS. Each step hops to
    /// the main actor as its own `Task`, and separate tasks carry no ordering guarantee between them — so
    /// without this a late-delivered step could make the bar and the day number jump back, which reads as
    /// the pass restarting. The stage is allowed to advance freely; only the day counter is monotonic.
    package func noteAnalysisProgress(_ next: AnalysisProgress) {
        if let current = analysisProgress, current.stage == next.stage,
           next.completedDays < current.completedDays { return }
        analysisProgress = next
    }

    package enum AnalysisReason: Int, Sendable {
        case rawMutation = 0
        case ownerChange = 1
        case timestampHeal = 2
        case effortMigration = 3
        case semanticChange = 4
    }

    /// The shape of the pass that SETTLES an outstanding re-score debt (#1538), as a value so the choice
    /// is pinned by a test rather than left as four defaults at a call site.
    ///
    /// A debt is recorded in two situations, and this has to be right for both:
    ///
    ///  • the post-offload pass was DEFERRED because the app was backgrounded. That pass would have run
    ///    as `skipIfUnchanged: true, allowDayReuse: true` — a completed offload is a pure raw-data change
    ///    in specific days, which is exactly what the per-day fingerprint resolves.
    ///  • a pass was KILLED partway. It wrote no fingerprints (they are written at the end), so the days
    ///    it would have re-derived still carry their previous ones and are re-derived again on the next
    ///    pass if — and only if — their raw inputs actually moved.
    ///
    /// So: FORCED, because the debt is already the answer to "is there work?" and gating on the whole-
    /// window fingerprint would ask it again. But with day reuse ALLOWED, because the debt says work
    /// exists SOMEWHERE in the window, never that all 21 days must be re-derived from raw.
    ///
    /// Settling with `allowDayReuse: false` — the previous behaviour, inherited from the defaults — turned
    /// every foreground entry after a background sync into a full 21-day re-derivation, and on a library
    /// where a pass exceeded the background budget the policy then applied (replaced by CPU pacing in
    /// upstream #2296) that was self-sustaining: the long pass kept `lastCompletedPassSeconds` over budget,
    /// so the next background offload deferred again, recorded another debt, and the next foreground entry
    /// paid the full cost again. The wearer saw the app re-analysing every single time they opened it, with
    /// nothing having changed.
    package nonisolated static func deferredRescorePlan()
        -> (force: Bool, skipIfUnchanged: Bool, allowDayReuse: Bool, reason: AnalysisReason) {
        (force: true, skipIfUnchanged: false, allowDayReuse: true, reason: .rawMutation)
    }

    private struct PendingAnalysis {
        package var maxDays: Int
        package var force: Bool
        package var skipIfUnchanged: Bool
        package var allowDayReuse: Bool
        package var reason: AnalysisReason
        package var affectedLower: Int?
        package var affectedUpper: Int?
        /// #2238: the caller's own name for the trace. Kept only while every coalesced request agrees, so
        /// a merged pass never reports one caller's name for another's work.
        package var triggerLabel: String?
        package var waiters: [CheckedContinuation<Void, Never>]
        package var affectedInterval: Range<Int>? {
            guard let affectedLower, let affectedUpper, affectedLower < affectedUpper else { return nil }
            return affectedLower..<affectedUpper
        }

        package mutating func merge(maxDays: Int, force: Bool, skipIfUnchanged: Bool,
                            allowDayReuse: Bool, reason: AnalysisReason,
                            affectedUTCInterval: Range<Int>?, triggerLabel: String? = nil,
                            waiter: CheckedContinuation<Void, Never>? = nil) {
            if self.triggerLabel != triggerLabel { self.triggerLabel = nil }
            self.maxDays = max(self.maxDays, maxDays)
            self.force = self.force || force
            // A coalesced pass may only use an optimisation when every request permits it.
            self.skipIfUnchanged = self.skipIfUnchanged && skipIfUnchanged
            self.allowDayReuse = self.allowDayReuse && allowDayReuse
            if reason.rawValue > self.reason.rawValue { self.reason = reason }
            // Without a span a request is about every day of its window, and so is any it is joined with.
            if let range = affectedUTCInterval, let lower = affectedLower, let upper = affectedUpper {
                affectedLower = min(lower, range.lowerBound)
                affectedUpper = max(upper, range.upperBound)
            } else {
                affectedLower = nil
                affectedUpper = nil
            }
            if let waiter { waiters.append(waiter) }
        }
    }

    private var pendingAnalysis: PendingAnalysis?
    private var analysisRunnerActive = false
    /// Callers of `waitForAnalysisQueueToDrain`, resumed when the runner stops.
    private var analysisDrainWaiters: [CheckedContinuation<Void, Never>] = []
    /// Data deletes in progress. While one runs no pass starts, and the pass it found running writes nothing.
    private var dataDeletesInFlight = 0
    /// The span the running pass is about, nil when it is about its whole window.
    private var runningPassInterval: Range<Int>?
    /// The running pass's flag a data delete raises; nil when no pass runs.
    var runningPassAbandon: RescorePassAbandon?
    /// `withScoringHeld` callers waiting for the running pass to end.
    private var passEndWaiters: [CheckedContinuation<Void, Never>] = []
    /// Launches the re-score `withScoringHeld` owes once the last delete is done, over `maxDays`. A test
    /// replaces it to read the window instead of running the pass.
    package lazy var launchRescoreAfterDataDelete: (Int) -> Void = { [weak self] days in
        Task { await self?.analyzeRecent(maxDays: days, force: true, triggerLabel: "data-delete") }
    }
    /// True while a data delete holds scoring off.
    package var isScoringHeldForDataDelete: Bool { dataDeletesInFlight > 0 }
    /// Passes that returned without finishing their work (no store, no metric config, any read or write that failed),
    /// so the rebuild can tell a scored history from one that was not.
    var unfinishedPasses = 0
    /// THE rule for what a pass may say is done: everything, or nothing. `before` is the count when it began.
    func certifies(since before: Int) -> Bool { unfinishedPasses == before }
    /// A read that a score or a stored fact rests on. Nil when it failed: then the pass ends where it is, writes nothing more and is
    /// owed. What could not be read is not absent.
    func input<T>(_ read: () async throws -> T) async -> T? {
        do { return try await read() }
        catch {
            host.diagnostic("score inputs unavailable", domain: nil)
            unfinishedPasses += 1
            return nil
        }
    }
    var analysisMaintenanceTask: Task<Bool, Never>?
    /// While the daily step of a rebuild runs its pieces (`runDailyHistoryPass`).
    var isRebuildingHistory = false
    /// #899 heal bound: true while the last heal already re-armed a rescore, so a heal firing again on
    /// the very next pass cannot re-arm a second time (the Android twin is hard-bounded to exactly one
    /// re-pass; this mirrors it). Reset by any pass whose heal finds nothing, restoring the budget.
    var healRearmedThisCycle = false
    /// Who supplies the dashboard headline for a By-Day row. The By-Day card always shows NOOP's OWN
    /// on-device numbers, but the WHOLE-DASHBOARD value for the same day can come from an IMPORTED row
    /// that won the per-day merge (imports win field-by-field over computed , see StoreReader.mergeDaily).
    /// We resolve the REAL provenance so the card's badge tells a strap-scored night apart from an
    /// imported one, instead of always claiming "NOOP-computed". (Sleep overhaul §2.6 honesty fix.)
    package enum DaySource: Equatable {
        /// NOOP scored this day itself from the raw strap streams; no import covers it.
        case computed
        /// A WHOOP export covers this day and wins the dashboard merge.
        case whoopImport
        /// An Apple Health import covers this day and wins the dashboard merge.
        case appleHealth

        /// The short token for the per-day strap-log diagnostic (privacy-safe; no device ids leak).
        package var logToken: String {
            switch self {
            case .computed:    return "computed"
            case .whoopImport: return "imported:whoop"
            case .appleHealth: return "imported:apple"
            }
        }

        /// Resolve a day's provenance from the imported day-key sets. A WHOOP export covering the day
        /// WINS the dashboard merge over our computed row (imports win field-by-field , Repository
        /// .mergeDaily), so it takes precedence; Apple Health is next; otherwise the day is purely
        /// computed. WHOOP-over-Apple matches the merge's source priority (whoopImport 0 < appleHealth 2
        /// in DailyMetricSource.vitalPriority). Pure + set-based so it's unit-tested directly and is the
        /// SAME logic `analyzeRecent` ships. Mirrors the Android `DailyAnalysis.daySourceToken`. (§2.6)
        package static func classify(day: String, importedWhoopDays: Set<String>,
                             appleHealthDays: Set<String>) -> DaySource {
            if importedWhoopDays.contains(day) { return .whoopImport }
            if appleHealthDays.contains(day) { return .appleHealth }
            return .computed
        }
    }
    package struct Computed: Identifiable {
        package let day: String
        package let recovery: Double?
        package let strain: Double?
        package let sleepMin: Double?
        package let hrv: Double?
        package let rhr: Int?
        /// REAL provenance of the day's dashboard headline (computed vs an import that won the merge), so
        /// the By-Day badge is honest. Defaults to `.computed` (the engine always writes a computed row);
        /// set per day from the imported day-key sets resolved in `analyzeRecent`.
        package var source: DaySource = .computed
        /// Charge (recovery) confidence for the day. Defaults `.solid` for a strap-scored night (the gauge
        /// already gates on the HRV baseline being usable); a day scored from an import has that of `ImportRecovery`.
        package var confidence: ScoreConfidence = .solid
        /// SHARED CONTRACT (engine <-> UI): the ordered "what shaped it" Charge driver list, biggest mover
        /// first. One row per term that actually fed the score (`RecoveryScorer.chargeDrivers`); empty when
        /// there is no score (cold-start) or for a non-strap row whose drivers we don't recompute. The UI
        /// renders one row per driver under the Charge ring and gates gracefully when this is empty.
        package var drivers: [ChargeDriver] = []
        /// The night's skin temperature expressed as a RELATIVE deviation from the personal baseline
        /// (`RecoveryScorer.skinTempRelative`), or nil when no deviation is available. Surfaced as
        /// "+0.3 C vs your normal" with a relative tier tag; never a fake clinical absolute.
        package var skinTempRel: SkinTempRelative? = nil
        package var id: String { day }
    }

    /// The platform the pass runs on: its settings snapshot, the strap log, the values that survive a
    /// relaunch and the background budget (`AnalysisHost`). Every per-day diagnostic goes to its
    /// `diagnostic(_:domain:)`, which on iOS and macOS feeds the SAME shareable strap log the user already
    /// exports (PII-scrubbed by `LiveState.append(log:)`). Each line is a concise, counts-only summary
    /// ("sleep day=… totalSleepMin=… matched=… source=…") so the next bug report ships proof of what was
    /// computed per day (Sleep overhaul §2.5), optionally tagged with the TestDomain so the Sleep/Battery
    /// emitters land under their profile tag.
    package let host: AnalysisHost
    /// Sessions already reported by the "sleep motion: none persisted" line this launch.
    var loggedMissingMotionStarts: Set<Int> = []

    package init(services repo: any AnalysisDataServices, profile: any AnalysisProfileSource, deviceId: String,
                host: AnalysisHost, messages: @escaping (AnalysisMessage) -> String,
                dayActivityWorker: DayActivityWorker = DayActivityWorker()) {
        self.repo = repo; self.profile = profile; self.deviceId = deviceId; self.host = host
        self.messages = messages; self.dayActivityWorker = dayActivityWorker
    }

    // NOTE (#814 union-model follow-up): the engine intentionally has NO `adoptActiveDeviceId`. Its write
    // target (`deviceId + "-noop"`) and imported-baseline read (`hist` under `deviceId`) stay STABLE on the
    // canonical "my-whoop" so a remove+re-add never orphans the computed history. The active strap's raw is
    // still read + scored per day via `resolveDayOwner` (which uses the registry's own active id), and the
    // result lands on the canonical `-noop` sibling; the Repository unions the canonical history with the
    // active strap's live data at read time.

    /// Whether a pass may skip days whose persisted fingerprint still matches, unless the caller says
    /// otherwise. TRUE — reuse is the default, and refusing it is the thing that must be stated.
    ///
    /// It was false, which made the whole `dayScanFingerprint` / `analysisInputRevision` mechanism
    /// (v38–v40) unreachable from all but two of eleven call sites. Measured on a real 2.8 GB library:
    /// `day-skip: scanned=21 reused=0 of 21`, 2261 s per pass — while 15 of the last 17 days had a stored
    /// `inputRevision` byte-identical to the current one and would every one of them have been reused.
    /// A pass that long cannot drain its own queue: triggers arrive every few minutes, so the next request
    /// is always already waiting, and `runAnalysisQueue` starts the next full re-derivation 47 ms after
    /// finishing the last one. The app analyses continuously and never finishes.
    ///
    /// Upstream does not have this problem because its in-memory `AnalyzeRecentDayCache` (#1005) is
    /// UNCONDITIONAL. This fork replaced it with something better — persisted, survives relaunch,
    /// invalidated by the write side rather than a session key — and then put it behind an opt-in
    /// nobody opted into.
    ///
    /// Safe as a default because the fingerprint sees every mutation that can change a day's score:
    /// raw ingest (`StreamStore.insert`), sleep edits (`applySleepEdit` / `applySleepGroupEdit` /
    /// `deleteSleepSession`), the timestamp heal, a device wipe or re-point (`markAnalysisDeviceChanged`),
    /// and — through `semanticSignature` — every scoring toggle, profile field and baseline epoch.
    ///
    /// The ONE thing it cannot see is a workout mutation: `upsertWorkouts` / `deleteWorkout` deliberately
    /// do not mark their days, because the analysis pass itself deletes and re-inserts detected workouts
    /// in the window it just scored — marking there would have every pass invalidate its own output and
    /// destroy reuse permanently. So the workout-edit callers pass `false` explicitly; see `WorkoutsView`.
    package nonisolated static let dayReuseDefault = true
    /// UserDefaults key for the #836 idle-tick gate: the `(count:maxTs)` HR fingerprint the last completed
    /// `analyzeRecent` scored against. A non-forced tick whose current fingerprint equals this skips the
    /// 21-day rescore; cleared implicitly by any HR insert/delete (the fingerprint moves), so it self-heals.
    /// Public so a host that keeps its bookkeeping elsewhere (the Android core) can name the one key that has to
    /// outlive the process.
    package static let analyzeWatermarkKey = "noop.analyzeWatermark"
    /// Compute on-device scores for each of the last `maxDays` that actually has raw HR data.
    /// Personal baselines (HRV / resting HR) are folded from the imported history, so even the first
    /// live night can be scored against your norm.
    /// `allowDayReuse` — may this pass skip days whose raw inputs have not moved (#launch-rescore)?
    ///
    /// DELIBERATELY NOT `!force`. The two answer different questions, and conflating them gets one of
    /// them wrong: `force` says "run even if the whole-history watermark is unchanged", while this says
    /// "the change you are reacting to is one the per-day fingerprint can SEE". A completed offload is
    /// both — forced, and a pure raw-data change — so tying reuse to `!force` left every strap sync
    /// re-deriving all 21 days, which is most of the cost on a real install.
    ///
    /// Pass `true` only where the change is raw-data-shaped: a completed offload (new samples land under
    /// a device id, in specific days) and an active-device re-point (the owner is part of the
    /// fingerprint). Leave it `false` — the default, so an unaware future caller lands on the safe side —
    /// wherever the change is INVISIBLE in the raw streams: a sleep or workout edit, an import, a
    /// baseline recalibrate, an HRV/stager settings flip, the timestamp heal, the one-shot Effort
    /// rescore, and the manual "recompute" button (a user asking for a recompute should get one).
    package func analyzeRecent(maxDays: Int = 21, force: Bool = true, skipIfUnchanged: Bool = false,
                       allowDayReuse: Bool = DailyAnalysis.dayReuseDefault,
                       reason: AnalysisReason = .semanticChange,
                       affectedUTCInterval: Range<Int>? = nil, triggerLabel: String? = nil) async {
        await withCheckedContinuation { waiter in
            if pendingAnalysis != nil {
                pendingAnalysis!.merge(maxDays: maxDays, force: force,
                                       skipIfUnchanged: skipIfUnchanged,
                                       allowDayReuse: allowDayReuse, reason: reason,
                                       affectedUTCInterval: affectedUTCInterval,
                                       triggerLabel: triggerLabel, waiter: waiter)
            } else {
                pendingAnalysis = PendingAnalysis(
                    maxDays: maxDays, force: force,
                    skipIfUnchanged: skipIfUnchanged, allowDayReuse: allowDayReuse,
                    reason: reason,
                    affectedLower: affectedUTCInterval?.lowerBound,
                    affectedUpper: affectedUTCInterval?.upperBound,
                    triggerLabel: triggerLabel,
                    waiters: [waiter])
            }
            guard !analysisRunnerActive else { return }
            analysisRunnerActive = true
            Task { await self.runAnalysisQueue() }
        }
    }

    /// Runs `work`, a data delete, with no scoring pass writing around it, then re-scores.
    ///
    /// A pass reads its raw data first and writes at the end, so a delete landing in between was undone: the
    /// pass wrote back what it had computed from the rows the delete removed, and with no raw left no later
    /// pass could evict it. Here queued passes are held, the running pass is told to drop its writes (it
    /// stops at its next day, or just before its first write), and `work` runs once that pass has ended. A
    /// pass already writing finishes first and the delete then removes what it wrote. After the last delete
    /// one forced re-score over the default window rebuilds what remains, and the passes held meanwhile run
    /// with it. Adopted from ayiskakov/noop (d57c641bc, f191a0896).
    package func withScoringHeld<T>(_ work: () async throws -> T) async rethrows -> T {
        dataDeletesInFlight += 1
        runningPassAbandon?.raise()
        while computing { await withCheckedContinuation { passEndWaiters.append($0) } }
        defer {
            invalidatePostLoopCaches()
            dataDeletesInFlight -= 1
            if dataDeletesInFlight == 0 { launchRescoreAfterDataDelete(21) }
        }
        return try await work()
    }

    /// Returns once no pass runs and none is queued, including a follow-up a pass queued for itself
    /// (`enqueueFollowup`).
    func waitForAnalysisQueueToDrain() async {
        guard analysisRunnerActive else { return }
        await withCheckedContinuation { analysisDrainWaiters.append($0) }
    }

    private func runAnalysisQueue() async {
        // A held request stays queued; the re-score after the delete restarts the runner and takes it along.
        while dataDeletesInFlight == 0, let request = pendingAnalysis {
            pendingAnalysis = nil
            computing = true
            runningPassAbandon = RescorePassAbandon()
            runningPassInterval = request.affectedInterval
            await performAnalyzeRecent(maxDays: request.maxDays, force: request.force,
                                       skipIfUnchanged: request.skipIfUnchanged,
                                       allowDayReuse: request.allowDayReuse,
                                       reason: request.reason,
                                       affectedUTCInterval: request.affectedInterval,
                                       triggerLabel: request.triggerLabel)
            runningPassInterval = nil
            computing = false
            let dropped = runningPassAbandon?.isRaised == true
            runningPassAbandon = nil
            let ended = passEndWaiters
            passEndWaiters = []
            ended.forEach { $0.resume() }
            // A pass dropped for a data delete did not do its work. It goes back in the queue whole, window and
            // callers included, so the delete's re-score takes it along: a dropped 4,000-day heal must not come
            // back as 21 days, and its caller must not see it as done.
            guard dropped else {
                request.waiters.forEach { $0.resume() }
                continue
            }
            if pendingAnalysis != nil {
                pendingAnalysis!.merge(maxDays: request.maxDays, force: request.force,
                                       skipIfUnchanged: request.skipIfUnchanged,
                                       allowDayReuse: request.allowDayReuse, reason: request.reason,
                                       affectedUTCInterval: request.affectedInterval,
                                       triggerLabel: request.triggerLabel)
                pendingAnalysis!.waiters += request.waiters
            } else {
                pendingAnalysis = request
            }
        }
        analysisRunnerActive = false
        guard pendingAnalysis == nil else { return }
        let drained = analysisDrainWaiters
        analysisDrainWaiters = []
        drained.forEach { $0.resume() }
    }

    /// Queue an engine-internal corrective pass without detaching an untracked Task. The active queue
    /// consumes it after the current generation and retains the same conservative merge rules. A pass
    /// about a span corrects only days it scored, so the corrective one is about that span too.
    func enqueueFollowup(maxDays: Int, reason: AnalysisReason) {
        if pendingAnalysis != nil {
            pendingAnalysis!.merge(maxDays: maxDays, force: true,
                                   skipIfUnchanged: false, allowDayReuse: false,
                                   reason: reason, affectedUTCInterval: runningPassInterval)
        } else {
            pendingAnalysis = PendingAnalysis(maxDays: maxDays, force: true,
                                              skipIfUnchanged: false, allowDayReuse: false,
                                              reason: reason, affectedLower: runningPassInterval?.lowerBound,
                                              affectedUpper: runningPassInterval?.upperBound,
                                              triggerLabel: nil, waiters: [])
        }
    }

    func publishResults(_ scoredDays: [Computed]) {
        results = scoredDays
        note = scoredDays.isEmpty
            ? "No scored nights yet. Wear the strap with NOOP connected overnight and the engine will score your charge, effort and rest itself, no WHOOP cloud required."
            : nil
    }
}

/// Raised by a data delete while a pass runs; read by the pass's day loop, which runs off the main actor,
/// and just before its first write.
final class RescorePassAbandon: @unchecked Sendable {
    private let lock = NSLock()
    private var raised = false
    var isRaised: Bool { lock.lock(); defer { lock.unlock() }; return raised }
    func raise() { lock.lock(); raised = true; lock.unlock() }
}
