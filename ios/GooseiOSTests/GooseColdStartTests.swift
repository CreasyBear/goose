import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import GooseScreenInterfaces
import os
import SwiftUI
import Testing
import UIKit
import UniformTypeIdentifiers
import WhoopStore
@testable import GooseiOS

/// Where a launch lands (`GooseArrival`), Setup's four sources and Skip, the sample sandbox entered from Setup,
/// and the shared source flow behind Setup and More (Apple Health, the archive import with its replacement question,
/// the backup export and its staging). Every model here runs on scratch stores, a scratch ledger and its own defaults
/// suite; nothing touches the test host's live stores.
@MainActor
@Suite(.serialized)
struct GooseColdStartTests {
    typealias Scratch = GooseBackupExportTests.Scratch

    // MARK: Fixtures

    /// `UserDefaults` that records every write, so "wrote nothing" is a measurement and not an absence of evidence.
    /// One logical write can pass through more than one overload, so `writeCount` only ever compares for equality or
    /// growth; `keys(since:)` says what was written.
    private final class CountingDefaults: UserDefaults, @unchecked Sendable {
        private let written = OSAllocatedUnfairLock(initialState: [String]())
        var writeCount: Int { written.withLock { $0.count } }
        func keys(since mark: Int) -> Set<String> { written.withLock { Set($0.dropFirst(mark)) } }

        override func set(_ value: Any?, forKey key: String) {
            written.withLock { $0.append(key) }
            super.set(value, forKey: key)
        }

        override func set(_ value: Bool, forKey key: String) {
            written.withLock { $0.append(key) }
            super.set(value, forKey: key)
        }

        override func removeObject(forKey key: String) {
            written.withLock { $0.append(key) }
            super.removeObject(forKey: key)
        }
    }

    /// The one thing a live launch or a return to live data may save without being asked: the dose widget's snapshot
    /// of the live journal (and the salt it is keyed with).
    static let widgetKeys: Set<String> = [GooseDosePrefs.snapshotKey, GooseDosePrefs.tokenSaltKey]
    static let onboardingKey = "goose.onboardingCompleted"

    /// Counts what a Health link is asked for: `asks` is the system prompt path, `probes` the silent foreground read.
    /// `hold`, when set, keeps a request open until it returns, as the system's own sheet does.
    @MainActor
    private final class HealthSpy {
        var asks = 0
        var probes = 0
        var hydrations = 0
        var answer: GooseHealthLink.Connection
        var hold: (@MainActor () async -> Void)?

        init(_ answer: GooseHealthLink.Connection) { self.answer = answer }

        func link() -> GooseHealthLink {
            GooseHealthLink(authorize: {
                                self.asks += 1
                                let answer = self.answer
                                await self.hold?()
                                return answer
                            },
                            restore: { self.probes += 1; return .notRequested },
                            hydrate: { _, _ in self.hydrations += 1; return true })
        }
    }

    /// A door a test opens once: everything waiting at it goes through, and so does anything that arrives later.
    @MainActor
    private final class Gate {
        private var open = false
        private var waiting: [CheckedContinuation<Void, Never>] = []

        func wait() async {
            if open { return }
            await withCheckedContinuation { waiting.append($0) }
        }

        func release() {
            open = true
            waiting.forEach { $0.resume() }
            waiting = []
        }
    }

    /// A flag a `@Sendable` store opener can read.
    private final class Flag: @unchecked Sendable {
        private let lock = NSLock()
        private var value: Bool
        init(_ value: Bool) { self.value = value }
        var isSet: Bool { lock.withLock { value } }
        func set(_ next: Bool) { lock.withLock { value = next } }
    }

    @MainActor
    private struct Install {
        let scratch: Scratch
        let coordinator: GooseStoreCoordinator
        let defaults: CountingDefaults
        let suite: String
        let model: GooseAppModel

        var paths: GooseArchiveRestore.Paths {
            GooseArchiveRestore.Paths(core: URL(fileURLWithPath: scratch.corePath), journal: URL(fileURLWithPath: scratch.journalPath))
        }

        func remove() {
            defaults.removePersistentDomain(forName: suite)
        }
    }

    /// A fresh install on scratch stores. `locked`: while set, the journal refuses to open, as it does before first unlock.
    private func install(health: GooseHealthLink? = nil, locked: Flag? = nil, isolated: Bool = false,
                         seededFrom existing: (Scratch, CountingDefaults, String)? = nil,
                         stagingRoot: ((Scratch) -> URL)? = nil) throws -> Install {
        let scratch = try existing?.0 ?? Scratch()
        let suite = existing?.2 ?? "goose.tests.cold.\(UUID().uuidString)"
        let defaults = try existing?.1 ?? #require(CountingDefaults(suiteName: suite))
        let ledger = GooseOffloadLedger { scratch.root.appendingPathComponent("revision.json") }
        let coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: scratch.corePath) },
                                                openBiohack: {
                                                    if locked?.isSet == true { throw GooseStoreError.unavailable }
                                                    return try scratch.journal()
                                                }, offloadLedger: ledger, admission: isolated ? GooseWriterAdmission() : nil,
                                                revisions: isolated ? GooseStoreRevisions() : nil)
        let paths = GooseArchiveRestore.Paths(core: URL(fileURLWithPath: scratch.corePath), journal: URL(fileURLWithPath: scratch.journalPath))
        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, store: coordinator, readHealth: { .notRequested },
                                  healthLink: health, analysis: GooseAnalysisRunner(store: coordinator, ledger: ledger),
                                  archivePaths: paths, backupStagingRoot: stagingRoot?(scratch) ?? scratch.staging, ownPages: defaults,
                                  sampleRoot: scratch.root.appendingPathComponent("goose-sample", isDirectory: true))
        return Install(scratch: scratch, coordinator: coordinator, defaults: defaults, suite: suite, model: model)
    }

    /// What the live stores hold, read past the model: every dose and every meal.
    private func liveRows(_ coordinator: GooseStoreCoordinator) async throws -> (doses: [String], meals: [String]) {
        try await coordinator.withBothStores { core, journal, _ in
            (try await journal.listAllDoses().map(\.id), try await core.foodLogEntries(from: "0001-01-01", to: "9999-12-31").map(\.id))
        }
    }

    private func waitUntil(_ what: String, _ condition: () -> Bool) async {
        for _ in 0..<400 where !condition() { try? await Task.sleep(for: .milliseconds(5)) }
        #expect(condition(), "timed out: \(what)")
    }

    // MARK: 1. Cold start

    @Test func aFreshInstallLandsOnSetupAndAsksTheSystemForNothingBeforeATap() async throws {
        try #require(!GooseStrapLink.hasPairedStrap, "this simulator remembers a strap; a cold start cannot be tested on it")
        let spy = HealthSpy(.ready)
        let fresh = try install(health: spy.link())
        defer { fresh.remove() }
        let model = fresh.model, writes = fresh.defaults.writeCount
        // Before the stores answer the launch shows the void, never Setup.
        #expect(model.arrival == .loading)
        await model.start()
        await model.settlePresence()
        await model.settle()
        await model.healthTask?.value
        #expect(model.arrival == .setup && model.localDataStatus == .empty && !model.onboardingCompleted)

        // Setup is on screen. Its rows are built and its flow exists, and nothing has been asked of the system.
        let services = GooseSourceServices.live(model)
        let flow = GooseSourceFlow()
        let actions = flow.actions(services)
        #expect(GooseSourceKind.allCases.allSatisfy { actions[$0] != nil })
        #expect(spy.asks == 0, "Apple Health was asked before a tap")
        #expect(model.strap == nil, "the Bluetooth central was created before a tap")
        #expect(!flow.importerOpen && !flow.exporterOpen && flow.prompt == nil && flow.staged == nil, "Files opened before a tap")
        let launchKeys = fresh.defaults.keys(since: writes)
        #expect(launchKeys.isSubset(of: Self.widgetKeys), "the launch saved \(launchKeys.subtracting(Self.widgetKeys))")
        #expect(fresh.defaults.object(forKey: Self.onboardingKey) == nil)

        // Positive control: the same spies see the tap, so zero above is a measurement.
        model.acceptConsent()
        actions[.appleHealth]?()
        await flow.settle()
        #expect(spy.asks == 1 && flow.healthAsked && spy.hydrations == 1)
        actions[.archive]?()
        #expect(flow.importerOpen)
    }

    @Test func arrivalFollowsTheLaunchTheFlagTheSampleAndTheStores() {
        typealias Status = GooseStoreCoordinator.StoreReadStatus
        func arrival(forced: Bool = false, done: Bool = false, sample: Bool = false, consent: Bool = true, _ presence: Status?) -> GooseArrival {
            GooseArrival.resolve(demoForcedByLaunch: forced, onboardingCompleted: done, sampleActive: sample, consentAccepted: consent, presence: presence)
        }
        let locked = Status.lockedOrUnavailable("database is locked")
        #expect(arrival(nil) == .loading)
        #expect(arrival(.empty) == .setup)
        #expect(arrival(locked) == .locked)
        #expect(arrival(.available(hasData: true)) == .shell)
        let completed: [(Status?, GooseArrival)] = [(nil, .loading), (.empty, .shell),
            (locked, .locked), (.available(hasData: true), .shell), (.available(hasData: false), .shell)]
        for (presence, expected) in completed {
            #expect(arrival(forced: true, consent: false, presence) == .shell)
            #expect(arrival(done: true, presence) == expected)
            #expect(arrival(sample: true, consent: false, presence) == .shell)
            #expect(arrival(done: true, consent: false, presence) == (expected == .shell ? .setup : expected))
        }
        #expect(arrival(consent: false, .available(hasData: true)) == .setup)
        // A shut journal is asked about before Setup: whoever has an old one is past it.
        if let hold = BiohackStoreError.journalDamaged("").hold {
            for done in [false, true] {
                for consent in [false, true] {
                    #expect(arrival(done: done, consent: consent, .journalShut(hold)) == .journalShut(hold))
                }
            }
        }
        let setups = [nil, Status.empty, locked, .available(hasData: true), .available(hasData: false)].filter { arrival($0) == .setup }
        #expect(setups == [.empty])
        // Negative control: a rule that reads "no data" off the convenience flag treats a locked store and a pending
        // read as an empty install. The same table catches it.
        func careless(_ presence: Status?) -> GooseArrival {
            if case .available(true) = presence { return .shell }
            return .setup
        }
        #expect(careless(locked) == .setup && careless(nil) == .setup)
        #expect(careless(locked) != arrival(locked) && careless(nil) != arrival(nil))
    }

    @Test func expiredConsentAndSafeModeKeepOptionalWorkOff() async throws {
        let spy = HealthSpy(.ready)
        let fresh = try install()
        defer { fresh.remove() }
        fresh.defaults.set(true, forKey: Self.onboardingKey)
        fresh.defaults.set("expired", forKey: "goose.consentVersion")
        fresh.defaults.set(true, forKey: SafeModeDiagnosticsStore.safeModeKey)
        let next = try install(health: spy.link(), seededFrom: (fresh.scratch, fresh.defaults, fresh.suite))
        let model = next.model
        await model.start()
        await model.settlePresence()
        #expect(model.arrival == .setup && !model.consentAccepted)
        #expect(model.healthTask == nil && spy.probes == 0)
        model.acceptConsent()
        #expect(model.arrival == .shell && model.sources.safeMode)
        model.scenePhaseChanged(.active)
        await model.settlePresence()
        #expect(!model.sources.optionalLiveWorkAllowed && model.healthTask == nil && spy.probes == 0)
        #expect(model.launchSweep != nil && model.strap == nil)
        await model.settle()
    }

    @Test func staleRetryAndRestartCannotReplaceANativeHold() {
        for kind in [RecoveryKind.locked, .restart] {
            let offer = RecoverySnapshot(generation: 17, kind: kind)
            let read = GooseCore.recoveryState(offer)
            let current = RecoverySnapshot(generation: 17, kind: kind)
            let missing: RecoverySnapshot? = nil
            let stale = RecoverySnapshot(generation: 18, kind: kind)
            let busy = RecoverySnapshot(generation: 17, kind: kind, busy: true)
            let other = RecoverySnapshot(generation: 17, kind: kind == .locked ? .restart : .locked)
            let admitsCurrent = read.admits(current)
            let admitsMissing = read.admits(missing)
            let admitsStale = read.admits(stale)
            let admitsBusy = read.admits(busy)
            let admitsOther = read.admits(other)
            let busyOfferAdmits = GooseCore.recoveryState(busy).admits(current)
            #expect(read.canRetry == (kind == .locked))
            #expect(read.canRestart == (kind == .restart))
            #expect(admitsCurrent, "Current \(kind) offer")
            #expect(admitsMissing == false, "Missing \(kind) state")
            #expect(admitsStale == false, "Stale \(kind) offer against \(stale)")
            #expect(admitsBusy == false, "Busy \(kind) state")
            #expect(admitsOther == false, "\(kind) offer against \(other.kind)")
            #expect(busyOfferAdmits == false, "Busy \(kind) offer")
            for hold in [RecoveryKind.restoreHold, .journalHold] {
                let snapshot = RecoverySnapshot(generation: 17, kind: hold)
                let held = GooseCore.recoveryState(snapshot)
                let admitsHold = read.admits(snapshot)
                let holdAdmits = held.admits(snapshot)
                #expect(admitsHold == false, "\(kind) offer against \(hold)")
                #expect(held.nativeHold)
                #expect(holdAdmits == false, "Native \(hold) cannot be replaced by retry or restart")
            }
        }
    }

    @Test func nativeLinksSurviveTwoReopensAndNeverReplayOrWriteADose() async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let links = fresh.model.launchLinks
        for raw in ["goose://today?take=1", "goose://shortcut/dose#take", "goose://take", "other://today"] {
            links.accept(try #require(URL(string: raw)))
        }
        #expect(links.queue.isEmpty)
        for raw in ["goose://today", "goose://today", "goose://shortcut/dose"] {
            links.accept(try #require(URL(string: raw)))
        }
        #expect(fresh.model.arrival == .loading && links.queue == [.today, .dose])
        func gate(_ generation: UInt64 = 3, live: Bool = true, consent: Bool = true,
                  unlocked: Bool = true, free: Bool = true) -> GooseLaunchAdmission {
            .init(generation: generation, live: live, consent: consent, unlocked: unlocked, unobstructed: free)
        }
        let current = gate()
        for denied in [gate(live: false), gate(consent: false), gate(unlocked: false), gate(free: false)] {
            #expect(links.take(denied, current: denied) == nil)
        }
        #expect(links.take(current, current: gate(4)) == nil)
        let first = GooseLaunchLinks(defaults: fresh.defaults)
        #expect(first.take(current, current: current) == .today)
        let second = GooseLaunchLinks(defaults: fresh.defaults)
        #expect(second.take(current, current: current) == .dose)
        #expect(GooseLaunchLinks(defaults: fresh.defaults).take(current, current: current) == nil)
        let rows = try await liveRows(fresh.coordinator)
        #expect(rows.doses.isEmpty)
    }

    @Test func onlyAnInterruptedWidgetTransitionRotatesOnRelaunch() async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let widget = fresh.model.sources.widgetSession
        let marker = fresh.paths.journal.deletingLastPathComponent().appendingPathComponent(".goose-widget-generation")
        #expect(widget.prefs.liveGeneration == 0)
        try widget.invalidate(live: false)
        #expect(widget.prefs.liveGeneration == nil)
        await fresh.model.reloadDataPresence()
        let resumed = try #require(widget.prefs.liveGeneration)
        #expect(resumed > 0)
        let attributes = try marker.resourceValues(forKeys: [.isExcludedFromBackupKey])
        #expect(attributes.isExcludedFromBackup == true)
        let next = try install(seededFrom: (fresh.scratch, fresh.defaults, fresh.suite))
        await next.model.reloadDataPresence()
        #expect(next.model.sources.widgetSession.prefs.liveGeneration == resumed)
        try Data("corrupt".utf8).write(to: marker, options: .atomic)
        await next.model.reloadDataPresence()
        #expect(next.model.arrival == .locked)
        #expect(widget.prefs.liveGeneration == nil)
        let absent = GooseWidgetSession(defaults: fresh.defaults, directory: nil)
        try absent.invalidate(live: false)
        #expect(absent.prefs.liveGeneration == 0 && widget.prefs.liveGeneration == nil)
    }

    // MARK: 2. Locked

    @Test func lockedRetryRemainsAvailableWithLiveHealthClosed() async throws {
        let spy = HealthSpy(.ready)
        let fresh = try install(health: spy.link())
        defer { fresh.remove() }
        let model = fresh.model
        let marker = fresh.paths.journal.deletingLastPathComponent().appendingPathComponent(".goose-widget-generation")
        try Data("corrupt".utf8).write(to: marker, options: .atomic)
        await model.start()
        await model.settlePresence()
        try #require(model.arrival == .locked)
        let session = EntrySession(model)
        let offer = RecoverySnapshot(generation: session.generation, kind: .locked)
        let current = RecoverySnapshot(generation: EntrySession(model).generation, kind: .locked)
        let retry = GooseCore.recoveryState(offer).admits(current)
        #expect(!model.consentAccepted && !model.sources.optionalLiveWorkAllowed)
        #expect(!session.current(model))
        try #require(session.current(model, locked: true) && retry)
        #expect(await model.connectHealthSource() == nil)

        // The native owner clears the hold. Retry can discover empty stores without accepting terms.
        try fresh.model.sources.widgetSession.invalidate(live: false)
        await model.reloadDataPresence()
        #expect(model.arrival == .setup && model.localDataStatus == .empty)
        #expect(!session.current(model, locked: true))
        #expect(await model.connectHealthSource() == nil)
        #expect(spy.asks == 0 && spy.probes == 0 && spy.hydrations == 0)
    }

    @Test func aStoreThatCannotBeReadIsNeverAFreshInstall() async throws {
        let locked = Flag(true)
        let fresh = try install(locked: locked)
        defer { fresh.remove() }
        let model = fresh.model
        await model.reloadDataPresence()
        guard case .journalShut(let hold) = model.localDataStatus else {
            Issue.record("a journal that refuses to open read as \(String(describing: model.localDataStatus))")
            return
        }
        #expect(model.arrival == .journalShut(hold) && model.arrival != .setup)
        #expect(model.hasAnyLocalData == nil && !model.onboardingCompleted)
        // Skip is not on the card, and the retry reads again without deciding anything.
        await model.reloadDataPresence()
        #expect(model.arrival == .journalShut(hold))
        // The phone unlocks: the retry finds the stores, empty, and only now is it Setup.
        locked.set(false)
        await model.reloadDataPresence()
        #expect(model.localDataStatus == .empty && model.arrival == .setup)
    }

    // MARK: 3. Sample from Setup

    @Test func sampleFromSetupWritesNoSettingAndNoRowAndLeavesBackToSetup() async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let model = fresh.model, defaults = fresh.defaults
        await model.reloadDataPresence()
        #expect(model.arrival == .setup)
        let baseline = defaults.writeCount
        defaults.set(true, forKey: "goose.tests.probe")
        #expect(defaults.writeCount > baseline && defaults.keys(since: baseline) == ["goose.tests.probe"]) // the counter counts
        let writes = defaults.writeCount

        GooseSourceServices.live(model).startSample?()
        // The doors open at once: no Setup under the sample, no blank frame.
        #expect(model.arrival == .shell && model.inSample)
        await model.settle()
        let sample = try #require(model.presentBundle)
        // Other stores, read as the user's are. The gate of the user's own stays open: the strap goes on writing there.
        #expect(model.mode == .demo && sample.mode == .live && sample.storesId == model.store.id && model.store !== fresh.coordinator)
        #expect(!model.liveSourcesAllowed && GooseWriterAdmission.shared.acceptsLiveWork)

        // A meal and a dose logged in the sample are visible there.
        let meal = GooseFoodEntry(id: "cold-sample-meal", loggedAtEpochSec: sample.today.nowEpochSec, name: "Sample lunch",
                                  kcal: 180, proteinG: 5, carbsG: 20, fatG: 8)
        let dose = GooseDoseRecord(id: "cold-sample-dose", compoundId: PkCompoundCatalog.caffeine.id, amount: 25, unit: .mg,
                                   takenAtEpochSec: sample.today.nowEpochSec)
        #expect(await model.logFood(meal, caffeine: nil, source: .demo)?.value == .saved)
        #expect(await model.logDose(dose, source: .demo)?.value == .saved)
        await model.settle()
        let logged = try #require(model.presentBundle)
        #expect(logged.inputs.foodDay.entries.contains { $0.id == meal.id })
        #expect(logged.inputs.substances.doses.contains { $0.id == dose.id })
        // Nothing in sample data can finish onboarding, import, export or reach a live source.
        model.completeOnboarding()
        #expect(!model.onboardingCompleted)
        #expect(await model.importArchive(URL(fileURLWithPath: "/dev/null"), replaceLocalData: true) == .failed(.sample))
        #expect(GooseSourceFailure.sample.message == GooseInSample.note)
        await #expect(throws: GooseAppModel.SampleRefusal.self) { try await model.stageBackup() }
        model.connectStrapSource()
        #expect(model.strap == nil && model.strapControls.isEmpty)
        // The whole sample session, entry to the tap on Exit, saved nothing at all.
        #expect(defaults.writeCount == writes, "sample data saved \(defaults.keys(since: writes))")

        model.exitSample()
        await model.settle()
        await model.settlePresence()
        #expect(model.mode == .live && model.store === fresh.coordinator && !model.inSample)
        let left = try? FileManager.default.contentsOfDirectory(atPath: fresh.scratch.root.appendingPathComponent("goose-sample").path)
        #expect(left?.isEmpty == true, "the sample's files stayed: \(left ?? [])")
        #expect(model.arrival == .setup, "leaving sample data on an empty install did not return to Setup")
        // Back on live data only the widget's snapshot of the (empty) live journal may be saved, never a sample row,
        // the demo flag or onboarding.
        let after = defaults.keys(since: writes)
        #expect(after.isSubset(of: Self.widgetKeys), "leaving sample data saved \(after.subtracting(Self.widgetKeys))")
        #expect(defaults.object(forKey: Self.onboardingKey) == nil && defaults.object(forKey: "goose.prefs.demo_mode") == nil)
        let rows = try await liveRows(fresh.coordinator)
        #expect(rows.doses.isEmpty && rows.meals.isEmpty)
        #expect(await fresh.coordinator.resolvedLiveDataPresence() == .empty)
        #expect(fresh.scratch.stagingContents().isEmpty)
    }

    // MARK: 4. Skip

    @Test func skipSavesOnboardingOnceAndOpensTheDoorsOnToday() async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let model = fresh.model, defaults = fresh.defaults
        await model.reloadDataPresence()
        #expect(model.arrival == .setup && defaults.object(forKey: Self.onboardingKey) == nil)
        model.acceptConsent()
        let writes = defaults.writeCount

        model.completeOnboarding()
        #expect(model.arrival == .shell && model.onboardingCompleted && !model.isSampleActive && model.mode == .live)
        #expect(defaults.bool(forKey: Self.onboardingKey) && defaults.keys(since: writes) == [Self.onboardingKey])
        let saved = defaults.writeCount
        model.completeOnboarding()
        #expect(defaults.writeCount == saved) // once
        // The shell opens on Today, and the stores are still empty: Skip stored nothing but the flag.
        #expect(RootTabView.Tab.allCases.first == .today && GooseNavigator().tab == .today)
        #expect(await fresh.coordinator.resolvedLiveDataPresence() == .empty)

        // Even with both flags, the doors wait for the native stores.
        let relaunch = try install(seededFrom: (fresh.scratch, defaults, fresh.suite))
        #expect(relaunch.model.arrival == .loading && relaunch.model.localDataStatus == nil)
        await relaunch.model.reloadDataPresence()
        #expect(relaunch.model.arrival == .shell)
    }

    // MARK: 5. Backup import

    @Test func aBackupIsRefusedUntilTheOwnerConfirmsThenReplacesAndIsSeen() async throws {
        let source = try Scratch()
        try await GooseImportServiceTests.seed(source, id: "new")
        let journal = try source.journal()
        let archive = try await GooseBackupExportTests.stage(source, journal: journal)
        try await journal.close()

        let fresh = try install()
        defer { fresh.remove() }
        let model = fresh.model
        let file = fresh.scratch.root.appendingPathComponent("restore.noopbak")
        try FileManager.default.copyItem(at: archive.url, to: file)
        await model.reloadDataPresence()
        #expect(model.arrival == .setup)

        model.acceptConsent()
        // The store's own refusal, with nothing changed.
        do {
            _ = try await fresh.coordinator.importFile(file, paths: fresh.paths)
            Issue.record("a backup replaced local data without allowReplacement")
        } catch GooseArchiveRestore.Failure.confirmReplacement {
        } catch { Issue.record("unexpected refusal: \(error)") }

        var services = GooseSourceServices.live(model)
        let live = try #require(services.importArchive)
        var asked: [Bool] = []
        services.importArchive = { url, replace, writer in
            asked.append(replace)
            return await live(url, replace, writer)
        }
        let flow = GooseSourceFlow()

        // Picked: the flow asks without replacement, is refused, and puts the question. Nothing is stored.
        flow.picked(file, services)
        await flow.settle()
        let question = try #require(flow.prompt)
        #expect(asked == [false] && question == .replaceLocalData(file))
        #expect(await fresh.coordinator.resolvedLiveDataPresence() == .empty)
        #expect(model.arrival == .setup && !model.onboardingCompleted)

        // Declined: still nothing, and no second call.
        flow.decline(question)
        await flow.settle()
        #expect(asked == [false] && flow.prompt == nil && flow.archiveStatus == GooseSourceFlow.backupNotRestored)
        #expect(await fresh.coordinator.resolvedLiveDataPresence() == .empty)

        // Picked again and confirmed: now, and only now, replacement is allowed.
        flow.picked(file, services)
        await flow.settle()
        flow.confirm(try #require(flow.prompt), services)
        await flow.settle()
        #expect(asked == [false, false, true])
        #expect(flow.archiveStatus == GooseAppModel.importRestored && flow.archiveNotice == nil)
        let rows = try await liveRows(fresh.coordinator)
        #expect(rows.doses == ["new"] && rows.meals == ["new"])
        // The model has re-read the stores and finished onboarding: the doors are open on the restored data.
        #expect(model.localDataStatus == .available(hasData: true) && model.onboardingCompleted && model.arrival == .shell)
        #expect(!FileManager.default.fileExists(atPath: fresh.paths.pending.path))
    }

    @Test func aFileGooseCannotReadSaysWhyAndChangesNothing() async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let model = fresh.model
        await model.reloadDataPresence()
        let services = GooseSourceServices.live(model), flow = GooseSourceFlow()

        // 1. Unrelated JSON object (e.g. cycles-only) is classified as unsupported without touching either store (`DC-DUR-684`).
        let json = fresh.scratch.root.appendingPathComponent("export.json")
        try Data(#"{"cycles":[]}"#.utf8).write(to: json)
        flow.picked(json, services)
        await flow.settle()
        #expect(flow.archiveStatus == GooseSourceFlow.notImported && flow.prompt == nil)
        #expect(flow.archiveNotice == GooseImportService.Failure.unsupported.errorDescription)
        #expect(try await liveRows(fresh.coordinator).doses.isEmpty)
        #expect(try await liveRows(fresh.coordinator).meals.isEmpty)
        #expect(await fresh.coordinator.resolvedLiveDataPresence() == .empty)
        #expect(model.arrival == .setup && !model.onboardingCompleted)

        // 2. Recognizable vault envelope with bad checksum or truncated body is classified as invalid without mutation (`DC-DUR-684`).
        let badChecksumVault = fresh.scratch.root.appendingPathComponent("corrupt-vault.json")
        let badVaultJSON = """
        {
          "format": "goose-biohack-vault-v6",
          "schemaVersion": 6,
          "exportedAtMs": 1796083200000,
          "sha256": "0000000000000000000000000000000000000000000000000000000000000000",
          "payload": {"doses": []}
        }
        """
        try Data(badVaultJSON.utf8).write(to: badChecksumVault)
        flow.picked(badChecksumVault, services)
        await flow.settle()
        #expect(flow.archiveStatus == GooseSourceFlow.notImported && flow.prompt == nil)
        #expect(flow.archiveNotice == "The file is incomplete or damaged. Nothing was changed.")
        #expect(try await liveRows(fresh.coordinator).doses.isEmpty)
        #expect(try await liveRows(fresh.coordinator).meals.isEmpty)
        #expect(await fresh.coordinator.resolvedLiveDataPresence() == .empty)
        #expect(model.arrival == .setup && !model.onboardingCompleted)
    }

    // MARK: 6. Backup export and the launch sweep

    @Test(arguments: [false, true])
    func probeLiveExportCrossingSample(returnToLive: Bool) async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let model = fresh.model
        let flow = GooseSourceFlow()
        let gate = Gate()
        defer { gate.release() }
        var services = GooseSourceServices.live(model)
        let stage = try #require(services.exportBackup)
        let discard = try #require(services.discardBackup)
        var pending: GooseBackupExport.Staged?
        var discarded: [GooseBackupExport.Staged] = []
        services.exportBackup = {
            let staged = try await stage()
            pending = staged
            await gate.wait()
            return staged
        }
        services.discardBackup = { staged in
            discarded.append(staged)
            await discard(staged)
        }
        try await GooseImportServiceTests.seed(fresh.scratch, id: "private-live")
        await model.reloadDataPresence()
        #expect(model.arrival == .setup)
        model.acceptConsent()
        #expect(model.arrival == .shell && model.liveSourcesAllowed)
        flow.export(services)
        for _ in 0..<500 where pending == nil && flow.exportBusy {
            try await Task.sleep(for: .milliseconds(10))
        }
        let staged = try #require(pending)
        #expect(flow.exportBusy && !flow.exporterOpen)
        #expect(fresh.scratch.stagingContents() == [staged.directory.lastPathComponent])

        if returnToLive {
            // Drive the model directly so the flow must reject the old session even without a view callback.
            model.enterSample()
            #expect(!model.liveSourcesAllowed)
            model.exitSample()
        } else {
            flow.actions(services).sample?()
            #expect(!model.liveSourcesAllowed)
        }
        await model.settle()
        #expect(model.liveSourcesAllowed == returnToLive)
        gate.release()
        await flow.settle()
        #expect(discarded == [staged])
        #expect(!flow.exporterOpen && !flow.exportBusy && flow.staged == nil)
        #expect(fresh.scratch.stagingContents().isEmpty)

        if !returnToLive {
            flow.export(services)
            #expect(flow.exportStatus == GooseSourceFailure.sample.message)
            #expect(!flow.exportBusy && flow.staged == nil)
            model.exitSample()
            await model.settle()
        }
        // A new live export can stage, and entering Sample with its sheet open also releases that UUID.
        flow.export(services)
        await flow.settle()
        let active = try #require(flow.export)
        #expect(flow.exporterOpen && active.staged != staged)
        flow.actions(services).sample?()
        flow.exportEnded(active.id, .success(active.staged.url), services)
        await flow.settle()
        #expect(discarded == [staged, active.staged])
        #expect(!flow.exporterOpen && flow.staged == nil && fresh.scratch.stagingContents().isEmpty)
        await model.settle()
        model.exitSample()
        await model.settle()
    }

    @Test func aStagedBackupIsHandedBackOnEveryEndOfTheExportSheet() async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let model = fresh.model, s = fresh.scratch
        try await GooseImportServiceTests.seed(s, id: "mine")
        var services = GooseSourceServices.live(model)
        let discard = try #require(services.discardBackup)
        var discarded: [GooseBackupExport.Staged] = []
        services.discardBackup = { staged in
            discarded.append(staged)
            await discard(staged)
        }
        let flow = GooseSourceFlow()
        flow.exportGrace = .milliseconds(20)

        func stage() async throws -> GooseSourceFlow.Export {
            flow.export(services)
            #expect(flow.exportBusy && flow.exportStatus == GooseSourceFlow.preparingBackup)
            await flow.settle()
            let export = try #require(flow.export)
            #expect(flow.staged == export.staged && flow.exporterOpen && !flow.exportBusy && flow.exportStatus == nil)
            #expect(FileManager.default.fileExists(atPath: export.staged.url.path)
                    && s.stagingContents() == [export.staged.directory.lastPathComponent])
            return export
        }

        // Saved: Files moved the file out, and the staging directory goes.
        let saved = try await stage()
        flow.export(services) // a second tap while the sheet is up stages nothing
        await flow.settle()
        #expect(flow.export == saved)
        let destination = s.root.appendingPathComponent("saved-copy")
        try FileManager.default.moveItem(at: saved.staged.url, to: destination)
        flow.exportEnded(saved.id, .success(destination), services)
        await flow.settle()
        #expect(discarded == [saved.staged] && flow.staged == nil && !flow.exporterOpen && flow.exportStatus == GooseSourceFlow.backupSaved)
        #expect(s.stagingContents().isEmpty && FileManager.default.fileExists(atPath: destination.path))

        // Cancelled: the staged file was never moved, and it goes too.
        let cancelled = try await stage()
        #expect(cancelled.id != saved.id)
        flow.exportEnded(cancelled.id, nil, services)
        await flow.settle()
        #expect(discarded == [saved.staged, cancelled.staged] && flow.exportStatus == GooseSourceFlow.backupNotSaved)
        #expect(s.stagingContents().isEmpty)

        // Failed in Files.
        let failed = try await stage()
        flow.exportEnded(failed.id, .failure(CocoaError(.fileWriteNoPermission)), services)
        await flow.settle()
        #expect(discarded.count == 3 && discarded.last == failed.staged && s.stagingContents().isEmpty)
        #expect(flow.exportStatus == GooseSourceFlow.backupNotSaved)

        // The sheet closed and reported nothing: after the grace it counts as a cancel.
        let silent = try await stage()
        flow.exporterClosed(silent.id, services)
        #expect(discarded.count == 3 && flow.export == silent && !flow.exporterOpen) // not before the grace
        await waitUntil("the silent close was handed back") { discarded.count == 4 }
        await flow.settle()
        #expect(discarded.last == silent.staged && flow.staged == nil && s.stagingContents().isEmpty)

        // Reported twice (closed, then completed): handed back once.
        let twice = try await stage()
        flow.exporterClosed(twice.id, services)
        flow.exportEnded(twice.id, nil, services)
        flow.exportEnded(twice.id, .success(destination), services)
        await flow.settle()
        try? await Task.sleep(for: .milliseconds(60))
        #expect(discarded.count == 5 && discarded.last == twice.staged && s.stagingContents().isEmpty)

        // Negative control: without the hand-back the staged copy stays on disk.
        var leaky = services
        leaky.discardBackup = nil
        _ = try await { () async throws -> GooseBackupExport.Staged in
            flow.export(leaky)
            await flow.settle()
            return try #require(flow.staged)
        }()
        flow.exportEnded(try #require(flow.export).id, nil, leaky)
        await flow.settle()
        let left = s.stagingContents()
        #expect(left.count == 1 && discarded.count == 5)
        // A later launch's sweep is what clears a copy nobody handed back; this one is still registered as in use.
        await fresh.coordinator.sweepBackupStaging(root: s.staging)
        #expect(s.stagingContents() == left)
        await fresh.coordinator.discardBackup(GooseBackupExport.Staged(directory: s.staging.appendingPathComponent(left[0]),
                                                                       fileName: "", bytes: 0, journalDigest: ""))
        #expect(s.stagingContents().isEmpty)
    }

    /// R2b finding #3 (the examiner's `probeExportGenerations`, with the export each report belongs to made explicit).
    /// The production one-second grace runs here, unshortened.
    @Test func aLateReportForAnEarlierExportLeavesTheNextOneAlone() async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let m = fresh.model, f = GooseSourceFlow(), s = GooseSourceServices.live(m), fm = FileManager.default
        try await GooseImportServiceTests.seed(fresh.scratch, id: "mine")
        #expect(f.exportGrace == .seconds(1))
        func stage() async throws -> GooseSourceFlow.Export {
            f.export(s)
            await f.settle()
            return try #require(f.export)
        }
        func intact(_ export: GooseSourceFlow.Export) -> Bool {
            f.export == export && f.exporterOpen && fm.fileExists(atPath: export.staged.url.path)
                && fresh.scratch.stagingContents() == [export.staged.directory.lastPathComponent]
        }

        // A: closed, and cancelled at once.
        let a = try await stage()
        f.exporterClosed(a.id, s)
        f.exportEnded(a.id, nil, s)
        await f.settle()
        // B is staged. A's timer, had it survived, would fire inside this wait.
        let b = try await stage()
        try await Task.sleep(for: .milliseconds(1100))
        #expect(intact(b) && !fm.fileExists(atPath: a.staged.url.path))

        // B closes and says nothing: after the grace it is released.
        f.exporterClosed(b.id, s)
        #expect(f.export == b && !f.exporterOpen)
        try await Task.sleep(for: .milliseconds(1100))
        await f.settle()
        #expect(f.export == nil && f.exportStatus == GooseSourceFlow.backupNotSaved && fresh.scratch.stagingContents().isEmpty)

        // C is staged and its sheet is up when B's sheet reports, late.
        let c = try await stage()
        #expect(intact(c) && c.id != b.id && f.exportStatus == nil)
        f.exportEnded(b.id, .success(b.staged.url), s)
        await f.settle()
        #expect(intact(c), "a late save report for B took C: open \(f.exporterOpen), status \(f.exportStatus ?? "nil")")
        #expect(f.exportStatus == nil, "a late report for B put its words on C's row")
        // Every other late report for an export that is no longer current is as inert: a cancel, a failure, a close.
        f.exportEnded(a.id, nil, s)
        f.exportEnded(b.id, .failure(CocoaError(.fileWriteUnknown)), s)
        f.exporterClosed(b.id, s)
        f.exporterClosed(a.id, s)
        await f.settle()
        try await Task.sleep(for: .milliseconds(1100)) // and no timer was started on C's behalf
        await f.settle()
        #expect(intact(c) && f.exportStatus == nil)

        // Control: a report that does name C ends C, once.
        f.exportEnded(c.id, nil, s)
        await f.settle()
        #expect(f.export == nil && !f.exporterOpen && f.exportStatus == GooseSourceFlow.backupNotSaved)
        #expect(fresh.scratch.stagingContents().isEmpty)

        // A sheet released by its timer that then reports a save corrects its own status, while it still owns the row.
        let d = try await stage()
        f.exporterClosed(d.id, s)
        try await Task.sleep(for: .milliseconds(1100))
        await f.settle()
        #expect(f.export == nil && f.exportStatus == GooseSourceFlow.backupNotSaved)
        f.exportEnded(d.id, .success(d.staged.url), s)
        #expect(f.exportStatus == GooseSourceFlow.backupSaved && f.export == nil)
        // Once E is staged, D's report has no row to speak on.
        let e = try await stage()
        f.exportEnded(d.id, .success(d.staged.url), s)
        await f.settle()
        #expect(intact(e) && f.exportStatus == nil)
        f.exportEnded(e.id, nil, s)
        await f.settle()
        #expect(fresh.scratch.stagingContents().isEmpty)
    }

    @Test func theLaunchSweepWaitsItsTurnAndSparesEveryExportInUse() async throws {
        let fresh = try install()
        defer { fresh.remove() }
        let model = fresh.model, s = fresh.scratch, fm = FileManager.default
        try await GooseImportServiceTests.seed(s, id: "mine")

        // One export finished and with the Files sheet (staged, not yet handed back).
        let handedOff = try await model.stageBackup()
        // One export being made: it holds the writer until released.
        let (created, createdSignal) = AsyncStream<Void>.makeStream()
        let (resume, resumeSignal) = AsyncStream<Void>.makeStream()
        async let making = fresh.coordinator.stageBackup(now: Date(), appVersion: "test", appBuild: "1", root: s.staging) {
            createdSignal.yield(())
            createdSignal.finish()
            for await _ in resume { break }
        }
        for await _ in created { break }
        // And what a killed export left behind.
        let stale = s.staging.appendingPathComponent(GooseBackupExport.directoryPrefix + "killed")
        try fm.createDirectory(at: stale, withIntermediateDirectories: true)
        try Data("partial".utf8).write(to: stale.appendingPathComponent("noop-backup.partial"))
        #expect(s.stagingContents().count == 3)

        #expect(model.launchSweep == nil)
        await model.start()
        let sweep = try #require(model.launchSweep)
        // The sweep is queued behind the export that holds the writer: nothing is deleted while it runs.
        for _ in 0..<20 { await Task.yield() }
        try? await Task.sleep(for: .milliseconds(50))
        #expect(fm.fileExists(atPath: stale.path) && s.stagingContents().count == 3, "the sweep ran beside an export")

        resumeSignal.yield(())
        resumeSignal.finish()
        let made = try await making
        await sweep.value
        // Only the killed export's directory went.
        #expect(!fm.fileExists(atPath: stale.path))
        #expect(fm.fileExists(atPath: handedOff.url.path) && fm.fileExists(atPath: made.url.path))
        #expect(Set(s.stagingContents()) == [handedOff.directory.lastPathComponent, made.directory.lastPathComponent])
        _ = try GooseBackupExportTests.unpack(handedOff, into: s.root.appendingPathComponent("verified"))

        // One sweep per launch.
        await model.start()
        #expect(model.launchSweep == sweep)
        await model.discardBackup(handedOff)
        await model.discardBackup(made)
        #expect(s.stagingContents().isEmpty)
        await model.settle()
    }

    @Test func aDemoLaunchSweepsNothingAndNeverShowsSetup() async throws {
        let suite = "goose.tests.cold.demo.\(UUID().uuidString)"
        let defaults = try #require(CountingDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: [GooseAppModel.demoLaunchArgument], defaults: defaults, store: .inert,
                                  readHealth: { .notRequested })
        #expect(model.arrival == .shell && model.localDataStatus == nil)
        await model.start()
        #expect(model.launchSweep == nil && model.arrival == .shell)
        model.enterSample()
        model.exitSample()
        #expect(model.mode == .demo && !model.prefs.demoMode && defaults.writeCount == 0, "\(defaults.keys(since: 0))")
        await model.settle()
    }

    // MARK: 7. Apple Health without the entitlement

    @Test func appleHealthWithoutTheEntitlementOffersTheFileImportAndNeverADeadEnd() async throws {
        // The bridge's own answer for a build signed without HealthKit.
        #expect(GooseHealthLink.connection(for: .entitlementMissing) == .importFile)
        let spy = HealthSpy(GooseHealthLink.connection(for: .entitlementMissing))
        let fresh = try install(health: spy.link())
        defer { fresh.remove() }
        let model = fresh.model
        await model.reloadDataPresence()
        let services = GooseSourceServices.live(model), flow = GooseSourceFlow()
        model.acceptConsent()
        #expect(spy.asks == 0 && !flow.importerOpen)

        flow.tapHealth(services)
        #expect(flow.healthBusy)
        flow.tapHealth(services) // a double tap asks once
        await flow.settle()
        #expect(spy.asks == 1 && !flow.healthBusy)
        // The owner is told why and offered the file, in one step; nothing reads as a failure.
        #expect(flow.prompt == .healthFile && !flow.importerOpen)
        #expect(model.healthNeedsFileImport && model.healthStatusLabel == "Import Apple Health file")
        #expect(flow.archiveNotice == nil && flow.archiveStatus == nil)
        #expect(GooseSourcePrompt.healthFile.message.contains("export") && GooseSourcePrompt.healthFile.confirm == "Choose file")
        flow.confirm(.healthFile, services)
        #expect(flow.importerOpen && flow.prompt == nil)
        // The file import accepts what the Health app exports.
        #expect(GooseArchiveTypes.importable.contains(.zip) && GooseArchiveTypes.importable.contains(.xml))
        #expect(model.arrival == .setup && !model.onboardingCompleted)

        // Declining is quiet too.
        flow.importerOpen = false
        flow.tapHealth(services)
        await flow.settle()
        flow.decline(try #require(flow.prompt))
        #expect(flow.prompt == nil && !flow.importerOpen && flow.archiveStatus == nil)

        // Controls: a denial offers no file and stays on Setup; a grant finishes onboarding with no question.
        spy.answer = .denied
        flow.tapHealth(services)
        await flow.settle()
        #expect(flow.prompt == nil && !flow.importerOpen && !model.onboardingCompleted && model.healthStatusLabel == "Denied in Settings")
        spy.answer = .ready
        flow.tapHealth(services)
        await flow.settle()
        #expect(spy.asks == 4 && flow.prompt == nil && !flow.importerOpen)
        #expect(model.onboardingCompleted && model.arrival == .shell)
    }

    /// R2b finding #5 (the examiner's `probeEntitlementAcrossSample`): an answer Apple Health gave on live data is
    /// never replayed in sample data, and nothing there can open Files.
    @Test func anEarlierHealthAnswerOpensNothingInSampleData() async throws {
        let spy = HealthSpy(.importFile)
        let fresh = try install(health: spy.link())
        defer { fresh.remove() }
        let m = fresh.model
        await m.start()
        await m.settlePresence()
        try #require(m.arrival == .setup && m.localDataStatus == .empty)
        // These services bypass SetupScreen's authorize closure, which records consent on a live tap.
        m.acceptConsent()
        try #require(m.consentAccepted && !m.onboardingCompleted)
        @MainActor func returnToSetup() async throws {
            try #require(m.mode == .demo)
            let sampleSession = m.sources.modeGeneration
            m.exitSample()
            await m.settle()
            await m.settlePresence()
            try #require(m.mode == .live && m.sources.modeGeneration != sampleSession)
            try #require(m.arrival == .setup && m.localDataStatus == .empty && m.consentAccepted)
            #expect(!m.onboardingCompleted && !m.sources.optionalLiveWorkAllowed)
            #expect(spy.probes == 0 && spy.hydrations == 0)
        }
        var s = GooseSourceServices.live(m)
        let setup = GooseSourceFlow()
        let readFile = Flag(false)
        let liveImport = try #require(s.importArchive)
        s.importArchive = { url, replace, writer in
            readFile.set(true)
            return await liveImport(url, replace, writer)
        }
        setup.tapHealth(s)
        await setup.settle()
        setup.decline(try #require(setup.prompt))
        #expect(spy.asks == 1 && m.healthNeedsFileImport)

        let firstSource = m.liveSourceGeneration
        s.startSample?()
        #expect(m.liveSourceGeneration != firstSource && !m.liveSourcesAllowed)
        await m.settle()
        #expect(m.mode == .demo && !m.liveSourcesAllowed)
        // More, in sample data, with the same live services: the Health tap asks nothing and offers nothing.
        let more = GooseSourceFlow()
        more.actions(s).appleHealth?()
        await more.settle()
        #expect(more.prompt == nil, "sample data replayed the live Health answer as a question")
        if let prompt = more.prompt { more.confirm(prompt, s) }
        #expect(!more.importerOpen, "the Files picker opened in sample data")
        #expect(spy.asks == 1 && !more.healthAsked && !more.healthBusy)
        // The model itself answers nothing in sample data, whatever it remembers from live.
        #expect(await m.connectHealthSource() == nil && spy.asks == 1 && m.healthNeedsFileImport)
        #expect(spy.probes == 0 && spy.hydrations == 0)
        // The import row cannot open Files there either, and a file that somehow arrives is not read.
        more.actions(s).archive?()
        more.tapArchive(s)
        #expect(!more.importerOpen)
        more.picked(fresh.scratch.root.appendingPathComponent("anything.csv"), s)
        await more.settle()
        #expect(!readFile.isSet)
        #expect(!more.archiveBusy && more.archiveStatus == nil && more.archiveNotice == nil)
        // The row is off and says so in place of where Health stands.
        let rows = GooseSourceLayout.states(sample: !m.liveStrapControlsAllowed, strapConnectOffered: false, strap: .off,
                                            health: m.healthStatusLabel, healthBusy: false, archiveStatus: nil, archiveBusy: false)
        #expect(rows[.appleHealth]?.unavailable == GooseInSample.note && rows[.appleHealth]?.status == "Import Apple Health file")
        let liveRows = GooseSourceLayout.states(sample: false, strapConnectOffered: true, strap: .off, health: nil,
                                                healthBusy: false, archiveStatus: nil, archiveBusy: false)
        #expect(liveRows[.appleHealth]?.unavailable == nil)

        // A question still up from live data is void once sample data is showing, yes or no.
        try await returnToSetup()
        let secondSource = m.liveSourceGeneration
        setup.tapHealth(s)
        await setup.settle()
        try #require(spy.asks == 2, "The second tap must reach authorization again")
        #expect(m.liveSourceGeneration == secondSource && !setup.importerOpen)
        let pending = try #require(setup.prompt)
        #expect(spy.asks == 2 && pending == .healthFile) // control: on live data the tap asks and offers the file again
        m.enterSample()
        setup.confirm(pending, s)
        #expect(!setup.importerOpen && setup.prompt == nil, "a yes given in sample data opened Files")
        await m.settle()
        // What the screen does the moment sample data is asked for: questions and pickers come down.
        setup.prompt = .healthFile
        setup.importerOpen = true
        setup.liveSourcesEnded(s)
        #expect(setup.prompt == nil && !setup.importerOpen)

        // A request still with the system when sample data is asked for: its answer is dropped, not shown.
        try await returnToSetup()
        let entered = Gate(), gate = Gate()
        spy.hold = { entered.release(); await gate.wait() }
        let waiting = GooseSourceFlow()
        waiting.tapHealth(s)
        // A refused tap must also unblock the fixture so the ask count reports the regression.
        let finished = Task { await waiting.settle(); entered.release() }
        await entered.wait()
        #expect(spy.asks == 3)
        #expect(waiting.healthBusy)
        m.enterSample()
        gate.release()
        await finished.value
        await m.settle()
        #expect(m.mode == .demo && waiting.prompt == nil && !waiting.importerOpen && !waiting.healthBusy)
        try await returnToSetup()

        // The model's own answer, asked directly: nil when sample data was asked for while the system held the request,
        let secondEntered = Gate(), second = Gate()
        spy.hold = { secondEntered.release(); await second.wait() }
        let duringSample = Task {
            defer { secondEntered.release() }
            return await m.connectHealthSource()
        }
        await secondEntered.wait()
        #expect(spy.asks == 4)
        m.enterSample()
        second.release()
        #expect(await duringSample.value == nil, "an answer that landed in sample data was handed back")
        await m.settle()
        try await returnToSetup()
        // and nil when it lands in a later live session than the one that asked.
        let thirdEntered = Gate(), third = Gate()
        spy.answer = .ready
        spy.hold = { thirdEntered.release(); await third.wait() }
        let acrossSessions = Task {
            defer { thirdEntered.release() }
            return await m.connectHealthSource()
        }
        defer { third.release() }
        await thirdEntered.wait()
        #expect(spy.asks == 5)
        m.enterSample()
        await m.settle()
        try await returnToSetup()
        #expect(m.liveSourcesAllowed)
        // A new tap cannot join the old authorization. A late grant cannot hydrate or finish Setup.
        spy.hold = { third.release(); _ = await acrossSessions.value }
        spy.answer = .importFile
        let latest = await m.connectHealthSource()
        third.release()
        spy.hold = nil
        #expect(latest == .importFile && spy.asks == 6)
        #expect(await acrossSessions.value == nil, "an answer from an earlier live session was handed back")
        #expect(m.healthNeedsFileImport && !m.onboardingCompleted)
        #expect(spy.probes == 0 && spy.hydrations == 0)
    }

    // MARK: Failures

    /// What a displayed failure must never carry: a path, a file name, or any of an error's own dressing.
    static func leaks(in text: String, private names: [String] = []) -> [String] {
        let marks = ["/", "\\", "file:", "NSCocoaErrorDomain", "NSPOSIXErrorDomain", "Domain", "UserInfo", "Code=", "Error",
                     "NSFilePath", "NSUnderlying", ".sqlite", ".csv", ".zip", ".noopbak", "0x", "{", "}", "="] + names
        return marks.filter { text.localizedCaseInsensitiveContains($0) }
    }

    /// R2b finding #6 (the examiner's `probeFileGone`, plus an unreadable file and a failing export): the notice is one
    /// of the fixed sentences, whatever the error said.
    @Test func aFailedImportOrExportShowsAFixedSentenceAndNeverTheError() async throws {
        let fresh = try install(stagingRoot: { $0.root.appendingPathComponent("staging-is-a-file") })
        defer { fresh.remove() }
        let m = fresh.model, f = GooseSourceFlow(), s = GooseSourceServices.live(m), root = fresh.scratch.root
        await m.reloadDataPresence()
        let secrets = [root.path, root.lastPathComponent, "my-history-private", "private-notes", "staging-is-a-file"]

        // The file vanished between the pick and the read.
        let gone = root.appendingPathComponent("my-history-private.csv")
        f.picked(gone, s)
        await f.settle()
        let missing = try #require(f.archiveNotice)
        #expect(missing == GooseSourceFailure.fileUnavailable.message)
        #expect(Self.leaks(in: missing, private: secrets) == [], "\(missing)")
        #expect(f.archiveStatus == GooseSourceFlow.notImported && f.prompt == nil)
        #expect(!m.onboardingCompleted && m.arrival == .setup)

        // The file is there and Goose may not read it.
        let sealed = root.appendingPathComponent("private-notes.csv")
        try Data(GooseImportServiceTests.cycleData(2)).write(to: sealed)
        try FileManager.default.setAttributes([.posixPermissions: 0o000], ofItemAtPath: sealed.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: sealed.path) }
        f.picked(sealed, s)
        await f.settle()
        let denied = try #require(f.archiveNotice)
        #expect(denied == GooseSourceFailure.permissionDenied.message)
        #expect(Self.leaks(in: denied, private: secrets) == [], "\(denied)")
        #expect(!m.onboardingCompleted && m.arrival == .setup)
        #expect(await fresh.coordinator.resolvedLiveDataPresence() == .empty)

        // The export cannot stage: its staging root is a file, so the system's error names that path.
        try Data("x".utf8).write(to: root.appendingPathComponent("staging-is-a-file"))
        f.export(s)
        await f.settle()
        let export = try #require(f.exportStatus)
        #expect(GooseSourceFailure.copy.contains(export) && export == GooseSourceFailure.exportFailed.message)
        #expect(Self.leaks(in: export, private: secrets) == [], "\(export)")
        #expect(f.export == nil && !f.exporterOpen && !f.exportBusy && !m.onboardingCompleted)

        // Negative control: the errors behind those three do carry all of it, and the same detector says so.
        var raw: [String] = []
        do { _ = try await fresh.coordinator.importFile(gone, paths: fresh.paths) } catch { raw.append("\(error)") }
        do { _ = try await m.stageBackup() } catch { raw.append("\(error)") }
        #expect(raw.count == 2)
        for text in raw {
            let found = Self.leaks(in: text, private: secrets)
            #expect(found.contains("/") && found.contains(root.path), "the detector missed: \(text)")
        }
        #expect(raw.first?.contains("NSCocoaErrorDomain") == true && raw.first?.contains("my-history-private") == true)
    }

    @Test func everySourceFailureIsOneOfTheFixedSentences() throws {
        struct Chatty: Error, CustomStringConvertible, LocalizedError {
            var description: String { "open(/private/var/mobile/Containers/Shared/AppGroup/1F2E/whoop.sqlite) failed" }
            var errorDescription: String? { description }
        }
        let path = "/private/var/mobile/Containers/Data/Application/9A7C/tmp/my-history-private.csv"
        let info: [String: Any] = [NSFilePathErrorKey: path, NSURLErrorKey: URL(fileURLWithPath: path),
                                   NSUnderlyingErrorKey: NSError(domain: NSPOSIXErrorDomain, code: 2),
                                   NSLocalizedDescriptionKey: "The file “my-history-private.csv” couldn’t be opened."]
        func cocoa(_ code: CocoaError.Code) -> Error { NSError(domain: NSCocoaErrorDomain, code: code.rawValue, userInfo: info) }
        typealias F = GooseSourceFailure
        let cases: [(Error, F, F)] = [   // error, when importing, when exporting
            (cocoa(.fileReadNoSuchFile), .fileUnavailable, .exportFailed),
            (cocoa(.fileNoSuchFile), .fileUnavailable, .exportFailed),
            (cocoa(.fileReadNoPermission), .permissionDenied, .exportFailed),
            (cocoa(.fileWriteNoPermission), .permissionDenied, .exportFailed),
            (cocoa(.fileReadCorruptFile), .damaged, .exportFailed),
            (cocoa(.fileWriteOutOfSpace), .noSpace, .noSpace),
            (cocoa(.userCancelled), .cancelled, .cancelled),
            (cocoa(.fileWriteUnknown), .importFailed, .exportFailed),
            (NSError(domain: NSPOSIXErrorDomain, code: Int(ENOENT), userInfo: info), .fileUnavailable, .exportFailed),
            (POSIXError(.EACCES, userInfo: info), .permissionDenied, .exportFailed),
            (POSIXError(.ENOSPC), .noSpace, .noSpace),
            (NSError(domain: "GRDB.DatabaseError", code: 5, userInfo: info), .storeBusy, .storeBusy),
            (NSError(domain: "GRDB.DatabaseError", code: 11, userInfo: info), .importFailed, .exportFailed),
            (NSError(domain: NSURLErrorDomain, code: -1100, userInfo: info), .importFailed, .exportFailed),
            (CancellationError(), .cancelled, .cancelled),
            (GooseAppModel.SampleRefusal(), .sample, .sample),
            (GooseWriterAdmission.Refusal.restoring, .storeBusy, .storeBusy),
            (GooseImportService.Failure.unsupported, .unsupported, .exportFailed),
            (GooseImportService.Failure.invalid, .damaged, .exportFailed),
            (GooseImportService.Failure.oversized, .tooLarge, .exportFailed),
            (GooseImportService.Failure.conflicting, .conflicting, .exportFailed),
            (GooseArchiveRestore.Failure.sidecars("whoop.sqlite-wal"), .storeBusy, .storeBusy),
            (GooseArchiveRestore.Failure.pending, .storeBusy, .storeBusy),
            (GooseArchiveRestore.Failure.operationMismatch(expected: "op-a", found: "op-b"), .storeBusy, .storeBusy),
            (GooseArchiveRestore.Failure.invalidCore, .damaged, .exportFailed),
            (GooseArchiveRestore.Failure.wrongStore, .storeUnavailable, .storeUnavailable),
            (GooseArchiveRestore.Failure.committedUnfinished, .restoreFinishing, .exportFailed),
            (GooseArchiveRestore.Failure.committedPending(
                GooseArchiveRestore.Settlement(
                    operationID: "op-a",
                    settingsReport: .init(),
                    completedSidecars: [],
                    pendingSidecars: ["settings"]
                )
            ), .restoreFinishing, .exportFailed),
            (GooseArchiveRestore.Failure.changedDestination("panel.pdf"), .restoreReportConflict, .exportFailed),
            (GooseBackupExport.Failure.coreExport("\(path): disk I/O error"), .exportFailed, .exportFailed),
            (GooseBackupExport.Failure.unverified("NSCocoaErrorDomain Code=260"), .exportFailed, .exportFailed),
            (GooseBackupExport.Failure.unfinishedFoodWrite, .unfinishedMeal, .unfinishedMeal),
            (GooseBackupExport.Failure.storeUnavailable, .storeUnavailable, .storeUnavailable),
            (NoopBakArchive.ArchiveError.failed("member \(path) has a bad digest"), .damaged, .exportFailed),
            (NoopBakArchive.ArchiveError.oversize("whoop.sqlite"), .tooLarge, .exportFailed),
            (GooseStoreError.unavailable, .storeUnavailable, .storeUnavailable),
            (GooseStoreError.readFailed(path), .importFailed, .exportFailed),
            (Chatty(), .importFailed, .exportFailed),
        ]
        for (error, importing, exporting) in cases {
            #expect(F.of(error, while: .importing) == importing, "importing \(type(of: error)) \((error as NSError).code)")
            #expect(F.of(error, while: .exporting) == exporting, "exporting \(type(of: error)) \((error as NSError).code)")
        }
        // The sentences themselves are fixed, distinct and clean; nothing an error says can reach them.
        #expect(Set(F.copy).count == F.allCases.count && F.allCases.count == 16)
        for sentence in F.copy {
            #expect(Self.leaks(in: sentence, private: ["my-history-private"]) == [], "\(sentence)")
            #expect(Self.copyViolations([sentence]) == [], "\(sentence)")
        }
        #expect(GooseSetupLayout.copy.contains(F.fileUnavailable.message)) // and they are in the screen's copy scan
        // Negative control: each of these errors, printed the way the notice used to print them, is caught.
        let printed = [cocoa(.fileReadNoSuchFile), Chatty(), GooseBackupExport.Failure.coreExport("\(path): disk I/O error")]
            .map { (error: any Error) in (error as? any LocalizedError)?.errorDescription ?? "\(error)" }
        for text in printed { #expect(!Self.leaks(in: text, private: ["my-history-private"]).isEmpty, "\(text)") }
        #expect(Self.leaks(in: "\(cocoa(.fileReadNoSuchFile))").contains("UserInfo"))
    }

    // MARK: 8. Copy

    /// KS-09's banned words (case-sensitive, whole words), as `scripts/check_v3_invariants.py` has them.
    static let ks09 = #"\b(?:MG|Chrono|Last Caf|MG Strap Hub|DUE RIGHT NOW|Spacetime Seam|Micro Oscilloscope)\b"#
    /// What a one-screen Setup never says: a tutorial's or a pitch's voice.
    static let babying = #"(?i)\b(?:tip|hint|swipe|welcome|let's|awesome|get started|you're all set|tap here)\b|!"#

    /// Protocol and file jargon. `ACK` is matched as a whole upper-case word, the rest in any case.
    static let jargon = [#"(?i)opcode"#, #"(?i)firmware"#, #"(?i)\.txt\b"#, #"\bACK\b"#, #"(?i)\b0x[0-9a-f]+"#, #"\b\d{2,3}(?:,\s*\d{2,3})+\b"#]

    static func copyViolations(_ copy: [String]) -> [String] {
        copy.flatMap { text in jargon.filter { text.range(of: $0, options: .regularExpression) != nil }.map { "\($0): \(text)" } }
            + copy.filter { $0.range(of: ks09, options: .regularExpression) != nil }.map { "KS-09: \(textFor($0))" }
            + copy.filter { $0.range(of: babying, options: .regularExpression) != nil }.map { "voice: \($0)" }
            + copy.filter { $0.localizedCaseInsensitiveContains("noopbak") }.map { "backup suffix: \($0)" }
    }

    private static func textFor(_ s: String) -> String { s }

    @Test func setupAndTheSourceRowsSayNothingBannedAndNothingLikeATutorial() async throws {
        #expect(GooseSetupLayout.title == "Connect a source")
        #expect(!GooseSetupLayout.subtitle.contains("\n") && GooseSetupLayout.subtitle.count <= 64)
        #expect(GooseSourceKind.allCases.map(\.title) == ["Apple Health", "WHOOP Strap", "Import archive", "Try Sample Data"])
        #expect(GooseSourceKind.appleHealth.scope.hasSuffix("30 days") && GooseSourceKind.strap.scope.hasPrefix("Bluetooth"))
        #expect(GooseSourceKind.archive.scope == "WHOOP export or Goose backup · from Files")
        #expect(GooseSetupLayout.skip == "Skip")

        // Every word Setup, the rows, a tap's outcome and the locked screen can show.
        var copy = GooseSetupLayout.copy + GooseStoreLockedView.copy
        for sample in [false, true] {
            for link in [.unpaired, .off, .bluetoothOff, .bluetoothRefused, .searching, .connecting, .connected] as [GooseStrapStatus.Link] {
                let states = GooseSourceLayout.states(sample: sample, strapConnectOffered: !sample,
                                                      strap: GooseStrapStatus(link: link, batteryPct: nil),
                                                      health: HealthAccess.Status.denied.label, healthBusy: false,
                                                      archiveStatus: GooseSourceFlow.notImported, archiveBusy: false)
                copy += states.values.flatMap { [$0.status, $0.unavailable].compactMap { $0 } }
            }
        }
        copy.append("Import Apple Health file") // `healthStatusLabel` when the install cannot read Health directly
        let busy = GooseSourceLayout.states(sample: false, strapConnectOffered: true, strap: .off, health: "Not requested",
                                            healthBusy: true, archiveStatus: nil, archiveBusy: false)
        #expect(busy[.appleHealth]?.status == GooseSourceLayout.healthConnecting && busy[.appleHealth]?.isBusy == true)
        copy.append(GooseAppModel.importWords(.restored))
        #expect(copy.count > 40)
        #expect(Self.copyViolations(copy) == [])

        // Mount a fresh SetupScreen and its four source rows with all permissions undetermined.
        let spy = HealthSpy(.denied)
        let fresh = try install(health: spy.link(), isolated: true)
        defer { fresh.remove() }
        let m = fresh.model
        await m.reloadDataPresence()
        #expect(m.arrival == .setup)
        #expect(spy.asks == 0 && spy.probes == 0)

        let flow = GooseSourceFlow()
        let services = GooseSourceServices.live(m)
        let host = UIHostingController(
            rootView: SetupScreen()
                .environment(m)
                .environment(\.gooseSourceServices, services)
                .environment(\.gooseTheme, m.theme)
        )
        host.loadViewIfNeeded()
        host.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        host.view.layoutIfNeeded()

        let unpaired = GooseStrapStatus(link: .unpaired, batteryPct: nil, paired: false)
        let initialStates = GooseSourceLayout.states(
            sample: false,
            strapConnectOffered: true,
            strap: unpaired,
            health: m.healthStatus.map(\.label),
            healthBusy: flow.healthBusy,
            archiveStatus: flow.archiveStatus,
            archiveBusy: flow.archiveBusy
        )
        let orderedKinds = GooseSourceKind.allCases
        #expect(orderedKinds.map(\.title) == ["Apple Health", "WHOOP Strap", "Import archive", "Try Sample Data"])
        #expect(initialStates[.strap]?.status == GooseSourceRows.defaultStatus(for: .strap, isSample: false))
        for kind in orderedKinds {
            #expect(Self.copyViolations([kind.title, kind.scope]) == [], "\(kind)")
            #expect(initialStates[kind]?.isBusy == false)
        }
        // Each row opens its own dedicated flow handler once consent is accepted.
        m.acceptConsent()
        let rowActions = flow.actions(services)
        for kind in orderedKinds {
            #expect(rowActions[kind] != nil, "\(kind)")
        }
        rowActions[.archive]?()
        #expect(flow.importerOpen && spy.asks == 0)
        flow.importerOpen = false

        // Negative control: deny Health access and return. Apple Health reports access unavailable while the other three retain their state.
        rowActions[.appleHealth]?()
        #expect(flow.healthBusy)
        await flow.settle()
        #expect(spy.asks == 1 && !flow.healthBusy)
        let afterDenialStates = GooseSourceLayout.states(
            sample: false,
            strapConnectOffered: true,
            strap: unpaired,
            health: m.healthStatusLabel,
            healthBusy: flow.healthBusy,
            archiveStatus: flow.archiveStatus,
            archiveBusy: flow.archiveBusy
        )
        #expect(afterDenialStates[.appleHealth]?.status == HealthAccess.Status.denied.label)
        #expect(afterDenialStates[.strap] == initialStates[.strap])
        #expect(afterDenialStates[.archive] == initialStates[.archive])
        #expect(afterDenialStates[.sample] == initialStates[.sample])

        // Negative control on copyViolations: each banned kind is caught, and plain words (lowercase milligrams included) are not.
        for bad in ["Take 38 MG", "Chrono", "Restore a .noopbak file", "noop-backup-20261201-000000.noopbak", "opcode 23",
                    "Frame 0x2F", "SpaceGrotesk-OFL.txt", "Tip: swipe to continue", "Welcome to Goose!", "DUE RIGHT NOW"] {
            #expect(!Self.copyViolations([bad]).isEmpty, "\(bad) passed")
        }
        #expect(Self.copyViolations(["38 mg caffeine", "Connect a source", "1,204 records imported", "Backup saved"]) == [])
    }

    // MARK: Info.plist

    @Test func thePlistClaimsOnlyWhatGooseDoesWithFilesBluetoothAndHealth() async throws {
        let info = try #require(Bundle.main.infoDictionary)
        // One exported type, the backup, with the suffix the export writes and the picker filters on.
        let exported = try #require(info["UTExportedTypeDeclarations"] as? [[String: Any]])
        #expect(exported.count == 1)
        #expect(exported.first?["UTTypeIdentifier"] as? String == GooseArchiveTypes.backupTypeIdentifier)
        let tags = exported.first?["UTTypeTagSpecification"] as? [String: Any]
        #expect(tags?["public.filename-extension"] as? [String] == [GooseArchiveTypes.backupExtension])
        #expect(UTType(filenameExtension: GooseArchiveTypes.backupExtension) == GooseArchiveTypes.backup)
        #expect(GooseArchiveTypes.backup.conforms(to: .data) && !GooseArchiveTypes.backup.isDynamic)
        #expect(GooseBackupExport.fileName(at: Date()).hasSuffix("." + GooseArchiveTypes.backupExtension))
        #expect(GooseArchiveTypes.importable == [.zip, .commaSeparatedText, .xml, .json, GooseArchiveTypes.backup])
        // Goose opens files only through its own picker and saves only through the export sheet: it is not a document
        // app, does not open files in place, and does not expose its Documents folder.
        for key in ["UTImportedTypeDeclarations", "CFBundleDocumentTypes", "UIFileSharingEnabled", "LSSupportsOpeningDocumentsInPlace",
                    "UISupportsDocumentBrowser"] {
            #expect(info[key] == nil, "\(key) is claimed")
        }
        // Background: the strap link and the Health write-back refresh, and no third mode.
        #expect(info["UIBackgroundModes"] as? [String] == ["bluetooth-central", "fetch"])
        #expect(info["BGTaskSchedulerPermittedIdentifiers"] as? [String] == [HealthWritebackBackgroundScheduler.taskIdentifier])
        // The three prompts the source rows can raise each have plain words; write-back is claimed because it exists.
        for key in ["NSBluetoothAlwaysUsageDescription", "NSHealthShareUsageDescription", "NSHealthUpdateUsageDescription"] {
            let words = try #require(info[key] as? String, "\(key)")
            #expect(words.count > 40 && Self.copyViolations([words]) == [], "\(key): \(words)")
        }
        #expect(!HealthAccess.shareTypes.isEmpty)
        #expect(info["NSBluetoothPeripheralUsageDescription"] == nil && info["NSLocalNotificationUsageDescription"] == nil)

        // The picker offers `.json` for vaults (`DC-DUR-689`), while unrelated JSON objects are rejected and file ownership claims stay nil.
        let s = try Scratch()
        let coordinator = GooseImportServiceTests.coordinator(s)
        let unrelatedJson = s.root.appendingPathComponent("export.json")
        try Data("{}".utf8).write(to: unrelatedJson)
        await #expect(throws: GooseImportService.Failure.unsupported) { try await coordinator.importFile(unrelatedJson) }

        let vaultSource = try SqliteBiohackStore(path: nil, zone: .utc, clock: { 1_796_083_200 })
        try await vaultSource.logDose(try GooseBackupExportTests.dose("vault-plist-1", "caffeine", 75, .mg, at: 1_793_694_600))
        let vaultPayload = try await vaultSource.exportBackupJson(nowMs: 1_796_083_200_000)
        let vaultFile = s.root.appendingPathComponent("doses-vault.json")
        try Data(vaultPayload.utf8).write(to: vaultFile)
        let vaultReceipt = try await coordinator.importFile(vaultFile)
        guard case .vault(let summary) = vaultReceipt else {
            Issue.record("Expected validated vault JSON to import via .vault receipt")
            return
        }
        #expect(summary.doseCount == 1 && summary.addedDoses == 1)
        #expect(try await liveRows(coordinator).doses == ["vault-plist-1"])
    }

    // MARK: UI-test cold start

    #if DEBUG
    @Test func theUITestColdStartIsOptInAndIsolatedByToken() throws {
        #expect(GooseUITestColdStart(arguments: ["Goose"]) == nil)
        #expect(GooseUITestColdStart(arguments: ["Goose", GooseUITestColdStart.argument]) == nil) // no token
        #expect(GooseUITestColdStart(arguments: ["Goose", GooseUITestColdStart.argument, "../.."]) == nil) // nothing usable
        #expect(GooseUITestColdStart.current == nil) // the test host is a normal launch
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("goose-cold-test-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let a = try #require(GooseUITestColdStart(arguments: ["Goose", GooseUITestColdStart.argument, "a-1"], root: root))
        let b = try #require(GooseUITestColdStart(arguments: ["Goose", GooseUITestColdStart.argument, "../b/2"], root: root))
        defer { for name in ["a-1", "b2"] { UserDefaults().removePersistentDomain(forName: "goose.uitest.cold.\(name)") } }
        #expect(a.archivePaths.core.deletingLastPathComponent().lastPathComponent == "goose-uitest-cold-a-1")
        #expect(b.archivePaths.core.deletingLastPathComponent().lastPathComponent == "goose-uitest-cold-b2") // never a path
        #expect(a.archivePaths.core != b.archivePaths.core && a.store !== b.store && a.defaults !== b.defaults)
        #expect(a.archivePaths.core.path.hasPrefix(root.path) && b.archivePaths.journal.path.hasPrefix(root.path))
    }
    #endif
}

extension GooseColdStartTests {
    private func replacementArchive(_ id: String, in destination: Install) async throws -> URL {
        let source = try Scratch()
        try await GooseImportServiceTests.seed(source, id: id)
        let journal = try source.journal()
        let suite = "goose.tests.replacement.\(UUID().uuidString)"
        let settings = try #require(UserDefaults(suiteName: suite))
        defer { settings.removePersistentDomain(forName: suite) }
        settings.set(true, forKey: GooseDosePrefs.hideCompoundNamesKey)
        let archive = try await GooseBackupExportTests.withCore(source.corePath) { core in
            try await GooseBackupExport.stage(journal: journal, core: core, corePath: source.corePath, root: source.staging,
                now: Date(timeIntervalSince1970: 1_796_083_200), appVersion: "test", appBuild: "1",
                defaults: settings, pages: settings, bloodworkDirectory: source.root.appendingPathComponent("reports"))
        }
        try await journal.close()
        let url = destination.scratch.root.appendingPathComponent("\(id).noopbak")
        try FileManager.default.copyItem(at: archive.url, to: url)
        return url
    }

    private func isolatedPaths(_ install: Install) -> GooseArchiveRestore.Paths {
        GooseArchiveRestore.Paths(core: install.paths.core, journal: install.paths.journal, defaultsSuiteName: install.suite,
                                  bloodworkDirectory: install.scratch.root.appendingPathComponent("reports"))
    }

    @Test func replacementConfirmedBeforeAnotherCommitCannotReserveTheNewWriter() async throws {
        let fresh = try install(isolated: true)
        defer { fresh.remove() }
        let model = fresh.model, paths = isolatedPaths(fresh)
        await model.reloadDataPresence()
        model.acceptConsent()
        let first = try await replacementArchive("first", in: fresh)
        let winner = try await replacementArchive("winner", in: fresh)
        let admission = fresh.coordinator.admission
        let shownWriter = admission.generation, session = model.liveSourceGeneration
        var services = GooseSourceServices.live(model)
        var stale: GooseArchiveImport?
        services.importArchive = { url, confirmed, writer in
            #expect(writer == shownWriter)
            if confirmed {
                // The confirmation has passed the UI checks. Another import finishes
                // before the first prepared file can acquire its restore reservation.
                let result = await model.importArchive(winner, replaceLocalData: true, paths: paths)
                #expect(result == .imported(GooseAppModel.importRestored))
            }
            let result = await model.importArchive(url, replaceLocalData: confirmed, expectedWriter: writer, paths: paths)
            if confirmed { stale = result }
            return result
        }
        let flow = GooseSourceFlow()
        flow.picked(first, services)
        await flow.settle()
        flow.confirm(try #require(flow.prompt), services)
        await flow.settle()
        #expect(stale == .failed(.storeBusy))
        #expect(admission.generation == shownWriter + 1 && model.liveSourceGeneration == session + 1)
        let rows = try await liveRows(fresh.coordinator)
        #expect(rows.doses == ["winner"] && rows.meals == ["winner"])
        #expect(GooseStoreFileLock.restoreSettled(in: fresh.scratch.root))
    }

    @Test(arguments: ["settings", "exclusion", "marker"])
    func replacementRetiresTheLiveSessionBeforePublicationAndRetriesOnlyWhatIsOwed(_ failure: String) async throws {
        let fresh = try install(isolated: true)
        defer { fresh.remove() }
        let model = fresh.model, paths = isolatedPaths(fresh)
        let archive = try await replacementArchive("replacement", in: fresh)
        await model.reloadDataPresence()
        model.acceptConsent()
        model.refresh()
        await model.settle()
        let old = GooseDoseRecord(id: "prior", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: 1_793_725_800)
        #expect(await model.logDose(old, source: .live)?.value == .saved)
        await model.settle()
        #expect(!model.journal.receipts.isEmpty)
        let prefs = model.sources.widgetSession.prefs
        prefs.hideCompoundNames = false
        prefs.saveReceipt(IntakeUndoReceipt(doseId: "prior", slotKey: "prior", scheduleId: "prior", compoundId: "",
                                            compoundName: "", creditedStock: 0, committedAtMs: 1_793_725_800_000))
        let session = model.liveSourceGeneration, mode = model.sources.modeGeneration
        let revisions = fresh.coordinator.revisions, revision = revisions.revision
        let previous = try #require(prefs.externalGeneration)
        if failure == "settings" {
            try FileManager.default.createDirectory(at: paths.durablePreferencesFile, withIntermediateDirectories: false)
        }
        let exclude = GooseDosePrefs.excludeFromBackup
        let result = await GooseDosePrefs.$excludeFromBackup.withValue({ file in
            if try Data(contentsOf: file) != Data("-1".utf8) {
                if failure == "exclusion" { throw POSIXError(.EIO) }
                if failure == "marker" {
                    try FileManager.default.removeItem(at: file)
                    return
                }
            }
            try exclude(file)
        }) {
            await model.importArchive(archive, replaceLocalData: true, paths: paths)
        }
        #expect(model.liveSourceGeneration == session + 1 && model.sources.modeGeneration == mode + 1)
        #expect(model.journal.receipts.isEmpty && prefs.storedReceipt == nil)
        #expect(revisions.revision > revision)
        let rows = try await liveRows(fresh.coordinator)
        #expect(rows.meals == ["replacement"] && rows.doses == ["replacement"])
        #expect(prefs.externalGeneration == nil && prefs.liveGeneration == nil)
        let restart = GooseWidgetSession(defaults: fresh.defaults, directory: fresh.scratch.root)
        if failure == "settings" {
            #expect(result == .failed(.restoreFinishing))
            #expect(!prefs.restoreSettled)
            #expect(throws: (any Error).self) { try restart.resumeIfPaused() }
            #expect(throws: (any Error).self) { try GooseStoreFileLock(directory: fresh.scratch.root, exclusive: false) }
            await model.reloadDataPresence()
            #expect(prefs.externalGeneration == nil)
            try FileManager.default.removeItem(at: paths.durablePreferencesFile)
            try GooseArchiveRestore.recoverBeforeOpen(paths)
        } else {
            #expect(result == .imported(GooseAppModel.importRestored))
        }
        #expect(prefs.restoreSettled && prefs.hideCompoundNames)
        await model.reloadDataPresence()
        let published = try #require(restart.prefs.externalGeneration)
        #expect(published != previous)
        await model.reloadDataPresence()
        #expect(restart.prefs.externalGeneration == published && model.liveSourceGeneration == session + 1)
        #expect(model.journal.receipts.isEmpty && prefs.storedReceipt == nil)
    }

    @Test func nativeRefusalRevokesAccessAndRecoveryGrantsItAgain() async throws {
        let locked = Flag(false)
        let first = try install(isolated: true)
        defer { first.remove() }
        await first.model.reloadDataPresence()
        first.model.acceptConsent()
        let prefs = first.model.sources.widgetSession.prefs
        #expect(prefs.externalGeneration != nil)
        locked.set(true)
        let next = try install(locked: locked, isolated: true, seededFrom: (first.scratch, first.defaults, first.suite))
        await next.model.reloadDataPresence()
        #expect(prefs.externalGeneration == nil)
        locked.set(false)
        await next.model.reloadDataPresence()
        #expect(prefs.externalGeneration != nil)
    }
}
