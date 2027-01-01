import Foundation

/// Where the strap's half of a clock pair came from.
public enum ClockSource: String, Codable, Sendable {
    /// The strap was asked for its clock and said this.
    case strapAnswer
    /// It did not say. The number stands in for an answer, such as the time of its newest record.
    case guess
}

/// The strap-clock ↔ wall-clock correlation captured at the start of a session.
///
/// Declared here rather than beside the raw outbox because it has nothing to do with it. This is the
/// type the LIVE and BACKFILL paths carry — `Collector`, `Backfiller`, `ClockCorrelation` and
/// `BLEManager` all hold one, and every historical decode is offset by it. It reached the raw outbox
/// only because `RawBatchMeta` stores the same pair alongside a batch.
///
/// It previously lived inside `RawOutbox.swift`, which is wrapped whole in `#if canImport(Compression)`
/// so the zlib-backed outbox compiles only on Apple platforms. That guard took this type with it, so on
/// a platform without Compression the entire clock-correlation vocabulary vanished from the module's
/// public API — a file-level guard reaching well past the surface it was meant to gate.
public struct ClockRef: Hashable, Codable, Sendable {
    public let device: Int
    public let wall: Int
    public let source: ClockSource
    public init(device: Int, wall: Int, source: ClockSource = .strapAnswer) {
        self.device = device; self.wall = wall; self.source = source
    }

    /// A pair that was written before there was a source has none.
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(device: try c.decode(Int.self, forKey: .device), wall: try c.decode(Int.self, forKey: .wall),
                  source: try c.decodeIfPresent(ClockSource.self, forKey: .source) ?? .strapAnswer)
    }

    /// Nothing is known of the strap's clock at `now`, by the phone's.
    public static func unread(at now: Int) -> ClockRef { ClockRef(device: now, wall: now, source: .guess) }

    /// The pair that a strap's times are moved by. Only the strap's own answer moves one. For a guess both halves are
    /// the phone's, so every time stays as the strap wrote it: a strap that lay in a drawer for two days has a newest
    /// record two days old and a clock that may be right to the second.
    public var forDating: ClockRef {
        source == .strapAnswer ? self : .unread(at: wall)
    }
}
