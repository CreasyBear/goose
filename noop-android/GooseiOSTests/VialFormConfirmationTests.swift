import Foundation
import GooseBiohack
import os
import StrandCore
import Testing
@testable import GooseiOS

@MainActor
struct VialFormConfirmationTests {
    @Test func supplyAndQuickLogNeedANewCheckedRequestAfterRollover() async throws {
        let four = try #require(PkLocalDate(iso: "2026-12-19")).atStartOfDay(.utc) + 14_400
        let seconds = OSAllocatedUnfairLock(initialState: four - 60)
        let clock = GooseClock(now: { Date(timeIntervalSince1970: Double(seconds.withLock { $0 })) },
                               zone: { _ in .gmt }, source: .fixed, sessionRevision: 0, mode: .live)
        let journal = try SqliteBiohackStore(path: nil, zone: .utc, clock: { seconds.withLock { $0 } })
        let store = GooseStoreCoordinator(openBiohack: { journal }, admission: GooseWriterAdmission(),
                                          revisions: GooseStoreRevisions(), sessionClock: clock)
        let draft = VialDraft(compoundId: "semaglutide_sc", amount: 10, unit: .mg,
                              diluentMl: 2, dose: 0.25, doseUnit: .mg, useWithinDays: 30)
        var state = VialBenchPreview()
        let request = state.begin(draft)
        let revision = try await journal.journalRevision()
        state.receive(try await store.vialDraft(draft), revision: revision, request: request)
        let shown = try #require(state.answered(for: draft))
        #expect(shown.answer.lastDayIso == "2027-01-17")
        seconds.withLock { $0 = four }
        await #expect(throws: VialConfirmation.Refusal.stale) {
            try await shown.save(in: store)
        }
        #expect(try await journal.journalRevision() == revision)
        #expect(try await journal.undoable().isEmpty)
        let next = state.begin(draft)
        state.receive(shown.answer, revision: revision, request: request)
        #expect(state.answered(for: draft) == nil)
        state.receive(try await store.vialDraft(draft), revision: revision, request: next)
        let refreshed = try #require(state.answered(for: draft))
        #expect(refreshed.request != request && refreshed.request.draft == shown.request.draft)
        #expect(refreshed.answer.lastDayIso == "2027-01-18")
        #expect(try await journal.listInventoryLots().isEmpty)
        seconds.withLock { $0 += 7 }
        let saved = try await refreshed.save(in: store)
        #expect(saved.lastDayIso == refreshed.answer.lastDayIso && saved.updatedAtEpochSec == four + 7)
        #expect(try await journal.undoable().count == 1)
    }
}
