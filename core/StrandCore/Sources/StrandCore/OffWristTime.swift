import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// `AnalyticsEngine.offWristIntervals` for a reader that does not have the heart rates at hand.
enum OffWristTime {
    /// How much heart rate is read at once, in seconds. A stretch can be days long, and the end of it is mostly near.
    private static let look = 6 * 3_600

    static func intervals(store: WhoopStore, deviceId: String, from: Int, to: Int) async throws -> [(start: Int, end: Int)] {
        var spans = OffWristSpan.all(try await store.wearEvents(deviceId: deviceId, from: from, to: to), windowEnd: to)
        // Each look reaches this far into the next one, so that a run on the border is whole in one of them.
        let run = WristWearRecovery.confirmationSeconds + WristWearRecovery.maximumGapSeconds
        for i in spans.indices {
            guard let after = spans[i].endsWithHeartAfter else { continue }
            let end = spans[i].end
            for from in stride(from: after, to: end - WristWearRecovery.confirmationSeconds, by: look) {
                let hr = try await store.hrSamples(deviceId: deviceId, from: from, to: min(from + look + run, end), limit: Int.max)
                guard let worn = WristWearRecovery.firstSustainedHR(hr, after: after, before: end) else { continue }
                spans[i].end = worn
                break
            }
        }
        return OffWristSpan.merged(spans)
    }
}
