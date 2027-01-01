import Foundation
import WhoopProtocol

// SleepStager.swift — sleep/wake detection + APPROXIMATE 4-class staging.
//
// Ported from server/ingest/app/analysis/sleep.py and sleep_features.py.
//
// HONEST HEDGING: these stages are APPROXIMATIONS, not PSG-validated, not medical
// advice. No four-class ceiling is quoted here, and the reason is a correction (#2835): this line used
// to cite "~65–73% epoch agreement (Walch 2019)" for one, but Walch et al. (2019) report a THREE-class
// task (wake/NREM/REM, about 72%) and a separate two-class sleep/wake result near 90%, attempting no
// light/deep separation at all. The four classes staged below are a harder problem than the three that
// number came from, so it is an upper bound from an easier task rather than a ceiling for this one.
// Light/deep separation is the weakest link — deep-minute estimates are the least
// reliable output.
//
// Pipeline (30 s epochs):
//   Stage 0  gravity-stillness sleep/wake spine → in-bed sessions. Cole–Kripke
//            (te Lindert 30 s) computed as a citable cross-check; HR confirms runs.
//   Stage 1  per-epoch cardiorespiratory features over a rolling 5-min window
//            (mean HR, DoG-HR variability, RMSSD/SDNN from RR, resp rate + RRV).
//   Stage 2  transparent percentile-band classifier → {wake, light, deep, rem}.
//   Stage 3  median smoothing + physiology re-imposition (no early REM, deep in
//            the first third of the night).
//
// NOTE: the Python source computes RMSSD/SDNN/HF/LF/LFHF via neurokit2 per epoch.
// On-device we have no neurokit2/scipy, so frequency-domain features (HF, LF/HF)
// are omitted and the parasympathetic-tone signal is RMSSD only. Respiration rate
// + RRV are derived from the raw 1 Hz resp channel with a simple peak detector
// (the Python source explicitly derives these "robustly ourselves" too, so this
// path is a faithful port rather than an approximation). The classifier seam,
// percentile bands, smoothing, and physiology rules are reproduced exactly.

// MARK: - Public output shapes

/// A contiguous sleep-stage segment. Times are wall-clock unix seconds.
public struct StageSegment: Equatable, Sendable, Codable {
    public var start: Int
    public var end: Int
    public var stage: String  // "wake" | "light" | "deep" | "rem"
    public init(start: Int, end: Int, stage: String) {
        self.start = start; self.end = end; self.stage = stage
    }
}

/// A detected sleep session (in-bed span) with APPROXIMATE staging.
public struct SleepSession: Equatable, Sendable {
    public let start: Int
    public let end: Int
    /// asleep / in-bed in [0, 1] (AASM TST/TIB; asleep = in-bed − wake).
    public let efficiency: Double
    public let stages: [StageSegment]
    /// Lowest 5-min rolling-mean HR during the session (bpm), or nil.
    public let restingHR: Int?
    /// Mean RMSSD over 5-min windows across the session (ms), or nil.
    package let avgHRV: Double?
    /// How much of the session these two rest on, when Goose worked them out from readings.
    public let readings: NightReadings
    /// Staged WITHOUT a motion spine, from heart rate alone (#1801).
    ///
    /// True only for a strap that streams HR but banks no motion, where Stage 0's gravity-stillness
    /// spine has nothing to work with. Such a night is weaker by construction, not by tuning: with
    /// motion gone a quiet evening at rest can sit in the sleep band. It is allowed to describe itself
    /// — duration, stages, Rest — and must NOT reach anything it cannot be unwound from, which is why
    /// `restingHR` and `avgHRV` are left nil on one rather than filtered out downstream.
    ///
    /// Kotlin twin: `DetectedSleep.hrOnly` (the model names diverge, `DetectedSleep`/`SleepSession`).
    package let hrOnly: Bool

    public init(start: Int, end: Int, efficiency: Double, stages: [StageSegment],
                restingHR: Int?, avgHRV: Double?, hrOnly: Bool = false, readings: NightReadings = .notCounted) {
        self.start = start; self.end = end; self.efficiency = efficiency
        self.stages = stages; self.restingHR = restingHR; self.avgHRV = avgHRV
        self.hrOnly = hrOnly; self.readings = readings
    }
}

public enum SleepStager {

    // MARK: - #1943: RHR bin-gate thresholds (shared by sessionRestingHR and rhrBinGateLogLine)
    // One constant per threshold, read by both the gate and its conformance check, so a drift
    // between the two is structurally impossible rather than merely documented.

    /// Minimum samples in a 5-min bin for it to qualify as a candidate for the night's resting HR.
    /// A one-sample bin at the edge of a wear gap cannot become the floor.
    package static let rhrMinBinSamples: Int = MeasuredEnough.windowReadings
    /// Minimum plausible mean HR (bpm) for a bin to qualify. A dropout-driven sub-physiological
    /// dip cannot become the floor.
    package static let rhrMinPlausibleBpm: Double = 25

    // MARK: - Stage 0 constants (sleep.py)

    /// Per-sample gravity change (g) at/below which a sample is "still".
    static let gravityStillThresholdG: Double = 0.01
    /// Rolling stillness window (minutes).
    static let stillWindowMin: Int = 15
    /// Fraction of still samples to call the window-center "sleep".
    static let stillFraction: Double = 0.70
    /// Data gap (minutes) that always breaks a run.
    static let maxGapMin: Int = 20
    /// Runs shorter than this (minutes) are absorbed into neighbours.
    static let mergeMin: Int = 15
    /// A sleep run must exceed this (minutes) to count as a session.
    package static let minSleepMin: Int = 60
    /// Assumed sample interval (seconds) when not inferable.
    static let defaultIntervalS: Double = 60.0

    // MARK: - Daytime false-sleep guard (#90)

    // A long, still, sedentary daytime stretch (reading, a desk, a sofa) is gravity-
    // indistinguishable from a real nap, so the gravity spine alone misclassifies it as
    // sleep. The fix is NOT to drop daytime sleep — real naps are legitimate sessions —
    // but to hold a window whose CENTER falls in the local daytime band to a stricter bar:
    // it must be long enough to be a real nap AND show a genuine cardiac dip (a sedentary
    // stretch keeps a near-baseline HR). Overnight windows are UNCHANGED.

    /// Local hour (inclusive) at which the stricter daytime bar begins.
    static let daytimeBandStartHour: Int = 11
    /// Local hour (exclusive) at which the stricter daytime bar ends. A window whose center
    /// is in [start, end) local hours is "daytime"; everything else is "overnight".
    static let daytimeBandEndHour: Int = 20
    /// A still sleep run that resumes within this gap of an overnight sleep chain is the
    /// night's TAIL — a late wake past the daytime-band start, or a brief morning stir then
    /// back to sleep — not an isolated daytime nap, so it skips the daytime guard. Without
    /// this, a real sleep that ran past ~11:00 local had its tail rejected as a "nap" and the
    /// displayed wake time was truncated to late morning (late sleepers / shift workers).
    // Reimplemented from @vulnix0x4's PR #353.
    static let nightContinuationGapMin: Int = 90
    /// A daytime window must run at least this long (minutes) to count — short still
    /// daytime stretches are the dominant false-positive and are rejected outright.
    static let daytimeMinSleepMin: Int = 90
    /// A daytime window's resting HR (lowest 5-min rolling mean) must be at or below
    /// baseline × this to confirm a real cardiac dip. Stricter than the overnight 1.05:
    /// a true nap dips BELOW the waking-day median, sedentary stillness does not.
    static let daytimeRestingHRMult: Double = 0.95

    // MARK: - H4 physiological in-bed span cap (#547 / #531 / #509 / tail)

    /// Maximum plausible in-bed span (seconds) for a SINGLE assembled main-sleep run. No real single night
    /// runs longer than this: a 12 h+ "sleep" is a bad-clock artefact (a stale/duplicated timestamp range,
    /// or a strap that banked one frozen still stretch under a wrong clock) reading as one enormous still
    /// block — which then reports a 12 h sleep and poisons Rest / the debt ledger / the headline. 16 h is
    /// well above any genuine night (incl. recovery/illness sleeps and late weekend lie-ins) yet below the
    /// clock-artefact range. A run whose span exceeds this is DROPPED (not silently truncated to 16 h, which
    /// would fabricate a wake time): an over-long block is not trustworthy enough to assert a span for at
    /// all. (#547 / #531 / #509 tail)
    static let maxMainSleepSpanS: Int = 16 * 60 * 60

    // MARK: - H7 morning-stillness nap suppression (#531)

    // After a real overnight wake the wrist is often still (sitting with coffee, back in bed scrolling, a
    // sofa) for a stretch that the gravity spine reads as a fresh "nap" — #531's 9 am phantom nap right after
    // the night ended. It is NOT a night-tail continuation (that is handled by `nightContinuationGapMin` and
    // exempted), and it can clear the ordinary daytime guard (it is long + the post-wake HR is still low), so
    // it slipped through. H7 holds a daytime block that BEGINS within `morningStillnessWindowMin` of the
    // just-detected overnight wake to a STRONGER bar than an ordinary daytime nap: it must show a genuine
    // SUSTAINED re-onset — a real second sleep dips clearly below the day median, not merely near it.

    /// A daytime block whose onset falls within this many minutes AFTER an overnight chain's wake is treated
    /// as suspected morning residual stillness and held to the stronger re-onset bar below. ~3 h covers the
    /// post-wake window where residual stillness masquerades as a nap; a genuine afternoon nap (hours later)
    /// is past it and faces only the ordinary daytime guard. (#531)
    static let morningStillnessWindowMin: Int = 180

    /// The stronger resting-HR bar (× day baseline) a suspected-morning-stillness block must clear to be kept
    /// as a real re-onset. Stricter than the ordinary daytime `daytimeRestingHRMult` (0.95): residual waking
    /// stillness keeps a near-waking HR, so only a block that dips clearly (a true second sleep) survives.
    static let morningReonsetRestingHRMult: Double = 0.90

    /// The persisted v18 BAND sleep_state value that means "asleep" (Interpreter's `(sb>>4)&3`: 0 wake /
    /// 1 still / 2 asleep / 3 up). The strap's OWN scored band state — an independent anchor we CONSUME to
    /// confirm a borderline morning re-onset (H7) without re-deriving anything. (#531 / H8 consume)
    static let bandStateAsleep: Int = 2

    /// Fraction of a suspected-morning-stillness block's epochs whose persisted band sleep_state must read
    /// "asleep" (`bandStateAsleep`) for the strap's OWN signal to CONFIRM a genuine re-onset and KEEP the
    /// block even when its HR dip is borderline. A real second sleep the strap itself scored asleep is a
    /// strong, honest anchor; a residual-stillness false nap reads "still"/"up", not "asleep". ≥0.6 keeps
    /// this conservative. (H8 consume)
    static let morningReonsetBandAsleepFrac: Double = 0.6
    /// Seconds in a calendar day (for local-hour-of-day arithmetic).
    static let secondsPerDay: Int = 86_400
    /// Floor on the rolling-window size in samples.
    static let minWindowSamples: Int = 3
    /// A run is HR-confirmed only if mean HR ≤ baseline × this.
    static let hrSleepBaselineMult: Double = 1.05
    /// Skip HR refinement (trust gravity) when fewer than this many HR samples.
    static let hrRefineMinSamples: Int = 30

    // MARK: - Off-wrist backstop (#500)

    // A wrist-OFF stretch reads as perfectly still gravity with no contrary motion, so the
    // gravity spine classifies it as sleep — and because the off-wrist epochs carry zero/missing
    // HR the daytime guard treats them as "missing data" and lets them through (a daytime desk-off
    // strap logged a phantom sleep). The backstop measures OFF-WRIST COVERAGE: while the strap is
    // worn it emits ~1 Hz HR, so a long CONTIGUOUS gap in the HR samples spanning part of a candidate
    // sleep run is a strong off-wrist proxy that works even when explicit WRIST_OFF events are absent;
    // explicit WRIST_OFF→WRIST_ON intervals (when the store surfaces them) sharpen it. A run is dropped
    // only when that coverage reaches maxOffWristSleepFraction of its duration (the FRACTIONAL rule from
    // j0b-dev's #504), so a real night that over-extends into a SHORT off-wrist tail survives. This is
    // independent of the daytime band — off-wrist time is off-wrist day or night, and a night-tail
    // continuation does NOT exempt it.
    /// A contiguous HR-sample gap of at least this many minutes contributes to a candidate run's
    /// off-wrist coverage. Sized at maxGapMin so a real worn night (dense ~1 Hz HR, or PPG-derived HR
    /// on a 5/MG) contributes ~no gap, but a wrist-off stretch (HR flatlines to no samples) contributes
    /// its whole span. The edges of the run count too: a run that begins/ends far from its nearest HR
    /// sample is partially uncovered.
    static let offWristHRGapMin: Int = 20

    /// FRACTIONAL off-wrist rejection (#500), design credited to j0b-dev's #504 analysis. A candidate
    /// sleep run is dropped ONLY when its off-wrist coverage — the UNION of its long HR-gap spans and
    /// any WRIST_OFF→WRIST_ON intervals overlapping it — is at least this fraction of its duration. The
    /// earlier guard dropped the WHOLE run on ANY contiguous HR gap or ANY single WRIST_OFF blip, which
    /// nuked a real night that over-extended into a SHORT off-wrist morning tail (strap removed shortly
    /// after waking) or that contained one stray WRIST_OFF event. 0.5 keeps such a night (<50% off-wrist)
    /// while still dropping an all-day desk strap (≈100% gap) or a session genuinely spent off-wrist.
    static let maxOffWristSleepFraction: Double = 0.5

    /// Minimum average HR-stream density for the off-wrist HR-gap proxy to be trusted (#507). The proxy
    /// reads a >`offWristHRGapMin`-minute hole in HR as "off the wrist" — valid only when HR is otherwise
    /// dense (live 5/MG, or a worn night with continuous HR), so a real gap is anomalous. A WHOOP 4.0's
    /// SYNCED night is reconstructed mostly from MOTION with sparse, derived HR, whose natural gaps would
    /// otherwise read as off-wrist and wrongly DROP a real night. So if the HR stream averages fewer than
    /// one sample per this many seconds, we don't assert off-wrist from gaps at all (WRIST_OFF events
    /// still apply). Self-consistent: a night sparse enough to be >50% gap-covered is, by definition,
    /// below this density, so it is spared. Measured over the whole stream, so an off-wrist HOLE inside an
    /// otherwise dense, worn day (#500) is still caught.
    static let hrDenseSpacingS: Int = 600   // one HR sample per 10 minutes, averaged over the stream

    // MARK: - Sparse-gravity robustness (#308)

    // On an un-unlocked WHOOP 5.0 the strap backfills mostly v18/v26 records where gravity is
    // sparse/clumped (~25% coverage), so the gravity-only Stage-0 spine fragments the night at
    // every >maxGapMin gravity gap and detectSleep drops every <minSleepMin fragment — collapsing
    // a ~6 h night to ~1 h. The fix derives the in-bed spine from a sustained low-HR stretch and
    // uses gravity stillness only to REFINE it, but is GATED ENTIRELY behind a "gravity is sparse"
    // condition so dense WHOOP-4.0 nights stay BYTE-IDENTICAL (a 4.0 regression is unacceptable).

    /// Gravity is "sparse" when its timespan covers less than this fraction of the HR-sample
    /// timespan. A dense 4.0 night has gravity spanning the whole HR window (≈1.0) and never
    /// trips this; a 5.0 backfill clumps gravity into a fraction of the night.
    static let sparseGravitySpanFrac: Double = 0.5
    /// When sparse, HR drives the in-bed spine: an HR sample is "sleep-band" when its bpm ≤
    /// baseline × this. Reuses the overnight HR-confirmation multiplier so the band is the same
    /// one detectSleep already trusts to confirm a run.
    static let hrSleepBandMult: Double = hrSleepBaselineMult
    /// When sparse, two adjacent sleep runs separated ONLY by a gravity gap up to this many
    /// minutes are merged if the intervening HR stays in the sleep band — so a real night is not
    /// shredded into sub-minSleepMin fragments by gravity dropouts. Sized at the daytime-nap
    /// floor (a real continuous night never has a true >90 min wake bridge mid-sleep).
    static let sparseBridgeGapMin: Int = 90

    /// A single intervening ACTIVE run up to this long may be absorbed when bridging two sleep runs
    /// (#1657).
    ///
    /// This started as `maxGapMin` (20), on the reasoning that the file already had a threshold for
    /// "a discontinuity this long is decisive". An end-to-end test through `detectSleep` showed that was
    /// too tight to reach the case the issue is about: a FIFTEEN-minute interruption produced a
    /// TWENTY-ONE-minute active run, because `classifyStill` smears the still/moving boundary by roughly
    /// its rolling window and `buildRuns` closes runs at sample edges. The detected run is systematically
    /// longer than the interruption it represents, so a bound set from the interruption's true length
    /// rejects it.
    ///
    /// 30 is a judgement, and stated as one rather than dressed up as derived: a realistic trip out of
    /// bed of up to about a quarter of an hour, plus the ~6 minutes of smear that measurement showed,
    /// with a little headroom. It is deliberately well under `minSleepMin` — an interruption long enough
    /// to be a session in its own right is a genuine awakening and should split the night.
    ///
    /// The bound is the cheap half of the guard. The real one is the HR band across the whole span: a
    /// wearer who is actually up keeps HR elevated for the duration and fails it, while a brief stir does
    /// not. `mergeMin` (15) already absorbs shorter active runs upstream in `mergePeriods`.
    static let sparseBridgeActiveMaxMin: Int = 30

    /// The same bound when HR across the whole span stays in the sleep band.
    ///
    /// `sparseBridgeActiveMaxMin`'s own doc calls the minute bound "the cheap half of the guard" and the
    /// HR band "the real one" — but the check order meant the cheap half vetoed first, so the real one
    /// never got to speak for a run over 30 minutes. A 42-minute active run with sleep-band HR was
    /// rejected identically to one with a wearer plainly up and about.
    ///
    /// That is the wrong way round on a strap whose "active" verdict comes from MOTION, which is the
    /// sparse and unreliable signal on the hardware this fires for (field log 260901-1022: 20,647 gravity
    /// samples across a 54-hour window, against 109,868 HR). HR is the better witness there, and it is
    /// already computed. 60 rather than something larger because it is `minSleepMin`: an interruption
    /// long enough to be a session in its own right is a genuine awakening whatever HR says.
    ///
    /// Applied as a MAXIMUM against `sparseBridgeActiveMaxMin`, never a replacement, so the in-band path
    /// can only ever be more permissive — an out-of-band span keeps the 30-minute bound exactly.
    static let sparseBridgeActiveMaxInBandMin: Int = 60

    /// The length of one stage step (seconds).
    static let epochS: Double = 30.0

    // MARK: - Gravity deltas

    /// Per-record movement proxy = L2 magnitude of the gravity change vs the
    /// previous record. First record → 0. (No dropout sentinel needed: GravitySample
    /// always carries finite x/y/z.)
    static func gravityDeltas(_ grav: [GravitySample]) -> [Double] {
        var deltas: [Double] = []
        deltas.reserveCapacity(grav.count)
        var prev: GravitySample? = nil
        for (i, r) in grav.enumerated() {
            if i == 0 {
                deltas.append(0.0)
            } else if let p = prev {
                let dx = p.x - r.x, dy = p.y - r.y, dz = p.z - r.z
                deltas.append((dx * dx + dy * dy + dz * dz).squareRoot())
            } else {
                deltas.append(0.0)
            }
            prev = r
        }
        return deltas
    }

    /// Median spacing between consecutive timestamps, restricted to (0, 300 s).
    static func medianIntervalS(_ times: [Int]) -> Double {
        guard times.count >= 2 else { return defaultIntervalS }
        var gaps: [Double] = []
        for i in 0..<(times.count - 1) {
            let g = Double(times[i + 1] - times[i])
            if g > 0 && g < 300 { gaps.append(g) }
        }
        guard !gaps.isEmpty else { return defaultIntervalS }
        gaps.sort()
        return max(gaps[gaps.count / 2], 1.0)
    }

    static func windowSize(_ times: [Int]) -> Int {
        let interval = medianIntervalS(times)
        return max(minWindowSamples, Int(Double(stillWindowMin * 60) / interval))
    }

    // MARK: - Sparse-gravity gate (#308)

    /// Largest spacing between consecutive timestamps (seconds), NO upper cap; 0 for <2 samples.
    /// Used to detect clumped/sparse gravity where the dropouts themselves are the signal: a few
    /// long dropouts in otherwise-dense (clumped) motion keep the MEDIAN gap small but still break
    /// runs, so the largest gap — not the median — is the right signal (#28).
    static func largestGapS(_ times: [Int]) -> Double {
        guard times.count >= 2 else { return 0 }
        var mx = 0.0
        for i in 0..<(times.count - 1) {
            let g = Double(times[i + 1] - times[i])
            if g > mx { mx = g }
        }
        return mx
    }

    /// True when gravity is too sparse for the gravity-only spine to be trusted across gaps:
    /// the gravity timespan covers < sparseGravitySpanFrac of the HR-sample timespan, OR the
    /// LARGEST gravity inter-sample gap exceeds maxGapMin. The largest-gap test (not just the
    /// median) catches CLUMPED motion — dense bursts split by a few long dropouts, the typical
    /// WHOOP 4.0 backfill (#28) — whose median gap stays small yet which still hides run-breaking
    /// gaps. Requires a real HR span to compare against — with no/degenerate HR the dense path is
    /// kept (false), so a 4.0 with absent HR is never reclassified as sparse.
    static func isGravitySparse(_ grav: [GravitySample], hr: [HRSample]) -> Bool {
        if grav.count < 2 || hr.count < 2 { return false }
        let hrSpan = Double(hr[hr.count - 1].ts - hr[0].ts)
        if hrSpan <= 0 { return false }
        let gravSpan = Double(grav[grav.count - 1].ts - grav[0].ts)
        if gravSpan < sparseGravitySpanFrac * hrSpan { return true }
        // #28: clumped 4.0 motion keeps a SMALL median gap yet still contains >maxGapMin dropouts
        // the gravity-only spine shreds the night on. The largest gap catches what a median would
        // miss (largest ≥ median, so this subsumes the old median check). Flagging sparse only
        // ENABLES buildRuns' HR-vouched bridge — a real wake (HR above the sleep band) still breaks.
        return largestGapS(grav.map { $0.ts }) > Double(maxGapMin * 60)
    }

    /// True when HR stays in the sleep band (≤ baseline × hrSleepBandMult) across (a, b], used to
    /// decide whether a pure gravity gap is a real wake or just a dropout. With no baseline or no
    /// HR in the interval, the answer is false (cannot vouch for the gap → treat as a real break).
    static func hrSleepBandAcross(_ a: Int, _ b: Int, hr: [HRSample], baseline: Double?) -> Bool {
        guard let baseline = baseline else { return false }
        let seg = hr.filter { $0.ts > a && $0.ts <= b }
        if seg.isEmpty { return false }
        // MEDIAN, not mean (#1657). `confirmSleepWithHR` below already documents why the mean is the
        // wrong statistic here — "a real sleep night carries brief arousal / wake HR spikes (observed to
        // ~190 bpm)" that drag it above the band — and uses the median for exactly that reason. This gate
        // answers the same question over a SHORTER window, where a single spike dominates the mean even
        // harder: a two-minute stir inside a fifteen-minute interval can put the mean out of band while
        // the wearer was asleep for thirteen of those minutes. The median rejects a SUSTAINED elevation
        // just as firmly, which is the discrimination this gate exists to make.
        let medianHR = HRVAnalyzer.median(seg.map { Double($0.bpm) })
        return medianHR <= baseline * hrSleepBandMult
    }

    /// Per-record sleep flags from a rolling fraction of "still" samples.
    static func classifyStill(_ grav: [GravitySample], _ deltas: [Double]) -> [Bool] {
        let n = grav.count
        if n < 2 { return [Bool](repeating: false, count: n) }
        let half = windowSize(grav.map { $0.ts }) / 2
        // stillPrefix[i] = # still samples among deltas[0..<i]: O(1) window counts → an O(n) scan, not
        // O(n×window). The old nested loop burned minutes of CPU per analysis tick (and on Android, on
        // the main thread, froze the app into ANRs after a few nights of 1 Hz history). Identical output.
        var stillPrefix = [Int](repeating: 0, count: n + 1)
        for i in 0..<n {
            stillPrefix[i + 1] = stillPrefix[i] + (deltas[i] < gravityStillThresholdG ? 1 : 0)
        }
        var flags: [Bool] = []
        flags.reserveCapacity(n)
        for i in 0..<n {
            let lo = max(0, i - half)
            let hi = min(n, i + half + 1)
            let stillCount = stillPrefix[hi] - stillPrefix[lo]
            flags.append(Double(stillCount) / Double(hi - lo) >= stillFraction)
        }
        return flags
    }

    struct Period { var stage: String; var start: Int; var end: Int }

    /// Collapse per-record flags into contiguous runs, breaking on class change
    /// or a gap > maxGapMin minutes.
    ///
    /// When `sparse` (gravity is too clumped to bridge gaps — #308), a PURE gravity data-gap
    /// (no contrary motion) does NOT close a SLEEP run while HR stays in the sleep band across
    /// the gap: the strap simply banked no motion there, not a wake. A class change always still
    /// closes the run, and the dense path (`sparse == false`) is byte-identical to the original.
    static func buildRuns(_ grav: [GravitySample], _ flags: [Bool],
                          sparse: Bool = false, hr: [HRSample] = [], baseline: Double? = nil) -> [Period] {
        let n = grav.count
        if n == 0 { return [] }
        let times = grav.map { $0.ts }
        let maxGapS = maxGapMin * 60
        var periods: [Period] = []
        var runStart = 0
        for i in 1...n {
            let atEnd = (i == n)
            let close: Bool
            if atEnd {
                close = true
            } else {
                let classChanged = flags[i] != flags[runStart]
                var gapExceeded = (times[i] - times[i - 1]) > maxGapS
                // Sparse override: a pure gravity gap (no class change) does not break a sleep
                // run when HR stays in the sleep band across it — the gap is a dropout, not a wake.
                if sparse && gapExceeded && !classChanged && flags[runStart]
                    && hrSleepBandAcross(times[i - 1], times[i], hr: hr, baseline: baseline) {
                    gapExceeded = false
                }
                close = classChanged || gapExceeded
            }
            if close {
                periods.append(Period(stage: flags[runStart] ? "sleep" : "active",
                                      start: times[runStart], end: times[i - 1]))
                runStart = i
            }
        }
        return periods
    }

    /// Percentile of the window's bpm that anchors the HR-only sleep band.
    ///
    /// NOT `hrBaseline`. That is the window MEDIAN, and it is the right anchor where it is used — as a
    /// CONFIRMATION gate on a run gravity stillness already found, where being permissive is deliberate.
    /// As a PRIMARY threshold it is disqualified by arithmetic rather than by tuning: a median splits the
    /// samples in half by definition, so a band of `median * 1.05` admits strictly more than half of any
    /// window whatever the data. Measured on a realistic 24 h (16 h awake 74-96, 8 h night 59-70) it
    /// called 14.4 hours sleep against a truth of 8.
    ///
    /// A tenth percentile sits in the night's trough instead, which is what a sleep band should be
    /// anchored to, and cannot admit half the window however the day is shaped.
    static let hrOnlyAnchorPercentile: Double = 0.10

    /// Multiplier above `hrOnlyAnchorPercentile` that still counts as asleep.
    ///
    /// Numerically equal to `hrSleepBandMult` today, and deliberately a SEPARATE constant: that one is a
    /// confirmation gate's tolerance and this one is a detector's, and a future change to either has no
    /// business silently moving the other.
    ///
    /// Chosen conservatively from a sweep over anchor x multiplier against windows with known truth,
    /// because the two failure directions are not symmetric. Over-detection puts a wrong Rest number on
    /// screen; under-detection leaves "No data", which is the state this feature is trying to improve on
    /// and therefore a safe place to fail. p10 x 1.05 measured 8.1 h against a truth of 8 on a
    /// field-shaped 24 h window, and under-reads a long multi-night window rather than over-reading it
    /// (8.7 h of 16 h across two nights in 54 h) — pinned in `SleepStagerHrOnlyAnchorTests`.
    static let hrOnlyBandMult: Double = 1.05

    /// The `hrOnlyAnchorPercentile` of `hr` by bpm, or nil when empty. Nearest-rank (no interpolation), so
    /// the value is always one the wearer actually recorded and the two platforms cannot disagree on a
    /// rounding rule.
    static func hrOnlyBaseline(_ hr: [HRSample]) -> Double? {
        hrPercentile(hr, hrOnlyAnchorPercentile)
    }

    /// The `p` percentile of `hr` by bpm, nearest-rank. Shared with `hrOnlyBaseline` so the spread the
    /// trace reports is measured by the SAME rule as the anchor it is meant to be judged against.
    static func hrPercentile(_ hr: [HRSample], _ p: Double) -> Double? {
        percentileOfSorted(hr.map { Double($0.bpm) }.sorted(), p)
    }

    /// The `p` percentile of an ALREADY-SORTED bpm list, nearest-rank. Split out because the caller
    /// needs three percentiles from the same window, and the obvious spelling sorts once per
    /// percentile — ~160k samples sorted three times per scored day across a 21-day rescore.
    static func percentileOfSorted(_ sorted: [Double], _ p: Double) -> Double? {
        if sorted.isEmpty { return nil }
        let idx = min(max(Int(Double(sorted.count - 1) * p), 0), sorted.count - 1)
        return sorted[idx]
    }

    /// How many distinct `hrOnlyEpochS` buckets `sortedByTs` spans.
    ///
    /// A single pass rather than a Set, because `hrS` is already sorted by timestamp so the bucket key
    /// is non-decreasing. The obvious spelling (`Set(hrS.map { … })`) builds a full intermediate array
    /// AND a set over every sample to end up with a few thousand distinct keys — per scored day, across
    /// the 21-day rescore. A diagnostic must not cost what it is measuring.
    static func distinctEpochs(_ sortedByTs: [HRSample]) -> Int {
        var count = 0
        var last = Int.min
        for s in sortedByTs {
            let key = s.ts / hrOnlyEpochS
            if key != last { count += 1; last = key }
        }
        return count
    }

    /// Epoch for the HR-only spine, in seconds.
    static let hrOnlyEpochS: Int = 60

    /// Sleep/active runs built from HEART RATE ALONE, for a strap that streams HR but banks no motion.
    ///
    /// Stage 0 is normally a gravity-stillness spine (Cole-Kripke) that HR only CONFIRMS, via
    /// `hrSleepBandAcross` and `confirmSleepWithHR`. A WHOOP 5/MG that cannot bond never banks motion at
    /// all — `SET_CLOCK` rides a handshake it never completes — so `grav` is empty, there is no spine, and
    /// no quantity of HR can stage the night (#1801). This builds the spine from the one signal such a
    /// strap does provide.
    ///
    /// Deliberately the SAME rule the confirm path already trusts: per-epoch MEDIAN bpm against
    /// `baseline * hrSleepBandMult`, median for the reason `hrSleepBandAcross` spells out. The run
    /// construction follows `buildRuns` — close on a class change or a gap over `maxGapMin` — so the two
    /// spines segment alike once flags exist, and only the flag SOURCE differs.
    ///
    /// With ONE branch deliberately absent, and it is not an oversight. `buildRuns` can forgive a gap when
    /// `hrSleepBandAcross` vouches that HR stayed in band across it, which rescues a night whose GRAVITY
    /// dropped out. Here the gap IS in the heart rate, so there is nothing left to vouch with and no
    /// analogue to port. A long HR dropout therefore breaks an HR-only run where it would not break a
    /// motion-backed one, and a night fragmented that way is dropped by the caller's minimum-duration
    /// gate rather than bridged.
    ///
    /// WEAKER THAN THE MOTION SPINE, by construction rather than by tuning. The file already notes that a
    /// long still daytime stretch is gravity-indistinguishable from a nap and that HR is what saves it;
    /// with motion gone the inverse is exposed, and a quiet evening at rest can sit in the sleep band. A
    /// caller must treat these runs as lower-confidence than a motion-backed night and must not let one
    /// reach a baseline it cannot be unwound from.
    ///
    /// Bucket order does not depend on sort stability: samples are grouped by epoch and reduced with a
    /// median, so their order within an epoch cannot change the result.
    static func hrOnlySleepRuns(_ hr: [HRSample], baseline: Double?,
                                epochS: Int = hrOnlyEpochS,
                                maxGapMinutes: Int = maxGapMin) -> [Period] {
        guard let baseline = baseline, baseline > 0 else { return [] }
        if hr.isEmpty || epochS <= 0 { return [] }
        var byEpoch: [Int: [Double]] = [:]
        var lastTs: [Int: Int] = [:]
        for s in hr {
            let k = s.ts / epochS
            byEpoch[k, default: []].append(Double(s.bpm))
            lastTs[k] = max(lastTs[k] ?? Int.min, s.ts)
        }
        let keys = byEpoch.keys.sorted()
        // Two axes, deliberately. A gap and a run's START use the epoch's own start, so a gap is measured
        // between epochs rather than between whichever samples sat at their edges. A run's END is the last
        // SAMPLE observed in its final epoch, which is what `buildRuns` means by `end` — reading the epoch
        // start there would report every run one whole epoch shorter than the data it covers, and that
        // understatement would then be weighed against the caller's minimum-duration gate.
        let times = keys.map { $0 * epochS }
        let ends = keys.map { lastTs[$0]! }
        let flags = keys.map { HRVAnalyzer.median(byEpoch[$0]!) <= baseline * hrOnlyBandMult }
        let maxGapS = maxGapMinutes * 60
        var periods: [Period] = []
        var runStart = 0
        for i in 1...keys.count {
            let atEnd = (i == keys.count)
            let close: Bool
            if atEnd {
                close = true
            } else {
                close = flags[i] != flags[runStart] || (times[i] - times[i - 1]) > maxGapS
            }
            if close {
                periods.append(Period(stage: flags[runStart] ? "sleep" : "active",
                                      start: times[runStart], end: ends[i - 1]))
                runStart = i
            }
        }
        return periods
    }

    /// Whole sleep SESSIONS from heart rate alone, for a strap that banks no motion (#1801).
    ///
    /// `hrOnlySleepRuns` supplies the spine this normally gets from gravity stillness; `SleepStagerV2`
    /// then stages each surviving run from HR and R-R with an EMPTY gravity array. That is not a
    /// degenerate call: V2's epoch features read HR and R-R directly and only its motion-quiescence terms
    /// go quiet, so it returns a real hypnogram rather than one flat stage. A stageless session would be
    /// dropped by `sleepSessionFromProvided` anyway, so a night that fails to stage is correctly omitted
    /// here rather than passed on hollow.
    ///
    /// The anchor is `hrOnlyBaseline` — the `hrOnlyAnchorPercentile` of the window — and NOT the
    /// `hrBaseline` median the motion path derives. Reusing that median looked like parity and was a bug:
    /// as a confirmation gate on an already-detected run it is deliberately permissive, but as a primary
    /// threshold it admits over half of any window by definition. See `hrOnlyAnchorPercentile`.
    ///
    /// `restingHR` and `avgHRV` are MEASURED here and reported (#1884). They were withheld under #1801,
    /// which treated them as inferred; they are not. Only the session BOUNDS are inferred from heart rate
    /// — that is what `hrOnly` marks — while each RMSSD is computed over its own 5-minute window, so fuzzy
    /// bounds change WHICH windows are included, not whether any one of them is valid. Withholding them
    /// discarded a measured 22-25 ms and left Charge with no input at all, which is a worse error than a
    /// slightly fuzzy one.
    ///
    /// The flag travels on instead, so a consumer that wants to weigh an HR-only night down still can.
    /// `public` because the app target calls it: `Strand/Data/IntelligenceEngine.swift` is the day scan,
    /// and it lives outside this package. The spine and the anchor below it stay `internal` — the tests
    /// reach them with `@testable`, and nothing outside should be building its own spine.
    package static func hrOnlySessions(day: String, hr: [HRSample], rr: [RRInterval], resp: [RespSample],
                                      minMinutes: Int = minSleepMin,
                                      wristOff: [(start: Int, end: Int)] = [],
                                      traceSink: ((String) -> Void)? = nil) -> [SleepSession] {
        let hrS = hr.sorted { $0.ts < $1.ts }
        // ONE sort of the bpm axis, reused for the anchor and for the spread the trace reports.
        let sortedBpm = hrS.map { Double($0.bpm) }.sorted()
        guard let baseline = percentileOfSorted(sortedBpm, hrOnlyAnchorPercentile) else {
            traceSink?(GateTrace.hrOnlyLine(day: day, anchorBpm: nil, bandBpm: nil, hrP50: nil, hrP90: nil,
                                            epochs: 0, runs: 0,
                                            mergedRuns: 0, sleepRuns: 0, longestSleepMin: 0,
                                            staged: 0, kept: 0, minSleepMin: minMinutes))
            return []
        }
        let rrS = rr.sorted { $0.ts < $1.ts }
        var out: [SleepSession] = []
        // mergePeriods for the same reason the motion path calls it: a run boundary is a threshold
        // crossing, and a sleeping heart rate oscillates across the band all night. Without this the
        // spine returns the night's minutes correctly but shredded into sub-mergeMin fragments, every one
        // of which then fails the minimum-duration gate below — 8 h of detected sleep yielding zero
        // sessions. Absorbing the short runs first is what turns a spine into a night.
        let rawRuns = hrOnlySleepRuns(hrS, baseline: baseline)
        let merged = mergePeriods(rawRuns)
        var staged = 0
        var longestSleepS = 0
        for p in merged {
            if p.stage != "sleep" { continue }
            longestSleepS = max(longestSleepS, p.end - p.start)
            if (p.end - p.start) < minMinutes * 60 { continue }
            guard hasPositiveWear(p, hr: hrS, wristOff: wristOff) else { continue }
            let stages = SleepStagerV2.stageSession(start: p.start, end: p.end, grav: [],
                                                    hr: hrS, rr: rrS, resp: resp)
            staged += 1
            if stages.isEmpty { continue }
            // #1884: MEASURED, not nilled. The bounds here are inferred from heart rate, which is why
            // `hrOnly` marks the session — but each RMSSD is computed over its own 5-minute window tagged
            // by the stage at its centre, so fuzzy bounds change WHICH windows are included, not whether
            // any one of them is valid. A field log showed this path computing a stable 22-25ms deepOnly
            // and discarding it, leaving Charge unscoreable. `hrOnly` still travels with the session, so
            // it is a quality marker now rather than a delete. Kotlin twin: `SleepStager.hrOnlySessions`.
            let figures = nightFigures(start: p.start, end: p.end, hr: hrS, rr: rrS)
            out.append(SleepSession(start: p.start, end: p.end,
                                    efficiency: efficiency(start: p.start, end: p.end, stages: stages),
                                    stages: stages, restingHR: figures.restingHR, avgHRV: figures.avgHRV,
                                    hrOnly: true, readings: figures.readings))
        }
        traceSink?(GateTrace.hrOnlyLine(
            day: day,
            anchorBpm: baseline,
            bandBpm: baseline * hrOnlyBandMult,
            // The wearer's own spread. An anchor alone cannot be judged: p10 of 60 means one thing when
            // the median is 63 and quite another when it is 74, and only the second leaves a night the
            // band can separate.
            hrP50: percentileOfSorted(sortedBpm, 0.50),
            hrP90: percentileOfSorted(sortedBpm, 0.90),
            // The real epoch count, not the sample count: the spine buckets by `hrOnlyEpochS` before it
            // decides anything, so this is the axis every other number here is measured on.
            epochs: distinctEpochs(hrS),
            runs: rawRuns.count,
            mergedRuns: merged.count,
            sleepRuns: merged.filter { $0.stage == "sleep" }.count,
            longestSleepMin: longestSleepS / 60,
            staged: staged,
            kept: out.count,
            minSleepMin: minMinutes))
        return out
    }

    /// Absorb runs shorter than mergeMin minutes into their neighbours.
    ///
    /// A short run is never absorbed into a neighbour across a data gap longer than `maxGapMin`, because
    /// `buildRuns` closed the run there for that reason. Absorbing across it moves the neighbour's edge
    /// over hours with no data. On a real WHOOP 5.0 night, a few minutes of evening stillness before a
    /// charging gap of several hours were folded into the night that followed the gap. The merged run was
    /// then more than half HR gap, so the off-wrist backstop dropped the whole night, including the hours
    /// that were worn. A short run with no reachable neighbour is kept as it is, and the gates downstream
    /// decide on it (a short sleep run still fails `minSleepMin`).
    static func mergePeriods(_ periods: [Period], mergeMinutes: Int = mergeMin) -> [Period] {
        if periods.isEmpty { return [] }
        var pending = periods
        let thresholdS = mergeMinutes * 60
        let maxGapS = maxGapMin * 60
        var merged: [Period] = []
        var i = 0
        while i < pending.count {
            let current = pending[i]
            let tooShort = (current.end - current.start) < thresholdS
            if !tooShort { merged.append(current); i += 1; continue }

            let hasPrev = i > 0 && !merged.isEmpty
            let hasNext = i + 1 < pending.count
            let prevReachable = hasPrev && current.start - merged[merged.count - 1].end <= maxGapS
            let nextReachable = hasNext && pending[i + 1].start - current.end <= maxGapS
            if (hasPrev || hasNext) && !prevReachable && !nextReachable {
                merged.append(current)
                i += 1
                continue
            }
            let bridgesSame = prevReachable && nextReachable && pending[i - 1].stage == pending[i + 1].stage

            if bridgesSame {
                let prev = merged.removeLast()
                merged.append(Period(stage: prev.stage, start: prev.start, end: pending[i + 1].end))
                i += 2
            } else if nextReachable {
                pending[i + 1] = Period(stage: pending[i + 1].stage,
                                        start: current.start, end: pending[i + 1].end)
                i += 1
            } else if prevReachable {
                let prev = merged.removeLast()
                merged.append(Period(stage: prev.stage, start: prev.start, end: current.end))
                i += 1
            } else {
                i += 1
            }
        }
        return merged
    }

    /// Why `bridgeSparseSleep` did or did not merge one adjacent pair of runs (#737).
    ///
    /// The existing trace reports only `runsBefore`/`runsAfter`, so a bridge that changed NOTHING gives
    /// no reason — and there are three very different causes (gap over the tolerance, HR outside the
    /// sleep band, or the pair simply not being two adjacent sleep runs). A reporter's night showed
    /// `runsBefore=13 runsAfter=13` with 8 runs then discarded by `minSleepMin`, and the log could not
    /// say which cause applied, so no fix could be chosen responsibly. This names it per pair.
    struct SparseBridgeAttempt: Equatable, Sendable {
        /// Gap between the two runs, in whole minutes (negative when they overlap).
        let gapMin: Int
        /// Minutes of intervening ACTIVE run, or 0 when the pair was only separated by a gap (#1657).
        let activeMin: Int
        /// The bound this pair was actually judged against — 30, or 60 when HR stayed in the sleep band.
        let activeCapMin: Int
        /// Whether the intervening HR stayed in the sleep band (the bridge's second condition).
        let hrInSleepBand: Bool
        /// Whether this pair was merged.
        let bridged: Bool
        /// Stable token for the log: bridged / gapTooLong / hrOutOfBand / overlap / activeTooLong.
        let reason: String
    }

    /// True when this night's sleep runs will ALL be dropped by `minSleepMin` yet add up to a plausible
    /// night. Pure, so the rule can be tested without building gravity.
    ///
    /// The predicate is deliberately "today's answer is zero". Every run being under the floor means the
    /// survival pass keeps none of them, so a bridge enabled on this basis can only turn nothing into
    /// something; if any single run already clears the floor this is false, the sparse rule decides as
    /// before, and a night that currently scores cannot change.
    ///
    /// Two runs at minimum, because one fragment is not a fragmented night. The SUM must clear the floor
    /// so a handful of brief stirs does not become a night. Neither condition weakens what the bridge
    /// itself checks. Kotlin twin: `isFragmentedToNothing`.
    static func isFragmentedToNothing(_ sleepRunSpansS: [Int], minSleepS: Int) -> Bool {
        sleepRunSpansS.count >= 2
            && !sleepRunSpansS.contains { $0 >= minSleepS }
            && sleepRunSpansS.reduce(0, +) >= minSleepS
    }

    /// Per-pair explanation of `bridgeSparseSleep`, mirroring its rule EXACTLY (same adjacency walk,
    /// same `gap >= 0 && gap <= sparseBridgeGapMin*60`, same HR-band check) so the reasons describe what
    /// actually happened rather than an approximation. Only pairs the bridge itself CONSIDERS (two
    /// adjacent sleep runs) produce an attempt; a pair separated by an active run is never considered,
    /// which is itself the answer when no attempts are reported. Pure — no I/O, no side effects.
    /// The bridge, plus what it considered. See `bridgeSparseSleep` for the merge rule.
    ///
    /// #1657: an intervening ACTIVE run no longer blocks the merge permanently. The original loop could
    /// only join runs already adjacent in its own output, so any active run between two sleep runs was
    /// appended first and made the next pair unreachable — and a field trace found the bridge merging
    /// NOTHING on 14 of 14 sparse nights for exactly that reason. Since a bathroom trip is definitionally
    /// an active run, the rescue built for fragmentation was unavailable in the case that needs it most.
    ///
    /// A single active run up to `sparseBridgeActiveMaxMin` is now absorbed, with the whole span still
    /// subject to `sparseBridgeGapMin` and to the HR band. Two or more consecutive active runs are not:
    /// that is a night with real structure in it, not one interruption.
    ///
    /// This USED to be a shadow copy of the loop kept only for tracing, which had to be edited in step
    /// with the real one — a trace that quietly disagrees with the behaviour it describes is worse than
    /// no trace. Merge and trace are one pass now. Kotlin twin: `bridgeSparseSleepTraced`.
    static func bridgeSparseSleepTraced(_ periods: [Period], sparse: Bool, hr: [HRSample],
                                        baseline: Double?) -> ([Period], [SparseBridgeAttempt]) {
        if !sparse || periods.isEmpty { return (periods, []) }
        let bridgeGapS = sparseBridgeGapMin * 60
        let activeMaxS = sparseBridgeActiveMaxMin * 60
        let activeMaxInBandS = sparseBridgeActiveMaxInBandMin * 60
        var out: [Period] = []
        var attempts: [SparseBridgeAttempt] = []

        /// Judge one candidate pair, record it, and merge when it passes.
        ///
        /// The order of the checks fixes which reason a failing pair reports, and it is deliberate:
        /// overlap and gap are properties of the pair, activeTooLong is a property of what sits between
        /// them, and hrOutOfBand is last because it is the only one that needed the HR series to decide.
        /// `activeMaxInBandS` is a PARAMETER rather than a capture, mirroring the Kotlin default of 0.
        /// Captured, case 1 (adjacent sleep runs, no intervening active run) would report activeCapMin=60
        /// on Apple and 0 on Android for the identical decision — same behaviour, divergent trace, which
        /// is exactly the byte-for-byte comparison these lines exist to allow.
        func consider(_ left: Period, _ right: Period, activeS: Int,
                      dropTrailing: Bool, activeMaxS: Int, activeMaxInBandS: Int = 0) -> Bool {
            let gap = right.start - left.end
            let inBand = hrSleepBandAcross(left.end, right.start, hr: hr, baseline: baseline)
            // The HR band is the real guard, so let it widen the minute bound rather than be vetoed by
            // it. max, not a swap: in-band can only ever be MORE permissive, and case 1 (activeMaxS = 0,
            // no intervening run) is untouched because activeS is 0 there too.
            let activeCapS = inBand ? max(activeMaxS, activeMaxInBandS) : activeMaxS
            let reason: String
            if gap < 0 { reason = "overlap" }
            else if gap > bridgeGapS { reason = "gapTooLong" }
            else if activeS > activeCapS { reason = "activeTooLong" }
            else if !inBand { reason = "hrOutOfBand" }
            else { reason = "bridged" }
            let bridged = reason == "bridged"
            attempts.append(SparseBridgeAttempt(gapMin: gap / 60, activeMin: activeS / 60,
                                                activeCapMin: activeCapS / 60,
                                                hrInSleepBand: inBand, bridged: bridged, reason: reason))
            guard bridged else { return false }
            if dropTrailing { out.removeLast() }
            out[out.count - 1] = Period(stage: "sleep", start: left.start, end: right.end)
            return true
        }

        for p in periods {
            if p.stage == "sleep" {
                // Case 1: the previous run is sleep — the original adjacent-pair merge.
                if let last = out.last, last.stage == "sleep" {
                    if consider(last, p, activeS: 0, dropTrailing: false, activeMaxS: 0) { continue }
                }
                // Case 2: exactly one active run sits between two sleep runs. Absorbed when short
                // enough, which is the #1657 case the original loop could never reach.
                if out.count >= 2, let last = out.last, last.stage == "active",
                   out[out.count - 2].stage == "sleep" {
                    let prev = out[out.count - 2]
                    if consider(prev, p, activeS: last.end - last.start,
                                dropTrailing: true, activeMaxS: activeMaxS,
                                activeMaxInBandS: activeMaxInBandS) { continue }
                }
            }
            out.append(p)
        }
        return (out, attempts)
    }

    /// Sparse-gravity bridge (#308): merge two SLEEP runs when the intervening HR stays in the sleep
    /// band — so a real night fragmented by gravity dropouts is re-stitched into one continuous in-bed
    /// span BEFORE the minSleepMin gate drops the pieces. A no-op when `sparse == false`, so the dense
    /// 4.0 path is unchanged.
    ///
    /// What sits between the two runs may be a bare gap (up to `sparseBridgeGapMin`) or ONE active run
    /// (additionally up to `sparseBridgeActiveMaxMin`). Over-threshold gaps, longer active runs and two
    /// consecutive active runs are all left untouched.
    ///
    /// The previous wording here — "Active runs … are left untouched; the span between two bridged sleep
    /// runs (an "active"/gap run, if present) is absorbed" — read as though an intervening active run was
    /// already handled. It was not: only a bare gap was, and that sentence is a large part of why #1657
    /// went unnoticed. Kept in the history rather than quietly deleted, because the next person to widen
    /// this function will read this comment first.
    static func bridgeSparseSleep(_ periods: [Period], sparse: Bool,
                                  hr: [HRSample], baseline: Double?) -> [Period] {
        bridgeSparseSleepTraced(periods, sparse: sparse, hr: hr, baseline: baseline).0
    }

    // MARK: - HR refinement

    static func rowsBetween<T>(_ rows: [T], start: Int, end: Int, ts: (T) -> Int) -> [T] {
        guard !rows.isEmpty, end >= start else { return [] }
        // Raw store reads are timestamp-ascending. Locate the session slice with two binary searches
        // instead of filtering the complete 100k–200k stream once per session/feature pass.
        var low = 0, high = rows.count
        while low < high {
            let mid = (low + high) / 2
            if ts(rows[mid]) < start { low = mid + 1 } else { high = mid }
        }
        let first = low
        high = rows.count
        while low < high {
            let mid = (low + high) / 2
            if ts(rows[mid]) <= end { low = mid + 1 } else { high = mid }
        }
        return Array(rows[first..<low])
    }

    /// Day HR baseline = median bpm over all HR samples; nil if none.
    static func hrBaseline(_ hr: [HRSample]) -> Double? {
        let vals = hr.map { Double($0.bpm) }
        guard !vals.isEmpty else { return nil }
        return HRVAnalyzer.median(vals)
    }

    /// HR-confirmation with MOTION CORROBORATION (motion-corroborated wake). A run is confirmed as sleep when
    /// its MEDIAN HR sits within the sleep band relative to `baseline`. The band is normally `hrSleepBaselineMult`
    /// (×1.05); on a run that is DEEPLY MOTION-QUIESCENT (`runIsDeeplyQuiescent` — the wrist barely moved and its
    /// posture did not change across the whole span) the band widens to `quiescentHRSleepMult`, because a raised
    /// but FLAT overnight HR with a motionless wrist is a supplement / fever / hot-room / alcohol artefact, not
    /// wakefulness — elevated-HR-alone must not reject a still run. The wider band STILL keeps a floor: a
    /// genuinely awake, high-HR run (median above `quiescentHRSleepMult × baseline`) is rejected even when still,
    /// so all-night in-bed wakefulness is not scored asleep. `sleepHRBaseline` (directive b) overrides `baseline`
    /// with the wearer's personalised overnight band (`adaptiveOvernightHRBaseline`) when the caller supplies
    /// one, so a supplement / fitness era self-calibrates instead of drifting against a fixed day-median.
    /// `grav` defaults to empty (motion unprovable → strict band, byte-identical to the pre-corroboration gate);
    /// the detection call site passes the night's gravity. Mirrors Kotlin `confirmSleepWithHR`.
    static func confirmSleepWithHR(_ p: Period, hr: [HRSample], baseline: Double?,
                                   grav: [GravitySample] = [], sleepHRBaseline: Double? = nil) -> Bool {
        // S04 ("strap on a table"): flat gravity with zero HR evidence anywhere must NOT fail open
        // to sleep. A worn night with an explicit sleepHRBaseline or sparse in-run HR still evaluates normally.
        if hr.isEmpty && sleepHRBaseline == nil { return false }
        let effBaseline = sleepHRBaseline ?? baseline
        guard let effBaseline = effBaseline else { return !hr.isEmpty }
        let seg = rowsBetween(hr, start: p.start, end: p.end) { $0.ts }
        if seg.count < hrRefineMinSamples { return !hr.isEmpty && !seg.isEmpty }
        // Confirm on the run's MEDIAN, not its mean. A real sleep night carries brief arousal / wake HR
        // spikes (observed to ~190 bpm) that pull the MEAN above baseline × mult and reject the run — and for
        // a typical single main-sleep run per night that means zero sessions ("no sleep recorded") — while
        // the spike-robust median stays at the true sleep level. Baseline is itself a median, so both sides
        // use the same robust statistic; a genuinely elevated (awake) run still has a high median and fails.
        // Median ≤ mean for the right-skewed HR of a real night, so this only ever RELAXES the gate — every
        // run the mean already accepted still passes, and runs the mean wrongly dropped are recovered.
        let medHR = HRVAnalyzer.median(seg.map { Double($0.bpm) })
        let mult = runIsDeeplyQuiescent(p, grav: grav) ? quiescentHRSleepMult : hrSleepBaselineMult
        return medHR <= effBaseline * mult
    }

    /// Require plausible HR outside verified no-contact seconds and whole-window OFF intervals.
    static func hasPositiveWear(
        _ p: Period,
        hr: [HRSample],
        wristOff: [(start: Int, end: Int)] = []
    ) -> Bool {
        let dur = p.end - p.start
        guard dur > 0 else { return false }
        guard rowsBetween(hr, start: p.start, end: p.end, ts: { $0.ts })
            .contains(where: { (25...240).contains($0.bpm) }) else { return false }
        // Explicit whole-window WRIST_OFF rejects even phantom HR.
        if !wristOff.isEmpty {
            var covered = 0
            var spans: [(start: Int, end: Int)] = []
            for w in wristOff {
                let s = max(w.start, p.start), e = min(w.end, p.end)
                if e > s { spans.append((s, e)) }
            }
            if !spans.isEmpty {
                spans.sort { $0.start < $1.start }
                var cur = spans[0]
                for sp in spans.dropFirst() {
                    if sp.start <= cur.end { cur.end = max(cur.end, sp.end) }
                    else { covered += cur.end - cur.start; cur = sp }
                }
                covered += cur.end - cur.start
                if Double(covered) / Double(dur) >= maxOffWristSleepFraction { return false }
            }
        }
        return true
    }

    // MARK: - Motion-corroborated wake (elevated-but-flat-HR nights)

    // Both stagers call "wake" primarily off HR / HR-variability, and the HR-led session confirmation
    // (`confirmSleepWithHR`) rejects a still run whose median HR sits above the sleep band. On a night with
    // pharmacologically- or metabolically-elevated resting HR that keeps HR up WITHOUT the wearer getting up
    // (a supplement protocol, a fever, a hot room, alcohol), that HR-led logic misreads hot-but-motionless
    // sleep as wake. The corroboration rule is: elevated-HR ALONE is insufficient — a run/epoch at the night's
    // quiescent MOTION floor with UNCHANGED posture cannot be called wake on cardiac evidence alone. The
    // per-epoch half lives in the stagers (`SleepStagerV2.motionQuiescent`); this is the session-detection half.

    /// The relaxed sleep-band multiplier applied to `confirmSleepWithHR` when the run is DEEPLY motion-quiescent.
    /// Wider than `hrSleepBaselineMult` (1.05) so a supplement-elevated but motionless overnight run is not
    /// rejected, yet bounded (the floor) so a genuinely awake still run above this band is still dropped.
    static let quiescentHRSleepMult: Double = 1.30

    /// Per-minute gravity posture variance (g²) at/below which a minute counts as posture-STABLE — the wrist
    /// orientation barely moved within the minute. Mirrors the stage-level posture threshold; a minute with too
    /// few gravity samples to compute a variance is conservatively NOT counted as stable (silence ≠ stillness).
    static let quiescentPostureVarG2: Double = 0.05

    /// Fraction of a run's minutes that must be posture-STABLE for the run to be DEEPLY motion-quiescent. Set
    /// well above the Stage-0 stillness bar (`stillFraction` 0.70) so only a genuinely motionless run — not an
    /// ordinary restless-but-in-bed night — earns the widened HR band; a night with real turn-overs/fidgets
    /// across >10% of its minutes falls back to the strict band.
    static let quiescentStableFrac: Double = 0.90

    /// Minimum posture-stable minutes with COMPUTABLE variance a run needs before the deeply-quiescent verdict
    /// is trusted at all — a run with almost no dense-gravity minutes can't prove stillness, so it defers to
    /// the strict HR band rather than being waved through.
    static let quiescentMinStableMinutes: Int = 20

    /// True when `[p.start, p.end)` is DEEPLY motion-quiescent: at least `quiescentStableFrac` of the minutes
    /// that carry enough gravity to judge are posture-stable (per-minute variance < `quiescentPostureVarG2`),
    /// over at least `quiescentMinStableMinutes` such minutes. Empty/sparse gravity → false (motion unprovable,
    /// defer to the strict HR band). Pure + deterministic.
    static func runIsDeeplyQuiescent(_ p: Period, grav: [GravitySample]) -> Bool {
        if grav.isEmpty || p.end <= p.start { return false }
        var byMinute: [Int: [GravitySample]] = [:]
        for g in grav where g.ts >= p.start && g.ts < p.end { byMinute[g.ts / 60, default: []].append(g) }
        var judged = 0, stable = 0
        for (_, samples) in byMinute {
            guard let v = posturVarianceG2(samples) else { continue }   // too few samples this minute
            judged += 1
            if v < quiescentPostureVarG2 { stable += 1 }
        }
        guard judged >= quiescentMinStableMinutes else { return false }
        return Double(stable) / Double(judged) >= quiescentStableFrac
    }

    /// Trace of the covariance of a minute's gravity vectors (Σ over x/y/z of the mean squared deviation from
    /// the minute's own mean vector). ~0 when the wrist orientation is fixed within the minute; spikes on a
    /// turn-over. nil below 2 samples (a single sample has zero variance by construction and would read as a
    /// false "stable"). Shared shape with the stage-level posture check and the Kotlin twin.
    static func posturVarianceG2(_ samples: [GravitySample]) -> Double? {
        guard samples.count >= 2 else { return nil }
        let n = Double(samples.count)
        var sx = 0.0, sy = 0.0, sz = 0.0
        for s in samples { sx += s.x; sy += s.y; sz += s.z }
        let mx = sx / n, my = sy / n, mz = sz / n
        var sumSq = 0.0
        for s in samples {
            let dx = s.x - mx, dy = s.y - my, dz = s.z - mz
            sumSq += dx * dx + dy * dy + dz * dz
        }
        return sumSq / n
    }

    /// Personalised overnight HR baseline (directive b): the median of recent nights' overnight median HRs, so
    /// the sleep band self-calibrates to the wearer's current era (a supplement protocol, a fitness change)
    /// instead of a fixed day-median that a sustained shift silently drifts against. Returns nil with no history
    /// (the caller keeps the day-median). A FLOOR keeps the band from collapsing so a genuinely wakeful era is
    /// not scored asleep: the returned value is never below `adaptiveBaselineFloor` bpm. Pure + deterministic.
    static let adaptiveBaselineFloor: Double = 40.0
    static func adaptiveOvernightHRBaseline(recentOvernightMedians: [Double]) -> Double? {
        let vals = recentOvernightMedians.filter { $0.isFinite && $0 > 0 }
        guard !vals.isEmpty else { return nil }
        return max(adaptiveBaselineFloor, HRVAnalyzer.median(vals))
    }

    /// True when the run's CENTER, shifted to LOCAL time by tzOffsetSeconds, lands in the
    /// daytime band [daytimeBandStartHour, daytimeBandEndHour). The center (not the edges)
    /// is used so a window straddling a band edge is classified once, by where it mostly is.
    /// `((x % d) + d) % d` is a floored modulo so a negative local-shifted time still maps
    /// into [0, secondsPerDay).
    static func isDaytimeCenter(_ p: Period, tzOffsetSeconds: Int) -> Bool {
        // Int overflow-safe: starts/ends are unix seconds; midpoint via average of the two.
        let center = p.start + (p.end - p.start) / 2
        let local = center + tzOffsetSeconds
        let secOfDay = ((local % secondsPerDay) + secondsPerDay) % secondsPerDay
        let hour = secOfDay / 3_600
        return hour >= daytimeBandStartHour && hour < daytimeBandEndHour
    }

    /// True when a run's ONSET (start), in LOCAL time, falls OUTSIDE the daytime band — i.e.
    /// the sleep began at night, not during the day. Anchors a continuous-sleep chain: only a
    /// chain that began overnight may carry its tail past the daytime-band start (a late wake).
    static func isOvernightOnset(_ start: Int, tzOffsetSeconds: Int) -> Bool {
        let local = start + tzOffsetSeconds
        let secOfDay = ((local % secondsPerDay) + secondsPerDay) % secondsPerDay
        let hour = secOfDay / 3_600
        return !(hour >= daytimeBandStartHour && hour < daytimeBandEndHour)
    }

    /// Stricter bar for a daytime-centered window (#90). A real daytime nap clears it; a
    /// long sedentary still stretch (the false-positive this guards) does not, because it
    /// is either too short or never shows a genuine cardiac dip below the day median.
    /// Overnight windows never reach here. Returns true = keep, false = reject.
    ///
    /// `restingHR` is the window's own lowest 5-min rolling-mean HR (the sleep-depth proxy
    /// detectSleep already computes); `baseline` is the day's median HR. With no usable HR
    /// evidence (nil baseline OR nil restingHR) a daytime stretch cannot be confirmed as a
    /// real nap, so it is rejected — sedentary daytime stillness without a measured HR dip
    /// is far more likely than an unmonitored nap, and this path can never touch the night.
    static func passesDaytimeGuard(_ p: Period, restingHR: Int?, baseline: Double?) -> Bool {
        let daytimeMinSleepS = daytimeMinSleepMin * 60
        if (p.end - p.start) < daytimeMinSleepS { return false }
        guard let baseline = baseline, let resting = restingHR else { return false }
        return Double(resting) <= baseline * daytimeRestingHRMult
    }

    /// H7 morning-stillness nap suppression (#531). Returns true = KEEP, false = REJECT, for a daytime block
    /// `p` that begins shortly after a real overnight wake. `morningWakeEnd` is the end of the just-detected
    /// OVERNIGHT chain (nil when the prior chain was not overnight, or there was none) — when `p.start` is
    /// within `morningStillnessWindowMin` of it, the block is suspected morning residual stillness and must
    /// clear the ORDINARY daytime guard AND show a SUSTAINED re-onset: its resting HR must dip below the
    /// stronger `morningReonsetRestingHRMult × baseline` bar (a true second sleep, not near-waking stillness).
    /// Outside the morning window this is a no-op (returns the plain daytime-guard result), so a genuine
    /// afternoon nap is unaffected. (#531)
    static func passesMorningStillnessGuard(_ p: Period, restingHR: Int?, baseline: Double?,
                                            morningWakeEnd: Int?,
                                            bandSleepState: [(ts: Int, state: Int)] = []) -> Bool {
        // Only a daytime block beginning within the post-wake window of an overnight chain is suspected.
        guard let wakeEnd = morningWakeEnd, p.start >= wakeEnd,
              (p.start - wakeEnd) <= morningStillnessWindowMin * 60 else {
            return passesDaytimeGuard(p, restingHR: restingHR, baseline: baseline)
        }
        // Suspected morning stillness needs at least the ordinary daytime guard (long enough + a real dip).
        if !passesDaytimeGuard(p, restingHR: restingHR, baseline: baseline) { return false }
        // CONSUME the strap's OWN banked band sleep_state (#531 / H8): if the strap itself scored this block
        // predominantly "asleep", that is a strong independent re-onset anchor — KEEP it even on a borderline
        // HR dip. This only ever RESCUES a block the strap says was real sleep; it never fabricates one.
        if bandStateConfirmsAsleep(p, bandSleepState: bandSleepState) { return true }
        // Otherwise require the clearly-deeper cardiac dip of a true second sleep.
        guard let baseline = baseline, let resting = restingHR else { return false }
        return Double(resting) <= baseline * morningReonsetRestingHRMult
    }

    /// CONSUME-side helper (#531 / H8): true when the strap's OWN persisted v18 band sleep_state over the
    /// block `[p.start, p.end]` reads predominantly "asleep" (`bandStateAsleep`), at/above
    /// `morningReonsetBandAsleepFrac` of the in-block samples — an independent confirmation of a real
    /// re-onset. Empty/absent band state → false (no anchor → fall back to the HR bar); we never invent a
    /// "asleep" reading the strap did not bank. Pure + deterministic. (#531 / H8 consume)
    static func bandStateConfirmsAsleep(_ p: Period, bandSleepState: [(ts: Int, state: Int)]) -> Bool {
        let inBlock = bandSleepState.filter { $0.ts >= p.start && $0.ts <= p.end }
        guard !inBlock.isEmpty else { return false }
        let asleep = inBlock.reduce(0) { $0 + ($1.state == bandStateAsleep ? 1 : 0) }
        return Double(asleep) / Double(inBlock.count) >= morningReonsetBandAsleepFrac
    }

    // MARK: - Band sleep_state WAKE-veto (recover strap-disputed false wakes)

    // NOOP's cardiorespiratory stager is known to OVER-CALL wake: an EEG-free stager reads a still, low-HR
    // but not-quite-asleep epoch as wake far more often than the wearer was actually awake. WHOOP's OWN
    // per-second sleep-state band (the persisted v18 @81 high-nibble `(sb>>4)&3`: 0 wake/1 still/2 asleep/
    // 3 up — banked as `sleepStateJSON`, gridded by `sessionEpochSleepState`) is an INDEPENDENT scored
    // signal, not a re-derivation of ours. On real banded nights the strap scores "asleep"
    // (`bandStateAsleep`) across ~two-thirds of the epochs NOOP calls wake, while the reverse disagreement
    // (NOOP asleep, strap wake) is an order of magnitude smaller. So letting the strap's OWN "asleep"
    // verdict VETO an INTERIOR wake call recovers most of the spurious wake with near-zero downside.
    // Unlike the H8 consume confirm (which only ever KEEPS a whole borderline re-onset session), this
    // operates per EPOCH on the final hypnogram and only ever turns wake INTO sleep.

    /// Default-OFF gate for the band sleep_state WAKE-veto — off until PSG supports it, and the PSG
    /// harness currently says the OPPOSITE: against the 31-subject sleep-accel truth set the shipped
    /// recipe UNDER-calls wake (wake% 4.15 vs ~9.1 true, bias −4.92 pp, wake sensitivity 30.8%), so a
    /// veto that converts wake→light moves the population result AWAY from truth even though it fixes
    /// real strap-disputed false wakes on HR-inflated nights (the n=12 that motivated it). Flip to true
    /// only with PSG evidence in hand — `sleeppsg --section variants` prints the wake%/bias row this
    /// decision keys on. The mechanism stays fully tested behind the flag (tests pass `enabled: true`
    /// explicitly). An absent band stream (WHOOP 4.0 / unbanded window) is a no-op regardless.
    package static let bandStateWakeVetoEnabled: Bool = false

    /// #1210 item 2 (retroactive-rescore story): the new-nights-only cutoff. When the veto is flipped on
    /// (`bandStateWakeVetoEnabled = true`), a NON-ZERO cutoff (a unix second) restricts the correction to
    /// sessions whose `start >= cutoffTs` — nights already in history keep their raw efficiency, so flipping
    /// the default cannot silently re-score months of banked nights upward. `0` (the default) applies the
    /// veto to every banded night (the "just ship the one-time shift" path). Inert while the flag is off.
    /// Set this to the flip date at the same time as the flag. Mirrors Kotlin `bandStateWakeVetoCutoffTs`.
    static let bandStateWakeVetoCutoffTs: Int = 0

    /// The sleep stage a band-vetoed false-wake epoch is reclassified to. `bandStateAsleep` (band sleep_state == 2) means
    /// only "asleep" — the band carries NO light/deep/REM resolution — so the veto maps it to the generic,
    /// most-common sleep stage rather than inventing deep/REM detail the strap never asserted (deep/REM
    /// minutes feed the recovery gate; the veto must not inflate them). "light" is the honest projection of a
    /// bare "asleep".
    static let bandVetoRecoverStage: String = "light"

    /// #1210: a TRACE-ONLY line reporting what the (dormant) band wake-veto WOULD recover on a banded night,
    /// so a validator gathers the recovered-minutes distribution across real nights without any output change
    /// (the persisted hypnogram stays the flag-gated, unchanged one). Namespaced `bandVeto(shadow):` and free
    /// of a `day=` / `t=…s` token so `CaptureAccumulator` never counts it as a captured day. Mirrors Kotlin
    /// `bandVetoShadowLine`. (band sleep_state veto)
    static func bandVetoShadowLine(startTs: Int, recoveredMin: Double, rawEff: Double, shadowEff: Double) -> String {
        "bandVeto(shadow): startTs=\(startTs) recoveredMin=\(Int(recoveredMin.rounded())) "
            + "eff \(Int((rawEff * 100).rounded()))%->\(Int((shadowEff * 100).rounded()))%"
    }

    /// Band sleep_state WAKE-veto. Given a staged hypnogram `stages` (StageSegments tiling `[start, end]`)
    /// and the strap's OWN per-timestamp band sleep_state, reclassify INTERIOR wake epochs the strap itself
    /// scored "asleep" (`bandStateAsleep`) to `bandVetoRecoverStage`. Conservative by construction:
    ///   - ONLY `bandStateAsleep` (2) vetoes — a "still" (1) / "up" (3) / "wake" (0) band reading is LEFT as
    ///     wake, so the veto never blind-trusts the band, only its explicit "asleep";
    ///   - the LEADING wake block (sleep-onset latency, before the first sleep epoch) and the TRAILING wake
    ///     block (final-morning wake, after the last sleep epoch) are NEVER touched — the veto cannot move
    ///     sleep onset earlier or final wake later, it only recovers wake FLANKED by sleep;
    ///   - it only ever turns wake INTO sleep (raising efficiency), never sleep into wake.
    /// The band is gridded to the SAME 30 s epochs as `stagesJSON` / `sessionEpochMotion` via
    /// `sessionEpochSleepState`, so epoch i here is epoch i of the persisted `sleepStateJSON`. Empty band
    /// state, the flag off, or a hypnogram with no interior sleep → returns `stages` UNCHANGED (byte-
    /// identical). Pure + deterministic.
    /// (band sleep_state veto)
    static func applyBandStateWakeVeto(_ stages: [StageSegment], start: Int, end: Int,
                                       bandSleepState: [(ts: Int, state: Int)],
                                       enabled: Bool = bandStateWakeVetoEnabled,
                                       cutoffTs: Int = bandStateWakeVetoCutoffTs) -> [StageSegment] {
        guard enabled, !bandSleepState.isEmpty, !stages.isEmpty, end > start else {
            return stages
        }
        // #1210 item 2: new-nights-only gate. A non-zero cutoff spares nights that started before it (history
        // keeps its raw efficiency); `0` applies to every banded night. Inert while the flag is off.
        if cutoffTs > 0, start < cutoffTs { return stages }
        // Per-epoch band on the 30 s stagesJSON grid — byte-identical to the persisted sleepStateJSON.
        let states = sessionEpochSleepState(start: start, end: end, sleepState: bandSleepState)
        if states.isEmpty { return stages }
        let n = states.count
        // Epoch i spans [start + i·epochS, …); boundaries sit on 30 s edges, so expanding the segment tiling
        // to a per-epoch stage array and re-collapsing it is an exact round-trip (no-op when nothing changes).
        func epochStart(_ i: Int) -> Int { start + Int(Double(i) * epochS) }
        var labels = [String](repeating: "wake", count: n)
        for i in 0..<n {
            let t = epochStart(i)
            if let seg = stages.first(where: { $0.start <= t && t < $0.end })
                ?? stages.first(where: { $0.start <= t && t <= $0.end }) {
                labels[i] = seg.stage
            }
        }
        // Interior = [firstSleep, lastSleep]; leading/trailing wake blocks are excluded from the veto.
        guard let onset = labels.firstIndex(where: { $0 != "wake" }),
              let finalWake = labels.lastIndex(where: { $0 != "wake" }), onset <= finalWake else {
            return stages   // no sleep at all → nothing to recover
        }
        var changed = false
        for i in onset...finalWake where labels[i] == "wake" && states[i] == bandStateAsleep {
            labels[i] = bandVetoRecoverStage
            changed = true
        }
        if !changed { return stages }   // the band disputed nothing → byte-identical hypnogram
        // Re-collapse consecutive same-stage epochs back into segments tiling [start, end].
        var out: [StageSegment] = []
        for i in 0..<n {
            let segStart = epochStart(i)
            let segEnd = (i == n - 1) ? end : epochStart(i + 1)
            if let last = out.last, last.stage == labels[i] {
                out[out.count - 1].end = segEnd
            } else {
                out.append(StageSegment(start: segStart, end: segEnd, stage: labels[i]))
            }
        }
        if !out.isEmpty { out[out.count - 1].end = end }
        return out
    }

    /// Off-wrist HR-gap spans (#500). The contiguous HR-coverage gaps of at least `offWristHRGapMin`
    /// minutes WITHIN [p.start, p.end], as concrete `[start, end)` sub-intervals — a strong wrist-OFF
    /// proxy. Worn, the strap streams ~1 Hz HR (or PPG-derived HR on a 5/MG), so a real night yields no
    /// long gap; an off-wrist stretch flatlines to no HR samples and yields a span. The leading edge
    /// (`p.start` → first in-run sample) and trailing edge (last in-run sample → `p.end`) count too,
    /// and a run with NO in-run HR at all is one full-period gap. With NO HR data at all (no stream)
    /// this returns [] (the gravity-only path is left to the existing guards — we can't assert
    /// off-wrist without HR). These spans are UNIONed with the WRIST_OFF intervals by `offWristFraction`.
    static func offWristHRGapSpans(_ p: Period, hr: [HRSample]) -> [(start: Int, end: Int)] {
        if hr.isEmpty || p.end <= p.start { return [] }
        // Density gate (#507): only trust the HR-gap off-wrist proxy when the HR STREAM is dense enough
        // that a long gap is anomalous. A WHOOP 4.0 synced night is motion-reconstructed with sparse HR,
        // so its natural gaps must NOT read as off-wrist (that wrongly dropped a real night). Judge over
        // the whole stream so an off-wrist HOLE inside an otherwise dense, worn day (#500) is still caught.
        let sortedAll = hr.sorted { $0.ts < $1.ts }
        let streamSpan = sortedAll[sortedAll.count - 1].ts - sortedAll[0].ts
        if streamSpan >= hrDenseSpacingS && hr.count < streamSpan / hrDenseSpacingS { return [] }
        let gapS = offWristHRGapMin * 60
        let seg = rowsBetween(hr, start: p.start, end: p.end) { $0.ts }
        // No HR anywhere inside a run long enough to matter → the whole period is one gap.
        if seg.isEmpty { return (p.end - p.start) >= gapS ? [(start: p.start, end: p.end)] : [] }
        var spans: [(start: Int, end: Int)] = []
        // Leading edge: run start to first sample.
        if seg[0].ts - p.start >= gapS { spans.append((start: p.start, end: seg[0].ts)) }
        // Interior: any gap between consecutive in-run samples.
        for i in 1..<seg.count where seg[i].ts - seg[i - 1].ts >= gapS {
            spans.append((start: seg[i - 1].ts, end: seg[i].ts))
        }
        // Trailing edge: last sample to run end.
        if p.end - seg[seg.count - 1].ts >= gapS { spans.append((start: seg[seg.count - 1].ts, end: p.end)) }
        return spans
    }

    /// Fractional off-wrist coverage of a candidate run [p.start, p.end] in [0, 1] (#500).
    /// Design credited to j0b-dev's #504 analysis: instead of a binary drop on ANY HR gap or ANY single
    /// WRIST_OFF blip, we measure how much of the run is off-wrist and let the caller drop it only past
    /// `maxOffWristSleepFraction`. Coverage = (length of the UNION of) the HR-gap spans (`offWristHRGapSpans`)
    /// AND the supplied WRIST_OFF→WRIST_ON `wristOff` intervals, clipped to the run, divided by duration.
    /// Unioning avoids double-counting overlapping gap+event time. A real night with a small (<50%)
    /// off-wrist tail scores low and is kept; an all-day desk strap (HR-gap ≈100%, no events needed) or a
    /// session genuinely spent off the wrist scores high and is dropped.
    static func offWristFraction(_ p: Period, hr: [HRSample], wristOff: [(start: Int, end: Int)]) -> Double {
        let dur = p.end - p.start
        if dur <= 0 { return 0 }
        // Collect every off-wrist span, clipped to the run: HR-gap proxy spans + explicit wrist-off events.
        var spans = offWristHRGapSpans(p, hr: hr)
        for w in wristOff {
            let s = max(w.start, p.start), e = min(w.end, p.end)
            if e > s { spans.append((start: s, end: e)) }
        }
        if spans.isEmpty { return 0 }
        // Union the spans so overlapping gap+event time is counted once, then sum the covered length.
        spans.sort { $0.start < $1.start }
        var covered = 0, curStart = spans[0].start, curEnd = spans[0].end
        for sp in spans.dropFirst() {
            if sp.start <= curEnd {
                curEnd = max(curEnd, sp.end)              // overlapping/adjacent → extend
            } else {
                covered += curEnd - curStart             // disjoint → bank the run
                curStart = sp.start; curEnd = sp.end
            }
        }
        covered += curEnd - curStart
        return Double(covered) / Double(dur)
    }

    /// The off-wrist time of a run as disjoint `[start, end)` intervals, clipped to it: the union of the HR-gap
    /// proxy spans and the WRIST_OFF→WRIST_ON intervals, merged and sorted. The same spans `offWristFraction`
    /// measures, kept as intervals so the run can be cut.
    static func offWristUnion(_ p: Period, hr: [HRSample], wristOff: [(start: Int, end: Int)]) -> [(start: Int, end: Int)] {
        var spans = offWristHRGapSpans(p, hr: hr)
        for w in wristOff {
            let s = max(w.start, p.start), e = min(w.end, p.end)
            if e > s { spans.append((start: s, end: e)) }
        }
        if spans.isEmpty { return [] }
        spans.sort { $0.start < $1.start }
        var out: [(start: Int, end: Int)] = []
        var cur = spans[0]
        for sp in spans.dropFirst() {
            if sp.start <= cur.end { cur.end = max(cur.end, sp.end) } else { out.append(cur); cur = sp }
        }
        out.append(cur)
        return out
    }

    /// Cut the time the strap was off the wrist out of a sleep run that the fractional rule keeps (some
    /// off-wrist time, but under `maxOffWristSleepFraction`). Without this the whole run is kept and its start
    /// or end sweeps the off-wrist stretch in: a still, worn evening followed by an hour with the strap on the
    /// desk read as one nap that ended an hour after the strap was taken off. The worn pieces stay separate
    /// candidates for every other gate (`minSleepMin` drops the short ones). Runs with no off-wrist time, and
    /// runs the fractional rule drops anyway, are returned untouched, so a worn night is unchanged.
    ///
    /// `passesEarlierGates` is whatever the loop asks of a whole run before the off-wrist step (long enough,
    /// not an impossible span, confirmed by heart rate). A run that fails those is left whole so it is dropped
    /// for the same reason as before; cutting it first would hand a bad-clock artefact pieces short enough to
    /// slip under the span cap. From aansun/PHMNoop (a3dd71e44).
    static func trimOffWrist(_ runs: [Period], hr: [HRSample], wristOff: [(start: Int, end: Int)],
                             passesEarlierGates: (Period) -> Bool) -> [Period] {
        var out: [Period] = []
        for p in runs {
            guard p.stage == "sleep", passesEarlierGates(p) else { out.append(p); continue }
            let frac = offWristFraction(p, hr: hr, wristOff: wristOff)
            guard frac > 0, frac < maxOffWristSleepFraction else { out.append(p); continue }
            // Only the stretches that matter are cut: one that reaches the start or end of the run (the strap
            // came off at the end, or went on late) and one at least `offWristHRGapMin` long. A brief WRIST_OFF
            // blip in the middle of a worn night is not a reason to split it into two pieces too short to count.
            let gapS = offWristHRGapMin * 60
            let cuts = offWristUnion(p, hr: hr, wristOff: wristOff).filter {
                $0.start <= p.start || $0.end >= p.end || ($0.end - $0.start) >= gapS
            }
            guard !cuts.isEmpty else { out.append(p); continue }
            var cursor = p.start
            for span in cuts {
                if span.start > cursor { out.append(Period(stage: p.stage, start: cursor, end: span.start)) }
                cursor = max(cursor, span.end)
            }
            if p.end > cursor { out.append(Period(stage: p.stage, start: cursor, end: p.end)) }
        }
        return out
    }

    // MARK: - detectSleep (public)

    /// Detect sleep sessions from biometric streams. Empty/absent gravity → [].
    /// Gravity-only input degrades gracefully (HR/RR/resp refinements skipped).
    ///
    /// `tzOffsetSeconds` is the wall-clock UTC offset (TimeZone.current.secondsFromGMT)
    /// used ONLY to place each window's center on a LOCAL clock for the daytime
    /// false-sleep guard (#90). It defaults to 0 so the pure function and its tests stay
    /// UTC; the live call site (IntelligenceEngine) passes the device's real offset.
    /// `wristOff` is an optional list of off-wrist `[start, end)` intervals (unix seconds), paired from
    /// the strap's WRIST_OFF/WRIST_ON events by `AnalyticsEngine.offWristIntervals`. When the call site
    /// has them (IntelligenceEngine reads `store.events`), they sharpen the always-on HR-gap off-wrist
    /// backstop: a candidate run is dropped when its off-wrist coverage (HR-gap spans UNION these
    /// intervals) reaches `maxOffWristSleepFraction` of its duration — the FRACTIONAL rule from #504, so
    /// a real night with a short off-wrist tail survives (#500). Defaults to empty (HR-gap proxy only),
    /// so the pure function and its tests stay event-free.
    /// `bandSleepState` is the strap's OWN persisted v18 BAND sleep_state per timestamp (Interpreter's
    /// `(sb>>4)&3`: 0 wake / 1 still / 2 asleep / 3 up), used ONLY to CONSUME-confirm a borderline H7 morning
    /// re-onset (#531): a daytime block the strap itself scored predominantly "asleep" is KEPT even on a
    /// borderline HR dip. Default empty keeps pure-function callers/tests free of it; IntelligenceEngine
    /// passes the night window's persisted band state. It can only RESCUE a real-sleep block, never fabricate.
    /// `method` is the wearer's (`Method.stored`). Without one the nights are found by the original detector, as the tests of
    /// that detector want them.
    /// `sleepHRBaseline` (motion-corroborated wake, directive b): the wearer's PERSONALISED overnight HR band
    /// (`adaptiveOvernightHRBaseline`), used by `confirmSleepWithHR` in place of the day-median so a supplement /
    /// fitness era self-calibrates the sleep band. Default nil keeps the day-median (byte-identical to before);
    /// the live call site can thread a value derived from the trailing sleep history.
    package static func detectSleep(hr: [HRSample] = [],
                                   rr: [RRInterval] = [],
                                   resp: [RespSample] = [],
                                   gravity: [GravitySample],
                                   tzOffsetSeconds: Int = 0,
                                   wristOff: [(start: Int, end: Int)] = [],
                                   bandSleepState: [(ts: Int, state: Int)] = [],
                                   sleepHRBaseline: Double? = nil,
                                   traceSink: ((String) -> Void)? = nil,
                                   method: Method = .v2) -> [SleepSession] {
        detectSleepWithLattices(hr: hr, rr: rr, resp: resp, gravity: gravity,
                                tzOffsetSeconds: tzOffsetSeconds, wristOff: wristOff,
                                bandSleepState: bandSleepState,
                                sleepHRBaseline: sleepHRBaseline, traceSink: traceSink,
                                method: method).sessions
    }

    /// Detect and stage sleep sessions while also surfacing the Pass-2 V2 `StagedLattice` per detected session
    /// start timestamp whenever V2 staging ran, so provenance posteriors reuse the lattice without staging twice.
    static func detectSleepWithLattices(hr: [HRSample] = [],
                                               rr: [RRInterval] = [],
                                               resp: [RespSample] = [],
                                               gravity: [GravitySample],
                                               tzOffsetSeconds: Int = 0,
                                               wristOff: [(start: Int, end: Int)] = [],
                                               bandSleepState: [(ts: Int, state: Int)] = [],
                                               sleepHRBaseline: Double? = nil,
                                               traceSink: ((String) -> Void)? = nil,
                                               method: Method = .v2) -> (sessions: [SleepSession], v2Lattices: [Int: SleepStagerV2.StagedLattice]) {
        if let traceSink {
            let result = detectSleepUncached(hr: hr, rr: rr, resp: resp, gravity: gravity,
                                             tzOffsetSeconds: tzOffsetSeconds, wristOff: wristOff,
                                             bandSleepState: bandSleepState, method: method,
                                             sleepHRBaseline: sleepHRBaseline, traceSink: traceSink)
            return (result.sessions, result.v2Lattices)
        }
        let key = DetectKey(
            grav: StreamFingerprint.of(gravity, ts: { $0.ts }, quant: {
                StreamFingerprint.gravityQuant(x: $0.x, y: $0.y, z: $0.z)
            }),
            hr: StreamFingerprint.of(hr, ts: { $0.ts }, quant: { Int($0.bpm) }),
            rr: StreamFingerprint.of(rr, ts: { $0.ts }, quant: { Int($0.rrMs) }),
            resp: StreamFingerprint.of(resp, ts: { $0.ts }, quant: { $0.raw }),
            tz: tzOffsetSeconds,
            wristOff: StreamFingerprint.of(wristOff, ts: { $0.start }, quant: { $0.end }),
            band: StreamFingerprint.of(bandSleepState, ts: { $0.ts }, quant: { $0.state }),
            method: method,
            sleepHRBaseline: sleepHRBaseline)
        let cached = detectSleepCache.value(key) {
            detectSleepUncached(hr: hr, rr: rr, resp: resp, gravity: gravity,
                                tzOffsetSeconds: tzOffsetSeconds, wristOff: wristOff,
                                bandSleepState: bandSleepState, method: method,
                                sleepHRBaseline: sleepHRBaseline, traceSink: nil)
        }
        return (cached.sessions, cached.v2Lattices)
    }

    private struct DetectKey: Hashable {
        let grav: StreamFingerprint; let hr: StreamFingerprint
        let rr: StreamFingerprint; let resp: StreamFingerprint
        let tz: Int
        let wristOff: StreamFingerprint; let band: StreamFingerprint
        let method: Method
        let sleepHRBaseline: Double?
    }
    private struct DetectResult: Sendable {
        let sessions: [SleepSession]
        let v2Lattices: [Int: SleepStagerV2.StagedLattice]
    }
    /// ≈ the number of distinct days in a scoring window; FIFO-evicted, holds only small session arrays + lattices.
    private static let detectSleepCache = AnalyticsMemoCache<DetectKey, DetectResult>(capacity: 40)

    /// The selected detection and staging pipeline, with memoization at the public entry point.
    private static func detectSleepUncached(hr: [HRSample],
                                            rr: [RRInterval],
                                            resp: [RespSample],
                                            gravity: [GravitySample],
                                            tzOffsetSeconds: Int,
                                            wristOff: [(start: Int, end: Int)],
                                            bandSleepState: [(ts: Int, state: Int)],
                                            method: Method,
                                            sleepHRBaseline: Double? = nil,
                                            traceSink: ((String) -> Void)? = nil) -> DetectResult {
        let grav = gravity.sorted { $0.ts < $1.ts }
        if grav.count < 2 { return DetectResult(sessions: [], v2Lattices: [:]) }

        let hrS = hr.sorted { $0.ts < $1.ts }
        let rrS = rr.sortedByTsStable()   // stable: keeps #823 emission order within a second
        let respS = resp.sorted { $0.ts < $1.ts }

        let baseline = hrBaseline(hrS)
        // Sparse-gravity gate (#308): an un-unlocked WHOOP 5.0 backfills mostly v18/v26 records
        // where gravity is clumped (~25% coverage), so the gravity-only spine fragments the night.
        // ONLY when sparse do the three robustness branches engage; a dense 4.0 night is `false`
        // here and follows the exact original path (byte-identical).
        let sparse = isGravitySparse(grav, hr: hrS)

        let deltas = gravityDeltas(grav)
        let flags = classifyStill(grav, deltas)
        var runs = buildRuns(grav, flags, sparse: sparse, hr: hrS, baseline: baseline)
        runs = mergePeriods(runs)
        let minSleepS = minSleepMin * 60
        // #1937: a night whose sleep runs are ALL shorter than minSleepMin yields NO session at all,
        // however much sleep they add up to. A real capture: five runs, 298 minutes of detected sleep,
        // every one dropped for being about a minute short, and the night vanished.
        //
        // The bridge that exists to re-stitch fragments was switched off, because it is gated on the
        // night being SPARSE (#308, so a dense night kept its original path byte-for-byte) and the night
        // was dense. On the reporting device gravity coverage was 99.9%: the rescue was declined
        // precisely because the data was good.
        //
        // So the bridge also runs when the night is fragmented to nothing. The gate is deliberately
        // "today's answer is zero": if any single run already clears the floor this is false and the
        // sparse rule decides exactly as before, so a night that currently scores cannot change. It can
        // only turn nothing into something.
        //
        // Requiring the SUM to clear the floor keeps a handful of brief stirs from becoming a night, and
        // the bridge's own rules still apply underneath — a gap longer than sparseBridgeGapMin, an
        // intervening active run that is too long, or HR above the sleep band all still refuse. This
        // enables the attempt; it does not weaken what the attempt checks.
        //
        // Deliberately NOT passed to buildRuns above, which takes its own `sparse` for the HR-vouched
        // gap rule. That decides how runs are FORMED, so widening it would change the input to
        // everything downstream including nights that currently score. This only re-stitches runs that
        // are already built, and only when every one of them was about to be discarded.
        // Evaluated unconditionally rather than short-circuited behind `sparse`, so the trace can
        // report what it actually was on a sparse night too. It is a filter/map/sum over a handful of
        // runs.
        let fragmentedToNothing = isFragmentedToNothing(
            runs.filter { $0.stage == "sleep" }.map { $0.end - $0.start }, minSleepS: minSleepS)
        let bridgeEnabled = sparse || fragmentedToNothing
        // Re-stitch sleep runs fragmented by gravity dropouts, before minSleepMin.
        let runsBeforeBridge = traceSink == nil ? 0 : runs.filter { $0.stage == "sleep" }.count
        // #737: capture the per-pair reasons BEFORE the merge mutates `runs`, so a bridge that changed
        // nothing still says why (gapTooLong / hrOutOfBand / overlap) instead of only before==after.
        let onsetRuns = method == .v3 && bridgeEnabled
            ? onsetEvidenceRuns(buildRuns(grav, flags), hr: hrS, baseline: baseline)
            : runs
        let bridgeResult = bridgeSparseSleepTraced(runs, sparse: bridgeEnabled, hr: hrS, baseline: baseline)
        let bridgeAttempts = bridgeResult.1
        runs = bridgeResult.0.map { period in
            let onset = method == .v3 ? conservativeOnset(for: period, evidence: onsetRuns) : period.start
            guard onset > period.start else { return period }
            traceSink?(GateTrace.runLine(index: -1, startTs: onset, endTs: period.end,
                verdict: .kept, gate: "conservativeOnset",
                detail: "leadingMin=\((onset - period.start) / 60) previousStartTs=\(period.start) anchorStartTs=\(onset)"))
            return Period(stage: period.stage, start: onset, end: period.end)
        }
        // Sleep & Rest test mode (E3): record the bridge result, so a night rescued from fragmentation
        // is visible. Emitted whenever the bridge was ENABLED (sparse, or #1937's fragmented-to-nothing
        // night) and only when tracing. Side-effect-only.
        if let traceSink, bridgeEnabled {
            let runsAfterBridge = runs.filter { $0.stage == "sleep" }.count
            // BOTH gates are reported, always, as their own k=v keys. The line used to hardcode
            // `sparse=true`, which since #1937 could contradict the `sparse=false` on the summary line
            // beside it. Emitting both (rather than one "why" naming the winner) keeps the key set
            // identical on every night, which is what a reader diffing two nights, and any k=v parser,
            // needs.
            traceSink(GateTrace.runLine(index: -1, startTs: 0, endTs: 0,
                verdict: runsAfterBridge < runsBeforeBridge ? .kept : .dropped, gate: "sparseBridge",
                detail: "sparse=\(sparse) fragmentedToNothing=\(fragmentedToNothing) "
                    + "gapMin=\(sparseBridgeGapMin) runsBefore=\(runsBeforeBridge) runsAfter=\(runsAfterBridge)"))
            // #737: one line per pair the bridge CONSIDERED, each naming what it decided.
            //
            // #1657 changed what an empty list MEANS, so the wording changed with it. It used to mean
            // "the fragments are separated by active runs", because such a pair could never be reached —
            // that absence was the diagnosis. A single short active run is now a considered pair, so an
            // empty list can only mean there was no candidate at all: one sleep run, or fragments split
            // by two or more consecutive active runs. Leaving the old text would have pointed the next
            // reader at a cause that had just been removed.
            if bridgeAttempts.isEmpty {
                traceSink(GateTrace.runLine(index: -1, startTs: 0, endTs: 0, verdict: .dropped,
                    gate: "sparseBridge",
                    detail: "no candidate pairs (one sleep run, or fragments split by consecutive active runs)"))
            }
            for (i, a) in bridgeAttempts.enumerated() {
                traceSink(GateTrace.runLine(index: -1, startTs: 0, endTs: 0,
                    verdict: a.bridged ? .kept : .dropped, gate: "sparseBridgePair",
                    detail: "pair=\(i) gapMin=\(a.gapMin) activeMin=\(a.activeMin) activeCapMin=\(a.activeCapMin) "
                        + "hrInSleepBand=\(a.hrInSleepBand) reason=\(a.reason)"))
            }
        }

        // Off-wrist time inside a run the fractional rule keeps is cut out of it (see `trimOffWrist`), so a
        // session never claims the hours the strap was off the wrist.
        runs = trimOffWrist(runs, hr: hrS, wristOff: wristOff) { p in
            (p.end - p.start) > minSleepS && (p.end - p.start) <= maxMainSleepSpanS
                && confirmSleepWithHR(p, hr: hrS, baseline: baseline, grav: grav, sleepHRBaseline: sleepHRBaseline)
        }
        var sessions: [SleepSession] = []
        var v2Lattices: [Int: SleepStagerV2.StagedLattice] = [:]
        // Continuous-sleep chain tracking so a real overnight sleep that runs PAST the daytime-band
        // start (a late wake, or a brief morning stir then back to sleep that leaves the tail as its
        // own daytime-centered run) is NOT mistaken for an isolated daytime nap and rejected — which
        // truncated the displayed wake time to ~late morning. A daytime run skips the nap guard ONLY
        // when it directly continues (≤ nightContinuationGap) a chain that BEGAN overnight; isolated
        // daytime stillness (hours after waking) still faces the full guard.
        // Reimplemented from @vulnix0x4's PR #353.
        let continuationGapS = nightContinuationGapMin * 60
        var chainPrevEnd: Int? = nil       // end of the last accepted sleep run
        var chainFromOvernight = false     // did the current contiguous chain begin overnight?
        // Sleep & Rest test mode (E2): each candidate sleep run emits ONE verdict line naming the gate
        // that kept or dropped it. The decisions below are byte-identical to the untraced path; the
        // `traceSink?(...)` calls are the only addition and never alter `sessions`. `runIndex` counts
        // only sleep-stage runs so the trace numbers match the candidate ordinal.
        var runIndex = -1
        // #737 follow-up: counters for the one-line detection summary emitted before `return` (below).
        // Trace-only — never read back into `sessions`, so the untraced path stays byte-identical. They
        // make the "slept 8h, app shows 1h" shape legible at a glance: a big detectedSpan with most runs
        // dropped by the 60-min gate is the fragmentation signature.
        var sleepRunsSeen = 0
        var minSleepDrops = 0
        var firstSleepStart = Int.max
        var lastSleepEnd = 0
        for p in runs {
            if p.stage != "sleep" { continue }
            runIndex += 1
            sleepRunsSeen += 1
            firstSleepStart = min(firstSleepStart, p.start)
            lastSleepEnd = max(lastSleepEnd, p.end)
            let spanMin = (p.end - p.start) / 60
            if (p.end - p.start) <= minSleepS {
                // A short run that directly CONTINUES an already-accepted run within nightContinuationGapMin
                // is that night's tail, not an isolated fragment. Dropping it ended the night at the previous
                // run: a 55-minute last stretch went, and the wake came out over an hour early, with wake
                // time, in-bed total, efficiency and the Apple Health export inheriting it. An unattached
                // short run is still dropped, so the floor keeps rejecting stray daytime stillness, and the
                // later gates (span cap, HR confirm, daytime guard) still apply to the tail. The aggregate's
                // fragment bridge (#777/#705) already folds such neighbours into one night with the gap awake.
                // Adopted from gdorgian/noop (a73347999).
                let continuesAccepted = chainPrevEnd.map { p.start - $0 <= continuationGapS } ?? false
                guard continuesAccepted else {
                    minSleepDrops += 1
                    traceSink?(GateTrace.runLine(index: runIndex, startTs: p.start, endTs: p.end,
                        verdict: .dropped, gate: "minSleepMin",
                        detail: "spanMin=\(spanMin) minSleepMin=\(minSleepMin)"))
                    continue
                }
                traceSink?(GateTrace.runLine(index: runIndex, startTs: p.start, endTs: p.end,
                    verdict: .kept, gate: "minSleepMinTail",
                    detail: "spanMin=\(spanMin) minSleepMin=\(minSleepMin) "
                        + "gapMin=\((p.start - (chainPrevEnd ?? p.start)) / 60) "
                        + "continuationGapMin=\(nightContinuationGapMin)"))
            }
            // H4 physiological in-bed span cap (#547/#531/#509 tail): a single assembled main-sleep run
            // longer than ~16 h is a bad-clock artefact (a frozen still stretch banked under a stale/wrong
            // clock), not a real night. Drop it rather than report (or truncate to) a 12 h+ "sleep" — an
            // over-long block can't be trusted to assert a span at all, and truncating would fabricate a
            // wake time. Checked before staging so the artefact never reaches the aggregate.
            if (p.end - p.start) > maxMainSleepSpanS {
                traceSink?(GateTrace.runLine(index: runIndex, startTs: p.start, endTs: p.end,
                    verdict: .dropped, gate: "maxMainSleepSpanS",
                    detail: "spanMin=\(spanMin) maxMainSleepSpanMin=\(maxMainSleepSpanS / 60)"))
                continue
            }
            guard hasPositiveWear(p, hr: hrS) else {
                traceSink?(GateTrace.runLine(index: runIndex, startTs: p.start, endTs: p.end,
                    verdict: .dropped, gate: "wearEvidence", detail: "no valid in-window wear"))
                continue
            }
            if !confirmSleepWithHR(p, hr: hrS, baseline: baseline, grav: grav, sleepHRBaseline: sleepHRBaseline) {
                traceSink?(GateTrace.runLine(index: runIndex, startTs: p.start, endTs: p.end,
                    verdict: .dropped, gate: "hrConfirm",
                    detail: "hrSleepBaselineMult=\(hrSleepBaselineMult) baseline=\(baseline.map { Int($0) } ?? -1)"))
                continue
            }
            // Off-wrist backstop (#500), FRACTIONAL rule (design credited to j0b-dev's #504 analysis):
            // a wrist-OFF stretch is still gravity with no HR, so it slips past both the gravity spine
            // and the daytime guard's "missing data" path. Measure off-wrist COVERAGE — the union of the
            // run's long HR-coverage gaps (the must-have proxy) and any WRIST_OFF→WRIST_ON intervals
            // overlapping it — and drop the run only when that reaches maxOffWristSleepFraction of its
            // duration. This no longer nukes a real night that over-extends into a SHORT (<50%) off-wrist
            // morning tail, or that holds a single stray WRIST_OFF blip, while an all-day desk strap
            // (≈100% gap) is still dropped. Checked BEFORE the night-tail exemption: off-wrist time is
            // off-wrist day or night and must NOT ride a continuation chain. It does NOT re-anchor the
            // chain (the run is simply skipped).
            let offFrac = offWristFraction(p, hr: hrS, wristOff: wristOff)
            if offFrac >= maxOffWristSleepFraction {
                traceSink?(GateTrace.runLine(index: runIndex, startTs: p.start, endTs: p.end,
                    verdict: .dropped, gate: "offWrist",
                    detail: "offWristFrac=\(round2(offFrac)) max=\(maxOffWristSleepFraction)"))
                continue
            }
            // Daytime false-sleep guard (#90): a window centered in the local daytime band
            // must clear a stricter bar (≥daytimeMinSleepMin AND a real resting-HR dip).
            // Overnight windows skip this entirely. restingHR is computed here (reused below).
            let resting = sessionRestingHR(start: p.start, end: p.end, hr: hrS)
            let continuesChain = chainPrevEnd.map { p.start - $0 <= continuationGapS } ?? false
            let isNightTail = continuesChain && chainFromOvernight   // the night's tail, not a nap
            // H7 (#531): when the prior accepted chain BEGAN overnight, its wake (`chainPrevEnd`) anchors the
            // morning-stillness window. A daytime block beginning within it that is NOT a night-tail must
            // clear the STRONGER re-onset bar — killing the 9 am phantom nap of residual post-wake stillness
            // while keeping a genuine second sleep. Outside the window the guard is the ordinary daytime bar.
            let morningWakeEnd = chainFromOvernight ? chainPrevEnd : nil
            let isDaytime = isDaytimeCenter(p, tzOffsetSeconds: tzOffsetSeconds)
            // Evaluate the morning-stillness guard ONLY when the run is daytime-centered, preserving the
            // original short-circuit (overnight runs never call it). The boolean used to `continue` below
            // is identical to the original combined condition.
            let passesMorning = isDaytime
                ? passesMorningStillnessGuard(p, restingHR: resting, baseline: baseline,
                                              morningWakeEnd: morningWakeEnd,
                                              bandSleepState: bandSleepState)
                : true
            if isDaytime, !passesMorning, !isNightTail {
                let gateName = (morningWakeEnd != nil) ? "morningStillness" : "daytimeGuard"
                traceSink?(GateTrace.runLine(index: runIndex, startTs: p.start, endTs: p.end,
                    verdict: .dropped, gate: gateName,
                    detail: "daytime=true restingHR=\(resting ?? -1) baseline=\(baseline.map { Int($0) } ?? -1) nightTail=false"))
                continue
            }
            let staged = SleepStagerV2.stageSessionWithLattice(start: p.start, end: p.end, grav: grav,
                                                               hr: hrS, rr: rrS, resp: respS)
            let rawStages = staged.segments
            v2Lattices[p.start] = staged.lattice
            // Band sleep_state WAKE-veto: recover INTERIOR false-wake epochs the strap's OWN band
            // (`bandSleepState`) scored "asleep". No-op when the band is absent (WHOOP 4.0) or the flag is
            // off. Efficiency below is then
            // computed on the corrected stages, so a night NOOP over-called wake on reports true efficiency.
            let stages = applyBandStateWakeVeto(rawStages, start: p.start, end: p.end,
                                                bandSleepState: bandSleepState)
            let eff = efficiency(start: p.start, end: p.end, stages: stages)
            let figures = nightFigures(start: p.start, end: p.end, hr: hrS, rr: rrS)
            sessions.append(SleepSession(start: p.start, end: p.end, efficiency: eff, stages: stages,
                                         restingHR: figures.restingHR, avgHRV: figures.avgHRV, readings: figures.readings))
            traceSink?(GateTrace.runLine(index: runIndex, startTs: p.start, endTs: p.end,
                verdict: .kept, gate: "accepted",
                detail: "spanMin=\(spanMin) eff=\(round2(eff)) restingHR=\(resting ?? -1) daytime=\(isDaytime)"))
            // #1210 shadow: the band wake-veto is dormant (default-off), but its recovered-vs-reverse ratio
            // can only come from banded nights. When a band stream is present, compute what the veto WOULD
            // recover and trace it — OUTPUT-NEUTRAL: `stages`/`eff` persisted above are the flag-gated
            // (unchanged) values and nothing reads `shadowStages`. Guarded on `traceSink`, so it fires ONLY
            // while a diagnostic is collecting (zero production cost). Retire once the flip (#1210) lands.
            if let traceSink, !bandStateWakeVetoEnabled, !bandSleepState.isEmpty {
                // `cutoffTs: 0` on purpose: the shadow measures the FULL veto potential across EVERY banded
                // night (history included) to build the validation distribution, independent of whatever
                // new-nights cutoff the eventual flip uses.
                let shadowStages = applyBandStateWakeVeto(rawStages, start: p.start, end: p.end,
                                                          bandSleepState: bandSleepState,
                                                          enabled: true, cutoffTs: 0)
                let shadowEff = efficiency(start: p.start, end: p.end, stages: shadowStages)
                let recoveredMin = (shadowEff - eff) * Double(p.end - p.start) / 60.0
                if recoveredMin >= 1.0 {
                    traceSink(bandVetoShadowLine(startTs: p.start, recoveredMin: recoveredMin,
                                                 rawEff: eff, shadowEff: shadowEff))
                }
            }
            // A run that does NOT continue the chain re-anchors it on this run's onset.
            if !continuesChain { chainFromOvernight = isOvernightOnset(p.start, tzOffsetSeconds: tzOffsetSeconds) }
            chainPrevEnd = p.end
        }
        sessions.sort { $0.start < $1.start }
        // #737 follow-up: one glanceable line summarising the whole detection pass. A large
        // `detectedSpanMin` with most runs `droppedMinSleep` and a small `survivingSpanMin` is exactly
        // the "slept ~8h, only ~1h confirmed" fragmentation the field reports describe — this makes it
        // readable without hand-summing the per-run lines above. Trace-only.
        if let traceSink {
            let detectedSpanMin = lastSleepEnd > firstSleepStart ? (lastSleepEnd - firstSleepStart) / 60 : 0
            let survivingSpanMin = sessions.reduce(0) { $0 + ($1.end - $1.start) } / 60
            traceSink("sleep-detect summary: sleepRuns=\(sleepRunsSeen) droppedMinSleep=\(minSleepDrops) "
                + "kept=\(sessions.count) detectedSpanMin=\(detectedSpanMin) survivingSpanMin=\(survivingSpanMin) "
                + "sparse=\(sparse) grav=\(grav.count) hr=\(hrS.count)")
        }
        return DetectResult(sessions: sessions, v2Lattices: v2Lattices)
    }

    /// asleep / scored in-bed in [0, 1]. Unscored segments are excluded from both asleep and in-bed denominator.
    static func efficiency(start: Int, end: Int, stages: [StageSegment]) -> Double {
        let inBed = Double(end - start)
        if inBed <= 0 { return 0 }
        let unscored = stages.filter { SleepStageVocabulary.isUnscored($0.stage) }.reduce(0.0) { $0 + Double($1.end - $1.start) }
        let scoredSpan = max(0.0, inBed - unscored)
        guard scoredSpan > 0 else { return 0 }
        let wake = stages.filter { SleepStageVocabulary.isWake($0.stage) }.reduce(0.0) { $0 + Double($1.end - $1.start) }
        let asleep = max(0.0, scoredSpan - wake)
        return min(1.0, asleep / scoredSpan)
    }

    // MARK: - Per-epoch motion (H8 — persisted beside stagesJSON)

    /// The per-epoch MOTION magnitudes for a session window, on the SAME 30 s epoch grid as
    /// `stagesJSON` (one entry per epoch, in order). Each value is the epoch's summed |Δgravity| — the strap's
    /// own motion signal, banked so later passes and the UI can read per-epoch movement without re-reading the
    /// raw gravity stream. Returns `[]` when the window has too little gravity to grid, so the caller persists
    /// NULL (no fabricated zero series). Pure + deterministic. (H8)
    static func sessionEpochMotion(start: Int, end: Int, grav: [GravitySample]) -> [Double] {
        let seg = rowsBetween(grav, start: start, end: end) { $0.ts }
        guard seg.count >= 2, end > start else { return [] }
        var counts = [Double](repeating: 0, count: Int((Double(end - start) / epochS).rounded(.up)))
        for (sample, delta) in zip(seg, gravityDeltas(seg)) {
            counts[min(Int(Double(sample.ts - start) / epochS), counts.count - 1)] += delta
        }
        return counts
    }

    /// #175: the strap's OWN band sleep_state (0 wake/1 still/2 asleep/3 up) gridded onto the SAME 30 s
    /// epoch grid `stagesJSON` / `sessionEpochMotion` use, so the caller can persist it via
    /// `WhoopStore.persistSessionSleepState` and the H7 re-onset CONFIRM guard can read it back as timestamped
    /// `(startTs + i*epochS, state)` samples. Returns EMPTY when the session carries no band-state samples
    /// (a WHOOP 4.0, or an unbanded window) — an absent signal stays absent, never a fabricated array. When
    /// present, each epoch takes the band's LAST reported state within its `[start+i·30, start+(i+1)·30)`
    /// window; an epoch with no sample of its own CARRIES FORWARD the previous epoch's state (band state is a
    /// step function). Leading epochs before the first sample take the first sample's state. The band code is
    /// carried VERBATIM — this never converts an unproven code into a derived stage; consumers decide meaning.
    static func sessionEpochSleepState(start: Int, end: Int,
                                              sleepState: [(ts: Int, state: Int)]) -> [Int] {
        let seg = rowsBetween(sleepState, start: start, end: end) { $0.ts }.sorted { $0.ts < $1.ts }
        guard !seg.isEmpty, end > start else { return [] }
        let nEpochs = max(1, Int(ceil(Double(end - start) / epochS)))
        var out = [Int](repeating: seg[0].state, count: nEpochs)   // lead-in = first sample's state
        var last = seg[0].state
        var si = 0
        for i in 0..<nEpochs {
            let epochEnd = start + Int(Double(i + 1) * epochS)
            // Advance through every sample that falls in/at-or-before this epoch's window; the LAST one wins.
            while si < seg.count && seg[si].ts < epochEnd {
                last = seg[si].state
                si += 1
            }
            out[i] = last   // carry-forward when the epoch had no sample of its own
        }
        return out
    }

    // MARK: - Peaks

    /// Local-maxima peak finder mirroring scipy.find_peaks(distance, height):
    /// a sample is a peak if strictly greater than both neighbours and ≥ height;
    /// peaks closer than `distance` are resolved by keeping the taller.
    static func findPeaks(_ x: [Double], distance: Int, height: Double) -> [Int] {
        let n = x.count
        if n < 3 { return [] }
        var candidates: [Int] = []
        var i = 1
        while i < n - 1 {
            if x[i] > x[i - 1] && x[i] >= height {
                // handle flat plateaus: find right edge of the plateau
                var j = i
                while j + 1 < n && x[j + 1] == x[i] { j += 1 }
                if j + 1 < n && x[j + 1] < x[i] {
                    candidates.append((i + j) / 2)  // plateau midpoint
                }
                i = j + 1
            } else {
                i += 1
            }
        }
        if distance <= 1 || candidates.isEmpty { return candidates }
        // Enforce minimum distance: greedily keep tallest, scipy-style. Tie-break on the lower
        // index so equal-height peaks resolve deterministically and identically to the Android
        // port's stable sort (Swift's sorted(by:) is not guaranteed stable).
        let byHeight = candidates.sorted { x[$0] != x[$1] ? x[$0] > x[$1] : $0 < $1 }
        var keep = [Bool](repeating: true, count: candidates.count)
        let indexOf = Dictionary(uniqueKeysWithValues: candidates.enumerated().map { ($1, $0) })
        for p in byHeight {
            guard let pi = indexOf[p], keep[pi] else { continue }
            for (qi, q) in candidates.enumerated() where qi != pi && keep[qi] {
                if abs(q - p) < distance { keep[qi] = false }
            }
        }
        return candidates.enumerated().filter { keep[$0.offset] }.map { $0.element }.sorted()
    }

    // MARK: - Respiration rate from R-R (RSA) — WHOOP5 on-wire path

    /// RSA tachogram resample rate (Hz). 4 Hz is the standard HRV resample grid.
    static let rsaResampleHz = 4.0

    /// Moving-mean detrend window for the RSA tachogram (seconds).
    static let rsaDetrendWindowS = 8.0

    /// Minimum spacing between breath peaks on the tachogram (seconds) → ≤24 bpm.
    static let rsaMinPeakDistanceS = 2.5

    /// Per-window length for the per-window rate estimate (seconds).
    static let rsaWindowS = 300.0

    /// #977: wall-clock seconds a beat-to-beat step may exceed its own RR before the series is treated
    /// as SPLICED there. `ts` is whole seconds, so a 1 s discrepancy is quantisation, not a gap; the
    /// blocks that prompted this were 30-45 s. PROVISIONAL, like `coveragePlausibleCeiling` - wide
    /// enough that only an unambiguous dropout trips it, and deliberately not tuned to a corpus.
    static let rsaGapToleranceS = 3.0

    /// Physiologic breath-interval band (seconds): 0.1–0.4 Hz = 6–24 breaths/min.
    static let rsaMinBreathIntervalS = 2.5   // 24 bpm
    static let rsaMaxBreathIntervalS = 10.0  // 6 bpm

    /// Half-width, as a fraction of the window's median breath interval, of the intervals averaged into
    /// that window's rate (`rsaAnchoredMeanInterval`).
    static let rsaIntervalBand = 0.4

    /// One window's breath interval: the MEAN of the intervals within ±`rsaIntervalBand` of their median.
    ///
    /// Peak positions sit on the 0.25 s resample grid and, on a piecewise-linear tachogram, near beat
    /// times, so single intervals come in coarse steps. The median of such values is itself one of those
    /// steps, which left the nightly rate on a handful of values (60/4.25 = 14.12 for every true rate
    /// from about 13.3 to 15.0 in a 7 h synthetic replay). Averaging the ~60 intervals of a window
    /// cancels the grid jitter; anchoring on the median keeps the #958 protection, since a missed
    /// breath (≈2× the median) or a split one (≈0.5×) falls outside the band and is not averaged in.
    /// Replay over 11–17 bpm, three nights each: mean absolute error 0.63 → 0.06 bpm. From
    /// bogaczcyprien-svg/noop (d1219e3d3).
    static func rsaAnchoredMeanInterval(_ intervals: [Double]) -> Double {
        let med = HRVAnalyzer.median(intervals)
        guard med > 0.0 else { return med }
        var sum = 0.0
        var count = 0
        for iv in intervals where abs(iv - med) <= rsaIntervalBand * med {
            sum += iv
            count += 1
        }
        return count > 0 ? sum / Double(count) : med
    }

    /// THE canonical plausible sleeping-respiratory-rate band (bpm). The RSA peak-pick below can
    /// yield 6–8 bpm at its noise floor, but every consumer (illness/readiness gates) only acts on
    /// 8–25 — so respRateFromRR clamps its output to this band (NaN outside it) and the stored
    /// value can never disagree with what's acted on. Mirrors Android SleepStager.
    static let respPlausibleRangeBpm: ClosedRange<Double> = 8.0...25.0

    /// APPROXIMATE respiratory rate (breaths/min) from the R-R interval stream via
    /// respiratory sinus arrhythmia (RSA), for use when no raw resp ADC channel is
    /// available (WHOOP5 v18 wire is RR-only; resp ADC is WHOOP4 / cloud-only).
    ///
    /// This is an ON-DEVICE ESTIMATE, NOT a cloud/clinical respiration measurement.
    /// It recovers the breathing-modulation of beat-to-beat timing, which tracks but
    /// does not equal a chest-band / capnography rate.
    ///
    /// Pipeline (per matched in-bed session [start, end], unix SECONDS):
    ///   1. Restrict RR ROWS to ts in [start, end] and apply the same range test
    ///      HRVAnalyzer.rangeFilter applies, keeping the rows so `ts` survives (#977).
    ///   2. Reconstruct beat times by cumulatively summing the kept RR intervals
    ///      from the first in-bed beat, yielding an (irregular) tachogram, and note
    ///      where the wall clock outran the beats (#977) — the cumulative sum cannot
    ///      represent a dropout, so those points are splices, not elapsed time.
    ///   3. Resample the tachogram onto a uniform ~4 Hz grid by linear interpolation.
    ///   4. Detrend: subtract a centered moving mean (rsaDetrendWindowS).
    ///   5. Per ~5-min window, SKIPPING any window containing a splice: findPeaks
    ///      (min distance rsaMinPeakDistanceS) on the detrended grid, keep peak-to-peak
    ///      intervals in the 6–24 bpm band, rate = 60 / median(intervals). Take the
    ///      median across windows.
    ///
    /// Known bound on the splice skip (#977): step 4's centered mean spans ±rsaDetrendWindowS/2, so a
    /// splice just inside one window's edge leaves ~4 s of contaminated samples at the neighbouring
    /// window's edge. That window is KEPT deliberately — discarding five minutes to avoid four seconds
    /// costs far more data than it saves, and both medians (over intervals, then over windows) dilute a
    /// single spurious peak among a five-minute window's worth.
    /// Returns NaN when too few intervals survive (honest no-data).
    static func respRateFromRR(_ rr: [RRInterval], start: Int, end: Int) -> Double {
        let nan = Double.nan
        if end <= start { return nan }

        // 1. In-bed RR rows in chronological order, range-filtered. STABLE sort: step 2 reconstructs
        // beat times by cumulative sum, so the order of a second's beats moves every subsequent beat
        // time and with it the RSA estimate. Kotlin's twin uses sortedBy, stable by contract. (#823)
        //
        // #977: the ROWS are kept, not just their values, because `ts` is the only signal that a beat is
        // missing. Beats lost before storage never enter the array, so contiguity derived from rejection
        // (cleanRRGapAware) cannot see them - it takes only [Double] and has no clock. Filtering the rows
        // by the same predicate `HRVAnalyzer.rangeFilter` applies keeps the surviving VALUES identical
        // (it is an order-preserving range test), which RespRateGapAwareTests pins.
        let inBedRows = rowsBetween(rr, start: start, end: end) { $0.ts }
            .sortedByTsStable()
            .filter { Double($0.rrMs) >= HRVAnalyzer.rrMinMs && Double($0.rrMs) <= HRVAnalyzer.rrMaxMs }

        // Beat-accuracy gate (#882/#883): RSA needs per-beat-accurate TIMING - each row's wall-clock gap
        // must be ≈ its own R-R value. A BANKED stream (an Oura overnight IBI stamps a whole record of
        // intervals on one coarse ring-time) fails this, and the estimate it produces is not physiology;
        // return NaN instead. Beat-accurate callers (WHOOP R-R, the synthetic RSA fixtures) measure ~100%
        // and pass unchanged. Needs a few beats to judge; below that the count gate below handles it.
        //
        // Shares HRVAnalyzer's ONE definition of the judgement (#1108) rather than keeping a second copy:
        // "is each stored interval a real beat-to-beat measurement?" is the same question SDNN asks, and
        // one boundary deserves one set of constants. `rangeFilter` has already run, so an out-of-range
        // R-R cannot fail the accuracy test spuriously.
        //
        // WHAT THIS ACTUALLY CATCHES, measured (2026-08-07, two Oura nights, 31,460 and 30,754 in-bed
        // beats, fraction 0.0246 / 0.0235): NOT a corrupted time AXIS - the ring's records tile the night,
        // sum(R-R) over wall span is 1.030 / 1.008, so beat-time reconstructs the night to 1-3%. What is
        // unusable is the interval VALUES: the ring decomposes each ~6.6 s record into ~6 intervals whose
        // SUM is right to ~1% while the individual values are not beat-to-beat measurements (the same
        // decomposition documented on `HRVAnalyzer.beatValuesAreTrustworthy`). RSA reads the beat-to-beat
        // variation, so it has nothing to read, and the peak-picker returns its own floor: on both nights
        // the ungated estimate is 13.33 bpm, and SHUFFLING or REVERSING the night's R-R values returns the
        // SAME 13.3333 to four decimals. It is a plausible-looking number carrying zero information -
        // squarely inside `respPlausibleRangeBpm`, so the range clamp below never sees it. That is why the
        // gate is on BANKED-ness rather than on the output value.
        //
        // DISTINCT FROM #977's splice skip below, and BOTH are needed - they catch opposite banking
        // GEOMETRIES. #977 catches banking that TILES time (the real ring: a ~7 s record boundary against a
        // ~1.1 s interval reads as a splice, and on those two nights it independently discards 113/113 and
        // 114/114 windows). This catches banking that COMPRESSES time - `testRespRateFromRRBatchedTimestamps`
        // stamps 6 beats per single second, so no gap ever exceeds `rsaGapToleranceS` and the splice skip
        // never fires. Neither subsumes the other; a firmware that changes its record period moves a stream
        // from one geometry to the other without warning.
        if inBedRows.count >= 30 {
            let fraction = HRVAnalyzer.beatAccurateFraction(tsSec: inBedRows.map { $0.ts },
                                                            rrMs: inBedRows.map { Double($0.rrMs) })
            if !HRVAnalyzer.beatValuesAreTrustworthy(beatAccurateFraction: fraction) { return nan }
        }

        let filtered = inBedRows.map { Double($0.rrMs) }
        if filtered.count < 30 { return nan }  // need enough beats for any RSA estimate

        // 2. Reconstruct beat times (seconds from session start) by cumulative sum.
        // #977: a dropout is where the WALL CLOCK outran the beat - ts jumps 30-45 s while the RR only
        // accounts for ~1 s. The cumulative sum cannot represent that, so it stitches the two sides
        // together and the tachogram gets a discontinuity the peak-picker reads as breathing. Record the
        // beat-time of each splice here; step 5 drops the windows containing one. Beat times are NOT
        // shifted by the gap: within a run the relative timing is right, and that is all a kept window uses.
        //
        // This fires on a beat REJECTED just above too, not only one lost before storage: the range
        // test drops out-of-range intervals, so `ts` steps across them exactly as it does across a
        // dropout. That is the intent - both genuinely splice the tachogram, which is the same reason
        // #204/#195 made RMSSD skip differences across a removed beat - but it does mean a night with
        // heavy ectopic rejection now loses windows it used to keep.
        var beatTimes = [Double](repeating: 0, count: filtered.count)
        var spliceAtS: [Double] = []
        var acc = 0.0
        for i in filtered.indices {
            if i > 0 {
                let wallStepS = Double(inBedRows[i].ts - inBedRows[i - 1].ts)
                if wallStepS - filtered[i] / 1000.0 > rsaGapToleranceS { spliceAtS.append(acc) }
            }
            acc += filtered[i] / 1000.0
            beatTimes[i] = acc
        }
        let totalSpanS = beatTimes[beatTimes.count - 1]
        if totalSpanS < rsaWindowS / 2.0 { return nan }  // < ~2.5 min of beats

        // 3. Resample onto a uniform grid by linear interpolation.
        let dt = 1.0 / rsaResampleHz
        let nGrid = Int(totalSpanS / dt) + 1
        if nGrid < 8 { return nan }
        var grid = [Double](repeating: 0, count: nGrid)
        var seg = 0
        for g in 0..<nGrid {
            let t = Double(g) * dt
            // advance segment so beatTimes[seg] <= t <= beatTimes[seg+1]
            while seg < beatTimes.count - 2 && beatTimes[seg + 1] < t { seg += 1 }
            let t0 = beatTimes[seg]
            let t1 = beatTimes[seg + 1]
            let v0 = filtered[seg]
            let v1 = filtered[seg + 1]
            grid[g] = t1 <= t0 ? v0 : v0 + min(max((t - t0) / (t1 - t0), 0), 1) * (v1 - v0)
        }

        // 4. Detrend: subtract a centered moving mean (removes slow LF/baseline drift).
        let halfW = max(1, Int((rsaDetrendWindowS * rsaResampleHz / 2.0).rounded()))
        var detrended = [Double](repeating: 0, count: nGrid)
        for i in 0..<nGrid {
            let lo = max(0, i - halfW)
            let hi = min(nGrid - 1, i + halfW)
            var sum = 0.0
            for j in lo...hi { sum += grid[j] }
            detrended[i] = grid[i] - sum / Double(hi - lo + 1)
        }
        if standardDeviation(detrended) <= 1e-9 { return nan }  // flat → no RSA

        // 5. Per ~5-min window peak-pick → 60/median(breath interval); median across.
        let spliceGrid = spliceAtS.map { Int($0 / dt) }
        let minDistSamples = max(2, Int((rsaMinPeakDistanceS * rsaResampleHz).rounded()))
        let windowSamples = max(minDistSamples * 3, Int((rsaWindowS * rsaResampleHz).rounded()))
        var perWindowRates: [Double] = []
        var w = 0
        while w < nGrid {
            let wEnd = min(nGrid, w + windowSamples)
            // #977: a window straddling a splice is measuring a discontinuity, not a breath. Dropping it
            // costs one window; keeping it puts a fabricated interval into the median. All windows spliced
            // leaves perWindowRates empty and the function returns NaN, which is the honest answer.
            let spliced = spliceGrid.contains { $0 >= w && $0 < wEnd }
            if !spliced && wEnd - w >= minDistSamples * 3 {
                let winSeg = Array(detrended[w..<wEnd])
                // findPeaks with height = 0.0 selects the positive RSA peaks (one per
                // breath) on the zero-mean detrended tachogram.
                let peaks = findPeaks(winSeg, distance: minDistSamples, height: 0.0)
                if peaks.count >= 3 {
                    var intervals: [Double] = []
                    for i in 1..<peaks.count {
                        let ivS = Double(peaks[i] - peaks[i - 1]) * dt
                        if ivS >= rsaMinBreathIntervalS && ivS <= rsaMaxBreathIntervalS {
                            intervals.append(ivS)
                        }
                    }
                    if intervals.count >= 2 {
                        let mean = rsaAnchoredMeanInterval(intervals)
                        if mean > 0.0 { perWindowRates.append(60.0 / mean) }
                    }
                }
            }
            w += windowSamples
        }
        if perWindowRates.isEmpty { return nan }
        // Reject estimates outside the canonical consumer band (NaN = "no usable estimate") so the
        // persisted value never silently disagrees with the illness/readiness plausibility gate.
        let median = HRVAnalyzer.median(perWindowRates)
        return respPlausibleRangeBpm.contains(median) ? median : nan
    }

    // MARK: - Per-session HR / HRV

    /// Lowest 5-min rolling-mean HR during the session (bpm), or nil.
    ///
    /// The window is CLOSED at both ends, so the binning is too: bins are `[t, t + windowS)` except
    /// the final one, which is `[t, end]`. Half-open bins alone would admit a sample sitting exactly
    /// on an aligned `end` through the prefilter and then place it in no bin — counted as data,
    /// silently ignored. A zero-length window (`start == end`) is that single closed bin.
    /// #1943: a conformance check that reports when the artefact gate `sessionRestingHR` applies
    /// actually MOVED the floor. The shipped floor IS the gated floor, so comparing the gated floor
    /// against it is silent by construction. Instead, this reports the UNGATED floor (the old rule:
    /// min over every non-empty bin) against the shipped one, so the line fires when the gate
    /// excluded the bin that would otherwise have won — which is exactly the frequency and magnitude
    /// the measure-only diagnostic was meant to learn, and would never have reported otherwise.
    ///
    /// `sessionRestingHR` gates bins on `rhrMinBinSamples` and `rhrMinPlausibleBpm` before letting them
    /// win the floor, falling back to the lowest of all bin means when no bin qualifies. This helper
    /// reproduces the same partition and the same gate, and ALSO computes the ungated floor (min over
    /// every non-empty bin, the pre-#1943 rule) so the two can be compared.
    ///
    /// Bins are built exactly as `sessionRestingHR` builds them, closed final bin included, or the line
    /// would describe a different partition than the one it is judging.
    ///
    /// Returns nil unless the gate actually MOVED the floor (ungated != shipped), so the log carries
    /// only the nights the gate did something. If it turns out to fire on one night in fifty, that is
    /// worth knowing; if it fires nightly, that is worth knowing sooner.
    ///
    /// The counts still ride along when the line does fire, since they are the context for the change.
    /// Same posture as the over-count-only R-R dump. Counts and bpm only, no timestamps. Pure. Twin of
    /// Kotlin `rhrBinGateLogLine`.
    package static func rhrBinGateLogLine(day: String, sessions: [(Int, Int)], hr: [HRSample],
                                         shippedFloor: Int, minBinSamples: Int = rhrMinBinSamples,
                                         minPlausibleBpm: Double = rhrMinPlausibleBpm) -> String? {
        let windowS = 5 * 60
        var bins = 0, thin = 0, implausible = 0, ungatedN = 0
        var ungated: Double?
        var gated: Double?
        for (start, end) in sessions {
            let seg = hr.filter { $0.ts >= start && $0.ts <= end }
            if seg.isEmpty { continue }
            var t = start
            repeat {
                let isFinal = t + windowS >= end
                let win = seg.filter { $0.ts >= t && (isFinal || $0.ts < t + windowS) }
                if !win.isEmpty {
                    bins += 1
                    let mean = Double(win.reduce(0) { $0 + $1.bpm }) / Double(win.count)
                    if win.count < minBinSamples { thin += 1 }
                    if mean < minPlausibleBpm { implausible += 1 }
                    if ungated == nil || mean < ungated! { ungated = mean; ungatedN = win.count }
                    if win.count >= minBinSamples, mean >= minPlausibleBpm,
                       gated == nil || mean < gated! { gated = mean }
                }
                t += windowS
            } while t < end
        }
        if bins == 0 { return nil }
        let ungatedFloor = ungated.map { Int($0.rounded()) }
        // The gate moved the floor when the ungated floor differs from the shipped one. The shipped
        // floor IS the gated floor, so this fires when the gate excluded the bin that would have won
        // under the old rule — which is the frequency and magnitude we want to learn.
        let moved = ungatedFloor != nil && ungatedFloor != shippedFloor
        if !moved { return nil }
        let gatedFloor = gated.map { Int($0.rounded()) }
        return "rhr bins day=\(day) bins=\(bins) thin=\(thin) implausible=\(implausible) "
            + "winnerN=\(ungatedN) ungated=\(ungatedFloor.map(String.init) ?? "nil") "
            + "gated=\(gatedFloor.map(String.init) ?? "nil") shipped=\(shippedFloor) gateMoved=\(moved)"
    }

    /// THE way from a sleep's readings to its resting heart rate and its HRV. Every sleep that Goose scores from readings
    /// comes through here, and none that it was given (`MeasuredEnough`). `rr` is in order of time.
    static func nightFigures(start: Int, end: Int, hr: [HRSample],
                             rr: [RRInterval]) -> (restingHR: Int?, avgHRV: Double?, readings: NightReadings) {
        let heart = sessionHeartWindows(start: start, end: end, hr: hr)
        let windows = sessionHrvWindows(start: start, end: end, rr: rr, stages: [])
        let hrv = windows.compactMap(\.rmssd), enough = MeasuredEnough.ofNight(hrv)
        return (restingHR: MeasuredEnough.ofNight(heart ?? []).min().map { Int($0.rounded()) },
                avgHRV: enough.isEmpty || sessionHrvOverCounted(start: start, end: end, rr: rr) ? nil : MeasuredEnough.mean(enough),
                readings: NightReadings(heartRateWindows: heart?.count, hrvWindows: windows.isEmpty ? nil : hrv.count))
    }

    /// The lowest five-minute mean there is, however few there are. Not a night's figure: that is `nightFigures`. This is for
    /// the question whether a daytime block is sleep at all, and for the comparison arm of `NightlyVitals`.
    static func sessionRestingHR(start: Int, end: Int, hr: [HRSample]) -> Int? {
        sessionHeartWindows(start: start, end: end, hr: hr)?.min().map { Int($0.rounded()) }
    }

    /// The mean heart rate of each five minutes that has enough readings to have one. Nil when there is no reading at all.
    static func sessionHeartWindows(start: Int, end: Int, hr: [HRSample]) -> [Double]? {
        let windowS = 5 * 60
        // #1943: a bin counts only when it is well-populated (>= rhrMinBinSamples) and its mean is
        // physiologically plausible (>= rhrMinPlausibleBpm). A one-sample bin at the edge of a wear gap,
        // or a dropout-driven sub-physiological dip, cannot become the night's resting HR - that number
        // is displayed, stored on the daily row, and fed to the baseline later nights are scored against.
        //
        // Single-pass bucketing rather than a filter per window (upstream's shape): this runs over a
        // whole night's HR for every scored session, so the per-window `filter` was quadratic in the
        // night's sample count. The bucket boundaries are the same ones upstream walks, INCLUDING the
        // closed final bin: the last bucket is `[t, end]`, so a sample sitting exactly on an aligned
        // `end` lands in it instead of being admitted by the prefilter and then belonging to no bin.
        // A zero-length window is that single closed bucket.
        let bucketCount = max(1, (max(0, end - start) + windowS - 1) / windowS)
        var sums = Array(repeating: 0, count: bucketCount)
        var counts = Array(repeating: 0, count: bucketCount)
        var hasReading = false
        for sample in hr where sample.ts >= start && sample.ts <= end {
            hasReading = true
            // `min(..., bucketCount - 1)` IS the closed final bin: only a sample at an aligned `end`
            // can index past the last bucket, and that is exactly the one the rule keeps.
            let bucket = min(max(0, (sample.ts - start) / windowS), bucketCount - 1)
            sums[bucket] += sample.bpm; counts[bucket] += 1
        }
        guard hasReading else { return nil }
        return (0..<bucketCount).compactMap { i in
            guard counts[i] >= rhrMinBinSamples else { return nil }
            let mean = Double(sums[i]) / Double(counts[i])
            return mean >= rhrMinPlausibleBpm ? mean : nil
        }
    }

    /// One 5-min HRV window: its start ts, the sleep stage at its center, the clean-beat count, and the
    /// window RMSSD (nil when <2 clean beats). Drives both `sessionAvgHRV` and the HRV test-mode trace. (#141)
    package struct HrvWindow: Sendable {
        package let startTs: Int
        package let stage: String
        let cleanBeats: Int
        package let rmssd: Double?
    }

    /// Mean RMSSD over 5-min tumbling windows across the session (ms), or nil.
    /// A window counts only with `HRVAnalyzer.minBeats` clean intervals (see `sessionHrvWindows`).
    /// Of however few windows there are. Not a night's figure: that is `nightFigures`.
    package static func sessionAvgHRV(start: Int, end: Int, rr: [RRInterval]) -> Double? {
        let vals = sessionHrvWindows(start: start, end: end, rr: rr, stages: []).compactMap { $0.rmssd }
        if vals.isEmpty { return nil }
        // #1118: refuse the night outright when its own R-R banks more beat-time than the wall clock it
        // spans. Gated HERE rather than at the caller because this is where RMSSD BECOMES the day's HRV:
        // one seam covers the daily row, the sleep-session cache, the Health card and the baseline that
        // later nights are scored against, so none of them can end up disagreeing about whether the night
        // was trustworthy. See `HRVAnalyzer.successiveDiffIsTrustworthy` for why an over-count corrupts a
        // successive-difference statistic and why a blank is the right answer.
        //
        // Classified over the SAME beats the value was built from, windowed [start, end] exactly as
        // `sessionHrvWindows` does, so the verdict cannot describe a different set of beats than the number
        // it is gating.
        guard !sessionHrvOverCounted(start: start, end: end, rr: rr) else { return nil }
        return vals.reduce(0, +) / Double(vals.count)
    }

    /// Whether the #1118 coverage gate refuses a session's HRV: its own R-R, windowed [start, end] exactly
    /// as `sessionAvgHRV` windows it, banks more beat-time than the wall clock allows. Pure. The ONE
    /// definition of "refused": `sessionAvgHRV` gates on it, and `AnalyticsEngine` asks it whether a main
    /// night's missing HRV was refused rather than never measured, so the two cannot disagree about which
    /// nights were refused. Byte-parity twin of Kotlin `SleepStager.sessionHrvOverCounted`.
    static func sessionHrvOverCounted(start: Int, end: Int, rr: [RRInterval]) -> Bool {
        let seg = rr.filter { $0.ts >= start && $0.ts <= end }
        let segTs = seg.map { $0.ts }
        let segMs = seg.map { Double($0.rrMs) }
        let coverage = max(HRVAnalyzer.rrCoverage(tsSec: segTs, rrMs: segMs),
                           HRVAnalyzer.rrCoverageWhereRead(tsSec: segTs, rrMs: segMs))
        // `collapsed` is deliberately the SAME figure as `coverage`, which pins every over-count here to
        // crossSecondOverCount. That is not a claim about which kind it is. The collapsed figure exists only
        // to choose BETWEEN the two over-count verdicts, and this gate refuses both, so the real one would
        // change no outcome — while costing a full sort of the night's ~50-70k beats, since
        // `collapsedCoverage` opens with a sort. This runs per session, per day, across ~21 days of every
        // analyzeRecent, every 15 minutes; #1510 cut this exact path from six sorts a night to two, and
        // buying a distinction the caller discards would hand that back. Each coverage is a single O(n)
        // pass. If a future gate ever needs the two over-count cases apart, compute it then.
        let verdict = HRVAnalyzer.classifyCoverage(coverage: coverage, collapsed: coverage)
        guard !HRVAnalyzer.successiveDiffIsTrustworthy(verdict) else { return false }
        // Rows written before transport provenance cannot be reconciled after the fact: the old schema did
        // not record whether a beat came from historical, proprietary realtime, or standard 0x2A37 delivery.
        // A wholly legacy night is therefore NOT refused: it keeps its pre-v3 result and the persisted
        // `hrv_rr_overcount` flag labels it unverified. New tagged data remains strictly gated if
        // reconciliation still cannot bring it below the physical coverage ceiling.
        return !seg.allSatisfy({ $0.transport == nil })
    }

    /// Per-5-min-window RMSSD across a session, each window tagged with the sleep stage at its CENTER
    /// (from `stages`) — the SINGLE source `sessionAvgHRV` averages, and the HRV nightly trace reads.
    /// Passing `[]` for `stages` tags every window "?" (the plain-average path needs no stages). (#141)
    ///
    /// Windows follow the same closed-window rule as `sessionRestingHR`: `[t, t + windowS)` except
    /// the final one, which is `[t, end]`, so a beat sitting exactly on an aligned `end` lands in a
    /// window instead of being admitted by the prefilter and then dropped. Window stage tagging and
    /// `startTs` are unchanged — the final window keeps its half-open center `t + windowS / 2`.
    package static func sessionHrvWindows(start: Int, end: Int, rr: [RRInterval], stages: [StageSegment]) -> [HrvWindow] {
        // CONTRACT: `rr` MUST already be ts-sorted (RMSSD is built from SUCCESSIVE differences, so a bucket
        // has to be chronological). The value path passes the loop's pre-sorted `rrS`; the trace caller sorts
        // its own copy. Not sorted here on purpose — re-sorting the value path could reorder same-second RR
        // under Swift's unstable sort and shift the shipped avgHrv. Same contract the original sessionAvgHRV had.
        let windowS = 5 * 60
        // Same closed-window rule (and the same single-pass bucketing) as `sessionRestingHR`: the
        // final window is `[t, end]`, so an endpoint beat lands in it rather than being admitted by
        // the prefilter and then dropped. A zero-length session is that single closed window.
        let bucketCount = max(1, (max(0, end - start) + windowS - 1) / windowS)
        var buckets = Array(repeating: [Double](), count: bucketCount)
        var hasSessionRow = false
        for row in rr where row.ts >= start && row.ts <= end {
            hasSessionRow = true
            let bucket = min(max(0, (row.ts - start) / windowS), bucketCount - 1)
            buckets[bucket].append(Double(row.rrMs))
        }
        guard hasSessionRow else { return [] }
        var out: [HrvWindow] = []
        out.reserveCapacity(bucketCount)
        var stageIndex = 0
        for index in 0..<bucketCount {
            let t = start + index * windowS
            let bucket = buckets[index]
            // Full clean (range + Malik ectopic rejection), not just range — matches the
            // analyze() pipeline. The 0x2A37 RR on a WHOOP 5/MG is PPG-derived and noisier
            // than a 4.0's; rMSSD is built from SUCCESSIVE differences, so an un-rejected
            // jitter spike inflates the session HRV. Ectopic rejection drops those (#262/#235).
            // #204/#195: gap-aware — a successive difference straddling a dropped beat is skipped so a
            // removed out-of-range/ectopic beat can't splice its neighbours into a spurious delta.
            let cleaned = HRVAnalyzer.cleanRRGapAware(bucket)
            // The same `minBeats` floor the spot reading and the SDNN index apply. The night is a plain mean
            // over windows, so without it a window left with a handful of clean beats (a dropout, a
            // movement-shredded stretch, a short final window) weighed as much as a full five minutes.
            let rmssd: Double? = (cleaned.nn.count >= HRVAnalyzer.minBeats)
                ? HRVAnalyzer.rmssdGapAware(cleaned.nn, cleaned.contiguous) : nil
            let center = t + windowS / 2
            while stageIndex < stages.count, center >= stages[stageIndex].end { stageIndex += 1 }
            let stage = stageIndex < stages.count
                && center >= stages[stageIndex].start && center < stages[stageIndex].end
                ? stages[stageIndex].stage : "?"
            out.append(HrvWindow(startTs: t, stage: stage, cleanBeats: cleaned.nn.count, rmssd: rmssd))
        }
        return out
    }

    /// The LAST contiguous run of deep-stage windows in `windows` — the WHOOP-style "last slow-wave-sleep"
    /// comparator for the HRV nightly trace. Empty when no deep window is present. (#141)
    static func lastDeepRun(_ windows: [HrvWindow]) -> [HrvWindow] {
        var lastRun: [HrvWindow] = []
        var cur: [HrvWindow] = []
        for w in windows {
            if w.stage == "deep" { cur.append(w) } else if !cur.isEmpty { lastRun = cur; cur.removeAll() }
        }
        if !cur.isEmpty { lastRun = cur }
        return lastRun
    }

    // MARK: - AASM hypnogram metrics

    /// AASM-style metrics from a session's stage segments.
    struct HypnogramMetrics: Equatable, Sendable {
        let tibS: Double
        let tstS: Double
        let sptS: Double
        let solS: Double
        let remLatencyS: Double  // NaN if no REM
        let wasoS: Double
        let efficiency: Double
        let disturbances: Int
        let deepMin: Double
        let remMin: Double
        let lightMin: Double
        let deepPct: Double
        let remPct: Double
        let lightPct: Double
    }

    static func hypnogramMetrics(_ session: SleepSession) -> HypnogramMetrics {
        let segs = session.stages.sorted { $0.start < $1.start }
        let tib = max(0.0, Double(session.end - session.start))

        func dur(_ s: StageSegment) -> Double { Double(s.end - s.start) }
        let sleepSegs = segs.filter { $0.stage == "light" || $0.stage == "deep" || $0.stage == "rem" || $0.stage == "asleep" }
        let tst = sleepSegs.reduce(0.0) { $0 + dur($1) }
        let deepS = segs.filter { $0.stage == "deep" }.reduce(0.0) { $0 + dur($1) }
        let remS = segs.filter { $0.stage == "rem" }.reduce(0.0) { $0 + dur($1) }
        let lightS = segs.filter { $0.stage == "light" }.reduce(0.0) { $0 + dur($1) }

        let onset: Double, sptEnd: Double, sol: Double
        if let first = sleepSegs.first, let last = sleepSegs.last {
            onset = Double(first.start)
            sptEnd = Double(last.end)
            sol = max(0.0, onset - Double(session.start))
        } else {
            onset = Double(session.end)
            sptEnd = Double(session.end)
            sol = tib
        }

        let remSegs = segs.filter { $0.stage == "rem" }
        let remLatency = remSegs.first.map { Double($0.start) - onset } ?? Double.nan

        var waso = 0.0
        var disturbances = 0
        for s in segs where SleepStageVocabulary.isWake(s.stage) {
            let w0 = max(Double(s.start), onset)
            let w1 = min(Double(s.end), sptEnd)
            if w1 > w0 { waso += (w1 - w0); disturbances += 1 }
        }

        let se = tib > 0 ? tst / tib : 0.0
        func pct(_ x: Double) -> Double { tst > 0 ? x / tst * 100.0 : 0.0 }

        return HypnogramMetrics(
            tibS: tib, tstS: tst, sptS: max(0.0, sptEnd - onset), solS: sol,
            remLatencyS: remLatency, wasoS: waso, efficiency: min(1.0, se),
            disturbances: disturbances, deepMin: deepS / 60.0, remMin: remS / 60.0,
            lightMin: lightS / 60.0, deepPct: pct(deepS), remPct: pct(remS), lightPct: pct(lightS))
    }

    // MARK: - Small stats helpers

    /// Population standard deviation (numpy default, ddof=0).
    static func standardDeviation(_ values: [Double]) -> Double {
        guard !values.isEmpty else { return 0 }
        let mean = values.reduce(0, +) / Double(values.count)
        var ss = 0.0
        for v in values { let d = v - mean; ss += d * d }
        return (ss / Double(values.count)).squareRoot()
    }
}
