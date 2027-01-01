import GooseAppState
import GooseBiohack
import SwiftUI

/// The panes of the Log sheet. Each names its dose under its title, has one job, and takes the place of the sheet's middle and of its
/// buttons. Nothing is saved from one.
extension QuickLogSheet {
    func pane(_ pane: QuickLogPane, own: Result<PendingDoseCommit, QuickLogRefusal>) -> GooseCapturePane {
        switch pane {
        case .compounds: compoundsPane
        case .newCompound: newCompoundPane
        case .recipes: recipesPane
        case .recipeName: recipeNamePane
        case .route: routePane
        case .site: sitePane
        case .vial: vialPane(own)
        case .newVial: newVialPane
        case .taken: takenPane
        case .more: morePane
        case .release: releasePane
        case .food: foodPane
        }
    }

    private var paneMark: GooseMark? { dose.compoundId.isEmpty ? nil : mark(dose.compoundId) }

    // MARK: All compounds

    private var compoundsPane: GooseCapturePane {
        GooseCapturePane(title: "All compounds", back: { leaveSearch() }, content: { searchField }, sections: foundSections)
    }

    private func leaveSearch() {
        search = ""
        back()
    }

    /// By name or by another name of the same compound. Of the user's own, the core knows no other names.
    private var found: [PkCompoundSpec] {
        let words = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let all = compounds.allSpecs
        guard !words.isEmpty else { return all }
        return all.filter { spec in
            spec.name.localizedCaseInsensitiveContains(words) || spec.aliases.contains { $0.localizedCaseInsensitiveContains(words) }
        }
    }

    /// What the search finds, here and on the sheet as it opens.
    var foundSections: [GooseSection] {
        let found = self.found, words = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let add = GooseSection(rows: {
            GooseListRow(title: "Add a compound", kind: .link(), inSheet: true) {
                ownCompound = GooseOwnCompoundDraft(name: words)
                ownCompoundFailure = nil
                panes.append(.newCompound)
            }
        })
        guard !found.isEmpty else {
            return [GooseSection(rows: {}, above: {
                GooseEmptyState(title: "No compound by that name", sentence: "Add it once, and it can be logged now and found next time.")
            }), add]
        }
        let current = DoseDueSlots.canonicalCompoundId(dose.compoundId)
        return [GooseSection(rows: {
            ForEach(found, id: \.id) { spec in
                GooseListRow(title: spec.name, mark: mark(spec.id),
                             kind: .pick(chosen: DoseDueSlots.canonicalCompoundId(spec.id) == current), inSheet: true) {
                    choose(spec)
                    panes = []
                }
            }
        }), add]
    }

    // MARK: A compound of the user's own

    private var newCompoundPane: GooseCapturePane {
        let problem = ownCompound.problem
        return GooseCapturePane(title: "New compound", back: { back() }, content: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                GooseField(label: "Name", text: ownCompound.name, id: "quickLog.own.name") { ownCompound.name = $0 }
                GooseField(label: "Half-life", text: ownCompound.halfLife, unit: "h", kind: .number, id: "quickLog.own.halfLife") { ownCompound.halfLife = $0 }
                GooseText("With no half-life it is logged without a curve.", role: .detail)
            }
        }, sections: [
            GooseSection("Unit", rows: {
                ForEach(DoseUnit.allCases, id: \.self) { unit in
                    GooseListRow(title: unit.symbol, kind: .pick(chosen: ownCompound.unit == unit), inSheet: true) { ownCompound.unit = unit }
                }
            }),
            GooseSection("Route", rows: {
                ForEach(Route.allCases, id: \.self) { route in
                    GooseListRow(title: GooseFormatter.route(route), kind: .pick(chosen: ownCompound.route == route), inSheet: true) {
                        ownCompound.route = route
                    }
                }
            }),
        ], footer: {
            GooseSheetFooter(lines: [ownCompound.compound?.assumes].compactMap { $0 }, problem: ownCompoundFailure, buttons: [
                GooseSheetButton(action: GooseAction(label: problem.map { $0.hasSuffix(".") ? String($0.dropLast()) : $0 } ?? "Add compound",
                                                     enabled: problem == nil) { addCompound() }, kind: .main),
            ])
        })
    }

    /// Stores it, and only then logs with it. One that has the name already is taken in its place, and nothing is added.
    private func addCompound() {
        guard let new = ownCompound.compound, ownCompound.problem == nil else { return }
        final class Answer { var added: CompoundAdded? }
        let answer = Answer()
        guard let write = model.write(source: source, failure: new.name, { store, _ in
            answer.added = try await store.addCompound(new)
            return nil
        }) else {
            ownCompoundFailure = GooseFormatter.stepDidNotWork
            return
        }
        ownCompoundFailure = nil
        Task {
            switch await write.value {
            case .saved:
                guard let spec = answer.added?.compound else { return }
                choose(spec)
                panes = []
            case .failed(let message), .partial(let message): ownCompoundFailure = message
            }
        }
    }

    // MARK: Recipes

    private var recipesPane: GooseCapturePane {
        let recipes = bundle?.substances.stackRecipes ?? []
        return GooseCapturePane(title: "Recipes", back: { back() }, content: {
            if recipes.isEmpty {
                GooseEmptyState(title: "No recipes", sentence: "Put two doses in a stack and tap Save as recipe. It is then listed here.")
            }
        }, sections: recipes.isEmpty ? [] : [GooseSection(rows: {
            ForEach(recipes, id: \.id) { recipe in
                GooseListRow(title: recipe.name, kind: .link(GooseFormatter.compounds(recipe.itemCount)), inSheet: true) {
                    stageRecipe(recipe)
                    panes = []
                }
            }
        })])
    }

    private var recipeNamePane: GooseCapturePane {
        let name = recipeName.trimmingCharacters(in: .whitespacesAndNewlines)
        return GooseCapturePane(title: "Save as recipe", back: { back() }, content: {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                GooseField(label: "Name", text: recipeName, id: "quickLog.stackName") { recipeName = $0 }
                GooseText("It is saved with these doses, in the same tap.", role: .detail)
            }
        }, footer: {
            GooseSheetFooter(lines: [], buttons: [
                GooseSheetButton(action: GooseAction(label: name.isEmpty ? "Enter a name" : "Use this name", enabled: !name.isEmpty) {
                    entry.stackName = name
                    back()
                }, kind: .main),
            ])
        })
    }

    // MARK: Route

    private var routePane: GooseCapturePane {
        let usual = dose.asksRoute == true ? spec?.defaultRoute : nil
        let routes = (usual.map { [$0] } ?? []) + Route.allCases.filter { $0 != usual }
        return GooseCapturePane(title: "Route", line: paneLine, mark: paneMark, back: { back() }, content: {}, sections: [GooseSection(rows: {
            ForEach(routes, id: \.self) { route in
                GooseListRow(title: GooseFormatter.route(route), detail: route == usual ? "Usual in Goose" : nil,
                             kind: .pick(chosen: dose.asksRoute != true && dose.route == route), inSheet: true) {
                    dose.pickedRoute = route
                    back()
                }
                .accessibilityIdentifier("quickLog.route.\(route.rawValue)")
            }
        })])
    }

    // MARK: Site

    private var sitePane: GooseCapturePane {
        let sites = self.sites
        return GooseCapturePane(title: "Site", line: paneLine, mark: paneMark, back: { back() }, content: {
            GooseText("Longest rested first, all injections counted. A site rests for 7 days.", role: .detail)
        }, sections: [GooseSection(rows: {
            ForEach(sites.rows) { row in
                GooseListRow(title: GooseFormatter.site(row.site.rawValue) ?? row.site.label, detail: row.detail, detailTone: row.isResting ? .middle : .none,
                             kind: .pick(chosen: dose.selectedSite == row.site), inSheet: true) {
                    dose.siteDecision = .confirmed(row.site, source: row.site == sites.suggested ? .acceptedSuggestion : .userPicked)
                    back()
                }
            }
            GooseListRow(title: "Not recorded", detail: "The dose is saved without a site", kind: .pick(chosen: dose.selectedSite == nil),
                         inSheet: true) {
                dose.siteDecision = .notRecorded
                back()
            }
        })])
    }

    // MARK: Vial

    /// One line of the list of vials.
    private struct VialRow: Identifiable {
        let id: String
        let name: String
        let detail: String?
        var note: String?
        /// Why it cannot give the dose. A tap then shows the card and picks nothing.
        var refusal: GooseVialRefusal?
    }

    private func vialPane(_ own: Result<PendingDoseCommit, QuickLogRefusal>) -> GooseCapturePane {
        let rows = vialRows
        let refusal = refusedLotId.flatMap { id in rows.first { $0.id == id }?.refusal } ?? (refusedLotId == nil ? vialRefusal(own) : nil)
        return GooseCapturePane(title: "Vial", line: paneLine, mark: paneMark,
                                action: GooseAction(label: "Add vial", enabled: bundle != nil) { panes.append(.newVial) }, actionIcon: .plus,
                                back: { back() }, card: {
            if let refusal { refusalCard(refusal, rows: rows) }
        }, content: {}, sections: [
            GooseSection(rows: {
                ForEach(rows) { row in
                    GooseListRow(title: row.name, detail: row.detail, detailTone: row.refusal == nil ? .none : .low, note: row.note,
                                 kind: .pick(chosen: row.id == dose.selectedLotId), inSheet: true) {
                        if row.refusal == nil {
                            pick(row.id)
                        } else if row.id == dose.selectedLotId, dose.takenFromVial == true {
                            back()
                        } else {
                            refusedLotId = row.id
                        }
                    }
                    .accessibilityIdentifier("quickLog.vial.\(row.id)")
                }
                GooseListRow(title: "No vial", detail: GooseFormatter.logsWithNoVial(dose.readout),
                             kind: .pick(chosen: dose.selectedLotId == nil && (dose.vialChosen || rows.allSatisfy { $0.refusal != nil })), inSheet: true) {
                    pick(nil)
                }
                .accessibilityIdentifier("quickLog.vial.none")
            }),
        ])
    }

    /// The vials that can give the dose, the one to use first on top, then one that was closed since it was taken, then those that
    /// hold too little or whose last day is over. An empty one, one that is not mixed and one of another compound are not listed.
    private var vialRows: [VialRow] {
        let isKnown = !dose.doseUnknown && dose.entry.quantity != nil
        var rows: [VialRow] = []
        if isKnown {
            rows = usableVials.map { lot in
                let closed = lot.closedDayIso.flatMap(PkLocalDate.init(iso:)).map { GooseFormatter.closedOn($0, today: today) }
                return VialRow(id: lot.lotId, name: vialName(lot.lotId, lot.label),
                               detail: lot.draw.map { QuickLogQuestion.drawn($0).detail }, note: closed ?? mixed(lot.lotId, on: lot.mixedDayIso))
            }
        } else {
            // With no amount there is no draw, and the vial still goes on the record.
            rows = VialRule.inUse(vials, of: dose.compoundId, atSec: takenSec, zone: zone).open.map { lot in
                let draw = GooseFormatter.draw(units: nil, milliliters: nil, vial: lot.label, strength: lot.strength?.perMl, strengthUnit: lot.strength?.unit ?? .mg)
                return VialRow(id: lot.id, name: vialName(lot.id, lot.label), detail: draw.detail(dose: nil),
                               note: mixed(lot.id, on: lot.reconstitutedAtEpochSec.map { DoseDueSlots.logicalDay(nowSec: $0, zone: zone).description }))
            }
        }
        return rows + ownVials.compactMap { lot -> VialRow? in
            guard !rows.contains(where: { $0.id == lot.id }) else { return nil }
            return refusedRow(lot)
        }
    }

    private func refusedRow(_ lot: InventoryLot) -> VialRow? {
        guard lot.remainingAmount > 0, case .refuses(let reason) = VialRule.answer(
            lot, compoundId: dose.compoundId, quantity: dose.doseUnknown ? nil : dose.entry.quantity, route: dose.route, atSec: takenSec,
            presets: presets, zone: zone) else { return nil }
        let name = vialName(lot.id, lot.label), lastDay = VialRule.lastDay(of: lot, zone: zone)
        switch reason {
        case .expiredLot:
            return VialRow(id: lot.id, name: name, detail: expired(lot),
                           refusal: GooseVialRefusal(lotId: lot.id, vial: name, reason: .expired(lastDay: lastDay), asksIfTaken: true))
        case .lotTooSmall:
            guard let unit = DoseUnit(code: lot.unitLabel) else { return nil }
            return VialRow(id: lot.id, name: name, detail: GooseFormatter.hasTooLittle(GooseFormatter.amountLeft(lot.remainingAmount, unit: unit, typed: dose.unit)),
                           refusal: GooseVialRefusal(lotId: lot.id, vial: name, reason: .tooLittle(left: lot.remainingAmount, unit: unit, lastDay: lastDay),
                                                     asksIfTaken: true))
        default: return nil
        }
    }

    /// `Mixed Tue 1 Dec, 3 doses left, then empty`, and the date alone while nobody counted.
    private func mixed(_ lotId: String, on iso: String?) -> String? {
        let day = iso.flatMap(PkLocalDate.init(iso:))
        guard let left = leftIn(lotId) else { return day.map { GooseFormatter.vialListed(dose.compoundName, mixed: $0, today: today) } }
        return GooseFormatter.mixedRow(mixed: day, doses: left.count, useBy: left.useByIso.flatMap(PkLocalDate.init(iso:)), today: today)
    }

    private func refusalCard(_ refusal: GooseVialRefusal, rows: [VialRow]) -> some View {
        // The vial the dose has already, when that one can give it, else the one to use first.
        let good = rows.filter { $0.refusal == nil && $0.id != refusal.lotId }
        let other = good.first { $0.id == dose.selectedLotId } ?? good.first
        return GooseVialRefusalCard(
            refusal: refusal, dose: dose.readout, quantity: dose.doseUnknown ? nil : dose.entry.quantity, today: today,
            other: other.map { ($0.name, $0.id == dose.selectedLotId) },
            useOther: { if let other { pick(other.id) } },
            useNone: { pick(nil) },
            changeAmount: {
                refusedLotId = nil
                back()
                changeAmount()
            },
            taken: { pickTaken(refusal.lotId) }
        )
    }

    /// The user's choice, or none, for this one dose.
    private func pick(_ lotId: String?) {
        dose.pickVial(lotId)
        // A time was asked for only because the dose came from an expired vial.
        if entry.time == .unset, target.pastDay == nil { entry.time = .now }
        refusedLotId = nil
        back()
    }

    /// The record has to be able to say what happened. "Now" would say that the dose is still to be taken, so the time is set by hand.
    private func pickTaken(_ lotId: String) {
        dose.pickTakenVial(lotId)
        refusedLotId = nil
        guard entry.time == .now, dose.wasTakenFromExpired(lots: vials, atSec: takenSec, zone: zone) else { return back() }
        entry.time = .unset
        panes = [.taken]
        picked = nil
    }

    private var newVialPane: GooseCapturePane {
        GooseCapturePane(title: "Add vial", line: dose.compoundId.isEmpty ? nil : dose.compoundName, mark: paneMark, back: { leaveVial() }, content: {
            VialBenchEditor(compoundId: dose.compoundId.isEmpty ? nil : dose.compoundId, context: writeContext, isTyped: $isVialTyped) {
                isVialTyped = false
                if let bundle { entry.nameOwnCompounds(bundle.compounds) }
                entry.offerVials(lots: vials, presets: presets, atSec: takenSec)
                back()
            }
        })
    }

    // MARK: Taken

    private var takenPane: GooseCapturePane {
        let isExpired = dose.takenFromVial == true && dose.wasTakenFromExpired(lots: vials, atSec: nowSec, zone: zone)
        let choice: GooseTimeChoice = switch entry.time {
        case .now: target.pastDay == nil ? .now : .empty
        case .at(let moment): .at(moment)
        case .unset: .empty
        }
        let shown = picked ?? choice
        return GooseCapturePane(title: "Taken", line: paneLine, mark: paneMark, back: {
            picked = nil
            back()
        }, content: {
            GooseTimePicker(choice: choice, day: target.pastDay ?? today, today: today, zone: zone, now: nowSec,
                            listedUnder: { DoseDueSlots.logicalDay(nowSec: $0, zone: zone) }, problem: problem(at: shown),
                            offersNow: target.pastDay == nil && !isExpired, savesWith: "Log",
                            formatMoment: { GooseFormatter.doseDateTime($0, zone: zone, today: today) }) { picked = $0 }
        }, footer: {
            GooseSheetFooter(lines: [], buttons: [GooseSheetButton(action: useTime(shown), kind: .main)])
        })
    }

    private func useTime(_ choice: GooseTimeChoice) -> GooseAction {
        func use(_ time: QuickLogTime) {
            entry.time = time
            picked = nil
            back()
        }
        switch choice {
        case .now: return GooseAction(label: "Use now") { use(.now) }
        case .at(let moment): return GooseAction(label: GooseFormatter.useDoseTimeButton(moment, zone: zone, today: today)) { use(.at(moment)) }
        case .unset(let asks): return GooseAction(label: asks, enabled: false) {}
        }
    }

    /// Why the vial of the dose cannot have given it at that time: `Vial A was mixed Fri 18 Dec, after this dose`. A vial that is
    /// expired or too empty then has its own way forward, on its pane.
    private func problem(at choice: GooseTimeChoice) -> String? {
        guard case .at(let moment) = choice else { return nil }
        var draft = entry
        draft.time = .at(moment)
        guard case .failure(let refusal) = commitResult(for: dose, in: draft), refusal.vial != nil, !refusal.asksIfTaken else { return nil }
        return refusal.message
    }

    // MARK: Note and more

    private var morePane: GooseCapturePane {
        GooseCapturePane(title: "Note and more", line: paneLine, mark: paneMark, back: { back() }, content: {
            GooseField(label: "Note", text: dose.note, kind: .sentence, id: "quickLog.note") { dose.note = $0 }
        }, sections: [GooseSection(rows: {
            GooseListRow(title: "Release", kind: .link(Self.words(dose.formulation)), inSheet: true) { panes.append(.release) }
            GooseListRow(title: "With food", kind: .link(Self.words(dose.fed)), inSheet: true) { panes.append(.food) }
        })])
    }

    private var releasePane: GooseCapturePane {
        GooseCapturePane(title: "Release", line: paneLine, mark: paneMark, back: { back() }, content: {}, sections: [GooseSection(rows: {
            ForEach(Formulation.allCases, id: \.self) { form in
                GooseListRow(title: Self.words(form), kind: .pick(chosen: dose.formulation == form), inSheet: true) {
                    dose.formulation = form
                    back()
                }
            }
        })])
    }

    private var foodPane: GooseCapturePane {
        GooseCapturePane(title: "With food", line: paneLine, mark: paneMark, back: { back() }, content: {}, sections: [GooseSection(rows: {
            ForEach(FedState.allCases, id: \.self) { state in
                GooseListRow(title: Self.words(state), detail: state == .auto ? "By the meals you logged around it" : nil,
                             kind: .pick(chosen: dose.fed == state), inSheet: true) {
                    dose.fed = state
                    back()
                }
            }
        })])
    }

    /// As the line above the button says it.
    private static func words(_ form: Formulation) -> String { form == .immediateRelease ? "Immediate release" : "Extended release" }

    private static func words(_ state: FedState) -> String {
        switch state {
        case .auto: "From your meals"
        case .fed: "With food"
        case .fasted: "On an empty stomach"
        }
    }
}
