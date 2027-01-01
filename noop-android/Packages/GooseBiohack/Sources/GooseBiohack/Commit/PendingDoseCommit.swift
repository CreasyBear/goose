import Foundation

/// Why `PendingDoseCommit.make` refused a dose.
public struct PendingDoseBlockedError: Error, Sendable, Equatable, CustomStringConvertible {
    /// Every reason, with the compound and the vial it is about. Never empty.
    public let refusals: [DoseRefusal]
    /// The reasons that have one of the older codes. Empty when the only reason is a newer one, so read `refusals`.
    public var blockers: [PendingDoseBlocker] { refusals.compactMap(\.blocker) }

    public init(refusals: [DoseRefusal]) {
        self.refusals = refusals
    }

    public init(_ blockers: [PendingDoseBlocker]) {
        self.init(refusals: blockers.compactMap { DoseRefusal.Reason(rawValue: $0.rawValue) }.map { DoseRefusal($0) })
    }

    public var description: String {
        refusals.map(\.reason.rawValue).joined(separator: ",")
    }

    /// All that stands against the dose is the question "Was it taken from this vial?". With a yes it is saved as it was typed.
    public var asksIfTaken: Bool { refusals.allSatisfy(\.asksIfTaken) }
}

/// The older codes for `DoseRefusal.Reason`. A new reason is added there and not here: iOS switches over every case of this.
public enum PendingDoseBlocker: String, Codable, Sendable, Equatable, CaseIterable {
    case noCompound, noAmount, amountNotPositive, noSite, noTime, futureTime
    case skippedTime, repeatedTime, expiredLot, lotTooSmall, unitMismatch, draftHashMismatch
    case unknownLot, lotCompoundMismatch, invalidSiteForRoute
}

public enum PendingDoseAmount: Codable, Sendable, Equatable {
    case known(value: Double, unit: DoseUnit)
    case unrecorded
}

public enum PendingDoseWhen: Codable, Sendable, Equatable {
    case now
    case at(epochSec: Int64)
}

public struct PendingDoseSlotRef: Codable, Sendable, Equatable {
    public let scheduleId: String
    public let slotKey: String
    public let programId: String
    public let scheduleStepIndex: Int

    public init(scheduleId: String, slotKey: String, programId: String, scheduleStepIndex: Int) {
        self.scheduleId = scheduleId
        self.slotKey = slotKey
        self.programId = programId
        self.scheduleStepIndex = scheduleStepIndex
    }
}

public struct PendingDoseDraft: Codable, Sendable, Equatable {
    /// Made once, when the form opens, and kept until it is saved. The store knows a tap that arrives twice by it.
    public let requestId: String
    public let compoundId: String
    public let compoundName: String
    public let amount: PendingDoseAmount
    public let route: Route
    public let formulation: Formulation
    public let fedState: FedState
    public let site: IntakeSiteDecision
    public let lot: IntakeLotDecision
    public let when: PendingDoseWhen
    public let slot: PendingDoseSlotRef?
    public let note: String
    public let overrideHalfLifeHours: Double?
    public let zoneId: String
    /// The user's yes to "Was it taken from this vial?" (`DoseRefusal.asksIfTaken`).
    public let takenFromVial: Bool
    /// The saved preset that was picked for a dose from no vial, such as 2 capsules of 500 mg. It says what one piece holds, so
    /// the count of capsules goes down by as many as were taken. A dose from a vial has the preset of its vial (`lot`).
    public let presetId: String?

    public init(
        requestId: String,
        compoundId: String,
        compoundName: String,
        amount: PendingDoseAmount,
        route: Route,
        formulation: Formulation,
        fedState: FedState = .auto,
        site: IntakeSiteDecision = .notRecorded,
        lot: IntakeLotDecision = .notRecorded,
        when: PendingDoseWhen = .now,
        slot: PendingDoseSlotRef? = nil,
        note: String = "",
        overrideHalfLifeHours: Double? = nil,
        zoneId: String = "UTC",
        takenFromVial: Bool = false,
        presetId: String? = nil
    ) {
        self.requestId = requestId
        self.compoundId = compoundId
        self.compoundName = compoundName
        self.amount = amount
        self.route = route
        self.formulation = formulation
        self.fedState = fedState
        self.site = site
        self.lot = lot
        self.when = when
        self.slot = slot
        self.note = note
        self.overrideHalfLifeHours = overrideHalfLifeHours
        self.zoneId = zoneId
        self.takenFromVial = takenFromVial
        self.presetId = presetId
    }

    /// The id its dose is saved under, when the form gives the dose none of its own.
    public static func doseId(ofRequest requestId: String) -> String { "dose:\(requestId)" }
}

/// A dose on a U-100 syringe. It always comes with the vial it is drawn from and that vial's strength, so no screen can show
/// the units alone. The units are marks on the syringe, 100 to the mL, and never IU.
public struct PendingSyringeDraw: Codable, Sendable, Hashable {
    public let units: Double
    public let milliliters: Double
    /// The strength of a vial in mg. Nil for one in IU, whose strength only `strength` can say.
    public let concentrationMgPerMl: Double?
    public let strength: VialStrength
    public let lotId: String
    public let lotLabel: String

    init(units: Double, milliliters: Double, strength: VialStrength, lotId: String, lotLabel: String) {
        self.units = units
        self.milliliters = milliliters
        concentrationMgPerMl = strength.mgPerMl
        self.strength = strength
        self.lotId = lotId
        self.lotLabel = lotLabel
    }

    /// `quantity` drawn from `lot`. Nil when the vial's strength is not known, and when it cannot measure the dose: IU from a
    /// vial in mg, or mg from one in IU. It is the one place a draw is worked out: for the vial named now, for the one named
    /// before, for each vial in a list, and for the next step of a program.
    public init?(_ quantity: DoseQuantity, from lot: InventoryLot) {
        guard let strength = lot.strength else { return nil }
        self.init(quantity, strength: strength, lotId: lot.id, lotLabel: lot.label)
    }

    /// The same vial, another dose.
    public func with(_ quantity: DoseQuantity) -> PendingSyringeDraw? {
        PendingSyringeDraw(quantity, strength: strength, lotId: lotId, lotLabel: lotLabel)
    }

    /// What the syringe then holds, in the vial's own unit: 0.1 mL at 5 mg/mL is 0.5 mg.
    public var holds: DoseQuantity { strength.held(inMilliliters: milliliters) }
    var heldMg: Double? { holds.unit == .mg ? holds.amount : nil }

    /// The same for a vial that is only being typed (`VialDraftEngine`), which has no row yet.
    public init?(_ quantity: DoseQuantity, strength: VialStrength, lotId: String, lotLabel: String) {
        guard let milliliters = strength.milliliters(of: quantity) else { return nil }
        self.init(units: milliliters * PkReconstitutionMath.u100UnitsPerMl, milliliters: milliliters, strength: strength,
                  lotId: lotId, lotLabel: lotLabel)
    }
}

/// What the wearer usually takes of one compound. There may be nothing usual: then there is no value of this type, and never
/// one of 0. The one answer for both phones.
public struct UsualDose: Codable, Sendable, Hashable {
    public enum Source: String, Codable, Sendable {
        /// The wearer's own: the middle one of their last five doses, or the dose they gave a compound of their own.
        case yours
        /// The catalogue's.
        case goose
    }

    public let amount: Double
    public let unit: DoseUnit
    public let source: Source
    public var quantity: DoseQuantity { DoseQuantity(amount, unit) }

    /// How many of the last doses are looked at, and how many it takes to go by them.
    static let lastDoses = 5
    static let enoughDoses = 3

    /// `logged` are the amounts logged of this compound, the newest last. `family` leaves out those that cannot be compared with
    /// what was typed; without it they are the ones measured like the newest. With fewer than three, the compound's own dose.
    public init?(logged: [DoseQuantity], spec: PkCompoundSpec?, family: UnitFamily? = nil) {
        // iOS stores 0 for a compound of the wearer's own that has no usual dose.
        let known = logged.filter { $0.amount.isFinite && $0.amount > 0 }
        let kind = family ?? known.last?.family ?? spec?.defaultDose.family
        let last = known.filter { $0.family == kind }.suffix(Self.lastDoses).sorted { $0.toCanonical() < $1.toCanonical() }
        if last.count >= Self.enoughDoses {
            // Of four, the lower of the two in the middle, so that the question comes sooner and not later.
            let middle = last[(last.count - 1) / 2]
            self.init(middle, .yours)
        } else if let own = spec?.defaultDose, own.amount.isFinite, own.amount > 0, family == nil || own.family == family {
            self.init(own, spec.flatMap { PkCompoundCatalog.findByIdOrAlias($0.id) } == nil ? .yours : .goose)
        } else {
            return nil
        }
    }

    private init(_ quantity: DoseQuantity, _ source: Source) {
        amount = quantity.amount
        unit = quantity.unit
        self.source = source
    }
}

/// What a form may fill in for a compound, all of it from the wearer's own doses of that same compound. Nothing here comes from
/// another compound, and what they never did is missing.
public struct CompoundHabit: Codable, Sendable, Hashable {
    public let usual: UsualDose?
    /// The unit and the route of the last dose they logged.
    public let lastUnit: DoseUnit?
    public let lastRoute: Route?

    /// `doses` may be of any compound and in any order. One worked out from a meal was not logged as a dose and is left out.
    public init(compoundId: String, doses: [DoseDueSlots.DoseEvidence], spec: PkCompoundSpec?) {
        let id = DoseDueSlots.canonicalCompoundId(compoundId)
        let own = doses.filter { dose in
            DoseDueSlots.canonicalCompoundId(dose.compoundId).equalsIgnoreCase(id)
                && dose.slotKey?.hasPrefix(DoseDueSlots.slotPrefix) != false
        }.sorted { $0.takenAtSec < $1.takenAtSec }
        usual = UsualDose(logged: own.compactMap(\.quantity), spec: spec)
        lastUnit = own.last { $0.quantity != nil }?.quantity?.unit
        lastRoute = own.last { $0.route != nil }?.route
    }
}

/// An amount at least `PendingDoseCommit.largeDoseMultiple` times the usual dose of its compound. It is for a question, and
/// blocks nothing.
public struct PendingDoseLargeAmount: Sendable, Equatable {
    /// The usual dose it was compared with.
    public let usual: DoseQuantity
    public let typed: DoseQuantity
    public let multiple: Double
    /// Both from the one vial the dose names. Nil without a vial, and where that vial cannot measure the amount.
    public let usualDraw: PendingSyringeDraw?
    public let typedDraw: PendingSyringeDraw?

    /// Nil when `quantity` is not large, and when nothing says what is usual. `recent` is what was logged of this compound, the
    /// newest last. With `vial`, an amount in mL is compared by what it holds.
    public init?(_ quantity: DoseQuantity, usualOf spec: PkCompoundSpec?, recent: [DoseQuantity] = [], from vial: InventoryLot? = nil) {
        self.init(quantity, usualOf: spec, recent: recent, typedDraw: vial.flatMap { PendingSyringeDraw(quantity, from: $0) })
    }

    init?(_ quantity: DoseQuantity, usualOf spec: PkCompoundSpec?, recent: [DoseQuantity], typedDraw: PendingSyringeDraw?) {
        var compared = quantity
        if quantity.family == .volume, let typedDraw {
            compared = typedDraw.holds
        }
        guard let usual = UsualDose(logged: recent, spec: spec, family: compared.family)?.quantity else { return nil }
        let multiple = compared.toCanonical() / usual.toCanonical()
        // 5 times 0.3 mg is not exactly 1.5 mg to a computer.
        guard multiple >= PendingDoseCommit.largeDoseMultiple * (1 - 1e-9) else { return nil }
        self.usual = usual
        self.typed = quantity
        self.multiple = multiple
        self.typedDraw = typedDraw
        usualDraw = typedDraw?.with(usual)
    }
}

/// A dose of a stack that its vial cannot give once the doses before it are out.
public struct StackShortfall: Codable, Sendable, Hashable {
    /// Its place in the stack, from 0.
    public let index: Int
    public let compoundId: String
    public let compoundName: String
    public let lotId: String
    public let lotLabel: String
    /// What it needs, and what the doses before it leave, both in `unitLabel`.
    public let neededAmount: Double
    public let leftAmount: Double
    public let unitLabel: String
    /// What it would draw. The draw names the vial and its strength.
    public let draw: PendingSyringeDraw?
}

/// Canonical immutable dose commit object (Sentence-Commit Safety Law):
/// button sentence, spoken label, syringe draw, draftHash, and persisted `DoseEvent` all derive from this single value.
public struct PendingDoseCommit: Sendable, Equatable {
    public let draft: PendingDoseDraft
    public let resolvedEpochSec: Int64
    public let nowMs: Int64
    public let zone: PkZone
    public let draftHash: String
    public let draw: PendingSyringeDraw?
    public let spec: PkCompoundSpec?
    /// The vial the draft names. It is here also when `draw` is nil, because the amount is not recorded or cannot be measured
    /// from it, so the lines above the button never say "no vial" of a dose that is saved with one.
    let vial: NamedVial?

    struct NamedVial: Sendable, Equatable {
        let label: String
        let strength: VialStrength?
        /// Its last day was over when the dose was taken.
        let expired: Bool
    }

    private init(
        draft: PendingDoseDraft,
        resolvedEpochSec: Int64,
        nowMs: Int64,
        zone: PkZone,
        draftHash: String,
        draw: PendingSyringeDraw?,
        spec: PkCompoundSpec?,
        vial: NamedVial?
    ) {
        self.draft = draft
        self.resolvedEpochSec = resolvedEpochSec
        self.nowMs = nowMs
        self.zone = zone
        self.draftHash = draftHash
        self.draw = draw
        self.spec = spec
        self.vial = vial
    }

    /// Validates a draft against available lots, wall clock, and explicit timezone.
    /// Returns `.failure` when incomplete or unsafe (e.g. a vial that cannot give it, non-positive amount, future time).
    /// `presets` are the store's, for a vial that needs one to be measured (`VialRule`). Nil when the caller has none to give.
    ///
    /// `isTapped`: the save itself, after the page has shown this draft and what is doubted about its vial. A doubt stops nothing then
    /// (`DoseRefusal.Reason.asksIfTaken`). The hash stays that of the draft as it was shown.
    public static func make(
        _ draft: PendingDoseDraft,
        lots: [InventoryLot],
        nowMs: Int64,
        zone: PkZone,
        customCompounds: [PkCompoundSpec] = [],
        presets: [PkPreset]? = nil,
        isTapped: Bool = false
    ) -> Result<PendingDoseCommit, PendingDoseBlockedError> {
        let spec = (customCompounds + PkCompoundCatalog.all).first {
            $0.id.caseInsensitiveCompare(draft.compoundId) == .orderedSame
        }
        let compoundName = CompoundName.given(draft.compoundName, id: draft.compoundId) ?? spec?.name
        var refusals: [DoseRefusal] = []
        func refuse(_ reason: DoseRefusal.Reason) {
            refusals.append(DoseRefusal(reason, compoundId: draft.compoundId, compoundName: compoundName))
        }
        let nowSec = PkLocalDate.floorDiv(nowMs, 1_000)

        if draft.compoundId.isKotlinBlank {
            refuse(.noCompound)
        }

        let resolvedAmount: (value: Double, unit: DoseUnit)?
        switch draft.amount {
        case .known(let value, let unit):
            if !value.isFinite || value <= 0.0 {
                refuse(.amountNotPositive)
                resolvedAmount = nil
            } else {
                resolvedAmount = (value, unit)
            }
        case .unrecorded:
            resolvedAmount = nil
        }

        var namesVial = false
        if case .confirmed = draft.lot { namesVial = true }
        if let (_, unit) = resolvedAmount, !BiohackStoreValidation.unitFits(unit, compoundId: draft.compoundId, namesVial: namesVial,
                                                                            customCompounds: customCompounds) {
            refuse(.unitMismatch)
        }

        let resolvedEpochSec: Int64
        switch draft.when {
        case .now:
            resolvedEpochSec = nowSec
        case .at(let epochSec):
            resolvedEpochSec = epochSec
            if epochSec > nowSec {
                refuse(.futureTime)
            }
        }

        // P1-8: Reject injection sites on non-parenteral routes so a saved site can never be hidden from the sentence.
        if !InjectionSiteRotationAdvisor.requiresRotation(route: draft.route),
           case .confirmed = draft.site {
            refuse(.invalidSiteForRoute)
        }

        var computedDraw: PendingSyringeDraw? = nil
        var vial: NamedVial? = nil
        if case .confirmed(let lotId, _, _) = draft.lot {
            let lot = lots.first { $0.id == lotId }
            vial = lot.map {
                NamedVial(label: $0.label, strength: $0.strength,
                          expired: VialRule.hasExpired($0, atSec: resolvedEpochSec, zone: zone))
            }
            let quantity = resolvedAmount.map { DoseQuantity($0.value, $0.unit) }
            switch VialRule.answer(lot, compoundId: draft.compoundId, quantity: quantity, route: draft.route, atSec: resolvedEpochSec,
                                   presets: presets, takenFromVial: draft.takenFromVial || isTapped, zone: zone) {
            case .gives:
                if let lot, let quantity { computedDraw = PendingSyringeDraw(quantity, from: lot) }
            case .refuses(let reason) where reason == .unitMismatch && refusals.contains(where: { $0.reason == .unitMismatch }):
                break  // the unit is wrong for the compound, whatever the vial
            case .refuses(let reason):
                refusals.append(DoseRefusal(reason, compoundId: draft.compoundId, compoundName: compoundName, lotId: lotId, lot: lot,
                                            quantity: quantity, zone: zone))
            }
        }

        if !refusals.isEmpty {
            return .failure(PendingDoseBlockedError(refusals: refusals))
        }

        let hash = computeDraftHash(draft: draft, resolvedEpochSec: resolvedEpochSec, zone: zone)
        return .success(PendingDoseCommit(
            draft: draft,
            resolvedEpochSec: resolvedEpochSec,
            nowMs: nowMs,
            zone: zone,
            draftHash: hash,
            draw: computedDraw,
            spec: spec,
            vial: vial
        ))
    }

    /// The doses of a stack that no longer fit once the doses before them have been drawn from the same vial, in order. `make`
    /// checks each dose against the whole vial; this checks them together, whatever units they are in: 0.25 mg and 0.05 mL from
    /// one vial are added. A dose that does not fit takes nothing from those after it, and the page asks of it "Was it taken from this
    /// vial?" (`takenFromVial`). A nil keeps the place of a dose that `make` refused by itself.
    public static func shortfalls(_ commits: [PendingDoseCommit?], lots: [InventoryLot], presets: [PkPreset]? = nil) -> [StackShortfall] {
        var left = Dictionary(lots.map { ($0.id, $0.remainingAmount) }, uniquingKeysWith: { first, _ in first })
        var short: [StackShortfall] = []
        for (index, commit) in commits.enumerated() {
            guard let commit, case .confirmed(let lotId, _, _) = commit.draft.lot, case .known(let value, let unit) = commit.draft.amount,
                  let lot = lots.first(where: { $0.id == lotId }), let remaining = left[lotId] else { continue }
            func answer(_ remaining: Double) -> VialRule.Answer {
                VialRule.answer(lot, compoundId: commit.draft.compoundId, quantity: DoseQuantity(value, unit), route: commit.draft.route,
                                atSec: commit.resolvedEpochSec, presets: presets, remaining: remaining,
                                takenFromVial: commit.draft.takenFromVial, zone: commit.zone)
            }
            switch answer(remaining) {
            case .gives(let draw): left[lotId] = max(0, remaining - (draw ?? 0))
            case .refuses(.lotTooSmall):
                var needed = 0.0
                if case .gives(let draw?) = answer(.infinity) { needed = draw }
                short.append(StackShortfall(
                    index: index, compoundId: commit.draft.compoundId, compoundName: commit.compoundName, lotId: lotId, lotLabel: lot.label,
                    neededAmount: needed, leftAmount: remaining, unitLabel: lot.unitLabel, draw: commit.draw))
            case .refuses: break
            }
        }
        return short
    }

    /// `shortfalls` as indexes into `commits`.
    package static func stackShortfalls(_ commits: [PendingDoseCommit], lots: [InventoryLot], presets: [PkPreset]? = nil) -> [Int] {
        shortfalls(commits, lots: lots, presets: presets).map(\.index)
    }

    /// How many times the usual dose is far enough above it to ask first.
    public static let largeDoseMultiple = 5.0

    /// Set when the amount is far above what the wearer usually takes, for the screen to ask before it saves. `recent` is what
    /// they have logged of this compound, the newest last. Nil for an ordinary amount, and when nothing says what is usual.
    package func largeAmount(recent: [DoseQuantity] = []) -> PendingDoseLargeAmount? {
        guard case .known(let value, let unit) = draft.amount else { return nil }
        return PendingDoseLargeAmount(DoseQuantity(value, unit), usualOf: spec, recent: recent, typedDraw: draw)
    }

    /// Deterministic SHA-256 hash over the canonical commit fields so `biohack.commitDose` rejects drifted previews.
    /// P0-1: For `.now`, hashes the biological day (04:00 rollover in `zone`) rather than the exact second, so tapping
    /// seconds/minutes after preview succeeds while crossing the 04:00 rollover forces a redraw (`draftHashMismatch`).
    /// P1-8: Includes `compoundName` so two drafts with different display names can never collide on one hash.
    package static func computeDraftHash(draft: PendingDoseDraft, resolvedEpochSec: Int64, zone: PkZone = .utc) -> String {
        let amountPart: String
        switch draft.amount {
        case .known(let v, let u): amountPart = "\(formatUnroundedAmount(v)):\(u.rawValue)"
        case .unrecorded: amountPart = "unrecorded"
        }
        let sitePart: String
        switch draft.site {
        case .confirmed(let s, let src): sitePart = "\(s.rawValue):\(src.rawValue)"
        case .notRecorded: sitePart = "notRecorded"
        }
        let lotPart: String
        switch draft.lot {
        case .confirmed(let id, let preset, let src): lotPart = "\(id):\(preset ?? ""):\(src.rawValue)"
        case .notRecorded: lotPart = "notRecorded"
        }
        let whenPart: String
        switch draft.when {
        case .now:
            let bioDay = DoseDueSlots.logicalDay(nowSec: resolvedEpochSec, zone: zone).description
            whenPart = "now:\(bioDay)"
        case .at(let ep):
            whenPart = "at:\(ep)"
        }
        let slotPart = draft.slot.map { "\($0.scheduleId)|\($0.slotKey)|\($0.programId)|\($0.scheduleStepIndex)" } ?? ""
        let hlPart = draft.overrideHalfLifeHours.map { formatUnroundedAmount($0) } ?? ""
        let canonical = ([
            draft.requestId,
            draft.compoundId.lowercased(),
            draft.compoundName,
            amountPart,
            draft.route.rawValue,
            draft.formulation.rawValue,
            draft.fedState.rawValue,
            sitePart,
            lotPart,
            whenPart,
            slotPart,
            draft.note,
            hlPart,
            draft.zoneId,
        ] + (draft.takenFromVial ? ["takenFromVial"] : []) + (draft.presetId.map { ["preset:\($0)"] } ?? [])).joined(separator: "\u{1F}")
        return Sha256.hex(Data(canonical.utf8))
    }

    /// Unrounded canonical number formatting (e.g. `0.5` -> `"0.5"`, `1.25` -> `"1.25"`, `100.0` -> `"100"`), for hashes.
    /// It writes `1e-05` for a very small amount; what a person reads is `DoseQuantity.exactAmountText`.
    package static func formatUnroundedAmount(_ value: Double) -> String {
        if value == value.rounded(.towardZero) && abs(value) < 1e15 {
            return String(Int64(value))
        }
        // Use Swift's exact shortest round-trip representation (never truncates decimals like `0.025`).
        return String(value)
    }

    /// What an undo message and a receipt call the doses they are about: `0.25 mg Semaglutide (SC Weekly)`, or `3 doses`.
    public static func formatReceiptSummary(doses: [DoseEvent]) -> String {
        guard doses.count == 1, let dose = doses.first else { return "\(doses.count) doses" }
        if let words = dose.journalQuantity { return "\(words) \(dose.compoundName)" }
        return GooseFormatter.dose(GooseFormatter.amount(dose.doseUnknown ? nil : dose.doseAmount, unit: dose.doseUnit),
                                   compound: dose.compoundName)
    }

    // MARK: What is said before a save

    /// This dose as the lines above a save button name it.
    public var savedDose: GooseSavedDose {
        GooseSavedDose(amount: amount, compound: compoundName, route: draft.route, site: siteCode,
                       draw: vial.map {
                           GooseFormatter.draw(units: draw?.units, milliliters: draw?.milliliters, vial: $0.label,
                                               strength: $0.strength?.perMl, strengthUnit: $0.strength?.unit ?? .mg)
                       },
                       vialExpired: vial?.expired ?? false)
    }

    /// The lines above a save button, for every dose the button saves. Show them as they come: which doses share a line, and
    /// where the time goes, is decided over all of them. The doses of one save share one time, so the first one's is said.
    /// For a dose being edited, pass the offset and the place it was logged at. What a dose keeps besides (`alsoSaved`) is on a line of its own.
    public static func savedLines(_ commits: [PendingDoseCommit], loggedOffsetSec: Int? = nil, place: String? = nil) -> [String] {
        guard let first = commits.first else { return [] }
        let lines = GooseFormatter.savedSentence(commits.map(\.savedDose), takenAt: first.takenAt, zone: first.zone, today: first.today,
                                                 loggedOffsetSec: loggedOffsetSec, place: place)
        return lines + commits.filter { !$0.alsoSaved.isEmpty }.map { "\($0.compoundName): \($0.alsoSaved.joined(separator: ", "))" }
    }

    /// What is saved with the dose and is not the default. A form shows the last ones chosen, and a repeat copies them from a dose that is
    /// not on the page, so every sentence above a save says them.
    public var alsoSaved: [String] {
        var parts: [String] = []
        if draft.formulation != spec?.defaultFormulation ?? .immediateRelease {
            parts.append(draft.formulation == .immediateRelease ? "immediate release" : "extended release")
        }
        switch draft.fedState {
        case .auto: break
        case .fed: parts.append("with food")
        case .fasted: parts.append("on an empty stomach")
        }
        if let own = draft.overrideHalfLifeHours { parts.append("half-life \(PendingDoseCommit.formatUnroundedAmount(own)) h for this dose") }
        if !draft.note.isKotlinBlank { parts.append("with a note") }
        return parts
    }

    /// The whole dose as one text, on the save buttons of the old screens: `Log 0.25 mg Semaglutide (SC Weekly),
    /// subcutaneous, left thigh, from Vial A, with food, now`. A new screen shows `savedLines`, which have the draw too.
    public func sentence() -> String {
        var parts = ["Log " + GooseFormatter.dose(amount, compound: compoundName),
                     draft.route == .ivBolus ? "IV bolus" : draft.route.label.lowercasedUS]
        if InjectionSiteRotationAdvisor.requiresRotation(route: draft.route) {
            let site = GooseFormatter.site(siteCode) ?? "Site not recorded"
            parts.append(siteCode == nil ? "site not recorded" : site.prefix(1).lowercased() + site.dropFirst())
        }
        if let vial { parts.append("from \(vial.label)") }
        parts += alsoSaved
        parts.append(takenAt.map { GooseFormatter.doseDateTime($0, zone: zone, today: today) } ?? "now")
        return parts.joined(separator: ", ")
    }

    /// `sentence()` as a screen reader says it.
    public func spoken() -> String {
        let text = sentence()
        guard let range = text.range(of: amount.text) else { return text }
        return text.replacingCharacters(in: range, with: amount.spoken)
    }

    private var amount: GooseReadout {
        switch draft.amount {
        case .known(let value, let unit): GooseFormatter.amount(value, unit: unit)
        case .unrecorded: GooseFormatter.amount(nil, unit: nil)
        }
    }

    /// False for a compound that Goose does not know, such as one of Android's own library. Its unit is then taken at its word, and the page
    /// says so: 2000 mg of something that is measured in IU would pass.
    public var isUnitChecked: Bool {
        if case .unrecorded = draft.amount { return true }
        return spec != nil || PkCompoundCatalog.findByIdOrAlias(draft.compoundId) != nil
    }

    /// The name `event` stores, and the one to show.
    public var compoundName: String {
        CompoundName.given(draft.compoundName, id: draft.compoundId) ?? spec?.name ?? CompoundName.unknown
    }

    private var siteCode: String? {
        if case .confirmed(let site, _) = draft.site { site.rawValue } else { nil }
    }

    /// Nil for a dose taken now.
    private var takenAt: Int64? {
        if case .at(let epochSec) = draft.when { epochSec } else { nil }
    }

    private var today: PkLocalDate { DoseDueSlots.logicalDay(nowSec: PkLocalDate.floorDiv(nowMs, 1_000), zone: zone) }

    /// Produces the exact `DoseEvent` written to `SqliteBiohackStore` (zero drift possible vs `sentence()`).
    public func event(tapMs: Int64, doseId: String? = nil) throws -> DoseEvent {
        try pkRequire(doseId != nil || !draft.requestId.isKotlinBlank, "A dose is saved under the id that its form made when it opened.")
        let effectiveDoseId = doseId ?? PendingDoseDraft.doseId(ofRequest: draft.requestId)
        let doseAmount: Double
        let doseUnit: DoseUnit
        let doseMg: Double
        let unknown: Bool
        switch draft.amount {
        case .known(let val, let unit):
            doseAmount = val
            doseUnit = unit
            let qty = DoseQuantity(val, unit)
            // A volume counts as the mass it held, by the strength of its own vial.
            doseMg = qty.family == .mass ? qty.toCanonical()
                : unit == .ml ? draw?.heldMg ?? 0.0 : 0.0
            unknown = false
        case .unrecorded:
            // In the compound's own unit, for the amount that is added later (`BiohackStoreValidation.withOwnUnit`).
            doseAmount = 0.0
            doseUnit = spec?.defaultDose.unit ?? .mg
            doseMg = 0.0
            unknown = true
        }
        let site: InjectionSite?
        let siteSource: String?
        switch draft.site {
        case .confirmed(let s, let src):
            site = s
            siteSource = src.rawValue
        case .notRecorded:
            site = nil
            siteSource = nil
        }
        let lotId: String?
        let presetId: String?
        switch draft.lot {
        case .confirmed(let lid, let pid, _):
            lotId = lid
            presetId = pid
        case .notRecorded:
            lotId = nil
            presetId = draft.presetId
        }
        let finalEpochSec: Int64
        switch draft.when {
        case .now: finalEpochSec = resolvedEpochSec
        case .at(let ep): finalEpochSec = ep
        }
        _ = tapMs
        return try DoseEvent(
            effectiveDoseId,
            draft.compoundId,
            compoundName,
            doseMg,
            finalEpochSec,
            spec?.halfLifeHours ?? 0.0,
            doseAmount: doseAmount,
            doseUnit: doseUnit,
            route: draft.route,
            formulation: draft.formulation,
            fedState: draft.fedState,
            scheduleId: draft.slot?.scheduleId,
            doseUnknown: unknown,
            note: draft.note,
            overrideHalfLifeHours: draft.overrideHalfLifeHours,
            sourceKind: draft.slot != nil ? .schedule : .manual,
            externalRefId: draft.slot?.slotKey,
            userModified: false,
            utcOffsetSeconds: zone.offsetSec(atEpoch: finalEpochSec),
            injectionSite: site,
            injectionSiteSource: siteSource,
            programId: draft.slot?.programId,
            lotId: lotId,
            presetId: presetId,
            stackCaptureId: nil,
            scheduleStepIndex: draft.slot?.scheduleStepIndex
        )
    }
}

extension BiohackStore {
    /// The vials that `PendingDoseCommit.make` judges `drafts` by: all there are, and a deleted one that a draft names. The check
    /// refuses that one, and only with the vial in hand can the refusal say its name, as that of the save does (`VialRule.check`).
    /// Every check over the store takes its vials from here. A list of vials to choose from is `listInventoryLots`.
    public func lots(for drafts: [PendingDoseDraft]) throws -> [InventoryLot] {
        var lots = try listInventoryLots(compoundId: nil, activeOnly: false)
        for draft in drafts {
            guard case .confirmed(let lotId, _, _) = draft.lot, !lots.contains(where: { $0.id == lotId }) else { continue }
            if let deleted = try getInventoryLot(lotId) { lots.append(deleted) }
        }
        return lots
    }
}
