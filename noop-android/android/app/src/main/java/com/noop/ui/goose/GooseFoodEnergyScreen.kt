package com.noop.ui.goose

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkFoodSyncEngine
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.pk.PkBodyContext
import com.noop.core.CoreBody
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.ui.AppViewModel
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.ingest.FoodHealthConnect
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.dismissedTrainingWorkouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val MEAL_CLOCK_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

internal data class FoodCaptureLaunchRequest(
    val mealSlot: String? = null,
    val atEpochSec: Long? = null,
) {
    companion object {
        val Saver: Saver<FoodCaptureLaunchRequest?, String> = Saver(
            save = { req ->
                if (req == null) {
                    ""
                } else {
                    JSONObject().apply {
                        req.mealSlot?.let { put("mealSlot", it) }
                        req.atEpochSec?.let { put("atEpochSec", it) }
                    }.toString()
                }
            },
            restore = { raw ->
                if (raw.isBlank()) {
                    null
                } else {
                    try {
                        val o = JSONObject(raw)
                        FoodCaptureLaunchRequest(
                            mealSlot = o.optString("mealSlot", "").ifEmpty { null },
                            atEpochSec = if (o.has("atEpochSec")) o.optLong("atEpochSec") else null,
                        )
                    } catch (_: Exception) {
                        null
                    }
                }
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
        restore = { raw ->
            if (raw.isBlank()) null else try { decodeEntryJson(JSONObject(raw)) } catch (_: Exception) { null }
        },
    )

    val MealSaver: Saver<CoreFood.Meal?, String> = Saver(
        save = { meal ->
            if (meal == null) {
                ""
            } else {
                JSONObject().apply {
                    put("kind", meal.kind)
                    put("start", meal.start)
                    put("totals", JSONObject(meal.totals))
                    meal.motif?.let { put("motif", it) }
                    put("entries", JSONArray().apply { meal.entries.forEach { put(encodeEntryJson(it)) } })
                }.toString()
            }
        },
        restore = { raw ->
            if (raw.isBlank()) {
                null
            } else {
                try {
                    val o = JSONObject(raw)
                    val arr = o.optJSONArray("entries")
                    val entries = buildList {
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                arr.optJSONObject(i)?.let { add(decodeEntryJson(it)) }
                            }
                        }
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
                    CoreFood.Meal(
                        kind = o.getString("kind"),
                        start = o.getLong("start"),
                        entries = entries,
                        totals = totals,
                        motif = o.optString("motif", "").ifEmpty { null },
                    )
                } catch (_: Exception) {
                    null
                }
            }
        },
    )
}

internal object OptimisticFoodSwipeTracker {
    fun markSwipingOut(current: Set<String>, entryId: String): Set<String> = current + entryId

    fun reconcileWithLoadedEntries(swipingOutIds: Set<String>, loadedEntryIds: Set<String>): Set<String> =
        swipingOutIds.intersect(loadedEntryIds)

    fun restoreAfterFailure(swipingOutIds: Set<String>, entryId: String): Set<String> =
        swipingOutIds - entryId
}

private val ACTIVITY_LEVELS = listOf(
    "sedentary" to "Sedentary",
    "light" to "Light",
    "moderate" to "Moderate",
    "high" to "High",
    "veryHigh" to "Very High",
)

private data class FoodEnergySnapshot(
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
)

/**
 * Pure gate deciding whether the lazy `ENERGY`-tab 24h unified burn/PK profile loader should run.
 * Requiring `snapshotCoreRevision == coreRevision` prevents same-day `coreRevision` bumps from
 * racing against an in-flight `loadFoodEnergySnapshot` and leaving `unifiedDayProfile == null`.
 */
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

/**
 * Native Layer B Editorial Dawn `Food & Energy` instrument (`#090A0B` matte obsidian, `#F2EFE9` Bone,
 * `0.5dp` rules, `tnum` monospace).
 *
 * Delivers the complete `LOG` and `ENERGY` tabs backed 100% by `CoreFood`, `CoreEnergyDetail`,
 * `CoreEnergyPlan`, `CoreDietPlan`, `CoreBody`, `CoreSleepSessions`, `CoreRead`,
 * [computeNocturnalRhrNadirOffsetHours], and [GooseFoodCaptureSheet], plus an extensible `PLAN`
 * tab slot ready for Slice 3C.
 */
@Composable
fun GooseFoodEnergyScreen(
    viewModel: AppViewModel,
    selectedDate: LocalDate = LocalDate.now(),
    initialSegment: FoodEnergySegment = FoodEnergySegment.LOG,
    onBack: () -> Unit,
    onSegmentChanged: ((FoodEnergySegment) -> Unit)? = null,
    planTabContent: (@Composable (dayKey: String, onMutated: () -> Unit) -> Unit)? = null,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var activeDayKey by rememberSaveable(selectedDate) { mutableStateOf(DayKey.format(selectedDate)) }
    var segment by rememberSaveable(initialSegment) { mutableStateOf(initialSegment) }
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val snapshot by rememberFoodEnergySnapshot(viewModel, activeDayKey, segment, zone)
    val loading = snapshot == null

    var captureRequest by rememberSaveable(stateSaver = FoodCaptureLaunchRequest.Saver) {
        mutableStateOf<FoodCaptureLaunchRequest?>(null)
    }
    var editingEntry by rememberSaveable(stateSaver = FoodEnergyOverlayPersistence.EntrySaver) {
        mutableStateOf<CoreFood.Entry?>(null)
    }
    var recipeSourceMeal by rememberSaveable(stateSaver = FoodEnergyOverlayPersistence.MealSaver) {
        mutableStateOf<CoreFood.Meal?>(null)
    }
    var weighInOpen by rememberSaveable { mutableStateOf(false) }
    var foodSettingsOpen by rememberSaveable { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var pendingUndoReceipt by remember(activeDayKey) { mutableStateOf<UndoableCommitReceipt?>(null) }

    val activeDate = remember(activeDayKey) { DayKey.parseOrNull(activeDayKey) ?: selectedDate }

    fun mutateAsync(
        noticeOnSuccess: String? = null,
        block: suspend () -> Boolean,
    ) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                CoreRead.open(context)
                runCatchingCancellable { block() }.getOrDefault(false)
            }
            if (ok) {
                CoreReaderState.noteDataChanged()
                if (noticeOnSuccess != null) statusNotice = noticeOnSuccess
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            GooseSubpageHeader(
                title = "Food & Energy",
                subtitle = activeDayKey,
                onBack = onBack,
                instrumentMode = true,
                trailing = {
                    IconButton(onClick = { foodSettingsOpen = true }) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = "Food Settings",
                            tint = tokens.contentSecondary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                },
            )
            GooseUnderlineTabs(
                items = FoodEnergySegment.entries.map { it to it.label },
                selected = segment,
                onSelect = { next ->
                    segment = next
                    onSegmentChanged?.invoke(next)
                },
                backgroundColor = tokens.surfaceInstrument,
            )

            val snap = snapshot
            if (snap == null && loading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    contentAlignment = Alignment.TopStart,
                ) {
                    GooseStatusStrip(
                        title = "Loading food & energy telemetry",
                        detail = activeDayKey,
                        dotColor = tokens.contentTertiary,
                    )
                }
            } else if (snap != null) {
                val notice = statusNotice
                if (!notice.isNullOrBlank()) {
                    Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        GooseStatusStrip(
                            title = notice,
                            dotColor = tokens.signalRecoveryHigh,
                            actionLabel = "DISMISS",
                            onAction = { statusNotice = null },
                        )
                    }
                }
                FoodEnergySegmentHost(
                    segment = segment,
                    snap = snap,
                    activeDayKey = activeDayKey,
                    coreRevision = coreRevision,
                    zone = zone,
                    context = context,
                    planTabContent = planTabContent,
                    pendingUndoReceipt = resolveActiveDayUndoReceipt(pendingUndoReceipt, activeDayKey),
                    onEmitUndoReceipt = { receipt ->
                        statusNotice = null
                        if (receipt.dayKey == activeDayKey) {
                            pendingUndoReceipt = receipt
                        }
                        CoreReaderState.noteDataChanged()
                    },
                    onClearUndoReceipt = { pendingUndoReceipt = null },
                    onSelectDay = { nextDay ->
                        if (nextDay != activeDayKey) {
                            activeDayKey = nextDay
                            statusNotice = null
                            pendingUndoReceipt = null
                        }
                    },
                    onEditEntry = { editingEntry = it },
                    onSaveMealAsRecipe = { recipeSourceMeal = it },
                    onOpenCapture = { slot, epochSec ->
                        captureRequest = FoodCaptureLaunchRequest(mealSlot = slot, atEpochSec = epochSec)
                    },
                    onOpenWeighIn = { weighInOpen = true },
                    onOpenFoodSettings = { foodSettingsOpen = true },
                    onMutateAsync = ::mutateAsync,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }

        val activeCapture = captureRequest
        if (activeCapture != null) {
            GooseFoodCaptureSheet(
                selectedDate = activeDate,
                onDismiss = { captureRequest = null },
                onLogged = { captureRequest = null },
                zone = zone,
                initialMealSlot = activeCapture.mealSlot,
                initialAtEpochSec = activeCapture.atEpochSec,
                onCommittedReceipt = { receipt ->
                    statusNotice = null
                    if (receipt.dayKey == activeDayKey) {
                        pendingUndoReceipt = receipt
                    }
                },
            )
        }
    }

    FoodEnergyModalOverlays(
        context = context,
        zone = zone,
        editingEntry = editingEntry,
        recipeSourceMeal = recipeSourceMeal,
        weighInOpen = weighInOpen,
        latestWeightKg = snapshot?.latestWeightKg ?: 75.0,
        foodSettingsOpen = foodSettingsOpen,
        onDismissEdit = { editingEntry = null },
        onDismissRecipe = { recipeSourceMeal = null },
        onDismissWeighIn = { weighInOpen = false },
        onDismissSettings = { foodSettingsOpen = false },
        onEmitUndoReceipt = { receipt ->
            statusNotice = null
            if (receipt.dayKey == activeDayKey) {
                pendingUndoReceipt = receipt
            }
            CoreReaderState.noteDataChanged()
        },
        onMutateAsync = ::mutateAsync,
    )
}

@Composable
private fun FoodEnergySegmentHost(
    segment: FoodEnergySegment,
    snap: FoodEnergySnapshot,
    activeDayKey: String,
    coreRevision: Long,
    zone: ZoneId,
    context: android.content.Context,
    planTabContent: (@Composable (dayKey: String, onMutated: () -> Unit) -> Unit)?,
    pendingUndoReceipt: UndoableCommitReceipt?,
    onEmitUndoReceipt: (UndoableCommitReceipt) -> Unit,
    onClearUndoReceipt: () -> Unit,
    onSelectDay: (String) -> Unit,
    onEditEntry: (CoreFood.Entry) -> Unit,
    onSaveMealAsRecipe: (CoreFood.Meal) -> Unit,
    onOpenCapture: (mealSlot: String?, atEpochSec: Long?) -> Unit,
    onOpenWeighIn: () -> Unit,
    onOpenFoodSettings: () -> Unit,
    onMutateAsync: (String?, suspend () -> Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    var swipingOutIds by remember(activeDayKey) { mutableStateOf<Set<String>>(emptySet()) }
    var failedSwipeResetNonceById by remember(activeDayKey) { mutableStateOf<Map<String, Int>>(emptyMap()) }

    LaunchedEffect(snap) {
        val loadedIds = snap.foodDay?.meals?.flatMap { meal -> meal.entries.map { it.id } }.orEmpty().toSet()
        swipingOutIds = OptimisticFoodSwipeTracker.reconcileWithLoadedEntries(swipingOutIds, loadedIds)
    }

    when (segment) {
        FoodEnergySegment.LOG -> {
            Box(modifier = modifier) {
                FoodLogTabContent(
                    snap = snap,
                    zone = zone,
                    swipingOutIds = swipingOutIds,
                    failedSwipeResetNonceById = failedSwipeResetNonceById,
                    onSelectDay = onSelectDay,
                    onEditEntry = onEditEntry,
                    onAddIntoMeal = { meal ->
                        val slot = meal.kind.lowercase(Locale.US).takeIf {
                            it in setOf("breakfast", "lunch", "dinner", "snack")
                        }
                        onOpenCapture(slot, meal.start.takeIf { it > 0L })
                    },
                    onSwipeDeleteEntry = { entry ->
                        swipingOutIds = OptimisticFoodSwipeTracker.markSwipingOut(swipingOutIds, entry.id)
                        scope.launch {
                            val receipt = withContext(Dispatchers.IO) {
                                runCatchingCancellable {
                                    CoreRead.open(context)
                                    IntakeCommitExecutor.commitDeleteFoodEntries(
                                        entriesToDelete = listOf(entry),
                                        dayKey = activeDayKey,
                                        biohackStore = BiohackStoreProvider.get(context),
                                        foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                                        zone = zone,
                                    )
                                }.getOrNull()
                            }
                            if (receipt != null) {
                                onEmitUndoReceipt(receipt)
                            } else {
                                swipingOutIds = OptimisticFoodSwipeTracker.restoreAfterFailure(swipingOutIds, entry.id)
                                val nextNonce = (failedSwipeResetNonceById[entry.id] ?: 0) + 1
                                failedSwipeResetNonceById = failedSwipeResetNonceById + (entry.id to nextNonce)
                            }
                        }
                    },
                    onCopyMealToDay = { meal, targetDay, label ->
                        val ids = meal.entries.map { it.id }
                        if (ids.isNotEmpty()) {
                            onMutateAsync("Copied to $label") {
                                val copied = CoreFood.copy(ids, listOf(targetDay))
                                if (copied.isNotEmpty()) {
                                    FoodHealthConnect.wrote(context, copied)
                                    val targetEntries = CoreFood.day(targetDay)?.meals?.flatMap { it.entries }.orEmpty()
                                    PkFoodSyncEngine.reconcileDay(
                                        dayKey = targetDay,
                                        entries = targetEntries,
                                        store = BiohackStoreProvider.get(context),
                                        zone = zone,
                                    )
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                    },
                    onSaveMealAsRecipe = onSaveMealAsRecipe,
                    onDeleteMeal = { meal ->
                        if (meal.entries.isNotEmpty()) {
                            scope.launch {
                                val receipt = withContext(Dispatchers.IO) {
                                    runCatchingCancellable {
                                        CoreRead.open(context)
                                        IntakeCommitExecutor.commitDeleteFoodEntries(
                                            entriesToDelete = meal.entries,
                                            dayKey = activeDayKey,
                                            biohackStore = BiohackStoreProvider.get(context),
                                            foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                                            zone = zone,
                                            summaryLabel = "Removed ${formatMealKindLabel(meal.kind).lowercase(Locale.US)}",
                                        )
                                    }.getOrNull()
                                }
                                if (receipt != null) onEmitUndoReceipt(receipt)
                            }
                        }
                    },
                    onToggleDayComplete = { nextComplete ->
                        onMutateAsync(null) {
                            CoreDietPlan.setDayComplete(activeDayKey, nextComplete)
                            true
                        }
                    },
                    onOpenCapture = { onOpenCapture(null, null) },
                )
                FoodLogBottomActionAndUndoDock(
                    pendingUndoReceipt = pendingUndoReceipt,
                    onClearReceipt = onClearUndoReceipt,
                    onOpenCapture = { onOpenCapture(null, null) },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }

        FoodEnergySegment.ENERGY -> {
            EnergyTabContent(
                snap = snap,
                coreRevision = coreRevision,
                zone = zone,
                onSelectDay = onSelectDay,
                onOpenWeighIn = onOpenWeighIn,
                onSelectFormula = { formula ->
                    onMutateAsync("Basal formula updated") {
                        CoreEnergyPlan.switchFormula(context, formula)
                    }
                },
                onSelectActivity = { level ->
                    onMutateAsync("Activity level updated") {
                        CoreEnergyPlan.setActivity(context, level)
                        true
                    }
                },
                modifier = modifier,
            )
        }

        FoodEnergySegment.PLAN -> {
            Box(modifier = modifier) {
                if (planTabContent != null) {
                    planTabContent(activeDayKey) {
                        CoreReaderState.noteDataChanged()
                    }
                } else {
                    GooseFoodPlanTab(
                        dayKey = activeDayKey,
                        onMutated = {
                            CoreReaderState.noteDataChanged()
                        },
                        onOpenFoodSettings = onOpenFoodSettings,
                        onOpenWeighIn = onOpenWeighIn,
                        onOpenLogMeal = { onOpenCapture(null, null) },
                        zone = zone,
                    )
                }
            }
        }
    }
}

@Composable
private fun FoodLogBottomActionAndUndoDock(
    pendingUndoReceipt: UndoableCommitReceipt?,
    onClearReceipt: () -> Unit,
    onOpenCapture: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    var undoing by remember(pendingUndoReceipt?.receiptId) { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
    ) {
        if (pendingUndoReceipt != null) {
            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                IntakeUndoSnackbar(
                    receipt = pendingUndoReceipt,
                    undoInFlight = undoing,
                    onUndo = {
                        if (undoing) return@IntakeUndoSnackbar
                        undoing = true
                        scope.launch {
                            val res = runCatchingCancellable { pendingUndoReceipt.undo() }.getOrNull()
                            if (res is IntakeUndoResult.Undone) {
                                CoreReaderState.noteDataChanged()
                            }
                            onClearReceipt()
                        }
                    },
                    onExpired = onClearReceipt,
                )
            }
        }
        GooseBottomEdgeScrim(surfaceColor = tokens.surfaceInstrument)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(tokens.surfaceInstrument)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            GoosePrimaryButton(
                text = "Log Meal",
                icon = Icons.Rounded.Add,
                onClick = onOpenCapture,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun FoodEnergyModalOverlays(
    context: Context,
    zone: ZoneId,
    editingEntry: CoreFood.Entry?,
    recipeSourceMeal: CoreFood.Meal?,
    weighInOpen: Boolean,
    latestWeightKg: Double,
    foodSettingsOpen: Boolean,
    onDismissEdit: () -> Unit,
    onDismissRecipe: () -> Unit,
    onDismissWeighIn: () -> Unit,
    onDismissSettings: () -> Unit,
    onEmitUndoReceipt: (UndoableCommitReceipt) -> Unit,
    onMutateAsync: (String?, suspend () -> Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    editingEntry?.let { entry ->
        GooseLoggedFoodEditor(
            entry = entry,
            zone = zone,
            onDismiss = onDismissEdit,
            onSave = { newGrams, newAtEpochSec, newMealSlot ->
                val changedMeal = newMealSlot != entry.meal
                onDismissEdit()
                scope.launch {
                    val receipt = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            CoreRead.open(context)
                            IntakeCommitExecutor.commitEditFoodEntry(
                                entry = entry,
                                newGrams = newGrams,
                                newAtEpochSec = newAtEpochSec,
                                newMealSlot = newMealSlot,
                                changeMeal = changedMeal,
                                biohackStore = BiohackStoreProvider.get(context),
                                foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                                zone = zone,
                            )
                        }.getOrNull()
                    }
                    if (receipt != null) onEmitUndoReceipt(receipt)
                }
            },
            onDuplicate = { grams, atEpochSec, mealSlot ->
                onDismissEdit()
                scope.launch {
                    val receipt = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            CoreRead.open(context)
                            val item = FoodPortionPresetResolver.reconstructItemFromEntryOrNull(entry)
                            val staged = if (item != null && grams != null && grams > 0.0) {
                                StagedIntakeItem.Food(
                                    key = "food:dup:${entry.id}",
                                    label = entry.name,
                                    item = item,
                                    grams = grams,
                                    portionLabel = entry.portionLabel,
                                    origin = entry.origin.ifBlank { "copy" },
                                )
                            } else {
                                StagedIntakeItem.Food(
                                    key = "food:dup_quick:${entry.id}",
                                    label = entry.name,
                                    origin = entry.origin.ifBlank { "quick" },
                                    quickKcal = (entry.totals["energy_kcal"] ?: 0.0).coerceAtLeast(1.0),
                                    quickProteinG = entry.totals["protein_g"],
                                    quickCarbsG = entry.totals["carbs_g"],
                                    quickFatG = entry.totals["fat_g"],
                                )
                            }
                            val targetDay = Instant.ofEpochSecond(atEpochSec).atZone(zone).toLocalDate().toString()
                            IntakeCommitExecutor.commit(
                                items = listOf(staged),
                                takenAtEpochSec = atEpochSec,
                                dayKey = targetDay,
                                mealSlot = mealSlot,
                                biohackStore = BiohackStoreProvider.get(context),
                                foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                                zone = zone,
                            )
                        }.getOrNull()
                    }
                    if (receipt != null) onEmitUndoReceipt(receipt)
                }
            },
            onDelete = {
                onDismissEdit()
                scope.launch {
                    val receipt = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            CoreRead.open(context)
                            IntakeCommitExecutor.commitDeleteFoodEntries(
                                entriesToDelete = listOf(entry),
                                dayKey = entry.day,
                                biohackStore = BiohackStoreProvider.get(context),
                                foodBackend = CoreFoodIntakeBackend(context.applicationContext),
                                zone = zone,
                            )
                        }.getOrNull()
                    }
                    if (receipt != null) onEmitUndoReceipt(receipt)
                }
            },
        )
    }

    recipeSourceMeal?.let { meal ->
        SaveMealRecipeDialog(
            meal = meal,
            onDismiss = onDismissRecipe,
            onSave = { recipeName, servings ->
                val ids = meal.entries.map { it.id }
                onDismissRecipe()
                if (ids.isNotEmpty()) {
                    onMutateAsync("Saved recipe $recipeName") {
                        CoreFood.makeRecipe(recipeName, ids, servings) != null
                    }
                }
            },
        )
    }

    if (weighInOpen) {
        QuickWeighInDialog(
            initialKg = latestWeightKg,
            onDismiss = onDismissWeighIn,
            onSave = { kg ->
                onDismissWeighIn()
                onMutateAsync(String.format(Locale.US, "Logged %.1f kg", kg)) {
                    CoreBody.logWeight(kg)
                }
            },
        )
    }

    if (foodSettingsOpen) {
        GooseFoodSettingsSheet(
            onDismiss = onDismissSettings,
            onMutated = {
                CoreReaderState.noteDataChanged()
            },
        )
    }
}

// =============================================================================
// OFF-MAIN DATA LOADER
// =============================================================================

@Composable
private fun rememberFoodEnergySnapshot(
    viewModel: AppViewModel,
    dayKey: String,
    segment: FoodEnergySegment,
    zone: ZoneId,
): androidx.compose.runtime.State<FoodEnergySnapshot?> {
    val context = LocalContext.current
    val inputs = rememberGooseSnapshotKeyInputs(viewModel).copy(zoneId = zone.id)
    val today = com.noop.ui.logicalDayNow(zone)
    val date = DayKey.parseOrNull(dayKey) ?: today
    val unified = segment == FoodEnergySegment.ENERGY
    val prefs = NoopPrefs.of(context)
    val variant = listOf("food.goal.kcal", "food.goal.proteinPercent", "food.goal.carbsPercent", "food.goal.fatPercent")
        .joinToString("|") { if (prefs.contains(it)) prefs.getFloat(it, 0f).toString() else "" } +
        "|${DayKey.today(zone)}|${CoreEnergyPlan.activity(context)}|${CoreEnergyPlan.targetKgPerWeek(context)}" +
        "|${CoreDietPlan.load(context).hashCode()}|${ProfileStore.from(context).snapshotProfileVariant()}"
    fun keyFor(segment: FoodEnergySegment) = GooseSnapshotKeys.food(
        inputs, date.toEpochDay(), today.toEpochDay(), segment.name, segment == FoodEnergySegment.ENERGY, variant,
    )
    val key = keyFor(segment)
    val cache = viewModel.gooseSnapshots
    val otherKey = keyFor(if (unified) FoodEnergySegment.LOG else FoodEnergySegment.ENERGY)
    val snapshot = remember(cache, dayKey, zone, key.readerScope) {
        mutableStateOf(cache.peek<FoodEnergySnapshot>(key)?.value
            ?: cache.peek<FoodEnergySnapshot>(otherKey)?.value?.copy(unifiedDayProfile = null))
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
        if (!shouldLoadUnifiedEnergyProfile(segment, dayKey, inputs.coreRevision, loaded.dayKey,
                loaded.loadedCoreRevision, loaded.unifiedDayProfile != null)
        ) {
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
    return snapshot
}

private fun FoodEnergySnapshot.approxBytes(): Long = 48_000L +
    256L * foodDay?.meals.orEmpty().sumOf { it.entries.size } +
    96L * (energyDetail?.points?.size ?: 0)

private suspend fun loadFoodEnergySnapshot(
    context: Context,
    dayKey: String,
    zone: ZoneId,
    loadedCoreRevision: Long = -1L,
): FoodEnergySnapshot {
    CoreRead.open(context)
    runCatchingCancellable { CoreFood.prepare() }

    val todayKey = DayKey.today(zone)
    val profile = runCatchingCancellable { ProfileStore.from(context) }.getOrNull()
    val sex = profile?.sex ?: "male"
    val age = profile?.age ?: 30
    val weightKg = profile?.weightKg ?: 75.0
    val heightCm = profile?.heightCm ?: 178.0

    val dismissed = runCatchingCancellable { dismissedTrainingWorkouts(context) }.getOrDefault(emptyList())
    val energyPlan = runCatchingCancellable { CoreEnergyPlan.plan(context, dismissed) }.getOrNull()
    val energyDetail = runCatchingCancellable {
        CoreEnergyDetail.read(context, dayKey, EnergyComparisonMode.SEVEN_DAY.wire, dismissed)
    }.getOrNull()
    val foodDay = runCatchingCancellable { CoreFood.day(dayKey) }.getOrNull()
    val summary = extractNutritionDaySummary(foodDay, dayKey, zone)
    val goals = runCatchingCancellable { loadFoodGoalsForScreen(context, energyPlan) }.getOrNull()

    val dietPlan = runCatchingCancellable { CoreDietPlan.load(context) }.getOrNull()
    val burnForPlan = energyPlan?.measuredMeanKcal
        ?: energyPlan?.allDaysMeanKcal
        ?: energyPlan?.formulaTdeeKcal
    val dietPlanDay = dietPlan?.let { p ->
        runCatchingCancellable {
            CoreDietPlan.day(
                plan = p,
                person = CoreDietPlan.Person(weightKg, heightCm, age, sex),
                burnKcal = burnForPlan,
                kcalPerKg = energyPlan?.observedKcalPerKg,
                burnedByDay = energyPlan?.burnedByDay.orEmpty(),
                day = dayKey,
                dismissedWorkouts = dismissed,
            )
        }.getOrNull()
    }

    val dayComplete = runCatchingCancellable { CoreDietPlan.isDayComplete(dayKey) }
        .getOrDefault(dietPlanDay?.dayComplete ?: false)

    val week = runCatchingCancellable {
        CoreFood.week(day = dayKey, today = todayKey, withScore = false, sex = sex)
    }.getOrNull()

    val targetKcal = dietPlanDay?.dayKcal?.takeIf { it.isFinite() && it > 0.0 }
        ?: goals?.kcal?.takeIf { it.isFinite() && it > 0.0 }
    val targetProteinG = dietPlanDay?.proteinG?.takeIf { it.isFinite() && it > 0.0 }
        ?: goals?.proteinG?.takeIf { it.isFinite() && it > 0.0 }
    val targetCarbsG = dietPlanDay?.carbsG?.takeIf { it.isFinite() && it > 0.0 }
        ?: goals?.carbsG?.takeIf { it.isFinite() && it > 0.0 }
    val targetFatG = dietPlanDay?.fatG?.takeIf { it.isFinite() && it > 0.0 }
        ?: goals?.fatG?.takeIf { it.isFinite() && it > 0.0 }

    val showEveningSentence = dayKey != todayKey || LocalTime.now(zone).hour >= 18
    val sentence = if (showEveningSentence && summary.hasLoggedMeals) {
        runCatchingCancellable {
            CoreFood.sentence(dayKey, targetProteinG, sex, age, weightKg, heightCm, targetKcal)
        }.getOrDefault(emptyList())
    } else {
        emptyList()
    }

    val bodySnapshot = runCatchingCancellable {
        CoreBody.snapshot(context, days = 90, comparisonDays = 42)
    }.getOrNull()

    val mgBurnKcal = energyDetail?.selected?.total?.takeIf { it.isFinite() && it > 0.0 }
        ?: energyPlan?.burnedByDay?.get(dayKey)?.takeIf { it.isFinite() && it > 0.0 }

    val latestWeightKg = bodySnapshot?.weighIns
        ?.maxByOrNull { it.takenAt ?: DayKey.parseEpochMsOrNull(it.day) ?: 0L }
        ?.value
        ?.takeIf { it.isFinite() && it > 0.0 }
        ?: bodySnapshot?.weight?.lastOrNull()?.value?.takeIf { it.isFinite() && it > 0.0 }
        ?: weightKg

    return FoodEnergySnapshot(
        dayKey = dayKey,
        todayKey = todayKey,
        foodDay = foodDay,
        summary = summary,
        week = week,
        goals = goals,
        dietPlanDay = dietPlanDay,
        dayComplete = dayComplete,
        sentence = sentence,
        energyDetail = energyDetail,
        energyPlan = energyPlan,
        bodySnapshot = bodySnapshot,
        unifiedDayProfile = null,
        targetKcal = targetKcal,
        targetProteinG = targetProteinG,
        targetCarbsG = targetCarbsG,
        targetFatG = targetFatG,
        mgBurnKcal = mgBurnKcal,
        latestWeightKg = latestWeightKg,
        profileSex = sex,
        loadedCoreRevision = loadedCoreRevision,
    )
}

private fun loadFoodGoalsForScreen(
    context: Context,
    energyPlan: CoreEnergyPlan.Plan?,
): CoreFood.Goals? {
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

private suspend fun loadUnifiedBurnDayProfile(
    context: Context,
    dayKey: String,
    meals: List<CoreFood.Meal>,
    burnPoints: List<CoreEnergyDetail.Point>,
    zone: ZoneId,
    bodyContextOverride: PkBodyContext? = null,
): PreparedUnifiedDayProfile? {
    val date = DayKey.parseOrNull(dayKey) ?: return null
    val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(date, zone)
    val hrSamples = runCatchingCancellable {
        CoreRead.heartRate(dayStart, dayEnd).map { TimedDatum(it.ts, it.bpm) }
    }.getOrDefault(emptyList())
    if (hrSamples.isEmpty() && burnPoints.isEmpty() && meals.isEmpty()) return null

    val nightFrom = date.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
    val mainNight = runCatchingCancellable {
        CoreRead.nights(nightFrom, dayEnd).maxByOrNull { it.endTs - it.startTs }
    }.getOrNull()
    val eveningFrom = date.atTime(18, 0).atZone(zone).toEpochSecond()
    val eveningTo = date.plusDays(1).atTime(12, 0).atZone(zone).toEpochSecond()
    val eveningNight = runCatchingCancellable {
        CoreRead.nights(eveningFrom, eveningTo).maxByOrNull { it.endTs - it.startTs }
    }.getOrNull()
    val naps = runCatchingCancellable { CoreRead.naps(dayStart, dayEnd) }.getOrDefault(emptyList())
    val pk24h = runCatchingCancellable {
        PkSnapshotLoader.create(context).load24hSnapshot(
            day = date,
            zone = zone,
            bodyContextOverride = bodyContextOverride,
        )
    }.getOrNull()

    val dayChart = GooseDayChartMath.prepareDayChart(
        date = date,
        zone = zone,
        hrSamples = hrSamples,
        hrGrainTag = "5 MIN MEAN",
        stressPoints = emptyList(),
        stressDensityMode = "hourly",
        stressWindow = null,
        dayMeanStress = null,
        mainNight = mainNight,
        naps = naps,
        workouts = emptyList(),
    )
    return GooseUnifiedDayProfileMath.prepare(
        dayChart = dayChart,
        pkSnapshot = pk24h,
        meals = meals,
        burnPoints = burnPoints,
        mainNight = mainNight,
        eveningSleepOnsetEpochSec = eveningNight?.startTs,
        zone = zone,
    )
}

// =============================================================================
// TAB 1 — LOG
// =============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FoodLogTabContent(
    snap: FoodEnergySnapshot,
    zone: ZoneId,
    swipingOutIds: Set<String> = emptySet(),
    failedSwipeResetNonceById: Map<String, Int> = emptyMap(),
    onSelectDay: (String) -> Unit,
    onEditEntry: (CoreFood.Entry) -> Unit,
    onAddIntoMeal: (CoreFood.Meal) -> Unit,
    onSwipeDeleteEntry: (CoreFood.Entry) -> Unit,
    onCopyMealToDay: (CoreFood.Meal, String, String) -> Unit,
    onSaveMealAsRecipe: (CoreFood.Meal) -> Unit,
    onDeleteMeal: (CoreFood.Meal) -> Unit,
    onToggleDayComplete: (Boolean) -> Unit,
    onOpenCapture: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val budget = remember(snap.summary.totalKcal, snap.targetKcal) {
        GooseFoodEnergyModels.formatCalorieRemaining(snap.summary.totalKcal, snap.targetKcal)
    }
    val planContext = remember(snap.dietPlanDay) {
        GooseFoodEnergyModels.formatPlanDayContextLine(snap.dietPlanDay)
    }
    val proteinProg = remember(snap.summary.proteinG, snap.targetProteinG) {
        GooseFoodEnergyModels.computeMacroProgress(snap.summary.proteinG, snap.targetProteinG)
    }
    val carbsProg = remember(snap.summary.carbsG, snap.targetCarbsG) {
        GooseFoodEnergyModels.computeMacroProgress(snap.summary.carbsG, snap.targetCarbsG)
    }
    val fatProg = remember(snap.summary.fatG, snap.targetFatG) {
        GooseFoodEnergyModels.computeMacroProgress(snap.summary.fatG, snap.targetFatG)
    }
    val strip = remember(snap.summary.totalKcal, snap.targetKcal, snap.mgBurnKcal) {
        GooseFoodEnergyModels.buildFoodEnergySummaryStrip(
            eatenKcal = snap.summary.totalKcal,
            targetKcal = snap.targetKcal,
            mgBurnKcal = snap.mgBurnKcal,
        )
    }
    val weekBars = remember(snap.week, snap.targetKcal, snap.dayKey) {
        GooseFoodEnergyModels.buildWeekAdherenceBars(snap.week, snap.targetKcal, snap.dayKey)
    }
    val sentenceTags = remember(snap.sentence) {
        GooseFoodEnergyModels.formatEveningSentenceTags(snap.sentence)
    }
    val otherIntakeText = remember(snap.summary.otherKcal, snap.summary.otherSource) {
        GooseFoodEnergyModels.formatOtherIntakeNote(snap.summary.otherKcal, snap.summary.otherSource)
    }
    val meals = remember(snap.foodDay, swipingOutIds) {
        snap.foodDay?.meals.orEmpty()
            .filter { meal -> meal.entries.any { it.id !in swipingOutIds } }
            .sortedBy { it.start }
    }
    val tomorrowKey = remember(snap.todayKey) {
        GooseFoodEnergyModels.nextDayKey(snap.todayKey)
    }
    val isEveningHour = remember(snap.dayKey, snap.todayKey, zone) {
        snap.dayKey != snap.todayKey || LocalTime.now(zone).hour >= 18
    }
    val listState = rememberLazyListState()
    val hairlineColor = tokens.borderHairline

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Mono Calorie & Macro Instrument Header
        item(key = "daily_intake", contentType = "panel_hero") {
            GooseInstrumentPanel(
                title = "DAILY INTAKE",
                trailing = snap.dayKey,
                trailingColor = tokens.contentTertiary,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = GooseFoodEnergyModels.formatKcalRounded(snap.summary.totalKcal),
                            style = GooseType.MonoHero.copy(color = tokens.contentPrimary),
                            maxLines = 1,
                        )
                        Spacer(Modifier.width(6.dp))
                        val targetSuffix = snap.targetKcal?.let {
                            "/ ${GooseFoodEnergyModels.formatKcalRounded(it)} KCAL"
                        } ?: "KCAL"
                        Text(
                            text = targetSuffix,
                            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                            modifier = Modifier.padding(bottom = 6.dp),
                            maxLines = 1,
                        )
                    }
                    if (budget != null) {
                        val pillColor = if (budget.isOver) tokens.signalWarning else tokens.contentPrimary
                        Box(
                            modifier = Modifier
                                .clip(GooseShapes.Control)
                                .background(tokens.surfaceSlab)
                                .border(0.5.dp, pillColor.copy(alpha = 0.55f), GooseShapes.Control)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = budget.label,
                                style = GooseType.MonoLabel.copy(color = pillColor),
                                maxLines = 1,
                            )
                        }
                    }
                }

                if (planContext != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = planContext,
                        style = GooseType.MonoLabel.copy(color = tokens.signalStrain),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.height(14.dp))

                // 2. Three Horizontal Macro Meters
                MacroMeterRow(
                    label = "PROTEIN",
                    progress = proteinProg,
                    accent = tokens.signalRecoveryHigh,
                )
                Spacer(Modifier.height(10.dp))
                MacroMeterRow(
                    label = "CARBS",
                    progress = carbsProg,
                    accent = tokens.signalStrain,
                )
                Spacer(Modifier.height(10.dp))
                MacroMeterRow(
                    label = "FAT",
                    progress = fatProg,
                    accent = tokens.signalRecoveryMid,
                )

                Spacer(Modifier.height(14.dp))
                GooseHairlineDivider(color = tokens.borderHairline)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            val stroke = 0.5.dp.toPx()
                            val x1 = size.width / 3f
                            val x2 = size.width * 2f / 3f
                            drawLine(hairlineColor, Offset(x1, 0f), Offset(x1, size.height), strokeWidth = stroke)
                            drawLine(hairlineColor, Offset(x2, 0f), Offset(x2, size.height), strokeWidth = stroke)
                        },
                ) {
                    ThreeCellMetric(label = "EATEN", value = strip.eatenLabel, modifier = Modifier.weight(1f))
                    ThreeCellMetric(label = "TARGET", value = strip.targetLabel, modifier = Modifier.weight(1f))
                    ThreeCellMetric(label = "MG BURN", value = strip.mgBurnLabel, modifier = Modifier.weight(1f))
                }
                GooseHairlineDivider(color = tokens.borderHairline)
            }
        }

        // 3. 7-Day Adherence Strip
        if (weekBars.isNotEmpty()) {
            item(key = "week_adherence", contentType = "panel_week") {
                GooseInstrumentPanel(
                    title = "7-DAY ADHERENCE",
                    trailing = "${snap.week?.loggedDays ?: 0}/7 LOGGED",
                    trailingColor = tokens.contentSecondary,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        weekBars.forEach { bar ->
                            WeekAdherenceColumn(
                                bar = bar,
                                onSelect = { onSelectDay(bar.dayKey) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        // 4. Chronological Meal Timeline (virtualized per meal)
        if (meals.isEmpty()) {
            item(key = "meal_timeline_empty", contentType = "panel_empty") {
                GooseInstrumentPanel(
                    title = "MEAL TIMELINE",
                    trailing = "0 MEALS",
                    trailingColor = tokens.contentTertiary,
                ) {
                    if (otherIntakeText != null) {
                        GooseStatusStrip(
                            title = otherIntakeText,
                            detail = "Imported external daily intake",
                            dotColor = tokens.signalStrain,
                        )
                    }
                    GooseEmptyState(
                        title = "No meals logged",
                        reason = "No entries recorded for ${snap.dayKey}.",
                        actionLabel = "+ Log Meal",
                        onAction = onOpenCapture,
                    )
                }
            }
        } else {
            if (otherIntakeText != null) {
                item(key = "meal_other_intake", contentType = "panel_notice") {
                    GooseInstrumentPanel(
                        title = "EXTERNAL INTAKE",
                        trailing = snap.dayKey,
                        trailingColor = tokens.contentTertiary,
                    ) {
                        GooseStatusStrip(
                            title = otherIntakeText,
                            detail = "Imported external daily intake",
                            dotColor = tokens.signalStrain,
                        )
                    }
                }
            }
            itemsIndexed(
                items = meals,
                key = { idx, meal -> "meal_${meal.start}_${meal.kind}_${meal.entries.firstOrNull()?.id ?: idx}" },
                contentType = { _, _ -> "meal_panel" },
            ) { mealIdx, meal ->
                GooseInstrumentPanel(
                    title = if (mealIdx == 0) "MEAL TIMELINE" else formatMealKindLabel(meal.kind),
                    trailing = if (mealIdx == 0) "${meals.size} MEALS" else null,
                    trailingColor = tokens.contentPrimary,
                ) {
                    MealTimelineGroup(
                        meal = meal,
                        todayKey = snap.todayKey,
                        tomorrowKey = tomorrowKey,
                        zone = zone,
                        swipingOutIds = swipingOutIds,
                        failedSwipeResetNonceById = failedSwipeResetNonceById,
                        onEditEntry = onEditEntry,
                        onAddIntoMeal = { onAddIntoMeal(meal) },
                        onSwipeDeleteEntry = onSwipeDeleteEntry,
                        onCopyToToday = { onCopyMealToDay(meal, snap.todayKey, "Today") },
                        onCopyToTomorrow = { onCopyMealToDay(meal, tomorrowKey, "Tomorrow") },
                        onSaveAsRecipe = { onSaveMealAsRecipe(meal) },
                        onDeleteMeal = { onDeleteMeal(meal) },
                    )
                }
            }
        }

        // 6. Evening "Day completely logged" Toggle + Factual Evening Note
        item(key = "day_completion", contentType = "panel_completion") {
            GooseInstrumentPanel(
                title = "DAY COMPLETION",
                trailing = if (snap.dayComplete) "COMPLETE" else "OPEN",
                trailingColor = if (snap.dayComplete) tokens.signalRecoveryHigh else tokens.contentTertiary,
            ) {
                val completeDays = snap.dietPlanDay?.completeDays
                val needCompleteDays = snap.dietPlanDay?.needCompleteDays ?: 14
                val caption = if (completeDays != null) {
                    "Used for 28-day adaptive expenditure ($completeDays/$needCompleteDays days)"
                } else {
                    "Marked days feed 28-day adaptive expenditure"
                }
                val isEveningPrompt = !snap.dayComplete && snap.summary.hasLoggedMeals && isEveningHour

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(GooseShapes.Card)
                        .background(if (isEveningPrompt) tokens.surfaceSlab else Color.Transparent)
                        .border(
                            width = if (isEveningPrompt) 0.5.dp else 0.dp,
                            color = if (isEveningPrompt) tokens.borderGridRule else Color.Transparent,
                            shape = GooseShapes.Card,
                        )
                        .goosePressable(pressedScale = 0.985f, role = Role.Switch) {
                            onToggleDayComplete(!snap.dayComplete)
                        }
                        .semantics { selected = snap.dayComplete }
                        .padding(horizontal = if (isEveningPrompt) 12.dp else 0.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = if (snap.dayComplete) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                        contentDescription = null,
                        tint = if (snap.dayComplete) tokens.signalRecoveryHigh else tokens.contentTertiary,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Day completely logged",
                            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = caption,
                            style = GooseType.Caption.copy(color = tokens.contentSecondary),
                        )
                    }
                }

                if (sentenceTags.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    GooseHairlineDivider(color = tokens.borderHairline)
                    Spacer(Modifier.height(10.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        sentenceTags.forEach { tag ->
                            val chipColor = if (tag.isWatch) tokens.signalWarning else tokens.signalRecoveryHigh
                            Box(
                                modifier = Modifier
                                    .clip(GooseShapes.Control)
                                    .background(tokens.surfaceSlab)
                                    .border(0.5.dp, chipColor.copy(alpha = 0.50f), GooseShapes.Control)
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = tag.label,
                                    style = GooseType.MonoCaption.copy(color = chipColor),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MacroMeterRow(
    label: String,
    progress: FoodMacroProgress,
    accent: Color,
) {
    val tokens = GooseTheme.tokens
    val barColor = if (progress.status == MacroProgressStatus.OVER) tokens.signalWarning else accent
    val valueText = if (progress.target != null) {
        "${progress.eaten.roundToInt()} / ${progress.target.roundToInt()} g"
    } else {
        "${progress.eaten.roundToInt()} g"
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
            )
            Text(
                text = valueText,
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            )
        }
        val trackColor = tokens.trackSubtle
        val clampedFraction = progress.fraction.coerceIn(0f, 1f)
        val meterDrawModifier = remember(clampedFraction, trackColor, barColor) {
            Modifier.drawWithCache {
                val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                val fillSize = Size(size.width * clampedFraction, size.height)
                onDrawBehind {
                    drawRoundRect(
                        color = trackColor,
                        topLeft = Offset.Zero,
                        size = size,
                        cornerRadius = radius,
                    )
                    if (fillSize.width > 0f) {
                        drawRoundRect(
                            color = barColor,
                            topLeft = Offset.Zero,
                            size = fillSize,
                            cornerRadius = radius,
                        )
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .then(meterDrawModifier),
        )
    }
}

@Composable
private fun ThreeCellMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier.padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
            maxLines = 1,
        )
    }
}

@Composable
private fun WeekAdherenceColumn(
    bar: WeekAdherenceBar,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val fillColor = when {
        !bar.logged -> tokens.trackSubtle
        bar.isSelected -> tokens.contentPrimary
        else -> tokens.signalRecoveryHigh.copy(alpha = 0.72f)
    }
    val overCapColor = tokens.signalRecoveryMid
    val description = "${bar.dayKey}: ${GooseFoodEnergyModels.formatKcalRounded(bar.eatenKcal)} kcal"

    Column(
        modifier = modifier
            .clip(GooseShapes.Control)
            .goosePressable(pressedScale = 0.95f, role = Role.Button, onClick = onSelect)
            .semantics {
                contentDescription = description
                selected = bar.isSelected
            }
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val trackColor = tokens.trackSubtle
        val barFraction = bar.fraction
        val barLogged = bar.logged
        val barOverTarget = bar.isOverTarget
        val barDrawModifier = remember(barFraction, barLogged, barOverTarget, trackColor, fillColor, overCapColor) {
            Modifier.drawWithCache {
                val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                val capRadius = CornerRadius(1.dp.toPx(), 1.dp.toPx())
                val capOffset = 5.dp.toPx()
                val capH = 2.5.dp.toPx()
                val trackTop = capOffset
                val trackH = (size.height - capOffset).coerceAtLeast(8f)
                val fillH = (trackH * barFraction).coerceAtLeast(if (barLogged) 3.dp.toPx() else 0f)
                val trackTopLeft = Offset(0f, trackTop)
                val trackSize = Size(size.width, trackH)
                val fillTopLeft = Offset(0f, size.height - fillH)
                val fillSize = Size(size.width, fillH)
                val capSize = Size(size.width, capH)
                onDrawBehind {
                    drawRoundRect(
                        color = trackColor,
                        topLeft = trackTopLeft,
                        size = trackSize,
                        cornerRadius = radius,
                    )
                    if (fillH > 0f) {
                        drawRoundRect(
                            color = fillColor,
                            topLeft = fillTopLeft,
                            size = fillSize,
                            cornerRadius = radius,
                        )
                    }
                    if (barOverTarget) {
                        drawRoundRect(
                            color = overCapColor,
                            topLeft = Offset.Zero,
                            size = capSize,
                            cornerRadius = capRadius,
                        )
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .width(12.dp)
                .height(44.dp)
                .then(barDrawModifier),
        )
        Text(
            text = bar.dayLetter,
            style = GooseType.MonoLabel.copy(
                color = if (bar.isSelected) tokens.contentPrimary else tokens.contentTertiary,
                fontWeight = if (bar.isSelected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(if (bar.isSelected) tokens.contentPrimary else Color.Transparent),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MealTimelineGroup(
    meal: CoreFood.Meal,
    todayKey: String,
    tomorrowKey: String,
    zone: ZoneId,
    swipingOutIds: Set<String> = emptySet(),
    failedSwipeResetNonceById: Map<String, Int> = emptyMap(),
    onEditEntry: (CoreFood.Entry) -> Unit,
    onAddIntoMeal: () -> Unit,
    onSwipeDeleteEntry: (CoreFood.Entry) -> Unit,
    onCopyToToday: () -> Unit,
    onCopyToTomorrow: () -> Unit,
    onSaveAsRecipe: () -> Unit,
    onDeleteMeal: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    var menuExpanded by remember { mutableStateOf(false) }

    val mealClock = remember(meal.start, zone) {
        if (meal.start > 0L) Instant.ofEpochSecond(meal.start).atZone(zone).format(MEAL_CLOCK_FMT) else "—"
    }
    val headerTitle = remember(meal, mealClock) {
        val mealKcal = meal.totals["energy_kcal"] ?: meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 }
        val mealProtein = meal.totals["protein_g"] ?: meal.entries.sumOf { it.totals["protein_g"] ?: 0.0 }
        "${formatMealKindLabel(meal.kind)} · $mealClock · ${GooseFoodEnergyModels.formatKcalRounded(mealKcal)} KCAL · ${GooseFoodEnergyModels.safeNonNegInt(mealProtein)}g P"
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = headerTitle,
                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            PkSmallOptionChip(
                label = "+ ADD",
                selected = false,
                onClick = onAddIntoMeal,
            )
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "Meal actions",
                        tint = tokens.contentSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    modifier = Modifier.background(tokens.surfaceSlab),
                ) {
                    DropdownMenuItem(
                        text = { Text("Copy to Today ($todayKey)", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary)) },
                        onClick = { menuExpanded = false; onCopyToToday() },
                    )
                    DropdownMenuItem(
                        text = { Text("Copy to Tomorrow ($tomorrowKey)", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary)) },
                        onClick = { menuExpanded = false; onCopyToTomorrow() },
                    )
                    DropdownMenuItem(
                        text = { Text("Save as Recipe", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary)) },
                        onClick = { menuExpanded = false; onSaveAsRecipe() },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete Meal", style = GooseType.TabularSmall.copy(color = tokens.signalWarning)) },
                        onClick = { menuExpanded = false; onDeleteMeal() },
                    )
                }
            }
        }

        val lastVisibleIdx = meal.entries.indexOfLast { it.id !in swipingOutIds }
        meal.entries.forEachIndexed { idx, entry ->
            key(entry.id) {
                val currentEntry by rememberUpdatedState(entry)
                val currentOnSwipeDelete by rememberUpdatedState(onSwipeDeleteEntry)
                val currentOnEdit by rememberUpdatedState(onEditEntry)
                val dismissState = rememberSwipeToDismissBoxState(
                    confirmValueChange = { target ->
                        if (target == SwipeToDismissBoxValue.EndToStart) {
                            currentOnSwipeDelete(currentEntry)
                            true
                        } else {
                            false
                        }
                    },
                )
                val resetNonce = failedSwipeResetNonceById[entry.id] ?: 0
                LaunchedEffect(resetNonce) {
                    if (resetNonce > 0) {
                        dismissState.reset()
                    }
                }
                if (entry.id !in swipingOutIds) {
                    SwipeToDismissBox(
                        state = dismissState,
                        enableDismissFromStartToEnd = false,
                        enableDismissFromEndToStart = true,
                        backgroundContent = {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(GooseShapes.Subtle)
                                    .background(tokens.signalWarning.copy(alpha = 0.16f))
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Delete entry",
                                    tint = tokens.signalWarning,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                    ) {
                        MealLoggedEntryRow(
                            entry = currentEntry,
                            onClick = { currentOnEdit(currentEntry) },
                        )
                    }
                }
            }
            if (entry.id !in swipingOutIds && idx < lastVisibleIdx) {
                GooseHairlineDivider(color = tokens.borderHairline)
            }
        }
    }
}

@Composable
private fun MealLoggedEntryRow(
    entry: CoreFood.Entry,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val entryKcal = entry.totals["energy_kcal"] ?: 0.0
    val gramsStr = entry.grams?.takeIf { it.isFinite() && it > 0.0 }?.let {
        "${GooseFoodEnergyModels.formatGramsCompact(it)} g"
    } ?: entry.portionLabel
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument)
            .heightIn(min = 44.dp)
            .goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = listOfNotNull(
                gramsStr,
                entry.brand?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = GooseType.Caption.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = GooseFoodEnergyModels.formatKcalRounded(entryKcal),
            style = GooseType.MonoValue.copy(color = tokens.contentSecondary),
            maxLines = 1,
        )
    }
}

// =============================================================================
// TAB 2 — ENERGY
// =============================================================================

@Composable
private fun EnergyTabContent(
    snap: FoodEnergySnapshot,
    coreRevision: Long,
    zone: ZoneId,
    onSelectDay: (String) -> Unit,
    onOpenWeighIn: () -> Unit,
    onSelectFormula: (String) -> Unit,
    onSelectActivity: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val detail = snap.energyDetail
    val selected = detail?.selected
    val isToday = detail != null && detail.day == detail.today
    val eatenKcal = detail?.intake?.get(snap.dayKey)
        ?: snap.summary.totalKcal.takeIf { snap.summary.hasLoggedMeals }
        ?: snap.summary.otherKcal
    val balance = remember(eatenKcal, selected?.total) {
        GooseFoodEnergyModels.computeEnergyBalance(eatenKcal, selected?.total)
    }
    val splitCells = remember(selected?.total, selected?.basal, selected?.bmr24h, detail?.movementKcal, detail?.trainingKcal) {
        GooseFoodEnergyModels.buildEnergySplitCells(
            total = selected?.total,
            basal = selected?.basal,
            movement = detail?.movementKcal,
            training = detail?.trainingKcal,
            basalFallback = selected?.bmr24h,
        )
    }
    val corridor = remember(snap.energyPlan, snap.dietPlanDay) {
        GooseFoodEnergyModels.buildTdeeCorridorSummary(snap.energyPlan, snap.dietPlanDay)
    }
    val weightTrend = remember(snap.bodySnapshot, snap.dietPlanDay) {
        GooseFoodEnergyModels.buildWeightTrendReadout(snap.bodySnapshot, snap.dietPlanDay)
    }
    var formulaControlsOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val hairlineColor = tokens.borderHairline

    LazyColumn(
        state = listState,
        modifier = modifier.navigationBarsPadding(),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Selected-Day Energy Hero
        item(key = "energy_hero", contentType = "panel_hero") {
            GooseInstrumentPanel(
                title = if (isToday) "ENERGY BURN · TODAY" else "ENERGY BURN · ${snap.dayKey}",
                trailing = selected?.sourceLabel?.uppercase(Locale.US),
                trailingColor = tokens.contentTertiary,
            ) {
                if (selected?.total == null) {
                    GooseStatusStrip(
                        title = "No energy burn recorded",
                        detail = "Selected day ${snap.dayKey} has no heart-rate or profile burn figure",
                        dotColor = tokens.contentTertiary,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(
                                text = GooseFoodEnergyModels.formatKcalRounded(selected.total),
                                style = GooseType.MonoHero.copy(color = tokens.contentPrimary),
                                maxLines = 1,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "KCAL",
                                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        }
                        if (isToday && selected.projectedLow != null && selected.projectedHigh != null) {
                            Text(
                                text = "${GooseFoodEnergyModels.formatKcalRounded(selected.projectedLow)}–${GooseFoodEnergyModels.formatKcalRounded(selected.projectedHigh)} PROJECTED",
                                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                                modifier = Modifier.padding(bottom = 6.dp),
                                maxLines = 1,
                            )
                        }
                    }

                    if (balance != null) {
                        Spacer(Modifier.height(12.dp))
                        EnergyDivergingBalanceBar(balance = balance)
                    }

                    Spacer(Modifier.height(14.dp))
                    GooseHairlineDivider(color = tokens.borderHairline)
                    val cellCount = splitCells.size
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                if (cellCount > 1) {
                                    val stroke = 0.5.dp.toPx()
                                    for (i in 1 until cellCount) {
                                        val x = size.width * i / cellCount.toFloat()
                                        drawLine(hairlineColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
                                    }
                                }
                            },
                    ) {
                        splitCells.forEach { cell ->
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(vertical = 10.dp, horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = cell.label,
                                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                                    maxLines = 1,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = cell.kcalText,
                                    style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                                    maxLines = 1,
                                )
                                Text(
                                    text = cell.shareText,
                                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    GooseHairlineDivider(color = tokens.borderHairline)
                }
            }
        }

        // 2. Unified 24-Hour Burn, Meal Stems, Sleep & Nocturnal RHR Nadir Profile
        val unifiedProfile = snap.unifiedDayProfile
        if (unifiedProfile != null) {
            item(key = "energy_unified_24h_profile", contentType = "panel_unified_profile") {
                val burnDatasetKey = remember(snap.dayKey, zone.id, coreRevision) {
                    DatasetKey(
                        sourceIdentity = "food_energy",
                        metricKey = "burn_meals_24h",
                        windowKey = snap.dayKey,
                        zoneId = zone.id,
                        revision = coreRevision,
                    )
                }
                val restValue = selected?.total?.let { "${GooseFoodEnergyModels.formatKcalRounded(it)} kcal" } ?: "—"
                val restLegend = buildString {
                    append("${unifiedProfile.meals.size} meals")
                    unifiedProfile.nadirPoint?.let { np ->
                        append(" · Nadir ${np.bpm.roundToInt()} bpm (+${String.format(Locale.US, "%.1fh", np.offsetHours)})")
                    }
                }
                GooseInstrumentPanel(
                    title = "24H BURN & MEAL PROFILE",
                    trailing = snap.dayKey,
                    trailingColor = tokens.contentTertiary,
                ) {
                    GooseUnifiedDayProfileChart(
                        prepared = unifiedProfile,
                        datasetKey = burnDatasetKey,
                        title = "Burn & Meals",
                        kicker = "24H BURN · MEALS · HR",
                        restValue = restValue,
                        restTag = "BURN",
                        restLegend = restLegend,
                        initialLens = UnifiedDayLens.BURN,
                    )
                }
            }
        }

        // 3. Spatial 3-Route TDEE Calibration Rail + Quick Weigh-In + Collapsible Basal/Activity Controls
        item(key = "energy_tdee_corridor", contentType = "panel_corridor") {
            GooseInstrumentPanel(
                title = "3-ROUTE TDEE CORRIDOR",
                trailing = corridor.spreadLine?.uppercase(Locale.US),
                trailingColor = tokens.contentSecondary,
            ) {
                TdeeCalibrationRailBlock(corridor = corridor)

                val footerNotes = listOfNotNull(corridor.tefLine, corridor.strapBiasLine)
                if (footerNotes.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    GooseHairlineDivider(color = tokens.borderHairline)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = footerNotes.joinToString(" · "),
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    )
                }

                // Inline Quick Weigh-In Row
                Spacer(Modifier.height(12.dp))
                GooseHairlineDivider(color = tokens.borderGridRule)
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "BODY WEIGHT TREND",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = weightTrend?.summaryLine ?: "No weigh-ins recorded",
                            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .clip(GooseShapes.Control)
                            .background(tokens.surfaceSlab)
                            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onOpenWeighIn)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "+ WEIGH IN",
                            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                            maxLines = 1,
                        )
                    }
                }

                // Collapsible Basal Formula & Activity Controls
                val plan = snap.energyPlan
                if (plan != null) {
                    Spacer(Modifier.height(10.dp))
                    GooseHairlineDivider(color = tokens.borderHairline)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .goosePressable(pressedScale = 0.99f, role = Role.Button) {
                                formulaControlsOpen = !formulaControlsOpen
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "BASAL FORMULA & ACTIVITY",
                            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                        )
                        Icon(
                            imageVector = if (formulaControlsOpen) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = tokens.contentSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }

                    if (formulaControlsOpen) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = "BASAL FORMULA",
                                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                            )
                            plan.formulas.forEach { f ->
                                val isSelected = plan.currentFormula == f.formula
                                val name = GooseFoodEnergyModels.formulaDisplayName(f.formula)
                                val detailText = if (!f.available) {
                                    "Requires body fat %"
                                } else {
                                    GooseFoodEnergyModels.formatKcalPerDay(f.basalKcal)
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(GooseShapes.Control)
                                        .background(if (isSelected) tokens.surfaceSlab else Color.Transparent)
                                        .border(
                                            0.5.dp,
                                            if (isSelected) tokens.contentPrimary.copy(alpha = 0.45f) else tokens.borderHairline,
                                            GooseShapes.Control,
                                        )
                                        .goosePressable(
                                            enabled = f.available && !isSelected,
                                            pressedScale = 0.98f,
                                            role = Role.RadioButton,
                                        ) { onSelectFormula(f.formula) }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = name,
                                            style = GooseType.TabularSmall.copy(
                                                color = if (f.available) tokens.contentPrimary else tokens.contentTertiary,
                                            ),
                                        )
                                        Text(
                                            text = detailText,
                                            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                                        )
                                    }
                                    if (isSelected) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = tokens.signalRecoveryHigh,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }

                            Text(
                                text = "ACTIVITY MULTIPLIER",
                                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ACTIVITY_LEVELS.forEach { (wire, label) ->
                                    val isSelected = plan.activity == wire
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 38.dp)
                                            .clip(GooseShapes.Control)
                                            .background(if (isSelected) tokens.contentPrimary else tokens.surfaceSlab)
                                            .border(
                                                0.5.dp,
                                                if (isSelected) tokens.contentPrimary else tokens.borderGridRule,
                                                GooseShapes.Control,
                                            )
                                            .goosePressable(
                                                enabled = !isSelected,
                                                pressedScale = 0.96f,
                                                role = Role.RadioButton,
                                            ) { onSelectActivity(wire) }
                                            .padding(horizontal = 4.dp, vertical = 6.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = label,
                                            style = GooseType.MonoCaption.copy(
                                                color = if (isSelected) tokens.contentOnPrimarySurface else tokens.contentSecondary,
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Unified 30-Day Intake vs Burn + Scale Weight
        if (detail != null && detail.summaries.isNotEmpty()) {
            item(key = "energy_history_30d", contentType = "panel_history") {
                UnifiedEnergyHistory30dPanel(
                    detail = detail,
                    bodySnapshot = snap.bodySnapshot,
                    onSelectDay = onSelectDay,
                )
            }
        }
    }
}

@Composable
private fun EnergyDivergingBalanceBar(
    balance: EnergyBalanceReadout,
) {
    val tokens = GooseTheme.tokens
    val barColor = if (balance.isSurplus) tokens.signalWarning else tokens.signalRecoveryHigh

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "NET BALANCE",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Text(
                text = balance.label,
                style = GooseType.MonoValue.copy(color = barColor),
            )
        }
        val gridRuleColor = tokens.borderGridRule
        val centerTickColor = tokens.contentSecondary
        val balFraction = balance.fraction
        val balSurplus = balance.isSurplus
        val balanceDrawModifier = remember(balFraction, balSurplus, gridRuleColor, barColor, centerTickColor) {
            Modifier.drawWithCache {
                val midX = size.width / 2f
                val midY = size.height / 2f
                val strokeW = 1.dp.toPx()
                val halfW = (size.width / 2f) - 2.dp.toPx()
                val len = (halfW * balFraction).coerceAtLeast(2.dp.toPx())
                val left = if (balSurplus) midX else midX - len
                val barTopLeft = Offset(left, midY - 3.dp.toPx())
                val barSize = Size(len, 6.dp.toPx())
                val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                val tickStart = Offset(midX, 1.dp.toPx())
                val tickEnd = Offset(midX, size.height - 1.dp.toPx())
                val ruleStart = Offset(0f, midY)
                val ruleEnd = Offset(size.width, midY)
                onDrawBehind {
                    drawLine(
                        color = gridRuleColor,
                        start = ruleStart,
                        end = ruleEnd,
                        strokeWidth = strokeW,
                    )
                    drawRoundRect(
                        color = barColor,
                        topLeft = barTopLeft,
                        size = barSize,
                        cornerRadius = radius,
                    )
                    drawLine(
                        color = centerTickColor,
                        start = tickStart,
                        end = tickEnd,
                        strokeWidth = strokeW,
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(12.dp)
                .then(balanceDrawModifier),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("DEFICIT", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
            Text("SURPLUS", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
        }
    }
}

@Composable
private fun TdeeCalibrationRailBlock(corridor: TdeeCorridorSummary) {
    val tokens = GooseTheme.tokens
    val geom = remember(corridor) { GooseFoodEnergyModels.computeTdeeCalibrationRailGeometry(corridor) }

    if (geom != null) {
        val railMod = remember(geom, tokens) {
            Modifier
                .fillMaxWidth()
                .height(36.dp)
                .drawWithCache {
                    val padX = 10.dp.toPx()
                    val usableW = (size.width - padX * 2f).coerceAtLeast(16f)
                    val cy = size.height * 0.5f
                    val trackH = 3.dp.toPx()
                    val bandH = 12.dp.toPx()
                    val corner = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                    val tickStroke = 1.25.dp.toPx()
                    val haloR = 5.dp.toPx()
                    val dotR = 3.25.dp.toPx()
                    fun xFor(f: Float): Float = padX + f.coerceIn(0f, 1f) * usableW

                    onDrawBehind {
                        drawRoundRect(
                            color = tokens.trackSubtle,
                            topLeft = Offset(padX, cy - trackH / 2f),
                            size = Size(usableW, trackH),
                            cornerRadius = corner,
                        )
                        val lo = geom.adaptiveLowFrac
                        val hi = geom.adaptiveHighFrac
                        if (lo != null && hi != null && hi > lo) {
                            val x1 = xFor(lo)
                            val x2 = xFor(hi)
                            drawRoundRect(
                                color = tokens.signalRecoveryHigh.copy(alpha = 0.24f),
                                topLeft = Offset(x1, cy - bandH / 2f),
                                size = Size((x2 - x1).coerceAtLeast(2f), bandH),
                                cornerRadius = corner,
                            )
                            drawLine(
                                color = tokens.signalRecoveryHigh.copy(alpha = 0.75f),
                                start = Offset(x1, cy - bandH * 0.6f),
                                end = Offset(x1, cy + bandH * 0.6f),
                                strokeWidth = tickStroke,
                            )
                            drawLine(
                                color = tokens.signalRecoveryHigh.copy(alpha = 0.75f),
                                start = Offset(x2, cy - bandH * 0.6f),
                                end = Offset(x2, cy + bandH * 0.6f),
                                strokeWidth = tickStroke,
                            )
                        }
                        geom.formulaFrac?.let { f ->
                            val fx = xFor(f)
                            drawLine(
                                color = tokens.contentSecondary,
                                start = Offset(fx, cy - bandH * 0.55f),
                                end = Offset(fx, cy + bandH * 0.55f),
                                strokeWidth = 1.5.dp.toPx(),
                            )
                        }
                        geom.strapFrac?.let { s ->
                            val sx = xFor(s)
                            drawCircle(color = tokens.surfaceInstrument, radius = haloR, center = Offset(sx, cy))
                            drawCircle(color = tokens.signalStrain, radius = dotR, center = Offset(sx, cy))
                        }
                        geom.adaptiveCenterFrac?.let { a ->
                            val ax = xFor(a)
                            drawCircle(color = tokens.surfaceInstrument, radius = haloR, center = Offset(ax, cy))
                            drawCircle(color = tokens.signalRecoveryHigh, radius = dotR, center = Offset(ax, cy))
                        }
                    }
                }
        }
        Box(modifier = railMod)
        Spacer(Modifier.height(8.dp))
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TdeeRouteCompactCell(
            label = "FORMULA",
            value = corridor.formulaRow.valueText,
            detail = corridor.formulaRow.detail,
            accent = tokens.contentSecondary,
            modifier = Modifier.weight(1f),
        )
        TdeeRouteCompactCell(
            label = "STRAP",
            value = corridor.strapRow.valueText,
            detail = corridor.strapRow.detail,
            accent = tokens.signalStrain,
            modifier = Modifier.weight(1f),
        )
        TdeeRouteCompactCell(
            label = "28D ADAPTIVE",
            value = corridor.adaptiveRow.valueText,
            detail = corridor.adaptiveRow.detail,
            accent = tokens.signalRecoveryHigh,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TdeeRouteCompactCell(
    label: String,
    value: String,
    detail: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(accent))
            Text(text = label, style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(text = value, style = GooseType.MonoValue.copy(color = tokens.contentPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(text = detail, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun UnifiedEnergyHistory30dPanel(
    detail: CoreEnergyDetail.Detail,
    bodySnapshot: CoreBody.Snapshot?,
    onSelectDay: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val model = remember(detail, bodySnapshot) {
        GooseFoodEnergyModels.buildUnifiedEnergyHistory30d(detail, bodySnapshot)
    }
    var scrubbedSlot by remember(detail.day, model) { mutableStateOf<Int?>(null) }
    val activeDay = remember(scrubbedSlot, model, detail.day) {
        val slot = scrubbedSlot
        if (slot != null) {
            model.days.minByOrNull { abs(it.slotIdx - slot) }
        } else {
            model.days.firstOrNull { it.dayKey == detail.day }
        }
    }

    val liveTrailing = remember(activeDay, model.usualBurnKcal) {
        if (activeDay != null) {
            buildList {
                add(GooseFoodEnergyModels.formatShortDayLabel(activeDay.dayKey).uppercase(Locale.US))
                activeDay.totalBurnKcal?.let { add("BURN ${GooseFoodEnergyModels.formatKcalRounded(it)}") }
                activeDay.intakeKcal?.let { add("IN ${GooseFoodEnergyModels.formatKcalRounded(it)}") }
                activeDay.scaleWeightKg?.let { add(String.format(Locale.US, "%.1f kg", it)) }
            }.joinToString(" · ")
        } else {
            model.usualBurnKcal?.let { "USUAL ${GooseFoodEnergyModels.formatKcalRounded(it)} KCAL" }
        }
    }

    GooseInstrumentPanel(
        title = "30D INTAKE VS BURN · SCALE WEIGHT",
        trailing = liveTrailing,
        trailingColor = if (scrubbedSlot != null) tokens.contentPrimary else tokens.contentTertiary,
    ) {
        if (model.days.isEmpty()) {
            GooseStatusStrip(
                title = "No 30-day energy or weight history recorded",
                dotColor = tokens.contentTertiary,
            )
            return@GooseInstrumentPanel
        }

        // Compact legend row (zero radio switches — all 3 series live simultaneously)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnifiedHistoryLegendItem(color = tokens.signalSleep, label = "BASAL")
            UnifiedHistoryLegendItem(color = tokens.signalStrain, label = "ACTIVE")
            UnifiedHistoryLegendItem(color = tokens.signalRecoveryHigh, label = "INTAKE CAP")
            if (model.weightDomainKg != null) {
                UnifiedHistoryLegendItem(color = tokens.contentPrimary, label = "SCALE KG")
            }
        }

        Spacer(Modifier.height(10.dp))

        UnifiedEnergyHistoryPlot(
            model = model,
            selectedDayKey = detail.day,
            activeDayProvider = { activeDay },
            onScrubSlot = { scrubbedSlot = it },
            onSelectDay = onSelectDay,
        )

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = GooseFoodEnergyModels.formatShortDayLabel(model.firstDateIso),
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
            Text(
                text = GooseFoodEnergyModels.formatShortDayLabel(model.lastDateIso),
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }

        val provenanceLine = detail.selected?.compactLine ?: detail.selected?.sourceLabel
        if (!provenanceLine.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            GooseHairlineDivider(color = tokens.borderHairline)
            Spacer(Modifier.height(8.dp))
            Text(
                text = provenanceLine,
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun UnifiedHistoryLegendItem(color: Color, label: String) {
    val tokens = GooseTheme.tokens
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(color))
        Text(text = label, style = GooseType.MonoCaption.copy(color = tokens.contentTertiary), maxLines = 1)
    }
}

@Composable
private fun UnifiedEnergyHistoryPlot(
    model: UnifiedEnergyHistoryModel,
    selectedDayKey: String,
    activeDayProvider: () -> UnifiedEnergyHistoryDay?,
    onScrubSlot: (Int?) -> Unit,
    onSelectDay: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val staticPlotModifier = remember(model, selectedDayKey, tokens) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val topPad = 6.dp.toPx()
                val botPad = 4.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(16f)
                val slotW = size.width / 30f
                val barW = (slotW * 0.62f).coerceAtLeast(2.dp.toPx())
                val capHalf = (barW * 0.62f).coerceAtLeast(2.dp.toPx())
                val capStroke = 2.dp.toPx()
                val corner = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
                val dash = PathEffect.dashPathEffect(floatArrayOf(5f, 5f))
                val weightStroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val burnMax = model.burnMaxKcal.coerceAtLeast(1.0)
                val wDom = model.weightDomainKg

                fun yForKcal(v: Double): Float =
                    topPad + plotH * (1f - (v / burnMax).toFloat().coerceIn(0f, 1f))

                fun yForWeight(kg: Double): Float {
                    if (wDom == null) return topPad + plotH
                    val span = (wDom.second - wDom.first).coerceAtLeast(0.1)
                    val norm = ((kg - wDom.first) / span).toFloat().coerceIn(0f, 1f)
                    return topPad + plotH * (1f - norm)
                }

                // Continuous gap-aware Scale Weight polyline
                val weightPath = if (wDom != null) {
                    Path().apply {
                        var started = false
                        model.days.forEach { d ->
                            val kg = d.scaleWeightKg ?: return@forEach
                            val cx = slotW * (d.slotIdx + 0.5f)
                            val cy = yForWeight(kg)
                            if (!started) {
                                moveTo(cx, cy)
                                started = true
                            } else {
                                lineTo(cx, cy)
                            }
                        }
                    }
                } else null

                onDrawBehind {
                    val baseY = topPad + plotH
                    model.days.forEach { d ->
                        val x = slotW * d.slotIdx + (slotW - barW) / 2f
                        val cx = slotW * (d.slotIdx + 0.5f)
                        val alpha = if (d.dayKey == selectedDayKey || selectedDayKey == model.todayKey) 0.92f else 0.42f

                        val basal = d.basalKcal
                        val active = d.activeKcal
                        val total = d.totalBurnKcal
                        if (basal != null && active != null && basal + active > 0.0) {
                            val bTop = yForKcal(basal)
                            drawRoundRect(
                                color = tokens.signalSleep.copy(alpha = alpha * 0.78f),
                                topLeft = Offset(x, bTop),
                                size = Size(barW, (baseY - bTop).coerceAtLeast(1f)),
                                cornerRadius = corner,
                            )
                            if (active > 0.0) {
                                val aTop = yForKcal(basal + active)
                                drawRoundRect(
                                    color = tokens.signalStrain.copy(alpha = alpha * 0.85f),
                                    topLeft = Offset(x, aTop),
                                    size = Size(barW, (bTop - aTop).coerceAtLeast(1f)),
                                    cornerRadius = corner,
                                )
                            }
                        } else if (total != null && total > 0.0) {
                            val tTop = yForKcal(total)
                            drawRoundRect(
                                color = tokens.signalSleep.copy(alpha = alpha * 0.82f),
                                topLeft = Offset(x, tTop),
                                size = Size(barW, (baseY - tTop).coerceAtLeast(1f)),
                                cornerRadius = corner,
                            )
                        }

                        // 2dp Intake cap tick directly over burn bar (amber if surplus, emerald if deficit/at-burn)
                        val intake = d.intakeKcal
                        if (intake != null && intake > 0.0) {
                            val iy = yForKcal(intake)
                            val capColor = if (total != null && intake > total) {
                                tokens.signalWarning
                            } else {
                                tokens.signalRecoveryHigh
                            }
                            drawLine(
                                color = capColor,
                                start = Offset(cx - capHalf, iy),
                                end = Offset(cx + capHalf, iy),
                                strokeWidth = capStroke,
                                cap = StrokeCap.Round,
                            )
                        }
                    }

                    model.usualBurnKcal?.let { u ->
                        val uy = yForKcal(u)
                        drawLine(
                            color = tokens.contentSecondary.copy(alpha = 0.50f),
                            start = Offset(0f, uy),
                            end = Offset(size.width, uy),
                            strokeWidth = 0.75.dp.toPx(),
                            pathEffect = dash,
                        )
                    }

                    if (weightPath != null) {
                        drawPath(
                            path = weightPath,
                            color = tokens.contentPrimary.copy(alpha = 0.86f),
                            style = weightStroke,
                        )
                    }
                }
            }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(164.dp)
            .pointerInput(model) {
                detectTapGestures { pos ->
                    val idx = (pos.x / size.width * 30f).toInt().coerceIn(0, 29)
                    val hit = model.days.minByOrNull { abs(it.slotIdx - idx) }
                    if (hit != null && abs(hit.slotIdx - idx) <= 1) {
                        onScrubSlot(hit.slotIdx)
                        onSelectDay(hit.dayKey)
                    }
                }
            }
            .pointerInput(model) {
                detectHorizontalDragGestures(
                    onDragEnd = { onScrubSlot(null) },
                    onDragCancel = { onScrubSlot(null) },
                ) { change, _ ->
                    val idx = (change.position.x / size.width * 30f).toInt().coerceIn(0, 29)
                    onScrubSlot(idx)
                }
            },
    ) {
        Box(modifier = staticPlotModifier)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val active = activeDayProvider() ?: return@drawBehind
                    val slotW = size.width / 30f
                    val cx = slotW * (active.slotIdx + 0.5f)
                    drawLine(
                        color = tokens.chartCrosshair.copy(alpha = 0.75f),
                        start = Offset(cx, 4.dp.toPx()),
                        end = Offset(cx, size.height - 4.dp.toPx()),
                        strokeWidth = 1.dp.toPx(),
                    )
                },
        )
    }
}

// =============================================================================
// LAYER B DIALOGS (SAVE RECIPE, QUICK WEIGH-IN)
// =============================================================================

@Composable
private fun SaveMealRecipeDialog(
    meal: CoreFood.Meal,
    onDismiss: () -> Unit,
    onSave: (name: String, servings: Double) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var name by remember(meal.start) {
        mutableStateOf(
            meal.entries.firstOrNull()?.name?.takeIf { it.isNotBlank() }
                ?: formatMealKindLabel(meal.kind).lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) },
        )
    }
    var servingsText by remember { mutableStateOf("1") }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = tokens.contentPrimary,
        unfocusedTextColor = tokens.contentPrimary,
        focusedBorderColor = tokens.contentPrimary,
        unfocusedBorderColor = tokens.borderGridRule,
        focusedLabelColor = tokens.contentSecondary,
        unfocusedLabelColor = tokens.contentTertiary,
        cursorColor = tokens.contentPrimary,
        focusedContainerColor = tokens.surfaceInstrument,
        unfocusedContainerColor = tokens.surfaceInstrument,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.surfaceSlab,
        titleContentColor = tokens.contentPrimary,
        textContentColor = tokens.contentSecondary,
        title = { Text("Save as Recipe", style = GooseType.CardTitle.copy(color = tokens.contentPrimary)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Recipe Name", style = GooseType.MonoCaption) },
                    textStyle = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    singleLine = true,
                    shape = GooseShapes.Card,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = servingsText,
                    onValueChange = { servingsText = it.filter { ch -> ch.isDigit() || ch == '.' }.take(5) },
                    label = { Text("Servings", style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    shape = GooseShapes.Card,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceElevated,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = "Save Recipe",
                    enabled = name.trim().isNotEmpty(),
                    onClick = {
                        val servings = servingsText.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
                        onSave(name.trim(), servings)
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}

@Composable
private fun QuickWeighInDialog(
    initialKg: Double,
    onDismiss: () -> Unit,
    onSave: (Double) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var weightKg by remember(initialKg) { mutableDoubleStateOf((initialKg * 10.0).roundToInt() / 10.0) }
    var text by remember(weightKg) { mutableStateOf(String.format(Locale.US, "%.1f", weightKg)) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = tokens.contentPrimary,
        unfocusedTextColor = tokens.contentPrimary,
        focusedBorderColor = tokens.contentPrimary,
        unfocusedBorderColor = tokens.borderGridRule,
        focusedLabelColor = tokens.contentSecondary,
        unfocusedLabelColor = tokens.contentTertiary,
        cursorColor = tokens.contentPrimary,
        focusedContainerColor = tokens.surfaceInstrument,
        unfocusedContainerColor = tokens.surfaceInstrument,
    )

    fun step(delta: Double) {
        val base = text.replace(',', '.').toDoubleOrNull() ?: weightKg
        val next = ((base + delta).coerceIn(30.0, 250.0) * 10.0).roundToInt() / 10.0
        weightKg = next
        text = String.format(Locale.US, "%.1f", next)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.surfaceSlab,
        titleContentColor = tokens.contentPrimary,
        textContentColor = tokens.contentSecondary,
        title = { Text("Quick Weigh-In", style = GooseType.CardTitle.copy(color = tokens.contentPrimary)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' }.take(6) },
                    label = { Text("Weight (kg)", style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoMetric.copy(color = tokens.contentPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    shape = GooseShapes.Card,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("-0.5" to -0.5, "-0.1" to -0.1, "+0.1" to 0.1, "+0.5" to 0.5).forEach { (label, delta) ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 40.dp)
                                .clip(GooseShapes.Control)
                                .background(tokens.surfaceInstrument)
                                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                                .goosePressable(pressedScale = 0.95f) { step(delta) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceElevated,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.weight(1f),
                )
                val parsed = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it in 30.0..250.0 }
                GoosePrimaryButton(
                    text = "Save Weight",
                    enabled = parsed != null,
                    onClick = { parsed?.let(onSave) },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}
