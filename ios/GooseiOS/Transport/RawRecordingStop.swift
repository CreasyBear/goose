import Foundation

/// A raw recording: a WHOOP 5.0 or MG writes high-rate records into its history, which fill its memory within hours. It runs only
/// while a capture that the user started in Goose is running (strap-84a).
///
/// Nothing is sent at a clean connect. The strap is told to stop when it is seen to record now with no capture running: by a raw
/// packet on the link, or by a high-rate record in a sync that is newer than the last capture and the last stop. Then it is told
/// again at each connect and after each sync, until a whole sync brings no new one. A sync never waits for this.
@MainActor
final class RawRecordingStop {
    /// What outlasts a connection, for each strap. Times are the phone's, in Unix seconds.
    struct Memory: Codable, Equatable {
        /// When the last capture of Goose ended, and when the strap was last told to stop.
        var captureEndedAt = 0, toldAt = 0
        /// The strap was seen to record, or a capture was cut off before it could be stopped.
        var goesOn = false
    }

    /// Sends the stop. The same one ends a capture of Goose itself.
    var tellStrap: () -> Void = {}
    var isCapturing: () -> Bool = { false }

    /// The strap's seconds and the phone's do not change at the same moment, and what it had measured already is still written.
    private static let slackSec = 5
    /// Raw packets come many times a second. The strap is told once in this time.
    private static let secondsBetweenStops = 30

    private var strap: String?
    private var memory = Memory()
    private var newestRecord: Int?
    private var syncBeganAt = 0
    private let state: LiveState
    private let defaults: UserDefaults
    private let log: (String) -> Void

    init(state: LiveState, defaults: UserDefaults = .standard, log: @escaping (String) -> Void) {
        self.state = state
        self.defaults = defaults
        self.log = log
    }

    private static func key(_ strap: String) -> String { "strap.rawRecording.\(strap.lowercased())" }

    private func keep() {
        if let strap, let data = try? JSONEncoder().encode(memory) { defaults.set(data, forKey: Self.key(strap)) }
        state.rawRecordingGoesOn = memory.goesOn && !isCapturing()
    }

    func linked(to strap: String?, now: Int? = nil) {
        let now = now ?? Int(state.sessionClock.snapshot().epochSeconds)
        self.strap = strap
        newestRecord = nil
        memory = strap.flatMap { defaults.data(forKey: Self.key($0)) }
            .flatMap { try? JSONDecoder().decode(Memory.self, from: $0) } ?? Memory()
        if memory.goesOn, !isCapturing() { tell(now, because: "it had not stopped when it was last seen") }
        keep()
    }

    /// Before the capture is over for `isCapturing`: a link that is lost in the middle of one leaves the strap recording.
    func linkEnded(now: Int? = nil) {
        let now = now ?? Int(state.sessionClock.snapshot().epochSeconds)
        if isCapturing() {
            memory.captureEndedAt = now
            keep()
        }
        strap = nil
        memory = Memory()
        state.rawRecordingGoesOn = false
    }

    /// Kept at once: an app that stops in the middle of a capture stops the recording at its next connect.
    func captureBegan() {
        memory.goesOn = true
        keep()
    }

    func captureEnded(now: Int? = nil) {
        let now = now ?? Int(state.sessionClock.snapshot().epochSeconds)
        memory.captureEndedAt = now
        memory.goesOn = false
        tellStrap()
        keep()
    }

    /// A raw packet on the link, outside a sync.
    func sawPacket(now: Int? = nil) {
        let now = now ?? Int(state.sessionClock.snapshot().epochSeconds)
        guard !isCapturing(), now - memory.captureEndedAt > Self.slackSec, now - memory.toldAt >= Self.secondsBetweenStops else { return }
        tell(now, because: "it sends raw packets")
    }

    func syncBegan(now: Int? = nil) {
        let now = now ?? Int(state.sessionClock.snapshot().epochSeconds)
        newestRecord = nil
        syncBeganAt = now
    }

    /// A high-rate record in the history, with its own time by the phone's clock.
    func sawRecord(at: Int, now: Int? = nil) {
        let now = now ?? Int(state.sessionClock.snapshot().epochSeconds)
        if at <= now + Self.slackSec { newestRecord = max(newestRecord ?? at, at) }
    }

    /// `complete`: the strap said that it has no more, and nothing of the sync was held back.
    func syncEnded(complete: Bool, now: Int? = nil) {
        let now = now ?? Int(state.sessionClock.snapshot().epochSeconds)
        defer { newestRecord = nil }
        guard !isCapturing() else { return }
        if let newestRecord, newestRecord > max(memory.captureEndedAt, memory.toldAt) + Self.slackSec {
            tell(now, because: "its history has a raw record from \(newestRecord)")
        } else if memory.goesOn, complete, memory.toldAt < syncBeganAt {
            memory.goesOn = false
            log("Raw recording: a whole sync brought no new raw record; it has stopped")
            keep()
        }
    }

    private func tell(_ now: Int, because reason: String) {
        memory.goesOn = true
        memory.toldAt = now
        log("Raw recording: the strap records raw data and no capture runs (\(reason)); told to stop")
        tellStrap()
        keep()
    }
}
