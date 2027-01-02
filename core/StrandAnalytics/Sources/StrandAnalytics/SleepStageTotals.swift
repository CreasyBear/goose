import Foundation

/// Decode a sleep session's `stagesJSON` (either the on-device segment array `[{start,end,stage}]` or
/// the imported minute dict `{light,deep,rem,awake}`) into stage MINUTE totals, and aggregate a night's
/// blocks into the sleep-derived daily fields. Pure + deterministic, so the daily-aggregate recompute
/// that honors a user's wake-time edit can run off the stored (reshaped) stages — no raw streams needed.
public enum SleepStageTotals {

    public struct Minutes: Equatable {
        public var awake: Double, light: Double, deep: Double, rem: Double
        /// Binary unstaged sleep minutes (e.g. `"asleep"` from two-class nap staging).
        /// Counted in `asleep` and `inBed` without fabricating Light/Deep/REM.
        package var unstagedAsleep: Double
        /// Unscored / abstained minutes (`"unscored"` / `"unknown"`). NEVER counted as wake or asleep.
        public var unscored: Double
        public var asleep: Double { light + deep + rem + unstagedAsleep }
        public var inBed: Double { asleep + awake }
        public init(awake: Double = 0, light: Double = 0, deep: Double = 0, rem: Double = 0,
                    unstagedAsleep: Double = 0, unscored: Double = 0) {
            self.awake = awake; self.light = light; self.deep = deep; self.rem = rem
            self.unstagedAsleep = unstagedAsleep; self.unscored = unscored
        }
    }

    /// Stage minutes for one session's `stagesJSON`, or nil if it decodes to nothing usable. The on-device
    /// stager calls awake "wake"; the importer "awake" — both map to `awake`. Binary nap segments `"asleep"`
    /// credit `unstagedAsleep` without fabricating Light/Deep/REM. `"unscored"` is tracked separately and
    /// never counted as wake or asleep.
    public static func minutes(fromStagesJSON json: String?) -> Minutes? {
        guard let json, let data = json.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) else { return nil }
        if let arr = obj as? [[String: Any]] {                 // segment array (computed)
            var m = Minutes()
            for seg in arr {
                guard let name = seg["stage"] as? String else { continue }
                let mins: Double
                if let s = (seg["start"] as? NSNumber)?.intValue, let e = (seg["end"] as? NSNumber)?.intValue {
                    mins = Double(max(0, e - s)) / 60.0
                } else {
                    mins = max(0, (seg["min"] as? NSNumber)?.doubleValue ?? 0)   // `{stage, min}`: Android's imports
                }
                switch name {
                case "wake", "awake": m.awake += mins
                case "light": m.light += mins
                case "deep": m.deep += mins
                case "rem": m.rem += mins
                case "asleep": m.unstagedAsleep += mins
                case "unscored", "unknown", "none": m.unscored += mins
                default: continue
                }
            }
            return m.inBed > 0 || m.unscored > 0 ? m : nil
        }
        if let dict = obj as? [String: Any] {                  // minute dict (imported)
            func v(_ k: String) -> Double { (dict[k] as? NSNumber)?.doubleValue ?? 0 }
            let m = Minutes(awake: v("awake"), light: v("light"), deep: v("deep"), rem: v("rem"),
                            unstagedAsleep: v("asleep"), unscored: v("unscored"))
            return m.inBed > 0 || m.unscored > 0 ? m : nil
        }
        return nil
    }

    /// #259: return `stagesJSON` with its `[{start,end,stage}]` segments trimmed to begin no earlier than
    /// `onsetSec` — segments fully before the onset are dropped, one straddling it is cut to `[onsetSec, end]`.
    /// Only the computed segment-array shape carries the timestamps a trim needs, so the `{stage:min}` /
    /// dict (imported) shape and any unparseable JSON are returned UNCHANGED. A no-op when every segment
    /// already starts at/after the onset (the common, already-consistent case). The result is re-parsed by
    /// `minutes` / `dailyAggregate` on the SAME platform, so only the decoded minute totals need
    /// cross-platform parity, not the exact string. Mirrors Kotlin `clampStagesToOnset`.
    package static func clampStagesToOnset(_ stagesJSON: String?, onsetSec: Int) -> String? {
        guard let stagesJSON, let data = stagesJSON.data(using: .utf8),
              let arr = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]] else {
            return stagesJSON   // dict/imported shape or unparseable → unchanged
        }
        var out: [[String: Any]] = []
        for seg in arr {
            // Shape check is start+end only (matches Kotlin): a {stage:min} entry has neither → bail
            // unchanged. A malformed segment missing only `stage` defaults to "" (minutes() ignores it),
            // exactly as the Kotlin twin's `optString("stage", "")` does.
            guard let rawS = (seg["start"] as? NSNumber)?.intValue,
                  let e = (seg["end"] as? NSNumber)?.intValue else { return stagesJSON }
            let name = seg["stage"] as? String ?? ""
            let s = max(rawS, onsetSec)
            guard e > s else { continue }                                        // fully before the onset → drop
            out.append(["start": s, "end": e, "stage": name])
        }
        guard let outData = try? JSONSerialization.data(withJSONObject: out),
              let str = String(data: outData, encoding: .utf8) else { return stagesJSON }
        return str
    }

    /// The sleep-derived daily fields for a night made of these blocks' `stagesJSON`, or nil if none
    /// decode. `efficiency` is asleep / in-bed (TST / Σ stage minutes) in [0,1]. For the segment stages
    /// noop stores (which TILE the window, last segment clamped to the wake), Σ stage minutes equals the
    /// clock span, so this coincides with `AnalyticsEngine.analyzeDay`'s TST/(end−start); it is not the
    /// literal same expression, and would diverge only for malformed non-tiling stages.
    public struct DailySleep: Equatable {
        public let totalSleepMin: Double, efficiency: Double
        public let deepMin: Double, remMin: Double, lightMin: Double
    }

    static func dailyAggregate(_ stagesJSONs: [String?]) -> DailySleep? {
        dailyAggregate(stagesJSONs, interFragmentAwakeSeconds: 0)
    }

    /// As `dailyAggregate(_:)`, but folds the OUT-OF-BED time between bridged main-night fragments into the
    /// night's AWAKE total (and therefore its in-bed denominator). #777/#705 regression fix: when a main
    /// sleep is bridged from two fragments split by a 20-min wake gap, that gap is real time the user was
    /// awake/out of bed - it must show as ~20 min awake, not vanish. The fragments' own stages tile only
    /// their individual `[start,end)` spans, so the inter-fragment gap is in NO fragment; the caller computes
    /// it once (sum of gaps between consecutive fragments' effective ends and onsets) and passes it here so
    /// both the analytics rollup and the edit/recompute seam apply ONE consistent definition: gap → awake →
    /// in-bed. `interFragmentAwakeSeconds` ≤ 0 reproduces the legacy sum-of-stages behaviour. (#777/#705)
    static func dailyAggregate(_ stagesJSONs: [String?],
                                      interFragmentAwakeSeconds: Double) -> DailySleep? {
        var total = Minutes()
        var any = false
        for j in stagesJSONs {
            if let m = minutes(fromStagesJSON: j) {
                total.awake += m.awake; total.light += m.light
                total.deep += m.deep; total.rem += m.rem
                total.unstagedAsleep += m.unstagedAsleep
                total.unscored += m.unscored
                any = true
            }
        }
        if interFragmentAwakeSeconds > 0 { total.awake += interFragmentAwakeSeconds / 60.0 }
        guard any, total.inBed > 0 else { return nil }
        return DailySleep(totalSleepMin: total.asleep, efficiency: total.asleep / total.inBed,
                          deepMin: total.deep, remMin: total.rem, lightMin: total.light)
    }

    /// The OUT-OF-BED time (seconds) BETWEEN consecutive bridged sleep fragments - the inter-fragment wake
    /// gaps the #561 gap-bridge spans but no fragment's own `[start,end)` covers. Each fragment is one
    /// `(start,end)` span; sorted by start, the gap after fragment i is `max(0, start[i+1] - end[i])`. Sums
    /// only positive gaps (overlapping/abutting fragments contribute 0). This is the single shared definition
    /// of "awake between fragments" both `analyzeDay` and the edit/recompute seam fold into AWAKE, so the two
    /// paths agree (no seam double-count). Pure + deterministic. (#777/#705)
    /// `unread` is where the strap read nothing (`SleepEpochConfidence.unread(in:hr:gravity:)`). That time is not known, so it is
    /// not awake.
    static func interFragmentAwakeSeconds(_ spans: [(start: Int, end: Int)], unread: [Range<Int>] = []) -> Double {
        let sorted = spans.sorted { $0.start < $1.start }
        guard var through = sorted.first?.end else { return 0 }
        var awake = 0
        for span in sorted.dropFirst() {
            if span.start > through {
                awake += span.start - through
                awake -= unread.reduce(0) { $0 + max(0, min($1.upperBound, span.start) - max($1.lowerBound, through)) }
            }
            through = max(through, span.end)
        }
        return Double(awake)
    }

    // MARK: - Canonical main-night selection (#525 / #547 — learned-timing scored pick)

    /// Broad overnight band used ONLY for the cold-start alignment bonus (NOT a gate). A block whose
    /// midpoint lands near this band's center earns the timing credit when we have no learned habitual
    /// midsleep yet. The band is [`overnightStartHour`, `overnightEndHour`) local, reconciled with the
    /// detector's `SleepStager.isOvernightOnset` window [20:00, 11:00) so the selector and detector agree
    /// (this removes the old [10:00, 11:00) off-by-one where the detector kept a ~10:30 onset as "night"
    /// but the selector demoted it to a nap). (#547)
    static let overnightStartHour = 20
    /// Local hour (exclusive) that closes the cold-start overnight band. Now 11 (was 10) to match the
    /// detector's [20:00, 11:00) onset window. A block onset in [`overnightEndHour`, `overnightStartHour`)
    /// is daytime; everything else is overnight.
    static let overnightEndHour = 11

    /// Seconds in a day, for circular time-of-day math.
    static let secondsPerDay = 86_400

    /// The fixed alignment credit (in MINUTES) added to a block's asleep minutes when its midpoint sits
    /// right on the user's habitual midsleep (or, cold-start, the overnight band center). This is a BONUS,
    /// not an infinite gate: a long enough off-timing block can still out-score a short well-timed one, so
    /// a genuine 7h daytime sleep beats a 1.5h overnight fragment, while a normal 4h night beats a longer
    /// daytime nap. ~90 min is one sleep-cycle's worth of credit. (#547)
    static let alignmentBonusMin: Double = 90.0

    /// Full alignment bonus is paid when the block midpoint is within this many seconds (circular) of the
    /// habitual midsleep; the bonus then decays LINEARLY to 0 at `alignmentZeroSec`. ±2h full, →0 by ±5h.
    static let alignmentFullWindowSec = 2 * 3_600
    /// Circular distance (seconds) at/after which the alignment bonus is 0.
    static let alignmentZeroSec = 5 * 3_600

    /// Adjacent sleep runs separated by a wake gap shorter than this are bridged into one block for
    /// selection, so a biphasic / briefly-interrupted main sleep is scored as a single night rather than
    /// two fragments. Matches the sleep-staging research's <60 min "same sleep period" threshold. The
    /// detector already bridges sparse-gravity gaps up to 90 min (`SleepStager.sparseBridgeGapMin`); this
    /// is the selector-side backstop for blocks that reach the selector still split. (#547)
    static let gapBridgeMaxMin = 60

    /// Wider wake-gap bridge (minutes) applied ONLY to an overnight night-tail fragment, so a single
    /// overnight sleep broken by a real but longer mid-night wake (at/over `gapBridgeMaxMin`, under this) is
    /// not over-fragmented into a NAP + a main sleep, the #861 report ("night sleeps are split into naps and
    /// sleep"). This mirrors the detector's own `SleepStager.nightContinuationGapMin` (90 min), the same
    /// "this is the night's tail, not an isolated nap" threshold the detection spine already trusts. It is
    /// applied (in `mainNightGroupIndices`) ONLY when the later fragment's onset is still in the overnight
    /// band (`isOvernightOnset`), so a genuine daytime nap (which is hours away AND begins in daytime)
    /// can never be folded into the night. Below `gapBridgeMaxMin` the unconditional bridge is unchanged
    /// (so `bridgeAdjacent` and its golden tests stay byte-identical). (#861)
    package static let nightTailBridgeMaxMin = 90

    /// One candidate block for main-night selection. The `start` is the EFFECTIVE onset (a user wake/
    /// bed edit moves `end`, never the detected onset key), and `tzOffsetSeconds` turns it local so the
    /// timing test reads the user's clock, not UTC.
    public struct NightBlock: Equatable, Sendable {
        public let start: Int, end: Int
        public init(start: Int, end: Int) { self.start = start; self.end = end }
        public var durationS: Int { end - start }
        var midpointSec: Int { start + (end - start) / 2 }
    }

    // MARK: - Selection reason (explainability — WHY this block is the main night) (spec 2026-06-20)

    /// Why the selector chose the block it did, derived from the EXACT signals the score used, so the UI
    /// can explain the pick in plain English without re-deriving anything. Identical cases + identical
    /// ordering as the Kotlin `MainNightReason` (cross-platform parity is mandatory). (spec 2026-06-20)
    package enum MainNightReason: String, Equatable {
        /// The day has a single sleep block, so there is nothing to choose between.
        case onlyBlock
        /// The chosen block is the longest by asleep duration and there is no meaningful timing credit
        /// behind the pick (cold-start with no learned habitual, or the longest block is outside the
        /// alignment-bonus window). Duration alone decided it.
        case longest
        /// The chosen block is the longest by asleep duration AND it earned a meaningful alignment bonus
        /// (a learned habitual midsleep exists and the block's midpoint sits inside the bonus window).
        /// Duration would have picked it anyway, and the timing agrees.
        case longestNearUsual
        /// The chosen block is NOT the longest by asleep duration; the alignment bonus (not raw duration)
        /// is what flipped the pick away from the longest block toward this one.
        case alignedToUsual
    }

    /// A block is treated as having a MEANINGFUL alignment bonus when it earns ANY positive credit, i.e.
    /// its midpoint sits inside the bonus window (circular distance < `alignmentZeroSec`). Outside the
    /// window the bonus is exactly 0 and contributes nothing to the pick. Tiny epsilon so floating-point
    /// noise at the window edge can't be mistaken for credit. Identical cross-platform. (spec 2026-06-20)
    static let meaningfulBonusEpsilon: Double = 1e-9

    /// The result of main-night selection enriched with the explainability fields the UI renders: the
    /// chosen block's index, the reason it won, and the chosen block's ASLEEP duration so the copy can
    /// fill {DUR} (Xh Ym) without re-decoding. `asleepSeconds`/`asleepMinutes` are the SAME duration the
    /// score used for that block (clock span for the `NightBlock` overload; decoded asleep minutes for the
    /// stages overload). Mirrors the Kotlin `MainNightSelection`. (spec 2026-06-20)
    struct MainNightSelection: Equatable {
        let index: Int
        let reason: MainNightReason
        /// The chosen block's asleep duration in SECONDS (the figure the score ranked on).
        let asleepSeconds: Int
        init(index: Int, reason: MainNightReason, asleepSeconds: Int) {
            self.index = index; self.reason = reason; self.asleepSeconds = asleepSeconds
        }
        /// The chosen block's asleep duration in MINUTES, for copy that fills {DUR} as Xh Ym.
        var asleepMinutes: Double { Double(asleepSeconds) / 60.0 }
    }

    /// True when a block's onset falls in the cold-start overnight band (≥ `overnightStartHour` or
    /// < `overnightEndHour`, local). Retained for callers/tests that still ask the binary question, but
    /// the scored selector no longer GATES on it — it only feeds the cold-start alignment bonus.
    /// Mirrors `SleepStager.isOvernightOnset`. `offsetSec` is seconds EAST of UTC. (#525 / #547)
    static func isOvernightOnset(_ ts: Int, offsetSec: Int) -> Bool {
        let local = ts + offsetSec
        let secOfDay = ((local % secondsPerDay) + secondsPerDay) % secondsPerDay
        let hour = secOfDay / 3_600
        return hour >= overnightStartHour || hour < overnightEndHour
    }

    /// Local time-of-day, in seconds [0, 86400), of a unix timestamp shifted east by `offsetSec`.
    static func localSecOfDay(_ ts: Int, offsetSec: Int) -> Int {
        let local = ts + offsetSec
        return ((local % secondsPerDay) + secondsPerDay) % secondsPerDay
    }

    /// Smallest circular distance (seconds, 0...43200) between two times-of-day, so 23:30 and 00:30 are
    /// 3600s apart, not 82800. Both inputs are seconds-of-day in [0, 86400).
    static func circularDistanceSec(_ a: Int, _ b: Int) -> Int {
        let raw = abs(a - b) % secondsPerDay
        return min(raw, secondsPerDay - raw)
    }

    /// The cold-start anchor: the CENTER of the overnight band [overnightStartHour, overnightEndHour),
    /// as a time-of-day in seconds. With the band wrapping midnight (20:00 → 11:00 = 15h wide) the center
    /// is 03:30 local. Used as the habitual-midsleep stand-in before enough history exists. (#547)
    static var coldStartAnchorSec: Int {
        let startSec = overnightStartHour * 3_600
        let span = ((overnightEndHour - overnightStartHour) * 3_600 + secondsPerDay) % secondsPerDay // wrap
        return (startSec + span / 2) % secondsPerDay
    }

    /// The alignment bonus (MINUTES) a block earns for sitting near the target midsleep. Full
    /// `alignmentBonusMin` within `alignmentFullWindowSec`, decaying linearly to 0 by `alignmentZeroSec`.
    /// `blockMidSec` and `targetMidSec` are local times-of-day in seconds. (#547)
    static func alignmentBonusMinutes(blockMidSec: Int, targetMidSec: Int) -> Double {
        let d = circularDistanceSec(blockMidSec, targetMidSec)
        if d <= alignmentFullWindowSec { return alignmentBonusMin }
        if d >= alignmentZeroSec { return 0 }
        let frac = Double(alignmentZeroSec - d) / Double(alignmentZeroSec - alignmentFullWindowSec)
        return alignmentBonusMin * frac
    }

    /// The target midsleep time-of-day (seconds) the scorer aligns to: the learned `habitualMidsleepSec`
    /// when supplied (a late/shift sleeper's real bedtime), else the cold-start overnight-band center.
    static func targetMidsleepSec(_ habitualMidsleepSec: Int?) -> Int {
        habitualMidsleepSec ?? coldStartAnchorSec
    }

    // MARK: - Gap-bridging (biphasic / briefly-interrupted nights → one block)

    /// Merge adjacent `NightBlock`s separated by a wake gap shorter than `gapBridgeMaxMin` into single
    /// blocks for selection, so a fragmented main sleep is scored as one night. Input order is preserved
    /// by sorting on `start` first (the selector is order-independent, but bridging must see neighbours).
    /// Pure + deterministic. (#547)
    static func bridgeAdjacent(_ blocks: [NightBlock]) -> [NightBlock] {
        guard blocks.count > 1 else { return blocks }
        let sorted = blocks.sorted { $0.start < $1.start }
        let bridgeS = gapBridgeMaxMin * 60
        var out: [NightBlock] = [sorted[0]]
        for b in sorted.dropFirst() {
            let last = out[out.count - 1]
            let gap = b.start - last.end
            if gap >= 0 && gap < bridgeS {
                out[out.count - 1] = NightBlock(start: last.start, end: max(last.end, b.end))
            } else {
                out.append(b)
            }
        }
        return out
    }

    /// One bridged night group over the whole input: the fragments (as ORIGINAL indices, ascending)
    /// plus the group's inter-fragment wake seams. Produced by `bridgedNightGroups` for the consumers
    /// that must present a briefly-interrupted night as ONE night — the Health write-back and the
    /// sleep screens — so they group exactly as the day totals do and can fold each seam in as an
    /// explicit `wake` segment. (#364)
    public struct BridgedNightGroup: Equatable {
        public let indices: [Int]
        public let gaps: [GapSpan]
        /// One inter-fragment seam: (previous bridged end, next fragment start), end > start always.
        public struct GapSpan: Equatable {
            public let start: Int, end: Int
            public init(start: Int, end: Int) { self.start = start; self.end = end }
        }
        public init(indices: [Int], gaps: [GapSpan]) { self.indices = indices; self.gaps = gaps }
    }

    /// EVERY bridged group over `blocks` — the same two-tier bridge `mainNightGroupIndices` applies
    /// (#561 short-wake, plus the #861 overnight night-tail widening), WITHOUT the winner pick. A
    /// negative gap (a block starting inside the previous span) does not bridge — pinned legacy
    /// semantics, `gap >= 0` — and never fabricates a seam. Groups ordered by start; pure and
    /// deterministic; Kotlin twin `bridgedNightGroups`. (#364)
    public static func bridgedNightGroups(_ blocks: [NightBlock], offsetSec: Int) -> [BridgedNightGroup] {
        guard !blocks.isEmpty else { return [] }
        // Sort indices by onset so bridging sees neighbours, exactly as `bridgeAdjacent` sorts the blocks.
        let order = blocks.indices.sorted { blocks[$0].start < blocks[$1].start }
        let bridgeS = gapBridgeMaxMin * 60
        let nightTailBridgeS = nightTailBridgeMaxMin * 60
        // Build the bridged spans AND the original indices that compose each one, in one pass over `order`.
        var bridged: [NightBlock] = []
        var groups: [[Int]] = []
        var gaps: [[BridgedNightGroup.GapSpan]] = []
        for idx in order {
            let b = blocks[idx]
            if let last = bridged.last {
                let gap = b.start - last.end
                // Unconditional short-wake bridge (< gapBridgeMaxMin), byte-identical to `bridgeAdjacent`.
                // Then a WIDER bridge for a true overnight night-tail (#861): a gap in
                // [gapBridgeMaxMin, nightTailBridgeMaxMin) folds the fragment in ONLY when its onset is
                // still in the overnight band: a real mid-night wake, not an isolated daytime nap. This
                // stops one overnight sleep being split into a nap + a main sleep, while a daytime nap
                // (daytime onset, or a gap at/over nightTailBridgeMaxMin) still stands as its own block.
                let bridges = gap >= 0
                    && (gap < bridgeS
                        || (gap < nightTailBridgeS && isOvernightOnset(b.start, offsetSec: offsetSec)))
                if bridges {
                    if gap > 0 {
                        gaps[gaps.count - 1].append(.init(start: last.end, end: b.start))
                    }
                    bridged[bridged.count - 1] = NightBlock(start: last.start, end: max(last.end, b.end))
                    groups[groups.count - 1].append(idx)
                    continue
                }
            }
            bridged.append(b)
            groups.append([idx])
            gaps.append([])
        }
        return zip(groups, gaps).map { BridgedNightGroup(indices: $0.sorted(), gaps: $1) }
    }

    /// The indices (into the ORIGINAL `blocks`) of the MAIN-NIGHT GROUP: the main night plus any adjacent
    /// fragments bridged into it. A biphasic / briefly-interrupted main sleep that reaches the selector still
    /// split into two blocks (a wake gap shorter than `gapBridgeMaxMin` between them) is scored as ONE night
    /// rather than two competing fragments, then the winning bridged group's fragments are ALL returned so the
    /// caller can SUM their stages for the day's headline figure. (#561)
    ///
    /// Pipeline:
    ///   1. `bridgedNightGroups` merges blocks whose gap is in `[0, gapBridgeMaxMin*60)` (or the #861
    ///      night-tail window) into bridged groups, in `start` order.
    ///   2. `mainNightIndex` scores the BRIDGED spans (so a two-fragment night's combined span out-scores a
    ///      lone nap) and picks the winning bridged group.
    ///   3. The original indices of that winning group are returned, ascending.
    ///
    /// Returns nil only for an empty list. A day with no bridgeable gap collapses to the single-block group the
    /// bare `mainNightIndex` would pick — byte-identical to the old behaviour for the common case. Pure +
    /// deterministic; shares the `bridgedNightGroups` pass + `mainNightIndex` so the bridged pick stays
    /// cross-platform stable. (#561)
    package struct NightCandidate { package let id: String; let block: NightBlock; package let edited: Bool; package init(id: String, block: NightBlock, edited: Bool) { self.id = id; self.block = block; self.edited = edited } }

    /// Canonical main-night selection over bridged or staged `NightCandidate` values with distinct IDs,
    /// returning both the winning ID and the `MainNightReason` from one shared scoring and tie-break rule.
    package static func mainNightIndex(_ candidates: [NightCandidate], offsetSec: Int, habitualMidsleepSec: Int? = nil) -> (id: String, reason: MainNightReason)? {
        guard !candidates.isEmpty else { return nil }
        precondition(Set(candidates.map(\.id)).count == candidates.count, "NightCandidate IDs must be distinct")
        let target = targetMidsleepSec(habitualMidsleepSec)
        func score(_ b: NightBlock) -> Double {
            let asleepMin = Double(b.durationS) / 60.0
            let midSec = localSecOfDay(b.midpointSec, offsetSec: offsetSec)
            return asleepMin + alignmentBonusMinutes(blockMidSec: midSec, targetMidSec: target)
        }
        var bestIdx = 0
        for i in 1..<candidates.count {
            let cand = candidates[i], best = candidates[bestIdx]
            let cs = score(cand.block), bs = score(best.block)
            let candWins: Bool
            if cs != bs {
                candWins = cs > bs
            } else if cand.block.start != best.block.start {
                candWins = cand.block.start < best.block.start
            } else if cand.edited != best.edited {
                candWins = cand.edited
            } else {
                candWins = false
            }
            if candWins { bestIdx = i }
        }
        let chosen = candidates[bestIdx]
        let asleepSecs = candidates.map(\.block.durationS)
        let onsets = candidates.map(\.block.start)
        let reason = mainNightReason(
            chosenAsleepSec: chosen.block.durationS,
            chosenOnset: chosen.block.start,
            chosenMidLocalSec: localSecOfDay(chosen.block.midpointSec, offsetSec: offsetSec),
            blockCount: candidates.count,
            longestAsleepSec: asleepSecs.max() ?? chosen.block.durationS,
            longestOnset: durationOnlyWinnerOnset(asleepSecs: asleepSecs, onsets: onsets),
            chosenIsDurationWinnerOnset: chosen.block.start,
            habitualMidsleepSec: habitualMidsleepSec
        )
        return (id: chosen.id, reason: reason)
    }

    /// Bridge adjacent `NightCandidate`s and pick the winning bridged group through `mainNightIndex(_:offsetSec:habitualMidsleepSec:)`.
    package static func mainNightGroupCandidates(_ candidates: [NightCandidate], offsetSec: Int,
                                                 habitualMidsleepSec: Int? = nil) -> (indices: [Int], id: String, reason: MainNightReason)? {
        guard !candidates.isEmpty else { return nil }
        let blocks = candidates.map(\.block)
        let all = bridgedNightGroups(blocks, offsetSec: offsetSec)
        let bridgedCandidates = all.enumerated().map { idx, g -> NightCandidate in
            let span = NightBlock(
                start: g.indices.map { blocks[$0].start }.min() ?? 0,
                end: g.indices.map { blocks[$0].end }.max() ?? 0
            )
            let anyEdited = g.indices.contains { candidates[$0].edited }
            let groupId = "\(idx):\(g.indices.first.map { candidates[$0].id } ?? String(idx))"
            return NightCandidate(id: groupId, block: span, edited: anyEdited)
        }
        guard let selected = mainNightIndex(bridgedCandidates, offsetSec: offsetSec,
                                            habitualMidsleepSec: habitualMidsleepSec),
              let winnerPrefix = selected.id.split(separator: ":", maxSplits: 1).first,
              let winnerGroupIdx = Int(winnerPrefix),
              all.indices.contains(winnerGroupIdx) else {
            return nil
        }
        let winningIndices = all[winnerGroupIdx].indices
        let leadId = winningIndices.first.map { candidates[$0].id } ?? selected.id
        return (indices: winningIndices, id: leadId, reason: selected.reason)
    }

    package static func mainNightGroupIndices(_ blocks: [NightBlock], offsetSec: Int,
                                             habitualMidsleepSec: Int? = nil) -> [Int]? {
        let candidates = blocks.enumerated().map { idx, block in
            NightCandidate(id: String(idx), block: block, edited: false)
        }
        return mainNightGroupCandidates(candidates, offsetSec: offsetSec,
                                        habitualMidsleepSec: habitualMidsleepSec)?.indices
    }

    /// Forwarding compatibility adapter projecting the selected `NightCandidate` ID back to the original index.
    package static func mainNightIndex(_ blocks: [NightBlock], offsetSec: Int,
                                      habitualMidsleepSec: Int? = nil) -> Int? {
        let candidates = blocks.enumerated().map { idx, block in
            NightCandidate(id: String(idx), block: block, edited: false)
        }
        guard let selected = mainNightIndex(candidates, offsetSec: offsetSec,
                                            habitualMidsleepSec: habitualMidsleepSec) else {
            return nil
        }
        return Int(selected.id)
    }

    static func mainNightSelection(_ blocks: [NightBlock], offsetSec: Int,
                                          habitualMidsleepSec: Int? = nil) -> MainNightSelection? {
        let candidates = blocks.enumerated().map { idx, block in
            NightCandidate(id: String(idx), block: block, edited: false)
        }
        guard let selected = mainNightIndex(candidates, offsetSec: offsetSec,
                                            habitualMidsleepSec: habitualMidsleepSec),
              let idx = Int(selected.id),
              blocks.indices.contains(idx) else {
            return nil
        }
        return MainNightSelection(index: idx, reason: selected.reason, asleepSeconds: blocks[idx].durationS)
    }

    /// The onset of the DURATION-ONLY winner among parallel `asleepSecs`/`onsets` arrays: the block with
    /// the greatest asleep figure, ties broken toward the EARLIER onset — the same tie-break the score
    /// uses, so "would duration alone have picked this same block?" is decided identically on both
    /// platforms. Returns the first onset when empty (callers never pass empty). (spec 2026-06-20)
    static func durationOnlyWinnerOnset(asleepSecs: [Int], onsets: [Int]) -> Int {
        guard !asleepSecs.isEmpty else { return 0 }
        var bestIdx = 0
        for i in 1..<asleepSecs.count {
            let candDur = asleepSecs[i], bestDur = asleepSecs[bestIdx]
            let candWins: Bool
            if candDur != bestDur {
                candWins = candDur > bestDur
            } else {
                candWins = onsets[i] < onsets[bestIdx]
            }
            if candWins { bestIdx = i }
        }
        return onsets[bestIdx]
    }

    /// Decide the `MainNightReason` from the chosen block + the duration-only winner, using ONLY signals
    /// the score already computed. Pure so it is unit-tested directly and shared byte-for-byte with Kotlin.
    /// `chosenIsDurationWinnerOnset` is the chosen block's onset; the chosen block IS the duration-only
    /// winner iff (its asleep == the longest asleep) AND (its onset == the duration-only winner's onset) —
    /// matching the longest figure and the earlier-onset tie-break the duration-only ranking uses.
    /// (spec 2026-06-20)
    static func mainNightReason(chosenAsleepSec: Int, chosenOnset: Int, chosenMidLocalSec: Int,
                                blockCount: Int, longestAsleepSec: Int, longestOnset: Int,
                                chosenIsDurationWinnerOnset: Int, habitualMidsleepSec: Int?) -> MainNightReason {
        if blockCount <= 1 { return .onlyBlock }
        let chosenIsLongest = (chosenAsleepSec == longestAsleepSec)
            && (chosenIsDurationWinnerOnset == longestOnset)
        if !chosenIsLongest {
            // Duration alone would NOT have picked this block; the alignment bonus flipped the pick.
            return .alignedToUsual
        }
        // The chosen block is the longest. It is "near usual" only when a learned habitual exists AND the
        // block earns a meaningful (positive) alignment bonus — cold-start (nil habitual) is plain longest.
        if let habitual = habitualMidsleepSec {
            let bonus = alignmentBonusMinutes(blockMidSec: chosenMidLocalSec, targetMidSec: habitual)
            if bonus > meaningfulBonusEpsilon { return .longestNearUsual }
        }
        return .longest
    }

    /// The night's daily sleep aggregate, substituting any USER-EDITED block for its detected twin
    /// before summing, then UNIONING in any user-added block that has no detected twin. `detected` is
    /// the auto-detected blocks (their stable startTs + stages); `edited` maps a block's startTs → its
    /// hand-corrected (reshaped) stages — a wake-time edit never moves startTs, so the edited block
    /// lands exactly on its detected twin. `manual` is user-added blocks (e.g. a hand-logged nap) that
    /// the detector never found; each is keyed by its own stable startTs and FOLDED IN so its minutes
    /// count toward the day's totals (a detector-found nap already folds via `detected`). De-duped by
    /// startTs so a block already represented in `detected` (or substituted via `edited`) is never
    /// double-counted. Returns the aggregate plus whether an edit OR a manual block actually contributed
    /// (so the caller only overrides the day when it did), or nil when nothing decodes. This is the
    /// integration seam between the edit and the daily recompute — kept pure so it's unit-tested with
    /// synthetic data, no store or stager needed. (#518 / #508)
    package static func dailyAggregateHonoringEdits(
        detected: [(startTs: Int, stagesJSON: String?)],
        edited: [Int: String?],
        manual: [(startTs: Int, stagesJSON: String?)] = [],
        // The block's effective onset (a wake/bed edit moves end, not the detected start key) plus the
        // device's UTC offset, so the MAIN-NIGHT pick reads the user's local clock. When a caller can't
        // supply onsets, leave nil and the legacy SUM-of-all-blocks behaviour is preserved (no regression
        // for older callers); the day rollup passes them so the daily total matches the Sleep tab. (#525)
        onsetByStart: [Int: Int]? = nil,
        offsetSec: Int = 0,
        // The learned habitual midsleep (local time-of-day seconds) so the scored pick aligns to the
        // user's real bedtime, not a fixed clock band. nil = cold-start (fall back to the overnight-band
        // bonus). Existing callers compile unchanged. (#547)
        habitualMidsleepSec: Int? = nil,
        // When each block ended, by its startTs, and the parts between two blocks in which the strap read nothing.
        endByStart: [Int: Int] = [:],
        unread: [Range<Int>] = []
    ) -> (sleep: DailySleep, editApplied: Bool)? {
        // Substitute an edited block's stages ONLY when the edit has usable (non-nil) stages — an edit
        // that reshaped to nil must fall back to the detected stages, never drop the block (which would
        // collapse the night's sleep total). `editApplied` likewise reflects a real substitution. We keep
        // each block's identity (its startTs + effective stages) so the main-night pick can run after.
        var applied = false
        // (startTs, effective stages) for every block on the day — detected (edit-substituted) then any
        // twinless manual block UNIONED in. Identity is preserved for the main-night selection.
        var blocks: [(startTs: Int, stagesJSON: String?)] = detected.map { d in
            if let stages = edited[d.startTs] ?? nil {   // flatten String?? → String?, then require non-nil
                applied = true
                return (startTs: d.startTs, stagesJSON: stages)
            }
            return (startTs: d.startTs, stagesJSON: d.stagesJSON)
        }
        // Union: a user-added block the detector never found (no detected twin) must still be on the day
        // so the main-night pick (or the legacy sum) sees it — otherwise a manually-logged nap is dropped.
        // Match on the stable startTs and add ONLY rows absent from `detected`, with usable stages.
        let detectedStarts = Set(detected.map(\.startTs))
        for m in manual where !detectedStarts.contains(m.startTs) {
            if let stages = m.stagesJSON {
                blocks.append((startTs: m.startTs, stagesJSON: stages))
                applied = true
            }
        }
        // Canonical per-day total (#525): when the caller supplies block onsets, the daily figure is the
        // MAIN NIGHT only (the longest, overnight-preferring block — the SAME block the Sleep tab shows),
        // so Intelligence / Sleep Need / the debt ledger / the card all read the same number as the Sleep
        // tab. Nap blocks stay their own session rows elsewhere; they are NOT summed into this figure.
        // No onsets supplied → the legacy sum-of-all-blocks total (older callers unchanged).
        if let onsetByStart {
            // #259: each block's stages from its EFFECTIVE onset on. An edited bedtime that could not be staged again leaves the
            // time before it in the stored stages, and the night would have more sleep than time in bed.
            let staged = blocks.map { b in clampStagesToOnset(b.stagesJSON, onsetSec: onsetByStart[b.startTs] ?? b.startTs) }
            // The night is chosen by the hours of the blocks, where the Sleep page and a pass choose it. A block without an end is as
            // long as its stages.
            let spans = zip(blocks, staged).map { b, stages in
                let onset = onsetByStart[b.startTs] ?? b.startTs, m = minutes(fromStagesJSON: stages)
                return NightBlock(start: onset, end: endByStart[b.startTs] ?? onset + Int(((m?.inBed ?? 0) + (m?.unscored ?? 0)) * 60))
            }
            if let group = mainNightGroupIndices(spans, offsetSec: offsetSec, habitualMidsleepSec: habitualMidsleepSec),
               let agg = dailyAggregate(group.map { staged[$0] }, interFragmentAwakeSeconds: interFragmentAwakeSeconds(
                   group.map { (start: spans[$0].start, end: spans[$0].end) }, unread: unread)) {
                return (agg, applied)
            }
            return nil
        }
        guard let agg = dailyAggregate(blocks.map(\.stagesJSON)) else { return nil }
        return (agg, applied)
    }

    // MARK: - Habitual midsleep (learned timing — non-circular dependency)

    /// One detected sleep block from the trailing history, for learning the user's habitual timing.
    /// `start`/`end` are unix seconds; `dayKey` groups blocks by local calendar day so the LONGEST block
    /// per day can be picked selection-independently (no chicken-and-egg with main-night selection).
    public struct HistoryBlock {
        public let start: Int, end: Int, dayKey: String
        public init(start: Int, end: Int, dayKey: String) {
            self.start = start; self.end = end; self.dayKey = dayKey
        }
        public var durationS: Int { end - start }
        var midpointSec: Int { start + (end - start) / 2 }
    }

    /// Minimum number of DAYS (with at least one block) needed before a habitual midsleep is trusted; a
    /// shorter history returns nil (cold-start → the scorer uses the overnight band). ~2 weeks of nights
    /// is the lower bound the sleep-timing literature uses for a stable midpoint. (#547)
    package static let habitualMinDays = 14

    /// The user's habitual midsleep as a LOCAL TIME-OF-DAY (seconds in [0, 86400)), or nil when there is
    /// too little history (cold-start). Computed as the CIRCULAR MEAN of the midpoint-time-of-day of the
    /// LONGEST block per local day across `history` (the mean direction of the midpoint angles — the
    /// natural circular central tendency for clock times). Longest-per-day is selection-INDEPENDENT, so
    /// this has no circular dependency on main-night selection. Circular math (mean of the angle, then
    /// back to seconds) makes 23:30 and 00:30 an hour apart, not 23h, so a near-midnight sleeper's midsleep
    /// is learned correctly. `offsetSec` turns each midpoint local; `minDays` is the cold-start floor. (#547)
    package static func habitualMidsleepSec(_ history: [HistoryBlock], offsetSec: Int,
                                           minDays: Int = habitualMinDays) -> Int? {
        habitualTimeOfDay(history, minDays: minDays) {
            localSecOfDay($0.midpointSec, offsetSec: offsetSec)
        }
    }

    /// The wearer's habitual WAKE time as a LOCAL time-of-day, by the same rule as
    /// ``habitualMidsleepSec(_:offsetSec:minDays:)`` applied to each night's END.
    ///
    /// Used to judge whether a recorded wake is so far off the wearer's pattern that the window should
    /// be doubted rather than scored (`SleepWindowSettledness`). Wake rather than midsleep because the
    /// failure being detected is specifically a truncated END: a night cut short by an unfinished
    /// offload moves the wake a long way while barely touching the onset. (#547's learner, new question.)
    package static func habitualWakeSec(_ history: [HistoryBlock], offsetSec: Int,
                                       minDays: Int = habitualMinDays) -> Int? {
        habitualTimeOfDay(history, minDays: minDays) {
            localSecOfDay($0.end, offsetSec: offsetSec)
        }
    }

    /// The shared body of both learners: pick the longest block per local day (selection-INDEPENDENT,
    /// so naps drop out and there is no chicken-and-egg with main-night selection), then take the
    /// circular mean of one time-of-day drawn from each. Factored so the two can never drift apart on
    /// the de-duplication rule or the cold-start floor. Ties within a day → earlier onset (stable).
    private static func habitualTimeOfDay(_ history: [HistoryBlock], minDays: Int,
                                          _ timeOfDay: (HistoryBlock) -> Int) -> Int? {
        guard !history.isEmpty else { return nil }
        var longestByDay: [String: HistoryBlock] = [:]
        for b in history {
            if let cur = longestByDay[b.dayKey] {
                if b.durationS > cur.durationS || (b.durationS == cur.durationS && b.start < cur.start) {
                    longestByDay[b.dayKey] = b
                }
            } else {
                longestByDay[b.dayKey] = b
            }
        }
        guard longestByDay.count >= minDays else { return nil }
        // Circular mean: convert each to an angle, take the mean direction via the unit-vector sum
        // (order-independent), map back to seconds-of-day. nil when the resultant vector is degenerate
        // (antipodal/uniform times) — falls back to cold-start.
        return circularMeanSec(longestByDay.values.map(timeOfDay))
    }

    /// Minimum mean-resultant-vector length (R = |Σ(sin,cos)| / n, in [0, 1]) for a circular mean to be
    /// meaningful. Below this the midpoint angles are antipodal/uniform: their resultant is ~0 so atan2
    /// returns an arbitrary direction that Swift and Kotlin can disagree on (a parity break in the
    /// degenerate case). Tiny and identical cross-platform so both sides reject the SAME inputs. (#547)
    static let circularMeanMinResultant = 1e-9

    /// Circular mean of times-of-day (seconds in [0, 86400)) via the mean unit vector (atan2 of summed
    /// sin/cos). Returns the mean direction as seconds-of-day in [0, 86400), or nil when the resultant
    /// vector is degenerate (empty, or antipodal/uniform so its magnitude is below
    /// `circularMeanMinResultant` and the angle is meaningless). nil makes `habitualMidsleepSec` fall
    /// back to cold-start rather than emit a meaningless (and cross-platform-divergent) anchor. Used for
    /// the habitual-midsleep anchor so near-midnight times average correctly. (#547)
    package static func circularMeanSec(_ secs: [Int]) -> Int? {
        guard !secs.isEmpty else { return nil }
        var sumSin = 0.0, sumCos = 0.0
        let k = 2.0 * Double.pi / Double(secondsPerDay)
        for s in secs {
            let a = Double(s) * k
            sumSin += sin(a); sumCos += cos(a)
        }
        // Resultant length R = |(Σsin, Σcos)| / n. Below epsilon the direction is meaningless.
        let resultant = (sumSin * sumSin + sumCos * sumCos).squareRoot() / Double(secs.count)
        guard resultant >= circularMeanMinResultant else { return nil }
        var ang = atan2(sumSin, sumCos)               // [-π, π]
        if ang < 0 { ang += 2.0 * Double.pi }         // → [0, 2π)
        let sec = Int((ang / k).rounded()) % secondsPerDay
        return (sec + secondsPerDay) % secondsPerDay
    }
}

extension SleepStageTotals.NightCandidate: Equatable, Sendable {}
