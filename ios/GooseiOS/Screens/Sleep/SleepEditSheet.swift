import GooseAppState
import GooseBiohack
import GooseCore
import StrandAnalytics
import StrandCore
import SwiftUI

/// Pinned at presentation. A refresh or a sample switch must not retarget an open draft.
struct SleepEditTarget: Identifiable, Sendable {
    let id = UUID()
    let ref: NightRef
    let day: PkLocalDate
    let zone: TimeZone
    let source: GooseDataMode
    let session: UInt64
    let storeId: UUID
}

struct SleepEditSheet: View {
    let target: SleepEditTarget
    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var read: SleepEditorRead?
    @State private var generation: UInt64?
    @State private var draft = SleepEditIntent.none
    @State private var pending: SleepEditIntent?
    @State private var actionId = UUID().uuidString
    @State private var problem: String?
    @State private var working = false

    var body: some View {
        Group {
            if let read {
                SleepEditPage(read: read, day: target.day, zone: .timeZone(target.zone), today: model.today,
                              problem: problem, working: working, change: { next in
                                  Task { await preview(next) }
                              }, save: { submit($0 ?? draft) }, dismiss: { dismiss() })
            } else {
                GooseSheet(title: "Edit sleep", dismiss: { dismiss() }) {
                    GooseText(problem ?? "Loading sleep", role: .body)
                } footer: {
                    GooseSheetFooter(lines: [], buttons: [
                        GooseSheetButton(action: GooseAction(label: "Try again", enabled: !working) {
                            Task { await preview(.none) }
                        }, kind: .main),
                    ], working: working)
                }
            }
        }
        .task { if read == nil { await preview(.none) } }
        .interactiveDismissDisabled(working || draft != .none)
        .accessibilityIdentifier("screen.sleepEdit")
    }

    private func preview(_ next: SleepEditIntent) async {
        guard !working else { return }
        working = true
        defer { working = false }
        do {
            let (answer, stamp) = try await model.sleepEditor(target, draft: next)
            try Task.checkCancellation()
            if let generation, stamp != generation { throw SleepWriteRefusal.sleepChanged }
            generation = stamp
            read = answer
            draft = next
            pending = nil
            problem = nil
        } catch is CancellationError { return }
        catch { problem = GooseRecordWords.refusal(error, zone: target.zone) ?? GooseRecordWords.notRead }
    }

    private func submit(_ intent: SleepEditIntent) {
        guard !working, let generation else { return }
        if pending != intent {
            actionId = UUID().uuidString
            pending = intent
        }
        guard let write = model.commitSleep(target, intent: intent, generation: generation, actionId: actionId) else {
            problem = "The night could not be saved. Reopen it and try again."
            return
        }
        working = true
        Task {
            let result = await write.value
            switch result {
            case .saved: dismiss()
            case .partial(let why), .failed(let why): problem = why
            }
            working = false
        }
    }
}

private struct SleepEditPage: View {
    private enum Pane { case time(bedtime: Bool), stretch(Int) }
    private static let choices = [("deep", "Deep"), ("rem", "REM"), ("light", "Light"), ("wake", "Awake"),
                                  ("unscored", "Without a stage")]
    let read: SleepEditorRead
    let day: PkLocalDate
    let zone: PkZone
    let today: PkLocalDate
    let problem: String?
    let working: Bool
    let change: (SleepEditIntent) -> Void
    let save: (SleepEditIntent?) -> Void
    let dismiss: () -> Void
    @State private var pane: Pane?
    @State private var minute = 0
    @State private var asksToClose = false

    private var dirty: Bool { read.hasNewTimes || read.changedStretches > 0 }

    var body: some View {
        GooseCapturePage(title: "Edit sleep", question: question, pane: openPane, dismiss: {
            guard !working else { return }
            if dirty { asksToClose = true } else { dismiss() }
        }, settings: {
            time("Bedtime", read.start, bedtime: true)
            time("Wake time", read.end, bedtime: false)
            if read.canUndo {
                GooseListRow(title: "Changed by you", detail: "Restore the original times and stages", kind: .fact(), inSheet: true,
                             action: GooseAction(label: "Put back", enabled: !working) { save(.undo(original: read.original)) })
            }
            if read.hasNewTimes {
                GooseListRow(title: "Stages", kind: .notYet("Save the new times first"), inSheet: true)
            } else {
                ForEach(read.stages.indices, id: \.self) { index in
                    let stage = read.stages[index]
                    let name = Self.choices.first { $0.0 == stage.stage }?.1 ?? "Without a stage"
                    GooseListRow(title: interval(index), kind: read.gaps.contains(index) ? .fact(name) : .link(name),
                                 inSheet: true, enabled: !working && !read.gaps.contains(index)) { pane = .stretch(index) }
                }
            }
        }, last: {
            GooseButton(GooseAction(label: GooseFormatter.deleteNightButton(day, today: today), enabled: read.canDelete && !working) {
                save(.delete(original: read.original))
            }, kind: .destructive)
        }, footer: {
            GooseSheetFooter(lines: lines, problem: problem ?? conflict,
                             buttons: [GooseSheetButton(action: GooseAction(label: "Save", enabled: dirty && !working && read.conflict == nil) {
                                 save(nil)
                             }, kind: .main)], working: working)
        })
    }

    private var conflict: String? {
        guard let reason = read.conflict, let timeZone = TimeZone(identifier: read.zoneIdentifier) else { return nil }
        switch reason {
        case "endNotAfterStart": return GooseRecordWords.window(.endNotAfterStart, zone: timeZone)
        case "endsInFuture": return GooseRecordWords.window(.endsInFuture, zone: timeZone)
        case "tooLong": return GooseRecordWords.window(.tooLong(maxSeconds: SleepEditGuard.maxSeconds), zone: timeZone)
        case "outsideFragments": return GooseRecordWords.refusal(SleepWriteRefusal.outsideFragments, zone: timeZone)
        case "overlapsSleep": return "Another sleep is already recorded in those hours."
        default: return "These times cannot be saved."
        }
    }

    private func interval(_ index: Int) -> String {
        let span = read.stages[index]
        return GooseFormatter.timeRange(start: Int64(span.start), end: Int64(span.end), zone: zone)
    }

    private func time(_ title: String, _ moment: Int, bedtime: Bool) -> some View {
        GooseListRow(title: title, detail: read.changedStretches > 0 ? "Save the stages first" : nil,
                     kind: .link(GooseFormatter.dateTime(Int64(moment), zone: zone, today: today)),
                     inSheet: true, enabled: read.changedStretches == 0 && !working) {
            minute = Int(zone.localSeconds(atEpoch: Int64(moment)) % 86_400) / 60
            pane = .time(bedtime: bedtime)
        }
    }

    private var lines: [String] {
        if read.hasNewTimes {
            return [GooseFormatter.savedNight(day, start: Int64(read.start), end: Int64(read.end), zone: zone, today: today)]
        }
        return read.changedStretches > 0 ? [GooseFormatter.stretchesChanged(read.changedStretches)] : []
    }

    private var openPane: GooseCapturePane? {
        switch pane {
        case nil: return nil
        case .time(let bedtime):
            let title = bedtime ? "Bedtime" : "Wake time"
            let first = read.changingTime(bedtime: bedtime, minute: minute, later: false)
            let last = read.changingTime(bedtime: bedtime, minute: minute, later: true)
            let same = first == last
            return GooseCapturePane(title: title, back: { pane = nil }, content: {
                SleepMinuteWheel(label: title, minute: $minute)
            }, footer: {
                GooseSheetFooter(lines: [], problem: first == nil ? "The clock skips this time. Choose another minute." : nil,
                                 buttons: same ? [use(first)] : [use(first, "First", kind: .secondary), use(last, "Second")])
            })
        case .stretch(let index):
            guard read.stages.indices.contains(index) else { return nil }
            return GooseCapturePane(title: interval(index), back: { pane = nil }, content: {}, sections: [GooseSection {
                ForEach(Self.choices.indices, id: \.self) { choice in
                    let (id, label) = Self.choices[choice]
                    GooseListRow(title: label, kind: .pick(chosen: read.stages[index].stage == id), inSheet: true) {
                        if let next = read.changingStage(at: index, to: id) { change(next) }
                        pane = nil
                    }
                }
            }])
        }
    }

    private func use(_ intent: SleepEditIntent?, _ occurrence: String? = nil, kind: GooseButtonKind = .main) -> GooseSheetButton {
        let title = GooseFormatter.useMinuteButton(minute)
        return GooseSheetButton(action: GooseAction(label: occurrence.map { "\(title) (\($0))" } ?? title, enabled: intent != nil) {
            if let intent { change(intent) }
            pane = nil
        }, kind: kind)
    }

    private var question: GooseSheetQuestion? {
        guard asksToClose else { return nil }
        return GooseSheetQuestion(title: "Close without saving?", sentences: ["The night stays as it was."], buttons: [
            GooseSheetButton(action: GooseAction(label: "Discard changes", run: dismiss), kind: .destructive),
            GooseSheetButton(action: GooseAction(label: "Keep editing") { asksToClose = false }, kind: .main),
        ])
    }
}
