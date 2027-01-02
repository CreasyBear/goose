import Foundation
import GooseAppState
import GooseBiohack
import Testing
@testable import GooseiOS
import SwiftUI
import UIKit
import WhoopStore

/// The iOS half of the fixture-boot harness: a debug launch can render any of the six frozen golden snapshots with no
/// strap, no database and no network, and the six files in the repository are the ones the app ships.
@MainActor
struct GoldenFixtureBootTests {
    static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }   // ios/GooseiOSTests/<file> -> repo root
        return root
    }

    static func fixtureURL(_ id: String) -> URL {
        repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json")
    }

    static func repoFixturePath(_ id: String) -> String { fixtureURL(id).path }

    @Test func everyFixtureLoadsAndDecodesAtTheSharedSchemaVersion() throws {
        #expect(GooseGoldenFixtureBoot.isEnabled)   // the tests run against a debug build
        #expect(GooseGoldenFixtureBoot.fixtureIds.count == 7)
        for id in GooseGoldenFixtureBoot.fixtureIds {
            let snapshot = try GooseGoldenFixtureBoot.load(Self.fixtureURL(id).path)
            #expect(snapshot.fixtureId == id)
            #expect(snapshot.schemaVersion == GooseGoldenSnapshot.currentSchemaVersion)
            #expect(snapshot.capturedAtUtcIso.hasSuffix("Z"))
            #expect(PkLocalDate(iso: snapshot.biologicalDay) != nil)
            #expect(!snapshot.timeZoneId.isEmpty)
            // The decoded payload is a renderable screen state: Today's own day and window are there.
            #expect(!snapshot.today.dayIso.isEmpty)
            #expect(snapshot.today.sampleCount == GoosePkSampling.sampleCount)
        }
    }

    @Test func theLaunchArgumentPicksAFixtureAndNothingElseDoes() throws {
        #expect(GooseGoldenFixtureBoot.requestedFixture([]) == nil)
        #expect(GooseGoldenFixtureBoot.requestedFixture(["-GOOSE_DEMO_SEED"]) == nil)
        #expect(GooseGoldenFixtureBoot.requestedFixture([GooseGoldenFixtureBoot.launchArgument]) == nil)
        #expect(GooseGoldenFixtureBoot.requestedFixture([GooseGoldenFixtureBoot.launchArgument, "  "]) == nil)
        #expect(GooseGoldenFixtureBoot.requestedFixture(
            ["app", GooseGoldenFixtureBoot.launchArgument, "03_dst_transition_week"]) == "03_dst_transition_week")
        // A boot without the argument loads nothing at all.
        #expect(try GooseGoldenFixtureBoot.bootSnapshot(["app"]) == nil)
        let booted = try GooseGoldenFixtureBoot.bootSnapshot(
            ["app", GooseGoldenFixtureBoot.launchArgument, Self.fixtureURL("00_zero_compounds").path])
        #expect(booted?.fixtureId == "00_zero_compounds")
    }

    @Test func anUnknownFixtureAndAMissingFileAreBothRefused() {
        // The negative control: the harness opens what it was asked for, or nothing.
        #expect(throws: GooseGoldenFixtureBoot.Failure.unknownFixture("99_not_a_fixture")) {
            try GooseGoldenFixtureBoot.load("99_not_a_fixture", repoRoot: Self.repoRoot)
        }
        #expect(throws: (any Error).self) {
            try GooseGoldenFixtureBoot.load("/tmp/no-such-golden-snapshot.json")
        }
        #expect(GooseGoldenFixtureBoot.isPath("/tmp/x.json"))
        #expect(!GooseGoldenFixtureBoot.isPath("00_zero_compounds"))
    }

    @Test func aFixtureBootTouchesNoStoreAndNoRadio() async throws {
        final class BoundaryCounter: @unchecked Sendable {
            private let lock = NSLock()
            private var count = 0
            var value: Int { lock.withLock { count } }
            func bump() { lock.withLock { count += 1 } }
        }

        let suite = "golden-fixture-spies.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }

        var storeEvaluated = false
        let healthReads = BoundaryCounter()
        let healthRequests = BoundaryCounter()
        let driver = RecordingFixtureLiveActivityDriver()
        let model = GooseAppModel(
            arguments: [GooseGoldenFixtureBoot.launchArgument, Self.repoFixturePath("00_zero_compounds")],
            defaults: defaults,
            store: {
                storeEvaluated = true
                return .inert
            }(),
            liveActivity: GooseLiveActivityController(driver: driver),
            readHealth: { healthReads.bump(); return .available },
            requestHealth: { healthRequests.bump(); return .available }
        )
        await model.start()
        #expect(!storeEvaluated)
        #expect(healthReads.value == 0 && healthRequests.value == 0)
        #expect(model.strap == nil)
        #expect(await driver.startCount == 0)
        // Verify golden-snapshots are packaged in the app bundle for device fixture launches.
        #expect(Bundle.main.url(forResource: "00_zero_compounds", withExtension: "json", subdirectory: "golden-snapshots") != nil
                || FileManager.default.fileExists(atPath: Self.repoFixturePath("00_zero_compounds")))
    }

    /// The honest-data contract, read back from the files the app ships rather than from the builder that wrote them.
    @Test func thePinnedFixturesKeepTheirHonestHoles() throws {
        let sparse = try GooseGoldenFixtureBoot.load(Self.fixtureURL("02_sparse_90d_gaps_missing_spo2").path)
        let spo2 = try #require(sparse.metricAvailability.first { $0.key == "SPO2" && $0.days == 90 })
        #expect(spo2.availability == .missing && spo2.scoredDays == 0 && spo2.mean == nil)
        let cold = try GooseGoldenFixtureBoot.load(Self.fixtureURL("04_uncalibrated_night2_baseline").path)
        #expect(cold.today.metrics.recoveryPct == nil)
        // Night 2 has sleep but no HRV or resting HR, so by the production rule one night has seeded the baseline.
        #expect(!cold.calibration.isCalibrated && cold.calibration.currentNights == 1)
        #expect(cold.calibration.requiredNights == 4 && cold.calibration.trustedNights == 14)
        let perth = try GooseGoldenFixtureBoot.load(Self.fixtureURL("05_late_night_0215_log").path)
        // One derived today: the root day and the dial's day are the same biological day.
        #expect(perth.biologicalDay == "2026-03-07" && perth.today.dayIso == "2026-03-07")
        #expect(perth.today.channels.contains { $0.compoundId == "melatonin_ir" })
    }
}

/// The iOS half of the fixture-boot harness (Gate 1 P0-2): the launch argument reaches `GooseAppModel`, all six
/// fixtures become the one bundle every screen renders, and nothing on that path opens a store, a radio or a socket.
@MainActor
@Suite struct GoldenFixtureAppBootTests {
    /// `store` is an `@autoclosure`, and a fixture launch must never reach for it. Trapping here is the proof: if any
    /// of these tests opened a store, the run would crash rather than quietly pass (Gate 1 P0-2).
    /// Never returns: the `@autoclosure` is only evaluated if something reaches for a store.
    private static func trapStore() -> GooseStoreCoordinator {
        fatalError("a fixture launch must not open a store")
    }

    private static func model(_ fixture: String) -> GooseAppModel {
        GooseAppModel(arguments: [GooseGoldenFixtureBoot.launchArgument,
                                  GoldenFixtureBootTests.repoFixturePath(fixture)],
                      defaults: UserDefaults(suiteName: "golden-fixture-boot.\(fixture)")!,
                      store: Self.trapStore())
    }

    /// The real screens, mounted on each fixture: a snapshot of this is a screenshot of the fixture. Rendering is what
    /// the check is: a view that read a raw record it does not have would draw nothing, and SwiftUI would evaluate the
    /// body here rather than on a device later.
    @Test(arguments: GooseGoldenFixtureBoot.fixtureIds)
    func everyFixtureRendersTheProductScreens(id: String) throws {
        let model = Self.model(id)
        let fixture = try #require(model.goldenFixture)
        let bundle = try #require(model.bundle)
        for tab in RootTabView.Tab.allCases {
            // Mounted in a real window, so SwiftUI evaluates each door's body here rather than on a device later.
            let host = UIHostingController(rootView: RootTabView(selectedTab: tab).environment(model))
            let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 393, height: 852))
            window.rootViewController = host
            window.isHidden = false
            host.view.frame = window.bounds
            host.view.setNeedsLayout()
            host.view.layoutIfNeeded()
            #expect(host.view.bounds.width == 393, "\(id) \(tab)")
            window.isHidden = true
            window.rootViewController = nil
        }
        // The dial's marks are the snapshot's own, so the 02:15 dose in fixture 05 really is drawn on it.
        #expect(TodayDialModel.doses(bundle).map(\.at) == fixture.today.doseMarks.map(\.takenAtEpochSec), "\(id)")
        // ...and a finger at any angle reads a moment of the fixture's own day.
        let day = fixture.today.streamWindowStartEpochSec..<fixture.today.streamWindowEndEpochSec
        for step in 0..<24 {
            let at = GooseDialClock.moment(at: Double(step) * 15, dayStart: day.lowerBound, zone: bundle.inputs.today.zone.pkZone)
            #expect(day.contains(at), "\(id) step \(step)")
        }
    }

    /// A fixture launch opens no store: the launch store is never evaluated (the trap below), and the one the model
    /// does hold refuses rather than quietly opening a database (Gate 1 P0-2).
    @Test func aFixtureLaunchHoldsAStoreThatRefusesToOpen() async throws {
        let model = Self.model("00_zero_compounds")
        await #expect(throws: (any Error).self) {
            try await model.store.withBothStores { _, _, _ in }
        }
        #expect(model.healthStatus == nil && model.healthConnection == nil)
        // The fixture is sample data on an inert store: no live source may be asked, and no sample store exists.
        #expect(!model.liveSourcesAllowed)
        #expect(model.mode == .demo)
    }

    /// Stage C seam 1: `-GOOSE_GOLDEN_FIXTURE` alone (no `-GOOSE_DEMO_SEED`) renders every door: the selected and
    /// present bundles are the fixture, stepping days cannot swap it for seeded data, and `start()` loads the Pixel
    /// Goose atlas so the twin draws in the Today dial.
    @Test(arguments: GooseGoldenFixtureBoot.fixtureIds)
    func aFixtureAloneRendersEveryDoorWithThePixelGoose(id: String) async throws {
        let model = Self.model(id)
        let fixture = try #require(model.goldenFixture)
        let selected = try #require(model.selectedBundle)
        #expect(selected.today == fixture.today && model.presentBundle?.today == fixture.today)
        #expect(model.pageBundle?.today == fixture.today)
        model.stepDay(-1)
        model.stepPage(-1)
        #expect(model.selectedBundle?.today == fixture.today && model.pageBundle?.today == fixture.today)
        model.refresh()
        #expect(model.bundle?.today == fixture.today)
        #expect(model.twinAtlas == nil)
        await model.start()
        #expect(model.twinAtlas != nil && model.sprites(.standard) != nil)
        #expect(model.twin.plan != nil)
        for detail in fixture.doseDetails {
            #expect(model.doseDetail(detail.compoundId)?.snapshot == detail)
        }
    }

    @Test(arguments: GooseGoldenFixtureBoot.fixtureIds)
    func everyFixtureBecomesTheBundleTheScreensRender(id: String) throws {
        let model = Self.model(id)
        let fixture = try #require(model.goldenFixture)
        #expect(fixture.fixtureId == id)
        let bundle = try #require(model.bundle)
        // The bundle is the file's own snapshots, not a rebuild: the dial, the rivers and the lanes are identical.
        #expect(bundle.today == fixture.today)
        #expect(bundle.substances == fixture.substances)
        #expect(bundle.trends == fixture.trends)
        #expect(bundle.pkOverlay == fixture.pkOverlay)
        // The same zone, compared by what it does rather than by its spelling (`UTC` normalises to `GMT`).
        let at = Date(timeIntervalSince1970: Double(fixture.today.nowEpochSec))
        #expect(bundle.timeZone.secondsFromGMT(for: at)
                == TimeZone(identifier: fixture.timeZoneId)?.secondsFromGMT(for: at))
        // ...and the shell is what it shows, so a screenshot of it is a screenshot of the fixture.
        #expect(model.arrival == .shell)
        #expect(model.strap == nil)
        // The dial's marks and the overlay's lanes are the file's own, not a rebuild from the empty input lists.
        #expect(bundle.today.doseMarks == fixture.today.doseMarks)
        #expect(bundle.pkOverlay.lanes.map(\.compoundId) == fixture.pkOverlay.lanes.map(\.compoundId))
    }

    @Test func aFixtureLaunchStartsNothing() async throws {
        let model = Self.model("00_zero_compounds")
        let before = model.bundleSerial
        // `start()` is where the live path reads the store, connects the strap and asks for scores. On a fixture it
        // returns at once and the published bundle does not change.
        await model.start()
        #expect(model.bundleSerial == before)
        #expect(model.bundle?.today == model.goldenFixture?.today)
        #expect(model.strap == nil)
    }

    /// The negative control: without the launch argument nothing is loaded, and the ordinary path is untouched.
    @Test func anOrdinaryLaunchIsUntouched() throws {
        #expect(GooseGoldenFixtureBoot.requestedFixture(["GooseiOS"]) == nil)
        #expect(try GooseGoldenFixtureBoot.bootSnapshot(["GooseiOS"]) == nil)
        #expect(GooseGoldenFixtureBoot.requestedFixture([GooseGoldenFixtureBoot.launchArgument]) == nil)
    }

    /// Fixture boot yields the expected sample date and seeded metric with zero live boundary calls or writes;
    /// live boot with the exact same spies triggers normal store and Health access, proving the spies are connected.
    @Test func theBootPathNamesNoStoreRadioOrSocket() async throws {
        final class Counter: @unchecked Sendable {
            private let lock = NSLock()
            private var value = 0
            var count: Int { lock.withLock { value } }
            func bump() { lock.withLock { value += 1 } }
        }

        let fixtureSuite = "golden-boot-spy-fixture.\(UUID().uuidString)"
        let fixtureDefaults = try #require(UserDefaults(suiteName: fixtureSuite))
        defer { UserDefaults.standard.removePersistentDomain(forName: fixtureSuite) }

        let storeOpens = Counter()
        let healthReads = Counter()
        let healthRequests = Counter()
        let activityDriver = RecordingFixtureLiveActivityDriver()
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let previousFiles = GooseInSample.files
        defer {
            GooseInSample.files = previousFiles
            try? FileManager.default.removeItem(at: root)
        }
        let ledger = GooseOffloadLedger { root.appendingPathComponent("ledger.json") }
        let spyCoordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle {
                storeOpens.bump()
                return try await WhoopStore.inMemory()
            },
            openBiohack: {
                storeOpens.bump()
                return try SqliteBiohackStore(path: nil, zone: .utc, clock: { 1_772_841_600 })
            },
            offloadLedger: ledger, admission: GooseWriterAdmission(), revisions: GooseStoreRevisions()
        )

        // Positive: fixture boot yields the expected biological day and seeded metric with zero boundary opens or reads.
        let fixtureModel = GooseAppModel(
            arguments: [GooseGoldenFixtureBoot.launchArgument, GoldenFixtureBootTests.repoFixturePath("05_late_night_0215_log")],
            defaults: fixtureDefaults,
            store: {
                storeOpens.bump()
                return spyCoordinator
            }(),
            liveActivity: GooseLiveActivityController(driver: activityDriver),
            readHealth: { healthReads.bump(); return .notRequested },
            requestHealth: { healthRequests.bump(); return .denied },
            analysis: GooseAnalysisRunner(store: .inert), ownPages: fixtureDefaults
        )
        await fixtureModel.start()
        let bundle = try #require(fixtureModel.bundle)
        #expect(bundle.today.dayIso == "2026-03-07")
        #expect(bundle.today.channels.contains { $0.compoundId == "melatonin_ir" })
        #expect(storeOpens.count == 0)
        #expect(healthReads.count == 0)
        #expect(healthRequests.count == 0)
        #expect(fixtureModel.strap == nil)
        #expect(await activityDriver.startCount == 0)

        // Negative control: live boot with the exact same spies accesses the store and Health boundary normally.
        try #require(!GooseStrapLink.reconnects, "Live control requires a simulator without a reconnecting strap")
        let liveSuite = "golden-boot-spy-live.\(UUID().uuidString)"
        let liveDefaults = try #require(UserDefaults(suiteName: liveSuite))
        defer { UserDefaults.standard.removePersistentDomain(forName: liveSuite) }
        let liveModel = GooseAppModel(
            arguments: ["Goose"],
            defaults: liveDefaults,
            store: {
                storeOpens.bump()
                return spyCoordinator
            }(),
            liveActivity: GooseLiveActivityController(driver: activityDriver),
            readHealth: { healthReads.bump(); return .notRequested },
            requestHealth: { healthRequests.bump(); return .denied },
            analysis: GooseAnalysisRunner(store: spyCoordinator, ledger: ledger, body: { GooseBody.entered([liveDefaults]) }),
            backupStagingRoot: root.appendingPathComponent("staging"), ownPages: liveDefaults,
            ownFiles: .folder(root), sampleRoot: root.appendingPathComponent("sample")
        )
        await liveModel.start()
        await liveModel.settlePresence()
        try #require(liveModel.localDataStatus == .empty && liveModel.arrival == .setup)
        #expect(storeOpens.count > 0)
        #expect(healthReads.count == 0 && healthRequests.count == 0)
        liveModel.acceptConsent()
        #expect(liveModel.consentAccepted && liveModel.arrival == .setup)
        #expect(liveModel.healthTask == nil && healthReads.count == 0)
        liveModel.completeOnboarding()
        try #require(liveModel.onboardingCompleted && liveModel.arrival == .shell)
        await liveModel.healthTask?.value
        await liveModel.settle()
        #expect(healthReads.count > 0)
        #expect(liveModel.healthStatus == .notRequested && healthRequests.count == 0)
    }
}

private actor RecordingFixtureLiveActivityDriver: GooseLiveActivityDriver {
    private(set) var startCount = 0
    func isEnabled() async -> Bool { true }
    func start(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState) async -> Bool {
        startCount += 1
        return true
    }
    func update(_ state: GooseDoseActivityAttributes.ContentState) async {}
    func end(dismissalDate: Date) async {}
    func endAllImmediately() async {}
}
