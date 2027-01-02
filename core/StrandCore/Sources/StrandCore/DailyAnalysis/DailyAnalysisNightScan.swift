import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    private final class ProvenanceReuseStats: @unchecked Sendable {
        private let lock = NSLock()
        var reused = 0
        var fallbacks = 0
        func recordReuse() { lock.withLock { reused += 1 } }
        func recordFallback() { lock.withLock { fallbacks += 1 } }
        func snapshot() -> (reused: Int, fallbacks: Int) { lock.withLock { (reused, fallbacks) } }
        func reset() { lock.withLock { reused = 0; fallbacks = 0 } }
    }
    private nonisolated static let provenanceReuseStats = ProvenanceReuseStats()
    package nonisolated static func sleepProvenanceLatticeReuseForTesting() -> (reused: Int, fallbacks: Int) {
        provenanceReuseStats.snapshot()
    }
    package nonisolated static func resetSleepProvenanceLatticeReuseForTesting() {
        provenanceReuseStats.reset()
    }
    /// One day's off-actor scan output (FIX 1). Carries the pure `AnalyticsEngine.DayResult` produced by
    /// the off-main scan loop plus the pre-computed RHR floor-vs-mean diagnostic line (#691) , computed
    /// inside the detached task from pure inputs so the main actor can replay it through the
    /// MainActor-bound `host.diagnostic` in the SAME per-day order. Deliberately NOT marked `Sendable`:
    /// its `AnalyticsEngine.DayResult` member isn't formally `Sendable` either, and the per-day loop ALREADY
    /// returned a `DayResult` across the `Task.detached` boundary under this project's `minimal` strict-
    /// concurrency setting (SWIFT_STRICT_CONCURRENCY: minimal, Swift 5 mode) , this wraps the same value
    /// type the same way, so it crosses the boundary identically.
    struct DayScan {
        package let result: AnalyticsEngine.DayResult
        /// Revisions of every scoring-relevant input intersecting this day's exact read window. Recorded
        /// only after scores persist. nil means the probe failed and the day is deliberately not reusable.
        package let inputProbe: AnalysisInputRevision?
        package let rhrLine: String?
        /// #1943 measure-only bin-population line (see `SleepStager.rhrBinGateLogLine`); nil on a clean
        /// night, replayed with `rhrLine` so the two read together.
        package let rhrBinLine: String?
        /// #1331 respiratory diagnostic line (see `respRateLogLine`); replayed with `rhrLine`.
        package let respLine: String?
        /// CAPTURE-B (#814/#799): the resolved READ owner id this day was scored from, and how many HR rows
        /// that owner returned for the night window, carried out of the off-actor loop so the main-actor
        /// fold can emit the universal `dayOwner …` self-diagnostic line (it needs the registry active id +
        /// provenance sets, which are resolved on the main actor).
        package let readOwner: String
        package let hrRows: Int
        /// Sleep & Rest test-mode gate-trace + Rest sub-score lines for this day, collected off the main
        /// actor and replayed through `host.diagnostic` tagged `.sleep` in per-day order. Empty unless the
        /// Sleep mode is active (the gate is read once before the loop), so the default path is unchanged.
        package let sleepTrace: [String]
        /// HRV test-mode nightly trace lines (per-5-min-window RMSSD by sleep stage + the whole-night vs
        /// deep-only vs last-SWS summary) for this day, collected off the main actor and replayed tagged
        /// `.hrv` in per-day order. Empty unless the HRV mode is active. (#141)
        package let hrvTrace: [String]
        /// #195: the ALWAYS-ON whole-night HRV cleaning summary (`hrv diag …`), built off the main actor
        /// where `rr` is in scope and replayed through `host.diagnostic` in pass 2 (which is main-actor
        /// isolated). nil when the night has no in-sleep R-R.
        package let hrvDiag: String?
        /// #103/queue-11a: the nightly SpO₂ candidate mean for this day, computed off the main actor when
        /// the SpO₂ candidate display toggle is ON. A WHOOP owner gets the `spo2_candidate_82` V18Aux
        /// byte mean (unchanged); an Oura owner gets the ring's ceiling@100 `0x6F` mean
        /// (`AnalyticsEngine.nightlySpo2CeilingMean`, queue 11a). nil when the toggle is OFF or the
        /// night has no in-band reading for its owner's device. Written to metricSeries as
        /// "spo2_candidate" under the "-noop" device ID in pass 2 — same key for both devices, since the
        /// series is always read scoped to one device's own computed ID.
        package let spo2Candidate: Int?
        /// #1118: whether this night's in-sleep R-R is OVER-COUNTED (`crossSecondOverCount` /
        /// `sameSecondOverCount`) — the WHOOP-4.0 two-optical-channel artifact that inflates R-R and
        /// contaminates the displayed HRV. nil when the night has no in-sleep R-R (no HRV to caveat).
        /// Persisted to metricSeries as "hrv_rr_overcount" (1/0) in pass 2 so the HRV card can flag the
        /// reading "unverified" until the de-dup fix lands. Same verdict the always-on `hrv diag` logs.
        package let hrvOverCounted: Bool?
        /// #1169 SHADOW METRIC: the primary-session MEAN resting HR (PrimarySessionRestingHR, #1174) for this
        /// day, computed off the main actor beside the shipped nightly HR FLOOR (`daily.restingHr`). nil when
        /// no session clears the coverage gate. Written to metricSeries as "rhr_primary_session" in pass 2 —
        /// instrumentation only, never shown and never fed to any score.
        package let primarySessionRHR: Double?
        /// #1169 coverage inputs for the shadow mean above (valid-sample count + primary-session duration),
        /// written as "rhr_primary_session_valid_samples" / "rhr_primary_session_duration_s" in pass 2. nil
        /// in lockstep with `primarySessionRHR`.
        package let primarySessionRHRCoverage: PrimarySessionRestingHR.Coverage?
        package let vitalsShadow: NightlyVitals.Outcome?
        let inputSignature: String?
        /// The resting rate the nights around the day gave it, for when its own night has none (`restingMark`).
        let restingGiven: Double?
        package let sleepProvBuilt: SleepProvenanceBuilder.Built?
        let hrvDiagDeepSweep: Bool
        let hrvDiagFastPathSkipped: Bool
        /// Stored sleeps of this day whose readings are gone (`StoredDays.Verdict.lost`).
        var lostSleeps: Set<Int> = []
    }
    struct NightScoringInputs {
        let settings: AnalysisSettings
        let sleepInputs: SleepAnalysisInputs
        let up: UserProfile
        let baselines1: AnalyticsEngine.ProfileBaselines
        let regDevices: [PairedDevice]
        let activeWhoop5RR: Bool
        let nowLocalMidnight: Int
        let habitualMidsleepSec: Int?
        let restInputs: @Sendable (String) -> AnalyticsEngine.Rest.Inputs
        let computedId: String
        let sleepTraceActive: Bool
        let hrvTraceActive: Bool
        let deepHrvWindow: Bool
        let spo2CandidateDisplayOn: Bool
        /// The nights that give a day its resting heart rate when its own has none.
        var nightsAround: NightsAround
    }

    nonisolated static func scanNight(store: WhoopStore, inputs: NightScoringInputs,
                                      owner: String,
                                      skinFamily: DeviceFamily, skinAnchorRaw: Double?, vitalsAuxFloor: Int?,
                                      inputSignature: String?, probe: AnalysisInputRevision?, day: String,
                                      dayStart: Int, dayTzOffset: Int, from: Int, to: Int, hr: [HRSample],
                                      offset: Int) async -> DayScan? {
        let settings = inputs.settings
        let sleepInputs = inputs.sleepInputs
        let up = inputs.up
        let baselines1 = inputs.baselines1
        let regDevices = inputs.regDevices
        let activeWhoop5RR = inputs.activeWhoop5RR
        let nowLocalMidnight = inputs.nowLocalMidnight
        let habitualMidsleepSec = inputs.habitualMidsleepSec
        let restInputs = inputs.restInputs
        let computedId = inputs.computedId
        let sleepTraceActive = inputs.sleepTraceActive
        let hrvTraceActive = inputs.hrvTraceActive
        let deepHrvWindow = inputs.deepHrvWindow
        let spo2CandidateDisplayOn = inputs.spo2CandidateDisplayOn

        let ownerReader = StoreReader(store: store, activeDeviceId: owner, registeredWhoopIds: [])
        let resolvedOwner = ownerReader.sourceIDs(for: .raw).first?.value ?? owner
        let canonicalWhoop = ownerReader.sourceIDs(for: .imported).last?.value ?? MetricResolver.whoopSource
        // A stream that could not be read is not one without readings: the night would be written over with one that has no
        // beats, or no sleep. So every read of what a figure is made of ends the scan when it fails.
        guard let rr = try? await store.rrIntervals(
            deviceId: resolvedOwner, from: from, to: to, limit: Int.max,
            unlabelledAliasOfWhoop5: activeWhoop5RR && resolvedOwner == canonicalWhoop) else { return nil }
        // `forScoring` drops an Oura ring's respiration rows: those are the ring's OWN per-window
        // RATE (0x6A, milli-bpm, ~1 row per 5 min), stored as instrumentation, while the stager
        // reads this stream as a ~1 Hz raw ADC waveform. Refusing by provenance keeps the
        // instrumentation out of every scored path by construction rather than by cadence luck.
        // A WHOOP owner is unaffected, and this day scores exactly as it did before those rows
        // existed. See `OuraRespScale.forScoring`.
        // ONE read, TWO consumers, and they must not be confused for each other. `forScoring`
        // strips an Oura ring's rows from the STAGER's input: the stager reads this stream as a
        // ~1 Hz raw ADC waveform and peak-detects it, and the ring's rows are a per-window RATE —
        // the wrong shape, however good the rate. `forVendorRate` hands those same rows to
        // `analyzeDay` as what they are: the device's OWN measured respiratory rate, which
        // becomes the night's `respRateBpm` instead of the RSA estimate. A WHOOP owner gets the
        // rows in the first list and nothing in the second, so its night is unchanged.
        guard let respRows = try? await store.respSamples(deviceId: resolvedOwner, from: from, to: to,
                                                     limit: Int.max) else { return nil }
        let resp = OuraRespScale.forScoring(respRows, deviceId: resolvedOwner)
        let vendorResp = OuraRespScale.forVendorRate(respRows, deviceId: resolvedOwner)
        guard let grav = try? await store.gravitySamples(deviceId: resolvedOwner, from: from, to: to, limit: Int.max) else { return nil }
        guard let steps = try? await store.stepSamples(deviceId: resolvedOwner, from: from, to: to, limit: Int.max) else { return nil }
        guard let skin = try? await store.skinTempSamples(deviceId: resolvedOwner, from: from, to: to, limit: Int.max) else { return nil }
        // #93: WHOOP 4.0 raw SpO2 PPG samples for the night; analyzeDay banks the nightly red/IR ADC
        // means on the DailyMetric. Empty on a 5/MG (no v24 spo2 channels) → the raw means stay nil.
        guard let spo2 = try? await store.spo2Samples(deviceId: resolvedOwner, from: from, to: to, limit: Int.max) else { return nil }
        let skinWornToleranceSec = Self.skinTempWornToleranceSec(forOwner: resolvedOwner, devices: regDevices)
        // Wrist-wear events in the night window, paired into off-wrist [start, end) intervals for the
        // off-wrist sleep backstop (#500). The HR-gap proxy in the stager is the always-on guard;
        // these explicit intervals sharpen it under the FRACTIONAL rule (#504) , a session is dropped
        // only when its off-wrist coverage reaches maxOffWristSleepFraction, so a real night with a
        // short off-wrist tail survives. Pairing needs WRIST_ON too (to bound each interval); a span
        // still open at the window end closes at `to`. Empty when the strap emitted no wrist events.
        guard let wristEvents = try? await store.events(deviceId: resolvedOwner, from: from, to: to, limit: 50_000) else { return nil }

        // CONSUME (#531 / #175): the strap's OWN band sleep_state for the night window as timestamped
        // (ts, state) samples, so the H7 morning-stillness guard can confirm a borderline re-onset
        // against the strap's OWN scored band, AND analyzeDay can grid it per session for persistence.
        // #175 wired the RAW `sleepStateSample` stream end to end: read it directly from `owner` (the
        // strap that owns this night) so it is available THIS pass, not one pass behind, and it comes
        // from the real offload rather than a read-its-own-write of the per-session JSON. Empty on a
        // WHOOP 4.0 (no band_sleep_state stream) or an unbanded window → the guard falls back to the HR
        // bar and no per-session state is persisted. Honest: only real banded epochs are ever surfaced.
        // Fall back to the prior pass's persisted per-session state when the raw stream is absent (an
        // older DB banded before the v21 stream landed), so a legacy install keeps the H7 confirm.
        guard let rawSleepStateSamples = try? await store.sleepStateSamples(deviceId: resolvedOwner, from: from, to: to) else { return nil }
        let isOuraOwner = DeviceBrandCatalog.isOura(resolvedOwner)
        guard let auxSamples: [V18AuxSample] = isOuraOwner
            ? []
            : (try? await store.v18AuxSamples(deviceId: resolvedOwner, from: from, to: to, limit: Int.max)) else { return nil }
        let evidence = SleepEvidence(auxSamples)
        let eligibleHR = evidence.admitHR(hr)
        let eligibleRR = evidence.admitRR(rr)
        let wristOff = evidence.offWristIntervals(events: wristEvents, windowEnd: to, hr: hr)
        var bandSleepState = rawSleepStateSamples.map { (ts: $0.ts, state: $0.state) }
        if bandSleepState.isEmpty {
            guard let banked = try? await Self.bandSleepStateSamples(computedId: computedId, from: from, to: to,
                                                                     store: store) else { return nil }
            bandSleepState = banked
        }

        // #364 follow-up: read the motion-aware wake refinement toggle once, off the
        // detached executor. Default OFF — see `PuffinExperiment.motionAwareWakeEnabled`. It only
        // ever runs AFTER whichever stager above just ran, and self-gates on the night's observed
        // gravity + step density, so flipping it on is a no-op for any night too sparse to trust.
        let useMotionAwareWake = settings.motionAwareWake

        // Already OFF the main actor , score directly (the prior nested `Task.detached` here only
        // existed to hop off the main actor; the whole loop now runs off it, so the score is computed
        // inline with the identical inputs and identical result).
        // Sleep & Rest test mode (E5): a per-day collector for the gate trace + Rest sub-score line,
        // built ONLY when the mode is active. nil otherwise = analyzeDay's byte-identical default path.
        var sleepTrace: [String] = []
        let traceSink: ((String) -> Void)? = sleepTraceActive ? { sleepTrace.append($0) } : nil
        // HRV mode (#141): a per-day collector for the nightly per-window RMSSD + summary; nil = default.
        var hrvTrace: [String] = []
        let hrvTraceSink: ((String) -> Void)? = hrvTraceActive ? { hrvTrace.append($0) } : nil
        // #804 Fix A: when this day's owner is a device that sends NO usable gravity vector — so the
        // motion detector can't stage the night and it scored blank — AND it has persisted its OWN
        // hypnogram under its device namespace (an Oura ring's SleepNet night, #773), hand that
        // hypnogram to analyzeDay so the night scores. Gated on absent gravity (`grav.count < 2` — a
        // ring streams zero; a WHOOP always streams a gravity vector, sparse-but-present on a 4.0) plus
        // a non-canonical-WHOOP-import owner, so WHOOP straps and the "my-whoop" import namespace are
        // untouched; analyzeDay still lets a DETECTED session win where the two overlap. Reconstruct the
        // pure SleepSession from each stored CachedSleepSession (a minute-dict import row decodes to
        // nothing and is skipped, so only real stage timelines are injected).
        // #804 Fix A + #1801. Two different questions share the "this day has no motion" gate.
        //
        // #804 hands over a device's OWN persisted hypnogram (an Oura ring's SleepNet night) and is
        // deliberately not applied to the import namespace. #1801 stages from heart rate when there
        // is no hypnogram at all — and must NOT inherit #804's owner exclusion, which is the bug
        // this replaces: `resolveDayOwner` returns the imported id whenever the owner source is
        // absent or the candidates collapse to it, so on a live 5/MG install the whole branch was
        // skipped before any heart rate was looked at.
        //
        // The stored lookup now runs for every no-motion day, so "nothing else knows about this
        // night" is checked rather than assumed. A day that HAS stored sessions is left alone
        // whoever owns it.
        let providedSleep: [SleepSession]
        if grav.count < 2 {
            guard let persisted = try? await store.sleepSessions(deviceId: resolvedOwner, from: from, to: to, limit: 4000) else { return nil }
            let stored = persisted.compactMap { AnalyticsEngine.sleepSession(fromProvided: $0) }
            if resolvedOwner != canonicalWhoop, !stored.isEmpty {
                traceSink?(SleepStager.GateTrace.hrOnlyGateLine(
                    day: day, attempted: false, reason: "stored-hypnogram",
                    gravRows: grav.count, storedNights: stored.count))
                providedSleep = stored
            } else if !stored.isEmpty {
                traceSink?(SleepStager.GateTrace.hrOnlyGateLine(
                    day: day, attempted: false, reason: "stored-sessions-exist",
                    gravRows: grav.count, storedNights: stored.count))
                providedSleep = []
            } else {
                guard let ownerMetrics = try? await store.dailyMetrics(deviceId: resolvedOwner, from: day, to: day) else { return nil }
                let canonicalRead: [DailyMetric]? = resolvedOwner == canonicalWhoop
                    ? ownerMetrics
                    : (try? await store.dailyMetrics(deviceId: canonicalWhoop, from: day, to: day))
                let computedRead: [CachedSleepSession]? = computedId == resolvedOwner
                    ? persisted
                    : (try? await store.sleepSessions(deviceId: computedId, from: from, to: to, limit: 4000))
                guard let canonicalMetrics = canonicalRead, let computedSessions = computedRead else { return nil }
                let hasTotalsOnlyNight = (ownerMetrics + canonicalMetrics).contains {
                    ($0.totalSleepMin ?? 0) > 0 && $0.sleepHrOnly != true
                }
                let hasEditedSession = (persisted + computedSessions).contains {
                    $0.userEdited && StoreReader.sleepEndDayKey($0.endTs) == day
                }
                let hasDismissal = sleepInputs.dismissals.contains { $0.lowerBound < to && from < $0.upperBound }
                if hasTotalsOnlyNight && !hasEditedSession && !hasDismissal {
                    traceSink?(SleepStager.GateTrace.hrOnlyGateLine(
                        day: day, attempted: false, reason: "stored-totals-exist",
                        gravRows: grav.count, storedNights: 1))
                    providedSleep = []
                } else {
                    // Reachable for ANY owner now, which widens this past the 5/MG it was built for:
                    // a WHOOP 4.0 day that banked nothing at all also lands here, where the owner
                    // check previously blocked it. A normal 4.0 day is untouched — it streams
                    // gravity, so it never reaches this gate.
                    traceSink?(SleepStager.GateTrace.hrOnlyGateLine(
                        day: day, attempted: true, reason: "no-motion-no-hypnogram",
                        gravRows: grav.count, storedNights: 0))
                    providedSleep = SleepStager.hrOnlySessions(day: day, hr: eligibleHR,
                        rr: eligibleRR, resp: resp,
                        wristOff: wristOff, traceSink: traceSink)
                }
            }
        } else {
            providedSleep = []
        }
        // Hand-off between the reads and the scorer. The reads above are each an `await` on the
        // store actor and therefore already suspension points; `analyzeDay` below is one
        // synchronous fold with none. Yielding here bounds how long the scan holds its thread
        // without offering it back, and yielding again after the fold does the same for the
        // persistence preparation that follows. Neither changes an input, an output or the
        // order anything happens in.
        //
        // Whether this is enough is a QUESTION THE LOG ANSWERS, not this comment: the per-day
        // diagnostic below reports `rawRead=` against `analysisPipeline=`. If the pipeline
        // dominates, no yield placed around it can help and the fold itself would have to be
        // broken up — which would mean making `AnalyticsEngine.analyzeDay` async and carrying
        // concurrency into a deliberately pure, platform-free package. That is a separate
        // decision and is deliberately not taken here.
        await Task.yield()
        // TEMP DIAGNOSTIC (#freeze-investigation) — CPU TIME AGAINST WALL TIME.
        //
        // Every number so far has been wall-clock, which cannot tell "this computation is slow"
        // apart from "this computation was not given a CPU". That distinction decides the whole
        // fix, and the two answers point opposite ways.
        //
        let dayRestInputs = restInputs(day)
        let restingAround = inputs.nightsAround.rate(for: day)
        let res = AnalyticsEngine.analyzeDay(day: day, hr: hr, rr: rr, resp: resp,
                                             vendorResp: vendorResp, gravity: grav,
                                             steps: steps,
                                             skinTemp: skin,
                                             skinTempFamily: skinFamily,   // #938
                                             skinTempAnchorRaw: skinAnchorRaw,   // #938 second capture
                                             skinTempWornToleranceSec: skinWornToleranceSec,   // #1467
                                             spo2: spo2,                   // #93
                                             profile: up, baselines: baselines1,
                                             tzOffsetSeconds: dayTzOffset, wristOff: wristOff,
                                             sleepNeedHours: dayRestInputs.needHours,
                                             sleepConsistency: dayRestInputs.consistency,
                                             habitualMidsleepSec: habitualMidsleepSec,
                                             bandSleepState: bandSleepState,
                                             // #364 follow-up: the motion-aware wake refinement post-pass.
                                             useMotionAwareWake: useMotionAwareWake,
                                             // #804 Fix A: the owner's own device-provided hypnogram
                                             // (empty for WHOOP / non-ring days → default path).
                                             providedSleep: providedSleep,
                                             traceSink: traceSink,
                                             hrvTraceSink: hrvTraceSink,
                                             // Per-window HRV detail ONLY for the most-recent night
                                             // (dayStart == today's local midnight), so the 5000-line
                                             // ring buffer isn't flooded; every night keeps the summary.
                                             hrvWindowDetail: dayStart == nowLocalMidnight,
                                             deepHrvWindow: deepHrvWindow,
                                             method: settings.sleepStagerMethod,
                                             evidence: evidence,
                                             dismissedSleep: sleepInputs.dismissals.filter {
                                                 $0.lowerBound <= to && from < $0.upperBound
                                             },
                                             // What was done on the day is measured by `DayActivityWorker`.
                                             measuresActivity: false)
        await Task.yield()
        // #195: whole-night HRV cleaning-pipeline summary for the always-on strap log, so a "reads ~2x
        // too high" report is triageable without the HRV test mode: RMSSD vs SDNN (rmssd >> sdnn =
        // beat-to-beat jitter surviving the ectopic filter, not real HRV), meanNN as an HR sanity-check,
        // and how many R-R intervals survived cleaning (a low count also flags the sparse-capture /
        // calibration side — `nInput` is set before the min-beats gate, so a sparse night still shows
        // its count with rmssd=nil). A SEPARATE analyzer pass over the in-sleep R-R — does NOT touch the
        // shipped windowed avgHrv. Built here (loop 1) where `rr` is in scope, but EMITTED in the
        // main-actor replay loop below (`host.diagnostic` is main-actor isolated), carried on `hrvDiag`.
        // Byte-identical to the Kotlin line.
        // #2425: the MAIN night the #1118 gate judged, not every session of the day pooled over the
        // gaps between them; see `AnalyticsEngine.hrvDiagnosticRows`. `hrvOverCounted` and the RSA
        // resp gate below read the same rows, so they now agree with the gate too.
        let sleepRrRows = AnalyticsEngine.hrvDiagnosticRows(
            eligibleRR, mainNight: res.mainNightBlocks,
            fallback: res.cachedSleep.map { SleepStageTotals.NightBlock(start: $0.startTs, end: $0.endTs) })
        let sleepRr = sleepRrRows.map { Double($0.rrMs) }
        let hrvDiag: String?
        let hrvOverCounted: Bool?   // #1118: nil = no in-sleep R-R (no HRV to caveat)
        var respGateAcc: Double?
        var respGateIntegrity: String?
        var hrvDiagDeepSweep = false
        var hrvDiagFastPathSkipped = false
        if sleepRr.isEmpty {
            hrvOverCounted = nil
            // #1244: no in-sleep R-R means no HRV summary. If the whole night also detected NO
            // session (past the ≥200-HR gate → this is the "HR tracked, no sleep" case), carry a
            // counts-only reason line on the SAME loop-1 diagnostic channel (emitted in the
            // main-actor replay below) so the report says WHY the stager found nothing. `window` is
            // the read span in whole hours (30 h back → next local midnight, or +18 h for today).
            if res.cachedSleep.isEmpty {
                // from/to are Int unix seconds; the span is always a whole-hour multiple
                // (30 h + 24 h, or 30 h + 18 h), so integer division is exact. Matches Kotlin.
                let windowHours = (to - from) / 3_600
                // Attribute each provided session the same way `analyzeDay` does — by the LOCAL
                // day its END falls in — so this line and the filter that emptied the night agree
                // by construction rather than by two readings of the same rule.
                let longestProvided = Self.longestProvidedForDiag(
                    providedSleep, offsetSec: dayTzOffset, habitualMidsleepSec: habitualMidsleepSec
                )
                hrvDiag = Self.sleepDetectNoNightLogLine(
                    day: day, hrCount: hr.count, rrCount: rr.count, respCount: resp.count,
                    gravCount: grav.count, stepCount: steps.count,
                    providedCount: providedSleep.count,
                    providedEndingOnDay: providedSleep.filter {
                        AnalyticsEngine.dayString($0.end, offsetSec: dayTzOffset) == day
                    }.count,
                    providedLongestMin: longestProvided.map { ($0.end - $0.start) / 60 },
                    providedLongestEndDay: longestProvided.map {
                        AnalyticsEngine.dayString($0.end, offsetSec: dayTzOffset)
                    },
                    windowHours: windowHours,
                    skinCount: skin.count)
            } else {
                hrvDiag = nil
            }
        } else {
            // Single O(n) coverage pass decides whether the night is over-counted: `classifyCoverage`
            // only inspects `collapsedCoverage` when `coverage > coveragePlausibleCeiling`, so clean
            // non-overcount nights skip the redundant HRV re-analysis, O(n log n) sort, duplicate
            // HashSet, and rawRrIntervals DB scan unless HRV tracing is explicitly active.
            let ts = sleepRrRows.map { $0.ts }
            let covVal = HRVAnalyzer.rrCoverage(tsSec: ts, rrMs: sleepRr)
            let fastVerdict = HRVAnalyzer.classifyCoverage(coverage: covVal, collapsed: covVal)
            let isOverCount = (fastVerdict == .crossSecondOverCount || fastVerdict == .sameSecondOverCount)
            if isOverCount || hrvTraceActive {
                hrvDiagDeepSweep = true
                let h = HRVAnalyzer.analyze(rawRR: sleepRr)
                func ms(_ v: Double?) -> String { v.map { String(format: "%.0f", $0) } ?? "nil" }
                let rej = h.nInput > 0 ? String(format: "%.0f", 100 * (1 - Double(h.nClean) / Double(h.nInput))) : "0"
                let cov = String(format: "%.2f", covVal)
                let colCovVal = HRVAnalyzer.collapsedCoverage(tsSec: ts, rrMs: sleepRr)
                let colCov = String(format: "%.2f", colCovVal)
                let dup = HRVAnalyzer.duplicateBeatCount(tsSec: ts, rrMs: sleepRr)
                let verdict = HRVAnalyzer.classifyCoverage(coverage: covVal, collapsed: colCovVal)
                let accVal = HRVAnalyzer.beatAccurateFraction(tsSec: ts, rrMs: sleepRr)
                respGateAcc = accVal
                respGateIntegrity = verdict.rawValue
                let acc = String(format: "%.2f", accVal)
                let sdnnField = HRVAnalyzer.beatSpreadIsTrustworthy(verdict)
                    && HRVAnalyzer.beatValuesAreTrustworthy(beatAccurateFraction: accVal)
                    ? "\(ms(h.sdnn))ms" : "withheld"
                var diagLine = "hrv diag day=\(res.daily.day) rmssd=\(ms(h.rmssd))ms sdnn=\(sdnnField) "
                    + "meanNN=\(ms(h.meanNN))ms rr=\(h.nInput)/\(h.nClean) rejected=\(rej)% coverage=\(cov) collapsedCov=\(colCov) dupBeats=\(dup) "
                    + "beatAccurate=\(acc) "
                    + "rrIntegrity=\(verdict.rawValue)"
                diagLine += "\nrr paths day=\(res.daily.day) \(RRDeliveryPaths.segmentCensus(sleepRrRows))"
                if offset == 0, let first = sleepRrRows.first, let last = sleepRrRows.last,
                   let raw = try? await store.rawRrIntervals(deviceId: resolvedOwner, from: first.ts,
                                                             to: last.ts, limit: Int.max) {
                    let whoop5 = (try? await store.isWhoop5RRSource(
                        deviceId: resolvedOwner,
                        unlabelledAliasOfWhoop5: activeWhoop5RR && resolvedOwner == canonicalWhoop)) ?? false
                    if let lag = RRDeliveryPaths.standardMinusHistoryOffset(raw, whoop5: whoop5) {
                        diagLine += "\nrr paths clock day=\(res.daily.day) standardMinusHistory=\(lag)"
                    }
                }
                if verdict == .crossSecondOverCount || verdict == .sameSecondOverCount {
                    let rrOrds = sleepRrRows.map { $0.ord }
                    let sample = HRVAnalyzer.densestSecondWindowSample(
                        tsSec: ts, rrMs: sleepRr, srcCodes: sleepRrRows.map { $0.srcChannel?.rawValue },
                        ords: rrOrds)
                    if !sample.isEmpty { diagLine += "\nhrv rrsample day=\(res.daily.day) \(sample)" }
                    let deliveries = HRVAnalyzer.deliveryHistogram(
                        tsSec: ts, rrMs: sleepRr, ords: rrOrds)
                    if !deliveries.isEmpty { diagLine += "\n\(deliveries) day=\(res.daily.day)" }
                    let dupPairs = HRVAnalyzer.duplicatePairRatios(
                        tsSec: ts, rrMs: sleepRr, ords: rrOrds)
                    if !dupPairs.isEmpty { diagLine += "\n\(dupPairs) day=\(res.daily.day)" }
                    let ex = HRVAnalyzer.collapseOverCount(tsSec: ts, rrMs: sleepRr, rrTolMs: 0)
                    let dd = HRVAnalyzer.collapseOverCount(tsSec: ts, rrMs: sleepRr)
                    let hDd = HRVAnalyzer.analyze(rawRR: dd.rrMs)
                    let covEx = HRVAnalyzer.rrCoverage(tsSec: ex.tsSec, rrMs: ex.rrMs)
                    let covDd = HRVAnalyzer.rrCoverage(tsSec: dd.tsSec, rrMs: dd.rrMs)
                    let accDd = HRVAnalyzer.beatAccurateFraction(tsSec: dd.tsSec, rrMs: dd.rrMs)
                    diagLine += "\nhrv dedup day=\(res.daily.day) exactN=\(ex.rrMs.count)/\(sleepRr.count) "
                        + "covExact=\(String(format: "%.2f", covEx)) | ch40N=\(dd.rrMs.count) "
                        + "cov40=\(String(format: "%.2f", covDd)) beatAcc40=\(String(format: "%.2f", accDd)) "
                        + "rmssd40=\(ms(hDd.rmssd))ms sdnn40=\(ms(hDd.sdnn))ms meanNN40=\(ms(hDd.meanNN))ms "
                        + "| collapse candidates only; the DELIVERY histogram above sizes the fix"
                }
                hrvDiag = diagLine
                hrvOverCounted = (verdict == .crossSecondOverCount || verdict == .sameSecondOverCount)
            } else {
                hrvDiagFastPathSkipped = true
                respGateIntegrity = fastVerdict.rawValue
                if res.daily.respRateBpm == nil {
                    respGateAcc = HRVAnalyzer.beatAccurateFraction(tsSec: ts, rrMs: sleepRr)
                }
                hrvDiag = nil
                hrvOverCounted = false
            }
        }
        // ── RHR floor-vs-mean diagnostic (#691) ────────────────────────────────────────────────
        // Make the recurring "NOOP's resting HR reads LOWER than my sleeping-HR app" reports
        // explainable from the strap log instead of a guess. The two numbers measure different
        // things BY DESIGN, not a bug: NOOP's `restingHr` is the WHOOP-style FLOOR (the lowest
        // sustained 5-min in-bed level , SleepStager picks the min 5-min rolling-mean HR per session,
        // and the day takes the .min() across them), whereas a "sleeping HR" app reports the night
        // MEAN over the whole asleep span. The mean always sits above the floor, so NOOP looking
        // lower is correct. Log BOTH so a report ships proof of the gap. Mean is computed over the
        // SAME matched in-bed span the floor came from (so they're directly comparable); a night
        // with no banked floor (no matched sleep) logs nil and the line is skipped. Logging only ,
        // no scoring change. Counts/bpm only; no timestamps or PII (LiveState.append also scrubs).
        // Computed here (pure inputs) and carried out so the main actor can replay it through
        // `host.diagnostic` in the SAME per-day order , the sink is a MainActor-bound closure.
        var rhrLine: String?
        var rhrBinLine: String?
        if let floor = res.daily.restingHr {
            let inBedBpms = hr.filter { s in
                res.cachedSleep.contains { s.ts >= $0.startTs && s.ts < $0.endTs }
            }.map { $0.bpm }
            rhrLine = Self.rhrFloorMeanLogLine(day: res.daily.day, floor: floor, inBedBpms: inBedBpms)
            // #1943: conformance check that the gate `sessionRestingHR` now applies agrees with
            // the shipped floor. Silent when the gate is correctly applied.
            rhrBinLine = SleepStager.rhrBinGateLogLine(
                day: res.daily.day,
                sessions: res.cachedSleep.map { ($0.startTs, $0.endTs) },
                hr: hr, shippedFloor: floor)
        }
        // #1331 respiratory diagnostic — a run of nil nights localises when it stopped. Same
        // pure-compute-here / replay-on-main-actor path as rhrLine.
        let respLine: String? = Self.respRateLogLine(day: res.daily.day,
                                                    respRateBpm: res.daily.respRateBpm,
                                                    beatAccurate: respGateAcc,
                                                    rrIntegrity: respGateIntegrity)
        // #103/queue-11a: SpO₂ candidate nightly mean. Only computed when the display toggle is
        // ON, and the transform is device-conditional (#1086-style brand lookup, matching
        // `skinTempWornToleranceSec`'s idiom just above): a WHOOP owner averages the in-band
        // (70–100) `spo2_candidate_82` V18Aux byte; an Oura owner averages the ring's own `0x6F`
        // SpO2 (`spo2`, already fetched above for `nightlySpo2RawMeans`) through the ceiling@100
        // transform — see `AnalyticsEngine.nightlySpo2CeilingMean`'s doc for why ceiling@100 is
        // queue 11a's starting choice. nil on a WHOOP 4.0 (no v18 aux stream) with no candidate
        // decode, an Oura night with no in-window plausible sample, or when the toggle is OFF.
        // The mean is written to metricSeries as "spo2_candidate" in pass 2, never to `spo2Pct` —
        // the guard test `testHistoricalV18OpticalFieldsAreNotNamedPhysiologically` enforces that
        // boundary for the WHOOP path.
        var spo2CandidateMean: Int? = nil
        if spo2CandidateDisplayOn {
            if isOuraOwner {
                if let cand = AnalyticsEngine.nightlySpo2CeilingMean(res.sleepSessions, spo2: spo2) {
                    spo2CandidateMean = cand.mean
                }
            } else if !auxSamples.isEmpty {
                if let cand = AnalyticsEngine.nightlySpo2CandidateMean(res.sleepSessions, aux: auxSamples) {
                    spo2CandidateMean = cand.mean
                }
            }
        }
        // #1169 SHADOW METRIC (instrumentation only): the primary-session MEAN resting HR, recorded
        // beside the shipped nightly HR FLOOR (daily.restingHr = min per session) so the mean-vs-floor
        // comparison the issue asks for accrues on real devices. NEVER shown and NEVER fed to any
        // score; #1174's definition is unchanged — this only records its per-night output. The
        // windowing + delegation lives in the byte-identical, tested `AnalyticsEngine`.
        let (primarySessionRHR, primarySessionRHRCoverage) =
            AnalyticsEngine.primarySessionRestingHRWithCoverage(sessions: res.sleepSessions, hr: eligibleHR)
        // #66 (W5.2) SHADOW METRICS: hardware-gated Lipponen–Tarvainen nightly HRV and decimal RHR.
        let vitalsShadow: NightlyVitals.Outcome?
        if vitalsAuxFloor != nil,
           let quarantined = try? await store.suspectRrTimestamps(deviceId: resolvedOwner, from: from, to: to) {
            let hqMask = NightlyVitals.HardwareQuality.mask(
                aux: auxSamples, sleepState: rawSleepStateSamples, wristOff: wristOff,
                start: from, end: to)
            vitalsShadow = NightlyVitals.evaluate(
                sessions: res.sleepSessions, mainNightBlocks: res.mainNightBlocks,
                rr: rr, hr: hr, mask: hqMask, rule: .ltV1, tzOffsetSec: dayTzOffset,
                quarantinedRRSeconds: quarantined, evidence: evidence)
        } else {
            vitalsShadow = nil
        }
        // #67 (W5.3) SLEEP PROVENANCE: pure observer over this pass's staged sessions & raw streams.
        // Never feeds back into detectSleep or Viterbi labels (Invariant I1).
        let sleepProvBuilt: SleepProvenanceBuilder.Built?
        if !res.cachedSleep.isEmpty {
            let ownedRows = Self.ownedSessions(res.cachedSleep, defaultOwner: computedId)
            // `try?` would take "none joined" for a failed read.
            let split: Set<String>?
            do { split = try SleepNightOverrides.splitIDs(ownedRows, store: store) } catch { return nil }
            let mainGrp = SleepNight.mainGroup(ownedRows, offsetSec: dayTzOffset,
                                               habitualMidsleepSec: habitualMidsleepSec,
                                               splitMergeSessionIds: split)
            let groupRows = (mainGrp.isEmpty ? res.cachedSleep : mainGrp).sorted { $0.startTs < $1.startTs }
            let gStart = groupRows.map(\.effectiveStartTs).min() ?? from
            let gEnd = groupRows.map(\.endTs).max() ?? to
            let cov = SleepStreamCoverage.compute(
                start: gStart, end: gEnd,
                hr: eligibleHR.map { ($0.ts, $0.bpm) },
                gravity: grav.map { ($0.ts, $0.x, $0.y, $0.z) },
                rr: eligibleRR.map { ($0.ts, $0.rrMs) },
                skinTemp: skin.map { ($0.ts, Double($0.raw) / 100.0) },
                bandTs: bandSleepState.map(\.ts)
            )
            let hrClockSources: Set<String> = (try? await store.distinctHrTimestampSources(
                deviceId: resolvedOwner, from: gStart, toExclusive: gEnd
            )) ?? []
            let clockSrc: SleepClockSource = {
                if hrClockSources.isEmpty { return .unknownLegacy }
                if hrClockSources.count > 1 { return .mixed }
                return SleepClockSource.fromRaw(hrClockSources.first ?? "")
            }()
            let auxExp = skinFamily != .whoop4 && !isOuraOwner
                && !auxSamples.contains { $0.ts >= gStart && $0.ts < gEnd }
            var sessionInputs: [SleepProvenanceBuilder.SessionInput] = []
            for s in groupRows {
                let ss = s.effectiveStartTs, ee = s.endTs
                guard let cells = res.sessionCells[s.startTs] else { continue }
                let durArr = cells.duration, masked = cells.masked, nEp = masked.count
                let segments = (try? JSONDecoder().decode([StageSegment].self,
                    from: Data((s.stagesJSON ?? "[]").utf8))) ?? []
                let labels = (0..<nEp).map { i -> String? in
                    let mid = ss + i * 30 + (durArr[i] - 1) / 2
                    return segments.first { $0.start <= mid && mid < $0.end }?.stage.lowercased()
                }
                let unscored = labels.map { $0.map(SleepStageVocabulary.isUnscored) ?? true }
                let hasMasked = masked.contains(true)
                let lat: SleepStagerV2.StagedLattice
                if !hasMasked, ss == s.startTs, let cachedLat = res.sessionV2Lattices[s.startTs] {
                    lat = cachedLat
                    Self.provenanceReuseStats.recordReuse()
                } else {
                    Self.provenanceReuseStats.recordFallback()
                    func rejected(_ t: Int) -> Bool {
                        return t >= ss && t < ee && masked[(t - ss) / 30]
                    }
                    lat = SleepStagerV2.stageLattice(start: ss, end: ee,
                        grav: grav.filter { !rejected($0.ts) },
                        hr: eligibleHR.filter { !rejected($0.ts) },
                        rr: eligibleRR.filter { !rejected($0.ts) })
                }
                let invalidStarts = cells.invalidLatticeEpochs(lat.epochStarts, start: ss, end: ee, unscored: unscored)
                let posts = SleepStagerV2.posteriors(for: lat, invalidEpochStarts: invalidStarts)
                let postByStart = Dictionary(uniqueKeysWithValues: zip(lat.epochStarts, posts))
                let postArr: [Double?] = labels.enumerated().map { i, label in
                    guard let label else { return nil }
                    let mid = ss + i * 30 + (durArr[i] - 1) / 2
                    return postByStart[mid / 30 * 30]?.gamma?[label == "wake" ? "awake" : label]
                }
                let epConf = cells.classify(posterior: postArr, unscored: unscored, auxExpired: auxExp)
                sessionInputs.append(.init(
                    detectedStartTs: s.startTs,
                    effectiveStartTs: ss,
                    endTs: ee,
                    stagesJSON: s.stagesJSON ?? "[]",
                    epochs: epConf
                ))
            }
            let legacySparse = groupRows.contains { $0.stagingSparse == true }
            let holed = HypnogramCoverage.isHoledGroup(groupRows)
            sleepProvBuilt = SleepProvenanceBuilder.build(SleepProvenanceBuilder.Context(
                day: day,
                originCode: 1,
                method: settings.sleepStagerMethod.rawValue,
                engine: SleepProvenanceConstants.activeEngine,
                sessions: sessionInputs,
                coverage: cov,
                hrOnly: res.daily.sleepHrOnly ?? false,
                legacyDetectionSparse: legacySparse,
                rrOvercountNight: hrvOverCounted ?? false,
                auxExpired: auxExp,
                holedTimeline: holed,
                napAccepted: false,
                clock: clockSrc,
                clockOffsetS: 0,
                clockBad: false,
                bandVeto: SleepStager.bandStateWakeVetoEnabled ? .applied : (bandSleepState.isEmpty ? .off : .shadow),
                confidenceBasis: 1
            ))
        } else {
            sleepProvBuilt = nil
        }
        return DayScan(result: res, inputProbe: probe,
                       rhrLine: rhrLine, rhrBinLine: rhrBinLine, respLine: respLine,
                       readOwner: resolvedOwner, hrRows: hr.count,
                       sleepTrace: sleepTrace, hrvTrace: hrvTrace,
                       hrvDiag: hrvDiag,
                       spo2Candidate: spo2CandidateMean,
                       hrvOverCounted: hrvOverCounted,
                       primarySessionRHR: primarySessionRHR,
                       primarySessionRHRCoverage: primarySessionRHRCoverage,
                       vitalsShadow: vitalsShadow, inputSignature: inputSignature, restingGiven: restingAround?.bpm,
                       sleepProvBuilt: sleepProvBuilt,
                       hrvDiagDeepSweep: hrvDiagDeepSweep,
                       hrvDiagFastPathSkipped: hrvDiagFastPathSkipped)
    }
}
