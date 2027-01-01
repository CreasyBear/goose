import Foundation
import Testing
@testable import GooseiOS

/// The strap is told to stop a raw recording only when it is seen to record, and then until it has stopped.
@MainActor
struct RawRecordingStopTests {
    @Test func aCleanConnectSendsNothingAndARecordingIsStoppedUntilASyncBringsNoNewOne() throws {
        let suite = "goose.tests.raw.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let state = LiveState(), t = 1_800_000_000
        var told = 0, capturing = false
        let raw = RawRecordingStop(state: state, defaults: defaults) { _ in }
        raw.tellStrap = { told += 1 }
        raw.isCapturing = { capturing }

        // A clean connect and a clean sync.
        raw.linked(to: "A", now: t)
        raw.syncBegan(now: t + 2)
        raw.syncEnded(complete: true, now: t + 60)
        #expect(told == 0 && !state.rawRecordingGoesOn)

        // Records of a capture that ended are no reason.
        capturing = true
        raw.captureBegan()
        capturing = false
        raw.captureEnded(now: t + 200)
        #expect(told == 1 && !state.rawRecordingGoesOn)
        raw.syncBegan(now: t + 300)
        raw.sawRecord(at: t + 150, now: t + 310)
        raw.syncEnded(complete: true, now: t + 360)
        #expect(told == 1)

        // One from after it is. The next connect tells the strap again.
        raw.syncBegan(now: t + 1_000)
        raw.sawRecord(at: t + 990, now: t + 1_010)
        raw.syncEnded(complete: true, now: t + 1_060)
        #expect(told == 2 && state.rawRecordingGoesOn)
        raw.linkEnded(now: t + 1_100)
        raw.linked(to: "A", now: t + 2_000)
        #expect(told == 3 && state.rawRecordingGoesOn)

        // The same old records again, in a whole sync: it has stopped, and the next connect is a clean one.
        raw.syncBegan(now: t + 2_002)
        raw.sawRecord(at: t + 1_500, now: t + 2_010)
        raw.syncEnded(complete: true, now: t + 2_060)
        #expect(told == 3 && !state.rawRecordingGoesOn)
        raw.linkEnded(now: t + 2_100)
        raw.linked(to: "A", now: t + 3_000)
        #expect(told == 3)
    }
}
