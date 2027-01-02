import GooseAppState
import GooseBiohack
import StrandCore
import StrandImport
import SwiftUI
import WhoopStore

/// The controls that act on the real strap or change what Goose may write to it.
enum GooseStrapControl: String, CaseIterable, Sendable {
    case connect, disconnect, historyAckGate, persistentWritesGate
}

extension GooseAppModel {
    /// The live strap controls offered right now. Read when a control is drawn and again when it is tapped, so a tap
    /// that lands after a switch to sample data does nothing.
    var strapControls: Set<GooseStrapControl> {
        GooseMoreLayout.liveStrapControls(linked: strap != nil, sample: inSample)
    }
}

extension GooseStrapNow {
    /// The strap of whoever's data shows, for the two pages that speak of it: More and Strap. In the sample it is the sample person's,
    /// which is paired and has no link. The chip says "Sample data" all the same (`state`).
    func shown(inSample: Bool) -> GooseStrapStatus {
        inSample ? GooseStrapStatus(link: .off, batteryPct: nil, lastSyncedAt: status.lastSyncedAt) : status
    }
}

/// What other pages ask of More.
enum GooseMoreLayout {
    /// At the foot of Setup.
    static let footer = "Not a medical device. Open source, provided as-is."

    /// Which live strap controls can be reached. While sample data is showing there are none, even with a paired link
    /// still held from before the switch: nothing on a sample screen may disconnect the real strap, start Bluetooth, or
    /// change a strap write opt-in.
    static func liveStrapControls(linked: Bool, sample: Bool) -> Set<GooseStrapControl> {
        guard !sample else { return [] }
        return linked ? Set(GooseStrapControl.allCases) : [.connect, .historyAckGate, .persistentWritesGate]
    }

    /// The rows of the sheet Data sources. The Apple Health row keeps the identifier its status has always had.
    static func sourceId(_ kind: GooseSourceKind) -> String {
        kind == .appleHealth ? "more.healthStatus" : "more.source.\(kind.rawValue)"
    }
}

/// More: the way to every page that is not one of the other three tabs, each with how things stand there. The twin of
/// `GooseMoreScreen.kt`.
///
/// Sample data is turned on and off here and nowhere else. The chip "Sample data" of every page leads to this switch.
struct MoreScreen: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(GooseStrapNow.self) private var strapNow: GooseStrapNow?
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseDoorIsActive) private var isShown
    @Environment(\.openURL) private var openURL

    /// Nothing until the user has set it. A time that nobody chose is not shown as theirs.
    @AppStorage("goose.sleepPlanner.wakeMinutes") private var wakeMinutes: Int?

    @State private var snapshot: (source: UInt64, sample: Bool, value: MoreReads)?
    private var reads: MoreReads {
        guard let snapshot, snapshot.source == model.liveSourceGeneration, snapshot.sample == model.inSample else { return MoreReads() }
        return snapshot.value
    }
    @State private var showsSources = false

    var body: some View {
        GooseSettingsPage(header: GooseHeader(title: "More"), hasDock: true, sections: [strap, bodyPages, lab, data, app])
            .gooseDataSourcesSheet(isPresented: $showsSources)
            // Read again each time the page shows: what it counts is added on the pages behind it.
            .task(id: "\(isShown)|\(model.mode.rawValue)|\(model.liveSourceGeneration)|\(model.bundleSerial)") {
                guard isShown else { return }
                let source = model.liveSourceGeneration, sample = model.inSample, serial = model.bundleSerial
                let next = await MoreReads.read(model)
                guard !Task.isCancelled, source == model.liveSourceGeneration, sample == model.inSample, serial == model.bundleSerial else { return }
                snapshot = (source, sample, next)
            }
            .accessibilityIdentifier("screen.more")
    }

    // MARK: - Strap and alerts

    private var strap: GooseSettingsSection {
        GooseSettingsSection("Strap and alerts") {
            GooseListRow(title: "Strap", kind: .link(strapWords), open: openStrap).accessibilityIdentifier("more.strap")
            WristAlertsRow(identifier: "more.wristAlerts")
            if !model.canReadECGArchive {
                notInSample("ECG recordings")
            } else {
                row("ECG recordings", "more.ecg", kind(reads.ecg) { $0 == 0 ? .link("None") : .link(GooseFormatter.count($0)) }) {
                    guard model.canReadECGArchive else { return }
                    navigator?.open(.ecgArchive)
                }
            }
        }
    }

    private var strapWords: String {
        let status = strapNow?.shown(inSample: model.inSample) ?? .unlinked, state = status.state
        let sample = model.sessionSnapshot()
        let isKnown = status.lastSyncedAt != nil || status.lastSyncIsKnown
        let synced = state == .nonePaired || !isKnown ? nil : GooseFormatter.synced(
            status.lastSyncedAt.map { Int64($0) }, now: sample.epochSeconds, zone: .timeZone(sample.zone))
        return GooseFormatter.strapRow(state.text, synced: synced)
    }

    /// The state says where the tap leads: Bluetooth that is off is not put right on the Strap page.
    private func openStrap() {
        guard let navigator else { return }
        if !model.inSample, let strapNow { strapNow.open(navigator, openURL) } else { navigator.open(.strapHubAndDevices) }
    }

    // MARK: - Body

    private var bodyPages: GooseSettingsSection {
        GooseSettingsSection("Body") {
            row("Health monitor", "more.healthMonitor", kind(reads.vitals) { .link($0) }) { navigator?.open(.healthMonitor) }
            row("Healthspan", "more.healthspan", kind(reads.healthspan) { age in
                if let age { return .link(readout: GooseFormatter.healthspanAge(age)) }
                return .link("None")
            }) { navigator?.open(.healthspan) }
            row("Sleep planner", "more.sleepPlanner", .link(wakeMinutes.map { GooseFormatter.wake(minutesAfterMidnight: $0) })) {
                navigator?.open(.sleepHistoryAndPlanner)
            }
        }
    }

    // MARK: - Lab

    private var lab: GooseSettingsSection {
        GooseSettingsSection("Lab") {
            row("Blood markers", "more.bloodMarkers", kind(reads.lastDraw) { day in
                .link(day.map { GooseFormatter.shortDate($0, today: model.today) } ?? "None")
            }) { navigator?.open(.bloodworkVault) }
            row("Trials", "more.trials", kind(reads.trials) {
                .link(GooseFormatter.trials(running: $0.running, startingLater: $0.startingLater))
            }) { navigator?.open(.trials()) }
            row("All compounds", "more.allCompounds", kind(reads.compounds) { .link(GooseFormatter.count($0)) }) {
                navigator?.path.append(CompoundsRoute())
            }
        }
    }

    // MARK: - Your data

    private var data: GooseSettingsSection {
        GooseSettingsSection("Your data") {
            if model.inSample {
                notInSample("Backup")
                notInSample("Data sources")
            } else {
                row("Backup", "more.backup", .link()) { navigator?.open(.backupRestore) }
                row("Data sources", "more.dataSources", .link()) { showsSources = true }
            }
            sampleData
        }
    }

    /// It stands still while one side gives way to the other, and in a fixture launch that has no store behind it.
    private var sampleData: some View {
        let isOn = model.inSample
        return GooseListRow(title: "Sample data", detail: isOn ? "Turn off to go back to your own data" : nil,
                            kind: .toggle(isOn: isOn, change: { $0 ? model.enterSample() : model.exitSample() }),
                            enabled: !model.isFixtureLaunch && !model.isSwitchingSample)
            .accessibilityIdentifier("more.demo")
    }

    // MARK: - App

    private var app: GooseSettingsSection {
        GooseSettingsSection("App") {
            row("Settings", "more.settings", .link("Units, display, privacy")) { navigator?.open(.dayReviewAndSettings) }
            row("Profile", "more.profile", .link("On this phone only")) { navigator?.open(.profile) }
            if model.inSample {
                notInSample("Diagnostics")
            } else {
                row("Diagnostics", "more.diagnostics", .link()) { navigator?.open(.hardwareTelemetryTab(.diagnostics)) }
            }
            row("About", "more.about", .link(Self.version)) { navigator?.open(.aboutLicences) }
        }
    }

    /// Of the installed app. None in a test host.
    private static var version: String? {
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String).map { GooseFormatter.version($0) }
    }

    // MARK: - Rows

    private func row(_ title: String, _ id: String, _ kind: GooseRowKind, open: @escaping () -> Void) -> some View {
        GooseListRow(title: title, kind: kind, open: open).accessibilityIdentifier(id)
    }

    private func notInSample(_ title: String) -> GooseListRow { GooseListRow(title: title, kind: .notYet(GooseInSample.note)) }

    /// A bar while it is read, and a dash when it could not be. The page behind it opens all the same.
    private func kind<Value>(_ answer: TodayReads.Answer<Value>, _ known: (Value) -> GooseRowKind) -> GooseRowKind {
        switch answer {
        case .loading: .value(.loading)
        case .failed: .value(.missing(.notLoaded))
        case .known(let value): known(value)
        }
    }
}

/// How things stand on the pages behind More. Each has its own answer: a read that failed is not one that found nothing.
private struct MoreReads: Sendable {
    struct Trials: Sendable {
        let running: Int
        let startingLater: Int
    }

    var ecg = TodayReads.Answer<Int>.loading
    /// How many vitals stand in their usual range today, as the Health monitor judges them.
    var vitals = TodayReads.Answer<String?>.loading
    /// The age of the last week that has one.
    var healthspan = TodayReads.Answer<Double?>.loading
    /// The day of the last blood test.
    var lastDraw = TodayReads.Answer<PkLocalDate?>.loading
    var trials = TodayReads.Answer<Trials>.loading
    var compounds = TodayReads.Answer<Int>.loading

    /// A golden fixture has no store, so nothing is asked of one.
    @MainActor
    static func read(_ model: GooseAppModel) async -> MoreReads {
        guard !model.isFixtureLaunch else {
            let compounds = model.presentBundle?.compounds.allSpecs.count ?? PkCompoundCatalog.all.count
            return MoreReads(vitals: .known(nil), healthspan: .known(nil), lastDraw: .known(nil),
                             trials: .known(Trials(running: 0, startingLater: 0)), compounds: .known(compounds))
        }
        let now = model.sessionNow(), today = model.today
        async let ecg = recordingCount(model)
        async let vitals = Self.vitals(model, today: today, now: now)
        async let healthspan = answer {
            try await model.readStrapStore { whoop in
                let body = try CoreAnalysis.bodyDetailsChecked(from: whoop)
                return await CoreAgeLess.snapshot(reader: try GooseLiveInputs.reader(whoop), age: body.ageYears ?? 0, sex: body.sex ?? "", now: now)
                    .weeks.last?.age
            }
        }
        async let lastDraw = answer { try await model.readBothStores { whoop, journal in try await Self.lastDraw(whoop, journal) } }
        async let trials = answer {
            try await model.readJournal { journal in
                // One that was written down and not begun has no reading yet.
                let open = try await journal.listTrials().filter { !$0.state.isTerminal }
                let later = open.filter { $0.state == .hypothesis }.count
                return Trials(running: open.count - later, startingLater: later)
            }
        }
        async let compounds = answer {
            try await model.readJournal { journal in
                let custom = try await journal.listCustomCompounds()
                let deleted = try await journal.deletedCompoundIds()
                return GooseCompoundResolver(customCompounds: custom).allSpecs.filter { !deleted.contains($0.id) }.count
            }
        }
        return await MoreReads(ecg: ecg, vitals: vitals, healthspan: healthspan, lastDraw: lastDraw, trials: trials, compounds: compounds)
    }

    @MainActor
    private static func recordingCount(_ model: GooseAppModel) async -> TodayReads.Answer<Int> {
        guard model.canReadECGArchive else { return .loading }
        return await answer { try await model.readStrapStore { try await $0.ecgReadings().count } }
    }

    @MainActor
    private static func vitals(_ model: GooseAppModel, today: PkLocalDate, now: Date) async -> TodayReads.Answer<String?> {
        guard let bundle = model.presentBundle else { return model.loadError == nil ? .loading : .failed }
        guard bundle.night?.settled != false else { return .known(nil) }
        return await answer {
            let scoring = try await model.readStrapStore { whoop in
                try await RecoveryScoring.read(today, reader: try GooseLiveInputs.reader(whoop), now: now)
            }
            return RecoveryWords.vitalsInRange(bundle, scoring: scoring)
        }
    }

    /// From the same places as the page Blood markers: what an import brought, and what was typed in.
    private static func lastDraw(_ whoop: WhoopStore, _ journal: SqliteBiohackStore) async throws -> PkLocalDate? {
        let reader = try GooseLiveInputs.reader(whoop)
        var days = try await journal.listBiomarkerPanels().filter { !$0.readings.isEmpty }.map(\.date)
        for source in Set([reader.activeDeviceId, WhoopStore.labBookSourceId] + reader.importedReadIds) {
            days += try await whoop.labMarkers(deviceId: source, category: LabMarkerCategory.bloodPanel.rawValue).map(\.day)
        }
        return days.compactMap { PkLocalDate(iso: $0) }.max()
    }

    @MainActor
    private static func answer<Value: Sendable>(_ read: () async throws -> Value) async -> TodayReads.Answer<Value> {
        do { return .known(try await read()) } catch { return .failed }
    }
}

/// A settings switch as a slab row: Goose type, a full-width target, and a tinted track so On never reads as a white
/// knob on a near-white track. Only the page Advanced BLE Safety still has it.
struct GooseSlabToggle: View {
    let title: String
    var detail: String?
    @Binding var isOn: Bool
    let identifier: String

    var body: some View {
        GooseRow(model: RowSpec(title: title, subtitle: detail, accessory: .toggle(isOn),
                               action: CoreAction(identifier, title))) {
            EmptyView()
        } trailing: {
            EmptyView()
        } send: { _ in isOn.toggle() }
        .accessibilityIdentifier(identifier)
    }
}
