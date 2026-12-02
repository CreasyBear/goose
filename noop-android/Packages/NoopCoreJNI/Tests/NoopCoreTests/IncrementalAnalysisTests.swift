import XCTest
@testable import NoopCore

final class IncrementalAnalysisTests: XCTestCase {
    func testOnlyExplicitRawMutationOptsIntoRecentDayReuse() {
        var settings = CoreAnalysis.Settings.standard
        var profile = CoreAnalysis.Profile(age: 40, sex: "male", weightKg: 75, heightCm: 180, hrMaxOverride: 0)
        for json in ["{}", #"{"analysisCause":"edit"}"#, "invalid", #"{"analysisCause":1}"#] {
            CoreAnalysis.applyExtras(#"{"analysisCause":"rawMutation"}"#, to: &settings, profile: &profile)
            XCTAssertTrue(settings.permitsReuse)
            CoreAnalysis.applyExtras(json, to: &settings, profile: &profile)
            XCTAssertFalse(settings.permitsReuse)
        }
    }

    @MainActor
    func testCoalescingUsesWidestScopeAndStrictestScanInEitherOrder() async {
        let profile = CoreAnalysis.Profile(age: 40, sex: "male", weightKg: 75, heightCm: 180, hrMaxOverride: 0)
        var raw = CoreAnalysis.Settings.standard
        raw.rawMutation = true
        var history = CoreAnalysis.Settings.standard
        history.historyRescore = true
        for (first, second, wide, reuse) in [(raw, .standard, false, false),
                                               (.standard, raw, false, false),
                                               (raw, history, true, true),
                                               (history, .standard, true, false),
                                               (.standard, history, true, false)] {
            var settings: [CoreAnalysis.Settings] = []
            let runs = AnalysisRuns { settings.append($0.settings) }
            for request in [first, second] {
                runs.request(.init(profile: profile, settings: request, deviceId: "fixture"))
            }
            await runs.settled()
            XCTAssertEqual(settings.count, 1)
            XCTAssertEqual(settings.first?.historyRescore, wide)
            XCTAssertEqual(settings.first?.permitsReuse, reuse)
        }
    }
}
