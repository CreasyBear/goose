import Foundation
import StrandAnalytics
import WhoopStore

/// How the Sleep screens turn stored sleep blocks into the night they show (Android plan E-3, moved from
/// `SleepView` and `SleepModel` so the Apple and the Android Sleep screens pick the same main night): blocks are
/// grouped by the calendar day they end on, each day's main night is the bridged group `SleepStageTotals`
/// selects, a sleepless lead stub is dropped from its displayed onset, and everything outside the group is a nap.
public enum SleepNight {
    /// Longest a leading block can be and still be treated as a spurious pre-sleep awake stub (lying in bed
    /// before sleep). Generous (a few hours) because the reporter's stub ran 21:41 → 00:27 — ~2h45m of
    /// pre-sleep awake — so a tight cap missed it (#736). The real guard against swallowing a genuine first
    /// sleep fragment is `preOnsetStubAsleepMaxMin`: a stub must be essentially SLEEPLESS, which a real sleep
    /// block never is. The cap only stops a pathological all-day awake block from being silently dropped.
    public static let preOnsetStubMaxMin: Double = 240
    /// Most asleep minutes a fragment can carry and still count as a (sleepless) pre-onset awake stub. A real
    /// first sleep fragment of a biphasic night carries far more, so it's never mistaken for a stub. (#736)
    public static let preOnsetStubAsleepMaxMin: Double = 3
    /// A leading pre-onset fragment carrying SOME sleep is still spurious when it is minor RELATIVE to the
    /// night's main block: its asleep minutes are below this fraction of the largest fragment's. A genuine
    /// biphasic first sleep is comparable to the main block (well above this) and is kept; only a small stray
    /// lead is dropped. Extends the essentially-sleepless `preOnsetStubAsleepMaxMin` rule (#736), which missed
    /// a lead carrying a few minutes more than 3. Mirrors Android PRE_ONSET_STUB_MINOR_FRAC. (#259)
    public static let preOnsetStubMinorFrac: Double = 0.15
    /// Absolute floor (ASLEEP minutes) under the #259 relative "minor lead" test: a leading fragment that
    /// carries at least this much real sleep is a genuine first sleep — a real sleep episode — and is NEVER
    /// a spurious pre-onset lead, however large the main block is. Without it a long main sleep inflates the
    /// 15% relative bar (a 6h night → ~54 min) so a genuine ~34-min first sleep was swallowed and the shown
    /// bedtime jumped hours late, hiding the real onset the bridged night (and the Health write-back, #364)
    /// already spans. 20 min ≈ the shortest standalone sleep episode; below it a handful of asleep minutes
    /// beside a long night is a stray lead. (bridged-night headline: a real 2026-07-14 12:16 first sleep hidden
    /// behind the 1:29 main block)
    public static let preOnsetStubMinorAsleepFloorMin: Double = 20

    /// Pure stub test on a fragment's span + asleep minutes, so the rule is unit-testable without decoding
    /// JSON or building a view. Spurious when BRIEF and EITHER essentially sleepless OR minor relative to the
    /// main block (`refAsleepMin`, the group's largest asleep span): asleep below `preOnsetStubMinorFrac` of
    /// it AND below the absolute `preOnsetStubMinorAsleepFloorMin` real-sleep-episode floor. `refAsleepMin`
    /// defaults to 0 (relative test off). (#736 / #259)
    public static func isPreOnsetAwakeStub(spanMin: Double, asleepMin: Double, refAsleepMin: Double = 0) -> Bool {
        guard spanMin <= preOnsetStubMaxMin else { return false }
        if asleepMin <= preOnsetStubAsleepMaxMin { return true }
        // #259 relative "minor lead" test, floored: a real sleep episode (>= the floor) is never a stray
        // lead, so a long main block can't inflate the 15% bar past a genuine short first sleep.
        return refAsleepMin > 0
            && asleepMin < preOnsetStubMinorFrac * refAsleepMin
            && asleepMin < preOnsetStubMinorAsleepFloorMin
    }

    /// Minutes per stage of a night or a fragment.
    public struct Minutes: Equatable, Sendable {
        public var awake: Double, light: Double, deep: Double, rem: Double
        /// Binary unstaged sleep (`"asleep"` from two-class naps): counts in `asleep` without fabricating Light/Deep/REM.
        public var unstagedAsleep: Double
        /// Unscored / abstained minutes (`"unscored"`): never counted as wake or asleep.
        public var unscored: Double
        public init(awake: Double = 0, light: Double = 0, deep: Double = 0, rem: Double = 0,
                    unstagedAsleep: Double = 0, unscored: Double = 0) {
            self.awake = awake; self.light = light; self.deep = deep; self.rem = rem
            self.unstagedAsleep = unstagedAsleep; self.unscored = unscored
        }
        /// Accumulate aliases under the same stage name used in timeline intervals.
        fileprivate mutating func add(_ amount: Double, stage: String) -> String? {
            switch stage {
            case "wake", "awake": awake += amount; return "awake"
            case "light": light += amount; return "light"
            case "deep": deep += amount; return "deep"
            case "rem": rem += amount; return "rem"
            case "asleep": unstagedAsleep += amount; return "asleep"
            case "none", "unknown", "unscored": unscored += amount; return "unscored"
            default: return nil
            }
        }

        /// Scored time in bed (excludes unscored).
        public var total: Double { awake + light + deep + rem + unstagedAsleep }
        /// Asleep time: light + deep + rem + binary unstaged asleep.
        public var asleep: Double { light + deep + rem + unstagedAsleep }
    }

    /// One stretch of one stage, in seconds from a reference onset. `stage` is "awake", "light", "deep" or "rem".
    public struct Interval: Equatable, Sendable {
        public var stage: String, start: Double, end: Double
        public init(stage: String, start: Double, end: Double) { self.stage = stage; self.start = start; self.end = end }
    }

    /// Decode the imported stagesJSON dict of MINUTES {"light","deep","rem","awake"}, or the array of minute
    /// totals Android's WHOOP CSV and Health Connect imports store ([{"stage","min"}], adopted into the core from
    /// Room); nil when it is neither or carries no minutes.
    public static func minutes(_ json: String?) -> Minutes? {
        guard let json, let obj = try? JSONSerialization.jsonObject(with: Data(json.utf8)) else { return nil }
        return try? aggregateMinutes(obj)
    }

    private static func aggregateMinutes(_ obj: Any) throws -> Minutes? {
        func amount(_ value: Any?) throws -> Double {
            guard let number = value as? NSNumber, String(cString: number.objCType) != "c",
                  number.doubleValue.isFinite, number.doubleValue >= 0
            else { throw StageError.invalid }
            return number.doubleValue
        }
        if let arr = obj as? [[String: Any]] {
            var m = Minutes()
            for seg in arr where seg["start"] == nil {
                guard let name = seg["stage"] as? String else { continue }
                let min = try amount(seg["min"])
                _ = m.add(min, stage: name)
            }
            return m.total > 0 || m.unscored > 0 ? m : nil
        }
        guard let dict = obj as? [String: Any] else { return nil }
        func val(_ key: String) throws -> Double {
            guard let value = dict[key] else { return 0 }
            return try amount(value)
        }
        let m = try Minutes(awake: val("awake"), light: val("light"), deep: val("deep"), rem: val("rem"),
                            unstagedAsleep: val("asleep"), unscored: val("unscored") + val("unknown") + val("none"))
        return m.total > 0 || m.unscored > 0 ? m : nil
    }

    /// Decode the COMPUTED stagesJSON segment array [{"start":epoch,"end":epoch,"stage":"wake"|"light"|"deep"|
    /// "rem"}] into stage minutes plus the real timeline, in seconds from `sessionStart`. The on-device stager
    /// calls awake "wake". (#77)
    public static func segments(_ json: String?, sessionStart: Int) -> (minutes: Minutes, intervals: [Interval])? {
        guard let json, let data = json.data(using: .utf8),
              let arr = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]],
              !arr.isEmpty else { return nil }
        var minutes = Minutes()
        var intervals: [Interval] = []
        for seg in arr {
            guard let rawStart = (seg["start"] as? NSNumber)?.intValue,
                  let end = (seg["end"] as? NSNumber)?.intValue,
                  let name = seg["stage"] as? String else { continue }
            // #259: trim each segment to the effective onset (`sessionStart`) so a hand-edited bedtime the
            // raw was too sparse to re-stage (WHOOP 4.0) can't sum pre-onset stages past time-in-bed — nor
            // draw bars before the onset. No-op when segments already start at/after it (the common case).
            let start = max(rawStart, sessionStart)
            guard end > start else { continue }
            let m = Double(end - start) / 60.0
            guard let stage = minutes.add(m, stage: name) else { continue }
            intervals.append(Interval(stage: stage, start: TimeInterval(start - sessionStart),
                                      end: TimeInterval(end - sessionStart)))
        }
        return (minutes.total > 0 || minutes.unscored > 0) ? (minutes, intervals) : nil
    }

    private typealias Stages = (minutes: Minutes, intervals: [Interval])

    static func stagesFitExplicitBounds(_ row: CachedSleepSession) -> Bool {
        (try? explicitStages(row)) != nil
    }

    /// Writes and explicit display share the exact stage decoder and effective row bounds.
    private static func explicitStages(_ row: CachedSleepSession) throws -> Stages {
        var m = Minutes()
        var intervals: [Interval] = []
        guard let json = row.stagesJSON, !json.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        else { return (m, intervals) }
        var wire = WireObject(json)
        switch try wire.stageContainer() {
        case let .totals(fields):
            for (name, token) in fields {
                guard name != "wake", try m.add(StageNumber(token).minutes(), stage: name) != nil
                else { throw StageError.invalid }
            }
        case let .entries(entries):
            let isAggregate = entries.first?["min"] != nil
            for entry in entries {
                guard let stage = entry["stage"] else { throw StageError.invalid }
                let name = try JSONDecoder().decode(String.self, from: Data(stage))
                if isAggregate {
                    guard entry.count == 2, let token = entry["min"],
                          try m.add(StageNumber(token).minutes(), stage: name) != nil
                    else { throw StageError.invalid }
                } else {
                    guard entry.count == 3, let start = entry["start"], let end = entry["end"],
                          let lo = try StageNumber(start).second(), let hi = try StageNumber(end).second(),
                          lo >= 0, hi > lo else { throw StageError.invalid }
                    let clippedStart = max(row.effectiveStartTs, lo), clippedEnd = min(row.endTs, hi)
                    let seconds = max(0, clippedEnd - clippedStart)
                    guard let stage = m.add(Double(seconds) / 60, stage: name) else { throw StageError.invalid }
                    if seconds > 0 {
                        intervals.append(Interval(stage: stage, start: Double(clippedStart - row.effectiveStartTs),
                                                  end: Double(clippedEnd - row.effectiveStartTs)))
                    }
                }
            }
            if !isAggregate {
                intervals.sort { $0.start < $1.start }
                guard zip(intervals, intervals.dropFirst()).allSatisfy({ $0.end <= $1.start })
                else { throw StageError.invalid }
                return (m, intervals)
            }
        }
        guard (m.total + m.unscored) * 60 <= Double(row.endTs - row.effectiveStartTs) + 1e-6
        else { throw StageError.invalid }
        return (m, intervals)
    }

    /// A fragment's asleep minutes, whichever stages format it stores: the stub test must read both, since a
    /// computed night's segment array is not the imported minutes dict. (2026-07-14 night)
    public static func asleepMinutes(_ json: String?, effectiveStartTs: Int) -> Double {
        stageMinutes(json, effectiveStartTs: effectiveStartTs)?.asleep ?? 0
    }

    private static func stageMinutes(_ json: String?, effectiveStartTs: Int) -> Minutes? {
        minutes(json) ?? segments(json, sessionStart: effectiveStartTs)?.minutes
    }

    /// The browsable day list: every block grouped by the calendar day it ENDS on, newest day first, blocks
    /// within a day oldest to newest. Each day is one night stop. (#170)
    public static func days(_ sessions: [CachedSleepSession], calendar: Calendar? = nil) -> [[CachedSleepSession]] {
        if let calendar {
            func endDay(_ s: CachedSleepSession) -> Date {
                calendar.startOfDay(for: Date(timeIntervalSince1970: TimeInterval(s.endTs)))
            }
            let groups = Dictionary(grouping: sessions, by: endDay)
            return groups.keys.sorted(by: >).map { key in
                (groups[key] ?? []).sorted { $0.effectiveStartTs < $1.effectiveStartTs }
            }
        }
        let groups = Dictionary(grouping: sessions) { HostTimeZone.dayKey(forEpoch: $0.endTs) }
        return groups.keys.sorted(by: >).map { key in
            (groups[key] ?? []).sorted { $0.effectiveStartTs < $1.effectiveStartTs }
        }
    }

    /// A nap the wearer added (`isAddedByHand`), with readings or without: never a part of the night.
    public static func isBinaryNap(_ row: CachedSleepSession) -> Bool { row.isAddedByHand }

    /// The day's MAIN-night group: the winning block plus the adjacent fragments bridged into it, ascending by
    /// effective onset (`SleepStageTotals.mainNightGroupIndices`). Only blocks outside it are naps. (#561 / #555)
    public static func mainGroup(_ sessions: [CachedSleepSession], offsetSec: Int,
                                 habitualMidsleepSec: Int? = nil, splitMergeSessionIds: Set<String>? = nil) -> [CachedSleepSession] {
        if let explicit = SleepNightOverrides.applySplitMerge(groups: sessions, override: splitMergeSessionIds) {
            return explicit
        }
        let nightRows = sessions.filter { !isBinaryNap($0) }
        guard let idx = SleepStageTotals.mainNightGroupIndices(
            nightRows.map { SleepStageTotals.NightBlock(start: $0.effectiveStartTs, end: $0.endTs) },
            offsetSec: offsetSec, habitualMidsleepSec: habitualMidsleepSec) else { return [] }
        return idx.map { nightRows[$0] }.sorted { $0.effectiveStartTs < $1.effectiveStartTs }
    }

    /// Below this many asleep minutes a block off the main night is a detector crumb, not a nap.
    public static let napMinAsleepMinutes = 10.0

    /// One nap of a day.
    public struct DayNap: Sendable {
        public let row: CachedSleepSession
        /// Minutes asleep, whatever else happened in them.
        public let asleepMinutes: Double
        /// The part of `asleepMinutes` that counts on top of the night. A minute inside the night, or inside a nap the
        /// wearer set, is counted there.
        public let countedMinutes: Double
        /// False when the strap read nothing during it. 0 minutes asleep is then no measurement.
        public let measured: Bool
        /// What the strap found in the same hours, when the wearer set this nap. It is no nap of its own.
        public fileprivate(set) var found: CachedSleepSession?
        public var startTs: Int { row.startTs }
    }

    /// The day's naps: blocks outside its main-night group (`mainGroup`) that the wearer set, or with at least
    /// `napMinAsleepMinutes` asleep, oldest first. A nap is "not the main night", never a duration gate, so a short
    /// night stays the night and the label cannot contradict the pick (#518). A nap the strap found that is mostly one
    /// the wearer set is that nap. This is the one rule for a list of naps and for what they add to a sum.
    ///
    /// `nights` are the main nights of the days around: a nap that ends before midnight can reach into the next one.
    public static func naps(_ day: [CachedSleepSession], mainGroup: [CachedSleepSession],
                            nights: [CachedSleepSession] = []) -> [DayNap] {
        func hours(_ row: CachedSleepSession) -> Range<Int> {
            row.effectiveStartTs..<max(row.effectiveStartTs, row.endTs)
        }
        let others = day.filter { row in
            !mainGroup.contains(row) && (row.userEdited
                || asleepMinutes(row.stagesJSON, effectiveStartTs: row.effectiveStartTs) >= napMinAsleepMinutes)
        }.sorted { ($0.userEdited ? 0 : 1, $0.effectiveStartTs) < ($1.userEdited ? 0 : 1, $1.effectiveStartTs) }
        var counted = (mainGroup + nights).map(hours)
        var naps: [DayNap] = []
        for row in others {
            if !row.userEdited, let i = naps.firstIndex(where: { $0.row.userEdited && SleepSessionDedup.covers($0.row, row) }) {
                if hours(naps[i].found ?? row).count <= hours(row).count { naps[i].found = row }
                continue
            }
            let minutes = stageMinutes(row.stagesJSON, effectiveStartTs: row.effectiveStartTs)
            naps.append(DayNap(row: row, asleepMinutes: minutes?.asleep ?? 0,
                               countedMinutes: asleepMinutes(of: row, outside: counted),
                               measured: (minutes?.total ?? 0) > 0, found: nil))
            counted.append(hours(row))
        }
        return naps.sorted { $0.row.effectiveStartTs < $1.row.effectiveStartTs }
    }

    /// The minutes asleep in `row` that lie in none of `spans`. Without a timeline the sleep is spread evenly.
    private static func asleepMinutes(of row: CachedSleepSession, outside spans: [Range<Int>]) -> Double {
        let start = row.effectiveStartTs
        let near = spans.filter { $0.lowerBound < row.endTs && start < $0.upperBound }
            .sorted { $0.lowerBound < $1.lowerBound }
        func seconds(_ from: Int, _ to: Int) -> Int {
            var at = from, free = 0
            for span in near where at < to {
                free += max(0, min(span.lowerBound, to) - at)
                at = max(at, span.upperBound)
            }
            return free + max(0, to - at)
        }
        if minutes(row.stagesJSON) == nil, let timeline = segments(row.stagesJSON, sessionStart: start)?.intervals {
            return timeline.filter { !["awake", "unscored"].contains($0.stage) }
                .reduce(0) { $0 + Double(seconds(start + Int($1.start), start + Int($1.end))) / 60 }
        }
        guard row.endTs > start else { return 0 }
        return asleepMinutes(row.stagesJSON, effectiveStartTs: start)
            * Double(seconds(start, row.endTs)) / Double(row.endTs - start)
    }

    /// The night's DISPLAYED onset (bedtime): the first fragment that is not a spurious leading pre-onset awake
    /// stub, falling back to the earliest onset when the whole group is stub-like. (#736, #259)
    public static func onsetTs(_ group: [CachedSleepSession]) -> Int {
        guard let first = group.first else { return 0 }
        let refAsleepMin = group.map { asleepMinutes($0.stagesJSON, effectiveStartTs: $0.effectiveStartTs) }.max() ?? 0
        for frag in group {
            let spanMin = Double(frag.endTs - frag.effectiveStartTs) / 60.0
            let asleepMin = asleepMinutes(frag.stagesJSON, effectiveStartTs: frag.effectiveStartTs)
            if !isPreOnsetAwakeStub(spanMin: spanMin, asleepMin: asleepMin, refAsleepMin: refAsleepMin) {
                return frag.effectiveStartTs
            }
        }
        return first.effectiveStartTs
    }

    /// One day's main night, merged from its group: onset to wake, the stage minutes summed over the shown
    /// fragments, their timeline in seconds from the onset with the gaps between fragments as awake, and the
    /// fragments themselves (`group` the whole bridged group, `shown` without a dropped lead stub).
    public struct Main: Sendable {
        public var onset: Int, wake: Int
        public var minutes: Minutes
        public var intervals: [Interval]
        public var group: [CachedSleepSession], shown: [CachedSleepSession]
    }

    /// The main night of one day's blocks, nil when its group decodes to no asleep minutes. (#170, #318, #555,
    /// #561, #736)
    public static func main(_ sessions: [CachedSleepSession], offsetSec: Int,
                            habitualMidsleepSec: Int?,
                            splitMergeSessionIds: Set<String>? = nil) -> Main? {
        let explicit = SleepNightOverrides.applySplitMerge(groups: sessions, override: splitMergeSessionIds)
        let group = explicit ?? mainGroup(sessions, offsetSec: offsetSec, habitualMidsleepSec: habitualMidsleepSec)
        guard let first = group.first, let last = group.last else { return nil }
        let onset = explicit == nil ? onsetTs(group) : first.effectiveStartTs
        let wake = explicit?.map(\.endTs).max() ?? last.endTs
        let shown = Array(group.drop { $0.effectiveStartTs < onset })
        var total = Minutes()
        var intervals: [Interval] = []
        for frag in shown {
            let stages: Stages
            if explicit != nil {
                guard let validated = try? explicitStages(frag) else { return nil }
                stages = validated
            } else if let timeline = segments(frag.stagesJSON, sessionStart: frag.effectiveStartTs) {
                stages = timeline
            } else if let m = minutes(frag.stagesJSON), m.total > 0 {
                stages = (m, [])
            } else {
                continue
            }
            total.awake += stages.minutes.awake; total.light += stages.minutes.light
            total.deep += stages.minutes.deep; total.rem += stages.minutes.rem
            total.unstagedAsleep += stages.minutes.unstagedAsleep
            total.unscored += stages.minutes.unscored
            let shift = TimeInterval(frag.effectiveStartTs - onset)
            for iv in stages.intervals {
                intervals.append(Interval(stage: iv.stage, start: iv.start + shift, end: iv.end + shift))
            }
        }
        for gap in SleepNightOverrides.wakeGaps(in: shown) {
            let gapStart = gap.lowerBound, gapEnd = gap.upperBound
            // Whether anything was read in the gap is `CoreRead.night`'s to ask: it takes one with no reading out again.
            if explicit != nil { total.awake += Double(gapEnd - gapStart) / 60 }
            intervals.append(Interval(stage: "awake", start: TimeInterval(gapStart - onset),
                                      end: TimeInterval(gapEnd - onset)))
        }
        guard total.asleep > 0 else { return nil }
        return Main(onset: onset, wake: wake, minutes: total, intervals: intervals.sorted { $0.start < $1.start },
                    group: group, shown: shown)
    }
}

/// Strict syntax at the sleep RPC boundary; stage containers use the same string and object scanner.
public enum SleepActionJSON {
    public static func validatedWakeEpochMs(_ json: String) throws -> Int? {
        var wire = WireObject(json)
        return try wire.validatedWakeEpochMs()
    }
}

private enum StageError: Error { case invalid }

/// A single value token from the strict scanner. Only numbers can begin with a digit or minus.
private struct StageNumber {
    private let token: String

    init(_ bytes: ArraySlice<UInt8>) throws {
        guard let first = bytes.first, first == 45 || (48...57).contains(first) else { throw StageError.invalid }
        token = String(decoding: bytes, as: UTF8.self)
    }

    func minutes() throws -> Double {
        let significand = token.prefix { $0 != "e" && $0 != "E" }
        if token.first == "-", significand.contains(where: { ("1"..."9").contains($0) }) {
            throw StageError.invalid
        }
        guard let amount = Double(token), amount.isFinite, amount >= 0 else {
            throw StageError.invalid
        }
        return amount
    }

    func second() -> Int? {
        if let integral = Int(token) { return integral }
        let parts = token.split(maxSplits: 1, whereSeparator: { $0 == "e" || $0 == "E" })
        let significand = parts[0]
        let digits = significand.filter { $0 != "." && $0 != "-" }
        guard let first = digits.firstIndex(where: { $0 != "0" }),
              let last = digits.lastIndex(where: { $0 != "0" }) else { return 0 }
        guard significand.first != "-" else { return nil } // timeline seconds are nonnegative
        let exponent = parts.count == 2 ? Int(parts[1]) : 0
        guard let exponent else { return nil }
        let fractionCount = significand.firstIndex(of: ".").map { significand.suffix(from: $0).count - 1 } ?? 0
        let trailingZeros = digits.distance(from: last, to: digits.endIndex) - 1
        // Stripping trailing zeros leaves an integer only if the remaining decimal shift is nonnegative.
        let (padding, overflow) = exponent.subtractingReportingOverflow(fractionCount - trailingZeros)
        let significant = digits[first...last]
        guard !overflow, padding >= 0, padding <= String(Int.max).count - significant.count else { return nil }
        return Int(significant + String(repeating: "0", count: padding))
    }
}

private enum StageContainer {
    typealias Fields = [String: ArraySlice<UInt8>]
    case totals(Fields)
    case entries([Fields])
}

/// Validate separators, numbers and member names before typed Foundation decoding. Keep the
/// wake token intact so rounding or exponent conversion cannot confirm a different input.
private struct WireObject {
    private let bytes: [UInt8]
    private var index = 0
    private let invalid = SleepNightOverrides.ActionError.invalidArguments

    init(_ json: String) { bytes = Array(json.utf8) }
    private var next: UInt8? { index < bytes.count ? bytes[index] : nil }

    private mutating func take(_ ascii: Unicode.Scalar) -> Bool {
        guard next == UInt8(ascii: ascii) else { return false }
        index += 1
        return true
    }

    private mutating func whitespace() {
        while let b = next, b == 32 || b == 9 || b == 10 || b == 13 { index += 1 }
    }

    private mutating func hexCodeUnit() throws -> UInt16 {
        var unit: UInt16 = 0
        for _ in 0..<4 {
            guard let b = next else { throw invalid }
            let digit: UInt8
            switch b {
            case 48...57: digit = b - 48
            case 65...70: digit = b - 65 + 10
            case 97...102: digit = b - 97 + 10
            default: throw invalid
            }
            unit = (unit << 4) | UInt16(digit)
            index += 1
        }
        return unit
    }

    private mutating func string() throws -> Range<Int> {
        let start = index
        guard take("\"") else { throw invalid }
        while let b = next {
            index += 1
            if b == 0x22 { return start..<index }
            guard b >= 0x20 else { throw invalid }
            if b == 0x5c {
                guard let escape = next else { throw invalid }
                index += 1
                switch escape {
                case 0x22, 0x5c, 0x2f, 0x62, 0x66, 0x6e, 0x72, 0x74: break
                case 0x75:
                    let unit = try hexCodeUnit()
                    if (0xD800...0xDBFF).contains(unit) {
                        guard take("\\"), take("u"), (0xDC00...0xDFFF).contains(try hexCodeUnit()) else { throw invalid }
                    } else if (0xDC00...0xDFFF).contains(unit) {
                        throw invalid
                    }
                default: throw invalid
                }
            }
        }
        throw invalid
    }

    private mutating func digits() throws {
        let start = index
        while let b = next, (48...57).contains(b) { index += 1 }
        guard index > start else { throw invalid }
    }

    private mutating func number() throws {
        _ = take("-")
        if !take("0") { try digits() }
        if take(".") { try digits() }
        if take("E") || take("e") {
            if !take("+") { _ = take("-") }
            try digits()
        }
    }

    private mutating func value(depth: Int) throws {
        guard depth <= 128, let b = next else { throw invalid }
        switch b {
        case UInt8(ascii: "{"): try object(depth: depth)
        case UInt8(ascii: "["):
            index += 1
            whitespace()
            if take("]") { return }
            repeat {
                whitespace()
                try value(depth: depth + 1)
                whitespace()
            } while take(",")
            guard take("]") else { throw invalid }
        case UInt8(ascii: "\""): _ = try string()
        case 45, 48...57: try number()
        case 116, 102, 110:
            let word = b == 116 ? "true" : (b == 102 ? "false" : "null")
            guard bytes[index...].starts(with: word.utf8) else { throw invalid }
            index += word.utf8.count
        default: throw invalid
        }
    }

    private mutating func object(depth: Int, field: (Data, ArraySlice<UInt8>) throws -> Void = { _, _ in }) throws {
        guard take("{") else { throw invalid }
        whitespace()
        if take("}") { return }
        var names = Set<Data>()
        repeat {
            whitespace()
            let literal = try string()
            let keyBytes = bytes[literal].dropFirst().dropLast()
            let key: Data
            if keyBytes.contains(0x5c) {
                let decoded = try JSONDecoder().decode(String.self, from: Data(bytes[literal]))
                key = Data(decoded.utf8)
            } else {
                key = Data(keyBytes)
            }
            guard names.insert(key).inserted else { throw invalid }
            whitespace()
            guard take(":") else { throw invalid }
            whitespace()
            let start = index
            try value(depth: depth + 1)
            try field(key, bytes[start..<index])
            whitespace()
        } while take(",")
        guard take("}") else { throw invalid }
    }

    mutating func validatedWakeEpochMs() throws -> Int? {
        whitespace()
        var wake: Int?
        try object(depth: 0) { key, token in
            guard key.elementsEqual("endEpochMs".utf8) else { return }
            guard let first = token.first, (49...57).contains(first), token.allSatisfy({ (48...57).contains($0) }),
                  let end = Int(String(decoding: token, as: UTF8.self)), (1...253402300799999).contains(end)
            else { throw SleepNightOverrides.ActionError.invalidArguments }
            wake = end
        }
        whitespace()
        guard next == nil else { throw invalid }
        return wake
    }

    private mutating func stageFields(depth: Int) throws -> StageContainer.Fields {
        var fields = StageContainer.Fields()
        try object(depth: depth) { key, token in fields[String(decoding: key, as: UTF8.self)] = token }
        return fields
    }

    mutating func stageContainer() throws -> StageContainer {
        whitespace()
        let result: StageContainer
        if take("[") {
            var entries: [StageContainer.Fields] = []
            whitespace()
            if !take("]") {
                repeat {
                    whitespace()
                    entries.append(try stageFields(depth: 1))
                    whitespace()
                } while take(",")
                guard take("]") else { throw invalid }
            }
            result = .entries(entries)
        } else {
            result = .totals(try stageFields(depth: 0))
        }
        whitespace()
        guard next == nil else { throw invalid }
        return result
    }
}
