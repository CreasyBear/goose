package com.noop.ui.nutrition

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.pk.PkBodyContext
import com.noop.core.CoreBody
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.AppViewModel
import com.noop.ui.today.GooseDayChartMath
import com.noop.ui.GooseSnapshotKeys
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.today.GooseUnifiedDayProfileMath
import com.noop.ui.today.PreparedUnifiedDayProfile
import com.noop.ui.goose.TimedDatum
import com.noop.ui.canCacheBiohackLoad
import com.noop.ui.strain.holdMountedSnapshot
import com.noop.ui.rememberGooseSnapshotKeyInputs
import com.noop.ui.snapshotProfileVariant
import com.noop.ui.logicalDayNow
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class FoodCaptureLaunchRequest(
    val mealSlot: String? = null,
    val atEpochSec: Long? = null,
    val initialSubView: FoodCaptureSubView = FoodCaptureSubView.Main,
    val initialVoiceStart: Boolean = false,
) {
    companion object {
        val Saver: Saver<FoodCaptureLaunchRequest?, String> = Saver(
            save = { req ->
                if (req == null) "" else JSONObject().apply {
                    req.mealSlot?.let { put("mealSlot", it) }
                    req.atEpochSec?.let { put("atSec", it) }
                    if (req.initialSubView != FoodCaptureSubView.Main) put("subView", req.initialSubView.name)
                    if (req.initialVoiceStart) put("voiceStart", true)
                }.toString()
            },
            restore = { raw ->
                if (raw.isBlank()) null else try {
                    val o = JSONObject(raw)
                    FoodCaptureLaunchRequest(
                        mealSlot = o.optString("mealSlot", "").ifEmpty { null },
                        atEpochSec = if (o.has("atSec")) o.optLong("atSec") else null,
                        initialSubView = FoodCaptureSubView.entries.firstOrNull { it.name == o.optString("subView") }
                            ?: FoodCaptureSubView.Main,
                        initialVoiceStart = o.optBoolean("voiceStart", false),
                    )
                } catch (_: Exception) { null }
            },
        )
    }
}

internal object FoodEnergyOverlayPersistence {
    fun encodeEntryJson(entry: CoreFood.Entry): JSONObject = JSONObject().apply {
        put("id", entry.id)
        put("loggedAt", entry.loggedAt)
        put("day", entry.day)
        entry.meal?.let { put("meal", it) }
        entry.foodId?.let { put("foodId", it) }
        put("name", entry.name)
        entry.brand?.let { put("brand", it) }
        entry.grams?.let { put("grams", it) }
        entry.portionLabel?.let { put("portionLabel", it) }
        put("totals", JSONObject(entry.totals))
        entry.per100g?.let { put("per100g", JSONObject(it)) }
        put("origin", entry.origin)
        entry.healthId?.let { put("healthId", it) }
    }

    fun decodeEntryJson(o: JSONObject): CoreFood.Entry {
        fun readNumMap(obj: JSONObject?): Map<String, Double> = buildMap {
            if (obj != null) {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optDouble(k)
                    if (v.isFinite()) put(k, v)
                }
            }
        }
        return CoreFood.Entry(
            id = o.getString("id"),
            loggedAt = o.getLong("loggedAt"),
            day = o.getString("day"),
            meal = o.optString("meal", "").ifEmpty { null },
            foodId = o.optString("foodId", "").ifEmpty { null },
            name = o.getString("name"),
            brand = o.optString("brand", "").ifEmpty { null },
            grams = if (o.has("grams")) o.optDouble("grams").takeIf { it.isFinite() } else null,
            portionLabel = o.optString("portionLabel", "").ifEmpty { null },
            totals = readNumMap(o.optJSONObject("totals")),
            per100g = o.optJSONObject("per100g")?.let(::readNumMap),
            origin = o.optString("origin", "search"),
            healthId = o.optString("healthId", "").ifEmpty { null },
        )
    }

    val EntrySaver: Saver<CoreFood.Entry?, String> = Saver(
        save = { entry -> entry?.let { encodeEntryJson(it).toString() }.orEmpty() },
        restore = { raw -> if (raw.isBlank()) null else try { decodeEntryJson(JSONObject(raw)) } catch (_: Exception) { null } },
    )

    val MealSaver: Saver<CoreFood.Meal?, String> = Saver(
        save = { meal ->
            if (meal == null) "" else JSONObject().apply {
                put("kind", meal.kind)
                put("start", meal.start)
                put("totals", JSONObject(meal.totals))
                meal.motif?.let { put("motif", it) }
                put("entries", JSONArray().apply { meal.entries.forEach { put(encodeEntryJson(it)) } })
            }.toString()
        },
        restore = { raw ->
            if (raw.isBlank()) null else try {
                val o = JSONObject(raw)
                val arr = o.optJSONArray("entries")
                val entries = buildList {
                    if (arr != null) for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { add(decodeEntryJson(it)) }
                }
                val totalsObj = o.optJSONObject("totals")
                val totals = buildMap {
                    if (totalsObj != null) {
                        val keys = totalsObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = totalsObj.optDouble(k)
                            if (v.isFinite()) put(k, v)
                        }
                    }
                }
                CoreFood.Meal(o.getString("kind"), o.getLong("start"), entries, totals, o.optString("motif", "").ifEmpty { null })
            } catch (_: Exception) { null }
        },
    )
}

internal object OptimisticFoodSwipeTracker {
    fun markSwipingOut(current: Set<String>, entryId: String): Set<String> = current + entryId
    fun reconcileWithLoadedEntries(swipingOutIds: Set<String>, loadedEntryIds: Set<String>): Set<String> = swipingOutIds.intersect(loadedEntryIds)
    fun restoreAfterFailure(swipingOutIds: Set<String>, entryId: String): Set<String> = swipingOutIds - entryId
}

internal data class FoodEnergySnapshot(
    val dayKey: String,
    val todayKey: String,
    val foodDay: CoreFood.Day?,
    val summary: NutritionDaySummary,
    val week: CoreFood.Week?,
    val goals: CoreFood.Goals?,
    val dietPlanDay: CoreDietPlan.PlanDay?,
    val dayComplete: Boolean,
    val sentence: List<CoreFood.SentencePoint>,
    val energyDetail: CoreEnergyDetail.Detail?,
    val energyPlan: CoreEnergyPlan.Plan?,
    val bodySnapshot: CoreBody.Snapshot?,
    val unifiedDayProfile: PreparedUnifiedDayProfile?,
    val targetKcal: Double?,
    val targetProteinG: Double?,
    val targetCarbsG: Double?,
    val targetFatG: Double?,
    val mgBurnKcal: Double?,
    val latestWeightKg: Double?,
    val profileSex: String = "male",
    val loadedCoreRevision: Long = -1L,
    val aheiScore: CoreFood.Score? = null,
    val resolvedPlan: CoreDietPlan.Resolved? = null,
    val dayEnergy: CanonicalDayEnergy? = null,
    val repeatableMeal: CoreFood.Meal? = null,
)

internal fun FoodEnergySnapshot.canonicalEnergy(): CanonicalDayEnergy =
    dayEnergy ?: resolveCanonicalDayEnergy(
        dayKey = dayKey,
        todayKey = todayKey,
        summary = summary,
        energyDetail = energyDetail,
        energyPlan = energyPlan,
        dietPlanDay = dietPlanDay,
        goals = goals,
        resolvedPlan = resolvedPlan,
        explicitTargetKcal = targetKcal,
        explicitTargetProteinG = targetProteinG,
        explicitTargetCarbsG = targetCarbsG,
        explicitTargetFatG = targetFatG,
        explicitBurnKcal = mgBurnKcal,
    )

internal fun findRepeatableMeal(
    priorMeals: List<CoreFood.Meal>,
    currentDayMeals: List<CoreFood.Meal>,
): CoreFood.Meal? =
    priorMeals.filter { it.entries.isNotEmpty() }.maxByOrNull { it.start }
        ?: currentDayMeals.filter { it.entries.isNotEmpty() }.maxByOrNull { it.start }

internal fun shouldLoadUnifiedEnergyProfile(
    segment: FoodEnergySegment,
    activeDayKey: String,
    coreRevision: Long,
    snapshotDayKey: String?,
    snapshotCoreRevision: Long?,
    hasUnifiedDayProfile: Boolean,
): Boolean =
    segment == FoodEnergySegment.ENERGY &&
        snapshotDayKey == activeDayKey &&
        snapshotCoreRevision == coreRevision &&
        !hasUnifiedDayProfile

internal fun measuredDayBurnKcal(
    detail: CoreEnergyDetail.Detail?,
    plan: CoreEnergyPlan.Plan?,
    dayKey: String,
    fallbackBurn: CoreEnergyDetail.DailyBurn? = null,
): Double? = (detail?.selected?.takeIf { it.day == dayKey }?.total ?: plan?.burnedByDay?.get(dayKey) ?: fallbackBurn?.total)
    ?.takeIf { it.isFinite() && it > 0.0 }

@Composable
internal fun rememberFoodEnergySnapshot(
    viewModel: AppViewModel,
    dayKey: String,
    segment: FoodEnergySegment,
    zone: ZoneId,
): State<FoodEnergySnapshot?> {
    val context = LocalContext.current
    val inputs = rememberGooseSnapshotKeyInputs(viewModel).copy(zoneId = zone.id)
    val today = logicalDayNow(zone)
    val date = DayKey.parseOrNull(dayKey) ?: today
    val unified = segment == FoodEnergySegment.ENERGY
    val prefs = NoopPrefs.of(context)
    val variant = listOf("food.goal.kcal", "food.goal.proteinPercent", "food.goal.carbsPercent", "food.goal.fatPercent")
        .joinToString("|") { if (prefs.contains(it)) prefs.getFloat(it, 0f).toString() else "" } +
        "|${DayKey.today(zone)}|${CoreEnergyPlan.activity(context)}|${CoreEnergyPlan.targetKgPerWeek(context)}" +
        "|${CoreDietPlan.load(context).hashCode()}|${ProfileStore.from(context).snapshotProfileVariant()}"
    fun keyFor(seg: FoodEnergySegment) = GooseSnapshotKeys.food(
        inputs, date.toEpochDay(), today.toEpochDay(), seg.name, seg == FoodEnergySegment.ENERGY, variant,
    )
    val key = keyFor(segment)
    val cache = viewModel.gooseSnapshots
    val otherKey = keyFor(if (unified) FoodEnergySegment.LOG else FoodEnergySegment.ENERGY)
    val snapshot = remember(cache, dayKey, zone, key.readerScope) {
        mutableStateOf(
            cache.peek<FoodEnergySnapshot>(key)?.value
                ?: cache.peek<FoodEnergySnapshot>(otherKey)?.value?.copy(unifiedDayProfile = null),
        )
    }
    LaunchedEffect(key) {
        val hit = cache.peek<FoodEnergySnapshot>(key)
        if (hit?.fresh == true) {
            snapshot.value = hit.value
            return@LaunchedEffect
        }
        val loaded = cache.peek<FoodEnergySnapshot>(otherKey)?.takeIf { it.fresh }?.value?.copy(unifiedDayProfile = null)
            ?: withContext(Dispatchers.IO) { loadFoodEnergySnapshot(context, dayKey, zone, inputs.coreRevision) }
        snapshot.value = loaded
        if (!shouldLoadUnifiedEnergyProfile(segment, dayKey, inputs.coreRevision, loaded.dayKey, loaded.loadedCoreRevision, loaded.unifiedDayProfile != null)) {
            cache.put(key, loaded, loaded.approxBytes())
            return@LaunchedEffect
        }
        val startGeneration = BiohackMutationSignal.generation.value
        val profile = withContext(Dispatchers.IO) {
            loadUnifiedBurnDayProfile(
                context = context,
                dayKey = dayKey,
                meals = loaded.foodDay?.meals.orEmpty(),
                burnPoints = loaded.energyDetail?.points.orEmpty(),
                zone = zone,
                bodyContextOverride = PkBodyContext(weightKg = loaded.latestWeightKg ?: 75.0, sex = loaded.profileSex),
            )
        } ?: return@LaunchedEffect
        val enriched = loaded.copy(unifiedDayProfile = profile)
        if (key.canCacheBiohackLoad(startGeneration)) {
            cache.put(key, enriched, enriched.approxBytes())
        }
        snapshot.value = enriched
    }
    val held = remember(dayKey, zone) { arrayOfNulls<FoodEnergySnapshot>(1) }
    val shown = holdMountedSnapshot(snapshot.value, held[0])
    SideEffect { held[0] = shown }
    return rememberUpdatedState(shown)
}

private fun FoodEnergySnapshot.approxBytes(): Long = 48_000L +
    256L * foodDay?.meals.orEmpty().sumOf { it.entries.size } +
    96L * (energyDetail?.points?.size ?: 0)

internal fun loadFoodGoalsForScreen(context: Context, energyPlan: CoreEnergyPlan.Plan?): CoreFood.Goals? {
    val prefs = NoopPrefs.of(context)
    fun pct(key: String): Double? = if (prefs.contains(key)) prefs.getFloat(key, 0f).toDouble() else null
    val fixedKcal = prefs.getFloat("food.goal.kcal", 0f).toDouble().takeIf { it > 0.0 }
    return CoreFood.goals(
        measured = energyPlan?.measuredMeanKcal,
        allDays = energyPlan?.allDaysMeanKcal,
        formula = energyPlan?.formulaTdeeKcal,
        delta = energyPlan?.dailyDeltaKcal,
        fixedKcal = fixedKcal,
        protein = pct("food.goal.proteinPercent"),
        carbs = pct("food.goal.carbsPercent"),
        fat = pct("food.goal.fatPercent"),
    )
}

internal suspend fun loadFoodEnergySnapshot(
    context: Context,
    dayKey: String,
    zone: ZoneId,
    loadedCoreRevision: Long = -1L,
): FoodEnergySnapshot {
    CoreRead.open(context)
    runCatchingCancellable { CoreFood.prepare() }
    val profile = runCatchingCancellable { ProfileStore.from(context) }.getOrNull()
    val sex = profile?.sex ?: "male"
    val age = profile?.age ?: 30
    val weightKg = profile?.weightKg ?: 75.0
    val heightCm = profile?.heightCm ?: 178.0

    val dismissed = runCatchingCancellable { dismissedTrainingWorkouts(context) }.getOrDefault(emptyList())
    val energyPlan = runCatchingCancellable { CoreEnergyPlan.plan(context, dismissed) }.getOrNull()
    val energyDetail = runCatchingCancellable { CoreEnergyDetail.read(context, dayKey, EnergyComparisonMode.SEVEN_DAY.wire, dismissed) }.getOrNull()
    // The civil today the core itself used, so a read that straddles midnight never pairs one day's figures with another's.
    val todayKey = energyDetail?.today?.takeIf { it.isNotBlank() } ?: energyPlan?.today?.takeIf { it.isNotBlank() } ?: DayKey.today(zone)
    val foodDay = runCatchingCancellable { CoreFood.day(dayKey) }.getOrNull()
    val summary = extractNutritionDaySummary(foodDay, dayKey, zone)
    val goals = runCatchingCancellable { loadFoodGoalsForScreen(context, energyPlan) }.getOrNull()
    val dietPlan = runCatchingCancellable { CoreDietPlan.load(context) }.getOrNull()
    val burnForPlan = energyPlan?.measuredMeanKcal ?: energyPlan?.allDaysMeanKcal ?: energyPlan?.formulaTdeeKcal
    val person = CoreDietPlan.Person(weightKg, heightCm, age, sex)
    val resolvedPlan = dietPlan?.let { p ->
        runCatchingCancellable {
            CoreDietPlan.resolve(p, person, burnForPlan, energyPlan?.observedKcalPerKg, dayKey)
        }.getOrNull()
    }
    val dietPlanDay = dietPlan?.let { p ->
        runCatchingCancellable {
            CoreDietPlan.day(p, person, burnForPlan, energyPlan?.observedKcalPerKg, energyPlan?.burnedByDay.orEmpty(), dayKey, dismissed)
        }.getOrNull()
    }
    val dayComplete = runCatchingCancellable { CoreDietPlan.isDayComplete(dayKey) }.getOrDefault(dietPlanDay?.dayComplete ?: false)
    val week = runCatchingCancellable { CoreFood.week(day = dayKey, today = todayKey, withScore = true, sex = sex) }.getOrNull()

    val bodySnapshot = runCatchingCancellable { CoreBody.snapshot(context, days = 90, comparisonDays = 42) }.getOrNull()
    val oldDayBurn = if (energyDetail?.selected == null) runCatchingCancellable { CoreEnergyDetail.burns(context, dayKey, dayKey, dismissed).firstOrNull() }.getOrNull() else null
    val dayEnergy = resolveCanonicalDayEnergy(
        dayKey = dayKey,
        todayKey = todayKey,
        summary = summary,
        energyDetail = energyDetail,
        energyPlan = energyPlan,
        dietPlanDay = dietPlanDay,
        goals = goals,
        resolvedPlan = resolvedPlan,
        fallbackBurn = oldDayBurn,
    )

    val showEveningSentence = dayKey != todayKey || LocalTime.now(zone).hour >= 18
    val sentence = if (showEveningSentence && summary.hasLoggedMeals) {
        runCatchingCancellable { CoreFood.sentence(dayKey, dayEnergy.targetProteinG, sex, age, weightKg, heightCm, dayEnergy.targetKcal) }.getOrDefault(emptyList())
    } else emptyList()

    val activeDate = DayKey.parseOrNull(dayKey)
    val priorMeals = if (activeDate != null) {
        (1L..14L).asSequence()
            .mapNotNull { offset ->
                runCatchingCancellable { CoreFood.day(DayKey.format(activeDate.minusDays(offset))) }.getOrNull()
                    ?.meals?.filter { it.entries.isNotEmpty() }
                    ?.takeIf { it.isNotEmpty() }
            }
            .firstOrNull()
            .orEmpty()
    } else {
        emptyList()
    }
    val repeatableMeal = findRepeatableMeal(priorMeals, foodDay?.meals.orEmpty())

    val latestWeightKg = bodySnapshot?.weighIns?.maxByOrNull { it.takenAt ?: DayKey.parseEpochMsOrNull(it.day) ?: 0L }?.value?.takeIf { it.isFinite() && it > 0.0 }
        ?: bodySnapshot?.weight?.lastOrNull()?.value?.takeIf { it.isFinite() && it > 0.0 }
        ?: weightKg

    return FoodEnergySnapshot(
        dayKey = dayKey, todayKey = todayKey, foodDay = foodDay, summary = summary, week = week, goals = goals,
        dietPlanDay = dietPlanDay, dayComplete = dayComplete, sentence = sentence, energyDetail = energyDetail,
        energyPlan = energyPlan, bodySnapshot = bodySnapshot, unifiedDayProfile = null,
        targetKcal = dayEnergy.targetKcal, targetProteinG = dayEnergy.targetProteinG,
        targetCarbsG = dayEnergy.targetCarbsG, targetFatG = dayEnergy.targetFatG,
        mgBurnKcal = dayEnergy.burnKcal, latestWeightKg = latestWeightKg, profileSex = sex,
        loadedCoreRevision = loadedCoreRevision, aheiScore = week?.score, resolvedPlan = resolvedPlan,
        dayEnergy = dayEnergy, repeatableMeal = repeatableMeal,
    )
}

internal suspend fun loadUnifiedBurnDayProfile(
    context: Context,
    dayKey: String,
    meals: List<CoreFood.Meal>,
    burnPoints: List<CoreEnergyDetail.Point>,
    zone: ZoneId,
    bodyContextOverride: PkBodyContext? = null,
): PreparedUnifiedDayProfile? {
    val date = DayKey.parseOrNull(dayKey) ?: return null
    val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(date, zone)
    val hrSamples = runCatchingCancellable { CoreRead.heartRate(dayStart, dayEnd).map { TimedDatum(it.ts, it.bpm) } }.getOrDefault(emptyList())
    if (hrSamples.isEmpty() && burnPoints.isEmpty() && meals.isEmpty()) return null
    val mainNight = runCatchingCancellable { CoreRead.nights(date.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond(), dayEnd).maxByOrNull { it.endTs - it.startTs } }.getOrNull()
    val eveningNight = runCatchingCancellable { CoreRead.nights(date.atTime(18, 0).atZone(zone).toEpochSecond(), date.plusDays(1).atTime(12, 0).atZone(zone).toEpochSecond()).maxByOrNull { it.endTs - it.startTs } }.getOrNull()
    val naps = runCatchingCancellable { CoreRead.naps(dayStart, dayEnd) }.getOrDefault(emptyList())
    val pk24h = runCatchingCancellable { PkSnapshotLoader.create(context).load24hSnapshot(day = date, zone = zone, bodyContextOverride = bodyContextOverride) }.getOrNull()
    val dayChart = GooseDayChartMath.prepareDayChart(date, zone, hrSamples, "5 min mean", emptyList(), "hourly", null, null, mainNight, naps, emptyList())
    return GooseUnifiedDayProfileMath.prepare(dayChart, pk24h, meals, burnPoints, mainNight, eveningNight?.startTs, zone)
}
