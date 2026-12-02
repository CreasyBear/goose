package com.noop.analytics

import com.noop.data.GravitySample
import com.noop.data.HrSample
import com.noop.data.OuraRespScale
import com.noop.data.RespSample
import com.noop.data.RrInterval
import com.noop.data.StepSample
import com.noop.data.WhoopRepository

/** Restages an explicit edit from raw. Background recomputes keep committed edit payloads immutable. */
object SleepStageHealer {

    /**
     * The core's staging of a window, with the wearer's own stager settings; null when this build has no core.
     * `NoopApplication` points it at [com.noop.core.CoreMath.restage]. An answer whose value is null means the core
     * found too little raw data, which the caller treats as it treats this copy's null.
     */
    @Volatile var coreRestage: ((deviceId: String, start: Long, end: Long) -> com.noop.core.CoreMath.Answer<String?>?)? = null

    /**
     * Re-derive stages from the raw streams for `[start, end]` (read under the strap [deviceId]),
     * returning the encoded `stagesJSON`, or `null` when the strap does NOT densely cover the window —
     * stage only with at least 20 distinct usable gravity seconds and half the window scorable.
     *
     * The ±1h pad is context for features, not part of the admission window.
     */
    suspend fun restageFromRaw(
        repo: WhoopRepository,
        deviceId: String,
        start: Long,
        end: Long,
        // Experimental staging (Settings → Experimental · Sleep staging). The analytics layer is
        // Context-free, so the flag is threaded in from the Context-aware caller. When true, stage with
        // SleepStagerV2; else V1. This PARAMETER defaults false so existing callers / tests are unaffected
        // — the stored preference the app threads in is default TRUE, so the shipped app gets V2. (V7 3b)
        useExperimentalSleepV2: Boolean = false,
        // Opt-in motion-aware wake refinement (#364 "Proposal 2" follow-up; density gate precedent #345).
        // Same Context-free threading as [useExperimentalSleepV2]; default false so existing callers/tests
        // are unaffected. Runs AFTER whichever stager above just ran and self-gates on the night's OWN
        // observed gravity + step density, so turning it on is a no-op for any night too sparse to trust
        // (e.g. a WHOOP 4.0, which never emits a step sample at all).
        useMotionAwareWake: Boolean = false,
    ): String? {
        // Android without Room: the shared core stages the window with the wearer's stager, as the Apple apps do
        // (`EditedSleepHeal.restage`). This copy remains for a build without the core and the JVM tests.
        coreRestage?.invoke(deviceId, start, end)?.let { return it.value }
        val lo = start - 3_600L
        val hi = end + 3_600L
        val grav = repo.gravitySamplesForDevice(deviceId, lo, hi, IntelligenceEngine.STREAM_LIMIT)
        // Cheap density gate FIRST (count only) so a sparse imported night skips the three further reads.
        if (!isDense(grav, start, end)) return null
        val hr = repo.hrSamplesForDevice(deviceId, lo, hi, IntelligenceEngine.STREAM_LIMIT)
        val rr = repo.rrIntervalsForDevice(deviceId, lo, hi, IntelligenceEngine.STREAM_LIMIT)
        // Same provenance refusal as the nightly scan: an Oura ring's respiration rows are its own
        // per-window RATE stored as instrumentation, not the ~1 Hz raw ADC waveform this stager reads,
        // so they never reach a re-stage either. See `OuraRespScale.forScoring`. Mirrors Swift.
        val resp = OuraRespScale.forScoring(
            repo.respSamples(deviceId, lo, hi, IntelligenceEngine.STREAM_LIMIT), deviceId,
        )
        // Only read when the refinement might actually use it — no point paying for it on the (default) off path.
        val steps = if (useMotionAwareWake) repo.stepSamples(deviceId, lo, hi, IntelligenceEngine.STREAM_LIMIT) else emptyList()
        return restageFromSamples(start, end, grav, hr, rr, resp, useExperimentalSleepV2, steps, useMotionAwareWake)
    }

    /** Gravity admission alone; the caller must also check scorable time. */
    fun isDense(grav: List<GravitySample>, start: Long, end: Long): Boolean =
        usableGravitySeconds(grav, start, end).size >= 20

    private fun usableGravitySeconds(grav: List<GravitySample>, start: Long, end: Long): Set<Long> =
        grav.asSequence().filter {
            it.ts >= start && it.ts < end && it.x.isFinite() && it.y.isFinite() && it.z.isFinite() &&
                (it.x != 0.0 || it.y != 0.0 || it.z != 0.0)
        }.map { it.ts }.toSet()

    /**
     * Pure re-stage: gate on gravity density, then run [SleepStager.stageSession] over the LOCKED
     * `[start, end]` bounds and encode deterministically via [AnalyticsEngine.encodeStages]. Returns
     * `null` when the raw isn't dense (caller keeps the stored stages). No I/O — the test feeds raw
     * sample lists directly. The `grav` list is the SAME ±1h-padded read [restageFromRaw] fetched;
     * [SleepStager.stageSession] clips each stream to `[start, end]` itself (`rowsBetween`), so passing
     * the padded lists is correct and matches the in-engine staging.
     */
    fun restageFromSamples(
        start: Long,
        end: Long,
        grav: List<GravitySample>,
        hr: List<HrSample>,
        rr: List<RrInterval>,
        resp: List<RespSample>,
        // Opt-in experimental staging: V2 cardiorespiratory recipe when true, else default V1 (default false
        // so existing callers / tests stay on V1 — the V1 path is byte-identical). (V7 Pillar 3b)
        useExperimentalSleepV2: Boolean = false,
        // Step stream for the motion-aware wake refinement below. Default empty keeps every existing
        // positional caller/test byte-identical (the refinement is a no-op with no steps either way).
        steps: List<StepSample> = emptyList(),
        // Opt-in motion-aware wake refinement (#364 follow-up): a post-pass over whichever stager above
        // just ran, reclassifying a hot-but-still wake segment to light. Default false, self-gated on
        // observed density either way — see [WakeMotionRefinement].
        useMotionAwareWake: Boolean = false,
    ): String? {
        val seconds = usableGravitySeconds(grav, start, end)
        if (seconds.size < 20) return null
        val cells = seconds.mapTo(HashSet()) { (it - start) / 30L }
        for (h in hr) if (h.ts >= start && h.ts < end && h.bpm in 25..240) cells.add((h.ts - start) / 30L)
        if (2L * cells.sumOf { minOf(30L, end - start - it * 30L) } < end - start) return null
        val segs = if (useExperimentalSleepV2) {
            SleepStagerV2.stageSession(start = start, end = end, grav = grav, hr = hr, rr = rr, resp = resp)
        } else {
            SleepStager.stageSession(start = start, end = end, grav = grav, hr = hr, rr = rr, resp = resp)
        }
        val refined = WakeMotionRefinement.apply(segs, grav, steps, useMotionAwareWake)
        return AnalyticsEngine.encodeStages(refined)
    }

}
