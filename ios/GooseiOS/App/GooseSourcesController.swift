import Foundation
import GooseAppState
import GooseBiohack
import Observation
import StrandAnalytics
import StrandCore
import SwiftUI
import UIKit
import WhoopStore

/// A live launch waits for the native stores even after Setup. A lock or hold takes
/// precedence over the terms prompt, and only current consent admits the live shell.
enum GooseArrival: Equatable, Sendable {
    case loading
    case setup
    case locked
    /// The dose journal does not open. Its card has the ways out.
    case journalShut(JournalHold)
    case shell

    static func resolve(demoForcedByLaunch: Bool, onboardingCompleted: Bool, sampleActive: Bool,
                        consentAccepted: Bool, presence: GooseStoreCoordinator.StoreReadStatus?) -> GooseArrival {
        if demoForcedByLaunch || sampleActive { return .shell }
        switch presence {
        case .journalShut(let hold): return .journalShut(hold)
        case .lockedOrUnavailable: return .locked
        case nil: return .loading
        case .empty: return consentAccepted && onboardingCompleted ? .shell : .setup
        case .available: return consentAccepted ? .shell : .setup
        }
    }
}

/// `@Observable` controller owning data sources (WHOOP strap link, Apple Health status/requests,
/// backup/archive export & import), live vs sample mode transitions, analysis scoring, and data presence probes.
///
/// **Sample data.** The pages show one pair of stores at a time (`store`): the user's (`liveStore`), or the sample person's
/// (`GooseSampleSession`). They run the same code over both. This controller alone knows which it is, and the only ones that ask
/// (`inSample`, in `GooseInSample.swift`) are the strap's mark and whatever leaves the app: the strap, Apple Health, the widget and
/// the Live Activity, imports and backups, the lookup online. Those always use `liveStore`, by name. The strap goes on writing to it
/// while the sample shows.
@MainActor
@Observable
final class GooseSourcesController {
    struct SampleRefusal: Error {}

    /// `.demo` while sample data shows, and on a golden-fixture launch.
    private(set) var mode: GooseDataMode
    private(set) var liveSourceGeneration: UInt64 = 0
    @ObservationIgnored private(set) var modeGeneration: UInt64 = 0
    private var sampleTransition: Task<Void, Never>?

    /// The user's own stores, whatever shows.
    @ObservationIgnored let liveStore: GooseStoreCoordinator
    private(set) var sample: GooseSampleSession?
    /// Sample data was asked for and did not open. The root view says so.
    private(set) var sampleProblem: String?
    @ObservationIgnored private let nobodys = GooseStoreCoordinator.inert
    /// The stores the pages read and write. In between, and on a fixture launch, there are none: never the user's by default.
    var store: GooseStoreCoordinator {
        if isSwitchingSample { return nobodys }
        return mode == .live ? liveStore : sample?.store ?? nobodys
    }
    @ObservationIgnored private let sampleRoot: URL
    /// The clock the app was started with, for the user's data and for the sample.
    @ObservationIgnored private let capture: () -> GooseClock.Snapshot
    @ObservationIgnored private let sampleNow: () -> Date

    /// Capture the active store revision on the same actor as mode changes.
    func snapshot() -> GooseClock.Snapshot {
        let time = capture()
        let sampleMode = mode == .demo || fixtureLaunch
        return GooseClock.Snapshot(instant: time.instant, zone: time.zone,
                                   source: sampleMode && !fixtureLaunch ? .sample : time.source,
                                   sessionRevision: store.revisions.revision,
                                   mode: sampleMode ? .sample : .live)
    }
    /// The import that runs. Its last steps belong to the user's own data, so sample data waits for them.
    @ObservationIgnored private var importing: Task<GooseArchiveImport, Never>?

    private(set) var strap: GooseStrapLink?
    private(set) var healthStatus: HealthAccess.Status?
    private(set) var healthConnection: GooseHealthLink.Connection?
    var healthNeedsFileImport: Bool { healthConnection == .importFile }
    var healthStatusLabel: String { healthNeedsFileImport ? "Import Apple Health file" : healthStatus?.label ?? "Checking" }
    private(set) var vaultStatus: String?

    /// The scoring of the user's own stores. It is asked for nothing while sample data shows.
    @ObservationIgnored let ownAnalysis: GooseAnalysisRunner
    /// The scoring of the stores that show.
    var analysis: GooseAnalysisRunner { sample?.scoring ?? ownAnalysis }
    var isScoring: Bool { analysis.isScoring }
    var scoringProgress: Double? { analysis.progress }

    private(set) var localDataStatus: GooseStoreCoordinator.StoreReadStatus?
    var hasAnyLocalData: Bool? {
        switch localDataStatus {
        case .available(let hasData): hasData
        case .empty: false
        default: nil
        }
    }

    @ObservationIgnored private(set) var launchSweep: Task<Void, Never>?
    @ObservationIgnored private(set) var healthTask: Task<Void, Never>?
    @ObservationIgnored private var dataPresenceTask: Task<Void, Never>?
    @ObservationIgnored private var presenceSerial: UInt64 = 0
    @ObservationIgnored private var deferredScoring: Task<Void, Never>?
    @ObservationIgnored let widgetSession: GooseWidgetSession
    @ObservationIgnored private var started = false
    @ObservationIgnored private var activated = false
    @ObservationIgnored private var optionalStarted = false
    @ObservationIgnored private let archivePaths: GooseArchiveRestore.Paths?
    @ObservationIgnored private let backupStagingRoot: URL
    @ObservationIgnored private let healthLink: GooseHealthLink?
    @ObservationIgnored private let mockHealthRequest: Bool
    @ObservationIgnored private let readHealthStatus: @Sendable () async -> HealthAccess.Status
    @ObservationIgnored private let requestHealthStatus: @Sendable () async -> HealthAccess.Status
    @ObservationIgnored private var healthGeneration: UInt64 = 0
    @ObservationIgnored private var healthReadAgain = false
    @ObservationIgnored private var healthRequestGeneration: UInt64 = 0

    // Weakly wired dependencies owned elsewhere in GooseAppModel
    @ObservationIgnored var prefsStore: GoosePrefsStore
    @ObservationIgnored weak var snapshots: GooseSnapshotStore?
    @ObservationIgnored weak var journal: GooseJournalController?
    /// Every heart rate that arrives from the strap, for the user's running workout, also while sample data shows.
    @ObservationIgnored var onLiveReading: (LiveReading) -> Void = { _ in }
    /// Whether the scene is in front when `start()` runs. A scene that connects in the background (no phase change
    /// follows until the owner opens the app) starts the snapshot store's rebuild gate away from the foreground.
    @ObservationIgnored var sceneIsInFrontAtStart: @MainActor () -> Bool = {
        UIApplication.shared.applicationState != .background
    }

    var isSwitchingSample: Bool { sampleTransition != nil }
    /// A golden-fixture launch renders one frozen bundle (`.demo`) with no store behind it: it is pinned to that bundle, so it
    /// never enters, leaves or switches a sample.
    @ObservationIgnored let fixtureLaunch: Bool
    /// A gate's launch over stores it has just filled (`GooseThreePatientBoot`). It shows them as the user's, and has no strap.
    @ObservationIgnored private let seededLaunch: Bool
    /// Whose files the user's own pages keep (`GooseInSample.folder`): the app's folder, or a seeded launch's.
    @ObservationIgnored private let ownFiles: GooseInSample.Files
    init(arguments: [String], store: GooseStoreCoordinator, prefsStore: GoosePrefsStore,
         readHealth: (@Sendable () async -> HealthAccess.Status)?,
         requestHealth: (@Sendable () async -> HealthAccess.Status)?,
         healthLink: GooseHealthLink?, analysis: GooseAnalysisRunner?,
         archivePaths: GooseArchiveRestore.Paths?,
         backupStagingRoot: URL, fixtureLaunch: Bool = false, seededLaunch: Bool = false,
         ownFiles: GooseInSample.Files = .users, sampleRoot: URL = GooseSampleSession.root,
         capture: @escaping () -> GooseClock.Snapshot, sampleNow: @escaping () -> Date) {
        liveStore = store
        self.fixtureLaunch = fixtureLaunch
        self.seededLaunch = seededLaunch
        self.ownFiles = ownFiles
        GooseInSample.files = ownFiles
        GooseBleSafetyGates.setSampleMode(!fixtureLaunch && (prefsStore.demoForcedByLaunch || prefsStore.prefs.demoMode))
        self.prefsStore = prefsStore
        self.sampleRoot = sampleRoot
        self.capture = capture
        self.sampleNow = sampleNow
        let paths = archivePaths ?? Self.launchArchivePaths(store)
        self.archivePaths = paths
        let directory = paths?.journal.deletingLastPathComponent() ??
            (store.defaultJournal && !fixtureLaunch ? WidgetSnapshot.sharedContainer() : nil)
        widgetSession = GooseWidgetSession(defaults: prefsStore.defaults, directory: fixtureLaunch ? nil : directory)
        self.backupStagingRoot = backupStagingRoot
        readHealthStatus = readHealth ?? Self.healthStatusReader(arguments: arguments)
        requestHealthStatus = requestHealth ?? { await HealthAccess.request() }
        mockHealthRequest = requestHealth != nil
        #if DEBUG
        let usingStatusProbe = arguments.contains(GooseUITestHealthGate.argument)
        #else
        let usingStatusProbe = false
        #endif
        let resolvedHealthLink = healthLink ?? (readHealth == nil && requestHealth == nil && !usingStatusProbe
            ? GooseHealthLink(store: store, defaults: prefsStore.defaults) : nil)
        self.healthLink = resolvedHealthLink
        let resolvedAnalysis = analysis ?? Self.launchAnalysis(store, pages: prefsStore.pageSettings,
                                                                defaults: prefsStore.defaults, capture: capture)
        ownAnalysis = resolvedAnalysis
        // A fixture bundle is `.demo`, so a fixture launch is in sample mode from the first frame. There is no store behind it, so
        // nothing a screen does can open a database or replace the fixture with other data.
        mode = fixtureLaunch || prefsStore.demoForcedByLaunch ? .demo : .live
        resolvedAnalysis.onScoreCommitted = { [weak resolvedHealthLink] in resolvedHealthLink?.scoresCommitted() }
        resolvedHealthLink?.onSyncCommitted = { [weak self] in self?.requestDirtyScores(for: .healthSync) }
        if prefsStore.demoForcedByLaunch, !fixtureLaunch { changeSampleMode() }
    }

    func arrival(onboardingCompleted: Bool) -> GooseArrival {
        GooseArrival.resolve(demoForcedByLaunch: prefsStore.demoForcedByLaunch, onboardingCompleted: onboardingCompleted,
                             sampleActive: inSample, consentAccepted: prefsStore.consentAccepted, presence: localDataStatus)
    }

    var safeMode: Bool { !seededLaunch && prefsStore.pageSettings.bool(forKey: SafeModeDiagnosticsStore.safeModeKey) }

    var permitsPageReads: Bool {
        guard !isSwitchingSample else { return false }
        if seededLaunch || sample != nil { return true }
        if !started {
            switch localDataStatus {
            case .lockedOrUnavailable, .journalShut: return false
            default: return liveStore.admission.acceptsLiveWork
            }
        }
        return !inSample && liveStore.admission.acceptsLiveWork &&
            arrival(onboardingCompleted: prefsStore.onboardingCompleted) == .shell
    }

    var optionalLiveWorkAllowed: Bool {
        !isSwitchingSample && !inSample && !safeMode && liveStore.admission.acceptsLiveWork &&
            (seededLaunch || arrival(onboardingCompleted: prefsStore.onboardingCompleted) == .shell)
    }

    var permitsPublication: Bool { (!started && permitsPageReads && !safeMode) || optionalLiveWorkAllowed }

    func start() async {
        guard !started else { return }
        started = true
        GooseSampleSession.removeLeftOvers(in: sampleRoot)
        seedSceneActivity()
        refreshDataPresence()
        sweepBackupStaging()
        activateIfReady()
        await snapshots?.loadAtlases()
    }

    /// Presence is learned asynchronously, also after a lock retry or the journal's own way out.
    func activateIfReady() {
        guard started, permitsPageReads else { return }
        if !activated {
            activated = true
            snapshots?.observeStoreCommits()
            snapshots?.refresh()
        }
        guard optionalLiveWorkAllowed, !optionalStarted else { return }
        optionalStarted = true
        snapshots?.observeWidgetWrites()
        healthLink?.setIntakePaused(false)
        refreshHealthStatus()
        requestDirtyScores(for: .launch)
        if let journal {
            let store = liveStore
            Task {
                guard optionalLiveWorkAllowed else { return }
                await journal.finishMealDoses(in: store)
            }
        }
        connectKnownStrap()
    }

    /// A strap that was paired earlier, unless the user tapped Disconnect.
    private func connectKnownStrap() {
        if optionalLiveWorkAllowed, strap == nil, GooseStrapLink.reconnects, mode == .live { connectStrap(byUser: false) }
    }

    /// Tells the snapshot store where the scene really is before it observes commits: `.inactive` (a foreground launch
    /// still settling) counts as in front, only `.background` holds commits back.
    func seedSceneActivity() {
        let inFront = sceneIsInFrontAtStart()
        // A scoring pass holds writer admission. Background rests while the editor is
        // on screen would also put a submitted program or dose to sleep behind it.
        CoreAnalysis.Background.setPacing(background: !inFront)
        snapshots?.sceneActivityChanged(isActive: inFront)
    }

    func enterSample() {
        guard !fixtureLaunch else { return }
        if prefsStore.demoForcedByLaunch {
            if sample == nil { changeSampleMode() }  // it did not open at the launch
        } else if !prefsStore.prefs.demoMode {
            prefsStore.prefs.demoMode = true
        }
    }

    func exitSample() {
        guard !fixtureLaunch, !prefsStore.demoForcedByLaunch, prefsStore.prefs.demoMode else { return }
        prefsStore.prefs.demoMode = false
    }

    func awaitModeSwitch() async {
        while let task = sampleTransition { await task.value }
    }

    private var wanted: GooseDataMode { prefsStore.demoForcedByLaunch || prefsStore.prefs.demoMode ? .demo : .live }

    /// Shows what was asked for last: the user's own data, or a sample filled for today. No page stands meanwhile (`GooseApp`), so
    /// no form, no draft and no way back goes from one to the other.
    func changeSampleMode() {
        guard !fixtureLaunch, sampleTransition == nil else { return }
        sampleProblem = nil
        if wanted == .demo { liveSourceGeneration &+= 1 }
        healthLink?.setIntakePaused(true)
        snapshots?.cancelInFlightForModeSwitch()
        GooseInSample.files = .nobodys
        GooseBleSafetyGates.setSampleMode(true)
        if wanted == .demo { strap?.pauseSourceIntake() }
        sampleTransition = Task {
            _ = await importing?.value
            await journal?.awaitInFlightWrite()
            activated = false
            optionalStarted = false
            if wanted == .demo, mode == .live || sample == nil {
                do { try await widgetSession.transition(live: false, admission: liveStore.admission) }
                catch {
                    prefsStore.withdrawSample()
                    sampleProblem = "Couldn’t pause widget actions. Try again."
                    if mode == .demo { begin(.live) }
                }
            }
            repeat {
                // What was done in the sample goes first, also when another one is asked for at once.
                await leaveSample()
                if sampleProblem != nil { break }
                if wanted == .demo, await !openSample() { break }
            } while wanted != mode
            GooseInSample.files = sample.map { .folder($0.folder) } ?? ownFiles
            let settledInSample = sample != nil || wanted == .demo
            GooseBleSafetyGates.setSampleMode(settledInSample)
            if !settledInSample { strap?.resumeSourceIntake() }
            sampleTransition = nil
            if mode == .live {
                localDataStatus = nil
                await reloadDataPresence()
                if optionalLiveWorkAllowed { healthLink?.scoresCommitted() }
            }
            if sample != nil || (!started && permitsPageReads) {
                activated = true
                snapshots?.observeStoreCommits()
                snapshots?.refresh()
                requestDirtyScores(for: .sourceChanged)
            }
        }
    }

    /// False when it did not open. The user's own data shows again then, and `sampleProblem` has the words.
    private func openSample() async -> Bool {
        do {
            let next = try await GooseSampleSession.open(now: sampleNow, display: prefsStore.prefs, in: sampleRoot)
            prefsStore.showSample(next.settings)
            sample = next
            begin(.demo)
            return true
        } catch {
            let ns = error as NSError
            GooseHost.diagnostic("sample data did not open: "
                + ((error as? GooseSampleError)?.description ?? "\(type(of: error)) \(ns.domain) \(ns.code)"))
            sampleProblem = GooseSampleWords.why(error)
            prefsStore.withdrawSample()
            // A launch that asked for the sample stands on it from its first frame. "Go to your data" is true for that one too.
            if mode == .demo { begin(.live) }
            return false
        }
    }

    /// Everything that was done in the sample is gone when this returns.
    private func leaveSample() async {
        guard let leaving = sample else { return }
        sample = nil
        prefsStore.showOwn()
        begin(.live)
        await leaving.close()
    }

    /// Nothing that was read, offered or asked for over the other data stays.
    private func begin(_ next: GooseDataMode) {
        modeGeneration &+= 1
        healthGeneration &+= 1
        healthReadAgain = false
        dataPresenceTask?.cancel()
        dataPresenceTask = nil
        deferredScoring?.cancel()
        deferredScoring = nil
        snapshots?.forgetBundles()
        journal?.clearDemoState()
        mode = next
    }

    /// The sample is filled for one day. On the next one it is filled again, and what was logged in it is gone. True when that
    /// begins now.
    func refillSample() -> Bool {
        guard let sample, sampleTransition == nil, sample.day.description != capture().logicalDayKey else { return false }
        changeSampleMode()
        return true
    }

    /// The user has read why sample data did not open.
    func dismissSampleProblem() { sampleProblem = nil }

    func refreshDataPresence(force: Bool = false) {
        guard mode == .live, !isSwitchingSample, liveStore.admission.acceptsLiveWork else { return }
        if force {
            dataPresenceTask?.cancel()
            dataPresenceTask = nil
        }
        guard dataPresenceTask == nil || dataPresenceTask?.isCancelled == true else { return }
        presenceSerial &+= 1
        let serial = presenceSerial
        let generation = liveStore.admission.generation
        let source = modeGeneration
        dataPresenceTask = Task {
            defer { if serial == presenceSerial, source == modeGeneration { dataPresenceTask = nil } }
            guard !inSample, liveStore.admission.isCurrent(generation) else { return }
            let status = await liveStore.resolvedLiveDataPresence()
            guard !Task.isCancelled, serial == presenceSerial, mode == .live, !inSample,
                  source == modeGeneration, liveStore.admission.isCurrent(generation) else { return }
            switch status {
            case .available, .empty:
                if widgetSession.prefs.liveGeneration == nil || !widgetSession.prefs.nativeAvailable {
                    do { try await widgetSession.transition(live: true, admission: liveStore.admission, expected: generation) }
                    catch GooseWriterAdmission.Refusal.stale {
                        if serial == presenceSerial, source == modeGeneration, !inSample,
                           liveStore.admission.isCurrent(generation) { learn(.lockedOrUnavailable("Widget actions unavailable")) }
                        return
                    } catch {
                        // A paused marker or missing grant remains retryable on the next presence check.
                    }
                }
            case .lockedOrUnavailable, .journalShut:
                widgetSession.revokeNativeAccess()
            }
            guard !Task.isCancelled, serial == presenceSerial, source == modeGeneration, !inSample,
                  liveStore.admission.isCurrent(generation) else { return }
            learn(status)
        }
    }

    private func learn(_ status: GooseStoreCoordinator.StoreReadStatus) {
        let before = localDataStatus
        localDataStatus = status
        if !canConnectHealth { healthLink?.setIntakePaused(true) }
        if !permitsPageReads {
            activated = false
            optionalStarted = false
            snapshots?.cancelInFlightForModeSwitch()
        }
        activateIfReady()
        guard case .journalShut = before else { return }
        if case .journalShut = status { return }
        GooseStoreRevisions.shared.committed()  // the pages and the widget read the journal again
    }

    /// One step on a way out of a dose journal that does not open.
    func wayOut(_ step: JournalStep) async -> JournalOutcome {
        guard !inSample else { return .said(GooseFormatter.stepDidNotWork, isProblem: true) }
        let outcome = await GooseWidgetSession.$replacement.withValue(widgetSession) {
            await liveStore.wayOut(step, paths: archivePaths, onReplacement: { self.didReplaceStores() })
        }
        switch outcome {
        case .opened: await reloadDataPresence()
        case .stillShut(let hold):
            widgetSession.revokeNativeAccess()
            learn(.journalShut(hold))
        case .restored: snapshots?.refresh()
        case .toSave, .offer, .said: break
        }
        return outcome
    }

    func reloadDataPresence() async {
        refreshDataPresence(force: true)
        await settlePresence()
    }

    func settlePresence() async {
        while let task = dataPresenceTask {
            await task.value
            if task == dataPresenceTask { dataPresenceTask = nil }
        }
    }

    private func sweepBackupStaging() {
        guard launchSweep == nil, !inSample else { return }
        let store = liveStore, root = backupStagingRoot
        launchSweep = Task { await store.sweepBackupStaging(root: root) }
    }

    /// Asks for a scoring of the stores that show, when `trigger` is one that starts scoring (`GooseScoringTrigger`). The user's
    /// stores wait until sample data is left, which asks again. Never while the strap is still offloading: the batch's end asks
    /// again.
    func requestDirtyScores(for trigger: GooseScoringTrigger) {
        guard trigger.startsScoring, canScore else { return }
        // These bring data to the user's stores alone.
        if sample != nil, trigger == .strapHistoryBatch || trigger == .healthSync { return }
        if let snapshots, snapshots.isRefreshInFlight, let refreshTask = snapshots.currentRefreshTask {
            guard deferredScoring == nil else { return }
            let generation = modeGeneration
            deferredScoring = Task {
                await refreshTask.value
                guard !Task.isCancelled, generation == modeGeneration else { return }
                deferredScoring = nil
                guard canScore else { return }
                score()
            }
            return
        }
        score()
    }

    private var canScore: Bool {
        guard !isSwitchingSample else { return false }
        return sample != nil || (mode == .live && (!started || optionalLiveWorkAllowed) && strap?.live.backfilling != true)
    }

    private func score() {
        guard let sample else { return ownAnalysis.request() }
        Task {
            // A pass over the user's stores that had begun goes on to its end, and the sample's waits for it.
            await ownAnalysis.settle()
            guard self.sample === sample else { return }
            sample.score()
        }
    }

    /// A tap on Connect, or the app itself when `GooseStrapLink.reconnects`.
    func connectStrap(byUser: Bool = true) {
        guard let strap = strapLink() else { return }
        BleCentralSession.disconnectedByUser = false
        strap.connect(byUser: byUser)
    }

    /// What a page needs before it can look for a strap or connect one. Making it is what asks for Bluetooth. None in the sample.
    func strapLink() -> GooseStrapLink? {
        guard !inSample, !seededLaunch else { return nil }
        if strap == nil {
            strap = GooseStrapLink(onSync: { [weak self] in
                Task { self?.requestDirtyScores(for: .strapHistoryBatch) }
            }, onCardiac: { [weak self] bpm, wear in
                guard let self, !self.inSample else { return }
                self.snapshots?.twin.cardiacSample(bpm, wear: wear)
            }, onReading: { [weak self] reading in
                self?.onLiveReading(reading)
            })
        }
        return strap
    }

    func refreshHealthStatus() {
        // With no link there is only a test's own answer to read.
        guard !inSample || (healthLink == nil && !isSwitchingSample) else { return }
        guard healthLink == nil || optionalLiveWorkAllowed else { return }
        healthGeneration &+= 1
        guard healthTask == nil else { healthReadAgain = true; return }
        let read = readHealthStatus
        healthTask = Task {
            repeat {
                healthReadAgain = false
                let generation = healthGeneration
                let status = await read()
                guard generation == healthGeneration, mode == .live || healthLink == nil else { continue }
                healthStatus = status
                if let healthLink {
                    let connection = await healthLink.foreground()
                    guard generation == healthGeneration, mode == .live else { continue }
                    healthConnection = connection
                    if connection != .notRequested { healthStatus = connection.status }
                }
            } while healthReadAgain
            healthTask = nil
        }
    }

    // A consented tap can finish Setup on empty stores. Silent intake still requires the live shell.
    private var canConnectHealth: Bool {
        guard !inSample, !safeMode, prefsStore.consentAccepted, liveStore.admission.acceptsLiveWork else { return false }
        switch localDataStatus {
        case .empty, .available: return true
        case nil, .lockedOrUnavailable, .journalShut: return false
        }
    }

    func requestHealthAccess() async {
        guard !inSample || (mockHealthRequest && !isSwitchingSample) else { return }
        guard healthLink == nil || canConnectHealth else { return }
        let session = modeGeneration
        let writer = liveStore.admission.generation
        healthGeneration &+= 1
        let generation = healthGeneration
        healthRequestGeneration = generation
        healthLink?.setIntakePaused(false)
        defer {
            if generation == healthRequestGeneration, session == modeGeneration, !optionalLiveWorkAllowed {
                healthLink?.setIntakePaused(true)
            }
        }
        let connection = await healthLink?.connect()
        let status: HealthAccess.Status
        if let connection { status = connection.status }
        else { status = await requestHealthStatus() }
        guard mode == .live || mockHealthRequest, session == modeGeneration,
              healthLink == nil || (canConnectHealth && liveStore.admission.isCurrent(writer)) else { return }
        if generation == healthGeneration {
            healthConnection = connection
            healthStatus = status
            healthGeneration &+= 1
        } else if generation == healthRequestGeneration {
            refreshHealthStatus()
        }
    }

    nonisolated static func healthStatusReader(arguments: [String]) -> @Sendable () async -> HealthAccess.Status {
        #if DEBUG
        if arguments.contains(GooseUITestHealthGate.argument) {
            let gate = GooseUITestHealthGate()
            return { await gate.opened(); return await HealthAccess.currentStatus() }
        }
        #endif
        return { await HealthAccess.currentStatus() }
    }

    func exportVault() async {
        guard !inSample else { return }
        vaultStatus = "Exporting…"
        do {
            vaultStatus = try await liveStore.exportVault().said
        } catch {
            vaultStatus = "Vault unavailable on this install"
        }
    }

    func connectHealthSource() async -> GooseHealthLink.Connection? {
        guard canConnectHealth else { return nil }
        let session = modeGeneration
        let writer = liveStore.admission.generation
        await requestHealthAccess()
        guard canConnectHealth, session == modeGeneration, liveStore.admission.isCurrent(writer) else { return nil }
        if healthStatus == .available {
            prefsStore.completeOnboarding(inSample: inSample)
        }
        return healthConnection
    }

    func connectStrapSource(strapControls: Set<GooseStrapControl>) {
        guard strapControls.contains(.connect) else { return }
        connectStrap()
    }

    func importArchive(_ url: URL, replaceLocalData: Bool, expectedWriter: UInt64? = nil, paths: GooseArchiveRestore.Paths? = nil) async -> GooseArchiveImport {
        guard !inSample else { return .failed(.sample) }
        let writer = expectedWriter ?? liveStore.admission.generation
        let work = Task { await runImport(url, replaceLocalData: replaceLocalData, expectedWriter: writer, paths: paths ?? archivePaths) }
        importing = work
        defer { if importing == work { importing = nil } }
        return await work.value
    }

    private func didReplaceStores() {
        begin(.live)
        journal?.clearLiveReceipts()
        prefsStore.reloadLivePrefsFromDefaults()
        liveSourceGeneration &+= 1
    }

    private func runImport(_ url: URL, replaceLocalData: Bool, expectedWriter: UInt64, paths: GooseArchiveRestore.Paths?) async -> GooseArchiveImport {
        do {
            let receipt = try await GooseWidgetSession.$replacement.withValue(widgetSession) {
                try await liveStore.importFile(url, allowReplacement: replaceLocalData, expectedWriter: expectedWriter,
                    onReplacement: { [weak self] in self?.didReplaceStores() }, paths: paths)
            }
            // The data is in the user's own stores, also when sample data was asked for meanwhile: that waits for this.
            prefsStore.completeOnboarding(inSample: false)
            snapshots?.refresh()
            requestDirtyScores(for: .archiveImport)
            await reloadDataPresence()
            return .imported(Self.importWords(receipt))
        } catch GooseArchiveRestore.Failure.confirmReplacement(let withoutDoses) {
            return .needsConfirmation(withoutDoses: withoutDoses)
        } catch let failure as GooseArchiveRestore.Failure where failure.afterCommit {
            // The stores are already the replacement. Settings recovery owns its own retry.
            await reloadDataPresence()
            snapshots?.refresh()
            return .failed(GooseSourceFailure.report(failure, while: .importing))
        } catch {
            return .failed(GooseSourceFailure.report(error, while: .importing))
        }
    }

    nonisolated static let importRestored = "Backup restored"
    nonisolated static let importNothingNew = "Already imported · nothing new"
    nonisolated static let importRecords = "records imported"
    nonisolated static var importCopy: [String] { [importRestored, importNothingNew, importRecords] }

    nonisolated static func importWords(_ receipt: GooseStoreCoordinator.ImportReceipt) -> String {
        if case .vault(let summary) = receipt { return summary.said }
        guard case .imported(let summary, let changedRows) = receipt else { return importRestored }
        let done = changedRows == 0 ? importNothingNew : "\(GooseAccessibilityFormat.groupedInt(summary.recordCount)) \(importRecords)"
        // What was in the file and is not in the store, also when nothing else was new.
        return summary.leftOut.map { "\(done). \($0)" } ?? done
    }

    func stageBackup() async throws -> GooseBackupExport.Staged {
        guard !inSample else { throw SampleRefusal() }
        let info = Bundle.main.infoDictionary
        // The folder of the one whose stores these are, named before anything waits: what shows may change meanwhile.
        let reports: URL
        do { reports = try archivePaths?.bloodworkDirectory ?? GooseBloodworkVault.directory(of: ownFiles) }
        catch { throw GooseBackupExport.Failure.bloodworkUnreadable(error.localizedDescription) }
        return try await liveStore.stageBackup(now: capture().instant, appVersion: info?["CFBundleShortVersionString"] as? String ?? "0",
                                               appBuild: info?["CFBundleVersion"] as? String ?? "0", root: backupStagingRoot,
                                               defaults: prefsStore.defaults, bloodworkDirectory: reports)
    }

    /// The journals that Goose keeps beside the user's own, for the Backup page. A launch over stores of its own has none.
    func keptJournals() async -> KeptJournals? {
        guard !inSample, ownFiles == .users else { return nil }
        return await GooseStoreCoordinator.keptJournals(sample: capture())
    }

    /// The food behind a barcode that no list on this phone has. The one request the app makes over the network.
    func lookUpOnline(barcode: String) async -> FoodItem? {
        guard !inSample else { return nil }
        return try? await askOnline(barcode)
    }
    /// A test puts its own answer here.
    @ObservationIgnored var askOnline: @Sendable (String) async throws -> FoodItem? = {
        try await FoodOnline.product(barcode: $0, language: "en")
    }

    func discardBackup(_ staged: GooseBackupExport.Staged) async {
        await liveStore.discardBackup(staged)
    }

    /// The stores that show, for a page. A page names the ones it reads. It never asks whether they are the sample's.
    func readStrapStore<T: Sendable>(_ read: @escaping @Sendable (WhoopStore) async throws -> T) async throws -> T {
        try await whileItShows { try await $0.withStrapStore { whoop, _ in try await read(whoop) } }
    }

    func readJournal<T: Sendable>(_ read: @escaping @Sendable (SqliteBiohackStore) async throws -> T) async throws -> T {
        try await whileItShows { try await $0.withJournal { journal, _ in try await read(journal) } }
    }

    func readVialDraft(_ draft: VialDraft) async throws -> VialDraftAnswer { try await whileItShows { try await $0.vialDraft(draft) } }

    func readProgramOverview() async throws -> [ProgramOverview] { try await whileItShows { try await $0.programOverview() } }

    func readBedtime(on day: PkLocalDate) async throws -> GooseBedtime { try await whileItShows { try await $0.bedtime(on: day) } }

    func readBothStores<T: Sendable>(
        _ read: @escaping @Sendable (WhoopStore, SqliteBiohackStore) async throws -> T
    ) async throws -> T {
        try await whileItShows { try await $0.withBothStores { whoop, journal, _ in try await read(whoop, journal) } }
    }

    /// What a page saves by itself goes into the stores that show, one pair from its first read to its last write.
    func writeJournal<T: Sendable>(_ write: @escaping @Sendable (SqliteBiohackStore) async throws -> T) async throws -> T {
        try await whileItShows { try await $0.withJournal(.liveJournal) { journal, _ in try await write(journal) } }
    }

    func writeBothStores<T: Sendable>(
        _ write: @escaping @Sendable (WhoopStore, SqliteBiohackStore) async throws -> T
    ) async throws -> T {
        try await whileItShows { try await $0.withBothStores(.liveJournal) { whoop, journal, _ in try await write(whoop, journal) } }
    }

    /// An answer about data that no longer shows is refused: it came from stores that others took the place of.
    func whileItShows<T: Sendable>(_ read: (GooseStoreCoordinator) async throws -> T) async throws -> T {
        guard !isSwitchingSample, !fixtureLaunch else { throw GooseWriterAdmission.Refusal.stale }
        let generation = liveSourceGeneration, session = modeGeneration
        let result = try await read(store)
        guard !isSwitchingSample, generation == liveSourceGeneration, session == modeGeneration else {
            throw GooseWriterAdmission.Refusal.stale
        }
        return result
    }

    func scenePhaseChanged(_ phase: ScenePhase) {
        switch phase {
        case .background:
            CoreAnalysis.Background.setPacing(background: true)
            journal?.stopPhasePlayback()
            GooseStoreCoordinator.suspendForBackground()
        case .active:
            CoreAnalysis.Background.setPacing(background: false)
            GooseStoreCoordinator.resumeFromBackground()
            refreshDataPresence()
            guard permitsPageReads else { return }
            if !started {
                if snapshots?.checkCivilDayRollOnForeground() == true { snapshots?.refresh() }
                return
            }
            activateIfReady()
            if optionalLiveWorkAllowed {
                refreshHealthStatus()
                strap?.ble.refreshPersistedSyncHold()
            }
            if snapshots?.checkCivilDayRollOnForeground() == true { snapshots?.refresh() }
            requestDirtyScores(for: .foreground)
            snapshots?.checkLatestCommitOnForeground()
        default: break
        }
        // After the stores resume: a commit held back while away rebuilds the bundle once, now.
        snapshots?.sceneActivityChanged(isActive: phase == .active)
    }

    nonisolated static func makeStore(clock: GooseClock) -> GooseStoreCoordinator {
        #if DEBUG
        if let cold = GooseUITestColdStart.current { return cold.store }
        #endif
        return GooseStoreCoordinator(sessionClock: clock, chosenWakeMinute: { GooseWristAlarm.chosenWakeMinute() })
    }

    private static func launchAnalysis(_ store: GooseStoreCoordinator, pages: UserDefaults, defaults: UserDefaults,
                                       capture: @escaping () -> GooseClock.Snapshot) -> GooseAnalysisRunner {
        let body: @MainActor () -> BodyDetails = { GooseBody.entered([pages, defaults], sample: capture()) }
        #if DEBUG
        if let cold = GooseUITestColdStart.current, cold.store === store { return GooseAnalysisRunner(store: store, ledger: cold.ledger, body: body) }
        #endif
        return GooseAnalysisRunner(store: store, archives: RawHistoryArchives(root: RawHistoryArchives.appRoot), body: body)
    }

    private static func launchArchivePaths(_ store: GooseStoreCoordinator) -> GooseArchiveRestore.Paths? {
        #if DEBUG
        if let cold = GooseUITestColdStart.current, cold.store === store { return cold.archivePaths }
        #endif
        return nil
    }
}

extension GooseSourceServices {
    /// The live services behind Setup's and More's source rows and the backup export, set once at the app root.
    @MainActor
    static func live(_ model: GooseAppModel) -> GooseSourceServices {
        GooseSourceServices(connectHealth: { await model.connectHealthSource() },
                            connectStrap: { model.connectStrapSource() },
                            importArchive: { await model.importArchive($0, replaceLocalData: $1, expectedWriter: $2) },
                            writerAdmission: model.sources.liveStore.admission,
                            exportBackup: { try await model.stageBackup() },
                            discardBackup: { await model.discardBackup($0) },
                            startSample: { model.enterSample() },
                            liveSourcesAllowed: { !model.inSample },
                            liveSourceGeneration: { model.liveSourceGeneration })
    }
}

#if DEBUG
/// A Debug UI test's own cold install (`-GOOSE_UITEST_COLD_START <token>`): empty stores, their ledger and the settings
/// live under a temporary directory and a defaults suite named by the token.
struct GooseUITestColdStart {
    static let argument = "-GOOSE_UITEST_COLD_START"
    static let current = GooseUITestColdStart(arguments: CommandLine.arguments)

    let defaults: UserDefaults
    let store: GooseStoreCoordinator
    let ledger: GooseOffloadLedger
    let archivePaths: GooseArchiveRestore.Paths

    init?(arguments: [String], root: URL = FileManager.default.temporaryDirectory) {
        guard let index = arguments.firstIndex(of: Self.argument), arguments.indices.contains(index + 1) else { return nil }
        let token = arguments[index + 1].filter { $0.isLetter || $0.isNumber || $0 == "-" }
        guard !token.isEmpty, let defaults = UserDefaults(suiteName: "goose.uitest.cold.\(token)") else { return nil }
        let directory = root.appendingPathComponent("goose-uitest-cold-\(token)", isDirectory: true)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let core = directory.appendingPathComponent("whoop.sqlite")
        let journal = directory.appendingPathComponent(GooseStoreCoordinator.biohackFileName)
        let ledger = GooseOffloadLedger(file: { directory.appendingPathComponent("goose-offload-ledger.json") })
        self.defaults = defaults
        self.ledger = ledger
        archivePaths = GooseArchiveRestore.Paths(core: core, journal: journal)
        let clock = GooseAppModel.hostClock(arguments: arguments)
        store = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle(open: { try await WhoopStore(path: core.path, clockNowMs: { clock.nowMs() }) }),
            openBiohack: {
                try SqliteBiohackStore(path: journal.path, zone: .timeZone(.autoupdatingCurrent),
                                       clock: { clock.snapshot().epochSeconds },
                                       observesSuspensionNotifications: true)
            },
            offloadLedger: ledger, sessionClock: clock)
    }
}
#endif
