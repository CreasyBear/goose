package com.noop.ui.biohack

import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSolver
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.ui.biohack.*
import com.noop.ui.today.dueLabel
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToLong

/** Curated 1-tap quick-log presets grouped cleanly by category. */
internal val PK_QUICK_PRESETS: List<PkQuickPreset> = listOf(
    PkQuickPreset(
        id = "preset_espresso",
        label = "Espresso",
        subtitle = "65 mg caffeine",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.CAFFEINE.id,
        quantity = DoseQuantity(65.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_double_shot",
        label = "Double Shot",
        subtitle = "130 mg caffeine",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.CAFFEINE.id,
        quantity = DoseQuantity(130.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_matcha",
        label = "Matcha",
        subtitle = "70 mg caffeine",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.CAFFEINE.id,
        quantity = DoseQuantity(70.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_us_drink",
        label = "US Standard Drink",
        subtitle = "14 g ethanol",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.ETHANOL.id,
        quantity = DoseQuantity(14.0, DoseUnit.G),
    ),
    PkQuickPreset(
        id = "preset_nicotine_pouch",
        label = "Nicotine Pouch",
        subtitle = "4 mg buccal",
        category = PkQuickPresetCategory.STIMULANTS_ALCOHOL,
        compoundId = PkCompoundCatalog.NICOTINE_BUCCAL.id,
        quantity = DoseQuantity(4.0, DoseUnit.MG),
        route = Route.BUCCAL,
    ),
    PkQuickPreset(
        id = "preset_l_theanine",
        label = "L-Theanine",
        subtitle = "200 mg oral",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.L_THEANINE.id,
        quantity = DoseQuantity(200.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_melatonin_ir",
        label = "Melatonin IR",
        subtitle = "300 µg (0.3 mg)",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.MELATONIN_IR.id,
        quantity = DoseQuantity(300.0, DoseUnit.MCG),
    ),
    PkQuickPreset(
        id = "preset_melatonin_er",
        label = "Melatonin ER",
        subtitle = "2 mg bimodal",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.MELATONIN_ER.id,
        quantity = DoseQuantity(2.0, DoseUnit.MG),
        formulation = Formulation.EXTENDED_BIMODAL,
    ),
    PkQuickPreset(
        id = "preset_mg_glycinate",
        label = "Mg Bisglycinate",
        subtitle = "200 mg elemental",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.MAGNESIUM_GLYCINATE.id,
        quantity = DoseQuantity(200.0, DoseUnit.MG),
    ),
    PkQuickPreset(
        id = "preset_creatine",
        label = "Creatine",
        subtitle = "5 g monohydrate",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
        quantity = DoseQuantity(5.0, DoseUnit.G),
    ),
    PkQuickPreset(
        id = "preset_electrolytes",
        label = "Electrolytes",
        subtitle = "500 mg Na+",
        category = PkQuickPresetCategory.EVENING_STACK,
        compoundId = PkCompoundCatalog.ELECTROLYTES_SODIUM.id,
        quantity = DoseQuantity(500.0, DoseUnit.MG),
    ),
)

/**
 * Resolves the current active titration step for a 1-tap `"Log Scheduled Dose"` prompt.
 * Never mutates dose history automatically — strictly returns a suggestion for explicit confirmation.
 */
internal fun resolveNextScheduledDose(
    schedule: DoseSchedule,
    compoundName: String,
    confirmedDoses: List<DoseEvent>,
    nowEpochSec: Long,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
): PkScheduledDoseSuggestion? {
    if (!schedule.active || schedule.steps.isEmpty()) return null
    val orderedSteps = schedule.steps.sortedBy { it.stepIndex }
    val elapsedDays = ((nowEpochSec - schedule.startEpochSec).coerceAtLeast(0L) / 86_400L).toInt()
    var cumulativeDays = 0
    var activeStep = orderedSteps.last()
    for (step in orderedSteps) {
        cumulativeDays += step.durationDays
        if (elapsedDays < cumulativeDays) {
            activeStep = step
            break
        }
    }

    val intervalSec = (activeStep.intervalHours * 3_600.0).roundToLong().coerceAtLeast(3_600L)
    val lastLogged = confirmedDoses
        .filter { d ->
            d.scheduleId == schedule.id ||
                d.compoundId.equals(schedule.compoundId, ignoreCase = true)
        }
        .maxOfOrNull { it.takenAtEpochSec }

    val isDue = lastLogged == null || nowEpochSec - lastLogged >= intervalSec
    val schedTime = java.time.Instant.ofEpochSecond(schedule.startEpochSec).atZone(zone).toLocalTime()
    // Align scheduled day rollovers with the 4 AM logical day used on Today (TodayModels/PkSnapshotLoader).
    val todayDate = com.noop.ui.logicalDay(java.time.Instant.ofEpochSecond(nowEpochSec).atZone(zone))
    val scheduledDueEpochSec = maxOf(
        schedule.startEpochSec,
        todayDate.atTime(schedTime).atZone(zone).toEpochSecond(),
    )
    val schedHm = formatEpochHm(scheduledDueEpochSec, zone)
    val dueLabel = when {
        isDue && scheduledDueEpochSec < nowEpochSec -> "Overdue $schedHm"
        isDue -> "Due $schedHm"
        else -> {
            val remainingH = ((intervalSec - (nowEpochSec - lastLogged!!)) / 3_600.0).coerceAtLeast(0.0)
            if (remainingH >= 24.0) {
                val days = ceil(remainingH / 24.0).toInt()
                if (days == 1) "Next in 1 day" else "Next in $days days"
            } else {
                val hours = ceil(remainingH).toInt()
                if (hours == 1) "Next in 1 hour" else "Next in $hours hours"
            }
        }
    }

    return PkScheduledDoseSuggestion(
        scheduleId = schedule.id,
        compoundId = schedule.compoundId,
        compoundName = compoundName,
        stepIndex = activeStep.stepIndex,
        stepLabel = activeStep.label.ifBlank { activeStep.doseQuantity.formatCompact() },
        quantity = activeStep.doseQuantity,
        route = schedule.route,
        formulation = schedule.formulation,
        intervalHours = activeStep.intervalHours,
        dueLabel = dueLabel,
        isDue = isDue,
    )
}

/** Valid units allowed within a compound's [UnitFamily] (structurally preventing IU/mg/mL mixing). */
internal fun allowedUnitsForFamily(family: UnitFamily): List<DoseUnit> = when (family) {
    UnitFamily.MASS -> listOf(DoseUnit.MCG, DoseUnit.MG, DoseUnit.G)
    UnitFamily.VOLUME -> listOf(DoseUnit.ML)
    UnitFamily.ACTIVITY -> listOf(DoseUnit.IU)
}

/**
 * Validates and builds a `USER_CUSTOM` [PkCompoundSpec] with live safeguarded Newton-Bisection
 * convergence verification when [modelChoice] is [CustomCompoundModelChoice.BATEMAN_1COMP].
 */
internal fun validateCustomCompoundDraft(
    name: String,
    unitFamily: UnitFamily,
    defaultUnit: DoseUnit,
    defaultAmountText: String,
    modelChoice: CustomCompoundModelChoice,
    tmaxHoursText: String,
    halfLifeHoursText: String,
    bioavailabilityText: String,
    linkedBiomarkerKey: String = "",
): CustomCompoundValidationResult {
    val cleanName = name.trim()
    if (cleanName.isEmpty()) {
        return CustomCompoundValidationResult(false, null, "Compound name required.", null)
    }
    if (defaultUnit.family != unitFamily) {
        return CustomCompoundValidationResult(
            false,
            null,
            "Unit ${defaultUnit.symbol} does not match family $unitFamily.",
            null,
        )
    }
    val defaultAmt = defaultAmountText.trim().toDoubleOrNull()
    if (defaultAmt == null || !defaultAmt.isFinite() || defaultAmt <= 0.0) {
        return CustomCompoundValidationResult(false, null, "Default dose must be > 0.", null)
    }
    val idSlug = "custom_" + cleanName.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
        .ifEmpty { "compound" }

    val model: KineticModel
    var solverSummary: String? = null
    when (modelChoice) {
        CustomCompoundModelChoice.BATEMAN_1COMP -> {
            val tmax = tmaxHoursText.trim().toDoubleOrNull()
            val halfLife = halfLifeHoursText.trim().toDoubleOrNull()
            val bio = bioavailabilityText.trim().toDoubleOrNull() ?: 1.0
            if (tmax == null || !tmax.isFinite() || tmax < 0.0 || tmax > 168.0) {
                return CustomCompoundValidationResult(false, null, "Time to peak must be in 0..168 hours.", null)
            }
            if (halfLife == null || !halfLife.isFinite() || halfLife <= 0.05 || halfLife > 1000.0) {
                return CustomCompoundValidationResult(false, null, "Half-life must be in 0.05..1000 hours.", null)
            }
            if (!bio.isFinite() || bio <= 0.0 || bio > 1.0) {
                return CustomCompoundValidationResult(false, null, "Bioavailability F must be in (0, 1].", null)
            }
            val solved = try {
                PkSolver.solveAbsorptionRateKa(tmax, halfLife)
            } catch (e: Exception) {
                return CustomCompoundValidationResult(false, null, e.message ?: "Solver failed.", null)
            }
            solverSummary = "ka ${String.format(Locale.US, "%.3f", solved.kaPerHour)}/h · ke ${String.format(Locale.US, "%.4f", solved.kePerHour)}/h (${solved.iterations} iter)"
            model = KineticModel.Bateman1Comp(
                halfLifeHours = halfLife,
                timeToPeakHours = tmax,
                bioavailability = bio,
            )
        }
        CustomCompoundModelChoice.HOMEOSTATIC_NON_KINETIC -> {
            model = KineticModel.HomeostaticIntake()
            solverSummary = "Non-kinetic intake tracking (no plasma decay curve)"
        }
        CustomCompoundModelChoice.TISSUE_STORE -> {
            val key = linkedBiomarkerKey.trim().ifEmpty { cleanName }
            model = KineticModel.TissueStore(
                linkedBiomarkerKey = key,
                steadyStateWeeks = 4..12,
                washoutDays = 30,
            )
            solverSummary = "Tissue-stored tracking linked to $key"
        }
    }

    val spec = PkCompoundSpec(
        id = idSlug,
        name = cleanName,
        category = PkCompoundCategory.CUSTOM,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = unitFamily,
        defaultDose = DoseQuantity(defaultAmt, defaultUnit),
        model = model,
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.USER_CUSTOM,
            citation = "User-defined custom compound profile",
        ),
        qualitativeNotes = "Custom profile supplied by wearer.",
    )
    return CustomCompoundValidationResult(true, spec, null, solverSummary)
}

/** Helper to construct a v2-compatible [DoseEvent] preserving canonical `doseMg` for Mac Bridge parity. */
internal fun createDoseEventForSpec(
    id: String,
    spec: PkCompoundSpec,
    quantity: DoseQuantity,
    takenAtEpochSec: Long,
    route: Route = spec.defaultRoute,
    formulation: Formulation = spec.defaultFormulation,
    fedState: FedState = FedState.AUTO,
    scheduleId: String? = null,
    doseUnknown: Boolean = false,
    note: String = "",
    overrideHalfLifeHours: Double? = null,
    utcOffsetSeconds: Int? = com.noop.biohack.captureOffsetSeconds(takenAtEpochSec),
): DoseEvent {
    val safeQuantity = if (doseUnknown) DoseQuantity(0.0, spec.defaultDose.unit) else quantity
    val canonicalMg = if (safeQuantity.family == UnitFamily.MASS) safeQuantity.toCanonical() else 0.0
    return DoseEvent(
        id = id,
        compoundId = spec.id,
        compoundName = spec.name,
        doseMg = canonicalMg,
        takenAtEpochSec = takenAtEpochSec,
        halfLifeHours = overrideHalfLifeHours ?: spec.halfLifeHours ?: 0.0,
        doseAmount = safeQuantity.amount,
        doseUnit = safeQuantity.unit,
        route = route,
        formulation = formulation,
        fedState = fedState,
        scheduleId = scheduleId,
        doseUnknown = doseUnknown,
        note = note.trim(),
        overrideHalfLifeHours = overrideHalfLifeHours,
        utcOffsetSeconds = utcOffsetSeconds,
    )
}
