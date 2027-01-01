import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// An update moves no dose day of a program that exists (K041). The journal is one that the build before wrote, as text. The days
// it is held to are worked out from that build's own rule (`DoseDueSlots.slots` and `PkHorizonEngine.isCycleOnDay` of version 6)
// and not from this one: a mark is a day with a dose, a point is a day without.

private let perth = zone("Australia/Perth")

private func at(_ day: String, _ hour: Int64, _ minute: Int64 = 0) -> Int64 {
    perth.epochSec(ofLocalSeconds: PkLocalDate(iso: day)!.epochDay * 86_400 + hour * 3_600 + minute * 60)
}

/// The journal as the build before left it, with what `more` adds to it.
private func writeJournal(_ path: String, _ more: @escaping @Sendable (Database) throws -> Void = { _ in }) throws {
    let sql = try String(contentsOf: noopAndroidRoot.appendingPathComponent("Packages/GooseBiohack/Tests/Fixtures/journal-v6-sample.sql"), encoding: .utf8)
    let file = try DatabaseQueue(path: path)
    try file.write { db in
        try db.execute(sql: sql)
        try more(db)
    }
    try file.close()
}

private func openStore(_ path: String, _ phone: PkZone, at now: Int64) throws -> SqliteBiohackStore {
    try SqliteBiohackStore(path: path, zone: phone, clock: { now }, observesSuspensionNotifications: false)
}

/// The 60 days from `first`, and the minutes of the day the doses fall at.
private func days(_ schedule: DoseSchedule, from day: String, _ phone: PkZone) -> (days: String, minutes: Set<Int64>) {
    let first = PkLocalDate(iso: day)!
    let times = DoseDueSlots.times(of: schedule, from: first, to: first.plusDays(59), zone: phone), marked = Set(times.map(\.day))
    return ((Int64(0)..<60).map { marked.contains(first.plusDays($0)) ? "x" : "." }.joined(),
            Set(times.map { PkLocalDate.floorMod(phone.localSeconds(atEpoch: $0.atSec), 86_400) / 60 }))
}

@Test(arguments: ["Australia/Perth", "Europe/London", "America/New_York"])
func anUpdateMovesNoDoseDayOfTheSamplePerson(phone id: String) async throws {
    // The programs were made in Perth. The phone can be abroad on the day of the update.
    let phone = zone(id), now = at("2026-12-23", 9)
    let before: [String: (days: String, minutes: Set<Int64>)] = [
        "bpc_157": (".................xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..x", [21 * 60 + 30]),
        "creatine": ("............................................................", []),  // paused
        "melatonin_trial": (".......................................xxxxxxxxxxxxxxxxxxxxx", [22 * 60 + 30]),
        "morning_stack_magnesium_glycinate": (".........xxxxxx.xxxxxx.xxxxxx.xxxxxx.xxxxxx.xxxxxx.xxxxxx.xx", [7 * 60 + 30]),
        "morning_stack_rhodiola_rosea": (".........xxxxxx.xxxxxx.xxxxxx.xxxxxx.xxxxxx.xxxxxx.xxxxxx.xx", [7 * 60 + 30]),
        "semaglutide": ("x......x......x......x......x......x......x......x......x...", [21 * 60]),
    ]
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite")
        try writeJournal(path)
        let store = try openStore(path, phone, at: now)
        let schedules = try await store.listSchedules(), active = schedules.filter(\.active)
        #expect(Set(schedules.map(\.id)) == Set(before.keys))
        for schedule in schedules {
            let after = days(schedule, from: "2026-11-14", phone), was = try #require(before[schedule.id])
            #expect(after.days == was.days && after.minutes == was.minutes, "\(schedule.id): \(after)")
        }

        // Every dose and every skip of the past is still of its own day. These are all that were not taken.
        let first = PkLocalDate(iso: "2026-11-14")!, last = PkLocalDate(iso: "2026-12-22")!
        let doses = try await store.slotDoses(active, from: first, to: last, nowSec: now, zone: phone)
        let skipped = DoseDueSlots.skippedSlotKeys(try await store.listFoodSuppressions(), schedules: active, zone: phone)
        let past = DoseDueSlots.days(from: first, to: last, nowSec: now, zone: phone, schedules: active,
                                     doses: doses.map(DoseDueSlots.DoseEvidence.init), skippedSlotKeys: skipped)
        let without = past.filter { $0.doseId == nil }
        #expect(Set(without.filter { $0.result != .skipped }.map(\.slotKey)) == [
            "sched:bpc_157:2026-12-09", "sched:bpc_157:2026-12-12", "sched:bpc_157:2026-12-19", "sched:bpc_157:2026-12-22",
            "sched:morning_stack_magnesium_glycinate:2026-12-09", "sched:morning_stack_rhodiola_rosea:2026-12-09",
        ])
        #expect(Set(without.filter { $0.result == .skipped }.map(\.slotKey)) == [
            "sched:morning_stack_magnesium_glycinate:2026-12-14", "sched:morning_stack_rhodiola_rosea:2026-12-14",
        ])
    }
}

/// A program as the build before stored it, with the start on 8 January 2027.
private struct Old: Sendable {
    let id: String, hour: Int64, minute: Int64
    var target: Int?, every = 24.0, isCycle = false, cycleDay: String?
    /// From 7 January.
    let days: String

    func schedule() throws -> DoseSchedule {
        try DoseSchedule(id: id, compoundId: "magnesium_glycinate", startEpochSec: at("2027-01-08", hour, minute),
                         steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: every, durationDays: 28,
                                               targetLocalMin: target)],
                         cycleOnDays: isCycle ? 5 : nil, cycleOffDays: isCycle ? 2 : nil, cycleAnchorDayIso: cycleDay)
    }
}

private let old = [
    // The dose of the first day was over at the start. That day was day one of the cycle all the same, so 15 January has a dose.
    Old(id: "late", hour: 10, minute: 0, target: 570, isCycle: true, days: "..xxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxx"),
    Old(id: "late, no cycle", hour: 10, minute: 0, target: 570, days: "..xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"),
    // As the iPhone made a cycle with a dose at 01:00: its day one is the day before the first dose.
    Old(id: "night", hour: 1, minute: 0, isCycle: true, cycleDay: "2027-01-07",
        days: ".xxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxx"),
    Old(id: "night, no cycle", hour: 1, minute: 0, days: ".xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"),
    // With days between the doses the night belongs to the evening before.
    Old(id: "night, weekly", hour: 1, minute: 0, every: 168, days: "x......x......x......x......x......x......x......x......x..."),
    Old(id: "midnight, weekly", hour: 0, minute: 0, target: 480, every: 168, days: ".x......x......x......x......x......x......x......x......x.."),
    Old(id: "every second day", hour: 23, minute: 30, every: 48, days: ".x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x.x"),
]

@Test func anUpdateMovesNoDoseDayOfAProgramWithAnOddStart() async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite"), now = at("2027-01-20", 12)
        try writeJournal(path) { db in
            for program in old {
                let made = try program.schedule()
                try db.execute(sql: """
                    INSERT INTO pk_dose_schedules (id, compound_id, start_epoch_sec, active, route, formulation, payload,
                                                   cycle_on_days, cycle_off_days, cycle_anchor_day_iso)
                    VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?)
                    """, arguments: [made.id, made.compoundId, made.startEpochSec, made.route.rawValue, made.formulation.rawValue,
                                     try BiohackJsonCodec.encodeSchedule(made), made.cycleOnDays, made.cycleOffDays, made.cycleAnchorDayIso])
            }
        }
        func check(_ store: SqliteBiohackStore, _ when: String) async throws {
            let stored = try await store.listSchedules()
            for program in old {
                let after = days(try #require(stored.first { $0.id == program.id }), from: "2027-01-07", perth)
                #expect(after.days == program.days, "\(when), \(program.id): \(after.days)")
                #expect(after.minutes == [program.target.map { Int64($0) } ?? program.hour * 60 + program.minute], "\(when), \(program.id)")
            }
        }
        let store = try openStore(path, perth, at: now)
        try await check(store, "after the update")
        let settled = try await store.listSchedules()

        // A form that knows neither day saves the program again. It says no first day, so nobody knows it now either.
        for program in old { try await store.upsertSchedule(try program.schedule()) }
        try await check(store, "saved again")
        #expect(try await store.listSchedules() == settled)
        try store.closeAllConnections()
        #expect(try await openStore(path, perth, at: now + 86_400).listSchedules() == settled)
    }
}

/// Two programs as 0.2.1 stored them, one dose a day from 8 January 2027: at 01:00, and at 21:00 in New York, where it is the next
/// day in Perth by then. From 7 January.
private let fromVersion5 = (
    night: at("2027-01-08", 1), abroad: zone("America/New_York").epochSec(ofLocalSeconds: PkLocalDate(iso: "2027-01-08")!.epochDay * 86_400 + 21 * 3_600),
    days: ".xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
)

private func daily(_ id: String, from start: Int64) throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: "magnesium_glycinate", startEpochSec: start,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 90)])
}

/// The first days are written after the update, in a write of their own. When that one fails, on a full phone or while the widget holds
/// the file, no dose moves by a day. Nor does one when a later open has written them.
@Test func aFirstDayThatCouldNotBeWrittenMovesNoDoseDay() async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite"), now = at("2027-01-20", 12)
        let sql = try String(contentsOf: noopAndroidRoot.appendingPathComponent("Packages/GooseBiohack/Tests/Fixtures/journal-v5-sample.sql"), encoding: .utf8)
        let old = try DatabaseQueue(path: path)
        try await old.writeWithoutTransaction { db in
            try db.execute(sql: sql)
            for (id, start) in [("night", fromVersion5.night), ("abroad", fromVersion5.abroad)] {
                try db.execute(sql: """
                    INSERT INTO pk_dose_schedules (id, compound_id, start_epoch_sec, active, route, formulation, payload)
                    VALUES (?, 'magnesium_glycinate', ?, 1, 'ORAL', 'IMMEDIATE_RELEASE', ?)
                    """, arguments: [id, start, #"{"id":"\#(id)","compoundId":"magnesium_glycinate","startEpochSec":\#(start),"active":true,"route":"ORAL","formulation":"IMMEDIATE_RELEASE","steps":[{"stepIndex":0,"doseAmount":200,"doseUnit":"MG","intervalHours":24,"durationDays":90}]}"#])
            }
            // Only these doses say where the programs were made.
            for (id, first, offset) in [("night", fromVersion5.night, 8), ("abroad", fromVersion5.abroad, -5)] { for day in Int64(0)..<4 {
                let taken = try DoseEvent("d \(id) \(day)", "magnesium_glycinate", "Magnesium glycinate", 200, first + day * 86_400, 0, doseAmount: 200,
                                          doseUnit: .mg, scheduleId: id, utcOffsetSeconds: offset * 3_600)
                try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit, schedule_id) VALUES (?, ?, ?, 200, 'MG', ?)",
                               arguments: [taken.id, taken.takenAtEpochSec, try BiohackJsonCodec.encodeDose(taken), id])
            } }
            // The update adds columns to this table and writes no row of it. The first days are the only write that this stops.
            try db.execute(sql: "CREATE TRIGGER no_room BEFORE INSERT ON pk_dose_schedules BEGIN SELECT RAISE(ABORT, 'no room'); END")
        }
        try old.close()
        func written(_ store: SqliteBiohackStore) async throws -> Set<Bool> {
            // Not the sample's own two: they have fewer than four doses, so nobody knows their first day and it is never written.
            Set(try await store.writer.read { db in
                try String.fetchAll(db, sql: "SELECT payload FROM pk_dose_schedules WHERE id IN ('night', 'abroad')")
            }.map { $0.contains("startDayIso") })
        }

        let store = try openStore(path, perth, at: now)
        #expect(store.foundSchemaVersion == 5)
        #expect(try await written(store) == [false])
        #expect(store.programsWithoutFirstDay >= 2)
        let schedules = try await store.listSchedules()
        for id in ["night", "abroad"] {
            #expect(days(try #require(schedules.first { $0.id == id }), from: "2027-01-07", perth).days == fromVersion5.days, "\(id)")
        }
        #expect(try await store.readableSchedules().schedules == schedules)

        // There is room again, and the next open writes them. Nothing that was read before is another thing now.
        try await store.writer.write { db in try db.execute(sql: "DROP TRIGGER no_room") }
        try store.closeAllConnections()
        let later = try openStore(path, perth, at: now + 86_400)
        #expect(try await written(later) == [true])
        #expect(try await later.listSchedules() == schedules)

        // A program that is made now, with the same start, has its first dose in the night of the 7th.
        try await later.upsertSchedule(try daily("new", from: fromVersion5.night))
        #expect(try await later.listSchedules().first { $0.id == "new" }?.startDayIso == "2027-01-07")
        try later.closeAllConnections()
    }
}

/// A backup of an older build has no first day either, and no open comes after it is read.
@Test func aProgramFromAnOlderBackupHasItsOldDaysAtOnce() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: perth, clock: { at("2027-01-20", 12) }, observesSuspensionNotifications: false)
    let backup = try BiohackVaultCodec.exportVaultJson(
        nowMs: at("2027-01-19", 12) * 1_000, stack: [], doses: [], protocols: [], evidenceLedger: [], metabolicLogs: [], sailingSessions: [],
        biomarkerPanels: [], schedules: [try daily("night", from: fromVersion5.night)], customCompounds: [], compoundOverrides: [], doseNotes: [],
        foodSuppressions: [], presets: [], inventory: [], capturePayloads: [], rawDoses: [:], recoveries: [:])
    #expect(!backup.contains("startDayIso"))
    _ = try await store.importBackupJson(backup)
    let restored = try #require(try await store.listSchedules().first)
    #expect(days(restored, from: "2027-01-07", perth).days == fromVersion5.days)
}

/// Mixed in London at 23:30 on 3 January, for 28 days, and restored in Perth, where that moment is the 4th at 07:30. A file from before
/// version 7 has only the moments. The clock of the vial's own first dose says which day it was.
@Test func aVialOfAnOldFileKeepsTheDayItWasMixedOn() async throws {
    let london = PkZone.timeZone(TimeZone(identifier: "Europe/London")!), mixed = PkLocalDate(iso: "2027-01-03")!.atStartOfDay(london) + 23 * 3_600 + 1_800
    func vial(_ id: String) throws -> InventoryLot {
        try InventoryLot(id: id, compoundId: "bpc_157", label: id, mode: .vialReconstitution, initialAmount: 10, unitLabel: "mg", vialMg: 10, diluentMl: 2,
                         reconstitutedAtEpochSec: mixed, expiresAtEpochSec: mixed + 28 * 86_400)
    }
    func dose(_ id: String, after hours: Int64, from lot: String?, offset: Int) throws -> DoseEvent {
        try DoseEvent(id, "bpc_157", "BPC-157", 0.5, mixed + hours * 3_600, 4, route: .subcutaneous, utcOffsetSeconds: offset, lotId: lot)
    }
    func restored(_ doses: [DoseEvent]) async throws -> (days: [String: String?], said: String) {
        let store = try SqliteBiohackStore(path: nil, zone: perth, clock: { mixed + 5 * 86_400 }, observesSuspensionNotifications: false)
        let backup = try BiohackVaultCodec.exportVaultJson(
            nowMs: (mixed + 4 * 86_400) * 1_000, stack: [], doses: doses, protocols: [], evidenceLedger: [], metabolicLogs: [], sailingSessions: [],
            biomarkerPanels: [], schedules: [], customCompounds: [], compoundOverrides: [], doseNotes: [], foodSuppressions: [], presets: [], inventory: [],
            capturePayloads: [], rawDoses: [:], recoveries: [:], inventoryLots: [try vial("a"), try vial("b")])
        #expect(!backup.contains("lastDayIso"))
        let summary = try await store.importBackupJson(backup)
        let lots = try await store.listInventoryLots(compoundId: nil, activeOnly: false)
        return (Dictionary(uniqueKeysWithValues: lots.map { ($0.id, $0.lastDayIso) }), summary.said)
    }
    // Vial a was used in London and then in Perth. Vial b was never used, so the dose nearest its mixing says where that was.
    let inLondon = try dose("d1", after: 1, from: "a", offset: 0), inPerth = try dose("d2", after: 72, from: "a", offset: 28_800)
    let both = try await restored([inPerth, inLondon])
    #expect(both.days == ["a": "2027-01-31", "b": "2027-01-31"] && both.said.hasSuffix(". The last day of 2 vials is worked out, and can be off by one day"))
    // The vial's own dose goes before a nearer one of another vial, and without any dose it is the phone's day.
    let own = try await restored([try dose("near", after: 1, from: nil, offset: 0), inPerth])
    #expect(own.days == ["a": "2027-02-01", "b": "2027-01-31"])
    #expect(try await restored([]).days == ["a": "2027-02-01", "b": "2027-02-01"])
}

/// Mixed at 03:30 on 24 October, where the clock was that of UTC. The vial's dose of the 26th says so. London has that clock from the 25th on, and
/// a phone there gave the vial another last day than one in Perth.
@Test func oneFileGivesAVialTheSameLastDayOnEveryPhone() async throws {
    let mixed = PkLocalDate(iso: "2026-10-24")!.atStartOfDay(.utc) + 3 * 3_600 + 1_800
    let vial = try InventoryLot(id: "a", compoundId: "bpc_157", label: "a", mode: .vialReconstitution, initialAmount: 10, unitLabel: "mg", vialMg: 10, diluentMl: 2,
                                reconstitutedAtEpochSec: mixed, expiresAtEpochSec: mixed + 28 * 86_400)
    let dose = try DoseEvent("d", "bpc_157", "BPC-157", 0.5, mixed + 2 * 86_400, 4, route: .subcutaneous, utcOffsetSeconds: 0, lotId: "a")
    let backup = try BiohackVaultCodec.exportVaultJson(
        nowMs: (mixed + 4 * 86_400) * 1_000, stack: [], doses: [dose], protocols: [], evidenceLedger: [], metabolicLogs: [], sailingSessions: [],
        biomarkerPanels: [], schedules: [], customCompounds: [], compoundOverrides: [], doseNotes: [], foodSuppressions: [], presets: [], inventory: [],
        capturePayloads: [], rawDoses: [:], recoveries: [:], inventoryLots: [vial])
    for phone in [PkZone.utc, .timeZone(TimeZone(identifier: "Europe/London")!), perth] {
        let store = try SqliteBiohackStore(path: nil, zone: phone, clock: { mixed + 5 * 86_400 }, observesSuspensionNotifications: false)
        _ = try await store.importBackupJson(backup)
        #expect(try await store.getInventoryLot("a")?.lastDayIso == "2026-11-20")
    }
}

@Test func aProgramMadeNowCountsItsCycleFromItsFirstDose() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: perth, clock: { at("2027-01-08", 10) }, observesSuspensionNotifications: false)
    try await store.upsertSchedule(try old[0].schedule())
    let made = try #require(try await store.listSchedules().first)
    #expect(made.startDayIso == "2027-01-09")
    #expect(days(made, from: "2027-01-07", perth).days == "..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xxxxx..xx")
}
