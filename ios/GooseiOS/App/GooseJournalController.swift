import GooseCore
import Foundation
import GooseAppState
import GooseBiohack
import Observation
import StrandAnalytics
import StrandCore
import WhoopStore

/// A write's commit, once admitted: `.partial` when its first record was stored but a follow-on one was not.
enum GooseWriteResult: Equatable, Sendable {
    case saved
    case failed(String)
    case partial(String)
}

typealias GooseWrite = Task<GooseWriteResult, Never>

private struct GoosePartialWrite: Error {
    let message: String
}

/// A just-logged dose that can still be taken back.
struct GooseUndoReceipt: Identifiable, Sendable, Equatable {
    var id: String {
        if let deletedOperationId { return "deleted|\(deletedOperationId)" }
        if let mealId { return mealId }
        if let mealRemovalId { return mealRemovalId }
        if let workoutStartTs, let workoutSport { return "workout|\(workoutStartTs)|\(workoutSport)" }
        if let skippedSlotKey { return "skip|\(skippedSlotKey)" }
        if !stackDoseIds.isEmpty { return "stack|\(stackDoseIds.joined(separator: "|"))" }
        return doseId
    }
    let doseId: String
    let label: String
    let at: Date
    /// Whose data it was done in: `.demo` in sample data. It goes with the sample, and is undone nowhere else.
    let source: GooseDataMode
    let mealId: String?
    let workoutStartTs: Int?
    let workoutSport: String?
    /// The strap the workout was written under (`WorkoutKey`).
    let workoutDeviceId: String?
    /// The Undo of a workout that was typed (`GooseStoreCoordinator.undoable`). A recorded one has none: it is taken back by a delete, which can
    /// be undone itself.
    let undoId: String?
    let skippedSlotKey: String?
    /// The Undo of a delete, of a dose or of anything in the strap's store, or of a workout that was changed.
    let deletedOperationId: String?
    /// Always empty since a deleted night has `deletedOperationId`. `RootTabView` still asks for it.
    var deletedNight: [UndoTap] { [] }
    /// Every dose of one saved stack: a single Undo takes them all back. Empty for anything else.
    let stackDoseIds: [String]
    /// What a tap on Take stored, so its Undo goes back through the core.
    let taken: GooseTaken?
    /// A removed meal, which Undo puts back with its doses.
    let mealRemovalId: String?
    let uptimeMs: Int64

    init(doseId: String, label: String, at: Date, source: GooseDataMode, mealId: String? = nil,
         workoutStartTs: Int? = nil, workoutSport: String? = nil, workoutDeviceId: String? = nil,
         undoId: String? = nil, skippedSlotKey: String? = nil,
         deletedOperationId: String? = nil, stackDoseIds: [String] = [], taken: GooseTaken? = nil,
         mealRemovalId: String? = nil, uptimeMs: Int64? = nil) {
        self.doseId = doseId
        self.label = label
        self.at = at
        self.source = source
        self.mealId = mealId
        self.workoutStartTs = workoutStartTs
        self.workoutSport = workoutSport
        self.workoutDeviceId = workoutDeviceId
        self.undoId = undoId
        self.skippedSlotKey = skippedSlotKey
        self.deletedOperationId = deletedOperationId
        self.stackDoseIds = stackDoseIds
        self.taken = taken
        self.mealRemovalId = mealRemovalId
        // A caller supplying only a live date may be handing back an already aged receipt.
        self.uptimeMs = uptimeMs ?? Self.uptime(at: at, now: GooseClock.live().commitInstant())
    }

    /// Convert the age in the originating session to uptime once. Expiry then uses only the monotonic clock.
    private static func uptime(at: Date, now: Date) -> Int64 {
        SheetSpec.uptimeMs - Int64((now.timeIntervalSince(at) * 1_000).rounded())
    }

    init(deleted: UndoableOperation, source: GooseDataMode, now: Date) {
        let at = Date(timeIntervalSince1970: Double(deleted.madeAtMs) / 1_000)
        self.init(doseId: "", label: GooseFormatter.deleted(deleted.name), at: at, source: source,
                  deletedOperationId: deleted.id, uptimeMs: Self.uptime(at: at, now: now))
    }

    init(changed: UndoableOperation, source: GooseDataMode, now: Date) {
        let at = Date(timeIntervalSince1970: Double(changed.madeAtMs) / 1_000)
        self.init(doseId: "", label: GooseFormatter.savedNotice(changed.name), at: at, source: source,
                  deletedOperationId: changed.id, uptimeMs: Self.uptime(at: at, now: now))
    }

    /// A meal removal from before a restart keeps only the remainder of its 15 minutes.
    init(removal: MealRemoval, source: GooseDataMode, now: Date) {
        let at = Date(timeIntervalSince1970: Double(removal.madeAtMs) / 1_000)
        self.init(doseId: "", label: removal.sentence, at: at, source: source,
                  mealRemovalId: removal.id, uptimeMs: Self.uptime(at: at, now: now))
    }
}

/// `@Observable` controller owning journal writes (doses, skips, undo receipts, food, workouts),
/// write-in-flight serialization, error visibility, and piezo/haptic feedback.
@MainActor
@Observable
final class GooseJournalController {
    enum JournalSegment: Sendable { case doses, food, behaviours }
    /// Undo stays offered this long after a log (`DoseCaptureRecord` 15-minute window).
    nonisolated static let undoWindow: TimeInterval = 15 * 60

    struct WriteContext {
        /// Whose data shows: `.demo` for the sample person's.
        let mode: GooseDataMode
        let modeGeneration: UInt64
        let isSwitchingSample: Bool
        /// Nil while no page has anything to show.
        let bundleMode: GooseDataMode?
        /// The stores of what shows. A write goes there and nowhere else.
        let store: GooseStoreCoordinator
        let presentBundle: GooseSnapshotBundle?
        let prefs: GooseAppPrefs
        let now: Date
    }

    private(set) var receipts: [GooseUndoReceipt] = []
    private(set) var inlineUndoReceiptIds: Set<String> = []
    private(set) var journalSegment: JournalSegment = .doses
    private(set) var writing = false
    private(set) var writeError: (source: GooseDataMode, message: String)?
    private var sampleWriteError: String?
    @ObservationIgnored private var journalWriteTask: GooseWrite?

    @ObservationIgnored var readContext: () -> WriteContext
    @ObservationIgnored var onRefresh: () -> Void

    var visibleWriteError: String? {
        readContext().mode == .demo ? sampleWriteError : writeError?.message
    }

    init(readContext: @escaping () -> WriteContext, onRefresh: @escaping () -> Void) {
        self.readContext = readContext
        self.onRefresh = onRefresh
    }

    func selectJournalSegment(_ segment: JournalSegment) {
        journalSegment = segment
    }

    func awaitInFlightWrite() async {
        _ = await journalWriteTask?.value
    }

    func clearDemoState() {
        let removed = Set(receipts.filter { $0.source == .demo }.map(\.id))
        receipts.removeAll { $0.source == .demo }
        inlineUndoReceiptIds.subtract(removed)
        sampleWriteError = nil
    }

    func clearLiveReceipts() {
        inlineUndoReceiptIds.subtract(receipts.filter { $0.source == .live }.map(\.id))
        receipts.removeAll { $0.source == .live }
    }

    // MARK: - Piezo

    func play(_ patch: GoosePiezoPatch) {
        let prefs = readContext().prefs
        let sound = prefs.soundEnabled, haptics = prefs.hapticsEnabled
        guard sound || haptics else { return }
        Task { await GoosePiezoPlayer.shared.play(patch, soundEnabled: sound, hapticsEnabled: haptics) }
    }

    func playPhaseBeat(isPrimary: Bool, soundEnabled: Bool, hapticsEnabled: Bool) {
        guard soundEnabled || hapticsEnabled else { return }
        let epoch = GoosePiezoPlayer.shared.playbackEpoch
        Task {
            await GoosePiezoPlayer.shared.playPhaseBeat(
                isPrimary: isPrimary,
                soundEnabled: soundEnabled,
                hapticsEnabled: hapticsEnabled,
                epoch: epoch
            )
        }
    }

    func stopPhasePlayback() {
        _ = GoosePiezoPlayer.shared.advancePlaybackEpoch()
        Task { await GoosePiezoPlayer.shared.stopAll() }
    }

    // MARK: - Journal Writes

    func clearInlineUndoReceipts(_ ids: Set<String>) {
        inlineUndoReceiptIds.subtract(ids)
    }

    /// Takes every slot of a due stack in one write with one Undo. `vials`, by schedule id, are the ones the card showed, and
    /// `shown`, by slot key, what it said of each dose (`TodaySnapshot.shownDoses`). It has no default: with nothing shown the core
    /// stores nothing. `takenFromVial` has the slot keys of which the user said yes to "Was it taken from this vial?".
    func takeAll(_ slots: [GooseDueCheckIn], vials: [String: IntakeLotDecision] = [:], shown: [String: ShownDose],
                 takenFromVial: Set<String> = [], source: GooseDataMode, onReceipt: @escaping @MainActor (GooseUndoReceipt) -> Void) -> GooseWrite? {
        guard !slots.isEmpty, readContext().presentBundle != nil else { return nil }
        let atMs = nowMs
        func words(_ names: [String]) -> String { names.count == 1 ? names[0] : "\(names.count) doses: \(names.joined(separator: ", "))" }
        let label = words(slots.map { compoundName($0.compoundId) })
        return write(source: source, failure: "\(label) \(slots.count == 1 ? "was" : "were") not logged") { [weak self, generation = readContext().modeGeneration] store, mode in
            let taken = try await store.takeDue(slots, vials: vials, shown: shown, takenFromVial: takenFromVial, atMs: atMs)
            // The receipt names what was stored: a slot taken elsewhere, or of an unknown compound, is left out by the core.
            let stored = words(taken.group.itemReceipts.map(\.compoundName))
            let receipt = GooseUndoReceipt(doseId: taken.doseIds.count == 1 ? taken.doseIds[0] : "", label: stored, at: Date(timeIntervalSince1970: Double(atMs) / 1_000), source: mode,
                                           stackDoseIds: taken.doseIds.count == 1 ? [] : taken.doseIds, taken: taken, uptimeMs: SheetSpec.uptimeMs)
            try self?.checkSession(store, generation)
            self?.inlineUndoReceiptIds.insert(receipt.id)
            self?.receipts.append(receipt)
            onReceipt(receipt)
            guard taken.doseIds.count == slots.count else {
                throw GoosePartialWrite(message: "\(taken.doseIds.count) of \(slots.count) logged: \(stored)")
            }
            return nil
        }
    }

    /// Reverses every receipt inside ONE write and ONE snapshot refresh.
    func undoAll(_ stackReceipts: [GooseUndoReceipt], within window: TimeInterval = GooseDueRules.undoWindow) -> GooseWrite? {
        guard let first = stackReceipts.first, stackReceipts.allSatisfy({ $0.source == readContext().mode }) else { return nil }
        let undoneAt = nowMs, windowMs = Int64((window * 1_000).rounded())
        return write(source: first.source, failure: "Undo of \(first.label) failed") { [weak self, generation = readContext().modeGeneration] store, _ in
            var undone = 0
            for receipt in stackReceipts {
                try self?.checkSession(store, generation)
                let elapsedMs = SheetSpec.uptimeMs - receipt.uptimeMs
                guard elapsedMs >= -1_000, elapsedMs < windowMs else { continue }
                guard try await Self.takeBack(receipt, store: store, nowMs: undoneAt) else { continue }
                undone += 1
                try self?.checkSession(store, generation)
                self?.receipts.removeAll { $0.source == receipt.source && $0.id == receipt.id }
            }
            if undone == 0 {
                throw GooseStoreError.notFound
            }
            if undone < stackReceipts.count {
                throw GoosePartialWrite(message: "\(undone) of \(stackReceipts.count) undone")
            }
            return nil
        }
    }

    private func compoundName(_ id: String) -> String {
        readContext().presentBundle?.compounds.spec(id)?.name ?? GooseSnapshotStore.compoundName(id)
    }

    /// The app's clock, by which a due dose is taken and taken back.
    private var nowMs: Int64 { Int64((readContext().now.timeIntervalSince1970 * 1_000).rounded(.down)) }

    /// Takes back the doses of one receipt, all of them in one step.
    private static func takeBack(_ receipt: GooseUndoReceipt, store: GooseStoreCoordinator, nowMs: Int64) async throws -> Bool {
        if let taken = receipt.taken { return try await store.undoTaken(taken, nowMs: nowMs) }
        if !receipt.stackDoseIds.isEmpty { return try await store.undoStack(doseIds: receipt.stackDoseIds) }
        return try await store.undo(doseId: receipt.doseId)
    }

    func skip(_ slot: GooseDueCheckIn, source: GooseDataMode) -> GooseWrite? {
        guard readContext().presentBundle != nil else { return nil }
        let label = compoundName(slot.compoundId)
        return write(source: source, failure: "\(label) was not skipped") { store, mode in
            guard try await store.skip(slot) else { return nil }
            return GooseUndoReceipt(doseId: "", label: "\(label) skipped", at: store.clock(), source: mode, skippedSlotKey: slot.slotKey, uptimeMs: SheetSpec.uptimeMs)
        }
    }

    func logDose(_ record: GooseDoseRecord, source: GooseDataMode, label: String? = nil, past: GoosePastInstant? = nil,
                 allowsToday: Bool = false) -> GooseWrite? {
        if let past, record.takenAtEpochSec != past.epochSec || pastRefusal(past, source: source, allowsToday: allowsToday) != nil {
            return nil
        }
        let label = (label ?? compoundName(record.compoundId)) + Self.pastDoseSuffix(past)
        return write(source: source, failure: "\(label) was not logged") { store, mode in
            GooseUndoReceipt(doseId: try await store.log(record, past: past), label: label, at: store.clock(), source: mode, uptimeMs: SheetSpec.uptimeMs)
        }
    }

    nonisolated static func pastSuffix(_ past: GoosePastInstant?) -> String {
        past.map { " at \(GooseEntryTime.clock($0.hour, $0.minute)) on \(GooseFormat.isoDay($0.day.description))" } ?? ""
    }

    private nonisolated static func pastDoseSuffix(_ past: GoosePastInstant?) -> String {
        guard let past, let zone = PkZone.identifier(past.zoneId),
              let time = GooseFormatter.repeatedDoseTime(past.epochSec, zone: zone, loggedOffsetSec: past.offsetSec)
        else { return pastSuffix(past) }
        return " at \(time) on \(GooseFormat.isoDay(past.day.description))"
    }

    func pastRefusal(_ past: GoosePastInstant, source: GooseDataMode, allowsToday: Bool = false) -> String? {
        GooseEntryTime.refusal(past, mode: .live, now: readContext().now, allowsToday: allowsToday)
    }

    func undo(_ receipt: GooseUndoReceipt, within window: TimeInterval = GooseDueRules.undoWindow) -> GooseWrite? {
        guard receipt.source == readContext().mode else { return nil }
        let undoneAt = nowMs, windowMs = Int64((window * 1_000).rounded())
        // An Undo of a meal, a workout or a night goes to the strap's store.
        let meal = receipt.mealRemovalId != nil || receipt.mealId != nil
        let strapStore = meal || receipt.workoutStartTs != nil || receipt.deletedOperationId.map(CanBeUndone.isOfTheStrap) == true
        return write(source: receipt.source, failure: "Undo of \(receipt.label) failed",
                     otherwise: strapStore ? GooseRecordWords.notTaken : GooseFormatter.journalNotWritten,
                     finishDuringSwitch: meal) { [weak self, generation = readContext().modeGeneration] store, _ in
            let elapsedMs = SheetSpec.uptimeMs - receipt.uptimeMs
            guard elapsedMs >= 0, elapsedMs < windowMs else { throw GooseStoreError.notFound }
            if let removal = receipt.mealRemovalId {
                try await store.putBackMeal(removal)
            } else if let mealId = receipt.mealId {
                // One call for all that the tap saved: the typed dose goes with the meal, or both stay.
                guard try await store.takeBackMeal(id: mealId, typed: receipt.doseId) else {
                    throw GooseStoreError.notFound
                }
            } else if let undoId = receipt.undoId ?? receipt.deletedOperationId.flatMap({ CanBeUndone.isOfTheStrap($0) ? $0 : nil }) {
                try await store.undo(operationId: undoId)
            } else if let workoutStartTs = receipt.workoutStartTs, let workoutSport = receipt.workoutSport {
                _ = try await store.deleteWorkout(WorkoutKey(deviceId: receipt.workoutDeviceId ?? GooseStrapLink.canonicalDeviceId,
                                                             startTs: workoutStartTs, sport: workoutSport))
            } else if let skippedSlotKey = receipt.skippedSlotKey {
                guard try await store.undoSkip(slotKey: skippedSlotKey) else {
                    throw GooseStoreError.notFound
                }
            } else if let deletedOperationId = receipt.deletedOperationId {
                guard try await store.restoreDeletedDose(id: receipt.doseId, operationId: deletedOperationId) else {
                    throw GooseStoreError.notFound
                }
            } else {
                guard try await Self.takeBack(receipt, store: store, nowMs: undoneAt) else { throw GooseStoreError.notFound }
            }
            try self?.checkSession(store, generation, draining: meal ? receipt.source : nil)
            self?.receipts.removeAll { $0.source == receipt.source &&
                ($0.id == receipt.id || (receipt.mealId != nil && !$0.doseId.isEmpty && $0.doseId == receipt.doseId)) }
            return nil
        }
    }

    /// Puts back everything one tap did, by the core's own list (`GooseStoreCoordinator.undoable`), also after the app was closed.
    /// Everything that shows is read again after it, and the widget.
    func undo(_ operation: UndoableOperation) -> GooseWrite? {
        write(source: readContext().mode, failure: "Undo of \(operation.name.isEmpty ? "that" : operation.name) failed") { [weak self, generation = readContext().modeGeneration] store, _ in
            try await store.undo(operationId: operation.id)
            try self?.checkSession(store, generation)
            self?.receipts.removeAll { $0.deletedOperationId == operation.id || $0.undoId == operation.id }
            return nil
        }
    }

    /// `keepOverlap`: the user was asked about another workout in those hours, and keeps both. `replacing`: a stored workout that is
    /// changed, instead of a new one.
    func logWorkout(_ typed: CoreWrite.TypedWorkout, keepOverlap: Bool = false, replacing old: WorkoutKey? = nil, source: GooseDataMode,
                    past: GoosePastInstant? = nil, allowsToday: Bool = false) -> GooseWrite? {
        if let past, Int64(typed.start) != past.epochSec || pastRefusal(past, source: source, allowsToday: allowsToday) != nil {
            return nil
        }
        let label = typed.sport + Self.pastSuffix(past)
        let failure = old == nil ? "\(label) was not logged" : "\(typed.sport) was not changed"
        return write(source: source, failure: failure, otherwise: GooseRecordWords.notTaken) { store, mode in
            let undoId = UndoTap.newId()
            let key = try await store.logWorkout(typed, keepOverlap: keepOverlap, replacing: old, past: past, undoId: undoId)
            if old != nil {
                // An edit that changed nothing has no entry, and so no Undo. A list that cannot be read fails no edit that is saved.
                let entry = try? await store.undoable().first { $0.id == undoId }
                return entry.map { GooseUndoReceipt(changed: $0, source: mode, now: store.clock()) }
            }
            return GooseUndoReceipt(doseId: "", label: label, at: store.clock(), source: mode, workoutStartTs: key.startTs,
                                    workoutSport: key.sport, workoutDeviceId: key.deviceId, undoId: undoId, uptimeMs: SheetSpec.uptimeMs)
        }
    }

    /// Ends the running workout, now or at the `ended` the user gave for one too long to end now. A second Finish finds
    /// none and saves nothing. `keepShort`: the user was asked about a workout of under a minute, and keeps it.
    func finishWorkout(_ workout: GooseRunningWorkout, sport: String, keepShort: Bool, ended: Date? = nil) -> GooseWrite? {
        let end = ended ?? readContext().now
        return write(source: readContext().mode, failure: "\(sport) was not saved, and is still running", otherwise: GooseRecordWords.notTaken) { store, mode in
            guard let key = try await workout.finish(sport: sport, at: end, keepShort: keepShort, in: store) else { return nil }
            return GooseUndoReceipt(doseId: "", label: key.sport, at: store.clock(), source: mode, workoutStartTs: key.startTs,
                                    workoutSport: key.sport, workoutDeviceId: key.deviceId, uptimeMs: SheetSpec.uptimeMs)
        }
    }

    /// Food capture has already written both stores. Publish only the completed, admitted
    /// operation here. Undo uses the same takeBackMeal path as a journal meal.
    func publishCapturedMeal(_ result: MealReceipt, for request: FoodCommitRequest,
                             source: GooseDataMode, past: GoosePastInstant?) {
        let context = readContext()
        guard !context.isSwitchingSample, context.mode == source,
              request.generation == Int64(context.modeGeneration), result.generation == request.generation,
              result.operationId == request.operationId, result.pendingDoseId == nil,
              let mealId = result.mealId, !mealId.isEmpty, let name = result.savedName,
              let uptime = result.completedUptimeMs,
              !receipts.contains(where: { $0.source == source && $0.mealId == mealId }) else { return }
        receipts.append(GooseUndoReceipt(doseId: result.typedDoseId ?? "", label: name + Self.pastSuffix(past),
                                         at: context.store.clock(), source: source, mealId: mealId, uptimeMs: uptime))
    }

    func commitMeal(draftId: String? = nil, _ entry: GooseFoodEntry, caffeine: GooseDoseRecord?, source: GooseDataMode,
                    past: GoosePastInstant? = nil) -> GooseWrite? {
        if let past, entry.loggedAtEpochSec != past.epochSec || (caffeine.map { $0.takenAtEpochSec != past.epochSec } ?? false)
            || pastRefusal(past, source: source) != nil { return nil }
        var mealEntry = entry
        var requestedCaffeine = caffeine
        if var dose = requestedCaffeine, dose.id.isEmpty {
            let base = (draftId?.isEmpty == false ? draftId! : entry.id)
            dose.id = base.isEmpty ? "meal-caffeine-\(nowMs)" : "\(base)-caffeine"
            requestedCaffeine = dose
        }
        mealEntry.typedDose = requestedCaffeine
        return write(source: source, failure: "\(entry.name) was not saved", otherwise: GooseRecordWords.notTaken,
                     finishDuringSwitch: true) { [weak self, generation = readContext().modeGeneration] store, mode in
            let committed = try await store.commitFoodMeal(draftId: draftId, mealEntry, past: past)
            let label = entry.name + Self.pastSuffix(past)
            if let dose = requestedCaffeine {
                if let savedDoseId = committed.typedDoseId {
                    return GooseUndoReceipt(doseId: savedDoseId, label: label, at: store.clock(), source: mode,
                                            mealId: committed.mealId, uptimeMs: SheetSpec.uptimeMs)
                }
                try self?.checkSession(store, generation, draining: mode)
                do {
                    let retriedId = try await store.log(dose, past: past)
                    return GooseUndoReceipt(doseId: retriedId, label: label, at: store.clock(), source: mode,
                                            mealId: committed.mealId, uptimeMs: SheetSpec.uptimeMs)
                } catch is CancellationError {
                    throw CancellationError()
                } catch {
                    try self?.checkSession(store, generation, draining: mode)
                    self?.receipts.append(GooseUndoReceipt(doseId: "", label: label, at: store.clock(), source: mode,
                                                           mealId: committed.mealId, uptimeMs: SheetSpec.uptimeMs))
                    throw GoosePartialWrite(message: "\(entry.name) was saved, but its caffeine was not: \(Self.reason(error))")
                }
            }
            return GooseUndoReceipt(doseId: "", label: label, at: store.clock(), source: mode,
                                    mealId: committed.mealId, uptimeMs: SheetSpec.uptimeMs)
        }
    }

    func logFood(_ entry: GooseFoodEntry, caffeine: GooseDoseRecord?, source: GooseDataMode, past: GoosePastInstant? = nil) -> GooseWrite? {
        commitMeal(draftId: entry.id.isEmpty ? nil : entry.id, entry, caffeine: caffeine, source: source, past: past)
    }

    nonisolated static func caffeineDose(for entry: GooseFoodEntry, mg: Double?) -> GooseDoseRecord? {
        guard let mg, mg > 0, mg.isFinite else { return nil }
        return GooseDoseRecord(id: "", compoundId: PkCompoundCatalog.caffeine.id, amount: mg, unit: .mg,
                               takenAtEpochSec: entry.loggedAtEpochSec, fedState: .fed)
    }

    func applyJournalBehaviour(_ change: BehaviourCheckInFieldChange, dayIso: String, source: GooseDataMode) -> GooseWrite? {
        switch change {
        case .bool(let question, _), .numeric(let question, _):
            guard !question.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        case .dayNote:
            break
        case .addCustom(let record):
            guard !record.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        }
        return write(source: source, failure: "Behaviour check-in did not save", otherwise: GooseRecordWords.notTaken) { store, _ in
            try await store.applyJournalBehaviour(change, dayIso: dayIso)
            return nil
        }
    }

    func setJournalBehaviour(dayIso: String, question: String, answeredYes: Bool?, source: GooseDataMode) -> GooseWrite? {
        applyJournalBehaviour(.bool(question: question, answeredYes: answeredYes), dayIso: dayIso, source: source)
    }

    func commitPendingDose(_ commit: PendingDoseCommit, source: GooseDataMode, past: GoosePastInstant? = nil,
                           allowsToday: Bool = false) -> GooseWrite? {
        if let past, commit.resolvedEpochSec != past.epochSec || pastRefusal(past, source: source, allowsToday: allowsToday) != nil {
            return nil
        }
        let sentence = commit.sentence()
        return write(source: source, failure: "\(sentence) failed") { store, mode in
            let result = try await store.commitPendingDose(commit, past: past)
            let label = Self.undoLabel([commit], past: past)
            return GooseUndoReceipt(doseId: result.doseId, label: label, at: store.clock(), source: mode, uptimeMs: SheetSpec.uptimeMs)
        }
    }

    /// What Undo is about, in the core's words: the dose, or how many and which. A past dose gives its time once, after it.
    nonisolated static func undoLabel(_ commits: [PendingDoseCommit], past: GoosePastInstant?) -> String {
        let doses = PendingDoseCommit.formatReceiptSummary(doses: commits.compactMap { try? $0.event(tapMs: $0.nowMs) })
        let names = commits.count > 1 ? ": " + commits.map(\.draft.compoundName).joined(separator: ", ") : ""
        return doses + names + pastDoseSuffix(past)
    }

    func updateDose(_ record: GooseDoseRecord, note: String? = nil, presentKeys: Set<String>? = nil,
                    source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "Dose change did not save") { store, _ in
            try await store.updateDose(record, note: note, presentKeys: presentKeys)
            return nil
        }
    }

    func deleteDose(id: String, label: String = "Dose", source: GooseDataMode) -> GooseWrite? {
        let opId = "del-undo:\(id):\(nowMs):\(UUID().uuidString)"
        return write(source: source, failure: "Dose could not be removed") { [weak self, generation = readContext().modeGeneration] store, mode in
            guard try await store.deleteDoseForUndo(id: id, operationId: opId) else { return nil }
            try self?.checkSession(store, generation)
            self?.receipts.removeAll { $0.doseId == id && $0.deletedOperationId == nil && $0.mealId == nil }
            return GooseUndoReceipt(doseId: id, label: "Deleted \(label)", at: store.clock(), source: mode, deletedOperationId: opId, uptimeMs: SheetSpec.uptimeMs)
        }
    }

    /// Deletes a dose under the id of its Undo, which the core keeps for 15 minutes (`undoable`). The page that asked says what went, so
    /// there is no receipt, and a receipt of the same dose goes.
    func removeDose(id: String, operationId: String, source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "Not deleted") { [weak self, generation = readContext().modeGeneration] store, _ in
            guard try await store.deleteDoseForUndo(id: id, operationId: operationId) else { throw GooseStoreError.notFound }
            try self?.checkSession(store, generation)
            self?.receipts.removeAll { $0.doseId == id && $0.deletedOperationId == nil && $0.mealId == nil }
            return nil
        }
    }

    /// Changes a saved dose in place, from the row as it is stored now, so a field that no page shows stays as it was. `change` gives the
    /// keys it means, also where it empties one. `takenFromVial` is the user's yes to "Was it taken from this vial?".
    /// `refused` gets the core's reason when it does not save the change.
    func editDose(id: String, takenFromVial: Bool, source: GooseDataMode, refused: @escaping @MainActor @Sendable (DoseRefusal) -> Void,
                  _ change: @escaping @Sendable (inout DoseEvent) -> Set<String>) -> GooseWrite? {
        write(source: source, failure: "Not saved") { store, _ in
            do {
                try await store.withJournal(.liveJournal) { journal, _ in
                    guard var dose = try await journal.getDoseById(id) else { throw GooseStoreError.notFound }
                    let keys = change(&dose)
                    _ = try await journal.updateDose(dose, presentKeys: keys, takenFromVial: takenFromVial ? [id] : [])
                }
            } catch {
                if let refusal = DoseRefusal(error) { refused(refusal) }
                throw error
            }
            return nil
        }
    }

    /// Ends the program a schedule belongs to (`BiohackStore.endProgram`): no dose of it after now, and one Undo.
    func endProgram(of record: GooseScheduleRecord, source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "Program was not ended") { store, _ in
            try await store.endProgram(of: record)
            return nil
        }
    }

    /// The vial of a form, saved with the dose it draws: one tap, one Undo (`BiohackStore.saveVial`).
    func saveVial(_ draft: VialDraft, expectedRevision: UInt64? = nil) -> GooseWrite? {
        write(source: readContext().mode, failure: "Vial was not saved") { store, _ in
            _ = try await store.saveVial(draft, expectedRevision: expectedRevision)
            return nil
        }
    }

    func reconstituteVial(_ input: ReconstituteVialInput) -> GooseWrite? {
        write(source: readContext().mode, failure: "Vial was not saved") { store, _ in
            _ = try await store.reconstituteVial(input)
            return nil
        }
    }

    func commitPendingStack(_ commits: [PendingDoseCommit], stackName: String?, source: GooseDataMode,
                            past: GoosePastInstant? = nil, allowsToday: Bool = false) -> GooseWrite? {
        if let past, (commits.contains { $0.resolvedEpochSec != past.epochSec } || pastRefusal(past, source: source, allowsToday: allowsToday) != nil) {
            return nil
        }
        return write(source: source, failure: "Stack did not save") { store, mode in
            // The doses and the recipe are saved together or not at all.
            let outcome = try await store.commitPendingStack(commits, stackName: stackName, past: past)
            return Self.stackReceipt(outcome.results, commits: commits, past: past, source: mode, at: store.clock(), taken: outcome.taken)
        }
    }

    /// One receipt for every dose of a saved stack, so one Undo takes the whole stack back (DOSES-098).
    nonisolated static func stackReceipt(_ results: [(doseId: String, sentence: String)], commits: [PendingDoseCommit],
                                         past: GoosePastInstant?, source: GooseDataMode, at: Date, taken: GooseTaken? = nil) -> GooseUndoReceipt? {
        guard let first = results.first else { return nil }
        guard results.count > 1 else {
            return GooseUndoReceipt(doseId: first.doseId, label: undoLabel(commits, past: past), at: at, source: source, taken: taken, uptimeMs: SheetSpec.uptimeMs)
        }
        return GooseUndoReceipt(doseId: "", label: undoLabel(commits, past: past),
                                at: at, source: source, stackDoseIds: results.map(\.doseId), taken: taken, uptimeMs: SheetSpec.uptimeMs)
    }

    func editFoodMeal(_ entry: GooseFoodEntry, expectedRevision: Int64? = nil, source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "Meal change did not save", otherwise: GooseRecordWords.notTaken,
              finishDuringSwitch: true) { store, _ in
            _ = try await store.editFoodMeal(entry, expectedRevision: expectedRevision)
            return nil
        }
    }

    func updateFoodMeal(_ entry: GooseFoodEntry, source: GooseDataMode) -> GooseWrite? {
        editFoodMeal(entry, expectedRevision: nil, source: source)
    }

    func mealDeleteHasUndo(source: GooseDataMode) async -> Bool {
        let ctx = readContext()
        guard !ctx.isSwitchingSample, let bundleMode = ctx.bundleMode, source == ctx.mode || source == bundleMode else {
            return false
        }
        return await ctx.store.mealDeleteHasUndo()
    }

    func mealDeleteHasUndo() async -> Bool { await mealDeleteHasUndo(source: readContext().mode) }

    func deleteFoodMeal(id: String, source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "Meal could not be removed", otherwise: GooseRecordWords.notTaken,
              finishDuringSwitch: true) { store, mode in
            let gone = try await store.deleteFoodMeal(id: id)
            // The meal is gone. That nothing brings its doses back is said where a write says what it could not do.
            if let words = gone.noUndo { throw GoosePartialWrite(message: words) }
            return gone.removal.map { GooseUndoReceipt(removal: $0, source: mode, now: store.clock()) }
        }
    }

    /// At the start: the doses that meals give, for what a stop, a restore or the update left, and the Undo of every
    /// removed meal whose 15 minutes are not over.
    func finishMealDoses(in store: GooseStoreCoordinator) async {
        await store.settleMealDosesAtStart()
        let activeSource = readContext().mode
        for removal in await store.openMealRemovals() where !receipts.contains(where: { $0.mealRemovalId == removal.id }) {
            receipts.append(GooseUndoReceipt(removal: removal, source: activeSource, now: store.clock()))
        }
    }

    func saveFoodRecipe(mealId: String, entryIds: [String]? = nil, expectedRevision: Int64? = nil, source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "Recipe could not be saved", otherwise: GooseRecordWords.notTaken,
              finishDuringSwitch: true) { store, _ in
            _ = try await store.saveFoodRecipe(mealId: mealId, entryIds: entryIds, expectedRevision: expectedRevision)
            return nil
        }
    }

    func saveFoodRecipe(from entry: GooseFoodEntry, source: GooseDataMode) -> GooseWrite? {
        saveFoodRecipe(mealId: entry.id, expectedRevision: nil, source: source)
    }

    func logNap(startTs: Int, endTs: Int, source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "Nap was not saved", otherwise: GooseRecordWords.notTaken) { store, _ in
            try await store.logNap(startTs: startTs, endTs: endTs)
            return nil
        }
    }

    func commitSleep(_ target: SleepEditTarget, intent: SleepEditIntent, generation: UInt64, actionId: String) -> GooseWrite? {
        let context = readContext()
        guard context.mode == target.source, context.modeGeneration == target.session,
              context.store.id == target.storeId else { return nil }
        return write(source: target.source, failure: "The night was not saved", otherwise: GooseRecordWords.notTaken) { store, mode in
            let operation = try await store.commitSleep(target.ref, intent: intent, zone: target.zone.identifier,
                                                        expected: generation, actionId: actionId)
            if case .delete = intent { return GooseUndoReceipt(deleted: operation, source: mode, now: store.clock()) }
            return GooseUndoReceipt(changed: operation, source: mode, now: store.clock())
        }
    }

    func editSleepStages(night: NightRef?, stages: [StageSegment], source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "The stages were not saved", otherwise: GooseRecordWords.notTaken) { store, _ in
            try await store.editSleepStages(night: night, stages: stages)
            return nil
        }
    }

    func undoSleepEdit(night: NightRef?, source: GooseDataMode) -> GooseWrite? {
        write(source: source, failure: "The edit was not undone", otherwise: GooseRecordWords.notTaken) { store, _ in
            try await store.undoSleepEdit(night: night)
            return nil
        }
    }

    func deleteNight(_ night: NightRef, source: GooseDataMode) -> GooseWrite? {
        delete(source, failure: "The night was not deleted") { try await $0.deleteNight(night) }
    }

    func deleteWorkout(_ key: WorkoutKey, source: GooseDataMode) -> GooseWrite? {
        let actionId = UUID().uuidString
        return delete(source, failure: "The workout was not deleted") { try await $0.deleteWorkout(key, actionId: actionId) }
    }

    func deleteRecording(id: String, source: GooseDataMode) -> GooseWrite? {
        delete(source, failure: "The recording was not deleted") { try await $0.deleteRecording(id: id) }
    }

    func deleteOwnFood(id: String, source: GooseDataMode) -> GooseWrite? {
        delete(source, failure: "The food was not deleted", finishDuringSwitch: true) { try await $0.deleteOwnFood(id: id) }
    }

    /// Deletes one thing from the strap's store at once. The receipt offers its Undo, and "Can be undone" has it too.
    private func delete(_ source: GooseDataMode, failure: String, finishDuringSwitch: Bool = false,
                        _ work: @escaping @MainActor (GooseStoreCoordinator) async throws -> UndoableOperation?) -> GooseWrite? {
        write(source: source, failure: failure, otherwise: GooseRecordWords.notTaken, finishDuringSwitch: finishDuringSwitch) { store, mode in
            guard let operation = try await work(store) else { return nil }
            return GooseUndoReceipt(deleted: operation, source: mode, now: store.clock())
        }
    }

    private func isCurrent(_ store: GooseStoreCoordinator, _ generation: UInt64) -> Bool {
        let current = readContext()
        return !current.isSwitchingSample && current.modeGeneration == generation && current.store === store
    }

    private func checkSession(_ store: GooseStoreCoordinator, _ generation: UInt64, draining mode: GooseDataMode? = nil) throws {
        try Task.checkCancellation()
        let current = readContext()
        guard current.modeGeneration == generation else { throw CancellationError() }
        // During a switch the page store is inert. Sources waits for this task before replacing
        // the session, so an admitted Food write can finish on its captured coordinator.
        if current.isSwitchingSample {
            guard mode == current.mode else { throw CancellationError() }
        } else if current.store !== store {
            throw CancellationError()
        }
    }

    /// The one way in for a write from a page. It goes to the stores that show, and the receipt says whose they are. `source` is what
    /// the page names as its own: its bundle's mode, or whose data shows. Over the sample both mean the sample. Over the user's
    /// own data there is only `.live`, so nothing that names the sample is ever saved there.
    ///
    /// `otherwise` is what a failure without words of its own says (`reason`). A write to the strap's store passes its own.
    func write(source: GooseDataMode, failure: String, otherwise: String = GooseFormatter.journalNotWritten,
               finishDuringSwitch: Bool = false,
               _ work: @escaping @MainActor (GooseStoreCoordinator, GooseDataMode) async throws -> GooseUndoReceipt?) -> GooseWrite? {
        let ctx = readContext()
        guard !ctx.isSwitchingSample, let bundleMode = ctx.bundleMode, source == ctx.mode || source == bundleMode, !writing else { return nil }
        writing = true
        let store = ctx.store, session = ctx.mode
        let generation = ctx.modeGeneration
        let task = Task<GooseWriteResult, Never> { [weak self] in
            defer {
                self?.journalWriteTask = nil
                self?.writing = false
                if self?.isCurrent(store, generation) == true { self?.onRefresh() }
            }
            guard let self else { return .failed("\(failure): cancelled") }
            do {
                let draining = finishDuringSwitch ? session : nil
                try self.checkSession(store, generation, draining: draining)
                let receipt = try await work(store, session)
                try self.checkSession(store, generation, draining: draining)
                if let receipt { self.receipts.append(receipt) }
                self.recordWriteError(nil, source: session)
                return .saved
            } catch let partial as GoosePartialWrite {
                if self.isCurrent(store, generation) && !Task.isCancelled {
                    self.recordWriteError(partial.message, source: session)
                }
                return .partial(partial.message)
            } catch is CancellationError {
                return .failed("\(failure): cancelled")
            } catch {
                let message = "\(failure): \(Self.reason(error, in: self.readContext().presentBundle, otherwise: otherwise))"
                if self.isCurrent(store, generation) && !Task.isCancelled {
                    self.recordWriteError(message, source: session)
                }
                return .failed(message)
            }
        }
        journalWriteTask = task
        return task
    }

    private func recordWriteError(_ message: String?, source: GooseDataMode) {
        if source == .demo { sampleWriteError = message }
        else { writeError = message.map { (source, $0) } }
    }

    /// Why a save did not happen, in words for the page: the one way from an error of the journal to a page. The text of an error from
    /// the core or from SQLite is for the log. A page has words that were written for it, or the formatter's sentence, which is
    /// `otherwise`: a page that could not be read passes `journalNotRead`.
    ///
    /// `bundle` names the owner's own compounds, which a refused dose may carry only by id, and tells two vials of one name apart.
    nonisolated static func reason(_ error: Error, in bundle: GooseSnapshotBundle? = nil,
                                   otherwise: String = GooseFormatter.journalNotWritten) -> String {
        let ns = error as NSError
        if ns.domain == "GRDB.DatabaseError", [5, 6].contains(ns.code & 0xff) { return "The store was busy with another save." }
        if let words = GooseRecordWords.refusal(error, zone: bundle?.timeZone ?? .autoupdatingCurrent) { return words }
        // The core refuses a whole save for one dose, and says which, which vial and why.
        if let refusal = DoseRefusal(error) {
            let words = refusal.words(among: bundle?.vials ?? [])
            let name = refusal.compoundId.flatMap { bundle?.compounds.spec($0)?.name } ?? refusal.compoundName
            return name.map { "\($0): \(words)" } ?? words
        }
        // Not refused: the store itself failed on this dose.
        CoreAnalysis.PassLog.append("biohack: failed: \(error)")
        if let failed = error as? DoseStackCommitError { return "\(failed.compoundName): \(otherwise)" }
        if let refused = error as? PkInvalidArgument, refused.isForTheUser { return refused.message }
        if let store = error as? BiohackStoreError { return store.hold?.message ?? otherwise }
        return (error as? LocalizedError)?.errorDescription ?? otherwise
    }

    func liveReceipts(at now: Date) -> [GooseUndoReceipt] {
        let currentMode = readContext().mode
        return receipts.filter {
            $0.source == currentMode && $0.mealId == nil && $0.workoutStartTs == nil && $0.skippedSlotKey == nil
                && $0.deletedOperationId.map(CanBeUndone.isOfTheStrap) != true
                && now.timeIntervalSince($0.at) < Self.undoWindow
        }
    }
}
