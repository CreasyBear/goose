import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// The way to the naps of the day on the page.
struct SleepNapsRoute: Hashable {}

/// The naps of one day, apart from its night, and what the strap took for one. The twin of `SleepNapsPage.kt`.
///
/// Which hours were a nap, how long the user slept in them and what may have been one is the core's to say.
struct SleepNapsScreen: View {
    private struct Row: Identifiable {
        let nap: CoreRead.Nap
        var id: String { "\(nap.nightRef?.ownerId ?? "")|\(nap.startTs)" }
    }

    private struct Read: Sendable {
        var naps: [CoreRead.Nap] = []
        var possible: [SleepNapCandidate] = []
    }

    private struct ReadKey: Equatable {
        let mode: GooseDataMode
        let serial: Int
        let day: PkLocalDate
        let suggests: Bool
        let dismissed: String
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    /// Off until the user turns it on, as on Android. The view's own store, so the sample has one of its own.
    @AppStorage("noop.napDetectionEnabled") private var suggests = false
    /// What the user said was no nap, by the core's names for it (`SleepNapCandidate.id`), with a comma between them.
    @AppStorage("goose.naps.dismissed") private var dismissed = ""

    @State private var found: (day: PkLocalDate, read: RecoveryRead<Read>)?
    @State private var opened: Row?
    @State private var problem: String?

    var body: some View {
        let key = ReadKey(mode: model.mode, serial: model.bundleSerial, day: day, suggests: suggests, dismissed: dismissed)
        GooseLibraryPage(
            header: header,
            card: { card },
            groups: [GooseLibraryGroup(items: (now.answer?.naps ?? []).map { Row(nap: $0) })],
            row: { row in
                GooseListRow(title: GooseFormatter.timeRange(start: Int64(row.nap.startTs), end: Int64(row.nap.endTs), zone: zone),
                             detail: "Asleep", kind: .value(Self.asleep(row.nap))) { opened = row }
            },
            empty: {
                if case .done = now {
                    GooseEmptyState(title: "No naps this day", sentence: "A nap you add stands here, apart from the night.")
                }
            },
            related: [finding]
        )
        .sheet(item: $opened) { row in
            SleepNapSheet(nap: row.nap, zone: zone, source: model.selectedRead.bundle?.mode ?? model.mode)
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
        }
        .task(id: key) { await read(key) }
        .accessibilityIdentifier("screen.sleepNaps")
    }

    // MARK: - The day

    private var day: PkLocalDate { model.selectedDay }
    private var zone: PkZone { .timeZone(model.selectedRead.bundle?.timeZone ?? model.sessionSnapshot().zone) }
    private var now: RecoveryRead<Read> { found.flatMap { $0.day == day ? $0.read : nil } ?? .loading }

    private func read(_ key: ReadKey) async {
        let zone = self.zone, day = key.day, suggests = key.suggests, dismissed = key.dismissed.split(separator: ",").map(String.init)
        let read: RecoveryRead<Read>
        do {
            read = .done(try await model.readStrapStore { whoop in
                let reader = try GooseLiveInputs.reader(whoop)
                var read = Read(naps: try await SleepNightRead.naps(of: day, zone: zone, reader: reader))
                if suggests {
                    read.possible = try await CoreRead.sleepNapCandidatesChecked(day: day.description, dismissedIds: dismissed,
                                                                                 config: NapDetector.Config(enabled: true), reader: reader)
                        .candidates.filter { $0.state == .pending }
                }
                return read
            })
        } catch { read = .notLoaded }
        if !Task.isCancelled { found = (day, read) }
    }

    /// The minutes asleep. The strap may have read nothing in them, which is not a nap of 0 minutes.
    static func asleep(_ nap: CoreRead.Nap) -> GooseShown {
        nap.measured ? .value(GooseFormatter.duration(minutes: nap.asleepMinutes)) : .missing(.notMeasured)
    }

    // MARK: - Header and card

    private var header: GooseHeader {
        GooseHeader(
            title: "Naps", back: GooseAction(label: "Back") { dismiss() },
            trailing: .action(GooseAction(label: "Add nap", enabled: navigator != nil && !model.writing) { add() }, icon: .plus),
            day: GooseHeaderDay.of(day, today: model.today, syncedAt: strap?.syncedAt,
                                   now: model.sessionSnapshot().epochSeconds, zone: zone,
                                   select: { model.selectDay($0) }, openCalendar: { navigator?.modal = .calendar(.shared) })
        )
    }

    /// The sheet of an activity has the nap among its kinds.
    private func add() {
        guard let navigator, let bundle = model.selectedRead.bundle else { return }
        guard let target = model.isPresent(bundle) ? GooseEntryTarget.present(bundle.mode) : GooseEntryTarget.past(bundle) else { return }
        navigator.modal = .capture(GooseCaptureRequest(target: target, mode: .activity))
    }

    @ViewBuilder private var card: some View {
        if now.hasFailed {
            GooseCard(title: "The naps did not load", lines: ["Goose could not read them from the phone. They are still there."],
                      buttons: [GooseSheetButton(action: GooseAction(label: "Try again") { model.refresh() }, kind: .main)])
        } else if let nap = now.answer?.possible.first {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                GooseCard(title: GooseFormatter.possibleNap(start: Int64(nap.start), end: Int64(nap.end), zone: zone),
                          lines: ["The strap lay still and your heart rate fell. It counts as sleep only when you say so."],
                          buttons: [
                              GooseSheetButton(action: GooseAction(label: "Not a nap", enabled: !model.writing) { leave(nap) }, kind: .secondary),
                              GooseSheetButton(action: GooseAction(label: "Add nap", enabled: !model.writing) { accept(nap) }, kind: .main),
                          ])
                if let problem { GooseProblemLine(text: problem) }
            }
        }
    }

    private func leave(_ nap: SleepNapCandidate) {
        problem = nil
        dismissed = (dismissed.split(separator: ",").map(String.init) + [nap.id]).joined(separator: ",")
    }

    private func accept(_ nap: SleepNapCandidate) {
        problem = nil
        guard let write = model.logNap(startTs: nap.start, endTs: nap.end, source: model.selectedRead.bundle?.mode ?? model.mode) else {
            problem = "Nothing was saved: another save is still running."
            return
        }
        Task {
            if case .failed(let why) = await write.value { problem = why }
        }
    }

    // MARK: - Finding them

    private var finding: GooseSection {
        GooseSection("Finding naps") {
            GooseListRow(title: "Suggest naps", detail: "From your heart rate and movement. You say whether it was one",
                         kind: .toggle(isOn: suggests) { suggests = $0 })
        }
    }
}

/// One nap: its hours, how long the user slept, and Delete.
private struct SleepNapSheet: View {
    let nap: CoreRead.Nap
    let zone: PkZone
    let source: GooseDataMode

    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var working = false
    @State private var problem: String?

    var body: some View {
        GooseSheet(title: "Nap", dismiss: { dismiss() }) {
            GooseApart(gap: GooseSpacing.s40) {
                GooseRows(inSheet: true) {
                    GooseListRow(title: "From", kind: .fact(GooseFormatter.time(Int64(nap.startTs), zone: zone)), inSheet: true)
                    GooseListRow(title: "To", kind: .fact(GooseFormatter.time(Int64(nap.endTs), zone: zone)), inSheet: true)
                    GooseListRow(title: "Asleep", kind: .reading(SleepNapsScreen.asleep(nap)), inSheet: true)
                }
                if let ref = nap.nightRef {
                    VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                        if let problem { GooseProblemLine(text: problem) }
                        GooseButton(GooseAction(label: GooseFormatter.deleteNapButton(start: Int64(nap.startTs), end: Int64(nap.endTs), zone: zone),
                                                enabled: !model.writing || working) { delete(ref) }, kind: .destructive, working: working)
                    }
                }
            }
        } footer: {
            EmptyView()
        }
    }

    /// It goes at once. The notice of the shell offers Undo.
    private func delete(_ ref: NightRef) {
        guard !working else { return }
        problem = nil
        guard let write = model.deleteNight(ref, source: source) else {
            problem = "Nothing was deleted: another save is still running."
            return
        }
        working = true
        Task {
            switch await write.value {
            case .saved: dismiss()
            case .partial(let why), .failed(let why): problem = why
            }
            working = false
        }
    }
}
