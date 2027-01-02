import XCTest
import StrandAnalytics
import StrandCore

final class AnalysisSettingsTests: XCTestCase {
    @MainActor func testForegroundPacingLeavesTheDeferredOffloadForItsOwner() async throws {
        let background = CoreAnalysis.Background.isBackground
        CoreAnalysis.Background.resetForTesting(background: true)
        defer { CoreAnalysis.Background.resetForTesting(background: background) }
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        CoreAnalysis.Background.passWillWork(now: start)
        var settings = CoreAnalysis.Settings.standard
        settings.afterOffload = true
        let profile = CoreAnalysis.Profile(age: 40, sex: "", weightKg: 70, heightCm: 170, hrMaxOverride: 0)
        let request = AnalysisRuns.Request(profile: profile, settings: settings, deviceId: "synthetic", days: 14)
        XCTAssertFalse(CoreAnalysis.Background.admit(request, now: start.addingTimeInterval(60)))

        CoreAnalysis.Background.setPacing(background: false)
        XCTAssertEqual(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 20, isBackground: CoreAnalysis.Background.isBackground), 0)
        CoreAnalysis.Background.setPacing(background: true)
        XCTAssertEqual(RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: 20, isBackground: CoreAnalysis.Background.isBackground), 20)
        let owed = try XCTUnwrap(CoreAnalysis.Background.set(background: false))
        XCTAssertEqual(owed.deviceId, request.deviceId)
        XCTAssertEqual(owed.profile, profile)
        XCTAssertEqual(owed.settings, settings)
        XCTAssertEqual(owed.days, request.days)
        XCTAssertNil(CoreAnalysis.Background.set(background: false))
    }

    private func settings(hrvEpoch: Double = 0, recoveryEpoch: Double = 0,
                          traces: Set<TestDomain> = []) -> AnalysisSettings {
        AnalysisSettings(spo2CandidateDisplay: false, sleepStagerMethod: .v2,
                         motionAwareWake: false, deepHrvWindow: false,
                         rhythmAge: false, healthspan: false, hrvBaselineEpoch: hrvEpoch,
                         recoveryBaselineEpoch: recoveryEpoch, traces: traces)
    }

    func testSleepMethodSurvivesCapturedSettingsAndHealSignatures() {
        var captured = settings()
        XCTAssertEqual(captured.sleepStagerMethod, .v2)
        captured.sleepStagerMethod = .v3
        XCTAssertEqual(captured.sleepStagerMethod, .v3)
        let v2 = EditedSleepHeal.Staging(method: .v2, motionAwareWake: false)
        let v3 = EditedSleepHeal.Staging(method: .v3, motionAwareWake: false)
        XCTAssertNotEqual(v2.signature, v3.signature)
    }

    func testOnlyTheCapturedDomainsTrace() {
        let s = settings(traces: [.sleep, .universal])
        XCTAssertTrue(s.traces(.sleep))
        XCTAssertTrue(s.traces(.universal))
        XCTAssertFalse(s.traces(.hrv))
    }

    /// The pass's stress cut and the Stress screen's (`Cut.current`) resolve the same epochs one way.
    func testTheStressCutComesFromTheTwoEpochs() throws {
        XCTAssertEqual(settings().stressCut, .none)
        let hrv = 1_790_000_000.0
        let recovery = 1_790_500_000.0
        let cut = settings(hrvEpoch: hrv, recoveryEpoch: recovery).stressCut
        XCTAssertEqual(cut.hrvFirstNight, Baselines.firstNightAfterRecalibration(epoch: hrv))
        XCTAssertEqual(cut.rhrFirstNight, Baselines.firstNightAfterRecalibration(epoch: recovery))

        let suite = "AnalysisSettingsTests-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(hrv, forKey: Baselines.hrvBaselineEpochKey)
        defaults.set(recovery, forKey: Baselines.recoveryBaselineEpochKey)
        XCTAssertEqual(StressMath.Cut.current(defaults), cut)
    }
}
