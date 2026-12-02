import WhoopProtocol

/// Historical optical contact is known only for a concordant pair of baseline channels.
public enum OpticalContact {
    case absent, present, unknown

    public init(_ sample: V18AuxSample) {
        switch (sample.opticalBaselineA, sample.opticalBaselineB) {
        case (0, 0): self = .absent
        case let (a?, b?) where a > 0 && b > 0: self = .present
        default: self = .unknown
        }
    }
}

public struct SleepEvidence {
    public private(set) var rejectedHR = Set<Int>()
    public private(set) var rejectedRR = Set<Int>()
    private var badFlag = Set<Int>()
    private var badCount = Set<Int>()
    private var noContact = Set<Int>()
    private var auxSeconds = Set<Int>()
    private var rrCounts: [Int: Int] = [:]
    private static let chunkFrameLimit = 8
    private static let chunkWordLimit = 32

    public init(_ aux: [V18AuxSample] = []) {
        for row in aux {
            auxSeconds.insert(row.ts)
            rrCounts[row.ts] = row.rrCount
            let absent = OpticalContact(row) == .absent
            if absent { noContact.insert(row.ts) }
            if let flags = row.hrQualityFlags, flags & 128 == 0 { badFlag.insert(row.ts) }
            if let count = row.rrCount, !(0...4).contains(count) { badCount.insert(row.ts) }
        }
        rejectedHR = noContact.union(badFlag)
        rejectedRR = rejectedHR.union(badCount)
    }

    public func admitHR(_ hr: [HRSample]) -> [HRSample] {
        rejectedHR.isEmpty ? hr : hr.filter { !rejectedHR.contains($0.ts) }
    }

    /// Persisted RR identity. A source frame can spread multiple words onto an earlier second.
    struct BeatKey: Hashable {
        let ts, ms, seq: Int
        let ord: Int?
        let transport: RRTransport?
        let channel: RRSourceChannel?
        init(_ beat: RRInterval) {
            ts = beat.ts
            ms = beat.rrMs
            seq = beat.seq
            ord = beat.ord
            transport = beat.transport
            channel = beat.srcChannel
        }
    }

    /// Return source-gated beats, including direct landings. A later good frame can place
    /// a historical beat on a bad second; other transports retain their per-second gate.
    func rejectedBeats(_ rr: [RRInterval], from bad: Set<Int>) -> Set<BeatKey> {
        guard !bad.isEmpty else { return [] }
        var rejected = Set(rr.lazy.filter { bad.contains($0.ts) }.map(BeatKey.init))
        let historical = rr.filter {
            (1...65535).contains($0.rrMs) && ($0.srcChannel == .whoop5Historical ||
                ($0.srcChannel == nil && $0.transport == .whoopHistorical))
        }
        let rows = Dictionary(grouping: historical, by: \.ts)
        let seeds = bad.filter { rows[$0] != nil }
        guard !seeds.isEmpty else { return rejected }

        // Seconds are linked only when a frame could spill onto another observed second.
        // Keep possible good landings for the conservative incomplete/over-budget fallback.
        var links = [Int: Set<Int>]()
        var goodSpill = Set<Int>()
        func capacity(_ frame: Int) -> Int {
            auxSeconds.contains(frame) ? min(4, max(0, rrCounts[frame] ?? 4)) : 0
        }
        // An aux quality row without a declared count supports local words, but supplies
        // no source-frame evidence for a backward spill (including older W5.2 snapshots).
        for (frame, declared) in rrCounts where declared > 1 && rows[frame] != nil {
            let count = min(4, declared)
            func link(_ second: Int) {
                guard second < frame, rows[second] != nil else { return }
                links[frame, default: []].insert(second)
                links[second, default: []].insert(frame)
                if !bad.contains(frame) { goodSpill.insert(second) }
            }
            // A reach graph can include extra edges; the assignment below checks each ordinal.
            // Stop expanding repeated landings in unusually dense frames after 64 word visits.
            var budget = 64
            func reach(_ suffix: Int, remaining: Int) {
                let second = frame - (suffix + 500) / 1000
                guard let landings = rows[second] else { return }
                link(second)
                guard remaining > 1 else { return }
                for word in landings {
                    budget -= 1
                    guard budget > 0 else { return }
                    reach(suffix + word.rrMs, remaining: remaining - 1)
                }
            }
            reach(0, remaining: count)
            if budget <= 0 {
                // Three UInt16 suffix words bound the decoder's reach to 197 seconds.
                let maxShift = ((count - 1) * 65535 + 500) / 1000
                for offset in 1...maxShift { link(frame - offset) }
            }
        }

        var visited = Set<Int>()
        for seed in seeds where visited.insert(seed).inserted {
            guard links[seed] != nil else { continue }
            // This is the reach index for domain reduction. Only unresolved shared
            // words form search components after independent good supplies are eliminated.
            var region = [seed]
            var cursor = 0
            while cursor < region.count {
                for next in links[region[cursor]] ?? [] where visited.insert(next).inserted {
                    region.append(next)
                }
                cursor += 1
            }
            let words = region.flatMap { rows[$0]! }
            let at = Dictionary(grouping: words.indices, by: { words[$0].ts })
            let frames = region.filter { capacity($0) > 0 }
            var sourcesAt = [Int: Set<Int>]()
            for frame in frames {
                sourcesAt[frame, default: []].insert(frame)
                for second in links[frame] ?? [] where second < frame {
                    sourcesAt[second, default: []].insert(frame)
                }
            }
            var required = [Int: Set<Int>]()
            for (second, sources) in sourcesAt where sources.count == 1 {
                required[sources.first!, default: []].formUnion(at[second]!)
            }
            // If every source slot is needed to explain a distinct row, no conflict
            // could have consumed a slot. Otherwise a later insert may repeat a key.
            let canMerge = frames.reduce(0) { $0 + capacity($1) } > words.count
            let mergeable = Set(words.indices.filter { canMerge && words[$0].ord != nil && sourcesAt[words[$0].ts]!.count > 1 })
            var choices = [Int: [[Int]]]()
            var freeGood = Set<Int>(), freeBad = Set<Int>()
            var relaxed = Set<Int>()
            for frame in frames {
                var mandatory = required[frame] ?? []
                for anchor in Set(mandatory.map { words[$0].ts }) where anchor < frame {
                    mandatory.formUnion(Self.compulsorySuffix(frame: frame, anchor: anchor, capacity: capacity(frame),
                                                              words: words, at: at))
                }
                if let batches = Self.batches(frame, capacity: capacity(frame), canSpread: rrCounts[frame] != nil,
                                              words: words, at: at, required: mandatory, mergeable: mergeable) {
                    choices[frame] = batches
                } else {
                    // An incomplete or oversized domain is relaxed independently.
                    // Other frames' compulsory words still constrain the answer.
                    let seconds = [frame] + (links[frame] ?? []).filter { $0 < frame }
                    relaxed.insert(frame)
                    let fixed = mandatory.count <= capacity(frame) ? mandatory : []
                    let reachable = fixed.count == capacity(frame) ? [] : Set(seconds.flatMap { at[$0]! }).subtracting(fixed)
                    choices[frame] = [Array(fixed)]
                    if bad.contains(frame) { freeBad.formUnion(reachable) }
                    else { freeGood.formUnion(reachable) }
                }
            }
            let exact = relaxed.isEmpty ? Self.chunkOwners(choices, words: words, bad: bad) : nil
            var good = exact ?? Self.goodOwners(choices.mapValues { Array(Set($0.map { Set($0) })) },
                                                bad: bad, freeGood: freeGood, freeBad: freeBad, mergeable: mergeable)
            // A long healthy tail can exceed the joint replay budget. Every full archive
            // still has to reproduce the interior seconds of its competing bad/good frames.
            // Outside inserts cannot change an ordinal or sequence number at those seconds.
            if exact == nil, canMerge, var supported = good {
                for frame in frames where bad.contains(frame) {
                    guard !relaxed.contains(frame), let batches = choices[frame] else { continue }
                    let landings = Set(batches.joined().map { words[$0].ts })
                    let competitors = landings.reduce(into: Set<Int>()) { $0.formUnion(sourcesAt[$1]!) }
                    guard competitors.count < frames.count, competitors.count <= Self.chunkFrameLimit,
                          competitors.contains(where: { !bad.contains($0) }),
                          competitors.isDisjoint(with: relaxed) else { continue }
                    let seconds = Set(competitors.flatMap { owner in [owner] + (links[owner] ?? []).filter { $0 < owner } })
                    let interior = seconds.filter { sourcesAt[$0]?.isSubset(of: competitors) == true }.flatMap { at[$0]! }
                    guard interior.count <= Self.chunkWordLimit, !supported.isDisjoint(with: interior) else { continue }
                    let local = Dictionary(uniqueKeysWithValues: interior.enumerated().map { ($1, $0) })
                    let projected = Dictionary(uniqueKeysWithValues: competitors.map { owner in
                        (owner, Array(Set(choices[owner]!.map { $0.compactMap { local[$0] } })))
                    })
                    if let allowed = Self.chunkOwners(projected, words: interior.map { words[$0] }, bad: bad) {
                        for (i, id) in interior.enumerated() where !allowed.contains(i) { supported.remove(id) }
                    }
                }
                good = supported
            }
            for (i, beat) in words.enumerated() {
                let canBeGood = goodSpill.contains(beat.ts) || (capacity(beat.ts) > 0 && !bad.contains(beat.ts))
                let key = BeatKey(beat)
                if good?.contains(i) ?? canBeGood { rejected.remove(key) }
                else { rejected.insert(key) }
            }
        }
        return rejected
    }

    /// A compulsory suffix word occurs on every route to the anchor. Find one route,
    /// then ask whether the decoder can still land there without each of its (at most
    /// three) words. This proof does not enumerate optional words before the anchor.
    private static func compulsorySuffix(frame: Int, anchor: Int, capacity: Int,
                                         words: [RRInterval], at: [Int: [Int]]) -> Set<Int> {
        let minimum = (frame - anchor) * 1000 - 500
        let largest = ((anchor + 1)...frame).compactMap { at[$0]?.map { words[$0].rrMs }.max() }.max() ?? 0
        func route(excluding excluded: Int?) -> [Int]? {
            var unreachable = [Set<Int>](repeating: [], count: capacity)
            func seek(_ sum: Int, _ left: Int) -> [Int]? {
                let second = frame - (sum + 500) / 1000
                if second == anchor { return [] }
                guard second > anchor, left > 0, sum + left * largest >= minimum,
                      unreachable[left].insert(sum).inserted else { return nil }
                for id in at[second] ?? [] where id != excluded {
                    if let rest = seek(sum + words[id].rrMs, left - 1) { return [id] + rest }
                }
                return nil
            }
            return seek(0, capacity - 1)
        }
        // Ignoring ordinal constraints gives a superset of real decoder routes.
        // A word required even in that superset is safe to lock before any cutoff.
        guard let witness = route(excluding: nil) else { return [] }
        return Set(witness.filter { route(excluding: $0) == nil })
    }

    /// Enumerate one frame's zero to four words by running the decoder's landing rule
    /// backward. Ordinals order words from the same frame only. Each insert restarts them.
    private static func batches(_ frame: Int, capacity: Int, canSpread: Bool,
                                words: [RRInterval], at: [Int: [Int]], required: Set<Int>,
                                mergeable: Set<Int>) -> [[Int]]? {
        var patterns = [[Int]]()
        // A suffix reaching an anchor d seconds back must total at least 1000*d-500 ms.
        // Only observations between that anchor and the source can contribute to its suffix.
        let earliest = required.map { words[$0].ts }.min() ?? frame
        let minSuffix = (frame - earliest) * 1000 - 500
        let maxWord = earliest < frame ? (earliest...frame).compactMap { second in
            at[second]?.map { words[$0].rrMs }.max()
        }.max() ?? 0 : 0
        var budget = 8192
        func extend(_ batch: [Int], suffix: Int, previousSecond: Int, nextOrd: Int?) {
            let missing = required.subtracting(batch)
            if missing.isEmpty { patterns.append(batch.reversed()) }
            guard batch.count < capacity else { return }
            let second = frame - (suffix + 500) / 1000
            guard (canSpread || second == frame), let indices = at[second] else { return }
            let remaining = capacity - batch.count
            guard remaining >= missing.count, missing.allSatisfy({ words[$0].ts <= second }) else { return }
            if second > earliest && suffix + (remaining - 1) * maxWord < minSuffix { return }
            // A frame emits its entire batch in one insert. Same-second words of
            // that frame are consecutive even if another insert restarted its ordinals.
            let expectedOrd = second == previousSecond ? nextOrd : nil
            for i in indices where !batch.contains(i) {
                let beat = words[i]
                let originalOrd = mergeable.contains(i) ? nil : beat.ord
                if let expectedOrd, expectedOrd < 0 || (originalOrd != nil && originalOrd != expectedOrd) { continue }
                if remaining == missing.count && !missing.contains(i) { continue }
                let nextSuffix = suffix + beat.rrMs
                if second > earliest && nextSuffix + (remaining - 2) * maxWord < minSuffix { continue }
                budget -= 1
                guard budget > 0 else { return }
                extend(batch + [i], suffix: nextSuffix, previousSecond: second,
                       nextOrd: (originalOrd ?? expectedOrd).map { $0 - 1 })
            }
        }
        extend([], suffix: 0, previousSecond: frame, nextOrd: nil)
        return budget > 0 && !patterns.isEmpty ? patterns : nil
    }

    /// Replay small competing groups against the actual first-insert-wins archive.
    /// A chunk contains each (ts, ms, seq) once. Its same-second row count gives
    /// the next ordinal. On conflict only the original insert's ordinal survives.
    private static func chunkOwners(_ choices: [Int: [[Int]]], words: [RRInterval], bad: Set<Int>) -> Set<Int>? {
        guard words.count <= chunkWordLimit, choices.count <= chunkFrameLimit, words.allSatisfy({ $0.ord != nil }) else { return nil }
        struct State: Hashable {
            let frames, stored, chunk: UInt64
        }
        func bit(_ index: Int) -> UInt64 { 1 << index }
        let complete = bit(words.count), all = complete - 1
        let bits = words.indices.map(bit)
        let atSecond = words.map { row in words.indices.filter { words[$0].ts == row.ts }.reduce(0) { $0 | bits[$1] } }
        let equalWord = words.map { row in
            words.indices.filter { words[$0].ts == row.ts && words[$0].rrMs == row.rrMs }.reduce(0) { $0 | bits[$1] }
        }
        let sources = choices.keys.sorted()
        let batches = sources.map { choices[$0]!.filter { !$0.isEmpty } }
        let possible = batches.map { $0.joined().reduce(0) { $0 | bits[$1] } }
        var memo = [State: UInt64](), budget = 8192
        // The high bit distinguishes a complete history with no good words from
        // an impossible history. Other bits union good emissions over completions.
        func search(_ state: State) -> UInt64 {
            if let cached = memo[state] { return cached }
            let remaining = sources.indices.filter { state.frames & bit($0) == 0 }
            guard remaining.reduce(state.stored, { $0 | possible[$1] }) == all else { return 0 }
            var result = state.stored == all ? complete : 0
            for source in remaining {
                for chunk in state.chunk == 0 ? [0] : [state.chunk, 0] {
                    for batch in batches[source] {
                        budget -= 1
                        guard budget >= 0 else { return 0 }
                        var emitted: UInt64 = 0
                        var valid = true
                        for i in batch {
                            let active = chunk | emitted
                            guard (active & equalWord[i]).nonzeroBitCount == words[i].seq,
                                  state.stored & bits[i] != 0 || (active & atSecond[i]).nonzeroBitCount == words[i].ord else {
                                valid = false
                                break
                            }
                            emitted |= bits[i]
                        }
                        guard valid else { continue }
                        let next = State(frames: state.frames | bit(source), stored: state.stored | emitted, chunk: chunk | emitted)
                        let suffix = search(next)
                        if suffix != 0 {
                            result |= suffix
                            if !bad.contains(sources[source]) { result |= emitted }
                        }
                    }
                }
            }
            memo[state] = result
            return result
        }
        let accepted = search(State(frames: 0, stored: 0, chunk: 0))
        guard budget >= 0, accepted != 0 else { return nil }
        return Set(words.indices.filter { accepted & bits[$0] != 0 })
    }

    /// Each frame chooses one batch. Every stored key needs at least one owner. A
    /// word in freeGood/freeBad can also be supplied independently by an eliminated frame.
    private static func goodOwners(_ input: [Int: [Set<Int>]], bad: Set<Int>,
                                   freeGood: Set<Int>, freeBad: Set<Int>, mergeable: Set<Int>) -> Set<Int>? {
        var choices = input
        var possible = input.mapValues { Set($0.joined()) }
        var owners = [Int: Set<Int>]()
        for (frame, ids) in possible {
            for id in ids { owners[id, default: []].insert(frame) }
        }
        var goodSupply = freeGood, badSupply = freeBad
        var pending = choices.keys.sorted()
        var scheduled = Set(pending)
        func enqueue(_ frame: Int) {
            if scheduled.insert(frame).inserted { pending.append(frame) }
        }
        func replace(_ frame: Int, with kept: [Set<Int>]) {
            let ids = Set(kept.joined())
            for id in possible[frame]!.subtracting(ids).sorted() {
                owners[id]!.remove(frame)
                for owner in owners[id]!.sorted() { enqueue(owner) }
            }
            possible[frame] = ids
            choices[frame] = kept
        }
        while let frame = pending.popLast() {
            scheduled.remove(frame)
            let original = choices[frame]!
            guard !original.isEmpty else { continue }
            let ids = possible[frame]!
            let required = ids.filter { owners[$0]!.count == 1 && !goodSupply.contains($0) && !badSupply.contains($0) }
            let kept = original.filter { required.isSubset(of: $0) }
            guard let first = kept.first else { return nil }
            if kept.count != original.count { replace(frame, with: kept) }

            // A uniquely reachable earlier word forces every suffix word shared by all
            // its possible batches. Remove these words from competing frames before any cutoff.
            let compulsory = kept.dropFirst().reduce(first) { $0.intersection($1) }
            for id in compulsory.subtracting(mergeable).sorted() {
                goodSupply.remove(id)
                badSupply.remove(id)
                for other in owners[id]!.sorted() where other != frame {
                    let rest = choices[other]!.filter { !$0.contains(id) }
                    guard !rest.isEmpty else { return nil }
                    replace(other, with: rest)
                    enqueue(other)
                }
            }

            guard !bad.contains(frame) else { continue }
            let shared = possible[frame]!.filter { owners[$0]!.count > 1 }
            // If every subset of the shared words can be supplied while satisfying this
            // frame's private observations, its healthy tail imposes no joint constraint.
            if shared.count <= 4 && Set(kept.map { $0.intersection(shared) }).count == (1 << shared.count) {
                goodSupply.formUnion(possible[frame]!)
                replace(frame, with: [])
            }
        }

        if owners.contains(where: { id, sources in
            sources.isEmpty && !goodSupply.contains(id) && !badSupply.contains(id)
        }) { return nil }

        var mayBeGood = goodSupply, mayBeBad = badSupply
        for (frame, ids) in possible {
            if bad.contains(frame) { mayBeBad.formUnion(ids) } else { mayBeGood.formUnion(ids) }
        }
        var disputed = mayBeGood.intersection(mayBeBad).filter { owners[$0]?.isEmpty == false }
        while let seed = disputed.first {
            var ids: Set<Int> = [seed], frames = Set<Int>(), queue = [seed]
            while let id = queue.popLast() {
                for frame in owners[id] ?? [] where frames.insert(frame).inserted {
                    for word in possible[frame]! where ids.insert(word).inserted { queue.append(word) }
                }
            }
            disputed.subtract(ids)
            // This boundary contains only still-coupled choices. Unrelated good-only
            // components never enter the search or consume its budget.
            if let exact = supportedGood(ids, frames: frames, choices: choices, owners: owners, bad: bad,
                                         goodSupply: goodSupply, badSupply: badSupply, mergeable: mergeable) {
                mayBeGood.subtract(ids)
                mayBeGood.formUnion(exact)
            }
        }
        return mayBeGood
    }

    /// Eliminate frames in time order. Histories with the same occupied boundary words
    /// have identical possible completions, so retain just their union of good witnesses.
    private static func supportedGood(_ ids: Set<Int>, frames: Set<Int>, choices: [Int: [Set<Int>]],
                                      owners: [Int: Set<Int>], bad: Set<Int>, goodSupply: Set<Int>,
                                      badSupply: Set<Int>, mergeable: Set<Int>) -> Set<Int>? {
        var closes = [Int: Set<Int>]()
        for id in ids {
            if let last = owners[id]?.min() { closes[last, default: []].insert(id) }
        }
        var states: [Set<Int>: Set<Int>] = [Set<Int>(): Set<Int>()]
        for frame in frames.sorted(by: >) {
            let closing = closes[frame] ?? []
            let required = closing.subtracting(goodSupply).subtracting(badSupply)
            var next = [Set<Int>: Set<Int>]()
            var budget = 8192
            for (used, good) in states {
                for batch in choices[frame]! {
                    budget -= 1
                    guard budget > 0 else { return nil }
                    guard used.intersection(batch).isSubset(of: mergeable) else { continue }
                    let taken = used.union(batch)
                    guard required.isSubset(of: taken) else { continue }
                    let boundary = taken.subtracting(closing)
                    guard boundary.count <= 32 else { return nil }
                    next[boundary, default: []].formUnion(good)
                    if !bad.contains(frame) { next[boundary]!.formUnion(batch) }
                    next[boundary]!.formUnion(closing.intersection(goodSupply).subtracting(taken.subtracting(mergeable)))
                }
            }
            guard !next.isEmpty else { return nil }
            states = next
        }
        return states[[]]
    }

    /// Only these mask bits belong to the landing frame. Event intervals and independent
    /// optical-marker policies still apply at the beat second when a good spill is eligible.
    func frameCauses(at ts: Int) -> NightlyVitals.Cause {
        var causes: NightlyVitals.Cause = []
        if badFlag.contains(ts) { causes.insert(.hrQualityBit7Clear) }
        if noContact.contains(ts) { causes.insert(.notOnWrist) }
        return causes
    }

    func rejectedRRSeconds(quality: Bool, contact: Bool) -> Set<Int> {
        var rejected = badCount
        if quality { rejected.formUnion(badFlag) }
        if contact { rejected.formUnion(noContact) }
        return rejected
    }

    public func admitRR(_ rr: [RRInterval]) -> [RRInterval] {
        guard !rejectedRR.isEmpty else { return rr }
        let rejected = rejectedBeats(rr, from: rejectedRR)
        return rr.filter { !rejected.contains(BeatKey($0)) }
    }

    public func offWristIntervals(events: [WhoopEvent], windowEnd: Int, hr: [HRSample]) -> [(start: Int, end: Int)] {
        AnalyticsEngine.offWristIntervals(events: events, windowEnd: windowEnd, hr: admitHR(hr))
    }

    /// HR and RR inputs are already admitted at second resolution. Gravity is independent.
    public func cells(start: Int, end: Int, hr: [HRSample], gravity: [GravitySample], rr: [RRInterval],
                      wristOff: [(start: Int, end: Int)]) -> SleepCells {
        let n = max(0, (end - start + 29) / 30)
        let duration = (0..<n).map { min(30, end - start - 30 * $0) }
        var heart = [Bool](repeating: false, count: n), motion = heart, off = heart
        var flag = heart, count = heart, lostContact = heart
        var absent = [Int](repeating: 0, count: n), beatTime = absent
        func index(_ t: Int) -> Int? { start <= t && t < end ? (t - start) / 30 : nil }
        for h in hr where (25...240).contains(h.bpm) {
            if let i = index(h.ts) { heart[i] = true }
        }
        for g in gravity where g.x.isFinite && g.y.isFinite && g.z.isFinite && (g.x != 0 || g.y != 0 || g.z != 0) {
            if let i = index(g.ts) { motion[i] = true }
        }
        for t in noContact { if let i = index(t) { absent[i] += 1 } }
        for t in badFlag { if let i = index(t) { flag[i] = !heart[i] && !motion[i] } }
        for t in badCount { if let i = index(t) { count[i] = !heart[i] && !motion[i] } }
        for i in 0..<n {
            lostContact[i] = absent[i] == duration[i]
        }
        var hasAux = [Bool](repeating: false, count: n)
        for t in auxSeconds { if let i = index(t) { hasAux[i] = true } }
        for b in rr where (300...2000).contains(b.rrMs) {
            if let i = index(b.ts), hasAux[i] { beatTime[i] += b.rrMs }
        }
        for span in wristOff {
            let lo = max(start, span.start), hi = min(end, span.end)
            if lo < hi {
                for i in ((lo - start) / 30)...((hi - 1 - start) / 30) { off[i] = true }
            }
        }
        var missing = (0..<n).map { absent[$0] > 0 && !heart[$0] && !motion[$0] }
        var i = 0
        while i < n {
            if heart[i] || motion[i] { i += 1; continue }
            let first = i
            while i < n && !heart[i] && !motion[i] { i += 1 }
            if i - first >= SleepEpochConfidence.unscoredMinEpochs || i - first == n {
                for j in first..<i { missing[j] = true }
            }
        }
        return SleepCells(missing: missing, duration: duration, heart: heart, motion: motion, off: off,
                          absent: lostContact, flag: flag, count: count, beatTime: beatTime)
    }
}

public struct SleepCells {
    private let missing: [Bool]
    public let duration: [Int]
    let heart: [Bool], motion: [Bool], off: [Bool], absent: [Bool], flag: [Bool], count: [Bool], beatTime: [Int]
    public let masked: [Bool]

    init(missing: [Bool], duration: [Int], heart: [Bool], motion: [Bool], off: [Bool], absent: [Bool], flag: [Bool], count: [Bool], beatTime: [Int]) {
        self.missing = missing
        self.duration = duration
        self.heart = heart
        self.motion = motion
        self.off = off
        self.absent = absent
        self.flag = flag
        self.count = count
        self.beatTime = beatTime
        masked = SleepEpochConfidence.classify(posterior: nil, hrPresent: heart, gravityPresent: motion,
            offWrist: off, onWristBad: absent, hrFlagBad: flag, rrCountBad: count, rrBeatTimeMs: beatTime,
            epochDurationS: duration, explicitUnscored: missing).kinds.map { $0.isExcluded || $0 == .unscored }
    }

    /// A UTC-aligned lattice epoch can straddle two session-relative cells.
    public func invalidLatticeEpochs(_ starts: [Int], start: Int, end: Int, unscored: [Bool]) -> Set<Int> {
        Set(starts.filter { t in
            let lo = max(t, start), hi = min(t + 30, end)
            guard hi > lo else { return true }
            let first = (lo - start) / 30, last = (hi - 1 - start) / 30
            return masked[first] || unscored[first] || masked[last] || unscored[last]
        })
    }

    public func classify(posterior: [Double?]?, unscored: [Bool], auxExpired: Bool) -> SleepEpochConfidence {
        SleepEpochConfidence.classify(posterior: posterior, hrPresent: heart, gravityPresent: motion,
            offWrist: off, onWristBad: absent, hrFlagBad: flag, rrCountBad: count, rrBeatTimeMs: beatTime,
            epochDurationS: duration, explicitUnscored: zip(unscored, missing).map { $0 || $1 }, auxExpired: auxExpired)
    }
}
