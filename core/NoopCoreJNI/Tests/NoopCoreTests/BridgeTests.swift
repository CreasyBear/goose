import XCTest
import NoopCore

/// What the Android app gets from the core through the JNI entry points, checked without JNI.
final class BridgeTests: XCTestCase {
    func testTheRecipeIsTheCoresOwn() {
        XCTAssertGreaterThanOrEqual(Bridge.recipeVersion(), 31)
    }

    func testOpeningANewStoreRunsEveryMigration() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("bridge-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let applied = Bridge.openStore(path: dir.appendingPathComponent("noop.sqlite").path)
        XCTAssertGreaterThan(applied, 70, "a fresh store runs the whole migration list")
        XCTAssertEqual(Bridge.openStore(path: dir.appendingPathComponent("noop.sqlite").path), applied,
                       "reopening applies nothing new")
    }

    func testAnUnopenablePathIsANegativeAnswerNotACrash() {
        XCTAssertLessThan(Bridge.openStore(path: "/nonexistent-dir/x/y/noop.sqlite"), 0)
    }

    func testAMainActorJobRuns() async {
        let before = Bridge.mainActorProbeRuns
        Bridge.scheduleMainActorProbe()
        for _ in 0..<100 where Bridge.mainActorProbeRuns == before {
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTAssertEqual(Bridge.mainActorProbeRuns, before + 1)
    }

    @MainActor
    func testForegroundPacingLetsQueuedMainActorWorkRun() async {
        let wasBackground = CoreAnalysis.Background.isBackground
        CoreAnalysis.Background.resetForTesting(background: false)
        defer { CoreAnalysis.Background.resetForTesting(background: wasBackground) }

        var rendered = false
        DispatchQueue.main.async { rendered = true }
        var mark = DispatchTime.now().uptimeNanoseconds
        await CoreAnalysis.Background.pace(since: &mark)
        XCTAssertTrue(rendered)
    }

    func testMissingProtocolAssetRejectsResourceSetupBeforeASessionStarts() async {
        let answer = await CoreCall.run("core.setResources", #"{"dir":"/nonexistent-protocol-resources"}"#)
        XCTAssertEqual(answer, #"{"error":"protocolSchemaUnavailable"}"#)
    }

    func testRestRPCUsesTheNightTotalsAndStoredNeed() async throws {
        let answer = await CoreCall.run("math.rest", """
            {"sleepMinutes":480,"efficiency":0.92,"deepMinutes":90,"remMinutes":110,"needHours":8}
            """)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Double])
        XCTAssertEqual(json["value"], 90.07)
        let longerNeed = await CoreCall.run("math.rest", """
            {"sleepMinutes":480,"efficiency":0.92,"deepMinutes":90,"remMinutes":110,"needHours":10,"consistency":0.8}
            """)
        let adjusted = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(longerNeed.utf8)) as? [String: Double])
        XCTAssertEqual(adjusted["value"], 83.07)
        let absent = await CoreCall.run("math.rest", #"{"sleepMinutes":0,"efficiency":0.92,"needHours":8}"#)
        XCTAssertEqual(absent, #"{"value":null}"#)
    }

    func testSleepMethodExtrasOverrideLegacyABIWithoutLosingFallback() {
        var settings = CoreAnalysis.Settings.standard
        var profile = CoreAnalysis.Profile(age: 30, sex: "male", weightKg: 70, heightCm: 175, hrMaxOverride: 0)
        XCTAssertEqual(settings.analysisSettings.sleepStagerMethod, .v3)
        CoreAnalysis.applyExtras(#"{"sleepStagerMethod":"v2"}"#, to: &settings, profile: &profile)
        XCTAssertEqual(settings.analysisSettings.sleepStagerMethod, .v2)
        CoreAnalysis.applyExtras(#"{"sleepStagerMethod":"v1"}"#, to: &settings, profile: &profile)
        XCTAssertEqual(settings.analysisSettings.sleepStagerMethod, .v3, "a method that is gone is v3")
        CoreAnalysis.applyExtras(#"{"sleepStagerMethod":"v2"}"#, to: &settings, profile: &profile)
        CoreAnalysis.applyExtras(#"{"sleepStagerMethod":"invalid"}"#, to: &settings, profile: &profile)
        XCTAssertEqual(settings.analysisSettings.sleepStagerMethod, .v3)
    }

    /// An Android install that never touched its analysis choices scores like an untouched iPhone: the V3
    /// sleep stager, no wake check, the whole-night HRV window
    /// (the Apple `AppAnalysisHost` defaults). The core used to hard-wire Banister and the V1 stager here.
    @MainActor
    func testTheStandardAnalysisSettingsAreTheAppleDefaults() {
        let s = CoreAnalysis.Settings.standard.analysisSettings
        XCTAssertEqual(s.sleepStagerMethod, .v3)
        XCTAssertFalse(s.motionAwareWake)
        XCTAssertFalse(s.deepHrvWindow)
        let chosen = CoreAnalysis.Settings(effortBanister: true, sleepStagerV2: false, motionAwareWake: true,
                                           deepHrvWindow: true, dayCycleMode: "midnight").analysisSettings
        XCTAssertEqual(chosen.sleepStagerMethod, .v3, "the switch that was off meant the method that is gone")
        XCTAssertTrue(chosen.motionAwareWake)
        XCTAssertTrue(chosen.deepHrvWindow)
    }
}
