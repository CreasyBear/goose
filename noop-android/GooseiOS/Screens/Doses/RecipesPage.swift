import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

/// The shell's route still has the old name.
typealias StackRecipesSheetView = RecipesPage

/// The recipes: page type 5. Each is a section with its doses, as the core finds them today, and one button that opens the Log sheet with
/// them. Nothing is saved from this page but a change of a recipe itself. The twin of `RecipesPage.kt`.
struct RecipesPage: View {
    /// The day the page shows, by the capture bar's own rule: a recipe opened from a past day logs on that day
    /// (DOSES-074). Nil while that day loads.
    static func captureTarget(_ model: GooseAppModel) -> GooseEntryTarget? {
        GooseCaptureContext.resolve(tab: .journal, segment: .doses, model: model)?.request?.target
    }

    struct Recipe: Identifiable, Sendable {
        let stored: StackRecipeRecord
        /// Every item, in its order, and why one of them cannot be logged as it stands.
        let doses: [RecipeDose]
        var id: String { stored.id }
    }

    private struct Read: Sendable {
        let recipes: [Recipe]
        let programsRunning: Int
        let deleted: Set<String>

        static let empty = Read(recipes: [], programsRunning: 0, deleted: [])
    }

    private struct Row: Identifiable {
        let recipeId: String
        /// Nothing while the list is read, and when it could not be.
        let dose: RecipeDose?
        var id: String { "\(recipeId)#\(dose?.index ?? 0)" }
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @State private var read = RecoveryRead<Read>.loading
    @State private var editing: Recipe?
    @State private var tries = 0

    init(initialEditing: Recipe? = nil) {
        _editing = State(initialValue: initialEditing)
    }

    private var bundle: GooseSnapshotBundle? { model.presentBundle }

    var body: some View {
        GooseLibraryPage(
            header: GooseHeader(title: "Recipes", back: GooseAction(label: "Back") { dismiss() },
                                trailing: .action(GooseAction(label: "New recipe", enabled: canLog) { log(nil) }, icon: .plus)),
            card: {
                if read.hasFailed {
                    GooseCard(title: "Your recipes did not load", lines: ["Goose could not read them from the phone. They are still there."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                                  read = .loading
                                  tries += 1
                              }, kind: .main)])
                }
            },
            groups: groups,
            row: { row($0) },
            empty: {
                if read.answer != nil {
                    GooseEmptyState(title: "No recipes", sentence: "Put two doses in a stack and tap Save as recipe. It is then listed here.",
                                    button: GooseAction(label: "Log dose", enabled: canLog) { log(nil) })
                        .accessibilityIdentifier("stackRecipes.empty")
                }
            },
            related: (read.answer?.recipes.isEmpty == false ? [another] : []) + [GooseSection("Related") {
                GooseListRow(title: "Programs", kind: .link(read.answer.map { $0.programsRunning == 0 ? "None" : GooseFormatter.running($0.programsRunning) })) {
                    navigator?.path.append(ProgramsRoute())
                }
                .accessibilityIdentifier("stackRecipes.programs")
                GooseListRow(title: "All compounds", kind: .link(read.answer.flatMap { loaded in
                    bundle.map { GooseFormatter.count($0.compounds.allSpecs.filter { !loaded.deleted.contains($0.id) }.count) }
                })) { navigator?.path.append(CompoundsRoute()) }
                    .accessibilityIdentifier("stackRecipes.compounds")
            }]
        )
        .task(id: "\(model.bundleSerial)|\(model.mode.rawValue)|\(tries)") { await load() }
        .sheet(item: $editing) { recipe in
            RecipeForm(recipe: recipe, taken: (read.answer?.recipes ?? []).filter { $0.id != recipe.id }.map(\.stored.name)) { editing = nil }
                .modifier(GooseJournalEditorHold(visible: true))
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
        }
        .accessibilityIdentifier("sheet.stackRecipes")
    }

    private func load() async {
        let next: RecoveryRead<Read>
        // A picture of a fixture has no journal behind it.
        if model.isFixtureLaunch { next = .done(.empty) } else {
            let time = model.sessionSnapshot(), now = time.epochSeconds, zone = bundle?.inputs.today.zone.pkZone ?? .timeZone(time.zone)
            do {
                next = .done(try await model.readJournal { journal in
                    var recipes: [Recipe] = []
                    for stored in try await journal.listStackRecipes(activeOnly: true) {
                        recipes.append(Recipe(stored: stored, doses: try await RecipeDoses.look(stored, store: journal, atSec: now, zone: zone)))
                    }
                    let running = try await journal.programOverview(nowEpochSec: now, zone: zone).filter { $0.stands == .running }.count
                    let deleted = try await journal.deletedCompoundIds()
                    return Read(recipes: recipes, programsRunning: running, deleted: deleted)
                })
            } catch { next = .notLoaded }
        }
        if !Task.isCancelled { read = next }
    }

    // MARK: Rows

    private var groups: [GooseLibraryGroup<Row>] {
        guard let recipes = read.answer?.recipes else { return [GooseLibraryGroup("Recipes", items: [Row(recipeId: "waiting", dose: nil)])] }
        return recipes.map { recipe in
            GooseLibraryGroup(recipe.stored.name, count: recipe.doses.count, action: GooseAction(label: "Edit", spoken: "Edit \(recipe.stored.name)") { editing = recipe },
                              opensPage: true, items: recipe.doses.map { Row(recipeId: recipe.id, dose: $0) }, note: { logButton(recipe) })
        }
    }

    @ViewBuilder private func row(_ row: Row) -> some View {
        if let dose = row.dose {
            let amount = GooseFormatter.amount(dose.quantity.amount, unit: dose.quantity.unit)
            GooseListRow(title: dose.compoundName ?? GooseAppModel.compoundName(dose.compoundId), detail: GooseFormatter.route(dose.route), note: Self.problem(dose),
                         mark: bundle.map { RecoveryBoard.mark(JournalPage.canonical(dose.compoundId), $0) }, kind: .value(.value(amount))) {
                navigator?.path.append(DoseRoute(compoundId: dose.compoundId))
            }
            .accessibilityIdentifier("stackRecipes.dose.\(row.id)")
        } else {
            GooseListRow(title: "Recipes", kind: .reading(read.hasFailed ? .missing(.notLoaded) : .loading))
        }
    }

    static func problem(_ dose: RecipeDose) -> String? {
        switch dose.problem {
        case nil: nil
        case .compoundGone: "It is not in your library any more"
        case .unitDoesNotFit: GooseFormatter.refusal(.unitMismatch)
        case .onlyVialExpired: GooseFormatter.refusal(.expiredLot)
        }
    }

    /// It opens the Log sheet, where each injection still asks for its vial and its site, and where the save is.
    private func logButton(_ recipe: Recipe) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            GooseButton(label: GooseFormatter.button(.log, doses: recipe.doses.count), kind: .secondary, enabled: canLog,
                        spoken: "\(GooseFormatter.button(.log, doses: recipe.doses.count)), \(recipe.stored.name)") { log(recipe.id) }
                .accessibilityIdentifier("stackRecipes.row.\(recipe.id)")
            GooseText("Opens the Log sheet with these doses. Nothing is saved before you log them there.", role: .detail)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
        }
        .padding(.top, GooseSpacing.s8)
    }

    private var canLog: Bool { Self.captureTarget(model) != nil && !model.writing }

    private func log(_ recipeId: String?) {
        guard let target = Self.captureTarget(model) else { return }
        navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .dose, recipeId: recipeId))
    }

    private var another: GooseSection {
        GooseSection("Make another", rows: {}, above: {
            GooseText("Log two or more doses together, then choose Save as recipe.", role: .body)
        })
    }
}
