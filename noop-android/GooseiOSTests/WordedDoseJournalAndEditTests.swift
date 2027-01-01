import Foundation
import GooseAppState
import GooseBiohack
import os
import SQLite3
import Testing
import WhoopStore
@testable import GooseiOS

@MainActor
struct WordedDoseJournalAndEditTests {
    private func storedPayloads(at dbPath: String) throws -> [String: String] {
        var db: OpaquePointer?
        guard sqlite3_open_v2(dbPath, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK else {
            if let db { sqlite3_close(db) }
            throw GooseStoreError.unavailable
        }
        defer { sqlite3_close(db) }
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, "SELECT id, payload FROM dose_logs", -1, &stmt, nil) == SQLITE_OK else {
            throw GooseStoreError.unavailable
        }
        defer { sqlite3_finalize(stmt) }
        var rows: [String: String] = [:]
        while sqlite3_step(stmt) == SQLITE_ROW {
            if let idPtr = sqlite3_column_text(stmt, 0), let payloadPtr = sqlite3_column_text(stmt, 1) {
                rows[String(cString: idPtr)] = String(cString: payloadPtr)
            }
        }
        return rows
    }

    private func corruptDoseRow(at dbPath: String, id: String, rawPayload: String) throws {
        var db: OpaquePointer?
        guard sqlite3_open_v2(dbPath, &db, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK else {
            if let db { sqlite3_close(db) }
            throw GooseStoreError.unavailable
        }
        defer { sqlite3_close(db) }
        let sql = "UPDATE dose_logs SET payload = '\(rawPayload)' WHERE id = '\(id)'"
        guard sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK else {
            throw GooseStoreError.rejected
        }
    }

    @Test func liveProjectionAndJournalReadoutsKeepWordedAbsentAndUnreadableDistinct() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-worded-journal-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("biohack.sqlite").path
        let nowDate = SamplePerson.now
        let nowSec = Int64(nowDate.timeIntervalSince1970)
        let zone = PkZone.timeZone(.current)
        let offsetSec = TimeZone.current.secondsFromGMT(for: nowDate)
        let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: zone)
        let expectedTwoScoops = try JournalQuantity(amount: "2", unit: "scoops")
        let expectedDecimalScoops = try JournalQuantity(amount: "2.50", unit: "scoops")

        let store = try SqliteBiohackStore(path: dbPath, zone: zone, clock: { nowSec })
        try await store.logDose(try DoseEvent(
            "dose-2-scoops", "magnesium_glycinate", "Magnesium Glycinate", 0, nowSec - 1_800, 6.0,
            doseAmount: 0, doseUnit: .mg, doseUnknown: true,
            journalQuantity: expectedTwoScoops,
            utcOffsetSeconds: offsetSec, routeOrigin: .omitted
        ))
        try await store.logDose(try DoseEvent(
            "dose-decimal-scoops", "magnesium_glycinate", "Magnesium Glycinate", 0, nowSec - 900, 6.0,
            doseAmount: 0, doseUnit: .mg, route: .oral, doseUnknown: true,
            journalQuantity: expectedDecimalScoops,
            utcOffsetSeconds: offsetSec
        ))
        try await store.logDose(try DoseEvent(
            "dose-absent", "magnesium_glycinate", "Magnesium Glycinate", 0, nowSec - 1_200, 6.0,
            doseAmount: 0, doseUnit: .mg, route: .oral, doseUnknown: true,
            utcOffsetSeconds: offsetSec
        ))
        try await store.logDose(try DoseEvent(
            "dose-unreadable", "caffeine", "Caffeine", 80, nowSec - 600, 5.5,
            doseAmount: 80, doseUnit: .mg, route: .oral, utcOffsetSeconds: offsetSec
        ))
        try await store.close()
        try corruptDoseRow(at: dbPath, id: "dose-unreadable", rawPayload: #"{"id":"dose-unreadable","doseMg""#)

        let reopened = try SqliteBiohackStore(path: dbPath, zone: zone, clock: { nowSec })
        let twoScoops = GooseLiveInputs.dose(try #require(try await reopened.getDoseById("dose-2-scoops")))
        let decimalScoops = GooseLiveInputs.dose(try #require(try await reopened.getDoseById("dose-decimal-scoops")))
        let absent = GooseLiveInputs.dose(try #require(try await reopened.getDoseById("dose-absent")))
        let unreadable = GooseLiveInputs.dose(try #require(try await reopened.getDoseById("dose-unreadable")))
        try await reopened.close()

        #expect(twoScoops.journalQuantity == expectedTwoScoops)
        #expect(twoScoops.route == nil && twoScoops.routeUnrecorded == true)
        #expect(JournalPage.amount(twoScoops).text == "2 scoops")
        #expect(GooseFormatter.deleteDoseButton(
            JournalPage.amount(twoScoops), moment: twoScoops.takenAtEpochSec, zone: zone, today: today,
            loggedOffsetSec: twoScoops.utcOffsetSeconds
        ).hasPrefix("Delete 2 scoops, "))

        #expect(decimalScoops.journalQuantity?.amount == "2.50" && decimalScoops.journalQuantity?.unit == "scoops")
        #expect(JournalPage.amount(decimalScoops).text == "2.50 scoops")

        #expect(absent.journalQuantity == nil && absent.doseUnknown == true)
        #expect(JournalPage.amount(absent).text == GooseFormatter.amountNotRecorded)
        #expect(GooseFormatter.deleteDoseButton(
            JournalPage.amount(absent), moment: absent.takenAtEpochSec, zone: zone, today: today,
            loggedOffsetSec: absent.utcOffsetSeconds
        ).hasPrefix("Delete dose, amount not recorded, "))

        #expect(unreadable.unreadable == true)
        #expect(unreadable.amountText == "cannot be read")

        let baseBundle = try await SamplePerson.bundle()
        let roundTrippedEvent = try #require(GooseLiveInputs.event(decimalScoops, compounds: baseBundle.compounds))
        #expect(roundTrippedEvent.journalQuantity == expectedDecimalScoops)
        #expect(roundTrippedEvent.doseUnknown && roundTrippedEvent.doseAmount == 0 && roundTrippedEvent.doseMg == 0)

        // Journal merges all three windows by ID. Keep the sample person's numeric history out of Repeat.
        let worded = [twoScoops, decimalScoops]
        func journalBundle(history: [GooseDoseRecord]) async throws -> GooseSnapshotBundle {
            try await SamplePerson.bundle { inputs in
                inputs.today.doses = worded
                inputs.substances.doses = worded
                inputs.trends.doses = history
            }
        }
        let wordedOnlyBundle = try await journalBundle(history: worded)
        let journalWordedOnly = JournalDoses(wordedOnlyBundle, chosen: nil)
        #expect(journalWordedOnly.day == today)
        #expect(journalWordedOnly.taken == [decimalScoops, twoScoops])
        #expect(journalWordedOnly.taken.map { JournalPage.amount($0).text } == ["2.50 scoops", "2 scoops"])
        #expect(journalWordedOnly.last == nil, "Quick Log Repeat cannot express worded units and must not silently log unrecorded")
        #expect(!wordedOnlyBundle.substances.onBoard.contains { $0.compoundId == "magnesium_glycinate" && $0.activeNowCanonical > 0 })

        // An earlier numeric dose visible only through Trends is still eligible ahead of both worded entries.
        let numeric = GooseDoseRecord(
            id: "dose-numeric", compoundId: "caffeine", amount: 100, unit: .mg,
            takenAtEpochSec: nowSec - 3_600, route: .oral, doseUnknown: false, utcOffsetSeconds: offsetSec
        )
        let mixed = JournalDoses(try await journalBundle(history: [numeric] + worded), chosen: nil)
        #expect(mixed.taken == [decimalScoops, twoScoops, numeric])
        #expect(mixed.last == numeric)

        let usualTakenAt: Int64 = 1_797_994_800
        let wordedExplicit = GooseDoseRecord(
            id: "d-worded", compoundId: "caffeine", amount: 0, unit: .mg,
            takenAtEpochSec: usualTakenAt, route: .oral, doseUnknown: true, journalQuantity: expectedTwoScoops
        )
        let wordedWithoutExplicitFlag = GooseDoseRecord(
            id: "d-worded-implicit", compoundId: "caffeine", amount: 120, unit: .mg,
            takenAtEpochSec: usualTakenAt, route: .oral, doseUnknown: nil, journalQuantity: expectedDecimalScoops
        )
        let numericUsualControl = GooseDoseRecord(
            id: "d-numeric", compoundId: "caffeine", amount: 100, unit: .mg,
            takenAtEpochSec: usualTakenAt, route: .oral, doseUnknown: false
        )
        #expect(GooseUsualDoses.rank(
            doses: [wordedExplicit, wordedWithoutExplicitFlag],
            nowEpochSec: usualTakenAt + 600,
            timeZone: .gmt,
            limit: 5
        ).isEmpty)
        #expect(GooseUsualDoses.rank(
            doses: [wordedExplicit, wordedWithoutExplicitFlag, numericUsualControl],
            nowEpochSec: usualTakenAt + 600,
            timeZone: .gmt,
            limit: 5
        ) == [numericUsualControl])
    }

    @Test func editPreservesWordedDecimalAndRouteOriginAcrossUnrelatedSavesThenClearsOnNumericReplacement() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-worded-edit-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("biohack.sqlite").path
        let baseSec = Int64(SamplePerson.now.timeIntervalSince1970)
        let clock = OSAllocatedUnfairLock(initialState: baseSec)
        let bundle = try await SamplePerson.bundle()
        let today = DoseDueSlots.logicalDay(nowSec: baseSec, zone: .utc)
        let expectedTwoScoops = try JournalQuantity(amount: "2", unit: "scoops")
        let expectedDecimalScoops = try JournalQuantity(amount: "2.50", unit: "scoops")

        func openStore() throws -> SqliteBiohackStore {
            try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { clock.withLock { $0 } })
        }

        // Seed an active vial plus a worded dose ("2.50 scoops") with omitted route, and a genuinely absent dose control.
        do {
            let store = try openStore()
            let lot = try InventoryLot(
                id: "lot-bpc-keep", compoundId: "bpc_157", presetId: nil, label: "BPC Vial A",
                mode: .vialReconstitution, initialAmount: 10.0, remainingAmount: 10.0, unitLabel: "mg",
                vialMg: 10.0, diluentMl: 2.0, reconstitutedAtEpochSec: baseSec - 86_400,
                expiresAtEpochSec: baseSec + 28 * 86_400, isActiveDraw: true
            )
            try await store.saveInventoryLot(lot)
            try await store.logDose(try DoseEvent(
                "dose-edit-scoops", "magnesium_glycinate", "Magnesium Glycinate", 0, baseSec - 1_800, 6.0,
                doseAmount: 0, doseUnit: .mg, doseUnknown: true, note: "evening",
                journalQuantity: expectedDecimalScoops,
                utcOffsetSeconds: 28_800, routeOrigin: .omitted
            ))
            try await store.logDose(try DoseEvent(
                "dose-edit-absent", "magnesium_glycinate", "Magnesium Glycinate", 0, baseSec - 1_500, 6.0,
                doseAmount: 0, doseUnit: .mg, route: .oral, doseUnknown: true
            ))
            try await store.logDose(try DoseEvent(
                "dose-clear-words", "magnesium_glycinate", "Magnesium Glycinate", 0, baseSec - 1_200, 6.0,
                doseAmount: 0, doseUnit: .mg, route: .oral, doseUnknown: true,
                journalQuantity: expectedTwoScoops
            ))

            // 1. Before saving an unrelated edit, DoseEdit displays "2.50 scoops" in both figure and save preview,
            // while genuinely absent stays .missing(.notRecorded) / "Amount not recorded".
            let stored0 = try #require(try await store.getDoseById("dose-edit-scoops"))
            let rec0 = GooseLiveInputs.dose(stored0)
            var edit0 = DoseEdit(rec0, note: stored0.note, bundle: bundle)
            #expect(edit0.readout.text == "2.50 scoops")
            #expect(edit0.figure == .value(expectedDecimalScoops.readout))
            #expect(edit0.unitMenuLabel == "scoops")
            #expect(edit0.missing == nil)
            let preview0 = edit0.savedLines(
                compound: "Magnesium Glycinate", zone: .utc, today: today, loggedOffsetSec: rec0.utcOffsetSeconds
            )
            #expect(preview0.first?.hasPrefix("2.50 scoops Magnesium Glycinate, route not recorded, ") == true)

            let absentStored = try #require(try await store.getDoseById("dose-edit-absent"))
            let absentEdit = DoseEdit(GooseLiveInputs.dose(absentStored), note: absentStored.note, bundle: bundle)
            #expect(absentEdit.figure == .missing(.notRecorded))
            #expect(absentEdit.readout.text == GooseFormatter.amountNotRecorded)
            #expect(absentEdit.unitMenuLabel == "Choose a unit")

            // 2. Unrelated note + time edit keeps "2.50" and "scoops" and preserves omitted route across save and cold reopen.
            let movedTime = rec0.takenAtEpochSec + 300
            edit0.note = "with warm water"
            edit0.takenAt = movedTime
            let previewMoved = edit0.savedLines(
                compound: "Magnesium Glycinate", zone: .utc, today: today, loggedOffsetSec: nil
            )
            #expect(previewMoved.first?.hasPrefix("2.50 scoops Magnesium Glycinate, route not recorded, ") == true)

            var ev1 = stored0
            let keys1 = edit0.write(over: &ev1)
            _ = try await store.updateDose(ev1, presentKeys: keys1, takenFromVial: [])
            try await store.close()
        }

        // Cold reopen 1: verify stored wording, decimal text, omitted route, and raw JSON.
        do {
            let store1 = try openStore()
            let stored1 = try #require(try await store1.getDoseById("dose-edit-scoops"))
            #expect(stored1.journalQuantity == expectedDecimalScoops)
            #expect(stored1.routeOrigin == .omitted && stored1.recordedRoute == nil)
            #expect(stored1.note == "with warm water")
            #expect(stored1.takenAtEpochSec == baseSec - 1_500)
            #expect(stored1.doseUnknown && stored1.doseAmount == 0 && stored1.doseMg == 0)
            #expect(JournalPage.amount(GooseLiveInputs.dose(stored1)).text == "2.50 scoops")

            let raw1 = try #require(try storedPayloads(at: dbPath)["dose-edit-scoops"])
            #expect(raw1.contains(#""journalQuantity":{"amount":"2.50","unit":"scoops"}"#))
            #expect(!raw1.contains(#""route""#))

            // 3. Route edit sets explicit non-oral route while keeping "2.50 scoops" and leaving vial stock untouched.
            var edit1 = DoseEdit(GooseLiveInputs.dose(stored1), note: stored1.note, bundle: bundle)
            edit1.route = .sublingual
            let previewRoute = edit1.savedLines(
                compound: "Magnesium Glycinate", zone: .utc, today: today, loggedOffsetSec: stored1.utcOffsetSeconds
            )
            #expect(previewRoute.first?.hasPrefix("2.50 scoops Magnesium Glycinate, sublingual, ") == true)

            var ev2 = stored1
            let keys2 = edit1.write(over: &ev2)
            _ = try await store1.updateDose(ev2, presentKeys: keys2, takenFromVial: [])
            let remainingAfterRoute = try await store1.getInventoryLot("lot-bpc-keep")?.remainingAmount
            #expect(remainingAfterRoute == 10.0)
            try await store1.close()
        }

        // Cold reopen 2: verify explicit numeric replacement clears journalQuantity and activates numeric dose.
        do {
            let store2 = try openStore()
            let stored2 = try #require(try await store2.getDoseById("dose-edit-scoops"))
            #expect(stored2.journalQuantity == expectedDecimalScoops)
            #expect(stored2.routeOrigin == .recorded(.sublingual))

            var edit2 = DoseEdit(GooseLiveInputs.dose(stored2), note: stored2.note, bundle: bundle)
            edit2.chooseUnit(.mg)
            #expect(edit2.journalQuantity == nil && !edit2.isUnknown)
            #expect(edit2.figure == .missing(.notLogged))
            #expect(edit2.missing == "Enter an amount")

            edit2.entry.text = "400"
            #expect(edit2.figure == .value(GooseFormatter.amount(400, unit: .mg)))
            #expect(edit2.missing == nil)
            let previewNumeric = edit2.savedLines(
                compound: "Magnesium Glycinate", zone: .utc, today: today, loggedOffsetSec: stored2.utcOffsetSeconds
            )
            #expect(previewNumeric.first?.hasPrefix("400 mg Magnesium Glycinate, sublingual, ") == true)

            var ev3 = stored2
            let keys3 = edit2.write(over: &ev3)
            #expect(keys3.contains("journalQuantity"))
            _ = try await store2.updateDose(ev3, presentKeys: keys3, takenFromVial: [])

            // Also verify explicit choice of "Amount not recorded" clears "2 scoops" to genuinely absent.
            let storedClear0 = try #require(try await store2.getDoseById("dose-clear-words"))
            var editClear = DoseEdit(GooseLiveInputs.dose(storedClear0), note: storedClear0.note, bundle: bundle)
            #expect(editClear.readout.text == "2 scoops")
            editClear.chooseUnit(nil)
            #expect(editClear.figure == .missing(.notRecorded))
            #expect(editClear.readout.text == GooseFormatter.amountNotRecorded)
            var evClear = storedClear0
            let keysClear = editClear.write(over: &evClear)
            #expect(keysClear.contains("journalQuantity"))
            _ = try await store2.updateDose(evClear, presentKeys: keysClear, takenFromVial: [])
            try await store2.close()
        }

        // Cold reopen 3: verify numeric replacement and unrecorded replacement both cleared stored words cleanly.
        do {
            let store3 = try openStore()
            let replaced = try #require(try await store3.getDoseById("dose-edit-scoops"))
            #expect(replaced.journalQuantity == nil)
            #expect(!replaced.doseUnknown)
            #expect(replaced.doseAmount == 400 && replaced.doseUnit == .mg && replaced.doseMg == 400)
            #expect(replaced.note == "with warm water" && replaced.recordedRoute == .sublingual)
            let replacedRecord = GooseLiveInputs.dose(replaced)
            let replacedPk = try replacedRecord.pkInput()
            #expect(JournalPage.amount(replacedRecord).text == "400 mg")
            #expect(!replacedPk.doseUnknown)

            let cleared = try #require(try await store3.getDoseById("dose-clear-words"))
            #expect(cleared.journalQuantity == nil && cleared.doseUnknown)
            #expect(JournalPage.amount(GooseLiveInputs.dose(cleared)).text == GooseFormatter.amountNotRecorded)
            let remainingFinal = try await store3.getInventoryLot("lot-bpc-keep")?.remainingAmount
            #expect(remainingFinal == 10.0)
            try await store3.close()

            let rawPayloads = try storedPayloads(at: dbPath)
            #expect(rawPayloads["dose-edit-scoops"]?.contains("journalQuantity") == false)
            #expect(rawPayloads["dose-clear-words"]?.contains("journalQuantity") == false)
        }
    }
}
