import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// Tripwires on a real file. The first breaks when an Undo does not put back every row exactly as it was. The others break when
// the upgrade to version 7, from version 6 or from 5, loses a row or changes one it has no business with.

private let compound = "my_peptide"
private let now = fixedClock()
private let day: Int64 = 86_400

/// Every row of every table: the table, the row's key, and each column with the type and value it is stored with.
private typealias Journal = [String: [String: [String: String]]]

private func cell(_ value: some DatabaseValueConvertible) -> String { "\(value.databaseValue.storage)" }

private func journal(_ reader: any DatabaseReader, leavingOut skipped: Set<String> = []) async throws -> Journal {
    try await reader.read { db in
        var out: Journal = [:]
        let tables = try String.fetchAll(db, sql: "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")
        for table in tables where !skipped.contains(table) {
            let key = try String.fetchAll(db, sql: "SELECT name FROM pragma_table_info(?) WHERE pk > 0 ORDER BY pk", arguments: [table])
            var rows: [String: [String: String]] = [:]
            for row in try Row.fetchAll(db, sql: "SELECT * FROM \(table.quotedDatabaseIdentifier)") {
                var cells: [String: String] = [:]
                for (column, value) in row { cells[column] = cell(value) }
                rows[key.map { cells[$0] ?? "" }.joined(separator: "|")] = cells
            }
            out[table] = rows
        }
        return out
    }
}

// MARK: Undo

private func peptide(_ name: String) -> PkCompoundSpec {
    PkCompoundSpec(id: compound, name: name, category: .custom, defaultRoute: .subcutaneous, defaultFormulation: .immediateRelease,
                   unitFamily: .mass, defaultDose: DoseQuantity(0.25, .mg),
                   model: .bateman1Comp(.init(halfLifeHours: 4, timeToPeakHours: 0.5, bioavailability: 0.8)),
                   provenance: PkProvenance(sourceTier: .userCustom, citation: "Personal note", halfLifeRangeHours: 3...5),
                   qualitativeNotes: "")
}

private func injection(_ id: String, _ mg: Double, vial: String?) throws -> DoseEvent {
    try DoseEvent(id, compound, "My peptide", mg, now - day, 4, doseAmount: mg, doseUnit: .mg, route: .subcutaneous,
                  scheduleId: "s1", utcOffsetSeconds: 36_000, lotId: vial)
}

private func schedule(_ id: String, _ compoundId: String, program: String, amount: Double, route: Route) throws -> DoseSchedule {
    try DoseSchedule(id: id, compoundId: compoundId, startEpochSec: now - 10 * day,
                     steps: [0, 1].map { TitrationStep(stepIndex: $0, doseQuantity: DoseQuantity(amount * Double($0 + 1), .mg),
                                                       intervalHours: 24, durationDays: 7) },
                     route: route, programId: program)
}

private func recipe(_ name: String) throws -> StackRecipeRecord {
    try StackRecipeRecord(id: "recipe", name: name, items: [try StackRecipeItem(compoundId: compound, doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous)])
}

private func trial(_ state: ProtocolState) throws -> TrialRecord {
    TrialRecord(protocolSpec: try FrozenTrialProtocol(
        trialId: "trial", hypothesisId: "h", hypothesisStatement: "Raises HRV", competingHypothesis: "Placebo", compound: "magnesium",
        doseMg: 144, timingRule: "21:00", primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: now - 9 * day), state: state)
}

private func finding(_ rationale: String) -> EvidenceEntry {
    EvidenceEntry(evidenceId: "finding", trialId: "old", hypothesisId: "h", compound: "magnesium", doseMg: 144, primaryMetric: .hrvMs,
                  expectedDirection: .increase, verdict: .confirmed,
                  effect: BlockBootstrapResult(metric: .hrvMs, pointEstimate: 3.5, ciLower95: 0.4, ciUpper95: 6.1, baselineMeanResidual: -0.2,
                                               activeMeanResidual: 3.3, baselineCount: 14, activeCount: 14, blockLengthDays: 3,
                                               bootstrapIterations: 2_000, practicalThreshold: 3),
                  adherencePct: 92.5, confounderOverlapPct: 7.1, observedConfounders: [], washoutCleanDays: 7,
                  auditedAtEpochSec: now - 3 * day, rationale: rationale)
}

private func panel(_ value: Double) -> BiomarkerPanel {
    BiomarkerPanel(panelId: "panel", date: "2025-11-01", labName: "Lab", readings: [
        BiomarkerReading(markerKey: "ferritin", displayName: "Ferritin", value: value, unit: "ng/mL", date: "2025-11-01")])
}

private func mix(_ store: SqliteBiohackStore, at sec: Int64) async throws -> ReconstitutedVialResult {
    try await store.reconstituteAndActivateVial(try ReconstituteVialInput(
        compoundId: compound, label: "Blue cap", vialMg: 10, diluentMl: 2, targetDoseAmount: 0.25, targetDoseUnit: .mg, shelfLifeDays: 28,
        route: .subcutaneous, reconstitutedAtEpochSec: sec, deactivatePreviousLots: true))
}

// MARK: One row that cannot be read

/// One row of each kind is broken. The rest of its list is read, other saves go on, nothing is written over it, and it is counted.
@Test func oneRowThatCannotBeReadStopsNoListAndNoSave() async throws {
    try await withScratch { dir in
        let path = dir.path("broken.sqlite")
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        try await store.upsertCustomCompound(peptide("My peptide"))
        _ = try await mix(store, at: now - 5 * day)
        for (id, title) in [("solo", "Morning"), ("prog", "Evening")] {
            _ = try await store.saveProgramBundle(try ProgramRecord(id: id, title: title, kind: .titration, startDayIso: "2025-11-26"),
                                                  stackRecipe: id == "solo" ? try recipe("Evening stack") : nil,
                                                  schedules: [try schedule("s-\(id)", "caffeine", program: id, amount: 50, route: .oral)],
                                                  trial: id == "solo" ? try trial(.baselineGate) : nil)
        }
        try await store.saveEvidence(finding("CI excludes zero"))
        try await store.saveBiomarkerPanel(panel(85.5))
        try await store.saveCustomBehaviour(try CustomBehaviourRecord(id: "light", title: "Red light", prompt: "20 minutes?"))
        for date in ["2025-12-01", "2025-12-02"] { try await store.saveMetabolicLog(MetabolicDayLog(date: date, alcoholUnits: 1)) }
        #expect(try await store.leftOutRows() == 0)

        try await store.writer.write { db in
            for (table, id) in [("pk_custom_compounds", compound), ("pk_programs", "solo"), ("pk_dose_schedules", "s-solo"), ("trials", "trial"),
                                ("evidence_ledger", "finding"), ("biomarker_panels", "panel"), ("pk_custom_behaviours", "light"),
                                ("metabolic_logs", "2025-12-01")] {
                try db.execute(sql: "UPDATE \(table) SET payload = '{not json' WHERE id = ?", arguments: [id])
                #expect(db.changesCount == 1, "\(table)")
            }
            try db.execute(sql: "UPDATE pk_stack_recipes SET items_json = '['")
            try db.execute(sql: "UPDATE pk_presets SET unit = 'FURLONG'")
            try db.execute(sql: "INSERT INTO \(BiohackSchema.tableStack) (id, payload) VALUES ('creatine', '{not json')")
        }
        let before = try await journal(store.writer)

        #expect(try await store.listCustomCompounds().isEmpty)
        #expect(try await store.listPrograms(activeOnly: false).map(\.id) == ["prog"])
        #expect(try await store.listSchedules().map(\.id) == ["s-prog"])
        #expect(try await store.readableSchedules().unreadable == ["s-solo"])
        #expect(try await store.listTrials().isEmpty)
        #expect(try await store.listEvidence().isEmpty)
        #expect(try await store.listBiomarkerPanels().isEmpty)
        #expect(try await store.listCustomBehaviours(activeOnly: false).isEmpty)
        #expect(try await store.listMetabolicLogs().map(\.date) == ["2025-12-02"])
        #expect(try await store.listStackRecipes(activeOnly: false).isEmpty)
        #expect(try await store.listPresets(compoundId: nil).isEmpty)
        #expect(try await store.listStack().isEmpty)
        #expect(try await store.leftOutRows() == 11)
        #expect(try await store.exportVault(nowMs: 1).said.contains("11 entries that Goose cannot read are not in it."))
        let page = KeptJournals([], beside: path, leftOut: 11, zone: storeZone, nowMs: now * 1_000)
        #expect(page.title == "Dose journal" && page.rows.map(\.title) == ["11 entries that cannot be read"])

        // A save under the same id would take its place.
        let refused: [@Sendable () async throws -> Void] = [
            { try await store.upsertCustomCompound(peptide("Another")) },
            { try await store.saveMetabolicLog(MetabolicDayLog(date: "2025-12-01", alcoholUnits: 2)) },
            { try await store.saveBiomarkerPanel(panel(90)) },
            { try await store.upsertSchedule(try schedule("s-solo", "caffeine", program: "solo", amount: 100, route: .oral)) },
            { try await store.saveStackRecipe(try recipe("Late stack")) },
        ]
        for save in refused { await #expect(throws: PkInvalidArgument.self) { try await save() } }
        // No page shows it, so no tap deletes it.
        #expect(try await store.deleteProgram("solo") == false)
        #expect(try await store.deleteCustomCompound(compound) == false)
        #expect(try await store.deleteSchedule("s-solo") == false)
        #expect(try await journal(store.writer) == before)
        // The page of the questions saves its whole list, and this one was not on it.
        _ = try await store.replaceCustomBehaviours([try CustomBehaviourRecord(id: "walk", title: "Walk", prompt: "Did you walk?")])
        #expect(try await journal(store.writer)["pk_custom_behaviours"]?.count == 2)

        try await store.logDose(try makeDose("coffee"))
        try await store.saveMetabolicLog(MetabolicDayLog(date: "2025-12-03", alcoholUnits: 1))
        // A dose of a stack takes a row of its own beside the one that cannot be read.
        try await store.upsertStackCompound(StackCompound(id: "creatine", name: "Creatine", defaultDoseMg: 5_000, halfLifeHours: 3, timingLabel: ""))
        #expect(try await store.listStack().map(\.id) == ["creatine"])
        try await store.upsertSchedule(try schedule("s-prog", "caffeine", program: "prog", amount: 60, route: .oral))
        #expect(try await store.leftOutRows() == 11)
    }
}

/// The phone goes on after its vault was made. The vault takes back nothing of that, and an entry that cannot be read stays. On another phone
/// all of it is new, and a vial that is there already keeps its number.
@Test func aVaultAddsWhatIsNotHereAndChangesNothingThatIs() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    try await store.upsertCustomCompound(peptide("My peptide"))
    let vial = try await mix(store, at: now - 5 * day).lot
    for id in ["changed", "deleted", "same"] { try await store.logDose(try injection(id, 0.25, vial: vial.id)) }
    _ = try await store.saveProgramBundle(try ProgramRecord(id: "prog", title: "Evening", kind: .stack, startDayIso: "2025-11-26"), stackRecipe: nil,
                                          schedules: [try schedule("s1", compound, program: "prog", amount: 0.25, route: .subcutaneous),
                                                      try schedule("s2", "caffeine", program: "prog", amount: 100, route: .oral)], trial: nil)
    for date in ["2025-12-01", "2025-12-02"] { try await store.saveMetabolicLog(MetabolicDayLog(date: date, alcoholUnits: 1)) }
    let vault = try await store.exportVault(nowMs: now * 1_000).json
    #expect(try await store.importBackupJson(vault).said == "Everything in this vault is here already")

    // The vial gives 0.5 mg more to the one and gets 0.25 mg back from the other, so it does not end where it was.
    try await store.updateDose(try injection("changed", 0.75, vial: vial.id))
    #expect(try await store.deleteDose("deleted"))
    #expect(try await store.deleteSchedule("s2"))
    try await store.saveMetabolicLog(MetabolicDayLog(date: "2025-12-01", alcoholUnits: 3))
    try await store.writer.write { db in try db.execute(sql: "UPDATE metabolic_logs SET payload = '{not json' WHERE id = '2025-12-02'") }
    let before = try await journal(store.writer)
    let again = try await store.importBackupJson(vault)
    #expect(try await journal(store.writer) == before)  // and with it every Undo
    // The dose, the vial it was drawn from, the schedule and the two days.
    #expect(again.said == "Nothing of this vault was added. 5 entries are different on this phone and stay as they are. "
        + "1 dose that you deleted here stays deleted")

    let other = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    try await other.upsertCustomCompound(peptide("My peptide"))
    try await other.saveInventoryLot(try vial.with(remainingAmount: 9))
    #expect(try await other.importBackupJson(vault).addedDoses == 3)
    #expect(try await other.supplyNotes().vials == [vial.id: .mayBeOff])
    #expect(try await other.deleteDose("same"))
    #expect(try await other.getInventoryLot(vial.id)?.remainingAmount == 9)
}

@Test func aGooseThatCannotBeReadIsNotReplacedByANewOne() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    try await store.writeTwinState(.defaults)
    try await store.writer.write { db in try db.execute(sql: "UPDATE goose_twin_state SET payload_json = '{not json'") }
    await #expect(throws: PkInvalidArgument.self) { try await store.writeTwinState(.defaults) }
    #expect(try await store.readTwinStateJson() == "{not json")
}

@Test func undoPutsBackEveryRowAlsoAfterTheAppWasClosed() async throws {
    try await withScratch { dir in
        let path = dir.path("undo.sqlite")
        var store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        try await store.upsertCustomCompound(peptide("My peptide"))
        let mixed = try await mix(store, at: now - 5 * day)
        let vial = mixed.lot.id
        for id in ["d1", "d2"] { try await store.logDose(try injection(id, 0.25, vial: vial)) }
        try await store.insertDoseNote(try DoseSessionNote(id: "note", doseId: "d1", recordedAtEpochSec: now - day, intensity: 2, text: "fine"))
        let program = try ProgramRecord(id: "prog", title: "Evening", kind: .stack, startDayIso: "2025-11-26")
        let mine = try schedule("s1", compound, program: "prog", amount: 0.25, route: .subcutaneous)
        _ = try await store.saveProgramBundle(program, stackRecipe: try recipe("Evening stack"), schedules: [
            mine, try schedule("s2", "caffeine", program: "prog", amount: 100, route: .oral)], trial: try trial(.baselineGate))
        _ = try await store.saveProgramBundle(try ProgramRecord(id: "solo", title: "Morning", kind: .titration, startDayIso: "2025-11-26"),
                                              stackRecipe: nil, schedules: [try schedule("s3", "caffeine", program: "solo", amount: 50, route: .oral)],
                                              trial: nil)
        try await store.suppressExternalRef("sched:s1:2025-12-01")
        try await store.upsertCompoundOverride(try PkCompoundOverride(compoundId: "caffeine", overrideHalfLifeHours: 7.5, note: "slow", updatedAtEpochSec: 9))
        try await store.saveEvidence(finding("CI excludes zero"))
        try await store.saveBiomarkerPanel(panel(85.5))
        try await store.saveCustomBehaviour(try CustomBehaviourRecord(id: "light", title: "Red light", prompt: "20 minutes?"))
        try await store.saveMetabolicLog(MetabolicDayLog(date: "2025-12-01", alcoholUnits: 1))
        try await store.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "capsules", remainingAmount: 30))
        try await store.forgetUndo()

        let taps: [(String, @Sendable (SqliteBiohackStore) async throws -> Void)] = [
            ("delete a dose", { _ = try await $0.deleteDose("d1") }),
            ("change a dose", { try await $0.updateDose(try injection("d1", 1.5, vial: vial)) }),
            ("log a dose", { try await $0.logDose(try injection("d3", 0.5, vial: vial)) }),
            ("log a capsule", { try await $0.logDose(try injection("d5", 0.5, vial: nil)) }),
            ("delete a note", { _ = try await $0.deleteDoseNote("note") }),
            ("change a note", { try await $0.insertDoseNote(try DoseSessionNote(id: "note", doseId: "d1", recordedAtEpochSec: now, text: "sore")) }),
            ("delete a program", { _ = try await $0.deleteProgram("prog") }),
            ("delete one compound of a program", { _ = try await $0.deleteSchedule("s1") }),
            ("delete the last compound of a program", { _ = try await $0.deleteSchedule("s3") }),
            ("change a program", { store in
                var renamed = program
                renamed.title = "Night"
                _ = try await store.saveProgramBundle(renamed, stackRecipe: try recipe("Night stack"), schedules: [
                    try schedule("s1", compound, program: "prog", amount: 0.5, route: .subcutaneous)], trial: try trial(.activeStack))
            }),
            ("skip a dose", { try await $0.suppressExternalRef("sched:s1:2025-12-02") }),
            ("delete a compound", { _ = try await $0.deleteCustomCompound(compound) }),
            ("change a compound", { try await $0.upsertCustomCompound(peptide("Peptide two")) }),
            ("delete a vial", { _ = try await $0.deleteInventoryLot(vial) }),
            ("change a vial", { store in
                let saved = try #require(try await store.getInventoryLot(vial))
                try await store.saveInventoryLot(saved.named("Green cap"))
            }),
            ("mix the next vial", { _ = try await mix($0, at: now) }),
            ("delete a preset", { _ = try await $0.deletePreset(mixed.preset.id) }),
            ("change a preset", { store in
                try await store.upsertPreset(try PkPreset(id: mixed.preset.id, compoundId: compound, label: "Blue cap", mode: .vialReconstitution,
                                                          vialMg: 10, diluentMl: 3, defaultCountOrDose: 0.5, unit: .mg))
            }),
            ("delete the supply", { _ = try await $0.deleteInventory(compound) }),
            ("change the supply", { try await $0.upsertInventory(try PkInventoryItem(compoundId: compound, unitLabel: "capsules", remainingAmount: 3)) }),
            ("delete a recipe", { _ = try await $0.deleteStackRecipe("recipe") }),
            ("change a recipe", { try await $0.saveStackRecipe(try recipe("Late stack")) }),
            ("delete a half-life", { _ = try await $0.deleteCompoundOverride("caffeine") }),
            ("change a half-life", { try await $0.upsertCompoundOverride(try PkCompoundOverride(compoundId: "caffeine", overrideHalfLifeHours: 3)) }),
            ("delete a behaviour", { _ = try await $0.deleteCustomBehaviour("light") }),
            ("change the behaviours", { _ = try await $0.replaceCustomBehaviours([try CustomBehaviourRecord(id: "sauna", title: "Sauna", prompt: "How long?")]) }),
            ("change a trial", { try await $0.saveTrial(try trial(.washout)) }),
            ("change a finding", { try await $0.saveEvidence(finding("CI holds zero")) }),
            ("change a lab panel", { try await $0.saveBiomarkerPanel(panel(90)) }),
            ("change a day", { try await $0.saveMetabolicLog(MetabolicDayLog(date: "2025-12-01", alcoholUnits: 2)) }),
        ]

        // Undo gives neither a name of a vial nor the colour of a compound back, on purpose. Both are in the state table.
        let left: Set<String> = ["goose_twin_state"]
        let later = now * 1_000 + 60_000
        for (name, tap) in taps {
            let before = try await journal(store.writer, leavingOut: left)
            try await tap(store)
            let changed = try await journal(store.writer, leavingOut: left.union(["pk_undo"]))
            #expect(changed.contains { $0.value != before[$0.key] }, "\(name) changed nothing")
            try await store.close()
            store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)

            let operations = try await store.undoable(nowMs: later)
            #expect(operations.count == 1, "\(name)")
            let operation = try #require(operations.first, "\(name)")
            #expect(try await store.undo(operationId: operation.id, nowMs: later) == .done, "\(name)")
            let after = try await journal(store.writer, leavingOut: left)
            for (table, rows) in before { #expect(after[table] == rows, "\(name): \(table)") }
        }

        // A dose saved under a receipt has no copy. Its Undo leaves the receipt and the record that it was here, and no more.
        let receipts = left.union(["pk_intake_recovery", "pk_dose_captures", "pk_undo"])
        let before = try await journal(store.writer, leavingOut: receipts)
        let receipt = try await store.commitDoseWithReceipt(try injection("d4", 0.5, vial: vial), stackCaptureId: "cap", commitUtcMs: now * 1_000,
                                                              requestId: "cap")
        #expect(try await journal(store.writer, leavingOut: receipts) != before)
        #expect(try await store.undoable(nowMs: later).map(\.id) == [receipt.operationId])
        #expect(try await store.undo(operationId: receipt.operationId, nowMs: later) == .done)
        #expect(try await journal(store.writer, leavingOut: receipts) == before)

        // The 15 minutes end, and the vial stays deleted.
        #expect(try await store.deleteInventoryLot(vial))
        let gone = try #require(try await store.undoable(nowMs: later).first)
        #expect(try await store.undo(operationId: gone.id, nowMs: gone.endsAtMs) == .tooLate)
        #expect(try await store.getInventoryLot(vial)?.deletedAtEpochSec == now)
    }
}

@Test func loggedDoseUndoNamesDatePastAndBackdatedDosesAcrossReceiptsDirectLogsAndReopen() async throws {
    final class ClockBox: @unchecked Sendable {
        var now: Int64
        init(_ now: Int64) { self.now = now }
    }
    try await withScratch { dir in
        let path = dir.path("undo-logged-names.sqlite")
        let d0 = try #require(PkLocalDate(year: 2026, month: 12, day: 26))      // Sat 26 Dec
        let dMinus1 = d0.plusDays(-1)                                            // Fri 25 Dec
        let dMinus2 = d0.plusDays(-2)                                            // Thu 24 Dec
        func moment(_ day: PkLocalDate, _ hour: Int64, _ minute: Int64, _ second: Int64 = 0,
                    in zone: PkZone = storeZone) -> Int64 {
            zone.epochSec(ofLocalSeconds: day.epochDay * 86_400 + hour * 3_600 + minute * 60 + second)
        }
        func caffeine(_ id: String, _ mg: Double = 100, at sec: Int64, offset: Int? = 36_000) throws -> DoseEvent {
            try DoseEvent(id, "caffeine", "Caffeine", mg, sec, 5, doseAmount: mg, doseUnit: .mg, utcOffsetSeconds: offset)
        }

        let commitAt = moment(d0, 14, 30, 0)
        let commitMs = commitAt * 1_000
        let checkMs = commitMs + 120_000
        let clock = ClockBox(commitAt)
        var store = try SqliteBiohackStore(path: path, zone: storeZone, clock: { clock.now })
        try await store.upsertCustomCompound(peptide("My peptide"))
        try await store.forgetUndo()

        var seenIds = Set<String>()
        func newestDirect(_ label: String) async throws -> UndoableOperation {
            let fresh = try await store.undoable(nowMs: checkMs).filter { !seenIds.contains($0.id) }
            #expect(fresh.count == 1, "\(label)")
            let op = try #require(fresh.first, "\(label)")
            seenIds.insert(op.id)
            return op
        }
        func receiptOp(_ receipt: StackConfirmReceipt, _ label: String) async throws -> UndoableOperation {
            #expect(receipt.status == "COMMITTED", "\(label)")
            seenIds.insert(receipt.operationId)
            return try #require(try await store.undoable(nowMs: checkMs).first { $0.id == receipt.operationId }, "\(label)")
        }

        // 1. D-1 21:45 (past civil day) + typed journalQuantity + µg unit preservation across both paths.
        let recPast = try await receiptOp(
            try await store.commitDoseWithReceipt(try caffeine("rec-d1-2145", at: moment(dMinus1, 21, 45)),
                                                  stackCaptureId: "cap-d1-2145", commitUtcMs: commitMs, requestId: "req-d1-2145"),
            "rec-d1-2145")
        try await store.logDose(try caffeine("dir-d1-2145", at: moment(dMinus1, 21, 45)))
        let dirPast = try await newestDirect("dir-d1-2145")
        #expect(recPast.kind == "dose.logged" && recPast.name == "100 mg Caffeine at 21:45 on Fri 25 Dec")
        #expect(dirPast.kind == "dose.logged" && dirPast.name == "100 mg Caffeine at 21:45 on Fri 25 Dec")
        #expect(recPast.madeAtMs == commitMs && recPast.endsAtMs == commitMs + IntakeCommit.undoWindowMs)
        #expect(dirPast.madeAtMs == commitMs && dirPast.endsAtMs == commitMs + IntakeCommit.undoWindowMs)

        let cup = try JournalQuantity(amount: "1.5", unit: "cup")
        let recTyped = try await receiptOp(
            try await store.commitDoseWithReceipt(
                try DoseEvent("rec-typed", "coffee_brewed", "Coffee", 0, moment(dMinus1, 21, 45), 5,
                              doseUnknown: true, journalQuantity: cup, utcOffsetSeconds: 36_000),
                stackCaptureId: "cap-typed", commitUtcMs: commitMs, requestId: "req-typed"),
            "rec-typed")
        try await store.logDose(try DoseEvent("dir-typed", "coffee_brewed", "Coffee", 0, moment(dMinus1, 21, 45), 5,
                                              doseUnknown: true, journalQuantity: cup, utcOffsetSeconds: 36_000))
        let dirTyped = try await newestDirect("dir-typed")
        #expect(recTyped.name == "1.5 cup Coffee at 21:45 on Fri 25 Dec")
        #expect(dirTyped.name == "1.5 cup Coffee at 21:45 on Fri 25 Dec")

        let recMcg = try await receiptOp(
            try await store.commitDoseWithReceipt(
                try DoseEvent("rec-mcg", compound, "My peptide", 0.25, moment(dMinus2, 7, 5), 4,
                              doseAmount: 250, doseUnit: .mcg, route: .subcutaneous, utcOffsetSeconds: 36_000),
                stackCaptureId: "cap-mcg", commitUtcMs: commitMs, requestId: "req-mcg"),
            "rec-mcg")
        try await store.logDose(try DoseEvent("dir-mcg", compound, "My peptide", 0.25, moment(dMinus2, 7, 5), 4,
                                              doseAmount: 250, doseUnit: .mcg, route: .subcutaneous, utcOffsetSeconds: 36_000))
        let dirMcg = try await newestDirect("dir-mcg")
        #expect(recMcg.name == "250 µg My peptide at 07:05 on Thu 24 Dec")
        #expect(dirMcg.name == "250 µg My peptide at 07:05 on Thu 24 Dec")

        // 2. D0 00:00 (same civil day backdated — civil date Sat 26 Dec, never 04:00-shifted to Fri 25 Dec).
        let recMidnightToday = try await receiptOp(
            try await store.commitDoseWithReceipt(try caffeine("rec-d0-0000", at: moment(d0, 0, 0)),
                                                  stackCaptureId: "cap-d0-0000", commitUtcMs: commitMs, requestId: "req-d0-0000"),
            "rec-d0-0000")
        try await store.logDose(try caffeine("dir-d0-0000", at: moment(d0, 0, 0)))
        let dirMidnightToday = try await newestDirect("dir-d0-0000")
        #expect(recMidnightToday.name == "100 mg Caffeine at 00:00 on Sat 26 Dec")
        #expect(dirMidnightToday.name == "100 mg Caffeine at 00:00 on Sat 26 Dec")

        // 3. Equal-amount Caffeine doses on different days -> distinct IDs and distinct dated names + idempotent replay.
        let recThuReceipt = try await store.commitDoseWithReceipt(
            try caffeine("pair-rec-thu", at: moment(dMinus2, 8, 15)),
            stackCaptureId: "cap-pair-thu", commitUtcMs: commitMs, requestId: "req-pair-thu")
        let recThu = try await receiptOp(recThuReceipt, "pair-rec-thu")
        let replayThu = try await store.commitDoseWithReceipt(
            try caffeine("pair-rec-thu", at: moment(dMinus2, 8, 15)),
            stackCaptureId: "cap-pair-thu-2", commitUtcMs: commitMs + 5_000, requestId: "req-pair-thu")
        #expect(replayThu.operationId == recThu.id)

        let recFri = try await receiptOp(
            try await store.commitDoseWithReceipt(try caffeine("pair-rec-fri", at: moment(dMinus1, 8, 15)),
                                                  stackCaptureId: "cap-pair-fri", commitUtcMs: commitMs, requestId: "req-pair-fri"),
            "pair-rec-fri")
        #expect(recThu.id != recFri.id)
        #expect(recThu.name == "100 mg Caffeine at 08:15 on Thu 24 Dec")
        #expect(recFri.name == "100 mg Caffeine at 08:15 on Fri 25 Dec")

        try await store.logDose(try caffeine("pair-dir-thu", at: moment(dMinus2, 8, 15)))
        let dirThu = try await newestDirect("pair-dir-thu")
        #expect(try await store.logDoseReturningChanged(try caffeine("pair-dir-thu", at: moment(dMinus2, 8, 15))) == false)
        try await store.logDose(try caffeine("pair-dir-fri", at: moment(dMinus1, 8, 15)))
        let dirFri = try await newestDirect("pair-dir-fri")
        #expect(dirThu.id != dirFri.id)
        #expect(dirThu.name == "100 mg Caffeine at 08:15 on Thu 24 Dec")
        #expect(dirFri.name == "100 mg Caffeine at 08:15 on Fri 25 Dec")

        let oneStackRec = try await receiptOp(
            try await store.commitDoseStackWithReceipt([try caffeine("rec-single-stack", at: moment(dMinus2, 9, 10))],
                                                       stackCaptureId: "cap-single-stack", commitUtcMs: commitMs,
                                                       requestId: "req-single-stack"),
            "rec-single-stack")
        #expect(try await store.logDoseStack(try StackRecipe(name: "Solo stack", signature: "sig-solo"),
                                             [try caffeine("dir-single-stack", at: moment(dMinus2, 9, 5))]))
        let oneStackDir = try await newestDirect("dir-single-stack")
        #expect(oneStackRec.name == "100 mg Caffeine at 09:10 on Thu 24 Dec")
        #expect(oneStackDir.name == "100 mg Caffeine at 09:05 on Thu 24 Dec")

        // 4. Unchanged "Now" and exact 59 s vs 60 s boundaries on the same civil day.
        for (suffix, delta, expected) in [
            ("now", Int64(0), "100 mg Caffeine"),
            ("m59", Int64(-59), "100 mg Caffeine"),
            ("p59", Int64(59), "100 mg Caffeine"),
            ("m60", Int64(-60), "100 mg Caffeine at 14:29 on Sat 26 Dec"),
            ("p60", Int64(60), "100 mg Caffeine at 14:31 on Sat 26 Dec"),
        ] {
            let recOp = try await receiptOp(
                try await store.commitDoseWithReceipt(try caffeine("rec-\(suffix)", at: commitAt + delta),
                                                      stackCaptureId: "cap-\(suffix)", commitUtcMs: commitMs,
                                                      requestId: "req-\(suffix)"),
                "rec-\(suffix)")
            try await store.logDose(try caffeine("dir-\(suffix)", at: commitAt + delta))
            let dirOp = try await newestDirect("dir-\(suffix)")
            #expect(recOp.name == expected, "rec-\(suffix)")
            #expect(dirOp.name == expected, "dir-\(suffix)")
        }

        // 5. Confirmed scheduled takes (.taken), multi-dose stacks, and unrelated actions stay undated.
        _ = try await store.saveProgramBundle(
            try ProgramRecord(id: "prog-due", title: "Morning peptide", kind: .stack, startDayIso: dMinus1.description),
            stackRecipe: nil,
            schedules: [try DoseSchedule(id: "s-due", compoundId: compound, startEpochSec: moment(dMinus1, 8, 0),
                                         steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(0.25, .mg),
                                                               intervalHours: 24, durationDays: 7)],
                                         route: .subcutaneous, programId: "prog-due")],
            trial: nil)
        for op in try await store.undoable(nowMs: checkMs) { seenIds.insert(op.id) }

        let confirmed = try await receiptOp(
            try await store.confirmScheduledStackWithReceipts(
                [try ScheduledDoseConfirmation(
                    scheduleId: "s-due", slotKey: "sched:s-due:\(dMinus1)",
                    doseEvent: try DoseEvent("due-d1", compound, "My peptide", 0.25, moment(dMinus1, 8, 0), 4,
                                             doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, utcOffsetSeconds: 36_000))],
                commitUtcMs: commitMs, stackCaptureId: "cap-due", requestId: "req-due"),
            "due-d1")
        #expect(confirmed.kind == "dose.taken" && confirmed.name == "0.25 mg My peptide")

        let nightRecipe = try StackRecipe(name: "Night stack", signature: "sig-night")
        let multiRec = try await receiptOp(
            try await store.commitDoseStackWithReceipt(
                [try caffeine("rec-multi-1", at: moment(dMinus1, 20, 0)),
                 try DoseEvent("rec-multi-2", compound, "My peptide", 0.5, moment(dMinus1, 20, 0), 4,
                               doseAmount: 0.5, doseUnit: .mg, route: .subcutaneous, utcOffsetSeconds: 36_000)],
                stackCaptureId: "cap-multi", commitUtcMs: commitMs, requestId: "req-multi",
                groups: ["rec-multi-1": nightRecipe, "rec-multi-2": nightRecipe]),
            "rec-multi")
        #expect(multiRec.kind == "dose.logged" && multiRec.name == "Night stack" && multiRec.counts == ["doses": 2])

        #expect(try await store.logDoseStack(
            try StackRecipe(name: "Late stack", signature: "sig-late"),
            [try caffeine("dir-multi-1", at: moment(dMinus1, 20, 30)),
             try DoseEvent("dir-multi-2", compound, "My peptide", 0.5, moment(dMinus1, 20, 30), 4,
                           doseAmount: 0.5, doseUnit: .mg, route: .subcutaneous, utcOffsetSeconds: 36_000)]))
        let multiDir = try await newestDirect("dir-multi")
        #expect(multiDir.kind == "dose.logged" && multiDir.name == "Late stack" && multiDir.counts == ["doses": 2])

        try await store.insertDoseNote(try DoseSessionNote(id: "note-past", doseId: "dir-d1-2145",
                                                           recordedAtEpochSec: commitAt, text: "steady"))
        let noteOp = try await newestDirect("note-past")
        #expect(noteOp.kind == "note.added" && noteOp.name == "100 mg Caffeine")

        // 6. Store reopen within the 15-minute window preserves exact dated/undated names on both paths,
        //    and undoing one of the equal-amount pair removes only its own dose while its sibling survives.
        let beforeList = try await store.undoable(nowMs: checkMs)
        let beforeReopen = Dictionary(uniqueKeysWithValues: beforeList.map { ($0.id, $0) })
        #expect(beforeReopen.count == beforeList.count)
        try await store.close()
        store = try SqliteBiohackStore(path: path, zone: storeZone, clock: { clock.now })
        let afterList = try await store.undoable(nowMs: checkMs)
        let afterReopen = Dictionary(uniqueKeysWithValues: afterList.map { ($0.id, $0) })
        #expect(afterReopen == beforeReopen)

        #expect(try await store.undo(operationId: recThu.id, nowMs: checkMs) == .done)
        #expect(try await store.getDoseById("pair-rec-thu") == nil)
        #expect(try await store.getDoseById("pair-rec-fri")?.id == "pair-rec-fri")

        #expect(try await store.undo(operationId: dirFri.id, nowMs: checkMs) == .done)
        #expect(try await store.getDoseById("pair-dir-fri") == nil)
        #expect(try await store.getDoseById("pair-dir-thu")?.id == "pair-dir-thu")

        let expiredMs = commitMs + IntakeCommit.undoWindowMs
        #expect(try await store.undoable(nowMs: expiredMs).isEmpty)
        #expect(try await store.undo(operationId: recFri.id, nowMs: expiredMs) == .tooLate)
        #expect(try await store.undo(operationId: dirThu.id, nowMs: expiredMs) == .tooLate)
        try await store.close()
    }
}

@Test func loggedDoseUndoNamesDistinguishDenverOccurrencesAfterReopen() async throws {
    let midnightUTC = try #require(PkLocalDate(iso: "2026-11-01")).epochDay * 86_400
    let change = midnightUTC + 8 * 3_600, commit = midnightUTC + 19 * 3_600
    // Same explicit transition table as the Android undoList request.
    let zone = PkZone.transitions(initialOffsetSec: -21_600, [.init(epochSec: change, offsetSec: -25_200)])
    try await withScratch { dir in
        let path = dir.path("denver-undo.sqlite")
        var store = try SqliteBiohackStore(path: path, zone: zone, clock: { commit })
        var expected = [String: String]()
        for (name, moment, offset) in [("first", change - 1_800, -21_600), ("second", change + 1_800, -25_200)] {
            let dose = try DoseEvent(name, "caffeine", "Caffeine", 100, moment, 5, doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: offset)
            let receipt = try await store.commitDoseWithReceipt(dose, stackCaptureId: "cap-\(name)", commitUtcMs: commit * 1_000,
                                                                 requestId: "req-\(name)")
            expected[receipt.operationId] = "100 mg Caffeine at 01:30 (the \(name) time) on Sun 1 Nov"
            #expect(UndoOperation.loggedName(of: [dose], commitSec: moment + 59, zone: zone) == "100 mg Caffeine")
            #expect(UndoOperation.loggedName(of: [dose], act: .taken, commitSec: commit, zone: zone) == "100 mg Caffeine")
            #expect(UndoOperation.loggedName(of: [dose], commitSec: commit, zone: .utc) == "100 mg Caffeine at 01:30 on Sun 1 Nov")
        }
        try await store.close()
        store = try SqliteBiohackStore(path: path, zone: zone, clock: { commit })
        let operations = try await store.undoable(nowMs: commit * 1_000 + 1)
        #expect(operations.count == 2 && expected.count == 2)
        for operation in operations {
            #expect(operation.name == expected[operation.id])
            #expect(operation.endsAtMs == commit * 1_000 + IntakeCommit.undoWindowMs)
        }
        try await store.close()
    }
}

@Test func loggedDoseUndoNamesRespectCivilMidnightAndRecordedTimeZoneOffsets() async throws {
    final class ClockBox: @unchecked Sendable {
        var now: Int64
        init(_ now: Int64) { self.now = now }
    }
    try await withScratch { dir in
        let d0 = try #require(PkLocalDate(year: 2026, month: 12, day: 26))      // Sat 26 Dec
        let dMinus1 = d0.plusDays(-1)                                            // Fri 25 Dec
        let farPast = try #require(PkLocalDate(year: 2026, month: 1, day: 15))   // Thu 15 Jan 2026 (> 183 days before d0)
        func moment(_ day: PkLocalDate, _ hour: Int64, _ minute: Int64, _ second: Int64 = 0,
                    in zone: PkZone) -> Int64 {
            zone.epochSec(ofLocalSeconds: day.epochDay * 86_400 + hour * 3_600 + minute * 60 + second)
        }

        // 1. Civil midnight boundary: 23:59:30 D-1 committed at 00:00:10 D0 (40 s apart, < 60 s, across civil midnight).
        let midnightPath = dir.path("undo-midnight.sqlite")
        let midnightCommit = moment(d0, 0, 0, 10, in: .utc)
        let midnightClock = ClockBox(midnightCommit)
        var midnightStore = try SqliteBiohackStore(path: midnightPath, zone: .utc, clock: { midnightClock.now })
        let justBeforeMidnight = moment(dMinus1, 23, 59, 30, in: .utc)
        let midnightRec = try await midnightStore.commitDoseWithReceipt(
            try DoseEvent("mid-rec", "caffeine", "Caffeine", 100, justBeforeMidnight, 5,
                          doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: 0),
            stackCaptureId: "cap-mid", commitUtcMs: midnightCommit * 1_000, requestId: "req-mid")
        try await midnightStore.logDose(
            try DoseEvent("mid-dir", "caffeine", "Caffeine", 100, justBeforeMidnight, 5,
                          doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: 0))

        let midnightCheckMs = midnightCommit * 1_000 + 5_000
        let midnightBefore = try await midnightStore.undoable(nowMs: midnightCheckMs)
        #expect(midnightBefore.count == 2)
        #expect(midnightBefore.allSatisfy { $0.name == "100 mg Caffeine at 23:59 on Fri 25 Dec" })
        try await midnightStore.close()
        midnightStore = try SqliteBiohackStore(path: midnightPath, zone: .utc, clock: { midnightClock.now })
        let midnightAfter = try await midnightStore.undoable(nowMs: midnightCheckMs)
        #expect(Set(midnightAfter) == Set(midnightBefore))
        #expect(midnightAfter.contains { $0.id == midnightRec.operationId && $0.name == "100 mg Caffeine at 23:59 on Fri 25 Dec" })
        try await midnightStore.close()

        // 2. Mismatched recorded utcOffsetSeconds (+09:00 Tokyo) while injected store zone is .utc:
        //    (a) 2026-12-26 23:45:00 UTC == 2026-12-27 08:45:00 +09:00 (0 s delta, different civil day across zones).
        //    (b) 2026-12-26 12:30:00 UTC == 2026-12-26 21:30:00 +09:00 (same civil day, time formatted in +09:00).
        let tokyoPath = dir.path("undo-tokyo.sqlite")
        let crossZoneCommit = moment(d0, 23, 45, 0, in: .utc)
        let tokyoClock = ClockBox(crossZoneCommit)
        var utcStore = try SqliteBiohackStore(path: tokyoPath, zone: .utc, clock: { tokyoClock.now })
        let tokyoOffset = 9 * 3_600
        let crossDayRec = try await utcStore.commitDoseWithReceipt(
            try DoseEvent("tz-day-rec", "caffeine", "Caffeine", 100, crossZoneCommit, 5,
                          doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: tokyoOffset),
            stackCaptureId: "cap-tz-day", commitUtcMs: crossZoneCommit * 1_000, requestId: "req-tz-day")
        try await utcStore.logDose(
            try DoseEvent("tz-day-dir", "caffeine", "Caffeine", 100, crossZoneCommit, 5,
                          doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: tokyoOffset))

        let takenInTokyo = moment(d0, 12, 30, 0, in: .utc)
        let tokyoTimeRec = try await utcStore.commitDoseWithReceipt(
            try DoseEvent("tz-time-rec", "caffeine", "Caffeine", 100, takenInTokyo, 5,
                          doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: tokyoOffset),
            stackCaptureId: "cap-tz-time", commitUtcMs: crossZoneCommit * 1_000, requestId: "req-tz-time")
        try await utcStore.logDose(
            try DoseEvent("tz-time-dir", "caffeine", "Caffeine", 100, takenInTokyo, 5,
                          doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: tokyoOffset))

        let tokyoCheckMs = crossZoneCommit * 1_000 + 5_000
        try await utcStore.close()
        utcStore = try SqliteBiohackStore(path: tokyoPath, zone: .utc, clock: { tokyoClock.now })
        let tokyoOps = try await utcStore.undoable(nowMs: tokyoCheckMs)
        #expect(tokyoOps.count == 4)
        #expect(tokyoOps.filter { $0.name == "100 mg Caffeine at 08:45 on Sun 27 Dec" }.count == 2)
        #expect(tokyoOps.filter { $0.name == "100 mg Caffeine at 21:30 on Sat 26 Dec" }.count == 2)
        #expect(tokyoOps.first { $0.id == crossDayRec.operationId }?.name == "100 mg Caffeine at 08:45 on Sun 27 Dec")
        #expect(tokyoOps.first { $0.id == tokyoTimeRec.operationId }?.name == "100 mg Caffeine at 21:30 on Sat 26 Dec")
        try await utcStore.close()

        // 3. Missing and out-of-range utcOffsetSeconds fall back to injected zone; >183-day difference appends year.
        let fallbackPath = dir.path("undo-fallback.sqlite")
        let fallbackCommit = moment(d0, 14, 30, 0, in: storeZone)
        let fallbackClock = ClockBox(fallbackCommit)
        let brisbane = PkZone.identifier("Australia/Brisbane") ?? storeZone
        var fallbackStore = try SqliteBiohackStore(path: fallbackPath, zone: brisbane, clock: { fallbackClock.now })
        let pastAt2145 = moment(dMinus1, 21, 45, 0, in: brisbane)
        let legacyDose = try DoseEvent("legacy-rec", "caffeine", "Caffeine", 100, pastAt2145, 5,
                                       doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: nil)
        let legacyRec = try await fallbackStore.commitDoseWithReceipt(
            legacyDose, stackCaptureId: "cap-legacy", commitUtcMs: fallbackCommit * 1_000, requestId: "req-legacy")
        // Strip utcOffsetSeconds from the stored payload to simulate a pre-v6 row with no recorded offset on disk.
        var storedLegacy = try #require(try await fallbackStore.getDoseById("legacy-rec"))
        storedLegacy.utcOffsetSeconds = nil
        let strippedJson = try BiohackJsonCodec.encodeDose(storedLegacy)
        try await fallbackStore.writer.write { db in
            try db.execute(sql: "UPDATE dose_logs SET payload = ? WHERE id = 'legacy-rec'", arguments: [strippedJson])
        }
        let farRec = try await fallbackStore.commitDoseWithReceipt(
            try DoseEvent("far-rec", "caffeine", "Caffeine", 100, moment(farPast, 21, 45, 0, in: brisbane), 5,
                          doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: 36_000),
            stackCaptureId: "cap-far", commitUtcMs: fallbackCommit * 1_000, requestId: "req-far")

        try await fallbackStore.close()
        fallbackStore = try SqliteBiohackStore(path: fallbackPath, zone: brisbane, clock: { fallbackClock.now })
        #expect(try await fallbackStore.getDoseById("legacy-rec")?.utcOffsetSeconds == nil)
        let fallbackOps = try await fallbackStore.undoable(nowMs: fallbackCommit * 1_000 + 5_000)
        #expect(fallbackOps.first { $0.id == legacyRec.operationId }?.name == "100 mg Caffeine at 21:45 on Fri 25 Dec")
        #expect(fallbackOps.first { $0.id == farRec.operationId }?.name == "100 mg Caffeine at 21:45 on Thu 15 Jan 2026")
        try await fallbackStore.close()

        var outOfRange = try DoseEvent("bad-off", "caffeine", "Caffeine", 100, pastAt2145, 5,
                                       doseAmount: 100, doseUnit: .mg, utcOffsetSeconds: 0)
        outOfRange.utcOffsetSeconds = 99_999
        #expect(outOfRange.clockOffsetSec == nil)
        #expect(UndoOperation.loggedName(of: [outOfRange], act: .logged, commitSec: fallbackCommit, zone: brisbane)
                == "100 mg Caffeine at 21:45 on Fri 25 Dec")
        outOfRange.utcOffsetSeconds = -99_999
        #expect(UndoOperation.loggedName(of: [outOfRange], act: .logged, commitSec: fallbackCommit, zone: brisbane)
                == "100 mg Caffeine at 21:45 on Fri 25 Dec")
    }
}

// MARK: The upgrade

/// 20 November 2025, 11:00 at +10:00, and a week later.
private let firstMix: Int64 = 1_763_600_400
private let secondMix: Int64 = firstMix + 7 * day

/// The vials of the file below, by the order they were mixed in.
private let closedVial = "lot:semaglutide_sc:1763600400:0a1b2c3d"
private let namedVial = "lot:my_peptide:1763600400:1b2c3d4e"
private let openVial = "lot:semaglutide_sc:1764205200:2c3d4e5f"
private let iPhoneVial = "lot:tirzepatide_sc:1764291600:3d4e5f60"

/// A journal as version 6 left it on an Android phone that had version 5 before. It holds two vials that Goose named alike, the
/// first closed by mixing the second; a vial the user named; one from an iPhone's backup; an edited dose; a deleted dose with
/// its note; and a program of three schedules with a skip. Every row is one that a version 6 app wrote: the amounts add up, and
/// each code comes from the type it is a code of.
private func makeVersion6File(_ path: String) throws {
    try makeLegacyFile(path, version: 5)
    let file = try DatabaseQueue(path: path)
    try file.write { db in
        /// A column that is not named was NULL in the app's own statement, or had the default it has here.
        func insert(_ table: String, _ row: [String: (any DatabaseValueConvertible)?]) throws {
            let columns = row.keys.sorted()
            try db.execute(sql: "INSERT INTO \(table) (\(columns.joined(separator: ", "))) VALUES (\(columns.map { _ in "?" }.joined(separator: ", ")))",
                           arguments: StatementArguments(columns.map { row[$0] ?? nil }))
        }
        try db.execute(sql: "DELETE FROM dose_logs WHERE id = 'broken'")  // no app wrote that one
        try BiohackSchema.upgradeV5ToV6(db)
        try BiohackSchema.ensureTwinStateTable(db)
        // Every open of version 6 did this to the doses of a version 5 file.
        for row in try Row.fetchAll(db, sql: "SELECT id, takenAt, payload FROM dose_logs") {
            var payload = try OrgJson.parseObject(SqlCell.text(row, 2) ?? "")
            if payload.has("utcOffsetSeconds") { continue }
            payload.put("utcOffsetSeconds", storeZone.offsetSec(atEpoch: SqlCell.int64(row, 1)))
            try db.execute(sql: "UPDATE dose_logs SET payload = ? WHERE id = ?", arguments: [try payload.toString(), SqlCell.text(row, 0)])
        }

        // Mixing a vial wrote the vial, its preset and the counter of the compound's open vials.
        func vial(_ id: String, _ compoundId: String, _ label: String, mg: Double, mixed: Int64, left: Double, updated: Int64,
                  isOpen: Bool = true) throws -> InventoryLot {
            try InventoryLot(id: id, compoundId: compoundId, presetId: "preset\(id.dropFirst(3))", label: label, mode: .vialReconstitution,
                             initialAmount: mg, remainingAmount: left, lowThreshold: 0.75, unitLabel: "mg", vialMg: mg, diluentMl: 2,
                             reconstitutedAtEpochSec: mixed, expiresAtEpochSec: mixed + 28 * day, isActiveDraw: isOpen, updatedAtEpochSec: updated)
        }
        func counter(_ left: Double, mixed: Int64) throws -> PkInventoryItem {
            try PkInventoryItem(compoundId: "semaglutide_sc", unitLabel: "mg", remainingAmount: left, lowThreshold: 0.75, updatedAtEpochSec: mixed)
        }
        let name = "Semaglutide 0.25mg · 10 units"
        let firstDose = firstMix + 3_600, editedDose = secondMix + 3_600, deletedDose = secondMix + 7_200, deletedAt = secondMix + 7_500
        let vials = [
            try vial(closedVial, "semaglutide_sc", name, mg: 5, mixed: firstMix, left: 4.75, updated: firstDose, isOpen: false),
            try vial(namedVial, compound, "Blue cap", mg: 5, mixed: firstMix, left: 5, updated: firstMix),
            try vial(openVial, "semaglutide_sc", name, mg: 5, mixed: secondMix, left: 4.5, updated: deletedAt),
            try vial(iPhoneVial, "tirzepatide_sc", "Tirzepatide (SC Weekly) 10.0 mg vial", mg: 10, mixed: secondMix + day, left: 10, updated: secondMix + day),
        ]
        for vial in vials {
            let mixed = vial.reconstitutedAtEpochSec
            try insert("pk_inventory_lots", [
                "id": vial.id, "compound_id": vial.compoundId, "preset_id": vial.presetId, "label": vial.label, "mode": vial.mode.rawValue,
                "initial_amount": vial.initialAmount, "remaining_amount": vial.remainingAmount, "low_threshold": vial.lowThreshold,
                "unit_label": vial.unitLabel, "vial_mg": vial.vialMg, "diluent_ml": vial.diluentMl, "reconstituted_at_sec": mixed,
                "expires_at_sec": vial.expiresAtEpochSec, "is_active_draw": vial.isActiveDraw ? 1 : 0, "updated_at": vial.updatedAtEpochSec,
            ])
            try insert("pk_presets", [
                "id": vial.presetId, "compound_id": vial.compoundId, "label": vial.label, "mode": vial.mode.rawValue, "unit_strength_mg": 0.25,
                "vial_mg": vial.vialMg, "diluent_ml": vial.diluentMl, "default_count_or_dose": 0.25, "unit": DoseUnit.mg.rawValue,
                "created_at": mixed, "route": Route.subcutaneous.rawValue, "formulation": Formulation.immediateRelease.rawValue,
                "reconstituted_at_epoch_sec": mixed, "expires_at_epoch_sec": vial.expiresAtEpochSec,
                "concentration_mg_per_ml": vial.initialAmount / 2, "active_vial_id": vial.id,
            ])
            guard vial.isActiveDraw else { continue }
            try insert("pk_inventory", ["compound_id": vial.compoundId, "unit_label": "mg", "remaining_amount": vial.remainingAmount,
                                        "low_threshold": vial.lowThreshold, "updated_at": mixed])
        }
        let own = peptide("My peptide")
        try insert("pk_custom_compounds", ["id": own.id, "name": own.name, "category": own.category.rawValue, "unit_family": own.unitFamily.rawValue,
                                           "payload": try BiohackJsonCodec.encodeCustomCompound(own)])

        // Three doses of 0.25 mg typed by hand: one from the first vial, one changed to 0.5 mg since, and one deleted.
        func dose(_ id: String, _ mg: Double, at sec: Int64, from vial: String, note: String = "") throws -> DoseEvent {
            try DoseEvent(id, "semaglutide_sc", "Semaglutide (SC Weekly)", mg, sec, 168, doseAmount: mg, doseUnit: .mg, route: .subcutaneous,
                          note: note, utcOffsetSeconds: 36_000, lotId: vial)
        }
        let first = try dose("first", 0.25, at: firstDose, from: closedVial)
        let edited = try dose("edited", 0.5, at: editedDose, from: openVial, note: "was 0.25")
        for dose in [first, edited] {
            try insert("dose_logs", [
                "id": dose.id, "takenAt": dose.takenAtEpochSec, "payload": try BiohackJsonCodec.encodeDose(dose), "dose_amount": dose.doseAmount,
                "dose_unit": dose.doseUnit.rawValue, "route": dose.route.rawValue, "formulation": dose.formulation.rawValue,
                "fed_state": dose.fedState.rawValue, "note": dose.note, "source_kind": dose.sourceKind.rawValue, "compound_id": dose.compoundId,
                "lot_id": dose.lotId,
            ])
        }
        let deleted = try dose("deleted", 0.25, at: deletedDose, from: openVial)
        let note = try DoseSessionNote(id: "gone", doseId: "deleted", recordedAtEpochSec: deletedDose + 60, text: "sore")
        for record in [
            try DoseCaptureRecord(original: first, stockBefore: try counter(5, mixed: firstMix), applied: 0.25, lotId: closedVial,
                                  lotBefore: try vial(closedVial, "semaglutide_sc", name, mg: 5, mixed: firstMix, left: 5, updated: firstMix), lotApplied: 0.25),
            try DoseCaptureRecord(original: try dose("edited", 0.25, at: editedDose, from: openVial), stockBefore: try counter(5, mixed: secondMix),
                                  applied: 0.5, lotId: openVial,
                                  lotBefore: try vial(openVial, "semaglutide_sc", name, mg: 5, mixed: secondMix, left: 5, updated: editedDose), lotApplied: 0.5),
            try DoseCaptureRecord(original: deleted, stockBefore: try counter(4.5, mixed: secondMix), applied: 0.25, retirement: "undo-1",
                                  deletedDose: deleted, deletedNotes: [note], deletedRaw: try BiohackJsonCodec.encodeDose(deleted), lotId: openVial,
                                  lotBefore: try vial(openVial, "semaglutide_sc", name, mg: 5, mixed: secondMix, left: 4.5, updated: editedDose), lotApplied: 0.25),
        ] {
            try insert("pk_dose_captures", ["id": record.original.id, "compound_id": "semaglutide_sc", "payload": try record.json().toString(), "lot_id": record.lotId])
        }

        let program = try ProgramRecord(id: "prog", title: "Evening", kind: .stack, startDayIso: "2025-11-20", timezoneId: "Australia/Brisbane",
                                        createdAtEpochSec: firstMix, updatedAtEpochSec: firstMix)
        try insert("pk_programs", ["id": program.id, "title": program.title, "program_kind": program.kind.rawValue, "start_day_iso": program.startDayIso,
                                   "timezone_id": program.timezoneId, "payload": try BiohackJsonCodec.encodeProgram(program),
                                   "created_at": firstMix, "updated_at": firstMix])
        func scheduled(_ id: String, _ compoundId: String, _ amounts: [Double], every hours: Double, _ route: Route) throws -> DoseSchedule {
            try DoseSchedule(id: id, compoundId: compoundId, startEpochSec: firstMix, steps: amounts.enumerated().map {
                TitrationStep(stepIndex: $0.offset, doseQuantity: DoseQuantity($0.element, .mg), intervalHours: hours, durationDays: 28)
            }, route: route, programId: program.id)
        }
        for plan in [try scheduled("s1", "semaglutide_sc", [0.25, 0.5], every: 168, .subcutaneous), try scheduled("s2", "caffeine", [100], every: 24, .oral),
                     try scheduled("s3", compound, [0.25], every: 24, .subcutaneous)] {
            try insert("pk_dose_schedules", ["id": plan.id, "compound_id": plan.compoundId, "start_epoch_sec": plan.startEpochSec, "active": 1,
                                             "route": plan.route.rawValue, "formulation": plan.formulation.rawValue, "program_id": plan.programId,
                                             "payload": try BiohackJsonCodec.encodeSchedule(plan)])
            for step in plan.steps {
                try insert("pk_schedule_steps", ["schedule_id": plan.id, "step_index": step.stepIndex, "dose_amount": step.doseQuantity.amount,
                                                 "dose_unit": step.doseQuantity.unit.rawValue, "interval_hours": step.intervalHours,
                                                 "duration_days": step.durationDays])
            }
        }
        // Android's reason for a skip. The iPhone's is `slot_skipped`.
        try insert("pk_food_suppressions", ["external_ref_id": "sched:s2:2025-11-28", "reason": "SKIPPED", "suppressed_at": secondMix + day])

        // The goose, and the colours that every open of version 6 gave to the compounds with a dose.
        try insert("goose_twin_state", ["state_key": BiohackStoreConstants.twinStateSingletonKey,
                                        "payload_json": try GooseTwinStateJsonCodec.encode(.defaults), "updated_epoch_sec": firstMix])
        let firstDoses = try Row.fetchAll(db, sql: "SELECT compound_id, MIN(takenAt) FROM dose_logs WHERE compound_id IS NOT NULL GROUP BY compound_id")
            .map { (compoundId: $0[0] as String, takenAtEpochSec: $0[1] as Int64) }
        let places = GooseCompoundPlaces.assign([:], firstDoses: firstDoses, customCompounds: [own])
        try insert("goose_twin_state", ["state_key": GooseCompoundPlaces.stateKey, "payload_json": try GooseCompoundPlaces.encode(places), "updated_epoch_sec": 0])
        try db.execute(sql: "PRAGMA user_version = 6")
    }
    try file.close()
}

@Test func theUpgradeFromVersion6ChangesTheVialsAndAddsTheFirstDaysAndNothingElse() async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite")
        try makeVersion6File(path)
        let old = try DatabaseQueue(path: path)
        let before = try await journal(old)
        try old.close()

        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        let after = try await journal(store.writer)

        var expected = before
        expected["pk_undo"] = [:]
        expected["pk_custom_compounds"]?[cell(compound)]?["deleted_at_sec"] = "null"
        // The first vial was closed by mixing the second. The names that Goose made become letters, in the order of mixing.
        let vials: [(id: String, label: String, closed: String, lastDay: String)] = [
            (closedVial, "Vial A", cell(secondMix), cell("2025-12-18")),
            (namedVial, "Blue cap", "null", cell("2025-12-18")),
            (openVial, "Vial B", "null", cell("2025-12-25")),
            (iPhoneVial, "Vial C", "null", cell("2025-12-26")),
        ]
        #expect(store.vialsWithWorkedOutLastDay == vials.count)
        for vial in vials {
            let new = ["label": cell(vial.label), "closed_at_sec": vial.closed, "last_day_iso": vial.lastDay, "deleted_at_sec": "null"]
            expected["pk_inventory_lots"]?[cell(vial.id)]?.merge(new) { _, new in new }
        }
        let names = VialNames(json: try await store.readTwinStateJson(key: VialNames.stateKey))
        #expect(vials.map { names.owner(of: $0.label) } == vials.map { Optional($0.id) })
        expected["goose_twin_state"]?[cell(VialNames.stateKey)] = after["goose_twin_state"]?[cell(VialNames.stateKey)]
        // Each schedule gets the day and the minute of its first dose, where its program was made: 11:00 on 20 November.
        let schedules = try await store.listSchedules()
        #expect(schedules.count == 3)
        for schedule in schedules {
            #expect(schedule.startDayIso == "2025-11-20" && schedule.steps.allSatisfy { $0.targetLocalMin == 660 }, "\(schedule)")
            var bare = schedule
            bare.startDayIso = nil
            for index in bare.steps.indices {
                bare.steps[index].targetLocalMin = nil
                expected["pk_schedule_steps"]?["\(cell(schedule.id))|\(cell(bare.steps[index].stepIndex))"]?["target_local_min"] = cell(660)
            }
            #expect(before["pk_dose_schedules"]?[cell(schedule.id)]?["payload"] == cell(try BiohackJsonCodec.encodeSchedule(bare)))
            expected["pk_dose_schedules"]?[cell(schedule.id)]?["payload"] = cell(try BiohackJsonCodec.encodeSchedule(schedule))
        }
        for table in Set(expected.keys).union(after.keys).sorted() { #expect(after[table] == expected[table], "\(table)") }

        // The journal as it was lies beside it, whole.
        let copies = try SqliteBiohackStore.journalCopies(beside: path)
        #expect(copies.map(\.version) == [6])
        let copy = try DatabaseQueue(path: try #require(copies.first).path)
        #expect(try await journal(copy) == before)
        try copy.close()
    }
}

/// The phones in use go from version 5, which 0.2.0 to 0.2.2 wrote.
@Test func theUpgradeFromVersion5KeepsEveryRecordOfTheOldApp() async throws {
    try await withScratch { dir in
        let path = dir.path("goose_biohack.sqlite")
        let sql = try String(contentsOf: noopAndroidRoot.appendingPathComponent("Packages/GooseBiohack/Tests/Fixtures/journal-v5-sample.sql"), encoding: .utf8)
        let old = try DatabaseQueue(path: path)
        try await old.writeWithoutTransaction { db in try db.execute(sql: sql) }
        let before = try await journal(old)
        let readable = try await old.read { db in try String.fetchAll(db, sql: "SELECT id FROM dose_logs WHERE json_valid(payload)") }
        try old.close()
        #expect(before.values.allSatisfy { !$0.isEmpty })  // the sample has a record in every table

        // The phone is not where the programs were made.
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        let after = try await journal(store.writer)

        // Every old record is there, and each of its old columns holds what it held. A new column makes nothing up, such as a site.
        let filled = ["dose_logs.compound_id"], says = ["null", cell(0), cell("ACTIVE"), cell("CALENDAR")]
        for (table, rows) in before {
            for (key, row) in rows {
                let now = try #require(after[table]?[key], "\(table) \(key) is gone")
                for (column, value) in row {
                    #expect(now[column] == value, "\(table) \(key) \(column)")
                }
                for (column, value) in now where row[column] == nil && !filled.contains("\(table).\(column)") {
                    #expect(says.contains(value), "\(table) \(key) \(column) is now \(value)")
                }
            }
        }
        // Nobody made a record but the store itself: the place of each compound, which is its colour.
        var added: [String: Set<String>] = [:]
        for (table, rows) in after {
            let new = Set(rows.keys).subtracting((before[table] ?? [:]).keys)
            if !new.isEmpty { added[table] = new }
        }
        #expect(added == ["goose_twin_state": [cell(GooseCompoundPlaces.stateKey)]])
        // No program of the sample has the four doses that say where it was made. So no first day is written, and the store says that.
        #expect(try await store.firstDaysNotKnown() == ["sched_semaglutide_1", "sched_melatonin_1"])

        // The app still reads them all, but for the one dose that the old app could not read either.
        #expect(store.unindexedDoseCount == 1 && readable.count + 1 == before["dose_logs"]?.count)
        for id in readable { #expect(try await store.getDoseById(id)?.id == id) }
        let read: [String: Int] = [
            "stack_items": try await store.listStack().count,
            "pk_dose_notes": try await store.listAllDoseNotes().count, "pk_dose_schedules": try await store.listSchedules().count,
            "pk_custom_compounds": try await store.listCustomCompounds().count, "pk_compound_overrides": try await store.listCompoundOverrides().count,
            "pk_presets": try await store.listPresets(compoundId: nil).count, "pk_inventory": try await store.listInventory().count,
            "pk_food_suppressions": try await store.listFoodSuppressions().count, "pk_intake_recovery": try await store.recoveries().count,
            "trials": try await store.listTrials().count, "evidence_ledger": try await store.listEvidence().count,
            "metabolic_logs": try await store.listMetabolicLogs().count, "sailing_sessions": try await store.listSailingSessions().count,
            "biomarker_panels": try await store.listBiomarkerPanels().count,
        ]
        for (table, count) in read { #expect(count == before[table]?.count, "\(table)") }

        // The journal as it was lies beside it, whole, and a second open changes nothing.
        let copies = try SqliteBiohackStore.journalCopies(beside: path)
        #expect(copies.map(\.version) == [5])
        let kept = KeptJournals(copies, zone: storeZone, nowMs: fixedClock() * 1_000)
        #expect(kept.rows.map(\.title) == ["Journal from before an update"])
        #expect(kept.rows.map(\.message) == ["Your dose journal as it was on Sat 6 Dec, 15:46, before Goose updated it. Doses logged after that "
            + "are not in it. Kept until Mon 5 Jan."])
        let copy = try DatabaseQueue(path: try #require(copies.first).path)
        #expect(try await journal(copy) == before)
        try copy.close()
        try await store.close()
        let again = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        #expect(try await journal(again.writer) == after)
        try await again.close()
    }
}
