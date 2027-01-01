import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// What the core says of a session that runs, at one moment.
struct LiveSession: Sendable {
    /// Every reading at the moment it came. One without a value stands where a pause began, so the line breaks there.
    let beats: [GooseDayLineReading]
    let hasHeartRate: Bool
    /// Seconds in zones 1 to 5. Empty when the session counts none.
    let zoneSeconds: [Double]
    let energy: WorkoutEnergyEstimate.Resolved?
    /// The session as it would be stored now, so its strain and its peak are missing where a stored one would miss them.
    let strain: Double?
    let peak: Int?
    /// When the peak was reached first.
    let peakAt: Int64?

    init(_ record: WorkoutRecordingTimeline, at now: Date, body: WorkoutRecordingTimeline.Body?) {
        let moment = now.timeIntervalSince1970, start = record.startUnixSeconds ?? moment, pauses = record.pauses ?? []
        func wall(_ reading: WorkoutRecordingTimeline.Reading) -> Int64 {
            Int64(WorkoutRecordingEvents.wallTime(activeSeconds: reading.seconds, start: start, pauses: pauses))
        }
        let readings = record.readings.map { GooseDayLineReading(at: wall($0), value: Double($0.bpm)) }
        let breaks = pauses.map { GooseDayLineReading(at: Int64($0.startUnixSeconds.rounded(.up)), value: nil) }
        beats = breaks.isEmpty ? readings : (readings + breaks).sorted { $0.at < $1.at }
        hasHeartRate = !readings.isEmpty
        zoneSeconds = record.zoneSeconds(at: record.activeSeconds(atUnixSeconds: moment) ?? 0)
        energy = body.flatMap { record.energy(atUnixSeconds: moment, body: $0) }
        let row = body.flatMap { record.workout(endingAt: moment, body: $0) }
        strain = row.flatMap(StrainAndWorkoutsScreen.validStrain)
        peak = row?.maxHr
        peakAt = row?.maxHr.flatMap { most in record.readings.first { $0.bpm == most } }.map(wall)
    }
}

/// The session that runs now: the heart rate, the time, the zones and what it came to so far. The twin of `LiveWorkoutScreen.kt`.
///
/// It works nothing out and holds no clock. The session is `GooseRunningWorkout`, which goes on without this page. The heart rate is
/// asked for its age each time it is drawn, so an old one never stands as live.
struct LiveWorkoutScreen: View {
    private enum Question: String, Identifiable {
        case discard, short, end
        var id: String { rawValue }
    }

    /// Two readings further apart than this are not joined.
    private static let longestSilence: Int64 = 30
    /// How often the core is asked again, in seconds. The heart rate and the time move each second.
    private static let askEvery = 5.0

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    @State private var live: LiveSession?
    @State private var person: WorkoutRecordingTimeline.Body?
    @State private var zones: HRZoneSet?
    @State private var question: Question?
    /// When it ended, once the core has asked.
    @State private var end: GooseTimeChoice = .empty
    @State private var isWorking = false
    /// Why the last tap did nothing.
    @State private var problem: String?

    private var running: GooseRunningWorkout { model.runningWorkout }
    private var zone: PkZone { .timeZone(model.selectedRead.bundle?.timeZone ?? model.sessionSnapshot().zone) }

    var body: some View {
        Group {
            if let record = running.record {
                TimelineView(.periodic(from: .now, by: 1)) { _ in page(record, at: model.sessionNow()) }
            } else if isWorking {
                // It is saved or gone, and the page is about to leave.
                GooseDetailPage(header: header("Live session"), figure: { GoosePlaceholder(width: 104) })
            } else {
                nothingRuns
            }
        }
        .task(id: "\(running.record?.startUnixSeconds ?? 0)|\(model.mode.rawValue)|\(model.bundleSerial)") { await follow() }
        // Saved or discarded, here or in the Log sheet.
        .onChange(of: running.record == nil) { _, isGone in
            guard isGone else { return }
            question = nil
            dismiss()
        }
        .sheet(item: $question) { ask($0) }
        .accessibilityIdentifier("screen.strain.liveWorkout")
    }

    // MARK: - What it reads

    private func follow() async {
        await running.restore()
        if running.record == nil { live = nil }
        guard let start = running.record?.startUnixSeconds else { return }
        // Without the zones or the body the rows that need them say so, and the session goes on.
        zones = try? await model.readStrapStore { whoop in
            try await CoreRead.heartRateZones(forWorkoutFrom: Int(start), reader: try GooseLiveInputs.reader(whoop))
        }
        person = try? await model.readStrapStore { whoop in
            try await CoreRead.workoutBody(at: Date(timeIntervalSince1970: start), reader: try GooseLiveInputs.reader(whoop))
        }
        while !Task.isCancelled, let record = running.record {
            let now = model.sessionNow(), about = person
            live = await Task.detached { LiveSession(record, at: now, body: about) }.value
            try? await Task.sleep(for: .seconds(Self.askEvery))
        }
    }

    // MARK: - The page

    private func header(_ title: String) -> GooseHeader {
        let openStrap: (() -> Void)? = navigator.map { nav in
            { if let strap { strap.open(nav, openURL) } else { nav.open(.strapHubAndDevices) } }
        }
        return GooseHeader(title: title, back: GooseAction(label: "Back") { dismiss() },
                           trailing: .strap(strap?.state ?? .nonePaired, open: openStrap))
    }

    private func page(_ record: WorkoutRecordingTimeline, at now: Date) -> some View {
        let isPaused = record.isPaused(atUnixSeconds: now.timeIntervalSince1970)
        // Whole minutes that have passed, so that the time never runs ahead of the clock.
        let minutes = (running.seconds(at: now) / 60).rounded(.down)
        let bpm = model.strap?.live.heartRate(at: now)
        return GooseDetailPage(
            header: header(record.sport ?? "Session"),
            card: {
                if let unsaved = running.problem { GooseProblemLine(text: unsaved) }
            },
            figure: { figure(record, bpm: bpm, minutes: minutes, at: now) },
            stateLine: { stateLine(isPaused: isPaused, bpm: bpm) },
            history: { line(record, isPaused: isPaused, at: now) },
            parts: [zoneTimes(minutes), soFar(minutes)],
            last: {
                GooseButton(label: "Discard session", kind: .destructive, enabled: !isWorking) { question = .discard }
                    .frame(maxWidth: .infinity)
                    .accessibilityIdentifier("liveSession.discard")
            })
    }

    /// A page that was opened from somewhere old, or a session that cannot be read.
    @ViewBuilder private var nothingRuns: some View {
        if running.unreadable {
            GooseDetailPage(header: header("Live session"), card: {
                GooseCard(title: "The running session cannot be read", lines: [running.problem ?? "No other one can start before it is discarded."],
                          buttons: [GooseSheetButton(action: GooseAction(label: "Discard session") { question = .discard }, kind: .destructive)])
            }, figure: { EmptyView() })
        } else {
            GooseDetailPage(header: header("Live session"), figure: {
                GooseEmptyState(title: "No session is running", sentence: "Start one and its heart rate shows here.",
                                button: GooseAction(label: "Start a session", enabled: target != nil) { openCapture() })
            }, stateLine: {
                if let problem = running.problem { GooseProblemLine(text: problem) }
            })
        }
    }

    private var target: GooseEntryTarget? { GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model)?.request?.target }

    private func openCapture() {
        guard let target else { return }
        // A session that starts there opens a page of its own.
        dismiss()
        navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .activity))
    }

    // MARK: - Heart rate

    private func figure(_ record: WorkoutRecordingTimeline, bpm: Int?, minutes: Double, at now: Date) -> some View {
        let start = Int64(record.startUnixSeconds ?? now.timeIntervalSince1970)
        let status = bpm.flatMap { bpm in
            zones.map { zones -> (text: String, tone: GooseTone) in
                let number = zones.zoneNumber(forBPM: Double(bpm)), limits = zones.zones.first { $0.number == max(1, number) }
                return (GooseFormatter.zoneNow(number, first: number == 0 ? nil : limits?.firstBpm,
                                               last: number == 0 ? limits?.firstBpm : number == 5 ? nil : limits?.lastBpm), .none)
            }
        }
        return GooseFigure(
            shown: bpm.map { GooseShown.value(GooseFormatter.heartRate(bpm: Double($0))) } ?? .missing(strap?.state == .nonePaired ? .noStrap : .notMeasured),
            label: GooseFormatter.nowAt(Int64(now.timeIntervalSince1970), zone: zone), status: status, size: .large,
            supporting: .reading(label: "Time", shown: .value(GooseFormatter.duration(minutes: minutes)), line: GooseFormatter.since(start, zone: zone)))
    }

    @ViewBuilder private func stateLine(isPaused: Bool, bpm: Int?) -> some View {
        if isPaused {
            GooseText("Paused. The time and the heart rate do not count.", role: .body)
        } else if bpm == nil {
            GooseText("No heart rate is being recorded. The time goes on.", role: .body)
        }
    }

    private func line(_ record: WorkoutRecordingTimeline, isPaused: Bool, at now: Date) -> some View {
        let moment = Int64(now.timeIntervalSince1970), start = Int64(record.startUnixSeconds ?? now.timeIntervalSince1970)
        let beats = live?.beats ?? [], zones = self.zones
        // The line meets the beam at the latest reading, as long as that one is live.
        let latest = beats.last { $0.value != nil }?.at, present = latest.flatMap { moment - $0 <= Int64(Self.askEvery) * 2 ? $0 : nil } ?? moment
        return VStack(spacing: GooseSpacing.s16) {
            edgeToEdge {
                GooseDayLine(lines: [GooseDayLineSeries(name: nil, readings: beats, colour: .strain)],
                             unit: GooseFormatter.heartRate(bpm: 0).parts.first?.unit ?? "", longestSilence: Self.longestSilence,
                             start: start, end: Self.end(from: start, now: moment), zone: zone, now: max(present, start), height: .large,
                             guide: { GooseFormatter.heartRate(bpm: $0).parts.first?.number ?? GooseFormatter.noValue },
                             read: { GooseDayLineReading.nearest(to: $0, in: beats, zones: zones, within: Self.longestSilence) },
                             emptyReason: .notEnoughHeartRate, loading: live == nil)
            }
            VStack(spacing: GooseSpacing.s12) {
                GooseButtonPair(buttons: [
                    GooseSheetButton(action: GooseAction(label: isPaused ? "Resume" : "Pause", enabled: !isWorking) { pause(!isPaused) }, kind: .secondary),
                    GooseSheetButton(action: GooseAction(label: "Finish") { finish() }, kind: .main),
                ], working: isWorking)
                if let problem { GooseProblemLine(text: problem) }
                GooseText("Goes on when you leave this page", role: .detail)
            }
        }
    }

    /// The plot has a sixth of its width ahead of now, and at least a minute of session.
    private static func end(from start: Int64, now: Int64) -> Int64 {
        let gone = max(60, now - start)
        return start + gone + gone / 5
    }

    // MARK: - Zones, and what it came to

    private func zoneTimes(_ minutes: Double) -> GooseSection {
        let title = "Time in zones"
        func said(_ words: String) -> GooseSection { GooseSection(title, rows: {}, above: { GooseText(words, role: .body) }) }
        guard let live else { return GooseSection(title, rows: {}, above: { GoosePlaceholder(width: 104) }) }
        if running.zonesUnread { return said(GooseMissing.notLoaded.text) }
        guard live.zoneSeconds.count == 5, let zones else { return said("Set your age in Profile to see the zones.") }
        guard live.hasHeartRate else { return said(GooseMissing.notEnoughHeartRate.text) }
        return GooseSection(title) {
            ForEach(GooseZoneRow.running(seconds: live.zoneSeconds, minutes: minutes, zones: zones)) { GooseZoneTime(row: $0) }
        }
    }

    private func soFar(_ minutes: Double) -> GooseSection {
        GooseSection("So far") {
            GooseListRow(title: "Energy", detail: live?.energy?.withoutHeartRate == true ? GooseFormatter.fromYourWeight(minutes: minutes) : nil,
                         kind: .reading(shown(live?.energy?.readout, orMissing: .notMeasured)))
            GooseListRow(title: "Peak heart rate", detail: live?.peakAt.map { GooseFormatter.time($0, zone: zone) },
                         kind: .reading(shown(live?.peak.map { GooseFormatter.heartRate(bpm: Double($0)) }, orMissing: .notEnoughHeartRate)))
            GooseListRow(title: "Strain", kind: .reading(shown(live?.strain.map { GooseFormatter.strainOf21($0) }, orMissing: .notEnoughHeartRate)))
        }
    }

    private func shown(_ readout: GooseReadout?, orMissing reason: GooseMissing) -> GooseShown {
        guard live != nil else { return .loading }
        return readout.map { GooseShown.value($0) } ?? .missing(reason)
    }

    // MARK: - Pause, finish, discard

    private func pause(_ pauses: Bool) {
        problem = nil
        Task {
            let now = model.sessionNow()
            if pauses { await running.pause(now: now) } else { await running.resume(now: now) }
        }
    }

    /// Ends it now, or at `ended` once the core has asked when that was. Under a minute it asks first.
    private func finish(at ended: Date? = nil, keepsShort: Bool = false) {
        guard !isWorking, let record = running.record else { return }
        problem = nil
        if ended == nil, running.endRefused != nil { return question = .end }
        let finishAt = ended ?? model.sessionNow()
        if !keepsShort, running.isShort(at: finishAt) { return question = .short }
        isWorking = true
        Task {
            defer { isWorking = false }
            guard let write = model.finishWorkout(sport: record.sport ?? "Session", keepShort: keepsShort, ended: finishAt) else {
                problem = "Not saved. Another save is still running. The session goes on."
                return
            }
            switch await write.value {
            case .saved: break
            case .partial(let words), .failed(let words):
                if running.endRefused != nil { question = .end } else { problem = words }
            }
        }
    }

    private func discard() {
        guard !isWorking else { return }
        problem = nil
        isWorking = true
        Task {
            defer { isWorking = false }
            let refused = await running.discard()
            question = nil
            problem = refused.map { "Not discarded. \($0)" }
        }
    }

    // MARK: - What it asks

    @ViewBuilder private func ask(_ asked: Question) -> some View {
        switch asked {
        case .discard:
            sheet("Discard this session?", "Its time and its heart rate go. This cannot be undone.", buttons: [
                GooseSheetButton(action: GooseAction(label: "Discard session") { discard() }, kind: .destructive), goesOn,
            ])
        case .short:
            sheet("Save less than a minute?", "The session has only just begun.", buttons: [
                GooseSheetButton(action: GooseAction(label: "Save session") {
                    question = nil
                    finish(keepsShort: true)
                }, kind: .secondary), goesOn,
            ])
        case .end: endSheet
        }
    }

    private var goesOn: GooseSheetButton { GooseSheetButton(action: GooseAction(label: "Keep going") { question = nil }, kind: .main) }

    private func sheet(_ title: String, _ words: String, buttons: [GooseSheetButton]) -> some View {
        GooseSheet(title: title, dismiss: { if !isWorking { question = nil } }, content: { GooseText(words, role: .body) },
                   footer: { GooseSheetFooter(lines: [], buttons: buttons, working: isWorking) })
            .presentationDetents([.medium, .large])
    }

    /// It ran longer than a session can be. Only the user knows when it stopped.
    private var endSheet: some View {
        let now = model.sessionSnapshot().epochSeconds, start = Int64(running.record?.startUnixSeconds ?? Double(now))
        let zone = self.zone
        func day(_ moment: Int64) -> PkLocalDate { DoseDueSlots.logicalDay(nowSec: moment, zone: zone) }
        var picked: Int64?
        var asks = "Choose a time"
        switch end {
        case .at(let moment): picked = moment
        case .unset(let words): asks = words
        case .now: break
        }
        return GooseSheet(title: "When did it end?", dismiss: { if !isWorking { question = nil } }, content: {
            VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                if let refused = running.endRefused { GooseText(refused, role: .body) }
                GooseText(GooseFormatter.itStarted(start, zone: zone, today: model.today), role: .body)
                GooseTimePicker(choice: end, day: day(start), today: model.today, zone: zone, now: now, listedUnder: day, offersNow: false) { end = $0 }
            }
        }, footer: {
            GooseSheetFooter(lines: [], buttons: [GooseSheetButton(action: GooseAction(
                label: picked.map { GooseFormatter.useTimeButton($0, zone: zone, today: model.today) } ?? asks, enabled: picked != nil) {
                    guard let picked else { return }
                    question = nil
                    finish(at: Date(timeIntervalSince1970: TimeInterval(picked)))
                }, kind: .main)], working: isWorking)
        })
    }
}
