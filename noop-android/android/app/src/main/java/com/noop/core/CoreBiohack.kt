package com.noop.core

import com.noop.domain.GooseSessionClocks
import android.content.Context
import android.util.Log
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackStoreMode
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MealTimingSource
import com.noop.biohack.StackConfirmReceiptWire
import com.noop.biohack.StackUndoOutcome
import com.noop.biohack.StackUndoStatus
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.noop.data.AdherenceScopeWindowDto
import com.noop.data.AdherenceSummaryDto
import com.noop.data.BiomarkerDrawPointV4Dto
import com.noop.data.BiomarkerIntervalDto
import com.noop.data.CompositeFenceTokenDto
import com.noop.data.CoreFenceTokenDto
import com.noop.data.DoseDetailDto
import com.noop.data.DoseDetailSnapshotV4Dto
import com.noop.data.DoseDetailTabDto
import com.noop.data.DoseUnitCode
import com.noop.data.DosesLeftOutDto
import com.noop.data.DueGroupDto
import com.noop.data.GoldenSnapshotContract
import com.noop.data.HardwareConsoleSnapshotDto
import com.noop.data.InjectionSiteCode
import com.noop.data.InventoryLotDto
import com.noop.data.JournalFenceTokenDto
import com.noop.data.LotSupplyAlertDto
import com.noop.data.MetricDeltaDto
import com.noop.data.PhaseLockNightCurvesPageDto
import com.noop.data.PhaseLockTriggerCode
import com.noop.data.ProgramRollupDto
import com.noop.data.ProgramSummaryDto
import com.noop.data.RrWindowSnapshotDto
import com.noop.data.SiteRotationStatusDto
import com.noop.data.Spacetime36hSnapshotDto
import com.noop.data.StackRecipeDto
import com.noop.data.VialBenchSnapshotDto
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kotlin bridge to the Swift `biohack.*` ops in `CoreBiohack.swift` (`biohack.snapshot24h`, `biohack.overlay`,
 * `biohack.doseDetail`, and the journal ops `biohack.dueGroups`, `biohack.programHorizon`,
 * `biohack.programResponseRollup`, `biohack.adherenceCalendar`, `biohack.vialLots`, `biohack.stackRecipes`,
 * `biohack.reconstituteVial`, and the PK answers of spec §2: `biohack.caffeineAtBedtime`, `biohack.caffeineOnBoard`,
 * `biohack.mealTiming`, `biohack.dosePreview`, `biohack.steadyState`, `biohack.trialProtocolAdvice`,
 * `biohack.regimeShifts`, `biohack.spo2Deviation`), backed by
 * `goose_biohack.sqlite`. The journal answers decode into the golden contract's own DTOs, so live and fixture Doors
 * read one shape.
 *
 * Every response type here carries **every** key of its Swift struct, with the same name: a key this bridge forgets
 * does not fail, it reads as null and shows a zero on a screen. A key the core sends with an enum name this app does
 * not know throws instead, which surfaces as [CoreBiohackException] and the caller's fallback.
 *
 * Every op is `suspend` and crosses into [Dispatchers.IO] itself at the [CoreRuntime.call]
 * boundary so main-thread/composition static guards (`p07_main_thread.py`) and runtime dispatcher
 * tests hold unconditionally.
 */
object CoreBiohack {
    const val SNAPSHOT_24H = "biohack.snapshot24h"
    const val OVERLAY = "biohack.overlay"
    const val DOSE_DETAIL = "biohack.doseDetail"
    const val DUE_GROUPS = "biohack.dueGroups"
    const val USABLE_LOTS = "biohack.usableLots"
    const val RECIPE_DOSES = "biohack.recipeDoses"
    const val DOOR_BUNDLE = "biohack.doorBundle"
    const val PROGRAM_HORIZON = "biohack.programHorizon"
    const val PROGRAM_RESPONSE_ROLLUP = "biohack.programResponseRollup"
    const val ADHERENCE_CALENDAR = "biohack.adherenceCalendar"
    const val VIAL_LOTS = "biohack.vialLots"
    const val STACK_RECIPES = "biohack.stackRecipes"
    const val SAVE_STACK_RECIPE = "biohack.saveStackRecipe"
    const val DELETE_STACK_RECIPE = "biohack.deleteStackRecipe"

    const val LEVEL_CHOICE = "biohack.levelChoice"

    private const val TAG = "CoreBiohack"

    /** Whether the native core is loaded (or a test seam stands in for it). */
    val available: Boolean
        get() = callSeam != null || CoreRuntime.available

    /**
     * Test-only stand-in for JNI: when set, it answers in place of [CoreRuntime.call] on the
     * worker thread so JVM tests can verify off-main dispatch and wire codecs.
     */
    @Volatile
    internal var callSeam: ((op: String, args: String) -> String?)? = null

    init {
        // `CoreRuntime.call` runs a `biohack.*` op only on a thread inside the journal gate's Swift side, which [timed]
        // takes: any other route to the core with this file's path is refused before it reaches JNI.
        CoreRuntime.biohackCallPermit = { BiohackFileGate.journal.swiftSideHeldByCurrentThread }
        com.noop.corebridge.BehavioursAdapter.journalGate = { call -> BiohackFileGate.journal.swiftSide(call) }
    }

    /** Canonical path to Android's `goose_biohack.sqlite` database for Swift `CoreBiohack` ops. */
    fun defaultDbPath(context: Context): String =
        context.applicationContext.getDatabasePath(BiohackStoreProvider.DEFAULT_DB_NAME).absolutePath

    // ---- Wire DTOs (mirroring CoreBiohack.swift) ----

    data class Snapshot24hArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
        val riverStartEpochSec: Long? = null,
        val riverEndEpochSec: Long? = null,
        val bedtimeEpochSec: Long? = null,
        val mealEpochsSec: List<Long>? = null,
        val forecastDays: Int? = null,
        val maxLookbackHalfLifeHours: Double? = null,
        /**
         * The wearer's body for the ethanol curve ([CoreBodyContext.forPk]). Absent sends neither body key, which is
         * the core's standard body (75 kg, "unspecified") and the answer every caller got before spec §1.1.
         */
        val body: CoreBodyContext.Body? = null,
    )

    data class Snapshot24hResponse(
        val riverStartEpochSec: Long,
        val riverEndEpochSec: Long,
        val sampleCount: Int,
        val nowEpochSec: Long,
        val rivers: List<CoreGooseWire.CoreSubstancesSnapshot.River>,
        val onBoard: List<CoreGooseWire.CoreSubstancesSnapshot.OnBoard>,
        val onBoardMassTotalMg: Double,
        val forecasts: List<CoreGooseWire.CoreSubstancesSnapshot.Forecast>,
        val overlaps: List<CoreGooseWire.CoreSubstancesSnapshot.Overlap>,
        val dueCheckIns: List<CoreGooseWire.CheckIn>,
        val almostGoneIds: List<String> = emptyList(),
        val withoutLevelIds: List<String> = emptyList(),
        /** Core's active stack recipes, program summaries, scored lots and per-schedule site advice (`InjectionSiteAdvisor`). */
        val stackRecipes: List<StackRecipeDto> = emptyList(),
        val programs: List<ProgramSummaryDto> = emptyList(),
        val inventoryLots: List<InventoryLotDto> = emptyList(),
        val siteRecommendations: Map<String, InjectionSiteCode> = emptyMap(),
        /** `Assumes 75 kg`, beside a level of alcohol. Null when the weight was given. */
        val weightAssumed: String? = null,
    ) {
        fun toCoreSubstancesSnapshot(): CoreGooseWire.CoreSubstancesSnapshot =
            CoreGooseWire.CoreSubstancesSnapshot(
                riverStartEpochSec = riverStartEpochSec,
                riverEndEpochSec = riverEndEpochSec,
                nowEpochSec = nowEpochSec,
                rivers = rivers,
                onBoard = onBoard,
                onBoardMassTotalMg = onBoardMassTotalMg,
                forecasts = forecasts,
                overlaps = overlaps,
                dueCheckIns = dueCheckIns,
                almostGoneIds = almostGoneIds,
                withoutLevelIds = withoutLevelIds,
                weightAssumed = weightAssumed,
            )
    }

    data class OverlayArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val endDayIso: String,
        val windowDays: Int? = null,
        val compoundIds: List<String>? = null,
        val days: List<CoreGooseWire.TrendsInputs.Day>? = null,
        val mealEpochsSec: List<Long>? = null,
        val maxLookbackHalfLifeHours: Double? = null,
    )

    data class OverlayItem(
        val compoundId: String,
        val slot: Int,
        val days: Int,
        val displayUnitLabel: String,
        val pkMeanCanonical: Float32Samples,
        val pkPeakCanonical: Float32Samples? = null,
        val pkTroughCanonical: Float32Samples? = null,
        val preStartBaselineRhrBpm: Double? = null,
        val recent14dMeanRhrBpm: Double? = null,
        val deltaRhrBpm: Double? = null,
        val preStartBaselineHrvMs: Double? = null,
        val recent14dMeanHrvMs: Double? = null,
        val deltaHrvMs: Double? = null,
    )

    data class OverlayResponse(
        val endDayIso: String,
        val overlays: List<OverlayItem>,
    )

    data class DoseDetailArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val compoundId: String,
        val nowEpochSec: Long,
        val startDayIso: String? = null,
        val endDayIso: String? = null,
        /** The core reads this many nights itself; with it neither [startDayIso] nor [outcomes] is sent. */
        val nightsBack: Int? = null,
        val curveWindowHours: Double? = null,
        val mealEpochsSec: List<Long>? = null,
        val outcomes: List<CoreGooseWire.DoseDetailInputs.Outcome>? = null,
        val behaviours: List<CoreGooseWire.DoseDetailInputs.Behaviour>? = null,
        val sleepCovariateKey: String? = null,
        /** The wearer's body for the ethanol curve; absent is the core's standard body, as before. */
        val body: CoreBodyContext.Body? = null,
    )

    data class SessionNoteWire(
        val id: String,
        val recordedAtEpochSec: Long,
        val text: String,
    )

    data class DoseHistoryRow(
        val id: String,
        val takenAtEpochSec: Long,
        val doseAmount: Double,
        val doseUnit: DoseUnit,
        val doseMg: Double,
        val route: Route?,
        val formulation: Formulation,
        val fedState: FedState,
        val doseUnknown: Boolean,
        val note: String,
        val injectionSite: String? = null,
        val lotId: String? = null,
        val presetId: String? = null,
        val programId: String? = null,
        val sessionNotes: List<SessionNoteWire>,
    )

    /** The window's nights with the compound, without it and with no score, for one outcome (Swift `DoseNights.Count`). */
    data class NightCount(val metricKey: String, val with: Int, val without: Int, val gaps: Int, val leftOut: Int = 0)

    /** A night of the core's window (`nights`): `with`, `without`, `gap` or `leftOut`, and each outcome the strap gave. */
    data class DosePageNight(val dayIso: String, val kind: String, val values: Map<String, Double>)

    data class NightsNeeded(val with: Int, val without: Int)

    data class DoseDetailResponse(
        val compoundId: String,
        val displayName: String,
        val displayUnitLabel: String,
        val halfLifeHours: Double? = null,
        val overrideHalfLifeHours: Double? = null,
        /** Null when nobody can give a level: the compound has no curve, or it was taken and no dose of it can be used. Never 0 then. */
        val activeNowCanonical: Double?,
        /** The doses that are in none of the levels here. [history] has them all. */
        val dosesLeftOut: DosesLeftOutDto? = null,
        val clearBelowEpochSec: Long? = null,
        val curveStartEpochSec: Long,
        val curveEndEpochSec: Long,
        val curveStepSec: Long,
        val curveSamples: Float32Samples,
        val history: List<DoseHistoryRow>,
        val analysis: CoreGooseWire.CoreDoseDetailSnapshot? = null,
        val activeLot: InventoryLotDto? = null,
        val siteHistory: List<InjectionSiteCode> = emptyList(),
        val recommendedSite: InjectionSiteCode? = null,
        val biomarkerDeltas: List<BiomarkerIntervalDto> = emptyList(),
        val analysisDto: DoseDetailDto? = null,
        val nightCounts: List<NightCount> = emptyList(),
        val nights: List<DosePageNight> = emptyList(),
        /** How many nights with the compound and without it a comparison needs, for the page that says how many are missing. */
        val nightsNeeded: NightsNeeded? = null,
        /** `Assumes 75 kg`, beside a level of alcohol. Null when a weight was given, and for every other compound. */
        val weightAssumed: String? = null,
    )

    data class DoorBundleArgs(
        val dbPath: String? = null,
        val whoopDbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
        val todayIso: String,
        val calendarBackDays: Int = 83,
        val calendarAheadDays: Int = 6,
    )

    @Serializable
    data class DoorBundleResponse(
        val dayIso: String,
        val dueGroups: List<DueGroupDto>,
        val activeLotAlerts: List<LotSupplyAlertDto> = emptyList(),
        val inventoryLots: List<InventoryLotDto> = emptyList(),
        val stackRecipes: List<StackRecipeDto> = emptyList(),
        val programs: List<ProgramSummaryDto> = emptyList(),
        val programRollups: List<ProgramRollupDto> = emptyList(),
        val adherenceSummary: AdherenceSummaryDto,
        val siteRecommendations: Map<String, InjectionSiteCode> = emptyMap(),
    )

    // ---- Suspend Entry Points ----

    suspend fun snapshot24h(input: Snapshot24hArgs): Snapshot24hResponse = withContext(Dispatchers.IO) {
        timed(SNAPSHOT_24H, { encode(input) }, { CoreRuntime.call(SNAPSHOT_24H, it) }) { decodeSnapshot24h(it) }
    }

    suspend fun overlay(input: OverlayArgs): OverlayResponse = withContext(Dispatchers.IO) {
        timed(OVERLAY, { encode(input) }, { CoreRuntime.call(OVERLAY, it) }) { decodeOverlay(it) }
    }

    /** One curve a plot holds: its shares of the compound's peak, evenly over the window. */
    class LevelCurve(val compoundId: String, val slot: Int, val shares: FloatArray)

    /** Which curves one plot draws, in order, and which it leaves out (Swift `GooseLevelChoice`). */
    data class LevelChoice(val drawn: List<String>, val notDrawn: List<String>)

    /**
     * The core's choice among [curves] (`biohack.levelChoice`). [moment] is now, or null for a day that is over;
     * [figure] is the compound the page is about, and comes first. Pure: nothing is read.
     */
    suspend fun levelChoice(
        curves: List<LevelCurve>, windowStart: Long, windowEnd: Long, moment: Long?, figure: String?,
    ): LevelChoice = withContext(Dispatchers.IO) {
        fun encode() = JSONObject()
            .put("curves", JSONArray(curves.map {
                JSONObject().put("compoundId", it.compoundId).put("slot", it.slot)
                    .put("samples", Float32Base64.encode(it.shares))
            }))
            .put("windowStartEpochSec", windowStart).put("windowEndEpochSec", windowEnd)
            .apply { moment?.let { put("momentEpochSec", it) }; figure?.let { put("figureCompoundId", it) } }
        timed(LEVEL_CHOICE, { encode() }, { CoreRuntime.call(LEVEL_CHOICE, it) }) { o ->
            fun ids(key: String) = o.getJSONArray(key).let { a -> List(a.length()) { a.getJSONObject(it).getString("compoundId") } }
            LevelChoice(ids("drawn"), ids("notDrawn"))
        }
    }

    suspend fun doseDetail(input: DoseDetailArgs): DoseDetailResponse = withContext(Dispatchers.IO) {
        timed(DOSE_DETAIL, { encode(input) }, { CoreRuntime.call(DOSE_DETAIL, it) }) { decodeDoseDetail(it) }
    }

    suspend fun doorBundle(input: DoorBundleArgs): DoorBundleResponse = withContext(Dispatchers.IO) {
        timed(DOOR_BUNDLE, { encode(input) }, { CoreRuntime.call(DOOR_BUNDLE, it) }) { decodeDoorBundle(it) }
    }

    // ---- Wire Encoders & Decoders ----

    internal fun encode(a: Snapshot24hArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("nowEpochSec", a.nowEpochSec)
        .putIf("riverStartEpochSec", a.riverStartEpochSec)
        .putIf("riverEndEpochSec", a.riverEndEpochSec)
        .putIf("bedtimeEpochSec", a.bedtimeEpochSec)
        .putIf("mealEpochsSec", a.mealEpochsSec?.let { JSONArray(it) })
        .putIf("forecastDays", a.forecastDays)
        .optNum("maxLookbackHalfLifeHours", a.maxLookbackHalfLifeHours)
        .body(a.body)

    internal fun encode(a: OverlayArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("endDayIso", a.endDayIso)
        .putIf("windowDays", a.windowDays)
        .putIf("compoundIds", a.compoundIds?.let { JSONArray(it) })
        .putIf("days", a.days?.let { days ->
            JSONArray(
                days.map { d ->
                    JSONObject().put("dayIso", d.dayIso)
                        .optNum("hrvMs", d.hrvMs)
                        .optNum("restingHrBpm", d.restingHrBpm)
                        .optNum("sleepMinutes", d.sleepMinutes)
                        .optNum("recoveryPct", d.recoveryPct)
                        .optNum("dayStrain", d.dayStrain)
                        .optNum("spo2Pct", d.spo2Pct)
                },
            )
        })
        .putIf("mealEpochsSec", a.mealEpochsSec?.let { JSONArray(it) })
        .optNum("maxLookbackHalfLifeHours", a.maxLookbackHalfLifeHours)

    internal fun encode(a: DoorBundleArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("whoopDbPath", a.whoopDbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("nowEpochSec", a.nowEpochSec)
        .put("todayIso", a.todayIso)
        .put("calendarBackDays", a.calendarBackDays)
        .put("calendarAheadDays", a.calendarAheadDays)

    internal fun encode(a: DoseDetailArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("compoundId", a.compoundId)
        .put("nowEpochSec", a.nowEpochSec)
        .putIf("startDayIso", a.startDayIso)
        .putIf("endDayIso", a.endDayIso)
        .putIf("nightsBack", a.nightsBack)
        .optNum("curveWindowHours", a.curveWindowHours)
        .putIf("mealEpochsSec", a.mealEpochsSec?.let { JSONArray(it) })
        .putIf("outcomes", a.outcomes?.let { list ->
            JSONArray(
                list.map { o ->
                    JSONObject().put("key", o.key)
                        .put("polarity", o.polarity.name)
                        .put("values", JSONArray(o.values.map { v -> v?.let(::numberValue) ?: JSONObject.NULL }))
                },
            )
        })
        .putIf("behaviours", a.behaviours?.let { list ->
            JSONArray(
                list.map { b ->
                    JSONObject().put("canonical", b.canonical)
                        .putIf("displayName", b.displayName)
                        .put("answers", JSONArray(b.answers.map { ans -> ans ?: JSONObject.NULL }))
                },
            )
        })
        .putIf("sleepCovariateKey", a.sleepCovariateKey)
        .body(a.body)

    internal fun decodeSnapshot24h(o: JSONObject): Snapshot24hResponse {
        val core = CoreGooseWire.decodeCoreSubstances(o)
        return Snapshot24hResponse(
            riverStartEpochSec = core.riverStartEpochSec,
            riverEndEpochSec = core.riverEndEpochSec,
            sampleCount = o.getInt("sampleCount"),
            nowEpochSec = core.nowEpochSec,
            rivers = core.rivers,
            onBoard = core.onBoard,
            onBoardMassTotalMg = core.onBoardMassTotalMg,
            forecasts = core.forecasts,
            overlaps = core.overlaps,
            dueCheckIns = core.dueCheckIns,
            almostGoneIds = core.almostGoneIds,
            withoutLevelIds = core.withoutLevelIds,
            weightAssumed = core.weightAssumed,
            stackRecipes = o.optList("stackRecipes", StackRecipeDto.serializer()),
            programs = o.optList("programs", ProgramSummaryDto.serializer()),
            inventoryLots = o.optList("inventoryLots", InventoryLotDto.serializer()),
            siteRecommendations = o.optJSONObject("siteRecommendations")?.let { sites ->
                sites.keys().asSequence().mapNotNull { k ->
                    runCatching { InjectionSiteCode.valueOf(sites.getString(k)) }.getOrNull()?.let { k to it }
                }.toMap()
            }.orEmpty(),
        )
    }

    internal fun decodeOverlay(o: JSONObject): OverlayResponse {
        val arr = o.getJSONArray("overlays")
        val items = List(arr.length()) { idx ->
            val item = arr.getJSONObject(idx)
            OverlayItem(
                compoundId = item.getString("compoundId"),
                slot = item.getInt("slot"),
                days = item.getInt("days"),
                displayUnitLabel = item.getString("displayUnitLabel"),
                pkMeanCanonical = Float32Samples(Float32Base64.decode(item.getString("pkMeanCanonical"))),
                preStartBaselineRhrBpm = item.optDbl("preStartBaselineRhrBpm"),
                recent14dMeanRhrBpm = item.optDbl("recent14dMeanRhrBpm"),
                deltaRhrBpm = item.optDbl("deltaRhrBpm"),
                preStartBaselineHrvMs = item.optDbl("preStartBaselineHrvMs"),
                recent14dMeanHrvMs = item.optDbl("recent14dMeanHrvMs"),
                deltaHrvMs = item.optDbl("deltaHrvMs"),
            )
        }
        return OverlayResponse(
            endDayIso = o.getString("endDayIso"),
            overlays = items,
        )
    }

    internal fun decodeDoseDetail(o: JSONObject): DoseDetailResponse {
        val histArr = o.getJSONArray("history")
        val history = List(histArr.length()) { idx ->
            val row = histArr.getJSONObject(idx)
            val notesArr = row.getJSONArray("sessionNotes")
            val notes = List(notesArr.length()) { nIdx ->
                val n = notesArr.getJSONObject(nIdx)
                SessionNoteWire(
                    id = n.getString("id"),
                    recordedAtEpochSec = n.getLong("recordedAtEpochSec"),
                    text = n.getString("text"),
                )
            }
            DoseHistoryRow(
                id = row.getString("id"),
                takenAtEpochSec = row.getLong("takenAtEpochSec"),
                doseAmount = row.dbl("doseAmount"),
                doseUnit = DoseUnit.valueOf(row.getString("doseUnit")),
                doseMg = row.dbl("doseMg"),
                route = if (row.isNull("route") || !row.has("route")) {
                    null
                } else {
                    val code = row.optString("route", "").trim()
                    Route.entries.firstOrNull { it.name.equals(code, ignoreCase = true) }
                },
                formulation = Formulation.valueOf(row.getString("formulation")),
                fedState = FedState.valueOf(row.getString("fedState")),
                doseUnknown = row.getBoolean("doseUnknown"),
                note = row.getString("note"),
                sessionNotes = notes,
            )
        }
        val analysisObj = if (o.isNull("analysis") || !o.has("analysis")) null else o.getJSONObject("analysis")
        val analysisDto = analysisObj?.takeIf { it.has("startDayIso") }?.let(::decodeDoseDetailDto)
        val legacyAnalysis = analysisDto?.toCoreDoseDetailSnapshot()
            ?: analysisObj?.let(CoreGooseWire::decodeCoreDoseDetail)
        val activeLot = if (o.isNull("activeLot") || !o.has("activeLot")) {
            null
        } else {
            wire.decodeFromString(InventoryLotDto.serializer(), o.getJSONObject("activeLot").toString())
        }
        val siteHistory = o.optList("siteHistory", InjectionSiteCode.serializer())
        val recommendedSite = if (o.isNull("recommendedSite") || !o.has("recommendedSite")) {
            null
        } else {
            InjectionSiteCode.valueOf(o.getString("recommendedSite"))
        }
        val biomarkerDeltas = o.optList("biomarkerDeltas", BiomarkerIntervalDto.serializer())
        return DoseDetailResponse(
            compoundId = o.getString("compoundId"),
            displayName = o.getString("displayName"),
            displayUnitLabel = o.getString("displayUnitLabel"),
            halfLifeHours = o.optDbl("halfLifeHours"),
            overrideHalfLifeHours = o.optDbl("overrideHalfLifeHours"),
            activeNowCanonical = o.optDbl("activeNowCanonical"),
            dosesLeftOut = dosesLeftOut(o),
            clearBelowEpochSec = o.optLongOrNull("clearBelowEpochSec"),
            curveStartEpochSec = o.getLong("curveStartEpochSec"),
            curveEndEpochSec = o.getLong("curveEndEpochSec"),
            curveStepSec = o.getLong("curveStepSec"),
            curveSamples = Float32Samples(Float32Base64.decode(o.getString("curveSamples"))),
            history = history,
            analysis = legacyAnalysis,
            activeLot = activeLot,
            siteHistory = siteHistory,
            recommendedSite = recommendedSite,
            biomarkerDeltas = biomarkerDeltas,
            analysisDto = analysisDto,
            nightsNeeded = o.optJSONObject("nightsNeeded")?.let { NightsNeeded(it.getInt("with"), it.getInt("without")) },
            weightAssumed = o.optString("weightAssumed", "").ifBlank { null },
            nightCounts = o.optJSONArray("nightCounts")?.let { a ->
                List(a.length()) {
                    val n = a.getJSONObject(it)
                    NightCount(n.getString("metricKey"), n.getInt("with"), n.getInt("without"), n.getInt("gaps"), n.getInt("leftOut"))
                }
            }.orEmpty(),
            nights = o.optJSONArray("nights")?.let { a ->
                List(a.length()) {
                    val n = a.getJSONObject(it)
                    val values = n.getJSONObject("values")
                    DosePageNight(n.getString("dayIso"), n.getString("kind"), values.keys().asSequence().associateWith(values::getDouble))
                }
            }.orEmpty(),
        )
    }

    internal fun decodeDoorBundle(o: JSONObject): DoorBundleResponse =
        GoldenSnapshotContract.json.decodeFromString(DoorBundleResponse.serializer(), o.toString())

    private fun decodeDoseDetailDto(o: JSONObject): DoseDetailDto {
        val tabFloatKeys = listOf("meanWith", "meanWithout", "meanDiff", "lag1Rho", "ar1Vif", "adjustedCiLow", "adjustedCiHigh")
        val rawTabs = o.optJSONArray("tabs")
        val nonFiniteByTab = mutableMapOf<Int, Map<String, Double>>()
        val sanitized = if (rawTabs != null) {
            val copy = JSONObject(o.toString())
            val tabsCopy = copy.getJSONArray("tabs")
            for (i in 0 until tabsCopy.length()) {
                val tab = tabsCopy.getJSONObject(i)
                val overrides = mutableMapOf<String, Double>()
                for (k in tabFloatKeys) {
                    val v = tab.opt(k)
                    if (v is String && (v == "NaN" || v == "Infinity" || v == "-Infinity")) {
                        overrides[k] = numberOf(v)
                        tab.put(k, 0.0)
                    }
                }
                if (overrides.isNotEmpty()) nonFiniteByTab[i] = overrides
            }
            copy
        } else {
            o
        }
        val dto = GoldenSnapshotContract.json.decodeFromString(DoseDetailDto.serializer(), sanitized.toString())
        if (nonFiniteByTab.isEmpty()) return dto
        return dto.copy(
            tabs = dto.tabs.mapIndexed { idx, tab ->
                val ov = nonFiniteByTab[idx] ?: return@mapIndexed tab
                DoseDetailTabDto(
                    metricKey = tab.metricKey,
                    polarity = tab.polarity,
                    nWith = tab.nWith,
                    nWithout = tab.nWithout,
                    meanWith = ov["meanWith"] ?: tab.meanWith,
                    meanWithout = ov["meanWithout"] ?: tab.meanWithout,
                    meanDiff = ov["meanDiff"] ?: tab.meanDiff,
                    lag1Rho = ov["lag1Rho"] ?: tab.lag1Rho,
                    ar1Vif = ov["ar1Vif"] ?: tab.ar1Vif,
                    adjustedCiLow = ov["adjustedCiLow"] ?: tab.adjustedCiLow,
                    adjustedCiHigh = ov["adjustedCiHigh"] ?: tab.adjustedCiHigh,
                    rawP = tab.rawP,
                    holmP = tab.holmP,
                    powered = tab.powered,
                    tone = tab.tone,
                )
            },
        )
    }

    private fun DoseDetailDto.toCoreDoseDetailSnapshot(): CoreGooseWire.CoreDoseDetailSnapshot =
        CoreGooseWire.CoreDoseDetailSnapshot(
            compoundId = compoundId,
            tabs = tabs.map { t ->
                CoreGooseWire.CoreDoseDetailSnapshot.Tab(
                    metricKey = t.metricKey,
                    nWith = t.nWith,
                    nWithout = t.nWithout,
                    meanWith = t.meanWith.toFloat(),
                    meanWithout = t.meanWithout.toFloat(),
                    meanDiff = t.meanDiff.toFloat(),
                    lag1Rho = t.lag1Rho.toFloat(),
                    ar1Vif = t.ar1Vif.toFloat(),
                    adjustedCiLow = t.adjustedCiLow.toFloat(),
                    adjustedCiHigh = t.adjustedCiHigh.toFloat(),
                    rawP = t.rawP,
                    holmP = t.holmP,
                    powered = t.powered,
                    tone = CoreGooseWire.Tone.valueOf(t.tone.name),
                )
            },
            kdeBandwidthWith = kde?.bandwidthWith?.toFloat(),
            kdeGrid = kde?.grid?.let { Float32Samples(Float32Base64.decode(it)) },
            kdeWith = kde?.densityWith?.let { Float32Samples(Float32Base64.decode(it)) },
            kdeWithout = kde?.densityWithout?.let { Float32Samples(Float32Base64.decode(it)) },
            impact = impact.map { r ->
                CoreGooseWire.CoreDoseDetailSnapshot.ImpactRow(
                    canonical = r.canonical,
                    outcome = r.outcome,
                    nYes = r.nYes,
                    nNo = r.nNo,
                    lagDays = r.lagDays,
                    effectDelta = r.effectDelta,
                    ciLow = r.ciLow,
                    ciHigh = r.ciHigh,
                    pValue = r.pValue,
                    adjustedP = r.adjustedP,
                    byRejected = r.byRejected,
                    ranked = r.ranked,
                )
            },
            byAdjustedP = byAdjustedP,
        )

    // ---- Journal / Programs / Supply ops (biohack.dueGroups … biohack.stackRecipes) ----

    data class DueGroupsArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
    )

    /** A due-time lot status: `LotSupplyEvaluator` over the active draw lot. */
    @Serializable
    data class DueLotWire(
        val compoundId: String,
        val lotId: String,
        val label: String,
        val remainingAmount: Double,
        val unitLabel: String,
        val remainingDoses: Int? = null,
        val u100UnitsPerDose: Double? = null,
        val isExpired: Boolean = false,
        val isLow: Boolean = false,
        val isEmpty: Boolean = false,
        val depletionDayIso: String? = null,
    )

    /** Whether a slot's time has come. It is overdue once it has waited half an hour. */
    @Serializable
    enum class DueSlotPhase { COMING_UP, DUE, OVERDUE }

    /** A vial a dose could be drawn from. [drawAmount] and [remainingAmount] are in [unitLabel]. */
    @Serializable
    data class DueDoseLotWire(
        val lotId: String,
        val presetId: String? = null,
        val label: String,
        val drawAmount: Double,
        val remainingAmount: Double,
        val unitLabel: String,
        val u100Units: Double? = null,
        /** The vial's strength with its unit. Null when the core does not know it. */
        val strength: CoreGoose.DrawStrengthDto? = null,
    ) {
        /** What a screen that showed this vial sends when the dose is taken. */
        val decision: LotDecisionWire get() = LotDecisionWire.Confirmed(lotId, presetId, source = "acceptedSuggestion")
    }

    /** One open slot of the day. [drawLot] is the vial to show: absent with no usable vial, and with more than one. */
    @Serializable
    data class DueSlotWire(
        val slotKey: String,
        val scheduleId: String,
        val dueAtEpochSec: Long,
        val phase: DueSlotPhase,
        /** The step this dose is of. A titration counts its doses by the step stored with them. */
        val stepIndex: Int,
        val drawLot: DueDoseLotWire? = null,
        val usableLots: List<DueDoseLotWire>,
        val loggedByHand: List<com.noop.data.LoggedByHandDto> = emptyList(),
        /** When the reminder comes again, for a dose that is due and snoozed. It is as due as any other. */
        val snoozedUntilEpochSec: Long? = null,
    )

    @Serializable
    enum class ScheduleDayKind { ON_DAY, CYCLE_OFF, WASHOUT }

    /** The step, phase and cycle day a schedule is in today (Swift `ScheduleState`). Kotlin works none of it out. */
    @Serializable
    data class ScheduleStateWire(
        val scheduleId: String,
        val dayIso: String,
        val kind: ScheduleDayKind,
        val stepIndex: Int,
        val stepLabel: String,
        val amount: Double,
        val unit: DoseUnitCode,
        val stepNumber: Int,
        val stepCount: Int,
        /** The doses of this step logged so far, and how many move it on. Null for the last step and one that ends by date. */
        val dosesLogged: Int? = null,
        val dosesNeeded: Int? = null,
        val lastDayIso: String? = null,
        val cycleDay: Int? = null,
        val cycleLength: Int? = null,
    )

    @Serializable
    data class DueGroupsResponse(
        val dayIso: String,
        val dueGroups: List<DueGroupDto>,
        /** Doses whose time has come, the overdue ones among them. */
        val dueCount: Int,
        val overdueCount: Int,
        val comingUpCount: Int,
        /** When a phase or a count next changes on its own: a page that stays open asks again then. */
        val wakeAtEpochSec: Long? = null,
        val activeLotStatuses: List<DueLotWire> = emptyList(),
        val slots: List<DueSlotWire>,
        val scheduleStates: List<ScheduleStateWire>,
        /** The programs that cannot be read. A dose of theirs may be due and is in none of the lists above, so a page says so. */
        val unreadable: List<String> = emptyList(),
    )

    /** Why the core refused a dose (Swift `DoseRefusal`): the reason's code, and the compound and the vial it is about. */
    @Serializable
    data class DoseRefusalWire(
        val reason: String,
        val compoundId: String? = null,
        /** The name the dose was sent with. It can be the id of a compound of the wearer's own. */
        val compoundName: String? = null,
        val lotId: String? = null,
        /** Null when no vial has [lotId] any more. */
        val lotLabel: String? = null,
        /** The dose's place among those saved together, from 0. */
        val doseIndex: Int? = null,
        /** The vial's day that decides: the day it was mixed, or its last day. Null when no day is the reason. */
        val lotDayIso: String? = null,
    )

    /** Why a recipe's item cannot go on the form as it stands (Swift `RecipeProblem`). */
    @Serializable
    enum class RecipeProblemWire { compoundGone, unitDoesNotFit, onlyVialExpired }

    /** One item of a recipe as it stands now. Its vials are asked for apart, with what the tray already draws. */
    @Serializable
    data class RecipeDoseWire(
        val index: Int,
        val compoundId: String,
        val compoundName: String? = null,
        val amount: Double,
        val unit: com.noop.data.DoseUnitCode,
        val route: String,
        val formulation: String,
        val presetId: String? = null,
        val problem: RecipeProblemWire? = null,
    )

    @Serializable
    data class RecipeDosesResponse(val recipeId: String, val name: String, val doses: List<RecipeDoseWire>)

    /** The vials the dose on the Log dose sheet could be drawn from. [drawLot] is the one it opens with. */
    @Serializable
    data class UsableLotsResponse(val drawLot: DueDoseLotWire? = null, val usableLots: List<DueDoseLotWire>)

    data class UsableLotsArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
        val compoundId: String,
        val amount: Double,
        val unit: DoseUnit,
        val route: Route,
        val atEpochSec: Long? = null,
    )

    data class ProgramHorizonArgs(
        val dbPath: String? = null,
        val programId: String? = null,
        val scheduleId: String? = null,
        val fromDayIso: String,
        val toDayIso: String,
        val nowEpochSec: Long? = null,
        val stepSec: Long? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
    )

    @Serializable
    data class ScheduleHorizonWire(
        val scheduleId: String,
        val compoundId: String,
        /** Null when there is no level in the whole window. */
        val overallPeakCanonical: Double? = null,
        val overallTroughCanonical: Double? = null,
        /** The doses taken that are in no level here. They count as taken all the same. */
        val dosesLeftOut: DosesLeftOutDto? = null,
        val displayUnit: String? = null,
    )

    @Serializable
    data class ProgramHorizonResponse(
        val programId: String? = null,
        val fromDayIso: String,
        val toDayIso: String,
        val adherence7dPct: Double? = null,
        val adherence28dPct: Double? = null,
        val programAdherencePct: Double? = null,
        val scope7d: AdherenceScopeWindowDto? = null,
        val scope28d: AdherenceScopeWindowDto? = null,
        val scopeProgram: AdherenceScopeWindowDto? = null,
        val schedules: List<ScheduleHorizonWire> = emptyList(),
    )

    data class ProgramResponseRollupArgs(
        val dbPath: String? = null,
        val whoopDbPath: String? = null,
        val programId: String,
        val todayIso: String? = null,
        val nowEpochSec: Long,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val baselineDays: Int? = null,
    )

    /** Swift `ProgramResponseRollupWire`; [toRollupDto] maps it onto the golden contract's `ProgramRollupDto`. */
    @Serializable
    data class ProgramResponseRollupWire(
        val programId: String,
        val title: String,
        val startDayIso: String,
        val endDayIso: String? = null,
        val preProgramBaselineDays: Int,
        val onProgramMetricDays: Int,
        val progressBanner: String? = null,
        val dosesTaken: Int,
        val dosesPlanned: Int,
        val adherencePct: Double? = null,
        val overallRhrDelta: MetricDeltaDto,
        val overallHrvDelta: MetricDeltaDto,
        val overallRecoveryDelta: MetricDeltaDto,
        val overallDeepDelta: MetricDeltaDto,
        val overallRemDelta: MetricDeltaDto,
        val overallStressDelta: MetricDeltaDto? = null,
        val bodyWeightKgDelta: MetricDeltaDto,
        val biomarkerDeltas: List<BiomarkerIntervalDto> = emptyList(),
        val stepRollups: List<com.noop.data.ProgramStepRollupSnapshotV4Dto> = emptyList(),
        val trialState: String? = null,
        val trialStatusBadge: String? = null,
        /** The doses of the program's compound that are in none of its levels and means. They count as taken all the same. */
        val dosesLeftOut: DosesLeftOutDto? = null,
    ) {
        /** The measured weight change is the on-program mean minus the baseline mean, and only when Core did not abstain. */
        fun toRollupDto(): ProgramRollupDto = ProgramRollupDto(
            programId = programId, title = title, startDayIso = startDayIso, endDayIso = endDayIso,
            preProgramBaselineDays = preProgramBaselineDays, onProgramMetricDays = onProgramMetricDays,
            progressBanner = progressBanner, dosesTaken = dosesTaken, dosesPlanned = dosesPlanned,
            adherencePct = adherencePct, rhrDelta = overallRhrDelta, hrvDelta = overallHrvDelta,
            recoveryDelta = overallRecoveryDelta, deepDelta = overallDeepDelta, remDelta = overallRemDelta,
            bodyWeightDelta = bodyWeightKgDelta,
            bodyWeightDeltaKg = bodyWeightKgDelta.deltaMean?.takeIf { !bodyWeightKgDelta.isAbstained && it.isFinite() },
            biomarkerDeltas = biomarkerDeltas, trialStatusBadge = trialStatusBadge,
        )
    }

    data class AdherenceCalendarArgs(
        val dbPath: String? = null,
        val programId: String? = null,
        val scheduleId: String? = null,
        val fromDayIso: String,
        val toDayIso: String,
        val todayIso: String? = null,
        val nowEpochSec: Long,
        val zone: CoreGooseWire.ZoneRecord? = null,
    )

    data class VialLotsArgs(
        val dbPath: String? = null,
        val compoundId: String? = null,
        val activeOnly: Boolean? = null,
        val nowEpochSec: Long,
        val zone: CoreGooseWire.ZoneRecord? = null,
    )

    /**
     * [openLotIds] are the vials a dose can still come out of, the one to use first on top; [lotInUseId] is the only one of
     * those, and null with none or with several (`VialRule.inUse`).
     */
    @Serializable
    data class VialLotsResponse(
        val lots: List<InventoryLotDto>,
        val openLotIds: List<String> = emptyList(),
        val lotInUseId: String? = null,
        val supplies: List<VialSupplyStrengthWire> = emptyList(),
    )

    /**
     * Of a vial's supply, its strength with its unit, null until water is in it, and [note]: `mayBeOff` when a dose drew on it since it was
     * counted and nobody can say how much, so the page does not print what is left as a fact.
     */
    @Serializable
    data class VialSupplyStrengthWire(val lotId: String, val strength: CoreGoose.DrawStrengthDto? = null, val note: String? = null)

    data class StackRecipesArgs(
        val dbPath: String? = null,
        val activeOnly: Boolean? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
    )

    @Serializable
    data class StackRecipeItemWire(
        val compoundId: String,
        val doseAmount: Double,
        val doseUnit: String,
        val route: String,
        val formulation: String,
        val presetId: String? = null,
        val timingOffsetMinutes: Int = 0,
        val sitePolicy: String? = null,
    )

    @Serializable
    data class StackRecipeWire(
        val id: String,
        val name: String,
        val signature: String,
        val timingLabel: String = "",
        val defaultHourMin: Int? = null,
        val active: Boolean = true,
        val pinned: Boolean = false,
        val items: List<StackRecipeItemWire> = emptyList(),
        /** The compounds of this recipe that the wearer deleted, or that nothing here has a name for. Their items cannot be logged. */
        val goneCompoundIds: List<String> = emptyList(),
        /** What each compound of it is called now, by its id. A gone one is in neither. */
        val compoundNames: Map<String, String> = emptyMap(),
    )

    @Serializable
    data class StackRecipesResponse(val recipes: List<StackRecipeWire>)

    /**
     * Writes a recipe as the form has it: its name and its items. Everything the form does not send stays as it is stored (when it was
     * made, its label, its place on top), and the core makes the signature. One operation, so one Undo. True when a row changed.
     *
     * It **writes**, so it is in neither `CoreCall.pureReadOps` nor `CoreRuntime.readsWhileLatched`.
     */
    suspend fun saveStackRecipe(
        dbPath: String, zone: CoreGooseWire.ZoneRecord, nowEpochSec: Long, id: String, name: String, items: List<StackRecipeItemWire>,
    ): Boolean = withContext(Dispatchers.IO) {
        timed(SAVE_STACK_RECIPE, {
            JSONObject().put("dbPath", dbPath).put("zone", CoreGooseWire.encode(zone)).put("nowEpochSec", nowEpochSec)
                .put("id", id).put("name", name)
                .put("items", JSONArray(wire.encodeToString(ListSerializer(StackRecipeItemWire.serializer()), items)))
        }, { CoreRuntime.call(SAVE_STACK_RECIPE, it) }) { it.getBoolean("changed") }
    }

    /** Deletes a recipe, one operation, so one Undo. False when there was none. It **writes**. */
    suspend fun deleteStackRecipe(dbPath: String, zone: CoreGooseWire.ZoneRecord, nowEpochSec: Long, id: String): Boolean =
        withContext(Dispatchers.IO) {
            timed(DELETE_STACK_RECIPE, {
                JSONObject().put("dbPath", dbPath).put("zone", CoreGooseWire.encode(zone)).put("nowEpochSec", nowEpochSec).put("id", id)
            }, { CoreRuntime.call(DELETE_STACK_RECIPE, it) }) { it.getBoolean("changed") }
        }

    suspend fun dueGroups(input: DueGroupsArgs): DueGroupsResponse = withContext(Dispatchers.IO) {
        timed(DUE_GROUPS, {
            JSONObject().putIf("dbPath", input.dbPath).putIf("zone", input.zone?.let(CoreGooseWire::encode)).put("nowEpochSec", input.nowEpochSec)
        }, { CoreRuntime.call(DUE_GROUPS, it) }) { wire.decodeFromString(DueGroupsResponse.serializer(), it.toString()) }
    }

    /** Every item of a saved recipe, in its order. [atEpochSec] is when the doses were taken, if not now. */
    suspend fun recipeDoses(
        dbPath: String, zone: CoreGooseWire.ZoneRecord, nowEpochSec: Long, recipeId: String, atEpochSec: Long?,
    ): RecipeDosesResponse = withContext(Dispatchers.IO) {
        timed(RECIPE_DOSES, {
            JSONObject().put("dbPath", dbPath).put("zone", CoreGooseWire.encode(zone)).put("nowEpochSec", nowEpochSec)
                .put("recipeId", recipeId).putIf("atEpochSec", atEpochSec)
        }, { CoreRuntime.call(RECIPE_DOSES, it) }) { wire.decodeFromString(RecipeDosesResponse.serializer(), it.toString()) }
    }

    suspend fun usableLots(input: UsableLotsArgs): UsableLotsResponse = withContext(Dispatchers.IO) {
        timed(USABLE_LOTS, {
            JSONObject().putIf("dbPath", input.dbPath).putIf("zone", input.zone?.let(CoreGooseWire::encode)).put("nowEpochSec", input.nowEpochSec)
                .put("compoundId", input.compoundId).put("amount", input.amount).put("unit", input.unit.name)
                .put("route", input.route.name).putIf("atEpochSec", input.atEpochSec)
        }, { CoreRuntime.call(USABLE_LOTS, it) }) { wire.decodeFromString(UsableLotsResponse.serializer(), it.toString()) }
    }

    suspend fun programHorizon(input: ProgramHorizonArgs): ProgramHorizonResponse = withContext(Dispatchers.IO) {
        timed(PROGRAM_HORIZON, {
            JSONObject().putIf("dbPath", input.dbPath).putIf("programId", input.programId).putIf("scheduleId", input.scheduleId)
                .put("fromDayIso", input.fromDayIso).put("toDayIso", input.toDayIso).putIf("nowEpochSec", input.nowEpochSec)
                .putIf("stepSec", input.stepSec).putIf("zone", input.zone?.let(CoreGooseWire::encode))
        }, { CoreRuntime.call(PROGRAM_HORIZON, it) }) { wire.decodeFromString(ProgramHorizonResponse.serializer(), it.toString()) }
    }

    suspend fun programResponseRollup(input: ProgramResponseRollupArgs): ProgramResponseRollupWire = withContext(Dispatchers.IO) {
        timed(PROGRAM_RESPONSE_ROLLUP, {
            JSONObject().putIf("dbPath", input.dbPath).putIf("whoopDbPath", input.whoopDbPath).put("programId", input.programId)
                .putIf("todayIso", input.todayIso).put("nowEpochSec", input.nowEpochSec)
                .putIf("zone", input.zone?.let(CoreGooseWire::encode)).putIf("baselineDays", input.baselineDays)
        }, { CoreRuntime.call(PROGRAM_RESPONSE_ROLLUP, it) }) { wire.decodeFromString(ProgramResponseRollupWire.serializer(), it.toString()) }
    }

    suspend fun adherenceCalendar(input: AdherenceCalendarArgs): AdherenceSummaryDto = withContext(Dispatchers.IO) {
        timed(ADHERENCE_CALENDAR, {
            JSONObject().putIf("dbPath", input.dbPath).putIf("programId", input.programId).putIf("scheduleId", input.scheduleId)
                .put("fromDayIso", input.fromDayIso).put("toDayIso", input.toDayIso).putIf("todayIso", input.todayIso)
                .put("nowEpochSec", input.nowEpochSec).putIf("zone", input.zone?.let(CoreGooseWire::encode))
        }, { CoreRuntime.call(ADHERENCE_CALENDAR, it) }) { wire.decodeFromString(AdherenceSummaryDto.serializer(), it.toString()) }
    }

    suspend fun vialLots(input: VialLotsArgs): VialLotsResponse = withContext(Dispatchers.IO) {
        timed(VIAL_LOTS, {
            JSONObject().putIf("dbPath", input.dbPath).putIf("compoundId", input.compoundId).putIf("activeOnly", input.activeOnly)
                .put("nowEpochSec", input.nowEpochSec).putIf("zone", input.zone?.let(CoreGooseWire::encode))
        }, { CoreRuntime.call(VIAL_LOTS, it) }) { wire.decodeFromString(VialLotsResponse.serializer(), it.toString()) }
    }

    suspend fun stackRecipes(input: StackRecipesArgs): StackRecipesResponse = withContext(Dispatchers.IO) {
        timed(STACK_RECIPES, {
            JSONObject().putIf("dbPath", input.dbPath).putIf("activeOnly", input.activeOnly)
                .putIf("zone", input.zone?.let(CoreGooseWire::encode)).put("nowEpochSec", input.nowEpochSec)
        }, { CoreRuntime.call(STACK_RECIPES, it) }) { wire.decodeFromString(StackRecipesResponse.serializer(), it.toString()) }
    }

    /**
     * The reader for the journal ops' answers. Unlike the golden-file reader it tolerates keys a newer Core adds, but it
     * still refuses a missing required field or an unknown enum name, so a drifted wire throws rather than reads as 0.
     */
    internal val wire: Json = Json { ignoreUnknownKeys = true; explicitNulls = false; isLenient = false }

    private fun <T> JSONObject.optList(key: String, serializer: KSerializer<T>): List<T> =
        optJSONArray(key)?.let { wire.decodeFromString(ListSerializer(serializer), it.toString()) }.orEmpty()


    // ---- PK answers Android still computes in Kotlin (spec §2), plus the vial op the bridge never had ----

    const val RECONSTITUTE_VIAL = "biohack.reconstituteVial"
    const val VIAL_DRAFT = "biohack.vialDraft"
    const val SAVE_VIAL = "biohack.saveVial"
    const val CAFFEINE_AT_BEDTIME = "biohack.caffeineAtBedtime"
    const val CAFFEINE_ON_BOARD = "biohack.caffeineOnBoard"
    const val MEAL_TIMING = "biohack.mealTiming"
    const val DOSE_PREVIEW = "biohack.dosePreview"
    const val STEADY_STATE = "biohack.steadyState"
    const val TRIAL_PROTOCOL_ADVICE = "biohack.trialProtocolAdvice"
    const val REGIME_SHIFTS = "biohack.regimeShifts"
    const val SPO2_DEVIATION = "biohack.spo2Deviation"
    const val SNOOZE = "biohack.snooze"
    const val TAKE_OVER_SNOOZES = "biohack.takeOverSnoozes"
    const val MEAL_DOSES = "biohack.mealDoses"
    const val UNFINISHED_MEAL_WRITE = "biohack.unfinishedMealWrite"

    /**
     * A vial as it is being typed on the vial form. Every field is what the wearer has entered so far, so each may be null and nothing
     * is filled in here: the core answers what follows from it ([VialDraftAnswer]).
     */
    data class VialDraft(
        /** The vial being corrected. Null for a new one. */
        val vialId: String? = null,
        val compoundId: String? = null,
        /** Null leaves the name it has, or takes the next free mark. */
        val name: String? = null,
        val amount: Double? = null,
        val unit: DoseUnit? = null,
        /** Null or 0 is a vial that is not mixed: it has no strength and no draw. */
        val diluentMl: Double? = null,
        /** What the wearer says is left in it now. */
        val leftByHand: Double? = null,
        val dose: Double? = null,
        val doseUnit: DoseUnit? = null,
        val mixedDayIso: String? = null,
        val useWithinDays: Int? = null,
    )

    /** Where the dose a vial draws comes from. */
    enum class VialDoseFrom { Program, Own, Saved, None }

    /** What is asked before a vial is saved. */
    enum class VialAsk { None, FarStrength, AmountIsWhatIsLeft }

    /** Why a figure of the form is missing. */
    enum class VialMissing { Compound, Amount, Water, Dose }

    /**
     * The core's answer for a vial that is being typed (`biohack.vialDraft`, Swift `VialDraftAnswer`). Every figure of the form is here
     * and none is worked out by the page; the words are `GooseFormatter`'s, so both phones say the same about the same draft.
     */
    data class VialDraftAnswer(
        val name: String,
        /** The vial that already has the typed name, when another one does. */
        val nameTakenBy: String? = null,
        val compoundId: String? = null,
        val unit: DoseUnit,
        val amount: Double? = null,
        val left: Double? = null,
        val drawn: Double,
        val leftBefore: Double? = null,
        /** The least the amount field takes, which is what was already drawn. */
        val leastAmount: Double? = null,
        val strengthPerMl: Double? = null,
        val doseAmount: Double? = null,
        val doseUnit: DoseUnit? = null,
        val doseFrom: VialDoseFrom,
        val programScheduleId: String? = null,
        val programId: String? = null,
        val programStepLabel: String? = null,
        val programCount: Int,
        /** That dose from this vial, in syringe units and mL. */
        val drawUnits: Double? = null,
        val drawMl: Double? = null,
        val dosesLeft: Int? = null,
        val dosesLeftLimit: String? = null,
        val dosesLeftUseByIso: String? = null,
        val mixedDayIso: String? = null,
        val lastDayIso: String? = null,
        val useWithinDays: Int,
        val compareVialId: String? = null,
        val compareName: String? = null,
        val compareStrengthPerMl: Double? = null,
        val compareUnitsPerDose: Double? = null,
        val ask: VialAsk,
        val missing: List<VialMissing>,
    )

    /** The vial as it was stored (`biohack.saveVial`). */
    data class SavedVial(
        val lotId: String,
        val compoundId: String,
        val name: String,
        val amount: Double,
        val left: Double,
        val unit: DoseUnit,
        val diluentMl: Double? = null,
        val strengthPerMl: Double? = null,
        val mixedAtEpochSec: Long? = null,
        val lastDayIso: String? = null,
        val isActiveDraw: Boolean,
    )

    data class ReconstituteVialArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val compoundId: String,
        val label: String,
        /** A vial in mg. For any other, [vialAmount] with [vialUnit], one of the units of its compound. */
        val vialMg: Double? = null,
        val vialAmount: Double? = null,
        val vialUnit: DoseUnit? = null,
        val diluentMl: Double,
        val targetDoseAmount: Double,
        val targetDoseUnit: DoseUnit,
        val lowThresholdDoses: Int? = null,
        val shelfLifeDays: Int? = null,
        val route: Route? = null,
        val formulation: Formulation? = null,
        val reconstitutedAtEpochSec: Long,
        val deactivatePreviousLots: Boolean? = null,
    )

    data class ReconstituteVialResponse(
        val presetId: String,
        val lotId: String,
        val compoundId: String,
        val label: String,
        /** Null for a vial in IU, which has no mg. */
        val concentrationMgPerMl: Double? = null,
        val drawMl: Double,
        val u100SyringeUnits: Double,
        val wholeDosesPerVial: Int,
        val remainingAmountMg: Double? = null,
        val expiresAtEpochSec: Long? = null,
    )

    data class CaffeineAtBedtimeArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
        val bedtimeEpochSec: Long,
        val mealEpochsSec: List<Long>? = null,
        val overrideHalfLifeHours: Double? = null,
        /** Doses not saved yet (a draft being confirmed), run through the same model as the stored ones. */
        val extraDoses: List<CoreGooseWire.DoseRecord>? = null,
    )

    /**
     * Swift `CaffeineAtBedtimeResponse` (`CaffeineBatemanAssessment` flattened), unfiltered. Whether the line is worth
     * showing stays the caller's decision: `todayDoseCount > 0 || residualMgAtBedtime >= 0.5`, the rule at
     * `PkSnapshotLoader.CAFFEINE_CARRYOVER_MIN_MG`. [todayDoseCount] is why that rule can be reproduced at all: a dose
     * that cannot be used, logged today, is in no amount and still counts.
     *
     * The amounts at bedtime and [riskTier] are null when caffeine was taken and no dose of it can be used, and
     * [totalDailyMg] when that is so of the day. Nobody knows them then: never print 0. [summary] says what was left out.
     */
    data class CaffeineAtBedtimeResponse(
        val residualMgAtBedtime: Double?,
        val totalDailyMg: Double?,
        val riskTier: CaffeineRiskTier?,
        val hoursSinceLastDose: Double? = null,
        val summary: String,
        val depotMgAtBedtime: Double?,
        val totalBodyMgAtBedtime: Double?,
        val clearBelowCautionEpochSec: Long? = null,
        val hasUnknownDose: Boolean,
        val provenanceTier: PkProvenanceTier,
        val todayDoseCount: Int,
        /** The doses of the 72 h before bedtime that are in none of the amounts here. */
        val dosesLeftOut: DosesLeftOutDto? = null,
    )

    data class CaffeineOnBoardArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
        /** The instant to read; absent, [nowEpochSec]. */
        val atEpochSec: Long? = null,
        val mealEpochsSec: List<Long>? = null,
    )

    data class CaffeineOnBoardResponse(
        val activeMg: Double,
        val specId: String,
        val halfLifeHours: Double? = null,
    )

    data class MealTimingArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
        val dayIso: String,
        val bedtimeEpochSec: Long? = null,
        val rhrNadirOffsetHours: Double? = null,
        val foodLogLastMealEpochSec: Long? = null,
        val manualOverrideEpochSec: Long? = null,
    )

    /** Swift `MealTimingResponse`: all three are absent when the day has neither a food-log meal nor a manual time. */
    data class MealTimingResponse(
        val lastMealEpochSec: Long? = null,
        val source: MealTimingSource? = null,
        val assessment: MealTimingAssessmentWire? = null,
    )

    data class MealTimingAssessmentWire(
        val lastMealToBedtimeHours: Double,
        val classification: MealTimingClass,
        val countsAsConfounder: Boolean,
        val rhrNadirOffsetHours: Double? = null,
        val nadirDelayed: Boolean? = null,
        val summary: String,
    )

    data class DosePreviewArgs(
        val dbPath: String? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
        val nowEpochSec: Long,
        /** The dose about to be logged. */
        val draft: CoreGooseWire.DoseRecord,
        val mealEpochsSec: List<Long>? = null,
        /** Absent, the planned bedtime of the draft's biological day. */
        val bedtimeEpochSec: Long? = null,
        val displayUnit: DoseUnit? = null,
        val steps: Int? = null,
        /** The wearer's body for the ethanol curve ([CoreBodyContext.forPk]); absent, the core's standard body. */
        val body: CoreBodyContext.Body? = null,
    )

    data class DosePreviewResponse(
        val compoundId: String,
        val startEpochSec: Long,
        val horizonSec: Long,
        val bedtimeEpochSec: Long,
        val displayUnit: DoseUnit,
        val isKinetic: Boolean,
        val baseline: List<Double>,
        val projected: List<Double>,
        val bedtimeFraction: Double? = null,
        val bedtimeBaselineDisplay: Double? = null,
        val bedtimeTotalDisplay: Double? = null,
        val bedtimeDeltaDisplay: Double? = null,
        val bedtimeTotalCanonicalMg: Double? = null,
        val peakCanonical: Double,
        val displayUnitLabel: String,
        val clearBelowEpochSec: Long? = null,
        /** The doses that are in none of these figures, the draft among them. The page prints [DosesLeftOutDto.text] beside the figure. */
        val dosesLeftOut: DosesLeftOutDto? = null,
    )

    data class SteadyStateArgs(
        /** Echoed back; the projection reads only the numbers below. */
        val compoundId: String? = null,
        val doseCanonical: Double,
        val bioavailability: Double,
        val halfLifeHours: Double,
        val timeToPeakHours: Double,
        val intervalHours: Double,
        val currentCentralCanonical: Double? = null,
    )

    /** Swift `SteadyStateResponse` = `SteadyStateSummary`, field for field. */
    data class SteadyStateResponse(
        val compoundId: String? = null,
        val intervalHours: Double,
        val accumulationRatio: Double,
        val steadyStateTmaxHours: Double,
        val steadyStateTroughCanonical: Double,
        val steadyStatePeakCanonical: Double,
        val hoursTo90Pct: Double,
        val hoursTo95Pct: Double,
        val hoursTo97Pct: Double,
        val exactWashoutHoursTo3Pct: Double,
        val currentFractionOfSteadyStatePeak: Double? = null,
    )

    data class TrialProtocolAdviceArgs(
        val compoundId: String,
        /**
         * A user's own compound as Swift's `PkCompoundSpec` Codable reads it. A catalog compound needs nothing here:
         * the core resolves it from [compoundId] through the same `Tools/compounds.json` both sides ship. Kotlin can
         * decode that shape (`PkCompoundCatalogJson`) but cannot yet write it, so the lane that switches
         * `ExperimentsModels` must add the encoder before a user custom compound can travel.
         */
        val customSpec: JSONObject? = null,
        val overrideHalfLifeHours: Double? = null,
        /** Absent, 7. */
        val defaultWashoutDays: Int? = null,
    )

    /** Swift `TrialProtocolAdviceResponse` = `PkTrialAdvice`, field for field. The spec's "citation" is [rationale]. */
    data class TrialProtocolAdviceResponse(
        val compoundId: String,
        val recommendedWashoutDays: Int,
        val exactWashoutHours: Double? = null,
        val steadyStateRampDays: Int? = null,
        val isTissueStored: Boolean,
        val isNonKinetic: Boolean,
        val rationale: String,
    )

    data class RegimeShiftsArgs(
        /** One value per day; a null day keeps its position and is left out of the segmentation. */
        val values: List<Double?>,
        /** Absent, 7 (`TrendsRegimeShifts.MIN_SEGMENT_DAYS`). */
        val minSegmentLength: Int? = null,
        /** Absent, 1 for 30 values or fewer, else 2. */
        val maxShifts: Int? = null,
    )

    data class RegimeSegmentWire(
        val start: Int,
        val end: Int,
        val firstDayIndex: Int,
        val lastDayIndex: Int,
        val mean: Double,
        val stdDev: Double,
    )

    data class RegimeShiftWire(
        val dayIndex: Int,
        val preMean: Double,
        val postMean: Double,
        val delta: Double,
        val pooledSd: Double,
        val snr: Double,
    )

    data class RegimeShiftsResponse(
        val segments: List<RegimeSegmentWire>,
        /** Significant shifts, highest SNR first (ties: earliest day), at most `maxShifts`. */
        val shifts: List<RegimeShiftWire>,
    )

    data class Spo2DeviationArgs(
        /** The trailing nights' SpO2, percent. */
        val recentPct: List<Double>? = null,
        /** Tonight's SpO2, percent. */
        val valuePct: Double,
    )

    data class Spo2DeviationResponse(
        /** Absent below `Spo2DeviationRule.minimumNights` (5) nights: the z-score is then the population one. */
        val personalMedian: Double? = null,
        val zScore: Double,
    )

    /** A removal of meals, with the doses that went with them: the core's sentence, and how long its Undo lasts. */
    @Serializable
    data class MealRemoval(val id: String, val sentence: String, val madeAtMs: Long, val endsAtMs: Long)

    /**
     * [changed] is how many doses were added, changed or removed. With 0 nothing was written, and nothing has to be read again.
     * [removals] are those that can still be undone.
     */
    @Serializable
    data class MealDosesAnswer(val changed: Int, val removals: List<MealRemoval> = emptyList(), val standIns: List<MealDoseStandIn> = emptyList())

    /** A dose of the meal [mealId] that is not in the journal, because the logged dose [doseId] stands for it. The page of the meal prints [sentence]. */
    @kotlinx.serialization.Serializable
    data class MealDoseStandIn(val mealId: String, val compoundId: String, val doseId: String, val sentence: String)

    /**
     * Whether the copy of the journal at [path], never the journal itself, holds a meal that is half written. Throws when the
     * copy cannot be read. Blocking.
     */
    fun unfinishedMealWrite(path: String): Boolean =
        timed(UNFINISHED_MEAL_WRITE, { JSONObject().put("path", path) }, { CoreRuntime.call(UNFINISHED_MEAL_WRITE, it) }) {
            it.getBoolean("unfinished")
        }

    @Serializable
    private data class SnoozeResponse(val isSnoozed: Boolean, val untilEpochSec: Long? = null)

    @Serializable
    private data class TakeOverSnoozesResponse(val kept: Int)

    private fun hereAndNow(dbPath: String): JSONObject {
        val reading = GooseSessionClocks.current().capture()
        return JSONObject().put("dbPath", dbPath).put("zone", CoreGooseWire.encode(CoreGooseWire.ZoneRecord.of(reading.zone, reading.instant)))
            .put("nowEpochSec", reading.epochSec)
    }

    /**
     * Puts off the reminder of the due dose of [slotKey] and of no other: for 15 minutes from the tap, and never past 04:00. The core keeps it,
     * ends it when the dose is taken or skipped, and says it beside the dose in [dueGroups]. The answer is when the reminder comes again, or
     * null when nothing was put off: the dose is not due, or was taken or skipped by now.
     */
    suspend fun snooze(dbPath: String, slotKey: String, tappedAtEpochSec: Long): Long? {
        val args = hereAndNow(dbPath).put("slotKey", slotKey).put("tappedAtEpochSec", tappedAtEpochSec)
        return writing({ it.isSnoozed }) { timedStrict(SNOOZE, args.toString(), serializer = SnoozeResponse.serializer()) }.untilEpochSec
    }

    /** Hands the core the snoozes that a build before kept by itself: when each was to end, by slot key. The answer is how many still hold. */
    suspend fun takeOverSnoozes(dbPath: String, snoozes: Map<String, Long>): Int {
        val args = hereAndNow(dbPath).put("snoozes", JSONObject(snoozes))
        return writing({ it.kept > 0 }) { timedStrict(TAKE_OVER_SNOOZES, args.toString(), serializer = TakeOverSnoozesResponse.serializer()) }.kept
    }

    /**
     * Whether the user has entered anything in the copy of a journal at [path]. A restore leaves the journal of this phone when not. Throws
     * when the copy cannot be read. Blocking.
     */
    fun journalHasEntries(path: String): Boolean =
        timed("biohack.journalHasEntries", { JSONObject().put("path", path) }, { CoreRuntime.call("biohack.journalHasEntries", it) }) {
            it.getBoolean("hasEntries")
        }

    /** For a journal that stays while a restore replaces the meals: the next start works out again what those give. */
    suspend fun forgetMealDoses(dbPath: String, ticket: CoreRuntime.BiohackAdmission.Ticket) {
        timedStrict("biohack.forgetMealDoses", JSONObject().put("dbPath", dbPath).toString(), ticket = ticket, serializer = JournalStepDone.serializer())
    }

    /**
     * Has the core work out the doses that meals give (`MealDoses`): before [dayIso] is read, and with no day when the app
     * starts. Blocking.
     */
    fun mealDoses(dbPath: String, dayIso: String?): MealDosesAnswer {
        val args = hereAndNow(dbPath)
        dayIso?.let { args.put("dayIso", it) }
        return timed(MEAL_DOSES, { args }, { CoreRuntime.call(MEAL_DOSES, it) }) {
            wire.decodeFromString(MealDosesAnswer.serializer(), it.toString())
        }
    }

    // ---- Suspend entry points (no caller yet: the lanes after this one switch the screens) ----

    /**
     * Replaces the Kotlin caffeine-at-bedtime assessment: `PkSnapshotLoader.load24hSnapshot`'s caffeine block (which
     * wraps `Pharmacokinetics.assessCaffeineAtBedtimeBateman`), the second copy in `JournalStore.snapshot24h`, and
     * `ui/biohack/JournalCaffeineRead`. `biohack/TwinCaffeineReadout` is protected and stays in Kotlin.
     * Opens `goose_biohack.sqlite`; a read, so it runs while the core-store latch is set.
     */
    suspend fun caffeineAtBedtime(input: CaffeineAtBedtimeArgs): CaffeineAtBedtimeResponse = withContext(Dispatchers.IO) {
        timed(CAFFEINE_AT_BEDTIME, { encode(input) }, { CoreRuntime.call(CAFFEINE_AT_BEDTIME, it) }) { decodeCaffeineAtBedtime(it) }
    }

    /**
     * Replaces `PkCaffeineOnBoard.atEpochMg` at `ui/today/TodayTimeStreamEngine`. The `specIn(...)` catalog lookups
     * elsewhere on Today are not answers and stay. Opens the store; a read.
     */
    suspend fun caffeineOnBoard(input: CaffeineOnBoardArgs): CaffeineOnBoardResponse = withContext(Dispatchers.IO) {
        timed(CAFFEINE_ON_BOARD, { encode(input) }, { CoreRuntime.call(CAFFEINE_ON_BOARD, it) }) { decodeCaffeineOnBoard(it) }
    }

    /**
     * Replaces `Pharmacokinetics.resolveMealTiming` + `classifyMealTiming` at `PkSnapshotLoader`, `JournalStore`,
     * `ui/biohack/ExperimentsScreen` and `ui/nutrition/FoodEnergyModels`; the pure classifier calls
     * (`ExperimentsDayStack`, `ExperimentsModels`, `JournalConfirmSheet`) can pass an explicit meal epoch to the same
     * op. Opens the store (for the day's metabolic log); a read.
     */
    suspend fun mealTiming(input: MealTimingArgs): MealTimingResponse = withContext(Dispatchers.IO) {
        timed(MEAL_TIMING, { encode(input) }, { CoreRuntime.call(MEAL_TIMING, it) }) { decodeMealTiming(it) }
    }

    /**
     * Replaces the kinetic half of `LiveDosePreviewMath` at `ui/today/DosePreviewModels`. It answers what the core has:
     * the capture sheet's `GooseDosePreviewEngine` (Bateman and bimodal only; `isKinetic` is false for ethanol,
     * saturation and phase), plus the combined curve's `peakCanonical` and `clearBelowEpochSec`. Kotlin's own preview
     * also draws low/high ribbons, a peak-time label, saturation before/after and the "wired" caffeine warning: the
     * lane that switches the call site decides which of those to keep. Opens the store; a read.
     */
    suspend fun dosePreview(input: DosePreviewArgs): DosePreviewResponse = withContext(Dispatchers.IO) {
        timed(DOSE_PREVIEW, { encode(input) }, { CoreRuntime.call(DOSE_PREVIEW, it) }) { decodeDosePreview(it) }
    }

    /**
     * Replaces `PkSteadyStateView.evaluate` at `ui/biohack/SubstanceOverlayModel`. Arithmetic over its arguments: it
     * opens no store, and is a pure read in the core.
     */
    suspend fun steadyState(input: SteadyStateArgs): SteadyStateResponse = withContext(Dispatchers.IO) {
        timed(STEADY_STATE, { encode(input) }, { CoreRuntime.call(STEADY_STATE, it) }) { decodeSteadyState(it) }
    }

    /**
     * Replaces `PkTrialProtocolAdvice.advise` at `ui/biohack/ExperimentsModels`. Catalog lookup and arithmetic: no
     * store, a pure read.
     */
    suspend fun trialProtocolAdvice(input: TrialProtocolAdviceArgs): TrialProtocolAdviceResponse = withContext(Dispatchers.IO) {
        timed(TRIAL_PROTOCOL_ADVICE, { encode(input) }, { CoreRuntime.call(TRIAL_PROTOCOL_ADVICE, it) }) { decodeTrialProtocolAdvice(it) }
    }

    /**
     * Replaces `TrendsRegimeShifts.detectForSeries` (`PeltChangePoints` + `PeltShiftSignificance`) at `ui/trends`.
     * The core keeps the caller's `Double`s rather than the `Float` path `RegimeShifts.detect` takes. No store, a pure read.
     */
    suspend fun regimeShifts(input: RegimeShiftsArgs): RegimeShiftsResponse = withContext(Dispatchers.IO) {
        timed(REGIME_SHIFTS, { encode(input) }, { CoreRuntime.call(REGIME_SHIFTS, it) }) { decodeRegimeShifts(it) }
    }

    /**
     * Replaces the SpO2 personal-median rule (`GooseSeriesStats`) at `ui/recovery/VitalDeviationSignals`. No store, a
     * pure read.
     */
    suspend fun spo2Deviation(input: Spo2DeviationArgs): Spo2DeviationResponse = withContext(Dispatchers.IO) {
        timed(SPO2_DEVIATION, { encode(input) }, { CoreRuntime.call(SPO2_DEVIATION, it) }) { decodeSpo2Deviation(it) }
    }

    /**
     * Replaces `PkReconstitutionMath` plus the preset-and-lot write behind it (once in the due reads,
     * `ui/biohack/DoseSupplyPane`, `ui/journal/Door2Sources`, `ui/today/DosePreviewModels`). It has existed in the core
     * since the vial ops and was the one `biohack.*` op with no bridge function.
     *
     * The only op here that **writes**: it creates a preset and an inventory lot in `goose_biohack.sqlite`. So it is
     * deliberately absent from `CoreCall.pureReadOps` and from `CoreRuntime.readsWhileLatched`, and while the
     * core-store latch is set `CoreRuntime.call` refuses it before JNI: the answer is null and this throws
     * [CoreBiohackException], as every other refused write does.
     */
    suspend fun reconstituteVial(input: ReconstituteVialArgs): ReconstituteVialResponse = withContext(Dispatchers.IO) {
        timed(RECONSTITUTE_VIAL, { encode(input) }, { CoreRuntime.call(RECONSTITUTE_VIAL, it) }) { decodeReconstituteVial(it) }
    }

    /**
     * What the core says about a vial that is being typed: its name, what is left, what was drawn, its strength, the dose it draws and
     * from where, the draw, the doses left, its last day, the vial to compare it with, what to ask and what is still missing. It writes
     * nothing.
     */
    suspend fun vialDraft(draft: VialDraft, nowEpochSec: Long, zone: CoreGooseWire.ZoneRecord, dbPath: String? = null): VialDraftAnswer =
        vialPreview(draft, nowEpochSec, zone, dbPath).first

    /** Keep the complete answer from the same read. The display DTO omits parts of the draw and comparison. */
    internal suspend fun vialPreview(draft: VialDraft, nowEpochSec: Long, zone: CoreGooseWire.ZoneRecord, dbPath: String?) =
        withContext(Dispatchers.IO) {
            timed(VIAL_DRAFT, { encodeDraft(draft, nowEpochSec, zone, dbPath) }, { CoreRuntime.call(VIAL_DRAFT, it) }) {
                decodeVialDraft(it) to it.toString()
            }
        }

    /**
     * Writes the vial and the dose it draws in one operation, so one Undo takes back both. A new vial is added, a saved one corrected.
     * It **writes**, so it is in neither `CoreCall.pureReadOps` nor `CoreRuntime.readsWhileLatched`.
     */
    suspend fun saveVial(draft: VialDraft, nowEpochSec: Long, zone: CoreGooseWire.ZoneRecord, dbPath: String? = null): SavedVial =
        withContext(Dispatchers.IO) {
            timed(SAVE_VIAL, { encodeDraft(draft, nowEpochSec, zone, dbPath) }, { CoreRuntime.call(SAVE_VIAL, it) }) { decodeSavedVial(it) }
        }

    // ---- Encoders ----

    internal fun encodeDraft(draft: VialDraft, nowEpochSec: Long, zone: CoreGooseWire.ZoneRecord, dbPath: String?): JSONObject {
        val d = JSONObject()
            .putIf("vialId", draft.vialId).putIf("compoundId", draft.compoundId).putIf("name", draft.name)
            .optNum("amount", draft.amount).putIf("unit", draft.unit?.name).optNum("diluentMl", draft.diluentMl)
            .optNum("leftByHand", draft.leftByHand).optNum("dose", draft.dose).putIf("doseUnit", draft.doseUnit?.name)
            .putIf("mixedDayIso", draft.mixedDayIso).putIf("useWithinDays", draft.useWithinDays)
        return JSONObject().putIf("dbPath", dbPath).put("zone", CoreGooseWire.encode(zone)).put("nowEpochSec", nowEpochSec).put("draft", d)
    }

    internal fun decodeVialDraft(o: JSONObject) = VialDraftAnswer(
        name = o.getString("name"),
        nameTakenBy = o.optStr("nameTakenBy"),
        compoundId = o.optStr("compoundId"),
        unit = DoseUnit.valueOf(o.getString("unit")),
        amount = o.optDbl("amount"),
        left = o.optDbl("left"),
        drawn = o.dbl("drawn"),
        leftBefore = o.optDbl("leftBefore"),
        leastAmount = o.optDbl("leastAmount"),
        strengthPerMl = o.optDbl("strengthPerMl"),
        doseAmount = o.optDbl("doseAmount"),
        doseUnit = o.optStr("doseUnit")?.let(DoseUnit::valueOf),
        doseFrom = when (o.getString("doseFrom")) {
            "program" -> VialDoseFrom.Program
            "own" -> VialDoseFrom.Own
            "saved" -> VialDoseFrom.Saved
            else -> VialDoseFrom.None
        },
        programScheduleId = o.optJSONObject("program")?.optStr("scheduleId"),
        programId = o.optJSONObject("program")?.optStr("programId"),
        programStepLabel = o.optJSONObject("program")?.optStr("stepLabel"),
        programCount = o.getInt("programCount"),
        drawUnits = o.optJSONObject("draw")?.optDbl("units"),
        drawMl = o.optJSONObject("draw")?.optDbl("milliliters"),
        dosesLeft = o.optJSONObject("dosesLeft")?.getInt("count"),
        dosesLeftLimit = o.optJSONObject("dosesLeft")?.optStr("limit"),
        dosesLeftUseByIso = o.optJSONObject("dosesLeft")?.optStr("useByIso"),
        mixedDayIso = o.optStr("mixedDayIso"),
        lastDayIso = o.optStr("lastDayIso"),
        useWithinDays = o.getInt("useWithinDays"),
        compareVialId = o.optJSONObject("compareWith")?.optStr("vialId"),
        compareName = o.optJSONObject("compareWith")?.optStr("name"),
        compareStrengthPerMl = o.optJSONObject("compareWith")?.optDbl("strengthPerMl"),
        compareUnitsPerDose = o.optJSONObject("compareWith")?.optDbl("unitsPerDose"),
        ask = when (o.getString("ask")) {
            "farStrength" -> VialAsk.FarStrength
            "amountIsWhatIsLeft" -> VialAsk.AmountIsWhatIsLeft
            else -> VialAsk.None
        },
        missing = o.optJSONArray("missing")?.let { array ->
            (0 until array.length()).mapNotNull {
                when (array.getString(it)) {
                    "compound" -> VialMissing.Compound
                    "amount" -> VialMissing.Amount
                    "water" -> VialMissing.Water
                    "dose" -> VialMissing.Dose
                    else -> null
                }
            }
        }.orEmpty(),
    )

    internal fun decodeSavedVial(o: JSONObject) = SavedVial(
        lotId = o.getString("lotId"),
        compoundId = o.getString("compoundId"),
        name = o.getString("name"),
        amount = o.dbl("amount"),
        left = o.dbl("left"),
        unit = DoseUnit.valueOf(o.getString("unit")),
        diluentMl = o.optDbl("diluentMl"),
        strengthPerMl = o.optDbl("strengthPerMl"),
        mixedAtEpochSec = o.optLongOrNull("mixedAtEpochSec"),
        lastDayIso = o.optStr("lastDayIso"),
        isActiveDraw = o.getBoolean("isActiveDraw"),
    )

    internal fun encode(a: ReconstituteVialArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("compoundId", a.compoundId)
        .put("label", a.label)
        .optNum("vialMg", a.vialMg)
        .optNum("vialAmount", a.vialAmount)
        .putIf("vialUnit", a.vialUnit?.name)
        .optNum("diluentMl", a.diluentMl)
        .optNum("targetDoseAmount", a.targetDoseAmount)
        .put("targetDoseUnit", a.targetDoseUnit.name)
        .putIf("lowThresholdDoses", a.lowThresholdDoses)
        .putIf("shelfLifeDays", a.shelfLifeDays)
        .putIf("route", a.route?.name)
        .putIf("formulation", a.formulation?.name)
        .put("reconstitutedAtEpochSec", a.reconstitutedAtEpochSec)
        .putIf("deactivatePreviousLots", a.deactivatePreviousLots)

    internal fun encode(a: CaffeineAtBedtimeArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("nowEpochSec", a.nowEpochSec)
        .put("bedtimeEpochSec", a.bedtimeEpochSec)
        .putIf("mealEpochsSec", a.mealEpochsSec?.let { JSONArray(it) })
        .optNum("overrideHalfLifeHours", a.overrideHalfLifeHours)
        .putIf("extraDoses", a.extraDoses?.let { list -> JSONArray(list.map { CoreGooseWire.encode(it) }) })

    internal fun encode(a: CaffeineOnBoardArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("nowEpochSec", a.nowEpochSec)
        .putIf("atEpochSec", a.atEpochSec)
        .putIf("mealEpochsSec", a.mealEpochsSec?.let { JSONArray(it) })

    internal fun encode(a: MealTimingArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("nowEpochSec", a.nowEpochSec)
        .put("dayIso", a.dayIso)
        .putIf("bedtimeEpochSec", a.bedtimeEpochSec)
        .optNum("rhrNadirOffsetHours", a.rhrNadirOffsetHours)
        .putIf("foodLogLastMealEpochSec", a.foodLogLastMealEpochSec)
        .putIf("manualOverrideEpochSec", a.manualOverrideEpochSec)

    internal fun encode(a: DosePreviewArgs): JSONObject = JSONObject()
        .putIf("dbPath", a.dbPath)
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))
        .put("nowEpochSec", a.nowEpochSec)
        .put("draft", CoreGooseWire.encode(a.draft))
        .putIf("mealEpochsSec", a.mealEpochsSec?.let { JSONArray(it) })
        .putIf("bedtimeEpochSec", a.bedtimeEpochSec)
        .putIf("displayUnit", a.displayUnit?.name)
        .putIf("steps", a.steps)
        .body(a.body)

    internal fun encode(a: SteadyStateArgs): JSONObject = JSONObject()
        .putIf("compoundId", a.compoundId)
        .optNum("doseCanonical", a.doseCanonical)
        .optNum("bioavailability", a.bioavailability)
        .optNum("halfLifeHours", a.halfLifeHours)
        .optNum("timeToPeakHours", a.timeToPeakHours)
        .optNum("intervalHours", a.intervalHours)
        .optNum("currentCentralCanonical", a.currentCentralCanonical)

    internal fun encode(a: TrialProtocolAdviceArgs): JSONObject = JSONObject()
        .put("compoundId", a.compoundId)
        .putIf("customSpec", a.customSpec)
        .optNum("overrideHalfLifeHours", a.overrideHalfLifeHours)
        .putIf("defaultWashoutDays", a.defaultWashoutDays)

    internal fun encode(a: RegimeShiftsArgs): JSONObject = JSONObject()
        .put("values", JSONArray(a.values.map { v -> v?.let(::numberValue) ?: JSONObject.NULL }))
        .putIf("minSegmentLength", a.minSegmentLength)
        .putIf("maxShifts", a.maxShifts)

    internal fun encode(a: Spo2DeviationArgs): JSONObject = JSONObject()
        .putIf("recentPct", a.recentPct?.let { list -> JSONArray(list.map(::numberValue)) })
        .optNum("valuePct", a.valuePct)

    // ---- Decoders ----

    internal fun decodeReconstituteVial(o: JSONObject) = ReconstituteVialResponse(
        presetId = o.getString("presetId"),
        lotId = o.getString("lotId"),
        compoundId = o.getString("compoundId"),
        label = o.getString("label"),
        concentrationMgPerMl = o.optDbl("concentrationMgPerMl"),
        drawMl = o.dbl("drawMl"),
        u100SyringeUnits = o.dbl("u100SyringeUnits"),
        wholeDosesPerVial = o.getInt("wholeDosesPerVial"),
        remainingAmountMg = o.optDbl("remainingAmountMg"),
        expiresAtEpochSec = o.optLongOrNull("expiresAtEpochSec"),
    )

    private fun dosesLeftOut(o: JSONObject): DosesLeftOutDto? =
        o.optJSONObject("dosesLeftOut")?.let { wire.decodeFromString(DosesLeftOutDto.serializer(), it.toString()) }

    internal fun decodeCaffeineAtBedtime(o: JSONObject) = CaffeineAtBedtimeResponse(
        residualMgAtBedtime = o.optDbl("residualMgAtBedtime"),
        totalDailyMg = o.optDbl("totalDailyMg"),
        riskTier = if (o.isNull("riskTier")) null else CaffeineRiskTier.valueOf(o.getString("riskTier")),
        hoursSinceLastDose = o.optDbl("hoursSinceLastDose"),
        summary = o.getString("summary"),
        depotMgAtBedtime = o.optDbl("depotMgAtBedtime"),
        totalBodyMgAtBedtime = o.optDbl("totalBodyMgAtBedtime"),
        clearBelowCautionEpochSec = o.optLongOrNull("clearBelowCautionEpochSec"),
        hasUnknownDose = o.getBoolean("hasUnknownDose"),
        provenanceTier = PkProvenanceTier.valueOf(o.getString("provenanceTier")),
        todayDoseCount = o.getInt("todayDoseCount"),
        dosesLeftOut = dosesLeftOut(o),
    )

    internal fun decodeCaffeineOnBoard(o: JSONObject) = CaffeineOnBoardResponse(
        activeMg = o.dbl("activeMg"),
        specId = o.getString("specId"),
        halfLifeHours = o.optDbl("halfLifeHours"),
    )

    internal fun decodeMealTiming(o: JSONObject): MealTimingResponse {
        val assessment = if (o.isNull("assessment") || !o.has("assessment")) null else o.getJSONObject("assessment")
        return MealTimingResponse(
            lastMealEpochSec = o.optLongOrNull("lastMealEpochSec"),
            source = if (o.isNull("source") || !o.has("source")) null else MealTimingSource.valueOf(o.getString("source")),
            assessment = assessment?.let {
                MealTimingAssessmentWire(
                    lastMealToBedtimeHours = it.dbl("lastMealToBedtimeHours"),
                    classification = MealTimingClass.valueOf(it.getString("classification")),
                    countsAsConfounder = it.getBoolean("countsAsConfounder"),
                    rhrNadirOffsetHours = it.optDbl("rhrNadirOffsetHours"),
                    nadirDelayed = if (it.isNull("nadirDelayed") || !it.has("nadirDelayed")) null else it.getBoolean("nadirDelayed"),
                    summary = it.getString("summary"),
                )
            },
        )
    }

    internal fun decodeDosePreview(o: JSONObject) = DosePreviewResponse(
        compoundId = o.getString("compoundId"),
        startEpochSec = o.getLong("startEpochSec"),
        horizonSec = o.getLong("horizonSec"),
        bedtimeEpochSec = o.getLong("bedtimeEpochSec"),
        displayUnit = DoseUnit.valueOf(o.getString("displayUnit")),
        isKinetic = o.getBoolean("isKinetic"),
        baseline = o.doubles("baseline"),
        projected = o.doubles("projected"),
        bedtimeFraction = o.optDbl("bedtimeFraction"),
        bedtimeBaselineDisplay = o.optDbl("bedtimeBaselineDisplay"),
        bedtimeTotalDisplay = o.optDbl("bedtimeTotalDisplay"),
        bedtimeDeltaDisplay = o.optDbl("bedtimeDeltaDisplay"),
        bedtimeTotalCanonicalMg = o.optDbl("bedtimeTotalCanonicalMg"),
        peakCanonical = o.dbl("peakCanonical"),
        displayUnitLabel = o.getString("displayUnitLabel"),
        clearBelowEpochSec = o.optLongOrNull("clearBelowEpochSec"),
        dosesLeftOut = dosesLeftOut(o),
    )

    internal fun decodeSteadyState(o: JSONObject) = SteadyStateResponse(
        compoundId = if (o.isNull("compoundId") || !o.has("compoundId")) null else o.getString("compoundId"),
        intervalHours = o.dbl("intervalHours"),
        accumulationRatio = o.dbl("accumulationRatio"),
        steadyStateTmaxHours = o.dbl("steadyStateTmaxHours"),
        steadyStateTroughCanonical = o.dbl("steadyStateTroughCanonical"),
        steadyStatePeakCanonical = o.dbl("steadyStatePeakCanonical"),
        hoursTo90Pct = o.dbl("hoursTo90Pct"),
        hoursTo95Pct = o.dbl("hoursTo95Pct"),
        hoursTo97Pct = o.dbl("hoursTo97Pct"),
        exactWashoutHoursTo3Pct = o.dbl("exactWashoutHoursTo3Pct"),
        currentFractionOfSteadyStatePeak = o.optDbl("currentFractionOfSteadyStatePeak"),
    )

    internal fun decodeTrialProtocolAdvice(o: JSONObject) = TrialProtocolAdviceResponse(
        compoundId = o.getString("compoundId"),
        recommendedWashoutDays = o.getInt("recommendedWashoutDays"),
        exactWashoutHours = o.optDbl("exactWashoutHours"),
        steadyStateRampDays = if (o.isNull("steadyStateRampDays") || !o.has("steadyStateRampDays")) null else o.getInt("steadyStateRampDays"),
        isTissueStored = o.getBoolean("isTissueStored"),
        isNonKinetic = o.getBoolean("isNonKinetic"),
        rationale = o.getString("rationale"),
    )

    internal fun decodeRegimeShifts(o: JSONObject): RegimeShiftsResponse {
        val segArr = o.getJSONArray("segments")
        val shiftArr = o.getJSONArray("shifts")
        return RegimeShiftsResponse(
            segments = List(segArr.length()) { idx ->
                val s = segArr.getJSONObject(idx)
                RegimeSegmentWire(
                    start = s.getInt("start"), end = s.getInt("end"), firstDayIndex = s.getInt("firstDayIndex"),
                    lastDayIndex = s.getInt("lastDayIndex"), mean = s.dbl("mean"), stdDev = s.dbl("stdDev"),
                )
            },
            shifts = List(shiftArr.length()) { idx ->
                val s = shiftArr.getJSONObject(idx)
                RegimeShiftWire(
                    dayIndex = s.getInt("dayIndex"), preMean = s.dbl("preMean"), postMean = s.dbl("postMean"),
                    delta = s.dbl("delta"), pooledSd = s.dbl("pooledSd"), snr = s.dbl("snr"),
                )
            },
        )
    }

    internal fun decodeSpo2Deviation(o: JSONObject) = Spo2DeviationResponse(
        personalMedian = o.optDbl("personalMedian"),
        zScore = o.dbl("zScore"),
    )

    /** Strict JSON reader shared with [GoldenSnapshotContract] (`ignoreUnknownKeys = false`, `explicitNulls = true`, `coerceInputValues = false`). */
    internal val strictJson: Json = GoldenSnapshotContract.json

    /** Wires [CoreBiohackAdmission]'s three fail-closed predicates to the process-wide [com.noop.ProcessWriterAdmission]. */
    fun wireAdmission(admission: com.noop.ProcessWriterAdmission) {
        CoreBiohackAdmission.startupBarrierOpen = { admission.isStartupBarrierOpen }
        CoreBiohackAdmission.generationVerifier = { expected -> admission.isGenerationCurrent(expected) }
        CoreBiohackAdmission.scopedRestoreVerifier = { token, opId -> admission.verifyScopedRestoreToken(token, opId) }
    }

    /**
     * Synchronous admitted entry point for [com.noop.biohack.CoreBiohackStore] (all 78 `BiohackStore` methods).
     * Runs strictly through [BiohackFileGate.journal.swiftSide] and [CoreRuntime.callAdmitted] so no dual SQLite
     * handle can ever overlap and every call enforces 3-mode admission.
     * Callers MUST invoke this off the main thread (`Dispatchers.IO`).
     */
    internal fun callBiohackSync(
        op: String,
        args: String,
        ticket: CoreRuntime.BiohackAdmission.Ticket,
    ): String {
        if (!available) throw CoreBiohackException("$op: native core unavailable")
        val seam = callSeam
        val answer: String? = try {
            BiohackFileGate.journal.swiftSide {
                CoreBiohackAdmission.withTicket(ticket, op) {
                    if (seam != null) seam(op, args) else CoreRuntime.call(op, args)
                }.also {
                    // An op that waited behind this one was meant for the journal before. Counted also when it was refused: the door is asked.
                    if (op == JOURNAL_RESTORE) BiohackFileGate.journal.anotherFile()
                }
            }
        } catch (refused: IllegalStateException) {
            throw CoreBiohackException("$op: ${refused.message}", notAdmitted = true)
        }
        val raw = answer ?: throw CoreBiohackException("$op: no answer")
        val rootElement = runCatching { strictJson.parseToJsonElement(raw) }
            .getOrElse { throw CoreBiohackException("$op: answer is not strict JSON (${it.message})") }
        when (rootElement) {
            is JsonObject -> {
                val errorText = rootElement["error"]?.let { el -> (el as? JsonPrimitive)?.content ?: el.toString() }
                if (errorText != null) {
                    throw failed(op, errorText, rootElement)
                }
            }
            is JsonArray -> Unit
            else -> throw CoreBiohackException("$op: answer is not strict JSON object or array")
        }
        return raw
    }

    /**
     * Executes a side-effect-free `biohack.*` read op (`ORDINARY_READ` admission) off the main thread,
     * keeping [CoreRuntime.BiohackAdmission] strictly inside `com.noop.core`.
     */
    internal suspend fun callReadOp(
        op: String,
        argsJson: String,
        dbPath: String = "",
    ): String = withContext(Dispatchers.IO) {
        callBiohackSync(
            op = op,
            args = argsJson,
            ticket = CoreRuntime.BiohackAdmission.Ticket(
                dbPath = dbPath,
                openMode = CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_READ,
                operationId = "$op:${java.util.UUID.randomUUID()}",
                expectedGeneration = -1L,
            ),
        )
    }

    /**
     * Executes a live journal `biohack.*` write op (`ORDINARY_WRITE` admission with active process generation check)
     * off the main thread, keeping [CoreRuntime.BiohackAdmission] strictly inside `com.noop.core`.
     */
    internal suspend fun callWriteOp(
        op: String,
        argsJson: String,
        dbPath: String,
    ): String = withContext(Dispatchers.IO) {
        val expectedGen = com.noop.NoopApplication.instanceOrNull()
            ?.let { com.noop.NoopApplication.writerAdmissionOrNull(it)?.currentGeneration() }
            ?: -1L
        callBiohackSync(
            op = op,
            args = argsJson,
            ticket = CoreRuntime.BiohackAdmission.Ticket(
                dbPath = dbPath,
                openMode = CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE,
                operationId = "$op:${java.util.UUID.randomUUID()}",
                expectedGeneration = expectedGen,
            ),
        )
    }

    /**
     * The error of an op that the core answered with one, for every op of the journal. One that is no answer about what was asked
     * for (a refused dose, a backup that cannot be restored) has the file asked again before it goes on
     * ([BiohackStoreProvider.askTheFileAgain]).
     */
    private fun failed(op: String, errorText: String, answer: JsonObject): Exception {
        if (errorText.contains("STALE_SNAPSHOT_TOKEN")) return StaleSnapshotTokenException("$op: $errorText")
        val failure = CoreBiohackException(
            "$op: $errorText",
            refusal = answer["refusal"]?.let { runCatching { wire.decodeFromJsonElement(DoseRefusalWire.serializer(), it) }.getOrNull() },
            hold = answer["hold"]?.let { runCatching { wire.decodeFromJsonElement(JournalHoldWire.serializer(), it) }.getOrNull() },
            notRestored = (answer["notRestored"] as? JsonPrimitive)?.content,
            said = (answer["said"] as? JsonPrimitive)?.content,
        )
        Log.w(TAG, failure.message.orEmpty())
        val isAnAnswer = failure.refusal != null || failure.notRestored != null || failure.said != null
        if (!isAnAnswer && op !in OPS_BESIDE_AN_OPEN_JOURNAL) BiohackStoreProvider.askTheFileAgain(op)
        return failure
    }

    const val ENSURE_SCHEMA = "biohack.ensureSchema"
    private const val JOURNAL_RESTORE = "biohack.journalRestore"
    /** The opening itself, and what the card of a shut journal and the Backup page ask. None of them reads the open journal. */
    private val OPS_BESIDE_AN_OPEN_JOURNAL = setOf(
        ENSURE_SCHEMA, "biohack.journalHold", "biohack.restoreHold", "biohack.journalCopies", "biohack.journalFile",
        "biohack.journalIsOlder", "biohack.journalHasEntries", "biohack.forgetMealDoses", "biohack.vaultOffer",
        "biohack.journalBackupCheck", "biohack.journalCopyCheck", JOURNAL_RESTORE, "biohack.journalRestoreCancel",
    )

    /** Strict `kotlinx.serialization` decode of a [callBiohackSync] payload (never raw `JSONObject` bypass). */
    internal fun <T> decodeStrict(raw: String, serializer: KSerializer<T>): T =
        strictJson.decodeFromString(serializer, raw)

    /**
     * The one way every `biohack.*` op reaches the Swift core. Each op opens `goose_biohack.sqlite` with the core's own
     * SQLite, so it runs on the gate's Swift side ([BiohackFileGate.swiftSide]): no Kotlin use of the file meanwhile, and
     * Android's connection closed before it starts. Envelope validation uses strict `kotlinx.serialization.json.Json`
     * (no raw `JSONObject` bypass) and surfaces `STALE_SNAPSHOT_TOKEN` as [StaleSnapshotTokenException].
     */
    private inline fun <T> timed(
        op: String,
        encode: () -> JSONObject,
        crossinline call: (args: String) -> String?,
        decode: (JSONObject) -> T,
    ): T {
        if (!available) throw CoreBiohackException("$op: native core unavailable")
        val t0 = System.nanoTime()
        val args = encode().toString()
        val t1 = System.nanoTime()
        val seam = callSeam
        val answer: String? = try {
            BiohackFileGate.journal.swiftSide { if (seam != null) seam(op, args) else call(args) }
        } catch (refused: IllegalStateException) {
            throw CoreBiohackException("$op: ${refused.message}", notAdmitted = true)
        }
        val raw = answer ?: throw CoreBiohackException("$op: no answer")
        val t2 = System.nanoTime()
        val rootElement = runCatching { strictJson.parseToJsonElement(raw).jsonObject }
            .getOrElse { throw CoreBiohackException("$op: answer is not strict JSON object (${it.message})") }
        val errorText = rootElement["error"]?.let { el -> (el as? JsonPrimitive)?.content ?: el.toString() }
        if (errorText != null) {
            throw failed(op, errorText, rootElement)
        }
        val root = runCatching { JSONObject(rootElement.toString()) }
            .getOrElse { throw CoreBiohackException("$op: answer is not JSON") }
        val out = runCatching { decode(root) }.getOrElse { throw CoreBiohackException("$op: undecodable answer (${it.message})") }
        val t3 = System.nanoTime()
        Log.i(
            TAG,
            "$op args=${args.length}B encode=${ms(t1 - t0)}ms call=${ms(t2 - t1)}ms answer=${raw.length}B decode=${ms(t3 - t2)}ms",
        )
        return out
    }

    /** Executes a strict `kotlinx.serialization`-decoded `biohack.*` RPC off the main thread. */
    private suspend fun <T> timedStrict(
        op: String,
        args: String,
        ticket: CoreRuntime.BiohackAdmission.Ticket? = null,
        serializer: KSerializer<T>,
    ): T = withContext(Dispatchers.IO) {
        val raw = if (ticket != null) {
            callBiohackSync(op, args, ticket)
        } else {
            val defaultMode = if (op in CoreBiohackAdmission.pureReadOps) {
                CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_READ
            } else {
                CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE
            }
            val defaultGen = if (defaultMode == CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE) {
                com.noop.NoopApplication.instanceOrNull()
                    ?.let { com.noop.NoopApplication.writerAdmissionOrNull(it)?.currentGeneration() }
                    ?: -1L
            } else {
                -1L
            }
            callBiohackSync(
                op, args,
                CoreRuntime.BiohackAdmission.Ticket(
                    dbPath = "",
                    openMode = defaultMode,
                    operationId = "$op:${java.util.UUID.randomUUID()}",
                    expectedGeneration = defaultGen,
                ),
            )
        }
        runCatchingCancellable { strictJson.decodeFromString(serializer, raw) }
            .getOrElse { throw CoreBiohackException("$op: strict decode failed (${it.message})") }
    }

    // ---- Wave A2a Lazy v4 RPCs & Typed Wrappers (for Waves C1–C4) ----

    const val CHANNEL_CURVE_FOR_DAY = "biohack.channelCurveForBiologicalDay"
    const val DOSE_DETAIL_PAGED = "biohack.doseDetailPaged"
    const val DELETE_DOSES_BY_IDS = "biohack.deleteDosesByIds"
    const val CONFIRM_SCHEDULED_STACK = "biohack.confirmScheduledStack"
    const val UNDO_STACK_BATCH = "biohack.undoStackBatch"
    const val REPLACE_CUSTOM_BEHAVIOURS = "biohack.replaceCustomBehaviours"
    const val HAS_PENDING_RECOVERY = "biohack.hasPendingRecovery"
    const val PROGRAM_HORIZON_DRAFT_PREVIEW = "biohack.programHorizonDraftPreview"
    const val PROGRAM_OVERVIEW = "biohack.programOverview"
    const val BACKUP_SNAPSHOT = "biohack.backupSnapshot"
    const val SITE_ROTATION = "biohack.siteRotation"
    const val VIAL_BENCH = "biohack.vialBench"
    const val BLOODWORK_VAULT = "biohack.bloodworkVault"
    const val JOURNAL_REVISION = "biohack.journalRevision"
    const val VAULT_EXPORT = "biohack.vaultExport"
    const val VAULT_IMPORT = "biohack.vaultImport"
    const val MAINTENANCE = "biohack.maintenance"
    const val CLEAR_STORE = "biohack.clearStore"
    const val LIST_ALL_DOSES = "biohack.listAllDoses"
    const val DOSE_EXPORT_PAYLOADS = "biohack.doseExportPayloads"
    const val COMMIT_DOSE = "biohack.commitDose"
    const val OPEN_RECEIPTS = "biohack.openReceipts"
    const val TAKE_DUE = "biohack.takeDue"
    const val COMMIT_DOSE_STACK = "biohack.commitDoseStack"
    const val STACK_SHORTFALLS = "biohack.stackShortfalls"
    const val DOSE_UNITS = "biohack.doseUnits"
    const val DAY_SLOTS = "biohack.daySlots"
    const val SLOTS_FILLED_BY = "biohack.slotsFilledBy"
    const val ADD_COMPOUND = "biohack.addCompound"

    @Serializable
    data class EnsureSchemaResponse(
        val foundVersion: Int,
        val currentVersion: Int,
        val unindexedDoses: Int,
        /** Programs whose first day this open could not write; their days read as the older build read them until it is. */
        val programsWithoutFirstDay: Int = 0,
        /** Vials of an older file that this open gave a last day. A restored archive says how many. */
        val vialsWithWorkedOutLastDay: Int = 0,
    )

    @Serializable
    data class OpenReceiptDto(
        val stackCaptureId: String,
        val doseIds: List<String>,
        val takenAtEpochSec: Long,
        val commitUtcMs: Long,
        val undoDeadlineUtcMs: Long,
        val sentence: String,
        val status: String,
    )

    @Serializable
    data class OpenReceiptsResponse(val receipts: List<OpenReceiptDto>)

    /** A draft and the hash its preview showed, as `biohack.commitDoseStack` takes one, with what a tap holds besides. */
    data class StackDraftWire(
        val draft: DoseDraftWire,
        val draftHash: String,
        /**
         * The dose's own id, when its form makes it from what the dose is. One that is stored already, or that the user took
         * away, is left as it is and named in [CommitDoseStackResponse.keptDoseIds].
         */
        val doseId: String? = null,
        /** The amount in the user's own words. The draft's amount is then unrecorded. */
        val journalQuantity: com.noop.biohack.JournalQuantity? = null,
        /** The named group this dose is saved in. A due dose has none. */
        val group: com.noop.biohack.StackRecipe? = null,
        /** The saved preset picked for a dose from no vial, so that two capsules are counted as two. */
        val presetId: String? = null,
    )

    /** [status] is `REPLAYED` or `UNDONE` when the same save was sent before. Nothing was written by this call then. */
    @Serializable
    data class CommitDoseStackResponse(
        val status: String,
        val sentences: List<String>,
        val doseIds: List<String>,
        val receipt: StackConfirmReceiptDto,
        /** The doses with an id of their own that this save left alone. */
        val keptDoseIds: List<String> = emptyList(),
    )

    /** A dose that no longer fits its vial once the doses before it are drawn. [index] is its place among the drafts. */
    @Serializable
    data class StackShortfallWire(val index: Int, val compoundId: String, val compoundName: String, val lotId: String, val lotLabel: String)

    /** [refusals] are the doses that are refused by themselves, each with its `doseIndex`, a taken slot among them. */
    @Serializable
    data class StackShortfallsResponse(val shortfalls: List<StackShortfallWire>, val refusals: List<DoseRefusalWire>)

    /** [units] in the order to offer them. [ownUnit] is the compound's own, for a form with no amount in it yet. */
    @Serializable
    data class DoseUnitsResponse(val units: List<com.noop.data.DoseUnitCode>, val ownUnit: com.noop.data.DoseUnitCode)

    /**
     * The due doses of some days, in the order of their times (`biohack.daySlots`). [unreadable] are the schedules that cannot be read: a
     * dose of theirs may have been due, so a page names them.
     */
    @Serializable
    data class DaySlotsResponse(val slots: List<DaySlotWire>, val unreadable: List<String> = emptyList())

    /** What became of a due dose (Swift `SlotResult`). [due] can still be taken, and [missed] cannot. */
    @Suppress("EnumEntryName")
    @Serializable
    enum class SlotResultCode { comingUp, due, taken, takenLate, skipped, missed }

    /** One due dose of one day, and what became of it (Swift `DaySlot`). */
    @Serializable
    data class DaySlotWire(
        val slotKey: String,
        val scheduleId: String,
        val programId: String? = null,
        val compoundId: String,
        val amount: Double,
        val unit: com.noop.data.DoseUnitCode,
        val dueAtSec: Long,
        /** The day it was due. A weekly dose that was taken a day late is still of this day. */
        val dayIso: String,
        /** The step it is a dose of, to store with a dose that is logged for it. */
        val stepIndex: Int,
        val result: SlotResultCode,
        /** The dose that fills it. */
        val doseId: String? = null,
        /** What was logged of its compound by hand while it could be taken and fills no slot. */
        val loggedByHand: List<com.noop.data.LoggedByHandDto> = emptyList(),
    )

    /** Which due doses the doses of a save fill (`biohack.slotsFilledBy`), in the order of their times. */
    @Serializable
    data class SlotsFilledByResponse(val slots: List<FilledSlotWire>)

    /** An open due dose of the day of the save. [filledBy] is the place among the drafts of the dose that fills it, null when it stays due. */
    @Serializable
    data class FilledSlotWire(
        val slotKey: String,
        val compoundId: String,
        val dueAtEpochSec: Long,
        val amount: Double,
        val unit: com.noop.data.DoseUnitCode,
        val filledBy: Int? = null,
    )

    /** `biohack.supplyRead` with `op` `presetDose`. Both are absent when the preset does not say what one use of it is. */
    @Serializable
    data class PresetDoseResponse(val journalRevision: Long, val amount: Double? = null, val unit: com.noop.data.DoseUnitCode? = null)

    /**
     * The fields of the core's `NewCompound`. The core makes the compound's id from [requestId], which its form made when it
     * opened. What the user did not give is null and is left out.
     */
    data class NewCompoundArgs(
        val requestId: String,
        val name: String,
        val unit: String,
        val route: String,
        val halfLifeHours: Double? = null,
        val timeToPeakHours: Double? = null,
        val bioavailability: Double? = null,
        val usualAmount: Double? = null,
    ) {
        /** As the core reads them, into [args]. What is null is left out. */
        internal fun putInto(args: JSONObject): JSONObject = args.put("requestId", requestId).put("name", name).put("unit", unit).put("route", route)
            .putIf("halfLifeHours", halfLifeHours).putIf("timeToPeakHours", timeToPeakHours)
            .putIf("bioavailability", bioavailability).putIf("usualAmount", usualAmount)
    }

    /** [status] is `added`, or `exists` when a compound goes by that name already and nothing was written. */
    @Serializable
    data class AddCompoundResponse(val status: String, val compoundJson: String)

    @Serializable
    data class CommitDoseResponse(
        val status: String,
        val sentence: String,
        val draftHash: String,
        val doseId: String,
        val receipt: StackConfirmReceiptDto,
    )

    /** biohack.takeDue returns the stored fields of Swift IntakeGroupUndoReceipt.
     * Scheduled-stack confirmation has its own StackConfirmReceiptDto. */
    @Serializable
    data class TakeDueResponse(
        val status: TakeDueStatus,
        val receipt: IntakeGroupUndoReceiptDto? = null,
    )

    @Serializable
    enum class TakeDueStatus { COMMITTED, ALREADY_LOGGED, NOT_TAKEABLE }

    @Serializable
    data class IntakeGroupUndoReceiptDto(
        val stackCaptureId: String,
        val groupId: String,
        val groupTitle: String,
        val dayIso: String,
        val itemReceipts: List<IntakeUndoReceiptDto>,
        val committedAtMs: Long,
    )

    @Serializable
    data class IntakeUndoReceiptDto(
        val doseId: String,
        val slotKey: String,
        val scheduleId: String,
        val compoundId: String,
        val compoundName: String,
        val creditedStock: Double,
        val committedAtMs: Long,
        val lotCountedShort: Double? = null,
        val widgetRequestId: String? = null,
    )

    sealed interface SiteDecisionWire {
        data class Confirmed(val siteCode: String, val source: String = "userPicked") : SiteDecisionWire
        data object NotRecorded : SiteDecisionWire

        fun toJson(): JSONObject = when (this) {
            is Confirmed -> JSONObject().put("confirmed", JSONObject().put("siteCode", siteCode).put("source", source))
            NotRecorded -> JSONObject().put("notRecorded", JSONObject())
        }
    }

    sealed interface LotDecisionWire {
        data class Confirmed(val lotId: String, val presetId: String? = null, val source: String = "userPicked") : LotDecisionWire
        data object NotRecorded : LotDecisionWire

        fun toJson(): JSONObject = when (this) {
            is Confirmed -> JSONObject().put(
                "confirmed",
                JSONObject().put("lotId", lotId).putIf("presetId", presetId).put("source", source),
            )
            NotRecorded -> JSONObject().put("notRecorded", JSONObject())
        }
    }

    sealed interface DoseAmountDraftWire {
        data class Known(val value: Double, val unit: String) : DoseAmountDraftWire
        data object Unrecorded : DoseAmountDraftWire

        fun toJson(): JSONObject = when (this) {
            is Known -> JSONObject().put("known", JSONObject().put("value", value).put("unit", unit))
            Unrecorded -> JSONObject().put("unrecorded", JSONObject())
        }
    }

    sealed interface DoseWhenDraftWire {
        data object Now : DoseWhenDraftWire
        data class At(val epochSec: Long) : DoseWhenDraftWire

        fun toJson(): JSONObject = when (this) {
            Now -> JSONObject().put("now", JSONObject())
            is At -> JSONObject().put("at", JSONObject().put("epochSec", epochSec))
        }
    }

    data class DoseSlotRefWire(
        val scheduleId: String,
        val slotKey: String,
        val programId: String,
        val scheduleStepIndex: Int,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("scheduleId", scheduleId)
            .put("slotKey", slotKey)
            .put("programId", programId)
            .put("scheduleStepIndex", scheduleStepIndex)
    }

    data class DoseDraftWire(
        val requestId: String,
        val compoundId: String,
        val compoundName: String,
        val amount: DoseAmountDraftWire,
        val route: String,
        val formulation: String,
        val fedState: String = "AUTO",
        val site: SiteDecisionWire = SiteDecisionWire.NotRecorded,
        val lot: LotDecisionWire = LotDecisionWire.NotRecorded,
        val whenDraft: DoseWhenDraftWire = DoseWhenDraftWire.Now,
        val slot: DoseSlotRefWire? = null,
        val note: String = "",
        val overrideHalfLifeHours: Double? = null,
        val zoneId: String = GooseSessionClocks.current().zone.id,
        /** The user's yes to "Was it taken from this vial?", which [CoreGoose.DoseCommitPreviewResponse.asksIfTaken] asks. */
        val takenFromVial: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("requestId", requestId)
            .put("compoundId", compoundId)
            .put("compoundName", compoundName)
            .put("amount", amount.toJson())
            .put("route", route)
            .put("formulation", formulation)
            .put("fedState", fedState)
            .put("site", site.toJson())
            .put("lot", lot.toJson())
            .put("when", whenDraft.toJson())
            .put("slot", slot?.toJson() ?: JSONObject.NULL)
            .put("note", note)
            .put("overrideHalfLifeHours", overrideHalfLifeHours ?: JSONObject.NULL)
            .put("zoneId", zoneId)
            .apply { if (takenFromVial) put("takenFromVial", true) }
    }

    @Serializable
    data class ChannelCurveForDayResponse(
        val compoundId: String,
        val logicalDayIso: String,
        val windowStartEpochSec: Long,
        val windowEndEpochSec: Long,
        val sampleCount: Int,
        val displayUnitLabel: String,
        /** These three are null, and the samples empty, when nobody can give a level ([DoseDetailResponse.activeNowCanonical]). */
        val peakInHistoryCanonical: Double? = null,
        val dayPeakCanonical: Double? = null,
        val currentAtNowCanonical: Double? = null,
        /** The doses that still reach into the day and are in no level here. */
        val dosesLeftOut: DosesLeftOutDto? = null,
        val onBoard: Boolean,
        val normalizedSamples: String,
        val rawCanonicalSamples: String,
        /** `Assumes 75 kg`, beside a level of alcohol. Null when the weight was given. */
        val weightAssumed: String? = null,
    )

    @Serializable
    data class DoseHistoryRowV4(
        val id: String,
        val takenAtEpochSec: Long,
        val doseAmount: Double,
        val doseUnit: String,
        val doseMg: Double,
        val route: String? = null,
        val formulation: String,
        val fedState: String,
        val doseUnknown: Boolean,
        val note: String,
        val injectionSite: String?,
        val programId: String?,
        val lotId: String?,
        val presetId: String?,
        val sessionNotes: List<SessionNoteWireV4>,
    )

    @Serializable
    data class SessionNoteWireV4(val id: String, val recordedAtEpochSec: Long, val text: String)

    @Serializable
    data class DoseDetailPagedResponse(
        val fenceToken: JournalFenceTokenDto,
        val totalHistoryCount: Int,
        val cursor: Int,
        val nextCursor: Int?,
        val history: List<DoseHistoryRowV4>,
        val analysis: DoseDetailSnapshotV4Dto?,
        val siteRotation: SiteRotationStatusDto,
    )

    @Serializable
    data class JournalRevisionResponse(val journalRevision: Long)

    @Serializable
    data class HasPendingRecoveryResponse(val hasPendingRecovery: Boolean)

    @Serializable
    data class BackupSnapshotResponse(
        val created: Boolean,
        val destPath: String,
        val sizeBytes: Long,
        val walBusy: Int,
        val walLogFrames: Int,
        val walCheckpointedFrames: Int,
        val integrityOk: Boolean,
        val sha256Hex: String?,
    )

    @Serializable
    data class ProgramHorizonDraftPreviewResponse(
        val compoundId: String,
        val displayUnit: String,
        val startEpochSec: Long,
        val endEpochSec: Long,
        val sampleCount: Int,
        val overallPeakCanonical: Double,
        val overallTroughCanonical: Double,
        val epochs: List<Long>,
        val centralSamples: String,
        val isProjectedFlags: List<Boolean>,
    )

    @Serializable
    data class BloodworkVaultResponse(
        val journalRevision: Long,
        val panelPayloadsJson: List<String>,
        val intervals: List<BiomarkerIntervalDto>,
        val draws: List<BiomarkerDrawPointV4Dto>,
    )

    @Serializable
    data class StockLotEffectDto(
        val doseId: String,
        val compoundId: String,
        val lotId: String?,
        val appliedStock: Double,
        val appliedLot: Double,
        /** How much more the dose took than Goose counted in its vial. Null when the count held it. */
        val lotCountedShort: Double? = null,
    )

    @Serializable
    data class StackConfirmReceiptDto(
        val stackCaptureId: String,
        val requestId: String?,
        val payloadHash: String?,
        val operationId: String,
        val expectedGeneration: Long?,
        val insertedDoseIds: List<String>,
        val retakeDoseIds: List<String>,
        val stockLotEffects: List<StockLotEffectDto>,
        val commitUtcMs: Long,
        val undoDeadlineUtcMs: Long,
        val status: String,
    ) {
        fun toWire(): StackConfirmReceiptWire = StackConfirmReceiptWire(
            stackCaptureId = stackCaptureId, requestId = requestId, payloadHash = payloadHash,
            operationId = operationId, expectedGeneration = expectedGeneration,
            insertedDoseIds = insertedDoseIds, retakeDoseIds = retakeDoseIds,
            commitUtcMs = commitUtcMs, undoDeadlineUtcMs = undoDeadlineUtcMs, status = status,
        )
    }

    @Serializable
    data class UndoStackBatchResponse(
        val status: String,
        val removedCount: Int,
        val removedDoseIds: List<String>,
        /** With `CHANGED_SINCE`: what is in the way, and when. */
        val kind: String? = null,
        val name: String? = null,
        val atMs: Long? = null,
    ) {
        fun toOutcome(): StackUndoOutcome = StackUndoOutcome(
            status = runCatching { StackUndoStatus.valueOf(status) }.getOrElse { StackUndoStatus.CORRUPT_OR_MISSING_RECEIPT },
            removedCount = removedCount,
            removedDoseIds = removedDoseIds,
            inTheWay = if (name != null && atMs != null) com.noop.biohack.UndoAnswer.ChangedSince(kind.orEmpty(), name, atMs) else null,
        )
    }

    @Serializable
    data class VaultExportResponse(
        val json: String,
        val schemaVersion: Int,
        /** What the page says once the file is written. */
        val said: String,
    )

    /** What is asked before a vault is added to the dose journal. The page writes no word of it. */
    @Serializable
    data class VaultOffer(val title: String, val message: String, val confirm: String, val cancel: String)

    @Serializable
    data class VaultImportResponse(
        val schemaVersion: Int,
        val exportedAtMs: Long,
        val totalRecords: Int,
        val stackCount: Int,
        val doseCount: Int,
        val protocolCount: Int,
        val observationCount: Int,
        val evidenceCount: Int,
        val metabolicCount: Int,
        val sailingCount: Int,
        val biomarkerPanelCount: Int,
        val scheduleCount: Int,
        val customCompoundCount: Int,
        val compoundOverrideCount: Int,
        val doseNoteCount: Int,
        val foodSuppressionCount: Int,
        val presetCount: Int,
        val inventoryCount: Int,
        val stackRecipeCount: Int,
        val programCount: Int,
        val inventoryLotCount: Int,
        val customBehaviourCount: Int,
        /** Vials of an old file whose last day was worked out, and can be off by one. The page of the restore says how many. */
        val vialsWithWorkedOutLastDay: Int = 0,
        /** What the page says of it. */
        val said: String,
    )

    @Serializable
    data class MaintenanceResponse(
        val dbName: String,
        val quickCheckOk: Boolean,
        val quickCheckMessage: String,
        val walCheckpointed: Boolean,
        val optimized: Boolean,
        val sizeBytes: Long,
    )

    @Serializable
    data class ClearStoreResponse(val ok: Boolean, val storeScope: String)

    @Serializable
    data class PagedExportPayloadsResponse(
        val fenceToken: JournalFenceTokenDto,
        val totalCount: Int,
        val cursor: Int,
        val nextCursor: Int?,
        val payloads: List<String>,
    )

    suspend fun channelCurveForBiologicalDay(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        zoneId: String? = null,
        compoundId: String,
        logicalDayIso: String,
        nowEpochSec: Long,
        mealEpochsSec: List<Long>? = null,
        body: CoreBodyContext.Body? = null,
    ): ChannelCurveForDayResponse {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .putIf("zoneId", zoneId)
            .put("compoundId", compoundId)
            .put("logicalDayIso", logicalDayIso)
            .put("nowEpochSec", nowEpochSec)
            .putIf("mealEpochsSec", mealEpochsSec?.let { JSONArray(it) })
            .body(body)
        return timedStrict(CHANNEL_CURVE_FOR_DAY, args.toString(), serializer = ChannelCurveForDayResponse.serializer())
    }

    suspend fun doseDetailPaged(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        compoundId: String,
        nowEpochSec: Long,
        cursor: Int = 0,
        limit: Int = 50,
        expectedFenceToken: JournalFenceTokenDto? = null,
        storeGeneration: Long? = null,
        journalRevision: Long? = null,
        startDayIso: String? = null,
        outcomes: List<CoreGooseWire.DoseDetailInputs.Outcome>? = null,
        behaviours: List<CoreGooseWire.DoseDetailInputs.Behaviour>? = null,
        sleepCovariateKey: String? = null,
    ): DoseDetailPagedResponse {
        val fenceObj = expectedFenceToken?.let {
            JSONObject().put("storeGeneration", it.storeGeneration).put("journalRevision", it.journalRevision)
        }
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("compoundId", compoundId)
            .put("nowEpochSec", nowEpochSec)
            .put("cursor", cursor)
            .put("limit", limit.coerceIn(1, 50))
            .putIf("expectedFenceToken", fenceObj)
            .putIf("storeGeneration", storeGeneration)
            .putIf("journalRevision", journalRevision)
            .putIf("startDayIso", startDayIso)
            .putIf("outcomes", outcomes?.let { list ->
                JSONArray(list.map { o ->
                    JSONObject().put("key", o.key).put("polarity", o.polarity.name)
                        .put("values", JSONArray(o.values.map { v -> v?.let(::numberValue) ?: JSONObject.NULL }))
                })
            })
            .putIf("behaviours", behaviours?.let { list ->
                JSONArray(list.map { b ->
                    JSONObject().put("canonical", b.canonical).putIf("displayName", b.displayName)
                        .put("answers", JSONArray(b.answers.map { ans -> ans ?: JSONObject.NULL }))
                })
            })
            .putIf("sleepCovariateKey", sleepCovariateKey)
        return timedStrict(DOSE_DETAIL_PAGED, args.toString(), serializer = DoseDetailPagedResponse.serializer())
    }

    /** Loads all pages of `biohack.doseDetailPaged`, restarting cleanly from page 1 on [StaleSnapshotTokenException]. */
    suspend fun doseDetailAllHistoryPaged(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        compoundId: String,
        nowEpochSec: Long,
        storeGeneration: Long,
        pageSize: Int = 50,
        maxRetries: Int = 2,
    ): List<DoseHistoryRowV4> {
        repeat(maxRetries + 1) { attempt ->
            try {
                val out = mutableListOf<DoseHistoryRowV4>()
                var cursor = 0
                var token: JournalFenceTokenDto? = null
                while (true) {
                    val page = doseDetailPaged(
                        dbPath = dbPath, zone = zone, compoundId = compoundId, nowEpochSec = nowEpochSec,
                        cursor = cursor, limit = pageSize, expectedFenceToken = token,
                        storeGeneration = storeGeneration, journalRevision = null,
                    )
                    token = page.fenceToken
                    out += page.history
                    val next = page.nextCursor ?: return out
                    cursor = next
                }
            } catch (stale: StaleSnapshotTokenException) {
                if (attempt == maxRetries) throw stale
            }
        }
        return emptyList()
    }

    suspend fun programHorizonDraftPreview(
        zone: CoreGooseWire.ZoneRecord?,
        scheduleJson: JSONObject,
        compoundSpecJson: JSONObject? = null,
        confirmedDosesJson: JSONArray? = null,
        fromDayIso: String,
        toDayIso: String,
        asOfEpochSec: Long,
        stepSec: Long = 3_600L,
        mealEpochsSec: List<Long>? = null,
    ): ProgramHorizonDraftPreviewResponse {
        val args = JSONObject()
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("schedule", scheduleJson)
            .putIf("compoundSpec", compoundSpecJson)
            .putIf("confirmedDoses", confirmedDosesJson)
            .put("fromDayIso", fromDayIso)
            .put("toDayIso", toDayIso)
            .put("asOfEpochSec", asOfEpochSec)
            .put("stepSec", stepSec)
            .putIf("mealEpochsSec", mealEpochsSec?.let { JSONArray(it) })
        return timedStrict(PROGRAM_HORIZON_DRAFT_PREVIEW, args.toString(), serializer = ProgramHorizonDraftPreviewResponse.serializer())
    }

    /** Where a program is in its life (Swift `ProgramOverview.Stands`). */
    @Serializable
    enum class ProgramStands {
        @SerialName("running") Running,
        @SerialName("startsLater") StartsLater,
        @SerialName("paused") Paused,
        @SerialName("ended") Ended,
    }

    /** Why the step a program is on has not moved on (Swift `ProgramOverview.StepState`). */
    @Serializable
    enum class ProgramStepState {
        @SerialName("onTime") OnTime,
        @SerialName("missed") Missed,
        @SerialName("skipped") Skipped,
        @SerialName("moved") Moved,
        @SerialName("last") Last,
    }

    /** What the form may not change, because the program's doses are not all of one shape. */
    @Serializable
    enum class ProgramFormLimit {
        @SerialName("interval") Interval,
        @SerialName("stepTimes") StepTimes,
        @SerialName("stepIntervals") StepIntervals,
        @SerialName("stepsInCycle") StepsInCycle,
        @SerialName("trialParts") TrialParts,
    }

    /** One dose of a program, at the step it is on today. */
    @Serializable
    data class ProgramOverviewDose(
        val scheduleId: String,
        val compoundId: String,
        val compoundName: String,
        val amount: Double,
        val unit: com.noop.data.DoseUnitCode,
        val route: com.noop.data.RouteCode,
    )

    /** How often a program's doses fall: by hours, by weekday, or by a cycle of days on and off. */
    @Serializable
    data class ProgramHowOften(
        val intervalHours: Double? = null,
        /** 1 is Monday. */
        val weekdays: List<Int>? = null,
        val cycleOnDays: Int? = null,
        val cycleOffDays: Int? = null,
        val cycleDay: Int? = null,
    )

    /** One step of a titration, as the form counts them. */
    @Serializable
    data class ProgramStepDto(
        val number: Int,
        val amount: Double,
        val unit: com.noop.data.DoseUnitCode,
        /** The days with a dose the step asks for. */
        val doses: Int,
        /** How many of those days the journal has a dose of this step on. */
        val logged: Int,
        val isNow: Boolean,
    )

    /** One part of a trial and the days it runs. */
    @Serializable
    data class ProgramTrialPart(val name: String, val days: Int, val fromDayIso: String, val toDayIso: String)

    /**
     * How one program stands (`biohack.programOverview`, Swift `ProgramOverview`): the one answer behind the Programs page, a
     * program's own page and the program form. A schedule that belongs to no program is one of these too, with [isProgram] false.
     * A paused program does not say since when: nothing stores that day.
     */
    @Serializable
    data class ProgramOverviewDto(
        val id: String,
        val title: String,
        val isProgram: Boolean,
        val stands: ProgramStands,
        val firstDoseAtEpochSec: Long? = null,
        val startedDayIso: String,
        val lastDayIso: String? = null,
        val doses: List<ProgramOverviewDose>,
        val howOften: ProgramHowOften,
        /** Minutes after midnight, in order, without repeats. */
        val timesMinutes: List<Int>,
        val nextAtEpochSec: Long? = null,
        val thenAtEpochSec: Long? = null,
        val taken28: AdherenceScopeWindowDto,
        val takenSoFar: AdherenceScopeWindowDto,
        val missedDays: Int,
        val steps: List<ProgramStepDto>,
        val stepState: ProgramStepState,
        val stepStateDayIso: String? = null,
        /** First dose of the next step if the remaining doses are taken as planned. */
        val nextStepDayIso: String? = null,
        val formLimit: ProgramFormLimit? = null,
        val trialParts: List<ProgramTrialPart>,
    )

    /**
     * How every program stands, and every schedule that belongs to none, in the order the pages list them: running first, then the
     * ones that start later, the paused and the ended. Nothing here is worked out on the phone. It writes nothing.
     */
    suspend fun programOverview(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        nowEpochSec: Long,
    ): List<ProgramOverviewDto> {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowEpochSec", nowEpochSec)
        return timedStrict(PROGRAM_OVERVIEW, args.toString(), serializer = ListSerializer(ProgramOverviewDto.serializer()))
    }

    suspend fun vialBench(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        nowEpochSec: Long,
        compoundId: String? = null,
        cooldownDays: Int? = null,
    ): VialBenchSnapshotDto {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowEpochSec", nowEpochSec)
            .putIf("compoundId", compoundId)
            .putIf("cooldownDays", cooldownDays)
        return timedStrict(VIAL_BENCH, args.toString(), serializer = VialBenchSnapshotDto.serializer())
    }

    /**
     * Which due doses the doses of one save fill, for the line above its button. [drafts] are every dose of the save, with one time. A dose
     * that is due and stays due is in the answer too, when the save has its compound.
     */
    suspend fun slotsFilledBy(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        nowEpochSec: Long,
        drafts: List<DoseDraftWire>,
    ): SlotsFilledByResponse {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowEpochSec", nowEpochSec)
            .put("drafts", JSONArray(drafts.map { it.toJson() }))
        return timedStrict(SLOTS_FILLED_BY, args.toString(), serializer = SlotsFilledByResponse.serializer())
    }

    suspend fun siteRotation(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        compoundId: String?,
        route: Route,
        policy: String? = null,
        allowedSites: List<InjectionSiteCode>? = null,
        nowEpochSec: Long,
        cooldownDays: Int? = null,
    ): SiteRotationStatusDto {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .putIf("compoundId", compoundId)
            .put("route", route.name)
            .putIf("policy", policy)
            .putIf("allowedSites", allowedSites?.let { JSONArray(it.map { s -> s.name }) })
            .put("nowEpochSec", nowEpochSec)
            .putIf("cooldownDays", cooldownDays)
        return timedStrict(SITE_ROTATION, args.toString(), serializer = SiteRotationStatusDto.serializer())
    }

    suspend fun bloodworkVault(
        dbPath: String?,
        whoopDbPath: String? = null,
        zone: CoreGooseWire.ZoneRecord?,
        nowEpochSec: Long,
    ): BloodworkVaultResponse {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("whoopDbPath", whoopDbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowEpochSec", nowEpochSec)
        return timedStrict(BLOODWORK_VAULT, args.toString(), serializer = BloodworkVaultResponse.serializer())
    }

    suspend fun journalRevision(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        nowEpochSec: Long,
    ): Long {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowEpochSec", nowEpochSec)
        return timedStrict(JOURNAL_REVISION, args.toString(), serializer = JournalRevisionResponse.serializer()).journalRevision
    }

    suspend fun undoStackBatch(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        stackCaptureId: String,
        operationId: String? = null,
        committedAtMs: Long? = null,
        expectedGeneration: Long? = null,
        nowMs: Long,
    ): StackUndoOutcome {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("stackCaptureId", stackCaptureId)
            .putIf("operationId", operationId)
            .putIf("committedAtMs", committedAtMs)
            .putIf("expectedGeneration", expectedGeneration)
            .put("nowMs", nowMs)
        return writing({ it.status == StackUndoStatus.UNDONE }) {
            timedStrict(UNDO_STACK_BATCH, args.toString(), serializer = UndoStackBatchResponse.serializer()).toOutcome()
        }
    }

    suspend fun hasPendingRecovery(
        dbPath: String,
        ticket: CoreRuntime.BiohackAdmission.Ticket? = null,
    ): Boolean = timedStrict(
        HAS_PENDING_RECOVERY,
        JSONObject().put("dbPath", dbPath).toString(),
        ticket = ticket,
        serializer = HasPendingRecoveryResponse.serializer(),
    ).hasPendingRecovery

    suspend fun backupSnapshot(
        dbPath: String,
        destPath: String,
        ticket: CoreRuntime.BiohackAdmission.Ticket,
    ): BackupSnapshotResponse = timedStrict(
        BACKUP_SNAPSHOT,
        JSONObject().put("dbPath", dbPath).put("destPath", destPath).toString(),
        ticket = ticket,
        serializer = BackupSnapshotResponse.serializer(),
    )

    suspend fun vaultExport(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        nowMs: Long,
        ticket: CoreRuntime.BiohackAdmission.Ticket? = null,
    ): VaultExportResponse = timedStrict(
        VAULT_EXPORT,
        JSONObject().putIf("dbPath", dbPath).putIf("zone", zone?.let(CoreGooseWire::encode)).put("nowMs", nowMs).toString(),
        ticket = ticket,
        serializer = VaultExportResponse.serializer(),
    )

    /** Reads the file whole. It opens no store. */
    suspend fun vaultOffer(vaultJson: String, zone: CoreGooseWire.ZoneRecord, nowMs: Long): VaultOffer = timedStrict(
        "biohack.vaultOffer",
        JSONObject().put("vaultJson", vaultJson).put("zone", CoreGooseWire.encode(zone)).put("nowMs", nowMs).toString(),
        serializer = VaultOffer.serializer(),
    )

    /** Adds a vault to the dose journal. What is in the journal alone stays. */
    suspend fun vaultImport(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        nowEpochSec: Long,
        vaultJson: String,
        ticket: CoreRuntime.BiohackAdmission.Ticket,
    ): VaultImportResponse = timedStrict(
        VAULT_IMPORT,
        JSONObject().putIf("dbPath", dbPath).putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowEpochSec", nowEpochSec).put("vaultJson", vaultJson).toString(),
        ticket = ticket,
        serializer = VaultImportResponse.serializer(),
    )

    suspend fun maintenance(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        nowEpochSec: Long,
        ticket: CoreRuntime.BiohackAdmission.Ticket? = null,
    ): MaintenanceResponse = timedStrict(
        MAINTENANCE,
        JSONObject().putIf("dbPath", dbPath).putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowEpochSec", nowEpochSec).toString(),
        ticket = ticket,
        serializer = MaintenanceResponse.serializer(),
    )

    suspend fun clearStore(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord?,
        nowEpochSec: Long,
        storeMode: BiohackStoreMode,
        ticket: CoreRuntime.BiohackAdmission.Ticket? = null,
    ): ClearStoreResponse {
        require(storeMode != BiohackStoreMode.READ_ONLY) { "clearStore refused on READ_ONLY handle" }
        val args = JSONObject().putIf("dbPath", dbPath).putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowEpochSec", nowEpochSec).put("storeScope", storeMode.name)
        return timedStrict(CLEAR_STORE, args.toString(), ticket = ticket, serializer = ClearStoreResponse.serializer())
    }

    private fun ms(nanos: Long): String = String.format(java.util.Locale.US, "%.3f", nanos / 1e6)

    private fun numberValue(d: Double): Any = when {
        d.isNaN() -> "NaN"
        d == Double.POSITIVE_INFINITY -> "Infinity"
        d == Double.NEGATIVE_INFINITY -> "-Infinity"
        else -> d
    }

    private fun numberOf(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        "NaN" -> Double.NaN
        "Infinity" -> Double.POSITIVE_INFINITY
        "-Infinity" -> Double.NEGATIVE_INFINITY
        else -> throw IllegalArgumentException("not a number: $v")
    }

    private fun JSONObject.optNum(key: String, d: Double?): JSONObject = if (d == null) this else put(key, numberValue(d))
    private fun JSONObject.putIf(key: String, v: Any?): JSONObject = if (v == null) this else put(key, v)
    private fun JSONObject.dbl(key: String): Double = numberOf(get(key))
    private fun JSONObject.optStr(key: String): String? = if (!has(key) || isNull(key)) null else getString(key)
    private fun JSONObject.optDbl(key: String): Double? = if (isNull(key) || !has(key)) null else numberOf(get(key))
    private fun JSONObject.optLongOrNull(key: String): Long? = if (isNull(key) || !has(key)) null else getLong(key)
    private fun JSONObject.doubles(key: String): List<Double> {
        val arr = getJSONArray(key)
        return List(arr.length()) { numberOf(arr.get(it)) }
    }

    /**
     * The wearer's body for the ethanol model (spec §1.1), as the two keys the op structs take. Absent means the core's
     * standard body (75 kg, "unspecified"), which is what every call sent before these keys existed.
     */
    private fun JSONObject.body(body: CoreBodyContext.Body?): JSONObject =
        if (body == null) this else optNum("bodyWeightKg", body.givenWeightKg).put("bodySex", body.sex)

    /** Explicitly runs schema migration / verification before any read or default-stack seed (`D1`). */
    suspend fun ensureSchema(
        dbPath: String,
        zone: CoreGooseWire.ZoneRecord? = null,
        zoneId: String? = null,
        nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
        ticket: CoreRuntime.BiohackAdmission.Ticket? = null,
    ): EnsureSchemaResponse {
        val args = JSONObject()
            .put("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .putIf("zoneId", zoneId)
            .put("nowEpochSec", nowEpochSec)
        return timedStrict(ENSURE_SCHEMA, args.toString(), ticket = ticket, serializer = EnsureSchemaResponse.serializer())
    }

    // ---- A dose journal that does not open (Swift `JournalHold`, `JournalFile`). Every word is the core's. ----

    /** Why the journal stays shut, as one card, and what can be done, in this order. */
    @Serializable
    data class JournalHoldWire(
        val page: String,
        val title: String,
        val message: String,
        val choices: List<Choice>,
        /** It ends by itself: the file was in use for a moment. Whoever meets it asks again instead of keeping it. */
        val opensByItself: Boolean = false,
        /** For a widget and a reminder, which offer nothing while the journal is shut. */
        val outsideTitle: String,
        val outsideMessage: String,
    ) {
        @Serializable
        enum class Way { tryAgain, restoreBackup, saveFile }

        @Serializable
        data class Choice(val way: Way, val label: String)
    }

    /** Why Goose does not go on after a restore that stopped half way, as one card in place of the app (Swift `RestoreHold`). */
    @Serializable
    data class RestoreHoldWire(
        val page: String,
        val title: String,
        val message: String,
        val choices: List<Choice>,
        /** Asked before [Way.openAsItIs]. */
        val beforeOpening: Question,
        val archiveName: String,
        val saved: String,
        val notSaved: String,
    ) {
        @Serializable
        enum class Way { tryAgain, goBack, saveFiles, openAsItIs }

        @Serializable
        data class Choice(val way: Way, val label: String)

        @Serializable
        data class Question(val title: String, val message: String, val confirm: String, val cancel: String)
    }

    /** What is asked before a restore, once the backup has been checked. */
    @Serializable
    data class JournalRestoreOffer(val title: String, val message: String, val confirm: String, val cancel: String)

    /** What is said once the restored journal has opened. */
    @Serializable
    data class JournalRestoreDone(val title: String, val message: String, val goOn: String)

    /** The files that "Save the journal file" hands over, as they are on the phone. */
    @Serializable
    data class JournalFilesToSave(
        val paths: List<String>, val archiveName: String, val message: String, val saved: String, val notSaved: String,
    ) {
        /** Whether [journal] itself is among them. It is the first then. Without it the rest is no journal, or an older one. */
        fun has(journal: java.io.File): Boolean = paths.firstOrNull()?.let { java.io.File(it) } == journal
    }

    /**
     * A journal kept beside the one in use. What it is and why it is kept is the core's to say. The next start after [endsAtMs]
     * deletes it.
     */
    @Serializable
    data class JournalCopy(val path: String, val kind: String, val version: Int, val madeAtMs: Long, val endsAtMs: Long)

    /**
     * Those journals, newest first after a word on the one in use, and what the Backup page says of each. The page writes no word of it.
     * [save] is what a row offers, and [whoCanRead] stands beside it before anything is saved.
     */
    @Serializable
    data class KeptJournals(val title: String, val rows: List<Row>, val save: String, val whoCanRead: String) {
        /** [goBack] is the button that asks for [journalCopyCheck]. Null for the journal in use. */
        @Serializable
        data class Row(val copy: JournalCopy, val title: String, val message: String, val goBack: String? = null)
    }

    @Serializable
    private data class JournalStepDone(val ok: Boolean)

    /** The hold for a [cause] that stopped the app before the core could look at the journal. */
    suspend fun journalHold(cause: String): JournalHoldWire =
        timedStrict("biohack.journalHold", JSONObject().put("cause", cause).toString(), serializer = JournalHoldWire.serializer())

    /** The card for a restore that stopped half way, from what the phone found ([DoseArchive.StoppedRestore]). Opens no store. */
    internal suspend fun restoreHold(found: DoseArchive.StoppedRestore): RestoreHoldWire =
        timedStrict(
            "biohack.restoreHold",
            JSONObject().put("backupIsInPlace", found.backupIsInPlace).put("hasDataFromBefore", found.hasDataFromBefore)
                .put("opensWithoutNights", found.opensWithoutNights).putIf("needBytes", found.needBytes).toString(),
            serializer = RestoreHoldWire.serializer(),
        )

    /** Reads the folder beside the journal, so it answers also while the journal is shut. */
    suspend fun keptJournals(dbPath: String, zone: CoreGooseWire.ZoneRecord, nowMs: Long): KeptJournals =
        timedStrict(
            "biohack.journalCopies",
            JSONObject().put("dbPath", dbPath).put("zone", CoreGooseWire.encode(zone)).put("nowEpochMs", nowMs).toString(),
            serializer = KeptJournals.serializer(),
        )

    @Serializable
    private data class JournalAge(val isOlder: Boolean, val inspected: Boolean = false)

    /**
     * Whether the journal is from an older Goose and waits for its update. It writes nothing to the file, so a backup asks it before the
     * door ([BiohackStoreProvider.leftOutOfBackup]). Blocking.
     */
    internal fun journalIsOlder(dbPath: String): Boolean = kotlinx.coroutines.runBlocking {
        val age = timedStrict("biohack.journalIsOlder", JSONObject().put("dbPath", dbPath).toString(), serializer = JournalAge.serializer())
        // Earlier native builds also returned false when SQLite could not inspect the file.
        if (!age.isOlder && !age.inspected) throw CoreBiohackException("Journal age was not confirmed")
        age.isOlder
    }

    /** What a save of the journal at [dbPath] hands over: that file, then what belongs to it. It may be the one in use or a kept one. */
    suspend fun journalFile(dbPath: String): JournalFilesToSave =
        timedStrict("biohack.journalFile", JSONObject().put("dbPath", dbPath).toString(), serializer = JournalFilesToSave.serializer())

    /** Checks the backup at [archivePath] and makes its journal ready. The journal on the phone is not touched. */
    suspend fun journalBackupCheck(dbPath: String, archivePath: String, zone: CoreGooseWire.ZoneRecord, nowMs: Long): JournalRestoreOffer =
        timedStrict(
            "biohack.journalBackupCheck",
            JSONObject().put("dbPath", dbPath).put("archivePath", archivePath).put("zone", CoreGooseWire.encode(zone))
                .put("nowEpochMs", nowMs).toString(),
            serializer = JournalRestoreOffer.serializer(),
        )

    /** The same for a journal that Goose kept: [copyPath] is its [JournalCopy.path]. The kept one stays, and so does the one in use. */
    suspend fun journalCopyCheck(dbPath: String, copyPath: String, zone: CoreGooseWire.ZoneRecord, nowMs: Long): JournalRestoreOffer =
        timedStrict(
            "biohack.journalCopyCheck",
            JSONObject().put("dbPath", dbPath).put("copyPath", copyPath).put("zone", CoreGooseWire.encode(zone))
                .put("nowEpochMs", nowMs).toString(),
            serializer = JournalRestoreOffer.serializer(),
        )

    /** Puts the checked journal in the place of the one there, which is moved aside, and opens it once. */
    suspend fun journalRestore(dbPath: String, zone: CoreGooseWire.ZoneRecord, nowMs: Long): JournalRestoreDone =
        timedStrict(
            JOURNAL_RESTORE,
            JSONObject().put("dbPath", dbPath).put("zone", CoreGooseWire.encode(zone)).put("nowEpochMs", nowMs).toString(),
            serializer = JournalRestoreDone.serializer(),
        )

    /** The wearer said no: what the check made ready goes. */
    suspend fun journalRestoreCancel(dbPath: String) {
        timedStrict("biohack.journalRestoreCancel", JSONObject().put("dbPath", dbPath).toString(), serializer = JournalStepDone.serializer())
    }

    /** Blocking variant of [ensureSchema] for process startup (runs on [Dispatchers.IO]). */
    internal fun ensureSchemaSync(
        dbPath: String,
        zone: CoreGooseWire.ZoneRecord? = null,
        zoneId: String? = null,
        nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
        expectedGeneration: Long = -1L,
    ): EnsureSchemaResponse = kotlinx.coroutines.runBlocking(Dispatchers.IO) {
        ensureSchema(
            dbPath = dbPath,
            zone = zone,
            zoneId = zoneId,
            nowEpochSec = nowEpochSec,
            ticket = CoreRuntime.BiohackAdmission.Ticket(
                dbPath = dbPath,
                openMode = CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE,
                operationId = "ensureSchema:${java.util.UUID.randomUUID()}",
                expectedGeneration = expectedGeneration,
            ),
        )
    }

    /** Returns all active 15-minute undo receipts (`biohack.openReceipts`). */
    suspend fun openReceipts(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord? = null,
        nowMs: Long = GooseSessionClocks.current().nowMs(),
        ticket: CoreRuntime.BiohackAdmission.Ticket? = null,
    ): List<OpenReceiptDto> {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("nowMs", nowMs)
        return timedStrict(OPEN_RECEIPTS, args.toString(), ticket = ticket, serializer = OpenReceiptsResponse.serializer()).receipts
    }

    /**
     * A [write] of doses, which says that it has landed before it returns, if its answer says that anything did. Not cancelled half way:
     * a page that closes meanwhile must not leave a change in the journal that nobody was told of.
     */
    private suspend fun <T> writing(landed: (T) -> Boolean, write: suspend () -> T): T =
        withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            write().also { if (landed(it)) com.noop.biohack.BiohackMutationSignal.noteCommitted() }
        }

    /** Commits a dose draft verified against the Core preview `draftHash` (`biohack.commitDose`). */
    suspend fun commitDose(
        dbPath: String?,
        zone: CoreGooseWire.ZoneRecord? = null,
        draft: DoseDraftWire,
        draftHash: String,
        tapEpochMs: Long = GooseSessionClocks.current().nowMs(),
        ticket: CoreRuntime.BiohackAdmission.Ticket? = null,
    ): CommitDoseResponse {
        val args = JSONObject()
            .putIf("dbPath", dbPath)
            .putIf("zone", zone?.let(CoreGooseWire::encode))
            .put("draft", draft.toJson())
            .put("draftHash", draftHash)
            .put("tapEpochMs", tapEpochMs)
        return writing({ it.status != "REPLAYED" && it.status != "UNDONE" }) {
            timedStrict(COMMIT_DOSE, args.toString(), ticket = ticket, serializer = CommitDoseResponse.serializer())
        }
    }
}

/** Stable app-layer alias for the three-mode fail-closed admission controller in [CoreRuntime]. */
typealias CoreBiohackAdmission = CoreRuntime.BiohackAdmission

/**
 * The message is the core's own, for a log, and no page prints it ([com.noop.biohack.saidWhy]). What the wearer is told is beside
 * it: [refusal] when a dose was refused (`doseNotSaved` has the words), [said] when the core says no to something else, [hold] when the journal does not open, and [notRestored] when a backup cannot be restored. [notAdmitted] is an op
 * that never reached the core, because a restore or a change of data had the journal: nobody has looked at the file.
 */
class CoreBiohackException(
    message: String,
    val refusal: CoreBiohack.DoseRefusalWire? = null,
    val hold: CoreBiohack.JournalHoldWire? = null,
    val notRestored: String? = null,
    val notAdmitted: Boolean = false,
    val said: String? = null,
) : RuntimeException(message)

/** Typed failure raised when a paged RPC fence tuple (`core`, `journal`, or 4-tuple) changed between pages. */
class StaleSnapshotTokenException(message: String) : RuntimeException(message)

/**
 * Typed off-main Kotlin bridge to Wave A1's lazy `goose.*` v4 RPCs (`CoreGooseV3Ops.swift`),
 * using strict `kotlinx.serialization.json.Json` decoding ([GoldenSnapshotContract.json]).
 */
object CoreGooseV4 {
    const val SPACETIME_36H = "goose.spacetime36h"
    const val RR_WINDOW = "goose.rrWindow"
    const val PHASE_LOCK_NIGHT_CURVES = "goose.phaseLockNightCurves"
    const val HARDWARE_CONSOLE = "goose.hardwareConsole"

    private suspend fun <T> callStrict(op: String, args: JSONObject, serializer: KSerializer<T>): T =
        withContext(Dispatchers.IO) {
            val raw = CoreRuntime.call(op, args.toString()) ?: throw CoreBiohackException("$op: no answer")
            val root = runCatchingCancellable { CoreBiohack.strictJson.parseToJsonElement(raw).jsonObject }
                .getOrElse { throw CoreBiohackException("$op: answer is not strict JSON object (${it.message})") }
            val errorText = root["error"]?.let { el -> (el as? JsonPrimitive)?.content ?: el.toString() }
            if (errorText != null) {
                if (errorText.contains("STALE_SNAPSHOT_TOKEN")) throw StaleSnapshotTokenException("$op: $errorText")
                throw CoreBiohackException("$op: $errorText")
            }
            CoreBiohack.strictJson.decodeFromString(serializer, raw)
        }

    suspend fun spacetime36h(args: JSONObject): Spacetime36hSnapshotDto =
        callStrict(SPACETIME_36H, args, Spacetime36hSnapshotDto.serializer())

    suspend fun rrWindow(args: JSONObject): RrWindowSnapshotDto =
        callStrict(RR_WINDOW, args, RrWindowSnapshotDto.serializer())

    suspend fun hardwareConsole(args: JSONObject): HardwareConsoleSnapshotDto =
        callStrict(HARDWARE_CONSOLE, args, HardwareConsoleSnapshotDto.serializer())

    /** Encodes loaded `BatterySample` rows onto the `batterySeries14d` wire array expected by `goose.hardwareConsole`. */
    fun batterySeries14dJson(samples: List<com.noop.data.BatterySample>): JSONArray = JSONArray().apply {
        samples.takeLast(64).forEach { s ->
            val soc = s.soc ?: return@forEach
            if (!soc.isFinite()) return@forEach
            put(
                JSONObject()
                    .put("epochSec", s.ts)
                    .put("socPct", soc)
                    .apply { s.mv?.let { put("voltageMv", it) } },
            )
        }
    }

    /**
     * Fetches one page of `goose.phaseLockNightCurves` (`limit <= 7`), binding either:
     * - 2-tuple [CoreFenceTokenDto] for core-only anchors (`CHRONO`, `SLEEP_ONSET`, `HR_NADIR`), or
     * - 4-tuple [CompositeFenceTokenDto] for mixed anchors (`LAST_CAF`, `DINNER`).
     */
    suspend fun phaseLockNightCurves(
        trigger: PhaseLockTriggerCode,
        nightsJson: JSONArray,
        storeGeneration: Long,
        coreStoreRevision: Long,
        journalRevision: Long? = null,
        foodRevision: Long? = null,
        cursor: Int = 0,
        limit: Int = 7,
        expectedCoreFence: CoreFenceTokenDto? = null,
        expectedCompositeFence: CompositeFenceTokenDto? = null,
    ): PhaseLockNightCurvesPageDto {
        val isMixed = trigger == PhaseLockTriggerCode.LAST_CAF || trigger == PhaseLockTriggerCode.DINNER
        val args = JSONObject()
            .put("trigger", trigger.name)
            .put("nights", nightsJson)
            .put("cursor", cursor)
            .put("limit", limit.coerceIn(1, 7))
            .put("storeGeneration", storeGeneration)
            .put("coreStoreRevision", coreStoreRevision)
        if (isMixed) {
            args.put("journalRevision", journalRevision ?: 0L)
            args.put("foodRevision", foodRevision ?: 0L)
            expectedCompositeFence?.let {
                args.put(
                    "expectedCompositeFence",
                    JSONObject()
                        .put("storeGeneration", it.storeGeneration)
                        .put("coreStoreRevision", it.coreStoreRevision)
                        .put("journalRevision", it.journalRevision)
                        .put("foodRevision", it.foodRevision),
                )
            }
        } else {
            expectedCoreFence?.let {
                args.put(
                    "expectedCoreFence",
                    JSONObject()
                        .put("storeGeneration", it.storeGeneration)
                        .put("coreStoreRevision", it.coreStoreRevision),
                )
            }
        }
        return callStrict(PHASE_LOCK_NIGHT_CURVES, args, PhaseLockNightCurvesPageDto.serializer())
    }

    /**
     * Loads all pages for [trigger] using the anchor's exact 2-tuple or 4-tuple fence, restarting cleanly from
     * page 1 on typed [StaleSnapshotTokenException].
     */
    suspend fun phaseLockNightCurvesAllPages(
        trigger: PhaseLockTriggerCode,
        nightsJson: JSONArray,
        fenceProvider: () -> CompositeFenceTokenDto,
        pageSize: Int = 7,
        maxRetries: Int = 2,
    ): List<PhaseLockNightCurvesPageDto.NightCurveDto> {
        val isMixed = trigger == PhaseLockTriggerCode.LAST_CAF || trigger == PhaseLockTriggerCode.DINNER
        repeat(maxRetries + 1) { attempt ->
            try {
                val out = mutableListOf<PhaseLockNightCurvesPageDto.NightCurveDto>()
                var cursor = 0
                var coreFence: CoreFenceTokenDto? = null
                var compositeFence: CompositeFenceTokenDto? = null
                while (true) {
                    val snap = fenceProvider()
                    val page = phaseLockNightCurves(
                        trigger = trigger,
                        nightsJson = nightsJson,
                        storeGeneration = snap.storeGeneration,
                        coreStoreRevision = snap.coreStoreRevision,
                        journalRevision = if (isMixed) snap.journalRevision else null,
                        foodRevision = if (isMixed) snap.foodRevision else null,
                        cursor = cursor,
                        limit = pageSize,
                        expectedCoreFence = coreFence,
                        expectedCompositeFence = compositeFence,
                    )
                    coreFence = page.coreFence
                    compositeFence = page.compositeFence
                    out += page.nights
                    val next = page.nextCursor?.toIntOrNull() ?: return out
                    cursor = next
                }
            } catch (stale: StaleSnapshotTokenException) {
                if (attempt == maxRetries) throw stale
            }
        }
        return emptyList()
    }
}
