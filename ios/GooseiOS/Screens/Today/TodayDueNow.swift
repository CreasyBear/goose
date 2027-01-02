import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

/// What the user chose for the doses that are due, and a stack that was saved in part. The shell holds one and hands it to Today and
/// Journal, so the two never name two vials for one dose. A choice is for that one dose: it goes when the dose is taken or skipped, and
/// counts no more when the vial can no longer give it.
@Observable @MainActor
final class GooseDueChoices {
    typealias Vial = DueNowRead.Vial

    /// The doses of one tap that were stored, while others of it were not.
    struct Part {
        struct Dose: Identifiable, Equatable {
            /// Its slot.
            let id: String
            let compoundId: String
            let doseId: String
            let amount: GooseReadout
            let vial: String?
        }

        let saved: [Dose]
        let of: Int
        let at: Int64
        let receipt: GooseUndoReceipt
    }

    fileprivate(set) var vials: [String: Vial] = [:]
    fileprivate(set) var part: Part?

    fileprivate func settle(_ slotKeys: [String]) { for key in slotKeys { vials[key] = nil } }
}

/// The due doses of a day as the core lists them, each with its slot and the vials that can give it.
enum TodayDueLayout {
    typealias Due = DueNowRead

    static func due(_ bundle: GooseSnapshotBundle, state: DoseDueState? = nil, atSec: Int64) -> [Due] {
        bundle.today.dueNow(atSec: atSec, zone: bundle.inputs.today.zone.pkZone, state: state, vials: bundle.vials,
                            vialPresets: bundle.vialPresets, dueSnoozes: bundle.dueSnoozes)
    }

    static func vial(_ due: Due, chosen: GooseDueChoices.Vial?) -> DueDoseLot? { due.vial(chosen) }

    static func needsVial(_ due: Due, chosen: GooseDueChoices.Vial?) -> Bool { due.needsVial(chosen) }

    /// The vials these rows name, by schedule id: what Take passes to the core, and all it may draw from.
    static func decisions(_ due: [Due], chosen: [String: GooseDueChoices.Vial]) -> [String: IntakeLotDecision] {
        var out: [String: IntakeLotDecision] = [:]
        for one in due {
            guard let lot = vial(one, chosen: chosen[one.id]) else { continue }
            let isPicked = chosen[one.id] == .lot(lot.lotId)
            out[one.item.scheduleId] = isPicked ? .confirmed(lotId: lot.lotId, presetId: lot.presetId, source: .userPicked) : lot.decision
        }
        return out
    }

    /// After a Take that stored nothing: the first dose that the core draws from its vial only with the user's word, because the vial's last
    /// day is over or too little is counted in it. Nothing when another reason comes first, which no word answers. The core judges each vial
    /// here by the rule of the save itself (`VialRule`). `said` has the slots with a yes already.
    static func fromVial(_ due: [Due], chosen: [String: GooseDueChoices.Vial], said: Set<String>, lots: [InventoryLot], presets: [PkPreset],
                         atSec: Int64, zone: PkZone) -> (about: Due, lot: InventoryLot, isExpired: Bool)? {
        // What the doses before it on this card leave in a vial.
        var left: [String: Double] = [:]
        for one in due {
            guard let id = vial(one, chosen: chosen[one.id])?.lotId else { continue }
            let lot = lots.first { $0.id == id }
            switch VialRule.answer(lot, compoundId: one.item.compoundId, quantity: DoseQuantity(one.item.amount, one.item.unit), route: one.item.route,
                                   atSec: atSec, presets: presets, remaining: left[id], takenFromVial: said.contains(one.id), zone: zone) {
            case .gives(let draw):
                if let draw, let lot { left[id] = max((left[id] ?? lot.remainingAmount) - draw, 0) }
            case .refuses(let reason):
                guard reason.asksIfTaken, let lot else { return nil }
                return (one, lot, reason == .expiredLot)
            }
        }
        return nil
    }

    /// A vial and what to draw from it. Units never stand here without their vial and its strength.
    static func draw(_ lot: DueDoseLot, among vials: [InventoryLot]) -> GooseDraw {
        GooseFormatter.draw(units: lot.u100Units, milliliters: lot.milliliters, vial: GooseVialBench.name(lot.lotId, lot.label, among: vials),
                            strength: lot.strength?.perMl, strengthUnit: lot.strength?.unit ?? .mg)
    }
}

/// The due card as a value: what stands in each of its places. Today and Journal draw the same one.
struct TodayDueCard: Equatable {
    struct Row: Identifiable, Equatable {
        let id: String
        let compoundId: String
        let name: String
        let mark: GooseMark
        /// `0.25 mg, subcutaneous`, or `Saved 22:36, 0.25 mg from Vial A`.
        let detail: String
        /// The part of `detail` in primary.
        var amount: GooseReadout?
        /// Since when, where the doses differ in that.
        var since: String?
        /// What was logged by hand of the same compound today. It is seen before the tap.
        var byHand: String?
        var vial: Vial?
        var problem: String?
        var isSaved = false
    }

    struct Vial: Equatable {
        /// Nothing while the user has to choose.
        let draw: GooseDraw?
        let canBeUsed: Int
        /// Why there is none.
        var reason: String?
    }

    let title: String
    /// With a middle mark: overdue, and true of every dose here.
    let status: String?
    let lines: [String]
    let rows: [Row]
    /// What Take will save, or what it waits for.
    let saved: String
    let skip: String
    let take: String
    let canTake: Bool

    static let notSaved = "Not saved. The phone could not write it"

    /// Nothing when no dose is due and no stack is half saved.
    @MainActor
    static func make(_ due: [TodayDueLayout.Due], in bundle: GooseSnapshotBundle, choices: GooseDueChoices, atSec: Int64) -> TodayDueCard? {
        let part = choices.part.flatMap { part in due.isEmpty ? nil : part }
        guard !due.isEmpty else { return nil }
        let zone = bundle.inputs.today.zone.pkZone, today = DoseDueSlots.logicalDay(nowSec: atSec, zone: zone)

        func since(_ one: TodayDueLayout.Due) -> String {
            let at = one.slot.scheduledEpochSec
            return one.snoozedUntil.map { GooseFormatter.doseSnoozed(due: at, until: $0, zone: zone) }
                ?? GooseFormatter.dueSince(at, zone: zone, overdue: one.phase == .overdue)
        }
        // One line speaks for all only when it is true of each of them.
        let all = Set(due.map(since)), common = all.count == 1 && part == nil ? due.first : nil
        let isOverdue = common.map { $0.phase == .overdue && $0.snoozedUntil == nil } ?? false

        let waiting = due.filter { TodayDueLayout.needsVial($0, chosen: choices.vials[$0.id]) }
        let open = due.map { one in
            Row(id: one.id, compoundId: one.item.compoundId, name: one.item.compoundName, mark: RecoveryBoard.mark(one.item.compoundId, bundle),
                detail: GooseFormatter.doseRow(one.amount, route: one.item.route), amount: one.amount, since: common == nil && part == nil ? since(one) : nil,
                byHand: bundle.dueByHand[one.id].flatMap { GooseFormat.loggedByHand($0.doses, plainDay: $0.plainDay, zone: bundle.timeZone) },
                vial: one.isInjected ? vial(one, in: bundle, chosen: choices.vials[one.id], today: today) : nil,
                problem: part == nil ? nil : notSaved)
        }
        let stored = (part?.saved ?? []).map { dose in
            Row(id: dose.id, compoundId: dose.compoundId, name: GooseAppModel.compoundName(dose.compoundId), mark: RecoveryBoard.mark(dose.compoundId, bundle),
                detail: GooseFormatter.savedAt(part?.at ?? atSec, amount: dose.amount, vial: dose.vial, zone: zone), isSaved: true)
        }
        let siteMissing = due.contains { InjectionSiteRotationAdvisor.requiresRotation(route: $0.item.route) }
        let saved: String = if !waiting.isEmpty {
            GooseFormatter.chooseVial(for: waiting.map(\.item.compoundName), doses: due.count)
        } else if part != nil, due.count == 1 {
            GooseFormatter.takeLine(due[0].amount, compound: due[0].item.compoundName, now: atSec, zone: zone, siteMissing: siteMissing)
        } else {
            GooseFormatter.takeLine(doses: due.count, now: atSec, zone: zone, siteMissing: siteMissing)
        }
        return TodayDueCard(
            title: part.map { GooseFormatter.savedInPart(saved: $0.saved.count, of: $0.of) } ?? GooseFormatter.dosesDue(due.count),
            status: isOverdue ? common.map(since) : nil, lines: isOverdue ? [] : common.map { [since($0)] } ?? [], rows: stored + open, saved: saved,
            skip: part.map { GooseFormatter.button(.undo, doses: $0.saved.count) } ?? (due.count == 1 ? "Skip" : GooseFormatter.button(.skip, doses: due.count)),
            take: !waiting.isEmpty ? "Choose a vial" : due.count == 1 ? GooseFormatter.button(.take, amount: due[0].amount)
                : GooseFormatter.button(.take, doses: due.count),
            canTake: waiting.isEmpty)
    }

    private static func vial(_ due: TodayDueLayout.Due, in bundle: GooseSnapshotBundle, chosen: GooseDueChoices.Vial?, today: PkLocalDate) -> Vial {
        if let lot = TodayDueLayout.vial(due, chosen: chosen) {
            return Vial(draw: TodayDueLayout.draw(lot, among: bundle.vials), canBeUsed: due.usable.count)
        }
        let none = GooseFormatter.draw(units: nil, milliliters: nil, vial: nil, strength: nil)
        if chosen == .noVial, let first = due.usable.first {
            let reason = due.usable.count == 1 ? GooseFormatter.vialCanBeUsed(GooseVialBench.name(first.lotId, first.label, among: bundle.vials))
                : GooseFormatter.canBeUsed(due.usable.count)
            return Vial(draw: none, canBeUsed: due.usable.count, reason: reason)
        }
        if !due.usable.isEmpty { return Vial(draw: nil, canBeUsed: due.usable.count) }
        // The core says which vials have expired.
        let id = JournalPage.canonical(due.item.compoundId)
        let expired = bundle.substances.inventoryLots.last { $0.isExpired && JournalPage.canonical($0.compoundId) == id }
        let reason = expired.flatMap { lot in
            lot.lastDayIso.flatMap(PkLocalDate.init(iso:)).map { GooseFormatter.vialExpired(lot.label, lastDay: $0, today: today) }
        }
        return Vial(draw: none, canBeUsed: 0, reason: reason)
    }
}

/// A dose of another amount was logged by hand near the time of a due one. The card asks once whether it was that one.
struct TodayNearDose: Equatable {
    let due: TodayDueLayout.Due
    let logged: NearDose

    static func first(_ due: [TodayDueLayout.Due], state: DoseDueState?) -> TodayNearDose? {
        due.lazy.compactMap { one in
            state?.due.first { $0.slotKey == one.id }?.nearDose.map { TodayNearDose(due: one, logged: $0) }
        }.first
    }
}

/// "Was it taken from this vial?", about one dose of a Take that the core did not store. What Goose counts in a vial is an estimate and the
/// dose is what happened, so a yes is stored. `due`, `chosen` and `shown` are the Take as it was: by the time of the answer the page is read
/// again, and the vial is not among those that can be used.
struct TodayFromVial {
    let due: [TodayDueLayout.Due]
    let chosen: [String: GooseDueChoices.Vial]
    let shown: [String: ShownDose]
    /// The slots with a yes already.
    let said: Set<String>
    let about: TodayDueLayout.Due
    let lot: InventoryLot
    /// Its last day is over. Otherwise too little is counted in it.
    let isExpired: Bool
}

/// A program that cannot be read may have a dose that is due. Nothing while each was read.
struct TodayProgramsNotRead: View {
    let count: Int

    var body: some View {
        if let words = GooseFormatter.programsNotRead(count) {
            GooseProblemLine(text: words).accessibilityIdentifier("today.programsNotRead")
        }
    }
}

/// What is due now, on Today and in Journal: one card, or nothing at all. It takes, skips and takes back. What happened is said by the
/// shell's notice.
struct TodayDueNow: View {
    let bundle: GooseSnapshotBundle
    /// The buttons they stood for are gone. The calls that still give them compile.
    var onLog: (() -> Void)?
    var onSchedule: (() -> Void)?

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @Environment(GooseDueChoices.self) private var shared: GooseDueChoices?
    @Environment(\.gooseTheme) private var theme
    @State private var own = GooseDueChoices()
    /// The same list from the store, with the doses left in each vial and a dose that may have been one of these.
    @State private var state: DoseDueState?
    @State private var choosing: TodayDueLayout.Due?
    @State private var problem: String?
    /// What a Take waits for. Nothing of it is stored yet.
    @State private var asked: TodayFromVial?
    /// A tap that is being stored.
    @State private var working = false

    /// What the write hands back while it runs.
    @MainActor private final class Receipt { var value: GooseUndoReceipt? }

    private var choices: GooseDueChoices { shared ?? own }

    var body: some View {
        // The line above the buttons has the time of the tap, so it follows the clock.
        TimelineView(.everyMinute) { _ in
            let now = nowSec, due = TodayDueLayout.due(bundle, state: state, atSec: now)
            VStack(alignment: .leading, spacing: 0) {
                if let asked, asked.due.allSatisfy({ one in due.contains { $0.id == one.id } }) {
                    question(asked, due: due, atSec: now)
                } else if let near = TodayNearDose.first(due, state: state) {
                    question(near, others: due.filter { $0.id != near.due.id })
                } else if let card = TodayDueCard.make(due, in: bundle, choices: choices, atSec: now) {
                    drawn(card, due: due)
                }
                if let problem, !due.isEmpty {
                    GooseProblemLine(text: problem).padding(.top, GooseSpacing.s8)
                }
                // Also when nothing is due: the list may be short.
                TodayProgramsNotRead(count: bundle.programsNotRead).padding(.top, due.isEmpty ? 0 : GooseSpacing.s8)
            }
        }
        .task(id: "\(bundle.today.dayIso)|\(model.bundleSerial)|\(model.liveSourceGeneration)") { await readState() }
        .sheet(item: $choosing) { due in
            TodayVialSheet(due: due, bundle: bundle, chosen: choices.vials[due.id], choose: { vial in
                choices.vials[due.id] = vial
                choosing = nil
            }, close: { choosing = nil })
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("today.due")
    }

    private var nowSec: Int64 { model.sessionSnapshot().epochSeconds }
    private var zone: PkZone { bundle.inputs.today.zone.pkZone }
    private var isBusy: Bool { working || model.writing }

    private func readState() async {
        state = nil
        guard !model.isFixtureLaunch else { return }
        let generation = model.liveSourceGeneration, serial = model.bundleSerial
        let now = nowSec, zone = self.zone
        let read = try? await model.readJournal { journal in try await DoseDueSlots.resolve(store: journal, nowSec: now, zone: zone) }
        guard !Task.isCancelled, generation == model.liveSourceGeneration, serial == model.bundleSerial,
              let read, read.dayIso == bundle.today.dayIso else { return }
        state = read
        // The rest of a stack that was half saved is taken, skipped or over: there is nothing left to say.
        if choices.part != nil, read.due.allSatisfy({ $0.dueAtSec > now }) { choices.part = nil }
    }

    // MARK: The card

    private func drawn(_ card: TodayDueCard, due: [TodayDueLayout.Due]) -> some View {
        GooseCard(title: card.title, status: card.status, lines: card.lines, buttons: [
            GooseSheetButton(action: GooseAction(label: card.skip, enabled: !isBusy) {
                if let part = choices.part { takeBack(part) } else { skip(due) }
            }, kind: .secondary),
            GooseSheetButton(action: GooseAction(label: card.take, enabled: card.canTake && !isBusy) { take(due) }, kind: .main),
        ], saved: [card.saved], working: working) {
            ForEach(card.rows) { row in
                if row.id != card.rows.first?.id { GooseRowLine(inSheet: true) }
                GooseListRow(title: row.name, detail: row.detail, detailAmount: row.amount, note: row.since, mark: row.mark, kind: .link(),
                             inSheet: true, problem: row.problem) { open(row, due: due) }
                if let byHand = row.byHand {
                    GooseText(byHand, role: .detail).padding(.leading, GooseSpacing.s16).padding(.bottom, GooseSpacing.s8)
                }
                if let vial = row.vial, let one = due.first(where: { $0.id == row.id }) {
                    GooseVialRow(draw: vial.draw, canBeUsed: vial.canBeUsed, reason: vial.reason) { choosing = one }
                        .padding(.leading, GooseSpacing.s16)
                        .disabled(isBusy)
                }
            }
        }
    }

    /// A due dose opens on the Log sheet, where its site, its amount and its time can be set. A saved one opens as it is stored.
    private func open(_ row: TodayDueCard.Row, due: [TodayDueLayout.Due]) {
        if row.isSaved {
            let dose = choices.part?.saved.first { $0.id == row.id }
            model.leavePage()
            navigator?.path.append(DoseRoute(compoundId: row.compoundId, doseId: dose?.doseId))
        } else if let one = due.first(where: { $0.id == row.id }) {
            let program = bundle.inputs.today.schedules.first { $0.id == one.item.scheduleId }?.programId
            navigator?.modal = .capture(GooseCaptureRequest(target: .present(bundle.mode), mode: .dose, missed: GooseMissedSlot(
                slot: one.slot, route: one.item.route, formulation: one.item.formulation, programId: program)))
        }
    }

    private func question(_ near: TodayNearDose, others: [TodayDueLayout.Due]) -> some View {
        let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: zone)
        return GooseCard(title: "Was this the dose that was due?", lines: [GooseFormatter.loggedDifferent(near.due.item.compoundName)], buttons: [
            GooseSheetButton(action: GooseAction(label: "No, still due", enabled: !isBusy) { answer(near, wasTheDueDose: false) }, kind: .secondary),
            GooseSheetButton(action: GooseAction(label: "Yes, it was", enabled: !isBusy) { answer(near, wasTheDueDose: true) }, kind: .main),
        ], saved: others.prefix(1).map {
            GooseFormatter.alsoDue($0.amount, compound: $0.item.compoundName, since: $0.slot.scheduledEpochSec, zone: zone)
        }, working: working) {
            GooseCompareRow(values: [
                GooseSheetCompare(label: "Due", shown: .value(near.due.amount),
                                  line: GooseFormatter.dateTime(near.due.slot.scheduledEpochSec, zone: zone, today: today)),
                GooseSheetCompare(label: "Logged", shown: near.logged.amount == nil ? .missing(.notRecorded)
                                      : .value(GooseFormatter.amount(near.logged.amount, unit: near.logged.unit)),
                                  line: GooseFormatter.doseDateTime(near.logged.takenAtSec, zone: zone, today: today,
                                      loggedOffsetSec: bundle.inputs.today.doses.first { $0.id == near.logged.doseId }?.utcOffsetSeconds)),
            ])
        }
    }

    /// In the due card's place. The yes stores the whole Take as the card had it, and the other way on opens the vials.
    private func question(_ asked: TodayFromVial, due: [TodayDueLayout.Due], atSec: Int64) -> some View {
        let vial = GooseVialBench.name(asked.lot.id, asked.lot.label, among: bundle.vials)
        let today = DoseDueSlots.logicalDay(nowSec: atSec, zone: zone)
        let lastDay = asked.isExpired ? VialRule.lastDay(of: asked.lot, zone: zone) : nil
        let siteMissing = asked.due.contains { InjectionSiteRotationAdvisor.requiresRotation(route: $0.item.route) }
        let saved = asked.due.count == 1
            ? GooseFormatter.takeLine(asked.about.amount, compound: asked.about.item.compoundName, now: atSec, zone: zone, siteMissing: siteMissing)
            : GooseFormatter.takeLine(doses: asked.due.count, now: atSec, zone: zone, siteMissing: siteMissing)
        return GooseCard(title: asked.isExpired ? GooseFormatter.hasExpired(vial) : GooseFormatter.tooLittleLeft(vial),
                         lines: [lastDay.map { "\(GooseFormatter.lastDay($0, today: today))." }, "Nothing is saved yet."].compactMap { $0 }, buttons: [
            GooseSheetButton(action: GooseAction(label: GooseFormatter.tookFromButton(vial), enabled: !isBusy) {
                store(asked.due, chosen: asked.chosen, shown: asked.shown, said: asked.said.union([asked.about.id]))
            }, kind: .secondary),
            GooseSheetButton(action: GooseAction(label: "Choose another vial", enabled: !isBusy) {
                self.asked = nil
                choosing = due.first { $0.id == asked.about.id }
            }, kind: .main),
        ], saved: [saved], working: working) {
            GooseListRow(title: asked.about.item.compoundName, detail: GooseFormatter.doseRow(asked.about.amount, route: asked.about.item.route),
                         detailAmount: asked.about.amount, mark: RecoveryBoard.mark(asked.about.item.compoundId, bundle), kind: .fact(""), inSheet: true)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("today.due.fromVial")
    }

    // MARK: What a tap does

    /// Stores the whole card in one write, drawing from the vials it named and from no other.
    private func take(_ due: [TodayDueLayout.Due]) {
        guard !due.contains(where: { TodayDueLayout.needsVial($0, chosen: choices.vials[$0.id]) }) else { return }
        store(due, chosen: choices.vials, shown: bundle.today.shownDoses, said: [])
    }

    private func store(_ due: [TodayDueLayout.Due], chosen: [String: GooseDueChoices.Vial], shown: [String: ShownDose], said: Set<String>) {
        guard !isBusy else { return }
        let before = choices.part
        let stored = Receipt()
        guard let write = model.takeAll(due.map(\.slot), vials: TodayDueLayout.decisions(due, chosen: chosen), shown: shown, takenFromVial: said,
                                        source: bundle.mode, onReceipt: { stored.value = $0 }) else { return }
        problem = nil
        asked = nil
        working = true
        Task {
            let result = await write.value
            await model.settle()
            working = false
            guard let receipt = stored.value, let taken = receipt.taken else {
                guard case .failed(let message) = result else { return }
                let now = model.presentBundle ?? bundle
                if let found = TodayDueLayout.fromVial(due, chosen: chosen, said: said, lots: now.vials, presets: now.vialPresets, atSec: nowSec, zone: zone) {
                    asked = TodayFromVial(due: due, chosen: chosen, shown: shown, said: said, about: found.about, lot: found.lot, isExpired: found.isExpired)
                } else {
                    problem = message
                }
                return
            }
            choices.settle(taken.group.itemReceipts.map(\.slotKey))
            let saved = taken.group.itemReceipts.compactMap { item -> GooseDueChoices.Part.Dose? in
                due.first { $0.id == item.slotKey }.map { one in
                    GooseDueChoices.Part.Dose(id: one.id, compoundId: one.item.compoundId, doseId: item.doseId, amount: one.amount,
                                              vial: TodayDueLayout.vial(one, chosen: chosen[one.id]).map { GooseVialBench.name($0.lotId, $0.label, among: bundle.vials) })
                }
            }
            if saved.count < due.count {
                choices.part = .init(saved: saved, of: due.count, at: taken.group.committedAtMs / 1_000, receipt: receipt)
                return
            }
            if before != nil { choices.part = nil }
            let lots = due.compactMap { TodayDueLayout.vial($0, chosen: chosen[$0.id])?.lotId }
            tell(receipt, doses: due, at: taken.group.committedAtMs / 1_000, lots: lots)
        }
    }

    private func tell(_ receipt: GooseUndoReceipt, doses: [TodayDueLayout.Due], at: Int64, lots: [String]) {
        let vials = model.presentBundle?.vials ?? []
        // Each vial once, in the order of the card.
        var seen = Set<String>()
        let left = lots.filter { seen.insert($0).inserted }.compactMap { id in vials.first { $0.id == id } }.compactMap { lot in
            DoseUnit(code: lot.unitLabel).map { GooseVialLeft(vial: GooseVialBench.name(lot.id, lot.label, among: vials), left: lot.remainingAmount, unit: $0) }
        }
        notices?.show(id: receipt.id, title: GooseFormatter.tookDoses(doses.count, moment: at, zone: zone),
                      detail: GooseFormatter.withUndo([GooseFormatter.vialsHaveLeft(left)])) {
            await undo(doses.map(\.words)) { model.undoAll([receipt], within: GooseAppModel.undoWindow) }
        }
    }

    /// Takes back the doses of a stack that were saved. The whole stack is then due again.
    private func takeBack(_ part: GooseDueChoices.Part) {
        guard !isBusy else { return }
        problem = nil
        working = true
        Task {
            let names = part.saved.map { GooseFormatter.dose($0.amount, compound: GooseAppModel.compoundName($0.compoundId)) }
            let failed = await undo(names) { model.undoAll([part.receipt], within: GooseAppModel.undoWindow) }
            working = false
            if failed == nil { choices.part = nil } else { problem = failed }
        }
    }

    private func skip(_ due: [TodayDueLayout.Due]) {
        guard !isBusy else { return }
        let slots = due.map(\.slot), names = due.map(\.words)
        guard let write = model.write(source: bundle.mode, failure: "Not skipped", { store, _ in
            for slot in slots { _ = try await store.skip(slot) }
            return nil
        }) else { return }
        problem = nil
        working = true
        Task {
            let result = await write.value
            await model.settle()
            working = false
            guard result == .saved else {
                if case .failed(let message) = result { problem = message }
                return
            }
            choices.settle(slots.map(\.slotKey))
            notices?.show(title: GooseFormatter.skippedDoses(slots.count),
                          detail: GooseFormatter.withUndo(["Nothing was logged and no vial changed"])) {
                await undo(names) {
                    model.write(source: bundle.mode, failure: "Not undone") { store, _ in
                        for slot in slots { _ = try await store.undoSkip(slotKey: slot.slotKey) }
                        return nil
                    }
                }
            }
        }
    }

    /// Runs one Undo when the journal is free, and says what is due again. It gives the words for one that did not work.
    private func undo(_ names: [String], _ start: () -> GooseWrite?) async -> String? {
        while model.writing {
            do { try await Task.sleep(for: .milliseconds(50)) } catch { return nil }
        }
        guard let write = start() else { return nil }
        let result = await write.value
        await model.settle()
        switch result {
        case .saved:
            notices?.show(title: GooseFormatter.undone(due: names))
            return nil
        case .failed(let message), .partial(let message): return message
        }
    }

    private func answer(_ near: TodayNearDose, wasTheDueDose: Bool) {
        guard !isBusy else { return }
        let slot = near.due.id, dose = near.logged.doseId, nowMs = nowSec * 1_000, zone = self.zone
        problem = nil
        working = true
        Task {
            do {
                _ = try await model.writeJournal { journal in
                    try await IntakeCommit.answerNearDose(slotKey: slot, doseId: dose, wasTheDueDose: wasTheDueDose, store: journal, nowMs: nowMs, zone: zone)
                }
                model.refresh()
                await model.settle()
                await readState()
            } catch {
                problem = GooseAppModel.reason(error)
            }
            working = false
        }
    }
}

/// The Vial pane from a due card: one tap chooses and closes it. Closing it changes nothing.
private struct TodayVialSheet: View {
    let due: TodayDueLayout.Due
    let bundle: GooseSnapshotBundle
    let chosen: GooseDueChoices.Vial?
    let choose: (GooseDueChoices.Vial) -> Void
    let close: () -> Void

    var body: some View {
        let today = PkLocalDate(iso: bundle.today.dayIso) ?? PkLocalDate(epochDay: 0)
        let current = TodayDueLayout.vial(due, chosen: chosen)?.lotId
        GooseSheet(title: "Vial", paneLine: GooseFormatter.forDose(due.amount, compound: due.item.compoundName),
                   paneMark: RecoveryBoard.mark(due.item.compoundId, bundle), dismiss: close) {
            GooseRows(inSheet: true) {
                ForEach(due.usable, id: \.lotId) { lot in
                    let draw = TodayDueLayout.draw(lot, among: bundle.vials)
                    GooseListRow(title: draw.vial, detail: draw.detail, note: mixed(lot, today: today), kind: .pick(chosen: lot.lotId == current),
                                 inSheet: true) { choose(.lot(lot.lotId)) }
                }
                GooseListRow(title: "No vial", detail: "No draw is shown and no vial goes down",
                             kind: .pick(chosen: chosen == .noVial || due.usable.isEmpty), inSheet: true) { choose(.noVial) }
            }
        } footer: {
            EmptyView()
        }
        .accessibilityIdentifier("screen.dueVial")
    }

    /// `Mixed Tue 1 Dec, 3 doses left, then empty`. Without a count, which the core gives, only when it was mixed.
    private func mixed(_ lot: DueDoseLot, today: PkLocalDate) -> String? {
        let mixed = lot.mixedDayIso.flatMap(PkLocalDate.init(iso:))
        guard let left = lot.dosesLeft else {
            return mixed.map { GooseFormatter.vialListed(due.item.compoundName, mixed: $0, today: today) }
        }
        return GooseFormatter.mixedRow(mixed: mixed, doses: left.count, useBy: left.useByIso.flatMap(PkLocalDate.init(iso:)), today: today)
    }
}
