import Testing
@testable import GooseBiohack

struct VialConfirmationTests {
    private static let four = PkLocalDate(iso: "2026-12-19")!.atStartOfDay(.utc) + 4 * 3_600

    private func journal() throws -> SqliteBiohackStore {
        try SqliteBiohackStore(path: nil, zone: .utc, clock: { Self.four })
    }

    private func draft() -> VialDraft {
        VialDraft(compoundId: "semaglutide_sc", amount: 10, unit: .mg, diluentMl: 2,
                  dose: 0.25, doseUnit: .mg, useWithinDays: 30)
    }

    private func preview(_ draft: VialDraft, in store: SqliteBiohackStore, at now: Int64) async throws -> VialConfirmation {
        let revision = try await store.journalRevision()
        let answer = try await store.vialDraft(draft, nowEpochSec: now)
        return VialConfirmation(answer: answer, revision: revision)
    }

    @Test func rolloverRequiresAnotherSaveAndOneUndoRemovesBothRows() async throws {
        let store = try journal(), draft = draft()
        let shown = try await preview(draft, in: store, at: Self.four - 60)
        #expect(shown.answer.mixedDayIso == "2026-12-18")
        #expect(shown.answer.lastDayIso == "2027-01-17")
        await #expect(throws: VialConfirmation.Refusal.stale) {
            try await store.saveVial(draft, nowEpochSec: Self.four, confirmation: shown)
        }
        #expect(try await store.journalRevision() == shown.revision)
        #expect(try await store.listInventoryLots(compoundId: nil, activeOnly: false).isEmpty)
        #expect(try await store.listPresets(compoundId: nil).isEmpty)
        #expect(try await store.undoable().isEmpty)
        let refreshed = try await preview(draft, in: store, at: Self.four)
        #expect(refreshed.answer.mixedDayIso == "2026-12-19")
        #expect(refreshed.answer.lastDayIso == "2027-01-18")
        let lot = try await store.saveVial(draft, nowEpochSec: Self.four, confirmation: refreshed)
        #expect(lot.label == shown.answer.name && lot.remainingAmount == 10)
        #expect(lot.reconstitutedAtEpochSec == Self.four && lot.lastDayIso == refreshed.answer.lastDayIso)
        #expect(lot.updatedAtEpochSec == Self.four)
        #expect(try await store.journalRevision() == shown.revision + 1)
        await #expect(throws: VialConfirmation.Refusal.stale) {
            try await store.saveVial(draft, nowEpochSec: Self.four, confirmation: refreshed)
        }
        let receipts = try await store.undoable()
        let undo = try #require(receipts.first)
        #expect(receipts.count == 1 && undo.kind == "vial.added" && undo.madeAtMs == Self.four * 1000)
        #expect(try await store.undo(operationId: undo.id, nowMs: Self.four * 1000 + 1) == .done)
        #expect(try await store.listInventoryLots(compoundId: nil, activeOnly: false).isEmpty)
        #expect(try await store.listPresets(compoundId: nil).isEmpty)
    }

    @Test func programStepChangesTheDrawEvenWithExplicitMixingDay() async throws {
        let store = try journal()
        var vial = draft()
        vial.dose = nil
        vial.mixedDayIso = "2026-12-18"
        try await store.upsertSchedule(try DoseSchedule(
            id: "step", compoundId: "semaglutide_sc", startEpochSec: Self.four - 7 * 86_400 + 4 * 3_600,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(0.25, .mg), intervalHours: 168, durationDays: 7),
                    TitrationStep(stepIndex: 1, doseQuantity: DoseQuantity(0.5, .mg), intervalHours: 168, durationDays: 28)],
            route: .subcutaneous, stepAdvanceMode: .calendar))
        let before = try await preview(vial, in: store, at: Self.four - 60)
        let after = try await preview(vial, in: store, at: Self.four)
        #expect(before.revision == after.revision && before.answer.lastDayIso == after.answer.lastDayIso)
        #expect(before.answer.doseFrom == .program && before.answer.draw?.units == 5)
        #expect(after.answer.doseFrom == .program && after.answer.draw?.units == 10)
        let prior = try await store.undoable()
        await #expect(throws: VialConfirmation.Refusal.stale) {
            try await store.saveVial(vial, nowEpochSec: Self.four, confirmation: before)
        }
        #expect(try await store.journalRevision() == before.revision)
        #expect(try await store.undoable() == prior)
        #expect(try await store.listPresets(compoundId: nil).isEmpty)
        try await store.saveVial(vial, nowEpochSec: Self.four, confirmation: after)
        #expect(try await store.listPresets(compoundId: nil).map(\.defaultCountOrDose) == [0.5])
    }

    @Test func unchangedExplicitAndDryAnswersAcceptTheActualCommitTime() async throws {
        for mixed in [true, false] {
            let store = try journal()
            var vial = draft()
            if mixed { vial.mixedDayIso = "2026-12-18" } else { vial.diluentMl = nil }
            let before = try await preview(vial, in: store, at: Self.four - 60)
            let after = try await preview(vial, in: store, at: Self.four)
            #expect(before.answer == after.answer)
            let lot = try await store.saveVial(vial, nowEpochSec: Self.four, confirmation: before)
            #expect(lot.updatedAtEpochSec == Self.four)
            #expect(lot.reconstitutedAtEpochSec == (mixed ? Self.four - 86_400 : nil))
            #expect(lot.lastDayIso == (mixed ? "2027-01-17" : nil))
            #expect(try await store.undoable().count == 1)

            // An unrelated revision invalidates even a still-identical answer.
            let edit = VialDraft(vialId: lot.id, name: "Edited")
            let checked = try await preview(edit, in: store, at: Self.four)
            let stale = VialConfirmation(answer: checked.answer, revision: before.revision)
            await #expect(throws: VialConfirmation.Refusal.stale) {
                try await store.saveVial(edit, nowEpochSec: Self.four, confirmation: stale)
            }
            #expect(try await store.getInventoryLot(lot.id)?.label == lot.label)
        }
    }
}
