import GooseAppState
import GooseBiohack
import SwiftUI

/// Shared bar row and dot line aliases kept for Doses supply pages (`GooseBarRow` and `GooseDotLine` in `GooseListRow.swift`).
typealias SupplyBarRow<Under: View> = GooseBarRow<Under>
typealias SupplyDotLine = GooseDotLine

/// What the notice after a tap on these pages says, by the core's own list of what can be undone, with its one Undo.
@MainActor
enum SupplyNotices {
    /// `kind` is what the core calls the thing: `vial`, `program`, `recipe`. `changes` are what else the tap did, and
    /// `telling` what the core's own count says of that.
    static func saved(_ kind: String, in model: GooseAppModel, board: GooseNoticeBoard?, title: String? = nil, changes: [String] = [],
                      telling: (UndoableOperation) -> [String] = { _ in [] }) async {
        await model.settle()
        guard let operation = try? await model.undoable().first(where: { $0.kind.hasPrefix("\(kind).") }) else {
            if let title { board?.show(title: title, detail: changes.isEmpty ? nil : changes.joined(separator: ". ")) }
            return
        }
        board?.show(id: operation.id, title: title ?? JournalUndo.title(operation, zone: .timeZone(.autoupdatingCurrent)),
                    detail: GooseFormatter.withUndo(changes + telling(operation)), undo: { await DoseNotices.undo(operation.id, in: model, board: board) })
    }
}

extension View {
    /// The pages of compounds and programs that a row pushes by value. The shell gives every tab's stack this one line.
    func supplyRoutes() -> some View {
        navigationDestination(for: CompoundsRoute.self) { _ in CompoundsPage() }
            .navigationDestination(for: ProgramsRoute.self) { _ in ProgramsPage() }
            .navigationDestination(for: ProgramRoute.self) { ProgramPage(programId: $0.id) }
            .navigationDestination(for: CalendarProgramRoute.self) { DosesCalendarScreen(program: $0) }
    }
}
