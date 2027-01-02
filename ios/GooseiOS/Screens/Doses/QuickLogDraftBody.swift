import GooseAppState
import GooseBiohack
import StrandCore
import SwiftUI

/// Circadian-ranked usual doses from real history (`CaptureRanker`: 14-day recency × 2-hour circadian affinity).
enum GooseUsualDoses {
    static func rank(doses: [GooseDoseRecord], nowEpochSec: Int64, timeZone: TimeZone, limit: Int) -> [GooseDoseRecord] {
        guard limit > 0, !doses.isEmpty else { return [] }
        let nowOffset = timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(nowEpochSec)))
        guard let nowInstant = CaptureInstant(utcSeconds: Int(nowEpochSec), tzOffsetSeconds: nowOffset) else { return [] }
        let targetDay = nowInstant.logicalDay()
        let wallSec = ((Int(nowEpochSec) + nowOffset) % 86_400 + 86_400) % 86_400
        let hourOfDay = Double(wallSec) / 3_600.0
        var latestByKey: [String: GooseDoseRecord] = [:]
        var events: [CaptureEvent] = []
        events.reserveCapacity(doses.count)
        for d in doses where d.takenAtEpochSec <= nowEpochSec && d.doseUnknown != true && d.journalQuantity == nil && d.amount > 0 {
            guard let canonical = CanonicalDoseAmount(amount: d.amount, unit: d.unit) else { continue }
            let offset = timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(d.takenAtEpochSec)))
            guard let at = CaptureInstant(utcSeconds: Int(d.takenAtEpochSec), tzOffsetSeconds: offset) else { continue }
            let template = CaptureTemplate.dose(CaptureDose(compoundId: d.compoundId, amount: canonical))
            events.append(CaptureEvent(item: template, at: at))
            if let existing = latestByKey[template.key] {
                if d.takenAtEpochSec >= existing.takenAtEpochSec { latestByKey[template.key] = d }
            } else {
                latestByKey[template.key] = d
            }
        }
        let ranked = CaptureRanker.rank(history: events, targetDay: targetDay, hourOfDay: hourOfDay, limit: limit).recents
        return ranked.compactMap { latestByKey[$0.item.key] }
    }
}

/// The three modes of the capture deck (`Dose | Food | Activity`).
enum GooseCaptureMode: String, CaseIterable, Identifiable {
    case dose = "Dose"
    case meal = "Food"
    case activity = "Activity"
    var id: Self { self }
    var label: String { rawValue }
    /// Stable accessibility key (`dose` / `meal` / `activity`) decoupled from display label.
    var key: String {
        switch self {
        case .dose: "dose"
        case .meal: "meal"
        case .activity: "activity"
        }
    }
}

/// Explicit draft fields driving `PendingDoseCommit.make(...)`. Zero invented defaults for compound, site, or lot.
struct GooseQuickDoseDraft: Equatable, Codable {
    var requestId: String = "req-\(UUID().uuidString.lowercased())"
    var compoundId: String = "" { didSet { if compoundId != oldValue { (ownName, vialsExpired) = (nil, nil) } } }
    /// The name the owner gave a compound of their own; the catalogue knows only its id.
    var ownName: String? = nil
    /// A recipe's item whose compound the user has deleted, or nobody knows. It stays in the stack, and is refused by name.
    var compoundIsGone: Bool? = nil
    /// A recipe's injection whose every open vial has expired: it can be saved with no vial, and says why it has none.
    var vialsExpired: Bool? = nil
    /// The amount as typed, with its unit: one value from the core, so a number is never read in another unit.
    var entry = DoseAmountEntry(unit: .mg)
    var doseUnknown: Bool = false
    var route: Route = .oral
    var formulation: Formulation = .immediateRelease
    var fed: FedState = .auto
    var siteDecision: IntakeSiteDecision = .notRecorded
    private(set) var lotDecision: IntakeLotDecision = .notRecorded
    /// The owner chose the vial, or "No vial", so nothing is offered over it.
    private(set) var vialChosen = false
    /// The user's yes to "Was it taken from this vial?", for a vial that Goose counts as expired or too empty.
    var takenFromVial: Bool? = nil
    /// Nobody said yet in which unit, or which way. What `entry` and `route` hold is then no answer, and nothing is saved with it.
    private(set) var asksUnit: Bool? = nil
    private(set) var asksRoute: Bool? = nil
    var slot: PendingDoseSlotRef? = nil
    var note: String = ""
    var overrideHalfLifeHours: Double? = nil

    var amountText: String {
        get { entry.text }
        set { entry.text = newValue }
    }
    var unit: DoseUnit { entry.unit }
    var amount: Double? { doseUnknown ? nil : entry.quantity?.amount }

    /// The amount as typed, with its unit. "Amount not recorded" while there is none.
    var readout: GooseReadout { GooseFormatter.amount(typed: doseUnknown ? nil : entry.text, unit: entry.unit) }

    var amountIssue: String? {
        guard !doseUnknown else { return nil }
        let text = amountText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        return amount == nil ? "Enter a dose above 0" : nil
    }

    var compoundName: String {
        guard !compoundId.isEmpty else { return "" }
        return PkCompoundCatalog.findByIdOrAlias(compoundId)?.name ?? ownName ?? GooseSnapshotStore.compoundName(compoundId)
    }

    var selectedSite: InjectionSite? {
        if case .confirmed(let site, _) = siteDecision { return site }
        return nil
    }

    /// The vial the save will record: none on a route that draws from no vial.
    var selectedLotId: String? {
        guard InjectionSiteRotationAdvisor.requiresRotation(route: route) else { return nil }
        if case .confirmed(let lotId, _, _) = lotDecision { return lotId }
        return nil
    }

    /// Filled in: a compound with an amount, or one marked not recorded.
    var isFilled: Bool { !compoundId.isEmpty && (doseUnknown || amount != nil) }

    /// Nothing started: no compound, no amount.
    var isBlank: Bool {
        compoundId.isEmpty && !doseUnknown && amountText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// What the route pickers set. A site the new route does not use and a vial it cannot draw from go with the old
    /// route, so neither is saved out of sight (DOSES-014).
    var pickedRoute: Route {
        get { route }
        set {
            route = newValue
            asksRoute = nil
            guard InjectionSiteRotationAdvisor.requiresRotation(route: newValue) else {
                siteDecision = .notRecorded
                clearVial()
                return
            }
            if let site = selectedSite, !SiteRotationSheet.zones(for: newValue).contains(where: { $0.site == site }) {
                siteDecision = .notRecorded
            }
        }
    }

    // MARK: The vial

    /// The owner's own choice: a vial, or `nil` for "No vial".
    mutating func pickVial(_ lotId: String?) {
        lotDecision = lotId.map { .confirmed(lotId: $0, presetId: nil, source: .userPicked) } ?? .notRecorded
        vialChosen = true
        takenFromVial = nil
    }

    /// The dose was taken from this vial already, also when Goose counts it as expired or too empty.
    mutating func pickTakenVial(_ lotId: String) {
        pickVial(lotId)
        takenFromVial = true
    }

    /// Several open vials can give the dose and the owner has not said which.
    func asksWhichVial(lots: [InventoryLot], presets: [PkPreset], atSec: Int64, zone: PkZone) -> Bool {
        guard !vialChosen, selectedLotId == nil, !doseUnknown, InjectionSiteRotationAdvisor.requiresRotation(route: route),
              let quantity = entry.quantity else { return false }
        return DoseDueSlots.usableLots(compoundId: compoundId, quantity: quantity, route: route, lots: lots, presets: presets, atSec: atSec,
                                       zone: zone).filter { $0.closedDayIso == nil }.count > 1
    }

    /// Its vial's last day was over by `atSec`, and the owner said that the dose came from it.
    func wasTakenFromExpired(lots: [InventoryLot], atSec: Int64, zone: PkZone) -> Bool {
        guard takenFromVial == true, let lot = lots.first(where: { $0.id == selectedLotId }) else { return false }
        return VialRule.hasExpired(lot, atSec: atSec, zone: zone)
    }

    /// Leaves out a vial that Goose offered, for the question whether the owner changed anything.
    mutating func dropOfferedVial() {
        if !vialChosen { lotDecision = .notRecorded }
    }

    /// Until the owner chooses, the dose's only usable vial is picked and named, by the core's one rule
    /// (`DoseDueSlots.drawLot`). With none, or more than one, there is no vial.
    mutating func offerVial(lots: [InventoryLot], presets: [PkPreset], atSec: Int64) {
        // Without its amount the dose keeps the vial it had: that stays on the record, and nothing goes down.
        guard !vialChosen, !doseUnknown else { return }
        let quantity = compoundId.isEmpty ? nil : entry.quantity
        lotDecision = quantity.flatMap {
            DoseDueSlots.drawLot(compoundId: compoundId, quantity: $0, route: route, lots: lots, presets: presets, atSec: atSec)?.decision
        } ?? .notRecorded
    }

    /// What the row "Vial" says. With several that can give the dose and none picked it asks: "No vial" is the owner's own
    /// choice. Two open vials of one name are told apart by what is left.
    static func vialWords(_ dose: GooseQuickDoseDraft, vials: [InventoryLot], listed: [InventoryLotStatus], usable: Int) -> String {
        guard let id = dose.selectedLotId else { return !dose.vialChosen && usable > 1 ? "Choose a vial" : "No vial" }
        guard let vial = vials.first(where: { $0.id == id }) else { return listed.first { $0.id == id }?.label ?? "Vial not found" }
        return GooseVialBench.name(id, vial.label, among: vials)
    }

    private mutating func clearVial() {
        lotDecision = .notRecorded
        vialChosen = false
        takenFromVial = nil
    }

    // MARK: What the form fills in

    /// A compound picked from the list. Its unit and its route are the ones the user last logged it with, or the one unit that
    /// measures it. What nobody said stays open: a suggestion of the catalogue is no answer.
    mutating func choose(_ spec: PkCompoundSpec, habit: CompoundHabit) {
        guard spec.id != compoundId else { return }
        pickCompound(spec.id, own: spec)
        let units = spec.units()
        if let unit = habit.lastUnit.flatMap({ units.contains($0) ? $0 : nil }) ?? (units.count == 1 ? units[0] : nil) {
            entry = DoseAmountEntry(unit: unit)
        } else {
            asksUnit = true
        }
        if let last = habit.lastRoute { route = last } else { asksRoute = true }
    }

    /// The unit of the menu. A number that was typed before there was a unit stays as it is; afterwards it is converted or cleared.
    mutating func chooseUnit(_ unit: DoseUnit) {
        if asksUnit == true { entry = DoseAmountEntry(text: entry.text, unit: unit) } else { entry.pickedUnit = unit }
        asksUnit = nil
        doseUnknown = false
    }

    /// "Amount not recorded": the dose is listed with its time, and has no number.
    mutating func leaveOutAmount() {
        amountText = ""
        doseUnknown = true
    }

    /// Takes a usual dose that stood beside the empty field. It fills the amount and its unit, and nothing else.
    mutating func takeAmount(_ quantity: DoseQuantity) {
        entry = DoseAmountEntry(quantity)
        asksUnit = nil
        doseUnknown = false
    }

    /// `own` is the spec of a compound of the wearer's own, which the catalogue does not have: its unit, route and form are
    /// filled in as a catalogue compound's are.
    mutating func pickCompound(_ id: String, own: PkCompoundSpec? = nil) {
        let catalogued = PkCompoundCatalog.findByIdOrAlias(id)
        let nextSpec = catalogued ?? own
        let resolvedId = nextSpec?.id ?? id
        guard resolvedId != compoundId else { return }
        compoundId = resolvedId
        if catalogued == nil { ownName = own?.name }
        entry = DoseAmountEntry(unit: nextSpec?.defaultDose.unit ?? unit)
        doseUnknown = false
        siteDecision = .notRecorded
        clearVial()
        slot = nil
        overrideHalfLifeHours = nil
        (asksUnit, asksRoute) = (nil, nil)
        if let nextSpec {
            route = nextSpec.defaultRoute
            formulation = nextSpec.defaultFormulation
        }
    }

    mutating func applyUsual(_ usual: GooseDoseRecord) {
        let spec = PkCompoundCatalog.findByIdOrAlias(usual.compoundId)
        compoundId = spec?.id ?? usual.compoundId
        entry = DoseAmountEntry(DoseQuantity(usual.amount, usual.unit))
        doseUnknown = usual.doseUnknown ?? false
        route = usual.route ?? spec?.defaultRoute ?? .oral
        formulation = usual.formulation ?? spec?.defaultFormulation ?? .immediateRelease
        fed = usual.fedState ?? .auto
        siteDecision = .notRecorded
        clearVial()
        slot = nil
        (asksUnit, asksRoute) = (nil, nil)
    }

    func toPendingDraft(when: PendingDoseWhen, zone: TimeZone) -> PendingDoseDraft {
        let effectiveAmount: PendingDoseAmount
        if doseUnknown {
            effectiveAmount = .unrecorded
        } else if let amount {
            effectiveAmount = .known(value: amount, unit: unit)
        } else {
            effectiveAmount = .known(value: 0, unit: unit)
        }
        // Only an injected dose has a site and a vial, and the core says which routes are injected.
        let injected = InjectionSiteRotationAdvisor.requiresRotation(route: route)
        let effectiveSite: IntakeSiteDecision = injected ? siteDecision : .notRecorded
        let effectiveLot: IntakeLotDecision = injected ? lotDecision : .notRecorded
        return PendingDoseDraft(
            requestId: requestId,
            compoundId: compoundId,
            compoundName: compoundName,
            amount: effectiveAmount,
            route: route,
            formulation: formulation,
            fedState: fed,
            site: effectiveSite,
            lot: effectiveLot,
            when: when,
            slot: slot,
            note: note,
            overrideHalfLifeHours: overrideHalfLifeHours,
            zoneId: zone.identifier,
            takenFromVial: injected && takenFromVial == true
        )
    }

    func record(at epochSec: Int64, id: String = "") -> GooseDoseRecord? {
        guard !compoundId.isEmpty else { return nil }
        let value = doseUnknown ? 0 : (amount ?? 0)
        guard doseUnknown || value > 0 else { return nil }
        return GooseDoseRecord(
            id: id, compoundId: compoundId, amount: value, unit: unit, takenAtEpochSec: epochSec,
            route: route, formulation: formulation, fedState: fed, doseUnknown: doseUnknown,
            overrideHalfLifeHours: overrideHalfLifeHours,
            scheduleId: slot?.scheduleId, externalRefId: slot?.slotKey,
            injectionSite: selectedSite, programId: slot?.programId,
            lotId: selectedLotId, scheduleStepIndex: slot?.scheduleStepIndex
        )
    }

    /// This entry as the core reads it when asked about a due slot.
    func evidence(takenAt epochSec: Int64) -> DoseDueSlots.DoseEvidence {
        DoseDueSlots.DoseEvidence(compoundId: compoundId, takenAtSec: epochSec, slotKey: slot?.slotKey,
                                  quantity: doseUnknown ? nil : entry.quantity, scheduleId: slot?.scheduleId,
                                  stepIndex: slot?.scheduleStepIndex, id: requestId, route: route)
    }

    func draftPkInput(at epochSec: Int64?) -> PkDoseInput? {
        epochSec.flatMap { try? record(at: $0, id: "preview-draft")?.pkInput() }
    }
}

enum QuickLogFormatting {
    static func text(_ value: Double) -> String {
        GooseFormat.number(value, digits: abs(value.rounded() - value) < 1e-4 ? 0 : 2) ?? ""
    }

    /// Every digit, as the core writes an amount for a person to read.
    static func exactText(_ value: Double) -> String { DoseQuantity(value, .mg).exactAmountText }

    static func routeShort(_ route: Route) -> String {
        switch route {
        case .subcutaneous: "SC"
        case .intramuscular: "IM"
        default: route.label
        }
    }
}

extension DoseRefusal {
    /// The formatter's one sentence for the reason, with the vial's own name. Whoever shows it for one dose of several, or after a save,
    /// puts the compound's name in front. `vials` tell two of one name apart.
    func words(among vials: [InventoryLot] = []) -> String {
        let vial = lotLabel.map { label in lotId.map { GooseVialBench.name($0, label, among: vials) } ?? label }
        // With `unitMismatch` a vial says that the vial cannot measure the unit, also when nobody knows its name.
        return GooseFormatter.refusal(reason, vial: vial ?? (lotId == nil ? nil : "The vial"), mixed: lotDayIso.flatMap(PkLocalDate.init(iso:)))
    }
}
