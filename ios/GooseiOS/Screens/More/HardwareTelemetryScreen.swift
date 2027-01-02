import GooseAppState
import GooseBiohack
import func GooseCore.diagnostics
import GooseScreens
import StrandCore
import SwiftUI

// Installed links and capture fixtures still use the original type name.
typealias HardwareTelemetryScreen = DiagnosticsRoute

struct DiagnosticsRoute: View {
    enum TelemetryTab: String, Sendable { case diagnostics, ecgArchive, imuScope }
    let initialTab: TelemetryTab

    init(initialTab: TelemetryTab = .diagnostics) { self.initialTab = initialTab }

    var body: some View {
        switch initialTab {
        case .ecgArchive:
            // No telemetry task, live observer or capture lease on the archive route.
            ECGArchiveScreen()
        case .diagnostics, .imuScope:
            TelemetryHost(motion: initialTab == .imuScope)
        }
    }
}

extension GooseAppModel {
    var diagnosticsAccess: DiagnosticsProjection.Access {
        DiagnosticsProjection.Access(
            sample: inSample || selectedRead.bundle?.persistedSampleVariant != nil,
            sourcesAllowed: liveSourcesAllowed, fixture: isFixtureLaunch || patientSeed != nil,
            consent: consentAccepted, hasLog: strap != nil)
    }
}

private struct TelemetryHost: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strapNow: GooseStrapNow?
    @Environment(\.dismiss) private var dismiss
    private struct Request: Equatable {
        let generation: UInt64
        let revision: Int
        let day: PkLocalDate
        let owner: StrapLinkSignals.Owner?
        let live, sample: Bool
    }

    @State private var result: (key: Request, value: DiagnosticsProjection)?
    @State private var failure: Request?
    @State private var log: (owner: StrapLinkSignals.Owner, text: String)?
    let motion: Bool

    private var key: Request {
        let access = model.diagnosticsAccess
        return Request(generation: model.liveSourceGeneration, revision: model.bundleSerial,
                       day: model.selectedDay, owner: model.strap?.live.linkOwner,
                       live: access.live, sample: access.sample)
    }

    private var projection: DiagnosticsProjection? {
        guard model.diagnosticsAccess.live, result?.key == key else { return nil }
        return result?.value
    }

    private var read: GooseScreens.DiagnosticsRead {
        var read = GooseScreens.DiagnosticsRead()
        read.sample = model.diagnosticsAccess.sample
        read.canOpenArchive = model.diagnosticsAccess.archive
        read.canReviewLog = model.diagnosticsAccess.reviewLog
        read.link = read.sample ? "Sample data" : (strapNow?.state ?? .nonePaired).text
        let clock = model.sessionSnapshot()
        if model.diagnosticsAccess.live {
            read.revision = model.bundleSerial
            if let status = strapNow?.status, !status.sample {
                if let level = status.batteryPct, (0...100).contains(level) {
                    read.battery = String(format: "%.0f%%", level)
                }
                read.synced = strapNow?.syncedAt.map { GooseFormat.dayClock($0, clock.zone, today: clock.calendarDate) }
            }
        }
        guard let value = projection else {
            if !model.diagnosticsAccess.live { read.motionStatus = read.sample ? "Unavailable in Sample" : "Not available" }
            else if failure == key { read.motionStatus = "Could not load motion recordings." }
            return read
        }
        read.motionCount = value.count
        read.alternateSource = value.alternateSource
        read.interrupted = value.interrupted
        read.rate = value.rateHz.map { String(format: "%.2f Hz", $0) }
        if let latest = value.samples.last {
            read.latest = GooseFormat.dayClock(Int64(latest.ts), clock.zone, today: clock.calendarDate)
                + String(format: " · XYZ %.2f, %.2f, %.2f %@", latest.x, latest.y, latest.z, latest.unit)
        } else {
            read.motionStatus = value.missing == .future ? "The day has not begun" : "Not measured"
        }
        return read
    }

    var body: some View {
        GooseSettingsPage(
            header: GooseHeader(title: motion ? "Motion recording" : "Diagnostics",
                                back: GooseAction(label: "Back") { dismiss() }),
            card: {
                VStack(alignment: .leading, spacing: GooseSpacing.s16) {
                    if motion {
                        MotionPage(read: read) { _ in open(.strap) }
                        if let projection { scope(projection) }
                    } else if model.diagnosticsAccess.live, let live = model.strap?.live {
                        LiveDiagnostics(live: live, read: read, send: open)
                    } else {
                        DiagnosticsPage(read: read, send: open)
                    }
                }
            }, sections: []
        )
        .accessibilityIdentifier("screen.hardwareTelemetry")
        .task(id: key) { await load(key) }
        .onChange(of: key) { _, _ in log = nil }
        .sheet(isPresented: Binding(get: { log != nil && model.diagnosticsAccess.live }, set: { if !$0 { log = nil } })) {
            if model.diagnosticsAccess.reviewLog, let log, log.owner == model.strap?.live.linkOwner {
                NavigationStack {
                    ScrollView { Text(log.text).font(.caption.monospaced()).textSelection(.enabled).padding() }
                        .navigationTitle("Strap log")
                        .toolbar {
                            ToolbarItem(placement: .cancellationAction) { Button("Close") { self.log = nil } }
                            ToolbarItem(placement: .primaryAction) { ShareLink(item: log.text) }
                        }
                }
            }
        }
    }

    private func open(_ intent: DiagnosticsPageIntent) {
        switch intent {
        case .strap: navigator?.open(.strapHubAndDevices)
        case .rr: navigator?.open(.instrument(.rrIntervals))
        case .archive: if read.canOpenArchive { navigator?.open(.ecgArchive) }
        case .safeMode: navigator?.open(.crashSafeMode)
        case .motion: navigator?.open(.hardwareTelemetryTab(.imuScope))
        case .bluetooth: navigator?.open(.strapAdvancedBleSafety)
        case .log:
            if read.canReviewLog, let live = model.strap?.live {
                log = (live.linkOwner, live.exportableLogText())
            }
        }
    }

    private func load(_ requestKey: Request) async {
        result = nil
        failure = nil
        guard model.diagnosticsAccess.live else { return }
        let day = model.selectedDay
        let clock = model.sessionSnapshot()
        let zone = model.selectedBundle?.timeZone ?? clock.zone
        do {
            let next = try await model.readStrapStore { store in
                let sources = try GooseLiveInputs.reader(store).rawPhysiologyReadIds
                return try await GooseCore.diagnostics(.motion(store: store, sources: sources, day: day,
                                                               zone: zone, now: clock.epochSeconds))
            }
            guard !Task.isCancelled, requestKey == key else { return }
            result = (requestKey, next)
        } catch {
            if !Task.isCancelled, requestKey == key { failure = requestKey }
        }
    }

    @ViewBuilder private func scope(_ value: DiagnosticsProjection) -> some View {
        let points = value.samples.map {
            PlotSpec.Sample(utcMs: Int64($0.ts) * 1_000, value: $0.z, source: "Gravity Z", unit: $0.unit)
        }
        if let first = points.first, let last = points.last, first.utcMs < last.utcMs {
            GoosePlot(model: PlotSpec(mode: .line, domain: first.utcMs...last.utcMs,
                                      lanes: [PlotSpec.Lane(samples: points, signal: .signalSleep)],
                                      spoken: "IMU gravity axis", axisFormat: .clock24h, showsAxisLabels: true),
                      twin: { EmptyView() }, send: { _ in }).frame(height: 112)
        }
        if !value.coefficients.isEmpty {
            let title = value.cadenceHz.map { String(format: "IMU ACF · %.2f Hz", $0) } ?? "IMU ACF · No peak"
            GooseImuAcfView(coefficients: value.coefficients, headline: title, positiveColor: .sleepPeriwinkle,
                            negativeColor: .caffeineAmber, height: 76)
                .accessibilityIdentifier("telemetry.imu.acf")
        }
    }
}

private struct LiveDiagnostics: View {
    @Environment(GooseAppModel.self) private var model
    @ObservedObject var live: LiveState
    let read: GooseScreens.DiagnosticsRead
    let send: (DiagnosticsPageIntent) -> Void

    var body: some View {
        TimelineView(.periodic(from: model.sessionNow(), by: 1)) { _ in
            LiveHRPage(read: liveRead) { _ in send(.strap) }
        }
        DiagnosticsPage(read: readings, send: send)
    }

    private var liveRead: GooseScreens.StressRead {
        var heart = GooseScreens.StressRead()
        heart.bpm = live.heartRate(at: model.sessionNow())
        heart.status = read.link
        return heart
    }

    private var readings: GooseScreens.DiagnosticsRead {
        var value = read
        if live.connected { value.rrCount = live.rrRecent.count }
        return value
    }
}
