import Foundation
import GRDB
import StrandAnalytics
@testable import StrandCore
import WhoopProtocol
import WhoopStore
import XCTest

/// The history worked out again by a new recipe: owed by every store that has older scores, done in pieces by the pass
/// itself, and never asked of a new install.
@MainActor
final class HistoryRebuildTests: XCTestCase {
    private let owner = "whoop-SYNTH02"
    private let mine = CoreAnalysis.Profile(age: 41, sex: "male", weightKg: 82, heightCm: 181, hrMaxOverride: 0)

    override func setUp() {
        super.setUp()
        MainActor.assumeIsolated { CoreAnalysis.Background.resetForTesting(background: false) }
    }

    override func tearDown() {
        MainActor.assumeIsolated {
            CoreAnalysis.Background.resetForTesting(background: true)
            CoreAnalysis.rebuildBudgetSeconds = 45
        }
        super.tearDown()
    }

    /// A night the strap staged itself at 55 bpm, and an hour at 150 that afternoon.
    private func wornDay(_ store: WhoopStore, ago: Int) async throws -> String {
        let day = Calendar.current.date(byAdding: .day, value: -ago, to: Calendar.current.startOfDay(for: Date()))!
        let start = Int(day.timeIntervalSince1970), wake = start + 475 * 60, noon = start + 14 * 3_600
        let stages = AnalyticsEngine.encodeStages([.init(start: start, end: start + 5_400, stage: "deep"),
                                                   .init(start: start + 5_400, end: wake, stage: "light")])
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: start, endTs: wake, efficiency: 1, restingHr: 55, avgHrv: 35, stagesJSON: stages,
                               deviceId: owner)], deviceId: owner)
        let night = stride(from: start, to: wake, by: 30).map { HRSample(ts: $0, bpm: 55) }
        let hour = stride(from: noon, to: noon + 3_600, by: 5).map { HRSample(ts: $0, bpm: 150) }
        try await store.insert(Streams(hr: night + hour), deviceId: owner, clock: .strapClockRaw)
        return HostTimeZone.dayKey(forEpoch: noon)
    }

    private func strain(_ store: WhoopStore, _ day: String) async throws -> Double? {
        try await store.dailyMetrics(deviceId: owner + "-noop", from: day, to: day).first?.strain
    }

    private func withIsolatedMutation(
        store: inout WhoopStore,
        at path: String,
        _ mutate: @Sendable (Database) throws -> Void
    ) async throws {
        try store.close()
        do {
            let fixture: any DatabaseWriter = try DatabaseQueue(path: path)
            defer { try? fixture.close() }
            try await fixture.write(mutate)
        }
        store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
    }

    /// Scores of an older build, on a store that never wrote down which one. Each pass here stops after one piece and the
    /// app starts anew after it. The rebuild goes on from there, and says how far it is.
    func testOldScoresAreWorkedOutAgainInPiecesThatSurviveAStop() async throws {
        let store = try await WhoopStore.inMemory()
        let old = try await wornDay(store, ago: 35), recent = try await wornDay(store, ago: 1)
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: old, totalSleepMin: 475, efficiency: 1, deepMin: 90, remMin: nil, lightMin: 385, disturbances: 0,
                        restingHr: 55, avgHrv: 35, recovery: nil, strain: 99, exerciseCount: 0)], deviceId: owner + "-noop")
        // A figure from the table, stored for a workout without heart rate. It goes with the rebuild.
        let evening = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: recent)) + 20 * 3_600
        _ = try await store.upsertWorkouts([workout(evening, "Yoga", 300, bpm: nil)], deviceId: owner)
        try await store.setWorkoutEnergySource(.computed, for: WorkoutKey(deviceId: owner, startTs: evening, sport: "Yoga"))
        let before = try await CoreAnalysis.historyRebuild(in: store)
        XCTAssertEqual(before.state, CoreAnalysis.HistoryRebuild.State.owed)
        XCTAssertEqual(before.daysTotal, 36)

        CoreAnalysis.rebuildBudgetSeconds = 0
        var days: [Int] = [], passes = 0, owed = true
        while owed, passes < 30 {
            CoreAnalysis.clearInMemoryHostCache()
            owed = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 3).rebuildOwed
            passes += 1
            let now = try await CoreAnalysis.historyRebuild(in: store)
            XCTAssertEqual(now.state != CoreAnalysis.HistoryRebuild.State.none, owed)
            if owed { days.append(now.daysDone) }
            if passes == 1 {
                let today = try await strain(store, recent), waiting = try await strain(store, old)
                XCTAssertGreaterThan(today ?? 0, 0, "the days a page opens on come first")
                XCTAssertEqual(waiting, 99, "and the older ones wait")
            }
        }
        XCTAssertGreaterThan(passes, 3, "one piece a pass")
        XCTAssertEqual(days, days.sorted(), "nothing done is done over")
        XCTAssertEqual(days.last, 36)
        let again = try await strain(store, old)
        XCTAssertGreaterThan(again ?? 0, 0)
        XCTAssertNotEqual(again, 99)
        let recipe = try await store.cursor(AnalysisRecipe.cursor)
        XCTAssertEqual(recipe, AnalysisRecipe.currentVersion)
        let yoga = try await store.workouts(deviceId: owner, from: evening, to: evening, limit: 1)
        XCTAssertEqual(yoga.map(\.energyKcal), [nil])
    }

    private func workout(_ start: Int, _ sport: String, _ kcal: Double?, bpm: Int?, source: String = "manual",
                         strain: Double? = 30) -> WorkoutRow {
        WorkoutRow(startTs: start, endTs: start + 3_600, sport: sport, source: source, durationS: 3_600, energyKcal: kcal,
                   avgHr: bpm, maxHr: bpm, strain: strain, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
    }

    /// The energy that older builds stored: what Goose worked out is worked out again from the workout's own heart rate, or
    /// goes. What the user typed, what an import brought and what nobody can tell stays. It comes through a stop, and a
    /// second run changes nothing.
    func testTheEnergyOfOlderWorkoutsIsWorkedOutAgainOnce() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [])
        let day = try await wornDay(store, ago: 3)
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 14 * 3_600, evening = start + 6 * 3_600
        try CoreAnalysis.saveBodyDetailsChecked(mine.body, to: store)
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: day, totalSleepMin: 475, efficiency: 1, deepMin: 90, remMin: nil, lightMin: 385, disturbances: 0,
                        restingHr: 55, avgHrv: 35, recovery: nil, strain: 50, exerciseCount: 0)], deviceId: owner + "-noop")
        _ = try await store.upsertWhoopDailyEnergy([
            WhoopDailyEnergyRow(day: day, rawTotalKcal: 2_500, modelVersion: WhoopDailyEnergyEstimate.modelVersion,
                                observedSeconds: 3_600, inferredSeconds: 0, modeledSeconds: 0, uncertaintyFraction: 0.1,
                                weightKg: 82, weightSource: .profile, peakMET: 11)], deviceId: owner)
        let beats = try await store.hrSamples(deviceId: owner, from: start, to: start + 3_600, limit: Int.max)
        let body = try await CoreRead.workoutBody(at: Date(timeIntervalSince1970: TimeInterval(start)), reader: reader)
        let person = try XCTUnwrap(body.profile)
        // What the released builds stored at Finish, with nothing written beside it.
        let keytel = Calories.estimateBoutCalories(beats, profile: person, hrmax: body.maxHR, restingHR: body.restingHR).0
        let old: [(row: WorkoutRow, mark: WorkoutEnergySource?)] = [
            (workout(start, "Cycling", 640, bpm: 150), .computed), (workout(start, "Running", keytel, bpm: 150), nil),
            (workout(start, "Rowing", 321, bpm: 150), .entered), (workout(start, "Hiking", 90, bpm: 150), nil),
            (workout(evening, "Yoga", 300, bpm: nil), .computed), (workout(evening, "Walking", 210, bpm: nil), nil)]
        _ = try await store.upsertWorkouts(old.map { $0.row }, deviceId: owner)
        for (row, mark) in old {
            guard let mark else { continue }
            try await store.setWorkoutEnergySource(mark, for: WorkoutKey(deviceId: owner, startTs: row.startTs, sport: row.sport))
        }
        _ = try await store.upsertWorkouts([workout(start, "Boxing", 555, bpm: 150, source: "whoop")], deviceId: "my-whoop")

        func stored() async throws -> [String: String] {
            var all: [String: String] = [:]
            for id in [owner, "my-whoop"] {
                let marks = try await store.workoutEnergySources(deviceId: id, from: 0, to: evening)
                for row in try await store.workouts(deviceId: id, from: 0, to: evening, limit: 20) {
                    let mark = marks[WorkoutKey(deviceId: id, startTs: row.startTs, sport: row.sport)]
                    all[row.sport] = "\(row.energyKcal.map { String(format: "%.1f", $0) } ?? "none") \(mark?.rawValue ?? "-")"
                }
            }
            return all
        }
        func byHeart(_ sport: String) throws -> String {
            let bout = try XCTUnwrap(WorkoutEnergyEstimate.bout(beats, sport: sport, profile: person, hrMax: body.maxHR,
                                                                restingHR: body.restingHR, peakMET: 11))
            XCTAssertEqual(bout.provenance, .heartRate)
            return String(format: "%.1f heartRate", bout.kcal)
        }
        /// What a page says of each workout as a list hands it over, with a heart rate laid over the row.
        func shown() async throws -> [String: String] {
            var all: [String: String] = [:]
            for id in [owner, "my-whoop"] {
                for row in try await store.workouts(deviceId: id, from: 0, to: evening, limit: 20) {
                    let energy = try await CoreRead.workoutEnergy(of: row, reader: reader)
                    all[row.sport] = "\(energy.map { String(format: "%.1f", $0.kcal) } ?? "none") \(energy?.provenance.rawValue ?? "-")"
                }
            }
            return all
        }
        let shownBefore = try await shown()
        let stopped = try await EnergyCorrections.workOutStoredEnergyAgain(reader: reader, target: 37, until: 0)
        XCTAssertFalse(stopped, "a stop after the evening's workouts")
        let half = try await stored()
        XCTAssertEqual([half["Yoga"], half["Cycling"]], ["none -", "640.0 computed"])
        let through = try await EnergyCorrections.workOutStoredEnergyAgain(reader: reader, target: 37, until: 0)
        XCTAssertTrue(through)
        let after = try await stored()
        var expected = ["Rowing": "321.0 entered", "Hiking": "90.0 -", "Yoga": "none -", "Walking": "210.0 -", "Boxing": "555.0 -"]
        for sport in ["Cycling", "Running"] { expected[sport] = try byHeart(sport) }
        XCTAssertEqual(after, expected)
        // A page never shows an old figure as measured: before the rebuild it says what it says after it.
        let shownAfter = try await shown()
        XCTAssertEqual(shownBefore, shownAfter)
        XCTAssertEqual(shownBefore["Cycling"], try byHeart("Cycling"))
        XCTAssertEqual(shownBefore["Yoga"]?.hasSuffix(" metTable"), true)
        XCTAssertEqual([shownBefore["Rowing"], shownBefore["Hiking"], shownBefore["Boxing"]],
                       ["321.0 recorded", "90.0 recorded", "555.0 recorded"])
        let again = try await EnergyCorrections.workOutStoredEnergyAgain(reader: reader, target: 38, until: .infinity)
        XCTAssertTrue(again)
        let twice = try await stored()
        XCTAssertEqual(twice, after)
    }

    /// The rescore after a sync gives a typed workout its Effort and leaves the energy the user typed.
    func testAPassLeavesATypedEnergyAlone() async throws {
        let store = try await WhoopStore.inMemory()
        let day = try await wornDay(store, ago: 1)
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 14 * 3_600
        _ = try await store.upsertWorkouts([workout(start, "Rowing", 100, bpm: nil, strain: nil)], deviceId: owner)
        try await store.setWorkoutEnergySource(.entered, for: WorkoutKey(deviceId: owner, startTs: start, sport: "Rowing"))
        _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 3)
        let rows = try await store.workouts(deviceId: owner, from: start, to: start, limit: 1)
        XCTAssertEqual(rows.first?.energyKcal, 100)
        XCTAssertGreaterThan(rows.first?.strain ?? 0, 0)
    }

    /// What the wearer gave stays, also where the strap could say more: five kcal without a mark, a strain, an average. What is
    /// missing beside it is filled.
    func testAPassWritesOverNothingTheWearerGave() async throws {
        let store = try await WhoopStore.inMemory()
        let day = try await wornDay(store, ago: 1)
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 14 * 3_600
        func typed(_ sport: String, kcal: Double?, bpm: Int?, strain: Double?) -> WorkoutRow {
            WorkoutRow(startTs: start, endTs: start + 3_600, sport: sport, source: "manual", durationS: 3_600, energyKcal: kcal,
                       avgHr: bpm, maxHr: nil, strain: strain, distanceM: nil, zonesJSON: nil, notes: nil, steps: nil)
        }
        _ = try await store.upsertWorkouts([typed("Rowing", kcal: 5, bpm: nil, strain: nil), typed("Boxing", kcal: nil, bpm: 120, strain: 40)],
                                           deviceId: owner)
        _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 3)
        let rows = try await store.workouts(deviceId: owner, from: start, to: start, limit: 5)
        let rowing = try XCTUnwrap(rows.first { $0.sport == "Rowing" }), boxing = try XCTUnwrap(rows.first { $0.sport == "Boxing" })
        XCTAssertEqual(rowing.energyKcal, 5)
        XCTAssertGreaterThan(rowing.strain ?? 0, 0)
        XCTAssertEqual(boxing.strain, 40)
        XCTAssertEqual(boxing.avgHr, 120)
        XCTAssertNil(boxing.maxHr)
    }

    /// A pass in which a part failed certifies nothing, and takes back what an earlier one said about the same inputs. So the
    /// next one does not stop at "nothing changed" and leave that part undone for good.
    func testAPassWithAFailedPartIsNotDone() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rebuild-fail-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dbPath = dir.appendingPathComponent("store.sqlite").path
        var store = try await WhoopStore(path: dbPath)
        defer {
            try? store.close()
            try? FileManager.default.removeItem(at: dir)
        }
        let day = try await wornDay(store, ago: 1)
        let evening = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 20 * 3_600
        _ = try await store.upsertWorkouts([workout(evening, "Yoga", nil, bpm: nil, strain: nil)], deviceId: owner)
        func run() async -> String? {
            _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 3)
            return store.coreHostStateString(forKey: DailyAnalysis.analyzeWatermarkKey)
        }
        var whole: String?
        for _ in 0..<30 where whole == nil { whole = await run() }
        XCTAssertNotNil(whole)
        try await withIsolatedMutation(store: &store, at: dbPath) {
            try $0.execute(sql: "ALTER TABLE workoutEnergySource RENAME TO outOfReach")
        }
        let failed = await run()
        XCTAssertNil(failed)
        try await withIsolatedMutation(store: &store, at: dbPath) {
            try $0.execute(sql: "ALTER TABLE outOfReach RENAME TO workoutEnergySource")
        }
        let again = await run()
        XCTAssertNotNil(again)
    }

    /// A read that fails takes no fill away.
    func testAFillStaysWhenItsHeartRateCannotBeRead() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rebuild-fill-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dbPath = dir.appendingPathComponent("store.sqlite").path
        var store = try await WhoopStore(path: dbPath)
        defer {
            try? store.close()
            try? FileManager.default.removeItem(at: dir)
        }
        var reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [])
        let day = try await wornDay(store, ago: 1)
        let start = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 14 * 3_600
        _ = try await store.upsertWorkouts([workout(start, "Rowing", 100, bpm: nil, strain: nil)], deviceId: owner)
        func fills() async throws -> [Int] {
            try await store.workoutHeartRateFills(deviceId: WorkoutHeartRateFills.recordedWorkoutFillNamespace, from: start, to: start)
                .values.map(\.avgHr)
        }
        _ = try await WorkoutHeartRateFills.fillRecorded(reader: reader, from: start, to: start, maxHR: 180, sex: "male")
        let filled = try await fills()
        XCTAssertEqual(filled, [150])
        try await withIsolatedMutation(store: &store, at: dbPath) {
            try $0.execute(sql: "ALTER TABLE hrSample RENAME TO outOfReach")
        }
        reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [])
        do {
            _ = try await WorkoutHeartRateFills.fillRecorded(reader: reader, from: start, to: start, maxHR: 180, sex: "male")
            XCTFail("a failed read is not a workout without heart rate")
        } catch {}
        let kept = try await fills()
        XCTAssertEqual(kept, [150])
    }

    /// A day with heart rate from the strap and an imported score shows the imported one and says that Goose's own is still
    /// to come. The pass puts Goose's own in its place, and then the day no longer says it. A day with too little heart
    /// rate for a pass never says it, because no pass would take it away.
    func testADaySaysItIsBeingWorkedOutUntilAPassHasBeenOverIt() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [])
        let both = try await wornDay(store, ago: 1), strapOnly = try await wornDay(store, ago: 2)
        let thin = HealthspanWindow.dayKey(both, plus: -6)
        let noon = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: thin)) + 12 * 3_600
        try await store.insert(Streams(hr: (0..<60).map { HRSample(ts: noon + $0 * 5, bpm: 90) }), deviceId: owner, clock: .strapClockRaw)
        _ = try await store.upsertDailyMetrics([thin, both].map {
            DailyMetric(day: $0, totalSleepMin: 420, efficiency: 0.9, deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                        restingHr: 52, avgHrv: 60, recovery: 61, strain: 63, exerciseCount: nil)
        }, deviceId: "my-whoop")
        func answers() async throws -> [String] {
            var lines: [String] = []
            for scores in try await CoreRead.scores(from: thin, to: both, reader: reader) {
                let day = await CoreRead.day(scores.day, reader: reader)
                if day != nil { XCTAssertEqual(day?.scoresBeingWorkedOut ?? false, scores.isBeingWorkedOut) }
                lines.append("\(scores.day) \(scores.effort?.source.rawValue ?? "none") \(scores.isBeingWorkedOut)")
            }
            return lines
        }
        let before = try await answers()
        XCTAssertEqual(before, ["\(thin) imported false", "\(strapOnly) none true", "\(both) imported true"])
        _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 3)
        let after = try await answers()
        XCTAssertEqual(after, ["\(thin) imported false", "\(strapOnly) strap false", "\(both) strap false"])
    }

    /// The rule for how much of a night has to be measured judges only a night that Goose scores from readings. An imported
    /// night has no count, and no count is not zero: it keeps its figures through the whole rebuild and says where they are from.
    func testAnImportedNightIsNeverJudgedByTheCount() async throws {
        let store = try await WhoopStore.inMemory()
        let reader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [])
        let today = Calendar.current.startOfDay(for: Date())
        func key(_ ago: Int) -> String {
            HostTimeZone.dayKey(for: Calendar.current.date(byAdding: .day, value: -ago, to: today)!)
        }
        let imported = (3...40).map(key)
        _ = try await store.upsertDailyMetrics(imported.map {
            DailyMetric(day: $0, totalSleepMin: 440, efficiency: 0.9, deepMin: 80, remMin: 90, lightMin: 270, disturbances: 2,
                        restingHr: 52, avgHrv: 60, recovery: 61, strain: 63, exerciseCount: nil)
        }, deviceId: "my-whoop")
        // Two nights by the strap: beats in three windows of the one, and in all of the other.
        for (ago, beatMinutes) in [(2, 15), (1, 475)] {
            let start = Int(Calendar.current.date(byAdding: .day, value: -ago, to: today)!.timeIntervalSince1970), wake = start + 475 * 60
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(startTs: start, endTs: wake, efficiency: 1, restingHr: nil, avgHrv: nil,
                                   stagesJSON: AnalyticsEngine.encodeStages([.init(start: start, end: wake, stage: "light")]),
                                   deviceId: owner)], deviceId: owner)
            try await store.insert(Streams(hr: stride(from: start, to: wake, by: 30).map { HRSample(ts: $0, bpm: 55) },
                                           rr: (0..<beatMinutes * 60).map { RRInterval(ts: start + $0, rrMs: $0 % 2 == 0 ? 980 : 1_020) }),
                                   deviceId: owner, clock: .strapClockRaw)
        }
        var owed = true, passes = 0
        while owed, passes < 30 {
            owed = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 3).rebuildOwed
            passes += 1
        }
        for day in imported {
            let read = await CoreRead.day(day, reader: reader)
            XCTAssertEqual(read?.hrv, 60, day)
            XCTAssertEqual(read?.restingHr, 52, day)
            XCTAssertEqual(read?.charge, 61, day)
            XCTAssertEqual(read?.hrvReading, CoreRead.NightReading(source: .imported, minutes: nil, minutesNeeded: 25, missing: nil), day)
        }
        let thin = await CoreRead.day(key(2), reader: reader), whole = await CoreRead.day(key(1), reader: reader)
        let list = await CoreRead.series(.hrv, from: key(40), to: key(0), reader: reader)
        XCTAssertEqual(list.filter { $0.source == .imported }.count, imported.count)
        XCTAssertEqual(list.filter { $0.source == .strap }.map(\.day), [key(1)])
        XCTAssertNil(thin?.hrv)
        XCTAssertNil(thin?.charge)
        XCTAssertEqual(thin?.hrvReading, CoreRead.NightReading(source: nil, minutes: 15, minutesNeeded: 25, missing: .tooFewCleanBeats))
        XCTAssertEqual(thin?.restingHr, 55, "it keeps what does not need the beats")
        XCTAssertEqual(thin?.restingHrReading?.source, .strap)
        let why = try await CoreRead.chargeProvenanceChecked(key(2), reader: reader).reason
        XCTAssertEqual(why, "hrv_too_few_beats")
        XCTAssertEqual(whole?.hrv ?? 0, 40, accuracy: 1)
        XCTAssertEqual(whole?.hrvReading?.source, .strap)
        XCTAssertGreaterThan(whole?.hrvReading?.minutes ?? 0, 450)
    }

    /// A nap whose readings are gone is not found again and stays. The day is that of its night, whose readings are here, so it is
    /// scored as any other.
    func testANapWithoutReadingsStaysAndHoldsBackNoScore() async throws {
        let store = try await WhoopStore.inMemory(), computed = owner + "-noop"
        let day = try await wornDay(store, ago: 1)
        func scored() async throws -> DailyMetric? {
            var owed = true, passes = 0
            while owed, passes < 30 {
                owed = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 3).rebuildOwed
                passes += 1
            }
            return try await store.dailyMetrics(deviceId: computed, from: day, to: day).first
        }
        let before = try await scored()
        XCTAssertNotNil(before?.totalSleepMin)
        let nap = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: day)) + 18 * 3_600
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: nap, endTs: nap + 3_600, efficiency: 1, restingHr: nil, avgHrv: nil,
                               stagesJSON: AnalyticsEngine.encodeStages([.init(start: nap, end: nap + 3_600, stage: "light")]),
                               deviceId: computed)], deviceId: computed)
        let after = try await scored()
        XCTAssertEqual(after, before)
        let left = try await store.sleepSessions(deviceId: computed, from: nap, to: nap, limit: 5)
        XCTAssertEqual(left.map(\.startTs), [nap])
        let noted = try await store.dayScanFingerprints(deviceId: computed, from: day, to: day)
        XCTAssertEqual(noted[day]?.semanticSignature?.hasSuffix(DailyAnalysis.StoredDays.mark), false)
    }

    /// What Goose scored goes only when it is scored again from its own readings, or when the user deletes it. Here the readings of
    /// three nights are gone, between days that still have theirs, and the whole history is worked out again.
    func testAScoredNightOutlivesItsReadings() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rebuild-outlives-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dbPath = dir.appendingPathComponent("store.sqlite").path
        var store = try await WhoopStore(path: dbPath)
        defer {
            try? store.close()
            try? FileManager.default.removeItem(at: dir)
        }
        for ago in [8, 6, 4, 1] { _ = try await wornDay(store, ago: ago) }
        let computed = owner + "-noop", today = Calendar.current.startOfDay(for: Date())
        /// A night of an older recipe, without a reading left. `deleted` is one that the user took away since.
        func scored(ago: Int, deleted: Bool = false) async throws -> DailyMetric {
            let start = Int(Calendar.current.date(byAdding: .day, value: -ago, to: today)!.timeIntervalSince1970), wake = start + 475 * 60
            let row = DailyMetric(day: HostTimeZone.dayKey(forEpoch: wake), totalSleepMin: 440, efficiency: 0.93, deepMin: 80, remMin: 90,
                                  lightMin: 270, disturbances: 2, restingHr: 51, avgHrv: 48, recovery: 62, strain: 40, exerciseCount: 1)
            try await store.persistComputedScores(
                dailyMetrics: [row], metricPoints: [MetricPoint(day: row.day, key: "sleep_performance", value: 77)],
                provenance: [ScoreInputProvenanceRow(day: row.day, key: "recovery", sourceId: owner)], deviceId: computed,
                from: row.day, to: row.day)
            if deleted {
                try await withIsolatedMutation(store: &store, at: dbPath) { [owner] db in
                    try db.execute(sql: "INSERT INTO dismissedSleep (deviceId, startTs, endTs, managementVisible) VALUES (?, ?, ?, 1)",
                                   arguments: [owner, start, wake])
                }
            } else {
                _ = try await store.upsertSleepSessions([
                    CachedSleepSession(startTs: start, endTs: wake, efficiency: 0.93, restingHr: 51, avgHrv: 48,
                                       stagesJSON: AnalyticsEngine.encodeStages([.init(start: start, end: wake, stage: "light")]),
                                       deviceId: computed)], deviceId: computed)
            }
            return row
        }
        let gone = try await scored(ago: 7), morningGone = try await scored(ago: 5), deleted = try await scored(ago: 3, deleted: true)
        // Of the second one the hour awake is still there.
        let noon = try XCTUnwrap(HostTimeZone.startOfDayEpoch(forDayKey: morningGone.day)) + 14 * 3_600
        try await store.insert(Streams(hr: stride(from: noon, to: noon + 3_600, by: 5).map { HRSample(ts: $0, bpm: 150) }),
                               deviceId: owner, clock: .strapClockRaw)
        func row(_ day: String) async throws -> DailyMetric? {
            try await store.dailyMetrics(deviceId: computed, from: day, to: day).first
        }
        var owed = true, passes = 0
        while owed, passes < 30 {
            owed = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 10).rebuildOwed
            passes += 1
        }
        XCTAssertFalse(owed)
        let stays = try await row(gone.day), half = try await row(morningGone.day), awake = try await row(deleted.day)
        XCTAssertEqual(stays, gone, "every figure as it was")
        XCTAssertEqual([half?.recovery, half?.avgHrv, half?.totalSleepMin], [62, 48, 440])
        XCTAssertEqual(half?.restingHr, 51)
        XCTAssertGreaterThanOrEqual(half?.strain ?? 0, 40)
        XCTAssertEqual([awake?.recovery, awake?.avgHrv, awake?.totalSleepMin], [nil, nil, nil], "the user deleted that night")
        XCTAssertEqual(awake?.strain, 40, "and not the day")
        let rest = try await store.metricSeries(deviceId: computed, key: "sleep_performance", from: gone.day, to: deleted.day)
        XCTAssertEqual(rest.filter { [gone.day, morningGone.day, deleted.day].contains($0.day) }.map(\.value), [77, 77])
        let from = try await store.scoreInputSource(deviceId: computed, day: gone.day, key: "recovery")
        XCTAssertEqual(from, owner)

        // A day that stays says so, and is not read again while nothing about it moves.
        let noted = try await store.dayScanFingerprints(deviceId: computed, from: gone.day, to: deleted.day)
        for day in [gone.day, morningGone.day, deleted.day] {
            XCTAssertEqual(noted[day]?.semanticSignature?.hasSuffix(DailyAnalysis.StoredDays.mark), true, day)
        }
        _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 10)
        let again = try await row(gone.day)
        XCTAssertEqual(again, gone)

        // Beats that cannot be read are not a night without beats.
        let last = HostTimeZone.dayKey(for: Calendar.current.date(byAdding: .day, value: -1, to: today)!)
        let before = try await row(last)
        XCTAssertNotNil(before?.avgHrv)
        try await withIsolatedMutation(store: &store, at: dbPath) {
            try $0.execute(sql: "ALTER TABLE rrInterval RENAME TO outOfReach")
        }
        _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 3)
        try await withIsolatedMutation(store: &store, at: dbPath) {
            try $0.execute(sql: "ALTER TABLE outOfReach RENAME TO rrInterval")
        }
        let after = try await row(last)
        XCTAssertEqual(after, before)
    }

    /// The delete takes the figures of the night off its day, and without a reading no pass can work them out again. So the Undo gives
    /// back what the day had, before a pass has run and after it, and the rule above holds for that day again.
    func testTheUndoOfADeletedNightGivesItsDayBackWithoutAReading() async throws {
        let store = try await WhoopStore.inMemory(), computed = owner + "-noop"
        for ago in [6, 4, 1] { _ = try await wornDay(store, ago: ago) }
        let midnight = Calendar.current.date(byAdding: .day, value: -3, to: Calendar.current.startOfDay(for: Date()))!
        let start = Int(midnight.timeIntervalSince1970), wake = start + 475 * 60, day = HostTimeZone.dayKey(forEpoch: wake)
        let night = DailyMetric(day: day, totalSleepMin: 440, efficiency: 0.93, deepMin: 80, remMin: 90, lightMin: 270, disturbances: 2,
                                restingHr: 51, avgHrv: 48, recovery: 62, strain: 40, exerciseCount: 1)
        try await store.persistComputedScores(
            dailyMetrics: [night], metricPoints: [MetricPoint(day: day, key: "sleep_performance", value: 77)],
            provenance: [ScoreInputProvenanceRow(day: day, key: "recovery", sourceId: owner)], deviceId: computed, from: day, to: day)
        _ = try await store.upsertSleepSessions([
            CachedSleepSession(startTs: start, endTs: wake, efficiency: 0.93, restingHr: 51, avgHrv: 48,
                               stagesJSON: AnalyticsEngine.encodeStages([.init(start: start, end: wake, stage: "light")]),
                               deviceId: computed)], deviceId: computed)
        var owed = true, passes = 0
        while owed, passes < 30 {
            owed = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 10).rebuildOwed
            passes += 1
        }
        XCTAssertFalse(owed)
        func row() async throws -> DailyMetric? { try await store.dailyMetrics(deviceId: computed, from: day, to: day).first }
        func rest() async throws -> [Double] {
            try await store.metricSeries(deviceId: computed, key: "sleep_performance", from: day, to: day).map(\.value)
        }
        func whose() async throws -> String? { try await store.scoreInputSource(deviceId: computed, day: day, key: "recovery") }
        func deleteIt() async throws -> UndoTap {
            try await CoreSleepActions.deleteNight(
                NightRef(ownerId: computed, startTs: start, endTs: wake, originKind: "computedFromStrap", logicalDay: day,
                         groupStartTs: start, groupEndTs: wake), store: store, now: Int(Date().timeIntervalSince1970))
        }
        func undo(_ tap: UndoTap) async throws {
            let answer = try await CoreUndo.undo(tap.id, store: store, nowMs: UndoTap.nowMs)
            XCTAssertEqual(answer, .done(tap))
        }
        let scored = try await row()
        XCTAssertEqual(scored, night)

        // Before a pass has run.
        try await undo(try await deleteIt())
        let atOnce = try await row()
        XCTAssertEqual(atOnce, night)

        // After one. It read the deletion, and took the night off the day.
        let tap = try await deleteIt()
        XCTAssertEqual([tap.kind, tap.day], ["night.deleted", day])
        let from = start, to = wake, id = owner
        let inputs = try await SleepAnalysisInputs.read(store: store, deviceIds: [id], from: from, to: to, settingsDismissals: [])
        _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 10)
        let without = try await row(), restWithout = try await rest(), whoseWithout = try await whose()
        XCTAssertEqual([without?.recovery, without?.avgHrv, without?.totalSleepMin], [nil, nil, nil])
        XCTAssertEqual(without?.strain, 40, "the time awake is not the night's")
        XCTAssertEqual(restWithout, [])
        XCTAssertNil(whoseWithout)
        try await undo(tap)
        for afterAPass in [false, true] {
            if afterAPass { _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 10) }
            let back = try await row(), restBack = try await rest(), whoseBack = try await whose()
            XCTAssertEqual(back, night)
            XCTAssertEqual(restBack, [77])
            XCTAssertEqual(whoseBack, owner)
            let stored = try await store.sleepSessions(deviceId: computed, from: start, to: start, limit: 2)
            XCTAssertEqual(stored.map(\.endTs), [wake])
        }

        // A pass that began while the night was deleted finds, as it writes, that the night is back.
        let back = try await store.withSleepUndoRead { ctx in try inputs.takenBack(ctx) }
        XCTAssertEqual(back, [from..<to])
        XCTAssertTrue(DailyAnalysis.days(ofNightEnding: wake).contains(day))
    }

    /// A new install has nothing to work out again, and its own first scores do not make it an old one.
    func testANewInstallOwesNothing() async throws {
        let store = try await WhoopStore.inMemory()
        _ = try await wornDay(store, ago: 2)
        for _ in 0..<2 {
            let outcome = await CoreAnalysis.runWithOutcome(store: store, deviceId: owner, profile: mine, days: 5)
            XCTAssertFalse(outcome.rebuildOwed)
            let state = try await CoreAnalysis.historyRebuild(in: store).state
            XCTAssertEqual(state, CoreAnalysis.HistoryRebuild.State.none)
        }
    }
}
