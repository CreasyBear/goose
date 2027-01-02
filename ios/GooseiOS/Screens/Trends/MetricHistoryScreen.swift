import GooseAppState
import struct GooseAppState.MetricHistoryRead
import GooseBiohack
import GooseScreens
import StrandAnalytics
import StrandCore
import SwiftUI

/// Route binding. A task and its answer have the same source, anchor, zone and
/// store revision. A late answer cannot be rendered under the next selection.
struct MetricHistoryScreen: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var selected: MetricDescriptor?
    @State private var selectedDays: Int?
    private var days: Int { selectedDays ?? navigator?.trendsWindow?.rawValue ?? 90 }
    @State private var retry = 0
    private struct ReadID: Equatable {
        let source: StressReadID
        let metric: String
        let days: Int
        let retry: Int
    }

    private var readID: ReadID? {
        guard let selected, let source = model.stressReadID else { return nil }
        return ReadID(source: source, metric: selected.id, days: days, retry: retry)
    }

    @State private var result: (id: ReadID, read: MetricHistoryRead?)?

    init(initialMetricKey: String? = nil) {
        let key = initialMetricKey ?? "hrv"
        let resolvedSteps = key == "steps" ? MetricCatalog.metric(key: key, source: MetricCatalog.combinedStepsSource) : nil
        let metric = resolvedSteps ?? MetricCatalog.all.first { $0.id == key }
            ?? MetricCatalog.metric(key: key, source: "my-whoop")
            ?? MetricCatalog.all.first { $0.key == key }
        _selected = State(initialValue: metric)
    }

    var body: some View {
        Group {
            if let selected, let bundle = model.selectedRead.bundle, let id = readID {
                let anchor = id.source.day
                let loaded = result?.id == id
                MetricPage(read: page(selected, bundle: bundle, anchor: anchor,
                                      sample: id.source.sample,
                                      read: loaded ? result?.read : nil, loaded: loaded), send: handle)
                    .task(id: id) {
                        await id.source.perform(in: model) {
                            try? await Self.load(selected, model: model, source: id.source, days: id.days, bundle: bundle)
                        } publish: { read in
                            if id == readID { result = (id, read) }
                        }
                    }
            } else if selected == nil {
                Text("Unknown measurement")
            } else {
                GooseLoadingLine(error: model.selectedRead.error)
            }
        }
        .toolbar(selected == nil || model.selectedRead.bundle == nil ? .visible : .hidden, for: .navigationBar)
    }

    private func handle(_ intent: MetricPageIntent) {
        switch intent {
        case .back: dismiss()
        case .previous: model.stepDay(-1)
        case .next: model.stepDay(1)
        case .retry: retry += 1
        case .range(let value): selectedDays = value
        case .day(let iso):
            if let day = PkLocalDate(iso: iso) { model.selectDay(day) }
        case .metric(let id):
            if id == "my-whoop:recovery", let navigator {
                navigator.open(.metricHistory(metricKey: id))
            } else {
                selected = MetricCatalog.all.first { $0.id == id }
            }
        }
    }

    static func load(_ metric: MetricDescriptor, model: GooseAppModel, source: StressReadID, days: Int,
                     bundle: GooseSnapshotBundle) async throws -> MetricHistoryRead {
        let anchor = source.day
        let input = bundle.inputs.trends
        let zone = bundle.timeZone
        if model.isFixtureLaunch {
            return try .preview(input, metric: metric, through: anchor, days: days, timeZone: zone)
        }
        let now = model.sessionSnapshot().instant
        let doseDays = Set(input.doses.map { $0.logicalDay(or: .timeZone(zone)) })
        return try await model.readStrapStore { store in
            let reader = try GooseLiveInputs.reader(store)
            return try await metricHistory(.init(reader: reader, metric: metric, through: anchor,
                days: days, now: now, timeZone: zone, personalBaseline: source.choice.personal, doseDays: doseDays))
        }
    }

    private func page(_ metric: MetricDescriptor, bundle: GooseSnapshotBundle, anchor: PkLocalDate,
                      sample: Bool, read: MetricHistoryRead?, loaded: Bool) -> GooseScreens.MetricHistoryRead {
        let indexed = Dictionary(uniqueKeysWithValues: (read?.points ?? []).map { ($0.day, $0) })
        let isEffort = metric.id == "my-whoop:strain"
        let settings = GoalPreferences.standard
        let system = UnitSystem(rawValue: settings.string(forKey: UnitPrefs.systemKey) ?? "") ?? .metric
        let temp = UnitPrefs.resolveTemperature(system: system, override: settings.string(forKey: UnitPrefs.temperatureKey) ?? "")
        let skinKind = read?.points.last.map { SkinTempDisplay.kind(of: $0.value) }
        let unit: String
        if metric.key == "skin_temp", let skinKind {
            unit = SkinTempDisplay.unitSymbol(kind: skinKind, fahrenheit: temp == .fahrenheit)
        } else if metric.key == "steps" {
            unit = "steps"
        } else {
            unit = metric.displayUnit(system: system, temperature: temp, effortScale: .whoop)
        }
        func number(_ raw: Double, delta: Bool = false) -> String {
            let value: Double
            if isEffort {
                value = UnitFormatter.effortValue(raw, scale: .whoop)
            } else if metric.unit == "kg", system == .imperial {
                value = UnitFormatter.kgToPounds(raw)
            } else if metric.unit == "°C", temp == .fahrenheit {
                value = delta || skinKind == .deviation ? UnitFormatter.celsiusDeltaToFahrenheit(raw)
                                                        : UnitFormatter.celsiusToFahrenheit(raw)
            } else { value = raw }
            return GooseFormat.number(value, digits: metric.decimals) ?? GooseFormat.missing
        }
        func source(_ point: CoreRead.Point?) -> String {
            if sample { return "Sample data" }
            if let point {
                if let words = point.stepSource { return words }
                if let partition = point.spo2Source {
                    switch partition {
                    case "my-whoop": return "Imported from WHOOP"
                    case "health-connect": return "Health Connect"
                    case "apple-health": return "Apple Health"
                    default: return partition
                    }
                }
                if let origin = point.source {
                    return GooseFormat.scoreWords(origin, alsoFrom: point.alsoFrom, device: point.device) ?? "From your strap"
                }
            }
            return metric.id == "my-whoop:stress" ? "Daytime stress from waking heart rate" : metric.sourceLabel
        }
        let slots: [GooseScreens.MetricHistoryRead.Slot] = (0..<days).map { offset in
            let day = anchor.plusDays(Int64(offset + 1 - days))
            let iso = day.description
            let point = indexed[iso]
            var notes: [String] = []
            if point?.isOpen == true {
                notes.append(["strain", "steps", "stress"].contains(metric.key) ? "So far" : "Settling")
            }
            if point?.isBeingWorkedOut == true { notes.append(GooseFormat.beingWorkedOutAgain) }
            if point != nil { notes.append(source(point)) }
            if point == nil && ["recovery", "strain", "sleep_performance"].contains(metric.key),
               let reason = bundle.waitingWords(iso) { notes.append(reason) }
            if metric.key != "recovery", let recovery = read?.recovery[iso], let pct = GooseFormat.number(recovery) {
                notes.append("Recovery \(pct)%")
            }
            return .init(id: iso, date: GooseFormat.editorialDate(day, today: model.today),
                         value: point?.value, number: point.map { number($0.value) },
                         note: notes.joined(separator: " · "), dose: read?.doseDays.contains(day) == true)
        }
        var band: ClosedRange<Double>?
        if case let .range(low, high, _) = read?.usual { band = low...high }
        let catalog = MetricCatalog.all
        let choices = (catalog.filter { $0.key == "stress" } + catalog.filter { $0.key != "stress" })
            .map { ($0.id, $0.title + " · " + $0.sourceLabel) }
        let origin = source(indexed[anchor.description])
        let provenance = metric.key == "hrv" ? origin + " · RMSSD only. SDNN is excluded." : origin
        return .init(title: metric.key == "hrv" ? "HRV" : metric.title, unit: unit,
                     source: provenance, fixedScale: metric.id == "my-whoop:stress" ? 0...3 : nil,
                     state: !loaded ? .loading : read == nil ? .failed : indexed.isEmpty ? .missing : .ready,
                     slots: slots, days: days, canAdvance: anchor < model.today,
                     mean: read?.mean.map { number($0) + " " + unit },
                     delta: read?.changeFromWeek.map { ($0 > 0 ? "+" : "") + number($0, delta: true) + " " + unit },
                     band: band, bandText: band.map { number($0.lowerBound) + " to " + number($0.upperBound) + " " + unit },
                     highest: read?.highest?.day, lowest: read?.lowest?.day, choices: choices,
                     recovery: metric.key == "recovery" ? nil : GooseFormat.number(read?.recovery[anchor.description]).map { $0 + "%" })
    }
}
