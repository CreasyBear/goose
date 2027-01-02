import Foundation
import StrandCore
import SwiftUI
import Testing
@testable import GooseiOS

/// The wiring around the commit gates, on a real `GooseAppModel` over an inert store (every store open is refused, so
/// nothing touches a database): where the scene starts, which paths ask for scoring, and when a commit rebuilds.
@MainActor
@Suite(.serialized)
struct GooseCommitWiringTests {
    private func liveModel(analysis: GooseAnalysisRunner? = nil) throws -> (GooseAppModel, String) {
        let suite = "goose.tests.commit-wiring.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        let model = GooseAppModel(arguments: [], defaults: defaults, store: GooseStoreCoordinator.inert,
                                  liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
                                  readHealth: { .notRequested }, requestHealth: { .notRequested }, analysis: analysis)
        #expect(model.mode == .live)
        return (model, suite)
    }

    // MARK: Where the scene starts

    @Test func aSceneThatConnectsInTheBackgroundStartsTheGateAway() throws {
        let (model, suite) = try liveModel()
        let background = CoreAnalysis.Background.isBackground
        defer { CoreAnalysis.Background.setPacing(background: background) }
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        model.sources.sceneIsInFrontAtStart = { false }
        model.sources.seedSceneActivity()
        #expect(!model.snapshots.rebuildsLikeForeground)
        #expect(CoreAnalysis.Background.isBackground)
        // The owner opens the app: the scene's first `.active` brings the gate back to the foreground rule.
        model.snapshots.sceneActivityChanged(isActive: true)
        #expect(model.snapshots.rebuildsLikeForeground)
    }

    @Test func aSceneThatStartsInFrontKeepsTheForegroundRule() throws {
        let (model, suite) = try liveModel()
        let background = CoreAnalysis.Background.isBackground
        defer { CoreAnalysis.Background.setPacing(background: background) }
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        model.sources.sceneIsInFrontAtStart = { true }
        model.sources.seedSceneActivity()
        #expect(model.snapshots.rebuildsLikeForeground)
        #expect(!CoreAnalysis.Background.isBackground)
        model.scenePhaseChanged(.inactive)
        #expect(!CoreAnalysis.Background.isBackground)
        model.scenePhaseChanged(.background)
        #expect(CoreAnalysis.Background.isBackground)
        model.scenePhaseChanged(.active)
        #expect(!CoreAnalysis.Background.isBackground)
    }

    // MARK: What asks for scoring

    private func emptyLedgerRunner() -> GooseAnalysisRunner {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("goose-wiring-ledger-\(UUID().uuidString).json")
        return GooseAnalysisRunner(store: GooseStoreCoordinator.inert, ledger: GooseOffloadLedger(file: { file }))
    }

    @Test func theCommitRefreshNeverAsksForScoring() async throws {
        let runner = emptyLedgerRunner()
        let (model, suite) = try liveModel(analysis: runner)
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        // The model's own commit-refresh hook, as a live heart-rate commit runs it.
        let hook = try #require(model.snapshots.onCommitRefresh)
        for _ in 0..<3 { hook() }
        #expect(runner.requestCount == 0)
        model.sources.requestDirtyScores(for: .storeCommit)
        #expect(runner.requestCount == 0)
        // A finished history batch and a foreground do ask.
        model.sources.requestDirtyScores(for: .strapHistoryBatch)
        #expect(runner.requestCount == 1)
        model.sources.requestDirtyScores(for: .foreground)
        #expect(runner.requestCount == 2)
        await runner.settle()
    }

    // MARK: When a commit rebuilds

    private func until(seconds: Double, _ check: () -> Bool) async throws -> Bool {
        let deadline = ContinuousClock.now.advanced(by: .seconds(seconds))
        while ContinuousClock.now < deadline {
            if check() { return true }
            try await Task.sleep(for: .milliseconds(100))
        }
        return check()
    }

    @Test func commitsRebuildInFrontAndAwayOnlyOnceBackInFront() async throws {
        let (model, suite) = try liveModel(analysis: emptyLedgerRunner())
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        var rebuilds = 0
        model.snapshots.onCommitRefresh = { rebuilds += 1 }
        model.observeStoreCommits()
        // In front: a commit rebuilds. (The observer first records the revision it joins at, so commit until one lands.)
        #expect(try await until(seconds: 8) {
            if rebuilds > 0 { return true }
            GooseStoreRevisions.shared.committed()
            return false
        })

        // Away: let any rebuild already queued run out its 2 s throttle, then commits only mark the bundle stale.
        model.snapshots.sceneActivityChanged(isActive: false)
        try await Task.sleep(for: .milliseconds(2_500))
        let away = rebuilds
        for _ in 0..<5 {
            GooseStoreRevisions.shared.committed()
            try await Task.sleep(for: .milliseconds(50))
        }
        try await Task.sleep(for: .milliseconds(500))
        #expect(rebuilds == away)

        // Back in front: the held-back commits rebuild, once the throttle allows.
        model.snapshots.sceneActivityChanged(isActive: true)
        #expect(try await until(seconds: 4) { rebuilds > away })
    }
}
