import GooseAppState
import GooseBiohack
import SwiftUI

/// Why a vial cannot give a dose, as the core answers it, with what the card needs to say so.
struct GooseVialRefusal: Equatable {
    enum Reason: Equatable {
        /// Its last day was over on the day of the dose.
        case expired(lastDay: PkLocalDate?)
        /// Goose counts less in it than the dose takes.
        case tooLittle(left: Double, unit: DoseUnit, lastDay: PkLocalDate?)
        /// Closed before the dose, mixed after it, or a unit it cannot measure, in the words of the refusal.
        case other(String)
    }

    let lotId: String
    let vial: String
    let reason: Reason
    /// The core would save the dose after a yes to "Was it taken from this vial?".
    let asksIfTaken: Bool

    init(lotId: String, vial: String, reason: Reason, asksIfTaken: Bool) {
        (self.lotId, self.vial, self.reason, self.asksIfTaken) = (lotId, vial, reason, asksIfTaken)
    }

    /// From the refusal of `dose`. `nil` when it is not about a vial.
    init?(_ refusal: DoseRefusal, lots: [InventoryLot], zone: PkZone) {
        guard let id = refusal.lotId else { return nil }
        let lot = lots.first { $0.id == id }
        let vial = GooseVialBench.name(id, refusal.lotLabel ?? lot?.label ?? "The vial", among: lots)
        let lastDay = lot.flatMap { VialRule.lastDay(of: $0, zone: zone) }
        let reason: Reason
        switch refusal.reason {
        case .expiredLot: reason = .expired(lastDay: refusal.lotDayIso.flatMap(PkLocalDate.init(iso:)) ?? lastDay)
        case .lotTooSmall:
            if let lot, let unit = DoseUnit(code: lot.unitLabel) {
                reason = .tooLittle(left: lot.remainingAmount, unit: unit, lastDay: lastDay)
            } else {
                reason = .other(refusal.words(among: lots))
            }
        default: reason = .other(refusal.words(among: lots))
        }
        self.init(lotId: id, vial: vial, reason: reason, asksIfTaken: refusal.asksIfTaken)
    }
}

/// The card at the top of the Vial pane: which vial cannot give the dose, why, and the way forward by name. Every number in it is
/// in the unit the user typed: a step from µg to mg in the head goes wrong by a thousand.
struct GooseVialRefusalCard: View {
    let refusal: GooseVialRefusal
    /// The dose being set. "Amount not recorded" has no quantity.
    let dose: GooseReadout
    let quantity: DoseQuantity?
    let today: PkLocalDate
    /// A vial that can give the dose. `isPicked` when it is the one the dose has already.
    let other: (name: String, isPicked: Bool)?
    let useOther: () -> Void
    let useNone: () -> Void
    var changeAmount: (() -> Void)?
    /// The dose was taken from this vial already. `nil` where nothing is being logged.
    var taken: (() -> Void)?
    /// The way forward while no other vial can give it.
    var withNone = "Log with no vial"

    var body: some View {
        switch refusal.reason {
        case .expired(let lastDay):
            GooseCard(title: GooseFormatter.hasExpired(refusal.vial),
                      lines: lastDay.map { [GooseFormatter.notDrawnFrom($0, today: today)] } ?? [], buttons: alreadyTaken + [forward])
        case .tooLittle(let left, let unit, let lastDay):
            GooseCard(title: GooseFormatter.tooLittleLeft(refusal.vial), buttons: alreadyTaken + change + [forward]) {
                GooseCompareRow(values: [
                    GooseSheetCompare(label: GooseFormatter.leftIn(refusal.vial),
                                      shown: .value(GooseFormatter.amountLeft(left, unit: unit, typed: quantity?.unit)),
                                      line: lastDay.map { GooseFormatter.useBy($0, today: today) }),
                    GooseSheetCompare(label: "This dose needs", shown: .value(dose),
                                      line: quantity.flatMap { GooseFormatter.moreThanLeft(dose: $0.amount, unit: $0.unit, left: left, leftUnit: unit) }),
                ])
            }
        case .other(let words):
            GooseCard(title: words, buttons: alreadyTaken + [forward])
        }
    }

    private var forward: GooseSheetButton {
        guard let other else { return GooseSheetButton(action: GooseAction(label: withNone, run: useNone), kind: .main) }
        let label = other.isPicked ? GooseFormatter.keepVialButton(other.name) : GooseFormatter.useVialButton(other.name)
        return GooseSheetButton(action: GooseAction(label: label, run: useOther), kind: .main)
    }

    private var change: [GooseSheetButton] {
        changeAmount.map { [GooseSheetButton(action: GooseAction(label: "Change amount", run: $0), kind: .secondary)] } ?? []
    }

    private var alreadyTaken: [GooseSheetButton] {
        guard refusal.asksIfTaken, let taken else { return [] }
        return [GooseSheetButton(action: GooseAction(label: GooseFormatter.tookFromButton(refusal.vial), run: taken), kind: .quiet)]
    }
}
