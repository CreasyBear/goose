package com.noop.corebridge

import com.noop.core.CoreRuntime
import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.readmodel.CoreFoodEntryView
import com.noop.readmodel.CoreFoodItemView
import com.noop.readmodel.CoreFoodMealView
import com.noop.readmodel.DietPlanProjection
import com.noop.readmodel.DietPlanReceipt
import com.noop.readmodel.DietPlanRequest
import com.noop.readmodel.DietComponent
import com.noop.readmodel.DietNutrient
import com.noop.readmodel.DietQualityProjection
import com.noop.readmodel.DietScorePart
import com.noop.readmodel.ScoreGap
import com.noop.readmodel.DietQualityRequest
import com.noop.readmodel.FoodCaptureProjection
import com.noop.readmodel.FoodCaptureRequest
import com.noop.readmodel.FoodCommitRequest
import com.noop.readmodel.FoodDayProjection
import com.noop.readmodel.FoodDayRequest
import com.noop.readmodel.FoodBurnPoint
import com.noop.readmodel.FoodEnergyTimeline
import com.noop.readmodel.FoodEnergyProjection
import com.noop.readmodel.FoodEnergyRequest
import com.noop.readmodel.FoodEnergyWindow
import com.noop.readmodel.FoodMealSummary
import com.noop.readmodel.FoodSettingChange
import com.noop.readmodel.FoodSettingReceipt
import com.noop.readmodel.FoodSettingsProjection
import com.noop.readmodel.FoodSettingsRequest
import com.noop.readmodel.FoodWeekProjection
import com.noop.readmodel.FoodWeekRequest
import com.noop.readmodel.MealAction
import com.noop.readmodel.MealActionReceipt
import com.noop.readmodel.MealActionRequest
import com.noop.readmodel.MealDetailProjection
import com.noop.readmodel.MealDetailRequest
import com.noop.readmodel.MealEditProjection
import com.noop.readmodel.MealEditReceipt
import com.noop.readmodel.MealEditRequest
import com.noop.readmodel.MealReceipt
import com.noop.readmodel.NoteCommitRequest
import com.noop.readmodel.NoteReceipt
import com.noop.readmodel.PlanChange
import com.noop.readmodel.QuickNoteProjection
import com.noop.readmodel.QuickNoteRequest
import com.noop.readmodel.RankedFoodIds
import com.noop.readmodel.VersionedMealChange
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAdjusters
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Typed `:core-bridge` adapter for all 10 Android Food read projections and 6 admitted write
 * commands (`P3-W1-C`, `P3-P4-INTERFACE-SPEC.md` lines 494-540, `w5-supervisor-fix-contracts.md` §3).
 *
 * Contract invariants:
 * - Composes existing admitted `CoreRuntime` selectors (`food.*`, `food.plan*`, `energy.*`,
 *   `goose.foodDay`, `goose.foodTargets`, `read.body`, `body.snapshot`, `biohack.doseWrite`,
 *   `biohack.mealDoses`, `pk.catalog`, `biohack.undo`) with zero new JNI ops.
 * - Rethrows [CancellationException] immediately; never replaces guarded blocks with plain `runCatching`.
 * - Separates admission `generation` validation ([hostGenerationProvider]) from data `sourceRevision`
 *   validation: every read returns [currentRevision] in `sourceRevision` and every write validates
 *   `expectedRevision` against that exact same revision counter.
 * - Uses catalogue or explicit nutrition, never treats `otherKcal` intake as burn,
 *   always attaches `zone` + `nowEpochSec` + admitted `dbPath` to meal writes, checks `dosesSettled`,
 *   and fails closed when durable plan/weight/settings writers are unbound.
 */
public object FoodAdapter {

    public data class HostSettingsSnapshot(
        val consent: Boolean = false,
        val metric: Boolean = true,
        val pinnedNutrients: List<String> = DEFAULT_PINNED_NUTRIENTS,
        val countries: List<String> = listOf("DE", "US"),
        val online: Boolean = false,
        val estimates: Boolean = false,
        val writeBack: Boolean = false,
    )

    public data class StagedCaptureLine(
        val lineId: String,
        val name: String,
        val itemJson: String? = null,
        val grams: Double? = null,
        val portionLabel: String? = null,
        val kcal: Double? = null,
        val proteinG: Double? = null,
        val carbsG: Double? = null,
        val fatG: Double? = null,
        val mealSlot: String? = null,
        val origin: String = "search",
        val itemId: String? = null,
    )

    public data class NoteDraftCandidate(
        val itemId: String,
        val kind: String,
        val label: String,
        val kcal: Double? = null,
        val proteinG: Double? = null,
        val carbsG: Double? = null,
        val fatG: Double? = null,
        val epochSec: Long? = null,
        val itemJson: String? = null,
        val grams: Double? = null,
        val compoundId: String? = null,
        val doseAmount: Double? = null,
        val doseUnit: String? = null,
    )

    public data class MealEditDraft(
        val draftId: String,
        val mealId: String,
        val grams: Double? = null,
        val atEpochSec: Long? = null,
        val mealSlot: String? = null,
        val changeMealSlot: Boolean = false,
        val wallTimeText: String? = null,
    )

    public val DEFAULT_PINNED_NUTRIENTS: List<String> = listOf(
        "fiber_g",
        "sodium_mg",
        "potassium_mg",
        "saturated_fat_g",
        "sugars_g",
        "iron_mg",
    )

    private const val AHEI_MINIMUM_DAYS: Int = 5
    private const val NUTRIENT_WEEK_NEEDED_DEFAULT: Int = 4
    private const val GOOSE_DAY_SECONDS: Long = 86_400L

    @Volatile
    public var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @Volatile
    public var runtimeAvailable: () -> Boolean = { CoreRuntime.available }

    // The app owns the journal file gate. Calls that may open it run on its Swift side.
    @Volatile
    public var journalGate: ((() -> String?) -> String?)? = null

    private val journalMealOps = setOf("food.logCart", "food.quick", "food.edit", "food.delete", "food.copy",
        "food.restore", "food.revertEdit", "food.takeBack")

    private fun callRuntime(op: String, args: String): String? {
        if (!op.startsWith("biohack.") && op !in journalMealOps) return CoreRuntime.call(op, args)
        val gate = journalGate ?: throw AdapterFailure(CoreStoreError.Unavailable)
        return gate {
            val ticket = CoreRuntime.BiohackAdmission.currentTicket() ?: throw AdapterFailure(CoreStoreError.Refused)
            verifyGeneration(ticket.expectedGeneration)
            CoreRuntime.call(op, args)
        }
    }

    @Volatile
    public var runtimeCall: (op: String, argsJson: String) -> String? = ::callRuntime

    @Volatile
    public var hostPlanReader: ((sessionId: String) -> String?)? = null

    @Volatile
    public var hostFixedGoalReader: ((sessionId: String) -> Double?)? = null

    @Volatile
    public var hostPlanWriter: ((sessionId: String, planJson: String?) -> Boolean)? = null

    @Volatile
    public var hostSettingsReader: ((sessionId: String) -> HostSettingsSnapshot)? = null

    @Volatile
    public var hostSettingsWriter: ((sessionId: String, next: HostSettingsSnapshot) -> Boolean)? = null

    @Volatile
    public var hostWeightWriter: ((sessionId: String, dayISO: String, kg: Double) -> Boolean)? = null

    @Volatile
    public var hostJournalPathProvider: ((sessionId: String) -> String?)? = null

    @Volatile
    public var hostGenerationProvider: (() -> Long)? = null

    private data class CachedCatalogueItem(
        val view: CoreFoodItemView,
        val rawJson: String,
    )

    private val writeMutex = Mutex()
    private val revisionCounter = AtomicLong(1L)
    private val catalogueItemsById = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, CachedCatalogueItem>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedCatalogueItem>): Boolean = size > 256
        },
    )
    private val stagedPlanDrafts = ConcurrentHashMap<String, String>()
    private val stagedCaptureDrafts = ConcurrentHashMap<String, List<StagedCaptureLine>>()
    private val stagedNoteDrafts = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, List<NoteDraftCandidate>>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<NoteDraftCandidate>>): Boolean = size > 64
        },
    )
    private fun noteKey(sessionId: String, generation: Long, dayISO: String, draftId: String): String =
        "$sessionId:$generation:$dayISO:$draftId"
    private val stagedMealEditDrafts = ConcurrentHashMap<String, MealEditDraft>()
    private val settingDrafts = ConcurrentHashMap<String, String>()

    private val commitReplays = ConcurrentHashMap<String, MealReceipt>()
    private val noteReplays = ConcurrentHashMap<String, NoteReceipt>()
    private val editReplays = ConcurrentHashMap<String, MealEditReceipt>()
    private val actionReplays = ConcurrentHashMap<String, MealActionReceipt>()
    private val planReplays = ConcurrentHashMap<String, DietPlanReceipt>()
    private val settingReplays = ConcurrentHashMap<String, FoodSettingReceipt>()

    public fun currentRevision(): Long = revisionCounter.get()

    public fun stageFoodCaptureDraft(draftId: String, lines: List<StagedCaptureLine>) {
        if (draftId.isNotBlank()) stagedCaptureDrafts[draftId] = lines.toList()
    }

    public fun stageCaptureDraft(draftId: String, lines: List<StagedCaptureLine>) {
        stageFoodCaptureDraft(draftId, lines)
    }

    /**
     * Parses and stages an encoded capture payload (`item:<id>;grams:<g>` or
     * `quick:<name>;kcal:<kcal>;protein:<p>;carbs:<c>;fat:<f>;grams:<g>`).
     * Never fabricates calories; unresolved items without explicit positive `kcal` are rejected.
     */
    public fun stageFoodCaptureDraft(draftId: String, payload: String): List<StagedCaptureLine> {
        stagedCaptureDrafts.remove(draftId)
        val parsed = parseEncodedCaptureLines(payload, fallbackLineIds = emptyList()).map(::validateCaptureLine)
        if (draftId.isNotBlank()) {
            stagedCaptureDrafts[draftId] = parsed
        }
        return parsed
    }

    public fun stageNoteDraft(draftId: String, items: List<NoteDraftCandidate>) {
        if (draftId.isNotBlank()) stagedNoteDrafts[draftId] = items.toList()
    }

    public fun stageMealEditDraft(draft: MealEditDraft) {
        if (draft.draftId.isNotBlank()) stagedMealEditDrafts[draft.draftId] = draft
    }

    /**
     * Parses and stages an encoded `MealEditPage` payload (`mealId=<id>;grams=<g>;time=<HH:mm>;slot=<Slot>`
     * or single-field `grams:<g>`, `time:<HH:mm>`, `slot:<Slot>`).
     */
    public fun stageMealEditDraft(
        draftId: String,
        payload: String,
        dayISO: String? = null,
        zoneID: String? = null,
    ): MealEditDraft {
        stagedMealEditDrafts.remove(draftId)
        val day = dayISO?.takeIf { it.isNotBlank() }?.let(::requireIsoDate)
        val zone = zoneID?.takeIf { it.isNotBlank() }?.let(::requireZone)
        val draft = parseMealEditPayload(
            draftId = draftId,
            rawPayload = payload,
            fallbackMealId = "",
            day = day,
            zone = zone,
        )
        if (draft.grams?.let { it !in 1.0..5_000.0 } == true ||
            draft.wallTimeText?.let { !STRICT_24H_TIME_REGEX.matches(it) } == true ||
            (draft.atEpochSec == null && draft.grams == null && draft.wallTimeText == null && !draft.changeMealSlot)) {
            throw AdapterFailure(CoreStoreError.Invalid)
        }
        if (draftId.isNotBlank()) {
            stagedMealEditDrafts[draftId] = draft
        }
        return draft
    }

    public fun stagePlanDraft(draftId: String, planJson: String?) {
        if (draftId.isNotBlank()) {
            stagedPlanDrafts[draftId] = planJson ?: "__END_PLAN__"
        }
    }

    public fun stageSettingDraft(draftId: String, payloadJson: String) {
        if (draftId.isNotBlank()) settingDrafts[draftId] = payloadJson
    }

    public fun resetForTest() {
        revisionCounter.set(1L)
        catalogueItemsById.clear()
        stagedPlanDrafts.clear()
        stagedCaptureDrafts.clear()
        stagedNoteDrafts.clear()
        stagedMealEditDrafts.clear()
        settingDrafts.clear()
        commitReplays.clear()
        noteReplays.clear()
        editReplays.clear()
        actionReplays.clear()
        planReplays.clear()
        settingReplays.clear()
        ioDispatcher = Dispatchers.IO
        runtimeAvailable = { CoreRuntime.available }
        runtimeCall = ::callRuntime
        hostPlanReader = null
        hostFixedGoalReader = null
        hostPlanWriter = null
        hostSettingsReader = null
        hostSettingsWriter = null
        hostWeightWriter = null
        hostJournalPathProvider = null
        hostGenerationProvider = null
    }

    // -------------------------------------------------------------------------
    // 10 Read Projections
    // -------------------------------------------------------------------------

    public suspend fun foodDay(
        request: FoodDayRequest,
        profile: EnergyProfile? = null,
    ): Result<FoodDayProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { day, zone ->
            if (request.throughSec < request.fromSec) throw AdapterFailure(CoreStoreError.Invalid)
            val dayJson = readDayWithIntakes(request.sessionId, request.dayISO)
            if ((dayJson.optNonBlank("day") ?: request.dayISO) != request.dayISO) throw AdapterFailure(CoreStoreError.Decode)
            val parsedMeals = parseMeals(request.dayISO, dayJson)
                .sortedWith(compareBy<ScopedMeal> { it.view.start }.thenBy { it.scopedId })
            val dayTotals = parseNumbers(dayJson.optJSONObject("totals"))
            val hasMeals = parsedMeals.isNotEmpty()
            val proteinG = dayTotals["protein_g"]
                ?: parsedMeals.mapNotNull { it.view.totals["protein_g"] }.takeIf { it.isNotEmpty() }?.sum()

            val complete = callOptional("food.planDayComplete", JSONObject().put("day", request.dayISO))
                ?.optBoolean("complete", false) ?: false

            val energyDetail = callOptional(
                "energy.detail",
                energyArgs(profile).put("day", request.dayISO).put("comparison", "sevenDay"),
            )?.takeIf { detail ->
                (detail.optNonBlank("day") ?: request.dayISO) == request.dayISO &&
                    (detail.optJSONObject("selected")?.optNonBlank("day") ?: request.dayISO) == request.dayISO
            }
            val energyPlan = callOptional("energy.plan", energyArgs(profile))
            val elapsed = energyTimeline(energyDetail, request.fromSec, request.throughSec, request.nowSec, request.bedtimeSec)
            val timeline = if (profile?.complete == true && elapsed.totalKcal == null && elapsed.cutoffSec == elapsed.dayEndSec) {
                // An older day may be outside the detail history. A dated total never supplies a curve.
                elapsed.copy(totalKcal = datedBurn(request.dayISO, profile, energyPlan))
            } else elapsed
            val energyKcal = intakeThrough(dayJson, parsedMeals, timeline.cutoffSec)
            val goals = readFoodGoals(request.sessionId)
            val goalKcal = resolveDayGoalKcal(goals, request.dayISO, energyPlan)

            // Blocker #23: Never spread otherKcal (other intake!) as energy burned.
            val dayStartEpochSec = timeline.dayStartSec
            val gooseFood = if (hasMeals || energyDetail != null) {
                callGooseFoodDaySnapshot(
                    day = day,
                    dayStartEpochSec = dayStartEpochSec,
                    nowSec = request.nowSec,
                    zone = zone,
                    meals = parsedMeals,
                )
            } else {
                null
            }

            val traceAxes = buildDayTrace(
                timeline = timeline,
                meals = parsedMeals,
                legacyDetail = energyDetail.takeUnless { it.hasElapsed() || it?.optJSONObject("selected")?.optString("source") == "profileOnly" },
                gooseFoodSnapshot = gooseFood,
            )

            val missing = ArrayList<String>(3)
            if (!hasMeals) missing.add("no_meals")
            if (timeline.totalKcal == null && traceAxes.burned.all { it == null }) {
                missing.add("no_burn")
                if (profile?.complete != true) missing.add("missing_energy_profile")
            }
            if (goalKcal == null) missing.add("no_target")

            val sourceTag = if (isSampleSession(request.sessionId)) {
                "sample"
            } else {
                dayJson.optNonBlank("otherSource")
                    ?: energyDetail?.optJSONObject("selected")?.optNonBlank("source")
                    ?: "core"
            }

            val fedState = sampleFedStateFromSnapshot(gooseFood, traceAxes.epochs, timeline.cutoffSec ?: request.nowSec)
                ?: traceAxes.epochs.map { null }

            val mealSummaries = parsedMeals.map { meal ->
                val entries = meal.view.entries
                val latestEntrySec = entries.maxOfOrNull { it.loggedAt }?.takeIf { it > 0L } ?: meal.view.start
                val title = formatMealSummaryTitle(meal.view.kind, entries)
                val totals = meal.view.totals
                val kcal = (totals["energy_kcal"] ?: entries.sumOf { it.totals["energy_kcal"] ?: 0.0 })
                    .takeIf { it.isFinite() } ?: 0.0
                val p = (totals["protein_g"] ?: entries.mapNotNull { it.totals["protein_g"] }.takeIf { it.isNotEmpty() }?.sum())
                    ?.takeIf { it.isFinite() }
                val c = (totals["carbs_g"] ?: entries.mapNotNull { it.totals["carbs_g"] }.takeIf { it.isNotEmpty() }?.sum())
                    ?.takeIf { it.isFinite() }
                val f = (totals["fat_g"] ?: entries.mapNotNull { it.totals["fat_g"] }.takeIf { it.isNotEmpty() }?.sum())
                    ?.takeIf { it.isFinite() }
                FoodMealSummary(
                    id = meal.scopedId,
                    title = title,
                    epochSec = latestEntrySec,
                    kcal = kcal,
                    proteinG = p,
                    carbsG = c,
                    fatG = f,
                    slot = meal.view.kind.takeIf { it.isNotBlank() },
                )
            }

            val activeUndoTokens = readUndoTokens(request.sessionId, request.dayISO, dayJson)

            FoodDayProjection(
                generation = request.generation,
                sourceRevision = currentRevision(),
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = sourceTag,
                missingReasons = missing,
                mealIds = parsedMeals.map { it.scopedId },
                energyKcal = energyKcal,
                proteinG = proteinG,
                goalKcal = goalKcal,
                hasDietPlan = goals.plan != null,
                mealTimesSec = mealSummaries.map { it.epochSec.takeIf { ts -> ts > 0L } },
                fedState = fedState,
                traceEpochSec = traceAxes.epochs,
                eatenKcal = traceAxes.eaten,
                burnedKcal = traceAxes.burned,
                complete = complete,
                undoTokens = activeUndoTokens,
                meals = mealSummaries,
                timeline = timeline,
            )
        }

    public suspend fun foodCapture(
        request: FoodCaptureRequest,
        sampleItems: List<CoreFoodItemView> = emptyList(),
    ): Result<FoodCaptureProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { day, _ ->
            if (isSampleSession(request.sessionId)) {
                // Keep the fixture out of the live search cache, including on empty searches and misses.
                val query = request.query.orEmpty().trim()
                val items = sampleItems.filter {
                    it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
                }
                val future = (request.selectedEpochSec ?: request.nowSec) > request.nowSec + 60
                return@guardedRead FoodCaptureProjection(
                    generation = request.generation, sourceRevision = currentRevision(),
                    dayISO = request.dayISO, zoneID = request.zoneID, source = "sample",
                    missingReasons = if (items.isEmpty()) listOf("no_search_matches") else emptyList(),
                    draftId = if (request.stagedLineIds.isEmpty()) null else "capture:sample:" + request.dayISO,
                    barcode = null, requiresConsent = false,
                    canSubmit = !future && items.any { it.id == request.entryId },
                    rankedIds = RankedFoodIds(items.map { it.id to it }),
                    portionsG = items.map { it.servingG }, sources = items.map { "sample" },
                    warnings = if (future) listOf("sample_session_isolated", "future_timestamp") else listOf("sample_session_isolated"),
                )
            }
            callOptional("food.prepare", JSONObject())
            val settings = readHostSettings(request.sessionId)
            val effectiveConsent = request.consent && settings.consent
            val warnings = ArrayList<String>(2)
            val missing = ArrayList<String>(2)
            var requiresConsent = false
            var resolvedBarcode: String? = null

            data class RankedRow(val id: String, val portionG: Double?, val source: String)
            val ranked = ArrayList<RankedRow>()

            val rawQuery = request.query?.trim().orEmpty()
            val barcodeQuery = if (rawQuery.startsWith("barcode:", ignoreCase = true)) {
                rawQuery.removePrefix("barcode:").removePrefix("BARCODE:").trim()
            } else {
                null
            }

            if (!barcodeQuery.isNullOrEmpty()) {
                resolvedBarcode = barcodeQuery
                val localHit = callOptional("food.barcode", JSONObject().put("code", barcodeQuery))
                    ?.let(::parseAndCacheItem)
                    ?.takeIf { it.id.isNotBlank() }
                if (localHit != null) {
                    ranked.add(RankedRow(localHit.id, localHit.servingG ?: 100.0, localHit.source.ifBlank { "local" }))
                } else if (effectiveConsent && settings.online) {
                    val onlineHit = callOptional(
                        "food.onlineBarcode",
                        JSONObject().put("code", barcodeQuery).put("language", Locale.US.language),
                    )?.let(::parseAndCacheItem)?.takeIf { it.id.isNotBlank() }
                    if (onlineHit != null) {
                        ranked.add(RankedRow(onlineHit.id, onlineHit.servingG ?: 100.0, "online"))
                    } else {
                        missing.add("barcode_not_found")
                    }
                } else {
                    requiresConsent = !effectiveConsent
                    missing.add(if (requiresConsent) "online_consent_required" else "barcode_not_found")
                }
            } else if (rawQuery.isNotEmpty()) {
                val searchJson = callOptional("food.search", JSONObject().put("query", rawQuery).put("limit", 40))
                val localItems = parseAndCacheItemList(searchJson?.optJSONArray("items"))
                localItems.forEach { item ->
                    ranked.add(RankedRow(item.id, item.defaultGrams, item.source.ifBlank { "local" }))
                }
                if (localItems.isEmpty()) {
                    if (effectiveConsent && settings.online) {
                        val onlineJson = callOptional(
                            "food.onlineSearch",
                            JSONObject()
                                .put("query", rawQuery)
                                .put("countries", JSONArray(settings.countries))
                                .put("language", Locale.US.language),
                        )
                        val onlineItems = parseAndCacheItemList(onlineJson?.optJSONArray("items"))
                        onlineItems.forEach { item ->
                            ranked.add(RankedRow(item.id, item.servingG ?: 100.0, "online"))
                        }
                        if (onlineItems.isEmpty()) missing.add("no_search_matches")
                    } else {
                        requiresConsent = !effectiveConsent && settings.online
                        missing.add("no_search_matches")
                    }
                }
            } else {
                val seen = HashSet<String>()

                // DC-P3FBW-058: Rank 14-day history + recents by frequency descending, then recency descending,
                // remembering the most recently logged gram portion for each food ID.
                data class FreqStat(var count: Int, var latestAt: Long, var latestGrams: Double?)
                val statsById = HashMap<String, FreqStat>()
                for (offset in 0L..14L) {
                    val histIso = day.minusDays(offset).toString()
                    val histDay = callOptional("food.day", JSONObject().put("day", histIso)) ?: continue
                    for (meal in parseMeals(histIso, histDay)) {
                        for (entry in meal.view.entries) {
                            val fid = entry.foodId?.takeIf { it.isNotBlank() } ?: continue
                            val cur = statsById[fid]
                            val g = entry.grams?.takeIf { it.isFinite() && it > 0.0 }
                            if (cur == null) {
                                statsById[fid] = FreqStat(1, entry.loggedAt, g)
                            } else {
                                cur.count += 1
                                if (entry.loggedAt >= cur.latestAt) {
                                    cur.latestAt = entry.loggedAt
                                    if (g != null) cur.latestGrams = g
                                }
                            }
                        }
                    }
                }

                val recentRows = ArrayList<Pair<CoreFoodItemView, Double?>>()
                val recentsArr = callOptional("food.recents", JSONObject())?.optJSONArray("items")
                if (recentsArr != null) {
                    for (i in 0 until recentsArr.length()) {
                        val row = recentsArr.optJSONObject(i) ?: continue
                        val item = row.optJSONObject("item")?.let(::parseAndCacheItem)?.takeIf { it.id.isNotBlank() } ?: continue
                        recentRows.add(item to (row.optFiniteDouble("lastGrams") ?: item.servingG))
                    }
                }
                val recentGramsById = recentRows.toMap().mapKeys { it.key.id }

                statsById.entries
                    .sortedWith(compareByDescending<Map.Entry<String, FreqStat>> { it.value.count }.thenByDescending { it.value.latestAt })
                    .forEach { (fid, stat) ->
                        if (seen.add(fid)) {
                            val portion = stat.latestGrams ?: recentGramsById[fid] ?: 100.0
                            ranked.add(RankedRow(fid, portion, "frequent"))
                        }
                    }

                val habitJson = callOptional(
                    "food.habit",
                    JSONObject().put("day", request.dayISO).put("now", request.nowSec),
                )
                parseEntryList(habitJson?.optJSONArray("entries")).forEach { entry ->
                    val id = entry.foodId?.takeIf { it.isNotBlank() } ?: entry.id
                    if (id.isNotBlank() && seen.add(id)) {
                        ranked.add(RankedRow(id, entry.grams ?: 100.0, "habit"))
                    }
                }
                for ((item, lastGrams) in recentRows) {
                    if (seen.add(item.id)) {
                        ranked.add(RankedRow(item.id, lastGrams ?: item.servingG ?: 100.0, "recent"))
                    }
                }
                parseAndCacheItemList(callOptional("food.favourites", JSONObject())?.optJSONArray("items")).forEach { item ->
                    if (item.id.isNotBlank() && seen.add(item.id)) {
                        ranked.add(RankedRow(item.id, item.servingG ?: 100.0, "favourite"))
                    }
                }
                parseAndCacheItemList(callOptional("food.own", JSONObject())?.optJSONArray("items")).forEach { item ->
                    if (item.id.isNotBlank() && seen.add(item.id)) {
                        ranked.add(RankedRow(item.id, item.servingG ?: 100.0, "own"))
                    }
                }
                if (ranked.isEmpty()) missing.add("empty_catalogue")
            }

            val selectedEpochSec = request.selectedEpochSec
            if (selectedEpochSec != null && selectedEpochSec > request.nowSec + 60L) {
                warnings.add("future_timestamp")
            }

            val reqEntryId = request.entryId
            val stagedIds = request.stagedLineIds
            val draftId = reqEntryId?.takeIf { it.isNotBlank() }
                ?: if (stagedIds.isNotEmpty()) "capture:${request.sessionId}:${request.dayISO}" else null
            val staged = draftId?.let { stagedCaptureDrafts[it] }.orEmpty()
            val hasResolvableEntry = !reqEntryId.isNullOrBlank() &&
                lookupCatalogueItem(reqEntryId)?.view?.captureKcal != null
            val canSubmit = (if (stagedIds.isEmpty()) hasResolvableEntry else stagedIds.all { id ->
                staged.any { it.lineId == id } || lookupCatalogueItem(id)?.view?.captureKcal != null
            }) &&
                "future_timestamp" !in warnings

            val resolved = ranked.map { it.id to lookupCatalogueItem(it.id)?.view }
            FoodCaptureProjection(
                generation = request.generation,
                sourceRevision = currentRevision(),
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = "core",
                missingReasons = missing,
                draftId = draftId,
                barcode = resolvedBarcode,
                requiresConsent = requiresConsent,
                canSubmit = canSubmit,
                rankedIds = RankedFoodIds(resolved),
                portionsG = ranked.mapIndexed { index, row ->
                    if (resolved[index].second?.portionTotals != null) null else row.portionG
                },
                sources = ranked.map { it.source },
                warnings = warnings,
            )
        }

    public suspend fun quickNote(request: QuickNoteRequest): Result<QuickNoteProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { day, zone ->
            if (request.captureEpochSec < 0L) throw AdapterFailure(CoreStoreError.Invalid)
            val reqText = request.text
            val reqDraftId = request.draftId
            val reqAttachmentId = request.attachmentId
            val noteText = reqText?.trim().orEmpty()
            val resolvedDraftId = reqDraftId?.takeIf { it.isNotBlank() }
                ?: if (noteText.isNotEmpty() || !reqAttachmentId.isNullOrBlank()) {
                    "note:${request.sessionId}:${request.dayISO}:${request.captureEpochSec}"
                } else {
                    null
                }

            val scopedKey = resolvedDraftId?.let { noteKey(request.sessionId, request.generation, request.dayISO, it) }
            // An edited note invalidates its previous candidates even if the new parse fails.
            if (scopedKey != null && reqText != null) {
                stagedNoteDrafts.remove(scopedKey)
                reqDraftId?.let { stagedNoteDrafts.remove(it) }
            }
            val review = when {
                reqText != null -> {
                    if (noteText.isNotEmpty()) {
                        val captured = Instant.ofEpochSecond(request.captureEpochSec).atZone(zone)
                        val local = day.atTime(captured.toLocalTime())
                        val offset = zone.rules.getValidOffsets(local).singleOrNull()
                            ?: throw AdapterFailure(CoreStoreError.Invalid)
                        parseOfflineQuickNoteCandidates(noteText, local.toEpochSecond(offset))
                    } else {
                        NoteReview(emptyList())
                    }
                }
                scopedKey != null -> NoteReview(stagedNoteDrafts[scopedKey] ?: stagedNoteDrafts[reqDraftId.orEmpty()].orEmpty())
                else -> NoteReview(emptyList())
            }

            // An incomplete review may show suggestions, but even a direct confirmation
            // of a recognised ID must not be able to write a subset of that note.
            val candidates = review.candidates
            val complete = candidates.isNotEmpty() && review.unrecognised.isEmpty()
            if (scopedKey != null && reqText != null && complete) stagedNoteDrafts[scopedKey] = candidates

            val missing = ArrayList<String>(1)
            if (candidates.isEmpty()) {
                missing.add(if (noteText.isEmpty() && reqAttachmentId.isNullOrBlank()) "empty_note" else "no_recognised_items")
            }

            QuickNoteProjection(
                generation = request.generation,
                sourceRevision = currentRevision(),
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = if (isSampleSession(request.sessionId)) "sample" else "offline_parser",
                missingReasons = missing,
                draftId = resolvedDraftId,
                note = noteText,
                canSubmit = complete,
                itemIds = candidates.map { it.itemId },
                itemKinds = candidates.map { it.kind },
                evidenceLabels = candidates.map { it.label },
                unrecognised = review.unrecognised,
            )
        }

    public suspend fun mealEdit(request: MealEditRequest): Result<MealEditProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { _, _ ->
            if (request.mealId.isBlank()) throw AdapterFailure(CoreStoreError.Invalid)
            if (request.expectedRevision != 0L) checkExpectedRevision(request.expectedRevision)

            val dayJson = callRequired("food.day", JSONObject().put("day", request.dayISO))
            val meals = parseMeals(request.dayISO, dayJson)
            val resolvedLookup = resolveTargetEntry(meals, request.mealId)

            val reqGrams = request.grams
            val reqKcal = request.kcal
            val reqInstantSec = request.instantSec
            val fieldErrors = ArrayList<String>(3)
            if (reqGrams != null && (!reqGrams.isFinite() || reqGrams <= 0.0 || reqGrams > 5_000.0)) {
                fieldErrors.add("invalid_grams")
            }
            if (reqKcal != null && (!reqKcal.isFinite() || reqKcal < 0.0 || reqKcal > 20_000.0)) {
                fieldErrors.add("invalid_kcal")
            }
            if (reqInstantSec != null && reqInstantSec <= 0L) {
                fieldErrors.add("invalid_time")
            }

            if (resolvedLookup.ambiguousGroup) {
                fieldErrors.add("ambiguous_entry_selection")
                return@guardedRead MealEditProjection(
                    generation = request.generation,
                    sourceRevision = currentRevision(),
                    dayISO = request.dayISO,
                    zoneID = request.zoneID,
                    source = if (isSampleSession(request.sessionId)) "sample" else "core",
                    missingReasons = listOf("ambiguous_entry_selection"),
                    mealId = request.mealId,
                    revision = currentRevision(),
                    title = "",
                    kcal = null,
                    fieldErrors = fieldErrors,
                )
            }

            val targetEntry = resolvedLookup.entry
            if (targetEntry == null) {
                return@guardedRead MealEditProjection(
                    generation = request.generation,
                    sourceRevision = currentRevision(),
                    dayISO = request.dayISO,
                    zoneID = request.zoneID,
                    source = if (isSampleSession(request.sessionId)) "sample" else "core",
                    missingReasons = listOf("meal_not_found"),
                    mealId = request.mealId,
                    revision = currentRevision(),
                    title = "",
                    kcal = null,
                    fieldErrors = fieldErrors,
                )
            }

            val per100Kcal = targetEntry.per100g?.get("energy_kcal")
            val computedKcal = when {
                reqGrams != null && targetEntry.canWeighRecipe -> targetEntry.totals["energy_kcal"]
                reqGrams != null && per100Kcal == null -> {
                    fieldErrors.add("missing_portion_nutrition")
                    targetEntry.totals["energy_kcal"]
                }
                reqGrams != null && per100Kcal != null && reqGrams in 1.0..5_000.0 -> per100Kcal * reqGrams / 100.0
                reqKcal != null && reqKcal.isFinite() && reqKcal >= 0.0 -> reqKcal
                else -> targetEntry.totals["energy_kcal"]
            }

            MealEditProjection(
                generation = request.generation,
                sourceRevision = currentRevision(),
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = if (isSampleSession(request.sessionId)) "sample" else "core",
                missingReasons = emptyList(),
                mealId = targetEntry.id,
                revision = currentRevision(),
                title = targetEntry.name,
                kcal = computedKcal,
                fieldErrors = fieldErrors,
            )
        }

    public suspend fun mealDetail(request: MealDetailRequest): Result<MealDetailProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { day, _ ->
            if (request.mealId.isBlank()) throw AdapterFailure(CoreStoreError.Invalid)
            val dayJson = callRequired("food.day", JSONObject().put("day", request.dayISO))
            val meals = parseMeals(request.dayISO, dayJson)
            val matchedMeal = findMeal(meals, request.mealId)

            if (matchedMeal == null) {
                return@guardedRead MealDetailProjection(
                    generation = request.generation,
                    sourceRevision = currentRevision(),
                    dayISO = request.dayISO,
                    zoneID = request.zoneID,
                    source = if (isSampleSession(request.sessionId)) "sample" else "core",
                    missingReasons = listOf("meal_not_found"),
                    mealId = request.mealId,
                    title = "",
                    kcal = null,
                    proteinG = null,
                    entryIds = emptyList(),
                    historyIds = emptyList(),
                    channels = emptyList(),
                    capabilities = emptyList(),
                )
            }

            val entries = matchedMeal.view.entries
            val missing = ArrayList<String>(2)

            // Resolve unambiguous item history across prior 14 days (DC-P3FBW-540).
            val historyIds = resolveMealHistoryIds(
                anchorDay = day,
                entries = entries,
                requestedItemId = request.itemId,
                missingOut = missing,
            )

            val totals = matchedMeal.view.totals
            val kcal = (totals["energy_kcal"] ?: entries.sumOf { it.totals["energy_kcal"] ?: 0.0 })
                .takeIf { it.isFinite() }
            val proteinG = (totals["protein_g"] ?: entries.sumOf { it.totals["protein_g"] ?: 0.0 })
                .takeIf { it.isFinite() }
            val carbsG = (totals["carbs_g"] ?: entries.sumOf { it.totals["carbs_g"] ?: 0.0 })
                .takeIf { it.isFinite() }
            val fatG = (totals["fat_g"] ?: entries.sumOf { it.totals["fat_g"] ?: 0.0 })
                .takeIf { it.isFinite() }
            val fiberG = (totals["fiber_g"] ?: entries.mapNotNull { it.totals["fiber_g"] }.takeIf { it.isNotEmpty() }?.sum())
                ?.takeIf { it.isFinite() }
            val caffeineMg = (totals["caffeine_mg"] ?: entries.mapNotNull { it.totals["caffeine_mg"] }.takeIf { it.isNotEmpty() }?.sum())
                ?.takeIf { it.isFinite() }
            val alcoholG = (totals["alcohol_g"] ?: entries.mapNotNull { it.totals["alcohol_g"] }.takeIf { it.isNotEmpty() }?.sum())
                ?.takeIf { it.isFinite() }

            val title = formatMealSummaryTitle(matchedMeal.view.kind, entries)

            val capabilities = buildList {
                add("edit")
                add("repeat")
                add("copy")
                if (entries.isNotEmpty()) add("recipe")
                add("delete")
            }

            MealDetailProjection(
                generation = request.generation,
                sourceRevision = currentRevision(),
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = if (isSampleSession(request.sessionId)) "sample" else "core",
                missingReasons = missing,
                mealId = matchedMeal.scopedId,
                title = title,
                kcal = kcal,
                proteinG = proteinG,
                entryIds = entries.map { it.id },
                historyIds = historyIds,
                channels = listOf(kcal, proteinG, carbsG, fatG, fiberG, caffeineMg, alcoholG),
                capabilities = capabilities,
            )
        }

    // Subtract on the local wall clock so DST changes do not move the 04:00 boundary.
    private fun logicalFoodDay(epoch: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochSecond(epoch).atZone(zone).toLocalDateTime().minusHours(4).toLocalDate()

    public suspend fun foodWeek(
        request: FoodWeekRequest,
        profile: EnergyProfile? = null,
    ): Result<FoodWeekProjection, CoreStoreError> = readFoodWindow(request, profile, null)

    /** Rolling Energy comparisons share Food week's dated intake and elapsed expenditure reads. */
    public suspend fun foodEnergyHistory(
        request: FoodEnergyRequest,
        window: FoodEnergyWindow,
        profile: EnergyProfile? = null,
    ): Result<FoodWeekProjection, CoreStoreError> {
        if (window == FoodEnergyWindow.Day) return Result.Err(CoreStoreError.Invalid)
        return readFoodWindow(
            FoodWeekRequest(request.generation, request.sessionId, request.sourceRevision, request.nowSec,
                request.dayISO, request.zoneID, calendarWeek = false),
            profile, window,
        )
    }

    private suspend fun readFoodWindow(
        request: FoodWeekRequest,
        profile: EnergyProfile?,
        energyWindow: FoodEnergyWindow?,
    ): Result<FoodWeekProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { selectedDay, zone ->
            val history = energyWindow != null
            if (history) checkExpectedRevision(request.sourceRevision)
            val count = energyWindow?.days ?: 7
            fun dates(anchor: LocalDate): List<LocalDate> {
                val first = if (request.calendarWeek) anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    else anchor.minusDays(count - 1L)
                return List(count) { first.plusDays(it.toLong()) }
            }
            fun burns(days: List<LocalDate>, today: LocalDate) = callOptional(
                "energy.burns",
                energyArgs(profile).put("from", days.first().toString()).put("to", minOf(days.last(), today).toString()),
            )
            val requestedToday = logicalFoodDay(request.nowSec, zone)
            val requestedDays = dates(if (history) selectedDay else minOf(selectedDay, requestedToday))
            val initial = burns(requestedDays, requestedToday)
            val today = initial?.optNonBlank("today")?.let(::requireIsoDate)
                ?: logicalFoodDay(initial?.optLong("cutoffSec", request.nowSec) ?: request.nowSec, zone)
            if (history && today != requestedToday) throw AdapterFailure(CoreStoreError.Stale)
            val anchor = if (history) selectedDay else minOf(selectedDay, today)
            // A read can cross rollover. Keep the range and measurements on the native session date.
            val windowDays = if (today == requestedToday) requestedDays else dates(anchor)
            val window = if (today == requestedToday) initial else burns(windowDays, today)
            val nativeCutoff = (window ?: initial)?.optLong("cutoffSec", Long.MIN_VALUE)?.takeUnless { it == Long.MIN_VALUE }
            val cutoff = nativeCutoff ?: request.nowSec
            if (history && logicalFoodDay(cutoff, zone) != today) {
                throw AdapterFailure(CoreStoreError.Stale)
            }
            val burnsByDay = HashMap<String, Double>()
            val burnsJson = window?.optJSONArray("burns")
            if (burnsJson != null) {
                for (i in 0 until burnsJson.length()) {
                    val row = burnsJson.optJSONObject(i) ?: continue
                    val d = row.optString("day", "")
                    val total = row.optFiniteDouble("total")?.takeIf { it > 0.0 }
                    if (d.isNotBlank() && total != null) burnsByDay[d] = total
                }
            }

            // Without a cutoff we cannot pair today's burn with what was logged by that instant.
            if (history && nativeCutoff == null) burnsByDay.remove(today.toString())
            val energyPlan = if (history) null else callOptional("energy.plan", energyArgs(profile))
            // An absent value in a dated window stays unknown, even if a later plan call has a value.
            energyPlan?.takeIf { window?.has("cutoffSec") != true }?.optJSONObject("burnedByDay")?.let { obj ->
                obj.keys().forEach { k ->
                    obj.optFiniteDouble(k)?.takeIf { it > 0.0 }?.let { burnsByDay.putIfAbsent(k, it) }
                }
            }
            val goals = if (history) {
                FoodGoals(plan = readPlanJson(request.sessionId)?.takeIf { it.isNotBlank() })
            } else readFoodGoals(request.sessionId)

            val daysIso = ArrayList<String>(count)
            val kcalList = ArrayList<Double?>(count)
            val burnList = ArrayList<Double?>(count)
            val targetList = ArrayList<Double?>(count)
            val completeList = ArrayList<Boolean>(count)
            val missing = ArrayList<String>()

            for (date in windowDays) {
                currentCoroutineContext().ensureActive()
                if (history) verifyGeneration(request.generation)
                val iso = date.toString()
                daysIso.add(iso)
                targetList.add(if (history) null else resolveDayGoalKcal(goals, iso, energyPlan))
                if (date.isAfter(today)) {
                    kcalList.add(null)
                    burnList.add(null)
                    completeList.add(false)
                    if ("future_days_excluded" !in missing) missing.add("future_days_excluded")
                    continue
                }
                val dayObj = callOptional("food.day", JSONObject().put("day", iso))
                if (dayObj == null || (dayObj.optNonBlank("day") ?: iso) != iso) {
                    kcalList.add(null)
                    burnList.add(burnsByDay[iso])
                    completeList.add(false)
                    if ("unreadable_days" !in missing) missing.add("unreadable_days")
                    continue
                }
                val dayKcal = intakeThrough(dayObj, parseMeals(iso, dayObj), cutoff)
                val dayBurn = burnsByDay[iso]
                val dayComplete = !history && callOptional("food.planDayComplete", JSONObject().put("day", iso))
                    ?.optBoolean("complete", false) == true

                kcalList.add(dayKcal)
                burnList.add(dayBurn)
                completeList.add(dayComplete)
            }

            if (burnsByDay.isEmpty() && profile?.complete != true) missing.add("missing_energy_profile")
            val measuredValues = kcalList.filterNotNull()
            val measuredDays = measuredValues.size
            val meanKcal = if (measuredDays > 0) measuredValues.sum() / measuredDays else null
            if (measuredDays == 0 && "no_logged_days" !in missing) missing.add("no_logged_days")

            FoodWeekProjection(
                generation = request.generation,
                sourceRevision = currentRevision(),
                dayISO = anchor.toString(),
                zoneID = request.zoneID,
                source = if (isSampleSession(request.sessionId)) "sample" else "core",
                missingReasons = missing,
                days = daysIso,
                kcal = kcalList,
                measuredDays = measuredDays,
                meanKcal = meanKcal,
                burnKcal = burnList,
                targetsKcal = targetList,
                hasDietPlan = goals.plan != null,
                complete = completeList,
                openDayISO = today.takeIf { it in windowDays }?.toString(),
                cutoffSec = cutoff.takeIf { today in windowDays },
            )
        }

    /** One snapshot of the admitted wearer's inputs for every read contributing to the Energy page. */
    public class EnergyProfile(
        val weightKg: Double?,
        val heightCm: Double?,
        val ageYears: Int?,
        val maxHR: Int?,
        val sex: String?,
        val formulaLog: String,
        val dismissedWorkouts: List<String>,
        val activity: String? = null,
    ) {
        val complete: Boolean get() = weightKg != null && weightKg.isFinite() && weightKg > 0 &&
            heightCm != null && heightCm.isFinite() && heightCm > 0 && (ageYears ?: 0) > 0 && (maxHR ?: 0) > 0
    }

    private fun energyArgs(profile: EnergyProfile?) = JSONObject().apply {
        put("activity", profile?.activity)
        put("dismissedWorkouts", JSONArray(profile?.dismissedWorkouts.orEmpty()))
        if (profile != null && profile.complete) {
            put("sex", profile.sex.orEmpty())
            put("formulaLog", profile.formulaLog)
            put("energyProfile", JSONObject()
                .put("weightKg", profile.weightKg)
                .put("heightCm", profile.heightCm)
                .put("age", profile.ageYears)
                .put("maxHR", profile.maxHR))
        }
    }

    private fun datedBurn(day: String, profile: EnergyProfile?, plan: JSONObject?): Double? {
        plan?.optJSONObject("burnedByDay")?.optFiniteDouble(day)?.takeIf { it > 0 }?.let { return it }
        val rows = callOptional("energy.burns", energyArgs(profile).put("from", day).put("to", day))
            ?.optJSONArray("burns") ?: return null
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("day") == day) return row.optFiniteDouble("total")?.takeIf { it > 0 }
        }
        return null
    }

    public suspend fun foodEnergy(
        request: FoodEnergyRequest,
        profile: EnergyProfile? = null,
    ): Result<FoodEnergyProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { day, zone ->
            val dayJson = callOptional("food.day", JSONObject().put("day", request.dayISO))
                ?.takeIf { (it.optNonBlank("day") ?: request.dayISO) == request.dayISO }
            val meals = dayJson?.let { parseMeals(request.dayISO, it) }.orEmpty()
            val reqComparisonDay = request.comparisonDayISO
            val comparisonMode = reqComparisonDay?.takeIf { it.isNotBlank() } ?: "sevenDay"
            val detailJson = callOptional(
                "energy.detail",
                energyArgs(profile).put("day", request.dayISO).put("comparison", comparisonMode),
            )?.takeIf { (it.optNonBlank("day") ?: request.dayISO) == request.dayISO }
            val planJson = callOptional("energy.plan", energyArgs(profile))
            val rawSelected = detailJson?.optJSONObject("selected")
            val selected = when {
                rawSelected != null && (rawSelected.optString("day", "").isEmpty() || rawSelected.optString("day") == request.dayISO) ->
                    rawSelected
                else -> {
                    val summaries = detailJson?.optJSONArray("summaries")
                    var matched: JSONObject? = null
                    if (summaries != null) {
                        for (i in 0 until summaries.length()) {
                            val candidate = summaries.optJSONObject(i) ?: continue
                            if (candidate.optString("day") == request.dayISO) {
                                matched = candidate
                                break
                            }
                        }
                    }
                    matched
                }
            }

            val todayIso = detailJson?.optNonBlank("today")
                ?: planJson?.optNonBlank("today")
                ?: Instant.ofEpochSecond(request.nowSec).atZone(zone).toLocalDateTime().minusHours(4).toLocalDate().toString()
            val isToday = request.dayISO == todayIso

            val sourceKind = selected?.optNonBlank("source")
            val dayStart = day.atTime(4, 0).atZone(zone).toEpochSecond()
            val dayEnd = day.plusDays(1).atTime(4, 0).atZone(zone).toEpochSecond()
            val dayDetail = detailJson?.takeIf {
                (rawSelected?.optNonBlank("day") ?: request.dayISO) == request.dayISO
            }
            val timeline = energyTimeline(dayDetail, dayStart, dayEnd, request.nowSec, request.bedtimeSec)
            val intakeCutoff = timeline.cutoffSec ?: dayEnd.takeIf { request.dayISO < todayIso }
            val consumedKcal = dayJson?.let { intakeThrough(it, meals, intakeCutoff) }
            val measuredKcal = when {
                timeline.totalKcal != null -> timeline.totalKcal
                sourceKind == "profileOnly" -> null
                dayDetail.hasElapsed() && isToday -> null
                else -> selected?.optFiniteDouble("total")?.takeIf { it > 0.0 }
                    ?: datedBurn(request.dayISO, profile, planJson)
            }

            val predictedKcal = when {
                !isToday -> null
                dayDetail.hasElapsed() -> selected?.optFiniteDouble("projected")?.takeIf { it > 0.0 }
                else -> {
                    // The older detail contract expressed the forecast as a range.
                    val lo = selected?.optFiniteDouble("projectedLow")?.takeIf { it > 0.0 }
                    val hi = selected?.optFiniteDouble("projectedHigh")?.takeIf { it > 0.0 }
                    if (lo != null && hi != null) (lo + hi) / 2.0
                    else selected?.optFiniteDouble("projected")?.takeIf { it > 0.0 }
                        ?: planJson?.optFiniteDouble("todayProjectedBurnKcal")?.takeIf { it > 0.0 }
                }
            }

            val expendedKcal = if (isToday && !dayDetail.hasElapsed()) predictedKcal ?: measuredKcal else measuredKcal
            val balanceKcal = if (consumedKcal != null && expendedKcal != null) {
                consumedKcal - expendedKcal
            } else {
                null
            }

            // The plan's measured-day ratio says nothing about coverage of the selected 04:00 day.
            val trace = buildDayTrace(
                timeline = timeline,
                meals = meals,
                legacyDetail = dayDetail.takeUnless { it.hasElapsed() || sourceKind == "profileOnly" },
                gooseFoodSnapshot = null,
            )
            val pointsArr = dayDetail?.takeUnless { it.hasElapsed() }?.optJSONArray("points")
            var totalMinutes = 0.0
            val rate = if (pointsArr != null && pointsArr.length() > 0) {
                var weightedKcal = 0.0
                for (i in 0 until pointsArr.length()) {
                    val pt = pointsArr.optJSONObject(i) ?: continue
                    val durSec = pt.optFiniteDouble("duration")?.takeIf { it > 0.0 } ?: continue
                    val kpm = pt.optFiniteDouble("kcalPerMinute")?.takeIf { it >= 0.0 } ?: continue
                    val mins = durSec / 60.0
                    weightedKcal += kpm * mins
                    totalMinutes += mins
                }
                if (totalMinutes > 0.0) weightedKcal / totalMinutes else null
            } else {
                null
            }

            val measuredDays = planJson?.optInt("measuredDays", 0) ?: 0
            val totalDays = planJson?.optInt("totalDays", 0) ?: 0
            val coverage = if (totalDays > 0) {
                (measuredDays.toDouble() / totalDays.toDouble()).coerceIn(0.0, 1.0)
            } else null

            val assumptions = ArrayList<String>(3)
            if (sourceKind != null && sourceKind != "measured" && sourceKind != "strap") {
                assumptions.add("burn_source:$sourceKind")
            }
            val currentFormula = planJson?.takeUnless { it.has("available") && !it.optBoolean("available") }
                ?.optNonBlank("currentFormula")
            if (currentFormula != null) assumptions.add("bmr_formula:$currentFormula")

            val bands = ArrayList<String>()
            val dayStartTs = dayDetail?.optFiniteDouble("dayStartTs") ?: dayStart.toDouble()
            val bandsArr = dayDetail?.optJSONArray("bands")
            if (bandsArr != null) {
                for (i in 0 until bandsArr.length()) {
                    val b = bandsArr.optJSONObject(i) ?: continue
                    val startSec = (dayStartTs + (b.optFiniteDouble("start") ?: 0.0)).toLong()
                    val endSec = (dayStartTs + (b.optFiniteDouble("end") ?: 0.0)).toLong()
                    val sport = b.optString("sport", "Session").ifBlank { "Session" }
                    bands.add("$sport:$startSec..$endSec")
                }
            }

            val missing = ArrayList<String>(2)
            if (consumedKcal == null) missing.add("no_meals_logged")
            if (measuredKcal == null) {
                missing.add("no_burn_telemetry")
                if (profile?.complete != true) missing.add("missing_energy_profile")
            }

            FoodEnergyProjection(
                generation = request.generation,
                sourceRevision = currentRevision(),
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = if (isSampleSession(request.sessionId)) "sample" else (sourceKind ?: "core"),
                missingReasons = missing,
                consumedKcal = consumedKcal,
                expendedKcal = expendedKcal,
                balanceKcal = balanceKcal,
                rate = timeline.rateKcalPerHour?.div(60.0) ?: rate,
                measuredKcal = measuredKcal,
                predictedKcal = predictedKcal,
                coverage = coverage,
                assumptions = assumptions,
                bands = bands,
                dayCoverage = (timeline.coveredSec?.toDouble() ?: (totalMinutes * 60).takeIf { it > 0 })
                    ?.let { (it / (timeline.dayEndSec - timeline.dayStartSec)).coerceIn(0.0, 1.0) },
                sourceLabel = selected?.optNonBlank("sourceLabel"),
                hasDietPlan = !readPlanJson(request.sessionId).isNullOrBlank(),
                formulaTdeeKcal = if (isToday) {
                    (dayDetail?.optJSONObject("burnBasis")?.optFiniteDouble("formulaTdeeKcal")
                        ?: planJson?.optFiniteDouble("formulaTdeeKcal"))?.takeIf { it > 0 }
                } else null,
                timeline = timeline,
                traceEpochSec = trace.epochs,
                eatenKcal = trace.eaten,
                burnedKcal = trace.burned,
            )
        }

    public suspend fun dietPlan(request: DietPlanRequest): Result<DietPlanProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { _, zone ->
            val todayIso = Instant.ofEpochSecond(request.nowSec).atZone(zone).toLocalDate().toString()
            val storedPlanRaw = readPlanJson(request.sessionId)
            val bodyJson = callOptional("read.body", "{}")
            val bodySnap = callOptional("body.snapshot", JSONObject().put("days", 45).put("comparisonDays", 42))
            val weighInsKg = parseWeighInsKg(bodySnap, bodyJson)
            val rev = currentRevision()

            if (storedPlanRaw.isNullOrBlank()) {
                return@guardedRead DietPlanProjection(
                    generation = request.generation,
                    sourceRevision = rev,
                    dayISO = request.dayISO,
                    zoneID = request.zoneID,
                    source = if (isSampleSession(request.sessionId)) "sample" else "none",
                    missingReasons = listOf("no_active_plan"),
                    revision = rev,
                    targetKcal = null,
                    changePending = false,
                    advice = emptyList(),
                    trainingGoals = emptyList(),
                    weighInsKg = weighInsKg,
                    weeklyChangeKg = null,
                )
            }

            val planObj = try {
                JSONObject(storedPlanRaw)
            } catch (_: JSONException) {
                throw AdapterFailure(CoreStoreError.Decode)
            }
            val hideNumbers = planObj.optBoolean("hideNumbers", false)
            val energyPlan = callOptional("energy.plan", JSONObject().put("dismissedWorkouts", JSONArray()))
            val burnForPlan = energyPlan?.optFiniteDouble("measuredMeanKcal")
                ?: energyPlan?.optFiniteDouble("allDaysMeanKcal")
                ?: energyPlan?.optFiniteDouble("formulaTdeeKcal")
            val kcalPerKg = energyPlan?.optFiniteDouble("observedKcalPerKg")
            val burnedByDay = energyPlan?.optJSONObject("burnedByDay") ?: JSONObject()

            val personArgs = buildPersonArgs(bodyJson, burnForPlan, kcalPerKg)
            val planDayJson = callOptional(
                "food.planDay",
                JSONObject(personArgs.toString())
                    .put("plan", storedPlanRaw)
                    .put("day", request.dayISO)
                    .put("burnedByDay", burnedByDay)
                    .put("dismissedWorkouts", JSONArray()),
            )
            val resolvedJson = callOptional(
                "food.planResolve",
                JSONObject(personArgs.toString())
                    .put("plan", storedPlanRaw)
                    .put("day", request.dayISO),
            )

            // DC-P3FBW-170 & DC-P3FBW-543: Never mutate or persist weekly adjustments during a read.
            val lastAdjustedDay = planObj.optNonBlank("lastAdjustedDay")
            val weeklyJson = if (lastAdjustedDay != todayIso) {
                callOptional(
                    "food.planWeekly",
                    JSONObject(personArgs.toString()).put("plan", storedPlanRaw),
                )
            } else {
                null
            }
            val holdReason = weeklyJson?.optNonBlank("hold")
            val weeklyDeltaKcal = weeklyJson?.optFiniteDouble("changeKcal")
            val changePending = weeklyJson != null && holdReason == null &&
                weeklyDeltaKcal != null && abs(weeklyDeltaKcal) >= 1.0

            val adviceJson = callOptional(
                "food.planAdvice",
                JSONObject(personArgs.toString())
                    .put("plan", storedPlanRaw)
                    .put("burnedByDay", burnedByDay)
                    .put("dismissedWorkouts", JSONArray())
                    .put("dismissed", JSONArray()),
            )
            val adviceList = ArrayList<String>()
            val suggestionsArr = adviceJson?.optJSONArray("suggestions")
            if (suggestionsArr != null) {
                for (i in 0 until suggestionsArr.length()) {
                    val s = suggestionsArr.optJSONObject(i) ?: continue
                    val kind = s.optString("kind", "")
                    val action = s.optString("action", "")
                    if (kind.isNotBlank()) adviceList.add(if (action.isNotBlank()) "$kind:$action" else kind)
                }
            }

            val missing = ArrayList<String>(2)
            if (hideNumbers) missing.add("numbers_hidden")
            if (burnForPlan == null) missing.add("burn_basis_assumed")

            val resolvedResult = resolvedJson?.optJSONObject("result")
            val targetKcal = if (hideNumbers) {
                null
            } else {
                planDayJson?.optFiniteDouble("dayKcal")
                    ?: resolvedJson?.optFiniteDouble("dayKcal")
                    ?: resolvedResult?.optFiniteDouble("averageKcal")
                    ?: planObj.optFiniteDouble("fixedKcal")
            }

            val trainingGoals: List<Double?> = if (hideNumbers) {
                emptyList()
            } else {
                val macros = planDayJson?.optJSONObject("dayMacros") ?: resolvedJson?.optJSONObject("dayMacros")
                listOf(
                    targetKcal,
                    macros?.optFiniteDouble("proteinG") ?: resolvedResult?.optFiniteDouble("proteinG"),
                    macros?.optFiniteDouble("carbsG") ?: resolvedResult?.optFiniteDouble("carbsG"),
                    macros?.optFiniteDouble("fatG") ?: resolvedResult?.optFiniteDouble("fatG"),
                )
            }

            val weeklyChangeKg = if (hideNumbers) {
                null
            } else {
                planDayJson?.optFiniteDouble("trendKgPerWeek")
                    ?: weeklyJson?.optFiniteDouble("trendKgPerWeek")
                    ?: resolvedResult?.optFiniteDouble("paceKgPerWeek")
            }

            DietPlanProjection(
                generation = request.generation,
                sourceRevision = rev,
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = if (isSampleSession(request.sessionId)) "sample" else (request.burnBasis.ifBlank { "core" }),
                missingReasons = missing,
                revision = rev,
                targetKcal = targetKcal,
                changePending = changePending,
                advice = adviceList,
                trainingGoals = trainingGoals,
                weighInsKg = if (hideNumbers) emptyList() else weighInsKg,
                weeklyChangeKg = weeklyChangeKg,
            )
        }

    private fun scoreParts(score: JSONObject?, tooFewDays: Boolean): List<DietScorePart> {
        val rows = score?.optJSONArray("parts") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val id = DietComponent.entries.find { it.name == row.optString("component") } ?: return@mapNotNull null
            val points = row.optFiniteDouble("points")?.takeIf { it in 0.0..10.0 }
            val amount = row.optFiniteDouble("amountPerDay")?.takeIf { it >= 0.0 }
            val evidence = row.optNonBlank("evidence")
            val gap = when {
                tooFewDays -> ScoreGap.tooFewDays
                evidence == "missing" -> ScoreGap.missingInputs
                points == null -> ScoreGap.unavailable
                else -> null
            }
            DietScorePart(id, points.takeIf { gap == null }, amount.takeIf { gap == null }, gap, evidence == "partial")
        }
    }

    public suspend fun dietQuality(request: DietQualityRequest): Result<DietQualityProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { selected, zone ->
            if (request.nutrientDays <= 0) throw AdapterFailure(CoreStoreError.Invalid)
            val anchor = minOf(selected, logicalFoodDay(request.nowSec, zone)).toString()
            val span = if (request.nutrientDays == 1) "day" else "week"
            val body = callOptional("read.body", "{}")
            val sex = when ((body?.optNonBlank("sex") ?: request.sexCode)?.trim()?.lowercase(Locale.ROOT)) {
                "m", "male" -> "male"
                "f", "female" -> "female"
                else -> ""
            }
            val args = JSONObject()
                .put("day", anchor)
                .put("cutoffSec", request.nowSec)
                .put("qualitySpan", span)
                .put("score", true)
                .put("sex", sex)
            body?.optFiniteDouble("weightKg")?.let { args.put("weightKg", it) }
            body?.optFiniteDouble("heightCm")?.let { args.put("heightCm", it) }
            if (body != null && body.has("ageYears") && !body.isNull("ageYears")) {
                args.put("age", body.optInt("ageYears"))
            }
            val weekJson = callOptional("food.week", args)
            val nutrientsJson = weekJson?.optJSONObject("nutrients")
            val quality = weekJson?.optJSONObject("quality")
            val daysMeasured = quality?.optInt("loggedDays") ?: weekJson?.optInt("loggedDays", 0) ?: 0
            val nutrientDays = nutrientsJson?.optInt("loggedDays", 0) ?: 0

            val missing = buildList {
                if (weekJson == null) add("quality_unavailable")
                else if (quality != null) {
                    quality.optJSONArray("missingReasons")?.let { reasons ->
                        for (i in 0 until reasons.length()) add(reasons.getString(i))
                    }
                } else if (daysMeasured < AHEI_MINIMUM_DAYS) add("too_few_days:$daysMeasured/$AHEI_MINIMUM_DAYS")
            }
            val tooFew = missing.any { it.startsWith("too_few_days:") }
            // Only older bridges send the bare score. Never substitute it for a withheld figure.
            val scoreObj = quality ?: weekJson?.optJSONObject("score")?.takeUnless { tooFew }
            val parts = scoreParts(scoreObj, tooFew)
            val ahei = scoreObj?.optFiniteDouble(if (quality != null) "figure" else "score")?.takeIf { it in 0.0..100.0 }
            val processedShare = scoreObj?.optFiniteDouble("processedShare")?.takeIf { it in 0.0..1.0 }
            val weekNeeded = weekJson?.optInt("weekNeeded")?.takeIf { it in 1..7 } ?: NUTRIENT_WEEK_NEEDED_DEFAULT
            val nutrients = ArrayList<DietNutrient>()

            val rowsArr = nutrientsJson?.optJSONArray("rows")
            if (rowsArr != null) {
                for (i in 0 until rowsArr.length()) {
                    val r = rowsArr.optJSONObject(i) ?: continue
                    val id = r.optString("nutrient", "").trim()
                    if (id.isEmpty()) continue
                    val coverage = r.optFiniteDouble("coverage")?.takeIf { it in 0.0..1.0 }
                    val amount = r.optFiniteDouble(if (span == "day") "today" else "average")
                    val recorded = r.optBoolean("known", (coverage ?: amount ?: 0.0) > 0.0)
                    val partial = r.optBoolean("partial", recorded && coverage != null && coverage < 1.0)
                    val value = when {
                        !recorded || nutrientDays == 0 -> null
                        span == "week" && nutrientDays < weekNeeded -> null
                        else -> amount?.takeIf { it >= 0 }
                    }
                    val reference = r.optJSONObject("reference")
                    nutrients += DietNutrient(
                        id, value, coverage, reference?.optFiniteDouble("amount"),
                        reference?.optNonBlank("kind"), reference?.optNonBlank("source"),
                        r.optFiniteDouble("estimatedShare"), r.optFiniteDouble("modelShare"),
                        known = recorded, partial = partial,
                    )
                }
            }

            DietQualityProjection(
                generation = request.generation,
                sourceRevision = currentRevision(),
                dayISO = nutrientsJson?.optNonBlank("to") ?: anchor,
                zoneID = request.zoneID,
                source = if (isSampleSession(request.sessionId)) "sample" else "core",
                missingReasons = missing,
                daysMeasured = daysMeasured,
                ahei = ahei,
                usesDefaults = quality?.optBoolean("usesDefaults") ?: false,
                parts = parts,
                processedShare = processedShare,
                nutrients = nutrients,
                nutrientLoggedDays = nutrientDays,
                weekNeeded = weekNeeded,
                today = anchor == logicalFoodDay(request.nowSec, zone).toString(),
            )
        }

    public suspend fun foodSettings(request: FoodSettingsRequest): Result<FoodSettingsProjection, CoreStoreError> =
        guardedRead(request.generation, request.sessionId, request.dayISO, request.zoneID) { _, _ ->
            val capabilities = request.capabilities
            val granted = request.granted
            if (capabilities.size != granted.size) {
                throw AdapterFailure(CoreStoreError.Invalid)
            }
            val settings = readHostSettings(request.sessionId)
            val packsArr = callOptional("food.packs", JSONObject())?.optJSONArray("packs")
            val packCounts = ArrayList<Int>()
            val packCountries = ArrayList<String>()
            if (packsArr != null) {
                for (i in 0 until packsArr.length()) {
                    val p = packsArr.optJSONObject(i) ?: continue
                    packCounts.add(p.optInt("rows", 0))
                    val iso = p.optString("iso", "").ifBlank { p.optString("country", "") }
                    if (iso.isNotBlank()) packCountries.add(iso)
                }
            }
            val countries = if (settings.countries.isNotEmpty()) settings.countries else packCountries
            val hcGrantedIndex = capabilities.indexOf("health_connect_write")
            val hcGranted = if (hcGrantedIndex >= 0) granted[hcGrantedIndex] else true

            val missing = ArrayList<String>(2)
            if (isSampleSession(request.sessionId)) missing.add("sample_read_only")
            if (!hcGranted && settings.writeBack) missing.add("health_connect_permission_missing")
            val rev = currentRevision()

            FoodSettingsProjection(
                generation = request.generation,
                sourceRevision = rev,
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = if (isSampleSession(request.sessionId)) "sample" else "host_prefs",
                missingReasons = missing,
                consent = settings.consent && !isSampleSession(request.sessionId),
                metric = settings.metric,
                revision = rev,
                packCounts = packCounts,
                countries = countries,
                pinnedNutrients = settings.pinnedNutrients,
                online = settings.consent && settings.online && !isSampleSession(request.sessionId),
                estimates = settings.consent && settings.estimates && !isSampleSession(request.sessionId),
                writeBack = settings.writeBack && hcGranted && !isSampleSession(request.sessionId),
            )
        }

    // -------------------------------------------------------------------------
    // 6 Admitted Write Commands + Recoverable Undo Execution
    // -------------------------------------------------------------------------

    public suspend fun commitMeal(command: FoodCommitRequest): Result<MealReceipt, CoreStoreError> =
        guardedWrite(
            generation = command.generation,
            sessionId = command.sessionId,
            operationId = command.operationId,
            dayISO = command.dayISO,
            zoneID = command.zoneID,
            expectedRevision = command.expectedRevision,
            journal = true,
        ) { day, zone ->
            val replayKey = intakeReplayKey(command.sessionId, command.dayISO, command.generation,
                command.expectedRevision, command.operationId)
            commitReplays[replayKey]?.let { return@guardedWrite it }
            checkExpectedRevision(command.expectedRevision)
            val cmdDraftId = command.draftId
            val cmdLineIds = command.lineIds
            if (cmdDraftId.isBlank() && cmdLineIds.isEmpty()) {
                throw AdapterFailure(CoreStoreError.Invalid)
            }

            val atEpochSec = command.selectedEpochSec
                ?: day.atTime(12, 0).atZone(zone).toEpochSecond()
            val stagedLines = stagedCaptureDrafts[cmdDraftId].orEmpty()
            val activeLines: List<StagedCaptureLine> = if (stagedLines.isNotEmpty()) {
                val selectedSet = cmdLineIds.toSet()
                if (selectedSet.isEmpty()) stagedLines else {
                    val selected = stagedLines.filter { it.lineId in selectedSet }
                    if (selected.map { it.lineId }.toSet() != selectedSet) throw AdapterFailure(CoreStoreError.Invalid)
                    selected
                }
            } else {
                parseEncodedCaptureLines(cmdDraftId, fallbackLineIds = cmdLineIds)
            }
            if (activeLines.isEmpty()) throw AdapterFailure(CoreStoreError.Invalid)

            val validatedLines = activeLines.map(::validateCaptureLine)
            val saved = SavedIntake(command.sessionId, command.dayISO, zone, command.operationId)
            val undoToken = saved.capture {
                // CoreFood commits a catalogue cart as one write. Quick nutrition uses food.quick.
                if (validatedLines.all { it.itemJson != null } && validatedLines.map { it.mealSlot }.distinct().size == 1) {
                    saved.logFood(validatedLines, atEpochSec)
                } else {
                    validatedLines.forEach { saved.logFood(listOf(it), atEpochSec) }
                }
            }

            MealReceipt(
                generation = command.generation,
                operationId = command.operationId,
                revision = currentRevision(),
                undoToken = undoToken,
                mealId = saved.receiptIds.first(),
                pendingDoseId = saved.unsettledEntryId,
            ).also { commitReplays[replayKey] = it }
        }

    public suspend fun confirmNote(command: NoteCommitRequest): Result<NoteReceipt, CoreStoreError> =
        guardedWrite(
            generation = command.generation,
            sessionId = command.sessionId,
            operationId = command.operationId,
            dayISO = command.dayISO,
            zoneID = command.zoneID,
            expectedRevision = command.expectedRevision,
            journal = true,
        ) { day, zone ->
            val replayKey = intakeReplayKey(command.sessionId, command.dayISO, command.generation,
                command.expectedRevision, command.operationId)
            noteReplays[replayKey]?.let { return@guardedWrite it }
            checkExpectedRevision(command.expectedRevision)
            val cmdDraftId = command.draftId
            val confirmedIds = command.confirmedItemIds
            if (cmdDraftId.isBlank() || confirmedIds.isEmpty()) {
                throw AdapterFailure(CoreStoreError.Invalid)
            }

            val scopedKey = noteKey(command.sessionId, command.generation, command.dayISO, cmdDraftId)
            val draftCandidates = (stagedNoteDrafts[scopedKey] ?: stagedNoteDrafts[cmdDraftId])?.takeIf { it.isNotEmpty() }
                ?: throw AdapterFailure(CoreStoreError.Invalid)
            val candidateById = draftCandidates.associateBy { it.itemId }
            if (candidateById.size != draftCandidates.size) throw AdapterFailure(CoreStoreError.Invalid)
            val confirmedCandidates = confirmedIds.distinct().map { id ->
                candidateById[id] ?: throw AdapterFailure(CoreStoreError.Invalid)
            }
            if (confirmedCandidates.isEmpty()) throw AdapterFailure(CoreStoreError.Invalid)

            val doseSpecs = if (confirmedCandidates.any { it.kind == "dose" }) doseCatalogue().associateBy { it.id } else emptyMap()
            val foods = mutableMapOf<String, StagedCaptureLine>()
            for (item in confirmedCandidates) {
                when (item.kind) {
                    "dose" -> if (item.compoundId == null || item.compoundId !in doseSpecs ||
                        item.doseUnit !in setOf("MG", "MCG", "G") ||
                        item.doseAmount?.let { it.isFinite() && it > 0.0 && (it * 1000).isFinite() } != true) {
                        throw AdapterFailure(CoreStoreError.Invalid)
                    }
                    "food" -> {
                        foods[item.itemId] = validateCaptureLine(StagedCaptureLine(
                            lineId = item.itemId, name = item.label.substringBefore(" · "), itemJson = item.itemJson, grams = item.grams,
                            kcal = item.kcal, proteinG = item.proteinG, carbsG = item.carbsG, fatG = item.fatG,
                            origin = if (item.itemJson == null) "quick" else "search",
                        ))
                    }
                    else -> throw AdapterFailure(CoreStoreError.Invalid)
                }
            }
            val saved = SavedIntake(command.sessionId, command.dayISO, zone, command.operationId)
            // Start with the deduplicated food transaction, even when a dose was typed first.
            // Keep the receipt in the user's confirmation order.
            val receipts = mutableMapOf<String, String>()
            val undoToken = saved.capture {
                for (candidate in confirmedCandidates.sortedBy { if (it.kind == "food") 0 else 1 }) {
                    val atEpoch = candidate.epochSec ?: day.atTime(12, 0).atZone(zone).toEpochSecond()
                    when (candidate.kind) {
                        "food" -> saved.logFood(listOf(foods.getValue(candidate.itemId)), atEpoch)
                        "dose" -> {
                            val dbPath = resolveAdmittedJournalPath(command.sessionId)?.takeIf { it.isNotBlank() }
                                ?: throw AdapterFailure(CoreStoreError.Unavailable)
                            val compoundId = candidate.compoundId?.takeIf { it.isNotBlank() }
                                ?: throw AdapterFailure(CoreStoreError.Invalid)
                            val amount = candidate.doseAmount?.takeIf { it.isFinite() && it > 0.0 }
                                ?: throw AdapterFailure(CoreStoreError.Invalid)
                            val unit = candidate.doseUnit?.takeIf { it in setOf("MG", "MCG", "G") }
                                ?: throw AdapterFailure(CoreStoreError.Invalid)
                            val spec = doseSpecs[compoundId] ?: throw AdapterFailure(CoreStoreError.Invalid)
                            val doseId = "qn_${UUID.nameUUIDFromBytes("${command.operationId}:${candidate.itemId}".toByteArray(Charsets.UTF_8))}"
                            val offsetSec = zone.rules.getOffset(Instant.ofEpochSecond(atEpoch)).totalSeconds
                            val doseMg = when (unit) {
                                "MCG" -> amount / 1_000.0
                                "G" -> amount * 1_000.0
                                else -> amount
                            }
                            val dosePayload = JSONObject()
                                .put("id", doseId)
                                .put("compoundId", compoundId)
                                .put("compoundName", spec.name)
                                .put("doseMg", doseMg)
                                .put("takenAtEpochSec", atEpoch)
                                .put("halfLifeHours", spec.halfLifeHours)
                                .put("doseAmount", amount)
                                .put("doseUnit", unit)
                                .put("route", "ORAL")
                                .put("formulation", spec.formulation)
                                .put("fedState", "AUTO")
                                .put("doseUnknown", false)
                                .put("sourceKind", "MANUAL")
                                .put("userModified", false)
                                .put("utcOffsetSeconds", offsetSec)
                                .toString()
                            val doseArgs = JSONObject()
                                .put("dbPath", dbPath)
                                .put("zone", encodeZoneRecord(zone, Instant.ofEpochSecond(atEpoch)))
                                .put("nowEpochSec", Instant.now().epochSecond)
                                .put("op", "logDose")
                                .put("payloadJson", dosePayload)
                            val res = callWriteRequired("biohack.doseWrite", doseArgs)
                            if (!res.optBoolean("ok", false) || !res.optBoolean("changed", false)) {
                                throw AdapterFailure(CoreStoreError.UnknownCommit)
                            }
                            saved.addDose(doseId)
                        }
                        else -> throw AdapterFailure(CoreStoreError.Invalid)
                    }
                    receipts[candidate.itemId] = saved.receiptIds.last()
                }
            }
            stagedNoteDrafts.remove(scopedKey)
            stagedNoteDrafts.remove(cmdDraftId)
            if (saved.unsettledEntryId != null) throw AdapterFailure(CoreStoreError.UnknownCommit)

            NoteReceipt(
                generation = command.generation,
                operationId = command.operationId,
                revision = currentRevision(),
                undoToken = undoToken,
                actionReceiptIds = confirmedCandidates.map { receipts.getValue(it.itemId) },
            ).also { noteReplays[replayKey] = it }
        }

    public suspend fun editMeal(command: VersionedMealChange): Result<MealEditReceipt, CoreStoreError> =
        guardedWrite(
            generation = command.generation,
            sessionId = command.sessionId,
            operationId = command.operationId,
            dayISO = command.dayISO,
            zoneID = command.zoneID,
            expectedRevision = command.expectedRevision,
            journal = true,
        ) { day, zone ->
            val replayKey = "${command.sessionId}:${command.generation}:${command.expectedRevision}:${command.operationId}"
            editReplays[replayKey]?.let { return@guardedWrite it }
            checkExpectedRevision(command.expectedRevision)
            val cmdMealId = command.mealId
            val cmdDraftId = command.draftId
            if (cmdMealId.isBlank() || cmdDraftId.isBlank()) {
                throw AdapterFailure(CoreStoreError.Invalid)
            }

            // Blocker #19: Stage/parse encoded edit payload and resolve actual entry ID (never send group ID to CoreFood.swift:226).
            val draft = stagedMealEditDrafts[cmdDraftId]
                ?: parseMealEditPayload(
                    draftId = cmdDraftId,
                    rawPayload = cmdDraftId,
                    fallbackMealId = cmdMealId,
                    day = day,
                    zone = zone,
                )

            val dayJson = callRequired("food.day", JSONObject().put("day", command.dayISO))
            val meals = parseMeals(command.dayISO, dayJson)
            val candidateId = draft.mealId.ifBlank { cmdMealId }
            if (candidateId != cmdMealId) {
                val group = meals.singleOrNull { it.scopedId == cmdMealId }
                if (group == null || group.view.entries.none { it.id == candidateId }) {
                    throw AdapterFailure(CoreStoreError.Invalid)
                }
            }
            val resolved = resolveTargetEntry(meals, candidateId)
            if (resolved.ambiguousGroup) throw AdapterFailure(CoreStoreError.Invalid)
            val targetEntry = resolved.entry ?: throw AdapterFailure(CoreStoreError.fromWireCode("notFound"))

            val draftGrams = draft.grams
            val draftAtSec = draft.atEpochSec ?: draft.wallTimeText?.let { resolveWallClockOnDay(it, day, zone) }
            if (draftGrams == null && draftAtSec == null && !draft.changeMealSlot) {
                throw AdapterFailure(CoreStoreError.Invalid)
            }

            val args = JSONObject().put("id", targetEntry.id)
            if (draftGrams != null) {
                if (draftGrams !in 1.0..5_000.0 || (!targetEntry.canWeighRecipe && targetEntry.per100g?.get("energy_kcal") == null)) {
                    throw AdapterFailure(CoreStoreError.Invalid)
                }
                args.put("grams", draftGrams)
            }
            if (draftAtSec != null) {
                if (draftAtSec <= 0L || Instant.ofEpochSecond(draftAtSec).atZone(zone).toLocalDate() != day) {
                    throw AdapterFailure(CoreStoreError.Invalid)
                }
                args.put("at", draftAtSec)
            }
            if (draft.changeMealSlot) {
                args.put("meal", draft.mealSlot?.let(::normalizeMealSlot) ?: JSONObject.NULL)
            }

            val dbPath = attachMealWriteContext(args, command.sessionId, zone)
            val prevRevision = currentRevision()
            val editJson = callWriteRequired("food.edit", args)
            stagedMealEditDrafts.remove(cmdDraftId)
            val updatedVersionRaw = editJson.optString("updatedVersion", "")
            val previousVersionRaw = editJson.optString("previousVersion", "")
            val nextRevision = revisionCounter.incrementAndGet()
            val undoToken = encodeRevertEditUndoToken(command.dayISO, updatedVersionRaw, previousVersionRaw)
                ?: throw AdapterFailure(CoreStoreError.UnknownCommit)
            recordActiveUndoToken(command.sessionId, command.dayISO, undoToken)

            if (!ensureMealDosesSettled(editJson, dbPath, command.dayISO, zone)) throw AdapterFailure(CoreStoreError.UnknownCommit)
            MealEditReceipt(
                generation = command.generation,
                operationId = command.operationId,
                revision = nextRevision,
                undoToken = undoToken,
                previousVersion = prevRevision,
                updatedVersion = nextRevision,
                mirrored = false, // CoreFood does not report a completed Health Connect write.
            ).also { editReplays[replayKey] = it }
        }

    public suspend fun applyMealAction(command: MealActionRequest): Result<MealActionReceipt, CoreStoreError> =
        // FoodBindings forwards PageAction.undo as remove with the token in mealId.
        if (command.action == MealAction.remove && command.operationId.startsWith("undo-")) {
            undoFoodOperation(command.sessionId, command.generation, command.dayISO, command.zoneID,
                command.operationId, command.expectedRevision, command.mealId)
        } else guardedWrite(
            generation = command.generation,
            sessionId = command.sessionId,
            operationId = command.operationId,
            dayISO = command.dayISO,
            zoneID = command.zoneID,
            expectedRevision = command.expectedRevision,
            journal = true,
        ) { day, zone ->
            val replayKey = "${command.sessionId}:${command.generation}:${command.expectedRevision}:${command.operationId}"
            actionReplays[replayKey]?.let { return@guardedWrite it }
            checkExpectedRevision(command.expectedRevision)
            val cmdMealId = command.mealId
            if (cmdMealId.isBlank()) throw AdapterFailure(CoreStoreError.Invalid)

            val dayJson = callRequired("food.day", JSONObject().put("day", command.dayISO))
            val meals = parseMeals(command.dayISO, dayJson)
            val matchedMeal = findMeal(meals, cmdMealId)
            val exactEntry = meals.flatMap { it.view.entries }.singleOrNull { it.id == cmdMealId }
            val entryIds: List<String> = when {
                exactEntry != null -> listOf(exactEntry.id)
                matchedMeal != null && matchedMeal.view.entries.isNotEmpty() -> matchedMeal.view.entries.map { it.id }
                else -> throw AdapterFailure(CoreStoreError.fromWireCode("notFound"))
            }

            var undoToken: String? = null
            var resultId: String? = null

            when (command.action) {
                MealAction.remove -> {
                    val snap = callOptional("food.snapshot", JSONObject().put("ids", JSONArray(entryIds)))
                    val delArgs = JSONObject().put("ids", JSONArray(entryIds))
                    val dbPath = attachMealWriteContext(delArgs, command.sessionId, zone)
                    val del = callWriteRequired("food.delete", delArgs)
                    val removed = parseEntryList(del.optJSONArray("removed"))
                    if (removed.isEmpty()) throw AdapterFailure(CoreStoreError.fromWireCode("notFound"))
                    val coreRemovalId = del.optJSONObject("removal")?.optNonBlank("id")
                    val snapEntriesJson = snap?.optJSONArray("entries")?.toString()
                    undoToken = coreRemovalId ?: snapEntriesJson?.let { encodeRestoreUndoToken(command.dayISO, it) }
                        ?: throw AdapterFailure(CoreStoreError.UnknownCommit)
                    recordActiveUndoToken(command.sessionId, command.dayISO, undoToken)
                    if (!ensureMealDosesSettled(del, dbPath, command.dayISO, zone)) {
                        revisionCounter.incrementAndGet()
                        throw AdapterFailure(CoreStoreError.UnknownCommit)
                    }
                    resultId = removed.first().id
                }
                MealAction.repeatMeal, MealAction.copy -> {
                    val targetDay = command.targetDayISO?.takeIf { it.isNotBlank() }?.also(::requireIsoDate)
                        ?: if (command.action == MealAction.repeatMeal) command.dayISO else throw AdapterFailure(CoreStoreError.Invalid)
                    val copyArgs = JSONObject().put("ids", JSONArray(entryIds)).put("days", JSONArray().put(targetDay))
                    val dbPath = attachMealWriteContext(copyArgs, command.sessionId, zone)
                    val res = callWriteRequired("food.copy", copyArgs)
                    val copied = parseEntryList(res.optJSONArray("entries")).map { it.id }.filter { it.isNotBlank() }
                    if (copied.isEmpty()) throw AdapterFailure(CoreStoreError.UnknownCommit)
                    undoToken = encodeTakeBackUndoToken(targetDay, copied, emptyList())
                    recordActiveUndoToken(command.sessionId, targetDay, undoToken)
                    if (!ensureMealDosesSettled(res, dbPath, targetDay, zone) || copied.size != entryIds.size) {
                        revisionCounter.incrementAndGet()
                        throw AdapterFailure(CoreStoreError.UnknownCommit)
                    }
                    resultId = copied.first()
                }
                MealAction.recipe -> {
                    val recipeName = (exactEntry ?: matchedMeal?.view?.entries?.firstOrNull())?.name?.let { "$it recipe" } ?: "Saved meal"
                    val res = callWriteRequired(
                        "food.makeRecipe",
                        JSONObject()
                            .put("name", recipeName)
                            .put("ids", JSONArray(entryIds))
                            .put("servings", 1.0),
                    )
                    resultId = res.optNonBlank("id") ?: throw AdapterFailure(CoreStoreError.UnknownCommit)
                }
            }

            val nextRevision = revisionCounter.incrementAndGet()
            MealActionReceipt(
                generation = command.generation,
                operationId = command.operationId,
                revision = nextRevision,
                undoToken = undoToken,
                resultId = resultId,
            ).also { actionReplays[replayKey] = it }
        }

    /**
     * Executes a recoverable undo token produced by [commitMeal], [confirmNote], [editMeal],
     * or [applyMealAction], routing directly to `biohack.undo`, `food.takeBack`, `food.revertEdit`,
     * or `food.restore` with admitted journal and zone context.
     */
    public suspend fun undoFoodOperation(
        sessionId: String,
        generation: Long,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Long,
        undoToken: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Result<MealActionReceipt, CoreStoreError> =
        guardedWrite(
            generation = generation,
            sessionId = sessionId,
            operationId = operationId,
            dayISO = dayISO,
            zoneID = zoneID,
            expectedRevision = expectedRevision,
            journal = true,
        ) { _, zone ->
            val replayKey = intakeReplayKey(sessionId, dayISO, generation, expectedRevision, operationId) + ":" + undoToken
            actionReplays[replayKey]?.let { return@guardedWrite it }
            checkExpectedRevision(expectedRevision)
            val intakeOperation = if (undoToken.startsWith("takeBack:")) {
                decodeBase64Json(undoToken.removePrefix("takeBack:")).optNonBlank("operation")
            } else null
            val day = if (intakeOperation != null) readDayWithIntakes(sessionId, dayISO) else null
            if (undoToken !in readUndoTokens(sessionId, dayISO, day)) throw AdapterFailure(CoreStoreError.Refused)
            val nowSec = (nowEpochMs / 1_000L).coerceAtLeast(1L)
            when {
                undoToken.startsWith("takeBack:") -> {
                    val payload = decodeBase64Json(undoToken.removePrefix("takeBack:"))
                    val ids = payload.optJSONArray("ids") ?: JSONArray()
                    val doses = payload.optJSONArray("doses") ?: JSONArray()
                    val args = JSONObject().put("ids", ids).put("doses", doses)
                    val dbPath = attachMealWriteContext(args, sessionId, zone)
                    if (intakeOperation != null) {
                        args.put("intakeScope", intakeScope(dbPath, sessionId, dayISO)).put("intakeOperation", intakeOperation)
                    }
                    val res = callWriteRequired("food.takeBack", args)
                    when (res.optString("answer")) {
                        "changedSince", "notFound" -> throw AdapterFailure(CoreStoreError.Refused)
                        "done" -> if (!ensureMealDosesSettled(res, dbPath, dayISO, zone)) {
                            throw AdapterFailure(CoreStoreError.UnknownCommit)
                        }
                        else -> throw AdapterFailure(CoreStoreError.UnknownCommit)
                    }
                }
                undoToken.startsWith("revertEdit:") -> {
                    val payload = decodeBase64Json(undoToken.removePrefix("revertEdit:"))
                    val expected = payload.optString("expected", "")
                    val previous = payload.optString("previous", "")
                    if (expected.isBlank() || previous.isBlank()) throw AdapterFailure(CoreStoreError.Invalid)
                    val args = JSONObject()
                        .put("expected", expected)
                        .put("previous", previous)
                        .put("recovering", false)
                    val dbPath = attachMealWriteContext(args, sessionId, zone)
                    val res = callWriteRequired("food.revertEdit", args)
                    if (!ensureMealDosesSettled(res, dbPath, dayISO, zone)) throw AdapterFailure(CoreStoreError.UnknownCommit)
                }
                undoToken.startsWith("restore:") -> {
                    val payload = decodeBase64Json(undoToken.removePrefix("restore:"))
                    val entries = payload.optJSONArray("entries") ?: throw AdapterFailure(CoreStoreError.Invalid)
                    val args = JSONObject().put("entries", entries)
                    val dbPath = attachMealWriteContext(args, sessionId, zone)
                    val res = callWriteRequired("food.restore", args)
                    if (!ensureMealDosesSettled(res, dbPath, dayISO, zone)) throw AdapterFailure(CoreStoreError.UnknownCommit)
                }
                else -> {
                    val dbPath = resolveAdmittedJournalPath(sessionId)?.takeIf { it.isNotBlank() }
                        ?: throw AdapterFailure(CoreStoreError.Unavailable)
                    val args = JSONObject()
                        .put("dbPath", dbPath)
                        .put("zone", encodeZoneRecord(zone, Instant.ofEpochSecond(nowSec)))
                        .put("operationId", undoToken)
                        .put("nowEpochMs", nowEpochMs)
                    val res = callWriteRequired("biohack.undo", args)
                    val answer = res.optString("answer", "")
                    if (answer == "changedSince" || answer == "tooLate") throw AdapterFailure(CoreStoreError.Refused)
                    if (answer != "done") throw AdapterFailure(CoreStoreError.fromWireCode("notFound"))
                }
            }

            removeActiveUndoToken(sessionId, dayISO, undoToken)
            val nextRevision = revisionCounter.incrementAndGet()
            MealActionReceipt(
                generation = generation,
                operationId = operationId,
                revision = nextRevision,
                undoToken = null,
                resultId = undoToken,
            ).also { actionReplays[replayKey] = it }
        }

    public suspend fun saveDietPlan(command: PlanChange): Result<DietPlanReceipt, CoreStoreError> =
        guardedWrite(
            generation = command.generation,
            sessionId = command.sessionId,
            operationId = command.operationId,
            dayISO = command.dayISO,
            zoneID = command.zoneID,
            expectedRevision = command.expectedRevision,
        ) { _, _ ->
            val replayKey = "${command.sessionId}:${command.generation}:${command.expectedRevision}:${command.operationId}"
            planReplays[replayKey]?.let { return@guardedWrite it }
            checkExpectedRevision(command.expectedRevision)
            val cmdDraftId = command.draftId
            if (cmdDraftId.isBlank() || command.burnRevision < 0L) {
                throw AdapterFailure(CoreStoreError.Invalid)
            }
            if (isSampleSession(command.sessionId)) {
                throw AdapterFailure(CoreStoreError.Refused)
            }

            val stagedRaw = (stagedPlanDrafts[cmdDraftId] ?: cmdDraftId).trim()

            // Blocker #21: Route weigh-in drafts (`weightKg=<kg>`) separately from plan JSON to durable hostWeightWriter.
            val parsedWeightKg = parseWeightDraftKg(stagedRaw)
            if (parsedWeightKg != null) {
                if (!parsedWeightKg.isFinite() || parsedWeightKg !in 30.0..300.0) {
                    throw AdapterFailure(CoreStoreError.Invalid)
                }
                val weightWriter = hostWeightWriter ?: throw AdapterFailure(CoreStoreError.Unavailable)
                if (!weightWriter(command.sessionId, command.dayISO, parsedWeightKg)) {
                    throw AdapterFailure(CoreStoreError.Storage)
                }
                val nextRevision = revisionCounter.incrementAndGet()
                return@guardedWrite DietPlanReceipt(
                    generation = command.generation,
                    operationId = command.operationId,
                    revision = nextRevision,
                    undoToken = null,
                    burnRevision = command.burnRevision,
                ).also { planReplays[replayKey] = it }
            }

            val nextPlanJson: String? = if (
                stagedRaw == "__END_PLAN__" ||
                stagedRaw.equals("end", ignoreCase = true) ||
                stagedRaw.equals("end_plan", ignoreCase = true)
            ) {
                null
            } else if (
                stagedRaw.equals("apply_weekly", ignoreCase = true) ||
                stagedRaw.equals("weekly_advice:confirm", ignoreCase = true)
            ) {
                val existingRaw = readPlanJson(command.sessionId)?.takeIf { it.isNotBlank() }
                    ?: throw AdapterFailure(CoreStoreError.Invalid)
                val existingObj = try {
                    JSONObject(existingRaw)
                } catch (_: JSONException) {
                    throw AdapterFailure(CoreStoreError.Decode)
                }
                val bodyJson = callOptional("read.body", "{}")
                val energyPlan = callOptional("energy.plan", JSONObject().put("dismissedWorkouts", JSONArray()))
                val burnForPlan = energyPlan?.optFiniteDouble("measuredMeanKcal")
                    ?: energyPlan?.optFiniteDouble("allDaysMeanKcal")
                    ?: energyPlan?.optFiniteDouble("formulaTdeeKcal")
                val kcalPerKg = energyPlan?.optFiniteDouble("observedKcalPerKg")
                val weeklyArgs = buildPersonArgs(bodyJson, burnForPlan, kcalPerKg).put("plan", existingRaw)
                val weeklyJson = callRequired("food.planWeekly", weeklyArgs)
                if (weeklyJson.optNonBlank("hold") != null) {
                    throw AdapterFailure(CoreStoreError.Refused)
                }
                val deltaKcal = weeklyJson.optFiniteDouble("changeKcal")
                    ?: throw AdapterFailure(CoreStoreError.Invalid)
                val nextAdjustment = existingObj.optDouble("adjustmentKcal", 0.0) + deltaKcal
                existingObj.put("adjustmentKcal", nextAdjustment)
                existingObj.put("lastAdjustedDay", command.dayISO)
                existingObj.toString()
            } else {
                val parsed = try {
                    JSONObject(stagedRaw)
                } catch (_: JSONException) {
                    throw AdapterFailure(CoreStoreError.Invalid)
                }
                if (parsed.optString("startDay", "").isBlank() || !parsed.optDouble("startWeightKg", Double.NaN).isFinite()) {
                    throw AdapterFailure(CoreStoreError.Invalid)
                }
                parsed.toString()
            }

            // Blocker #21 & DC-P3FBW-543: Require a bound durable hostPlanWriter; fail closed on unbound or failed persistence.
            val planWriter = hostPlanWriter ?: throw AdapterFailure(CoreStoreError.Unavailable)
            if (!planWriter(command.sessionId, nextPlanJson)) {
                throw AdapterFailure(CoreStoreError.Storage)
            }

            val nextRevision = revisionCounter.incrementAndGet()
            DietPlanReceipt(
                generation = command.generation,
                operationId = command.operationId,
                revision = nextRevision,
                undoToken = null,
                burnRevision = command.burnRevision,
            ).also { planReplays[replayKey] = it }
        }

    public suspend fun applyFoodSetting(command: FoodSettingChange): Result<FoodSettingReceipt, CoreStoreError> =
        guardedWrite(
            generation = command.generation,
            sessionId = command.sessionId,
            operationId = command.operationId,
            dayISO = command.dayISO,
            zoneID = command.zoneID,
            expectedRevision = command.expectedRevision,
        ) { _, _ ->
            val replayKey = "${command.sessionId}:${command.generation}:${command.expectedRevision}:${command.operationId}"
            settingReplays[replayKey]?.let { return@guardedWrite it }
            checkExpectedRevision(command.expectedRevision)
            val cmdDraftId = command.draftId
            if (cmdDraftId.isBlank()) throw AdapterFailure(CoreStoreError.Invalid)
            if (isSampleSession(command.sessionId)) throw AdapterFailure(CoreStoreError.Refused)

            val current = readHostSettings(command.sessionId)
            val rawPayload = settingDrafts[cmdDraftId] ?: cmdDraftId
            val (settingId, updated) = applySettingMutation(current, rawPayload)

            // Blocker #21: Require a bound durable hostSettingsWriter; never report success on volatile memory-only writes.
            val settingsWriter = hostSettingsWriter ?: throw AdapterFailure(CoreStoreError.Unavailable)
            if (!settingsWriter(command.sessionId, updated)) {
                throw AdapterFailure(CoreStoreError.Storage)
            }

            val nextRevision = revisionCounter.incrementAndGet()
            FoodSettingReceipt(
                generation = command.generation,
                operationId = command.operationId,
                revision = nextRevision,
                undoToken = null,
                settingId = settingId,
            ).also { settingReplays[replayKey] = it }
        }

    // -------------------------------------------------------------------------
    // Internal Guarded Execution & Parsing Helpers
    // -------------------------------------------------------------------------

    /** A partly completed multi-item note must remain reversible and must invalidate its stale draft. */
    private class SavedIntake(val session: String, val day: String, val zone: ZoneId, operationId: String) {
        private val operation = UUID.nameUUIDFromBytes(operationId.toByteArray()).toString()
        private var part = 0
        private var nativeOperation: String? = null
        val receiptIds = mutableListOf<String>()
        private val entries = mutableListOf<String>()
        private val doses = mutableListOf<String>()
        var unsettledEntryId: String? = null

        fun capture(write: () -> Unit): String {
            try {
                write()
            } catch (failure: AdapterFailure) {
                if (receiptIds.isEmpty()) throw failure
                throw AdapterFailure(CoreStoreError.UnknownCommit)
            } finally {
                if (receiptIds.isNotEmpty()) revisionCounter.incrementAndGet()
                // The native receipt is authoritative even if no reply made it across JNI.
                // Only typed doses and older cores also need a local record.
                if (receiptIds.isNotEmpty() && (nativeOperation == null || doses.isNotEmpty())) {
                    try {
                        recordActiveUndoToken(session, day, encodeTakeBackUndoToken(day, entries, doses, nativeOperation))
                    } catch (_: java.io.IOException) {
                        throw AdapterFailure(CoreStoreError.UnknownCommit)
                    }
                }
            }
            if (receiptIds.isEmpty()) throw AdapterFailure(CoreStoreError.UnknownCommit)
            return encodeTakeBackUndoToken(day, entries, doses, nativeOperation)
        }

        fun addDose(id: String) {
            doses.add(id)
            receiptIds.add(id)
        }

        fun logFood(lines: List<StagedCaptureLine>, at: Long) {
            val first = lines.first()
            val args = JSONObject().put("at", at).put("origin", first.origin)
            first.mealSlot?.let { args.put("meal", it) }
            val path = attachMealWriteContext(args, session, zone)
            args.put("intakeScope", intakeScope(path, session, day))
                .put("intakeOperation", operation).put("intakePart", part++)
            val response = if (first.itemJson != null) {
                val items = JSONArray()
                for (line in lines) {
                    items.put(JSONObject().put("item", JSONObject(requireNotNull(line.itemJson)))
                        .put("grams", line.grams).put("origin", line.origin).put("portionLabel", line.portionLabel))
                }
                callWriteRequired("food.logCart", args.put("items", items))
            } else {
                args.put("name", first.name).put("kcal", requireNotNull(first.kcal))
                first.proteinG?.let { args.put("proteinG", it) }
                first.carbsG?.let { args.put("carbsG", it) }
                first.fatG?.let { args.put("fatG", it) }
                callWriteRequired("food.quick", args)
            }
            nativeOperation = response.optNonBlank("intakeOperation")
            if (nativeOperation != null && nativeOperation != operation) throw AdapterFailure(CoreStoreError.UnknownCommit)
            val created = parseEntryList(response.optJSONArray("entries")).map { it.id }
            if (created.size != lines.size || created.distinct().size != created.size ||
                created.any { it.isBlank() || it in entries }) throw AdapterFailure(CoreStoreError.UnknownCommit)
            entries.addAll(created)
            receiptIds.addAll(created)
            if (!ensureMealDosesSettled(response, path, day, zone)) unsettledEntryId = created.first()
        }
    }

    private class AdapterFailure(val error: CoreStoreError) : RuntimeException()

    private data class ScopedMeal(
        val scopedId: String,
        val view: CoreFoodMealView,
    )

    private data class DayTraceAxes(
        val epochs: List<Long>,
        val eaten: List<Double?>,
        val burned: List<Double?>,
    )

    private data class EntryLookupResult(
        val entry: CoreFoodEntryView?,
        val ambiguousGroup: Boolean,
    )

    private fun isSampleSession(sessionId: String): Boolean =
        sessionId.equals("sample", ignoreCase = true) || sessionId.startsWith("sample:", ignoreCase = true)

    private fun requireIsoDate(dayISO: String): LocalDate {
        if (dayISO.isBlank()) throw AdapterFailure(CoreStoreError.Invalid)
        return try {
            LocalDate.parse(dayISO)
        } catch (_: DateTimeParseException) {
            throw AdapterFailure(CoreStoreError.Invalid)
        }
    }

    private fun requireZone(zoneID: String): ZoneId {
        if (zoneID.isBlank()) throw AdapterFailure(CoreStoreError.Invalid)
        return try {
            ZoneId.of(zoneID)
        } catch (_: Exception) {
            throw AdapterFailure(CoreStoreError.Invalid)
        }
    }

    private fun verifyGeneration(generation: Long) {
        if (generation < 0L) throw AdapterFailure(CoreStoreError.Invalid)
        val liveGeneration = hostGenerationProvider?.invoke()
        if (liveGeneration != null) {
            if (generation != liveGeneration) {
                throw AdapterFailure(CoreStoreError.Stale)
            }
        } else if (CoreRuntime.BiohackAdmission.generationVerifier?.invoke(generation) == false) {
            throw AdapterFailure(CoreStoreError.Stale)
        }
    }

    private fun checkExpectedRevision(expectedRevision: Long) {
        if (expectedRevision < 0L) throw AdapterFailure(CoreStoreError.Invalid)
        val cur = currentRevision()
        if (expectedRevision != cur) {
            throw AdapterFailure(CoreStoreError.Stale)
        }
    }

    private suspend fun <T> guardedRead(
        generation: Long,
        sessionId: String,
        dayISO: String,
        zoneID: String,
        block: suspend (LocalDate, ZoneId) -> T,
    ): Result<T, CoreStoreError> {
        currentCoroutineContext().ensureActive()
        return withContext(ioDispatcher) {
            try {
                writeMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (sessionId.isBlank()) throw AdapterFailure(CoreStoreError.Invalid)
                    verifyGeneration(generation)
                    val day = requireIsoDate(dayISO)
                    val zone = requireZone(zoneID)
                    val out = block(day, zone)
                    currentCoroutineContext().ensureActive()
                    verifyGeneration(generation)
                    Result.Ok(out)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: AdapterFailure) {
                Result.Err(failure.error)
            } catch (_: JSONException) {
                Result.Err(CoreStoreError.Decode)
            } catch (_: IllegalArgumentException) {
                Result.Err(CoreStoreError.Invalid)
            } catch (_: IllegalStateException) {
                Result.Err(CoreStoreError.Refused)
            } catch (_: UnsatisfiedLinkError) {
                Result.Err(CoreStoreError.Unavailable)
            } catch (_: Throwable) {
                Result.Err(CoreStoreError.Storage)
            }
        }
    }

    private suspend fun <T> guardedWrite(
        generation: Long,
        sessionId: String,
        operationId: String,
        dayISO: String,
        zoneID: String,
        expectedRevision: Long,
        journal: Boolean = false,
        block: (LocalDate, ZoneId) -> T,
    ): Result<T, CoreStoreError> {
        currentCoroutineContext().ensureActive()
        return withContext(ioDispatcher) {
            writeMutex.withLock {
                try {
                    currentCoroutineContext().ensureActive()
                    if (sessionId.isBlank() || operationId.isBlank()) {
                        throw AdapterFailure(CoreStoreError.Invalid)
                    }
                    if (isSampleSession(sessionId)) throw AdapterFailure(CoreStoreError.Refused)
                    verifyGeneration(generation)
                    val day = requireIsoDate(dayISO)
                    val zone = requireZone(zoneID)
                    if (expectedRevision < 0L) throw AdapterFailure(CoreStoreError.Invalid)
                    if (!journal) {
                        Result.Ok(block(day, zone))
                    } else {
                        val path = resolveAdmittedJournalPath(sessionId) ?: throw AdapterFailure(CoreStoreError.Unavailable)
                        val ticket = CoreRuntime.BiohackAdmission.Ticket(
                            path, CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE, operationId, generation,
                        )
                        CoreRuntime.BiohackAdmission.withTicket(ticket, "biohack.mealDoses") {
                            verifyGeneration(generation)
                            Result.Ok(block(day, zone))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: AdapterFailure) {
                    // A missing reply may follow a durable change, including a completed take-back.
                    if (journal && failure.error == CoreStoreError.UnknownCommit) {
                        revisionCounter.compareAndSet(expectedRevision, expectedRevision + 1)
                    }
                    Result.Err(failure.error)
                } catch (_: JSONException) {
                    Result.Err(CoreStoreError.Decode)
                } catch (_: IllegalArgumentException) {
                    Result.Err(CoreStoreError.Invalid)
                } catch (_: IllegalStateException) {
                    Result.Err(CoreStoreError.Refused)
                } catch (_: UnsatisfiedLinkError) {
                    Result.Err(CoreStoreError.Unavailable)
                } catch (_: Throwable) {
                    Result.Err(CoreStoreError.Storage)
                }
            }
        }
    }

    private fun callRequired(op: String, args: JSONObject): JSONObject {
        if (!runtimeAvailable()) throw AdapterFailure(CoreStoreError.Unavailable)
        val raw = runtimeCall(op, args.toString())
            ?: throw AdapterFailure(if (CoreRuntime.refusedByStoreLatch(op)) CoreStoreError.Refused else CoreStoreError.Unavailable)
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") throw AdapterFailure(CoreStoreError.Unavailable)
        val obj = JSONObject(trimmed)
        if (obj.has("error") && !obj.isNull("error")) {
            throw AdapterFailure(CoreStoreError.fromWireCode(obj.optString("error")))
        }
        return obj
    }

    private fun callWriteRequired(op: String, args: JSONObject): JSONObject {
        if (!runtimeAvailable()) throw AdapterFailure(CoreStoreError.Unavailable)
        val raw = runtimeCall(op, args.toString())
            ?: throw AdapterFailure(if (CoreRuntime.refusedByStoreLatch(op)) CoreStoreError.Refused else CoreStoreError.UnknownCommit)
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") throw AdapterFailure(CoreStoreError.UnknownCommit)
        val obj = try {
            JSONObject(trimmed)
        } catch (_: JSONException) {
            throw AdapterFailure(CoreStoreError.UnknownCommit)
        }
        if (obj.has("error") && !obj.isNull("error")) {
            throw AdapterFailure(CoreStoreError.fromWireCode(obj.optString("error")))
        }
        return obj
    }

    private fun callOptional(op: String, args: JSONObject): JSONObject? =
        callOptional(op, args.toString())

    private fun callOptional(op: String, argsJson: String): JSONObject? {
        if (!runtimeAvailable()) return null
        val raw = try {
            runtimeCall(op, argsJson)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        } ?: return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return try {
            JSONObject(trimmed).takeUnless { it.has("error") && !it.isNull("error") }
        } catch (_: JSONException) {
            null
        }
    }

    private fun readPlanJson(sessionId: String): String? =
        hostPlanReader?.invoke(sessionId)

    private fun readHostSettings(sessionId: String): HostSettingsSnapshot =
        hostSettingsReader?.invoke(sessionId) ?: HostSettingsSnapshot()

    private fun resolveAdmittedJournalPath(sessionId: String): String? {
        val path = hostJournalPathProvider?.invoke(sessionId)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val ticket = CoreRuntime.BiohackAdmission.currentTicket()
        if (ticket != null && path != ticket.dbPath) throw AdapterFailure(CoreStoreError.Stale)
        return path
    }

    private fun encodeZoneRecord(zone: ZoneId, now: Instant): JSONObject {
        val rules = zone.rules
        if (rules.isFixedOffset) {
            return JSONObject().put("offsetSec", rules.getOffset(now).totalSeconds)
        }
        val start = now.minusSeconds(10L * 366L * GOOSE_DAY_SECONDS)
        val end = now.plusSeconds(366L * GOOSE_DAY_SECONDS)
        val transitions = JSONArray()
        var cursor = start
        while (transitions.length() < 128) {
            val next = rules.nextTransition(cursor) ?: break
            if (next.instant.isAfter(end)) break
            transitions.put(
                JSONObject()
                    .put("epochSec", next.instant.epochSecond)
                    .put("offsetSec", next.offsetAfter.totalSeconds),
            )
            cursor = next.instant
        }
        val out = JSONObject().put("offsetSec", rules.getOffset(start).totalSeconds)
        if (transitions.length() > 0) out.put("transitions", transitions)
        return out
    }

    private fun attachMealWriteContext(args: JSONObject, sessionId: String, zone: ZoneId): String {
        val path = resolveAdmittedJournalPath(sessionId) ?: throw AdapterFailure(CoreStoreError.Unavailable)
        val now = Instant.now()
        args.put("zone", encodeZoneRecord(zone, now)).put("nowEpochSec", now.epochSecond).put("dbPath", path)
        return path
    }

    private fun ensureMealDosesSettled(response: JSONObject, dbPath: String, dayISO: String, zone: ZoneId): Boolean {
        if (response.optBoolean("dosesSettled", false)) return true
        val now = Instant.now()
        val retry = callOptional("biohack.mealDoses", JSONObject().put("dbPath", dbPath).put("dayIso", dayISO)
            .put("zone", encodeZoneRecord(zone, now)).put("nowEpochSec", now.epochSecond))
        return retry != null && retry.optInt("changed", -1) >= 0
    }

    private fun parseWeightDraftKg(stagedRaw: String): Double? {
        val trimmed = stagedRaw.trim()
        if (trimmed.startsWith("weightKg=", ignoreCase = true) ||
            trimmed.startsWith("weight_kg=", ignoreCase = true) ||
            trimmed.startsWith("weightKg:", ignoreCase = true) ||
            trimmed.startsWith("weight_kg:", ignoreCase = true)
        ) {
            val sep = trimmed.indexOfFirst { it == '=' || it == ':' }
            if (sep < 0) throw AdapterFailure(CoreStoreError.Invalid)
            return trimmed.substring(sep + 1).trim().toDoubleOrNull()
                ?: throw AdapterFailure(CoreStoreError.Invalid)
        }
        if (trimmed.startsWith("{")) {
            val obj = runCatchingJson(trimmed)
            if (obj != null && obj.has("weightKg") && !obj.has("startDay")) {
                return obj.optFiniteDouble("weightKg") ?: throw AdapterFailure(CoreStoreError.Invalid)
            }
        }
        return null
    }

    private fun applySettingMutation(
        current: HostSettingsSnapshot,
        rawPayload: String,
    ): Pair<String, HostSettingsSnapshot> {
        val trimmed = rawPayload.trim()
        if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            val id = obj.optString("settingId", "food.settings").ifBlank { "food.settings" }
            val nextConsent = if (obj.has("consent")) obj.getBoolean("consent") else current.consent
            // Revoking consent immediately disables online lookup and model estimates (DC-P3FBW-545).
            val nextOnline = if (!nextConsent) {
                false
            } else if (obj.has("online")) {
                obj.getBoolean("online")
            } else {
                current.online
            }
            val nextEstimates = if (!nextConsent) {
                false
            } else if (obj.has("estimates")) {
                obj.getBoolean("estimates")
            } else {
                current.estimates
            }
            val nextMetric = if (obj.has("metric")) obj.getBoolean("metric") else current.metric
            val nextWriteBack = if (obj.has("writeBack")) obj.getBoolean("writeBack") else current.writeBack
            val nextCountries = obj.optJSONArray("countries")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it, "").trim().takeIf(String::isNotEmpty) }
            } ?: current.countries
            val nextPinned = obj.optJSONArray("pinnedNutrients")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it, "").trim().takeIf(String::isNotEmpty) }.distinct()
            } ?: current.pinnedNutrients
            return id to HostSettingsSnapshot(
                consent = nextConsent,
                metric = nextMetric,
                pinnedNutrients = nextPinned,
                countries = nextCountries,
                online = nextOnline,
                estimates = nextEstimates,
                writeBack = nextWriteBack,
            )
        }

        // Blocker #21: Accept both `key=value` and `key:value` (e.g. `writeBack=true` and `writeBack:true`).
        val sepIdx = trimmed.indexOfFirst { it == '=' || it == ':' }
        if (sepIdx <= 0) throw AdapterFailure(CoreStoreError.Invalid)
        val key = trimmed.substring(0, sepIdx).trim()
        val value = trimmed.substring(sepIdx + 1).trim()
        return when (key) {
            "consent" -> {
                val on = value.toBooleanStrictOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                "consent" to current.copy(
                    consent = on,
                    online = if (on) current.online else false,
                    estimates = if (on) current.estimates else false,
                )
            }
            "online" -> {
                val on = value.toBooleanStrictOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                if (on && !current.consent) throw AdapterFailure(CoreStoreError.Refused)
                "online" to current.copy(online = on)
            }
            "estimates" -> {
                val on = value.toBooleanStrictOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                if (on && !current.consent) throw AdapterFailure(CoreStoreError.Refused)
                "estimates" to current.copy(estimates = on)
            }
            "metric" -> {
                val on = value.toBooleanStrictOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                "metric" to current.copy(metric = on)
            }
            "writeBack", "health_connect_write" -> {
                val on = value.toBooleanStrictOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                "writeBack" to current.copy(writeBack = on)
            }
            "pinnedNutrients" -> {
                val keys = value.split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
                "pinnedNutrients" to current.copy(pinnedNutrients = keys)
            }
            "countries" -> {
                val codes = value.split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
                if (codes.isEmpty()) throw AdapterFailure(CoreStoreError.Invalid)
                "countries" to current.copy(countries = codes)
            }
            else -> throw AdapterFailure(CoreStoreError.Invalid)
        }
    }

    private fun lookupCatalogueItem(itemId: String): CachedCatalogueItem? {
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) return null
        catalogueItemsById[cleanId]?.let { return it }
        val fetched = callOptional("food.item", JSONObject().put("id", cleanId)) ?: return null
        val view = parseAndCacheItem(fetched)
        return if (view.id == cleanId) catalogueItemsById[cleanId] else null
    }

    private fun validateCaptureLine(line: StagedCaptureLine): StagedCaptureLine {
        if (line.lineId.isBlank() || (line.grams != null && line.grams !in 1.0..5_000.0)) throw AdapterFailure(CoreStoreError.Invalid)
        val slot = line.mealSlot?.let(::normalizeMealSlot)
        if (line.itemId == null && line.itemJson == null && line.kcal != null) {
            if (line.name.isBlank() || !line.kcal.isFinite() || line.kcal <= 0.0 || line.kcal > 20_000.0 ||
                listOfNotNull(line.proteinG, line.carbsG, line.fatG).any { !it.isFinite() || it < 0.0 }) {
                throw AdapterFailure(CoreStoreError.Invalid)
            }
            return line.copy(mealSlot = slot)
        }
        val raw = line.itemJson ?: lookupCatalogueItem(line.itemId ?: line.lineId)?.rawJson
            ?: throw AdapterFailure(CoreStoreError.Invalid)
        val item = parseAndCacheItem(JSONObject(raw))
        if (line.grams == null && item.portionTotals == null) throw AdapterFailure(CoreStoreError.Invalid)
        val scaled = item.scaled(line.grams)
        if (item.id.isBlank() || item.name.isBlank() || (line.itemId != null && item.id != line.itemId) ||
            scaled["energy_kcal"]?.let { it.isFinite() && it >= 0.0 } != true) throw AdapterFailure(CoreStoreError.Invalid)
        return line.copy(itemId = item.id, itemJson = raw, name = item.name, kcal = scaled["energy_kcal"],
            proteinG = scaled["protein_g"], carbsG = scaled["carbs_g"], fatG = scaled["fat_g"], mealSlot = slot)
    }

    /** Shared by the app staging tray and direct adapter commits. */
    public fun resolveCaptureLine(payload: String, entityId: String?): StagedCaptureLine? = try {
        val text = payload.trim()
        val encoded = if (text.toDoubleOrNull() != null) "grams:$text" else text
        val fallback = if (encoded.startsWith("quick:") || encoded.startsWith("item:")) emptyList() else listOfNotNull(entityId)
        parseEncodedCaptureLines(encoded, fallback).singleOrNull()?.let(::validateCaptureLine)
    } catch (_: AdapterFailure) {
        null
    } catch (_: JSONException) {
        null
    }

    private fun parseEncodedCaptureLines(
        rawDraft: String,
        fallbackLineIds: List<String>,
    ): List<StagedCaptureLine> {
        val trimmed = rawDraft.trim()
        var parsedItemId: String? = null
        var parsedQuickName: String? = null
        var parsedGrams: Double? = null
        var parsedKcal: Double? = null
        var parsedProtein: Double? = null
        var parsedCarbs: Double? = null
        var parsedFat: Double? = null
        var parsedSlot: String? = null

        if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            parsedItemId = obj.optNonBlank("itemId")
            parsedQuickName = obj.optNonBlank("name")
            parsedGrams = obj.optFiniteDouble("grams")
            parsedKcal = obj.optFiniteDouble("kcal")
            parsedProtein = obj.optFiniteDouble("proteinG")
            parsedCarbs = obj.optFiniteDouble("carbsG")
            parsedFat = obj.optFiniteDouble("fatG")
            parsedSlot = obj.optNonBlank("mealSlot")
        } else if (trimmed.contains(':') || trimmed.contains('=')) {
            val clauses = trimmed.split(';')
            for (clause in clauses) {
                val sep = clause.indexOfFirst { it == '=' || it == ':' }
                if (sep <= 0) continue
                val k = clause.substring(0, sep).trim()
                val v = clause.substring(sep + 1).trim()
                if (v.isEmpty()) continue
                when (k) {
                    "item", "itemId" -> parsedItemId = v
                    "quick", "name" -> parsedQuickName = v
                    "grams" -> parsedGrams = v.toDoubleOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                    "kcal" -> parsedKcal = v.toDoubleOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                    "protein", "proteinG" -> parsedProtein = v.toDoubleOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                    "carbs", "carbsG" -> parsedCarbs = v.toDoubleOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                    "fat", "fatG" -> parsedFat = v.toDoubleOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                    "slot", "mealSlot" -> parsedSlot = normalizeMealSlot(v)
                }
            }
        }

        // Explicit quick nutrition line supplied by user
        if (parsedKcal != null) {
            if (fallbackLineIds.size > 1 || parsedItemId != null) throw AdapterFailure(CoreStoreError.Invalid)
            if (!parsedKcal.isFinite() || parsedKcal <= 0.0 || parsedKcal > 20_000.0) {
                throw AdapterFailure(CoreStoreError.Invalid)
            }
            val name = parsedQuickName
                ?: fallbackLineIds.firstOrNull { it.isNotBlank() && it != "quick" }
                ?: throw AdapterFailure(CoreStoreError.Invalid)
            return listOf(
                StagedCaptureLine(
                    lineId = fallbackLineIds.firstOrNull()?.ifBlank { "quick" } ?: "quick",
                    name = name,
                    itemJson = null,
                    grams = parsedGrams ?: 100.0,
                    kcal = parsedKcal,
                    proteinG = parsedProtein,
                    carbsG = parsedCarbs,
                    fatG = parsedFat,
                    mealSlot = parsedSlot,
                    origin = "quick",
                ),
            )
        }

        val targetIds = buildList<String> {
            parsedItemId?.takeIf { it.isNotBlank() }?.let { add(it) }
            fallbackLineIds.forEach { id ->
                if (id.isNotBlank() && id !in this) add(id)
            }
        }
        if (targetIds.isEmpty()) throw AdapterFailure(CoreStoreError.Invalid)

        return targetIds.flatMap { id ->
            val trimmedId = id.trim()
            val isStructuredLine = trimmedId.startsWith("{") ||
                trimmedId.contains(';') ||
                trimmedId.startsWith("item:", ignoreCase = true) ||
                trimmedId.startsWith("item=", ignoreCase = true) ||
                trimmedId.startsWith("quick:", ignoreCase = true) ||
                trimmedId.startsWith("quick=", ignoreCase = true)
            if (isStructuredLine && trimmedId != trimmed) {
                parseEncodedCaptureLines(trimmedId, fallbackLineIds = emptyList())
            } else {
                val cached = lookupCatalogueItem(trimmedId)
                    ?: throw AdapterFailure(CoreStoreError.Invalid)
                val grams = parsedGrams ?: cached.view.defaultGrams
                if (grams != null && (!grams.isFinite() || grams <= 0.0 || grams > 5_000.0)) {
                    throw AdapterFailure(CoreStoreError.Invalid)
                }
                listOf(
                    StagedCaptureLine(
                        lineId = trimmedId,
                        name = cached.view.name,
                        itemJson = cached.rawJson,
                        grams = grams,
                        portionLabel = if (parsedGrams == null) cached.view.servingLabel else null,
                        mealSlot = parsedSlot,
                        origin = "search",
                        itemId = cached.view.id,
                    ),
                )
            }
        }
    }

    private fun parseMealEditPayload(
        draftId: String,
        rawPayload: String,
        fallbackMealId: String,
        day: LocalDate?,
        zone: ZoneId?,
    ): MealEditDraft {
        val trimmed = rawPayload.trim()
        if (trimmed.isEmpty()) throw AdapterFailure(CoreStoreError.Invalid)
        if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            val mealId = obj.optNonBlank("mealId") ?: fallbackMealId
            val grams = if (obj.has("grams") && !obj.isNull("grams")) {
                obj.optDouble("grams", Double.NaN).takeIf { it.isFinite() }
                    ?: throw AdapterFailure(CoreStoreError.Invalid)
            } else {
                null
            }
            val timeText = obj.optNonBlank("time")
            val atSec = when {
                obj.has("atEpochSec") && !obj.isNull("atEpochSec") -> obj.optLong("atEpochSec", -1L)
                timeText != null && day != null && zone != null -> resolveWallClockOnDay(timeText, day, zone)
                else -> null
            }
            val hasSlotKey = obj.has("slot") || obj.has("mealSlot")
            val rawSlot = obj.optNonBlank("slot") ?: obj.optNonBlank("mealSlot")
            val normalizedSlot = rawSlot?.let(::normalizeMealSlot)
            return MealEditDraft(
                draftId = draftId,
                mealId = mealId,
                grams = grams,
                atEpochSec = atSec,
                mealSlot = normalizedSlot,
                changeMealSlot = hasSlotKey,
                wallTimeText = timeText,
            )
        }

        var resolvedMealId = fallbackMealId
        var grams: Double? = null
        var wallTime: String? = null
        var atEpochSec: Long? = null
        var slot: String? = null
        var changeSlot = false

        val clauses = trimmed.split(';')
        var recognizedAny = false
        for (clause in clauses) {
            val sep = clause.indexOfFirst { it == '=' || it == ':' }
            if (sep <= 0) continue
            val key = clause.substring(0, sep).trim()
            val value = clause.substring(sep + 1).trim()
            when (key) {
                "mealId", "entryId", "id" -> {
                    recognizedAny = true
                    if (value.isNotEmpty()) resolvedMealId = value
                }
                "grams" -> {
                    recognizedAny = true
                    if (value.isNotEmpty()) {
                        grams = value.toDoubleOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                    }
                }
                "time" -> {
                    recognizedAny = true
                    if (value.isNotEmpty()) {
                        wallTime = value
                        if (day != null && zone != null) {
                            atEpochSec = resolveWallClockOnDay(value, day, zone)
                        }
                    }
                }
                "at", "atEpochSec" -> {
                    recognizedAny = true
                    if (value.isNotEmpty()) {
                        atEpochSec = value.toLongOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
                    }
                }
                "slot", "meal", "mealSlot" -> {
                    recognizedAny = true
                    changeSlot = true
                    slot = if (value.isEmpty()) null else normalizeMealSlot(value)
                }
            }
        }
        if (!recognizedAny) throw AdapterFailure(CoreStoreError.Invalid)

        return MealEditDraft(
            draftId = draftId,
            mealId = resolvedMealId,
            grams = grams,
            atEpochSec = atEpochSec,
            mealSlot = slot,
            changeMealSlot = changeSlot,
            wallTimeText = wallTime,
        )
    }

    private fun resolveWallClockOnDay(rawTime: String, day: LocalDate, zone: ZoneId): Long {
        val match = STRICT_24H_TIME_REGEX.matchEntire(rawTime) ?: throw AdapterFailure(CoreStoreError.Invalid)
        val hour = match.groupValues[1].toIntOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
        val minute = match.groupValues[2].toIntOrNull() ?: throw AdapterFailure(CoreStoreError.Invalid)
        if (hour !in 0..23 || minute !in 0..59) throw AdapterFailure(CoreStoreError.Invalid)
        val ldt = LocalDateTime.of(day, LocalTime.of(hour, minute))
        val validOffsets = zone.rules.getValidOffsets(ldt)
        if (validOffsets.size != 1) {
            throw AdapterFailure(CoreStoreError.Invalid)
        }
        return ldt.toEpochSecond(validOffsets[0])
    }

    private fun normalizeMealSlot(raw: String): String =
        when (raw.trim().lowercase(Locale.US)) {
            "breakfast" -> "breakfast"
            "lunch" -> "lunch"
            "dinner" -> "dinner"
            "snack" -> "snack"
            else -> throw AdapterFailure(CoreStoreError.Invalid)
        }

    private data class FoodGoals(val plan: String? = null, val fixedKcal: Double? = null)

    /** A saved diet plan takes precedence over the independent food.goal.kcal preference.
     * Read once per projection. A burn estimate alone is never a configured goal. */
    private fun readFoodGoals(sessionId: String): FoodGoals {
        val plan = readPlanJson(sessionId)?.takeIf { it.isNotBlank() }
        if (plan != null) return FoodGoals(plan = plan)
        val fixed = hostFixedGoalReader?.invoke(sessionId)?.takeIf { it.isFinite() && it > 0.0 }
            ?: return FoodGoals()
        // Let FoodTargets validate the fixed goal without giving it a measured/formula fallback.
        val calories = callOptional("food.goals", JSONObject().put("fixedKcal", fixed))?.optJSONObject("calories")
        return FoodGoals(fixedKcal = calories?.takeIf { it.optString("basis") == "fixed" }
            ?.optFiniteDouble("kcal")?.takeIf { it > 0.0 })
    }

    private fun resolveDayGoalKcal(goals: FoodGoals, dayISO: String, energyPlan: JSONObject?): Double? {
        val planRaw = goals.plan ?: return goals.fixedKcal
        val planObj = runCatchingJson(planRaw) ?: return null
        if (planObj.optBoolean("hideNumbers", false)) return null
        val burnForPlan = energyPlan?.optFiniteDouble("measuredMeanKcal")
            ?: energyPlan?.optFiniteDouble("allDaysMeanKcal")
            ?: energyPlan?.optFiniteDouble("formulaTdeeKcal")
        val kcalPerKg = energyPlan?.optFiniteDouble("observedKcalPerKg")
        val args = buildPersonArgs(callOptional("read.body", "{}"), burnForPlan, kcalPerKg)
            .put("plan", planRaw)
            .put("day", dayISO)
            .put("burnedByDay", energyPlan?.optJSONObject("burnedByDay") ?: JSONObject())
            .put("dismissedWorkouts", JSONArray())
        return callOptional("food.planDay", args)?.optFiniteDouble("dayKcal")?.takeIf { it > 0.0 }
            ?: callOptional("food.planResolve", args)?.optFiniteDouble("dayKcal")?.takeIf { it > 0.0 }
            ?: planObj.takeIf { it.optString("steering") == "manual" }?.optFiniteDouble("fixedKcal")?.takeIf { it > 0.0 }
    }

    private fun buildPersonArgs(bodyJson: JSONObject?, burnKcal: Double?, kcalPerKg: Double?): JSONObject {
        val out = JSONObject()
        bodyJson?.optFiniteDouble("weightKg")?.let { out.put("weightKg", it) }
        bodyJson?.optFiniteDouble("heightCm")?.let { out.put("heightCm", it) }
        if (bodyJson != null && bodyJson.has("ageYears") && !bodyJson.isNull("ageYears")) {
            out.put("age", bodyJson.optInt("ageYears"))
        }
        out.put("sex", bodyJson?.optString("sex", "").orEmpty())
        burnKcal?.let { out.put("burnKcal", it) }
        kcalPerKg?.let { out.put("kcalPerKg", it) }
        return out
    }

    private fun parseWeighInsKg(bodySnap: JSONObject?, bodyJson: JSONObject?): List<Double> {
        val arr = bodySnap?.optJSONArray("weighIns") ?: bodySnap?.optJSONArray("weight")
        val out = ArrayList<Double>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val value = arr.optJSONObject(i)?.optFiniteDouble("value")?.takeIf { it > 0.0 } ?: continue
                out.add(value)
            }
        }
        if (out.isEmpty()) {
            bodyJson?.optFiniteDouble("weightKg")?.takeIf { it > 0.0 }?.let(out::add)
        }
        return out
    }

    /**
     * Read the intake flux only. Energy detail already includes basal in each covered bucket,
     * so sending it as active energy would count basal twice.
     */
    private fun callGooseFoodDaySnapshot(
        day: LocalDate,
        dayStartEpochSec: Long,
        nowSec: Long,
        zone: ZoneId,
        meals: List<ScopedMeal>,
    ): JSONObject? {
        val entriesJson = JSONArray()
        for (meal in meals) {
            for (entry in meal.view.entries) {
                val obj = JSONObject()
                    .put("id", entry.id)
                    .put("loggedAtEpochSec", entry.loggedAt)
                    .put("name", entry.name)
                    .put("kcal", entry.totals["energy_kcal"] ?: 0.0)
                    .put("proteinG", entry.totals["protein_g"] ?: 0.0)
                    .put("carbsG", entry.totals["carbs_g"] ?: 0.0)
                    .put("fatG", entry.totals["fat_g"] ?: 0.0)
                entry.brand?.takeIf { it.isNotBlank() }?.let { obj.put("brand", it) }
                entry.grams?.takeIf { it.isFinite() && it > 0.0 }?.let { obj.put("grams", it) }
                entry.totals["fiber_g"]?.takeIf { it.isFinite() }?.let { obj.put("fiberG", it) }
                entry.totals["alcohol_g"]?.takeIf { it.isFinite() }?.let { obj.put("alcoholG", it) }
                entriesJson.put(obj)
            }
        }

        val args = JSONObject()
            .put("dayIso", day.toString())
            .put("dayStartEpochSec", dayStartEpochSec)
            .put("entries", entriesJson)
            .put("activeEnergy", JSONArray())
            .put("zone", encodeZoneRecord(zone, Instant.ofEpochSecond(nowSec)))

        return callOptional("goose.foodDay", args)
    }

    private fun decodeFloat32Base64OrNull(rawBase64: String?): FloatArray? {
        val clean = rawBase64?.trim()?.takeIf { it.isNotEmpty() && it.length % 4 == 0 } ?: return null
        val bytes = try {
            Base64.getDecoder().decode(clean)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.isEmpty() || bytes.size % 4 != 0) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { idx ->
            java.lang.Float.intBitsToFloat(buffer.getInt(idx * 4))
        }
    }

    private fun sampleFedStateFromSnapshot(
        gooseFoodSnapshot: JSONObject?,
        epochs: List<Long>,
        effectiveHorizon: Long,
    ): List<Double?>? {
        if (gooseFoodSnapshot == null) return null
        val intakePerHour = decodeFloat32Base64OrNull(gooseFoodSnapshot.optString("intakeKcalPerHour", ""))
            ?: return null
        val snapStart = gooseFoodSnapshot.optLong("dayStartEpochSec", Long.MIN_VALUE)
        if (snapStart == Long.MIN_VALUE || intakePerHour.size < 2) return null
        val lastIdx = intakePerHour.size - 1
        return epochs.map { ts ->
            if (ts > effectiveHorizon || ts !in snapStart..(snapStart + GOOSE_DAY_SECONDS)) {
                null
            } else {
                val frac = ((ts - snapStart).toDouble() / GOOSE_DAY_SECONDS.toDouble()).coerceIn(0.0, 1.0)
                val sampleIdx = (frac * lastIdx).toInt().coerceIn(0, lastIdx)
                val rate = intakePerHour[sampleIdx].toDouble()
                rate.takeIf { it.isFinite() }
            }
        }
    }

    /** Food.day owns the aggregate. Exclude later entries when comparing a still-open day. */
    private fun intakeThrough(day: JSONObject, meals: List<ScopedMeal>, cutoff: Long?): Double? {
        if (cutoff == null) return null
        val totals = day.optJSONObject("totals")?.optFiniteDouble("energy_kcal")
        if (meals.isEmpty()) {
            return totals?.takeIf { it > 0 } ?: day.optFiniteDouble("otherKcal")?.takeIf { it > 0 }
        }
        val entries = meals.flatMap { it.view.entries }
        if (entries.none { it.loggedAt > cutoff }) {
            if (totals != null) return totals.takeIf { it >= 0 }
            val mealTotals = meals.mapNotNull { it.view.totals["energy_kcal"] }
            if (mealTotals.size == meals.size) return mealTotals.sum()
        }
        val elapsed = entries.filter { it.loggedAt <= cutoff }
        if (elapsed.isEmpty() || elapsed.any { it.totals["energy_kcal"] == null }) return null
        return elapsed.sumOf { it.totals.getValue("energy_kcal") }
    }

    private fun JSONObject?.hasElapsed(): Boolean = this?.optJSONObject("elapsed") != null

    /** EnergyEngine owns all expenditure and gap attribution. Never scale buckets to match a total. */
    private fun energyTimeline(
        detail: JSONObject?,
        start: Long,
        end: Long,
        nowSec: Long,
        bedtimeSec: Long?,
    ): FoodEnergyTimeline {
        val elapsed = detail?.optJSONObject("elapsed")
        val from = elapsed?.optLong("dayStartSec", start) ?: start
        val through = elapsed?.optLong("dayEndSec", end) ?: end
        val cutoff = (elapsed?.optLong("cutoffSec", Long.MIN_VALUE) ?: minOf(nowSec, through))
            .takeIf { it in from..through }
        val total = elapsed?.optFiniteDouble("totalKcal")?.takeIf { it > 0 && cutoff != null }
        val raw = elapsed?.optJSONArray("points")
        val points = ArrayList<FoodBurnPoint>()
        if (total != null && cutoff != null && raw != null) {
            for (i in 0 until raw.length()) {
                val point = raw.optJSONObject(i) ?: break
                val epoch = point.optLong("epochSec", Long.MIN_VALUE)
                val kcal = point.optFiniteDouble("kcal") ?: break
                val gap = point.opt("estimatedGap") as? Boolean ?: break
                val previous = points.lastOrNull()
                if (epoch !in from..cutoff || kcal < 0 ||
                    (previous != null && (epoch <= previous.epochSec || kcal < previous.kcal))) break
                points.add(FoodBurnPoint(epoch, kcal, gap))
            }
            // Reject incomplete curves without losing the independent summary.
            val last = points.lastOrNull()
            if (points.size != raw.length() || last == null || last.epochSec != cutoff ||
                kotlin.math.abs(last.kcal - total) > 0.001) points.clear()
        }
        return FoodEnergyTimeline(
            dayStartSec = from,
            dayEndSec = through,
            cutoffSec = cutoff,
            bedtimeSec = bedtimeSec?.takeIf { it in from..through },
            totalKcal = total,
            coveredSec = elapsed?.optLong("coveredSec", -1)?.takeIf { it >= 0 },
            coveredKcal = elapsed?.optFiniteDouble("coveredKcal")?.takeIf { it >= 0 },
            uncoveredBasalKcal = elapsed?.optFiniteDouble("uncoveredBasalKcal")?.takeIf { it >= 0 },
            elapsedCoverage = elapsed?.optFiniteDouble("coverage")?.takeIf { it in 0.0..1.0 },
            rateKcalPerHour = elapsed?.optFiniteDouble("rateKcalPerHour")?.takeIf { it >= 0 },
            points = points,
            confidenceLabel = detail?.optJSONObject("selected")?.optNonBlank("confidenceLabel"),
        )
    }

    private fun buildDayTrace(
        timeline: FoodEnergyTimeline,
        meals: List<ScopedMeal>,
        legacyDetail: JSONObject?,
        gooseFoodSnapshot: JSONObject?,
    ): DayTraceAxes {
        val from = timeline.dayStartSec
        val cutoff = timeline.cutoffSec ?: return DayTraceAxes(emptyList(), emptyList(), emptyList())
        val entries = meals.flatMap { it.view.entries }
            .filter { it.loggedAt in from..cutoff && it.loggedAt < timeline.dayEndSec }
            .sortedBy { it.loggedAt }
        val timed = entries.isNotEmpty() && entries.all { it.totals["energy_kcal"] != null }
        val burn = timeline.points.associate { it.epochSec to it.kcal }
        val legacy = legacyDetail?.takeIf {
            (it.optJSONArray("points")?.length() ?: 0) > 0 ||
                (gooseFoodSnapshot?.has("burnKcalPerHour") == true && it.optJSONObject("selected") != null)
        }
        val epochs = sortedSetOf(from, cutoff)
        if (legacy == null) {
            epochs.addAll(burn.keys)
            if (timed) entries.forEach { epochs.add(it.loggedAt) }
        }
        // Retain hourly intake samples for readers of the pre-elapsed projection.
        if (timeline.totalKcal == null && burn.isEmpty()) {
            val end = if (legacy == null) cutoff else timeline.dayEndSec
            for (hour in 1L..minOf(48L, (end - from) / 3600L)) epochs.add(from + hour * 3600L)
        }
        val times = epochs.toList()
        var consumed = 0.0
        var entryIndex = 0
        val eaten = times.map { ts ->
            if (!timed || ts > cutoff) return@map null
            while (entryIndex < entries.size && entries[entryIndex].loggedAt <= ts) {
                consumed += entries[entryIndex++].totals.getValue("energy_kcal")
            }
            consumed
        }
        // Burn and meals have independent timestamps. A meal never creates a synthetic burn observation.
        val burned = if (legacy != null) legacyRates(times, from, cutoff, legacy, gooseFoodSnapshot)
            else times.map { burn[it] }
        return DayTraceAxes(times, eaten, burned)
    }

    /** Older detail responses only carried rates. Never use these in place of an elapsed result. */
    private fun legacyRates(
        epochs: List<Long>,
        fromSec: Long,
        effectiveHorizon: Long,
        energyDetail: JSONObject,
        gooseFoodSnapshot: JSONObject?,
    ): List<Double?> {
        val dayStartTs = energyDetail.optFiniteDouble("dayStartTs") ?: fromSec.toDouble()
        val pointsArr = energyDetail.optJSONArray("points")
        val selected = energyDetail.optJSONObject("selected")
        val hasMeasuredBurn = (selected?.optFiniteDouble("total") ?: 0.0) > 0.0
        val snapshotBurnRates = if (hasMeasuredBurn) {
            decodeFloat32Base64OrNull(gooseFoodSnapshot?.optString("burnKcalPerHour", ""))
        } else {
            null
        }

        // Blocker #23: Keep burn strictly null when measured burn points/rates are absent.
        return when {
            pointsArr != null && pointsArr.length() > 0 -> {
                data class BurnSegment(val startSec: Double, val endSec: Double, val kpm: Double)
                val segments = ArrayList<BurnSegment>(pointsArr.length())
                for (i in 0 until pointsArr.length()) {
                    val p = pointsArr.optJSONObject(i) ?: continue
                    val start = dayStartTs + (p.optFiniteDouble("start") ?: continue)
                    val dur = p.optFiniteDouble("duration")?.takeIf { it > 0.0 } ?: continue
                    val kpm = p.optFiniteDouble("kcalPerMinute")?.takeIf { it >= 0.0 } ?: continue
                    segments.add(BurnSegment(start, start + dur, kpm))
                }
                if (segments.isEmpty()) {
                    epochs.map { null }
                } else {
                    epochs.map { ts ->
                        if (ts > effectiveHorizon) {
                            null
                        } else {
                            var sum = 0.0
                            val t = ts.toDouble()
                            for (seg in segments) {
                                if (seg.startSec >= t) continue
                                val overlapSec = (minOf(seg.endSec, t) - maxOf(seg.startSec, fromSec.toDouble()))
                                    .coerceAtLeast(0.0)
                                sum += (overlapSec / 60.0) * seg.kpm
                            }
                            sum
                        }
                    }
                }
            }
            snapshotBurnRates != null && snapshotBurnRates.size >= 2 && snapshotBurnRates.any { it > 0f } -> {
                val snapStart = gooseFoodSnapshot?.optLong("dayStartEpochSec", fromSec) ?: fromSec
                val interval = GOOSE_DAY_SECONDS.toDouble() / snapshotBurnRates.lastIndex
                epochs.map { ts ->
                    if (ts > effectiveHorizon || ts !in snapStart..(snapStart + GOOSE_DAY_SECONDS)) return@map null
                    var sum = 0.0
                    for (i in 0 until snapshotBurnRates.lastIndex) {
                        val start = snapStart + interval * i
                        val end = minOf(ts.toDouble(), start + interval)
                        val overlap = end - maxOf(start, fromSec.toDouble())
                        if (overlap <= 0.0) continue
                        val rate = snapshotBurnRates[i].toDouble()
                        if (!rate.isFinite()) return@map null
                        sum += rate * overlap / 3600.0
                    }
                    sum
                }
            }
            else -> epochs.map { null }
        }
    }

    private fun formatMealSummaryTitle(kind: String, entries: List<CoreFoodEntryView>): String {
        val named = entries.mapNotNull { it.name.trim().takeIf(String::isNotEmpty) }
        return when {
            named.size == 1 -> named[0]
            named.size == 2 -> "${named[0]}, ${named[1]}"
            named.size > 2 -> "${named[0]}, ${named[1]} + ${named.size - 2} more"
            else -> kind.ifBlank { "Meal" }.replaceFirstChar { it.titlecase(Locale.US) }
        }
    }

    private fun findMeal(meals: List<ScopedMeal>, mealId: String): ScopedMeal? =
        meals.singleOrNull { it.scopedId == mealId }
            ?: meals.singleOrNull { meal -> meal.view.entries.any { it.id == mealId } }

    private val CoreFoodEntryView.canWeighRecipe: Boolean
        get() = foodId?.startsWith("recipe:") == true && grams == null && per100g == null && totals["energy_kcal"] != null

    /**
     * Resolves an entry key strictly: exact entry ID match wins; a scoped group ID resolves ONLY
     * when that meal contains a single entry (`entries.size == 1`). Multi-entry group IDs are
     * flagged as `ambiguousGroup = true` rather than guessing the first item.
     */
    private fun resolveTargetEntry(meals: List<ScopedMeal>, id: String): EntryLookupResult {
        val exactEntries = meals.flatMap { it.view.entries }.filter { it.id == id }
        if (exactEntries.size == 1) {
            return EntryLookupResult(entry = exactEntries.single(), ambiguousGroup = false)
        }
        if (exactEntries.size > 1) {
            return EntryLookupResult(entry = null, ambiguousGroup = true)
        }
        val matchedGroup = meals.singleOrNull { it.scopedId == id }
            ?: return EntryLookupResult(entry = null, ambiguousGroup = false)
        val groupEntries = matchedGroup.view.entries
        return when (groupEntries.size) {
            0 -> EntryLookupResult(entry = null, ambiguousGroup = false)
            1 -> EntryLookupResult(entry = groupEntries.single(), ambiguousGroup = false)
            else -> EntryLookupResult(entry = null, ambiguousGroup = true)
        }
    }

    private fun encodeTakeBackUndoToken(dayISO: String, ids: List<String>, doses: List<String>, operation: String? = null): String {
        val payload = JSONObject()
            .put("day", dayISO)
            .put("ids", JSONArray(ids))
            .put("doses", JSONArray(doses))
            .put("operation", operation)
            .toString()
        return "takeBack:" + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
    }

    private fun encodeRevertEditUndoToken(dayISO: String, expectedVersion: String, previousVersion: String): String? {
        if (expectedVersion.isBlank() || previousVersion.isBlank()) return null
        val payload = JSONObject()
            .put("day", dayISO)
            .put("expected", expectedVersion)
            .put("previous", previousVersion)
            .toString()
        return "revertEdit:" + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
    }

    private fun encodeRestoreUndoToken(dayISO: String, entriesJsonArray: String): String {
        val payload = JSONObject()
            .put("day", dayISO)
            .put("entries", JSONArray(entriesJsonArray))
            .toString()
        return "restore:" + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
    }

    private fun decodeBase64Json(encoded: String): JSONObject {
        val bytes = try {
            Base64.getUrlDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            throw AdapterFailure(CoreStoreError.Invalid)
        }
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    // Same private directory and lifetime as the admitted journal's 15 minute Undo window.
    // Keep version pairs and take-back IDs across process death. Never offer unrelated journal actions.
    private fun undoFile(sessionId: String): File {
        val path = resolveAdmittedJournalPath(sessionId) ?: throw AdapterFailure(CoreStoreError.Unavailable)
        return File("$path.food-undo")
    }

    private fun undoRows(file: File): MutableList<JSONObject> {
        if (!file.exists()) return mutableListOf()
        val rows = JSONArray(file.readText())
        val now = System.currentTimeMillis()
        return (0 until rows.length()).mapNotNullTo(mutableListOf()) { i ->
            rows.optJSONObject(i)?.takeIf { it.optLong("expires") > now }
        }
    }

    private fun saveUndoRows(file: File, rows: List<JSONObject>) {
        val temp = File.createTempFile("food-undo-", ".tmp", file.parentFile)
        try {
            FileOutputStream(temp).use {
                it.write(JSONArray(rows).toString().toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun recordActiveUndoToken(sessionId: String, dayISO: String, undoToken: String) {
        val file = undoFile(sessionId)
        val rows = undoRows(file)
        rows.add(0, JSONObject().put("session", sessionId).put("day", dayISO)
            .put("token", undoToken).put("expires", System.currentTimeMillis() + 15 * 60_000L))
        saveUndoRows(file, rows)
    }

    private fun removeActiveUndoToken(sessionId: String, dayISO: String, undoToken: String) {
        val file = undoFile(sessionId)
        val rows = undoRows(file)
        if (rows.removeAll { it.optString("session") == sessionId && it.optString("day") == dayISO && it.optString("token") == undoToken }) {
            saveUndoRows(file, rows)
        }
    }

    // Neither the journal path nor any draft text belongs in the food database.
    private fun intakeScope(path: String, session: String, day: String): String =
        UUID.nameUUIDFromBytes(JSONArray(listOf(path, session, day)).toString().toByteArray()).toString()

    private fun intakeReplayKey(session: String, day: String, generation: Long, revision: Long, operation: String): String {
        val path = resolveAdmittedJournalPath(session) ?: throw AdapterFailure(CoreStoreError.Unavailable)
        return intakeScope(path, session, day) + ":$generation:$revision:$operation"
    }

    private fun readDayWithIntakes(session: String, day: String): JSONObject {
        val args = JSONObject().put("day", day)
        if (!isSampleSession(session)) resolveAdmittedJournalPath(session)?.let {
            args.put("intakeScope", intakeScope(it, session, day))
        }
        return callRequired("food.day", args)
    }

    private fun readUndoTokens(sessionId: String, dayISO: String, day: JSONObject?): List<String> {
        if (isSampleSession(sessionId) || resolveAdmittedJournalPath(sessionId) == null) return emptyList()
        val active = day?.optJSONObject("foodIntakes")
        val tokens = linkedSetOf<String>()
        val paired = mutableSetOf<String>()
        for (row in undoRows(undoFile(sessionId))) {
            if (row.optString("session") != sessionId || row.optString("day") != dayISO) continue
            val token = row.optNonBlank("token") ?: continue
            if (token.startsWith("takeBack:")) {
                val payload = decodeBase64Json(token.removePrefix("takeBack:"))
                val operation = payload.optNonBlank("operation")
                if (operation != null) {
                    // Never resurrect consumed or edited meals from a stale mixed-note sidecar.
                    val ids = active?.optJSONArray(operation) ?: continue
                    if (ids.toString() != payload.getJSONArray("ids").toString()) continue
                    paired.add(operation)
                }
            }
            tokens.add(token)
        }
        if (active != null) for (operation in active.keys()) {
            if (operation in paired) continue
            val ids = active.getJSONArray(operation)
            tokens.add(encodeTakeBackUndoToken(dayISO, List(ids.length()) { ids.getString(it) }, emptyList(), operation))
        }
        return tokens.toList()
    }

    private fun resolveMealHistoryIds(
        anchorDay: LocalDate,
        entries: List<CoreFoodEntryView>,
        requestedItemId: String?,
        missingOut: MutableList<String>,
    ): List<String> {
        if (entries.isEmpty()) return emptyList()
        val targetEntry: CoreFoodEntryView? = if (!requestedItemId.isNullOrBlank()) {
            val byId = entries.filter { it.id == requestedItemId }
            if (byId.size == 1) {
                byId.first()
            } else {
                val byFoodId = entries.filter { it.foodId == requestedItemId }
                val byName = entries.filter { it.name.equals(requestedItemId, ignoreCase = true) }
                when {
                    byFoodId.size == 1 -> byFoodId.first()
                    byFoodId.size > 1 || byName.size > 1 -> {
                        missingOut.add("ambiguous_item_history")
                        return emptyList()
                    }
                    byName.size == 1 -> byName.first()
                    else -> {
                        missingOut.add("item_not_in_meal")
                        return emptyList()
                    }
                }
            }
        } else if (entries.size == 1) {
            entries.first()
        } else {
            // Multiple entries with no explicit itemId: refuse ambiguous tie when same-name entries lack unique foodId.
            val distinctNames = entries.map { it.name.trim().lowercase(Locale.US) }
            if (distinctNames.size != distinctNames.distinct().size) {
                missingOut.add("ambiguous_item_history")
                return emptyList()
            }
            entries.first()
        }

        val canonicalFoodId = targetEntry?.foodId?.trim()?.takeIf { it.isNotEmpty() }
        val canonicalName = targetEntry?.name?.trim()?.lowercase(Locale.US).orEmpty()
        if (canonicalFoodId == null && canonicalName.isEmpty()) return emptyList()

        // If two entries in the meal share the same name and lack distinct foodIds, refuse ambiguous history routing.
        if (canonicalFoodId == null && entries.count { it.name.trim().lowercase(Locale.US) == canonicalName } > 1) {
            missingOut.add("ambiguous_item_history")
            return emptyList()
        }

        val matches = ArrayList<String>()
        for (offset in 1L..14L) {
            val iso = anchorDay.minusDays(offset).toString()
            val priorJson = callOptional("food.day", JSONObject().put("day", iso)) ?: continue
            val priorMeals = parseMeals(iso, priorJson)
            for (m in priorMeals) {
                for (e in m.view.entries) {
                    val matched = if (canonicalFoodId != null) {
                        e.foodId == canonicalFoodId
                    } else {
                        e.foodId.isNullOrBlank() && e.name.trim().lowercase(Locale.US) == canonicalName
                    }
                    if (matched) matches.add(e.id)
                }
            }
        }
        return matches
    }

    private fun parseMeals(dayISO: String, dayJson: JSONObject): List<ScopedMeal> {
        val mealsArr = dayJson.optJSONArray("meals") ?: return emptyList()
        val out = ArrayList<ScopedMeal>(mealsArr.length())
        for (index in 0 until mealsArr.length()) {
            val m = mealsArr.optJSONObject(index) ?: continue
            val kind = m.optString("kind", "meal").ifBlank { "meal" }
            val start = m.optLong("start", 0L)
            val entries = parseEntryList(m.optJSONArray("entries"))
            val totals = parseNumbers(m.optJSONObject("totals"))
            val motif = m.optNonBlank("motif")
            // Stable meal key anchored to sorted entry IDs so reordering or editing one item's grams preserves identity.
            val anchorKey = entries.map { it.id }.filter { it.isNotBlank() }.sorted().joinToString("+")
                .ifBlank { "$kind:$start:$index" }
            val scopedId = "meal:$dayISO:$anchorKey"
            out.add(
                ScopedMeal(
                    scopedId = scopedId,
                    view = CoreFoodMealView(
                        kind = kind,
                        start = start,
                        entries = entries,
                        totals = totals,
                        motif = motif,
                    ),
                ),
            )
        }
        return out
    }

    private fun parseEntryList(arr: JSONArray?): List<CoreFoodEntryView> {
        if (arr == null) return emptyList()
        val out = ArrayList<CoreFoodEntryView>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            out.add(
                CoreFoodEntryView(
                    id = obj.optString("id", ""),
                    loggedAt = obj.optLong("loggedAt", 0L),
                    day = obj.optString("day", ""),
                    meal = obj.optNonBlank("meal"),
                    foodId = obj.optNonBlank("foodId"),
                    name = obj.optString("name", ""),
                    brand = obj.optNonBlank("brand"),
                    grams = obj.optFiniteDouble("grams"),
                    portionLabel = obj.optNonBlank("portionLabel"),
                    totals = parseNumbers(obj.optJSONObject("totals")),
                    per100g = obj.optJSONObject("per100g")?.let(::parseNumbers),
                    origin = obj.optString("origin", ""),
                    healthId = obj.optNonBlank("healthId"),
                ),
            )
        }
        return out
    }

    private fun parseAndCacheItemList(arr: JSONArray?): List<CoreFoodItemView> {
        if (arr == null) return emptyList()
        val out = ArrayList<CoreFoodItemView>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseAndCacheItem)?.let(out::add)
        }
        return out
    }

    private fun parseAndCacheItem(json: JSONObject): CoreFoodItemView {
        val view = CoreFoodItemView(
            id = json.optString("id", ""),
            source = json.optString("source", ""),
            name = json.optString("name", ""),
            brand = json.optNonBlank("brand"),
            servingG = json.optFiniteDouble("servingG"),
            servingLabel = json.optNonBlank("servingLabel"),
            per100g = parseNumbers(json.optJSONObject("per100g")),
            portionTotals = json.optJSONObject("portionTotals")?.let(::parseNumbers),
            barcode = json.optNonBlank("barcode"),
            estimatedFrom = json.optNonBlank("estimatedFrom"),
            estimatedCount = json.optJSONArray("estimatedKeys")?.length() ?: 0,
            nameEn = json.optNonBlank("nameEn"),
        )
        if (view.id.isNotBlank()) {
            catalogueItemsById[view.id] = CachedCatalogueItem(view = view, rawJson = json.toString())
        }
        return view
    }

    private fun parseNumbers(json: JSONObject?): Map<String, Double> {
        if (json == null) return emptyMap()
        val out = LinkedHashMap<String, Double>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = json.optDouble(k, Double.NaN)
            if (v.isFinite()) out[k] = v
        }
        return out
    }

    private data class NoteReview(
        val candidates: List<NoteDraftCandidate>,
        val unrecognised: List<String> = emptyList(),
    )

    /**
     * Parses Quick Note candidates strictly (`Blocker #18`):
     * 1. Explicit dose amount + recognized dose unit + compound name (`120 mg caffeine`, `magnesium 400 mg`).
     * 2. Explicit positive calorie amount + food name (`420 kcal Greek yoghurt`, `Greek yoghurt 420 kcal`).
     * 3. Catalogue-matched food item (`food.search`) with real `per100g["energy_kcal"]` scaled by grams.
     */
    private fun parseOfflineQuickNoteCandidates(text: String, epochSec: Long): NoteReview {
        val segments = text.split(Regex("""[,;\n]+|\band\b""", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (segments.isEmpty()) return NoteReview(emptyList(), listOf(text))

        val catalogue by lazy { doseCatalogue() }
        val out = ArrayList<NoteDraftCandidate>(segments.size)
        val unrecognised = mutableListOf<String>()
        segments.forEachIndexed { idx, seg ->
            // A suggestion can account for the name and amount without accounting
            // for timing, site or other text. Keep those words in input order.
            fun recognise(candidate: NoteDraftCandidate, rawName: String, tail: String? = null) {
                out.add(candidate)
                TIME_CLAUSE_SUFFIX_REGEX.find(rawName)?.let { unrecognised.add(it.value.trim()) }
                if (!tail.isNullOrBlank()) unrecognised.add(tail.trim())
            }

            val leadingDose = DOSE_LEADING_REGEX.matchEntire(seg)
            val trailingDose = if (leadingDose == null) DOSE_TRAILING_REGEX.matchEntire(seg) else null
            val leadingKcal = KCAL_LEADING_REGEX.matchEntire(seg)
            val trailingKcal = if (leadingKcal == null) KCAL_TRAILING_REGEX.matchEntire(seg) else null

            val rawDoseName = leadingDose?.groupValues?.get(3) ?: trailingDose?.groupValues?.get(1)
            val doseName = rawDoseName?.replace(TIME_CLAUSE_SUFFIX_REGEX, "")?.trim()?.removePrefix("of ")
            val spec = doseName?.let { name ->
                catalogue.singleOrNull { it.id.equals(name, true) || it.name.equals(name, true) }
            }
            if (spec != null) {
                val amountRaw = leadingDose?.groupValues?.get(1) ?: trailingDose!!.groupValues[2]
                val unitRaw = leadingDose?.groupValues?.get(2) ?: trailingDose!!.groupValues[3]
                val amount = amountRaw.toDoubleOrNull()
                val normalizedUnit = normalizeQuickNoteDoseUnit(unitRaw)
                val compoundSlug = spec.id
                if (amount != null && (amount * 1000).isFinite() && amount > 0.0 && normalizedUnit != null) {
                    val displayCompound = spec.name
                    recognise(
                        NoteDraftCandidate(
                            itemId = "note_dose_${idx}_$compoundSlug",
                            kind = "dose",
                            label = "$displayCompound · $amountRaw ${unitRaw.lowercase(Locale.US)}",
                            epochSec = epochSec,
                            compoundId = compoundSlug,
                            doseAmount = amount,
                            doseUnit = normalizedUnit,
                        ),
                        requireNotNull(rawDoseName), trailingDose?.groupValues?.get(4),
                    )
                    return@forEachIndexed
                }
            } else if (leadingKcal != null || trailingKcal != null) {
                val kcalRaw = leadingKcal?.groupValues?.get(1) ?: trailingKcal!!.groupValues[2]
                val rawFoodName = leadingKcal?.groupValues?.get(2) ?: trailingKcal!!.groupValues[1]
                val foodRaw = rawFoodName.replace(TIME_CLAUSE_SUFFIX_REGEX, "").trim()
                val kcal = kcalRaw.toDoubleOrNull()
                if (kcal != null && kcal.isFinite() && kcal > 0.0 && kcal <= 20_000.0 && foodRaw.isNotEmpty()) {
                    recognise(
                        NoteDraftCandidate(
                            itemId = "note_food_$idx",
                            kind = "food",
                            label = "$foodRaw · $kcalRaw kcal",
                            kcal = kcal,
                            epochSec = epochSec,
                        ),
                        rawFoodName, trailingKcal?.groupValues?.get(3),
                    )
                    return@forEachIndexed
                }
            } else {
                val gramsMatch = GRAMS_FOOD_REGEX.matchEntire(seg)
                val requestedGrams = gramsMatch?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it in 1.0..5_000.0 }
                val rawQuery = gramsMatch?.groupValues?.get(2) ?: seg
                val cleanQuery = rawQuery.replace(TIME_CLAUSE_SUFFIX_REGEX, "").trim()
                if ((gramsMatch == null || requestedGrams != null) && cleanQuery.length >= 2) {
                    val searchJson = callOptional("food.search", JSONObject().put("query", cleanQuery).put("limit", 5))
                    val matched = parseAndCacheItemList(searchJson?.optJSONArray("items"))
                        .singleOrNull { item -> item.name.equals(cleanQuery, true) && (item.captureKcal ?: -1.0) > 0.0 }
                    if (matched != null) {
                        val rawItemJson = catalogueItemsById[matched.id]?.rawJson
                        val grams = requestedGrams ?: matched.servingG?.takeIf { it in 1.0..5_000.0 }
                        if (grams == null && matched.portionTotals == null) {
                            unrecognised.add(seg)
                            return@forEachIndexed
                        }
                        val amount = grams?.let { "$it g" } ?: "1 portion, weight not recorded"
                        val scaled = matched.scaled(grams)
                        val scaledKcal = scaled["energy_kcal"]
                        if (rawItemJson != null && scaledKcal != null && scaledKcal > 0.0) {
                            recognise(
                                NoteDraftCandidate(
                                    itemId = "note_food_${idx}_${matched.id}",
                                    kind = "food",
                                    label = matched.name + " · $amount · $scaledKcal kcal",
                                    kcal = scaledKcal,
                                    proteinG = scaled["protein_g"],
                                    carbsG = scaled["carbs_g"],
                                    fatG = scaled["fat_g"],
                                    epochSec = epochSec,
                                    itemJson = rawItemJson,
                                    grams = grams,
                                ),
                                rawQuery,
                            )
                            return@forEachIndexed
                        }
                    }
                }
            }
            unrecognised.add(seg)
        }
        val version = UUID.nameUUIDFromBytes(text.toByteArray(Charsets.UTF_8))
        return NoteReview(out.map { it.copy(itemId = it.itemId + ":" + version) }, unrecognised)
    }

    private fun normalizeQuickNoteDoseUnit(raw: String): String? =
        when (raw.trim().lowercase(Locale.US)) {
            "mg" -> "MG"
            "mcg", "ug", "µg" -> "MCG"
            "g", "gm" -> "G"
            else -> null
        }

    private data class DoseSpec(val id: String, val name: String, val halfLifeHours: Double, val formulation: String)

    private fun doseCatalogue(): List<DoseSpec> {
        val specs = callOptional("pk.catalog", JSONObject().put("revision", "bundled"))?.optJSONArray("specs")
            ?: return emptyList()
        return (0 until specs.length()).mapNotNull { index ->
            val spec = specs.optJSONObject(index) ?: return@mapNotNull null
            if (spec.optString("unitFamily") != "MASS" || spec.optString("defaultRoute") != "ORAL") return@mapNotNull null
            DoseSpec(
                spec.optNonBlank("id") ?: return@mapNotNull null,
                spec.optNonBlank("name") ?: return@mapNotNull null,
                spec.optJSONObject("model")?.optFiniteDouble("halfLifeHours")?.takeIf { it > 0.0 } ?: return@mapNotNull null,
                spec.optNonBlank("defaultFormulation") ?: return@mapNotNull null,
            )
        }
    }

    private val STRICT_24H_TIME_REGEX = Regex("""^\s*(\d{1,2}):([0-5]\d)\s*$""")
    private val DOSE_LEADING_REGEX = Regex("""^(\d+(?:\.\d+)?)\s*(mg|mcg|µg|ug|g|gm|iu|units?|ml)\b\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val DOSE_TRAILING_REGEX = Regex("""^([a-zA-Z][a-zA-Z0-9\- ]*?)\s+(\d+(?:\.\d+)?)\s*(mg|mcg|µg|ug|g|gm|iu|units?|ml)\b(.*)$""", RegexOption.IGNORE_CASE)
    private val KCAL_LEADING_REGEX = Regex("""^(\d+(?:\.\d+)?)\s*kcal\b\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val KCAL_TRAILING_REGEX = Regex("""^(.+?)\s+(\d+(?:\.\d+)?)\s*kcal\b(.*)$""", RegexOption.IGNORE_CASE)
    private val GRAMS_FOOD_REGEX = Regex("""^(\d+(?:\.\d+)?)\s*g\b\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val TIME_CLAUSE_SUFFIX_REGEX = Regex("""\s+\b(after|before|at|with)\s+(breakfast|lunch|dinner|bed|noon|morning|evening).*$""", RegexOption.IGNORE_CASE)

    private fun runCatchingJson(raw: String): JSONObject? = try {
        JSONObject(raw)
    } catch (_: JSONException) {
        null
    }

    private fun JSONObject.optNonBlank(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key, "").trim().takeIf { it.isNotEmpty() }

    private fun JSONObject.optFiniteDouble(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key, Double.NaN).takeIf { it.isFinite() }
}
