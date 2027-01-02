import XCTest
import GRDB
import WhoopProtocol
@testable import WhoopStore

final class DeviceRegistryStoreTests: XCTestCase {
    private func makeDB() throws -> DatabaseQueue {
        let dbq = try DatabaseQueue()
        try WhoopStore.makeMigrator().migrate(dbq)   // applies through v15, seeds 'my-whoop' active
        return dbq
    }

    /// #1518: a stored row carrying whitespace still names real capabilities, and every one of them must
    /// survive the decode.
    ///
    /// Written with raw SQL on purpose: `add` always joins canonical rawValues, so it cannot reproduce the
    /// state this guards. A spaced token reaches the column from history — the v36 migration rewrote rows
    /// in place before #1495 taught it to trim, so an upgraded install can be holding exactly this — or
    /// from a restored backup.
    ///
    /// Before the fix `Metric(rawValue:)` matched exactly, so every spaced token failed to parse and
    /// `compactMap` dropped it: this row decoded to `{hr}` alone, silently losing three capabilities.
    func testDecodeTrimsWhitespaceBearingCapabilityTokens() throws {
        let dbq = try makeDB()
        try dbq.write { db in
            try db.execute(sql: "UPDATE pairedDevice SET capabilities = ? WHERE id = 'my-whoop'",
                           arguments: ["hr, hrv,\tskinTemp , spo2 , sleep"])
        }
        let store = DeviceRegistryStore(dbQueue: dbq)
        let device = try XCTUnwrap(store.all().first(where: { $0.id == "my-whoop" }))
        // spo2 is absent because a WHOOP row drops calibrated SpO₂ (#548) — not because it failed to parse.
        XCTAssertEqual(device.capabilities, [.hr, .hrv, .skinTemp, .sleep])
    }

    func testSeededWhoopIsActive() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        let devices = try store.all()
        XCTAssertEqual(devices.count, 1)
        XCTAssertEqual(devices.first?.id, "my-whoop")
        XCTAssertEqual(try store.activeDeviceId(), "my-whoop")
    }

    func testSetActiveEnforcesSingleActive() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        try store.add(PairedDevice(id: "polar-1", brand: "Polar", model: "H10", sourceKind: .liveBLE,
                                   capabilities: [.hr, .hrv], status: .paired, addedAt: 1, lastSeenAt: 1))
        try store.setActive("polar-1")
        XCTAssertEqual(try store.activeDeviceId(), "polar-1")
        let statuses = Dictionary(uniqueKeysWithValues: try store.all().map { ($0.id, $0.status) })
        XCTAssertEqual(statuses["polar-1"], .active)
        XCTAssertEqual(statuses["my-whoop"], .paired)   // the previously-active device was demoted
        XCTAssertEqual(try store.all().filter { $0.status == .active }.count, 1)  // I1
    }

    // MARK: #42, one active device

    private func whoop(_ id: String, address: String?, seen: Int) -> PairedDevice {
        PairedDevice(id: id, brand: "WHOOP", model: "5.0 MG", peripheralId: address, sourceKind: .liveBLE,
                     capabilities: [.hr], status: .active, addedAt: 1, lastSeenAt: seen)
    }

    private func statuses(_ store: DeviceRegistryStore) throws -> [String: DeviceStatus] {
        Dictionary(uniqueKeysWithValues: try store.all().map { ($0.id, $0.status) })
    }

    func testARealPairingBesideTheEmptySeedStaysTheOnlyDevice() throws {
        let dbq = try makeDB()
        let store = DeviceRegistryStore(dbQueue: dbq)
        try store.add(whoop("whoop-5AG", address: "BB:02", seen: 5))
        XCTAssertEqual(try dbq.write { try DeviceRegistryStore.keepOneActive($0) }, "whoop-5AG")
        XCTAssertEqual(try statuses(store), ["whoop-5AG": .active])
    }

    func testASeededWhoopHoldingDataIsDemotedNotRemoved() throws {
        let dbq = try makeDB()
        let store = DeviceRegistryStore(dbQueue: dbq)
        try dbq.write { try $0.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('my-whoop', 1, 60)") }
        try store.add(whoop("whoop-5AG", address: "BB:02", seen: 5))
        try dbq.write { try DeviceRegistryStore.keepOneActive($0) }
        XCTAssertEqual(try statuses(store), ["whoop-5AG": .active, "my-whoop": .paired])
    }

    func testTheStrapPreferredOrSeenLastStaysActive() throws {
        let dbq = try makeDB()
        let store = DeviceRegistryStore(dbQueue: dbq)
        try store.add(whoop("whoop-a", address: "AA:01", seen: 9))
        try store.add(whoop("whoop-b", address: "BB:02", seen: 5))
        XCTAssertEqual(try dbq.write { try DeviceRegistryStore.keepOneActive($0, preferring: "whoop-b") }, "whoop-b")
        try dbq.write { try $0.execute(sql: "UPDATE pairedDevice SET status = 'active'") }
        XCTAssertEqual(try dbq.write { try DeviceRegistryStore.keepOneActive($0) }, "whoop-a")
        XCTAssertEqual(try store.all().filter { $0.status == .active }.map(\.id), ["whoop-a"])
    }

    /// #53, finding 3: an upstream backup imported beside a strap this phone had already adopted left two
    /// active rows, and the unordered read handed back the seeded alias, which owned no days at all - so
    /// every Today card said "No data" while the strap was syncing happily. The read now answers with the
    /// row the repair would keep, which is the strap that is actually in use.
    func testTwoActiveDevicesStillResolveToTheStrapTheRepairWouldKeep() throws {
        let dbq = try makeDB()
        let store = DeviceRegistryStore(dbQueue: dbq)
        try store.add(whoop("whoop-5AG", address: "BB:02", seen: 5))
        // Both active, as the field store was: the seeded alias has no strap behind it, the pairing has.
        try dbq.write { try $0.execute(sql: "UPDATE pairedDevice SET status = 'active'") }
        XCTAssertEqual(try store.all().filter { $0.status == .active }.count, 2)
        XCTAssertEqual(try store.activeDeviceId(), "whoop-5AG")
    }

    /// The read and the repair must not be able to disagree about which row that is.
    func testTheReadAgreesWithTheRepair() throws {
        let dbq = try makeDB()
        let store = DeviceRegistryStore(dbQueue: dbq)
        try store.add(whoop("whoop-a", address: "AA:01", seen: 9))
        try store.add(whoop("whoop-b", address: "BB:02", seen: 42))
        try dbq.write { try $0.execute(sql: "UPDATE pairedDevice SET status = 'active'") }
        let read = try store.activeDeviceId()
        XCTAssertEqual(read, "whoop-b", "the strap seen last")
        XCTAssertEqual(try dbq.write { try DeviceRegistryStore.keepOneActive($0) }, read)
    }

    /// With one active row the ordering must change nothing at all.
    func testOneActiveDeviceIsReadAsBefore() throws {
        let dbq = try makeDB()
        let store = DeviceRegistryStore(dbQueue: dbq)
        try store.add(whoop("whoop-5AG", address: "BB:02", seen: 5))
        try store.setActive("whoop-5AG")
        XCTAssertEqual(try store.activeDeviceId(), "whoop-5AG")
    }

    func testALoneSeedOnAFreshStoreIsLeftAlone() throws {
        let dbq = try makeDB()
        XCTAssertEqual(try dbq.write { try DeviceRegistryStore.keepOneActive($0) }, "my-whoop")
        XCTAssertEqual(try statuses(DeviceRegistryStore(dbQueue: dbq)), ["my-whoop": .active])
    }

    /// An install already holding two active devices is repaired once, by the v85 migration.
    func testTheMigrationRepairsAStoreWithTwoActiveDevices() throws {
        let dbq = try DatabaseQueue()
        try WhoopStore.makeMigrator().migrate(dbq, upTo: "v84-android-only-tables")
        let store = DeviceRegistryStore(dbQueue: dbq)
        try store.add(whoop("whoop-5AG", address: "BB:02", seen: 5))
        XCTAssertEqual(try store.all().filter { $0.status == .active }.count, 2)
        try WhoopStore.makeMigrator().migrate(dbq)
        XCTAssertEqual(try statuses(store), ["whoop-5AG": .active])
    }

    func testArchiveKeepsRowAndClearsActive() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        try store.archive("my-whoop")
        XCTAssertEqual(try store.all().first?.status, .archived)   // I4: row kept
        XCTAssertNil(try store.activeDeviceId())
    }

    // #1193: unlike `archive` (which keeps the row so it lingers in "Removed"), `remove` hard-deletes the
    // registry entry so a duplicate/stale strap can be purged entirely — and touches only the given id.
    func testRemoveDeletesOnlyTheGivenRegistryRow() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        try store.add(PairedDevice(id: "whoop-DEAD", brand: "WHOOP", model: "4.0", sourceKind: .liveBLE,
                                   capabilities: [.hr], status: .archived, addedAt: 2, lastSeenAt: 2))
        XCTAssertEqual(Set(try store.all().map(\.id)), ["my-whoop", "whoop-DEAD"])
        try store.remove("whoop-DEAD")
        XCTAssertEqual(try store.all().map(\.id), ["my-whoop"])     // duplicate purged, seed untouched
    }

    func testRemoveIsANoOpForAnAbsentId() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        try store.remove("whoop-never-existed")                    // must not throw
        XCTAssertEqual(try store.all().map(\.id), ["my-whoop"])
    }

    func testSeededWhoopHasNilPeripheralId() throws {
        // v16 applies cleanly: the seeded my-whoop row exists with peripheralId nil (it connects to
        // "any WHOOP" today; it adopts its peripheral id later).
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        let seeded = try store.all().first
        XCTAssertEqual(seeded?.id, "my-whoop")
        XCTAssertNil(seeded?.peripheralId)
    }

    func testPeripheralIdRoundTripsThroughAddAndAll() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        let pid = "8E1A2B3C-4D5E-6F70-8192-A3B4C5D6E7F8"
        try store.add(PairedDevice(id: "whoop-\(pid)", brand: "WHOOP", model: "WHOOP 5.0",
                                   peripheralId: pid, sourceKind: .liveBLE,
                                   capabilities: [.hr, .hrv], status: .paired, addedAt: 10, lastSeenAt: 10))
        let fetched = try store.all().first { $0.id == "whoop-\(pid)" }
        XCTAssertEqual(fetched?.peripheralId, pid)
    }

    func testSetPeripheralIdUpdatesIt() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        XCTAssertNil(try store.all().first { $0.id == "my-whoop" }?.peripheralId)
        let pid = "11111111-2222-3333-4444-555555555555"
        try store.setPeripheralId("my-whoop", peripheralId: pid)
        XCTAssertEqual(try store.all().first { $0.id == "my-whoop" }?.peripheralId, pid)
        // passing nil un-adopts it
        try store.setPeripheralId("my-whoop", peripheralId: nil)
        XCTAssertNil(try store.all().first { $0.id == "my-whoop" }?.peripheralId)
    }

    func testDeviceForPeripheralIdFindsIt() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        let pid = "ABCDEF01-2345-6789-ABCD-EF0123456789"
        XCTAssertNil(try store.device(forPeripheralId: pid))   // none adopted yet
        try store.setPeripheralId("my-whoop", peripheralId: pid)
        XCTAssertEqual(try store.device(forPeripheralId: pid)?.id, "my-whoop")
        XCTAssertNil(try store.device(forPeripheralId: "no-such-peripheral"))
    }

    // ah-delete (#616): deleteAllData(deviceId: "apple-health") clears every row stored under the
    // Apple-Health source across the deviceId-keyed tables, while leaving another device's rows untouched.
    func testDeleteAllDataClearsOnlyTheTargetDevicesRows() throws {
        let dbq = try makeDB()
        let store = DeviceRegistryStore(dbQueue: dbq)

        // Seed apple-health + my-whoop rows in two device-scoped tables (appleDaily + metricSeries).
        try dbq.write { db in
            for dev in ["apple-health", "my-whoop"] {
                try db.execute(sql: "INSERT INTO appleDaily (deviceId, day, steps) VALUES (?, ?, ?)",
                               arguments: [dev, "2026-06-15", 1234])
                try db.execute(sql: "INSERT INTO metricSeries (deviceId, day, key, value) VALUES (?, ?, ?, ?)",
                               arguments: [dev, "2026-06-15", "steps", 1234.0])
            }
        }

        func count(_ table: String, _ deviceId: String) throws -> Int {
            try dbq.read { db in
                try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM \(table) WHERE deviceId = ?",
                                 arguments: [deviceId]) ?? 0
            }
        }

        // Both devices start with a row in each table.
        XCTAssertEqual(try count("appleDaily", "apple-health"), 1)
        XCTAssertEqual(try count("metricSeries", "apple-health"), 1)
        XCTAssertEqual(try count("appleDaily", "my-whoop"), 1)

        try store.deleteAllData(deviceId: "apple-health")

        // The apple-health rows are gone everywhere; my-whoop's rows survive.
        XCTAssertEqual(try count("appleDaily", "apple-health"), 0)
        XCTAssertEqual(try count("metricSeries", "apple-health"), 0)
        XCTAssertEqual(try count("appleDaily", "my-whoop"), 1)
        XCTAssertEqual(try count("metricSeries", "my-whoop"), 1)

        // The registry row itself is never touched by a delete-data op (the seeded my-whoop remains).
        XCTAssertEqual(try store.all().count, 1)
        XCTAssertEqual(try store.activeDeviceId(), "my-whoop")
    }

    /// A strap with one recorded and one typed row of each kind that holds both, plus the evidence beside a workout.
    private func seedRecordedAndTyped(_ dbq: DatabaseQueue, _ id: String) throws {
        try dbq.write { db in
            try db.execute(sql: """
                INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('\(id)', 10, 55);
                INSERT INTO workout (deviceId, startTs, endTs, sport, source) VALUES
                    ('\(id)', 100, 200, 'Running', 'manual'), ('\(id)', 300, 400, 'Cycling', 'whoop'),
                    ('\(id)', 500, 600, 'Rowing', 'detected-confirmed');
                INSERT INTO workoutRecording (deviceId, startTs, sport, payloadJSON) VALUES
                    ('\(id)', 100, 'Running', '{}'), ('\(id)', 300, 'Cycling', '{}');
                INSERT INTO sleepSession (deviceId, startTs, endTs, userEdited, startTsAdjusted, stagesJSON) VALUES
                    ('\(id)-noop', 1000, 2000, 1, NULL, '[{"start":1000,"end":2000,"stage":"asleep"}]'),
                    ('\(id)-noop', 3000, 4000, 1, 3100, '[{"start":3000,"end":4000,"stage":"light"}]'),
                    ('\(id)-noop', 5000, 6000, 0, NULL, '[{"start":5000,"end":6000,"stage":"deep"}]'),
                    ('\(id)-noop', 7000, 8000, 1, NULL, '[{"start":7000,"end":8000,"stage":"unscored"}]'),
                    ('\(id)-noop', 9000, 9900, 1, 9100, '[{"start":9100,"end":9900,"stage":"asleep"}]');
                INSERT INTO journal (deviceId, day, question, answeredYes) VALUES ('\(id)', '2026-06-15', 'Alcohol?', 1);
                """)
            // What the two moved ones were: a night that the app found, and a nap that the wearer added.
            try WhoopStore.set(db: db, key: "sleep.editBase.v1:\(id)-noop:3000",
                               value: #"{"start":3000,"end":4000,"edited":false,"stages":"[{\"start\":3000,\"end\":4000,\"stage\":\"light\"}]"}"#)
            try WhoopStore.set(db: db, key: "sleep.editBase.v1:\(id)-noop:9000",
                               value: #"{"start":9000,"end":9900,"edited":true,"stages":"[{\"start\":9000,\"end\":9900,\"stage\":\"asleep\"}]"}"#)
        }
    }

    private func starts(_ dbq: DatabaseQueue, _ table: String, _ id: String) throws -> [Int] {
        try dbq.read {
            try Int.fetchAll($0, sql: "SELECT startTs FROM \(table) WHERE deviceId = ? ORDER BY startTs", arguments: [id])
        }
    }

    private func editBases(_ dbq: DatabaseQueue) throws -> [String] {
        try dbq.read { try String.fetchAll($0, sql: "SELECT key FROM coreHostState WHERE key LIKE 'sleep.editBase%' ORDER BY key") }
    }

    func testDeletingADevicesDataLeavesWhatTheWearerTyped() async throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        try seedRecordedAndTyped(dbq, "my-whoop")

        for _ in 1...2 {   // a second press finds nothing more to take
            _ = try await store.clearRecordings("my-whoop")
            XCTAssertEqual(try hrCount(dbq, "my-whoop"), 0)
            XCTAssertEqual(try starts(dbq, "workout", "my-whoop"), [100, 500])
            XCTAssertEqual(try starts(dbq, "workoutRecording", "my-whoop"), [100])
            XCTAssertEqual(try starts(dbq, "sleepSession", "my-whoop-noop"), [1000, 7000, 9000])
            XCTAssertEqual(try editBases(dbq), ["sleep.editBase.v1:my-whoop-noop:9000"], "or the next deletion would not know the nap")
            let journalRows = try await dbq.read { try Int.fetchOne($0, sql: "SELECT COUNT(*) FROM journal") }
            XCTAssertEqual(journalRows, 1)
        }
    }

    func testForgettingADeviceMovesWhatTheWearerTypedToWhereItIsRead() async throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        try store.add(PairedDevice(id: "whoop-b", brand: "WHOOP", model: "WHOOP 5.0", peripheralId: "B",
                                   sourceKind: .liveBLE, capabilities: [.hr], status: .paired, addedAt: 1, lastSeenAt: 1))
        try seedRecordedAndTyped(dbq, "whoop-b")

        _ = try await store.forgetDevice("whoop-b")

        XCTAssertEqual(try store.all().map(\.id), ["my-whoop"])
        XCTAssertEqual(try hrCount(dbq, "whoop-b"), 0)
        XCTAssertEqual(try starts(dbq, "workout", "whoop-b"), [])
        XCTAssertEqual(try starts(dbq, "workout", "my-whoop"), [100, 500])
        XCTAssertEqual(try starts(dbq, "workoutRecording", "my-whoop"), [100])
        XCTAssertEqual(try starts(dbq, "sleepSession", "my-whoop-noop"), [1000, 7000, 9000])
        XCTAssertEqual(try editBases(dbq), ["sleep.editBase.v1:my-whoop-noop:9000"])
    }

    /// A strap brings a name of its own, on every pairing. One that the wearer typed is not that.
    func testANameThatTheWearerGaveStaysWhenTheEntryGetsAnotherStrapOrId() throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        func name(_ id: String) throws -> String? { try store.all().first { $0.id == id }?.nickname }
        func take(_ advertised: String) throws {
            _ = try store.takeOverWhoopEntry(peripheralId: advertised, model: "5.0 MG", nickname: advertised, makeActive: true)
        }
        try take("WHOOP 5AG0123456")
        try take("WHOOP 5AG0999999")
        XCTAssertEqual(try name("my-whoop"), "WHOOP 5AG0999999")
        for given in ["Left wrist", "WHOOP 2"] {
            try store.rename("my-whoop", nickname: given)
            try take("WHOOP 5AG0123456")
            XCTAssertEqual(try name("my-whoop"), given)
        }

        func pair(_ id: String, _ nickname: String, _ status: DeviceStatus) throws {
            try store.add(PairedDevice(id: id, brand: "WHOOP", model: "MG", nickname: nickname, peripheralId: id, sourceKind: .liveBLE,
                                       capabilities: [.hr], status: status, addedAt: 1, lastSeenAt: 1))
        }
        try pair("whoop-MGB1234567", "WHOOP MGB1234567", .archived)
        try pair("whoop-new", "Gym strap", .paired)
        XCTAssertTrue(try store.adoptSerialIdentity(from: "whoop-new", to: "whoop-MGB1234567"))
        XCTAssertEqual(try name("whoop-MGB1234567"), "Gym strap")
        try pair("whoop-again", "WHOOP MGB1234567", .paired)
        XCTAssertTrue(try store.adoptSerialIdentity(from: "whoop-again", to: "whoop-MGB1234567"))
        XCTAssertEqual(try name("whoop-MGB1234567"), "Gym strap")
    }

    // Regression guard (audit finding): every table with a `deviceId` column MUST appear in
    // `deviceScopedTables`, or `deleteAllData` silently leaves that device's rows behind — a privacy
    // defect for a delete-means-gone app. Enumerate the live schema and fail if any deviceId-keyed table
    // is uncovered, so a future migration that adds one can't reintroduce the gap.
    func testDeviceScopedTablesCoversEveryDeviceIdKeyedTable() throws {
        let dbq = try makeDB()
        let uncovered = try dbq.read { db -> [String] in
            let tables = try String.fetchAll(db, sql: """
                SELECT name FROM sqlite_master
                WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'grdb_%'
            """)
            var missing: [String] = []
            for table in tables {
                let cols = try Row.fetchAll(db, sql: "PRAGMA table_info(\(table))")
                let hasDeviceId = cols.contains { ($0["name"] as String?) == "deviceId" }
                if hasDeviceId && !DeviceRegistryStore.deviceScopedTables.contains(table) {
                    missing.append(table)
                }
            }
            return missing
        }
        XCTAssertTrue(uncovered.isEmpty,
                      "deviceId-keyed tables missing from deviceScopedTables (deleteAllData would skip them): \(uncovered)")
    }

    func testDayOwnershipUpsertAndRead() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        try store.setDayOwner(day: "2026-06-15", deviceId: "my-whoop", locked: true)
        XCTAssertEqual(try store.dayOwner("2026-06-15")?.deviceId, "my-whoop")
        XCTAssertEqual(try store.dayOwner("2026-06-15")?.locked, true)
        XCTAssertNil(try store.dayOwner("2000-01-01"))
        // upsert: re-writing the same day replaces the owner + locked flag (no duplicate row)
        try store.setDayOwner(day: "2026-06-15", deviceId: "polar-1", locked: false)
        XCTAssertEqual(try store.dayOwner("2026-06-15")?.deviceId, "polar-1")
        XCTAssertEqual(try store.dayOwner("2026-06-15")?.locked, false)
    }

    // MARK: #771 — adopt the ring's stable serial id (scoped to the active CB-UUID row only).

    private func addOura(_ store: DeviceRegistryStore, _ id: String, model: String = "Oura Ring 3",
                         peripheralId: String? = nil, status: DeviceStatus, addedAt: Int) throws {
        try store.add(PairedDevice(id: id, brand: "Oura", model: model, peripheralId: peripheralId ?? String(id.dropFirst(5)),
                                   sourceKind: .oura, capabilities: [.hr, .sleep], status: status,
                                   addedAt: addedAt, lastSeenAt: addedAt))
    }
    private func hrCount(_ dbq: DatabaseQueue, _ id: String) throws -> Int {
        try dbq.read { try Int.fetchOne($0, sql: "SELECT COUNT(*) FROM hrSample WHERE deviceId = ?", arguments: [id]) ?? 0 }
    }

    func testAdoptSerialRenamesWhenSerialIsNew() throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        let cbuuid = "oura-4DD70E24", serial = "oura-2H3B2405003655"
        try addOura(store, cbuuid, peripheralId: "4DD70E24", status: .paired, addedAt: 100)
        try store.setActive(cbuuid)
        try dbq.write { try $0.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('oura-4DD70E24', 10, 55)") }

        XCTAssertTrue(try store.adoptSerialIdentity(from: cbuuid, to: serial))

        XCTAssertEqual(try hrCount(dbq, serial), 1)          // data moved onto the serial id
        XCTAssertEqual(try hrCount(dbq, cbuuid), 0)
        let ids = Set(try store.all().map(\.id))
        XCTAssertEqual(ids, ["my-whoop", serial])            // provisional CB-UUID row renamed away
        let row = try store.all().first { $0.id == serial }
        XCTAssertEqual(row?.peripheralId, "4DD70E24")        // BLE identity carried over → reconnect works
        XCTAssertEqual(row?.model, "Oura Ring 3")
    }

    /// The computed sibling must travel with the pairing.
    ///
    /// Every strap owns a second id, `<deviceId>-noop`, holding the days/workouts/series the engine
    /// DERIVES. It never equals `activeId`, so an exact-match re-key left it behind while the next scoring
    /// pass wrote under `<serialId>-noop` — stranding the computed history under an id nothing reads
    /// again, which is the orphaned-history failure adoption exists to prevent. A ring has no computed
    /// sibling, so the shipped Oura path could never surface this.
    func testAdoptSerialCarriesTheComputedSibling() throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        let cbuuid = "whoop-4DD70E24", serial = "whoop-MGB1234567"
        try addOura(store, cbuuid, peripheralId: "4DD70E24", status: .paired, addedAt: 100)
        try store.setActive(cbuuid)
        try dbq.write { db in
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('whoop-4DD70E24', 10, 55)")
            // the DERIVED half, under the computed sibling
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('whoop-4DD70E24-noop', 11, 56)")
        }

        XCTAssertTrue(try store.adoptSerialIdentity(from: cbuuid, to: serial))

        XCTAssertEqual(try hrCount(dbq, serial), 1)
        XCTAssertEqual(try hrCount(dbq, cbuuid), 0)
        XCTAssertEqual(try hrCount(dbq, serial + "-noop"), 1, "computed rows must follow the pairing")
        XCTAssertEqual(try hrCount(dbq, cbuuid + "-noop"), 0, "and must not be left behind")
    }

    /// A PK clash on the COMPUTED side resolves the same way as on the real id: canonical wins, source is
    /// cleared, nothing is duplicated. Worth pinning separately because the clash is reachable only after
    /// a re-pair that already scored days under the serial's own computed sibling.
    func testAdoptSerialMergesComputedSiblingsOnClash() throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        let cbuuid = "whoop-0102A826", serial = "whoop-MGB7654321"
        try addOura(store, serial, peripheralId: "OLDPID", status: .paired, addedAt: 100)
        try addOura(store, cbuuid, peripheralId: "0102A826", status: .paired, addedAt: 200)
        try store.setActive(cbuuid)
        try dbq.write { db in
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('whoop-MGB7654321-noop', 10, 50)")
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('whoop-0102A826-noop', 20, 60)")
        }

        try store.adoptSerialIdentity(from: cbuuid, to: serial)

        XCTAssertEqual(try hrCount(dbq, serial + "-noop"), 2)
        XCTAssertEqual(try hrCount(dbq, cbuuid + "-noop"), 0)
    }

    func testAdoptSerialMergesWhenSerialAlreadyExists() throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        let serial = "oura-2H3B2405003655", cbuuid2 = "oura-0102A826"
        try addOura(store, serial, peripheralId: "OLDPID", status: .paired, addedAt: 100)   // prior pairing
        try addOura(store, cbuuid2, peripheralId: "0102A826", status: .paired, addedAt: 200)
        try store.setActive(cbuuid2)
        try dbq.write { db in
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('oura-2H3B2405003655', 10, 50)")
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('oura-0102A826', 20, 60)")
        }
        try store.adoptSerialIdentity(from: cbuuid2, to: serial)

        XCTAssertEqual(try hrCount(dbq, serial), 2)          // both beats now under the serial id
        XCTAssertEqual(try hrCount(dbq, cbuuid2), 0)
        XCTAssertEqual(Set(try store.all().map(\.id)), ["my-whoop", serial])
        let row = try store.all().first { $0.id == serial }
        XCTAssertEqual(row?.peripheralId, "0102A826")        // fresh pairing's BLE identity carried onto serial
    }

    /// A recorded workout points at its row by the strap's id. It stopped the whole move, so the strap's history stayed
    /// under an id that nobody reads. One workout is there under both ids, and only the old one was recorded.
    func testAdoptSerialCarriesRecordedWorkoutsAndTheirRecordings() throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        let old = "whoop-4DD70E24", serial = "whoop-MGB1234567"
        try addOura(store, serial, peripheralId: "OLDPID", status: .paired, addedAt: 50)
        try addOura(store, old, peripheralId: "4DD70E24", status: .paired, addedAt: 100)
        try store.setActive(old)
        try seedRecordedAndTyped(dbq, old)
        try dbq.write { db in
            try db.execute(sql: """
                INSERT INTO workout (deviceId, startTs, endTs, sport, source) VALUES ('\(serial)', 300, 400, 'Cycling', 'whoop');
                INSERT INTO activitySuggestionAnswer
                    (track, candidateStartTs, candidateEndTs, answer, origin, modelVersion, startWeightVersion, answeredAtTs,
                     workoutDeviceId, workoutStartTs, workoutSport)
                    VALUES ('walk', 500, 600, 'sport', 'today', 'm', 'w', 700, '\(old)', 500, 'Rowing')
                """)
        }

        XCTAssertTrue(try store.adoptSerialIdentity(from: old, to: serial))

        XCTAssertEqual(try hrCount(dbq, serial), 1)
        XCTAssertEqual(try starts(dbq, "workout", serial), [100, 300, 500])
        XCTAssertEqual(try starts(dbq, "workoutRecording", serial), [100, 300])
        XCTAssertEqual(try starts(dbq, "workout", old), [])
        let pointsAt = try dbq.read { try String.fetchOne($0, sql: "SELECT workoutDeviceId FROM activitySuggestionAnswer") }
        XCTAssertEqual(pointsAt, serial, "Undo looks the workout up there")
    }

    /// A block or a reading that was on its way while the strap got the id of its serial still names the old one.
    func testAWriteUnderTheOldIdGoesToTheIdTheStrapWasGiven() async throws {
        let store = try await WhoopStore.inMemory(), registry = store.deviceRegistry
        let old = "whoop-4DD70E24", serial = "whoop-MGB1234567"
        func write(_ ts: Int) async throws {
            _ = try await store.insert(Streams(hr: [HRSample(ts: ts, bpm: 60)]), deviceId: old, clock: .strapClockRaw)
        }
        func times(_ id: String) async throws -> [Int] {
            try await store.hrSamples(deviceId: id, from: 0, to: 1_000, limit: 10).map(\.ts)
        }
        try addOura(registry, old, peripheralId: "4DD70E24", status: .paired, addedAt: 100)
        try await write(10)
        XCTAssertTrue(try registry.adoptSerialIdentity(from: old, to: serial))
        try await write(20)
        let given = try await times(serial), left = try await times(old)
        XCTAssertEqual(given, [10, 20])
        XCTAssertEqual(left, [])

        // Paired anew under the old id, it is a strap of its own until its serial is read again.
        try addOura(registry, old, peripheralId: "4DD70E24", status: .paired, addedAt: 200)
        try await write(30)
        let own = try await times(old)
        XCTAssertEqual(own, [30])
    }

    /// A reading that waits on a phone does not bring back what the user deleted, by whichever of the strap's ids.
    func testWhatWaitsUnderAnyIdOfADeletedStrapIsNotStored() async throws {
        let store = try await WhoopStore.inMemory(), registry = store.deviceRegistry
        let old = "whoop-4DD70E24", serial = "whoop-MGB1234567", now = Int(Date().timeIntervalSince1970)
        func write(_ ts: Int, _ id: String) async throws -> Int {
            try await store.insert(Streams(hr: [HRSample(ts: ts, bpm: 60)]), deviceId: id, clock: .strapClockRaw).hr
        }
        func rows() async throws -> [String] {
            try await store.syncRead { db in
                try String.fetchAll(db, sql: "SELECT deviceId || ' ' || ts FROM hrSample ORDER BY ts, deviceId")
            }
        }
        try addOura(registry, old, peripheralId: "4DD70E24", status: .paired, addedAt: 100)
        XCTAssertTrue(try registry.adoptSerialIdentity(from: old, to: serial))
        _ = try await write(now - 100, serial)

        // Only its data goes. The entry stays, and takes new readings.
        _ = try await registry.clearRecordings(serial)
        let cleared = try await write(now - 100, old)
        XCTAssertEqual(cleared, 0, "from before it had its serial, so from before the deletion")
        let kept = try await write(now + 100, serial)
        XCTAssertEqual(kept, 1)

        // The entry goes too.
        _ = try await registry.forgetDevice(serial)
        for id in [old, serial] {
            let late = try await write(now - 100, id)
            XCTAssertEqual(late, 0, id)
        }
        let none = try await rows()
        XCTAssertEqual(none, [])

        // Paired again, it is a strap like any other.
        try addOura(registry, serial, peripheralId: "4DD70E24", status: .paired, addedAt: 200)
        _ = try await write(now - 50, serial)
        _ = try await write(now - 40, old)
        let again = try await rows()
        XCTAssertEqual(again, ["\(serial) \(now - 50)"])
    }

    /// `my-whoop` is written to also while it is no entry. A deletion holds for what was there, and not for ever.
    func testADeletionDoesNotRefuseWhatComesAfterIt() async throws {
        let store = try await WhoopStore.inMemory(), registry = store.deviceRegistry
        let now = Int(Date().timeIntervalSince1970)
        _ = try await registry.forgetDevice("my-whoop")
        for (ts, expected) in [(now - 100, 0), (now + 100, 1)] {
            let new = try await store.insert(Streams(hr: [HRSample(ts: ts, bpm: 60)]), deviceId: "my-whoop", clock: .strapClockRaw)
            XCTAssertEqual(new.hr, expected)
        }
    }

    func testAdoptSerialLeavesOtherOuraPairingsUntouched() throws {
        let dbq = try makeDB(); let store = DeviceRegistryStore(dbQueue: dbq)
        let other = "oura-99B6BA9D", cbuuid = "oura-D6235E4F", serial = "oura-2H3B2405003655"
        try addOura(store, other, status: .archived, addedAt: 50)     // a past pairing, NOT to be touched
        try addOura(store, cbuuid, peripheralId: "D6235E4F", status: .paired, addedAt: 300)
        try store.setActive(cbuuid)
        try dbq.write { db in
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('oura-99B6BA9D', 1, 44)")
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('oura-D6235E4F', 2, 70)")
        }
        try store.adoptSerialIdentity(from: cbuuid, to: serial)

        // The other pairing's row + data survive verbatim; only the active CB-UUID was folded into the serial.
        XCTAssertEqual(try hrCount(dbq, other), 1)
        XCTAssertNotNil(try store.all().first { $0.id == other })
        XCTAssertEqual(try hrCount(dbq, serial), 1)
        XCTAssertEqual(Set(try store.all().map(\.id)), ["my-whoop", other, serial])
    }

    func testAdoptSerialNoOpWhenSameOrAbsent() throws {
        let store = DeviceRegistryStore(dbQueue: try makeDB())
        XCTAssertFalse(try store.adoptSerialIdentity(from: "oura-X", to: "oura-X"))       // same id
        XCTAssertFalse(try store.adoptSerialIdentity(from: "oura-absent", to: "oura-Y"))  // no active row
    }
}
