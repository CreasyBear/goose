@testable import GooseBiohack

extension IntakeCommit {
    /// What cards do that print every due dose as it is planned now: each hands what it showed back with the tap.
    static func takeAsPrinted(slotKeys: [String], siteDecisions: [String: IntakeSiteDecision] = [:], lotDecisions: [String: IntakeLotDecision] = [:],
                              takenFromVial: Set<String> = [], store: some BiohackStore, nowMs: Int64, zone: PkZone) async throws -> IntakeGroupCommitResult {
        let state = try await DoseDueSlots.resolve(store: store, nowSec: PkLocalDate.floorDiv(nowMs, 1_000), zone: zone)
        return try await takeDue(slotKeys: slotKeys, shown: Dictionary(uniqueKeysWithValues: state.due.map { ($0.slotKey, ShownDose($0)) }),
                                 siteDecisions: siteDecisions, lotDecisions: lotDecisions, takenFromVial: takenFromVial, store: store, nowMs: nowMs, zone: zone)
    }

    /// The same for the one dose of `scheduleId` on `dayIso`, with its own receipt.
    static func takeOne(scheduleId: String, dayIso: String, store: some BiohackStore, nowMs: Int64, zone: PkZone) async throws -> IntakeCommitResult {
        switch try await takeAsPrinted(slotKeys: [DoseDueSlots.slotKey(scheduleId: scheduleId, dayIso: dayIso)], store: store, nowMs: nowMs, zone: zone) {
        case .committed(let group): group.itemReceipts.first.map(IntakeCommitResult.committed) ?? .notTakeable
        case .alreadyLogged: .alreadyLogged
        case .notTakeable: .notTakeable
        }
    }
}
