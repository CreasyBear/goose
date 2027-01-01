package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.noop.readmodel.DietComponent
import com.noop.readmodel.DietNutrient
import com.noop.readmodel.DietQualityIntent
import com.noop.readmodel.DietQualityState
import com.noop.readmodel.DietScorePart
import com.noop.readmodel.PageAction
import com.noop.readmodel.ScoreGap
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.isLargerThanTwoSteps
import java.util.Locale
import kotlin.math.roundToInt

/** The index always describes seven days. Only the nutrient report changes span. */
@Composable
public fun DietQualityPage(
    state: DietQualityState,
    nutrientDays: Int = 7,
    send: (DietQualityIntent) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val through = formatShortDayLabel(state.dayISO)
    val dayOnly = nutrientDays == 1
    val source = if (state.source == "sample") "Sample food log" else "Food log"
    Column(
        modifier = Modifier.fillMaxWidth().background(tokens.page)
            .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16)
            .testTag("diet_quality_page"),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        if ("loading" in state.missingReasons) {
            FoodStateBanner("Loading diet quality", "Reading the food log.", null, null)
            return@Column
        }
        if (state.missingReasons.any { it == "failed" || it == "unavailable" || it == "quality_unavailable" }) {
            FoodStateBanner(
                title = "Could not load diet quality",
                detail = "$source · 7 days through $through. Score unavailable.",
                actionLabel = "Try again",
                onAction = { send(DietQualityIntent(PageAction.retry, state.generation, state.dayISO)) },
            )
            return@Column
        }

        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseText("Diet quality (AHEI)", GooseType.Body, color = tokens.textSecondary)
            detail("$source · 7 days through $through")
            if (state.today) detail("Today is still in progress.")
            val score = state.ahei
            if (score != null) {
                scoreFigure(score)
                detail("Worked out over ${state.daysMeasured} logged days")
                if (state.usesDefaults) {
                    if ("sex_unspecified" in state.missingReasons) {
                        detail("The score uses default criteria because profile sex is unknown.")
                    }
                    if (state.parts.any { it.gap != null || it.partial }) {
                        detail("The score uses zero for missing amounts. Some foods lack details.")
                    }
                }
            } else {
                val reason = when {
                    state.daysMeasured < 5 -> "5 logged days needed for a score."
                    state.parts.any { it.gap != null } -> "The food log lacks the details needed to judge the score."
                    else -> "Score unavailable."
                }
                GooseText("${state.daysMeasured} of 7 days logged. $reason", GooseType.Body, color = tokens.textSecondary)
            }
            state.processedShare?.let {
                qualityRow("Highly processed food", "${percent(it)}%", "Share of energy from foods with a known NOVA class")
            }
        }

        Column(Modifier.fillMaxWidth()) {
            FoodSectionHeader("Score components", null, null, null)
            state.parts.forEachIndexed { index, part ->
                if (index > 0) FoodDivider()
                scoreRow(part)
            }
            FoodDivider()
            detail("Based on Harvard AHEI-2010 and the food log. Trans fat is excluded because the data is incomplete.")
        }

        Column(Modifier.fillMaxWidth()) {
            FoodSectionHeader("Nutrients", null, null, null)
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S20)) {
                FoodUnderlineTab("7 days", !dayOnly) {
                    send(DietQualityIntent(PageAction.selectWindow, state.generation, state.dayISO, "week"))
                }
                FoodUnderlineTab("Day", dayOnly) {
                    send(DietQualityIntent(PageAction.selectWindow, state.generation, state.dayISO, "day"))
                }
            }
            val tooFew = !dayOnly && state.nutrientLoggedDays < state.weekNeeded
            detail(when {
                dayOnly -> "Intake on $through"
                tooFew -> "${state.weekNeeded} logged days needed for daily averages."
                else -> "Daily averages over ${state.nutrientLoggedDays} logged days through $through"
            })
            if (state.nutrients.isEmpty()) detail("No nutrient data available.")
            state.nutrients.forEach { nutrient ->
                FoodDivider()
                nutrientRow(nutrient, tooFew)
            }
        }
    }
}

@Composable
private fun detail(text: String) {
    GooseText(text, GooseType.Detail, color = GooseTheme.tokens.textSecondary, digits = true)
}

@Composable
private fun scoreFigure(score: Double) {
    val number: @Composable () -> Unit = {
        GooseDotMatrixText(
            text = formatFoodInt(score), style = GooseType.HeroNight,
            unitForSemantics = "of 100 AHEI score", testTag = "diet_quality_ahei_score",
        )
    }
    val scale: @Composable () -> Unit = {
        GooseText("/ 100", GooseType.UnitMedium, color = GooseTheme.tokens.textSecondary)
    }
    if (isLargerThanTwoSteps) {
        number()
        scale()
    } else {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            number()
            scale()
        }
    }
}

@Composable
private fun scoreRow(part: DietScorePart) {
    val id = part.component
    val (name, unit) = when (id) {
        DietComponent.vegetables -> "Vegetables" to "portions/day"
        DietComponent.fruit -> "Whole fruit" to "portions/day"
        DietComponent.wholeGrains -> "Whole grains" to "g/day"
        DietComponent.sugaryDrinks -> "Sugary drinks" to "portions/day"
        DietComponent.nutsLegumes -> "Nuts and legumes" to "portions/day"
        DietComponent.redMeat -> "Red and processed meat" to "portions/day"
        DietComponent.fishOmega3 -> "Omega-3 fats" to "mg/day"
        DietComponent.polyFats -> "Polyunsaturated fats" to "% of energy"
        DietComponent.sodium -> "Sodium" to "mg/day"
        DietComponent.alcohol -> "Alcohol" to "drinks/day"
    }
    val title = if (id.isLimit) "$name (limit)" else name
    val direction = if (id.isLimit) "Less scores higher" else "More scores higher"
    val amount = part.amountPerDay?.let { "${quantity(it)} $unit · " }.orEmpty()
    val value = when (part.gap) {
        ScoreGap.tooFewDays -> "Too few logged days"
        ScoreGap.missingInputs -> when (id) {
            DietComponent.wholeGrains -> "Portion weights unknown"
            DietComponent.sugaryDrinks -> "Drink or sugar data missing"
            DietComponent.fishOmega3 -> "EPA and DHA unknown"
            DietComponent.polyFats -> "Fat or energy unknown"
            DietComponent.sodium -> "Sodium and salt unknown"
            DietComponent.alcohol -> "Alcohol amount unknown"
            else -> "Food groups or portions unknown"
        }
        ScoreGap.unavailable -> "Component unavailable"
        null -> part.points?.let { "${formatFoodOneDecimal(it)} / 10" } ?: "Component unavailable"
    }
    val note = if (part.partial) " · Some entries lack data" else ""
    qualityRow(title, value, amount + direction + note, part.points)
}

@Composable
private fun qualityRow(title: String, value: String, subtitle: String, points: Double? = null) {
    val large = isLargerThanTwoSteps
    Column(
        Modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget).padding(vertical = GooseSpacing.S12),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        GooseText(title, GooseType.RowTitle)
        if (subtitle.isNotEmpty()) detail(subtitle)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            if (points != null && !large) {
                GooseMeter(
                    modifier = Modifier.width(84.dp),
                    model = MeterSpec(
                        mode = MeterSpec.Mode.Track,
                        samples = listOf(points / 10.0),
                        domain = 0.0..1.0,
                        signal = Signal.Recovery,
                        spoken = "$title ${formatFoodOneDecimal(points)} of 10 points",
                        height = GooseSpacing.TrackThin,
                    ),
                )
            }
            GooseText(value, GooseType.Value, digits = true)
        }
    }
}

@Composable
private fun nutrientRow(row: DietNutrient, tooFew: Boolean) {
    val unit = nutrientUnit(row.id)
    val coverage = row.coverage
    val value = when {
        !row.known -> "Not known"
        tooFew -> "No average yet"
        else -> row.value?.let { (if (row.partial) "At least " else "") + "${quantity(it)} $unit" } ?: "Not known"
    }
    val notes = buildList {
        if (coverage != null && row.partial) {
            if (row.id == "epa_g") add("Some EPA or DHA amounts are missing")
            add("${percent(coverage)}% of logged energy covered")
        }
        row.estimatedShare?.takeIf { it > 0 }?.let { add("${percent(it)}% estimated from similar foods") }
        row.modelShare?.takeIf { it > 0 }?.let { add("${percent(it)}% estimated by a model") }
        row.reference?.let {
            val direction = when (row.referenceKind) {
                "atMost" -> "at most "
                "atLeast" -> "at least "
                else -> ""
            }
            add("Daily reference ${direction}${quantity(it)} $unit")
            row.referenceSource?.let { source -> add(source) }
        }
    }
    qualityRow(humanizeNutrientName(row.id), value, notes.joinToString(" · "))
}

private fun percent(share: Double): String = when {
    share > 0.0 && share < 0.01 -> "<1"
    share > 0.99 && share < 1.0 -> ">99"
    else -> (share * 100).roundToInt().toString()
}

private fun quantity(value: Double): String = when {
    value > 0 && value < 0.001 -> "<0.001"
    value in 0.001..0.999 -> String.format(Locale.US, "%.3f", value).removeSuffix("0").removeSuffix("0")
    else -> formatFoodOneDecimal(value)
}

private fun humanizeNutrientName(id: String): String = when (id) {
    "epa_g" -> "EPA and DHA"
    "fiber_g" -> "Fibre"
    "sat_fat_g" -> "Saturated fat"
    "mono_fat_g" -> "Monounsaturated fat"
    "poly_fat_g" -> "Polyunsaturated fat"
    else -> id.substringBeforeLast('_').replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
}

private fun nutrientUnit(id: String): String = when {
    id.endsWith("_mg") -> "mg"
    id.endsWith("_ug") || id.endsWith("_mcg") -> "µg"
    id.endsWith("_kcal") -> "kcal"
    else -> "g"
}
