import Foundation

// HRVArtefacts.swift — Clean-room Lipponen & Tarvainen (2019) beat-interval artefact classifier
// and gap-aware corrector.
//
// Published reference (clean-room implementation directly from the published equations; no
// third-party code copied):
//   Lipponen J.A., Tarvainen M.P., "A robust algorithm for heart rate variability time series
//   artefact correction using novel beat classification", J. Med. Eng. Technol. 43(3):173–181,
//   2019 (DOI: 10.1080/03091902.2019.1640306).
//
// Equation summary (single contiguous hardware-qualified run x[0..n-1] in ms):
//   - Gross physical pre-screen: non-finite, <= 0, < 150 ms, or > 4000 ms break the run before
//     threshold estimation. Final physiological NN gate is [300, 2000] ms AFTER classification
//     and bounded repair so 2200 ms missed beats and [400, 600] ms extra-beat pairs can be
//     classified and repaired cleanly.
//   - Eq. (1): d[i] = x[i] - x[i-1] (i > 0); d[0] = (x[n-1] - x[0]) / (n - 1) for n >= 2 else 0.
//   - Eq. (2): Th1[i] = 5.2 * QD(|d|) over centered clipped 91-beat neighborhood (i-45...i+45),
//              QD = (Q75 - Q25) / 2 using exact linear-interpolation quantiles; D[i] = d[i] / Th1[i].
//   - Eq. (3)-(5): m[i] = median(x[max(0,i-5)...min(n-1,i+5)]) (11-beat centered clipped window);
//                  e[i] = x[i] - m[i], doubled if negative;
//                  Th2[i] = 5.2 * QD(|e|) over centered clipped 91-beat neighborhood;
//                  Z[i] = e[i] / Th2[i].
//   - Homogeneous quantized-series floor (explicit Goose policy): when Th1_raw == 0 or Th2_raw == 0,
//     substitute m[i] / 100.0 (eliminates 0/0 NaN/Inf on flat series while keeping constant series
//     100% normal).
//   - Subspaces S1/S2 (c1 = 0.13, c2 = 0.17, strict inequalities):
//       S12[i] = max(D[i-1], D[i+1]) if D[i] > 0 else (min(D[i-1], D[i+1]) if D[i] < 0 else 0)
//       S22[i] = min(D[i+1], D[i+2]) if D[i] >= 0 else max(D[i+1], D[i+2])
//   - Single-pass ascending decision order on interior indices 2...(n-3) (runs with n < 5 skip L-T):
//       1) Ectopic: (D[i] > 1 && S12[i] < -c1*D[i] - c2) || (D[i] < -1 && S12[i] > -c1*D[i] + c2)
//       2) Long/short/missed/extra on j = i, plus look-ahead j = i+1 iff i+1 <= n-3 && |D[i+1]| < |D[i+2]|:
//            L_j = (D[j] > 1 && S22[j] < -1), S_j = (D[j] < -1 && S22[j] > 1)
//            Extra  first: S_j && j+1 < n && |x[j] + x[j+1] - m[j]| < Th2[j] (reserves j+1)
//            Missed next:  L_j && |x[j]/2 - m[j]| < Th2[j]
//            Else long / short (by L_j / S_j, or sign of x[j] - m[j] when |Z[j]| > 3).
//   - Immutable-footprint gap-aware correction:
//       - Missed [i] -> [x[i]/2, x[i]/2] (contiguous, elapsed-time conserving)
//       - Extra [i, i+1] -> [x[i] + x[i+1]] (contiguous, elapsed-time conserving)
//       - Ectopic/long/short [i, i+1] -> [(x[i]+x[i+1])/2, (x[i]+x[i+1])/2] ONLY iff both originals
//         are in-run, |(x[i]+x[i+1])/2 - m[i]| < Th2[i], bounded on each side by an unflagged
//         in-range observed beat, and all emitted intervals lie in [300, 2000] ms.
//       - Overlapping or adjacent footprints (no intervening unflagged observed beat) drop their
//         union and set contiguous = false on the next surviving beat.
//
// Kotlin twin: `com.noop.analytics.HrvArtefacts`.

public enum HRVArtefacts {

    // MARK: - Constants (pinned identically in Swift & Kotlin)

    /// Gross physical pre-screen lower bound (ms) before L-T threshold estimation.
    public static let grossMinMs: Double = 150.0
    /// Gross physical pre-screen upper bound (ms) before L-T threshold estimation.
    public static let grossMaxMs: Double = 4000.0
    /// Final physiological NN lower bound (ms).
    public static let nnMinMs: Double = 300.0
    /// Final physiological NN upper bound (ms).
    public static let nnMaxMs: Double = 2000.0
    /// Minimum contiguous run length required for L-T classification.
    public static let minRunLength: Int = 5
    /// Half-width of the 11-beat centered local-median window (i-5 ... i+5).
    public static let medianRadius: Int = 5
    /// Half-width of the 91-beat centered quartile-deviation neighborhood (i-45 ... i+45).
    public static let thresholdRadius: Int = 45
    /// Adaptive threshold multiplier (Lipponen & Tarvainen 2019, alpha = 5.2).
    public static let alpha: Double = 5.2
    /// Ectopic subspace slope constant c1 (Lipponen & Tarvainen 2019).
    public static let c1: Double = 0.13
    /// Ectopic subspace intercept constant c2 (Lipponen & Tarvainen 2019).
    public static let c2: Double = 0.17
    /// Median-deviation z-score threshold for long/short beats.
    public static let zThreshold: Double = 3.0

    // MARK: - Types

    /// Per-beat classification label. Raw values are part of the dual-side parity contract.
    public enum BeatClass: Int, Codable, Equatable, Sendable {
        case normal = 0
        case ectopic = 1
        case missed = 2
        case extra = 3
        case long = 4
        case short = 5
        case extraConsumed = 6
        case rangeRejected = 7
    }

    /// Exact accounting of artefact classes and distinct affected originals.
    public struct Counts: Codable, Equatable, Sendable {
        public let nInput: Int
        public let nObservedNormal: Int
        public let nReconstructed: Int
        public let nEctopic: Int
        public let nMissed: Int
        public let nExtra: Int
        public let nLongShort: Int
        public let nRangeRejected: Int
        /// Distinct original indices in `0..<nInput` that were dropped or touched by a repair.
        public let affectedOriginalCount: Int

        public init(
            nInput: Int,
            nObservedNormal: Int,
            nReconstructed: Int,
            nEctopic: Int,
            nMissed: Int,
            nExtra: Int,
            nLongShort: Int,
            nRangeRejected: Int,
            affectedOriginalCount: Int
        ) {
            self.nInput = nInput
            self.nObservedNormal = nObservedNormal
            self.nReconstructed = nReconstructed
            self.nEctopic = nEctopic
            self.nMissed = nMissed
            self.nExtra = nExtra
            self.nLongShort = nLongShort
            self.nRangeRejected = nRangeRejected
            self.affectedOriginalCount = affectedOriginalCount
        }
    }

    /// Output of `correct(_:classes:)` / `clean(_:)`: reuses `HRVAnalyzer.CleanSeries` so
    /// `rmssdGapAware`, `pnn50GapAware`, and `sdnnRaw` consume it directly.
    public struct CleanResult: Equatable, Sendable {
        public let series: HRVAnalyzer.CleanSeries
        /// Parallel to `series.nn`: true for untouched observed normal beats, false for synthetic
        /// beats emitted by missed/extra/midpoint repair.
        public let isObserved: [Bool]
        /// Per-input-index classification labels.
        public let classes: [BeatClass]
        /// Per-input-index indicator of whether the original beat was dropped or touched by repair.
        public let affectedOriginals: [Bool]
        public let counts: Counts
    }

    /// Computed feature vectors for a single gross-valid contiguous run.
    public struct Features: Equatable, Sendable {
        public let d: [Double]
        public let m: [Double]
        public let e: [Double]
        public let th1: [Double]
        public let th2: [Double]
        public let D: [Double]
        public let Z: [Double]
    }

    // MARK: - Exact Deterministic Quantile & Median Kernels

    /// Exact sorted linear-interpolation quantile:
    /// `h = Double(len - 1) * p`, `q = v[floor(h)] + (h - floor(h)) * (v[ceil(h)] - v[floor(h)])`.
    /// Assumes `values` is non-empty and finite.
    public static func linearQuantile(_ values: [Double], p: Double) -> Double {
        precondition(!values.isEmpty, "linearQuantile requires non-empty input")
        let sorted = values.sorted()
        return linearQuantileSorted(sorted, p: p)
    }

    private static func linearQuantileSorted(_ sorted: [Double], p: Double) -> Double {
        let n = sorted.count
        if n == 1 { return sorted[0] }
        let h = Double(n - 1) * p
        let lo = Int(h.rounded(.down))
        let hi = Int(h.rounded(.up))
        if lo == hi { return sorted[lo] }
        return sorted[lo] + (h - Double(lo)) * (sorted[hi] - sorted[lo])
    }

    /// Exact arithmetic-midpoint median over a non-empty array of finite values.
    public static func exactMedian(_ values: [Double]) -> Double {
        precondition(!values.isEmpty, "exactMedian requires non-empty input")
        let sorted = values.sorted()
        let n = sorted.count
        let mid = n / 2
        if n % 2 == 1 {
            return sorted[mid]
        }
        return (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    /// True iff `x` passes the gross physical pre-screen `[150, 4000] ms` and is finite.
    @inline(__always)
    public static func isGrossValid(_ x: Double) -> Bool {
        x.isFinite && x >= grossMinMs && x <= grossMaxMs
    }

    /// True iff `x` passes the final physiological NN gate `[300, 2000] ms` and is finite.
    @inline(__always)
    public static func isFinalNNValid(_ x: Double) -> Bool {
        x.isFinite && x >= nnMinMs && x <= nnMaxMs
    }

    // MARK: - Feature & Adaptive Threshold Computation

    /// Compute L-T features (`d`, `m`, `e`, `th1`, `th2`, `D`, `Z`) over a single contiguous
    /// gross-valid run `x[0..n-1]`.
    public static func computeFeatures(_ x: [Double]) -> Features {
        let n = x.count
        if n == 0 {
            return Features(d: [], m: [], e: [], th1: [], th2: [], D: [], Z: [])
        }

        // d[i] = x[i] - x[i-1] for i > 0; d[0] = (x[n-1] - x[0]) / (n - 1) for n >= 2 else 0.
        var d = Array(repeating: 0.0, count: n)
        if n >= 2 {
            d[0] = (x[n - 1] - x[0]) / Double(n - 1)
            for i in 1..<n {
                d[i] = x[i] - x[i - 1]
            }
        }

        // m[i] = median(x[max(0, i-5)...min(n-1, i+5)])
        // e[i] = x[i] - m[i]; if e[i] < 0, multiply by 2.0
        var m = Array(repeating: 0.0, count: n)
        var e = Array(repeating: 0.0, count: n)
        var absD = Array(repeating: 0.0, count: n)
        var absE = Array(repeating: 0.0, count: n)
        var medBuf: [Double] = []
        medBuf.reserveCapacity(2 * medianRadius + 1)

        for i in 0..<n {
            let lo = max(0, i - medianRadius)
            let hi = min(n - 1, i + medianRadius)
            medBuf.removeAll(keepingCapacity: true)
            for k in lo...hi { medBuf.append(x[k]) }
            medBuf.sort()
            let mid = medBuf.count / 2
            let mi = medBuf.count.isMultiple(of: 2) ? (medBuf[mid - 1] + medBuf[mid]) / 2.0 : medBuf[mid]
            m[i] = mi
            let rawE = x[i] - mi
            let ei = rawE < 0.0 ? rawE * 2.0 : rawE
            e[i] = ei
            absD[i] = abs(d[i])
            absE[i] = abs(ei)
        }

        // Centered clipped 91-beat neighborhood for th1 and th2.
        var th1 = Array(repeating: 0.0, count: n)
        var th2 = Array(repeating: 0.0, count: n)
        var D = Array(repeating: 0.0, count: n)
        var Z = Array(repeating: 0.0, count: n)
        var winBuf: [Double] = []
        winBuf.reserveCapacity(2 * thresholdRadius + 1)

        for i in 0..<n {
            let lo = max(0, i - thresholdRadius)
            let hi = min(n - 1, i + thresholdRadius)

            winBuf.removeAll(keepingCapacity: true)
            for k in lo...hi { winBuf.append(absD[k]) }
            winBuf.sort()
            let qd1 = (linearQuantileSorted(winBuf, p: 0.75) - linearQuantileSorted(winBuf, p: 0.25)) / 2.0
            let rawTh1 = alpha * qd1
            let effTh1 = rawTh1 > 0.0 ? rawTh1 : (m[i] / 100.0)
            th1[i] = effTh1

            winBuf.removeAll(keepingCapacity: true)
            for k in lo...hi { winBuf.append(absE[k]) }
            winBuf.sort()
            let qd2 = (linearQuantileSorted(winBuf, p: 0.75) - linearQuantileSorted(winBuf, p: 0.25)) / 2.0
            let rawTh2 = alpha * qd2
            let effTh2 = rawTh2 > 0.0 ? rawTh2 : (m[i] / 100.0)
            th2[i] = effTh2

            D[i] = effTh1 > 0.0 ? (d[i] / effTh1) : 0.0
            Z[i] = effTh2 > 0.0 ? (e[i] / effTh2) : 0.0
        }

        return Features(d: d, m: m, e: e, th1: th1, th2: th2, D: D, Z: Z)
    }

    // MARK: - Classification

    /// Classify an RR series (ms). Gross physical outliers (`!isFinite || < 150 || > 4000`) are
    /// marked `.rangeRejected` and break the series into independent contiguous sub-runs before
    /// threshold estimation.
    public static func classify(_ rr: [Double]) -> [BeatClass] {
        let n = rr.count
        guard n > 0 else { return [] }
        var out = Array(repeating: BeatClass.normal, count: n)
        var idx = 0
        while idx < n {
            if !isGrossValid(rr[idx]) {
                out[idx] = .rangeRejected
                idx += 1
                continue
            }
            let runStart = idx
            while idx < n && isGrossValid(rr[idx]) {
                idx += 1
            }
            let runSlice = Array(rr[runStart..<idx])
            let runClasses = classifyContiguousRun(runSlice)
            for k in 0..<runClasses.count {
                out[runStart + k] = runClasses[k]
            }
        }
        return out
    }

    /// Classify a single gross-valid contiguous run `x[0..n-1]`.
    /// Runs with `n < 5` skip L-T classification (all `.normal`); edge indices `0, 1, n-2, n-1`
    /// are never classified.
    public static func classifyContiguousRun(_ x: [Double]) -> [BeatClass] {
        let n = x.count
        var classes = Array(repeating: BeatClass.normal, count: n)
        guard n >= minRunLength else { return classes }

        let feat = computeFeatures(x)
        let D = feat.D
        let Z = feat.Z
        let m = feat.m
        let th2 = feat.th2

        @inline(__always)
        func s12(_ i: Int) -> Double {
            if D[i] > 0.0 { return max(D[i - 1], D[i + 1]) }
            if D[i] < 0.0 { return min(D[i - 1], D[i + 1]) }
            return 0.0
        }

        @inline(__always)
        func s22(_ i: Int) -> Double {
            if D[i] >= 0.0 { return min(D[i + 1], D[i + 2]) }
            return max(D[i + 1], D[i + 2])
        }

        @inline(__always)
        func classifyLongShortBranch(_ j: Int) {
            if classes[j] != .normal { return }
            let lj = D[j] > 1.0 && s22(j) < -1.0
            let sj = D[j] < -1.0 && s22(j) > 1.0
            let medOnly = abs(Z[j]) > zThreshold
            if !lj && !sj && !medOnly { return }

            // Extra first (reserves j+1 as consumed).
            if sj && j + 1 < n && classes[j + 1] == .normal && abs(x[j] + x[j + 1] - m[j]) < th2[j] {
                classes[j] = .extra
                classes[j + 1] = .extraConsumed
                return
            }
            // Missed next.
            if lj && abs(x[j] / 2.0 - m[j]) < th2[j] {
                classes[j] = .missed
                return
            }
            // Otherwise long or short.
            if lj {
                classes[j] = .long
            } else if sj {
                classes[j] = .short
            } else if x[j] - m[j] > 0.0 {
                classes[j] = .long
            } else if x[j] - m[j] < 0.0 {
                classes[j] = .short
            }
        }

        // Single-pass ascending scan over interior indices 2 ... n-3.
        var i = 2
        while i <= n - 3 {
            if classes[i] != .normal {
                i += 1
                continue
            }
            if abs(D[i]) <= 1.0 {
                i += 1
                continue
            }

            let s12i = s12(i)
            let isEctopic = (D[i] > 1.0 && s12i < -c1 * D[i] - c2)
                || (D[i] < -1.0 && s12i > -c1 * D[i] + c2)
            if isEctopic {
                classes[i] = .ectopic
                i += 1
                continue
            }

            // Evaluate j = i on the long/short branch.
            classifyLongShortBranch(i)

            // Look-ahead j = i+1 iff i+1 <= n-3 && |D[i+1]| < |D[i+2]|.
            // Never overwrite a prior label (including extraConsumed).
            if i + 1 <= n - 3 && classes[i + 1] == .normal && abs(D[i + 1]) < abs(D[i + 2]) {
                classifyLongShortBranch(i + 1)
                i += 2
            } else {
                i += 1
            }
        }

        return classes
    }

    // MARK: - Immutable-Footprint Gap-Aware Correction

    private struct Footprint {
        let start: Int
        let end: Int            // inclusive index within sub-run
        let kind: BeatClass     // .missed, .extra, .ectopic, .long, .short
        let anchor: Int
    }

    /// Classify and apply immutable-footprint gap-aware correction to `rr` (ms).
    public static func clean(_ rr: [Double], dropOnly: Bool = false) -> CleanResult {
        let classes = classify(rr)
        return correct(rr, classes: classes, dropOnly: dropOnly)
    }

    /// Apply immutable-footprint gap-aware correction to `rr` given precomputed `classes`.
    /// Gross physical outliers (`!isGrossValid`) break the input into sub-runs so no repair or
    /// successive difference crosses a gross reject.
    public static func correct(
        _ rr: [Double],
        classes inputClasses: [BeatClass],
        dropOnly: Bool = false
    ) -> CleanResult {
        precondition(rr.count == inputClasses.count, "rr and classes must have the same length")
        let n = rr.count
        if n == 0 {
            return CleanResult(
                series: HRVAnalyzer.CleanSeries(nn: [], contiguous: [], originalIndices: []),
                isObserved: [],
                classes: [],
                affectedOriginals: [],
                counts: Counts(
                    nInput: 0, nObservedNormal: 0, nReconstructed: 0,
                    nEctopic: 0, nMissed: 0, nExtra: 0, nLongShort: 0,
                    nRangeRejected: 0, affectedOriginalCount: 0
                )
            )
        }

        var outNN: [Double] = []
        var outContig: [Bool] = []
        var outOrigIdx: [Int] = []
        var outObserved: [Bool] = []
        outNN.reserveCapacity(n)
        outContig.reserveCapacity(n)
        outOrigIdx.reserveCapacity(n)
        outObserved.reserveCapacity(n)

        var affected = Array(repeating: false, count: n)
        var effectiveClasses = inputClasses

        var nObservedNormal = 0
        var nReconstructed = 0
        var nEctopic = 0
        var nMissed = 0
        var nExtra = 0
        var nLongShort = 0
        var nRangeRejected = 0

        var idx = 0
        while idx < n {
            if !isGrossValid(rr[idx]) || inputClasses[idx] == .rangeRejected {
                effectiveClasses[idx] = .rangeRejected
                affected[idx] = true
                nRangeRejected += 1
                idx += 1
                continue
            }

            let runStart = idx
            while idx < n && isGrossValid(rr[idx]) && inputClasses[idx] != .rangeRejected {
                idx += 1
            }
            let runLen = idx - runStart
            let subX = Array(rr[runStart..<idx])
            let subC = Array(inputClasses[runStart..<idx])

            // Tally L-T class counts within this sub-run.
            for k in 0..<runLen {
                switch subC[k] {
                case .ectopic: nEctopic += 1
                case .missed: nMissed += 1
                case .extra: nExtra += 1
                case .long, .short: nLongShort += 1
                case .normal, .extraConsumed, .rangeRejected: break
                }
            }
            var features: Features?

            // 1. Build all candidate footprints before any mutation.
            var footprints: [Footprint] = []
            for k in 0..<runLen {
                switch subC[k] {
                case .missed:
                    footprints.append(Footprint(start: k, end: k, kind: .missed, anchor: k))
                case .extra:
                    let endIdx = min(runLen - 1, k + 1)
                    footprints.append(Footprint(start: k, end: endIdx, kind: .extra, anchor: k))
                case .ectopic, .long, .short:
                    let endIdx = min(runLen - 1, k + 1)
                    footprints.append(Footprint(start: k, end: endIdx, kind: subC[k], anchor: k))
                case .normal, .extraConsumed, .rangeRejected:
                    break
                }
            }

            // Mark every index covered by any footprint.
            var inAnyFootprint = Array(repeating: false, count: runLen)
            for fp in footprints {
                for k in fp.start...fp.end { inAnyFootprint[k] = true }
            }

            // 2. Group overlapping or adjacent footprints (lacking an intervening unflagged beat).
            enum GroupAction {
                case repair([Double], [Int])  // emitted values and corresponding sub-run original indices
                case drop
            }
            struct Group {
                let start: Int
                let end: Int
                let action: GroupAction
            }

            var groups: [Group] = []
            var fIdx = 0
            while fIdx < footprints.count {
                let gStart = footprints[fIdx].start
                var gEnd = footprints[fIdx].end
                var count = 1
                while fIdx + count < footprints.count && footprints[fIdx + count].start <= gEnd + 1 {
                    gEnd = max(gEnd, footprints[fIdx + count].end)
                    count += 1
                }

                let action: GroupAction
                if count > 1 || dropOnly {
                    // Ambiguous overlapping/adjacent group or drop-only mode: drop union.
                    action = .drop
                } else {
                    let fp = footprints[fIdx]
                    switch fp.kind {
                    case .missed:
                        let half = subX[fp.anchor] / 2.0
                        action = isFinalNNValid(half) ? .repair([half, half], [fp.anchor, fp.anchor]) : .drop
                    case .extra where fp.end == fp.anchor + 1:
                        let merged = subX[fp.anchor] + subX[fp.end]
                        action = isFinalNNValid(merged) ? .repair([merged], [fp.end]) : .drop
                    case .ectopic, .long, .short:
                        if fp.end == fp.anchor + 1,
                           fp.start > 0, fp.end + 1 < runLen,
                           subC[fp.start - 1] == .normal, subC[fp.end + 1] == .normal,
                           !inAnyFootprint[fp.start - 1], !inAnyFootprint[fp.end + 1],
                           isFinalNNValid(subX[fp.start - 1]), isFinalNNValid(subX[fp.end + 1]) {
                            let feat = features ?? computeFeatures(subX)
                            features = feat
                            let mid = (subX[fp.anchor] + subX[fp.end]) / 2.0
                            action = abs(mid - feat.m[fp.anchor]) < feat.th2[fp.anchor] && isFinalNNValid(mid)
                                ? .repair([mid, mid], [fp.anchor, fp.end]) : .drop
                        } else {
                            action = .drop
                        }
                    default:
                        action = .drop
                    }
                }

                groups.append(Group(start: gStart, end: gEnd, action: action))
                fIdx += count
            }

            // 3. Emit surviving beats and track contiguity within this sub-run.
            // The first emitted beat of a new sub-run is NEVER contiguous with a prior sub-run.
            var canContinue = false
            var gPtr = 0
            var k = 0
            while k < runLen {
                if gPtr < groups.count && k == groups[gPtr].start {
                    let g = groups[gPtr]
                    for u in g.start...g.end {
                        affected[runStart + u] = true
                    }
                    switch g.action {
                    case .repair(let vals, let origs):
                        for mIdx in 0..<vals.count {
                            outNN.append(vals[mIdx])
                            outContig.append(canContinue)
                            outOrigIdx.append(runStart + origs[mIdx])
                            outObserved.append(false)
                            nReconstructed += 1
                            canContinue = true
                        }
                    case .drop:
                        canContinue = false
                    }
                    k = g.end + 1
                    gPtr += 1
                    continue
                }

                // Unflagged beat: apply final physiological NN gate [300, 2000] ms.
                let v = subX[k]
                if isFinalNNValid(v) {
                    outNN.append(v)
                    outContig.append(canContinue)
                    outOrigIdx.append(runStart + k)
                    outObserved.append(true)
                    nObservedNormal += 1
                    canContinue = true
                } else {
                    affected[runStart + k] = true
                    nRangeRejected += 1
                    canContinue = false
                }
                k += 1
            }
        }

        let affectedCount = affected.reduce(0) { $0 + ($1 ? 1 : 0) }
        return CleanResult(
            series: HRVAnalyzer.CleanSeries(nn: outNN, contiguous: outContig, originalIndices: outOrigIdx),
            isObserved: outObserved,
            classes: effectiveClasses,
            affectedOriginals: affected,
            counts: Counts(
                nInput: n,
                nObservedNormal: nObservedNormal,
                nReconstructed: nReconstructed,
                nEctopic: nEctopic,
                nMissed: nMissed,
                nExtra: nExtra,
                nLongShort: nLongShort,
                nRangeRejected: nRangeRejected,
                affectedOriginalCount: affectedCount
            )
        )
    }

    // MARK: - Lag-1 Successive-Difference Autocorrelation (Jitter Diagnostic)

    /// Lag-1 Pearson autocorrelation of successive legal differences `delta[k] = nn[k] - nn[k-1]`
    /// within contiguous runs only (both `contiguous[k]` and `contiguous[k+1]` must be true).
    /// Returns nil if fewer than 2 adjacent difference pairs exist or variance is zero.
    public static func lag1DiffAutocorrelation(_ nn: [Double], _ contiguous: [Bool]) -> Double? {
        precondition(nn.count == contiguous.count, "nn and contiguous must have the same length")
        guard nn.count >= 3 else { return nil }
        var xs: [Double] = []
        var ys: [Double] = []
        for i in 1..<(nn.count - 1) {
            if contiguous[i] && contiguous[i + 1] {
                xs.append(nn[i] - nn[i - 1])
                ys.append(nn[i + 1] - nn[i])
            }
        }
        return pearson(xs, ys)
    }

    /// Paired Pearson correlation across arbitrary collections of (dx, dy) pairs.
    public static func pearson(_ xs: [Double], _ ys: [Double]) -> Double? {
        guard xs.count == ys.count, xs.count >= 2 else { return nil }
        let n = Double(xs.count)
        let meanX = xs.reduce(0.0, +) / n
        let meanY = ys.reduce(0.0, +) / n
        var cov = 0.0
        var varX = 0.0
        var varY = 0.0
        for i in 0..<xs.count {
            let dx = xs[i] - meanX
            let dy = ys[i] - meanY
            cov += dx * dy
            varX += dx * dx
            varY += dy * dy
        }
        let denom = (varX * varY).squareRoot()
        guard denom > 0.0, denom.isFinite else { return nil }
        return cov / denom
    }
}
