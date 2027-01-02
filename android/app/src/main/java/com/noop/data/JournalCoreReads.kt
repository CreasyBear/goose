package com.noop.data

import com.noop.biohack.BiohackStore
import com.noop.biohack.PkProgram
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneId

/**
 * What the Swift Core answers for Door 2 (Journal), Door 1's due rows and Door 3's rollups on a live device, read
 * through the single batched `biohack.doorBundle` op onto the same DTOs the golden fixtures carry:
 *
 *  - `dueGroups`: co-timed due stacks with each item's advised injection site;
 *  - `inventoryLots` / `activeLotAlerts`: every lot scored by `LotSupplyEvaluator`;
 *  - `adherenceSummary`: 83 biological days back and 6 ahead, the iOS calendar window;
 *  - `programs`: each program with Core-computed adherence, peak, and trough;
 *  - `programRollups`: each program against its 14-day pre-program baseline, weight Δ and lab deltas;
 *  - `stackRecipes`: active stack recipe summaries;
 *  - `siteRecommendations`: per-compound advised injection sites.
 *
 * With no native Core at all, the programs Android itself saved (`pk_programs`) are still listed, with no Core-scored
 * adherence.
 */
data class JournalCoreBundle(
    val dueGroups: List<DueGroupDto> = emptyList(),
    val lots: List<InventoryLotDto> = emptyList(),
    /** Each mixed vial's strength with its unit, by lot id (`biohack.vialLots`). A lot's score only has mg/mL. */
    val strengths: Map<String, CoreGoose.DrawStrengthDto> = emptyMap(),
    val programs: List<ProgramSummaryDto> = emptyList(),
    val rollups: List<ProgramRollupDto> = emptyList(),
    val adherence: AdherenceSummaryDto? = null,
    val stackRecipes: List<StackRecipeDto> = emptyList(),
    val siteRecommendations: Map<String, InjectionSiteCode> = emptyMap(),
    val activeLotAlerts: List<LotSupplyAlertDto> = emptyList(),
    /** True when the native Core answered; false when only Android's own rows are shown. */
    val fromCore: Boolean = false,
) {
    /** The advised site for one due slot, by its slot key. */
    val sitesBySlotKey: Map<String, InjectionSiteCode>
        get() = dueGroups.flatMap { g -> g.items.mapNotNull { i -> i.recommendedSite?.let { i.slotKey to it } } }.toMap()
}

object JournalCoreReads {
    const val CALENDAR_BACK_DAYS = 83L
    const val CALENDAR_AHEAD_DAYS = 6L

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Exception) {
        null
    }

    /** A score has no strength for a vial in IU, so the supplies are read when one of [lots] comes without. */
    private suspend fun strengthsFor(
        lots: List<InventoryLotDto>, dbPath: String, zone: CoreGooseWire.ZoneRecord, nowEpochSec: Long,
    ): Map<String, CoreGoose.DrawStrengthDto> {
        if (lots.all { it.concentrationMgPerMl != null }) return emptyMap()
        val supplies = attempt {
            CoreBiohack.vialLots(CoreBiohack.VialLotsArgs(dbPath = dbPath, nowEpochSec = nowEpochSec, zone = zone))
        }?.supplies.orEmpty()
        return supplies.mapNotNull { supply -> supply.strength?.let { supply.lotId to it } }.toMap()
    }

    /** The programs Android saved itself, as the summary shape the Door 2 cards read. No adherence is invented. */
    fun localPrograms(store: BiohackStore): List<ProgramSummaryDto> =
        runCatching { store.listPrograms() }.getOrDefault(emptyList()).map(::summaryOf)

    fun summaryOf(p: PkProgram): ProgramSummaryDto = ProgramSummaryDto(
        id = p.id,
        title = p.title,
        kind = ProgramKindCode.valueOf(p.kind.name),
        startDayIso = p.startDayIso,
        endDayIso = p.endDayIso,
        active = p.active,
        cycleOnDays = p.cycleOnDays,
        cycleOffDays = p.cycleOffDays,
        adherencePct = null,
        peakCanonical = null,
        troughCanonical = null,
        trialStatusBadge = null,
    )

    /**
     * Reads the bundle. [snapshot] is the `biohack.snapshot24h` answer already fetched for the day (its programs and
     * site advice are reused rather than asked for twice). [todayIso] is the present biological day.
     */
    suspend fun load(
        store: BiohackStore,
        dbPath: String,
        zone: ZoneId,
        nowEpochSec: Long,
        todayIso: String,
        snapshot: CoreBiohack.Snapshot24hResponse?,
        whoopDbPath: String? = null,
    ): JournalCoreBundle {
        if (!CoreBiohack.available) return JournalCoreBundle(programs = localPrograms(store))
        val wire = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec))
        val bundle = attempt {
            CoreBiohack.doorBundle(
                CoreBiohack.DoorBundleArgs(
                    dbPath = dbPath,
                    whoopDbPath = whoopDbPath,
                    zone = wire,
                    nowEpochSec = nowEpochSec,
                    todayIso = todayIso,
                    calendarBackDays = CALENDAR_BACK_DAYS.toInt(),
                    calendarAheadDays = CALENDAR_AHEAD_DAYS.toInt(),
                ),
            )
        } ?: return JournalCoreBundle(
            programs = snapshot?.programs?.ifEmpty { localPrograms(store) } ?: localPrograms(store),
            lots = snapshot?.inventoryLots.orEmpty(),
            strengths = strengthsFor(snapshot?.inventoryLots.orEmpty(), dbPath, wire, nowEpochSec),
            siteRecommendations = snapshot?.siteRecommendations.orEmpty(),
        )
        val lots = bundle.inventoryLots.ifEmpty { snapshot?.inventoryLots.orEmpty() }
        return JournalCoreBundle(
            dueGroups = bundle.dueGroups,
            lots = lots,
            strengths = strengthsFor(lots, dbPath, wire, nowEpochSec),
            programs = bundle.programs.ifEmpty { snapshot?.programs.orEmpty() }.ifEmpty { localPrograms(store) },
            rollups = bundle.programRollups,
            adherence = bundle.adherenceSummary.takeIf { it.days.isNotEmpty() },
            stackRecipes = bundle.stackRecipes,
            siteRecommendations = bundle.siteRecommendations.ifEmpty { snapshot?.siteRecommendations.orEmpty() },
            activeLotAlerts = bundle.activeLotAlerts,
            fromCore = true,
        )
    }
}

/**
 * Door 3's live program rollups: each program (Core's `snapshot24h` programs, else the ones Android saved) against
 * its 14-day pre-program baseline through `biohack.programResponseRollup`, with the measured weight Δ and the lab
 * deltas between draws. Without the native Core there is no rollup engine on the device, so the list is empty and
 * the instrument says so; nothing is approximated in Kotlin.
 */
object ProgramReads {
    suspend fun rollups(context: android.content.Context, zone: ZoneId, nowEpochSec: Long): List<ProgramRollupDto> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!CoreBiohack.available) return@withContext emptyList()
            val appContext = context.applicationContext ?: context
            val store = com.noop.biohack.BiohackStoreProvider.openOrNull(appContext, "the programs") ?: return@withContext emptyList()
            val todayIso = com.noop.domain.LogicalDay.of(Instant.ofEpochSecond(nowEpochSec), zone).toString()
            JournalCoreReads.load(store, CoreBiohack.defaultDbPath(appContext), zone, nowEpochSec, todayIso, snapshot = null).rollups
        }
}

/**
 * The active stack recipes the `+` Capture deck offers as `★` quick-log chips (`biohack.stackRecipes`). Without the
 * native Core, or when the read fails, the list is empty and Capture keeps only the store's own stack chips.
 */
object CaptureRecipeReads {
    suspend fun active(context: android.content.Context, zone: ZoneId, nowEpochSec: Long): List<CoreBiohack.StackRecipeWire> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!CoreBiohack.available) return@withContext emptyList()
            val appContext = context.applicationContext ?: context
            val wire = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec))
            try {
                CoreBiohack.stackRecipes(CoreBiohack.StackRecipesArgs(CoreBiohack.defaultDbPath(appContext), activeOnly = true, zone = wire, nowEpochSec = nowEpochSec))
                    .recipes.filter { it.active && it.items.isNotEmpty() }
                    .sortedWith(compareByDescending<CoreBiohack.StackRecipeWire> { it.pinned }.thenBy { it.name })
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                emptyList()
            }
        }
}
