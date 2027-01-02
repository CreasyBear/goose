import GooseAppState
import GooseBiohack
import StrandAnalytics
import SwiftUI

/// Local MetricKit summaries and redacted legacy diagnostics for CrashSafeModeView.
enum SafeModeDiagnosticsStore {
    static let safeModeKey = "goose.safeMode.enabled"

    static func diagnosticsDirectory() throws -> URL {
        let dir = try GooseInSample.folder().appending(path: "Diagnostics", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    static func readRedactedLogs() -> [String] {
        guard let directory = try? diagnosticsDirectory(),
              case .entries(let entries) = reports(in: directory) else { return [] }
        return entries
    }

    static func clearLogs() {
        guard let dir = try? diagnosticsDirectory(),
              let files = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) else {
            return
        }
        for url in files {
            try? FileManager.default.removeItem(at: url)
        }
    }

    static func redact(_ raw: String) -> String {
        var text = raw
        let rules: [(String, String)] = [
            (#"/User[s]/[^\s/]+"#, "/Users/<redacted>"),
            (#"/var/mobile/Containers/[^\s]+"#, "/var/mobile/<redacted>"),
            (#"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b"#, "<uuid>"),
            (#"(?i)(?:bearer|token|apikey|secret)\s*[:=]\s*[^\s,;]+"#, "<redacted-token>"),
        ]
        for (pattern, replacement) in rules {
            text = text.replacingOccurrences(of: pattern, with: replacement, options: .regularExpression)
        }
        return String(text.prefix(1_800))
    }
}

/// Settings: choices about the app, and the way to the pages with more of them. The twin of `SettingsScreen.kt`. The name is from
/// when the page also reviewed the day; it goes when `GooseRoute` is next open.
struct DayReviewAndSettingsScreen: View {
    /// Which of More's two rows opened the page. It is the same page from both.
    enum SettingsFocus: Sendable {
        case overview, privacyLock
    }

    /// The two rows that open a menu.
    private enum UnitRow {
        case measurements, temperature
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseAppLock.self) private var lock: GooseAppLock?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase

    // The view's own store, so the sample can have one of its own.
    @AppStorage(UnitPrefs.systemKey) private var storedSystem = ""
    @AppStorage(UnitPrefs.temperatureKey) private var storedTemperature = ""

    private let initialFocus: SettingsFocus

    @State private var menu: UnitRow?
    @State private var measurementsRow = CGRect.zero
    @State private var temperatureRow = CGRect.zero
    @State private var showsSources = false
    /// Nil until Apple Health has answered.
    @State private var health: HealthSaves?
    @State private var healthReads = 0

    init(initialFocus: SettingsFocus = .overview) {
        self.initialFocus = initialFocus
    }

    var body: some View {
        GooseSettingsPage(header: GooseHeader(title: "Settings", back: GooseAction(label: "Back") { dismiss() }), sections: [
            units, day, display, soundAndTouch, privacy, alerts, connections, trouble,
        ])
        .overlay { openMenu }
        .gooseDataSourcesSheet(isPresented: $showsSources)
        // What Apple Health allows is changed outside Goose, so it is read again whenever Goose comes back.
        .task(id: "\(healthReads) \(phase == .active) \(model.liveSourceGeneration)") { await readHealth() }
        .accessibilityIdentifier(initialFocus == .privacyLock ? "screen.privacyLockPrefs" : "screen.dayReviewAndSettings")
    }

    // MARK: - Units

    private var system: UnitSystem { UnitSystem(rawValue: storedSystem) ?? .metric }
    /// Follows the measurements until the user chooses one of its own.
    private var temperature: TemperatureUnit { UnitPrefs.resolveTemperature(system: system, override: storedTemperature) }

    private var units: GooseSettingsSection {
        GooseSettingsSection("Units") {
            GooseListRow(title: "Measurements", kind: .link(Self.name(system))) { menu = .measurements }
                .gooseMenuAnchor($measurementsRow)
            GooseListRow(title: "Temperature", kind: .link(Self.name(temperature))) { menu = .temperature }
                .gooseMenuAnchor($temperatureRow)
        }
    }

    @ViewBuilder private var openMenu: some View {
        switch menu {
        case .measurements:
            GooseMenu(rows: UnitSystem.allCases.map {
                GooseMenuRow(id: $0.rawValue, title: Self.name($0), detail: $0 == .metric ? "kg, cm and km" : "lb, feet and miles",
                             chosen: $0 == system)
            }, anchor: measurementsRow, select: { storedSystem = $0 }, dismiss: { menu = nil })
        case .temperature:
            GooseMenu(rows: TemperatureUnit.allCases.map {
                GooseMenuRow(id: $0.rawValue, title: Self.name($0), chosen: $0 == temperature)
            }, anchor: temperatureRow, select: { storedTemperature = $0 }, dismiss: { menu = nil })
        case nil:
            EmptyView()
        }
    }

    private static func name(_ system: UnitSystem) -> String { system == .metric ? "Metric" : "Imperial" }
    private static func name(_ unit: TemperatureUnit) -> String { unit == .celsius ? "Celsius" : "Fahrenheit" }

    // MARK: - Switches

    private var day: GooseSettingsSection {
        GooseSettingsSection("Your day") { GooseDayStartsRow() }
    }

    private var display: GooseSettingsSection {
        GooseSettingsSection("Display") {
            toggle("Dot-matrix figures", "Off shows plain numerals", \.dotMatrixNumerals)
            toggle("High contrast", "Brighter text and lines", \.highContrast)
            toggle("One-colour goose", "Draws the goose in white only", \.monoTint)
        }
    }

    private var soundAndTouch: GooseSettingsSection {
        GooseSettingsSection("Sound and touch") {
            toggle("Sounds", GooseFormatter.quietOnSilent, \.soundEnabled)
            toggle("Vibration", GooseFormatter.whatVibrates, \.hapticsEnabled)
        }
    }

    private var privacy: GooseSettingsSection {
        GooseSettingsSection("Privacy") {
            // It hides names outside the app, and nothing of the sample is there. The lock is about the user's own data.
            if model.inSample {
                notInSample("Hide dose names")
                notInSample("App lock")
            } else {
                toggle("Hide dose names", GooseFormatter.hidesDoseNames(alerts: false), \.hideDoseNames)
                appLock
            }
            outside("Health data", "Stays on this phone") { navigator?.open(.privacyHealthData) }
        }
    }

    private var appLock: GooseListRow {
        guard let lock, lock.isAvailable else { return GooseListRow(title: "App lock", kind: .notYet(GooseFormatter.needsScreenLock)) }
        return GooseListRow(title: "App lock", detail: GooseFormatter.opensWithScreenLock,
                            kind: .toggle(isOn: lock.isOn, change: { lock.turn(on: $0) }))
    }

    /// `prefs` keeps every change at once, and in the sample only until it is left.
    private func toggle(_ title: String, _ detail: String, _ setting: WritableKeyPath<GooseAppPrefs, Bool>) -> GooseListRow {
        GooseListRow(title: title, detail: detail, kind: .toggle(isOn: model.prefs[keyPath: setting], change: { on in
            model.prefs[keyPath: setting] = on
        }))
    }

    // MARK: - Links

    private var alerts: GooseSettingsSection {
        GooseSettingsSection("Alerts") { WristAlertsRow(identifier: "settings.wristAlerts", detail: "The wake alarm, and what the strap buzzes for") }
    }

    private var connections: GooseSettingsSection {
        GooseSettingsSection("Connections") {
            outside("Data sources", GooseFormatter.whereDaysComeFrom) { showsSources = true }
            saveToHealth
        }
    }

    // MARK: - Save to Apple Health

    private static let appleHealth = "Apple Health"

    private var saveToHealth: GooseListRow {
        let title = "Save to \(Self.appleHealth)"
        if model.inSample { return notInSample(title) }
        // This build has no way to Apple Health, or this phone has none.
        if model.healthNeedsFileImport || model.healthStatus == .unprovisioned {
            return GooseListRow(title: title, kind: .notYet("Needs \(Self.appleHealth)"))
        }
        guard let health else { return GooseListRow(title: title, kind: .reading(.loading)) }
        // On while anything goes out. What would go is named while nothing does.
        let named = health.going.isEmpty ? HealthSaves.Group.allCases : health.going
        return GooseListRow(
            title: title, detail: GooseFormatter.savedThere(named.map(Self.name)),
            kind: .toggle(isOn: !health.going.isEmpty, change: { turnHealth($0) }), problem: heldBack(by: health),
            retry: GooseAction(label: "Allow", spoken: "Allow in \(Self.appleHealth)") { navigator?.open(.privacyHealthData) },
            retryOpensPage: true)
    }

    /// Nobody is told that something is held back before they switched it on here. What they left out in Apple Health they left out.
    private func heldBack(by health: HealthSaves) -> String? {
        guard health.choice == true else { return nil }
        if health.going.isEmpty { return GooseFormatter.notSavedThere([], store: Self.appleHealth) }
        let missing = HealthSaves.Group.allCases.filter { !health.going.contains($0) }.map(Self.name) + health.inPart.map(Self.rest)
        return missing.isEmpty ? nil : GooseFormatter.notSavedThere(missing, store: Self.appleHealth)
    }

    /// The same words as `nameOf` in `SettingsScreen.kt`.
    private static func name(_ group: HealthSaves.Group) -> String {
        switch group {
        case .recovery: "recovery"
        case .sleep: "sleep"
        case .workouts: "workouts"
        }
    }

    /// What is left out of a group that goes only in part.
    private static func rest(_ group: HealthSaves.Group) -> String {
        group == .workouts ? "the energy and distance of workouts" : "some of \(name(group))"
    }

    /// Off acts at once. On asks Apple Health for what it does not allow yet, and it asks the user only about what they never answered.
    private func turnHealth(_ on: Bool) {
        guard !model.inSample, phase == .active else { return }
        HealthSaves.choose(on, in: model.prefsStore.defaults)
        health = health?.choosing(on)
        guard on, health?.allowsAll != true else { return }
        Task {
            _ = await model.connectHealthSource()
            healthReads += 1
        }
    }

    private func readHealth() async {
        health = nil
        guard !model.inSample, phase == .active else { return }
        let read = await HealthSaves.now(in: model.prefsStore.defaults)
        if !Task.isCancelled { health = read }
    }

    // MARK: - If something goes wrong

    private var trouble: GooseSettingsSection {
        GooseSettingsSection("If something goes wrong") {
            outside("Backup", "Save your data, or bring it back") { navigator?.open(.backupRestore) }
            outside("Diagnostics", GooseFormatter.strapAndItsLogs) { navigator?.open(.hardwareTelemetryTab(.diagnostics)) }
            outside("Crash reports", "Review or clear local reports") { navigator?.open(.crashSafeMode) }
        }
    }

    /// A link to something outside the app, or to a page that hands files on. The sample person has none of it.
    private func outside(_ title: String, _ detail: String, open: @escaping () -> Void) -> GooseListRow {
        model.inSample ? notInSample(title) : GooseListRow(title: title, detail: detail, kind: .link(nil), open: open)
    }

    private func notInSample(_ title: String) -> GooseListRow { GooseListRow(title: title, kind: .notYet(GooseInSample.note)) }
}

/// When a day starts. Settings and Profile both show it, and nothing changes it.
struct GooseDayStartsRow: View {
    var body: some View {
        GooseListRow(title: "Day starts", detail: "Entries after midnight stay with the day before",
                     kind: .fact(GooseFormatter.time(minutesAfterMidnight: Int(DoseDueSlots.rolloverHour) * 60)))
    }
}
