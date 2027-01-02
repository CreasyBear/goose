import Foundation
import enum StrandCore.CoreUndo

/// What a surface Taken (widget, Lock Screen, notification) committed, kept so it can be undone for 15 minutes.
/// Codable so the widget process can hand it to the app (or to its own Undo) through App Group defaults.
public struct IntakeUndoReceipt: Sendable, Codable, Equatable {
    /// Opaque id of the exact widget request in the journal. Absent on older receipts.
    public let widgetRequestId: String?
    public let doseId: String
    public let slotKey: String
    public let scheduleId: String
    public let compoundId: String
    public let compoundName: String
    /// What the dose took from the count of its compound (`DoseCaptureRecord.applied`). 0 when it came from a vial, and when
    /// nothing is counted.
    public let creditedStock: Double
    public let committedAtMs: Int64
    /// How much more the dose took than Goose counted in its vial (`StockLotEffect.lotCountedShort`).
    public let lotCountedShort: Double?
    public var commitUtcMs: Int64 { committedAtMs }
    public var undoDeadlineUtcMs: Int64 { committedAtMs + IntakeCommit.undoWindowMs }

    public init(doseId: String, slotKey: String, scheduleId: String, compoundId: String, compoundName: String,
                creditedStock: Double, committedAtMs: Int64, lotCountedShort: Double? = nil, widgetRequestId: String? = nil) {
        self.widgetRequestId = widgetRequestId
        self.doseId = doseId
        self.slotKey = slotKey
        self.scheduleId = scheduleId
        self.compoundId = compoundId
        self.compoundName = compoundName
        self.creditedStock = creditedStock
        self.committedAtMs = committedAtMs
        self.lotCountedShort = lotCountedShort
    }

    /// Whether Undo is still offered at `nowMs`: `0 <= nowMs - committedAtMs < undoWindowMs`.
    public func isUndoable(nowMs: Int64) -> Bool {
        let (age, overflow) = nowMs.subtractingReportingOverflow(committedAtMs)
        return !overflow && age >= 0 && age < IntakeCommit.undoWindowMs
    }

    /// When the Undo window closes.
    public var undoClosesAtMs: Int64 { committedAtMs + IntakeCommit.undoWindowMs }
}

public enum IntakeCommitResult: Sendable, Equatable {
    case committed(IntakeUndoReceipt)
    /// The slot already holds a dose (a double tap, a redelivered intent, the other process won the race).
    case alreadyLogged
    /// Not the one takeable dose of the logical day: several due, an unknown compound, another day's slot.
    case notTakeable
}

/// Explicit provenance-carrying site decision. A suggestion is never persisted as an observation (Turn 3 A2).
public enum IntakeSiteDecision: Sendable, Codable, Equatable {
    case confirmed(InjectionSite, source: InjectionSiteProvenance)
    case notRecorded
}

/// Explicit provenance-carrying lot decision. An unshown active lot is never auto-selected (Turn 3 A2).
public enum IntakeLotDecision: Sendable, Codable, Equatable {
    case confirmed(lotId: String, presetId: String?, source: InjectionSiteProvenance)
    case notRecorded
}

/// What a card says of the dose that its button takes. It comes back with the tap, and that dose is stored, or none
/// (`IntakeCommit.takeDue`).
public struct ShownDose: Sendable, Hashable {
    public let compoundId: String
    public let amount: Double, unit: DoseUnit
    public let route: Route, formulation: Formulation
    /// When it was due. Nil from a phone that does not say it.
    public let dueAtSec: Int64?

    public init(compoundId: String, amount: Double, unit: DoseUnit, route: Route, formulation: Formulation, dueAtSec: Int64?) {
        self.compoundId = compoundId
        self.amount = amount
        self.unit = unit
        self.route = route
        self.formulation = formulation
        self.dueAtSec = dueAtSec
    }

    public init(_ dose: DueDose) {
        self.init(compoundId: dose.compoundId, amount: dose.quantity.amount, unit: dose.quantity.unit, route: dose.route,
                  formulation: dose.formulation, dueAtSec: dose.dueAtSec)
    }

    /// Whether the plan still has this dose, down to its unit: 100 mg is not 0.1 g on a card.
    func isStill(_ dose: DueDose) -> Bool {
        DoseDueSlots.canonicalCompoundId(compoundId).equalsIgnoreCase(DoseDueSlots.canonicalCompoundId(dose.compoundId))
            && amount == dose.quantity.amount && unit == dose.quantity.unit && route == dose.route && formulation == dose.formulation
            && (dueAtSec == nil || dueAtSec == dose.dueAtSec)
    }
}

/// Takes a due dose from any screen, the widget or a notification, and undoes it. A second tap stores nothing, whichever
/// process makes it: the write itself asks whether the slot has its dose (`DoseDueSlots.standing`). What a dose takes from its
/// vial and gives back is the store's to keep (`DoseCaptureRecord`).
public enum IntakeCommit {
    /// `DoseLoopPrefs.UNDO_WINDOW_MS`: how long a home-screen or notification Taken can be undone.
    /// The one length of every Undo: the strap's store takes the same.
    public static let undoWindowMs: Int64 = CoreUndo.windowMs

    /// Carried only through the existing single-dose and checked Snooze paths. The store
    /// captures it before dispatching to GRDB and checks it in the write transaction.
    public struct WidgetAdmission: Sendable {
        let revision: UInt64
        let generation: Int64
        let isCurrent: @Sendable () -> Bool
        let requestId: String?
        let card: String?

        public init(revision: UInt64, generation: Int64, isCurrent: @escaping @Sendable () -> Bool,
                    requestId: String? = nil, card: String? = nil) {
            self.revision = revision
            self.generation = generation
            self.isCurrent = isCurrent
            self.requestId = requestId
            self.card = card
        }

        func check(_ current: UInt64) throws {
            guard revision == current, isCurrent() else { throw BiohackStoreError.draftHashMismatch }
        }
    }

    @TaskLocal public static var widgetAdmission: WidgetAdmission?

    /// Takes the due slots named by `slotKeys` in one write with one Undo (`BiohackStore.takeBack`), whether that is one dose, a stack or
    /// part of one. Each is stored at `nowMs` as the schedule has it now: amount, unit, route, form, step and program.
    ///
    /// `shown` is what each card showed, by slot key, and has every slot that is taken. Without it nothing is stored. When the schedule
    /// says another dose by now, nothing is stored either and the refusal is `draftHashMismatch`: what is saved is what was seen. A
    /// card that hides the dose has nothing to give here, and offers no Take.
    ///
    /// `lotDecisions` and `siteDecisions`, by schedule id, are what the screen showed and the wearer left or changed. The vial
    /// is the one on the card (`DueDose.drawLot?.decision`), or the one picked instead. A slot with no decision draws from
    /// nothing: the core never picks a vial the screen did not show.
    ///
    /// Nothing is stored when one of the doses cannot be: its vial can no longer give it (`VialRule`), or nobody knows its
    /// compound (`noCompound`). The `DoseStackCommitError` says which dose and why. A page that can ask "Was it taken from this vial?"
    /// gives `takenFromVial`, empty at first: it gets a refusal that `asksIfTaken`, and after a yes calls this again with the slot in it.
    /// Without it nobody can be asked, and the dose is stored. Slots that are already taken, skipped or not the current day's are left
    /// out: the receipt lists what was stored.
    public static func takeDue(slotKeys: [String], shown: [String: ShownDose], siteDecisions: [String: IntakeSiteDecision] = [:],
                               lotDecisions: [String: IntakeLotDecision] = [:], takenFromVial: Set<String>? = nil, store: some BiohackStore,
                               nowMs: Int64, zone: PkZone) async throws -> IntakeGroupCommitResult {
        let state = try await DoseDueSlots.resolve(store: store, nowSec: PkLocalDate.floorDiv(nowMs, 1_000), zone: zone)
        return try await take(slotKeys, shown: shown, from: state, siteDecisions: siteDecisions, lotDecisions: lotDecisions,
                              takenFromVial: takenFromVial, store: store, nowMs: nowMs, zone: zone)
    }

    /// The wearer's answer to "Was this the dose that was due?" about `DueDose.nearDose`. It is asked once: either answer ends it.
    ///
    /// Yes: the dose fills the slot as it was logged. Its amount, its time, its route and its vial stay what the wearer gave, and
    /// nothing is drawn again. No: the slot stays due, and the journal keeps that these two are not one. False when the slot is
    /// not due any more or the dose is gone, and then nothing is changed.
    public static func answerNearDose(slotKey: String, doseId: String, wasTheDueDose: Bool, store: some BiohackStore, nowMs: Int64,
                                      zone: PkZone) async throws -> Bool {
        let nowSec = PkLocalDate.floorDiv(nowMs, 1_000)
        let state = try await DoseDueSlots.resolve(store: store, nowSec: nowSec, zone: zone)
        guard let due = state.due.first(where: { $0.slotKey == slotKey }), due.nearDose?.doseId == doseId,
              var dose = try await store.getDoseById(doseId) else { return false }
        guard wasTheDueDose else {
            try await store.suppressExternalRef(DoseDueSlots.notDueKey(doseId: doseId, slotKey: slotKey),
                                                reason: "NOT_THE_DUE_DOSE", suppressedAtEpochSec: nowSec)
            return true
        }
        dose.sourceKind = .schedule
        dose.externalRefId = slotKey
        dose.scheduleId = due.scheduleId
        dose.programId = due.programId
        dose.scheduleStepIndex = due.stepIndex
        try await store.updateDose(dose)
        return true
    }

    /// The slots in `state` are stored as one confirmed stack under one receipt, or none is.
    private static func take(_ slotKeys: [String], shown: [String: ShownDose], from state: DoseDueState,
                             siteDecisions: [String: IntakeSiteDecision], lotDecisions: [String: IntakeLotDecision],
                             takenFromVial: Set<String>?, store: some BiohackStore, nowMs: Int64,
                             zone: PkZone) async throws -> IntakeGroupCommitResult {
        let nowSec = PkLocalDate.floorDiv(nowMs, 1_000)
        // A widget from before the slots had days still names a weekly one by a number. A schedule has one slot that is due.
        func dayKey(_ key: String) -> String {
            state.due.first { key.hasPrefix(DoseDueSlots.slotKey(scheduleId: $0.scheduleId, dayIso: DoseDueSlots.numberPrefix)) }?.slotKey ?? key
        }
        let wanted = Set(slotKeys.map(dayKey)), confirmed = takenFromVial.map { Set($0.map(dayKey)) }, shown = Dictionary(shown.map { (dayKey($0.key), $0.value) }, uniquingKeysWith: { first, _ in first })
        let pending = state.due.filter { wanted.contains($0.slotKey) }
        guard !pending.isEmpty else {
            for key in wanted.sorted() {
                if case .filled = try await store.standing(ofSlot: key, takenAtSec: nowSec, zone: zone) { return .alreadyLogged }
            }
            return .notTakeable
        }
        let keys = Set(pending.map(\.slotKey))
        let group = state.dueGroups.first { keys.isSubset(of: $0.doses.map(\.slotKey)) }
        let groupId = group?.id ?? "due:\(state.dayIso)"
        let title = pending.count == 1 ? pending[0].compoundName : group?.title ?? "\(pending.count) doses"
        let stackCaptureId = "stackcap:\(groupId):\(UUID().uuidString.lowercased())"

        var confirmations: [ScheduledDoseConfirmation] = []
        for (index, item) in pending.enumerated() {
            func refusal(_ reason: DoseRefusal.Reason) -> DoseStackCommitError {
                DoseStackCommitError(index: index, compoundName: item.compoundName, DoseRefusal(
                    reason, compoundId: item.compoundId, compoundName: item.compoundName, amount: item.quantity.amount, unit: item.quantity.unit))
            }
            guard let spec = item.spec else { throw refusal(.noCompound) }
            guard let seen = shown[item.slotKey] else { throw PkInvalidArgument("What was shown for \(item.slotKey) is missing.") }
            guard seen.isStill(item) else { throw refusal(.draftHashMismatch) }
            // Explicit decision only — NEVER fabricate a site from `item.recommendedSite` or auto-pick the first active lot!
            var site: InjectionSite?, siteSource: String?
            switch siteDecisions[item.scheduleId] {
            case .confirmed(let picked, let source)?: (site, siteSource) = (picked, source.rawValue)
            case .notRecorded?, nil: break
            }
            var lotId: String?, presetId: String?
            if case .confirmed(let lot, let preset, _)? = lotDecisions[item.scheduleId] { (lotId, presetId) = (lot, preset) }
            let event = try DoseEvent(
                UUID().uuidString.lowercased(), spec.id, spec.name,
                item.quantity.family == .mass ? item.quantity.toCanonical() : 0.0,
                nowSec, spec.halfLifeHours ?? 0.0,
                doseAmount: item.quantity.amount, doseUnit: item.quantity.unit,
                route: item.route, formulation: item.formulation,
                scheduleId: item.scheduleId, note: item.stepLabel,
                sourceKind: .schedule, externalRefId: item.slotKey,
                utcOffsetSeconds: zone.offsetSec(atEpoch: nowSec),
                injectionSite: site, injectionSiteSource: siteSource,
                programId: item.programId,
                lotId: lotId, presetId: presetId,
                stackCaptureId: stackCaptureId, scheduleStepIndex: item.stepIndex)
            confirmations.append(try ScheduledDoseConfirmation(scheduleId: item.scheduleId, slotKey: item.slotKey, doseEvent: event,
                                                               takenFromVial: confirmed?.contains(item.slotKey) ?? true))
        }
        let admission = widgetAdmission
        let stored = try await store.confirmScheduledStackWithReceipts(
            confirmations, commitUtcMs: nowMs, stackCaptureId: stackCaptureId, requestId: admission?.requestId,
            payloadHash: admission?.card, expectedGeneration: admission?.generation)
        guard !stored.insertedDoseIds.isEmpty else { return .alreadyLogged }
        let effects = Dictionary(uniqueKeysWithValues: stored.stockLotEffects.map { ($0.doseId, $0) })
        return .committed(IntakeGroupUndoReceipt(
            stackCaptureId: stored.stackCaptureId, groupId: groupId, groupTitle: title, dayIso: state.dayIso,
            itemReceipts: confirmations.map(\.doseEvent).compactMap { dose in
                effects[dose.id].map { effect in
                    IntakeUndoReceipt(doseId: dose.id, slotKey: dose.externalRefId ?? "", scheduleId: dose.scheduleId ?? "",
                                      compoundId: dose.compoundId, compoundName: dose.compoundName, creditedStock: effect.appliedStock,
                                      committedAtMs: stored.commitUtcMs, lotCountedShort: effect.lotCountedShort,
                                      widgetRequestId: stored.requestId)
                }
            }, committedAtMs: nowMs))
    }
}

public struct IntakeGroupUndoReceipt: Sendable, Codable, Equatable {
    public let stackCaptureId: String
    public let groupId: String
    public let groupTitle: String
    public let dayIso: String
    public let itemReceipts: [IntakeUndoReceipt]
    public let committedAtMs: Int64
    public var commitUtcMs: Int64 { committedAtMs }
    public var undoDeadlineUtcMs: Int64 { committedAtMs + IntakeCommit.undoWindowMs }

    public init(stackCaptureId: String, groupId: String, groupTitle: String, dayIso: String,
                itemReceipts: [IntakeUndoReceipt], committedAtMs: Int64) {
        self.stackCaptureId = stackCaptureId
        self.groupId = groupId
        self.groupTitle = groupTitle
        self.dayIso = dayIso
        self.itemReceipts = itemReceipts
        self.committedAtMs = committedAtMs
    }

    public func isUndoable(nowMs: Int64) -> Bool {
        let age = nowMs - committedAtMs
        return age >= 0 && age < IntakeCommit.undoWindowMs
    }

    public var undoClosesAtMs: Int64 { committedAtMs + IntakeCommit.undoWindowMs }
}

public enum IntakeGroupCommitResult: Sendable, Equatable {
    case committed(IntakeGroupUndoReceipt)
    case alreadyLogged
    case notTakeable
}
