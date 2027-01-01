import Foundation
import GooseBiohack
import SQLite3
import StrandCore
import StrandImport
import Testing
import WhoopStore
import ZIPFoundation
@testable import GooseiOS

@Suite(.serialized)
struct GooseImportServiceTests {
    typealias Scratch = GooseBackupExportTests.Scratch
    static let cycles = "Cycle start time,Cycle end time,Cycle timezone,Recovery score %,Resting heart rate (bpm),Heart rate variability (ms)"
    static let sleep = "Beginn des Schlafs,Beginn des Aufwachens,Zeitzone des Zyklus,Schlafdauer (min),Nickerchen\n2024-03-01 23:00:00,2024-03-02 07:00:00,UTC+00:00,449,false\n"

    static func coordinator(_ s: Scratch, beforeCoreOpen: @escaping @Sendable () throws -> Void = {}) -> GooseStoreCoordinator {
        GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle {
            try beforeCoreOpen()
            return try await WhoopStore(path: s.corePath)
        }, openBiohack: { try s.journal() },
        offloadLedger: GooseOffloadLedger { s.root.appendingPathComponent("revision.json") })
    }

    static func zip(_ filename: String, in s: Scratch, entries: [(String, Data)]) throws -> URL {
        let url = s.root.appendingPathComponent(filename)
        let archive = try Archive(url: url, accessMode: .create)
        for (name, data) in entries {
            try archive.addEntry(with: name, type: .file, uncompressedSize: Int64(data.count), compressionMethod: .none) {
                offset, count in data.subdata(in: Int(offset)..<(Int(offset) + count))
            }
        }
        return url
    }

    static func cycleData(_ rows: Int, reversed: Bool = false) -> Data {
        let calendar = Calendar(identifier: .iso8601)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = .gmt
        formatter.dateFormat = "yyyy-MM-dd"
        let epoch = Date(timeIntervalSince1970: 1_700_000_000)
        let days = (0...rows).map { formatter.string(from: calendar.date(byAdding: .day, value: $0, to: epoch)!) }
        let indices = reversed ? Array((0..<rows).reversed()) : Array(0..<rows)
        let values = indices.map { i in "\(days[i]) 08:00:00,\(days[i + 1]) 08:00:00,UTC+00:00,75,\(52 + i % 7),\(39 + i % 5)" }
        return Data(([cycles] + values).joined(separator: "\n").utf8)
    }

    static func counts(_ coordinator: GooseStoreCoordinator) async throws -> (cycles: Int, sleeps: Int) {
        try await coordinator.withStrapStore { store, _ in
            let cycles = try await store.dailyMetrics(deviceId: "my-whoop", from: "0001-01-01", to: "9999-12-31").count
            let sleeps = try await store.sleepSessions(deviceId: "my-whoop", from: 0, to: 9_999_999_999, limit: 100_000).count
            return (cycles, sleeps)
        }
    }

    private static func executeSQLite(at path: String, sql: String) throws {
        var db: OpaquePointer?
        let openRc = sqlite3_open_v2(path, &db, SQLITE_OPEN_READWRITE, nil)
        defer { if let db { _ = sqlite3_close_v2(db) } }
        guard openRc == SQLITE_OK, let db else { throw GooseStoreError.unavailable }
        _ = sqlite3_busy_timeout(db, 5_000)
        var errMsg: UnsafeMutablePointer<CChar>?
        defer { if let errMsg { sqlite3_free(errMsg) } }
        guard sqlite3_exec(db, sql, nil, nil, &errMsg) == SQLITE_OK else {
            let reason = errMsg.map { String(cString: $0) } ?? "SQLite exec failed"
            throw NSError(domain: "GooseImportServiceTests.SQLite", code: Int(sqlite3_errcode(db)),
                          userInfo: [NSLocalizedDescriptionKey: reason])
        }
    }

    @Test func validCyclesAndBadCRCSleepLeaveBothTablesEmpty() async throws {
        let s = try Scratch()
        let src = try Self.zip("mixed.zip", in: s, entries: [
            ("physiological_cycles.csv", Self.cycleData(4)), ("schlaf.csv", Data(Self.sleep.utf8))
        ])
        var bytes = try Data(contentsOf: src)
        let range = try #require(bytes.range(of: Data("449,false".utf8)))
        bytes[range.lowerBound] = 0x35
        try bytes.write(to: src)
        let coordinator = Self.coordinator(s)
        await #expect(throws: (any Error).self) { try await coordinator.importFile(src) }
        let counts = try await Self.counts(coordinator)
        #expect(counts.cycles == 0)
        #expect(counts.sleeps == 0)
    }

    /// The dose journal of either phone as JSON. It joins the one that is there.
    @Test func aVaultIsImportedAndTheDosesOfThisPhoneStay() async throws {
        let s = try Scratch()
        let coordinator = Self.coordinator(s)
        func dose(_ id: String) throws -> DoseEvent { try DoseEvent(id, "caffeine", "Caffeine", 100, 1_760_000_000, 5) }
        let other = try SqliteBiohackStore(path: nil, zone: .utc, clock: { 1_760_000_100 })
        try await other.logDose(try dose("theirs"))
        let file = s.root.appendingPathComponent("goose-vault.json")
        let vault = try await other.exportVault(nowMs: 1_760_000_100_000)
        let bytes = Data(vault.json.utf8)
        try bytes.write(to: file)
        try await coordinator.withJournal(.liveJournal) { journal, _ in try await journal.logDose(try dose("mine")) }

        guard case .vault(let added) = try await coordinator.importFile(file) else { Issue.record("not read as a vault"); return }
        #expect(added.doseCount == 1)
        func snapshot() async throws -> (doses: [DoseEvent], revision: UInt64) {
            try await coordinator.withJournal { journal, _ in
                let doses = try await journal.listAllDoses()
                return (doses, try await journal.journalRevision())
            }
        }
        let imported = try await snapshot()
        #expect(imported.doses.map(\.id).sorted() == ["mine", "theirs"])

        try Data(#"{"format":"something else"}"#.utf8).write(to: file)
        await #expect(throws: GooseImportService.Failure.unsupported) { _ = try await coordinator.importFile(file) }
        let afterUnsupported = try await snapshot()
        #expect(afterUnsupported.doses == imported.doses && afterUnsupported.revision == imported.revision)

        let envelope = try JSONSerialization.jsonObject(with: bytes)
        var damaged = try #require(envelope as? [String: Any])
        damaged["sha256"] = String(repeating: "0", count: 64)
        try JSONSerialization.data(withJSONObject: damaged).write(to: file)
        await #expect(throws: GooseImportService.Failure.invalid) { _ = try await coordinator.importFile(file) }
        let afterInvalid = try await snapshot()
        #expect(afterInvalid.doses == imported.doses && afterInvalid.revision == imported.revision)
    }

    @Test func localizedAndLooseRowsPreserveUnrelatedDataAcrossRenamedAndShuffledImport() async throws {
        let s = try Scratch()
        let coordinator = Self.coordinator(s)
        try await coordinator.withStrapStore { core, _ in
            _ = try await core.upsertDailyMetrics([
                DailyMetric(day: "2020-01-01", totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil,
                            lightMin: nil, disturbances: nil, restingHr: nil, avgHrv: 91, recovery: nil,
                            strain: nil, exerciseCount: nil)
            ], deviceId: "my-whoop")
            _ = try await core.upsertDailyMetrics([
                DailyMetric(day: "2020-01-01", totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil,
                            lightMin: nil, disturbances: nil, restingHr: nil, avgHrv: nil, recovery: nil,
                            strain: nil, exerciseCount: nil, avgSdnn: 72)
            ], deviceId: "apple-health")
        }
        let loose = s.root.appendingPathComponent("schlaf.csv")
        try Data(Self.sleep.utf8).write(to: loose)
        _ = try await coordinator.importFile(loose)
        let first = try Self.zip("initial.zip", in: s, entries: [
            ("physiological_cycles.csv", Self.cycleData(4)), ("Schlaf.csv", Data(Self.sleep.utf8))
        ])
        _ = try await coordinator.importFile(first)
        let renamed = try Self.zip("renamed.zip", in: s, entries: [
            ("schlaf.csv", Data(Self.sleep.utf8)), ("physiological_cycles.csv", Self.cycleData(4, reversed: true))
        ])
        guard case .imported(let summary, let changes) = try await coordinator.importFile(renamed) else {
            Issue.record("Expected an import receipt")
            return
        }
        #expect(summary.recordCount == 5)
        #expect(changes == 0)
        let counts = try await Self.counts(coordinator)
        #expect(counts.cycles == 5)
        #expect(counts.sleeps == 1)
        let values = try await coordinator.withStrapStore { core, _ -> [Double?] in
            let apple = try await core.dailyMetrics(deviceId: "apple-health", from: "2020-01-01", to: "2020-01-01")
            let whoop = try await core.dailyMetrics(deviceId: "my-whoop", from: "2020-01-01", to: "2020-01-01")
            return [apple.first?.avgSdnn, whoop.first?.avgHrv]
        }
        #expect(values == [72, 91])
    }

    @Test func rejectsHeaderOnlyAndTruncatedFinalRow() async throws {
        let s = try Scratch()
        let coordinator = Self.coordinator(s)
        let url = s.root.appendingPathComponent("physiological_cycles.csv")
        for contents in [Data(Self.cycles.utf8), Self.cycleData(1) + Data("\n2025-02-03 08:00:00,INVALID".utf8)] {
            try contents.write(to: url)
            await #expect(throws: (any Error).self) { try await coordinator.importFile(url) }
        }
        #expect(try await Self.counts(coordinator).cycles == 0)
    }

    @Test func databaseFailureAfterDailyInsertRollsBackTheWholeImport() async throws {
        let s = try Scratch()
        let coordinator = Self.coordinator(s)
        try await coordinator.withStrapStore { _, _ in }
        try Self.executeSQLite(at: s.corePath, sql: """
            CREATE TRIGGER reject_imported_sleep BEFORE INSERT ON sleepSession
            BEGIN SELECT RAISE(ABORT, 'injected sleep write failure'); END;
            """)
        let source = try Self.zip("two-tables.zip", in: s, entries: [
            ("physiological_cycles.csv", Self.cycleData(4)), ("schlaf.csv", Data(Self.sleep.utf8))
        ])
        do {
            _ = try await coordinator.importFile(source)
            Issue.record("The injected SQLite write unexpectedly succeeded")
        } catch {
            #expect(String(describing: error).contains("injected sleep write failure"))
        }
        let counts = try await Self.counts(coordinator)
        #expect(counts.cycles == 0)
        #expect(counts.sleeps == 0)
    }

    static let healthXML = """
        <?xml version="1.0" encoding="UTF-8"?>
        <HealthData locale="en_US">
          <Record type="HKQuantityTypeIdentifierHeartRateVariabilitySDNN" sourceName="Watch" unit="ms" value="47"
              startDate="2025-04-02 08:00:00 +0000" endDate="2025-04-02 08:00:01 +0000"/>
        </HealthData>
        """

    @Test(arguments: [false, true])
    func mixedAppleAndWhoopArchiveLeavesBothSourcesEmpty(xmlFirst: Bool) async throws {
        let s = try Scratch()
        let coordinator = Self.coordinator(s)
        let members = [
            ("apple_health_export/export.xml", Data(Self.healthXML.utf8)),
            ("physiological_cycles.csv", Data((Self.cycles + "\n2025-04-01,invalid").utf8))
        ]
        let source = try Self.zip("mixed.zip", in: s, entries: xmlFirst ? members : Array(members.reversed()))
        await #expect(throws: GooseImportService.Failure.conflicting) { try await coordinator.importFile(source) }
        try await Self.expectNoImportedMetrics(coordinator)
    }

    enum RenamedCSVHeader: CaseIterable {
        case long, multiline, escapedMultiline, leadingLF, leadingSpacesCRLF

        var ignoredColumn: String {
            switch self {
            case .long: String(repeating: "a", count: 16_500)
            case .multiline: "\"Notes\ncontinuation\""
            case .escapedMultiline: "\"Notes \"\"quoted\"\"\r\ncontinuation\""
            case .leadingLF: "\nNormal"
            case .leadingSpacesCRLF: "  \r\nNormal"
            }
        }
    }

    @Test(arguments: RenamedCSVHeader.allCases)
    func renamedWhoopHeadersImportAloneAndRejectMixedZIPs(_ header: RenamedCSVHeader) async throws {
        let lines = String(decoding: Self.cycleData(1), as: UTF8.self).split(separator: "\n")
        let csv = Data("\(header.ignoredColumn),\(lines[0])\nignored,\(lines[1])".utf8)
        for zipped in [false, true] {
            let s = try Scratch()
            let coordinator = Self.coordinator(s)
            let source: URL
            if zipped {
                source = try Self.zip("standalone.zip", in: s, entries: [("renamed.csv", csv)])
            } else {
                source = s.root.appendingPathComponent("renamed.csv")
                try csv.write(to: source)
            }
            guard case .imported(let summary, _) = try await coordinator.importFile(source) else {
                Issue.record("The renamed WHOOP table did not import on its own")
                return
            }
            #expect(summary.sourceKind == .whoopExport)
            #expect(summary.countsByCategory["cycles"] == 1)
            #expect(try await Self.counts(coordinator).cycles == 1)
        }

        let members = [("apple_health_export/export.xml", Data(Self.healthXML.utf8)), ("renamed.csv", csv)]
        for (index, order) in [members, Array(members.reversed())].enumerated() {
            let s = try Scratch()
            let coordinator = Self.coordinator(s)
            let mixed = try Self.zip("mixed-\(index).zip", in: s, entries: order)
            let guarded = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle {
                Issue.record("Mixed archive opened the core writer")
                throw GooseImportService.Failure.invalid
            }, openBiohack: {
                Issue.record("Mixed archive opened the journal writer")
                throw GooseImportService.Failure.invalid
            })
            await #expect(throws: GooseImportService.Failure.conflicting) { try await guarded.importFile(mixed) }
            #expect(!FileManager.default.fileExists(atPath: s.corePath))
            #expect(!FileManager.default.fileExists(atPath: s.journalPath))
            try await Self.expectNoImportedMetrics(coordinator)
        }
    }

    @Test(arguments: [false, true])
    func undecidableOverLimitCSVHeaderRejectsAppleHealthZIPWithoutWriting(blankPrefix: Bool) async throws {
        let s = try Scratch()
        let coordinator = Self.coordinator(s)
        let csv = blankPrefix
            ? Data(String(repeating: "  \r\n", count: 16_384).utf8) + Self.cycleData(1)
            : Data((String(repeating: "a", count: 256 * 1024) + ",Notes\nother,value").utf8)
        let source = try Self.zip("long-sidecar.zip", in: s, entries: [
            ("apple_health_export/export.xml", Data(Self.healthXML.utf8)),
            ("undecidable.csv", csv)
        ])
        await #expect(throws: GooseImportService.Failure.oversized) { try await coordinator.importFile(source) }
        try await Self.expectNoImportedMetrics(coordinator)
    }

    private static func expectNoImportedMetrics(_ coordinator: GooseStoreCoordinator) async throws {
        try await coordinator.withStrapStore { store, _ in
            let hasData = try await store.hasStoredPhysiologyOrFood()
            #expect(!hasData)
            for source in ["my-whoop", "apple-health"] {
                let entries = try await store.journalEntries(deviceId: source, from: "0001-01-01", to: "9999-12-31")
                let keys = try await store.metricKeys(deviceId: source)
                #expect(entries.isEmpty)
                #expect(keys.isEmpty)
            }
        }
    }

    @MainActor
    @Test func archiveImportProtectsManualWorkoutsEditedSleepAndDismissedEntriesAcrossReplay() async throws {
        let s = try Scratch()
        let ledger = GooseOffloadLedger { s.root.appendingPathComponent("revision.json") }
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: s.corePath) },
            openBiohack: { try s.journal() }, offloadLedger: ledger,
            admission: GooseWriterAdmission(), revisions: GooseStoreRevisions()
        )
        let manualRun = WorkoutRow(
            startTs: 1_709_370_000, endTs: 1_709_373_600, sport: "Running", source: "manual",
            durationS: 3_500, energyKcal: 610, avgHr: 158, maxHr: 179,
            strain: 68.0, distanceM: 9_500, zonesJSON: #"{"z3":25}"#,
            notes: "Tempo effort on track", steps: 8_200
        )
        let dismissableCycling = WorkoutRow(
            startTs: 1_709_388_000, endTs: 1_709_391_600, sport: "Cycling", source: "whoop",
            durationS: 3_600, energyKcal: 510, avgHr: 142, maxHr: 165,
            strain: 50.0, distanceM: 24_000, zonesJSON: "{}",
            notes: nil, steps: nil
        )
        let priorImportedRowing = WorkoutRow(
            startTs: 1_709_308_800, endTs: 1_709_310_600, sport: "Rowing", source: "whoop",
            durationS: 1_800, energyKcal: 260, avgHr: 140, maxHr: 162,
            strain: 40.0, distanceM: 4_500, zonesJSON: "{}",
            notes: nil, steps: nil
        )

        let expectedEditedNight = try await coordinator.withStrapStore(.archiveImport) { store, _ -> CachedSleepSession in
            _ = try await store.upsertWorkouts([priorImportedRowing, manualRun, dismissableCycling], deviceId: "my-whoop")
            _ = try await store.upsertSleepSessions([
                CachedSleepSession(
                    startTs: 1_709_334_000, endTs: 1_709_362_800, efficiency: 0.90,
                    restingHr: 51, avgHrv: 64,
                    stagesJSON: #"{"awake":20,"deep":100,"light":230,"rem":100}"#
                ),
                CachedSleepSession(
                    startTs: 1_709_420_400, endTs: 1_709_449_200, efficiency: 0.88,
                    restingHr: 53, avgHrv: 58,
                    stagesJSON: #"{"awake":25,"deep":95,"light":240,"rem":90}"#
                )
            ], deviceId: "my-whoop")
            try await store.applySleepEdit(
                deviceId: "my-whoop",
                detectedStartTs: 1_709_334_000,
                newStartTs: 1_709_335_800,
                newEndTs: 1_709_361_000
            )
            _ = try await store.upsertDailyMetrics([
                DailyMetric(day: "2024-03-01", totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil,
                            lightMin: nil, disturbances: nil, restingHr: nil, avgHrv: nil, recovery: nil,
                            strain: nil, exerciseCount: nil, avgSdnn: 72)
            ], deviceId: "apple-health")
            let sleeps = try await store.sleepSessions(deviceId: "my-whoop", from: 1_709_334_000, to: 1_709_334_000, limit: 1)
            return try #require(sleeps.first)
        }

        _ = try await coordinator.deleteWorkout(WorkoutKey(deviceId: "my-whoop", startTs: 1_709_388_000, sport: "Cycling"))
        _ = try await coordinator.deleteNight(NightRef(
            ownerId: "my-whoop",
            startTs: 1_709_420_400,
            endTs: 1_709_449_200,
            originKind: "healthImport",
            logicalDay: StoreReader.sleepEndDayKey(1_709_449_200),
            groupStartTs: 1_709_420_400,
            groupEndTs: 1_709_449_200
        ))

        let workoutHeader = "Workout start time,Workout end time,Cycle timezone,Activity name,Activity Strain,Energy burned (cal),Average HR (bpm),Max HR (bpm)"
        let protectedWorkoutRows = [
            "2024-03-02 09:00:00,2024-03-02 10:15:00,UTC+00:00,Running,12.0,420,150,171",
            "2024-03-02 14:00:00,2024-03-02 15:00:00,UTC+00:00,Cycling,10.5,510,142,165"
        ]
        let sleepHeader = "Sleep onset,Wake onset,Cycle timezone,Asleep duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min),Sleep efficiency %,Nap"
        let protectedSleepRows = [
            "2024-03-01 23:00:00,2024-03-02 07:00:00,UTC+00:00,450,240,110,100,30,93,false",
            "2024-03-02 23:00:00,2024-03-03 07:00:00,UTC+00:00,460,250,110,100,20,95,false"
        ]

        // 1. When every incoming row collides with a manual workout, edited sleep, or dismissed entry,
        //    the caller receives `.imported(summary, changedRows: 0)` and analysis revisions do not advance.
        let protectedOnlyZip = try Self.zip("protected-only.zip", in: s, entries: [
            ("workouts.csv", Data(([workoutHeader] + protectedWorkoutRows).joined(separator: "\n").utf8)),
            ("sleeps.csv", Data(([sleepHeader] + protectedSleepRows).joined(separator: "\n").utf8))
        ])
        let key = try await ledger.key(deviceId: "my-whoop", clockEpoch: GooseOffloadLedger.externalInputsClockEpoch)
        let beforeProtected = try await ledger.entry(for: key)
        let seqBeforeProtected = try await coordinator.withStrapStore { store, _ in
            try await store.sensorWriteSeq()
        }
        guard case .imported(let protectedSummary, let protectedChanges) = try await coordinator.importFile(protectedOnlyZip) else {
            Issue.record("Expected an import receipt for protected-only archive")
            return
        }
        #expect(protectedSummary.recordCount == 4)
        #expect(protectedChanges == 0)
        let seqAfterProtected = try await coordinator.withStrapStore { store, _ in
            let workouts = try await store.workouts(deviceId: "my-whoop", from: 1_709_200_000, to: 1_709_600_000, limit: 20)
            let sleeps = try await store.sleepSessions(deviceId: "my-whoop", from: 1_709_200_000, to: 1_709_600_000, limit: 20)
            #expect(workouts == [priorImportedRowing, manualRun])
            #expect(sleeps == [expectedEditedNight])
            return try await store.sensorWriteSeq()
        }
        let afterProtected = try await ledger.entry(for: key)
        #expect(seqAfterProtected == seqBeforeProtected)
        #expect(afterProtected == beforeProtected)

        // 2. Mixed archive with protected entries + updated unedited imported workout + new workout/sleep/cycle:
        //    unaffected rows apply while protected manual, edited, and dismissed entries stay untouched.
        let mixedWorkoutRows = protectedWorkoutRows + [
            "2024-03-01 16:00:00,2024-03-01 16:40:00,UTC+00:00,Rowing,9.5,295,143,165",
            "2024-03-03 10:00:00,2024-03-03 10:45:00,UTC+00:00,Hiking,6.3,240,124,142"
        ]
        let mixedSleepRows = protectedSleepRows + [
            "2024-03-03 23:00:00,2024-03-04 07:00:00,UTC+00:00,455,235,115,105,25,94,false"
        ]
        let mixedCycleCSV = Data((Self.cycles + "\n2024-03-03 08:00:00,2024-03-04 08:00:00,UTC+00:00,82,50,67").utf8)
        let mixedZip = try Self.zip("mixed-data012.zip", in: s, entries: [
            ("workouts.csv", Data(([workoutHeader] + mixedWorkoutRows).joined(separator: "\n").utf8)),
            ("sleeps.csv", Data(([sleepHeader] + mixedSleepRows).joined(separator: "\n").utf8)),
            ("physiological_cycles.csv", mixedCycleCSV)
        ])
        guard case .imported(let mixedSummary, let mixedChanges) = try await coordinator.importFile(mixedZip) else {
            Issue.record("Expected an import receipt for mixed DATA-012 archive")
            return
        }
        #expect(mixedSummary.recordCount == 8)
        #expect(mixedChanges > 0)

        let verifyMergedRows: @Sendable (WhoopStore, UInt64) async throws -> Int = { store, _ in
            let workouts = try await store.workouts(deviceId: "my-whoop", from: 1_709_200_000, to: 1_709_600_000, limit: 20)
            try #require(workouts.map(\.sport) == ["Rowing", "Running", "Hiking"])
            #expect(workouts[0].endTs == 1_709_311_200)
            #expect(workouts[0].energyKcal == 295)
            #expect(workouts[0].durationS == 2_400)
            #expect(workouts[1] == manualRun)
            #expect(workouts[2].source == "whoop")
            #expect(workouts[2].endTs == 1_709_462_700)
            #expect(workouts[2].energyKcal == 240)

            let sleeps = try await store.sleepSessions(deviceId: "my-whoop", from: 1_709_200_000, to: 1_709_600_000, limit: 20)
            try #require(sleeps.map(\.startTs) == [1_709_334_000, 1_709_506_800])
            #expect(sleeps[0] == expectedEditedNight)
            #expect(sleeps[1].endTs == 1_709_535_600)
            #expect(!sleeps[1].userEdited)

            let whoopCycles = try await store.dailyMetrics(deviceId: "my-whoop", from: "2024-03-01", to: "2024-03-05")
            #expect(whoopCycles.count == 1)
            #expect(whoopCycles.first?.recovery == 82)

            let apple = try await store.dailyMetrics(deviceId: "apple-health", from: "2024-03-01", to: "2024-03-01")
            #expect(apple.first?.avgSdnn == 72)

            return try await store.sensorWriteSeq()
        }
        let seqAfterMixed = try await coordinator.withStrapStore(.liveRead, verifyMergedRows)
        let afterMixed = try await ledger.entry(for: key)
        #expect(seqAfterMixed > seqAfterProtected)
        #expect(afterMixed.lastDurableDataRevision > afterProtected.lastDurableDataRevision)
        #expect(afterMixed.needsScore && afterMixed.pendingDataRevision == nil)

        // 3. Exact replay reports 0 changed rows and leaves revisions and protected records untouched.
        guard case .imported(let replaySummary, let replayChanges) = try await coordinator.importFile(mixedZip) else {
            Issue.record("Expected an import receipt on DATA-012 replay")
            return
        }
        #expect(replaySummary.recordCount == 8)
        #expect(replayChanges == 0)
        let seqAfterReplay = try await coordinator.withStrapStore(.liveRead, verifyMergedRows)
        let afterReplay = try await ledger.entry(for: key)
        #expect(seqAfterReplay == seqAfterMixed)
        #expect(afterReplay == afterMixed)
    }

    @Test func appleXmlAndZipKeepSDNNInItsOwnSourceAndRejectATruncatedTail() async throws {
        let s = try Scratch()
        let c = Self.coordinator(s)
        let xml = Self.healthXML
        let loose = s.root.appendingPathComponent("export.xml")
        try Data(xml.utf8).write(to: loose)
        let ecg = Data(("Lead,Voltage\n" + String(repeating: "I,0.5\n", count: 20_000)).utf8)
        let zip = try Self.zip("health.zip", in: s, entries: [
            ("apple_health_export/electrocardiograms/ecg.csv", ecg),
            ("apple_health_export/workout-routes/route.gpx", Data("<gpx/>".utf8)),
            ("apple_health_export/metadata.json", Data("{}".utf8)),
            ("apple_health_export/export.xml", Data(xml.utf8))
        ])
        if case .imported(let summary, let changed) = try await c.importFile(zip) {
            #expect(summary.recordCount == 1)
            #expect(changed > 0)
        } else {
            Issue.record("Expected an Apple Health import receipt")
        }
        if case .imported(_, let changed) = try await c.importFile(loose) {
            #expect(changed == 0)
        } else {
            Issue.record("Expected a loose Apple Health import receipt")
        }
        let invalid = xml.replacingOccurrences(of: "</HealthData>", with: "<broken")
            .replacingOccurrences(of: "value=\"47\"", with: "value=\"99\"")
        try Data(invalid.utf8).write(to: loose)
        await #expect(throws: (any Error).self) { try await c.importFile(loose) }
        let rows = try await c.withStrapStore { store, _ in
            try await store.dailyMetrics(deviceId: "apple-health", from: "2025-04-01", to: "2025-04-03")
        }
        #expect(rows.count == 1)
        #expect(rows.first?.avgSdnn == 47)
        #expect(rows.first?.avgHrv == nil)
    }

    @Test func fullImportScalingAcrossSeparateTrees() async throws {
        let clock = ContinuousClock()
        var elapsed: [Double] = []
        for size in [100, 800] {
            var trials: [Double] = []
            for _ in 0..<3 {
                let s = try Scratch()
                let coordinator = Self.coordinator(s)
                _ = try await Self.counts(coordinator)
                let src = try Self.zip("cycles.zip", in: s, entries: [("physiological_cycles.csv", Self.cycleData(size))])
                let start = clock.now
                guard case .imported(let summary, _) = try await coordinator.importFile(src) else {
                    Issue.record("Expected an import receipt")
                    return
                }
                let persisted = try await GooseBackupExportTests.withCore(s.corePath) { reopened in
                    try await reopened.dailyMetrics(deviceId: "my-whoop", from: "2020-01-01", to: "2030-01-01")
                }
                let duration = (clock.now - start).components
                trials.append(Double(duration.seconds) + Double(duration.attoseconds) / 1e18)
                #expect(summary.recordCount == size)
                #expect(persisted.count == size)
            }
            elapsed.append(trials.sorted()[1])
        }
        let ratio = elapsed[1] / elapsed[0]
        print("Goose import 100d \(elapsed[0])s, 800d \(elapsed[1])s, ratio \(ratio)x")
        #expect(ratio <= 9)
    }

    enum RestoreFault: Error, CaseIterable {
        case invalidJournal, tamperedDigest, afterCore, reopen, cancelled
    }

    static func seed(_ s: Scratch, id: String) async throws {
        try await GooseBackupExportTests.withCore(s.corePath) { core in
            _ = try await core.saveFoodLogEntries([GooseBackupExportTests.meal(id, at: 1_793_694_600, day: "2026-11-03", kcal: 50, created: 1)])
        }
        let journal = try s.journal()
        try await journal.logDose(GooseBackupExportTests.dose(id, "caffeine", 50, .mg, at: 1_793_694_600))
        try await journal.close()
    }

    static func pair(_ coordinator: GooseStoreCoordinator) async throws -> ([String], [String]) {
        try await coordinator.withBothStores { core, journal, _ in
            (try await core.foodLogEntries(from: "2026-11-03", to: "2026-11-03").map(\.id),
             try await journal.listAllDoses().map(\.id))
        }
    }

    @Test(arguments: RestoreFault.allCases)
    func failedRestoreReopensAllOld(_ fault: RestoreFault) async throws {
        let old = try Scratch()
        let new = try Scratch()
        try await Self.seed(old, id: "old")
        try await Self.seed(new, id: "new")
        let journal = try new.journal()
        let archive = try await GooseBackupExportTests.stage(new, journal: journal)
        try await journal.close()
        let path = old.root.appendingPathComponent("restore.noopbak")
        if fault == .invalidJournal || fault == .tamperedDigest {
            let zip = try Archive(url: archive.url, accessMode: .read)
            var members: [(String, Data)] = []
            for entry in zip {
                var data = Data()
                _ = try zip.extract(entry) { data.append($0) }
                if entry.path == NoopBakArchive.journalEntry && fault == .invalidJournal { data = Data("invalid".utf8) }
                if entry.path == NoopBakArchive.manifestEntry && fault == .tamperedDigest {
                    data = Data(String(decoding: data, as: UTF8.self).replacingOccurrences(of: archive.journalDigest,
                                                                                            with: String(repeating: "0", count: 64)).utf8)
                }
                members.append((entry.path, data))
            }
            _ = try Self.zip(path.lastPathComponent, in: old, entries: members)
        } else {
            try FileManager.default.copyItem(at: archive.url, to: path)
        }
        let marker = old.root.appendingPathComponent("fail-reopen")
        let coordinator = Self.coordinator(old) {
            if FileManager.default.fileExists(atPath: marker.path) {
                try FileManager.default.removeItem(at: marker)
                throw RestoreFault.reopen
            }
        }
        let paths = GooseArchiveRestore.Paths(core: URL(fileURLWithPath: old.corePath), journal: URL(fileURLWithPath: old.journalPath))
        do {
            _ = try await Task {
                try await coordinator.importFile(path, allowReplacement: true, paths: paths) {
                    if fault == .afterCore { throw RestoreFault.afterCore }
                    if fault == .reopen { try Data().write(to: marker) }
                    if fault == .cancelled { withUnsafeCurrentTask { $0?.cancel() } }
                }
            }.value
            Issue.record("Restore succeeded despite the injected failure")
        } catch {
            if fault == .afterCore || fault == .reopen { #expect(error as? RestoreFault == fault) }
            else if fault == .cancelled { #expect(error is CancellationError) }
            else { #expect(error is NoopBakArchive.ArchiveError) }
        }
        let result = try await Self.pair(coordinator)
        #expect(result.0 == ["old"])
        #expect(result.1 == ["old"])
        #expect(!FileManager.default.fileExists(atPath: paths.pending.path))
        #expect(!FileManager.default.fileExists(atPath: marker.path))
    }

    @Test func completePairRestoresAndReopens() async throws {
        let old = try Scratch()
        let new = try Scratch()
        try await Self.seed(old, id: "old")
        try await Self.seed(new, id: "new")
        let journal = try new.journal()
        let archive = try await GooseBackupExportTests.stage(new, journal: journal)
        try await journal.close()
        let ledgerFile = old.root.appendingPathComponent("revision.json")
        let ledger = GooseOffloadLedger { ledgerFile }
        let oldKey = try await ledger.key(deviceId: "strap", clockEpoch: 1)
        _ = try await ledger.prepareDataWrite(oldKey)
        let paths = GooseArchiveRestore.Paths(core: URL(fileURLWithPath: old.corePath), journal: URL(fileURLWithPath: old.journalPath))
        let coordinator = Self.coordinator(old)
        _ = try await coordinator.importFile(archive.url, allowReplacement: true, paths: paths)
        let result = try await Self.pair(coordinator)
        #expect(result.0 == ["new"])
        #expect(result.1 == ["new"])
        #expect(try await ledger.dirtyEntries().isEmpty)
        let reopenedLedger = GooseOffloadLedger { ledgerFile }
        let newKey = try await reopenedLedger.key(deviceId: "strap", clockEpoch: 1)
        #expect(newKey.storeRevision == oldKey.storeRevision + 1)
        #expect(try await reopenedLedger.dirtyEntries().isEmpty)
        _ = try await reopenedLedger.prepareDataWrite(newKey)
        #expect(try await ledger.dirtyEntries().map(\.key) == [newKey])
    }
}
