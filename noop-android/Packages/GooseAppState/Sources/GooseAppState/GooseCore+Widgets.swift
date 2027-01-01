import Foundation
import GooseBiohack

/// The host opens the live journal under its restore lock. The install key never leaves the host.
public struct WidgetRequest: Sendable {
    let store: SqliteBiohackStore
    let nowMs: Int64
    let timeZone: TimeZone
    let hidden: Bool
    let liveGeneration: @Sendable () -> Int64?
    let token: @Sendable (String) -> String
    let beforeTake: @Sendable (String, String, Int64) throws -> Void

    public init(store: SqliteBiohackStore, nowMs: Int64, timeZone: TimeZone, hidden: Bool,
                liveGeneration: @escaping @Sendable () -> Int64?, token: @escaping @Sendable (String) -> String,
                beforeTake: @escaping @Sendable (String, String, Int64) throws -> Void = { _, _, _ in }) {
        self.store = store
        self.nowMs = nowMs
        self.timeZone = timeZone
        self.hidden = hidden
        self.liveGeneration = liveGeneration
        self.token = token
        self.beforeTake = beforeTake
    }

    var zone: PkZone { .timeZone(timeZone) }
    var nowSec: Int64 { nowMs / 1_000 }

    /// Length prefixes also distinguish ids and names which contain separators.
    func seal(_ parts: [String]) -> String {
        token(parts.map { "\($0.utf8.count):\($0)" }.joined())
    }

    func offer(_ action: String, _ dose: DueDose, generation: Int64, revision: UInt64, day: String) -> String {
        let scope = ["widget-v1", action, String(generation), String(revision), timeZone.identifier, day]
        let identity = [dose.scheduleId, dose.slotKey, dose.compoundId, dose.compoundName,
                        String(dose.quantity.amount.bitPattern), dose.quantity.unit.rawValue, dose.route.rawValue,
                        dose.formulation.rawValue, String(dose.dueAtSec), String(dose.stepIndex)]
        // The card records neither a site nor a vial. Include even unaccepted suggestions
        // in the offer, so a changed recommendation requires a fresh card.
        let choices = ["site:notRecorded", "lot:notRecorded", dose.recommendedSite?.rawValue ?? ""]
        let lots = dose.usableLots.flatMap { [$0.lotId, $0.presetId ?? ""] }
        return seal(scope + identity + choices + lots)
    }
}

/// In-process input to the native redactor. Only the redacted snapshot may leave the host.
public struct WidgetProjection: Sendable {
    public let state: DoseDueState
    public let generation: Int64
    public let sourceRevision: UInt64
    public let hidden: Bool
    public let takeCard: String?
    public let snoozeSlot: String?
    public let snoozeTarget: DueDose?
}

public struct WidgetCommand: Sendable {
    public enum Action: Sendable {
        case take(schedule: String, day: String, card: String?)
        case snooze(slot: String?, tappedAtMs: Int64)
        case undo(shown: IntakeUndoReceipt, current: IntakeUndoReceipt?)
    }
    let request: WidgetRequest
    let action: Action

    public init(_ request: WidgetRequest, action: Action) {
        self.request = request
        self.action = action
    }
}

public enum WidgetCommandReceipt: Sendable {
    case take(IntakeCommitResult, replayed: Bool)
    case snoozed(untilSec: Int64)
    case undo(UndoAnswer)
    case stale
}

extension GooseAppState {
    public static func widget(_ request: WidgetRequest) async throws -> WidgetProjection {
        guard let generation = request.liveGeneration(), request.store.unindexedDoseCount == 0 else {
            throw BiohackStoreError.draftHashMismatch
        }
        let revision = try await request.store.journalRevision()
        let state = try await DoseDueSlots.widgetState(store: request.store, nowSec: request.nowSec, zone: request.zone)
        guard request.liveGeneration() == generation, try await request.store.journalRevision() == revision else {
            throw BiohackStoreError.draftHashMismatch
        }
        func offer(_ action: String, _ dose: DueDose) -> String {
            request.offer(action, dose, generation: generation, revision: revision, day: state.dayIso)
        }
        let snooze = state.due.first { $0.dueAtSec <= request.nowSec && $0.snoozedUntilSec == nil }
        return WidgetProjection(state: state, generation: generation, sourceRevision: revision, hidden: request.hidden,
                                takeCard: request.hidden ? nil : state.takeable.map { offer("take", $0) },
                                snoozeSlot: snooze.map { offer("snooze", $0) }, snoozeTarget: snooze)
    }

    public static func applyWidget(_ command: WidgetCommand) async throws -> WidgetCommandReceipt {
        let request = command.request
        guard let generation = request.liveGeneration() else { return .stale }
        let store = request.store
        if case let .undo(shown, current) = command.action {
            return try await undoWidget(shown, current: current, generation: generation, request: request)
        }
        let projection = try await widget(request)
        guard projection.generation == generation else { return .stale }
        let state = projection.state
        let current: @Sendable () -> Bool = { request.liveGeneration() == generation }
        switch command.action {
        case let .snooze(slot, tappedAtMs):
            guard let slot else { return .stale }
            // The snooze and its revision were written together. A redelivery of
            // the immediately preceding offer reads back that end without extending it.
            if projection.sourceRevision > 0 {
                for dose in state.due {
                    guard let end = dose.snoozedUntilSec else { continue }
                    if slot == request.offer("snooze", dose, generation: generation,
                                             revision: projection.sourceRevision - 1, day: state.dayIso) {
                        return .snoozed(untilSec: end)
                    }
                }
            }
            guard slot == projection.snoozeSlot, let dose = projection.snoozeTarget else { return .stale }
            let admission = IntakeCommit.WidgetAdmission(revision: projection.sourceRevision, generation: generation, isCurrent: current)
            let until = try await IntakeCommit.$widgetAdmission.withValue(admission) {
                try await DoseSnoozes.start(dose.slotKey, tappedAtSec: tappedAtMs / 1_000, store: store,
                                             nowSec: request.nowSec, zone: request.zone)
            }
            guard let until else { return .stale }
            return .snoozed(untilSec: until)
        case let .take(handle, day, card):
            // Installed timelines may still use a raw schedule id. It identifies no slot by itself.
            let matches = try await store.activeSchedules().filter { request.token($0.id) == handle || $0.id == handle }
            guard matches.count == 1, let schedule = matches.first?.id else { return .take(.notTakeable, replayed: false) }
            let id = request.seal(["take", String(generation), schedule, day, card ?? ""])
            if let card, let replay = try await replayWidget(id, card: card, generation: generation, store: store) {
                return replay
            }
            guard day == state.dayIso else { return .take(.notTakeable, replayed: false) }
            guard let dose = state.takeable, dose.scheduleId == schedule else {
                let key = DoseDueSlots.slotKey(scheduleId: schedule, dayIso: day)
                if case .filled = try await store.standing(ofSlot: key, takenAtSec: request.nowSec, zone: request.zone) {
                    return .take(.alreadyLogged, replayed: false)
                }
                return .take(.notTakeable, replayed: false)
            }
            // A card issued while visible remains a statement of the dose seen, even if
            // the receipt must now be private. A hidden projection never issues this token.
            guard let card, card == request.offer("take", dose, generation: generation,
                                                  revision: projection.sourceRevision, day: day) else { return .stale }
            let admission = IntakeCommit.WidgetAdmission(revision: projection.sourceRevision, generation: generation,
                                                         isCurrent: current, requestId: id, card: card)
            try request.beforeTake(id, card, generation)
            let result = try await IntakeCommit.$widgetAdmission.withValue(admission) {
                try await IntakeCommit.takeDue(slotKeys: [dose.slotKey], shown: [dose.slotKey: ShownDose(dose)],
                    siteDecisions: [schedule: .notRecorded], lotDecisions: [schedule: .notRecorded],
                    store: store, nowMs: request.nowMs, zone: request.zone)
            }
            if case .committed(let group) = result, let receipt = group.itemReceipts.first {
                return .take(.committed(receipt), replayed: false)
            }
            // A second process may have won between projection and confirmation.
            if let replay = try await replayWidget(id, card: card, generation: generation, store: store) { return replay }
            return .take(result == .alreadyLogged ? .alreadyLogged : .notTakeable, replayed: false)
        case .undo: return .stale
        }
    }

    private static func replayWidget(_ id: String, card: String, generation: Int64,
                                     store: SqliteBiohackStore) async throws -> WidgetCommandReceipt? {
        guard let saved = try await store.existingCommitReceipt(requestId: id, payloadHash: card) else { return nil }
        guard saved.expectedGeneration == generation, saved.requestId == id, saved.payloadHash == card,
              saved.status == "REPLAYED", saved.insertedDoseIds.count == 1, let doseId = saved.insertedDoseIds.first,
              let effect = saved.stockLotEffects.first(where: { $0.doseId == doseId }),
              let dose = try await store.originalDose(doseId), dose.stackCaptureId == saved.stackCaptureId,
              let slot = dose.externalRefId, let schedule = dose.scheduleId else { return .stale }
        let receipt = IntakeUndoReceipt(doseId: doseId, slotKey: slot, scheduleId: schedule, compoundId: dose.compoundId,
            compoundName: dose.compoundName, creditedStock: effect.appliedStock, committedAtMs: saved.commitUtcMs,
            lotCountedShort: effect.lotCountedShort, widgetRequestId: id)
        return .take(.committed(receipt), replayed: true)
    }

    private static func undoWidget(_ shown: IntakeUndoReceipt, current: IntakeUndoReceipt?, generation: Int64,
                                   request: WidgetRequest) async throws -> WidgetCommandReceipt {
        let store = request.store
        guard let current, current.doseId == shown.doseId, current.committedAtMs == shown.committedAtMs,
              current.widgetRequestId == shown.widgetRequestId,
              let dose = try await store.originalDose(shown.doseId), let schedule = dose.scheduleId,
              let slot = dose.externalRefId, let stack = dose.stackCaptureId else { return .stale }
        let token = request.token(schedule)
        let outward = DoseDueSlots.slotKey(scheduleId: token, dayIso: slot.split(separator: ":").last.map(String.init) ?? "")
        guard current.scheduleId == token, current.slotKey == outward,
              (shown.scheduleId == token && shown.slotKey == outward) || (shown.scheduleId == schedule && shown.slotKey == slot)
        else { return .stale }
        let operation = "confirm:\(stack)"
        if current.widgetRequestId == nil && generation != 0 { return .stale }
        if let id = current.widgetRequestId {
            guard let saved = try await store.existingCommitReceipt(requestId: id, payloadHash: nil),
                  saved.expectedGeneration == generation, saved.requestId == id, saved.insertedDoseIds == [shown.doseId],
                  saved.operationId == operation, saved.commitUtcMs == shown.committedAtMs else { return .stale }
            if saved.status == "UNDONE" { return .undo(.notFound) }
        }
        guard shown.isUndoable(nowMs: request.nowMs) else { return .undo(.tooLate) }
        // Legacy receipts have no request id. Resolve the exact persisted single-owner
        // operation and issue time for both formats. A dose id alone cannot authorise Undo.
        guard try await store.undoable(nowMs: request.nowMs).contains(where: {
            $0.id == operation && $0.madeAtMs == shown.committedAtMs && $0.counts["doses"] == 1
        }), request.liveGeneration() == generation else { return .stale }
        let admission = IntakeCommit.WidgetAdmission(revision: try await store.journalRevision(), generation: generation,
                                                      isCurrent: { request.liveGeneration() == generation })
        return try await IntakeCommit.$widgetAdmission.withValue(admission) {
            .undo(try await store.undo(operationId: operation, nowMs: request.nowMs))
        }
    }
}
