import Foundation
import Combine
import GooseAppState
import GooseBiohack
import os
import SQLite3
import StrandCore
import StrandAnalytics
import Testing
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

@MainActor
@Suite(.serialized)
struct GooseRawToGlassTests {
    private let id = GooseStrapLink.canonicalDeviceId

    @Test func lateSleepWriteFailureKeepsDebtUntilHistoricalPassCompletes() async throws {
        let db = try await Fixture()
        let calendar = Calendar.current
        let midnight = calendar.startOfDay(for: Date())
        let yesterday = try #require(calendar.date(byAdding: .day, value: -1, to: midnight))
        let today = StoreReader.localDayKey(midnight)
        let wakeDay = StoreReader.localDayKey(yesterday)
        try await seedNight(db.whoop, wake: Int(yesterday.timeIntervalSince1970) + 7 * 3600, offset: 0)
        try executeSQLite(at: db.whoop.databasePath, sql: """
            CREATE TRIGGER reject_sleep BEFORE INSERT ON sleepSession
            BEGIN SELECT RAISE(ABORT, 'sleep persistence fault'); END;
            """)
        let key = try await db.ledger.key(deviceId: id, clockEpoch: 0)
        let revision = try await db.ledger.prepareDataWrite(key)
        try await db.ledger.dataCommitted(key, revision: revision)
        let runner = GooseAnalysisRunner(store: db.coordinator, ledger: db.ledger, days: 3, body: { BodyDetails() })
        var publications = 0
        runner.onScoreCommitted = { publications += 1 }
        runner.request()
        await runner.settle()
        let computed = id + "-noop"
        // DailyAnalysisPass guards persistScoreWindow on successful sleep persistence.
        // A rejected sleep insert must leave the fresh store without a published daily score.
        #expect(try await db.whoop.sleepSessions(deviceId: computed, from: 0, to: .max, limit: 10).isEmpty)
        #expect(try await db.whoop.dailyMetrics(deviceId: computed, from: "0001-01-01", to: today).isEmpty)
        let debt = try await db.ledger.entry(for: key)
        #expect(debt.lastDurableDataRevision == revision && debt.pendingDataRevision == nil)
        #expect(debt.needsScore && debt.lastScoredRevision < revision)
        #expect(runner.lastError != nil && publications == 0)

        // Keep the fixture strictly historical, including when core would persist an empty current day.
        try executeSQLite(at: db.whoop.databasePath, sql: """
            DROP TRIGGER reject_sleep;
            CREATE TRIGGER historical_only BEFORE INSERT ON dailyMetric WHEN NEW.day = '\(today)'
            BEGIN SELECT RAISE(IGNORE); END;
            """)
        runner.request()
        await runner.settle()
        #expect(try await !db.whoop.sleepSessions(deviceId: computed, from: 0, to: .max, limit: 10).isEmpty)
        #expect(try await !db.whoop.dailyMetrics(deviceId: computed, from: wakeDay, to: wakeDay).isEmpty)
        #expect(try await db.whoop.dailyMetrics(deviceId: computed, from: today, to: today).isEmpty)
        #expect(try await db.ledger.entry(for: key).lastScoredRevision == revision)
        #expect(try await !db.ledger.entry(for: key).needsScore)
        #expect(runner.lastError == nil && publications == 1)
    }

    /// SHELL-034: Profile says that a detail was saved only when the scores stand on it.
    @Test func theRunnerSaysWhetherTheCoreHasTheBodyThatIsEntered() async throws {
        var entered = BodyDetails(weightKg: 80, heightCm: 180, ageYears: 30, sex: "male")
        // A store that cannot be opened takes nothing, and there is nothing to score either.
        let shut = GooseAnalysisRunner(store: .inert, body: { entered })
        #expect(shut.coreBody == .notYet(why: nil), "nobody has asked the core yet")
        shut.request()
        await shut.settle()
        guard case .notYet(let why?) = shut.coreBody else { Issue.record("a body that was not taken: \(shut.coreBody)"); return }
        #expect(!why.isEmpty && shut.lastError != nil)

        let db = try await Fixture()
        let runner = GooseAnalysisRunner(store: db.coordinator, ledger: db.ledger, body: { entered })
        runner.request()
        await runner.settle()
        #expect(runner.coreBody == .has && runner.lastError == nil)
        #expect(try CoreAnalysis.bodyDetailsChecked(from: db.whoop).weightKg == 80)
        entered.weightKg = 82 // saved on the page a moment ago
        #expect(runner.coreBody == .notYet(why: nil))
        runner.request()
        await runner.settle()
        #expect(runner.coreBody == .has)
        #expect(try CoreAnalysis.bodyDetailsChecked(from: db.whoop).weightKg == 82)
    }

    @Test(.timeLimit(.minutes(1)))
    func bothSampleTransitionsDrainAcceptedWritesAndKeepStoresSeparate() async throws {
        let db = try await Fixture()
        let suite = "goose.switch.\(db.directory.lastPathComponent)"
        let defaults = try #require(CountingDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let samples = db.directory.appendingPathComponent("samples")
        let previousFiles = GooseInSample.files
        defer { GooseInSample.files = previousFiles }
        let model = GooseAppModel(arguments: [], defaults: defaults, store: db.coordinator,
                                  liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
                                  readHealth: { .notRequested }, requestHealth: { .notRequested },
                                  analysis: GooseAnalysisRunner(store: db.coordinator, ledger: db.ledger, body: { BodyDetails() }),
                                  ownPages: defaults, ownFiles: .folder(db.directory), sampleRoot: samples)
        model.refresh()
        await model.settle()
        let live = try #require(model.presentBundle)
        #expect(model.store === db.coordinator && live.storesId == db.coordinator.id)
        let liveRow = GooseFoodEntry(id: "live-race", loggedAtEpochSec: live.today.nowEpochSec, name: "Live race",
                                     kcal: 120, proteinG: 4, carbsG: 20, fatG: 2)
        #expect(model.logFood(liveRow, caffeine: nil, source: .demo) == nil)

        // Generic writes cancel during a switch. Withdraw this request before a sample is opened.
        let generic = try #require(model.write(source: .live, failure: "Generic write") { _, _ in
            Issue.record("The generic operation ran after the switch began")
            return nil
        })
        model.prefs.demoMode = true
        model.prefs.demoMode = false
        #expect(model.isSwitchingSample)
        #expect(await generic.value == .failed("Generic write: cancelled"))
        await model.settle()
        #expect(model.mode == .live && model.store === db.coordinator)

        // Admission captures the store synchronously. Ask to switch in the same MainActor turn,
        // before the admitted Food task can start, so both session checks see the switch.
        let liveWrite = try #require(model.logFood(liveRow, caffeine: nil, source: live.mode))
        #expect(model.writing)
        model.prefs.demoMode = true
        #expect(model.mode == .live && model.isSwitchingSample && model.presentBundle == nil)
        #expect(model.write(source: .live, failure: "Should be refused") { _, _ in nil } == nil)
        #expect(model.logFood(liveRow, caffeine: nil, source: .live) == nil)
        #expect(await liveWrite.value == .saved)
        await model.settle()
        let sampleStore = model.store
        let sampleRow: GooseFoodEntry
        do {
            let sample = try #require(model.presentBundle)
            // The sample page uses the live renderer. Its coordinator owns a separate pair of stores.
            try #require(sample.mode == .live && model.mode == .demo)
            try #require(GooseWriterAdmission.shared.acceptsLiveWork && sampleStore !== db.coordinator)
            #expect(sample.storesId == sampleStore.id)
            #expect(try FileManager.default.contentsOfDirectory(atPath: samples.path).count == 1)
            #expect(try await db.whoop.foodLogEntries(from: live.today.dayIso, to: live.today.dayIso).map(\.id) == [liveRow.id])
            sampleRow = GooseFoodEntry(id: "sample-race", loggedAtEpochSec: sample.today.nowEpochSec, name: "Sample race",
                                       kcal: 40, proteinG: 2, carbsG: 5, fatG: 1)
            try await saveDuringSampleExit(model, row: sampleRow, source: sample.mode, liveID: liveRow.id)
        } catch {
            model.prefs.demoMode = false
            await model.settle()
            throw error
        }
        await model.settle()
        #expect(model.mode == .live && model.store === db.coordinator && GooseWriterAdmission.shared.acceptsLiveWork)
        // The sample is gone, its files and all. Whoever still holds its stores is refused.
        await #expect(throws: GooseWriterAdmission.Refusal.restoring) { try await sampleStore.logFood(sampleRow) }
        #expect(try FileManager.default.contentsOfDirectory(atPath: samples.path).isEmpty)
        #expect(model.logFood(sampleRow, caffeine: nil, source: .demo) == nil)
        #expect(try await db.whoop.foodLogEntries(from: "0001-01-01", to: "9999-12-31").map(\.id) == [liveRow.id])
    }

    private func saveDuringSampleExit(_ model: GooseAppModel, row: GooseFoodEntry, source: GooseDataMode,
                                      liveID: String) async throws {
        // Hold a reader until we can inspect the sample row. Exit waits for readers before deleting the files.
        let store = model.store
        let observed = OSAllocatedUnfairLock(initialState: [FoodLogEntry]())
        do {
            try await store.withStrapStore { whoop, _ in
                let ids = [liveID, row.id]
                #expect(try await whoop.foodLogEntries(ids: ids).isEmpty)
                // Start the app action without inheriting this reader's task-local lease (a reentrant write).
                let (write, switching, refused) = await Task.detached { @MainActor in
                    let write = model.logFood(row, caffeine: nil, source: source)
                    model.prefs.demoMode = false
                    let switching = model.writing && model.mode == .demo && model.isSwitchingSample && model.presentBundle == nil
                    let refused = model.logFood(row, caffeine: nil, source: .demo) == nil
                    return (write, switching, refused)
                }.value
                #expect(switching && refused)
                #expect(await write?.value == .saved)
                let saved = try await whoop.foodLogEntries(ids: ids)
                observed.withLock { $0 = saved }
            }
        } catch GooseWriterAdmission.Refusal.stale {
            // closeForGood can invalidate the read generation while waiting for the lease to end.
            #expect(model.mode == .live)
        }
        let saved = observed.withLock { $0 }
        #expect(saved.map(\.id) == [row.id])
        #expect(saved.first?.name == row.name)
    }

    @Test func delayedStrapCallbacksAreRefusedAcrossRestores() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let whoopPath = directory.appendingPathComponent("strap.sqlite").path
        let biohackPath = directory.appendingPathComponent("journal.sqlite").path
        let handle = GooseWhoopStoreHandle { try await WhoopStore(path: whoopPath) }
        let ledger = GooseOffloadLedger { directory.appendingPathComponent("ledger.json") }
        let store = GooseStoreCoordinator(whoopHandle: handle, openBiohack: {
            try SqliteBiohackStore(path: biohackPath, zone: .timeZone(.gmt), clock: { 0 })
        }, offloadLedger: ledger)
        let uuid = PassthroughSubject<String?, Never>()
        var rebindings = 0
        let source = SourceCoordinator(live: LiveState(), storeHandle: { try await handle.store() },
                                       startWhoop: {}, stopWhoop: {}, setWhoopPreferredPeripheral: { _ in },
                                       setWhoopActiveDeviceId: { _ in }, connectedPeripheralUUID: uuid.eraseToAnyPublisher(),
                                       didRebindStore: { rebindings += 1 })
        var disconnections = 0
        let link = GooseStrapLink(openStore: { try await handle.store() }, disconnectAction: { disconnections += 1 })
        let suite = "goose.reconnect.\(directory.lastPathComponent)"
        let defaults = try #require(CountingDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let ts = Int(Date().timeIntervalSince1970) - 10
        func samples(_ offset: Int) -> Streams {
            let instant = ts + offset
            return Streams(hr: [.init(ts: instant, bpm: 70, recvMs: Int64(instant) * 1000)])
        }
        _ = try await store.withBothStores { _, _, _ in true }
        let root = try await handle.store()
        let delayedDisconnect = try #require(link.disconnectActionForCurrentMode())
        let oldGeneration = GooseWriterAdmission.shared.generation
        let paired = UUID()
        BLEManager.persistReconnectIntent(paired, generation: oldGeneration, defaults: defaults)
        let baseline = defaults.writeCount
        let beforeCommit = try #require(source.callback())
        #expect(try await source.persist(Streams(), deviceId: id, callback: beforeCommit))
        let initialRebindings = rebindings

        _ = try await store.quiesceAndReopenForRestore { true }
        delayedDisconnect()
        BLEManager.persistReconnectIntent(UUID(), generation: oldGeneration, defaults: defaults)
        #expect(disconnections == 0 && defaults.writeCount == baseline)
        #expect(defaults.string(forKey: BLEManager.lastConnectedPeripheralKey) == paired.uuidString)
        let afterCommit = try await handle.store()
        #expect(afterCommit !== root)
        await #expect(throws: (any Error).self) { try await heartRateTimes(root) }
        await #expect(throws: GooseWriterAdmission.Refusal.self) {
            try await source.persist(samples(0), deviceId: id, callback: beforeCommit)
        }
        let beforeRollback = try #require(source.callback())
        #expect(try await source.persist(samples(1), deviceId: id, callback: beforeRollback))
        #expect(try await heartRateTimes(afterCommit) == [ts + 1])
        #expect(rebindings == initialRebindings + 1)

        await #expect(throws: CocoaError.self) {
            try await store.quiesceAndReopenForRestore { () throws -> Bool in throw CocoaError(.fileWriteUnknown) }
        }
        let afterRollback = try await handle.store()
        #expect(afterRollback !== afterCommit)
        await #expect(throws: (any Error).self) { try await heartRateTimes(afterCommit) }
        await #expect(throws: GooseWriterAdmission.Refusal.self) {
            try await source.persist(samples(2), deviceId: id, callback: beforeRollback)
        }
        let fresh = try #require(source.callback())
        #expect(try await source.persist(samples(3), deviceId: id, callback: fresh))
        #expect(try await heartRateTimes(afterRollback) == [ts + 1, ts + 3])
        #expect(rebindings == initialRebindings + 2)
        link.disconnect()
        #expect(disconnections == 1)
    }

    @Test func rawOnlyScoringPublishesComputedSiblingAndRespectsCausalRecovery() async throws {
        let db = try await Fixture()
        let calendar = Calendar.current
        let yesterday = try #require(calendar.date(byAdding: .day, value: -1, to: calendar.startOfDay(for: Date())))
        let anchor = yesterday.addingTimeInterval(15 * 3600)
        try await db.whoop.upsertDevice(id: id, mac: "goose-raw-to-glass", name: "WHOOP 5")
        for offset in (0..<5).reversed() {
            let midnight = try #require(calendar.date(byAdding: .day, value: -offset, to: yesterday))
            try await seedNight(db.whoop, wake: Int(midnight.timeIntervalSince1970) + 7 * 3600, offset: offset)
        }

        for source in [id, id + "-noop"] {
            #expect(try await db.whoop.dailyMetrics(deviceId: source, from: "0001-01-01", to: "9999-12-31").isEmpty)
            #expect(try await db.whoop.sleepSessions(deviceId: source, from: 0, to: .max, limit: 100).isEmpty)
        }
        let defaults = try #require(UserDefaults(suiteName: db.directory.lastPathComponent))
        defer { defaults.removePersistentDomain(forName: db.directory.lastPathComponent) }
        let runner = GooseAnalysisRunner(store: db.coordinator, ledger: db.ledger)
        let model = GooseAppModel(arguments: [], defaults: defaults, store: db.coordinator, now: { anchor },
                                  readHealth: { .notRequested }, analysis: runner)
        #expect(model.mode == .live)
        model.observeStoreCommits()
        model.refresh()
        await model.settle()
        #expect(model.presentBundle?.today.metrics.hrvMs == nil)

        let key = try await db.ledger.key(deviceId: id, clockEpoch: 0)
        let revision = try await db.ledger.prepareDataWrite(key)
        try await db.ledger.dataCommitted(key, revision: revision)
        runner.request()
        runner.request()
        let startup = ContinuousClock.now.advanced(by: .seconds(3))
        while !runner.isScoring && ContinuousClock.now < startup {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(model.isScoring && model.scoringProgress == 0)
        await runner.settle()
        #expect(runner.lastError == nil)
        #expect(try await db.ledger.entry(for: key).lastScoredRevision == revision)

        let deadline = ContinuousClock.now.advanced(by: .seconds(6))
        while model.presentBundle?.today.metrics.recoveryPct == nil && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(30))
        }
        let current = try #require(model.presentBundle)
        #expect(current.today.metrics.sleepMinutes ?? 0 > 360)
        #expect(current.today.metrics.restingHrBpm ?? 0 > 40)
        #expect(current.today.metrics.hrvRmssdMs ?? 0 > 0)
        #expect(current.today.metrics.provenance(of: .hrv)?.deviceId == id + "-noop")
        #expect(current.today.metrics.recoveryPct != nil)
        #expect(current.calibration?.validNights == 5)
        #expect(try await db.whoop.dailyMetrics(deviceId: id, from: "0001-01-01", to: "9999-12-31").isEmpty)

        let latest = try #require(PkLocalDate(iso: current.today.dayIso))
        let first = try await db.coordinator.liveBundle(day: latest.plusDays(-4), now: anchor)
        #expect(first.calibration?.stage == .seeding && first.calibration?.validNights == 1)
        #expect(first.today.metrics.recoveryPct == nil)
        let fourth = try await db.coordinator.liveBundle(day: latest.plusDays(-1), now: anchor)
        #expect(fourth.calibration?.validNights == 4 && fourth.today.metrics.recoveryPct == nil)

        let third = latest.plusDays(-2)
        let scoredThird = try #require(try await db.whoop.dailyMetrics(deviceId: id + "-noop", from: third.description,
                                                                      to: third.description).first)
        // The imported archive can supply a score the live calibration must withdraw on the third morning.
        try await db.whoop.upsertDailyMetrics([row(third.description, hrv: 88, recovery: 72)], deviceId: id)
        let earlier = try await db.coordinator.liveBundle(day: third, now: anchor)
        #expect(earlier.calibration?.validNights == 3)
        #expect(earlier.today.metrics.hrvRmssdMs == scoredThird.avgHrv)
        #expect(earlier.today.metrics.recoveryPct == nil)
        #expect(earlier.inputs.trends.days.last?.recoveryPct == nil)
    }

    @Test func sdnnAliasesAndInvalidOxygenCannotBecomeRmssdOrAnOxygenReading() async throws {
        let db = try await Fixture()
        let now = Date()
        // The day Today is built for is the 04:00 biological one, which is the previous calendar date before 04:00
        // local. Keying the rows to the calendar date instead made this test fail between midnight and 04:00.
        let day = GooseStoreCoordinator.today(.live, now: now).description
        try await db.whoop.upsertDailyMetrics([row(day, hrv: 88, oxygen: 0.97)], deviceId: "apple-health")
        try await db.whoop.upsertDailyMetrics([row(day, hrv: nil, oxygen: 110)], deviceId: id + "-noop")
        let bundle = try await db.coordinator.liveBundle(now: now)
        #expect(bundle.today.metrics.hrvMs == nil && bundle.inputs.sdnnByDay == [day: 88])
        #expect(bundle.today.metrics.hrvRmssdMs == nil && bundle.calibration?.validNights == 0)
        #expect(bundle.inputs.trends.days.last?.hrvMs == nil)
        #expect(bundle.today.metrics.spo2Pct == 97 && bundle.today.metrics.provenance(of: .spo2)?.deviceId == "apple-health")
        #expect(GooseLiveInputs.normalizeOxygen(.nan) == nil && GooseLiveInputs.normalizeOxygen(101) == nil)
    }

    @Test func pagedSourcesKeepBothBeatsAtEqualSecondAndReportOverflow() async throws {
        let db = try await Fixture()
        let start = Int(Date().timeIntervalSince1970) - 7200
        let rows = (0..<7200).map { RRInterval(ts: start + $0 / 2, rrMs: 499 + $0 % 2) }
        _ = try await db.whoop.insert(Streams(rr: rows), deviceId: id, clock: .strapClockRaw)
        let reader = try GooseLiveInputs.reader(db.whoop)
        let complete = await reader.rrWithProvenance(from: start, to: start + 3600, pageSize: 601)
        #expect(!complete.truncated && complete.sources.first?.status == .complete)
        #expect(complete.intervals.count == 7200 && complete.intervals.last?.ts == start + 3599)
        let capped = await reader.rrWithProvenance(from: start, to: start + 3600, maxRowsPerSource: 6000)
        #expect(capped.truncated && capped.sources.first?.status == .overflow)
        #expect(capped.intervals.last?.ts != complete.intervals.last?.ts)
    }

    @Test func rrPagesPreserveEqualSequencesAcrossColdBoundaryAndReportPerSourceOverflow() async throws {
        let db = try await Fixture()
        let start = (Int(Date().timeIntervalSince1970) / 3600 - 3) * 3600
        try insertRRIntervalsSQLite(at: db.whoop.databasePath, rows: [
            (id, start + 3599, 800, 0, nil),
            (id, start + 3599, 800, 1, nil),
        ])
        let compacted = try await db.whoop.compactColdHours(olderThanDays: 0, maxHoursPerRun: 1)
        #expect(compacted.hoursCompacted == 1)
        let alias = "test-strap"
        try insertRRIntervalsSQLite(at: db.whoop.databasePath, rows: [
            (id, start + 3599, 800, 1, nil),    // hot redrain of the same beat
            (id, start + 3599, 800, 2, nil),    // separate beat at the same timestamp
            (id, start + 3600, 801, 0, nil),
            (alias, start + 3600, 801, 0, nil), // cross-source overlap
            (alias, start + 3601, 805, 0, nil),
        ])
        let reader = StoreReader(store: db.whoop, activeDeviceId: alias, registeredWhoopIds: [alias, id])
        let full = await reader.rrWithProvenance(from: start + 3598, to: start + 3602, pageSize: 1)
        #expect(!full.truncated)
        #expect(full.sources.first { $0.deviceId == id }?.intervals.filter { $0.ts == start + 3599 }.map(\.seq) == [0, 1, 2])
        #expect(full.intervals.count == 5)
        let capped = await reader.rrWithProvenance(from: start + 3598, to: start + 3602, pageSize: 1, maxRowsPerSource: 2)
        #expect(capped.truncated)
        #expect(capped.sources.first { $0.deviceId == alias }?.status == .complete)
        #expect(capped.sources.first { $0.deviceId == id }?.status == .overflow)
        #expect(capped.intervals.count == 4)
    }

    @Test func rrPageSeeksScaleFrom8000To64000Beats() async throws {
        let small = try await Fixture(), large = try await Fixture()
        let ring = "oura-r4"
        let start = (Int(Date().timeIntervalSince1970) / 3600 - 72) * 3600
        let pageSize = 256
        func seed(_ fixture: Fixture, count: Int) async throws {
            let device = PairedDevice(id: ring, brand: "Oura", model: "Ring 4", sourceKind: .oura,
                                      capabilities: [.hrv], status: .paired, addedAt: start, lastSeenAt: start)
            try fixture.whoop.deviceRegistry.add(device)
            var rrRows: [(deviceId: String, ts: Int, rrMs: Int, seq: Int, srcChannel: Int?)] = []
            rrRows.reserveCapacity(count + count / 4)
            for i in 0..<count {
                let ts = start + i / 2, value = 450 + i % 239
                rrRows.append((ring, ts, value, i % 2, RRSourceChannel.greenQuality.rawValue))
                if i.isMultiple(of: 4) {
                    rrRows.append((ring, ts, value + 250, 0, RRSourceChannel.ibiAmplitude.rawValue))
                }
            }
            try insertRRIntervalsSQLite(at: fixture.whoop.databasePath, rows: rrRows)
        }
        try await seed(small, count: 8_000)
        try await seed(large, count: 64_000)
        func timed(_ fixture: Fixture, count: Int) async throws -> Duration {
            let clock = ContinuousClock(), began = clock.now
            let result = await fixture.whoop.rrWithProvenance(deviceId: ring, from: start, to: start + count / 2,
                                                               pageSize: pageSize, explainQueries: true)
            let elapsed = began.duration(to: clock.now)
            #expect(result.status == .complete && result.intervals.count == count)
            #expect(result.intervals.last?.ts == start + count / 2 - 1)
            let scan = try #require(result.scan)
            #expect(scan.hourlyRollups == 1 && scan.largestPage == pageSize)
            #expect(scan.pageQueries <= 2 * (count * 5 / (4 * pageSize) + 1))
            #expect(scan.queryPlans["sameSecond"]?.contains { $0.contains("SEARCH") && $0.contains("ts=?") } == true)
            #expect(scan.queryPlans["followingSeconds"]?.contains { $0.contains("SEARCH") && $0.contains("ts>?") } == true)
            #expect(scan.queryPlans.values.flatMap { $0 }.allSatisfy { !$0.contains("SCAN rrInterval") && !$0.contains("TEMP B-TREE") })
            return elapsed
        }
        _ = try await timed(small, count: 8_000)
        _ = try await timed(large, count: 64_000)
        var one: [Duration] = [], eight: [Duration] = []
        for _ in 0..<7 {
            one.append(try await timed(small, count: 8_000))
            eight.append(try await timed(large, count: 64_000))
        }
        let ratio = eight.sorted()[3] / one.sorted()[3]
        print("Goose R-R seek scaling: 8,000 \(one), 64,000 \(eight); median ratio \(ratio)")
        #expect(ratio <= 9)
    }

    @Test func circadianQueryKeepsBothEdgesAndClipsStraddlingStages() async throws {
        let db = try await Fixture()
        // Pin anchor to 09:00 UTC yesterday so the two fixture sleep spans (start±5400 and anchor-5h..anchor-1h)
        // always land in separate overnight UTC sleep days regardless of wall-clock test execution hour.
        let anchor = (Int64(Date().timeIntervalSince1970) / 86_400 - 1) * 86_400 + 9 * 3600
        let window = GooseCircadianWindow(anchor: anchor).range
        let start = Int(window.lowerBound), last = Int(window.upperBound)
        let rowTimes = [start - 1, start, Int(anchor), last - 1, last]
        _ = try await db.whoop.insert(Streams(hr: rowTimes.enumerated().map { .init(ts: $0.element, bpm: 50 + $0.offset) }),
                                     deviceId: id, clock: .strapClockRaw)
        let stages = AnalyticsEngine.encodeStages([.init(start: start - 5400, end: start + 5400, stage: "light")])
        try await db.whoop.upsertSleepSessions([.init(startTs: start - 5400, endTs: start + 5400, efficiency: 1,
                                                     restingHr: 52, avgHrv: 20, stagesJSON: stages)], deviceId: id + "-noop")
        let reads = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: Double(anchor)), timeZone: .gmt,
                                         doses: [], schedules: [], food: [], metrics: [], dayCount: 1)
        let reader = try GooseLiveInputs.reader(db.whoop)
        let result = try await GooseStoreCoordinator.readTelemetry(reader, reads: reads, historical: false)
        #expect(result.telemetry.window?.range.count == 129_600)
        #expect(result.telemetry.hrSamples.map(\.bpm) == [51, 52, 53])
        #expect(result.telemetry.sleepStages.first?.startEpochSec == Int64(start))
        #expect(result.telemetry.sleepStages.last?.endEpochSec == Int64(start + 5400))
        let historical = try await GooseStoreCoordinator.readTelemetry(reader, reads: reads, historical: true)
        #expect(historical.telemetry.hrSamples.map(\.bpm) == [51, 52])

        let onset = Int(anchor) - 18_000, wake = Int(anchor) - 3600
        let laterStages = AnalyticsEngine.encodeStages([.init(start: onset, end: wake, stage: "rem")])
        try await db.whoop.upsertSleepSessions([.init(startTs: onset, endTs: wake, efficiency: 1,
                                                     restingHr: nil, avgHrv: nil, stagesJSON: laterStages)], deviceId: id + "-noop")
        let aroundNight = [onset - 600, onset - 300, wake, wake + 300]
        _ = try await db.whoop.insert(Streams(hr: aroundNight.map { .init(ts: $0, bpm: 42) }),
                                     deviceId: id, clock: .strapClockRaw)
        let missingNadir = try await GooseStoreCoordinator.readTelemetry(reader, reads: reads, historical: false)
        #expect(missingNadir.night?.startEpochSec == Int64(onset))
        #expect(missingNadir.nadir == nil)
        let phaseNight = try #require(missingNadir.telemetry.phaseLockNights.last)
        #expect(phaseNight.triggerEpochs[.hrNadir] == nil && phaseNight.hrSamples.count >= 4)
    }

    @Test func mainAndAlignedNightNadirsUseOnlyExplicitlyAsleepBuckets() async throws {
        let db = try await Fixture()
        // 23:00 yesterday, so the night that ends at 01:01 belongs to the day it is read on.
        let anchor = (Int(Date().timeIntervalSince1970) / 86_400 - 1) * 86_400 + 23 * 3_600
        let windowEdge = anchor - 86_400
        let start = windowEdge - 5100, wake = windowEdge + 7300
        let points = [(windowEdge - 300, 42), (windowEdge, 47), (windowEdge + 300, 49),
                      (windowEdge + 600, 55), (windowEdge + 900, 60), (windowEdge + 1200, 58),
                      (windowEdge + 7200, 41)]
        _ = try await db.whoop.insert(Streams(hr: points.map { .init(ts: $0.0, bpm: $0.1) }),
                                     deviceId: id, clock: .strapClockRaw)
        let reads = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: Double(anchor)), timeZone: .gmt,
                                         doses: [], schedules: [], food: [], metrics: [], dayCount: 1)
        let reader = try GooseLiveInputs.reader(db.whoop)
        func measure(_ stages: String?, expectsNight: Bool = true) async throws -> (main: Int64?, aligned: Int64?) {
            let computed = id + "-noop"
            // A re-serve preserves richer staging. Exercise each stored stage representation independently.
            _ = try await db.whoop.deleteSleepSession(deviceId: computed, startTs: start)
            try await db.whoop.upsertSleepSessions([.init(startTs: start, endTs: wake, efficiency: 1,
                                                         restingHr: nil, avgHrv: nil, stagesJSON: stages)], deviceId: computed)
            let result = try await GooseStoreCoordinator.readTelemetry(reader, reads: reads, historical: false)
            if !expectsNight {
                #expect(result.night == nil && result.telemetry.phaseLockNights.isEmpty)
                return (result.nadir, nil)
            }
            #expect(result.night?.startEpochSec == Int64(start))
            let aligned = try #require(result.telemetry.phaseLockNights.last)
            #expect(aligned.triggerEpochs[.hrNadir] == aligned.nadirEpochSec)
            if stages?.hasPrefix("{") == true { #expect(result.telemetry.sleepStages.isEmpty) }
            return (result.nadir, aligned.nadirEpochSec)
        }
        let awake = try await measure(AnalyticsEngine.encodeStages([.init(start: start, end: wake, stage: "wake")]), expectsNight: false)
        #expect(awake.main == nil && awake.aligned == nil)
        let awakeReadings = try await measure(AnalyticsEngine.encodeStages([
            .init(start: start, end: windowEdge + 1500, stage: "awake"),
            .init(start: windowEdge + 1500, end: windowEdge + 7200, stage: "deep"),
            .init(start: windowEdge + 7200, end: wake, stage: "awake")
        ]))
        #expect(awakeReadings.main == nil && awakeReadings.aligned == nil)
        let mixed = try await measure(AnalyticsEngine.encodeStages([
            .init(start: start, end: windowEdge + 300, stage: "awake"),
            .init(start: windowEdge + 300, end: windowEdge + 600, stage: "unknown"),
            .init(start: windowEdge + 600, end: windowEdge + 1200, stage: "rem"),
            .init(start: windowEdge + 1200, end: wake, stage: "light")
        ]))
        #expect(mixed.main == Int64(windowEdge + 600) && mixed.aligned == mixed.main)
        let missing = try await measure(#"{"light": 75}"#)
        #expect(missing.main == nil && missing.aligned == nil)
        let missingTotals = try await measure(nil, expectsNight: false)
        #expect(missingTotals.main == nil && missingTotals.aligned == nil)
    }

    /// The live read carries each night's stored sleep need into Today: a store whose night has `sleep_need_min` (the
    /// daily pass writes it in minutes under the computed id) gives Today's tile that need in minutes; a store with no
    /// need for the night (and none before it) gives nil, so the Sleep tile draws no bar rather than an empty track.
    @Test func liveReadsCarryTonightsStoredSleepNeedIntoToday() async throws {
        let end = try #require(PkLocalDate(iso: "2026-12-01"))
        let now = Date(timeIntervalSince1970: Double(end.epochDay * 86_400 + 43_200))
        let withNeed = try await Fixture()
        try await withNeed.whoop.upsertDailyMetrics([row(end.description, hrv: 60)], deviceId: id + "-noop")
        _ = try await withNeed.whoop.upsertMetricSeries([MetricPoint(day: end.description, key: RestTraitLookup.needKey, value: 465),
                                                         MetricPoint(day: end.plusDays(-10).description, key: RestTraitLookup.needKey,
                                                                     value: 440)],
                                                        deviceId: id + "-noop")
        let measured = try await GooseStoreCoordinator.readLive(withNeed.whoop, withNeed.biohack, now: now, timeZone: .gmt, days: 7)
        // Only the nights the 3-night rule can use are read: the 10-night-old need is never fetched.
        #expect(measured.restTraits.needMinByDay == [end.description: 465])
        #expect(GooseLiveInputs.make(measured).today.metrics.sleepNeedMinutes == 465)

        let withoutNeed = try await Fixture()
        try await withoutNeed.whoop.upsertDailyMetrics([row(end.description, hrv: 60)], deviceId: id + "-noop")
        let unmeasured = try await GooseStoreCoordinator.readLive(withoutNeed.whoop, withoutNeed.biohack, now: now, timeZone: .gmt, days: 7)
        #expect(unmeasured.restTraits.needMinByDay.isEmpty)
        #expect(GooseLiveInputs.make(unmeasured).today.metrics.sleepNeedMinutes == nil)
    }

    /// A past day's page reads the stores as they stood at that day (`liveBundle(day:)` → `readLive(now:)` at the day),
    /// so it takes its own night's sleep need, else one carried at most 3 nights back from that day (disclosed on the
    /// Sleep tile), else none; never today's need and never a later night's.
    @Test func aPastDayTakesItsOwnNightsSleepNeed() async throws {
        let store = try await Fixture()
        // Stored needs: Sat 28 Nov (own) and Wed 25 Nov; nothing on 21–24 Nov. Today (1 Dec) has its own, never used below.
        _ = try await store.whoop.upsertMetricSeries([
            MetricPoint(day: "2026-11-28", key: RestTraitLookup.needKey, value: 470),
            MetricPoint(day: "2026-11-25", key: RestTraitLookup.needKey, value: 455),
            MetricPoint(day: "2026-12-01", key: RestTraitLookup.needKey, value: 480),
        ], deviceId: id + "-noop")
        func page(_ iso: String) async throws -> GooseDayMetrics {
            let day = try #require(PkLocalDate(iso: iso))
            let now = Date(timeIntervalSince1970: Double(day.epochDay * 86_400 + 43_200))
            let reads = try await GooseStoreCoordinator.readLive(store.whoop, store.biohack, now: now, timeZone: .gmt, days: 7)
            return GooseLiveInputs.make(reads).today.metrics
        }
        let own = try await page("2026-11-28")
        #expect(own.sleepNeedMinutes == 470 && TodayVitalsLayout.carriedSleepNeedText(own) == nil)
        let carried = try await page("2026-11-27")   // 2 nights after the 25th's need; the 28th is later, never used
        #expect(carried.sleepNeedMinutes == 455 && TodayVitalsLayout.carriedSleepNeedText(carried) == "need from Wed")
        let none = try await page("2026-11-24")      // nothing on the 21st–24th; the 25th is later
        #expect(none.sleepNeedMinutes == nil && TodayVitalsLayout.carriedSleepNeedText(none) == nil)
    }

    /// The far edge of the 3-night rule and the 04:00 day boundary, read from the store. A need stored 3 nights back is
    /// carried and said; 4 nights back it is not even read. At 03:59 the page is still the previous logical day, so it
    /// takes that day's own need and does not read the next day's; at 04:00 the new day takes its own.
    @Test func theCarriedSleepNeedStopsAtThreeNightsAndTheDayTurnsAt0400() async throws {
        func page(_ store: Fixture, _ iso: String,
                  secondsIntoDay: Int64 = 43_200) async throws -> (reads: GooseLiveInputs.Reads, metrics: GooseDayMetrics) {
            let day = try #require(PkLocalDate(iso: iso))
            let now = Date(timeIntervalSince1970: Double(day.epochDay * 86_400 + secondsIntoDay))
            let reads = try await GooseStoreCoordinator.readLive(store.whoop, store.biohack, now: now, timeZone: .gmt, days: 7)
            return (reads, GooseLiveInputs.make(reads).today.metrics)
        }

        let edge = try await Fixture()
        _ = try await edge.whoop.upsertMetricSeries([MetricPoint(day: "2026-11-27", key: RestTraitLookup.needKey, value: 455)],
                                                    deviceId: id + "-noop")
        let threeBack = try await page(edge, "2026-11-30")   // Mon 30 Nov: Fri 27 Nov is 3 nights back
        #expect(threeBack.metrics.sleepNeedMinutes == 455)
        #expect(TodayVitalsLayout.carriedSleepNeedText(threeBack.metrics) == "need from Fri")
        let fourBack = try await page(edge, "2026-12-01")    // Tue 1 Dec: Fri 27 Nov is 4 nights back
        #expect(fourBack.reads.restTraits.needMinByDay.isEmpty)
        #expect(fourBack.metrics.sleepNeedMinutes == nil && TodayVitalsLayout.carriedSleepNeedText(fourBack.metrics) == nil)

        let boundary = try await Fixture()
        _ = try await boundary.whoop.upsertMetricSeries([
            MetricPoint(day: "2026-11-30", key: RestTraitLookup.needKey, value: 470),
            MetricPoint(day: "2026-12-01", key: RestTraitLookup.needKey, value: 480),
        ], deviceId: id + "-noop")
        let lateNight = try await page(boundary, "2026-12-01", secondsIntoDay: 3 * 3_600 + 59 * 60)   // 03:59 on 1 Dec
        #expect(lateNight.metrics.sleepNeedMinutes == 470)
        #expect(TodayVitalsLayout.carriedSleepNeedText(lateNight.metrics) == nil)
        #expect(lateNight.reads.restTraits.needMinByDay["2026-12-01"] == nil)
        let morning = try await page(boundary, "2026-12-01", secondsIntoDay: 4 * 3_600)              // 04:00 on 1 Dec
        #expect(morning.metrics.sleepNeedMinutes == 480)
        #expect(TodayVitalsLayout.carriedSleepNeedText(morning.metrics) == nil)
    }

    @Test func multiSourceLiveReadsScaleFrom90To720Days() async throws {
        let small = try await Fixture()
        let large = try await Fixture()
        let end = try #require(PkLocalDate(iso: "2026-12-01"))
        let now = Date(timeIntervalSince1970: Double(end.epochDay * 86_400 + 43_200))
        func seed(_ fixture: Fixture, _ count: Int) async throws {
            let days = (0..<count).map { end.plusDays(-Int64($0)).description }
            try await fixture.whoop.upsertDailyMetrics(days.map { row($0, hrv: 28, oxygen: nil) }, deviceId: id + "-noop")
            try await fixture.whoop.upsertDailyMetrics(days.map { row($0, hrv: 88, oxygen: 0.96) }, deviceId: "apple-health")
            try await fixture.whoop.upsertDailyMetrics(days.map { row($0, hrv: nil, oxygen: 99) }, deviceId: "csv-test")
        }
        try await seed(small, 90)
        try await seed(large, 720)
        func timed(_ fixture: Fixture, _ count: Int) async throws -> Duration {
            let clock = ContinuousClock()
            let start = clock.now
            let reads = try await GooseStoreCoordinator.readLive(fixture.whoop, fixture.biohack, now: now, timeZone: .gmt, days: count)
            let elapsed = start.duration(to: clock.now)
            let days = try #require(reads.resolved)
            #expect(days.count == count)
            #expect(days[end.plusDays(-Int64(count - 1)).description]?.hrvRmssdMs == 28)
            #expect(days[end.description]?.spo2Pct == 96)
            return elapsed
        }
        _ = try await timed(small, 90)
        _ = try await timed(large, 720)
        var smallTimes = [Duration](), largeTimes = [Duration]()
        for _ in 0..<9 {
            smallTimes.append(try await timed(small, 90))
            largeTimes.append(try await timed(large, 720))
        }
        let one = smallTimes.sorted()[4], eight = largeTimes.sorted()[4]
        print("Goose liveReads scaling: 90d \(smallTimes), 720d \(largeTimes); median ratio \(eight / one)")
        #expect(eight / one <= 9)
        #expect((one * 64) / one > 9)
    }

    @Test func journalSegmentKeepsItsCivilPageAtTwoInTheMorning() async throws {
        let db = try await Fixture()
        let now = try #require(Calendar.current.date(bySettingHour: 2, minute: 0, second: 0, of: Date()))
        let name = db.directory.lastPathComponent
        let defaults = try #require(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let model = GooseAppModel(arguments: [], defaults: defaults, store: db.coordinator, now: { now },
                                  readHealth: { .notRequested })
        #expect(model.today == model.journalToday)
        model.stepPage(-1)
        let prior = model.pageOverride
        #expect(prior == model.today.plusDays(-1) && model.pageDay == prior)
        model.selectJournalSegment(.food)
        #expect(model.journalSegment == .food && model.pageOverride == prior && model.showsPastDay)
        model.selectJournalSegment(.doses)
        #expect(model.journalSegment == .doses && model.pageOverride == prior)
        model.resetPage()
        #expect(model.pageDay == model.journalToday && !model.showsPastDay)
        await model.settle()
    }

    @Test func sampleJournalWritesAreVisibleUntilExitAndNeverTouchDefaultsOrLiveRows() async throws {
        let db = try await Fixture()
        let suite = "goose.raw-sample.\(db.directory.lastPathComponent)"
        let defaults = try #require(CountingDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: "goose.prefs.demo_mode")
        let originalWrites = defaults.writeCount
        #expect(originalWrites > 0)
        // At 21:35 the BPC-157 of 21:30 is due, 250 µg from Vial C, which holds 1.75 mg.
        let model = GooseAppModel(arguments: [], defaults: defaults, store: db.coordinator, now: { SamplePerson.at(21, 35) },
                                  readHealth: { .notRequested }, sampleRoot: db.directory.appendingPathComponent("samples"))
        #expect(model.mode == .live)
        model.prefs.demoMode = true
        await model.settle()
        let sample = try #require(model.presentBundle)
        #expect(!sample.inputs.substances.doses.isEmpty && !sample.vials.isEmpty)
        let meal = GooseFoodEntry(id: "sample-meal", loggedAtEpochSec: sample.today.nowEpochSec, name: "Sample lunch",
                                  kcal: 180, proteinG: 5, carbsG: 20, fatG: 8)
        let dose = GooseDoseRecord(id: "sample-journal-dose", compoundId: PkCompoundCatalog.caffeine.id,
                                   amount: 25, unit: .mg, takenAtEpochSec: sample.today.nowEpochSec)
        let slot = try #require(sample.substances.dueCheckIns.first { $0.compoundId == "bpc_157" })
        func left(_ bundle: GooseSnapshotBundle) -> Double? { bundle.vials.first { $0.label == "Vial C" }?.remainingAmount }
        #expect(left(sample) == 1.75)
        // A page names its bundle's mode, or whose data shows. Both mean the sample here.
        #expect(await model.logFood(meal, caffeine: nil, source: .demo)?.value == .saved)
        #expect(await model.logDose(dose, source: sample.mode)?.value == .saved)
        #expect(await model.takeAll([slot], vials: SamplePerson.vials(for: [slot], in: sample), shown: sample.today.shownDoses, source: sample.mode,
                                    onReceipt: { _ in })?.value == .saved)
        model.prefs.pureOled.toggle()
        await model.settle()
        let logged = try #require(model.presentBundle)
        #expect(logged.inputs.foodDay.entries.contains { $0.id == meal.id })
        #expect(logged.inputs.substances.doses.contains { $0.id == dose.id })
        #expect(logged.inputs.substances.doses.contains { $0.externalRefId == slot.slotKey })
        #expect(left(logged) == 1.5 && !logged.substances.dueCheckIns.contains { $0.slotKey == slot.slotKey })
        #expect(defaults.writeCount == originalWrites)

        model.prefs.demoMode = false
        model.prefs.demoMode = true
        await model.settle()
        let fresh = try #require(model.presentBundle)
        #expect(!fresh.inputs.foodDay.entries.contains { $0.id == meal.id })
        #expect(!fresh.inputs.substances.doses.contains { $0.id == dose.id || $0.externalRefId == slot.slotKey })
        #expect(left(fresh) == 1.75)
        #expect(!model.prefs.pureOled && defaults.writeCount == originalWrites)
        #expect(try await db.biohack.listAllDoses().isEmpty)
        #expect(try await db.whoop.foodLogEntries(from: "0001-01-01", to: "9999-12-31").isEmpty)
    }

    private final class CountingDefaults: UserDefaults, @unchecked Sendable {
        private let writes = OSAllocatedUnfairLock(initialState: 0)
        var writeCount: Int { writes.withLock { $0 } }

        override func set(_ value: Any?, forKey key: String) {
            writes.withLock { $0 += 1 }
            super.set(value, forKey: key)
        }

        override func set(_ value: Bool, forKey key: String) {
            writes.withLock { $0 += 1 }
            super.set(value, forKey: key)
        }

        override func removeObject(forKey key: String) {
            writes.withLock { $0 += 1 }
            super.removeObject(forKey: key)
        }
    }

    private func row(_ day: String, hrv: Double?, oxygen: Double? = nil, recovery: Double? = nil) -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: 415, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil,
                    disturbances: nil, restingHr: 52, avgHrv: hrv, recovery: recovery, strain: nil,
                    exerciseCount: nil, spo2Pct: oxygen)
    }

    private func seedNight(_ store: WhoopStore, wake: Int, offset: Int) async throws {
        let start = wake - 28_800
        var hr: [HRSample] = [], rr: [RRInterval] = [], motion: [GravitySample] = [], temperature: [SkinTempSample] = []
        var nextBeatMs = (start - 7200) * 1000
        for i in -7200..<36_000 {
            let asleep = (0..<28_800).contains(i)
            let ts = start + i
            let block = max(i, 0) / 1800 % 4
            let bpm = asleep ? [57, 52, 55, 61][block] + (i / 19 % 5 - 2) : 82 + i % 7
            hr.append(.init(ts: ts, bpm: bpm))
            while nextBeatMs < (ts + 1) * 1000 {
                let interval = 60_000 / bpm + Int(34 * sin(Double(nextBeatMs % 53_000) * 0.001))
                rr.append(.init(ts: nextBeatMs / 1000, rrMs: interval))
                nextBeatMs += interval
            }
            motion.append(.init(ts: ts, x: asleep ? Double(i % 11) * 0.0003 : Double(i % 3) * 0.12, y: 0, z: 1))
            if i % 10 == 0 { temperature.append(.init(ts: ts, raw: 3290 + offset % 3 * 10)) }
        }
        _ = try await store.insert(Streams(hr: hr, rr: rr, skinTemp: temperature, gravity: motion), deviceId: id, clock: .strapClockRaw)
    }

    private final class Fixture {
        let directory: URL
        let whoop: WhoopStore
        let biohack: SqliteBiohackStore
        let ledger: GooseOffloadLedger
        let coordinator: GooseStoreCoordinator

        init() async throws {
            let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            self.directory = directory
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let whoop = try await WhoopStore(path: directory.appendingPathComponent("whoop.sqlite").path)
            let biohack = try SqliteBiohackStore(path: directory.appendingPathComponent("biohack.sqlite").path,
                                               zone: .timeZone(.gmt), clock: { Int64(Date().timeIntervalSince1970) })
            let ledger = GooseOffloadLedger { directory.appendingPathComponent("ledger.json") }
            self.whoop = whoop
            self.biohack = biohack
            self.ledger = ledger
            coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { whoop },
                                                openBiohack: { biohack }, offloadLedger: ledger)
        }

        deinit {
            let (directory, whoop, biohack) = (directory, whoop, biohack)
            Task.detached {
                do {
                    try await biohack.close()
                    try whoop.close()
                    try FileManager.default.removeItem(at: directory)
                } catch {
                    // Leave the disposable files intact if a reader still holds the store.
                }
            }
        }
    }
}

private nonisolated func executeSQLite(at path: String, sql: String) throws {
    var db: OpaquePointer?
    let openRc = sqlite3_open_v2(path, &db, SQLITE_OPEN_READWRITE, nil)
    defer { if let db { _ = sqlite3_close_v2(db) } }
    guard openRc == SQLITE_OK, let db else { throw GooseStoreError.unavailable }
    _ = sqlite3_busy_timeout(db, 5_000)
    var errMsg: UnsafeMutablePointer<CChar>?
    defer { if let errMsg { sqlite3_free(errMsg) } }
    guard sqlite3_exec(db, sql, nil, nil, &errMsg) == SQLITE_OK else {
        let reason = errMsg.map { String(cString: $0) } ?? "SQLite exec failed"
        throw NSError(domain: "GooseRawToGlassTests.SQLite", code: Int(sqlite3_errcode(db)),
                      userInfo: [NSLocalizedDescriptionKey: reason])
    }
}

private nonisolated func insertRRIntervalsSQLite(
    at path: String,
    rows: [(deviceId: String, ts: Int, rrMs: Int, seq: Int, srcChannel: Int?)]
) throws {
    var db: OpaquePointer?
    let openRc = sqlite3_open_v2(path, &db, SQLITE_OPEN_READWRITE, nil)
    defer { if let db { _ = sqlite3_close_v2(db) } }
    guard openRc == SQLITE_OK, let db else { throw GooseStoreError.unavailable }
    _ = sqlite3_busy_timeout(db, 5_000)
    guard sqlite3_exec(db, "BEGIN IMMEDIATE;", nil, nil, nil) == SQLITE_OK else { throw GooseStoreError.rejected }
    var committed = false
    defer { if !committed { _ = sqlite3_exec(db, "ROLLBACK;", nil, nil, nil) } }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(
        db,
        "INSERT INTO rrInterval (deviceId, ts, rrMs, seq, srcChannel) VALUES (?, ?, ?, ?, ?);",
        -1,
        &stmt,
        nil
    ) == SQLITE_OK, let stmt else { throw GooseStoreError.rejected }
    defer { sqlite3_finalize(stmt) }
    for row in rows {
        try row.deviceId.withCString { cDevice in
            guard sqlite3_bind_text(stmt, 1, cDevice, -1, nil) == SQLITE_OK,
                  sqlite3_bind_int64(stmt, 2, sqlite3_int64(row.ts)) == SQLITE_OK,
                  sqlite3_bind_int64(stmt, 3, sqlite3_int64(row.rrMs)) == SQLITE_OK,
                  sqlite3_bind_int64(stmt, 4, sqlite3_int64(row.seq)) == SQLITE_OK else {
                throw GooseStoreError.rejected
            }
            let chRc = row.srcChannel.map { sqlite3_bind_int64(stmt, 5, sqlite3_int64($0)) } ?? sqlite3_bind_null(stmt, 5)
            guard chRc == SQLITE_OK, sqlite3_step(stmt) == SQLITE_DONE else {
                throw GooseStoreError.rejected
            }
            _ = sqlite3_reset(stmt)
            _ = sqlite3_clear_bindings(stmt)
        }
    }
    guard sqlite3_exec(db, "COMMIT;", nil, nil, nil) == SQLITE_OK else { throw GooseStoreError.rejected }
    committed = true
}

private nonisolated func heartRateTimes(_ pool: WhoopStore) async throws -> [Int] {
    try await pool.hrSamples(deviceId: GooseStrapLink.canonicalDeviceId, from: 0, to: 9_999_999_999, limit: 1_000).map(\.ts)
}
