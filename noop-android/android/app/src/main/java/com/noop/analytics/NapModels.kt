package com.noop.analytics

/** Tri-state verdict for one candidate window. Conservative by construction. */
enum class NapVerdict {
    /** Confident short nap: dense quiet motion + a settled HR band over a plausible nap length. */
    NAP,

    /** Confident NOT a nap: the window had dense data but the person was clearly awake/active. */
    NONE,

    /** Couldn't tell — too little dense data, or mixed signals. Shown honestly, never guessed. */
    INCONCLUSIVE,
}

/**
 * A proposed nap the user can review (accept → it becomes a manual nap session; dismiss → forgotten).
 * Times are wall-clock unix seconds. [confidence] in 0..1 is for ordering/UI only — NEVER a medical claim.
 */
data class NapCandidate(
    val start: Long,
    val end: Long,
    /** Mean HR over the quiet stretch (bpm), for the honest review-card sub-line. Null if no HR landed. */
    val meanHr: Int?,
    /** 0..1 ordering confidence (motion quietness + HR settling). Not a probability, not a diagnosis. */
    val confidence: Double,
) {
    val durationS: Long get() = end - start
}

/** The full outcome of one Swift evaluation: the verdict + (when NAP) the candidate to offer for review. */
data class NapDecision(
    val verdict: NapVerdict,
    /** Present only when [verdict] == NAP; the window to offer as a review card. */
    val candidate: NapCandidate?,
)

/**
 * User-tunable thresholds. Defaults calibrated from the same on-wrist data the SedentaryDetector used
 * (desk/quiet ≈ 0.05–0.10 g smoothed, walking ≈ 0.2–0.4 g) plus typical resting-HR bands. Mirrors the
 * macOS NapConfig; keep the numbers identical for cross-platform parity.
 */
data class NapConfig(
    /** Feature toggle (default OFF — opt-in, manual-first). */
    val enabled: Boolean = false,
    /** Shortest stretch that counts as a nap (minutes). Below this it's just sitting still. */
    val minNapMinutes: Int = 20,
    /** Longest a daytime "nap" can be before it's really main sleep we shouldn't fold in (minutes). */
    val maxNapMinutes: Int = 90,
    /** Smoothed wrist-motion at/under this (g) is "lying still" — quieter than the sedentary threshold,
     *  because a nap needs genuine stillness, not just "not walking". */
    val stillThresholdG: Double = 0.08,
    /** HR must sit at/under (restingHr + this margin) bpm to read as asleep, not awake-but-still. */
    val hrSettleMarginBpm: Int = 8,
    /** Rolling-mean window (seconds) for the motion signal — shorter than the sedentary one so a brief
     *  nap isn't smoothed away. */
    val smoothWindowSeconds: Double = 120.0,
)
