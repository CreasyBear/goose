import Foundation
import GooseAppState
import GooseBiohack
import Testing
import WhoopStore
@testable import GooseiOS

/// Launch never waits on Apple Health: HealthKit's status call is a synchronous XPC round trip that hung the main thread
/// in `GooseAppModel.init` when the simulator's Health daemon stopped answering (PR #308 UI run). The model starts
/// unknown ("Checking"), reads off the main actor, and only the newest read or request lands.
@MainActor
@Suite(.serialized)
struct GooseHealthStatusStartupTests {
    /// The test controls the order. Timeouts only fail a missing call or release an unanswered one.
    @MainActor
    final class HeldHealth {
        private(set) var calls = 0
        private var pending: [Int: CheckedContinuation<HealthAccess.Status, Never>] = [:]
        private var closed = false

        nonisolated var provider: @Sendable () async -> HealthAccess.Status { { await self.next() } }

        private func next() async -> HealthAccess.Status {
            guard !closed else { return .unprovisioned }
            calls += 1
            let n = calls
            let timeout = Task {
                try await Task.sleep(for: .seconds(10))
                guard let held = pending.removeValue(forKey: n) else { return }
                Issue.record("Health call \(n) timed out waiting for an answer")
                held.resume(returning: .unprovisioned)
            }
            defer { timeout.cancel() }
            return await withCheckedContinuation { pending[n] = $0 }
        }

        /// Returns once call number `n` (1-based) is parked.
        func waitForCall(_ n: Int, sourceLocation: SourceLocation = #_sourceLocation) async throws {
            let deadline = ContinuousClock.now + .seconds(5)
            while calls < n && ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(5))
            }
            try #require(pending[n] != nil, "Expected parked Health call \(n), saw \(calls) calls", sourceLocation: sourceLocation)
        }

        func answer(_ n: Int, _ status: HealthAccess.Status) {
            guard let held = pending.removeValue(forKey: n) else {
                Issue.record("Health call \(n) is not parked")
                return
            }
            held.resume(returning: status)
        }

        func close() {
            closed = true
            for held in pending.values { held.resume(returning: .unprovisioned) }
            pending.removeAll()
        }
    }

    /// Start with empty, private stores. A consented Setup tap can request Health before the shell's first read.
    @MainActor
    private final class LiveSetup {
        let read = HeldHealth(), request = HeldHealth()
        private let suite = "goose.tests.health.live.\(UUID().uuidString)"
        private let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        private let previousFiles = GooseInSample.files

        func start() async throws -> GooseAppModel {
            try #require(!GooseStrapLink.reconnects, "Health tests require a simulator without a reconnecting strap")
            let defaults = try #require(UserDefaults(suiteName: suite))
            let ledger = GooseOffloadLedger { [root] in root.appendingPathComponent("ledger.json") }
            let store = GooseStoreCoordinator(
                whoopHandle: GooseWhoopStoreHandle { try await WhoopStore.inMemory() },
                openBiohack: { try SqliteBiohackStore(path: nil, zone: .utc, clock: { 1_772_841_600 }) },
                offloadLedger: ledger, admission: GooseWriterAdmission(), revisions: GooseStoreRevisions()
            )
            let model = GooseAppModel(
                arguments: [], defaults: defaults, store: store,
                liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
                readHealth: read.provider, requestHealth: request.provider,
                analysis: GooseAnalysisRunner(store: store, ledger: ledger, body: { GooseBody.entered([defaults]) }),
                backupStagingRoot: root.appendingPathComponent("staging"), ownPages: defaults,
                ownFiles: .folder(root), sampleRoot: root.appendingPathComponent("sample")
            )
            await model.start()
            await model.settlePresence()
            try #require(model.localDataStatus == .empty && model.arrival == .setup)
            model.acceptConsent()
            try #require(model.consentAccepted && model.arrival == .setup && model.healthTask == nil)
            #expect(read.calls == 0 && request.calls == 0)
            return model
        }

        func close() {
            read.close()
            request.close()
            GooseInSample.files = previousFiles
            UserDefaults.standard.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: root)
        }
    }

    private func model(_ read: HeldHealth, request: HeldHealth? = nil) throws -> GooseAppModel {
        let suite = "goose.tests.health.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        // The user's own data, over a store that opens nothing: Apple Health is not asked while sample data opens or shows.
        return GooseAppModel(arguments: [], defaults: defaults, store: .inert, readHealth: read.provider,
                             requestHealth: (request ?? HeldHealth()).provider)
    }

    @Test func initReadsNothingAndShowsChecking() throws {
        let read = HeldHealth()
        let model = try model(read)
        #expect(read.calls == 0)
        #expect(model.healthStatus == nil)
        #expect(model.healthStatusLabel == "Checking")
    }

    @Test func aHeldReadLeavesTheMainActorFreeAndItsAnswerLandsLater() async throws {
        let read = HeldHealth()
        defer { read.close() }
        let model = try model(read)
        model.refreshHealthStatus()
        try await read.waitForCall(1)
        // The read is parked and this main-actor test is still running: nothing waited on it.
        #expect(model.healthStatus == nil && model.healthStatusLabel == "Checking")
        model.stepDay(-1) // the shell stays usable while Health is unknown
        #expect(model.selectedDay.epochDay == model.today.epochDay - 1)
        read.answer(1, .denied)
        await model.healthTask?.value
        #expect(model.healthStatus == .denied && model.healthStatusLabel == "Denied in Settings")
        await model.settle()
    }

    @Test func eventsDuringAHeldReadCoalesceIntoOneFollowUpWhoseAnswerWins() async throws {
        let setup = LiveSetup()
        defer { setup.close() }
        let model = try await setup.start()
        let read = setup.read
        model.completeOnboarding()
        try #require(model.arrival == .shell)
        model.scenePhaseChanged(.active) // first active
        try await read.waitForCall(1)
        let loop = try #require(model.healthTask)
        for _ in 0..<3 { model.scenePhaseChanged(.active) } // three foregrounds while Health is silent
        #expect(read.calls == 1) // one in flight, the rest only flag a follow-up
        read.answer(1, .notRequested) // older than the foregrounds: dropped
        try await read.waitForCall(2)
        #expect(model.healthStatus == nil)
        read.answer(2, .available)
        await loop.value
        #expect(read.calls == 2 && model.healthStatus == .available && model.healthTask == nil)
        await model.settle()
    }

    @Test func aRequestDuringABurstWinsOverEveryReadThatStartedBeforeItsAnswer() async throws {
        let setup = LiveSetup()
        defer { setup.close() }
        let model = try await setup.start()
        let read = setup.read, request = setup.request
        model.completeOnboarding()
        try await read.waitForCall(1)
        let loop = try #require(model.healthTask)
        model.scenePhaseChanged(.active)
        model.scenePhaseChanged(.active)
        let ask = Task { await model.requestHealthAccess() }
        try await request.waitForCall(1)
        read.answer(1, .notRequested) // started before the request: dropped
        try await read.waitForCall(2) // the one coalesced follow-up, begun while the prompt is up
        request.answer(1, .available)
        await ask.value
        #expect(model.healthStatus == .available)
        read.answer(2, .notRequested) // began before the grant landed: dropped
        await loop.value
        #expect(read.calls == 2 && request.calls == 1 && model.healthStatus == .available && model.healthTask == nil)

        model.scenePhaseChanged(.active) // back from Settings, sharing turned off
        try await read.waitForCall(3)
        read.answer(3, .denied)
        await model.healthTask?.value
        #expect(read.calls == 3 && model.healthStatus == .denied)
    }

    @Test func aRequestSupersedesAReadInFlightAndALaterReadSupersedesIt() async throws {
        let setup = LiveSetup()
        defer { setup.close() }
        let model = try await setup.start()
        let read = setup.read, request = setup.request
        model.completeOnboarding()
        let launchRead = model.healthTask
        try await read.waitForCall(1)
        let ask = Task { await model.requestHealthAccess() }
        try await request.waitForCall(1)
        request.answer(1, .available)
        await ask.value
        #expect(model.healthStatus == .available)
        read.answer(1, .notRequested) // the launch read was started before the grant
        await launchRead?.value
        #expect(model.healthStatus == .available)

        model.scenePhaseChanged(.active) // back from Settings, where the owner turned sharing off
        try await read.waitForCall(2)
        read.answer(2, .denied)
        await model.healthTask?.value
        #expect(model.healthStatus == .denied)
    }

    /// A shell read that overtakes a Setup request and answers first (stale, pre-grant) must not stay final: the
    /// superseded request answer asks for one fresh read after it, and that read's true answer lands.
    @Test func aReadThatOvertakesARequestAndAnswersFirstIsFollowedByAPostAnswerRead() async throws {
        let setup = LiveSetup()
        defer { setup.close() }
        let model = try await setup.start()
        let read = setup.read, request = setup.request
        let ask = Task { await model.requestHealthAccess() }
        try await request.waitForCall(1)
        model.completeOnboarding() // no read loop was running
        try await read.waitForCall(1)
        read.answer(1, .notRequested) // read before the grant
        await model.healthTask?.value
        #expect(model.healthStatus == .notRequested)
        request.answer(1, .available)
        await ask.value
        try await read.waitForCall(2) // one fresh read, after the answer, with no further foreground event
        read.answer(2, .available)
        await model.healthTask?.value
        #expect(read.calls == 2 && model.healthStatus == .available && model.healthTask == nil)
    }

    /// The other order: the request answers while the overtaking read is still held. The stale read is dropped and the
    /// coalesced post-answer read lands the truth, here a denial.
    @Test func aRequestAnsweringWhileAnOvertakingReadIsHeldEndsOnThePostAnswerRead() async throws {
        let setup = LiveSetup()
        defer { setup.close() }
        let model = try await setup.start()
        let read = setup.read, request = setup.request
        let ask = Task { await model.requestHealthAccess() }
        try await request.waitForCall(1)
        model.completeOnboarding()
        try await read.waitForCall(1)
        let loop = try #require(model.healthTask)
        request.answer(1, .denied)
        await ask.value
        #expect(read.calls == 1 && model.healthStatus == nil) // the follow-up only coalesces behind the held read
        read.answer(1, .available) // stale: started before the answer
        try await read.waitForCall(2)
        #expect(model.healthStatus == nil)
        read.answer(2, .denied)
        await loop.value
        #expect(read.calls == 2 && model.healthStatus == .denied && model.healthTask == nil)
    }

    /// A superseded request leaves the status to a newer request still in flight: no extra read, the newer answer lands.
    @Test func aNewerRequestSettlesAnOlderOnesSupersededAnswerWithoutARead() async throws {
        let read = HeldHealth(), request = HeldHealth()
        defer { read.close(); request.close() }
        let model = try model(read, request: request)
        let first = Task { await model.requestHealthAccess() }
        try await request.waitForCall(1)
        let second = Task { await model.requestHealthAccess() }
        try await request.waitForCall(2)
        request.answer(1, .notRequested)
        await first.value
        #expect(read.calls == 0 && model.healthTask == nil && model.healthStatus == nil)
        request.answer(2, .available)
        await second.value
        #expect(read.calls == 0 && model.healthStatus == .available)
    }

    @Test func theModelNeverCallsHealthKitSynchronously() async throws {
        let setup = LiveSetup()
        defer { setup.close() }
        let model = try await setup.start()
        let read = setup.read, request = setup.request
        let navigator = GooseNavigator()

        // 1. Positive: startup publishes a usable pending state while the provider is held,
        // an independent @MainActor UI heartbeat runs freely, and releasing updates status once.
        var heartbeats = 0
        let heartbeatTask = Task { @MainActor in
            for _ in 0..<3 {
                heartbeats += 1
                await Task.yield()
            }
        }
        model.completeOnboarding()
        try await read.waitForCall(1)
        await heartbeatTask.value
        #expect(heartbeats == 3)
        #expect(model.healthStatus == nil && model.healthStatusLabel == "Checking")

        read.answer(1, .available)
        await model.healthTask?.value
        #expect(read.calls == 1)
        #expect(model.healthStatus == .available && model.healthStatusLabel == HealthAccess.Status.available.label)

        // 2. Negative control: deny a delayed request while navigating; require unavailable state,
        // responsive navigation, and zero stale authorised value even if an older read resolves `.available`.
        model.scenePhaseChanged(.active)
        try await read.waitForCall(2)
        model.scenePhaseChanged(.active) // queue the follow-up behind the parked pre-denial read
        let delayedAsk = Task { await model.requestHealthAccess() }
        try await request.waitForCall(1)

        // Navigation and date stepping remain responsive while the Health request is parked.
        navigator.select(.journal)
        navigator.selectJournal(.food)
        model.stepDay(-2)
        #expect(navigator.tab == .journal && navigator.journalSegment == .food)
        #expect(model.selectedDay.epochDay == model.today.epochDay - 2)

        request.answer(1, .denied)
        await delayedAsk.value
        #expect(model.healthStatus == .denied && model.healthStatusLabel == "Denied in Settings")

        // Stale pre-denial read resolving `.available` cannot overwrite the denied state; coalesced post-denial read confirms `.denied`.
        read.answer(2, .available)
        try await read.waitForCall(3)
        #expect(model.healthStatus == .denied)
        read.answer(3, .denied)
        await model.healthTask?.value
        #expect(model.healthStatus == .denied && model.healthStatusLabel == "Denied in Settings")
        #expect(navigator.tab == .journal && navigator.journalSegment == .food)
    }
}
