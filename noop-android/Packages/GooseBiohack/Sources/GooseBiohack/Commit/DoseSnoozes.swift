import Foundation

/// The reminders that were put off, and the one owner of when each is over (TODAY-078, TODAY-079).
///
/// **A snooze belongs to one due dose. It ends when that dose is taken or skipped, 15 minutes after the tap, or at 04:00 when the
/// day of the tap is over, and by nothing else.** It is no record: it has no Undo, and no backup has one in it.
///
/// - The journal keeps when each ends, by the slot key of its dose. That is one instant, worked out once, from the time of the tap
///   and the zone the phone was in then. So another zone or another day never gives back a snooze that has ended.
/// - **Its time** is looked at when the due list is read (`holding`). Nobody has to tidy up for it to be over.
/// - **Taken or skipped** is the journal's own answer, asked by the write that stores the dose or the skip, in its transaction
///   (`SqliteBiohackStore.endSnoozes`). A dose that was typed in by hand fills a slot that nobody named. One that came with a meal
///   fills none: the dose of the program stays due, and its snooze goes on.
/// - A slot that is missing is neither taken nor skipped. Its program was paused, changed or deleted, and the snooze stays.
public enum DoseSnoozes {
    public static let lastsSec: Int64 = 15 * 60
    static let stateKey = "dose_snoozes"
    static let schemaVersion = 1
    /// A phone corrects its clock by some seconds now and then. A snooze with more than that left over its 15 minutes was made while
    /// the clock was ahead, and does not count.
    private static let clockStepSec: Int64 = 60

    /// When a snooze is over that was tapped at `tappedAtSec` in `zone`.
    static func end(ofTapAt tappedAtSec: Int64, zone: PkZone) -> Int64 {
        let day = DoseDueSlots.logicalDay(nowSec: tappedAtSec, zone: zone)
        return min(tappedAtSec + lastsSec, DoseDueSlots.logicalDayWindow(day, zone: zone).end)
    }

    /// Those of `ends` that are not over at `nowSec`.
    static func holding(_ ends: [String: Int64], nowSec: Int64) -> [String: Int64] {
        ends.filter { $0.value > nowSec && $0.value - nowSec <= lastsSec + clockStepSec }
    }

    /// A row that cannot be read holds no snooze: the reminder comes early, and the next tap writes the row anew.
    static func decode(_ json: String?) -> [String: Int64] {
        json.flatMap { try? JSONDecoder().decode([String: Int64].self, from: Data($0.utf8)) } ?? [:]
    }

    static func encode(_ ends: [String: Int64]) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return String(decoding: try encoder.encode(ends), as: UTF8.self)
    }

    /// A tap on Snooze, for the dose of `slotKey` and no other. The answer is when its reminder comes again. Nil when nothing was put
    /// off: the dose is not due, was taken or skipped by now, or the snooze would be over already.
    ///
    /// `tappedAtSec` is the time of the tap, also when the phone could only ask later.
    public static func start(_ slotKey: String, tappedAtSec: Int64, store: some BiohackStore, nowSec: Int64, zone: PkZone) async throws -> Int64? {
        let until = end(ofTapAt: min(tappedAtSec, nowSec), zone: zone)
        guard until > nowSec else { return nil }
        let due = try await DoseDueSlots.resolve(store: store, nowSec: nowSec, zone: zone).due
        guard due.contains(where: { $0.slotKey == slotKey && $0.phase(nowSec: nowSec) != .comingUp }) else { return nil }
        return try await store.putOff([slotKey: until], nowSec: nowSec)[slotKey]
    }

    /// The snoozes that a phone kept itself, before the journal did: when each was to end, by slot key, which was the tap and 15
    /// minutes. A phone hands them over once and deletes its own. One that is over, or whose dose was taken or skipped, is dropped,
    /// and none goes past 04:00. Handed over again, they change nothing. The answer is how many the journal has kept.
    @discardableResult
    public static func takeOver(_ kept: [String: Int64], store: some BiohackStore, nowSec: Int64, zone: PkZone) async throws -> Int {
        let ends = holding(kept.filter { $0.key.hasPrefix(DoseDueSlots.slotPrefix) }.mapValues { end(ofTapAt: $0 - lastsSec, zone: zone) }, nowSec: nowSec)
        guard !ends.isEmpty else { return 0 }
        let stored = try await store.putOff(ends, nowSec: nowSec)
        return ends.keys.filter { stored[$0] != nil }.count
    }
}
