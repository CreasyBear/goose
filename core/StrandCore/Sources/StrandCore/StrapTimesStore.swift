import Foundation
import WhoopProtocol
import WhoopStore

/// The answers of each strap's clock, kept as rows of the table for cursors (`StrapClockRows`).
extension StrapTimes {
    /// What is known of the clock of `deviceId`, also when the strap has another id by now.
    public static func of(_ deviceId: String, in store: BackfillStoreWriting,
                          now: Int = Int(Date().timeIntervalSince1970)) async throws -> StrapTimes {
        try await kept(idOfAnswers(of: deviceId, in: store), in: store).known(at: now)
    }

    /// The id under which the answers stand. They go along when the strap gets another id. Those of a strap whose entry was merged into
    /// the entry of another strap stay its own, because they say nothing about that one.
    private static func idOfAnswers(of deviceId: String, in store: BackfillStoreWriting) async throws -> String {
        if try await store.cursor(StrapClockRows.count(deviceId)) != nil { return deviceId }
        return try await store.idNow(of: deviceId)
    }

    private static func kept(_ owner: String, in store: BackfillStoreWriting) async throws -> StrapTimes {
        var readings: [Reading] = []
        for place in 0..<min(max(try await store.cursor(StrapClockRows.count(owner)) ?? 0, 0), StrapClockRows.most) {
            guard let row = try await store.cursor(StrapClockRows.answer(owner, place)) else { continue }
            readings.append(StrapClockRows.reading(row))
        }
        return StrapTimes(readings)
    }

    /// Keeps what the strap said, and gives all that is known then. A guess is no answer. Said twice it changes nothing.
    ///
    /// Each row is an answer that was given, and they are read in the order of their times. So a stop in the middle can leave one
    /// out, or have one twice, and nothing that is wrong.
    @discardableResult
    public static func hear(_ said: [ClockRef], from deviceId: String, in store: BackfillStoreWriting,
                            now: Int = Int(Date().timeIntervalSince1970)) async throws -> StrapTimes {
        let idBefore = try await store.idNow(of: deviceId), owner = try await idOfAnswers(of: deviceId, in: store)
        let before = try await kept(owner, in: store)
        let after = before.hearing(said.compactMap(Reading.init))
        guard after != before else { return before.known(at: now) }
        let had = before.readings, has = after.readings
        for (place, one) in has.enumerated() where place >= had.count || had[place] != one {
            try await store.setCursor(StrapClockRows.answer(owner, place), StrapClockRows.value(of: one))
        }
        if had.count != has.count { try await store.setCursor(StrapClockRows.count(owner), has.count) }
        // The serial is read at about the same time. When the strap got its id in between, the others went there without this one.
        let idNow = try await store.idNow(of: deviceId)
        guard idNow == idBefore else { return try await hear(said, from: idNow, in: store, now: now) }
        return after.known(at: now)
    }
}

extension StrapTimes.Reading {
    /// Nil for a guess, and when the phone itself had no time. Clocks that agree leave a record its own second
    /// (`ClockPolicy.differsFromSec`).
    init?(_ ref: ClockRef) {
        guard ref.source == .strapAnswer, (0...Int(UInt32.max)).contains(ref.device),
              (MIN_PLAUSIBLE_UNIX...Int(UInt32.max)).contains(ref.wall) else { return nil }
        self.init(device: abs(ref.wall - ref.device) < ClockPolicy.differsFromSec ? ref.wall : ref.device, wall: ref.wall)
    }
}
