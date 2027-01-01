import Foundation

/// Why a dose was not saved, as a value: which compound, which vial, and why. Each phone writes its own words from it.
///
/// iOS reads it from any error a save throws, with `DoseRefusal(error)`. Android reads it as `refusal` beside `error` in the
/// answer of the op that refused.
public struct DoseRefusal: Codable, Sendable, Hashable {
    public enum Reason: String, Codable, Sendable, Hashable, CaseIterable {
        // The codes of `PendingDoseBlocker`, letter for letter.
        case noCompound, noAmount, amountNotPositive, noSite, noTime, futureTime
        case skippedTime, repeatedTime, expiredLot, lotTooSmall, unitMismatch, draftHashMismatch
        case unknownLot, lotCompoundMismatch, invalidSiteForRoute
        /// The vial was closed before the dose was taken, or is closed and does not say since when.
        case lotClosed
        /// The vial was mixed after the dose was taken, or is not mixed at all.
        case lotNotMixedYet
        /// The dose is not injected, so it is not drawn from a vial.
        case lotNotForRoute
        /// This dose is already in the journal.
        case alreadySaved
        /// The scheduled dose it is for already has one.
        case slotAlreadyLogged
        /// This dose is in the journal and its row cannot be read, so it is not changed and not deleted (`DoseEvent.unreadable`).
        case unreadable
    }

    /// With `unitMismatch`, a `lotId` says the vial cannot measure the amount. Without one, the unit does not fit the compound.
    public let reason: Reason
    /// The page asks "Was it taken from this vial?" (`Reason.asksIfTaken`). Every other refusal needs a change on the form.
    public let asksIfTaken: Bool
    public var compoundId: String?
    /// The name the dose was to be saved under. It can be the id of a compound of the wearer's own: `compoundId` finds the name.
    public var compoundName: String?
    /// The vial that was picked, when it is the reason.
    public var lotId: String?
    /// Nil when no vial has that id any more.
    public var lotLabel: String?
    /// The dose's place among those being saved together, from 0.
    public var doseIndex: Int?
    /// The vial's day that decided it: the day it was mixed for `lotNotMixedYet`, closed for `lotClosed`, or could last be
    /// used for `expiredLot`. Nil when the vial does not say.
    public var lotDayIso: String?
    /// The dose as it was to be saved, so that a row that says "Not saved" still says how much. Nil when the amount is not
    /// recorded.
    public var amount: Double?
    public var unit: DoseUnit?
    /// What it would have drawn from the vial it named. The draw names that vial and its strength.
    public var draw: PendingSyringeDraw?

    public init(_ reason: Reason, compoundId: String? = nil, compoundName: String? = nil, lotId: String? = nil,
                lotLabel: String? = nil, doseIndex: Int? = nil, lotDayIso: String? = nil, amount: Double? = nil,
                unit: DoseUnit? = nil, draw: PendingSyringeDraw? = nil) {
        self.reason = reason
        asksIfTaken = reason.asksIfTaken
        self.compoundId = compoundId
        self.compoundName = compoundName
        self.lotId = lotId
        self.lotLabel = lotLabel
        self.doseIndex = doseIndex
        self.lotDayIso = lotDayIso
        self.amount = amount
        self.unit = unit
        self.draw = draw
    }

    /// Why `lot`, or the vial that had the id `lotId`, does not give a dose of `quantity`.
    init(_ reason: Reason, compoundId: String, compoundName: String?, lotId: String, lot: InventoryLot?, quantity: DoseQuantity?,
         zone: PkZone) {
        func day(_ moment: Int64?) -> PkLocalDate? { moment.map { DoseDueSlots.logicalDay(nowSec: $0, zone: zone) } }
        var decisive: PkLocalDate?
        if let lot {
            switch reason {
            case .lotNotMixedYet: decisive = day(lot.reconstitutedAtEpochSec)
            case .lotClosed: decisive = day(lot.closedAtEpochSec)
            case .expiredLot: decisive = VialRule.lastDay(of: lot, zone: zone)
            default: break
            }
        }
        // A vial of another compound says nothing about this dose, its strength least of all.
        var draw: PendingSyringeDraw?
        if reason != .lotCompoundMismatch, let lot, let quantity { draw = PendingSyringeDraw(quantity, from: lot) }
        self.init(reason, compoundId: compoundId, compoundName: compoundName, lotId: lotId, lotLabel: lot?.label,
                  lotDayIso: decisive?.description, amount: quantity?.amount, unit: quantity?.unit, draw: draw)
    }

    /// The refusal behind an error that a dose's check or save threw. Nil when the dose was not refused: the store itself failed.
    public init?(_ error: any Error) {
        switch error {
        case let save as DoseStackCommitError:
            guard let refusal = save.refusal else { return nil }
            self = refusal
        case let blocked as PendingDoseBlockedError:
            guard let first = blocked.refusals.first else { return nil }
            self = first
        case let store as BiohackStoreError:
            guard case .draftHashMismatch = store else { return nil }
            self.init(.draftHashMismatch)
        default: return nil
        }
    }

    /// The same reason as one of the older codes. Nil for a reason they do not have.
    public var blocker: PendingDoseBlocker? { PendingDoseBlocker(rawValue: reason.rawValue) }

    /// A plain sentence for a log, and for a phone that has no words of its own for the reason yet.
    var detail: String {
        let vial = lotLabel ?? "Its vial"
        return switch reason {
        case .unknownLot: "Its vial is gone."
        case .lotCompoundMismatch: "\(vial) holds another compound."
        case .expiredLot: "\(vial) had expired."
        case .lotClosed: "\(vial) was closed before this dose."
        case .lotNotMixedYet: lotDayIso == nil ? "\(vial) is not mixed yet." : "\(vial) was mixed after this dose."
        case .lotNotForRoute: "\(vial) is only drawn for an injection."
        case .lotTooSmall: "Not enough is left in \(vial)."
        case .unitMismatch: "Its unit does not fit."
        case .alreadySaved: "It is already saved."
        case .slotAlreadyLogged: "Its scheduled dose is already logged."
        case .unreadable: "Goose cannot read this dose, so it stays as it is."
        case .noCompound: "Goose does not know its compound."
        case .draftHashMismatch: "It is not what was shown any more."
        default: "Nothing was saved."
        }
    }
}

extension DoseRefusal.Reason {
    /// Goose counts the vial as past its last day, or as holding too little. The count is Goose's estimate and the dose is what
    /// happened, so this is a doubt and stops no dose. The checks before a tap say it (`PendingDoseCommit.make`,
    /// `DoseDueSlots.usableLots`), and a page asks "Was it taken from this vial?". A save refuses for it only when its caller says that
    /// it can ask, by giving `takenFromVial`. From a caller that gives none the dose is stored with its vial.
    public var asksIfTaken: Bool { self == .expiredLot || self == .lotTooSmall }
}
