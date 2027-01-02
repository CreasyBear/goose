import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

/// The name that other pages and the tests know it by.
typealias StackDetailScreen = ProgramPage

/// One program: page type 2. One dose with its draw, its steps, when it is taken, what was taken, and what changes it. Pause, End and Delete
/// work for each; one that the form cannot hold says why in the place of Edit. The twin of `ProgramPage.kt`.
struct ProgramPage: View {
    let programId: String

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @Environment(\.dismiss) private var dismiss
    @State private var read = RecoveryRead<ProgramsRead>.loading
    @State private var tries = 0
    @State private var working = false
    @State private var problem: String?
    @State private var asksToEnd = false

    init(programId: String) { self.programId = programId }

    private var bundle: GooseSnapshotBundle? { model.presentBundle }
    private var zone: PkZone { bundle?.inputs.today.zone.pkZone ?? .timeZone(model.sessionSnapshot().zone) }
    private var today: PkLocalDate { model.today }
    private var program: ProgramOverview? { read.answer?.programs.first { $0.id == programId } }

    var body: some View {
        let program = self.program, words = program.map { ProgramWords(program: $0, zone: zone, today: today) }
        GooseDetailPage(
            header: GooseHeader(title: program?.title ?? "Program", titleShrinks: true, back: GooseAction(label: "Back") { dismiss() }),
            card: { card(isGone: read.answer != nil && program == nil) },
            figure: {
                if let program, let words, program.doses.count == 1 {
                    let dose = program.doses[0]
                    GooseFigure(shown: .value(ProgramWords.amount(dose)), label: GooseFormatter.oneDose(next: words.next, zone: zone, today: today), size: .medium,
                                supporting: draw(dose).map { .draw($0) })
                        .accessibilityElement(children: .contain)
                        .accessibilityIdentifier("program.dose")
                } else if read.answer == nil, !read.hasFailed {
                    GooseFigure(shown: .loading, label: "One dose", size: .medium)
                }
            },
            parts: words.map { parts($0) } ?? [],
            source: words.map { [schedule($0)] } ?? [],
            switches: words.map { [switches($0)] } ?? [],
            related: words.map { [related($0)] } ?? [],
            last: {
                if let program {
                    GooseButton(label: GooseFormatter.deleteProgramButton(program.title), kind: .destructive, enabled: !working && !model.writing && !model.isFixtureLaunch) { delete(program) }
                        .accessibilityIdentifier("program.delete")
                }
            }
        )
        .modifier(ProgramQuestionOverPage(question: endQuestion(program)))
        .task(id: "\(model.bundleSerial)|\(model.mode.rawValue)|\(tries)") {
            let next = await ProgramsRead.load(model, zone: zone)
            if !Task.isCancelled { read = next }
        }
        .accessibilityIdentifier("screen.stackDetail")
    }

    @ViewBuilder private func card(isGone: Bool) -> some View {
        if read.hasFailed {
            GooseCard(title: "This program did not load", lines: ["Goose could not read it from the phone. No dose was changed."],
                      buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                          read = .loading
                          tries += 1
                      }, kind: .main)])
        } else if isGone, !working {
            GooseCard(title: "This program is not there any more", lines: ["Its logged doses stay on their days."],
                      buttons: [GooseSheetButton(action: GooseAction(label: "Back") { dismiss() }, kind: .main)])
                .accessibilityIdentifier("program.empty")
        }
    }

    // MARK: The dose

    /// The vial to use first of those that a dose of this compound can come out of.
    private func vial(_ compoundId: String) -> InventoryLot? {
        guard let supply = read.answer?.supply else { return nil }
        return supply.open.lazy.compactMap { id in supply.lots.first { $0.id == id } }
            .first { JournalPage.canonical($0.compoundId) == JournalPage.canonical(compoundId) }
    }

    private static func isInjected(_ route: Route) -> Bool { InjectionSiteRotationAdvisor.requiresRotation(route: route) || route == .ivBolus }

    private func draw(_ dose: ProgramOverview.Dose) -> GooseDraw? {
        guard Self.isInjected(dose.route), let supply = read.answer?.supply else { return nil }
        return DoseDrawing.draw(DoseQuantity(dose.amount, dose.unit), from: vial(dose.compoundId), among: supply.lots)
    }

    // MARK: Doses, steps, parts

    private func parts(_ words: ProgramWords) -> [GooseSection] {
        let program = words.program
        if !program.trialParts.isEmpty { return [trial(program)] }
        if program.doses.count > 1 { return [doses(program)] }
        return words.isTitration ? [steps(words)] : []
    }

    private func doses(_ program: ProgramOverview) -> GooseSection {
        GooseSection("Doses", count: program.doses.count) {
            ForEach(program.doses, id: \.scheduleId) { dose in
                GooseListRow(title: dose.compoundName, detail: GooseFormatter.route(dose.route), note: draw(dose)?.short,
                             mark: bundle.map { RecoveryBoard.mark(dose.compoundId, $0) }, kind: .value(.value(ProgramWords.amount(dose)))) {
                    navigator?.path.append(DoseRoute(compoundId: dose.compoundId))
                }
                .accessibilityIdentifier("program.dose.\(dose.scheduleId)")
            }
        }
    }

    private func steps(_ words: ProgramWords) -> GooseSection {
        let steps = words.program.steps, now = words.stepNow?.number ?? 1, currentState = words.state
        return GooseSection("Steps", count: steps.count) {
            ForEach(steps, id: \.number) { step in
                let title = GooseFormatter.stepName(step.number, amount: ProgramWords.amount(step)), isLast = step.number == steps.count
                if step.isNow, !isLast {
                    SupplyBarRow(title: title, detail: "Now", mark: nil, kind: .reading(.value(GooseFormatter.stepDosesValue(logged: step.logged, of: step.doses))),
                                 part: Double(step.logged), whole: Double(step.doses), wholeName: "the step") {
                        if let state = currentState { SupplyDotLine(text: state, tone: words.stateTone) }
                    }
                } else if step.isNow {
                    GooseListRow(title: title, detail: "Now", note: words.state, kind: .fact(end(words.program)))
                } else if step.number < now {
                    GooseListRow(title: title, detail: "Done", kind: .fact(GooseFormatter.stepDoses(logged: step.logged, of: step.doses)))
                } else if isLast {
                    GooseListRow(title: title, detail: words.program.lastDayIso == nil ? "Until you change or end it" : GooseFormatter.afterStep(step.number - 1),
                                 kind: .fact(end(words.program)))
                } else {
                    GooseListRow(title: title, detail: GooseFormatter.afterStep(step.number - 1), kind: .fact(readout: GooseFormatter.doses(step.doses)))
                }
            }
        }
    }

    /// The last day it has doses on, in a row whose title says so.
    private func end(_ program: ProgramOverview) -> String {
        program.lastDayIso.flatMap(PkLocalDate.init(iso:)).map { GooseFormatter.shortDate($0, today: today) } ?? "No end"
    }

    private func trial(_ program: ProgramOverview) -> GooseSection {
        let parts = program.trialParts, names = parts.count == 3 ? ["Before", "During", "After"] : parts.map(\.name)
        return GooseSection("Parts", count: parts.count) {
            ForEach(parts.indices, id: \.self) { index in
                let part = parts[index]
                GooseListRow(title: names[index], detail: PkLocalDate(iso: part.fromDayIso).flatMap { from in
                    PkLocalDate(iso: part.toDayIso).map { GooseFormatter.dayRange(first: from, last: $0, today: today) }
                }, kind: .fact(GooseFormatter.counted(part.days, "day")))
            }
        }
    }

    // MARK: Schedule

    private func schedule(_ words: ProgramWords) -> GooseSection {
        let program = words.program, scope = program.takenSoFar
        func moment(_ at: Int64) -> String { GooseFormatter.dateTime(at, zone: zone, today: today) }
        return GooseSection("Schedule") {
            GooseListRow(title: program.stands == .startsLater ? "Starts" : "Started",
                         kind: .fact(PkLocalDate(iso: program.startedDayIso).map { GooseFormatter.shortDate($0, today: today) } ?? GooseFormatter.noValue))
            GooseListRow(title: "How often", kind: .fact(GooseFormatter.programWhen(words.often(onDay: false), times: program.timesMinutes, next: nil, zone: zone, today: today)))
            if program.howOften.cycleOffDays ?? 0 > 0, !program.timesMinutes.isEmpty { GooseListRow(title: "Time", kind: .fact(GooseFormatter.times(program.timesMinutes))) }
            if program.stands == .running || program.stands == .startsLater {
                if let next = program.nextAtEpochSec { GooseListRow(title: "Next", kind: .fact(moment(next))) }
                if let then = program.thenAtEpochSec { GooseListRow(title: "Then", kind: .fact(moment(then))) }
            }
            if program.lastDayIso != nil { GooseListRow(title: program.stands == .ended ? "Ended" : "Ends", kind: .fact(end(program))) }
            if program.stands != .startsLater {
                if scope.due == 0 {
                    GooseListRow(title: "Taken so far", kind: .reading(.missing(.nothingDue)))
                } else if let percent = scope.percent {
                    GooseListRow(title: "Taken so far", detail: GooseFormatter.stepDoses(logged: scope.taken, of: scope.due), kind: .reading(.value(GooseFormatter.percent(percent))))
                } else {
                    GooseListRow(title: "Taken so far", kind: .fact(GooseFormatter.stepDoses(logged: scope.taken, of: scope.due)))
                }
            }
        }
    }

    // MARK: What changes it

    private func switches(_ words: ProgramWords) -> GooseSection {
        let program = words.program, reason = words.notEditable, enabled = !working && !model.writing && !model.isFixtureLaunch
        let isOver = program.stands == .ended
        return GooseSection(reason == nil || isOver ? nil : "Editing") {
            EmptyView()
        } above: {
            if let reason, !isOver { GooseText(reason, role: .body) }
        } below: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                if reason == nil, !isOver {
                    GooseButton(label: "Edit program", kind: .secondary, enabled: enabled) { navigator?.modal = .schedule(.edit(id: program.doses[0].scheduleId)) }
                        .accessibilityIdentifier("program.edit")
                }
                if !isOver {
                    let isPaused = program.stands == .paused
                    ProgramActionPair {
                        GooseButton(label: isPaused ? "Resume" : "Pause", kind: .secondary, enabled: enabled) { setActive(program, isPaused) }
                            .accessibilityIdentifier("program.pause")
                        GooseButton(label: "End program", kind: .secondary, enabled: enabled) { asksToEnd = true }
                            .accessibilityIdentifier("program.end")
                    }
                }
                if let problem { GooseProblemLine(text: problem) }
            }
        }
    }

    private func endQuestion(_ program: ProgramOverview?) -> GooseSheetQuestion? {
        guard asksToEnd, let program else { return nil }
        return GooseSheetQuestion(
            title: "End \(program.title)?",
            sentences: ["No more doses are planned after now. Logged doses and what it did stay."],
            buttons: [
                GooseSheetButton(action: GooseAction(label: "End program", enabled: !working && !model.writing && !model.isFixtureLaunch) {
                    asksToEnd = false
                    endProgram(program)
                }, kind: .destructive),
                GooseSheetButton(action: GooseAction(label: "Keep program") { asksToEnd = false }, kind: .main),
            ]
        )
    }

    private func setActive(_ program: ProgramOverview, _ active: Bool) {
        let id = program.id
        write(failure: "Not saved") { journal in
            guard try await journal.setProgramActive(id, active) else { throw GooseStoreError.notFound }
        } then: { model, notices in
            await SupplyNotices.saved("program", in: model, board: notices)
        }
    }

    private func endProgram(_ program: ProgramOverview) {
        let id = program.id, title = "Ended \(program.title)", time = model.sessionSnapshot()
        let now = time.epochSeconds, zone = bundle?.inputs.today.zone.pkZone ?? .timeZone(time.zone)
        write(failure: "Program was not ended") { journal in
            guard try await journal.endProgram(id, nowEpochSec: now, zone: zone) else { throw GooseStoreError.notFound }
        } then: { model, notices in
            await SupplyNotices.saved("program", in: model, board: notices, title: title)
        }
    }

    /// At once. Every logged dose stays, and the vials.
    private func delete(_ program: ProgramOverview) {
        let id = program.id, isProgram = program.isProgram, title = GooseFormatter.deletedProgram(program.title)
        write(failure: "Not deleted") { journal in
            guard try await isProgram ? journal.deleteProgram(id) : journal.deleteSchedule(id) else { throw GooseStoreError.notFound }
        } then: { model, notices in
            dismiss()
            await SupplyNotices.saved("program", in: model, board: notices, title: title, telling: { operation in
                [GooseFormatter.dosesStay(operation.counts["loggedDoses"] ?? 0)].compactMap { $0 }
            })
        }
    }

    private func write(failure: String, _ work: @escaping @Sendable (SqliteBiohackStore) async throws -> Void,
                       then: @escaping @MainActor (GooseAppModel, GooseNoticeBoard?) async -> Void) {
        let model = self.model, notices = self.notices
        guard !working, !model.isFixtureLaunch, let write = model.write(source: model.mode, failure: failure, { store, _ in
            try await store.withJournal(.liveJournal) { journal, _ in try await work(journal) }
            return nil
        }) else { return }
        working = true
        problem = nil
        Task {
            switch await write.value {
            case .saved: await then(model, notices)
            case .failed(let message), .partial(let message): problem = message
            }
            working = false
        }
    }

    // MARK: Related

    private func related(_ words: ProgramWords) -> GooseSection {
        let program = words.program, scope = program.taken28
        return GooseSection("Related") {
            GooseListRow(title: "Calendar", kind: .link(program.missedDays > 0 ? GooseFormatter.missed(program.missedDays)
                : scope.due > 0 ? GooseFormatter.takenIn(days: 28, taken: scope.taken, due: scope.due, percent: scope.percent) : nil)) {
                let scope: CalendarProgramRoute = program.isProgram ? .program(program.id) : .schedule(program.id)
                navigator?.path.append(scope)
            }
            .accessibilityIdentifier("program.calendar")
            if program.doses.contains(where: { Self.isInjected($0.route) }) {
                GooseListRow(title: "Vials", kind: .link(vials(program))) { navigator?.path.append(VialsRoute()) }
                    .accessibilityIdentifier("program.vials")
            }
        }
    }

    /// The vial of its one injection with the doses left in it, or how many are in use.
    private func vials(_ program: ProgramOverview) -> String? {
        guard let supply = read.answer?.supply else { return nil }
        let injected = Set(program.doses.filter { Self.isInjected($0.route) }.map(\.compoundId)), lots = injected.compactMap(vial)
        guard injected.count == 1, let lot = lots.first else { return lots.isEmpty ? "None" : GooseFormatter.inUse(lots.count) }
        let name = GooseVialBench.name(lot.id, lot.label, among: supply.lots)
        guard let left = supply.supplies[lot.id]?.dosesLeft else { return name }
        return GooseFormatter.vialLeft(name, doses: left.count, useBy: left.useByIso.flatMap(PkLocalDate.init(iso:)), today: today)
    }
}

/// Side-by-side equal-width pair of program buttons (`Pause` and `End program`), stacking vertically at large text when tight.
private struct ProgramActionPair: Layout {
    private static let gap: CGFloat = GooseSpacing.s16

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard subviews.count == 2 else { return .zero }
        let width = proposal.width ?? (subviews[0].sizeThatFits(.unspecified).width + Self.gap + subviews[1].sizeThatFits(.unspecified).width)
        let half = max(0, (width - Self.gap) / 2)
        if subviews[0].sizeThatFits(.unspecified).width <= half, subviews[1].sizeThatFits(.unspecified).width <= half {
            let cell = ProposedViewSize(width: half, height: nil)
            return CGSize(width: width, height: max(subviews[0].sizeThatFits(cell).height, subviews[1].sizeThatFits(cell).height))
        }
        let full = ProposedViewSize(width: width, height: nil)
        return CGSize(width: width, height: subviews[0].sizeThatFits(full).height + Self.gap + subviews[1].sizeThatFits(full).height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard subviews.count == 2 else { return }
        let half = max(0, (bounds.width - Self.gap) / 2)
        if subviews[0].sizeThatFits(.unspecified).width <= half, subviews[1].sizeThatFits(.unspecified).width <= half {
            let cell = ProposedViewSize(width: half, height: nil)
            let h0 = subviews[0].sizeThatFits(cell).height, h1 = subviews[1].sizeThatFits(cell).height
            subviews[0].place(at: CGPoint(x: bounds.minX, y: bounds.minY + (bounds.height - h0) / 2), anchor: .topLeading, proposal: cell)
            subviews[1].place(at: CGPoint(x: bounds.minX + half + Self.gap, y: bounds.minY + (bounds.height - h1) / 2), anchor: .topLeading, proposal: cell)
        } else {
            let full = ProposedViewSize(width: bounds.width, height: nil)
            let h0 = subviews[0].sizeThatFits(full).height
            subviews[0].place(at: CGPoint(x: bounds.minX, y: bounds.minY), anchor: .topLeading, proposal: full)
            subviews[1].place(at: CGPoint(x: bounds.minX, y: bounds.minY + h0 + Self.gap), anchor: .topLeading, proposal: full)
        }
    }
}

private struct ProgramQuestionOverPage: ViewModifier {
    private static let dimmed = 0.6

    let question: GooseSheetQuestion?

    @Environment(\.accessibilityReduceMotion) private var reduced
    @State private var isSettled = false

    func body(content: Content) -> some View {
        content
            .opacity(question == nil ? 1 : Self.dimmed)
            .allowsHitTesting(question == nil)
            .accessibilityHidden(question != nil)
            .overlay(alignment: .bottom) {
                if let question {
                    GooseSheetAsk(question: question)
                        .allowsHitTesting(isSettled)
                        .transition(.move(edge: .bottom))
                        .accessibilityAction(.escape) { question.safe?.run() }
                        .task {
                            try? await Task.sleep(for: .milliseconds(350))
                            isSettled = true
                        }
                        .onDisappear { isSettled = false }
                }
            }
            .animation(GooseMotion.animation(GooseMotionTokens.sheet, reduceMotion: reduced), value: question != nil)
    }
}
