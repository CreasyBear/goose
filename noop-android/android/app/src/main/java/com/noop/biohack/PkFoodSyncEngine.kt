package com.noop.biohack

import com.noop.BuildConfig
import com.noop.biohack.pk.CoreFoodPkExtractor
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.FoodDerivedDose
import com.noop.biohack.pk.FoodLogEntryInput
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.core.CoreFood
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/**
 * Summary counters from one idempotent [PkFoodSyncEngine.reconcileDay] pass.
 */
data class PkFoodSyncResult(
    val dayKey: String,
    val insertedCount: Int = 0,
    val updatedCount: Int = 0,
    val skippedSuppressedCount: Int = 0,
    val skippedManualOverlapCount: Int = 0,
    val skippedUserModifiedCount: Int = 0,
    val deletedOrphanCount: Int = 0,
)

/**
 * Idempotent 0-tap Food -> PK reconciler bridging `CoreFood.Entry` records into `goose_biohack.sqlite`
 * via `:biohack-core`'s [CoreFoodPkExtractor].
 *
 * Guarantees:
 * 1. Never resurrects an `external_ref_id` recorded in `pk_food_suppressions`.
 * 2. Deduplicates against manual or scheduled doses of the same canonical compound within `±30 min` (`1800 s`).
 * 3. Preserves wearer edits (`user_modified == 1`) unconditionally on subsequent sync passes.
 * 4. Removes orphaned unmodified `FOOD_LOG_*` rows when the underlying meal was deleted from `CoreFood`.
 *
 * Strictly non-UI (zero `com.noop.ui.*` imports) and safe to call repeatedly on `Dispatchers.IO`.
 */
object PkFoodSyncEngine {

    internal const val UNRESOLVED = "unresolvedFood:"

    internal fun protectImportedSource(store: BiohackStore, dose: DoseEvent) {
        if (dose.sourceKind.isFoodDerived && dose.externalRefId != null) {
            store.saveRecovery(UNRESOLVED + dose.externalRefId, """{"kind":"unresolvedFood"}""")
        }
    }

    /** ±30 minute overlap window (`1800 s`) for manual/schedule deduplication. */
    const val MANUAL_OVERLAP_WINDOW_SEC: Long = 1_800L

    private const val DEMO_SCENARIO_FOOD_REF_PREFIX = "food:demo_h10_food_"

    private val CAFFEINE_ALIASES = setOf("coffee", "espresso", "matcha")

    internal fun reconcileDay(
        day: String, store: BiohackStore, zone: ZoneId,
        revision: () -> Long = { CoreFood.writeRevision },
        read: () -> List<CoreFood.Entry>?,
    ): PkFoodSyncResult {
        while (true) {
            val before = revision()
            val rows = checkNotNull(read()) { "The saved meal could not be read. Try again." }
            synchronized(CoreFood) {
                if (revision() == before) return reconcileDay(day, rows, store, zone)
            }
        }
    }

    /** Maps a [CoreFood.Entry] to `:biohack-core`'s neutral [FoodLogEntryInput], or null if malformed. */
    fun toFoodLogEntryInput(entry: CoreFood.Entry): FoodLogEntryInput? {
        if (entry.id.isBlank() || entry.loggedAt <= 0L) return null
        return FoodLogEntryInput(
            entryId = entry.id,
            loggedAtEpochSec = entry.loggedAt,
            name = entry.name,
            brand = entry.brand,
            grams = entry.grams,
            alcoholGrams = entry.totals["alcohol_g"],
        )
    }

    /**
     * Reconciles all [CoreFood.Entry] rows for [dayKey] (`YYYY-MM-DD`) into [store].
     */
    fun reconcileDay(
        dayKey: String,
        entries: List<CoreFood.Entry>,
        store: BiohackStore,
        zone: ZoneId = ZoneId.systemDefault(),
    ): PkFoodSyncResult = reconcileDayInputs(
        dayKey = dayKey,
        entries = entries.mapNotNull(::toFoodLogEntryInput),
        store = store,
        zone = zone,
    )

    /**
     * Reconciles neutral [FoodLogEntryInput] rows for [dayKey] (`YYYY-MM-DD`) into [store].
     */
    fun reconcileDayInputs(
        dayKey: String,
        entries: List<FoodLogEntryInput>,
        store: BiohackStore,
        zone: ZoneId = ZoneId.systemDefault(),
    ): PkFoodSyncResult {
        val localDate = LocalDate.parse(dayKey)
        val dayStart = localDate.atStartOfDay(zone).toEpochSecond()
        val dayEnd = localDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L

        // Extract and deduplicate deterministically by externalRefId while preserving order.
        val derivedByRef = LinkedHashMap<String, FoodDerivedDose>()
        for (entry in entries) {
            if (entry.loggedAtEpochSec <= 0L) continue
            for (derived in CoreFoodPkExtractor.extract(entry)) {
                derivedByRef[derived.externalRefId] = derived
            }
        }

        // Pad query window by ±30 min so boundary meals near midnight still dedupe cleanly.
        val queryStart = dayStart - MANUAL_OVERLAP_WINDOW_SEC
        val queryEnd = dayEnd + MANUAL_OVERLAP_WINDOW_SEC
        val windowDoses = store.dosesForWindow(queryStart, queryEnd)
        val nonFoodDoses = windowDoses.filter { !it.sourceKind.isFoodDerived }
        val existingByRef = windowDoses
            .mapNotNull { dose -> dose.externalRefId?.let { ref -> ref to dose } }
            .toMap()

        val nativeIds = entries.mapTo(mutableSetOf()) { it.entryId }
        val activeExternalRefs = mutableSetOf<String>()
        val recoveries = store.recoveries()
        val unresolved = recoveries.keys.filterTo(mutableSetOf()) { it.startsWith(UNRESOLVED) }
        // Pending removals own their dose and note snapshots. A pending move owns its old-day reference.
        val changingSources = mutableSetOf<String>()
        for ((id, payload) in recoveries) {
            if (id.startsWith(PendingFoodWrite.PREFIX)) {
                org.json.JSONObject(payload).optString("source").takeIf { it.isNotEmpty() }?.let(changingSources::add)
            } else if (id.startsWith("food_remove_")) {
                val row = org.json.JSONObject(payload)
                if (row.getString("phase") != "removed") {
                    val foods = row.getJSONArray("food")
                    for (i in 0 until foods.length()) changingSources.add(foods.getJSONObject(i).getString("id"))
                }
            }
        }
        for (ref in existingByRef.keys + unresolved.map { it.removePrefix(UNRESOLVED) }) {
            val native = foodSourceId(ref) in nativeIds
            if (native && UNRESOLVED + ref in unresolved) store.deleteRecovery(UNRESOLVED + ref)
            // A native source keeps its dose only through the sync steps below, so a duplicate can still go.
            if ((!native && UNRESOLVED + ref in unresolved) || foodSourceId(ref) in changingSources) {
                activeExternalRefs.add(ref)
            }
        }
        var inserted = 0
        var updated = 0
        var skippedSuppressed = 0
        var skippedManualOverlap = 0
        var skippedUserModified = 0

        for ((externalRefId, derived) in derivedByRef) {
            // 1. Respect explicit user deletion / suppression tombstones unconditionally.
            if (store.isExternalRefSuppressed(externalRefId)) {
                skippedSuppressed++
                continue
            }

            // 2. Respect wearer's explicit edit lock (`user_modified == 1`) unconditionally.
            val existing = existingByRef[externalRefId] ?: store.findDoseByExternalRef(externalRefId)
            if (existing != null && existing.userModified) {
                activeExternalRefs.add(externalRefId)
                skippedUserModified++
                continue
            }

            // 3. Dedupe against manual or scheduled doses of the same canonical compound within ±30 min.
            val derivedCanonicalId = canonicalCompoundId(derived.compoundId)
            val hasManualOverlap = nonFoodDoses.any { manual ->
                canonicalCompoundId(manual.compoundId) == derivedCanonicalId &&
                    abs(manual.takenAtEpochSec - derived.takenAtEpochSec) <= MANUAL_OVERLAP_WINDOW_SEC
            }
            if (hasManualOverlap) {
                // A saved dose with a note stays: the note belongs to it.
                if (existing != null && store.getDoseNotes(existing.id).isNotEmpty()) activeExternalRefs.add(externalRefId)
                skippedManualOverlap++
                continue
            }

            // 4. Upsert unmodified food-derived dose (skip disk write when already identical).
            activeExternalRefs.add(externalRefId)
            val candidateEvent = derived.toDoseEvent().copy(
                utcOffsetSeconds = captureOffsetSeconds(derived.takenAtEpochSec, zone),
            )
            if (existing != null && !existing.userModified && isFoodDoseEquivalent(existing, candidateEvent)) {
                continue
            }
            when (store.upsertFoodDerivedDose(candidateEvent)) {
                FoodDoseUpsertStatus.INSERTED -> inserted++
                FoodDoseUpsertStatus.UPDATED -> updated++
                FoodDoseUpsertStatus.SKIPPED_SUPPRESSED -> skippedSuppressed++
                FoodDoseUpsertStatus.SKIPPED_USER_MODIFIED -> skippedUserModified++
            }
        }

        // Demo-build only: preserve deterministic RC-H10 comprehension scenario food-sync rows
        // seeded directly into BiohackStore (without mutating CoreRead's food log) so live demo
        // reconciliation does not wipe them as orphans. Never active in production (`full`) builds.
        if (BuildConfig.ENABLE_DEMO) {
            for ((ref, dose) in existingByRef) {
                if (dose.sourceKind.isFoodDerived && ref.startsWith(DEMO_SCENARIO_FOOD_REF_PREFIX)) {
                    activeExternalRefs.add(ref)
                }
            }
        }

        // 5. Remove orphaned unmodified FOOD_LOG_* rows in this calendar day whose source meal was deleted.
        // Strictly read-before-write: skip deleteOrphanFoodDoses (and its SQLite write lock) when zero orphans exist.
        val hasPotentialOrphans = windowDoses.any { dose ->
            dose.takenAtEpochSec in dayStart..dayEnd &&
                dose.sourceKind.isFoodDerived &&
                !dose.userModified &&
                (dose.externalRefId == null || dose.externalRefId !in activeExternalRefs)
        }
        val deletedOrphans = if (hasPotentialOrphans) {
            store.deleteOrphanFoodDoses(
                dayStartEpochSec = dayStart,
                dayEndEpochSec = dayEnd,
                activeExternalRefs = activeExternalRefs,
            )
        } else {
            0
        }

        for ((id, payload) in recoveries) {
            if (id.startsWith(PendingFoodWrite.PREFIX)) PendingFoodWrite.acknowledgeReconciledDay(store, id, payload, dayKey)
        }

        return PkFoodSyncResult(
            dayKey = dayKey,
            insertedCount = inserted,
            updatedCount = updated,
            skippedSuppressedCount = skippedSuppressed,
            skippedManualOverlapCount = skippedManualOverlap,
            skippedUserModifiedCount = skippedUserModified,
            deletedOrphanCount = deletedOrphans,
        )
    }

    private fun isFoodDoseEquivalent(existing: DoseEvent, candidate: DoseEvent): Boolean =
        existing.compoundId == candidate.compoundId &&
            existing.compoundName == candidate.compoundName &&
            abs(existing.doseMg - candidate.doseMg) <= 1e-6 &&
            abs(existing.doseAmount - candidate.doseAmount) <= 1e-6 &&
            existing.doseUnit == candidate.doseUnit &&
            existing.takenAtEpochSec == candidate.takenAtEpochSec &&
            existing.sourceKind == candidate.sourceKind &&
            existing.note == candidate.note

    internal fun canonicalCompoundId(rawId: String): String {
        val norm = rawId.trim().lowercase(Locale.US)
        if (norm.isEmpty()) return ""
        PkCompoundCatalog.findByIdOrAlias(norm)?.let { return it.id }
        if (norm in CAFFEINE_ALIASES) return PkCompoundCatalog.CAFFEINE.id
        return norm
    }
}
