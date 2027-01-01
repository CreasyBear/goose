import GooseAppState
import GooseBiohack
import SwiftUI

/// An amount far above the wearer's usual dose of its compound. The core says whether it is (`PendingDoseLargeAmount`), and
/// with no usual dose to compare with it says nothing, so nothing is asked. Every path that stores a typed amount weighs it
/// here and asks with `asksAboutLargeAmount`, so all of them use the same words. None of them refuses it (DOSES-006).
struct GooseLargeAmount: Equatable {
    /// `Semaglutide (SC Weekly)`, or `Semaglutide (SC Weekly), step 3`.
    let name: String
    let typed: DoseQuantity
    let large: PendingDoseLargeAmount
    /// Of the vial the dose is drawn from, in mg or IU, to say each amount's draw too.
    var strength: VialStrength? = nil

    var title: String { GooseFormatter.timesUsual(Self.readout(typed), times: large.multiple) }
    var typedText: String { "Typed \(Self.readout(typed).text)" + draw(typed) }
    var usualText: String { "Usual \(Self.readout(large.usual).text)" + draw(large.usual) }

    static func readout(_ quantity: DoseQuantity) -> GooseReadout { GooseFormatter.amount(quantity.amount, unit: quantity.unit) }

    private func draw(_ quantity: DoseQuantity) -> String {
        guard quantity.family != .volume, let milliliters = strength?.milliliters(of: quantity) else { return "" }
        let units = milliliters * PkReconstitutionMath.u100UnitsPerMl
        return GooseFormat.number(units, digits: abs(units.rounded() - units) < 0.05 ? 0 : 1).map { ", draw \($0) U" } ?? ""
    }

    // MARK: Weighing

    /// The last doses the core weighs an amount against: the newest five with an amount, whatever unit each was typed in.
    static func recent(_ compoundId: String, in history: [GooseDoseRecord], except doseId: String? = nil) -> [DoseQuantity] {
        let id = DoseDueSlots.canonicalCompoundId(compoundId)
        return history
            .filter { $0.doseUnknown != true && $0.amount > 0 && $0.id != doseId && DoseDueSlots.canonicalCompoundId($0.compoundId) == id }
            .sorted { $0.takenAtEpochSec > $1.takenAtEpochSec }.prefix(5)
            .map { dose in
                if dose.unit.family == .volume, let mg = dose.heldMg { return DoseQuantity(mg, .mg) }
                return DoseQuantity(dose.amount, dose.unit)
            }
    }

    /// `typed` when it is large, else nil. `mass` is what a dose typed in mL holds. `except` is the dose being edited, which is
    /// no measure of itself.
    static func weigh(_ typed: DoseQuantity, of compoundId: String, name: String, history: [GooseDoseRecord], compounds: GooseCompoundResolver,
                      mass: DoseQuantity? = nil, strength: VialStrength? = nil, except doseId: String? = nil) -> GooseLargeAmount? {
        PendingDoseLargeAmount(mass ?? typed, usualOf: compounds.spec(compoundId), recent: recent(compoundId, in: history, except: doseId))
            .map { GooseLargeAmount(name: name, typed: typed, large: $0, strength: strength) }
    }

    /// The large ones among doses about to be logged. One that fills a scheduled slot at its scheduled amount is not asked
    /// about: that amount was, when its program was saved.
    static func among(_ commits: [PendingDoseCommit], history: [GooseDoseRecord], compounds: GooseCompoundResolver,
                      schedules: [GooseScheduleRecord]) -> [GooseLargeAmount] {
        commits.compactMap { commit in
            guard case .known(let value, let unit) = commit.draft.amount else { return nil }
            let typed = DoseQuantity(value, unit)
            if let slot = commit.draft.slot, let schedule = schedules.first(where: { $0.id == slot.scheduleId }),
               let step = schedule.steps.first(where: { $0.stepIndex == slot.scheduleStepIndex }),
               DoseQuantity(step.amount, step.unit).isSameAmount(as: typed) { return nil }
            let mass = unit.family == .volume ? commit.draw?.holds : nil
            return weigh(typed, of: commit.draft.compoundId, name: commit.draft.compoundName, history: history, compounds: compounds,
                         mass: mass, strength: commit.draw?.strength)
        }
    }

    /// The large ones among a program's doses, each amount once. An amount `stored` already has was asked about when it was
    /// saved, so an edit asks only about what it changed.
    static func inProgram(_ records: [GooseScheduleRecord], replacing stored: GooseScheduleRecord?, history: [GooseDoseRecord],
                          compounds: GooseCompoundResolver) -> [GooseLargeAmount] {
        records.flatMap { record -> [GooseLargeAmount] in
            let sameCompound = stored.map { DoseDueSlots.canonicalCompoundId($0.compoundId) == DoseDueSlots.canonicalCompoundId(record.compoundId) } ?? false
            var known = sameCompound ? (stored?.steps ?? []).map { DoseQuantity($0.amount, $0.unit) } : []
            let taken = record.steps.filter { $0.stepKind != .washout }
            let name = compounds.spec(record.compoundId)?.name ?? GooseSnapshotStore.compoundName(record.compoundId)
            return taken.enumerated().compactMap { index, step in
                let typed = DoseQuantity(step.amount, step.unit)
                guard !known.contains(where: { $0.isSameAmount(as: typed) }) else { return nil }
                known.append(typed)
                return weigh(typed, of: record.compoundId, name: taken.count > 1 ? "\(name), step \(index + 1)" : name,
                             history: history, compounds: compounds)
            }
        }
    }
}

/// What is asked before a large amount is saved: the usual and the typed amount, and what the answer stores.
struct GooseLargeAmountQuestion: Equatable {
    let amounts: [GooseLargeAmount]
    /// What the answer does: `Log` or `Save`.
    let verb: String
    /// The line that will be saved, where one line says it all.
    var saves: String? = nil
    /// Anything else the same answer agrees to.
    var also: String? = nil

    /// Nil when nothing is large, so there is nothing to ask.
    init?(_ amounts: [GooseLargeAmount], verb: String, saves: String? = nil, also: String? = nil) {
        guard !amounts.isEmpty else { return nil }
        (self.amounts, self.verb, self.saves, self.also) = (amounts, verb, saves, also)
    }

    var title: String { amounts.count == 1 ? amounts[0].title : "\(amounts.count) amounts are far above your usual dose" }

    var message: String {
        let lines = amounts.count == 1
            ? [amounts[0].name, amounts[0].usualText, amounts[0].typedText]
            : amounts.map { "\($0.title)\n\($0.name). \($0.usualText)" }
        return (lines + [saves, also].compactMap { $0 }).joined(separator: "\n")
    }

    var confirm: String { amounts.count == 1 ? "\(verb) \(GooseLargeAmount.readout(amounts[0].typed).text)" : "\(verb) all" }
    static let change = "Change amount"
}

extension View {
    /// Asks before a large amount is saved. "Change amount" is the main answer and stores nothing; `onConfirm` saves it.
    func asksAboutLargeAmount(_ asking: Binding<GooseLargeAmountQuestion?>, onConfirm: @escaping @MainActor () -> Void) -> some View {
        alert(asking.wrappedValue?.title ?? "",
              isPresented: Binding(get: { asking.wrappedValue != nil }, set: { if !$0 { asking.wrappedValue = nil } }),
              presenting: asking.wrappedValue) { question in
            Button(question.confirm) { onConfirm() }
            Button(GooseLargeAmountQuestion.change, role: .cancel) {}
        } message: { question in
            Text(question.message)
        }
    }
}
