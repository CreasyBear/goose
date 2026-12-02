package com.noop.concierge

import com.noop.biohack.JournalSentenceParser
import java.time.LocalDate

/**
 * Outcome of validating a [ConciergeActionCard] against strict schema, numeric-bound,
 * canonical-allowlist, and legal deep-link invariants.
 */
data class CardValidationResult(
    val valid: Boolean,
    val errors: List<String> = emptyList(),
)

/**
 * Pure-JVM schema validator for every [ConciergeActionCard] emitted by Tier-0 or Tier-1 parsers.
 * Enforces non-blank IDs, valid ISO day keys, finite non-negative macros, valid journal canonicals,
 * legal command bounds, and legal `GooseMetricKey` deep links.
 */
object ConciergeCardValidator {

    const val MAX_KCAL = 50_000.0
    const val MAX_MACRO_G = 5_000.0
    const val MAX_GRAMS = 10_000.0
    const val MAX_CAFFEINE_MG = 2_000.0
    const val MAX_JOURNAL_NUMERIC = 100_000.0

    val ALLOWED_FOOD_ORIGINS: Set<String> = setOf(
        "barcode",
        "label",
        "voice",
        "photo",
        "coach",
        "quick",
        "search",
        "recipe",
        "copy",
        "online",
    )

    val ALLOWED_MEAL_SLOTS: Set<String> = setOf(
        "breakfast",
        "lunch",
        "dinner",
        "snack",
    )

    val ALLOWED_REST_REASONS: Set<String> = setOf(
        "illness",
        "freeze_baseline",
        "recovery",
    )

    private val DAY_KEY_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")

    fun isValid(
        card: ConciergeActionCard,
        allowedCanonicals: Set<String> = JournalSentenceParser.STARTER_CANONICALS.toSet(),
    ): Boolean = validate(card, allowedCanonicals).valid

    fun validate(
        card: ConciergeActionCard,
        allowedCanonicals: Set<String> = JournalSentenceParser.STARTER_CANONICALS.toSet(),
    ): CardValidationResult {
        val errors = mutableListOf<String>()

        if (card.cardId.isBlank()) errors.add("cardId must not be blank")
        if (!isValidDayKey(card.dayKey)) errors.add("dayKey must be a valid YYYY-MM-DD date: '${card.dayKey}'")
        if (card.createdAtEpochMs <= 0L) errors.add("createdAtEpochMs must be positive")
        if (card.provenance.wireTag.isBlank()) errors.add("provenance.wireTag must not be blank")

        when (card) {
            is ConciergeActionCard.MealCard -> validateMealCard(card, errors)
            is ConciergeActionCard.CheckInCard -> validateCheckInCard(card, allowedCanonicals, errors)
            is ConciergeActionCard.CommandCard -> validateCommandCard(card, errors)
            is ConciergeActionCard.BiometricAnswerCard -> validateBiometricAnswerCard(card, errors)
        }

        return CardValidationResult(valid = errors.isEmpty(), errors = errors)
    }

    private fun validateMealCard(card: ConciergeActionCard.MealCard, errors: MutableList<String>) {
        if (card.loggedAtEpochSec <= 0L) errors.add("MealCard.loggedAtEpochSec must be positive")
        if (card.mealSlot != null && card.mealSlot !in ALLOWED_MEAL_SLOTS) {
            errors.add("MealCard.mealSlot invalid: '${card.mealSlot}'")
        }
        validateNonNegativeFinite("MealCard.totalKcal", card.totalKcal, MAX_KCAL, errors)
        card.proteinG?.let { validateNonNegativeFinite("MealCard.proteinG", it, MAX_MACRO_G, errors) }
        card.carbsG?.let { validateNonNegativeFinite("MealCard.carbsG", it, MAX_MACRO_G, errors) }
        card.fatG?.let { validateNonNegativeFinite("MealCard.fatG", it, MAX_MACRO_G, errors) }

        if (card.state == CardResolutionState.READY &&
            card.items.isEmpty() &&
            card.unmatchedNames.isEmpty() &&
            card.fallbackActions.isEmpty()
        ) {
            errors.add("READY MealCard must contain items, unmatchedNames, or fallbackActions")
        }

        card.items.forEachIndexed { idx, item ->
            if (item.name.isBlank()) errors.add("MealCard.items[$idx].name must not be blank")
            if (item.origin !in ALLOWED_FOOD_ORIGINS) {
                errors.add("MealCard.items[$idx].origin invalid: '${item.origin}'")
            }
            item.grams?.let { g ->
                if (!g.isFinite() || g <= 0.0 || g > MAX_GRAMS) {
                    errors.add("MealCard.items[$idx].grams out of bounds: $g")
                }
            }
            validateNonNegativeFinite("MealCard.items[$idx].kcal", item.kcal, MAX_KCAL, errors)
            item.proteinG?.let { validateNonNegativeFinite("MealCard.items[$idx].proteinG", it, MAX_MACRO_G, errors) }
            item.carbsG?.let { validateNonNegativeFinite("MealCard.items[$idx].carbsG", it, MAX_MACRO_G, errors) }
            item.fatG?.let { validateNonNegativeFinite("MealCard.items[$idx].fatG", it, MAX_MACRO_G, errors) }
        }
    }

    private fun validateCheckInCard(
        card: ConciergeActionCard.CheckInCard,
        allowedCanonicals: Set<String>,
        errors: MutableList<String>,
    ) {
        val allowedNorms = buildSet {
            for (c in JournalSentenceParser.STARTER_CANONICALS) add(JournalSentenceParser.normalizeKey(c))
            for (c in allowedCanonicals) add(JournalSentenceParser.normalizeKey(c))
        }

        card.moodScore?.let { score ->
            if (!score.isFinite() || score !in 1.0..5.0) {
                errors.add("CheckInCard.moodScore must be in 1.0..5.0, got $score")
            }
        }

        card.draft.journalProposals.forEachIndexed { idx, p ->
            if (p.canonical.isBlank()) {
                errors.add("CheckInCard.draft.journalProposals[$idx].canonical must not be blank")
            } else if (JournalSentenceParser.normalizeKey(p.canonical) !in allowedNorms) {
                errors.add("CheckInCard.draft.journalProposals[$idx].canonical not in allowlist: '${p.canonical}'")
            }
            if (p.displayName.isBlank()) {
                errors.add("CheckInCard.draft.journalProposals[$idx].displayName must not be blank")
            }
            p.numericValue?.let { v ->
                if (!v.isFinite() || v < 0.0 || v > MAX_JOURNAL_NUMERIC) {
                    errors.add("CheckInCard.draft.journalProposals[$idx].numericValue out of bounds: $v")
                }
            }
        }

        card.draft.caffeineDoses.forEachIndexed { idx, dose ->
            if (dose.count <= 0) errors.add("caffeineDoses[$idx].count must be > 0")
            if (!dose.doseMgEach.isFinite() || dose.doseMgEach <= 0.0 || dose.totalMg > MAX_CAFFEINE_MG) {
                errors.add("caffeineDoses[$idx] dose out of bounds: ${dose.totalMg} mg")
            }
            if (dose.inferredEpochSec <= 0L) errors.add("caffeineDoses[$idx].inferredEpochSec must be positive")
        }

        if (card.groundedSynthesisLines.size > 3) {
            errors.add("CheckInCard.groundedSynthesisLines must have at most 3 lines")
        }
        if (card.groundedSynthesisLines.any { it.isBlank() }) {
            errors.add("CheckInCard.groundedSynthesisLines must not contain blank lines")
        }
    }

    private fun validateCommandCard(card: ConciergeActionCard.CommandCard, errors: MutableList<String>) {
        if (card.summaryTitle.isBlank()) errors.add("CommandCard.summaryTitle must not be blank")
        if (card.impactSubtitle.isBlank()) errors.add("CommandCard.impactSubtitle must not be blank")

        when (val cmd = card.command) {
            is ConciergeCommand.SetPhoneAlarm -> {
                cmd.targetMinutes?.let { m ->
                    if (m !in 0..1439) errors.add("SetPhoneAlarm.targetMinutes must be in 0..1439, got $m")
                }
                cmd.windowMinutes?.let { w ->
                    if (w !in 0..60) errors.add("SetPhoneAlarm.windowMinutes must be in 0..60, got $w")
                }
                cmd.weekdays?.let { days ->
                    if (days.isEmpty() || days.any { it !in 1..7 }) {
                        errors.add("SetPhoneAlarm.weekdays must be non-empty subset of 1..7, got $days")
                    }
                }
            }
            is ConciergeCommand.SetRestMode -> {
                cmd.reason?.let { r ->
                    if (r !in ALLOWED_REST_REASONS) errors.add("SetRestMode.reason invalid: '$r'")
                }
                cmd.durationDays?.let { d ->
                    if (d !in 1..30) errors.add("SetRestMode.durationDays must be in 1..30, got $d")
                }
            }
            is ConciergeCommand.SetTravelMode -> {
                // Boolean-only command; always structurally valid.
            }
        }
    }

    private fun validateBiometricAnswerCard(
        card: ConciergeActionCard.BiometricAnswerCard,
        errors: MutableList<String>,
    ) {
        if (card.headline.isBlank()) errors.add("BiometricAnswerCard.headline must not be blank")
        if (card.detailLines.size > 4) errors.add("BiometricAnswerCard.detailLines must have at most 4 lines")
        if (card.detailLines.any { it.isBlank() }) errors.add("BiometricAnswerCard.detailLines must not contain blank lines")

        card.citedMetrics.forEachIndexed { idx, chip ->
            if (chip.label.isBlank() || chip.valueText.isBlank()) {
                errors.add("BiometricAnswerCard.citedMetrics[$idx] label and valueText must not be blank")
            }
        }

        card.deepLinks.forEachIndexed { idx, link ->
            if (link.label.isBlank()) errors.add("BiometricAnswerCard.deepLinks[$idx].label must not be blank")
            when (val target = link.target) {
                is ConciergeNavTarget.MetricHistory -> {
                    if (target.metricWireKey !in ConciergeMetricWireKey.LEGAL_WIRE_KEYS) {
                        errors.add("BiometricAnswerCard.deepLinks[$idx] illegal metricWireKey: '${target.metricWireKey}'")
                    }
                }
                is ConciergeNavTarget.SleepNight -> {
                    if (!isValidDayKey(target.dayKey)) {
                        errors.add("BiometricAnswerCard.deepLinks[$idx] illegal SleepNight dayKey: '${target.dayKey}'")
                    }
                }
                is ConciergeNavTarget.DayTimeline -> {
                    if (!isValidDayKey(target.dayKey) || target.metricKey.isBlank()) {
                        errors.add("BiometricAnswerCard.deepLinks[$idx] illegal DayTimeline target")
                    }
                }
                is ConciergeNavTarget.JournalEvidence -> {
                    if (target.canonical.isBlank() || target.outcome.isBlank()) {
                        errors.add("BiometricAnswerCard.deepLinks[$idx] illegal JournalEvidence target")
                    }
                }
                is ConciergeNavTarget.RecoveryDetail,
                ConciergeNavTarget.FoodCapture,
                ConciergeNavTarget.FoodLabelOcr,
                ConciergeNavTarget.JournalCheckIn,
                ConciergeNavTarget.CoachSettings,
                -> Unit
            }
        }
    }

    private fun validateNonNegativeFinite(
        field: String,
        value: Double,
        max: Double,
        errors: MutableList<String>,
    ) {
        if (!value.isFinite() || value < 0.0 || value > max) {
            errors.add("$field must be finite in 0.0..$max, got $value")
        }
    }

    private fun isValidDayKey(dayKey: String): Boolean {
        if (!DAY_KEY_REGEX.matches(dayKey)) return false
        return try {
            LocalDate.parse(dayKey)
            true
        } catch (_: Exception) {
            false
        }
    }
}
