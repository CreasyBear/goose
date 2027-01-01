import Foundation
import WhoopProtocol

// NightlyVitals.swift — Hardware-gated nightly HRV (Lipponen–Tarvainen) and named decimal RHR
// (low-5-min & low-30-min) shadow evaluation engine (#66, W5.2).
//
// Pure, stateless, zero I/O, zero migrations. Computes beside the shipped Malik / integer-nadir
// path so shipped `daily.avgHrv`, `daily.restingHr`, `ChargeBaselines`, and imported `my-whoop`
// history remain 100% bit-identical.
//
// Non-negotiable invariants enforced here:
//   - Evidence-only hardware quality mask: unobserved hardware quality remains ungated;
//     `maskCoverage` reports the fraction of the scope that carried positive evidence.
//   - Unit neutrality (#109): default `rrScale = 1.0` applied ONCE at intake; comparison arm
//     `1000.0 / 1024.0` (`125.0 / 128.0`) parameterized cleanly and self-checked via `rrHrRatio`.
//   - Full session-relative 300 s bins ONLY (`[start + 300*j, start + 300*(j+1))`); partial tails
//     and exact-end beats are omitted.
//   - Zero laundering: global artefact cap `A * den <= N * num` sums across ALL full bins
//     (including failed bins). Over-count anywhere in the primary group refuses the night.
//   - Explicit abstention: returns `nil` + deterministic `Reason` on any gate failure — never `0`,
//     never an ungated 24 bpm fallback, never a nap substitution.
//
// Kotlin twin: `com.noop.analytics.NightlyVitals`.

public enum NightlyVitals {

    // MARK: - Reason & Rule Types

    /// Deterministic abstention / acceptance code. Raw values are part of the parity & metricSeries contract.
    public enum Reason: Int, Codable, Equatable, Sendable {
        case ok = 0
        case noSession = 1
        case noRR = 2
        case overCount = 3
        case hardwareGated = 4
        case artefactCap = 5
        case tooFewCleanBeats = 6
        case underCoverage = 7
        case tooFewWindows = 8
        case ambiguousOrder = 9
    }

    /// Bitmask of hardware-quality causes observed at a given second.
    package struct Cause: OptionSet, Codable, Equatable, Hashable, Sendable {
        package let rawValue: Int
        package init(rawValue: Int) { self.rawValue = rawValue }

        /// R18 `@36` `hr_quality_flags` bit 7 clear (`(flags & 0x80) == 0`).
        package static let hrQualityBit7Clear = Cause(rawValue: 1 << 0)
        /// Explicit WRIST_OFF..WRIST_ON event interval.
        static let wristOffEvent      = Cause(rawValue: 1 << 1)
        /// R18 `@108/@109` paired optical sentinel (`opticalAmpA == 128 && opticalAmpB == 128`).
        static let opticalMarker128   = Cause(rawValue: 1 << 2)
        /// Both R18 optical baselines at @106/@107 are zero.
        static let notOnWrist         = Cause(rawValue: 1 << 3)
        /// Exactly one of `@108`/`@109` is 128 (inconsistent optical marker).
        static let opticalInconsistent = Cause(rawValue: 1 << 4)
    }

    /// Evaluation policy parameters.
    package struct Rule: Codable, Equatable, Sendable {
        package let id: String
        package let version: Int
        /// Scale applied ONCE to raw RR intervals at intake (`1.0` default; `1000.0/1024.0` comparison arm).
        package let rrScale: Double
        /// Bin width in seconds (300 s = 5 min).
        let windowSec: Int
        /// Minimum observed-normal NN beats per full bin.
        let minCleanBeats: Int
        /// Minimum legal successive pairs per full bin.
        let minLegalPairs: Int
        /// Minimum summed duration (ms) of observed-normal NN per full bin.
        let minNormalSumMs: Double
        /// Exact rational per-bin artefact cap: `A * maxWindowArtefactDen <= N * maxWindowArtefactNum`.
        let maxWindowArtefactNum: Int
        let maxWindowArtefactDen: Int
        /// Exact rational whole-night artefact cap across ALL full bins: `sum(A) * den <= sum(N) * num`.
        let maxNightArtefactNum: Int
        let maxNightArtefactDen: Int
        /// Minimum number of qualifying full bins for a night.
        let minValidWindows: Int
        /// Require `2 * validBins >= totalFullBins` (at least half of full primary-group bins).
        let requireHalfFullBins: Bool
        /// Maximum allowed local/run pre-correction over-count ratio `sum(RR) / (1000 * span)`.
        let maxOverCountRatio: Double
        /// Optional per-window HR-vs-RR agreement tolerance in bpm (`|60000/meanNN - meanHR| <= tol`).
        let hrRrMaxDisagreementBpm: Double?
        /// Optional per-record/second HR-vs-RR relative mismatch veto (`|60000/bpm - medianRR| / (60000/bpm) > tol`).
        let maxRecordHrRrRelMismatch: Double?
        /// Enforced hardware-quality causes. Unenforced causes are still counted in `Audit`.
        package let gates: Cause
        /// Minimum distinct eligible 1-sec HR samples per 300 s bin for RHR (`240` for W5.2).
        let rhrMinBinSamples: Int
        /// Consecutive qualifying 5-min bins required for `rhrLow30` (`6` = 30 min).
        let rhrLongWindowBins: Int
        /// Inclusive valid HR bounds (bpm) for RHR and HR-vs-RR checks.
        let hrMinBpm: Int
        let hrMaxBpm: Int
        /// Whether to reject raw 500-ms WHOOP 5/MG fill beats on channels 5/7 when same-second HR < 100.
        let rejectRaw500Fill: Bool
        /// Whether to run drop-only mode instead of bounded L-T repair (comparison arm).
        let dropOnly: Bool

        package init(
            id: String = "lt-v1",
            version: Int = 1,
            rrScale: Double = 1.0,
            windowSec: Int = 300,
            minCleanBeats: Int = 100,
            minLegalPairs: Int = 80,
            minNormalSumMs: Double = 240_000.0,
            maxWindowArtefactNum: Int = 1,
            maxWindowArtefactDen: Int = 10,
            maxNightArtefactNum: Int = 1,
            maxNightArtefactDen: Int = 10,
            minValidWindows: Int = 3,
            requireHalfFullBins: Bool = true,
            maxOverCountRatio: Double = 1.10,
            hrRrMaxDisagreementBpm: Double? = 5.0,
            maxRecordHrRrRelMismatch: Double? = 0.20,
            gates: Cause = [.hrQualityBit7Clear, .wristOffEvent],
            rhrMinBinSamples: Int = 240,
            rhrLongWindowBins: Int = 6,
            hrMinBpm: Int = 30,
            hrMaxBpm: Int = 200,
            rejectRaw500Fill: Bool = true,
            dropOnly: Bool = false
        ) {
            self.id = id
            self.version = version
            self.rrScale = rrScale
            self.windowSec = windowSec
            self.minCleanBeats = minCleanBeats
            self.minLegalPairs = minLegalPairs
            self.minNormalSumMs = minNormalSumMs
            self.maxWindowArtefactNum = maxWindowArtefactNum
            self.maxWindowArtefactDen = maxWindowArtefactDen
            self.maxNightArtefactNum = maxNightArtefactNum
            self.maxNightArtefactDen = maxNightArtefactDen
            self.minValidWindows = minValidWindows
            self.requireHalfFullBins = requireHalfFullBins
            self.maxOverCountRatio = maxOverCountRatio
            self.hrRrMaxDisagreementBpm = hrRrMaxDisagreementBpm
            self.maxRecordHrRrRelMismatch = maxRecordHrRrRelMismatch
            self.gates = gates
            self.rhrMinBinSamples = rhrMinBinSamples
            self.rhrLongWindowBins = rhrLongWindowBins
            self.hrMinBpm = hrMinBpm
            self.hrMaxBpm = hrMaxBpm
            self.rejectRaw500Fill = rejectRaw500Fill
            self.dropOnly = dropOnly
        }

        /// W5.2 default shadow rule (`lt-v1`).
        package static let ltV1 = Rule()

        /// Strict-gate comparison arm enforcing all 4 R18/wear causes (+ inconsistent optical).
        package static let ltV1Strict = Rule(
            id: "lt-v1-strict",
            version: 1,
            gates: [.hrQualityBit7Clear, .wristOffEvent, .opticalMarker128, .notOnWrist, .opticalInconsistent]
        )

        /// Legacy compatibility arm delegating directly to shipped `SleepStager` functions.
        package static let malikV1 = Rule(
            id: "malik-v1",
            version: 0,
            minCleanBeats: HRVAnalyzer.minBeats,
            minLegalPairs: 1,
            minNormalSumMs: 0.0,
            maxWindowArtefactNum: 1,
            maxWindowArtefactDen: 1,
            maxNightArtefactNum: 1,
            maxNightArtefactDen: 1,
            minValidWindows: 1,
            requireHalfFullBins: false,
            hrRrMaxDisagreementBpm: nil,
            maxRecordHrRrRelMismatch: nil,
            gates: [],
            rhrMinBinSamples: SleepStager.rhrMinBinSamples
        )
    }

    // MARK: - Hardware Quality Mask

    /// One half-open `[start, end)` second span with its active hardware-quality cause bitset.
    package struct MaskSpan: Codable, Equatable, Sendable {
        package let start: Int
        package let end: Int
        let causes: Cause

        package init(start: Int, end: Int, causes: Cause) {
            self.start = start
            self.end = end
            self.causes = causes
        }
    }

    /// Evidence-only hardware quality mask over a session/night window `[start, end)`.
    package struct Mask: Codable, Equatable, Sendable {
        /// Sorted, disjoint half-open spans carrying at least one observed cause.
        package let spans: [MaskSpan]
        /// Distinct seconds in `[start, end)` that carried positive quality/wear evidence.
        let evidenceSeconds: Int
        /// Total integer seconds in the masked range (`max(0, end - start)`).
        let totalSeconds: Int
        /// Transparent per-cause second counts across `[start, end)` (regardless of `Rule.gates`).
        package let bit7ClearSeconds: Int
        package let wristOffSeconds: Int
        package let opticalMarker128Seconds: Int
        package let opticalInconsistentSeconds: Int
        package let notOnWristSeconds: Int
        private let unmaskedEvidenceSeconds: [Int]

        package static let empty = Mask(
            spans: [], evidenceSeconds: 0, totalSeconds: 0,
            bit7ClearSeconds: 0, wristOffSeconds: 0,
            opticalMarker128Seconds: 0, opticalInconsistentSeconds: 0,
            notOnWristSeconds: 0
        )

        package init(
            spans: [MaskSpan],
            evidenceSeconds: Int,
            totalSeconds: Int,
            bit7ClearSeconds: Int = 0,
            wristOffSeconds: Int = 0,
            opticalMarker128Seconds: Int = 0,
            opticalInconsistentSeconds: Int = 0,
            notOnWristSeconds: Int = 0,
            unmaskedEvidenceSeconds: [Int] = []
        ) {
            self.spans = spans
            self.evidenceSeconds = evidenceSeconds
            self.totalSeconds = totalSeconds
            self.bit7ClearSeconds = bit7ClearSeconds
            self.wristOffSeconds = wristOffSeconds
            self.opticalMarker128Seconds = opticalMarker128Seconds
            self.opticalInconsistentSeconds = opticalInconsistentSeconds
            self.notOnWristSeconds = notOnWristSeconds
            self.unmaskedEvidenceSeconds = unmaskedEvidenceSeconds
        }

        /// Causes observed at integer second `ts` (binary search over sorted disjoint spans).
        func causes(at ts: Int) -> Cause {
            var lo = 0
            var hi = spans.count - 1
            while lo <= hi {
                let mid = (lo + hi) / 2
                let span = spans[mid]
                if ts < span.start {
                    hi = mid - 1
                } else if ts >= span.end {
                    lo = mid + 1
                } else {
                    return span.causes
                }
            }
            return []
        }

        func evidenceSeconds(in start: Int, end: Int) -> Int {
            var count = gatedSeconds(in: start, end: end, gates: .wristOffEvent)
            for ts in unmaskedEvidenceSeconds {
                if ts >= end { break }
                if ts >= start { count += 1 }
            }
            return count
        }

        /// Count seconds inside `[winStart, winEnd)` where `causes` intersects `enabledGates`.
        package func gatedSeconds(in winStart: Int, end winEnd: Int, gates: Cause) -> Int {
            guard winEnd > winStart, !gates.isEmpty else { return 0 }
            var total = 0
            var loIndex = 0
            var hiIndex = spans.count
            while loIndex < hiIndex {
                let mid = loIndex + (hiIndex - loIndex) / 2
                if spans[mid].end <= winStart { loIndex = mid + 1 }
                else { hiIndex = mid }
            }
            for idx in loIndex..<spans.count {
                let span = spans[idx]
                if span.start >= winEnd { break }
                if !span.causes.intersection(gates).isEmpty {
                    let lo = max(span.start, winStart)
                    let hi = min(span.end, winEnd)
                    if hi > lo { total += (hi - lo) }
                }
            }
            return total
        }
    }

    /// Builder for the evidence-only hardware quality mask.
    package enum HardwareQuality {

        /// Build a sorted disjoint hardware-quality mask over `[start, end)`.
        /// Only observed aux and explicit OFF spans contribute to coverage.
        package static func mask(
            aux: [V18AuxSample],
            sleepState: [SleepStateSample],
            wristOff: [(start: Int, end: Int)],
            start: Int,
            end: Int
        ) -> Mask {
            let totalSeconds = max(0, end - start)
            guard totalSeconds > 0 else { return .empty }

            // Collect per-second causes and evidence timestamps within [start, end).
            var causeBySec: [Int: Cause] = [:]
            var evidenceSecs: Set<Int> = []

            for row in aux where row.ts >= start && row.ts < end {
                var hasEv = false
                var c: Cause = []
                if let flags = row.hrQualityFlags {
                    hasEv = true
                    if (flags & 0x80) == 0 {
                        c.insert(.hrQualityBit7Clear)
                    }
                }
                if row.opticalAmpA != nil && row.opticalAmpB != nil {
                    hasEv = true
                    let a128 = row.opticalAmpA == 128
                    let b128 = row.opticalAmpB == 128
                    if a128 && b128 {
                        c.insert(.opticalMarker128)
                    } else if a128 || b128 {
                        c.insert(.opticalInconsistent)
                    }
                }
                let contact = SkinContact(row)
                if contact != .unknown { hasEv = true }
                if contact == .absent { c.insert(.notOnWrist) }
                if hasEv { evidenceSecs.insert(row.ts) }
                if !c.isEmpty { causeBySec[row.ts, default: []].formUnion(c) }
            }

            // Build coalesced wristOff spans clipped to [start, end).
            var clippedOff: [(Int, Int)] = []
            for iv in wristOff {
                let lo = max(start, iv.start)
                let hi = min(end, iv.end)
                if hi > lo { clippedOff.append((lo, hi)) }
            }
            clippedOff.sort { $0.0 == $1.0 ? $0.1 < $1.1 : $0.0 < $1.0 }
            var mergedOff: [(Int, Int)] = []
            for iv in clippedOff {
                if let last = mergedOff.last, iv.0 <= last.1 {
                    mergedOff[mergedOff.count - 1] = (last.0, max(last.1, iv.1))
                } else {
                    mergedOff.append(iv)
                }
            }

            // Keep point evidence outside wrist-off spans so scoped coverage counts their union.
            let wristOffSecs = mergedOff.reduce(0) { $0 + ($1.1 - $1.0) }
            var offIndex = 0
            let pointEvidence = evidenceSecs.sorted().filter { ts in
                while offIndex < mergedOff.count && mergedOff[offIndex].1 <= ts { offIndex += 1 }
                return offIndex == mergedOff.count || ts < mergedOff[offIndex].0
            }

            // Sweep-line merge of point-second causes and mergedOff intervals into disjoint MaskSpans.
            // Boundaries: each point ts produces [ts, ts+1); each mergedOff produces [lo, hi).
            var events: [(pos: Int, add: Cause, remove: Cause)] = []
            events.reserveCapacity(causeBySec.count * 2 + mergedOff.count * 2)
            for (ts, c) in causeBySec {
                events.append((ts, c, []))
                events.append((ts + 1, [], c))
            }
            for (lo, hi) in mergedOff {
                events.append((lo, .wristOffEvent, []))
                events.append((hi, [], .wristOffEvent))
            }
            events.sort { $0.pos < $1.pos }

            var spans: [MaskSpan] = []
            var bit7Count = 0
            var opt128Count = 0
            var optIncCount = 0
            var notOnWristCount = 0

            var activeCounts = Array(repeating: 0, count: 5)
            func activeCause() -> Cause {
                var c: Cause = []
                for b in 0..<5 where activeCounts[b] > 0 { c.insert(Cause(rawValue: 1 << b)) }
                return c
            }

            var i = 0
            var prevPos: Int? = nil
            while i < events.count {
                let pos = events[i].pos
                if let prev = prevPos, pos > prev {
                    let cur = activeCause()
                    if !cur.isEmpty {
                        let dur = pos - prev
                        if cur.contains(.hrQualityBit7Clear) { bit7Count += dur }
                        if cur.contains(.opticalMarker128) { opt128Count += dur }
                        if cur.contains(.opticalInconsistent) { optIncCount += dur }
                        if cur.contains(.notOnWrist) { notOnWristCount += dur }
                        if let last = spans.last, last.end == prev, last.causes == cur {
                            spans[spans.count - 1] = MaskSpan(start: last.start, end: pos, causes: cur)
                        } else {
                            spans.append(MaskSpan(start: prev, end: pos, causes: cur))
                        }
                    }
                }
                while i < events.count && events[i].pos == pos {
                    let ev = events[i]
                    for b in 0..<5 {
                        let bit = Cause(rawValue: 1 << b)
                        if ev.add.contains(bit) { activeCounts[b] += 1 }
                        if ev.remove.contains(bit) { activeCounts[b] -= 1 }
                    }
                    i += 1
                }
                prevPos = pos
            }

            return Mask(
                spans: spans,
                evidenceSeconds: pointEvidence.count + wristOffSecs,
                totalSeconds: totalSeconds,
                bit7ClearSeconds: bit7Count,
                wristOffSeconds: wristOffSecs,
                opticalMarker128Seconds: opt128Count,
                opticalInconsistentSeconds: optIncCount,
                notOnWristSeconds: notOnWristCount,
                unmaskedEvidenceSeconds: pointEvidence
            )
        }

        /// Read-time WHOOP 5/MG raw-word 500 ms fill signature check.
        /// Checked on raw `rrMs == 500` BEFORE `rrScale` is applied, strictly for channels 5 or 7
        /// with observed same-second HR `< 100` (499, 501, HR == 100, missing HR, or word 512 do not trigger).
        static func isRawFillBeat(rrMs: Int, srcChannel: Int?, sameSecondHrBpm: Int?) -> Bool {
            guard let ch = srcChannel, (ch == 5 || ch == 7) else { return false }
            guard rrMs == 500 else { return false }
            guard let bpm = sameSecondHrBpm, bpm > 0, bpm < 100 else { return false }
            return true
        }
    }

    // MARK: - Audit & Outcome

    public struct Audit: Codable, Equatable, Sendable {
        package let ruleId: String
        package let ruleVersion: Int
        package let rrScale: Double
        package let beatsIn: Int
        package let beatsUsed: Int
        package let affectedOriginals: Int
        package let artefactFraction: Double
        package let nEctopic: Int
        package let nMissed: Int
        package let nExtra: Int
        package let nLongShort: Int
        package let nRangeRejected: Int
        package let nHardwareGated: Int
        package let nHrRrMismatch: Int
        package let nFillRejected: Int
        package let windowsValid: Int
        package let windowsTotal: Int
        package let gatedSeconds: Int
        package let maskCoverage: Double
        package let bit7ClearSeconds: Int
        package let wristOffSeconds: Int
        package let opticalMarker128Seconds: Int
        package let opticalInconsistentSeconds: Int
        package let notOnWristSeconds: Int
        package let jitterR1: Double?
        package let rrHrRatio: Double?
        /// Counts of original full-bin beats by `RRInterval.transport` raw value (-1 = nil/legacy).
        let beatsByTransport: [Int: Int]

        public init(
            ruleId: String,
            ruleVersion: Int,
            rrScale: Double,
            beatsIn: Int,
            beatsUsed: Int,
            affectedOriginals: Int,
            artefactFraction: Double,
            nEctopic: Int,
            nMissed: Int,
            nExtra: Int,
            nLongShort: Int,
            nRangeRejected: Int,
            nHardwareGated: Int,
            nHrRrMismatch: Int,
            nFillRejected: Int,
            windowsValid: Int,
            windowsTotal: Int,
            gatedSeconds: Int,
            maskCoverage: Double,
            bit7ClearSeconds: Int,
            wristOffSeconds: Int,
            opticalMarker128Seconds: Int,
            opticalInconsistentSeconds: Int,
            notOnWristSeconds: Int,
            jitterR1: Double?,
            rrHrRatio: Double?,
            beatsByTransport: [Int: Int]
        ) {
            self.ruleId = ruleId
            self.ruleVersion = ruleVersion
            self.rrScale = rrScale
            self.beatsIn = beatsIn
            self.beatsUsed = beatsUsed
            self.affectedOriginals = affectedOriginals
            self.artefactFraction = artefactFraction
            self.nEctopic = nEctopic
            self.nMissed = nMissed
            self.nExtra = nExtra
            self.nLongShort = nLongShort
            self.nRangeRejected = nRangeRejected
            self.nHardwareGated = nHardwareGated
            self.nHrRrMismatch = nHrRrMismatch
            self.nFillRejected = nFillRejected
            self.windowsValid = windowsValid
            self.windowsTotal = windowsTotal
            self.gatedSeconds = gatedSeconds
            self.maskCoverage = maskCoverage
            self.bit7ClearSeconds = bit7ClearSeconds
            self.wristOffSeconds = wristOffSeconds
            self.opticalMarker128Seconds = opticalMarker128Seconds
            self.opticalInconsistentSeconds = opticalInconsistentSeconds
            self.notOnWristSeconds = notOnWristSeconds
            self.jitterR1 = jitterR1
            self.rrHrRatio = rrHrRatio
            self.beatsByTransport = beatsByTransport
        }
    }

    package struct GapAudit: Codable, Equatable, Sendable {
        package var observedBeats = 0, estimatedMissingBeats = 0, ambiguousEdgeCount = 0
        package var mnarRiskFlag = false
    }

    public struct Outcome: Codable, Equatable, Sendable {
        package var matchedMeanRrMs: Double?
        package var gapAudit: GapAudit?
        public let hrvMs: Double?
        package let hrvReason: Reason
        package let rhrLow5: Double?
        package let rhrLow30: Double?
        package let rhrReason: Reason
        package let audit: Audit

        public init(
            hrvMs: Double?,
            hrvReason: Reason,
            rhrLow5: Double?,
            rhrLow30: Double?,
            rhrReason: Reason,
            audit: Audit
        ) {
            self.hrvMs = hrvMs
            self.hrvReason = hrvReason
            self.rhrLow5 = rhrLow5
            self.rhrLow30 = rhrLow30
            self.rhrReason = rhrReason
            self.audit = audit
        }
    }

    // MARK: - Canonical Session & Ordering Helpers

    /// Select the primary sleep session using `SleepStageTotals.mainNightIndex` over bridged night candidates
    /// (preferring non-hrOnly when available), rather than duration or recency alone.
    static func primarySession(from sessions: [SleepSession]) -> SleepSession? {
        primarySession(from: sessions, offsetSec: 0, habitualMidsleepSec: nil)
    }

    static func primarySession(from sessions: [SleepSession], offsetSec: Int,
                               habitualMidsleepSec: Int? = nil) -> SleepSession? {
        guard !sessions.isEmpty else { return nil }
        let motion = sessions.filter { !$0.hrOnly }
        let pool = motion.isEmpty ? sessions : motion
        let candidates = pool.enumerated().map { idx, s in
            SleepStageTotals.NightCandidate(
                id: String(idx),
                block: SleepStageTotals.NightBlock(start: s.start, end: s.end),
                edited: false
            )
        }
        if let group = SleepStageTotals.mainNightGroupCandidates(
            candidates, offsetSec: offsetSec, habitualMidsleepSec: habitualMidsleepSec
        ) {
            let groupCandidates = group.indices.map { idx in
                SleepStageTotals.NightCandidate(
                    id: String(idx),
                    block: SleepStageTotals.NightBlock(start: pool[idx].start, end: pool[idx].end),
                    edited: false
                )
            }
            if let picked = SleepStageTotals.mainNightIndex(
                groupCandidates, offsetSec: offsetSec, habitualMidsleepSec: habitualMidsleepSec
            ), let idx = Int(picked.id), pool.indices.contains(idx) {
                return pool[idx]
            }
        }
        if let picked = SleepStageTotals.mainNightIndex(
            candidates, offsetSec: offsetSec, habitualMidsleepSec: habitualMidsleepSec
        ), let idx = Int(picked.id), pool.indices.contains(idx) {
            return pool[idx]
        }
        return pool.first
    }

    /// Resolve primary-night fragment blocks (`[(start, end)]`).
    /// Uses caller-supplied `mainNightBlocks`, even when empty. With no supplied selection,
    /// computes the same main-night group from the candidate sleep sessions.
    static func primaryNightFragments(
        sessions: [SleepSession],
        mainNightBlocks: [SleepStageTotals.NightBlock]? = nil,
        tzOffsetSec: Int = 0
    ) -> [(start: Int, end: Int)] {
        if let blocks = mainNightBlocks {
            return blocks.sorted { $0.start < $1.start }.map { ($0.start, $0.end) }
        }
        let motion = sessions.filter { !$0.hrOnly }
        let pool = motion.isEmpty ? sessions : motion
        guard !pool.isEmpty else { return [] }
        let candidates = pool.enumerated().map { idx, s in
            SleepStageTotals.NightCandidate(
                id: String(idx),
                block: SleepStageTotals.NightBlock(start: s.start, end: s.end),
                edited: false
            )
        }
        if let group = SleepStageTotals.mainNightGroupCandidates(candidates, offsetSec: tzOffsetSec) {
            return group.indices.map { (pool[$0].start, pool[$0].end) }.sorted { $0.start < $1.start }
        }
        guard let primary = primarySession(from: pool, offsetSec: tzOffsetSec) else { return [] }
        return [(primary.start, primary.end)]
    }

    /// Order by timestamp and proven ordinal. Two observations in one second require distinct ordinals.
    static func canonicalSortRR(_ rows: [RRInterval]) -> (sorted: [RRInterval], ambiguous: Bool) {
        guard rows.count > 1 else { return (rows, false) }
        var indexed = rows.enumerated().map { (orig: $0.offset, row: $0.element) }
        indexed.sort { a, b in
            if a.row.ts != b.row.ts { return a.row.ts < b.row.ts }
            let oa = a.row.ord ?? Int.min
            let ob = b.row.ord ?? Int.min
            if oa != ob { return oa < ob }
            return a.orig < b.orig
        }
        var ambiguous = false
        for i in 1..<indexed.count {
            let prev = indexed[i - 1].row
            let cur = indexed[i].row
            if prev.ts == cur.ts && (prev.ord == nil || cur.ord == nil || prev.ord == cur.ord) {
                ambiguous = true
                break
            }
        }
        return (indexed.map(\.row), ambiguous)
    }

    // MARK: - Main Evaluation Entry Point

    /// Evaluate hardware-gated nightly HRV and named decimal RHR (`rhrLow5`, `rhrLow30`).
    package static func evaluate(
        sessions: [SleepSession],
        mainNightBlocks: [SleepStageTotals.NightBlock]? = nil,
        rr: [RRInterval],
        hr: [HRSample],
        mask: Mask = .empty,
        rule: Rule = .ltV1,
        tzOffsetSec: Int = 0,
        quarantinedRRSeconds: [Int] = [],
        evidence: SleepEvidence = SleepEvidence()
    ) -> Outcome {
        if rule.id == Rule.malikV1.id {
            return evaluateLegacyMalik(sessions: sessions, rr: rr, hr: hr, mask: mask, rule: rule)
        }

        // The parts of the main night, when the caller has chosen it: a longer sleep by day is not the night.
        let night = mainNightBlocks.map { blocks in
            sessions.filter { s in blocks.contains { $0.start == s.start && $0.end == s.end } }
        } ?? sessions
        let primary = primarySession(from: night.isEmpty ? sessions : night)
        let fragments = primaryNightFragments(
            sessions: sessions,
            mainNightBlocks: mainNightBlocks,
            tzOffsetSec: tzOffsetSec
        )

        let hrBySec = indexEligibleHRBySecond(hr: hr, mask: mask, rule: rule)
        let rhrEval = evaluateRHR(primary: primary, hr: hr, eligible: hrBySec, mask: mask, rule: rule)

        // 2. Evaluate nightly HRV on primary-night fragments.
        guard !fragments.isEmpty else {
            let audit = emptyAudit(rule: rule, mask: .empty)
            return Outcome(
                hrvMs: nil, hrvReason: .noSession,
                rhrLow5: rhrEval.low5, rhrLow30: rhrEval.low30, rhrReason: rhrEval.reason,
                audit: audit
            )
        }

        let windowSec = max(1, rule.windowSec)

        // Totals across ALL full bins in the primary night group (zero laundering).
        var totalFullBins = 0
        var validBinRmssds: [Double] = []
        var validBinRrMeanSum = 0.0
        var gapAudit = GapAudit()
        var totalN = 0
        var totalA = 0
        var totalObservedNormal = 0
        var totalBeatsUsed = 0
        var totalEctopic = 0
        var totalMissed = 0
        var totalExtra = 0
        var totalLongShort = 0
        var totalRangeRejected = 0
        var totalHwGated = 0
        var totalHrRrMismatch = 0
        var totalFillRejected = 0
        var totalGatedSeconds = 0
        var totalFragSeconds = 0
        var totalEvidenceSeconds = 0
        var anyOverCount = false
        var anyAmbiguousOrder = false
        var anyBinFailedCleanGate = false
        var beatsByTransport: [Int: Int] = [:]

        // For jitter lag-1 ACF (paired diffs across accepted bins) and beat-aligned rrHrRatio.
        var jitterXs: [Double] = []
        var jitterYs: [Double] = []
        var ratioHrPeriodSum = 0.0
        var ratioRrSum = 0.0
        var ratioCount = 0
        let quarantined = quarantinedRRSeconds.sorted()
        let badFrames = evidence.rejectedRRSeconds(quality: rule.gates.contains(.hrQualityBit7Clear),
                                                   contact: rule.gates.contains(.notOnWrist))
        let rejected = evidence.rejectedBeats(rr, from: badFrames)

        for frag in fragments {
            guard frag.end > frag.start else { continue }
            totalFragSeconds += frag.end - frag.start
            totalEvidenceSeconds += mask.evidenceSeconds(in: frag.start, end: frag.end)
            let numBins = (frag.end - frag.start) / windowSec
            guard numBins > 0 else { continue }
            let gridEnd = frag.start + numBins * windowSec
            totalFullBins += numBins
            totalGatedSeconds += mask.gatedSeconds(in: frag.start, end: gridEnd, gates: rule.gates)

            // Filter RR strictly to half-open full-bin grid [frag.start, gridEnd).
            let rawFragRR = rr.filter { $0.ts >= frag.start && $0.ts < gridEnd }
            var quarantineIndex = 0
            if rawFragRR.isEmpty { continue }

            let (fragRR, ambiguous) = canonicalSortRR(rawFragRR)
            if ambiguous { anyAmbiguousOrder = true }

            let stages = sessions.first { $0.start == frag.start && $0.end == frag.end }?.stages ?? []
            var stageIndex = 0
            let gaps = NightlyRrGapAudit.evaluate(fragRR.map { row in
                while stageIndex < stages.count && stages[stageIndex].end <= row.ts { stageIndex += 1 }
                let stage = stageIndex < stages.count && stages[stageIndex].start <= row.ts ? stages[stageIndex].stage : nil
                return .init(timestampSec: Double(row.ts), rrMs: Double(row.rrMs) * rule.rrScale,
                             stratum: stage, ordinal: row.ord)
            })
            gapAudit.observedBeats += gaps.overall.observedBeatCount
            gapAudit.estimatedMissingBeats += gaps.overall.estimatedMissingBeats
            gapAudit.ambiguousEdgeCount += gaps.ambiguousEdgeCount
            gapAudit.mnarRiskFlag = gapAudit.mnarRiskFlag || gaps.mnarRiskFlag

            let mCount = fragRR.count
            var scaledMs = Array(repeating: 0.0, count: mCount)
            var beatBin = Array(repeating: 0, count: mCount)
            var binN = Array(repeating: 0, count: numBins)
            var binA = Array(repeating: 0, count: numBins)
            var binPlausibleSum = Array(repeating: 0.0, count: numBins)
            var binPlausibleMinTs = Array(repeating: Int.max, count: numBins)
            var binPlausibleMaxTs = Array(repeating: Int.min, count: numBins)
            var binPlausibleCount = Array(repeating: 0, count: numBins)

            for i in 0..<mCount {
                let row = fragRR[i]
                let x = Double(row.rrMs) * rule.rrScale
                scaledMs[i] = x
                let b = (row.ts - frag.start) / windowSec
                beatBin[i] = b
                binN[b] += 1
                totalN += 1
                beatsByTransport[row.transport?.rawValue ?? -1, default: 0] += 1
                // Masking must not hide duplicated beat time in the selected raw train.
                if HRVArtefacts.isGrossValid(x) {
                    binPlausibleSum[b] += x
                    binPlausibleCount[b] += 1
                    binPlausibleMinTs[b] = min(binPlausibleMinTs[b], row.ts)
                    binPlausibleMaxTs[b] = max(binPlausibleMaxTs[b], row.ts)
                }
            }

            // Per-second median RR (over non-fill, finite positive intervals) for HR-vs-RR record veto.
            var secMedianRR: [Int: Double] = [:]
            if rule.maxRecordHrRrRelMismatch != nil {
                var secGroups: [Int: [Double]] = [:]
                for i in 0..<mCount {
                    let row = fragRR[i]
                    let hrBpm = hrBySec[row.ts]
                    if rule.rejectRaw500Fill && HardwareQuality.isRawFillBeat(rrMs: row.rrMs, srcChannel: row.srcChannel?.rawValue, sameSecondHrBpm: hrBpm) {
                        continue
                    }
                    let x = scaledMs[i]
                    if HRVArtefacts.isGrossValid(x) {
                        secGroups[row.ts, default: []].append(x)
                    }
                }
                for (t, vals) in secGroups {
                    secMedianRR[t] = HRVArtefacts.exactMedian(vals)
                }
            }

            // Gate each beat on hardware mask, fill signature, and per-second HR-vs-RR veto.
            var admitted = Array(repeating: true, count: mCount)
            for i in 0..<mCount {
                let row = fragRR[i]
                let b = beatBin[i]
                var activeCauses = mask.causes(at: row.ts).intersection(rule.gates)
                let sourceRejected = rejected.contains(SleepEvidence.BeatKey(row))
                if badFrames.contains(row.ts) && !sourceRejected {
                    activeCauses.subtract(evidence.frameCauses(at: row.ts))
                }
                if !activeCauses.isEmpty || sourceRejected {
                    admitted[i] = false
                    totalHwGated += 1
                    binA[b] += 1
                    continue
                }
                let hrBpm = hrBySec[row.ts]
                if rule.rejectRaw500Fill && HardwareQuality.isRawFillBeat(rrMs: row.rrMs, srcChannel: row.srcChannel?.rawValue, sameSecondHrBpm: hrBpm) {
                    admitted[i] = false
                    totalFillRejected += 1
                    binA[b] += 1
                    continue
                }
                if let maxRel = rule.maxRecordHrRrRelMismatch,
                   let bpm = hrBpm,
                   let medRR = secMedianRR[row.ts] {
                    let expectedPeriod = 60_000.0 / Double(bpm)
                    let relErr = abs(expectedPeriod - medRR) / expectedPeriod
                    if relErr > maxRel {
                        admitted[i] = false
                        totalHrRrMismatch += 1
                        binA[b] += 1
                        continue
                    }
                }
            }

            // Per-bin & per-run local pre-correction over-count check (> 1.10).
            var binOverCount = Array(repeating: false, count: numBins)
            for b in 0..<numBins where binPlausibleCount[b] > 0 {
                let spanMs = 1000.0 * Double(binPlausibleMaxTs[b] - binPlausibleMinTs[b] + 1)
                if spanMs > 0.0 && (binPlausibleSum[b] / spanMs) > rule.maxOverCountRatio {
                    binOverCount[b] = true
                    anyOverCount = true
                }
            }

            // Split admitted beats into contiguous runs across rejections and timestamp gaps:
            // break wherever 1000 * (ts[i] - ts[i-1]) > max(3000, x[i] + 2000).
            var binNN = Array(repeating: [Double](), count: numBins)
            var binContig = Array(repeating: [Bool](), count: numBins)
            var binObservedCount = Array(repeating: 0, count: numBins)
            var binObservedSumMs = Array(repeating: 0.0, count: numBins)
            var binLegalPairs = Array(repeating: 0, count: numBins)

            var i = 0
            while i < mCount {
                if !admitted[i] {
                    i += 1
                    continue
                }
                // Build one contiguous run of admitted indices.
                var runOrigIndices: [Int] = [i]
                var runRR: [Double] = [scaledMs[i]]
                i += 1
                while i < mCount && admitted[i] {
                    let prevIdx = runOrigIndices.last!
                    if beatBin[i] != beatBin[prevIdx] {
                        break
                    }
                    let prevTs = fragRR[prevIdx].ts
                    let curTs = fragRR[i].ts
                    while quarantineIndex < quarantined.count && quarantined[quarantineIndex] < prevTs {
                        quarantineIndex += 1
                    }
                    if quarantineIndex < quarantined.count && quarantined[quarantineIndex] <= curTs {
                        break
                    }
                    if fragRR[prevIdx].srcChannel != fragRR[i].srcChannel
                        || fragRR[prevIdx].transport != fragRR[i].transport {
                        break
                    }
                    if curTs - prevTs > 1,
                       mask.gatedSeconds(in: prevTs + 1, end: curTs, gates: rule.gates) > 0 {
                        break
                    }
                    let curX = scaledMs[i]
                    let dtMs = 1000.0 * Double(curTs - prevTs)
                    let gapLimit = max(3000.0, curX + 2000.0)
                    if dtMs > gapLimit {
                        break
                    }
                    runOrigIndices.append(i)
                    runRR.append(curX)
                    i += 1
                }

                // Check uninterrupted timed run (>= 20 observations) for local burst over-count.
                if runOrigIndices.count >= 20 {
                    var rSum = 0.0
                    var rMinTs = Int.max
                    var rMaxTs = Int.min
                    for k in 0..<runOrigIndices.count {
                        let x = runRR[k]
                        if HRVArtefacts.isGrossValid(x) {
                            let t = fragRR[runOrigIndices[k]].ts
                            rSum += x
                            if t < rMinTs { rMinTs = t }
                            if t > rMaxTs { rMaxTs = t }
                        }
                    }
                    if rMaxTs >= rMinTs {
                        let spanMs = 1000.0 * Double(rMaxTs - rMinTs + 1)
                        if spanMs > 0.0 && (rSum / spanMs) > rule.maxOverCountRatio {
                            anyOverCount = true
                            for idxInFrag in runOrigIndices {
                                binOverCount[beatBin[idxInFrag]] = true
                            }
                        }
                    }
                }

                // Run L-T classification + immutable-footprint gap-aware correction over the whole run.
                let cleaned = HRVArtefacts.clean(runRR, dropOnly: rule.dropOnly)
                totalEctopic += cleaned.counts.nEctopic
                totalMissed += cleaned.counts.nMissed
                totalExtra += cleaned.counts.nExtra
                totalLongShort += cleaned.counts.nLongShort
                totalRangeRejected += cleaned.counts.nRangeRejected

                // Attribute each affected original in this run to its own bin's A count.
                for k in 0..<runOrigIndices.count where cleaned.affectedOriginals[k] {
                    let origInFrag = runOrigIndices[k]
                    binA[beatBin[origInFrag]] += 1
                }

                // Attribute surviving beats to their owning bin, preserving contiguity within the bin.
                let nn = cleaned.series.nn
                let contig = cleaned.series.contiguous
                let origMap = cleaned.series.originalIndices
                let isObs = cleaned.isObserved

                for k in 0..<nn.count {
                    let origInFrag = runOrigIndices[origMap[k]]
                    let b = beatBin[origInFrag]
                    let isContigInBin: Bool
                    if binNN[b].isEmpty {
                        isContigInBin = false
                    } else if k > 0 && contig[k] && beatBin[runOrigIndices[origMap[k - 1]]] == b {
                        isContigInBin = true
                    } else {
                        isContigInBin = false
                    }
                    binNN[b].append(nn[k])
                    binContig[b].append(isContigInBin)
                    if isContigInBin { binLegalPairs[b] += 1 }
                    if isObs[k] {
                        binObservedCount[b] += 1
                        binObservedSumMs[b] += nn[k]
                        totalObservedNormal += 1
                    }

                    // Keep the unit check on observed intervals, not reconstructed beats.
                    if isObs[k], let bpm = hrBySec[fragRR[origInFrag].ts] {
                        ratioHrPeriodSum += (60_000.0 / Double(bpm))
                        ratioRrSum += nn[k]
                        ratioCount += 1
                    }
                }
            }

            // Collect per-bin HR means for window-level HR-vs-RR check.
            var binHrSum = Array(repeating: 0, count: numBins)
            var binHrCount = Array(repeating: 0, count: numBins)
            for (t, bpm) in hrBySec where t >= frag.start && t < gridEnd {
                let b = (t - frag.start) / windowSec
                binHrSum[b] += bpm
                binHrCount[b] += 1
            }

            // Evaluate per-bin qualification gates.
            for b in 0..<numBins {
                totalA += binA[b]
                guard binN[b] > 0 else { continue }
                guard !binOverCount[b] else { continue }

                // Exact integer artefact cap: A * den <= N * num.
                let capOk = Int64(binA[b]) * Int64(rule.maxWindowArtefactDen)
                    <= Int64(binN[b]) * Int64(rule.maxWindowArtefactNum)
                guard capOk else { continue }

                guard binObservedCount[b] >= rule.minCleanBeats,
                      binLegalPairs[b] >= rule.minLegalPairs,
                      binObservedSumMs[b] >= rule.minNormalSumMs else {
                    anyBinFailedCleanGate = true
                    continue
                }

                // Optional per-window HR-vs-RR agreement check.
                if let maxDiffBpm = rule.hrRrMaxDisagreementBpm,
                   binHrCount[b] > 0,
                   !binNN[b].isEmpty {
                    let meanNN = binNN[b].reduce(0.0, +) / Double(binNN[b].count)
                    let meanHR = Double(binHrSum[b]) / Double(binHrCount[b])
                    if meanNN > 0.0 && abs((60_000.0 / meanNN) - meanHR) > maxDiffBpm {
                        anyBinFailedCleanGate = true
                        continue
                    }
                }

                if let rmssd = HRVAnalyzer.rmssdGapAware(binNN[b], binContig[b]) {
                    validBinRmssds.append(rmssd)
                    validBinRrMeanSum += binNN[b].reduce(0, +) / Double(binNN[b].count)
                    totalBeatsUsed += binNN[b].count
                    // Collect paired successive diffs within runs for jitter lag-1 ACF.
                    let bNN = binNN[b]
                    let bC = binContig[b]
                    if bNN.count >= 3 {
                        for idxDiff in 1..<(bNN.count - 1) {
                            if bC[idxDiff] && bC[idxDiff + 1] {
                                jitterXs.append(bNN[idxDiff] - bNN[idxDiff - 1])
                                jitterYs.append(bNN[idxDiff + 1] - bNN[idxDiff])
                            }
                        }
                    }
                }
            }
        }

        let artefactFraction = totalN > 0 ? Double(totalA) / Double(totalN) : 0.0
        let maskCoverage = totalFragSeconds > 0 ? Double(totalEvidenceSeconds) / Double(totalFragSeconds) : 0
        let jitterR1 = HRVArtefacts.pearson(jitterXs, jitterYs)
        let rrHrRatio = (ratioCount > 0 && ratioRrSum > 0.0) ? (ratioHrPeriodSum / ratioRrSum) : nil

        let audit = Audit(
            ruleId: rule.id,
            ruleVersion: rule.version,
            rrScale: rule.rrScale,
            beatsIn: totalN,
            beatsUsed: totalBeatsUsed,
            affectedOriginals: totalA,
            artefactFraction: artefactFraction,
            nEctopic: totalEctopic,
            nMissed: totalMissed,
            nExtra: totalExtra,
            nLongShort: totalLongShort,
            nRangeRejected: totalRangeRejected,
            nHardwareGated: totalHwGated,
            nHrRrMismatch: totalHrRrMismatch,
            nFillRejected: totalFillRejected,
            windowsValid: validBinRmssds.count,
            windowsTotal: totalFullBins,
            gatedSeconds: totalGatedSeconds,
            maskCoverage: maskCoverage,
            bit7ClearSeconds: mask.bit7ClearSeconds,
            wristOffSeconds: mask.wristOffSeconds,
            opticalMarker128Seconds: mask.opticalMarker128Seconds,
            opticalInconsistentSeconds: mask.opticalInconsistentSeconds,
            notOnWristSeconds: mask.notOnWristSeconds,
            jitterR1: jitterR1,
            rrHrRatio: rrHrRatio,
            beatsByTransport: beatsByTransport
        )

        // Night-level qualification in fixed deterministic precedence order.
        let hrvMs: Double?
        let hrvReason: Reason

        if totalFullBins == 0 {
            hrvMs = nil
            hrvReason = .underCoverage
        } else if totalN == 0 {
            hrvMs = nil
            hrvReason = .noRR
        } else if anyAmbiguousOrder {
            hrvMs = nil
            hrvReason = .ambiguousOrder
        } else if anyOverCount {
            hrvMs = nil
            hrvReason = .overCount
        } else if totalHwGated == totalN
                    || Int64(totalHwGated) * Int64(rule.maxNightArtefactDen)
                        > Int64(totalN) * Int64(rule.maxNightArtefactNum) {
            hrvMs = nil
            hrvReason = .hardwareGated
        } else if Int64(totalA) * Int64(rule.maxNightArtefactDen)
                    > Int64(totalN) * Int64(rule.maxNightArtefactNum) {
            hrvMs = nil
            hrvReason = .artefactCap
        } else if validBinRmssds.isEmpty || validBinRmssds.count < rule.minValidWindows {
            hrvMs = nil
            if validBinRmssds.isEmpty && anyBinFailedCleanGate {
                hrvReason = .tooFewCleanBeats
            } else if totalFullBins < rule.minValidWindows {
                hrvReason = .underCoverage
            } else {
                hrvReason = .tooFewWindows
            }
        } else if rule.requireHalfFullBins && (2 * validBinRmssds.count < totalFullBins) {
            hrvMs = nil
            hrvReason = .underCoverage
        } else {
            hrvMs = validBinRmssds.reduce(0.0, +) / Double(validBinRmssds.count)
            hrvReason = .ok
        }

        var outcome = Outcome(
            hrvMs: hrvMs,
            hrvReason: hrvReason,
            rhrLow5: rhrEval.low5,
            rhrLow30: rhrEval.low30,
            rhrReason: rhrEval.reason,
            audit: audit
        )
        outcome.matchedMeanRrMs = hrvMs == nil ? nil : validBinRrMeanSum / Double(validBinRmssds.count)
        outcome.gapAudit = gapAudit
        return outcome
    }

    // MARK: - Named Decimal RHR Evaluation (rhr_low5 & rhr_low30)

    private struct RHREval {
        let low5: Double?
        let low30: Double?
        let reason: Reason
    }

    /// Build a map of eligible integer second -> bpm (excluding masked seconds, out-of-range bpm,
    /// and conflicting duplicate timestamps with different bpm values).
    private static func indexEligibleHRBySecond(
        hr: [HRSample],
        mask: Mask,
        rule: Rule
    ) -> [Int: Int] {
        var bpmByTs: [Int: Int] = [:]
        var conflicted: Set<Int> = []
        for s in hr {
            guard mask.causes(at: s.ts).intersection(rule.gates).isEmpty else { continue }
            if conflicted.contains(s.ts) { continue }
            if let existing = bpmByTs[s.ts] {
                if existing != s.bpm {
                    bpmByTs.removeValue(forKey: s.ts)
                    conflicted.insert(s.ts)
                }
            } else {
                bpmByTs[s.ts] = s.bpm
            }
        }
        return bpmByTs.filter { rule.hrMinBpm <= $0.value && $0.value <= rule.hrMaxBpm }
    }

    private static func evaluateRHR(
        primary: SleepSession?,
        hr: [HRSample],
        eligible: [Int: Int],
        mask: Mask,
        rule: Rule
    ) -> RHREval {
        guard let session = primary else {
            return RHREval(low5: nil, low30: nil, reason: .noSession)
        }
        let windowSec = max(1, rule.windowSec)
        let numBins = session.end > session.start ? (session.end - session.start) / windowSec : 0
        guard numBins > 0 else {
            return RHREval(low5: nil, low30: nil, reason: .underCoverage)
        }
        let gridEnd = session.start + numBins * windowSec

        var rawInGridCount = 0
        var maskedInGridCount = 0
        for sample in hr where sample.ts >= session.start && sample.ts < gridEnd {
            rawInGridCount += 1
            if !mask.causes(at: sample.ts).intersection(rule.gates).isEmpty { maskedInGridCount += 1 }
        }

        if rawInGridCount == 0 {
            return RHREval(low5: nil, low30: nil, reason: .noRR)
        }
        if maskedInGridCount == rawInGridCount {
            return RHREval(low5: nil, low30: nil, reason: .hardwareGated)
        }

        var binSum = Array(repeating: Int64(0), count: numBins)
        var binCount = Array(repeating: Int64(0), count: numBins)
        var binQualifies = Array(repeating: false, count: numBins)
        for (ts, bpm) in eligible where ts >= session.start && ts < gridEnd {
            let bin = (ts - session.start) / windowSec
            binCount[bin] += 1
            binSum[bin] += Int64(bpm)
        }

        // rhr_low5: smallest qualifying 5-min bin mean via exact 64-bit integer cross-multiplication.
        var best5Sum: Int64 = 0
        var best5Count: Int64 = 0
        var has5 = false

        for b in 0..<numBins {
            let cnt = binCount[b]
            if cnt > 0 && cnt >= Int64(rule.rhrMinBinSamples) {
                let s = binSum[b]
                binQualifies[b] = true
                // Strict `<` so ties keep earliest start.
                if !has5 || (s * best5Count < best5Sum * cnt) {
                    best5Sum = s
                    best5Count = cnt
                    has5 = true
                }
            }
        }

        let low5: Double? = has5 ? (Double(best5Sum) / Double(best5Count)) : nil

        // rhr_low30: smallest pooled sum/count over `rhrLongWindowBins` (6) consecutive qualifying bins.
        let runLen = max(1, rule.rhrLongWindowBins)
        var best30Sum: Int64 = 0
        var best30Count: Int64 = 0
        var has30 = false

        if numBins >= runLen {
            for startBin in 0...(numBins - runLen) {
                var allOk = true
                var s: Int64 = 0
                var c: Int64 = 0
                for j in startBin..<(startBin + runLen) {
                    if !binQualifies[j] {
                        allOk = false
                        break
                    }
                    s += binSum[j]
                    c += binCount[j]
                }
                if allOk && c > 0 {
                    // Strict `<` so ties keep earliest start.
                    if !has30 || (s * best30Count < best30Sum * c) {
                        best30Sum = s
                        best30Count = c
                        has30 = true
                    }
                }
            }
        }

        let low30: Double? = has30 ? (Double(best30Sum) / Double(best30Count)) : nil
        let reason: Reason = has30 ? .ok : .underCoverage
        return RHREval(low5: low5, low30: low30, reason: reason)
    }

    // MARK: - Legacy Malik Rule Bridge

    private static func evaluateLegacyMalik(
        sessions: [SleepSession],
        rr: [RRInterval],
        hr: [HRSample],
        mask: Mask,
        rule: Rule
    ) -> Outcome {
        guard let primary = primarySession(from: sessions) else {
            return Outcome(
                hrvMs: nil, hrvReason: .noSession,
                rhrLow5: nil, rhrLow30: nil, rhrReason: .noSession,
                audit: emptyAudit(rule: rule, mask: mask)
            )
        }
        let sortedRR = canonicalSortRR(rr).sorted
        let hrv = SleepStager.sessionAvgHRV(start: primary.start, end: primary.end, rr: sortedRR)
        let rhrInt = SleepStager.sessionRestingHR(start: primary.start, end: primary.end, hr: hr)
        let rhrVal = rhrInt.map(Double.init)
        let overCounted = SleepStager.sessionHrvOverCounted(start: primary.start, end: primary.end, rr: sortedRR)
        let hrvReason: Reason = hrv != nil ? .ok : (overCounted ? .overCount : .tooFewCleanBeats)
        let rhrReason: Reason = rhrVal != nil ? .ok : .noRR
        return Outcome(
            hrvMs: hrv,
            hrvReason: hrvReason,
            rhrLow5: rhrVal,
            rhrLow30: nil,
            rhrReason: rhrReason,
            audit: emptyAudit(rule: rule, mask: mask)
        )
    }

    private static func emptyAudit(rule: Rule, mask: Mask) -> Audit {
        Audit(
            ruleId: rule.id,
            ruleVersion: rule.version,
            rrScale: rule.rrScale,
            beatsIn: 0,
            beatsUsed: 0,
            affectedOriginals: 0,
            artefactFraction: 0.0,
            nEctopic: 0,
            nMissed: 0,
            nExtra: 0,
            nLongShort: 0,
            nRangeRejected: 0,
            nHardwareGated: 0,
            nHrRrMismatch: 0,
            nFillRejected: 0,
            windowsValid: 0,
            windowsTotal: 0,
            gatedSeconds: 0,
            maskCoverage: mask.totalSeconds > 0 ? Double(mask.evidenceSeconds) / Double(mask.totalSeconds) : 0.0,
            bit7ClearSeconds: mask.bit7ClearSeconds,
            wristOffSeconds: mask.wristOffSeconds,
            opticalMarker128Seconds: mask.opticalMarker128Seconds,
            opticalInconsistentSeconds: mask.opticalInconsistentSeconds,
            notOnWristSeconds: mask.notOnWristSeconds,
            jitterR1: nil,
            rrHrRatio: nil,
            beatsByTransport: [:]
        )
    }
}
