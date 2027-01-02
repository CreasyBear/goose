import Foundation
import WhoopStore

/// What the clocks of one zone show: how far it is from UTC, and every change of that. It is written down, so nobody has to look
/// the zone up again. Android's core has no files with the zones of the world, and a country can change its rules.
public struct ZoneRules: Equatable, Sendable {
    public struct Change: Equatable, Sendable {
        public let at: Int
        /// Seconds east of UTC, from then on.
        public let offset: Int
        public init(at: Int, offset: Int) { (self.at, self.offset) = (at, offset) }
    }

    /// No clock on earth is further from UTC, and no stored offset (`DoseEvent.utcOffsetSeconds`).
    static let widestOffset = 64_800

    /// `Australia/Perth`. Empty when only the offset is known.
    public let id: String
    /// Seconds east of UTC, before the first change.
    public let first: Int
    /// Oldest first.
    public let changes: [Change]

    init(id: String, first: Int, changes: [Change]) {
        self.id = id
        self.first = first
        self.changes = changes
    }

    /// A place that is known by its offset alone.
    public init(offset: Int) { self.init(id: "", first: offset, changes: []) }

    /// The changes from ten years before `now` to a year after it, found by asking for the offset of every day. The host's own
    /// table reaches as far (`CoreShadow.buildTimeZonePayload`). It is asked again at every start, so the year ahead never runs out.
    public init(id: String, around now: Int, offsetAt: (Int) -> Int) {
        let from = now - 3_650 * 86_400, to = now + 366 * 86_400
        let first = offsetAt(from)
        var changes: [Change] = []
        var at = from, offset = first
        while at < to {
            let next = min(at + 86_400, to)
            guard offsetAt(next) != offset else { at = next; continue }
            // `offset` still holds at `before` and does not hold at `after`.
            var before = at, after = next
            while after - before > 1 {
                let middle = before + (after - before) / 2
                if offsetAt(middle) == offset { before = middle } else { after = middle }
            }
            offset = offsetAt(after)
            changes.append(Change(at: after, offset: offset))
            at = after
        }
        self.init(id: id, first: first, changes: changes)
    }

    /// The zone the phone is in, as its host told it (`HostTimeZone`).
    public static func phone(at now: Int) -> ZoneRules {
        ZoneRules(id: HostTimeZone.currentIdentifier, around: now) { HostTimeZone.phoneOffsetSec(forEpoch: Int64($0)) }
    }

    public func offset(at moment: Int) -> Int { changes.last { $0.at <= moment }?.offset ?? first }

    func isSame(as other: ZoneRules) -> Bool {
        id.isEmpty && other.id.isEmpty ? self == other : id == other.id
    }

    /// The same without what was before `moment`.
    func since(_ moment: Int) -> ZoneRules {
        ZoneRules(id: id, first: offset(at: moment), changes: changes.filter { $0.at > moment })
    }

    /// What is over stays as it was written down, and what is to come is taken from `newer`: a government can call a change off.
    func refreshed(by newer: ZoneRules, at now: Int) -> ZoneRules {
        var known = changes.filter { $0.at <= now }
        if (known.last?.offset ?? first) != newer.offset(at: now) { known.append(Change(at: now, offset: newer.offset(at: now))) }
        return ZoneRules(id: id, first: first, changes: known + newer.changes.filter { $0.at > now })
    }
}

/// Where the wearer was: "from this moment on, this zone". The one answer to what the clock on the wall showed at a moment, for
/// every record that does not say it itself.
///
/// ```
/// CONTRACT
///   Always:   there is one stay at least. The stays are in the order of time, and the first one counts for all time before it.
///             Two stays that follow each other are of two zones.
///   note:     afterwards the phone is in `zone`, and no stay begins later than `now`. The same note twice changes nothing.
///   add:      a stay the phone was seen in never changes. Only the time before the first one is filled in.
/// ```
public struct ZoneHistory: Equatable, Sendable {
    public struct Stay: Equatable, Sendable {
        public fileprivate(set) var from: Int
        public fileprivate(set) var zone: ZoneRules
    }

    /// An offset that something else wrote down: a scored day, or a row of a WHOOP file.
    public struct Seen: Equatable, Sendable {
        public let from: Int
        /// Seconds east of UTC.
        public let offset: Int
        public init(from: Int, offset: Int) { (self.from, self.offset) = (from, offset) }
    }

    public private(set) var stays: [Stay]

    /// `zone` is where the phone is now, and `seen` is what is known of the time before.
    public init(phone zone: ZoneRules, now: Int, seen: [Seen] = []) {
        stays = Self.stays(seen.filter { $0.from < now }, home: zone)
        guard let last = stays.last else {
            stays = [Stay(from: now, zone: zone)]
            return
        }
        if last.zone != zone { stays.append(Stay(from: now, zone: zone.since(now))) }
    }

    public func offset(at moment: Int) -> Int { zone(at: moment).offset(at: moment) }

    public func zone(at moment: Int) -> ZoneRules { (stays.last { $0.from <= moment } ?? stays[0]).zone }

    /// The zone of a place that the phone has left since. Nil for the place where it is.
    func left(at moment: Int) -> ZoneRules? {
        let i = stays.lastIndex { $0.from <= moment } ?? 0
        return i + 1 < stays.count ? stays[i].zone : nil
    }

    /// The phone is in `zone`.
    public mutating func note(_ zone: ZoneRules, seenAt now: Int) {
        // Such a stay was noted while the phone's clock ran ahead.
        for i in stays.indices where stays[i].from > now { stays[i].from = now }
        let last = stays.count - 1
        if stays[last].zone.isSame(as: zone) {
            stays[last].zone = stays[last].zone.refreshed(by: zone, at: now)
        } else {
            stays.append(Stay(from: now, zone: zone.since(now)))
        }
        tidy()
    }

    /// Fills in the time before the first stay.
    public mutating func add(earlier seen: [Seen]) {
        let known = stays[0]
        let earlier = Self.stays(seen.filter { $0.from < known.from }, home: known.zone)
        guard let last = earlier.last else { return }
        stays = earlier + (last.zone == known.zone ? Array(stays.dropFirst()) : stays)
        tidy()
    }

    /// `span`, cut wherever the clock on the wall jumped, by a journey or by the zone's own rules.
    public func pieces(of span: Range<Int>) -> [(span: Range<Int>, offset: Int)] {
        guard !span.isEmpty else { return [] }
        var cuts = [span.lowerBound]
        for (i, stay) in stays.enumerated() {
            let from = i == 0 ? Int.min : stay.from, to = i + 1 < stays.count ? stays[i + 1].from : Int.max
            for at in [stay.from] + stay.zone.changes.map(\.at) where from <= at && at < to && span.contains(at) { cuts.append(at) }
        }
        cuts.sort()
        var pieces: [(span: Range<Int>, offset: Int)] = []
        for (i, from) in cuts.enumerated() {
            let to = i + 1 < cuts.count ? cuts[i + 1] : span.upperBound, east = offset(at: from)
            guard from < to else { continue }
            if let last = pieces.last, last.offset == east {
                pieces[pieces.count - 1].span = last.span.lowerBound..<to
            } else {
                pieces.append((from..<to, east))
            }
        }
        return pieces
    }

    /// `seen` as stays. Whatever fits the clock of `home` was at home, so a change of the clocks there is no journey.
    private static func stays(_ seen: [Seen], home: ZoneRules) -> [Stay] {
        let seen = seen.sorted { $0.from < $1.from }
        guard let first = seen.first else { return [] }
        var stays = [Stay(from: first.from, zone: home)]
        for row in seen {
            // A scored day has the offset of its noon, a row of a file the one of its start.
            let isHome = [row.from, row.from + 43_200].contains { home.offset(at: $0) == row.offset }
            let zone = isHome ? home : ZoneRules(offset: row.offset)
            if stays[stays.count - 1].zone != zone { stays.append(Stay(from: row.from, zone: zone)) }
        }
        return stays
    }

    private mutating func tidy() {
        var kept: [Stay] = []
        for (i, stay) in stays.enumerated() {
            // Nothing happened in a stay that was over when it began. The first one still counts for the time before it.
            if i > 0, i + 1 < stays.count, stays[i + 1].from == stay.from { continue }
            if let last = kept.last, last.zone.isSame(as: stay.zone) {
                kept[kept.count - 1].zone = last.zone.refreshed(by: stay.zone, at: stay.from)
            } else {
                kept.append(stay)
            }
        }
        stays = kept
    }
}

// MARK: - In the store

/// One value beside the other facts of its kind, so it goes with the store into every backup. No table, no column.
extension ZoneHistory {
    public static let key = "clock.zones.v1"

    /// The app is younger than this, so a phone that shows an earlier time has lost its clock. 1 January 2025.
    private static let oldestNow = 1_735_689_600

    /// A newly opened store may already have the first phone-zone note from `follow`.
    /// A journey, an unreadable record or any other host state rules out an empty sample store.
    package static func hasOnlyBootstrapHostState(in store: WhoopStore) async throws -> Bool {
        guard let snapshot = try await store.singleTextHostStateSnapshot(forKey: key) else { return true }
        if snapshot.totalCount == 0 { return true }
        guard snapshot.totalCount == 1,
              let raw = snapshot.textData,
              let history = try? JSONDecoder().decode(ZoneHistory.self, from: raw),
              history.stays.count == 1, history.stays[0].from >= oldestNow
        else { return false }
        // Codable ignores unknown fields. Only accept the exact format this writer produces.
        return try encoded(history).utf8.elementsEqual(raw)
    }

    /// Nil when there is none yet, or none that can be read. `note` makes a new one then.
    public static func read(_ store: WhoopStore) async throws -> ZoneHistory? {
        let raw = try store.getThrowing(key)
        return raw.flatMap(decoded(_:))
    }

    /// The phone is in `zone`. The first time, the days that were scored already say where the wearer was before. It writes only
    /// what is new, in one transaction. When it throws, the store is as it was and the next note makes up for it.
    @discardableResult
    public static func note(_ zone: ZoneRules, seenAt now: Int, in store: WhoopStore) async throws -> ZoneHistory? {
        // Most notes bring nothing new, and a read does not wait for whoever is writing.
        let snap = try await store.zoneHistoryReadSnapshot(key: key)
        let beforeStored = snap.storedJSON.flatMap(decoded(_:))
        let beforeNoted = noted(
            zone, seenAt: now, stored: beforeStored,
            maxMeasuredHrTs: snap.maxFingerprintHrTs, fingerprintRows: snap.fingerprintSignatures
        )
        guard beforeStored != beforeNoted else { return beforeStored }
        return try await store.mutateZoneHistoryTransaction(key: key) { storedJSON, maxHrTs, fingerprintRows in
            let current = storedJSON.flatMap(decoded(_:))
            guard let history = noted(
                zone, seenAt: now, stored: current,
                maxMeasuredHrTs: maxHrTs, fingerprintRows: fingerprintRows
            ) else {
                return (newJSON: nil, result: nil)
            }
            let updatedJSON = current != history ? try encoded(history) : nil
            return (newJSON: updatedJSON, result: history)
        }
    }

    /// Notes where the phone is, and has every day of the wearer go by where it was then (`HostTimeZone.use`). For whoever opens the
    /// wearer's store, and when the phone's zone changes. When the note cannot be written, the list that is stored holds, and the next
    /// call makes up for it.
    public static func follow(in store: WhoopStore, now: Int = Int(Date().timeIntervalSince1970)) async {
        var history = try? await note(.phone(at: now), seenAt: now, in: store)
        if history == nil { history = try? await read(store) }
        if let history { HostTimeZone.use(history) }
    }

    /// The offsets of a file, for the time before the phone was seen anywhere. The same file twice adds nothing.
    public static func add(earlier seen: [Seen], in store: WhoopStore) async throws {
        try await store.mutateZoneHistoryTransaction(key: key) { storedJSON, _, _ in
            guard let known = storedJSON.flatMap(decoded(_:)) else {
                return (newJSON: nil, result: ())
            }
            var history = known
            history.add(earlier: seen)
            let updatedJSON = history != known ? try encoded(history) : nil
            return (newJSON: updatedJSON, result: ())
        }
    }

    /// What the list is after the note. Nil when there is none and the phone has lost its clock.
    private static func noted(
        _ zone: ZoneRules,
        seenAt now: Int,
        stored: ZoneHistory?,
        maxMeasuredHrTs: Int,
        fingerprintRows: [(day: String, semanticSignature: String?)]
    ) -> ZoneHistory? {
        guard var history = stored else {
            return now < oldestNow ? nil : ZoneHistory(phone: zone, now: now, seen: scoredDays(from: fingerprintRows))
        }
        // Either the last stay was noted while the clock ran ahead, or the clock is behind now. What the strap has measured tells
        // them apart: a clock that is behind that would cut away every journey there was.
        if let last = history.stays.last, last.from > now {
            if now < max(oldestNow, maxMeasuredHrTs - ClockPolicy.isAskedAboveSec) { return history }
        }
        history.note(zone, seenAt: now)
        return history
    }

    /// The offset each day was scored with. Of two straps on one day the one with more heart rates counts.
    private static func scoredDays(from rows: [(day: String, semanticSignature: String?)]) -> [Seen] {
        var byDay: [String: Seen] = [:]
        for row in rows {
            guard let offset = DailyAnalysis.recordedTzOffset(fromSemanticSignature: row.semanticSignature),
                  let midnight = HostTimeZone.utcMidnightEpoch(forDayKey: row.day) else { continue }
            byDay[row.day] = Seen(from: midnight - offset, offset: offset)
        }
        return Array(byDay.values)
    }

    private static func decoded(_ raw: String) -> ZoneHistory? {
        try? JSONDecoder().decode(ZoneHistory.self, from: Data(raw.utf8))
    }

    private static func encoded(_ history: ZoneHistory) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return try String(decoding: encoder.encode(history), as: UTF8.self)
    }
}

/// `{"stays":[{"from":1766000000,"first":28800,"id":"Australia/Perth","changes":[[1775318400,36000]]}]}`
extension ZoneHistory: Codable {
    private struct Wire: Codable {
        let from: Int, id: String, first: Int, changes: [[Int]]
    }

    private enum CodingKeys: String, CodingKey { case stays }

    /// A list that breaks the contract is none.
    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let wire = try container.decode([Wire].self, forKey: .stays)
        func isOffset(_ seconds: Int) -> Bool { (-ZoneRules.widestOffset...ZoneRules.widestOffset).contains(seconds) }
        func isRising(_ moments: [Int]) -> Bool { zip(moments, moments.dropFirst()).allSatisfy { $0 <= $1 } }
        guard !wire.isEmpty, isRising(wire.map(\.from)), wire.allSatisfy({ stay in
            isOffset(stay.first) && stay.changes.allSatisfy { $0.count == 2 && isOffset($0[1]) } && isRising(stay.changes.map { $0[0] })
        }) else {
            throw DecodingError.dataCorruptedError(forKey: .stays, in: container, debugDescription: "Not a list of stays")
        }
        stays = wire.map { stay in
            Stay(from: stay.from, zone: ZoneRules(id: stay.id, first: stay.first,
                                                  changes: stay.changes.map { ZoneRules.Change(at: $0[0], offset: $0[1]) }))
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(stays.map { stay in
            Wire(from: stay.from, id: stay.zone.id, first: stay.zone.first, changes: stay.zone.changes.map { [$0.at, $0.offset] })
        }, forKey: .stays)
    }
}
