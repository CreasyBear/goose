package com.noop.ui.nutrition

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreDietPlan
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodDataPrefs
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DietPlanTabView(
    dayKey: String,
    onMutated: () -> Unit,
    onOpenFoodSettings: () -> Unit,
    onOpenWeighIn: () -> Unit = {},
    onOpenLogMeal: () -> Unit = {},
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
    major: (@Composable () -> Unit)? = null,
    weightRow: (@Composable () -> Unit)? = null,
    majorRendersDietQuality: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()

    var localRevision by remember { mutableIntStateOf(0) }
    var snapshot by remember { mutableStateOf<FoodPlanTabSnapshot?>(null) }
    var loading by remember { mutableStateOf(true) }

    var nutrientSpan by rememberSaveable { mutableStateOf(NutrientSpan.WEEK) }
    var allNutrientsExpanded by rememberSaveable { mutableStateOf(false) }
    var expandedNutrientKey by remember { mutableStateOf<String?>(null) }

    var setupOpen by remember { mutableStateOf(false) }
    var endPlanConfirmOpen by remember { mutableStateOf(false) }
    var localWeeklyOutcome by remember { mutableStateOf<CoreDietPlan.Outcome?>(null) }
    var localWeeklyApplied by remember { mutableStateOf(false) }
    var weeklyMutating by remember { mutableStateOf(false) }

    LaunchedEffect(dayKey, coreRevision, localRevision) {
        val loaded = withContext(Dispatchers.IO) { loadFoodPlanTabSnapshot(context, dayKey, zone) }
        snapshot = loaded
        if (loaded.plan == null) {
            localWeeklyOutcome = null
            localWeeklyApplied = false
        } else if (loaded.weeklyOutcome != null) {
            localWeeklyOutcome = loaded.weeklyOutcome
            localWeeklyApplied = loaded.weeklyAutoApplied
        }
        loading = false
        if (loaded.weeklyAutoApplied) onMutated()
    }

    fun mutatePlan(block: () -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) {
                CoreRead.open(context)
                runCatchingCancellable { block() }
            }
            localRevision++
            CoreReaderState.noteDataChanged()
            onMutated()
        }
    }

    val snap = snapshot
    GoosePageShell(
        showHeader = false,
        listState = rememberLazyListState(),
        modifier = modifier,
        major = major,
    ) {
        if (snap == null && loading) {
            item(key = "plan_loading", contentType = "status") {
                GooseStatusStrip(title = "Loading diet plan & nutrients…", dotColor = tokens.contentTertiary)
            }
            return@GoosePageShell
        }
        if (snap == null) return@GoosePageShell

        val activePlan = snap.plan
        val resolved = snap.resolved
        val planDay = snap.planDay

        if (major == null || !majorRendersDietQuality) {
            item(key = "ahei_quality", contentType = "ahei") {
                AheiDietQualityBlock(score = snap.weekWithScore?.score, male = snap.person.sex == "male")
            }
        }

        if (weightRow != null) {
            item(key = "weight_empty_row", contentType = "weight_empty") { weightRow() }
        }

        if (activePlan == null) {
            item(key = "plan_cta", contentType = "plan_cta") {
                GooseSection(title = "Adaptive diet plan", trailingDoor = "Settings", onTrailingClick = onOpenFoodSettings) {
                    Text(
                        text = "Set a lose, maintain, gain, or recomposition target calibrated to your strap burn and scale trend.",
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                    )
                    Spacer(Modifier.height(GooseSpacing.S8))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GoosePrimaryButton(text = "Create plan", onClick = { setupOpen = true }, modifier = Modifier.weight(1f))
                        GooseGhostButton(text = "Weigh in", onClick = onOpenWeighIn, modifier = Modifier.weight(1f))
                    }
                }
            }
        } else {
            val targets = GooseFoodPlanModels.resolveActivePlanDisplayTargets(planDay, resolved)
            item(key = "active_plan_summary", contentType = "plan_summary") {
                GooseSection(
                    title = "${GooseFoodPlanModels.goalLabel(activePlan.goal)} · ${GooseFoodPlanModels.formLabel(activePlan.form)}",
                    trailingDoor = "Edit",
                    onTrailingClick = { setupOpen = true },
                ) {
                    val canonicalKcal = snap.dayEnergy.targetKcal ?: targets?.dayKcal
                    if (canonicalKcal != null && !activePlan.hideNumbers) {
                        val proteinVal = snap.dayEnergy.targetProteinG ?: targets?.proteinG ?: 0.0
                        val carbsVal = snap.dayEnergy.targetCarbsG ?: targets?.carbsG ?: 0.0
                        val fatVal = snap.dayEnergy.targetFatG ?: targets?.fatG ?: 0.0
                        GooseStatStrip(
                            listOf(
                                GooseStatCell("Target", GooseFoodEnergyModels.formatKcalRounded(canonicalKcal), "kcal"),
                                GooseStatCell("Protein", "${proteinVal.roundToInt()}g"),
                                GooseStatCell("Carbs", "${carbsVal.roundToInt()}g"),
                                GooseStatCell("Fat", "${fatVal.roundToInt()}g"),
                            ),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GooseTextDoor("Weigh in", onClick = onOpenWeighIn)
                        GooseTextDoor("Sync & import", onClick = onOpenFoodSettings)
                        GooseTextDoor("End plan", onClick = { endPlanConfirmOpen = true })
                    }
                }
            }

            if (snap.progress != null) {
                val prog = GooseFoodPlanModels.buildDietProgressSummary(snap.progress, resolved)
                item(key = "plan_progress", contentType = "progress") {
                    GooseSection(title = prog.title, trailingDoor = prog.forecastLine) {
                        Text(prog.detail, style = GooseType.Body.copy(color = tokens.contentPrimary))
                        prog.trajectoryLine?.let { Text(it, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
                        prog.fraction?.let { frac ->
                            Spacer(Modifier.height(GooseSpacing.S8))
                            GooseProportionTrack(shares = listOf(GooseProportionShare(frac, tokens.signalRecoveryHigh)))
                        }
                        prog.metrics.forEach { m ->
                            GooseKeyValueRow(key = m.label, value = m.valueText)
                        }
                        val cleanWeeks = GooseFoodPlanModels.sanitizeForecastWeeks(resolved?.weeks.orEmpty())
                        if (cleanWeeks.size >= 2) {
                            val forecastSeries = remember(cleanWeeks, snap.todayKey) {
                                val maxIdx = (cleanWeeks.size - 1).coerceAtLeast(1).toDouble()
                                GooseChartSeries(
                                    datasetKey = DatasetKey("plan", "forecast", snap.todayKey, zone.id, cleanWeeks.size.toLong()),
                                    kicker = "Projected weight",
                                    title = "Forecast",
                                    unit = "kg",
                                    markStyle = ChartMarkStyle.LINE,
                                    colorRole = GooseChartColorRole.RECOVERY,
                                    points = cleanWeeks.mapIndexed { i, w ->
                                        ChartPoint(xKey = "W${w.week}", xFraction = i / maxIdx, value = w.midKg, min = w.lowKg, max = w.highKg)
                                    },
                                    yFormatter = { String.format(Locale.US, "%.1f", it) },
                                    valueFormatter = { String.format(Locale.US, "%.1f", it) },
                                )
                            }
                            GooseScrubbableChart(series = forecastSeries, plotHeight = GoosePlotHeight.Compact, showRangeStrip = false)
                        }
                    }
                }
            }

            if (planDay != null) {
                val cal = GooseFoodPlanModels.buildBurnCalibration(planDay, activePlan)
                item(key = "burn_calibration", contentType = "calibration") {
                    GooseSection(title = "Burn calibration") {
                        Text(cal.comparisonLine, style = GooseType.Body.copy(color = tokens.contentPrimary))
                        Text(cal.coverageLine, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                        if (cal.hasEstimate) {
                            Spacer(Modifier.height(GooseSpacing.S8))
                            GooseTextDoor(cal.toggleLabel, onClick = {
                                mutatePlan { CoreDietPlan.save(context, GooseFoodPlanModels.switchBurnSource(activePlan, useScale = !cal.isOnScale)) }
                            })
                        }
                    }
                }
            }

            localWeeklyOutcome?.let { outcome ->
                val checkIn = GooseFoodPlanModels.formatWeeklyCheckIn(outcome, localWeeklyApplied)
                item(key = "weekly_checkin", contentType = "checkin") {
                    GooseSection(title = "Weekly check-in", trailingDoor = checkIn.headline) {
                        Text(checkIn.detail, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                        if (!checkIn.isHold && !checkIn.applied && !weeklyMutating) {
                            Spacer(Modifier.height(GooseSpacing.S8))
                            GoosePrimaryButton(
                                text = "Apply ${checkIn.headline}",
                                onClick = {
                                    weeklyMutating = true
                                    mutatePlan {
                                        CoreDietPlan.save(
                                            context,
                                            activePlan.copy(adjustmentKcal = activePlan.adjustmentKcal + outcome.changeKcal, lastAdjustedDay = snap.todayKey),
                                        )
                                    }
                                    localWeeklyApplied = true
                                    weeklyMutating = false
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            snap.advice?.suggestions.orEmpty().take(3).forEachIndexed { idx, adv ->
                val copy = GooseFoodPlanModels.formatAdviceCopy(adv)
                item(key = "plan_advice_$idx", contentType = "advice") {
                    Column(Modifier.fillMaxWidth()) {
                        GooseRecordRow(
                            title = copy.title,
                            subtitle = copy.detail,
                            trailingText = copy.actionLabel,
                            onClick = {
                                when (adv.action) {
                                    "openWeight" -> onOpenWeighIn()
                                    "openLog" -> onOpenLogMeal()
                                    "addKcal" -> mutatePlan { CoreDietPlan.save(context, activePlan.copy(adjustmentKcal = activePlan.adjustmentKcal + 150.0)) }
                                    else -> setupOpen = true
                                }
                            },
                        )
                    }
                }
            }
        }

        item(key = "nutrients_block", contentType = "nutrients") {
            val activeReport = if (nutrientSpan == NutrientSpan.WEEK) snap.weekNutrients else snap.dayNutrients
            NutrientsOverviewBlock(
                report = activeReport,
                span = nutrientSpan,
                onSelectSpan = { nutrientSpan = it },
                pinnedKeys = snap.pinnedNutrients,
                allExpanded = allNutrientsExpanded,
                expandedKey = expandedNutrientKey,
                onToggleExpandAll = { allNutrientsExpanded = !allNutrientsExpanded },
                onToggleExpandNutrient = { key -> expandedNutrientKey = if (expandedNutrientKey == key) null else key },
                onTogglePin = { key ->
                    FoodDataPrefs(context).togglePinnedNutrient(key)
                    localRevision++
                },
            )
        }
    }

    if (setupOpen && snap != null) {
        DietPlanSetupSheet(
            existingPlan = snap.plan,
            person = snap.person,
            burnForPlan = snap.burnForPlan,
            kcalPerKg = snap.kcalPerKg,
            zone = zone,
            onDismiss = { setupOpen = false },
            onSavePlan = { next ->
                setupOpen = false
                mutatePlan { CoreDietPlan.save(context, next) }
            },
        )
    }

    if (endPlanConfirmOpen) {
        GooseConfirmDialog(
            onDismissRequest = { endPlanConfirmOpen = false },
            title = { Text("End diet plan", style = GooseType.CardTitle) },
            text = { Text("Removes active daily calorie targets. Logged meals and weigh-ins stay intact.", style = GooseType.Body) },
            confirmButton = {
                GooseTextDoor("End plan", onClick = {
                    endPlanConfirmOpen = false
                    mutatePlan { CoreDietPlan.save(context, null); true }
                })
            },
            dismissButton = { GooseTextDoor("Cancel", onClick = { endPlanConfirmOpen = false }) },
        )
    }
}
