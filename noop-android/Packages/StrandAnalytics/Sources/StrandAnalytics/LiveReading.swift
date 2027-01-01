import Foundation
import WhoopProtocol

/// A heart rate as it came from the strap just now. It says when that was, so that no page can show an old one as live:
/// a page keeps this and asks `value(now:)` each time it draws.
public struct LiveReading: Codable, Sendable, Equatable {
    public let bpm: Int
    /// Unix seconds by the phone's clock, when the reading arrived.
    public let at: Double
    /// False after the strap has said that it was taken off, until it says that it is on again.
    public let worn: Bool
    /// What the reading itself says about skin contact, as it came. Nil when it says nothing.
    public let contact: StandardHRContact?

    public init(bpm: Int, at: Double, worn: Bool, contact: StandardHRContact? = nil) {
        self.bpm = bpm; self.at = at; self.worn = worn; self.contact = contact
    }

    /// Seconds after which a reading is gone. The one limit for every live value, line and warning.
    public static let maxAge = 5.0

    /// The heart rate, or nil once it is too old. Off the wrist it is gone at once.
    public func value(now: Double) -> Int? {
        guard isHeartRate, now >= at, now - at <= Self.maxAge else { return nil }
        return bpm
    }

    private var isHeartRate: Bool { worn && bpm > 0 && at.isFinite && SkinContact(contact).hasHeart }

    /// The readings of `span` for the live chart, by time, in stretches. A new stretch starts where none came for longer
    /// than the limit, or where the strap was off the wrist. A line is drawn within a stretch and never between two.
    public static func stretches(_ readings: [LiveReading], in span: ClosedRange<Double>) -> [[LiveReading]] {
        var out: [[LiveReading]] = []
        var broken = true
        for reading in readings.filter({ span.contains($0.at) }).sorted(by: { $0.at < $1.at }) {
            guard reading.isHeartRate else { broken = true; continue }
            if let last = out.last?.last, !broken, reading.at - last.at <= maxAge {
                if reading.at > last.at { out[out.count - 1].append(reading) }
            } else {
                out.append([reading])
            }
            broken = false
        }
        return out
    }
}

/// HRV (RMSSD) from the beats of a live stream.
package enum LiveHRV: Equatable, Sendable {
    /// In milliseconds, over `seconds` up to now, from `beats` clean beats.
    case value(ms: Double, beats: Int, seconds: Int)
    /// So many clean beats are missing.
    case tooFew(missing: Int)
    /// There are enough beats, but too many had to be left out to trust the rest.
    case tooNoisy

    /// Takes the beats of the last `window` seconds that came without a break. Beats from before a stream that stopped
    /// are not used, and nothing is given for a stream that has stopped.
    package static func resolve(_ beats: [RRInterval], now: Double, window: Double = 60) -> LiveHRV {
        var run: [RRInterval] = []
        for beat in beats.filter({ Double($0.ts) <= now && now - Double($0.ts) <= window }).sortedByTsStable() {
            if let last = run.last, Double(beat.ts - last.ts) > LiveReading.maxAge { run = [] }
            run.append(beat)
        }
        guard let first = run.first, let last = run.last, now - Double(last.ts) <= LiveReading.maxAge else {
            return .tooFew(missing: HRVAnalyzer.minBeats)
        }
        let raw = run.map { Double($0.rrMs) }
        let clean = HRVAnalyzer.cleanRRGapAware(raw).nn.count
        guard clean >= HRVAnalyzer.minBeats else { return .tooFew(missing: HRVAnalyzer.minBeats - clean) }
        guard let ms = HRVAnalyzer.analyze(rawRR: raw, maxRejectedFraction: HRVAnalyzer.defaultSpotMaxRejectedFraction).rmssd
        else { return .tooNoisy }
        return .value(ms: ms, beats: clean, seconds: Int(now) - first.ts)
    }
}
