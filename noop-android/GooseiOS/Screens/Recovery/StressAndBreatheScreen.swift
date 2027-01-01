import GooseAppState
import GooseBiohack
import GooseScreens
import StrandAnalytics
import StrandCore
import SwiftUI
import UIKit

struct StressAndBreatheScreen: View {
    enum DisplayMode: String, Sendable { case standard, liveHrStandby }
    var initialDisplayMode: DisplayMode = .standard
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseDoorIsActive) private var active
    @Environment(\.scenePhase) private var scenePhase
    @State private var attempt = 0
    private struct ReadID: Equatable {
        let source: StressReadID?
        let attempt: Int
    }
    private var readID: ReadID { ReadID(source: model.stressReadID, attempt: attempt) }
    @State private var loaded: (key: ReadID, output: CoreStress.Output?)?
    @State private var selected = 0
    @State private var minutes = 5
    @State private var vibrate = GooseVibration.isOn
    @State private var started: ContinuousClock.Instant?
    @State private var elapsed = 0

    private static let patterns = BreathProtocolCatalog.all.filter {
        $0.mode == .playable && !$0.stages.isEmpty && $0.stages.allSatisfy { $0.durationMs > 0 }
    }

    var body: some View {
        let key = readID
        let sample = key.source?.sample ?? model.inSample
        let visible = active && scenePhase == .active
        VitalsHost(title: initialDisplayMode == .standard ? "Stress" : "Live heart rate") {
            VStack(alignment: .leading, spacing: 32) {
                if initialDisplayMode == .liveHrStandby { live(visible) }
                StressPage(read: summary(key: key, sample: sample)) { action in
                    switch action {
                    case .changeBaseline:
                        if let source = key.source { model.toggleStressBaseline(for: source) }
                    case .retry: attempt += 1
                    case .monitor: navigator?.open(.healthMonitor)
                    }
                }
                if initialDisplayMode == .standard { live(visible) }
                BreathePage(read: pacer, send: handle)
            }
        }
        .accessibilityIdentifier("screen.stressAndBreathe")
        .task(id: key) {
            guard let source = key.source else { return }
            await source.perform(in: model) { () -> CoreStress.Output? in
                guard !model.isFixtureLaunch else { return nil }
                let now = model.sessionNow()
                return try? await model.readStrapStore { store in
                    try await source.output(reader: GooseLiveInputs.reader(store), now: now)
                }
            } publish: { output in
                if key.attempt == attempt { loaded = (key, output) }
            }
        }
        .task(id: started) {
            guard let origin = started else { return }
            let generator = UIImpactFeedbackGenerator(style: .medium)
            var last: Int?
            while !Task.isCancelled && started == origin {
                let delta = origin.duration(to: .now).components
                elapsed = Int(delta.seconds * 1000 + delta.attoseconds / 1_000_000_000_000_000)
                if elapsed >= minutes * 60_000 { started = nil ; break }
                let index = phase.index
                if index != last, vibrate && GooseVibration.isOn { generator.impactOccurred() }
                last = index
                do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
            }
        }
        .onDisappear { started = nil }
        .onChange(of: visible) { _, showing in if !showing { started = nil } }
        .onChange(of: sample) { _, _ in started = nil ; elapsed = 0 }
    }

    private func summary(key: ReadID, sample: Bool) -> GooseScreens.StressRead {
        var read = GooseScreens.StressRead()
        read.source = (sample ? "Sample" : "Daytime stress") + " · " + model.selectedDay.description
        guard key.source != nil else {
            read.note = model.selectedRead.error ?? "Reading stress…"
            return read
        }
        guard let loaded, loaded.key == key else { read.note = "Reading stress…" ; return read }
        guard let output = loaded.output else {
            read.retry = !model.isFixtureLaunch
            read.note = model.isFixtureLaunch ? "No stress readings in this fixture." : "Stress could not be read."
            return read
        }
        read.baselineChoice = sample ? nil : key.source?.choice.personal
        read.timeZone = model.selectedRead.bundle?.timeZone
        read.source += output.usesPersonalBaseline ? " · Personal baseline" : " · Day-relative"
        read.mean = output.dayMean.flatMap { (0...3).contains($0) ? GooseFormat.number($0, digits: 1) : nil }
        if let minutes = output.minutes, read.mean != nil {
            read.note = "\(minutes.total) min measured · \(minutes.high) min high"
        } else if output.dayMeanMissing != nil {
            read.note = "\(output.hoursScored) of \(output.hoursNeeded) hours needed"
        } else {
            read.note = Self.reasonWords(output.missingReason)
        }
        let points = output.timeline.isEmpty ? output.hours : output.timeline
        read.levels = points.map { VitalPoint(second: Double($0.startTs), value: $0.masked ? nil : $0.level.flatMap { (0...3).contains($0) ? $0 : nil }) }
        read.heart = points.map { VitalPoint(second: Double($0.startTs), value: $0.meanHR.flatMap { $0 > 0 ? $0 : nil }) }
        return read
    }

    private static func reasonWords(_ reason: String?) -> String {
        switch reason.flatMap(DaytimeStress.MaskReason.init(rawValue:)) {
        case .gravity: "Moving"
        case .workout: "Workout"
        case .postWorkoutShadow: "Just after a workout"
        case .asleep: "Asleep"
        case .nightHours: "No sleep recorded overnight"
        case .notWorn: GooseMissing.notWorn.text
        case .noReadings: "No heart rate readings"
        case .notEnoughHeartRate: GooseMissing.notEnoughHeartRate.text
        case nil: reason == "not_yet" ? "The day has not begun" : GooseMissing.notMeasured.text
        }
    }

    @ViewBuilder private func live(_ visible: Bool) -> some View {
        let sample = model.inSample || model.selectedRead.bundle?.persistedSampleVariant != nil
        if visible, !sample, model.liveStrapControlsAllowed, !model.isFixtureLaunch, model.patientSeed == nil,
           model.consentAccepted, let strap = model.strap {
            LiveHeartHost(live: strap.live) { navigator?.open(.strapHubAndDevices) }
        } else {
            let status = sample ? "Live heart rate is unavailable in Sample." :
                (model.consentAccepted ? "No live strap connected" : "Live heart rate needs permission.")
            LiveHRPage(read: offline(status, sample: sample)) { _ in navigator?.open(.strapHubAndDevices) }
                .accessibilityIdentifier("stress.liveHr.offline")
        }
    }

    private func offline(_ status: String, sample: Bool) -> GooseScreens.StressRead {
        var read = GooseScreens.StressRead()
        read.canOpenStrap = !sample && !model.isFixtureLaunch
        read.status = status
        return read
    }

    private var phase: (index: Int, label: String, expansion: Double) {
        guard Self.patterns.indices.contains(selected) else { return (0, "Unavailable", 0) }
        let stages = Self.patterns[selected].stages
        var offset = elapsed % stages.reduce(0) { $0 + $1.durationMs }
        var expansion = 0.0
        for (i, stage) in stages.enumerated() {
            if offset < stage.durationMs {
                let progress = Double(offset) / Double(stage.durationMs)
                let name: String
                switch stage.type {
                case .inhale: name = "Inhale" ; expansion = progress
                case .exhale: name = "Exhale" ; expansion = 1 - progress
                case .hold: name = "Hold"
                case .textOnly: name = stage.label ?? "Breathe"
                }
                return (i, "\(name) · \((stage.durationMs - offset + 999) / 1000)s", expansion)
            }
            if stage.type == .inhale { expansion = 1 }
            if stage.type == .exhale { expansion = 0 }
            offset -= stage.durationMs
        }
        return (0, "Ready", 0)
    }

    private var pacer: GooseScreens.StressRead {
        var read = GooseScreens.StressRead()
        read.patterns = Self.patterns.map(\.title)
        read.selected = selected
        read.running = started != nil
        read.minutes = minutes
        read.vibrate = vibrate
        read.elapsed = String(format: "%02d:%02d", elapsed / 60_000, elapsed / 1000 % 60)
        if read.running { read.phase = phase.label ; read.expansion = phase.expansion }
        return read
    }

    private func handle(_ intent: BreathePageIntent) {
        switch intent {
        case .select(let index): started = nil ; selected = index ; elapsed = 0
        case .length(let value): started = nil ; minutes = value ; elapsed = 0
        case .vibration(let on): vibrate = on
        case .start:
            guard started == nil, active, scenePhase == .active, Self.patterns.indices.contains(selected) else { return }
            elapsed = 0
            started = .now
        case .stop: started = nil
        }
    }
}

private struct LiveHeartHost: View {
    @Environment(GooseAppModel.self) private var model
    @ObservedObject var live: LiveState
    let open: () -> Void

    var body: some View {
        TimelineView(.periodic(from: model.sessionNow(), by: 1)) { _ in
            LiveHRPage(read: reading(at: model.sessionSnapshot())) { _ in open() }
        }.accessibilityIdentifier("stress.liveHr.live")
    }

    private func reading(at clock: GooseClock.Snapshot) -> GooseScreens.StressRead {
        let now = clock.instant
        var read = GooseScreens.StressRead()
        read.bpm = live.heartRate(at: now)
        read.timeZone = clock.zone
        read.status = !live.connected ? "Not connected" : !live.worn ? "Strap off wrist" :
            read.bpm == nil ? "Waiting for a fresh reading" : "Strap · Last 10 minutes"
        let end = now.timeIntervalSince1970
        if read.bpm != nil {
            read.live = LiveReading.stretches(live.readings, in: (end - 600)...end).map { segment in
                segment.map { VitalPoint(second: $0.at, value: Double($0.bpm)) }
            }
        }
        return read
    }
}
