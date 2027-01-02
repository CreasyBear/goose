import GooseAppState
import GooseBiohack
import SwiftUI

/// Both the main Log button and the confirmation for a large dose refer to the same choice.
private func doseLogAction(_ label: String, for commits: [PendingDoseCommit], enabled: Bool = true,
                           run: @escaping @MainActor () -> Void) -> GooseAction {
    let when = commits.first.flatMap { commit -> String? in
        guard case .at(let moment) = commit.draft.when else { return nil }
        return GooseFormatter.repeatedDoseTime(moment, zone: commit.zone)
    }
    return GooseAction(label: label, spoken: when.map { "\(label), \($0)" }, enabled: enabled, run: run)
}

/// Pinned at the bottom of the Log sheet: everything the button saves, then the buttons.
/// Sentence-Commit Safety Law: the lines are the core's (`PendingDoseCommit.savedLines`), over every `PendingDoseCommit` the entry makes
/// now, and a tap saves that entry read again at the tap, so only the clock can differ between the two.
struct QuickLogCommitBar: View {
    let offer: QuickLogOffer
    /// What the save does besides, in lines of their own: a compound that is in it twice, a due dose it fills, a recipe it keeps.
    var notes: [String] = []
    /// The day the doses are listed under, when that is not the date they were taken on.
    var listedUnder: PkLocalDate?
    let today: PkLocalDate
    let problem: String?
    let pending: Bool
    /// The page cannot save anything now, whatever is in it. `problem` says why.
    var isShut = false
    /// "Add to stack", or "Add another". Nothing while no dose is being set.
    let add: GooseAction?
    /// The vial of the dose being set cannot give it, or several can. Only the Vial pane has the way forward, so the button opens it.
    let openVials: (() -> Void)?
    let save: () -> Void

    var body: some View {
        GooseSheetFooter(lines: pending || !isShut ? lines : [], problem: problem, buttons: buttons, working: pending)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("quickLog.footer")
    }

    private var commits: [PendingDoseCommit] {
        switch offer {
        case .dose(let commit): [commit]
        case .stack(let commits): commits
        case .blocked, .asksIfTaken: []
        }
    }

    private var lines: [String] { Self.lines(commits, notes: notes, listedUnder: listedUnder, today: today) }

    /// Everything that a save of `commits` stores, as it stands above the button and in a question whose button saves.
    static func lines(_ commits: [PendingDoseCommit], notes: [String], listedUnder: PkLocalDate?, today: PkLocalDate) -> [String] {
        guard !commits.isEmpty else { return [] }
        let saved = PendingDoseCommit.savedLines(commits)
        return (listedUnder.map { GooseFormatter.savedLines(saved, listedUnder: $0, today: today) } ?? saved) + notes
    }

    private var buttons: [GooseSheetButton] {
        [add.map { GooseSheetButton(action: $0, kind: .secondary) }, GooseSheetButton(action: main, kind: .main, identifier: "quickLog.commit")].compactMap { $0 }
    }

    private var main: GooseAction {
        if let openVials, !isShut { return GooseAction(label: "Choose a vial", run: openVials) }
        switch offer {
        case .dose(let commit): return doseLogAction(GooseFormatter.button(.log, amount: commit.savedDose.amount), for: [commit], enabled: !isShut, run: save)
        case .stack(let commits): return doseLogAction(GooseFormatter.button(.log, doses: commits.count), for: commits, enabled: !isShut, run: save)
        case .asksIfTaken: return GooseAction(label: "Check a vial", enabled: !isShut, run: save)
        case .blocked(let reason): return GooseAction(label: reason, enabled: false) {}
        }
    }
}

/// What the sheet asks before it goes on. Each takes the place of the footer, and the safe answer is the main button.
enum QuickLogQuestion {
    /// Amounts of 5 times the usual dose or more. It never refuses one.
    static func large(_ amounts: [GooseLargeAmount], commits: [PendingDoseCommit], saved: [String], log: @escaping @MainActor () -> Void,
                      change: @escaping @MainActor () -> Void) -> GooseSheetQuestion {
        let one = amounts.count == 1 ? amounts[0] : nil
        return GooseSheetQuestion(
            title: one?.title ?? GooseFormatter.severalFarAbove(amounts.count),
            sentences: amounts.count == 1 ? ["Nothing is logged yet."] : amounts.map(\.title) + ["Nothing is logged yet."],
            compare: one.map { large in
                let commit = commits.first { $0.draft.compoundName == large.name && $0.draw != nil }
                return [
                    GooseSheetCompare(label: "Usual", shown: .value(GooseLargeAmount.readout(large.large.usual)),
                                      line: commit?.draw?.with(large.large.usual).map { drawn($0).sentence }),
                    GooseSheetCompare(label: "Typed now", shown: .value(GooseLargeAmount.readout(large.typed)),
                                      line: commit?.draw.map { drawn($0).sentence }),
                ]
            } ?? [],
            saved: saved,
            buttons: [
                GooseSheetButton(action: doseLogAction(commits.count == 1 ? GooseFormatter.button(.log, amount: commits[0].savedDose.amount)
                                                        : GooseFormatter.button(.log, doses: commits.count), for: commits, run: log), kind: .secondary),
                GooseSheetButton(action: GooseAction(label: GooseLargeAmountQuestion.change, run: change), kind: .main),
            ]
        )
    }

    /// Goose counts the vial of a stacked dose as past its last day, or as holding too little for all of them.
    static func taken(from vial: String, why: String, yes: @escaping @MainActor () -> Void, no: @escaping @MainActor () -> Void) -> GooseSheetQuestion {
        GooseSheetQuestion(
            title: GooseFormatter.takenQuestion(vial),
            sentences: [why, "The count of a vial is Goose's estimate. Nothing is logged yet."],
            buttons: [
                GooseSheetButton(action: GooseAction(label: GooseFormatter.tookFromButton(vial), run: yes), kind: .secondary),
                GooseSheetButton(action: GooseAction(label: "Keep editing", run: no), kind: .main),
            ]
        )
    }

    /// The form of a new vial, asked about by itself: the doses of the sheet stay.
    static func vial(discard: @escaping @MainActor () -> Void, keep: @escaping @MainActor () -> Void) -> GooseSheetQuestion {
        GooseSheetQuestion(
            title: GooseAskFirstWords.discardTitle("this vial"),
            sentences: [GooseAskFirstWords.notSavedYet],
            buttons: [
                GooseSheetButton(action: GooseAction(label: GooseAskFirstWords.discard, run: discard), kind: .destructive),
                GooseSheetButton(action: GooseAction(label: GooseAskFirstWords.keepEditing, run: keep), kind: .main),
            ]
        )
    }

    static func close(_ entry: QuickLogDraft, vials: [String], discard: @escaping @MainActor () -> Void,
                      keep: @escaping @MainActor () -> Void) -> GooseSheetQuestion {
        let doses = max(1, entry.saving.count)
        return GooseSheetQuestion(
            title: "Close without logging?",
            sentences: [GooseFormatter.closeWithoutLogging(doses: doses, vials: vials)],
            buttons: [
                GooseSheetButton(action: GooseAction(label: GooseFormatter.discardButton(doses: doses), run: discard), kind: .destructive),
                GooseSheetButton(action: GooseAction(label: "Keep editing", run: keep), kind: .main),
            ]
        )
    }

    /// A draw of the core with the vial and the strength it belongs to.
    static func drawn(_ draw: PendingSyringeDraw, vial: String? = nil) -> GooseDraw {
        GooseFormatter.draw(units: draw.units, milliliters: draw.milliliters, vial: vial ?? draw.lotLabel, strength: draw.strength.perMl,
                            strengthUnit: draw.strength.unit)
    }
}
