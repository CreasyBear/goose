import GooseAppState
import GooseBiohack
import GooseScreens
import StrandAnalytics
import StrandCore
import SwiftUI

struct HealthspanScreen: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @State private var loaded: (key: String, read: HealthspanProjection?)?
    @State private var attempt = 0

    var body: some View {
        let day = model.selectedDay.description
        let sample = model.inSample || model.selectedRead.bundle?.persistedSampleVariant != nil
        let key = "\(model.sources.modeGeneration)|\(model.mode.rawValue)|\(sample)|\(model.bundleSerial)|\(day)|\(attempt)"
        VitalsHost(title: "Healthspan") {
            if model.isFixtureLaunch {
                Text("Body age is unavailable in this fixture.")
            } else if let loaded, loaded.key == key {
                if let read = loaded.read {
                    HealthspanPage(read: Self.project(read)) { intent in
                        switch intent {
                        case .profile: navigator?.open(.profile)
                        case .metric(let key): navigator?.open(.metricHistory(metricKey: key))
                        }
                    }
                } else {
                    Text("Healthspan could not be read.")
                    Button("Try again") { attempt += 1 }
                }
            } else { ProgressView("Reading Healthspan") }
        }
        .accessibilityIdentifier("screen.healthspan")
        .task(id: key) {
            guard !model.isFixtureLaunch else { return }
            let now = model.sessionNow()
            let read = try? await model.readStrapStore { store in
                let q = DayQuery(reader: try GooseLiveInputs.reader(store), day: day, now: now, sample: sample)
                return try await healthspan(HealthspanQuery(day: q))
            }
            if !Task.isCancelled { loaded = (key, read) }
        }
    }

    private static func project(_ read: HealthspanProjection) -> GooseScreens.HealthspanRead {
        let snapshot = read.snapshot
        let example = snapshot.sampleEstimate
        let current = read.day == snapshot.today
        // A partially elapsed historical week may contain measurements from after the selection.
        let week = snapshot.weeks.last {
            $0.day <= read.day && (current ? snapshot.gapNights == nil : HealthspanWindow.dayKey($0.day, plus: 6) <= read.day)
        }
        let imported = read.nights.filter { $0.source == .imported }.count
        let recorded = read.nights.filter { $0.source == .strap }.count
        let known = read.nights.allSatisfy { $0.source != nil }
        let nights = week?.domains.flatMap(\.measures).first { $0.component == "sleepDuration" }?.count
            ?? (current ? snapshot.gapNights : nil) ?? (known ? recorded : nil)
        var detail: [String] = []
        if let example {
            detail.append("Sample estimate from \(example.measures.count) example measurements. This is separate from recorded nights.")
            if let pace = GooseFormat.number(example.pace, digits: 2) { detail.append("Pace · \(pace) years per year") }
        } else if let week {
            detail.append((week.provisional ? "Provisional estimate" : "Estimate") + " · Week of " + week.day)
            if let pace = GooseFormat.number(week.pace, digits: 2) { detail.append("Pace · \(pace) years per year") }
        } else if let ask = GooseFormatter.enterDetails(snapshot.missing.map(\.rawValue)) {
            detail.append(ask)
        } else {
            detail.append("No estimate. Body age needs \(HealthspanWindow.minimumNights) recorded nights and enough activity and resting heart rate readings.")
        }
        if imported > 0 { detail.append("\(imported) imported nights do not count.") }
        let inputs = example?.measures ?? week?.domains.flatMap(\.measures) ?? []
        var lines = inputs.compactMap { measure($0, sample: example != nil) }
        if week == nil && example == nil {
            lines.append(VitalLine(id: "sleep", title: "Sleep history", value: "\(read.nights.count) nights",
                                   detail: "Finished nights · Includes imports", metric: "my-whoop:sleep_total_min"))
        }
        if let kg = GooseFormat.number(read.profile.weightKg, digits: 1) {
            lines.append(VitalLine(id: "weight", title: "Weight", value: "\(kg) kg", detail: "From Profile"))
        }
        return .init(age: GooseFormat.number(example?.age ?? week?.age, digits: 1),
                     profileAge: GooseFormat.number(read.profile.ageYears.map(Double.init)),
                     nights: nights, needed: HealthspanWindow.minimumNights,
                     source: (read.sample ? "Sample · " : "") +
                        (example == nil ? "Profile and recorded history · " : "Example measurements · ") + read.day,
                     detail: detail.joined(separator: "\n"), rows: lines, example: example != nil)
    }

    private static func measure(_ m: CoreAgeLess.Measure, sample: Bool) -> VitalLine? {
        let title: String, unit: String, key: String?
        switch m.component {
        case "sleepDuration": (title, unit, key) = ("Sleep", "h", "sleep_total_min")
        case "sleepConsistency": (title, unit, key) = ("Sleep consistency", "%", nil)
        case "dailySteps": (title, unit, key) = ("Steps", "steps", "steps")
        case "restingHR": (title, unit, key) = ("Resting heart rate", "bpm", "rhr")
        case "zone13": (title, unit, key) = ("Zones 1–3", "min/week", nil)
        case "zone45": (title, unit, key) = ("Zones 4–5", "min/week", nil)
        case "strength": (title, unit, key) = ("Strength", "min/week", nil)
        case "vo2max": (title, unit, key) = ("VO₂ max", "mL/kg/min", nil)
        case "leanMass": (title, unit, key) = ("Lean mass", "%", nil)
        default: return nil
        }
        let value = GooseFormat.number(m.value, digits: ["sleepDuration", "vo2max", "leanMass"].contains(m.component) ? 1 : 0)
        let basis = m.component == "strength" ? "sessions" : m.component == "vo2max" ? "readings" : "days"
        return VitalLine(id: m.component, title: title, value: value.map { "\($0) \(unit)" } ?? "—",
                         detail: value == nil ? "Not measured" : sample ? "Sample input" : m.count.map { "\($0) \(basis)" } ?? "Count unavailable",
                         metric: sample ? nil : key.map { "my-whoop:" + $0 })
    }
}
