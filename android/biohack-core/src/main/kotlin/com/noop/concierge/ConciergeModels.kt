package com.noop.concierge

import com.noop.biohack.ParsedCheckInDraft

/**
 * Pure-JVM domain models for the Universal Concierge Composer (`:biohack-core`).
 *
 * Hard invariants:
 * - Zero Android, AndroidX, Compose, SQLite, or `org.json` dependencies.
 * - Every emitted [ConciergeActionCard] defaults [ConciergeActionCard.confirmed] to `false`.
 * - Every card carries explicit [ConciergeProvenance] (`measured` vs `photo-estimated` vs `voice-parsed`, etc.).
 * - No writable store reference exists anywhere in this package.
 */

enum class ConciergeProvenance(val wireTag: String, val badge: String) {
    MEASURED("measured", "MEASURED"),
    BARCODE("barcode", "BARCODE"),
    OCR("ocr", "LABEL OCR"),
    VOICE_PARSED("voice-parsed", "VOICE PARSED"),
    PHOTO_ESTIMATED("photo-estimated", "PHOTO ESTIMATED"),
    TEXT_PARSED("text-parsed", "TEXT PARSED"),
    COACH_REFINED("coach-refined", "COACH REFINED"),
}

enum class ConciergeConfidence {
    HIGH,
    MEDIUM,
    LOW,
}

enum class CardResolutionState {
    READY,
    QUEUED_OFFLINE,
    PROCESSING,
    FAILED,
}

enum class ConciergeInputMode {
    VOICE,
    TEXT,
    PHOTO,
    BARCODE,
    LABEL_OCR,
}

/**
 * 1:1 pure-JVM mirror of `GooseMetricKey.wireKey` so [ConciergeCardValidator] can validate
 * biometric deep links without importing `:app`.
 */
enum class ConciergeMetricWireKey(val wireKey: String) {
    CHARGE("charge"),
    HRV("hrv"),
    RESTING_HR("rhr"),
    SLEEP_MINUTES("sleepMinutes"),
    SLEEP_EFFICIENCY("sleepEfficiency"),
    DEEP_MINUTES("deepMinutes"),
    REM_MINUTES("remMinutes"),
    LIGHT_MINUTES("lightMinutes"),
    SLEEP_DEBT("sleepDebt"),
    SRI("sri"),
    MIDSLEEP("midsleep"),
    STRAIN("strain"),
    STRESS("stress"),
    SKIN_TEMP("skinTemp"),
    RESP_RATE("respRate"),
    SPO2("spo2");

    companion object {
        val LEGAL_WIRE_KEYS: Set<String> = entries.mapTo(LinkedHashSet()) { it.wireKey }

        fun fromWire(wire: String): ConciergeMetricWireKey? =
            entries.firstOrNull { it.wireKey.equals(wire, ignoreCase = true) }
    }
}

/** 1:1 pure-JVM mirror of `GooseChartRange`. */
enum class ConciergeChartRangeWire(val wire: String) {
    D7("D7"),
    D14("D14"),
    D30("D30"),
    D90("D90"),
    Y1("Y1"),
    ALL("ALL"),
}

/**
 * Pure navigation targets mapping 1:1 to `GooseDrilldownRoute` / `GooseRoute` in `:app`.
 */
sealed interface ConciergeNavTarget {
    data class RecoveryDetail(
        val range: ConciergeChartRangeWire = ConciergeChartRangeWire.D14,
    ) : ConciergeNavTarget

    data class MetricHistory(
        val metricWireKey: String,
        val range: ConciergeChartRangeWire = ConciergeChartRangeWire.D30,
    ) : ConciergeNavTarget

    data class SleepNight(
        val dayKey: String,
    ) : ConciergeNavTarget

    data class DayTimeline(
        val dayKey: String,
        val metricKey: String = "heartRate",
    ) : ConciergeNavTarget

    data class JournalEvidence(
        val canonical: String,
        val outcome: String = "hrv",
    ) : ConciergeNavTarget

    data object FoodCapture : ConciergeNavTarget
    data object FoodLabelOcr : ConciergeNavTarget
    data object JournalCheckIn : ConciergeNavTarget
    data object CoachSettings : ConciergeNavTarget
}

data class CitedMetricChip(
    val label: String,
    val valueText: String,
    val deltaText: String? = null,
)

data class ConciergeDeepLink(
    val label: String,
    val target: ConciergeNavTarget,
)

data class MealCardItem(
    val foodId: String?,
    val name: String,
    val grams: Double?,
    val kcal: Double,
    val proteinG: Double?,
    val carbsG: Double?,
    val fatG: Double?,
    val origin: String,
    val estimated: Boolean,
    val catalogJson: String? = null,
)

sealed interface ConciergeCommand {
    /**
     * Always targets the fallback-first Phone Smart Alarm (`SmartAlarmStore` / `SmartAlarmScheduler`),
     * never auto-enabling `KEY_STRAP_SETTING_WRITES`.
     */
    data class SetPhoneAlarm(
        val enabled: Boolean,
        val targetMinutes: Int? = null,
        val windowMinutes: Int? = null,
        /** `Calendar.DAY_OF_WEEK` values (`1=Sun .. 7=Sat`); `null` keeps existing schedule. */
        val weekdays: Set<Int>? = null,
    ) : ConciergeCommand

    data class SetRestMode(
        val enabled: Boolean,
        /** `"illness"` | `"freeze_baseline"` | `"recovery"`. */
        val reason: String? = null,
        val durationDays: Int? = null,
    ) : ConciergeCommand

    data class SetTravelMode(
        val enabled: Boolean,
        val freezeBaseline: Boolean = true,
    ) : ConciergeCommand
}

sealed interface ConciergeActionCard {
    val cardId: String
    val dayKey: String
    val createdAtEpochMs: Long
    val rawInput: String
    val provenance: ConciergeProvenance
    val confidence: ConciergeConfidence
    val state: CardResolutionState

    /** True ONLY after the user taps the explicit Confirm CTA. Never defaults to true. */
    val confirmed: Boolean

    // 1. MEAL CARD -> CoreFood.logCart / CoreFood.quick
    data class MealCard(
        override val cardId: String,
        override val dayKey: String,
        override val createdAtEpochMs: Long,
        override val rawInput: String,
        override val provenance: ConciergeProvenance,
        override val confidence: ConciergeConfidence,
        override val state: CardResolutionState = CardResolutionState.READY,
        override val confirmed: Boolean = false,
        val loggedAtEpochSec: Long,
        val mealSlot: String? = null,
        val items: List<MealCardItem>,
        val unmatchedNames: List<String> = emptyList(),
        val localPhotoId: String? = null,
        val totalKcal: Double,
        val proteinG: Double?,
        val carbsG: Double?,
        val fatG: Double?,
        val fallbackActions: List<String> = emptyList(),
        val errorMessage: String? = null,
    ) : ConciergeActionCard

    // 2. CHECK-IN / DAY-LOG CARD -> saveCheckInDraft() (CoreUserInputs + BiohackStore) + MoodStore
    data class CheckInCard(
        override val cardId: String,
        override val dayKey: String,
        override val createdAtEpochMs: Long,
        override val rawInput: String,
        override val provenance: ConciergeProvenance,
        override val confidence: ConciergeConfidence,
        override val state: CardResolutionState = CardResolutionState.READY,
        override val confirmed: Boolean = false,
        val draft: ParsedCheckInDraft,
        val moodScore: Double? = null,
        val saveDailyNote: Boolean = true,
        val groundedSynthesisLines: List<String> = emptyList(),
        val suggestRestMode: Boolean = false,
    ) : ConciergeActionCard

    // 3. CONVERSATIONAL COMMAND CARD -> SmartAlarmStore/Scheduler, GooseRestMode, NoopPrefs
    data class CommandCard(
        override val cardId: String,
        override val dayKey: String,
        override val createdAtEpochMs: Long,
        override val rawInput: String,
        override val provenance: ConciergeProvenance,
        override val confidence: ConciergeConfidence,
        override val state: CardResolutionState = CardResolutionState.READY,
        override val confirmed: Boolean = false,
        val command: ConciergeCommand,
        val summaryTitle: String,
        val impactSubtitle: String,
        val requiresExactAlarmPermission: Boolean = false,
    ) : ConciergeActionCard

    // 4. BIOMETRIC QUESTION / SYNTHESIS CARD (Read-only; 0 DB writes) -> GooseDrilldownRoute deep links
    data class BiometricAnswerCard(
        override val cardId: String,
        override val dayKey: String,
        override val createdAtEpochMs: Long,
        override val rawInput: String,
        override val provenance: ConciergeProvenance,
        override val confidence: ConciergeConfidence,
        override val state: CardResolutionState = CardResolutionState.READY,
        override val confirmed: Boolean = false,
        val headline: String,
        val detailLines: List<String>,
        val citedMetrics: List<CitedMetricChip>,
        val deepLinks: List<ConciergeDeepLink>,
    ) : ConciergeActionCard
}

/**
 * Read-only overnight biometric context passed into [ConciergeIntentRouter] for grounded
 * Tier-0 Biometric Q&A and Check-In synthesis (never holds a writable store reference).
 */
data class BiometricSnapshot(
    val dayKey: String,
    val hrvMs: Double? = null,
    val hrvBaseline7dMs: Double? = null,
    val hrvBaseline30dMs: Double? = null,
    val restingHrBpm: Double? = null,
    val restingHrBaseline7dBpm: Double? = null,
    val chargePct: Double? = null,
    val chargeBaseline7dPct: Double? = null,
    val sleepMinutes: Double? = null,
    val sleepBaseline7dMinutes: Double? = null,
    val deepMinutes: Double? = null,
    val remMinutes: Double? = null,
    val sleepEfficiencyPct: Double? = null,
    val strain: Double? = null,
    val stressMean: Double? = null,
    val skinTempDevC: Double? = null,
    val respRateBpm: Double? = null,
    val spo2Pct: Double? = null,
    val recentConfounders: List<String> = emptyList(),
)

/** Read-only food catalog candidate returned by an offline lookup adapter (BLS / custom / recipes). */
data class FoodLookupCandidate(
    val foodId: String,
    val name: String,
    val servingG: Double? = null,
    val kcalPer100g: Double,
    val proteinPer100g: Double? = null,
    val carbsPer100g: Double? = null,
    val fatPer100g: Double? = null,
    val catalogJson: String? = null,
)

/** Read-only food lookup seam so `:biohack-core` stays 100% decoupled from SwiftCore JNI / Android. */
fun interface FoodLookupPort {
    fun search(query: String, limit: Int): List<FoodLookupCandidate>
}
