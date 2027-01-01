import Foundation
import GRDB

// What a tap changed in the journal, kept so that Undo can put it back for 15 minutes, also after the app was closed
// (`states.md`, "What the core must do"). `pk_undo` holds one row for each record a tap changed: the whole record as it was,
// and as the tap left it. The function that writes a table's row keeps the copy, in the transaction of the write, so no caller
// can forget it: each such function takes the operation as a parameter, and nil has to be said out loud.

/// Something that can still be undone: one tap, whatever it changed.
public struct UndoableOperation: Codable, Sendable, Hashable {
    public let id: String
    /// What the tap did, as `<thing>.<act>` (`UndoOperation.Thing`, `UndoOperation.Act`): `vial.deleted`, `dose.taken`.
    public let kind: String
    /// The name of the thing: `Vial B`, `BPC-157`, `Evening stack`, or a dose with its amount, `0.25 mg Semaglutide (SC Weekly)`.
    /// Empty for several doses with no name in common.
    public let name: String
    /// The numbers for the notice, where there is one to give: `doses` that the tap stored or took away, `loggedDoses` that
    /// stay, and the `programs` and `vials` that went with a compound.
    public let counts: [String: Int]
    public let madeAtMs: Int64
    public let endsAtMs: Int64
    /// The day whose scores it changes. Nil in the journal: no score is made of a dose.
    public let day: String?

    public init(id: String, kind: String, name: String, counts: [String: Int], madeAtMs: Int64, endsAtMs: Int64, day: String? = nil) {
        self.id = id; self.kind = kind; self.name = name; self.counts = counts
        self.madeAtMs = madeAtMs; self.endsAtMs = endsAtMs; self.day = day
    }
}

public enum UndoAnswer: Codable, Sendable, Hashable {
    case done
    case tooLate
    /// Nothing has this id: never made, undone already, or its copy is gone since its time was over.
    case notFound
    /// Nothing was put back, because something the tap changed was changed again: by what, and when. That has to go first.
    case changedSince(kind: String, name: String, atMs: Int64)
}

/// One tap, as the functions that write rows are given it.
struct UndoOperation: Sendable {
    enum Thing: String, Sendable {
        case dose, note, program, vial, compound, recipe, preset, supply, halfLife, trial, finding, labPanel, behaviours, day
        /// A dose that goes with something else that has an Undo of its own, such as its meal.
        case part
    }

    enum Act: String, Sendable {
        case added, changed, deleted
        /// Doses the user typed, doses that were due, and a due dose that was skipped.
        case logged, taken, skipped
        /// The user's answer that a dose typed by hand was not the one that was due.
        case keptApart
        /// An Undo of `logged` or `taken`.
        case takenBack
    }

    let id: String
    let kind: String
    let name: String
    let counts: [String: Int]
    let madeAtMs: Int64

    init(id: String = UUID().uuidString.lowercased(), _ thing: Thing, _ act: Act, name: String, counts: [String: Int] = [:],
         nowMs: Int64) {
        self.id = id
        kind = "\(thing.rawValue).\(act.rawValue)"
        self.name = name
        self.counts = counts
        madeAtMs = nowMs
    }

    var endsAtMs: Int64 { madeAtMs + IntakeCommit.undoWindowMs }

    /// The dose as a notice names it, by the formatter: `0.25 mg Semaglutide (SC Weekly)`.
    static func name(of dose: DoseEvent) -> String {
        if let typed = dose.journalQuantity { return "\(typed.amount) \(typed.unit) \(dose.compoundName)" }
        return GooseFormatter.dose(GooseFormatter.amount(dose.doseUnknown ? nil : dose.doseAmount, unit: dose.doseUnit),
                                   compound: dose.compoundName)
    }

    /// One dose by its name, several by the stack they were logged as.
    static func name(of doses: [DoseEvent]) -> String {
        if doses.count == 1 { return name(of: doses[0]) }
        let stacks = Set(doses.map { $0.stack?.recipe.name })
        return stacks.count == 1 ? (stacks.first ?? nil) ?? "" : ""
    }

    /// Names `doses` for an Undo entry. Only a single logged dose whose civil date in its capture zone differs from
    /// `commitSec` in `zone`, or whose taken time is at least 60 s from `commitSec`, appends `" at HH:mm on <shortDate>"`.
    static func loggedName(of doses: [DoseEvent], act: Act = .logged, commitSec: Int64, zone: PkZone) -> String {
        let base = name(of: doses)
        guard act == .logged, doses.count == 1, !base.isEmpty else { return base }
        let dose = doses[0]
        let doseZone: PkZone
        if let offset = dose.clockOffsetSec {
            doseZone = zone.offsetSec(atEpoch: dose.takenAtEpochSec) == offset ? zone : .fixed(offsetSec: offset)
        } else {
            doseZone = zone
        }
        let takenDay = PkLocalDate(epochSec: dose.takenAtEpochSec, zone: doseZone)
        let commitDay = PkLocalDate(epochSec: commitSec, zone: zone)
        let (deltaSec, overflowed) = max(dose.takenAtEpochSec, commitSec)
            .subtractingReportingOverflow(min(dose.takenAtEpochSec, commitSec))
        guard takenDay != commitDay || overflowed || deltaSec >= 60 else { return base }
        return "\(base) at \(GooseFormatter.doseTime(dose.takenAtEpochSec, zone: doseZone)) on \(GooseFormatter.shortDate(takenDay, today: commitDay))"
    }
}

/// A table a tap can change. What belongs to a row comes after it, so putting back goes down the list and taking away goes up.
enum UndoTable: String, CaseIterable {
    case compounds = "pk_custom_compounds"
    case halfLives = "pk_compound_overrides"
    case lots = "pk_inventory_lots"
    case counters = "pk_inventory"
    case presets = "pk_presets"
    case recipes = "pk_stack_recipes"
    case programs = "pk_programs"
    case schedules = "pk_dose_schedules"
    case doses = "dose_logs"
    case notes = "pk_dose_notes"
    case captures = "pk_dose_captures"
    /// Skipped slots, and foods whose dose was deleted.
    case marks = "pk_food_suppressions"
    case trials = "trials"
    case evidence = "evidence_ledger"
    case panels = "biomarker_panels"
    case behaviours = "pk_custom_behaviours"
    case days = "metabolic_logs"

    /// How a row is found by its id. An old version could store these two keys with capitals.
    var match: String {
        switch self {
        case .halfLives, .counters: "LOWER(compound_id) = LOWER(?)"
        case .marks: "external_ref_id = ?"
        default: "id = ?"
        }
    }

    /// Whether the row holds what is left of something. That moves with every dose, so it has its own rule in `UndoLog.settled`.
    var hasAmount: Bool { self == .lots || self == .counters }
}

enum UndoLog {
    private typealias S = BiohackSchema

    /// A row whole, with every column it has, so one this version does not know is kept too. A schedule has its steps with it.
    struct Record: Codable, Equatable {
        /// A column's value as text, with its type in front, so a number comes back with every digit.
        var cells: [String: String]
        var steps: [[String: String]] = []

        subscript(column: String) -> DatabaseValue { UndoLog.value(cells[column] ?? "n") }

        func text(_ column: String) -> String? { String.fromDatabaseValue(self[column]) }
        fileprivate func number(_ column: String) -> Double { Double.fromDatabaseValue(self[column]) ?? 0 }

        fileprivate func without(_ columns: [String]) -> Record {
            var out = self
            for column in columns { out.cells[column] = nil }
            return out
        }
    }

    // MARK: Keep

    /// Makes one change to one row, and keeps the row as it was before it and as it is after it. A row that one tap changes
    /// twice keeps the first of the one and the last of the other. A change that changes nothing leaves nothing to undo.
    static func change<T>(_ db: Database, _ table: UndoTable, _ id: String, _ operation: UndoOperation?,
                          _ write: () throws -> T) throws -> T {
        guard let operation else { return try write() }
        let before = try record(db, table, id)
        let result = try write()
        let after = try record(db, table, id)
        guard before != after else { return result }
        let was = try before.map(json)
        // A phone can use an id again: a slot taken, undone, taken again and undone again. What was kept under it for a row that
        // something else has changed since is out of date, and gives way.
        try db.execute(sql: "DELETE FROM \(S.tableUndo) WHERE operation_id = ? AND table_name = ? AND row_id = ? AND after_json IS NOT ?",
                       arguments: [operation.id, table.rawValue, id, was])
        try db.execute(sql: """
            INSERT INTO \(S.tableUndo)
            (operation_id, table_name, row_id, kind, name, counts_json, before_json, after_json, made_at_ms, ends_at_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (operation_id, table_name, row_id) DO UPDATE SET after_json = excluded.after_json
            """, arguments: [operation.id, table.rawValue, id, operation.kind, operation.name, try json(operation.counts),
                             was, try after.map(json), operation.madeAtMs, operation.endsAtMs])
        return result
    }

    /// Takes a row away. The foreign keys take its steps or notes with it, so notes are taken away on their own before.
    @discardableResult
    static func delete(_ db: Database, _ table: UndoTable, _ id: String, _ operation: UndoOperation?) throws -> Bool {
        // A dose that cannot be read stays, whoever wants it gone. A tap on it is refused before this, with a sentence.
        if table == .doses, try SqliteBiohackStore.isUnreadableDose(db, id) { return false }
        return try change(db, table, id, operation) {
            if table == .schedules {
                try db.execute(sql: "DELETE FROM \(S.tableScheduleSteps) WHERE schedule_id = ?", arguments: [id])
            }
            try db.execute(sql: "DELETE FROM \(table.rawValue) WHERE \(table.match)", arguments: [id])
            return db.changesCount > 0
        }
    }

    // MARK: List

    /// What can still be undone, the newest first. Doses that were logged or taken have a receipt instead, which the store adds.
    /// Left out: an Undo, which is not a tap to undo, and what is part of something else with an Undo of its own.
    static func list(_ db: Database, nowMs: Int64) throws -> [UndoableOperation] {
        try Row.fetchAll(db, sql: """
            SELECT operation_id, kind, name, counts_json, MIN(made_at_ms), MIN(ends_at_ms) FROM \(S.tableUndo)
            WHERE made_at_ms <= ? AND ends_at_ms > ? AND kind NOT LIKE '%.takenBack' AND kind NOT LIKE 'part.%'
            GROUP BY operation_id ORDER BY MAX(rowid) DESC
            """, arguments: [nowMs, nowMs]).map { row in
                UndoableOperation(id: SqlCell.text(row, 0) ?? "", kind: SqlCell.text(row, 1) ?? "", name: SqlCell.text(row, 2) ?? "",
                                  counts: decode([String: Int].self, SqlCell.text(row, 3)) ?? [:],
                                  madeAtMs: SqlCell.int64(row, 4), endsAtMs: SqlCell.int64(row, 5))
            }
    }

    // MARK: Put back

    private struct Change {
        let table: UndoTable
        let id: String
        let before: Record?
        let after: Record?
    }

    private enum Settled {
        case becomes(Record?)
        case blocked
    }

    /// Puts back every row of the operation, or none. Every row is checked before the first is written. `holder` is the dose that has the
    /// slot a dose is for (`SqliteBiohackStore.holder`), the same question that every save of a due dose asks.
    static func undo(_ db: Database, _ operationId: String, nowMs: Int64, holder: (DoseEvent) throws -> String?) throws -> UndoAnswer {
        let rows = try Row.fetchAll(db, sql: "SELECT table_name, row_id, before_json, after_json, made_at_ms, ends_at_ms, rowid, kind, name " +
                                    "FROM \(S.tableUndo) WHERE operation_id = ?", arguments: [operationId])
        guard !rows.isEmpty else { return .notFound }
        guard rows.allSatisfy({ SqlCell.int64($0, 4) <= nowMs && nowMs < SqlCell.int64($0, 5) }) else { return .tooLate }
        let changes = try rows.map { row -> Change in
            guard let table = UndoTable(rawValue: SqlCell.text(row, 0) ?? "") else {
                throw BiohackStoreError.illegalState("The copy for Undo is of a table this version does not know.")
            }
            return Change(table: table, id: SqlCell.text(row, 1) ?? "", before: try stored(SqlCell.text(row, 2)),
                          after: try stored(SqlCell.text(row, 3)))
        }
        let last = rows.map { SqlCell.int64($0, 6) }.max() ?? 0
        /// Something changed the row and left no copy. No tap does that, so all that can be said is what this was, and now.
        let unknown = UndoAnswer.changedSince(kind: SqlCell.text(rows[0], 7) ?? "", name: SqlCell.text(rows[0], 8) ?? "", atMs: nowMs)

        var results: [(table: UndoTable, id: String, record: Record?)] = []
        for table in UndoTable.allCases {
            for change in changes where change.table == table {
                switch settled(change, try record(db, table, change.id)) {
                case .becomes(let record): results.append((table, change.id, record))
                case .blocked:
                    return try laterChange(db, table, change.id, after: last) ?? laterDose(db, table, change.id) ?? unknown
                }
            }
        }
        for result in results {
            if let answer = try inTheWay(db, result.table, result.id, result.record, after: last, madeAtSec: SqlCell.int64(rows[0], 4) / 1_000,
                                         among: results, holder: holder) { return answer }
        }
        for result in results.reversed() where result.record == nil { try delete(db, result.table, result.id, nil) }
        for result in results { if let record = result.record { try put(db, result.table, result.id, record) } }
        try db.execute(sql: "DELETE FROM \(S.tableUndo) WHERE operation_id = ?", arguments: [operationId])
        return .done
    }

    /// What a row has to become. A row that is not as the tap left it blocks the Undo, with one exception: what is left in a
    /// vial, or of what is counted by hand, moves with every dose. It goes up or down by the tap's own part, never above the full
    /// vial and never below nothing, so doses from one vial can be undone in any order. A tap that moved nothing but that amount
    /// is not held up by what else happened to the vial since: a new name, or that it was closed or deleted.
    private static func settled(_ change: Change, _ now: Record?) -> Settled {
        if now == change.after { return .becomes(change.before) }
        guard change.table.hasAmount, let now, let after = change.after else { return .blocked }
        let moving = ["remaining_amount", "updated_at"]
        let rest = (now: now.without(moving), after: after.without(moving), before: change.before?.without(moving))
        let isSameAmount = abs(now.number("remaining_amount") - after.number("remaining_amount")) <= VialRule.tolerance
        guard let before = change.before else {
            // The tap made this row. It can only go when nothing has been drawn from it since, or all of that came back.
            return rest.now == rest.after && isSameAmount ? .becomes(nil) : .blocked
        }
        let movedOnlyTheAmount = rest.before == rest.after
        guard movedOnlyTheAmount || rest.now == rest.after else { return .blocked }
        var result = movedOnlyTheAmount ? now : before
        result.cells["updated_at"] = now.cells["updated_at"]
        if isSameAmount {
            result.cells["remaining_amount"] = before.cells["remaining_amount"]
        } else {
            guard now["unit_label"] == before["unit_label"], after["unit_label"] == before["unit_label"] else { return .blocked }
            let left = now.number("remaining_amount") + before.number("remaining_amount") - after.number("remaining_amount")
            let full = change.table == .lots ? result.number("initial_amount") : .infinity
            result.cells["remaining_amount"] = text(min(max(left, 0), full).databaseValue)
        }
        return .becomes(result)
    }

    /// What was made since and cannot be without a row this Undo takes away, or has the place of a row it puts back.
    private static func inTheWay(_ db: Database, _ table: UndoTable, _ id: String, _ record: Record?, after last: Int64, madeAtSec: Int64,
                                 among results: [(table: UndoTable, id: String, record: Record?)],
                                 holder: (DoseEvent) throws -> String?) throws -> UndoAnswer? {
        func isPutBack(_ table: UndoTable, _ id: String) -> Bool {
            results.contains { $0.table == table && $0.id == id && $0.record != nil }
        }
        guard let record else {
            guard table == .lots || table == .compounds else { return nil }
            if let dose = try laterDose(db, table, id) { return dose }
            guard table == .compounds else { return nil }
            for user in [UndoTable.schedules, .lots, .presets] {
                let ids = try String.fetchAll(db, sql: "SELECT id FROM \(user.rawValue) WHERE LOWER(compound_id) = LOWER(?)", arguments: [id])
                for id in ids { if let change = try laterChange(db, user, id, after: last) { return change } }
            }
            return nil
        }
        switch table {
        case .notes:
            let dose = record.text("dose_id") ?? ""
            if try isPutBack(.doses, dose) || self.record(db, .doses, dose) != nil { return nil }
            return try laterChange(db, .doses, dose, after: last) ?? .notFound
        case .doses:
            let slot = record.text("external_ref_id"), now = try self.record(db, .doses, id)
            if let slot, let other = try String.fetchOne(db, sql: "SELECT id FROM \(S.tableDoses) WHERE external_ref_id = ? AND id <> ?",
                                                         arguments: [slot, id]) { return try answer(forDose: other, db) }
            // A dose that is there and keeps its slot is only changed back. A copy that cannot be read says no more than its columns, and
            // goes back as it was.
            guard now == nil || now?.text("external_ref_id") != slot, let dose = SqliteBiohackStore.readDose(record.text("payload")) else { return nil }
            // The same dose was logged since it was deleted, and it would stand there twice. One that was there before was a dose of its own,
            // and stays one.
            if let other = try holder(dose), try wasSaved(db, other, afterTheRemovalOf: id) { return try answer(forDose: other, db) }
            guard now == nil, let other = try loggedAgain(db, dose, deletedAtSec: madeAtSec) else { return nil }
            return try answer(forDose: other, db)
        case .lots, .schedules:
            // Its compound or its program was deleted after it. That has to come back first.
            if record["deleted_at_sec"].isNull, let compound = try String.fetchOne(
                db, sql: "SELECT id FROM \(S.tableCustomCompounds) WHERE LOWER(id) = LOWER(?) AND deleted_at_sec IS NOT NULL",
                arguments: [record.text("compound_id")]), !isPutBack(.compounds, compound) {
                return try laterChange(db, .compounds, compound, after: last)
            }
            if let program = record.text("program_id"), !isPutBack(.programs, program), try self.record(db, .programs, program) == nil {
                return try laterChange(db, .programs, program, after: last)
            }
            return nil
        default: return nil
        }
    }

    /// The dose that is the deleted `dose` once more: typed by hand since the delete, the same compound, amount and route, and either within
    /// half an hour of it or for another time of its day that was past at the delete. A new dose that was taken after the delete is none,
    /// and neither is any that was there before. Its vial is not asked: the wrong vial is a reason to type a dose again.
    ///
    /// Two doses can still be alike by chance. Then the Undo is refused and names the other one, and nothing is lost: when that one goes,
    /// the first can come back.
    private static func loggedAgain(_ db: Database, _ dose: DoseEvent, deletedAtSec: Int64) throws -> String? {
        guard !dose.doseUnknown else { return nil }
        let amount = DoseQuantity(dose.doseAmount, dose.doseUnit), compound = DoseDueSlots.canonicalCompoundId(dose.compoundId), day: Int64 = 86_400
        return try Row.fetchAll(db, sql: "SELECT id, payload FROM \(S.tableDoses) WHERE takenAt BETWEEN ? AND ? AND external_ref_id IS NULL " +
                                "AND id <> ? ORDER BY ABS(takenAt - ?), id",
                                arguments: [dose.takenAtEpochSec - day, dose.takenAtEpochSec + day, dose.id, dose.takenAtEpochSec])
            .compactMap { SqliteBiohackStore.readDose(SqlCell.text($0, 1)) }
            .first { other in
                guard !other.doseUnknown, DoseDueSlots.canonicalCompoundId(other.compoundId).equalsIgnoreCase(compound), other.routeOrigin == dose.routeOrigin,
                      DoseQuantity(other.doseAmount, other.doseUnit).isSameAmount(as: amount) else { return false }
                func dayOf(_ it: DoseEvent, else offset: Int?) -> PkLocalDate {
                    DoseDueSlots.logicalDay(ofClock: it.takenAtEpochSec + Int64(it.utcOffsetSeconds ?? offset ?? 0))
                }
                let isNear = abs(other.takenAtEpochSec - dose.takenAtEpochSec) <= MealDosePlan.typedNearSec
                let isForThatDay = other.takenAtEpochSec < deletedAtSec
                    && dayOf(other, else: dose.utcOffsetSeconds) == dayOf(dose, else: other.utcOffsetSeconds)
                return try (isNear || isForThatDay) && wasSaved(db, other.id, afterTheRemovalOf: dose.id)
            }?.id
    }

    /// A capture is written with its dose, and once more when the dose is deleted, so the later of two has the higher row.
    private static func wasSaved(_ db: Database, _ dose: String, afterTheRemovalOf deleted: String) throws -> Bool {
        let row = "(SELECT rowid FROM \(S.tableCaptures) WHERE id = ?)"
        return try Bool.fetchOne(db, sql: "SELECT \(row) > \(row)", arguments: [dose, deleted]) ?? false
    }

    /// The newest change to a row by a tap after `last`.
    static func laterChange(_ db: Database, _ table: UndoTable, _ id: String, after last: Int64 = 0) throws -> UndoAnswer? {
        try Row.fetchOne(db, sql: "SELECT kind, name, made_at_ms FROM \(S.tableUndo) WHERE table_name = ? " +
                         "AND row_id = ? COLLATE NOCASE AND rowid > ? ORDER BY rowid DESC LIMIT 1",
                         arguments: [table.rawValue, id, last])
            .map { .changedSince(kind: SqlCell.text($0, 0) ?? "", name: SqlCell.text($0, 1) ?? "", atMs: SqlCell.int64($0, 2)) }
    }

    /// Whether the newest tap on a row took it away.
    static func wasTakenAway(_ db: Database, _ table: UndoTable, _ id: String) throws -> Bool {
        try Bool.fetchOne(db, sql: "SELECT after_json IS NULL FROM \(S.tableUndo) WHERE table_name = ? AND row_id = ? COLLATE NOCASE " +
                          "ORDER BY rowid DESC LIMIT 1", arguments: [table.rawValue, id]) ?? false
    }

    /// The dose saved last that names this vial or this compound, or that has this id again. A dose that was logged or taken
    /// leaves a receipt and no copy.
    private static func laterDose(_ db: Database, _ table: UndoTable, _ id: String) throws -> UndoAnswer? {
        let condition: String
        switch table {
        case .lots: condition = "d.lot_id = ?"
        case .compounds, .counters: condition = "LOWER(d.compound_id) = LOWER(?)"
        case .doses, .captures: return try answer(forDose: id, db)
        default: return nil
        }
        // A capture is written with its dose, and an edit writes it again, so the highest row is the last one saved.
        let dose = try String.fetchOne(db, sql: "SELECT d.id FROM \(S.tableDoses) d LEFT JOIN \(S.tableCaptures) c ON c.id = d.id " +
                                       "WHERE \(condition) ORDER BY c.rowid DESC LIMIT 1", arguments: [id])
        return try dose.flatMap { try answer(forDose: $0, db) }
    }

    /// A stored dose as what is in the way.
    static func answer(forDose id: String, _ db: Database) throws -> UndoAnswer? {
        guard let row = try record(db, .doses, id) else { return nil }
        guard let dose = SqliteBiohackStore.readDose(row.text("payload")) else {
            // It is there and cannot be read, and that is as much in the way as any other dose.
            return .changedSince(kind: "\(UndoOperation.Thing.dose.rawValue).\(UndoOperation.Act.logged.rawValue)",
                                 name: GooseFormatter.unreadableDose, atMs: Int64(row.number("takenAt")) * 1_000)
        }
        let capture = try String.fetchOne(db, sql: "SELECT payload FROM \(S.tableCaptures) WHERE id = ?", arguments: [id])
            .map { try DoseCaptureRecord.decode($0) }
        let act: UndoOperation.Act = dose.sourceKind == .schedule ? .taken : .logged
        return .changedSince(kind: "\(UndoOperation.Thing.dose.rawValue).\(act.rawValue)", name: UndoOperation.name(of: dose),
                             atMs: capture?.commitUtcMs ?? dose.takenAtEpochSec * 1_000)
    }

    /// Writes a row as it was kept. An update where the row is there, because replacing it would take its steps or notes away.
    private static func put(_ db: Database, _ table: UndoTable, _ id: String, _ record: Record) throws {
        let columns = record.cells.keys.sorted()
        let values = columns.map { record[$0] }
        let names = columns.map(\.quotedDatabaseIdentifier)
        try db.execute(sql: "UPDATE \(table.rawValue) SET \(names.map { "\($0) = ?" }.joined(separator: ", ")) WHERE \(table.match)",
                       arguments: StatementArguments(values + [id.databaseValue]))
        if db.changesCount == 0 { try insert(db, table.rawValue, record.cells) }
        guard table == .schedules else { return }
        try db.execute(sql: "DELETE FROM \(S.tableScheduleSteps) WHERE schedule_id = ?", arguments: [id])
        for step in record.steps { try insert(db, S.tableScheduleSteps, step) }
    }

    /// A dose that cannot be read, from a backup, with every column as it was there. Nothing happens when the phone has a dose of
    /// that id. A column this version does not have is left out.
    static func addDose(_ db: Database, _ cells: [String: String]) throws {
        guard let id = Record(cells: cells).text("id"), try record(db, .doses, id) == nil else { return }
        let known = try Set(db.columns(in: S.tableDoses).map(\.name))
        // The slot or meal of another dose is not given away twice (`idx_doses_external_ref`).
        var cells = cells.filter { known.contains($0.key) }
        if let ref = Record(cells: cells).text("external_ref_id"),
           try String.fetchOne(db, sql: "SELECT id FROM \(S.tableDoses) WHERE external_ref_id = ?", arguments: [ref]) != nil {
            cells["external_ref_id"] = nil
        }
        try insert(db, S.tableDoses, cells)
    }

    private static func insert(_ db: Database, _ table: String, _ cells: [String: String]) throws {
        let columns = cells.keys.sorted()
        try db.execute(sql: "INSERT INTO \(table) (\(columns.map(\.quotedDatabaseIdentifier).joined(separator: ", "))) " +
                       "VALUES (\(columns.map { _ in "?" }.joined(separator: ", ")))",
                       arguments: StatementArguments(columns.map { value(cells[$0] ?? "n") }))
    }

    // MARK: Forget

    /// Takes away what can no longer be undone: the copies past their 15 minutes, what the capture of a dose deleted then still
    /// says of it, and, once nothing at all can be undone, the vials and compounds marked deleted that nothing names.
    /// `everyDose` looks for doses deleted before copies had a time as well. That reads every capture, so a tap does it and an
    /// open does not.
    static func prune(_ db: Database, nowMs: Int64, everyDose: Bool) throws {
        let doses = try String.fetchAll(db, sql: "SELECT row_id FROM \(S.tableUndo) WHERE ends_at_ms <= ? AND table_name = ?",
                                        arguments: [nowMs, UndoTable.captures.rawValue])
        try db.execute(sql: "DELETE FROM \(S.tableUndo) WHERE ends_at_ms <= ?", arguments: [nowMs])
        if everyDose || !doses.isEmpty { try stripGoneDoses(db) }
        if try !hasCopies(db) { try eraseUnnamed(db) }
    }

    /// Whether `prune` has anything to do, so that an open which finds nothing does not take the write lock.
    static func hasEnded(_ db: Database, nowMs: Int64) throws -> Bool {
        if try Bool.fetchOne(db, sql: "SELECT EXISTS (SELECT 1 FROM \(S.tableUndo) WHERE ends_at_ms <= ?)", arguments: [nowMs]) == true {
            return true
        }
        return try !hasCopies(db) && (!unnamed(db, .lots).isEmpty || !unnamed(db, .compounds).isEmpty)
    }

    static func hasCopies(_ db: Database) throws -> Bool {
        try Bool.fetchOne(db, sql: "SELECT EXISTS (SELECT 1 FROM \(S.tableUndo))") == true
    }

    /// Takes back the entry of a tap whose change has just been undone in the older way, by its own function.
    static func forget(_ db: Database, _ table: UndoTable, _ id: String) throws {
        try db.execute(sql: "DELETE FROM \(S.tableUndo) WHERE operation_id IN " +
                       "(SELECT operation_id FROM \(S.tableUndo) WHERE table_name = ? AND row_id = ? COLLATE NOCASE)",
                       arguments: [table.rawValue, id])
    }

    /// Leaves of every dose that is gone for good its id and that it was deleted. A dose that can still be put back is one with
    /// a copy here, and is left alone. One stripped before is read again while it names a stack, which goes with the last dose.
    static func stripGoneDoses(_ db: Database) throws {
        let rows = try Row.fetchAll(db, sql: """
            SELECT id, payload FROM \(S.tableCaptures) WHERE instr(payload, '"retirement":') > 0
            AND (instr(payload, ?) = 0 OR instr(payload, '"doseStack":') > 0)
            AND id NOT IN (SELECT row_id FROM \(S.tableUndo) WHERE table_name = ?)
            """, arguments: ["\"retirement\":\"\(DoseCaptureRecord.gone)\"", UndoTable.captures.rawValue])
        for row in rows {
            guard let record = try? DoseCaptureRecord.decode(SqlCell.text(row, 1) ?? ""), record.retirement != nil else { continue }
            let bare = try record.bare { try Bool.fetchOne(db, sql: "SELECT 1 FROM \(S.tableDoses) WHERE id = ?", arguments: [$0]) == true }
            if bare != record { try writeCapture(db, bare) }
        }
    }

    /// The vials and compounds marked deleted that no logged dose names go for good. A compound also stays for a vial that is
    /// still there, and for a recipe, which has to be able to name what it misses.
    static func eraseUnnamed(_ db: Database) throws {
        for table in [UndoTable.lots, .compounds] {
            for id in try unnamed(db, table) { try delete(db, table, id, nil) }  // its 15 minutes are over
        }
    }

    static func unnamed(_ db: Database, _ table: UndoTable) throws -> [String] {
        let named = table == .lots
            ? "EXISTS (SELECT 1 FROM \(S.tableDoses) WHERE lot_id = gone.id)"
            : """
              EXISTS (SELECT 1 FROM \(S.tableDoses) WHERE LOWER(compound_id) = LOWER(gone.id))
              OR EXISTS (SELECT 1 FROM \(S.tableInventoryLots) WHERE LOWER(compound_id) = LOWER(gone.id))
              OR EXISTS (SELECT 1 FROM \(S.tableStackRecipes) WHERE instr(LOWER(items_json), '"compoundid":"' || LOWER(gone.id) || '"') > 0)
              """
        return try String.fetchAll(db, sql: "SELECT id FROM \(table.rawValue) AS gone WHERE deleted_at_sec IS NOT NULL AND NOT (\(named))")
    }

    /// Leaves out of a backup, a file of its own, whatever was deleted: every copy, all but the id of each deleted dose, the
    /// receipts of doses that are gone, the meals the user removed, and marked vials and compounds that no logged dose names.
    static func leaveOutDeleted(_ db: Database) throws {
        try db.execute(sql: "DELETE FROM \(S.tableUndo)")
        try db.execute(sql: "DELETE FROM \(S.tableRecovery) WHERE substr(id, 1, ?) = ?", arguments: [MealRemoval.prefix.count, MealRemoval.prefix])
        try stripGoneDoses(db)
        let receipts = try Row.fetchAll(db, sql: "SELECT id, payload FROM \(S.tableRecovery) WHERE id LIKE 'stackReceipt:%' OR id LIKE 'confirmReq:%'")
        for row in receipts {
            let doses = decode(StackConfirmReceipt.self, SqlCell.text(row, 1))?.insertedDoseIds ?? []
            let isWhole = try !doses.isEmpty && doses.allSatisfy {
                try Bool.fetchOne(db, sql: "SELECT 1 FROM \(S.tableDoses) WHERE id = ?", arguments: [$0]) == true
            }
            if !isWhole { try db.execute(sql: "DELETE FROM \(S.tableRecovery) WHERE id = ?", arguments: [SqlCell.text(row, 0)]) }
        }
        try eraseUnnamed(db)
    }

    // MARK: Rows

    static func writeCapture(_ db: Database, _ record: DoseCaptureRecord) throws {
        try db.execute(sql: """
            INSERT OR REPLACE INTO \(S.tableCaptures) (id, compound_id, payload, lot_id, stack_capture_id, receipt_expires_at_sec)
            VALUES (?, ?, ?, ?, ?, ?)
            """, arguments: [record.original.id, BiohackStoreValidation.normalizeCompoundKey(record.stockCompoundId),
                             try record.json().toString(), record.lotId, record.stackCaptureId, record.receiptExpiresAtEpochSec])
    }

    static func record(_ db: Database, _ table: UndoTable, _ id: String) throws -> Record? {
        guard let row = try Row.fetchOne(db, sql: "SELECT * FROM \(table.rawValue) WHERE \(table.match)", arguments: [id]) else { return nil }
        let steps = table == .schedules
            ? try Row.fetchAll(db, sql: "SELECT * FROM \(S.tableScheduleSteps) WHERE schedule_id = ? ORDER BY step_index", arguments: [id])
            : []
        return Record(cells: cells(row), steps: steps.map(cells))
    }

    private static func cells(_ row: Row) -> [String: String] {
        var out: [String: String] = [:]
        for (column, value) in row { out[column] = text(value) }
        return out
    }

    private static func text(_ value: DatabaseValue) -> String {
        switch value.storage {
        case .null: "n"
        case .int64(let v): "i\(v)"
        case .double(let v): "r\(v)"  // Swift writes the shortest text that reads back as the same number
        case .string(let v): "t\(v)"
        case .blob(let v): "b\(v.base64EncodedString())"
        }
    }

    private static func value(_ text: String) -> DatabaseValue {
        let rest = String(text.dropFirst())
        switch text.first {
        case "i": return Int64(rest).databaseValue
        case "r": return Double(rest).databaseValue
        case "t": return rest.databaseValue
        case "b": return Data(base64Encoded: rest).databaseValue
        default: return .null
        }
    }

    private static func json(_ value: some Encodable) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return String(decoding: try encoder.encode(value), as: UTF8.self)
    }

    private static func decode<T: Decodable>(_ type: T.Type, _ json: String?) -> T? {
        json.flatMap { try? JSONDecoder().decode(type, from: Data($0.utf8)) }
    }

    /// Nil only for no row. A copy that cannot be read stops the Undo: it must never pass for "there was none".
    private static func stored(_ json: String?) throws -> Record? {
        try json.map { try JSONDecoder().decode(Record.self, from: Data($0.utf8)) }
    }
}
