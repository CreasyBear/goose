import Foundation
import GooseBiohack
import StrandCore
import WhoopStore

/// "Can be undone": every tap of the last 15 minutes that can be taken back, from the dose journal and from the strap's store, in one list for
/// both phones. Each store keeps its own copies, and no tap is in both. A meal is in neither list: it has an Undo of its own (`MealDoses`).
public enum CanBeUndone {
    /// The newest first. A store that is not open has nothing to offer, and does not hold back the other.
    public static func list(strap: WhoopStore?, journal: SqliteBiohackStore?, zone: PkZone, nowMs: Int64? = nil) async throws -> [UndoableOperation] {
        var all: [UndoableOperation] = []
        if let journal {
            try Task.checkCancellation()
            if let nowMs {
                all += try await journal.undoable(nowMs: nowMs)
            } else {
                all += try await journal.undoable()
            }
        }
        try Task.checkCancellation()
        if let strap {
            let strapNowMs = nowMs ?? strap.clockNowMs()
            all += try await CoreUndo.list(store: strap, nowMs: strapNowMs).map { operation($0, zone: zone, nowMs: strapNowMs) }
        }
        return newestFirst(all)
    }

    /// Of two in the same millisecond, the order they are in stays.
    public static func newestFirst(_ all: [UndoableOperation]) -> [UndoableOperation] {
        all.enumerated().sorted { ($1.element.madeAtMs, $0.offset) < ($0.element.madeAtMs, $1.offset) }.map(\.element)
    }

    /// Whether the strap's store has this one. Any other is the journal's, or a meal's.
    public static func isOfTheStrap(_ id: String) -> Bool { id.hasPrefix(UndoTap.prefix) }

    /// Puts back all that one tap on the strap's store changed, or nothing. `day` is the one to score again.
    public static func undo(_ id: String, strap: WhoopStore, zone: PkZone, nowMs: Int64? = nil) async throws -> (answer: UndoAnswer, day: String?) {
        let strapNowMs = nowMs ?? strap.clockNowMs()
        switch try await CoreUndo.undo(id, store: strap, nowMs: strapNowMs) {
        case .done(let tap): return (.done, tap.day)
        case .tooLate: return (.tooLate, nil)
        case .notFound: return (.notFound, nil)
        case .changedSince(let tap, let atMs): return (.changedSince(kind: tap.kind, name: name(tap, zone: zone, nowMs: strapNowMs), atMs: atMs), nil)
        }
    }

    /// Puts back one tap in the dose journal under its own `journalNowMs` clock, strictly separate from `strapNowMs`.
    package static func undoJournal(_ id: String, journal: SqliteBiohackStore, journalNowMs: Int64) async throws -> UndoAnswer {
        try await journal.undo(operationId: id, nowMs: journalNowMs)
    }

    /// A tap on the strap's store as the list has it.
    public static func operation(_ tap: UndoTap, zone: PkZone, nowMs: Int64) -> UndoableOperation {
        UndoableOperation(id: tap.id, kind: tap.kind, name: name(tap, zone: zone, nowMs: nowMs), counts: [:], madeAtMs: tap.madeAtMs,
                          endsAtMs: tap.endsAtMs, day: tap.day)
    }

    /// The thing as a notice names it: `Cycling, Sat 19 Dec, 17:00`, `Night, Sat 19 Dec`, `Late meal, Sat 19 Dec`. A food has no time.
    static func name(_ tap: UndoTap, zone: PkZone, nowMs: Int64) -> String {
        let today = PkLocalDate(epochSec: nowMs / 1_000, zone: zone)
        let time = tap.moment.map { GooseFormatter.dateTime(Int64($0), zone: zone, today: today) }
        let day = tap.day.flatMap(PkLocalDate.init(iso:)).map { GooseFormatter.shortDate($0, today: today) }
        let parts: [String?] = switch tap.thing {
        case .workout: [WorkoutSource.editableSport(tap.name), time]
        case .night: ["Night", day]
        case .nap: ["Nap", time]
        case .recording: ["ECG recording", time]
        case .answer: [tap.name.trimmingCharacters(in: CharacterSet(charactersIn: "? \n")), day]
        case .food: [tap.name]
        }
        return parts.compactMap { $0 }.joined(separator: ", ")
    }
}
