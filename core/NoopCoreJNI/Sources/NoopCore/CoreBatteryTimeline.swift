import Foundation
import StrandAnalytics

/// Pure projection. An empty timeline and a malformed request are different outcomes.
public enum CoreBatteryTimeline {
    private struct Sample: Codable {
        let at: Int
        let level: Double

        init(_ point: BatteryTimeline.Point) {
            at = point.ts
            level = point.soc
        }
    }

    private struct Request: Decodable {
        let samples: [Sample]
        let ratedHours: Double
        let now: Int
        let isCharging: Bool
    }

    private struct Read: Encodable {
        let readings: [Sample]
        let tail: [Sample]
        let peak: Sample?
        let trough: Sample?
        let hours: Double?
        let measured: Bool?
        let start: Int
        let end: Int
        let longestSilence: Int
    }

    public static func run(_ argsJSON: String) -> String {
        do {
            let query = try JSONDecoder().decode(Request.self, from: Data(argsJSON.utf8))
            guard let line = BatteryEstimator.timeline(samples: query.samples.map { ($0.at, $0.level) },
                                                        ratedHours: query.ratedHours, now: query.now, isCharging: query.isCharging)
            else { return #"{"missing":true}"# }
            let read = Read(readings: line.readings.map(Sample.init), tail: line.estimatedTail.map(Sample.init),
                            peak: line.peak.map(Sample.init), trough: line.trough.map(Sample.init),
                            hours: line.estimate?.remainingHours, measured: line.estimate.map { $0.source == .measured },
                            start: line.start, end: line.end, longestSilence: BatteryTimeline.longestSilence)
            return String(decoding: try JSONEncoder().encode(read), as: UTF8.self)
        } catch {
            return #"{"error":"decode"}"#
        }
    }
}
