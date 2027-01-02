import Foundation

/// The one answer to "can this vial give this dose". The vials a screen offers (`DoseDueSlots.usableLots`), the check before a
/// save (`PendingDoseCommit.make`) and every write that puts a vial on a dose (`check`) all ask it, so they cannot disagree.
public enum VialRule {
    public enum Answer: Sendable, Hashable {
        /// What the dose takes, in the vial's own unit. Nil when the amount is not recorded, and when only a preset can say and
        /// the caller gave none.
        case gives(draw: Double?)
        case refuses(DoseRefusal.Reason)
    }

    /// Rounding slack when a dose is compared with what is left, so the last dose of a vial still fits.
    static let tolerance = 1e-9

    /// `lot` is nil when no vial has the id that was picked. `quantity` is nil when the amount is not recorded: the vial is
    /// still judged. `presets` nil means the caller has none to give, so a vial that needs one to be measured is not refused
    /// for it; the store asks again with its own. `remaining` is what earlier doses of the same save leave in the vial.
    ///
    /// The vial is judged as it was at `atSec`. One closed since then can still be named, because the dose did come from it. It
    /// is not asked whether it holds enough: it goes to 0 and stays closed.
    ///
    /// `alreadyDrawn` is for a saved dose that keeps its vial through an edit. It really came out of that vial, so a vial that
    /// has since been closed, emptied or deleted is no reason against it. The rest is still asked.
    ///
    /// `takenFromVial` is the user's yes to "Was it taken from this vial?". Goose asks it when the vial's last day was over, and when
    /// it counts too little in the vial (`DoseRefusal.Reason.asksIfTaken`). With a yes the vial gives the dose as any vial does. One
    /// that was counted too small goes to 0.
    ///
    /// `zone` is the clock where the dose is taken: a vial's days are counted there. A phone that leaves it out gets its own.
    public static func answer(_ lot: InventoryLot?, compoundId: String, quantity: DoseQuantity?, route: Route, atSec: Int64,
                              presets: [PkPreset]?, remaining: Double? = nil, alreadyDrawn: Bool = false,
                              takenFromVial: Bool = false, zone: PkZone = .timeZone(.autoupdatingCurrent)) -> Answer {
        let weighed = weigh(lot, compoundId: compoundId, quantity: quantity, route: route, atSec: atSec, presets: presets,
                            remaining: remaining, alreadyDrawn: alreadyDrawn, takenFromVial: takenFromVial, zone: zone)
        return first(of: weighed.refusals).map(Answer.refuses) ?? .gives(draw: weighed.draw)
    }

    /// Refuses `dose` when the vial it names cannot give it. The store asks this before a vial goes on a dose: `lot` as the
    /// store holds it now, so the doses before it in the same save are already out of it, and `presets` of the dose's compound.
    ///
    /// `saved` is the dose as it stands, for an edit. One that names another vial draws from it now, so it is asked like a new
    /// dose. One that keeps its vial is refused only for what the edit itself makes wrong, such as a time after its last day.
    ///
    /// `takenFromVial` is false only where a page asked for the question and has no yes yet (`BiohackStore.updateDose`). Once a dose is
    /// saved with it, it needs no word any more. A later edit that keeps the vial and its time changes nothing about that.
    static func check(_ dose: DoseEvent, from lot: InventoryLot?, presets: [PkPreset], editing saved: DoseEvent? = nil,
                      index: Int = 0, takenFromVial: Bool) throws {
        guard let lotId = dose.lotId, !dose.sourceKind.isFoodDerived else { return }
        let keepsVial = saved.map { $0.lotId == lotId && $0.compoundId.equalsIgnoreCase(dose.compoundId) } ?? false
        func quantity(_ dose: DoseEvent) -> DoseQuantity? { dose.doseUnknown ? nil : DoseQuantity(dose.doseAmount, dose.doseUnit) }
        func clock(_ dose: DoseEvent) -> PkZone { dose.captureZoneOr(.timeZone(.autoupdatingCurrent)) }
        func refusals(_ dose: DoseEvent, word: Bool) -> [DoseRefusal.Reason] {
            weigh(lot, compoundId: dose.compoundId, quantity: quantity(dose), route: dose.route, atSec: dose.takenAtEpochSec,
                  presets: presets, remaining: nil, alreadyDrawn: keepsVial, takenFromVial: word, zone: clock(dose)).refusals
        }
        let before = keepsVial ? saved.map { refusals($0, word: false) } ?? [] : []
        guard let reason = first(of: refusals(dose, word: takenFromVial).filter { !before.contains($0) }) else { return }
        throw DoseStackCommitError(index: index, compoundName: dose.compoundName, DoseRefusal(
            reason, compoundId: dose.compoundId, compoundName: dose.compoundName, lotId: lotId, lot: lot, quantity: quantity(dose),
            zone: clock(dose)))
    }

    // MARK: A vial's days

    /// The last day `lot` can be used, a 04:00 day. Nil when it has none. For a vial that holds only the moment it runs out, the
    /// store's own rule gives the day (`InventoryLot.withLastDay`).
    public static func lastDay(of lot: InventoryLot, zone: PkZone) -> PkLocalDate? {
        lot.withLastDay(zone: zone).lastDayIso.flatMap(PkLocalDate.init(iso:))
    }

    /// Whether the vial's last day was over when a dose was taken at `atSec`, by the day of the dose and not by the hour.
    public static func hasExpired(_ lot: InventoryLot, atSec: Int64, zone: PkZone) -> Bool {
        lastDay(of: lot, zone: zone).map { DoseDueSlots.logicalDay(nowSec: atSec, zone: zone) > $0 } ?? false
    }

    /// The same for a saved dose, on its own clock. Nothing else in the journal says that a dose came from an expired vial.
    package static func hadExpired(_ lot: InventoryLot, for dose: DoseEvent) -> Bool {
        dose.lotId == lot.id && hasExpired(lot, atSec: dose.takenAtEpochSec, zone: dose.captureZoneOr(.timeZone(.autoupdatingCurrent)))
    }

    /// Closed now, but still open at `atSec`. A vial that does not say when it was closed was not.
    static func wasClosedSince(_ lot: InventoryLot, atSec: Int64) -> Bool {
        !lot.isActiveDraw && (lot.closedAtEpochSec.map { atSec < $0 } ?? false)
    }

    /// Which vial is in use, for a page that asks about no dose in particular. `DoseDueSlots.drawLot` answers it for a dose, and
    /// asks as well whether the vial can measure that dose and holds enough. Pass every vial. Without a compound the answer is
    /// about all of them.
    public static func inUse(_ lots: [InventoryLot], of compoundId: String? = nil, atSec: Int64, zone: PkZone) -> VialsInUse {
        let key = compoundId.map(BiohackStoreValidation.normalizeCompoundKey), day = DoseDueSlots.logicalDay(nowSec: atSec, zone: zone)
        return VialsInUse(open: lots.filter { lot -> Bool in
            guard key == nil || BiohackStoreValidation.normalizeCompoundKey(lot.compoundId) == key, lot.isActiveDraw,
                  lot.deletedAtEpochSec == nil, !isNotMixed(lot), lot.remainingAmount > tolerance else { return false }
            if let mixed = lot.reconstitutedAtEpochSec, day < DoseDueSlots.logicalDay(nowSec: mixed, zone: zone) { return false }
            return !hasExpired(lot, atSec: atSec, zone: zone)
        }.sorted { DoseDueSlots.useFirst($0, before: $1, zone: zone) })
    }

    /// Powder with no water yet: it says what is in it, and has neither water nor a day it was mixed.
    static func isNotMixed(_ lot: InventoryLot) -> Bool {
        lot.mode == .vialReconstitution && lot.vialAmount != nil && lot.diluentMl == nil && lot.reconstitutedAtEpochSec == nil
    }

    // MARK: Weighing

    /// The one to say. What the form has to change comes before what the user can answer: a yes would only lead to the next refusal.
    private static func first(of refusals: [DoseRefusal.Reason]) -> DoseRefusal.Reason? {
        refusals.first { !$0.asksIfTaken } ?? refusals.first
    }

    /// How much more a dose took than Goose counted in its vial, in the vial's own unit. Nil when the count held it, and for a closed
    /// vial, which is not counted any more.
    static func countedShort(_ lot: InventoryLot, draw: Double?, remaining: Double? = nil) -> Double? {
        let left = remaining ?? lot.remainingAmount
        guard let draw, lot.isActiveDraw, draw > left + tolerance else { return nil }
        return draw - left
    }

    /// Every reason against the dose, and what it takes when there is none.
    private static func weigh(_ lot: InventoryLot?, compoundId: String, quantity: DoseQuantity?, route: Route, atSec: Int64,
                              presets: [PkPreset]?, remaining: Double?, alreadyDrawn: Bool, takenFromVial: Bool,
                              zone: PkZone) -> (refusals: [DoseRefusal.Reason], draw: Double?) {
        // A deleted vial is kept for the doses that name it, so its id still finds it. For any other dose it is gone.
        guard let lot, lot.deletedAtEpochSec == nil || alreadyDrawn else { return (alreadyDrawn ? [] : [.unknownLot], nil) }
        let key = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        guard BiohackStoreValidation.normalizeCompoundKey(lot.compoundId) == key else { return ([.lotCompoundMismatch], nil) }

        var refusals: [DoseRefusal.Reason] = []
        let day = DoseDueSlots.logicalDay(nowSec: atSec, zone: zone)
        if let mixed = lot.reconstitutedAtEpochSec, day < DoseDueSlots.logicalDay(nowSec: mixed, zone: zone) {
            refusals.append(.lotNotMixedYet)
        } else if isNotMixed(lot), !alreadyDrawn {
            refusals.append(.lotNotMixedYet)
        }
        if !lot.isActiveDraw, !alreadyDrawn, !wasClosedSince(lot, atSec: atSec) { refusals.append(.lotClosed) }
        if !takenFromVial, hasExpired(lot, atSec: atSec, zone: zone) { refusals.append(.expiredLot) }
        if !InjectionSiteRotationAdvisor.requiresRotation(route: route) { refusals.append(.lotNotForRoute) }

        guard let quantity else { return (refusals, nil) }
        guard let draw = BiohackStoreValidation.lotDraw(quantity, lot, presets ?? []) else {
            if presets != nil || !aPresetMaySay(quantity, lot) { refusals.append(.unitMismatch) }
            return (refusals, nil)
        }
        if draw <= 0 {
            refusals.append(.amountNotPositive)
        } else if !takenFromVial, !alreadyDrawn, countedShort(lot, draw: draw, remaining: remaining) != nil {
            refusals.append(.lotTooSmall)
        }
        return (refusals, draw)
    }

    /// The preset this vial was made with, and no other. With the strength of another vial of the compound, a dose would take a
    /// made-up amount.
    static func ownPreset(of lot: InventoryLot, in presets: [PkPreset]) -> [PkPreset] {
        let key = BiohackStoreValidation.normalizeCompoundKey(lot.compoundId)
        return presets.filter { $0.id == lot.presetId && BiohackStoreValidation.normalizeCompoundKey($0.compoundId) == key }
    }

    /// A preset can say how much a click is, and how strong a vial is that does not say so itself. None turns IU into a mass, or
    /// a mass into IU.
    private static func aPresetMaySay(_ quantity: DoseQuantity, _ lot: InventoryLot) -> Bool {
        quantity.family != .activity && DoseUnit(code: lot.unitLabel) != .iu
            && (lot.strength == nil || lot.unitLabel.kotlinTrimmed.lowercasedUS == "clicks")
    }
}

/// The vials a dose can still come out of (`VialRule.inUse`).
public struct VialsInUse: Sendable, Hashable {
    /// Open, mixed, not empty and not past their last day. The one to use first is on top.
    public let open: [InventoryLot]
    /// The vial in use: the only one that is open. Nil with none. Nil with two or more as well, until a person picks, because then
    /// none of them is the vial.
    public var vial: InventoryLot? { open.count == 1 ? open[0] : nil }
}
