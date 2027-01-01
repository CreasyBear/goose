import GooseAppState
import GooseBiohack
import GooseScreens
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// Native Core-14 Health Monitor screen retiring `GooseParityRoute.monitor` (`P05`).
/// Displays SpO2, Respiratory Rate, Skin Temperature deviation, RHR, and HRV against the core's usual range of each
/// (blood oxygen against the range that is the same for everyone).
struct HealthMonitorScreen: View {
    struct VitalMonitorRow: Identifiable, Sendable {
        let id: String
        let title: String
        let current: Double?
        /// The core's usual range of this measurement for the day, in the row's unit. `nil` while it is not loaded, and
        /// for blood oxygen, which has none.
        var usual: UsualRange? = nil
        let unit: String
        let role: GooseColorRole
        let digits: Int
        let metricKey: String
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @State private var attempt = 0
    @State private var showLive = false
    @State private var loaded: (key: String, read: HealthMonitorProjection?)?

    var body: some View {
        let day = model.selectedDay.description
        let sample = model.inSample || model.selectedRead.bundle?.persistedSampleVariant != nil
        let key = "\(model.sources.modeGeneration)|\(model.mode.rawValue)|\(sample)|\(model.bundleSerial)|\(day)|\(attempt)"
        VitalsHost(title: "Health monitor") {
            if model.isFixtureLaunch {
                if let bundle = model.selectedRead.bundle {
                    page(rows: Self.monitorRows(bundle, usual: Self.sampleRanges(bundle)), source: "Fixture", measured: nil)
                } else {
                    Text("No measurements in this fixture.")
                }
            } else if let loaded, loaded.key == key {
                if let read = loaded.read {
                    let m = read.measurements
                    let metrics = GooseDayMetrics(hrvMs: m?.hrv, restingHrBpm: m?.restingHr.map(Double.init),
                                                  spo2Pct: m?.spo2, respRateBpm: m?.respRate, skinTempDevC: m?.skinTempDev)
                    page(rows: Self.rows(metrics, usual: read.ranges, sample: sample),
                         source: sample ? "Sample · Overnight measurements" : "Overnight measurements", measured: m)
                } else {
                    Text("These measurements could not be read.")
                    Button("Try again") { attempt += 1 }
                }
            } else {
                ProgressView("Reading measurements")
            }
        }
        .accessibilityIdentifier("screen.healthMonitor")
        .sheet(isPresented: $showLive) { StressAndBreatheScreen(initialDisplayMode: .liveHrStandby) }
        .task(id: key) {
            guard !model.isFixtureLaunch else { return }
            let now = model.sessionNow()
            let read = try? await model.readStrapStore { store in
                try await healthMonitor(DayQuery(reader: try GooseLiveInputs.reader(store), day: day, now: now, sample: sample))
            }
            if !Task.isCancelled { loaded = (key, read) }
        }
    }

    private func page(rows: [VitalMonitorRow], source: String, measured: CoreRead.Day?) -> some View {
        let order = ["hrv", "rhr", "resp", "temp", "spo2"]
        let lines = order.compactMap { id in rows.first { $0.id == id } }.map { Self.line($0, measured) }
        return MonitorPage(read: .init(rows: lines, source: source, sample: model.inSample || model.selectedRead.bundle?.persistedSampleVariant != nil || model.isFixtureLaunch)) { intent in
            switch intent {
            case .metric(let key): navigator?.open(.metricHistory(metricKey: key))
            case .stress: navigator?.open(.stressAndBreathe)
            case .live: showLive = true
            case .ecg: navigator?.open(.ecgArchive)
            case .levels: navigator?.open(.dosesOverlay)
            case .bloodwork: navigator?.open(.bloodworkVault)
            case .backup:
                if !model.inSample && model.selectedRead.bundle?.persistedSampleVariant == nil && !model.isFixtureLaunch { navigator?.open(.backupRestore) }
            }
        }
    }

    private static func line(_ row: VitalMonitorRow, _ day: CoreRead.Day?) -> VitalLine {
        var detail = statusText(row)
        var track = [Double]()
        var inside: Bool?
        var better = false
        if let v = availableValue(row), let b = band(row) {
            let span = axisSpan(for: row, band: b, current: v)
            track = [b.lo, b.hi, v].map(span.fraction)
            inside = !isOutOfRange(row)
            better = directionalStatus(row) == .favorable
            if row.id != "spo2" {
                let range = GooseFormatter.range(low: b.lo, high: b.hi, unit: row.unit, decimals: row.digits)
                detail = (better ? "Better than usual" : detail) + " · " + GooseFormatter.usual(range, difference: nil)
            }
        }
        let reading = row.id == "hrv" ? day?.hrvReading : (row.id == "rhr" ? day?.restingHrReading : nil)
        if let source = reading?.source {
            let label = GooseFormat.scoreWords(source, alsoFrom: nil, device: nil)
            detail += " · " + (label ?? (source == .strap ? "Strap" : "Other device"))
        }
        if let reading, let minutes = reading.minutes {
            detail += availableValue(row) == nil ? " · \(minutes) of \(reading.minutesNeeded) min" : " · \(minutes) min"
        }
        if row.id == "spo2", let source = day?.spo2Source, availableValue(row) != nil {
            switch source {
            case MetricResolver.appleHealthSource: detail += " · Apple Health"
            case MetricResolver.healthConnectSource: detail += " · Health Connect"
            case MetricResolver.whoopSource: detail += " · WHOOP"
            default: detail += " · Other device"
            }
        }
        return VitalLine(id: row.id, title: row.title, value: valueText(row), detail: detail,
                         metric: "my-whoop:" + row.metricKey, inside: inside, better: better, track: track)
    }

    /// A golden fixture has no store to read: the core's rule over the fixture's own days.
    static func sampleRanges(_ bundle: GooseSnapshotBundle) -> [String: UsualRange] {
        func range(_ value: (TrendsInputs.Day) -> Double?) -> UsualRange {
            GooseBaselineStats.usualRange(bundle.inputs.trends.days.map { (day: $0.dayIso, value: value($0.finished)) },
                                          before: bundle.inputs.trends.endDayIso, leavingOut: bundle.baselineExcludedDays ?? [])
        }
        return ["hrv": range { $0.hrvMs }, "rhr": range { $0.restingHrBpm },
                "resp": range { _ in nil }, "temp": range { _ in nil }]
    }

    static func monitorRows(_ bundle: GooseSnapshotBundle, usual: [String: UsualRange] = [:]) -> [VitalMonitorRow] {
        rows(bundle.today.metrics, usual: usual, sample: bundle.persistedSampleVariant != nil || bundle.mode == .demo)
    }

    private static var usesFahrenheit: Bool {
        let settings = GoalPreferences.standard
        let sys = UnitSystem(rawValue: settings.string(forKey: UnitPrefs.systemKey) ?? "") ?? .metric
        let tempUnit = UnitPrefs.resolveTemperature(
            system: sys,
            override: settings.string(forKey: UnitPrefs.temperatureKey) ?? ""
        )
        return tempUnit == .fahrenheit
    }

    private static func rows(_ m: GooseDayMetrics, usual: [String: UsualRange], sample: Bool) -> [VitalMonitorRow] {
        let isFahrenheit = !sample && usesFahrenheit
        let tempScale = isFahrenheit ? 1.8 : 1.0
        let convertedTempCurrent = m.skinTempDevC.flatMap { VitalBands.isAbsoluteSkinTemp($0) ? nil : $0 }.map { $0 * tempScale }
        var tempUsual = usual["temp"]
        if case let .range(low, high, nights)? = tempUsual {
            tempUsual = VitalBands.isAbsoluteSkinTemp(high) ? nil : .range(low: low * tempScale, high: high * tempScale, nights: nights)
        }

        return [
            VitalMonitorRow(id: "spo2", title: GooseGlossary.spo2, current: m.spo2Pct,
                            unit: "%", role: .signalOxygen, digits: 0, metricKey: "spo2"),
            VitalMonitorRow(id: "resp", title: "Respiratory Rate", current: m.respRateBpm, usual: usual["resp"],
                            unit: "/min", role: .signalLabActive, digits: 1, metricKey: "resp_rate"),
            VitalMonitorRow(id: "temp", title: "Skin Temp Dev", current: convertedTempCurrent, usual: tempUsual,
                            unit: isFahrenheit ? "°F" : "°C", role: .signalAmber, digits: 1, metricKey: "skin_temp"),
            VitalMonitorRow(id: "rhr", title: GooseGlossary.restingHr, current: m.restingHrBpm, usual: usual["rhr"],
                            unit: "bpm", role: .signalNeutralSilver, digits: 0, metricKey: "rhr"),
            VitalMonitorRow(id: "hrv", title: GooseGlossary.hrv, current: m.hrvMs, usual: usual["hrv"],
                            unit: "ms", role: .signalLabActive, digits: 0, metricKey: "hrv"),
        ]
    }

    /// The range a row is drawn and judged against: the core's usual range, and for blood oxygen the core's expected
    /// range, which is the same for everyone.
    static func band(_ row: VitalMonitorRow) -> (lo: Double, hi: Double)? {
        if row.id == "spo2" {
            let expected = GooseBaselineStats.bloodOxygenRange
            return (lo: expected.lowerBound, hi: expected.upperBound)
        }
        guard case let .range(low, high, _)? = row.usual else { return nil }
        return (lo: low, hi: high)
    }

    static func isOutOfRange(_ row: VitalMonitorRow) -> Bool {
        directionalStatus(row) == .adverse
    }

    static func directionalStatus(_ row: VitalMonitorRow) -> VitalBands.DirectionalStatus {
        guard let v = availableValue(row), let b = band(row) else { return .noData }
        let metric: VitalBands.Metric
        switch row.id {
        case "hrv": metric = .hrv
        case "rhr": metric = .restingHR
        case "resp": metric = .respiration
        case "temp": metric = .skinTemp
        default: metric = .spo2
        }
        return VitalBands.status(metric: metric, value: v, low: b.lo, high: b.hi)
    }

    enum VitalStatus: Equatable, Sendable {
        /// Nothing measured today (an SpO₂ the strap never reported, a zero reading): never `0%`, never in range.
        case unavailable
        case calibrating(nights: Int, needed: Int)
        /// The range was not read, or not yet.
        case notLoaded
        case inRange
        case outOfRange
    }

    /// Today's value when it is a real measurement. An SpO₂ of zero (or above 100) is a missing reading, not a value.
    static func availableValue(_ row: VitalMonitorRow) -> Double? {
        guard let v = row.current, v.isFinite else { return nil }
        if row.id != "temp" && v <= 0 { return nil }
        if row.id == "spo2", v > 100 { return nil }
        return v
    }

    static func status(_ row: VitalMonitorRow) -> VitalStatus {
        guard availableValue(row) != nil else { return .unavailable }
        if band(row) != nil { return isOutOfRange(row) ? .outOfRange : .inRange }
        if case let .tooFew(nights, needed)? = row.usual { return .calibrating(nights: nights, needed: needed) }
        return .notLoaded
    }

    /// `Unavailable (—)` for a missing reading, else the value in its unit.
    static func valueText(_ row: VitalMonitorRow) -> String {
        guard let v = availableValue(row) else { return "Unavailable (\(GooseFormat.missing))" }
        let n = GooseFormatter.scaleEnd(v, unit: "", decimals: row.digits).text
        return row.unit.isEmpty ? n : "\(n) \(row.unit)"
    }

    static func statusText(_ row: VitalMonitorRow) -> String {
        let oxygen = GooseBaselineStats.bloodOxygenRange
        let expected = "\(Int(oxygen.lowerBound)) to \(Int(oxygen.upperBound))%"
        return switch status(row) {
        case .unavailable: "Not measured on this day"
        case let .calibrating(nights, needed): "Too few nights, \(nights) of \(needed)"
        case .notLoaded: "Not loaded"
        case .inRange: row.id == "spo2" ? "Expected \(expected)" : "Within your range"
        case .outOfRange: row.id == "spo2" ? "Below the expected \(expected)" : "Outside your range"
        }
    }

    struct AxisSpan: Equatable, Sendable {
        let min: Double
        let max: Double
        let majorTicks: [Double]
        let minorTicks: [Double]
        let centerLabel: Double?
        let signed: Bool

        func fraction(_ value: Double) -> Double {
            guard max > min, value.isFinite else { return 0.5 }
            return Swift.min(1.0, Swift.max(0.0, (value - min) / (max - min)))
        }
    }

    /// Expanded physiological axis span for each vital's ruled personal IQR track.
    /// Blood oxygen saturation (`spo2`) stays strictly capped at `100 %`; other vitals expand if a live reading
    /// or baseline bound falls outside the canonical span so pins and bands never clip.
    static func axisSpan(for row: VitalMonitorRow, band: (lo: Double, hi: Double), current: Double) -> AxisSpan {
        let canonical: (min: Double, max: Double, major: [Double], minor: [Double], center: Double?, signed: Bool)? = {
            switch row.id {
            case "spo2":
                return (92.0, 100.0, [92, 94, 96, 98, 100], [93, 95, 97, 99], 96.0, false)
            case "resp":
                return (10.0, 19.0, [10, 13, 16, 19], [11, 12, 14, 15, 17, 18], 14.5, false)
            case "temp":
                return (-1.0, 1.0, [-1.0, -0.5, 0.0, 0.5, 1.0], [-0.75, -0.25, 0.25, 0.75], 0.0, true)
            case "rhr":
                return (44.0, 64.0, [44, 49, 54, 59, 64], [46.5, 51.5, 56.5, 61.5], 54.0, false)
            case "hrv":
                return (30.0, 80.0, [30, 40, 50, 60, 70, 80], [35, 45, 55, 65, 75], 55.0, false)
            default:
                return nil
            }
        }()

        let dataLo = Swift.min(band.lo, current)
        let dataHi = Swift.max(band.hi, current)
        let capMax = row.id == "spo2" ? 100.0 : Double.infinity

        if let c = canonical, dataLo >= c.min, dataHi <= c.max {
            return AxisSpan(min: c.min, max: c.max, majorTicks: c.major, minorTicks: c.minor,
                            centerLabel: c.center, signed: c.signed)
        }

        let baseLo = canonical.map { Swift.min($0.min, dataLo) } ?? dataLo
        let baseHi = canonical.map { Swift.max($0.max, dataHi) } ?? dataHi
        let rawSpan = Swift.max(baseHi - baseLo, row.digits > 0 ? 0.5 : 4.0)
        let pad = canonical == nil ? rawSpan * 0.25 : rawSpan * 0.08
        let lo = (row.id == "spo2" || row.id == "rhr" || row.id == "hrv" || row.id == "resp") ? Swift.max(0, (baseLo - pad).rounded(.down)) : (baseLo - pad)
        let hi = Swift.min(capMax, canonical == nil ? (baseHi + pad) : (baseHi + pad).rounded(.up))
        let safeHi = hi > lo ? hi : lo + 1.0
        let step = (safeHi - lo) / 4.0
        let major = (0...4).map { lo + Double($0) * step }
        let minor = (0..<4).map { lo + (Double($0) + 0.5) * step }
        return AxisSpan(min: lo, max: safeHi, majorTicks: major, minorTicks: minor,
                        centerLabel: (lo + safeHi) / 2.0, signed: canonical?.signed ?? false)
    }

}

struct VitalsHost<Content: View>: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.dismiss) private var dismiss
    let title: String
    @ViewBuilder let content: () -> Content

    var body: some View {
        let clock = model.sessionSnapshot()
        let sample = model.inSample || model.selectedRead.bundle?.persistedSampleVariant != nil || model.isFixtureLaunch
        let header = GooseHeader(title: title, back: GooseAction(label: "Back") { dismiss() },
                                 trailing: sample ? .none : .strap(strap?.state ?? .nonePaired, open: { navigator?.open(.strapHubAndDevices) }),
                                 day: GooseHeaderDay.of(model.selectedDay, today: model.today, syncedAt: sample ? nil : strap?.syncedAt,
                                          now: clock.epochSeconds, zone: .timeZone(clock.zone),
                                          select: { model.selectDay($0) }, openCalendar: { navigator?.modal = .calendar(.shared) }))
        GoosePage(header: header, hasDock: false, parts: [
            GoosePagePart(above: 24, content().padding(.horizontal, 20))
        ])
    }
}
