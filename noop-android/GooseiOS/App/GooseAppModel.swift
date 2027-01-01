import GooseCore
import Foundation
import GooseAppState
import GooseBiohack
import Observation
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// Root `@MainActor @Observable` composition container composing `GoosePrefsStore`, `GooseSnapshotStore`,
/// `GooseJournalController`, and `GooseSourcesController`.
@MainActor
@Observable
final class GooseAppModel {
    typealias SampleRefusal = GooseSourcesController.SampleRefusal
    typealias JournalSegment = GooseJournalController.JournalSegment

    nonisolated static let demoLaunchArgument = GoosePrefsStore.demoLaunchArgument
    nonisolated static let tabularNumeralsLaunchArgument = GoosePrefsStore.tabularNumeralsLaunchArgument
    nonisolated static let openRouteLaunchArgument = "-GOOSE_OPEN_ROUTE"
    nonisolated static let undoWindow = GooseJournalController.undoWindow
    nonisolated static let termsVersion = GoosePrefsStore.termsVersion
    nonisolated static let importRestored = GooseSourcesController.importRestored
    nonisolated static let importNothingNew = GooseSourcesController.importNothingNew
    nonisolated static let importRecords = GooseSourcesController.importRecords
    nonisolated static var importCopy: [String] { GooseSourcesController.importCopy }

    let prefsStore: GoosePrefsStore
    let snapshots: GooseSnapshotStore
    let journal: GooseJournalController
    let sources: GooseSourcesController
    let launchLinks: GooseLaunchLinks
    /// The user's own. It hears the strap also while sample data shows.
    @ObservationIgnored private let ownWorkout: GooseRunningWorkout
    /// The workout of the data that shows.
    var runningWorkout: GooseRunningWorkout { sources.sample?.runningWorkout ?? ownWorkout }

    /// The golden snapshot this launch was asked to render, when `-GOOSE_GOLDEN_FIXTURE <id>` was passed. It is
    /// read and decoded **first**, before the store, the sources controller or anything else exists, and
    /// `start()` returns straight after publishing it: a fixture launch opens no store, starts no Bluetooth scan and
    /// makes no request. `nil` on an ordinary launch and always `nil` in a release build.
    let goldenFixture: GooseGoldenSnapshot?
    /// The strict `schemaVersion = 4` golden snapshot when `-GOOSE_GOLDEN_FIXTURE` names a v4 fixture (`v4/*`, `07`, `08`).
    let goldenFixtureV4: GooseGoldenSnapshotV4?
    /// Real-root seeded patient when `-GOOSE_PATIENT_SEED A|B|C|WHOOP_ONLY` is passed (DEBUG launches only).
    let patientSeed: GooseThreePatientBoot.Patient?
    /// Debug/Gate route requested via `-GOOSE_OPEN_ROUTE <route>` (e.g. `live-workout`), without mutating sample store data.
    let launchRoute: GooseRoute?
    @ObservationIgnored private var pendingLaunchRoute: GooseRoute?
    /// True for either a frozen legacy v3 fixture launch or a strict v4 fixture launch.
    var isFixtureLaunch: Bool { goldenFixture != nil || goldenFixtureV4 != nil }

    init(arguments: [String] = CommandLine.arguments, defaults: UserDefaults = GoosePrefsStore.launchDefaults,
         store: @autoclosure () -> GooseStoreCoordinator? = nil,
         liveActivity: GooseLiveActivityController = GooseLiveActivityController(),
         now: (() -> Date)? = nil, clock: GooseClock? = nil,
         readHealth: (@Sendable () async -> HealthAccess.Status)? = nil,
         requestHealth: (@Sendable () async -> HealthAccess.Status)? = nil,
         healthLink: GooseHealthLink? = nil, analysis: GooseAnalysisRunner? = nil,
         archivePaths: GooseArchiveRestore.Paths? = nil,
         backupStagingRoot: URL = GooseStoreCoordinator.backupStagingRoot,
         ownPages: UserDefaults = .standard, ownFiles: GooseInSample.Files = .users,
         sampleRoot: URL = GooseSampleSession.root) {
        // First, before anything is constructed: a fixture launch must not reach a store, and `store` is an
        // autoclosure so the default store is not even evaluated until it is needed.
        // A launch that names a fixture which cannot be read stops here: falling through to a live boot would open the
        // store and the strap and make the screenshot a lie about which fixture it shows.
        let loadedFixture: GooseGoldenFixtureBoot.LoadedFixture?
        do { loadedFixture = try GooseGoldenFixtureBoot.bootAnySnapshot(arguments) }
        catch { preconditionFailure("golden-fixture launch could not be read: \(error)") }
        let fixture: GooseGoldenSnapshot?
        let fixtureV4: GooseGoldenSnapshotV4?
        switch loadedFixture {
        case .v3(let s):
            fixture = s
            fixtureV4 = nil
        case .v4(let s):
            fixture = nil
            fixtureV4 = s
        case nil:
            fixture = nil
            fixtureV4 = nil
        }
        goldenFixture = fixture
        goldenFixtureV4 = fixtureV4
        let pinned = fixture.map { ($0.today.nowEpochSec, $0.timeZoneId) }
            ?? fixtureV4.map { ($0.today.nowEpochSec, $0.timeZoneId) }
        let isFixture = pinned != nil
        #if DEBUG
        let seededPatient = !isFixture ? GooseThreePatientBoot.requestedPatient(from: arguments) : nil
        let requestedRoute = Self.requestedLaunchRoute(from: arguments)
        #else
        let seededPatient: GooseThreePatientBoot.Patient? = nil
        let requestedRoute: GooseRoute? = nil
        #endif
        patientSeed = seededPatient
        launchRoute = requestedRoute
        pendingLaunchRoute = requestedRoute
        if let seededPatient { GooseThreePatientBoot.moveThePhone(to: seededPatient) }
        // A fixture launch reaches for nothing. A seeded patient launch opens dedicated per-patient real SQLite stores
        // (`goose_biohack.sqlite` + `whoop_store.sqlite`) so Gate A boots the real iOS app with zero cross-patient leakage.
        // Its settings, its notes of what is owed a scoring and the files of a restore are its own too. No strap connects
        // (`GooseSourcesController.connectStrap`) and no Live Activity starts, so nothing of it is on the phone it runs on.
        let resolvedStore: GooseStoreCoordinator
        let session: GooseClock
        let seedSettings = seededPatient.map { GooseThreePatientBoot.settings(for: $0) }
        var seedScoring: GooseAnalysisRunner?
        var seedPaths: GooseArchiveRestore.Paths?
        var seedFiles: GooseInSample.Files?
        if let (epoch, zone) = pinned {
            resolvedStore = GooseStoreCoordinator.inert
            session = .fixed(instant: Date(timeIntervalSince1970: Double(epoch)),
                             zone: TimeZone(identifier: zone) ?? .gmt, mode: .sample)
        } else if let seededPatient {
            let seedDir = GooseThreePatientBoot.directory(for: seededPatient)
            let seedZone = PkZone.timeZone(TimeZone(identifier: seededPatient.timeZoneId) ?? .gmt)
            let seedClock = Date(timeIntervalSince1970: TimeInterval(seededPatient.nowEpochSec))
            session = .fixed(instant: seedClock, zone: TimeZone(identifier: seededPatient.timeZoneId) ?? .gmt)
            let whoopHandle = GooseWhoopStoreHandle(open: {
                try await WhoopStore(
                    path: seedDir.appendingPathComponent("whoop_store.sqlite").path,
                    clockNowMs: { seededPatient.nowEpochSec * 1_000 }
                )
            })
            let seedLedger = GooseOffloadLedger { seedDir.appendingPathComponent("goose-offload-ledger.json") }
            resolvedStore = GooseStoreCoordinator(
                whoopHandle: whoopHandle,
                openBiohack: {
                    try SqliteBiohackStore(
                        path: seedDir.appendingPathComponent("goose_biohack.sqlite").path,
                        zone: seedZone,
                        clock: { Int64(seedClock.timeIntervalSince1970) }
                    )
                },
                offloadLedger: seedLedger, sessionClock: session
            )
            seedScoring = GooseAnalysisRunner(store: resolvedStore, ledger: seedLedger,
                                              body: { GooseBody.entered(seedSettings.map { [$0] } ?? [], sample: session.snapshot()) })
            seedFiles = .folder(seedDir)
            seedPaths = GooseArchiveRestore.Paths(core: seedDir.appendingPathComponent("whoop_store.sqlite"),
                                                  journal: seedDir.appendingPathComponent("goose_biohack.sqlite"),
                                                  defaultsSuiteName: GooseThreePatientBoot.settingsName(for: seededPatient),
                                                  bloodworkDirectory: seedDir.appendingPathComponent(GooseBloodworkVault.folderName, isDirectory: true))
        } else {
            let supplied = store()
            session = clock ?? supplied?.sessionClock ?? Self.hostClock(arguments: arguments)
            resolvedStore = supplied ?? GooseSourcesController.makeStore(clock: session)
        }
        // Keep the legacy test override at the host boundary. Sample stores call their clock
        // from writer threads, so pass the production clock without capturing actor state.
        let override = !isFixture && seededPatient == nil ? now : nil
        let sampleNow: @Sendable () -> Date = { session.commitInstant() }
        let capture: () -> GooseClock.Snapshot = {
            guard let override else { return session.snapshot() }
            let instant = override()
            return GooseClock.fixed(instant: instant, zone: GooseClock.defaultHostZone(at: instant)).snapshot()
        }
        let store = resolvedStore
        let denied: @Sendable () async -> HealthAccess.Status = { .unprovisioned }
        var statusReader: (@Sendable () async -> HealthAccess.Status)? = (!isFixture && seededPatient == nil) ? readHealth : denied
        #if DEBUG
        // Hold only the synthetic status. Patient launches never consult the device or request access.
        if let seededPatient, seededPatient != .sample, arguments.contains(GooseUITestHealthGate.argument) {
            let gate = GooseUITestHealthGate()
            statusReader = { await gate.opened(); return .notRequested }
        }
        #endif
        let prefsStore = GoosePrefsStore(arguments: arguments, defaults: seedSettings ?? defaults, ownPages: seedSettings ?? ownPages)
        launchLinks = GooseLaunchLinks(defaults: prefsStore.defaults)
        store.rrOutput.store = GooseRROutputStore(defaults: prefsStore.defaults)
        let sources = GooseSourcesController(
            arguments: arguments, store: store, prefsStore: prefsStore,
            readHealth: statusReader,
            requestHealth: (!isFixture && seededPatient == nil) ? requestHealth : denied,
            healthLink: healthLink, analysis: seedScoring ?? analysis, archivePaths: seedPaths ?? archivePaths,
            backupStagingRoot: backupStagingRoot, fixtureLaunch: isFixture, seededLaunch: seededPatient != nil,
            ownFiles: seedFiles ?? ownFiles, sampleRoot: sampleRoot, capture: capture, sampleNow: override ?? sampleNow
        )
        let snapshots = GooseSnapshotStore(
            liveActivity: seededPatient == nil ? liveActivity : GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            capture: { [weak sources] in sources?.snapshot() ?? capture() },
            readContext: { [weak sources, weak prefsStore] in
                let liveStore = sources?.liveStore ?? store
                return GooseSnapshotStore.EnvironmentContext(
                    inSample: sources?.inSample ?? false,
                    store: sources?.store ?? liveStore,
                    liveStore: liveStore,
                    monoTint: prefsStore?.prefs.monoTint ?? false,
                    isSwitchingSample: sources?.isSwitchingSample ?? false,
                    defaults: prefsStore?.defaults ?? defaults,
                    seededSample: seededPatient == .sample,
                    widgetSession: sources?.widgetSession,
                    permitsReads: sources?.permitsPageReads ?? false,
                    permitsPublication: sources?.permitsPublication ?? false
                )
            }
        )
        let journal = GooseJournalController(
            readContext: { [weak sources, weak snapshots, weak prefsStore] in
                let mode = sources?.mode ?? .live
                return GooseJournalController.WriteContext(
                    mode: mode,
                    modeGeneration: sources?.modeGeneration ?? 0,
                    isSwitchingSample: sources?.isSwitchingSample ?? false,
                    bundleMode: snapshots?.bundle?.mode,
                    store: sources?.store ?? store,
                    presentBundle: snapshots?.presentBundle,
                    prefs: prefsStore?.prefs ?? GooseAppPrefs(),
                    now: sources?.snapshot().instant ?? capture().instant
                )
            },
            onRefresh: { [weak snapshots] in snapshots?.refresh() }
        )

        self.prefsStore = prefsStore
        self.snapshots = snapshots
        self.journal = journal
        self.sources = sources
        let ownWorkout = GooseRunningWorkout(store: { isFixture ? nil : store })
        self.ownWorkout = ownWorkout
        sources.onLiveReading = { [weak ownWorkout] in ownWorkout?.heard($0) }

        sources.snapshots = snapshots
        sources.journal = journal

        prefsStore.isSettled = { [weak sources] in sources?.isSwitchingSample == false }
        prefsStore.onDemoModeChanged = { [weak sources] in sources?.changeSampleMode() }
        prefsStore.onHideDoseNamesChanged = { [weak snapshots] in snapshots?.privacyChanged() }

        snapshots.awaitModeTransition = { [weak sources] in await sources?.awaitModeSwitch() }
        snapshots.refillsSample = { [weak sources] in sources?.refillSample() ?? false }
        // A commit refreshes what is on screen; it does not start scoring (`GooseScoringTrigger.storeCommit`).
        snapshots.onCommitRefresh = { [weak sources] in
            sources?.refreshDataPresence()
        }
        if let fixture { snapshots.publishGoldenFixture(fixture) }
        else if let fixtureV4 { snapshots.publishGoldenFixtureV4(fixtureV4) }
    }

    // MARK: - Forwarding Properties

    var prefs: GooseAppPrefs { get { prefsStore.prefs } set { prefsStore.prefs = newValue } }
    var bleGates: GooseBleSafetyGates { get { prefsStore.bleGates } set { prefsStore.bleGates = newValue } }
    var demoForcedByLaunch: Bool { prefsStore.demoForcedByLaunch }
    /// What the pages show and change as their settings. `GooseApp` hands it to every `@AppStorage`.
    var pageSettings: UserDefaults { prefsStore.pageSettings }
    var theme: GooseSwiftUITheme { prefsStore.theme }
    var onboardingCompleted: Bool { prefsStore.onboardingCompleted }
    var consentAccepted: Bool { prefsStore.consentAccepted }

    /// `.demo` while sample data shows. A bundle's own mode never says so (`GooseDataMode`).
    var mode: GooseDataMode { sources.mode }
    var isSwitchingSample: Bool { sources.isSwitchingSample }
    var sampleProblem: String? { sources.sampleProblem }
    var liveSourceGeneration: UInt64 { sources.liveSourceGeneration }
    var store: GooseStoreCoordinator { sources.store }
    /// The state of the stores that show as one number, for the core's series of a measure, which it keeps for the whole process
    /// under a number alone (`CoreMetricDetail`). The user's commits and the sample's are both counted from 0, so the count by
    /// itself could give one of them the other's days.
    var shownRevision: Int {
        var hasher = Hasher()
        hasher.combine(store.id)
        hasher.combine(store.revisions.revision)
        return hasher.finalize()
    }
    var healthStatus: HealthAccess.Status? { sources.healthStatus }
    var healthConnection: GooseHealthLink.Connection? { sources.healthConnection }
    var healthNeedsFileImport: Bool { sources.healthNeedsFileImport }
    var healthStatusLabel: String { sources.healthStatusLabel }
    var vaultStatus: String? { sources.vaultStatus }
    var analysis: GooseAnalysisRunner { sources.analysis }
    var isScoring: Bool { sources.isScoring }
    var scoringProgress: Double? { sources.scoringProgress }
    var localDataStatus: GooseStoreCoordinator.StoreReadStatus? { sources.localDataStatus }
    var hasAnyLocalData: Bool? { sources.hasAnyLocalData }
    /// A fixture launch goes straight to the shell: there is nothing to set up, nothing to unlock and nothing to wait
    /// for, because the one bundle it will ever show was published in `init`.
    var arrival: GooseArrival {
        (isFixtureLaunch || patientSeed != nil) ? .shell : sources.arrival(onboardingCompleted: onboardingCompleted)
    }
    var launchSweep: Task<Void, Never>? { sources.launchSweep }
    var healthTask: Task<Void, Never>? { sources.healthTask }

    var bundle: GooseSnapshotBundle? { snapshots.bundle }
    var dayBundle: GooseSnapshotBundle? { snapshots.dayBundle }
    var today: PkLocalDate { snapshots.today }
    var selectedDay: PkLocalDate { snapshots.selectedDay }
    var bundleSerial: Int { snapshots.bundleSerial }
    var loadError: String? { snapshots.loadError }
    var doseDetails: [String: GooseDoseDetail] { snapshots.doseDetails }
    var dayDoseDetails: [String: GooseDoseDetail] { snapshots.dayDoseDetails }
    var twin: GooseTwinHost { snapshots.twin }
    var twinAtlas: ArgbPixels? { snapshots.twinAtlas }
    var pondTiles: ArgbPixels? { snapshots.pondTiles }
    var liveActivity: GooseLiveActivityController { snapshots.liveActivity }
    var selectedBundle: GooseSnapshotBundle? { snapshots.selectedBundle }
    var journalToday: PkLocalDate { snapshots.journalToday }
    var pageOverride: PkLocalDate? { snapshots.pageOverride }
    var pageDay: PkLocalDate { snapshots.pageDay }
    var presentBundle: GooseSnapshotBundle? { snapshots.presentBundle }
    var pageBundle: GooseSnapshotBundle? { snapshots.pageBundle }
    var showsPastDay: Bool { snapshots.showsPastDay }

    var receipts: [GooseUndoReceipt] { journal.receipts }
    var inlineUndoReceiptIds: Set<String> { journal.inlineUndoReceiptIds }
    var journalSegment: JournalSegment { journal.journalSegment }
    var writing: Bool { journal.writing }
    var writeError: (source: GooseDataMode, message: String)? { journal.writeError }
    var visibleWriteError: String? { journal.visibleWriteError }

    // MARK: - Forwarding Actions

    func acceptConsent() {
        prefsStore.acceptConsent(inSample: inSample)
        sources.activateIfReady()
    }
    func completeOnboarding() {
        prefsStore.completeOnboarding(inSample: inSample)
        sources.activateIfReady()
    }
    /// Setup ended with a strap: the shell opens on the Strap page so pairing and the strap-history choice are right there.
    @ObservationIgnored private var strapPageAfterSetup = false
    func completeOnboardingWithStrap() {
        strapPageAfterSetup = !inSample
        completeOnboarding()
    }
    /// True once, for the shell that Setup just gave way to.
    func takeStrapPageAfterSetup() -> Bool {
        defer { strapPageAfterSetup = false }
        return strapPageAfterSetup
    }
    /// Consumes a pending debug/Gate launch route once so navigating back does not re-push in a loop.
    func takeLaunchRoute(_ matching: GooseRoute? = nil) -> GooseRoute? {
        guard let route = pendingLaunchRoute, matching == nil || route == matching else { return nil }
        pendingLaunchRoute = nil
        return route
    }
    func dismissSampleProblem() { sources.dismissSampleProblem() }
    func enterSample() { sources.enterSample() }
    func exitSample() { sources.exitSample() }
    func selectJournalSegment(_ segment: JournalSegment) { journal.selectJournalSegment(segment) }

    @ObservationIgnored private var didStart = false

    /// A fixture launch has everything it will ever show already: it publishes the decoded snapshot in `init` and
    /// never starts the sources controller, so no store is read, no strap is connected and no request is made. The
    /// one thing it does load is the Pixel Goose / pond atlases: two PNGs from the app bundle, so the twin draws in the
    /// Today dial exactly as on an ordinary launch.
    func start() async {
        guard !didStart else { return }
        didStart = true
        guard !isFixtureLaunch else {
            await snapshots.loadAtlases()
            return
        }
        if let patientSeed {
            do {
                let variant = GooseThreePatientBoot.requestedSampleVariant(from: ProcessInfo.processInfo.arguments)
                try await GooseThreePatientBoot.seed(
                    patient: patientSeed,
                    in: GooseThreePatientBoot.directory(for: patientSeed),
                    settings: prefsStore.defaults,
                    variant: variant
                )
            } catch {
                preconditionFailure("patient seed failed for \(patientSeed.rawValue): \(error)")
            }
        }
        await sources.start()
    }
    func reloadDataPresence() async { await sources.reloadDataPresence() }
    func settlePresence() async { await sources.settlePresence() }
    func observeStoreCommits() { snapshots.observeStoreCommits() }
    func refresh() { snapshots.refresh() }
    func stepDay(_ delta: Int64) { snapshots.stepDay(delta) }
    func resetToday() { snapshots.resetToday() }
    func selectDay(_ requested: PkLocalDate) { snapshots.selectDay(requested) }
    func publishDay(_ next: GooseSnapshotBundle) { snapshots.publishDay(next) }
    func stepPage(_ delta: Int64) { snapshots.stepPage(delta) }
    func resetPage() { snapshots.resetPage() }
    func leavePage() { snapshots.leavePage() }
    func publishPageDay(_ next: GooseSnapshotBundle) { snapshots.publishPageDay(next) }
    func observeWidgetWrites() { snapshots.observeWidgetWrites() }
    func publishDoseWidget() { snapshots.publishDoseWidget() }
    func settle() async { await snapshots.settle() }
    /// A fixture launch has one bundle and no sources: a phase change refreshes nothing and asks for nothing.
    func scenePhaseChanged(_ phase: ScenePhase) {
        guard !isFixtureLaunch else { return }
        sources.scenePhaseChanged(phase)
    }
    func sprites(_ theme: GooseSwiftUITheme) -> GooseTwinSpriteCache? { snapshots.sprites(theme) }
    func tiles(_ theme: GooseSwiftUITheme) -> GoosePondTileCache? { snapshots.tiles(theme) }
    func play(_ patch: GoosePiezoPatch) { journal.play(patch) }
    func playPhaseBeat(isPrimary: Bool, soundEnabled: Bool, hapticsEnabled: Bool) {
        journal.playPhaseBeat(isPrimary: isPrimary, soundEnabled: soundEnabled, hapticsEnabled: hapticsEnabled)
    }
    func stopPhasePlayback() { journal.stopPhasePlayback() }
    func loadMicroTraces(for bundle: GooseSnapshotBundle, windowStartSec: Int64) async -> (primary: MicroNightTrace, compare: MicroNightTrace?) {
        await snapshots.loadMicroTraces(for: bundle, windowStartSec: windowStartSec)
    }

    func takeAll(_ slots: [GooseDueCheckIn], vials: [String: IntakeLotDecision] = [:], shown: [String: ShownDose],
                 takenFromVial: Set<String> = [], source: GooseDataMode, onReceipt: @escaping @MainActor (GooseUndoReceipt) -> Void) -> GooseWrite? {
        journal.takeAll(slots, vials: vials, shown: shown, takenFromVial: takenFromVial, source: source, onReceipt: onReceipt)
    }
    func undoAll(_ receipts: [GooseUndoReceipt], within window: TimeInterval = GooseDueRules.undoWindow) -> GooseWrite? {
        journal.undoAll(receipts, within: window)
    }
    func skip(_ slot: GooseDueCheckIn, source: GooseDataMode) -> GooseWrite? { journal.skip(slot, source: source) }
    func logDose(_ record: GooseDoseRecord, source: GooseDataMode, label: String? = nil, past: GoosePastInstant? = nil, allowsToday: Bool = false) -> GooseWrite? {
        journal.logDose(record, source: source, label: label, past: past, allowsToday: allowsToday)
    }
    func pastRefusal(_ past: GoosePastInstant, source: GooseDataMode, allowsToday: Bool = false) -> String? {
        journal.pastRefusal(past, source: source, allowsToday: allowsToday)
    }
    /// What can still be undone in the journal that shows, newest first, by the core's own list. The same after a restart.
    func undoable() async throws -> [UndoableOperation] { try await sources.whileItShows { try await $0.undoable() } }
    func undo(_ operation: UndoableOperation) -> GooseWrite? { journal.undo(operation) }
    func undo(_ receipt: GooseUndoReceipt, within window: TimeInterval = GooseDueRules.undoWindow) -> GooseWrite? { journal.undo(receipt, within: window) }
    func clearInlineUndoReceipts(_ ids: Set<String>) { journal.clearInlineUndoReceipts(ids) }
    func logWorkout(_ typed: CoreWrite.TypedWorkout, keepOverlap: Bool = false, replacing: WorkoutKey? = nil, source: GooseDataMode,
                    past: GoosePastInstant? = nil, allowsToday: Bool = false) -> GooseWrite? {
        journal.logWorkout(typed, keepOverlap: keepOverlap, replacing: replacing, source: source, past: past, allowsToday: allowsToday)
    }
    func finishWorkout(sport: String, keepShort: Bool, ended: Date? = nil) -> GooseWrite? {
        journal.finishWorkout(runningWorkout, sport: sport, keepShort: keepShort, ended: ended)
    }
    /// The core's answer to these hours before a save. The save asks again, in its own transaction. `replacing`: the workout that is
    /// being changed, which is not in its own way.
    func checkWindow(_ kind: TimeWindowKind, start: Int, end: Int, replacing: WorkoutKey? = nil) async throws -> TimeWindowAnswer {
        // The id as `StoredWindow.id` says it is made. `CoreWrite.id(of:)` makes it, and the app cannot call that.
        let workoutId = replacing.map { "\($0.deviceId):\($0.startTs):\($0.sport)" }
        let now = Int(sessionNow().timeIntervalSince1970)
        return try await readStrapStore { whoop in
            try await CoreSleepActions.checkWindow(kind, start: start, end: end, strapId: try GooseLiveInputs.reader(whoop).activeDeviceId,
                                                   replacing: workoutId,
                                                   store: whoop, now: now)
        }
    }
    /// The core's bedtime of a day, for a level at bed of a day that is not the bundle's.
    func readBedtime(on day: PkLocalDate) async throws -> GooseBedtime {
        try await sources.readBedtime(on: day)
    }
    /// How much sleep tonight needs, and what that is made of. The core works it out; no page does.
    func readTonightNeed() async throws -> TonightNeed {
        try await readStrapStore { whoop in try await CoreTonightNeed.read(reader: try GooseLiveInputs.reader(whoop)) }
    }
    @discardableResult
    func commitFoodMeal(draftId: String, entry: GooseFoodEntry, caffeine: GooseDoseRecord? = nil,
                        source: GooseDataMode, past: GoosePastInstant? = nil) -> GooseWrite? {
        guard !isFixtureLaunch else { return nil }
        return journal.commitMeal(draftId: draftId, entry, caffeine: caffeine, source: source, past: past)
    }

    func logFood(_ entry: GooseFoodEntry, caffeine: GooseDoseRecord?, source: GooseDataMode, past: GoosePastInstant? = nil) -> GooseWrite? {
        let draftId = entry.id.isEmpty ? "food-\(UUID().uuidString.lowercased())" : entry.id
        return commitFoodMeal(draftId: draftId, entry: entry, caffeine: caffeine, source: source, past: past)
    }
    /// One step on a way out of a dose journal that does not open. For its card (`JournalHoldPage`).
    func wayOut(_ step: JournalStep) async -> JournalOutcome { await sources.wayOut(step) }
    /// A page names the store it reads, so one that shows only nights goes on while the dose journal does not open.
    func readStrapStore<T: Sendable>(_ read: @escaping @Sendable (WhoopStore) async throws -> T) async throws -> T {
        try await sources.readStrapStore(read)
    }
    func readJournal<T: Sendable>(_ read: @escaping @Sendable (SqliteBiohackStore) async throws -> T) async throws -> T {
        try await sources.readJournal(read)
    }
    func readBothStores<T: Sendable>(_ read: @escaping @Sendable (WhoopStore, SqliteBiohackStore) async throws -> T) async throws -> T {
        try await sources.readBothStores(read)
    }
    func writeJournal<T: Sendable>(_ write: @escaping @Sendable (SqliteBiohackStore) async throws -> T) async throws -> T {
        try await sources.writeJournal(write)
    }
    func writeBothStores<T: Sendable>(_ write: @escaping @Sendable (WhoopStore, SqliteBiohackStore) async throws -> T) async throws -> T {
        try await sources.writeBothStores(write)
    }
    @discardableResult
    func applyJournalBehaviour(_ change: BehaviourCheckInFieldChange, dayIso: String, source: GooseDataMode) -> GooseWrite? {
        guard !isFixtureLaunch else { return nil }
        return journal.applyJournalBehaviour(change, dayIso: dayIso, source: source)
    }
    @discardableResult
    func setJournalBehaviour(dayIso: String, question: String, answeredYes: Bool?, source: GooseDataMode) -> GooseWrite? {
        applyJournalBehaviour(.bool(question: question, answeredYes: answeredYes), dayIso: dayIso, source: source)
    }
    /// A sheet opened in a previous session cannot edit the new session's page preferences.
    @discardableResult
    func setRecurringAnswer(_ answer: Bool?, for item: JournalCatalogItem, generation: UInt64) -> Bool {
        guard !isFixtureLaunch, !isSwitchingSample, generation == sources.modeGeneration,
              !item.hidden, item.kind == .bool, !JournalCatalog.isDailyNote(item.canonical),
              !JournalRead.normalize(item.canonical).isEmpty else { return false }
        let settings = pageSettings
        var answers = BehavioursCheckInResolver.recurringDefaults(settings)
        answers = answers.filter { !item.matchesNormalized(JournalRead.normalize($0.key)) }
        answers[item.canonical] = answer
        settings.set(answers, forKey: BehavioursCheckInResolver.recurringDefaultsKey)
        return true
    }

    @discardableResult
    func saveCustomBehaviour(_ record: CustomBehaviourRecord) -> GooseWrite? {
        guard !isFixtureLaunch else { return nil }
        return journal.applyJournalBehaviour(.addCustom(record), dayIso: today.description, source: mode)
    }
    @discardableResult
    func commitPendingDose(_ commit: PendingDoseCommit, source: GooseDataMode, past: GoosePastInstant? = nil,
                           allowsToday: Bool = false) -> GooseWrite? {
        journal.commitPendingDose(commit, source: source, past: past, allowsToday: allowsToday)
    }
    @discardableResult
    func updateDose(_ record: GooseDoseRecord, note: String? = nil, presentKeys: Set<String>? = nil,
                    source: GooseDataMode) -> GooseWrite? {
        journal.updateDose(record, note: note, presentKeys: presentKeys, source: source)
    }
    @discardableResult
    func deleteDose(id: String, label: String = "Dose", source: GooseDataMode) -> GooseWrite? {
        journal.deleteDose(id: id, label: label, source: source)
    }
    /// What the core says about the vial being typed on the form.
    func readVialDraft(_ draft: VialDraft) async throws -> VialDraftAnswer { try await sources.readVialDraft(draft) }
    /// How every program stands, for the Programs page, a program's own page and the program form.
    func readProgramOverview() async throws -> [ProgramOverview] { try await sources.readProgramOverview() }
    /// Ends a program now: no dose of it after now, and what it has done is kept.
    @discardableResult
    func endProgram(of record: GooseScheduleRecord, source: GooseDataMode) -> GooseWrite? {
        journal.endProgram(of: record, source: source)
    }
    @discardableResult
    func saveVial(_ draft: VialDraft, expectedRevision: UInt64? = nil) -> GooseWrite? { journal.saveVial(draft, expectedRevision: expectedRevision) }
    @discardableResult
    func reconstituteVial(_ input: ReconstituteVialInput) -> GooseWrite? {
        journal.reconstituteVial(input)
    }
    @discardableResult
    func commitPendingStack(_ commits: [PendingDoseCommit], stackName: String?, source: GooseDataMode,
                            past: GoosePastInstant? = nil, allowsToday: Bool = false) -> GooseWrite? {
        journal.commitPendingStack(commits, stackName: stackName, source: source, past: past, allowsToday: allowsToday)
    }
    @discardableResult
    func editFoodMeal(_ entry: GooseFoodEntry, expectedRevision: Int64, source: GooseDataMode) -> GooseWrite? {
        guard !isFixtureLaunch else { return nil }
        return journal.editFoodMeal(entry, expectedRevision: expectedRevision, source: source)
    }
    @discardableResult
    func updateFoodMeal(_ entry: GooseFoodEntry, source: GooseDataMode) -> GooseWrite? {
        guard !isFixtureLaunch else { return nil }
        return journal.editFoodMeal(entry, expectedRevision: nil, source: source)
    }
    func canUndoMealDelete(source: GooseDataMode) async -> Bool {
        guard !isFixtureLaunch else { return false }
        return await journal.mealDeleteHasUndo(source: source)
    }
    func mealDeleteHasUndo(source: GooseDataMode) async -> Bool {
        await canUndoMealDelete(source: source)
    }
    @discardableResult
    func deleteFoodMeal(id: String, source: GooseDataMode) -> GooseWrite? {
        guard !isFixtureLaunch else { return nil }
        return journal.deleteFoodMeal(id: id, source: source)
    }
    @discardableResult
    func saveFoodRecipe(mealId: String, entryIds: [String]? = nil, expectedRevision: Int64? = nil, source: GooseDataMode) -> GooseWrite? {
        guard !isFixtureLaunch else { return nil }
        return journal.saveFoodRecipe(mealId: mealId, entryIds: entryIds, expectedRevision: expectedRevision, source: source)
    }
    @discardableResult
    func saveFoodRecipe(from entry: GooseFoodEntry, source: GooseDataMode) -> GooseWrite? {
        saveFoodRecipe(mealId: entry.id, expectedRevision: nil, source: source)
    }
    @discardableResult
    func logNap(startTs: Int, endTs: Int, source: GooseDataMode) -> GooseWrite? {
        journal.logNap(startTs: startTs, endTs: endTs, source: source)
    }
    /// `startTs` is not read, here and in `editSleepStages`: the core names the night. The night's page still passes it.
    @discardableResult
    func undoSleepEdit(night: NightRef?, startTs _: Int, source: GooseDataMode) -> GooseWrite? {
        journal.undoSleepEdit(night: night, source: source)
    }
    /// These four act at once. Their receipt offers the Undo, and `undoable` has it for 15 minutes.
    func deleteNight(_ night: NightRef, source: GooseDataMode) -> GooseWrite? { journal.deleteNight(night, source: source) }
    func deleteWorkout(_ key: WorkoutKey, source: GooseDataMode) -> GooseWrite? { journal.deleteWorkout(key, source: source) }
    func deleteRecording(id: String, source: GooseDataMode) -> GooseWrite? { journal.deleteRecording(id: id, source: source) }
    func deleteOwnFood(id: String, source: GooseDataMode) -> GooseWrite? { journal.deleteOwnFood(id: id, source: source) }
    func sleepEditor(_ target: SleepEditTarget, draft: SleepEditIntent) async throws -> (SleepEditorRead, UInt64) {
        guard !isSwitchingSample, mode == target.source, sources.modeGeneration == target.session,
              store.id == target.storeId else { throw SleepWriteRefusal.sleepChanged }
        let result = try await store.readSleepEditor(target.ref, draft: draft, zone: target.zone.identifier)
        guard !isSwitchingSample, sources.modeGeneration == target.session, store.id == target.storeId else {
            throw SleepWriteRefusal.sleepChanged
        }
        return result
    }

    func commitSleep(_ target: SleepEditTarget, intent: SleepEditIntent, generation: UInt64, actionId: String) -> GooseWrite? {
        journal.commitSleep(target, intent: intent, generation: generation, actionId: actionId)
    }

    func editSleepStages(night: NightRef?, startTs _: Int, stages: [StageSegment], source: GooseDataMode) -> GooseWrite? {
        journal.editSleepStages(night: night, stages: stages, source: source)
    }
    func isPresent(_ bundle: GooseSnapshotBundle?) -> Bool { snapshots.isPresent(bundle) }
    func write(source: GooseDataMode, failure: String, _ work: @escaping @MainActor (GooseStoreCoordinator, GooseDataMode) async throws -> GooseUndoReceipt?) -> GooseWrite? {
        journal.write(source: source, failure: failure, work)
    }
    func liveReceipts(at now: Date) -> [GooseUndoReceipt] { journal.liveReceipts(at: now) }
    func doseDetail(_ compoundId: String) -> GooseDoseDetail? { snapshots.doseDetail(compoundId) }
    func loadDoseDetail(_ compoundId: String) async { await snapshots.loadDoseDetail(compoundId) }

    func connectStrap(byUser: Bool = true) { sources.connectStrap(byUser: byUser) }
    func refreshHealthStatus() { sources.refreshHealthStatus() }
    func requestHealthAccess() async { await sources.requestHealthAccess() }
    func exportVault() async { await sources.exportVault() }
    func connectHealthSource() async -> GooseHealthLink.Connection? { await sources.connectHealthSource() }
    func connectStrapSource() { sources.connectStrapSource(strapControls: strapControls) }
    func importArchive(_ url: URL, replaceLocalData: Bool, expectedWriter: UInt64? = nil, paths: GooseArchiveRestore.Paths? = nil) async -> GooseArchiveImport {
        await sources.importArchive(url, replaceLocalData: replaceLocalData, expectedWriter: expectedWriter, paths: paths)
    }
    func stageBackup() async throws -> GooseBackupExport.Staged { try await sources.stageBackup() }
    func discardBackup(_ staged: GooseBackupExport.Staged) async { await sources.discardBackup(staged) }
    func compoundColor(_ id: String, _ theme: GooseSwiftUITheme) -> Color? { snapshots.compoundColor(id, theme) }

    // MARK: - Static Helpers

    /// Resolve launch overrides once, before opening either store.
    nonisolated static func hostClock(arguments: [String]) -> GooseClock {
        #if DEBUG
        let value = arguments.firstIndex(of: "-GOOSE_UITEST_NOW_EPOCH").flatMap {
            arguments.indices.contains($0 + 1) ? arguments[$0 + 1] : nil
        } ?? ProcessInfo.processInfo.environment["GOOSE_UITEST_NOW_EPOCH"]
        if let value, let epoch = TimeInterval(value), epoch.isFinite, epoch >= 0, epoch <= 253_402_300_799 {
            let instant = Date(timeIntervalSince1970: epoch)
            return .fixed(instant: instant, zone: GooseClock.defaultHostZone(at: instant))
        }
        #endif
        return .live()
    }

    func sessionSnapshot() -> GooseClock.Snapshot { sources.snapshot() }
    func sessionNow() -> Date { sessionSnapshot().instant }

    #if DEBUG
    nonisolated static func requestedLaunchRoute(from arguments: [String]) -> GooseRoute? {
        var raw: String?
        for flag in [openRouteLaunchArgument, "--goose-open-route"] {
            if let index = arguments.firstIndex(of: flag), arguments.indices.contains(index + 1) {
                raw = arguments[index + 1]
                break
            }
            if let inline = arguments.first(where: { $0.hasPrefix("\(flag)=") }) {
                raw = String(inline.dropFirst(flag.count + 1))
                break
            }
        }
        if raw == nil {
            raw = ProcessInfo.processInfo.environment["GOOSE_OPEN_ROUTE"]
        }
        guard let token = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !token.isEmpty else { return nil }
        switch token {
        case "live-workout", "liveWorkout", "live_workout", "strain.liveWorkout":
            return .liveWorkout
        case "strain", "strain-and-workouts", "strainAndWorkouts":
            return .strainAndWorkouts
        default:
            return nil
        }
    }
    #endif
    nonisolated static func healthStatusReader(arguments: [String]) -> @Sendable () async -> HealthAccess.Status { GooseSourcesController.healthStatusReader(arguments: arguments) }
    nonisolated static func followToday(selected: PkLocalDate, oldToday: PkLocalDate, newToday: PkLocalDate) -> PkLocalDate { GooseSnapshotStore.followToday(selected: selected, oldToday: oldToday, newToday: newToday) }
    nonisolated static func dayDetailKey(_ mode: GooseDataMode, _ dayIso: String, _ compoundId: String) -> String { GooseSnapshotStore.dayDetailKey(mode, dayIso, compoundId) }
    nonisolated static func pastSuffix(_ past: GoosePastInstant?) -> String { GooseJournalController.pastSuffix(past) }
    nonisolated static func caffeineDose(for entry: GooseFoodEntry, mg: Double?) -> GooseDoseRecord? { GooseJournalController.caffeineDose(for: entry, mg: mg) }
    nonisolated static func reason(_ error: Error) -> String { GooseJournalController.reason(error) }
    nonisolated static func importWords(_ receipt: GooseStoreCoordinator.ImportReceipt) -> String { GooseSourcesController.importWords(receipt) }
    nonisolated static func compoundName(_ id: String) -> String { GooseSnapshotStore.compoundName(id) }
    nonisolated static func unbrokenName(_ id: String) -> String { GooseSnapshotStore.unbrokenName(id) }
    nonisolated static func compoundShortName(_ id: String) -> String { GooseSnapshotStore.compoundShortName(id) }
}
