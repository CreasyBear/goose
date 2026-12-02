import Foundation
import WhoopStore
import GRDB
import StrandAnalytics

/// Reads journal answers without rewriting their original keys or sources. Native answers win an
/// imported duplicate, then the chosen wording and explicit alias order resolve merged questions.
public enum JournalRead {
    public static let nativeSource = "noop-journal"

    public static func normalize(_ value: String) -> String {
        JournalEntry.normalizedQuestion(value)
    }

    public static func entries(reader: StoreReader, from: String, to: String,
                               aliases: [String: String], aliasOrder: [String: Int]) async -> [JournalEntry] {
        (try? await entriesThrowing(reader: reader, from: from, to: to, aliases: aliases, aliasOrder: aliasOrder)) ?? []
    }

    public static func entriesThrowing(reader: StoreReader, from: String, to: String,
                                       aliases: [String: String], aliasOrder: [String: Int]) async throws -> [JournalEntry] {
        var imported: [JournalEntry] = []
        for id in reader.importedReadIds {
            imported += try await reader.store.journalEntries(deviceId: id, from: from, to: to)
        }
        let native = try await reader.store.journalEntries(deviceId: nativeSource, from: from, to: to)
        return fold(imported: imported, native: native, aliases: aliases, aliasOrder: aliasOrder)
    }

    public static func baselinePolicy(reader: StoreReader, from: String, to: String) async throws
        -> (feverDays: Set<String>, exclusions: BaselineExclusionSet) {
        try await reader.store.registryWriter.read { db in try baselinePolicy(reader: reader, from: from, to: to, db: db) }
    }

    /// The coach protocol resolves baselines synchronously. Both callers see one SQLite snapshot.
    public static func currentBaselinePolicy(reader: StoreReader, from: String, to: String) throws -> (Set<String>, BaselineExclusionSet) {
        try reader.store.registryWriter.read { db in try baselinePolicy(reader: reader, from: from, to: to, db: db) }
    }

    private static func baselinePolicy(reader: StoreReader, from: String, to: String, db: Database) throws -> (Set<String>, BaselineExclusionSet) {
        let imported = try reader.importedReadIds.flatMap { try WhoopStore.journalEntries(in: db, deviceId: $0, from: from, to: to) }
        let native = try WhoopStore.journalEntries(in: db, deviceId: nativeSource, from: from, to: to)
        let days = feverDays(from: fold(imported: imported, native: native, aliases: [:]))
        return (days, try exclusions(db: db, deviceId: reader.activeDeviceId, feverDays: days))
    }

    /// Combine owner-scoped civil-date windows with the fever dates in the journal history.
    public static func exclusions(store: WhoopStore, deviceId: String, feverDays: Set<String>) throws -> BaselineExclusionSet {
        try store.registryWriter.read { db in try exclusions(db: db, deviceId: deviceId, feverDays: feverDays) }
    }

    private static func exclusions(db: Database, deviceId: String, feverDays: Set<String>) throws -> BaselineExclusionSet {
        guard let owner = SleepOverrideDevice(deviceId) else { return .init(loggedFeverDays: feverDays) }
        let windows = try owner.restWindows(in: db).map {
            BaselineExclusionWindow(startDay: $0.startDay, endDay: $0.endDay, reason: .restMode)
        }
        return .init(loggedFeverDays: feverDays, windows: windows)
    }

    public typealias PolicyError = SleepOverrideDevice.PolicyError

    public static func restWindow(_ raw: String, owner: SleepOverrideDevice) throws -> SleepOverrideDevice.RestWindow {
        try owner.decodeRestWindow(Data(raw.utf8))
    }

    public static func restWindows(store: WhoopStore, owner: SleepOverrideDevice) throws -> [SleepOverrideDevice.RestWindow] {
        try store.registryWriter.read { db in try owner.restWindows(in: db) }
    }

    private typealias Window = SleepOverrideDevice.RestWindow

    private static func started(_ w: Window, at ms: Int, day: String) -> Bool {
        w.activatedAtEpochMs.map { $0 <= ms } ?? (w.startDay <= day)
    }

    private static func active(_ w: Window, at ms: Int, day: String) -> Bool {
        started(w, at: ms, day: day) && (w.expiresAtEpochMs.map { ms < $0 } ?? (w.endDay.map { day <= $0 } ?? true))
    }

    public static func latestRestWindow(store: WhoopStore, owner: SleepOverrideDevice, now: Date) throws -> SleepOverrideDevice.RestWindow? {
        let ms = Int(now.timeIntervalSince1970 * 1000), day = StoreReader.localDayKey(now)
        func rank(_ w: Window) -> (Int, Int, String) { (active(w, at: ms, day: day) ? 1 : 0, w.activatedAtEpochMs ?? 0, w.startDay) }
        return try restWindows(store: store, owner: owner).filter { started($0, at: ms, day: day) }.max { rank($0) < rank($1) }
    }

    /// A new active interval replaces future clock-skew records and bounds overlapping predecessors.
    /// Disable uses the same snapshot and closes every active interval, even after a clock rollback.
    public static func updateRestWindow(store: WhoopStore, owner: SleepOverrideDevice,
                                        record: SleepOverrideDevice.RestWindow?, now: Date) throws {
        let prefix = owner.prefix(.restMode), ms = Int(now.timeIntervalSince1970 * 1000)
        let day = StoreReader.localDayKey(now)
        try store.registryWriter.write { db in
            func save(_ w: Window) throws {
                let raw = String(decoding: try JSONEncoder().encode(w), as: UTF8.self)
                try WhoopStore.set(db: db, key: prefix + w.startDay, value: raw)
            }
            func remove(_ w: Window) throws { _ = try WhoopStore.delete(db: db, key: prefix + w.startDay) }
            func close(_ w: Window, at end: Int, on endDay: String) throws {
                var closed = w
                if closed.activatedAtEpochMs == nil, let midnight = HostTimeZone.startOfDayEpoch(forDayKey: w.startDay), midnight > 0 {
                    closed.activatedAtEpochMs = midnight * 1000
                }
                if let start = closed.activatedAtEpochMs {
                    if end <= start { try remove(w); return }
                    closed.expiresAtEpochMs = end
                }
                closed.endDay = max(w.startDay, endDay)
                try save(closed)
            }
            if let record {
                // Permit an explicit rewrite of this key, but never reconstruct a lost owner policy.
                let raw = try WhoopStore.get(db: db, key: prefix + record.startDay)
                if raw == nil { _ = try owner.restWindows(in: db) }
                // One key per civil date: a pending interval cannot evict its active occupant.
                let previous = raw.flatMap { try? restWindow($0, owner: owner) }
                if started(record, at: ms, day: day) || previous.map({ active($0, at: ms, day: day) }) != true {
                    try save(record)
                }
            }
            let windows = try owner.restWindows(in: db)
            if record == nil || record.map({ active($0, at: ms, day: day) }) == true {
                for w in windows where !started(w, at: ms, day: day) { try remove(w) }
                let current = windows.filter { active($0, at: ms, day: day) }.sorted {
                    ($0.activatedAtEpochMs ?? 0, $0.startDay) < ($1.activatedAtEpochMs ?? 0, $1.startDay)
                }
                for (older, newer) in zip(current, current.dropFirst()) {
                    try close(older, at: newer.activatedAtEpochMs ?? ms, on: newer.startDay)
                }
                if record == nil, let last = current.last {
                    try close(last, at: ms, on: StoreReader.localDayKey(now.addingTimeInterval(-0.001)))
                }
            }
            try owner.refreshRestModeMarker(in: db)
        }
    }

    public static func feverDays(from entries: [JournalEntry]) -> Set<String> {
        Set(entries.compactMap { entry -> String? in
            guard entry.answeredYes else { return nil }
            let q = entry.question.lowercased()
            return (q.contains("fever") || q.contains("sick") || q.contains("illness")) ? entry.day : nil
        })
    }

    public static func fold(imported: [JournalEntry],
                     native: [JournalEntry],
                     aliases: [String: String],
                     aliasOrder: [String: Int] = [:]) -> [JournalEntry] {
        // An untouched catalog must behave exactly as before, through the very same function every
        // other read has always used.
        guard !aliases.isEmpty else {
            return unaliased(imported: imported, native: native)
        }

        var best: [String: (entry: JournalEntry, rank: (Int, Int, Int))] = [:]
        for (isNative, list) in [(false, imported), (true, native)] {
            for (index, entry) in list.enumerated() {
                let key = normalize(entry.question)
                let target = aliases[key]
                let question = target ?? entry.question
                // Bucketing on the VERBATIM resolved question, not its normalised form: a row that no
                // alias touches must land exactly where `mergeJournal` puts it today, so this only ever
                // merges what the user explicitly merged.
                let bucket = entry.day + "\u{1F}" + question
                // Negative index so that, all else equal, the LAST row wins — `mergeJournal`'s
                // last-write-wins within a list (two imported source ids can carry the same day and
                // question), preserved.
                let aliasRank = aliasOrder[key].map { $0 + 1 } ?? Int.max - 1
                let rank = (isNative ? 0 : 1,
                            target == nil ? 0 : aliasRank,
                            -index)
                if let existing = best[bucket], existing.rank <= rank { continue }
                let folded = target == nil ? entry : JournalEntry(day: entry.day,
                                                                  question: question,
                                                                  answeredYes: entry.answeredYes,
                                                                  notes: entry.notes,
                                                                  numericValue: entry.numericValue)
                best[bucket] = (folded, rank)
            }
        }
        return best.values.map(\.entry).sorted { ($0.day, $0.question) < ($1.day, $1.question) }
    }

    public static func foldDay<V>(_ values: [String: V],
                           aliases: [String: String],
                           aliasOrder: [String: Int] = [:]) -> [String: V] {
        guard !aliases.isEmpty else { return values }
        var out: [String: V] = [:]
        var rank: [String: Int] = [:]
        for (question, value) in values.sorted(by: { $0.key < $1.key }) {
            let key = normalize(question)
            let target = aliases[key]
            let resolved = target ?? question
            let candidate = target == nil ? 0 : aliasOrder[key].map { $0 + 1 } ?? Int.max - 1
            if let held = rank[resolved], held <= candidate { continue }
            out[resolved] = value
            rank[resolved] = candidate
        }
        return out
    }

    public static func writeTarget(_ question: String, aliases: [String: String]) -> String {
        aliases[normalize(question)] ?? question
    }

    private static func unaliased(imported: [JournalEntry], native: [JournalEntry]) -> [JournalEntry] {
        var byKey: [String: JournalEntry] = [:]
        for e in imported { byKey[e.day + "\u{1F}" + e.question] = e }
        for e in native { byKey[e.day + "\u{1F}" + e.question] = e }
        return byKey.values.sorted { ($0.day, $0.question) < ($1.day, $1.question) }
    }
}
