import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

/// All compounds, pushed by value.
struct CompoundsRoute: Hashable {}

/// What the journal says about compounds that no snapshot holds.
struct CompoundsRead: Sendable {
    /// Deleted by the user. They are still there for the doses that name them, and no list offers them.
    let deleted: Set<String>
    /// By compound, when its last dose was taken.
    let lastTaken: [String: Int64]

    static let empty = CompoundsRead(deleted: [], lastTaken: [:])

    static func read(_ journal: SqliteBiohackStore) async throws -> CompoundsRead {
        var last: [String: Int64] = [:]
        for dose in try await journal.listAllDoses() {
            let id = JournalPage.canonical(dose.compoundId)
            last[id] = max(last[id] ?? .min, dose.takenAtEpochSec)
        }
        return CompoundsRead(deleted: try await journal.deletedCompoundIds(), lastTaken: last)
    }
}

/// Every compound there is: page type 5. The ones the user takes or added stand first. A compound opens what Goose knows of it. The twin of
/// `CompoundsPage.kt`.
struct CompoundsPage: View {
    private enum Item: Identifiable {
        case compound(PkCompoundSpec)
        case waiting

        var id: String {
            switch self {
            case .compound(let spec): spec.id
            case .waiting: "waiting"
            }
        }
    }

    enum Opened: Identifiable {
        /// A new one, with the name that was searched for.
        case new(name: String)
        case compound(PkCompoundSpec)

        var id: String {
            switch self {
            case .new: "new"
            case .compound(let spec): spec.id
            }
        }
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @State private var read = RecoveryRead<CompoundsRead>.loading
    @State private var search = ""
    @State private var opened: Opened?
    @State private var tries = 0

    init(initialOpened: Opened? = nil) {
        _opened = State(initialValue: initialOpened)
    }

    private var bundle: GooseSnapshotBundle? { model.presentBundle }
    private var zone: PkZone { bundle?.inputs.today.zone.pkZone ?? .timeZone(model.sessionSnapshot().zone) }
    private var words: String { search.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        let all = offered
        GooseLibraryPage(
            header: GooseHeader(title: "All compounds", back: GooseAction(label: "Back") { dismiss() },
                                trailing: .action(GooseAction(label: "Add compound", enabled: read.answer != nil) { opened = .new(name: "") }, icon: .plus)),
            finder: {
                if all != nil {
                    GooseField(label: "Search", text: search, placeholder: "Search compounds", kind: .search, onPage: true,
                               id: "compounds.search") { search = $0 }
                        .accessibilityIdentifier("compounds.search")
                }
            },
            card: {
                if read.hasFailed {
                    GooseCard(title: "Your compounds did not load", lines: ["Goose could not read them from the phone. They are still there."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                                  read = .loading
                                  tries += 1
                              }, kind: .main)])
                }
            },
            groups: groups(all),
            row: { row($0) },
            empty: {
                if all != nil {
                    GooseEmptyState(title: "No compound by that name", sentence: "Add it once, and it can be logged now and found next time.",
                                    button: GooseAction(label: "Add compound") { opened = .new(name: words) })
                        .accessibilityIdentifier("compounds.none")
                }
            }
        )
        .task(id: "\(model.bundleSerial)|\(model.mode.rawValue)|\(tries)") { await load() }
        .sheet(item: $opened) { opened in
            sheet(opened)
                .modifier(GooseJournalEditorHold(visible: true))
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
        }
        .accessibilityIdentifier("screen.compounds")
    }

    private func load() async {
        let next: RecoveryRead<CompoundsRead>
        if model.isFixtureLaunch { next = .done(CompoundsRead.empty) } else {
            do { next = .done(try await model.readJournal { try await CompoundsRead.read($0) }) } catch { next = .notLoaded }
        }
        if !Task.isCancelled { read = next }
    }

    // MARK: Rows

    /// The compounds a list offers, or nothing while it is not known which the user deleted.
    private var offered: [PkCompoundSpec]? {
        guard let answer = read.answer, let bundle else { return nil }
        return bundle.compounds.allSpecs.filter { !answer.deleted.contains($0.id) }
    }

    private func groups(_ all: [PkCompoundSpec]?) -> [GooseLibraryGroup<Item>] {
        guard let all else { return [GooseLibraryGroup("Compounds", items: [.waiting])] }
        let found = words.isEmpty ? all : all.filter { spec in
            spec.name.localizedCaseInsensitiveContains(words) || spec.aliases.contains { $0.localizedCaseInsensitiveContains(words) }
        }
        let taken = read.answer?.lastTaken ?? [:]
        func takenAt(_ spec: PkCompoundSpec) -> Int64? { taken[JournalPage.canonical(spec.id)] }
        // The one taken last is on top, then those that were added and never taken.
        let own = found.filter { takenAt($0) != nil || $0.category == .custom }.sorted {
            (takenAt($0) ?? .min, $1.name) > (takenAt($1) ?? .min, $0.name)
        }
        let rest = found.filter { spec in !own.contains { $0.id == spec.id } }
        return [("Yours", own), ("In Goose", rest)].compactMap { title, specs in
            specs.isEmpty ? nil : GooseLibraryGroup(title, count: specs.count, items: specs.map { .compound($0) })
        }
    }

    @ViewBuilder private func row(_ item: Item) -> some View {
        switch item {
        case .waiting: GooseListRow(title: "Compounds", kind: .reading(read.hasFailed ? .missing(.notLoaded) : .loading))
        case .compound(let spec):
            let last = read.answer?.lastTaken[JournalPage.canonical(spec.id)].map { DoseDueSlots.logicalDay(nowSec: $0, zone: zone) }
            // Unlogged catalogue compounds in "In Goose" carry no leading mark, keeping titles flush-left.
            let mark = last != nil ? bundle.map { RecoveryBoard.mark(spec.id, $0) } : nil
            GooseListRow(title: spec.name, detail: GooseFormatter.onBoardRow(route: spec.defaultRoute, halfLifeHours: spec.halfLifeHours, lastDose: last,
                                                                            zone: zone, today: model.today),
                         mark: mark, kind: .link()) { opened = .compound(spec) }
                .accessibilityIdentifier("compounds.\(spec.id)")
        }
    }

    // MARK: One compound

    @ViewBuilder private func sheet(_ opened: Opened) -> some View {
        switch opened {
        case .new(let name):
            NewCompoundSheet(name: name, open: { self.opened = .compound($0) }, close: { self.opened = nil })
        case .compound(let spec):
            CompoundSheet(spec: spec, hasDoses: read.answer?.lastTaken[JournalPage.canonical(spec.id)] != nil, log: log(spec), openDoses: {
                self.opened = nil
                navigator?.path.append(DoseRoute(compoundId: spec.id))
            }, close: { self.opened = nil })
        }
    }

    /// Opens the Log sheet with this compound chosen there, as a tap on it in the sheet's own search would.
    private func log(_ spec: PkCompoundSpec) -> (() -> Void)? {
        guard let target = RecipesPage.captureTarget(model) else { return nil }
        return {
            self.opened = nil
            var entry = QuickLogDraft(target: target, now: model.sessionNow())
            let taken = bundle.map(JournalPage.allDoses) ?? []
            entry.dose.choose(spec, habit: CompoundHabit(compoundId: spec.id, doses: taken.map { DoseDueSlots.DoseEvidence($0) }, spec: spec))
            navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .dose, held: entry))
        }
    }
}
