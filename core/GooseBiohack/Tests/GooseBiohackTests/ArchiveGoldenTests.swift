import Foundation
import GRDB
@testable import GooseBiohack
import Testing
import WhoopStore
import ZIPFoundation

// `.noopbak` archive parity against Kotlin-generated fixtures: the food-cut SHA-256 (`CoreBackup.journalFoodCut`), the
// `goose_prefs.json` codec, the v1..v5 schema after Android's own create / upgrade, and a synthetic Android-shaped archive
// verified, restored and re-exported by Swift.

private func fixture(_ name: String) throws -> OrgJsonObject {
    try OrgJson.parseObject(String(contentsOf: biohackFixtures.appendingPathComponent(name), encoding: .utf8))
}

private func strings(_ arr: [OrgJson]) throws -> [String] { try arr.indices.map { try arr.getString($0) } }

/// JSON array of arrays of string-or-null, as the generator dumped `Cursor.getString` rows.
private func textRows(_ value: OrgJson?) -> [[String?]] {
    guard case .array(let rows)? = value else { return [] }
    return rows.map { row in
        guard case .array(let cells) = row else { return [] }
        return cells.map { if case .string(let s) = $0 { return s } else { return nil } }
    }
}

/// Rows read the way Android's `Cursor.getString` reads them (the generator's dump).
private func cursorRows(_ db: Database, _ sql: String) throws -> [[String?]] {
    try Row.fetchAll(db, sql: sql).map { row in
        try (0..<row.count).map { i in
            if case .string(let s) = try FoodCutDigest.cursorString(row[i] as DatabaseValue) { return s }
            return nil
        }
    }
}

private func makeDatabase(_ path: String, _ statements: [String], userVersion: Int? = nil) throws {
    let q = try DatabaseQueue(path: path)
    try q.writeWithoutTransaction { db in
        for sql in statements { try db.execute(sql: sql) }
        if let userVersion { try db.execute(sql: "PRAGMA user_version = \(userVersion)") }
    }
    try q.close()
}

private struct FoodCase {
    let name: String
    let journalPayloads: [String]
    let coreStatements: [String]
    let foodCut: String?

    init(_ o: OrgJsonObject) throws {
        name = try o.getString("name")
        journalPayloads = try strings(try o.getJSONArray("journalPayloads"))
        coreStatements = try strings(try o.getJSONArray("coreSql")) + strings(try o.getJSONArray("coreInserts"))
        foodCut = o.isNull("foodCutSha256") ? nil : try o.getString("foodCutSha256")
    }

    func makeCore(_ path: String) throws { try makeDatabase(path, coreStatements) }

    func makeJournal(_ path: String) throws {
        let q = try DatabaseQueue(path: path)
        try q.writeWithoutTransaction { db in
            try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            for (i, payload) in journalPayloads.enumerated() {
                try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES (?, ?, ?)", arguments: ["d\(i)", i, payload])
            }
        }
        try q.close()
    }
}

private func foodCases() throws -> [FoodCase] {
    let arr = try fixture("food_cut_golden.json").getJSONArray("cases")
    return try arr.indices.map { try FoodCase(try arr.getJSONObject($0)) }
}

@Test func foodCutMatchesKotlinForEveryCase() async throws {
    try await withScratch { dir in
        let cases = try foodCases()
        #expect(cases.count == 5)
        for c in cases {
            try c.makeCore(dir.path("\(c.name)-core.sqlite"))
            try c.makeJournal(dir.path("\(c.name)-journal.sqlite"))
            let cut = try FoodCutDigest.compute(coreDatabaseAt: dir.path("\(c.name)-core.sqlite"), journalAt: dir.path("\(c.name)-journal.sqlite"))
            #expect(cut == c.foodCut, "\(c.name)")
        }
        // A journal from one save and a food log from another: the cut differs, which is what restore refuses on.
        let mixed = try #require(cases.first { $0.name == "mixed" })
        let other = try #require(cases.first { $0.name == "otherSave" })
        let crossed = try FoodCutDigest.compute(coreDatabaseAt: dir.path("otherSave-core.sqlite"), journalAt: dir.path("mixed-journal.sqlite"))
        #expect(crossed != nil && crossed != mixed.foodCut && other.foodCut != mixed.foodCut)
    }
}

@Test func foodCutReadsRealsLikeAndroidCursorWindow() throws {
    #expect(try FoodCutDigest.cursorString(DatabaseValue(value: 123456789.123)!) == .string("1.23457e+08"))
    #expect(try FoodCutDigest.cursorString(DatabaseValue(value: 0.1 + 0.2)!) == .string("0.3"))
    #expect(try FoodCutDigest.cursorString(DatabaseValue(value: 1e-7)!) == .string("1e-07"))
    #expect(try FoodCutDigest.cursorString(DatabaseValue(value: 100.0)!) == .string("100"))
    #expect(try FoodCutDigest.cursorString(DatabaseValue(value: Int64(-5))!) == .string("-5"))
    #expect(try FoodCutDigest.cursorString(.null) == .null)
    #expect(throws: FoodCutDigest.UnreadableValue.self) { try FoodCutDigest.cursorString(DatabaseValue(value: Data([1]))!) }
}

@Test func goosePrefsCodecMatchesKotlin() throws {
    let root = try fixture("food_cut_golden.json")
    let encodes = try root.getJSONArray("prefsEncode")
    #expect(encodes.count == 12)
    for i in encodes.indices {
        let e = try encodes.getJSONObject(i)
        let input = try e.getJSONObject("input")
        var values: [String: any Sendable] = [:]
        for key in input.keys {
            switch input.opt(key) {
            case .bool(let b)?: values[key] = b
            case .string(let s)?: values[key] = s
            default: break
            }
        }
        let expected: String? = e.isNull("encoded") ? nil : try e.getString("encoded")
        #expect(GooseBackupPrefsCodec.encode(values) == expected, "case \(i)")
    }
    let decodes = try root.getJSONArray("prefsDecode")
    for i in decodes.indices {
        let d = try decodes.getJSONObject(i)
        let expected = try d.getJSONObject("decoded")
        var want: [String: Bool] = [:]
        for key in expected.keys { want[key] = try expected.getBoolean(key) }
        #expect(GooseBackupPrefsCodec.decode(try d.getString("json")) == want, "decode \(i)")
    }
    // Digests ride along only with a journal; an empty sidecar is not written.
    #expect(GooseBackupPrefsCodec.encode([:]) == nil)
    #expect(GooseBackupPrefsCodec.encode(["noop.macAddress": "AA"], journalDigest: nil, foodCut: "f") == nil)
    #expect(GooseBackupPrefsCodec.encode([:], journalDigest: "j", foodCut: "f") == #"{"gooseDoseJournalSha256":"j","gooseJournalFoodSha256":"f"}"#)
    let archive = try root.getJSONObject("archive")
    let prefsJson = try archive.getString("goosePrefsJson")
    #expect(GooseBackupPrefsCodec.encode(GooseBackupPrefsCodec.decode(prefsJson), journalDigest: try archive.getString("gooseDoseJournalSha256"),
                                         foodCut: try archive.getString("gooseJournalFoodSha256")) == prefsJson)
}

@Test(arguments: ["fresh", "fromV1", "fromV2", "fromV3", "fromV4"])
func schemaMatchesAndroidAfterCreateOrUpgrade(caseName: String) async throws {
    let golden = try fixture("schema_golden_v1_v5.json").getJSONObject("cases").getJSONObject(caseName)
    let expected = try golden.getJSONObject("expected")
    try await withScratch { dir in
        let path = dir.path("\(caseName).sqlite")
        let seedVersion = try golden.getInt("seedVersion")
        var payloadsBefore: [[String?]] = []
        if seedVersion > 0 {
            try makeDatabase(path, try strings(try golden.getJSONArray("seed")), userVersion: seedVersion)
            let old = try DatabaseQueue(path: path)
            payloadsBefore = try await old.read { db in try cursorRows(db, "SELECT id, payload FROM dose_logs ORDER BY id") }
            try old.close()
        }
        let store = try SqliteBiohackStore(path: path, zone: .utc, clock: fixedClock)
        let tableNames = try expected.getJSONObject("tableInfo").keys
        let indexNames = try expected.getJSONObject("indexInfo").keys
        let (version, master, info, indexes, doses) = try await store.writer.read { db in
            (try Int.fetchOne(db, sql: "PRAGMA user_version") ?? -1,
             try cursorRows(db, "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name"),
             try tableNames.map { try cursorRows(db, "SELECT cid, name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('\($0)') ORDER BY cid") },
             try indexNames.map { try cursorRows(db, "SELECT seqno, cid, name FROM pragma_index_info('\($0)') ORDER BY seqno") },
             try cursorRows(db, "SELECT id, takenAt, payload, dose_amount, dose_unit, route, formulation, fed_state, schedule_id, " +
                            "dose_unknown, note, override_half_life_hours, source_kind, external_ref_id, user_modified FROM dose_logs ORDER BY id"))
        }
        #expect(version == BiohackSchema.version)
        for (i, t) in tableNames.enumerated() {
            let expectedCols = textRows(try expected.getJSONObject("tableInfo").opt(t))
            #expect(Array(info[i].prefix(expectedCols.count)) == expectedCols, "\(t)")
        }
        for (i, n) in indexNames.enumerated() { #expect(indexes[i] == textRows(try expected.getJSONObject("indexInfo").opt(n)), "\(n)") }
        // The old Android app wrote the zone of the phone into the payload of each dose, where nobody had recorded one. An upgrade leaves
        // the payload as it is, to the byte. Every other column is as Android's.
        #expect(doses.map { [$0[0], $0[2]] } == payloadsBefore)
        func withoutPayload(_ rows: [[String?]]) -> [[String?]] { rows.map { row in row.indices.filter { $0 != 2 }.map { row[$0] } } }
        #expect(withoutPayload(doses) == withoutPayload(textRows(expected.opt("doseRows"))))
        // Android's own tables, and those that versions 6 and 7 add to them.
        #expect(Set(master.filter { $0.first == "table" }.compactMap { $0[1] }) == Set(tableNames).union(
            ["pk_custom_behaviours", "pk_inventory_lots", "pk_programs", "pk_stack_recipes", "pk_undo"]))
        #expect(try await store.listStack().map(\.id) == (seedVersion > 0 ? ["caffeine"] : []))
    }
}

// MARK: Android-shaped archive -> Swift verify / restore -> Swift export -> verify

private struct ArchiveFixture {
    let zip: String
    let journalDigest: String
    let foodCut: String
    let prefsJson: String
    let linkLedgerSha: String

    init() throws {
        let a = try fixture("food_cut_golden.json").getJSONObject("archive")
        zip = biohackFixtures.appendingPathComponent(try a.getString("file")).path
        journalDigest = try a.getString("gooseDoseJournalSha256")
        foodCut = try a.getString("gooseJournalFoodSha256")
        prefsJson = try a.getString("goosePrefsJson")
        linkLedgerSha = try a.getString("linkLedgerSha256")
    }
}

private func text(_ path: String) throws -> String { try String(contentsOfFile: path, encoding: .utf8) }

@Test func androidArchiveVerifiesRestoresAndReExportsWithTheSameDigests() async throws {
    let fx = try ArchiveFixture()
    let mixed = try #require(try foodCases().first { $0.name == "mixed" })
    try await withScratch { dir in
        let pending = dir.path("staged")
        let extras = pending + "/" + NoopBakArchive.restoredExtrasName
        #expect(try NoopBakArchive.validate(archiveAt: fx.zip, into: pending, allowOversize: false))
        #expect(try Sha256.hex(fileAtPath: extras + "/goose_biohack.sqlite") == fx.journalDigest)
        #expect(try text(extras + "/goose_prefs.json") == fx.prefsJson)
        #expect(try Sha256.hex(fileAtPath: extras + "/noop_link_ledger.db") == fx.linkLedgerSha)
        #expect(!FileManager.default.fileExists(atPath: pending + "/noop-backup.sqlite"))  // only read for the food cut
        #expect(FileManager.default.fileExists(atPath: pending + "/manifest.json"))

        // The restored pair: the staged sidecars, and the core the archive's food cut was taken against.
        try FileManager.default.createDirectory(atPath: dir.path("core"), withIntermediateDirectories: true)
        let core = dir.path("core/noop-core.sqlite")
        try mixed.makeCore(core)
        let restored = dir.path("restored")
        try FileManager.default.copyItem(atPath: extras, toPath: restored)

        // The restored journal is a working store: the vault export of its doses verifies.
        let journalCopy = dir.path("journal-open.sqlite")
        try FileManager.default.copyItem(atPath: restored + "/goose_biohack.sqlite", toPath: journalCopy)
        let store = try SqliteBiohackStore(path: journalCopy, zone: .utc, clock: fixedClock)
        let vault = try await store.exportBackupJson(nowMs: 1)
        let summary = try await SqliteBiohackStore(path: nil, zone: .utc, clock: fixedClock).importBackupJson(vault)
        #expect(summary.doseCount == mixed.journalPayloads.count)

        // Swift export carrying the restored journal through: every digest and sidecar survives.
        let prefs = GooseBackupPrefsCodec.decode(try text(restored + "/goose_prefs.json"))
        let exportExtras = dir.path("export-extras")
        let digest = try NoopBakArchive.stageExportSidecars(journalImage: restored + "/goose_biohack.sqlite", coreDatabasePath: core,
                                                            prefs: prefs, linkLedgerPath: restored + "/noop_link_ledger.db", into: exportExtras)
        #expect(digest == fx.journalDigest)
        #expect(try text(exportExtras + "/goose_prefs.json") == fx.prefsJson)
        let swiftArchive = dir.path("swift.noopbak")
        try NoopBakArchive.writeArchive(coreDatabasePath: core, extrasDirectory: exportExtras, manifestJSON: Data(#"{"platform":"ios"}"#.utf8),
                                        settingsJSON: Data("{}".utf8), to: swiftArchive, scratchDirectory: dir.url.path)
        let check = dir.path("check")
        #expect(try NoopBakArchive.validate(archiveAt: swiftArchive, into: check, allowOversize: false, expectedDigest: fx.journalDigest))
        #expect(try Sha256.hex(fileAtPath: check + "/restored-extras/goose_biohack.sqlite") == fx.journalDigest)
        #expect(try Sha256.hex(fileAtPath: check + "/restored-extras/noop_link_ledger.db") == fx.linkLedgerSha)
        #expect(try text(check + "/restored-extras/goose_prefs.json") == fx.prefsJson)

        // Swift export from the live store: a fresh snapshot (new journal digest), the same food cut.
        let liveExtras = dir.path("live-extras")
        let liveDigest = try await NoopBakArchive.stageExportSidecars(journal: store, coreDatabasePath: core, prefs: prefs,
                                                                      linkLedgerPath: nil, into: liveExtras)
        #expect(liveDigest == (try Sha256.hex(fileAtPath: liveExtras + "/goose_biohack.sqlite")))
        #expect(GooseBackupPrefsCodec.digests(try text(liveExtras + "/goose_prefs.json")).foodCut == fx.foodCut)
        let liveArchive = dir.path("live.noopbak")
        try NoopBakArchive.writeArchive(coreDatabasePath: core, extrasDirectory: liveExtras, manifestJSON: Data("{}".utf8),
                                        settingsJSON: nil, to: liveArchive, scratchDirectory: dir.url.path)
        #expect(try NoopBakArchive.validate(archiveAt: liveArchive, into: dir.path("check-live"), allowOversize: false, expectedDigest: liveDigest))
    }
}

@Test func archiveFromDifferentSavesIsRefused() async throws {
    let fx = try ArchiveFixture()
    let cases = try foodCases()
    let other = try #require(cases.first { $0.name == "otherSave" })
    let mixed = try #require(cases.first { $0.name == "mixed" })
    try await withScratch { dir in
        #expect(try NoopBakArchive.validate(archiveAt: fx.zip, into: dir.path("first"), allowOversize: false))
        let journal = dir.path("first/restored-extras/goose_biohack.sqlite")
        try mixed.makeCore(dir.path("mixed-core.sqlite"))
        try other.makeCore(dir.path("other-core.sqlite"))
        let extras = dir.path("extras")
        _ = try NoopBakArchive.stageExportSidecars(journalImage: journal, coreDatabasePath: dir.path("mixed-core.sqlite"),
                                                   prefs: [:], linkLedgerPath: nil, into: extras)
        // The prefs advertise the mixed food cut, but the archive carries the other save's food log.
        try NoopBakArchive.writeArchive(coreDatabasePath: dir.path("other-core.sqlite"), extrasDirectory: extras, manifestJSON: Data("{}".utf8),
                                        settingsJSON: nil, to: dir.path("crossed.noopbak"), scratchDirectory: dir.url.path)
        #expect(throws: NoopBakArchive.ArchiveError.failed("The food and dose journal come from different saves.")) {
            try NoopBakArchive.validate(archiveAt: dir.path("crossed.noopbak"), into: dir.path("crossed"), allowOversize: false)
        }
        // The journal digest is checked too: a sidecar claiming another digest is refused.
        let wrong = extras + "/goose_prefs.json"
        try Data(try text(wrong).replacingOccurrences(of: fx.journalDigest, with: String(repeating: "0", count: 64)).utf8)
            .write(to: URL(fileURLWithPath: wrong))
        try NoopBakArchive.writeArchive(coreDatabasePath: dir.path("mixed-core.sqlite"), extrasDirectory: extras, manifestJSON: Data("{}".utf8),
                                        settingsJSON: nil, to: dir.path("digest.noopbak"), scratchDirectory: dir.url.path)
        #expect(throws: NoopBakArchive.ArchiveError.failed("Dose journal differs from its saved copy.")) {
            try NoopBakArchive.validate(archiveAt: dir.path("digest.noopbak"), into: dir.path("digest"), allowOversize: false)
        }
    }
}

@Test func archiveMembersAreCheckedByBasenameAndSize() async throws {
    try await withScratch { dir in
        func zip(_ name: String, _ entries: [(String, Data)]) throws -> String {
            let path = dir.path(name)
            let archive = try Archive(url: URL(fileURLWithPath: path), accessMode: .create)
            for (entry, data) in entries {
                try archive.addEntry(with: entry, type: .file, uncompressedSize: Int64(data.count), compressionMethod: .deflate) { position, size in
                    data.subdata(in: Int(position)..<Int(position) + size)
                }
            }
            return path
        }
        #expect(try NoopBakArchive.validate(archiveAt: try ArchiveFixture().zip, into: dir.path("ok"), allowOversize: false))
        let journal = try Data(contentsOf: URL(fileURLWithPath: dir.path("ok/restored-extras/goose_biohack.sqlite")))
        let duplicate = try zip("dup.zip", [("goose_biohack.sqlite", journal), ("backup/goose_biohack.sqlite", journal)])
        #expect(throws: NoopBakArchive.ArchiveError.failed("Duplicate backup member.")) {
            try NoopBakArchive.validate(archiveAt: duplicate, into: dir.path("dup"), allowOversize: false)
        }
        let nested = try zip("nested.zip", [("export/goose_biohack.sqlite", journal), ("export/x/unrelated.txt", Data("x".utf8))])
        #expect(try NoopBakArchive.validate(archiveAt: nested, into: dir.path("nested"), allowOversize: false))
        let big = try zip("big.zip", [("manifest.json", Data(repeating: 0x20, count: 1_048_577)), ("goose_biohack.sqlite", journal)])
        #expect(throws: NoopBakArchive.ArchiveError.oversize("manifest.json")) {
            try NoopBakArchive.validate(archiveAt: big, into: dir.path("big"), allowOversize: false)
        }
        // No journal and no claim: the core-only restore path.
        let coreOnly = try zip("core.zip", [("settings.json", Data("{}".utf8))])
        #expect(try NoopBakArchive.validate(archiveAt: coreOnly, into: dir.path("core"), allowOversize: false) == false)
        // A plain file is not an archive; with a recorded digest it is an incomplete backup.
        try Data("SQLite format 3\0".utf8).write(to: URL(fileURLWithPath: dir.path("plain.sqlite")))
        #expect(try NoopBakArchive.validate(archiveAt: dir.path("plain.sqlite"), into: dir.path("plain"), allowOversize: false) == false)
        #expect(throws: NoopBakArchive.ArchiveError.failed("The backup is incomplete.")) {
            try NoopBakArchive.validate(archiveAt: dir.path("plain.sqlite"), into: dir.path("plain"), allowOversize: false, expectedDigest: "x")
        }
    }
}

@Test func strictRestoreRejectsALateCorruptMemberAndUnsupportedSidecar() async throws {
    try await withScratch { dir in
        let good = try ArchiveFixture()
        let input = try Archive(url: URL(fileURLWithPath: good.zip), accessMode: .read)
        let root = URL(fileURLWithPath: dir.path("strict.zip"))
        do {
            let output = try Archive(url: root, accessMode: .create)
            for entry in input where entry.type == .file {
                var data = Data()
                _ = try input.extract(entry) { data.append($0) }
                let name = (entry.path as NSString).lastPathComponent
                try output.addEntry(with: name, type: .file, uncompressedSize: Int64(data.count),
                                    compressionMethod: .none) { position, size in
                    data.subdata(in: Int(position)..<Int(position) + size)
                }
            }
            let wal = Data([0])
            try output.addEntry(with: NoopBakArchive.coreEntry + "-wal", type: .file, uncompressedSize: Int64(wal.count)) { _, _ in wal }
        }
        // A raw WAL can change the meaning of an otherwise valid database image.
        #expect(throws: NoopBakArchive.ArchiveError.failed("Unsupported backup member.")) {
            try NoopBakArchive.validate(archiveAt: root.path, into: dir.path("strict"), allowOversize: false,
                                        requireCompletePair: true)
        }
        var bytes = try Data(contentsOf: root)
        let signatures = bytes.indices.dropLast(3).filter { bytes[$0..<($0 + 4)].elementsEqual([0x50, 0x4b, 0x01, 0x02]) }
        let last = try #require(signatures.last)
        bytes[last] = 0
        try bytes.write(to: root)
        let broken = try Archive(url: root, accessMode: .read)
        #expect(throws: NoopBakArchive.ArchiveError.failed("Incomplete ZIP directory.")) {
            try NoopBakArchive.checkedEntries(in: broken, at: root)
        }
    }
}

/// `CoreBackup.hasUnfinishedFoodWrite`: only a pending food sync, or a recovery row `PendingFoodWrite.blocksExport` holds,
/// keeps a journal image out of an export; read-only, so the staged bytes (and their digest) never change.
@Test func unfinishedFoodWritesHoldBackAnExportOfTheJournalImage() async throws {
    try await withScratch { dir in
        func image(_ rows: [(String, String)]) async throws -> String {
            let live = dir.path("live-\(UUID().uuidString).sqlite"), snap = dir.path("snap-\(UUID().uuidString).sqlite")
            let store = try SqliteBiohackStore(path: live, zone: .utc, clock: fixedClock, observesSuspensionNotifications: false)
            for (id, payload) in rows { try await store.saveRecovery(id, payload: payload) }
            #expect(try await store.snapshotTo(snap))
            try await store.close()
            return snap
        }
        let clean = try await image([("captureUndo-1", #"{"kind":"captureUndo","food":[]}"#),
                                     ("removal-1", #"{"kind":"foodRemoval","phase":"removed"}"#)])
        let before = try Sha256.hex(fileAtPath: clean)
        #expect(try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: clean) == false)
        #expect(try Sha256.hex(fileAtPath: clean) == before)
        #expect(try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: try await image([("food_sync_x", #"{"kind":"other"}"#)])))
        #expect(try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: try await image([("r", #"{"kind":"foodRemoval","phase":"pending"}"#)])))
        #expect(try NoopBakArchive.hasUnfinishedFoodWrite(journalAt: try await image([("u", #"{"kind":"captureUndo","food":["m"]}"#)])))
    }
}

/// A restore leaves the journal of the phone when the backup's has nothing that the user entered. What meals give is not that.
@Test func aJournalHasEntriesOnlyWhenTheUserEnteredSomething() async throws {
    try await withScratch { dir in
        func hasEntries(_ fill: (SqliteBiohackStore) async throws -> Void) async throws -> Bool {
            let live = dir.path("live-\(UUID().uuidString).sqlite"), snap = dir.path("snap-\(UUID().uuidString).sqlite")
            let store = try SqliteBiohackStore(path: live, zone: .utc, clock: fixedClock, observesSuspensionNotifications: false)
            try await fill(store)
            #expect(try await store.snapshotTo(snap))
            try await store.close()
            return try NoopBakArchive.hasEntries(journalAt: snap)
        }
        #expect(try await hasEntries { _ in } == false)
        #expect(try await hasEntries { try await $0.saveRecovery("removal-1", payload: "{}") } == false)
        let logged = try DoseEvent("dose", "caffeine", "Caffeine", 80, 1_772_323_200, 5)
        #expect(try await hasEntries { try await $0.logDose(logged) })
        var ofAMeal = logged
        ofAMeal.sourceKind = .foodLogEstimated
        ofAMeal.externalRefId = "food:meal:caffeine"
        #expect(try await hasEntries { try await $0.logDose(ofAMeal) } == false)
        #expect(try await hasEntries { store in
            try await store.logDose(ofAMeal)
            _ = try await store.deleteDose("dose")
        } == false)
        // Any other entry counts, and so does a row that cannot be read.
        #expect(try await hasEntries { store in
            try await store.writer.write { db in
                try db.execute(sql: "INSERT INTO \(BiohackSchema.tableTrials) (id, updatedAt, payload) VALUES ('t', 0, 'not JSON')")
            }
        })
    }
}

@Test func bloodworkAttachmentsAndAndroidCoreOnlyFallbackAreSupported() async throws {
    try await withScratch { dir in
        // 1. Paired archive with bloodwork PDF attachment validates cleanly under requireCompletePair: true and false.
        let fx = try ArchiveFixture()
        let mixed = try #require(try foodCases().first { $0.name == "mixed" })
        let fxPending = dir.path("fx-pending")
        #expect(try NoopBakArchive.validate(archiveAt: fx.zip, into: fxPending, allowOversize: false))
        let core = dir.path("core.sqlite")
        try mixed.makeCore(core)
        let extras = dir.path("export-extras")
        let prefs: [String: any Sendable] = ["a": true]
        let digest = try NoopBakArchive.stageExportSidecars(
            journalImage: fxPending + "/" + NoopBakArchive.restoredExtrasName + "/goose_biohack.sqlite",
            coreDatabasePath: core, prefs: prefs, linkLedgerPath: nil, into: extras)
        let pdfURL = URL(fileURLWithPath: dir.path("lab.pdf"))
        let pdfData = Data("%PDF-1.4\n%synthetic\n".utf8)
        try pdfData.write(to: pdfURL)

        let scratch1 = dir.path("scratch-1")
        try FileManager.default.createDirectory(atPath: scratch1, withIntermediateDirectories: true)
        let manifest = Data("{\"schemaVersion\":\(WhoopStoreInfo.schemaVersion),\"platform\":\"ios\",\"gooseDoseJournalSha256\":\"\(digest ?? "")\"}".utf8)
        let withPdf = dir.path("with-pdf.noopbak")
        try NoopBakArchive.writeArchive(
            coreDatabasePath: core, extrasDirectory: extras, manifestJSON: manifest,
            settingsJSON: Data("{}".utf8), to: withPdf, scratchDirectory: scratch1,
            bloodworkAttachments: ["lab.pdf": pdfURL])

        let restoreDir = dir.path("restore-pdf")
        #expect(try NoopBakArchive.validate(archiveAt: withPdf, into: restoreDir, allowOversize: false,
                                            expectedDigest: digest, requireCompletePair: true))
        let extractedPdf = URL(fileURLWithPath: restoreDir)
            .appendingPathComponent(NoopBakArchive.restoredExtrasName)
            .appendingPathComponent(NoopBakArchive.restoredBloodworkName)
            .appendingPathComponent("lab.pdf")
        #expect(try Data(contentsOf: extractedPdf) == pdfData)

        // 2. Android core-only archive (manifest schemaVersion != WhoopStoreInfo.schemaVersion, no journal) falls back cleanly.
        let androidCoreOnly = dir.path("android-core-only.noopbak")
        let androidArchive = try Archive(url: URL(fileURLWithPath: androidCoreOnly), accessMode: .create)
        let androidManifest = Data(#"{"schemaVersion":36,"platform":"android"}"#.utf8)
        let androidSettings = Data(#"{"units.skinTempDisplay":"absolute"}"#.utf8)
        for (entry, data) in [("manifest.json", androidManifest), ("settings.json", androidSettings),
                              (NoopBakArchive.coreEntry, Data("SQLite format 3\0".utf8))] {
            try androidArchive.addEntry(with: entry, type: .file, uncompressedSize: Int64(data.count)) { pos, sz in
                data.subdata(in: Int(pos)..<Int(pos) + sz)
            }
        }
        let androidOut = dir.path("android-out")
        #expect(try NoopBakArchive.validate(archiveAt: androidCoreOnly, into: androidOut, allowOversize: false,
                                            requireCompletePair: false) == false)
        #expect(FileManager.default.fileExists(atPath: androidOut + "/" + NoopBakArchive.restoredSettingsName))

        // 3. Corrupt EOCD fails even with requireCompletePair: false.
        var brokenBytes = try Data(contentsOf: URL(fileURLWithPath: androidCoreOnly))
        if let sig = brokenBytes.indices.dropLast(3).last(where: { brokenBytes[$0..<($0 + 4)].elementsEqual([0x50, 0x4b, 0x01, 0x02]) }) {
            brokenBytes[sig] = 0
        }
        let brokenPath = dir.path("broken-android.noopbak")
        try brokenBytes.write(to: URL(fileURLWithPath: brokenPath))
        #expect(throws: NoopBakArchive.ArchiveError.failed("Incomplete ZIP directory.")) {
            try NoopBakArchive.validate(archiveAt: brokenPath, into: dir.path("broken-out"), allowOversize: false,
                                        requireCompletePair: false)
        }
    }
}
