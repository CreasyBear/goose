#if os(iOS)
import Foundation
import CoreFoundation
import StrandCore
@preconcurrency import HealthKit
import WhoopProtocol
import UIKit
import WhoopStore
import StrandAnalytics
import StrandImport

private struct UncheckedHealthKitCompletion: @unchecked Sendable {
    let call: () -> Void
}

/// Two-way Apple Health bridge for the iOS app.
///
/// iOS has HealthKit (macOS does not), so the iOS target can do far more than parse a static export:
/// it reads the user's own Health data live and maps it onto the **same** `WhoopStore` rows the
/// macOS importer produces (under the `apple-health` source id), and it writes NOOP-computed metrics
/// back into Apple Health. Everything stays on-device and strictly opt-in.
@MainActor
final class HealthKitBridge: ObservableObject {

    enum AuthState: Equatable {
        case unknown, unavailable, denied, authorized, requestFailed
        /// The build can't talk to HealthKit at all: it was re-signed (free Apple ID / AltStore /
        /// Sideloadly) WITHOUT the `com.apple.developer.healthkit` entitlement, so the framework is
        /// present but the app can never read/write Health and can never appear under
        /// Settings › Health › Data Access & Devices. Distinct from `.denied` (entitled build, user
        /// said no) and `.unavailable` (no HealthKit hardware) so the UI can route to the honest
        /// file/Shortcuts import path instead of giving impossible Settings instructions (#348).
        case entitlementMissing
    }

    @Published private(set) var auth: AuthState = .unknown
    @Published private(set) var lastSync: Date?
    @Published private(set) var syncing = false
    /// Coalesces a fresh-data notification that arrives while another HealthKit pass owns the bridge.
    /// Without this, a strap offload finishing during the foreground read/write pass was deferred until
    /// the next app open even though the newly-banked rows were already available locally.
    private var writeBackPending = false
    /// How many days the last COMPLETED sync covered, so an observer wake can tell whether a sync that
    /// just ran already read its window. Paired with `lastSync` (the time). Reset to 0 by a failed sync,
    /// so a failure never lets a later wake be skipped on the strength of it.
    private var lastSyncDays = 0
    /// How long an observer wake will accept a just-completed sync instead of running its own.
    ///
    /// Six sample types carry `enableBackgroundDelivery(frequency: .hourly)`, and two of them —
    /// `.heartRate` and `.activeEnergyBurned` — get new samples continuously on a worn Apple Watch, so in
    /// practice several observers wake within moments of each other every hour. Each wake used to run a
    /// FULL sync: ~15 HealthKit aggregate queries plus a write-back, no matter which type woke it.
    ///
    /// Scoping the queries to the woken type is NOT an option: the rows are upserted with
    /// `ON CONFLICT DO UPDATE SET x = excluded.x` on every column, a full replace, so a sync that skipped
    /// a query would write NULL over that day's stored value and wipe it. Coalescing is safe instead
    /// because it changes nothing about what a sync reads — it only declines to repeat one.
    ///
    /// Skipping is lossless: `sync` re-reads AGGREGATES for a window, so a sync that already covered this
    /// wake's days has ingested its samples. The anchor exists only to name the window (see
    /// `fetchTouchedDayWindow`), which is why it is still advanced on a skip.
    ///
    /// The Android side has had this shape all along — `syncHealthConnectIfStale` gates its Health Connect
    /// import on a staleness interval. This brings iOS in line.
    private static let observerCoalesceWindow: TimeInterval = 15 * 60
    /// The most recent failure surfaced by `sync` / `writeBack`. Cleared on a successful run. UI binds
    /// here so an Apple Health auth revoke, quota hit, or invalid sample is visible instead of silent.
    @Published private(set) var lastError: String?
    var onSyncCommitted: (@MainActor () -> Void)?

    private let store = HKHealthStore()
    /// Source id imported HealthKit data lands under (matches `AppModel.appleDeviceId`).
    private let appleDeviceId: String
    private let coordinator: GooseStoreCoordinator
    private let defaults: UserDefaults
    private let clock: GooseClock
    private var requesting = false
    var intakePaused = false
    private var readAccessible: Bool { !intakePaused && auth == .authorized && GooseWriterAdmission.shared.acceptsLiveWork }
    private static let readTypeSignatureKey = "noop.health.readTypeSignature"
    private var writeTypes: Set<HKSampleType> { HealthAccess.shareTypes }

    init(appleDeviceId: String, coordinator: GooseStoreCoordinator, defaults: UserDefaults = .standard,
         now: (@Sendable () -> Date)? = nil) {
        self.appleDeviceId = appleDeviceId
        self.coordinator = coordinator
        self.defaults = defaults
        clock = now.map {
            GooseClock(now: $0, zone: { GooseClock.defaultHostZone(at: $0) }, source: .fixed, sessionRevision: 0, mode: .live)
        } ?? coordinator.sessionClock
        if !HKHealthStore.isHealthDataAvailable() { auth = .unavailable }
        else if Self.entitlement.blocksRequests { auth = .entitlementMissing }
    }

    /// A completed request permits a read attempt. HealthKit does not disclose individual read grants.
    func requestAuthorization() async {
        guard !requesting, !intakePaused, !Task.isCancelled, GooseWriterAdmission.shared.acceptsLiveWork else { return }
        guard auth != .unavailable, auth != .entitlementMissing else { return }
        requesting = true
        defer { requesting = false }
        let generation = GooseWriterAdmission.shared.generation
        do {
            try await store.requestAuthorization(toShare: writeTypes, read: HealthAccess.readTypes)
            guard !Task.isCancelled, !intakePaused, GooseWriterAdmission.shared.isCurrent(generation) else { return }
            auth = .authorized
            defaults.set(true, forKey: Self.readTypeSignatureKey + ".optedIn")
        } catch {
            guard !Task.isCancelled, !intakePaused, GooseWriterAdmission.shared.isCurrent(generation) else { return }
            auth = (error as? HKError)?.code == .errorAuthorizationDenied ? .denied : .requestFailed
            lastError = error.localizedDescription
        }
    }

    func refreshAuthIfPreviouslyGranted() async {
        guard auth == .unknown, GooseWriterAdmission.shared.acceptsLiveWork else { return }
        let generation = GooseWriterAdmission.shared.generation
        let optedIn = defaults.bool(forKey: Self.readTypeSignatureKey + ".optedIn")
            || defaults.string(forKey: Self.readTypeSignatureKey) != nil
        let status: HealthAccess.Status = optedIn ? .available : await HealthAccess.currentStatus()
        guard !Task.isCancelled, !intakePaused, GooseWriterAdmission.shared.isCurrent(generation), auth == .unknown else { return }
        if status == .available { auth = .authorized }
    }

    // MARK: - Live delivery (continuous ingestion)

    /// The QUANTITY types we want a live observer + hourly background delivery on. This is the subset of
    /// `quantityReadIds` that actually feeds Charge/Rest/Effort/Fitness Age, so a watch-only user's numbers
    /// refresh on their own rather than only when the app is foregrounded. `enableLiveDelivery` observes
    /// these plus sleep and workouts; this list is not the whole observed set.
    /// We deliberately do NOT observe the body-composition reads (weight/BMI/etc.) — those don't move a
    /// score and a manual weigh-in shouldn't wake the app every hour.
    private static let liveQuantityIds: [HKQuantityTypeIdentifier] = [
        .heartRateVariabilitySDNN, .restingHeartRate, .activeEnergyBurned, .heartRate, .vo2Max
    ]

    /// Long-lived observer queries, retained so HealthKit doesn't tear them down. Keyed by the sample
    /// type's identifier so a second `enableLiveDelivery()` call replaces rather than duplicates.
    private var observerQueries: [String: HKObserverQuery] = [:]

    /// Register one `HKObserverQuery` per scored read type and turn on hourly background delivery, so
    /// new Apple Watch data is ingested continuously. Each observer's update handler runs an anchored
    /// delta sync of just the affected window and then calls HealthKit's completion handler (required —
    /// HealthKit stops delivering to an observer that never acknowledges). Idempotent and guarded behind
    /// `auth == .authorized`; safe to call from several entry points.
    func enableLiveDelivery() {
        guard readAccessible, observerQueries.isEmpty, HKHealthStore.isHealthDataAvailable() else { return }

        var types: [HKSampleType] = []
        for id in HealthKitBridge.liveQuantityIds {
            if let t = HKObjectType.quantityType(forIdentifier: id) { types.append(t) }
        }
        if let sleep = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) { types.append(sleep) }
        // Workouts, for the same reason the scored reads are here: without an observer a Watch workout
        // reached NOOP only at the next foreground open, or whenever an unrelated type happened to wake
        // the app, so up to an hour late and sometimes longer (#2265).
        //
        // The lag is not only cosmetic. A strap offload can score, detect a bout and write it to Apple
        // Health entirely in the background while the Watch workout covering the same session is still
        // unknown here, so the overlap check that would have suppressed that bout has nothing to compare
        // against, and the wearer is asked to confirm a session the Watch already recorded.
        //
        // Nothing else needs widening: the loop below is already over `HKSampleType`, and
        // `collectWorkouts` already filters on `notNoopAuthored`, so a workout THIS app wrote cannot wake
        // it into re-importing its own row.
        //
        // This NARROWS the race rather than closing it. An observer wake is not instantaneous, so an
        // offload that completes inside the wake latency still sees no Apple workout. Whether HealthKit
        // honours background delivery on `workoutType` at the quantity-type cadence is also unverified,
        // and unverifiable off-device: HealthKit has no simulator support.
        types.append(HKObjectType.workoutType())

        for type in types {
            let key = type.identifier
            let observer = HKObserverQuery(sampleType: type, predicate: nil) { [weak self] _, completion, _ in
                // HealthKit invokes this on a background queue. Hop to the main actor (the bridge is
                // @MainActor and `sync` mutates published state), run the incremental catch-up, then
                // ALWAYS call completion so HealthKit keeps delivering. We don't tie completion to sync
                // success: a transient store error shouldn't make HealthKit think we never handled the
                // update and back off — the next foreground catch-up will reconcile.
                guard let self else { completion(); return }
                let finish = UncheckedHealthKitCompletion(call: completion)
                Task { @MainActor in
                    await self.syncFromObserver(type: type)
                    finish.call()
                }
            }
            store.execute(observer)
            observerQueries[key] = observer

            // Hourly is the finest cadence HealthKit honours for most types and is plenty for daily
            // aggregate scores. Failure here is non-fatal: the foreground catch-up still backfills.
            store.enableBackgroundDelivery(for: type, frequency: .hourly) { _, _ in }
        }
    }

    /// Drive an incremental sync off an observer wake. We use an `HKAnchoredObjectQuery` per type to
    /// learn the span of days touched since we last looked (persisting the anchor so the same samples
    /// aren't walked twice and nothing between wakes is missed), then re-aggregate just that day window
    /// via the existing `sync(days:)` path. Re-aggregating the window (rather than the deltas alone)
    /// keeps every per-day average correct and idempotent — `sync` upserts are keyed by day.
    private func syncFromObserver(type: HKSampleType) async {
        guard readAccessible else { return }
        let generation = GooseWriterAdmission.shared.generation
        let sample = clock.snapshot()
        guard let (touched, newAnchor) = try? await fetchTouchedDayWindow(type: type, sample: sample) else { return }
        guard readAccessible, GooseWriterAdmission.shared.isCurrent(generation) else { return }
        // No new samples since the last anchor (a spurious wake): nothing to ingest, so advancing the
        // anchor now loses nothing and skips a redundant re-query next wake.
        guard let touched else {
            if let newAnchor { persistAnchor(newAnchor, for: type) }
            return
        }
        let cal = sample.calendar
        let daysBack = cal.dateComponents([.day], from: cal.startOfDay(for: touched),
                                          to: cal.startOfDay(for: sample.instant)).day ?? 0
        // Clamp to a sane window: at least today, and never re-walk more than a month from one wake.
        let window = max(1, min(30, daysBack + 1))
        // A sync completed moments ago and covered at least this wake's window, so a second full pass
        // would burn ~15 HealthKit aggregate queries and a write-back to re-derive rows that sync just
        // wrote. Stand down. This is what collapses the hourly burst of observers into one sync (seven of
        // them since workouts joined the set, #2265 — a count worth not restating as a literal again).
        // FOREGROUND catch-up deliberately does not consult this: an explicit resume should always read.
        // `age >= 0` is not defensive noise. This is WALL-CLOCK time, and it can move backwards — an NTP
        // correction, or a user changing the date. A negative age satisfies `< window`, so every wake would
        // skip; and because `lastSync` is only written by a sync that RAN, the skipping would keep it stale
        // and background Health ingestion would stay dead until a foreground catch-up (which ignores this
        // gate) broke the loop. Cheap to exclude, so exclude it.
        let sinceLastSync = lastSync.map { sample.instant.timeIntervalSince($0) }
        if let age = sinceLastSync, age >= 0, age < Self.observerCoalesceWindow,
           window <= lastSyncDays {
            // Deliberately do NOT advance the anchor here. Samples that landed AFTER that sync's reads but
            // before this wake are not in the store yet, and advancing past them would leave them to be
            // picked up only incidentally — by whatever later sync happens to re-read the same day. Leaving
            // the anchor put means the next wake sees the same window and syncs it for certain. The cost is
            // one more delta query on that wake, which is the cheap half; the ~15 aggregate reads and the
            // write-back are what this is avoiding.
            return
        }
        // Advance the anchor ONLY after the ingestion commits (@bhelm). If sync() bails (another sync holds
        // `syncing`, or the store is unavailable), the anchor stays put so the next wake re-fetches this
        // window and re-ingests — sync re-reads aggregates, so the replay is idempotent.
        if await sync(window: GooseHealthLink.readWindow(now: sample.instant, calendar: cal, days: window), calendar: cal), readAccessible, GooseWriterAdmission.shared.isCurrent(generation), let newAnchor {
            persistAnchor(newAnchor, for: type)
        }
    }

    /// Advance this type's stored anchor over any new samples and return the OLDEST sample date seen,
    /// or nil when there were no new samples. Anchors are persisted in UserDefaults per type so live
    /// deltas are neither re-ingested nor missed across launches. We don't consume the samples here —
    /// `sync(days:)` re-reads the aggregate for the affected window — the anchor's only job is to tell
    /// us how far back the change reached.
    private func fetchTouchedDayWindow(type: HKSampleType, sample: GooseClock.Snapshot) async throws -> (oldest: Date?, newAnchor: HKQueryAnchor?) {
        let key = HealthKitBridge.anchorDefaultsKey(for: type)
        let priorAnchor: HKQueryAnchor? = {
            guard let data = UserDefaults.standard.data(forKey: key) else { return nil }
            return try? NSKeyedUnarchiver.unarchivedObject(ofClass: HKQueryAnchor.self, from: data)
        }()

        // Observer ingestion already caps its re-aggregation window at 31 days. Match that bound
        // here so a fresh anchor does not decode years of Watch samples that cannot be ingested by
        // this path. Explicit historical imports keep their existing query windows, and anchors
        // still advance only after the corresponding aggregate sync commits.
        let cal = sample.calendar
        guard let oldestRelevant = cal.date(byAdding: .day, value: -29,
                                            to: cal.startOfDay(for: sample.instant)) else { return (nil, nil) }
        let predicate = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForSamples(withStart: oldestRelevant, end: nil, options: []),
            Self.notNoopAuthored,
        ])
        return try await store.boundedQuery { finish in
            HKAnchoredObjectQuery(
                type: type, predicate: predicate,
                anchor: priorAnchor, limit: HKObjectQueryNoLimit
            ) { _, samples, _, newAnchor, error in
                if let error { finish(.failure(error)); return }
                // Return the advanced anchor but do NOT persist it here: the caller commits it only after
                // the ensuing sync has actually stored the window (@bhelm). Persisting in this callback,
                // before ingestion was known to run, advanced the cursor past samples a later-bailed
                // sync() never stored — silently losing days for the background/watch-only path.
                let oldest = (samples ?? []).map { $0.startDate }.min()
                finish(.success((oldest, newAnchor)))
            }
        }
    }

    /// Commit a type's advanced HealthKit anchor to UserDefaults. Called only once the sync that consumes
    /// the window has committed (or when there was nothing to ingest), so a bailed sync leaves the prior
    /// anchor in place for the next observer wake to re-fetch. Skips a nil-archive rather than clobber a
    /// good cursor. (@bhelm)
    private func persistAnchor(_ anchor: HKQueryAnchor, for type: HKSampleType) {
        guard let data = try? NSKeyedArchiver.archivedData(withRootObject: anchor, requiringSecureCoding: true) else { return }
        UserDefaults.standard.set(data, forKey: HealthKitBridge.anchorDefaultsKey(for: type))
    }

    /// UserDefaults key for a type's persisted HealthKit anchor. Namespaced so it can't collide with
    /// other app defaults, and keyed by the stable HK identifier so it survives across launches.
    private static func anchorDefaultsKey(for type: HKSampleType) -> String {
        "hkAnchor.v1.\(type.identifier)"
    }

    // MARK: - Read → store

    /// Pull the last `days` of Apple Health into the on-device store under the `apple-health` source,
    /// then write NOOP's own computed metrics back into Health. Safe to call repeatedly (idempotent
    /// upserts keyed by day).
    @discardableResult
    func sync(days: Int = 30) async -> Bool {
        let sample = clock.snapshot(), calendar = sample.calendar
        return await sync(window: GooseHealthLink.readWindow(now: sample.instant, calendar: calendar, days: days), calendar: calendar)
    }

    func sync(window: ClosedRange<Date>, calendar: Calendar) async -> Bool {
        guard readAccessible, !syncing else { return false }
        syncing = true
        defer { finishHealthPass() }
        do {
            let (outcome, generation) = try await coordinator.withStrapStore(.healthKit) { whoop, generation in
                try await (self.sync(whoopStore: whoop, window: window, calendar: calendar), generation)
            }
            if outcome.read {
                await coordinator.onStoreCommitted(generation: generation)
                if outcome.wrote { onSyncCommitted?() }
            }
            return outcome.read
        } catch {
            lastSyncDays = 0
            lastError = String(localized: "Apple Health sync failed: \(error.localizedDescription)")
            return false
        }
    }

    private func sync(whoopStore store: WhoopStore, window: ClosedRange<Date>, calendar cal: Calendar) async throws -> (read: Bool, wrote: Bool) {
        let start = window.lowerBound
        let end = window.upperBound

        var byDay: [String: DayAgg] = [:]
        func agg(_ day: String) -> DayAgg { byDay[day] ?? DayAgg() }
        // #2561 follow-up: every aggregate below feeds an upsert that writes `column = excluded.column`,
        // so a nil from a FAILED read replaces a stored value instead of recording an absence. Each read
        // records its own outcome here and the whole write is held back if any of them failed, because a
        // partial write cannot say which columns it is entitled to overwrite.
        var failedReads: [String] = []
        func note(_ outcome: HealthRead, _ label: String) {
            if outcome == .failed { failedReads.append(label) }
        }

        // Quantity aggregates per day.
        let restingHeartRateRead = try await collect(.restingHeartRate, unit: HKUnit.count().unitDivided(by: .minute()), start: start, end: end, calendar: cal, op: .discreteAverage) { day, v in
            var a = agg(day); a.restingHr = v; byDay[day] = a
        }
        note(restingHeartRateRead, "restingHeartRate")
        let heartRateAvgRead = try await collect(.heartRate, unit: HKUnit.count().unitDivided(by: .minute()), start: start, end: end, calendar: cal, op: .discreteAverage) { day, v in
            var a = agg(day); a.avgHr = v; byDay[day] = a
        }
        note(heartRateAvgRead, "heartRateAvg")
        let heartRateMaxRead = try await collect(.heartRate, unit: HKUnit.count().unitDivided(by: .minute()), start: start, end: end, calendar: cal, op: .discreteMax) { day, v in
            var a = agg(day); a.maxHr = v; byDay[day] = a
        }
        note(heartRateMaxRead, "heartRateMax")
        let heartRateVariabilitySDNNRead = try await collect(.heartRateVariabilitySDNN, unit: .secondUnit(with: .milli), start: start, end: end, calendar: cal, op: .discreteAverage) { day, v in
            var a = agg(day); a.hrv = v; byDay[day] = a
        }
        note(heartRateVariabilitySDNNRead, "heartRateVariabilitySDNN")
        let oxygenSaturationRead = try await collect(.oxygenSaturation, unit: .percent(), start: start, end: end, calendar: cal, op: .discreteAverage) { day, v in
            guard v.isFinite, (0.01...1).contains(v) else { return }
            var a = agg(day); a.spo2 = v * 100; byDay[day] = a
        }
        note(oxygenSaturationRead, "oxygenSaturation")
        let respiratoryRateRead = try await collect(.respiratoryRate, unit: HKUnit.count().unitDivided(by: .minute()), start: start, end: end, calendar: cal, op: .discreteAverage) { day, v in
            var a = agg(day); a.respRate = v; byDay[day] = a
        }
        note(respiratoryRateRead, "respiratoryRate")
        let stepsReadOk = try await collect(.stepCount, unit: .count(), start: start, end: end, calendar: cal, op: .cumulativeSum) { day, v in
            var a = agg(day); a.steps = v; byDay[day] = a
        }
        // Steps is in the ledger as well as behind its own guard below. The guard returns first and so
        // wins the message, but recording it here is what keeps steps covered if that early return is
        // ever removed: the general guard then catches it instead of it silently losing its protection.
        note(stepsReadOk, "stepCount")
        // A failed query is not an empty step history. Stop before upserting AppleDaily: its conflict
        // update replaces the stored count with nil when another Health metric populated that day.
        // The next foreground or observer sync can retry without losing the last good reading.
        guard stepsReadOk != .failed else {
            lastSyncDays = 0
            lastError = String(localized: "Apple Health sync failed: \(String(localized: "Steps"))")
            return (false, false)
        }
        let activeEnergyBurnedRead = try await collect(.activeEnergyBurned, unit: .kilocalorie(), start: start, end: end, calendar: cal, op: .cumulativeSum) { day, v in
            var a = agg(day); a.activeKcal = v; byDay[day] = a
        }
        note(activeEnergyBurnedRead, "activeEnergyBurned")
        let basalEnergyBurnedRead = try await collect(.basalEnergyBurned, unit: .kilocalorie(), start: start, end: end, calendar: cal, op: .cumulativeSum) { day, v in
            var a = agg(day); a.basalKcal = v; byDay[day] = a
        }
        note(basalEnergyBurnedRead, "basalEnergyBurned")
        let vo2MaxRead = try await collect(.vo2Max, unit: HKUnit(from: "ml/kg*min"), start: start, end: end, calendar: cal, op: .discreteAverage) { day, v in
            var a = agg(day); a.vo2max = v; byDay[day] = a
        }
        note(vo2MaxRead, "vo2Max")

        // Body composition — READ-ONLY import under the apple-health source (#20). Weight, lean mass
        // and BMI are point-in-time readings, so take the latest-of-day; body-fat reads fine as a
        // daily average. Body-fat HealthKit gives a 0…1 fraction, scaled to percent like spo2 above.
        let bodyMassRead = try await collect(.bodyMass, unit: .gramUnit(with: .kilo), start: start, end: end, calendar: cal, op: .mostRecent) { day, v in
            var a = agg(day); a.weightKg = v; byDay[day] = a
        }
        note(bodyMassRead, "bodyMass")
        let bodyFatPercentageRead = try await collect(.bodyFatPercentage, unit: .percent(), start: start, end: end, calendar: cal, op: .discreteAverage) { day, v in
            var a = agg(day); a.bodyFatPct = v * 100; byDay[day] = a   // 0…1 → percent
        }
        note(bodyFatPercentageRead, "bodyFatPercentage")
        let leanBodyMassRead = try await collect(.leanBodyMass, unit: .gramUnit(with: .kilo), start: start, end: end, calendar: cal, op: .mostRecent) { day, v in
            var a = agg(day); a.leanMassKg = v; byDay[day] = a
        }
        note(leanBodyMassRead, "leanBodyMass")
        let bodyMassIndexRead = try await collect(.bodyMassIndex, unit: .count(), start: start, end: end, calendar: cal, op: .mostRecent) { day, v in
            var a = agg(day); a.bmi = v; byDay[day] = a
        }
        note(bodyMassIndexRead, "bodyMassIndex")


        // Sleep minutes per day + staged sleep sessions (overlapping intervals unioned across sources).
        var sleepSessions: [CachedSleepSession] = []
        let sleepRead = try await collectSleep(start: start, end: end, calendar: cal) { summary in
            for row in summary.daily {
                var a = agg(row.day)
                a.asleepMin = row.asleepMin; a.deepMin = row.deepMin; a.remMin = row.remMin; a.coreMin = row.coreMin
                byDay[row.day] = a
            }
            sleepSessions = summary.sessions
        }
        note(sleepRead, "sleepAnalysis")

        // #2561 follow-up: hold the whole write back if ANY aggregate read failed. Every upsert below
        // assigns `column = excluded.column`, so writing now would replace each failed metric's stored
        // value with the nil standing in for it. Steps had this guard already; the rest did not, and the
        // clobber is identical for activeKcal, basalKcal, vo2max, avgHr, maxHr and weightKg.
        //
        // The whole pass is held rather than the failed columns dropped, because these rows are built
        // from one `byDay` and the upserts take whole rows: there is no way to say "leave that column
        // alone" without a per-column mask the store does not have. A held pass loses nothing, since the
        // next foreground or observer sync re-reads the same window.
        guard failedReads.isEmpty else {
            lastSyncDays = 0
            lastError = String(localized: "Apple Health sync failed: \(failedReads.joined(separator: ", "))")
            return (false, false)
        }

        // HealthKit cannot distinguish an empty result from newly revoked read access.
        // Retain prior values for columns the pass couldn't observe.
        let firstDay = Self.dayKey(start, calendar: cal), lastDay = Self.dayKey(end, calendar: cal)
        async let cachedApple = store.appleDaily(deviceId: appleDeviceId, from: firstDay, to: lastDay)
        async let cachedMetrics = store.dailyMetrics(deviceId: appleDeviceId, from: firstDay, to: lastDay)
        let (existingApple, existingMetrics) = try await (cachedApple, cachedMetrics)
        let appleByDay = Dictionary(uniqueKeysWithValues: existingApple.map { ($0.day, $0) })
        let metricsByDay = Dictionary(uniqueKeysWithValues: existingMetrics.map { ($0.day, $0) })
        let appleRows = byDay.map { (day, a) in
            let prior = appleByDay[day]
            return AppleDaily(day: day, steps: a.steps.map(Int.init) ?? prior?.steps,
                              activeKcal: a.activeKcal ?? prior?.activeKcal, basalKcal: a.basalKcal ?? prior?.basalKcal,
                              vo2max: a.vo2max ?? prior?.vo2max, avgHr: a.avgHr.map { Int($0.rounded()) } ?? prior?.avgHr,
                              maxHr: a.maxHr.map { Int($0.rounded()) } ?? prior?.maxHr,
                              walkingHr: prior?.walkingHr, weightKg: a.weightKg ?? prior?.weightKg)
        }
        let dmRows = byDay.map { (day, a) in
            let prior = metricsByDay[day]
            let observedSleep = a.asleepMin != nil
            return DailyMetric(day: day, totalSleepMin: a.asleepMin ?? prior?.totalSleepMin, efficiency: prior?.efficiency,
                               deepMin: observedSleep ? a.deepMin : prior?.deepMin,
                               remMin: observedSleep ? a.remMin : prior?.remMin,
                               lightMin: observedSleep ? a.coreMin : prior?.lightMin, disturbances: prior?.disturbances,
                               restingHr: a.restingHr.map { Int($0.rounded()) } ?? prior?.restingHr, avgHrv: nil,
                               recovery: nil, strain: nil, exerciseCount: prior?.exerciseCount,
                               spo2Pct: a.spo2 ?? prior?.spo2Pct, skinTempDevC: prior?.skinTempDevC,
                               respRateBpm: a.respRate ?? prior?.respRateBpm,
                               avgSdnn: a.hrv ?? prior?.avgSdnn, skinTempC: prior?.skinTempC)
        }
        // Flatten to the generic metricSeries the shared Apple Health screen, the Today apple-health
        // sparklines, and the Metric Explorer read from — repo.series(key:source:"apple-health")
        // queries ONLY metricSeries, so without this every tile/chart renders "—" after a successful
        // sync. Reuse the importer's canonical key mapping so the keys match the macOS path exactly.
        // Body composition (weight/body_fat/lean_mass/bmi) now reads live on iOS (#20) and flows
        // through the same metricPoints keys as the file importer. iOS still doesn't collect
        // awake/in-bed minutes, so those stay nil and emit no points — correct.
        let aggregates = byDay.map { (day, a) in
            AppleDailyAggregate(
                day: day,
                restingHr: a.restingHr,
                hrvSDNN: a.hrv,
                spo2Pct: a.spo2,
                respRate: a.respRate,
                avgHr: a.avgHr,
                maxHr: a.maxHr,
                steps: a.steps,
                activeKcal: a.activeKcal,
                basalKcal: a.basalKcal,
                vo2max: a.vo2max,
                weightKg: a.weightKg,
                bodyFatPct: a.bodyFatPct,
                leanMassKg: a.leanMassKg,
                bmi: a.bmi,
                asleepMin: a.asleepMin,
                deepMin: a.deepMin,
                remMin: a.remMin,
                coreMin: a.coreMin
            )
        }
        let points = AppleHealthAggregator.metricPoints(aggregates)
            .map { MetricPoint(day: $0.day, key: $0.key, value: $0.value) }

        // Workouts the user logged in Apple Health (Apple Watch rings, gym apps, etc.). macOS already
        // imports these from a static Health export and Android reads them from Health Connect; iOS now
        // reads them live on-device too, so the platforms reach parity. ON-DEVICE ONLY: this is a plain
        // HealthKit read of workouts NOOP did NOT author, never any cloud/3rd-party API. (#835)
        let storedWorkouts = Dictionary(try await store.workouts(deviceId: appleDeviceId, from: Int(start.timeIntervalSince1970),
                                                                 to: Int(end.timeIntervalSince1970), limit: Int.max).map { ("\($0.startTs) \($0.sport)", $0) },
                                        uniquingKeysWith: { first, _ in first })
        // As for the days above: what this read did not find or could not read stays as it is stored.
        let workoutRows = try await collectWorkouts(start: start, end: end).map { $0.keeping(storedWorkouts["\($0.startTs) \($0.sport)"]) }
        let hourlySteps = try await collectHourlySteps(start: start, end: end, calendar: cal)
        try Task.checkCancellation()
        let appleCount = try await store.upsertAppleDaily(appleRows, deviceId: appleDeviceId)
        let dmCount = try await store.upsertDailyMetrics(dmRows, deviceId: appleDeviceId)
        let sessionCount = sleepSessions.isEmpty ? 0 : try await store.upsertSleepSessions(sleepSessions, deviceId: appleDeviceId)
        let seriesCount = try await store.upsertMetricSeries(points, deviceId: appleDeviceId)
        let workoutCount = workoutRows.isEmpty ? 0 : try await store.upsertWorkouts(workoutRows, deviceId: appleDeviceId)
        let stepCount = hourlySteps.isEmpty ? 0 : try await store.upsertAppleStepHours(hourlySteps, deviceId: appleDeviceId)
        let wrote = (appleCount + dmCount + sessionCount + seriesCount + workoutCount + stepCount) > 0
        if wrote {
            try await coordinator.markExternalAnalysisDirty(whoop: store)
        }
        lastSync = end
        lastSyncDays = (cal.dateComponents([.day], from: start, to: cal.startOfDay(for: end)).day ?? 0) + 1
        lastError = nil
        return (true, wrote)
    }

    /// Write-back only, for when fresh strap data lands (#1021).
    ///
    /// `sync` is the two-way pass and runs on foreground entry, which is the wrong moment: the same
    /// scenePhase block kicks the strap offload, so the write raced the data it was meant to publish and
    /// last night's sleep only reached Health on the NEXT app open. `AppModel.refreshAfterCompletedBackfill`
    /// is the real "new data landed" signal - the same one #980 already publishes the widget from - and it
    /// also fires for a backfill that completes while the app is backgrounded.
    ///
    /// Deliberately not `sync()`: that would re-read 30 days out of Health and re-run the hydration /
    /// caffeine imports on every offload, to write the same rows. The Android twin is the same shape -
    /// `WhoopBleClient` calls `HealthConnectWriter.write` after the backfill, not a full re-sync.
    ///
    /// `lastSync` is left alone: it marks the last full two-way pass, and a write-only run advancing it
    /// would misreport when NOOP last READ from Health.
    ///
    /// Shares the `syncing` flag with `sync()` on purpose: two write-backs must never interleave, because
    /// the vitals dedup deletes our prior samples for a key before saving the fresh batch. A call that
    /// arrives while another pass owns the bridge is coalesced into one final reconciliation rather than
    /// being dropped until the next app open.
    @discardableResult
    func writeBackAfterNewData() async -> Bool {
        // A backfill routinely completes in a process that was never foregrounded (a background offload,
        // or a BLE relaunch) - the case this exists for. `auth` is still `.unknown` there, because the
        // only resume runs on scenePhase == .active, so without this the guard below would silently drop
        // exactly the writes this is meant to deliver. Idempotent, and never prompts: it reads share
        // status, and its re-request for new types is foreground-gated.
        await refreshAuthIfPreviouslyGranted()
        // No authorization is a successful no-op for a background task. The scheduler is cancelled by
        // its app-owned operation after observing this state, so it does not keep waking unnecessarily.
        guard await hasWriteGrant() else { return true }
        guard !syncing else {
            writeBackPending = true
            return true
        }
        syncing = true
        defer { finishHealthPass() }
        do {
            try await coordinator.withStrapStore(.healthKit) { whoop, _ in
                try await self.writeBack(whoopStore: whoop)
            }
            lastError = nil
            return true
        } catch {
            lastError = String(localized: "Apple Health sync failed: \(error.localizedDescription)")
            return false
        }
    }

    /// Every write starts here: the switch on Settings, and then what Apple Health allows.
    func hasWriteGrant() async -> Bool {
        guard readAccessible, HealthSaves.isOn(in: defaults) else { return false }
        let generation = GooseWriterAdmission.shared.generation
        let allowed = await HealthAccess.authorizedTypes(in: writeTypes, store: store)
        return !allowed.isEmpty && GooseWriterAdmission.shared.isCurrent(generation)
    }

    /// Release the single-flight gate and service one coalesced fresh-data signal. Scheduling a new task
    /// (rather than recursing in the defer) guarantees the current pass has fully returned first.
    private func finishHealthPass() {
        syncing = false
        guard writeBackPending else { return }
        writeBackPending = false
        Task { await writeBackAfterNewData() }
    }

    // MARK: - Write back (Goose → Health)

    /// What an earlier build called the strap, in the name under which it kept how far the heart rate is written. It stays, or every
    /// phone would begin anew. The heart rate is that of the wearer, from every strap.
    private static let hrWriteCursorKey = "hkHRWriteCursor.v1.my-whoop"

    /// Writes what the straps of the wearer gave into Apple Health: nights with their stages, the heart rate by minute, workouts, and the
    /// vitals of each night. `GooseLiveInputs.reader` says which straps those are, as it does for the pages, so a strap with an id of its own
    /// is in it, and so are the days from before it got that id.
    ///
    /// Each kind is on its own: one that Apple Health does not allow, or that fails, holds back no other. The first error is thrown at the
    /// end, so that `sync` says it and `lastSync` stays.
    ///
    /// **A copy goes only when what takes its place is saved** (`settle`), and one that this store has never had stays. After a new
    /// install, or a restore, the store knows less than Apple Health does.
    private func writeBack(whoopStore: WhoopStore, days: Int = 14) async throws {
        guard auth == .authorized else { return }
        let sample = clock.snapshot(), cal = sample.calendar, now = sample.instant, nowTs = Int(sample.epochSeconds)
        guard let first = cal.date(byAdding: .day, value: -days, to: cal.startOfDay(for: now)) else { return }
        let fromTs = Int(first.timeIntervalSince1970)
        let reader = try GooseLiveInputs.reader(whoopStore)

        var firstError: Error?
        func attempt(_ op: () async throws -> Void) async {
            do { try await op() } catch { if firstError == nil { firstError = error } }
        }
        // The nights give the vitals their time, so neither is written when the nights cannot be read.
        await attempt {
            // The first day of the window has its night from the evening before.
            let stored = try await reader.allSleepSessionsChecked(from: fromTs - 86_400, to: nowTs)
            // A night that is still arriving is held back, with its day's vitals, until it closes. The pages ask the same (`CoreRead.openDays`):
            // a rule of its own here wrote a night that ended where the last sync did, and Health had that for the wake.
            let openDay = try await CoreRead.openDays(reader: reader, now: now).nightDay
            let nights = try await self.nights(stored.filter {
                $0.deviceId?.hasSuffix("-noop") != true || Self.dayKey(ofSecond: $0.endTs, calendar: cal) != openDay
            }, reader: reader, offset: sample.offsetSeconds)
            await attempt { try await writeVitals(reader: reader, from: first, now: now, calendar: cal, nights: nights, holdingDays: Set([openDay].compactMap { $0 })) }
            await attempt { try await writeSleep(nights, fromTs: fromTs, nowTs: nowTs) }
        }
        await attempt { try await writeHeartRate(reader: reader, fromTs: fromTs, nowTs: nowTs) }
        await attempt { try await writeWorkouts(reader: reader, fromTs: fromTs, nowTs: nowTs) }
        if let firstError { throw firstError }
    }

    /// The samples of Goose of one kind between two moments. An app can always read what it wrote, whatever it may read of others.
    private func ours(_ type: HKSampleType, from: Int, to: Int) async throws -> [HKSample] {
        let predicate = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForObjects(from: HKSource.default()),
            HKQuery.predicateForSamples(withStart: Date(timeIntervalSince1970: TimeInterval(from)),
                                        end: Date(timeIntervalSince1970: TimeInterval(to)), options: []),
        ])
        return try await store.boundedQuery { finish in
            HKSampleQuery(sampleType: type, predicate: predicate, limit: HKObjectQueryNoLimit, sortDescriptors: nil) { _, samples, error in
                if let error { finish(.failure(error)); return }
                finish(.success(samples ?? []))
            }
        }
    }

    private static func key(of sample: HKSample) -> String? {
        HealthWriteback.currentKey(sample.metadata?[HKMetadataKeyExternalUUID] as? String)
    }

    private static func second(_ date: Date) -> Int { Int(date.timeIntervalSince1970.rounded()) }

    /// THE one way in which a copy of Goose's in Apple Health is written over. What is new is saved, and then what it replaces goes, so a save
    /// that fails and a pass that ends half way take nothing away. At worst a record is there twice, until the next pass finds both.
    /// `HealthWriteback.steps` says which records need it; one that is there as it should be is not touched. `atOnce` is how many records go
    /// into one save. One that fails holds back no other, and the first error is thrown at the end.
    private func settle(_ wanted: [HealthWriteback.RecordWanted], there: [HKSample], as described: [HealthWriteback.SampleThere],
                        atOnce: Int, save: (Set<String>) async throws -> Void) async throws {
        var steps = HealthWriteback.steps(for: wanted, there: described)[...], firstError: Error?
        while !steps.isEmpty {
            try Task.checkCancellation()
            let some = steps.prefix(atOnce)
            steps = steps.dropFirst(some.count)
            do {
                let new = Set(some.filter(\.saves).map(\.key))
                if !new.isEmpty { try await save(new) }
                let out = some.flatMap(\.takesOut).map { there[$0] }
                try await takeOut(out)
            } catch { if firstError == nil { firstError = error } }
        }
        if let firstError { throw firstError }
    }

    /// Takes samples of Goose out of Apple Health, and with a workout the energy and the distance that were saved in it.
    private func takeOut(_ samples: [HKSample]) async throws {
        guard !samples.isEmpty else { return }
        var all: [HKObject] = samples
        for case let workout as HKWorkout in samples {
            let within = NSCompoundPredicate(andPredicateWithSubpredicates: [HKQuery.predicateForObjects(from: HKSource.default()),
                                                                             HKQuery.predicateForObjects(from: workout)])
            for id in [HKQuantityTypeIdentifier.activeEnergyBurned, .distanceWalkingRunning, .distanceCycling] {
                guard let type = HKQuantityType.quantityType(forIdentifier: id),
                      (await HealthAccess.authorizedTypes(in: [type], store: store)).contains(type) else { continue }
                let inside: [HKSample] = try await store.boundedQuery { finish in
                    HKSampleQuery(sampleType: type, predicate: within, limit: HKObjectQueryNoLimit, sortDescriptors: nil) { _, samples, error in
                        if let error { finish(.failure(error)); return }
                        finish(.success(samples ?? []))
                    }
                }
                all += inside.map { $0 as HKObject }
            }
        }
        try await store.delete(all)
    }

    /// The figures of each night, at a time within it (`HealthWriteback.vitalsInstantByDay`), and at noon on a day without a night. An
    /// imported row of a day goes before the one that was worked out, as on the pages.
    private func writeVitals(reader: StoreReader, from first: Date, now: Date, calendar cal: Calendar, nights: [HealthWriteback.MergedSleepEntry],
                             holdingDays: Set<String>) async throws {
        let from = Self.dayKey(first, calendar: cal), to = Self.dayKey(now, calendar: cal)
        let within = HealthWriteback.vitalsInstantByDay(nights) { Self.dayKey(ofSecond: $0, calendar: cal) }
        var byDay: [String: DailyMetric] = [:]
        for row in try await reader.unionComputedDailyMetricsChecked(from: from, to: to) { byDay[row.day] = row }
        // A CSV has no beats, so an imported row never has an SDNN and must not take away the one that was worked out (#2264).
        for row in try await reader.unionDailyMetricsChecked(from: from, to: to) {
            byDay[row.day] = HealthExportMerge.merged(computed: byDay[row.day], imported: row)
        }

        struct Figure { let id: HKQuantityTypeIdentifier, unit: HKUnit, value: (DailyMetric) -> Double? }
        let perMinute = HKUnit.count().unitDivided(by: .minute())
        let figures = [
            Figure(id: .restingHeartRate, unit: perMinute) { $0.restingHr.map(Double.init) },
            // Only a real SDNN, over five minutes, as Apple's own are. RMSSD has no kind in Apple Health, and written as one it put a step into the
            // series that nobody's body made (#2264). A sample that an earlier build wrote for such a day goes, below.
            Figure(id: .heartRateVariabilitySDNN, unit: .secondUnit(with: .milli)) { $0.avgSdnn },
            Figure(id: .oxygenSaturation, unit: .percent()) { $0.spo2Pct.map { $0 / 100 } },
            Figure(id: .respiratoryRate, unit: perMinute) { $0.respRateBpm },
        ]
        let days = Date.ISO8601FormatStyle(timeZone: cal.timeZone).year().month().day()
        let allowed = await HealthAccess.authorizedTypes(in: writeTypes, store: store)
        var firstError: Error?
        for figure in figures {
            guard let type = HKQuantityType.quantityType(forIdentifier: figure.id), allowed.contains(type) else { continue }
            var samples: [String: HKQuantitySample] = [:], withoutSdnn: Set<String> = []
            for row in byDay.values where !holdingDays.contains(row.day) {
                let key = HealthWriteback.appleHealthVitalKey(metricId: figure.id.rawValue, day: row.day)
                guard let value = figure.value(row) else {
                    if figure.id == .heartRateVariabilitySDNN { withoutSdnn.insert(key) }
                    continue
                }
                guard let day = try? days.parse(row.day), let noon = cal.date(bySettingHour: 12, minute: 0, second: 0, of: day) else { continue }
                let at = within[row.day].map { Date(timeIntervalSince1970: TimeInterval($0)) } ?? noon
                samples[key] = HKQuantitySample(type: type, quantity: .init(unit: figure.unit, doubleValue: value), start: at, end: at,
                                                metadata: [HKMetadataKeyExternalUUID: key])
            }
            func part(_ sample: HKSample) -> String {
                let value = (sample as? HKQuantitySample)?.quantity.doubleValue(for: figure.unit) ?? 0
                return "\(Self.second(sample.startDate)) \(Int((value * 10_000).rounded()))"
            }
            do {
                let there = try await ours(type, from: Self.second(first) - 86_400, to: Self.second(now) + 86_400)
                try await settle(samples.keys.sorted().map { .init(key: $0, parts: [part(samples[$0]!)]) }, there: there,
                                 as: there.map { .init(key: Self.key(of: $0), part: part($0)) }, atOnce: samples.count) { keys in
                    try await store.save(keys.map { samples[$0]! })
                }
                let wrong = there.filter { Self.key(of: $0).map(withoutSdnn.contains) == true }
                try await takeOut(wrong)
            } catch { if firstError == nil { firstError = error } }
        }
        if let firstError { throw firstError }
    }

    /// The nights as Apple Health gets them: one entry for each, its parts joined as the day's sleep joins them
    /// (`SleepStageTotals.bridgedNightGroups`). Between two parts the wearer was awake only where the strap read something, and it is the strap
    /// of that night that is asked.
    private func nights(_ stored: [CachedSleepSession], reader: StoreReader, offset: Int) async throws -> [HealthWriteback.MergedSleepEntry] {
        let blocks = stored.map { SleepStageTotals.NightBlock(start: $0.effectiveStartTs, end: $0.endTs) }
        var groups: [[HealthWriteback.SleepFragment]] = []
        for group in SleepStageTotals.bridgedNightGroups(blocks, offsetSec: offset) {
            var fragments: [HealthWriteback.SleepFragment] = [], end: Int?
            for part in group.indices.map({ stored[$0] }).sorted(by: { $0.effectiveStartTs < $1.effectiveStartTs }) {
                let gap = end.map { $0..<max($0, part.effectiveStartTs) }
                fragments.append(.init(startTs: part.startTs, effectiveStartTs: part.effectiveStartTs, endTs: part.endTs, stagesJSON: part.stagesJSON,
                                       unreadBefore: try await reader.unreadParts(of: gap ?? 0..<0, owner: part.deviceId)))
                end = max(end ?? part.endTs, part.endTs)
            }
            groups.append(fragments)
        }
        return HealthWriteback.mergedSleepPlan(groups: groups)
    }

    /// Writes each night as one `.inBed` sample and one for each stage, as a watch does. All samples of a night have its key, which is the first
    /// second at which its earliest part was found, so a night whose times the user changed is the same night. A night that is found with
    /// another first second takes the place of its earlier copy (`HealthWriteback.movedNights`).
    private func writeSleep(_ nights: [HealthWriteback.MergedSleepEntry], fromTs: Int, nowTs: Int) async throws {
        guard let type = HKObjectType.categoryType(forIdentifier: .sleepAnalysis),
              (await HealthAccess.authorizedTypes(in: [type], store: store)).contains(type) else { return }
        func sample(_ value: HKCategoryValueSleepAnalysis, _ start: Int, _ end: Int, _ key: String) -> HKCategorySample {
            HKCategorySample(type: type, value: value.rawValue, start: Date(timeIntervalSince1970: TimeInterval(start)),
                             end: Date(timeIntervalSince1970: TimeInterval(end)), metadata: [HKMetadataKeyExternalUUID: key])
        }
        func part(_ sample: HKSample) -> String {
            "\((sample as? HKCategorySample)?.value ?? -1) \(Self.second(sample.startDate)) \(Self.second(sample.endDate))"
        }
        var samples: [String: [HKCategorySample]] = [:], wanted: [HealthWriteback.RecordWanted] = []
        for night in nights {
            let key = HealthWriteback.appleHealthSleepKey(startTs: night.keyStartTs)
            samples[key] = [sample(.inBed, night.spanStart, night.spanEnd, key)] + night.intervals.map { stage -> HKCategorySample in
                let value: HKCategoryValueSleepAnalysis = switch stage.kind {
                case .awake: .awake
                case .light: .asleepCore
                case .deep: .asleepDeep
                case .rem: .asleepREM
                case .unspecified: .asleepUnspecified
                }
                return sample(value, stage.start, stage.end, key)
            }
            wanted.append(.init(key: key, parts: samples[key]!.map(part), earlierKeys: night.allKeyStartTs.map(HealthWriteback.appleHealthSleepKey(startTs:))))
        }
        let there = try await ours(type, from: fromTs - 3 * 86_400, to: nowTs + 60)
        try await settle(wanted, there: there, as: there.map { .init(key: Self.key(of: $0), part: part($0)) }, atOnce: 1) { keys in
            try await store.save(keys.flatMap { samples[$0]! })
        }
        let moved = HealthWriteback.movedNights(there.map { (Self.key(of: $0), Self.second($0.startDate), Self.second($0.endDate)) }, wanted: nights)
        try await takeOut(moved.map { there[$0] })
    }

    /// Writes the heart rate as one mean for each minute, which is how the charts read it, and as often as a watch writes it at rest: the second by
    /// second readings of one day are 86,000 samples.
    ///
    /// Each pass looks at the last 48 hours before the newest minute that was written, so that a night which arrives late gets there. A minute
    /// that Apple Health has and this store has not stays. After a new install the store has the first readings only, and all that was
    /// written before it would go.
    private func writeHeartRate(reader: StoreReader, fromTs: Int, nowTs: Int) async throws {
        guard let type = HKQuantityType.quantityType(forIdentifier: .heartRate),
              (await HealthAccess.authorizedTypes(in: [type], store: store)).contains(type) else { return }
        let cursor = UserDefaults.standard.integer(forKey: Self.hrWriteCursorKey)
        let windowStart = cursor > 0 ? max(fromTs, cursor - 48 * 3600) : fromTs
        let unit = HKUnit.count().unitDivided(by: .minute())
        func part(_ start: Int, _ end: Int, _ bpm: Double) -> String { "\(start) \(end) \(Int((bpm * 100).rounded()))" }
        var minutes: [String: HRBucket] = [:], wanted: [HealthWriteback.RecordWanted] = []
        // Apple Health takes no sample that ends in the future, so the last minute ends now.
        func end(_ bucket: HRBucket) -> Int { max(bucket.ts, min(bucket.ts + 60, nowTs)) }
        for bucket in try await reader.hrBucketsChecked(from: windowStart, to: nowTs, bucketSeconds: 60) {
            let key = "\(bucket.ts / 60)"
            minutes[key] = bucket
            wanted.append(.init(key: key, parts: [part(bucket.ts, end(bucket), bucket.bpm)]))
        }
        guard !wanted.isEmpty else { return }
        let there = try await ours(type, from: windowStart, to: nowTs + 60)
        try await settle(wanted, there: there, as: there.map {
            let start = Self.second($0.startDate)
            return .init(key: "\(start / 60)", part: part(start, Self.second($0.endDate), ($0 as? HKQuantitySample)?.quantity.doubleValue(for: unit) ?? 0))
        }, atOnce: 5_000) { keys in
            try await store.save(keys.compactMap { minutes[$0] }.map {
                HKQuantitySample(type: type, quantity: .init(unit: unit, doubleValue: $0.bpm), start: Date(timeIntervalSince1970: TimeInterval($0.ts)),
                                 end: Date(timeIntervalSince1970: TimeInterval(end($0))))
            })
        }
        // Only when all of it is there: what failed is before the newest minute, and could be more than 48 hours before it.
        if let newest = minutes.values.map(\.ts).max() { UserDefaults.standard.set(max(cursor, newest), forKey: Self.hrWriteCursorKey) }
    }

    /// Writes the workouts of the straps, with the energy and the distance that they have. What came from Apple Health itself is not in them.
    ///
    /// A workout that is no longer in the store goes from Apple Health too, when this store wrote it (`healthExportVersion`): the user deleted it,
    /// or it has another start now. Any other one of Goose's stays, because a new install and a restored backup know nothing of it.
    private func writeWorkouts(reader: StoreReader, fromTs: Int, nowTs: Int) async throws {
        guard (await HealthAccess.authorizedTypes(in: [.workoutType()], store: store)).contains(.workoutType()) else { return }
        // A day more than the window, so that a copy within it is never without its workout because it began too early.
        let stored = try await reader.strapWorkoutsChecked(from: fromTs - 86_400, to: nowTs).filter { $0.source != Self.appleWorkoutSource && $0.endTs > $0.startTs }
        let rows = Dictionary(grouping: stored) { HealthWriteback.appleHealthWorkoutKey(startTs: $0.startTs) }
        func figures(_ row: WorkoutRow) -> String { "\(Int((row.energyKcal ?? 0).rounded())) \(Int((row.distanceM ?? 0).rounded()))" }
        func part(_ start: Int, _ end: Int, _ sport: HKWorkoutActivityType, _ figures: String) -> String { "\(start) \(end) \(sport.rawValue) \(figures)" }
        let wanted = rows.keys.sorted().map { key in
            HealthWriteback.RecordWanted(key: key, parts: rows[key]!.map { part($0.startTs, $0.endTs, Self.activityType(forSport: $0.sport), figures($0)) })
        }
        let there = try await ours(.workoutType(), from: fromTs - 2 * 86_400, to: nowTs + 60)
        let keys = there.map(Self.key(of:))

        // Before anything is written: a workout that is saved and whose pass then ends was written by this store as well.
        let versions = try await reader.store.planHealthExports(wanted.map { (id: $0.key, fingerprint: $0.parts.joined(separator: ",")) })
        try await reader.store.commitHealthExports(versions)
        let mine = try await reader.store.committedHealthExports(of: Set(keys.compactMap { $0 }))

        try await settle(wanted, there: there, as: zip(there, keys).map { sample, key in
            .init(key: key, part: part(Self.second(sample.startDate), Self.second(sample.endDate), (sample as? HKWorkout)?.workoutActivityType ?? .other,
                                       sample.metadata?[Self.figuresKey] as? String ?? ""))
        }, atOnce: 1) { keys in
            for row in keys.flatMap({ rows[$0]! }) { try await save(row, figures: figures(row)) }
        }
        let gone = zip(there, keys).filter { sample, key in
            Self.second(sample.startDate) >= fromTs && key.map { mine.contains($0) && rows[$0] == nil } == true
        }.map(\.0)
        try await takeOut(gone)
    }

    /// The energy and the distance that a workout was written with, so that a later pass knows whether they have changed.
    private static let figuresKey = "goose.figures"

    private func save(_ row: WorkoutRow, figures: String) async throws {
        let start = Date(timeIntervalSince1970: TimeInterval(row.startTs)), end = Date(timeIntervalSince1970: TimeInterval(row.endTs))
        let config = HKWorkoutConfiguration()
        config.activityType = Self.activityType(forSport: row.sport)
        let builder = HKWorkoutBuilder(healthStore: store, configuration: config, device: .local())
        do {
            try await builder.beginCollection(at: start)
            try await builder.addMetadata([HKMetadataKeyExternalUUID: HealthWriteback.appleHealthWorkoutKey(startTs: row.startTs), Self.figuresKey: figures])
            var extras: [HKSample] = []
            if let kcal = row.energyKcal, kcal > 0,
               let t = HKQuantityType.quantityType(forIdentifier: .activeEnergyBurned),
               (await HealthAccess.authorizedTypes(in: [t], store: store)).contains(t) {
                extras.append(HKQuantitySample(type: t, quantity: .init(unit: .kilocalorie(), doubleValue: kcal), start: start, end: end))
            }
            if let meters = row.distanceM, meters > 0,
               let id = Self.distanceTypeId(forSport: row.sport),
               let t = HKQuantityType.quantityType(forIdentifier: id),
               (await HealthAccess.authorizedTypes(in: [t], store: store)).contains(t) {
                extras.append(HKQuantitySample(type: t, quantity: .init(unit: .meter(), doubleValue: meters), start: start, end: end))
            }
            if !extras.isEmpty { try await builder.addSamples(extras) }
            try await builder.endCollection(at: end)
            _ = try await builder.finishWorkout()
        } catch {
            builder.discardWorkout()
            throw error
        }
    }

    /// Reverse of `sportName`: NOOP's sport label → the `HKWorkoutActivityType` written to Health.
    /// Labels the forward map collapses (e.g. boxing/kickboxing → "Boxing") reverse to the first
    /// member; unknown labels fall back to `.other`, never dropped.
    private static func activityType(forSport sport: String) -> HKWorkoutActivityType {
        if sport == LiftingImporter.sport { return .traditionalStrengthTraining }
        switch sport.lowercased() {
        case "running":       return .running
        case "walking":       return .walking
        case "hiking":        return .hiking
        case "cycling":       return .cycling
        case "hiit":          return .highIntensityIntervalTraining
        case "core training": return .coreTraining
        case "yoga":          return .yoga
        case "pilates":       return .pilates
        case "rowing":        return .rowing
        case "elliptical":    return .elliptical
        case "stairs":        return .stairClimbing
        case "jump rope":     return .jumpRope
        case "boxing":        return .boxing
        case "basketball":    return .basketball
        case "soccer":        return .soccer
        case "football":      return .americanFootball
        case "baseball":      return .baseball
        case "badminton":     return .badminton
        case "tennis":        return .tennis
        case "table tennis":  return .tableTennis
        case "volleyball":    return .volleyball
        case "squash":        return .squash
        case "martial arts":  return .martialArts
        case "dancing":       return .cardioDance
        case "golf":          return .golf
        case "climbing":      return .climbing
        case "skiing":        return .downhillSkiing
        case "snowboarding":  return .snowboarding
        case "swimming":      return .swimming
        case "surfing":       return .surfingSports
        case "paddling":      return .paddleSports
        default:              return .other
        }
    }

    /// Which distance quantity a sport's `distanceM` maps to; nil for sports whose Health distance
    /// type NOOP doesn't request share access for (e.g. swimming).
    private static func distanceTypeId(forSport sport: String) -> HKQuantityTypeIdentifier? {
        switch sport.lowercased() {
        case "running", "walking", "hiking": return .distanceWalkingRunning
        case "cycling":                      return .distanceCycling
        default:                             return nil
        }
    }

    private struct DayAgg {
        var restingHr: Double?; var avgHr: Double?; var maxHr: Double?; var hrv: Double?
        var spo2: Double?; var respRate: Double?; var steps: Double?
        var activeKcal: Double?; var basalKcal: Double?; var vo2max: Double?
        var weightKg: Double?; var bodyFatPct: Double?; var leanMassKg: Double?; var bmi: Double?
        var asleepMin: Double?; var deepMin: Double?; var remMin: Double?; var coreMin: Double?
    }

    /// Excludes NOOP's own write-back samples from reads, so the two-way sync never reads its own
    /// output back in as "apple-health" data — which would make the strap and "Apple Health" plot the
    /// same line for a strap-only user, and bias the apple-health average for someone who also has a
    /// watch. `HKSource.default()` is this app's own source. (Reimplemented from @vulnix0x4's PR #375.)
    private static var notNoopAuthored: NSPredicate {
        NSCompoundPredicate(notPredicateWithSubpredicate: HKQuery.predicateForObjects(from: [HKSource.default()]))
    }

    /// Hourly cumulative step counts over `[start, end)`, mirroring `collect()`'s
    /// `HKStatisticsCollectionQuery` shape but bucketed by HOUR instead of day, so a backfill can show
    /// the shape of a day rather than one flattened total. `anchorDate` is local midnight — the same
    /// anchor `collect()` uses for its daily buckets — so hour buckets fall on local-clock hour
    /// boundaries, not UTC ones.
    ///
    /// WHAT A MISSING HOUR MEANS. Only hours with at least one step sample produce a row (HealthKit's
    /// `sumQuantity()` is nil for an empty bucket). So an absent hour means "no steps were recorded" —
    /// which covers a dead/left-behind phone AND an hour the wearer simply sat still. Step data carries
    /// no separate "was recording" signal, so a consumer must not label a gap as "phone off" on its own;
    /// it is evidence, not proof. Rows are never fabricated for empty hours.
    ///
    /// Throws on a HealthKit query error (distinguished from a genuinely-empty window, which returns
    /// zero rows) so a transient failure propagates to `sync()`'s existing `catch` instead of being
    /// mistaken for "no data".
    private func collectHourlySteps(start: Date, end: Date, calendar cal: Calendar) async throws -> [(ts: Int, steps: Int)] {
        guard let type = HKQuantityType.quantityType(forIdentifier: .stepCount) else { return [] }
        let anchor = cal.startOfDay(for: start)
        let predicate = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForSamples(withStart: start, end: end, options: .strictStartDate),
            Self.notNoopAuthored,
        ])
        return try await store.boundedQuery { finish in
            let q = HKStatisticsCollectionQuery(quantityType: type, quantitySamplePredicate: predicate,
                                                options: .cumulativeSum, anchorDate: anchor,
                                                intervalComponents: DateComponents(hour: 1))
            q.initialResultsHandler = { _, results, error in
                if let error {
                    finish(.failure(error))
                    return
                }
                var rows: [(ts: Int, steps: Int)] = []
                results?.enumerateStatistics(from: start, to: end) { stats, _ in
                    if stats.startDate >= start, stats.startDate <= end, let sum = stats.sumQuantity() {
                        let steps = Int(sum.doubleValue(for: .count()).rounded())
                        rows.append((ts: Int(stats.startDate.timeIntervalSince1970), steps: steps))
                    }
                }
                finish(.success(rows))
            }
            return q
        }
    }

    /// What one HealthKit aggregate read is worth to a caller that will WRITE the result.
    ///
    /// `appleDaily`, `dailyMetric` and `metricSeries` all upsert with `column = excluded.column`, so a
    /// nil carried into a write REPLACES a stored value. A nil that came from a failed query therefore
    /// erases a good reading rather than recording an absence, which is #2561.
    ///
    /// `unavailable` is deliberately NOT a failure. A quantity type this device does not have will never
    /// have one, so absence IS the true answer and writing it is correct. Folding the two together would
    /// let one missing type abort every Health sync forever on that device.
    enum HealthRead {
        /// The query ran. Whatever it found, including nothing, is authoritative.
        case read
        /// The quantity type does not exist on this device. Nothing to read, now or later.
        case unavailable
        /// The query failed. The result says nothing about the metric and must not be written.
        case failed
    }

    private func collect(_ id: HKQuantityTypeIdentifier, unit: HKUnit, start: Date, end: Date, calendar cal: Calendar,
                         op: HKStatisticsOptions, sink: (String, Double) -> Void) async throws -> HealthRead {
        guard let type = HKQuantityType.quantityType(forIdentifier: id) else { return .unavailable }
        let anchor = cal.startOfDay(for: start)
        let predicate = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForSamples(withStart: start, end: end, options: .strictStartDate),
            Self.notNoopAuthored,
        ])
        let values: [(String, Double)]? = try await store.boundedQuery { finish in
            let q = HKStatisticsCollectionQuery(quantityType: type, quantitySamplePredicate: predicate,
                                                options: op, anchorDate: anchor,
                                                intervalComponents: DateComponents(day: 1))
            q.initialResultsHandler = { _, results, error in
                // A nil `results` with an error is a FAILED read, not an empty one: it says nothing
                // about the metric, so a caller that writes must not write it. A query that RAN and
                // found nothing resumes `.read`, because absence is then a real answer.
                guard error == nil, let results else { finish(.success(nil)); return }
                var values: [(String, Double)] = []
                results.enumerateStatistics(from: start, to: end) { stats, _ in
                    let q: HKQuantity?
                    switch op {
                    case .cumulativeSum:     q = stats.sumQuantity()
                    case .discreteAverage:   q = stats.averageQuantity()
                    case .discreteMax:       q = stats.maximumQuantity()
                    case .mostRecent:        q = stats.mostRecentQuantity()
                    default:                 q = stats.averageQuantity()
                    }
                    if let q { values.append((Self.dayKey(stats.startDate, calendar: cal), q.doubleValue(for: unit))) }
                }
                finish(.success(values))
            }
            return q
        }
        guard let values else { return .failed }
        for (day, value) in values { sink(day, value) }
        return .read
    }

    enum HealthKitSleepStage: Int, Equatable, Sendable {
        case asleepUnspecified = 1
        case asleepCore = 2
        case asleepREM = 3
        case asleepDeep = 4
        case awake = 5

        var isStaged: Bool {
            switch self {
            case .asleepCore, .asleepREM, .asleepDeep: return true
            case .asleepUnspecified, .awake: return false
            }
        }

        var token: String {
            switch self {
            case .awake: return "wake"
            case .asleepCore: return "light"
            case .asleepREM: return "rem"
            case .asleepDeep: return "deep"
            case .asleepUnspecified: return "asleep"
            }
        }
    }

    struct HealthKitSleepInterval: Equatable, Sendable {
        let start: Date
        let end: Date
        let stage: HealthKitSleepStage
        let sourceName: String?
    }

    struct HealthKitSleepDaySummary: Equatable, Sendable {
        let day: String
        let asleepMin: Double
        let deepMin: Double?
        let remMin: Double?
        let coreMin: Double?
    }

    struct HealthKitSleepResolution: Equatable, Sendable {
        let daily: [HealthKitSleepDaySummary]
        let sessions: [CachedSleepSession]
    }

    /// Resolve overlapping multi-source HealthKit sleep intervals deterministically (preferring staged over generic
    /// `asleepUnspecified`, Apple Watch / staged sources over generic sources) so overlapping sources never double-count,
    /// and assemble `CachedSleepSession` rows for staged sleep sessions.
    nonisolated static func resolveSleepSamples(_ intervals: [HealthKitSleepInterval],
                                            calendar cal: Calendar) -> HealthKitSleepResolution {
        let valid = intervals.filter { $0.end > $0.start }
        guard !valid.isEmpty else { return HealthKitSleepResolution(daily: [], sessions: []) }

        var stagedSources: Set<String> = []
        for iv in valid where iv.stage.isStaged {
            stagedSources.insert(iv.sourceName ?? "")
        }

        let sorted = valid.sorted {
            if $0.start != $1.start { return $0.start < $1.start }
            return $0.end < $1.end
        }
        var boundariesSet: Set<Date> = []
        boundariesSet.reserveCapacity(sorted.count * 2)
        for iv in sorted {
            boundariesSet.insert(iv.start)
            boundariesSet.insert(iv.end)
        }
        let boundaries = boundariesSet.sorted()

        func isWatch(_ sourceName: String?) -> Bool {
            (sourceName ?? "").lowercased().contains("watch")
        }

        func isLowerPriority(_ a: HealthKitSleepInterval, than b: HealthKitSleepInterval) -> Bool {
            let aStaged = a.stage != .asleepUnspecified
            let bStaged = b.stage != .asleepUnspecified
            if aStaged != bStaged { return !aStaged }

            let aWatch = isWatch(a.sourceName)
            let bWatch = isWatch(b.sourceName)
            if aWatch != bWatch { return !aWatch }

            let aSrcStaged = stagedSources.contains(a.sourceName ?? "")
            let bSrcStaged = stagedSources.contains(b.sourceName ?? "")
            if aSrcStaged != bSrcStaged { return !aSrcStaged }

            if a.stage.rawValue != b.stage.rawValue { return a.stage.rawValue < b.stage.rawValue }

            let aHasSrc = a.sourceName != nil
            let bHasSrc = b.sourceName != nil
            if aHasSrc != bHasSrc { return !aHasSrc }

            let aName = a.sourceName ?? ""
            let bName = b.sourceName ?? ""
            if aName != bName { return aName > bName }

            if a.start != b.start { return a.start > b.start }
            return a.end < b.end
        }

        struct Span {
            var start: Date
            var end: Date
            let stage: HealthKitSleepStage
        }

        var resolved: [Span] = []
        var active: [HealthKitSleepInterval] = []
        var nextIdx = 0
        for (t0, t1) in zip(boundaries, boundaries.dropFirst()) {
            active.removeAll { $0.end <= t0 }
            while nextIdx < sorted.count && sorted[nextIdx].start <= t0 {
                if sorted[nextIdx].end > t0 { active.append(sorted[nextIdx]) }
                nextIdx += 1
            }
            guard t1 > t0, let winner = active.max(by: isLowerPriority) else { continue }
            if let last = resolved.last, last.stage == winner.stage, abs(last.end.timeIntervalSince(t0)) < 1.0 {
                resolved[resolved.count - 1].end = t1
            } else {
                resolved.append(Span(start: t0, end: t1, stage: winner.stage))
            }
        }

        var asleep: [String: Double] = [:], deep: [String: Double] = [:]
        var rem: [String: Double] = [:], core: [String: Double] = [:]
        for span in resolved {
            let mins = span.end.timeIntervalSince(span.start) / 60.0
            guard mins > 0 else { continue }
            let day = dayKey(span.end, calendar: cal)
            switch span.stage {
            case .asleepDeep:
                deep[day, default: 0] += mins; asleep[day, default: 0] += mins
            case .asleepREM:
                rem[day, default: 0] += mins; asleep[day, default: 0] += mins
            case .asleepCore:
                core[day, default: 0] += mins; asleep[day, default: 0] += mins
            case .asleepUnspecified:
                asleep[day, default: 0] += mins
            case .awake:
                break
            }
        }
        let daily = asleep.keys.sorted().map { day in
            HealthKitSleepDaySummary(day: day, asleepMin: asleep[day] ?? 0,
                                     deepMin: deep[day], remMin: rem[day], coreMin: core[day])
        }

        // Group contiguous/near-contiguous spans into sleep sessions (bridging gaps <= 60 min)
        // and emit CachedSleepSession rows for staged nights.
        let maxGapSec: TimeInterval = 3600
        var clusters: [[Span]] = []
        for span in resolved {
            if let lastCluster = clusters.last, let prev = lastCluster.last,
               span.start.timeIntervalSince(prev.end) <= maxGapSec {
                clusters[clusters.count - 1].append(span)
            } else {
                clusters.append([span])
            }
        }

        var sessions: [CachedSleepSession] = []
        for cluster in clusters {
            guard let firstAsleep = cluster.firstIndex(where: { $0.stage != .awake }),
                  let lastAsleep = cluster.lastIndex(where: { $0.stage != .awake }) else { continue }
            let trimmed = Array(cluster[firstAsleep...lastAsleep])
            guard trimmed.contains(where: { $0.stage.isStaged }) else { continue }

            var segments: [(start: Int, end: Int, token: String)] = []
            var asleepSec = 0
            var awakeSec = 0
            for span in trimmed {
                let s = Int(span.start.timeIntervalSince1970.rounded())
                let e = Int(span.end.timeIntervalSince1970.rounded())
                guard e > s else { continue }
                if let last = segments.last, last.token == span.stage.token, last.end >= s {
                    let mergedEnd = max(last.end, e)
                    let delta = mergedEnd - last.end
                    segments[segments.count - 1].end = mergedEnd
                    if span.stage == .awake { awakeSec += delta } else { asleepSec += delta }
                } else {
                    let clampedStart = max(s, segments.last?.end ?? s)
                    guard e > clampedStart else { continue }
                    segments.append((start: clampedStart, end: e, token: span.stage.token))
                    let delta = e - clampedStart
                    if span.stage == .awake { awakeSec += delta } else { asleepSec += delta }
                }
            }
            guard asleepSec > 0, let firstSeg = segments.first, let lastSeg = segments.last else { continue }
            let inBedSec = asleepSec + awakeSec
            let efficiency = inBedSec > 0 ? min(1.0, max(0.0, Double(asleepSec) / Double(inBedSec))) : nil
            let json = "[" + segments.map {
                "{\"start\":\($0.start),\"end\":\($0.end),\"stage\":\"\($0.token)\"}"
            }.joined(separator: ",") + "]"
            sessions.append(CachedSleepSession(startTs: firstSeg.start, endTs: lastSeg.end,
                                               efficiency: efficiency, restingHr: nil, avgHrv: nil,
                                               stagesJSON: json))
        }

        return HealthKitSleepResolution(daily: daily, sessions: sessions)
    }

    private func collectSleep(start: Date, end: Date, calendar cal: Calendar,
                              sink: (HealthKitSleepResolution) -> Void) async throws -> HealthRead {
        guard let type = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) else { return .unavailable }
        let predicate = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForSamples(withStart: start, end: end, options: []),
            Self.notNoopAuthored,
        ])
        let resolution: HealthKitSleepResolution? = try await store.boundedQuery { finish in
            HKSampleQuery(sampleType: type, predicate: predicate, limit: HKObjectQueryNoLimit, sortDescriptors: nil) { _, samples, error in
                guard error == nil else { finish(.success(nil)); return }
                var intervals: [HealthKitSleepInterval] = []
                for case let s as HKCategorySample in samples ?? [] {
                    let clippedStart = max(start, s.startDate)
                    let clippedEnd = min(s.endDate, end)
                    guard clippedEnd > clippedStart else { continue }
                    let stage: HealthKitSleepStage
                    switch s.value {
                    case HKCategoryValueSleepAnalysis.asleepDeep.rawValue:        stage = .asleepDeep
                    case HKCategoryValueSleepAnalysis.asleepREM.rawValue:         stage = .asleepREM
                    case HKCategoryValueSleepAnalysis.asleepCore.rawValue:        stage = .asleepCore
                    case HKCategoryValueSleepAnalysis.asleepUnspecified.rawValue: stage = .asleepUnspecified
                    case HKCategoryValueSleepAnalysis.awake.rawValue:             stage = .awake
                    default: continue
                    }
                    intervals.append(HealthKitSleepInterval(start: clippedStart, end: clippedEnd,
                                                            stage: stage, sourceName: s.sourceRevision.source.name))
                }
                finish(.success(Self.resolveSleepSamples(intervals, calendar: cal)))
            }
        }
        guard let resolution else { return .failed }
        sink(resolution)
        return .read
    }

    // MARK: - Workouts (#835)

    /// Read the workouts the user logged in Apple Health over `[start, end)` and map each to a
    /// `WorkoutRow` under the apple-health source. ON-DEVICE ONLY: a straight HealthKit `HKWorkout` query,
    /// no cloud or third-party API. NOOP-authored workouts are excluded (the same `notNoopAuthored`
    /// predicate the metric reads use) so our own write-back never re-imports as "Apple Health". Mirrors
    /// the macOS export importer and the Android Health Connect importer, which already ingest workouts,
    /// closing the iOS gap. The upsert is idempotent on (deviceId, startTs), so re-running a sync window
    /// refreshes rather than duplicates.
    private func collectWorkouts(start: Date, end: Date) async throws -> [WorkoutRow] {
        let predicate = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForSamples(withStart: start, end: end, options: .strictStartDate),
            Self.notNoopAuthored,
        ])
        let workoutsAndRows: [HKWorkout] = try await store.boundedQuery { finish in
            let sort = NSSortDescriptor(key: HKSampleSortIdentifierStartDate, ascending: true)
            return HKSampleQuery(sampleType: HKObjectType.workoutType(), predicate: predicate,
                                 limit: HKObjectQueryNoLimit, sortDescriptors: [sort]) { _, samples, error in
                if let error { finish(.failure(error)); return }
                finish(.success((samples ?? []).compactMap { $0 as? HKWorkout }))
            }
        }
        var rows: [WorkoutRow] = []
        rows.reserveCapacity(workoutsAndRows.count)
        for workout in workoutsAndRows where workout.startDate >= start && workout.endDate <= end {
            let startTs = Int(workout.startDate.timeIntervalSince1970)
            let endTs = max(Int(workout.endDate.timeIntervalSince1970), startTs)
            // The watch's beats answer the mean and the peak. No strain is scored here: the core scores sessions.
            let samples = try await Self.fetchWorkoutHeartRate(for: workout, store: store)
            let steps = try await Self.fetchWorkoutSteps(for: workout, store: store)
            let heartRate: (avg: Int, peak: Int)? = {
                guard !samples.isEmpty else { return nil }
                let mean = Int((Double(samples.reduce(0) { $0 + $1.bpm }) / Double(samples.count)).rounded())
                return (mean, samples.map(\.bpm).max() ?? mean)
            }()
            rows.append(WorkoutRow(
                startTs: startTs, endTs: endTs,
                sport: Self.sportName(workout.workoutActivityType),
                source: HealthKitBridge.appleWorkoutSource,
                durationS: workout.duration > 0 ? workout.duration : Double(endTs - startTs),
                energyKcal: workout.totalEnergyBurned?.doubleValue(for: .kilocalorie()),
                avgHr: heartRate?.avg, maxHr: heartRate?.peak, strain: nil,
                distanceM: workout.totalDistance?.doubleValue(for: .meter()),
                zonesJSON: nil, notes: nil, steps: steps))
        }
        return rows
    }

    /// HealthKit has no direct step-count property on HKWorkout; query step samples for its time window.
    /// Return nil on query failure or no usable samples, preserving "unknown" rather than reporting zero.
    private static func fetchWorkoutSteps(for workout: HKWorkout, store: HKHealthStore) async throws -> Int? {
        guard let type = HKQuantityType.quantityType(forIdentifier: .stepCount) else { return nil }
        let predicate = HKQuery.predicateForSamples(withStart: workout.startDate, end: workout.endDate,
                                                     options: .strictStartDate)
        return try await store.boundedQuery { finish in
            HKStatisticsQuery(quantityType: type, quantitySamplePredicate: predicate,
                              options: .cumulativeSum) { _, statistics, error in
                guard error == nil,
                      let total = statistics?.sumQuantity()?.doubleValue(for: .count()),
                      total.isFinite, total >= 0 else {
                    finish(.success(nil)); return
                }
                finish(.success(Int(total.rounded())))
            }
        }
    }

    /// Read only HR samples associated with this HealthKit workout, excluding samples authored by NOOP.
    /// The workout association prevents same-window samples from unrelated sessions being counted.
    private static func fetchWorkoutHeartRate(for workout: HKWorkout, store: HKHealthStore) async throws -> [HRSample] {
        guard let type = HKQuantityType.quantityType(forIdentifier: .heartRate) else { return [] }
        let predicate = NSCompoundPredicate(andPredicateWithSubpredicates: [
            HKQuery.predicateForObjects(from: workout),
            Self.notNoopAuthored,
        ])
        return try await store.boundedQuery { finish in
            let sort = NSSortDescriptor(key: HKSampleSortIdentifierStartDate, ascending: true)
            return HKSampleQuery(sampleType: type, predicate: predicate,
                                 limit: HKObjectQueryNoLimit, sortDescriptors: [sort]) { _, samples, error in
                guard error == nil, let samples = samples as? [HKQuantitySample] else {
                    finish(.success([])); return
                }
                let unit = HKUnit.count().unitDivided(by: .minute())
                let result = samples.compactMap { sample -> HRSample? in
                    let bpm = sample.quantity.doubleValue(for: unit)
                    guard bpm.isFinite, bpm >= 25, bpm <= 240 else { return nil }
                    return HRSample(ts: Int(sample.startDate.timeIntervalSince1970), bpm: Int(bpm.rounded()))
                }
                finish(.success(result))
            }
        }
    }

    /// Source tag stamped on workouts imported from Apple Health. Matches the macOS importer's
    /// `WorkoutSource.appleHealthSource` ("apple-health") and `appleDeviceId`, so the workout list and
    /// source filters treat an iOS-read workout exactly like a macOS-imported one.
    static let appleWorkoutSource = "apple-health"

    /// Map an `HKWorkoutActivityType` to NOOP's human sport label. Strength training routes to the
    /// shared lifting sport so a gym session lands in the Lifting lane; anything we don't name explicitly
    /// falls back to a generic "Workout" rather than an opaque numeric type.
    private static func sportName(_ type: HKWorkoutActivityType) -> String {
        switch type {
        case .running:                    return "Running"
        case .walking:                    return "Walking"
        case .hiking:                     return "Hiking"
        case .cycling:                    return "Cycling"
        case .traditionalStrengthTraining,
             .functionalStrengthTraining: return LiftingImporter.sport
        case .highIntensityIntervalTraining: return "HIIT"
        case .coreTraining:               return "Core training"
        case .yoga:                       return "Yoga"
        case .pilates:                    return "Pilates"
        case .rowing:                     return "Rowing"
        case .elliptical:                 return "Elliptical"
        case .stairClimbing, .stairs:     return "Stairs"
        case .jumpRope:                   return "Jump rope"
        case .boxing, .kickboxing:        return "Boxing"
        case .basketball:                 return "Basketball"
        case .soccer:                     return "Soccer"
        case .americanFootball:           return "Football"
        case .baseball:                   return "Baseball"
        case .badminton:                  return "Badminton"
        case .tennis:                     return "Tennis"
        case .tableTennis:                return "Table tennis"
        case .volleyball:                 return "Volleyball"
        case .squash, .racquetball:       return "Squash"
        case .martialArts, .taiChi:       return "Martial arts"
        case .dance, .cardioDance, .socialDance: return "Dancing"
        case .golf:                       return "Golf"
        case .climbing:                   return "Climbing"
        case .downhillSkiing, .crossCountrySkiing: return "Skiing"
        case .snowboarding:               return "Snowboarding"
        case .swimming:                   return "Swimming"
        case .surfingSports:              return "Surfing"
        case .paddleSports:               return "Paddling"
        default:                          return "Workout"
        }
    }

    // MARK: - Entitlement detection (#348)

    enum Entitlement: Equatable, Sendable {
        case present, missing, disabled, malformed, unknown

        var blocksRequests: Bool { self == .missing || self == .disabled }
    }

    static let entitlement: Entitlement = {
        guard let url = Bundle.main.url(forResource: "embedded", withExtension: "mobileprovision")
        else { return .unknown }
        guard let data = try? Data(contentsOf: url) else { return .malformed }
        return parseEntitlement(data)
    }()

    nonisolated static func parseEntitlement(_ profile: Data?) -> Entitlement {
        guard let profile else { return .unknown }
        guard let start = profile.range(of: Data("<?xml".utf8)),
              let end = profile.range(of: Data("</plist>".utf8), in: start.lowerBound..<profile.endIndex),
              let plist = try? PropertyListSerialization.propertyList(
                from: profile.subdata(in: start.lowerBound..<end.upperBound), options: [], format: nil
              ) as? [String: Any],
              let entitlements = plist["Entitlements"] as? [String: Any] else { return .malformed }
        guard let value = entitlements["com.apple.developer.healthkit"] else { return .missing }
        guard let flag = value as? NSNumber, CFGetTypeID(flag) == CFBooleanGetTypeID() else { return .malformed }
        return flag.boolValue ? .present : .disabled
    }

    nonisolated private static func dayKey(ofSecond second: Int, calendar: Calendar) -> String {
        dayKey(Date(timeIntervalSince1970: TimeInterval(second)), calendar: calendar)
    }

    nonisolated private static func dayKey(_ date: Date, calendar: Calendar) -> String {
        date.formatted(Date.ISO8601FormatStyle(timeZone: calendar.timeZone).year().month().day())
    }
}

private extension WorkoutRow {
    /// This read of a workout, with the figures that are stored where it has none. Apple Health does not say whether a query was refused or
    /// found nothing, and one that failed says nothing about the workout. A workout that ends at another time now is another one.
    func keeping(_ stored: WorkoutRow?) -> WorkoutRow {
        guard let stored, stored.endTs == endTs else { return self }
        return WorkoutRow(startTs: startTs, endTs: endTs, sport: sport, source: source, durationS: durationS, energyKcal: energyKcal ?? stored.energyKcal,
                          avgHr: avgHr ?? stored.avgHr, maxHr: maxHr ?? stored.maxHr, strain: strain ?? stored.strain,
                          distanceM: distanceM ?? stored.distanceM, zonesJSON: zonesJSON ?? stored.zonesJSON, notes: notes ?? stored.notes,
                          steps: steps ?? stored.steps)
    }
}

enum HealthQueryError: LocalizedError {
    case timedOut

    var errorDescription: String? { String(localized: "Apple Health did not respond in time.") }
}

/// The callback, timer, and task cancellation compete for one continuation; only the winner stops the query.
@MainActor
func withBoundedTimeout<Value: Sendable>(
    _ duration: Duration,
    start: (@escaping @Sendable (Result<Value, Error>) -> Void) -> @Sendable () -> Void
) async throws -> Value {
    let pending = PendingHealthQuery<Value>()
    var timer: Task<Void, Never>?
    defer { timer?.cancel() }
    return try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { continuation in
            guard pending.arm(continuation) else {
                continuation.resume(throwing: CancellationError())
                return
            }
            let deadline = ContinuousClock.now + duration
            let stop = start { pending.takeContinuation()?.resume(with: $0) }
            switch pending.setStop(stop) {
            case .cancelled:
                stop()
                pending.takeContinuation()?.resume(throwing: CancellationError())
            case .alreadyFinished:
                break
            case .armed:
                timer = Task {
                    do { try await Task.sleep(until: deadline) } catch { return }
                    guard let continuation = pending.takeContinuation() else { return }
                    stop()
                    continuation.resume(throwing: HealthQueryError.timedOut)
                }
            }
        }
    } onCancel: {
        pending.cancel()
    }
}

private final class PendingHealthQuery<Value: Sendable>: @unchecked Sendable {
    enum StopResult { case armed, alreadyFinished, cancelled }

    private let lock = NSLock()
    private var continuation: CheckedContinuation<Value, Error>?
    private var stop: (@Sendable () -> Void)?
    private var cancelled = false
    private var settled = false

    func arm(_ continuation: CheckedContinuation<Value, Error>) -> Bool {
        lock.withLock {
            guard !cancelled, !settled else { return false }
            self.continuation = continuation
            return true
        }
    }

    func setStop(_ stop: @escaping @Sendable () -> Void) -> StopResult {
        lock.withLock {
            if cancelled { return .cancelled }
            if settled { return .alreadyFinished }
            self.stop = stop
            return .armed
        }
    }

    func takeContinuation() -> CheckedContinuation<Value, Error>? {
        lock.withLock {
            guard !settled, let current = continuation else { return nil }
            settled = true
            continuation = nil
            stop = nil
            return current
        }
    }

    func cancel() {
        let work: (CheckedContinuation<Value, Error>?, (@Sendable () -> Void)?) = lock.withLock {
            cancelled = true
            guard !settled else { return (nil, nil) }
            settled = true
            let current = continuation
            let stopFn = stop
            continuation = nil
            stop = nil
            return (current, stopFn)
        }
        work.1?()
        work.0?.resume(throwing: CancellationError())
    }
}

@MainActor
private extension HKHealthStore {
    func boundedQuery<Value: Sendable>(
        _ makeQuery: (@escaping @Sendable (Result<Value, Error>) -> Void) -> HKQuery
    ) async throws -> Value {
        try await withBoundedTimeout(.seconds(25)) { finish in
            let query = makeQuery(finish)
            execute(query)
            return { self.stop(query) }
        }
    }
}
#endif
