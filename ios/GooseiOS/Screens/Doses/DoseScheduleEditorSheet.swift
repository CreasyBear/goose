import GooseAppState
import GooseBiohack
import GooseCore
import struct StrandCore.GooseClock
import SwiftUI
import UIKit

typealias GooseScheduleError = GooseCore.ScheduleEditorError

extension GooseAppModel {
    /// The schedules `bundle`'s source holds: the store's rows or the sample scenario's with this session's edits.
    func schedules(for bundle: GooseSnapshotBundle) -> [GooseScheduleRecord] {
        bundle.inputs.today.schedules
    }

    /// Today's open slots for the present `bundle`.
    func dueCheckIns(for bundle: GooseSnapshotBundle) -> [GooseDueCheckIn] {
        bundle.today.dueCheckIns
    }

    func saveProgram(_ draft: ProgramDraft, records: [GooseScheduleRecord], source: GooseDataMode, expectedRevision: UInt64? = nil) -> GooseWrite? {
        let name = records.first.map { Self.compoundName($0.compoundId) } ?? "new"
        return write(source: source, failure: "The \(name) schedule was not saved") { store, mode in
            try await store.saveProgram(draft, records: records, mode: mode, expectedRevision: expectedRevision)
            return nil
        }
    }

    /// Deletes the program `record` belongs to, or the schedule alone when it belongs to none.
    func deleteProgram(of record: GooseScheduleRecord, source: GooseDataMode, expectedRevision: UInt64? = nil) -> GooseWrite? {
        let base = presentBundle?.inputs.today.schedules ?? []
        return write(source: source, failure: "The \(Self.compoundName(record.compoundId)) schedule was not deleted") { store, mode in
            try await store.deleteProgram(of: record, mode: mode, sampleBase: base, expectedRevision: expectedRevision)
            return nil
        }
    }
}

/// A compound of the owner's own, as typed in the program form. Nothing is filled in for them.
struct GooseOwnCompoundDraft: Equatable, Sendable {
    /// Made with the form. The core makes the compound's id from it, so the same form saved twice is one compound.
    let requestId = UUID().uuidString.lowercased()
    var name = ""
    /// Blank when it is not known: the compound then has no curve.
    var halfLife = ""
    var unit: DoseUnit?
    var route: Route?
    /// In `unit`. Blank when there is no usual dose.
    var usual = ""

    private var typedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var typedHalfLife: String { halfLife.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: ",", with: ".") }
    private var typedUsual: String { usual.trimmingCharacters(in: .whitespaces) }
    /// The usual dose as typed, once it is a number above zero and has a unit.
    var usualDose: DoseQuantity? { unit.flatMap { DoseAmountEntry(text: typedUsual, unit: $0).quantity } }
    private var hours: Double? { Double(typedHalfLife).flatMap { $0.isFinite && $0 > 0 ? $0 : nil } }

    /// What the core is asked to add, or nil while the form lacks something the core needs.
    var compound: NewCompound? {
        guard let unit, let route, typedHalfLife.isEmpty || hours != nil, typedUsual.isEmpty || usualDose != nil else { return nil }
        return NewCompound(requestId: requestId, name: typedName, unit: unit, route: route, halfLifeHours: hours, usualAmount: usualDose?.amount)
    }

    /// Why this cannot be saved, or nil. What the form lacks, then the core's own words (`NewCompound.spec`).
    var problem: String? {
        if typedName.isEmpty { return "Enter a name." }
        if !typedHalfLife.isEmpty, hours == nil { return "Enter a half-life above zero, or leave it blank." }
        if unit == nil { return "Choose a unit." }
        if route == nil { return "Choose a route." }
        if !typedUsual.isEmpty, usualDose == nil { return "Enter a usual dose above zero, or leave it blank." }
        do {
            _ = try compound?.spec()
            return nil
        } catch {
            return GooseJournalController.reason(error)
        }
    }
}

/// Pins the journal before the first read. A failed read can be retried against that same session.
/// The page has no store, clock or command authority.
struct ProgramEditorHost: View {
    let start: ProgramEditorStart
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @Environment(\.dismiss) private var dismiss

    @State private var context: GooseCaptureWriteContext?
    @State private var openedZone: String?
    @State private var read: ProgramEditorRead?
    @State private var opened: ProgramEditorDraft?
    @State private var route: ProgramEditorStart?
    @State private var progress: ProgramEditorPresentation.Progress?
    private var pending: Bool { progress != nil }
    @State private var failure: String?
    @State private var attempts = 0
    @State private var keyboardOpen = false
    @State private var added: CompoundAdded?
    @State private var removing: String?
    @State private var asking: GooseLargeAmountQuestion?
    @State private var confirmation: ProgramEditorDraft?

    private var current: GooseSnapshotBundle? {
        guard let bundle = context?.currentBundle(in: model), bundle.timeZone.identifier == openedZone else { return nil }
        return bundle
    }
    private var stale: Bool { !model.isFixtureLaunch && current == nil }
    private var unavailable: String { "The data source changed. Close this form and reopen it." }

    var body: some View {
        Group {
            if let read, let route {
                ProgramEditorPage(start: route, read: presentation(read), send: send)
                    .id(route)
            } else if let failure {
                GooseCapturePage(title: "Programs", dismiss: { dismiss() }, settings: {
                    GooseProblemLine(text: failure)
                }, footer: {
                    GooseButton(label: context != nil && stale ? "Close" : "Try again", kind: .main) {
                        if context != nil && stale { dismiss() } else { attempts += 1 }
                    }
                })
            } else {
                ProgressView()
            }
        }
        .task(id: attempts) { await load() }
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillShowNotification)) { _ in keyboardOpen = true }
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillHideNotification)) { _ in keyboardOpen = false }
        .interactiveDismissDisabled(pending)
        .alert("Change this program?", isPresented: Binding(get: { removing != nil },
                set: { if !$0 { removing = nil } }), presenting: removing) { _ in
            Button("Change", role: .destructive) { confirm() }
            Button(GooseAskFirstWords.keep, role: .cancel) { confirmation = nil }
        } message: { Text($0) }
        .asksAboutLargeAmount($asking) { confirm() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.schedule")
    }

    private func presentation(_ read: ProgramEditorRead) -> ProgramEditorPresentation {
        let bundle = model.isFixtureLaunch ? model.presentBundle : current
        let compounds = bundle?.compounds ?? GooseCompoundResolver()
        let rows = read.schedules.map { record in
            ProgramEditorPresentation.Row(id: record.id, title: compounds.spec(record.compoundId)?.name ?? CompoundName.unknown,
                detail: bundle.map { JournalPage.listLine(record, in: $0) } ?? GooseFormatter.noValue)
        }
        let target = read.schedules.first { $0.id == read.scheduleId }
        let names = target.map { selected in
            rows.filter { row in
                row.id == selected.id || (selected.programId != nil && read.schedules.contains {
                    $0.id == row.id && $0.programId == selected.programId
                })
            }.map(\.title).joined(separator: ", ")
        }
        let suggestions = bundle.map {
            GooseUsualDoses.rank(doses: $0.inputs.substances.doses, nowEpochSec: read.nowEpochSec,
                                  timeZone: $0.timeZone, limit: 3)
        } ?? []
        return ProgramEditorPresentation(snapshot: read, opened: opened, rows: rows, compounds: compounds, added: added,
            suggestions: suggestions, keyboardOpen: keyboardOpen,
            slots: bundle?.compoundSlots ?? [:], timeZone: bundle?.timeZone ?? .gmt,
            deleteName: names, progress: progress, writable: !stale && !model.isFixtureLaunch && !pending && !model.writing,
            failure: stale ? unavailable : failure)
    }

    private func load() async {
        guard read == nil, let bundle = model.presentBundle else {
            if read == nil { failure = GooseFormatter.journalNotRead }
            return
        }
        failure = nil
        if context == nil {
            context = .bind(target: .present(model.mode), model: model)
            openedZone = bundle.timeZone.identifier
        }
        let now = model.sessionSnapshot().epochSeconds, zone = bundle.inputs.today.zone, initial = start
        do {
            let result: ProgramEditorRead
            if model.isFixtureLaunch {
                result = try ProgramEditorRead(start: initial, revision: 0, nowEpochSec: bundle.today.nowEpochSec,
                                               zone: zone, programs: [], schedules: bundle.inputs.today.schedules)
            } else {
                guard !stale else { failure = unavailable; return }
                result = try await model.readJournal { journal in
                    let revision = try await journal.journalRevision()
                    return try await GooseCore.programEditor(.init(journal: journal, nowEpochSec: now, zone: zone,
                                                                 revision: revision, start: initial))
                }
            }
            try Task.checkCancellation()
            guard !stale else { failure = unavailable; return }
            opened = result.draft
            read = result
            route = initial
        } catch is CancellationError {
            return
        } catch let error as ScheduleEditorError {
            failure = error.localizedDescription
        } catch {
            failure = GooseJournalController.reason(error, otherwise: GooseFormatter.journalNotRead)
        }
    }

    private func send(_ intent: ProgramEditIntent) {
        guard !pending, let read else { return }
        switch intent {
        case .close: dismiss()
        case .finishTyping:
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
        case .open(let next):
            do {
                self.read = try ProgramEditorRead(start: next, revision: read.revision, nowEpochSec: read.nowEpochSec,
                                                  zone: read.zone, programs: read.programs, schedules: read.schedules)
                failure = nil
                opened = self.read?.draft
                route = next
            } catch { failure = GooseAppModel.reason(error) }
        case .add(let compound): add(compound, read: read)
        case .save(let draft): save(draft, confirmed: false)
        case .delete:
            guard let record = read.schedules.first(where: { $0.id == read.scheduleId }) else { return }
            commit(deleting: record) { source in
                model.deleteProgram(of: record, source: source, expectedRevision: read.revision)
            }
        }
    }

    private func confirm() {
        guard let confirmation else { return }
        self.confirmation = nil
        save(confirmation, confirmed: true)
    }

    private func save(_ draft: ProgramEditorDraft, confirmed: Bool) {
        guard let read, let bundle = current, !pending, read.editableReason == nil,
              read.scheduleId == draft.base.id else { failure = unavailable; return }
        let stored = read.schedules.first { $0.id == read.scheduleId }
        do {
            let records = try draft.records(replacing: stored, now: read.nowEpochSec, zone: read.zone.pkZone,
                                            compounds: bundle.compounds)
            if !confirmed {
                let removed = stored.flatMap(draft.removes(from:)).map { "Changing this removes \($0). Logged doses stay." }
                let large = GooseLargeAmount.inProgram(records, replacing: stored,
                    history: JournalPage.allDoses(bundle), compounds: bundle.compounds)
                if let question = GooseLargeAmountQuestion(large, verb: "Save", also: removed) {
                    confirmation = draft
                    asking = question
                    return
                }
                if let removed {
                    confirmation = draft
                    removing = removed
                    return
                }
            }
            let command = try draft.programDraft(of: records, replacing: stored, zoneId: bundle.timeZone.identifier)
            commit { source in
                model.saveProgram(command, records: records, source: source, expectedRevision: read.revision)
            }
        } catch { failure = GooseAppModel.reason(error) }
    }

    // Only the current journal can issue the program's Undo. Reading the combined history
    // here also waits for strap work and can return just the strap half on a journal error.
    private func programHistory() async throws -> [UndoableOperation] {
        let now = model.sessionSnapshot().epochMillis
        return try await model.readJournal { journal in
            try await journal.undoable(nowMs: now).filter { $0.kind.hasPrefix("program.") }
        }
    }

    private func commit(deleting record: GooseScheduleRecord? = nil,
                        write: @escaping @MainActor (GooseDataMode) -> GooseWrite?) {
        guard !pending, let context, current != nil else { failure = unavailable; return }
        let deletingName = record.flatMap { current?.compounds.spec($0.compoundId)?.name }
        progress = .checking
        failure = nil
        Task { @MainActor in
            defer { progress = nil }
            do {
                let previous = Set(try await programHistory().map(\.id))
                try Task.checkCancellation()
                guard current != nil, let operation = write(context.session) else {
                    failure = stale ? unavailable : GooseFormatter.journalNotWritten
                    return
                }
                progress = record == nil ? .saving : .deleting
                switch await operation.value {
                case .failed(let message), .partial(let message): failure = message
                case .saved:
                    guard current != nil else { return }
                    progress = .closing
                    dismiss()
                    await model.settle()
                    guard current != nil else { return }
                    let changes = try await programHistory().filter { !previous.contains($0.id) }
                    guard changes.count == 1, let change = changes.first, current != nil else { return }
                    let title = record == nil ? "Program saved" : GooseFormatter.deletedProgram(deletingName ?? change.name)
                    let stay = change.counts["loggedDoses"].flatMap(GooseFormatter.dosesStay)
                    let board = notices, owner = model
                    board?.show(id: change.id, title: title, detail: GooseFormatter.withUndo([stay].compactMap { $0 })) {
                        guard context.currentBundle(in: owner) != nil else { return nil }
                        return await DoseNotices.undo(change.id, in: owner, board: board)
                    }
                }
            } catch { failure = GooseAppModel.reason(error) }
        }
    }

    private func add(_ new: NewCompound, read: ProgramEditorRead) {
        guard let context, current != nil, !pending else { failure = unavailable; return }
        final class Answer { var result: (CompoundAdded, UInt64)? }
        let answer = Answer()
        guard let write = model.write(source: context.session, failure: new.name, { store, _ in
            // Keep the revision check, library write and resulting revision in a single writer lease.
            // A duplicate request can return the original compound without advancing the journal.
            answer.result = try await store.withJournal(.liveJournal) { journal, generation in
                let actual = try await journal.journalRevision()
                guard actual == read.revision else {
                    throw ScheduleEditorError.staleRevision(expected: read.revision, actual: actual)
                }
                try Task.checkCancellation()
                let result = try await journal.addCompound(new)
                let revision = try await journal.journalRevision()
                if revision != actual { await store.onStoreCommitted(generation: generation) }
                return (result, revision)
            }
            return nil
        }) else { failure = GooseFormatter.journalNotWritten; return }
        progress = .adding
        Task { @MainActor in
            defer { progress = nil }
            switch await write.value {
            case .failed(let message), .partial(let message): failure = message
            case .saved:
                guard let (outcome, revision) = answer.result, let route, current != nil else { return }
                do {
                    let refreshed = try await model.readJournal { journal in
                        try await GooseCore.programEditor(.init(journal: journal, nowEpochSec: read.nowEpochSec,
                                                              zone: read.zone, revision: revision, start: route))
                    }
                    guard current != nil, refreshed.schedules == read.schedules else { failure = unavailable; return }
                    self.read = refreshed
                    added = outcome
                    failure = nil
                    if case .exists(let known) = outcome { failure = "\(known.name) is already in the library." }
                } catch { failure = GooseAppModel.reason(error) }
            }
        }
    }
}
